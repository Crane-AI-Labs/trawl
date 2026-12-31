package com.craneai.findr.ui.common

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.BaseColumns
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.rethrowIfCancellationOrFatal

/** Deduplicated relative parent folders resolved from user-picked documents, plus count of unsupported/cloud files skipped. */
data class PickedFileFoldersResult(
  val folders: List<String>,
  val skippedCount: Int,
)

/**
 * Resolves the device-relative parent folder for files chosen through Android's system document picker
 * (`ActivityResultContracts.OpenMultipleDocuments`), bypassing Android 11+'s `OpenDocumentTree` restriction
 * on root `Download/` and `Documents/` folders.
 *
 * Supported providers:
 *  1. `com.android.externalstorage.documents` (`primary:Download/Invoices/Q4.xlsx`, `primary:Download/Q4.xlsx`, `raw:/storage/emulated/0/...`)
 *  2. `com.android.providers.downloads.documents` (`raw:...`, `msf:<id>`, numeric `<id>` resolved via MediaStore `RELATIVE_PATH`/`_DATA`)
 *  3. `com.android.providers.media.documents` (`document:<id>`, `image:<id>`, `video:<id>`, `audio:<id>` resolved via MediaStore)
 *  4. Local `file://` URIs under primary shared storage
 *
 * Unsupported cloud-only providers (Drive, Dropbox, OneDrive, etc.) and path-traversal inputs (`..`) return `null`.
 */
object FileDocumentFolderResolver {
  private const val TAG = "FileDocFolderResolver"
  private const val AUTHORITY_EXTERNAL_STORAGE = "com.android.externalstorage.documents"
  private const val AUTHORITY_DOWNLOADS = "com.android.providers.downloads.documents"
  private const val AUTHORITY_MEDIA = "com.android.providers.media.documents"
  private val PRIMARY_ROOT_PREFIXES = listOf(
    "/storage/emulated/0/",
    "/sdcard/",
  )

  fun resolveParentFoldersFromPickedFiles(context: Context, uris: List<Uri>): PickedFileFoldersResult {
    if (uris.isEmpty()) return PickedFileFoldersResult(emptyList(), 0)
    val unique = LinkedHashSet<String>()
    var skipped = 0
    for (uri in uris) {
      val folder = relativeParentFolderFromFileDocumentUri(context, uri)
      if (folder != null) {
        unique += folder
      } else {
        skipped++
      }
    }
    return PickedFileFoldersResult(folders = unique.toList(), skippedCount = skipped)
  }

  fun relativeParentFolderFromFileDocumentUri(
    context: Context,
    uri: Uri,
    primaryStorageRoot: String = defaultPrimaryStorageRoot(),
  ): String? {
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme == "file") {
      return relativeParentFromRawPath(uri.path ?: return null, primaryStorageRoot)
    }
    if (scheme != "content") return null

    val authority = uri.authority?.lowercase() ?: return null
    val docId = extractDocumentId(uri)

    return when (authority) {
      AUTHORITY_EXTERNAL_STORAGE -> {
        val id = docId ?: return null
        relativeParentFromExternalStorageDocId(id, primaryStorageRoot)
      }
      AUTHORITY_DOWNLOADS -> {
        val id = docId ?: return null
        relativeParentFromDownloadsDocId(context, id, primaryStorageRoot)
      }
      AUTHORITY_MEDIA -> {
        val id = docId ?: return null
        relativeParentFromMediaDocId(context, id, primaryStorageRoot)
      }
      else -> null
    }
  }

  internal fun extractDocumentId(uri: Uri): String? = try {
    DocumentsContract.getDocumentId(uri)
  } catch (t: Throwable) {
    t.rethrowIfCancellationOrFatal()
    // Fallback for test/non-standard document URIs shaped like `content://<auth>/document/<id>`
    val segments = uri.pathSegments
    val docIdx = segments.indexOf("document")
    if (docIdx >= 0 && docIdx + 1 < segments.size) {
      Uri.decode(segments[docIdx + 1])
    } else {
      Log.d(TAG) { "unrecognized document URI shape (${t.javaClass.simpleName})" }
      null
    }
  }

  /**
   * Pure parser for `com.android.externalstorage.documents` document IDs:
   *  - `primary:Download/Invoices/Q4.xlsx` -> `"Download/Invoices"`
   *  - `primary:Download/Q4.xlsx` -> `"Download"`
   *  - `primary:Documents/Budget.csv` -> `"Documents"`
   *  - `home:Budget.pdf` -> `"Documents"` (Android 10–16 `ExternalStorageProvider` Documents root)
   *  - `home:Invoices/Q4.xlsx` -> `"Documents/Invoices"`
   *  - `raw:/storage/emulated/0/Documents/Work/a.pdf` -> `"Documents/Work"`
   * Rejects non-primary volumes, root files with no parent folder, and any `..` traversal segments.
   */
  internal fun relativeParentFromExternalStorageDocId(
    documentId: String,
    primaryStorageRoot: String = defaultPrimaryStorageRoot(),
  ): String? {
    if (documentId.startsWith("raw:", ignoreCase = true)) {
      return relativeParentFromRawPath(documentId.substring(4), primaryStorageRoot)
    }
    val parts = documentId.split(":", limit = 2)
    if (parts.size != 2) return null
    val root = parts[0]
    val normalized = parts[1].replace('\\', '/').trim('/')
    if (normalized.isEmpty()) return null
    // Reject traversal anywhere in the full path (including filename segment) before stripping filename!
    if (hasUnsafePathSegment(normalized)) return null
    val slash = normalized.lastIndexOf('/')
    return when {
      root.equals("primary", ignoreCase = true) -> {
        if (slash <= 0) null else sanitizeRelativeFolder(normalized.substring(0, slash))
      }
      root.equals("home", ignoreCase = true) -> {
        if (slash <= 0) "Documents" else sanitizeRelativeFolder("Documents/${normalized.substring(0, slash)}")
      }
      isRemovableVolumeId(root) -> {
        if (slash <= 0) null else sanitizeRelativeFolder(normalized.substring(0, slash))
      }
      else -> null
    }
  }

  /**
   * Pure parser for raw filesystem paths under primary shared storage:
   *  - `/storage/emulated/0/Documents/Work/a.pdf` -> `"Documents/Work"`
   *  - `/storage/emulated/0/Download/Q4.xlsx` -> `"Download"`
   * Rejects paths outside primary storage and any `..` / `.` traversal segments.
   */
  internal fun relativeParentFromRawPath(
    rawPath: String,
    primaryStorageRoot: String = defaultPrimaryStorageRoot(),
  ): String? {
    val normalized = rawPath.replace('\\', '/')
    val prefixes = buildList {
      val cleanRoot = primaryStorageRoot.replace('\\', '/').trimEnd('/')
      if (cleanRoot.isNotEmpty()) add("$cleanRoot/")
      addAll(PRIMARY_ROOT_PREFIXES)
    }.distinct()
    val matchedPrefix = prefixes.firstOrNull { normalized.startsWith(it) }
    val rel = if (matchedPrefix != null) {
      normalized.substring(matchedPrefix.length).trim('/')
    } else if (normalized.startsWith("/storage/")) {
      // Removable SD card raw path: `/storage/<volume-id>/<folder>/<file>` (skip `/storage/emulated/` & `/storage/self/`).
      val rest = normalized.removePrefix("/storage/")
      val volSlash = rest.indexOf('/')
      if (volSlash <= 0) return null
      val volId = rest.substring(0, volSlash)
      if (volId.equals("emulated", ignoreCase = true) || volId.equals("self", ignoreCase = true) || !isRemovableVolumeId(volId)) {
        return null
      }
      rest.substring(volSlash + 1).trim('/')
    } else {
      return null
    }
    if (rel.isEmpty() || hasUnsafePathSegment(rel)) return null
    val slash = rel.lastIndexOf('/')
    if (slash <= 0) return null
    return sanitizeRelativeFolder(rel.substring(0, slash))
  }

  internal fun relativeParentFromDownloadsDocId(
    context: Context,
    documentId: String,
    primaryStorageRoot: String = defaultPrimaryStorageRoot(),
  ): String? {
    if (documentId.startsWith("raw:", ignoreCase = true)) {
      return relativeParentFromRawPath(documentId.substring(4), primaryStorageRoot)
    }
    val numericId = when {
      documentId.startsWith("msf:", ignoreCase = true) -> documentId.substring(4).toLongOrNull()
      documentId.startsWith("msd:", ignoreCase = true) -> documentId.substring(4).toLongOrNull()
      else -> documentId.toLongOrNull()
    } ?: return null

    // Try MediaStore.Files first (covers both Downloads and subfolders), then MediaStore.Downloads.
    queryMediaStoreParentFolder(context, MediaStore.Files.getContentUri("external"), numericId, primaryStorageRoot)
      ?.let { return it }
    return queryMediaStoreParentFolder(context, MediaStore.Downloads.EXTERNAL_CONTENT_URI, numericId, primaryStorageRoot)
  }

  internal fun relativeParentFromMediaDocId(
    context: Context,
    documentId: String,
    primaryStorageRoot: String = defaultPrimaryStorageRoot(),
  ): String? {
    val parts = documentId.split(":", limit = 2)
    if (parts.size != 2) return null
    val numericId = parts[1].toLongOrNull() ?: return null
    val collectionUri = when (parts[0].lowercase()) {
      "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
      "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
      "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
      "document" -> MediaStore.Files.getContentUri("external")
      else -> return null
    }
    return queryMediaStoreParentFolder(context, collectionUri, numericId, primaryStorageRoot)
  }

  private fun queryMediaStoreParentFolder(
    context: Context,
    collectionUri: Uri,
    mediaStoreId: Long,
    primaryStorageRoot: String,
  ): String? {
    @Suppress("DEPRECATION")
    val projection = arrayOf(
      MediaStore.MediaColumns.RELATIVE_PATH,
      MediaStore.MediaColumns.DATA,
    )
    return try {
      context.contentResolver.query(
        collectionUri,
        projection,
        "${BaseColumns._ID} = ?",
        arrayOf(mediaStoreId.toString()),
        null,
      )?.use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
        if (relIdx >= 0) {
          val rel = cursor.getString(relIdx)
          sanitizeRelativeFolder(rel)?.let { return@use it }
        }
        @Suppress("DEPRECATION")
        val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
        if (dataIdx >= 0) {
          val data = cursor.getString(dataIdx)
          if (!data.isNullOrBlank()) {
            relativeParentFromRawPath(data, primaryStorageRoot)?.let { return@use it }
          }
        }
        null
      }
    } catch (t: Throwable) {
      t.rethrowIfCancellationOrFatal()
      Log.w(TAG, "MediaStore lookup failed for picked file (${t.javaClass.simpleName})")
      null
    }
  }

  /**
   * Validates and normalizes a device-relative folder path (`"Download/Invoices/"` -> `"Download/Invoices"`).
   * Rejects blank strings, path traversal (`..`, `.`), NUL/control characters, and embedded colons.
   */
  internal fun sanitizeRelativeFolder(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val normalized = raw.replace('\\', '/').trim('/')
    if (normalized.isEmpty()) return null
    if (hasUnsafePathSegment(normalized)) return null
    return normalized
  }

  private fun hasUnsafePathSegment(path: String): Boolean {
    if (path.any { it.code < 0x20 || it == ':' }) return true
    val segments = path.split('/')
    return segments.any { seg -> seg.isEmpty() || seg == "." || seg == ".." }
  }

  private fun defaultPrimaryStorageRoot(): String = try {
    Environment.getExternalStorageDirectory().path
  } catch (_: Throwable) {
    "/storage/emulated/0"
  }
}

/** Top-level entry point matching [relativeFolderFromDocumentId]. */
fun relativeParentFolderFromFileDocumentUri(context: Context, uri: Uri): String? =
  FileDocumentFolderResolver.relativeParentFolderFromFileDocumentUri(context, uri)
