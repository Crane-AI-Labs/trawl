package com.craneai.findr.quick

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.craneai.findr.R
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.PrivateLook
import com.craneai.findr.core.SearchHit
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.PreviewBlur
import com.craneai.findr.ui.settings.QuickWidgetDiscoveryCard
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.ThemeMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
 * Verifies Android Home-Screen Widget v2 (4x1 & 4x2), distinct PendingIntent routing with EXTRA_INITIAL_FILTER,
 * Concept 2B Floating Overlay (frameless header, kind chips, 1-tap Share, Full app, zero "Offline" badge),
 * and Settings 1-tap Native Pin Discovery Card (both supported & fallback modes).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp-xxhdpi")
class QuickWidgetAndOverlayTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private fun save(name: String) {
    val dir = File(System.getenv("WIDGET_V2_SHOTS_DIR") ?: "build/widget-v2-shots").also { it.mkdirs() }
    File(dir, "$name.png").outputStream().use {
      rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
    }
  }

  @Test fun widgetPendingIntentsCarryDistinctRequestCodesAndInitialFilters() {
    val ctx = RuntimeEnvironment.getApplication()
    val filters = listOf(
      KindFilter.ALL,
      KindFilter.PHOTOS,
      KindFilter.DOCUMENTS,
      KindFilter.AUDIO,
      KindFilter.SCREENSHOTS,
      KindFilter.VIDEOS,
    )
    val codes = filters.map { QuickSearchWidget.requestCodeFor(it) }
    assertEquals("Every widget tap target must use a unique requestCode", filters.size, codes.toSet().size)

    for (f in filters) {
      val pi = QuickSearchWidget.pendingIntentFor(ctx, f)
      val savedIntent = shadowOf(pi).savedIntent
      assertEquals(QuickSearchActivity.SOURCE_WIDGET, savedIntent.getStringExtra(QuickSearchActivity.EXTRA_SOURCE))
      assertEquals(f, QuickSearchActivity.parseInitialFilter(savedIntent))
    }
    assertEquals(KindFilter.ALL, QuickSearchActivity.parseInitialFilter(null))

    // Both 4x1 compact and 4x2 expanded RemoteViews must inflate cleanly
    val compact = QuickSearchWidget.buildCompactViews(ctx)
    val expanded = QuickSearchWidget.buildExpandedViews(ctx)
    assertEquals(R.layout.widget_quick_search, compact.layoutId)
    assertEquals(R.layout.widget_quick_search_expanded, expanded.layoutId)
    assertNotEquals(compact.layoutId, expanded.layoutId)
  }

  @Test fun widgetOptionsHeightThresholdSwitchesCompactAndExpandedCleanly() {
    assertFalse(QuickSearchWidget.isExpandedHeight(null))
    assertFalse(
      QuickSearchWidget.isExpandedHeight(
        Bundle().apply {
          putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 56)
          putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 80)
        },
      ),
    )
    assertTrue(
      QuickSearchWidget.isExpandedHeight(
        Bundle().apply {
          putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 112)
          putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 140)
        },
      ),
    )
  }

  private fun sampleHits(): List<SearchHit> = listOf(
    SearchHit(
      file = IndexedFile(1L, "fake://1", "DCIM/Camera/IMG_20261128_EBB_NBO.png", "IMG_20261128_EBB_NBO.png", FileKind.IMAGE, null, 240_000L, 1_760_000_000_000L),
      score = 9.5,
      snippet = "In photo: \u0001Boarding Pass\u0002 · Gate 4B · Entebbe",
      reason = MatchReason.WORDS,
    ),
    SearchHit(
      file = IndexedFile(2L, "fake://2", "Download/UgandaAirlines_Ticket_481.pdf", "UgandaAirlines_Ticket_481.pdf", FileKind.PDF, null, 410_000L, 1_759_900_000_000L),
      score = 8.7,
      snippet = "p. 1: Entebbe -> Nairobi · \u0001Boarding\u0002 confirmation",
      reason = MatchReason.WORDS,
    ),
    SearchHit(
      file = IndexedFile(3L, "fake://3", "Recordings/Travel_Agent_Call.m4a", "Travel_Agent_Call.m4a", FileKind.AUDIO, null, 820_000L, 1_759_800_000_000L),
      score = 7.9,
      snippet = "Spoken 0:18: your \u0001boarding pass\u0002 is ready",
      reason = MatchReason.WORDS,
    ),
  )

  private fun renderAndVerifyOverlay(mode: ThemeMode, shotName: String) {
    var chosenFilter: KindFilter? = null
    var sharedId: Long? = null
    var openedFullApp = false
    rule.setContent {
      FindrTheme(mode = mode) {
        val text = rememberTextFieldState("boarding pass")
        QuickSearchPanel(
          state = QuickUiState(
            query = "boarding pass",
            filter = KindFilter.PHOTOS,
            hits = sampleHits(),
            resultsQuery = "boarding pass",
          ),
          mode = QuickMode.SEARCH,
          text = text,
          reopen = 0,
          offerTile = false,
          onQuery = {},
          onFilter = { chosenFilter = it },
          onFocused = {},
          onTyping = {},
          onHitsDrawn = {},
          onResultsShown = {},
          onClose = {},
          onShare = { sharedId = it.id },
          onCopy = {},
          onOpen = {},
          onShowFolder = {},
          onMarkSensitive = { _, _ -> },
          onUnlock = {},
          onOpenFindr = { openedFullApp = true },
          onAddTile = {},
          onDeclineTile = {},
        )
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("quick-overlay-card", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("quick-frameless-header", useUnmergedTree = true).assertIsDisplayed()
    // Initial typed text must survive frame-1 mount (clear button visible when query is non-empty)
    rule.onNodeWithTag("quick-clear-btn", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("quick-kind-chips", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("quick-chip-photos", useUnmergedTree = true).assertIsSelected()
    rule.onNodeWithTag("quick-overlay-footer", useUnmergedTree = true).assertIsDisplayed()
    // Strictly zero "Offline" badge inside the overlay footer
    assertEquals(0, rule.onAllNodesWithText("Offline", substring = true, ignoreCase = true, useUnmergedTree = true).fetchSemanticsNodes().size)

    save(shotName)

    rule.onNodeWithTag("quick-chip-documents", useUnmergedTree = true).performClick()
    assertEquals(KindFilter.DOCUMENTS, chosenFilter)

    rule.onNodeWithTag("quick-share-1", useUnmergedTree = true).performClick()
    assertEquals(1L, sharedId)

    rule.onNodeWithTag("quick-footer-full-app", useUnmergedTree = true).performClick()
    assertTrue(openedFullApp)
  }

  @Test fun renderAndVerifyOverlayLight() = renderAndVerifyOverlay(ThemeMode.LIGHT, "quick-overlay-v2-light")

  @Test fun renderAndVerifyOverlayDark() = renderAndVerifyOverlay(ThemeMode.DARK, "quick-overlay-v2-dark")

  @Test fun settingsDiscoveryCardRendersPinButtonAndGracefulFallback() {
    var pinned = false
    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        Box(Modifier.fillMaxSize().padding(16.dp)) {
          QuickWidgetDiscoveryCard(
            pinSupportedOverride = true,
            onRequestPinOverride = { pinned = true; true },
          )
        }
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("settings-quick-widget-card", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("settings-pin-widget-btn", useUnmergedTree = true).assertIsDisplayed().performClick()
    assertTrue(pinned)
    save("settings-widget-discovery-light")
  }

  @Test fun settingsDiscoveryCardShowsManualTipWhenLauncherDisablesPinning() {
    rule.setContent {
      FindrTheme(mode = ThemeMode.DARK) {
        Box(Modifier.fillMaxSize().padding(16.dp)) {
          QuickWidgetDiscoveryCard(pinSupportedOverride = false)
        }
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("settings-pin-manual-hint", useUnmergedTree = true).assertIsDisplayed()
    save("settings-widget-discovery-fallback-dark")
  }

  @Test fun blurredPrivateHitRevealsOnTapAndMasksSnippetInsteadOfOpening() {
    var opened = false
    var denied = false
    val privatePhoto = IndexedFile(
      id = 77L,
      uri = "fake://77",
      relativePath = "DCIM/Private/IMG_77.jpg",
      name = "IMG_77.jpg",
      kind = FileKind.IMAGE,
      mimeType = "image/jpeg",
      sizeBytes = 120_000L,
      modifiedMillis = 1_760_000_000_000L,
      looksPrivate = PrivateLook.THRESHOLD + 0.2f,
    )
    val hit = SearchHit(
      file = privatePhoto,
      score = 9.0,
      snippet = "In photo: \u0001Secret Receipt\u0002 12345",
      reason = MatchReason.WORDS,
    )
    var allowReveal = false
    val blur = PreviewBlur(
      enabled = true,
      allowReveal = { allowReveal },
      onDenied = { denied = true },
    )
    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        CompositionLocalProvider(LocalPreviewBlur provides blur) {
          val text = rememberTextFieldState("receipt")
          QuickSearchPanel(
            state = QuickUiState(query = "receipt", filter = KindFilter.PHOTOS, hits = listOf(hit), resultsQuery = "receipt"),
            mode = QuickMode.SEARCH,
            text = text,
            reopen = 0,
            offerTile = false,
            onQuery = {},
            onFilter = {},
            onFocused = {},
            onTyping = {},
            onHitsDrawn = {},
            onResultsShown = {},
            onClose = {},
            onShare = {},
            onCopy = {},
            onOpen = { opened = true },
            onShowFolder = {},
            onMarkSensitive = { _, _ -> },
            onUnlock = {},
            onOpenFindr = {},
            onAddTile = {},
            onDeclineTile = {},
          )
        }
      }
    }
    rule.waitForIdle()
    // While blurred, OCR snippet & path must be masked (never leaked)
    assertEquals(0, rule.onAllNodesWithText("Secret Receipt", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size)
    assertEquals(0, rule.onAllNodesWithText("DCIM/Private", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size)
    assertTrue(blur.hides(privatePhoto))

    // Tap while keyguard denies reveal -> calls onDenied, does NOT reveal and does NOT open!
    rule.onNodeWithTag("quick-open-77", useUnmergedTree = true).performClick()
    rule.waitForIdle()
    assertTrue(denied)
    assertFalse("Tapping blurred hit while locked must NEVER open external app", opened)
    assertTrue(blur.hides(privatePhoto))

    // Unlock allowReveal -> first tap reveals (does NOT open), second tap opens!
    allowReveal = true
    rule.onNodeWithTag("quick-open-77", useUnmergedTree = true).performClick()
    rule.waitForIdle()
    assertFalse("First tap on blurred hit must reveal, not immediately open", opened)
    assertFalse(blur.hides(privatePhoto))

    rule.onNodeWithTag("quick-open-77", useUnmergedTree = true).performClick()
    rule.waitForIdle()
    assertTrue("Second tap after reveal should open normally", opened)
  }

  @Test
  @Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp-xxhdpi")
  fun quickResultRowStacksShareBelowAt200PercentFontScale() {
    RuntimeEnvironment.setFontScale(2.0f)
    try {
      rule.setContent {
        FindrTheme(mode = ThemeMode.LIGHT) {
          val text = rememberTextFieldState("boarding pass")
          QuickSearchPanel(
            state = QuickUiState(query = "boarding pass", filter = KindFilter.PHOTOS, hits = sampleHits(), resultsQuery = "boarding pass"),
            mode = QuickMode.SEARCH,
            text = text,
            reopen = 0,
            offerTile = false,
            onQuery = {},
            onFilter = {},
            onFocused = {},
            onTyping = {},
            onHitsDrawn = {},
            onResultsShown = {},
            onClose = {},
            onShare = {},
            onCopy = {},
            onOpen = {},
            onShowFolder = {},
            onMarkSensitive = { _, _ -> },
            onUnlock = {},
            onOpenFindr = {},
            onAddTile = {},
            onDeclineTile = {},
          )
        }
      }
      rule.waitForIdle()
      val openBounds = rule.onNodeWithTag("quick-open-1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
      val shareBounds = rule.onNodeWithTag("quick-share-1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
      assertTrue(
        "At 200% fontScale, Share pill (${shareBounds.top}) must stack below openPart (${openBounds.bottom})",
        shareBounds.top >= openBounds.bottom - 2f,
      )
      save("quick-overlay-v2-go360-200pct")
    } finally {
      RuntimeEnvironment.setFontScale(1.0f)
    }
  }

  private fun verifyCalcOverlay(query: String, expectedFormatted: String, expectedCopy: String, mode: ThemeMode, shotName: String?) {
    var copiedValue: String? = null
    rule.setContent {
      FindrTheme(mode = mode) {
        val text = rememberTextFieldState(query)
        QuickSearchPanel(
          state = QuickUiState(query = query, filter = KindFilter.ALL, hits = emptyList(), nothingFound = true, resultsQuery = query),
          mode = QuickMode.SEARCH,
          text = text,
          reopen = 0,
          offerTile = false,
          onQuery = {},
          onFilter = {},
          onFocused = {},
          onTyping = {},
          onHitsDrawn = {},
          onResultsShown = {},
          onClose = {},
          onShare = {},
          onCopy = {},
          onOpen = {},
          onShowFolder = {},
          onMarkSensitive = { _, _ -> },
          onUnlock = {},
          onOpenFindr = {},
          onAddTile = {},
          onDeclineTile = {},
          onCopyCalc = { copiedValue = it },
        )
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("quick-calc-card", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("quick-calc-result", useUnmergedTree = true).assertTextEquals(expectedFormatted)
    // Nothing-found error message must be suppressed when an instant answer card is shown
    assertEquals(0, rule.onAllNodesWithText("Nothing found", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size)
    if (shotName != null) save(shotName)

    rule.onNodeWithTag("quick-calc-copy", useUnmergedTree = true).performClick()
    rule.waitForIdle()
    assertEquals(expectedCopy, copiedValue)
    val cm = RuntimeEnvironment.getApplication().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    assertEquals(expectedCopy, cm.primaryClip?.getItemAt(0)?.text?.toString())
  }

  @Test fun inlineCalculatorPercentCardAndCopyInLightMode() =
    verifyCalcOverlay("18% of 450000", "81,000", "81000", ThemeMode.LIGHT, "quick-overlay-calc-light")

  @Test fun inlineCalculatorUnitAndTempConversionInDarkMode() {
    verifyCalcOverlay("100 km to miles", "62.14 mi", "62.14 mi", ThemeMode.DARK, "quick-overlay-calc-dark")
  }

  @Test fun inlineCalculatorTemperatureConversion() {
    verifyCalcOverlay("28 C to F", "82.4 °F", "82.4 °F", ThemeMode.LIGHT, null)
  }

  @Test fun plainYearNumberDoesNotTriggerCalculatorCard() {
    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        val text = rememberTextFieldState("2026")
        QuickSearchPanel(
          state = QuickUiState(query = "2026", filter = KindFilter.ALL, hits = emptyList(), resultsQuery = "2026"),
          mode = QuickMode.SEARCH,
          text = text,
          reopen = 0,
          offerTile = false,
          onQuery = {},
          onFilter = {},
          onFocused = {},
          onTyping = {},
          onHitsDrawn = {},
          onResultsShown = {},
          onClose = {},
          onShare = {},
          onCopy = {},
          onOpen = {},
          onShowFolder = {},
          onMarkSensitive = { _, _ -> },
          onUnlock = {},
          onOpenFindr = {},
          onAddTile = {},
          onDeclineTile = {},
        )
      }
    }
    rule.waitForIdle()
    assertEquals(0, rule.onAllNodesWithTag("quick-calc-card", useUnmergedTree = true).fetchSemanticsNodes().size)
  }
}
