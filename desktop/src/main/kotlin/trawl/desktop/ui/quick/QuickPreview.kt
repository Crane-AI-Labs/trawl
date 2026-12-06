package trawl.desktop.ui.quick

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.craneai.findr.core.CalcResult
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.formatDuration
import com.craneai.findr.ui.theme.LocalSunlight
import trawl.desktop.PlayState
import trawl.desktop.VideoFrameState
import trawl.desktop.VideoStreamPlayer
import trawl.desktop.shell.QuickHit
import trawl.desktop.shell.QuickPreviewApi
import trawl.desktop.t
import trawl.desktop.ui.A11yIconButton
import trawl.desktop.ui.Icons
import trawl.desktop.ui.KindTile
import trawl.desktop.ui.PathText
import trawl.desktop.ui.PreviewFacts
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunType
import trawl.desktop.ui.SnippetText
import trawl.desktop.ui.a11yClickable
import trawl.desktop.ui.a11yLive
import trawl.desktop.ui.kindLabel
import com.craneai.findr.ui.common.formatBytes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What the preview draws large, chosen from the file's kind and whether the privacy blur is hiding it. Pure, so each case is a test. */
enum class PreviewShape {
  /** A picture the blur is hiding: only blurred pixels, no name, no text, no sound. */
  HIDDEN_PICTURE,
  PICTURE,
  /** A video: the frame at the moment the search matched, with a play button. */
  VIDEO,
  AUDIO,
  /** Anything with words: the matched text and the opening of the file. */
  DOCUMENT;

  companion object {
    fun of(kind: FileKind, hidden: Boolean): PreviewShape = when {
      PreviewFacts.isMedia(kind) -> if (hidden) HIDDEN_PICTURE else PICTURE
      kind == FileKind.VIDEO -> VIDEO
      kind == FileKind.AUDIO -> AUDIO
      else -> DOCUMENT
    }
  }
}

/** The words of [query] marked in [text] (case-blind), for the file's opening text. Pure. */
fun highlightTerms(text: String, query: String, style: SpanStyle): AnnotatedString {
  val words = query.split(Regex("\\s+")).map { it.trim() }.filter { it.length >= 2 }.distinct()
  if (words.isEmpty()) return AnnotatedString(text)
  val rx = Regex(words.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
  return buildAnnotatedString {
    var at = 0
    for (m in rx.findAll(text)) {
      if (m.range.first < at) continue
      append(text.substring(at, m.range.first))
      withStyle(style) { append(m.value) }
      at = m.range.last + 1
    }
    append(text.substring(at))
  }
}

/** The cap on the file's opening text drawn in the preview: a page, not the whole file. */
internal const val LEAD_CHARS = 1800

/** The largest side asked of a picture or frame. A frame is cached (a small LRU), so it is smaller than a picture. */
internal const val PICTURE_SIDE = 1400
internal const val FRAME_SIDE = 900

/**
 * The live concentric inline preview beside the list: the picture, the document's opening text with the match marked, a video's frame at the
 * moment the search matched with a play button, or an audio tile with the same, paired with a 1-click Copy text pill and a compact 2×2
 * metadata grid. A picture the blur is hiding is only ever asked for blurred, shows "hidden" for its name, and gets no text, metadata, or Copy text.
 */
@Composable
fun QuickPreview(
  hit: QuickHit, hidden: Boolean, query: String, preview: QuickPreviewApi, mod: String,
  onOpen: () -> Unit, onFolder: () -> Unit, onFull: () -> Unit, onClose: () -> Unit,
  modifier: Modifier = Modifier,
  onCopy: (() -> Unit)? = null,
  onCopyText: ((String?) -> Unit)? = null,
) {
  val tk = LocalSunlight.current
  val app = hit.app
  if (app != null) {
    AppQuickPreview(app, onClose, modifier)
    return
  }
  val f = hit.file
  val shape = PreviewShape.of(f.kind, hidden)
  val player = preview.player
  // Leaving this file (or the preview) ends any sound; switching files never auto-plays.
  DisposableEffect(f.id) { onDispose { player?.stop() } }
  val file = remember(f.id) { preview.fileOf(f) }
  val folder = remember(f.id) { PathText.tilde(file.parent.orEmpty()) }
  val cleanSnippet = remember(hit.snippet, hidden) {
    if (hidden) null else hit.snippet?.replace("«", "")?.replace("»", "")?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
  }
  val matchReason = remember(hit.snippet, f.name, f.kind, query) {
    when {
      query.isBlank() -> t("quick_match_recent")
      hit.snippet != null -> t("quick_match_text")
      f.name.contains(query.trim(), ignoreCase = true) -> t("quick_match_name")
      f.kind == FileKind.IMAGE || f.kind == FileKind.SCREENSHOT -> t("quick_match_visual")
      else -> t("quick_match_name")
    }
  }
  val modifiedLabel = remember(f.modifiedMillis, f.dateMillis) {
    val ms = (if (f.modifiedMillis > 0L) f.modifiedMillis else f.dateMillis).takeIf { it > 0L }
    if (ms == null) "—" else PREVIEW_DATE_FMT.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
  }

  Column(
    modifier.background(tk.paper2).semantics { contentDescription = t("quick_preview_label") }
      .padding(horizontal = Sun.S16, vertical = Sun.S12),
    verticalArrangement = Arrangement.spacedBy(Sun.S12),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Text(
        if (hidden) t("hidden_label") else f.name,
        style = SunType.PanelTitle,
        color = tk.ink,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      if (!hidden && onCopyText != null && cleanSnippet != null) {
        val pillShape = RoundedCornerShape(8.dp)
        Row(
          Modifier
            .clip(pillShape)
            .background(tk.paper)
            .border(Sun.Hairline, tk.line2, pillShape)
            .a11yClickable("${t("quick_copy_text")} ($mod⇧T)", pillShape) { onCopyText(cleanSnippet) }
            .padding(horizontal = Sun.S8, vertical = 5.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
          Icon(Icons.Copy, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(13.dp))
          Text(t("quick_copy_text"), style = SunType.CaptionBold, color = tk.ink)
          Text("$mod⇧T", style = SunType.Caption, color = tk.ink2)
        }
      }
      A11yIconButton(Icons.Close, t("quick_preview_close"), onClose)
    }
    Box(Modifier.weight(1f).fillMaxWidth()) {
      key(f.id) {
        when (shape) {
          PreviewShape.HIDDEN_PICTURE -> PictureBox(f, preview, blurred = true, note = t("quick_hidden_preview"))
          PreviewShape.PICTURE -> PictureBox(f, preview, blurred = false, note = null)
          PreviewShape.VIDEO, PreviewShape.AUDIO -> MediaBox(f, hit.startMs ?: 0L, hit.snippet, preview, shape == PreviewShape.VIDEO, Modifier.fillMaxSize(), onOpen = onOpen)
          PreviewShape.DOCUMENT -> TextBox(hit, query, preview)
        }
      }
    }
    if (!hidden) {
      PreviewMetaGrid(
        folder = folder.ifBlank { "—" },
        sizeAndKind = "${formatBytes(f.sizeBytes)} · ${kindLabel(f.kind)}",
        modified = modifiedLabel,
        whyMatched = matchReason,
      )
    }
  }
}

private val PREVIEW_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH)

@Composable
private fun PreviewMetaGrid(folder: String, sizeAndKind: String, modified: String, whyMatched: String) {
  val tk = LocalSunlight.current
  val cardShape = RoundedCornerShape(10.dp)
  Column(
    Modifier
      .fillMaxWidth()
      .clip(cardShape)
      .background(tk.paper)
      .border(Sun.Hairline, tk.line2, cardShape)
      .padding(horizontal = Sun.S12, vertical = Sun.S8),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
      MetaCell(t("fact_folder"), folder, Modifier.weight(1f))
      MetaCell(t("fact_size"), sizeAndKind, Modifier.weight(1f))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
      MetaCell(t("fact_modified"), modified, Modifier.weight(1f))
      MetaCell(t("quick_why_matched"), whyMatched, Modifier.weight(1f))
    }
  }
}

@Composable
private fun MetaCell(label: String, value: String, modifier: Modifier = Modifier) {
  val tk = LocalSunlight.current
  Column(modifier, verticalArrangement = Arrangement.spacedBy(1.dp)) {
    Text(label, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(value, style = SunType.CaptionBold, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
  }
}

/** Spotlight/Raycast-grade right-hand Calculator & Unit Converter Preview Card inside Quick Search. */
@Composable
fun CalcQuickPreview(
  calc: CalcResult,
  mod: String,
  copied: Boolean,
  onCopy: () -> Unit,
  onClose: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  Column(
    modifier
      .testTag("quick_calc_preview")
      .background(tk.paper2)
      .semantics { contentDescription = t("quick_calc_label") }
      .padding(horizontal = Sun.S16, vertical = Sun.S12),
    verticalArrangement = Arrangement.spacedBy(Sun.S12),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Text(
        t("quick_calc_label"),
        style = SunType.PanelTitle,
        color = tk.ink,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      A11yIconButton(Icons.Close, t("quick_preview_close"), onClose)
    }

    Box(frame(Modifier.weight(1f), tk), contentAlignment = Alignment.Center) {
      Column(
        Modifier.fillMaxWidth().padding(horizontal = Sun.S24, vertical = Sun.S20),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Sun.S12),
      ) {
        val badgeShape = RoundedCornerShape(10.dp)
        Box(
          Modifier
            .size(40.dp)
            .clip(badgeShape)
            .background(tk.marker.copy(alpha = 0.22f))
            .border(Sun.Hairline, tk.marker.copy(alpha = 0.70f), badgeShape),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            "=",
            style = SunType.Heading.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold),
            color = tk.ink,
          )
        }

        Text(
          calc.expression,
          style = SunType.BodyLarge,
          color = tk.ink2,
          textAlign = TextAlign.Center,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )

        SelectionContainer {
          Text(
            calc.formatted,
            style = SunType.Heading.copy(
              fontSize = 38.sp,
              lineHeight = 44.sp,
              fontWeight = FontWeight.Bold,
              fontFeatureSettings = "tnum",
            ),
            color = tk.ink,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }

        val detail = calc.detail
        if (!detail.isNullOrBlank()) {
          val detailShape = RoundedCornerShape(999.dp)
          Text(
            detail,
            style = SunType.CaptionBold.copy(fontFeatureSettings = "tnum"),
            color = tk.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
              .clip(detailShape)
              .background(tk.paper2)
              .border(Sun.Hairline, tk.line2, detailShape)
              .padding(horizontal = 10.dp, vertical = 4.dp),
          )
        }

        val btnShape = RoundedCornerShape(10.dp)
        val btnBg = if (copied) tk.good else tk.marker
        val btnFg = if (copied) tk.paper else tk.onMarker
        val btnLabel = if (copied) "✓ ${t("quick_calc_copied")}" else "↵ ${t("quick_calc_copy_result")}"
        Row(
          Modifier
            .testTag("quick_calc_copy_btn")
            .padding(top = Sun.S4)
            .clip(btnShape)
            .background(btnBg)
            .a11yClickable("$btnLabel ($mod C)", btnShape, onCopy)
            .padding(horizontal = Sun.S16, vertical = 9.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Text(
            btnLabel,
            style = SunType.Label.copy(fontWeight = FontWeight.Bold),
            color = btnFg,
            maxLines = 1,
          )
        }
      }
    }
  }
}

/** Clean, crash-proof side preview for installed desktop application rows (shows native icon, bundle ID, and location). */
@Composable
private fun AppQuickPreview(
  app: trawl.desktop.apps.AppEntry,
  onClose: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val folder = remember(app.path) { PathText.tilde(java.io.File(app.path).parent.orEmpty()) }
  Column(
    modifier.background(tk.paper2).semantics { contentDescription = t("quick_preview_label") }
      .padding(horizontal = Sun.S16, vertical = Sun.S12),
    verticalArrangement = Arrangement.spacedBy(Sun.S12),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Text(app.name, style = SunType.PanelTitle, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
      A11yIconButton(Icons.Close, t("quick_preview_close"), onClose)
    }
    Box(frame(Modifier.weight(1f), tk), contentAlignment = Alignment.Center) {
      Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
        AppIconThumb(app, 84.dp)
        Text(t("kind_app"), style = SunType.PanelDetail, color = tk.ink2)
      }
    }
    PreviewMetaGrid(
      folder = folder.ifBlank { "—" },
      sizeAndKind = t("kind_app"),
      modified = app.bundleId?.takeIf { it.isNotBlank() } ?: "—",
      whyMatched = t("badge_app"),
    )
  }
}

private fun frame(modifier: Modifier, tk: com.craneai.findr.ui.theme.SunlightTokens) =
  modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(tk.paper).border(Sun.Hairline, tk.line2, RoundedCornerShape(10.dp))

/** A picture, drawn to fit its box. [blurred] pictures only ever come back blurred. */
@Composable
private fun PictureBox(f: IndexedFile, preview: QuickPreviewApi, blurred: Boolean, note: String?) {
  val tk = LocalSunlight.current
  // Keyed mutableStateOf (never produceState!) guarantees switching files or toggling blur drops any prior bitmap immediately.
  var bmp by remember(f.id, blurred, f.modifiedMillis) { mutableStateOf<Loaded>(Loaded.Wait) }
  LaunchedEffect(f.id, blurred, f.modifiedMillis) {
    val loaded = preview.picture(f, PICTURE_SIDE, blurred)
    currentCoroutineContext().ensureActive()
    bmp = Loaded.of(loaded)
  }
  Box(frame(Modifier, tk), contentAlignment = Alignment.Center) {
    when (val shown = bmp) {
      is Loaded.Ready -> Image(
        shown.image, contentDescription = if (blurred) t("hidden_label") else f.name, modifier = Modifier.fillMaxSize().padding(Sun.S4), contentScale = ContentScale.Fit,
      )
      Loaded.Empty -> Note(Icons.Photo, t("preview_cannot_show"))
      Loaded.Wait -> Text(t("quick_preview_loading"), style = SunType.PanelDetail, color = tk.ink2)
    }
    if (note != null && bmp is Loaded.Ready) {
      Text(
        note, style = SunType.PanelDetail, color = tk.ink, textAlign = TextAlign.Center,
        modifier = Modifier.align(Alignment.BottomCenter).padding(Sun.S8).clip(RoundedCornerShape(8.dp)).background(tk.paper).padding(horizontal = Sun.S12, vertical = Sun.S4),
      )
    }
  }
}

/**
 * A video's live hardware-decoded frame stream synced to the playback/scrub position (or an audio tile), paired with an interactive
 * timeline scrubber showing start/end duration, a match-moment marker pin, and a live moving playhead.
 * Shared by Organize/Clean QuickLook, the main window's preview, and the quick panel.
 *
 * Frame updates (24-30 FPS) and playhead ticks (~25 Hz) are isolated into scoped sub-composables so playback never recomposes
 * surrounding text snippets, buttons, or QuickLook/Organize chrome.
 */
@Composable
fun MediaBox(
  f: IndexedFile,
  from: Long,
  snippetText: String?,
  preview: QuickPreviewApi,
  video: Boolean,
  modifier: Modifier = Modifier,
  onOpen: (() -> Unit)? = null,
) {
  val tk = LocalSunlight.current
  val player = preview.player
  val videoPlayer = preview.videoPlayer
  val file = remember(f.id) { preview.fileOf(f) }
  // Switching files stops any active audio/video playback immediately and leaves the next file Idle until Play is clicked.
  DisposableEffect(f.id, player, videoPlayer) {
    onDispose {
      videoPlayer?.stop()
      player?.stop()
    }
  }

  val durationMs = (f.durationMs ?: 0L).coerceAtLeast(0L)
  var seekMs by remember(f.id, from) { mutableStateOf(from.coerceAtLeast(0L)) }
  var userSeeked by remember(f.id, from) { mutableStateOf(false) }
  var stillFrame by remember(f.id, f.modifiedMillis) { mutableStateOf<Loaded>(if (video) Loaded.Wait else Loaded.Empty) }
  var fallbackPolling by remember(f.id, f.modifiedMillis) { mutableStateOf(false) }

  // Only changes on Play / Seek-while-playing / Stop / Done (0 recompositions/sec during steady playback).
  val rawSession = if (player != null) player.session.collectAsState().value else null
  val activeSession = rawSession?.takeIf { it.file.absolutePath == file.absolutePath }
  val streamingActive = video && activeSession != null

  // Start/restart the continuous 24-30 FPS hardware video stream on every play/seek session for this file.
  LaunchedEffect(f.id, video, activeSession?.id, videoPlayer) {
    if (!video) return@LaunchedEffect
    val s = activeSession
    if (s != null && videoPlayer != null && player != null) {
      fallbackPolling = false
      videoPlayer.start(
        file = file,
        fromMs = s.fromMs,
        spanMs = s.spanMs,
        clockMs = { player.livePositionMs(file) },
      )
    } else {
      videoPlayer?.stop()
      if (s != null && videoPlayer == null) fallbackPolling = true
    }
  }

  // Still frame loader for initial open & paused scrubbing (250 ms bucket; skipped while live hardware video is streaming).
  val pausedBucket = (seekMs / 250L) * 250L
  val latestPausedBucket = androidx.compose.runtime.rememberUpdatedState(pausedBucket)
  val latestStreaming = androidx.compose.runtime.rememberUpdatedState(streamingActive && !fallbackPolling)
  LaunchedEffect(f.id, f.modifiedMillis, video) {
    if (!video) { stillFrame = Loaded.Empty; return@LaunchedEffect }
    androidx.compose.runtime.snapshotFlow { latestPausedBucket.value }
      .conflate()
      .collect { bucket ->
        if (latestStreaming.value && stillFrame is Loaded.Ready) return@collect
        val next = preview.frame(f, bucket, FRAME_SIDE)
        currentCoroutineContext().ensureActive()
        if (next != null) {
          stillFrame = Loaded.Ready(next)
        } else if (stillFrame == Loaded.Wait) {
          stillFrame = Loaded.Empty
        }
      }
  }

  // Fallback still-frame poller ONLY when no continuous videoStream decoder is available (e.g. legacy mock/decoder).
  if (video && activeSession != null && fallbackPolling && player != null) {
    FallbackVideoFramePoller(
      f = f,
      file = file,
      durationMs = durationMs,
      player = player,
      preview = preview,
      onFrame = { bmp -> stillFrame = Loaded.Ready(bmp) },
    )
  }

  Column(modifier, verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
    Box(frame(Modifier.weight(1f), tk), contentAlignment = Alignment.Center) {
      VideoSurfaceBox(
        f = f,
        file = file,
        video = video,
        seekMs = seekMs,
        stillFrame = stillFrame,
        videoPlayer = videoPlayer,
        streamingActive = streamingActive,
        onUnsupported = { fallbackPolling = true },
      )
      // Corner expand button on videos so one click pops the clip straight into full native playback.
      if (video && onOpen != null) {
        Row(
          Modifier.align(Alignment.BottomStart).padding(Sun.S8).clip(RoundedCornerShape(8.dp))
            .background(tk.paper.copy(alpha = 0.90f)).border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp))
            .a11yClickable(t("action_open"), RoundedCornerShape(8.dp)) { videoPlayer?.stop(); player?.stop(); onOpen() }
            .padding(horizontal = Sun.S8, vertical = 4.dp),
          verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Icon(Icons.OpenInNew, contentDescription = null, tint = tk.ink, modifier = Modifier.size(14.dp))
          Text(t("action_open"), style = SunType.Caption, color = tk.ink)
        }
      }
      // Isolated timestamp badge: ticks independently from the 30 FPS video surface and surrounding preview chrome.
      MediaTimestampBadge(
        file = file,
        seekMs = seekMs,
        durationMs = durationMs,
        player = player,
        modifier = Modifier.align(Alignment.BottomEnd).padding(Sun.S8),
      )
    }
    val snippet = snippetText?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
    if (snippet != null) SnippetText(snippet, lines = 3, style = SunType.PanelDetail, modifier = Modifier.fillMaxWidth())
    if (durationMs > 0L) {
      MediaTimelineHost(
        file = file,
        seekMs = seekMs,
        durationMs = durationMs,
        matchMs = from.takeIf { it > 0L && it <= durationMs },
        player = player,
        onSeek = { targetMs, isPlayingNow ->
          seekMs = targetMs
          userSeeked = true
          if (isPlayingNow && player != null) {
            player.play(file, targetMs, allowSilentVideo = video, durationMs = durationMs)
          }
        },
        onJumpToMatch = { matchPos, isPlayingNow ->
          seekMs = matchPos
          userSeeked = false
          if (isPlayingNow && player != null) {
            player.play(file, trawl.desktop.PreviewPlayer.matchPlayStartMs(matchPos), allowSilentVideo = video, durationMs = durationMs)
          }
        },
      )
    }
    PlayBar(
      preview = preview,
      f = f,
      from = seekMs,
      playFrom = if (userSeeked) seekMs else trawl.desktop.PreviewPlayer.matchPlayStartMs(seekMs),
      allowSilentVideo = video,
      durationMs = durationMs,
    )
  }
}

/** Isolated 24-30 FPS video frame canvas: collecting [VideoStreamPlayer.state] here avoids recomposing controls or chrome. */
@Composable
private fun VideoSurfaceBox(
  f: IndexedFile,
  file: java.io.File,
  video: Boolean,
  seekMs: Long,
  stillFrame: Loaded,
  videoPlayer: VideoStreamPlayer?,
  streamingActive: Boolean,
  onUnsupported: () -> Unit,
) {
  val tk = LocalSunlight.current
  val streamState = if (video && videoPlayer != null) videoPlayer.state.collectAsState().value else VideoFrameState.Idle
  LaunchedEffect(streamState, file.absolutePath) {
    if (streamState is VideoFrameState.Unsupported && streamState.filePath == file.absolutePath) {
      onUnsupported()
    }
  }
  val liveFrame = (streamState as? VideoFrameState.Frame)?.takeIf {
    streamingActive && it.filePath == file.absolutePath
  }
  when {
    liveFrame != null -> Image(
      bitmap = liveFrame.image,
      contentDescription = t("quick_frame_at", formatDuration(liveFrame.ptsMs)),
      modifier = Modifier.fillMaxSize().padding(Sun.S4),
      contentScale = ContentScale.Fit,
    )
    stillFrame is Loaded.Ready -> Image(
      bitmap = stillFrame.image,
      contentDescription = t("quick_frame_at", formatDuration(seekMs)),
      modifier = Modifier.fillMaxSize().padding(Sun.S4),
      contentScale = ContentScale.Fit,
    )
    stillFrame == Loaded.Wait && video -> Text(t("quick_preview_loading"), style = SunType.PanelDetail, color = tk.ink2)
    else -> KindTile(f.kind, 72.dp, fileName = f.name)
  }
}

/** Isolated corner timestamp pill: collects [PreviewPlayer.state] without recomposing the video surface or snippet. */
@Composable
private fun MediaTimestampBadge(
  file: java.io.File,
  seekMs: Long,
  durationMs: Long,
  player: trawl.desktop.PreviewPlayer?,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val rawState = if (player != null) player.state.collectAsState().value else PlayState.Idle
  val playerFile = if (player != null) player.activeFile.collectAsState().value else null
  val playState = if (playerFile != null && playerFile.absolutePath == file.absolutePath) rawState else PlayState.Idle
  val activeMs = when (playState) {
    is PlayState.Playing -> (playState.fromMs + playState.elapsedMs).let { pos -> if (durationMs > 0L) pos.coerceIn(0L, durationMs) else pos }
    else -> seekMs
  }
  val playing = playState is PlayState.Loading || playState is PlayState.Playing
  if (durationMs > 0L || activeMs > 0L) {
    val stamp = if (durationMs > 0L) "${formatDuration(activeMs)} / ${formatDuration(durationMs)}" else formatDuration(activeMs)
    Text(
      stamp,
      style = SunType.Caption,
      color = if (playing) tk.focus else tk.ink,
      modifier = modifier.clip(RoundedCornerShape(6.dp))
        .background(tk.paper.copy(alpha = 0.88f)).border(Sun.Hairline, tk.line2, RoundedCornerShape(6.dp))
        .padding(horizontal = Sun.S8, vertical = 2.dp),
    )
  }
}

/** Isolated scrubber host: collects [PreviewPlayer.state] at ~25 Hz without recomposing the video surface or snippet. */
@Composable
private fun MediaTimelineHost(
  file: java.io.File,
  seekMs: Long,
  durationMs: Long,
  matchMs: Long?,
  player: trawl.desktop.PreviewPlayer?,
  onSeek: (targetMs: Long, playing: Boolean) -> Unit,
  onJumpToMatch: (matchMs: Long, playing: Boolean) -> Unit,
) {
  val rawState = if (player != null) player.state.collectAsState().value else PlayState.Idle
  val playerFile = if (player != null) player.activeFile.collectAsState().value else null
  val playState = if (playerFile != null && playerFile.absolutePath == file.absolutePath) rawState else PlayState.Idle
  val playing = playState is PlayState.Loading || playState is PlayState.Playing
  val activeMs = when (playState) {
    is PlayState.Playing -> (playState.fromMs + playState.elapsedMs).let { pos -> if (durationMs > 0L) pos.coerceIn(0L, durationMs) else pos }
    else -> seekMs
  }
  MediaTimeline(
    currentMs = activeMs,
    durationMs = durationMs,
    matchMs = matchMs,
    playing = playing,
    onSeek = { targetMs -> onSeek(targetMs, playing) },
    onJumpToMatch = { matchPos -> onJumpToMatch(matchPos, playing) },
  )
}

/** Fallback poller used only when a custom/mock decoder does not implement continuous [MediaDecoder.videoStream]. */
@Composable
private fun FallbackVideoFramePoller(
  f: IndexedFile,
  file: java.io.File,
  durationMs: Long,
  player: trawl.desktop.PreviewPlayer,
  preview: QuickPreviewApi,
  onFrame: (ImageBitmap) -> Unit,
) {
  val rawState by player.state.collectAsState()
  val playerFile by player.activeFile.collectAsState()
  val playState = if (playerFile?.absolutePath == file.absolutePath) rawState else PlayState.Idle
  val activeMs = when (playState) {
    is PlayState.Playing -> (playState.fromMs + playState.elapsedMs).let { pos -> if (durationMs > 0L) pos.coerceIn(0L, durationMs) else pos }
    else -> 0L
  }
  val bucket = (activeMs / 250L) * 250L
  val latestBucket = androidx.compose.runtime.rememberUpdatedState(bucket)
  LaunchedEffect(f.id, f.modifiedMillis) {
    var lastBucket = -1L
    androidx.compose.runtime.snapshotFlow { latestBucket.value }
      .conflate()
      .collect { b ->
        if (lastBucket >= 0L && b <= lastBucket) return@collect
        val next = preview.frame(f, b, FRAME_SIDE)
        currentCoroutineContext().ensureActive()
        if (next != null) {
          lastBucket = b
          onFrame(next)
        }
      }
  }
}

/** Interactive timeline track showing full duration, match-moment pin, and live playhead position; click anywhere to seek. */
@Composable
private fun MediaTimeline(
  currentMs: Long,
  durationMs: Long,
  matchMs: Long?,
  playing: Boolean,
  onSeek: (Long) -> Unit,
  onJumpToMatch: (Long) -> Unit = onSeek,
) {
  val tk = LocalSunlight.current
  val fraction = (currentMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
  val matchFraction = matchMs?.let { (it.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) }
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Box(
      Modifier.fillMaxWidth().height(20.dp).pointerHoverIcon(PointerIcon.Hand).pointerInput(durationMs, onSeek) {
        detectTapGestures { offset ->
          val w = size.width.toFloat().coerceAtLeast(1f)
          val f = (offset.x / w).coerceIn(0f, 1f)
          onSeek((f * durationMs).toLong())
        }
      },
      contentAlignment = Alignment.Center,
    ) {
      Canvas(Modifier.fillMaxWidth().height(16.dp)) {
        val trackH = 5.dp.toPx()
        val cy = size.height / 2f
        val r = CornerRadius(trackH / 2f, trackH / 2f)
        // Full track background
        drawRoundRect(color = tk.line2.copy(alpha = 0.5f), topLeft = Offset(0f, cy - trackH / 2f), size = Size(size.width, trackH), cornerRadius = r)
        // Elapsed / current position fill
        val headX = (fraction * size.width).coerceIn(0f, size.width)
        val fillColor = if (playing) tk.focus else tk.ink2
        if (headX > 0f) {
          drawRoundRect(color = fillColor, topLeft = Offset(0f, cy - trackH / 2f), size = Size(headX, trackH), cornerRadius = r)
        }
        // Match-moment marker pin (shows where the matched passage sits inside the whole video/audio track)
        if (matchFraction != null) {
          val mx = (matchFraction * size.width).coerceIn(2.dp.toPx(), size.width - 2.dp.toPx())
          drawRoundRect(
            color = tk.focus,
            topLeft = Offset(mx - 1.5.dp.toPx(), cy - 6.dp.toPx()),
            size = Size(3.dp.toPx(), 12.dp.toPx()),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
          )
        }
        // Playhead knob
        drawCircle(color = if (playing) tk.focus else tk.ink, radius = 5.5.dp.toPx(), center = Offset(headX.coerceIn(5.5.dp.toPx(), (size.width - 5.5.dp.toPx()).coerceAtLeast(5.5.dp.toPx())), cy))
      }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
      Text(formatDuration(currentMs), style = SunType.Caption, color = if (playing) tk.focus else tk.ink2)
      if (matchMs != null) {
        Text(
          t("badge_at_time", formatDuration(matchMs)),
          style = SunType.Caption,
          color = tk.focus,
          modifier = Modifier.pointerHoverIcon(PointerIcon.Hand).pointerInput(matchMs, onJumpToMatch) { detectTapGestures { onJumpToMatch(matchMs) } },
        )
      }
      Text(formatDuration(durationMs), style = SunType.Caption, color = tk.ink2)
    }
  }
}

/** Play from a moment, with what it is doing said in words. Hidden when this computer has no player. */
@Composable
fun PlayBar(
  preview: QuickPreviewApi,
  f: IndexedFile,
  from: Long,
  playFrom: Long = from,
  allowSilentVideo: Boolean = false,
  durationMs: Long = 0L,
) {
  val tk = LocalSunlight.current
  val player = preview.player ?: return
  val file = remember(f.id) { preview.fileOf(f) }
  val rawState by player.state.collectAsState()
  val playerFile by player.activeFile.collectAsState()
  val state = if (playerFile?.absolutePath == file.absolutePath) rawState else PlayState.Idle
  val playing = state is PlayState.Loading || state is PlayState.Playing
  val status = when (val s = state) {
    PlayState.Idle -> ""
    PlayState.Loading -> t("quick_play_loading")
    is PlayState.Playing -> t("quick_play_playing", formatDuration(s.fromMs), formatDuration(s.elapsedMs))
    PlayState.Done -> t("quick_play_done")
    PlayState.Failed -> t("quick_play_failed")
  }
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
    val label = if (playing) t("quick_play_stop") else t("quick_play_from", formatDuration(from))
    Row(
      Modifier.clip(RoundedCornerShape(24.dp)).background(tk.paper).border(Sun.Hairline, tk.line2, RoundedCornerShape(24.dp))
        .a11yClickable(label, RoundedCornerShape(24.dp)) {
          if (playing) player.stop() else player.play(file, playFrom, allowSilentVideo = allowSilentVideo, durationMs = durationMs)
        }
        .padding(horizontal = Sun.S16, vertical = Sun.S8),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8),
    ) {
      Icon(if (playing) Icons.Pause else Icons.Play, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.Icon))
      Text(label, style = SunType.Label, color = tk.ink)
    }
    Text(status, style = SunType.PanelDetail, color = tk.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).a11yLive())
  }
}

/** A document: the matched passage with the match marked, then structured JSON/CSV/Excel/code or soft-wrapped Markdown/prose with query words marked. */
@Composable
private fun TextBox(hit: QuickHit, query: String, preview: QuickPreviewApi) {
  val tk = LocalSunlight.current
  val f = hit.file
  val snippet = hit.snippet?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
  val structuredKind = remember(f.name) { trawl.desktop.ui.StructuredKind.of(f.name) }
  val isMarkdown = remember(f.name) { trawl.desktop.ui.StructuredKind.isMarkdown(f.name) }
  val richBody = structuredKind.usesHorizontalScroll || isMarkdown
  // Strictly keyed mutableStateOf (never produceState!) guarantees switching PDFs or documents NEVER freezes the previous page or bleeds text.
  var lead by remember(f.id, f.modifiedMillis, structuredKind) { mutableStateOf<Loaded.Lead?>(null) }
  LaunchedEffect(f.id, f.modifiedMillis, structuredKind) {
    val raw = if (trawl.desktop.ui.StructuredKind.isPlainDiskText(f.name)) {
      val disk = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { trawl.desktop.ui.readDiskPreviewText(preview.fileOf(f)) }.getOrNull()
      }
      disk ?: preview.lead(f)
    } else {
      preview.lead(f)
    }
    currentCoroutineContext().ensureActive()
    lead = Loaded.Lead(raw?.trim()?.take(if (richBody) 12_000 else LEAD_CHARS)?.takeIf { it.isNotBlank() })
  }
  val pdfFile = remember(f.id, f.uri, f.sensitive) { if (f.kind == FileKind.PDF && !f.sensitive) preview.fileOf(f) else null }
  var pdfBmp by remember(f.id, pdfFile, f.modifiedMillis) {
    mutableStateOf(pdfFile?.let { trawl.desktop.PdfThumbs.peek(it, 1, side = 560, modifiedMillis = f.modifiedMillis) })
  }
  LaunchedEffect(f.id, pdfFile, f.modifiedMillis) {
    if (pdfBmp != null || pdfFile == null) return@LaunchedEffect
    val rendered = trawl.desktop.PdfThumbs.loadSuspend(pdfFile, 1, side = 560, modifiedMillis = f.modifiedMillis)
    currentCoroutineContext().ensureActive()
    pdfBmp = rendered
  }
  Box(frame(Modifier, tk)) {
    key(f.id) {
      Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
        val pageImg = pdfBmp
        if (pageImg != null) {
          Box(
            Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(8.dp))
              .background(androidx.compose.ui.graphics.Color.White)
              .border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
          ) {
            Image(pageImg, contentDescription = f.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp))
          }
        }
        if (snippet != null) {
          Text(t("quick_matched_text"), style = SunType.CaptionBold, color = tk.ink2)
          SelectionContainer(Modifier.fillMaxWidth()) {
            SnippetText(snippet, lines = if (richBody) 5 else 12, style = SunType.BodyLarge, modifier = Modifier.fillMaxWidth())
          }
        }
        val body = lead?.text
        when {
          lead == null -> if (snippet == null && pageImg == null) Text(t("quick_preview_loading"), style = SunType.PanelDetail, color = tk.ink2)
          body != null && (body != snippet || richBody) -> {
            if (snippet != null) Text(t("quick_file_start"), style = SunType.CaptionBold, color = tk.ink2, modifier = Modifier.padding(top = Sun.S4))
            val rendered = trawl.desktop.ui.StructuredContentView(fileName = f.name, rawText = body, query = query, maxLines = 36)
            if (!rendered) {
              SelectionContainer(Modifier.fillMaxWidth()) {
                Text(
                  highlightTerms(body, query, SpanStyle(background = tk.marker, color = tk.onMarker, fontWeight = FontWeight.Bold)),
                  style = SunType.BodyLarge,
                  color = tk.ink,
                  softWrap = true,
                  modifier = Modifier.fillMaxWidth(),
                )
              }
            }
          }
          snippet == null && pageImg == null -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
            KindTile(f.kind, 48.dp, fileName = f.name)
            Text(t("quick_no_text"), style = SunType.Body, color = tk.ink2)
          }
        }
      }
    }
  }
}

@Composable
private fun Note(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
  val tk = LocalSunlight.current
  Column(Modifier.padding(Sun.S24), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
    Icon(icon, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(32.dp))
    Text(text, style = SunType.Body, color = tk.ink2, textAlign = TextAlign.Center)
  }
}

/** A picture on its way: not asked yet, asked and empty, or here. */
private sealed interface Loaded {
  data object Wait : Loaded
  data object Empty : Loaded
  class Ready(val image: ImageBitmap) : Loaded
  class Lead(val text: String?)

  companion object { fun of(b: ImageBitmap?): Loaded = if (b == null) Empty else Ready(b) }
}
