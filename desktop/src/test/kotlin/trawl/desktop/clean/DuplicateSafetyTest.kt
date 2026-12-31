package trawl.desktop.clean

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.json.JSONObject
import trawl.desktop.AppInfo
import trawl.desktop.Crawler
import trawl.desktop.Settings
import trawl.desktop.SettingsStore
import trawl.desktop.mcp.McpCli
import trawl.desktop.mcp.StandaloneMcpBackend

class DuplicateSafetyTest {
  private val tmpDirs = ArrayList<File>()
  private val closeables = ArrayList<AutoCloseable>()

  private fun tmpDir(prefix: String): File =
    Files.createTempDirectory(prefix).toFile().canonicalFile.also { tmpDirs += it }

  @AfterTest fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
    closeables.clear()
    tmpDirs.forEach { it.deleteRecursively() }
    tmpDirs.clear()
  }

  private fun addIndexed(
    store: IndexStore,
    file: File,
    kind: FileKind = FileKind.OTHER,
    dateMs: Long = Instant.parse("2026-05-15T12:00:00Z").toEpochMilli(),
  ): IndexedFile {
    val p = file.toPath().toAbsolutePath().normalize()
    val rec = CrawlRecord(
      volume = Crawler.VOLUME,
      mediaStoreId = Crawler.idOf(p),
      uri = p.toUri().toString(),
      relativePath = file.parentFile?.name?.let { "$it/" } ?: "",
      name = file.name,
      kind = kind,
      mimeType = null,
      sizeBytes = file.length(),
      modifiedMillis = dateMs,
      dateMillis = dateMs,
    )
    store.upsertFromCrawl(listOf(rec))
    var id = -1L
    store.read { db ->
      db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", Crawler.VOLUME, rec.uri) { id = it.getLong(0) }
    }
    assertTrue(id > 0L)
    store.saveSegments(id, emptyList(), FileState.SEARCHABLE)
    return store.fileById(id)!!
  }

  @Test fun mlModelAndTokenizerDuplicatesAreProtectedAndOmittedFromCleanAndLargeFiles() {
    val dataDir = tmpDir("trawl-safety-ml-data")
    val root = tmpDir("trawl-safety-ml-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val llamaV5 = File(root, "Downloads/llama v5").apply { mkdirs() }
    val llama32 = File(root, "Downloads/llama v5/llama3.2").apply { mkdirs() }
    val looseDownloads = File(root, "Downloads").apply { mkdirs() }

    val tokPayload = ByteArray(16_384) { 11 }
    val weightsPayload = ByteArray(32_768) { 22 }
    val helperPayload = ByteArray(8_192) { 33 }

    // 1. Exact duplicate tokenizer.json across two model dirs -> MUST be omitted!
    val tok1 = File(llamaV5, "tokenizer.json").apply { writeBytes(tokPayload) }
    val tok2 = File(llama32, "tokenizer.json").apply { writeBytes(tokPayload) }
    // 2. Sibling config.json + model.safetensors marks llama32 as a model directory -> any file inside is protected!
    val cfg = File(llama32, "config.json").apply { writeText("{\"architectures\":[\"LlamaForCausalLM\"]}") }
    val weights = File(llama32, "model.safetensors").apply { writeBytes(weightsPayload) }
    val gguf = File(llamaV5, "llama-3.2-3b.gguf").apply { writeBytes(weightsPayload) }
    // 3. Regular helper file inside model dir + stray copy in Downloads -> model copy pinned KEEP (PROJECT_ASSET)!
    val modelNotes = File(llama32, "prompt_template.txt").apply { writeBytes(helperPayload) }
    val looseNotes = File(looseDownloads, "prompt_template.txt").apply { writeBytes(helperPayload) }

    addIndexed(store, tok1, FileKind.DOCUMENT)
    addIndexed(store, tok2, FileKind.DOCUMENT)
    addIndexed(store, cfg, FileKind.DOCUMENT)
    val rWeights = addIndexed(store, weights, FileKind.OTHER)
    val rGguf = addIndexed(store, gguf, FileKind.OTHER)
    val rModelNotes = addIndexed(store, modelNotes, FileKind.DOCUMENT)
    val rLooseNotes = addIndexed(store, looseNotes, FileKind.DOCUMENT)

    val scanner = DuplicateScanner(store)
    val snap = scanner.scanSnapshot(largeFileMinBytes = 20_000L)

    // tokenizer.json & model weights groups MUST NOT appear as deletable duplicates!
    val allExactNames = snap.exactGroups.flatMap { g -> g.items.map { it.file.name } }
    assertFalse("tokenizer.json" in allExactNames, "tokenizer.json MUST NEVER be flagged as deletable duplicate")
    assertFalse("model.safetensors" in allExactNames, "Model weights MUST NEVER be flagged as deletable duplicate")
    assertFalse("llama-3.2-3b.gguf" in allExactNames, "GGUF weights MUST NEVER be flagged as deletable duplicate")

    // Only the mixed prompt_template.txt group remains, with the model-dir copy pinned KEEP (PROJECT_ASSET)!
    assertEquals(1, snap.exactGroups.size, "Expected only mixed model/loose group; got ${snap.exactGroups.map { it.items.map { i -> i.file.name } }}")
    val mixed = snap.exactGroups.single()
    assertEquals(listOf(rModelNotes.id, rLooseNotes.id), mixed.items.map { it.file.id })
    assertTrue(mixed.items[0].keepRecommended)
    assertEquals(KeepReason.PROJECT_ASSET, mixed.items[0].keepReason)
    assertFalse(mixed.items[1].keepRecommended)

    // ML weights must also be excluded from Large Files bucket!
    val largeIds = snap.largeFiles.map { it.id }.toSet()
    assertFalse(rWeights.id in largeIds, "model.safetensors must not appear in Large Files")
    assertFalse(rGguf.id in largeIds, "llama-3.2-3b.gguf must not appear in Large Files")
  }

  @Test fun codeRepoAssetsKeepRepoCopyOverDownloadsAndOmitCrossRepoGroups() {
    val dataDir = tmpDir("trawl-safety-code-data")
    val root = tmpDir("trawl-safety-code-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val repoA = File(root, "Projects/astrowind").apply { mkdirs() }
    File(repoA, ".git").mkdirs()
    val repoAAssets = File(repoA, "src/assets/images").apply { mkdirs() }

    val repoB = File(root, "Projects/landing-v2").apply { mkdirs() }
    File(repoB, "package.json").writeText("{\"name\":\"landing-v2\"}")
    val repoBAssets = File(repoB, "public/images").apply { mkdirs() }

    val downloads = File(root, "Downloads").apply { mkdirs() }

    val tOld = Instant.parse("2025-01-01T10:00:00Z").toEpochMilli()
    val tNew = Instant.parse("2026-06-01T10:00:00Z").toEpochMilli()

    // 1. Mixed: repo asset (newer date!) vs Downloads copy (older date!) -> repo copy MUST win with PROJECT_ASSET!
    val heroBytes = ByteArray(12_000) { 41 }
    val repoHero = File(repoAAssets, "hero.png").apply { writeBytes(heroBytes); setLastModified(tNew) }
    val dlHero = File(downloads, "hero.png").apply { writeBytes(heroBytes); setLastModified(tOld) }

    // 2. Both copies live in distinct code repos -> MUST be omitted so neither repo breaks!
    val logoBytes = ByteArray(10_000) { 52 }
    val logoA = File(repoAAssets, "logo.png").apply { writeBytes(logoBytes) }
    val logoB = File(repoBAssets, "logo.png").apply { writeBytes(logoBytes) }

    // 3. Structural project files (LICENSE) in two arbitrary dirs -> omitted!
    val licBytes = ByteArray(6_000) { 63 }
    val lic1 = File(root, "libA/LICENSE").apply { parentFile.mkdirs(); writeBytes(licBytes) }
    val lic2 = File(root, "libB/LICENSE").apply { parentFile.mkdirs(); writeBytes(licBytes) }

    val rRepoHero = addIndexed(store, repoHero, FileKind.IMAGE, dateMs = tNew)
    val rDlHero = addIndexed(store, dlHero, FileKind.IMAGE, dateMs = tOld)
    addIndexed(store, logoA, FileKind.IMAGE, dateMs = tOld)
    addIndexed(store, logoB, FileKind.IMAGE, dateMs = tNew)
    addIndexed(store, lic1, FileKind.DOCUMENT, dateMs = tOld)
    addIndexed(store, lic2, FileKind.DOCUMENT, dateMs = tNew)

    val scan = DuplicateScanner(store).scan()
    assertEquals(1, scan.groups.size, "Cross-repo logos and LICENSE copies must be omitted; got ${scan.groups.map { it.items.map { i -> i.file.name } }}")
    val g = scan.groups.single()
    assertEquals(listOf(rRepoHero.id, rDlHero.id), g.items.map { it.file.id })
    assertTrue(g.items[0].keepRecommended, "Code repo asset MUST be pinned KEEP over older Downloads copy")
    assertEquals(KeepReason.PROJECT_ASSET, g.items[0].keepReason)
    assertFalse(g.items[1].keepRecommended)
    assertEquals(heroBytes.size.toLong(), g.reclaimableBytes)
  }

  @Test fun dawCreativeProjectAssetsKeepProjectCopyAndOmitMultiProjectSamples() {
    val dataDir = tmpDir("trawl-safety-daw-data")
    val root = tmpDir("trawl-safety-daw-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    // DAW project detected via path segment (FL Studio) AND via sibling *.flp file!
    val flProj = File(root, "Documents/Image-Line/FL Studio/Projects/Afrobeat").apply { mkdirs() }
    val siblingProj = File(root, "Beats/CustomBeat").apply { mkdirs() }
    File(siblingProj, "CustomBeat.flp").writeText("flp-header")
    val siblingSamples = File(siblingProj, "Samples").apply { mkdirs() }
    val downloads = File(root, "Downloads").apply { mkdirs() }

    val kickBytes = ByteArray(14_000) { 71 }
    val snareBytes = ByteArray(14_500) { 72 }

    // 1. Mixed: FL Studio project kick.wav vs Downloads/kick.wav -> FL Studio copy pinned KEEP!
    val dawKick = File(flProj, "kick.wav").apply { writeBytes(kickBytes) }
    val dlKick = File(downloads, "kick.wav").apply { writeBytes(kickBytes) }

    // 2. Both copies inside distinct DAW projects (FL Studio + sibling *.flp project) -> omitted!
    val flSnare = File(flProj, "snare.wav").apply { writeBytes(snareBytes) }
    val customSnare = File(siblingSamples, "snare.wav").apply { writeBytes(snareBytes) }

    val rDawKick = addIndexed(store, dawKick, FileKind.AUDIO)
    val rDlKick = addIndexed(store, dlKick, FileKind.AUDIO)
    addIndexed(store, flSnare, FileKind.AUDIO)
    addIndexed(store, customSnare, FileKind.AUDIO)

    val scan = DuplicateScanner(store).scan()
    assertEquals(1, scan.groups.size)
    val g = scan.groups.single()
    assertEquals(listOf(rDawKick.id, rDlKick.id), g.items.map { it.file.id })
    assertTrue(g.items[0].keepRecommended)
    assertEquals(KeepReason.PROJECT_ASSET, g.items[0].keepReason)
    assertFalse(g.items[1].keepRecommended)
  }

  @Test fun appSidecarsAndSocialExportBoilerplateAreExcludedFromExactDuplicates() {
    val dataDir = tmpDir("trawl-safety-noise-data")
    val root = tmpDir("trawl-safety-noise-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val sw1 = File(root, "Documents/superwhisper/recordings/rec1").apply { mkdirs() }
    val sw2 = File(root, "Documents/superwhisper/recordings/rec2").apply { mkdirs() }
    val fb1 = File(root, "Archives/your_facebook_activity/posts").apply { mkdirs() }
    val fb2 = File(root, "Archives/your_facebook_activity/messages").apply { mkdirs() }

    val metaBytes = "{\"version\":1,\"padding\":\"0123456789\"}".toByteArray()
    val noDataBytes = "You have no data in this section.".toByteArray()

    addIndexed(store, File(sw1, "meta.json").apply { writeBytes(metaBytes) }, FileKind.DOCUMENT)
    addIndexed(store, File(sw2, "meta.json").apply { writeBytes(metaBytes) }, FileKind.DOCUMENT)
    addIndexed(store, File(fb1, "no-data.txt").apply { writeBytes(noDataBytes) }, FileKind.DOCUMENT)
    addIndexed(store, File(fb2, "no-data.txt").apply { writeBytes(noDataBytes) }, FileKind.DOCUMENT)

    val scan = DuplicateScanner(store).scan()
    assertTrue(scan.groups.isEmpty(), "superwhisper meta.json and Facebook no-data.txt must be excluded; got ${scan.groups}")
  }

  @Test fun smartKeepRankerPenalizesCopySuffixedParentFoldersOverCleanOriginals() {
    val root = tmpDir("trawl-safety-folder-rank")
    val ts = Instant.parse("2026-03-01T10:00:00Z").toEpochMilli()
    fun fake(id: Long, rel: String): IndexedFile {
      val f = File(root, rel)
      return IndexedFile(
        id = id,
        uri = f.toPath().toAbsolutePath().normalize().toUri().toString(),
        relativePath = f.parentFile?.name.orEmpty(),
        name = f.name,
        kind = FileKind.IMAGE,
        mimeType = "image/jpeg",
        sizeBytes = 50_000L,
        modifiedMillis = ts,
        dateMillis = ts,
      )
    }

    // 1. degrees/large/ beats degrees 2/large/ even when degrees 2 has lower id!
    val cleanOrig = fake(20, "Photos/degrees/large/grad.jpg")
    val dupFolder2 = fake(10, "Photos/degrees 2/large/grad.jpg")
    val (r1, reason1) = SmartKeepRanker.rank(listOf(dupFolder2, cleanOrig))
    assertEquals(cleanOrig.id, r1[0].id, "Clean folder 'degrees/large/' must beat 'degrees 2/large/'")
    assertEquals(KeepReason.ORGANIZED_FOLDER, reason1)

    // 2. Clean folder beats `(1)` and `copy` parent folders too
    val parenCopy = fake(5, "Photos/Trip (1)/pic.jpg")
    val wordCopy = fake(6, "Photos/Trip copy/pic.jpg")
    val cleanTrip = fake(99, "Photos/Trip/pic.jpg")
    val (r2, _) = SmartKeepRanker.rank(listOf(parenCopy, wordCopy, cleanTrip))
    assertEquals(cleanTrip.id, r2[0].id)

    // 3. Year folder (`Taxes 2025`) and explicit version/part folders (`Part 2`) are NOT penalized as copy suffixes!
    assertEquals(2, SmartKeepRanker.folderScore(fake(1, "Documents/Taxes 2025/return.pdf")))
    assertEquals(2, SmartKeepRanker.folderScore(fake(2, "Documents/Part 2/slides.pdf")))
    assertEquals(1, SmartKeepRanker.folderScore(fake(3, "Documents/degrees 2/large/grad.jpg")))
    assertEquals(0, SmartKeepRanker.folderScore(fake(4, "Downloads/grad.jpg")))
    assertEquals(-1, SmartKeepRanker.folderScore(fake(5, "Downloads/degrees 2/grad.jpg")))
  }

  @Test fun desktopVersionMatchesAcrossAppInfoAndCli() {
    assertEquals("1.4.1", AppInfo.VERSION)
    val dataDir = tmpDir("trawl-ver-cli")
    val backend = StandaloneMcpBackend(dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val code = McpCli.execute(listOf("--version"), backend, PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8))
    assertEquals(McpCli.EXIT_OK, code)
    assertEquals("Trawl ${AppInfo.VERSION}", out.toString(Charsets.UTF_8).trim())
    assertEquals("", err.toString(Charsets.UTF_8).trim())
  }

  @Test fun similarPhotosGuardOmitsCrossRepoImagesAndPinsMixedRepoCopy() {
    val dataDir = tmpDir("trawl-safety-sim-data")
    val root = tmpDir("trawl-safety-sim-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val repoA = File(root, "Projects/repoA").apply { mkdirs() }.also { File(it, ".git").mkdirs() }
    val repoB = File(root, "Projects/repoB").apply { mkdirs() }.also { File(it, "package.json").writeText("{}") }
    val downloads = File(root, "Downloads").apply { mkdirs() }

    val sameBytes = ByteArray(10_000) { 99 }
    val logoA = File(repoA, "public/logo.png").apply { parentFile.mkdirs(); writeBytes(sameBytes) }
    val logoB = File(repoB, "public/logo.png").apply { parentFile.mkdirs(); writeBytes(sameBytes) }

    val heroRepo = File(repoA, "public/hero.png").apply { writeBytes(ByteArray(12_000) { 1 }) }
    val heroDl = File(downloads, "hero-copy.jpg").apply { writeBytes(ByteArray(9_000) { 2 }) }

    fun addWithVec(f: File, axis: Int): IndexedFile {
      val row = addIndexed(store, f, FileKind.IMAGE)
      val v = FloatArray(Fp16.DIM).apply { this[axis] = 1f }
      store.saveSegments(row.id, listOf(Segment(kind = SegmentKind.IMAGE, modality = Modality.IMAGE, text = null, vector = v)), FileState.UNDERSTOOD)
      return store.fileById(row.id)!!
    }

    addWithVec(logoA, axis = 0)
    addWithVec(logoB, axis = 0)
    val rHeroRepo = addWithVec(heroRepo, axis = 1)
    val rHeroDl = addWithVec(heroDl, axis = 1)

    val snap = DuplicateScanner(store).scanSnapshot()
    // Cross-repo exact-duplicate logos must be omitted from BOTH Exact Duplicates AND Similar Photos!
    assertTrue(snap.exactGroups.isEmpty(), "All-protected cross-repo exact dup must be omitted")
    assertEquals(1, snap.similarGroups.size, "Only mixed repo+Downloads similar group should remain; got ${snap.similarGroups}")
    val simGrp = snap.similarGroups.single()
    assertEquals(listOf(rHeroRepo.id, rHeroDl.id), simGrp.items.map { it.file.id })
    assertTrue(simGrp.items[0].keepRecommended)
    assertEquals(KeepReason.PROJECT_ASSET, simGrp.items[0].keepReason)
    assertFalse(simGrp.items[1].keepRecommended)
    assertEquals(heroDl.length(), simGrp.reclaimableBytes)
  }

  @Test fun deepNestedCodePathDoesNotPoisonAncestorCacheForShallowerRepoFiles() {
    val root = tmpDir("trawl-safety-deep-cache")
    val repo = File(root, "repo").apply { mkdirs() }
    File(repo, ".git").mkdirs()

    // Create a 28-level nested path (> MAX_ANCESTOR_DEPTH = 24) beneath repo/.git
    var deepDir = repo
    for (i in 1..28) {
      deepDir = File(deepDir, "d$i").apply { mkdirs() }
    }
    val deepFile = File(deepDir, "deep.png").apply { writeText("x") }
    val shallowFile = File(File(repo, "d1"), "logo.png").apply { writeText("y") }

    val guard = DuplicateSafetyGuard(homePath = root.absolutePath)
    // First probe the >24-depth file (triggers truncation); must NOT poison d1's cache with false!
    guard.classifyPath(deepFile.absolutePath, deepFile.name)
    assertEquals(
      DuplicateSafetyClass.CODE_PROJECT_ASSET,
      guard.classifyPath(shallowFile.absolutePath, shallowFile.name),
      "Truncated deep walk must never poison shallower repo ancestors in codeAncestorCache",
    )
  }

  @Test fun mcpDuplicatesRecomputesReclaimableBytesForMultiKeeperGroupsAndDropsAllKeeperGroups() {
    val dataDir = tmpDir("trawl-safety-mcp-data")
    val root = tmpDir("trawl-safety-mcp-root")
    val repoA = File(root, "repoA").apply { mkdirs() }.also { File(it, ".git").mkdirs() }
    val repoB = File(root, "repoB").apply { mkdirs() }.also { File(it, "package.json").writeText("{}") }
    val downloads = File(root, "Downloads").apply { mkdirs() }

    val payload = ByteArray(16_384) { 55 }
    val fA = File(repoA, "banner.png").apply { writeBytes(payload) }
    val fB = File(repoB, "banner.png").apply { writeBytes(payload) }
    val fDl = File(downloads, "banner.png").apply { writeBytes(payload) }

    val store = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      addIndexed(store, fA, FileKind.IMAGE)
      addIndexed(store, fB, FileKind.IMAGE)
      addIndexed(store, fDl, FileKind.IMAGE)
    } finally {
      store.close()
    }

    // 1. Scope includes repoA + repoB + Downloads -> 2 PROJECT_ASSET keepers + 1 cleanable extra => reclaimableBytes == 1 * size!
    SettingsStore(dataDir).save(
      Settings(
        onboarded = true,
        folders = listOf(repoA.absolutePath, repoB.absolutePath, downloads.absolutePath),
        mcpEnabled = true,
        mcpAllowedFolders = listOf(repoA.absolutePath, repoB.absolutePath, downloads.absolutePath),
      ),
    )
    val backend1 = StandaloneMcpBackend(dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val res1 = backend1.duplicates()
    assertEquals(1, res1.groups.size)
    assertEquals(payload.size.toLong(), res1.reclaimableBytes, "Multi-keeper group must only count non-keeper Downloads copy as reclaimable")
    assertEquals(2, res1.groups[0].items.count { it.keepRecommended })
    assertEquals(1, res1.groups[0].items.count { !it.keepRecommended })

    // Verify JSON CLI output matches while Downloads is in scope
    val out1 = ByteArrayOutputStream()
    val err1 = ByteArrayOutputStream()
    assertEquals(McpCli.EXIT_OK, McpCli.execute(listOf("duplicates", "--json"), backend1, PrintStream(out1, true, Charsets.UTF_8), PrintStream(err1, true, Charsets.UTF_8)))
    assertEquals(payload.size.toLong(), JSONObject(out1.toString(Charsets.UTF_8).trim()).getLong("reclaimableBytes"))

    // 2. Scope excludes Downloads -> only [repoA (KEEP), repoB (KEEP)] remain => all-keeper group MUST be dropped!
    SettingsStore(dataDir).save(
      Settings(
        onboarded = true,
        folders = listOf(repoA.absolutePath, repoB.absolutePath, downloads.absolutePath),
        mcpEnabled = true,
        mcpAllowedFolders = listOf(repoA.absolutePath, repoB.absolutePath),
      ),
    )
    val backend2 = StandaloneMcpBackend(dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val res2 = backend2.duplicates()
    assertTrue(res2.groups.isEmpty(), "All-keeper multi-project group must be dropped when loose copy is out of scope")
    assertEquals(0L, res2.reclaimableBytes)
  }
}
