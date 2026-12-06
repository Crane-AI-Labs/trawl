package com.craneai.findr.search

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.KindFilter
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import java.io.File
import java.nio.file.Files
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Verifies 0-byte-per-row Hubness Normalization (`VectorIndex.HubnessBank`):
 *  - Asymmetric CSLS hubness tax (`cos(q, d) - alpha * r_k(d)`) in `Searcher.search()`
 *  - Symmetric Mean-Centered + CSLS in `Searcher.similar()` (exact, two-stage, and scoped banks)
 *  - Guard invariants: inactive on tiny (`< 64` rows) or isotropic (`||μ|| < 0.30`) synthetic corpora
 */
class HubnessSearchTest {
  private lateinit var dir: File
  private lateinit var store: IndexStore
  private var nextId = 1L
  private val t0 = 1_700_000_000_000L

  @Before fun setUp() {
    dir = Files.createTempDirectory("findr-hubness").toFile()
    store = IndexStore.open(dir, log = {})
  }

  @After fun tearDown() {
    store.close()
    dir.deleteRecursively()
  }

  private fun unit(raw: FloatArray): FloatArray {
    var sq = 0.0
    for (x in raw) sq += x.toDouble() * x
    val inv = (1.0 / sqrt(sq)).toFloat()
    return FloatArray(raw.size) { raw[it] * inv }
  }

  private fun coneBg(rng: Random, coneWeight: Float = 0.85f): FloatArray {
    val raw = FloatArray(Fp16.DIM)
    raw[0] = coneWeight
    for (i in 10 until 200) raw[i] = (rng.nextDouble() * 2.0 - 1.0).toFloat()
    var orthoSq = 0.0
    for (i in 10 until 200) orthoSq += raw[i].toDouble() * raw[i]
    val targetOrtho = sqrt((1.0 - coneWeight * coneWeight).coerceAtLeast(0.01))
    val scale = (targetOrtho / sqrt(orthoSq)).toFloat()
    for (i in 10 until 200) raw[i] *= scale
    return unit(raw)
  }

  private fun coneVec(coneWeight: Float, topicAxis: Int, topicWeight: Float): FloatArray {
    val raw = FloatArray(Fp16.DIM)
    raw[0] = coneWeight
    raw[topicAxis] = topicWeight
    return unit(raw)
  }

  private fun addFile(
    vectors: VectorIndex,
    name: String,
    kind: FileKind,
    modality: Modality,
    segKind: SegmentKind,
    vec: FloatArray,
    uriPrefix: String = "content://media/external/file/",
  ): Long {
    val id = nextId++
    store.upsertFromCrawl(
      listOf(
        CrawlRecord(
          "external", id, "$uriPrefix$id", "Documents/", name, kind, null, 1024L, t0, dateMillis = t0,
        ),
      ),
    )
    val fileId = store.knownMediaStoreIds("external").getValue(id)
    val segIds = store.saveSegments(fileId, listOf(Segment(segKind, modality, text = null, vector = vec)), FileState.UNDERSTOOD)
    vectors.add(segIds[0], fileId, kind, modality, false, vec)
    return fileId
  }

  @Test fun anisotropicSearchSuppressesHubHijackInExactAndTwoStageModes() {
    val rng = Random(42)
    val exactVecs = VectorIndex(parallelism = 2)
    val twoStageVecs = VectorIndex(
      parallelism = 2,
      twoStage = TwoStage(stageDim = 256, candidates = 80, minRows = 80, scaleSample = 64),
    )
    try {
      val hubVec = coneVec(coneWeight = 0.999f, topicAxis = 5, topicWeight = 0.04f)
      val trueVec = coneVec(coneWeight = 0.68f, topicAxis = 3, topicWeight = 0.73f)
      val queryVec = coneVec(coneWeight = 0.94f, topicAxis = 3, topicWeight = 0.34f)

      val rawHubDot = VectorIndex.dotUnrolled(queryVec, 0, hubVec, 0, Fp16.DIM)
      val rawTrueDot = VectorIndex.dotUnrolled(queryVec, 0, trueVec, 0, Fp16.DIM)
      assertTrue("Fixture check: raw hub ($rawHubDot) must exceed raw true match ($rawTrueDot)", rawHubDot > rawTrueDot + 0.03f)

      for (vecs in listOf(exactVecs, twoStageVecs)) {
        repeat(118) { i -> addFile(vecs, "bg_${vecs.hashCode()}_$i.pdf", FileKind.PDF, Modality.TEXT, SegmentKind.CHUNK, coneBg(rng)) }
        addFile(vecs, "generic_hub.pdf", FileKind.PDF, Modality.TEXT, SegmentKind.CHUNK, hubVec)
        addFile(vecs, "solar_invoice.pdf", FileKind.PDF, Modality.TEXT, SegmentKind.CHUNK, trueVec)
      }

      // Exact mode
      val exactSearcher = Searcher(store, exactVecs)
      val exactModel = exactVecs.read { exactVecs.hubnessModel() }
      assertTrue("Anisotropic 120-row corpus must activate HubnessModel", exactModel.anyActive)
      val rExact = exactSearcher.search("unrelated words", queryVec, KindFilter.ALL, limit = 10)
      assertTrue("Exact search must return hits", rExact.hits.isNotEmpty())
      assertEquals("Hubness tax must promote true match over cone hub in exact mode", "solar_invoice.pdf", rExact.hits[0].file.name)

      // Two-stage mode
      val twoStageSearcher = Searcher(store, twoStageVecs)
      assertTrue(twoStageVecs.read { twoStageVecs.twoStageApplies() })
      val rTwoStage = twoStageSearcher.search("unrelated words", queryVec, KindFilter.ALL, limit = 10)
      assertTrue("Two-stage search must return hits", rTwoStage.hits.isNotEmpty())
      assertEquals("Hubness tax must promote true match over cone hub in two-stage mode", "solar_invoice.pdf", rTwoStage.hits[0].file.name)
    } finally {
      exactVecs.close()
      twoStageVecs.close()
    }
  }

  @Test fun anisotropicSimilarUsesSymmetricMeanCenteredCslsInExactTwoStageAndScopedBanks() {
    val rng = Random(99)
    val exactVecs = VectorIndex(parallelism = 2)
    val twoStageVecs = VectorIndex(
      parallelism = 2,
      twoStage = TwoStage(stageDim = 256, candidates = 80, minRows = 80, scaleSample = 64),
    )
    try {
      val hubVec = coneVec(coneWeight = 0.999f, topicAxis = 5, topicWeight = 0.04f)
      val trueTwinVec = coneVec(coneWeight = 0.68f, topicAxis = 3, topicWeight = 0.73f)
      val seedVec = coneVec(coneWeight = 0.94f, topicAxis = 3, topicWeight = 0.34f)

      var exactSeedId = -1L
      var twoStageSeedId = -1L
      for (vecs in listOf(exactVecs, twoStageVecs)) {
        repeat(118) { i -> addFile(vecs, "pbg_${vecs.hashCode()}_$i.jpg", FileKind.IMAGE, Modality.IMAGE, SegmentKind.IMAGE, coneBg(rng)) }
        addFile(vecs, "hub_photo.jpg", FileKind.IMAGE, Modality.IMAGE, SegmentKind.IMAGE, hubVec)
        addFile(vecs, "true_twin.jpg", FileKind.IMAGE, Modality.IMAGE, SegmentKind.IMAGE, trueTwinVec)
        val sid = addFile(vecs, "seed_photo.jpg", FileKind.IMAGE, Modality.IMAGE, SegmentKind.IMAGE, seedVec)
        if (vecs === exactVecs) exactSeedId = sid else twoStageSeedId = sid
      }

      // 1. Exact mode
      val rExact = Searcher(store, exactVecs).similar(exactSeedId, KindFilter.ALL, limit = 10)
      assertTrue(rExact.hits.isNotEmpty())
      assertEquals("Mean-centered CSLS must rank true_twin.jpg #1 over hub_photo.jpg (exact)", "true_twin.jpg", rExact.hits[0].file.name)
      assertFalse("Hub sitting on corpus mean must not beat true twin", rExact.hits[0].file.name == "hub_photo.jpg")

      // 2. Two-stage mode
      val rTwoStage = Searcher(store, twoStageVecs).similar(twoStageSeedId, KindFilter.ALL, limit = 10)
      assertTrue(rTwoStage.hits.isNotEmpty())
      assertEquals("Mean-centered CSLS must rank true_twin.jpg #1 over hub_photo.jpg (two-stage)", "true_twin.jpg", rTwoStage.hits[0].file.name)

      // 3. Scoped hubness banks (strictly in-scope rows, zero leakage)
      exactVecs.read {
        val scopedRows = (0 until exactVecs.size).filter { exactVecs.fileId(it) != exactSeedId }.toIntArray()
        val scopedBanks = exactVecs.buildScopedHubnessBanks(scopedRows)
        val imageBank = scopedBanks[Modality.IMAGE.ordinal]
        assertTrue("Scoped bank must activate for anisotropic IMAGE rows", imageBank != null)
        val seedCentered = Array(scopedBanks.size) { m -> scopedBanks[m]?.center(seedVec) }
        val fallback = exactVecs.scoresAt(seedVec, scopedRows)
        val adj = exactVecs.computeCenteredCslsScores(scopedRows, seedCentered, scopedBanks, 0.35f, fallback)
        val hubRowIdx = scopedRows.indexOfFirst { r -> store.filesByIds(setOf(exactVecs.fileId(r)))[exactVecs.fileId(r)]?.name == "hub_photo.jpg" }
        val twinRowIdx = scopedRows.indexOfFirst { r -> store.filesByIds(setOf(exactVecs.fileId(r)))[exactVecs.fileId(r)]?.name == "true_twin.jpg" }
        assertTrue("Scoped centered CSLS must rank true twin (${adj[twinRowIdx]}) above hub (${adj[hubRowIdx]})", adj[twinRowIdx] > adj[hubRowIdx])
      }
    } finally {
      exactVecs.close()
      twoStageVecs.close()
    }
  }

  @Test fun smallAndIsotropicCorporaKeepHubnessInactiveAndWritesInvalidateCache() {
    val rng = Random(7)
    val vecs = VectorIndex(parallelism = 1)
    try {
      // 1. Tiny anisotropic corpus (< 64 rows) -> MUST stay inactive!
      repeat(20) { i ->
        addFile(vecs, "tiny_$i.pdf", FileKind.PDF, Modality.TEXT, SegmentKind.CHUNK, coneBg(rng))
      }
      assertFalse("< 64 rows must keep HubnessModel inactive", vecs.read { vecs.hubnessModel().anyActive })

      // 2. Large isotropic corpus (>= 64 rows, ||μ|| < 0.30) -> MUST stay inactive!
      vecs.clear()
      repeat(100) { i ->
        val iso = unit(FloatArray(Fp16.DIM) { (rng.nextDouble() * 2.0 - 1.0).toFloat() })
        addFile(vecs, "iso_$i.pdf", FileKind.PDF, Modality.TEXT, SegmentKind.CHUNK, iso)
      }
      assertFalse("Isotropic corpus (||μ|| < 0.30) must keep HubnessModel inactive", vecs.read { vecs.hubnessModel().anyActive })

      // 3. Large anisotropic corpus -> active; clear() invalidates cache cleanly!
      vecs.clear()
      repeat(80) { i ->
        addFile(vecs, "aniso_$i.pdf", FileKind.PDF, Modality.TEXT, SegmentKind.CHUNK, coneBg(rng))
      }
      assertTrue(vecs.read { vecs.hubnessModel().anyActive })
      vecs.clear()
      assertFalse(vecs.read { vecs.hubnessModel().anyActive })
    } finally {
      vecs.close()
    }
  }
}
