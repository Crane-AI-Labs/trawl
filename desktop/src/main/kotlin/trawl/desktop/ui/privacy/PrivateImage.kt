package trawl.desktop.ui.privacy

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.craneai.findr.core.IndexedFile
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import trawl.desktop.privacy.LocalPreviewBlur
import trawl.desktop.privacy.PrivateThumbnails

/**
 * A picture for the grid or the preview pane that is blurred when [LocalPreviewBlur] says so. Use it where `Thumbnails.load` was called.
 *
 * The bitmap holder is keyed on whether the picture is hidden, so the moment a picture is covered the sharp bitmap is gone from
 * this composable (a stale one is never drawn while the blurred one loads), and a blurred picture is decoded through
 * [PrivateThumbnails], which keeps only the blurred pixels.
 *
 * Uses [PrivateThumbnails.loadSuspend] (LIFO cancellable queue): scrolling rapidly past thousands of photos cancels queued
 * decodes immediately without touching disk and decodes currently visible tiles first, with zero per-tile Crossfade animation churn.
 */
@Composable
fun PrivateImage(
  row: IndexedFile,
  file: File,
  side: Int,
  modifier: Modifier = Modifier,
  contentScale: ContentScale = ContentScale.Crop,
  contentDescription: String? = null,
  placeholder: @Composable () -> Unit = {},
) {
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(row)
  val mod = row.modifiedMillis
  // Start from the picture if it is already decoded (a tile scrolling back into view must not flash empty), else from the placeholder.
  var bitmap by remember(row.id, file.path, hidden, side, mod) {
    mutableStateOf(PrivateThumbnails.peek(file, side, blurred = hidden, modifiedMillis = mod))
  }
  LaunchedEffect(row.id, file.path, hidden, side, mod) {
    if (hidden) blur.blurShown()
    if (bitmap == null) {
      val loaded = runCatching { PrivateThumbnails.loadSuspend(file, side, blurred = hidden, modifiedMillis = mod) }.getOrNull()
      currentCoroutineContext().ensureActive()
      bitmap = loaded
    }
  }
  val shown = bitmap
  key(row.id, hidden) {
    Box(modifier) {
      if (shown != null) Image(shown, contentDescription, Modifier.fillMaxSize(), contentScale = contentScale) else placeholder()
    }
  }
}

/**
 * Runs an action that hands a file to something outside Trawl (open, copy a path) now, or after the "leave" dialog when the file is sensitive.
 * Use it as `leave(file.id) { c.open(file) }`; with no privacy UI around (a test) it just runs the action.
 */
@Composable
fun rememberLeave(): (Long, () -> Unit) -> Unit {
  val ui = LocalPrivacyUi.current
  return { id, action -> if (ui == null) action() else ui.leave(listOf(id), action) }
}

/** Gives a screen's rows and preview the blur [ui] built for them. */
@Composable
fun WithPrivacy(ui: PrivacyUi, packInstalled: Boolean, content: @Composable () -> Unit) {
  val blur = ui.rememberBlur(packInstalled)
  CompositionLocalProvider(LocalPreviewBlur provides blur, LocalPrivacyUi provides ui) { content() }
}
