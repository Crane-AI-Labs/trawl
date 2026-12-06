package trawl.desktop.ui.clean

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.IndexStore
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import trawl.desktop.AppController
import trawl.desktop.PdfThumbs
import trawl.desktop.ResultRow
import trawl.desktop.clean.CleanBucket
import trawl.desktop.clean.CleanGroupItem
import trawl.desktop.clean.CleanSnapshot
import trawl.desktop.clean.CleanTab
import trawl.desktop.clean.DuplicateGroup
import trawl.desktop.clean.KeepReason
import trawl.desktop.clean.OrganizationPlan
import trawl.desktop.clean.OrganizeStrategy
import trawl.desktop.clean.ProposedFolder
import trawl.desktop.clean.SimilarPhotoScanner
import trawl.desktop.clean.SmartKeepRanker
import trawl.desktop.clean.TopicsSnapshot
import trawl.desktop.clean.VirtualTopic
import trawl.desktop.privacy.LocalPreviewBlur
import trawl.desktop.t
import trawl.desktop.tn
import trawl.desktop.ui.Badge
import trawl.desktop.ui.FilterChip
import trawl.desktop.ui.Icons
import trawl.desktop.ui.PathText
import trawl.desktop.ui.PreviewFacts
import trawl.desktop.ui.QuickLook
import trawl.desktop.ui.ResultViewMode
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunCard
import trawl.desktop.ui.SunDivider
import trawl.desktop.ui.SunIconButton
import trawl.desktop.ui.SunOutlinedButton
import trawl.desktop.ui.SunProgress
import trawl.desktop.ui.SunTextButton
import trawl.desktop.ui.SunType
import trawl.desktop.ui.ThumbPlaceholder
import trawl.desktop.ui.a11yHeading
import trawl.desktop.ui.kindIcon
import trawl.desktop.ui.privacy.PrivateImage
import trawl.desktop.ui.rememberThumb
import trawl.desktop.ui.search.PickMark
import trawl.desktop.ui.search.ViewModeToggle
import trawl.desktop.ui.sunBorder
import trawl.desktop.ui.sunFocus
import trawl.desktop.ui.sunHover

/** Age filter options for the Old Screenshots bucket. */
enum class ScreenshotAgeFilter(val days: Int?) {
  DAYS_30(30),
  DAYS_90(90),
  ALL(null),
}

/** Size threshold options for the Large Files bucket. */
enum class LargeFileThreshold(val minBytes: Long, val labelKey: String) {
  MB_50(50L * 1024L * 1024L, "clean_large_50mb"),
  MB_100(100L * 1024L * 1024L, "clean_large_100mb"),
  MB_500(500L * 1024L * 1024L, "clean_large_500mb"),
}

/**
 * Pure selection reducer for Exact Duplicates:
 * - [swapKeeper] makes [targetId] the single kept copy in [group] and marks the remaining copies for Trash.
 * - [toggleItem] toggles Trash on/off for a single item in [group] while guarding against accidentally trashing every copy.
 */
internal object CleanSelection {
  private fun CleanGroupItem.isLockedProjectAsset(): Boolean = keepReason == KeepReason.PROJECT_ASSET

  fun defaultExactTrashIds(groups: List<DuplicateGroup>, keepPrefs: Set<Long> = emptySet()): Set<Long> =
    groups.flatMap { g ->
      g.items
        .filterNot { it.keepRecommended || it.isLockedProjectAsset() || it.file.id in keepPrefs }
        .map { it.file.id }
    }.toCollection(LinkedHashSet())

  fun swapKeeper(currentTrash: Set<Long>, group: DuplicateGroup, targetId: Long): Set<Long> {
    val next = LinkedHashSet(currentTrash)
    for (item in group.items) {
      if (item.file.id == targetId || item.isLockedProjectAsset()) {
        next.remove(item.file.id)
      } else {
        next.add(item.file.id)
      }
    }
    return next
  }

  fun toggleItem(currentTrash: Set<Long>, group: DuplicateGroup, targetId: Long, allowTrashAll: Boolean = false): Set<Long> {
    val target = group.items.firstOrNull { it.file.id == targetId }
    if (target?.isLockedProjectAsset() == true) {
      return currentTrash - targetId
    }
    val next = LinkedHashSet(currentTrash)
    if (targetId in next) {
      next.remove(targetId)
      return next
    }
    val remainingKept = group.items.count { it.file.id != targetId && it.file.id !in next }
    if (!allowTrashAll && remainingKept == 0) {
      return currentTrash
    }
    next.add(targetId)
    return next
  }

  /**
   * Group-level tri-state checkbox action:
   * - If ANY item in [group] is currently selected for Trash -> deselect the entire group (keep every copy).
   * - If NO item in [group] is selected -> select only the group's non-keeper, non-project extras (keeping recommended originals & project assets safe).
   */
  fun toggleGroup(currentTrash: Set<Long>, group: DuplicateGroup): Set<Long> {
    val groupIds = group.items.map { it.file.id }
    if (groupIds.isEmpty()) return currentTrash
    val next = LinkedHashSet(currentTrash)
    if (groupIds.any { it in next }) {
      next.removeAll(groupIds.toSet())
    } else {
      val extras = group.items
        .filterNot { it.keepRecommended || it.isLockedProjectAsset() }
        .map { it.file.id }
        .ifEmpty { group.items.filterNot { it.isLockedProjectAsset() }.drop(1).map { it.file.id } }
      next.addAll(extras)
    }
    return next
  }
}

internal enum class GroupCheckState { UNCHECKED, INDETERMINATE, CHECKED }

internal fun keepReasonLabel(reason: KeepReason?): String = when (reason) {
  KeepReason.PROTECTED_FOLDER -> t("clean_reason_protected_folder")
  KeepReason.PROJECT_ASSET -> t("clean_reason_project_asset")
  KeepReason.HIGHEST_RES -> t("clean_reason_highest_res")
  KeepReason.ORIGINAL_DATE -> t("clean_reason_original_date")
  KeepReason.ORGANIZED_FOLDER -> t("clean_reason_organized_folder")
  KeepReason.CLEANER_NAME -> t("clean_reason_cleaner_name")
  KeepReason.LARGER_FILE -> t("clean_reason_larger_file")
  null -> t("clean_keep")
}

private fun CleanBucket.toCleanTab(): CleanTab = when (this) {
  CleanBucket.EXACT_DUPLICATES -> CleanTab.EXACT_DUPLICATES
  CleanBucket.SIMILAR_PHOTOS -> CleanTab.SIMILAR_PHOTOS
  CleanBucket.OLD_SCREENSHOTS -> CleanTab.OLD_SCREENSHOTS
  CleanBucket.LARGE_FILES -> CleanTab.LARGE_FILES
}

/** Desktop Clean & Organize screen (unified 2-section sidebar: Free Up Space + Organize & Sort). */
@Composable
fun CleanScreen(c: AppController) {
  val snapshot by c.cleanSnapshot.collectAsState()
  val scanning by c.cleanScanning.collectAsState()
  val error by c.cleanError.collectAsState()
  val allScreenshots by c.allScreenshots.collectAsState()
  val cleanKeepPrefs by c.cleanKeepPrefs.collectAsState()
  val settings by c.settings.collectAsState()
  val similarThreshold by c.similarPhotoThreshold.collectAsState()
  val similarRescanning by c.similarRescanning.collectAsState()
  val cleanTab by c.cleanTab.collectAsState()
  val organizePlan by c.organizePlan.collectAsState()
  val organizeLoading by c.organizeLoading.collectAsState()
  val organizeError by c.organizeError.collectAsState()
  val organizationBatches by c.organizationBatches.collectAsState()
  val lastOrgBatchId by c.lastOrgBatchId.collectAsState()
  val lastOrgSummary by c.lastOrgSummary.collectAsState()
  val organizeSelectedFiles by c.organizeSelectedFiles.collectAsState()
  val organizeSourceFolder by c.organizeSourceFolder.collectAsState()
  val organizeDestRoot by c.organizeDestRoot.collectAsState()
  val organizeStrategy by c.organizeStrategy.collectAsState()
  val topicsSnapshot by c.topicsSnapshot.collectAsState()
  val topicsLoading by c.topicsLoading.collectAsState()
  val topicsError by c.topicsError.collectAsState()
  val selectedTopicId by c.selectedTopicId.collectAsState()
  val privacyUi = trawl.desktop.ui.privacy.LocalPrivacyUi.current
  fun leaveAll(ids: Collection<Long>, action: () -> Unit) {
    if (privacyUi == null) action() else privacyUi.leave(ids, action)
  }
  DisposableEffect(c) {
    onDispose {
      c.previewPlayer.stop()
      c.dismissCleanOverlay = null
    }
  }
  val quickFolders = remember(settings.folders) {
    val home = System.getProperty("user.home")?.let(::File)
    val defaults = listOfNotNull(
      home?.let { File(it, "Downloads") }?.takeIf { it.isDirectory }?.absolutePath,
      home?.let { File(it, "Desktop") }?.takeIf { it.isDirectory }?.absolutePath,
      home?.let { File(it, "Documents") }?.takeIf { it.isDirectory }?.absolutePath,
      home?.let { File(it, "Pictures") }?.takeIf { it.isDirectory }?.absolutePath,
    )
    (settings.folders.filter { File(it).isDirectory } + defaults).distinct()
  }

  CleanScreenContent(
    snapshot = snapshot,
    allScreenshots = allScreenshots,
    scanning = scanning,
    error = error,
    cleanKeepPrefs = cleanKeepPrefs,
    onAutoSaveKeepPrefs = { keepIds, unprotectIds ->
      c.saveCleanKeepPreferences(keepIds, unprotectIds, silent = true)
    },
    onResetKeepPrefs = c::resetCleanKeepPreferences,
    protectedFolders = settings.cleanExcludedFolders,
    onProtectFolder = c::protectCleanFolder,
    onUnprotectFolder = c::unprotectCleanFolder,
    onPickProtectFolder = { trawl.desktop.ui.Pickers.folder(title = t("clean_protected_add"))?.toPath() },
    similarThreshold = similarThreshold,
    similarRescanning = similarRescanning,
    onSimilarThresholdChange = c::setSimilarPhotoThreshold,
    selectedTab = cleanTab,
    onSelectTab = c::selectCleanTab,
    organizePlan = organizePlan,
    organizeLoading = organizeLoading,
    organizeError = organizeError,
    organizationBatches = organizationBatches,
    lastOrgBatchId = lastOrgBatchId,
    lastOrgSummary = lastOrgSummary,
    organizeQuickFolders = quickFolders,
    organizeSelectedFiles = organizeSelectedFiles,
    organizeSourceFolder = organizeSourceFolder,
    organizeDestRoot = organizeDestRoot,
    organizeStrategy = organizeStrategy,
    onSelectOrganizeSourceFolder = { folder ->
      val curDest = organizeDestRoot?.let(::File)?.toPath() ?: folder
      val nextDest = if (organizeSourceFolder != null && organizeDestRoot == organizeSourceFolder) folder else curDest
      c.planOrganizeFolder(folder, nextDest, organizeStrategy)
    },
    onPickOrganizeSourceFolder = { trawl.desktop.ui.Pickers.folder(title = t("organize_choose_folder"))?.toPath() },
    onSwitchOrganizeToFolderMode = c::switchOrganizeToFolderMode,
    onSelectOrganizeDestInsideSource = {
      val src = organizeSourceFolder?.let(::File)?.toPath() ?: return@CleanScreenContent
      c.planOrganizeFolder(src, src, organizeStrategy)
    },
    onPickOrganizeDestRoot = {
      val picked = trawl.desktop.ui.Pickers.folder(title = t("organize_dest_choose"))?.toPath() ?: return@CleanScreenContent null
      val sel = organizeSelectedFiles
      if (!sel.isNullOrEmpty()) {
        c.planOrganizeFiles(sel, picked, organizeStrategy)
      } else {
        val src = organizeSourceFolder?.let(::File)?.toPath()
        if (src != null) c.planOrganizeFolder(src, picked, organizeStrategy)
      }
      picked
    },
    onSelectOrganizeStrategy = { strat ->
      val sel = organizeSelectedFiles
      if (!sel.isNullOrEmpty()) {
        val dest = organizeDestRoot?.let(::File)?.toPath() ?: File(System.getProperty("user.home").orEmpty()).toPath()
        c.planOrganizeFiles(sel, dest, strat)
      } else {
        val src = organizeSourceFolder?.let(::File)?.toPath()
        if (src != null) {
          val dest = organizeDestRoot?.let(::File)?.toPath() ?: src
          c.planOrganizeFolder(src, dest, strat)
        }
      }
    },
    onApplyOrganize = { plan, excludedIds, renames ->
      val activeIds = plan.folders.flatMap { f -> f.moves.filter { it.file.id !in excludedIds }.map { it.file.id } }
      leaveAll(activeIds) {
        c.applyOrganizationPlan(plan, excludedIds, renames)
      }
    },
    onUndoBatch = c::undoOrganizationBatch,
    topicsSnapshot = topicsSnapshot,
    topicsLoading = topicsLoading,
    topicsError = topicsError,
    selectedTopicId = selectedTopicId,
    onSelectTopic = c::selectTopic,
    onRefreshTopics = c::refreshTopics,
    onGatherTopic = { topic -> leaveAll(topic.files.map { it.id }) { c.openOrganizeForFiles(topic.files) } },
    fileOf = c::fileOf,
    onBack = {
      c.previewPlayer.stop()
      c.closeClean()
    },
    onRescan = c::scanClean,
    onLoadAllScreenshots = c::loadAllScreenshots,
    onShowInFolder = { file -> leaveAll(listOf(file.id)) { c.showInFolder(file) } },
    onTrashFiles = { files, permanent ->
      c.previewPlayer.stop()
      val ids = files.map { it.id }
      leaveAll(ids) { c.trashFiles(files, permanent = permanent) }
    },
    onStopMedia = { c.previewPlayer.stop() },
    registerEscHandler = { handler -> c.dismissCleanOverlay = handler },
    quickLookOverlay = { file, pos, total, onClose ->
      QuickLook(
        row = ResultRow(file = file, snippet = null, reason = null, page = null, strong = true),
        position = pos,
        total = total,
        c = c,
        onClose = {
          c.previewPlayer.stop()
          onClose()
        },
      )
    },
  )
}

@Composable
internal fun CleanScreenContent(
  snapshot: CleanSnapshot?,
  allScreenshots: List<IndexedFile>? = null,
  scanning: Boolean = false,
  error: String? = null,
  cleanKeepPrefs: Set<Long> = emptySet(),
  onAutoSaveKeepPrefs: (keepIds: Set<Long>, unprotectIds: Set<Long>) -> Unit = { _, _ -> },
  onResetKeepPrefs: () -> Unit = {},
  protectedFolders: List<String> = emptyList(),
  onProtectFolder: (java.nio.file.Path) -> Unit = {},
  onUnprotectFolder: (java.nio.file.Path) -> Unit = {},
  onPickProtectFolder: () -> java.nio.file.Path? = { null },
  similarThreshold: Float = SimilarPhotoScanner.DEFAULT_THRESHOLD,
  similarRescanning: Boolean = false,
  onSimilarThresholdChange: (Float) -> Unit = {},
  initialBucket: CleanBucket = CleanBucket.EXACT_DUPLICATES,
  selectedTab: CleanTab? = null,
  onSelectTab: ((CleanTab) -> Unit)? = null,
  organizePlan: OrganizationPlan? = null,
  organizeLoading: Boolean = false,
  organizeError: String? = null,
  organizationBatches: List<IndexStore.StoredOrgBatch> = emptyList(),
  lastOrgBatchId: String? = null,
  lastOrgSummary: Pair<Int, Int>? = null,
  organizeQuickFolders: List<String> = emptyList(),
  organizeSelectedFiles: List<IndexedFile>? = null,
  organizeSourceFolder: String? = null,
  organizeDestRoot: String? = null,
  organizeStrategy: OrganizeStrategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
  onSelectOrganizeSourceFolder: (java.nio.file.Path) -> Unit = {},
  onPickOrganizeSourceFolder: () -> java.nio.file.Path? = { null },
  onSwitchOrganizeToFolderMode: () -> Unit = {},
  onSelectOrganizeDestInsideSource: () -> Unit = {},
  onPickOrganizeDestRoot: () -> java.nio.file.Path? = { null },
  onSelectOrganizeStrategy: (OrganizeStrategy) -> Unit = {},
  onApplyOrganize: (OrganizationPlan, Set<Long>, Map<String, String>) -> Unit = { _, _, _ -> },
  onUndoBatch: (String) -> Unit = {},
  topicsSnapshot: TopicsSnapshot? = null,
  topicsLoading: Boolean = false,
  topicsError: String? = null,
  selectedTopicId: String? = null,
  onSelectTopic: (String) -> Unit = {},
  onRefreshTopics: () -> Unit = {},
  onGatherTopic: (VirtualTopic) -> Unit = {},
  fileOf: (IndexedFile) -> File = { File(SmartKeepRanker.pathOf(it)) },
  onBack: () -> Unit = {},
  onRescan: () -> Unit = {},
  onLoadAllScreenshots: () -> Unit = {},
  onShowInFolder: (IndexedFile) -> Unit = {},
  onTrashFiles: (List<IndexedFile>, Boolean) -> Unit = { _, _ -> },
  onStopMedia: () -> Unit = {},
  registerEscHandler: ((() -> Boolean)?) -> Unit = {},
  quickLookOverlay: (@Composable (file: IndexedFile, position: Int, total: Int, onClose: () -> Unit) -> Unit)? = null,
) {
  val tk = LocalSunlight.current
  var localTab by remember(initialBucket) { mutableStateOf(initialBucket.toCleanTab()) }
  val activeTab = selectedTab ?: localTab
  fun switchTab(tab: CleanTab) {
    localTab = tab
    onSelectTab?.invoke(tab)
  }
  var ageFilter by remember { mutableStateOf(ScreenshotAgeFilter.DAYS_30) }
  var largeThreshold by remember { mutableStateOf(LargeFileThreshold.MB_50) }

  // Per-bucket Trash selections:
  // - Exact Duplicates & Similar Photos: pre-select safe non-keeper extras (excluding keepers, PROJECT_ASSET, and saved keep prefs).
  // - Old Screenshots & Large Files: NEVER auto-selected; strictly explicit user selection.
  var exactTrashIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
  var similarTrashIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
  var screenshotTrashIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
  var largeTrashIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
  var excludedOrganizeIds by remember(organizePlan) { mutableStateOf<Set<Long>>(emptySet()) }
  var organizeFolderRenames by remember(organizePlan) { mutableStateOf<Map<String, String>>(emptyMap()) }
  var confirmTrashFiles by remember { mutableStateOf<List<IndexedFile>?>(null) }
  var protectedDialogOpen by remember { mutableStateOf(false) }
  var compareTarget by remember { mutableStateOf<Pair<CleanBucket, String>?>(null) }
  var quickLookTarget by remember { mutableStateOf<Pair<IndexedFile, List<IndexedFile>>?>(null) }
  var cancelOrganizeEdit by remember { mutableStateOf<(() -> Boolean)?>(null) }
  val rootFocus = remember { FocusRequester() }

  fun closeQuickLook() {
    onStopMedia()
    quickLookTarget = null
  }

  fun dismissTopOverlay(): Boolean = when {
    quickLookTarget != null -> {
      closeQuickLook()
      true
    }
    compareTarget != null -> {
      compareTarget = null
      true
    }
    protectedDialogOpen -> {
      protectedDialogOpen = false
      true
    }
    confirmTrashFiles != null -> {
      confirmTrashFiles = null
      true
    }
    cancelOrganizeEdit?.invoke() == true -> true
    else -> false
  }

  SideEffect { registerEscHandler { dismissTopOverlay() } }
  DisposableEffect(Unit) {
    onDispose {
      registerEscHandler(null)
      onStopMedia()
    }
  }
  LaunchedEffect(quickLookTarget != null, compareTarget != null) {
    if (quickLookTarget != null || compareTarget != null) {
      runCatching { rootFocus.requestFocus() }
    }
  }

  LaunchedEffect(snapshot?.exactGroups) {
    val exact = snapshot?.exactGroups ?: return@LaunchedEffect
    exactTrashIds = CleanSelection.defaultExactTrashIds(exact, cleanKeepPrefs)
  }

  LaunchedEffect(snapshot?.similarGroups) {
    val similar = snapshot?.similarGroups ?: return@LaunchedEffect
    similarTrashIds = CleanSelection.defaultExactTrashIds(similar, cleanKeepPrefs)
  }

  LaunchedEffect(cleanKeepPrefs) {
    if (cleanKeepPrefs.isNotEmpty()) {
      exactTrashIds = exactTrashIds.filterTo(LinkedHashSet()) { it !in cleanKeepPrefs }
      similarTrashIds = similarTrashIds.filterTo(LinkedHashSet()) { it !in cleanKeepPrefs }
      screenshotTrashIds = screenshotTrashIds.filterTo(LinkedHashSet()) { it !in cleanKeepPrefs }
      largeTrashIds = largeTrashIds.filterTo(LinkedHashSet()) { it !in cleanKeepPrefs }
    }
  }

  LaunchedEffect(snapshot) {
    if (snapshot != null) {
      val validIds = buildSet {
        snapshot.exactGroups.forEach { g -> g.items.forEach { add(it.file.id) } }
        snapshot.similarGroups.forEach { g -> g.items.forEach { add(it.file.id) } }
        snapshot.oldScreenshots.forEach { add(it.id) }
        allScreenshots.orEmpty().forEach { add(it.id) }
        snapshot.largeFiles.forEach { add(it.id) }
      }
      similarTrashIds = similarTrashIds.filterTo(LinkedHashSet()) { it in validIds }
      screenshotTrashIds = screenshotTrashIds.filterTo(LinkedHashSet()) { it in validIds }
      largeTrashIds = largeTrashIds.filterTo(LinkedHashSet()) { it in validIds }
    }
  }

  LaunchedEffect(allScreenshots) {
    if (allScreenshots != null) {
      val validShotIds = buildSet {
        snapshot?.oldScreenshots.orEmpty().forEach { add(it.id) }
        allScreenshots.forEach { add(it.id) }
      }
      screenshotTrashIds = screenshotTrashIds.filterTo(LinkedHashSet()) { it in validShotIds }
    }
  }

  LaunchedEffect(ageFilter) {
    if (ageFilter == ScreenshotAgeFilter.ALL && allScreenshots == null) {
      onLoadAllScreenshots()
    }
  }

  val nowMs = remember(snapshot, ageFilter) { System.currentTimeMillis() }
  val visibleScreenshots = remember(snapshot, allScreenshots, ageFilter, nowMs) {
    when (ageFilter) {
      ScreenshotAgeFilter.DAYS_30 -> snapshot?.oldScreenshots.orEmpty()
      ScreenshotAgeFilter.DAYS_90 -> {
        val cutoff = nowMs - 90L * 86_400_000L
        snapshot?.oldScreenshots.orEmpty().filter {
          val ts = if (it.dateMillis > 0L) it.dateMillis else it.modifiedMillis
          ts in 1..cutoff
        }
      }
      ScreenshotAgeFilter.ALL -> allScreenshots ?: snapshot?.oldScreenshots.orEmpty()
    }
  }
  val visibleLargeFiles = remember(snapshot, largeThreshold) {
    snapshot?.largeFiles.orEmpty()
      .filter { it.sizeBytes >= largeThreshold.minBytes }
      .sortedByDescending { it.sizeBytes }
  }

  val selectedForActiveBucket: List<IndexedFile> = remember(
    activeTab, snapshot, exactTrashIds, similarTrashIds, screenshotTrashIds, largeTrashIds, visibleScreenshots, visibleLargeFiles,
  ) {
    when (activeTab) {
      CleanTab.EXACT_DUPLICATES -> snapshot?.exactGroups.orEmpty()
        .flatMap { it.items }
        .filter { it.file.id in exactTrashIds }
        .map { it.file }
        .distinctBy { it.id }
      CleanTab.SIMILAR_PHOTOS -> snapshot?.similarGroups.orEmpty()
        .flatMap { it.items }
        .filter { it.file.id in similarTrashIds }
        .map { it.file }
        .distinctBy { it.id }
      CleanTab.OLD_SCREENSHOTS -> visibleScreenshots.filter { it.id in screenshotTrashIds }
      CleanTab.LARGE_FILES -> visibleLargeFiles.filter { it.id in largeTrashIds }
      CleanTab.TOPICS, CleanTab.ORGANIZE, CleanTab.UNDO_HISTORY -> emptyList()
    }
  }
  val isCleanSpaceTab = activeTab != CleanTab.TOPICS && activeTab != CleanTab.ORGANIZE && activeTab != CleanTab.UNDO_HISTORY
  val selectedBytes = remember(selectedForActiveBucket) { selectedForActiveBucket.sumOf { it.sizeBytes } }

  val activeCompareGroup: Pair<CleanBucket, DuplicateGroup>? = remember(compareTarget, snapshot) {
    val target = compareTarget ?: return@remember null
    val list = when (target.first) {
      CleanBucket.EXACT_DUPLICATES -> snapshot?.exactGroups.orEmpty()
      CleanBucket.SIMILAR_PHOTOS -> snapshot?.similarGroups.orEmpty()
      else -> emptyList()
    }
    list.firstOrNull { it.id == target.second }?.let { target.first to it }
  }

  Box(
    Modifier.fillMaxSize().focusRequester(rootFocus).focusable().onPreviewKeyEvent { e ->
      if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
      when (e.key) {
        Key.Escape -> {
          if (!dismissTopOverlay()) onBack()
          true
        }
        Key.DirectionLeft -> {
          val ql = quickLookTarget ?: return@onPreviewKeyEvent false
          val idx = ql.second.indexOfFirst { it.id == ql.first.id }
          if (idx > 0) {
            onStopMedia()
            quickLookTarget = ql.second[idx - 1] to ql.second
          }
          true
        }
        Key.DirectionRight -> {
          val ql = quickLookTarget ?: return@onPreviewKeyEvent false
          val idx = ql.second.indexOfFirst { it.id == ql.first.id }
          if (idx in 0 until ql.second.lastIndex) {
            onStopMedia()
            quickLookTarget = ql.second[idx + 1] to ql.second
          }
          true
        }
        else -> false
      }
    },
  ) {
  BoxWithConstraints(Modifier.fillMaxSize().background(tk.paper)) {
    val compact = maxWidth < 820.dp
    Column(Modifier.fillMaxSize()) {
      // Top header bar
      Row(
        Modifier.fillMaxWidth().padding(horizontal = Sun.S20, vertical = Sun.S12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sun.S12),
      ) {
        SunOutlinedButton(onClick = onBack) {
          Icon(Icons.Back, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(t("action_back"), style = SunType.Label)
        }
        Column(Modifier.weight(1f)) {
          Text(t("clean_title"), style = SunType.Heading, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.a11yHeading())
          if (snapshot != null && !compact) {
            val sec = String.format(java.util.Locale.ROOT, "%.1f", snapshot.tookMs / 1000.0)
            Text(
              t("clean_scan_stats", formatCount(snapshot.scannedFiles), sec),
              style = SunType.Caption,
              color = tk.ink2,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
        SunOutlinedButton(onClick = { protectedDialogOpen = true }) {
          val showLabel = !compact || protectedFolders.isNotEmpty()
          Icon(
            Icons.Shield,
            contentDescription = if (showLabel) null else t("clean_protected_btn"),
            modifier = Modifier.size(Sun.IconSmall),
          )
          if (showLabel) {
            Spacer(Modifier.width(6.dp))
            val label = if (protectedFolders.isNotEmpty()) {
              t("clean_protected_btn_n", formatCount(protectedFolders.size))
            } else {
              t("clean_protected_btn")
            }
            Text(label, style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }
        if (isCleanSpaceTab) {
          SunOutlinedButton(onClick = onRescan, enabled = !scanning) {
            Icon(
              Icons.Refresh,
              contentDescription = if (compact) t("clean_rescan") else null,
              modifier = Modifier.size(Sun.IconSmall),
            )
            if (!compact) {
              Spacer(Modifier.width(6.dp))
              Text(t("clean_rescan"), style = SunType.Label)
            }
          }
          val trashCount = selectedForActiveBucket.size
          SunOutlinedButton(
            onClick = { if (selectedForActiveBucket.isNotEmpty()) confirmTrashFiles = selectedForActiveBucket },
            enabled = trashCount > 0 && !scanning,
            danger = true,
          ) {
            Icon(Icons.Delete, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(6.dp))
            val label = if (trashCount > 0) {
              tn("clean_move_to_trash_n", trashCount, formatCount(trashCount), formatBytes(selectedBytes))
            } else {
              t("clean_move_to_trash_empty")
            }
            Text(label, style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        } else if (activeTab == CleanTab.ORGANIZE) {
          val activeBatches = organizationBatches.count { it.undoneAtMs == null }
          SunOutlinedButton(onClick = { switchTab(CleanTab.UNDO_HISTORY) }) {
            Icon(
              Icons.Undo,
              contentDescription = if (compact) t("organize_nav_undo") else null,
              modifier = Modifier.size(Sun.IconSmall),
            )
            if (!compact) {
              Spacer(Modifier.width(6.dp))
              val lbl = if (activeBatches > 0) "${t("organize_nav_undo")} (${formatCount(activeBatches)})" else t("organize_nav_undo")
              Text(lbl, style = SunType.Label, maxLines = 1)
            }
          }
        }
      }
      SunDivider()

      if (compact) {
        // Compact 6-tab horizontal selector strip covering both Free Up Space + Organize & Sort
        Row(
          Modifier.fillMaxWidth().background(tk.paper2).horizontalScroll(rememberScrollState())
            .padding(horizontal = Sun.S16, vertical = Sun.S8),
          horizontalArrangement = Arrangement.spacedBy(Sun.S8),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          CleanBucket.entries.forEach { bucket ->
            val meta = bucketMeta(bucket, snapshot)
            val tab = bucket.toCleanTab()
            FilterChip(
              label = "${meta.shortTitle} (${meta.countLabel})",
              icon = meta.icon,
              selected = activeTab == tab,
              onClick = { switchTab(tab) },
            )
          }
          FilterChip(
            label = t("topics_nav_short"),
            icon = Icons.Folder,
            selected = activeTab == CleanTab.TOPICS,
            onClick = { switchTab(CleanTab.TOPICS) },
          )
          FilterChip(
            label = t("organize_nav_folder_short"),
            icon = Icons.Sparkles,
            selected = activeTab == CleanTab.ORGANIZE,
            onClick = { switchTab(CleanTab.ORGANIZE) },
          )
          FilterChip(
            label = t("organize_nav_undo_short"),
            icon = Icons.Undo,
            selected = activeTab == CleanTab.UNDO_HISTORY,
            onClick = { switchTab(CleanTab.UNDO_HISTORY) },
          )
        }
        SunDivider()
      }

      Row(Modifier.weight(1f).fillMaxWidth()) {
        if (!compact) {
          CleanSidebar(
            activeTab = activeTab,
            snapshot = snapshot,
            topicsSnapshot = topicsSnapshot,
            organizePlan = organizePlan,
            batches = organizationBatches,
            onSelect = ::switchTab,
            modifier = Modifier.width(288.dp).fillMaxHeight(),
          )
          Box(Modifier.width(Sun.Hairline).fillMaxHeight().background(tk.line2))
        }

        Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = Sun.S20, vertical = Sun.S16)) {
          if (activeTab == CleanTab.TOPICS) {
            TopicsPane(
              snapshot = topicsSnapshot,
              loading = topicsLoading,
              error = topicsError,
              selectedTopicId = selectedTopicId,
              compact = compact,
              onSelectTopic = onSelectTopic,
              onRefresh = onRefreshTopics,
              onGatherTopic = onGatherTopic,
              onPreview = { file, siblings -> quickLookTarget = file to siblings },
              fileOf = fileOf,
              modifier = Modifier.weight(1f).fillMaxWidth(),
            )
          } else if (activeTab == CleanTab.ORGANIZE) {
            OrganizePane(
              plan = organizePlan,
              loading = organizeLoading,
              error = organizeError,
              compact = compact,
              quickFolders = organizeQuickFolders,
              selectedFiles = organizeSelectedFiles,
              sourceFolder = organizeSourceFolder,
              destRoot = organizeDestRoot,
              strategy = organizeStrategy,
              excludedFileIds = excludedOrganizeIds,
              folderRenames = organizeFolderRenames,
              lastBatchId = lastOrgBatchId,
              lastSummary = lastOrgSummary,
              onSelectSourceFolder = onSelectOrganizeSourceFolder,
              onPickSourceFolder = onPickOrganizeSourceFolder,
              onSwitchToFolderMode = onSwitchOrganizeToFolderMode,
              onSelectDestInsideSource = onSelectOrganizeDestInsideSource,
              onPickDestRoot = onPickOrganizeDestRoot,
              onSelectStrategy = onSelectOrganizeStrategy,
              onToggleFileIncluded = { id ->
                excludedOrganizeIds = LinkedHashSet(excludedOrganizeIds).apply {
                  if (!add(id)) remove(id)
                }
              },
              onToggleFolderIncluded = { folder: ProposedFolder ->
                val ids = folder.moves.map { it.file.id }
                val allIncluded = ids.all { it !in excludedOrganizeIds }
                excludedOrganizeIds = LinkedHashSet(excludedOrganizeIds).apply {
                  if (allIncluded) addAll(ids) else removeAll(ids.toSet())
                }
              },
              onRenameFolder = { folderId, newName ->
                organizeFolderRenames = organizeFolderRenames + (folderId to newName)
              },
              onResetPlan = {
                excludedOrganizeIds = emptySet()
                organizeFolderRenames = emptyMap()
              },
              onApply = {
                val p = organizePlan ?: return@OrganizePane
                onApplyOrganize(p, excludedOrganizeIds, organizeFolderRenames)
              },
              onUndoLastBatch = onUndoBatch,
              onPreview = { file, siblings -> quickLookTarget = file to siblings },
              onRegisterCancelEdit = { cancelOrganizeEdit = it },
              fileOf = fileOf,
              modifier = Modifier.weight(1f).fillMaxWidth(),
            )
          } else if (activeTab == CleanTab.UNDO_HISTORY) {
            UndoHistoryPane(
              batches = organizationBatches,
              onUndo = onUndoBatch,
              modifier = Modifier.weight(1f).fillMaxWidth(),
            )
          } else {
            if (error != null) {
              SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth().padding(bottom = Sun.S12)) {
                Row(Modifier.padding(Sun.S12), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
                  Icon(Icons.Warning, contentDescription = null, tint = tk.danger, modifier = Modifier.size(Sun.IconSmall))
                  Text(error, style = SunType.Body, color = tk.danger, modifier = Modifier.weight(1f))
                  SunTextButton(onClick = onRescan) { Text(t("clean_rescan"), style = SunType.Label) }
                }
              }
            }

            if (scanning && snapshot == null) {
              SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Sun.S20), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
                  Text(t("clean_scanning_title"), style = SunType.Heading, color = tk.ink)
                  Text(t("clean_scanning_body"), style = SunType.Body, color = tk.ink2)
                  SunProgress(null, thickness = 10.dp)
                }
              }
            } else if (snapshot != null) {
              if (scanning) {
                SunProgress(null, Modifier.padding(bottom = Sun.S12), thickness = 6.dp)
              }
              when (activeTab) {
                CleanTab.EXACT_DUPLICATES -> ExactDuplicatesPane(
                  groups = snapshot.exactGroups,
                  trashedIds = exactTrashIds,
                  cleanKeepPrefs = cleanKeepPrefs,
                  compact = compact,
                  onToggleTrash = { g, id ->
                    val item = g.items.firstOrNull { it.file.id == id }
                    if (item?.keepReason == KeepReason.PROJECT_ASSET) return@ExactDuplicatesPane
                    val wasInTrash = id in exactTrashIds
                    exactTrashIds = CleanSelection.toggleItem(exactTrashIds, g, id, allowTrashAll = true)
                    if (wasInTrash && item != null && !item.keepRecommended) {
                      onAutoSaveKeepPrefs(setOf(id), emptySet())
                    } else if (!wasInTrash && id in cleanKeepPrefs) {
                      onAutoSaveKeepPrefs(emptySet(), setOf(id))
                    }
                  },
                  onToggleGroup = { g ->
                    val hadSelected = g.items.any { it.file.id in exactTrashIds }
                    exactTrashIds = CleanSelection.toggleGroup(exactTrashIds, g)
                    val extraIds = g.items
                      .filterNot { it.keepRecommended || it.keepReason == KeepReason.PROJECT_ASSET }
                      .mapTo(LinkedHashSet()) { it.file.id }
                    if (hadSelected && extraIds.isNotEmpty()) {
                      onAutoSaveKeepPrefs(extraIds, emptySet())
                    } else if (!hadSelected) {
                      val savedInExtras = extraIds.filterTo(LinkedHashSet()) { it in cleanKeepPrefs }
                      if (savedInExtras.isNotEmpty()) onAutoSaveKeepPrefs(emptySet(), savedInExtras)
                    }
                  },
                  onToggleAlwaysKeep = { id ->
                    if (id in cleanKeepPrefs) {
                      onAutoSaveKeepPrefs(emptySet(), setOf(id))
                    } else {
                      exactTrashIds = exactTrashIds - id
                      onAutoSaveKeepPrefs(setOf(id), emptySet())
                    }
                  },
                  onSelectRecommended = { exactTrashIds = CleanSelection.defaultExactTrashIds(snapshot.exactGroups, cleanKeepPrefs) },
                  onClearSelection = { exactTrashIds = emptySet() },
                  onResetKeepPrefs = onResetKeepPrefs,
                  onPreview = { g, file -> quickLookTarget = file to g.items.map { it.file } },
                  onCompare = { g -> compareTarget = CleanBucket.EXACT_DUPLICATES to g.id },
                  onShowInFolder = onShowInFolder,
                  onProtectFolder = onProtectFolder,
                  fileOf = fileOf,
                  modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                CleanTab.SIMILAR_PHOTOS -> SimilarPhotosPane(
                  groups = snapshot.similarGroups,
                  trashedIds = similarTrashIds,
                  cleanKeepPrefs = cleanKeepPrefs,
                  compact = compact,
                  threshold = similarThreshold,
                  rescanning = similarRescanning,
                  onThresholdChange = onSimilarThresholdChange,
                  onToggleTrash = { g, id ->
                    val item = g.items.firstOrNull { it.file.id == id }
                    if (item?.keepReason == KeepReason.PROJECT_ASSET) return@SimilarPhotosPane
                    val wasInTrash = id in similarTrashIds
                    similarTrashIds = CleanSelection.toggleItem(similarTrashIds, g, id, allowTrashAll = true)
                    if (!wasInTrash && id in cleanKeepPrefs) {
                      onAutoSaveKeepPrefs(emptySet(), setOf(id))
                    }
                  },
                  onToggleGroup = { g ->
                    val hadSelected = g.items.any { it.file.id in similarTrashIds }
                    similarTrashIds = CleanSelection.toggleGroup(similarTrashIds, g)
                    val extraIds = g.items
                      .filterNot { it.keepRecommended || it.keepReason == KeepReason.PROJECT_ASSET }
                      .mapTo(LinkedHashSet()) { it.file.id }
                    if (hadSelected && extraIds.isNotEmpty()) {
                      onAutoSaveKeepPrefs(extraIds, emptySet())
                    } else if (!hadSelected) {
                      val savedInExtras = extraIds.filterTo(LinkedHashSet()) { it in cleanKeepPrefs }
                      if (savedInExtras.isNotEmpty()) onAutoSaveKeepPrefs(emptySet(), savedInExtras)
                    }
                  },
                  onToggleAlwaysKeep = { id ->
                    if (id in cleanKeepPrefs) {
                      onAutoSaveKeepPrefs(emptySet(), setOf(id))
                    } else {
                      similarTrashIds = similarTrashIds - id
                      onAutoSaveKeepPrefs(setOf(id), emptySet())
                    }
                  },
                  onSelectRecommended = { similarTrashIds = CleanSelection.defaultExactTrashIds(snapshot.similarGroups, cleanKeepPrefs) },
                  onClearSelection = { similarTrashIds = emptySet() },
                  onResetKeepPrefs = onResetKeepPrefs,
                  onPreview = { g, file -> quickLookTarget = file to g.items.map { it.file } },
                  onCompare = { g -> compareTarget = CleanBucket.SIMILAR_PHOTOS to g.id },
                  onShowInFolder = onShowInFolder,
                  onProtectFolder = onProtectFolder,
                  fileOf = fileOf,
                  modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                CleanTab.OLD_SCREENSHOTS -> OldScreenshotsPane(
                  files = visibleScreenshots,
                  ageFilter = ageFilter,
                  onAgeFilterChange = { ageFilter = it },
                  selectedIds = screenshotTrashIds,
                  cleanKeepPrefs = cleanKeepPrefs,
                  onToggle = { id ->
                    val wasSelected = id in screenshotTrashIds
                    screenshotTrashIds = LinkedHashSet(screenshotTrashIds).apply { if (!add(id)) remove(id) }
                    if (!wasSelected && id in cleanKeepPrefs) {
                      onAutoSaveKeepPrefs(emptySet(), setOf(id))
                    }
                  },
                  onToggleAlwaysKeep = { id ->
                    if (id in cleanKeepPrefs) {
                      onAutoSaveKeepPrefs(emptySet(), setOf(id))
                    } else {
                      screenshotTrashIds = screenshotTrashIds - id
                      onAutoSaveKeepPrefs(setOf(id), emptySet())
                    }
                  },
                  onSelectAll = {
                    screenshotTrashIds = visibleScreenshots
                      .filterNot { it.id in cleanKeepPrefs }
                      .mapTo(LinkedHashSet()) { it.id }
                  },
                  onClearSelection = { screenshotTrashIds = emptySet() },
                  onPreview = { file -> quickLookTarget = file to visibleScreenshots },
                  onShowInFolder = onShowInFolder,
                  onProtectFolder = onProtectFolder,
                  fileOf = fileOf,
                  modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                CleanTab.LARGE_FILES -> LargeFilesPane(
                  files = visibleLargeFiles,
                  threshold = largeThreshold,
                  onThresholdChange = { largeThreshold = it },
                  selectedIds = largeTrashIds,
                  cleanKeepPrefs = cleanKeepPrefs,
                  onToggle = { id ->
                    val wasSelected = id in largeTrashIds
                    largeTrashIds = LinkedHashSet(largeTrashIds).apply { if (!add(id)) remove(id) }
                    if (!wasSelected && id in cleanKeepPrefs) {
                      onAutoSaveKeepPrefs(emptySet(), setOf(id))
                    }
                  },
                  onToggleAlwaysKeep = { id ->
                    if (id in cleanKeepPrefs) {
                      onAutoSaveKeepPrefs(emptySet(), setOf(id))
                    } else {
                      largeTrashIds = largeTrashIds - id
                      onAutoSaveKeepPrefs(setOf(id), emptySet())
                    }
                  },
                  onSelectAll = {
                    largeTrashIds = visibleLargeFiles
                      .filterNot { it.id in cleanKeepPrefs }
                      .mapTo(LinkedHashSet()) { it.id }
                  },
                  onClearSelection = { largeTrashIds = emptySet() },
                  onPreview = { file -> quickLookTarget = file to visibleLargeFiles },
                  onShowInFolder = onShowInFolder,
                  onProtectFolder = onProtectFolder,
                  fileOf = fileOf,
                  modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                CleanTab.TOPICS, CleanTab.ORGANIZE, CleanTab.UNDO_HISTORY -> Unit
              }
              if (compact) {
                Spacer(Modifier.height(Sun.S8))
                SafeByDesignBanner(compact = true, organizeMode = false)
              }
            }
          }
        }
      }
    }
  }

  activeCompareGroup?.let { (bucket, group) ->
    val bucketTrashedIds = if (bucket == CleanBucket.EXACT_DUPLICATES) exactTrashIds else similarTrashIds
    CleanCompareOverlay(
      group = group,
      trashedIds = bucketTrashedIds,
      fileOf = fileOf,
      onSwapKeeper = { newKeeperId, prevKeeperId ->
        val prevIsProject = group.items.firstOrNull { it.file.id == prevKeeperId }?.keepReason == KeepReason.PROJECT_ASSET
        if (bucket == CleanBucket.EXACT_DUPLICATES) {
          exactTrashIds = CleanSelection.swapKeeper(exactTrashIds, group, newKeeperId)
        } else {
          similarTrashIds = LinkedHashSet(similarTrashIds).apply {
            remove(newKeeperId)
            if (!prevIsProject) add(prevKeeperId)
          }
        }
      },
      onKeepBoth = { leftId, rightId ->
        if (bucket == CleanBucket.EXACT_DUPLICATES) {
          exactTrashIds = LinkedHashSet(exactTrashIds).apply {
            remove(leftId)
            remove(rightId)
          }
        } else {
          similarTrashIds = LinkedHashSet(similarTrashIds).apply {
            remove(leftId)
            remove(rightId)
          }
        }
        val toSave = group.items
          .filter { it.file.id == leftId || it.file.id == rightId }
          .filterNot { it.keepRecommended }
          .mapTo(LinkedHashSet()) { it.file.id }
          .ifEmpty { setOf(rightId) }
        onAutoSaveKeepPrefs(toSave, emptySet())
      },
      onOpenQuickLook = { file -> quickLookTarget = file to group.items.map { it.file } },
      onShowInFolder = onShowInFolder,
      onDismiss = { compareTarget = null },
    )
  }

  quickLookTarget?.let { (file, siblings) ->
    val pos = (siblings.indexOfFirst { it.id == file.id }.takeIf { it >= 0 } ?: 0) + 1
    val total = siblings.size.coerceAtLeast(1)
    if (quickLookOverlay != null) {
      quickLookOverlay(file, pos, total) { closeQuickLook() }
    } else {
      CleanFallbackPreviewOverlay(
        file = file,
        diskFile = fileOf(file),
        position = pos,
        total = total,
        onShowInFolder = { onShowInFolder(file) },
        onClose = { closeQuickLook() },
      )
    }
  }
  }

  if (protectedDialogOpen) {
    ProtectedFoldersDialog(
      folders = protectedFolders,
      onAddFolder = { onPickProtectFolder()?.let(onProtectFolder) },
      onRemoveFolder = { pathStr -> onUnprotectFolder(File(pathStr).toPath()) },
      onDismiss = { protectedDialogOpen = false },
    )
  }

  confirmTrashFiles?.let { files ->
    TrashConfirmDialog(
      count = files.size,
      totalBytes = files.sumOf { it.sizeBytes },
      onConfirm = { permanent ->
        confirmTrashFiles = null
        val trashedIdSet = files.mapTo(HashSet()) { it.id }
        if (quickLookTarget?.first?.id in trashedIdSet) closeQuickLook()
        onStopMedia()
        onTrashFiles(files, permanent)
      },
      onDismiss = { confirmTrashFiles = null },
    )
  }
}

/**
 * Shared confirmation dialog for both CleanScreen and MultiPane:
 * defaults safely to OS Trash (recoverable) with an explicit unchecked opt-in checkbox to delete permanently
 * and free disk space immediately.
 */
@Composable
internal fun TrashConfirmDialog(
  count: Int,
  totalBytes: Long,
  onConfirm: (permanent: Boolean) -> Unit,
  onDismiss: () -> Unit,
) {
  val tk = LocalSunlight.current
  val scheme = MaterialTheme.colorScheme
  var permanent by remember(count, totalBytes) { mutableStateOf(false) }
  val title = tn("clean_confirm_title", count, formatCount(count))
  val body = tn("clean_confirm_body", count, formatCount(count), formatBytes(totalBytes))
  val confirmLabel = if (permanent) {
    tn("clean_confirm_permanent_action", count, formatCount(count))
  } else {
    tn("clean_confirm_action", count, formatCount(count))
  }
  val checkShape = RoundedCornerShape(8.dp)

  AlertDialog(
    onDismissRequest = onDismiss,
    modifier = Modifier.sunBorder(MaterialTheme.shapes.medium, scheme.outline).semantics { paneTitle = title },
    shape = MaterialTheme.shapes.medium,
    containerColor = scheme.background,
    titleContentColor = scheme.onBackground,
    textContentColor = scheme.onBackground,
    tonalElevation = 0.dp,
    title = { Text(title, style = SunType.Heading, modifier = Modifier.a11yHeading()) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
        Text(body, style = SunType.Body, color = tk.ink)
        Row(
          Modifier.fillMaxWidth().clip(checkShape)
            .background(if (permanent) tk.danger.copy(alpha = 0.10f) else tk.paper2)
            .border(Sun.Hairline, if (permanent) tk.danger else tk.line2, checkShape)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(role = Role.Checkbox) { permanent = !permanent }
            .padding(horizontal = Sun.S12, vertical = Sun.S12),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(Sun.S12),
        ) {
          PickMark(on = permanent)
          Text(
            t("clean_confirm_permanent_label", formatBytes(totalBytes)),
            style = SunType.Label,
            color = if (permanent) tk.danger else tk.ink,
            modifier = Modifier.weight(1f),
          )
        }
      }
    },
    confirmButton = {
      Button(
        onClick = { onConfirm(permanent) },
        modifier = Modifier.heightIn(min = Sun.Target),
        shape = MaterialTheme.shapes.small,
        colors = ButtonDefaults.buttonColors(
          containerColor = if (permanent) scheme.error else tk.action,
          contentColor = if (permanent) scheme.onError else tk.onAction,
        ),
      ) {
        Text(confirmLabel, style = SunType.Label)
      }
    },
    dismissButton = {
      SunTextButton(onClick = onDismiss) { Text(t("action_cancel"), style = SunType.Label) }
    },
  )
}

private data class BucketMeta(
  val title: String,
  val shortTitle: String,
  val subtitle: String,
  val countLabel: String,
  val sizeLabel: String,
  val icon: androidx.compose.ui.graphics.vector.ImageVector,
)

private fun bucketMeta(bucket: CleanBucket, snap: CleanSnapshot?): BucketMeta = when (bucket) {
  CleanBucket.EXACT_DUPLICATES -> BucketMeta(
    title = t("clean_bucket_exact"),
    shortTitle = t("clean_bucket_exact_short"),
    subtitle = if (snap == null) t("clean_bucket_exact_sub_idle") else tn("clean_bucket_groups", snap.exactGroups.size, formatCount(snap.exactGroups.size)),
    countLabel = formatCount(snap?.exactGroups?.size ?: 0),
    sizeLabel = formatBytes(snap?.totalReclaimableExactBytes ?: 0L),
    icon = Icons.Copy,
  )
  CleanBucket.SIMILAR_PHOTOS -> BucketMeta(
    title = t("clean_bucket_similar"),
    shortTitle = t("clean_bucket_similar_short"),
    subtitle = if (snap == null) t("clean_bucket_similar_sub_idle") else tn("clean_bucket_groups", snap.similarGroups.size, formatCount(snap.similarGroups.size)),
    countLabel = formatCount(snap?.similarGroups?.size ?: 0),
    sizeLabel = formatBytes(snap?.totalReclaimableSimilarBytes ?: 0L),
    icon = Icons.Photo,
  )
  CleanBucket.OLD_SCREENSHOTS -> BucketMeta(
    title = t("clean_bucket_screenshots"),
    shortTitle = t("clean_bucket_screenshots_short"),
    subtitle = if (snap == null) t("clean_bucket_screenshots_sub_idle") else tn("clean_bucket_files", snap.oldScreenshots.size, formatCount(snap.oldScreenshots.size)),
    countLabel = formatCount(snap?.oldScreenshots?.size ?: 0),
    sizeLabel = formatBytes(snap?.totalOldScreenshotsBytes ?: 0L),
    icon = Icons.Phone,
  )
  CleanBucket.LARGE_FILES -> BucketMeta(
    title = t("clean_bucket_large"),
    shortTitle = t("clean_bucket_large_short"),
    subtitle = if (snap == null) t("clean_bucket_large_sub_idle") else tn("clean_bucket_files", snap.largeFiles.size, formatCount(snap.largeFiles.size)),
    countLabel = formatCount(snap?.largeFiles?.size ?: 0),
    sizeLabel = formatBytes(snap?.totalLargeFilesBytes ?: 0L),
    icon = Icons.Storage,
  )
}

@Composable
private fun CleanSidebar(
  activeTab: CleanTab,
  snapshot: CleanSnapshot?,
  topicsSnapshot: TopicsSnapshot?,
  organizePlan: OrganizationPlan?,
  batches: List<IndexStore.StoredOrgBatch>,
  onSelect: (CleanTab) -> Unit,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val organizeMode = activeTab == CleanTab.TOPICS || activeTab == CleanTab.ORGANIZE || activeTab == CleanTab.UNDO_HISTORY
  val activeBatchCount = batches.count { it.undoneAtMs == null }
  val navScroll = rememberScrollState()
  Column(
    modifier.background(tk.paper2).padding(Sun.S12),
    verticalArrangement = Arrangement.spacedBy(Sun.S8),
  ) {
    Box(Modifier.weight(1f).fillMaxWidth()) {
      Column(
        Modifier.fillMaxSize().verticalScroll(navScroll).padding(end = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          t("clean_sidebar_heading"),
          style = SunType.CaptionBold,
          color = tk.ink2,
          modifier = Modifier.padding(horizontal = Sun.S4, vertical = 2.dp),
        )
        CleanBucket.entries.forEach { bucket ->
          val meta = bucketMeta(bucket, snapshot)
          val tab = bucket.toCleanTab()
          SidebarTabCard(
            title = meta.title,
            subtitle = meta.subtitle,
            trailing = meta.sizeLabel,
            selected = activeTab == tab,
            onClick = { onSelect(tab) },
          )
        }

        Spacer(Modifier.height(2.dp))
        SunDivider()
        Spacer(Modifier.height(2.dp))

        Text(
          t("organize_sidebar_heading"),
          style = SunType.CaptionBold,
          color = tk.ink2,
          modifier = Modifier.padding(horizontal = Sun.S4, vertical = 2.dp),
        )
        SidebarTabCard(
          title = t("topics_nav_title"),
          subtitle = topicsSnapshot?.let {
            tn("topics_nav_count", it.topics.size, formatCount(it.topics.size))
          } ?: t("topics_nav_sub"),
          trailing = topicsSnapshot?.topics?.size?.takeIf { it > 0 }?.let { formatCount(it) },
          selected = activeTab == CleanTab.TOPICS,
          onClick = { onSelect(CleanTab.TOPICS) },
        )
        SidebarTabCard(
          title = t("organize_nav_folder"),
          subtitle = organizePlan?.let {
            tn("organize_folders_count", it.folders.size, formatCount(it.folders.size))
          } ?: t("organize_nav_folder_sub"),
          trailing = organizePlan?.let { formatCount(it.totalMoves) },
          selected = activeTab == CleanTab.ORGANIZE,
          onClick = { onSelect(CleanTab.ORGANIZE) },
        )
        SidebarTabCard(
          title = t("organize_nav_undo"),
          subtitle = if (activeBatchCount > 0) {
            tn("organize_nav_undo_sub", activeBatchCount, formatCount(activeBatchCount))
          } else {
            t("organize_nav_undo_sub_empty")
          },
          trailing = activeBatchCount.takeIf { it > 0 }?.let { formatCount(it) },
          selected = activeTab == CleanTab.UNDO_HISTORY,
          onClick = { onSelect(CleanTab.UNDO_HISTORY) },
        )
      }
      VerticalScrollbar(
        adapter = rememberScrollbarAdapter(navScroll),
        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
        style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.45f), hoverColor = tk.ink2),
      )
    }
    SafeByDesignBanner(compact = false, organizeMode = organizeMode)
  }
}

@Composable
private fun SidebarTabCard(
  title: String,
  subtitle: String,
  trailing: String?,
  selected: Boolean,
  onClick: () -> Unit,
) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(10.dp)
  val fg = if (selected) tk.onMarker else tk.ink
  val fg2 = if (selected) tk.onMarker else tk.ink2
  Row(
    Modifier.fillMaxWidth().sunFocus(shape).clip(shape).pointerHoverIcon(PointerIcon.Hand)
      .background(if (selected) tk.marker else tk.paper)
      .border(if (selected) Sun.Border else Sun.Hairline, if (selected) tk.onMarker else tk.line2, shape)
      .clickable(role = Role.Tab, onClick = onClick)
      .padding(horizontal = Sun.S12, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(Sun.S8),
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
      Text(title, style = SunType.Label, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Text(subtitle, style = SunType.Caption, color = fg2, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (!trailing.isNullOrBlank()) {
      Text(trailing, style = SunType.CaptionBold, color = fg, maxLines = 1)
    }
  }
}

@Composable
private fun SafeByDesignBanner(compact: Boolean, organizeMode: Boolean = false) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(10.dp)
  val title = if (organizeMode) t("organize_safe_title") else t("clean_safe_title")
  val body = if (organizeMode) t("organize_safe_body") else t("clean_safe_body")
  val shortBody = if (organizeMode) t("organize_safe_body") else t("clean_safe_body_short")
  if (compact) {
    Row(
      Modifier.fillMaxWidth().clip(shape).background(tk.paper2).border(Sun.Hairline, tk.line2, shape)
        .padding(horizontal = Sun.S12, vertical = Sun.S8),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(Sun.S8),
    ) {
      Icon(Icons.Shield, contentDescription = null, tint = tk.good, modifier = Modifier.size(Sun.IconSmall))
      Text(shortBody, style = SunType.Caption, color = tk.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
  } else {
    Column(
      Modifier.fillMaxWidth().clip(shape).background(tk.paper).border(Sun.Hairline, tk.line2, shape)
        .padding(horizontal = Sun.S12, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Shield, contentDescription = null, tint = tk.good, modifier = Modifier.size(Sun.IconSmall))
        Text(title, style = SunType.CaptionBold, color = tk.ink)
      }
      Text(body, style = SunType.Caption, color = tk.ink2)
    }
  }
}

private fun Modifier.cleanRightClick(key: Any, onSecondaryClick: () -> Unit): Modifier =
  pointerInput(key) {
    awaitPointerEventScope {
      while (true) {
        val event = awaitPointerEvent()
        if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
          onSecondaryClick()
        }
      }
    }
  }

@Composable
private fun CleanItemMenuButton(
  expanded: Boolean,
  onExpandedChange: (Boolean) -> Unit,
  savedKeep: Boolean,
  canProtectFolder: Boolean,
  onPreview: () -> Unit,
  onShowInFolder: () -> Unit,
  onToggleAlwaysKeep: () -> Unit,
  onProtectFolder: () -> Unit,
) {
  val tk = LocalSunlight.current
  Box {
    SunIconButton(Icons.MoreHoriz, t("clean_more_actions"), { onExpandedChange(true) })
    DropdownMenu(
      expanded = expanded,
      onDismissRequest = { onExpandedChange(false) },
      modifier = Modifier.background(tk.paper),
    ) {
      DropdownMenuItem(
        text = { Text(t("clean_preview"), style = SunType.Label, color = tk.ink) },
        leadingIcon = { Icon(Icons.Visibility, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(Sun.IconSmall)) },
        onClick = {
          onExpandedChange(false)
          onPreview()
        },
      )
      DropdownMenuItem(
        text = { Text(t("action_show_folder"), style = SunType.Label, color = tk.ink) },
        leadingIcon = { Icon(Icons.FolderOpen, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(Sun.IconSmall)) },
        onClick = {
          onExpandedChange(false)
          onShowInFolder()
        },
      )
      DropdownMenuItem(
        text = {
          Text(
            if (savedKeep) t("clean_ctx_allow_clean") else t("clean_ctx_always_keep"),
            style = SunType.Label,
            color = tk.ink,
          )
        },
        leadingIcon = { Icon(Icons.Check, contentDescription = null, tint = if (savedKeep) tk.good else tk.ink2, modifier = Modifier.size(Sun.IconSmall)) },
        onClick = {
          onExpandedChange(false)
          onToggleAlwaysKeep()
        },
      )
      if (canProtectFolder) {
        DropdownMenuItem(
          text = { Text(t("clean_ctx_protect_folder"), style = SunType.Label, color = tk.ink) },
          leadingIcon = { Icon(Icons.Shield, contentDescription = null, tint = tk.good, modifier = Modifier.size(Sun.IconSmall)) },
          onClick = {
            onExpandedChange(false)
            onProtectFolder()
          },
        )
      }
    }
  }
}

@Composable
private fun ExactDuplicatesPane(
  groups: List<DuplicateGroup>,
  trashedIds: Set<Long>,
  cleanKeepPrefs: Set<Long>,
  compact: Boolean,
  onToggleTrash: (DuplicateGroup, Long) -> Unit,
  onToggleGroup: (DuplicateGroup) -> Unit,
  onToggleAlwaysKeep: (Long) -> Unit,
  onSelectRecommended: () -> Unit,
  onClearSelection: () -> Unit,
  onResetKeepPrefs: () -> Unit,
  onPreview: (DuplicateGroup, IndexedFile) -> Unit,
  onCompare: (DuplicateGroup) -> Unit,
  onShowInFolder: (IndexedFile) -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
  fileOf: (IndexedFile) -> File,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  var viewMode by remember { mutableStateOf(ResultViewMode.GRID) }
  Column(modifier, verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Column(Modifier.weight(1f)) {
        Text(t("clean_bucket_exact"), style = SunType.Heading, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(t("clean_exact_rule_hint"), style = SunType.Caption, color = tk.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
      }
      if (cleanKeepPrefs.isNotEmpty()) {
        SunTextButton(onClick = onResetKeepPrefs) {
          Text(t("clean_reset_prefs", formatCount(cleanKeepPrefs.size)), style = SunType.CaptionBold)
        }
      }
    }
    if (groups.isNotEmpty()) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        if (trashedIds.isNotEmpty()) {
          SunTextButton(onClick = onClearSelection) { Text(t("clean_deselect_all"), style = SunType.Label) }
        } else {
          SunTextButton(onClick = onSelectRecommended) { Text(t("clean_select_duplicates"), style = SunType.Label) }
        }
        Spacer(Modifier.weight(1f))
        ViewModeToggle(mode = viewMode, onChange = { viewMode = it })
      }
    }
    if (groups.isEmpty()) {
      CleanEmptyCard(Icons.Check, t("clean_exact_empty_title"), t("clean_exact_empty_body"))
    } else {
      val listState = rememberLazyListState()
      Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxSize().padding(end = 12.dp),
          verticalArrangement = Arrangement.spacedBy(Sun.S12),
        ) {
          items(groups, key = { it.id }) { group ->
            ExactGroupCard(
              group = group,
              trashedIds = trashedIds,
              cleanKeepPrefs = cleanKeepPrefs,
              viewMode = viewMode,
              cols = if (compact) 2 else 3,
              onToggleTrash = { id -> onToggleTrash(group, id) },
              onToggleGroup = { onToggleGroup(group) },
              onToggleAlwaysKeep = onToggleAlwaysKeep,
              onPreview = { file -> onPreview(group, file) },
              onCompare = { onCompare(group) },
              onShowInFolder = onShowInFolder,
              onProtectFolder = onProtectFolder,
              fileOf = fileOf,
            )
          }
        }
        VerticalScrollbar(
          adapter = rememberScrollbarAdapter(listState),
          modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
          style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.50f), hoverColor = tk.ink2),
        )
      }
    }
  }
}

@Composable
private fun ExactGroupCard(
  group: DuplicateGroup,
  trashedIds: Set<Long>,
  cleanKeepPrefs: Set<Long>,
  viewMode: ResultViewMode,
  cols: Int,
  onToggleTrash: (Long) -> Unit,
  onToggleGroup: () -> Unit,
  onToggleAlwaysKeep: (Long) -> Unit,
  onPreview: (IndexedFile) -> Unit,
  onCompare: () -> Unit,
  onShowInFolder: (IndexedFile) -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
  fileOf: (IndexedFile) -> File,
) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val primary = group.items.firstOrNull()?.file ?: return
  val groupTitle = if (blur.hides(primary)) t("hidden_tile") else primary.name
  val unitSize = formatBytes(primary.sizeBytes)
  val reclaimBytes = group.items.filter { it.file.id in trashedIds }.sumOf { it.file.sizeBytes }
  val allTrashed = group.items.isNotEmpty() && group.items.all { it.file.id in trashedIds }
  val selectedInGroup = group.items.count { it.file.id in trashedIds }
  val extraCount = group.items.count { !it.keepRecommended && it.keepReason != KeepReason.PROJECT_ASSET }.coerceAtLeast(1)
  val groupState = when {
    selectedInGroup == 0 -> GroupCheckState.UNCHECKED
    selectedInGroup >= extraCount -> GroupCheckState.CHECKED
    else -> GroupCheckState.INDETERMINATE
  }

  SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        GroupPickMark(
          state = groupState,
          onClick = onToggleGroup,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(groupTitle, style = SunType.Label, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
          Text(
            t("clean_exact_group_meta", formatCount(group.items.size), unitSize, formatBytes(reclaimBytes)),
            style = SunType.CaptionBold,
            color = tk.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        if (group.items.size >= 2) {
          SunOutlinedButton(onClick = onCompare) {
            Icon(Icons.Compare, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(4.dp))
            Text(t("clean_compare"), style = SunType.CaptionBold)
          }
        }
      }
      Text(t("clean_swap_hint"), style = SunType.Caption, color = tk.ink2)
      if (allTrashed) {
        Row(
          Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(tk.marker.copy(alpha = 0.16f))
            .border(Sun.Hairline, tk.marker, RoundedCornerShape(8.dp))
            .padding(horizontal = Sun.S12, vertical = Sun.S8),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          Icon(Icons.Warning, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.IconSmall))
          Text(t("clean_all_copies_trashed"), style = SunType.CaptionBold, color = tk.ink)
        }
      }
      SunDivider()
      if (viewMode == ResultViewMode.GRID) {
        group.items.chunked(cols).forEach { rowItems ->
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
            rowItems.forEach { item ->
              DuplicateVisualCard(
                item = item,
                inTrash = item.file.id in trashedIds,
                savedKeep = item.file.id in cleanKeepPrefs,
                hidden = blur.hides(item.file),
                diskFile = fileOf(item.file),
                onClick = { onToggleTrash(item.file.id) },
                onPreview = { onPreview(item.file) },
                onShowInFolder = { onShowInFolder(item.file) },
                onToggleAlwaysKeep = { onToggleAlwaysKeep(item.file.id) },
                onProtectFolder = onProtectFolder,
                modifier = Modifier.weight(1f),
              )
            }
            repeat(cols - rowItems.size) { Spacer(Modifier.weight(1f)) }
          }
        }
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
          group.items.forEach { item ->
            DuplicateStackRow(
              item = item,
              inTrash = item.file.id in trashedIds,
              savedKeep = item.file.id in cleanKeepPrefs,
              hidden = blur.hides(item.file),
              diskFile = fileOf(item.file),
              onClick = { onToggleTrash(item.file.id) },
              onPreview = { onPreview(item.file) },
              onShowInFolder = { onShowInFolder(item.file) },
              onToggleAlwaysKeep = { onToggleAlwaysKeep(item.file.id) },
              onProtectFolder = onProtectFolder,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun SimilarPhotosPane(
  groups: List<DuplicateGroup>,
  trashedIds: Set<Long>,
  cleanKeepPrefs: Set<Long>,
  compact: Boolean,
  threshold: Float,
  rescanning: Boolean,
  onThresholdChange: (Float) -> Unit,
  onToggleTrash: (DuplicateGroup, Long) -> Unit,
  onToggleGroup: (DuplicateGroup) -> Unit,
  onToggleAlwaysKeep: (Long) -> Unit,
  onSelectRecommended: () -> Unit,
  onClearSelection: () -> Unit,
  onResetKeepPrefs: () -> Unit,
  onPreview: (DuplicateGroup, IndexedFile) -> Unit,
  onCompare: (DuplicateGroup) -> Unit,
  onShowInFolder: (IndexedFile) -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
  fileOf: (IndexedFile) -> File,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  var viewMode by remember { mutableStateOf(ResultViewMode.GRID) }
  var sliderValue by remember(threshold) { mutableFloatStateOf(threshold.coerceIn(0.80f, 0.99f)) }
  LaunchedEffect(sliderValue) {
    if (abs(sliderValue - threshold) >= 0.004f) {
      delay(180)
      onThresholdChange(sliderValue)
    }
  }
  val pct = (sliderValue * 100f).roundToInt().coerceIn(80, 99)
  val levelLabel = when {
    sliderValue >= 0.94f -> t("clean_similar_level_strict")
    sliderValue >= 0.87f -> t("clean_similar_level_balanced")
    else -> t("clean_similar_level_broad")
  }

  Column(modifier, verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Column(Modifier.weight(1f)) {
        Text(t("clean_bucket_similar"), style = SunType.Heading, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(t("clean_similar_hint"), style = SunType.Caption, color = tk.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
      }
      if (cleanKeepPrefs.isNotEmpty()) {
        SunTextButton(onClick = onResetKeepPrefs) {
          Text(t("clean_reset_prefs", formatCount(cleanKeepPrefs.size)), style = SunType.CaptionBold)
        }
      }
    }
    if (groups.isNotEmpty()) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        if (trashedIds.isNotEmpty()) {
          SunTextButton(onClick = onClearSelection) { Text(t("clean_deselect_all"), style = SunType.Label) }
        } else {
          SunTextButton(onClick = onSelectRecommended) { Text(t("clean_select_duplicates"), style = SunType.Label) }
        }
        Spacer(Modifier.weight(1f))
        ViewModeToggle(mode = viewMode, onChange = { viewMode = it })
      }
    }

    // Live Similarity Tightness Slider card — always visible even when 0 groups match at default 96.5%
    Column(
      Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(tk.paper2)
        .border(Sun.Hairline, tk.line2, RoundedCornerShape(10.dp))
        .padding(horizontal = Sun.S16, vertical = Sun.S12),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        Text(t("clean_similar_tightness"), style = SunType.Label, color = tk.ink, modifier = Modifier.weight(1f))
        Text(
          t("clean_similar_tightness_value", levelLabel, pct.toString(), tn("clean_bucket_groups", groups.size, formatCount(groups.size))),
          style = SunType.CaptionBold,
          color = tk.ink,
          maxLines = 1,
        )
      }
      Slider(
        value = sliderValue,
        onValueChange = { sliderValue = (it * 200f).roundToInt() / 200f },
        onValueChangeFinished = {
          if (abs(sliderValue - threshold) >= 0.004f) onThresholdChange(sliderValue)
        },
        valueRange = 0.80f..0.99f,
        colors = SliderDefaults.colors(
          thumbColor = tk.ink,
          activeTrackColor = tk.marker,
          inactiveTrackColor = tk.line2.copy(alpha = 0.45f),
        ),
      )
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(t("clean_similar_label_broad"), style = SunType.Caption, color = tk.ink2)
        Text(t("clean_similar_label_balanced"), style = SunType.Caption, color = tk.ink2)
        Text(t("clean_similar_label_strict"), style = SunType.Caption, color = tk.ink2)
      }
      if (rescanning) {
        SunProgress(null, Modifier.padding(top = 4.dp), thickness = 4.dp)
      }
    }

    if (groups.isEmpty()) {
      CleanEmptyCard(Icons.Photo, t("clean_similar_empty_title"), t("clean_similar_empty_body"))
    } else {
      val listState = rememberLazyListState()
      Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxSize().padding(end = 12.dp),
          verticalArrangement = Arrangement.spacedBy(Sun.S12),
        ) {
          items(groups, key = { it.id }) { group ->
            SimilarGroupCard(
              group = group,
              trashedIds = trashedIds,
              cleanKeepPrefs = cleanKeepPrefs,
              viewMode = viewMode,
              cols = if (compact) 2 else 3,
              onToggleTrash = { id -> onToggleTrash(group, id) },
              onToggleGroup = { onToggleGroup(group) },
              onToggleAlwaysKeep = onToggleAlwaysKeep,
              onPreview = { file -> onPreview(group, file) },
              onCompare = { onCompare(group) },
              onShowInFolder = onShowInFolder,
              onProtectFolder = onProtectFolder,
              fileOf = fileOf,
            )
          }
        }
        VerticalScrollbar(
          adapter = rememberScrollbarAdapter(listState),
          modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
          style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.50f), hoverColor = tk.ink2),
        )
      }
    }
  }
}

@Composable
private fun SimilarGroupCard(
  group: DuplicateGroup,
  trashedIds: Set<Long>,
  cleanKeepPrefs: Set<Long>,
  viewMode: ResultViewMode,
  cols: Int,
  onToggleTrash: (Long) -> Unit,
  onToggleGroup: () -> Unit,
  onToggleAlwaysKeep: (Long) -> Unit,
  onPreview: (IndexedFile) -> Unit,
  onCompare: () -> Unit,
  onShowInFolder: (IndexedFile) -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
  fileOf: (IndexedFile) -> File,
) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val selectedInGroup = group.items.count { it.file.id in trashedIds }
  val extraCount = group.items.count { !it.keepRecommended && it.keepReason != KeepReason.PROJECT_ASSET }.coerceAtLeast(1)
  val groupState = when {
    selectedInGroup == 0 -> GroupCheckState.UNCHECKED
    selectedInGroup >= extraCount -> GroupCheckState.CHECKED
    else -> GroupCheckState.INDETERMINATE
  }
  SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        GroupPickMark(
          state = groupState,
          onClick = onToggleGroup,
        )
        Text(
          t("clean_similar_group_header", formatCount(group.items.size), group.matchLabel),
          style = SunType.Label,
          color = tk.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        if (group.items.size >= 2) {
          SunOutlinedButton(onClick = onCompare) {
            Icon(Icons.Compare, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(4.dp))
            Text(t("clean_compare"), style = SunType.CaptionBold)
          }
        }
      }
      if (viewMode == ResultViewMode.GRID) {
        group.items.chunked(cols).forEach { rowItems ->
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
            rowItems.forEach { item ->
              DuplicateVisualCard(
                item = item,
                inTrash = item.file.id in trashedIds,
                savedKeep = item.file.id in cleanKeepPrefs,
                hidden = blur.hides(item.file),
                diskFile = fileOf(item.file),
                onClick = { onToggleTrash(item.file.id) },
                onPreview = { onPreview(item.file) },
                onShowInFolder = { onShowInFolder(item.file) },
                onToggleAlwaysKeep = { onToggleAlwaysKeep(item.file.id) },
                onProtectFolder = onProtectFolder,
                modifier = Modifier.weight(1f),
              )
            }
            repeat(cols - rowItems.size) { Spacer(Modifier.weight(1f)) }
          }
        }
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
          group.items.forEach { item ->
            DuplicateStackRow(
              item = item,
              inTrash = item.file.id in trashedIds,
              savedKeep = item.file.id in cleanKeepPrefs,
              hidden = blur.hides(item.file),
              diskFile = fileOf(item.file),
              onClick = { onToggleTrash(item.file.id) },
              onPreview = { onPreview(item.file) },
              onShowInFolder = { onShowInFolder(item.file) },
              onToggleAlwaysKeep = { onToggleAlwaysKeep(item.file.id) },
              onProtectFolder = onProtectFolder,
            )
          }
        }
      }
    }
  }
}

/**
 * Prominent visual card shared by Exact Duplicates & Similar Photos in Grid (default) mode:
 * - 160 dp visual preview box (full-bleed photo/PDF page-1 or rich editorial document/video/audio tile)
 * - Top-left: red Trash badge + 2 dp tk.danger border when marked for Trash; Lock + Project file pill
 *   for locked PROJECT_ASSET copies; Sun-Gold ★ KEEP pill for kept recommended originals.
 * - Top-right: resolution (4032×3024) or size pill.
 * - Clean footer: filename (LocalPreviewBlur-aware), compact folder + size/date, keep-reason pill, Preview & ••• menu.
 */
@Composable
private fun DuplicateVisualCard(
  item: CleanGroupItem,
  inTrash: Boolean,
  savedKeep: Boolean,
  hidden: Boolean,
  diskFile: File,
  onClick: () -> Unit,
  onPreview: () -> Unit,
  onShowInFolder: () -> Unit,
  onToggleAlwaysKeep: () -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val f = item.file
  val isProjectAsset = item.keepReason == KeepReason.PROJECT_ASSET
  val markedTrash = inTrash && !isProjectAsset
  val shape = RoundedCornerShape(12.dp)
  val borderWidth = if (markedTrash || isProjectAsset) Sun.Border else Sun.Hairline
  val borderColor = when {
    markedTrash -> tk.danger
    isProjectAsset -> tk.good
    else -> tk.line2
  }
  val bgColor = when {
    markedTrash -> tk.danger.copy(alpha = 0.08f)
    isProjectAsset -> tk.good.copy(alpha = 0.06f)
    else -> tk.paper
  }
  val ts = if (f.dateMillis > 0L) f.dateMillis else f.modifiedMillis
  val dateText = remember(ts) { if (ts > 0L) PreviewFacts.date(ts) else "" }
  val folder = remember(f.id, hidden) { if (hidden) "" else compactParentLabel(diskFile) }
  val onDangerInk = contrastInk(tk.danger)
  val onGoodInk = contrastInk(tk.good)
  var menuOpen by remember(f.id) { mutableStateOf(false) }

  val clickMod = if (isProjectAsset) {
    Modifier
  } else {
    Modifier.sunHover(shape).pointerHoverIcon(PointerIcon.Hand).clickable(role = Role.Checkbox, onClick = onClick)
  }

  Column(
    modifier.clip(shape).background(bgColor).border(borderWidth, borderColor, shape)
      .cleanRightClick(f.id) { menuOpen = true }
      .then(clickMod)
      .padding(6.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Box(
      Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(8.dp)).background(tk.paper2),
      contentAlignment = Alignment.Center,
    ) {
      CleanFileThumb(
        file = f,
        diskFile = diskFile,
        hidden = hidden,
        side = 360,
        cardVisual = true,
        modifier = Modifier.fillMaxSize(),
      )
      Row(
        Modifier.align(Alignment.TopStart).fillMaxWidth().padding(8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        when {
          isProjectAsset -> Row(
            Modifier.clip(CircleShape).background(tk.good).padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Icon(Icons.Lock, contentDescription = null, tint = onGoodInk, modifier = Modifier.size(13.dp))
            Text(t("clean_reason_project_asset"), style = SunType.CaptionBold, color = onGoodInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
          markedTrash -> Row(
            Modifier.clip(CircleShape).background(tk.danger).padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Icon(Icons.Delete, contentDescription = null, tint = onDangerInk, modifier = Modifier.size(13.dp))
            Text(t("clean_badge_trash"), style = SunType.CaptionBold, color = onDangerInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
          item.keepRecommended -> Box(
            Modifier.clip(CircleShape).background(tk.marker).padding(horizontal = 9.dp, vertical = 3.dp),
          ) {
            Text("★ ${t("clean_keep")}", style = SunType.CaptionBold, color = tk.onMarker, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
          else -> Box(
            Modifier.clip(CircleShape).background(tk.paper.copy(alpha = 0.94f)).border(Sun.Hairline, tk.good, CircleShape)
              .padding(horizontal = 8.dp, vertical = 3.dp),
          ) {
            Text(t("clean_keep"), style = SunType.CaptionBold, color = tk.good, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }
        Spacer(Modifier.width(6.dp))
        val w = f.width
        val h = f.height
        val metricText = if (w != null && h != null && w > 0 && h > 0) "${w}×${h}" else formatBytes(f.sizeBytes)
        Box(
          Modifier.clip(CircleShape).background(tk.paper.copy(alpha = 0.92f)).border(Sun.Hairline, tk.line2, CircleShape)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        ) {
          Text(metricText, style = SunType.CaptionBold, color = tk.ink, maxLines = 1)
        }
      }
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S4)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            if (hidden) t("hidden_tile") else f.name,
            style = SunType.Label,
            color = tk.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            listOfNotNull(folder.takeIf { it.isNotBlank() }, formatBytes(f.sizeBytes), dateText.takeIf { it.isNotEmpty() }).joinToString(" · "),
            style = SunType.Caption,
            color = tk.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        SunIconButton(Icons.Visibility, t("clean_preview"), onPreview)
        CleanItemMenuButton(
          expanded = menuOpen,
          onExpandedChange = { menuOpen = it },
          savedKeep = savedKeep,
          canProtectFolder = !hidden && diskFile.parentFile != null,
          onPreview = onPreview,
          onShowInFolder = onShowInFolder,
          onToggleAlwaysKeep = onToggleAlwaysKeep,
          onProtectFolder = { diskFile.parentFile?.toPath()?.let(onProtectFolder) },
        )
      }
      val showReasonPill = !markedTrash && item.keepReason != null && !isProjectAsset
      val simText = if (!item.keepRecommended && item.similarity != null && item.similarity < 0.999f) {
        "${(item.similarity * 100f).roundToInt()}%"
      } else {
        null
      }
      Row(
        Modifier.fillMaxWidth().heightIn(min = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        if (showReasonPill) {
          Box(
            Modifier.clip(CircleShape).background(tk.good.copy(alpha = 0.12f)).border(Sun.Hairline, tk.good.copy(alpha = 0.75f), CircleShape)
              .padding(horizontal = 8.dp, vertical = 2.dp),
          ) {
            Text(keepReasonLabel(item.keepReason), style = SunType.CaptionBold, color = tk.good, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }
        if (savedKeep) {
          Badge(t("clean_saved_badge"))
        }
        if (simText != null) {
          Badge(simText)
        }
      }
    }
  }
}

/**
 * Full-width stacked row for Exact Duplicates & Similar Photos in List (Stack) mode.
 * Shares the exact same crisp 2 dp tk.danger red selection border, locked PROJECT_ASSET guard,
 * and Sun-Gold ★ KEEP badge language as [DuplicateVisualCard].
 */
@Composable
private fun DuplicateStackRow(
  item: CleanGroupItem,
  inTrash: Boolean,
  savedKeep: Boolean,
  hidden: Boolean,
  diskFile: File,
  onClick: () -> Unit,
  onPreview: () -> Unit,
  onShowInFolder: () -> Unit,
  onToggleAlwaysKeep: () -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
) {
  val tk = LocalSunlight.current
  val f = item.file
  val isProjectAsset = item.keepReason == KeepReason.PROJECT_ASSET
  val markedTrash = inTrash && !isProjectAsset
  val path = remember(f.id, hidden) {
    if (hidden) t("hidden_tile")
    else compactDisplayPath(diskFile.absolutePath, keepSegments = 2)
  }
  val ts = if (f.dateMillis > 0L) f.dateMillis else f.modifiedMillis
  val dateText = remember(ts) { if (ts > 0L) PreviewFacts.date(ts) else "" }
  val rowShape = RoundedCornerShape(10.dp)
  val rowBg = when {
    markedTrash -> tk.danger.copy(alpha = 0.08f)
    isProjectAsset -> tk.good.copy(alpha = 0.08f)
    else -> tk.paper
  }
  val rowBorderWidth = if (markedTrash || isProjectAsset) Sun.Border else Sun.Hairline
  val rowBorderColor = when {
    markedTrash -> tk.danger
    isProjectAsset -> tk.good
    else -> tk.line2
  }
  var menuOpen by remember(f.id) { mutableStateOf(false) }

  val clickMod = if (isProjectAsset) {
    Modifier
  } else {
    Modifier.sunHover(rowShape).pointerHoverIcon(PointerIcon.Hand).clickable(role = Role.Checkbox, onClick = onClick)
  }

  Row(
    Modifier.fillMaxWidth().clip(rowShape).background(rowBg).border(rowBorderWidth, rowBorderColor, rowShape)
      .cleanRightClick(f.id) { menuOpen = true }
      .then(clickMod)
      .padding(horizontal = Sun.S12, vertical = Sun.S8),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(Sun.S12),
  ) {
    if (isProjectAsset) {
      Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
        Icon(Icons.Lock, contentDescription = t("clean_reason_project_asset"), tint = tk.good, modifier = Modifier.size(18.dp))
      }
    } else {
      CleanTrashMark(selected = markedTrash)
    }
    Box(
      Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(tk.paper2)
        .border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp)),
      contentAlignment = Alignment.Center,
    ) {
      CleanFileThumb(file = f, diskFile = diskFile, hidden = hidden, side = 128, modifier = Modifier.fillMaxSize())
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(path, style = SunType.Body, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
      val detail = buildString {
        val w = f.width
        val h = f.height
        if (w != null && h != null && w > 0 && h > 0) append("${w}×${h}")
        if (dateText.isNotEmpty()) {
          if (isNotEmpty()) append(" · ")
          append(dateText)
        }
        if (!markedTrash && item.keepReason != null) {
          if (isNotEmpty()) append(" · ")
          append(keepReasonLabel(item.keepReason))
        }
      }
      if (detail.isNotEmpty()) {
        Text(detail, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
    if (savedKeep) {
      Badge(t("clean_saved_badge"))
    }
    Text(formatBytes(f.sizeBytes), style = SunType.Caption, color = tk.ink2, maxLines = 1)
    SunIconButton(Icons.Visibility, t("clean_preview"), onPreview)
    CleanItemMenuButton(
      expanded = menuOpen,
      onExpandedChange = { menuOpen = it },
      savedKeep = savedKeep,
      canProtectFolder = !hidden && diskFile.parentFile != null,
      onPreview = onPreview,
      onShowInFolder = onShowInFolder,
      onToggleAlwaysKeep = onToggleAlwaysKeep,
      onProtectFolder = { diskFile.parentFile?.toPath()?.let(onProtectFolder) },
    )
    when {
      isProjectAsset -> {
        val onGoodInk = contrastInk(tk.good)
        Row(
          Modifier.clip(CircleShape).background(tk.good).padding(horizontal = 10.dp, vertical = 4.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Icon(Icons.Lock, contentDescription = null, tint = onGoodInk, modifier = Modifier.size(13.dp))
          Text(t("clean_reason_project_asset"), style = SunType.CaptionBold, color = onGoodInk, maxLines = 1)
        }
      }
      markedTrash -> StatusPill(
        text = t("clean_badge_trash_dup"),
        danger = true,
        onClick = onClick,
      )
      item.keepRecommended -> Box(
        Modifier.clip(CircleShape).background(tk.marker)
          .pointerHoverIcon(PointerIcon.Hand)
          .clickable(role = Role.Button, onClick = onClick)
          .padding(horizontal = 10.dp, vertical = 4.dp),
      ) {
        Text("★ ${t("clean_keep")}", style = SunType.CaptionBold, color = tk.onMarker, maxLines = 1)
      }
      else -> StatusPill(
        text = t("clean_keep"),
        danger = false,
        onClick = onClick,
      )
    }
  }
}

@Composable
private fun OldScreenshotsPane(
  files: List<IndexedFile>,
  ageFilter: ScreenshotAgeFilter,
  onAgeFilterChange: (ScreenshotAgeFilter) -> Unit,
  selectedIds: Set<Long>,
  cleanKeepPrefs: Set<Long>,
  onToggle: (Long) -> Unit,
  onToggleAlwaysKeep: (Long) -> Unit,
  onSelectAll: () -> Unit,
  onClearSelection: () -> Unit,
  onPreview: (IndexedFile) -> Unit,
  onShowInFolder: (IndexedFile) -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
  fileOf: (IndexedFile) -> File,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  var viewMode by remember { mutableStateOf(ResultViewMode.GRID) }
  Column(modifier, verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Text(t("clean_bucket_screenshots"), style = SunType.Heading, color = tk.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
      if (files.isNotEmpty()) {
        if (selectedIds.isNotEmpty()) {
          SunTextButton(onClick = onClearSelection) { Text(t("clean_deselect_all"), style = SunType.Label) }
        } else {
          SunTextButton(onClick = onSelectAll) { Text(t("select_all"), style = SunType.Label) }
        }
      }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        FilterChip(t("clean_age_30d"), null, ageFilter == ScreenshotAgeFilter.DAYS_30, { onAgeFilterChange(ScreenshotAgeFilter.DAYS_30) })
        FilterChip(t("clean_age_90d"), null, ageFilter == ScreenshotAgeFilter.DAYS_90, { onAgeFilterChange(ScreenshotAgeFilter.DAYS_90) })
        FilterChip(t("clean_age_all"), null, ageFilter == ScreenshotAgeFilter.ALL, { onAgeFilterChange(ScreenshotAgeFilter.ALL) })
      }
      ViewModeToggle(mode = viewMode, onChange = { viewMode = it })
    }
    if (files.isEmpty()) {
      CleanEmptyCard(Icons.Phone, t("clean_screenshots_empty_title"), t("clean_screenshots_empty_body"))
    } else if (viewMode == ResultViewMode.GRID) {
      val gridState = rememberLazyGridState()
      Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyVerticalGrid(
          columns = GridCells.Adaptive(minSize = 210.dp),
          state = gridState,
          modifier = Modifier.fillMaxSize().padding(end = 12.dp),
          horizontalArrangement = Arrangement.spacedBy(Sun.S12),
          verticalArrangement = Arrangement.spacedBy(Sun.S12),
        ) {
          gridItems(files, key = { it.id }) { file ->
            ScreenshotGridCard(
              file = file,
              diskFile = fileOf(file),
              selected = file.id in selectedIds,
              savedKeep = file.id in cleanKeepPrefs,
              onToggle = { onToggle(file.id) },
              onToggleAlwaysKeep = { onToggleAlwaysKeep(file.id) },
              onPreview = { onPreview(file) },
              onShowInFolder = { onShowInFolder(file) },
              onProtectFolder = onProtectFolder,
            )
          }
        }
        VerticalScrollbar(
          adapter = rememberScrollbarAdapter(gridState),
          modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
          style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.50f), hoverColor = tk.ink2),
        )
      }
    } else {
      val listState = rememberLazyListState()
      Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxSize().padding(end = 12.dp),
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          items(files, key = { it.id }) { file ->
            SelectableCleanFileRow(
              file = file,
              diskFile = fileOf(file),
              selected = file.id in selectedIds,
              savedKeep = file.id in cleanKeepPrefs,
              onToggle = { onToggle(file.id) },
              onToggleAlwaysKeep = { onToggleAlwaysKeep(file.id) },
              onPreview = { onPreview(file) },
              onShowInFolder = { onShowInFolder(file) },
              onProtectFolder = onProtectFolder,
            )
          }
        }
        VerticalScrollbar(
          adapter = rememberScrollbarAdapter(listState),
          modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
          style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.50f), hoverColor = tk.ink2),
        )
      }
    }
  }
}

@Composable
private fun ScreenshotGridCard(
  file: IndexedFile,
  diskFile: File,
  selected: Boolean,
  savedKeep: Boolean,
  onToggle: () -> Unit,
  onToggleAlwaysKeep: () -> Unit,
  onPreview: () -> Unit,
  onShowInFolder: () -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(file)
  // Concentric radii matching Main Screen's ResultRows photo tiles: 12 dp outer - 5 dp inner padding = 7 dp inner thumb.
  val outerShape = RoundedCornerShape(12.dp)
  val thumbShape = RoundedCornerShape(7.dp)
  val ts = if (file.dateMillis > 0L) file.dateMillis else file.modifiedMillis
  val dateText = remember(ts) { if (ts > 0L) PreviewFacts.date(ts) else "" }
  var menuOpen by remember(file.id) { mutableStateOf(false) }

  Column(
    Modifier.fillMaxWidth()
      .background(if (selected) tk.danger.copy(alpha = 0.08f) else tk.paper2, outerShape)
      .border(if (selected) Sun.Border else Sun.Hairline, if (selected) tk.danger else tk.line2, outerShape)
      .clip(outerShape)
      .cleanRightClick(file.id) { menuOpen = true }
      .sunHover(outerShape).pointerHoverIcon(PointerIcon.Hand)
      .clickable(role = Role.Checkbox, onClick = onToggle)
      .padding(5.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Box(
      Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(thumbShape).background(tk.paper),
      contentAlignment = Alignment.Center,
    ) {
      CleanFileThumb(file = file, diskFile = diskFile, hidden = hidden, side = 360, cardVisual = true, modifier = Modifier.fillMaxSize())
      Box(Modifier.align(Alignment.TopStart).padding(6.dp)) {
        CleanTrashMark(selected = selected)
      }
      Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) {
        Badge(formatBytes(file.sizeBytes), marker = selected)
      }
    }
    Row(
      Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(Sun.S4),
    ) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(if (hidden) t("hidden_tile") else file.name, style = SunType.Label, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
          if (savedKeep) Badge(t("clean_saved_badge"))
        }
        if (dateText.isNotEmpty()) {
          Text(dateText, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
      SunIconButton(Icons.Visibility, t("clean_preview"), onPreview)
      CleanItemMenuButton(
        expanded = menuOpen,
        onExpandedChange = { menuOpen = it },
        savedKeep = savedKeep,
        canProtectFolder = !hidden && diskFile.parentFile != null,
        onPreview = onPreview,
        onShowInFolder = onShowInFolder,
        onToggleAlwaysKeep = onToggleAlwaysKeep,
        onProtectFolder = { diskFile.parentFile?.toPath()?.let(onProtectFolder) },
      )
    }
  }
}

@Composable
private fun LargeFilesPane(
  files: List<IndexedFile>,
  threshold: LargeFileThreshold,
  onThresholdChange: (LargeFileThreshold) -> Unit,
  selectedIds: Set<Long>,
  cleanKeepPrefs: Set<Long>,
  onToggle: (Long) -> Unit,
  onToggleAlwaysKeep: (Long) -> Unit,
  onSelectAll: () -> Unit,
  onClearSelection: () -> Unit,
  onPreview: (IndexedFile) -> Unit,
  onShowInFolder: (IndexedFile) -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
  fileOf: (IndexedFile) -> File,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  var viewMode by remember { mutableStateOf(ResultViewMode.GRID) }
  Column(modifier, verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Text(t("clean_bucket_large"), style = SunType.Heading, color = tk.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
      if (files.isNotEmpty()) {
        if (selectedIds.isNotEmpty()) {
          SunTextButton(onClick = onClearSelection) { Text(t("clean_deselect_all"), style = SunType.Label) }
        } else {
          SunTextButton(onClick = onSelectAll) { Text(t("select_all"), style = SunType.Label) }
        }
      }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        LargeFileThreshold.entries.forEach { th ->
          FilterChip(t(th.labelKey), null, threshold == th, { onThresholdChange(th) })
        }
      }
      ViewModeToggle(mode = viewMode, onChange = { viewMode = it })
    }
    if (files.isEmpty()) {
      CleanEmptyCard(Icons.Storage, t("clean_large_empty_title"), t("clean_large_empty_body"))
    } else if (viewMode == ResultViewMode.GRID) {
      val gridState = rememberLazyGridState()
      Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyVerticalGrid(
          columns = GridCells.Adaptive(minSize = 220.dp),
          state = gridState,
          modifier = Modifier.fillMaxSize().padding(end = 12.dp),
          horizontalArrangement = Arrangement.spacedBy(Sun.S12),
          verticalArrangement = Arrangement.spacedBy(Sun.S12),
        ) {
          gridItems(files, key = { it.id }) { file ->
            LargeFileGridCard(
              file = file,
              diskFile = fileOf(file),
              selected = file.id in selectedIds,
              savedKeep = file.id in cleanKeepPrefs,
              onToggle = { onToggle(file.id) },
              onToggleAlwaysKeep = { onToggleAlwaysKeep(file.id) },
              onPreview = { onPreview(file) },
              onShowInFolder = { onShowInFolder(file) },
              onProtectFolder = onProtectFolder,
            )
          }
        }
        VerticalScrollbar(
          adapter = rememberScrollbarAdapter(gridState),
          modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
          style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.50f), hoverColor = tk.ink2),
        )
      }
    } else {
      val listState = rememberLazyListState()
      Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxSize().padding(end = 12.dp),
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          items(files, key = { it.id }) { file ->
            SelectableCleanFileRow(
              file = file,
              diskFile = fileOf(file),
              selected = file.id in selectedIds,
              savedKeep = file.id in cleanKeepPrefs,
              onToggle = { onToggle(file.id) },
              onToggleAlwaysKeep = { onToggleAlwaysKeep(file.id) },
              onPreview = { onPreview(file) },
              onShowInFolder = { onShowInFolder(file) },
              onProtectFolder = onProtectFolder,
            )
          }
        }
        VerticalScrollbar(
          adapter = rememberScrollbarAdapter(listState),
          modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
          style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.50f), hoverColor = tk.ink2),
        )
      }
    }
  }
}

@Composable
private fun LargeFileGridCard(
  file: IndexedFile,
  diskFile: File,
  selected: Boolean,
  savedKeep: Boolean,
  onToggle: () -> Unit,
  onToggleAlwaysKeep: () -> Unit,
  onPreview: () -> Unit,
  onShowInFolder: () -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(file)
  val outerShape = RoundedCornerShape(12.dp)
  val thumbShape = RoundedCornerShape(7.dp)
  val folder = remember(file.id, hidden) { if (hidden) "" else compactParentLabel(diskFile) }
  val ts = if (file.dateMillis > 0L) file.dateMillis else file.modifiedMillis
  val dateText = remember(ts) { if (ts > 0L) PreviewFacts.date(ts) else "" }
  val onDangerInk = contrastInk(tk.danger)
  var menuOpen by remember(file.id) { mutableStateOf(false) }

  Column(
    Modifier.fillMaxWidth()
      .background(if (selected) tk.danger.copy(alpha = 0.08f) else tk.paper2, outerShape)
      .border(if (selected) Sun.Border else Sun.Hairline, if (selected) tk.danger else tk.line2, outerShape)
      .clip(outerShape)
      .cleanRightClick(file.id) { menuOpen = true }
      .sunHover(outerShape).pointerHoverIcon(PointerIcon.Hand)
      .clickable(role = Role.Checkbox, onClick = onToggle)
      .padding(6.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Box(
      Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(thumbShape).background(tk.paper),
      contentAlignment = Alignment.Center,
    ) {
      CleanFileThumb(file = file, diskFile = diskFile, hidden = hidden, side = 360, cardVisual = true, modifier = Modifier.fillMaxSize())
      Box(Modifier.align(Alignment.TopStart).padding(8.dp)) {
        CleanTrashMark(selected = selected)
      }
      Box(
        Modifier.align(Alignment.TopEnd).padding(8.dp)
          .clip(CircleShape)
          .background(if (selected) tk.danger else tk.paper.copy(alpha = 0.92f))
          .border(Sun.Hairline, if (selected) tk.danger else tk.line2, CircleShape)
          .padding(horizontal = 8.dp, vertical = 3.dp),
      ) {
        Text(
          formatBytes(file.sizeBytes),
          style = SunType.CaptionBold,
          color = if (selected) onDangerInk else tk.ink,
          maxLines = 1,
        )
      }
    }
    Row(
      Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(Sun.S4),
    ) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            if (hidden) t("hidden_tile") else file.name,
            style = SunType.Label,
            color = tk.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
          )
          if (savedKeep) Badge(t("clean_saved_badge"))
        }
        val subtitle = listOfNotNull(folder.takeIf { it.isNotBlank() }, dateText.takeIf { it.isNotEmpty() }).joinToString(" · ")
        if (subtitle.isNotEmpty()) {
          Text(subtitle, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
      SunIconButton(Icons.Visibility, t("clean_preview"), onPreview)
      CleanItemMenuButton(
        expanded = menuOpen,
        onExpandedChange = { menuOpen = it },
        savedKeep = savedKeep,
        canProtectFolder = !hidden && diskFile.parentFile != null,
        onPreview = onPreview,
        onShowInFolder = onShowInFolder,
        onToggleAlwaysKeep = onToggleAlwaysKeep,
        onProtectFolder = { diskFile.parentFile?.toPath()?.let(onProtectFolder) },
      )
    }
  }
}

/** Returns crisp WCAG-AA/AAA ink over any filled semantic badge in both Light & Dark themes. */
private fun contrastInk(bg: Color): Color =
  if (bg.luminance() > 0.42f) Color(0xFF14120F) else Color.White

/** Crisp red Trash selection check badge shared across Grid cards & Stack rows. */
@Composable
private fun CleanTrashMark(selected: Boolean, modifier: Modifier = Modifier) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(6.dp)
  val checkInk = contrastInk(tk.danger)
  Box(
    modifier.size(22.dp).clip(shape)
      .background(if (selected) tk.danger else tk.paper.copy(alpha = 0.94f))
      .border(Sun.Border, if (selected) tk.danger else tk.line, shape),
    contentAlignment = Alignment.Center,
  ) {
    if (selected) {
      Icon(Icons.Check, contentDescription = null, tint = checkInk, modifier = Modifier.size(15.dp))
    }
  }
}

@Composable
private fun SelectableCleanFileRow(
  file: IndexedFile,
  diskFile: File,
  selected: Boolean,
  savedKeep: Boolean,
  onToggle: () -> Unit,
  onToggleAlwaysKeep: () -> Unit,
  onPreview: () -> Unit,
  onShowInFolder: () -> Unit,
  onProtectFolder: (java.nio.file.Path) -> Unit,
) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(file)
  val shape = RoundedCornerShape(10.dp)
  val folder = remember(file.id, hidden) { if (hidden) "" else compactDisplayPath(diskFile.parent.orEmpty(), keepSegments = 2) }
  val ts = if (file.dateMillis > 0L) file.dateMillis else file.modifiedMillis
  val dateText = remember(ts) { if (ts > 0L) PreviewFacts.date(ts) else "" }
  var menuOpen by remember(file.id) { mutableStateOf(false) }

  Row(
    Modifier.fillMaxWidth().clip(shape)
      .background(if (selected) tk.danger.copy(alpha = 0.08f) else tk.paper2)
      .border(if (selected) Sun.Border else Sun.Hairline, if (selected) tk.danger else tk.line2, shape)
      .cleanRightClick(file.id) { menuOpen = true }
      .sunHover(shape).pointerHoverIcon(PointerIcon.Hand)
      .clickable(role = Role.Checkbox, onClick = onToggle)
      .padding(horizontal = Sun.S12, vertical = Sun.S8),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(Sun.S12),
  ) {
    CleanTrashMark(selected = selected)
    Box(
      Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(tk.paper).border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp)),
      contentAlignment = Alignment.Center,
    ) {
      CleanFileThumb(file = file, diskFile = diskFile, hidden = hidden, side = 128, modifier = Modifier.fillMaxSize())
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(if (hidden) t("hidden_tile") else file.name, style = SunType.Label, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Text(
        listOfNotNull(folder.takeIf { it.isNotBlank() }, dateText.takeIf { it.isNotBlank() }).joinToString(" · "),
        style = SunType.Caption,
        color = tk.ink2,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    if (savedKeep) {
      Badge(t("clean_saved_badge"))
    }
    Badge(formatBytes(file.sizeBytes), marker = selected)
    SunIconButton(Icons.Visibility, t("clean_preview"), onPreview)
    CleanItemMenuButton(
      expanded = menuOpen,
      onExpandedChange = { menuOpen = it },
      savedKeep = savedKeep,
      canProtectFolder = !hidden && diskFile.parentFile != null,
      onPreview = onPreview,
      onShowInFolder = onShowInFolder,
      onToggleAlwaysKeep = onToggleAlwaysKeep,
      onProtectFolder = { diskFile.parentFile?.toPath()?.let(onProtectFolder) },
    )
  }
}

/** Tri-state group-header checkbox (`✓`, `—`, `□`) with >= 36 dp click target and explicit a11y label. */
@Composable
private fun GroupPickMark(state: GroupCheckState, onClick: () -> Unit) {
  val tk = LocalSunlight.current
  val filled = state != GroupCheckState.UNCHECKED
  val desc = if (filled) t("clean_group_deselect") else t("clean_group_select")
  Box(
    Modifier.sizeIn(minWidth = 36.dp, minHeight = 36.dp).clip(RoundedCornerShape(8.dp))
      .pointerHoverIcon(PointerIcon.Hand)
      .clickable(role = Role.Checkbox, onClick = onClick)
      .semantics { contentDescription = desc },
    contentAlignment = Alignment.Center,
  ) {
    Box(
      Modifier.size(22.dp).clip(RoundedCornerShape(5.dp))
        .background(if (filled) tk.marker else tk.paper)
        .border(Sun.Border, if (filled) tk.onMarker else tk.line, RoundedCornerShape(5.dp)),
      contentAlignment = Alignment.Center,
    ) {
      when (state) {
        GroupCheckState.CHECKED -> Icon(Icons.Check, contentDescription = null, tint = tk.onMarker, modifier = Modifier.size(16.dp))
        GroupCheckState.INDETERMINATE -> Box(Modifier.width(10.dp).height(2.5.dp).clip(CircleShape).background(tk.onMarker))
        GroupCheckState.UNCHECKED -> Unit
      }
    }
  }
}

@Composable
private fun ProtectedFoldersDialog(
  folders: List<String>,
  onAddFolder: () -> Unit,
  onRemoveFolder: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  val tk = LocalSunlight.current
  val scheme = MaterialTheme.colorScheme
  val title = t("clean_protected_title")
  AlertDialog(
    onDismissRequest = onDismiss,
    modifier = Modifier.sunBorder(MaterialTheme.shapes.medium, scheme.outline).semantics { paneTitle = title },
    shape = MaterialTheme.shapes.medium,
    containerColor = scheme.background,
    titleContentColor = scheme.onBackground,
    textContentColor = scheme.onBackground,
    tonalElevation = 0.dp,
    title = {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        Icon(Icons.Shield, contentDescription = null, tint = tk.good, modifier = Modifier.size(Sun.Icon))
        Text(title, style = SunType.Heading, modifier = Modifier.a11yHeading())
      }
    },
    text = {
      Column(Modifier.width(460.dp), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
        Text(t("clean_protected_subtitle"), style = SunType.Body, color = tk.ink2)
        if (folders.isEmpty()) {
          Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(tk.paper2)
              .border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp)).padding(Sun.S12),
          ) {
            Text(t("clean_protected_empty"), style = SunType.Caption, color = tk.ink2)
          }
        } else {
          val scrollState = rememberScrollState()
          Box(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
            Column(
              Modifier.fillMaxWidth().verticalScroll(scrollState).padding(end = 12.dp),
              verticalArrangement = Arrangement.spacedBy(Sun.S8),
            ) {
              folders.forEach { folder ->
                Row(
                  Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(tk.paper2)
                    .border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp))
                    .padding(horizontal = Sun.S12, vertical = Sun.S8),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(Sun.S8),
                ) {
                  Icon(Icons.Folder, contentDescription = null, tint = tk.good, modifier = Modifier.size(Sun.IconSmall))
                  Text(
                    compactDisplayPath(folder, keepSegments = 3),
                    style = SunType.Body,
                    color = tk.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                  )
                  SunIconButton(Icons.Close, t("clean_protected_remove"), { onRemoveFolder(folder) })
                }
              }
            }
            VerticalScrollbar(
              adapter = rememberScrollbarAdapter(scrollState),
              modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
              style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.50f), hoverColor = tk.ink2),
            )
          }
        }
        SunOutlinedButton(onClick = onAddFolder) {
          Icon(Icons.Add, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(t("clean_protected_add"), style = SunType.Label)
        }
      }
    },
    confirmButton = {
      Button(
        onClick = onDismiss,
        modifier = Modifier.heightIn(min = Sun.Target),
        shape = MaterialTheme.shapes.small,
        colors = ButtonDefaults.buttonColors(containerColor = tk.action, contentColor = tk.onAction),
      ) {
        Text(t("action_done"), style = SunType.Label)
      }
    },
  )
}

@Composable
private fun StatusPill(text: String, danger: Boolean, onClick: () -> Unit) {
  val tk = LocalSunlight.current
  val fg = if (danger) tk.danger else tk.good
  val bg = fg.copy(alpha = 0.12f)
  Box(
    Modifier.clip(CircleShape).background(bg).border(Sun.Hairline, fg, CircleShape)
      .pointerHoverIcon(PointerIcon.Hand)
      .clickable(role = Role.Button, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 4.dp),
  ) {
    Text(text, style = SunType.CaptionBold, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
  }
}

@Composable
private fun CleanEmptyCard(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String) {
  val tk = LocalSunlight.current
  SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth()) {
    Column(
      Modifier.fillMaxWidth().padding(Sun.S24),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(Sun.S8),
    ) {
      Icon(icon, contentDescription = null, tint = tk.good, modifier = Modifier.size(32.dp))
      Text(title, style = SunType.Heading, color = tk.ink)
      Text(body, style = SunType.Body, color = tk.ink2)
    }
  }
}

@Composable
private fun CleanFallbackPreviewOverlay(
  file: IndexedFile,
  diskFile: File,
  position: Int,
  total: Int,
  onShowInFolder: () -> Unit,
  onClose: () -> Unit,
) {
  val tk = LocalSunlight.current
  val hidden = LocalPreviewBlur.current.hides(file)
  val shape = RoundedCornerShape(14.dp)
  BoxWithConstraints(
    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f))
      .pointerInput(Unit) { detectTapGestures { onClose() } },
    contentAlignment = Alignment.Center,
  ) {
    val w = (maxWidth - 64.dp).coerceIn(320.dp, 880.dp)
    val h = (maxHeight - 64.dp).coerceIn(300.dp, 680.dp)
    Column(
      Modifier.size(w, h).clip(shape).background(tk.paper).border(Sun.Border, tk.line, shape)
        .pointerInput(Unit) { detectTapGestures { } }
        .semantics { contentDescription = t("quicklook_label") }
        .padding(Sun.S16),
      verticalArrangement = Arrangement.spacedBy(Sun.S12),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
        Text(
          if (hidden) t("hidden_label") else file.name,
          style = SunType.Heading,
          color = tk.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Text("$position / $total", style = SunType.Caption, color = tk.ink2)
        SunIconButton(Icons.Close, t("action_close"), onClose)
      }
      Box(
        Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(tk.paper2)
          .border(Sun.Hairline, tk.line2, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center,
      ) {
        CleanFileThumb(
          file = file,
          diskFile = diskFile,
          hidden = hidden,
          side = 900,
          contentScale = ContentScale.Fit,
          modifier = Modifier.fillMaxSize().padding(Sun.S8),
        )
      }
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
        Text(
          if (hidden) t("hidden_label") else compactDisplayPath(diskFile.absolutePath, keepSegments = 3),
          style = SunType.Caption,
          color = tk.ink2,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        SunOutlinedButton(onClick = onShowInFolder) {
          Text(t("action_show_folder"), style = SunType.Label)
        }
      }
    }
  }
}

@Composable
internal fun CleanFileThumb(
  file: IndexedFile,
  diskFile: File,
  hidden: Boolean,
  side: Int,
  modifier: Modifier = Modifier,
  contentScale: ContentScale = ContentScale.Crop,
  cardVisual: Boolean = false,
) {
  val tk = LocalSunlight.current
  val isPhoto = file.kind == FileKind.IMAGE || file.kind == FileKind.SCREENSHOT
  when {
    isPhoto && hidden -> PrivateImage(
      row = file,
      file = diskFile,
      side = side,
      modifier = modifier,
      contentScale = contentScale,
      contentDescription = t("hidden_label"),
      placeholder = { ThumbPlaceholder(Icons.Photo, if (cardVisual) 32.dp else 20.dp) },
    )
    isPhoto -> {
      val thumb = rememberThumb(diskFile, side, modifiedMillis = file.modifiedMillis)
      val bmp = thumb.bitmap
      if (bmp != null) {
        Image(bmp, contentDescription = file.name, modifier = modifier, contentScale = contentScale)
      } else if (cardVisual) {
        CleanEditorialKindTile(file = file, hidden = false, modifier = modifier)
      } else {
        Box(modifier, contentAlignment = Alignment.Center) {
          Icon(Icons.Photo, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(20.dp))
        }
      }
    }
    file.kind == FileKind.PDF && cardVisual && !hidden -> {
      var pdfBmp by remember(diskFile.absolutePath, file.modifiedMillis, side) {
        mutableStateOf<ImageBitmap?>(PdfThumbs.peek(diskFile, 1, side = side.coerceAtMost(360), modifiedMillis = file.modifiedMillis))
      }
      LaunchedEffect(diskFile.absolutePath, file.modifiedMillis, side) {
        if (pdfBmp == null && diskFile.isFile && diskFile.length() > 0L) {
          pdfBmp = PdfThumbs.loadSuspend(diskFile, 1, side = side.coerceAtMost(360), modifiedMillis = file.modifiedMillis)
        }
      }
      val rendered = pdfBmp
      if (rendered != null) {
        Image(rendered, contentDescription = file.name, modifier = modifier.background(Color.White), contentScale = ContentScale.Crop)
      } else {
        CleanEditorialKindTile(file = file, hidden = false, modifier = modifier)
      }
    }
    cardVisual -> CleanEditorialKindTile(file = file, hidden = hidden, modifier = modifier)
    else -> Box(modifier, contentAlignment = Alignment.Center) {
      Icon(kindIcon(file.kind), contentDescription = null, tint = tk.ink2, modifier = Modifier.size(20.dp))
    }
  }
}

/**
 * Rich, non-hollow editorial visual surface for PDFs, Documents, Videos, Audio, and Archives
 * inside prominent Clean Grid cards so every file type looks unmistakable at a glance.
 */
@Composable
private fun CleanEditorialKindTile(file: IndexedFile, hidden: Boolean, modifier: Modifier = Modifier) {
  val tk = LocalSunlight.current
  val ext = remember(file.name, hidden) {
    if (hidden) "" else file.name.substringAfterLast('.', "").uppercase().take(5)
  }
  val accent = when (file.kind) {
    FileKind.PDF -> tk.danger
    FileKind.VIDEO -> tk.marker
    FileKind.AUDIO -> tk.good
    else -> tk.ink2
  }
  val surfaceTint = when (file.kind) {
    FileKind.PDF -> tk.danger.copy(alpha = 0.08f)
    FileKind.VIDEO -> tk.ink.copy(alpha = 0.09f)
    FileKind.AUDIO -> tk.good.copy(alpha = 0.09f)
    else -> tk.paper2
  }
  val emblemBg = if (file.kind == FileKind.VIDEO) tk.marker else tk.paper
  val emblemIconTint = if (file.kind == FileKind.VIDEO) tk.onMarker else accent
  val emblemBorder = if (file.kind == FileKind.VIDEO) tk.onMarker.copy(alpha = 0.35f) else accent.copy(alpha = 0.45f)
  Box(
    modifier.background(surfaceTint),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.padding(top = 24.dp, bottom = 10.dp, start = 12.dp, end = 12.dp),
    ) {
      Box(
        Modifier.size(54.dp).clip(RoundedCornerShape(14.dp))
          .background(emblemBg)
          .border(Sun.Hairline, emblemBorder, RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
      ) {
        Icon(kindIcon(file.kind), contentDescription = null, tint = emblemIconTint, modifier = Modifier.size(28.dp))
      }
      if (ext.isNotEmpty()) {
        Box(
          Modifier.clip(CircleShape).background(tk.paper.copy(alpha = 0.92f))
            .border(Sun.Hairline, tk.line2, CircleShape)
            .padding(horizontal = 10.dp, vertical = 2.dp),
        ) {
          Text(ext, style = SunType.CaptionBold, color = tk.ink, maxLines = 1)
        }
      }
    }
  }
}

/**
 * Formats a concise parent folder label for Grid card footers (`Documents/UTM`, `Downloads/WhatsApp`,
 * or `Downloads` when the grandparent segment is long) so the leaf folder name is never ellipsized off.
 */
internal fun compactParentLabel(diskFile: File): String {
  val parent = diskFile.parentFile ?: return ""
  val leaf = parent.name.ifBlank { return "" }
  val grand = parent.parentFile?.name.orEmpty()
  val pair = if (grand.isNotBlank() && grand.length <= 16) "$grand/$leaf" else leaf
  return if (pair.length <= 26) pair else leaf
}

/**
 * Formats a disk path for display: replaces `$HOME` with `~`, and when deeply nested (> 42 chars),
 * preserves the trailing [keepSegments] components (`…/Documents/UTM/file.pdf`) so users always see
 * the meaningful folder & filename rather than a truncated OS prefix.
 */
internal fun compactDisplayPath(raw: String, keepSegments: Int = 3): String {
  if (raw.isBlank()) return ""
  val tilde = PathText.tilde(raw)
  if (tilde.length <= 42) return tilde
  val sep = if (tilde.contains('\\') && !tilde.contains('/')) '\\' else '/'
  val parts = tilde.split('/', '\\').filter { it.isNotEmpty() }
  if (parts.size <= keepSegments) return tilde
  return "…$sep${parts.takeLast(keepSegments).joinToString(sep.toString())}"
}
