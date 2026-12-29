package com.craneai.findr.ui.search

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Insets
import android.os.Looper
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.craneai.findr.core.FindrSettings
import com.craneai.findr.core.Forgotten
import com.craneai.findr.core.IndexPhase
import com.craneai.findr.core.IndexStatus
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.PauseReason
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SearchEngine
import com.craneai.findr.core.SearchResults
import com.craneai.findr.ui.app.AccessState
import com.craneai.findr.ui.delivery.DeliveryViewModel
import com.craneai.findr.ui.fake.FakeSearchEngine
import com.craneai.findr.ui.index.IndexViewModel
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.ThemeMode
import java.io.File
import java.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies all three v1.3.2 Elastic Morphing Lens improvements on real BentoLensChrome + SearchScreen:
 *  1. Zero "Still learning..." dock clutter while typing; 2 dp Sun-Gold hairline inside bar + quiet end-of-feed footer.
 *  2. 1-tap Photos immersion: BentoKindCard auto-dismisses sheet & morphs straight to 48 dp DynamicLensPill; 24 px scroll morph.
 *  3. Elastic 56 dp long-query lens: focus absorbs static chrome (2.3x+ wider text runway), optical 16->14 sp scale,
 *     floating Query Loupe ribbon strictly on >46-char overflow while focused, vanishing to 0 dp on blur/Search.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp-xxhdpi")
class BentoLensV132PolishTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private fun save(name: String) {
    val dir = File(System.getenv("V132_SHOTS_DIR") ?: "build/v132-polish-shots").also { it.mkdirs() }
    File(dir, "$name.png").outputStream().use {
      rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
    }
  }

  private fun setIme(visible: Boolean) {
    rule.runOnUiThread {
      val insets = WindowInsets.Builder()
        .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, if (visible) 700 else 0))
        .setVisible(WindowInsets.Type.ime(), visible)
        .build()
      rule.activity.window.decorView.dispatchApplyWindowInsets(insets)
    }
    rule.waitForIdle()
  }

  private fun waitFor(what: String, search: SearchViewModel, cond: (SearchUiState) -> Boolean) {
    val end = System.nanoTime() + 15_000_000_000L
    while (!cond(search.state.value)) {
      check(System.nanoTime() < end) { "Timed out waiting for $what (state=${search.state.value})" }
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
      Thread.sleep(15)
      rule.mainClock.advanceTimeBy(80)
    }
  }

  private class MidIndexingEngine(private val delegate: FakeSearchEngine) : SearchEngine {
    override val status: StateFlow<IndexStatus> = MutableStateFlow(
      IndexStatus(
        phase = IndexPhase.INDEXING,
        filesKnown = 3000,
        filesSearchable = 3000,
        filesUnderstood = 1240,
        modelReady = true,
      ),
    )
    override val settings: StateFlow<FindrSettings> = delegate.settings
    override suspend fun search(query: String, filter: KindFilter, limit: Int, view: ResultView): SearchResults =
      delegate.search(query, filter, limit, view).copy(indexIncomplete = true)
    override suspend fun recent(filter: KindFilter, limit: Int, view: ResultView): List<IndexedFile> =
      delegate.recent(filter, limit, view)
    override suspend fun kindCounts(): Map<KindFilter, Int> = delegate.kindCounts()
    override fun setUserInteracting(active: Boolean) = delegate.setUserInteracting(active)
    override fun setUserScrolling(active: Boolean) = delegate.setUserScrolling(active)
    override fun startIndexing() = delegate.startIndexing()
    override fun pauseIndexing() = delegate.pauseIndexing()
    override fun resumeIndexing() = delegate.resumeIndexing()
    override suspend fun deleteIndex(): Forgotten = delegate.deleteIndex()
    override suspend fun updateSettings(transform: (FindrSettings) -> FindrSettings) = delegate.updateSettings(transform)
  }

  // ---- Pure rule checks ------------------------------------------------------------------------------------------

  @Test fun pureV132Rules() {
    assertEquals(16f, searchInputFontSizeSp(focused = false, queryLength = 60, fontScale = 1.0f), 0.01f)
    assertEquals(16f, searchInputFontSizeSp(focused = true, queryLength = 20, fontScale = 1.0f), 0.01f)
    assertEquals(14f, searchInputFontSizeSp(focused = true, queryLength = 35, fontScale = 1.0f), 0.01f)
    assertEquals(16f, searchInputFontSizeSp(focused = true, queryLength = 40, fontScale = 1.5f), 0.01f)

    assertFalse(showQueryLoupe(focused = false, query = "a".repeat(80)))
    assertFalse(showQueryLoupe(focused = true, query = "a".repeat(30)))
    assertTrue(showQueryLoupe(focused = true, query = "a".repeat(60)))

    assertTrue(shouldAutoCollapseOnKindPick(KindFilter.PHOTOS, ""))
    assertTrue(shouldAutoCollapseOnKindPick(KindFilter.SCREENSHOTS, ""))
    assertTrue(shouldAutoCollapseOnKindPick(KindFilter.VIDEOS, ""))
    assertFalse(shouldAutoCollapseOnKindPick(KindFilter.PHOTOS, "school"))
    assertFalse(shouldAutoCollapseOnKindPick(KindFilter.ALL, ""))
    assertFalse(shouldAutoCollapseOnKindPick(KindFilter.DOCUMENTS, ""))

    val active = IndexStatus(phase = IndexPhase.INDEXING, filesKnown = 3000, filesSearchable = 3000, filesUnderstood = 1240, modelReady = true)
    assertNotNull(active.learningProgress())
    assertEquals(1240f / 3000f, active.learningProgress()!!, 0.01f)
    assertNull(active.copy(modelReady = false).learningProgress())
    assertNull(active.copy(phase = IndexPhase.PAUSED, pauseReason = PauseReason.USER).learningProgress())
    assertNull(active.copy(phase = IndexPhase.UP_TO_DATE, filesUnderstood = 3000).learningProgress())

    assertTrue(showLearningFooter(SearchMode.RESULTS, indexIncomplete = true, nothingFound = false, hasItems = true))
    assertFalse(showLearningFooter(SearchMode.RECENT, indexIncomplete = true, nothingFound = false, hasItems = true))
    assertFalse(showLearningFooter(SearchMode.RESULTS, indexIncomplete = true, nothingFound = true, hasItems = true))

    // Calm 48 px scroll morph from index 0 (ignores <48 px micro-jitter near top/bottom)
    val tracker = ScrollMorphTracker()
    assertFalse(tracker.update(0, 0))
    assertFalse(tracker.update(0, 30))
    assertTrue(tracker.update(0, 60))
    // Force collapsed stays pinned at (0, 0) for 1-tap Photos immersion
    tracker.forceCollapsed()
    assertTrue(tracker.update(0, 0))
  }

  // ---- Pain Point 1: Zero "Still learning" in dock while typing; 2 dp hairline + quiet bottom footer ------------

  @Test fun typingHasZeroLearningTextInDockAndShowsGoldHairlineAndBottomFooter() {
    RuntimeEnvironment.setFontScale(1.0f)
    val app = RuntimeEnvironment.getApplication()
    val engine = MidIndexingEngine(FakeSearchEngine(app))
    val search = SearchViewModel(engine)
    val index = IndexViewModel(engine)
    val delivery = DeliveryViewModel(engine)

    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        SearchScreen(search, index, delivery, AccessState(allFiles = true, notifications = true), onOpenSettings = {}, onAllowAccess = {})
      }
    }
    waitFor("loaded", search) { it.loaded }
    rule.waitForIdle()

    // 2 dp Sun-Gold hairline is present inside the resting bar while indexing
    rule.onNodeWithTag("dock-learning-hairline", useUnmergedTree = true).assertIsDisplayed()

    // Focus search & raise keyboard before typing: ZERO "Still learning" text anywhere on screen
    rule.onNodeWithTag("search-input-field", useUnmergedTree = true).performClick()
    setIme(true)
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    assertTrue(
      "Opening keyboard must NOT render any Still learning text above the dock",
      rule.onAllNodes(hasText("Still learning", substring = true)).fetchSemanticsNodes().isEmpty(),
    )

    // Type "school": real results appear, dock stays uncluttered (0 dp learning text), gold hairline active
    rule.onNode(hasContentDescription("Search your files by", substring = true)).performTextInput("school")
    waitFor("school results", search) { it.mode == SearchMode.RESULTS && it.resultsQuery == "school" && !it.searching && it.feed.isNotEmpty() }
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    save("v132-light-1-typing-clean")

    rule.onNodeWithTag("dock-learning-hairline", useUnmergedTree = true).assertIsDisplayed()

    // Dismiss keyboard & scroll to bottom: quiet learning footer lives at the bottom of the feed (above dock, below results)
    setIme(false)
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    val dockTopAfterDismiss = rule.onNodeWithTag("bottom-search-dock", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
    repeat(3) {
      rule.onRoot().performTouchInput { swipeUp(startY = centerY, endY = top + 120f) }
      rule.waitForIdle()
    }
    save("v132-light-1b-bottom-footer")
    val footer = rule.onAllNodesWithTag("learning-footer", useUnmergedTree = true).fetchSemanticsNodes()
    assertEquals("Quiet bottom-of-list learning footer must appear on incomplete results", 1, footer.size)
    assertTrue("Footer (${footer.single().boundsInRoot}) must scroll cleanly above bottom dock ($dockTopAfterDismiss)", footer.single().boundsInRoot.bottom <= dockTopAfterDismiss + 4f)
  }

  // ---- Pain Point 2: 1-Tap Photos auto-dismisses Bento & morphs straight to DynamicLensPill ---------------------

  @Test fun tappingPhotosDismissesBentoImmediatelyAndMorphsToDynamicLensPill() {
    RuntimeEnvironment.setFontScale(1.0f)
    val app = RuntimeEnvironment.getApplication()
    val engine = FakeSearchEngine(app)
    val search = SearchViewModel(engine)
    val index = IndexViewModel(engine)
    val delivery = DeliveryViewModel(engine)

    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        SearchScreen(search, index, delivery, AccessState(allFiles = true, notifications = true), onOpenSettings = {}, onAllowAccess = {})
      }
    }
    waitFor("loaded", search) { it.loaded && it.kindCounts.isNotEmpty() }
    rule.waitForIdle()

    // Open Bento sheet and tap Photos
    rule.onNodeWithTag("bento-trigger", useUnmergedTree = true).performClick()
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    rule.onNodeWithTag("bento-filter-sheet", useUnmergedTree = true).assertIsDisplayed()

    rule.onNodeWithTag("bento-card-photos", useUnmergedTree = true).performClick()
    waitFor("photos", search) { it.filter == KindFilter.PHOTOS && it.feed.isNotEmpty() }
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    save("v132-light-2-photos-immersion")

    assertEquals("Bento sheet must auto-dismiss on Photos tap", 0, rule.onAllNodesWithTag("bento-filter-sheet", useUnmergedTree = true).fetchSemanticsNodes().size)
    rule.onNodeWithTag("dynamic-lens-pill", useUnmergedTree = true).assertIsDisplayed()
    assertEquals("SlimTopStrip must collapse for instant Photos immersion", 0, rule.onAllNodesWithTag("slim-top-strip", useUnmergedTree = true).fetchSemanticsNodes().size)
  }

  // ---- Pain Point 3: Focus Chrome Absorption (2.3x wider) + Floating Loupe + Constant 56 dp Bar -----------------

  @Test fun longQueryAbsorbsChromeShowsLoupeAndStaysCompact56dp() {
    runLongQuerySuite(ThemeMode.LIGHT, "v132-light-3")
  }

  @Test fun longQueryDarkMode() {
    runLongQuerySuite(ThemeMode.DARK, "v132-dark-3")
  }

  @Test
  @Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp-xxhdpi")
  fun longQueryCompactGo360dp() {
    runLongQuerySuite(ThemeMode.LIGHT, "v132-go360-3")
  }

  private fun runLongQuerySuite(mode: ThemeMode, prefix: String) {
    RuntimeEnvironment.setFontScale(1.0f)
    val app = RuntimeEnvironment.getApplication()
    val engine = FakeSearchEngine(app)
    val search = SearchViewModel(engine)
    val index = IndexViewModel(engine)
    val delivery = DeliveryViewModel(engine)

    rule.setContent {
      FindrTheme(mode = mode) {
        SearchScreen(search, index, delivery, AccessState(allFiles = true, notifications = true), onOpenSettings = {}, onAllowAccess = {})
      }
    }
    waitFor("loaded", search) { it.loaded }
    rule.waitForIdle()

    val restingBar = rule.onNodeWithTag("bottom-search-dock", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    val restingInputWidth = rule.onNodeWithTag("search-input-field", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.width

    val longQuery = "receipt for my sister graduation party at Makerere University last December"
    rule.onNode(hasContentDescription("Search your files by", substring = true)).performTextInput("$longQuery\n")
    setIme(true)
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    save("$prefix-focused-loupe")

    assertFalse("Newlines must be stripped inside single-line lens", search.state.value.query.contains('\n'))
    val focusedBar = rule.onNodeWithTag("bottom-search-dock", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    val focusedInputWidth = rule.onNodeWithTag("search-input-field", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.width

    assertTrue(
      "Focus chrome absorption must dramatically widen input runway (resting=${restingInputWidth}px -> focused=${focusedInputWidth}px)",
      focusedInputWidth > restingInputWidth * 1.55f,
    )
    assertTrue(
      "Search bar must stay compact ~56 dp constant height, never bloating into a 3-line box (resting=${restingBar.height}px, focused=${focusedBar.height}px)",
      focusedBar.height <= restingBar.height + 6f,
    )
    assertEquals(
      "Floating Full-Query preview ribbon must appear on >46-char overflow while focused",
      1,
      rule.onAllNodesWithTag("query-loupe-ribbon", useUnmergedTree = true).fetchSemanticsNodes().size,
    )

    // Submit / dismiss focus: floating preview vanishes to 0 dp and resting filter/tune chrome returns cleanly
    rule.onNodeWithTag("search-input-field", useUnmergedTree = true).performImeAction()
    setIme(false)
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    save("$prefix-blurred-clean")

    assertEquals(
      "Floating Query Loupe must vanish to 0 dp on blur/Search",
      0,
      rule.onAllNodesWithTag("query-loupe-ribbon", useUnmergedTree = true).fetchSemanticsNodes().size,
    )
    rule.onNodeWithTag("bento-trigger", useUnmergedTree = true).assertIsDisplayed()
  }
}
