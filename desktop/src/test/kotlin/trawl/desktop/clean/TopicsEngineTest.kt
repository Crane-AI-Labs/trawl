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
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.math.sqrt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import trawl.desktop.Crawler

class TopicsEngineTest {
  private val dirs = ArrayList<File>()
  private val closeables = ArrayList<AutoCloseable>()

  private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @AfterTest fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
    closeables.clear()
    dirs.forEach { it.deleteRecursively() }
    dirs.clear()
  }

  private fun unitVec(vararg axisWeights: Pair<Int, Float>): FloatArray {
    val out = FloatArray(Fp16.DIM)
    var sumSq = 0.0
    for ((axis, w) in axisWeights) {
      out[axis] = w
      sumSq += w.toDouble() * w.toDouble()
    }
    val inv = (1.0 / sqrt(sumSq)).toFloat()
    for ((axis, _) in axisWeights) out[axis] *= inv
    return out
  }

  private fun addIndexed(
    store: IndexStore,
    file: File,
    kind: FileKind = FileKind.PDF,
    dateMs: Long = Instant.parse("2026-06-10T10:00:00Z").toEpochMilli(),
    segments: List<Pair<FloatArray, String?>> = emptyList(),
    sensitive: Boolean = false,
  ): IndexedFile {
    file.parentFile?.mkdirs()
    if (!file.exists()) file.writeText("sample-${file.name}")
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
    val segs = segments.map { (vec, txt) ->
      Segment(
        kind = SegmentKind.CHUNK,
        modality = Modality.TEXT,
        text = txt,
        vector = vec,
      )
    }
    store.saveSegments(id, segs, FileState.UNDERSTOOD)
    if (sensitive) store.setMarked(id, true)
    return store.fileById(id)!!
  }

  @Test fun frontWeightedSegmentPoolingPrioritizesLeadingPagesOverTrailingNoise() {
    val root = tmpDir("trawl-frontweight")
    val store = IndexStore.open(File(root, "idx"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val doc = File(root, "Documents/proposal.pdf")
    // Segment 0 points along axis 0 (weight 1.0); segments 1..3 point along axis 1 (weights 0.5 + 0.25 + 0.125 = 0.875).
    val indexed = addIndexed(
      store = store,
      file = doc,
      segments = listOf(
        unitVec(0 to 1.0f) to "Executive summary Kampala fiber deployment budget",
        unitVec(1 to 1.0f) to "Appendix A boilerplate legal terms",
        unitVec(1 to 1.0f) to "Appendix B shipping notice",
        unitVec(1 to 1.0f) to "Appendix C standard disclaimers",
      ),
    )

    val pooled = store.fileSpaceEmbeddings(listOf(indexed.id), maxSegmentsPerFile = 6)[indexed.id]
    val vec = pooled?.vector
    assertTrue(vec != null, "Expected pooled text vector")
    assertTrue(
      vec[0] > vec[1],
      "Front-weighted 0.50^i pooling must give segment 0 (weight 1.0 -> ${vec[0]}) more influence than segments 1..3 combined (0.875 -> ${vec[1]})",
    )
  }

  @Test fun bodyTfIdfHybridFusionGroupsDocumentsSharingSpecificTerminology() {
    val root = tmpDir("trawl-hybrid-tfidf")
    val store = IndexStore.open(File(root, "idx"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    // Create 2 distinct thematic groups of 4 files each, sharing an anisotropic baseline vector (cone)
    // plus weak axis separation, reinforced by rich body terminology for TF-IDF hybrid fusion.
    val solarDirA = File(root, "Downloads")
    val solarDirB = File(root, "Documents")
    val solarTexts = listOf(
      "Photovoltaic solar inverter wiring schematic lithium battery charge controller sizing",
      "MPPT solar inverter installation manual rooftop photovoltaic array commissioning",
      "Offgrid photovoltaic solar battery bank voltage drop inverter breaker schedule",
      "Solar inverter telemetry log kilowatt yield photovoltaic panel tilt study",
    )
    val leaseTexts = listOf(
      "Residential tenancy lease agreement Kololo apartment monthly rent security deposit",
      "Landlord tenancy renewal addendum Kololo apartment utilities maintenance clause",
      "Signed apartment tenancy inspection checklist deposit refund receipt Kololo",
      "Property lease schedule quarterly rent invoice Kololo apartment management",
    )
    val solarFiles = solarTexts.mapIndexed { i, body ->
      val dir = if (i % 2 == 0) solarDirA else solarDirB
      addIndexed(
        store,
        File(dir, "solar_spec_$i.pdf"),
        segments = listOf(unitVec(0 to 0.85f, 1 to 0.50f, 10 + i to 0.08f) to body),
      )
    }
    val leaseFiles = leaseTexts.mapIndexed { i, body ->
      val dir = if (i % 2 == 0) solarDirA else solarDirB
      addIndexed(
        store,
        File(dir, "kololo_lease_$i.pdf"),
        segments = listOf(unitVec(0 to 0.85f, 2 to 0.50f, 20 + i to 0.08f) to body),
      )
    }
    val all = solarFiles + leaseFiles
    val embs = store.fileSpaceEmbeddings(all.map { it.id })
    val outcome = OrganizeEngine(store).clusterFiles(all, embs, minClusterSize = 2)

    assertEquals(2, outcome.clusters.size, "Expected 2 crisp clusters, got: ${outcome.clusters.map { it.name to it.files.map(IndexedFile::name) }}")
    val clusterSets = outcome.clusters.map { c -> c.files.map { it.id }.toSet() }.toSet()
    assertTrue(solarFiles.map { it.id }.toSet() in clusterSets, "Expected all solar files grouped together")
    assertTrue(leaseFiles.map { it.id }.toSet() in clusterSets, "Expected all lease files grouped together")
  }

  @Test fun topicsEngineDiscoversCrossFolderCollectionsAndFiltersNoiseAndSensitiveFiles() {
    val root = tmpDir("trawl-topics-discover")
    val store = IndexStore.open(File(root, "idx"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }

    val downloads = File(root, "Downloads")
    val documents = File(root, "Documents")
    val desktop = File(root, "Desktop")
    val protectedVault = File(root, "ProtectedVault")
    val superwhisper = File(root, "Documents/superwhisper/recordings/2026-06")
    val nodeMods = File(root, "Documents/app/node_modules/pkg")

    // Topic A: 4 files spread across Downloads + Documents + Desktop
    val topicA = listOf(
      addIndexed(store, File(downloads, "uganda_tax_return_2025.pdf"), FileKind.PDF, segments = listOf(unitVec(0 to 0.96f, 3 to 0.25f) to "URA Uganda tax return filing assessment receipt")),
      addIndexed(store, File(documents, "ura_tin_certificate.pdf"), FileKind.PDF, segments = listOf(unitVec(0 to 0.95f, 3 to 0.28f) to "URA Uganda tax identification TIN certificate filing")),
      addIndexed(store, File(desktop, "tax_deductions_sheet.docx"), FileKind.DOCUMENT, segments = listOf(unitVec(0 to 0.97f, 3 to 0.22f) to "Uganda tax deductions schedule URA quarterly filing")),
      addIndexed(store, File(downloads, "withholding_tax_receipt.pdf"), FileKind.PDF, segments = listOf(unitVec(0 to 0.96f, 3 to 0.26f) to "URA withholding tax receipt Uganda filing confirmation")),
    )
    // Topic B: 3 files across Documents + Desktop
    val topicB = listOf(
      addIndexed(store, File(documents, "kigali_flight_booking.pdf"), FileKind.PDF, segments = listOf(unitVec(4 to 0.97f, 5 to 0.22f) to "Kigali Rwanda flight booking boarding pass itinerary")),
      addIndexed(store, File(desktop, "kigali_hotel_reservation.pdf"), FileKind.PDF, segments = listOf(unitVec(4 to 0.96f, 5 to 0.24f) to "Kigali Rwanda hotel reservation check-in itinerary")),
      addIndexed(store, File(downloads, "rwanda_conference_agenda.pdf"), FileKind.PDF, segments = listOf(unitVec(4 to 0.95f, 5 to 0.26f) to "Kigali Rwanda conference travel agenda itinerary")),
    )
    // Sensitive file (MUST be excluded!)
    val secret = addIndexed(
      store,
      File(documents, "private_tax_vault.pdf"),
      FileKind.PDF,
      segments = listOf(unitVec(0 to 0.97f, 3 to 0.24f) to "URA Uganda tax return filing"),
      sensitive = true,
    )
    // Protected folder file (MUST be excluded!)
    val protectedFile = addIndexed(
      store,
      File(protectedVault, "protected_tax_backup.pdf"),
      FileKind.PDF,
      segments = listOf(unitVec(0 to 0.97f, 3 to 0.24f) to "URA Uganda tax return filing"),
    )
    // App-dump & dev noise (MUST be filtered out by isNoiseFileForTopics!)
    val noise1 = addIndexed(store, File(superwhisper, "meta.json"), FileKind.DOCUMENT, segments = listOf(unitVec(0 to 0.97f, 3 to 0.24f) to "superwhisper meta"))
    val noise2 = addIndexed(store, File(superwhisper, "output.wav"), FileKind.AUDIO, segments = listOf(unitVec(0 to 0.97f, 3 to 0.24f) to "superwhisper audio"))
    val noise3 = addIndexed(store, File(nodeMods, "index.js"), FileKind.DOCUMENT, segments = listOf(unitVec(0 to 0.97f, 3 to 0.24f) to "module exports"))

    val beforePaths = (topicA + topicB + listOf(secret, protectedFile, noise1, noise2, noise3)).map {
      File(SmartKeepRanker.pathOf(it)).exists()
    }

    val (snap, vecs) = TopicsEngine(store).discoverWithVectors(
      protectedFolders = listOf(protectedVault.absolutePath),
      includeSensitive = false,
      maxFiles = 200,
    )

    assertEquals(2, snap.topics.size, "Expected 2 clean virtual topics, got: ${snap.topics.map { it.name to it.fileCount }}")
    val allTopicIds = snap.topics.flatMap { it.files }.map { it.id }.toSet()
    val allMentionedIds = allTopicIds + snap.ambientFiles.map { it.id }

    assertFalse(secret.id in allMentionedIds, "Sensitive file must NEVER appear in Topics or ambient files")
    assertFalse(protectedFile.id in allMentionedIds, "Protected-folder file must NEVER appear in Topics")
    assertFalse(noise1.id in allMentionedIds, "superwhisper meta.json must be filtered out")
    assertFalse(noise2.id in allMentionedIds, "superwhisper output.wav must be filtered out")
    assertFalse(noise3.id in allMentionedIds, "node_modules file must be filtered out")

    val bigger = snap.topics.first()
    assertEquals(4, bigger.fileCount)
    assertTrue(bigger.folderCount >= 3, "Expected cross-folder topic spanning Downloads, Documents, Desktop; got ${bigger.folderBreakdown}")
    assertTrue(bigger.kindBreakdown.isNotEmpty(), "Expected kindBreakdown populated")
    assertTrue(vecs.size >= 7, "Expected working vectors returned for DataMapProjector")

    // Zero file moves invariant: every file still exists at its original disk path.
    val afterPaths = (topicA + topicB + listOf(secret, protectedFile, noise1, noise2, noise3)).map {
      File(SmartKeepRanker.pathOf(it)).exists()
    }
    assertEquals(beforePaths, afterPaths, "TopicsEngine must NEVER move or delete files on disk")
  }
}
