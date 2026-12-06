package com.craneai.findr.apps

import com.craneai.findr.core.FileKindFilter
import com.craneai.findr.core.rethrowIfCancellationOrFatal
import com.craneai.findr.index.Fp16
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Arrays
import java.util.Locale
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One semantically matched installed Android application with calibrated similarity diagnostics. */
data class SemanticAppHit(
  val app: AppSearchEntry,
  /** Raw L2-normalized cosine similarity `dot(queryVec, appVec)`. */
  val rawCosine: Float,
  /** Hubness-adjusted CSLS score (`rawCosine - alpha * (r_k(app) - baselineHubness)` when active). */
  val cslsScore: Float,
)

/**
 * Persistent, on-device, zero-dictionary semantic index over launchable Android applications.
 *
 * - Embeds each app's OS-native [AppSearchEntry.semanticProfile] using Trawl's already-loaded on-device
 *   EmbeddingGemma text model (zero extra model download, zero extra RAM, gracefully no-ops on Android Go!).
 * - Caches `(packageName, lastUpdateTimeMs, profileHash, fp16Vec)` atomically in `<indexDir>/app-vectors.bin`
 *   so subsequent launches load in `< 5 ms` and incrementally embed ONLY newly installed or updated apps.
 * - Applies exact Desktop **CSLS Hubness Suppression** (`alpha = 0.35f`, `HUBNESS_MIN_APPS = 24`) plus
 *   query-relative z-score spire gating and pure-numeric/file-kind suppression so file queries (`"invoice"`,
 *   `"passport"`, `"2026"`, `"photo"`) suffer zero false positives.
 */
class SemanticAppIndex(
  private val cacheFile: File,
  private val catalog: AndroidAppCatalog,
  private val log: (String) -> Unit = {},
) {
  private val syncLock = Any()
  @Volatile private var snapshot: Snapshot? = null
  private val _readyGeneration = MutableStateFlow(0)
  /** Monotonically incremented whenever cached or newly embedded app vectors become ready (or cleared). */
  val readyGeneration: StateFlow<Int> = _readyGeneration.asStateFlow()

  private data class CachedEntry(
    val packageName: String,
    val lastUpdateTimeMs: Long,
    val profileHash: Long,
    val fp16Bytes: ByteArray,
  )

  private class Snapshot(
    val modelFingerprint: String,
    val dim: Int,
    val apps: Array<AppSearchEntry>,
    val vectors: Array<FloatArray>,
    /** Exact local hubness `r_K(i)` (mean cosine to each app's top-K app neighbors). */
    val rK: FloatArray,
    /** Median of [rK] across installed apps (zero-mean excess baseline so calibrated floors stay stable). */
    val baselineHubness: Float,
    /** True when `apps.size >= HUBNESS_MIN_APPS` and embeddings form an anisotropic cone. */
    val hubnessActive: Boolean,
  )

  /** Number of currently embedded apps ready for instant semantic matching. */
  val embeddedCount: Int get() = snapshot?.apps?.size ?: 0

  /** True when at least one app embedding is loaded in memory. */
  val ready: Boolean get() = embeddedCount > 0

  /** True when the CSLS hubness suppression guard is active on the current snapshot. */
  val hubnessActive: Boolean get() = snapshot?.hubnessActive == true

  /**
   * Loads cached app vectors from [cacheFile] if present and matching [expectedFingerprint] (if non-null).
   * Fast `< 5 ms` warm-up on launch before the background incremental [sync] runs.
   */
  fun loadCached(expectedFingerprint: String? = null): Int {
    val apps = catalog.apps()
    if (apps.isEmpty()) return 0
    val disk = readCacheFile() ?: return 0
    if (expectedFingerprint != null && disk.modelFingerprint != expectedFingerprint) return 0
    val byPkg = HashMap<String, CachedEntry>(disk.entries.size * 2)
    for (e in disk.entries) byPkg[e.packageName] = e

    val matchedApps = ArrayList<AppSearchEntry>(apps.size)
    val matchedVecs = ArrayList<FloatArray>(apps.size)
    for (app in apps) {
      val cached = byPkg[app.packageName] ?: continue
      if (cached.lastUpdateTimeMs == app.lastUpdateTimeMs && cached.profileHash == profileHashOf(app)) {
        val vec = normalizeUnitInPlace(Fp16.blobToFloats(cached.fp16Bytes)) ?: continue
        if (vec.size == disk.dim) {
          matchedApps += app
          matchedVecs += vec
        }
      }
    }
    if (matchedApps.isEmpty()) return 0
    val built = buildSnapshot(disk.modelFingerprint, disk.dim, matchedApps, matchedVecs)
    val installed = synchronized(syncLock) {
      if (snapshot != null) {
        false
      } else {
        snapshot = built
        true
      }
    }
    if (!installed) return embeddedCount
    _readyGeneration.update { it + 1 }
    return matchedApps.size
  }

  /**
   * Incrementally synchronizes [catalog] apps against [cacheFile], embedding ONLY newly installed or changed apps
   * via [embedDoc] (Trawl's already-loaded on-device EmbeddingGemma). Safe to call from a low-priority background
   * coroutine; checks cancellation cleanly and optionally pauses via [beforeEmbed] while the user is typing/scrolling.
   */
  suspend fun sync(
    modelFingerprint: String?,
    embedDoc: suspend (title: String, text: String) -> FloatArray?,
    beforeEmbed: suspend () -> Unit = {},
  ): Int {
    if (modelFingerprint.isNullOrBlank()) return 0
    val apps = catalog.apps()
    if (apps.isEmpty()) {
      snapshot = null
      _readyGeneration.update { it + 1 }
      return 0
    }

    val existing = readCacheFile()?.takeIf { it.modelFingerprint == modelFingerprint }
    val cachedByPkg = HashMap<String, CachedEntry>((existing?.entries?.size ?: 0) * 2 + 16)
    if (existing != null) {
      for (e in existing.entries) cachedByPkg[e.packageName] = e
    }

    val outApps = ArrayList<AppSearchEntry>(apps.size)
    val outVecs = ArrayList<FloatArray>(apps.size)
    val nextCache = ArrayList<CachedEntry>(apps.size)
    var dim = existing?.dim ?: 0
    var newlyEmbedded = 0
    var dirty = existing == null || existing.entries.size != apps.size

    for (app in apps) {
      currentCoroutineContext().ensureActive()
      val hash = profileHashOf(app)
      val hit = cachedByPkg[app.packageName]
      if (hit != null && hit.lastUpdateTimeMs == app.lastUpdateTimeMs && hit.profileHash == hash) {
        val vec = normalizeUnitInPlace(Fp16.blobToFloats(hit.fp16Bytes))
        if (vec != null && (dim == 0 || vec.size == dim)) {
          if (dim == 0) dim = vec.size
          outApps += app
          outVecs += vec
          nextCache += hit
          continue
        }
      }

      beforeEmbed()
      currentCoroutineContext().ensureActive()
      val body = app.semanticProfile.ifBlank { "${app.name}." }
      val rawVec = try {
        embedDoc(app.name, body)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        log("app embed failed (${t.javaClass.simpleName})")
        continue
      } ?: continue

      val unit = normalizeUnitInPlace(rawVec.copyOf()) ?: continue
      if (dim == 0) dim = unit.size
      if (unit.size != dim) continue

      val fp16 = Fp16.toBlob(unit)
      // Decode back through FP16 so live RAM vectors match reloaded cache vectors bit-for-bit.
      val quantizedUnit = normalizeUnitInPlace(Fp16.blobToFloats(fp16)) ?: unit
      outApps += app
      outVecs += quantizedUnit
      nextCache += CachedEntry(app.packageName, app.lastUpdateTimeMs, hash, fp16)
      newlyEmbedded++
      dirty = true
    }

    if (outApps.isEmpty() || dim <= 0) return 0
    val built = buildSnapshot(modelFingerprint, dim, outApps, outVecs)
    synchronized(syncLock) {
      snapshot = built
      if (dirty) {
        writeCacheFile(modelFingerprint, dim, nextCache)
      }
    }
    _readyGeneration.update { it + 1 }
    if (newlyEmbedded > 0) {
      log("semantic apps ready: ${outApps.size} total ($newlyEmbedded embedded, hubness=${built.hubnessActive})")
    }
    return outApps.size
  }

  /**
   * Ranks installed apps semantically against an already-computed [queryVec] (`< 0.2 ms` pure dot product + CSLS).
   *
   * - When [mixedMode] is `true` (unfiltered search alongside user's files), enforces stricter calibrated CSLS + z-score
   *   floors and rejects bare file-kind / pure numeric / date-only queries so files are never crowded out.
   * - When [mixedMode] is `false`, uses a slightly friendlier recall floor while still filtering unrelated noise.
   */
  fun searchSemantic(
    queryVec: FloatArray?,
    queryText: String,
    limit: Int = 3,
    mixedMode: Boolean = true,
    excludePackageNames: Set<String> = emptySet(),
  ): List<SemanticAppHit> {
    if (queryVec == null || limit <= 0) return emptyList()
    val snap = snapshot ?: return emptyList()
    if (snap.apps.isEmpty() || queryVec.size != snap.dim) return emptyList()
    val q = queryText.trim()
    if (q.length < MIN_QUERY_CHARS) return emptyList()
    if (isPureNumericOrDateToken(q)) return emptyList()
    if (mixedMode) {
      val kindWord = FileKindFilter.parse(q)
      if (kindWord != null && !kindWord.isApps) return emptyList()
    }

    val unitQ = normalizeUnitInPlace(queryVec.copyOf()) ?: return emptyList()
    val n = snap.apps.size
    val alpha = if (snap.hubnessActive) HUBNESS_ALPHA else 0f

    val rawScores = FloatArray(n)
    val cslsScores = FloatArray(n)
    var sum = 0.0
    for (i in 0 until n) {
      val raw = dotUnrolled(unitQ, snap.vectors[i])
      val csls = if (alpha > 0f) raw - alpha * (snap.rK[i] - snap.baselineHubness) else raw
      rawScores[i] = raw
      cslsScores[i] = csls
      sum += csls.toDouble()
    }

    val useZScore = snap.hubnessActive && n >= HUBNESS_MIN_APPS
    val mean = (sum / n.toDouble()).toFloat()
    var variance = 0.0
    if (useZScore) {
      for (i in 0 until n) {
        val d = (cslsScores[i] - mean).toDouble()
        variance += d * d
      }
    }
    val std = if (useZScore) sqrt(variance / n.toDouble()).toFloat().coerceAtLeast(1e-4f) else 1f

    var bestIdx = -1
    var bestCsls = Float.NEGATIVE_INFINITY
    for (i in 0 until n) {
      if (snap.apps[i].packageName in excludePackageNames) continue
      val c = cslsScores[i]
      if (c > bestCsls) {
        bestCsls = c
        bestIdx = i
      }
    }
    if (bestIdx < 0) return emptyList()

    val bestRaw = rawScores[bestIdx]
    val bestZ = if (useZScore) (bestCsls - mean) / std else Float.POSITIVE_INFINITY
    val topPasses = if (mixedMode) {
      if (useZScore) {
        (bestCsls >= MIXED_MIN_CSLS && bestRaw >= MIXED_MIN_RAW_COS && bestZ >= MIXED_MIN_Z) ||
          (bestCsls >= MIXED_SPIRE_CSLS && bestRaw >= MIXED_SPIRE_RAW_COS && bestZ >= MIXED_SPIRE_Z)
      } else {
        bestCsls >= MIXED_MIN_CSLS && bestRaw >= MIXED_MIN_RAW_COS
      }
    } else {
      bestCsls >= APPS_ONLY_MIN_CSLS && bestRaw >= APPS_ONLY_MIN_RAW_COS && (!useZScore || bestZ >= APPS_ONLY_MIN_Z)
    }
    if (!topPasses) return emptyList()

    val followMinCsls = if (mixedMode) {
      if (useZScore) MIXED_FOLLOW_CSLS else MIXED_MIN_CSLS
    } else {
      APPS_ONLY_MIN_CSLS
    }
    val followMinRaw = if (mixedMode) MIXED_SPIRE_RAW_COS else APPS_ONLY_MIN_RAW_COS
    val followMinZ = if (mixedMode) MIXED_FOLLOW_Z else APPS_ONLY_MIN_Z
    val dropFloor = bestCsls - if (mixedMode) MIXED_DROP_MARGIN else APPS_ONLY_DROP_MARGIN

    val candidates = ArrayList<SemanticAppHit>(16)
    for (i in 0 until n) {
      val app = snap.apps[i]
      if (app.packageName in excludePackageNames) continue
      val raw = rawScores[i]
      val csls = cslsScores[i]
      if (raw < followMinRaw || csls < followMinCsls || csls < dropFloor) continue
      if (useZScore && (csls - mean) / std < followMinZ) continue
      candidates += SemanticAppHit(app = app, rawCosine = raw, cslsScore = csls)
    }
    if (candidates.isEmpty()) return emptyList()
    candidates.sortWith(
      compareByDescending<SemanticAppHit> { it.cslsScore }
        .thenByDescending { it.rawCosine }
        .thenBy { it.app.name.lowercase(Locale.ROOT) },
    )
    return if (candidates.size <= limit) candidates else candidates.subList(0, limit)
  }

  /** Removes the persisted cache file and clears in-memory vectors. */
  fun clear() {
    synchronized(syncLock) {
      snapshot = null
      runCatching { cacheFile.delete() }
    }
    _readyGeneration.update { it + 1 }
  }

  // ---- Snapshot + exact CSLS hubness bank ---------------------------------------------------------------------

  private fun buildSnapshot(
    modelFingerprint: String,
    dim: Int,
    apps: List<AppSearchEntry>,
    vecs: List<FloatArray>,
  ): Snapshot {
    val n = apps.size
    val appArr = apps.toTypedArray()
    val vecArr = vecs.toTypedArray()

    // Check cone anisotropy (same principled guard as core VectorIndex.kt & Desktop SemanticAppIndex.kt)
    val mean = FloatArray(dim)
    for (i in 0 until n) {
      val v = vecArr[i]
      for (d in 0 until dim) mean[d] += v[d]
    }
    var meanSq = 0.0
    val invN = 1f / n.toFloat()
    for (d in 0 until dim) {
      mean[d] *= invN
      meanSq += mean[d].toDouble() * mean[d].toDouble()
    }
    val meanNorm = sqrt(meanSq).toFloat()
    val hubnessActive = n >= HUBNESS_MIN_APPS && meanNorm in HUBNESS_MIN_MEAN_NORM..HUBNESS_MAX_MEAN_NORM

    val rK = FloatArray(n)
    var baseline = 0f
    if (hubnessActive) {
      val k = minOf(HUBNESS_TOP_K, maxOf(4, n / 4))
      val topSims = FloatArray(k)
      for (i in 0 until n) {
        Arrays.fill(topSims, Float.NEGATIVE_INFINITY)
        var filled = 0
        val vi = vecArr[i]
        for (j in 0 until n) {
          if (i == j) continue
          val s = dotUnrolled(vi, vecArr[j])
          if (filled < k) {
            var pos = filled
            while (pos > 0 && s > topSims[pos - 1]) {
              topSims[pos] = topSims[pos - 1]
              pos--
            }
            topSims[pos] = s
            filled++
          } else if (s > topSims[k - 1]) {
            var pos = k - 1
            while (pos > 0 && s > topSims[pos - 1]) {
              topSims[pos] = topSims[pos - 1]
              pos--
            }
            topSims[pos] = s
          }
        }
        var sum = 0f
        for (m in 0 until filled) sum += topSims[m]
        rK[i] = if (filled > 0) sum / filled.toFloat() else 0f
      }
      val sorted = rK.copyOf().also { it.sort() }
      baseline = sorted[n / 2]
    }

    return Snapshot(
      modelFingerprint = modelFingerprint,
      dim = dim,
      apps = appArr,
      vectors = vecArr,
      rK = rK,
      baselineHubness = baseline,
      hubnessActive = hubnessActive,
    )
  }

  // ---- Binary persistence (atomic, inside app-private noBackupFilesDir) ---------------------------------------

  private data class DiskCache(
    val modelFingerprint: String,
    val dim: Int,
    val entries: List<CachedEntry>,
  )

  private fun readCacheFile(): DiskCache? {
    if (!cacheFile.isFile || cacheFile.length() < 16L) return null
    return try {
      DataInputStream(BufferedInputStream(FileInputStream(cacheFile), 16_384)).use { inp ->
        val m0 = inp.readByte().toInt()
        val m1 = inp.readByte().toInt()
        val m2 = inp.readByte().toInt()
        val m3 = inp.readByte().toInt()
        if (m0 != 'T'.code || m1 != 'A'.code || m2 != 'V'.code || m3 != '1'.code) return null
        val version = inp.readInt()
        if (version != CACHE_VERSION) return null
        val fp = inp.readUTF()
        val dim = inp.readInt()
        val count = inp.readInt()
        if (dim !in 32..4096 || count !in 0..20_000) return null
        val byteLen = dim * 2
        val entries = ArrayList<CachedEntry>(count)
        for (i in 0 until count) {
          val packageName = inp.readUTF()
          val lastUpdateTimeMs = inp.readLong()
          val profileHash = inp.readLong()
          val buf = ByteArray(byteLen)
          inp.readFully(buf)
          entries += CachedEntry(packageName, lastUpdateTimeMs, profileHash, buf)
        }
        DiskCache(fp, dim, entries)
      }
    } catch (_: IOException) {
      null
    }
  }

  private fun writeCacheFile(modelFingerprint: String, dim: Int, entries: List<CachedEntry>) {
    cacheFile.parentFile?.mkdirs()
    val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
    try {
      DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 16_384)).use { out ->
        out.writeByte('T'.code)
        out.writeByte('A'.code)
        out.writeByte('V'.code)
        out.writeByte('1'.code)
        out.writeInt(CACHE_VERSION)
        out.writeUTF(modelFingerprint)
        out.writeInt(dim)
        out.writeInt(entries.size)
        for (e in entries) {
          out.writeUTF(e.packageName)
          out.writeLong(e.lastUpdateTimeMs)
          out.writeLong(e.profileHash)
          out.write(e.fp16Bytes)
        }
      }
      try {
        Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      } catch (_: IOException) {
        Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
      }
    } catch (e: IOException) {
      log("app-vectors cache write failed: ${e.javaClass.simpleName}")
      runCatching { tmp.delete() }
    }
  }

  companion object {
    const val CACHE_FILE_NAME = "app-vectors.bin"
    private const val CACHE_VERSION = 1

    const val MIN_QUERY_CHARS = 3
    const val HUBNESS_MIN_APPS = 24
    const val HUBNESS_TOP_K = 12
    const val HUBNESS_MIN_MEAN_NORM = 0.25f
    const val HUBNESS_MAX_MEAN_NORM = 0.985f
    const val HUBNESS_ALPHA = 0.35f

    /** Calibrated CSLS + z-score floors matching Desktop 44bc063d (EmbeddingGemma space). */
    const val MIXED_MIN_RAW_COS = 0.670f
    const val MIXED_MIN_CSLS = 0.680f
    const val MIXED_MIN_Z = 2.80f
    const val MIXED_SPIRE_RAW_COS = 0.644f
    const val MIXED_SPIRE_CSLS = 0.650f
    const val MIXED_SPIRE_Z = 3.60f
    const val MIXED_FOLLOW_CSLS = 0.655f
    const val MIXED_FOLLOW_Z = 2.75f
    const val MIXED_DROP_MARGIN = 0.055f

    const val APPS_ONLY_MIN_RAW_COS = 0.590f
    const val APPS_ONLY_MIN_CSLS = 0.600f
    const val APPS_ONLY_MIN_Z = 2.20f
    const val APPS_ONLY_DROP_MARGIN = 0.090f

    private val PURE_NUM_OR_DATE = Regex("^[\\d\\s\\-/:.,]+$")

    internal fun isPureNumericOrDateToken(q: String): Boolean = PURE_NUM_OR_DATE.matches(q)

    internal fun profileHashOf(app: AppSearchEntry): Long {
      val s = "${app.name}\u0000${app.packageName}\u0000${app.semanticProfile}"
      var h = -3750763034362895579L // FNV-1a 64-bit
      for (i in 0 until s.length) {
        h = (h xor s[i].code.toLong()) * 1099511628211L
      }
      return h
    }

    internal fun normalizeUnitInPlace(v: FloatArray): FloatArray? {
      var sq = 0.0
      for (x in v) {
        if (!x.isFinite()) return null
        sq += x.toDouble() * x.toDouble()
      }
      if (sq <= 1e-12) return null
      val inv = (1.0 / sqrt(sq)).toFloat()
      for (i in v.indices) v[i] *= inv
      return v
    }

    internal fun dotUnrolled(a: FloatArray, b: FloatArray): Float {
      val len = a.size
      if (len != b.size) return 0f
      var s0 = 0f
      var s1 = 0f
      var s2 = 0f
      var s3 = 0f
      var i = 0
      val limit = len - 3
      while (i < limit) {
        s0 += a[i] * b[i]
        s1 += a[i + 1] * b[i + 1]
        s2 += a[i + 2] * b[i + 2]
        s3 += a[i + 3] * b[i + 3]
        i += 4
      }
      var sum = (s0 + s1) + (s2 + s3)
      while (i < len) {
        sum += a[i] * b[i]
        i++
      }
      return sum
    }
  }
}
