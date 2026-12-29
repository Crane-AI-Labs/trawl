package com.craneai.findr.ui.search

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.AutoAwesomeMosaic
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag as semanticsTestTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.craneai.findr.R
import com.craneai.findr.core.DatePreset
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.SortOrder
import com.craneai.findr.ui.common.BrandMark
import com.craneai.findr.ui.common.Wordmark
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.common.icon
import com.craneai.findr.ui.common.labelRes
import com.craneai.findr.ui.theme.LocalReduceMotion
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Motion
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunType
import com.craneai.findr.ui.theme.motionTween
import com.craneai.findr.ui.theme.sunContentWidth
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import java.util.Locale

/** Strong ease-out curve for crisp, zero-bounce Concept 2B transitions (140-160 ms). */
internal val EaseOutFast = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

internal const val FOCUS_ABSORB_MS = 150
internal const val LOUPE_MS = 140
internal const val MICRO_SCALE_CHARS = 29
internal const val OVERFLOW_LOUPE_CHARS = 47

private fun <T> fastEaseOut(reduce: Boolean, durationMs: Int = FOCUS_ABSORB_MS): FiniteAnimationSpec<T> =
  if (reduce) snap() else tween(durationMs, easing = EaseOutFast)

/** Pure optical micro-scaling rule: 16 sp at rest/short queries, gently tightening to 14 sp past 28 chars while focused. */
internal fun searchInputFontSizeSp(focused: Boolean, queryLength: Int, fontScale: Float): Float =
  if (focused && fontScale < 1.3f && queryLength >= MICRO_SCALE_CHARS) 14f else 16f

/** Pure rule for the floating Full-Query preview ribbon: shown strictly while editing an overflowing >46-char query. */
internal fun showQueryLoupe(focused: Boolean, query: CharSequence): Boolean =
  focused && query.length >= OVERFLOW_LOUPE_CHARS

/** Picking a media grid filter with an empty query morphs straight into the 48 dp DynamicLensPill for instant photo immersion. */
internal fun shouldAutoCollapseOnKindPick(kind: KindFilter, query: String): Boolean =
  query.isBlank() && (kind == KindFilter.PHOTOS || kind == KindFilter.SCREENSHOTS || kind == KindFilter.VIDEOS)

/** Keeps natural-language queries free of literal line breaks inside the single-line elastic 56 dp bar. */
private val SingleLineLensInput = InputTransformation {
  val text = asCharSequence()
  if (text.any { it == '\n' || it == '\r' }) {
    replace(0, length, text.toString().replace('\r', ' ').replace('\n', ' '))
  }
}

/**
 * Pure scroll-direction & hysteresis state machine for Concept 2B's Bottom Morphing Lens Pill.
 * Collapses the slim top strip and morphs the bottom search bar into a compact floating pill
 * after deliberate downward scrolling (24 px hair-trigger), and restores them on upward scroll or near top.
 */
internal class ScrollMorphTracker(
  private val collapseDeltaPx: Int = 48,
  private val expandDeltaPx: Int = 44,
  private val topUnlockOffsetPx: Int = 24,
  private val minCollapseIndex: Int = 0,
) {
  var collapsed: Boolean = false
    private set
  private var pinnedAtTop: Boolean = false
  private var lastIndex: Int = 0
  private var lastOffset: Int = 0
  private var downAccum: Int = 0
  private var upAccum: Int = 0
  private var initialized: Boolean = false

  fun reset() {
    collapsed = false
    pinnedAtTop = false
    lastIndex = 0
    lastOffset = 0
    downAccum = 0
    upAccum = 0
    initialized = false
  }

  fun forceCollapsed() {
    collapsed = true
    pinnedAtTop = true
    lastIndex = 0
    lastOffset = 0
    downAccum = 0
    upAccum = 0
    initialized = false
  }

  fun update(firstVisibleIndex: Int, firstVisibleOffsetPx: Int, allowNewCollapse: Boolean = true): Boolean {
    if (!initialized) {
      lastIndex = firstVisibleIndex
      lastOffset = firstVisibleOffsetPx
      initialized = true
      if (!pinnedAtTop) collapsed = false
      return collapsed
    }
    if (firstVisibleIndex == 0 && firstVisibleOffsetPx <= topUnlockOffsetPx) {
      if (!pinnedAtTop) {
        collapsed = false
      }
      downAccum = 0
      upAccum = 0
      lastIndex = firstVisibleIndex
      lastOffset = firstVisibleOffsetPx
      return collapsed
    }
    val deltaPx = when {
      firstVisibleIndex > lastIndex -> (firstVisibleIndex - lastIndex) * 160 + (firstVisibleOffsetPx - lastOffset).coerceAtLeast(0)
      firstVisibleIndex < lastIndex -> -((lastIndex - firstVisibleIndex) * 160 + (lastOffset - firstVisibleOffsetPx).coerceAtLeast(0))
      else -> firstVisibleOffsetPx - lastOffset
    }
    lastIndex = firstVisibleIndex
    lastOffset = firstVisibleOffsetPx
    if (deltaPx > 0) {
      downAccum += deltaPx
      upAccum = 0
      pinnedAtTop = false
      if (allowNewCollapse && !collapsed && (firstVisibleIndex >= minCollapseIndex || firstVisibleOffsetPx > collapseDeltaPx) && downAccum >= collapseDeltaPx) {
        collapsed = true
        downAccum = 0
      }
    } else if (deltaPx < 0) {
      upAccum += -deltaPx
      downAccum = 0
      if (collapsed && upAccum >= expandDeltaPx) {
        collapsed = false
        pinnedAtTop = false
        upAccum = 0
      }
    }
    return collapsed
  }
}

/**
 * Synchronized holder for Concept 2B's scroll-collapsed state + [ScrollMorphTracker].
 * Every imperative [expand] or [collapse] resets [tracker] alongside the UI state so the tracker can never
 * stay stale and snap unexpectedly on the next scroll event.
 */
internal class MorphChromeState(
  private val tracker: ScrollMorphTracker = ScrollMorphTracker(),
) {
  private val _collapsed = mutableStateOf(false)
  val collapsed: Boolean
    get() = _collapsed.value

  fun expand() {
    tracker.reset()
    _collapsed.value = false
  }

  fun collapse() {
    tracker.forceCollapsed()
    _collapsed.value = true
  }

  internal fun onScroll(index: Int, offset: Int, hasScrollSlack: Boolean) {
    _collapsed.value = tracker.update(index, offset, allowNewCollapse = hasScrollSlack)
  }
}

/** Observes [gridState] scroll position with clean hysteresis and returns synchronized Concept 2B chrome state. */
@Composable
internal fun rememberMorphChromeState(
  gridState: LazyGridState,
  allowCollapse: Boolean,
  resetKey: Any?,
  autoCollapseOnReset: Boolean = false,
): MorphChromeState {
  val state = remember { MorphChromeState() }
  LaunchedEffect(resetKey) {
    if (autoCollapseOnReset && allowCollapse) {
      state.collapse()
    } else {
      state.expand()
    }
  }
  LaunchedEffect(allowCollapse) {
    if (!allowCollapse) {
      state.expand()
    }
  }
  LaunchedEffect(gridState, allowCollapse) {
    if (!allowCollapse) return@LaunchedEffect
    var lastTotalItems = -1
    snapshotFlow {
      val info = gridState.layoutInfo
      val totalItems = info.totalItemsCount
      val visibleItems = info.visibleItemsInfo
      // Require genuine overflow beyond the viewport before collapsing so short lists ("Find similar", few hits +
      // "Weaker matches") never collapse/re-expand at the bottom edge.
      val hasMeaningfulSlack = gridState.canScrollForward &&
        (visibleItems.size < totalItems ||
          (visibleItems.lastOrNull()?.let { it.offset.y + it.size.height > info.viewportEndOffset + 48 } == true))
      intArrayOf(
        gridState.firstVisibleItemIndex,
        gridState.firstVisibleItemScrollOffset,
        if (hasMeaningfulSlack || gridState.firstVisibleItemIndex >= 2) 1 else 0,
        totalItems,
      )
    }.collect { snap ->
      val index = snap[0]
      val offset = snap[1]
      val slack = snap[2] == 1
      val totalItems = snap[3]
      // When the feed length changes (e.g., tapping "Show weaker matches"), re-anchor the tracker without toggling
      // collapsed state so newly appended items never trigger a spurious layout/chrome jolt.
      if (lastTotalItems >= 0 && totalItems != lastTotalItems) {
        lastTotalItems = totalItems
        return@collect
      }
      lastTotalItems = totalItems
      state.onScroll(index, offset, hasScrollSlack = slack)
    }
  }
  return state
}

/** Compact count formatter for Bento cards & filter pills (e.g. `412`, `5.7k`, `31.4k`). */
internal fun formatCompactCount(count: Int): String = when {
  count < 1_000 -> count.toString()
  count < 100_000 -> {
    val tenths = (count + 50) / 100
    val whole = tenths / 10
    val frac = tenths % 10
    if (frac == 0) "${whole}k" else String.format(Locale.US, "%d.%dk", whole, frac)
  }
  count < 1_000_000 -> "${(count + 500) / 1_000}k"
  else -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
}

/** Exact 2x3 Bento order: All, Photos, Screenshots / Documents, Audio, Videos. */
internal val BENTO_KIND_ORDER: List<KindFilter> = listOf(
  KindFilter.ALL,
  KindFilter.PHOTOS,
  KindFilter.SCREENSHOTS,
  KindFilter.DOCUMENTS,
  KindFilter.AUDIO,
  KindFilter.VIDEOS,
)

/**
 * Top bar: full-size original Trawl [Wordmark] (32dp mark + 24sp Atkinson Bold, with 7-tap Data Map trigger)
 * on the left, and unmistakable Clean + Topics + Settings actions on the right (zero bloated Offline pill).
 * Hides cleanly on scroll-down and compacts gracefully on 360dp @ 200% fontScale without shrinking the logo.
 */
@Composable
internal fun SlimTopStrip(
  visible: Boolean,
  statusText: String?,
  @Suppress("UNUSED_PARAMETER") totalFiles: Int,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
  onOpenClean: (() -> Unit)? = null,
  onOpenTopics: (() -> Unit)? = null,
  onOpenDataMap: (() -> Unit)? = null,
) {
  val reduce = LocalReduceMotion.current
  val t = LocalSunlight.current
  val fontScale = LocalDensity.current.fontScale
  val screenWidthDp = LocalConfiguration.current.screenWidthDp
  val compactCleanAction = fontScale >= 1.3f || screenWidthDp < 350
  val settingsDesc = stringResource(R.string.search_settings)
  val topicsDesc = stringResource(R.string.topics_title)
  val cleanLabel = stringResource(R.string.top_clean_action)
  // 7-tap logo easter egg tracker (zero background cost until tap 7 within 4 seconds)
  var logoTapCount by remember { mutableStateOf(0) }
  var logoTapWindowStart by remember { mutableStateOf(0L) }
  AnimatedVisibility(
    visible = visible,
    enter = if (reduce) fadeIn(motionTween(true, 0)) else slideInVertically(motionTween(false, Motion.Quick)) { -it } + fadeIn(motionTween(false, Motion.Quick)),
    exit = if (reduce) fadeOut(motionTween(true, 0)) else slideOutVertically(motionTween(false, Motion.Quick)) { -it } + fadeOut(motionTween(false, Motion.Quick)),
    modifier = modifier.fillMaxWidth(),
  ) {
    Row(
      Modifier
        .sunContentWidth()
        .padding(start = Sun.Gutter, end = Sun.S8, top = 6.dp, bottom = 4.dp)
        .heightIn(min = 48.dp)
        .testTag("slim-top-strip"),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (statusText != null) {
        Text(
          text = statusText,
          style = SunType.CaptionBold,
          color = t.ink2,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier
            .weight(1f)
            .semantics { liveRegion = LiveRegionMode.Polite },
        )
      } else {
        Box(
          Modifier
            .weight(1f)
            .then(
              if (onOpenDataMap != null) {
                Modifier.clickable(
                  interactionSource = remember { MutableInteractionSource() },
                  indication = null,
                ) {
                  val now = System.currentTimeMillis()
                  if (now - logoTapWindowStart > 4_000L) {
                    logoTapWindowStart = now
                    logoTapCount = 1
                  } else {
                    logoTapCount += 1
                  }
                  if (logoTapCount >= 7) {
                    logoTapCount = 0
                    logoTapWindowStart = 0L
                    onOpenDataMap()
                  }
                }
              } else Modifier,
            )
            .testTag("trawl-logo-header"),
          contentAlignment = Alignment.CenterStart,
        ) {
          Wordmark(markSize = 32.dp)
        }
      }
      if (onOpenClean != null) {
        if (compactCleanAction) {
          IconButton(
            onClick = onOpenClean,
            modifier = Modifier.size(44.dp).minimumInteractiveComponentSize().testTag("top-clean-btn"),
          ) {
            Icon(Icons.Outlined.CleaningServices, contentDescription = cleanLabel, tint = t.ink, modifier = Modifier.size(21.dp))
          }
        } else {
          Row(
            Modifier
              .minimumInteractiveComponentSize()
              .heightIn(min = 36.dp)
              .clip(CircleShape)
              .background(t.paper2)
              .border(1.dp, t.line2.copy(alpha = 0.65f), CircleShape)
              .clickable(role = Role.Button, onClick = onOpenClean)
              .padding(horizontal = 12.dp, vertical = 6.dp)
              .testTag("top-clean-btn"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.CleaningServices,
              contentDescription = null,
              tint = t.ink,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = cleanLabel,
              style = SunType.CaptionBold,
              color = t.ink,
              maxLines = 1,
            )
          }
          Spacer(Modifier.width(2.dp))
        }
      }
      if (onOpenTopics != null) {
        IconButton(
          onClick = onOpenTopics,
          modifier = Modifier.size(44.dp).minimumInteractiveComponentSize().testTag("top-topics-btn"),
        ) {
          Icon(Icons.Outlined.AutoAwesomeMosaic, contentDescription = topicsDesc, tint = t.ink, modifier = Modifier.size(21.dp))
        }
      }
      IconButton(
        onClick = onOpenSettings,
        modifier = Modifier.size(44.dp).minimumInteractiveComponentSize().testTag("top-settings-btn"),
      ) {
        Icon(Icons.Outlined.Settings, contentDescription = settingsDesc, tint = t.ink, modifier = Modifier.size(21.dp))
      }
    }
  }
}

/**
 * Compact active-filter strip shown ONLY when a non-kind filter (`Find similar`, Date, or SubType)
 * is active, keeping zero clutter at rest while ensuring every active filter is 1-tap dismissible.
 */
@Composable
internal fun ActiveContextChipsRow(
  similar: String?,
  onClearSimilar: () -> Unit,
  date: ActiveDate?,
  onDatePreset: (DatePreset) -> Unit,
  onPickDates: () -> Unit,
  onClearDate: () -> Unit,
  filter: KindFilter,
  subType: FileSubType?,
  onSubType: (FileSubType?) -> Unit,
  modifier: Modifier = Modifier,
) {
  if (similar == null && date == null && subType == null) return
  Row(
    modifier
      .sunContentWidth()
      .horizontalScroll(rememberScrollState())
      .padding(horizontal = Sun.Gutter, vertical = 4.dp)
      .testTag("active-context-chips"),
    horizontalArrangement = Arrangement.spacedBy(Sun.S8),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (similar != null) SimilarChip(similar, onClearSimilar)
    if (subType != null) SubTypeChip(filter, subType, onSubType)
    if (date != null) DateChip(date, onDatePreset, onPickDates, onClearDate)
  }
}

/**
 * Bottom-anchored Concept 2B dock: full thumb-zone 56 dp Elastic Lens bar with inline active-filter pill
 * and Sun-Gold filter-lens trigger at rest, smoothly absorbing static chrome on focus for 2.36x text width,
 * and morphing into a centered Sun-Gold-rimmed 48 dp Dynamic Lens Pill on scroll or 1-tap Photos immersion.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BottomMorphDock(
  textState: TextFieldState,
  collapsed: Boolean,
  bentoOpen: Boolean,
  filter: KindFilter,
  shownCount: Int?,
  onToggleBento: () -> Unit,
  onExpandFromPill: (focusSearch: Boolean) -> Unit,
  onFocused: () -> Unit,
  onFocusLost: () -> Unit,
  fieldFocused: State<Boolean>,
  focusHold: MutableState<Boolean>,
  focusRequester: FocusRequester,
  modifier: Modifier = Modifier,
  applyInsets: Boolean = true,
  learningHairline: @Composable (Modifier) -> Unit = {},
) {
  val reduce = LocalReduceMotion.current
  val typing = fieldFocused.value && WindowInsets.isImeVisible
  val showPill = collapsed && !bentoOpen && !typing
  val showLoupe = !showPill && !bentoOpen && showQueryLoupe(fieldFocused.value, textState.text)
  val swipeUpModifier = Modifier.pointerInput(bentoOpen) {
    var dragY = 0f
    detectVerticalDragGestures(
      onDragStart = { dragY = 0f },
      onVerticalDrag = { _, dragAmount -> dragY += dragAmount },
      onDragEnd = {
        if (dragY < -28.dp.toPx() && !bentoOpen) onToggleBento()
      },
    )
  }

  val t = LocalSunlight.current
  Column(
    modifier
      .fillMaxWidth()
      .then(if (typing || showLoupe) Modifier.background(t.paper) else Modifier)
      .then(if (applyInsets) Modifier.navigationBarsPadding().imePadding() else Modifier)
      .then(swipeUpModifier),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    // Featherlight full-query preview ribbon strictly on >46-char overflow while editing; vanishes to 0 dp on blur/search.
    AnimatedVisibility(
      visible = showLoupe,
      enter = if (reduce) fadeIn(snap()) else fadeIn(fastEaseOut(false, LOUPE_MS)) + expandVertically(fastEaseOut(false, LOUPE_MS)),
      exit = if (reduce) fadeOut(snap()) else fadeOut(fastEaseOut(false, LOUPE_MS)) + shrinkVertically(fastEaseOut(false, LOUPE_MS)),
      modifier = Modifier
        .sunContentWidth()
        .padding(start = 12.dp, end = 12.dp, top = 6.dp),
    ) {
      QueryLoupeRibbon(
        query = textState.text.toString(),
        modifier = Modifier.padding(bottom = 0.dp),
      )
    }
    AnimatedContent(
      targetState = showPill,
      transitionSpec = {
        val dur = if (reduce) 0 else Motion.Quick
        (fadeIn(fastEaseOut(reduce, dur)) togetherWith fadeOut(fastEaseOut(reduce, dur)))
      },
      label = "bottomMorphDock",
    ) { isPill ->
      if (isPill) {
        DynamicLensPill(
          query = textState.text.toString(),
          filter = filter,
          shownCount = shownCount,
          onExpand = { onExpandFromPill(true) },
          onOpenBento = onToggleBento,
          modifier = Modifier.padding(horizontal = Sun.Gutter, vertical = 10.dp),
        )
      } else {
        ExpandedBottomSearchBar(
          textState = textState,
          filter = filter,
          shownCount = shownCount,
          bentoOpen = bentoOpen,
          onToggleBento = onToggleBento,
          onFocused = onFocused,
          onFocusLost = onFocusLost,
          focusHold = focusHold,
          focusRequester = focusRequester,
          learningHairline = learningHairline,
          modifier = Modifier.sunContentWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        )
      }
    }
  }
}

@Composable
private fun QueryLoupeRibbon(
  query: String,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val shape = RoundedCornerShape(13.dp)
  Surface(
    modifier = modifier
      .fillMaxWidth()
      .clearAndSetSemantics { semanticsTestTag = "query-loupe-ribbon" },
    shape = shape,
    color = t.paper2,
    contentColor = t.ink,
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
    border = BorderStroke(1.5.dp, t.line),
  ) {
    Text(
      text = query,
      style = SunType.Caption,
      color = t.ink,
      maxLines = 3,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
    )
  }
}

@Composable
private fun DynamicLensPill(
  query: String,
  filter: KindFilter,
  shownCount: Int?,
  onExpand: () -> Unit,
  onOpenBento: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val filterWord = stringResource(filter.labelRes())
  val countWord = shownCount?.let { formatCompactCount(it) }
  val filterSegment = if (countWord != null) {
    stringResource(R.string.bento_pill_filter_count, filterWord, countWord)
  } else filterWord
  val queryWord = query.ifBlank { stringResource(R.string.bento_search_placeholder_pill) }
  val pillDesc = stringResource(R.string.bento_lens_pill_desc, queryWord, filterSegment)
  val expandLabel = stringResource(R.string.bento_expand_search)
  val openFiltersDesc = stringResource(R.string.bento_open_filters)

  Surface(
    modifier = modifier
      .minimumInteractiveComponentSize()
      .heightIn(min = 48.dp)
      .testTag("dynamic-lens-pill"),
    shape = CircleShape,
    color = t.paper2,
    contentColor = t.ink,
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
    border = BorderStroke(Sun.Border, t.line),
  ) {
    Row(
      Modifier.padding(start = 6.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Row(
        Modifier
          .weight(1f, fill = false)
          .minimumInteractiveComponentSize()
          .heightIn(min = 44.dp)
          .clip(CircleShape)
          .clickable(role = Role.Button, onClickLabel = expandLabel, onClick = onExpand)
          .semantics { contentDescription = pillDesc }
          .padding(horizontal = 6.dp, vertical = 4.dp)
          .testTag("pill-expand-trigger"),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        BrandMark(26.dp)
        Spacer(Modifier.width(8.dp))
        Text(
          text = queryWord,
          style = SunType.Body.copy(fontWeight = FontWeight.Bold),
          color = if (query.isBlank()) t.ink2 else t.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.widthIn(max = 204.dp),
        )
      }
      Spacer(Modifier.width(4.dp))
      Box(Modifier.width(1.dp).height(18.dp).background(t.line2.copy(alpha = 0.55f)))
      Spacer(Modifier.width(4.dp))
      Row(
        Modifier
          .minimumInteractiveComponentSize()
          .heightIn(min = 44.dp)
          .clip(CircleShape)
          .clickable(role = Role.Button, onClick = onOpenBento)
          .semantics { contentDescription = openFiltersDesc }
          .padding(horizontal = 8.dp, vertical = 4.dp)
          .testTag("pill-filter-trigger"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
      ) {
        Text(
          text = filterSegment,
          style = SunType.CaptionBold,
          color = t.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.widthIn(max = 112.dp),
        )
        Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = null, tint = t.ink2, modifier = Modifier.size(20.dp))
      }
    }
  }
}

@Composable
private fun ExpandedBottomSearchBar(
  textState: TextFieldState,
  filter: KindFilter,
  shownCount: Int?,
  bentoOpen: Boolean,
  onToggleBento: () -> Unit,
  onFocused: () -> Unit,
  onFocusLost: () -> Unit,
  focusHold: MutableState<Boolean>,
  focusRequester: FocusRequester,
  learningHairline: @Composable (Modifier) -> Unit,
  modifier: Modifier = Modifier,
) {
  val focus = LocalFocusManager.current
  val reduce = LocalReduceMotion.current
  val t = LocalSunlight.current
  val fontScale = LocalDensity.current.fontScale
  val screenWidthDp = LocalConfiguration.current.screenWidthDp
  val compactBar = fontScale >= 1.3f || (screenWidthDp <= 360 && textState.text.isNotEmpty())
  val shape = RoundedCornerShape(18.dp)
  val hint = stringResource(R.string.search_hint)
  val hintA11y = stringResource(R.string.search_hint_a11y)
  val clearLabel = stringResource(R.string.search_clear)
  val filterWord = stringResource(filter.labelRes())
  val countWord = shownCount?.let { formatCompactCount(it) }
  val filterPillText = if (filter == KindFilter.ALL && countWord != null) {
    stringResource(R.string.bento_pill_filter_count, filterWord, countWord)
  } else filterWord
  val triggerDesc = stringResource(if (bentoOpen) R.string.bento_close_filters else R.string.bento_open_filters)
  var focused by remember { mutableStateOf(false) }
  val filterActive = filter != KindFilter.ALL
  val showCollapsedEllipsis = !focused && textState.text.isNotEmpty()
  val fadeLeftEdge = focused && textState.text.length >= OVERFLOW_LOUPE_CHARS
  val inputFontSp by animateFloatAsState(
    targetValue = searchInputFontSizeSp(focused, textState.text.length, fontScale),
    animationSpec = fastEaseOut(reduce, LOUPE_MS),
    label = "searchInputFontSp",
  )

  Box(
    modifier
      .fillMaxWidth()
      .heightIn(min = 56.dp)
      .clip(shape)
      .background(t.paper2)
      .border(if (focused) Sun.FocusRing else Sun.Border, if (focused) t.focus else t.line, shape)
      .testTag("bottom-search-dock"),
  ) {
    // 2 dp Sun-Gold ambient indexing progress hairline inside the top inner edge (0 dp added height, 0 ms IME linger).
    learningHairline(Modifier.align(Alignment.TopStart).fillMaxWidth())
    Row(
      Modifier
        .fillMaxWidth()
        .heightIn(min = 56.dp)
        .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      AnimatedVisibility(
        visible = !focused && !compactBar,
        enter = if (reduce) fadeIn(snap()) else fadeIn(fastEaseOut(false, 120)) + expandHorizontally(fastEaseOut(false, FOCUS_ABSORB_MS)),
        exit = if (reduce) fadeOut(snap()) else fadeOut(fastEaseOut(false, 100)) + shrinkHorizontally(fastEaseOut(false, FOCUS_ABSORB_MS)),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          BrandMark(30.dp)
          Spacer(Modifier.width(10.dp))
        }
      }
      BasicTextField(
        state = textState,
        modifier = Modifier
          .weight(1f)
          .widthIn(min = 64.dp)
          .heightIn(min = 40.dp)
          .testTag("search-input-field")
          .focusRequester(focusRequester)
          .refuseFocusWhile(focusHold)
          .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocused() else onFocusLost() }
          .semantics { contentDescription = hintA11y },
        textStyle = SunType.Body.copy(fontSize = inputFontSp.sp, color = t.ink),
        cursorBrush = SolidColor(t.ink),
        inputTransformation = SingleLineLensInput,
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(
          capitalization = KeyboardCapitalization.None,
          autoCorrectEnabled = false,
          imeAction = ImeAction.Search,
        ),
        onKeyboardAction = KeyboardActionHandler { focus.clearFocus() },
        decorator = { inner ->
          Box(
            Modifier
              .fillMaxWidth()
              .padding(vertical = 8.dp)
              .then(
                if (fadeLeftEdge) {
                  Modifier
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                      drawContent()
                      val fadeW = 24.dp.toPx().coerceAtMost(size.width * 0.25f)
                      drawRect(
                        brush = Brush.horizontalGradient(
                          colors = listOf(Color.Transparent, Color.Black),
                          startX = 0f,
                          endX = fadeW,
                        ),
                        topLeft = Offset.Zero,
                        size = Size(fadeW, size.height),
                        blendMode = BlendMode.DstIn,
                      )
                    }
                } else Modifier,
              ),
            contentAlignment = Alignment.CenterStart,
          ) {
            if (textState.text.isEmpty()) {
              Text(hint, style = SunType.Body, color = t.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Box(Modifier.graphicsLayer { alpha = if (showCollapsedEllipsis) 0f else 1f }) {
              inner()
            }
            if (showCollapsedEllipsis) {
              Text(
                text = textState.text.toString(),
                style = SunType.Body,
                color = t.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics {},
              )
            }
          }
        },
      )
      if (textState.text.isNotEmpty()) {
        Box(
          Modifier
            .minimumInteractiveComponentSize()
            .clickable(role = Role.Button, onClick = { textState.clearText() })
            .semantics { contentDescription = clearLabel },
          contentAlignment = Alignment.Center,
        ) {
          Box(
            Modifier
              .size(40.dp)
              .clip(CircleShape),
            contentAlignment = Alignment.Center,
          ) {
            Icon(Icons.Rounded.Close, contentDescription = null, tint = t.ink2, modifier = Modifier.size(20.dp))
          }
        }
      }
      // Compact Sun-Gold active-filter badge ONLY when focused with a narrowed kind filter (keeps active filter 1-tap visible).
      AnimatedVisibility(
        visible = focused && filterActive,
        enter = if (reduce) fadeIn(snap()) else fadeIn(fastEaseOut(false, 120)) + expandHorizontally(fastEaseOut(false, FOCUS_ABSORB_MS)),
        exit = if (reduce) fadeOut(snap()) else fadeOut(fastEaseOut(false, 100)) + shrinkHorizontally(fastEaseOut(false, FOCUS_ABSORB_MS)),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Spacer(Modifier.width(6.dp))
          Box(
            Modifier
              .minimumInteractiveComponentSize()
              .clickable(role = Role.Button, onClick = onToggleBento)
              .semantics { contentDescription = triggerDesc }
              .testTag("focused-filter-badge"),
            contentAlignment = Alignment.Center,
          ) {
            Box(
              Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(t.marker)
                .border(1.5.dp, t.onMarker, CircleShape),
              contentAlignment = Alignment.Center,
            ) {
              Icon(filter.icon(), contentDescription = null, tint = t.onMarker, modifier = Modifier.size(20.dp))
            }
          }
        }
      }
      // Resting chrome (active filter pill + Sun-Gold Tune trigger): absorbs smoothly on focus to give 2.36x wider text runway.
      AnimatedVisibility(
        visible = !focused,
        enter = if (reduce) fadeIn(snap()) else fadeIn(fastEaseOut(false, 120)) + expandHorizontally(fastEaseOut(false, FOCUS_ABSORB_MS)),
        exit = if (reduce) fadeOut(snap()) else fadeOut(fastEaseOut(false, 100)) + shrinkHorizontally(fastEaseOut(false, FOCUS_ABSORB_MS)),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Spacer(Modifier.width(4.dp))
          Row(
            Modifier
              .minimumInteractiveComponentSize()
              .heightIn(min = 34.dp)
              .clip(CircleShape)
              .background(if (filterActive) t.marker else t.paper)
              .border(if (filterActive) Sun.Border else 1.dp, if (filterActive) t.onMarker else t.line2.copy(alpha = 0.65f), CircleShape)
              .clickable(role = Role.Button, onClick = onToggleBento)
              .padding(horizontal = 10.dp, vertical = 5.dp)
              .testTag("dock-filter-pill"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            if (filterActive) {
              Icon(filter.icon(), contentDescription = null, tint = t.onMarker, modifier = Modifier.size(15.dp))
            }
            Text(
              text = filterPillText,
              style = SunType.CaptionBold,
              color = if (filterActive) t.onMarker else t.ink,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.widthIn(max = if (fontScale >= 1.3f) 76.dp else 96.dp),
            )
          }
          Spacer(Modifier.width(6.dp))
          Box(
            Modifier
              .minimumInteractiveComponentSize()
              .size(38.dp)
              .clip(RoundedCornerShape(11.dp))
              .background(if (bentoOpen) t.action else t.marker)
              .border(Sun.Border, if (bentoOpen) t.action else t.onMarker, RoundedCornerShape(11.dp))
              .clickable(role = Role.Button, onClick = onToggleBento)
              .semantics { contentDescription = triggerDesc }
              .testTag("bento-trigger"),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              imageVector = if (bentoOpen) Icons.Rounded.Close else Icons.Rounded.Tune,
              contentDescription = null,
              tint = if (bentoOpen) t.onAction else t.onMarker,
              modifier = Modifier.size(20.dp),
            )
          }
        }
      }
    }
  }
}

/** Full-screen lightweight scrim behind [RisingBentoFilterSheetCard] (zero GPU blur shader overdraw for 2 GB Go). */
@Composable
internal fun BentoScrim(
  visible: Boolean,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val reduce = LocalReduceMotion.current
  val dismissDesc = stringResource(R.string.bento_sheet_dismiss_desc)
  AnimatedVisibility(
    visible = visible,
    enter = fadeIn(motionTween(reduce, Motion.Quick)),
    exit = fadeOut(motionTween(reduce, Motion.Quick)),
    modifier = modifier.fillMaxSize(),
  ) {
    Box(
      Modifier
        .fillMaxSize()
        .background(Color.Black.copy(alpha = 0.36f))
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClickLabel = dismissDesc,
          onClick = onDismiss,
        )
        .testTag("bento-scrim"),
    )
  }
}

/**
 * Concept 2B Rising 2x3 Bento Filter Sheet card: stacked directly above [BottomMorphDock]
 * inside the bottom overlay Column so it adapts cleanly to 200% fontScale, 360dp Go screens,
 * and landscape heights with zero hardcoded bottom offset and zero overlap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RisingBentoFilterSheetCard(
  visible: Boolean,
  filter: KindFilter,
  kindCounts: Map<KindFilter, Int>,
  sort: SortOrder,
  searching: Boolean,
  viewMode: ResultViewMode,
  date: ActiveDate?,
  subType: FileSubType?,
  onFilter: (KindFilter) -> Unit,
  onSort: (SortOrder) -> Unit,
  onViewMode: (ResultViewMode) -> Unit,
  onDatePreset: (DatePreset) -> Unit,
  onPickDates: () -> Unit,
  onClearDate: () -> Unit,
  onSubType: (FileSubType?) -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
  onOpenTopics: (() -> Unit)? = null,
  onOpenOrganize: (() -> Unit)? = null,
) {
  val reduce = LocalReduceMotion.current
  val t = LocalSunlight.current
  val fontScale = LocalDensity.current.fontScale
  val screenWidthDp = LocalConfiguration.current.screenWidthDp
  val columns = if (fontScale >= 1.3f || screenWidthDp < 360) 2 else 3
  val totalFiles = kindCounts[KindFilter.ALL] ?: 0

  AnimatedVisibility(
    visible = visible,
    enter = if (reduce) fadeIn(motionTween(true, 0)) else slideInVertically(motionTween(false, Motion.Standard)) { it / 2 } + fadeIn(motionTween(false, Motion.Quick)),
    exit = if (reduce) fadeOut(motionTween(true, 0)) else slideOutVertically(motionTween(false, Motion.Quick)) { it / 2 } + fadeOut(motionTween(false, Motion.Quick)),
    modifier = modifier
      .sunContentWidth()
      .padding(horizontal = 12.dp, vertical = 4.dp),
  ) {
    val sheetShape = RoundedCornerShape(22.dp)
    Surface(
      modifier = Modifier
        .fillMaxWidth()
        .pointerInput(Unit) {
          var dragY = 0f
          detectVerticalDragGestures(
            onDragStart = { dragY = 0f },
            onVerticalDrag = { _, dragAmount -> dragY += dragAmount },
            onDragEnd = { if (dragY > 36.dp.toPx()) onDismiss() },
          )
        }
        .testTag("bento-filter-sheet"),
      shape = sheetShape,
      color = t.paper,
      contentColor = t.ink,
      tonalElevation = 0.dp,
      shadowElevation = 0.dp,
      border = BorderStroke(Sun.Border, t.line),
    ) {
      Column(
        Modifier
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        // Subtle drag handle
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
          Box(
            Modifier
              .width(36.dp)
              .height(4.dp)
              .clip(CircleShape)
              .background(t.line2.copy(alpha = 0.45f)),
          )
        }

        // Header row: FILTER BY KIND  |  <N> FILES OFFLINE (wraps cleanly at 200% fontScale)
        FlowRow(
          Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          Text(
            text = stringResource(R.string.bento_filter_by_kind),
            style = SunType.CaptionBold.copy(fontSize = 11.sp, letterSpacing = 0.8.sp),
            color = t.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (totalFiles > 0) {
            Text(
              text = stringResource(R.string.bento_files_offline, formatCount(totalFiles)),
              style = SunType.CaptionBold.copy(fontSize = 11.sp, letterSpacing = 0.6.sp),
              color = t.ink2,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.testTag("bento-total-offline"),
            )
          }
        }

        // 2x3 (or 3x2 at >=1.3x fontScale / <360dp) Bento Grid of all 6 mobile kinds with real live counts
        val groupDesc = stringResource(R.string.filter_group)
        Column(
          Modifier
            .fillMaxWidth()
            .semantics { contentDescription = groupDesc }
            .selectableGroup()
            .testTag("bento-kind-grid"),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          BENTO_KIND_ORDER.chunked(columns).forEach { rowKinds ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              rowKinds.forEach { k ->
                BentoKindCard(
                  kind = k,
                  count = kindCounts[k],
                  selected = k == filter,
                  compactPadding = screenWidthDp <= 360 && columns == 3,
                  onClick = { onFilter(k); onDismiss() },
                  modifier = Modifier.weight(1f),
                )
              }
            }
          }
        }

        // Hairline divider
        Box(Modifier.fillMaxWidth().height(1.dp).background(t.line2.copy(alpha = 0.35f)))

        // Footer row: Sort segmented control + Grid/List icon toggle (wraps gracefully at 200% fontScale)
        FlowRow(
          Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalArrangement = Arrangement.spacedBy(8.dp),
          itemVerticalAlignment = Alignment.CenterVertically,
        ) {
          BentoSortControl(
            sort = sort,
            searching = searching,
            onSort = onSort,
          )
          BentoViewModeToggle(
            viewMode = viewMode,
            onViewMode = onViewMode,
          )
        }

        // Secondary Date + SubType chips (zero lost Android 1.2.0 functionality)
        val hasSubTypes = remember(filter) { FileSubType.forFilter(filter).isNotEmpty() }
        Row(
          Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          DateChip(date = date, onPreset = onDatePreset, onPickRange = onPickDates, onClear = onClearDate)
          if (hasSubTypes) {
            SubTypeChip(filter = filter, subType = subType, onSubType = onSubType)
          }
        }

        if (onOpenTopics != null || onOpenOrganize != null) {
          Box(Modifier.fillMaxWidth().height(1.dp).background(t.line2.copy(alpha = 0.35f)))
          Text(
            text = stringResource(R.string.bento_tools_heading),
            style = SunType.CaptionBold.copy(fontSize = 11.sp, letterSpacing = 0.8.sp),
            color = t.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            if (onOpenTopics != null) {
              Row(
                Modifier
                  .clip(RoundedCornerShape(12.dp))
                  .background(t.paper2)
                  .border(1.dp, t.line, RoundedCornerShape(12.dp))
                  .clickable { onDismiss(); onOpenTopics() }
                  .padding(horizontal = 12.dp, vertical = 8.dp)
                  .testTag("bento-open-topics-btn"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                Icon(Icons.Outlined.AutoAwesomeMosaic, contentDescription = null, tint = t.ink, modifier = Modifier.size(16.dp))
                Text(stringResource(R.string.topics_title), style = SunType.CaptionBold, color = t.ink, maxLines = 1)
              }
            }
            if (onOpenOrganize != null) {
              Row(
                Modifier
                  .clip(RoundedCornerShape(12.dp))
                  .background(t.paper2)
                  .border(1.dp, t.line, RoundedCornerShape(12.dp))
                  .clickable { onDismiss(); onOpenOrganize() }
                  .padding(horizontal = 12.dp, vertical = 8.dp)
                  .testTag("bento-open-organize-btn"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = t.ink, modifier = Modifier.size(16.dp))
                Text(stringResource(R.string.organize_title), style = SunType.CaptionBold, color = t.ink, maxLines = 1)
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun BentoKindCard(
  kind: KindFilter,
  count: Int?,
  selected: Boolean,
  compactPadding: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val shape = RoundedCornerShape(14.dp)
  val bg = if (selected) t.marker else t.paper2
  val borderColor = if (selected) t.onMarker else t.line2.copy(alpha = 0.45f)
  val borderWidth = if (selected) Sun.Border else 1.dp
  val fg = if (selected) t.onMarker else t.ink
  val countColor = if (selected) t.onMarker.copy(alpha = 0.85f) else t.ink2
  val badgeBg = if (selected) t.onMarker else t.paper
  val badgeIconTint = if (selected) t.marker else t.ink
  val label = stringResource(kind.labelRes())

  Column(
    modifier
      .heightIn(min = 78.dp)
      .clip(shape)
      .background(bg)
      .border(borderWidth, borderColor, shape)
      .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
      .padding(horizontal = if (compactPadding) 8.dp else 10.dp, vertical = 9.dp)
      .testTag("bento-card-${kind.name.lowercase()}"),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Box(
      Modifier
        .size(28.dp)
        .clip(RoundedCornerShape(8.dp))
        .background(badgeBg)
        .then(if (!selected) Modifier.border(1.dp, t.line2.copy(alpha = 0.35f), RoundedCornerShape(8.dp)) else Modifier),
      contentAlignment = Alignment.Center,
    ) {
      Icon(kind.icon(), contentDescription = null, tint = badgeIconTint, modifier = Modifier.size(17.dp))
    }
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
      Text(
        text = label,
        style = SunType.CaptionBold,
        color = fg,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      if (count != null) {
        Text(
          text = formatCompactCount(count),
          style = SunType.Caption.copy(fontSize = 12.sp),
          color = countColor,
          maxLines = 1,
        )
      }
    }
  }
}

@Composable
private fun BentoSortControl(
  sort: SortOrder,
  searching: Boolean,
  onSort: (SortOrder) -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val primary = if (searching) SortOrder.BEST else SortOrder.NEWEST
  val secondary = if (searching) SortOrder.NEWEST else SortOrder.OLDEST
  val customSelected = sort != primary && sort != secondary
  var menuOpen by remember { mutableStateOf(false) }
  val shape = RoundedCornerShape(10.dp)
  val moreSortsDesc = stringResource(R.string.bento_more_sorts)

  Box(modifier.testTag("bento-sort-control")) {
    Row(
      Modifier
        .clip(shape)
        .background(t.paper2)
        .border(1.dp, t.line2.copy(alpha = 0.5f), shape)
        .padding(3.dp)
        .selectableGroup(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      BentoSortPill(
        label = stringResource(primary.chipLabelRes()),
        selected = sort == primary,
        onClick = { onSort(primary) },
      )
      BentoSortPill(
        label = stringResource(if (customSelected) sort.chipLabelRes() else secondary.chipLabelRes()),
        selected = sort == secondary || customSelected,
        onClick = { if (customSelected) menuOpen = true else onSort(secondary) },
      )
      Box(
        Modifier
          .minimumInteractiveComponentSize()
          .size(36.dp, 40.dp)
          .clip(RoundedCornerShape(7.dp))
          .clickable(role = Role.Button, onClick = { menuOpen = true })
          .semantics { contentDescription = moreSortsDesc }
          .testTag("bento-sort-more"),
        contentAlignment = Alignment.Center,
      ) {
        Icon(Icons.Rounded.ArrowDropDown, contentDescription = null, tint = t.ink2, modifier = Modifier.size(18.dp))
      }
    }
    DropdownMenu(
      expanded = menuOpen,
      onDismissRequest = { menuOpen = false },
      shape = MaterialTheme.shapes.medium,
      containerColor = t.paper,
      tonalElevation = 0.dp,
      shadowElevation = 0.dp,
      border = BorderStroke(Sun.Border, t.line),
    ) {
      sortChoices(searching).forEach { order ->
        val sel = order == sort
        DropdownMenuItem(
          text = { Text(stringResource(order.labelRes()), style = SunType.Body, color = if (sel) t.onMarker else t.ink) },
          trailingIcon = if (sel) ({ Icon(Icons.Rounded.Check, contentDescription = null, tint = t.onMarker) }) else null,
          onClick = { menuOpen = false; onSort(order) },
          modifier = Modifier
            .heightIn(min = 48.dp)
            .then(if (sel) Modifier.background(t.marker) else Modifier)
            .semantics { selected = sel; role = Role.RadioButton },
        )
      }
    }
  }
}

@Composable
private fun BentoSortPill(label: String, selected: Boolean, onClick: () -> Unit) {
  val t = LocalSunlight.current
  val pillShape = RoundedCornerShape(7.dp)
  Box(
    Modifier
      .minimumInteractiveComponentSize()
      .heightIn(min = 40.dp)
      .clip(pillShape)
      .background(if (selected) t.paper else Color.Transparent)
      .then(if (selected) Modifier.border(1.dp, t.line2.copy(alpha = 0.6f), pillShape) else Modifier)
      .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 6.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text = label,
      style = if (selected) SunType.CaptionBold else SunType.Caption,
      color = if (selected) t.ink else t.ink2,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun BentoViewModeToggle(
  viewMode: ResultViewMode,
  onViewMode: (ResultViewMode) -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val shape = RoundedCornerShape(10.dp)
  val groupDesc = stringResource(R.string.view_mode_group)
  Row(
    modifier
      .clip(shape)
      .background(t.paper2)
      .border(1.dp, t.line2.copy(alpha = 0.5f), shape)
      .padding(3.dp)
      .selectableGroup()
      .semantics { contentDescription = groupDesc },
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    BentoViewSegment(
      icon = Icons.Outlined.GridView,
      label = stringResource(R.string.view_grid),
      selected = viewMode == ResultViewMode.GRID,
      onClick = { onViewMode(ResultViewMode.GRID) },
      modifier = Modifier.testTag("view-mode-grid"),
    )
    BentoViewSegment(
      icon = Icons.AutoMirrored.Outlined.ViewList,
      label = stringResource(R.string.view_list),
      selected = viewMode == ResultViewMode.LIST,
      onClick = { onViewMode(ResultViewMode.LIST) },
      modifier = Modifier.testTag("view-mode-list"),
    )
  }
}

@Composable
private fun BentoViewSegment(
  icon: ImageVector,
  label: String,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val pillShape = RoundedCornerShape(7.dp)
  Box(
    modifier
      .minimumInteractiveComponentSize()
      .size(40.dp, 40.dp)
      .clip(pillShape)
      .background(if (selected) t.paper else Color.Transparent)
      .then(if (selected) Modifier.border(1.dp, t.line2.copy(alpha = 0.6f), pillShape) else Modifier)
      .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
      .semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
  ) {
    Icon(icon, contentDescription = null, tint = if (selected) t.ink else t.ink2, modifier = Modifier.size(18.dp))
  }
}
