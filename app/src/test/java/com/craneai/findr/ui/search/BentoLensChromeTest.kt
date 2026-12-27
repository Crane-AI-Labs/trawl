package com.craneai.findr.ui.search

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.SortOrder
import com.craneai.findr.ui.app.AccessState
import com.craneai.findr.ui.delivery.DeliveryViewModel
import com.craneai.findr.ui.fake.FakeSearchEngine
import com.craneai.findr.ui.index.IndexViewModel
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.ThemeMode
import java.io.File
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Concept 2B ("Bottom Morphing Lens Pill + Rising 2x3 Bento Sheet") verification & screenshot renderer.
 * Exercises live kindCounts, scroll hysteresis, Rising 2x3 Bento filter/sort/view controls, Back dismissal,
 * and writes Light & Dark 390x844 phone PNGs to `$CONCEPT2B_SHOTS_DIR` (default `build/concept2b-shots`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp-xxhdpi")
class BentoLensChromeTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private fun save(name: String) {
    val dir = File(System.getenv("CONCEPT2B_SHOTS_DIR") ?: "build/concept2b-shots").also { it.mkdirs() }
    File(dir, "$name.png").outputStream().use {
      rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
    }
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

  @Test fun compactCountFormattingMatchesSpec() {
    assertEquals("0", formatCompactCount(0))
    assertEquals("412", formatCompactCount(412))
    assertEquals("999", formatCompactCount(999))
    assertEquals("1k", formatCompactCount(1_000))
    assertEquals("5.7k", formatCompactCount(5_740))
    assertEquals("31.4k", formatCompactCount(31_420))
    assertEquals("100k", formatCompactCount(100_000))
  }

  @Test fun scrollMorphTrackerEnforcesHysteresisAndTopUnlock() {
    val tracker = ScrollMorphTracker(collapseDeltaPx = 48, expandDeltaPx = 28, topUnlockOffsetPx = 48, minCollapseIndex = 1)
    assertFalse(tracker.update(0, 0))
    // Small downward jitter near top must not collapse
    assertFalse(tracker.update(0, 30))
    // Deliberate downward scroll past index 1 collapses to Dynamic Lens Pill
    assertTrue(tracker.update(2, 60))
    // Tiny upward jitter (< 28 px) must keep pill steady without flickering
    assertTrue(tracker.update(2, 48))
    // Deliberate upward scroll restores full bottom dock
    assertFalse(tracker.update(1, 20))
    // Scrolling down again collapses, then returning to top always unlocks
    assertTrue(tracker.update(3, 80))
    assertFalse(tracker.update(0, 0))
  }

  @Test fun morphChromeStateResetsTrackerOnExpandAndGuardsShortListCollapse() {
    val state = MorphChromeState()
    // Without scroll slack (short/medium list), scrolling down never collapses into a bounce loop
    state.onScroll(index = 0, offset = 0, hasScrollSlack = false)
    state.onScroll(index = 2, offset = 80, hasScrollSlack = false)
    assertFalse("Short list without scroll slack must not collapse", state.collapsed)
    // With genuine scroll slack, deliberate downward scroll collapses
    state.onScroll(index = 4, offset = 120, hasScrollSlack = true)
    assertTrue(state.collapsed)
    // Imperative expand() resets internal tracker too, so the very next tiny scroll event does NOT snap back
    state.expand()
    assertFalse(state.collapsed)
    state.onScroll(index = 4, offset = 120, hasScrollSlack = true)
    assertFalse("Re-initializing tracker at current offset must not snap back to collapsed", state.collapsed)
  }

  private fun renderAndVerifyAllThreeStates(mode: ThemeMode, prefix: String) {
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
    waitFor("initial load + live kindCounts", search) { it.loaded && it.kindCounts.isNotEmpty() }
    rule.waitForIdle()

    // Live kindCounts must reflect real FakeSearchEngine entries (never empty or hardcoded)
    val counts = search.state.value.kindCounts
    assertTrue("All count should be positive: $counts", (counts[KindFilter.ALL] ?: 0) > 0)
    assertEquals(
      counts[KindFilter.ALL],
      (counts[KindFilter.PHOTOS] ?: 0) +
        (counts[KindFilter.SCREENSHOTS] ?: 0) +
        (counts[KindFilter.DOCUMENTS] ?: 0) +
        (counts[KindFilter.AUDIO] ?: 0) +
        (counts[KindFilter.VIDEOS] ?: 0),
    )

    // 1. State 1 — Resting Full Feed (~92% viewport)
    rule.onNodeWithTag("slim-top-strip", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("bottom-search-dock", useUnmergedTree = true).assertIsDisplayed()
    save("$prefix-1-resting")

    // 2. State 2 — Scrolled Morphing Dynamic Lens Pill (~95% viewport)
    rule.onNode(hasScrollToIndexAction()).performScrollToIndex(6)
    rule.waitForIdle()
    rule.onNodeWithTag("dynamic-lens-pill", useUnmergedTree = true).assertIsDisplayed()
    assertEquals(0, rule.onAllNodesWithTag("slim-top-strip", useUnmergedTree = true).fetchSemanticsNodes().size)
    save("$prefix-2-scrolled-pill")

    // Tapping the pill filter trigger blooms the Rising 2x3 Bento Sheet immediately!
    rule.onNodeWithTag("pill-filter-trigger", useUnmergedTree = true).performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("bento-filter-sheet", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("bento-kind-grid", useUnmergedTree = true).assertIsDisplayed()

    // 3. State 3: Rising 2x3 Bento Sheet open before picking Photos
    save("$prefix-3-bento-sheet")

    // Toggle List view inside the open Bento sheet, then verify Back-press dismisses Rising 2x3 Bento Sheet cleanly
    rule.onNodeWithTag("view-mode-list", useUnmergedTree = true).performClick()
    waitFor("list view", search) { it.viewMode == ResultViewMode.LIST }
    rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
    rule.waitForIdle()
    assertEquals(0, rule.onAllNodesWithTag("bento-filter-sheet", useUnmergedTree = true).fetchSemanticsNodes().size)

    // Re-open Bento via dock trigger, pick Photos: v1.3.2 immediately auto-dismisses Bento & morphs to DynamicLensPill!
    rule.onNodeWithTag("bento-trigger", useUnmergedTree = true).performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("bento-card-photos", useUnmergedTree = true).performClick()
    waitFor("photos filter", search) { it.filter == KindFilter.PHOTOS }
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    assertEquals(0, rule.onAllNodesWithTag("bento-filter-sheet", useUnmergedTree = true).fetchSemanticsNodes().size)
    rule.onNodeWithTag("dynamic-lens-pill", useUnmergedTree = true).assertIsDisplayed()

    // Re-open Bento from the pill filter trigger, reset to All + Grid, and verify scrim-tap dismisses cleanly
    rule.onNodeWithTag("pill-filter-trigger", useUnmergedTree = true).performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("view-mode-grid", useUnmergedTree = true).performClick()
    rule.onNodeWithTag("bento-card-all", useUnmergedTree = true).performClick()
    waitFor("all filter", search) { it.filter == KindFilter.ALL }
    rule.mainClock.advanceTimeBy(300)
    rule.waitForIdle()
    assertEquals(0, rule.onAllNodesWithTag("bento-filter-sheet", useUnmergedTree = true).fetchSemanticsNodes().size)

    // Re-open Bento and verify scrim-tap above sheet dismisses it cleanly
    rule.onNodeWithTag("bento-trigger", useUnmergedTree = true).performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("bento-scrim", useUnmergedTree = true).performTouchInput { click(Offset(width / 2f, 40f)) }
    rule.waitForIdle()
    assertEquals(0, rule.onAllNodesWithTag("bento-filter-sheet", useUnmergedTree = true).fetchSemanticsNodes().size)

    // Search a real query and verify results dock shows query + Best match sort
    rule.onNode(hasContentDescription("Search your files by", substring = true)).performTextInput("receipt")
    waitFor("receipt search", search) { it.mode == SearchMode.RESULTS && it.resultsQuery == "receipt" && !it.searching }
    rule.waitForIdle()
    assertEquals(SortOrder.BEST, search.state.value.sort)
    save("$prefix-4-search-results")
  }

  @Test fun renderAndVerifyLightMode() = renderAndVerifyAllThreeStates(ThemeMode.LIGHT, "concept2b-light")

  @Test fun renderAndVerifyDarkMode() = renderAndVerifyAllThreeStates(ThemeMode.DARK, "concept2b-dark")

  @Test
  @Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp-xxhdpi")
  fun renderAndVerifyCompactGo200PercentFontScaleNoOverlap() {
    RuntimeEnvironment.setFontScale(2.0f)
    try {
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
      waitFor("initial load + kindCounts at 200% fontScale", search) { it.loaded && it.kindCounts.isNotEmpty() }
      rule.waitForIdle()

      // Open Bento sheet at 360dp + 200% fontScale and verify zero overlap with BottomMorphDock
      rule.onNodeWithTag("bento-trigger", useUnmergedTree = true).performClick()
      rule.waitForIdle()
      val sheetBounds = rule.onNodeWithTag("bento-filter-sheet", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
      val dockBounds = rule.onNodeWithTag("bottom-search-dock", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
      assertTrue(
        "Rising Bento sheet bottom (${sheetBounds.bottom}) must not overlap BottomMorphDock top (${dockBounds.top}) at 200% fontScale",
        sheetBounds.bottom <= dockBounds.top + 1f,
      )
      // Select Screenshots: v1.3.2 auto-dismisses Bento cleanly and morphs straight to the compact DynamicLensPill at 200% fontScale!
      rule.onNodeWithTag("bento-card-screenshots", useUnmergedTree = true).performClick()
      waitFor("screenshots filter at 200% fontScale", search) { it.filter == KindFilter.SCREENSHOTS }
      rule.mainClock.advanceTimeBy(300)
      rule.waitForIdle()
      assertEquals(0, rule.onAllNodesWithTag("bento-filter-sheet", useUnmergedTree = true).fetchSemanticsNodes().size)
      rule.onNodeWithTag("dynamic-lens-pill", useUnmergedTree = true).assertIsDisplayed()
      save("concept2b-go360-200pct-bento")
    } finally {
      RuntimeEnvironment.setFontScale(1.0f)
    }
  }
}
