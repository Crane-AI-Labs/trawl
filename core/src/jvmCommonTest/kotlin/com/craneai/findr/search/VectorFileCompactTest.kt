package com.craneai.findr.search

import com.craneai.findr.core.FileKind
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.Modality
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.sqrt
import kotlin.random.Random

/** After a big purge the mapped vector file is cut back to what its rows need, and stays a file the next start can adopt and extend. */
class VectorFileCompactTest {
  private lateinit var dir: File
  private val open = ArrayList<VectorIndex>()

  @Before fun setUp() { dir = Files.createTempDirectory("findr-compact").toFile() }
  @After fun tearDown() { open.forEach { runCatching { it.close() } }; dir.deleteRecursively() }

  private val backing get() = File(dir, "vectors.bin")
  private fun index() = VectorIndex(initialCapacity = 16, parallelism = 1, backing = backing, settleDelayMs = -1, rowsPerChunk = 500).also { open += it }

  private fun unit(random: Random): FloatArray {
    val v = FloatArray(Fp16.DIM) { (random.nextDouble() * 2 - 1).toFloat() }
    val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
    return FloatArray(v.size) { v[it] / n }
  }

  @Test fun anEightyPercentPurgeGivesTheChunksBackAndTheIndexStillAnswersSettlesAndGrows() {
    val random = Random(3)
    val vectors = List(4000) { unit(random) }
    val gen = longArrayOf(1)
    val ix = index()
    ix.loadFrom({ gen[0] }) { }
    // 1000 files of 4 rows; the last 800 files are removed, so the 800 rows that stay are file 1..200.
    for (r in 0 until 4000) ix.add(r + 1L, r / 4 + 1L, FileKind.PDF, Modality.TEXT, false, vectors[r])
    val full = backing.length()
    ix.removeFiles((201L..1000L).toList())
    assertEquals(800, ix.size)
    assertEquals("removing rows does not shrink the file", full, backing.length())
    val freed = ix.compact()
    assertTrue("the file got smaller: freed $freed", freed > 0)
    assertEquals(full - freed, backing.length())
    assertEquals("800 rows need 2 chunks of 500", 4096L + 2 * (500L * (24 + Fp16.DIM * 2)), backing.length())
    // Every remaining row still scores against itself.
    for (probe in listOf(0, 399, 799)) {
      val scores = ix.scores(vectors[probe])
      assertTrue("row $probe", scores[probe] > 0.99f)
    }
    // It grows again from where it was cut, and settles as a file the next start adopts.
    for (r in 0 until 600) ix.add(10_000L + r, 5_000L + r / 4, FileKind.PDF, Modality.TEXT, false, vectors[r])
    assertEquals(1400, ix.size)
    gen[0] = 2
    assertTrue(ix.settleNow())
    ix.close()
    val again = index()
    var rebuilt = false
    again.loadFrom({ gen[0] }) { rebuilt = true }
    assertTrue("the compacted, grown and settled file is adopted, not rebuilt", !rebuilt)
    assertEquals(1400, again.size)
    assertTrue(again.scores(vectors[10])[10] > 0.99f)
  }

  @Test fun anIndexWithNothingToGiveBackIsLeftAlone() {
    val random = Random(4)
    val ix = index()
    ix.loadFrom({ 1L }) { }
    repeat(600) { ix.add(it + 1L, it + 1L, FileKind.PDF, Modality.TEXT, false, unit(random)) }
    val size = backing.length()
    assertEquals(0L, ix.compact())
    assertEquals(size, backing.length())
    assertEquals("a heap index has no file to cut", 0L, VectorIndex(parallelism = 1).compact())
  }

  @Test fun anEmptiedIndexKeepsOnlyItsHeaderAndStartsAgain() {
    val random = Random(5)
    val ix = index()
    ix.loadFrom({ 1L }) { }
    repeat(1200) { ix.add(it + 1L, it + 1L, FileKind.PDF, Modality.TEXT, false, unit(random)) }
    ix.removeFiles((1L..1200L).toList())
    assertTrue(ix.compact() > 0)
    assertEquals(4096L, backing.length())
    ix.add(1L, 1L, FileKind.PDF, Modality.TEXT, false, unit(random))
    assertEquals(1, ix.size)
  }
}
