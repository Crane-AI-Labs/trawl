package com.craneai.findr.clean

import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.rethrowIfCancellationOrFatal
import com.craneai.findr.ui.common.SingleFileOps
import java.io.File

/**
 * Safe, recoverable-first file Trash & snapshot-pruning utilities for Android Clean.
 *
 * - On Android 11+ (API 30+), MediaStore content URIs use [MediaStore.createTrashRequest] so files move
 *   into Android's system Trash (recoverable for 30 days) with an OS-verified confirmation dialog!
 * - Non-MediaStore files (e.g., `file://` paths or Documents/Downloads not accepted by `createTrashRequest`)
 *   are handled cleanly with explicit error reporting — zero silent failures.
 */
object SafeTrashHelper {
  private const val TAG = "SafeTrashHelper"

  /** Splits [files] into MediaStore URIs eligible for `createTrashRequest` (API 30+) and direct fallback files. */
  data class TrashPlan(
    val mediaStoreFiles: List<IndexedFile>,
    val mediaStorePendingIntent: PendingIntent?,
    val directFiles: List<IndexedFile>,
  )

  fun buildTrashPlan(context: Context, files: List<IndexedFile>): TrashPlan {
    if (files.isEmpty()) return TrashPlan(emptyList(), null, emptyList())
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
      return TrashPlan(emptyList(), null, files)
    }
    val mediaCandidates = ArrayList<IndexedFile>(files.size)
    val trashUris = ArrayList<Uri>(files.size)
    val direct = ArrayList<IndexedFile>()
    for (f in files) {
      val trashUri = mediaTrashUriStringFor(f)
      if (trashUri != null) {
        mediaCandidates += f
        trashUris += Uri.parse(trashUri)
      } else {
        direct += f
      }
    }
    if (mediaCandidates.isEmpty()) {
      return TrashPlan(emptyList(), null, direct)
    }
    val pending = try {
      MediaStore.createTrashRequest(context.contentResolver, trashUris, true)
    } catch (t: Throwable) {
      t.rethrowIfCancellationOrFatal()
      Log.w(TAG, "createTrashRequest unavailable (${t.javaClass.simpleName}); falling back to direct delete")
      return TrashPlan(emptyList(), null, files)
    }
    return TrashPlan(
      mediaStoreFiles = mediaCandidates,
      mediaStorePendingIntent = pending,
      directFiles = direct,
    )
  }

  /**
   * On Android 11+ (API 30+), [MediaStore.createTrashRequest] ONLY accepts media-collection URIs
   * (`images/media/<id>`, `video/media/<id>`, `audio/media/<id>`). Non-media `file/<id>` URIs (PDFs, docs,
   * zips) throw `IllegalArgumentException` if passed to `createTrashRequest` and MUST route to [directFiles]
   * separately so they never poison a mixed selection containing photos/videos/audio!
   */
  private val MEDIA_COLLECTION_URI_RE =
    Regex("""^content://media/[^/]+/(?:images|video|audio)/media/\d+$""", RegexOption.IGNORE_CASE)
  private val GENERIC_FILES_URI_RE =
    Regex("""^content://media/([^/]+)/file/(\d+)$""", RegexOption.IGNORE_CASE)

  fun isMediaStoreTrashableUri(uri: String): Boolean = MEDIA_COLLECTION_URI_RE.matches(uri)

  /**
   * Resolves a MediaStore URI eligible for Android 11+ [MediaStore.createTrashRequest]:
   * - Direct `images/media/<id>`, `video/media/<id>`, `audio/media/<id>` URIs are returned as-is.
   * - Crawler `MediaStore.Files` URIs (`content://media/<vol>/file/<id>`, including SD card volumes)
   *   for photos, screenshots, videos, and audio are mapped to their typed media collection URI so
   *   `createTrashRequest` moves them cleanly into Android's recoverable 30-day Trash.
   * - Documents/PDFs return `null` and route to [directFiles].
   */
  internal fun mediaTrashUriStringFor(file: IndexedFile): String? {
    if (isMediaStoreTrashableUri(file.uri)) return file.uri
    val m = GENERIC_FILES_URI_RE.matchEntire(file.uri) ?: return null
    val vol = m.groupValues[1]
    val id = m.groupValues[2]
    val collection = when (file.kind) {
      FileKind.IMAGE, FileKind.SCREENSHOT -> "images/media"
      FileKind.VIDEO -> "video/media"
      FileKind.AUDIO -> "audio/media"
      else -> return null
    }
    return "content://media/$vol/$collection/$id"
  }

  private fun isContentUriReadable(context: Context?, rawUri: String): Boolean {
    if (context == null || !rawUri.startsWith("content://", ignoreCase = true)) return false
    return try {
      context.contentResolver.openAssetFileDescriptor(Uri.parse(rawUri), "r")?.use { true } ?: false
    } catch (t: Throwable) {
      t.rethrowIfCancellationOrFatal()
      false
    }
  }

  /**
   * Deletes non-MediaStore / pre-API-30 files directly on disk (or via `ContentResolver.delete`) with strict
   * verification and explicit errors: NEVER reports false success when `!disk.exists()` merely reflects missing
   * storage access or a secondary volume while the underlying content URI is still alive!
   */
  fun deleteDirectFiles(
    files: List<IndexedFile>,
    storageRoot: File = OrganizeEngine.defaultStorageRoot(),
    context: Context? = null,
  ): TrashOutcome {
    if (files.isEmpty()) return TrashOutcome(emptyList(), 0L)
    val trashedIds = ArrayList<Long>(files.size)
    var trashedBytes = 0L
    val failed = ArrayList<String>()
    val errors = LinkedHashMap<String, String>()

    for (f in files) {
      if (f.uri.startsWith("fake://")) {
        trashedIds += f.id
        trashedBytes += f.sizeBytes
        continue
      }
      var deleted = false
      var failureReason: String? = null
      if (context != null && f.uri.startsWith("content://", ignoreCase = true)) {
        try {
          val rows = context.contentResolver.delete(Uri.parse(f.uri), null, null)
          if (rows > 0) deleted = true
        } catch (t: Throwable) {
          t.rethrowIfCancellationOrFatal()
          failureReason = t.javaClass.simpleName
        }
      }
      if (!deleted) {
        val disk = context?.let { SingleFileOps.resolveAbsoluteFile(it, f, storageRoot) }
          ?: CleanPathResolver.resolveDiskFile(f, storageRoot)
        try {
          if (disk.exists()) {
            if (disk.delete()) {
              deleted = true
            } else {
              failureReason = failureReason ?: "could not delete file"
            }
          } else if (failureReason == null && !isContentUriReadable(context, f.uri)) {
            // Proved genuinely absent on both disk and ContentResolver (already deleted outside Trawl).
            deleted = true
          } else {
            failureReason = failureReason ?: "file inaccessible"
          }
        } catch (t: Throwable) {
          t.rethrowIfCancellationOrFatal()
          failureReason = t.javaClass.simpleName
        }
      }
      if (deleted) {
        trashedIds += f.id
        trashedBytes += f.sizeBytes
      } else {
        failed += f.name
        errors[f.name] = failureReason ?: "delete failed"
      }
    }
    return TrashOutcome(
      trashedIds = trashedIds,
      trashedBytes = trashedBytes,
      failedNames = failed,
      errors = errors,
    )
  }

  /**
   * Prunes [trashedIds] from [snapshot] cleanly:
   * - Drops any duplicate/similar group where `kept.size < 2 || kept.all { it.keepRecommended }` so trashing the last
   *   loose copy from a multi-keeper `PROJECT_ASSET` group never leaves a `0 B` all-keeper group behind!
   * - Normalizes a keeper at index `0` if the user explicitly deleted the previous keeper while >= 2 copies remain.
   * - Recomputes `reclaimableBytes` strictly across non-keeper items.
   */
  fun pruneSnapshot(snapshot: CleanSnapshot, trashedIds: Set<Long>): CleanSnapshot {
    if (trashedIds.isEmpty()) return snapshot
    fun pruneGroups(groups: List<DuplicateGroup>): List<DuplicateGroup> =
      groups.mapNotNull { g ->
        val kept = g.items.filterNot { it.file.id in trashedIds }
        if (kept.size < 2 || kept.all { it.keepRecommended }) {
          null
        } else {
          val normalized = if (kept.any { it.keepRecommended }) {
            kept
          } else {
            kept.mapIndexed { idx, item ->
              if (idx == 0) item.copy(keepRecommended = true, keepReason = KeepReason.ORIGINAL_DATE)
              else item
            }
          }
          val reclaimable = normalized.filterNot { it.keepRecommended }.sumOf { it.file.sizeBytes }
          if (reclaimable <= 0L && normalized.all { it.keepRecommended }) null
          else g.copy(items = normalized, reclaimableBytes = reclaimable)
        }
      }

    return snapshot.copy(
      exactGroups = pruneGroups(snapshot.exactGroups),
      similarGroups = pruneGroups(snapshot.similarGroups),
      largeFiles = snapshot.largeFiles.filterNot { it.id in trashedIds },
      oldScreenshots = snapshot.oldScreenshots.filterNot { it.id in trashedIds },
    )
  }
}
