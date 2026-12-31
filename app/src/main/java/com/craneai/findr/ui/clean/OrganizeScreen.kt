package com.craneai.findr.ui.clean

import com.craneai.findr.ui.common.appString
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craneai.findr.R
import com.craneai.findr.clean.OrganizeStrategy
import com.craneai.findr.clean.ProposedFolder
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.FileThumbnail
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunType
import com.craneai.findr.ui.theme.sunContentWidth

/**
 * Sunlight Editorial Organize screen powered by Folder Magnet + SparseTiledCsls + 0-LLM Domain Namer.
 *
 * Mobile-first controls:
 * - Clean Folder Picker row (opens a full-width ModalBottomSheet instead of cramped horizontal pills).
 * - Clean 3-segment Strategy control (`Smart` | `Type` | `Date`).
 * - Every proposed file row includes a real [FileThumbnail] (honoring [LocalPreviewBlur]) AND a dedicated
 *   Preview icon button (`Icons.Outlined.Visibility`) to inspect files in-app before moving!
 */
@Composable
fun OrganizeScreen(
  state: OrganizeUiState,
  hasAllFilesAccess: Boolean,
  onLoad: () -> Unit,
  onSelectFolder: (String) -> Unit,
  onSelectStrategy: (OrganizeStrategy) -> Unit,
  onToggleExclude: (Long) -> Unit,
  onApply: () -> Unit,
  onUndo: (String) -> Unit,
  onAllowAccess: () -> Unit,
  onBack: () -> Unit,
  onPreviewFile: (IndexedFile) -> Unit = {},
) {
  val t = LocalSunlight.current
  val latestUndoBatch = state.recentBatches.firstOrNull()

  Column(
    Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background)
      .statusBarsPadding()
      .navigationBarsPadding()
      .testTag("organize-screen"),
  ) {
    // Standalone top bar
    Row(
      Modifier
        .sunContentWidth()
        .padding(horizontal = Sun.S8, vertical = Sun.S8)
        .heightIn(min = 48.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(
        onClick = onBack,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("organize-back-btn"),
      ) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.settings_back), tint = t.ink)
      }
      Column(Modifier.weight(1f).padding(horizontal = Sun.S4)) {
        Text(
          text = stringResource(R.string.organize_title),
          style = SunType.Title,
          color = t.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.semantics { heading() },
        )
        Text(
          text = stringResource(R.string.organize_subtitle),
          style = SunType.Caption,
          color = t.ink2,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
      if (latestUndoBatch != null && !state.applying) {
        OutlinedButton(
          onClick = { onUndo(latestUndoBatch.id) },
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

    OrganizeTabContent(
      state = state,
      hasAllFilesAccess = hasAllFilesAccess,
      onLoad = onLoad,
      onSelectFolder = onSelectFolder,
      onSelectStrategy = onSelectStrategy,
      onToggleExclude = onToggleExclude,
      onApply = onApply,
      onUndo = onUndo,
      onAllowAccess = onAllowAccess,
      onPreviewFile = onPreviewFile,
      modifier = Modifier.weight(1f).fillMaxWidth(),
    )
  }
}

/**
 * Reusable Organize body embedded both inside [CleanHubScreen] (`Organize` tab) and standalone [OrganizeScreen].
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun OrganizeTabContent(
  state: OrganizeUiState,
  hasAllFilesAccess: Boolean,
  onLoad: () -> Unit,
  onSelectFolder: (String) -> Unit,
  onSelectStrategy: (OrganizeStrategy) -> Unit,
  onToggleExclude: (Long) -> Unit,
  onApply: () -> Unit,
  onUndo: (String) -> Unit,
  onAllowAccess: () -> Unit,
  onPreviewFile: (IndexedFile) -> Unit,
  modifier: Modifier = Modifier,
) {
  LaunchedEffect(Unit) { onLoad() }

  val t = LocalSunlight.current
  val fontScale = LocalDensity.current.fontScale
  val activePlan = state.plan
  val selectedMovesCount = remember(activePlan, state.excludedFileIds) {
    activePlan?.folders?.sumOf { f -> f.moves.count { it.file.id !in state.excludedFileIds } } ?: 0
  }
  var showFolderPicker by remember { mutableStateOf(false) }

  Column(modifier.testTag("organize-tab-content")) {
    // Mobile-first Folder Picker Row (zero cramped horizontal pill spam!)
    if (state.folders.isNotEmpty()) {
      val selectedPair = state.folders.firstOrNull { it.first == state.selectedRelFolder } ?: state.folders.first()
      val selectedLabel = selectedPair.first.trimEnd('/').substringAfterLast('/').ifEmpty { selectedPair.first.trimEnd('/') }
      Surface(
        modifier = Modifier
          .sunContentWidth()
          .padding(horizontal = Sun.Gutter, vertical = 4.dp)
          .clip(RoundedCornerShape(14.dp))
          .clickable { showFolderPicker = true }
          .testTag("organize-folder-picker"),
        shape = RoundedCornerShape(14.dp),
        color = t.paper2,
        border = BorderStroke(Sun.Border, t.line),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
      ) {
        Row(
          Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = t.ink, modifier = Modifier.size(20.dp))
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
              text = stringResource(R.string.organize_folder_label),
              style = SunType.Caption,
              color = t.ink2,
              maxLines = 1,
            )
            Text(
              text = "$selectedLabel · ${stringResource(R.string.organize_folder_count, formatCount(selectedPair.second))}",
              style = SunType.Label,
              color = t.ink,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
          Icon(Icons.Rounded.ExpandMore, contentDescription = stringResource(R.string.organize_choose_folder), tint = t.ink2)
        }
      }
    }

    // Mobile-first 3-segment Strategy switch (adapts cleanly to FlowRow at 200% fontScale)
    OrganizeStrategyControl(
      selected = state.strategy,
      compactStack = fontScale >= 1.5f,
      onSelect = onSelectStrategy,
    )

    // Honest storage-access notice if MANAGE_EXTERNAL_STORAGE is not granted
    if (!hasAllFilesAccess) {
      Surface(
        modifier = Modifier
          .sunContentWidth()
          .padding(horizontal = Sun.Gutter, vertical = 6.dp)
          .testTag("organize-access-banner"),
        shape = RoundedCornerShape(14.dp),
        color = t.paper2,
        border = BorderStroke(Sun.Border, t.line),
      ) {
        Column(Modifier.fillMaxWidth().padding(Sun.S12), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(
            appString(R.string.organize_access_needed),
            style = SunType.Body,
            color = t.ink,
          )
          Button(
            onClick = onAllowAccess,
            colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
          ) {
            Text(stringResource(R.string.organize_allow_access), style = SunType.Label)
          }
        }
      }
    }

    // Status banners (apply result, undo result, or friendly UserErrorMapper error)
    state.lastApply?.takeIf { it.movedCount > 0 }?.let { res ->
      CleanStatusNoticeStrip(
        text = stringResource(R.string.organize_applied_summary, formatCount(res.movedCount)),
        actionLabel = res.batchId?.let { stringResource(R.string.organize_undo) },
        onAction = res.batchId?.let { bid -> { onUndo(bid) } },
      )
    }
    state.lastUndo?.takeIf { it.restoredCount > 0 }?.let { res ->
      CleanStatusNoticeStrip(
        text = stringResource(R.string.organize_undone_summary, formatCount(res.restoredCount)),
        actionLabel = null,
        onAction = null,
      )
    }
    state.error?.let { err ->
      CleanStatusNoticeStrip(text = err, actionLabel = null, onAction = null)
    }

    // Main plan body
    Box(Modifier.weight(1f).fillMaxWidth()) {
      when {
        state.loadingFolders || state.scanning -> {
          Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
              CircularProgressIndicator(color = t.ink, strokeWidth = 2.5.dp)
              Text(stringResource(R.string.organize_scanning), style = SunType.Body, color = t.ink2)
            }
          }
        }

        state.folders.isEmpty() -> {
          Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
              text = stringResource(R.string.organize_no_folders),
              style = SunType.Body,
              color = t.ink2,
              modifier = Modifier.padding(Sun.Gutter),
            )
          }
        }

        activePlan == null || activePlan.folders.isEmpty() -> {
          Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
              text = stringResource(R.string.organize_nothing_to_move),
              style = SunType.Body,
              color = t.ink2,
              modifier = Modifier.padding(Sun.Gutter),
            )
          }
        }

        else -> {
          LazyColumn(
            contentPadding = PaddingValues(horizontal = Sun.Gutter, vertical = Sun.S8),
            verticalArrangement = Arrangement.spacedBy(Sun.S12),
            modifier = Modifier.fillMaxSize().sunContentWidth().testTag("organize-plan-list"),
          ) {
            item(key = "plan-summary", contentType = "summary") {
              Text(
                text = stringResource(
                  R.string.organize_plan_summary,
                  formatCount(selectedMovesCount),
                  formatCount(activePlan.folders.size),
                ),
                style = SunType.CaptionBold,
                color = t.ink2,
              )
            }
            items(activePlan.folders, key = { it.id }, contentType = { "folder-card" }) { folder ->
              ProposedFolderCard(
                folder = folder,
                excludedIds = state.excludedFileIds,
                onToggleExclude = onToggleExclude,
                onPreviewFile = onPreviewFile,
              )
            }
            item(key = "bottom-pad", contentType = "spacer") { Spacer(Modifier.height(12.dp)) }
          }
        }
      }
    }

    // Sticky bottom Apply CTA (honest: enabled ONLY when allFiles access is granted and >= 1 file selected)
    if (activePlan != null && activePlan.folders.isNotEmpty() && hasAllFilesAccess) {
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
            onClick = onApply,
            enabled = selectedMovesCount > 0 && !state.applying,
            colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 50.dp)
              .testTag("organize-apply-btn"),
          ) {
            if (state.applying) {
              CircularProgressIndicator(color = t.onMarker, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(10.dp))
              Text(stringResource(R.string.organize_applying), style = SunType.Label)
            } else {
              Text(
                text = stringResource(R.string.organize_apply_cta, formatCount(selectedMovesCount)),
                style = SunType.Label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }
    }
  }

  // Folder Picker bottom sheet
  if (showFolderPicker) {
    ModalBottomSheet(
      onDismissRequest = { showFolderPicker = false },
      sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
      containerColor = MaterialTheme.colorScheme.background,
      tonalElevation = 0.dp,
    ) {
      Column(
        Modifier
          .fillMaxWidth()
          .navigationBarsPadding()
          .padding(horizontal = Sun.Gutter, vertical = Sun.S8)
          .testTag("organize-folder-sheet"),
        verticalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        Text(
          text = stringResource(R.string.organize_choose_folder),
          style = SunType.Title,
          color = t.ink,
          modifier = Modifier.padding(bottom = 4.dp).semantics { heading() },
        )
        LazyColumn(
          verticalArrangement = Arrangement.spacedBy(6.dp),
          modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
        ) {
          items(state.folders, key = { it.first }, contentType = { "folder-row" }) { (rel, count) ->
            val isSelected = rel == state.selectedRelFolder
            val label = rel.trimEnd('/').substringAfterLast('/').ifEmpty { rel.trimEnd('/') }
            val shape = RoundedCornerShape(12.dp)
            Row(
              Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(if (isSelected) t.marker.copy(alpha = 0.25f) else t.paper2)
                .border(1.dp, if (isSelected) t.ink else t.line, shape)
                .clickable {
                  showFolderPicker = false
                  onSelectFolder(rel)
                }
                .padding(horizontal = 14.dp, vertical = 12.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Icon(Icons.Outlined.Folder, contentDescription = null, tint = t.ink, modifier = Modifier.size(20.dp))
              Column(Modifier.weight(1f)) {
                Text(label, style = SunType.Label, color = t.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                  text = "${rel.trimEnd('/')} · ${stringResource(R.string.organize_folder_count, formatCount(count))}",
                  style = SunType.Caption,
                  color = t.ink2,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
              if (isSelected) {
                Icon(Icons.Outlined.Check, contentDescription = null, tint = t.ink, modifier = Modifier.size(20.dp))
              }
            }
          }
        }
        Spacer(Modifier.height(Sun.S12))
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OrganizeStrategyControl(
  selected: OrganizeStrategy,
  compactStack: Boolean,
  onSelect: (OrganizeStrategy) -> Unit,
) {
  val t = LocalSunlight.current
  val options = listOf(
    OrganizeStrategy.SMART_TOPICS_MAGNET to stringResource(R.string.organize_strategy_short_smart),
    OrganizeStrategy.FILE_TYPE to stringResource(R.string.organize_strategy_short_type),
    OrganizeStrategy.YEAR_MONTH to stringResource(R.string.organize_strategy_short_date),
  )

  if (compactStack) {
    FlowRow(
      Modifier
        .sunContentWidth()
        .padding(horizontal = Sun.Gutter, vertical = 6.dp)
        .testTag("organize-strategy-selector"),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      for ((strategy, label) in options) {
        val isSel = strategy == selected
        val shape = RoundedCornerShape(10.dp)
        Box(
          Modifier
            .clip(shape)
            .background(if (isSel) t.marker else t.paper2)
            .border(1.dp, if (isSel) t.onMarker else t.line, shape)
            .clickable(role = Role.Tab) { onSelect(strategy) }
            .semantics { this.selected = isSel }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
          Text(label, style = SunType.CaptionBold, color = if (isSel) t.onMarker else t.ink, maxLines = 1)
        }
      }
    }
  } else {
    val trackShape = RoundedCornerShape(12.dp)
    Row(
      Modifier
        .sunContentWidth()
        .padding(horizontal = Sun.Gutter, vertical = 6.dp)
        .clip(trackShape)
        .background(t.paper2)
        .border(1.dp, t.line, trackShape)
        .padding(3.dp)
        .testTag("organize-strategy-selector"),
      horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
      for ((strategy, label) in options) {
        val isSel = strategy == selected
        val segShape = RoundedCornerShape(9.dp)
        Box(
          Modifier
            .weight(1f)
            .heightIn(min = 38.dp)
            .clip(segShape)
            .background(if (isSel) t.marker else t.paper2)
            .clickable(role = Role.Tab) { onSelect(strategy) }
            .semantics { this.selected = isSel }
            .padding(horizontal = 8.dp, vertical = 8.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = label,
            style = SunType.CaptionBold,
            color = if (isSel) t.onMarker else t.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

@Composable
internal fun CleanStatusNoticeStrip(
  text: String,
  actionLabel: String?,
  onAction: (() -> Unit)?,
) {
  val t = LocalSunlight.current
  val shape = RoundedCornerShape(12.dp)
  Row(
    Modifier
      .sunContentWidth()
      .padding(horizontal = Sun.Gutter, vertical = 4.dp)
      .clip(shape)
      .background(t.paper2)
      .border(1.dp, t.line, shape)
      .padding(horizontal = 12.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(text = text, style = SunType.Caption, color = t.ink, modifier = Modifier.weight(1f))
    if (actionLabel != null && onAction != null) {
      Text(
        text = actionLabel,
        style = SunType.CaptionBold,
        color = t.onMarker,
        modifier = Modifier
          .clip(RoundedCornerShape(8.dp))
          .background(t.marker)
          .clickable(onClick = onAction)
          .padding(horizontal = 10.dp, vertical = 6.dp),
      )
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProposedFolderCard(
  folder: ProposedFolder,
  excludedIds: Set<Long>,
  onToggleExclude: (Long) -> Unit,
  onPreviewFile: (IndexedFile) -> Unit,
) {
  val t = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  var expanded by remember(folder.id) { mutableStateOf(folder.moves.size <= 4) }
  val activeCount = folder.moves.count { it.file.id !in excludedIds }
  val shape = RoundedCornerShape(16.dp)

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("organize-folder-card-${folder.id}"),
    shape = shape,
    color = t.paper2,
    border = BorderStroke(Sun.Border, t.line),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Column(Modifier.fillMaxWidth().padding(Sun.S12), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(
        Modifier
          .fillMaxWidth()
          .clickable { expanded = !expanded },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = if (folder.isExistingFolder) Icons.Outlined.Folder else Icons.Outlined.CreateNewFolder,
          contentDescription = null,
          tint = t.ink,
          modifier = Modifier.size(22.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
          Text(
            text = folder.name,
            style = SunType.Label,
            color = t.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            val badgeBg = if (folder.isExistingFolder) t.marker else t.paper
            val badgeFg = if (folder.isExistingFolder) t.onMarker else t.ink2
            Text(
              text = stringResource(if (folder.isExistingFolder) R.string.organize_badge_existing else R.string.organize_badge_new),
              style = SunType.CaptionBold,
              color = badgeFg,
              modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(badgeBg)
                .border(1.dp, t.line2.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                .padding(horizontal = 7.dp, vertical = 2.dp),
            )
            Text(
              text = stringResource(R.string.organize_folder_count, formatCount(activeCount)),
              style = SunType.Caption,
              color = t.ink2,
              modifier = Modifier.align(Alignment.CenterVertically),
            )
          }
        }
        Icon(
          imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
          contentDescription = null,
          tint = t.ink2,
        )
      }

      if (expanded) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          for (m in folder.moves) {
            val checked = m.file.id !in excludedIds
            val hidden = blur.hides(m.file)
            Row(
              Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(t.paper.copy(alpha = 0.6f))
                .clickable { onToggleExclude(m.file.id) }
                .padding(vertical = 4.dp, horizontal = 4.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Checkbox(
                checked = checked,
                onCheckedChange = { onToggleExclude(m.file.id) },
                colors = CheckboxDefaults.colors(checkedColor = t.ink, checkmarkColor = t.paper),
              )
              FileThumbnail(
                file = m.file,
                modifier = Modifier
                  .size(48.dp)
                  .clip(RoundedCornerShape(8.dp))
                  .clickable(onClickLabel = stringResource(R.string.clean_preview_action)) {
                    if (hidden) blur.reveal(m.file) else onPreviewFile(m.file)
                  }
                  .testTag("organize-thumb-${m.file.id}"),
                iconSize = 22.dp,
              )
              Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                  text = m.file.name,
                  style = SunType.Caption,
                  color = if (checked) t.ink else t.ink2.copy(alpha = 0.6f),
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
                )
                Text(
                  text = formatBytes(m.file.sizeBytes),
                  style = SunType.Caption,
                  color = t.ink2,
                  maxLines = 1,
                )
              }
              IconButton(
                onClick = { onPreviewFile(m.file) },
                modifier = Modifier
                  .minimumInteractiveComponentSize()
                  .testTag("organize-preview-btn-${m.file.id}"),
              ) {
                Icon(
                  imageVector = Icons.Outlined.Visibility,
                  contentDescription = stringResource(R.string.clean_preview_action),
                  tint = t.ink2,
                  modifier = Modifier.size(20.dp),
                )
              }
            }
          }
        }
      }
    }
  }
}
