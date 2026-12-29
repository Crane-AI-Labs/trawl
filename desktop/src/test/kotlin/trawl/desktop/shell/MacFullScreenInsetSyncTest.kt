package trawl.desktop.shell

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import trawl.desktop.Os
import trawl.desktop.Platform

/**
 * Regression guards for the notched-MacBook Maximized <-> native macOS Full-Screen inset-staleness bug:
 * when outer `NSWindow.frame` is identical before and after entering/exiting Full Screen (e.g. `1512x949`
 * below the 33 px notch), AppKit does not fire `windowDidResize:` while `contentView` changes height by 28 px,
 * so OpenJDK 21's `LWWindowPeer` keeps stale `insets.top = 28` (shifting clicks up by 28 px and deadening
 * `TopBar` and `FilterBarRow`) unless we observe Full-Screen transitions and force `notifyReshape(...)`.
 */
class MacFullScreenInsetSyncTest {
  private fun repoRoot(): File {
    var cur = File(System.getProperty("user.dir")).canonicalFile
    repeat(4) {
      if (File(cur, "desktop/native/trawl-mac.m").isFile) return cur
      cur = cur.parentFile ?: return@repeat
    }
    error("Could not locate repo root containing desktop/native/trawl-mac.m")
  }

  @Test
  fun nativeBridgeGuardsFullScreenControlsAndObservesBothTransitionsOffMain() {
    val src = File(repoRoot(), "desktop/native/trawl-mac.m").readText()
    val controlsFn = src.substringAfter("static void ensureMainWindowControlsOnMain(NSWindow *win)")
      .substringBefore("static void removeMainFullScreenObserversOnMain")
    assertTrue(
      controlsFn.contains("NSWindowStyleMaskFullScreen") && controlsFn.contains("return;"),
      "ensureMainWindowControlsOnMain must return early when NSWindowStyleMaskFullScreen is set (never unhide minBtn or mutate styleMask in Full Screen)",
    )
    assertTrue(
      src.contains("NSWindowDidEnterFullScreenNotification"),
      "trawl-mac.m must observe NSWindowDidEnterFullScreenNotification",
    )
    assertTrue(
      src.contains("NSWindowDidExitFullScreenNotification"),
      "trawl-mac.m must observe NSWindowDidExitFullScreenNotification",
    )
    assertTrue(
      src.contains("trawl_mac_set_main_fullscreen_callback"),
      "trawl-mac.m must export trawl_mac_set_main_fullscreen_callback",
    )
    val fsSection = src.substringAfter("void trawl_mac_set_main_fullscreen_callback")
      .substringBefore("void trawl_mac_configure_main")
    assertFalse(
      fsSection.contains("dispatch_sync"),
      "Full-Screen observer bridge must never use dispatch_sync (AB-BA deadlock guard)",
    )
    assertTrue(
      fsSection.contains("dispatchMainFullScreenAsync"),
      "Full-Screen observer notifications must dispatch callback asynchronously off the AppKit main queue",
    )
  }

  @Test
  fun appWiresMainFullScreenObserverToSyncAwtWindowInsetsAndDisposesCleanly() {
    val root = repoRoot()
    val appSrc = File(root, "desktop/src/main/kotlin/trawl/desktop/ui/App.kt").readText()
    assertTrue(
      appSrc.contains("MacNative.observeMainFullScreen(window)"),
      "App.kt must register MacNative.observeMainFullScreen(window) on macOS main window",
    )
    assertTrue(
      appSrc.contains("MacNative.syncAwtWindowInsets(window)"),
      "App.kt must call MacNative.syncAwtWindowInsets(window) on macOS Full-Screen transitions",
    )
    assertTrue(
      appSrc.contains("MacNative.clearMainFullScreenObserver()"),
      "App.kt must clear the Full-Screen observer on window dispose",
    )
  }

  @Test
  fun syncAwtWindowInsetsHandlesNonDisplayableWindowSafely() {
    if (java.awt.GraphicsEnvironment.isHeadless()) return
    val frame = javax.swing.JFrame()
    try {
      assertFalse(MacNative.syncAwtWindowInsets(frame), "Non-displayable window must return false without throwing")
    } finally {
      frame.dispose()
    }
    if (Platform.os == Os.MAC && MacNative.available) {
      MacNative.clearMainFullScreenObserver()
    }
  }
}
