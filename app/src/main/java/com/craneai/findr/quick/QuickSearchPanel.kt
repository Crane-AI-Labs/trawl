package com.craneai.findr.quick

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.craneai.findr.R
import com.craneai.findr.apps.AppSearchEntry
import com.craneai.findr.apps.QuickDisplayItem
import com.craneai.findr.core.CalcResult
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.InlineCalculator
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.SearchHit
import kotlinx.coroutines.delay
import com.craneai.findr.ui.common.AppIcon
import com.craneai.findr.ui.common.BrandMark
import android.widget.Toast
import com.craneai.findr.ui.common.ExternalFileActions
import com.craneai.findr.ui.common.FileThumbnail
import com.craneai.findr.ui.common.OpenResult
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.appString
import com.craneai.findr.ui.common.highlightedSnippet
import com.craneai.findr.ui.common.icon
import com.craneai.findr.ui.common.labelRes
import com.craneai.findr.ui.privacy.SensitiveChip
import com.craneai.findr.ui.search.BindQuery
import com.craneai.findr.ui.search.FileActionSheet
import com.craneai.findr.ui.theme.LocalReduceMotion
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunButton
import com.craneai.findr.ui.theme.SunTextButton
import com.craneai.findr.ui.theme.SunType

/**
 * Concept 2B Floating Overlay Sheet: a translucent dimmed scrim (tap outside to return to the
 * underlying app) and a single frameless 24dp floating card with inline Concept 2B kind chips,
 * compact actionable results with 1-tap Sun-Gold Share, and a clean Full app button.
 *
 * Takes plain state and callbacks so it can be previewed and tested without an Activity.
 */
@Composable
internal fun QuickSearchPanel(
  state: QuickUiState,
  mode: QuickMode,
  text: TextFieldState,
  reopen: Int,
  offerTile: Boolean,
  onQuery: (String) -> Unit,
  onFilter: (KindFilter) -> Unit = {},
  onFocused: () -> Unit,
  onTyping: (Boolean) -> Unit,
  onHitsDrawn: () -> Unit,
  onResultsShown: (Int) -> Unit,
  onClose: () -> Unit,
  onShare: (IndexedFile) -> Unit,
  onCopy: (IndexedFile) -> Unit,
  onOpen: (IndexedFile) -> Unit,
  onShowFolder: (IndexedFile) -> Unit,
  onMarkSensitive: (IndexedFile, Boolean) -> Unit,
  onUnlock: () -> Unit,
  onOpenFindr: () -> Unit,
  onAddTile: () -> Unit,
  onDeclineTile: () -> Unit,
  onCopyCalc: (String) -> Unit = {},
  onOpenApp: (AppSearchEntry) -> Unit = {},
) {
  val focus = remember { FocusRequester() }
  val keyboard = LocalSoftwareKeyboardController.current
  val listState = rememberLazyListState()
  val reduce = LocalReduceMotion.current
  val t = LocalSunlight.current
  val isDark = t.paper.red < 0.2f

  // Calm self-contained floating entrance (replaces Android launcher shared-bounds stretch morph).
  val entrance = remember { Animatable(if (reduce) 1f else 0f) }
  LaunchedEffect(reopen, reduce) {
    if (reduce) {
      entrance.snapTo(1f)
    } else {
      entrance.snapTo(0f)
      entrance.animateTo(1f, animationSpec = tween(durationMillis = 125))
    }
  }

  BindQuery(text, onQuery)
  // Opened (or reopened): focus the box and raise the keyboard. Only clear text when explicitly reopened
  // (onNewIntent bumps `reopen`) or while locked, so frame-1 cold-start typing and rotation never lose input.
  var lastClearedReopen by rememberSaveable { mutableIntStateOf(reopen) }
  LaunchedEffect(reopen, mode) {
    if (mode != QuickMode.SEARCH) {
      text.clearText()
      keyboard?.hide()
      return@LaunchedEffect
    }
    if (reopen > lastClearedReopen) {
      lastClearedReopen = reopen
      text.clearText()
    }
    focus.requestFocus()
    keyboard?.show()
  }
  val items = state.resolvedItems
  // A new list is on screen one frame after it was composed: tell the view model, for the timing log.
  LaunchedEffect(items) {
    if (items.isNotEmpty()) {
      withFrameNanos { }
      onHitsDrawn()
    }
    listState.scrollToItem(0)
  }
  LaunchedEffect(state.resultsQuery, state.searching) {
    if (state.resultsQuery.isNotEmpty() && !state.searching) onResultsShown(items.size)
  }
  LaunchedEffect(text) {
    snapshotFlow { text.text.isNotEmpty() }.collect { onTyping(it) }
  }

  val closeLabel = stringResource(R.string.quick_close)
  val targetScrim = if (isDark) 0.54f else 0.34f
  val cardShape = RoundedCornerShape(24.dp)

  Box(
    Modifier
      .fillMaxSize()
      .background(Color.Black.copy(alpha = targetScrim * entrance.value))
      .clickable(interactionSource = null, indication = null, onClickLabel = closeLabel, onClick = onClose)
      .imePadding(),
  ) {
    Surface(
      modifier = Modifier
        .align(Alignment.TopCenter)
        .statusBarsPadding()
        .navigationBarsPadding()
        .padding(horizontal = 10.dp, vertical = 10.dp)
        .widthIn(max = 560.dp)
        .fillMaxWidth()
        .graphicsLayer {
          val p = entrance.value
          alpha = p
          val scale = 0.97f + 0.03f * p
          scaleX = scale
          scaleY = scale
          translationY = -(1f - p) * 8.dp.toPx()
        }
        // A tap on the card is the card's: it must not fall through to the scrim and close the panel.
        .pointerInput(Unit) { detectTapGestures { } }
        .testTag("quick-overlay-card"),
      shape = cardShape,
      color = t.paper,
      contentColor = t.ink,
      tonalElevation = 0.dp,
      shadowElevation = 0.dp,
      border = BorderStroke(1.dp, t.line2.copy(alpha = 0.45f)),
    ) {
      Column {
        if (mode != QuickMode.SEARCH) {
          LockedCard(mode, onUnlock)
          return@Column
        }
        // Frameless top query header (zero double-bordered nested search box!)
        FramelessQuickHeader(
          text = text,
          focus = focus,
          onFocused = onFocused,
          onOpenFindr = onOpenFindr,
        )
        Box(Modifier.fillMaxWidth().height(1.dp).background(t.line2.copy(alpha = 0.28f)))
        // Concept 2B horizontal Kind chips (All, Photos, Documents, Audio, Videos, Screenshots)
        QuickKindChipsStrip(
          selected = state.filter,
          onSelect = onFilter,
        )
        // Offline Inline Calculator & Unit Converter instant answer card (< 0.1 ms, zero network).
        val liveQuery = text.text.toString()
        val calc = remember(liveQuery, mode) {
          if (mode == QuickMode.SEARCH) InlineCalculator.evaluate(liveQuery) else null
        }
        if (calc != null) {
          QuickCalcCard(
            calc = calc,
            onCopied = onCopyCalc,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
          )
        }
        // Where the search is: words at once, meaning a moment later (one line, so rows never jump).
        if (text.text.isNotEmpty() && state.searching) {
          Row(Modifier.padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Schedule, contentDescription = null, tint = t.ink2, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.search_status_words), style = SunType.Caption, color = t.ink2)
          }
        }
        SensitiveChip(state.hiddenCount, state.revealedForNow && state.showsSensitive, Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        Body(
          state = state,
          items = items,
          listState = listState,
          offerTile = offerTile,
          hasCalc = calc != null,
          onShare = onShare,
          onCopy = onCopy,
          onOpen = onOpen,
          onOpenApp = onOpenApp,
          onShowFolder = onShowFolder,
          onMarkSensitive = onMarkSensitive,
          onOpenFindr = onOpenFindr,
          onAddTile = onAddTile,
          onDeclineTile = onDeclineTile,
          modifier = Modifier.weight(1f, fill = false),
        )
        // Quiet footer when results are showing (NO "• Offline" badge — ultra-clean).
        if (items.isNotEmpty() || (state.resultsQuery.isNotEmpty() && calc == null)) {
          QuickOverlayFooter(
            hitCount = items.size,
            searching = state.searching,
            onOpenFindr = onOpenFindr,
          )
        }
      }
    }
  }
}

@Composable
private fun FramelessQuickHeader(
  text: TextFieldState,
  focus: FocusRequester,
  onFocused: () -> Unit,
  onOpenFindr: () -> Unit,
) {
  val t = LocalSunlight.current
  val hint = stringResource(R.string.quick_hint)
  val clearLabel = stringResource(R.string.quick_clear)
  val fullAppLabel = stringResource(R.string.quick_full_app)

  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 54.dp)
      .padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)
      .testTag("quick-frameless-header"),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    BrandMark(26.dp)
    Spacer(Modifier.width(10.dp))
    BasicTextField(
      state = text,
      modifier = Modifier
        .weight(1f)
        .heightIn(min = 40.dp)
        .focusRequester(focus)
        // The person is about to type: load the text model now so the meaning pass does not wait for it.
        .onFocusChanged { if (it.isFocused) onFocused() }
        .semantics { contentDescription = hint },
      textStyle = SunType.BodyLarge.copy(fontSize = 16.5.sp, fontWeight = FontWeight.Bold, color = t.ink),
      cursorBrush = SolidColor(t.marker),
      lineLimits = TextFieldLineLimits.SingleLine,
      keyboardOptions = KeyboardOptions(
        capitalization = KeyboardCapitalization.None,
        autoCorrectEnabled = false,
        imeAction = ImeAction.Search,
      ),
      onKeyboardAction = KeyboardActionHandler { },
      decorator = { inner ->
        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
          if (text.text.isEmpty()) {
            Text(
              hint,
              style = SunType.BodyLarge.copy(fontSize = 16.sp),
              color = t.ink2,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
          inner()
        }
      },
    )
    if (text.text.isNotEmpty()) {
      Box(
        Modifier
          .minimumInteractiveComponentSize()
          .size(34.dp)
          .clip(CircleShape)
          .background(t.paper2)
          .border(1.dp, t.line2.copy(alpha = 0.4f), CircleShape)
          .clickable(role = Role.Button, onClick = { text.setTextAndPlaceCursorAtEnd("") })
          .semantics { contentDescription = clearLabel }
          .testTag("quick-clear-btn"),
        contentAlignment = Alignment.Center,
      ) {
        Icon(Icons.Rounded.Close, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
      }
      Spacer(Modifier.width(4.dp))
    }
    Box(
      Modifier
        .minimumInteractiveComponentSize()
        .size(34.dp)
        .clip(RoundedCornerShape(10.dp))
        .background(t.paper2)
        .border(1.dp, t.line2.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
        .clickable(role = Role.Button, onClick = onOpenFindr)
        .semantics { contentDescription = fullAppLabel }
        .testTag("quick-open-full-app"),
      contentAlignment = Alignment.Center,
    ) {
      Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
    }
  }
}

private val QUICK_KIND_ORDER: List<KindFilter> = listOf(
  KindFilter.ALL,
  KindFilter.PHOTOS,
  KindFilter.DOCUMENTS,
  KindFilter.AUDIO,
  KindFilter.VIDEOS,
  KindFilter.SCREENSHOTS,
)

@Composable
private fun QuickKindChipsStrip(
  selected: KindFilter,
  onSelect: (KindFilter) -> Unit,
) {
  val t = LocalSunlight.current
  val groupDesc = stringResource(R.string.filter_group)
  Row(
    Modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState())
      .padding(horizontal = 12.dp, vertical = 8.dp)
      .selectableGroup()
      .semantics { contentDescription = groupDesc }
      .testTag("quick-kind-chips"),
    horizontalArrangement = Arrangement.spacedBy(6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    QUICK_KIND_ORDER.forEach { kind ->
      val active = kind == selected
      val label = stringResource(kind.labelRes())
      Row(
        Modifier
          .minimumInteractiveComponentSize()
          .heightIn(min = 34.dp)
          .clip(CircleShape)
          .background(if (active) t.marker else t.paper2)
          .border(
            width = if (active) Sun.Border else 1.dp,
            color = if (active) t.onMarker else t.line2.copy(alpha = 0.45f),
            shape = CircleShape,
          )
          .selectable(selected = active, role = Role.RadioButton, onClick = { onSelect(kind) })
          .padding(horizontal = 11.dp, vertical = 6.dp)
          .testTag("quick-chip-${kind.name.lowercase()}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
      ) {
        if (kind != KindFilter.ALL) {
          Icon(
            imageVector = kind.icon(),
            contentDescription = null,
            tint = if (active) t.onMarker else t.ink2,
            modifier = Modifier.size(15.dp),
          )
        }
        Text(
          text = label,
          style = if (active) SunType.CaptionBold else SunType.Caption,
          color = if (active) t.onMarker else t.ink,
          maxLines = 1,
        )
      }
    }
  }
}

@Composable
private fun QuickCalcCard(
  calc: CalcResult,
  onCopied: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val context = LocalContext.current
  val stacked = LocalDensity.current.fontScale >= 1.3f
  val clipLabel = stringResource(R.string.quick_calc_label)
  val copyLabel = stringResource(R.string.quick_calc_copy)
  val copiedLabel = stringResource(R.string.quick_calc_copied)
  var copied by remember(calc.copyValue) { mutableStateOf(false) }

  LaunchedEffect(copied, calc.copyValue) {
    if (copied) {
      delay(1500L)
      copied = false
    }
  }

  val doCopy: () -> Unit = {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText(clipLabel, calc.copyValue))
    copied = true
    onCopied(calc.copyValue)
  }

  val cardShape = RoundedCornerShape(16.dp)
  val infoPart: @Composable (Modifier) -> Unit = { partMod ->
    Column(partMod, verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        text = calc.expression,
        style = SunType.Caption,
        color = t.ink2,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = calc.formatted,
        style = SunType.Heading.copy(fontSize = 24.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
        color = t.ink,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag("quick-calc-result"),
      )
      calc.detail?.let { extra ->
        Text(
          text = extra,
          style = SunType.Caption,
          color = t.ink2,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }

  val copyButton: @Composable () -> Unit = {
    Row(
      Modifier
        .minimumInteractiveComponentSize()
        .heightIn(min = 38.dp)
        .clip(CircleShape)
        .background(if (copied) t.action else t.marker)
        .border(Sun.Border, if (copied) t.action else t.onMarker, CircleShape)
        .clickable(role = Role.Button, onClick = doCopy)
        .padding(horizontal = 12.dp, vertical = 7.dp)
        .testTag("quick-calc-copy"),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
      Icon(
        imageVector = if (copied) Icons.Rounded.Check else Icons.Outlined.ContentCopy,
        contentDescription = null,
        tint = if (copied) t.onAction else t.onMarker,
        modifier = Modifier.size(15.dp),
      )
      Text(
        text = if (copied) copiedLabel else copyLabel,
        style = SunType.CaptionBold,
        color = if (copied) t.onAction else t.onMarker,
        maxLines = 1,
      )
    }
  }

  val containerMod = modifier
    .fillMaxWidth()
    .clip(cardShape)
    .background(t.paper2)
    .border(Sun.Border, t.marker, cardShape)
    .padding(horizontal = 14.dp, vertical = 12.dp)
    .testTag("quick-calc-card")

  if (stacked) {
    Column(containerMod, verticalArrangement = Arrangement.spacedBy(10.dp)) {
      infoPart(Modifier.fillMaxWidth())
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        copyButton()
      }
    }
  } else {
    Row(
      containerMod,
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      infoPart(Modifier.weight(1f))
      copyButton()
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Body(
  state: QuickUiState,
  items: List<QuickDisplayItem>,
  listState: LazyListState,
  offerTile: Boolean,
  hasCalc: Boolean,
  onShare: (IndexedFile) -> Unit,
  onCopy: (IndexedFile) -> Unit,
  onOpen: (IndexedFile) -> Unit,
  onOpenApp: (AppSearchEntry) -> Unit,
  onShowFolder: (IndexedFile) -> Unit,
  onMarkSensitive: (IndexedFile, Boolean) -> Unit,
  onOpenFindr: () -> Unit,
  onAddTile: () -> Unit,
  onDeclineTile: () -> Unit,
  modifier: Modifier = Modifier,
) {
  // The file whose long-press sheet is open, by uri so a new result list closes it by itself.
  var sheetUri by rememberSaveable { mutableStateOf<String?>(null) }
  val sheetFile = sheetUri?.let { uri -> state.hits.firstOrNull { it.file.uri == uri }?.file }
  val sheetContext = LocalContext.current
  sheetFile?.let { file ->
    FileActionSheet(
      file = file,
      onShare = { sheetUri = null; onShare(file) },
      onCopy = { sheetUri = null; onCopy(file) },
      onOpen = { sheetUri = null; onOpen(file) },
      onShowFolder = { sheetUri = null; onShowFolder(file) },
      onOpenWith = {
        sheetUri = null
        if (ExternalFileActions.openWith(sheetContext, file) == OpenResult.NO_APP) {
          Toast.makeText(sheetContext, R.string.snack_no_app, Toast.LENGTH_SHORT).show()
        }
      },
      onCopyFilePath = {
        sheetUri = null
        when (ExternalFileActions.copyFilePath(sheetContext, file)) {
          OpenResult.COPIED -> Toast.makeText(sheetContext, R.string.snack_path_copied, Toast.LENGTH_SHORT).show()
          OpenResult.NO_APP -> Toast.makeText(sheetContext, R.string.snack_no_app, Toast.LENGTH_SHORT).show()
          else -> {}
        }
      },
      onMarkSensitive = { on -> sheetUri = null; onMarkSensitive(file, on) },
      onDismiss = { sheetUri = null },
    )
  }
  when {
    items.isNotEmpty() -> LazyColumn(
      state = listState,
      modifier = modifier.fillMaxWidth(),
      contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      itemsIndexed(
        items,
        key = { _, item -> item.key },
        contentType = { _, item -> when (item) { is QuickDisplayItem.App -> "quick-app"; is QuickDisplayItem.File -> "quick-file" } },
      ) { index, item ->
        when (item) {
          is QuickDisplayItem.App -> QuickAppRow(
            app = item.app,
            isTopHit = index == 0,
            onOpen = { onOpenApp(item.app) },
          )
          is QuickDisplayItem.File -> QuickResultRow(
            hit = item.hit,
            isTopHit = index == 0,
            onOpen = { onOpen(item.hit.file) },
            onShare = { onShare(item.hit.file) },
            onLongPress = { sheetUri = item.hit.file.uri },
          )
        }
      }
      if (offerTile) {
        item(key = "tile-offer", contentType = "tile-offer") {
          TileOfferCard(onAddTile, onDeclineTile)
        }
      }
    }
    state.notSetUp && !hasCalc -> Message(appString(R.string.quick_not_set_up), actionLabel = appString(R.string.quick_open_findr), onAction = onOpenFindr)
    state.nothingFound && !hasCalc -> Message(
      stringResource(R.string.quick_nothing, state.resultsQuery).let { base ->
        if (state.indexIncomplete) stringResource(R.string.message_then_sentence, base, appString(R.string.quick_nothing_incomplete)) else base
      },
    )
    else -> Spacer(Modifier.height(6.dp))
  }
}

@Composable
private fun QuickAppRow(
  app: AppSearchEntry,
  isTopHit: Boolean,
  onOpen: () -> Unit,
) {
  val t = LocalSunlight.current
  val stacked = LocalDensity.current.fontScale >= 1.3f
  val openLabel = stringResource(R.string.action_open)
  val appBadge = stringResource(R.string.app_badge_label)
  val subtitle = app.categoryLabel.ifBlank { appBadge }
  val rowShape = RoundedCornerShape(14.dp)

  val infoPart: @Composable (Modifier) -> Unit = { partMod ->
    Row(
      partMod
        .clip(RoundedCornerShape(10.dp))
        .clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpen)
        .semantics(mergeDescendants = true) {}
        .testTag("quick-app-open-${app.packageName}"),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      AppIcon(
        packageName = app.packageName,
        size = 40.dp,
        modifier = Modifier.clearAndSetSemantics { },
      )
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = app.name,
          style = SunType.CaptionBold.copy(fontSize = 14.sp),
          color = t.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = subtitle,
          style = SunType.Caption,
          color = t.ink2,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }

  val openPill: @Composable () -> Unit = {
    Row(
      Modifier
        .minimumInteractiveComponentSize()
        .heightIn(min = 34.dp)
        .clip(CircleShape)
        .background(if (isTopHit) t.marker else t.paper)
        .border(
          width = if (isTopHit) Sun.Border else 1.dp,
          color = if (isTopHit) t.onMarker else t.line2.copy(alpha = 0.5f),
          shape = CircleShape,
        )
        .clickable(role = Role.Button, onClick = onOpen)
        .padding(horizontal = 10.dp, vertical = 6.dp)
        .testTag("quick-app-launch-${app.packageName}"),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Icon(
        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
        contentDescription = null,
        tint = if (isTopHit) t.onMarker else t.ink,
        modifier = Modifier.size(14.dp),
      )
      Text(
        text = openLabel,
        style = SunType.CaptionBold,
        color = if (isTopHit) t.onMarker else t.ink,
        maxLines = 1,
      )
    }
  }

  val containerMod = Modifier
    .fillMaxWidth()
    .clip(rowShape)
    .background(t.paper2)
    .border(
      width = 1.dp,
      color = if (isTopHit) t.marker.copy(alpha = 0.65f) else t.line2.copy(alpha = 0.32f),
      shape = rowShape,
    )
    .padding(horizontal = 10.dp, vertical = 8.dp)
    .testTag("quick-app-${app.packageName}")

  if (stacked) {
    Column(containerMod, verticalArrangement = Arrangement.spacedBy(8.dp)) {
      infoPart(Modifier.fillMaxWidth())
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        openPill()
      }
    }
  } else {
    Row(
      containerMod,
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      infoPart(Modifier.weight(1f))
      openPill()
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QuickResultRow(
  hit: SearchHit,
  isTopHit: Boolean,
  onOpen: () -> Unit,
  onShare: () -> Unit,
  onLongPress: () -> Unit,
) {
  val t = LocalSunlight.current
  val haptics = LocalHapticFeedback.current
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(hit.file)
  val stacked = LocalDensity.current.fontScale >= 1.3f
  val shareLabel = stringResource(R.string.quick_share_action)
  val showLabel = stringResource(R.string.action_show_picture)
  val openLabel = stringResource(if (hidden) R.string.action_show_picture else R.string.action_open)
  val rowShape = RoundedCornerShape(14.dp)
  val matchSpan = remember(t.marker, t.onMarker) {
    SpanStyle(background = t.marker, color = t.onMarker, fontWeight = FontWeight.Bold)
  }
  val snippet = hit.snippet?.takeIf { it.isNotBlank() && !hidden }
  val subtitle = hit.file.relativePath.substringBeforeLast('/', missingDelimiterValue = "")
  val hiddenCopy = if (hidden) stringResource(if (blur.checking(hit.file)) R.string.preview_checking_words else R.string.preview_hidden_words) else null

  val openPart: @Composable (Modifier) -> Unit = { partModifier ->
    Row(
      partModifier
        .clip(RoundedCornerShape(10.dp))
        .combinedClickable(
          onClickLabel = openLabel,
          onClick = if (hidden) ({ blur.reveal(hit.file); Unit }) else onOpen,
          onLongClick = {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            onLongPress()
          },
        )
        .semantics(mergeDescendants = true) {
          if (hidden) customActions = listOf(CustomAccessibilityAction(showLabel) { blur.reveal(hit.file); true })
        }
        .testTag("quick-open-${hit.file.id}"),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      FileThumbnail(
        file = hit.file,
        modifier = Modifier
          .size(40.dp)
          .clip(RoundedCornerShape(10.dp))
          .then(if (hidden) Modifier.clickable { blur.reveal(hit.file) } else Modifier)
          .clearAndSetSemantics { },
        iconSize = 22.dp,
      )
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = hit.file.name,
          style = SunType.CaptionBold.copy(fontSize = 14.sp),
          color = t.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        when {
          hiddenCopy != null -> Text(
            text = hiddenCopy,
            style = SunType.Caption,
            color = t.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          snippet != null -> Text(
            text = highlightedSnippet(snippet, matchSpan),
            style = SunType.Caption,
            color = t.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          subtitle.isNotBlank() -> Text(
            text = subtitle,
            style = SunType.Caption,
            color = t.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }

  val sharePill: @Composable () -> Unit = {
    Row(
      Modifier
        .minimumInteractiveComponentSize()
        .heightIn(min = 34.dp)
        .clip(CircleShape)
        .background(if (isTopHit) t.marker else t.paper)
        .border(
          width = if (isTopHit) Sun.Border else 1.dp,
          color = if (isTopHit) t.onMarker else t.line2.copy(alpha = 0.5f),
          shape = CircleShape,
        )
        .clickable(role = Role.Button, onClick = onShare)
        .padding(horizontal = 10.dp, vertical = 6.dp)
        .testTag("quick-share-${hit.file.id}"),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Icon(
        imageVector = Icons.Outlined.Share,
        contentDescription = null,
        tint = if (isTopHit) t.onMarker else t.ink,
        modifier = Modifier.size(14.dp),
      )
      Text(
        text = shareLabel,
        style = SunType.CaptionBold,
        color = if (isTopHit) t.onMarker else t.ink,
        maxLines = 1,
      )
    }
  }

  val containerMod = Modifier
    .fillMaxWidth()
    .clip(rowShape)
    .background(t.paper2)
    .border(
      width = 1.dp,
      color = if (isTopHit) t.marker.copy(alpha = 0.65f) else t.line2.copy(alpha = 0.32f),
      shape = rowShape,
    )
    .padding(horizontal = 10.dp, vertical = 8.dp)
    .testTag("quick-result-${hit.file.id}")

  if (stacked) {
    Column(containerMod, verticalArrangement = Arrangement.spacedBy(8.dp)) {
      openPart(Modifier.fillMaxWidth())
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        sharePill()
      }
    }
  } else {
    Row(
      containerMod,
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      openPart(Modifier.weight(1f))
      sharePill()
    }
  }
}

@Composable
private fun QuickOverlayFooter(
  hitCount: Int,
  searching: Boolean,
  onOpenFindr: () -> Unit,
) {
  val t = LocalSunlight.current
  val fullAppLabel = stringResource(R.string.quick_full_app)
  val countText = when {
    searching && hitCount == 0 -> stringResource(R.string.search_status_words)
    hitCount > 0 -> pluralStringResource(R.plurals.search_status_found, hitCount, hitCount)
    else -> ""
  }
  Box(Modifier.fillMaxWidth().height(1.dp).background(t.line2.copy(alpha = 0.25f)))
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 38.dp)
      .padding(horizontal = 14.dp, vertical = 4.dp)
      .testTag("quick-overlay-footer"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(
      text = countText,
      style = SunType.Caption,
      color = t.ink2,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f, fill = false),
    )
    Row(
      Modifier
        .minimumInteractiveComponentSize()
        .clip(RoundedCornerShape(8.dp))
        .clickable(role = Role.Button, onClick = onOpenFindr)
        .padding(horizontal = 6.dp, vertical = 4.dp)
        .testTag("quick-footer-full-app"),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Text(
        text = fullAppLabel,
        style = SunType.CaptionBold,
        color = t.ink,
        maxLines = 1,
      )
      Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, tint = t.ink, modifier = Modifier.size(14.dp))
    }
  }
}

/** What the panel says instead of a search box while the phone or Findr is locked. It names nothing and lists nothing. */
@Composable
private fun LockedCard(mode: QuickMode, onUnlock: () -> Unit) {
  Column(
    Modifier
      .fillMaxWidth()
      .verticalScroll(rememberScrollState())
      .padding(horizontal = Sun.S24, vertical = Sun.S24),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Icon(Icons.Rounded.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(40.dp))
    Spacer(Modifier.height(Sun.S12))
    if (mode == QuickMode.DEVICE_LOCKED) {
      Text(stringResource(R.string.quick_device_locked), style = SunType.Heading, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
    } else {
      Text(appString(R.string.lock_title), style = SunType.Heading, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
      Spacer(Modifier.height(Sun.S16))
      SunButton(onClick = onUnlock, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.lock_button)) }
    }
  }
}

@Composable
private fun Message(text: String, actionLabel: String? = null, onAction: () -> Unit = {}) {
  Column(
    Modifier
      .fillMaxWidth()
      .verticalScroll(rememberScrollState())
      .padding(horizontal = Sun.S16, vertical = Sun.S16),
  ) {
    Text(text, style = SunType.BodyLarge, color = MaterialTheme.colorScheme.onSurface)
    if (actionLabel != null) {
      Spacer(Modifier.height(Sun.S8))
      SunButton(onClick = onAction, modifier = Modifier.fillMaxWidth()) { Text(actionLabel) }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TileOfferCard(onAdd: () -> Unit, onDecline: () -> Unit) {
  val lineColor = MaterialTheme.colorScheme.outline
  Column(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(14.dp))
      .background(MaterialTheme.colorScheme.surfaceVariant)
      .drawBehind { drawLine(lineColor, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = Sun.Border.toPx()) }
      .padding(horizontal = Sun.S16, vertical = Sun.S12),
  ) {
    Text(stringResource(R.string.quick_add_tile_title), style = SunType.BodyLarge.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.onSurface)
    Text(stringResource(R.string.quick_add_tile_body), style = SunType.Body, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S8, Alignment.End), modifier = Modifier.fillMaxWidth().padding(top = Sun.S8)) {
      SunTextButton(onClick = onDecline) { Text(stringResource(R.string.quick_add_tile_no)) }
      SunButton(onClick = onAdd) { Text(stringResource(R.string.quick_add_tile_yes)) }
    }
  }
}
