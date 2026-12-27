package com.craneai.findr.search

import com.craneai.findr.core.FileKind
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Permanent hardware-engineer I/O, fsync, and memory-bandwidth regression ceilings for [VectorIndex] and [VectorFile]
 * across both [VectorFormat.FP16] (v2) and [VectorFormat.SQ8] (v3).
 */
class VectorIoCeilingTest {
  private lateinit var dir: File
  private val open = ArrayList<VectorIndex>()

  @Before fun setUp() { dir = Files.createTempDirectory("findr-vec-ceil").toFile() }

  @After fun tearDown() {
    open.forEach { runCatching { it.close() } }
    dir.deleteRecursively()
  }

  private fun unit(random: Random, dim: Int = Fp16.DIM): FloatArray {
    val v = FloatArray(dim) { (random.nextDouble() * 2 - 1).toFloat() }
    val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
    return FloatArray(dim) { v[it] / n }
  }

  private fun mapped(
    name: String,
    rowsPerChunk: Int = 1000,
    dim: Int = Fp16.DIM,
    holds: Set<Modality> = VectorIndex.EMBEDDING_GEMMA,
    twoStage: TwoStage? = TwoStage.DEFAULT,
    format: VectorFormat = VectorFormat.FP16,
  ) = VectorIndex(
    dim = dim,
    initialCapacity = 64,
    parallelism = 2,
    holds = holds,
    backing = File(dir, name),
    settleDelayMs = -1,
    quiet = { true },
    rowsPerChunk = rowsPerChunk,
    twoStage = twoStage,
    format = format,
  ).also { open += it }

  @Test fun removeFileAndRemoveFilesSkipAbsentFilesInO1WithoutOpeningSettledVectorFile() {
    val rng = Random(42)
    val blob = Fp16.toBlob(unit(rng))
    for (fmt in listOf(VectorFormat.FP16, VectorFormat.SQ8)) {
      val index = mapped("o1-skip-${fmt.name}.bin", rowsPerChunk = 1000, twoStage = TwoStage.DEFAULT, format = fmt)
      index.loadFrom({ 11L }) { sink ->
        for (f in 1L..2500L) {
          sink(f * 2 - 1, f, FileKind.DOCUMENT, Modality.TEXT, 0, blob)
          sink(f * 2, f, FileKind.DOCUMENT, Modality.TEXT, 0, blob)
        }
      }
      assertEquals(5_000, index.size)
      assertTrue(index.settleNow())
      assertFalse("$fmt: settled file must start closed for change", index.fileOpen)

      val headersBefore = index.fileHeaderWrites
      val t0 = System.nanoTime()
      for (missing in 100_000L until 105_000L) {
        assertEquals(0, index.removeFile(missing))
      }
      assertEquals(0, index.removeFiles((200_000L until 200_500L).toList()))
      val elapsedMs = (System.nanoTime() - t0) / 1_000_000

      assertFalse("$fmt: absent removeFile must NOT mark a settled VectorFile open", index.fileOpen)
      assertEquals("$fmt: absent removeFile must write 0 headers", headersBefore, index.fileHeaderWrites)
      assertTrue("$fmt: 5,000 O(1) skips took ${elapsedMs}ms (ceiling <= 250ms)", elapsedMs <= 250)

      // Real removal still works cleanly and second remove is a zero-fsync no-op.
      assertEquals(2, index.removeFile(1234L))
      assertEquals(4_998, index.size)
      assertTrue(index.settleNow())
      assertFalse(index.fileOpen)
      assertEquals(0, index.removeFile(1234L))
      assertFalse("$fmt: second remove of same file must NOT reopen VectorFile", index.fileOpen)
    }
  }

  @Test fun quickVectorsLoadFileSkipsDocumentsWithZeroClipRowsAndZeroFsyncs() {
    val storeDir = File(dir, "store").apply { mkdirs() }
    val store = IndexStore.open(storeDir)
    try {
      val rng = Random(77)
      val quick = mapped("quick.bin", rowsPerChunk = 256, dim = IndexStore.QUICK_DIM, holds = VectorIndex.QUICK_LOOK, twoStage = null)
      val clipBlob = Fp16.toBlob(unit(rng, IndexStore.QUICK_DIM))
      quick.loadFrom({ store.vectorGeneration(true) }) { sink ->
        for (i in 10_001L..10_500L) sink(i, i, FileKind.IMAGE, Modality.CLIP, 0, clipBlob)
      }
      assertTrue(quick.settleNow())
      assertFalse(quick.fileOpen)

      store.upsertFromCrawl(listOf(CrawlRecord("desktop", 9001L, "file:///doc.txt", "", "doc.txt", FileKind.DOCUMENT, null, 128L, 1L)))
      val docId = store.read { db -> db.long("SELECT id FROM files WHERE mediastore_id = 9001") }!!
      store.saveSegments(docId, listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, 1L, 1L, "clinical note", unit(rng))), FileState.UNDERSTOOD)

      val headersBefore = quick.fileHeaderWrites
      quick.loadFile(store, docId)
      assertFalse("quickVectors.loadFile for a text doc must NOT dirty/fsync VectorFile", quick.fileOpen)
      assertEquals("quickVectors.loadFile for a text doc must write 0 headers", headersBefore, quick.fileHeaderWrites)
      assertEquals(500, quick.size)
    } finally {
      store.close()
    }
  }

  @Test fun bulkLoadFromWritesConstantHeadersAndSettlesMultiChunkWithOneDataBarrier() {
    val rng = Random(99)
    val blob = Fp16.toBlob(unit(rng))
    val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    for (fmt in listOf(VectorFormat.FP16, VectorFormat.SQ8)) {
      val name = "bulk-${fmt.name}.bin"
      val index = mapped(name, rowsPerChunk = 1000, twoStage = TwoStage.DEFAULT, format = fmt)
      index.loadFrom({ 42L }) { sink ->
        for (i in 1L..5_000L) sink(i, i, FileKind.PDF, Modality.TEXT, 0, blob)
      }
      assertTrue("$fmt: bulk loadFrom header writes=${index.fileHeaderWrites} (ceiling <= 4)", index.fileHeaderWrites <= 4L)
      assertTrue(index.settleNow())
      if (!isWindows) {
        assertEquals("$fmt: POSIX multi-chunk settle must issue 2 barriers (1 data + 1 header)", 2L, index.fileSettleBarriers)
      }
      index.close()

      val reopened = mapped(name, rowsPerChunk = 1000, twoStage = TwoStage.DEFAULT, format = fmt)
      reopened.loadFrom({ 42L }) { throw AssertionError("settled $fmt VectorFile must be adopted without reading SQLite") }
      assertEquals(5_000, reopened.size)
      assertTrue(reopened.offHeap)
    }
  }

  @Test fun twoStageDefaultActivatesAt20kRowsAndRecoversPlantedTopMatchesBitExact() {
    val rng = Random(123)
    val index = mapped("twostage.bin", rowsPerChunk = 4096, twoStage = TwoStage.DEFAULT, format = VectorFormat.FP16)
    val query = unit(rng)
    val plantedSegments = HashSet<Long>()
    val bgBlobs = Array(64) { Fp16.toBlob(unit(rng)) }
    val targetBlobs = Array(5) { idx ->
      val v = FloatArray(Fp16.DIM) { d -> query[d] * 0.96f + (rng.nextFloat() - 0.5f) * 0.02f * (idx + 1) }
      val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
      Fp16.toBlob(FloatArray(Fp16.DIM) { v[it] / n })
    }
    index.loadFrom({ 7L }) { sink ->
      for (i in 1L..20_500L) {
        val b = if (i <= 5L) { plantedSegments += i; targetBlobs[(i - 1).toInt()] } else bgBlobs[(i % 64L).toInt()]
        sink(i, i, FileKind.DOCUMENT, Modality.TEXT, 0, b)
      }
    }
    assertTrue("TwoStage.DEFAULT must activate at 20,500 rows", index.twoStageApplies())
    val allowed = BooleanArray(FileKind.entries.size) { true }
    val fullScores = index.scores(query)
    index.read {
      val candidates = index.stageCandidates(query, allowed)
      assertEquals(TwoStage.DEFAULT.candidates, candidates.size)
      val stage2 = index.scoresAt(query, candidates)
      val candSegs = candidates.map { index.segmentId(it) }.toSet()
      for (seg in plantedSegments) assertTrue("planted top match $seg missing from TwoStage candidates", seg in candSegs)
      for (i in candidates.indices) {
        assertEquals(fullScores[candidates[i]].toRawBits(), stage2[i].toRawBits())
      }
    }
  }

  @Test fun vectorFileShredOverwritesEveryByteWithZeros() {
    val f = File(dir, "secret.bin")
    val index = mapped("secret.bin", rowsPerChunk = 128, twoStage = TwoStage.DEFAULT, format = VectorFormat.SQ8)
    val rng = Random(55)
    for (i in 1L..32L) index.add(i, i, FileKind.DOCUMENT, Modality.TEXT, false, unit(rng))
    assertTrue(index.settleNow())
    val shredded = index.shred()
    assertTrue("expected non-empty shredded file", shredded > VectorFile.HEADER)
    val bytes = f.readBytes()
    assertTrue("every byte on disk must be 0x00 after shred", bytes.all { it == 0.toByte() })
  }
}
