package trawl.desktop.shell

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import trawl.desktop.runComposeUiTest
import com.craneai.findr.core.FileKind
import java.util.Locale
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import trawl.desktop.Os
import trawl.desktop.Strings
import trawl.desktop.ui.A11yIconButton
import trawl.desktop.ui.Icons
import trawl.desktop.ui.SunlightTheme
import trawl.desktop.ui.quick.QuickPanel

/**
 * The accessibility checks for the quick panel (audit rows H2 and H4), through Compose's own semantics tree: the same tree the platform
 * accessibility bridges (Java Access Bridge on Windows, NSAccessibility on macOS) are fed from. They check names, roles, focus and keys; they
 * do not replace a pass with a real screen reader, which the write-up says plainly.
 */
@OptIn(ExperimentalTestApi::class)
class QuickPanelSemanticsTest {
  @BeforeTest fun english() = Strings.use(Locale.ENGLISH)

  private val files = listOf(
    fakeFile(1, "invoice-march.pdf", FileKind.PDF),
    fakeFile(2, "invoice-april.pdf", FileKind.PDF),
    fakeFile(3, "holiday.jpg", FileKind.IMAGE),
  )

  private class Rig(val api: FakeSearch, val state: QuickPanelState, val closed: IntArray, val scope: CoroutineScope)

  private fun rig(files: List<com.craneai.findr.core.IndexedFile>): Rig {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val api = FakeSearch(files)
    val closed = IntArray(1)
    return Rig(api, QuickPanelState(api, scope, onClose = { closed[0]++ }, debounceMs = 30), closed, scope)
  }

  @Composable
  private fun Panel(r: Rig, os: Os, shortcut: String? = "Ctrl+Alt+Space") = SunlightTheme { QuickPanel(r.state, os, shortcut) }

  private val field = "Search your files"

  @Test fun theSearchBoxHasAName() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.WINDOWS) }
      onNodeWithContentDescription(field).assertExists()
    } finally { r.scope.cancel() }
  }

  @Test fun typingSearchesAndEveryRowIsNamedAndClickable() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.WINDOWS) }
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 3 }
      waitForIdle()
      onNodeWithContentDescription(field).performTextInput("invoice")
      waitUntil(timeoutMillis = 3000) { r.state.answered.value == "invoice" }
      waitForIdle()
      val rows = onAllRows()
      assertEquals(2, rows.size)
      for (node in rows) {
        val label = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
        assertTrue(label != null && label.startsWith("invoice-"), "a row reads its file name: $label")
        assertTrue(label!!.replace('\\', '/').contains("/tmp"), "a row says the real folder the file is in: $label")
      }
    } finally { r.scope.cancel() }
  }

  private fun androidx.compose.ui.test.ComposeUiTest.onAllRows() =
    onAllNodes(hasClickAction() and hasContentDescription("invoice-", substring = true)).fetchSemanticsNodes()
      .filter { n -> n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty().startsWith("invoice-") }   // not each row's "Preview invoice-…" button

  @Test fun everyClickableThingHasANameAndCanTakeFocus() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.WINDOWS) }
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 3 }
      onNodeWithContentDescription(field).performTextInput("a")   // makes the Clear button appear
      waitForIdle()
      val clickables = onAllNodes(hasClickAction()).fetchSemanticsNodes()
      assertTrue(clickables.size >= 2, "the clear button and the rows")
      for (n in clickables) {
        val label = n.config.getOrNull(SemanticsProperties.ContentDescription)
        assertTrue(!label.isNullOrEmpty(), "a clickable without a name: ${n.config}")
        assertTrue(n.config.contains(SemanticsProperties.Focused), "not focusable (so no Tab, no focus ring): $label")
      }
    } finally { r.scope.cancel() }
  }

  @Test fun theClearButtonIsNamedAndClears() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.WINDOWS) }
      onNodeWithContentDescription("Clear the search").assertDoesNotExist()
      onNodeWithContentDescription(field).performTextInput("holiday")
      waitForIdle()
      onNodeWithContentDescription("Clear the search").assertHasClickAction().performClick()
      waitForIdle()
      assertEquals("", r.state.query.value)
    } finally { r.scope.cancel() }
  }

  @Test fun compactSummonHidesRowsUntilDownExpandsIntoRecent() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.MAC, shortcut = "Command+Space") }
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 3 && r.state.answered.value == "" }
      waitForIdle()
      // Even with 3 recent files loaded, State 1 compact pill renders ZERO result rows until expanded!
      assertTrue(r.state.isCompactNow)
      assertEquals(0, onAllRows().size, "State 1 compact summon pill must not render rows before Down or typing")

      val box = onNodeWithContentDescription(field)
      box.requestFocus()
      box.performKeyInput { pressKey(Key.DirectionDown) }
      waitForIdle()
      assertFalse(r.state.isCompactNow)
      assertEquals(0, r.state.selected.value)
      assertEquals(2, onAllRows().size, "Pressing Down expands into Recent files")
    } finally { r.scope.cancel() }
  }

  @Test fun hiddenPrivateRowNeverExposesFolderPathInTextOrSemantics() = runComposeUiTest {
    val secretFile = fakeFile(99, "private-scan.jpg", FileKind.IMAGE).copy(
      uri = "file:///Users/alice/SecretMedicalFolder/private-scan.jpg",
      relativePath = "SecretMedicalFolder/private-scan.jpg",
      looksPrivate = 0.99f,
    )
    val r = rig(listOf(secretFile))
    try {
      setContent { SunlightTheme { QuickPanel(r.state, Os.MAC, "Command+Space", blurOn = true) } }
      r.state.setQuery("private")
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 1 && r.state.answered.value == "private" }
      waitForIdle()
      // Folder name MUST NOT appear anywhere in visible text or accessibility ContentDescription!
      assertEquals(
        0,
        onAllNodes(androidx.compose.ui.test.hasText("SecretMedicalFolder", substring = true, ignoreCase = true)).fetchSemanticsNodes().size,
        "Hidden row must never render folder path text",
      )
      assertEquals(
        0,
        onAllNodes(hasContentDescription("SecretMedicalFolder", substring = true, ignoreCase = true)).fetchSemanticsNodes().size,
        "Hidden row must never expose folder path in accessibility ContentDescription",
      )
    } finally { r.scope.cancel() }
  }

  @Test fun downThenEnterOpensTheSecondFile() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.WINDOWS) }
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 3 }
      r.state.expand()
      waitForIdle()
      val box = onNodeWithContentDescription(field)
      box.requestFocus()
      box.performKeyInput { pressKey(Key.DirectionDown) }
      waitForIdle()
      assertEquals(1, r.state.selected.value)
      box.performKeyInput { pressKey(Key.Enter) }
      assertEquals(listOf(files[1]), r.api.opened)
      assertEquals(1, r.closed[0])
    } finally { r.scope.cancel() }
  }

  @Test fun theSelectedRowIsMarkedSelected() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.WINDOWS) }
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 3 }
      r.state.expand()
      waitForIdle()
      onNode(androidx.compose.ui.test.SemanticsMatcher("the row for invoice-march.pdf") { it.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty().startsWith("invoice-march.pdf") }).assertIsSelected()
    } finally { r.scope.cancel() }
  }

  @Test fun ctrlRShowsInFolderOnWindowsAndCtrlEnterOpensFullSearch() = runComposeUiTest {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val api = FakeSearch(files)
    val fullQueries = mutableListOf<String>()
    val state = QuickPanelState(api, scope, onClose = {}, debounceMs = 30, onOpenFullSearch = { fullQueries += it })
    try {
      setContent { SunlightTheme { QuickPanel(state, Os.WINDOWS, "Alt+Space") } }
      waitUntil(timeoutMillis = 3000) { state.hits.value.size == 3 }
      state.expand()
      waitForIdle()
      val box = onNodeWithContentDescription(field)
      box.requestFocus()
      box.performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.R); keyUp(Key.CtrlLeft) }
      assertEquals(listOf(files[0]), api.shown)
      assertTrue(api.opened.isEmpty())
      box.performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.Enter); keyUp(Key.CtrlLeft) }
      assertEquals(listOf(""), fullQueries)
    } finally { scope.cancel() }
  }

  @Test fun commandRShowsInFolderOnAMac() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.MAC, shortcut = "Command+Shift+Space") }
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 3 }
      r.state.expand()
      waitForIdle()
      val box = onNodeWithContentDescription(field)
      box.requestFocus()
      box.performKeyInput { keyDown(Key.MetaLeft); pressKey(Key.R); keyUp(Key.MetaLeft) }
      assertEquals(listOf(files[0]), r.api.shown)
    } finally { r.scope.cancel() }
  }

  @Test fun escCloses() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.LINUX) }
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 3 }
      val box = onNodeWithContentDescription(field)
      box.requestFocus()
      box.performKeyInput { pressKey(Key.Escape) }
      assertEquals(1, r.closed[0])
    } finally { r.scope.cancel() }
  }

  @Test fun theFooterShowsActionBarWithoutOfflineLabel() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.WINDOWS, shortcut = "Alt+Space") }
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 3 }
      r.state.expand()
      waitForIdle()
      onNode(androidx.compose.ui.test.hasText("Alt+Space", substring = true)).assertExists()
      onNode(androidx.compose.ui.test.hasText("Open", substring = true)).assertExists()
      onNode(androidx.compose.ui.test.hasText("Reveal", substring = true)).assertExists()
      // Product taste requirement: never show the word "Offline" in the bottom-left footer.
      assertEquals(0, onAllNodes(androidx.compose.ui.test.hasText("Offline", substring = true, ignoreCase = true)).fetchSemanticsNodes().size)
    } finally { r.scope.cancel() }
  }

  @Test fun theFooterSaysNothingAboutAKeyWhenThereIsNone() = runComposeUiTest {
    val r = rig(files)
    try {
      setContent { Panel(r, Os.WINDOWS, shortcut = null) }
      waitUntil(timeoutMillis = 3000) { r.state.hits.value.size == 3 }
      r.state.expand()
      waitForIdle()
      onNode(androidx.compose.ui.test.hasText("Ctrl+Alt+Space", substring = true)).assertDoesNotExist()
      onNode(androidx.compose.ui.test.hasText("Open", substring = true)).assertExists()
    } finally { r.scope.cancel() }
  }

  @Test fun anIconButtonIsNamedAndEnterAndSpaceActivateIt() = runComposeUiTest {
    var clicks = 0
    setContent { SunlightTheme { A11yIconButton(Icons.Close, "Close the thing", { clicks++ }) } }
    val b = onNodeWithContentDescription("Close the thing")
    b.assertHasClickAction()
    b.requestFocus()
    b.performKeyInput { pressKey(Key.Enter) }
    b.performKeyInput { pressKey(Key.Spacebar) }
    assertEquals(2, clicks)
  }

  @Test fun quickPanelShowsInlineFilterPillAndDownWalksExactVisualOrderAfterStage2() = runComposeUiTest {
    val docA = fakeFile(10, "doc-a.pdf", FileKind.PDF)
    val docB = fakeFile(11, "doc-b.txt", FileKind.DOCUMENT)
    val photo1 = fakeFile(20, "photo-1.jpg", FileKind.IMAGE)
    val photo2 = fakeFile(21, "photo-2.jpg", FileKind.IMAGE)
    val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
    val api = object : QuickSearchApi {
      override fun search(query: String): kotlinx.coroutines.flow.Flow<List<QuickHit>> = kotlinx.coroutines.flow.flow {
        if (query.contains("type:photo")) {
          emit(listOf(QuickHit(photo1, null), QuickHit(photo2, null)))
        } else if (query.isNotBlank()) {
          emit(listOf(QuickHit(docA, null), QuickHit(docB, null)))
          gate.await()
          emit(listOf(QuickHit(photo1, null), QuickHit(photo2, null), QuickHit(docA, null), QuickHit(docB, null)))
        } else {
          emit(emptyList())
        }
      }
      override fun open(file: com.craneai.findr.core.IndexedFile) {}
      override fun showInFolder(file: com.craneai.findr.core.IndexedFile) {}
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 10, onOpenFullSearch = {})
    try {
      setContent { SunlightTheme { QuickPanel(st, Os.MAC, "Option+Space") } }
      val box = onNodeWithContentDescription(field)
      box.requestFocus()

      // 1. Inline filter chip/pill renders visibly when typing `type:photo`
      box.performTextInput("type:photo")
      waitUntil(timeoutMillis = 3000) { st.hits.value.size == 2 }
      waitForIdle()
      assertTrue(onAllNodes(androidx.compose.ui.test.hasText("Photos")).fetchSemanticsNodes().isNotEmpty())

      // 2. Stage 1 -> Stage 2 upgrade while unselected keeps visual index 0 at photo-1, and Down walks 0 -> 1 -> 2 -> 3 cleanly
      st.setQuery("beach")
      waitUntil(timeoutMillis = 3000) { st.answered.value == "beach" && st.hits.value.size == 2 }
      waitForIdle()
      // Unselected typing shows dynamic "Search all in Trawl" footer action + calm "Refining…" indicator during Stage 1!
      onNode(androidx.compose.ui.test.hasText("Search all in Trawl", substring = true)).assertExists()
      onNode(androidx.compose.ui.test.hasTestTag("quick_refining_indicator")).assertExists()

      gate.complete(Unit)
      waitUntil(timeoutMillis = 3000) { st.hits.value.size == 4 && !st.refining.value }
      waitForIdle()
      assertEquals(0, onAllNodes(androidx.compose.ui.test.hasTestTag("quick_refining_indicator")).fetchSemanticsNodes().size)

      // 1st Down highlights row 0 (photo-1.jpg) and switches bottom action bar to Open / Preview / Reveal
      box.performKeyInput { pressKey(Key.DirectionDown) }
      waitForIdle()
      assertEquals(0, st.selected.value)
      assertEquals("photo-1.jpg", st.current?.file?.name)
      onNodeWithContentDescription("Open (↵)").assertExists()

      box.performKeyInput { pressKey(Key.DirectionDown) }
      waitForIdle()
      assertEquals(1, st.selected.value)
      assertEquals("photo-2.jpg", st.current?.file?.name)

      box.performKeyInput { pressKey(Key.DirectionDown) }
      waitForIdle()
      assertEquals(2, st.selected.value)
      assertEquals("doc-a.pdf", st.current?.file?.name)

      box.performKeyInput { pressKey(Key.DirectionDown) }
      waitForIdle()
      assertEquals(3, st.selected.value)
      assertEquals("doc-b.txt", st.current?.file?.name)
    } finally {
      scope.cancel()
    }
  }

  @Test fun stage2PrependingItemsNeverDriftsLazyColumnKeyAnchorOrTeleportsOnDown() = runComposeUiTest {
    // Reproduces the exact reported screenshot bug (`card type:photo`):
    // Stage 1 emits [Compute Card.jpeg, card_9.jpeg]; Stage 2 prepends 12 items [Scan 1.jpeg .. Scan 12.jpeg] ahead of them.
    // LazyColumn's `key = h.file.id` must NEVER silently drift the viewport down to Compute Card.jpeg leaving index 0 off-screen!
    val computeCard = fakeFile(100, "Compute Card.jpeg", FileKind.IMAGE)
    val card9 = fakeFile(101, "card_9_large1a5a.jpeg", FileKind.IMAGE)
    val scans = (1..12).map { i -> fakeFile(200L + i, "Scan $i.jpeg", FileKind.IMAGE) }
    val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
    val api = object : QuickSearchApi {
      override fun search(query: String): kotlinx.coroutines.flow.Flow<List<QuickHit>> = kotlinx.coroutines.flow.flow {
        if (query.isBlank()) { emit(emptyList()); return@flow }
        emit(listOf(QuickHit(computeCard, null), QuickHit(card9, null)))
        gate.await()
        emit(scans.map { QuickHit(it, null) } + listOf(QuickHit(computeCard, null), QuickHit(card9, null)))
      }
      override fun open(file: com.craneai.findr.core.IndexedFile) {}
      override fun showInFolder(file: com.craneai.findr.core.IndexedFile) {}
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 10, onOpenFullSearch = {})
    try {
      setContent { SunlightTheme { QuickPanel(st, Os.MAC, "Option+Space") } }
      val box = onNodeWithContentDescription(field)
      box.requestFocus()
      st.setQuery("card type:photo")
      waitUntil(timeoutMillis = 3000) { st.answered.value == "card type:photo" && st.hits.value.size == 2 }
      waitForIdle()

      // Stage 2 prepends 12 Scan items ahead of Compute Card.jpeg
      gate.complete(Unit)
      waitUntil(timeoutMillis = 3000) { st.hits.value.size == 14 }
      waitForIdle()

      // 1. Viewport MUST stay at index 0 (`Scan 1.jpeg` visibly rendered on screen — zero LazyColumn key-anchor drift!)
      assertEquals(0, st.viewportState().second, "Viewport must snap to index 0 after Stage-2 prepend (zero key-anchor drift)")
      assertTrue(onAllNodes(androidx.compose.ui.test.hasText("Scan 1.jpeg")).fetchSemanticsNodes().isNotEmpty())

      // 2. Row 0 is unselected until arrowed -> pressing Down highlights 0 (`Scan 1.jpeg`) -> 1 (`Scan 2.jpeg`) -> 2 (`Scan 3.jpeg`)
      box.performKeyInput { pressKey(Key.DirectionDown) }
      waitForIdle()
      assertEquals(0, st.selected.value)
      assertEquals("Scan 1.jpeg", st.current?.file?.name)

      box.performKeyInput { pressKey(Key.DirectionDown) }
      waitForIdle()
      assertEquals(1, st.selected.value)
      assertEquals("Scan 2.jpeg", st.current?.file?.name)

      box.performKeyInput { pressKey(Key.DirectionDown) }
      waitForIdle()
      assertEquals(2, st.selected.value)
      assertEquals("Scan 3.jpeg", st.current?.file?.name)

      // 3. If the user manually scrolled down to row 6 before pressing Down, pressing Down anchors at row 6 (NEVER teleports to 0!)
      st.setQuery("card type:photo ")
      waitUntil(timeoutMillis = 3000) { st.answered.value == "card type:photo " && st.hits.value.size == 14 }
      st.viewportState = { true to 6 }
      st.onKey(QuickKey.DOWN)
      assertEquals(6, st.selected.value, "First Down after manual scroll must anchor at firstVisibleItemIndex (6), never teleport to 0")
      assertEquals("Scan 7.jpeg", st.current?.file?.name)
    } finally {
      scope.cancel()
    }
  }
}
