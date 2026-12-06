package trawl.desktop.shell

import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import trawl.desktop.AppController
import trawl.desktop.Os
import trawl.desktop.Platform
import trawl.desktop.Screen
import trawl.desktop.Strings
import trawl.desktop.ThemeChoice
import trawl.desktop.runDesktopComposeUiTest
import trawl.desktop.t
import trawl.desktop.ui.App
import trawl.desktop.ui.SettingsScreen
import trawl.desktop.ui.SunlightTheme
import trawl.desktop.ui.quick.MacKeyboardSettings
import trawl.desktop.ui.quick.ShellSettings
import trawl.desktop.ui.quick.SpotlightAutoClaim
import trawl.desktop.ui.quick.WithShell

@OptIn(ExperimentalTestApi::class)
class SpotlightOverrideAndPresetsTest {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val dirs = ArrayList<File>()
  private val shells = ArrayList<Shell>()
  private val origOpener = MacKeyboardSettings.opener
  private val origPollMs = SpotlightAutoClaim.pollIntervalMs

  private fun tmp(prefix: String = "trawl-spotlight"): File =
    Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @BeforeTest fun setUp() {
    Strings.use(Locale.ENGLISH)
  }

  @AfterTest fun tearDown() {
    MacKeyboardSettings.opener = origOpener
    SpotlightAutoClaim.pollIntervalMs = origPollMs
    shells.forEach { runCatching { it.close() } }
    shells.clear()
    scope.cancel()
    dirs.forEach { it.deleteRecursively() }
  }

  private class MutableFakeHotkey(val taken: MutableSet<String> = HashSet()) : GlobalHotkey {
    @Volatile var registered: Hotkey? = null
    val registerCalls = java.util.concurrent.atomic.AtomicInteger(0)
    override fun register(h: Hotkey, onPressed: () -> Unit): HotkeyResult {
      registerCalls.incrementAndGet()
      if (h.spec in taken) return HotkeyResult.Taken("an enabled system shortcut")
      registered = h
      return HotkeyResult.Ok
    }
    override fun unregister() { registered = null }
  }

  private fun makeShell(os: Os, native: GlobalHotkey): Pair<AppController, Shell> {
    val dataDir = tmp("trawl-shell-data")
    val c = AppController(dataDir, Platform.UserFolders(tmp(), tmp(), tmp()), logSink = {}, scope = scope)
    c.skipFirstRun()
    c.closeQuickTour(dontShowAgain = true)
    val s = Shell(c, dataDir, CoroutineScope(SupervisorJob() + Dispatchers.Default), os = os, trayAvailable = true, nativeHotkey = native)
    shells += s
    val end = System.currentTimeMillis() + 5_000
    while (System.currentTimeMillis() < end && s.hotkey.status.value is HotkeyStatus.Off) Thread.sleep(20)
    return c to s
  }

  @Test fun presetsPartsAndLiveSpotlightOverrideValidation() {
    val macPresets = Hotkey.presets(Os.MAC)
    assertEquals(listOf("meta+space", "alt+space", "ctrl+shift+space"), macPresets.map { it.hotkey.spec })
    assertEquals(listOf(true, false, false), macPresets.map { it.replaceSpotlight })
    assertEquals(listOf("Command", "Space"), macPresets[0].hotkey.parts(Os.MAC))
    assertEquals(listOf("Option", "Space"), macPresets[1].hotkey.parts(Os.MAC))
    assertEquals(listOf("Control", "Shift", "Space"), macPresets[2].hotkey.parts(Os.MAC))

    val winPresets = Hotkey.presets(Os.WINDOWS)
    assertEquals(listOf("alt+space", "ctrl+alt+space", "ctrl+shift+space"), winPresets.map { it.hotkey.spec })
    assertTrue(winPresets.none { it.replaceSpotlight })
    assertEquals(listOf("Alt", "Space"), winPresets[0].hotkey.parts(Os.WINDOWS))
    assertEquals(listOf("Ctrl", "Alt", "Space"), winPresets[1].hotkey.parts(Os.WINDOWS))

    val linuxPresets = Hotkey.presets(Os.LINUX)
    assertEquals(listOf("alt+space", "ctrl+alt+space", "ctrl+shift+space"), linuxPresets.map { it.hotkey.spec })

    // Guided Spotlight override probes the live OS layer: Taken when Spotlight owns it, Ok with zero stale warning when freed
    val takenCheck = ShortcutRecorder.check(Hotkey.MAC_SPOTLIGHT, Os.MAC, allowSystemOverride = true) { HotkeyResult.Taken("sys") }
    assertEquals(ShortcutCheck.Taken(Hotkey.MAC_SPOTLIGHT), takenCheck)
    val okCheck = ShortcutRecorder.check(Hotkey.MAC_SPOTLIGHT, Os.MAC, allowSystemOverride = true) { HotkeyResult.Ok }
    val ok = assertIs<ShortcutCheck.Ok>(okCheck)
    assertEquals(Hotkey.MAC_SPOTLIGHT, ok.hotkey)
    assertNull(ok.warning, "Claimed Command+Space must not show a stale Spotlight warning")

    // Persisted meta+space after restart also activates with zero stale warning when Spotlight is disabled
    val native = MutableFakeHotkey()
    val svc = HotkeyService(Os.MAC, native) {}
    svc.apply(ShellPrefs(hotkeyOn = true, hotkey = "meta+space"))
    val active = assertIs<HotkeyStatus.Active>(svc.status.value)
    assertEquals(Hotkey.MAC_SPOTLIGHT, active.hotkey)
    assertNull(active.warning)
  }

  @Test fun macSpotlightPresetGuidedFlowRetryAndCustomRecorder() = runDesktopComposeUiTest(width = 1120, height = 800) {
    val native = MutableFakeHotkey(taken = mutableSetOf("meta+space"))
    val (c, shell) = makeShell(Os.MAC, native)
    var prefsOpened = 0
    MacKeyboardSettings.opener = { prefsOpened++; true }

    setContent {
      WithShell(shell) {
        SunlightTheme(ThemeChoice.LIGHT) {
          Surface(Modifier.size(1120.dp, 800.dp), color = MaterialTheme.colorScheme.background) {
            SettingsScreen(c)
          }
        }
      }
    }

    // All 3 macOS presets render and default Control+Shift+Space is selected
    onNodeWithTag("hotkey_preset_meta+space").performScrollTo().assertExists()
    onNodeWithTag("hotkey_preset_alt+space").assertExists()
    onNodeWithTag("hotkey_preset_ctrl+shift+space").assertIsSelected()

    // 1-click Option + Space preset activates immediately
    onNodeWithTag("hotkey_preset_alt+space").performScrollTo().performClick()
    waitUntil(timeoutMillis = 5_000) { shell.hotkey.active?.spec == "alt+space" }
    onNodeWithTag("hotkey_preset_alt+space").assertIsSelected()

    // Clicking Command + Space (Replace Spotlight) while Spotlight owns it opens the 2-step guide card without dropping Option+Space
    onNodeWithTag("hotkey_preset_meta+space").performScrollTo().performClick()
    waitUntil(timeoutMillis = 5_000) {
      onAllNodesWithTag("spotlight_guide_card").fetchSemanticsNodes().isNotEmpty()
    }
    assertEquals("alt+space", shell.hotkey.active?.spec, "Failed Spotlight attempt must restore previous active shortcut")
    onNodeWithText(t("shell_spotlight_step1_input_note")).assertExists()
    onNodeWithTag("spotlight_mock_checkbox").assertExists()
    onNodeWithTag("spotlight_listening_status").assertExists()

    // Step 1: clicking Open Keyboard Settings invokes macOS Keyboard Settings URL opener
    onNodeWithTag("spotlight_open_settings_btn").performScrollTo().performClick()
    waitUntil(timeoutMillis = 5_000) { prefsOpened == 1 }

    // Step 2: user unchecks Spotlight in System Settings -> clicking Try Command + Space again claims it cleanly!
    native.taken.remove("meta+space")
    onNodeWithTag("spotlight_retry_btn").performScrollTo().performClick()
    waitUntil(timeoutMillis = 5_000) { shell.hotkey.active == Hotkey.MAC_SPOTLIGHT }
    waitForIdle()
    assertEquals("meta+space", shell.prefs.value.hotkey)
    assertTrue(onAllNodesWithTag("spotlight_guide_card").fetchSemanticsNodes().isEmpty(), "Guide card collapses once claimed")
    onNodeWithTag("hotkey_preset_meta+space").assertIsSelected()
    assertTrue(onAllNodesWithText(t("shell_spotlight_claimed")).fetchSemanticsNodes().isNotEmpty())

    // Custom shortcut recorder button still opens ShortcutRecorderBox and Esc cancels cleanly
    onNodeWithTag("shell_hotkey_change_btn").performScrollTo().performClick()
    waitUntil(timeoutMillis = 5_000) {
      onAllNodesWithTag("shortcut_recorder_box").fetchSemanticsNodes().isNotEmpty()
    }
    onNodeWithTag("shortcut_recorder_box").performScrollTo().performKeyInput { pressKey(Key.Escape) }
    waitUntil(timeoutMillis = 5_000) {
      onAllNodesWithTag("shortcut_recorder_box").fetchSemanticsNodes().isEmpty()
    }
  }

  @Test fun macSpotlightGuideAutoClaimsWhenSpotlightFreedAndStopsPolling() = runDesktopComposeUiTest(width = 1120, height = 800) {
    SpotlightAutoClaim.pollIntervalMs = 60L
    val native = MutableFakeHotkey(taken = mutableSetOf("meta+space"))
    val (_, shell) = makeShell(Os.MAC, native)

    setContent {
      WithShell(shell) {
        SunlightTheme(ThemeChoice.LIGHT) {
          Surface(Modifier.size(1120.dp, 800.dp), color = MaterialTheme.colorScheme.background) {
            ShellSettings()
          }
        }
      }
    }

    // Open Spotlight guide card while Spotlight still owns Command+Space
    onNodeWithTag("hotkey_preset_meta+space").performClick()
    waitUntil(timeoutMillis = 5_000) {
      onAllNodesWithTag("spotlight_guide_card").fetchSemanticsNodes().isNotEmpty()
    }
    onNodeWithTag("spotlight_mock_checkbox").assertExists()
    onNodeWithTag("spotlight_listening_status").assertExists()

    // User unchecks "Show Spotlight search" in System Settings -> WITHOUT clicking any Retry button, Trawl auto-claims!
    native.taken.remove("meta+space")
    waitUntil(timeoutMillis = 5_000) {
      shell.hotkey.active == Hotkey.MAC_SPOTLIGHT &&
        onAllNodesWithTag("spotlight_guide_card").fetchSemanticsNodes().isEmpty() &&
        onAllNodesWithText(t("shell_spotlight_claimed")).fetchSemanticsNodes().isNotEmpty()
    }
    waitForIdle()
    assertEquals("meta+space", shell.prefs.value.hotkey)

    // Verify background polling stopped completely once claimed (0% idle CPU / 0 further register calls)
    val callsAfterClaim = native.registerCalls.get()
    Thread.sleep(240)
    assertEquals(callsAfterClaim, native.registerCalls.get(), "Polling must stop immediately once Command+Space is claimed")
  }

  @Test fun windowsPresetsSwitchWithoutSpotlightGuide() = runDesktopComposeUiTest(width = 1120, height = 800) {
    val native = MutableFakeHotkey()
    val (_, shell) = makeShell(Os.WINDOWS, native)

    setContent {
      WithShell(shell) {
        SunlightTheme(ThemeChoice.LIGHT) {
          Surface(Modifier.size(1120.dp, 800.dp), color = MaterialTheme.colorScheme.background) {
            ShellSettings()
          }
        }
      }
    }

    onNodeWithTag("hotkey_preset_ctrl+alt+space").assertIsSelected()
    onNodeWithTag("hotkey_preset_alt+space").assertExists()
    onNodeWithTag("hotkey_preset_ctrl+shift+space").performClick()
    waitUntil(timeoutMillis = 5_000) { shell.hotkey.active?.spec == "ctrl+shift+space" }
    onNodeWithTag("hotkey_preset_ctrl+shift+space").assertIsSelected()
    assertTrue(onAllNodesWithTag("spotlight_guide_card").fetchSemanticsNodes().isEmpty())
  }

  @Test fun quickTourCard1ShowsLiveActiveHotkeyAndOpensSettingsGeneral() = runDesktopComposeUiTest(width = 1120, height = 800) {
    val native = MutableFakeHotkey()
    val (c, shell) = makeShell(Os.MAC, native)
    val claimed = shell.tryHotkey(Hotkey.MAC_SPOTLIGHT, allowSystemOverride = true)
    assertIs<ShortcutCheck.Ok>(claimed)
    c.openQuickTour()

    setContent {
      WithShell(shell) {
        SunlightTheme(ThemeChoice.LIGHT) {
          Surface(Modifier.size(1120.dp, 800.dp), color = MaterialTheme.colorScheme.background) {
            App(c)
          }
        }
      }
    }

    waitUntil(timeoutMillis = 5_000) {
      onAllNodesWithTag("quick_tour_dialog").fetchSemanticsNodes().isNotEmpty()
    }
    // Live keycaps show "Command" + "Space" (NOT hardcoded "Control" / "Shift")
    assertTrue(onAllNodesWithText("Command").fetchSemanticsNodes().isNotEmpty())
    assertTrue(onAllNodesWithText("Space").fetchSemanticsNodes().isNotEmpty())
    assertTrue(onAllNodesWithText("Control").fetchSemanticsNodes().isEmpty())

    // Clicking "Change shortcut" closes the tour and navigates straight to Settings -> General
    onNodeWithTag("quick_tour_change_shortcut").performClick()
    waitUntil(timeoutMillis = 5_000) { !c.tourOpen.value && c.screen.value == Screen.SETTINGS }
    assertFalse(c.tourOpen.value)
    assertEquals(Screen.SETTINGS, c.screen.value)
    onNodeWithTag("hotkey_preset_meta+space").performScrollTo().assertIsSelected()
  }

  @Test fun quickTourOpenedFromSettingsAboutSwitchesToGeneralOnChangeShortcut() = runDesktopComposeUiTest(width = 1120, height = 800) {
    val native = MutableFakeHotkey(taken = mutableSetOf("meta+space"))
    val (c, shell) = makeShell(Os.MAC, native)
    c.openSettings()

    setContent {
      WithShell(shell) {
        SunlightTheme(ThemeChoice.LIGHT) {
          Surface(Modifier.size(1120.dp, 800.dp), color = MaterialTheme.colorScheme.background) {
            App(c)
          }
        }
      }
    }

    // Navigate to Settings -> About and launch Quick Tour from About
    onNodeWithText(t("settings_nav_about")).performClick()
    waitUntil(timeoutMillis = 5_000) {
      onAllNodesWithText(t("settings_show_quick_tour")).fetchSemanticsNodes().isNotEmpty()
    }
    onNodeWithText(t("settings_show_quick_tour")).performScrollTo().performClick()
    waitUntil(timeoutMillis = 5_000) {
      onAllNodesWithTag("quick_tour_change_shortcut").fetchSemanticsNodes().isNotEmpty()
    }

    // Clicking Change shortcut closes Quick Tour AND switches active Settings section from About -> General!
    onNodeWithTag("quick_tour_change_shortcut").performClick()
    waitUntil(timeoutMillis = 5_000) {
      !c.tourOpen.value && onAllNodesWithTag("hotkey_preset_meta+space").fetchSemanticsNodes().isNotEmpty()
    }
    assertEquals(Screen.SETTINGS, c.screen.value)
    onNodeWithText(t("shell_hotkey_presets_label")).assertExists()
  }

  @Test fun macNativeSystemHotkeysDetectsUntouchedSpotlightOnMacOs() {
    if (Platform.os != Os.MAC || !MacNative.available) return
    val sys = MacNative.systemHotkeys()
    assertTrue(sys != null, "MacNative.systemHotkeys() must succeed on macOS")
    // Verify live consistency with com.apple.symbolichotkeys: if key 64 is absent or enabled on (49, cmdKey),
    // MacNative.systemHotkeys() MUST include (49 to 256) so Replace Spotlight opens the 2-step guide.
    val proc = ProcessBuilder(
      "python3", "-c",
      "import plistlib, subprocess, sys; d = plistlib.loads(subprocess.check_output(['defaults', 'export', 'com.apple.symbolichotkeys', '-'])).get('AppleSymbolicHotKeys', {}); k = d.get('64'); print('FREE' if (k is not None and (not k.get('enabled') or (k.get('value', {}).get('parameters', [0,0,0])[1:3] != [49, 1048576]))) else 'TAKEN')",
    ).start()
    val state = proc.inputStream.bufferedReader().readText().trim()
    proc.waitFor()
    if (state == "TAKEN") {
      assertTrue((49 to HotkeyCodes.MAC_CMD) in sys, "Untouched/enabled Spotlight (49, 256) must be present in MacNative.systemHotkeys(): $sys")
    }
  }

  @Test fun renderSpotlightGuideVisualProofsWhenRequested() {
    val outDirProp = System.getenv("TRAWL_SPOTLIGHT_SHOTS_DIR")?.takeIf { it.isNotBlank() } ?: return
    val outDir = File(outDirProp).apply { mkdirs() }

    fun captureSettingsGuide(name: String, theme: ThemeChoice, width: Int, height: Int) {
      val native = MutableFakeHotkey(taken = mutableSetOf("meta+space"))
      val (c, shell) = makeShell(Os.MAC, native)
      runDesktopComposeUiTest(width = width, height = height) {
        setContent {
          WithShell(shell) {
            SunlightTheme(theme) {
              Surface(Modifier.size(width.dp, height.dp), color = MaterialTheme.colorScheme.background) {
                SettingsScreen(c)
              }
            }
          }
        }
        onNodeWithTag("hotkey_preset_meta+space").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
          onAllNodesWithTag("spotlight_guide_card").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("spotlight_retry_btn").performScrollTo()
        waitForIdle()
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(outDir, name))
      }
    }

    captureSettingsGuide("spotlight-guide-light.png", ThemeChoice.LIGHT, 1120, 800)
    captureSettingsGuide("spotlight-guide-dark.png", ThemeChoice.DARK, 1120, 800)
    captureSettingsGuide("spotlight-guide-compact-light.png", ThemeChoice.LIGHT, 720, 560)

    // Also capture Quick Tour Card 1 displaying live Command + Space keycaps + Change shortcut link
    val nativeFree = MutableFakeHotkey()
    val (cTour, shellTour) = makeShell(Os.MAC, nativeFree)
    shellTour.tryHotkey(Hotkey.MAC_SPOTLIGHT, allowSystemOverride = true)
    cTour.openQuickTour()
    runDesktopComposeUiTest(width = 1120, height = 800) {
      setContent {
        WithShell(shellTour) {
          SunlightTheme(ThemeChoice.LIGHT) {
            Surface(Modifier.size(1120.dp, 800.dp), color = MaterialTheme.colorScheme.background) {
              App(cTour)
            }
          }
        }
      }
      waitUntil(timeoutMillis = 5_000) {
        onAllNodesWithTag("quick_tour_change_shortcut").fetchSemanticsNodes().isNotEmpty()
      }
      waitForIdle()
      ImageIO.write(onNodeWithTag("quick_tour_dialog").captureToImage().toAwtImage(), "png", File(outDir, "quick-tour-dynamic-cmd-space-light.png"))
    }
  }
}
