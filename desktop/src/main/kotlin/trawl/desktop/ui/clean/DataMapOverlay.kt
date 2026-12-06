package trawl.desktop.ui.clean

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.launch
import trawl.desktop.clean.DataMapPoint
import trawl.desktop.clean.DataMapProjection
import trawl.desktop.clean.DataMapTopicChip
import trawl.desktop.rememberSafeCoroutineScope
import trawl.desktop.t
import trawl.desktop.tn
import trawl.desktop.ui.BrandMark
import trawl.desktop.ui.Icons
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunProgress
import trawl.desktop.ui.SunType
import trawl.desktop.ui.kindIcon

private val SkyCenter = Color(0xFF161B26)
private val SkyMid = Color(0xFF0C0E12)
private val SkyEdge = Color(0xFF07080B)
private val HudSurface = Color(0xD912161E)
private val HudBorder = Color(0x38FFFFFF)
private val HudInk = Color(0xFFF4F1E8)
private val HudInk2 = Color(0xFFA9B2C2)
private val AmbientStar = Color(0xFFB8C2D4)

private class ProjectedBuffer {
  var sx = FloatArray(0)
  var sy = FloatArray(0)
  var depth = FloatArray(0)
  var scale = FloatArray(0)
  val ambientFar = ArrayList<Offset>(2048)
  val ambientMid = ArrayList<Offset>(2048)
  val ambientNear = ArrayList<Offset>(2048)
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
 * 7-Tap Easter Egg — "Your Data Map" (3D Observatory Constellation View).
 *
 * Hard Performance Contract:
 *  - 100% lazy (never mounted until tap 7; projection freed on dismiss).
 *  - Pure Compose 2D Canvas 3D perspective projection (NO WebGL, NO infinite `withFrameNanos` loop).
 *  - Brief 1.4 s ease-out intro glide settles strictly to 0 fps idle; redraws ONLY on drag, zoom, hover, or spotlight.
 *  - Clean observatory sky (NO floating performance/on-device status pill).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun DataMapOverlayContent(
  projection: DataMapProjection?,
  loading: Boolean,
  error: String?,
  onClose: () -> Unit,
  onPreviewFile: (IndexedFile, List<IndexedFile>) -> Unit,
  onOpenInTopics: (String) -> Unit,
  onRetry: () -> Unit = {},
  previewOpen: Boolean = false,
  onDismissPreview: () -> Unit = {},
  initialSpotlightTopicId: String? = null,
  initialHoveredIndex: Int? = null,
  runIntroAnimation: Boolean = true,
) {
  val scope = rememberSafeCoroutineScope("datamap-overlay")
  val focusRequester = remember { FocusRequester() }
  val density = LocalDensity.current

  val yaw = remember { Animatable(0.32f) }
  val pitch = remember { Animatable(0.24f) }
  val zoom = remember { Animatable(1.0f) }

  var spotlightTopicId by remember(projection, initialSpotlightTopicId) { mutableStateOf(initialSpotlightTopicId) }
  var hoveredIdx by remember(projection, initialHoveredIndex) { mutableStateOf(initialHoveredIndex) }
  val projected = remember(projection) { ProjectedBuffer() }

  LaunchedEffect(Unit) { trawl.desktop.runCatchingNonFatal { focusRequester.requestFocus() } }
  LaunchedEffect(spotlightTopicId, previewOpen) {
    if (!previewOpen) trawl.desktop.runCatchingNonFatal { focusRequester.requestFocus() }
  }

  // Brief 1.4 s gentle 18° intro yaw that automatically settles to 0 fps idle.
  LaunchedEffect(projection, runIntroAnimation) {
    if (projection != null && runIntroAnimation && initialSpotlightTopicId == null) {
      yaw.snapTo(0.18f)
      yaw.animateTo(0.50f, animationSpec = tween(durationMillis = 1400, easing = FastOutSlowInEasing))
    }
  }

  DisposableEffect(Unit) {
    onDispose {
      hoveredIdx = null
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
    scope.launch {
      if (chip == null) {
        launch { yaw.animateTo(0.38f, spring(stiffness = Spring.StiffnessLow, dampingRatio = Spring.DampingRatioNoBouncy)) }
        launch { pitch.animateTo(0.24f, spring(stiffness = Spring.StiffnessLow, dampingRatio = Spring.DampingRatioNoBouncy)) }
        launch { zoom.animateTo(1.0f, spring(stiffness = Spring.StiffnessLow, dampingRatio = Spring.DampingRatioNoBouncy)) }
      } else {
        val targetYaw = atan2(-chip.centerX.toDouble(), chip.centerZ.toDouble().let { if (kotlin.math.abs(it) < 0.05) 0.5 else it }).toFloat()
        val horiz = hypot(chip.centerX.toDouble(), chip.centerZ.toDouble()).coerceAtLeast(0.1)
        val targetPitch = atan2(chip.centerY.toDouble(), horiz).toFloat().coerceIn(-0.85f, 0.85f)
        launch { yaw.animateTo(targetYaw, tween(320, easing = FastOutSlowInEasing)) }
        launch { pitch.animateTo(targetPitch, tween(320, easing = FastOutSlowInEasing)) }
        launch { zoom.animateTo(1.28f, tween(320, easing = FastOutSlowInEasing)) }
      }
    }
  }

  fun hitTest(pos: Offset): Int? {
    val pts = projection?.points ?: return null
    val sx = projected.sx
    val sy = projected.sy
    val depth = projected.depth
    if (sx.size != pts.size) return null
    val hitRadiusPx = with(density) { 14.dp.toPx() }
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
          d2 < bestDist2 - 4f -> true
          d2 <= bestDist2 + 4f && depth[i] > bestZ -> true
          else -> false
        }
        if (better) {
          bestDist2 = d2
          bestIdx = i
          bestZ = depth[i]
          bestIsTopic = isTopic
        }
      }
    }
    return bestIdx.takeIf { it >= 0 }
  }

  val titleStr = t("datamap_title")
  BoxWithConstraints(
    Modifier.fillMaxSize()
      .background(SkyEdge)
      .focusRequester(focusRequester)
      .focusable()
      .semantics { paneTitle = titleStr }
      .onPreviewKeyEvent { e ->
        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (e.key) {
          Key.Escape -> {
            when {
              previewOpen -> onDismissPreview()
              spotlightTopicId != null -> orbitToTopic(null)
              else -> onClose()
            }
            true
          }
          Key.Spacebar -> {
            if (previewOpen) {
              onDismissPreview()
              true
            } else false
          }
          Key.Enter -> {
            if (previewOpen) return@onPreviewKeyEvent false
            val idx = hoveredIdx
            val pts = projection?.points
            if (idx != null && pts != null && idx in pts.indices) {
              onPreviewFile(pts[idx].file, previewSiblingsFor(pts, idx))
              true
            } else false
          }
          else -> false
        }
      },
  ) {
    val widthPx = with(density) { maxWidth.toPx() }
    val heightPx = with(density) { maxHeight.toPx() }

    // 1. Observatory 3D Projection Canvas (redraws strictly on yaw/pitch/zoom/hover/spotlight changes -> 0 fps idle!)
    Canvas(
      Modifier.fillMaxSize()
        .pointerInput(projection) {
          detectDragGestures { change, dragAmount ->
            change.consume()
            scope.launch {
              yaw.snapTo(yaw.value + dragAmount.x * 0.0065f)
              pitch.snapTo((pitch.value + dragAmount.y * 0.0055f).coerceIn(-1.25f, 1.25f))
            }
          }
        }
        .pointerInput(projection) {
          detectTapGestures { offset ->
            val hit = hitTest(offset)
            val pts = projection?.points
            if (hit != null && pts != null && hit in pts.indices) {
              hoveredIdx = hit
              onPreviewFile(pts[hit].file, previewSiblingsFor(pts, hit))
            }
          }
        }
        .onPointerEvent(PointerEventType.Move) { event ->
          val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
          hoveredIdx = hitTest(pos)
        }
        .onPointerEvent(PointerEventType.Scroll) { event ->
          val dy = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
          if (dy != 0f) {
            scope.launch {
              zoom.snapTo((zoom.value * (1f - dy * 0.08f)).coerceIn(0.65f, 2.40f))
            }
          }
        },
    ) {
      val cx = size.width * 0.5f
      val cy = size.height * 0.52f
      val radius = minOf(size.width, size.height) * 0.36f * zoom.value

      // Warm obsidian radial sky backdrop
      drawRect(
        brush = Brush.radialGradient(
          colors = listOf(SkyCenter, SkyMid, SkyEdge),
          center = Offset(cx, cy),
          radius = maxOf(size.width, size.height) * 0.72f,
        ),
      )

      // Subtle elliptical astronomical declination guides
      val guideColor = Color.White.copy(alpha = 0.036f)
      val guideStroke = Stroke(width = 1.dp.toPx())
      for (ring in listOf(0.42f, 0.72f, 1.02f)) {
        val rx = radius * ring * 1.15f
        val ry = radius * ring * 0.62f
        drawOval(
          color = guideColor,
          topLeft = Offset(cx - rx, cy - ry),
          size = Size(rx * 2f, ry * 2f),
          style = guideStroke,
        )
      }
      drawLine(guideColor, Offset(cx - radius * 1.25f, cy), Offset(cx + radius * 1.25f, cy), strokeWidth = 1f)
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
      if (projected.topicIndices.size < minOf(n, 2048)) {
        projected.topicIndices = IntArray(minOf(n, 2048))
      }
      var topicCount = 0

      for (i in 0 until n) {
        val p = pts[i]
        // Rotate around Y (yaw), then X (pitch)
        val rx = p.x * cosY + p.z * sinY
        val rz1 = -p.x * sinY + p.z * cosY
        val ry = p.y * cosP - rz1 * sinP
        val rz = p.y * sinP + rz1 * cosP
        val persp = camDist / (camDist - rz).coerceAtLeast(0.75f)
        val px = cx + rx * radius * persp
        val py = cy - ry * radius * persp
        sx[i] = px
        sy[i] = py
        depth[i] = rz
        scaleArr[i] = persp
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

      // Soft radial glow behind each constellation centroid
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
        val col = observatoryColorFor(chip.colorIndex)
        val glowR = (54f + chip.count * 0.6f).coerceAtMost(115f) * persp * zoom.value
        drawCircle(
          brush = Brush.radialGradient(
            colors = listOf(col.copy(alpha = glowAlpha), Color.Transparent),
            center = Offset(gx, gy),
            radius = glowR,
          ),
          radius = glowR,
          center = Offset(gx, gy),
        )
      }

      // LOD Pass 1: Whole-Disk Milky Way ambient stars via 3 batched GPU drawPoints calls (60 fps at 30,000 stars, zero halos!)
      val dpPx = 1.dp.toPx()
      val ambientDim = if (spotlightTopicId != null) 0.35f else 1.0f
      val densityFade = if (n > 8_000) 0.62f else if (n > 2_000) 0.78f else 1.0f
      if (ambientFar.isNotEmpty()) {
        drawPoints(
          points = ambientFar,
          pointMode = PointMode.Points,
          color = AmbientStar.copy(alpha = (0.14f * ambientDim * densityFade).coerceIn(0.03f, 0.25f)),
          strokeWidth = 1.5f * dpPx,
          cap = StrokeCap.Round,
        )
      }
      if (ambientMid.isNotEmpty()) {
        drawPoints(
          points = ambientMid,
          pointMode = PointMode.Points,
          color = AmbientStar.copy(alpha = (0.24f * ambientDim * densityFade).coerceIn(0.05f, 0.36f)),
          strokeWidth = 2.0f * dpPx,
          cap = StrokeCap.Round,
        )
      }
      if (ambientNear.isNotEmpty()) {
        drawPoints(
          points = ambientNear,
          pointMode = PointMode.Points,
          color = AmbientStar.copy(alpha = (0.36f * ambientDim * densityFade).coerceIn(0.07f, 0.48f)),
          strokeWidth = 2.6f * dpPx,
          cap = StrokeCap.Round,
        )
      }

      // Mutual top-3 neighbor constellation filaments
      for (edge in proj.edges) {
        val a = edge.fromIndex
        val b = edge.toIndex
        if (a !in pts.indices || b !in pts.indices) continue
        val dimmed = spotlightTopicId != null && spotlightTopicId != edge.topicId
        val avgDepth = (depth[a] + depth[b]) * 0.5f
        val depthNorm = ((avgDepth + 1.2f) / 2.4f).coerceIn(0f, 1f)
        val baseAlpha = if (dimmed) 0.04f else if (spotlightTopicId == edge.topicId) (0.20f + 0.26f * depthNorm) else (0.10f + 0.22f * depthNorm)
        val col = observatoryColorFor(edge.colorIndex)
        drawLine(
          color = col.copy(alpha = baseAlpha),
          start = Offset(sx[a], sy[a]),
          end = Offset(sx[b], sy[b]),
          strokeWidth = if (spotlightTopicId == edge.topicId) 1.25.dp.toPx() else 0.85.dp.toPx(),
        )
      }

      // LOD Pass 2: Painter's-sorted topic constellation stars (<= 1,000 stars, primitive insertion sort, zero boxing!)
      val tIdx = projected.topicIndices
      for (k in 1 until topicCount) {
        val cur = tIdx[k]
        val curD = depth[cur]
        var j = k - 1
        while (j >= 0 && depth[tIdx[j]] > curD) {
          tIdx[j + 1] = tIdx[j]
          j--
        }
        tIdx[j + 1] = cur
      }

      for (k in 0 until topicCount) {
        val idx = tIdx[k]
        val p = pts[idx]
        val dimmed = spotlightTopicId != null && p.topicId != spotlightTopicId
        val depthNorm = ((depth[idx] + 1.25f) / 2.5f).coerceIn(0f, 1f)
        val starR = (1.8f + 2.5f * depthNorm) * dpPx * scaleArr[idx].coerceIn(0.75f, 1.45f)
        val baseCol = observatoryColorFor(p.colorIndex)
        val starAlpha = if (dimmed) 0.15f else (0.55f + 0.45f * depthNorm).coerceIn(0.15f, 1f)
        val center = Offset(sx[idx], sy[idx])
        if (!dimmed) {
          drawCircle(
            color = baseCol.copy(alpha = starAlpha * 0.28f),
            radius = starR * 2.4f,
            center = center,
          )
        }
        drawCircle(
          color = baseCol.copy(alpha = starAlpha),
          radius = starR,
          center = center,
        )
        if (!dimmed && depthNorm > 0.55f) {
          drawCircle(
            color = Color(0xFFFFFDF5).copy(alpha = starAlpha * 0.72f),
            radius = starR * 0.42f,
            center = center,
          )
        }
      }

      // Concentric target reticle + 2-segment leader line for hovered star
      val hi = hoveredIdx
      if (hi != null && hi in pts.indices) {
        val p = pts[hi]
        val starPos = Offset(sx[hi], sy[hi])
        val accent = observatoryColorFor(p.colorIndex)
        drawCircle(color = accent.copy(alpha = 0.85f), radius = 10.dp.toPx(), center = starPos, style = Stroke(width = 1.5.dp.toPx()))
        drawCircle(color = Color.White.copy(alpha = 0.55f), radius = 16.dp.toPx(), center = starPos, style = Stroke(width = 1.dp.toPx()))
        val toRight = starPos.x < size.width * 0.62f
        val elbow = Offset(starPos.x + if (toRight) 28.dp.toPx() else -28.dp.toPx(), starPos.y - 22.dp.toPx())
        val end = Offset(elbow.x + if (toRight) 24.dp.toPx() else -24.dp.toPx(), elbow.y)
        drawLine(accent.copy(alpha = 0.75f), starPos, elbow, strokeWidth = 1.25.dp.toPx())
        drawLine(accent.copy(alpha = 0.75f), elbow, end, strokeWidth = 1.25.dp.toPx())
      }
    }

    // 2. Top Glass HUD Bar (clean observatory header — NO floating fps/on-device badge!)
    val hudShape = RoundedCornerShape(14.dp)
    Row(
      Modifier.align(Alignment.TopCenter)
        .padding(top = 18.dp, start = 20.dp, end = 20.dp)
        .fillMaxWidth()
        .clip(hudShape)
        .background(HudSurface)
        .border(1.dp, HudBorder, hudShape)
        .padding(horizontal = 16.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      BrandMark(size = 22.dp)
      Text(t("datamap_title"), style = SunType.Label, color = HudInk, maxLines = 1)
      if (projection != null) {
        val countsText = t(
          "datamap_counts",
          formatCount(projection.points.size),
          formatCount(projection.topics.size),
        )
        Text(countsText, style = SunType.Caption, color = Color(0xFFE8C56E), maxLines = 1)
      }
      Text(
        t("datamap_controls_hint"),
        style = SunType.Caption,
        color = HudInk2,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      HudPillButton(label = t("datamap_reset_view"), onClick = { orbitToTopic(null) })
      HudPillButton(label = t("datamap_close_esc"), onClick = onClose)
    }

    // 3. Loading / Error / Empty center card
    if (loading && projection == null) {
      Column(
        Modifier.align(Alignment.Center)
          .clip(RoundedCornerShape(14.dp))
          .background(HudSurface)
          .border(1.dp, HudBorder, RoundedCornerShape(14.dp))
          .padding(Sun.S20)
          .width(340.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Text(t("datamap_loading_title"), style = SunType.Heading, color = HudInk)
        Text(t("datamap_loading_body"), style = SunType.Caption, color = HudInk2)
        SunProgress(null, thickness = 6.dp)
      }
    } else if (error != null) {
      Column(
        Modifier.align(Alignment.Center)
          .clip(RoundedCornerShape(14.dp))
          .background(HudSurface)
          .border(1.dp, Color(0x66E88B7A), RoundedCornerShape(14.dp))
          .padding(Sun.S20)
          .width(360.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Text(error, style = SunType.Body, color = Color(0xFFE88B7A))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          HudPillButton(label = t("topics_refresh"), onClick = onRetry)
          HudPillButton(label = t("datamap_close_esc"), onClick = onClose)
        }
      }
    } else if (projection != null && projection.points.isEmpty()) {
      Column(
        Modifier.align(Alignment.Center)
          .clip(RoundedCornerShape(14.dp))
          .background(HudSurface)
          .border(1.dp, HudBorder, RoundedCornerShape(14.dp))
          .padding(Sun.S20)
          .width(360.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Text(t("datamap_empty_title"), style = SunType.Heading, color = HudInk)
        Text(t("datamap_empty_body"), style = SunType.Caption, color = HudInk2)
      }
    }

    // 4. Floating Hover Card anchored cleanly beside the hovered star
    val hIdx = hoveredIdx
    val pts = projection?.points
    if (hIdx != null && pts != null && hIdx in pts.indices && widthPx > 0f && heightPx > 0f) {
      val pt = pts[hIdx]
      val cx = widthPx * 0.5f
      val cy = heightPx * 0.52f
      val radius = minOf(widthPx, heightPx) * 0.36f * zoom.value
      val cosY = cos(yaw.value)
      val sinY = sin(yaw.value)
      val cosP = cos(pitch.value)
      val sinP = sin(pitch.value)
      val rx = pt.x * cosY + pt.z * sinY
      val rz1 = -pt.x * sinY + pt.z * cosY
      val ry = pt.y * cosP - rz1 * sinP
      val rz = pt.y * sinP + rz1 * cosP
      val persp = 3.1f / (3.1f - rz).coerceAtLeast(0.75f)
      val starX = cx + rx * radius * persp
      val starY = cy - ry * radius * persp
      val cardW = with(density) { 276.dp.toPx() }
      val cardH = with(density) { 126.dp.toPx() }
      val toRight = starX < widthPx * 0.62f
      val rawX = if (toRight) starX + with(density) { 56.dp.toPx() } else starX - with(density) { 56.dp.toPx() } - cardW
      val clampedX = rawX.coerceIn(16f, (widthPx - cardW - 16f).coerceAtLeast(16f))
      val clampedY = (starY - with(density) { 54.dp.toPx() }).coerceIn(
        with(density) { 80.dp.toPx() },
        (heightPx - cardH - with(density) { 88.dp.toPx() }).coerceAtLeast(80f),
      )
      DataMapHoverCard(
        point = pt,
        modifier = Modifier.offset { IntOffset(clampedX.roundToInt(), clampedY.roundToInt()) }.width(276.dp),
      )
    }

    // 5. Top-Right Spotlight Summary Card when a Topic Pill is active (with `Open in Topics →` bridge!)
    val activeChip = remember(projection, spotlightTopicId) {
      val id = spotlightTopicId ?: return@remember null
      projection?.topics?.firstOrNull { it.id == id }
    }
    if (activeChip != null) {
      val accent = observatoryColorFor(activeChip.colorIndex)
      val cardShape = RoundedCornerShape(13.dp)
      Column(
        Modifier.align(Alignment.TopEnd)
          .padding(top = 82.dp, end = 20.dp)
          .width(268.dp)
          .clip(cardShape)
          .background(HudSurface)
          .border(1.dp, accent.copy(alpha = 0.55f), cardShape)
          .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Box(Modifier.size(9.dp).clip(CircleShape).background(accent))
          Text(activeChip.name, style = SunType.Label, color = HudInk, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        Text(
          t("topics_card_counts", formatCount(activeChip.count), formatCount(activeChip.folderCount)),
          style = SunType.Caption,
          color = HudInk2,
          maxLines = 1,
        )
        Row(
          Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(accent.copy(alpha = 0.18f))
            .border(1.dp, accent.copy(alpha = 0.50f), RoundedCornerShape(9.dp))
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(role = Role.Button) { onOpenInTopics(activeChip.id) }
            .padding(horizontal = 12.dp, vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.Center,
        ) {
          Text(t("datamap_open_in_topics"), style = SunType.Label, color = accent, maxLines = 1)
        }
      }
    }

    // 6. Bottom Topic Pills Dock (top 12 constellations keep the dock sleek & scannable)
    val topicChips = projection?.topics.orEmpty().take(12)
    if (topicChips.isNotEmpty()) {
      val dockShape = RoundedCornerShape(13.dp)
      Row(
        Modifier.align(Alignment.BottomCenter)
          .padding(bottom = 18.dp, start = 20.dp, end = 20.dp)
          .clip(dockShape)
          .background(HudSurface)
          .border(1.dp, HudBorder, dockShape)
          .horizontalScroll(rememberScrollState())
          .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        TopicDockPill(
          label = t("datamap_all_topics"),
          count = null,
          dotColor = null,
          selected = spotlightTopicId == null,
          onClick = { orbitToTopic(null) },
        )
        topicChips.forEach { chip ->
          TopicDockPill(
            label = chip.name,
            count = chip.count,
            dotColor = observatoryColorFor(chip.colorIndex),
            selected = spotlightTopicId == chip.id,
            onClick = { orbitToTopic(if (spotlightTopicId == chip.id) null else chip) },
          )
        }
      }
    }
  }
}

@Composable
private fun DataMapHoverCard(point: DataMapPoint, modifier: Modifier = Modifier) {
  val hidden = trawl.desktop.privacy.LocalPreviewBlur.current.hides(point.file)
  val accent = observatoryColorFor(point.colorIndex)
  val cardShape = RoundedCornerShape(12.dp)
  Column(
    modifier.clip(cardShape)
      .background(HudSurface)
      .border(1.dp, accent.copy(alpha = 0.55f), cardShape)
      .padding(12.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Box(
        Modifier.size(28.dp).clip(RoundedCornerShape(7.dp)).background(accent.copy(alpha = 0.18f)),
        contentAlignment = Alignment.Center,
      ) {
        Icon(kindIcon(point.file.kind), contentDescription = null, tint = accent, modifier = Modifier.size(15.dp))
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(
          if (hidden) t("hidden_tile") else point.file.name,
          style = SunType.Label,
          color = HudInk,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        val subLine = buildList {
          if (!hidden) add(point.folderLabel)
          if (point.file.sizeBytes > 0L) add(formatBytes(point.file.sizeBytes))
        }.joinToString(" · ")
        if (subLine.isNotEmpty()) {
          Text(subLine, style = SunType.Caption, color = HudInk2, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      if (point.topicName != null) {
        Row(
          Modifier.clip(RoundedCornerShape(6.dp))
            .background(accent.copy(alpha = 0.16f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Box(Modifier.size(6.dp).clip(CircleShape).background(accent))
          Text(point.topicName, style = SunType.CaptionBold, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
      Text(kindShortLabel(point.file.kind), style = SunType.Caption, color = HudInk2, maxLines = 1)
    }
    Text(t("datamap_hover_hint"), style = SunType.Caption, color = HudInk2, maxLines = 1)
  }
}

@Composable
private fun HudPillButton(label: String, onClick: () -> Unit) {
  val shape = RoundedCornerShape(8.dp)
  Box(
    Modifier.clip(shape)
      .background(Color.White.copy(alpha = 0.07f))
      .border(1.dp, HudBorder, shape)
      .pointerHoverIcon(PointerIcon.Hand)
      .clickable(role = Role.Button, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 5.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(label, style = SunType.CaptionBold, color = HudInk, maxLines = 1)
  }
}

@Composable
private fun TopicDockPill(
  label: String,
  count: Int?,
  dotColor: Color?,
  selected: Boolean,
  onClick: () -> Unit,
) {
  val shape = RoundedCornerShape(9.dp)
  val borderColor = when {
    selected && dotColor != null -> dotColor
    selected -> Color(0xFFE8C56E)
    else -> Color.White.copy(alpha = 0.14f)
  }
  val bgColor = when {
    selected && dotColor != null -> dotColor.copy(alpha = 0.22f)
    selected -> Color(0xFFE8C56E).copy(alpha = 0.18f)
    else -> Color.White.copy(alpha = 0.04f)
  }
  Row(
    Modifier.clip(shape)
      .background(bgColor)
      .border(1.dp, borderColor, shape)
      .pointerHoverIcon(PointerIcon.Hand)
      .clickable(role = Role.Tab, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 5.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    if (dotColor != null) {
      Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
    }
    Text(label, style = SunType.CaptionBold, color = HudInk, maxLines = 1)
    if (count != null) {
      Text(formatCount(count), style = SunType.Caption, color = HudInk2, maxLines = 1)
    }
  }
}

/**
 * Builds a bounded QuickLook sibling list centered on the clicked star [idx] so:
 *  - Large constellations (`> 80` files) ALWAYS include the clicked file inside the returned window.
 *  - Ambient Milky Way clicks avoid copying `30,000` [IndexedFile]s into QuickLook.
 */
internal fun previewSiblingsFor(
  pts: List<DataMapPoint>,
  idx: Int,
  maxTopicSiblings: Int = 80,
): List<IndexedFile> {
  if (idx !in pts.indices) return emptyList()
  val target = pts[idx]
  val tid = target.topicId
  if (tid != null) {
    val topicFiles = ArrayList<IndexedFile>()
    var targetPos = -1
    for (i in pts.indices) {
      val p = pts[i]
      if (p.topicId == tid) {
        if (i == idx) targetPos = topicFiles.size
        topicFiles += p.file
      }
    }
    if (topicFiles.size <= maxTopicSiblings || targetPos < 0) return topicFiles
    val half = maxTopicSiblings / 2
    val maxStart = (topicFiles.size - maxTopicSiblings).coerceAtLeast(0)
    val start = (targetPos - half).coerceIn(0, maxStart)
    val endExclusive = (start + maxTopicSiblings).coerceAtMost(topicFiles.size)
    return topicFiles.subList(start, endExclusive)
  }
  val from = (idx - 12).coerceAtLeast(0)
  val to = (idx + 12).coerceAtMost(pts.lastIndex)
  return (from..to).map { pts[it].file }
}
