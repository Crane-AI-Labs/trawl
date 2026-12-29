package trawl.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skia.EncodedImageFormat
import org.json.JSONObject
import trawl.desktop.TestImageComposeScene as ImageComposeScene
import trawl.desktop.ui.App
import trawl.desktop.ui.FirstRunScreen
import trawl.desktop.ui.LanguagePage
import trawl.desktop.ui.MainScreen
import trawl.desktop.ui.ProvideLayoutDirection
import trawl.desktop.ui.QuickTourDialog
import trawl.desktop.ui.SettingsScreen
import trawl.desktop.ui.SunlightTheme

@OptIn(ExperimentalComposeUiApi::class, ExperimentalTestApi::class)
class QuickTourAndFirstRunTest {
  private val outDir: File =
    (System.getenv("TRAWL_ONBOARDING_PREVIEW_DIR") ?: System.getProperty("trawl.onboarding.preview.dir"))
      ?.takeIf { it.isNotBlank() }
      ?.let(::File)
      ?: File("build/shots/onboarding-preview")

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val dirs = ArrayList<File>()
  private fun tmp(): File = Files.createTempDirectory("trawl-onboarding-test").toFile().canonicalFile.also { dirs += it }

  @AfterTest
  fun clean() {
    LanguagePage.pending = true
    scope.cancel()
    dirs.forEach { it.deleteRecursively() }
    Strings.use(Locale.ENGLISH)
  }

  private fun userFoldersIn(root: File): Platform.UserFolders {
    val home = File(root, "home").apply { mkdirs() }
    return Platform.UserFolders(
      pictures = File(home, "Pictures").apply { mkdirs() },
      documents = File(home, "Documents").apply { mkdirs() },
      downloads = File(home, "Downloads").apply { mkdirs() },
      videos = File(home, "Movies").apply { mkdirs() },
      music = File(home, "Music").apply { mkdirs() },
    )
  }

  private fun controllerIn(root: File, data: File = File(root, "data").apply { mkdirs() }): AppController =
    AppController(
      dataDir = data,
      userFolders = userFoldersIn(root),
      logSink = {},
      scope = scope,
    )

  private fun renderPng(
    fileName: String,
    theme: ThemeChoice,
    width: Int = 1120,
    height: Int = 800,
    content: @Composable () -> Unit,
  ): File {
    Strings.use(Locale.ENGLISH)
    outDir.mkdirs()
    val scene = ImageComposeScene(width = width, height = height, density = Density(1f)) {
      SunlightTheme(theme) {
        ProvideLayoutDirection(null) {
          Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() }
        }
      }
    }
    return try {
      var t = 0L
      repeat(14) {
        t += 16_000_000L
        scene.render(t)
      }
      val bytes = scene.render(t + 16_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes
      assertTrue(bytes.size > 8_000, "$fileName rendered (${bytes.size} bytes)")
      File(outDir, fileName).apply { writeBytes(bytes) }
    } finally {
      scene.close()
    }
  }

  @Test
  fun skipForNowCompletesFirstRunAndOpensQuickTourOnce() = runDesktopComposeUiTest(width = 1120, height = 800) {
    Strings.use(Locale.ENGLISH)
    LanguagePage.pending = false
    val root = tmp()
    val data = File(root, "data").apply { mkdirs() }
    val c = controllerIn(root, data)
    try {
      assertEquals(Screen.FIRST_RUN, c.screen.value)
      assertFalse(c.tourOpen.value)
      setContent {
        SunlightTheme(ThemeChoice.LIGHT) {
          ProvideLayoutDirection(null) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
              FirstRunScreen(c)
            }
          }
        }
      }
      onNodeWithTag("firstrun_skip").assertIsDisplayed().performClick()
      waitForIdle()

      assertEquals(Screen.MAIN, c.screen.value)
      assertTrue(c.settings.value.onboarded, "Skip for now must mark onboarded = true")
      assertTrue(c.settings.value.folders.isEmpty(), "Skip for now leaves watched folders empty")
      assertEquals(false, c.settings.value.tourDismissed, "Fresh first-run arms tourDismissed = false")
      assertTrue(c.tourOpen.value, "Quick Tour opens automatically once after fresh first-run")

      val persisted = SettingsStore(data).load()
      assertTrue(persisted.onboarded)
      assertEquals(false, persisted.tourDismissed)
    } finally {
      c.close()
    }
  }

  @Test
  fun upgradedExistingUserNeverSeesAutoTour() {
    val root = tmp()
    val data = File(root, "data").apply { mkdirs() }
    // Simulate a pre-tour settings.json with onboarded=true and no tourDismissed key at all.
    File(data, "settings.json").writeText(
      JSONObject()
        .put("onboarded", true)
        .put("folders", emptyList<String>())
        .toString(2),
    )
    val c = controllerIn(root, data)
    try {
      assertEquals(Screen.MAIN, c.screen.value)
      assertNull(c.settings.value.tourDismissed, "Legacy upgraded user keeps tourDismissed = null")
      assertFalse(c.tourOpen.value, "Upgraded existing users must NEVER see Quick Tour automatically")
    } finally {
      c.close()
    }
  }

  @Test
  fun quickTourWalkthroughAndDontShowAgainPersistsAcrossRestart() = runDesktopComposeUiTest(width = 1120, height = 800) {
    Strings.use(Locale.ENGLISH)
    LanguagePage.pending = false
    val root = tmp()
    val data = File(root, "data").apply { mkdirs() }
    val c = controllerIn(root, data)
    try {
      c.skipFirstRun()
      assertTrue(c.tourOpen.value)
      setContent { App(c) }
      waitForIdle()

      // Card 1: Find anything from anywhere
      onNodeWithTag("quick_tour_dialog").assertIsDisplayed()
      onNodeWithText("1 of 4").assertIsDisplayed()
      onNodeWithText("Find anything from anywhere").assertIsDisplayed()

      // Card 2: Search the way you think
      onNodeWithTag("quick_tour_next").performClick()
      waitForIdle()
      onNodeWithText("2 of 4").assertIsDisplayed()
      onNodeWithText("Search the way you think").assertIsDisplayed()
      onNodeWithText("beach sunset").assertIsDisplayed()
      onNodeWithText("rent receipt").assertIsDisplayed()

      // Card 3: 100% private. Works offline.
      onNodeWithTag("quick_tour_next").performClick()
      waitForIdle()
      onNodeWithText("3 of 4").assertIsDisplayed()
      onNodeWithText("100% private. Works offline.").assertIsDisplayed()

      // Back -> Card 2 -> Next -> Card 3 -> Next -> Card 4
      onNodeWithTag("quick_tour_back").performClick()
      waitForIdle()
      onNodeWithText("2 of 4").assertIsDisplayed()
      onNodeWithTag("quick_tour_next").performClick()
      waitForIdle()
      onNodeWithTag("quick_tour_next").performClick()
      waitForIdle()

      // Card 4: Connect your AI apps (Optional)
      onNodeWithText("4 of 4").assertIsDisplayed()
      onNodeWithText("Connect your AI apps (Optional)").assertIsDisplayed()
      onNodeWithText("Off by default").assertIsDisplayed()

      // Done (Don't show again is checked by default) -> persists tourDismissed = true
      onNodeWithTag("quick_tour_done").performClick()
      waitForIdle()

      assertFalse(c.tourOpen.value)
      assertEquals(true, c.settings.value.tourDismissed)
    } finally {
      c.close()
    }

    // Reopen a fresh controller from the same dataDir: tour stays dismissed
    val reloaded = controllerIn(root, data)
    try {
      assertEquals(true, reloaded.settings.value.tourDismissed)
      assertFalse(reloaded.tourOpen.value, "Dismissed tour must stay dismissed across restart")
    } finally {
      reloaded.close()
    }
  }

  @Test
  fun quickTourSkipHonorsUncheckedDontShowAgain() = runDesktopComposeUiTest(width = 1120, height = 800) {
    Strings.use(Locale.ENGLISH)
    LanguagePage.pending = false
    val root = tmp()
    val data = File(root, "data").apply { mkdirs() }
    val c = controllerIn(root, data)
    try {
      c.skipFirstRun()
      setContent { App(c) }
      waitForIdle()

      // Uncheck "Don't show again", then click "Skip tour" -> keeps tourDismissed = false
      onNodeWithTag("quick_tour_dont_show_again").performClick()
      waitForIdle()
      onNodeWithTag("quick_tour_skip").performClick()
      waitForIdle()

      assertFalse(c.tourOpen.value)
      assertEquals(false, c.settings.value.tourDismissed)
    } finally {
      c.close()
    }

    val reloaded = controllerIn(root, data)
    try {
      assertEquals(false, reloaded.settings.value.tourDismissed)
      assertTrue(reloaded.tourOpen.value, "Unchecking Don't show again re-shows tour on next launch")
    } finally {
      reloaded.close()
    }
  }

  @Test
  fun aboutPaneShowQuickTourReopensDialog() = runDesktopComposeUiTest(width = 1120, height = 800) {
    Strings.use(Locale.ENGLISH)
    LanguagePage.pending = false
    val root = tmp()
    val data = File(root, "data").apply { mkdirs() }
    SettingsStore(data).save(Settings(onboarded = true, tourDismissed = true))
    val c = controllerIn(root, data)
    try {
      assertFalse(c.tourOpen.value)
      setContent {
        SunlightTheme(ThemeChoice.LIGHT) {
          ProvideLayoutDirection(null) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
              SettingsScreen(c, rememberScrollState())
            }
          }
        }
      }
      onNodeWithText("About").performClick()
      waitForIdle()
      onNodeWithText("Show quick tour").assertIsDisplayed().performClick()
      waitForIdle()
      assertTrue(c.tourOpen.value, "Settings -> About -> Show quick tour must open QuickTourDialog")
    } finally {
      c.close()
    }
  }

  @Test
  fun renderUpdatedOnboardingAndTourPreviews() {
    LanguagePage.pending = false
    val root = tmp()
    val cFirst = controllerIn(root, File(root, "data-first").apply { mkdirs() })
    val cMain = controllerIn(root, File(root, "data-main").apply { mkdirs() }).apply { skipFirstRun() }
    try {
      // Updated FirstRunScreen (with Skip for now) — 1120x800 Light & Dark + 720x560 compact check
      renderPng("firstrun-after-light.png", ThemeChoice.LIGHT, 1120, 800) { FirstRunScreen(cFirst) }
      renderPng("firstrun-after-dark.png", ThemeChoice.DARK, 1120, 800) { FirstRunScreen(cFirst) }
      renderPng("firstrun-after-compact-light.png", ThemeChoice.LIGHT, 720, 560) { FirstRunScreen(cFirst) }
      renderPng("firstrun-after-compact-dark.png", ThemeChoice.DARK, 720, 560) { FirstRunScreen(cFirst) }

      // QuickTourDialog Card 1 (Quick Panel + App Launcher) — 1120x800 Light & Dark over MainScreen
      renderPng("quick-tour-card1-light.png", ThemeChoice.LIGHT, 1120, 800) {
        Box(Modifier.fillMaxSize()) {
          MainScreen(cMain)
          QuickTourDialog(initialStep = 0, onDismiss = {})
        }
      }
      renderPng("quick-tour-card1-dark.png", ThemeChoice.DARK, 1120, 800) {
        Box(Modifier.fillMaxSize()) {
          MainScreen(cMain)
          QuickTourDialog(initialStep = 0, onDismiss = {})
        }
      }

      // QuickTourDialog Card 4 (Optional AI Agent Access — OFF by default) — 1120x800 Light & Dark + 720x560 compact check
      renderPng("quick-tour-card4-light.png", ThemeChoice.LIGHT, 1120, 800) {
        Box(Modifier.fillMaxSize()) {
          MainScreen(cMain)
          QuickTourDialog(initialStep = 3, onDismiss = {})
        }
      }
      renderPng("quick-tour-card4-dark.png", ThemeChoice.DARK, 1120, 800) {
        Box(Modifier.fillMaxSize()) {
          MainScreen(cMain)
          QuickTourDialog(initialStep = 3, onDismiss = {})
        }
      }
      renderPng("quick-tour-card4-compact-light.png", ThemeChoice.LIGHT, 720, 560) {
        Box(Modifier.fillMaxSize()) {
          MainScreen(cMain)
          QuickTourDialog(initialStep = 3, onDismiss = {})
        }
      }
    } finally {
      cFirst.close()
      cMain.close()
    }
  }
}
