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
import kotlin.math.sqrt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject
import trawl.desktop.Crawler
import trawl.desktop.MainDispatch
import trawl.desktop.Settings
import trawl.desktop.SettingsStore
import trawl.desktop.mcp.McpCli
import trawl.desktop.mcp.McpProtocolHandler
import trawl.desktop.mcp.StandaloneMcpBackend
import trawl.desktop.privacy.Passphrase
import trawl.desktop.privacy.PrivacySettings
import trawl.desktop.privacy.PrivacyStore

class OrganizeEngineTest {
  private val dirs = ArrayList<File>()
  private val closeables = ArrayList<AutoCloseable>()

  private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @AfterTest fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
    closeables.clear()
    dirs.forEach { it.deleteRecursively() }
    dirs.clear()
  }

  private fun unitVec(vararg values: Float): FloatArray {
    val out = FloatArray(Fp16.DIM)
    var sumSq = 0.0
    for (i in values.indices) {
      out[i] = values[i]
      sumSq += values[i].toDouble() * values[i].toDouble()
    }
    val inv = (1.0 / sqrt(sumSq)).toFloat()
    for (i in values.indices) out[i] *= inv
    return out
  }

  private fun addIndexed(
    store: IndexStore,
    file: File,
    kind: FileKind = FileKind.DOCUMENT,
    dateMs: Long = Instant.parse("2026-05-15T12:00:00Z").toEpochMilli(),
    vec: FloatArray? = null,
    text: String? = null,
    sensitive: Boolean = false,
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
    val segs = ArrayList<Segment>()
    if (text != null) {
      segs += Segment(kind = SegmentKind.CHUNK, modality = Modality.TEXT, text = text, vector = null)
    }
    if (vec != null) {
      val modality = if (kind == FileKind.IMAGE || kind == FileKind.SCREENSHOT) Modality.IMAGE else Modality.TEXT
      val segKind = if (modality == Modality.IMAGE) SegmentKind.IMAGE else SegmentKind.CHUNK
      segs += Segment(kind = segKind, modality = modality, text = null, vector = vec)
    }
    store.saveSegments(id, segs, FileState.UNDERSTOOD)
    if (sensitive) store.setMarked(id, true)
    return store.fileById(id)!!
  }

  @Test fun folderMagnetMatchesExistingOrganizedCentroidAndIgnoresTransientAndProtectedFolders() {
    val dataDir = tmpDir("trawl-org-magnet-data")
    val root = tmpDir("trawl-org-magnet-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val financeDir = File(root, "Documents/Finance").apply { mkdirs() }
    val downloadsDir = File(root, "Downloads").apply { mkdirs() }
    val protectedDir = File(root, "Documents/ProtectedVault").apply { mkdirs() }
    val inboxDir = File(root, "Inbox").apply { mkdirs() }

    // 4 existing files in Finance (axis 0) -> valid magnet profile (minFiles = 4)
    val vFinance = unitVec(1f, 0f, 0f, 0f)
    repeat(4) { i ->
      val f = File(financeDir, "tax_2025_$i.pdf").apply { writeText("finance $i") }
      addIndexed(store, f, FileKind.PDF, vec = vFinance, text = "quarterly tax statement")
    }

    // 4 existing files in transient Downloads (axis 1) -> MUST be excluded from magnet
    val vDownloads = unitVec(0f, 1f, 0f, 0f)
    repeat(4) { i ->
      val f = File(downloadsDir, "dl_$i.pdf").apply { writeText("dl $i") }
      addIndexed(store, f, FileKind.PDF, vec = vDownloads)
    }

    // 4 existing files in protected folder (axis 2) -> MUST be excluded from magnet
    val vProtected = unitVec(0f, 0f, 1f, 0f)
    repeat(4) { i ->
      val f = File(protectedDir, "vault_$i.pdf").apply { writeText("vault $i") }
      addIndexed(store, f, FileKind.PDF, vec = vProtected)
    }

    // Loose inbox files
    val inboxFinance = File(inboxDir, "receipt_march.pdf").apply { writeText("receipt") }
    val inboxDlLike = File(inboxDir, "random_dl.pdf").apply { writeText("random") }
    val inboxProtLike = File(inboxDir, "random_prot.pdf").apply { writeText("random2") }

    val fFin = addIndexed(store, inboxFinance, FileKind.PDF, vec = unitVec(0.99f, 0.14f, 0f, 0f))
    val fDl = addIndexed(store, inboxDlLike, FileKind.PDF, vec = unitVec(0f, 0.99f, 0.14f, 0f))
    val fProt = addIndexed(store, inboxProtLike, FileKind.PDF, vec = unitVec(0f, 0f, 0.99f, 0.14f))

    val plan = OrganizeEngine(store).plan(
      files = listOf(fFin, fDl, fProt),
      sourceLabel = "Inbox",
      destinationRoot = inboxDir.absolutePath,
      strategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
      protectedFolders = listOf(protectedDir.absolutePath),
      sourceFolderPath = inboxDir.absolutePath,
    )

    assertEquals(1, plan.folders.size, "Only Finance should match as Folder Magnet; got ${plan.folders.map { it.name }}")
    val magnet = plan.folders[0]
    assertTrue(magnet.isExistingFolder)
    assertEquals("Finance", magnet.name)
    assertEquals(financeDir.canonicalPath, File(magnet.destDir).canonicalPath)
    assertNotNull(magnet.matchScore)
    assertTrue(magnet.matchScore >= OrganizeEngine.MAGNET_THRESHOLD)
    assertEquals(listOf(fFin.id), magnet.moves.map { it.file.id })

    // The two non-matching singletons (Downloads & Protected were ignored) stay untouched!
    assertEquals(setOf(fDl.id, fProt.id), plan.untouched.map { it.id }.toSet())
  }

  @Test fun zeroLlmClusteringNamesClustersWithCTfIdfAndLeavesOutliersUntouched() {
    val dataDir = tmpDir("trawl-org-cluster-data")
    val root = tmpDir("trawl-org-cluster-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val inbox = File(root, "DesktopDump").apply { mkdirs() }
    val inv1 = addIndexed(
      store,
      File(inbox, "kampala_invoice_jan.pdf").apply { writeText("a") },
      FileKind.PDF,
      vec = unitVec(0.98f, 0.10f, 0f, 0f),
      text = "Kampala solar invoice billing receipt",
    )
    val inv2 = addIndexed(
      store,
      File(inbox, "kampala_invoice_feb.pdf").apply { writeText("b") },
      FileKind.PDF,
      vec = unitVec(0.97f, 0.12f, 0.05f, 0f),
      text = "Kampala solar invoice payment receipt",
    )
    val inv3 = addIndexed(
      store,
      File(inbox, "kampala_invoice_mar.pdf").apply { writeText("c") },
      FileKind.PDF,
      vec = unitVec(0.99f, 0.08f, 0f, 0.02f),
      text = "Kampala invoice utility receipt",
    )

    val saf1 = addIndexed(
      store,
      File(inbox, "serengeti_safari_day1.jpg").apply { writeText("d") },
      FileKind.IMAGE,
      vec = unitVec(0f, 0.99f, 0.08f, 0f),
      text = "Serengeti safari giraffe sunrise",
    )
    val saf2 = addIndexed(
      store,
      File(inbox, "serengeti_safari_day2.jpg").apply { writeText("e") },
      FileKind.IMAGE,
      vec = unitVec(0.05f, 0.98f, 0.10f, 0f),
      text = "Serengeti safari lions acacia",
    )

    val outlier = addIndexed(
      store,
      File(inbox, "lonely_outlier.txt").apply { writeText("f") },
      FileKind.DOCUMENT,
      vec = unitVec(0f, 0f, 1f, 0f),
      text = "completely unrelated topic",
    )
    val noVec = addIndexed(
      store,
      File(inbox, "unembedded_note.txt").apply { writeText("g") },
      FileKind.DOCUMENT,
      vec = null,
    )

    val plan = OrganizeEngine(store).plan(
      files = listOf(inv1, inv2, inv3, saf1, saf2, outlier, noVec),
      sourceLabel = "DesktopDump",
      destinationRoot = inbox.absolutePath,
      strategy = OrganizeStrategy.SIMILAR_ITEMS,
    )

    assertEquals(2, plan.folders.size)
    assertEquals(5, plan.totalMoves)
    assertEquals(setOf(outlier.id, noVec.id), plan.untouched.map { it.id }.toSet())

    val invoiceFolder = plan.folders.first { f -> f.moves.any { it.file.id == inv1.id } }
    assertFalse(invoiceFolder.isExistingFolder)
    assertEquals(setOf(inv1.id, inv2.id, inv3.id), invoiceFolder.moves.map { it.file.id }.toSet())
    assertTrue(
      invoiceFolder.name.contains("Kampala") || invoiceFolder.name.contains("Invoice"),
      "Expected c-TF-IDF cluster name to surface Kampala/Invoice, got: ${invoiceFolder.name}",
    )

    val safariFolder = plan.folders.first { f -> f.moves.any { it.file.id == saf1.id } }
    assertEquals(setOf(saf1.id, saf2.id), safariFolder.moves.map { it.file.id }.toSet())
    assertTrue(
      safariFolder.name.contains("Serengeti") || safariFolder.name.contains("Safari"),
      "Expected c-TF-IDF cluster name to surface Serengeti/Safari, got: ${safariFolder.name}",
    )
  }

  @Test fun allDeterministicStrategiesGroupFilesCleanly() {
    val dataDir = tmpDir("trawl-org-strat-data")
    val root = tmpDir("trawl-org-strat-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val tMay = Instant.parse("2026-05-12T10:00:00Z").toEpochMilli()
    val tNov = Instant.parse("2025-11-04T10:00:00Z").toEpochMilli()

    val photo = addIndexed(store, File(root, "beach.jpg").apply { writeText("img") }, FileKind.IMAGE, dateMs = tMay)
    val shot = addIndexed(store, File(root, "Screen.png").apply { writeText("png") }, FileKind.SCREENSHOT, dateMs = tMay)
    val pdf = addIndexed(store, File(root, "report.pdf").apply { writeText("pdf") }, FileKind.PDF, dateMs = tNov)
    val audio = addIndexed(store, File(root, "voice.m4a").apply { writeText("m4a") }, FileKind.AUDIO, dateMs = tNov)
    val video = addIndexed(store, File(root, "clip.mp4").apply { writeText("mp4") }, FileKind.VIDEO, dateMs = tMay)
    val all = listOf(photo, shot, pdf, audio, video)

    val engine = OrganizeEngine(store)

    val byType = engine.plan(all, "Root", root.absolutePath, OrganizeStrategy.FILE_TYPE)
    assertEquals(setOf("Photos", "Screenshots", "Documents & PDFs", "Audio", "Videos"), byType.folders.map { it.name }.toSet())
    assertEquals(5, byType.totalMoves)

    val byDate = engine.plan(all, "Root", root.absolutePath, OrganizeStrategy.YEAR_MONTH)
    assertEquals(setOf("2026-05", "2025-11"), byDate.folders.map { it.name }.toSet())
    assertEquals(3, byDate.folders.first { it.name == "2026-05" }.moves.size)
    assertEquals(2, byDate.folders.first { it.name == "2025-11" }.moves.size)

    val byTypeDate = engine.plan(all, "Root", root.absolutePath, OrganizeStrategy.TYPE_AND_DATE)
    assertEquals(
      setOf("Photos/2026-05", "Screenshots/2026-05", "Videos/2026-05", "Documents/2025-11", "Audio/2025-11"),
      byTypeDate.folders.map { it.name }.toSet(),
    )
  }

  @Test fun applyEnforcesCollisionSafetyProtectedFoldersSymlinkRefusalSystemRootsAndPreservesEmbeddings() {
    val dataDir = tmpDir("trawl-org-safe-data")
    val root = tmpDir("trawl-org-safe-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val protectedSub = File(root, "Protected").apply { mkdirs() }
    val docsDest = File(root, "Documents & PDFs").apply { mkdirs() }
    val preExisting = File(docsDest, "report.pdf").apply { writeText("ORIGINAL_DO_NOT_OVERWRITE") }

    val srcReport = File(root, "report.pdf").apply { writeText("NEW_MOVED_REPORT") }
    val protectedFile = File(protectedSub, "keep_here.pdf").apply { writeText("protected") }
    val sensitiveFile = File(root, "private_tax.pdf").apply { writeText("secret") }
    val symlinkTarget = File(root, "sym_target.txt").apply { writeText("target") }
    val symlinkFile = File(root, "alias.pdf")
    Files.createSymbolicLink(symlinkFile.toPath(), symlinkTarget.toPath())

    val vec = unitVec(0.6f, 0.8f, 0f, 0f)
    val rowReport = addIndexed(store, srcReport, FileKind.PDF, vec = vec, text = "quarterly audit summary")
    val rowProtected = addIndexed(store, protectedFile, FileKind.PDF)
    val rowSensitive = addIndexed(store, sensitiveFile, FileKind.PDF, sensitive = true)
    val rowSymlink = addIndexed(store, symlinkFile, FileKind.PDF)

    val engine = OrganizeEngine(store)
    val plan = engine.plan(
      files = listOf(rowReport, rowProtected, rowSensitive, rowSymlink),
      sourceLabel = "Root",
      destinationRoot = root.absolutePath,
      strategy = OrganizeStrategy.FILE_TYPE,
      protectedFolders = listOf(protectedSub.absolutePath),
      includeSensitive = false,
    )

    // Protected & sensitive files must stay untouched in the plan.
    assertEquals(setOf(rowProtected.id, rowSensitive.id), plan.untouched.map { it.id }.toSet())

    val res = engine.apply(plan, allowedRoots = listOf(root.absolutePath))
    assertNotNull(res.batchId)
    assertEquals(1, res.movedCount)
    assertEquals(listOf(rowReport.id), res.movedIds)
    // Symlink must be refused cleanly.
    assertEquals(1, res.failedPaths.size)
    assertTrue(res.errors.values.any { "symlink" in it.lowercase() || "non-regular" in it.lowercase() })

    // Zero overwrite: pre-existing report.pdf untouched; moved file got deterministic suffix `report (2).pdf`!
    assertEquals("ORIGINAL_DO_NOT_OVERWRITE", preExisting.readText())
    val suffixed = File(docsDest, "report (2).pdf")
    assertTrue(suffixed.isFile)
    assertEquals("NEW_MOVED_REPORT", suffixed.readText())
    assertFalse(srcReport.exists())
    assertTrue(protectedFile.isFile)
    assertTrue(sensitiveFile.isFile)

    // In-place SQLite update preserved embeddings & OCR segments with ZERO re-indexing!
    val updatedRow = store.fileById(rowReport.id)!!
    assertEquals(suffixed.canonicalFile.toPath().toUri().toString(), updatedRow.uri)
    assertEquals("report (2).pdf", updatedRow.name)
    val keptVecs = store.embeddingVectorsOfFile(rowReport.id)
    assertEquals(1, keptVecs.size)
    assertTrue(SimilarPhotoScanner.dot(vec, keptVecs[0]) > 0.999f, "Expected preserved embedding vector after in-place move")
    val keptText = store.segmentTextsOfFile(rowReport.id, listOf(SegmentKind.CHUNK))
    assertEquals(listOf("quarterly audit summary"), keptText)

    // System root & out-of-allowed-root destinations MUST be refused!
    val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
    val sysRoot = if (isWindows) """C:\Windows""" else "/System"
    val sysTarget = if (isWindows) """C:\Windows\System32\TrawlTest""" else "/System/Library/TrawlTest"
    val badSysPlan = OrganizationPlan(
      sourceLabel = "Bad",
      destinationRoot = sysRoot,
      strategy = OrganizeStrategy.FILE_TYPE,
      folders = listOf(
        ProposedFolder("sys", "System", sysTarget, false, null, listOf(ProposedMove(updatedRow, suffixed.absolutePath, null))),
      ),
      untouched = emptyList(),
      tookMs = 0L,
    )
    val sysRes = engine.apply(badSysPlan)
    assertEquals(0, sysRes.movedCount)
    assertNull(sysRes.batchId)
    assertTrue(sysRes.errors.values.any { "system" in it.lowercase() })

    val outsideDir = tmpDir("trawl-org-outside")
    val badScopePlan = OrganizationPlan(
      sourceLabel = "Out",
      destinationRoot = outsideDir.absolutePath,
      strategy = OrganizeStrategy.FILE_TYPE,
      folders = listOf(
        ProposedFolder("out", "Out", outsideDir.absolutePath, true, null, listOf(ProposedMove(updatedRow, suffixed.absolutePath, null))),
      ),
      untouched = emptyList(),
      tookMs = 0L,
    )
    val scopeRes = engine.apply(badScopePlan, allowedRoots = listOf(root.absolutePath))
    assertEquals(0, scopeRes.movedCount)
    assertNull(scopeRes.batchId)
    assertTrue(scopeRes.errors.values.any { "outside allowed" in it.lowercase() })
    assertTrue(suffixed.isFile, "Refused moves must leave source file intact")
  }

  @Test fun applyAndUndoRoundTripSurvivesIndexStoreReopenAndRemovesOnlyEmptyCreatedDirs() {
    val dataDir = tmpDir("trawl-org-undo-data")
    val root = tmpDir("trawl-org-undo-root")
    val idxDir = File(dataDir, "index")

    val tMay = Instant.parse("2026-05-10T10:00:00Z").toEpochMilli()
    val tNov = Instant.parse("2025-11-10T10:00:00Z").toEpochMilli()
    val photoFile = File(root, "sunset.jpg").apply { writeText("PHOTO_BYTES") }
    val docFile = File(root, "notes.pdf").apply { writeText("DOC_BYTES") }

    val batchId: String
    val photoId: Long
    val docId: Long

    val s1 = IndexStore.open(idxDir, log = {})
    try {
      val pRow = addIndexed(s1, photoFile, FileKind.IMAGE, dateMs = tMay)
      val dRow = addIndexed(s1, docFile, FileKind.PDF, dateMs = tNov)
      photoId = pRow.id
      docId = dRow.id

      val engine = OrganizeEngine(s1)
      val plan = engine.plan(listOf(pRow, dRow), "Root", root.absolutePath, OrganizeStrategy.TYPE_AND_DATE)
      val applied = engine.apply(plan)
      assertEquals(2, applied.movedCount)
      assertNotNull(applied.batchId)
      batchId = applied.batchId
    } finally {
      s1.close()
    }

    val movedPhoto = File(root, "Photos/2026-05/sunset.jpg")
    val movedDoc = File(root, "Documents/2025-11/notes.pdf")
    assertTrue(movedPhoto.isFile)
    assertTrue(movedDoc.isFile)
    assertFalse(photoFile.exists())
    assertFalse(docFile.exists())

    // Drop a user-created file inside Documents/2025-11 so Undo MUST NOT delete that non-empty dir!
    val userExtra = File(root, "Documents/2025-11/user_added.txt").apply { writeText("keep me") }

    // Reopen IndexStore fresh to prove SQLite undo journal survives app restart!
    val reopened = IndexStore.open(idxDir, log = {})
    try {
      val batches = reopened.listOrganizationBatches()
      assertEquals(1, batches.size)
      assertEquals(batchId, batches[0].id)
      assertEquals(2, batches[0].fileCount)
      assertNull(batches[0].undoneAtMs)

      val undo = OrganizeEngine(reopened).undo(batchId)
      assertEquals(2, undo.restoredCount)
      assertTrue(undo.failedPaths.isEmpty(), "Unexpected undo errors: ${undo.errors}")

      // Original files restored with intact content and SQLite URIs restored
      assertTrue(photoFile.isFile)
      assertEquals("PHOTO_BYTES", photoFile.readText())
      assertTrue(docFile.isFile)
      assertEquals("DOC_BYTES", docFile.readText())
      assertEquals(photoFile.canonicalFile.toPath().toUri().toString(), reopened.fileById(photoId)!!.uri)
      assertEquals(docFile.canonicalFile.toPath().toUri().toString(), reopened.fileById(docId)!!.uri)

      // Empty newly-created nested dirs (`Photos/2026-05` AND `Photos`) removed!
      assertFalse(File(root, "Photos/2026-05").exists())
      assertFalse(File(root, "Photos").exists())
      // Non-empty dir preserved with user's extra file untouched!
      assertTrue(userExtra.isFile)
      assertEquals("keep me", userExtra.readText())

      val after = reopened.listOrganizationBatches()
      assertNotNull(after[0].undoneAtMs)
    } finally {
      reopened.close()
    }
  }

  @Test fun moveFilesToFolderRecordsUndoableBatch() {
    val dataDir = tmpDir("trawl-org-manual-data")
    val root = tmpDir("trawl-org-manual-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val f1 = File(root, "a.pdf").apply { writeText("AAA") }
    val row1 = addIndexed(store, f1, FileKind.PDF)
    val target = File(root, "Curated")

    val engine = OrganizeEngine(store)
    val res = engine.moveFilesToFolder(listOf(row1), target.absolutePath, allowedRoots = listOf(root.absolutePath))
    assertEquals(1, res.movedCount)
    assertNotNull(res.batchId)
    assertTrue(File(target, "a.pdf").isFile)
    assertFalse(f1.exists())

    val undo = engine.undo(res.batchId)
    assertEquals(1, undo.restoredCount)
    assertTrue(f1.isFile)
    assertFalse(target.exists())
  }

  @Test fun cleanSimilarThresholdPersistsAndClampsInSettings() {
    val dataDir = tmpDir("trawl-settings-thresh")
    val store = SettingsStore(dataDir)

    assertEquals(Settings.DEFAULT_CLEAN_SIMILAR_THRESHOLD, Settings().cleanSimilarThreshold)

    store.save(Settings(cleanSimilarThreshold = 0.91f))
    assertEquals(0.91f, store.load().cleanSimilarThreshold, 0.0001f)

    store.save(Settings(cleanSimilarThreshold = 0.40f))
    assertEquals(Settings.MIN_CLEAN_SIMILAR_THRESHOLD, store.load().cleanSimilarThreshold, 0.0001f)

    store.save(Settings(cleanSimilarThreshold = 1.25f))
    assertEquals(Settings.MAX_CLEAN_SIMILAR_THRESHOLD, store.load().cleanSimilarThreshold, 0.0001f)

    // Legacy JSON without cleanSimilarThreshold falls back to 0.965f.
    File(dataDir, "settings.json").writeText("""{"onboarded":true,"mcpEnabled":false}""")
    assertEquals(Settings.DEFAULT_CLEAN_SIMILAR_THRESHOLD, store.load().cleanSimilarThreshold, 0.0001f)
  }

  @Test fun cliTrawlOrganizeDryRunApplyUndoAndSecurityGates() {
    assertTrue(MainDispatch.isDirectCli(arrayOf("organize", "/tmp/inbox", "--dry-run")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("organize", "--undo", "org-123")))

    val dataDir = tmpDir("trawl-cli-org-data")
    val allowedDir = tmpDir("trawl-cli-org-allowed")
    val disallowedDir = tmpDir("trawl-cli-org-disallowed")

    val photo = File(allowedDir, "holiday.jpg").apply { writeText("img") }
    val doc = File(allowedDir, "contract.pdf").apply { writeText("pdf") }
    val secret = File(allowedDir, "secret_diary.pdf").apply { writeText("secret") }
    val outside = File(disallowedDir, "other.pdf").apply { writeText("other") }

    SettingsStore(dataDir).save(
      Settings(
        onboarded = true,
        folders = listOf(allowedDir.absolutePath, disallowedDir.absolutePath),
        mcpEnabled = true,
        mcpAllowedFolders = listOf(allowedDir.absolutePath),
      ),
    )

    val s2 = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      addIndexed(s2, photo, FileKind.IMAGE)
      addIndexed(s2, doc, FileKind.PDF)
      addIndexed(s2, secret, FileKind.PDF, sensitive = true)
      addIndexed(s2, outside, FileKind.PDF)
    } finally {
      s2.close()
    }

    fun runCli(backend: StandaloneMcpBackend, vararg args: String): Triple<Int, String, String> {
      val out = ByteArrayOutputStream()
      val err = ByteArrayOutputStream()
      val code = McpCli.execute(args.toList(), backend, PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8))
      return Triple(code, out.toString(Charsets.UTF_8).trim(), err.toString(Charsets.UTF_8).trim())
    }

    val backend = StandaloneMcpBackend(dataDir, enableEmbeddings = false, log = {}).also { closeables += it }

    // 0. MCP JSON-RPC protocol MUST stay 100% read-only (zero organize/mutation tools in tools/list!).
    val rpc = McpProtocolHandler(backend)
    val toolsResp = rpc.handleRequest(JSONObject("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""))!!
    val toolNames = toolsResp.getJSONObject("result").getJSONArray("tools").let { arr ->
      (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }
    }
    assertFalse(toolNames.any { "organize" in it || "move" in it || "delete" in it }, "MCP must remain strictly read-only: $toolNames")

    // 1. Default mode is strictly --dry-run (zero files moved!)
    val (cDry, oDry, eDry) = runCli(backend, "organize", allowedDir.absolutePath, "--by", "type", "--json")
    assertEquals(McpCli.EXIT_OK, cDry, "stderr=$eDry")
    val dryJson = JSONObject(oDry)
    assertEquals("dry-run", dryJson.getString("mode"))
    assertTrue(dryJson.getBoolean("dryRun"))
    assertEquals(2, dryJson.getInt("totalFilesToMove"))
    assertFalse("secret_diary.pdf" in oDry, "LEAK: sensitive file appeared in trawl organize preview")
    assertTrue(photo.isFile && doc.isFile, "Dry-run must not move any files")

    // 2. Reject --dry-run + --apply together and invalid --by
    val (cBoth, _, _) = runCli(backend, "organize", allowedDir.absolutePath, "--dry-run", "--apply")
    assertEquals(McpCli.EXIT_USAGE, cBoth)
    val (cBadBy, _, _) = runCli(backend, "organize", allowedDir.absolutePath, "--by", "bogus")
    assertEquals(McpCli.EXIT_USAGE, cBadBy)

    // 3. Reject disallowed folder
    val (cOut, _, _) = runCli(backend, "organize", disallowedDir.absolutePath, "--by", "type", "--json")
    assertEquals(McpCli.EXIT_NOT_ACCESSIBLE, cOut)

    // 4. Explicit --apply moves allowed non-sensitive files and returns batchId
    val (cApply, oApply, eApply) = runCli(backend, "organize", allowedDir.absolutePath, "--by", "type", "--apply", "--json")
    assertEquals(McpCli.EXIT_OK, cApply, "stderr=$eApply")
    val applyJson = JSONObject(oApply)
    assertEquals("apply", applyJson.getString("mode"))
    assertEquals(2, applyJson.getInt("movedCount"))
    val batchId = applyJson.getString("batchId")
    assertTrue(batchId.startsWith("org-"))
    assertTrue(File(allowedDir, "Photos/holiday.jpg").isFile)
    assertTrue(File(allowedDir, "Documents & PDFs/contract.pdf").isFile)
    assertTrue(secret.isFile, "Sensitive file must NEVER be moved")

    // 5. Explicit --undo restores everything and removes empty created dirs
    val (cUndo, oUndo, eUndo) = runCli(backend, "organize", "--undo", batchId, "--json")
    assertEquals(McpCli.EXIT_OK, cUndo, "stderr=$eUndo")
    val undoJson = JSONObject(oUndo)
    assertEquals("undo", undoJson.getString("mode"))
    assertEquals(2, undoJson.getInt("restoredCount"))
    assertTrue(photo.isFile && doc.isFile)
    assertFalse(File(allowedDir, "Photos").exists())
    assertFalse(File(allowedDir, "Documents & PDFs").exists())

    // 5b. Double-undo refusal: placing a brand-new unrelated file at the old destPath MUST NOT be stolen!
    val recreatedPhotos = File(allowedDir, "Photos").apply { mkdirs() }
    val unrelatedNewPhoto = File(recreatedPhotos, "holiday.jpg").apply { writeText("UNRELATED_NEW_FILE") }
    val (cUndo2, _, _) = runCli(backend, "organize", "--undo", batchId, "--json")
    assertTrue(cUndo2 != McpCli.EXIT_OK, "Second undo of an already-undone batch must fail")
    assertTrue(unrelatedNewPhoto.isFile, "Unrelated file placed later at old destPath must stay untouched")
    assertEquals("UNRELATED_NEW_FILE", unrelatedNewPhoto.readText())
    recreatedPhotos.deleteRecursively()

    // 5c. Undo respects McpScopePolicy: revoking allowedDir from mcpFolders blocks undo!
    val (cApply2, oApply2, _) = runCli(backend, "organize", allowedDir.absolutePath, "--by", "type", "--apply", "--json")
    assertEquals(McpCli.EXIT_OK, cApply2)
    val batchId2 = JSONObject(oApply2).getString("batchId")
    val savedSettings = SettingsStore(dataDir).load()
    SettingsStore(dataDir).save(savedSettings.copy(mcpAllowedFolders = listOf(disallowedDir.absolutePath)))
    val (cScopeBlocked, _, _) = runCli(backend, "organize", "--undo", batchId2, "--json")
    assertTrue(cScopeBlocked != McpCli.EXIT_OK, "Undo outside current MCP folder scope must be blocked")
    assertTrue(File(allowedDir, "Photos/holiday.jpg").isFile, "Scoped-out undo must not move any files")
    SettingsStore(dataDir).save(savedSettings)
    val (cUndoAfterRestore, _, _) = runCli(backend, "organize", "--undo", batchId2, "--json")
    assertEquals(McpCli.EXIT_OK, cUndoAfterRestore)

    // 6. Human output + --help check
    val (cHuman, oHuman, _) = runCli(backend, "organize", allowedDir.absolutePath, "--by", "type")
    assertEquals(McpCli.EXIT_OK, cHuman)
    assertTrue("dry-run" in oHuman)
    val (_, helpOut, _) = runCli(backend, "--help")
    assertTrue("trawl organize" in helpOut)

    // 7. App Lock active -> EXIT_LOCKED
    val rec = Passphrase.create("correct-horse-battery".toCharArray(), iterations = 1_000)
    PrivacyStore(dataDir).save(PrivacySettings(lockEnabled = true, passphrase = rec))
    val (lockCode, lockOut, _) = runCli(backend, "organize", allowedDir.absolutePath, "--by", "type", "--json")
    assertEquals(McpCli.EXIT_LOCKED, lockCode)
    assertEquals("", lockOut)

    // 8. MCP OFF -> EXIT_DISABLED
    SettingsStore(dataDir).save(SettingsStore(dataDir).load().copy(mcpEnabled = false))
    val (offCode, offOut, _) = runCli(backend, "organize", allowedDir.absolutePath, "--by", "type", "--json")
    assertEquals(McpCli.EXIT_DISABLED, offCode)
    assertEquals("", offOut)
  }

  @Test fun streamingFolderCentroidsAndSelectSimilarRespectSegmentCapsAndLimit() {
    val dataDir = tmpDir("trawl-org-stream-data")
    val root = tmpDir("trawl-org-stream-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val reportsDir = File(root, "Documents/LongReports").apply { mkdirs() }
    val inboxDir = File(root, "Inbox").apply { mkdirs() }
    val signalVec = unitVec(1f, 0f, 0f, 0f)
    val tailNoiseVec = unitVec(0f, 0f, 0f, 1f)

    // 4 multi-segment PDFs with 40 segments each: first 4 segments carry topic signal, trailing 36 are orthogonal noise.
    val reportIds = ArrayList<Long>()
    repeat(4) { idx ->
      val f = File(reportsDir, "annual_report_$idx.pdf").apply { writeText("report $idx") }
      val p = f.toPath().toAbsolutePath().normalize()
      val ts = Instant.parse("2026-06-0${idx + 1}T10:00:00Z").toEpochMilli()
      store.upsertFromCrawl(
        listOf(
          CrawlRecord(
            volume = Crawler.VOLUME,
            mediaStoreId = Crawler.idOf(p),
            uri = p.toUri().toString(),
            relativePath = "LongReports/",
            name = f.name,
            kind = FileKind.PDF,
            mimeType = null,
            sizeBytes = f.length(),
            modifiedMillis = ts,
            dateMillis = ts,
          ),
        ),
      )
      var id = -1L
      store.read { db -> db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", Crawler.VOLUME, p.toUri().toString()) { id = it.getLong(0) } }
      val segs = (0 until 40).map { sIdx ->
        Segment(SegmentKind.CHUNK, Modality.TEXT, text = null, vector = if (sIdx < 4) signalVec else tailNoiseVec)
      }
      store.saveSegments(id, segs, FileState.UNDERSTOOD)
      reportIds += id
    }

    // 1. embeddingVectorsOfFile strictly caps reads at maxSegments!
    assertEquals(5, store.embeddingVectorsOfFile(reportIds[0], maxSegments = 5).size)
    assertEquals(24, store.embeddingVectorsOfFile(reportIds[0]).size)

    // 2. folderCentroids streams in constant memory with maxSegmentsPerFile=4 (sees pure signal, ignoring 36 trailing segments!).
    val centroids = store.folderCentroids(minFiles = 3, maxFilesPerFolder = 3, maxSegmentsPerFile = 4)
    assertEquals(1, centroids.size)
    assertEquals("LongReports", centroids[0].folderName)
    assertEquals(4, centroids[0].fileCount)
    assertTrue(SimilarPhotoScanner.dot(centroids[0].vector, signalVec) > 0.99f, "Expected centroid aligned to capped first 4 segments")

    // 3. selectSimilar streams in constant memory and respects bounded top-K limit!
    val seedFile = addIndexed(
      store,
      File(inboxDir, "seed_photo.jpg").apply { writeText("seed") },
      FileKind.IMAGE,
      vec = unitVec(0.99f, 0.14f, 0f, 0f),
    )
    val matches = SimilarPhotoScanner(store).selectSimilar(
      seed = seedFile,
      minSimilarity = 0.88f,
      sameKindOnly = false,
      limit = 2,
    )
    assertEquals(2, matches.size, "Streaming top-K heap must bound results strictly to limit=2")
    assertTrue(matches.all { it.file.id in reportIds && it.similarity >= 0.95f })
  }

  private fun coneVec(topicAxis: Int, coneWeight: Float = 0.85f, jitterAxis: Int = -1, jitter: Float = 0f): FloatArray {
    val out = FloatArray(Fp16.DIM)
    out[0] = coneWeight
    out[topicAxis] = 0.52f
    if (jitterAxis > 0 && jitter != 0f) out[jitterAxis] += jitter
    var sumSq = 0.0
    for (v in out) sumSq += v.toDouble() * v.toDouble()
    val inv = (1.0 / sqrt(sumSq)).toFloat()
    for (i in out.indices) out[i] *= inv
    return out
  }

  @Test fun anisotropicConeClusteringSeparatesTopicsAndPrunesOutliers() {
    val dataDir = tmpDir("trawl-org-cone-data")
    val root = tmpDir("trawl-org-cone-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val inbox = File(root, "Downloads").apply { mkdirs() }

    // All vectors sit in a tight anisotropy cone (||μ|| ≈ 0.84, raw pairwise dot >= 0.72 even across unrelated topics!).
    val s1 = addIndexed(store, File(inbox, "solar_invoice_jan.pdf").apply { writeText("a") }, FileKind.PDF, vec = coneVec(1, jitterAxis = 10, jitter = 0.02f), text = "solar invoice billing")
    val s2 = addIndexed(store, File(inbox, "solar_invoice_feb.pdf").apply { writeText("b") }, FileKind.PDF, vec = coneVec(1, jitterAxis = 11, jitter = 0.02f), text = "solar invoice payment")
    val s3 = addIndexed(store, File(inbox, "solar_invoice_mar.pdf").apply { writeText("c") }, FileKind.PDF, vec = coneVec(1, jitterAxis = 12, jitter = 0.02f), text = "solar invoice statement")

    val t1 = addIndexed(store, File(inbox, "nairobi_flight_ticket.pdf").apply { writeText("d") }, FileKind.PDF, vec = coneVec(2, jitterAxis = 13, jitter = 0.02f), text = "nairobi flight boarding pass")
    val t2 = addIndexed(store, File(inbox, "nairobi_flight_hotel.pdf").apply { writeText("e") }, FileKind.PDF, vec = coneVec(2, jitterAxis = 14, jitter = 0.02f), text = "nairobi flight itinerary")
    val t3 = addIndexed(store, File(inbox, "nairobi_flight_receipt.pdf").apply { writeText("f") }, FileKind.PDF, vec = coneVec(2, jitterAxis = 15, jitter = 0.02f), text = "nairobi flight confirmation")

    val o1 = addIndexed(store, File(inbox, "random_recipe.pdf").apply { writeText("g") }, FileKind.PDF, vec = coneVec(3), text = "banana bread recipe")
    val o2 = addIndexed(store, File(inbox, "gym_membership.pdf").apply { writeText("h") }, FileKind.PDF, vec = coneVec(4), text = "fitness club renewal")

    val plan = OrganizeEngine(store).plan(
      files = listOf(s1, s2, s3, t1, t2, t3, o1, o2),
      sourceLabel = "Downloads",
      destinationRoot = inbox.absolutePath,
      strategy = OrganizeStrategy.SIMILAR_ITEMS,
    )

    assertEquals(2, plan.folders.size, "Mean-centered UPGMA must split anisotropic cone into 2 crisp clusters; got ${plan.folders.map { it.name }}")
    assertEquals(setOf(o1.id, o2.id), plan.untouched.map { it.id }.toSet(), "Unrelated cone files must stay untouched")

    val solar = plan.folders.first { f -> f.moves.any { it.file.id == s1.id } }
    val flight = plan.folders.first { f -> f.moves.any { it.file.id == t1.id } }
    assertEquals(setOf(s1.id, s2.id, s3.id), solar.moves.map { it.file.id }.toSet())
    assertEquals(setOf(t1.id, t2.id, t3.id), flight.moves.map { it.file.id }.toSet())
    // Natural bigram naming with zero duplicated words
    assertEquals(solar.name.split(" ").map { it.lowercase() }.distinct().size, solar.name.split(" ").size)
    assertTrue("Solar" in solar.name && "Invoice" in solar.name, "Expected Solar Invoice, got ${solar.name}")
    assertTrue("Nairobi" in flight.name && ("Travel" in flight.name || "Flight" in flight.name), "Expected Nairobi Travel/Flight, got ${flight.name}")
  }

  @Test fun modalityIsolationKeepsSoundAndTextVisionStrictlySeparate() {
    val dataDir = tmpDir("trawl-org-mod-data")
    val root = tmpDir("trawl-org-mod-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val inbox = File(root, "Inbox").apply { mkdirs() }

    val identicalVec = unitVec(1f, 0f, 0f, 0f)
    fun addWithModality(name: String, kind: FileKind, modality: Modality, segKind: SegmentKind): IndexedFile {
      val f = File(inbox, name).apply { writeText(name) }
      val p = f.toPath().toAbsolutePath().normalize()
      val ts = Instant.parse("2026-07-01T10:00:00Z").toEpochMilli()
      store.upsertFromCrawl(
        listOf(
          CrawlRecord(
            volume = Crawler.VOLUME,
            mediaStoreId = Crawler.idOf(p),
            uri = p.toUri().toString(),
            relativePath = "Inbox/",
            name = f.name,
            kind = kind,
            mimeType = null,
            sizeBytes = f.length(),
            modifiedMillis = ts,
            dateMillis = ts,
          ),
        ),
      )
      var id = -1L
      store.read { db -> db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", Crawler.VOLUME, p.toUri().toString()) { id = it.getLong(0) } }
      store.saveSegments(id, listOf(Segment(segKind, modality, text = null, vector = identicalVec)), FileState.UNDERSTOOD)
      return store.fileById(id)!!
    }

    val d1 = addWithModality("budget_q1.pdf", FileKind.PDF, Modality.TEXT, SegmentKind.CHUNK)
    val d2 = addWithModality("budget_q2.pdf", FileKind.PDF, Modality.TEXT, SegmentKind.CHUNK)
    val a1 = addWithModality("podcast_ep1.m4a", FileKind.AUDIO, Modality.SOUND, SegmentKind.SOUND)
    val a2 = addWithModality("podcast_ep2.m4a", FileKind.AUDIO, Modality.SOUND, SegmentKind.SOUND)

    val plan = OrganizeEngine(store).plan(
      files = listOf(d1, d2, a1, a2),
      sourceLabel = "Inbox",
      destinationRoot = inbox.absolutePath,
      strategy = OrganizeStrategy.SIMILAR_ITEMS,
    )

    assertEquals(2, plan.folders.size, "Modality isolation must never mix sound and text_vision even with identical vectors")
    val docCluster = plan.folders.first { f -> f.moves.any { it.file.id == d1.id } }
    val soundCluster = plan.folders.first { f -> f.moves.any { it.file.id == a1.id } }
    assertEquals(setOf(d1.id, d2.id), docCluster.moves.map { it.file.id }.toSet())
    assertEquals(setOf(a1.id, a2.id), soundCluster.moves.map { it.file.id }.toSet())
  }

  @Test fun folderMagnetRejectsUncohesiveJunkKindMismatchAndLowMarginCandidates() {
    val dataDir = tmpDir("trawl-org-mag2-data")
    val root = tmpDir("trawl-org-mag2-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val financeDir = File(root, "Documents/Finance").apply { mkdirs() }
    val legalDir = File(root, "Documents/Legal").apply { mkdirs() }
    val photosDir = File(root, "Pictures/SafariTrip").apply { mkdirs() }
    val researchDir = File(root, "Documents/Research").apply { mkdirs() }
    val chaoticDir = File(root, "Documents/ChaoticDump").apply { mkdirs() }
    val junkDir = File(root, "Projects/app/node_modules/pkg").apply { mkdirs() }
    val inboxDir = File(root, "Inbox").apply { mkdirs() }

    // 4+ cohesive folders in an anisotropic cone so corpus mean-centering activates!
    repeat(4) { i ->
      addIndexed(store, File(financeDir, "tax_$i.pdf").apply { writeText("f$i") }, FileKind.PDF, vec = coneVec(1, jitterAxis = 20 + i, jitter = 0.02f))
      addIndexed(store, File(legalDir, "nda_$i.pdf").apply { writeText("l$i") }, FileKind.PDF, vec = coneVec(2, jitterAxis = 25 + i, jitter = 0.02f))
      addIndexed(store, File(photosDir, "lion_$i.jpg").apply { writeText("p$i") }, FileKind.IMAGE, vec = coneVec(3, jitterAxis = 30 + i, jitter = 0.02f))
      addIndexed(store, File(researchDir, "paper_$i.pdf").apply { writeText("r$i") }, FileKind.PDF, vec = coneVec(4, jitterAxis = 35 + i, jitter = 0.02f))
      // Junk node_modules folder (cohesive on axis 5) -> MUST be filtered out before profiling!
      addIndexed(store, File(junkDir, "mod_$i.pdf").apply { writeText("j$i") }, FileKind.PDF, vec = coneVec(5, jitterAxis = 40 + i, jitter = 0.01f))
    }
    // Uncohesive chaotic folder: 4 orthogonal topic axes inside the cone -> cohesion << 0.35 -> MUST be rejected!
    addIndexed(store, File(chaoticDir, "mix_1.pdf").apply { writeText("m1") }, FileKind.PDF, vec = coneVec(6))
    addIndexed(store, File(chaoticDir, "mix_2.pdf").apply { writeText("m2") }, FileKind.PDF, vec = coneVec(7))
    addIndexed(store, File(chaoticDir, "mix_3.pdf").apply { writeText("m3") }, FileKind.PDF, vec = coneVec(8))
    addIndexed(store, File(chaoticDir, "mix_4.pdf").apply { writeText("m4") }, FileKind.PDF, vec = coneVec(9))

    // Verify folderProfiles filtered out node_modules and activated centering
    val profRes = store.desktopFolderProfiles(excludePrefix = inboxDir.absolutePath)
    assertNotNull(profRes.corpusMean, "Expected anisotropic corpus mean-centering to activate")
    assertFalse(profRes.profiles.any { "node_modules" in it.folderPath }, "node_modules must be filtered out of folderProfiles")

    // Verify cross-platform junk filter: temp/Desktop ancestors allowed for organized subfolders, transient leaves & build dirs rejected!
    assertFalse(IndexStore.isJunkFolderForMagnet("/tmp/x/Invoices"))
    assertFalse(IndexStore.isJunkFolderForMagnet("""C:\Users\ci\AppData\Local\Temp\x\Invoices"""))
    assertFalse(IndexStore.isJunkFolderForMagnet("/Users/u/Desktop/Client Projects"))
    assertTrue(IndexStore.isJunkFolderForMagnet("/Users/u/Desktop"))
    assertTrue(IndexStore.isJunkFolderForMagnet("/Users/u/Downloads"))
    assertTrue(IndexStore.isJunkFolderForMagnet("/Users/u/proj/node_modules/pkg"))
    assertTrue(IndexStore.isJunkFolderForMagnet("/Users/u/Documents/.hidden"))
    assertTrue(IndexStore.isJunkFolderForMagnet("/Users/u/Documents/_working/notes"))

    // Inbox test candidates:
    // 1. Clean Finance PDF -> MUST magnet to Finance
    val clearFin = addIndexed(store, File(inboxDir, "q4_tax_receipt.pdf").apply { writeText("x") }, FileKind.PDF, vec = coneVec(1, jitterAxis = 45, jitter = 0.02f))
    // 2. Ambiguous PDF halfway between Finance (axis 1) & Legal (axis 2) -> margin < 0.05 -> MUST NOT magnet!
    val midVec = FloatArray(Fp16.DIM).apply {
      this[0] = 0.85f; this[1] = 0.36f; this[2] = 0.36f
      val inv = (1.0 / sqrt(0.85 * 0.85 + 0.36 * 0.36 + 0.36 * 0.36)).toFloat()
      this[0] *= inv; this[1] *= inv; this[2] *= inv
    }
    val ambiguous = addIndexed(store, File(inboxDir, "tax_nda_hybrid.pdf").apply { writeText("y") }, FileKind.PDF, vec = midVec)
    // 3. Kind mismatch: PDF with SafariTrip image vector -> dominantCoarseKinds is {IMG}, MUST NOT magnet!
    val wrongKind = addIndexed(store, File(inboxDir, "safari_doc.pdf").apply { writeText("z") }, FileKind.PDF, vec = coneVec(3, jitterAxis = 46, jitter = 0.01f))
    // 4. Vector matching node_modules (axis 5) -> MUST NOT magnet!
    val junkMatch = addIndexed(store, File(inboxDir, "pkg_spec.pdf").apply { writeText("w") }, FileKind.PDF, vec = coneVec(5, jitterAxis = 47, jitter = 0.01f))

    val plan = OrganizeEngine(store).plan(
      files = listOf(clearFin, ambiguous, wrongKind, junkMatch),
      sourceLabel = "Inbox",
      destinationRoot = inboxDir.absolutePath,
      strategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
      sourceFolderPath = inboxDir.absolutePath,
    )

    val magnets = plan.folders.filter { it.isExistingFolder }
    assertEquals(1, magnets.size, "Only Finance should match as magnet; got ${magnets.map { it.name }}")
    assertEquals("Finance", magnets[0].name)
    assertEquals(listOf(clearFin.id), magnets[0].moves.map { it.file.id })
    assertTrue(ambiguous.id !in magnets.flatMap { it.moves.map { m -> m.file.id } }, "Low-margin ambiguous file must be rejected")
    assertTrue(wrongKind.id !in magnets.flatMap { it.moves.map { m -> m.file.id } }, "Kind-mismatched PDF must not magnet into IMG folder")
    assertTrue(junkMatch.id !in magnets.flatMap { it.moves.map { m -> m.file.id } }, "Junk node_modules folder must never be a magnet")
  }

  @Test fun unembeddedScreenshotsAndWhatsappMediaFallbackIntoCleanFolders() {
    val dataDir = tmpDir("trawl-org-unemb-data")
    val root = tmpDir("trawl-org-unemb-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val inbox = File(root, "Inbox").apply { mkdirs() }

    val sh1 = addIndexed(store, File(inbox, "Screen Shot 2026-08-01.png").apply { writeText("1") }, FileKind.SCREENSHOT, vec = null)
    val sh2 = addIndexed(store, File(inbox, "Screen Shot 2026-08-02.png").apply { writeText("2") }, FileKind.SCREENSHOT, vec = null)
    val wa1 = addIndexed(store, File(inbox, "WhatsApp Image 2026-08-01.jpeg").apply { writeText("3") }, FileKind.IMAGE, vec = null)
    val wa2 = addIndexed(store, File(inbox, "WhatsApp Video 2026-08-02.mp4").apply { writeText("4") }, FileKind.VIDEO, vec = null)
    val solo = addIndexed(store, File(inbox, "lonely.txt").apply { writeText("5") }, FileKind.DOCUMENT, vec = null)

    val plan = OrganizeEngine(store).plan(
      files = listOf(sh1, sh2, wa1, wa2, solo),
      sourceLabel = "Inbox",
      destinationRoot = inbox.absolutePath,
      strategy = OrganizeStrategy.SIMILAR_ITEMS,
    )

    assertEquals(setOf("Screenshots", "WhatsApp Media"), plan.folders.map { it.name }.toSet())
    assertEquals(setOf(sh1.id, sh2.id), plan.folders.first { it.name == "Screenshots" }.moves.map { it.file.id }.toSet())
    assertEquals(setOf(wa1.id, wa2.id), plan.folders.first { it.name == "WhatsApp Media" }.moves.map { it.file.id }.toSet())
    assertEquals(listOf(solo.id), plan.untouched.map { it.id })
  }

  @Test fun folderNamerRejectsGibberishIdsProtectsMediaFromTranscriptNoiseAndDeduplicatesStems() {
    fun fakeFile(id: Long, name: String, kind: FileKind = FileKind.PDF): IndexedFile = IndexedFile(
      id = id,
      uri = "file:///Users/demo/Downloads/$name",
      name = name,
      relativePath = "Downloads/",
      mimeType = null,
      kind = kind,
      sizeBytes = 50_000L,
      modifiedMillis = 1_780_000_000_000L,
      dateMillis = 1_780_000_000_000L,
    )

    // 1. Gibberish / random ID filter unit checks
    for (bad in listOf("g260731", "nib001261119", "wa0026", "EDOIGYGN", "edoigygn", "kdmlxhv", "llpk", "aaabbb", "xtrpqm")) {
      assertTrue(OrganizeEngine.looksLikeIdOrGibberish(bad), "Expected gibberish/ID rejection for '$bad'")
    }
    for (good in listOf(
      "ADGM", "KYC", "AML", "CV", "AI", "Anthropic", "Kampala", "Crane", "Receipt", "Travel",
      "flight", "flights", "contracts", "charts", "grants", "sports", "growth", "spring",
      "church", "french", "prints", "tracks", "stocks", "skills", "brands", "plants", "trends", "shorts", "scripts",
    )) {
      assertFalse(OrganizeEngine.looksLikeIdOrGibberish(good), "Expected valid word '$good' to be accepted")
    }
    for (kw in OrganizeEngine.ALL_ARCHETYPE_KEYWORDS) {
      assertFalse(OrganizeEngine.looksLikeIdOrGibberish(kw), "Archetype keyword '$kw' must never be flagged as gibberish")
    }

    // 2a. Mixed-vendor invoices with random Stripe/account IDs -> clean "Receipts & Invoices" (never "Edoigygn" or "Receipt Receipts & Invoices")
    val mixedReceiptsCluster = listOf(
      fakeFile(1, "Invoice-EDOIGYGN-0006.pdf"),
      fakeFile(2, "Receipt-KDMLXHVA-0009.pdf"),
      fakeFile(3, "Payment-G260731.pdf"),
      fakeFile(4, "Billing-XTRPQM-002.pdf"),
    )
    // 2b. Vendor-specific invoices with random Stripe IDs -> "Anthropic — Receipts & Invoices"
    val vendorReceiptsCluster = listOf(
      fakeFile(5, "Invoice-EDOIGYGN-0006.pdf"),
      fakeFile(6, "Invoice-EDOIGYGN-0007.pdf"),
      fakeFile(7, "Receipt-EDOIGYGN-0008.pdf"),
    )
    // 3. Pure VIDEO cluster with noisy Whisper transcript chatter -> "Video Clips" (never "Kilogram Yeah Messi")
    val videoCluster = listOf(
      fakeFile(11, "VID-20260801-WA0026.mp4", FileKind.VIDEO),
      fakeFile(12, "VID-20260802-WA0027.mp4", FileKind.VIDEO),
      fakeFile(13, "VID-20260803-WA0028.mp4", FileKind.VIDEO),
      fakeFile(14, "VID-20260804-WA0029.mp4", FileKind.VIDEO),
    )
    // 4. Pure AUDIO cluster with noisy chatter -> "Audio & Voice Clips"
    val audioCluster = listOf(
      fakeFile(21, "AUD-20260801-WA0011.m4a", FileKind.AUDIO),
      fakeFile(22, "AUD-20260802-WA0012.m4a", FileKind.AUDIO),
      fakeFile(23, "AUD-20260803-WA0013.m4a", FileKind.AUDIO),
    )
    // 5. Travel bookings with plural overlap ("Booking" / "Bookings") -> "Travel & Bookings" (NO redundant prefix!)
    val travelCluster = listOf(
      fakeFile(31, "Booking_Confirmation_Kigali.pdf"),
      fakeFile(32, "Flight_Itinerary_Entebbe.pdf"),
      fakeFile(33, "Hotel_Bookings_Receipt.pdf"),
      fakeFile(34, "Boarding_Pass_Airlines.pdf"),
    )
    // 6. Official letters sharing a distinct non-redundant entity ("Crane Labs") -> "Crane Labs — Official Letters"
    val lettersCluster = listOf(
      fakeFile(41, "CraneLabs_Introduction_Letter_Signed.pdf"),
      fakeFile(42, "CraneLabs_Embassy_Letter.pdf"),
      fakeFile(43, "CraneLabs_Employment_Reference_Letter.pdf"),
    )
    // 7. Legal cluster with CamelCase + acronyms
    val legalCluster = listOf(
      fakeFile(51, "ADGM_ShareholderResolution.pdf"),
      fakeFile(52, "ADGM_ArticlesOfIncorporation.pdf"),
      fakeFile(53, "ADGM_CompliancePolicy.pdf"),
    )

    val snippets = mapOf(
      1L to "Billing invoice subtotal VAT paid balance invalid fail",
      2L to "Payment receipt billing invoice paid",
      3L to "Tax payment receipt paid",
      4L to "Invoice subtotal VAT paid",
      5L to "Anthropic billing invoice subtotal VAT paid",
      6L to "Anthropic billing invoice subtotal VAT paid",
      7L to "Anthropic payment receipt billing paid",
      11L to "kilogram yeah messi okay hello please list anticipated",
      12L to "kilogram yeah messi okay hello please list anticipated",
      13L to "kilogram yeah messi okay hello please list anticipated",
      14L to "kilogram yeah messi okay hello please list anticipated",
      21L to "yeah okay hello please list anticipated",
      22L to "yeah okay hello please list anticipated",
      23L to "yeah okay hello please list anticipated",
      31L to "Hotel booking confirmation itinerary travel",
      32L to "Flight ticket airport boarding pass itinerary",
      33L to "Agoda hotel bookings itinerary",
      34L to "Airlines boarding pass flight ticket",
      41L to "Crane Labs introduction letter signed",
      42L to "Crane Labs embassy introduction letter",
      43L to "Crane Labs employment reference letter",
      51L to "ADGM shareholder resolution governance legal",
      52L to "ADGM articles incorporation legal compliance",
      53L to "ADGM AML CTF compliance policy legal",
    )

    val names = OrganizeEngine.nameClustersByCTfIdf(
      clusters = listOf(mixedReceiptsCluster, vendorReceiptsCluster, videoCluster, audioCluster, travelCluster, lettersCluster, legalCluster),
      snippets = snippets,
    )

    assertEquals("Receipts & Invoices", names[0], "Mixed receipts must reject EDOIGYGN/KDMLXHVA and avoid redundant 'Receipt' prefix; got ${names[0]}")
    assertEquals("Anthropic — Receipts & Invoices", names[1], "Vendor receipts should surface clean vendor without EDOIGYGN; got ${names[1]}")
    assertEquals("Video Clips", names[2], "Pure video cluster must ignore Whisper prose chatter; got ${names[2]}")
    assertEquals("Audio & Voice Clips", names[3], "Pure audio cluster must ignore transcript chatter; got ${names[3]}")
    assertEquals("Travel & Bookings", names[4], "Travel bookings must deduplicate plural stems ('Booking' vs 'Bookings'); got ${names[4]}")
    assertEquals("Crane Labs — Official Letters", names[5], "Shared non-redundant entity should prepend cleanly; got ${names[5]}")
    assertEquals("Legal & Governance", names[6], "ADGM is in Legal archetype keywords so must not redundantly repeat; got ${names[6]}")
  }

  @Test fun mixedDimensionSameNameClustersMergeWithoutCrashAndPreserveNativeScores() {
    val dataDir = tmpDir("trawl-org-mixdim-data")
    val root = tmpDir("trawl-org-mixdim-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val inbox = File(root, "Inbox").apply { mkdirs() }

    // Two 768-D screenshots (text_vision space) and two 512-D screenshots (different embedding space) both resolving to "Screenshots".
    fun vecOfDim(dim: Int, axis: Int): FloatArray = FloatArray(dim).apply { this[axis] = 1f }
    val f768a = addIndexed(store, File(inbox, "Screen Shot 2026-08-01.png").apply { writeText("a") }, FileKind.SCREENSHOT, vec = null)
    val f768b = addIndexed(store, File(inbox, "Screen Shot 2026-08-02.png").apply { writeText("b") }, FileKind.SCREENSHOT, vec = null)
    val f512a = addIndexed(store, File(inbox, "Screen Shot 2026-08-03.png").apply { writeText("c") }, FileKind.SCREENSHOT, vec = null)
    val f512b = addIndexed(store, File(inbox, "Screen Shot 2026-08-04.png").apply { writeText("d") }, FileKind.SCREENSHOT, vec = null)

    val embeddings = mapOf(
      f768a.id to IndexStore.FileSpaceEmbedding("text_vision", vecOfDim(768, 0)),
      f768b.id to IndexStore.FileSpaceEmbedding("text_vision", vecOfDim(768, 0)),
      f512a.id to IndexStore.FileSpaceEmbedding("clip_visual", vecOfDim(512, 1)),
      f512b.id to IndexStore.FileSpaceEmbedding("clip_visual", vecOfDim(512, 1)),
    )

    val outcome = OrganizeEngine(store).clusterFiles(
      files = listOf(f768a, f768b, f512a, f512b),
      spaceEmbeddings = embeddings,
      minClusterSize = 2,
    )
    assertEquals(1, outcome.clusters.size, "Same-name 'Screenshots' clusters from different spaces must merge cleanly")
    val merged = outcome.clusters.single()
    assertEquals("Screenshots", merged.name)
    assertEquals(4, merged.files.size)
    assertEquals(4, merged.memberScores.size)
    assertTrue(merged.memberScores.all { it >= 0.99f }, "Each member must keep its native-space score: ${merged.memberScores.toList()}")
    assertEquals(0f, SimilarPhotoScanner.dot(vecOfDim(768, 0), vecOfDim(512, 0)), "Cross-dim dot must return 0f safely instead of throwing")
  }

  @Test fun existingChildSubfolderActsAsMagnetAndExistingDestSetsIsExistingFolderTrue() {
    val dataDir = tmpDir("trawl-org-childmag-data")
    val root = tmpDir("trawl-org-childmag-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val downloads = File(root, "Downloads").apply { mkdirs() }
    val receiptsSub = File(downloads, "Receipts & Invoices").apply { mkdirs() }
    val existingShots = File(downloads, "Screenshots").apply { mkdirs() }

    // 4 existing files inside Downloads/Receipts & Invoices (axis 0) -> MUST act as a live Folder Magnet when organizing Downloads!
    val vReceipts = unitVec(1f, 0f, 0f, 0f)
    repeat(4) { i ->
      val f = File(receiptsSub, "receipt_2026_$i.pdf").apply { writeText("receipt $i") }
      addIndexed(store, f, FileKind.PDF, vec = vReceipts, text = "invoice receipt paid subtotal")
    }

    // Loose file in Downloads matching axis 0 -> pulled into existing Downloads/Receipts & Invoices via Magnet!
    val looseReceipt = addIndexed(
      store,
      File(downloads, "new_invoice.pdf").apply { writeText("inv") },
      FileKind.PDF,
      vec = unitVec(0.99f, 0.05f, 0f, 0f),
      text = "invoice receipt paid",
    )
    // 2 un-embedded screenshots in Downloads when Downloads/Screenshots already exists -> isExistingFolder = true!
    val sh1 = addIndexed(store, File(downloads, "Screen Shot 2026-09-01.png").apply { writeText("s1") }, FileKind.SCREENSHOT, vec = null)
    val sh2 = addIndexed(store, File(downloads, "Screen Shot 2026-09-02.png").apply { writeText("s2") }, FileKind.SCREENSHOT, vec = null)

    val plan = OrganizeEngine(store).plan(
      files = listOf(looseReceipt, sh1, sh2),
      sourceLabel = "Downloads",
      destinationRoot = downloads.absolutePath,
      strategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
      sourceFolderPath = downloads.absolutePath,
    )

    val receiptsFolder = plan.folders.firstOrNull { it.name == "Receipts & Invoices" }
    assertNotNull(receiptsFolder, "Expected Downloads/Receipts & Invoices child subfolder to act as Folder Magnet; got ${plan.folders.map { it.name }}")
    assertTrue(receiptsFolder.isExistingFolder, "Magnet child subfolder must be flagged isExistingFolder = true")
    assertEquals(receiptsSub.canonicalPath, File(receiptsFolder.destDir).canonicalPath)
    assertEquals(listOf(looseReceipt.id), receiptsFolder.moves.map { it.file.id })

    val shotsFolder = plan.folders.firstOrNull { it.name == "Screenshots" }
    assertNotNull(shotsFolder, "Expected Screenshots folder")
    assertTrue(shotsFolder.isExistingFolder, "Pre-existing destination directory (${existingShots.path}) must set isExistingFolder = true")
  }

  @Test fun unembeddedInstallersAndArchivesGroupIntoCleanBucketsAndRespectExistingDirs() {
    val dataDir = tmpDir("trawl-org-clutter-data")
    val root = tmpDir("trawl-org-clutter-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val dl = File(root, "Downloads").apply { mkdirs() }
    val existingInstallers = File(dl, "Installers").apply { mkdirs() }

    val dmg = addIndexed(store, File(dl, "Trawl-1.1.0.dmg").apply { writeText("d") }, FileKind.OTHER, vec = null)
    val pkg = addIndexed(store, File(dl, "Node-22.pkg").apply { writeText("p") }, FileKind.OTHER, vec = null)
    val zip = addIndexed(store, File(dl, "export_backup.zip").apply { writeText("z") }, FileKind.OTHER, vec = null)
    val sev = addIndexed(store, File(dl, "photos_archive.7z").apply { writeText("7") }, FileKind.OTHER, vec = null)
    val solo = addIndexed(store, File(dl, "stray.bin").apply { writeText("x") }, FileKind.OTHER, vec = null)

    val plan = OrganizeEngine(store).plan(
      files = listOf(dmg, pkg, zip, sev, solo),
      sourceLabel = "Downloads",
      destinationRoot = dl.absolutePath,
      strategy = OrganizeStrategy.SIMILAR_ITEMS,
    )

    assertEquals(setOf("Installers", "Archives"), plan.folders.map { it.name }.toSet())
    val inst = plan.folders.first { it.name == "Installers" }
    val arch = plan.folders.first { it.name == "Archives" }
    assertTrue(inst.isExistingFolder, "Existing ${existingInstallers.path} must set isExistingFolder = true")
    assertFalse(arch.isExistingFolder, "New Archives folder must set isExistingFolder = false")
    assertEquals(setOf(dmg.id, pkg.id), inst.moves.map { it.file.id }.toSet())
    assertEquals(setOf(zip.id, sev.id), arch.moves.map { it.file.id }.toSet())
    assertEquals(listOf(solo.id), plan.untouched.map { it.id })
  }

  @Test fun sparseTiledCslsFallbackClustersAnisotropicTopicsAndPrunesOutliers() {
    val dataDir = tmpDir("trawl-org-sparse-csls-data")
    val root = tmpDir("trawl-org-sparse-csls-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val inbox = File(root, "Inbox").apply { mkdirs() }

    fun coneVec(topicAxis: Int, jitterAxis: Int, jitter: Float): FloatArray {
      val v = FloatArray(Fp16.DIM)
      v[0] = 0.80f // shared anisotropic cone baseline
      v[topicAxis] = 0.56f
      v[jitterAxis] = jitter
      var sumSq = 0.0
      for (x in v) sumSq += x * x
      val inv = (1.0 / sqrt(sumSq)).toFloat()
      for (i in v.indices) v[i] *= inv
      return v
    }

    val solar = (1..4).map { i ->
      addIndexed(store, File(inbox, "solar_inverter_$i.pdf").apply { writeText("s$i") }, FileKind.PDF, vec = coneVec(1, 20 + i, 0.04f), text = "solar inverter battery wiring")
    }
    val travel = (1..4).map { i ->
      addIndexed(store, File(inbox, "kigali_flight_$i.pdf").apply { writeText("t$i") }, FileKind.PDF, vec = coneVec(2, 30 + i, 0.04f), text = "kigali flight boarding itinerary")
    }
    val outlier = addIndexed(store, File(inbox, "random_misc.pdf").apply { writeText("o") }, FileKind.PDF, vec = coneVec(10, 40, 0.05f), text = "unrelated")

    // Trigger SparseTiledCsls path by setting largeNThreshold = 5 (N = 9 > 5)
    val plan = OrganizeEngine(store, largeNThreshold = 5).plan(
      files = solar + travel + outlier,
      sourceLabel = "Inbox",
      destinationRoot = inbox.absolutePath,
      strategy = OrganizeStrategy.SIMILAR_ITEMS,
    )

    assertEquals(2, plan.folders.size, "SparseTiledCsls must separate 2 anisotropic topics cleanly; got ${plan.folders.map { it.name }}")
    val folderSets = plan.folders.map { f -> f.moves.map { it.file.id }.toSet() }.toSet()
    assertTrue(solar.map { it.id }.toSet() in folderSets, "Expected all solar files grouped together")
    assertTrue(travel.map { it.id }.toSet() in folderSets, "Expected all travel files grouped together")
    assertTrue(outlier.id in plan.untouched.map { it.id }, "Outlier file must stay untouched")
  }
}
