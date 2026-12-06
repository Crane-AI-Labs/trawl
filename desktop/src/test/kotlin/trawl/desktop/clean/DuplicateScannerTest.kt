package trawl.desktop.clean

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.json.JSONObject
import trawl.desktop.Crawler
import trawl.desktop.MainDispatch
import trawl.desktop.Settings
import trawl.desktop.SettingsStore
import trawl.desktop.mcp.McpCli
import trawl.desktop.mcp.StandaloneMcpBackend
import trawl.desktop.privacy.Passphrase
import trawl.desktop.privacy.PrivacySettings
import trawl.desktop.privacy.PrivacyStore

class DuplicateScannerTest {
  private val dirs = ArrayList<File>()
  private val closeables = ArrayList<AutoCloseable>()

  private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @AfterTest fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
    closeables.clear()
    dirs.forEach { it.deleteRecursively() }
    dirs.clear()
  }

  private fun addIndexed(
    store: IndexStore,
    file: File,
    kind: FileKind = FileKind.DOCUMENT,
    dateMs: Long = file.lastModified(),
    width: Int? = null,
    height: Int? = null,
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
      modifiedMillis = file.lastModified(),
      dateMillis = dateMs,
      width = width,
      height = height,
    )
    store.upsertFromCrawl(listOf(rec))
    var id = -1L
    store.read { db ->
      db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", Crawler.VOLUME, rec.uri) { id = it.getLong(0) }
    }
    assertTrue(id > 0L)
    store.saveSegments(id, emptyList(), FileState.UNDERSTOOD)
    return store.fileById(id)!!
  }

  @Test fun threeStageHashingCachesResultsAndInvalidatesOnModification() {
    val dataDir = tmpDir("trawl-dup-data")
    val root = tmpDir("trawl-dup-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    // 1. Unique-size file -> Stage 1 skips with ZERO disk hashing
    val uniqueFile = File(root, "unique.bin").apply { writeBytes(ByteArray(31_000) { 7 }) }

    // 2. Two identical 32 KB files -> Stage 1 + Stage 2 prehash + Stage 3 full SHA-256 -> exact duplicate group!
    val payloadA = ByteArray(32 * 1024) { i -> (i * 31 + 5).toByte() }
    val docsUtm = File(root, "Documents/UTM").apply { mkdirs() }
    val downloads = File(root, "Downloads").apply { mkdirs() }
    val orig = File(docsUtm, "architecture.pdf").apply { writeBytes(payloadA) }
    val copy = File(downloads, "architecture (1).pdf").apply { writeBytes(payloadA) }

    // 3. Same 32 KB size, DIFFERENT first 4 KB -> Stage 2 prehash rejects -> ZERO Stage 3 full hash!
    val diffHeadPayload = payloadA.copyOf().also { it[10] = (it[10].toInt() xor 0x55).toByte() }
    val diffHead = File(root, "different-head.bin").apply { writeBytes(diffHeadPayload) }

    // 4. Same 32 KB size AND IDENTICAL first/middle/last 4 KB, DIFFERENT byte at offset 6 KB (outside prehash slices)
    //    -> collides in Stage 2 prehash, cleanly separated in Stage 3 full SHA-256!
    val diffInnerPayload = payloadA.copyOf().also { it[6000] = (it[6000].toInt() xor 0x33).toByte() }
    val diffInner = File(root, "same-prehash-diff-body.bin").apply { writeBytes(diffInnerPayload) }

    val sameTime = Instant.parse("2026-06-01T12:00:00Z").toEpochMilli()
    listOf(uniqueFile, orig, copy, diffHead, diffInner).forEach { it.setLastModified(sameTime) }

    addIndexed(store, uniqueFile, dateMs = sameTime)
    val origRow = addIndexed(store, orig, FileKind.PDF, dateMs = sameTime)
    val copyRow = addIndexed(store, copy, FileKind.PDF, dateMs = sameTime)
    addIndexed(store, diffHead, dateMs = sameTime)
    addIndexed(store, diffInner, dateMs = sameTime)

    val scanner = DuplicateScanner(store)

    // Pass 1: Cold scan
    val first = scanner.scan()
    assertEquals(4, first.stats.candidateFiles) // uniqueFile skipped at Stage 1!
    assertEquals(4, first.stats.diskPrehashesComputed)
    assertEquals(3, first.stats.diskFullHashesComputed) // diffHead skipped at Stage 2! Only orig, copy, diffInner full-hashed!
    assertEquals(1, first.groups.size)
    val grp = first.groups[0]
    assertEquals(CleanBucket.EXACT_DUPLICATES, grp.kind)
    assertEquals(payloadA.size.toLong(), grp.reclaimableBytes)
    assertEquals(2, grp.items.size)
    // Smart-Keep: Documents/UTM/architecture.pdf beats Downloads/architecture (1).pdf!
    assertEquals(origRow.id, grp.items[0].file.id)
    assertTrue(grp.items[0].keepRecommended)
    assertEquals(KeepReason.ORGANIZED_FOLDER, grp.items[0].keepReason)
    assertEquals(copyRow.id, grp.items[1].file.id)
    assertFalse(grp.items[1].keepRecommended)

    // Pass 2: Warm scan -> 100% SQLite `file_hashes` cache hits (0 disk prehashes, 0 disk full hashes!)
    val second = scanner.scan()
    assertEquals(0, second.stats.diskPrehashesComputed, "Warm scan must read prehashes from SQLite cache")
    assertEquals(0, second.stats.diskFullHashesComputed, "Warm scan must read full hashes from SQLite cache")
    assertTrue(second.stats.cacheHits >= 7)
    assertEquals(1, second.groups.size)

    // Pass 3: Modify `copy` bytes (same size, new mtime) -> invalidates cache for `copy`, no longer duplicate!
    val modifiedPayload = payloadA.copyOf().also { it[7000] = (it[7000].toInt() xor 0xFF).toByte() }
    copy.writeBytes(modifiedPayload)
    copy.setLastModified(sameTime + 60_000L)
    val third = scanner.scan()
    assertEquals(1, third.stats.diskPrehashesComputed, "Only modified file must re-hash prehash")
    assertEquals(1, third.stats.diskFullHashesComputed, "Only modified file must re-hash full SHA-256")
    assertTrue(third.groups.isEmpty(), "Modified copy must no longer group as duplicate")
  }

  @Test fun smartKeepRankingPrioritizesResolutionDateOrganizedFolderAndCleanerName() {
    val root = tmpDir("trawl-rank-root")
    fun fakeFile(id: Long, relPath: String, size: Long, dateMs: Long, w: Int? = null, h: Int? = null): IndexedFile {
      val f = File(root, relPath)
      return IndexedFile(
        id = id,
        uri = f.toPath().toAbsolutePath().normalize().toUri().toString(),
        relativePath = f.parentFile?.name.orEmpty(),
        name = f.name,
        kind = if (w != null) FileKind.IMAGE else FileKind.DOCUMENT,
        mimeType = null,
        sizeBytes = size,
        modifiedMillis = dateMs,
        width = w,
        height = h,
        dateMillis = dateMs,
      )
    }

    val tOld = Instant.parse("2025-01-10T10:00:00Z").toEpochMilli()
    val tNew = Instant.parse("2026-05-10T10:00:00Z").toEpochMilli()

    // 1. Higher resolution HEIC beats lower resolution WhatsApp JPG even if JPG is older!
    val heic = fakeFile(2, "Pictures/IMG_4021.heic", 4_200_000L, tNew, w = 4032, h = 3024)
    val waJpg = fakeFile(1, "WhatsApp Images/IMG-20250110-WA0001.jpg", 420_000L, tOld, w = 1600, h = 1200)
    val (r1, reason1) = SmartKeepRanker.rank(listOf(waJpg, heic))
    assertEquals(heic.id, r1[0].id)
    assertEquals(KeepReason.HIGHEST_RES, reason1)

    // 2. Earlier authentic creation date beats newer copy
    val earlier = fakeFile(10, "Documents/contract.pdf", 50_000L, tOld)
    val later = fakeFile(11, "Documents/contract-v2.pdf", 50_000L, tNew)
    val (r2, reason2) = SmartKeepRanker.rank(listOf(later, earlier))
    assertEquals(earlier.id, r2[0].id)
    assertEquals(KeepReason.ORIGINAL_DATE, reason2)

    // 3. Organized folder (Documents/UTM) beats Downloads (1) when dates tie
    val organized = fakeFile(20, "Documents/UTM/budget.xlsx", 80_000L, tOld)
    val inDownloads = fakeFile(19, "Downloads/budget (1).xlsx", 80_000L, tOld)
    val (r3, reason3) = SmartKeepRanker.rank(listOf(inDownloads, organized))
    assertEquals(organized.id, r3[0].id)
    assertEquals(KeepReason.ORGANIZED_FOLDER, reason3)

    // 4. Cleaner filename beats ` (1)` / ` copy` in the same folder
    val clean = fakeFile(30, "Documents/notes.pdf", 40_000L, tOld)
    val suffixed = fakeFile(29, "Documents/notes copy.pdf", 40_000L, tOld)
    val (r4, reason4) = SmartKeepRanker.rank(listOf(suffixed, clean))
    assertEquals(clean.id, r4[0].id)
    assertEquals(KeepReason.CLEANER_NAME, reason4)
  }

  @Test fun checkDuplicatesAmongAndScanSnapshotWorkAcrossAllBuckets() {
    val dataDir = tmpDir("trawl-snap-data")
    val root = tmpDir("trawl-snap-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val now = Instant.parse("2026-12-03T10:00:00Z").toEpochMilli()
    val sixtyDaysAgo = now - 60L * 86_400_000L

    val dupBytes = ByteArray(16_384) { 42 }
    val d1 = File(root, "a.pdf").apply { writeBytes(dupBytes); setLastModified(now) }
    val d2 = File(root, "a (1).pdf").apply { writeBytes(dupBytes); setLastModified(now) }
    val oldShot = File(root, "Screenshot 2026-10-01.png").apply { writeBytes(ByteArray(2048) { 9 }); setLastModified(sixtyDaysAgo) }
    val bigFile = File(root, "archive.mov").apply { writeBytes(ByteArray(4096) { 3 }); setLastModified(now) }

    val r1 = addIndexed(store, d1, FileKind.PDF, dateMs = now)
    val r2 = addIndexed(store, d2, FileKind.PDF, dateMs = now)
    val rShot = addIndexed(store, oldShot, FileKind.SCREENSHOT, dateMs = sixtyDaysAgo)
    val rBig = addIndexed(store, bigFile, FileKind.VIDEO, dateMs = now)

    val scanner = DuplicateScanner(store)
    val among = scanner.checkDuplicatesAmong(listOf(r1, r2, rShot))
    assertEquals(1, among.groups.size)
    assertEquals(setOf(r1.id, r2.id), among.groups[0].items.map { it.file.id }.toSet())

    val snap = scanner.scanSnapshot(oldScreenshotDays = 30, largeFileMinBytes = 3000L, nowMs = now)
    assertEquals(1, snap.exactGroups.size)
    assertEquals(listOf(rShot.id), snap.oldScreenshots.map { it.id })
    assertTrue(rBig.id in snap.largeFiles.map { it.id })
  }

  @Test fun cliTrawlDuplicatesIsReadOnlyRespectsPrivacyAppLockAndScopeGates() {
    assertTrue(MainDispatch.isDirectCli(arrayOf("duplicates", "--json")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("duplicates")))

    val dataDir = tmpDir("trawl-cli-dup-data")
    val allowedDir = tmpDir("trawl-cli-dup-allowed")
    val disallowedDir = tmpDir("trawl-cli-dup-disallowed")

    val payload = ByteArray(20_000) { i -> (i % 251).toByte() }
    val a1 = File(allowedDir, "invoice.pdf").apply { writeBytes(payload) }
    val a2 = File(allowedDir, "invoice (1).pdf").apply { writeBytes(payload) }
    val secret1 = File(allowedDir, "secret-tax.pdf").apply { writeBytes(payload) }
    val outside1 = File(disallowedDir, "personal-copy.pdf").apply { writeBytes(payload) }

    SettingsStore(dataDir).save(
      Settings(
        onboarded = true,
        folders = listOf(allowedDir.absolutePath, disallowedDir.absolutePath),
        mcpEnabled = true,
        mcpAllowedFolders = listOf(allowedDir.absolutePath),
      ),
    )

    val store = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      addIndexed(store, a1, FileKind.PDF)
      addIndexed(store, a2, FileKind.PDF)
      val secRow = addIndexed(store, secret1, FileKind.PDF)
      store.setMarked(secRow.id, true)
      addIndexed(store, outside1, FileKind.PDF)
    } finally {
      store.close()
    }

    fun runCli(backend: StandaloneMcpBackend, vararg args: String): Triple<Int, String, String> {
      val out = ByteArrayOutputStream()
      val err = ByteArrayOutputStream()
      val code = McpCli.execute(args.toList(), backend, PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8))
      return Triple(code, out.toString(Charsets.UTF_8).trim(), err.toString(Charsets.UTF_8).trim())
    }

    val backend = StandaloneMcpBackend(dataDir, enableEmbeddings = false, log = {}).also { closeables += it }

    // 1. JSON output shows ONLY allowed non-sensitive duplicates (zero secret / disallowed leaks!)
    val (cJson, oJson, eJson) = runCli(backend, "duplicates", "--json")
    assertEquals(McpCli.EXIT_OK, cJson, "stderr=$eJson")
    val json = JSONObject(oJson)
    assertTrue(json.getBoolean("readOnly"))
    assertEquals(1, json.getInt("groupCount"))
    assertEquals(1, json.getInt("duplicateFileCount"))
    assertEquals(payload.size.toLong(), json.getLong("reclaimableBytes"))
    assertFalse("secret-tax.pdf" in oJson, "LEAK: sensitive file returned in trawl duplicates")
    assertFalse("personal-copy.pdf" in oJson, "LEAK: disallowed folder file returned in trawl duplicates")
    val items = json.getJSONArray("groups").getJSONObject(0).getJSONArray("items")
    assertEquals(2, items.length())
    assertTrue(items.getJSONObject(0).getBoolean("keepRecommended"))
    assertEquals("invoice.pdf", items.getJSONObject(0).getString("name"))
    assertFalse(items.getJSONObject(1).getBoolean("keepRecommended"))

    // 2. Human output & --help
    val (cHuman, oHuman, _) = runCli(backend, "duplicates")
    assertEquals(McpCli.EXIT_OK, cHuman)
    assertTrue("[KEEP" in oHuman && "[DUP]" in oHuman)
    val (_, helpOut, _) = runCli(backend, "--help")
    assertTrue("trawl duplicates" in helpOut)

    // 3. App Lock active -> EXIT_LOCKED
    val rec = Passphrase.create("correct-horse-battery".toCharArray(), iterations = 1_000)
    PrivacyStore(dataDir).save(PrivacySettings(lockEnabled = true, passphrase = rec))
    val (lockCode, lockOut, _) = runCli(backend, "duplicates", "--json")
    assertEquals(McpCli.EXIT_LOCKED, lockCode)
    assertEquals("", lockOut)

    // 4. MCP OFF -> EXIT_DISABLED
    SettingsStore(dataDir).save(SettingsStore(dataDir).load().copy(mcpEnabled = false))
    val (offCode, offOut, _) = runCli(backend, "duplicates", "--json")
    assertEquals(McpCli.EXIT_DISABLED, offCode)
    assertEquals("", offOut)
  }

  @Test fun cleanKeepPrefsPersistAcrossIndexStoreReopenAndClearCleanly() {
    val dataDir = tmpDir("trawl-keep-prefs-data")
    val root = tmpDir("trawl-keep-prefs-root")
    val idxDir = File(dataDir, "index")
    val now = Instant.parse("2026-12-03T10:00:00Z").toEpochMilli()

    val f1 = File(root, "keep-me-1.pdf").apply { writeBytes(ByteArray(4096) { 11 }); setLastModified(now) }
    val f2 = File(root, "keep-me-2.pdf").apply { writeBytes(ByteArray(4096) { 22 }); setLastModified(now) }

    val id1: Long
    val id2: Long
    val s1 = IndexStore.open(idxDir, log = {})
    try {
      id1 = addIndexed(s1, f1, FileKind.PDF, dateMs = now).id
      id2 = addIndexed(s1, f2, FileKind.PDF, dateMs = now).id
      assertEquals(emptySet(), s1.readCleanKeepPrefs())
      s1.saveCleanKeepPrefs(listOf(id1, id2))
      assertEquals(setOf(id1, id2), s1.readCleanKeepPrefs())
      s1.saveCleanKeepPrefs(emptyList(), removeIds = listOf(id2))
      assertEquals(setOf(id1), s1.readCleanKeepPrefs())
    } finally {
      s1.close()
    }

    // Reopen IndexStore (simulates full app restart) -> clean_keep_prefs MUST persist!
    val s2 = IndexStore.open(idxDir, log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    assertEquals(setOf(id1), s2.readCleanKeepPrefs())
    s2.clearCleanKeepPrefs()
    assertEquals(emptySet(), s2.readCleanKeepPrefs())
  }

  @Test fun protectedFoldersOmitFullyProtectedGroupsPinMixedKeeperAndStaySearchable() {
    val dataDir = tmpDir("trawl-prot-data")
    val root = tmpDir("trawl-prot-root")
    val protectedDir = File(root, "Projects/CoreRepo").apply { mkdirs() }
    val downloadsDir = File(root, "Downloads").apply { mkdirs() }
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val now = Instant.parse("2026-12-03T10:00:00Z").toEpochMilli()
    val oldDate = now - 90L * 86_400_000L

    // (a) Fully protected exact duplicate group -> MUST be omitted from Clean
    val protOnlyPayload = ByteArray(16_384) { 7 }
    val pOnly1 = File(protectedDir, "asset-a.bin").apply { writeBytes(protOnlyPayload); setLastModified(now) }
    val pOnly2 = File(protectedDir, "asset-b.bin").apply { writeBytes(protOnlyPayload); setLastModified(now) }

    // (b) Mixed exact duplicate group (1 in protected folder, 1 in Downloads with earlier date!)
    //     Protected copy MUST be pinned as KEEP (PROTECTED_FOLDER) even if unprotected copy has older date!
    val mixedPayload = ByteArray(16_384) { 19 }
    val pMixed = File(protectedDir, "icon.png").apply { writeBytes(mixedPayload); setLastModified(now) }
    val uMixed = File(downloadsDir, "icon-orig.png").apply { writeBytes(mixedPayload); setLastModified(oldDate) }

    // (c) Protected old screenshot & protected large file -> omitted from Clean, still indexed/searchable!
    val pShot = File(protectedDir, "Screenshot 2026-08-01.png").apply { writeBytes(ByteArray(4096) { 3 }); setLastModified(oldDate) }
    val uShot = File(downloadsDir, "Screenshot 2026-08-02.png").apply { writeBytes(ByteArray(4096) { 4 }); setLastModified(oldDate) }
    val pBig = File(protectedDir, "backup-core.tar").apply { writeBytes(ByteArray(8192) { 5 }); setLastModified(now) }
    val uBig = File(downloadsDir, "movie-dl.mov").apply { writeBytes(ByteArray(8192) { 6 }); setLastModified(now) }

    val rp1 = addIndexed(store, pOnly1, FileKind.OTHER, dateMs = now)
    addIndexed(store, pOnly2, FileKind.OTHER, dateMs = now)
    val rpMixed = addIndexed(store, pMixed, FileKind.IMAGE, dateMs = now)
    val ruMixed = addIndexed(store, uMixed, FileKind.IMAGE, dateMs = oldDate)
    val rpShot = addIndexed(store, pShot, FileKind.SCREENSHOT, dateMs = oldDate)
    val ruShot = addIndexed(store, uShot, FileKind.SCREENSHOT, dateMs = oldDate)
    val rpBig = addIndexed(store, pBig, FileKind.OTHER, dateMs = now)
    val ruBig = addIndexed(store, uBig, FileKind.VIDEO, dateMs = now)

    val scanner = DuplicateScanner(store)
    val snap = scanner.scanSnapshot(
      oldScreenshotDays = 30,
      largeFileMinBytes = 6_000L,
      protectedFolders = setOf(protectedDir.toPath()),
      nowMs = now,
    )

    // (a) Fully protected group omitted -> only the 1 mixed group remains
    assertEquals(1, snap.exactGroups.size)
    val mixedGroup = snap.exactGroups[0]
    assertEquals(listOf(rpMixed.id, ruMixed.id), mixedGroup.items.map { it.file.id })
    assertTrue(mixedGroup.items[0].keepRecommended, "Protected copy must be forced KEEP")
    assertEquals(KeepReason.PROTECTED_FOLDER, mixedGroup.items[0].keepReason)
    assertFalse(mixedGroup.items[1].keepRecommended, "Unprotected copy must remain cleanable extra")

    // (c) Protected screenshot & large file omitted from Clean
    assertEquals(listOf(ruShot.id), snap.oldScreenshots.map { it.id })
    assertTrue(ruBig.id in snap.largeFiles.map { it.id })
    assertFalse(rpBig.id in snap.largeFiles.map { it.id })

    // Protected files MUST still remain indexed & searchable in IndexStore!
    assertTrue(store.fileById(rp1.id) != null)
    assertTrue(store.fileById(rpShot.id) != null)
    assertTrue(store.fileById(rpBig.id) != null)
  }
}
