package com.craneai.findr.clean

import android.content.Context
import android.net.Uri
import android.provider.BaseColumns
import android.provider.MediaStore
import com.craneai.findr.core.BuildFlags
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.rethrowIfCancellationOrFatal
import com.craneai.findr.index.IndexStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * High-speed 3-stage retrospective exact-duplicate + storage reclaim scanner for Android:
 *  - Stage 1: SQLite `sameSizeCandidateGroups` (`0` disk I/O for unique-size files).
 *  - Stage 2: 12 KB sampling prehash (first 4 KB + middle 4 KB + last 4 KB -> SHA-256 first 16 bytes),
 *             persisted in an app-cache sidecar keyed by `(fileId, size, mtime)` (zero SQLite schema bump!).
 *  - Stage 3: Streaming 64 KB full SHA-256 ONLY on `prehash` collisions, cached in the same sidecar.
 *
 * Performance architecture:
 *  - Eliminates sequential `openAssetFileDescriptor()` Binder IPC storms via batched `ContentResolver.query`
 *    (`_id IN (...)`, 250 IDs per query) when direct disk access is unavailable.
 *  - Runs Exact Duplicates, Similar Photos (vector load + exact Cauchy-Schwarz pair scan), Old Screenshots,
 *    and Large Files concurrently in parallel, filtering `nonKeeperExactIds` from Similar Photos right after.
 *  - Optional [CleanSnapshotCache] keyed by `IndexStore.cleanFingerprint(includeSensitive)` gives instant `< 5 ms`
 *    repeat opens across sessions (never persisting `includeSensitive = true` to disk!).
 *  - All 4 clean buckets are protected by [DuplicateSafetyGuard].
 */
class DuplicateScanner(
  private val store: IndexStore,
  private val storageRoot: File = OrganizeEngine.defaultStorageRoot(),
  private val context: Context? = null,
  private val hashCacheFile: File? = context?.cacheDir?.let { File(it, HASH_CACHE_FILENAME) },
  private val snapshotCache: CleanSnapshotCache? = context?.cacheDir?.let { CleanSnapshotCache(File(it, CleanSnapshotCache.FILENAME)) },
  private val log: (String) -> Unit = { msg -> Log.d(TAG) { msg } },
) {
  data class ScanStats(
    val candidateFiles: Int,
    val diskPrehashesComputed: Int,
    val diskFullHashesComputed: Int,
    val cacheHits: Int,
  )

  data class ScanResult(
    val groups: List<DuplicateGroup>,
    val stats: ScanStats,
  )

  private data class MediaStoreLiveMeta(
    val sizeBytes: Long,
    val mtimeMs: Long,
  )

  fun scanExact(
    includeSensitive: Boolean = false,
    respectSafetyGuard: Boolean = true,
  ): ScanResult {
    val sizeGroups = store.sameSizeCandidateGroups(includeSensitive = includeSensitive)
    return scanCandidateGroups(sizeGroups, respectSafetyGuard = respectSafetyGuard)
  }

  /** Builds a complete [CleanSnapshot] across all 4 clean buckets concurrently, with optional fingerprint caching. */
  fun scanSnapshot(
    includeSensitive: Boolean = false,
    oldScreenshotDays: Int = DEFAULT_OLD_SCREENSHOT_DAYS,
    largeFileMinBytes: Long = DEFAULT_LARGE_FILE_MIN_BYTES,
    similarPhotoThreshold: Float = SimilarPhotoScanner.DEFAULT_THRESHOLD,
    nowMs: Long = System.currentTimeMillis(),
    forceRefresh: Boolean = false,
  ): CleanSnapshot {
    val t0 = System.nanoTime()
    val useCache = snapshotCache != null &&
      !includeSensitive &&
      !forceRefresh &&
      oldScreenshotDays == DEFAULT_OLD_SCREENSHOT_DAYS &&
      largeFileMinBytes == DEFAULT_LARGE_FILE_MIN_BYTES &&
      similarPhotoThreshold == SimilarPhotoScanner.DEFAULT_THRESHOLD
    val fingerprint = if (snapshotCache != null && !includeSensitive) {
      store.cleanFingerprint(includeSensitive = false)
    } else {
      ""
    }
    val cacheKey = if (fingerprint.isNotEmpty()) "$fingerprint:d${nowMs / 86_400_000L}" else ""
    if (useCache) {
      snapshotCache.readIfFresh(cacheKey, includeSensitive = false)?.let { cached ->
        val totalMs = (System.nanoTime() - t0) / 1_000_000L
        Log.i(TAG, "clean scan done: total=${totalMs}ms (exact=0ms similar=0ms shots=0ms large=0ms cacheHit=true)")
        return cached
      }
    }

    val minCos = similarPhotoThreshold.coerceIn(0.70f, 0.9999f)
    val cutoffMs = nowMs - oldScreenshotDays.coerceAtLeast(1).toLong() * 86_400_000L
    val workerCount = if (BuildFlags.go) 2 else 4
    val pool = Executors.newFixedThreadPool(workerCount)

    var exactMs = 0L
    var similarMs = 0L
    var shotsMs = 0L
    var largeMs = 0L

    val exactResult: ScanResult
    val rawSimilar: SimilarPhotoScanner.RawSimilarPairs
    val oldShots: List<IndexedFile>
    val largeFiles: List<IndexedFile>

    try {
      val exactFuture: Future<ScanResult> = pool.submit<ScanResult> {
        val ts = System.nanoTime()
        val r = scanExact(includeSensitive = includeSensitive, respectSafetyGuard = true)
        exactMs = (System.nanoTime() - ts) / 1_000_000L
        r
      }
      val similarFuture: Future<SimilarPhotoScanner.RawSimilarPairs> = pool.submit<SimilarPhotoScanner.RawSimilarPairs> {
        val ts = System.nanoTime()
        val guard = DuplicateSafetyGuard(storageRoot.absolutePath)
        val r = SimilarPhotoScanner(store, storageRoot = storageRoot).computeRawSimilarPairs(
          minCos = minCos,
          includeSensitive = includeSensitive,
          safetyGuard = guard,
        )
        similarMs = (System.nanoTime() - ts) / 1_000_000L
        r
      }
      val shotsFuture: Future<List<IndexedFile>> = pool.submit<List<IndexedFile>> {
        val ts = System.nanoTime()
        val guard = DuplicateSafetyGuard(storageRoot.absolutePath)
        val raw = store.screenshotsOlderThan(cutoffMs, includeSensitive = includeSensitive)
          .filterNot { guard.isProtectedPath(CleanPathResolver.resolvePath(it, storageRoot), it.name) }
        val r = filterLiveFilesBatched(raw)
        shotsMs = (System.nanoTime() - ts) / 1_000_000L
        r
      }
      val largeFuture: Future<List<IndexedFile>> = pool.submit<List<IndexedFile>> {
        val ts = System.nanoTime()
        val guard = DuplicateSafetyGuard(storageRoot.absolutePath)
        val raw = store.largeFilesAtLeast(largeFileMinBytes, includeSensitive = includeSensitive)
          .filterNot { guard.isProtectedPath(CleanPathResolver.resolvePath(it, storageRoot), it.name) }
        val r = filterLiveFilesBatched(raw)
        largeMs = (System.nanoTime() - ts) / 1_000_000L
        r
      }

      exactResult = exactFuture.get()
      rawSimilar = similarFuture.get()
      oldShots = shotsFuture.get()
      largeFiles = largeFuture.get()
    } catch (t: Throwable) {
      val unwrapped = if (t is java.util.concurrent.ExecutionException && t.cause != null) t.cause!! else t
      unwrapped.rethrowIfCancellationOrFatal()
      throw unwrapped
    } finally {
      pool.shutdownNow()
    }

    val nonKeeperExactIds = exactResult.groups
      .flatMap { g -> g.items.filterNot { it.keepRecommended }.map { it.file.id } }
      .toSet()

    val simMergeStart = System.nanoTime()
    val similarResult = SimilarPhotoScanner(store, storageRoot = storageRoot).buildGroupsFromPairs(
      raw = rawSimilar,
      minCos = minCos,
      excludeFileIds = nonKeeperExactIds,
      safetyGuard = DuplicateSafetyGuard(storageRoot.absolutePath),
    )
    similarMs += (System.nanoTime() - simMergeStart) / 1_000_000L

    val totalMs = (System.nanoTime() - t0) / 1_000_000L
    val snapshot = CleanSnapshot(
      exactGroups = exactResult.groups,
      similarGroups = similarResult.groups,
      largeFiles = largeFiles,
      oldScreenshots = oldShots,
      scannedFiles = exactResult.stats.candidateFiles,
      imageVectorsAvailable = similarResult.vectorsLoaded,
      tookMs = totalMs,
    )

    if (snapshotCache != null && !includeSensitive &&
      oldScreenshotDays == DEFAULT_OLD_SCREENSHOT_DAYS &&
      largeFileMinBytes == DEFAULT_LARGE_FILE_MIN_BYTES &&
      similarPhotoThreshold == SimilarPhotoScanner.DEFAULT_THRESHOLD
    ) {
      snapshotCache.write(cacheKey, includeSensitive = false, snapshot = snapshot)
    }

    Log.i(TAG, "clean scan done: total=${totalMs}ms (exact=${exactMs}ms similar=${similarMs}ms shots=${shotsMs}ms large=${largeMs}ms cacheHit=false)")
    return snapshot
  }

  private fun scanCandidateGroups(
    sizeGroups: List<List<IndexedFile>>,
    respectSafetyGuard: Boolean,
  ): ScanResult {
    var candidateFiles = 0
    var diskPrehashes = 0
    var diskFullHashes = 0
    var cacheHits = 0
    val groups = ArrayList<DuplicateGroup>()
    val safetyGuard = if (respectSafetyGuard) DuplicateSafetyGuard(storageRoot.absolutePath) else null
    val hashCache = loadHashCache()
    var cacheDirty = false

    // Batch-resolve MediaStore metadata ONCE for any candidate files whose direct disk path isn't readable!
    val needsMediaStoreLookup = ArrayList<IndexedFile>()
    for (sg in sizeGroups) {
      for (f in sg) {
        val disk = CleanPathResolver.resolveDiskFile(f, storageRoot)
        if (!(disk.isFile && disk.canRead()) && f.uri.startsWith("content://media/", ignoreCase = true)) {
          needsMediaStoreLookup += f
        }
      }
    }
    val batchedMedia = if (needsMediaStoreLookup.isNotEmpty()) {
      batchQueryMediaStoreLiveMeta(needsMediaStoreLookup)
    } else {
      BatchedMediaResult.EMPTY
    }

    for (sizeGroup in sizeGroups) {
      val liveEntries = ArrayList<LiveEntry>(sizeGroup.size)
      for (indexed in sizeGroup) {
        val resolved = resolveLiveEntry(indexed, batchedMedia) ?: continue
        if (resolved.actualSize <= 0L) continue
        liveEntries += resolved
      }
      for ((_, sameLiveSize) in liveEntries.groupBy { it.actualSize }) {
        if (sameLiveSize.size < 2) continue
        candidateFiles += sameLiveSize.size

        // Stage 2: 12 KB sampling prehash
        val byPrehash = LinkedHashMap<String, MutableList<Pair<LiveEntry, ByteArray>>>()
        for (entry in sameLiveSize) {
          val key = CacheKey(entry.indexed.id, entry.actualSize, entry.actualMtime)
          val cached = hashCache[key]
          val prehash = if (cached?.prehash != null) {
            cacheHits++
            cached.prehash
          } else {
            val computed = try {
              computePrehash(entry)
            } catch (t: Throwable) {
              t.rethrowIfCancellationOrFatal()
              log("prehash skipped for file id=${entry.indexed.id} (${t.javaClass.simpleName})")
              null
            } ?: continue
            diskPrehashes++
            hashCache[key] = CachedHashes(prehash = computed, fullHash = cached?.fullHash)
            cacheDirty = true
            computed
          }
          byPrehash.getOrPut(toHex(prehash)) { ArrayList() }.add(entry to prehash)
        }

        // Stage 3: Full streaming SHA-256 ONLY on prehash collisions
        for ((_, preCollision) in byPrehash) {
          if (preCollision.size < 2) continue
          val byFullHash = LinkedHashMap<String, MutableList<IndexedFile>>()
          for ((entry, prehash) in preCollision) {
            val key = CacheKey(entry.indexed.id, entry.actualSize, entry.actualMtime)
            val cached = hashCache[key]
            val fullHash = if (cached?.fullHash != null) {
              cacheHits++
              cached.fullHash
            } else {
              val computed = try {
                computeFullSha256(entry)
              } catch (t: Throwable) {
                t.rethrowIfCancellationOrFatal()
                log("full hash skipped for file id=${entry.indexed.id} (${t.javaClass.simpleName})")
                null
              } ?: continue
              diskFullHashes++
              hashCache[key] = CachedHashes(prehash = prehash, fullHash = computed)
              cacheDirty = true
              computed
            }
            byFullHash.getOrPut(toHex(fullHash)) { ArrayList() }.add(entry.indexed)
          }

          for ((hashHex, rawDupFiles) in byFullHash) {
            if (rawDupFiles.size < 2) continue
            // 1. Strip internal app sidecars & export boilerplate completely.
            val dupFiles = if (safetyGuard == null) {
              rawDupFiles
            } else {
              rawDupFiles.filter {
                safetyGuard.classifyPath(CleanPathResolver.resolvePath(it, storageRoot), it.name) != DuplicateSafetyClass.APP_EXPORT_NOISE
              }
            }
            if (dupFiles.size < 2) continue

            // 2. Protect ML model/tokenizer files, code repo assets, and DAW/NLE creative project dependencies.
            val protectedBySafety = if (safetyGuard == null) {
              emptyList()
            } else {
              dupFiles.filter {
                val c = safetyGuard.classifyPath(CleanPathResolver.resolvePath(it, storageRoot), it.name)
                c == DuplicateSafetyClass.ML_MODEL_DEPENDENCY ||
                  c == DuplicateSafetyClass.CODE_PROJECT_ASSET ||
                  c == DuplicateSafetyClass.CREATIVE_PROJECT_ASSET
              }
            }

            val items: List<CleanGroupItem>
            val reclaimable: Long
            if (protectedBySafety.isNotEmpty()) {
              val protectedIds = protectedBySafety.mapTo(HashSet()) { it.id }
              val unprotected = dupFiles.filterNot { it.id in protectedIds }
              // All copies live in protected project/model/DAW trees -> omit group completely!
              if (unprotected.isEmpty()) continue
              val (rankedProtected, _) = SmartKeepRanker.rank(protectedBySafety, storageRoot)
              val (rankedLoose, _) = SmartKeepRanker.rank(unprotected, storageRoot)
              items = rankedProtected.map { file ->
                CleanGroupItem(
                  file = file,
                  keepRecommended = true,
                  keepReason = KeepReason.PROJECT_ASSET,
                  similarity = 1.0f,
                )
              } + rankedLoose.map { file ->
                CleanGroupItem(
                  file = file,
                  keepRecommended = false,
                  keepReason = null,
                  similarity = 1.0f,
                )
              }
              reclaimable = rankedLoose.sumOf { it.sizeBytes }
            } else {
              val (ranked, reason) = SmartKeepRanker.rank(dupFiles, storageRoot)
              items = ranked.mapIndexed { idx, file ->
                CleanGroupItem(
                  file = file,
                  keepRecommended = idx == 0,
                  keepReason = if (idx == 0) reason else null,
                  similarity = 1.0f,
                )
              }
              reclaimable = items.drop(1).sumOf { it.file.sizeBytes }
            }
            groups += DuplicateGroup(
              id = "exact:$hashHex",
              kind = CleanBucket.EXACT_DUPLICATES,
              items = items,
              reclaimableBytes = reclaimable,
              matchPercent = null,
            )
          }
        }
      }
    }

    if (cacheDirty) saveHashCache(hashCache)
    groups.sortWith(compareByDescending<DuplicateGroup> { it.reclaimableBytes }.thenBy { it.id })
    return ScanResult(
      groups = groups,
      stats = ScanStats(
        candidateFiles = candidateFiles,
        diskPrehashesComputed = diskPrehashes,
        diskFullHashesComputed = diskFullHashes,
        cacheHits = cacheHits,
      ),
    )
  }

  /**
   * Batch-verifies live file existence for [files]:
   *  - `fake://` or direct `disk.isFile` -> verified immediately (`0` Binder IPCs).
   *  - `content://media/.../<id>` -> verified in batched `ContentResolver.query` chunks of 250 IDs (`_id IN (...)`).
   *  - Any other `content://` URI -> verified via `openAssetFileDescriptor`.
   */
  private fun filterLiveFilesBatched(files: List<IndexedFile>): List<IndexedFile> {
    if (files.isEmpty()) return emptyList()
    val mediaNeedsCheck = ArrayList<IndexedFile>()
    for (f in files) {
      if (f.uri.startsWith("fake://")) continue
      val disk = CleanPathResolver.resolveDiskFile(f, storageRoot)
      if (!disk.isFile && f.uri.startsWith("content://media/", ignoreCase = true)) {
        mediaNeedsCheck += f
      }
    }
    val batched = if (mediaNeedsCheck.isNotEmpty()) batchQueryMediaStoreLiveMeta(mediaNeedsCheck) else BatchedMediaResult.EMPTY
    return files.filter { f ->
      if (f.uri.startsWith("fake://")) return@filter true
      val disk = CleanPathResolver.resolveDiskFile(f, storageRoot)
      if (disk.isFile) return@filter true
      if (f.uri in batched.liveMeta) return@filter true
      // Only trust absence from `liveMeta` as deleted when that URI's chunk query actually succeeded!
      if (f.uri in batched.verifiedUris) {
        return@filter false
      }
      val ctx = context
      if (ctx != null && f.uri.startsWith("content://", ignoreCase = true)) {
        runCatching {
          ctx.contentResolver.openAssetFileDescriptor(Uri.parse(f.uri), "r")?.use { true } ?: false
        }.getOrDefault(false)
      } else {
        false
      }
    }
  }

  private data class BatchedMediaResult(
    val liveMeta: Map<String, MediaStoreLiveMeta>,
    val verifiedUris: Set<String>,
  ) {
    companion object {
      val EMPTY = BatchedMediaResult(emptyMap(), emptySet())
    }
  }

  /**
   * Batches MediaStore existence + size/mtime queries into `1` `ContentResolver.query` per 250 IDs per collection
   * (`_id IN (...)`), eliminating 500+ sequential `openAssetFileDescriptor()` Binder IPC calls!
   * Tracks [BatchedMediaResult.verifiedUris] so any chunk whose `query(...)` returns `null` or throws falls back
   * cleanly to `openAssetFileDescriptor` instead of silently dropping valid files.
   */
  private fun batchQueryMediaStoreLiveMeta(files: List<IndexedFile>): BatchedMediaResult {
    val ctx = context ?: return BatchedMediaResult.EMPTY
    val byCollection = LinkedHashMap<String, MutableList<Pair<Long, String>>>()
    for (f in files) {
      val parsed = parseMediaStoreUri(f.uri) ?: continue
      byCollection.getOrPut(parsed.first) { ArrayList() }.add(parsed.second to f.uri)
    }
    if (byCollection.isEmpty()) return BatchedMediaResult.EMPTY

    val result = HashMap<String, MediaStoreLiveMeta>(files.size)
    val verifiedUris = HashSet<String>(files.size)
    val projection = arrayOf(
      BaseColumns._ID,
      MediaStore.MediaColumns.SIZE,
      MediaStore.MediaColumns.DATE_MODIFIED,
    )
    for ((collectionStr, idPairs) in byCollection) {
      val collectionUri = Uri.parse(collectionStr)
      val uriById = HashMap<Long, String>(idPairs.size)
      for ((id, rawUri) in idPairs) uriById[id] = rawUri
      idPairs.map { it.first }.distinct().chunked(MEDIASTORE_BATCH_SIZE).forEach { idChunk ->
        val selection = "${BaseColumns._ID} IN (${idChunk.joinToString(",")})"
        try {
          ctx.contentResolver.query(collectionUri, projection, selection, null, null)?.use { c ->
            val idIdx = c.getColumnIndex(BaseColumns._ID)
            val sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val mtimeIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            if (idIdx >= 0) {
              while (c.moveToNext()) {
                val id = c.getLong(idIdx)
                val rawUri = uriById[id] ?: continue
                val size = if (sizeIdx >= 0) c.getLong(sizeIdx) else 0L
                val mtimeSec = if (mtimeIdx >= 0) c.getLong(mtimeIdx) else 0L
                result[rawUri] = MediaStoreLiveMeta(
                  sizeBytes = size,
                  mtimeMs = if (mtimeSec > 0L) mtimeSec * 1000L else 0L,
                )
              }
              for (id in idChunk) {
                uriById[id]?.let { verifiedUris += it }
              }
            }
          }
        } catch (t: Throwable) {
          t.rethrowIfCancellationOrFatal()
          log("batched MediaStore query skipped (${t.javaClass.simpleName})")
        }
      }
    }
    return BatchedMediaResult(liveMeta = result, verifiedUris = verifiedUris)
  }

  private fun resolveLiveEntry(
    indexed: IndexedFile,
    batchedMedia: BatchedMediaResult,
  ): LiveEntry? {
    val disk = CleanPathResolver.resolveDiskFile(indexed, storageRoot)
    if (disk.isFile && disk.canRead()) {
      return LiveEntry(
        indexed = indexed,
        diskFile = disk,
        contentUri = null,
        actualSize = disk.length(),
        actualMtime = disk.lastModified(),
      )
    }
    val meta = batchedMedia.liveMeta[indexed.uri]
    if (meta != null && context != null) {
      val size = if (meta.sizeBytes > 0L) meta.sizeBytes else indexed.sizeBytes
      val mtime = if (meta.mtimeMs > 0L) meta.mtimeMs else indexed.modifiedMillis
      return LiveEntry(
        indexed = indexed,
        diskFile = null,
        contentUri = Uri.parse(indexed.uri),
        actualSize = size,
        actualMtime = mtime,
      )
    }
    if (indexed.uri in batchedMedia.verifiedUris) {
      return null
    }
    val ctx = context
    if (ctx != null && indexed.uri.startsWith("content://", ignoreCase = true)) {
      val uri = Uri.parse(indexed.uri)
      val size = runCatching {
        ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
          val len = afd.length
          if (len > 0L) len else indexed.sizeBytes
        }
      }.getOrNull() ?: return null
      return LiveEntry(
        indexed = indexed,
        diskFile = null,
        contentUri = uri,
        actualSize = size,
        actualMtime = indexed.modifiedMillis,
      )
    }
    return null
  }

  private fun computePrehash(entry: LiveEntry): ByteArray {
    entry.diskFile?.let { return computePrehashFile(it, entry.actualSize) }
    val ctx = context ?: error("ContentResolver unavailable")
    val uri = entry.contentUri ?: error("URI unavailable")
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(PREHASH_SLICE_BYTES)
    val size = entry.actualSize
    if (size <= PREHASH_SLICE_BYTES.toLong() * 3L) {
      ctx.contentResolver.openInputStream(uri)?.use { input ->
        var remaining = size
        while (remaining > 0L) {
          val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
          if (n <= 0) break
          md.update(buf, 0, n)
          remaining -= n
        }
      } ?: error("Could not open content URI")
      return md.digest().copyOf(PREHASH_DIGEST_BYTES)
    }
    ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
      FileInputStream(pfd.fileDescriptor).use { fis ->
        val ch = fis.channel
        val offsets = longArrayOf(
          0L,
          (size / 2L) - (PREHASH_SLICE_BYTES / 2L),
          size - PREHASH_SLICE_BYTES.toLong(),
        )
        for (off in offsets) {
          ch.position(off)
          var read = 0
          while (read < PREHASH_SLICE_BYTES) {
            val n = fis.read(buf, read, PREHASH_SLICE_BYTES - read)
            if (n <= 0) break
            read += n
          }
          if (read > 0) md.update(buf, 0, read)
        }
      }
    } ?: error("Could not open content URI")
    return md.digest().copyOf(PREHASH_DIGEST_BYTES)
  }

  private fun computeFullSha256(entry: LiveEntry): ByteArray {
    entry.diskFile?.let { return computeFullSha256File(it) }
    val ctx = context ?: error("ContentResolver unavailable")
    val uri = entry.contentUri ?: error("URI unavailable")
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(STREAM_BUFFER_BYTES)
    ctx.contentResolver.openInputStream(uri)?.use { input ->
      while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        md.update(buf, 0, n)
      }
    } ?: error("Could not open content URI")
    return md.digest()
  }

  private fun loadHashCache(): LinkedHashMap<CacheKey, CachedHashes> {
    val map = LinkedHashMap<CacheKey, CachedHashes>()
    val f = hashCacheFile ?: return map
    if (!f.isFile || f.length() <= 0L) return map
    runCatching {
      DataInputStream(BufferedInputStream(FileInputStream(f), 16 * 1024)).use { dis ->
        val magic = dis.readInt()
        if (magic != HASH_CACHE_MAGIC) return map
        val count = dis.readInt().coerceIn(0, MAX_CACHE_ENTRIES)
        repeat(count) {
          val id = dis.readLong()
          val size = dis.readLong()
          val mtime = dis.readLong()
          val preLen = dis.readUnsignedByte()
          val pre = if (preLen > 0) ByteArray(preLen).also { dis.readFully(it) } else null
          val fullLen = dis.readUnsignedByte()
          val full = if (fullLen > 0) ByteArray(fullLen).also { dis.readFully(it) } else null
          map[CacheKey(id, size, mtime)] = CachedHashes(pre, full)
        }
      }
    }.onFailure { t ->
      log("hash cache load ignored (${t.javaClass.simpleName})")
      map.clear()
    }
    return map
  }

  private fun saveHashCache(map: LinkedHashMap<CacheKey, CachedHashes>) {
    val f = hashCacheFile ?: return
    runCatching {
      f.parentFile?.mkdirs()
      val tmp = File(f.parentFile, "${f.name}.tmp")
      val entries = if (map.size > MAX_CACHE_ENTRIES) {
        map.entries.drop(map.size - MAX_CACHE_ENTRIES)
      } else {
        map.entries.toList()
      }
      DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 16 * 1024)).use { dos ->
        dos.writeInt(HASH_CACHE_MAGIC)
        dos.writeInt(entries.size)
        for ((k, v) in entries) {
          dos.writeLong(k.fileId)
          dos.writeLong(k.size)
          dos.writeLong(k.mtime)
          val pre = v.prehash
          if (pre != null && pre.size <= 255) {
            dos.writeByte(pre.size)
            dos.write(pre)
          } else {
            dos.writeByte(0)
          }
          val full = v.fullHash
          if (full != null && full.size <= 255) {
            dos.writeByte(full.size)
            dos.write(full)
          } else {
            dos.writeByte(0)
          }
        }
      }
      try {
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      } catch (_: Throwable) {
        try {
          Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
          if (!tmp.renameTo(f)) {
            tmp.copyTo(f, overwrite = true)
            tmp.delete()
          }
        }
      }
    }.onFailure { t ->
      log("hash cache save ignored (${t.javaClass.simpleName})")
    }
  }

  private data class LiveEntry(
    val indexed: IndexedFile,
    val diskFile: File?,
    val contentUri: Uri?,
    val actualSize: Long,
    val actualMtime: Long,
  )

  private data class CacheKey(val fileId: Long, val size: Long, val mtime: Long)
  private class CachedHashes(val prehash: ByteArray?, val fullHash: ByteArray?)

  companion object {
    private const val TAG = "DuplicateScanner"
    private const val HASH_CACHE_FILENAME = "clean_hashes_v1.bin"
    private const val HASH_CACHE_MAGIC = 0x54524348 // "TRCH"
    private const val MAX_CACHE_ENTRIES = 25_000
    private const val MEDIASTORE_BATCH_SIZE = 250

    const val PREHASH_SLICE_BYTES = 4 * 1024
    const val PREHASH_DIGEST_BYTES = 16
    const val STREAM_BUFFER_BYTES = 64 * 1024
    const val DEFAULT_OLD_SCREENSHOT_DAYS = 30
    const val DEFAULT_LARGE_FILE_MIN_BYTES = 25L * 1024L * 1024L

    /** Splits `content://media/external/images/media/42` -> `("content://media/external/images/media", 42L)`. */
    internal fun parseMediaStoreUri(uri: String): Pair<String, Long>? {
      if (!uri.startsWith("content://media/", ignoreCase = true)) return null
      val slash = uri.lastIndexOf('/')
      if (slash <= "content://media/".length) return null
      val id = uri.substring(slash + 1).toLongOrNull() ?: return null
      return uri.substring(0, slash) to id
    }

    fun computePrehashFile(file: File, size: Long = file.length()): ByteArray {
      val md = MessageDigest.getInstance("SHA-256")
      val buf = ByteArray(PREHASH_SLICE_BYTES)
      RandomAccessFile(file, "r").use { raf ->
        if (size <= PREHASH_SLICE_BYTES.toLong() * 3L) {
          var remaining = size
          while (remaining > 0L) {
            val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) break
            md.update(buf, 0, n)
            remaining -= n
          }
        } else {
          val offsets = longArrayOf(
            0L,
            (size / 2L) - (PREHASH_SLICE_BYTES / 2L),
            size - PREHASH_SLICE_BYTES.toLong(),
          )
          for (off in offsets) {
            raf.seek(off)
            var read = 0
            while (read < PREHASH_SLICE_BYTES) {
              val n = raf.read(buf, read, PREHASH_SLICE_BYTES - read)
              if (n <= 0) break
              read += n
            }
            if (read > 0) md.update(buf, 0, read)
          }
        }
      }
      return md.digest().copyOf(PREHASH_DIGEST_BYTES)
    }

    fun computeFullSha256File(file: File): ByteArray {
      val md = MessageDigest.getInstance("SHA-256")
      val buf = ByteArray(STREAM_BUFFER_BYTES)
      FileInputStream(file).use { fis ->
        while (true) {
          val n = fis.read(buf)
          if (n <= 0) break
          md.update(buf, 0, n)
        }
      }
      return md.digest()
    }

    private fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
      for (b in bytes) {
        val v = b.toInt() and 0xFF
        append(HEX[v ushr 4])
        append(HEX[v and 0x0F])
      }
    }

    private const val HEX = "0123456789abcdef"
  }
}
