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

  @Test fun streamingHubnessAndCenteredCslsMatchExactReferenceAcrossFp16AndSq8HeapAndVectorFile() {
    val rowCount = 600
    val configs = listOf(
      Triple("heap-fp16", VectorFormat.FP16, false),
      Triple("heap-sq8", VectorFormat.SQ8, false),
      Triple("file-fp16", VectorFormat.FP16, true),
      Triple("file-sq8", VectorFormat.SQ8, true),
    )
    val seedVec = coneVec(coneWeight = 0.92f, topicAxis = 3, topicWeight = 0.39f)
    for ((label, fmt, useFile) in configs) {
      val rng = Random(20261210L + fmt.ordinal)
      val backing = if (useFile) File(dir, "vec_$label.bin") else null
      val vecs = VectorIndex(parallelism = 4, backing = backing, format = fmt)
      try {
        for (i in 0 until rowCount) {
          val v = if (i % 25 == 0) coneVec(0.95f, (i % 8) + 2, 0.31f) else coneBg(rng)
          vecs.add(
            segmentId = i.toLong() + 1L,
            fileId = i.toLong() + 1L,
            kind = FileKind.PDF,
            modality = Modality.TEXT,
            late = false,
            vector = v,
          )
        }
        vecs.read {
          val model = vecs.hubnessModel()
          assertTrue("$label: HubnessModel must be active", model.anyActive)
          val allRows = IntArray(rowCount) { it }

          // Reference using readFloatVectors
          val refMat = vecs.readFloatVectors(allRows)
          val d = vecs.dim
          val bank = model.bank(Modality.TEXT.ordinal)!!
          val refRaw = FloatArray(rowCount) { i -> bank.rawHubness(refMat, i * d) }
          val actualRaw = vecs.computeRawHubness(allRows, model.banks)
          for (i in 0 until rowCount) {
            assertEquals("$label rawHubness mismatch at row $i", refRaw[i], actualRaw[i], 1e-6f)
          }

          val seedCentered = Array(model.banks.size) { m -> model.banks[m]?.center(seedVec) }
          val fallback = vecs.scoresAt(seedVec, allRows)
          val scratch = FloatArray(d)
          val refCsls = FloatArray(rowCount) { i ->
            val vc = bank.center(refMat, i * d, scratch)
            if (vc == null) fallback[i]
            else VectorIndex.dotUnrolled(seedCentered[Modality.TEXT.ordinal]!!, 0, vc, 0, d) - 0.35f * bank.centeredHubness(vc, 0)
          }
          val actualCsls = vecs.computeCenteredCslsScores(allRows, seedCentered, model.banks, 0.35f, fallback)
          for (i in 0 until rowCount) {
            assertEquals("$label centeredCsls mismatch at row $i", refCsls[i], actualCsls[i], 1e-6f)
          }
        }
      } finally {
        vecs.close()
      }
    }
  }

  @Test fun commonWordSearchWithLargeWordFilesBoundsExactHubnessRowsInFullAndTwoStageModes() {
    val hubnessRerankK = 160
    val exactAllLimit = 512
    val totalFiles = exactAllLimit + 220 // 732 files (> 512 exact-all cutoff)
    val rng = Random(314159L)
    val exactVecs = VectorIndex(parallelism = 2, format = VectorFormat.SQ8)
    val twoStageVecs = VectorIndex(
      parallelism = 2,
      format = VectorFormat.SQ8,
      twoStage = TwoStage(stageDim = 256, candidates = 400, minRows = 400, scaleSample = 128),
    )
    try {
      val trueVec = coneVec(coneWeight = 0.68f, topicAxis = 3, topicWeight = 0.73f)
      val queryVec = coneVec(coneWeight = 0.94f, topicAxis = 3, topicWeight = 0.34f)
      val batchRecords = ArrayList<CrawlRecord>(totalFiles)
      for (i in 0 until totalFiles) {
        val msId = nextId++
        val name = if (i == totalFiles - 1) "solar_invoice_target.pdf" else "invoice_doc_$i.pdf"
        batchRecords += CrawlRecord("external", msId, "content://media/external/file/$msId", "Documents/", name, FileKind.PDF, null, 2048L, t0, dateMillis = t0)
      }
      store.upsertFromCrawl(batchRecords)
      val idMap = store.knownMediaStoreIds("external")
      for (i in 0 until totalFiles) {
        val rec = batchRecords[i]
        val fileId = idMap.getValue(rec.mediaStoreId)
        val v = if (i == totalFiles - 1) trueVec else coneBg(rng)
        val segIds = store.saveSegments(fileId, listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "monthly invoice summary $i", vector = v)), FileState.UNDERSTOOD)
        exactVecs.add(segIds[0], fileId, FileKind.PDF, Modality.TEXT, false, v)
        twoStageVecs.add(segIds[0], fileId, FileKind.PDF, Modality.TEXT, false, v)
      }

      val maxAllowed = Modality.entries.size * 2 * hubnessRerankK

      // 1. Full exact mode (> HUBNESS_EXACT_ALL_LIMIT rows, ALL 732 files match FTS "invoice")
      val exactSearcher = Searcher(store, exactVecs)
      val resFull = exactSearcher.search("invoice", queryVec, KindFilter.ALL, limit = 10)
      assertTrue("Full search with large wordFiles must return hits", resFull.hits.isNotEmpty())
      assertEquals("solar_invoice_target.pdf", resFull.hits[0].file.name)
      assertTrue(
        "Full search exact hubness rows (${exactSearcher.lastExactHubnessRowCount}) must be strictly bounded <= $maxAllowed (not $totalFiles!)",
        exactSearcher.lastExactHubnessRowCount in 1..maxAllowed && exactSearcher.lastExactHubnessRowCount <= 2 * hubnessRerankK,
      )

      // 2. Two-stage candidate mode
      val twoStageSearcher = Searcher(store, twoStageVecs)
      assertTrue(twoStageVecs.read { twoStageVecs.twoStageApplies() })
      val resTwoStage = twoStageSearcher.search("invoice", queryVec, KindFilter.ALL, limit = 10)
      assertTrue("Two-stage search with large wordFiles must return hits", resTwoStage.hits.isNotEmpty())
      assertEquals("solar_invoice_target.pdf", resTwoStage.hits[0].file.name)
      assertTrue(
        "Two-stage exact hubness rows (${twoStageSearcher.lastExactHubnessRowCount}) must be strictly bounded <= ${2 * hubnessRerankK}",
        twoStageSearcher.lastExactHubnessRowCount in 1..(2 * hubnessRerankK),
      )
    } finally {
      exactVecs.close()
      twoStageVecs.close()
    }
  }
}
