package trawl.desktop.shell

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import java.awt.Window
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import trawl.desktop.MediaDecoder
import trawl.desktop.MediaInfo
import trawl.desktop.Os
import trawl.desktop.PcmOut
import trawl.desktop.PlayState
import trawl.desktop.PreviewPlayer
import trawl.desktop.ui.quick.PreviewShape
import trawl.desktop.ui.quick.highlightTerms
import trawl.desktop.ui.quick.quickKeyFor

/** A window object without a screen: the raise logic only passes it to its native steps, which are fakes here. */
@Suppress("DEPRECATION")
internal fun fakeWindow(): Window {
  val rf = sun.reflect.ReflectionFactory.getReflectionFactory()
  val ctor = rf.newConstructorForSerialization(Window::class.java, Any::class.java.getDeclaredConstructor())
  return ctor.newInstance() as Window
}

class QuickPanelSizingTest {
  @Test fun aBigLaptopGetsTheCompactAndUnifiedSplitPanel() {
    val c = QuickPanelSizing.of(1512, 982, preview = false, compact = true)
    assertEquals(720, c.width)
    assertEquals(70, c.height)

    val l = QuickPanelSizing.of(1512, 982, preview = false)
    assertEquals(720, l.width)
    assertEquals(600, l.height)

    val p = QuickPanelSizing.of(1512, 982, preview = true)
    assertEquals(980, p.width)
    assertEquals(600, p.height)
    assertEquals(l.height, p.height, "toggling split preview on/off must have ZERO vertical jump")
    assertEquals(p, QuickPanelSizing.boundingCanvas(1512, 982))
    assertEquals(243, QuickPanelSizing.compactTopOffset(600, 70))
  }

  @Test fun aSmallLaptopGetsCalmZeroJumpSizingThatStillFits() {
    val s = QuickPanelSizing.of(1280, 800, preview = false)
    assertEquals(720, s.width)
    assertEquals(600, s.height)
    val p = QuickPanelSizing.of(1280, 800, preview = true)
    assertEquals(980, p.width)
    assertEquals(600, p.height)
    assertTrue(p.width <= 1280 * 0.88 + 1 && p.height <= 800 * 0.80 + 1, "the split panel keeps a margin on a 1280 x 800 screen: $p")
  }

  @Test fun narrowScreensStayListOnlyWithoutOverflowing() {
    assertTrue(QuickPanelSizing.of(720, 600, preview = true).width <= 680)
    assertTrue(QuickPanelSizing.of(800, 600, false).width <= 720)
    assertTrue(QuickPanelSizing.of(300, 300, false).width >= QuickPanelSizing.MIN_WIDTH)
  }

  @Test fun theSplitPanelIsWiderThanListAtTheExactSameHeight() {
    val l = QuickPanelSizing.of(1512, 982, false)
    val p = QuickPanelSizing.of(1512, 982, true)
    assertTrue(p.width > l.width)
    assertEquals(l.height, p.height)
    assertEquals(980, p.width)
    assertEquals(600, p.height)
  }

  @Test fun itIsCentredAndSitsNearOpticalCenter() {
    assertEquals(266, QuickPanelSizing.left(0, 1512, 980))
    assertEquals(1920 + 470, QuickPanelSizing.left(1920, 1920, 980))   // a second screen to the right
    assertEquals(401, QuickPanelSizing.top(0, 982, 70))                // compact summon pill near optical center
    assertEquals(168, QuickPanelSizing.top(0, 982, 600))               // split panel centered vertically
  }

  @Test fun itMovesUpRatherThanRunOffTheBottom() {
    val top = QuickPanelSizing.top(0, 800, 672)
    assertTrue(top + 672 <= 800, "the card ends on screen: top=$top")
    assertTrue(top >= 0)
  }

  @Test fun initialOverlayBoundsAreCenteredNeverAtZeroZero() {
    val screen = java.awt.Rectangle(0, 0, 1512, 982)
    val canvas = QuickPanelSizing.boundingCanvas(screen.width, screen.height)
    val bounds = trawl.desktop.ui.quick.initialOverlayBounds(screen, canvas, insetPx = 28)
    assertTrue(bounds.x > 0, "Initial ComposeWindow X must be horizontally centered, never 0: $bounds")
    assertTrue(bounds.y > 0, "Initial ComposeWindow Y must be vertically centered, never 0: $bounds")
    assertEquals(980 + 56, bounds.width)
    assertEquals(600 + 56, bounds.height)
    assertEquals(168 - 28, bounds.y)

    // Secondary display to the right is centered on THAT screen, never at (0, 0)
    val second = java.awt.Rectangle(1512, 0, 1920, 1080)
    val b2 = trawl.desktop.ui.quick.initialOverlayBounds(second, QuickPanelSizing.boundingCanvas(second.width, second.height), insetPx = 28)
    assertTrue(b2.x > 1512 && b2.y > 0, "Secondary monitor overlay must center on second display: $b2")
  }

  @OptIn(ExperimentalTestApi::class)
  @Test fun everySummonFocusNonceStartsStrictlyAtCompactCenterEvenAfterExpandedSessionAndExpandsSmoothlyOnType() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val files = listOf(fakeFile(1, "invoice-march.pdf", FileKind.PDF))
    val api = PreviewSearch(files)
    val state = QuickPanelState(api, scope, onClose = {}, debounceMs = 0L)
    val nonce = androidx.compose.runtime.mutableIntStateOf(1)
    val expectedTop = QuickPanelSizing.compactTopOffset(600, QuickPanelSizing.COMPACT_HEIGHT).toFloat()
    try {
      trawl.desktop.runDesktopComposeUiTest(width = 980, height = 600) {
        mainClock.autoAdvance = false
        setContent {
          trawl.desktop.ui.SunlightTheme(trawl.desktop.ThemeChoice.DARK) {
            trawl.desktop.ui.quick.QuickPanel(
              state = state,
              os = Os.MAC,
              shortcut = "⌘Space",
              focusNonce = nonce.intValue,
              inset = 0.dp,
              animatedCanvas = true,
              reduceMotion = false,
            )
          }
        }
        // Frame 0 of Summon #1: MUST already sit dead at optical-center compactTopOffset (NEVER 0.dp!)
        mainClock.advanceTimeByFrame()
        val f0Summon1 = onNodeWithTag("quick_panel_card").getUnclippedBoundsInRoot()
        assertEquals(expectedTop, f0Summon1.top.value, 1.5f, "Frame 0 of summon #1 must start at compactTopOffset ($expectedTop), got ${f0Summon1.top}")
        assertEquals(QuickPanelSizing.COMPACT_HEIGHT.toFloat(), (f0Summon1.bottom - f0Summon1.top).value, 1.5f)

        // Start typing -> triggers smooth 180 ms expansion (NOT instant snap at 60 ms, reaches 0.dp / 600.dp after 220 ms)
        state.setQuery("invoice")
        mainClock.advanceTimeBy(60L)
        val midExpand = onNodeWithTag("quick_panel_card").getUnclippedBoundsInRoot()
        assertTrue(midExpand.top.value in 1f..(expectedTop - 1f), "Typing must smoothly animate upward from $expectedTop -> 0 (mid=${midExpand.top})")
        assertTrue((midExpand.bottom - midExpand.top).value in 80f..590f, "Typing must smoothly grow height (mid=${midExpand.bottom - midExpand.top})")

        mainClock.advanceTimeBy(220L)
        val expandedBounds = onNodeWithTag("quick_panel_card").getUnclippedBoundsInRoot()
        assertEquals(0f, expandedBounds.top.value, 1.5f, "Expanded list must reach top = 0.dp")
        assertEquals(600f, (expandedBounds.bottom - expandedBounds.top).value, 1.5f)

        // Simulate hide + re-summon (reset + focusNonce++): Frame 0 of Summon #2 MUST immediately start at compactTopOffset (ZERO 0.dp flash!)
        state.reset()
        nonce.intValue = 2
        mainClock.advanceTimeByFrame()
        val f0Summon2 = onNodeWithTag("quick_panel_card").getUnclippedBoundsInRoot()
        assertEquals(expectedTop, f0Summon2.top.value, 1.5f, "Frame 0 of summon #2 after expanded session must start at compactTopOffset ($expectedTop), NEVER 0.dp!")
        assertEquals(QuickPanelSizing.COMPACT_HEIGHT.toFloat(), (f0Summon2.bottom - f0Summon2.top).value, 1.5f)

        // Summon #3 after another hide/re-open also starts strictly at compactTopOffset
        state.setQuery("invoice")
        mainClock.advanceTimeBy(250L)
        state.reset()
        nonce.intValue = 3
        mainClock.advanceTimeByFrame()
        val f0Summon3 = onNodeWithTag("quick_panel_card").getUnclippedBoundsInRoot()
        assertEquals(expectedTop, f0Summon3.top.value, 1.5f, "Frame 0 of summon #3 must start strictly at compactTopOffset ($expectedTop)")
      }
    } finally {
      scope.cancel()
    }
  }
}

class RaiseLadderTest {
  @Test fun everySystemGetsFourAttemptsAndEachAttemptDoesSomething() {
    for (os in Os.entries) {
      assertEquals(4, RaiseLadder.ATTEMPTS)
      for (n in 0 until RaiseLadder.ATTEMPTS) {
        assertTrue(RaiseLadder.steps(os, n).isNotEmpty(), "$os attempt $n")
        assertNotNull(RaiseLadder.checkAfterMs(n))
      }
      assertNull(RaiseLadder.checkAfterMs(RaiseLadder.ATTEMPTS))
    }
  }

  @Test fun anOrdinaryWindowIsNeverPutOnTheMacOverlayLevel() {
    assertTrue(RaiseStep.MAC_JOIN_SPACES in RaiseLadder.steps(Os.MAC, 0))
    assertTrue(RaiseStep.MAC_JOIN_SPACES !in RaiseLadder.steps(Os.MAC, 0, overlay = false), "the main window keeps its level and its Space")
    for (n in 0 until RaiseLadder.ATTEMPTS) assertTrue(RaiseLadder.steps(Os.MAC, n, overlay = false).isNotEmpty())
    assertEquals(RaiseLadder.steps(Os.WINDOWS, 1), RaiseLadder.steps(Os.WINDOWS, 1, overlay = false))
  }

  @Test fun theWaitsGrowSoALateSystemAnswerIsStillCaught() {
    val waits = (0 until 4).map { RaiseLadder.checkAfterMs(it)!! }
    assertEquals(waits.sorted(), waits)
    assertTrue(waits.last() <= 600, "the whole ladder is over within about a second: $waits")
  }

  @Test fun theMacLadderActivatesTheAppAndJoinsEverySpaceFirst() {
    val first = RaiseLadder.steps(Os.MAC, 0)
    assertTrue(RaiseStep.MAC_JOIN_SPACES in first && RaiseStep.MAC_ACTIVATE in first && RaiseStep.MAC_ORDER_FRONT in first)
    assertTrue(first.indexOf(RaiseStep.MAC_JOIN_SPACES) < first.indexOf(RaiseStep.MAC_ACTIVATE), "spaces are set before the app is activated, so activation lands on this Space")
    assertTrue(RaiseStep.MAC_ACTIVATE_WORKSPACE in RaiseLadder.steps(Os.MAC, 1))
  }

  @Test fun theWindowsLadderEscalatesFromAllowForegroundToAttachInputToAKeyNudge() {
    assertTrue(RaiseStep.WIN_ALLOW_AND_FOREGROUND in RaiseLadder.steps(Os.WINDOWS, 0))
    assertTrue(RaiseStep.WIN_ATTACH_INPUT in RaiseLadder.steps(Os.WINDOWS, 1))
    assertFalse(RaiseStep.WIN_INPUT_NUDGE in RaiseLadder.steps(Os.WINDOWS, 1))
    assertTrue(RaiseStep.WIN_INPUT_NUDGE in RaiseLadder.steps(Os.WINDOWS, 2))
  }

  @Test fun theX11LadderAsksTheWindowManagerFirstAndFallsBackToRaiseAndFocus() {
    val first = RaiseLadder.steps(Os.LINUX, 0)
    assertEquals(RaiseStep.X11_ACTIVATE_MESSAGE, first.first())
    assertTrue(RaiseStep.X11_RAISE_AND_FOCUS in first)
    assertTrue(RaiseStep.X11_RAISE_AND_FOCUS in RaiseLadder.steps(Os.LINUX, 1))
  }

  @Test fun noStepIsFromAnotherSystem() {
    val mac = RaiseLadder.steps(Os.MAC, 0) + RaiseLadder.steps(Os.MAC, 3)
    assertTrue(mac.none { it.name.startsWith("WIN_") || it.name.startsWith("X11_") })
    val win = (0..3).flatMap { RaiseLadder.steps(Os.WINDOWS, it) }
    assertTrue(win.none { it.name.startsWith("MAC_") || it.name.startsWith("X11_") })
    val lin = (0..3).flatMap { RaiseLadder.steps(Os.LINUX, it) }
    assertTrue(lin.none { it.name.startsWith("MAC_") || it.name.startsWith("WIN_") })
  }
}

class PanelRaiserTest {
  private class Rig(os: Os, private val focusAfterAttempts: Int?) {
    val ran = CopyOnWriteArrayList<RaiseStep>()
    val queue = ArrayDeque<Pair<Long, () -> Unit>>()
    val settled = mutableListOf<Pair<Int, Boolean>>()
    private var scheduled = 0
    private var focused = false
    val raiser = PanelRaiser(
      os,
      RaiseNative { step, _ -> ran += step; true },
      hasFocus = { focused },
      later = { ms, work -> scheduled++; queue.addLast(ms to work) },
      onSettled = { n, ok -> settled += n to ok },
    )

    /** Runs the next scheduled check; the system "answers" (focus arrives) once [focusAfterAttempts] attempts have run. */
    fun tick() {
      val (_, work) = queue.removeFirst()
      if (focusAfterAttempts != null && scheduled >= focusAfterAttempts) focused = true
      work()
    }
  }

  @Test fun thePanelThatTakesFocusAtOnceStopsAfterOneAttempt() {
    val r = Rig(Os.WINDOWS, 1)
    r.raiser.raise(fakeWindow())
    assertEquals(RaiseLadder.steps(Os.WINDOWS, 0), r.ran.toList(), "the first attempt runs at once, before any wait")
    assertEquals(70L, r.queue.first().first)
    r.tick()
    assertEquals(listOf(1 to true), r.settled)
    assertTrue(r.queue.isEmpty(), "no further attempts once focused")
  }

  @Test fun aPanelTheSystemRefusesGetsEveryStrongerAttemptThenSettlesUnfocused() {
    val r = Rig(Os.WINDOWS, null)
    r.raiser.raise(fakeWindow())
    repeat(4) { r.tick() }
    assertEquals(listOf(4 to false), r.settled)
    val expected = (0 until 4).flatMap { RaiseLadder.steps(Os.WINDOWS, it) }
    assertEquals(expected, r.ran.toList())
    assertTrue(r.queue.isEmpty())
  }

  @Test fun aLaterAttemptThatWinsStopsTheLadder() {
    val r = Rig(Os.LINUX, 3)
    r.raiser.raise(fakeWindow())
    repeat(3) { r.tick() }
    assertEquals(listOf(3 to true), r.settled)
  }

  @Test fun pressingTheShortcutAgainSupersedesTheOldSequence() {
    val r = Rig(Os.LINUX, null)
    val w = fakeWindow()
    r.raiser.raise(w)
    r.raiser.raise(w)   // second press: the first sequence's pending check must do nothing
    val first = r.queue.removeFirst()
    first.second()
    assertTrue(r.settled.isEmpty() && r.queue.size == 1, "the stale check neither settled nor scheduled more")
    r.tick()
    assertTrue(r.queue.size == 1, "the live sequence goes on to its next attempt")
  }

  @Test fun hidingThePanelCancelsTheSequence() {
    val r = Rig(Os.MAC, null)
    r.raiser.raise(fakeWindow())
    r.raiser.cancel()
    r.queue.removeFirst().second()
    assertTrue(r.queue.isEmpty() && r.settled.isEmpty())
  }

  @Test fun aStepThatThrowsDoesNotStopTheRest() {
    val ran = mutableListOf<RaiseStep>()
    val r = PanelRaiser(Os.MAC, RaiseNative { s, _ -> ran += s; if (s == RaiseStep.MAC_JOIN_SPACES) error("boom") else true }, { true }, { _, _ -> })
    r.raise(fakeWindow())
    assertEquals(RaiseLadder.steps(Os.MAC, 0), ran)
  }
}

class QuickKeyV2Test {
  @Test fun spaceTogglesOptionalSidePreviewWhenSelectedOrBlankAndOtherwiseTypes() {
    assertEquals(QuickKey.TOGGLE_PREVIEW, quickKeyFor(Key.Spacebar, true, false, false, Os.LINUX, queryBlank = true, previewOpen = false))
    assertEquals(QuickKey.TOGGLE_PREVIEW, quickKeyFor(Key.Spacebar, true, false, false, Os.MAC, queryBlank = false, previewOpen = true, rowSelected = true))
    assertEquals(QuickKey.TOGGLE_PREVIEW, quickKeyFor(Key.Spacebar, true, false, false, Os.MAC, queryBlank = false, previewOpen = false, rowSelected = true))
    assertNull(
      quickKeyFor(Key.Spacebar, true, false, false, Os.MAC, queryBlank = false, previewOpen = true, rowSelected = false),
      "typing spaces in a multi-word query while side preview is open must never hijack Spacebar",
    )
    assertNull(quickKeyFor(Key.Spacebar, true, false, false, Os.LINUX, queryBlank = false, rowSelected = false, previewOpen = false), "a space inside a typed query is a space")
    assertNull(quickKeyFor(Key.Spacebar, false, false, false, Os.LINUX, queryBlank = true), "key up does nothing")
  }

  @Test fun modifierCAndShiftCAndShiftTCopyFilePathAndText() {
    assertEquals(QuickKey.COPY, quickKeyFor(Key.C, true, ctrl = false, meta = true, os = Os.MAC, queryBlank = true))
    assertEquals(QuickKey.COPY, quickKeyFor(Key.C, true, ctrl = false, meta = true, os = Os.MAC, queryBlank = false, rowSelected = true))
    assertEquals(QuickKey.COPY_PATH, quickKeyFor(Key.C, true, ctrl = false, meta = true, shift = true, os = Os.MAC, queryBlank = false))
    assertEquals(QuickKey.COPY_PATH, quickKeyFor(Key.C, true, ctrl = true, meta = false, shift = true, os = Os.WINDOWS, queryBlank = false))
    assertEquals(QuickKey.COPY_TEXT, quickKeyFor(Key.T, true, ctrl = false, meta = true, shift = true, os = Os.MAC, queryBlank = false))
    assertEquals(QuickKey.COPY_TEXT, quickKeyFor(Key.T, true, ctrl = true, meta = false, shift = true, os = Os.LINUX, queryBlank = false))
    assertNull(quickKeyFor(Key.C, true, ctrl = false, meta = true, os = Os.MAC, queryBlank = false, rowSelected = false, previewOpen = true))
    assertNull(quickKeyFor(Key.C, true, ctrl = false, meta = false, os = Os.MAC, queryBlank = true))
  }

  @Test fun tabAndModifierPAndModifierYTogglePreviewAndShiftYOpensQuickLook() {
    assertEquals(QuickKey.TOGGLE_PREVIEW, quickKeyFor(Key.Tab, true, ctrl = false, meta = false, os = Os.MAC))
    assertEquals(QuickKey.TOGGLE_PREVIEW, quickKeyFor(Key.P, true, ctrl = false, meta = true, os = Os.MAC))
    assertEquals(QuickKey.TOGGLE_PREVIEW, quickKeyFor(Key.P, true, ctrl = true, meta = false, os = Os.WINDOWS))
    assertEquals(QuickKey.TOGGLE_PREVIEW, quickKeyFor(Key.Y, true, ctrl = true, meta = false, os = Os.LINUX))
    assertEquals(QuickKey.TOGGLE_PREVIEW, quickKeyFor(Key.Y, true, ctrl = false, meta = true, os = Os.MAC))
    assertEquals(QuickKey.FULL_PREVIEW, quickKeyFor(Key.Y, true, ctrl = false, meta = true, os = Os.MAC, shift = true))
    assertEquals(QuickKey.FULL_PREVIEW, quickKeyFor(Key.Y, true, ctrl = true, meta = false, os = Os.WINDOWS, shift = true))
    assertNull(quickKeyFor(Key.Y, true, ctrl = false, meta = false, os = Os.LINUX), "a plain y is typed")
    assertNull(quickKeyFor(Key.Y, true, ctrl = true, meta = false, os = Os.MAC), "Ctrl+Y is not the Mac's key")
  }

  @Test fun enterOpensDirectModifierEnterOpensFullSearchAndModifierRReveals() {
    assertEquals(QuickKey.OPEN, quickKeyFor(Key.Enter, true, false, false, Os.LINUX))
    assertEquals(QuickKey.OPEN_FULL_SEARCH, quickKeyFor(Key.Enter, true, true, false, Os.LINUX))
    assertEquals(QuickKey.OPEN_FULL_SEARCH, quickKeyFor(Key.Enter, true, false, true, Os.MAC))
    assertEquals(QuickKey.SHOW_IN_FOLDER, quickKeyFor(Key.R, true, true, false, Os.WINDOWS))
    assertEquals(QuickKey.SHOW_IN_FOLDER, quickKeyFor(Key.R, true, false, true, Os.MAC))
    assertNull(quickKeyFor(Key.R, true, false, false, Os.MAC), "a plain r is typed")
    assertEquals(QuickKey.CLOSE, quickKeyFor(Key.Escape, true, false, false, Os.LINUX))
  }
}

/** A search whose preview and system preview are fakes, so the panel's preview rules are tested without a screen. */
private class PreviewSearch(private val files: List<IndexedFile>, val full: FakeFull = FakeFull(true)) : QuickSearchApi {
  val lock = MutableStateFlow(false)
  val opened = mutableListOf<IndexedFile>()
  val shown = mutableListOf<IndexedFile>()
  val copied = mutableListOf<IndexedFile>()
  val copiedTexts = mutableListOf<String>()
  override val locked: StateFlow<Boolean> get() = lock
  override fun search(query: String): Flow<List<QuickHit>> = flow {
    emit(files.map { QuickHit(it, if (it.kind == FileKind.PDF) "Matched «invoice» total 420" else null) })
  }
  override fun open(file: IndexedFile) { opened += file }
  override fun showInFolder(file: IndexedFile) { shown += file }
  override fun copy(file: IndexedFile) { copied += file }
  override fun copyText(text: String): Boolean { copiedTexts += text; return true }
  override val preview: QuickPreviewApi = object : QuickPreviewApi {
    override suspend fun picture(file: IndexedFile, side: Int, blurred: Boolean): ImageBitmap? = null
    override suspend fun frame(file: IndexedFile, momentMs: Long, side: Int): ImageBitmap? = null
    override suspend fun lead(file: IndexedFile): String? = null
    override fun fileOf(file: IndexedFile): File = File("/tmp/${file.name}")
    override val full: FullPreview get() = this@PreviewSearch.full
  }
}

internal class FakeFull(override val available: Boolean) : FullPreview {
  val opened = mutableListOf<Pair<List<File>, Int>>()
  var closes = 0
  private val _open = MutableStateFlow(false)
  override val open: StateFlow<Boolean> get() = _open
  override fun show(files: List<File>, index: Int): Boolean { opened += files to index; _open.value = true; return true }
  override fun close() { closes++; _open.value = false }
}

class QuickPanelPreviewTest {
  private val files = listOf(
    fakeFile(1, "invoice-march.pdf", FileKind.PDF), fakeFile(2, "secret-selfie.jpg", FileKind.IMAGE), fakeFile(3, "holiday.jpg", FileKind.IMAGE),
  )

  private fun eventually(what: String, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + 3000
    while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(10) }
    throw AssertionError("timed out waiting for $what")
  }

  private fun rig(block: (QuickPanelState, PreviewSearch, IntArray) -> Unit) = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val api = PreviewSearch(files)
    val closed = intArrayOf(0)
    val st = QuickPanelState(api, scope, onClose = { closed[0]++ }, debounceMs = 10)
    try {
      eventually("recent") { st.hits.value.size == 3 }
      st.expand()
      block(st, api, closed)
    } finally { scope.cancel() }
  }

  @Test fun compactSummonActivatesEvenWithRecentFilesAndExpandsOnDownOrTyping() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val api = PreviewSearch(files)
    val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 10)
    try {
      eventually("recent loaded") { st.hits.value.size == 3 && st.answered.value == "" }
      // Even with 3 recent files loaded, State 1 compact summon pill MUST stay active until Down / typing / filter chip!
      assertTrue(st.isCompactNow, "State 1 compact summon pill must activate even when recent files exist")
      assertFalse(st.expanded.value)

      // First Down expands cleanly into Recent with row 0 selected (never skips past row 0)
      st.onKey(QuickKey.DOWN)
      assertFalse(st.isCompactNow)
      assertTrue(st.expanded.value)
      assertEquals(0, st.selected.value)

      // Next Down advances to row 1
      st.onKey(QuickKey.DOWN)
      assertEquals(1, st.selected.value)

      // Re-summon (reset) returns to State 1 compact pill even after recent reloads
      st.reset()
      eventually("recent reloaded") { st.hits.value.size == 3 && st.answered.value == "" }
      assertTrue(st.isCompactNow, "reset() must return to State 1 compact summon pill")

      // Clicking a filter chip or typing expands immediately
      st.toggleInlineFilter("ext:pdf")
      assertFalse(st.isCompactNow)
      assertTrue(st.expanded.value)
    } finally {
      scope.cancel()
    }
  }

  @Test fun compactModeBlocksInvisibleRowActionsAndEnterExpandsInsteadOfBlindOpening() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val api = PreviewSearch(files)
    var closed = 0
    val st = QuickPanelState(api, scope, onClose = { closed++ }, debounceMs = 10)
    try {
      eventually("recent loaded behind compact pill") { st.hits.value.size == 3 && st.answered.value == "" }
      assertTrue(st.isCompactNow)
      assertFalse(st.previewing.value, "preview pane defaults OFF on summon")

      // None of SHOW_IN_FOLDER, COPY, COPY_PATH, COPY_TEXT, FULL_PREVIEW, or TOGGLE_PREVIEW may fire on invisible rows!
      st.onKey(QuickKey.SHOW_IN_FOLDER)
      st.onKey(QuickKey.COPY)
      assertFalse(st.copyPath())
      assertFalse(st.copyText())
      assertFalse(st.fullPreview())
      st.onKey(QuickKey.TOGGLE_PREVIEW)
      assertTrue(api.opened.isEmpty(), "compact mode must never open invisible rows")
      assertTrue(api.shown.isEmpty(), "compact mode must never reveal invisible rows")
      assertTrue(api.copied.isEmpty(), "compact mode must never copy invisible rows")
      assertTrue(api.copiedTexts.isEmpty(), "compact mode must never copy invisible path or text")
      assertTrue(api.full.opened.isEmpty(), "compact mode must never Quick Look invisible rows")
      assertFalse(st.previewing.value, "TOGGLE_PREVIEW in compact mode must not open preview on unseen rows")
      assertEquals(0, closed)

      // First Enter in compact mode safely expands into Recent with row 0 highlighted instead of blindly opening!
      st.onKey(QuickKey.OPEN)
      assertFalse(st.isCompactNow)
      assertTrue(st.expanded.value)
      assertEquals(0, st.selected.value)
      assertTrue(api.opened.isEmpty(), "first Enter from compact pill must expand into Recent, not blindly open unseen row 0")
      assertEquals(0, closed)

      // Second Enter (now that row 0 IS visibly rendered!) opens row 0 cleanly
      st.onKey(QuickKey.OPEN)
      assertEquals(listOf("invoice-march.pdf"), api.opened.map { it.name })
      assertEquals(1, closed)
    } finally {
      scope.cancel()
    }
  }

  @Test fun stage1ToStage2RefiningStateFlipsTrueThenFalseCleanly() = runBlocking {
    val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
    val api = object : QuickSearchApi {
      override fun search(query: String): Flow<List<QuickHit>> = flow {
        if (query.isBlank()) { emit(emptyList()); return@flow }
        emit(listOf(QuickHit(files[0], null)))
        gate.await()
        emit(listOf(QuickHit(files[2], null), QuickHit(files[0], null)))
      }
      override fun open(file: IndexedFile) {}
      override fun showInFolder(file: IndexedFile) {}
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 10)
    try {
      assertFalse(st.refining.value)
      st.setQuery("beach")
      eventually("stage 1 arrived with refining=true") { st.answered.value == "beach" && st.hits.value.size == 1 && st.refining.value }
      assertTrue(st.refining.value, "refining must be true between Stage 1 words and Stage 2 meaning")
      gate.complete(Unit)
      eventually("stage 2 finished with refining=false") { st.hits.value.size == 2 && !st.refining.value }
      assertFalse(st.refining.value, "refining must flip false once Stage 2 finishes")
    } finally {
      scope.cancel()
    }
  }

  @Test fun togglingPreviewQuickLookOrRepeatingSameQueryNeverReRunsSearch() = runBlocking {
    val searchCalls = java.util.concurrent.atomic.AtomicInteger(0)
    val full = FakeFull(true)
    val api = object : QuickSearchApi {
      override fun search(query: String): Flow<List<QuickHit>> = flow {
        if (query.isNotBlank()) searchCalls.incrementAndGet()
        emit(files.map { QuickHit(it, null) })
      }
      override fun open(file: IndexedFile) {}
      override fun showInFolder(file: IndexedFile) {}
      override val preview: QuickPreviewApi = object : QuickPreviewApi by QuickPreviewApi.None {
        override val full: FullPreview get() = full
      }
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 10)
    try {
      st.setQuery("invoice")
      eventually("invoice answered") { st.answered.value == "invoice" && st.hits.value.size == 3 }
      assertEquals(1, searchCalls.get())

      // Select row 1, toggle preview ON/OFF, trigger Quick Look, and re-set identical query string -> ZERO extra search calls!
      st.onKey(QuickKey.DOWN)
      assertEquals(1, st.selected.value)
      st.onKey(QuickKey.TOGGLE_PREVIEW)
      assertTrue(st.previewing.value)
      assertTrue(st.fullPreview())
      st.onKey(QuickKey.TOGGLE_PREVIEW)
      assertFalse(st.previewing.value)
      st.setQuery("invoice")
      Thread.sleep(60)
      assertEquals(1, searchCalls.get(), "toggling preview, Quick Look, or repeating the same query must never re-run Stage 1 -> Stage 2")
      assertEquals(1, st.selected.value, "repeating identical query string must preserve current row selection")
      assertTrue(st.userSelectedRow.value)
    } finally {
      scope.cancel()
    }
  }

  @Test fun openFullSearchOnAlreadyLoadedQueryPreservesResultsAndBackgroundRefreshSkipsSelectedOrScrolledSearch() {
    val dataDir = Files.createTempDirectory("trawl-same-query").toFile()
    val docsDir = Files.createTempDirectory("trawl-same-query-docs").toFile()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val doc = File(docsDir, "water-pump-quote.txt").apply { writeText("borehole water pump repair quote") }
    val c = trawl.desktop.AppController(
      dataDir,
      trawl.desktop.Platform.UserFolders(docsDir, docsDir, docsDir),
      logSink = {},
      scope = scope,
    )
    val shell = Shell(c, dataDir, CoroutineScope(SupervisorJob() + Dispatchers.Default), trayAvailable = true, nativeHotkey = null)
    try {
      c.skipFirstRun()
      c.closeQuickTour(dontShowAgain = true)
      c.addFolder(docsDir)
      eventually("indexed doc") { c.index.value.total >= 1 }
      c.setQuery("water pump")
      eventually("main results loaded") { c.results.value.query == "water pump" && c.results.value.rows.isNotEmpty() }
      val beforeResults = c.results.value

      // Re-invoking Shell.openFullSearch with the exact already-open query must be a no-op on results (zero reset / zero Stage 1 -> 2 flash!)
      shell.openFullSearch("  water pump  ")
      Thread.sleep(150)
      assertTrue(c.results.value === beforeResults, "openFullSearch on an already-open query must keep exact existing ResultsUi intact")

      // Verify background generation refresh guard skips when user selected/previewed or scrolled an open search
      val activeSearch = beforeResults.copy(browse = false)
      assertTrue(
        trawl.desktop.AppController.shouldSkipBackgroundQueryRefresh(again = true, current = activeSearch, selectedId = doc.name.hashCode().toLong(), scrollIndex = 0, scrollOffset = 0),
        "must skip background refresh when a result is selected/previewed",
      )
      assertTrue(
        trawl.desktop.AppController.shouldSkipBackgroundQueryRefresh(again = true, current = activeSearch, selectedId = null, scrollIndex = 2, scrollOffset = 0),
        "must skip background refresh when scrolled down",
      )
      assertFalse(
        trawl.desktop.AppController.shouldSkipBackgroundQueryRefresh(again = true, current = activeSearch, selectedId = null, scrollIndex = 0, scrollOffset = 0),
        "may refresh calmly when at top with nothing selected",
      )
      assertFalse(
        trawl.desktop.AppController.shouldSkipBackgroundQueryRefresh(again = false, current = activeSearch, selectedId = 1L, scrollIndex = 5, scrollOffset = 10),
        "explicit new query/filter/sort must never be skipped",
      )
    } finally {
      runCatching { shell.close() }
      runCatching { c.close() }
      scope.cancel()
      dataDir.deleteRecursively()
      docsDir.deleteRecursively()
    }
  }

  @Test fun thePreviewDefaultsOffTogglesOnAndOffAndFollowsSelection() = rig { st, _, _ ->
    assertFalse(st.previewing.value, "Optional side preview defaults OFF so the 720 dp list breathes")
    st.onKey(QuickKey.TOGGLE_PREVIEW)
    assertTrue(st.previewing.value)
    st.onKey(QuickKey.DOWN)
    assertTrue(st.previewing.value, "stepping to the next file keeps the side preview open")
    assertEquals("secret-selfie.jpg", st.current?.file?.name)
    st.onKey(QuickKey.TOGGLE_PREVIEW)
    assertFalse(st.previewing.value)
  }

  @Test fun copyCopiesSelectedFilePathAndTextWhileBlockingHiddenFiles() = rig { st, api, closed ->
    val hides = { f: IndexedFile -> f.name == "secret-selfie.jpg" }
    // Row 0 is invoice-march.pdf (not hidden, has snippet)
    assertTrue(st.copyPath(hides))
    assertTrue(st.copyText(hides = hides))
    assertEquals(listOf("/tmp/invoice-march.pdf", "Matched invoice total 420"), api.copiedTexts.map { it.replace('\\', '/') })

    // Row 1 is secret-selfie.jpg (hidden): copyPath, copyText, and copy MUST all refuse!
    st.onKey(QuickKey.DOWN)
    assertFalse(st.copyPath(hides), "hidden file path must never be copied")
    assertFalse(st.copyText(explicitText = "secret", hides = hides), "hidden file text must never be copied")
    st.copy(hides)
    assertTrue(api.copied.isEmpty(), "hidden file must never be copied")

    // Row 2 is holiday.jpg (not hidden): copy works without closing panel
    st.onKey(QuickKey.DOWN)
    st.copy(hides)
    assertEquals(listOf("holiday.jpg"), api.copied.map { it.name })
    assertEquals(0, closed[0], "copying leaves the panel open")
    assertTrue(st.copiedTick.value >= 1)
  }

  @Test fun inlineFilterTokenHelperTogglesCleanlyWhilePreservingSearchTerms() {
    assertEquals("invoice ext:pdf", QuickPanelState.applyInlineFilterToken("invoice", "ext:pdf"))
    assertEquals("invoice", QuickPanelState.applyInlineFilterToken("invoice ext:pdf", "ext:pdf"))
    assertEquals("invoice type:photo", QuickPanelState.applyInlineFilterToken("invoice ext:pdf", "type:photo"))
    assertEquals("invoice type:photo last 7 days", QuickPanelState.applyInlineFilterToken("invoice type:photo", "last 7 days"))
    assertEquals("invoice", QuickPanelState.applyInlineFilterToken("invoice type:photo last 7 days", "all"))
    assertTrue(QuickPanelState.hasInlineFilterToken("invoice ext:pdf", "ext:pdf"))
    assertTrue(QuickPanelState.hasInlineFilterToken("invoice last 7 days", "last 7 days"))
    assertFalse(QuickPanelState.hasInlineFilterToken("invoice ext:pdf", "all"))
  }

  @Test fun escClosesSidePreviewFirstThenDismissesPanel() = rig { st, _, closed ->
    assertFalse(st.previewing.value)
    st.onKey(QuickKey.TOGGLE_PREVIEW)
    assertTrue(st.previewing.value)
    st.onKey(QuickKey.CLOSE)
    assertFalse(st.previewing.value, "1st Esc closes ONLY the side preview pane")
    assertEquals(0, closed[0])
    st.onKey(QuickKey.CLOSE)
    assertEquals(1, closed[0], "2nd Esc dismisses Quick Search")
  }

  @Test fun escClosesTheSystemPreviewBeforeEverythingElse() = rig { st, api, closed ->
    st.onKey(QuickKey.TOGGLE_PREVIEW)
    assertTrue(st.fullPreview())
    st.onKey(QuickKey.CLOSE)
    assertEquals(1, api.full.closes)
    assertTrue(st.previewing.value, "the in-panel preview was not touched by that Esc")
    assertEquals(0, closed[0])
    st.onKey(QuickKey.CLOSE)
    assertFalse(st.previewing.value)
    assertEquals(0, closed[0])
    st.onKey(QuickKey.CLOSE)
    assertEquals(1, closed[0])
  }

  @Test fun enterOpensAndClosesTheWholePanel() = rig { st, _, closed ->
    st.onKey(QuickKey.TOGGLE_PREVIEW)
    st.onKey(QuickKey.OPEN)
    assertEquals(1, closed[0])
    assertFalse(st.previewing.value)
  }

  @Test fun lockingClosesThePreviewAndTheSystemPreview() = rig { st, api, _ ->
    st.onKey(QuickKey.TOGGLE_PREVIEW)
    assertTrue(st.previewing.value)
    st.fullPreview()
    api.lock.value = true
    eventually("preview closed by the lock") { !st.previewing.value }
    eventually("system preview closed by the lock") { api.full.closes >= 1 }
    st.onKey(QuickKey.TOGGLE_PREVIEW)
    assertFalse(st.previewing.value, "nothing opens while locked")
  }

  @Test fun theSystemPreviewNeverGetsAHiddenFileAndStepsThroughTheRest() = rig { st, api, _ ->
    val hides = { f: IndexedFile -> f.name == "secret-selfie.jpg" }
    assertTrue(st.fullPreview(hides))
    val (shown, at) = api.full.opened.single()
    assertEquals(listOf("invoice-march.pdf", "holiday.jpg"), shown.map { it.name })
    assertEquals(0, at)
    api.full.close()
    st.onKey(QuickKey.DOWN)   // now on the hidden one
    assertFalse(st.fullPreview(hides), "the selected file is hidden: nothing is handed to the system")
    assertEquals(1, api.full.opened.size)
    st.onKey(QuickKey.DOWN)
    assertTrue(st.fullPreview(hides))
    assertEquals(1, api.full.opened.last().second, "the index follows the file after the hidden one was dropped")
  }

  @Test fun noSystemPreviewMeansFullPreviewDoesNothing() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val api = PreviewSearch(files, FakeFull(false))
    val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 10)
    try { eventually("recent") { st.hits.value.size == 3 }; st.expand(); assertFalse(st.fullPreview()); assertTrue(api.full.opened.isEmpty()) } finally { scope.cancel() }
  }

  @Test fun hidingThePanelDismissesBothPreviewsAndResetReturnsToCompactWithPreviewOff() = rig { st, api, _ ->
    st.onKey(QuickKey.TOGGLE_PREVIEW)
    assertTrue(st.previewing.value)
    st.fullPreview()
    st.dismissPreviews()
    st.reset()
    assertFalse(st.previewing.value, "re-opening after hide must start with preview OFF")
    assertTrue(st.isCompactNow, "re-opening after hide must start centered in State 1 compact mode")
    assertFalse(st.refining.value)
    assertTrue(api.full.closes >= 1)
  }

  @Test fun persistentSplitPreviewStaysOpenAcrossArrowsAndUpClampsAtRowZero() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val api = PreviewSearch(files)
    val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 10, onOpenFullSearch = {})
    try {
      eventually("recent") { st.hits.value.size == 3 }
      st.setQuery("i")
      eventually("answered") { st.answered.value == "i" }
      assertFalse(st.previewing.value, "preview defaults OFF until toggled")
      st.onKey(QuickKey.DOWN)
      assertTrue(st.userSelectedRow.value)
      assertEquals(0, st.selected.value)

      // Toggle preview ON, press UP at row 0 -> preview & selection stay active!
      st.onKey(QuickKey.TOGGLE_PREVIEW)
      assertTrue(st.previewing.value)
      st.onKey(QuickKey.UP)
      assertTrue(st.previewing.value, "UP at row 0 must keep preview open")
      assertEquals(0, st.selected.value)

      st.onKey(QuickKey.DOWN)
      assertEquals(1, st.selected.value)
      assertTrue(st.previewing.value)
      st.onKey(QuickKey.LAST)
      assertEquals(2, st.selected.value)
      assertTrue(st.previewing.value)
      st.onKey(QuickKey.FIRST)
      assertEquals(0, st.selected.value)
      assertTrue(st.previewing.value)

      // Space / Tab / Cmd+Y toggles preview off cleanly.
      st.onKey(QuickKey.TOGGLE_PREVIEW)
      assertFalse(st.previewing.value)
    } finally {
      scope.cancel()
    }
  }
}

class FullPreviewTest {
  private fun tmpFile(name: String): File = Files.createTempDirectory("trawl-ql").toFile().resolve(name).also { it.writeText("x") }

  @Test fun theCommandLineKeepsOnlyRealFilesAndRemapsTheIndex() {
    val a = tmpFile("a.txt"); val b = File("/nonexistent/b.txt"); val c = tmpFile("c.txt")
    val args = QuickLookArgs.build(listOf(a, b, c), 2)!!
    assertEquals(listOf("show", "1", a.absolutePath, c.absolutePath), args)
    assertNull(QuickLookArgs.build(listOf(b), 0))
    assertEquals("0", QuickLookArgs.build(listOf(a, c), 7)!![1], "an index that pointed nowhere starts at the first file")
  }

  @Test fun theCommandLineIsCapped() {
    val f = tmpFile("x.txt")
    val args = QuickLookArgs.build(List(100) { f }, 0)!!
    assertEquals(QuickLookArgs.MAX_FILES + 2, args.size)
  }

  private class Proc(private val lines: java.util.concurrent.LinkedBlockingQueue<String?>) : QuickLookProcess {
    @Volatile var inputClosed = false
    @Volatile var destroyed = false
    override fun readLine(): String? = lines.take()
    override fun closeInput() { inputClosed = true; lines.put("closed") }
    override fun destroy() { destroyed = true }
  }

  @Test fun theFacilityIsOpenFromShowUntilTheHelperSaysClosed() {
    val q = java.util.concurrent.LinkedBlockingQueue<String?>()
    val seen = mutableListOf<List<String>>()
    val ql = QuickLookMac(prepare = { listOf("/helper") }, start = { cmd -> seen += cmd; Proc(q) })
    val f = tmpFile("a.txt")
    assertFalse(ql.open.value)
    assertTrue(ql.show(listOf(f), 0))
    assertEquals(listOf("/helper", "show", "0", f.absolutePath), seen.single())
    assertTrue(ql.open.value)
    q.put("shown")
    Thread.sleep(50)
    assertTrue(ql.open.value)
    q.put("closed")
    val end = System.currentTimeMillis() + 3000
    while (ql.open.value && System.currentTimeMillis() < end) Thread.sleep(10)
    assertFalse(ql.open.value)
  }

  @Test fun closeClosesTheHelpersInput() {
    val q = java.util.concurrent.LinkedBlockingQueue<String?>()
    val p = Proc(q)
    val ql = QuickLookMac(prepare = { listOf("/helper") }, start = { p })
    ql.show(listOf(tmpFile("a.txt")), 0)
    ql.close()
    assertTrue(p.inputClosed)
    val end = System.currentTimeMillis() + 3000
    while (ql.open.value && System.currentTimeMillis() < end) Thread.sleep(10)
    assertFalse(ql.open.value)
  }

  @Test fun anErrorLineEndsIt() {
    val q = java.util.concurrent.LinkedBlockingQueue<String?>()
    val ql = QuickLookMac(prepare = { listOf("/helper") }, start = { Proc(q) })
    ql.show(listOf(tmpFile("a.txt")), 0)
    q.put("error:nopanel")
    val end = System.currentTimeMillis() + 3000
    while (ql.open.value && System.currentTimeMillis() < end) Thread.sleep(10)
    assertFalse(ql.open.value)
  }

  @Test fun showingNothingStartsNothing() {
    var started = 0
    val ql = QuickLookMac(prepare = { listOf("/helper") }, start = { started++; Proc(java.util.concurrent.LinkedBlockingQueue()) })
    assertFalse(ql.show(listOf(File("/nonexistent/z")), 0))
    assertEquals(0, started)
    assertFalse(ql.open.value)
  }

  @Test fun aHelperThatCannotStartIsAFalseNotACrash() {
    val ql = QuickLookMac(prepare = { listOf("/helper") }, start = { error("no such program") })
    assertFalse(ql.show(listOf(tmpFile("a.txt")), 0))
    assertFalse(ql.open.value)
  }

  @Test fun onlyAMacWithTheHelperGetsAFacility() {
    assertFalse(QuickLookMac.forOs(Os.LINUX, hasResource = { true }).available)
    assertFalse(QuickLookMac.forOs(Os.WINDOWS, hasResource = { true }).available)
    assertFalse(QuickLookMac.forOs(Os.MAC, hasResource = { false }).available, "a Mac build made without the helper offers none")
    assertTrue(QuickLookMac.forOs(Os.MAC, hasResource = { true }).available)
  }
}

class PreviewPlayerTest {
  private class FakeOut : PcmOut {
    val written = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var closed = false
    @Volatile var finished = false
    override fun write(bytes: ByteArray, length: Int) { written.addAndGet(length) }
    override fun playedMs(): Long = written.get() / 32L   // 16 kHz s16 mono = 32 bytes per ms
    override fun finish() { finished = true }
    override fun close() { closed = true }
  }

  private class FakeDecoder(val chunks: Int, val block: java.util.concurrent.CountDownLatch? = null, val fail: Boolean = false) : MediaDecoder {
    @Volatile var closed = false
    var startedAt = -1L
    override val name = "fake"
    override fun probe(file: File) = MediaInfo(1000, false, true)
    override fun frame(file: File, timeMs: Long, maxSide: Int): ByteArray? = null
    override fun audio(file: File, startMs: Long, spanMs: Long, sink: (ByteArray, Int) -> Unit) {
      startedAt = startMs
      if (fail) error("cannot decode")
      repeat(chunks) { sink(ByteArray(3200), 3200); if (it == 0) block?.await() }
    }
    override fun close() { closed = true }
  }

  private fun waitFor(p: PreviewPlayer, what: String, cond: (PlayState) -> Boolean) {
    val end = System.currentTimeMillis() + 3000
    while (System.currentTimeMillis() < end) { if (cond(p.state.value)) return; Thread.sleep(10) }
    throw AssertionError("timed out waiting for $what; state=${p.state.value}")
  }

  @Test fun aClipPlaysFromTheMomentAndEndsDone() {
    val out = FakeOut(); val dec = FakeDecoder(5)
    val p = PreviewPlayer({ dec }, { out })
    assertEquals(PlayState.Idle, p.state.value)
    p.play(File("/tmp/a.mp3"), 83_000)
    waitFor(p, "done") { it is PlayState.Done }
    assertEquals(83_000, dec.startedAt)
    assertEquals(3200 * 5, out.written.get())
    assertTrue(out.finished && out.closed && dec.closed, "the output drained and both were closed")
  }

  @Test fun stoppingEndsTheClipAndClosesBoth() {
    val gate = java.util.concurrent.CountDownLatch(1)
    val out = FakeOut(); val dec = FakeDecoder(5, block = gate)
    val p = PreviewPlayer({ dec }, { out })
    p.play(File("/tmp/a.mp3"), 0)
    waitFor(p, "playing") { it is PlayState.Playing }
    p.stop()
    assertEquals(PlayState.Idle, p.state.value)
    gate.countDown()
    val end = System.currentTimeMillis() + 3000
    while (!(out.closed && dec.closed) && System.currentTimeMillis() < end) Thread.sleep(10)
    assertTrue(out.closed && dec.closed)
    assertEquals(PlayState.Idle, p.state.value, "a stopped clip does not report Done afterwards")
  }

  @Test fun noDecoderOrNoSoundOutputIsFailedNotACrash() {
    val a = PreviewPlayer({ null }, { FakeOut() })
    a.play(File("/tmp/a.mp3"), 0); waitFor(a, "failed") { it is PlayState.Failed }
    val b = PreviewPlayer({ FakeDecoder(1) }, { null })
    b.play(File("/tmp/a.mp3"), 0); waitFor(b, "failed") { it is PlayState.Failed }
    val c = PreviewPlayer({ FakeDecoder(1, fail = true) }, { FakeOut() })
    c.play(File("/tmp/a.mp3"), 0); waitFor(c, "failed") { it is PlayState.Failed }
  }

  @Test fun aFileWithNoSoundIsFailed() {
    val p = PreviewPlayer({ FakeDecoder(0) }, { FakeOut() })
    p.play(File("/tmp/silent.mp4"), 0)
    waitFor(p, "failed") { it is PlayState.Failed }
  }

  @Test fun startingAnotherClipEndsTheFirstAndOnlyTheLiveOneReports() {
    val gate = java.util.concurrent.CountDownLatch(1)
    val out1 = FakeOut(); val dec1 = FakeDecoder(5, block = gate)
    val out2 = FakeOut(); val dec2 = FakeDecoder(2)
    val decs = ArrayDeque(listOf(dec1, dec2)); val outs = ArrayDeque(listOf(out1, out2))
    val p = PreviewPlayer({ decs.removeFirst() }, { outs.removeFirst() })
    p.play(File("/tmp/a.mp3"), 0)
    waitFor(p, "first playing") { it is PlayState.Playing }
    p.play(File("/tmp/b.mp3"), 5_000)
    waitFor(p, "second done") { it is PlayState.Done }
    gate.countDown()
    Thread.sleep(100)
    assertEquals(PlayState.Done, p.state.value)
    assertTrue(out1.closed && dec1.closed)
    assertEquals(5_000, dec2.startedAt)
  }

  @Test fun matchPlayStartAppliesPreRollAndClampsAtZero() {
    assertEquals(8_500L, PreviewPlayer.matchPlayStartMs(10_000L))
    assertEquals(81_500L, PreviewPlayer.matchPlayStartMs(83_000L))
    assertEquals(0L, PreviewPlayer.matchPlayStartMs(1_500L))
    assertEquals(0L, PreviewPlayer.matchPlayStartMs(800L))
    assertEquals(0L, PreviewPlayer.matchPlayStartMs(0L))
  }

  @Test fun stopDuringLoadingPreventsBackgroundPlaybackAndClosesResources() {
    val decEntering = java.util.concurrent.CountDownLatch(1)
    val releaseDec = java.util.concurrent.CountDownLatch(1)
    val out = FakeOut()
    val dec = FakeDecoder(5)
    val p = PreviewPlayer(
      decoder = {
        decEntering.countDown()
        val deadline = System.currentTimeMillis() + 2_000
        while (releaseDec.count > 0 && System.currentTimeMillis() < deadline) {
          try { releaseDec.await(50, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        }
        dec
      },
      output = { out },
    )
    p.play(File("/tmp/video.mp4"), 10_000)
    assertTrue(decEntering.await(2, java.util.concurrent.TimeUnit.SECONDS))
    assertEquals(PlayState.Loading, p.state.value)

    // User presses Esc while decoder is still opening.
    p.stop()
    assertEquals(PlayState.Idle, p.state.value)
    releaseDec.countDown()

    val end = System.currentTimeMillis() + 2_000
    while (!dec.closed && System.currentTimeMillis() < end) Thread.sleep(10)
    assertTrue(dec.closed, "decoder opened after stop() must be closed immediately")
    assertEquals(0, out.written.get(), "stopped clip must never write PCM audio in the background")
    assertEquals(PlayState.Idle, p.state.value)
  }

  @Test fun quickPanelDismissEscSpaceSelectionChangeAndLockAllStopPlaybackImmediately() {
    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
    try {
      var gate = java.util.concurrent.CountDownLatch(1)
      var activeDec: FakeDecoder? = null
      var activeOut: FakeOut? = null
      val player = PreviewPlayer(
        decoder = { FakeDecoder(10, block = gate).also { activeDec = it } },
        output = { FakeOut().also { activeOut = it } },
      )
      val f1 = com.craneai.findr.core.IndexedFile(id = 1L, uri = "file:///tmp/a.mp4", name = "a.mp4", relativePath = "tmp", kind = FileKind.VIDEO, mimeType = "video/mp4", sizeBytes = 1000L, modifiedMillis = 1000L, durationMs = 20_000L)
      val f2 = com.craneai.findr.core.IndexedFile(id = 2L, uri = "file:///tmp/b.mp4", name = "b.mp4", relativePath = "tmp", kind = FileKind.VIDEO, mimeType = "video/mp4", sizeBytes = 1000L, modifiedMillis = 1000L, durationMs = 20_000L)
      val locked = kotlinx.coroutines.flow.MutableStateFlow(false)
      val api = object : QuickSearchApi {
        override val locked = locked
        override val preview = object : QuickPreviewApi {
          override val player = player
          override suspend fun picture(file: com.craneai.findr.core.IndexedFile, side: Int, blurred: Boolean) = null
          override suspend fun frame(file: com.craneai.findr.core.IndexedFile, momentMs: Long, side: Int) = null
          override suspend fun lead(file: com.craneai.findr.core.IndexedFile) = null
        }
        override fun search(query: String) = kotlinx.coroutines.flow.flowOf(listOf(QuickHit(f1, null), QuickHit(f2, null)))
        override fun open(file: com.craneai.findr.core.IndexedFile) {}
        override fun showInFolder(file: com.craneai.findr.core.IndexedFile) {}
      }
      var closedCalls = 0
      val state = QuickPanelState(api, scope, onClose = { closedCalls++ }, debounceMs = 0L)
      state.reset()
      val waitHits = System.currentTimeMillis() + 2_000
      while (state.hits.value.size < 2 && System.currentTimeMillis() < waitHits) Thread.sleep(10)
      assertEquals(2, state.hits.value.size)
      state.expand()

      fun startPlaying() {
        gate = java.util.concurrent.CountDownLatch(1)
        player.play(File("/tmp/a.mp4"), 0)
        waitFor(player, "playing") { it is PlayState.Playing }
      }
      fun assertStopped(label: String) {
        assertEquals(PlayState.Idle, player.state.value, "$label must reset PlayState to Idle immediately")
        gate.countDown()
        val end = System.currentTimeMillis() + 2_000
        while ((activeDec?.closed != true || activeOut?.closed != true) && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue(activeDec?.closed == true && activeOut?.closed == true, "$label must close decoder & audio line")
      }

      // 1. Space opens preview -> Play -> 1st Esc stops audio & closes preview -> 2nd Esc dismisses Quick Panel!
      assertFalse(state.previewing.value)
      state.onKey(QuickKey.TOGGLE_PREVIEW)
      assertTrue(state.previewing.value)
      startPlaying()
      state.onKey(QuickKey.CLOSE)
      assertFalse(state.previewing.value)
      assertEquals(0, closedCalls, "First Esc while previewing closes preview only")
      assertStopped("Esc closing Quick Preview")
      state.onKey(QuickKey.CLOSE)
      assertEquals(1, closedCalls, "Second Esc MUST dismiss Quick Panel immediately")

      // 2. Toggle preview off -> stops audio
      state.onKey(QuickKey.TOGGLE_PREVIEW)
      assertTrue(state.previewing.value)
      startPlaying()
      state.onKey(QuickKey.TOGGLE_PREVIEW)
      assertFalse(state.previewing.value)
      assertStopped("Toggling Quick Preview off")

      // 3. Switching selected file via DOWN -> stops audio
      state.expand()
      state.onKey(QuickKey.TOGGLE_PREVIEW)
      assertTrue(state.previewing.value)
      startPlaying()
      state.onKey(QuickKey.DOWN)
      assertEquals(1, state.selected.value)
      assertStopped("DOWN switching selected file")

      // 4. dismissPreviews() (panel hidden / focus lost) -> stops audio even without UI recomposition
      startPlaying()
      state.dismissPreviews()
      assertFalse(state.previewing.value)
      assertStopped("dismissPreviews() on panel hide")

      // 5. Locking app -> stops audio immediately
      state.onKey(QuickKey.TOGGLE_PREVIEW)
      startPlaying()
      locked.value = true
      assertStopped("App lock while previewing")
    } finally {
      scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
  }
}

class QuickPreviewLogicTest {
  @Test fun theShapeFollowsTheKindAndTheBlur() {
    assertEquals(PreviewShape.PICTURE, PreviewShape.of(FileKind.IMAGE, false))
    assertEquals(PreviewShape.PICTURE, PreviewShape.of(FileKind.SCREENSHOT, false))
    assertEquals(PreviewShape.HIDDEN_PICTURE, PreviewShape.of(FileKind.IMAGE, true))
    assertEquals(PreviewShape.VIDEO, PreviewShape.of(FileKind.VIDEO, false))
    assertEquals(PreviewShape.AUDIO, PreviewShape.of(FileKind.AUDIO, false))
    assertEquals(PreviewShape.DOCUMENT, PreviewShape.of(FileKind.PDF, false))
    assertEquals(PreviewShape.DOCUMENT, PreviewShape.of(FileKind.DOCUMENT, false))
  }

  @Test fun theQuerysWordsAreMarkedWhateverTheirCase() {
    val marked = highlightTerms("The Invoice for March: invoice total", "invoice march", SpanStyle())
    assertEquals("The Invoice for March: invoice total", marked.text)
    assertEquals(listOf("Invoice", "March", "invoice"), marked.spanStyles.map { marked.text.substring(it.start, it.end) })
  }

  @Test fun noWordsMeansNoMarks() {
    assertTrue(highlightTerms("anything", "", SpanStyle()).spanStyles.isEmpty())
    assertTrue(highlightTerms("anything", "a", SpanStyle()).spanStyles.isEmpty(), "one-letter words mark everything and help nobody")
  }

  @Test fun punctuationInTheQueryIsNotARegexSurprise() {
    val m = highlightTerms("a (b) [c] d+e", "(b) d+e", SpanStyle())
    assertEquals(listOf("(b)", "d+e"), m.spanStyles.map { m.text.substring(it.start, it.end) })
  }
}
