package com.craneai.findr.apps

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.drawable.BitmapDrawable
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.craneai.findr.ui.common.AppIcon
import com.craneai.findr.ui.common.AppIconCache
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.SearchHit
import com.craneai.findr.quick.QuickMode
import com.craneai.findr.quick.QuickSearchPanel
import com.craneai.findr.quick.QuickUiState
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.ThemeMode
import java.io.File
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
 * Verifies real PackageManager metadata extraction (category + VIEW MIME families + own-package exclusion)
 * and Quick Search Overlay rendering of blended Semantic App + File hits in Light, Dark, and Go 360dp @ 200% fontScale.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp-xxhdpi")
class AppSearchUiAndScreenshotTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private fun save(name: String) {
    val dir = File(System.getenv("PARITY_SHOTS_DIR") ?: "build/app-search-shots").also { it.mkdirs() }
    File(dir, "$name.png").outputStream().use {
      rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
    }
  }

  @Test fun scanInstalledAppsExtractsOsCategoryAndDeclaredMimeCapabilitiesAndExcludesSelf() {
    val app = RuntimeEnvironment.getApplication()
    val spm = shadowOf(app.packageManager)

    fun registerApp(pkg: String, label: String, category: Int, updatedMs: Long, viewMime: String? = null) {
      val appInfo = ApplicationInfo().apply {
        packageName = pkg
        nonLocalizedLabel = label
        this.category = category
        flags = ApplicationInfo.FLAG_INSTALLED
        enabled = true
      }
      val pkgInfo = PackageInfo().apply {
        packageName = pkg
        applicationInfo = appInfo
        lastUpdateTime = updatedMs
      }
      val cn = ComponentName(pkg, "$pkg.MainActivity")
      val actInfo = ActivityInfo().apply {
        packageName = pkg
        name = cn.className
        nonLocalizedLabel = label
        exported = true
        enabled = true
        applicationInfo = appInfo
      }
      spm.installPackage(pkgInfo)
      spm.addOrUpdateActivity(actInfo)
      spm.addIntentFilterForActivity(
        cn,
        IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
      )
      if (viewMime != null) {
        val filter = IntentFilter(Intent.ACTION_VIEW).apply {
          addCategory(Intent.CATEGORY_DEFAULT)
          addDataScheme("content")
          addDataType(viewMime)
        }
        spm.addIntentFilterForActivity(cn, filter)
      }
    }

    registerApp(app.packageName, "Trawl", ApplicationInfo.CATEGORY_PRODUCTIVITY, 100L)
    registerApp("com.example.synth", "SynthLab", ApplicationInfo.CATEGORY_AUDIO, 555_000L, viewMime = "audio/*")
    registerApp("com.example.pdfreader", "PaperView", ApplicationInfo.CATEGORY_PRODUCTIVITY, 777_000L, viewMime = "application/pdf")

    val scanned = AndroidAppCatalog.scanInstalledApps(app)
    assertFalse("Own package must be excluded", scanned.any { it.packageName == app.packageName })

    val synth = scanned.first { it.packageName == "com.example.synth" }
    assertEquals("SynthLab", synth.name)
    assertEquals("Music & Audio", synth.categoryLabel)
    assertEquals(555_000L, synth.lastUpdateTimeMs)
    assertTrue("Expected category in profile: ${synth.semanticProfile}", "Music & Audio" in synth.semanticProfile)
    assertTrue("Expected audio capability in profile: ${synth.semanticProfile}", "Supports: Audio" in synth.semanticProfile)
    assertTrue(synth.semanticProfile.length <= AndroidAppCatalog.MAX_PROFILE_CHARS)

    val pdf = scanned.first { it.packageName == "com.example.pdfreader" }
    assertEquals("Productivity", pdf.categoryLabel)
    assertTrue("Expected PDF capability in profile: ${pdf.semanticProfile}", "Supports: PDF" in pdf.semanticProfile)
  }

  private fun sampleBlendedState(): QuickUiState {
    val flApp = AppSearchEntry(
      name = "FL Studio Mobile",
      packageName = "com.imageline.FLM",
      componentName = "com.imageline.FLM/.MainActivity",
      categoryLabel = "Music & Audio",
      semanticProfile = "FL Studio Mobile. Category: Music & Audio. Supports: Audio.",
    )
    val bandLab = AppSearchEntry(
      name = "BandLab",
      packageName = "com.bandlab.bandlab",
      componentName = "com.bandlab.bandlab/.MainActivity",
      categoryLabel = "Music & Audio",
      semanticProfile = "BandLab. Category: Music & Audio. Supports: Audio.",
    )
    val audioHit = SearchHit(
      file = IndexedFile(
        id = 10L,
        uri = "fake://10",
        relativePath = "Music/Studio_Bounce_128bpm.wav",
        name = "Studio_Bounce_128bpm.wav",
        kind = FileKind.AUDIO,
        mimeType = "audio/wav",
        sizeBytes = 8_400_000L,
        modifiedMillis = 1_760_000_000_000L,
      ),
      score = 8.4,
      snippet = "Recorded session: \u0001music production\u0002 drum stem",
      reason = MatchReason.MEANING,
    )
    return QuickUiState(
      query = "music production",
      filter = KindFilter.ALL,
      hits = listOf(audioHit),
      displayItems = listOf(
        QuickDisplayItem.App(flApp),
        QuickDisplayItem.App(bandLab),
        QuickDisplayItem.File(audioHit),
      ),
      resultsQuery = "music production",
    )
  }

  private fun renderBlendedOverlay(mode: ThemeMode, shotName: String) {
    var launchedPkg: String? = null
    rule.setContent {
      FindrTheme(mode = mode) {
        val text = rememberTextFieldState("music production")
        QuickSearchPanel(
          state = sampleBlendedState(),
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
          onOpenApp = { launchedPkg = it.packageName },
        )
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("quick-app-com.imageline.FLM", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("quick-app-com.bandlab.bandlab", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("quick-result-10", useUnmergedTree = true).assertIsDisplayed()
    assertEquals(0, rule.onAllNodesWithText("Offline", substring = true, ignoreCase = true, useUnmergedTree = true).fetchSemanticsNodes().size)

    save(shotName)

    rule.onNodeWithTag("quick-app-launch-com.imageline.FLM", useUnmergedTree = true).performClick()
    assertEquals("com.imageline.FLM", launchedPkg)
  }

  @Test fun renderBlendedQuickAppsLight() = renderBlendedOverlay(ThemeMode.LIGHT, "quick_apps_light")

  @Test fun renderBlendedQuickAppsDark() = renderBlendedOverlay(ThemeMode.DARK, "quick_apps_dark")

  @Test
  @Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp-xxhdpi")
  fun quickAppRowStacksOpenPillBelowAt200PercentFontScale() {
    RuntimeEnvironment.setFontScale(2.0f)
    try {
      rule.setContent {
        FindrTheme(mode = ThemeMode.LIGHT) {
          val text = rememberTextFieldState("music production")
          QuickSearchPanel(
            state = sampleBlendedState(),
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
      val infoBounds = rule.onNodeWithTag("quick-app-open-com.imageline.FLM", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
      val launchBounds = rule.onNodeWithTag("quick-app-launch-com.imageline.FLM", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
      assertTrue(
        "At 200% fontScale, Open pill (${launchBounds.top}) must stack below info row (${infoBounds.bottom})",
        launchBounds.top >= infoBounds.bottom - 2f,
      )
      save("quick_apps_go_360dp_200pct")
    } finally {
      RuntimeEnvironment.setFontScale(1.0f)
    }
  }

  @Test fun appIconUpdatesImmediatelyWhenPackageNameChangesInReusedSlot() {
    AppIconCache.clear()
    val app = RuntimeEnvironment.getApplication()
    val spm = shadowOf(app.packageManager)

    fun solidDrawable(color: Int): BitmapDrawable {
      val bmp = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
      bmp.eraseColor(color)
      return BitmapDrawable(app.resources, bmp)
    }

    val pkgA = "com.example.icon.red"
    val pkgB = "com.example.icon.blue"
    spm.setApplicationIcon(pkgA, solidDrawable(AndroidColor.RED))
    spm.setApplicationIcon(pkgB, solidDrawable(AndroidColor.BLUE))

    val currentPkg = mutableStateOf(pkgA)
    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        AppIcon(packageName = currentPkg.value, size = 40.dp, modifier = Modifier.testTag("slot-app-icon"))
      }
    }
    rule.waitUntil(timeoutMillis = 3_000L) {
      val bmp = rule.onNodeWithTag("slot-app-icon", useUnmergedTree = true).captureToImage().asAndroidBitmap()
      val c = bmp.getPixel(bmp.width / 2, bmp.height / 2)
      AndroidColor.red(c) > 200 && AndroidColor.blue(c) < 50
    }

    // Switch packageName in the exact same composition slot: MUST load blue icon, never stick on stale red!
    currentPkg.value = pkgB
    rule.waitUntil(timeoutMillis = 3_000L) {
      val bmp = rule.onNodeWithTag("slot-app-icon", useUnmergedTree = true).captureToImage().asAndroidBitmap()
      val c = bmp.getPixel(bmp.width / 2, bmp.height / 2)
      AndroidColor.blue(c) > 200 && AndroidColor.red(c) < 50
    }

    // Switching back to cached pkgA must immediately pick up cached red icon too
    currentPkg.value = pkgA
    rule.waitUntil(timeoutMillis = 3_000L) {
      val bmp = rule.onNodeWithTag("slot-app-icon", useUnmergedTree = true).captureToImage().asAndroidBitmap()
      val c = bmp.getPixel(bmp.width / 2, bmp.height / 2)
      AndroidColor.red(c) > 200 && AndroidColor.blue(c) < 50
    }

    // AppIconCache.evict removes only the target package
    AppIconCache.evict(pkgA)
    assertTrue(AppIconCache.get("$pkgA@${(40f * app.resources.displayMetrics.density).toInt()}") == null)
    AppIconCache.clear()
  }
}
