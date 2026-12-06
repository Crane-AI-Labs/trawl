package com.craneai.findr.ui.clean

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.craneai.findr.R
import com.craneai.findr.clean.CleanGroupItem
import com.craneai.findr.clean.DuplicateGroup
import com.craneai.findr.clean.KeepReason
import com.craneai.findr.core.BuildFlags
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.FileThumbnail
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunType
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pure, unit-testable selection transition logic for the 50/50 Sliding Split Loupe. */
internal object SplitCompareDecisions {
  data class Delta(
    val addToTrash: Set<Long>,
    val removeFromTrash: Set<Long>,
  )

  fun isProtectedProjectAsset(item: CleanGroupItem): Boolean =
    item.keepRecommended && item.keepReason == KeepReason.PROJECT_ASSET

  /**
   * "Keep Top": keeps [topItem] out of Trash and marks [bottomItem] for Trash (unless [bottomItem] is
   * protected as [KeepReason.PROJECT_ASSET] by `DuplicateSafetyGuard`).
   */
  fun keepTop(topItem: CleanGroupItem, bottomItem: CleanGroupItem): Delta {
    val trash = if (isProtectedProjectAsset(bottomItem)) emptySet() else setOf(bottomItem.file.id)
    return Delta(addToTrash = trash, removeFromTrash = setOf(topItem.file.id))
  }

  /**
   * "Keep Bottom": keeps [bottomItem] out of Trash and marks [topItem] for Trash ONLY when [topItem] is NOT
   * protected as [KeepReason.PROJECT_ASSET] by `DuplicateSafetyGuard`.
   */
  fun keepBottom(topItem: CleanGroupItem, bottomItem: CleanGroupItem): Delta {
    val trash = if (isProtectedProjectAsset(topItem)) emptySet() else setOf(topItem.file.id)
    return Delta(addToTrash = trash, removeFromTrash = setOf(bottomItem.file.id))
  }

  /** Clamps pan offset inside visible pane bounds for a given [scale] so zoomed photos never fly off-screen. */
  fun clampOffset(offset: Offset, scale: Float, size: IntSize): Offset {
    if (scale <= 1f || size.width <= 0 || size.height <= 0) return Offset.Zero
    val maxX = ((scale - 1f) * size.width) / 2f
    val maxY = ((scale - 1f) * size.height) / 2f
    return Offset(
      x = offset.x.coerceIn(-maxX, maxX),
      y = offset.y.coerceIn(-maxY, maxY),
    )
  }
}

private val LOUPE_BG = Color(0xFF0E0D0A)
private val LOUPE_SURFACE = Color(0xFF1A1814)
private val LOUPE_SUN_GOLD = Color(0xFFFFD400)
private val LOUPE_ON_GOLD = Color(0xFF111111)
private val LOUPE_TRASH_RED = Color(0xFF9B1C14)
private val LOUPE_SCRIM = Color(0xB811100C)

/**
 * Full-Screen 50/50 Sliding Split Loupe ("Original on top, sliding duplicates below"):
 * - Top 50%: Anchored KEEP / Original photo.
 * - Bottom 50%: Smooth `HorizontalPager` sliding across every extra copy in [group].
 * - Shared synchronized pinch-to-zoom (`1x..5x`) + pan + double-tap (`1x <-> 2.5x`) applied to BOTH panes
 *   simultaneously so users can inspect focus sharpness and blink differences pixel-for-pixel.
 * - Bounded EXIF-upright decode (`<= 1440px` Full, `<= 960px` Android Go), recycling cleanly on dispose.
 * - Strictly enforces [LocalPreviewBlur]: private photos require tap-to-reveal before decoding/showing pixels.
 */
@Composable
fun CleanSplitCompareSheet(
  group: DuplicateGroup,
  initialBottomFileId: Long?,
  selectedIds: Set<Long>,
  onApplyDecision: (addToTrash: Set<Long>, removeFromTrash: Set<Long>) -> Unit,
  onDismiss: () -> Unit,
) {
  val topItem = remember(group.id, group.items) {
    group.items.firstOrNull { it.keepRecommended } ?: group.items.firstOrNull()
  }
  val bottomCandidates = remember(group.id, group.items, topItem) {
    if (topItem == null) emptyList() else group.items.filter { it.file.id != topItem.file.id }
  }
  if (topItem == null || bottomCandidates.isEmpty()) {
    LaunchedEffect(Unit) { onDismiss() }
    return
  }

  val initialPage = remember(group.id, initialBottomFileId, bottomCandidates) {
    bottomCandidates.indexOfFirst { it.file.id == initialBottomFileId }.coerceAtLeast(0)
  }
  val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { bottomCandidates.size })
  val scope = rememberCoroutineScope()

  // Synchronized zoom & pan state shared across BOTH Top and Bottom panes!
  var scale by remember(group.id) { mutableFloatStateOf(1f) }
  var offset by remember(group.id) { mutableStateOf(Offset.Zero) }
  var paneSize by remember { mutableStateOf(IntSize.Zero) }

  fun updateZoom(zoomDelta: Float, panDelta: Offset) {
    val nextScale = (scale * zoomDelta).coerceIn(1f, 5f)
    scale = nextScale
    offset = if (nextScale <= 1.01f) {
      Offset.Zero
    } else {
      SplitCompareDecisions.clampOffset(offset + panDelta, nextScale, paneSize)
    }
  }

  fun toggleDoubleTapZoom() {
    if (scale > 1.2f) {
      scale = 1f
      offset = Offset.Zero
    } else {
      scale = 2.5f
      offset = Offset.Zero
    }
  }

  val currentBottom = bottomCandidates[pagerState.currentPage.coerceIn(0, bottomCandidates.lastIndex)]
  val topProtected = SplitCompareDecisions.isProtectedProjectAsset(topItem)
  val bottomProtected = SplitCompareDecisions.isProtectedProjectAsset(currentBottom)
  val topMarkedTrash = topItem.file.id in selectedIds
  val bottomMarkedTrash = currentBottom.file.id in selectedIds

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(
      usePlatformDefaultWidth = false,
      decorFitsSystemWindows = false,
    ),
  ) {
    BackHandler { onDismiss() }

    Column(
      Modifier
        .fillMaxSize()
        .background(LOUPE_BG)
        .statusBarsPadding()
        .navigationBarsPadding()
        .testTag("split-loupe-overlay"),
    ) {
      // Top dark studio header
      Row(
        Modifier
          .fillMaxWidth()
          .heightIn(min = 52.dp)
          .padding(horizontal = Sun.S12, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Column(Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.clean_compare_title),
            style = SunType.Label,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = stringResource(R.string.clean_compare_pinch_hint),
            style = SunType.Caption,
            color = Color.White.copy(alpha = 0.7f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        // Live zoom readout badge (tap to reset zoom; 48dp minimum touch target)
        Box(
          Modifier
            .minimumInteractiveComponentSize()
            .clickable(enabled = scale > 1.05f) {
              scale = 1f
              offset = Offset.Zero
            }
            .testTag("split-loupe-zoom-badge"),
          contentAlignment = Alignment.Center,
        ) {
          Surface(
            shape = RoundedCornerShape(999.dp),
            color = if (scale > 1.05f) LOUPE_SUN_GOLD else LOUPE_SURFACE,
            border = BorderStroke(1.dp, if (scale > 1.05f) LOUPE_ON_GOLD else Color.White.copy(alpha = 0.2f)),
          ) {
            Text(
              text = String.format(Locale.ROOT, "%.1f×", scale),
              style = SunType.CaptionBold,
              color = if (scale > 1.05f) LOUPE_ON_GOLD else Color.White,
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            )
          }
        }
        IconButton(
          onClick = onDismiss,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("split-loupe-close-btn"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = stringResource(R.string.clean_preview_close),
            tint = Color.White,
          )
        }
      }

      // TOP 50%: Anchored KEEP / Original photo
      Box(
        Modifier
          .weight(1f)
          .fillMaxWidth()
          .onSizeChanged { paneSize = it }
          .testTag("split-loupe-top-pane"),
      ) {
        SyncZoomPhotoPane(
          file = topItem.file,
          scale = scale,
          offset = offset,
          isZoomed = scale > 1.05f,
          onTransform = ::updateZoom,
          onDoubleTap = ::toggleDoubleTapZoom,
          revealTag = "split-loupe-reveal-top-btn",
          shieldTag = "split-loupe-shield-top",
        )
        SplitPaneOverlayBadges(
          isTop = true,
          file = topItem.file,
          markedForTrash = topMarkedTrash,
          isProjectProtected = topProtected,
          copyIndexLabel = null,
          badgeTag = "split-loupe-top-badge",
        )
      }

      // Razor-thin Sun-Gold 2dp divider
      Box(Modifier.fillMaxWidth().height(2.dp).background(LOUPE_SUN_GOLD))

      // BOTTOM 50%: HorizontalPager sliding through all duplicate/similar copies!
      Box(
        Modifier
          .weight(1f)
          .fillMaxWidth()
          .testTag("split-loupe-bottom-pane"),
      ) {
        HorizontalPager(
          state = pagerState,
          userScrollEnabled = scale <= 1.05f,
          modifier = Modifier.fillMaxSize().testTag("split-loupe-pager"),
        ) { page ->
          val candidate = bottomCandidates[page]
          val copyLabel = if (bottomCandidates.size > 1) {
            stringResource(R.string.clean_compare_copy_of, (page + 1).toString(), bottomCandidates.size.toString())
          } else {
            null
          }
          Box(Modifier.fillMaxSize()) {
            SyncZoomPhotoPane(
              file = candidate.file,
              scale = scale,
              offset = offset,
              isZoomed = scale > 1.05f,
              onTransform = ::updateZoom,
              onDoubleTap = ::toggleDoubleTapZoom,
              revealTag = "split-loupe-reveal-bottom-btn",
              shieldTag = "split-loupe-shield-bottom",
            )
            SplitPaneOverlayBadges(
              isTop = false,
              file = candidate.file,
              markedForTrash = candidate.file.id in selectedIds,
              isProjectProtected = SplitCompareDecisions.isProtectedProjectAsset(candidate),
              copyIndexLabel = copyLabel,
              badgeTag = "split-loupe-bottom-badge",
            )
          }
        }

        // Page indicator dots when comparing against 2+ copies
        if (bottomCandidates.size > 1) {
          Row(
            Modifier
              .align(Alignment.BottomCenter)
              .padding(bottom = 10.dp)
              .clip(RoundedCornerShape(999.dp))
              .background(LOUPE_SCRIM)
              .padding(horizontal = 10.dp, vertical = 5.dp)
              .testTag("split-loupe-pager-dots"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            repeat(bottomCandidates.size) { idx ->
              val active = idx == pagerState.currentPage
              Box(
                Modifier
                  .size(if (active) 8.dp else 6.dp)
                  .clip(CircleShape)
                  .background(if (active) LOUPE_SUN_GOLD else Color.White.copy(alpha = 0.4f)),
              )
            }
          }
        }
      }

      // Pinned 1-Tap Bottom Decision Bar
      Surface(
        modifier = Modifier.fillMaxWidth(),
        color = LOUPE_SURFACE,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
      ) {
        Row(
          Modifier
            .fillMaxWidth()
            .padding(horizontal = Sun.S12, vertical = Sun.S12),
          horizontalArrangement = Arrangement.spacedBy(Sun.S8),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          val showDecisionIcon = LocalDensity.current.fontScale < 1.5f
          Button(
            onClick = {
              val delta = SplitCompareDecisions.keepTop(topItem, currentBottom)
              onApplyDecision(delta.addToTrash, delta.removeFromTrash)
              if (pagerState.currentPage < bottomCandidates.lastIndex) {
                scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
              } else {
                onDismiss()
              }
            },
            enabled = !bottomProtected,
            colors = ButtonDefaults.buttonColors(containerColor = LOUPE_SUN_GOLD, contentColor = LOUPE_ON_GOLD),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
              .weight(1f)
              .heightIn(min = 48.dp)
              .testTag("split-loupe-keep-top-btn"),
          ) {
            if (showDecisionIcon) {
              Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(6.dp))
            }
            Text(
              text = stringResource(R.string.clean_compare_keep_top),
              style = SunType.Label,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
          }

          OutlinedButton(
            onClick = {
              val delta = SplitCompareDecisions.keepBottom(topItem, currentBottom)
              onApplyDecision(delta.addToTrash, delta.removeFromTrash)
              if (pagerState.currentPage < bottomCandidates.lastIndex) {
                scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
              } else {
                onDismiss()
              }
            },
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
              .weight(1f)
              .heightIn(min = 48.dp)
              .testTag("split-loupe-keep-bottom-btn"),
          ) {
            Text(
              text = stringResource(
                if (topProtected) R.string.clean_compare_keep_both else R.string.clean_compare_keep_bottom,
              ),
              style = SunType.Label,
              color = Color.White,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun SyncZoomPhotoPane(
  file: IndexedFile,
  scale: Float,
  offset: Offset,
  isZoomed: Boolean,
  onTransform: (zoomDelta: Float, panDelta: Offset) -> Unit,
  onDoubleTap: () -> Unit,
  revealTag: String,
  shieldTag: String,
) {
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(file)
  val context = LocalContext.current
  val isSample = file.uri.startsWith("fake://")
  val maxDim = if (BuildFlags.go) 960 else 1440
  val zoomedNow by rememberUpdatedState(isZoomed)
  val latestOnTransform by rememberUpdatedState(onTransform)
  val latestOnDoubleTap by rememberUpdatedState(onDoubleTap)

  var bitmap by remember(file.id, hidden) { mutableStateOf<Bitmap?>(null) }
  var loading by remember(file.id, hidden) { mutableStateOf(!hidden && !isSample) }

  LaunchedEffect(file.id, hidden) {
    if (hidden || isSample) {
      bitmap = null
      loading = false
      return@LaunchedEffect
    }
    loading = true
    bitmap = try {
      withContext(Dispatchers.IO) { decodeImageBitmap(context, file, maxDim = maxDim) }
    } catch (c: CancellationException) {
      throw c
    } catch (_: Throwable) {
      null
    }
    loading = false
  }

  DisposableEffect(file.id) {
    onDispose {
      bitmap = null
    }
  }

  Box(
    Modifier
      .fillMaxSize()
      .clipToBounds()
      .background(LOUPE_BG)
      .pointerInput(file.id, hidden) {
        if (!hidden) {
          detectTapGestures(onDoubleTap = { latestOnDoubleTap() })
        }
      }
      .pointerInput(file.id, hidden) {
        if (hidden) return@pointerInput
        awaitEachGesture {
          awaitFirstDown(requireUnconsumed = false)
          do {
            val event = awaitPointerEvent()
            val pointerCount = event.changes.count { it.pressed }
            if (pointerCount >= 2) {
              val zoom = event.calculateZoom()
              val pan = event.calculatePan()
              val centroid = event.calculateCentroidSize(useCurrent = false)
              if (abs(zoom - 1f) > 0.005f || centroid > 0f) {
                latestOnTransform(zoom, pan)
                event.changes.forEach { if (it.positionChanged()) it.consume() }
              }
            } else if (pointerCount == 1 && zoomedNow) {
              val pan = event.calculatePan()
              if (pan != Offset.Zero) {
                latestOnTransform(1f, pan)
                event.changes.forEach { if (it.positionChanged()) it.consume() }
              }
            }
          } while (event.changes.any { it.pressed })
        }
      },
    contentAlignment = Alignment.Center,
  ) {
    when {
      hidden -> {
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(10.dp),
          modifier = Modifier.padding(Sun.S16).testTag(shieldTag),
        ) {
          Icon(
            Icons.Outlined.VisibilityOff,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.75f),
            modifier = Modifier.size(32.dp),
          )
          Text(
            text = stringResource(R.string.clean_preview_private_title),
            style = SunType.Label,
            color = Color.White,
          )
          Button(
            onClick = { blur.reveal(file) },
            colors = ButtonDefaults.buttonColors(containerColor = LOUPE_SUN_GOLD, contentColor = LOUPE_ON_GOLD),
            modifier = Modifier.testTag(revealTag),
          ) {
            Icon(Icons.Outlined.Visibility, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.clean_preview_private_reveal), style = SunType.Label)
          }
        }
      }

      loading -> {
        CircularProgressIndicator(color = LOUPE_SUN_GOLD, strokeWidth = 2.5.dp)
      }

      bitmap != null -> {
        bitmap?.takeIf { !it.isRecycled }?.let { bmp ->
          Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = file.name,
            contentScale = ContentScale.Fit,
            modifier = Modifier
              .fillMaxSize()
              .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
              },
          )
        }
      }

      else -> {
        FileThumbnail(
          file = file,
          modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
              scaleX = scale
              scaleY = scale
              translationX = offset.x
              translationY = offset.y
            },
          iconSize = 44.dp,
        )
      }
    }
  }
}

@Composable
private fun SplitPaneOverlayBadges(
  isTop: Boolean,
  file: IndexedFile,
  markedForTrash: Boolean,
  isProjectProtected: Boolean,
  copyIndexLabel: String?,
  badgeTag: String,
) {
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(file)
  val storageLabel = stringResource(R.string.organize_storage_label)
  val folderLeaf = file.relativePath.trimEnd('/').substringAfterLast('/').ifEmpty { storageLabel }
  val sideLabel = stringResource(if (isTop) R.string.clean_compare_top_label else R.string.clean_compare_bottom_label)

  val badgeText = if (hidden) {
    "$sideLabel · ${stringResource(if (blur.checking(file)) R.string.preview_checking_words else R.string.preview_hidden_words)}"
  } else {
    val parts = buildList {
      if (copyIndexLabel != null) {
        add(copyIndexLabel)
      } else {
        add(sideLabel)
      }
      add(folderLeaf)
      add(formatBytes(file.sizeBytes))
    }
    parts.joinToString(" · ")
  }

  val w = file.width
  val h = file.height
  val dimsText = if (!hidden && w != null && h != null && w > 0 && h > 0) "${w}×${h}" else null

  Row(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = 10.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Row(
      Modifier
        .weight(1f, fill = false)
        .clip(RoundedCornerShape(999.dp))
        .background(
          when {
            isTop && !markedForTrash -> LOUPE_SUN_GOLD
            markedForTrash -> LOUPE_TRASH_RED
            else -> LOUPE_SCRIM
          },
        )
        .border(
          1.dp,
          if (isTop && !markedForTrash) LOUPE_ON_GOLD else Color.White.copy(alpha = 0.22f),
          RoundedCornerShape(999.dp),
        )
        .padding(horizontal = 10.dp, vertical = 5.dp)
        .testTag(badgeTag),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
      if (isTop && !markedForTrash) {
        Icon(Icons.Outlined.Star, contentDescription = null, tint = LOUPE_ON_GOLD, modifier = Modifier.size(14.dp))
      } else if (markedForTrash) {
        Icon(Icons.Outlined.DeleteOutline, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
      }
      Text(
        text = if (isProjectProtected && !hidden) "$badgeText · ${stringResource(R.string.clean_reason_project_short)}" else badgeText,
        style = SunType.CaptionBold,
        color = if (isTop && !markedForTrash) LOUPE_ON_GOLD else Color.White,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }

    if (dimsText != null) {
      Spacer(Modifier.width(6.dp))
      Text(
        text = dimsText,
        style = SunType.CaptionBold,
        color = Color.White,
        maxLines = 1,
        modifier = Modifier
          .clip(RoundedCornerShape(999.dp))
          .background(LOUPE_SCRIM)
          .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(999.dp))
          .padding(horizontal = 8.dp, vertical = 5.dp),
      )
    }
  }
}
