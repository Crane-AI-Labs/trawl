package com.craneai.findr.ui.clean

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AutoAwesomeMotion
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileCopy
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Screenshot
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.craneai.findr.R
import com.craneai.findr.clean.CleanBucket
import com.craneai.findr.clean.CleanGroupItem
import com.craneai.findr.clean.CleanHubTab
import com.craneai.findr.clean.CleanSnapshot
import com.craneai.findr.clean.DuplicateGroup
import com.craneai.findr.clean.KeepReason
import com.craneai.findr.clean.OrganizeStrategy
import com.craneai.findr.clean.SafeTrashHelper
import com.craneai.findr.core.BuildFlags
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.FileThumbnail
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.common.formatDuration
import com.craneai.findr.ui.common.formatShortDate
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunType
import com.craneai.findr.ui.theme.sunContentWidth

/**
 * Mobile-first 2-segment Android Clean & Organize Hub (`Clean` | `Organize`):
 *
 * - **`Clean` Tab:**
 *   - Hero storage reclaim card (`"Reclaim up to X.X GB"` across Exact Duplicates, Similar Photos, Old Screenshots,
 *     plus Large Files >= 25 MB) and 4 crisp full-width category summary cards.
 *   - Tapping any category opens its focused list with Smart-Keep badges (including `KEEP · Project file` from
 *     [com.craneai.findr.clean.DuplicateSafetyGuard]), real [FileThumbnail] + dedicated `Preview` icon button on
 *     EVERY file row, and recoverable Android 11+ system Trash flow.
 * - **`Organize` Tab:**
 *   - Mobile-first Folder Picker sheet + 3-segment Strategy control + Folder Magnet / Smart Topics cards with
 *     [FileThumbnail] + dedicated `Preview` icon button on EVERY proposed file row.
 */
@Composable
fun CleanHubScreen(
  cleanState: CleanReclaimUiState,
  organizeState: OrganizeUiState,
  hasAllFilesAccess: Boolean,
  onSelectTab: (CleanHubTab) -> Unit,
  onLoadClean: (force: Boolean) -> Unit,
  onOpenBucket: (CleanBucket?) -> Unit,
  onToggleCleanSelected: (Long) -> Unit,
  onApplySplitDecision: (addToTrash: Set<Long>, removeFromTrash: Set<Long>) -> Unit = { _, _ -> },
  onSelectRecommendedInBucket: (CleanBucket) -> Unit,
  onToggleGroupRecommended: (DuplicateGroup) -> Unit,
  onClearCleanSelection: () -> Unit,
  onRequestTrashSelected: (List<IndexedFile>) -> Unit,
  onLoadOrganize: () -> Unit,
  onSelectOrganizeFolder: (String) -> Unit,
  onSelectOrganizeStrategy: (OrganizeStrategy) -> Unit,
  onToggleOrganizeExclude: (Long) -> Unit,
  onApplyOrganize: () -> Unit,
  onUndoOrganize: (String) -> Unit,
  onAllowAccess: () -> Unit,
  onOpenExternal: (IndexedFile) -> Unit,
  onShareFile: (IndexedFile) -> Unit,
  onBack: () -> Unit,
) {
  LaunchedEffect(cleanState.activeTab) {
    if (cleanState.activeTab == CleanHubTab.CLEAN) {
      onLoadClean(false)
    } else {
      onLoadOrganize()
    }
  }

  val t = LocalSunlight.current
  val activeBucket = if (cleanState.activeTab == CleanHubTab.CLEAN) cleanState.activeBucket else null
  var previewFile by remember { mutableStateOf<IndexedFile?>(null) }
  var splitCompareTarget by remember { mutableStateOf<Pair<DuplicateGroup, Long?>?>(null) }
  var pendingConfirmTrash by remember { mutableStateOf<List<IndexedFile>?>(null) }

  if (activeBucket != null) {
    BackHandler { onOpenBucket(null) }
  }

  val latestUndoBatch = organizeState.recentBatches.firstOrNull()

  Column(
    Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background)
      .statusBarsPadding()
      .navigationBarsPadding()
      .testTag("clean-hub-screen"),
  ) {
    // Top bar
    Row(
      Modifier
        .sunContentWidth()
        .padding(horizontal = Sun.S8, vertical = Sun.S8)
        .heightIn(min = 48.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(
        onClick = { if (activeBucket != null) onOpenBucket(null) else onBack() },
        modifier = Modifier.minimumInteractiveComponentSize().testTag("clean-hub-back-btn"),
      ) {
        Icon(
          Icons.AutoMirrored.Outlined.ArrowBack,
          contentDescription = stringResource(R.string.settings_back),
          tint = t.ink,
        )
      }
      Column(Modifier.weight(1f).padding(horizontal = Sun.S4)) {
        val headerTitle = when (activeBucket) {
          CleanBucket.EXACT_DUPLICATES -> stringResource(R.string.clean_bucket_exact_title)
          CleanBucket.SIMILAR_PHOTOS -> stringResource(R.string.clean_bucket_similar_title)
          CleanBucket.LARGE_FILES -> stringResource(R.string.clean_bucket_large_title)
          CleanBucket.OLD_SCREENSHOTS -> stringResource(R.string.clean_bucket_screenshots_title)
          null -> stringResource(R.string.clean_hub_title)
        }
        Text(
          text = headerTitle,
          style = SunType.Title,
          color = t.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.semantics { heading() },
        )
      }
      when {
        cleanState.activeTab == CleanHubTab.CLEAN && activeBucket == null -> {
          IconButton(
            onClick = { onLoadClean(true) },
            modifier = Modifier.minimumInteractiveComponentSize().testTag("clean-hub-refresh-btn"),
          ) {
            Icon(
              Icons.Outlined.Refresh,
              contentDescription = stringResource(R.string.clean_hub_refresh),
              tint = t.ink,
            )
          }
        }
        cleanState.activeTab == CleanHubTab.ORGANIZE && latestUndoBatch != null && !organizeState.applying -> {
          OutlinedButton(
            onClick = { onUndoOrganize(latestUndoBatch.id) },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            border = BorderStroke(1.dp, t.line),
            modifier = Modifier.testTag("organize-undo-btn"),
          ) {
            Icon(Icons.AutoMirrored.Outlined.Undo, contentDescription = null, tint = t.ink, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.organize_undo), style = SunType.CaptionBold, color = t.ink, maxLines = 1)
          }
        }
      }
    }

    // Full-width 2-segment Mobile-First Switch (`Clean` | `Organize`) at root level
    if (activeBucket == null) {
      CleanHubSegmentedSwitch(
        activeTab = cleanState.activeTab,
        onSelectTab = onSelectTab,
      )
    }

    // Active tab body
    if (cleanState.activeTab == CleanHubTab.ORGANIZE) {
      OrganizeTabContent(
        state = organizeState,
        hasAllFilesAccess = hasAllFilesAccess,
        onLoad = onLoadOrganize,
        onSelectFolder = onSelectOrganizeFolder,
        onSelectStrategy = onSelectOrganizeStrategy,
        onToggleExclude = onToggleOrganizeExclude,
        onApply = onApplyOrganize,
        onUndo = onUndoOrganize,
        onAllowAccess = onAllowAccess,
        onPreviewFile = { previewFile = it },
        modifier = Modifier.weight(1f).fillMaxWidth(),
      )
    } else {
      CleanReclaimTabContent(
        state = cleanState,
        activeBucket = activeBucket,
        onRetry = { onLoadClean(true) },
        onOpenBucket = onOpenBucket,
        onSwitchToOrganize = { onSelectTab(CleanHubTab.ORGANIZE) },
        onToggleSelected = onToggleCleanSelected,
        onSelectRecommended = onSelectRecommendedInBucket,
        onToggleGroupRecommended = onToggleGroupRecommended,
        onClearSelection = onClearCleanSelection,
        onRequestTrash = { files -> pendingConfirmTrash = files },
        onPreviewFile = { previewFile = it },
        onOpenCompare = { group, focusId -> splitCompareTarget = group to focusId },
        modifier = Modifier.weight(1f).fillMaxWidth(),
      )
    }
  }

  // Confirmation dialog before trashing selected files (honestly warns if ANY non-MediaStore file requires direct removal!)
  pendingConfirmTrash?.let { files ->
    val totalBytes = remember(files) { files.sumOf { it.sizeBytes } }
    val hasAnyDirect = remember(files) {
      files.any { !it.uri.startsWith("fake://") && !SafeTrashHelper.isMediaStoreTrashableUri(it.uri) }
    }
    AlertDialog(
      onDismissRequest = { pendingConfirmTrash = null },
      containerColor = t.paper,
      titleContentColor = t.ink,
      textContentColor = t.ink2,
      title = {
        Text(
          text = stringResource(R.string.clean_trash_confirm_title, formatCount(files.size)),
          style = SunType.Title,
        )
      },
      text = {
        Text(
          text = stringResource(
            if (hasAnyDirect) R.string.clean_trash_confirm_direct_body else R.string.clean_trash_confirm_body,
            formatBytes(totalBytes),
          ),
          style = SunType.Body,
        )
      },
      confirmButton = {
        Button(
          onClick = {
            val batch = files
            pendingConfirmTrash = null
            onRequestTrashSelected(batch)
          },
          colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
          modifier = Modifier.testTag("clean-trash-confirm-btn"),
        ) {
          Text(stringResource(R.string.clean_trash_confirm_action), style = SunType.Label)
        }
      },
      dismissButton = {
        TextButton(onClick = { pendingConfirmTrash = null }) {
          Text(stringResource(R.string.clean_trash_cancel), style = SunType.Label, color = t.ink)
        }
      },
    )
  }

  // Full-Screen 50/50 Sliding Split Loupe ("Original on top, sliding duplicates below")
  splitCompareTarget?.let { (group, focusId) ->
    CleanSplitCompareSheet(
      group = group,
      initialBottomFileId = focusId,
      selectedIds = cleanState.selectedIds,
      onApplyDecision = onApplySplitDecision,
      onDismiss = { splitCompareTarget = null },
    )
  }

  // In-app file preview sheet (honors LocalPreviewBlur for private photos!)
  previewFile?.let { file ->
    CleanFilePreviewSheet(
      file = file,
      onOpenExternal = onOpenExternal,
      onShare = onShareFile,
      onDismiss = { previewFile = null },
    )
  }
}

@Composable
private fun CleanHubSegmentedSwitch(
  activeTab: CleanHubTab,
  onSelectTab: (CleanHubTab) -> Unit,
) {
  val t = LocalSunlight.current
  val trackShape = RoundedCornerShape(14.dp)
  Row(
    Modifier
      .sunContentWidth()
      .padding(horizontal = Sun.Gutter, vertical = 6.dp)
      .clip(trackShape)
      .background(t.paper2)
      .border(1.dp, t.line, trackShape)
      .padding(4.dp)
      .testTag("clean-hub-segmented-switch"),
    horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    HubSegment(
      label = stringResource(R.string.clean_hub_tab_clean),
      icon = Icons.Outlined.CleaningServices,
      selected = activeTab == CleanHubTab.CLEAN,
      testTag = "clean-tab-clean",
      onClick = { onSelectTab(CleanHubTab.CLEAN) },
      modifier = Modifier.weight(1f),
    )
    HubSegment(
      label = stringResource(R.string.clean_hub_tab_organize),
      icon = Icons.Outlined.FolderOpen,
      selected = activeTab == CleanHubTab.ORGANIZE,
      testTag = "clean-tab-organize",
      onClick = { onSelectTab(CleanHubTab.ORGANIZE) },
      modifier = Modifier.weight(1f),
    )
  }
}

@Composable
private fun HubSegment(
  label: String,
  icon: ImageVector,
  selected: Boolean,
  testTag: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val showIcon = LocalDensity.current.fontScale < 1.4f
  val shape = RoundedCornerShape(10.dp)
  val bg = if (selected) t.marker else t.paper2
  val fg = if (selected) t.onMarker else t.ink2
  Row(
    modifier
      .heightIn(min = 44.dp)
      .clip(shape)
      .background(bg)
      .clickable(role = Role.Tab, onClick = onClick)
      .semantics { this.selected = selected }
      .padding(horizontal = 8.dp, vertical = 8.dp)
      .testTag(testTag),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.Center,
  ) {
    if (showIcon) {
      Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
      Spacer(Modifier.width(6.dp))
    }
    Text(
      text = label,
      style = SunType.Label,
      color = fg,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun CleanReclaimTabContent(
  state: CleanReclaimUiState,
  activeBucket: CleanBucket?,
  onRetry: () -> Unit,
  onOpenBucket: (CleanBucket?) -> Unit,
  onSwitchToOrganize: () -> Unit,
  onToggleSelected: (Long) -> Unit,
  onSelectRecommended: (CleanBucket) -> Unit,
  onToggleGroupRecommended: (DuplicateGroup) -> Unit,
  onClearSelection: () -> Unit,
  onRequestTrash: (List<IndexedFile>) -> Unit,
  onPreviewFile: (IndexedFile) -> Unit,
  onOpenCompare: (DuplicateGroup, Long?) -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  Column(modifier) {
    // Trash outcome / error strip
    state.lastTrash?.takeIf { it.trashedIds.isNotEmpty() }?.let { outcome ->
      CleanStatusNoticeStrip(
        text = stringResource(R.string.clean_trash_done, formatCount(outcome.trashedIds.size), formatBytes(outcome.trashedBytes)),
        actionLabel = null,
        onAction = null,
      )
    }
    state.error?.let { err ->
      CleanStatusNoticeStrip(text = err, actionLabel = null, onAction = null)
    }

    when {
      state.scanning && state.snapshot == null -> {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(Sun.Gutter),
          ) {
            CircularProgressIndicator(color = t.ink, strokeWidth = 2.5.dp)
            Text(stringResource(R.string.clean_scanning), style = SunType.Body, color = t.ink2)
          }
        }
      }

      state.snapshot == null -> {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(Sun.Gutter),
          ) {
            Text(state.error ?: stringResource(R.string.clean_hero_tidy_title), style = SunType.Body, color = t.ink)
            Button(
              onClick = onRetry,
              colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
            ) {
              Text(stringResource(R.string.clean_retry), style = SunType.Label)
            }
          }
        }
      }

      activeBucket == null -> {
        CleanOverviewBody(
          snapshot = state.snapshot,
          onOpenBucket = onOpenBucket,
          onSwitchToOrganize = onSwitchToOrganize,
          modifier = Modifier.weight(1f).fillMaxWidth(),
        )
      }

      else -> {
        CleanBucketDetailBody(
          bucket = activeBucket,
          snapshot = state.snapshot,
          selectedIds = state.selectedIds,
          trashing = state.trashing,
          onToggleSelected = onToggleSelected,
          onSelectRecommended = { onSelectRecommended(activeBucket) },
          onToggleGroupRecommended = onToggleGroupRecommended,
          onClearSelection = onClearSelection,
          onRequestTrash = onRequestTrash,
          onPreviewFile = onPreviewFile,
          onOpenCompare = onOpenCompare,
          modifier = Modifier.weight(1f).fillMaxWidth(),
        )
      }
    }
  }
}

@Composable
private fun CleanOverviewBody(
  snapshot: CleanSnapshot,
  onOpenBucket: (CleanBucket) -> Unit,
  onSwitchToOrganize: () -> Unit,
  modifier: Modifier = Modifier,
) {
  LazyColumn(
    contentPadding = PaddingValues(horizontal = Sun.Gutter, vertical = Sun.S8),
    verticalArrangement = Arrangement.spacedBy(Sun.S12),
    modifier = modifier.sunContentWidth().testTag("clean-overview-list"),
  ) {
    item(key = "hero") {
      CleanHeroSummaryCard(
        snapshot = snapshot,
        onOpenBucket = onOpenBucket,
        onSwitchToOrganize = onSwitchToOrganize,
      )
    }

    item(key = "exact") {
      val meta = when (val n = snapshot.exactGroups.size) {
        0 -> stringResource(R.string.clean_bucket_empty)
        1 -> stringResource(R.string.clean_bucket_one_group, formatBytes(snapshot.totalReclaimableExactBytes))
        else -> stringResource(R.string.clean_bucket_groups_meta, formatCount(n), formatBytes(snapshot.totalReclaimableExactBytes))
      }
      CleanCategoryCard(
        icon = Icons.Outlined.FileCopy,
        title = stringResource(R.string.clean_bucket_exact_title),
        subtitle = stringResource(R.string.clean_bucket_exact_sub),
        meta = meta,
        highlight = snapshot.exactGroups.isNotEmpty(),
        testTag = "clean-bucket-card-exact",
        onClick = { onOpenBucket(CleanBucket.EXACT_DUPLICATES) },
      )
    }

    item(key = "similar") {
      val goNoVectors = BuildFlags.go && snapshot.imageVectorsAvailable == 0 && snapshot.similarGroups.isEmpty()
      val meta = when (val n = snapshot.similarGroups.size) {
        0 -> stringResource(R.string.clean_bucket_empty)
        1 -> stringResource(R.string.clean_bucket_one_group, formatBytes(snapshot.totalReclaimableSimilarBytes))
        else -> stringResource(R.string.clean_bucket_groups_meta, formatCount(n), formatBytes(snapshot.totalReclaimableSimilarBytes))
      }
      CleanCategoryCard(
        icon = Icons.Outlined.PhotoLibrary,
        title = stringResource(R.string.clean_bucket_similar_title),
        subtitle = stringResource(if (goNoVectors) R.string.clean_bucket_similar_go_note else R.string.clean_bucket_similar_sub),
        meta = meta,
        highlight = snapshot.similarGroups.isNotEmpty(),
        testTag = "clean-bucket-card-similar",
        onClick = { onOpenBucket(CleanBucket.SIMILAR_PHOTOS) },
      )
    }

    item(key = "large") {
      val meta = when (val n = snapshot.largeFiles.size) {
        0 -> stringResource(R.string.clean_bucket_empty)
        1 -> stringResource(R.string.clean_bucket_one_file, formatBytes(snapshot.totalLargeFilesBytes))
        else -> stringResource(R.string.clean_bucket_files_meta, formatCount(n), formatBytes(snapshot.totalLargeFilesBytes))
      }
      CleanCategoryCard(
        icon = Icons.Outlined.Storage,
        title = stringResource(R.string.clean_bucket_large_title),
        subtitle = stringResource(R.string.clean_bucket_large_sub),
        meta = meta,
        highlight = snapshot.largeFiles.isNotEmpty(),
        testTag = "clean-bucket-card-large",
        onClick = { onOpenBucket(CleanBucket.LARGE_FILES) },
      )
    }

    item(key = "screenshots") {
      val meta = when (val n = snapshot.oldScreenshots.size) {
        0 -> stringResource(R.string.clean_bucket_empty)
        1 -> stringResource(R.string.clean_bucket_one_file, formatBytes(snapshot.totalOldScreenshotsBytes))
        else -> stringResource(R.string.clean_bucket_files_meta, formatCount(n), formatBytes(snapshot.totalOldScreenshotsBytes))
      }
      CleanCategoryCard(
        icon = Icons.Outlined.Screenshot,
        title = stringResource(R.string.clean_bucket_screenshots_title),
        subtitle = stringResource(R.string.clean_bucket_screenshots_sub),
        meta = meta,
        highlight = snapshot.oldScreenshots.isNotEmpty(),
        testTag = "clean-bucket-card-screenshots",
        onClick = { onOpenBucket(CleanBucket.OLD_SCREENSHOTS) },
      )
    }

    item(key = "bottom-space") { Spacer(Modifier.height(Sun.S12)) }
  }
}

@Composable
private fun CleanHeroSummaryCard(
  snapshot: CleanSnapshot,
  onOpenBucket: (CleanBucket) -> Unit,
  onSwitchToOrganize: () -> Unit,
) {
  val t = LocalSunlight.current
  val quickBytes = snapshot.totalQuickReclaimBytes
  val quickCount = snapshot.totalQuickReclaimCount
  val shape = RoundedCornerShape(18.dp)

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("clean-hero-card"),
    shape = shape,
    color = t.paper2,
    border = BorderStroke(Sun.Border, t.line),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Column(
      Modifier.fillMaxWidth().padding(Sun.S16),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      when {
        quickBytes > 0L -> {
          Text(
            text = stringResource(R.string.clean_hero_reclaim_title, formatBytes(quickBytes)),
            style = SunType.Title,
            color = t.ink,
          )
          Text(
            text = stringResource(R.string.clean_hero_reclaim_subtitle, formatCount(quickCount)),
            style = SunType.Body,
            color = t.ink2,
          )
          val (ctaRes, targetBucket) = when {
            snapshot.exactGroups.isNotEmpty() -> R.string.clean_hero_cta_duplicates to CleanBucket.EXACT_DUPLICATES
            snapshot.similarGroups.isNotEmpty() -> R.string.clean_hero_cta_similar to CleanBucket.SIMILAR_PHOTOS
            else -> R.string.clean_hero_cta_screenshots to CleanBucket.OLD_SCREENSHOTS
          }
          val showCtaIcon = LocalDensity.current.fontScale < 1.5f
          Button(
            onClick = { onOpenBucket(targetBucket) },
            colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.heightIn(min = 46.dp).testTag("clean-hero-cta"),
          ) {
            if (showCtaIcon) {
              Icon(Icons.Outlined.AutoAwesomeMotion, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(8.dp))
            }
            Text(stringResource(ctaRes), style = SunType.Label, maxLines = 2, overflow = TextOverflow.Ellipsis)
          }
        }

        snapshot.largeFiles.isNotEmpty() -> {
          Text(
            text = stringResource(R.string.clean_hero_large_only_title, formatBytes(snapshot.totalLargeFilesBytes)),
            style = SunType.Title,
            color = t.ink,
          )
          Text(
            text = stringResource(R.string.clean_hero_large_only_subtitle, formatCount(snapshot.largeFiles.size)),
            style = SunType.Body,
            color = t.ink2,
          )
          Button(
            onClick = { onOpenBucket(CleanBucket.LARGE_FILES) },
            colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.heightIn(min = 46.dp).testTag("clean-hero-cta"),
          ) {
            Text(stringResource(R.string.clean_hero_cta_large), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }

        else -> {
          Text(
            text = stringResource(R.string.clean_hero_tidy_title),
            style = SunType.Title,
            color = t.ink,
          )
          Text(
            text = stringResource(R.string.clean_hero_tidy_subtitle),
            style = SunType.Body,
            color = t.ink2,
          )
          OutlinedButton(
            onClick = onSwitchToOrganize,
            border = BorderStroke(1.dp, t.line),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.heightIn(min = 46.dp).testTag("clean-hero-organize-cta"),
          ) {
            Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = t.ink, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.clean_hero_cta_organize), style = SunType.Label, color = t.ink)
          }
        }
      }
    }
  }
}

@Composable
private fun CleanCategoryCard(
  icon: ImageVector,
  title: String,
  subtitle: String,
  meta: String,
  highlight: Boolean,
  testTag: String,
  onClick: () -> Unit,
) {
  val t = LocalSunlight.current
  val shape = RoundedCornerShape(16.dp)
  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .clip(shape)
      .clickable(onClick = onClick)
      .testTag(testTag),
    shape = shape,
    color = t.paper2,
    border = BorderStroke(Sun.Border, t.line),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Row(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = 14.dp, vertical = 14.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Box(
        Modifier
          .size(42.dp)
          .clip(RoundedCornerShape(12.dp))
          .background(if (highlight) t.marker else t.paper)
          .border(1.dp, t.line2.copy(alpha = 0.35f), RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = icon,
          contentDescription = null,
          tint = if (highlight) t.onMarker else t.ink2,
          modifier = Modifier.size(22.dp),
        )
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = title, style = SunType.Label, color = t.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(text = subtitle, style = SunType.Caption, color = t.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Text(
          text = meta,
          style = SunType.CaptionBold,
          color = if (highlight) t.ink else t.ink2,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Icon(
        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
        contentDescription = null,
        tint = t.ink2,
        modifier = Modifier.size(22.dp),
      )
    }
  }
}

@Composable
private fun CleanBucketDetailBody(
  bucket: CleanBucket,
  snapshot: CleanSnapshot,
  selectedIds: Set<Long>,
  trashing: Boolean,
  onToggleSelected: (Long) -> Unit,
  onSelectRecommended: () -> Unit,
  onToggleGroupRecommended: (DuplicateGroup) -> Unit,
  onClearSelection: () -> Unit,
  onRequestTrash: (List<IndexedFile>) -> Unit,
  onPreviewFile: (IndexedFile) -> Unit,
  onOpenCompare: (DuplicateGroup, Long?) -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val groups = when (bucket) {
    CleanBucket.EXACT_DUPLICATES -> snapshot.exactGroups
    CleanBucket.SIMILAR_PHOTOS -> snapshot.similarGroups
    CleanBucket.LARGE_FILES, CleanBucket.OLD_SCREENSHOTS -> emptyList()
  }
  val flatFiles = when (bucket) {
    CleanBucket.LARGE_FILES -> snapshot.largeFiles
    CleanBucket.OLD_SCREENSHOTS -> snapshot.oldScreenshots
    CleanBucket.EXACT_DUPLICATES, CleanBucket.SIMILAR_PHOTOS -> emptyList()
  }

  val allBucketFiles = remember(bucket, groups, flatFiles) {
    if (groups.isNotEmpty()) groups.flatMap { g -> g.items.map { it.file } } else flatFiles
  }
  val selectedFiles = remember(allBucketFiles, selectedIds) {
    allBucketFiles.filter { it.id in selectedIds }.distinctBy { it.id }
  }
  val selectedBytes = remember(selectedFiles) { selectedFiles.sumOf { it.sizeBytes } }
  val isEmpty = groups.isEmpty() && flatFiles.isEmpty()

  Column(modifier.testTag("clean-bucket-detail-${bucket.name.lowercase()}")) {
    // Single clean flipping toggle pill (`Deselect all` <-> `Select duplicates` / `Select all`; hidden on Large files when empty!)
    val showTogglePill = !isEmpty && (selectedFiles.isNotEmpty() || bucket != CleanBucket.LARGE_FILES)
    if (showTogglePill) {
      Row(
        Modifier
          .sunContentWidth()
          .fillMaxWidth()
          .padding(horizontal = Sun.Gutter, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        val toggleLabel = when {
          selectedFiles.isNotEmpty() -> stringResource(R.string.clean_deselect_all)
          bucket == CleanBucket.OLD_SCREENSHOTS -> stringResource(R.string.clean_select_all)
          else -> stringResource(R.string.clean_select_duplicates)
        }
        OutlinedButton(
          onClick = { if (selectedFiles.isNotEmpty()) onClearSelection() else onSelectRecommended() },
          border = BorderStroke(1.dp, t.line),
          contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
          modifier = Modifier
            .minimumInteractiveComponentSize()
            .testTag("clean-selection-toggle-btn"),
        ) {
          Text(
            text = toggleLabel,
            style = SunType.CaptionBold,
            color = t.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }

    // List content
    if (isEmpty) {
      Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
          text = stringResource(R.string.clean_bucket_detail_empty),
          style = SunType.Body,
          color = t.ink2,
          modifier = Modifier.padding(Sun.Gutter),
        )
      }
    } else {
      LazyColumn(
        contentPadding = PaddingValues(horizontal = Sun.Gutter, vertical = Sun.S8),
        verticalArrangement = Arrangement.spacedBy(Sun.S12),
        modifier = Modifier.weight(1f).fillMaxWidth().sunContentWidth().testTag("clean-detail-list"),
      ) {
        if (groups.isNotEmpty()) {
          items(
            groups,
            key = { it.id },
            contentType = { group -> if (isVisualMediaGroup(group)) "media-dup-group" else "file-dup-group" },
          ) { group ->
            if (isVisualMediaGroup(group)) {
              MediaDuplicateGroupCard(
                group = group,
                selectedIds = selectedIds,
                onToggleSelected = onToggleSelected,
                onToggleGroupRecommended = { onToggleGroupRecommended(group) },
                onPreviewFile = onPreviewFile,
                onOpenCompare = { focusId -> onOpenCompare(group, focusId) },
              )
            } else {
              DuplicateGroupCard(
                group = group,
                selectedIds = selectedIds,
                onToggleSelected = onToggleSelected,
                onToggleGroupRecommended = { onToggleGroupRecommended(group) },
                onPreviewFile = onPreviewFile,
              )
            }
          }
        } else if (bucket == CleanBucket.OLD_SCREENSHOTS) {
          val pairs = flatFiles.chunked(2)
          items(pairs, key = { pair -> "shot-row-${pair.first().id}" }, contentType = { "gallery-row" }) { pair ->
            VisualGalleryTwoColRow(
              files = pair,
              selectedIds = selectedIds,
              onToggleSelected = onToggleSelected,
              onPreviewFile = onPreviewFile,
            )
          }
        } else {
          // Large files: visual media (videos/photos/screenshots) in a generous 2-column gallery grid,
          // and non-media documents/archives/audio below in crisp 52dp rows!
          val (visualMedia, otherFiles) = flatFiles.partition { isVisualMediaKind(it.kind) }
          if (visualMedia.isNotEmpty()) {
            if (otherFiles.isNotEmpty()) {
              item(key = "large-visual-hdr", contentType = "section-header") {
                Text(
                  text = stringResource(R.string.clean_section_visual_media),
                  style = SunType.CaptionBold,
                  color = t.ink2,
                )
              }
            }
            val pairs = visualMedia.chunked(2)
            items(pairs, key = { pair -> "large-vis-${pair.first().id}" }, contentType = { "gallery-row" }) { pair ->
              VisualGalleryTwoColRow(
                files = pair,
                selectedIds = selectedIds,
                onToggleSelected = onToggleSelected,
                onPreviewFile = onPreviewFile,
              )
            }
          }
          if (otherFiles.isNotEmpty()) {
            if (visualMedia.isNotEmpty()) {
              item(key = "large-other-hdr", contentType = "section-header") {
                Text(
                  text = stringResource(R.string.clean_section_other_files),
                  style = SunType.CaptionBold,
                  color = t.ink2,
                  modifier = Modifier.padding(top = 4.dp),
                )
              }
            }
            items(otherFiles, key = { it.id }, contentType = { "file-row" }) { file ->
              CleanFileRow(
                file = file,
                checked = file.id in selectedIds,
                keepReason = null,
                onToggleChecked = { onToggleSelected(file.id) },
                onPreview = { onPreviewFile(file) },
                standaloneCard = true,
              )
            }
          }
        }
        item(key = "bottom-pad", contentType = "spacer") { Spacer(Modifier.height(Sun.S12)) }
      }
    }

    // Sticky bottom Trash CTA when >= 1 file selected
    if (selectedFiles.isNotEmpty()) {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        color = t.paper,
        border = BorderStroke(1.dp, t.line),
      ) {
        Box(
          Modifier
            .sunContentWidth()
            .padding(horizontal = Sun.Gutter, vertical = Sun.S12),
        ) {
          Button(
            onClick = { onRequestTrash(selectedFiles) },
            enabled = !trashing,
            colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 50.dp)
              .testTag("clean-trash-cta"),
          ) {
            if (trashing) {
              CircularProgressIndicator(color = t.onMarker, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(10.dp))
              Text(stringResource(R.string.clean_trashing), style = SunType.Label)
            } else {
              Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(20.dp))
              Spacer(Modifier.width(8.dp))
              Text(
                text = stringResource(R.string.clean_trash_cta, formatCount(selectedFiles.size), formatBytes(selectedBytes)),
                style = SunType.Label,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DuplicateGroupCard(
  group: DuplicateGroup,
  selectedIds: Set<Long>,
  onToggleSelected: (Long) -> Unit,
  onToggleGroupRecommended: () -> Unit,
  onPreviewFile: (IndexedFile) -> Unit,
) {
  val t = LocalSunlight.current
  val shape = RoundedCornerShape(16.dp)
  val matchLabel = if (group.matchPercent != null) {
    stringResource(R.string.clean_match_similar, group.matchPercent.toString())
  } else {
    stringResource(R.string.clean_match_exact)
  }

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("clean-group-${group.id}"),
    shape = shape,
    color = t.paper2,
    border = BorderStroke(Sun.Border, t.line),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Column(Modifier.fillMaxWidth().padding(Sun.S12), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      FlowRow(
        Modifier.fillMaxWidth().clickable(onClick = onToggleGroupRecommended),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          text = matchLabel,
          style = SunType.CaptionBold,
          color = t.ink,
          modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(t.paper)
            .border(1.dp, t.line, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        )
        Text(
          text = stringResource(R.string.clean_reclaim_amount, formatBytes(group.reclaimableBytes)),
          style = SunType.CaptionBold,
          color = t.ink2,
          modifier = Modifier.align(Alignment.CenterVertically),
        )
      }

      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (item: CleanGroupItem in group.items) {
          CleanFileRow(
            file = item.file,
            checked = item.file.id in selectedIds,
            keepReason = if (item.keepRecommended) item.keepReason else null,
            onToggleChecked = { onToggleSelected(item.file.id) },
            onPreview = { onPreviewFile(item.file) },
            standaloneCard = false,
          )
        }
      }
    }
  }
}

@Composable
private fun CleanFileRow(
  file: IndexedFile,
  checked: Boolean,
  keepReason: KeepReason?,
  onToggleChecked: () -> Unit,
  onPreview: () -> Unit,
  standaloneCard: Boolean,
) {
  val t = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(file)
  val storageLabel = stringResource(R.string.organize_storage_label)
  val folder = file.relativePath.trimEnd('/').ifEmpty { storageLabel }
  val dateText = formatShortDate(if (file.dateMillis > 0L) file.dateMillis else file.modifiedMillis)
  val dateSuffix = if (dateText.isNotEmpty()) " · $dateText" else ""
  val shape = RoundedCornerShape(12.dp)
  val isProjectKeeper = keepReason == KeepReason.PROJECT_ASSET
  val markedForTrash = checked && !isProjectKeeper

  val rowModifier = if (standaloneCard) {
    Modifier
      .fillMaxWidth()
      .clip(shape)
      .background(t.paper2)
      .border(if (markedForTrash) 2.dp else 1.dp, if (markedForTrash) TILE_TRASH_RED else t.line, shape)
      .clickable(onClick = onToggleChecked)
      .padding(horizontal = 6.dp, vertical = 8.dp)
  } else {
    Modifier
      .fillMaxWidth()
      .clip(shape)
      .background(t.paper.copy(alpha = 0.7f))
      .let { m -> if (markedForTrash) m.border(2.dp, TILE_TRASH_RED, shape) else m }
      .clickable(enabled = !isProjectKeeper, onClick = onToggleChecked)
      .padding(horizontal = 4.dp, vertical = 6.dp)
  }

  Row(
    rowModifier.testTag("clean-file-row-${file.id}"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Checkbox(
      checked = markedForTrash,
      enabled = !isProjectKeeper,
      onCheckedChange = { if (!isProjectKeeper) onToggleChecked() },
      colors = CheckboxDefaults.colors(checkedColor = TILE_TRASH_RED, checkmarkColor = Color.White),
    )

    FileThumbnail(
      file = file,
      modifier = Modifier
        .size(52.dp)
        .clip(RoundedCornerShape(10.dp))
        .clickable(onClickLabel = stringResource(R.string.clean_preview_action)) {
          if (hidden) blur.reveal(file) else onPreview()
        }
        .testTag("clean-thumb-${file.id}"),
      iconSize = 24.dp,
    )

    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        text = file.name,
        style = SunType.Body,
        color = t.ink,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      val rowSubtitle = if (hidden) {
        stringResource(if (blur.checking(file)) R.string.preview_checking_words else R.string.preview_hidden_words)
      } else {
        "$folder · ${formatBytes(file.sizeBytes)}$dateSuffix"
      }
      Text(
        text = rowSubtitle,
        style = SunType.Caption,
        color = t.ink2,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      if (keepReason != null && !markedForTrash) {
        val badgeText = when (keepReason) {
          KeepReason.PROJECT_ASSET -> stringResource(R.string.clean_keep_project)
          KeepReason.HIGHEST_RES -> stringResource(R.string.clean_keep_quality)
          KeepReason.ORIGINAL_DATE -> stringResource(R.string.clean_keep_original)
          KeepReason.ORGANIZED_FOLDER -> stringResource(R.string.clean_keep_folder)
          KeepReason.CLEANER_NAME -> stringResource(R.string.clean_keep_name)
          KeepReason.LARGER_FILE -> stringResource(R.string.clean_keep_larger)
        }
        Text(
          text = badgeText,
          style = SunType.CaptionBold,
          color = t.onMarker,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier
            .padding(top = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(t.marker)
            .padding(horizontal = 7.dp, vertical = 2.dp)
            .testTag("clean-keep-badge-${file.id}"),
        )
      }
    }

    IconButton(
      onClick = onPreview,
      modifier = Modifier
        .minimumInteractiveComponentSize()
        .testTag("clean-preview-btn-${file.id}"),
    ) {
      Icon(
        imageVector = Icons.Outlined.Visibility,
        contentDescription = stringResource(R.string.clean_preview_action),
        tint = t.ink,
        modifier = Modifier.size(20.dp),
      )
    }
  }
}

private val TILE_OVERLAY_SCRIM = Color(0xB811100C)
private val TILE_TRASH_RED = Color(0xFF9B1C14)

private fun isVisualMediaKind(kind: FileKind): Boolean =
  kind == FileKind.IMAGE || kind == FileKind.SCREENSHOT || kind == FileKind.VIDEO

private fun isVisualMediaGroup(group: DuplicateGroup): Boolean =
  group.items.isNotEmpty() && group.items.all { isVisualMediaKind(it.file.kind) }

private fun isPhotoComparableGroup(group: DuplicateGroup): Boolean =
  group.items.size >= 2 && group.items.all { it.file.kind == FileKind.IMAGE || it.file.kind == FileKind.SCREENSHOT }

@Composable
private fun shortKeepReasonText(reason: KeepReason): String = when (reason) {
  KeepReason.PROJECT_ASSET -> stringResource(R.string.clean_reason_project_short)
  KeepReason.HIGHEST_RES -> stringResource(R.string.clean_reason_quality_short)
  KeepReason.ORIGINAL_DATE -> stringResource(R.string.clean_reason_original_short)
  KeepReason.ORGANIZED_FOLDER -> stringResource(R.string.clean_reason_folder_short)
  KeepReason.CLEANER_NAME -> stringResource(R.string.clean_reason_name_short)
  KeepReason.LARGER_FILE -> stringResource(R.string.clean_reason_larger_short)
}

/**
 * Concept A — Large 2-Up Side-by-Side Comparison Card with horizontal peek for 3+ shot bursts
 * (`162×158 dp` on `412 dp` S24; `142×138 dp` on `< 380 dp` Android Go) + header `Compare` button
 * launching the full-screen 50/50 Sliding Split Loupe.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MediaDuplicateGroupCard(
  group: DuplicateGroup,
  selectedIds: Set<Long>,
  onToggleSelected: (Long) -> Unit,
  onToggleGroupRecommended: () -> Unit,
  onPreviewFile: (IndexedFile) -> Unit,
  onOpenCompare: (Long?) -> Unit,
) {
  val t = LocalSunlight.current
  val screenWidthDp = LocalConfiguration.current.screenWidthDp
  val fontScale = LocalDensity.current.fontScale
  val tileWidth = when {
    screenWidthDp < 380 && fontScale >= 1.5f -> 156.dp
    screenWidthDp < 380 -> 142.dp
    else -> 162.dp
  }
  val photoHeight = if (screenWidthDp < 380) 138.dp else 158.dp
  val shape = RoundedCornerShape(16.dp)
  val comparable = isPhotoComparableGroup(group)
  val matchLabel = if (group.matchPercent != null) {
    stringResource(R.string.clean_match_similar, group.matchPercent.toString())
  } else {
    stringResource(R.string.clean_match_exact)
  }

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("clean-media-group-${group.id}"),
    shape = shape,
    color = t.paper2,
    border = BorderStroke(Sun.Border, t.line),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Column(Modifier.fillMaxWidth().padding(vertical = Sun.S12), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      // Header row: match pill + Save X MB + crisp Compare chip
      Row(
        Modifier
          .fillMaxWidth()
          .padding(horizontal = Sun.S12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        FlowRow(
          Modifier.weight(1f).clickable(onClick = onToggleGroupRecommended),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Text(
            text = matchLabel,
            style = SunType.CaptionBold,
            color = t.ink,
            modifier = Modifier
              .clip(RoundedCornerShape(6.dp))
              .background(t.paper)
              .border(1.dp, t.line, RoundedCornerShape(6.dp))
              .padding(horizontal = 8.dp, vertical = 3.dp),
          )
          Text(
            text = stringResource(R.string.clean_reclaim_amount, formatBytes(group.reclaimableBytes)),
            style = SunType.CaptionBold,
            color = t.ink2,
            modifier = Modifier.align(Alignment.CenterVertically),
          )
        }
        if (comparable) {
          Box(
            Modifier
              .minimumInteractiveComponentSize()
              .clickable { onOpenCompare(null) }
              .testTag("clean-compare-btn-${group.id}"),
            contentAlignment = Alignment.Center,
          ) {
            Surface(
              shape = RoundedCornerShape(999.dp),
              color = t.paper,
              border = BorderStroke(1.dp, t.line),
            ) {
              Row(
                Modifier.heightIn(min = 34.dp).padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
              ) {
                Icon(Icons.Outlined.Compare, contentDescription = null, tint = t.ink, modifier = Modifier.size(16.dp))
                Text(
                  text = stringResource(R.string.clean_compare_action),
                  style = SunType.CaptionBold,
                  color = t.ink,
                  maxLines = 1,
                )
              }
            }
          }
        }
      }

      // 2-up horizontal carousel (shows 2 full tiles + natural peek of #3 on 3+ bursts!)
      LazyRow(
        contentPadding = PaddingValues(horizontal = Sun.S12),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().testTag("clean-media-row-${group.id}"),
      ) {
        items(group.items, key = { it.file.id }, contentType = { "media-tile" }) { item ->
          MediaCompareTile(
            item = item,
            checked = item.file.id in selectedIds,
            tileWidth = tileWidth,
            photoHeight = photoHeight,
            onToggleChecked = { onToggleSelected(item.file.id) },
            onExpand = {
              if (comparable) {
                onOpenCompare(if (item.keepRecommended) null else item.file.id)
              } else {
                onPreviewFile(item.file)
              }
            },
          )
        }
      }
    }
  }
}

@Composable
private fun MediaCompareTile(
  item: CleanGroupItem,
  checked: Boolean,
  tileWidth: Dp,
  photoHeight: Dp,
  onToggleChecked: () -> Unit,
  onExpand: () -> Unit,
) {
  val t = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val file = item.file
  val hidden = blur.hides(file)
  val isProjectKeeper = item.keepRecommended && item.keepReason == KeepReason.PROJECT_ASSET
  val markedForTrash = checked && !isProjectKeeper
  val tileShape = RoundedCornerShape(14.dp)
  val borderColor = when {
    markedForTrash -> TILE_TRASH_RED
    item.keepRecommended -> t.ink
    else -> t.line
  }
  val borderWidth = if (markedForTrash || item.keepRecommended) 2.dp else 1.dp

  Surface(
    modifier = Modifier
      .width(tileWidth)
      .clip(tileShape)
      .clickable(enabled = !isProjectKeeper) {
        if (hidden) blur.reveal(file) else onToggleChecked()
      }
      .testTag("clean-media-tile-${file.id}"),
    shape = tileShape,
    color = t.paper,
    border = BorderStroke(borderWidth, borderColor),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Column(Modifier.fillMaxWidth()) {
      // Full-bleed crisp photo / video tile with top-left KEEP / Trash toggle & top-right Expand icon
      Box(
        Modifier
          .fillMaxWidth()
          .height(photoHeight)
          .background(t.paper2),
      ) {
        FileThumbnail(
          file = file,
          modifier = Modifier.fillMaxSize().testTag("clean-thumb-${file.id}"),
          iconSize = 36.dp,
        )

        // Top-left: Trash checkmark whenever selected for Trash (even if originally keeper!), else ★ KEEP or Trash ring
        val highScale = LocalDensity.current.fontScale >= 1.5f
        if (markedForTrash) {
          TileTrashCircleToggle(
            checked = true,
            onClick = onToggleChecked,
            testTag = "clean-trash-badge-${file.id}",
            modifier = Modifier.align(Alignment.TopStart),
          )
        } else if (item.keepRecommended) {
          Row(
            Modifier
              .align(Alignment.TopStart)
              .padding(8.dp)
              .clip(RoundedCornerShape(999.dp))
              .background(t.marker)
              .border(1.dp, t.onMarker, RoundedCornerShape(999.dp))
              .padding(horizontal = if (highScale) 7.dp else 8.dp, vertical = 4.dp)
              .testTag("clean-keep-badge-${file.id}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            if (!highScale) {
              Icon(Icons.Outlined.Star, contentDescription = null, tint = t.onMarker, modifier = Modifier.size(13.dp))
            }
            Text(
              text = stringResource(R.string.clean_badge_keep_short),
              style = SunType.CaptionBold,
              color = t.onMarker,
              maxLines = 1,
            )
          }
        } else {
          TileTrashCircleToggle(
            checked = false,
            onClick = onToggleChecked,
            testTag = "clean-trash-badge-${file.id}",
            modifier = Modifier.align(Alignment.TopStart),
          )
        }

        // Top-right: Expand / Compare icon (48dp minimum touch target)
        TileExpandBadge(
          onClick = onExpand,
          testTag = "clean-preview-btn-${file.id}",
          modifier = Modifier.align(Alignment.TopEnd),
        )

        // Bottom-right: Video duration pill (`0:42`)
        val dur = file.durationMs
        if (!hidden && file.kind == FileKind.VIDEO && dur != null && dur > 0L) {
          Text(
            text = formatDuration(dur),
            style = SunType.CaptionBold,
            color = Color.White,
            maxLines = 1,
            modifier = Modifier
              .align(Alignment.BottomEnd)
              .padding(8.dp)
              .clip(RoundedCornerShape(6.dp))
              .background(TILE_OVERLAY_SCRIM)
              .padding(horizontal = 6.dp, vertical = 2.dp),
          )
        }
      }

      // Clean metadata footer outside the photo (aligned bottom baseline across sibling tiles; wraps cleanly at 200% fontScale!)
      val footerMinHeight = if (LocalDensity.current.fontScale >= 1.5f) 104.dp else 78.dp
      val highScaleMeta = LocalDensity.current.fontScale >= 1.5f
      Column(
        Modifier
          .fillMaxWidth()
          .heightIn(min = footerMinHeight)
          .padding(horizontal = 9.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
      ) {
        if (hidden) {
          Text(
            text = stringResource(if (blur.checking(file)) R.string.preview_checking_words else R.string.preview_hidden_words),
            style = SunType.Caption,
            color = t.ink2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        } else {
          val w = file.width
          val h = file.height
          val primaryMeta = if (!highScaleMeta && w != null && h != null && w > 0 && h > 0) {
            "${w}×${h} · ${formatBytes(file.sizeBytes)}"
          } else {
            formatBytes(file.sizeBytes)
          }
          Text(
            text = primaryMeta,
            style = SunType.CaptionBold,
            color = t.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          val storageLabel = stringResource(R.string.organize_storage_label)
          val folderLeaf = file.relativePath.trimEnd('/').substringAfterLast('/').ifEmpty { storageLabel }
          Text(
            text = folderLeaf,
            style = SunType.Caption,
            color = t.ink2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          val reason = item.keepReason
          if (reason != null) {
            Text(
              text = shortKeepReasonText(reason),
              style = SunType.CaptionBold,
              color = if (item.keepRecommended) t.onMarker else t.ink2,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier
                .padding(top = 2.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (item.keepRecommended) t.marker.copy(alpha = 0.85f) else t.paper2)
                .border(1.dp, t.line2.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp),
            )
          }
        }
      }
    }
  }
}

/** 2-column visual gallery row for Old Screenshots and Large Media (Videos / Photos). */
@Composable
private fun VisualGalleryTwoColRow(
  files: List<IndexedFile>,
  selectedIds: Set<Long>,
  onToggleSelected: (Long) -> Unit,
  onPreviewFile: (IndexedFile) -> Unit,
) {
  val screenWidthDp = LocalConfiguration.current.screenWidthDp
  val photoHeight = if (screenWidthDp < 380) 132.dp else 156.dp
  Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    for (file in files) {
      VisualGalleryCard(
        file = file,
        checked = file.id in selectedIds,
        photoHeight = photoHeight,
        onToggleChecked = { onToggleSelected(file.id) },
        onPreview = { onPreviewFile(file) },
        modifier = Modifier.weight(1f),
      )
    }
    if (files.size == 1) {
      Spacer(Modifier.weight(1f))
    }
  }
}

@Composable
private fun VisualGalleryCard(
  file: IndexedFile,
  checked: Boolean,
  photoHeight: Dp,
  onToggleChecked: () -> Unit,
  onPreview: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val hidden = blur.hides(file)
  val cardShape = RoundedCornerShape(14.dp)

  Surface(
    modifier = modifier
      .clip(cardShape)
      .clickable { if (hidden) blur.reveal(file) else onToggleChecked() }
      .testTag("clean-gallery-card-${file.id}"),
    shape = cardShape,
    color = t.paper2,
    border = BorderStroke(if (checked) 2.dp else Sun.Border, if (checked) TILE_TRASH_RED else t.line),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Column(Modifier.fillMaxWidth()) {
      Box(
        Modifier
          .fillMaxWidth()
          .height(photoHeight)
          .background(t.paper),
      ) {
        FileThumbnail(
          file = file,
          modifier = Modifier.fillMaxSize().testTag("clean-thumb-${file.id}"),
          iconSize = 36.dp,
        )

        TileTrashCircleToggle(
          checked = checked,
          onClick = onToggleChecked,
          modifier = Modifier.align(Alignment.TopStart),
        )

        TileExpandBadge(
          onClick = onPreview,
          testTag = "clean-preview-btn-${file.id}",
          modifier = Modifier.align(Alignment.TopEnd),
        )

        val dur = file.durationMs
        if (!hidden && file.kind == FileKind.VIDEO && dur != null && dur > 0L) {
          Text(
            text = formatDuration(dur),
            style = SunType.CaptionBold,
            color = Color.White,
            maxLines = 1,
            modifier = Modifier
              .align(Alignment.BottomEnd)
              .padding(8.dp)
              .clip(RoundedCornerShape(6.dp))
              .background(TILE_OVERLAY_SCRIM)
              .padding(horizontal = 6.dp, vertical = 2.dp),
          )
        }
      }

      Column(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        if (hidden) {
          Text(
            text = stringResource(if (blur.checking(file)) R.string.preview_checking_words else R.string.preview_hidden_words),
            style = SunType.Caption,
            color = t.ink2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        } else {
          Text(
            text = formatBytes(file.sizeBytes),
            style = SunType.CaptionBold,
            color = t.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          val storageLabel = stringResource(R.string.organize_storage_label)
          val folderLeaf = file.relativePath.trimEnd('/').substringAfterLast('/').ifEmpty { storageLabel }
          val dateText = formatShortDate(if (file.dateMillis > 0L) file.dateMillis else file.modifiedMillis)
          val sub = if (dateText.isNotEmpty()) "$folderLeaf · $dateText" else folderLeaf
          Text(
            text = sub,
            style = SunType.Caption,
            color = t.ink2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

@Composable
private fun TileTrashCircleToggle(
  checked: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  testTag: String? = null,
) {
  val desc = stringResource(if (checked) R.string.clean_tile_selected_trash else R.string.clean_tile_select_trash)
  Box(
    modifier
      .size(48.dp)
      .clickable(role = Role.Checkbox, onClick = onClick)
      .semantics { contentDescription = desc }
      .let { if (testTag != null) it.testTag(testTag) else it },
    contentAlignment = Alignment.TopStart,
  ) {
    Box(
      Modifier
        .padding(8.dp)
        .size(26.dp)
        .clip(CircleShape)
        .background(if (checked) TILE_TRASH_RED else TILE_OVERLAY_SCRIM)
        .border(1.5.dp, Color.White, CircleShape),
      contentAlignment = Alignment.Center,
    ) {
      if (checked) {
        Icon(Icons.Outlined.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
      }
    }
  }
}

@Composable
private fun TileExpandBadge(
  onClick: () -> Unit,
  testTag: String,
  modifier: Modifier = Modifier,
) {
  val desc = stringResource(R.string.clean_preview_action)
  Box(
    modifier
      .size(48.dp)
      .clickable(role = Role.Button, onClick = onClick)
      .semantics { contentDescription = desc }
      .testTag(testTag),
    contentAlignment = Alignment.TopEnd,
  ) {
    Box(
      Modifier
        .padding(8.dp)
        .size(30.dp)
        .clip(RoundedCornerShape(9.dp))
        .background(TILE_OVERLAY_SCRIM)
        .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(9.dp)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(Icons.Outlined.OpenInFull, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
    }
  }
}
