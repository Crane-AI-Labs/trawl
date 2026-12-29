package trawl.desktop.ui.quick

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.craneai.findr.core.CalcResult
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.PrivateLook
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.theme.LocalSunlight
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import trawl.desktop.InlineQueryFilters
import trawl.desktop.Os
import trawl.desktop.apps.AppEntry
import trawl.desktop.apps.AppIconCache
import trawl.desktop.privacy.PreviewBlur
import trawl.desktop.privacy.PrivateThumbnails
import trawl.desktop.shell.QuickHit
import trawl.desktop.shell.QuickKey
import trawl.desktop.shell.QuickPanelState
import trawl.desktop.t
import trawl.desktop.tn
import trawl.desktop.ui.A11yIconButton
import trawl.desktop.ui.Badge
import trawl.desktop.ui.BrandMark
import trawl.desktop.ui.Icons
import trawl.desktop.ui.KeyCap
import trawl.desktop.ui.KindTile
import trawl.desktop.ui.PathText
import trawl.desktop.ui.SnippetText
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunDivider
import trawl.desktop.ui.SunPanel
import trawl.desktop.ui.SunType
import trawl.desktop.ui.a11yClickable
import trawl.desktop.ui.a11yLabel
import trawl.desktop.ui.a11yLive
import trawl.desktop.ui.dragFiles
import trawl.desktop.ui.kindLabel

private val WHITESPACE = Regex("\\s+")
private val PANEL_SHAPE = RoundedCornerShape(SunPanel.Corner)
private val SQUARE_SHAPE = RoundedCornerShape(0.dp)
private val ROW_SHAPE = RoundedCornerShape(10.dp)
private val THUMB_SHAPE = RoundedCornerShape(SunPanel.ThumbRadius)
private val CHIP_SHAPE = RoundedCornerShape(8.dp)
private val SHORT_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)

/** Formats any active inline `type:` / `ext:` query filter as a compact localized pill label (null when none active). */
internal fun quickInlineFilterLabel(parsed: InlineQueryFilters.Parsed): String? {
  if (!parsed.hasInlineFilter) return null
  val parts = ArrayList<String>(2)
  when {
    parsed.appsOnly -> parts += t("filter_apps")
    parsed.screenshotOnly -> parts += t("kind_screenshot")
    parsed.kindFilter == com.craneai.findr.core.KindFilter.PHOTOS -> parts += t("filter_photos")
    parsed.kindFilter == com.craneai.findr.core.KindFilter.VIDEOS -> parts += t("filter_videos")
    parsed.kindFilter == com.craneai.findr.core.KindFilter.DOCUMENTS -> parts += t("filter_documents")
    parsed.kindFilter == com.craneai.findr.core.KindFilter.AUDIO -> parts += t("filter_audio")
  }
  if (parsed.extensions.isNotEmpty()) {
    parts += parsed.extensions.sorted().joinToString(", ") { ".$it" }
  }
  return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * Quick Search Widget v2 keybindings (pure, tested without a window):
 * - `Enter` -> ALWAYS open the highlighted (#1) hit directly ([QuickKey.OPEN])
 * - `Cmd+Enter` (Mac) / `Ctrl+Enter` (Win/Linux) -> explicit opt-in handoff to full Trawl Main Window ([QuickKey.OPEN_FULL_SEARCH])
 * - `Cmd+R` / `Ctrl+R` -> Reveal in Finder / Explorer ([QuickKey.SHOW_IN_FOLDER])
 * - `Cmd+Shift+C` / `Ctrl+Shift+C` -> Copy absolute file path ([QuickKey.COPY_PATH])
 * - `Cmd+Shift+T` / `Ctrl+Shift+T` -> Copy OCR / matched text ([QuickKey.COPY_TEXT])
 * - `Cmd+C` / `Ctrl+C` (when query blank / row navigated) -> Copy file ([QuickKey.COPY])
 * - `Tab` / `Cmd+P` / `Ctrl+P` / `Cmd+Y` / `Ctrl+Y` -> Toggle inline split preview pane ([QuickKey.TOGGLE_PREVIEW])
 * - `Space` (when query blank or row navigated): native Quick Look on macOS when split preview is already open, else toggles inline preview
 * - `Cmd+Shift+Y` / `Ctrl+Shift+Y` -> Native macOS Quick Look ([QuickKey.FULL_PREVIEW])
 * - `Esc` -> Closes Quick Look if open, else dismisses Quick Search immediately ([QuickKey.CLOSE])
 */
fun quickKeyFor(
  key: Key, down: Boolean, ctrl: Boolean, meta: Boolean, os: Os,
  shift: Boolean = false, queryBlank: Boolean = false, previewOpen: Boolean = false,
  rowSelected: Boolean = false, calcSelected: Boolean = false,
  codePoint: Int = 0, imeComposing: Boolean = false,
): QuickKey? {
  if (!down) return null
  val mod = if (os == Os.MAC) meta else ctrl
  if (imeComposing && !mod && (key == Key.Escape || key == Key.Enter || key == Key.NumPadEnter)) return null
  val isPhysicalY = key == Key.Y || (mod && trawl.desktop.ui.PhysicalKeyFallback.shortcutKeyFor(codePoint, hasCommandModifier = true) == trawl.desktop.ui.K.LETTER_Y)
  return when {
    key == Key.DirectionDown -> QuickKey.DOWN
    key == Key.DirectionUp -> QuickKey.UP
    key == Key.PageDown -> QuickKey.LAST
    key == Key.PageUp -> QuickKey.FIRST
    key == Key.Escape -> QuickKey.CLOSE
    key == Key.Enter || key == Key.NumPadEnter -> when {
      mod -> QuickKey.OPEN_FULL_SEARCH
      shift -> QuickKey.OPEN_TOP
      else -> QuickKey.OPEN
    }
    key == Key.R -> if (mod && !shift) QuickKey.SHOW_IN_FOLDER else null
    key == Key.C -> when {
      mod && shift -> QuickKey.COPY_PATH
      mod && (queryBlank || rowSelected || calcSelected) -> QuickKey.COPY
      else -> null
    }
    key == Key.T -> if (mod && shift) QuickKey.COPY_TEXT else null
    key == Key.Tab -> if (!ctrl && !meta && !shift) QuickKey.TOGGLE_PREVIEW else null
    key == Key.P -> if (mod && !shift) QuickKey.TOGGLE_PREVIEW else null
    isPhysicalY -> if (mod) (if (shift) QuickKey.FULL_PREVIEW else QuickKey.TOGGLE_PREVIEW) else null
    key == Key.Spacebar -> if ((queryBlank || rowSelected) && !mod) QuickKey.TOGGLE_PREVIEW else null
    else -> null
  }
}

private fun KeyEvent.toQuickKey(
  os: Os,
  queryBlank: Boolean,
  previewOpen: Boolean,
  rowSelected: Boolean,
  calcSelected: Boolean = false,
): QuickKey? =
  quickKeyFor(key, type == KeyEventType.KeyDown, isCtrlPressed, isMetaPressed, os, isShiftPressed, queryBlank, previewOpen, rowSelected, calcSelected)

/**
 * Quick Search Widget v2:
 * - State 1 (Empty / Summon Pill): Frameless `680 × 58 dp` floating command bar (`BrandMark` + hero query + inline filter chips + `Esc`).
 * - State 2 (Active Query / Results): Calm `880 × 528 dp` unified split command frame (Left `404 dp` list with crisp `50 dp` rows and
 *   `3 dp` left Sun-Gold selection bar + Right `476 dp` concentric live preview with `Copy text ⌘⇧T` + clean `42 dp` Bottom Action Bar).
 */
@Composable
fun QuickPanel(
  state: QuickPanelState, os: Os, shortcut: String?, focusNonce: Int = 0, modifier: Modifier = Modifier, focusKick: Int = 0, inset: Dp = SunPanel.ShadowInset,
  /** Whether the blur is on (the setting and the Privacy pack). A picture that looks private is then shown blurred, with no name and no excerpt. */
  blurOn: Boolean = false,
  /** A click in the transparent margin around the panel (outside the card) calls this; the window passes "hide". */
  onDismiss: (() -> Unit)? = null,
  /** When true (transparent floating window), smoothly animates card size & optical-center Y inside one fixed bounding canvas (0 fps idle). */
  animatedCanvas: Boolean = false,
  /** Disables the 180 ms transition when system Reduce Motion is enabled or while the overlay is hidden. */
  reduceMotion: Boolean = false,
) {
  val locked by state.locked.collectAsState()
  val blur = remember(blurOn) { PreviewBlur(enabled = blurOn, allowReveal = { false }, threshold = PrivateLook.THRESHOLD) }
  val tk = LocalSunlight.current
  val query by state.query.collectAsState()
  val hits by state.hits.collectAsState()
  val calc by state.calc.collectAsState()
  val answered by state.answered.collectAsState()
  val elapsedMs by state.searchElapsedMs.collectAsState()
  val refining by state.refining.collectAsState()
  val previewing by state.previewing.collectAsState()
  val expanded by state.expanded.collectAsState()
  val copiedTick by state.copiedTick.collectAsState()
  val calcCopiedTick by state.calcCopiedTick.collectAsState()
  var copiedFlash by remember { mutableStateOf(false) }
  LaunchedEffect(copiedTick) {
    if (copiedTick == 0) return@LaunchedEffect
    copiedFlash = true
    delay(1500)
    copiedFlash = false
  }
  var calcCopiedFlash by remember { mutableStateOf(false) }
  LaunchedEffect(calcCopiedTick) {
    if (calcCopiedTick == 0) return@LaunchedEffect
    calcCopiedFlash = true
    delay(1500)
    calcCopiedFlash = false
  }
  val toastEntry by state.toastMessage.collectAsState()
  var toastFlash by remember { mutableStateOf<String?>(null) }
  LaunchedEffect(toastEntry) {
    val msg = toastEntry?.second ?: return@LaunchedEffect
    toastFlash = msg
    delay(2000)
    toastFlash = null
  }
  val focus = remember { FocusRequester() }
  var fieldFocused by remember { mutableStateOf(false) }
  LaunchedEffect(focusNonce, focusKick) {
    withFrameNanos { }
    for (waitMs in longArrayOf(0L, 40L, 100L, 220L)) {
      if (waitMs > 0L) delay(waitMs)
      runCatching { focus.requestFocus() }
      if (fieldFocused) break
    }
  }
  LaunchedEffect(previewing) {
    if (!previewing) {
      withFrameNanos { }
      runCatching { focus.requestFocus() }
    }
  }

  val floating = inset > 0.dp
  val shape = if (floating) PANEL_SHAPE else SQUARE_SHAPE
  val isCompact = QuickPanelState.isCompact(query, locked, expanded)
  val mod = if (os == Os.MAC) "⌘" else "Ctrl"
  val activeCalc = if (locked) null else calc

  BoxWithConstraints(
    modifier.fillMaxSize()
      .then(if (floating) Modifier.background(SunPanel.MarginScrim) else Modifier)
      .then(if (floating && onDismiss != null) Modifier.pointerInput(onDismiss) { detectTapGestures { onDismiss() } } else Modifier)
      .padding(inset),
    contentAlignment = if (animatedCanvas) Alignment.TopCenter else Alignment.TopStart,
  ) {
    val canvasW = maxWidth
    val canvasH = maxHeight
    val wantsSplit = previewing && !locked && !isCompact && (hits.isNotEmpty() || activeCalc != null) && canvasW >= 760.dp
    val targetW = if (animatedCanvas) {
      when {
        isCompact -> minOf(trawl.desktop.shell.QuickPanelSizing.COMPACT_WIDTH.dp, canvasW)
        wantsSplit -> minOf(trawl.desktop.shell.QuickPanelSizing.PREVIEW_WIDTH.dp, canvasW)
        else -> minOf(trawl.desktop.shell.QuickPanelSizing.LIST_WIDTH.dp, canvasW)
      }
    } else canvasW
    val targetH = if (animatedCanvas) {
      if (isCompact) minOf(trawl.desktop.shell.QuickPanelSizing.COMPACT_HEIGHT.dp, canvasH) else canvasH
    } else canvasH
    val targetTop = if (animatedCanvas && isCompact) {
      trawl.desktop.shell.QuickPanelSizing.compactTopOffset(canvasH.value.toInt(), targetH.value.toInt()).dp
    } else 0.dp

    // Keyed strictly on `focusNonce`: EVERY new summon constructs fresh Animatables initialized synchronously
    // to `(targetW, targetH, targetTop)` on Frame 0 so a hidden previous expanded session (`cardTop == 0.dp`)
    // can NEVER flash at the top of the canvas on re-open. Typing while open keeps `focusNonce` stable and
    // smoothly animates outward over 180 ms (settling to strictly 0 fps idle).
    val cardWAnim = remember(focusNonce) { Animatable(targetW, Dp.VectorConverter) }
    val cardHAnim = remember(focusNonce) { Animatable(targetH, Dp.VectorConverter) }
    val cardTopAnim = remember(focusNonce) { Animatable(targetTop, Dp.VectorConverter) }
    LaunchedEffect(focusNonce, targetW, targetH, targetTop, animatedCanvas, reduceMotion) {
      if (!animatedCanvas || reduceMotion) {
        cardWAnim.snapTo(targetW)
        cardHAnim.snapTo(targetH)
        cardTopAnim.snapTo(targetTop)
      } else {
        val spec = tween<Dp>(durationMillis = 180, easing = FastOutSlowInEasing)
        coroutineScope {
          launch { if (cardWAnim.targetValue != targetW) cardWAnim.animateTo(targetW, spec) }
          launch { if (cardHAnim.targetValue != targetH) cardHAnim.animateTo(targetH, spec) }
          launch { if (cardTopAnim.targetValue != targetTop) cardTopAnim.animateTo(targetTop, spec) }
        }
      }
    }

    val cardModifier = if (animatedCanvas) {
      Modifier.padding(top = cardTopAnim.value).size(cardWAnim.value, cardHAnim.value)
    } else {
      Modifier.fillMaxSize()
    }

    BoxWithConstraints(
      cardModifier
        .testTag("quick_panel_card")
        .then(if (floating) Modifier.shadow(SunPanel.Elevation, shape, clip = false, ambientColor = SunPanel.ShadowAmbient, spotColor = SunPanel.ShadowSpot) else Modifier)
        .clip(shape)
        .pointerInput(Unit) { detectTapGestures { } }
        .background(tk.paper)
        .border(if (floating) SunPanel.Edge else Sun.Border, tk.line2, shape)
        .onPreviewKeyEvent { e ->
          e.toQuickKey(os, query.isBlank(), previewing, state.userSelectedRow.value, state.isCalcSelectedNow)?.let { k ->
            when (k) {
              QuickKey.FULL_PREVIEW -> { state.fullPreview { blur.hides(it) }; true }
              QuickKey.COPY -> { state.copy { blur.hides(it) }; true }
              QuickKey.COPY_PATH -> { state.copyPath { blur.hides(it) }; true }
              QuickKey.COPY_TEXT -> { state.copyText(hides = { blur.hides(it) }); true }
              else -> state.onKey(k)
            }
          } ?: false
        },
    ) {
      val panelMaxWidth = maxWidth
      val canSplitWidth = panelMaxWidth >= 760.dp
      val split = previewing && !locked && !isCompact && (hits.isNotEmpty() || activeCalc != null) && canSplitWidth

      Column(Modifier.fillMaxSize()) {
        // Frameless 70 dp hero command bar
        Row(
          Modifier
            .fillMaxWidth()
            .height(SunPanel.Field)
            .padding(start = 20.dp, end = 14.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          BrandMark(28.dp)
          Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            val queryStyle = SunType.Heading.copy(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Normal)
            if (query.isEmpty()) {
              Text(
                t("quick_placeholder"),
                style = queryStyle,
                color = tk.ink2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            BasicTextField(
              value = query,
              onValueChange = state::setQuery,
              singleLine = true,
              textStyle = queryStyle.copy(color = tk.ink),
              cursorBrush = SolidColor(tk.marker),
              modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focus)
                .onFocusChanged { fieldFocused = it.isFocused }
                .a11yLabel(t("quick_hint")),
            )
          }

          // Inline quick filter pills (PDF, Photos, Last 7d)
          if (!locked && panelMaxWidth >= 560.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
              QuickFilterChip(
                label = t("quick_filter_pdf"),
                active = QuickPanelState.hasInlineFilterToken(query, "ext:pdf"),
                onClick = { state.toggleInlineFilter("ext:pdf"); runCatching { focus.requestFocus() } },
              )
              QuickFilterChip(
                label = t("quick_filter_photos"),
                active = QuickPanelState.hasInlineFilterToken(query, "type:photo"),
                onClick = { state.toggleInlineFilter("type:photo"); runCatching { focus.requestFocus() } },
              )
              QuickFilterChip(
                label = t("quick_filter_last7d"),
                active = QuickPanelState.hasInlineFilterToken(query, "last 7 days"),
                onClick = { state.toggleInlineFilter("last 7 days"); runCatching { focus.requestFocus() } },
              )
            }
          }

          if (query.isNotEmpty()) {
            A11yIconButton(Icons.Close, t("quick_clear"), { state.setQuery(""); runCatching { focus.requestFocus() } })
          } else {
            KeyCap("Esc")
          }
        }

        if (!isCompact) {
          SunDivider()
          val toast = toastFlash
          val headerText = when {
            locked -> t("quick_locked")
            toast != null -> toast
            copiedFlash -> tn("copied_files", 1, "1")
            activeCalc != null && hits.isEmpty() -> t("quick_calc_label").uppercase(Locale.getDefault())
            answered == null -> if (activeCalc != null) t("quick_calc_label").uppercase(Locale.getDefault()) else ""
            query.isBlank() -> if (hits.isEmpty()) "" else t("quick_recent_header")
            answered != query -> if (activeCalc != null) t("quick_calc_label").uppercase(Locale.getDefault()) else ""
            hits.isEmpty() -> t("quick_none", query.trim())
            hits.all { it.isApp } -> tn("quick_apps", hits.size, hits.size).uppercase(Locale.getDefault())
            else -> t("quick_best_matches")
          }
          val hiddenN = remember(hits, locked, blur) { if (locked) 0 else QuickHidden.count(hits.map { it.file }, blur) }
          val inlineFilterPill = remember(query, locked) { if (locked) null else quickInlineFilterLabel(InlineQueryFilters.parse(query)) }
          val countAndTiming = remember(hits.size, elapsedMs, query, answered) {
            if (hits.isEmpty() || answered != query) null
            else if (elapsedMs != null) "${hits.size} · ${t("quick_timing_ms", elapsedMs!!)}"
            else "${hits.size}"
          }

          QuickResultsBody(
            state = state,
            hits = hits,
            calc = activeCalc,
            calcCopiedFlash = calcCopiedFlash,
            locked = locked,
            split = split,
            blur = blur,
            os = os,
            query = query,
            headerText = headerText,
            countAndTiming = countAndTiming,
            refining = refining && !locked && hits.isNotEmpty() && answered == query,
            inlineFilterPill = inlineFilterPill,
            hiddenN = hiddenN,
            modifier = Modifier.weight(1f).fillMaxWidth(),
          )

          SunDivider()
          QuickBottomActionBar(
            state = state,
            os = os,
            mod = mod,
            shortcut = shortcut,
            elapsedMs = elapsedMs,
            query = query,
            answered = answered,
            split = split,
            locked = locked,
            hits = hits,
            calc = activeCalc,
            calcCopiedFlash = calcCopiedFlash,
            blur = blur,
          )
        }
      }
    }
  }
}

@Composable
private fun QuickFilterChip(label: String, active: Boolean, onClick: () -> Unit) {
  val tk = LocalSunlight.current
  val bg = if (active) tk.marker.copy(alpha = 0.20f) else tk.paper2
  val border = if (active) tk.marker else tk.line2
  val fg = if (active) tk.ink else tk.ink2
  Box(
    Modifier
      .clip(CHIP_SHAPE)
      .background(bg)
      .border(Sun.Hairline, border, CHIP_SHAPE)
      .a11yClickable(label, CHIP_SHAPE, onClick)
      .padding(horizontal = 9.dp, vertical = 4.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(label, style = SunType.CaptionBold, color = fg, maxLines = 1)
  }
}

/**
 * Clean `42 dp` Bottom Action Bar:
 * - Left: subtle emerald dot + search timing (`14 ms`, NO `"Offline"` word!) + clickable `⌘↵ Open all in Trawl` pill.
 * - Right: primary gold-accent `↵ Open` · `Space Quick Look` / `Tab Preview` · `⌘⇧C Copy path` · `⌘R Reveal`.
 */
@Composable
private fun QuickBottomActionBar(
  state: QuickPanelState,
  os: Os,
  mod: String,
  shortcut: String?,
  elapsedMs: Long?,
  query: String,
  answered: String?,
  split: Boolean,
  locked: Boolean,
  hits: List<QuickHit>,
  calc: CalcResult?,
  calcCopiedFlash: Boolean,
  blur: PreviewBlur,
) {
  val tk = LocalSunlight.current
  val selectedIdx by state.selected.collectAsState()
  val userSelected by state.userSelectedRow.collectAsState()
  val calcSelected = !locked && calc != null && selectedIdx == 0
  val hitOffset = if (calc != null) 1 else 0
  val activeHit = if (calcSelected) null else hits.getOrNull(selectedIdx - hitOffset)
  val activeHidden = activeHit != null && !activeHit.isApp && blur.hides(activeHit.file)
  val hasHit = !locked && activeHit != null
  val topAppReady = QuickPanelState.willQuickLaunchTopApp(query, answered, hits, userSelected)
  val rowHighlighted = !state.hasFullSearchHandoff || split || userSelected || topAppReady || query.isBlank()
  val typingSearchAll = !locked && !calcSelected && !rowHighlighted && query.isNotBlank() && state.hasFullSearchHandoff

  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 42.dp)
      .background(tk.paper2)
      .padding(horizontal = Sun.S16, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(Sun.S12),
  ) {
    // Left cluster: timing (or active shortcut when idle — NEVER "Offline") + Open all in Trawl (when a row/calc is selected)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Box(Modifier.size(6.dp).clip(CircleShape).background(tk.good))
      val leftMeta = when {
        elapsedMs != null -> t("quick_timing_ms", elapsedMs)
        shortcut != null -> shortcut
        else -> null
      }
      if (leftMeta != null) {
        Text(leftMeta, style = SunType.Caption, color = tk.ink2, maxLines = 1)
      }
      if (state.hasFullSearchHandoff && !locked && !typingSearchAll) {
        val pillShape = RoundedCornerShape(7.dp)
        Row(
          Modifier
            .testTag("quick_open_all_btn")
            .clip(pillShape)
            .background(tk.paper)
            .border(Sun.Hairline, tk.line2, pillShape)
            .a11yClickable("${t("quick_open_all")} ($mod↵)", pillShape) { state.openFullSearch() }
            .padding(horizontal = 8.dp, vertical = 4.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
          Text("$mod↵", style = SunType.CaptionBold, color = tk.ink2)
          Text(t("quick_open_all"), style = SunType.CaptionBold, color = tk.ink, maxLines = 1)
        }
      }
    }

    Spacer(Modifier.weight(1f))

    // Right cluster: dynamic keyboard-first action hints (all clickable & screen-reader named)
    if (calcSelected) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FooterActionPill(
          keyCap = if (calcCopiedFlash) "✓" else "↵",
          label = if (calcCopiedFlash) t("quick_calc_copied") else t("quick_calc_copy_action"),
          primary = true,
          onClick = { state.copyCalc() },
        )
        FooterActionPill(
          keyCap = "${mod}C",
          label = t("quick_calc_copy_action"),
          primary = false,
          onClick = { state.copyCalc() },
        )
        FooterActionPill(
          keyCap = "Tab",
          label = t("quick_action_preview"),
          primary = false,
          onClick = state::togglePreview,
        )
      }
    } else if (typingSearchAll) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FooterActionPill(
          keyCap = "↵",
          label = t("quick_action_search_all"),
          primary = true,
          onClick = state::openFullSearch,
        )
        if (hits.isNotEmpty()) {
          FooterActionPill(
            keyCap = "↓",
            label = t("quick_action_select"),
            primary = false,
            onClick = { state.onKey(QuickKey.DOWN) },
          )
          FooterActionPill(
            keyCap = "⇧↵",
            label = t("quick_action_open_top"),
            primary = false,
            onClick = state::openTop,
          )
        }
      }
    } else if (hasHit) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FooterActionPill(
          keyCap = "↵",
          label = t("quick_action_open"),
          primary = true,
          onClick = state::open,
        )
        FooterActionPill(
          keyCap = "Space",
          label = t("quick_action_preview"),
          primary = false,
          onClick = state::togglePreview,
        )
        if (!activeHidden) {
          FooterActionPill(
            keyCap = "$mod⇧C",
            label = t("quick_action_copy_path"),
            primary = false,
            onClick = { state.copyPath { blur.hides(it) } },
          )
        }
        FooterActionPill(
          keyCap = "${mod}R",
          label = t("quick_action_reveal"),
          primary = false,
          onClick = state::showInFolder,
        )
      }
    } else if (!split) {
      Text("Esc", style = SunType.Caption, color = tk.ink2)
    }
  }
}

@Composable
private fun FooterActionPill(keyCap: String, label: String, primary: Boolean, onClick: () -> Unit) {
  val tk = LocalSunlight.current
  val pillShape = RoundedCornerShape(7.dp)
  val bg = if (primary) tk.marker else Color.Transparent
  val fg = if (primary) tk.onMarker else tk.ink2
  val keyFg = if (primary) tk.onMarker else tk.ink
  Row(
    Modifier
      .clip(pillShape)
      .background(bg)
      .a11yClickable("$label ($keyCap)", pillShape, onClick)
      .padding(horizontal = if (primary) 8.dp else 5.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Text(keyCap, style = SunType.CaptionBold, color = keyFg, maxLines = 1)
    Text(label, style = if (primary) SunType.CaptionBold else SunType.Caption, color = fg, maxLines = 1)
  }
}

/**
 * Isolates `state.selected` reads from the outer [QuickPanel] so Up/Down arrow presses recompose only the two rows whose selection changed
 * (and the preview pane if open), never the search field, header, or unrelated rows.
 */
@Composable
private fun QuickResultsBody(
  state: QuickPanelState,
  hits: List<QuickHit>,
  calc: CalcResult?,
  calcCopiedFlash: Boolean,
  locked: Boolean,
  split: Boolean,
  blur: PreviewBlur,
  os: Os,
  query: String,
  headerText: String,
  countAndTiming: String?,
  refining: Boolean,
  inlineFilterPill: String?,
  hiddenN: Int,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val list = rememberLazyListState()
  val selectedState = state.selected.collectAsState()
  val userSelectedState = state.userSelectedRow.collectAsState()
  val answered by state.answered.collectAsState()
  val showImplicitFileRow = !state.hasFullSearchHandoff || split || query.isBlank() ||
    QuickPanelState.willQuickLaunchTopApp(query, answered, hits, userSelectedState.value)
  val latestHits by rememberUpdatedState(hits)
  val latestCalc by rememberUpdatedState(calc)
  var userScrolledViewport by remember { mutableStateOf(false) }
  var programmaticScroll by remember { mutableStateOf(false) }
  var syncedHits by remember { mutableStateOf<List<QuickHit>>(emptyList()) }

  DisposableEffect(state, list) {
    state.viewportState = { userScrolledViewport to list.firstVisibleItemIndex }
    onDispose { state.viewportState = { false to 0 } }
  }

  LaunchedEffect(list) {
    snapshotFlow { Triple(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset, list.isScrollInProgress) }
      .distinctUntilChanged()
      .collect { (idx, off, _) ->
        if (!programmaticScroll && latestHits === syncedHits) {
          userScrolledViewport = idx > 0 || off > 0
        }
      }
  }

  LaunchedEffect(answered) {
    userScrolledViewport = false
    if (latestHits.isNotEmpty() && !state.userSelectedRow.value) {
      programmaticScroll = true
      try { list.scrollToItem(0) } finally { programmaticScroll = false }
    }
  }

  // Rule A: Whenever `hits` updates (including Stage 1 -> Stage 2 for the SAME `answered` query!) while the user has
  // neither navigated nor manually scrolled away, snap back to index 0 so Compose's `key = h.file.id`
  // scroll-anchor preservation NEVER silently drifts the viewport down leaving index 0 off-screen.
  LaunchedEffect(hits) {
    if (hits.isEmpty()) {
      userScrolledViewport = false
    } else if (!state.userSelectedRow.value && !userScrolledViewport) {
      programmaticScroll = true
      try { list.scrollToItem(0) } finally { programmaticScroll = false }
    }
    syncedHits = hits
  }

  // Smart keep-in-view scrolling on Up/Down/PageUp/PageDown
  LaunchedEffect(state) {
    kotlinx.coroutines.flow.combine(state.selected, state.userSelectedRow) { sel, userSel -> sel to userSel }.collect { (sel, _) ->
      val totalCount = (if (latestCalc != null) 1 else 0) + latestHits.size
      if (totalCount == 0) return@collect
      val target = sel.coerceIn(0, totalCount - 1)
      val info = list.layoutInfo
      val item = info.visibleItemsInfo.firstOrNull { it.index == target }
      val top = info.viewportStartOffset
      val bottom = info.viewportEndOffset
      programmaticScroll = true
      try {
        when {
          item == null -> {
            val lastVis = info.visibleItemsInfo.lastOrNull()
            if (lastVis != null && target > lastVis.index) {
              val avgRowH = info.visibleItemsInfo.map { it.size }.average().toInt().coerceAtLeast(48)
              val viewportH = (bottom - top).coerceAtLeast(avgRowH)
              list.scrollToItem(target, scrollOffset = -(viewportH - avgRowH).coerceAtLeast(0))
            } else {
              list.scrollToItem(target)
            }
          }
          item.offset < top + 2 -> list.scrollBy((item.offset - top - 4).toFloat())
          item.offset + item.size > bottom - 2 -> list.scrollBy((item.offset + item.size - bottom + 4).toFloat())
        }
      } finally {
        programmaticScroll = false
      }
    }
  }

  Row(modifier) {
    Column(if (split) Modifier.width(SunPanel.ListBesidePreview).fillMaxHeight() else Modifier.weight(1f).fillMaxHeight()) {
      // Compact uppercase section header (`BEST MATCHES` + count/timing + active filter / hidden pills)
      Row(
        Modifier
          .fillMaxWidth()
          .padding(start = Sun.S16, end = Sun.S12, top = 8.dp, bottom = 4.dp)
          .heightIn(min = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        Text(
          headerText,
          style = SunType.CaptionBold.copy(letterSpacing = 0.6.sp),
          color = tk.ink2,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f).a11yLive(),
        )
        if (inlineFilterPill != null) QuickFilterPill(inlineFilterPill)
        if (hiddenN > 0) QuickHiddenPill(hiddenN)
        if (countAndTiming != null) {
          Text(countAndTiming, style = SunType.Caption, color = tk.ink2, maxLines = 1)
        }
        if (refining) {
          Text(
            "· ${t("quick_refining")}",
            style = SunType.Caption,
            color = tk.ink2,
            maxLines = 1,
            modifier = Modifier.testTag("quick_refining_indicator"),
          )
        }
      }

      Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
          Modifier.fillMaxSize(),
          state = list,
          contentPadding = PaddingValues(start = 8.dp, end = 12.dp, top = 2.dp, bottom = 6.dp),
        ) {
          if (!locked && calc != null) {
            item(key = "quick_calc_row", contentType = "calc") {
              QuickCalcRowSlot(calc, selectedState, split, calcCopiedFlash, state)
            }
          }
          if (!locked) {
            val offset = if (calc != null) 1 else 0
            itemsIndexed(hits, key = { _, h -> h.file.id }, contentType = { _, h -> if (h.isApp) "app" else h.file.kind }) { i, hit ->
              QuickRowSlot(i + offset, hit, selectedState, userSelectedState, showImplicitFileRow, !hit.isApp && blur.hides(hit.file), state, blur)
            }
          }
        }
        if (!locked && (hits.isNotEmpty() || calc != null)) {
          VerticalScrollbar(
            rememberScrollbarAdapter(list),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = Sun.S4, horizontal = 2.dp),
            style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.45f), hoverColor = tk.ink2),
          )
        }
      }
    }

    if (split) {
      Box(Modifier.width(1.dp).fillMaxHeight().background(tk.line2))
      QuickPreviewSlot(hits, calc, calcCopiedFlash, selectedState, blur, query, state, os, Modifier.weight(1f).fillMaxHeight())
    }
  }
}

@Composable
private fun QuickRowSlot(
  index: Int,
  hit: QuickHit,
  selectedState: State<Int>,
  userSelectedState: State<Boolean>,
  showImplicitFileRow: Boolean,
  hidden: Boolean,
  state: QuickPanelState,
  blur: PreviewBlur,
) {
  val isSelected by remember(index, selectedState, userSelectedState, showImplicitFileRow) {
    derivedStateOf { (userSelectedState.value || showImplicitFileRow) && selectedState.value == index }
  }
  var menuOffset by remember(hit.file.id) { mutableStateOf<IntOffset?>(null) }
  Box(Modifier.fillMaxWidth()) {
    QuickRow(
      hit = hit,
      selected = isSelected,
      hidden = hidden,
      onClick = { state.openAt(index) },
      onSecondaryClick = if (!hit.isApp && !hidden) { pos ->
        state.select(index)
        menuOffset = pos
      } else null,
    )
    val anchor = menuOffset
    if (anchor != null && !hit.isApp && !hidden) {
      QuickFileMenu(
        hit = hit,
        anchor = anchor,
        state = state,
        blur = blur,
        onDismiss = { menuOffset = null },
      )
    }
  }
}

@Composable
private fun QuickFileMenu(
  hit: QuickHit,
  anchor: IntOffset,
  state: QuickPanelState,
  blur: PreviewBlur,
  onDismiss: () -> Unit,
) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(10.dp)
  val rowShape = RoundedCornerShape(7.dp)
  val provider = remember(anchor) {
    object : PopupPositionProvider {
      override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = (anchorBounds.left + anchor.x).coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        val y = (anchorBounds.top + anchor.y).coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0))
        return IntOffset(x, y)
      }
    }
  }
  val mcpOn = state.mcpEnabled() && !trawl.desktop.mcp.McpPrivacy.isExcluded(hit.file)
  val mcpAllowed = if (mcpOn) state.isMcpAccessible(hit.file) else false

  @Composable
  fun QuickMenuItem(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val hov by src.collectIsHoveredAsState()
    Row(
      Modifier.fillMaxWidth()
        .clip(rowShape)
        .pointerHoverIcon(PointerIcon.Hand)
        .hoverable(src)
        .background(if (hov) tk.paper2 else Color.Transparent, rowShape)
        .clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 32.dp)
        .padding(horizontal = Sun.S12, vertical = Sun.S4),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(icon, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.IconSmall))
      Spacer(Modifier.width(Sun.S12))
      Text(label, style = SunType.Body, color = tk.ink)
    }
  }

  Popup(popupPositionProvider = provider, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
    Column(
      Modifier.widthIn(min = 210.dp).width(IntrinsicSize.Max)
        .clip(shape).background(tk.paper).border(Sun.Border, tk.line, shape).padding(Sun.S4),
    ) {
      QuickMenuItem(t("action_open"), Icons.OpenInNew) { onDismiss(); state.open() }
      QuickMenuItem(t("action_show_folder"), Icons.FolderOpen) { onDismiss(); state.showInFolder() }
      QuickMenuItem(t("action_copy"), Icons.Copy) { onDismiss(); state.copy { blur.hides(it) } }
      QuickMenuItem(t("quick_action_copy_path"), Icons.Copy) { onDismiss(); state.copyPath { blur.hides(it) } }
      if (!hit.snippet.isNullOrBlank()) {
        QuickMenuItem(t("quick_copy_text"), Icons.Copy) { onDismiss(); state.copyText(hides = { blur.hides(it) }) }
      }
      if (mcpOn) {
        QuickMenuItem(
          if (mcpAllowed) t("mcp_action_hide") else t("mcp_action_share"),
          if (mcpAllowed) Icons.Lock else Icons.Plug,
        ) {
          onDismiss()
          state.toggleMcpAccess(hit.file)
        }
      }
    }
  }
}

@Composable
private fun QuickCalcRowSlot(
  calc: CalcResult,
  selectedState: State<Int>,
  split: Boolean,
  copied: Boolean,
  state: QuickPanelState,
) {
  val isSelected by remember(selectedState) {
    derivedStateOf { selectedState.value == 0 }
  }
  if (!split) {
    QuickCalcFullWidthCard(
      calc = calc,
      selected = isSelected,
      copied = copied,
      onCopy = { state.copyCalc() },
    )
  } else {
    QuickCalcRow(
      calc = calc,
      selected = isSelected,
      onClick = { state.openAt(0) },
    )
  }
}

/**
 * Rich full-width Sun-Gold Instant Answer Card shown at the top of the 720 dp list when the optional
 * side preview pane is closed, so math & unit conversions feel instant with 1-click Copy.
 */
@Composable
private fun QuickCalcFullWidthCard(
  calc: CalcResult,
  selected: Boolean,
  copied: Boolean,
  onCopy: () -> Unit,
) {
  val tk = LocalSunlight.current
  val cardShape = RoundedCornerShape(12.dp)
  val pillShape = RoundedCornerShape(8.dp)
  Row(
    Modifier
      .testTag("quick_calc_row")
      .fillMaxWidth()
      .padding(vertical = 4.dp, horizontal = 4.dp)
      .clip(cardShape)
      .background(if (selected) tk.paper2 else tk.paper)
      .border(Sun.Hairline, if (selected) tk.marker.copy(alpha = 0.85f) else tk.line2, cardShape)
      .a11yClickable(t("quick_calc_row_a11y", calc.expression, calc.formatted), cardShape, onCopy)
      .semantics { this.selected = selected }
      .padding(start = 6.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Box(
      Modifier
        .width(3.dp)
        .height(40.dp)
        .clip(RoundedCornerShape(2.dp))
        .background(if (selected) tk.marker else Color.Transparent),
    )
    Box(
      Modifier
        .size(42.dp)
        .clip(THUMB_SHAPE)
        .background(tk.marker.copy(alpha = 0.22f))
        .border(Sun.Hairline, tk.marker.copy(alpha = 0.65f), THUMB_SHAPE),
      contentAlignment = Alignment.Center,
    ) {
      Text("=", style = SunType.Heading.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold), color = tk.ink)
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        calc.expression,
        style = SunType.Caption.copy(fontSize = 13.sp, lineHeight = 17.sp),
        color = tk.ink2,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          calc.formatted,
          style = SunType.Display.copy(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
          color = tk.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false),
        )
        val detail = calc.detail
        if (detail != null) {
          Text(
            detail,
            style = SunType.CaptionBold.copy(fontFeatureSettings = "tnum"),
            color = tk.ink2,
            maxLines = 1,
            modifier = Modifier
              .clip(RoundedCornerShape(6.dp))
              .background(tk.paper)
              .border(Sun.Hairline, tk.line2, RoundedCornerShape(6.dp))
              .padding(horizontal = 7.dp, vertical = 2.dp),
          )
        }
      }
    }
    val btnBg = if (copied) tk.good else tk.marker
    val btnFg = if (copied) tk.paper else tk.onMarker
    Row(
      Modifier
        .testTag("quick_calc_copy_btn")
        .clip(pillShape)
        .background(btnBg)
        .a11yClickable(if (copied) t("quick_calc_copied") else t("quick_calc_copy_result"), pillShape, onCopy)
        .padding(horizontal = 12.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
      Text(
        if (copied) "✓ ${t("quick_calc_copied")}" else "↵ ${t("quick_calc_copy_action")}",
        style = SunType.CaptionBold,
        color = btnFg,
        maxLines = 1,
      )
    }
  }
}

@Composable
private fun QuickCalcRow(
  calc: CalcResult,
  selected: Boolean,
  onClick: () -> Unit,
) {
  val tk = LocalSunlight.current
  val source = remember { MutableInteractionSource() }
  val hovered by source.collectIsHoveredAsState()
  Row(
    Modifier
      .testTag("quick_calc_row")
      .fillMaxWidth()
      .padding(vertical = 1.dp)
      .heightIn(min = SunPanel.Row)
      .clip(ROW_SHAPE)
      .hoverable(source)
      .background(
        when {
          selected -> tk.paper2
          hovered -> tk.paper2.copy(alpha = 0.55f)
          else -> Color.Transparent
        },
        ROW_SHAPE,
      )
      .a11yClickable(t("quick_calc_row_a11y", calc.expression, calc.formatted), ROW_SHAPE, onClick)
      .semantics { this.selected = selected }
      .padding(start = 4.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      Modifier
        .width(3.dp)
        .height(28.dp)
        .clip(RoundedCornerShape(2.dp))
        .background(if (selected) tk.marker else Color.Transparent),
    )
    Spacer(Modifier.width(8.dp))
    Box(
      Modifier
        .size(SunPanel.Thumb)
        .clip(THUMB_SHAPE)
        .background(tk.marker.copy(alpha = 0.22f))
        .border(Sun.Hairline, tk.marker.copy(alpha = 0.65f), THUMB_SHAPE),
      contentAlignment = Alignment.Center,
    ) {
      Text(
        "=",
        style = SunType.Heading.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
        color = tk.ink,
      )
    }
    Spacer(Modifier.width(10.dp))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        calc.formatted,
        style = SunType.Label.copy(fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
        color = tk.ink,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        calc.expression,
        style = SunType.Caption.copy(fontSize = 13.sp, lineHeight = 17.sp),
        color = tk.ink2,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    Spacer(Modifier.width(8.dp))
    Text(
      t("quick_calc_label"),
      style = SunType.Caption,
      color = tk.ink2.copy(alpha = 0.85f),
      maxLines = 1,
    )
  }
}

@Composable
private fun QuickPreviewSlot(
  hits: List<QuickHit>,
  calc: CalcResult?,
  calcCopiedFlash: Boolean,
  selectedState: State<Int>,
  blur: PreviewBlur,
  query: String,
  state: QuickPanelState,
  os: Os,
  modifier: Modifier = Modifier,
) {
  val mod = if (os == Os.MAC) "⌘" else "Ctrl"
  if (calc != null && selectedState.value == 0) {
    CalcQuickPreview(
      calc = calc,
      mod = mod,
      copied = calcCopiedFlash,
      onCopy = { state.copyCalc() },
      onClose = state::closePreview,
      modifier = modifier,
    )
    return
  }
  val hitIdx = selectedState.value - (if (calc != null) 1 else 0)
  val shown = hits.getOrNull(hitIdx.coerceIn(0, (hits.size - 1).coerceAtLeast(0))) ?: return
  QuickPreview(
    shown, blur.hides(shown.file), query, state.preview, mod,
    onOpen = state::open,
    onFolder = state::showInFolder,
    onFull = { state.fullPreview { blur.hides(it) } },
    onClose = state::closePreview,
    modifier = modifier,
    onCopy = { state.copy { blur.hides(it) } },
    onCopyText = { text -> state.copyText(explicitText = text, hides = { blur.hides(it) }) },
  )
}

/** The folder a hit lives in, as a person says it ("~/Documents/Tax"), from the file's real location rather than the folder it was found under. */
internal fun quickFolder(uri: String, fallback: String): String =
  runCatching { File(java.net.URI(uri)).parent }.getOrNull()?.let { PathText.tilde(it) }?.takeIf { it.isNotBlank() } ?: fallback

@Composable
private fun QuickRow(
  hit: QuickHit,
  selected: Boolean,
  hidden: Boolean,
  onClick: () -> Unit,
  onSecondaryClick: ((IntOffset) -> Unit)? = null,
) {
  val tk = LocalSunlight.current
  val app = hit.app
  val where = remember(hit.file.uri, hit.file.relativePath, app?.path) {
    if (app != null) PathText.tilde(File(app.path).parent.orEmpty())
    else quickFolder(hit.file.uri, hit.file.relativePath.substringBeforeLast('/', ""))
  }
  val shortFolder = remember(where) {
    where.trimEnd('/').substringAfterLast('/', where)
  }
  val shortDate = remember(hit.file.modifiedMillis, hit.file.dateMillis, app) {
    if (app != null) t("badge_app")
    else {
      val ms = (if (hit.file.modifiedMillis > 0L) hit.file.modifiedMillis else hit.file.dateMillis).takeIf { it > 0L }
      if (ms != null) SHORT_DATE_FMT.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
      else formatBytes(hit.file.sizeBytes)
    }
  }
  val source = remember { MutableInteractionSource() }
  val hovered by source.collectIsHoveredAsState()
  val kind = hit.file.kind
  val snippet = remember(hit.snippet, hidden, app) {
    if (hidden || app != null) null else hit.snippet?.replace(WHITESPACE, " ")?.trim()?.takeIf { it.isNotBlank() }
  }
  val secondaryCb by rememberUpdatedState(onSecondaryClick)

  Row(
    Modifier
      .fillMaxWidth()
      .padding(vertical = 1.dp)
      .heightIn(min = SunPanel.Row)
      .clip(ROW_SHAPE)
      .hoverable(source)
      .background(
        when {
          selected -> tk.paper2
          hovered -> tk.paper2.copy(alpha = 0.55f)
          else -> Color.Transparent
        },
        ROW_SHAPE,
      )
      .then(
        if (onSecondaryClick != null) {
          Modifier.pointerInput(hit.file.id) {
            awaitEachGesture {
              val down = awaitFirstDown(requireUnconsumed = false)
              if (currentEvent.buttons.isSecondaryPressed) {
                down.consume()
                secondaryCb?.invoke(IntOffset(down.position.x.toInt(), down.position.y.toInt()))
              }
            }
          }
        } else Modifier,
      )
      .dragFiles(hit.file.id) {
        if (hidden || hit.file.sensitive || app != null) emptyList()
        else listOfNotNull(runCatching { File(java.net.URI(hit.file.uri)) }.getOrNull())
      }
      .a11yClickable(
        when {
          app != null -> t("quick_row", app.name, t("kind_app"), where)
          hidden -> "${t("hidden_label")}, ${kindLabel(kind)}"
          else -> t("quick_row", hit.file.name, kindLabel(kind), where)
        },
        ROW_SHAPE,
        onClick,
      )
      .semantics { this.selected = selected }
      .padding(start = 4.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    // Sleek 3 dp left Sun-Gold selection indicator pill (replaces chunky 4-sided 3 dp box border)
    Box(
      Modifier
        .width(3.dp)
        .height(34.dp)
        .clip(RoundedCornerShape(2.dp))
        .background(if (selected) tk.marker else Color.Transparent),
    )
    Spacer(Modifier.width(10.dp))
    if (app != null) AppIconThumb(app, SunPanel.Thumb) else RowThumb(hit, hidden)
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
          when {
            app != null -> app.name
            hidden -> t("hidden_label")
            else -> hit.file.name
          },
          style = SunType.Label.copy(fontSize = 15.5.sp, lineHeight = 20.sp),
          color = tk.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false),
        )
        if (app != null) {
          Badge(t("badge_app"))
        }
      }
      if (snippet != null) {
        SnippetText(snippet, lines = 1, style = SunType.Caption.copy(fontSize = 13.5.sp, lineHeight = 18.sp))
      } else {
        Text(
          when {
            app != null -> where.ifBlank { t("kind_app") }
            hidden -> listOf(kindLabel(kind), formatBytes(hit.file.sizeBytes)).joinToString(" · ")
            else -> listOfNotNull(where.takeIf { it.isNotBlank() }, formatBytes(hit.file.sizeBytes)).joinToString(" · ")
          },
          style = SunType.Caption.copy(fontSize = 13.5.sp, lineHeight = 18.sp),
          color = tk.ink2,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
    Spacer(Modifier.width(8.dp))
    // Right-aligned quiet folder & date column (zero per-row Eye icon clutter; folder strictly omitted when hidden!)
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
      if (!hidden && shortFolder.isNotBlank()) {
        Text(
          shortFolder,
          style = SunType.Caption.copy(fontSize = 12.5.sp, lineHeight = 16.sp),
          color = tk.ink2,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.widthIn(max = 96.dp),
        )
      }
      Text(shortDate, style = SunType.Caption.copy(fontSize = 12.5.sp, lineHeight = 16.sp), color = tk.ink2.copy(alpha = 0.85f), maxLines = 1)
    }
  }
}

/** Crisp async native application icon tile (macOS NSWorkspace / Windows FileSystemView / Linux icon themes). */
@Composable
internal fun AppIconThumb(app: AppEntry, size: Dp) {
  val tk = LocalSunlight.current
  var bmp by remember(app.path) { mutableStateOf(AppIconCache.peek(app)) }
  LaunchedEffect(app.path) {
    if (bmp != null) return@LaunchedEffect
    val loaded = AppIconCache.loadSuspend(app, sizePx = 96)
    currentCoroutineContext().ensureActive()
    bmp = loaded
  }
  val b = bmp
  if (b != null) {
    Box(Modifier.size(size).clip(THUMB_SHAPE), contentAlignment = Alignment.Center) {
      Image(b, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    }
  } else {
    Box(
      Modifier.size(size).clip(THUMB_SHAPE).background(tk.paper2).border(Sun.Hairline, tk.line2, THUMB_SHAPE),
      contentAlignment = Alignment.Center,
    ) {
      Icon(Icons.OpenInNew, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(size * 0.48f))
    }
  }
}

/** A small picture for photos, an icon tile for the rest (the main window's tile). Decoration: the row carries the name. */
@Composable
private fun RowThumb(hit: QuickHit, hidden: Boolean) {
  val tk = LocalSunlight.current
  val isPicture = hit.file.kind == FileKind.IMAGE || hit.file.kind == FileKind.SCREENSHOT
  if (!isPicture) { KindTile(hit.file.kind, SunPanel.Thumb, fileName = if (hidden) null else hit.file.name); return }
  val file = remember(hit.file.uri) { runCatching { File(java.net.URI(hit.file.uri)) }.getOrNull() }
  val mod = hit.file.modifiedMillis
  var bmp by remember(hit.file.id, file, hidden, mod) {
    mutableStateOf(file?.let { PrivateThumbnails.peek(it, 160, blurred = hidden, modifiedMillis = mod) })
  }
  LaunchedEffect(hit.file.id, file?.path, hidden, mod) {
    if (bmp != null || file == null) return@LaunchedEffect
    val loaded = runCatching { PrivateThumbnails.loadSuspend(file, 160, blurred = hidden, modifiedMillis = mod) }.getOrNull()
    currentCoroutineContext().ensureActive()
    bmp = loaded
  }
  val b = bmp
  if (b == null) { KindTile(hit.file.kind, SunPanel.Thumb); return }
  Box(Modifier.size(SunPanel.Thumb).clip(THUMB_SHAPE).background(tk.paper2).border(Sun.Hairline, tk.line2, THUMB_SHAPE), contentAlignment = Alignment.Center) {
    Image(b, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
  }
}

/** The "N hidden" count in the quick panel: the rows whose picture is blurred (the panel has no eye, so none can be shown here). */
object QuickHidden {
  fun count(files: Collection<com.craneai.findr.core.IndexedFile>, blur: PreviewBlur): Int = blur.hiddenCount(files)
}

/** A subtle pill showing the active inline `type:` / `ext:` filter inside Quick Panel. */
@Composable
private fun QuickFilterPill(label: String) {
  val tk = LocalSunlight.current
  Row(
    Modifier.clip(CircleShape).background(tk.paper2).border(1.dp, tk.line2, CircleShape)
      .padding(horizontal = 8.dp, vertical = 1.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Text(label, style = SunType.CaptionBold, color = tk.ink, maxLines = 1)
  }
}

/** A quiet pill with the closed eye and "3 hidden", read aloud with where to go to show them. */
@Composable
private fun QuickHiddenPill(count: Int) {
  val tk = LocalSunlight.current
  Row(
    Modifier.clip(CircleShape).background(tk.paper).border(1.dp, tk.line2, CircleShape)
      .padding(horizontal = 8.dp, vertical = 1.dp).a11yLabel(tn("quick_hidden_note", count, count)),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Icon(trawl.desktop.ui.privacy.PrivacyIcons.EyeOff, contentDescription = null, tint = tk.ink, modifier = Modifier.size(14.dp))
    Text(tn("hidden_chip", count), style = SunType.CaptionBold, color = tk.ink, maxLines = 1)
  }
}
