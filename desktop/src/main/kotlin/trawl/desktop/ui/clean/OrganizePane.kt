package trawl.desktop.ui.clean

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.IndexStore
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import java.io.File
import java.nio.file.Path
import kotlin.math.roundToInt
import trawl.desktop.clean.OrganizationPlan
import trawl.desktop.clean.OrganizeStrategy
import trawl.desktop.clean.ProposedFolder
import trawl.desktop.clean.ProposedMove
import trawl.desktop.privacy.LocalPreviewBlur
import trawl.desktop.t
import trawl.desktop.tn
import trawl.desktop.ui.Badge
import trawl.desktop.ui.FilterChip
import trawl.desktop.ui.Icons
import trawl.desktop.ui.PreviewFacts
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunCard
import trawl.desktop.ui.SunDivider
import trawl.desktop.ui.SunIconButton
import trawl.desktop.ui.SunOutlinedButton
import trawl.desktop.ui.SunProgress
import trawl.desktop.ui.SunTextButton
import trawl.desktop.ui.SunType
import trawl.desktop.ui.search.PickMark
import trawl.desktop.ui.sunHover

/** Subtle info-blue accent for Existing Folder Magnet cards in both Light & Dark themes. */
private val MAGNET_ACCENT_DARK = Color(0xFF60A5FA)
private val MAGNET_ACCENT_LIGHT = Color(0xFF1D4ED8)

internal fun organizeStrategyLabel(strategy: OrganizeStrategy): String = when (strategy) {
  OrganizeStrategy.SMART_TOPICS_MAGNET -> t("organize_strat_smart")
  OrganizeStrategy.SIMILAR_ITEMS -> t("organize_strat_similar")
  OrganizeStrategy.FILE_TYPE -> t("organize_strat_type")
  OrganizeStrategy.YEAR_MONTH -> t("organize_strat_date")
  OrganizeStrategy.TYPE_AND_DATE -> t("organize_strat_type_date")
}

internal fun organizeStrategyLabelFromName(name: String): String {
  val parsed = runCatching { OrganizeStrategy.valueOf(name) }.getOrNull() ?: OrganizeStrategy.parseCli(name)
  return parsed?.let(::organizeStrategyLabel) ?: name
}

internal fun organizeApplyButtonLabel(fileCount: Int, folderCount: Int): String = when {
  fileCount <= 0 || folderCount <= 0 -> t("organize_apply_empty")
  fileCount == 1 && folderCount == 1 -> t("organize_apply_btn_one_file")
  folderCount == 1 -> t("organize_apply_btn_one_folder", formatCount(fileCount))
  else -> t("organize_apply_btn", formatCount(fileCount), formatCount(folderCount))
}

internal fun organizeMovedSummaryLabel(fileCount: Int, folderCount: Int): String = when {
  fileCount == 1 && folderCount == 1 -> t("organize_moved_notice_one")
  folderCount == 1 -> t("organize_moved_notice_one_folder", formatCount(fileCount))
  else -> t("organize_moved_notice", formatCount(fileCount), formatCount(folderCount))
}

/**
 * Dry-Run Preview & Organize pane (Board 5):
 * - Source selector (quick watched/common folder chips + Choose folder…, or N selected files pill from Multi-Select)
 * - Destination selector (Inside source folder / Choose destination…)
 * - 5 classification strategy chips
 * - Scrollable 2-column (1-column compact) Existing Folder Magnet & inline-editable New Folder cards
 * - Expandable dashed "Leave untouched" outlier strip
 * - Post-move confirmation bar with 1-click Undo
 */
@Composable
internal fun OrganizePane(
  plan: OrganizationPlan?,
  loading: Boolean,
  error: String?,
  compact: Boolean,
  quickFolders: List<String>,
  selectedFiles: List<IndexedFile>?,
  sourceFolder: String?,
  destRoot: String?,
  strategy: OrganizeStrategy,
  excludedFileIds: Set<Long>,
  folderRenames: Map<String, String>,
  lastBatchId: String?,
  lastSummary: Pair<Int, Int>?,
  onSelectSourceFolder: (Path) -> Unit,
  onPickSourceFolder: () -> Path?,
  onSwitchToFolderMode: () -> Unit,
  onSelectDestInsideSource: () -> Unit,
  onPickDestRoot: () -> Path?,
  onSelectStrategy: (OrganizeStrategy) -> Unit,
  onToggleFileIncluded: (Long) -> Unit,
  onToggleFolderIncluded: (ProposedFolder) -> Unit,
  onRenameFolder: (folderId: String, newName: String) -> Unit,
  onResetPlan: () -> Unit,
  onApply: () -> Unit,
  onUndoLastBatch: (String) -> Unit,
  onPreview: (IndexedFile, List<IndexedFile>) -> Unit,
  onRegisterCancelEdit: ((() -> Boolean)?) -> Unit = {},
  fileOf: (IndexedFile) -> File,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val isDark = tk.paper.red < 0.5f
  val magnetAccent = if (isDark) MAGNET_ACCENT_DARK else MAGNET_ACCENT_LIGHT
  var untouchedExpanded by remember(plan) { mutableStateOf(false) }
  var editingFolderId by remember(plan) { mutableStateOf<String?>(null) }
  var preEditFolderName by remember(plan) { mutableStateOf<String?>(null) }

  fun cancelActiveEdit(): Boolean {
    val activeId = editingFolderId ?: return false
    preEditFolderName?.let { prev -> onRenameFolder(activeId, prev) }
    editingFolderId = null
    preEditFolderName = null
    return true
  }

  SideEffect { onRegisterCancelEdit { cancelActiveEdit() } }
  DisposableEffect(Unit) { onDispose { onRegisterCancelEdit(null) } }

  val activeFileCount = remember(plan, excludedFileIds) {
    plan?.folders?.sumOf { f -> f.moves.count { it.file.id !in excludedFileIds } } ?: 0
  }
  val activeFolderCount = remember(plan, excludedFileIds) {
    plan?.folders?.count { f -> f.moves.any { it.file.id !in excludedFileIds } } ?: 0
  }
  val allPlanFiles = remember(plan) {
    buildList {
      plan?.folders?.forEach { f -> f.moves.forEach { add(it.file) } }
      plan?.untouched?.let { addAll(it) }
    }
  }

  Column(modifier, verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
    // Source & Destination bar
    Column(
      Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(tk.paper2)
        .border(Sun.Hairline, tk.line2, RoundedCornerShape(10.dp))
        .padding(horizontal = Sun.S12, vertical = Sun.S12),
      verticalArrangement = Arrangement.spacedBy(Sun.S8),
    ) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        Text(t("organize_source_label"), style = SunType.CaptionBold, color = tk.ink2, modifier = Modifier.width(74.dp))
        if (!selectedFiles.isNullOrEmpty()) {
          Badge(tn("organize_selected_files", selectedFiles.size, formatCount(selectedFiles.size)), marker = true)
          Spacer(Modifier.weight(1f))
          SunTextButton(onClick = onSwitchToFolderMode) {
            Text(t("organize_switch_to_folder"), style = SunType.CaptionBold)
          }
        } else {
          Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Sun.S8),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            quickFolders.distinct().take(4).forEach { folder ->
              val name = File(folder).name.ifBlank { folder }
              val selected = sourceFolder != null && runCatching {
                File(sourceFolder).canonicalPath == File(folder).canonicalPath
              }.getOrDefault(sourceFolder == folder)
              FilterChip(
                label = name,
                icon = Icons.Folder,
                selected = selected,
                onClick = { onSelectSourceFolder(File(folder).toPath()) },
              )
            }
            SunOutlinedButton(onClick = { onPickSourceFolder()?.let(onSelectSourceFolder) }) {
              Icon(Icons.FolderOpen, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
              Spacer(Modifier.width(4.dp))
              Text(t("organize_choose_folder"), style = SunType.CaptionBold)
            }
          }
        }
      }

      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        Text(t("organize_dest_label"), style = SunType.CaptionBold, color = tk.ink2, modifier = Modifier.width(74.dp))
        Row(
          Modifier.weight(1f).horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(Sun.S8),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          if (sourceFolder != null) {
            val insideSelected = destRoot == null || runCatching {
              File(destRoot).canonicalPath == File(sourceFolder).canonicalPath
            }.getOrDefault(destRoot == sourceFolder)
            FilterChip(
              label = t("organize_dest_inside"),
              icon = null,
              selected = insideSelected,
              onClick = onSelectDestInsideSource,
            )
          }
          SunOutlinedButton(onClick = { onPickDestRoot() }) {
            Icon(Icons.DriveFileMove, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(4.dp))
            val destLabel = destRoot?.takeIf { it.isNotBlank() && it != sourceFolder }?.let {
              compactDisplayPath(it, keepSegments = 2)
            } ?: t("organize_dest_choose")
            Text(destLabel, style = SunType.CaptionBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }
      }
    }

    // 5 Strategy chips (full width so all 5 stay legible with zero clipping)
    Row(
      Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(Sun.S8),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      OrganizeStrategy.entries.forEach { strat ->
        FilterChip(
          label = organizeStrategyLabel(strat),
          icon = if (strat == OrganizeStrategy.SMART_TOPICS_MAGNET) Icons.Sparkles else null,
          selected = strategy == strat,
          onClick = { onSelectStrategy(strat) },
        )
      }
    }

    // Inline post-move Undo confirmation bar
    if (lastBatchId != null && lastSummary != null) {
      val barShape = RoundedCornerShape(10.dp)
      Row(
        Modifier.fillMaxWidth().clip(barShape).background(tk.good.copy(alpha = 0.12f))
          .border(Sun.Hairline, tk.good, barShape)
          .padding(horizontal = Sun.S16, vertical = Sun.S8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sun.S12),
      ) {
        Icon(Icons.Check, contentDescription = null, tint = tk.good, modifier = Modifier.size(Sun.IconSmall))
        Text(
          organizeMovedSummaryLabel(lastSummary.first, lastSummary.second),
          style = SunType.Label,
          color = tk.ink,
          modifier = Modifier.weight(1f),
        )
        SunOutlinedButton(onClick = { onUndoLastBatch(lastBatchId) }) {
          Icon(Icons.Undo, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(4.dp))
          Text(t("organize_undo_btn"), style = SunType.Label)
        }
      }
    }

    if (error != null) {
      SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(Sun.S12), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
          Icon(Icons.Warning, contentDescription = null, tint = tk.danger, modifier = Modifier.size(Sun.IconSmall))
          Text(error, style = SunType.Body, color = tk.danger, modifier = Modifier.weight(1f))
        }
      }
    }

    when {
      loading && plan == null -> SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Sun.S20), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
          Text(t("organize_planning_title"), style = SunType.Heading, color = tk.ink)
          Text(t("organize_planning_body"), style = SunType.Body, color = tk.ink2)
          SunProgress(null, thickness = 8.dp)
        }
      }
      plan == null -> Box(Modifier.weight(1f).fillMaxWidth()) {
        OrganizeEmptyCard(Icons.FolderOpen, t("organize_empty_title"), t("organize_empty_body"))
      }
      plan.folders.isEmpty() && plan.untouched.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth()) {
        OrganizeEmptyCard(Icons.Check, t("organize_nothing_title"), t("organize_nothing_body"))
      }
      else -> {
        if (loading) SunProgress(null, thickness = 4.dp)
        val cols = if (compact) 1 else 2
        val listState = rememberLazyListState()
        Box(Modifier.weight(1f).fillMaxWidth()) {
          LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(Sun.S12),
          ) {
            if (plan.folders.isEmpty()) {
              item(key = "nothing") {
                OrganizeEmptyCard(Icons.Check, t("organize_nothing_title"), t("organize_nothing_body"))
              }
            } else {
              val rows = plan.folders.chunked(cols)
              items(rows, key = { r -> r.joinToString("|") { it.id } }) { rowFolders ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
                  rowFolders.forEach { folder ->
                    ProposedFolderCard(
                      folder = folder,
                      displayName = folderRenames[folder.id] ?: folder.name,
                      editing = editingFolderId == folder.id,
                      excludedFileIds = excludedFileIds,
                      magnetAccent = magnetAccent,
                      onStartEdit = {
                        editingFolderId = folder.id
                        preEditFolderName = folderRenames[folder.id] ?: folder.name
                      },
                      onCancelEdit = { cancelActiveEdit() },
                      onFinishEdit = {
                        editingFolderId = null
                        preEditFolderName = null
                      },
                      onToggleFolder = { onToggleFolderIncluded(folder) },
                      onToggleFile = onToggleFileIncluded,
                      onRename = { newName -> onRenameFolder(folder.id, newName) },
                      onPreview = { f -> onPreview(f, allPlanFiles) },
                      fileOf = fileOf,
                      modifier = Modifier.weight(1f),
                    )
                  }
                  repeat(cols - rowFolders.size) { Spacer(Modifier.weight(1f)) }
                }
              }
            }

            if (plan.untouched.isNotEmpty()) {
              item(key = "untouched") {
                UntouchedOutliersCard(
                  files = plan.untouched,
                  expanded = untouchedExpanded,
                  onToggleExpand = { untouchedExpanded = !untouchedExpanded },
                  onPreview = { f -> onPreview(f, plan.untouched) },
                  fileOf = fileOf,
                )
              }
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

    // Bottom action bar: plan summary + Reset plan + Primary Sun-Gold Apply CTA
    if (plan != null) {
      SunDivider()
      val untouchedCount = plan.untouched.size + (plan.totalMoves - activeFileCount)
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        if (!compact) {
          Text(
            t(
              "organize_plan_summary",
              tn("organize_folders_count", activeFolderCount, formatCount(activeFolderCount)),
              formatCount(activeFileCount),
              formatCount(untouchedCount),
            ),
            style = SunType.CaptionBold,
            color = tk.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Spacer(Modifier.weight(1f))
        if (excludedFileIds.isNotEmpty() || folderRenames.isNotEmpty()) {
          SunOutlinedButton(onClick = onResetPlan, enabled = !loading) {
            Text(t("organize_reset_plan"), style = SunType.Label)
          }
        }
        Button(
          onClick = onApply,
          enabled = activeFileCount > 0 && activeFolderCount > 0 && !loading,
          modifier = Modifier.heightIn(min = Sun.Target),
          shape = RoundedCornerShape(10.dp),
          colors = ButtonDefaults.buttonColors(containerColor = tk.marker, contentColor = tk.onMarker),
        ) {
          Icon(Icons.DriveFileMove, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(organizeApplyButtonLabel(activeFileCount, activeFolderCount), style = SunType.Label)
        }
      }
    }
  }
}

@Composable
private fun ProposedFolderCard(
  folder: ProposedFolder,
  displayName: String,
  editing: Boolean,
  excludedFileIds: Set<Long>,
  magnetAccent: Color,
  onStartEdit: () -> Unit,
  onCancelEdit: () -> Unit,
  onFinishEdit: () -> Unit,
  onToggleFolder: () -> Unit,
  onToggleFile: (Long) -> Unit,
  onRename: (String) -> Unit,
  onPreview: (IndexedFile) -> Unit,
  fileOf: (IndexedFile) -> File,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  var draft by remember(folder.id, editing) { mutableStateOf(displayName) }

  val includedCount = folder.moves.count { it.file.id !in excludedFileIds }
  val groupState = when {
    includedCount == 0 -> GroupCheckState.UNCHECKED
    includedCount >= folder.moves.size -> GroupCheckState.CHECKED
    else -> GroupCheckState.INDETERMINATE
  }
  val cardShape = RoundedCornerShape(12.dp)
  val borderColor = if (folder.isExistingFolder) magnetAccent.copy(alpha = 0.60f) else tk.line2
  val pillFg = if (folder.isExistingFolder) magnetAccent else tk.ink
  val pillBg = if (folder.isExistingFolder) magnetAccent.copy(alpha = 0.14f) else tk.marker.copy(alpha = 0.22f)
  val pillBorder = if (folder.isExistingFolder) magnetAccent.copy(alpha = 0.65f) else tk.marker

  Column(
    modifier.clip(cardShape).background(tk.paper2).border(Sun.Hairline, borderColor, cardShape).padding(Sun.S12),
    verticalArrangement = Arrangement.spacedBy(Sun.S8),
  ) {
    // Card header: group checkbox + folder name (inline-editable for new folders) + Existing/New pill + file count
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      OrganizeGroupPickMark(state = groupState, onClick = onToggleFolder)
      if (editing && !folder.isExistingFolder) {
        BasicTextField(
          value = draft,
          onValueChange = { next ->
            draft = next
            val cleaned = next.trim()
            if (cleaned.isNotEmpty()) onRename(cleaned)
          },
          singleLine = true,
          textStyle = SunType.Label.copy(color = tk.ink),
          cursorBrush = SolidColor(tk.ink),
          modifier = Modifier.weight(1f).clip(RoundedCornerShape(6.dp)).background(tk.paper)
            .border(Sun.Border, tk.focus, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .onPreviewKeyEvent { e ->
              if (e.type == KeyEventType.KeyDown && e.key == Key.Enter) {
                val cleaned = draft.trim()
                if (cleaned.isNotEmpty()) onRename(cleaned)
                onFinishEdit()
                true
              } else if (e.type == KeyEventType.KeyDown && e.key == Key.Escape) {
                onCancelEdit()
                true
              } else false
            },
        )
        SunIconButton(Icons.Check, t("action_done"), {
          val cleaned = draft.trim()
          if (cleaned.isNotEmpty()) onRename(cleaned)
          onFinishEdit()
        })
      } else {
        Row(
          Modifier.weight(1f).then(
            if (!folder.isExistingFolder) {
              Modifier.clip(RoundedCornerShape(6.dp)).pointerHoverIcon(PointerIcon.Hand)
                .clickable(role = Role.Button) { onStartEdit() }
                .padding(horizontal = 4.dp, vertical = 2.dp)
            } else Modifier,
          ),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Icon(
            if (folder.isExistingFolder) Icons.FolderOpen else Icons.Folder,
            contentDescription = null,
            tint = if (folder.isExistingFolder) magnetAccent else tk.ink,
            modifier = Modifier.size(Sun.IconSmall),
          )
          Text(
            if (folder.isExistingFolder) folder.name else displayName,
            style = SunType.Label,
            color = tk.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
          )
          if (!folder.isExistingFolder) {
            Icon(Icons.Edit, contentDescription = t("organize_rename_folder"), tint = tk.ink2, modifier = Modifier.size(14.dp))
          }
        }
      }

      val pillText = if (folder.isExistingFolder) {
        val pct = folder.matchScore?.let { (it * 100f).roundToInt().coerceIn(50, 99) }
        if (pct != null) t("organize_existing_pill", pct.toString()) else t("organize_existing_pill_plain")
      } else {
        t("organize_new_pill")
      }
      Box(
        Modifier.clip(CircleShape).background(pillBg).border(Sun.Hairline, pillBorder, CircleShape)
          .padding(horizontal = 8.dp, vertical = 2.dp),
      ) {
        Text(pillText, style = SunType.CaptionBold, color = pillFg, maxLines = 1)
      }
    }

    SunDivider()

    // File rows inside this proposed folder
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      folder.moves.forEach { move ->
        ProposedMoveRow(
          move = move,
          included = move.file.id !in excludedFileIds,
          hidden = blur.hides(move.file),
          diskFile = fileOf(move.file),
          onToggle = { onToggleFile(move.file.id) },
          onPreview = { onPreview(move.file) },
        )
      }
    }

    if (folder.isExistingFolder) {
      val parentDir = remember(folder.destDir) {
        compactDisplayPath(File(folder.destDir).parent.orEmpty(), keepSegments = 2)
      }
      if (parentDir.isNotBlank()) {
        Text(parentDir, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    } else if (!editing) {
      Text(t("organize_rename_hint"), style = SunType.Caption, color = tk.ink2)
    }
  }
}

@Composable
private fun ProposedMoveRow(
  move: ProposedMove,
  included: Boolean,
  hidden: Boolean,
  diskFile: File,
  onToggle: () -> Unit,
  onPreview: () -> Unit,
) {
  val tk = LocalSunlight.current
  val f = move.file
  val rowShape = RoundedCornerShape(8.dp)
  Row(
    Modifier.fillMaxWidth().clip(rowShape)
      .background(if (included) tk.paper else tk.paper.copy(alpha = 0.45f))
      .border(Sun.Hairline, if (included) tk.line2 else tk.line2.copy(alpha = 0.4f), rowShape)
      .sunHover(rowShape).pointerHoverIcon(PointerIcon.Hand)
      .clickable(role = Role.Checkbox, onClick = onToggle)
      .padding(horizontal = Sun.S8, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(Sun.S8),
  ) {
    PickMark(on = included)
    Box(
      Modifier.size(30.dp).clip(RoundedCornerShape(6.dp)).background(tk.paper2)
        .border(Sun.Hairline, tk.line2, RoundedCornerShape(6.dp)),
      contentAlignment = Alignment.Center,
    ) {
      CleanFileThumb(file = f, diskFile = diskFile, hidden = hidden, side = 96, modifier = Modifier.fillMaxSize())
    }
    Text(
      if (hidden) t("hidden_tile") else f.name,
      style = SunType.Body,
      color = if (included) tk.ink else tk.ink2,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f),
    )
    move.matchScore?.let { score ->
      val pct = (score * 100f).roundToInt().coerceIn(50, 99)
      Text("$pct%", style = SunType.CaptionBold, color = tk.ink2, maxLines = 1)
    }
    Text(formatBytes(f.sizeBytes), style = SunType.Caption, color = tk.ink2, maxLines = 1)
    SunIconButton(Icons.Visibility, t("clean_preview"), onPreview)
  }
}

@Composable
private fun UntouchedOutliersCard(
  files: List<IndexedFile>,
  expanded: Boolean,
  onToggleExpand: () -> Unit,
  onPreview: (IndexedFile) -> Unit,
  fileOf: (IndexedFile) -> File,
) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val shape = RoundedCornerShape(10.dp)
  Column(
    Modifier.fillMaxWidth().clip(shape).background(tk.paper2.copy(alpha = 0.65f))
      .border(Sun.Hairline, tk.line2, shape)
      .padding(horizontal = Sun.S16, vertical = Sun.S12),
    verticalArrangement = Arrangement.spacedBy(Sun.S8),
  ) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          tn("organize_untouched_header", files.size, formatCount(files.size)),
          style = SunType.Label,
          color = tk.ink,
        )
        Text(t("organize_untouched_body"), style = SunType.Caption, color = tk.ink2)
      }
      SunTextButton(onClick = onToggleExpand) {
        Text(if (expanded) t("organize_hide_untouched") else t("organize_review_untouched"), style = SunType.Label)
      }
    }
    if (expanded) {
      SunDivider()
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        files.forEach { f ->
          val hidden = blur.hides(f)
          val diskFile = fileOf(f)
          Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(tk.paper)
              .padding(horizontal = Sun.S8, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sun.S8),
          ) {
            Box(
              Modifier.size(24.dp).clip(RoundedCornerShape(4.dp)).background(tk.paper2),
              contentAlignment = Alignment.Center,
            ) {
              CleanFileThumb(file = f, diskFile = diskFile, hidden = hidden, side = 64, modifier = Modifier.fillMaxSize())
            }
            Text(
              if (hidden) t("hidden_tile") else f.name,
              style = SunType.CaptionBold,
              color = tk.ink,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f),
            )
            Text(formatBytes(f.sizeBytes), style = SunType.Caption, color = tk.ink2)
            SunIconButton(Icons.Visibility, t("clean_preview"), { onPreview(f) })
          }
        }
      }
    }
  }
}

@Composable
private fun OrganizeGroupPickMark(state: GroupCheckState, onClick: () -> Unit) {
  val tk = LocalSunlight.current
  val filled = state != GroupCheckState.UNCHECKED
  val desc = if (filled) t("organize_group_deselect") else t("organize_group_select")
  Box(
    Modifier.size(34.dp).clip(RoundedCornerShape(8.dp))
      .pointerHoverIcon(PointerIcon.Hand)
      .clickable(role = Role.Checkbox, onClick = onClick)
      .semantics { contentDescription = desc },
    contentAlignment = Alignment.Center,
  ) {
    Box(
      Modifier.size(20.dp).clip(RoundedCornerShape(5.dp))
        .background(if (filled) tk.marker else tk.paper)
        .border(Sun.Border, if (filled) tk.onMarker else tk.line, RoundedCornerShape(5.dp)),
      contentAlignment = Alignment.Center,
    ) {
      when (state) {
        GroupCheckState.CHECKED -> Icon(Icons.Check, contentDescription = null, tint = tk.onMarker, modifier = Modifier.size(14.dp))
        GroupCheckState.INDETERMINATE -> Box(Modifier.width(9.dp).height(2.dp).clip(CircleShape).background(tk.onMarker))
        GroupCheckState.UNCHECKED -> Unit
      }
    }
  }
}

/** Undo History tab inside Clean & Organize: lists every recorded move batch with 1-click Undo. */
@Composable
internal fun UndoHistoryPane(
  batches: List<IndexStore.StoredOrgBatch>,
  onUndo: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  Column(modifier, verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(t("organize_history_title"), style = SunType.Heading, color = tk.ink)
      Text(t("organize_history_subtitle"), style = SunType.Caption, color = tk.ink2)
    }
    if (batches.isEmpty()) {
      OrganizeEmptyCard(Icons.Undo, t("organize_history_empty_title"), t("organize_history_empty_body"))
    } else {
      val listState = rememberLazyListState()
      Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxSize().padding(end = 12.dp),
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          items(batches, key = { it.id }) { batch ->
            val shape = RoundedCornerShape(10.dp)
            val undone = batch.undoneAtMs != null
            Row(
              Modifier.fillMaxWidth().clip(shape).background(tk.paper2).border(Sun.Hairline, tk.line2, shape)
                .padding(horizontal = Sun.S16, vertical = Sun.S12),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(Sun.S12),
            ) {
              Icon(
                if (undone) Icons.Check else Icons.Undo,
                contentDescription = null,
                tint = if (undone) tk.ink2 else tk.good,
                modifier = Modifier.size(Sun.Icon),
              )
              Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val displaySource = remember(batch.sourceLabel) {
                  if (batch.sourceLabel.contains('/') || batch.sourceLabel.contains('\\')) {
                    compactDisplayPath(batch.sourceLabel, keepSegments = 2)
                  } else {
                    batch.sourceLabel
                  }
                }
                Text(displaySource, style = SunType.Label, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val meta = t(
                  "organize_history_meta",
                  tn("count_files", batch.fileCount, formatCount(batch.fileCount)),
                  tn("organize_folders_count", batch.folderCount, formatCount(batch.folderCount)),
                )
                val dateText = remember(batch.createdAtMs) { PreviewFacts.date(batch.createdAtMs) }
                Text(
                  "$meta · ${organizeStrategyLabelFromName(batch.strategy)} · $dateText",
                  style = SunType.Caption,
                  color = tk.ink2,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
              if (undone) {
                Badge(t("organize_undone_badge"))
              } else {
                SunOutlinedButton(onClick = { onUndo(batch.id) }) {
                  Icon(Icons.Undo, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
                  Spacer(Modifier.width(4.dp))
                  Text(t("organize_undo_btn"), style = SunType.Label)
                }
              }
            }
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
private fun OrganizeEmptyCard(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String) {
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
