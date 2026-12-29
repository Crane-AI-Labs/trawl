package trawl.desktop.clean

import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.IndexStore
import java.util.PriorityQueue
import kotlin.math.roundToInt

/**
 * Zero-LLM visual near-duplicate photo/screenshot grouper and `Select Similar` threshold scanner
 * powered directly by Trawl's already-indexed vectors in [IndexStore] (no re-embedding, zero network).
 */
class SimilarPhotoScanner(
  private val store: IndexStore,
) {
  /**
   * Groups `IMAGE`/`SCREENSHOT` files whose normalized visual vectors have cosine similarity `>= threshold`
   * (default `0.965f`), excluding file IDs already marked as non-keeper exact duplicates so exact duplicates
   * and visual near-duplicates are never double-counted.
   */
  fun findSimilarPhotoGroups(
    threshold: Float = DEFAULT_THRESHOLD,
    includeSensitive: Boolean = false,
    limit: Int = DEFAULT_VECTOR_LIMIT,
    excludeFileIds: Set<Long> = emptySet(),
    protectedFolders: Set<java.nio.file.Path> = emptySet(),
    safetyGuard: DuplicateSafetyGuard? = DuplicateSafetyGuard(),
  ): List<DuplicateGroup> {
    val minCos = threshold.coerceIn(0.70f, 0.9999f)
    val normProtected = SmartKeepRanker.normalizeFolders(protectedFolders)
    val all = store.imageVectorsForClean(includeSensitive = includeSensitive, limit = limit)
      .filter { it.modality == "image" }
      .map { it.file to it.vector }
      .filterNot { (file, _) ->
        file.id in excludeFileIds ||
          SmartKeepRanker.isUnderAnyNormalizedFolder(file, normProtected) ||
          safetyGuard?.classify(file) == DuplicateSafetyClass.APP_EXPORT_NOISE
      }
    if (all.size < 2) return emptyList()

    val n = all.size
    val parent = IntArray(n) { it }
    fun find(x: Int): Int {
      var r = x
      while (parent[r] != r) {
        parent[r] = parent[parent[r]]
        r = parent[r]
      }
      return r
    }
    fun union(a: Int, b: Int) {
      val ra = find(a)
      val rb = find(b)
      if (ra != rb) parent[rb] = ra
    }

    for (i in 0 until n) {
      val vi = all[i].second
      for (j in i + 1 until n) {
        val vj = all[j].second
        if (vi.size != vj.size) continue
        if (dot(vi, vj) >= minCos) {
          union(i, j)
        }
      }
    }

    val clusters = LinkedHashMap<Int, MutableList<Int>>()
    for (i in 0 until n) {
      clusters.getOrPut(find(i)) { ArrayList() }.add(i)
    }

    val groups = ArrayList<DuplicateGroup>()
    for ((_, indices) in clusters) {
      if (indices.size < 2) continue
      val files = indices.map { all[it].first }
      val vecById = indices.associate { all[it].first.id to all[it].second }
      val protectedBySafety = if (safetyGuard == null) {
        emptyList()
      } else {
        files.filter {
          val c = safetyGuard.classify(it)
          c == DuplicateSafetyClass.ML_MODEL_DEPENDENCY ||
            c == DuplicateSafetyClass.CODE_PROJECT_ASSET ||
            c == DuplicateSafetyClass.CREATIVE_PROJECT_ASSET
        }
      }

      val orderedFiles: List<IndexedFile>
      val items: List<CleanGroupItem>
      val reclaimable: Long
      var minSim = 1.0f
      if (protectedBySafety.isNotEmpty()) {
        val protectedIds = protectedBySafety.mapTo(HashSet()) { it.id }
        val unprotected = files.filterNot { it.id in protectedIds }
        // All photos in this similar cluster belong to code/DAW/ML projects -> omit completely.
        if (unprotected.isEmpty()) continue
        val (rankedProtected, _) = SmartKeepRanker.rank(protectedBySafety)
        val (rankedLoose, _) = SmartKeepRanker.rank(unprotected)
        orderedFiles = rankedProtected + rankedLoose
        val keeperVec = vecById[orderedFiles[0].id]
        items = orderedFiles.mapIndexed { idx, file ->
          val isProj = file.id in protectedIds
          val sim = if (idx == 0) {
            1.0f
          } else {
            val v = vecById[file.id]
            val c = if (keeperVec != null && v != null && keeperVec.size == v.size) {
              dot(keeperVec, v).coerceIn(0f, 1f)
            } else {
              minCos
            }
            if (c < minSim) minSim = c
            c
          }
          CleanGroupItem(
            file = file,
            keepRecommended = isProj,
            keepReason = if (isProj) KeepReason.PROJECT_ASSET else null,
            similarity = sim,
          )
        }
        reclaimable = rankedLoose.sumOf { it.sizeBytes }
      } else {
        val (ranked, reason) = SmartKeepRanker.rank(files)
        orderedFiles = ranked
        val keeperVec = vecById[ranked[0].id]
        items = ranked.mapIndexed { idx, file ->
          val sim = if (idx == 0) {
            1.0f
          } else {
            val v = vecById[file.id]
            val c = if (keeperVec != null && v != null && keeperVec.size == v.size) {
              dot(keeperVec, v).coerceIn(0f, 1f)
            } else {
              minCos
            }
            if (c < minSim) minSim = c
            c
          }
          CleanGroupItem(
            file = file,
            keepRecommended = idx == 0,
            keepReason = if (idx == 0) reason else null,
            similarity = sim,
          )
        }
        reclaimable = items.drop(1).sumOf { it.file.sizeBytes }
      }
      val pct = (minSim * 100f).roundToInt().coerceIn(1, 99)
      groups += DuplicateGroup(
        id = "similar:${orderedFiles[0].id}",
        kind = CleanBucket.SIMILAR_PHOTOS,
        items = items,
        reclaimableBytes = reclaimable,
        matchLabel = "$pct% similar",
      )
    }

    groups.sortWith(compareByDescending<DuplicateGroup> { it.reclaimableBytes }.thenBy { it.id })
    return groups
  }

  /**
   * Powers the `Select similar…` slider (`0.78f..0.98f`): returns indexed files whose existing embedding cosine
   * similarity to [seed] is `>= minSimilarity`, ordered highest similarity first.
   *
   * @param sameKindOnly when true (default), matches only files with the same [com.craneai.findr.core.FileKind] as [seed];
   *                     when false, searches cross-modally across all EmbeddingGemma modalities.
   */
  fun selectSimilar(
    seed: IndexedFile,
    minSimilarity: Float = DEFAULT_SELECT_SIMILAR_THRESHOLD,
    sameKindOnly: Boolean = true,
    limit: Int = 100,
    includeSensitive: Boolean = false,
    corpusLimit: Int = DEFAULT_CORPUS_LIMIT,
  ): List<SimilarMatch> {
    if (limit <= 0) return emptyList()
    val threshold = minSimilarity.coerceIn(MIN_SELECT_THRESHOLD, MAX_SELECT_THRESHOLD)
    val seedVectors = store.embeddingVectorsOfFile(seed.id, maxSegments = DEFAULT_SEED_MAX_SEGMENTS)
    if (seedVectors.isEmpty()) return emptyList()
    val kinds = if (sameKindOnly) setOf(seed.kind) else null

    // Min-heap bounded to `limit` so peak heap stays strictly O(limit) even across 30k+ multi-segment files.
    val top = PriorityQueue<SimilarMatch>(
      limit + 1,
      compareBy<SimilarMatch> { it.similarity }.thenByDescending { it.file.id },
    )
    store.streamFileEmbeddings(
      kinds = kinds,
      includeSensitive = includeSensitive,
      maxFiles = corpusLimit,
      maxSegmentsPerFile = DEFAULT_CANDIDATE_MAX_SEGMENTS,
      excludeFileId = seed.id,
    ) { file, vecs ->
      var best = -1f
      for (sv in seedVectors) {
        for (cv in vecs) {
          if (sv.size != cv.size) continue
          val c = dot(sv, cv)
          if (c > best) best = c
        }
      }
      if (best >= threshold) {
        val candidate = SimilarMatch(file = file, similarity = best.coerceIn(0f, 1f))
        if (top.size < limit) {
          top.offer(candidate)
        } else {
          val worst = top.peek()
          if (worst != null && (candidate.similarity > worst.similarity ||
              (candidate.similarity == worst.similarity && candidate.file.id < worst.file.id))
          ) {
            top.poll()
            top.offer(candidate)
          }
        }
      }
    }
    return top.sortedWith(compareByDescending<SimilarMatch> { it.similarity }.thenBy { it.file.id })
  }

  companion object {
    const val DEFAULT_THRESHOLD = 0.965f
    const val DEFAULT_SELECT_SIMILAR_THRESHOLD = 0.88f
    const val MIN_SELECT_THRESHOLD = 0.50f
    const val MAX_SELECT_THRESHOLD = 0.999f
    const val DEFAULT_VECTOR_LIMIT = 8000
    const val DEFAULT_CORPUS_LIMIT = 16_000
    const val DEFAULT_SEED_MAX_SEGMENTS = 24
    const val DEFAULT_CANDIDATE_MAX_SEGMENTS = 4

    internal fun dot(a: FloatArray, b: FloatArray): Float {
      if (a.size != b.size) return 0f
      var sum = 0f
      for (i in a.indices) sum += a[i] * b[i]
      return sum
    }
  }
}
