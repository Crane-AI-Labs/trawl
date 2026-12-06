package com.craneai.findr.clean

import com.craneai.findr.core.FileKind
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.PrivacyRules
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import java.io.File
import java.nio.file.Files
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end tests on real SQLite [IndexStore] + real temporary filesystem for:
 *  - [TopicsEngine] (SparseTiledCsls + 0-LLM Domain Archetype naming + Privacy filtering)
 *  - [OrganizeEngine] (Folder Magnet `csls_top3` + existing subfolder attraction + clutter catchers + atomic apply/undo)
 *  - [DataMapProjector] (Reservoir-sampled 3-PC PCA + Whole-Disk streaming + Go 3,000 cap)
 */
class AndroidCleanEnginesTest {
  private lateinit var tempDir: File
  private lateinit var storageRoot: File
  private lateinit var store: IndexStore
  private lateinit var journal: OrgUndoJournal
  private var nextId = 1L
  private val t0 = 1_720_000_000_000L

  @Before fun setUp() {
    tempDir = Files.createTempDirectory("trawl-android-clean").toFile()
    storageRoot = File(tempDir, "storage").apply { mkdirs() }
    store = IndexStore.open(File(tempDir, "db").apply { mkdirs() }, log = {})
    journal = OrgUndoJournal(File(tempDir, "org_undo.json"))
  }

  @After fun tearDown() {
    store.close()
    tempDir.deleteRecursively()
  }

  private fun unit(raw: FloatArray): FloatArray {
    var sq = 0.0
    for (x in raw) sq += x.toDouble() * x
    val inv = (1.0 / sqrt(sq)).toFloat()
    return FloatArray(raw.size) { raw[it] * inv }
  }

  private fun topicVec(rng: Random, axis: Int, coneWeight: Float = 0.72f, topicWeight: Float = 0.65f): FloatArray {
    val v = FloatArray(Fp16.DIM)
    v[0] = coneWeight
    v[axis] = topicWeight
    for (d in 20 until 80) v[d] = ((rng.nextDouble() * 2.0 - 1.0) * 0.04).toFloat()
    return unit(v)
  }

  private fun createIndexedFile(
    relFolder: String,
    name: String,
    kind: FileKind,
    vec: FloatArray? = null,
    text: String? = null,
    sensitive: Boolean = false,
  ): Long {
    val normRel = IndexStore.normalizeRelFolder(relFolder)
    val dir = File(storageRoot, normRel.trimEnd('/')).apply { mkdirs() }
    val diskFile = File(dir, name).apply { writeText("sample-bytes-$name") }
    val msId = nextId++
    store.upsertFromCrawl(
      listOf(
        CrawlRecord(
          "external",
          msId,
          diskFile.toURI().toString(),
          normRel,
          name,
          kind,
          null,
          diskFile.length(),
          t0 + msId * 1000L,
          dateMillis = t0 + msId * 1000L,
        ),
      ),
    )
    val fileId = store.knownMediaStoreIds("external").getValue(msId)
    if (vec != null) {
      store.saveSegments(
        fileId,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = text, vector = vec)),
        FileState.UNDERSTOOD,
      )
    } else if (text != null) {
      store.saveSegments(
        fileId,
        listOf(Segment(SegmentKind.CHUNK, Modality.NONE, text = text, vector = null)),
        FileState.SEARCHABLE,
      )
    }
    if (sensitive) {
      store.applyRules(PrivacyRules(privateFolders = setOf(normRel)))
      assertTrue("Fixture check: file must be marked sensitive in IndexStore", store.isSensitive(fileId))
    }
    return fileId
  }

  @Test fun topicsEngineDiscoversNamedSmartCollectionsAndExcludesSensitive() {
    val rng = Random(11)
    repeat(5) { i ->
      createIndexedFile("Download/", "invoice_solar_$i.pdf", FileKind.PDF, topicVec(rng, axis = 1), "Solar invoice receipt VAT payment #$i")
    }
    repeat(5) { i ->
      createIndexedFile("Documents/Trips/", "flight_kampala_$i.pdf", FileKind.PDF, topicVec(rng, axis = 2), "Flight boarding pass hotel booking itinerary #$i")
    }
    // Sensitive file must never appear when includeSensitive = false
    val secretId = createIndexedFile("PrivateVault/", "invoice_secret.pdf", FileKind.PDF, topicVec(rng, axis = 1), "Private tax receipt", sensitive = true)

    val engine = TopicsEngine(store, journal)
    val snap = engine.discover(includeSensitive = false)

    assertEquals("Should discover 2 clean topic collections", 2, snap.topics.size)
    val names = snap.topics.map { it.name }
    assertTrue("Expected Receipts & Invoices domain archetype in $names", names.any { "Receipts & Invoices" in it })
    assertTrue("Expected Travel & Bookings domain archetype in $names", names.any { "Travel & Bookings" in it })
    val allIds = snap.topics.flatMap { it.files }.map { it.id } + snap.ambientFiles.map { it.id }
    assertFalse("Sensitive file must be excluded from default Topics", secretId in allIds)
  }

  @Test fun organizeEngineFolderMagnetClutterCatchersAtomicApplyAndUndo() {
    val rng = Random(42)
    // Seed 4 existing organized folders so anisotropic CSLS-top3 Folder Magnet activates cleanly
    repeat(4) { i ->
      createIndexedFile("Documents/Invoices/", "old_inv_$i.pdf", FileKind.PDF, topicVec(rng, axis = 1), "Invoice receipt billing #$i")
    }
    repeat(4) { i ->
      createIndexedFile("Documents/Travel/", "old_trip_$i.pdf", FileKind.PDF, topicVec(rng, axis = 2), "Flight hotel booking #$i")
    }
    repeat(4) { i ->
      createIndexedFile("Documents/Legal/", "old_nda_$i.pdf", FileKind.PDF, topicVec(rng, axis = 3), "Agreement NDA legal compliance #$i")
    }
    repeat(4) { i ->
      createIndexedFile("Documents/Banking/", "old_bank_$i.pdf", FileKind.PDF, topicVec(rng, axis = 4), "Bank statement account transfer #$i")
    }

    // Drop unsorted files into Download/:
    // - 2 invoices that should attract via Folder Magnet to Documents/Invoices/
    val looseInv1 = createIndexedFile("Download/", "march_invoice.pdf", FileKind.PDF, topicVec(rng, axis = 1), "Invoice payment VAT receipt")
    val looseInv2 = createIndexedFile("Download/", "april_invoice.pdf", FileKind.PDF, topicVec(rng, axis = 1), "Invoice receipt billing")
    // - 2 APKs (un-embedded) -> Installers clutter catcher
    createIndexedFile("Download/", "app_v1.apk", FileKind.OTHER, vec = null)
    createIndexedFile("Download/", "app_v2.apk", FileKind.OTHER, vec = null)
    // - 2 ZIPs (un-embedded) -> Archives clutter catcher
    createIndexedFile("Download/", "backup_a.zip", FileKind.OTHER, vec = null)
    createIndexedFile("Download/", "backup_b.zip", FileKind.OTHER, vec = null)

    val org = OrganizeEngine(store, journal, storageRoot = storageRoot)
    val downloadFiles = store.filesInRelativeFolder("Download/")
    assertEquals(6, downloadFiles.size)

    val plan = org.plan(downloadFiles, sourceRelFolder = "Download/", strategy = OrganizeStrategy.SMART_TOPICS_MAGNET)
    assertTrue("Expected proposed folders in plan", plan.folders.isNotEmpty())
    val magnetFolder = plan.folders.firstOrNull { it.isExistingFolder && it.name == "Invoices" }
    assertNotNull("Folder Magnet must attract loose invoices into existing Documents/Invoices folder", magnetFolder)
    assertTrue(magnetFolder!!.moves.any { it.file.id == looseInv1 })
    assertTrue(magnetFolder.moves.any { it.file.id == looseInv2 })
    assertTrue("Installers clutter catcher must group APKs", plan.folders.any { it.name == "Installers" && it.moves.size == 2 })
    assertTrue("Archives clutter catcher must group ZIPs", plan.folders.any { it.name == "Archives" && it.moves.size == 2 })

    // Apply atomically
    val applied = org.apply(plan)
    assertNotNull(applied.batchId)
    assertEquals(6, applied.movedCount)
    assertTrue(applied.errors.isEmpty())
    assertTrue(File(storageRoot, "Documents/Invoices/march_invoice.pdf").isFile)
    assertTrue(File(storageRoot, "Download/Installers/app_v1.apk").isFile)
    assertTrue(File(storageRoot, "Download/Archives/backup_a.zip").isFile)
    assertFalse(File(storageRoot, "Download/march_invoice.pdf").exists())

    // In-place SQLite location updated cleanly
    val updated = store.fileById(looseInv1)
    assertNotNull(updated)
    assertEquals("Documents/Invoices/", updated!!.relativePath)

    // 1-Tap Undo restores EVERY file and prunes newly created Installers/ & Archives/ folders!
    val undone = org.undo(applied.batchId!!)
    assertEquals(6, undone.restoredCount)
    assertTrue(undone.errors.isEmpty())
    assertTrue(File(storageRoot, "Download/march_invoice.pdf").isFile)
    assertTrue(File(storageRoot, "Download/app_v1.apk").isFile)
    assertTrue(File(storageRoot, "Download/backup_a.zip").isFile)
    assertFalse("Newly created empty Installers dir must be pruned on undo", File(storageRoot, "Download/Installers").exists())
    assertFalse("Newly created empty Archives dir must be pruned on undo", File(storageRoot, "Download/Archives").exists())
    assertTrue("Existing Documents/Invoices dir must NOT be deleted on undo", File(storageRoot, "Documents/Invoices").isDirectory)
    assertEquals("Download/", store.fileById(looseInv1)!!.relativePath)
  }

  @Test fun dataMapProjectorStreamsWholeDiskAndRespectsGoCap() {
    val rng = Random(99)
    repeat(6) { i ->
      createIndexedFile("Documents/Invoices/", "inv_$i.pdf", FileKind.PDF, topicVec(rng, axis = 1), "Invoice receipt billing")
    }
    repeat(6) { i ->
      createIndexedFile("Documents/Travel/", "trip_$i.pdf", FileKind.PDF, topicVec(rng, axis = 2), "Flight hotel itinerary")
    }
    repeat(18) { i ->
      createIndexedFile("Pictures/", "ambient_$i.jpg", FileKind.IMAGE, topicVec(rng, axis = 5 + (i % 10)))
    }

    val (snap, topicVecs) = TopicsEngine(store, journal).discoverWithVectors(includeSensitive = false)
    val proj = DataMapProjector.projectWholeDisk(snap, topicVecs, store, includeSensitive = false, maxPoints = 25)

    assertEquals("Projection must honor maxPoints cap cleanly", 25, proj.points.size)
    assertTrue("Must emit constellation topic chips", proj.topics.isNotEmpty())
    assertTrue("Must build mutual-neighbor constellation edges", proj.edges.isNotEmpty())
    for (p in proj.points) {
      assertTrue("Projected coords must be finite", p.x.isFinite() && p.y.isFinite() && p.z.isFinite())
      assertTrue("Projected coords must lie within [-1.25, 1.25]", p.x in -1.25f..1.25f && p.y in -1.25f..1.25f && p.z in -1.25f..1.25f)
    }
    assertEquals(15_000, DataMapProjector.defaultMaxPoints(isGo = false))
    assertEquals(3_000, DataMapProjector.defaultMaxPoints(isGo = true))
  }

  @Test fun organizeEngineEnforcesStorageRootJailAndPartialUndoPrunesRestoredMoves() {
    val id1 = createIndexedFile("Download/", "doc_one.pdf", FileKind.PDF)
    val id2 = createIndexedFile("Download/", "doc_two.pdf", FileKind.PDF)
    val f1 = store.fileById(id1)!!
    val f2 = store.fileById(id2)!!
    val org = OrganizeEngine(store, journal, storageRoot = storageRoot)

    // 1. Storage-root jail: destination escaping storageRoot via ../ must be refused.
    val outsideDir = File(tempDir, "escaped_outside").apply { mkdirs() }
    val escapePlan = OrganizationPlan(
      sourceLabel = "Download",
      sourceRelFolder = "Download/",
      destinationRoot = File(storageRoot, "Download").absolutePath,
      strategy = OrganizeStrategy.FILE_TYPE,
      folders = listOf(
        ProposedFolder(
          id = "escape",
          name = "Escaped",
          destDir = outsideDir.absolutePath,
          destRelPath = "../escaped_outside/",
          isExistingFolder = true,
          matchScore = null,
          moves = listOf(ProposedMove(f1, org.resolveFilePath(f1), null)),
        ),
      ),
      untouched = emptyList(),
      tookMs = 0L,
    )
    val escapedRes = org.apply(escapePlan)
    assertEquals("Move outside storageRoot must be blocked", 0, escapedRes.movedCount)
    assertEquals(1, escapedRes.failedPaths.size)
    assertTrue("Original file must remain untouched", File(storageRoot, "Download/doc_one.pdf").isFile)

    // 2. Partial undo prunes already-restored moves from journal batch so retry doesn't fail on restored entries.
    val normalPlan = org.plan(listOf(f1, f2), sourceRelFolder = "Download/", strategy = OrganizeStrategy.FILE_TYPE)
    val applied = org.apply(normalPlan)
    assertEquals(2, applied.movedCount)
    val batchId = applied.batchId!!
    // Delete one moved file so undo is partial (1 restored, 1 missing)
    assertTrue(File(storageRoot, "Download/Documents/doc_one.pdf").delete())
    val partialUndo = org.undo(batchId)
    assertEquals(1, partialUndo.restoredCount)
    assertEquals(1, partialUndo.failedPaths.size)
    val remainingBatch = journal.find(batchId)!!
    assertEquals("Already-restored move must be pruned from journal", 1, remainingBatch.moves.size)
    assertTrue(remainingBatch.moves[0].destPath.endsWith("doc_one.pdf"))
  }

  @Test fun organizeEnginePersistsUndoJournalEvenWhenSqliteUpdateThrows() {
    val id1 = createIndexedFile("Download/", "safe_doc.pdf", FileKind.PDF)
    val f1 = store.fileById(id1)!!
    val org = OrganizeEngine(store, journal, storageRoot = storageRoot)
    val plan = org.plan(listOf(f1), sourceRelFolder = "Download/", strategy = OrganizeStrategy.FILE_TYPE)

    // Close SQLite before apply() so store.updateFileLocation throws — disk move MUST still be saved to journal!
    store.close()
    val applied = org.apply(plan)
    assertEquals(1, applied.movedCount)
    assertNotNull("Undo batch MUST be persisted in finally even if SQLite update fails", applied.batchId)
    assertEquals(1, journal.find(applied.batchId!!)?.moves?.size)

    // Reopen store so tearDown() closes cleanly
    store = IndexStore.open(File(tempDir, "db"), log = {})
  }
}
