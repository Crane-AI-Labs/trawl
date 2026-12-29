package trawl.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import trawl.desktop.ui.search.*
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.LearningSpeed
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import trawl.desktop.AppController
import trawl.desktop.Hold
import trawl.desktop.IndexUi
import trawl.desktop.InlineQueryFilters
import trawl.desktop.LargeFolderAlert
import trawl.desktop.Phase
import trawl.desktop.ResultRow
import trawl.desktop.ResultsUi
import trawl.desktop.Screen
import trawl.desktop.apps.AppCatalog
import trawl.desktop.apps.AppEntry
import trawl.desktop.t
import trawl.desktop.tn

/** Stacked-layers icon for the `All` filter chip so `Apps` owns the 3x3 launchpad grid icon cleanly. */
private val AllFilesIcon by lazy {
  ImageVector.Builder("layers", 24.dp, 24.dp, 24f, 24f)
    .addPath(addPathNodes("M11.99 18.54l-7.37-5.73L3 14.07l9 7 9-7-1.63-1.27-7.38 5.74zM12 16l7.36-5.73L21 9l-9-7-9 7 1.63 1.27L12 16z"), fill = SolidColor(Color.Black))
    .build()
}

/** From this window width the status bar also has room for the "choose more" hint. */
private const val WIDE_HINTS_DP = 1400

/** A Compose key event as the pure [Keystroke] the shortcut table understands; null for key-up and for the separate typed-character event. */
internal fun KeyEvent.toStroke(): Keystroke? {
  if (type != KeyEventType.KeyDown) return null
  val cp = utf16CodePoint
  val k = when (key) {
    Key.DirectionUp -> K.UP
    Key.DirectionDown -> K.DOWN
    Key.DirectionLeft -> K.LEFT
    Key.DirectionRight -> K.RIGHT
    Key.MoveHome -> K.HOME
    Key.MoveEnd -> K.END
    Key.PageUp -> K.PAGE_UP
    Key.PageDown -> K.PAGE_DOWN
    Key.Enter, Key.NumPadEnter -> K.ENTER
    Key.Spacebar -> K.SPACE
    Key.Escape -> K.ESCAPE
    Key.Backspace -> K.BACKSPACE
    Key.Tab -> K.TAB
    Key.K -> K.LETTER_K
    Key.F -> K.LETTER_F
    Key.C -> K.LETTER_C
    Key.A -> K.LETTER_A
    Key.Y -> K.LETTER_Y
    Key.R -> K.LETTER_R
    Key.S -> K.LETTER_S
    Key.Menu -> K.MENU
    Key.F10 -> K.F10
    Key.Comma -> K.COMMA
    // "+" is Shift and "=" on most keyboards, so both mean "bigger"; the number pad has its own keys.
    Key.Plus, Key.Equals, Key.NumPadAdd -> K.PLUS
    Key.Minus, Key.NumPadSubtract -> K.MINUS
    Key.Zero, Key.NumPad0 -> K.ZERO
    else -> if (cp > 32 && !Character.isISOControl(cp)) K.CHAR else K.OTHER
  }
  val printable = if (cp > 32 && !Character.isISOControl(cp)) cp else 0
  return Keystroke(k, printable, ctrl = isCtrlPressed, meta = isMetaPressed, shift = isShiftPressed, alt = isAltPressed)
}

/**
 * Explicit user-intent key governing when [MainScreen] resets scroll position to index `0`.
 * Changes ONLY on query change, filter-chip switch, subtype switch, sort-order change, date filter change,
 * or Find Similar transitions — NEVER on item selection, opening a file, Quick Look toggle, infinite-scroll
 * page appends, or background index refreshes.
 */
internal data class ScrollResetKey(
  val query: String,
  val filter: KindFilter,
  val subType: trawl.desktop.FileSubType?,
  val sort: com.craneai.findr.core.SortOrder,
  val date: trawl.desktop.ActiveDate?,
  val similarId: Long?,
  val appsOnly: Boolean = false,
) {
  companion object {
    fun of(r: ResultsUi, appsOnly: Boolean = false): ScrollResetKey = ScrollResetKey(
      query = r.query.trim(),
      filter = r.filter,
      subType = r.subType,
      sort = r.sort,
      date = r.date,
      similarId = r.similar?.id,
      appsOnly = appsOnly,
    )
  }
}

@Composable
fun MainScreen(c: AppController, ui: MainUi = remember { MainUi() }, appCatalog: AppCatalog = AppCatalog.shared) {
  val shell = trawl.desktop.ui.quick.LocalShell.current   // null in tests and demos: Esc then never hides the window
  val query by c.query.collectAsState()
  val filter by c.filter.collectAsState()
  val subType by c.subType.collectAsState()
  val settings by c.settings.collectAsState()
  val results by c.results.collectAsState()
  val indexState by c.index.collectAsState()
  val semanticAppsGen by c.semanticAppIndex.readyGeneration.collectAsState()
  val tk = LocalSunlight.current
  val ioScope = trawl.desktop.rememberSafeCoroutineScope("main-screen", c.appLog::log)

  DisposableEffect(ui) { MainUi.current = ui; onDispose { if (MainUi.current === ui) MainUi.current = null } }
  // The shield for screenshots and screen sharing: on while sensitive files are listed (they are only listed once the person showed them).
  val sensitiveShown by c.privacy.revealed.collectAsState()
  LaunchedEffect(results.hasSensitive, sensitiveShown) { c.privacy.setSensitiveOnScreen("results", sensitiveShown && results.hasSensitive) }
  DisposableEffect(Unit) { onDispose { c.privacy.setSensitiveOnScreen("results", false) } }
  LaunchedEffect(Unit) { ui.focusSearch() }

  BoxWithConstraints(Modifier.fillMaxSize()) {
    val widthDp = maxWidth.value.toInt()
    val split = Layout.mode(widthDp) == Layout.Mode.SPLIT
    var customListW by remember { mutableStateOf<Float?>(null) }
    val minPane = 320
    val maxList = (widthDp - minPane).coerceAtLeast(minPane)
    val listW = if (split) (customListW?.toInt() ?: Layout.listWidth(widthDp)).coerceIn(minPane, maxList) else Layout.listWidth(widthDp)
    val cols = Layout.gridColumns(listW - 28)
    ui.pageRows = ((maxHeight.value - 200f) / 64f).toInt().coerceAtLeast(4)

    // ---- SEARCH PACKAGE (A): the list's shape follows the sort and date (flat when chosen), Recent is a feed, Find similar is flat ----
    val view by c.view.collectAsState()
    val inlineParsed = remember(query) { InlineQueryFilters.parse(query) }
    LaunchedEffect(inlineParsed) {
      if (inlineParsed.hasInlineFilter && !inlineParsed.appsOnly) ui.appsOnlyChip = false
    }
    val appsOnlyMode = ui.appsOnlyChip || inlineParsed.appsOnly
    var lexicalApps by remember(appCatalog) { mutableStateOf<List<AppEntry>>(emptyList()) }
    var semanticApps by remember(appCatalog) { mutableStateOf<List<AppEntry>>(emptyList()) }
    LaunchedEffect(appCatalog, query, filter, ui.appsOnlyChip, view.date != null, view.similar != null, subType != null, semanticAppsGen) {
      semanticApps = emptyList()
      val lexical = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        MainApps.match(
          catalog = appCatalog,
          rawQuery = query,
          filter = filter,
          appsOnlyChip = ui.appsOnlyChip,
          hasDate = view.date != null,
          hasSimilar = view.similar != null,
          hasSubType = subType != null,
        )
      }
      lexicalApps = lexical
      // Stage-2 semantic app blending for Apps-only mode (mixed mode blends when results.complete lands below).
      val parsed = InlineQueryFilters.parse(query)
      val qSem = parsed.remainingQuery.trim()
      if ((ui.appsOnlyChip || parsed.appsOnly) &&
        qSem.length >= trawl.desktop.apps.SemanticAppIndex.MIN_QUERY_CHARS &&
        c.semanticAppIndex.ready
      ) {
        val qv = c.searchApi.embedQuery(qSem, lane = "main-apps")
        semanticApps = MainApps.matchSemantic(
          semanticIndex = c.semanticAppIndex,
          queryVec = qv,
          rawQuery = query,
          filter = filter,
          appsOnlyChip = ui.appsOnlyChip,
          hasDate = view.date != null,
          hasSimilar = view.similar != null,
          hasSubType = subType != null,
          existing = lexical,
        )
      }
    }
    LaunchedEffect(results.complete, results.query, filter, ui.appsOnlyChip, view.date != null, view.similar != null, subType != null, indexState.modelReady, semanticAppsGen) {
      if (!results.complete || results.browse || appsOnlyMode || !c.semanticAppIndex.ready) return@LaunchedEffect
      val rq = results.query.trim()
      if (rq.length < trawl.desktop.apps.SemanticAppIndex.MIN_QUERY_CHARS) return@LaunchedEffect
      if (!rq.equals(query.trim(), ignoreCase = true)) return@LaunchedEffect
      val qv = c.searchApi.embedQuery(rq, lane = "main")
      semanticApps = MainApps.matchSemantic(
        semanticIndex = c.semanticAppIndex,
        queryVec = qv,
        rawQuery = query,
        filter = filter,
        appsOnlyChip = ui.appsOnlyChip,
        hasDate = view.date != null,
        hasSimilar = view.similar != null,
        hasSubType = subType != null,
        existing = lexicalApps,
      )
    }
    val matchedApps = remember(lexicalApps, semanticApps) {
      if (semanticApps.isEmpty()) lexicalApps else lexicalApps + semanticApps
    }
    val effectiveApps = if (appsOnlyMode) {
      matchedApps
    } else if (!results.browse && results.query.trim().equals(query.trim(), ignoreCase = true)) {
      matchedApps
    } else {
      emptyList()
    }
    val appById = remember(effectiveApps) { effectiveApps.associateBy { it.syntheticId } }
    val listMode = ui.viewMode == ResultViewMode.LIST
    val style = remember(results.browse, results.sort, results.date, results.similar) { listStyleOf(results) }
    val layoutCache = remember { ResultsLayoutCache() }
    val built = remember(
      results.epoch, results.rows.size, results.appendedTail, results.complete,
      ui.showWeak, cols, ui.recentAll, listMode, style, effectiveApps, appsOnlyMode,
    ) {
      if (appsOnlyMode) {
        ResultsLayout.buildAppsOnly(effectiveApps, cols)
      } else {
        layoutCache.resolve(
          results = results,
          showWeak = ui.showWeak,
          cols = cols,
          style = style,
          recentDocRows = if (ui.recentAll) Int.MAX_VALUE else ResultsLayout.RECENT_DOC_ROWS,
          forceList = listMode,
          apps = effectiveApps,
        )
      }
    }
    ui.order = built.ids
    val selectedApp: AppEntry? = ui.selected?.let { appById[it] }
    val selectedRow: ResultRow? = if (selectedApp != null) null else ui.selected?.let { id -> c.rowById(id) ?: results.rows.firstOrNull { it.file.id == id } }
    val listState = rememberLazyListState()
    val seedKey = "${results.query}|${results.similar?.id}|$appsOnlyMode|${if (appsOnlyMode) inlineParsed.remainingQuery else ""}"
    val scrollResetKey = remember(results.query, results.filter, results.subType, results.sort, results.date, results.similar, appsOnlyMode) {
      ScrollResetKey.of(results, appsOnlyMode)
    }
    var atTop by remember { mutableStateOf(true) }
    val pendingRestore by c.pendingSimilarRestore.collectAsState()

    DisposableEffect(c, ui, listState) {
      c.captureViewport = { Triple(ui.selected, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) }
      onDispose { c.captureViewport = { Triple(null, 0, 0) } }
    }

    LaunchedEffect(results, effectiveApps, appsOnlyMode, pendingRestore) {
      val restore = pendingRestore
      if (restore != null && results.similar == null && results.query.trim() == restore.query.trim()) {
        val restoredId = restore.selectedId?.takeIf { built.containsId(it) } ?: built.ids.firstOrNull()
        ui.userMoved = restoredId != null
        ui.selected = restoredId
        ui.picked = emptySet()
        ui.anchor = restoredId
        ui.lastQuery = seedKey
        ui.menu = null
        val maxIdx = (built.entries.size - 1).coerceAtLeast(0)
        val targetIdx = restore.scrollIndex.coerceIn(0, maxIdx)
        val targetOff = restore.scrollOffset.coerceAtLeast(0)
        atTop = targetIdx == 0 && targetOff == 0
        listState.scrollToItem(targetIdx, targetOff)
        if (results.complete) c.consumeSimilarRestore(restore)
        return@LaunchedEffect
      }
      // Incremental browse page append: NEVER touch scroll position, selection, picked set, or recentAll!
      if (!appsOnlyMode && results.appendedTail.isNotEmpty()) {
        return@LaunchedEffect
      }
      // A new question (or a new "Find similar" seed) starts at the best hit with nothing else chosen; the same question refreshed (meaning
      // landing on the words, the index growing) keeps the selection and the choice by id and leaves the scroll where it is.
      val fresh = seedKey.trim() != ui.lastQuery.trim()
      if (fresh) ui.userMoved = false
      val liveAtTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
      // Someone who scrolled away from the top is browsing, so their place is kept as if they had chosen it.
      ui.selected = ResultNav.reconcile(ui.selected, ui.lastQuery, seedKey, built.ids, userMoved = ui.userMoved || !liveAtTop)
      if (fresh) { ui.picked = emptySet(); ui.anchor = ui.selected; ui.recentAll = false }
      else if (ui.picked.isNotEmpty()) {
        val validIds = ui.picked.filterTo(LinkedHashSet()) { it in built.ids || c.rowById(it) != null }
        ui.setPick(ui.pickState().copy(picked = validIds, anchor = ui.anchor?.takeIf { it in validIds || it in built.ids }))
      }
      ui.lastQuery = seedKey
      ui.menu = null
      // Meaning landing on the words reorders search results. Keep someone still untouched at index 0 at the top;
      // NEVER snap back to 0 during browse pagination or when the user has scrolled even 1 px down.
      if (!fresh && !results.browse && liveAtTop && !ui.userMoved) listState.scrollToItem(0)
    }
    LaunchedEffect(scrollResetKey) {
      val restore = c.pendingSimilarRestore.value
      if (restore == null || results.similar != null || results.query.trim() != restore.query.trim()) {
        atTop = true
        listState.scrollToItem(0)
      }
    }
    LaunchedEffect(listState) {
      snapshotFlow { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
        .distinctUntilChanged()
        .collect { atTop = it }
    }
    // Ages are drawn from the computer's clock (moved up to its newest file if the clock is behind) and redrawn every half minute.
    var clock by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(30_000); clock = System.currentTimeMillis() } }
    val fontScale = LocalDensity.current.fontScale
    val rowContext = RowContext(
      sort = results.sort,
      nowMs = clock + results.skewMs,
      stack = stackRows(fontScale, listW - 28),
      listMode = listMode && !appsOnlyMode,
      listWidthDp = listW,
    )
    val leave = trawl.desktop.ui.privacy.rememberLeave()
    val blur = trawl.desktop.privacy.LocalPreviewBlur.current
    val privacyUi = trawl.desktop.ui.privacy.LocalPrivacyUi.current
    fun leaveAll(ids: Collection<Long>, action: () -> Unit) { if (privacyUi == null) action() else privacyUi.leave(ids, action) }
    val pickedNow = remember(ui.picked, built) {
      if (ui.picked.isEmpty()) emptyList()
      else {
        val ordered = Picking.inOrder(built.ids, ui.picked)
        val extra = ui.picked.filter { it !in ordered }
        (ordered + extra).mapNotNull { id -> c.rowById(id) }.map { it.file }
      }
    }
    val pickActions = PickActions(
      canShare = c.canShare,
      onCopy = { val ids = pickedNow.map { it.id }; leaveAll(ids) { c.copyFiles(pickedNow) } },
      onShow = { val ids = pickedNow.map { it.id }; leaveAll(ids) { c.showInFolders(pickedNow) } },
      onShare = { val ids = pickedNow.map { it.id }; leaveAll(ids) { c.share(pickedNow) } },
      onAll = { ui.userMoved = true; ui.setPick(Picking.all(ui.pickState(), built.ids.filter { it > 0L })) }, onClose = { ui.clearPicked() },
      onRemoveFromIndex = { c.removeFromIndex(pickedNow); ui.clearPicked() },
      onSelectSimilar = pickedNow.firstOrNull()?.takeIf { c.canFindSimilar(it) }?.let { seed -> { ui.selectSimilarSeed = seed } },
      onCheckDuplicates = { c.checkDuplicatesInSelection(pickedNow) },
      onOpenClean = c::openClean,
      onOrganizeIntoFolders = { c.openOrganizeForFiles(pickedNow) },
      onMoveToFolder = {
        val ids = pickedNow.map { it.id }
        leaveAll(ids) {
          val pickedDir = Pickers.folder(title = t("multi_move_pick")) ?: return@leaveAll
          c.moveFilesToFolder(pickedNow, pickedDir.toPath()) { result ->
            if (result.movedIds.isNotEmpty()) {
              val moved = result.movedIds.toHashSet()
              val remaining = ui.picked.filterTo(LinkedHashSet()) { it !in moved }
              if (remaining.size <= 1) ui.clearPicked() else ui.picked = remaining
            }
          }
        }
      },
      onTrash = { permanent ->
        val ids = pickedNow.map { it.id }
        leaveAll(ids) {
          c.trashFiles(pickedNow, permanent = permanent) { outcome ->
            if (outcome.trashedIds.isNotEmpty()) {
              val removed = outcome.trashedIds.toHashSet()
              val remaining = ui.picked.filterTo(LinkedHashSet()) { it !in removed }
              if (remaining.size <= 1) ui.clearPicked() else ui.picked = remaining
            }
          }
        }
      },
      fileOf = c::fileOf,
    )
    LaunchedEffect(selectedRow == null) { if (selectedRow == null) { c.previewPlayer.stop(); ui.quickLook = false } }
    // Stop preview audio/video immediately whenever the selected file changes, multi-select opens, Quick Look closes, or MainScreen leaves.
    LaunchedEffect(selectedRow?.file?.id, ui.multi) { c.previewPlayer.stop() }
    LaunchedEffect(ui.quickLook) { if (!ui.quickLook) c.previewPlayer.stop() }
    DisposableEffect(Unit) { onDispose { c.previewPlayer.stop() } }
    LaunchedEffect(ui.selectAllSignal) {
      if (ui.selectAllSignal > 0) {
        val v = ui.valueFor(c.query.value)
        ui.tfv = v.copy(selection = TextRange(0, v.text.length))
      }
    }

    fun selectFileFilter(target: KindFilter) {
      ui.appsOnlyChip = false
      val stripped = MainApps.stripAppsToken(c.query.value)
      if (stripped != c.query.value) {
        c.setQuery(stripped)
        ui.tfv = TextFieldValue(stripped, TextRange(stripped.length))
      }
      c.setFilter(target)
    }

    fun selectAppsFilter() {
      if (view.similar != null) c.clearSimilar()
      val parsed = InlineQueryFilters.parse(c.query.value)
      if (parsed.hasInlineFilter && !parsed.appsOnly) {
        c.setQuery(parsed.remainingQuery)
        ui.tfv = TextFieldValue(parsed.remainingQuery, TextRange(parsed.remainingQuery.length))
      }
      ui.appsOnlyChip = true
      ui.clearPicked()
      ui.menu = null
      if (filter != KindFilter.ALL) c.setFilter(KindFilter.ALL)
    }

    fun perform(a: KeyAction, k: Keystroke): Boolean {
      val sel = selectedRow
      val selApp = selectedApp
      when (a) {
        KeyAction.FocusSearch -> { ui.focusSearch(); if (k.key == K.LETTER_K || k.key == K.LETTER_F) ui.selectAllSignal++ }
        // A plain move lets go of a multiple choice and starts the next range from where the cursor lands (SEARCH PACKAGE A).
        is KeyAction.Move -> { ui.userMoved = true; ui.selected = ResultNav.move(built.sections, built.cols, ui.selected, a.dir); ui.clearPicked(); ui.revealSelection() }
        KeyAction.Home -> { ui.userMoved = true; ui.selected = ResultNav.first(built.sections); ui.clearPicked(); ui.revealSelection() }
        KeyAction.End -> { ui.userMoved = true; ui.selected = ResultNav.last(built.sections); ui.clearPicked(); ui.revealSelection() }
        is KeyAction.Page -> { ui.userMoved = true; ui.selected = ResultNav.page(built.sections, built.cols, ui.selected, a.down, ui.pageRows); ui.clearPicked(); ui.revealSelection() }
        is KeyAction.Step -> { ui.userMoved = true; ui.selected = ResultNav.step(built.ids, ui.selected, a.delta); ui.clearPicked(); ui.revealSelection() }
        // Enter with several chosen does nothing: opening a dozen files by one key press is never what was meant.
        // Everything that hands a file to something outside Trawl asks the privacy "leave" question first when a sensitive file is among them.
        KeyAction.Open -> if (!ui.multi) {
          if (selApp != null) MainApps.launch(ioScope, c, selApp)
          else sel?.let { leave(it.file.id) { c.open(it.file) } }
        }
        KeyAction.ShowInFolder -> if (ui.multi) leaveAll(pickedNow.map { it.id }) { c.showInFolders(pickedNow) }
          else if (selApp != null) MainApps.reveal(ioScope, c, selApp)
          else sel?.let { leave(it.file.id) { c.showInFolder(it.file) } }
        KeyAction.CopyPath -> if (selApp != null) { MainApps.copyPath(c, selApp) } else sel?.let { leave(it.file.id) { c.copyPath(it.file) } }
        // ---- SEARCH PACKAGE (A) ----
        KeyAction.CopyFiles -> if (ui.multi) leaveAll(pickedNow.map { it.id }) { c.copyFiles(pickedNow) }
          else if (selApp != null) { MainApps.copyPath(c, selApp) }
          else sel?.let { leave(it.file.id) { c.copyFiles(listOf(it.file)) } }
        KeyAction.SelectAll -> if (!appsOnlyMode) {
          val fileIds = built.ids.filter { it > 0L }
          if (fileIds.isNotEmpty()) {
            ui.userMoved = true
            ui.setPick(Picking.all(ui.pickState(), fileIds))
          }
        }
        is KeyAction.Extend -> if (!appsOnlyMode) {
          val nextId = ResultNav.move(built.sections, built.cols, ui.selected, a.dir)
          if (nextId != null && nextId > 0L) {
            ui.userMoved = true
            ui.setPick(Picking.extend(ui.pickState(), built.ids.filter { it > 0L }, nextId))
            ui.revealSelection()
          }
        }
        KeyAction.ClearPicked -> ui.clearPicked()
        KeyAction.ContextMenu -> if (selApp != null) { ui.menu = MenuRequest(selApp.syntheticId, 56, 40) } else sel?.let { ui.menu = MenuRequest(it.file.id, 56, 40) }
        KeyAction.ToggleQuickLook -> if (sel != null) {
          if (ui.quickLook) c.previewPlayer.stop()
          ui.quickLook = !ui.quickLook
          ui.focusList()
        }
        KeyAction.CloseQuickLook -> { c.previewPlayer.stop(); ui.quickLook = false }
        KeyAction.ClearQuery -> { c.setQuery(""); ui.tfv = TextFieldValue("") }
        KeyAction.FindSimilar -> if (!ui.multi) sel?.let {
          if (c.canFindSimilar(it.file)) {
            if (ui.quickLook) { c.previewPlayer.stop(); ui.quickLook = false }
            c.findSimilar(it.file, nameHidden = blur.hides(it.file))
          }
        }
        KeyAction.ClearSimilar -> { c.clearSimilar(); ui.focusSearch() }
        KeyAction.HideWindow -> shell?.hideMain()
        KeyAction.Back -> Unit
        KeyAction.OpenSettings -> c.openSettings()
        is KeyAction.Zoom -> c.zoom(a.step)
        is KeyAction.TypeIntoSearch -> {
          // A character typed while a result has focus: send focus to the search box and let the typed character land there.
          // Backspace has no typed character, so it is applied here.
          val v = ui.valueFor(c.query.value)
          ui.tfv = v.copy(selection = TextRange(v.text.length))
          ui.focusSearch()
          if (a.char != 8) return false
          val shorter = v.text.dropLast(1)
          c.setQuery(shorter)
          ui.tfv = TextFieldValue(shorter, TextRange(shorter.length))
        }
      }
      return true
    }

    val dataMapOpen by c.dataMapOpen.collectAsState()
    val onKey: (KeyEvent) -> Boolean = onKey@{ e ->
      if (dataMapOpen) return@onKey false
      val k = e.toStroke() ?: return@onKey false
      val sel = ui.tfv.selection
      val ctx = KeyContext(
        screen = Screen.MAIN, zone = ui.zone, quickLook = ui.quickLook, queryBlank = query.isBlank(), hasResults = built.ids.isNotEmpty(),
        isMac = MainUi.isMac, selectionInGrid = !listMode && selectedRow?.let(::isTile) == true,
        caretAtStart = sel.collapsed && sel.start == 0, caretAtEnd = sel.collapsed && sel.end >= ui.valueFor(query).text.length,
        hasPicked = ui.multi, textSelected = !sel.collapsed, similar = view.similar != null, canHide = shell?.canHideMain == true,
      )
      val action = KeyMap.map(k, ctx) ?: return@onKey false
      perform(action, k)
    }

    CompositionLocalProvider(LocalRowContext provides rowContext) {
    Box(Modifier.fillMaxSize().onPreviewKeyEvent(onKey)) {
      Column(Modifier.fillMaxSize()) {
        // After a crash, once: offers a report to read (nothing is sent). Draws nothing otherwise.
        trawl.desktop.ui.report.CrashCard(c.reporter, openLogFolder = c::openLogFolder, modifier = Modifier.padding(horizontal = Sun.S20, vertical = Sun.S8))
        TopBar(c, ui, query)
        // Single non-wrapping horizontal row: All | Photos | Videos | Documents | Audio | Apps, then date/sort/view controls.
        FilterBarRow(c, ui, view, Modifier.fillMaxWidth().padding(horizontal = Sun.S20).padding(bottom = Sun.S8), appsOnly = appsOnlyMode) {
          FilterChip(t("filter_all"), AllFilesIcon, !appsOnlyMode && filter == KindFilter.ALL, { selectFileFilter(KindFilter.ALL) })
          // Clean 6-chip bar: All | Photos (includes Screenshots) | Videos | Documents | Audio | Apps (use inline `type:` / `ext:` for deeper filters).
          if (settings.indexPhotos || settings.indexScreenshots) FilterChip(t("filter_photos"), Icons.Photo, !appsOnlyMode && filter == KindFilter.PHOTOS, { selectFileFilter(KindFilter.PHOTOS) })
          if (settings.indexVideos) FilterChip(t("filter_videos"), Icons.Video, !appsOnlyMode && filter == KindFilter.VIDEOS, { selectFileFilter(KindFilter.VIDEOS) })
          if (settings.indexDocuments) FilterChip(t("filter_documents"), Icons.Document, !appsOnlyMode && filter == KindFilter.DOCUMENTS, { selectFileFilter(KindFilter.DOCUMENTS) })
          if (settings.indexAudio) FilterChip(t("filter_audio"), Icons.Mic, !appsOnlyMode && filter == KindFilter.AUDIO, { selectFileFilter(KindFilter.AUDIO) })
          FilterChip(t("filter_apps"), Icons.Apps, appsOnlyMode, { selectAppsFilter() })
          if (!appsOnlyMode) {
            // Privacy: how many pictures the blur holds back (press to show them all), and show or put away sensitive files. Neither is a filter.
            trawl.desktop.ui.privacy.LocalPrivacyUi.current?.let { pui ->
              trawl.desktop.ui.privacy.HiddenChip(trawl.desktop.privacy.LocalPreviewBlur.current, results.privateCandidateFiles)
              trawl.desktop.ui.privacy.SensitiveChip(pui)
            }
          }
        }
        SunDivider()
        val largeFolder by c.largeFolderAlert.collectAsState()
        val hasAnyResults = if (appsOnlyMode) effectiveApps.isNotEmpty() else (results.rows.isNotEmpty() || effectiveApps.isNotEmpty())
        Row(Modifier.weight(1f).fillMaxWidth()) {
          Column(Modifier.then(if (split) Modifier.width(listW.dp) else Modifier.weight(1f)).fillMaxHeight()) {
            // Isolated from MainScreen body so background indexing ticks never recompose ResultsList or FilterBarRow.
            MainIndexHeader(c)
            largeFolder?.let { alert ->
              LargeFolderBanner(
                alert = alert,
                onExclude = { c.excludeLargeFolder(alert) },
                onKeep = { c.keepReadingLargeFolder(alert) },
              )
            }
            ListHeader(results, appsOnly = appsOnlyMode, appCount = effectiveApps.size)
            if (ui.multi && !appsOnlyMode && pickedNow.isNotEmpty()) SelectionBar(pickedNow.size, pickActions)
            if (listMode && !appsOnlyMode && results.rows.isNotEmpty()) ListColumnHeader(view.sort, listW, ui.multi, c::setSort)
            if (!hasAnyResults) {
              val emptyResultsUi = if (appsOnlyMode) {
                val appQ = inlineParsed.remainingQuery
                results.copy(query = appQ, words = appQ, browse = appQ.isBlank(), date = null, similar = null, rows = emptyList())
              } else {
                results
              }
              EmptyResults(
                emptyResultsUi, filter, c, ui,
                Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) { detectTapGestures { ui.focusSearch() } },
                appsOnly = appsOnlyMode,
                onClearAppsFilter = { selectFileFilter(KindFilter.ALL) },
              )
            } else {
              ResultsList(
                c, built, ui, listState, Modifier.weight(1f).fillMaxWidth(),
                hasMore = !appsOnlyMode && results.browse && results.hasMoreBrowse,
                onLoadMore = c::loadMoreBrowse,
              )
            }
          }
          if (split) {
            val density = LocalDensity.current.density
            Box(
              Modifier.width(8.dp).fillMaxHeight()
                .pointerHoverIcon(PointerIcon(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.E_RESIZE_CURSOR)))
                .pointerInput(widthDp) {
                  detectHorizontalDragGestures { change, dragAmount ->
                    change.consume()
                    val base = customListW ?: Layout.listWidth(widthDp).toFloat()
                    customListW = (base + dragAmount / density).coerceIn(minPane.toFloat(), maxList.toFloat())
                  }
                },
              contentAlignment = Alignment.Center,
            ) {
              Box(Modifier.width(Sun.Hairline).fillMaxHeight().background(tk.line2))
            }
            if (ui.multi && !appsOnlyMode && pickedNow.isNotEmpty()) MultiPane(pickedNow, pickActions, Modifier.weight(1f).fillMaxHeight())
            else if (ui.quickLook && selectedRow != null) Box(Modifier.weight(1f).fillMaxHeight().background(tk.paper2))
            else PreviewPane(selectedRow, results.browsing, c, Modifier.weight(1f).fillMaxHeight(), app = selectedApp, onSelectSimilar = { ui.selectSimilarSeed = it })
          }
        }
        MainStatusBar(c, results, widthDp, onDetails = { ui.detailOpen = true })
      }
      if (ui.dateDialog) DateRangeDialog(c, ui)
      if (ui.detailOpen) MainIndexDetailDialog(c, settings) { ui.detailOpen = false }
      ui.selectSimilarSeed?.let { seed ->
        trawl.desktop.ui.clean.SelectSimilarDialog(
          seed = seed,
          c = c,
          onSelectMatches = { matched ->
            c.cacheFilesForSelection(matched)
            val ids = matched.mapTo(LinkedHashSet()) { it.id }
            ui.userMoved = true
            ui.selected = matched.firstOrNull()?.id
            ui.picked = ids
            ui.anchor = matched.firstOrNull()?.id
            ui.selectSimilarSeed = null
          },
          onDismiss = { ui.selectSimilarSeed = null },
        )
      }
      if (ui.quickLook && selectedRow != null) {
        val position = built.ids.indexOf(selectedRow.file.id) + 1
        QuickLook(selectedRow, position, built.ids.size, c) { c.previewPlayer.stop(); ui.quickLook = false }
      }
      if (dataMapOpen) {
        val mapProj by c.dataMapProjection.collectAsState()
        val mapLoading by c.dataMapLoading.collectAsState()
        val mapError by c.dataMapError.collectAsState()
        var mapPreviewTarget by remember {
          mutableStateOf<Pair<com.craneai.findr.core.IndexedFile, List<com.craneai.findr.core.IndexedFile>>?>(null)
        }
        fun dismissMapPreview() {
          c.previewPlayer.stop()
          mapPreviewTarget = null
        }
        Box(
          Modifier.fillMaxSize().onPreviewKeyEvent { e ->
            if (mapPreviewTarget != null && e.type == KeyEventType.KeyDown && (e.key == Key.Escape || e.key == Key.Spacebar)) {
              dismissMapPreview()
              true
            } else false
          },
        ) {
          trawl.desktop.ui.clean.DataMapOverlayContent(
            projection = mapProj,
            loading = mapLoading,
            error = mapError,
            onClose = {
              dismissMapPreview()
              c.closeDataMap()
            },
            onPreviewFile = { file, siblings ->
              c.previewPlayer.stop()
              mapPreviewTarget = file to siblings
            },
            onOpenInTopics = { topicId ->
              dismissMapPreview()
              c.openTopicsForTopic(topicId)
            },
            onRetry = c::openDataMap,
            previewOpen = mapPreviewTarget != null,
            onDismissPreview = ::dismissMapPreview,
          )
          mapPreviewTarget?.let { (file, siblings) ->
            val pos = (siblings.indexOfFirst { it.id == file.id }.takeIf { it >= 0 } ?: 0) + 1
            val row = c.rowById(file.id) ?: ResultRow(file = file, snippet = null, reason = null, page = null, strong = true)
            QuickLook(row = row, position = pos, total = siblings.size.coerceAtLeast(1), c = c) {
              dismissMapPreview()
            }
          }
        }
      }
    }
    }
  }
}

/** Isolated index-meter header so indexing progress ticks never trigger recomposition of [ResultsList]. */
@Composable
private fun MainIndexHeader(c: AppController) {
  val index by c.index.collectAsState()
  val line = remember(index) { MeterText.of(index) }
  val needsYou = StatusParts.cardShown(line, index)
  if (needsYou) Box(Modifier.padding(horizontal = Sun.S20, vertical = Sun.S8)) { trawl.desktop.ui.index.IndexMeter(c) }
  trawl.desktop.ui.search.RepairingNote(index.repairing)
}

/** Isolated status bar collecting `c.index` so background indexing ticks never recompose the photo grid. */
@Composable
private fun MainStatusBar(c: AppController, results: ResultsUi, widthDp: Int, onDetails: () -> Unit) {
  val index by c.index.collectAsState()
  val line = remember(index) { MeterText.of(index) }
  val needsYou = StatusParts.cardShown(line, index)
  StatusBar(
    line, index, results,
    showKeys = Layout.showKeyHints(widthDp),
    wide = widthDp >= WIDE_HINTS_DP,
    onPause = { c.setPaused(true) },
    onDetails = onDetails,
    cardShown = needsYou,
  )
}

@Composable
private fun MainIndexDetailDialog(c: AppController, settings: trawl.desktop.Settings, onDismiss: () -> Unit) {
  val index by c.index.collectAsState()
  val actions = remember(c) {
    trawl.desktop.ui.index.IndexActions(
      onPause = { c.setPaused(true) }, onResume = { c.setPaused(false) }, onReadOnBattery = { c.readOnBattery() }, onRunAnyway = { h -> c.runAnyway(h) },
      onRetryOpen = { c.service.retryOpen() }, onRetryUnreadable = { c.service.retryUnreadable() },
    )
  }
  var detail by remember { mutableStateOf<trawl.desktop.IndexAdmin.Detail?>(null) }
  LaunchedEffect(index) {
    detail = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { trawl.desktop.runCatchingNonFatal { c.service.detail() }.getOrNull() }
  }
  trawl.desktop.ui.index.IndexDetailDialog(index, detail, actions, trawl.desktop.Scope.enabledKinds(settings), onDismiss)
}

@Composable
private fun TopBar(c: AppController, ui: MainUi, query: String) {
  var addMenuOpen by remember { mutableStateOf(false) }
  val logoTapTimes = remember { ArrayDeque<Long>() }
  Row(Modifier.fillMaxWidth().padding(horizontal = Sun.S20, vertical = Sun.S12), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
    Box(
      Modifier.pointerInput(c) {
        detectTapGestures {
          val now = System.currentTimeMillis()
          while (logoTapTimes.isNotEmpty() && now - logoTapTimes.first() > 2_500L) {
            logoTapTimes.removeFirst()
          }
          logoTapTimes.addLast(now)
          val count = logoTapTimes.size
          if (count >= 7) {
            logoTapTimes.clear()
            c.openDataMap()
          } else if (count >= 4) {
            c.whisperDataMapTaps(7 - count)
          }
        }
      },
    ) {
      Wordmark(markSize = 28.dp)
    }
    Spacer(Modifier.width(Sun.S8))
    SearchField(c, ui, query, Modifier.weight(1f).widthIn(max = 760.dp))
    Spacer(Modifier.weight(0.0001f))
    Box {
      SunOutlinedButton(onClick = { addMenuOpen = !addMenuOpen }) {
        Icon(Icons.Add, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        Spacer(Modifier.width(6.dp))
        Text(t("action_add"), style = SunType.Label)
        Spacer(Modifier.width(4.dp))
        Icon(Icons.ExpandMore, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
      }
      if (addMenuOpen) {
        val close = { addMenuOpen = false }
        ChoiceMenu(
          choices = listOf(
            Choice(t("action_add_folder"), selected = false, icon = Icons.Folder) {
              close()
              Pickers.folder()?.let(c::addFolder)
            },
            Choice(t("action_add_files"), selected = false, icon = Icons.Document) {
              close()
              Pickers.files().takeIf { it.isNotEmpty() }?.let(c::addFiles)
            },
          ),
          onDismiss = close,
        )
      }
    }
    val cleanSnap by c.cleanSnapshot.collectAsState()
    val cleanReclaimable = cleanSnap?.totalReclaimableExactBytes ?: 0L
    SunOutlinedButton(onClick = c::openClean) {
      Icon(Icons.Sparkles, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
      Spacer(Modifier.width(6.dp))
      Text(t("action_clean"), style = SunType.Label)
      if (cleanReclaimable > 0L) {
        Spacer(Modifier.width(6.dp))
        Badge(formatBytes(cleanReclaimable), marker = true)
      }
    }
    SunOutlinedButton(onClick = c::openSettings) {
      Icon(Icons.Settings, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
      Spacer(Modifier.width(Sun.S8))
      Text(t("action_settings"), style = SunType.Label)
    }
  }
}

@Composable
private fun SearchField(c: AppController, ui: MainUi, query: String, modifier: Modifier) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(12.dp)
  val focused = ui.searchFocused
  Row(
    modifier.heightIn(min = Sun.Field).clip(shape).background(tk.paper).border(if (focused) 3.dp else Sun.Border, if (focused) tk.focus else tk.line, shape).padding(start = 14.dp, end = Sun.S8),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(Icons.Search, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.Icon))
    Spacer(Modifier.width(10.dp))
    Box(Modifier.weight(1f)) {
      BasicTextField(
        value = ui.valueFor(query),
        onValueChange = { ui.tfv = it; if (it.text != c.query.value) c.setQuery(it.text) },
        singleLine = true, textStyle = SunType.BodyLarge.copy(color = tk.ink), cursorBrush = SolidColor(tk.ink),
        modifier = Modifier.fillMaxWidth().focusRequester(ui.searchFocus).onFocusChanged { ui.searchFocused = it.isFocused }
          .semantics { contentDescription = t("search_hint") },
      )
      if (query.isEmpty()) Text(t("search_hint"), style = SunType.BodyLarge, color = tk.ink2)
    }
    if (query.isNotEmpty()) SunIconButton(Icons.Close, t("search_clear"), { c.setQuery(""); ui.focusSearch() })
    else KeyCap("${MainUi.modName} K", Modifier.padding(end = Sun.S4))
  }
}

@Composable
private fun ListHeader(results: ResultsUi, appsOnly: Boolean = false, appCount: Int = 0) {
  val tk = LocalSunlight.current
  Row(Modifier.fillMaxWidth().padding(start = Sun.S20, end = Sun.S20, top = Sun.S12, bottom = Sun.S4), verticalAlignment = Alignment.Bottom) {
    val title = when {
      appsOnly -> t("filter_apps")
      results.similar != null -> t("similar_chip", results.similar.name)
      results.browsing -> t("search_recent_title")
      else -> t("search_results_title")
    }
    Text(title, style = SunType.Heading, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).a11yHeading())
    val count = if (appsOnly || (results.rows.isEmpty() && appCount > 0)) {
      tn("quick_apps", appCount, appCount)
    } else {
      val n = results.rows.size + appCount
      tn("search_count", n, formatCount(n))
    }
    // A live region: a screen reader says the new count when the results change, without moving focus; the milliseconds are for the eyes only.
    Text(
      if (appsOnly || results.browsing) count else t("results_summary", count, Rtl.isolateLtr(t("search_took", results.tookMs))), style = SunType.Caption, color = tk.ink2,
      modifier = Modifier.semantics { contentDescription = "$title, $count"; liveRegion = LiveRegionMode.Polite },
    )
  }
}

/** The bottom line: what reading is doing, a slim bar while it works, Pause, and (on a wide window) the keys that matter. */
@Composable
private fun StatusBar(line: MeterLine, ix: IndexUi, results: ResultsUi, showKeys: Boolean, wide: Boolean, onPause: () -> Unit, onDetails: () -> Unit, cardShown: Boolean) {
  val tk = LocalSunlight.current
  val mod = MainUi.modName
  Column(Modifier.fillMaxWidth().background(tk.paper2)) {
    SunDivider()
    Row(
      Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = Sun.S20, vertical = Sun.S4),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S12),
    ) {
      // While the meter card is up it says what reading is doing (and has its own Details), so the bar does not say it a second time.
      val summary = StatusParts.summary(line, ix, cardShown)
      if (summary != null) {
        val upToDate = ix.phase == Phase.UP_TO_DATE && !line.namesOnly
        Icon(
          if (upToDate) Icons.Check else if (line.warning || ix.phase == Phase.PAUSED) Icons.Warning else Icons.Search,
          contentDescription = null, tint = if (line.error) tk.danger else tk.ink, modifier = Modifier.size(Sun.IconSmall),
        )
        Text(summary, style = SunType.Caption, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(3f, fill = false))
        if (line.showBar) SunProgress(line.fraction, Modifier.width(120.dp), thickness = 8.dp)
        line.kinds?.let { Text(it, style = SunType.Caption, color = tk.ink2, maxLines = 1) }
      }
      if (!cardShown) SunTextButton(onClick = onDetails) { Text(t("index_detail_open"), style = SunType.Label) }
      if (line.working) SunTextButton(onClick = onPause) { Text(t("action_pause"), style = SunType.Label) }
      // SEARCH PACKAGE (A): the search's own progress ("12 so far · meaning in a moment"), between the reading status and the key hints
      SearchStatusLine(results, Modifier.weight(2f, fill = false))
      Spacer(Modifier.weight(0.01f))
      if (showKeys) {
        KeyHint("Up Down", t("key_select"))
        KeyHint("Enter", t("key_open"))
        KeyHint("Space", t("key_preview"))
        KeyHint("$mod K", t("key_search"))
        KeyHint("$mod Enter", t("key_folder"))
        KeyHint("$mod C", t("key_copy"))
        if (wide) KeyHint("Shift Up Down", t("key_choose_more"))
      }
    }
  }
}

@Composable
private fun LargeFolderBanner(alert: LargeFolderAlert, onExclude: () -> Unit, onKeep: () -> Unit) {
  val tk = LocalSunlight.current
  Box(Modifier.fillMaxWidth().padding(horizontal = Sun.S20, vertical = Sun.S8)) {
    SunCard(color = tk.paper2) {
      Row(
        Modifier.fillMaxWidth().padding(horizontal = Sun.S16, vertical = Sun.S12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sun.S12),
      ) {
        Icon(Icons.Warning, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.IconSmall))
        Text(
          t("large_folder_banner", alert.name, formatCount(alert.fileCount), formatBytes(alert.totalBytes)),
          style = SunType.Body,
          color = tk.ink,
          modifier = Modifier.weight(1f),
        )
        SunOutlinedButton(onClick = onExclude) { Text(t("large_folder_exclude"), style = SunType.Label) }
        SunTextButton(onClick = onKeep) { Text(t("large_folder_keep"), style = SunType.Label) }
      }
    }
  }
}

@Composable
private fun KeyHint(cap: String, label: String) {
  val tk = LocalSunlight.current
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S4)) {
    KeyCap(cap)
    Text(label, style = SunType.Caption, color = tk.ink2, maxLines = 1)
  }
}
