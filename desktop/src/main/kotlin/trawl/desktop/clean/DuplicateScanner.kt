package trawl.desktop.clean

import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.IndexStore
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Gold-standard 3-stage retrospective exact-duplicate scanner (fclones / Czkawka design):
 *  - Stage 1: SQLite `sameSizeCandidateGroups` (`0` disk I/O for unique-size files).
 *  - Stage 2: 12 KB prehash (first 4 KB + middle 4 KB + last 4 KB -> SHA-256 first 16 bytes),
 *             cached in `file_hashes` keyed by `(size, mtime)`.
 *  - Stage 3: Streaming full SHA-256 ONLY on `prehash` collisions, cached in `file_hashes`.
 *
 * Works cleanly on both writable stores (persisting hashes into `file_hashes`) and strictly read-only
 * stores (`trawl duplicates` CLI, reading cached hashes if present and never writing).
 */
class DuplicateScanner(
  private val store: IndexStore,
  private val log: (String) -> Unit = {},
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

  /** Scans the whole index (respecting sensitivity, safety guard & optional MCP URI scope) for exact byte-identical duplicates. */
  fun scan(
    includeSensitive: Boolean = false,
    allowedUriPrefixes: List<String>? = null,
    allowedExactUris: Set<String> = emptySet(),
    excludedUriPrefixes: List<String> = emptyList(),
    excludedExactUris: Set<String> = emptySet(),
    excludePrivateBlurred: Boolean = false,
    respectSafetyGuard: Boolean = true,
  ): ScanResult {
    val sizeGroups = store.sameSizeCandidateGroups(
      includeSensitive = includeSensitive,
      allowedUriPrefixes = allowedUriPrefixes,
      allowedExactUris = allowedExactUris,
      excludedUriPrefixes = excludedUriPrefixes,
      excludedExactUris = excludedExactUris,
      excludePrivateBlurred = excludePrivateBlurred,
    )
    return scanCandidateGroups(sizeGroups, respectSafetyGuard = respectSafetyGuard)
  }

  /** Runs the exact same 3-stage pipeline strictly among [files] (e.g. Multi-Select Inspector's `Check duplicates`). */
  fun checkDuplicatesAmong(files: List<IndexedFile>, respectSafetyGuard: Boolean = true): ScanResult {
    val sizeGroups = files
      .filter { it.sizeBytes > 0L }
      .distinctBy { it.id }
      .groupBy { it.sizeBytes }
      .values
      .filter { it.size > 1 }
      .sortedByDescending { it.first().sizeBytes }
    return scanCandidateGroups(sizeGroups, respectSafetyGuard = respectSafetyGuard)
  }

  /** Builds a complete [CleanSnapshot] across all 4 clean buckets for the Desktop Clean screen. */
  fun scanSnapshot(
    includeSensitive: Boolean = false,
    oldScreenshotDays: Int = DEFAULT_OLD_SCREENSHOT_DAYS,
    largeFileMinBytes: Long = DEFAULT_LARGE_FILE_MIN_BYTES,
    similarPhotoThreshold: Float = SimilarPhotoScanner.DEFAULT_THRESHOLD,
    protectedFolders: Set<java.nio.file.Path> = emptySet(),
    nowMs: Long = System.currentTimeMillis(),
  ): CleanSnapshot {
    val t0 = System.nanoTime()
    val normProtected = SmartKeepRanker.normalizeFolders(protectedFolders)
    val safetyGuard = DuplicateSafetyGuard()
    val exactRaw = scan(includeSensitive = includeSensitive, respectSafetyGuard = true)
    val exactGroups = if (normProtected.isEmpty()) {
      exactRaw.groups
    } else {
      exactRaw.groups.mapNotNull { g -> applyProtectedFoldersToExactGroup(g, normProtected) }
    }
    val nonKeeperExactIds = exactGroups
      .flatMap { g -> g.items.filterNot { it.keepRecommended }.map { it.file.id } }
      .toSet()
    val similar = SimilarPhotoScanner(store).findSimilarPhotoGroups(
      threshold = similarPhotoThreshold,
      includeSensitive = includeSensitive,
      excludeFileIds = nonKeeperExactIds,
      protectedFolders = protectedFolders,
      safetyGuard = safetyGuard,
    )
    val cutoffMs = nowMs - oldScreenshotDays.coerceAtLeast(1).toLong() * 86_400_000L
    val oldShots = store.screenshotsOlderThan(cutoffMs, includeSensitive = includeSensitive)
      .filterNot { SmartKeepRanker.isUnderAnyNormalizedFolder(it, normProtected) }
      .filterNot { safetyGuard.classify(it) != DuplicateSafetyClass.NONE }
    val largeFiles = store.largeFilesAtLeast(largeFileMinBytes, includeSensitive = includeSensitive)
      .filterNot { SmartKeepRanker.isUnderAnyNormalizedFolder(it, normProtected) }
      .filterNot { safetyGuard.classify(it) != DuplicateSafetyClass.NONE }
    val tookMs = (System.nanoTime() - t0) / 1_000_000L
    return CleanSnapshot(
      exactGroups = exactGroups,
      similarGroups = similar,
      oldScreenshots = oldShots,
      largeFiles = largeFiles,
      scannedFiles = exactRaw.stats.candidateFiles,
      tookMs = tookMs,
    )
  }

  private fun applyProtectedFoldersToExactGroup(
    group: DuplicateGroup,
    normProtected: List<java.nio.file.Path>,
  ): DuplicateGroup? {
    val (protectedItems, unprotectedItems) = group.items.partition {
      SmartKeepRanker.isUnderAnyNormalizedFolder(it.file, normProtected)
    }
    if (protectedItems.isEmpty()) return group
    // All copies live in protected folders -> omit this noisy group completely from Clean.
    if (unprotectedItems.isEmpty()) return null
    // Preserve any existing PROJECT_ASSET keepers among the remaining items too.
    val (projectKeepers, trulyCleanable) = unprotectedItems.partition {
      it.keepRecommended && it.keepReason == KeepReason.PROJECT_ASSET
    }
    if (trulyCleanable.isEmpty()) return null
    val updated = protectedItems.map {
      it.copy(keepRecommended = true, keepReason = KeepReason.PROTECTED_FOLDER)
    } + projectKeepers + trulyCleanable.map {
      it.copy(keepRecommended = false, keepReason = null)
    }
    val reclaimable = trulyCleanable.sumOf { it.file.sizeBytes }
    return group.copy(items = updated, reclaimableBytes = reclaimable)
  }

  private fun scanCandidateGroups(
    sizeGroups: List<List<IndexedFile>>,
    respectSafetyGuard: Boolean = true,
  ): ScanResult {
    var candidateFiles = 0
    var diskPrehashes = 0
    var diskFullHashes = 0
    var cacheHits = 0
    val groups = ArrayList<DuplicateGroup>()
    val safetyGuard = if (respectSafetyGuard) DuplicateSafetyGuard() else null

    for (sizeGroup in sizeGroups) {
      // Resolve live disk files & verify actual size matches before hashing (guards stale index rows).
      val liveEntries = ArrayList<LiveFile>(sizeGroup.size)
      for (indexed in sizeGroup) {
        val disk = File(SmartKeepRanker.pathOf(indexed))
        if (!disk.isFile) continue
        val actualSize = disk.length()
        if (actualSize <= 0L) continue
        liveEntries += LiveFile(indexed, disk, actualSize, disk.lastModified())
      }
      // Re-group by live disk size in case a file changed on disk since last crawl.
      for ((_, sameLiveSize) in liveEntries.groupBy { it.actualSize }) {
        if (sameLiveSize.size < 2) continue
        candidateFiles += sameLiveSize.size

        // Stage 2: 12 KB prehash
        val byPrehash = LinkedHashMap<String, MutableList<Pair<LiveFile, ByteArray>>>()
        for (entry in sameLiveSize) {
          val cached = store.readFileHash(entry.indexed.id, entry.actualSize, entry.actualMtime)
          val prehash = if (cached?.prehash != null) {
            cacheHits++
            cached.prehash
          } else {
            val computed = try {
              computePrehash(entry.disk, entry.actualSize)
            } catch (t: Throwable) {
              log("prehash skipped for file id=${entry.indexed.id} (${t.javaClass.simpleName})")
              null
            } ?: continue
            diskPrehashes++
            store.upsertFileHash(entry.indexed.id, entry.actualSize, entry.actualMtime, computed, cached?.fullHash)
            computed
          }
          byPrehash.getOrPut(toHex(prehash)) { ArrayList() }.add(entry to prehash)
        }

        // Stage 3: full streaming SHA-256 ONLY on prehash collisions
        for ((_, preCollision) in byPrehash) {
          if (preCollision.size < 2) continue
          val byFullHash = LinkedHashMap<String, MutableList<IndexedFile>>()
          for ((entry, prehash) in preCollision) {
            val cached = store.readFileHash(entry.indexed.id, entry.actualSize, entry.actualMtime)
            val fullHash = if (cached?.fullHash != null) {
              cacheHits++
              cached.fullHash
            } else {
              val computed = try {
                computeFullSha256(entry.disk)
              } catch (t: Throwable) {
                log("full hash skipped for file id=${entry.indexed.id} (${t.javaClass.simpleName})")
                null
              } ?: continue
              diskFullHashes++
              store.upsertFileHash(entry.indexed.id, entry.actualSize, entry.actualMtime, prehash, computed)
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
              rawDupFiles.filter { safetyGuard.classify(it) != DuplicateSafetyClass.APP_EXPORT_NOISE }
            }
            if (dupFiles.size < 2) continue

            // 2. Protect ML model/tokenizer files, code repo assets, and DAW/NLE creative project dependencies.
            val protectedBySafety = if (safetyGuard == null) {
              emptyList()
            } else {
              dupFiles.filter {
                val c = safetyGuard.classify(it)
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
              // If ALL copies belong to model/code/DAW project directories, omit the group so we never break any project!
              if (unprotected.isEmpty()) continue
              // Mixed group (e.g., repo/DAW copy + loose Downloads copy): pin EVERY project copy as KEEP!
              val (rankedProtected, _) = SmartKeepRanker.rank(protectedBySafety)
              val (rankedLoose, _) = SmartKeepRanker.rank(unprotected)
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
              val (ranked, reason) = SmartKeepRanker.rank(dupFiles)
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
              matchLabel = "Exact match",
            )
          }
        }
      }
    }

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

  private data class LiveFile(
    val indexed: IndexedFile,
    val disk: File,
    val actualSize: Long,
    val actualMtime: Long,
  )

  companion object {
    const val PREHASH_SLICE_BYTES = 4 * 1024
    const val PREHASH_DIGEST_BYTES = 16
    const val STREAM_BUFFER_BYTES = 64 * 1024
    const val DEFAULT_OLD_SCREENSHOT_DAYS = 30
    const val DEFAULT_LARGE_FILE_MIN_BYTES = 50L * 1024L * 1024L

    /**
     * 12 KB sampling prehash: first 4 KB + middle 4 KB + last 4 KB (or entire file when `size <= 12 KB`),
     * returning the first 16 bytes of SHA-256.
     */
    fun computePrehash(file: File, size: Long = file.length()): ByteArray {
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

    /** Full streaming SHA-256 (32 bytes) using a bounded 64 KB buffer (flat RAM even on multi-GB videos). */
    fun computeFullSha256(file: File): ByteArray {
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
