package com.craneai.findr.ui.clean

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craneai.findr.R
import com.craneai.findr.clean.DataMapProjection
import com.craneai.findr.clean.DataMapTopicChip
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.BrandMark
import com.craneai.findr.ui.common.FileThumbnail
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.common.rememberSafeCoroutineScope
import com.craneai.findr.ui.theme.LocalReduceMotion
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunType
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.launch

private val SkyCenter = Color(0xFF161B26)
private val SkyMid = Color(0xFF0C0E12)
private val SkyEdge = Color(0xFF07080B)
private val HudSurface = Color(0xE012161E)
private val HudBorder = Color(0x38FFFFFF)
private val HudInk = Color(0xFFF4F1E8)
private val HudInk2 = Color(0xFFA9B2C2)
private val AmbientStar = Color(0xFFB8C2D4)
private val HudGold = Color(0xFFE8C56E)

private class ProjectedBuffer {
  var sx = FloatArray(0)
  var sy = FloatArray(0)
  var depth = FloatArray(0)
  var scale = FloatArray(0)
  val ambientFar = ArrayList<Offset>(1024)
  val ambientMid = ArrayList<Offset>(1024)
  val ambientNear = ArrayList<Offset>(1024)
  var topicIndices = IntArray(0)
  var topicCount = 0

  fun ensureSize(n: Int) {
    if (sx.size != n) {
      sx = FloatArray(n)
      sy = FloatArray(n)
      depth = FloatArray(n)
      scale = FloatArray(n)
    }
  }
}

/**
 * 7-Tap Easter Egg — "Your Data Map" (3D Observatory Constellation View for Android Full & Go).
 *
 * Performance & Memory Contract:
 *  - 100% lazy (never mounted until tap 7 on the logo; projection freed immediately on dismiss).
 *  - Pure Compose 2D Canvas 3D perspective with 3-band batched `drawPoints` LOD for ambient stars.
 *  - Brief 1.4 s ease-out intro glide settles strictly to zero idle redraws; redraws only on drag/pinch/tap/spotlight.
 *  - Privacy Blur respected automatically via [FileThumbnail] inside the tapped-star inspection card.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DataMapOverlay(
  state: DataMapUiState,
  onClose: () -> Unit,
  onRetry: () -> Unit,
  onOpenFile: (IndexedFile) -> Unit,
  runIntroAnimation: Boolean = true,
  initialSelectedIndex: Int? = null,
) {
  val scope = rememberSafeCoroutineScope("datamap-overlay")
  val density = LocalDensity.current
  val reduceMotion = LocalReduceMotion.current
  val projection = state.projection

  val yaw = remember { Animatable(0.32f) }
  val pitch = remember { Animatable(0.24f) }
  val zoom = remember { Animatable(1.0f) }

  var spotlightTopicId by remember(projection) { mutableStateOf<String?>(null) }
  var selectedIdx by remember(projection, initialSelectedIndex) { mutableStateOf(initialSelectedIndex) }
  val projected = remember(projection) { ProjectedBuffer() }

  LaunchedEffect(projection, runIntroAnimation, reduceMotion) {
    if (projection != null && runIntroAnimation && !reduceMotion) {
      yaw.snapTo(0.18f)
      yaw.animateTo(0.50f, animationSpec = tween(durationMillis = 1400, easing = FastOutSlowInEasing))
    }
  }

  DisposableEffect(projected) {
    onDispose {
      selectedIdx = null
      projected.sx = FloatArray(0)
      projected.sy = FloatArray(0)
      projected.depth = FloatArray(0)
      projected.scale = FloatArray(0)
      projected.ambientFar.clear()
      projected.ambientMid.clear()
      projected.ambientNear.clear()
      projected.topicIndices = IntArray(0)
      projected.topicCount = 0
    }
  }

  fun orbitToTopic(chip: DataMapTopicChip?) {
    spotlightTopicId = chip?.id
    selectedIdx = null
    scope.launch {
      if (chip == null) {
        if (reduceMotion) {
          yaw.snapTo(0.38f); pitch.snapTo(0.24f); zoom.snapTo(1.0f)
        } else {
          launch { yaw.animateTo(0.38f, spring(stiffness = Spring.StiffnessLow, dampingRatio = Spring.DampingRatioNoBouncy)) }
          launch { pitch.animateTo(0.24f, spring(stiffness = Spring.StiffnessLow, dampingRatio = Spring.DampingRatioNoBouncy)) }
          launch { zoom.animateTo(1.0f, spring(stiffness = Spring.StiffnessLow, dampingRatio = Spring.DampingRatioNoBouncy)) }
        }
      } else {
        val tz = chip.centerZ.toDouble().let { if (abs(it) < 0.05) 0.5 else it }
        val targetYaw = atan2(-chip.centerX.toDouble(), tz).toFloat()
        val horiz = hypot(chip.centerX.toDouble(), chip.centerZ.toDouble()).coerceAtLeast(0.1)
        val targetPitch = atan2(chip.centerY.toDouble(), horiz).toFloat().coerceIn(-0.85f, 0.85f)
        if (reduceMotion) {
          yaw.snapTo(targetYaw); pitch.snapTo(targetPitch); zoom.snapTo(1.28f)
        } else {
          launch { yaw.animateTo(targetYaw, tween(320, easing = FastOutSlowInEasing)) }
          launch { pitch.animateTo(targetPitch, tween(320, easing = FastOutSlowInEasing)) }
          launch { zoom.animateTo(1.28f, tween(320, easing = FastOutSlowInEasing)) }
        }
      }
    }
  }

  fun hitTest(pos: Offset): Int? {
    val pts = projection?.points ?: return null
    val sx = projected.sx
    val sy = projected.sy
    val depth = projected.depth
    if (sx.size != pts.size) return null
    val hitRadiusPx = with(density) { 22.dp.toPx() }
    val hitR2 = hitRadiusPx * hitRadiusPx
    var bestIdx = -1
    var bestDist2 = hitR2
    var bestZ = Float.NEGATIVE_INFINITY
    var bestIsTopic = false
    val sp = spotlightTopicId
    for (i in pts.indices) {
      val pt = pts[i]
      if (sp != null && pt.topicId != sp) continue
      val dx = pos.x - sx[i]
      val dy = pos.y - sy[i]
      val d2 = dx * dx + dy * dy
      if (d2 <= hitR2) {
        val isTopic = pt.topicId != null
        val better = when {
          bestIdx < 0 -> true
          isTopic && !bestIsTopic -> true
          !isTopic && bestIsTopic -> false
          d2 < bestDist2 - 6f -> true
          d2 <= bestDist2 + 6f && depth[i] > bestZ -> true
          else -> false
        }
        if (better) {
          bestDist2 = d2; bestIdx = i; bestZ = depth[i]; bestIsTopic = isTopic
        }
      }
    }
    return bestIdx.takeIf { it >= 0 }
  }

  val titleStr = stringResource(R.string.datamap_title)
  Box(
    Modifier
      .fillMaxSize()
      .background(SkyEdge)
      .semantics { paneTitle = titleStr }
      .testTag("datamap-overlay"),
  ) {
    // 1. 3D Observatory Canvas (touch drag-to-orbit + pinch-to-zoom + tap star)
    Canvas(
      Modifier
        .fillMaxSize()
        .pointerInput(projection) {
          detectTransformGestures { _, pan, gestureZoom, _ ->
            scope.launch {
              if (pan != Offset.Zero) {
                yaw.snapTo(yaw.value + pan.x * 0.0065f)
                pitch.snapTo((pitch.value + pan.y * 0.0055f).coerceIn(-1.25f, 1.25f))
              }
              if (gestureZoom != 1f) {
                zoom.snapTo((zoom.value * gestureZoom).coerceIn(0.65f, 2.40f))
              }
            }
          }
        }
        .pointerInput(projection) {
          detectTapGestures { offset ->
            selectedIdx = hitTest(offset)
          }
        }
        .testTag("datamap-canvas"),
    ) {
      val cx = size.width * 0.5f
      val cy = size.height * 0.50f
      val radius = minOf(size.width, size.height) * 0.38f * zoom.value

      drawRect(
        brush = Brush.radialGradient(
          colors = listOf(SkyCenter, SkyMid, SkyEdge),
          center = Offset(cx, cy),
          radius = maxOf(size.width, size.height) * 0.72f,
        ),
      )

      val guideColor = Color.White.copy(alpha = 0.036f)
      val guideStroke = Stroke(width = 1.dp.toPx())
      for (ring in listOf(0.42f, 0.72f, 1.02f)) {
        val rx = radius * ring * 1.12f
        val ry = radius * ring * 0.62f
        drawOval(guideColor, Offset(cx - rx, cy - ry), Size(rx * 2f, ry * 2f), style = guideStroke)
      }
      drawLine(guideColor, Offset(cx - radius * 1.20f, cy), Offset(cx + radius * 1.20f, cy), strokeWidth = 1f)
      drawLine(guideColor, Offset(cx, cy - radius * 0.85f), Offset(cx, cy + radius * 0.85f), strokeWidth = 1f)

      val proj = projection ?: return@Canvas
      val pts = proj.points
      if (pts.isEmpty()) return@Canvas

      val cosY = cos(yaw.value)
      val sinY = sin(yaw.value)
      val cosP = cos(pitch.value)
      val sinP = sin(pitch.value)
      val camDist = 3.1f

      val n = pts.size
      projected.ensureSize(n)
      val sx = projected.sx
      val sy = projected.sy
      val depth = projected.depth
      val scaleArr = projected.scale

      val ambientFar = projected.ambientFar.apply { clear() }
      val ambientMid = projected.ambientMid.apply { clear() }
      val ambientNear = projected.ambientNear.apply { clear() }
      if (projected.topicIndices.size < minOf(n, 1024)) {
        projected.topicIndices = IntArray(minOf(n, 1024))
      }
      var topicCount = 0

      for (i in 0 until n) {
        val p = pts[i]
        val rx = p.x * cosY + p.z * sinY
        val rz1 = -p.x * sinY + p.z * cosY
        val ry = p.y * cosP - rz1 * sinP
        val rz = p.y * sinP + rz1 * cosP
        val persp = camDist / (camDist - rz).coerceAtLeast(0.75f)
        val px = cx + rx * radius * persp
        val py = cy - ry * radius * persp
        sx[i] = px; sy[i] = py; depth[i] = rz; scaleArr[i] = persp
        if (p.topicId == null) {
          when {
            rz < -0.25f -> ambientFar.add(Offset(px, py))
            rz < 0.28f -> ambientMid.add(Offset(px, py))
            else -> ambientNear.add(Offset(px, py))
          }
        } else {
          if (topicCount >= projected.topicIndices.size) {
            projected.topicIndices = projected.topicIndices.copyOf(projected.topicIndices.size * 2)
          }
          projected.topicIndices[topicCount++] = i
        }
      }
      projected.topicCount = topicCount

      // Soft constellation centroid glows
      for (chip in proj.topics) {
        val rx = chip.centerX * cosY + chip.centerZ * sinY
        val rz1 = -chip.centerX * sinY + chip.centerZ * cosY
        val ry = chip.centerY * cosP - rz1 * sinP
        val rz = chip.centerY * sinP + rz1 * cosP
        val persp = camDist / (camDist - rz).coerceAtLeast(0.75f)
        val gx = cx + rx * radius * persp
        val gy = cy - ry * radius * persp
        val dimmed = spotlightTopicId != null && spotlightTopicId != chip.id
        val glowAlpha = if (dimmed) 0.03f else if (spotlightTopicId == chip.id) 0.22f else 0.13f
        val col = topicAccentColor(chip.colorIndex)
        val glowR = (44f + chip.count * 0.5f).coerceAtMost(96f) * persp * zoom.value
        drawCircle(
          brush = Brush.radialGradient(listOf(col.copy(alpha = glowAlpha), Color.Transparent), Offset(gx, gy), glowR),
          radius = glowR,
          center = Offset(gx, gy),
        )
      }

      // 3-band batched GPU drawPoints LOD for ambient Milky Way stars
      val dpPx = 1.dp.toPx()
      val ambientDim = if (spotlightTopicId != null) 0.35f else 1.0f
      val densityFade = if (n > 8_000) 0.62f else if (n > 2_000) 0.78f else 1.0f
      if (ambientFar.isNotEmpty()) {
        drawPoints(ambientFar, PointMode.Points, AmbientStar.copy(alpha = (0.14f * ambientDim * densityFade).coerceIn(0.03f, 0.25f)), 1.5f * dpPx, StrokeCap.Round)
      }
      if (ambientMid.isNotEmpty()) {
        drawPoints(ambientMid, PointMode.Points, AmbientStar.copy(alpha = (0.24f * ambientDim * densityFade).coerceIn(0.05f, 0.36f)), 2.0f * dpPx, StrokeCap.Round)
      }
      if (ambientNear.isNotEmpty()) {
        drawPoints(ambientNear, PointMode.Points, AmbientStar.copy(alpha = (0.36f * ambientDim * densityFade).coerceIn(0.07f, 0.48f)), 2.6f * dpPx, StrokeCap.Round)
      }

      // Mutual top-3 neighbor constellation filaments
      for (edge in proj.edges) {
        val a = edge.fromIndex; val b = edge.toIndex
        if (a !in pts.indices || b !in pts.indices) continue
        val dimmed = spotlightTopicId != null && spotlightTopicId != edge.topicId
        val avgDepth = (depth[a] + depth[b]) * 0.5f
        val depthNorm = ((avgDepth + 1.2f) / 2.4f).coerceIn(0f, 1f)
        val baseAlpha = if (dimmed) 0.04f else if (spotlightTopicId == edge.topicId) (0.20f + 0.26f * depthNorm) else (0.10f + 0.22f * depthNorm)
        val col = topicAccentColor(edge.colorIndex)
        drawLine(col.copy(alpha = baseAlpha), Offset(sx[a], sy[a]), Offset(sx[b], sy[b]), strokeWidth = if (spotlightTopicId == edge.topicId) 1.25.dp.toPx() else 0.85.dp.toPx())
      }

      // Painter's-sorted constellation stars
      val tIdx = projected.topicIndices
      for (k in 1 until topicCount) {
        val cur = tIdx[k]; val curD = depth[cur]; var j = k - 1
        while (j >= 0 && depth[tIdx[j]] > curD) { tIdx[j + 1] = tIdx[j]; j-- }
        tIdx[j + 1] = cur
      }
      for (k in 0 until topicCount) {
        val idx = tIdx[k]
        val p = pts[idx]
        val dimmed = spotlightTopicId != null && p.topicId != spotlightTopicId
        val depthNorm = ((depth[idx] + 1.25f) / 2.5f).coerceIn(0f, 1f)
        val starR = (1.8f + 2.5f * depthNorm) * dpPx * scaleArr[idx].coerceIn(0.75f, 1.45f)
        val baseCol = topicAccentColor(p.colorIndex)
        val starAlpha = if (dimmed) 0.15f else (0.55f + 0.45f * depthNorm).coerceIn(0.15f, 1f)
        val center = Offset(sx[idx], sy[idx])
        if (!dimmed) drawCircle(baseCol.copy(alpha = starAlpha * 0.28f), starR * 2.4f, center)
        drawCircle(baseCol.copy(alpha = starAlpha), starR, center)
        if (!dimmed && depthNorm > 0.55f) drawCircle(Color(0xFFFFFDF5).copy(alpha = starAlpha * 0.72f), starR * 0.42f, center)
      }

      // Target reticle for tapped star
      val si = selectedIdx
      if (si != null && si in pts.indices) {
        val starPos = Offset(sx[si], sy[si])
        val accent = if (pts[si].topicId != null) topicAccentColor(pts[si].colorIndex) else HudGold
        drawCircle(accent.copy(alpha = 0.88f), 11.dp.toPx(), starPos, style = Stroke(width = 1.6.dp.toPx()))
        drawCircle(Color.White.copy(alpha = 0.55f), 17.dp.toPx(), starPos, style = Stroke(width = 1.dp.toPx()))
      }
    }

    // 2. Top Glass HUD Bar (360dp @ 200% fontScale safe)
    val hudShape = RoundedCornerShape(14.dp)
    Row(
      Modifier
        .align(Alignment.TopCenter)
        .statusBarsPadding()
        .padding(top = 10.dp, start = 12.dp, end = 12.dp)
        .fillMaxWidth()
        .clip(hudShape)
        .background(HudSurface)
        .border(1.dp, HudBorder, hudShape)
        .padding(horizontal = 12.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      BrandMark(size = 20.dp)
      Column(Modifier.weight(1f)) {
        Text(titleStr, style = SunType.Label, color = HudInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (projection != null) {
          Text(
            text = stringResource(
              R.string.datamap_counts,
              formatCount(projection.points.size),
              formatCount(projection.topics.size),
            ),
            style = SunType.Caption,
            color = HudGold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
      IconButton(
        onClick = { orbitToTopic(null) },
        modifier = Modifier.size(40.dp).minimumInteractiveComponentSize().testTag("datamap-reset-btn"),
      ) {
        Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.datamap_reset_view), tint = HudInk)
      }
      IconButton(
        onClick = onClose,
        modifier = Modifier.size(40.dp).minimumInteractiveComponentSize().testTag("datamap-close-btn"),
      ) {
        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.datamap_close), tint = HudInk)
      }
    }

    // 3. Loading / Error / Empty center card
    if (state.loading && projection == null) {
      Column(
        Modifier
          .align(Alignment.Center)
          .padding(Sun.Gutter)
          .clip(hudShape)
          .background(HudSurface)
          .border(1.dp, HudBorder, hudShape)
          .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        CircularProgressIndicator(color = HudGold, strokeWidth = 2.5.dp)
        Text(stringResource(R.string.datamap_loading), style = SunType.Body, color = HudInk)
      }
    } else if (state.error != null && projection == null) {
      Column(
        Modifier
          .align(Alignment.Center)
          .padding(Sun.Gutter)
          .clip(hudShape)
          .background(HudSurface)
          .border(1.dp, HudBorder, hudShape)
          .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Text(state.error, style = SunType.Body, color = HudInk)
        Button(onClick = onRetry, colors = ButtonDefaults.buttonColors(containerColor = HudGold, contentColor = SkyEdge)) {
          Text(stringResource(R.string.clean_retry), style = SunType.Label)
        }
      }
    } else if (projection != null && projection.points.isEmpty()) {
      Column(
        Modifier
          .align(Alignment.Center)
          .padding(Sun.Gutter)
          .clip(hudShape)
          .background(HudSurface)
          .border(1.dp, HudBorder, hudShape)
          .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(stringResource(R.string.datamap_empty_title), style = SunType.Title, color = HudInk)
        Text(stringResource(R.string.datamap_empty_body), style = SunType.Caption, color = HudInk2)
      }
    }

    // 4. Bottom Stack: Tapped-Star Preview Card (Privacy Blur respected!) + Zoom Controls + Constellation Chips
    Column(
      Modifier
        .align(Alignment.BottomCenter)
        .navigationBarsPadding()
        .fillMaxWidth()
        .padding(horizontal = 12.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      val selectedPoint = selectedIdx?.let { idx -> projection?.points?.getOrNull(idx) }
      if (selectedPoint != null) {
        val blur = LocalPreviewBlur.current
        val hidden = blur.hides(selectedPoint.file)
        val stacked = LocalDensity.current.fontScale >= 1.3f
        val meta = if (hidden) {
          stringResource(if (blur.checking(selectedPoint.file)) R.string.preview_checking_words else R.string.preview_hidden_words)
        } else {
          listOfNotNull(selectedPoint.topicName, selectedPoint.folderLabel, formatBytes(selectedPoint.file.sizeBytes)).joinToString(" · ")
        }
        val actionLabel = stringResource(if (hidden) R.string.action_show_picture else R.string.datamap_open_file)
        val onStarAction: () -> Unit = {
          if (hidden) {
            blur.reveal(selectedPoint.file)
          } else {
            onOpenFile(selectedPoint.file)
          }
        }
        val cardMod = Modifier
          .fillMaxWidth()
          .clip(hudShape)
          .background(HudSurface)
          .border(1.dp, HudBorder, hudShape)
          .padding(10.dp)
          .testTag("datamap-star-card")
        if (stacked) {
          Column(cardMod, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
              Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              FileThumbnail(
                file = selectedPoint.file,
                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)),
                iconSize = 22.dp,
              )
              Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(selectedPoint.file.name, style = SunType.Label, color = HudInk, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(meta, style = SunType.Caption, color = HudInk2, maxLines = 2, overflow = TextOverflow.Ellipsis)
              }
            }
            Button(
              onClick = onStarAction,
              colors = ButtonDefaults.buttonColors(containerColor = HudGold, contentColor = SkyEdge),
              modifier = Modifier.fillMaxWidth().testTag("datamap-open-star-btn"),
            ) {
              Text(actionLabel, style = SunType.CaptionBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
          }
        } else {
          Row(
            cardMod,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            FileThumbnail(
              file = selectedPoint.file,
              modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)),
              iconSize = 22.dp,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
              Text(selectedPoint.file.name, style = SunType.Label, color = HudInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
              Text(meta, style = SunType.Caption, color = HudInk2, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Button(
              onClick = onStarAction,
              colors = ButtonDefaults.buttonColors(containerColor = HudGold, contentColor = SkyEdge),
              modifier = Modifier.testTag("datamap-open-star-btn"),
            ) {
              Text(actionLabel, style = SunType.CaptionBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
          }
        }
      }

      // Accessible zoom buttons + hint
      if (projection != null && projection.points.isNotEmpty()) {
        FlowRow(
          Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalArrangement = Arrangement.spacedBy(6.dp),
          itemVerticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = stringResource(R.string.datamap_controls_hint),
            style = SunType.Caption,
            color = HudInk2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            IconButton(
              onClick = { scope.launch { zoom.animateTo((zoom.value * 0.82f).coerceIn(0.65f, 2.40f)) } },
              modifier = Modifier
                .size(44.dp)
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .background(HudSurface)
                .border(1.dp, HudBorder, CircleShape)
                .testTag("datamap-zoom-out"),
            ) {
              Icon(Icons.Rounded.Remove, contentDescription = stringResource(R.string.datamap_zoom_out), tint = HudInk, modifier = Modifier.size(18.dp))
            }
            IconButton(
              onClick = { scope.launch { zoom.animateTo((zoom.value * 1.22f).coerceIn(0.65f, 2.40f)) } },
              modifier = Modifier
                .size(44.dp)
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .background(HudSurface)
                .border(1.dp, HudBorder, CircleShape)
                .testTag("datamap-zoom-in"),
            ) {
              Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.datamap_zoom_in), tint = HudInk, modifier = Modifier.size(18.dp))
            }
          }
        }
      }

      // Scrollable constellation topic spotlight chips
      if (projection != null && projection.topics.isNotEmpty()) {
        Row(
          Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag("datamap-topic-chips"),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          val allSelected = spotlightTopicId == null
          Row(
            Modifier
              .clip(RoundedCornerShape(12.dp))
              .background(if (allSelected) HudGold else HudSurface)
              .border(1.dp, if (allSelected) HudGold else HudBorder, RoundedCornerShape(12.dp))
              .clickable { orbitToTopic(null) }
              .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = stringResource(R.string.datamap_all_stars),
              style = SunType.CaptionBold,
              color = if (allSelected) SkyEdge else HudInk,
              maxLines = 1,
            )
          }
          for (chip in projection.topics) {
            val active = spotlightTopicId == chip.id
            val col = topicAccentColor(chip.colorIndex)
            Row(
              Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(if (active) col.copy(alpha = 0.28f) else HudSurface)
                .border(1.dp, if (active) col else HudBorder, RoundedCornerShape(12.dp))
                .clickable { orbitToTopic(if (active) null else chip) }
                .padding(horizontal = 10.dp, vertical = 7.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Box(Modifier.size(8.dp).clip(CircleShape).background(col))
              Text(
                text = "${chip.name} (${formatCount(chip.count)})",
                style = SunType.CaptionBold,
                color = HudInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }
    }
  }
}
