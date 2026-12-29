package trawl.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.craneai.findr.core.LearningSpeed
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import java.io.File
import trawl.desktop.AppController
import trawl.desktop.AppInfo
import trawl.desktop.ContrastChoice
import trawl.desktop.IndexUi
import trawl.desktop.Languages
import trawl.desktop.Os
import trawl.desktop.Platform
import trawl.desktop.RuntimeInfo
import trawl.desktop.Scope
import trawl.desktop.Settings
import trawl.desktop.TextSize
import trawl.desktop.ThemeChoice
import trawl.desktop.WatchInfo
import trawl.desktop.WatchMode
import trawl.desktop.t
import trawl.desktop.tn
import trawl.desktop.ui.settings.AddOnsSection

/**
 * Concept A ("Clear Sidebar") Settings sections:
 * 6 plain-named sections at top (General, Folders, Models & Speech, Privacy, Storage with live size,
 * Integrations with MCP·CLI badge) and ONLY About pinned cleanly at the bottom below a hairline divider.
 * No two tabs share a leading word ("Models & Speech" vs "Integrations").
 */
private enum class SettingsSection(
  val navKey: String,
  val subtitleKey: String,
  val icon: ImageVector,
  val badge: String? = null,
) {
  GENERAL("settings_nav_general_v2", "settings_sub_general", Icons.Settings),
  FOLDERS("settings_nav_folders", "settings_sub_folders", Icons.Folder),
  MODELS("settings_nav_models", "settings_sub_models", Icons.Sparkles),
  PRIVACY("settings_nav_privacy", "settings_sub_privacy", Icons.Shield),
  STORAGE("settings_nav_storage", "settings_sub_storage_v2", Icons.Storage),
  INTEGRATIONS("settings_nav_integrations", "settings_sub_integrations", Icons.Terminal, badge = "MCP · CLI"),
  ABOUT("settings_nav_about", "settings_sub_about", Icons.Info),
}

/**
 * Concept A ("Clear Sidebar") Settings: responsive sidebar (210 dp on desktop, narrowing cleanly to 184 dp
 * under 900 dp where the sidebar MCP·CLI badge hides so every label fits with zero ellipsis), with ONLY About
 * pinned at the bottom below a hairline divider. Right pane shows one group at a time with 48 dp bottom breathing room.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(c: AppController, scroll: androidx.compose.foundation.ScrollState = rememberScrollState()) {
  val tk = LocalSunlight.current
  val settings by c.settings.collectAsState()
  val counts by c.folderCounts.collectAsState()
  val watch by c.watch.collectAsState()
  val model by c.model.collectAsState()
  val storage by c.storage.collectAsState()
  val forgot by c.forgot.collectAsState()
  val wipeRunning by c.forgetting.collectAsState()
  val index by c.index.collectAsState()
  val generalTick by c.settingsGeneralTick.collectAsState()
  var active by remember { mutableStateOf(SettingsSection.GENERAL) }
  LaunchedEffect(generalTick) { if (generalTick > 0) active = SettingsSection.GENERAL }
  var skipProblem by remember { mutableStateOf<Scope.SkipProblem?>(null) }
  var removing by remember { mutableStateOf<String?>(null) }
  var forgetting by remember { mutableStateOf(false) }
  var reporting by remember { mutableStateOf(false) }
  var showAdvancedEngine by remember { mutableStateOf(false) }

  LaunchedEffect(active) { scroll.scrollTo(0) }

  val storageSummary = if (storage.totalBytes > 0L) formatBytes(storage.totalBytes) else null
  val topSections = remember {
    listOf(
      SettingsSection.GENERAL,
      SettingsSection.FOLDERS,
      SettingsSection.MODELS,
      SettingsSection.PRIVACY,
      SettingsSection.STORAGE,
      SettingsSection.INTEGRATIONS,
    )
  }

  Column(Modifier.fillMaxSize().background(tk.paper)) {
    // Slim top chrome bar with Back + Settings + Esc
    Row(
      Modifier.fillMaxWidth().padding(horizontal = Sun.S16, vertical = Sun.S8),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      SunTextButton(onClick = c::closeSettings) {
        Icon(Icons.Back, contentDescription = null, modifier = Modifier.size(Sun.Icon))
        Spacer(Modifier.width(Sun.S8))
        Text(t("action_back"), style = SunType.Label)
      }
      Spacer(Modifier.width(Sun.S12))
      Text(
        t("settings_title"),
        style = SunType.Heading,
        color = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.semantics { heading() },
      )
      Spacer(Modifier.weight(1f))
      KeyCap("Esc")
    }
    SunDivider()

    BoxWithConstraints(Modifier.fillMaxSize()) {
      val compactWindow = maxWidth < 900.dp
      val sidebarWidth = if (compactWindow) 200.dp else 210.dp

      Row(Modifier.fillMaxSize()) {
        // Responsive Clear Sidebar (210 dp desktop, 184 dp compact with MCP·CLI badge folded cleanly)
        Column(
          Modifier.width(sidebarWidth)
            .fillMaxHeight()
            .background(tk.paper2)
            .padding(horizontal = Sun.S12, vertical = Sun.S16)
            .semantics { contentDescription = t("settings_nav_label") },
        ) {
          // Sidebar Trawl identity tile
          Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Box(
              Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(tk.marker)
                .border(1.dp, tk.onMarker.copy(alpha = 0.25f), RoundedCornerShape(8.dp)),
              contentAlignment = Alignment.Center,
            ) {
              Icon(Icons.Search, contentDescription = null, tint = tk.onMarker, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column {
              Text(t("app_name"), style = SunType.Label, color = tk.ink, maxLines = 1)
              Text(
                "${AppInfo.VERSION} · ${deviceLabel()}",
                style = SunType.Caption,
                color = tk.ink2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }

          Spacer(Modifier.height(Sun.S16))

          Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            topSections.forEach { section ->
              SidebarItem(
                label = t(section.navKey),
                icon = section.icon,
                selected = active == section,
                badge = if (compactWindow) null else section.badge,
                trailingCaption = if (section == SettingsSection.STORAGE && !compactWindow) storageSummary else null,
                onClick = { active = section },
              )
            }
          }

          SunDivider(Modifier.padding(vertical = Sun.S12))

          // Only About stays pinned cleanly at the bottom
          SidebarItem(
            label = t(SettingsSection.ABOUT.navKey),
            icon = SettingsSection.ABOUT.icon,
            selected = active == SettingsSection.ABOUT,
            trailingCaption = AppInfo.VERSION,
            onClick = { active = SettingsSection.ABOUT },
          )
        }

        // Hairline vertical divider between sidebar and pane
        Box(Modifier.width(Sun.Hairline).fillMaxHeight().background(tk.line2.copy(alpha = 0.55f)))

        // Right content pane: one group at a time with 48.dp bottom padding inside every pane
        Box(
          Modifier.weight(1f).fillMaxHeight().background(tk.paper).verticalScroll(scroll),
          contentAlignment = Alignment.TopCenter,
        ) {
          Column(
            Modifier.widthIn(max = 820.dp).fillMaxWidth()
              .padding(horizontal = if (compactWindow) Sun.S16 else Sun.S24, vertical = Sun.S20),
          ) {
            PaneHeader(active)
            Spacer(Modifier.height(Sun.S20))

            when (active) {
              SettingsSection.GENERAL -> GeneralPane(c, settings, watch, index)
              SettingsSection.FOLDERS -> FoldersPane(
                c = c,
                settings = settings,
                counts = counts,
                index = index,
                skipProblem = skipProblem,
                onSkipProblem = { skipProblem = it },
                onRemoveFolder = { removing = it },
              )
              SettingsSection.MODELS -> ModelsSpeechPane(
                c = c,
                settings = settings,
                model = model,
                index = index,
                showAdvanced = showAdvancedEngine,
                onToggleAdvanced = { showAdvancedEngine = !showAdvancedEngine },
              )
              SettingsSection.PRIVACY -> PrivacyPane(c, settings, index)
              SettingsSection.STORAGE -> StoragePane(
                c = c,
                settings = settings,
                storage = storage,
                forgot = forgot,
                wipeRunning = wipeRunning,
                compactWindow = compactWindow,
                onForget = { forgetting = true },
              )
              SettingsSection.INTEGRATIONS -> trawl.desktop.ui.settings.McpSection(c)
              SettingsSection.ABOUT -> AboutPane(
                c = c,
                onReport = { reporting = true },
              )
            }

            // Guaranteed 48.dp bottom breathing room inside every pane
            Spacer(Modifier.height(48.dp))
          }
        }
      }
    }
  }

  removing?.let { path ->
    SunDialog(
      title = t("dialog_remove_folder_title"), body = t("dialog_remove_folder_body", File(path).name.ifBlank { path }),
      confirmLabel = t("dialog_remove_confirm"), dismissLabel = t("action_cancel"), danger = true,
      onConfirm = { c.removeFolder(path); removing = null }, onDismiss = { removing = null },
    )
  }
  if (reporting) {
    trawl.desktop.ui.report.ReportDialog(c.reporter, onClose = { reporting = false }, openLogFolder = c::openLogFolder)
  }
  if (forgetting) {
    SunDialog(
      title = t("dialog_forget_title"), body = t("dialog_forget_body"), confirmLabel = t("dialog_forget_confirm"), dismissLabel = t("action_cancel"), danger = true,
      onConfirm = { c.forgetEverything(); forgetting = false }, onDismiss = { forgetting = false },
    )
  }
}

private fun deviceLabel(): String = when (Platform.os) {
  Os.MAC -> t("settings_device_mac")
  Os.WINDOWS -> t("settings_device_win")
  Os.LINUX -> t("settings_device_linux")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PaneHeader(section: SettingsSection) {
  val tk = LocalSunlight.current
  Column(Modifier.fillMaxWidth()) {
    FlowRow(
      Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalArrangement = Arrangement.spacedBy(Sun.S8),
      itemVerticalAlignment = Alignment.CenterVertically,
    ) {
      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          t(section.navKey),
          style = SunType.Title,
          color = MaterialTheme.colorScheme.onBackground,
          modifier = Modifier.semantics { heading() },
        )
        section.badge?.let { b ->
          Text(
            b,
            style = SunType.CaptionBold.copy(fontSize = 11.sp),
            color = tk.ink2,
            modifier = Modifier.clip(RoundedCornerShape(6.dp))
              .background(tk.paper2)
              .border(Sun.Hairline, tk.line2, RoundedCornerShape(6.dp))
              .padding(horizontal = 7.dp, vertical = 2.dp),
          )
        }
      }
      OfflineOnDevicePill()
    }
    Spacer(Modifier.height(6.dp))
    Text(t(section.subtitleKey), style = SunType.Body, color = tk.ink2)
  }
}

/** Signature Sunlight dark-ink pill badge (`Offline · On-Device`) in the pane header. */
@Composable
private fun OfflineOnDevicePill() {
  val tk = LocalSunlight.current
  Row(
    Modifier.clip(CircleShape)
      .background(tk.ink)
      .border(1.dp, tk.line2, CircleShape)
      .padding(horizontal = 12.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Icon(Icons.Lock, contentDescription = null, tint = tk.marker, modifier = Modifier.size(13.dp))
    Text(
      t("settings_privacy_offline_pill"),
      style = SunType.CaptionBold,
      color = tk.paper,
      maxLines = 1,
    )
  }
}

@Composable
private fun SidebarItem(
  label: String,
  icon: ImageVector,
  selected: Boolean,
  badge: String? = null,
  trailingCaption: String? = null,
  onClick: () -> Unit,
) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(8.dp)
  val bg = if (selected) tk.paper else Color.Transparent
  val fg = if (selected) tk.ink else tk.ink2
  Row(
    Modifier.fillMaxWidth()
      .heightIn(min = 36.dp)
      .sunFocus(shape)
      .clip(shape)
      .pointerHoverIcon(PointerIcon.Hand)
      .background(bg, shape)
      .border(if (selected) Sun.Hairline else 0.dp, if (selected) tk.line2 else Color.Transparent, shape)
      .selectable(selected = selected, role = Role.Tab, onClick = onClick)
      .padding(horizontal = 8.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      Modifier.size(24.dp)
        .clip(RoundedCornerShape(6.dp))
        .background(if (selected) tk.marker else tk.ink.copy(alpha = 0.08f)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        icon,
        contentDescription = null,
        tint = if (selected) tk.onMarker else tk.ink,
        modifier = Modifier.size(14.dp),
      )
    }
    Spacer(Modifier.width(9.dp))
    Text(
      label,
      style = if (selected) SunType.Label else SunType.Body,
      color = fg,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f),
    )
    if (badge != null) {
      Spacer(Modifier.width(4.dp))
      Text(
        badge,
        style = SunType.Caption.copy(fontSize = 9.sp, fontWeight = FontWeight.SemiBold),
        color = tk.ink2,
        maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(4.dp))
          .border(Sun.Hairline, tk.line2, RoundedCornerShape(4.dp))
          .padding(horizontal = 4.dp, vertical = 1.dp),
      )
    } else if (trailingCaption != null) {
      Spacer(Modifier.width(4.dp))
      Text(trailingCaption, style = SunType.Caption, color = tk.ink2, maxLines = 1)
    }
  }
}

@Composable
private fun GroupOverline(text: String) {
  Text(
    text = text.uppercase(),
    style = SunType.CaptionBold.copy(letterSpacing = 0.8.sp, fontWeight = FontWeight.SemiBold),
    color = LocalSunlight.current.ink2,
    modifier = Modifier.padding(bottom = Sun.S8),
  )
}

@Composable
private fun SettingsGroupCard(content: @Composable ColumnScope.() -> Unit) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(12.dp)
  Column(
    Modifier.fillMaxWidth().clip(shape).background(tk.paper).border(Sun.Hairline, tk.line2, shape),
    content = content,
  )
}

@Composable
private fun SettingRow(
  title: String,
  subtitle: String? = null,
  control: @Composable () -> Unit,
) {
  val tk = LocalSunlight.current
  Row(
    Modifier.fillMaxWidth().padding(horizontal = Sun.S16, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f)) {
      Text(title, style = SunType.Label, color = tk.ink)
      if (!subtitle.isNullOrBlank()) {
        Spacer(Modifier.height(2.dp))
        Text(subtitle, style = SunType.Caption, color = tk.ink2)
      }
    }
    Spacer(Modifier.width(Sun.S12))
    control()
  }
}

/** Right-aligned segmented pill control for mutually-exclusive choices (`Role.RadioButton` inside `selectableGroup`). */
@Composable
private fun <T> SegmentedPillControl(
  options: List<Pair<T, String>>,
  selected: T,
  onSelect: (T) -> Unit,
) {
  val tk = LocalSunlight.current
  val outerShape = RoundedCornerShape(8.dp)
  val segShape = RoundedCornerShape(6.dp)
  Row(
    Modifier.clip(outerShape)
      .background(tk.paper2)
      .border(Sun.Hairline, tk.line2, outerShape)
      .padding(2.dp)
      .selectableGroup(),
    horizontalArrangement = Arrangement.spacedBy(2.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    options.forEach { (value, label) ->
      val isSelected = value == selected
      Box(
        Modifier.clip(segShape)
          .sunFocus(segShape)
          .pointerHoverIcon(PointerIcon.Hand)
          .background(if (isSelected) tk.marker else Color.Transparent, segShape)
          .border(if (isSelected) 1.dp else 0.dp, if (isSelected) tk.onMarker.copy(alpha = 0.35f) else Color.Transparent, segShape)
          .selectable(selected = isSelected, role = Role.RadioButton, onClick = { onSelect(value) })
          .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
      ) {
        Text(
          label,
          style = SunType.CaptionBold,
          color = if (isSelected) tk.onMarker else tk.ink,
          maxLines = 1,
        )
      }
    }
  }
}

// ---- Pane 1: General ------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GeneralPane(
  c: AppController,
  settings: Settings,
  watch: WatchInfo,
  index: IndexUi,
) {
  val tk = LocalSunlight.current
  GroupOverline(t("settings_appearance_title"))
  SettingsGroupCard {
    SettingRow(title = t("settings_theme_label")) {
      SegmentedPillControl(
        options = listOf(
          ThemeChoice.SYSTEM to t("settings_theme_system"),
          ThemeChoice.LIGHT to t("settings_theme_light"),
          ThemeChoice.DARK to t("settings_theme_dark"),
        ),
        selected = settings.theme,
        onSelect = c::setTheme,
      )
    }
    SunDivider()
    SettingRow(title = t("text_size_title"), subtitle = t("text_size_hint")) {
      SegmentedPillControl(
        options = TextSize.entries.map { it to t("text_size_${it.id}") },
        selected = settings.textSize,
        onSelect = c::setTextSize,
      )
    }
    SunDivider()
    SettingRow(title = t("contrast_title"), subtitle = t("contrast_hint")) {
      SegmentedPillControl(
        options = ContrastChoice.entries.map { it to t("contrast_${it.id}") },
        selected = settings.contrast,
        onSelect = c::setContrast,
      )
    }
    SunDivider()
    Column(Modifier.fillMaxWidth().padding(horizontal = Sun.S16, vertical = 12.dp)) {
      Text(t("settings_language_title"), style = SunType.Label, color = tk.ink)
      Spacer(Modifier.height(Sun.S8))
      var langQuery by remember { mutableStateOf("") }
      var showAllLanguages by remember { mutableStateOf(false) }
      val selectedLang = Languages.byTag(settings.language)
      val matchedLangs = remember(langQuery) { filterLanguages(Languages.shipped, langQuery) }
      val visibleLangs = if (langQuery.isNotBlank() || showAllLanguages) matchedLangs else matchedLangs.take(12)
      FlowRow(
        Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(Sun.S8),
        verticalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        FilterChip(t("settings_language_system"), null, settings.language == null, { c.setLanguage(null) })
        if (selectedLang != null) {
          val label = if (selectedLang.preview) "${selectedLang.nativeName} (${t("settings_language_preview")})" else selectedLang.nativeName
          FilterChip(label, null, true, { c.setLanguage(selectedLang.tag) })
        }
      }
      Spacer(Modifier.height(Sun.S8))
      LanguageFilterBox(query = langQuery, onQueryChange = { langQuery = it })
      Spacer(Modifier.height(Sun.S8))
      Box(
        Modifier
          .fillMaxWidth()
          .heightIn(max = 260.dp)
          .clip(RoundedCornerShape(12.dp))
          .background(tk.paper2)
          .border(1.dp, tk.line2, RoundedCornerShape(12.dp))
          .verticalScroll(rememberScrollState())
          .padding(Sun.S8),
      ) {
        FlowRow(
          Modifier.selectableGroup(),
          horizontalArrangement = Arrangement.spacedBy(Sun.S8),
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          visibleLangs.filterNot { selectedLang != null && it.tag == selectedLang.tag && langQuery.isBlank() }.forEach { l ->
            val label = if (l.preview) "${l.nativeName} (${t("settings_language_preview")})" else l.nativeName
            FilterChip(label, null, settings.language == l.tag, { c.setLanguage(l.tag) })
          }
        }
      }
      if (langQuery.isBlank() && matchedLangs.size > visibleLangs.size) {
        Spacer(Modifier.height(Sun.S8))
        SunTextButton(onClick = { showAllLanguages = true }) {
          Text("${t("filter_all")} (${Languages.shipped.size})", style = SunType.Label)
        }
      }
    }
  }

  val hasShell = trawl.desktop.ui.quick.LocalShell.current != null
  if (c.autostartAvailable || hasShell) {
    Spacer(Modifier.height(Sun.S20))
    GroupOverline(t("settings_startup_title"))
    SettingsGroupCard {
      Column(Modifier.fillMaxWidth().padding(horizontal = Sun.S16, vertical = 10.dp)) {
        if (c.autostartAvailable) {
          val startAtSignIn by c.autostart.collectAsState()
          CheckRow(t("settings_startup_label"), t("settings_startup_hint"), startAtSignIn, true, { c.setAutostart(!startAtSignIn) })
          if (hasShell) Spacer(Modifier.height(Sun.S8))
        }
        // Package D: quick-search shortcut recorder, tray icon, keep-running. Draws nothing in headless tests.
        trawl.desktop.ui.quick.ShellSettings()
      }
    }
  }

  Spacer(Modifier.height(Sun.S20))
  GroupOverline(t("learn_speed_title"))
  SettingsGroupCard {
    SettingRow(
      title = t("learn_speed_title"),
      subtitle = t(
        when (settings.learningSpeed) {
          LearningSpeed.GENTLE -> "learn_gentle_hint"
          LearningSpeed.BALANCED -> "learn_balanced_hint"
          LearningSpeed.FAST -> "learn_fast_hint"
        },
      ),
    ) {
      SegmentedPillControl(
        options = listOf(
          LearningSpeed.GENTLE to t("learn_gentle"),
          LearningSpeed.BALANCED to t("learn_balanced"),
          LearningSpeed.FAST to t("learn_fast"),
        ),
        selected = settings.learningSpeed,
        onSelect = c::setSpeed,
      )
    }
    SunDivider()
    Row(
      Modifier.fillMaxWidth().padding(horizontal = Sun.S16, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(Modifier.weight(1f)) {
        watchLines(watch).forEach { Text(it, style = SunType.Caption, color = tk.ink2) }
        index.ratePerMin?.let { Text(tn("settings_speed_rate", it.toInt(), formatCount(it.toInt())), style = SunType.Caption, color = tk.ink2) }
      }
      PauseButton(c, settings.indexPaused)
    }
  }
}

// ---- Pane 2: Folders ------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FoldersPane(
  c: AppController,
  settings: Settings,
  counts: Map<String, Int>,
  index: IndexUi,
  skipProblem: Scope.SkipProblem?,
  onSkipProblem: (Scope.SkipProblem?) -> Unit,
  onRemoveFolder: (String) -> Unit,
) {
  Folders(c, settings.folders, counts, index.blocked, onRemove = onRemoveFolder)
  AddedFiles(c, settings.addedFiles)
  WhatToRead(c, settings, index)
  SkippedFolders(c, settings, skipProblem, onProblem = onSkipProblem)
}

// ---- Pane 3: Models & Speech ----------------------------------------------------------------------------------

@Composable
private fun ModelsSpeechPane(
  c: AppController,
  settings: Settings,
  model: trawl.desktop.ModelUi,
  index: IndexUi,
  showAdvanced: Boolean,
  onToggleAdvanced: () -> Unit,
) {
  val tk = LocalSunlight.current
  val ocrCopy = when (c.ocrKind) {
    "apple" -> t("settings_ocr_apple_v2")
    "windows" -> t("settings_ocr_windows_v2")
    "tesseract" -> t("settings_ocr_tesseract_v2")
    else -> t("settings_ocr_none")
  }
  val ocrActive = c.ocrKind != "none"

  GroupOverline(t("settings_models_search_heading"))
  SettingsGroupCard {
    // Plain-English capability summary rows (Meaning search, Photo understanding, Read text in photos)
    SettingRow(
      title = t("settings_models_meaning_title"),
      subtitle = t("settings_models_meaning_sub"),
    ) {
      StatusPill(
        text = if (model.installed != null) t("settings_status_ready") else t("settings_models_missing"),
        good = model.installed != null,
      )
    }
    SunDivider()
    SettingRow(
      title = t("settings_models_photo_title"),
      subtitle = t("settings_models_photo_sub"),
    ) {
      StatusPill(
        text = if (model.installed != null) t("settings_status_ready") else t("settings_models_missing"),
        good = model.installed != null,
      )
    }
    SunDivider()
    SettingRow(
      title = t("settings_ocr_title"),
      subtitle = ocrCopy,
    ) {
      StatusPill(
        text = if (ocrActive) t("settings_status_on") else t("settings_models_missing"),
        good = ocrActive,
      )
    }
    Row(
      Modifier.fillMaxWidth().background(tk.paper2.copy(alpha = 0.55f)).padding(horizontal = Sun.S16, vertical = 9.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Icon(Icons.Info, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(14.dp))
      Text(t("settings_ocr_platform_note"), style = SunType.Caption, color = tk.ink2)
    }
  }

  Spacer(Modifier.height(Sun.S12))
  ModelsPanel(c, model)

  // Live wired Speech & voice notes (English + 5 signed East African Speech Packs from Track C)
  Spacer(Modifier.height(Sun.S20))
  GroupOverline(t("settings_engine_speech_title"))
  AddOnsSection(
    manager = c.addOns,
    privacy = c.privacy,
    modelsDir = c.modelsDir,
    speechInstalled = index.speechPack,
    activeSpeechPack = settings.speechPack,
    onSelectSpeechPack = c::setSpeechPack,
    showPrivacy = false,
    showSpeech = true,
  )

  Spacer(Modifier.height(Sun.S16))
  SettingsGroupCard {
    val rowShape = RoundedCornerShape(12.dp)
    Row(
      Modifier.fillMaxWidth()
        .sunFocus(rowShape)
        .sunHover(rowShape)
        .pointerHoverIcon(PointerIcon.Hand)
        .clickable(role = Role.Button, onClick = onToggleAdvanced)
        .padding(horizontal = Sun.S16, vertical = 14.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        if (showAdvanced) Icons.ExpandMore else Icons.ChevronRight,
        contentDescription = null,
        tint = tk.ink2,
        modifier = Modifier.size(18.dp),
      )
      Spacer(Modifier.width(Sun.S12))
      Text(t("settings_engine_adv_toggle"), style = SunType.Label, color = tk.ink, modifier = Modifier.weight(1f))
      Text(
        t(if (showAdvanced) "mcp_adv_http_shown" else "mcp_adv_http_hidden"),
        style = SunType.Caption,
        color = tk.ink2,
      )
    }
    if (showAdvanced) {
      SunDivider()
      Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S6)) {
        Text(t("settings_engine_adv_models", model.installed ?: t("settings_models_missing")), style = SunType.Body, color = tk.ink)
        Text(t("settings_engine_adv_backend", c.service.visionBackend ?: "cpu", c.service.ocrName ?: c.ocrKind), style = SunType.Body, color = tk.ink)
        Text(t("settings_engine_adv_boundary"), style = SunType.Caption, color = tk.ink2)
      }
    }
  }
}

// ---- Pane 4: Privacy ------------------------------------------------------------------------------------------

@Composable
private fun PrivacyPane(c: AppController, settings: Settings, index: IndexUi) {
  val addOnStates by c.addOns.states.collectAsState()
  val canRun = trawl.desktop.privacy.PrivacyRuntime.usable()
  trawl.desktop.ui.privacy.LocalPrivacyUi.current?.let { pui ->
    trawl.desktop.ui.privacy.PrivacySection(
      pui,
      addOnStates[com.craneai.findr.core.PackIds.PRIVACY] is trawl.desktop.AddOnState.Installed && canRun,
      supported = canRun,
      roots = settings.folders.map(::File),
    )
  }
  Spacer(Modifier.height(Sun.S24))
  AddOnsSection(
    manager = c.addOns,
    privacy = c.privacy,
    modelsDir = c.modelsDir,
    speechInstalled = index.speechPack,
    activeSpeechPack = settings.speechPack,
    onSelectSpeechPack = c::setSpeechPack,
    showPrivacy = true,
    showSpeech = false,
  )
}

// ---- Pane 5: Storage (promoted to main list, real measured bytes + Compact index toggle) ----------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StoragePane(
  c: AppController,
  settings: Settings,
  storage: trawl.desktop.StorageUi,
  forgot: trawl.desktop.Forgot?,
  wipeRunning: Boolean,
  compactWindow: Boolean,
  onForget: () -> Unit,
) {
  val tk = LocalSunlight.current
  val segments = remember(storage, settings.compactVectors, tk, settings.language) {
    val dbLabel = if (storage.fp16VectorBytes == 0L && !settings.compactVectors) {
      t("settings_storage_db_combined")
    } else {
      t("settings_storage_text_db")
    }
    listOf(
      Triple(dbLabel, storage.textDbBytes, tk.ink),
      Triple(t("settings_storage_sq8"), storage.sq8VectorBytes, tk.marker),
      Triple(t("settings_storage_fp16"), storage.fp16VectorBytes, tk.marker.copy(alpha = 0.55f)),
      Triple(t("settings_storage_models_short"), storage.modelBytes, tk.ink2),
      Triple(t("settings_storage_thumbs"), storage.cacheBytes, tk.line2),
    ).filter { it.second > 0L }
  }
  val barTotal = segments.sumOf { it.second }.coerceAtLeast(1L)

  // 1. Measured disk breakdown card
  SettingsGroupCard {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        Text(formatBytes(storage.totalBytes), style = SunType.Title, color = tk.ink)
        Text(
          t("settings_storage_used_by", tn("search_count", storage.totalFiles, formatCount(storage.totalFiles))),
          style = SunType.Caption,
          color = tk.ink2,
          modifier = Modifier.padding(bottom = 3.dp),
        )
      }
      // Stacked proportional breakdown bar (only drawn when measured bytes > 0)
      if (segments.isNotEmpty()) {
        Row(
          Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(tk.paper2)
            .border(Sun.Hairline, tk.line2, CircleShape),
        ) {
          segments.forEach { (_, bytes, color) ->
            val weight = (bytes.toFloat() / barTotal.toFloat()).coerceAtLeast(0.02f)
            Box(Modifier.weight(weight).fillMaxHeight().background(color))
          }
        }
        val cols = if (compactWindow) 1 else 2
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          segments.chunked(cols).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S16)) {
              pair.forEach { (label, bytes, color) ->
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                  Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(color))
                  Spacer(Modifier.width(8.dp))
                  Text(label, style = SunType.Caption, color = tk.ink2, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                  Spacer(Modifier.width(6.dp))
                  Text(formatBytes(bytes), style = SunType.CaptionBold, color = tk.ink, maxLines = 1)
                }
              }
              if (cols == 2 && pair.size == 1) Spacer(Modifier.weight(1f))
            }
          }
        }
      } else {
        StorageRow(t("settings_storage_index"), formatBytes(storage.indexBytes))
        StorageRow(t("settings_storage_model"), formatBytes(storage.modelBytes))
        if (storage.cacheBytes > 0) StorageRow(t("settings_storage_cache"), formatBytes(storage.cacheBytes))
      }
      SunDivider()
      Text(
        t("settings_storage_files", tn("count_photos", storage.photos), tn("count_screenshots", storage.screenshots), tn("count_documents_pdfs", storage.documents)) +
          if (storage.videos + storage.recordings > 0) ". " + t("settings_storage_media", tn("count_videos", storage.videos), tn("count_recordings", storage.recordings)) else "",
        style = SunType.Caption,
        color = tk.ink2,
      )
    }
  }

  // 2. Automatic tidy-up + Opt-in Compact index toggle (wired to Track B compactVectors)
  Spacer(Modifier.height(Sun.S16))
  SettingsGroupCard {
    SettingRow(
      title = t("settings_storage_tidy_title"),
      subtitle = t("settings_storage_tidy_sub"),
    ) {
      StatusPill(text = t("settings_status_on"), good = true)
    }
    SunDivider()
    val compactSub = if (storage.fp16VectorBytes > 0L) {
      t("settings_storage_compact_sub_saves", formatBytes(storage.fp16VectorBytes))
    } else {
      t("settings_storage_compact_sub")
    }
    Row(
      Modifier.fillMaxWidth()
        .sunFocus(RoundedCornerShape(0.dp))
        .sunHover(RoundedCornerShape(0.dp))
        .pointerHoverIcon(PointerIcon.Hand)
        .toggleable(value = settings.compactVectors, role = Role.Switch, onValueChange = c::setCompactVectors)
        .padding(horizontal = Sun.S16, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(Icons.Bolt, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(18.dp))
      Spacer(Modifier.width(Sun.S12))
      Column(Modifier.weight(1f)) {
        Text(t("settings_storage_compact_title"), style = SunType.Label, color = tk.ink)
        Spacer(Modifier.height(2.dp))
        Text(compactSub, style = SunType.Caption, color = tk.ink2)
      }
      Spacer(Modifier.width(Sun.S12))
      CompactSwitchPill(checked = settings.compactVectors)
    }
    // Calm heads-up note box inside the card
    Row(
      Modifier.fillMaxWidth()
        .padding(start = Sun.S16, end = Sun.S16, bottom = Sun.S16)
        .clip(RoundedCornerShape(8.dp))
        .background(tk.paper2)
        .border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp))
        .padding(Sun.S12),
      verticalAlignment = Alignment.Top,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Icon(Icons.Info, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(15.dp).padding(top = 1.dp))
      Text(t("settings_storage_compact_headsup"), style = SunType.Caption, color = tk.ink2)
    }
  }

  // 3. Index location (Show in Finder / Open folder) + Forget everything
  Spacer(Modifier.height(Sun.S16))
  SettingsGroupCard {
    SettingRow(
      title = t("settings_storage_location_title"),
      subtitle = c.dataFolder,
    ) {
      SunOutlinedButton(onClick = c::openDataFolder) {
        Text(
          t(if (Platform.os == Os.MAC) "settings_storage_show_finder" else "settings_storage_open_folder"),
          style = SunType.Label,
        )
      }
    }
    SunDivider()
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
          Text(t("settings_forget"), style = SunType.Label, color = tk.ink)
          Spacer(Modifier.height(2.dp))
          Text(t("settings_storage_forget_sub"), style = SunType.Caption, color = tk.ink2)
        }
        Spacer(Modifier.width(Sun.S12))
        SunOutlinedButton(onClick = onForget, enabled = !wipeRunning, danger = true) {
          Text(t(if (wipeRunning) "settings_forgetting" else "settings_forget"), style = SunType.Label)
        }
      }
      forgot?.let { Notice(trawl.desktop.ForgetNote.line(it), bad = false) }
    }
  }
}

// ---- Pane 7: About (only pinned bottom tab) -------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AboutPane(
  c: AppController,
  onReport: () -> Unit,
) {
  val tk = LocalSunlight.current
  GroupOverline(t("settings_section_about"))
  SettingsGroupCard {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S6)) {
      Text(t("settings_about_version", AppInfo.VERSION), style = SunType.Body, color = tk.ink)
      Text(t("settings_about_maker"), style = SunType.Body, color = tk.ink)
      Text(t("settings_about_runtime", RuntimeInfo.display), style = SunType.Body, color = tk.ink)
      Text(t("settings_about_model"), style = SunType.Body, color = tk.ink)
      Spacer(Modifier.height(Sun.S8))
      FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S12), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
        SunOutlinedButton(onClick = c::openQuickTour) {
          Icon(Icons.Sparkles, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(Sun.S8))
          Text(t("settings_show_quick_tour"), style = SunType.Label)
        }
        SunOutlinedButton(onClick = c::openLicences) { Text(t("licences_title"), style = SunType.Label) }
        SunOutlinedButton(onClick = c::checkForUpdates) {
          Icon(Icons.OpenInNew, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(Sun.S8))
          Text(t("settings_check_updates"), style = SunType.Label)
        }
      }
      Spacer(Modifier.height(Sun.S8))
      Notice(t("settings_about_private"), bad = false)
    }
  }

  Spacer(Modifier.height(Sun.S20))
  GroupOverline(t("settings_section_report"))
  SettingsGroupCard {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      Text(t("settings_report_open_hint"), style = SunType.Body, color = tk.ink)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S12), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
        SunOutlinedButton(onClick = onReport) { Text(t("settings_report_open"), style = SunType.Label) }
        SunOutlinedButton(onClick = c::openLogFolder) { Text(t("settings_report_logs"), style = SunType.Label) }
      }
    }
  }
}

@Composable
private fun StatusPill(text: String, good: Boolean) {
  val tk = LocalSunlight.current
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    if (good) Icon(Icons.Check, contentDescription = null, tint = tk.ink, modifier = Modifier.size(14.dp))
    Text(text, style = SunType.CaptionBold, color = if (good) tk.ink else tk.ink2, maxLines = 1)
  }
}

@Composable
private fun CompactSwitchPill(checked: Boolean) {
  val tk = LocalSunlight.current
  val trackBg = if (checked) tk.marker else tk.paper2
  val trackBorder = if (checked) tk.onMarker.copy(alpha = 0.45f) else tk.line2
  val thumbBg = if (checked) tk.onMarker else tk.ink2
  Box(
    Modifier.width(44.dp).height(24.dp).clip(CircleShape).background(trackBg).border(1.dp, trackBorder, CircleShape).padding(3.dp),
    contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
  ) {
    Box(Modifier.size(16.dp).clip(CircleShape).background(thumbBg))
  }
}

/** The chosen folders, each with its file count and a Remove button; Add a folder and Rescan underneath. */
@Composable
private fun Folders(c: AppController, folders: List<String>, counts: Map<String, Int>, blocked: trawl.desktop.BlockedSummary, onRemove: (String) -> Unit) {
  val tk = LocalSunlight.current
  SectionHeading(t("settings_folders_title"))
  Text(t("settings_folders_body"), style = SunType.Body, color = tk.ink)
  Spacer(Modifier.height(Sun.S8))
  if (folders.isEmpty()) Text(t("settings_folders_empty"), style = SunType.Body, color = tk.ink2)
  folders.forEach { path ->
    SunCard(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
      Row(Modifier.padding(start = Sun.S16, top = 6.dp, bottom = 6.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Folder, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.Icon))
        Spacer(Modifier.width(Sun.S12))
        Column(Modifier.weight(1f)) {
          Text(path, style = SunType.Body, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
          counts[path]?.let { Text(tn("settings_folder_files", it, formatCount(it)), style = SunType.Caption, color = tk.ink2) }
        }
        // Every folder has the same visible word "Remove"; the spoken name says which one.
        SunTextButton(onClick = { onRemove(path) }, modifier = Modifier.semantics { contentDescription = t("speak_remove_named", File(path).name.ifBlank { path }) }) { Text(t("action_remove"), style = SunType.Label) }
      }
    }
  }
  trawl.desktop.BlockedNotice.lines(blocked).forEachIndexed { i, line ->
    Spacer(Modifier.height(Sun.S8))
    if (i == 0 || blocked.other > 0 && blocked.system == 0) Notice(line, bad = true) else Text(line, style = SunType.Caption, color = tk.ink2)
  }
  Spacer(Modifier.height(Sun.S8))
  FlowRow(horizontalArrangement = Arrangement.spacedBy(Sun.S12), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
    SunOutlinedButton(onClick = { Pickers.folder()?.let(c::addFolder) }) {
      Icon(Icons.Add, contentDescription = null, modifier = Modifier.size(20.dp))
      Spacer(Modifier.width(8.dp))
      Text(t("action_add_folder"), style = SunType.Label)
    }
    SunOutlinedButton(onClick = { Pickers.files().takeIf { it.isNotEmpty() }?.let(c::addFiles) }) {
      Icon(Icons.Add, contentDescription = null, modifier = Modifier.size(20.dp))
      Spacer(Modifier.width(8.dp))
      Text(t("action_add_files"), style = SunType.Label)
    }
    SunTextButton(onClick = c::rescan) { Text(t("action_rescan"), style = SunType.Label) }
  }
}

/** Individual files added outside chosen folders (never crawls siblings; removing never touches disk). */
@Composable
private fun AddedFiles(c: AppController, addedFiles: List<String>) {
  if (addedFiles.isEmpty()) return
  val tk = LocalSunlight.current
  SectionHeading(t("settings_added_files_title"))
  Text(t("settings_added_files_body"), style = SunType.Body, color = tk.ink)
  Spacer(Modifier.height(Sun.S8))
  addedFiles.forEach { path ->
    val f = File(path)
    SunCard(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
      Row(Modifier.padding(start = Sun.S16, top = 6.dp, bottom = 6.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Document, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.Icon))
        Spacer(Modifier.width(Sun.S12))
        Column(Modifier.weight(1f)) {
          Text(f.name.ifBlank { path }, style = SunType.Body, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
          Text(PathText.tilde(f.parent.orEmpty()), style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        SunTextButton(
          onClick = { c.removeAddedFile(path) },
          modifier = Modifier.semantics { contentDescription = t("speak_remove_named", f.name.ifBlank { path }) },
        ) { Text(t("action_remove"), style = SunType.Label) }
      }
    }
  }
}

/**
 * Which kinds of file Trawl reads. Its own composable on purpose: the lines inside are the original ones, so the work that adds videos and
 * recordings here merges as a few added lines rather than a rewrite of the page.
 */
@Composable
private fun WhatToRead(c: AppController, settings: Settings, index: IndexUi) {
  val tk = LocalSunlight.current
  SectionHeading(t("settings_kinds_title"))
  Text(t("scope_intro"), style = SunType.Body, color = tk.ink)
  Spacer(Modifier.height(Sun.S8))
  CheckRow(t("kind_plural_photos"), null, settings.indexPhotos, true, { c.setIndexPhotos(!settings.indexPhotos) })
  CheckRow(t("kind_plural_screenshots"), null, settings.indexScreenshots, true, { c.setIndexScreenshots(!settings.indexScreenshots) })
  CheckRow(t("kind_plural_documents"), null, settings.indexDocuments, true, { c.setIndexDocuments(!settings.indexDocuments) })
  CheckRow(t("kind_plural_videos"), null, settings.indexVideos, true, { c.setIndexVideos(!settings.indexVideos) })
  CheckRow(t("kind_plural_audio"), t("settings_recordings_hint"), settings.indexAudio, true, { c.setIndexAudio(!settings.indexAudio) })
  trawl.desktop.ui.settings.HeicRouteNote(settings.indexPhotos)
  if ((settings.indexVideos || settings.indexAudio) && index.mediaDecoder == "none") {
    Spacer(Modifier.height(Sun.S8))
    Notice(t(if (trawl.desktop.Platform.os == trawl.desktop.Os.LINUX) "settings_media_no_ffmpeg" else "settings_media_no_decoder"), bad = true)
  }
  if (settings.indexAudio && !index.speechPack && index.mediaDecoder != null) {
    Spacer(Modifier.height(Sun.S8))
    Text(t("settings_media_no_speech"), style = SunType.Caption, color = tk.ink2)
  }
  if (!settings.indexPhotos && !settings.indexScreenshots && !settings.indexDocuments && !settings.indexVideos && !settings.indexAudio) {
    Spacer(Modifier.height(Sun.S8))
    Notice(t("settings_kinds_all_off"), bad = true)
  }
}

/** Folders inside the chosen ones that Trawl leaves alone, and the add button with its plain-words problem line. */
@Composable
private fun SkippedFolders(c: AppController, settings: Settings, problem: Scope.SkipProblem?, onProblem: (Scope.SkipProblem?) -> Unit) {
  val tk = LocalSunlight.current
  SectionHeading(t("settings_section_excluded"))
  Text(t("settings_excluded_hint"), style = SunType.Body, color = tk.ink)
  Spacer(Modifier.height(Sun.S8))
  if (settings.excludedFolders.isEmpty()) Text(t("settings_excluded_empty"), style = SunType.Body, color = tk.ink2)
  settings.excludedFolders.forEach { path ->
    SunCard(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
      Row(Modifier.padding(start = Sun.S16, top = 6.dp, bottom = 6.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.FolderOpen, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.Icon))
        Spacer(Modifier.width(Sun.S12))
        Text(path, style = SunType.Body, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        SunTextButton(onClick = { c.unskipFolder(path); onProblem(null) }) {
          Text(t("settings_excluded_remove", File(path).name.ifBlank { path }), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
    }
  }
  Spacer(Modifier.height(Sun.S8))
  SunOutlinedButton(onClick = { onProblem(Pickers.folder(settings.folders.firstOrNull()?.let(::File), t("settings_excluded_pick"))?.let(c::skipFolder)) }, enabled = settings.folders.isNotEmpty()) {
    Icon(Icons.Add, contentDescription = null, modifier = Modifier.size(20.dp))
    Spacer(Modifier.width(8.dp))
    Text(t("settings_excluded_add"), style = SunType.Label)
  }
  problem?.let {
    Spacer(Modifier.height(Sun.S8))
    Notice(
      t(when (it) {
        Scope.SkipProblem.NOT_INSIDE -> "settings_excluded_not_inside"
        Scope.SkipProblem.IS_CHOSEN_FOLDER -> "settings_excluded_is_chosen"
        Scope.SkipProblem.NOT_A_FOLDER -> "settings_excluded_not_folder"
      }),
      bad = true,
    )
  }
  if (settings.excludedFiles.isNotEmpty()) {
    Spacer(Modifier.height(Sun.S16))
    Text(t("settings_excluded_files_heading"), style = SunType.Label, color = tk.ink)
    Spacer(Modifier.height(Sun.S4))
    settings.excludedFiles.forEach { path ->
      SunCard(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(Modifier.padding(start = Sun.S16, top = 6.dp, bottom = 6.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
          Icon(Icons.Document, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.Icon))
          Spacer(Modifier.width(Sun.S12))
          Text(path, style = SunType.Body, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
          SunTextButton(onClick = { c.restoreExcludedFile(path) }) {
            Text(t("settings_excluded_files_restore", File(path).name.ifBlank { path }), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }
      }
    }
  }
}

@Composable
private fun StorageRow(label: String, value: String) {
  val tk = LocalSunlight.current
  Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(label, style = SunType.Body, color = tk.ink, modifier = Modifier.weight(1f))
    Text(value, style = SunType.Label, color = tk.ink)
  }
}

/** Pause or Resume reading; the same choice the meter on the main screen offers. */
@Composable
fun PauseButton(c: AppController, paused: Boolean) {
  SunOutlinedButton(onClick = { c.setPaused(!paused) }) { Text(t(if (paused) "action_resume" else "action_pause"), style = SunType.Label) }
}

/** What the watcher is doing, in words: the system watching, the inotify limit that forced polling, or plain polling. */
fun watchLines(w: WatchInfo): List<String> {
  if (w.modes.isEmpty()) return emptyList()
  val out = mutableListOf<String>()
  val modes = w.modes.values
  if (WatchMode.TREE in modes) out += t("settings_watch_native")
  if (WatchMode.DIRS in modes) out += tn("settings_watch_dirs", w.watchedDirs, formatCount(w.watchedDirs))
  if (w.anyPolling) {
    val limit = w.inotifyLimit
    out += if (limit != null) t("settings_watch_limit", w.pollSeconds, formatCount(limit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
    else tn("settings_watch_polling", w.pollSeconds, w.pollSeconds)
  }
  if (out.isEmpty()) out += t("settings_watch_native")
  return out
}
