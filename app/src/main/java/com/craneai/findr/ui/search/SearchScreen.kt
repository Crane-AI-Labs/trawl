package com.craneai.findr.ui.search

import com.craneai.findr.apps.AndroidAppCatalog
import com.craneai.findr.apps.AppSearchEntry
import com.craneai.findr.engine.Edition
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import com.craneai.findr.clean.SafeTrashHelper
import com.craneai.findr.ui.clean.CleanFilePreviewSheet
import com.craneai.findr.ui.common.SingleFileOps
import com.craneai.findr.ui.common.SingleMoveResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.State
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import com.craneai.findr.ui.common.rememberSharedIcons
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import com.craneai.findr.core.Locator
import com.craneai.findr.ui.common.GridFling
import com.craneai.findr.ui.common.LocalPreviewBlur
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AutoAwesomeMosaic
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.craneai.findr.ui.common.AppIcon
import com.craneai.findr.ui.theme.LocalSunlight
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.layout.heightIn
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.SortOrder
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import com.craneai.findr.ui.common.Wordmark
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunIconAction
import com.craneai.findr.ui.theme.SunType
import com.craneai.findr.ui.theme.sunBorder
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.craneai.findr.R
import com.craneai.findr.ui.theme.LocalSunlight
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.core.PauseReason
import com.craneai.findr.core.IndexStatus
import com.craneai.findr.core.IndexPhase
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.app.AccessState
import com.craneai.findr.ui.app.UiPrefs
import com.craneai.findr.ui.common.BrandMark
import com.craneai.findr.ui.common.ExternalFileActions
import com.craneai.findr.ui.common.FileActions
import com.craneai.findr.ui.common.OpenResult
import com.craneai.findr.ui.common.UiCounters
import com.craneai.findr.ui.index.IndexDetailSheet
import com.craneai.findr.ui.index.IndexMeterCard
import com.craneai.findr.ui.index.IndexViewModel
import com.craneai.findr.ui.index.MeterActions
import com.craneai.findr.ui.privacy.LocalPrivacy
import com.craneai.findr.ui.privacy.SensitiveChip
import com.craneai.findr.ui.privacy.SensitiveLeaveDialog
import com.craneai.findr.ui.theme.LocalReduceMotion
import com.craneai.findr.ui.theme.Motion
import com.craneai.findr.ui.theme.motionTween
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.craneai.findr.ui.theme.ContentWidth
import com.craneai.findr.ui.theme.sunContentWidth
import com.craneai.findr.ui.theme.sunSideInset

/** Opens the system's "free up space" page. */
private fun Context.openStorageSettings() {
  try {
    startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  } catch (_: ActivityNotFoundException) {
    // No storage page on this phone; the sheet already says what is wrong.
  }
}

/**
 * Home. Header on top, the live meter under it, results in the middle, and the search dock at the bottom. All
 * decisions (what to list, in what order, what is strong or weak) were made in the view models.
 */
@Composable
fun SearchScreen(
  searchViewModel: SearchViewModel,
  indexViewModel: IndexViewModel,
  deliveryViewModel: com.craneai.findr.ui.delivery.DeliveryViewModel,
  access: AccessState,
  onOpenSettings: () -> Unit,
  onAllowAccess: () -> Unit,
  onRequestNotifications: () -> Unit = {},
  onOpenTopics: (() -> Unit)? = null,
  onOpenOrganize: (() -> Unit)? = null,
  onOpenDataMap: (() -> Unit)? = null,
  handoff: com.craneai.findr.ui.QuickHandoff? = null,
  onConsumeHandoff: () -> Unit = {},
) {
  val state by searchViewModel.state.collectAsStateWithLifecycle()
  // The status is NOT collected here. It re-emits every couple of seconds while the worker runs, and a collector at this
  // level recomposes the whole screen (header, grid and every thumbnail cell) each time, mid-scroll. Only the meter, the
  // sheet and the empty state read it, each in its own small scope.
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val snackbar = remember { SnackbarHostState() }
  var showSheet by rememberSaveable { mutableStateOf(false) }
  val openSheet = remember { { showSheet = true } }
  val activity = LocalActivity.current
  // Onboarding v2: what setup no longer asks is asked here. The first search that finds something opens the notification
  // question; the first "Mark as sensitive" offers the app lock (once, and only on a phone that has a screen lock).
  val uiPrefs = remember { UiPrefs(context) }
  var firstSearchDone by remember { mutableStateOf(uiPrefs.firstSearchDone) }
  val foundSomething = state.query.isNotBlank() && state.resultsQuery == state.query && !state.searching && state.feed.isNotEmpty()
  LaunchedEffect(foundSomething) { if (foundSomething && !firstSearchDone) { uiPrefs.firstSearchDone = true; firstSearchDone = true } }
  val privacyForOffer = LocalPrivacy.current
  var offerLock by rememberSaveable { mutableStateOf(false) }
  LaunchedEffect(searchViewModel, privacyForOffer) {
    searchViewModel.markedSensitive.collect {
      val p = privacyForOffer ?: return@collect
      if (!uiPrefs.lockOffered && !p.prefs.lockEnabled.value && p.deviceLockAvailable()) { uiPrefs.lockOffered = true; offerLock = true }
    }
  }
  // J1: "fully drawn" is when the search box and the recent files are on screen, not when the process started.
  LaunchedEffect(state.loaded) {
    if (state.loaded) {
      withFrameNanos { }
      activity?.reportFullyDrawn()
      // First-run J2: the first typed question used to wait ~3 s for the model to load (cold). Home is drawn, so load it
      // now, while the person is still reaching for the search box. A no-op until a model and some meaning exist.
      if (access.allFiles) searchViewModel.prewarm()
    }
  }
  // J2: one frame after a new feed was composed, its pixels are out; the view model logs FindrPerf for it.
  LaunchedEffect(state.feed) { withFrameNanos { }; searchViewModel.feedDrawn() }
  val textState = rememberQueryState(state.query)
  BindQuery(textState, searchViewModel::setQuery)
  // Find similar leaves the box empty (the chip says what is searched); leaving Find similar restores any prior query into the box.
  LaunchedEffect(state.similar?.id) {
    if (state.similar != null) {
      if (textState.text.isNotEmpty()) textState.clearText()
    } else if (state.query.isNotEmpty() && textState.text.toString() != state.query) {
      textState.setTextAndPlaceCursorAtEnd(state.query)
    }
  }
  // Explicit handoff from Quick Search overlay ("Full app"): sets filter & query (including empty query to clear stale search).
  LaunchedEffect(handoff) {
    val h = handoff ?: return@LaunchedEffect
    searchViewModel.setFilter(h.filter)
    if (h.query.isNotEmpty()) {
      textState.setTextAndPlaceCursorAtEnd(h.query)
      searchViewModel.setQuery(h.query)
    } else {
      if (textState.text.isNotEmpty()) textState.clearText()
      searchViewModel.setQuery("")
    }
    onConsumeHandoff()
  }
  // Typing counts as interaction too: every keystroke starts a short window in which the worker waits between files.
  LaunchedEffect(textState) {
    snapshotFlow { textState.text.toString() }.drop(1).collect {
      searchViewModel.setInteracting(true)
      searchViewModel.setInteracting(false)
    }
  }

  val noApp = stringResource(R.string.snack_no_app)
  val noFolderApp = stringResource(R.string.snack_no_folder_app)
  val sample = stringResource(R.string.snack_sample)
  val copied = stringResource(R.string.snack_copied)
  val pathCopied = stringResource(R.string.snack_path_copied)
  fun showSnack(message: String) {
    scope.launch {
      snackbar.currentSnackbarData?.dismiss()
      snackbar.showSnackbar(message)
    }
  }
  fun report(result: OpenResult) {
    val message = when (result) {
      OpenResult.OPENED -> return
      // Android 13+ already shows its own "Copied" pill; a second one on top of it reads as a stutter (seen on the Infinix).
      OpenResult.COPIED -> if (android.os.Build.VERSION.SDK_INT >= 33) return else copied
      OpenResult.NO_APP -> noApp
      OpenResult.SAMPLE -> sample
    }
    showSnack(message)
  }
  // The video/audio file open in the in-app seekable player sheet (null = closed), and its target moment (ms).
  var playUri by rememberSaveable { mutableStateOf<String?>(null) }
  var playMs by rememberSaveable { mutableStateOf(0L) }
  // The photo / screenshot / PDF open in the in-app zoomable viewer sheet (null = closed).
  var mediaPreviewUri by rememberSaveable { mutableStateOf<String?>(null) }
  // The JSON / CSV / Excel / code / document file open in the in-app structured preview sheet (null = closed).
  var previewUri by rememberSaveable { mutableStateOf<String?>(null) }
  // The file whose locally recognized OCR / transcript text is being edited (null = closed).
  var editTextUri by rememberSaveable { mutableStateOf<String?>(null) }
  // The file pending Move-to-folder via OpenDocumentTree (null = idle).
  var moveTargetUri by rememberSaveable { mutableStateOf<String?>(null) }
  // The file pending Move-to-Trash confirmation dialog (null = closed).
  var trashConfirmUri by rememberSaveable { mutableStateOf<String?>(null) }
  // Active MediaStore trash plan waiting on Android's system Trash confirmation dialog.
  var pendingTrashFileId by rememberSaveable { mutableStateOf<Long?>(null) }
  // Remembered so the grid's cells see the same lambdas on every recomposition and can be skipped.
  val reportState = rememberUpdatedState(::report)
  val onOpen: (IndexedFile, Long?) -> Unit = remember(context) {
    { file, atMs ->
      when {
        file.uri.startsWith("fake://") -> reportState.value(OpenResult.SAMPLE)
        file.kind == FileKind.VIDEO || file.kind == FileKind.AUDIO -> {
          playUri = file.uri
          playMs = atMs ?: 0L
        }
        file.kind == FileKind.IMAGE || file.kind == FileKind.SCREENSHOT || file.kind == FileKind.PDF -> {
          mediaPreviewUri = file.uri
        }
        StructuredPreview.isDirectPreviewable(file.name) -> previewUri = file.uri
        else -> {
          val res = FileActions.open(context, file, atMs)
          if (res == OpenResult.NO_APP && StructuredPreview.kindOf(file.name) != null) previewUri = file.uri
          else reportState.value(res)
        }
      }
    }
  }
  // A tap on a matched timestamp chip or MomentStrip/MomentPeekSheet frame: opens the in-app seekable player at t - 1.5 s.
  val onOpenAt: (IndexedFile, Long) -> Unit = remember(context) {
    { f, ms ->
      if (f.uri.startsWith("fake://")) reportState.value(OpenResult.SAMPLE)
      else {
        playUri = f.uri
        playMs = ms
      }
    }
  }
  // The video whose "pictures around this moment" sheet is open (null = closed), by uri so it survives a rotation, and the moment (ms).
  var peekUri by rememberSaveable { mutableStateOf<String?>(null) }
  var peekMs by rememberSaveable { mutableStateOf(0L) }
  // A sensitive item leaves the phone (Share) or goes on the clipboard (Copy) only after a plain confirmation. The files to hand over are
  // held by their ids (so it survives a rotation); one file from a row or tile, or every ticked file from the selection bar.
  var leaveIds by rememberSaveable { mutableStateOf<List<Long>>(emptyList()) }
  var leaveIsCopy by rememberSaveable { mutableStateOf(false) }
  val shareLimit = stringResource(R.string.select_share_limit, MAX_SHARE)
  fun leave(files: List<IndexedFile>, copy: Boolean) {
    if (files.isEmpty()) return
    if (!copy && files.size > MAX_SHARE) {
      scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(shareLimit) }
      return
    }
    if (files.any { it.sensitive }) { leaveIsCopy = copy; leaveIds = files.map { it.id } }
    else if (copy) scope.launch { reportState.value(FileActions.copyAllAsync(context, files)) }
    else reportState.value(FileActions.shareAll(context, files))
  }
  val onShare: (IndexedFile) -> Unit = remember(context) { { f -> leave(listOf(f), copy = false) } }
  val onCopy: (IndexedFile) -> Unit = remember(context) { { f -> leave(listOf(f), copy = true) } }
  val showSnackState = rememberUpdatedState(::showSnack)
  val onShowFolder: (IndexedFile) -> Unit = remember(context) {
    { f ->
      when (ExternalFileActions.openContainingFolder(context, f)) {
        OpenResult.NO_APP -> showSnackState.value(noFolderApp)
        OpenResult.SAMPLE -> reportState.value(OpenResult.SAMPLE)
        else -> {}
      }
    }
  }
  val onCopyFilePath: (IndexedFile) -> Unit = remember(context) {
    { f ->
      when (ExternalFileActions.copyFilePath(context, f)) {
        OpenResult.COPIED -> showSnackState.value(pathCopied)
        OpenResult.SAMPLE -> reportState.value(OpenResult.SAMPLE)
        else -> reportState.value(OpenResult.NO_APP)
      }
    }
  }
  val onOpenWith: (IndexedFile) -> Unit = remember(context) {
    { f -> reportState.value(ExternalFileActions.openWith(context, f)) }
  }
  val textSavedMsg = stringResource(R.string.snack_text_saved)
  val fileMoveFailedMsg = stringResource(R.string.snack_file_move_failed)
  val fileTrashedMsg = stringResource(R.string.snack_file_trashed)
  val fileTrashFailedMsg = stringResource(R.string.snack_file_trash_failed)
  // The file whose single-file sheet is open (null = closed). Opened from "More" on the selection bar with one file ticked.
  // Held by uri so it survives a rotation.
  var actionUri by rememberSaveable { mutableStateOf<String?>(null) }
  fun fileByUri(uri: String?): IndexedFile? = uri?.let { u -> state.feed.shownFiles().firstOrNull { it.uri == u } }
  val moveFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
    val targetFile = fileByUri(moveTargetUri)
    moveTargetUri = null
    if (treeUri == null || targetFile == null) return@rememberLauncherForActivityResult
    scope.launch {
      val result = withContext(Dispatchers.IO) {
        SingleFileOps.moveFileToTree(context, targetFile, treeUri)
      }
      when (result) {
        is SingleMoveResult.Moved -> {
          searchViewModel.onFileMoved(targetFile.id, result.newRelativePath, result.newUri, result.newName)
          showSnackState.value(context.getString(R.string.snack_file_moved, result.newRelativePath))
        }
        is SingleMoveResult.Failed -> {
          showSnackState.value(fileMoveFailedMsg)
        }
      }
    }
  }
  val trashIntentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
    val trashedId = pendingTrashFileId
    pendingTrashFileId = null
    if (res.resultCode == Activity.RESULT_OK && trashedId != null) {
      scope.launch {
        searchViewModel.onFileDeleted(trashedId)
        showSnackState.value(fileTrashedMsg)
      }
    }
  }
  val onStartMove: (IndexedFile) -> Unit = { f ->
    if (f.uri.startsWith("fake://")) {
      reportState.value(OpenResult.SAMPLE)
    } else {
      moveTargetUri = f.uri
      moveFolderPicker.launch(null)
    }
  }
  val onStartTrash: (IndexedFile) -> Unit = { f ->
    if (f.uri.startsWith("fake://")) {
      reportState.value(OpenResult.SAMPLE)
    } else {
      trashConfirmUri = f.uri
    }
  }
  val onStartEditText: (IndexedFile) -> Unit = { f ->
    if (f.uri.startsWith("fake://")) {
      reportState.value(OpenResult.SAMPLE)
    } else {
      editTextUri = f.uri
    }
  }
  val actionFile = fileByUri(actionUri)
  val selecting = state.selected.isNotEmpty()
  val leaveFiles = remember(leaveIds, state.feed) {
    if (leaveIds.isEmpty()) emptyList() else state.feed.shownFiles().filter { it.id in leaveIds }
  }
  val focus = LocalFocusManager.current
  var pickingDates by rememberSaveable { mutableStateOf(false) }

  // While sensitive items are on screen the window is FLAG_SECURE (no screenshots, blank card in recents).
  val privacy = LocalPrivacy.current
  // Told as this composition is applied, before its frame is drawn, so the window is secure for the first frame that shows one (UI audit P10).
  val showsSensitive = state.showsSensitive
  SideEffect { privacy?.setSensitiveOnScreen("main", showsSensitive) }
  DisposableEffect(privacy) { onDispose { privacy?.setSensitiveOnScreen("main", false) } }
  val markedMsg = stringResource(R.string.snack_marked_sensitive)
  val unmarkedMsg = stringResource(R.string.snack_unmarked_sensitive)
  val markedManyMsg = stringResource(R.string.snack_marked_sensitive_many)
  val unmarkedManyMsg = stringResource(R.string.snack_unmarked_sensitive_many)
  // Whether the search box has focus. Held here, read only inside Results, so a focus change recomposes the list and not the screen.
  val fieldFocused = remember { mutableStateOf(false) }
  // Leaving with the keyboard put away: let go of focus, and keep the box from being handed focus again while the window comes back.
  val focusHold = ReleaseFocusWhenLeaving(fieldFocused)

  // Hoisted so Find similar can snapshot the exact visible scroll position and restore it on Back / chip cross.
  val gridState = rememberLazyGridState()
  // Concept 2B: Rising 2x3 Bento filter sheet & scroll-driven Bottom Morphing Lens Pill.
  var bentoOpen by rememberSaveable { mutableStateOf(false) }
  val searchFocusRequester = remember { FocusRequester() }
  val morphChrome = rememberMorphChromeState(
    gridState = gridState,
    allowCollapse = !selecting && !bentoOpen && !fieldFocused.value && state.feed.isNotEmpty() && !state.nothingFound,
    resetKey = listOf(state.mode, state.filter, state.resultsQuery, state.similar?.id, state.viewMode),
    autoCollapseOnReset = shouldAutoCollapseOnKindPick(state.filter, state.query),
  )
  val shownCount = remember(state.feed, state.mode, state.query, state.similar, state.nothingFound) {
    if ((state.query.isBlank() && state.similar == null) || state.nothingFound) null
    else {
      var listed = 0
      var folded = 0
      for (item in state.feed) {
        when (item) {
          is FeedItem.Cell, is FeedItem.Row, is FeedItem.AppRow -> listed++
          is FeedItem.WeakToggle -> if (!item.expanded && folded == 0) folded = item.count
          else -> {}
        }
      }
      listed + folded
    }
  }
  val currentDockStatus = dockStatus(state)
  // A short window (a phone or tablet on its side): the header, cards, meter and chips are the first thing in the list, not fixed
  // above it, so they scroll away and the results get the screen (ShortWindow).
  val short = rememberShortWindow()
  val widthDp = LocalConfiguration.current.screenWidthDp
  val searchingNow = state.query.isNotBlank()
  val searchingResults = state.mode == SearchMode.RESULTS && (state.resultsQuery.isNotBlank() || state.similar != null)
  val homeCompact = rememberHomeCompact()
  val homeCards: @Composable () -> Unit = {
    HomeCardSlot(
      deliveryViewModel = deliveryViewModel,
      indexViewModel = indexViewModel,
      access = access,
      fieldFocused = fieldFocused,
      searching = searchingNow,
      firstSearchDone = firstSearchDone,
      onRequestNotifications = onRequestNotifications,
      onAllowAccess = onAllowAccess,
      compact = homeCompact,
      modifier = Modifier.sunContentWidth(),
    )
  }
  val meter: @Composable (Modifier) -> Unit = { m ->
    if (access.allFiles) {
      MeterUnlessTyping(
        fieldFocused = fieldFocused,
        indexViewModel = indexViewModel,
        compact = searchingNow || homeCompact,
        onClick = openSheet,
        modifier = m,
        searching = searchingNow,
      )
    }
  }
  val sensitiveChip: @Composable () -> Unit = {
    SensitiveChip(state.hiddenCount, state.revealedForNow && state.showsSensitive, Modifier.sunContentWidth().padding(horizontal = Sun.Gutter, vertical = Sun.S4))
  }
  val meterPadding = Modifier.sunContentWidth().padding(horizontal = Sun.Gutter, vertical = Sun.S4)
  val shortTop: (@Composable () -> Unit)? = if (!short) null else {
    {
      Column(Modifier.sunContentWidth()) {
        if (!selecting) {
          ShortHeader(
            onOpenSettings = onOpenSettings,
            onOpenClean = onOpenOrganize,
            onOpenTopics = onOpenTopics,
            meter = if (ShortWindow.mergedHeader(widthDp) && access.allFiles) meter else null,
          )
        }
        homeCards()
        if (selecting || !ShortWindow.mergedHeader(widthDp)) meter(meterPadding)
        sensitiveChip()
      }
    }
  }

  // Non-short windows keep ActiveContextChipsRow ("Similar to ..."), homeCards, and meter INSIDE the LazyVerticalGrid
  // as top full-span header items so they scroll smoothly 1:1 with the user's finger instead of unmounting above the grid
  // and resizing the viewport (which caused scroll-clamp oscillation and jolting on "Find similar" / "Weaker matches").
  val feedTopChrome: (@Composable () -> Unit)? = if (short) null else {
    {
      Column(Modifier.fillMaxWidth()) {
        ActiveContextChipsRow(
          similar = state.similar?.name,
          onClearSimilar = searchViewModel::clearSimilar,
          date = state.date,
          onDatePreset = searchViewModel::setDatePreset,
          onPickDates = { pickingDates = true },
          onClearDate = searchViewModel::clearDate,
          filter = state.filter,
          subType = state.subType,
          onSubType = searchViewModel::setSubType,
        )
        homeCards()
        meter(meterPadding)
        sensitiveChip()
      }
    }
  }

  Box(
    Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background),
  ) {
    val topBarOverlayHeight = if (!selecting && !short) 58.dp else 0.dp
    Column(
      Modifier
        .fillMaxSize()
        .then(if (!selecting) Modifier.statusBarsPadding() else Modifier)
        .imePadding(),
    ) {
      if (selecting) {
        val shown = state.feed.shownFiles()
        SelectionTopBar(
          modifier = Modifier.sunContentWidth(),
          count = state.selected.size,
          allSelected = shown.isNotEmpty() && state.selected.size >= shown.size,
          onSelectAll = searchViewModel::selectAll,
          onExit = searchViewModel::clearSelection,
        )
      }

      Box(Modifier.weight(1f).fillMaxWidth().testTag("results-viewport")) {
        CompositionLocalProvider(LocalClockSkewMs provides state.clockSkewMs) {   // ages count from the proven "now" when the clock is behind its files
          Results(
            state, indexViewModel, onOpen, onShare, onCopy, searchViewModel::toggleSelected, searchViewModel::toggleWeak, searchViewModel::setInteracting,
            listCovered = showSheet, onListVisible = searchViewModel::setListVisible,
            fieldFocused = fieldFocused,
            shortTop = shortTop,
            feedTopChrome = feedTopChrome,
            topOverlayPadding = topBarOverlayHeight,
            onOpenAt = onOpenAt, onPeek = { f, ms -> peekUri = f.uri; peekMs = ms },
            onOpenApp = { app ->
              if (!AndroidAppCatalog.launch(context, app)) {
                val msg = context.getString(R.string.app_open_failed, app.name)
                scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(msg) }
              }
            },
            gridState = gridState, onConsumeScrollRestore = searchViewModel::consumeScrollRestore,
            // Constant generous bottom clearance (never toggling 76 <-> 88 dp on collapse) so "Weaker matches" and
            // the last result always scroll cleanly above the floating dock with zero viewport resize jolt.
            bottomDockPadding = if (selecting) 92.dp else 104.dp,
            onMoreOptions = { f -> actionUri = f.uri },
            onOpenIndexSheet = openSheet,
          )
        }
        // Overlaid top strip: collapsing/expanding fades & slides over the fixed viewport without ever resizing
        // LazyVerticalGrid or shifting a single list item underneath the user's thumb.
        if (!selecting && !short) {
          SlimTopStrip(
            visible = !morphChrome.collapsed || bentoOpen,
            statusText = currentDockStatus?.text,
            totalFiles = state.kindCounts[KindFilter.ALL] ?: 0,
            onOpenSettings = onOpenSettings,
            onOpenClean = onOpenOrganize,
            onOpenTopics = onOpenTopics,
            onOpenDataMap = onOpenDataMap,
            modifier = Modifier
              .align(Alignment.TopCenter)
              .background(MaterialTheme.colorScheme.background),
          )
        }
      }
    }

    // Concept 2B lightweight full-screen scrim behind the Rising 2x3 Bento Filter Sheet.
    if (!selecting) {
      BentoScrim(
        visible = bentoOpen,
        onDismiss = { bentoOpen = false },
      )
    }

    // Floating bottom chrome:
    // - When selecting: Snackbar + SelectionActionBar (unchanged insets).
    // - Otherwise: Snackbar + RisingBentoFilterSheetCard stacked cleanly above BottomMorphDock
    //   inside one inset-aware Column (zero hardcoded bottom clearance, zero 200% fontScale overlap).
    Column(
      Modifier
        .align(Alignment.BottomCenter)
        .fillMaxWidth()
        .then(if (!selecting) Modifier.statusBarsPadding().navigationBarsPadding().imePadding() else Modifier),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      SnackbarHost(snackbar)
      if (selecting) {
        val picked = searchViewModel.selectedFiles()
        SelectionActionBar(
          modifier = Modifier.sunContentWidth(),
          onShare = { leave(picked, copy = false) },
          onCopy = { leave(picked, copy = true) },
          onMark = if (picked.any { !it.sensitive }) ({
            searchViewModel.markSensitive(picked, true)
            scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(markedManyMsg) }
          }) else null,
          onUnmark = if (picked.any { it.markedSensitive }) ({
            searchViewModel.markSensitive(picked, false)
            scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(unmarkedManyMsg) }
          }) else null,
          onMore = if (picked.size == 1) ({ actionUri = picked.single().uri }) else null,
        )
      } else {
        RisingBentoFilterSheetCard(
          visible = bentoOpen,
          filter = state.filter,
          kindCounts = state.kindCounts,
          sort = state.sort,
          searching = searchingResults,
          viewMode = state.viewMode,
          date = state.date,
          subType = state.subType,
          onFilter = searchViewModel::setFilter,
          onSort = searchViewModel::setSort,
          onViewMode = searchViewModel::setViewMode,
          onDatePreset = searchViewModel::setDatePreset,
          onPickDates = { bentoOpen = false; pickingDates = true },
          onClearDate = searchViewModel::clearDate,
          onSubType = searchViewModel::setSubType,
          onDismiss = { bentoOpen = false },
          onOpenTopics = onOpenTopics,
          onOpenOrganize = onOpenOrganize,
          modifier = Modifier.weight(1f, fill = false),
        )
        BottomMorphDock(
          textState = textState,
          collapsed = morphChrome.collapsed,
          bentoOpen = bentoOpen,
          filter = state.filter,
          shownCount = shownCount,
          onToggleBento = {
            focus.clearFocus()
            val next = !bentoOpen
            bentoOpen = next
            if (next) morphChrome.expand()
          },
          onExpandFromPill = { focusSearch ->
            morphChrome.expand()
            if (focusSearch) searchFocusRequester.requestFocus()
          },
          onFocused = {
            bentoOpen = false
            morphChrome.expand()
            fieldFocused.value = true
            searchViewModel.prewarm()
            searchViewModel.setSearchFocus(true)
          },
          onFocusLost = { fieldFocused.value = false; searchViewModel.setSearchFocus(false) },
          fieldFocused = fieldFocused,
          focusHold = focusHold,
          focusRequester = searchFocusRequester,
          applyInsets = false,
          learningHairline = { m -> LiveLearningHairline(indexViewModel, m) },
        )
      }
    }
  }

  // Rising Bento sheet: Back dismisses the filter sheet before leaving Find similar or the app.
  BackHandler(enabled = bentoOpen) { bentoOpen = false }
  // "Find similar": Back leaves it and restores the prior search (or home) instead of closing the app.
  BackHandler(enabled = state.similar != null && !selecting && !bentoOpen) { searchViewModel.clearSimilar() }
  // Choosing files: Back leaves selection first. Choosing starts with the keyboard put away and the search box not in use.
  BackHandler(enabled = selecting) { searchViewModel.clearSelection() }
  LaunchedEffect(selecting) {
    if (selecting) { bentoOpen = false; focus.clearFocus(); fieldFocused.value = false; searchViewModel.setSearchFocus(false) }
  }
  if (pickingDates) DateRangeDialog(
    onApply = { from, to -> pickingDates = false; searchViewModel.setDateRange(from, to) },
    onDismiss = { pickingDates = false },
  )

  actionFile?.let { file ->
    FileActionSheet(
      file = file,
      onShare = { actionUri = null; searchViewModel.clearSelection(); onShare(file) },
      onCopy = { actionUri = null; searchViewModel.clearSelection(); onCopy(file) },
      onOpen = { actionUri = null; reportState.value(FileActions.open(context, file, null)) },
      onShowFolder = { actionUri = null; onShowFolder(file) },
      onOpenWith = { actionUri = null; onOpenWith(file) },
      onCopyFilePath = { actionUri = null; onCopyFilePath(file) },
      onFindSimilar = if (Edition.FIND_SIMILAR) ({
        actionUri = null
        searchViewModel.findSimilar(file, gridState.firstVisibleItemIndex, gridState.firstVisibleItemScrollOffset)
      }) else null,
      onPreview = if (StructuredPreview.kindOf(file.name) != null && !file.uri.startsWith("fake://")) ({
        actionUri = null
        previewUri = file.uri
      }) else null,
      onEditText = if (!file.uri.startsWith("fake://")) ({
        actionUri = null
        onStartEditText(file)
      }) else null,
      onMove = if (!file.uri.startsWith("fake://")) ({
        actionUri = null
        onStartMove(file)
      }) else null,
      onTrash = if (!file.uri.startsWith("fake://")) ({
        actionUri = null
        onStartTrash(file)
      }) else null,
      onMarkSensitive = { on ->
        actionUri = null
        searchViewModel.markSensitive(file, on)
        scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(if (on) markedMsg else unmarkedMsg) }
      },
      onDismiss = { actionUri = null },
    )
  }

  fileByUri(peekUri)?.let { file ->
    val peekBlur = LocalPreviewBlur.current
    MomentPeekSheet(
      file = file,
      momentMs = peekMs,
      hidden = peekBlur.hides(file),
      onOpenAt = { ms -> peekUri = null; onOpenAt(file, ms) },
      onReveal = { peekBlur.reveal(file) },
      onDismiss = { peekUri = null },
    )
  }

  fileByUri(playUri)?.let { file ->
    val playBlur = LocalPreviewBlur.current
    MomentPlayerSheet(
      file = file,
      momentMs = playMs,
      hidden = playBlur.hides(file),
      onOpenExternal = { posMs -> playUri = null; reportState.value(FileActions.open(context, file, posMs)) },
      onShare = { playUri = null; onShare(file) },
      onCopy = { playUri = null; onCopy(file) },
      onEditText = { playUri = null; onStartEditText(file) },
      onMove = { playUri = null; onStartMove(file) },
      onTrash = { playUri = null; onStartTrash(file) },
      onOpenWith = { playUri = null; onOpenWith(file) },
      onReveal = { playBlur.reveal(file) },
      onDismiss = { playUri = null },
    )
  }

  fileByUri(mediaPreviewUri)?.let { file ->
    CleanFilePreviewSheet(
      file = file,
      onOpenExternal = { f -> mediaPreviewUri = null; reportState.value(FileActions.open(context, f, null)) },
      onShare = { f -> mediaPreviewUri = null; onShare(f) },
      onCopy = { f -> mediaPreviewUri = null; onCopy(f) },
      onEditText = { f -> mediaPreviewUri = null; onStartEditText(f) },
      onMove = { f -> mediaPreviewUri = null; onStartMove(f) },
      onTrash = { f -> mediaPreviewUri = null; onStartTrash(f) },
      onDismiss = { mediaPreviewUri = null },
    )
  }

  fileByUri(previewUri)?.let { file ->
    val prevBlur = LocalPreviewBlur.current
    StructuredPreviewSheet(
      file = file,
      hidden = prevBlur.hides(file),
      query = state.resultsQuery.ifBlank { state.query },
      onOpenExternal = { previewUri = null; reportState.value(FileActions.open(context, file, null)) },
      onShare = { previewUri = null; onShare(file) },
      onCopy = { previewUri = null; onCopy(file) },
      onReveal = { prevBlur.reveal(file) },
      onDismiss = { previewUri = null },
      onOpenContainingFolder = { previewUri = null; onShowFolder(file) },
      onCopyFilePath = { onCopyFilePath(file) },
      onOpenWith = { previewUri = null; onOpenWith(file) },
      onEditText = { previewUri = null; onStartEditText(file) },
      onMove = { previewUri = null; onStartMove(file) },
      onTrash = { previewUri = null; onStartTrash(file) },
    )
  }

  fileByUri(editTextUri)?.let { file ->
    EditRecognizedTextDialog(
      file = file,
      loadText = { searchViewModel.readRecognizedText(file) },
      onSave = { updated ->
        editTextUri = null
        scope.launch {
          val ok = searchViewModel.saveRecognizedText(file, updated)
          if (ok) showSnackState.value(textSavedMsg)
        }
      },
      onDismiss = { editTextUri = null },
    )
  }

  fileByUri(trashConfirmUri)?.let { file ->
    val t = LocalSunlight.current
    AlertDialog(
      onDismissRequest = { trashConfirmUri = null },
      containerColor = t.paper,
      title = { Text(stringResource(R.string.confirm_trash_title), style = SunType.BodyLarge, color = t.ink) },
      text = { Text(stringResource(R.string.confirm_trash_body, file.name), style = SunType.Body, color = t.ink2) },
      dismissButton = {
        TextButton(onClick = { trashConfirmUri = null }) {
          Text(stringResource(R.string.settings_cancel), style = SunType.Label, color = t.ink2)
        }
      },
      confirmButton = {
        TextButton(
          onClick = {
            trashConfirmUri = null
            val plan = SafeTrashHelper.buildTrashPlan(context, listOf(file))
            if (plan.mediaStorePendingIntent != null) {
              pendingTrashFileId = file.id
              runCatching {
                trashIntentLauncher.launch(IntentSenderRequest.Builder(plan.mediaStorePendingIntent.intentSender).build())
              }.onFailure {
                pendingTrashFileId = null
                showSnackState.value(fileTrashFailedMsg)
              }
            } else {
              scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                  SafeTrashHelper.deleteDirectFiles(plan.directFiles, context = context)
                }
                if (outcome.trashedIds.isNotEmpty()) {
                  searchViewModel.onFileDeleted(file.id)
                  showSnackState.value(fileTrashedMsg)
                } else {
                  showSnackState.value(fileTrashFailedMsg)
                }
              }
            }
          },
        ) {
          Text(stringResource(R.string.action_delete_trash), style = SunType.Label, color = t.ink)
        }
      },
    )
  }

  if (offerLock) com.craneai.findr.ui.privacy.LockOfferDialog(onDone = { offerLock = false })

  if (leaveFiles.isNotEmpty()) {
    SensitiveLeaveDialog(
      copy = leaveIsCopy,
      many = leaveFiles.size > 1,
      onConfirm = {
        val chosen = leaveFiles
        val isCopy = leaveIsCopy
        leaveIds = emptyList()
        if (isCopy) scope.launch { reportState.value(FileActions.copyAllAsync(context, chosen)) }
        else reportState.value(FileActions.shareAll(context, chosen))
      },
      onDismiss = { leaveIds = emptyList() },
    )
  }

  if (showSheet) {
    val status by indexViewModel.status.collectAsStateWithLifecycle()
    val settings by indexViewModel.settings.collectAsStateWithLifecycle()
    IndexDetailSheet(
      status = status,
      settings = settings,
      actions = MeterActions(
        onPause = indexViewModel::pause,
        onResume = indexViewModel::resume,
        onReadOnBattery = indexViewModel::allowOnBattery,
        onAllowAccess = onAllowAccess,
        onFreeSpace = { context.openStorageSettings() },
        onRetry = indexViewModel::retry,
      ),
      onDismiss = { showSheet = false },
    )
  }
}

/** Filters whose lists are all thumbnails: no long rows to cap, so a wide window gives them more columns instead (ContentWidth). */
private val MEDIA_ONLY_FILTERS = setOf(KindFilter.PHOTOS, KindFilter.SCREENSHOTS, KindFilter.VIDEOS)

/** The only place (besides the sheet) that follows the live status, so its updates redraw the meter and nothing else. */
@Composable
private fun LiveMeter(indexViewModel: IndexViewModel, compact: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, searching: Boolean = false) {
  val status by indexViewModel.status.collectAsStateWithLifecycle()
  if (com.craneai.findr.diag.StartupFrames.on) SideEffect { com.craneai.findr.diag.StartupFrames.note("meter", status.phase.name) }
  IndexMeterCard(status = status, compact = compact, onClick = onClick, modifier = modifier, searching = searching)
}

/**
 * The meter, except while typing (box focused, keyboard up): then it folds into the line under the results (LiveLearningLine),
 * so the results get its room. It comes back as it was when the keyboard hides. Reads the keyboard here, not above.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MeterUnlessTyping(
  fieldFocused: State<Boolean>,
  indexViewModel: IndexViewModel,
  compact: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  searching: Boolean = false,
) {
  if (fieldFocused.value && WindowInsets.isImeVisible) return
  LiveMeter(indexViewModel = indexViewModel, compact = compact, onClick = onClick, modifier = modifier, searching = searching)
}

/** How far learning has got, for the line under the results while typing. Equal values do not redraw. */
internal data class Learning(val understood: Int, val known: Int, val charger: Boolean, val paused: Boolean)

internal fun IndexStatus.learning(): Learning? {
  if (phase == IndexPhase.UP_TO_DATE || phase == IndexPhase.NOT_STARTED || filesKnown == 0 || filesUnderstood >= filesReadable) return null
  val charger = (needsCharger && !lightOnBattery) || pauseReason == PauseReason.NOT_CHARGING
  return Learning(filesUnderstood, filesReadable, charger, paused = phase == IndexPhase.PAUSED || phase == IndexPhase.ERROR)
}

/** Pure ambient progress fraction for the 2 dp Sun-Gold hairline inside the search bar top edge (null when idle/done). */
internal fun IndexStatus.learningProgress(): Float? {
  if (!modelReady) return null
  val l = learning() ?: return null
  if (l.paused) return null
  return (l.understood.toFloat() / l.known.coerceAtLeast(1)).coerceIn(0.06f, 0.99f)
}

/**
 * 2 dp Sun-Gold ambient progress hairline tucked along the inner top edge of the 56 dp search bar.
 * Follows live status in its own tiny scope: 0 dp added height, 0 words cluttering typing, 0 ms IME-dismiss linger.
 */
@Composable
private fun LiveLearningHairline(indexViewModel: IndexViewModel, modifier: Modifier = Modifier) {
  val progress by remember(indexViewModel) {
    indexViewModel.status.map { it.learningProgress() }.distinctUntilChanged()
  }.collectAsStateWithLifecycle(initialValue = null)
  val target = progress ?: return
  val reduce = LocalReduceMotion.current
  val animated by animateFloatAsState(
    targetValue = target,
    animationSpec = motionTween(reduce, Motion.Standard),
    label = "dockLearningHairline",
  )
  val t = LocalSunlight.current
  Box(
    modifier
      .height(2.5.dp)
      .testTag("dock-learning-hairline"),
  ) {
    Box(
      Modifier
        .fillMaxWidth(animated)
        .height(2.5.dp)
        .background(t.marker),
    )
  }
}

/**
 * Quiet bottom-of-list footer while the index is still learning: "Still learning: 1,240 of 3,000 · more results may appear".
 * Tucked at the end of the results list instead of above the search bar so typing stays crisp and uncluttered; on thin results
 * (1-2 matches) it sits gently right below them and taps open the full index detail sheet.
 */
@Composable
private fun LiveLearningFooter(
  indexViewModel: IndexViewModel,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val learning by remember(indexViewModel) {
    indexViewModel.status.map { if (it.modelReady) it.learning() else null }.distinctUntilChanged()
  }.collectAsStateWithLifecycle(initialValue = null)
  val l = learning ?: return
  val t = LocalSunlight.current
  val text = stringResource(
    when {
      l.charger -> R.string.typing_learning_charger
      l.paused -> R.string.typing_learning_paused
      else -> R.string.typing_learning
    },
    formatCount(l.understood), formatCount(l.known),
  )
  Row(
    modifier
      .fillMaxWidth()
      .clip(MaterialTheme.shapes.small)
      .clickable(role = Role.Button, onClick = onClick)
      .padding(horizontal = Sun.S4, vertical = Sun.S12),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(
      if (l.charger) Icons.Outlined.BatteryChargingFull else Icons.Outlined.Schedule,
      contentDescription = null,
      tint = t.ink2,
      modifier = Modifier.size(16.dp),
    )
    Spacer(Modifier.width(Sun.S8))
    Text(text, style = SunType.Caption, color = t.ink2)
  }
}

/** Whether the quiet bottom-of-list learning footer should be attached to the results grid. */
internal fun showLearningFooter(mode: SearchMode, indexIncomplete: Boolean, nothingFound: Boolean, hasItems: Boolean): Boolean =
  mode == SearchMode.RESULTS && indexIncomplete && !nothingFound && hasItems

internal enum class IncompleteNoteKind { NONE, CHARGER, MEANING }

/**
 * Which note goes above answers while the index is still filling in. None while the search model is not on the phone: the meter right
 * above says "Waiting for the search models" and the models strip offers them, so a third sentence saying the same pushed every answer
 * below the fold at large text (UI audit P3, D16).
 */
internal fun incompleteNote(s: IndexStatus): IncompleteNoteKind = when {
  !s.modelReady -> IncompleteNoteKind.NONE
  s.needsCharger && !s.lightOnBattery -> IncompleteNoteKind.CHARGER
  else -> IncompleteNoteKind.MEANING
}

/** Empty home: a fresh phone (nothing known yet) or a chip with nothing in it. Reads the file count here, not above. */
@Composable
private fun EmptyHome(indexViewModel: IndexViewModel, scrolls: Boolean = true) {
  val filesKnown by remember(indexViewModel) { indexViewModel.status.map { it.filesKnown }.distinctUntilChanged() }
    .collectAsStateWithLifecycle(initialValue = 0)
  if (com.craneai.findr.diag.StartupFrames.on) SideEffect { com.craneai.findr.diag.StartupFrames.note("empty", if (filesKnown == 0) "fresh" else "filter") }
  if (filesKnown == 0) FreshPhone(scrolls = scrolls) else EmptyFilter()
}

/**
 * The header of a short window: the wordmark, the live meter in the space between, and Settings, on one line (it is the first thing
 * in the list, so it scrolls away). Without a [meter] (narrow window, no access) the space between is empty.
 */
@Composable
private fun ShortHeader(
  onOpenSettings: () -> Unit,
  onOpenClean: (() -> Unit)? = null,
  onOpenTopics: (() -> Unit)? = null,
  meter: (@Composable (Modifier) -> Unit)? = null,
) {
  val settings = stringResource(R.string.search_settings)
  val clean = stringResource(R.string.top_clean_action)
  val topics = stringResource(R.string.topics_title)
  Row(
    Modifier.fillMaxWidth().padding(start = Sun.Gutter, end = Sun.S8, top = Sun.S4),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Wordmark()
    if (meter != null) meter(Modifier.weight(1f).padding(horizontal = Sun.S16)) else Spacer(Modifier.weight(1f))
    if (onOpenClean != null) SunIconAction(Icons.Outlined.CleaningServices, clean, clean, onOpenClean)
    if (onOpenTopics != null) SunIconAction(Icons.Outlined.AutoAwesomeMosaic, topics, topics, onOpenTopics)
    SunIconAction(Icons.Outlined.Settings, settings, settings, onOpenSettings)
  }
}

/** The line above the search box: how many so far while meaning is still coming, then how many were found. */
@Composable
private fun dockStatus(state: SearchUiState): DockStatus? {
  if ((state.query.isBlank() && state.similar == null) || state.nothingFound) return null
  // Every file the answer holds: those listed, plus the weaker ones still folded away.
  // (A date typed alone, "last week", lists that week's files without a search: the same count.)
  val shown = remember(state.feed) {
    var listed = 0
    var folded = 0
    for (item in state.feed) {
      when (item) {
        is FeedItem.Cell, is FeedItem.Row -> listed++
        is FeedItem.WeakToggle -> if (!item.expanded && folded == 0) folded = item.count
        else -> {}
      }
    }
    listed + folded
  }
  return when {
    state.searching && shown == 0 -> DockStatus(Icons.Outlined.Schedule, stringResource(R.string.search_status_words))
    state.searching -> DockStatus(Icons.Outlined.Schedule, pluralStringResource(R.plurals.search_status_so_far, shown, shown))
    else -> DockStatus(Icons.Outlined.Search, pluralStringResource(R.plurals.search_status_found, shown, shown))
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Results(
  state: SearchUiState,
  indexViewModel: IndexViewModel,
  onOpen: (IndexedFile, Long?) -> Unit,
  onShare: (IndexedFile) -> Unit,
  onCopy: (IndexedFile) -> Unit,
  onToggle: (IndexedFile) -> Unit,
  onToggleWeak: () -> Unit,
  onInteracting: (Boolean) -> Unit,
  listCovered: Boolean = false,
  onListVisible: (Boolean) -> Unit = {},
  fieldFocused: State<Boolean> = mutableStateOf(false),
  /** A short window (ShortWindow): the header, cards and meter drawn as the first thing in the list so they scroll away with it. */
  shortTop: (@Composable () -> Unit)? = null,
  /** Non-short top feed header (active context chips, home cards, meter, sensitive chip) that scrolls 1:1 inside the grid. */
  feedTopChrome: (@Composable () -> Unit)? = null,
  /** Fixed top clearance for the overlaid SlimTopStrip so the grid viewport never resizes on collapse/expand. */
  topOverlayPadding: androidx.compose.ui.unit.Dp = 0.dp,
  /** Opens a video at a time: the pictures of a video row's strip (MomentStrip). */
  onOpenAt: ((IndexedFile, Long) -> Unit)? = null,
  /** Opens the sheet with the pictures around a video tile's matched moment. */
  onPeek: ((IndexedFile, Long) -> Unit)? = null,
  /** Launches a matched installed Android app. */
  onOpenApp: (AppSearchEntry) -> Unit = {},
  /** Shared grid scroll state (hoisted so Find similar snapshots & restores exact scroll offset). */
  gridState: LazyGridState = rememberLazyGridState(),
  onConsumeScrollRestore: (Int) -> Unit = {},
  /** Bottom inset padding so the last feed item scrolls cleanly above the floating BottomMorphDock / DynamicLensPill. */
  bottomDockPadding: androidx.compose.ui.unit.Dp = 88.dp,
  onMoreOptions: ((IndexedFile) -> Unit)? = null,
  onOpenIndexSheet: () -> Unit = {},
) {
  val reduce = LocalReduceMotion.current
  val short = shortTop != null
  // Typing: the box has focus and the keyboard is up, so only a little of the list shows above the keyboard. Rows go compact
  // (one line each for name, what and where, matched words) and come back in full when the keyboard hides. Layout only.
  val compactRows = fieldFocused.value && WindowInsets.isImeVisible
  val selecting = state.selected.isNotEmpty()
  val shownFeed = remember(state.feed, compactRows) { if (compactRows) state.feed.filter { it !is FeedItem.Header && it !is FeedItem.PhotosPeek } else state.feed }
  val scope = rememberCoroutineScope()
  // While the list moves (finger down or gliding) the index worker yields between files; it resumes ~1.5 s after.
  LaunchedEffect(gridState) {
    try {
      snapshotFlow { gridState.isScrollInProgress }.collect { onInteracting(it); if (!it) UiCounters.log("scroll-stopped") }
    } finally {
      onInteracting(false)
    }
  }
  // A new question or a different chip starts at the top, where the best match is.
  val userScrolled = remember { mutableStateOf(false) }
  // Going between the answers and the home list (the X in the box, or the first letter typed) is a new list too, not an edit of the old one.
  // Turning the phone or switching dark mode builds this screen again with the same list: that is not a new question, and the place the
  // person had scrolled to (kept by the grid state) stays. Only a list that differs from the one last shown goes back to the top.
  val shownList = rememberSaveable { mutableStateOf<String?>(null) }
  // True when this screen was built again over a list that was already showing: the two "back to the top" effects below skip their first run.
  val rebuilt = remember { mutableStateOf(shownList.value != null) }
  LaunchedEffect(state.resultsQuery, state.filter, state.subType, state.similar?.id, state.mode, state.viewMode, state.sort) {
    val now = "${state.resultsQuery}|${state.filter}|${state.subType}|${state.similar?.id}|${state.mode}|${state.viewMode}|${state.sort}"
    if (shownList.value == now) return@LaunchedEffect
    shownList.value = now
    if (state.pendingScrollRestore == null) {
      userScrolled.value = false
      gridState.scrollToItem(0)
    } else {
      // Returning from "Find similar": hold off resetting to top so the restore effect jumps straight to the saved item/offset.
      userScrolled.value = true
    }
  }
  val scrollRestore = state.pendingScrollRestore
  LaunchedEffect(scrollRestore?.token, state.searching, state.feed, state.mode) {
    if (scrollRestore == null || state.similar != null || state.searching) return@LaunchedEffect
    if (state.query.isNotBlank() && state.mode != SearchMode.RESULTS) return@LaunchedEffect
    if (state.feed.isEmpty()) {
      onConsumeScrollRestore(scrollRestore.token)
      return@LaunchedEffect
    }
    userScrolled.value = true
    gridState.scrollToItem(scrollRestore.firstVisibleItemIndex, scrollRestore.firstVisibleItemScrollOffset)
    onConsumeScrollRestore(scrollRestore.token)
  }
  LaunchedEffect(gridState) {
    gridState.interactionSource.interactions.collect { if (it is DragInteraction.Start) userScrolled.value = true }
  }
  // Search answers in steps (words first, then meaning). When the meaning step puts new best matches above what was
  // first, the grid keeps its anchor on the old first item and the best match ends up above the screen (seen on the
  // A06: "motorcycle taxi" opened on the documents, the boda photo hidden above). requestScrollToItem is applied in
  // the next layout pass and overrides that anchoring. Not if the user has dragged the list themselves.
  val leadKey = state.feed.firstOrNull { it !is FeedItem.Header }?.key
  // Never while a finger is on the list or it is still gliding (the suspected cause of a reported "freezing at the top"): only a list
  // the user has not touched since the last question or chip is moved back to the top.
  // A refresh (app back in front, files arriving) asks the same question again: it never moves the list the person is looking at.
  LaunchedEffect(leadKey) {
    if (rebuilt.value) return@LaunchedEffect
    if (!state.quietRefresh && !userScrolled.value && !gridState.isScrollInProgress && gridState.firstVisibleItemIndex > 0) gridState.requestScrollToItem(0)
  }
  // The keyboard going down puts the filters row (sort, date, kind) back above the first file. The grid keeps its anchor on
  // that file, so the row would sit above the screen where nobody finds it: bring the top back when the list was not scrolled.
  LaunchedEffect(compactRows) {
    if (rebuilt.value) { rebuilt.value = false; return@LaunchedEffect }
    if (!compactRows && !userScrolled.value && !gridState.isScrollInProgress && gridState.firstVisibleItemIndex > 0) gridState.requestScrollToItem(0)
  }

  val notes: @Composable () -> Unit = {
    if (state.mode == SearchMode.RESULTS && state.repairing) RepairingNote()
  }
  // A short window keeps the top of the screen in the list: not while typing (the keyboard has taken the room; the meter and the
  // note fold into the line under the results then), and the notes ride with it.
  val showTop = short && !compactRows
  val showNotes = short && (state.mode == SearchMode.RESULTS && state.repairing || showTop)
  val shortLead: @Composable () -> Unit = { if (showTop) shortTop(); if (showNotes) notes() }
  Column(Modifier.fillMaxSize()) {
    if (!short) notes()
    when {
      state.mode == SearchMode.RESULTS && state.nothingFound -> {
        if (short) LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = bottomDockPadding)) {
          item { shortLead() }
          item {
            Box(Modifier.fillMaxWidth().heightIn(min = SHORT_EMPTY_BODY).testTag("empty-body"), contentAlignment = Alignment.Center) {
              NothingFound(query = state.resultsQuery, indexIncomplete = state.indexIncomplete, date = state.date?.filter?.label, similarTo = state.similar?.name, scrolls = false)
            }
          }
        } else {
          Column(Modifier.weight(1f).fillMaxWidth().padding(top = topOverlayPadding, bottom = bottomDockPadding)) {
            feedTopChrome?.invoke()
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
              NothingFound(query = state.resultsQuery, indexIncomplete = state.indexIncomplete, date = state.date?.filter?.label, similarTo = state.similar?.name)
            }
          }
        }
      }
      state.feed.isEmpty() && state.mode == SearchMode.RECENT && !state.searching -> {
        if (short) LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = bottomDockPadding)) {
          item { shortLead() }
          item {
            Box(Modifier.fillMaxWidth().heightIn(min = SHORT_EMPTY_BODY).testTag("empty-body"), contentAlignment = Alignment.Center) {
              EmptyHome(indexViewModel, scrolls = false)
            }
          }
        } else {
          Column(Modifier.weight(1f).fillMaxWidth().padding(top = topOverlayPadding, bottom = bottomDockPadding)) {
            feedTopChrome?.invoke()
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
              EmptyHome(indexViewModel)
            }
          }
        }
      }
      else -> {
        val gridIcons = rememberSharedIcons()
        // The grid is on screen unless the meter's sheet covers it: GPU encodes hold back meanwhile (FindrEngine.gpuShouldWait).
        DisposableEffect(listCovered) {
          if (!listCovered) onListVisible(true)
          onDispose { if (!listCovered) onListVisible(false) }
        }
        // How fast the grid moves, for GridFling: sampled every 100 ms while it scrolls, reset when it stops.
        LaunchedEffect(gridState) {
          snapshotFlow { gridState.isScrollInProgress }.collectLatest { scrolling ->
            if (!scrolling) { GridFling.fast = false; return@collectLatest }
            var lastIndex = gridState.firstVisibleItemIndex
            var lastNs = System.nanoTime()
            try {
              while (true) {
                delay(100)
                val index = gridState.firstVisibleItemIndex
                val now = System.nanoTime()
                GridFling.fast = abs(index - lastIndex) * 1e9 / (now - lastNs) > GridFling.FAST_CELLS_PER_S
                lastIndex = index; lastNs = now
              }
            } finally { GridFling.fast = false }
          }
        }
        // A wide window caps the lists at a reading width and centres them (ContentWidth). A grid of photos, screenshots or videos has
        // no long rows to stretch, so it keeps the whole width and the Adaptive columns simply add more of themselves.
        val listInset = if (state.filter in MEDIA_ONLY_FILTERS && state.viewMode == ResultViewMode.GRID) 12.dp else sunSideInset(12.dp)
        val baseFeedModifier = remember { Modifier.testTag("feed-item") }
        val isListMode = state.viewMode == ResultViewMode.LIST
        val compactItem = compactRows || short
        // B1: answers, home list, and Grid/List view modes have different item spans/keys, so each gets a clean grid
        // instead of flying tiles across columns or inheriting mismatched scroll indices when switching looks.
        key(state.mode, state.viewMode) {
        LazyVerticalGrid(
          columns = GridCells.Adaptive(104.dp),
          state = gridState,
          modifier = Modifier.weight(1f).fillMaxWidth().fadeAtBottom(gridState, MaterialTheme.colorScheme.background),
          contentPadding = PaddingValues(
            start = listInset,
            end = listInset,
            top = topOverlayPadding + if (compactRows) 2.dp else 4.dp,
            bottom = bottomDockPadding,
          ),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          // A short window: the top of the screen is the first thing in the list (full width, so it scrolls away with it).
          if (showTop || showNotes) {
            item(key = "short-top", span = { GridItemSpan(maxLineSpan) }, contentType = "short-top") { Column { shortLead() } }
          } else if (feedTopChrome != null) {
            item(key = "feed-top-chrome", span = { GridItemSpan(maxLineSpan) }, contentType = "feed-top-chrome") { feedTopChrome() }
          }
          items(
            items = shownFeed,
            key = { it.key },
            span = { item -> if (item is FeedItem.Cell) GridItemSpan(1) else GridItemSpan(maxLineSpan) },
            contentType = { it::class },
          ) { item ->
            // Placement animation is strictly for active progressive search re-ranking (words -> meaning); once results
            // have settled, or in Find similar / Weaker matches expansion / Recent browse, skip animateItem() so items
            // never jolt or fly across the screen when scrolling or tapping "Weaker matches".
            val animatePlacement = !reduce && state.mode == SearchMode.RESULTS && state.similar == null && state.searching
            val motion = if (!animatePlacement) baseFeedModifier else Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null).testTag("feed-item")
            when (item) {
              is FeedItem.Header -> SectionHeader(stringResource(item.title), motion)
              is FeedItem.PhotosPeek -> PhotosPeekHeader(item, onOpen = {
                val target = shownFeed.indexOfFirst { it.key == "header-${R.string.section_photos_videos}" }
                val lead = if (showTop || showNotes || feedTopChrome != null) 1 else 0
                if (target >= 0) scope.launch { gridState.animateScrollToItem(target + lead) }
              }, motion)
              is FeedItem.Cell -> {
                val file = item.hit.file
                val momentMs = (item.hit.locator as? Locator.Time)?.startMs
                val cellOpen = remember(file, momentMs, onOpen) { { onOpen(file, momentMs) } }
                val cellShare = remember(file, onShare) { { onShare(file) } }
                val cellToggle = remember(file, onToggle) { { onToggle(file) } }
                val cellPeek = remember(file, momentMs, onPeek) {
                  if (momentMs != null && onPeek != null) ({ onPeek(file, momentMs) }) else null
                }
                val cellMore = remember(file, onMoreOptions) { onMoreOptions?.let { cb -> { cb(file) } } }
                MediaCell(
                  item.hit,
                  onOpen = cellOpen,
                  onShare = cellShare,
                  onToggle = cellToggle,
                  modifier = motion,
                  icons = gridIcons,
                  selecting = selecting,
                  selected = file.id in state.selected,
                  onPeek = cellPeek,
                  onMoreOptions = cellMore,
                )
              }
              is FeedItem.Row -> {
                val file = item.hit.file
                val momentMs = (item.hit.locator as? Locator.Time)?.startMs
                val rowOpen = remember(file, momentMs, onOpen) { { onOpen(file, momentMs) } }
                val rowShare = remember(file, onShare) { { onShare(file) } }
                val rowCopy = remember(file, onCopy) { { onCopy(file) } }
                val rowToggle = remember(file, onToggle) { { onToggle(file) } }
                val rowOpenAt = remember(file, onOpenAt) {
                  onOpenAt?.let { open -> { ms: Long -> open(file, ms) } }
                }
                val rowMore = remember(file, onMoreOptions) { onMoreOptions?.let { cb -> { cb(file) } } }
                FileRow(
                  item.hit,
                  onOpen = rowOpen,
                  onShare = rowShare,
                  onCopy = rowCopy,
                  onToggle = rowToggle,
                  modifier = motion,
                  compact = compactItem,
                  selecting = selecting,
                  selected = file.id in state.selected,
                  onOpenAt = rowOpenAt,
                  sort = state.sort,
                  listMode = isListMode,
                  onMoreOptions = rowMore,
                )
              }
              is FeedItem.AppRow -> {
                val app = item.app
                val openApp = remember(app, onOpenApp) { { onOpenApp(app) } }
                MainAppRow(app = app, onOpen = openApp, compact = compactItem, modifier = motion)
              }
              is FeedItem.WeakToggle -> WeakToggle(item, onToggleWeak, Modifier.testTag("weak-toggle"))
            }
          }
          if (showLearningFooter(state.mode, state.indexIncomplete, state.nothingFound, shownFeed.isNotEmpty())) {
            item(key = "learning-footer", span = { GridItemSpan(maxLineSpan) }, contentType = "learning-footer") {
              LiveLearningFooter(indexViewModel, onClick = onOpenIndexSheet, modifier = Modifier.testTag("learning-footer"))
            }
          }
        }
        }
      }
    }
  }
}

/**
 * A 24 dp fade into the page at the list's bottom edge while more lies below: a row cut by the search box then reads as "more below",
 * not as a sliced row (UI audit P4, D12). Drawing only: nothing moves, and at the end of the list there is no fade.
 */
private fun Modifier.fadeAtBottom(state: LazyGridState, page: Color): Modifier = drawWithCache {
  val h = BOTTOM_FADE.toPx().coerceAtMost(size.height)
  val top = size.height - h
  val brush = Brush.verticalGradient(listOf(page.copy(alpha = 0f), page), startY = top, endY = size.height)
  val topLeft = Offset(0f, top)
  val rectSize = Size(size.width, h)
  onDrawWithContent {
    drawContent()
    if (state.canScrollForward) {
      drawRect(brush, topLeft = topLeft, size = rectSize)
    }
  }
}

private val BOTTOM_FADE = 24.dp

@Composable
private fun SectionHeader(text: String, modifier: Modifier = Modifier) {
  Text(
    text,
    style = SunType.Label,
    color = MaterialTheme.colorScheme.onBackground,
    modifier = modifier.fillMaxWidth().padding(start = Sun.S4, top = Sun.S16, bottom = Sun.S4).semantics { heading() },
  )
}

/** "Photos and videos (12)" over the peeked cells. With more photos below it is a button that jumps to them. */
@Composable
private fun PhotosPeekHeader(item: FeedItem.PhotosPeek, onOpen: () -> Unit, modifier: Modifier = Modifier) {
  val title = stringResource(R.string.section_photos_videos_count, item.count)
  Row(
    modifier
      .fillMaxWidth()
      .padding(top = Sun.S16)
      .then(if (item.more) Modifier.clip(MaterialTheme.shapes.small).clickable(onClickLabel = stringResource(R.string.section_photos_videos), role = Role.Button, onClick = onOpen) else Modifier)
      .defaultMinSize(minHeight = if (item.more) Sun.Target else 0.dp)
      .padding(start = Sun.S4, bottom = Sun.S4),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(title, style = SunType.Label, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f).semantics { heading() })
    if (item.more) Icon(Icons.Rounded.ExpandMore, contentDescription = null, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(Sun.Icon))
  }
}

@Composable
private fun MainAppRow(
  app: AppSearchEntry,
  onOpen: () -> Unit,
  compact: Boolean,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val openLabel = stringResource(R.string.action_open)
  val appBadge = stringResource(R.string.app_badge_label)
  val subtitle = app.categoryLabel.ifBlank { appBadge }
  val shape = MaterialTheme.shapes.small
  Row(
    modifier
      .fillMaxWidth()
      .defaultMinSize(minHeight = if (compact) 52.dp else 60.dp)
      .clip(shape)
      .background(t.paper2)
      .sunBorder(shape)
      .clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpen)
      .padding(horizontal = Sun.S12, vertical = if (compact) Sun.S8 else Sun.S12)
      .testTag("main-app-${app.packageName}"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(Sun.S12),
  ) {
    AppIcon(
      packageName = app.packageName,
      size = if (compact) 36.dp else 42.dp,
      modifier = Modifier.clearAndSetSemantics { },
    )
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        text = app.name,
        style = SunType.BodyLarge,
        color = t.ink,
        maxLines = if (compact) 1 else 2,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
      )
      Text(
        text = subtitle,
        style = SunType.Caption,
        color = t.ink2,
        maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
      )
    }
    Icon(
      imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
      contentDescription = null,
      tint = t.ink2,
      modifier = Modifier.size(Sun.Icon),
    )
  }
}

@Composable
private fun WeakToggle(item: FeedItem.WeakToggle, onToggle: () -> Unit, modifier: Modifier = Modifier) {
  val reduce = LocalReduceMotion.current
  val rotation by animateFloatAsState(if (item.expanded) 180f else 0f, motionTween(reduce, Motion.Quick), label = "weakChevron")
  val label = stringResource(if (item.expanded) R.string.search_weak_collapse else R.string.search_weak_expand)
  Column(modifier.fillMaxWidth()) {
    if (item.noStrongMatches) {
      Text(
        stringResource(R.string.search_weak_only),
        style = SunType.Body,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = Sun.S4, top = Sun.S12, end = Sun.S4, bottom = Sun.S4),
      )
    }
    // An outlined row that opens and closes the fold: a button, so it has an edge.
    Row(
      Modifier
        .padding(top = Sun.S8)
        .fillMaxWidth()
        .defaultMinSize(minHeight = Sun.Target)
        .clip(MaterialTheme.shapes.small)
        .clickable(onClickLabel = label, role = Role.Button, onClick = onToggle)
        .sunBorder(MaterialTheme.shapes.small)
        .padding(horizontal = Sun.S16),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        stringResource(R.string.search_weak_toggle, item.count),
        style = SunType.Label,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.weight(1f),
      )
      Icon(
        Icons.Rounded.ExpandMore,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.size(Sun.Icon).graphicsLayer { rotationZ = rotation },
      )
    }
    Spacer(Modifier.height(Sun.S8))
  }
}
