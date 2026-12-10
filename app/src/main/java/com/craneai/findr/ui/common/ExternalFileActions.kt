package com.craneai.findr.ui.common

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.craneai.findr.R
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.rethrowIfCancellationOrFatal

/**
 * Search-result & preview-sheet contextual file actions (GitHub #1):
 *  - [openContainingFolder]: opens the file's parent directory in the system Files app (`MIME_TYPE_DIR`),
 *    cleanly falling back to a `resource/folder` chooser if the direct view intent isn't handled.
 *  - [copyFilePath]: copies the human-readable device path to [ClipboardManager] (`ClipData.newPlainText`).
 *  - [openWith]: always launches Android's app chooser (`Intent.createChooser`) with `FLAG_GRANT_READ_URI_PERMISSION`.
 *  - [guardPrivacyBlur]: enforces the hard `LocalPreviewBlur` invariant so blurred/private files can NEVER
 *    copy paths, open folders, or launch external apps until explicitly revealed.
 */
object ExternalFileActions {
  private const val TAG = "ExternalFileActions"
  internal const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
  internal const val FALLBACK_FOLDER_MIME = "resource/folder"

  private fun isSample(file: IndexedFile): Boolean = file.uri.startsWith("fake://")

  /**
   * Hard privacy invariant: if [blur] hides [file], triggers [PreviewBlur.reveal] and returns `false`
   * without invoking [onAllowed]. Callers MUST wrap `Open containing folder`, `Copy file path`, and `Open with…`.
   */
  fun guardPrivacyBlur(blur: PreviewBlur, file: IndexedFile, onAllowed: () -> Unit): Boolean {
    if (blur.hides(file)) {
      blur.reveal(file)
      return false
    }
    onAllowed()
    return true
  }

  /** Primary `ACTION_VIEW` intent targeting the file's parent folder via DocumentsContract (`vnd.android.document/directory`). */
  internal fun buildOpenContainingFolderIntent(file: IndexedFile): Intent {
    val safeDir = sanitizeFolderPath(file.relativePath)
    val folderUri = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:$safeDir")
    return Intent(Intent.ACTION_VIEW)
      .setDataAndType(folderUri, DocumentsContract.Document.MIME_TYPE_DIR)
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }

  /**
   * Direct fallback `ACTION_VIEW` intent (`resource/folder`) for file managers that don't handle `MIME_TYPE_DIR`.
   * Intentionally NOT wrapped in `Intent.createChooser` so 0 handlers genuinely throws `ActivityNotFoundException`
   * (allowing us to return `OpenResult.NO_APP` cleanly), while 2+ handlers still trigger Android's system picker.
   */
  internal fun buildFallbackContainingFolderIntent(file: IndexedFile): Intent {
    val safeDir = sanitizeFolderPath(file.relativePath)
    val folderUri = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:$safeDir")
    return Intent(Intent.ACTION_VIEW)
      .setDataAndType(folderUri, FALLBACK_FOLDER_MIME)
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }

  /** Builds the `Intent.createChooser` intent for `Open with…` with proper MIME type and read URI permission grant. */
  internal fun buildOpenWithChooserIntent(context: Context, file: IndexedFile, atMs: Long? = null): Intent {
    val view = Intent(Intent.ACTION_VIEW)
      .setDataAndType(file.uri.toUri(), file.mimeType ?: "*/*")
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    FileActions.startPosition(file.kind, atMs)?.let { view.putExtra(FileActions.EXTRA_POSITION, it) }
    val title = runCatching { context.getString(R.string.action_open_with) }.getOrNull()
    return Intent.createChooser(view, title)
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }

  /** Clean human-readable device path for `Copy file path` (e.g., `/storage/emulated/0/Documents/Invoices/Q4.pdf`). */
  fun displayPath(context: Context, file: IndexedFile): String {
    val resolved = FileActions.pathOnDisk(context, file)
    if (!resolved.isNullOrBlank()) return resolved
    val root = try {
      Environment.getExternalStorageDirectory().path
    } catch (_: Throwable) {
      "/storage/emulated/0"
    }
    return FileActions.pathFromIndex(root, file.relativePath, file.name)
  }

  /** Opens the file's containing folder in an external file manager, with `resource/folder` chooser fallback. */
  fun openContainingFolder(context: Context, file: IndexedFile): OpenResult {
    if (isSample(file)) return OpenResult.SAMPLE
    if (!LaunchGate.allowNow()) return OpenResult.OPENED
    val primary = buildOpenContainingFolderIntent(file)
    try {
      context.startActivity(primary)
      return OpenResult.OPENED
    } catch (e: ActivityNotFoundException) {
      Log.d(TAG) { "primary MIME_TYPE_DIR folder open unhandled (${e.javaClass.simpleName}); trying fallback chooser" }
    } catch (e: SecurityException) {
      Log.d(TAG) { "primary MIME_TYPE_DIR folder open denied (${e.javaClass.simpleName}); trying fallback chooser" }
    }
    val fallback = buildFallbackContainingFolderIntent(file)
    return try {
      context.startActivity(fallback)
      OpenResult.OPENED
    } catch (e: ActivityNotFoundException) {
      Log.w(TAG, "no file manager app handled folder intent (${e.javaClass.simpleName})")
      OpenResult.NO_APP
    } catch (e: SecurityException) {
      Log.w(TAG, "folder fallback intent denied (${e.javaClass.simpleName})")
      OpenResult.NO_APP
    }
  }

  /** Copies the clean human-readable device path of [file] to the system clipboard as plain text. */
  fun copyFilePath(context: Context, file: IndexedFile): OpenResult {
    if (isSample(file)) return OpenResult.SAMPLE
    return try {
      val path = displayPath(context, file)
      val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return OpenResult.NO_APP
      clipboard.setPrimaryClip(ClipData.newPlainText(file.name, path))
      OpenResult.COPIED
    } catch (t: Throwable) {
      t.rethrowIfCancellationOrFatal()
      Log.w(TAG, "copyFilePath failed (${t.javaClass.simpleName})")
      OpenResult.NO_APP
    }
  }

  /** Launches Android's app chooser (`Open with…`) so the user can pick any installed app for [file]. */
  fun openWith(context: Context, file: IndexedFile, atMs: Long? = null): OpenResult {
    if (isSample(file)) return OpenResult.SAMPLE
    if (!LaunchGate.allowNow()) return OpenResult.OPENED
    val chooser = buildOpenWithChooserIntent(context, file, atMs)
    return try {
      context.startActivity(chooser)
      OpenResult.OPENED
    } catch (e: ActivityNotFoundException) {
      Log.w(TAG, "openWith had no matching app (${e.javaClass.simpleName})")
      OpenResult.NO_APP
    } catch (e: SecurityException) {
      Log.w(TAG, "openWith denied (${e.javaClass.simpleName})")
      OpenResult.NO_APP
    }
  }

  internal fun sanitizeFolderPath(relativePath: String): String {
    val clean = relativePath.replace('\\', '/').trim('/')
    if (clean.isEmpty()) return ""
    val safeSegments = clean.split('/').filter { it.isNotEmpty() && it != "." && it != ".." && !it.contains(':') }
    return safeSegments.joinToString("/")
  }
}
