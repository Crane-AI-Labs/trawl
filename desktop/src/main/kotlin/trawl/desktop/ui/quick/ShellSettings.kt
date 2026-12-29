package trawl.desktop.ui.quick

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.craneai.findr.ui.theme.LocalSunlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import trawl.desktop.Os
import trawl.desktop.rethrowIfCancellationOrFatal
import trawl.desktop.shell.Hotkey
import trawl.desktop.shell.HotkeyStatus
import trawl.desktop.shell.RecorderKeys
import trawl.desktop.shell.Shell
import trawl.desktop.shell.ShortcutCheck
import trawl.desktop.shell.ShortcutMessages
import trawl.desktop.t
import trawl.desktop.ui.Badge
import trawl.desktop.ui.FilterChip
import trawl.desktop.ui.Icons
import trawl.desktop.ui.Notice
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunButton
import trawl.desktop.ui.SunCard
import trawl.desktop.ui.SunDivider
import trawl.desktop.ui.SunIconButton
import trawl.desktop.ui.SunOutlinedButton
import trawl.desktop.ui.SunTextButton
import trawl.desktop.ui.SunType
import trawl.desktop.ui.a11yHeading
import trawl.desktop.ui.a11yLive
import trawl.desktop.ui.sunFocus

/** The running [Shell], for the two pieces below that sit inside other screens without changing those screens' signatures. Provided in ui/App.kt. */
val LocalShell = compositionLocalOf<Shell?> { null }

/** Opens macOS System Settings -> Keyboard Shortcuts (overridable in tests so CI never launches System Settings). */
internal object MacKeyboardSettings {
  const val PREFS_URL = "x-apple.systempreferences:com.apple.Keyboard-Settings.extension"

  @Volatile var opener: () -> Boolean = {
    runCatching {
      ProcessBuilder("open", PREFS_URL).redirectErrorStream(true).start()
      true
    }.getOrDefault(false)
  }

  fun open(): Boolean = opener()
}

/** Polling cadence for automatic macOS Spotlight claim while the 2-step guide card is open (overridable in tests). */
internal object SpotlightAutoClaim {
  @Volatile var pollIntervalMs: Long = 1_200L
}

/**
 * Settings, "Quick search and background": 1-click shortcut presets (including guided macOS `Command + Space`
 * Spotlight replacement), custom shortcut recorder, and keep-running switch.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShellSettings(modifier: Modifier = Modifier) {
  val shell = LocalShell.current ?: return
  val tk = LocalSunlight.current
  val status by shell.hotkey.status.collectAsState()
  val prefs by shell.prefs.collectAsState()
  var recording by remember { mutableStateOf(false) }
  var busy by remember { mutableStateOf(false) }
  var spotlightGuideOpen by remember { mutableStateOf(false) }
  var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
  val scope = trawl.desktop.rememberSafeCoroutineScope("shell-settings") {
    busy = false
    feedback = trawl.desktop.UserErrorMapper.toUserMessage(it, "clean_error_failed") to false
  }
  val (line, good) = ShortcutMessages.forStatus(status, shell.os)
  val wayland = status is HotkeyStatus.Wayland || status is HotkeyStatus.Portal   // the desktop owns the key: no recorder
  val activeHotkey = (status as? HotkeyStatus.Active)?.hotkey
  val presets = remember(shell.os) { Hotkey.presets(shell.os) }

  // Automatic background claim: while the macOS Spotlight guide card is open, check every 1.2 s off the UI thread.
  // The instant the user unchecks Spotlight in System Settings, Trawl claims Command + Space automatically and stops polling (0% CPU when closed).
  LaunchedEffect(spotlightGuideOpen, shell.os) {
    if (!spotlightGuideOpen || shell.os != Os.MAC) return@LaunchedEffect
    while (isActive && spotlightGuideOpen) {
      delay(SpotlightAutoClaim.pollIntervalMs)
      if (!spotlightGuideOpen || busy) continue
      val claimed = try {
        withContext(Dispatchers.IO) {
          shell.tryHotkey(Hotkey.MAC_SPOTLIGHT, allowSystemOverride = true)
        }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        null
      }
      if (claimed is ShortcutCheck.Ok) {
        spotlightGuideOpen = false
        feedback = t("shell_spotlight_claimed") to true
        break
      }
    }
  }

  fun applyPreset(preset: Hotkey.Preset) {
    if (busy) return
    recording = false
    scope.launch {
      busy = true
      val r = try {
        withContext(Dispatchers.IO) {
          shell.tryHotkey(preset.hotkey, allowSystemOverride = preset.replaceSpotlight && shell.os == Os.MAC)
        }
      } finally {
        busy = false
      }
      when (r) {
        is ShortcutCheck.Ok -> {
          spotlightGuideOpen = false
          feedback = if (preset.replaceSpotlight && shell.os == Os.MAC) {
            t("shell_spotlight_claimed") to true
          } else {
            null
          }
        }
        is ShortcutCheck.Taken, is ShortcutCheck.Owned -> {
          if (preset.replaceSpotlight && shell.os == Os.MAC) {
            spotlightGuideOpen = true
            feedback = null
          } else {
            spotlightGuideOpen = false
            feedback = ShortcutMessages.forCheck(r, shell.os)
          }
        }
        else -> {
          spotlightGuideOpen = false
          feedback = ShortcutMessages.forCheck(r, shell.os)
        }
      }
    }
  }

  Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
    Text(t("shell_section_title"), style = SunType.Heading, color = tk.ink, modifier = Modifier.a11yHeading())
    SunCard {
      Column(Modifier.fillMaxWidth().padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
        Column(verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
          Text(t("shell_hotkey_title"), style = SunType.Label, color = tk.ink)
          Text(t("shell_hotkey_desc"), style = SunType.Caption, color = tk.ink2)
        }
        Notice(line, bad = !good, modifier = Modifier.a11yLive())
        if (!wayland) {
          Column(verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
            Text(t("shell_hotkey_presets_label"), style = SunType.CaptionBold, color = tk.ink2)
            FlowRow(
              Modifier.fillMaxWidth().selectableGroup(),
              horizontalArrangement = Arrangement.spacedBy(Sun.S8),
              verticalArrangement = Arrangement.spacedBy(Sun.S8),
            ) {
              presets.forEach { preset ->
                val label = if (preset.replaceSpotlight) {
                  t("shell_hotkey_preset_spotlight")
                } else {
                  preset.hotkey.parts(shell.os).joinToString(" + ")
                }
                val selected = activeHotkey == preset.hotkey
                FilterChip(
                  label = label,
                  icon = if (preset.replaceSpotlight) Icons.Bolt else null,
                  selected = selected,
                  onClick = { applyPreset(preset) },
                  modifier = Modifier.testTag("hotkey_preset_${preset.hotkey.spec}"),
                )
              }
            }
          }

          if (spotlightGuideOpen && shell.os == Os.MAC && activeHotkey != Hotkey.MAC_SPOTLIGHT) {
            SpotlightOverrideGuideCard(
              busy = busy,
              onOpenSystemSettings = {
                scope.launch {
                  val ok = withContext(Dispatchers.IO) { MacKeyboardSettings.open() }
                  if (!ok) feedback = t("shell_spotlight_open_failed") to false
                }
              },
              onRetry = {
                presets.firstOrNull { it.replaceSpotlight }?.let(::applyPreset)
              },
              onDismiss = { spotlightGuideOpen = false },
            )
          }

          feedback?.let { (msg, ok) ->
            Notice(msg, bad = !ok, modifier = Modifier.testTag("shell_hotkey_feedback").a11yLive())
          }

          if (recording) {
            ShortcutRecorderBox(
              shell = shell,
              onFinished = { recording = false },
              onSpotlightTaken = {
                recording = false
                spotlightGuideOpen = true
                feedback = null
              },
            )
          } else {
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(Sun.S8),
              verticalArrangement = Arrangement.spacedBy(Sun.S8),
              itemVerticalAlignment = Alignment.CenterVertically,
            ) {
              SunOutlinedButton(
                onClick = { feedback = null; recording = true },
                modifier = Modifier.testTag("shell_hotkey_change_btn"),
              ) { Text(t("shell_hotkey_change_custom"), style = SunType.Label) }
              SunTextButton(
                onClick = {
                  spotlightGuideOpen = false
                  feedback = null
                  scope.launch(Dispatchers.IO) { shell.resetHotkey() }
                },
              ) { Text(t("shell_hotkey_reset"), style = SunType.Label) }
              SunTextButton(
                onClick = {
                  spotlightGuideOpen = false
                  feedback = null
                  scope.launch(Dispatchers.IO) { shell.turnOffHotkey() }
                },
                enabled = prefs.hotkeyOn,
              ) { Text(t("shell_hotkey_off_button"), style = SunType.Label) }
            }
          }
        }
      }
    }
    SunCard {
      Column(Modifier.fillMaxWidth().padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
        val on = prefs.keepRunning && shell.trayAvailable
        Row(
          Modifier.fillMaxWidth().heightIn(min = Sun.Target)
            .toggleable(value = on, enabled = shell.trayAvailable, role = Role.Switch, onValueChange = shell::setKeepRunning)
            .sunFocus(RoundedCornerShape(12.dp))
            .semantics(mergeDescendants = true) { contentDescription = t("shell_keep_running") },
          verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S12),
        ) {
          Text(t("shell_keep_running"), style = SunType.Label, color = tk.ink, modifier = Modifier.weight(1f))
          Switch(checked = on, onCheckedChange = null, enabled = shell.trayAvailable)
        }
        Text(if (shell.trayAvailable) t("shell_keep_running_desc") else t("shell_tray_unavailable"), style = SunType.Caption, color = tk.ink2)
      }
    }
  }
}

/**
 * Crystal-clear inline 2-step Sunlight guide card shown on macOS when `Command + Space` is still owned by Spotlight
 * (or Input Sources), with a mini-visual of the exact macOS checkbox to uncheck and automatic background claiming.
 */
@Composable
private fun SpotlightOverrideGuideCard(
  busy: Boolean,
  onOpenSystemSettings: () -> Unit,
  onRetry: () -> Unit,
  onDismiss: () -> Unit,
) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(10.dp)
  val mockShape = RoundedCornerShape(8.dp)
  Column(
    Modifier
      .fillMaxWidth()
      .testTag("spotlight_guide_card")
      .clip(shape)
      .background(tk.paper)
      .border(Sun.Border, tk.line, shape)
      .padding(Sun.S16),
    verticalArrangement = Arrangement.spacedBy(Sun.S12),
  ) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Badge(t("shell_spotlight_guide_badge"), marker = true)
      Text(t("shell_spotlight_guide_title"), style = SunType.Label, color = tk.ink, modifier = Modifier.weight(1f))
      SunIconButton(Icons.Close, t("shell_spotlight_guide_close"), onDismiss)
    }
    SunDivider()
    SpotlightGuideStepRow(
      number = "1",
      body = t("shell_spotlight_step1_v2"),
      footnote = t("shell_spotlight_step1_input_note"),
    ) {
      SunOutlinedButton(
        onClick = onOpenSystemSettings,
        modifier = Modifier.testTag("spotlight_open_settings_btn"),
      ) {
        Icon(Icons.OpenInNew, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        Spacer(Modifier.width(Sun.S8))
        Text(t("shell_spotlight_open_prefs_v2"), style = SunType.Label)
      }
    }
    SunDivider()
    SpotlightGuideStepRow(
      number = "2",
      body = t("shell_spotlight_step2_v2"),
      footnote = null,
    ) {
      // Crisp inline mini-visual showing the exact unchecked Spotlight checkbox row in macOS System Settings
      Row(
        Modifier
          .fillMaxWidth()
          .testTag("spotlight_mock_checkbox")
          .clip(mockShape)
          .background(tk.paper2)
          .border(Sun.Hairline, tk.line2, mockShape)
          .padding(horizontal = Sun.S12, vertical = Sun.S8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        Box(
          Modifier
            .size(16.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(tk.paper)
            .border(1.5.dp, tk.ink2, RoundedCornerShape(4.dp)),
        )
        Text(t("shell_spotlight_mock_row"), style = SunType.Body, color = tk.ink, modifier = Modifier.weight(1f))
        Text(
          "⌘Space",
          style = SunType.CaptionBold,
          color = tk.ink2,
          modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(tk.paper)
            .border(Sun.Hairline, tk.line2, RoundedCornerShape(5.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        )
      }
      Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sun.S12),
      ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(tk.good))
        Text(
          t("shell_spotlight_listening"),
          style = SunType.Caption,
          color = tk.ink2,
          modifier = Modifier.weight(1f).testTag("spotlight_listening_status"),
        )
        SunButton(
          onClick = onRetry,
          enabled = !busy,
          modifier = Modifier.testTag("spotlight_retry_btn"),
        ) {
          Text(t("shell_spotlight_retry_now"), style = SunType.Label)
        }
      }
    }
  }
}

@Composable
private fun SpotlightGuideStepRow(
  number: String,
  body: String,
  footnote: String?,
  action: @Composable () -> Unit,
) {
  val tk = LocalSunlight.current
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S12), verticalAlignment = Alignment.Top) {
    Box(
      Modifier
        .padding(top = 1.dp)
        .size(24.dp)
        .clip(CircleShape)
        .background(tk.marker)
        .border(1.dp, tk.onMarker, CircleShape),
      contentAlignment = Alignment.Center,
    ) {
      Text(number, style = SunType.CaptionBold, color = tk.onMarker)
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Text(body, style = SunType.Body, color = tk.ink)
      if (footnote != null) Text(footnote, style = SunType.Caption, color = tk.ink2)
      action()
    }
  }
}

/**
 * The line on the first-run screen: "Open quick search from any app with Control+Shift+Space", with a Change link that opens the
 * recorder in place. One call where the first-run screen wants it: `trawl.desktop.ui.quick.ShortcutLine()`.
 */
@Composable
fun ShortcutLine(modifier: Modifier = Modifier) {
  val shell = LocalShell.current ?: return
  val tk = LocalSunlight.current
  val status by shell.hotkey.status.collectAsState()
  var editing by remember { mutableStateOf(false) }
  val text = when (status) {
    is HotkeyStatus.Active -> t("shell_first_line", (status as HotkeyStatus.Active).hotkey.label(shell.os))
    HotkeyStatus.AllTaken -> t("shell_hotkey_all_taken")
    else -> return   // off, or this desktop cannot listen globally: nothing to promise on the first screen
  }
  Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Text(text, style = SunType.Body, color = tk.ink, modifier = Modifier.weight(1f, fill = false).a11yLive())
      if (!editing) SunTextButton(onClick = { editing = true }) { Text(t("shell_first_change"), style = SunType.Label) }
    }
    if (editing) ShortcutRecorderBox(shell, onFinished = { editing = false })
  }
}

/**
 * Press the keys you want. Everything the keyboard sends is taken while this has the focus (so Cmd+Q-like keys are recorded, not run),
 * except Tab (leave) and Esc (cancel). The pressed combination is tried for real; a taken one is explained and recording continues.
 */
@Composable
fun ShortcutRecorderBox(
  shell: Shell,
  onFinished: () -> Unit,
  onSpotlightTaken: (() -> Unit)? = null,
) {
  val tk = LocalSunlight.current
  val focus = remember { FocusRequester() }
  var message by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
  var busy by remember { mutableStateOf(false) }
  val scope = trawl.desktop.rememberSafeCoroutineScope("shortcut-recorder") {
    busy = false
    message = trawl.desktop.UserErrorMapper.toUserMessage(it, "clean_error_failed") to false
  }
  var hadFocus by remember { mutableStateOf(false) }
  LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
  val shape = RoundedCornerShape(12.dp)
  Column(verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
    Box(
      Modifier.fillMaxWidth().heightIn(min = Sun.Field).border(Sun.Border, tk.ink, shape).padding(horizontal = Sun.S16, vertical = Sun.S12)
        .testTag("shortcut_recorder_box")
        .focusRequester(focus)
        .onFocusChanged {
          if (it.isFocused) hadFocus = true
          else if (hadFocus && !busy) onFinished()
        }
        .focusable()
        .semantics { contentDescription = t("shell_hotkey_press") }
        .onPreviewKeyEvent { e ->
          val code = e.key.nativeKeyCode
          when {
            e.key == Key.Tab || code == TAB -> false
            e.type != KeyEventType.KeyDown -> true
            e.key == Key.Escape || code == RecorderKeys.VK_ESCAPE -> { onFinished(); true }
            else -> {
              RecorderKeys.fromEvent(code, e.isCtrlPressed, e.isAltPressed, e.isShiftPressed, e.isMetaPressed)?.let { h ->
                if (!busy) scope.launch {
                  busy = true
                  val isMacSpotlight = shell.os == Os.MAC && h == Hotkey.MAC_SPOTLIGHT
                  val r = try {
                    withContext(Dispatchers.IO) { shell.tryHotkey(h, allowSystemOverride = isMacSpotlight) }
                  } finally {
                    busy = false
                  }
                  if (isMacSpotlight && (r is ShortcutCheck.Taken || r is ShortcutCheck.Owned) && onSpotlightTaken != null) {
                    onSpotlightTaken()
                  } else {
                    message = ShortcutMessages.forCheck(r, shell.os)
                    if (r is ShortcutCheck.Ok) onFinished()
                  }
                }
              }
              true
            }
          }
        },
      contentAlignment = Alignment.CenterStart,
    ) { Text(t("shell_hotkey_press"), style = SunType.Body, color = tk.ink) }
    message?.let { (m, good) -> Notice(m, bad = !good, modifier = Modifier.a11yLive()) }
  }
}

private const val TAB = 9

/** Provides the shell to everything below (App.kt wraps the window content in this). */
@Composable
fun WithShell(shell: Shell, content: @Composable () -> Unit) = CompositionLocalProvider(LocalShell provides shell, content = content)
