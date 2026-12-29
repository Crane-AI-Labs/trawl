package com.craneai.findr.search

import com.craneai.findr.core.FileKind
import com.craneai.findr.index.Modality
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Verifies [VectorIndex.scaleSample] caching, exact parity with [Fusion.scaleRows], filtered [only]/[skip] parity,
 * and cache invalidation across every write mutation.
 */
class VectorIndexScaleSampleTest {

  private fun unitVec(dim: Int, hot: Int): FloatArray = FloatArray(dim) { if (it == hot % dim) 1f else 0f }

  private fun referenceSample(v: VectorIndex, only: Int = -1, skip: Long = -1L): VectorIndex.ScaleSample = v.read {
    val n = v.size
    val groups = Modality.entries.size
    val modality = IntArray(n) { v.modalityOrdinal(it) }
    val onScale = Fusion.scaleRows(modality, BooleanArray(n) { !v.isLate(it) }, BooleanArray(n) { v.isStale(it) })
    if (only >= 0 || skip >= 0) {
      for (row in 0 until n) {
        if ((only >= 0 && modality[row] != only) || (skip >= 0 && v.fileId(row) == skip)) onScale[row] = false
      }
    }
    val groupRows = IntArray(groups)
    for (row in 0 until n) if (onScale[row]) groupRows[modality[row]]++
    val sample = checkNotNull(v.twoStage).scaleSample
    val seen = IntArray(groups)
    val picked = IntArray(groupRows.sumOf { minOf(it, sample) })
    val mods = IntArray(picked.size)
    var taken = 0
    for (row in 0 until n) if (onScale[row]) {
      val g = modality[row]
      if ((seen[g] + 1).toLong() * sample / groupRows[g] > seen[g].toLong() * sample / groupRows[g]) {
        picked[taken] = row
        mods[taken] = g
        taken++
      }
      seen[g]++
    }
    VectorIndex.ScaleSample(groupRows, picked, mods)
  }

  @Test fun cachedSampleMatchesReferenceAndReusesInstance() {
    val v = VectorIndex(dim = 16, parallelism = 1, twoStage = TwoStage(stageDim = 8, candidates = 10, minRows = 20, scaleSample = 7))
    try {
      // 30 current TEXT (> MIN_GROUP so stale TEXT excluded), 5 current + 10 stale IMAGE (< MIN_GROUP so stale IMAGE included), plus late rows
      var seg = 1L
      for (i in 0 until 30) v.add(seg++, 100L + i, FileKind.PDF, Modality.TEXT, late = false, vector = unitVec(16, i))
      for (i in 0 until 8) v.add(seg++, 200L + i, FileKind.PDF, Modality.TEXT, late = false, vector = unitVec(16, i), stale = true)
      for (i in 0 until 12) v.add(seg++, 100L + (i % 5), FileKind.PDF, Modality.TEXT, late = true, vector = unitVec(16, i))
      for (i in 0 until 5) v.add(seg++, 300L + i, FileKind.IMAGE, Modality.IMAGE, late = false, vector = unitVec(16, i))
      for (i in 0 until 10) v.add(seg++, 400L + i, FileKind.IMAGE, Modality.IMAGE, late = false, vector = unitVec(16, i), stale = true)

      val s1 = v.read { v.scaleSample() }
      val s2 = v.read { v.scaleSample() }
      assertSame("unfiltered scaleSample must return cached instance across reads", s1, s2)

      val ref = referenceSample(v)
      assertArrayEquals(ref.groupRows, s1.groupRows)
      assertArrayEquals(ref.pickedRows, s1.pickedRows)
      assertArrayEquals(ref.pickedModalities, s1.pickedModalities)

      // Filtered (only / skip) parity with reference
      for (only in listOf(-1, Modality.TEXT.ordinal, Modality.IMAGE.ordinal)) {
        for (skip in listOf(-1L, 100L, 300L)) {
          val got = v.read { v.scaleSample(only, skip) }
          val want = referenceSample(v, only, skip)
          assertArrayEquals("groupRows mismatch for only=$only skip=$skip", want.groupRows, got.groupRows)
          assertArrayEquals("pickedRows mismatch for only=$only skip=$skip", want.pickedRows, got.pickedRows)
          assertArrayEquals("pickedModalities mismatch for only=$only skip=$skip", want.pickedModalities, got.pickedModalities)
        }
      }

      // Mutations invalidate the cache
      v.add(seg++, 500L, FileKind.IMAGE, Modality.IMAGE, late = false, vector = unitVec(16, 1))
      val afterAdd = v.read { v.scaleSample() }
      assertNotSame(s1, afterAdd)
      assertEquals(s1.groupRows[Modality.IMAGE.ordinal] + 1, afterAdd.groupRows[Modality.IMAGE.ordinal])

      v.removeFile(500L)
      val afterRemove = v.read { v.scaleSample() }
      assertNotSame(afterAdd, afterRemove)
      assertArrayEquals(s1.groupRows, afterRemove.groupRows)

      v.markStale(setOf(Modality.TEXT))
      val afterStale = v.read { v.scaleSample() }
      assertNotSame(afterRemove, afterStale)
      assertArrayEquals(referenceSample(v).groupRows, afterStale.groupRows)

      v.discardFile()
      val afterDiscard = v.read { v.scaleSample() }
      assertNotSame(afterStale, afterDiscard)
      assertEquals(0, afterDiscard.pickedRows.size)
    } finally {
      v.close()
    }
  }
}
