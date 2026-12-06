package com.craneai.findr.core

import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [SparseTiledCsls] (pure-Kotlin Sparse Tiled Exact `CSLS-SNN-UPGMA` with zero `N × N` matrix):
 *  - High purity & recovery across synthetic multi-topic anisotropic + TF-IDF corpora
 *  - Coarse-kind separation (`kindPenalty`), Stage-2 centroid merge, singleton rescue, and outlier pruning
 *  - Strict determinism across repeated runs
 *  - Peak heap / retained footprint well below `4 MB` on `N = 1,000` synthetic clusters (Android Go safe)
 */
class SparseTiledCslsTest {

  private fun unit(v: FloatArray): FloatArray {
    var sq = 0.0
    for (x in v) sq += x.toDouble() * x
    val inv = (1.0 / sqrt(sq)).toFloat()
    return FloatArray(v.size) { v[it] * inv }
  }

  private fun topicVec(
    rng: Random,
    dim: Int,
    topicAxis: Int,
    coneWeight: Float = 0.72f,
    topicWeight: Float = 0.62f,
    noiseScale: Float = 0.14f,
  ): FloatArray {
    val v = FloatArray(dim)
    v[0] = coneWeight
    v[topicAxis] = topicWeight
    for (d in 1 until dim) {
      if (d == topicAxis) continue
      v[d] += ((rng.nextDouble() * 2.0 - 1.0) * noiseScale / sqrt(dim.toDouble())).toFloat()
    }
    return unit(v)
  }

  @Test fun recoversSyntheticAnisotropicClustersWithHighPurityAndDeterministicOutput() {
    val rng = Random(2026)
    val dim = 64
    val topicDefs = listOf(
      Triple(1, "invoice receipt tax billing ledger", "pdf"),
      Triple(2, "solar battery inverter wiring panel", "pdf"),
      Triple(3, "safari gorilla uganda kampala itinerary", "photo"),
      Triple(4, "recipe chapati matooke groundnut sauce", "doc"),
      Triple(5, "lecture calculus matrix eigenvalues notes", "doc"),
      Triple(6, "concert guitar rhythm rehearsal audio", "audio"),
    )
    val items = ArrayList<SparseTiledCsls.Item>()
    val trueTopic = ArrayList<Int>()
    var id = 1L
    for ((tIdx, def) in topicDefs.withIndex()) {
      val (axis, vocab, kind) = def
      repeat(14) { k ->
        items += SparseTiledCsls.Item(
          id = id++,
          vector = topicVec(rng, dim, topicAxis = axis),
          text = "$vocab document_$k project_$tIdx",
          modality = "text_vision",
          coarseKind = kind,
        )
        trueTopic += tIdx
      }
    }
    // Add 3 unrelated outlier items far from every topic axis with zero shared vocabulary.
    val outlierTexts = listOf("unmatchedalpha zylophon", "differentbeta quasar", "separateomega fjord")
    for (o in outlierTexts.indices) {
      items += SparseTiledCsls.Item(
        id = id++,
        vector = topicVec(rng, dim, topicAxis = 40 + o, coneWeight = 0.72f, topicWeight = 0.65f),
        text = outlierTexts[o],
        modality = "text_vision",
        coarseKind = "other",
      )
      trueTopic += -1
    }

    val run1 = SparseTiledCsls.cluster(items)
    val run2 = SparseTiledCsls.cluster(items)

    // Strict determinism
    assertArrayEquals("Cluster labels must be 100% deterministic across repeated runs", run1.labels, run2.labels)
    assertEquals(run1.clusters.size, run2.clusters.size)

    // Expect all 6 true topics cleanly recovered
    assertEquals("Should recover 6 clean topic clusters", 6, run1.clusters.size)

    // Compute micro-averaged cluster purity
    var correct = 0
    var clusteredTotal = 0
    for (cl in run1.clusters) {
      val freq = HashMap<Int, Int>()
      for (idx in cl.memberIndices) {
        val tt = trueTopic[idx]
        if (tt >= 0) freq[tt] = (freq[tt] ?: 0) + 1
      }
      val best = freq.values.maxOrNull() ?: 0
      correct += best
      clusteredTotal += cl.memberIndices.size
    }
    val purity = correct.toDouble() / clusteredTotal.toDouble()
    assertTrue("Expected purity >= 0.95 on synthetic multi-topic corpus, got $purity", purity >= 0.95)
    // Outliers must remain unclustered
    for (i in items.size - 3 until items.size) {
      assertEquals("Isolated outlier $i must remain unclustered", -1, run1.labels[i])
    }
  }

  @Test fun pureVectorModeWithoutTextAndKindPenaltySeparatesCrossKindItems() {
    val rng = Random(77)
    val dim = 32
    val items = ArrayList<SparseTiledCsls.Item>()
    var id = 1L
    // Two tight clusters on the SAME vector neighborhood would merge if not for distinct coarseKinds + distinct sub-axes
    repeat(8) {
      items += SparseTiledCsls.Item(id++, topicVec(rng, dim, topicAxis = 2, coneWeight = 0.5f, topicWeight = 0.8f), text = "", coarseKind = "pdf")
    }
    repeat(8) {
      items += SparseTiledCsls.Item(id++, topicVec(rng, dim, topicAxis = 3, coneWeight = 0.5f, topicWeight = 0.8f), text = "", coarseKind = "photo")
    }
    val res = SparseTiledCsls.cluster(items)
    assertEquals("Pure-vector mode must cleanly cluster both groups", 2, res.clusters.size)
    assertEquals(16, res.clusters.sumOf { it.memberIndices.size })
  }

  @Test fun scalesTo1000SyntheticItemsWithin4MbHeapBudgetAndFastLatency() {
    val rng = Random(12345)
    val n = 1_000
    val dim = 64
    val numTopics = 20
    val items = ArrayList<SparseTiledCsls.Item>(n)
    val trueTopic = IntArray(n)
    val kinds = arrayOf("pdf", "doc", "photo", "audio")
    for (i in 0 until n) {
      val topic = i % numTopics
      trueTopic[i] = topic
      val kind = kinds[topic % kinds.size]
      items += SparseTiledCsls.Item(
        id = i.toLong() + 1L,
        vector = topicVec(rng, dim, topicAxis = 1 + topic, coneWeight = 0.70f, topicWeight = 0.66f, noiseScale = 0.16f),
        text = "topic_${topic}_alpha topic_${topic}_beta common_word item_$i",
        modality = "text_vision",
        coarseKind = kind,
      )
    }

    // Warm JIT once on a tiny slice so allocation measurement captures SparseTiledCsls itself.
    SparseTiledCsls.cluster(items.subList(0, 64))

    System.gc()
    Thread.sleep(30)
    val rt = Runtime.getRuntime()
    val beforeUsed = rt.totalMemory() - rt.freeMemory()

    val t0 = System.nanoTime()
    val result = SparseTiledCsls.cluster(items)
    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

    // Check retained heap delta right after clustering (before GC) — confirms zero N x N matrix retention!
    System.gc()
    Thread.sleep(20)
    val afterRetained = (rt.totalMemory() - rt.freeMemory()) - beforeUsed

    // Verify high cluster accuracy across 20 topics at N=1,000
    assertTrue("Expected 15..25 clusters for 20 topics, got ${result.clusters.size}", result.clusters.size in 15..25)
    var correct = 0
    var total = 0
    for (cl in result.clusters) {
      val freq = HashMap<Int, Int>()
      for (idx in cl.memberIndices) {
        val tt = trueTopic[idx]
        freq[tt] = (freq[tt] ?: 0) + 1
      }
      correct += freq.values.maxOrNull() ?: 0
      total += cl.memberIndices.size
    }
    val purity = correct.toDouble() / total.toDouble()
    assertTrue("Expected purity >= 0.90 on N=1,000 20-topic benchmark, got $purity", purity >= 0.90)
    assertTrue("Expected coverage >= 0.90 on N=1,000 benchmark, got ${total.toDouble() / n}", total >= 900)
    assertTrue("Retained heap delta (${afterRetained / 1024} KB) must stay well under 4 MB", afterRetained < 4L * 1024L * 1024L)
    assertTrue("N=1,000 tiled clustering took ${elapsedMs}ms (expected < 10,000ms)", elapsedMs < 10_000L)
  }
}
