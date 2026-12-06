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

class SimilarPhotoScannerTest {
  private val dirs = ArrayList<File>()
  private val closeables = ArrayList<AutoCloseable>()

  private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @AfterTest fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
    closeables.clear()
    dirs.forEach { it.deleteRecursively() }
    dirs.clear()
  }

  private fun vecAtAngle(axisA: Int, axisB: Int, cosTarget: Float): FloatArray {
    val v = FloatArray(Fp16.DIM)
    v[axisA] = cosTarget
    v[axisB] = sqrt((1.0 - cosTarget.toDouble() * cosTarget.toDouble()).coerceAtLeast(0.0)).toFloat()
    return v
  }

  private fun unitAxis(axis: Int): FloatArray = FloatArray(Fp16.DIM).also { it[axis] = 1f }

  private fun addFile(
    store: IndexStore,
    file: File,
    kind: FileKind,
    sizeBytes: Long,
    dateMs: Long,
    modality: Modality,
    segKind: SegmentKind,
    vec: FloatArray,
    width: Int? = null,
    height: Int? = null,
  ): IndexedFile {
    file.parentFile?.mkdirs()
    if (!file.exists()) file.writeText("stub")
    val p = file.toPath().toAbsolutePath().normalize()
    val rec = CrawlRecord(
      volume = Crawler.VOLUME,
      mediaStoreId = Crawler.idOf(p),
      uri = p.toUri().toString(),
      relativePath = file.parentFile?.name.orEmpty(),
      name = file.name,
      kind = kind,
      mimeType = null,
      sizeBytes = sizeBytes,
      modifiedMillis = dateMs,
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
    store.saveSegments(id, listOf(Segment(segKind, modality, vector = vec)), FileState.UNDERSTOOD)
    return store.fileById(id)!!
  }

  @Test fun groupsVisualNearDuplicatesPicksHighResHeicOverWhatsappJpgAndSeparatesExactDups() {
    val dataDir = tmpDir("trawl-sim-data")
    val root = tmpDir("trawl-sim-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val now = Instant.parse("2026-09-01T12:00:00Z").toEpochMilli()

    // Burst / re-encoded photo pair: cosine 0.985 >= 0.965
    val heic = addFile(
      store, File(root, "Pictures/IMG_8810.heic"), FileKind.IMAGE, 4_500_000L, now,
      Modality.IMAGE, SegmentKind.IMAGE, unitAxis(0), width = 4032, height = 3024,
    )
    val waJpg = addFile(
      store, File(root, "WhatsApp Images/IMG-WA-8810.jpg"), FileKind.IMAGE, 380_000L, now - 10_000L,
      Modality.IMAGE, SegmentKind.IMAGE, vecAtAngle(0, 1, 0.985f), width = 1600, height = 1200,
    )
    // Exact duplicate copy of heic (would be excluded from Similar Photos via excludeFileIds!)
    val exactCopyOfHeic = addFile(
      store, File(root, "Downloads/IMG_8810 (1).heic"), FileKind.IMAGE, 4_500_000L, now,
      Modality.IMAGE, SegmentKind.IMAGE, unitAxis(0), width = 4032, height = 3024,
    )
    // Distinct photo (cosine 0.85 < 0.965) -> must NOT be grouped
    val distinctPhoto = addFile(
      store, File(root, "Pictures/sunset.jpg"), FileKind.IMAGE, 2_000_000L, now,
      Modality.IMAGE, SegmentKind.IMAGE, vecAtAngle(0, 2, 0.85f), width = 3000, height = 2000,
    )

    val scanner = SimilarPhotoScanner(store)
    val groups = scanner.findSimilarPhotoGroups(
      threshold = SimilarPhotoScanner.DEFAULT_THRESHOLD,
      excludeFileIds = setOf(exactCopyOfHeic.id),
    )

    assertEquals(1, groups.size)
    val g = groups[0]
    assertEquals(CleanBucket.SIMILAR_PHOTOS, g.kind)
    assertEquals(2, g.items.size)
    assertEquals(heic.id, g.items[0].file.id, "4032x3024 HEIC must beat 1600x1200 WhatsApp JPG")
    assertTrue(g.items[0].keepRecommended)
    assertEquals(KeepReason.HIGHEST_RES, g.items[0].keepReason)
    assertEquals(waJpg.id, g.items[1].file.id)
    assertFalse(g.items[1].keepRecommended)
    assertEquals(380_000L, g.reclaimableBytes)
    assertTrue(g.matchLabel.contains("% similar"))
    assertFalse(g.items.any { it.file.id == exactCopyOfHeic.id }, "Exact duplicate copy must not be double-counted")
    assertFalse(g.items.any { it.file.id == distinctPhoto.id }, "0.85 cosine photo must not be grouped at 0.965")
  }

  @Test fun selectSimilarRespectsSliderThresholdAndSameKindOnlyVsCrossModal() {
    val dataDir = tmpDir("trawl-sel-data")
    val root = tmpDir("trawl-sel-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val now = Instant.parse("2026-09-01T12:00:00Z").toEpochMilli()

    val seedPhoto = addFile(
      store, File(root, "beach-1.jpg"), FileKind.IMAGE, 1_000_000L, now,
      Modality.IMAGE, SegmentKind.IMAGE, unitAxis(5), width = 3000, height = 2000,
    )
    val veryClosePhoto = addFile(
      store, File(root, "beach-2.jpg"), FileKind.IMAGE, 900_000L, now,
      Modality.IMAGE, SegmentKind.IMAGE, vecAtAngle(5, 6, 0.95f), width = 3000, height = 2000,
    )
    val mediumPhoto = addFile(
      store, File(root, "beach-3.jpg"), FileKind.IMAGE, 900_000L, now,
      Modality.IMAGE, SegmentKind.IMAGE, vecAtAngle(5, 7, 0.84f), width = 3000, height = 2000,
    )
    val relatedPdf = addFile(
      store, File(root, "beach-itinerary.pdf"), FileKind.PDF, 200_000L, now,
      Modality.TEXT, SegmentKind.CHUNK, vecAtAngle(5, 8, 0.91f),
    )
    val unrelatedPhoto = addFile(
      store, File(root, "receipt.jpg"), FileKind.IMAGE, 500_000L, now,
      Modality.IMAGE, SegmentKind.IMAGE, unitAxis(20), width = 1000, height = 1000,
    )

    val scanner = SimilarPhotoScanner(store)

    // Strict slider (0.93f) + sameKindOnly=true -> ONLY veryClosePhoto
    val strict = scanner.selectSimilar(seedPhoto, minSimilarity = 0.93f, sameKindOnly = true)
    assertEquals(listOf(veryClosePhoto.id), strict.map { it.file.id })

    // Broader slider (0.80f) + sameKindOnly=true -> veryClosePhoto then mediumPhoto (no PDF, no unrelated!)
    val broadSameKind = scanner.selectSimilar(seedPhoto, minSimilarity = 0.80f, sameKindOnly = true)
    assertEquals(listOf(veryClosePhoto.id, mediumPhoto.id), broadSameKind.map { it.file.id })
    assertFalse(relatedPdf.id in broadSameKind.map { it.file.id })
    assertFalse(unrelatedPhoto.id in broadSameKind.map { it.file.id })

    // Cross-modal (sameKindOnly=false) at 0.80f -> includes relatedPdf ranked between 0.95 and 0.84!
    val crossModal = scanner.selectSimilar(seedPhoto, minSimilarity = 0.80f, sameKindOnly = false)
    assertEquals(listOf(veryClosePhoto.id, relatedPdf.id, mediumPhoto.id), crossModal.map { it.file.id })
    assertTrue(crossModal[0].similarity > crossModal[1].similarity)
    assertTrue(crossModal[1].similarity > crossModal[2].similarity)
  }

  @Test fun selectSimilarResolvesOlderSeedOutsideCorpusLimit() {
    val dataDir = tmpDir("trawl-sel-old-data")
    val root = tmpDir("trawl-sel-old-root")
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val newest = Instant.parse("2026-09-10T12:00:00Z").toEpochMilli()

    // Two newer photos inside corpusLimit = 2
    val newerMatch = addFile(
      store, File(root, "recent-match.jpg"), FileKind.IMAGE, 1_000_000L, newest,
      Modality.IMAGE, SegmentKind.IMAGE, vecAtAngle(9, 10, 0.94f), width = 3000, height = 2000,
    )
    addFile(
      store, File(root, "recent-other.jpg"), FileKind.IMAGE, 1_000_000L, newest - 1_000L,
      Modality.IMAGE, SegmentKind.IMAGE, unitAxis(25), width = 3000, height = 2000,
    )
    // Much older seed photo OUTSIDE the newest 2 files!
    val olderSeed = addFile(
      store, File(root, "old-seed-2021.jpg"), FileKind.IMAGE, 1_000_000L, newest - 1_000_000_000L,
      Modality.IMAGE, SegmentKind.IMAGE, unitAxis(9), width = 3000, height = 2000,
    )

    val scanner = SimilarPhotoScanner(store)
    val matches = scanner.selectSimilar(olderSeed, minSimilarity = 0.88f, sameKindOnly = true, corpusLimit = 2)
    assertEquals(listOf(newerMatch.id), matches.map { it.file.id }, "Older seed outside corpusLimit must still fetch its own vectors via embeddingVectorsOfFile")
  }

  @Test fun findSimilarPhotoGroupsExcludesProtectedFoldersWhileKeepingFilesIndexed() {
    val dataDir = tmpDir("trawl-sim-prot-data")
    val root = tmpDir("trawl-sim-prot-root")
    val protectedDir = File(root, "Projects/BrandAssets").apply { mkdirs() }
    val store = IndexStore.open(File(dataDir, "index"), log = {}).also { s -> closeables += AutoCloseable { s.close() } }
    val now = Instant.parse("2026-09-01T12:00:00Z").toEpochMilli()

    val p1 = addFile(
      store, File(protectedDir, "hero-v1.jpg"), FileKind.IMAGE, 2_000_000L, now,
      Modality.IMAGE, SegmentKind.IMAGE, unitAxis(3), width = 3000, height = 2000,
    )
    val p2 = addFile(
      store, File(protectedDir, "hero-v2.jpg"), FileKind.IMAGE, 1_900_000L, now - 1000L,
      Modality.IMAGE, SegmentKind.IMAGE, vecAtAngle(3, 4, 0.985f), width = 3000, height = 2000,
    )

    val scanner = SimilarPhotoScanner(store)
    assertEquals(1, scanner.findSimilarPhotoGroups().size)
    assertEquals(0, scanner.findSimilarPhotoGroups(protectedFolders = setOf(protectedDir.toPath())).size)
    assertTrue(store.fileById(p1.id) != null && store.fileById(p2.id) != null, "Protected photos must remain indexed/searchable")
  }
}
