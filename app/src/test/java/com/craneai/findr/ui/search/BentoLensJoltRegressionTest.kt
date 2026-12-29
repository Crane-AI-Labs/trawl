package com.craneai.findr.ui.search

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FindrSettings
import com.craneai.findr.core.Forgotten
import com.craneai.findr.core.IndexStatus
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SearchEngine
import com.craneai.findr.core.SearchHit
import com.craneai.findr.core.SearchResults
import com.craneai.findr.ui.app.AccessState
import com.craneai.findr.ui.delivery.DeliveryViewModel
import com.craneai.findr.ui.fake.FakeSearchEngine
import com.craneai.findr.ui.index.IndexViewModel
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.ThemeMode
import java.time.Duration
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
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
 * Regression guard for the Android viewport-resize jolt & unreachable "Weaker matches" bug on Find similar / search:
 *  1. The results viewport bounds (top and height) must stay strictly constant across scroll collapse, filter/view
 *     changes, Find similar entry, and Weaker matches expansion (zero top-bar layout shift).
 *  2. On Find similar with strong + weaker matches, scrolling to the bottom keeps the "Weaker matches" toggle cleanly
 *     reachable above the floating bottom dock, and tapping it expands weaker hits without jolting the viewport.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp-xxhdpi")
class BentoLensJoltRegressionTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private fun waitFor(what: String, search: SearchViewModel, cond: (SearchUiState) -> Boolean) {
    val end = System.nanoTime() + 15_000_000_000L
    while (!cond(search.state.value)) {
      check(System.nanoTime() < end) { "Timed out waiting for $what (state=${search.state.value})" }
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
      Thread.sleep(15)
      rule.mainClock.advanceTimeBy(80)
    }
  }

  private class SimilarWithWeakEngine(private val delegate: FakeSearchEngine) : SearchEngine {
    override val status: StateFlow<IndexStatus> = delegate.status
    override val settings: StateFlow<FindrSettings> = delegate.settings
    override suspend fun search(query: String, filter: KindFilter, limit: Int, view: ResultView): SearchResults =
      delegate.search(query, filter, limit, view)
    override suspend fun recent(filter: KindFilter, limit: Int, view: ResultView): List<IndexedFile> =
      delegate.recent(filter, limit, view)
    override suspend fun kindCounts(): Map<KindFilter, Int> = delegate.kindCounts()
    override suspend fun similar(file: IndexedFile, filter: KindFilter, limit: Int, view: ResultView): SearchResults {
      val photos = delegate.recent(KindFilter.PHOTOS, 20, view)
      val hits = photos.mapIndexed { idx, f ->
        SearchHit(f, score = 1.0 - idx * 0.04, reason = MatchReason.MEANING, snippet = null, locator = null)
      }
      // 6 strong hits + remaining weak hits: typical short/medium Find similar list that used to trigger bounce oscillation.
      return SearchResults(
        query = "",
        hits = hits,
        strongCount = minOf(6, (hits.size - 2).coerceAtLeast(1)),
        tookMs = 12L,
        indexIncomplete = false,
      )
    }
    override fun setUserInteracting(active: Boolean) = delegate.setUserInteracting(active)
    override fun setUserScrolling(active: Boolean) = delegate.setUserScrolling(active)
    override fun startIndexing() = delegate.startIndexing()
    override fun pauseIndexing() = delegate.pauseIndexing()
    override fun resumeIndexing() = delegate.resumeIndexing()
    override suspend fun deleteIndex(): Forgotten = delegate.deleteIndex()
    override suspend fun updateSettings(transform: (FindrSettings) -> FindrSettings) = delegate.updateSettings(transform)
  }

  @Test fun viewportNeverJoltsOnScrollCollapseFindSimilarOrWeakerMatchesExpand() {
    RuntimeEnvironment.setFontScale(1.0f)
    val app = RuntimeEnvironment.getApplication()
    val fake = FakeSearchEngine(app)
    val engine = SimilarWithWeakEngine(fake)
    val search = SearchViewModel(engine)
    val index = IndexViewModel(engine)
    val delivery = DeliveryViewModel(engine)

    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        SearchScreen(search, index, delivery, AccessState(allFiles = true, notifications = true), onOpenSettings = {}, onAllowAccess = {})
      }
    }
    waitFor("initial load", search) { it.loaded && it.feed.isNotEmpty() }
    rule.waitForIdle()

    val initialViewport = rule.onNodeWithTag("results-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    // 1. Scroll down to collapse top chrome -> results viewport top & height must NOT shift by even 1 px!
    rule.onNode(hasScrollToIndexAction()).performScrollToIndex(6)
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    val scrolledViewport = rule.onNodeWithTag("results-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    assertEquals("Viewport top must not jump on scroll collapse", initialViewport.top, scrolledViewport.top, 0.5f)
    assertEquals("Viewport height must not resize on scroll collapse", initialViewport.height, scrolledViewport.height, 0.5f)

    // 2. Enter Find similar on a photo -> viewport stays rock-steady and WeakToggle is reachable above bottom dock
    val seedPhoto = search.state.value.feed.shownFiles().first { it.kind == FileKind.IMAGE }
    search.findSimilar(seedPhoto)
    waitFor("similar results with weak toggle", search) {
      it.similar?.id == seedPhoto.id && !it.searching && it.feed.any { item -> item is FeedItem.WeakToggle }
    }
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()

    val similarViewport = rule.onNodeWithTag("results-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    assertEquals("Viewport top must not jump entering Find similar", initialViewport.top, similarViewport.top, 0.5f)
    assertEquals("Viewport height must not resize entering Find similar", initialViewport.height, similarViewport.height, 0.5f)

    // Scroll to the bottom to reach Weaker matches
    repeat(3) {
      rule.onRoot().performTouchInput { swipeUp(startY = centerY, endY = top + 120f) }
      rule.mainClock.advanceTimeBy(200)
      rule.waitForIdle()
    }
    val weakNode = rule.onNodeWithTag("weak-toggle", useUnmergedTree = true)
    weakNode.assertIsDisplayed()
    val weakBounds = weakNode.fetchSemanticsNode().boundsInRoot
    val dockNodes = rule.onAllNodesWithTag("bottom-search-dock", useUnmergedTree = true).fetchSemanticsNodes() +
      rule.onAllNodesWithTag("dynamic-lens-pill", useUnmergedTree = true).fetchSemanticsNodes()
    assertTrue("Bottom dock or pill must be present", dockNodes.isNotEmpty())
    val dockTop = dockNodes.minOf { it.boundsInRoot.top }
    assertTrue(
      "Weaker matches toggle bottom (${weakBounds.bottom}) must stay cleanly reachable above bottom dock ($dockTop)",
      weakBounds.bottom <= dockTop + 4f,
    )

    // 3. Tap Weaker matches -> weaker items expand cleanly with ZERO viewport resize jolt
    val countBefore = search.state.value.feed.size
    weakNode.performClick()
    waitFor("weaker matches expanded", search) { it.feed.size > countBefore }
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()

    val afterExpandViewport = rule.onNodeWithTag("results-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    assertEquals("Viewport top must not jump on Weaker matches expand", initialViewport.top, afterExpandViewport.top, 0.5f)
    assertEquals("Viewport height must not resize on Weaker matches expand", initialViewport.height, afterExpandViewport.height, 0.5f)

    // 4. Switch looks (Grid -> List -> Grid) -> viewport bounds remain strictly constant with zero jolt
    search.setViewMode(ResultViewMode.LIST)
    waitFor("list view mode", search) { it.viewMode == ResultViewMode.LIST && !it.searching }
    rule.mainClock.advanceTimeBy(250)
    rule.waitForIdle()
    val listViewport = rule.onNodeWithTag("results-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    assertEquals("Viewport top must not jump switching to List view", initialViewport.top, listViewport.top, 0.5f)
    assertEquals("Viewport height must not resize switching to List view", initialViewport.height, listViewport.height, 0.5f)

    search.setViewMode(ResultViewMode.GRID)
    waitFor("grid view mode", search) { it.viewMode == ResultViewMode.GRID && !it.searching }
    rule.mainClock.advanceTimeBy(250)
    rule.waitForIdle()
    val gridAgainViewport = rule.onNodeWithTag("results-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    assertEquals("Viewport top must not jump switching back to Grid view", initialViewport.top, gridAgainViewport.top, 0.5f)
    assertEquals("Viewport height must not resize switching back to Grid view", initialViewport.height, gridAgainViewport.height, 0.5f)
  }
}
