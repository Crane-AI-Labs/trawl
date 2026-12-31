package com.craneai.findr.ui.clean

import android.app.ActivityManager
import android.content.Context
import android.widget.Toast
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.craneai.findr.R
import com.craneai.findr.clean.CleanPathResolver
import com.craneai.findr.clean.OrganizeEngine
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.ExternalFileActions
import com.craneai.findr.ui.common.FileActions
import com.craneai.findr.ui.common.FileThumbnail
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.OpenResult
import com.craneai.findr.ui.common.SingleFileOps
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatShortDate
import com.craneai.findr.ui.search.MomentPlayerSheet
import com.craneai.findr.ui.search.StructuredPreview
import com.craneai.findr.ui.search.StructuredPreviewSheet
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunType
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Universal in-app file preview sheet used EVERYWHERE inside Clean (Exact Duplicates, Similar Photos,
 * Large Files, Old Screenshots) and Organize (Proposed Folders).
 *
 * - Structured docs/code/CSV/JSON/Excel -> routes to [StructuredPreviewSheet].
 * - Video / Audio -> routes to [MomentPlayerSheet] (in-app seekable player).
 * - Photos / Screenshots / PDFs / other files -> renders crisp high-res in-app photo/PDF preview sheet
 *   with file metadata, Open-in-app, and Share actions.
 * - Strictly honors [LocalPreviewBlur]: blurred private photos require tap-to-reveal before pixels load!
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CleanFilePreviewSheet(
  file: IndexedFile,
  onOpenExternal: (IndexedFile) -> Unit,
  onShare: (IndexedFile) -> Unit,
  onDismiss: () -> Unit,
  onCopy: ((IndexedFile) -> Unit)? = null,
  onEditText: ((IndexedFile) -> Unit)? = null,
  onMove: ((IndexedFile) -> Unit)? = null,
  onTrash: ((IndexedFile) -> Unit)? = null,
) {
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(file)
  val isSample = file.uri.startsWith("fake://")

  if (!isSample && StructuredPreview.kindOf(file.name) != null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    StructuredPreviewSheet(
      file = file,
      hidden = hidden,
      onOpenExternal = { onDismiss(); onOpenExternal(file) },
      onShare = { onDismiss(); onShare(file) },
      onCopy = { scope.launch { FileActions.copyAsync(context, file); onDismiss() } },
      onReveal = { blur.reveal(file) },
      onDismiss = onDismiss,
      onOpenContainingFolder = {
        when (ExternalFileActions.openContainingFolder(context, file)) {
          OpenResult.OPENED -> onDismiss()
          OpenResult.NO_APP -> Toast.makeText(context, R.string.snack_no_folder_app, Toast.LENGTH_SHORT).show()
          OpenResult.SAMPLE -> Toast.makeText(context, R.string.snack_sample, Toast.LENGTH_SHORT).show()
          OpenResult.COPIED -> {}
        }
      },
      onCopyFilePath = {
        val msg = when (ExternalFileActions.copyFilePath(context, file)) {
          OpenResult.COPIED -> R.string.snack_path_copied
          OpenResult.SAMPLE -> R.string.snack_sample
          else -> R.string.snack_no_app
        }
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
      },
      onOpenWith = {
        when (ExternalFileActions.openWith(context, file)) {
          OpenResult.OPENED -> onDismiss()
          OpenResult.NO_APP -> Toast.makeText(context, R.string.snack_no_app, Toast.LENGTH_SHORT).show()
          OpenResult.SAMPLE -> Toast.makeText(context, R.string.snack_sample, Toast.LENGTH_SHORT).show()
          OpenResult.COPIED -> {}
        }
      },
    )
    return
  }

  if (!isSample && (file.kind == FileKind.VIDEO || file.kind == FileKind.AUDIO)) {
    MomentPlayerSheet(
      file = file,
      momentMs = 0L,
      hidden = hidden,
      onOpenExternal = { _ -> onDismiss(); onOpenExternal(file) },
      onShare = { onDismiss(); onShare(file) },
      onReveal = { blur.reveal(file) },
      onDismiss = onDismiss,
    )
    return
  }

  val t = LocalSunlight.current
  val context = LocalContext.current
  var previewBitmap by remember(file.id, hidden) { mutableStateOf<Bitmap?>(null) }
  var loading by remember(file.id, hidden) { mutableStateOf(!hidden && !isSample) }
  var actionFeedback by remember(file.id, hidden) { mutableStateOf<String?>(null) }

  LaunchedEffect(file.id, hidden) {
    if (hidden || isSample) {
      previewBitmap = null
      loading = false
      return@LaunchedEffect
    }
    loading = true
    previewBitmap = try {
      withContext(Dispatchers.IO) { decodePreviewBitmap(context, file) }
    } catch (c: CancellationException) {
      throw c
    } catch (_: Throwable) {
      null
    }
    loading = false
  }

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    containerColor = MaterialTheme.colorScheme.background,
    tonalElevation = 0.dp,
  ) {
    Column(
      Modifier
        .fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .navigationBarsPadding()
        .padding(horizontal = Sun.Gutter, vertical = Sun.S8)
        .testTag("clean-file-preview-sheet"),
      verticalArrangement = Arrangement.spacedBy(Sun.S12),
    ) {
      // Header with filename + close
      Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = file.name,
            style = SunType.Label,
            color = t.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          val subtitleText = if (hidden) {
            stringResource(if (blur.checking(file)) R.string.preview_checking_words else R.string.preview_hidden_words)
          } else {
            val folder = file.relativePath.trimEnd('/').ifEmpty { stringResource(R.string.organize_storage_label) }
            val w = file.width
            val h = file.height
            val dims = if (w != null && h != null && w > 0 && h > 0) " · ${w}×${h}" else ""
            val dateText = formatShortDate(if (file.dateMillis > 0L) file.dateMillis else file.modifiedMillis)
            val dateSuffix = if (dateText.isNotEmpty()) " · $dateText" else ""
            "$folder · ${formatBytes(file.sizeBytes)}$dims$dateSuffix"
          }
          Text(
            text = subtitleText,
            style = SunType.Caption,
            color = t.ink2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("clean-preview-meta"),
          )
        }
        IconButton(
          onClick = onDismiss,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("clean-preview-close-btn"),
        ) {
          Icon(
            Icons.Outlined.Close,
            contentDescription = stringResource(R.string.clean_preview_close),
            tint = t.ink,
          )
        }
      }

      // Visual preview pane (strictly honoring Privacy Blur!)
      val frameShape = RoundedCornerShape(16.dp)
      Box(
        Modifier
          .fillMaxWidth()
          .heightIn(min = 200.dp, max = 380.dp)
          .clip(frameShape)
          .background(t.paper2)
          .border(1.dp, t.line, frameShape),
        contentAlignment = Alignment.Center,
      ) {
        when {
          hidden -> {
            Column(
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(10.dp),
              modifier = Modifier.padding(Sun.S16).testTag("clean-preview-private-shield"),
            ) {
              Icon(
                Icons.Outlined.VisibilityOff,
                contentDescription = null,
                tint = t.ink2,
                modifier = Modifier.size(32.dp),
              )
              Text(
                text = stringResource(R.string.clean_preview_private_title),
                style = SunType.Label,
                color = t.ink,
              )
              Button(
                onClick = { blur.reveal(file) },
                colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
                modifier = Modifier.testTag("clean-preview-reveal-btn"),
              ) {
                Icon(Icons.Outlined.Visibility, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.clean_preview_private_reveal), style = SunType.Label)
              }
            }
          }

          loading -> {
            CircularProgressIndicator(color = t.ink, strokeWidth = 2.5.dp)
          }

          previewBitmap != null -> {
            previewBitmap?.let { bmp ->
              var zoomScale by remember(file.id) { mutableFloatStateOf(1f) }
              var panOffset by remember(file.id) { mutableStateOf(Offset.Zero) }
              Box(
                Modifier
                  .fillMaxSize()
                  .pointerInput(file.id) {
                    detectTapGestures(
                      onDoubleTap = {
                        if (zoomScale > 1.1f) {
                          zoomScale = 1f
                          panOffset = Offset.Zero
                        } else {
                          zoomScale = 2.5f
                        }
                      },
                    )
                  }
                  .pointerInput(file.id) {
                    detectTransformGestures { _, pan, zoom, _ ->
                      val nextScale = (zoomScale * zoom).coerceIn(1f, 4f)
                      zoomScale = nextScale
                      panOffset = if (nextScale <= 1.05f) Offset.Zero else panOffset + pan
                    }
                  },
                contentAlignment = Alignment.Center,
              ) {
                Image(
                  bitmap = bmp.asImageBitmap(),
                  contentDescription = file.name,
                  contentScale = ContentScale.Fit,
                  modifier = Modifier
                    .fillMaxSize()
                    .padding(Sun.S8)
                    .graphicsLayer(
                      scaleX = zoomScale,
                      scaleY = zoomScale,
                      translationX = panOffset.x,
                      translationY = panOffset.y,
                    ),
                )
              }
            }
          }

          else -> {
            Column(
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(10.dp),
              modifier = Modifier.padding(Sun.S16),
            ) {
              FileThumbnail(
                file = file,
                modifier = Modifier.size(88.dp).clip(RoundedCornerShape(14.dp)),
                iconSize = 36.dp,
              )
              if (!isSample) {
                Text(
                  text = stringResource(R.string.clean_preview_unavailable),
                  style = SunType.Caption,
                  color = t.ink2,
                )
              }
            }
          }
        }
      }

      // Action buttons — gated behind Privacy Blur reveal so blurred photos can NEVER leak to Gallery/Share/Clipboard!
      if (!hidden) {
        FlowRow(
          Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(Sun.S8),
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          Button(
            onClick = { onDismiss(); onOpenExternal(file) },
            colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.heightIn(min = 48.dp).testTag("clean-preview-open-btn"),
          ) {
            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.clean_preview_open_external), style = SunType.Label)
          }
          OutlinedButton(
            onClick = { onDismiss(); onShare(file) },
            border = BorderStroke(1.dp, t.line),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.heightIn(min = 48.dp).testTag("clean-preview-share-btn"),
          ) {
            Icon(Icons.Outlined.Share, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.clean_preview_share), style = SunType.Label, color = t.ink)
          }
          if (onCopy != null) {
            OutlinedButton(
              onClick = { onDismiss(); onCopy(file) },
              border = BorderStroke(1.dp, t.line),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.heightIn(min = 48.dp).testTag("clean-preview-copy-btn"),
            ) {
              Icon(Icons.Outlined.ContentCopy, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(6.dp))
              Text(stringResource(R.string.action_copy), style = SunType.Label, color = t.ink)
            }
          }
          if (onEditText != null) {
            OutlinedButton(
              onClick = { onDismiss(); onEditText(file) },
              border = BorderStroke(1.dp, t.line),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.heightIn(min = 48.dp).testTag("clean-preview-edit-text-btn"),
            ) {
              Icon(Icons.Outlined.EditNote, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(6.dp))
              Text(stringResource(R.string.action_edit_text), style = SunType.Label, color = t.ink)
            }
          }
          if (onMove != null) {
            OutlinedButton(
              onClick = { onDismiss(); onMove(file) },
              border = BorderStroke(1.dp, t.line),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.heightIn(min = 48.dp).testTag("clean-preview-move-btn"),
            ) {
              Icon(Icons.AutoMirrored.Outlined.DriveFileMove, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(6.dp))
              Text(stringResource(R.string.action_move), style = SunType.Label, color = t.ink)
            }
          }
          if (onTrash != null) {
            OutlinedButton(
              onClick = { onDismiss(); onTrash(file) },
              border = BorderStroke(1.dp, t.line),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.heightIn(min = 48.dp).testTag("clean-preview-trash-btn"),
            ) {
              Icon(Icons.Outlined.DeleteOutline, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(6.dp))
              Text(stringResource(R.string.action_delete_trash), style = SunType.Label, color = t.ink)
            }
          }
          OutlinedButton(
            onClick = {
              ExternalFileActions.guardPrivacyBlur(blur, file) {
                when (ExternalFileActions.openContainingFolder(context, file)) {
                  OpenResult.OPENED -> onDismiss()
                  OpenResult.NO_APP -> actionFeedback = context.getString(R.string.snack_no_folder_app)
                  OpenResult.SAMPLE -> actionFeedback = context.getString(R.string.snack_sample)
                  OpenResult.COPIED -> {}
                }
              }
            },
            border = BorderStroke(1.dp, t.line),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.heightIn(min = 48.dp).testTag("clean-preview-open-folder-btn"),
          ) {
            Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.action_open_containing_folder), style = SunType.Label, color = t.ink)
          }
          OutlinedButton(
            onClick = {
              ExternalFileActions.guardPrivacyBlur(blur, file) {
                actionFeedback = when (ExternalFileActions.copyFilePath(context, file)) {
                  OpenResult.COPIED -> context.getString(R.string.snack_path_copied)
                  OpenResult.SAMPLE -> context.getString(R.string.snack_sample)
                  else -> context.getString(R.string.snack_no_app)
                }
              }
            },
            border = BorderStroke(1.dp, t.line),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.heightIn(min = 48.dp).testTag("clean-preview-copy-path-btn"),
          ) {
            Icon(Icons.Outlined.Link, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.action_copy_file_path), style = SunType.Label, color = t.ink)
          }
          OutlinedButton(
            onClick = {
              ExternalFileActions.guardPrivacyBlur(blur, file) {
                when (ExternalFileActions.openWith(context, file)) {
                  OpenResult.OPENED -> onDismiss()
                  OpenResult.NO_APP -> actionFeedback = context.getString(R.string.snack_no_app)
                  OpenResult.SAMPLE -> actionFeedback = context.getString(R.string.snack_sample)
                  OpenResult.COPIED -> {}
                }
              }
            },
            border = BorderStroke(1.dp, t.line),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.heightIn(min = 48.dp).testTag("clean-preview-open-with-btn"),
          ) {
            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.action_open_with), style = SunType.Label, color = t.ink)
          }
        }
        actionFeedback?.let { msg ->
          Text(
            text = msg,
            style = SunType.Caption,
            color = t.ink2,
            modifier = Modifier.testTag("clean-preview-action-feedback"),
          )
        }
      }
      Spacer(Modifier.height(Sun.S8))
    }
  }
}

private const val MAX_PREVIEW_DIM = 1440
private const val LOW_RAM_PREVIEW_DIM = 960
private const val LOW_RAM_THRESHOLD_BYTES = 3L * 1024L * 1024L * 1024L

internal fun previewMaxDim(context: Context): Int {
  if (com.craneai.findr.BuildConfig.EDITION_GO) return LOW_RAM_PREVIEW_DIM
  val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return MAX_PREVIEW_DIM
  if (am.isLowRamDevice) return LOW_RAM_PREVIEW_DIM
  val info = ActivityManager.MemoryInfo()
  am.getMemoryInfo(info)
  return if (info.totalMem in 1L..LOW_RAM_THRESHOLD_BYTES) LOW_RAM_PREVIEW_DIM else MAX_PREVIEW_DIM
}

private fun decodePreviewBitmap(context: Context, file: IndexedFile): Bitmap? {
  val maxDim = previewMaxDim(context)
  return when (file.kind) {
    FileKind.IMAGE, FileKind.SCREENSHOT -> decodeImageBitmap(context, file, maxDim = maxDim)
    FileKind.PDF -> decodePdfFirstPage(context, file, maxDim = maxDim)
    else -> null
  }
}

internal fun decodeImageBitmap(context: Context, file: IndexedFile, maxDim: Int = MAX_PREVIEW_DIM): Bitmap? {
  val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
  val disk = SingleFileOps.resolveAbsoluteFile(context, file, OrganizeEngine.defaultStorageRoot())
    ?: CleanPathResolver.resolveDiskFile(file, OrganizeEngine.defaultStorageRoot())
  val useDisk = disk.isFile && disk.canRead()
  if (useDisk) {
    BitmapFactory.decodeFile(disk.absolutePath, bounds)
  } else if (file.uri.startsWith("content://")) {
    context.contentResolver.openInputStream(file.uri.toUri())?.use { BitmapFactory.decodeStream(it, null, bounds) }
  } else {
    return null
  }
  if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
  var sample = 1
  while (bounds.outWidth / (sample * 2) >= maxDim || bounds.outHeight / (sample * 2) >= maxDim) {
    sample *= 2
  }
  val opts = BitmapFactory.Options().apply {
    inSampleSize = sample
    inPreferredConfig = Bitmap.Config.RGB_565
  }
  val decoded = if (useDisk) {
    BitmapFactory.decodeFile(disk.absolutePath, opts)
  } else {
    context.contentResolver.openInputStream(file.uri.toUri())?.use { BitmapFactory.decodeStream(it, null, opts) }
  } ?: return null

  val orientation = readExifOrientation(context, file, disk, useDisk)
  return applyExifOrientation(decoded, orientation)
}

private fun readExifOrientation(context: Context, file: IndexedFile, disk: File, useDisk: Boolean): Int =
  runCatching {
    val exif = if (useDisk) {
      ExifInterface(disk.absolutePath)
    } else if (file.uri.startsWith("content://", ignoreCase = true)) {
      context.contentResolver.openInputStream(file.uri.toUri())?.use { ExifInterface(it) }
    } else {
      null
    }
    exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
      ?: ExifInterface.ORIENTATION_NORMAL
  }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

/** Applies EXIF rotation/flip to [bitmap] so portrait S24 camera photos never render sideways. */
internal fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
  val matrix = Matrix()
  when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
    ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
      matrix.setRotate(180f)
      matrix.postScale(-1f, 1f)
    }
    ExifInterface.ORIENTATION_TRANSPOSE -> {
      matrix.setRotate(90f)
      matrix.postScale(-1f, 1f)
    }
    ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
    ExifInterface.ORIENTATION_TRANSVERSE -> {
      matrix.setRotate(-90f)
      matrix.postScale(-1f, 1f)
    }
    ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
    else -> return bitmap
  }
  return try {
    val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (rotated !== bitmap) bitmap.recycle()
    rotated
  } catch (_: OutOfMemoryError) {
    bitmap
  }
}

private fun decodePdfFirstPage(context: Context, file: IndexedFile, maxDim: Int = MAX_PREVIEW_DIM): Bitmap? {
  val pfd: ParcelFileDescriptor = openPfd(context, file) ?: return null
  return pfd.use { fd ->
    PdfRenderer(fd).use { renderer ->
      if (renderer.pageCount <= 0) return@use null
      renderer.openPage(0).use { page ->
        val scale = (maxDim.toFloat() / maxOf(page.width, page.height).coerceAtLeast(1)).coerceIn(0.5f, 2.0f)
        val w = (page.width * scale).toInt().coerceIn(240, maxDim)
        val h = (page.height * scale).toInt().coerceIn(240, maxDim)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(AndroidColor.WHITE)
        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        bmp
      }
    }
  }
}

private fun openPfd(context: Context, file: IndexedFile): ParcelFileDescriptor? {
  val disk: File = SingleFileOps.resolveAbsoluteFile(context, file, OrganizeEngine.defaultStorageRoot())
    ?: CleanPathResolver.resolveDiskFile(file, OrganizeEngine.defaultStorageRoot())
  if (disk.isFile && disk.canRead()) {
    return runCatching { ParcelFileDescriptor.open(disk, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
  }
  if (file.uri.startsWith("content://")) {
    return runCatching { context.contentResolver.openFileDescriptor(file.uri.toUri(), "r") }.getOrNull()
  }
  return null
}
