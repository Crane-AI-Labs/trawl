package com.craneai.findr.search

import com.craneai.findr.core.FileKind
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.Modality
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
 * The desktop opens its index in a loop: when the vectors cannot be loaded the same [VectorIndex] is asked to load again on the next
 * try (22 Nov: "index open failed (MEMORY)", then "(OTHER)" on every retry for 40 hours). A load that dies half way, whatever the
 * error, must leave an index the next load can start from: it must not keep rows, trust a half-written file or fail differently.
 */
class VectorIndexLoadRetryTest {
  private lateinit var dir: File
  private val open = ArrayList<VectorIndex>()

  @Before fun setUp() { dir = Files.createTempDirectory("findr-retry").toFile() }
  @After fun tearDown() { open.forEach { runCatching { it.close() } }; dir.deleteRecursively() }

  private fun index(backing: Boolean) = VectorIndex(
    initialCapacity = 16, parallelism = 1, backing = if (backing) File(dir, "vectors.bin") else null, settleDelayMs = -1, rowsPerChunk = 1000,
  ).also { open += it }

  private val blob: ByteArray = run {
    val random = Random(5)
    val v = FloatArray(Fp16.DIM) { (random.nextDouble() * 2 - 1).toFloat() }
    val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
    Fp16.toBlob(FloatArray(v.size) { v[it] / n })
  }

  /** [rows] database rows, then [failure] (when not null) instead of the rest. */
  private fun source(rows: Int, failure: Throwable? = null): ((Long, Long, FileKind, Modality, Int, ByteArray) -> Unit) -> Unit = { sink ->
    for (s in 1..rows) sink(s.toLong(), s / 4L + 1, FileKind.PDF, Modality.TEXT, 0, blob)
    if (failure != null) throw failure
  }

  private fun retryAfter(backing: Boolean, failure: Throwable) {
    val ix = index(backing)
    val rows = 3500   // several chunks and several grows of the facts
    repeat(3) { attempt ->
      val thrown = runCatching { ix.loadFrom({ 7L }, source(2000 + attempt * 300, failure)) }.exceptionOrNull()
      assertEquals("attempt $attempt fails the same honest way, not by writing past an array", failure, thrown)
    }
    ix.loadFrom({ 7L }, source(rows))
    assertEquals(rows, ix.size)
    assertEquals(backing, ix.offHeap)
    // Every row answers: the vector is the same for all, so every score is ~1 and the row facts line up with the database's.
    val scores = ix.scores(FloatArray(Fp16.DIM) { Fp16.toFloat(((blob[2 * it].toInt() and 0xFF) or (blob[2 * it + 1].toInt() shl 8)).toShort()) })
    assertEquals(rows, scores.size)
    assertTrue("every row scores ~1", scores.all { it > 0.99f })
    ix.read { assertEquals((1..rows).map { it.toLong() }, (0 until ix.size).map { r -> ix.segmentId(r) }) }
  }

  @Test fun aMappedLoadThatRanOutOfMemoryCanBeLoadedAgainOnTheSameIndex() = retryAfter(true, OutOfMemoryError("test: heap"))

  @Test fun aHeapLoadThatRanOutOfMemoryCanBeLoadedAgainOnTheSameIndex() = retryAfter(false, OutOfMemoryError("test: heap"))

  @Test fun aLoadThatFailedAnotherWayCanBeLoadedAgain() = retryAfter(true, IllegalStateException("test: other"))

  @Test fun discardingTheFileEmptiesTheIndexAndTheNextLoadRebuildsFromTheDatabase() {
    val file = File(dir, "vectors.bin")
    val ix = index(true)
    ix.loadFrom({ 1L }, source(1200))
    ix.settleNow()
    assertTrue(file.isFile && file.length() > 0)
    ix.discardFile()
    assertEquals(0, ix.size)
    assertFalse("the cache file is gone", file.exists())
    ix.loadFrom({ 1L }, source(1200))   // nothing to adopt: rebuilt from the rows the database gives
    assertEquals(1200, ix.size)
    assertTrue(ix.offHeap)
    ix.read { assertEquals(1L, ix.segmentId(0)); assertEquals(1200L, ix.segmentId(1199)) }
  }
}
