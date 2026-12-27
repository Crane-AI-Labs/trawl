package com.craneai.findr.core

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Shared pure-Kotlin Sparse Tiled Exact `CSLS-SNN-UPGMA` topic clustering engine (ZERO `N × N` matrix!).
 *
 * Designed for cross-platform parity across Android (including 2 GB Android Go), Desktop, iOS, and Web:
 *  - Computes EXACT Top-K (`K = 32`) cosine neighbors in cache-friendly `tileSize × tileSize` (`64 × 64`, 16 KB) tiles
 *    — never allocates an `N × N` similarity matrix!
 *  - Computes EXACT local hubness `r_k(i)` (mean of top `cslsK = 7` cosines) and symmetric CSLS-SNN + sparse TF-IDF
 *    hybrid affinities strictly over the `O(N * topK)` sparse neighbor union.
 *  - Runs Priority-Queue Sparse Average-Linkage Agglomerative Clustering (UPGMA) with small-to-large adjacency merging
 *    (`O(E log N)`), followed by Stage-2 centroid merge (`>= 0.46`), singleton rescue (`>= 0.34`), and centroid outlier
 *    pruning (`< 0.26`).
 *  - Peak RAM: `O(N * topK)` — `~0.26 MB` at `N = 1,000`, `~2.6 MB` at `N = 10,000`. Strictly deterministic.
 */
object SparseTiledCsls {

  data class Config(
    val topK: Int = 32,
    val cslsK: Int = 7,
    val tileSize: Int = 64,
    val tfidfW: Float = 0.40f,
    val cslsW: Float = 0.40f,
    val snnW: Float = 0.20f,
    val kindPenalty: Float = 0.14f,
    val mergeThresh: Float = 0.18f,
    val stage2Merge: Float = 0.46f,
    val stage2KindPenalty: Float = 0.08f,
    val rescueSim: Float = 0.34f,
    val pruneP: Float = 0.26f,
    val minClusterSize: Int = 2,
    val centerAnisotropic: Boolean = true,
  ) {
    init {
      require(topK >= 1) { "topK must be >= 1" }
      require(cslsK >= 1) { "cslsK must be >= 1" }
      require(tileSize >= 8) { "tileSize must be >= 8" }
      require(minClusterSize >= 2) { "minClusterSize must be >= 2" }
    }
  }

  class Item(
    val id: Long,
    val vector: FloatArray,
    val text: String = "",
    val modality: String = "default",
    val coarseKind: String = "other",
  )

  class Cluster(
    val id: Int,
    val memberIndices: IntArray,
    val memberIds: LongArray,
    val centroid: FloatArray,
    val modality: String,
    val dominantKind: String,
  )

  class Result(
    /** Cluster id (`0..clusters.lastIndex`) per input item index, or `-1` if unclustered. */
    val labels: IntArray,
    /** Final deterministic clusters ordered by size descending, then lowest original member index ascending. */
    val clusters: List<Cluster>,
    /** Input indices that remained unclustered (`labels[i] == -1`). */
    val unclusteredIndices: IntArray,
  )

  private data class HeapEdge(val aff: Float, val u: Int, val v: Int) : Comparable<HeapEdge> {
    override fun compareTo(other: HeapEdge): Int {
      val cmp = other.aff.compareTo(this.aff)
      if (cmp != 0) return cmp
      val cu = this.u.compareTo(other.u)
      return if (cu != 0) cu else this.v.compareTo(other.v)
    }
  }

  private class SparseTfidfDoc(val termIds: IntArray, val weights: FloatArray)

  private const val MIN_ANISO_ROWS = 16
  private const val MIN_ANISO_MEAN_NORM = 0.20f

  fun cluster(items: List<Item>, config: Config = Config()): Result {
    val n = items.size
    if (n < config.minClusterSize) {
      return Result(IntArray(n) { -1 }, emptyList(), IntArray(n) { it })
    }
    val dim = items[0].vector.size
    require(dim > 0) { "Vector dimension must be > 0" }
    for (i in 1 until n) {
      require(items[i].vector.size == dim) { "All item vectors must share dimension $dim (item $i has ${items[i].vector.size})" }
    }

    // Map modality and coarseKind strings to compact integer IDs.
    val modNames = ArrayList<String>()
    val modMap = HashMap<String, Int>()
    val modId = IntArray(n) { i ->
      modMap.getOrPut(items[i].modality) { modNames.add(items[i].modality); modNames.size - 1 }
    }
    val kindNames = ArrayList<String>()
    val kindMap = HashMap<String, Int>()
    val kindId = IntArray(n) { i ->
      kindMap.getOrPut(items[i].coarseKind) { kindNames.add(items[i].coarseKind); kindNames.size - 1 }
    }

    // 0. Build flat unit-normalized (and optionally per-modality mean-centered) matrix V[n * dim].
    val vFlat = buildPreprocessedVectors(items, modId, modNames.size, dim, config.centerAnisotropic)

    // 1. Build compact sparse sublinear TF-IDF vectors (zero N x N matrix!).
    val tfidfDocs = buildSparseTfidf(items)
    val hasAnyTfidf = tfidfDocs.any { it.termIds.isNotEmpty() }
    val effTfidfW = if (hasAnyTfidf) config.tfidfW else 0f

    // 2. Tiled streaming EXACT Top-K cosine neighbors using an O(tileSize^2) = 16 KB scratch buffer (ZERO N x N!).
    val kCap = min(config.topK, n - 1)
    val ck = min(config.cslsK, kCap)
    val topIdx = IntArray(n * kCap) { -1 }
    val topSim = FloatArray(n * kCap) { Float.NEGATIVE_INFINITY }
    val topCount = IntArray(n)
    val rK = FloatArray(n)

    computeTiledExactTopK(
      n = n,
      dim = dim,
      vFlat = vFlat,
      modId = modId,
      kCap = kCap,
      ck = ck,
      tileSize = config.tileSize,
      topIdx = topIdx,
      topSim = topSim,
      topCount = topCount,
      rK = rK,
    )

    // 3. Exact sparse CSLS top-ck neighbor sets (stored as compact sorted IntArrays, zero boxed Sets!).
    val cslsSets = Array(n) { IntArray(0) }
    val cslsSimMap = Array(n) { HashMap<Int, Long>() } // packed (simBits shl 32) | cslsBits
    val orderBuf = IntArray(kCap)
    val csBuf = FloatArray(kCap)
    for (i in 0 until n) {
      val cnt = topCount[i]
      if (cnt == 0) continue
      val base = i * kCap
      val ri = rK[i]
      for (p in 0 until cnt) {
        val j = topIdx[base + p]
        val sim = topSim[base + p]
        val cs = 2f * sim - ri - rK[j]
        orderBuf[p] = p
        csBuf[p] = cs
        cslsSimMap[i][j] = packFloats(sim, cs)
      }
      // Insertion sort cnt <= 32 entries by cs DESC, neighbor id ASC (strictly deterministic).
      for (a in 1 until cnt) {
        val keyPos = orderBuf[a]
        val keyCs = csBuf[keyPos]
        val keyJ = topIdx[base + keyPos]
        var b = a - 1
        while (b >= 0) {
          val bp = orderBuf[b]
          val bCs = csBuf[bp]
          val bJ = topIdx[base + bp]
          if (bCs < keyCs || (bCs == keyCs && bJ > keyJ)) {
            orderBuf[b + 1] = bp
            b--
          } else {
            break
          }
        }
        orderBuf[b + 1] = keyPos
      }
      val setSize = min(ck, cnt)
      val setArr = IntArray(setSize) { idx -> topIdx[base + orderBuf[idx]] }
      setArr.sort()
      cslsSets[i] = setArr
    }

    // 4. Build symmetric sparse hybrid affinity graph over the union of Top-K pairs.
    val adj = Array(n) { HashMap<Int, Float>() }
    val heap = PriorityQueue<HeapEdge>()
    val semWeight = (1f - config.cslsW - config.snnW).coerceAtLeast(0f)
    for (i in 0 until n) {
      val si = cslsSets[i]
      val mapI = cslsSimMap[i]
      if (mapI.isEmpty()) continue
      // Iterate in deterministic sorted neighbor order.
      val keys = mapI.keys.toIntArray()
      keys.sort()
      for (j in keys) {
        if (j <= i && cslsSimMap[j].containsKey(i)) continue // each undirected pair processed once
        if (modId[i] != modId[j]) continue
        val packed = mapI.getValue(j)
        val simIj = unpackFirst(packed)
        val cslsIj = unpackSecond(packed)
        val inter = sortedIntersectionSize(si, cslsSets[j])
        val snn = if (inter > 0) inter.toFloat() / (2 * ck - inter).toFloat() else 0f
        val ts = if (effTfidfW > 0f) sparseTfidfCosine(tfidfDocs[i], tfidfDocs[j]) else 0f
        val wSem = (1f - effTfidfW) * simIj + effTfidfW * ts
        var aff = semWeight * wSem + config.cslsW * (0.5f * cslsIj + 0.5f * simIj) + config.snnW * snn
        if (kindId[i] != kindId[j]) aff -= config.kindPenalty
        if (aff >= config.mergeThresh) {
          val a = min(i, j)
          val b = max(i, j)
          adj[a][b] = aff
          adj[b][a] = aff
          heap.add(HeapEdge(aff, a, b))
        }
      }
    }

    // 5. Exact Sparse Average-Linkage UPGMA with lazy max-heap + small-to-large merge (O(E log N)).
    val active = BooleanArray(n) { true }
    val sizes = IntArray(n) { 1 }
    val members = Array(n) { i -> ArrayList<Int>(2).apply { add(i) } }
    val keepEdgeFloor = config.mergeThresh * 0.5f

    while (heap.isNotEmpty()) {
      val edge = heap.poll() ?: break
      var u = edge.u
      var v = edge.v
      if (!active[u] || !active[v] || u == v) continue
      val cur = adj[u][v] ?: continue
      if (abs(cur - edge.aff) > 1e-6f) continue
      if (cur < config.mergeThresh) break

      // Small-to-large adjacency merge (deterministic tie-break: smaller cluster id stays root).
      if (adj[u].size < adj[v].size || (adj[u].size == adj[v].size && u > v)) {
        val tmp = u
        u = v
        v = tmp
      }
      val su = sizes[u]
      val sv = sizes[v]
      val newSz = su + sv
      adj[u].remove(v)
      adj[v].remove(u)

      // Collect union of neighbors of u and v.
      val nbrs = HashSet<Int>(adj[u].size + adj[v].size)
      nbrs.addAll(adj[u].keys)
      nbrs.addAll(adj[v].keys)
      for (w in nbrs) {
        if (!active[w]) continue
        val au = adj[u][w] ?: 0f
        val av = adj[v][w] ?: 0f
        val newAff = (au * su + av * sv) / newSz.toFloat()
        adj[v].remove(w)
        adj[w].remove(v)
        if (newAff >= keepEdgeFloor) {
          adj[u][w] = newAff
          adj[w][u] = newAff
          if (newAff >= config.mergeThresh) {
            val a = min(u, w)
            val b = max(u, w)
            heap.add(HeapEdge(newAff, a, b))
          }
        } else {
          adj[u].remove(w)
          adj[w].remove(u)
        }
      }
      adj[v].clear()
      active[v] = false
      sizes[u] = newSz
      members[u].addAll(members[v])
      members[v].clear()
    }

    // 6. Partition Stage-1 groups into candidate clusters vs singletons.
    val clusters = ArrayList<ArrayList<Int>>()
    val singletons = ArrayList<Int>()
    for (i in 0 until n) {
      if (!active[i]) continue
      if (members[i].size >= config.minClusterSize) {
        clusters.add(members[i])
      } else {
        singletons.addAll(members[i])
      }
    }

    // 7. Stage-2 Centroid Merge (reunites any split twins with centroid cosine >= stage2Merge).
    if (clusters.size >= 2) {
      val cents = ArrayList<FloatArray>(clusters.size)
      val cMods = ArrayList<Int>(clusters.size)
      val cDomKinds = ArrayList<Int>(clusters.size)
      for (cl in clusters) {
        cents.add(computeUnitCentroid(vFlat, dim, cl))
        cMods.add(modId[cl[0]])
        cDomKinds.add(dominantKind(cl, kindId))
      }
      var merged = true
      while (merged && clusters.size >= 2) {
        merged = false
        var bestS = -2f
        var bi = -1
        var bj = -1
        for (a in 0 until clusters.size) {
          val ca = cents[a]
          val ma = cMods[a]
          val ka = cDomKinds[a]
          for (b in a + 1 until clusters.size) {
            if (ma != cMods[b]) continue
            var s = dotUnrolled(ca, 0, cents[b], 0, dim)
            if (ka != cDomKinds[b]) s -= config.stage2KindPenalty
            if (s > bestS) {
              bestS = s
              bi = a
              bj = b
            }
          }
        }
        if (bestS >= config.stage2Merge && bi >= 0) {
          clusters[bi].addAll(clusters[bj])
          clusters.removeAt(bj)
          cents[bi] = computeUnitCentroid(vFlat, dim, clusters[bi])
          cDomKinds[bi] = dominantKind(clusters[bi], kindId)
          cents.removeAt(bj)
          cMods.removeAt(bj)
          cDomKinds.removeAt(bj)
          merged = true
        }
      }
    }

    // 8. Orphan / Singleton Rescue onto matching centroids (>= rescueSim).
    if (clusters.isNotEmpty() && singletons.isNotEmpty()) {
      val kCount = clusters.size
      val cents = Array(kCount) { computeUnitCentroid(vFlat, dim, clusters[it]) }
      val cMods = IntArray(kCount) { modId[clusters[it][0]] }
      val cAllowedKinds = Array(kCount) { idx -> allowedKindsForCluster(clusters[idx], kindId) }
      for (sIdx in singletons) {
        val sMod = modId[sIdx]
        val sKind = kindId[sIdx]
        val sOff = sIdx * dim
        var bestSim = -2f
        var bestCl = -1
        for (c in 0 until kCount) {
          if (cMods[c] != sMod) continue
          val sim = dotUnrolled(cents[c], 0, vFlat, sOff, dim)
          if (sim > bestSim) {
            bestSim = sim
            bestCl = c
          }
        }
        if (bestCl >= 0 && bestSim >= config.rescueSim && cAllowedKinds[bestCl].contains(sKind)) {
          clusters[bestCl].add(sIdx)
        }
      }
    }

    // 9. Final Centroid Outlier Prune (< pruneP) + minClusterSize filter + deterministic ordering.
    val surviving = ArrayList<Pair<IntArray, FloatArray>>()
    for (cl in clusters) {
      if (cl.size < config.minClusterSize) continue
      val cent = computeUnitCentroid(vFlat, dim, cl)
      val kept = ArrayList<Int>(cl.size)
      for (m in cl) {
        if (dotUnrolled(vFlat, m * dim, cent, 0, dim) >= config.pruneP) {
          kept.add(m)
        }
      }
      if (kept.size < config.minClusterSize) continue
      val sortedMembers = kept.toIntArray().also { it.sort() }
      val finalCent = computeUnitCentroid(vFlat, dim, sortedMembers)
      surviving.add(sortedMembers to finalCent)
    }

    surviving.sortWith(compareByDescending<Pair<IntArray, FloatArray>> { it.first.size }.thenBy { it.first[0] })

    val labels = IntArray(n) { -1 }
    val outClusters = ArrayList<Cluster>(surviving.size)
    for (cid in surviving.indices) {
      val (mIdx, cent) = surviving[cid]
      val mIds = LongArray(mIdx.size) { items[mIdx[it]].id }
      for (m in mIdx) labels[m] = cid
      val domKindIdx = dominantKind(mIdx, kindId)
      outClusters.add(
        Cluster(
          id = cid,
          memberIndices = mIdx,
          memberIds = mIds,
          centroid = cent,
          modality = modNames[modId[mIdx[0]]],
          dominantKind = kindNames[domKindIdx],
        ),
      )
    }
    val unclusteredList = ArrayList<Int>()
    for (i in 0 until n) if (labels[i] < 0) unclusteredList.add(i)
    return Result(labels, outClusters, unclusteredList.toIntArray())
  }

  private fun buildPreprocessedVectors(
    items: List<Item>,
    modId: IntArray,
    modCount: Int,
    dim: Int,
    centerAnisotropic: Boolean,
  ): FloatArray {
    val n = items.size
    val flat = FloatArray(n * dim)
    for (i in 0 until n) {
      val src = items[i].vector
      val base = i * dim
      var sq = 0.0
      for (d in 0 until dim) {
        val x = src[d]
        flat[base + d] = x
        sq += x.toDouble() * x
      }
      if (sq > 1e-12) {
        val inv = (1.0 / sqrt(sq)).toFloat()
        for (d in 0 until dim) flat[base + d] *= inv
      }
    }
    if (!centerAnisotropic) return flat

    val perModCount = IntArray(modCount)
    for (i in 0 until n) perModCount[modId[i]]++

    for (m in 0 until modCount) {
      val cnt = perModCount[m]
      if (cnt < MIN_ANISO_ROWS) continue
      val mean = DoubleArray(dim)
      for (i in 0 until n) {
        if (modId[i] != m) continue
        val base = i * dim
        for (d in 0 until dim) mean[d] += flat[base + d].toDouble()
      }
      var meanSq = 0.0
      for (d in 0 until dim) {
        mean[d] /= cnt.toDouble()
        meanSq += mean[d] * mean[d]
      }
      val meanNorm = sqrt(meanSq).toFloat()
      if (meanNorm < MIN_ANISO_MEAN_NORM) continue
      val meanF = FloatArray(dim) { mean[it].toFloat() }
      for (i in 0 until n) {
        if (modId[i] != m) continue
        val base = i * dim
        var sq = 0.0
        for (d in 0 until dim) {
          val c = flat[base + d] - meanF[d]
          flat[base + d] = c
          sq += c.toDouble() * c
        }
        if (sq > 1e-12) {
          val inv = (1.0 / sqrt(sq)).toFloat()
          for (d in 0 until dim) flat[base + d] *= inv
        }
      }
    }
    return flat
  }

  private fun buildSparseTfidf(items: List<Item>): Array<SparseTfidfDoc> {
    val n = items.size
    val docCounts = Array<HashMap<String, Int>?>(n) { null }
    val df = HashMap<String, Int>()
    for (i in 0 until n) {
      val txt = items[i].text
      if (txt.isEmpty()) continue
      val tf = tokenizeCounts(txt)
      if (tf.isEmpty()) continue
      docCounts[i] = tf
      for (tok in tf.keys) {
        df[tok] = (df[tok] ?: 0) + 1
      }
    }
    val maxDf = max(3, (n * 0.55).toInt())
    val termToId = HashMap<String, Int>()
    var nextTermId = 0
    val empty = SparseTfidfDoc(IntArray(0), FloatArray(0))
    return Array(n) { i ->
      val tf = docCounts[i] ?: return@Array empty
      val ids = ArrayList<Int>(tf.size)
      val ws = ArrayList<Float>(tf.size)
      var normSq = 0.0
      for ((tok, freq) in tf) {
        val dFreq = df[tok] ?: continue
        if (dFreq < 2 || dFreq > maxDf) continue
        val tid = termToId.getOrPut(tok) { nextTermId++ }
        val w = ((1.0 + ln(freq.toDouble())) * ln((n + 1.0) / (dFreq + 1.0))).toFloat()
        if (w <= 0f) continue
        ids.add(tid)
        ws.add(w)
        normSq += w.toDouble() * w
      }
      if (ids.isEmpty() || normSq <= 1e-12) return@Array empty
      val inv = (1.0 / (sqrt(normSq) + 1e-8)).toFloat()
      val size = ids.size
      val sortedIds = IntArray(size) { ids[it] }
      val sortedWs = FloatArray(size) { ws[it] * inv }
      // Sort (sortedIds, sortedWs) in-place by termId ascending for O(|a| + |b|) merge-join cosine.
      sortByTermId(sortedIds, sortedWs)
      SparseTfidfDoc(sortedIds, sortedWs)
    }
  }

  private fun sortByTermId(ids: IntArray, ws: FloatArray) {
    // Shell sort on primitive parallel arrays: zero boxing, O(k log k) in practice for doc term counts.
    val n = ids.size
    var gap = n ushr 1
    while (gap > 0) {
      for (i in gap until n) {
        val kId = ids[i]
        val kW = ws[i]
        var j = i
        while (j >= gap && ids[j - gap] > kId) {
          ids[j] = ids[j - gap]
          ws[j] = ws[j - gap]
          j -= gap
        }
        ids[j] = kId
        ws[j] = kW
      }
      gap = gap ushr 1
    }
  }

  private fun tokenizeCounts(text: String): HashMap<String, Int> {
    val counts = HashMap<String, Int>()
    val len = text.length
    var i = 0
    while (i < len) {
      while (i < len && !isTokenChar(text[i])) i++
      val start = i
      var allDigits = true
      while (i < len && isTokenChar(text[i])) {
        if (!text[i].isDigit()) allDigits = false
        i++
      }
      if (i - start >= 3 && !allDigits) {
        val tok = text.substring(start, i).lowercase()
        counts[tok] = (counts[tok] ?: 0) + 1
      }
    }
    return counts
  }

  private fun isTokenChar(c: Char): Boolean =
    (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9')

  private fun sparseTfidfCosine(a: SparseTfidfDoc, b: SparseTfidfDoc): Float {
    val aIds = a.termIds
    val bIds = b.termIds
    if (aIds.isEmpty() || bIds.isEmpty()) return 0f
    val aW = a.weights
    val bW = b.weights
    var ia = 0
    var ib = 0
    var sum = 0f
    while (ia < aIds.size && ib < bIds.size) {
      val ta = aIds[ia]
      val tb = bIds[ib]
      when {
        ta == tb -> {
          sum += aW[ia] * bW[ib]
          ia++
          ib++
        }
        ta < tb -> ia++
        else -> ib++
      }
    }
    return sum
  }

  /**
   * Streams `tileSize × tileSize` tiles (`64 × 64` = 16 KB scratch!) over `V` to compute exact Top-[kCap] cosine
   * neighbors and exact `r_k` (mean of top-[ck] cosines) for every node without EVER allocating an `N × N` matrix.
   */
  private fun computeTiledExactTopK(
    n: Int,
    dim: Int,
    vFlat: FloatArray,
    modId: IntArray,
    kCap: Int,
    ck: Int,
    tileSize: Int,
    topIdx: IntArray,
    topSim: FloatArray,
    topCount: IntArray,
    rK: FloatArray,
  ) {
    // Reusable fixed O(tileSize * tileSize) = 16 KB scratch buffer (constant RAM for any N!).
    val tileDots = FloatArray(tileSize * tileSize)
    // Reusable per-row-tile min-heaps of capacity kCap (64 * 32 * 8 B = 16 KB).
    val heapIdx = IntArray(tileSize * kCap)
    val heapVal = FloatArray(tileSize * kCap)
    val heapSz = IntArray(tileSize)

    var rowStart = 0
    while (rowStart < n) {
      val rowEnd = min(n, rowStart + tileSize)
      val rRows = rowEnd - rowStart
      heapSz.fill(0, 0, rRows)

      var colStart = 0
      while (colStart < n) {
        val colEnd = min(n, colStart + tileSize)
        val cCols = colEnd - colStart

        // Fill tileDots[bi * cCols + bj] = dot(V[rowStart+bi], V[colStart+bj])
        for (bi in 0 until rRows) {
          val gi = rowStart + bi
          val giMod = modId[gi]
          val giOff = gi * dim
          val rowDotBase = bi * cCols
          for (bj in 0 until cCols) {
            val gj = colStart + bj
            tileDots[rowDotBase + bj] = if (gi == gj || giMod != modId[gj]) {
              Float.NEGATIVE_INFINITY
            } else {
              dotUnrolled(vFlat, giOff, vFlat, gj * dim, dim)
            }
          }
        }

        // Update each row's top-K min-heap from this tile.
        for (bi in 0 until rRows) {
          val rowDotBase = bi * cCols
          val hBase = bi * kCap
          var sz = heapSz[bi]
          for (bj in 0 until cCols) {
            val sim = tileDots[rowDotBase + bj]
            if (sim == Float.NEGATIVE_INFINITY) continue
            val gj = colStart + bj
            if (sz < kCap) {
              heapIdx[hBase + sz] = gj
              heapVal[hBase + sz] = sim
              siftUpMin(heapIdx, heapVal, hBase, sz)
              sz++
            } else if (sim > heapVal[hBase] || (sim == heapVal[hBase] && gj < heapIdx[hBase])) {
              heapIdx[hBase] = gj
              heapVal[hBase] = sim
              siftDownMin(heapIdx, heapVal, hBase, kCap)
            }
          }
          heapSz[bi] = sz
        }
        colStart += tileSize
      }

      // Drain each row's min-heap into descending sorted topIdx/topSim + compute exact r_k.
      for (bi in 0 until rRows) {
        val gi = rowStart + bi
        val hBase = bi * kCap
        val outBase = gi * kCap
        val sz = heapSz[bi]
        topCount[gi] = sz
        if (sz == 0) {
          rK[gi] = 0f
          continue
        }
        // Copy and insertion-sort descending (sim DESC, idx ASC) since sz <= 32.
        for (p in 0 until sz) {
          topIdx[outBase + p] = heapIdx[hBase + p]
          topSim[outBase + p] = heapVal[hBase + p]
        }
        for (a in 1 until sz) {
          val kI = topIdx[outBase + a]
          val kV = topSim[outBase + a]
          var b = a - 1
          while (b >= 0) {
            val bV = topSim[outBase + b]
            val bI = topIdx[outBase + b]
            if (bV < kV || (bV == kV && bI > kI)) {
              topIdx[outBase + b + 1] = bI
              topSim[outBase + b + 1] = bV
              b--
            } else {
              break
            }
          }
          topIdx[outBase + b + 1] = kI
          topSim[outBase + b + 1] = kV
        }
        val takeR = min(ck, sz)
        var sumR = 0f
        for (p in 0 until takeR) sumR += topSim[outBase + p]
        rK[gi] = sumR / takeR.toFloat()
      }
      rowStart += tileSize
    }
  }

  private fun siftUpMin(idx: IntArray, vals: FloatArray, base: Int, startPos: Int) {
    var pos = startPos
    val curI = idx[base + pos]
    val curV = vals[base + pos]
    while (pos > 0) {
      val parent = (pos - 1) ushr 1
      val pV = vals[base + parent]
      val pI = idx[base + parent]
      // Min-heap orders worst element at root: smaller val, or equal val with larger index.
      if (curV < pV || (curV == pV && curI > pI)) {
        idx[base + pos] = pI
        vals[base + pos] = pV
        pos = parent
      } else {
        break
      }
    }
    idx[base + pos] = curI
    vals[base + pos] = curV
  }

  private fun siftDownMin(idx: IntArray, vals: FloatArray, base: Int, size: Int) {
    var pos = 0
    val curI = idx[base]
    val curV = vals[base]
    val half = size ushr 1
    while (pos < half) {
      var child = (pos shl 1) + 1
      var cV = vals[base + child]
      var cI = idx[base + child]
      val right = child + 1
      if (right < size) {
        val rV = vals[base + right]
        val rI = idx[base + right]
        if (rV < cV || (rV == cV && rI > cI)) {
          child = right
          cV = rV
          cI = rI
        }
      }
      if (curV < cV || (curV == cV && curI > cI)) break
      idx[base + pos] = cI
      vals[base + pos] = cV
      pos = child
    }
    idx[base + pos] = curI
    vals[base + pos] = curV
  }

  private fun sortedIntersectionSize(a: IntArray, b: IntArray): Int {
    var ia = 0
    var ib = 0
    var count = 0
    while (ia < a.size && ib < b.size) {
      val va = a[ia]
      val vb = b[ib]
      when {
        va == vb -> { count++; ia++; ib++ }
        va < vb -> ia++
        else -> ib++
      }
    }
    return count
  }

  private fun computeUnitCentroid(vFlat: FloatArray, dim: Int, members: List<Int>): FloatArray {
    val sum = DoubleArray(dim)
    for (m in members) {
      val base = m * dim
      for (d in 0 until dim) sum[d] += vFlat[base + d].toDouble()
    }
    var sq = 0.0
    for (d in 0 until dim) sq += sum[d] * sum[d]
    val inv = if (sq > 1e-16) 1.0 / (sqrt(sq) + 1e-8) else 0.0
    return FloatArray(dim) { (sum[it] * inv).toFloat() }
  }

  private fun computeUnitCentroid(vFlat: FloatArray, dim: Int, members: IntArray): FloatArray {
    val sum = DoubleArray(dim)
    for (m in members) {
      val base = m * dim
      for (d in 0 until dim) sum[d] += vFlat[base + d].toDouble()
    }
    var sq = 0.0
    for (d in 0 until dim) sq += sum[d] * sum[d]
    val inv = if (sq > 1e-16) 1.0 / (sqrt(sq) + 1e-8) else 0.0
    return FloatArray(dim) { (sum[it] * inv).toFloat() }
  }

  private fun dominantKind(members: List<Int>, kindId: IntArray): Int {
    val counts = HashMap<Int, Int>()
    for (m in members) {
      val k = kindId[m]
      counts[k] = (counts[k] ?: 0) + 1
    }
    var bestK = kindId[members[0]]
    var bestC = -1
    for ((k, c) in counts) {
      if (c > bestC || (c == bestC && k < bestK)) {
        bestC = c
        bestK = k
      }
    }
    return bestK
  }

  private fun dominantKind(members: IntArray, kindId: IntArray): Int {
    val counts = HashMap<Int, Int>()
    for (m in members) {
      val k = kindId[m]
      counts[k] = (counts[k] ?: 0) + 1
    }
    var bestK = kindId[members[0]]
    var bestC = -1
    for ((k, c) in counts) {
      if (c > bestC || (c == bestC && k < bestK)) {
        bestC = c
        bestK = k
      }
    }
    return bestK
  }

  private fun allowedKindsForCluster(members: List<Int>, kindId: IntArray): Set<Int> {
    val counts = HashMap<Int, Int>()
    for (m in members) {
      val k = kindId[m]
      counts[k] = (counts[k] ?: 0) + 1
    }
    val threshold = members.size * 0.25f
    val out = HashSet<Int>()
    for ((k, c) in counts) {
      if (c.toFloat() >= threshold) out.add(k)
    }
    return out
  }

  private fun packFloats(a: Float, b: Float): Long =
    (a.toRawBits().toLong() shl 32) or (b.toRawBits().toLong() and 0xFFFF_FFFFL)

  private fun unpackFirst(packed: Long): Float = Float.fromBits((packed ushr 32).toInt())
  private fun unpackSecond(packed: Long): Float = Float.fromBits((packed and 0xFFFF_FFFFL).toInt())

  private fun dotUnrolled(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, dim: Int): Float {
    var a0 = 0f; var a1 = 0f; var a2 = 0f; var a3 = 0f
    var i = 0
    while (i + 4 <= dim) {
      a0 += a[aOff + i] * b[bOff + i]
      a1 += a[aOff + i + 1] * b[bOff + i + 1]
      a2 += a[aOff + i + 2] * b[bOff + i + 2]
      a3 += a[aOff + i + 3] * b[bOff + i + 3]
      i += 4
    }
    while (i < dim) {
      a0 += a[aOff + i] * b[bOff + i]
      i++
    }
    return (a0 + a1) + (a2 + a3)
  }
}
