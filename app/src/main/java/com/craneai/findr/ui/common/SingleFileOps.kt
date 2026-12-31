package com.craneai.findr.ui.common

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import com.craneai.findr.clean.CleanPathResolver
import com.craneai.findr.clean.OrganizeEngine
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.rethrowIfCancellationOrFatal
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Result of moving a single file to a user-chosen destination folder. */
sealed interface SingleMoveResult {
  data class Moved(val newRelativePath: String, val newName: String, val newUri: String?) : SingleMoveResult
  data class Failed(val reason: String) : SingleMoveResult
}

/**
 * Safe single-file operations (resolve on internal/SD volumes, collision-safe move across internal storage
 * and removable SD cards) used by the in-app media/photo/document preview sheets and `⋮` file actions.
 */
object SingleFileOps {
  private const val TAG = "SingleFileOps"

  /**
   * Resolves [file] to a readable on-disk [File], checking primary storage first and falling back to
   * MediaStore's `_DATA` column so files on removable SD cards (`/storage/XXXX-XXXX/...`) also resolve.
   */
  fun resolveAbsoluteFile(
    context: Context,
    file: IndexedFile,
    storageRoot: File = OrganizeEngine.defaultStorageRoot(),
  ): File? {
    val primary = CleanPathResolver.resolveDiskFile(file, storageRoot)
    if (primary.isFile && primary.canRead()) return primary
    if (file.uri.startsWith("content://", ignoreCase = true)) {
      @Suppress("DEPRECATION")
      val path = runCatching {
        context.contentResolver.query(
          file.uri.toUri(),
          arrayOf(MediaStore.MediaColumns.DATA),
          null,
          null,
          null,
        )?.use { cur ->
          if (cur.moveToFirst()) cur.getString(0) else null
        }
      }.getOrNull()
      if (!path.isNullOrBlank()) {
        val candidate = File(path)
        if (candidate.isFile && candidate.canRead()) return candidate
      }
    }
    return null
  }

  /**
   * Resolves a SAF `OpenDocumentTree` URI (`com.android.externalstorage.documents`) to its local filesystem
   * destination directory and relative folder string (supporting both `primary:`, `home:`, and SD card UUIDs).
   */
  internal fun resolveDestinationDir(
    treeDocumentId: String,
    primaryStorageRoot: File = OrganizeEngine.defaultStorageRoot(),
  ): Pair<File, String>? {
    val rel = relativeFolderFromDocumentId(treeDocumentId) ?: return null
    val parts = treeDocumentId.split(":", limit = 2)
    if (parts.size != 2) return null
    val volume = parts[0].trim()
    val dir = when {
      volume.equals("primary", ignoreCase = true) -> File(primaryStorageRoot, rel)
      volume.equals("home", ignoreCase = true) -> File(primaryStorageRoot, rel)
      isRemovableVolumeId(volume) -> File("/storage/$volume", rel)
      else -> return null
    }
    return dir to rel
  }

  /** Returns a collision-free file in [destDir] (e.g. `photo.jpg`, `photo (1).jpg`, `photo (2).jpg`). */
  internal fun uniqueTargetFile(destDir: File, desiredName: String): File {
    val direct = File(destDir, desiredName)
    if (!direct.exists()) return direct
    val dot = desiredName.lastIndexOf('.')
    val stem = if (dot > 0) desiredName.substring(0, dot) else desiredName
    val ext = if (dot > 0) desiredName.substring(dot) else ""
    for (n in 1..999) {
      val candidate = File(destDir, "$stem ($n)$ext")
      if (!candidate.exists()) return candidate
    }
    return File(destDir, "${stem}_${System.currentTimeMillis()}$ext")
  }

  /**
   * Moves [file] into the folder selected via [destTreeUri] without ever overwriting an existing file.
   * Tries direct atomic rename first (instant on same volume), then verified copy+delete (cross-volume),
   * and finally SAF `DocumentsContract.createDocument` when POSIX write to a removable SD card is blocked.
   */
  fun moveFileToTree(
    context: Context,
    file: IndexedFile,
    destTreeUri: Uri,
    primaryStorageRoot: File = OrganizeEngine.defaultStorageRoot(),
  ): SingleMoveResult {
    if (file.uri.startsWith("fake://")) return SingleMoveResult.Failed("sample")
    if (!isExternalStorageAuthority(destTreeUri.authority)) {
      return SingleMoveResult.Failed("unsupported_provider")
    }
    val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(destTreeUri) }.getOrNull()
      ?: return SingleMoveResult.Failed("invalid_tree")
    val (destDir, destRel) = resolveDestinationDir(treeDocId, primaryStorageRoot)
      ?: return SingleMoveResult.Failed("invalid_folder")

    val srcDisk = resolveAbsoluteFile(context, file, primaryStorageRoot)
    if (srcDisk != null) {
      val srcParent = runCatching { srcDisk.parentFile?.canonicalFile }.getOrNull()
      val dstCanon = runCatching { destDir.canonicalFile }.getOrNull()
      if (srcParent != null && dstCanon != null && srcParent == dstCanon) {
        return SingleMoveResult.Moved(destRel, srcDisk.name, file.uri)
      }
    }

    // Path 1: Direct filesystem move (fastest with MANAGE_EXTERNAL_STORAGE, works on internal & mounted SD cards).
    if (srcDisk != null && (destDir.isDirectory || destDir.mkdirs()) && destDir.canWrite()) {
      val target = uniqueTargetFile(destDir, file.name)
      try {
        val moved = if (srcDisk.renameTo(target)) {
          true
        } else {
          copyFileVerified(srcDisk, target) && srcDisk.delete()
        }
        if (moved && target.isFile) {
          runCatching {
            MediaScannerConnection.scanFile(context, arrayOf(srcDisk.absolutePath, target.absolutePath), null, null)
          }
          return SingleMoveResult.Moved(destRel, target.name, Uri.fromFile(target).toString())
        }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        Log.w(TAG, "direct move failed (${t.javaClass.simpleName}); trying SAF fallback")
        runCatching { if (target.exists() && srcDisk.exists()) target.delete() }
      }
    }

    // Path 2: SAF createDocument + verified stream copy + source delete (handles restricted SD card mounts).
    return try {
      val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(destTreeUri, treeDocId)
      val mime = file.mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
      val createdUri = DocumentsContract.createDocument(context.contentResolver, parentDocUri, mime, file.name)
        ?: return SingleMoveResult.Failed("create_failed")
      val copiedBytes = copySourceToSafUri(context, srcDisk, file, createdUri)
      if (copiedBytes < 0L || (file.sizeBytes > 0L && copiedBytes != file.sizeBytes)) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, createdUri) }
        return SingleMoveResult.Failed("copy_incomplete")
      }
      val removedSource = deleteSourceAfterCopy(context, srcDisk, file)
      if (!removedSource) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, createdUri) }
        return SingleMoveResult.Failed("source_delete_failed")
      }
      if (srcDisk != null) {
        runCatching { MediaScannerConnection.scanFile(context, arrayOf(srcDisk.absolutePath), null, null) }
      }
      SingleMoveResult.Moved(destRel, file.name, createdUri.toString())
    } catch (t: Throwable) {
      t.rethrowIfCancellationOrFatal()
      Log.w(TAG, "SAF move failed (${t.javaClass.simpleName})")
      SingleMoveResult.Failed(t.javaClass.simpleName)
    }
  }

  private fun copyFileVerified(src: File, dst: File): Boolean {
    val expected = src.length()
    FileInputStream(src).use { input ->
      FileOutputStream(dst).use { output ->
        input.copyTo(output, bufferSize = 64 * 1024)
        output.fd.sync()
      }
    }
    return dst.isFile && dst.length() == expected
  }

  private fun copySourceToSafUri(context: Context, srcDisk: File?, file: IndexedFile, dstUri: Uri): Long {
    val input = when {
      srcDisk != null && srcDisk.canRead() -> FileInputStream(srcDisk)
      file.uri.startsWith("content://", ignoreCase = true) -> context.contentResolver.openInputStream(file.uri.toUri())
      else -> null
    } ?: return -1L
    var total = 0L
    input.use { ins ->
      val out = context.contentResolver.openOutputStream(dstUri) ?: return -1L
      out.use { outs ->
        val buf = ByteArray(64 * 1024)
        while (true) {
          val n = ins.read(buf)
          if (n < 0) break
          outs.write(buf, 0, n)
          total += n
        }
        outs.flush()
      }
    }
    return total
  }

  private fun deleteSourceAfterCopy(context: Context, srcDisk: File?, file: IndexedFile): Boolean {
    if (srcDisk != null && srcDisk.exists() && srcDisk.delete()) return true
    if (file.uri.startsWith("content://", ignoreCase = true)) {
      val rows = runCatching { context.contentResolver.delete(file.uri.toUri(), null, null) }.getOrDefault(0)
      if (rows > 0) return true
    }
    return srcDisk != null && !srcDisk.exists()
  }
}
