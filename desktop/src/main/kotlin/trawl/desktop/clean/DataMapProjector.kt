package trawl.desktop.clean

import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.IndexStore
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/** A single star in the 3D "Your Data Map" observatory projection. */
data class DataMapPoint(
  val file: IndexedFile,
  val x: Float,
  val y: Float,
  val z: Float,
  val topicId: String?,
  val topicName: String?,
  val colorIndex: Int,
  val folderLabel: String,
)

/** Topic pill metadata + 3D constellation centroid for smooth spotlight orbiting. */
data class DataMapTopicChip(
  val id: String,
  val name: String,
  val colorIndex: Int,
  val count: Int,
  val folderCount: Int,
  val centerX: Float,
  val centerY: Float,
  val centerZ: Float,
)

/** A subtle constellation filament connecting mutual top-3 nearest neighbors within one topic. */
data class DataMapEdge(
  val fromIndex: Int,
  val toIndex: Int,
  val colorIndex: Int,
  val topicId: String,
)

/** Complete lazy projection payload for the 7-tap "Your Data Map" overlay. Cleared immediately on dismiss. */
data class DataMapProjection(
  val points: List<DataMapPoint>,
  val topics: List<DataMapTopicChip>,
  val edges: List<DataMapEdge>,
  val tookMs: Long,
)

/**
 * Pure-Kotlin Whole-Disk Milky Way 3-Component Power-Iteration PCA (`768-D -> 3D`) + intra-topic mutual top-3
 * neighbor filament builder.
 *
 * Performance & Memory Contract:
 *  - Fits the 3 PCA basis vectors on a deterministic stratified sample (`<= 2,000` vectors: all topic stars + evenly
 *    strided ambient stars -> `<= 6 MB` temp matrix, `< 20 ms`).
 *  - Linearly projects **ALL eligible non-skipped, non-sensitive embedded files** (up to `30,000` stars) in a single
 *    on-the-fly pass using `dot(v, b) - dot(mean, b)` with **ZERO `N × 768` centered matrix allocation** (`~80–150 ms`).
 *  - Computes mutual-neighbor filaments strictly on up to `600` topic stars (`MAX_EDGES = 900`, `< 15 ms`).
 */
object DataMapProjector {
  const val DEFAULT_MAX_POINTS = 30_000
  const val PCA_FIT_SAMPLE = 2_000
  const val MAX_TOPIC_EDGE_STARS = 600
  const val AMBIENT_COLOR_INDEX = -1
  private const val POWER_ITERS = 18
  private const val MUTUAL_K = 3
  private const val MAX_EDGES = 900

  private data class PcaBasis(
    val dim: Int,
    val b0: FloatArray,
    val b1: FloatArray,
    val b2: FloatArray,
    val meanDot0: Float,
    val meanDot1: Float,
    val meanDot2: Float,
  )

  private data class TopicMeta(
    val id: String,
    val name: String,
    val colorIndex: Int,
  )

  /**
   * Projects in-memory [snapshot] + [vectorsByFileId] up to [maxPoints] (default `30,000`).
   * Fits PCA on a stratified `<= 2,000` sample and projects all `N` stars on the fly without an `N × dim` copy.
   */
  fun project(
    snapshot: TopicsSnapshot,
    vectorsByFileId: Map<Long, FloatArray>,
    maxPoints: Int = DEFAULT_MAX_POINTS,
  ): DataMapProjection {
    val t0 = System.nanoTime()
    if (maxPoints <= 0) return DataMapProjection(emptyList(), emptyList(), emptyList(), 0L)

    data class Picked(
      val file: IndexedFile,
      val vec: FloatArray,
      val topicId: String?,
      val topicName: String?,
      val colorIndex: Int,
    )

    val picked = ArrayList<Picked>(minOf(maxPoints, vectorsByFileId.size))
    val seenIds = HashSet<Long>(minOf(maxPoints * 2, 65_536))

    // 1. Stratified topic inclusion so every discovered constellation stays represented even under small caps.
    val topicEligible = snapshot.topics.map { topic ->
      topic to topic.files.mapNotNull { f -> vectorsByFileId[f.id]?.let { f to it } }
    }.filter { it.second.isNotEmpty() }

    val totalTopicVecs = topicEligible.sumOf { it.second.size }
    val topicBudget = if (snapshot.ambientFiles.isEmpty()) maxPoints else maxOf(minOf(totalTopicVecs, maxPoints), (maxPoints * 4) / 5).coerceAtMost(maxPoints)
    for ((topic, pairs) in topicEligible) {
      if (picked.size >= topicBudget) break
      val share = if (totalTopicVecs <= topicBudget) {
        pairs.size
      } else {
        ((pairs.size.toLong() * topicBudget) / totalTopicVecs).toInt().coerceIn(minOf(4, pairs.size), pairs.size)
      }
      val step = if (share >= pairs.size) 1.0 else pairs.size.toDouble() / share.toDouble()
      for (i in 0 until share) {
        if (picked.size >= topicBudget) break
        val idx = (i * step).toInt().coerceIn(0, pairs.lastIndex)
        val (f, v) = pairs[idx]
        if (seenIds.add(f.id)) {
          picked += Picked(f, v, topic.id, topic.name, topic.colorIndex)
        }
      }
    }

    // 2. Include ambient stars up to maxPoints.
    val ambientCount = snapshot.ambientFiles.size
    val remainingBudget = (maxPoints - picked.size).coerceAtLeast(0)
    if (remainingBudget > 0 && ambientCount > 0) {
      val step = if (ambientCount <= remainingBudget) 1.0 else ambientCount.toDouble() / remainingBudget.toDouble()
      var pos = 0.0
      while (picked.size < maxPoints && pos < ambientCount) {
        val f = snapshot.ambientFiles[pos.toInt().coerceIn(0, ambientCount - 1)]
        pos += step
        val v = vectorsByFileId[f.id] ?: continue
        if (seenIds.add(f.id)) {
          picked += Picked(f, v, null, null, AMBIENT_COLOR_INDEX)
        }
      }
    }

    val n = picked.size
    if (n == 0) {
      return DataMapProjection(emptyList(), emptyList(), emptyList(), (System.nanoTime() - t0) / 1_000_000L)
    }

    val dim = picked[0].vec.size
    // Fit PCA on deterministic stratified sample <= PCA_FIT_SAMPLE (all topic stars + evenly strided ambient stars).
    val fitVecs = ArrayList<FloatArray>(minOf(n, PCA_FIT_SAMPLE))
    val ambientIdxs = ArrayList<Int>()
    for (i in 0 until n) {
      val p = picked[i]
      if (p.vec.size != dim) continue
      if (p.topicId != null && fitVecs.size < PCA_FIT_SAMPLE) {
        fitVecs += p.vec
      } else {
        ambientIdxs += i
      }
    }
    val fitRoom = (PCA_FIT_SAMPLE - fitVecs.size).coerceAtLeast(0)
    if (fitRoom > 0 && ambientIdxs.isNotEmpty()) {
      val stride = maxOf(1, ambientIdxs.size / fitRoom)
      var idx = 0
      while (idx < ambientIdxs.size && fitVecs.size < PCA_FIT_SAMPLE) {
        fitVecs += picked[ambientIdxs[idx]].vec
        idx += stride
      }
    }
    val basis = fitPcaBasis(fitVecs, dim)

    // On-the-fly O(N·d) linear projection (ZERO N×dim centered matrix allocation!)
    val rawX = FloatArray(n)
    val rawY = FloatArray(n)
    val rawZ = FloatArray(n)
    val radii = FloatArray(n)
    for (i in 0 until n) {
      val v = picked[i].vec
      if (v.size == dim) {
        val x = dot(v, basis.b0) - basis.meanDot0
        val y = dot(v, basis.b1) - basis.meanDot1
        val z = dot(v, basis.b2) - basis.meanDot2
        rawX[i] = x; rawY[i] = y; rawZ[i] = z
        radii[i] = sqrt((x * x + y * y + z * z).toDouble()).toFloat()
      }
    }

    val scale = computeUniformScale(radii, n)
    val points = ArrayList<DataMapPoint>(n)
    val topicVecForPoint = HashMap<Int, FloatArray>()
    for (i in 0 until n) {
      val item = picked[i]
      points += DataMapPoint(
        file = item.file,
        x = (rawX[i] * scale).coerceIn(-1.25f, 1.25f),
        y = (rawY[i] * scale).coerceIn(-1.25f, 1.25f),
        z = (rawZ[i] * scale).coerceIn(-1.25f, 1.25f),
        topicId = item.topicId,
        topicName = item.topicName,
        colorIndex = item.colorIndex,
        folderLabel = TopicsEngine.compactFolderLabel(SmartKeepRanker.pathOf(item.file)),
      )
      if (item.topicId != null && topicVecForPoint.size < MAX_TOPIC_EDGE_STARS) {
        topicVecForPoint[i] = item.vec
      }
    }

    val (edges, topicChips) = buildEdgesAndChips(points, snapshot, topicVecForPoint)
    val tookMs = (System.nanoTime() - t0) / 1_000_000L
    return DataMapProjection(points = points, topics = topicChips, edges = edges, tookMs = tookMs)
  }

  /**
   * Whole-Disk Milky Way streaming projector (`<= 30,000` stars in `< 32 MB` peak heap):
   *  - Pass 1: Collects a deterministic `<= 2,000`-vector PCA fit sample (all topic stars + strided disk stars) and fits the 3 PCA axes.
   *  - Pass 2: Streams EVERY eligible non-skipped, non-sensitive, non-protected embedded file from [store] (up to [maxPoints]),
   *    projecting each `768-D` vector immediately into `(x, y, z)` and discarding the vector at once!
   */
  fun projectWholeDisk(
    snapshot: TopicsSnapshot,
    topicVectorsByFileId: Map<Long, FloatArray>,
    store: IndexStore,
    protectedFolders: List<String> = emptyList(),
    includeSensitive: Boolean = false,
    maxPoints: Int = DEFAULT_MAX_POINTS,
  ): DataMapProjection {
    val t0 = System.nanoTime()
    if (maxPoints <= 0) return DataMapProjection(emptyList(), emptyList(), emptyList(), 0L)

    val normProtected = SmartKeepRanker.normalizeFolders(
      protectedFolders.mapNotNull { it.takeIf(String::isNotBlank)?.let { s -> File(s).toPath() } }.toSet(),
    )
    val topicByFileId = HashMap<Long, TopicMeta>(snapshot.topics.sumOf { it.fileCount } * 2 + 16)
    for (topic in snapshot.topics) {
      val meta = TopicMeta(topic.id, topic.name, topic.colorIndex)
      for (f in topic.files) topicByFileId[f.id] = meta
    }

    fun isEligible(f: IndexedFile): Boolean {
      if (!includeSensitive && f.sensitive) return false
      if (SmartKeepRanker.isUnderAnyNormalizedFolder(f, normProtected)) return false
      return !TopicsEngine.isNoiseFileForTopics(SmartKeepRanker.pathOf(f), f.name)
    }

    // Pass 1: Fit 3-PC PCA basis on <= 2,000 stratified vectors (all topic stars + evenly strided ambient stars).
    val fitVecs = ArrayList<FloatArray>(PCA_FIT_SAMPLE)
    var dim = 0
    for ((_, v) in topicVectorsByFileId) {
      if (fitVecs.size >= PCA_FIT_SAMPLE / 2) break
      if (dim == 0) dim = v.size
      if (v.size == dim) fitVecs += v
    }
    val topicFitCount = fitVecs.size
    val fitAmbientCap = (PCA_FIT_SAMPLE - topicFitCount).coerceAtLeast(0)
    // Deterministic Reservoir Sampling across the whole-disk stream:
    //  - Small disks (< fitAmbientCap): keeps 100% of ambient stars so PCA never collapses to (0,0,0).
    //  - Medium/large disks: fills the full PCA_FIT_SAMPLE (<= 2,000) budget uniformly in 1 pass.
    var seenAmbient = 0
    if (fitAmbientCap > 0) {
      store.streamPrimaryVectorsForDataMap(
        includeSensitive = includeSensitive,
        limit = maxPoints,
        fileFilter = ::isEligible,
      ) { f, v ->
        if (f.id in topicByFileId) return@streamPrimaryVectorsForDataMap
        if (dim == 0) dim = v.size
        if (v.size != dim) return@streamPrimaryVectorsForDataMap
        if (seenAmbient < fitAmbientCap) {
          fitVecs += v
        } else {
          val h = ((seenAmbient.toLong() + 1L) * 2654435761L) ushr 1
          val slot = (h % (seenAmbient.toLong() + 1L)).toInt()
          if (slot < fitAmbientCap) {
            fitVecs[topicFitCount + slot] = v
          }
        }
        seenAmbient++
      }
    }

    if (fitVecs.isEmpty() || dim <= 0) {
      return DataMapProjection(emptyList(), emptyList(), emptyList(), (System.nanoTime() - t0) / 1_000_000L)
    }
    val basis = fitPcaBasis(fitVecs, dim)
    fitVecs.clear()

    // Pass 2: Single-pass O(N·d) streaming projection of ALL topic + whole-disk ambient stars (<= maxPoints).
    val filesOut = ArrayList<IndexedFile>(minOf(maxPoints, 4096))
    val metasOut = ArrayList<TopicMeta?>(minOf(maxPoints, 4096))
    var rawX = FloatArray(minOf(maxPoints, 4096))
    var rawY = FloatArray(minOf(maxPoints, 4096))
    var rawZ = FloatArray(minOf(maxPoints, 4096))
    var radii = FloatArray(minOf(maxPoints, 4096))
    val seenIds = HashSet<Long>(minOf(maxPoints * 2, 65_536))
    val topicVecForPoint = HashMap<Int, FloatArray>(minOf(MAX_TOPIC_EDGE_STARS * 2, 1280))
    var count = 0

    fun appendProjected(f: IndexedFile, v: FloatArray, meta: TopicMeta?) {
      if (count >= maxPoints || v.size != dim) return
      if (!seenIds.add(f.id)) return
      if (count >= rawX.size) {
        val nextCap = minOf(maxPoints, rawX.size * 2)
        rawX = rawX.copyOf(nextCap)
        rawY = rawY.copyOf(nextCap)
        rawZ = rawZ.copyOf(nextCap)
        radii = radii.copyOf(nextCap)
      }
      val x = dot(v, basis.b0) - basis.meanDot0
      val y = dot(v, basis.b1) - basis.meanDot1
      val z = dot(v, basis.b2) - basis.meanDot2
      rawX[count] = x
      rawY[count] = y
      rawZ[count] = z
      radii[count] = sqrt((x * x + y * y + z * z).toDouble()).toFloat()
      filesOut += f
      metasOut += meta
      if (meta != null && topicVecForPoint.size < MAX_TOPIC_EDGE_STARS) {
        topicVecForPoint[count] = v
      }
      count++
    }

    // Emit topic stars first so constellations are 100% present regardless of disk size.
    for (topic in snapshot.topics) {
      val meta = TopicMeta(topic.id, topic.name, topic.colorIndex)
      for (f in topic.files) {
        val v = topicVectorsByFileId[f.id] ?: continue
        appendProjected(f, v, meta)
      }
    }

    // Stream remaining whole-disk Milky Way stars directly from SQLite / FP16 sidecar!
    if (count < maxPoints) {
      store.streamPrimaryVectorsForDataMap(
        includeSensitive = includeSensitive,
        limit = maxPoints,
        fileFilter = ::isEligible,
      ) { f, v ->
        if (count >= maxPoints) return@streamPrimaryVectorsForDataMap
        appendProjected(f, v, topicByFileId[f.id])
      }
    }

    if (count == 0) {
      return DataMapProjection(emptyList(), emptyList(), emptyList(), (System.nanoTime() - t0) / 1_000_000L)
    }

    val scale = computeUniformScale(radii, count)
    val points = ArrayList<DataMapPoint>(count)
    for (i in 0 until count) {
      val f = filesOut[i]
      val meta = metasOut[i]
      points += DataMapPoint(
        file = f,
        x = (rawX[i] * scale).coerceIn(-1.25f, 1.25f),
        y = (rawY[i] * scale).coerceIn(-1.25f, 1.25f),
        z = (rawZ[i] * scale).coerceIn(-1.25f, 1.25f),
        topicId = meta?.id,
        topicName = meta?.name,
        colorIndex = meta?.colorIndex ?: AMBIENT_COLOR_INDEX,
        folderLabel = TopicsEngine.compactFolderLabel(SmartKeepRanker.pathOf(f)),
      )
    }

    val (edges, topicChips) = buildEdgesAndChips(points, snapshot, topicVecForPoint)
    val tookMs = (System.nanoTime() - t0) / 1_000_000L
    return DataMapProjection(points = points, topics = topicChips, edges = edges, tookMs = tookMs)
  }

  private fun fitPcaBasis(fitVecs: List<FloatArray>, dim: Int): PcaBasis {
    val m = fitVecs.size
    val mean = DoubleArray(dim)
    for (i in 0 until m) {
      val v = fitVecs[i]
      for (d in 0 until dim) mean[d] += v[d].toDouble()
    }
    val invM = 1.0 / m.toDouble()
    for (d in 0 until dim) mean[d] *= invM

    val centered = Array(m) { i ->
      val v = fitVecs[i]
      FloatArray(dim) { d -> (v[d] - mean[d]).toFloat() }
    }

    val basis = Array(3) { FloatArray(dim) }
    val projTmp = DoubleArray(m)
    val nextW = DoubleArray(dim)

    for (comp in 0 until 3) {
      val w = DoubleArray(dim) { d ->
        val phase = ((d + 1) * (comp + 2) * 37) % 97
        (phase - 48) / 48.0
      }
      normalizeInPlace(w)

      repeat(POWER_ITERS) {
        for (i in 0 until m) {
          val row = centered[i]
          var s = 0.0
          for (d in 0 until dim) s += row[d] * w[d]
          projTmp[i] = s
        }
        nextW.fill(0.0)
        for (i in 0 until m) {
          val row = centered[i]
          val p = projTmp[i]
          for (d in 0 until dim) nextW[d] += row[d] * p
        }
        for (prev in 0 until comp) {
          val pb = basis[prev]
          var dotPrev = 0.0
          for (d in 0 until dim) dotPrev += nextW[d] * pb[d]
          for (d in 0 until dim) nextW[d] -= dotPrev * pb[d]
        }
        val norm = normalizeInPlace(nextW)
        if (norm > 1e-10) {
          System.arraycopy(nextW, 0, w, 0, dim)
        }
      }

      val dst = basis[comp]
      for (d in 0 until dim) dst[d] = w[d].toFloat()
    }

    val meanFloat = FloatArray(dim) { d -> mean[d].toFloat() }
    return PcaBasis(
      dim = dim,
      b0 = basis[0],
      b1 = basis[1],
      b2 = basis[2],
      meanDot0 = dot(meanFloat, basis[0]),
      meanDot1 = dot(meanFloat, basis[1]),
      meanDot2 = dot(meanFloat, basis[2]),
    )
  }

  private fun computeUniformScale(radii: FloatArray, count: Int): Float {
    val sorted = radii.copyOf(count).also { it.sort() }
    val p95 = sorted[((count - 1) * 95) / 100].coerceAtLeast(1e-4f)
    return 0.92f / p95
  }

  private fun buildEdgesAndChips(
    points: List<DataMapPoint>,
    snapshot: TopicsSnapshot,
    topicVecForPoint: Map<Int, FloatArray>,
  ): Pair<List<DataMapEdge>, List<DataMapTopicChip>> {
    val indicesByTopic = LinkedHashMap<String, MutableList<Int>>()
    for (i in points.indices) {
      val tid = points[i].topicId ?: continue
      indicesByTopic.getOrPut(tid) { ArrayList() }.add(i)
    }

    // Mutual top-3 neighbor filaments strictly on topic stars with retained vectors (<= MAX_TOPIC_EDGE_STARS, <= MAX_EDGES).
    val edges = ArrayList<DataMapEdge>()
    for ((tid, allIdxs) in indicesByTopic) {
      if (edges.size >= MAX_EDGES) break
      val idxs = allIdxs.filter { it in topicVecForPoint }
      val m = idxs.size
      if (m < 2) continue
      val color = points[idxs[0]].colorIndex
      val k = minOf(MUTUAL_K, m - 1)
      val topNeighbors = Array(m) { HashSet<Int>(k * 2) }
      for (a in 0 until m) {
        val va = topicVecForPoint[idxs[a]] ?: continue
        val bestIdx = IntArray(k) { -1 }
        val bestSim = FloatArray(k) { Float.NEGATIVE_INFINITY }
        for (b in 0 until m) {
          if (a == b) continue
          val vb = topicVecForPoint[idxs[b]] ?: continue
          val sim = if (va.size == vb.size) dot(va, vb) else -1f
          if (sim > bestSim[k - 1]) {
            var pos = k - 1
            while (pos > 0 && sim > bestSim[pos - 1]) {
              bestSim[pos] = bestSim[pos - 1]
              bestIdx[pos] = bestIdx[pos - 1]
              pos--
            }
            bestSim[pos] = sim
            bestIdx[pos] = b
          }
        }
        for (nb in bestIdx) if (nb >= 0) topNeighbors[a] += nb
      }
      for (a in 0 until m) {
        for (b in topNeighbors[a]) {
          if (b > a && a in topNeighbors[b]) {
            edges += DataMapEdge(idxs[a], idxs[b], color, tid)
            if (edges.size >= MAX_EDGES) break
          }
        }
        if (edges.size >= MAX_EDGES) break
      }
    }

    val topicById = snapshot.topics.associateBy { it.id }
    val topicChips = indicesByTopic.entries.mapNotNull { (tid, idxs) ->
      val topic = topicById[tid] ?: return@mapNotNull null
      var cx = 0f; var cy = 0f; var cz = 0f
      for (i in idxs) {
        cx += points[i].x; cy += points[i].y; cz += points[i].z
      }
      val inv = 1f / idxs.size.toFloat()
      DataMapTopicChip(
        id = topic.id,
        name = topic.name,
        colorIndex = topic.colorIndex,
        count = topic.fileCount,
        folderCount = topic.folderCount,
        centerX = cx * inv,
        centerY = cy * inv,
        centerZ = cz * inv,
      )
    }

    return edges to topicChips
  }

  private fun dot(a: FloatArray, b: FloatArray): Float {
    var s = 0f
    for (i in a.indices) s += a[i] * b[i]
    return s
  }

  private fun normalizeInPlace(v: DoubleArray): Double {
    var sumSq = 0.0
    for (x in v) sumSq += x * x
    val norm = sqrt(sumSq)
    if (norm > 1e-12 && abs(norm - 1.0) > 1e-12) {
      val inv = 1.0 / norm
      for (i in v.indices) v[i] *= inv
    }
    return norm
  }
}
