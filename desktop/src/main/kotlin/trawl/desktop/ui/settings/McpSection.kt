package trawl.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import java.io.File
import java.net.URI
import java.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import trawl.desktop.AppController
import trawl.desktop.mcp.McpConfig
import trawl.desktop.mcp.McpFolderScope
import trawl.desktop.mcp.McpTokenStore
import trawl.desktop.t
import trawl.desktop.tn
import trawl.desktop.ui.Icons
import trawl.desktop.ui.Notice
import trawl.desktop.ui.Pickers
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunButton
import trawl.desktop.ui.SunDivider
import trawl.desktop.ui.SunOutlinedButton
import trawl.desktop.ui.SunType
import trawl.desktop.ui.sunFocus
import trawl.desktop.ui.sunHover

/**
 * Settings -> AI Agents (MCP & CLI) pane (Option 1 "Sunlit Sidebar" layout):
 *  - Master opt-in switch (OFF by default, D43)
 *  - `FOLDERS AGENTS CAN SEE` 2-column per-folder bitmask scope checkboxes (private/hidden folders always excluded)
 *  - `CONNECT AN AGENT` unified action rows (`Install trawl command`, `Copy config`, `Copy prompt for your AI agent`)
 *  - Collapsed `Advanced: Local HTTP` disclosure hiding 127.0.0.1 port, token path, `Copy token`, `Rotate token`, and raw snippets
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun McpSection(c: AppController) {
  val tk = LocalSunlight.current
  val mcp by c.mcp.collectAsState()
  val settings by c.settings.collectAsState()
  val counts by c.folderCounts.collectAsState()
  val privacySettings by c.privacy.settings.collectAsState()
  val indexUi by c.index.collectAsState()
  var showAdvancedHttp by remember { mutableStateOf(false) }
  var showAgentPrompt by remember { mutableStateOf(false) }
  var visibleFileCount by remember { mutableStateOf<Int?>(null) }

  LaunchedEffect(Unit) { c.refreshMcpCliStatus() }

  val privateFolders = privacySettings.rules.privateFolders
  val selectableFolders = remember(settings.folders, privateFolders) {
    McpFolderScope.selectableRoots(settings.folders, privateFolders)
  }
  val allowedFolders = remember(settings.folders, settings.mcpAllowedFolders, privateFolders) {
    McpFolderScope.allowedRoots(settings, privateFolders).toSet()
  }
  val policy = remember(
    settings.folders,
    settings.mcpAllowedFolders,
    settings.mcpAllowedFiles,
    settings.mcpExcludedFolders,
    settings.mcpExcludedFiles,
    privateFolders,
  ) {
    McpFolderScope.resolvePolicy(settings, privateFolders)
  }
  LaunchedEffect(policy, indexUi.generation) {
    visibleFileCount = withContext(Dispatchers.IO) { c.mcpVisibleFileCount() }
  }

  val cardShape = RoundedCornerShape(12.dp)

  // 1. Master Opt-In Toggle Card
  Box(
    Modifier.fillMaxWidth().clip(cardShape).background(tk.paper).border(Sun.Hairline, tk.line2, cardShape),
  ) {
    Row(
      Modifier.fillMaxWidth()
        .sunFocus(cardShape)
        .sunHover(cardShape)
        .pointerHoverIcon(PointerIcon.Hand)
        .toggleable(value = mcp.enabled, role = Role.Switch, onValueChange = { c.setMcpEnabled(!mcp.enabled) })
        .padding(horizontal = Sun.S16, vertical = 14.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        Modifier.size(34.dp).clip(RoundedCornerShape(8.dp)).background(tk.marker)
          .border(1.dp, tk.onMarker.copy(alpha = 0.25f), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
      ) {
        Icon(Icons.Plug, contentDescription = null, tint = tk.onMarker, modifier = Modifier.size(18.dp))
      }
      Spacer(Modifier.width(Sun.S12))
      Column(Modifier.weight(1f)) {
        Text(t("mcp_toggle_label"), style = SunType.Label, color = tk.ink)
        Spacer(Modifier.height(2.dp))
        Text(t("mcp_toggle_hint"), style = SunType.Caption, color = tk.ink2)
      }
      Spacer(Modifier.width(Sun.S16))
      SunSwitchPill(checked = mcp.enabled)
    }
  }

  // 2. FOLDERS AGENTS CAN SEE (2-column bitmask folder scope card)
  Spacer(Modifier.height(Sun.S20))
  SectionOverline(t("mcp_folders_overline"))
  Spacer(Modifier.height(Sun.S8))
  Column(
    Modifier.fillMaxWidth().clip(cardShape).background(tk.paper).border(Sun.Hairline, tk.line2, cardShape),
  ) {
    if (selectableFolders.isEmpty()) {
      Text(
        t("mcp_folders_empty"),
        style = SunType.Body,
        color = tk.ink2,
        modifier = Modifier.padding(horizontal = Sun.S16, vertical = 14.dp),
      )
    } else {
      val baseCounts = remember(selectableFolders) {
        selectableFolders.groupingBy { File(it).name.ifBlank { it } }.eachCount()
      }
      BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = if (maxWidth < 520.dp) 1 else 2
        val rows = selectableFolders.chunked(cols)
        Column(Modifier.fillMaxWidth()) {
          rows.forEachIndexed { rowIdx, pair ->
            if (rowIdx > 0) SunDivider()
            Row(Modifier.fillMaxWidth()) {
              pair.forEachIndexed { colIdx, folderPath ->
                if (colIdx > 0) {
                  Box(Modifier.width(Sun.Hairline).heightIn(min = 48.dp).background(tk.line2.copy(alpha = 0.55f)))
                }
                val checked = folderPath in allowedFolders
                val file = File(folderPath)
                val base = file.name.ifBlank { folderPath }
                val folderName = if ((baseCounts[base] ?: 0) > 1 && !file.parentFile?.name.isNullOrBlank()) {
                  "${file.parentFile.name}/$base"
                } else {
                  base
                }
                val count = counts[folderPath]
                FolderScopeCell(
                  name = folderName,
                  count = count,
                  checked = checked,
                  // Always enabled so users can uncheck sensitive folders BEFORE turning Allow AI agents ON.
                  enabled = true,
                  onToggle = { c.setMcpFolderAllowed(folderPath, !checked) },
                  modifier = Modifier.weight(1f),
                )
              }
              if (cols == 2 && pair.size == 1) Spacer(Modifier.weight(1f))
            }
          }
        }
      }
    }
    SunDivider()
    Row(
      Modifier.fillMaxWidth().background(tk.paper2.copy(alpha = 0.55f)).padding(horizontal = Sun.S16, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Icon(Icons.Lock, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(14.dp))
      Text(t("mcp_folders_private_footer"), style = SunType.Caption, color = tk.ink2)
    }
  }

  // 2b. GRANULAR EXCEPTIONS (specific files/subfolders shared or hidden, with Finder picker + drag-and-drop)
  Spacer(Modifier.height(Sun.S16))
  SectionOverline(t("mcp_exceptions_overline"))
  Spacer(Modifier.height(Sun.S8))
  val sharedItems = settings.mcpAllowedFiles
  val hiddenItems = remember(settings.mcpExcludedFolders, settings.mcpExcludedFiles) {
    settings.mcpExcludedFolders + settings.mcpExcludedFiles
  }
  val totalFolders = policy.allowedFolderRoots.size
  val totalFiles = policy.allowedExactFiles.size
  val totalHidden = policy.excludedFolders.size + policy.excludedFiles.size
  val visibleStr = formatCount(visibleFileCount ?: 0)

  var dragHoveringShare by remember { mutableStateOf(false) }
  var dragHoveringHide by remember { mutableStateOf(false) }

  val shareDropTarget = remember(c) {
    object : DragAndDropTarget {
      override fun onEntered(event: DragAndDropEvent) { dragHoveringShare = true }
      override fun onExited(event: DragAndDropEvent) { dragHoveringShare = false }
      override fun onEnded(event: DragAndDropEvent) { dragHoveringShare = false }
      override fun onDrop(event: DragAndDropEvent): Boolean {
        dragHoveringShare = false
        val dropped = extractDroppedPaths(event)
        if (dropped.isEmpty()) return false
        c.addMcpAllowedPaths(dropped)
        return true
      }
    }
  }
  val hideDropTarget = remember(c) {
    object : DragAndDropTarget {
      override fun onEntered(event: DragAndDropEvent) { dragHoveringHide = true }
      override fun onExited(event: DragAndDropEvent) { dragHoveringHide = false }
      override fun onEnded(event: DragAndDropEvent) { dragHoveringHide = false }
      override fun onDrop(event: DragAndDropEvent): Boolean {
        dragHoveringHide = false
        val dropped = extractDroppedPaths(event)
        if (dropped.isEmpty()) return false
        c.addMcpExcludedPaths(dropped)
        return true
      }
    }
  }

  val isDark = tk.paper.luminance() < 0.5f
  val shareAccent = if (isDark) tk.marker else tk.onMarker

  Column(
    Modifier.fillMaxWidth()
      .clip(cardShape)
      .background(if (dragHoveringShare) tk.marker.copy(alpha = 0.14f) else tk.paper)
      .border(
        if (dragHoveringShare) 1.5.dp else Sun.Hairline,
        if (dragHoveringShare) shareAccent else tk.line2,
        cardShape,
      )
      .dragAndDropTarget(
        shouldStartDragAndDrop = { event -> event.dragData() is DragData.FilesList },
        target = shareDropTarget,
      ),
  ) {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      Text(
        t(
          "mcp_scope_summary",
          formatCount(totalFolders),
          formatCount(totalFiles),
          formatCount(totalHidden),
          visibleStr,
        ),
        style = SunType.CaptionBold,
        color = tk.ink,
      )

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Sun.S8),
        verticalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        SunOutlinedButton(
          onClick = {
            val start = settings.folders.firstOrNull()?.let(::File)
            val picked = Pickers.filesAndFolders(start, t("mcp_pick_share_dialog"))
            if (picked.isNotEmpty()) c.addMcpAllowedPaths(picked.map { it.absolutePath })
          },
        ) {
          Icon(Icons.Add, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(t("mcp_share_item_btn"), style = SunType.Label)
        }
        Box(
          Modifier.dragAndDropTarget(
            shouldStartDragAndDrop = { event -> event.dragData() is DragData.FilesList },
            target = hideDropTarget,
          ),
        ) {
          SunOutlinedButton(
            onClick = {
              val start = settings.folders.firstOrNull()?.let(::File)
              val picked = Pickers.filesAndFolders(start, t("mcp_pick_hide_dialog"))
              if (picked.isNotEmpty()) c.addMcpExcludedPaths(picked.map { it.absolutePath })
            },
          ) {
            Icon(
              Icons.Lock,
              contentDescription = null,
              tint = if (dragHoveringHide) tk.danger else tk.ink,
              modifier = Modifier.size(Sun.IconSmall),
            )
            Spacer(Modifier.width(6.dp))
            Text(t("mcp_hide_item_btn"), style = SunType.Label)
          }
        }
      }

      if (sharedItems.isEmpty() && hiddenItems.isEmpty()) {
        Text(
          if (dragHoveringShare) t("mcp_drop_release") else t("mcp_exceptions_hint"),
          style = SunType.Caption,
          color = if (dragHoveringShare) shareAccent else tk.ink2,
        )
      } else {
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(Sun.S8),
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          sharedItems.forEach { path ->
            ExceptionChip(
              path = path,
              isHidden = false,
              onRemove = { c.removeMcpAllowedPath(path) },
            )
          }
          hiddenItems.forEach { path ->
            ExceptionChip(
              path = path,
              isHidden = true,
              onRemove = { c.removeMcpExcludedPath(path) },
            )
          }
        }
      }
    }
  }

  if (!mcp.enabled) return

  // 3. CONNECT AN AGENT
  Spacer(Modifier.height(Sun.S20))
  SectionOverline(t("mcp_connect_overline"))
  Spacer(Modifier.height(Sun.S8))
  Column(
    Modifier.fillMaxWidth().clip(cardShape).background(tk.paper).border(Sun.Hairline, tk.line2, cardShape),
  ) {
    ConnectActionRow(
      icon = Icons.Terminal,
      title = t("mcp_connect_cli_title"),
      subtitle = if (mcp.cliInstalled && mcp.cliLinkPath != null) {
        t("mcp_connect_cli_installed_sub", mcp.cliLinkPath!!)
      } else {
        t("mcp_connect_cli_sub")
      },
    ) {
      SunButton(onClick = { c.installMcpCliCommand() }) {
        Icon(if (mcp.cliInstalled) Icons.Check else Icons.Terminal, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        Spacer(Modifier.width(Sun.S8))
        Text(
          t(if (mcp.cliInstalled) "mcp_cli_reinstall" else "mcp_install_cli"),
          style = SunType.Label,
        )
      }
    }
    SunDivider()
    ConnectActionRow(
      icon = Icons.Copy,
      title = t("mcp_connect_apps_title"),
      subtitle = t("mcp_connect_apps_sub"),
    ) {
      SunOutlinedButton(onClick = { c.copyMcpConfig() }) {
        Icon(Icons.Copy, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        Spacer(Modifier.width(Sun.S8))
        Text(t("mcp_copy_config"), style = SunType.Label)
      }
    }
    SunDivider()
    val claudeCodeCmd = remember(mcp.executablePath, mcp.cliInstalled) {
      McpConfig.claudeCodeCliCommand(mcp.executablePath, mcp.cliInstalled)
    }
    Column(Modifier.fillMaxWidth()) {
      ConnectActionRow(
        icon = Icons.Terminal,
        title = t("mcp_connect_claude_code_title"),
        subtitle = t("mcp_connect_claude_code_sub"),
      ) {
        SunOutlinedButton(onClick = { c.copyClaudeCodeCommand() }) {
          Icon(Icons.Copy, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(Sun.S8))
          Text(t("mcp_copy_command"), style = SunType.Label)
        }
      }
      Box(Modifier.padding(start = Sun.S16, end = Sun.S16, bottom = 12.dp)) {
        CodeSnippetBox(claudeCodeCmd)
      }
    }
    SunDivider()
    Column(Modifier.fillMaxWidth()) {
      ConnectActionRow(
        icon = Icons.Sparkles,
        title = t("mcp_connect_prompt_title"),
        subtitle = t("mcp_connect_prompt_sub"),
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          SunOutlinedButton(onClick = { showAgentPrompt = !showAgentPrompt }) {
            Text(t(if (showAgentPrompt) "mcp_prompt_hide" else "mcp_prompt_preview"), style = SunType.Label)
            Spacer(Modifier.width(4.dp))
            Icon(
              if (showAgentPrompt) Icons.ExpandLess else Icons.ExpandMore,
              contentDescription = null,
              modifier = Modifier.size(Sun.IconSmall),
            )
          }
          SunOutlinedButton(onClick = { c.copyMcpAgentPrompt() }) {
            Icon(Icons.Copy, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(Sun.S8))
            Text(t("mcp_copy_agent_prompt"), style = SunType.Label)
          }
        }
      }
      if (showAgentPrompt) {
        Box(Modifier.padding(start = Sun.S16, end = Sun.S16, bottom = 14.dp)) {
          CodeSnippetBox(McpConfig.AGENT_PROMPT)
        }
      }
    }
  }

  // 4. Collapsed Advanced: Local HTTP disclosure (hiding port, token, Rotate token, and raw snippets)
  Spacer(Modifier.height(Sun.S16))
  Column(
    Modifier.fillMaxWidth().clip(cardShape).background(tk.paper).border(Sun.Hairline, tk.line2, cardShape),
  ) {
    Row(
      Modifier.fillMaxWidth()
        .sunFocus(cardShape)
        .sunHover(cardShape)
        .pointerHoverIcon(PointerIcon.Hand)
        .clickable(role = Role.Button) { showAdvancedHttp = !showAdvancedHttp }
        .padding(horizontal = Sun.S16, vertical = 14.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        if (showAdvancedHttp) Icons.ExpandMore else Icons.ChevronRight,
        contentDescription = null,
        tint = tk.ink2,
        modifier = Modifier.size(18.dp),
      )
      Spacer(Modifier.width(Sun.S12))
      Column(Modifier.weight(1f)) {
        Text(t("mcp_adv_http_title"), style = SunType.Label, color = tk.ink)
        Text(t("mcp_adv_http_sub"), style = SunType.Caption, color = tk.ink2)
      }
      Text(
        t(if (showAdvancedHttp) "mcp_adv_http_shown" else "mcp_adv_http_hidden"),
        style = SunType.Caption,
        color = tk.ink2,
      )
    }

    if (showAdvancedHttp) {
      SunDivider()
      Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
        if (mcp.httpRunning) {
          Notice(t("mcp_status_ready", mcp.port), bad = false)
        } else {
          Notice(t("mcp_status_stdio_only", mcp.port), bad = true)
        }
        Text(t("mcp_privacy_note"), style = SunType.Caption, color = tk.ink2)

        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(Sun.S8),
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          SunOutlinedButton(onClick = { c.copyMcpToken() }, enabled = mcp.token.isNotBlank()) {
            Icon(Icons.Copy, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(Sun.S8))
            Text(t("mcp_copy_token"), style = SunType.Label)
          }
          SunOutlinedButton(onClick = { c.rotateMcpToken() }) {
            Text(t("mcp_rotate_token"), style = SunType.Label)
          }
        }

        Text(
          t("mcp_token_path_hint", mcp.port, File(c.dataDir, McpTokenStore.FILE_NAME).path),
          style = SunType.Caption,
          color = tk.ink2,
        )

        Text(t("mcp_config_claude_cursor"), style = SunType.Label, color = tk.ink)
        CodeSnippetBox(McpConfig.stdioConfigJson(mcp.executablePath))

        Text(t("mcp_config_claude_code"), style = SunType.Label, color = tk.ink)
        CodeSnippetBox(McpConfig.claudeCodeCliCommand(mcp.executablePath, mcp.cliInstalled))

        Text(t("mcp_config_agy_cli"), style = SunType.Label, color = tk.ink)
        CodeSnippetBox(McpConfig.agyCliCommand(mcp.executablePath))

        Text(t("mcp_config_shell_cli"), style = SunType.Label, color = tk.ink)
        CodeSnippetBox(
          if (mcp.cliInstalled) "trawl status --json\ntrawl search \"receipt from last week\" --json"
          else McpConfig.cliQuickExamples(mcp.executablePath),
        )
      }
    }
  }
}

@Composable
private fun SectionOverline(text: String) {
  Text(
    text = text.uppercase(),
    style = SunType.CaptionBold.copy(letterSpacing = 0.8.sp, fontWeight = FontWeight.SemiBold),
    color = LocalSunlight.current.ink2,
  )
}

@Composable
private fun SunSwitchPill(checked: Boolean) {
  val tk = LocalSunlight.current
  val track = if (checked) tk.marker else tk.paper2
  val edge = if (checked) tk.onMarker else tk.line2
  val thumb = if (checked) tk.onMarker else tk.ink2
  Box(
    Modifier.size(width = 44.dp, height = 24.dp)
      .clip(CircleShape)
      .background(track)
      .border(1.5.dp, edge, CircleShape)
      .padding(3.dp),
    contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
  ) {
    Box(Modifier.size(16.dp).clip(CircleShape).background(thumb))
  }
}

@Composable
private fun FolderScopeCell(
  name: String,
  count: Int?,
  checked: Boolean,
  enabled: Boolean,
  onToggle: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(0.dp)
  Row(
    modifier
      .heightIn(min = 48.dp)
      .sunFocus(shape)
      .sunHover(shape)
      .pointerHoverIcon(PointerIcon.Hand)
      .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
      .padding(horizontal = Sun.S16, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    val boxShape = RoundedCornerShape(5.dp)
    Box(
      Modifier.size(18.dp).clip(boxShape)
        .background(if (checked) tk.marker else tk.paper)
        .border(1.5.dp, if (enabled) (if (checked) tk.onMarker else tk.line2) else tk.line2.copy(alpha = 0.5f), boxShape),
      contentAlignment = Alignment.Center,
    ) {
      if (checked) Icon(Icons.Check, contentDescription = null, tint = tk.onMarker, modifier = Modifier.size(13.dp))
    }
    Spacer(Modifier.width(10.dp))
    Icon(Icons.FolderOpen, contentDescription = null, tint = if (enabled) tk.ink2 else tk.ink2.copy(alpha = 0.5f), modifier = Modifier.size(16.dp))
    Spacer(Modifier.width(8.dp))
    Text(
      name,
      style = SunType.Label,
      color = if (enabled) tk.ink else tk.ink2,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f),
    )
    if (count != null) {
      Spacer(Modifier.width(8.dp))
      Text(tn("settings_folder_files", count, formatCount(count)), style = SunType.Caption, color = tk.ink2, maxLines = 1)
    }
  }
}

@Composable
private fun ConnectActionRow(
  icon: ImageVector,
  title: String,
  subtitle: String,
  action: @Composable () -> Unit,
) {
  val tk = LocalSunlight.current
  Row(
    Modifier.fillMaxWidth().padding(horizontal = Sun.S16, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(tk.paper2)
        .border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(icon, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(16.dp))
    }
    Spacer(Modifier.width(Sun.S12))
    Column(Modifier.weight(1f)) {
      Text(title, style = SunType.Label, color = tk.ink)
      Text(subtitle, style = SunType.Caption, color = tk.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    Spacer(Modifier.width(Sun.S12))
    action()
  }
}

@Composable
private fun ExceptionChip(
  path: String,
  isHidden: Boolean,
  onRemove: () -> Unit,
) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(8.dp)
  val isDir = remember(path) { McpFolderScope.isDirectoryPath(path) }
  val label = remember(path) { friendlyExceptionLabel(path) }
  val isDark = tk.paper.luminance() < 0.5f
  val shareAccent = if (isDark) tk.marker else tk.onMarker
  val bg = if (isHidden) tk.paper2 else tk.marker.copy(alpha = if (isDark) 0.16f else 0.28f)
  val edge = if (isHidden) tk.danger.copy(alpha = 0.45f) else shareAccent.copy(alpha = if (isDark) 0.55f else 0.45f)
  val badgeTint = if (isHidden) tk.danger else shareAccent
  Row(
    Modifier.clip(shape)
      .background(bg)
      .border(1.dp, edge, shape)
      .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Icon(
      if (isHidden) Icons.Lock else if (isDir) Icons.FolderOpen else Icons.Document,
      contentDescription = null,
      tint = badgeTint,
      modifier = Modifier.size(14.dp),
    )
    Text(
      t(if (isHidden) "mcp_chip_hidden" else "mcp_chip_shared"),
      style = SunType.CaptionBold,
      color = badgeTint,
      maxLines = 1,
    )
    Text(
      label,
      style = SunType.Caption,
      color = tk.ink,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f, fill = false),
    )
    Box(
      Modifier.size(20.dp)
        .clip(CircleShape)
        .sunFocus(CircleShape)
        .sunHover(CircleShape)
        .pointerHoverIcon(PointerIcon.Hand)
        .clickable(role = Role.Button, onClickLabel = t("mcp_chip_remove"), onClick = onRemove),
      contentAlignment = Alignment.Center,
    ) {
      Icon(Icons.Close, contentDescription = t("mcp_chip_remove"), tint = tk.ink2, modifier = Modifier.size(13.dp))
    }
  }
}

private fun friendlyExceptionLabel(path: String): String {
  val f = File(path)
  val name = f.name.ifBlank { path }
  val parent = f.parentFile?.name?.takeIf { it.isNotBlank() }
  return if (parent != null) "$parent/$name" else name
}

@OptIn(ExperimentalComposeUiApi::class)
private fun extractDroppedPaths(event: DragAndDropEvent): List<String> {
  val data = event.dragData() as? DragData.FilesList ?: return emptyList()
  return data.readFiles().mapNotNull { raw ->
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return@mapNotNull null
    if (trimmed.startsWith("file:", ignoreCase = true)) {
      runCatching { Paths.get(URI(trimmed)).toFile().absolutePath }.getOrNull()
    } else {
      trimmed
    }
  }
}

@Composable
private fun CodeSnippetBox(code: String) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(8.dp)
  Box(
    Modifier.fillMaxWidth()
      .clip(shape)
      .background(tk.paper2)
      .border(Sun.Hairline, tk.line2, shape)
      .padding(Sun.S12),
  ) {
    SelectionContainer {
      Text(
        text = code,
        style = SunType.Caption.copy(fontFamily = FontFamily.Monospace, lineHeight = 18.sp),
        color = tk.ink,
      )
    }
  }
}
