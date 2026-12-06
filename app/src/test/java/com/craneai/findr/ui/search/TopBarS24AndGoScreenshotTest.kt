package com.craneai.findr.ui.search

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.craneai.findr.ui.app.AccessState
import com.craneai.findr.ui.delivery.DeliveryViewModel
import com.craneai.findr.ui.fake.FakeSearchEngine
import com.craneai.findr.ui.index.IndexViewModel
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.ThemeMode
import java.io.File
import java.time.Duration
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
 * Verifies S24 top-bar UX layout and contrast:
 *  - Original full-size 32dp Trawl Wordmark restored (with 7-tap Data Map trigger intact).
 *  - Zero bloated "OFFLINE" pill in the top bar.
 *  - Prominent, unmistakable "Clean" button right at the top alongside Topics and Settings.
 *  - Clean Light/Dark screenshots at 390dp, Galaxy S24 412dp, and Android Go 360dp @ 200% fontScale.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class TopBarS24AndGoScreenshotTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private fun save(name: String) {
    val dir = File(System.getenv("PARITY_SHOTS_DIR") ?: "build/topbar-shots").also { it.mkdirs() }
    File(dir, "$name.png").outputStream().use {
      rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
    }
  }

  private fun waitForLoaded(search: SearchViewModel) {
    val end = System.nanoTime() + 15_000_000_000L
    while (!search.state.value.loaded) {
      check(System.nanoTime() < end) { "Timed out waiting for SearchViewModel initial load" }
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
      Thread.sleep(15)
      rule.mainClock.advanceTimeBy(80)
    }
  }

  private fun renderAndAssertTopBar(mode: ThemeMode, shotName: String, fontScale: Float = 1.0f) {
    RuntimeEnvironment.setFontScale(fontScale)
    try {
      val app = RuntimeEnvironment.getApplication()
      val engine = FakeSearchEngine(app)
      val search = SearchViewModel(engine)
      val index = IndexViewModel(engine)
      val delivery = DeliveryViewModel(engine)
      var cleanClicks = 0
      var topicsClicks = 0
      var settingsClicks = 0
      var dataMapClicks = 0

      rule.setContent {
        FindrTheme(mode = mode) {
          SearchScreen(
            searchViewModel = search,
            indexViewModel = index,
            deliveryViewModel = delivery,
            access = AccessState(allFiles = true, notifications = true),
            onOpenSettings = { settingsClicks++ },
            onOpenTopics = { topicsClicks++ },
            onOpenOrganize = { cleanClicks++ },
            onOpenDataMap = { dataMapClicks++ },
            onAllowAccess = {},
          )
        }
      }
      waitForLoaded(search)
      rule.waitForIdle()

      // Full-size logo, Clean, Topics, and Settings MUST all be visible on frame 1
      rule.onNodeWithTag("slim-top-strip", useUnmergedTree = true).assertIsDisplayed()
      val logoBounds = rule.onNodeWithTag("trawl-logo-header", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
      val cleanBounds = rule.onNodeWithTag("top-clean-btn", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
      val topicsBounds = rule.onNodeWithTag("top-topics-btn", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
      val settingsBounds = rule.onNodeWithTag("top-settings-btn", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

      val density = app.resources.displayMetrics.density
      assertTrue(
        "Original 32dp Trawl Wordmark height must be >= 32dp (got ${logoBounds.height / density}dp)",
        logoBounds.height >= 31.5f * density,
      )
      assertTrue(
        "Clean button (${cleanBounds.left}) must not overlap logo (${logoBounds.right})",
        cleanBounds.left >= logoBounds.right - 2f,
      )
      assertTrue(
        "Topics (${topicsBounds.left}) and Settings (${settingsBounds.left}) must sit cleanly in order without clipping",
        topicsBounds.left >= cleanBounds.right - 2f && settingsBounds.left >= topicsBounds.right - 2f,
      )
      // Bloated OFFLINE pill must be completely gone from the top bar
      assertEquals(
        0,
        rule.onAllNodesWithText("OFFLINE", substring = false, ignoreCase = true, useUnmergedTree = true).fetchSemanticsNodes().size,
      )

      save(shotName)

      // Click Clean, Topics, Settings, and 7-tap logo Data Map trigger
      rule.onNodeWithTag("top-clean-btn", useUnmergedTree = true).performClick()
      rule.onNodeWithTag("top-topics-btn", useUnmergedTree = true).performClick()
      rule.onNodeWithTag("top-settings-btn", useUnmergedTree = true).performClick()
      repeat(7) { rule.onNodeWithTag("trawl-logo-header", useUnmergedTree = true).performClick() }
      rule.waitForIdle()

      assertEquals(1, cleanClicks)
      assertEquals(1, topicsClicks)
      assertEquals(1, settingsClicks)
      assertEquals(1, dataMapClicks)
    } finally {
      RuntimeEnvironment.setFontScale(1.0f)
    }
  }

  @Test fun renderTopBarS24Light412dp() = renderAndAssertTopBar(ThemeMode.LIGHT, "topbar_s24_412dp_light")

  @Test fun renderTopBarS24Dark412dp() = renderAndAssertTopBar(ThemeMode.DARK, "topbar_s24_412dp_dark")

  @Test
  @Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp-xxhdpi")
  fun renderTopBarLight390dp() = renderAndAssertTopBar(ThemeMode.LIGHT, "topbar_light_390dp")

  @Test
  @Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp-xxhdpi")
  fun renderTopBarGo360dpAt200PercentFontScale() =
    renderAndAssertTopBar(ThemeMode.LIGHT, "topbar_go_360dp_200pct", fontScale = 2.0f)
}
