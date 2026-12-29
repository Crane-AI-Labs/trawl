package trawl.desktop.apps

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import java.io.File
import java.nio.file.Files
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import trawl.desktop.AppController
import trawl.desktop.Os
import trawl.desktop.Platform
import trawl.desktop.ResultRow
import trawl.desktop.Strings
import trawl.desktop.ThemeChoice
import trawl.desktop.runDesktopComposeUiTest
import trawl.desktop.t
import trawl.desktop.ui.Dir
import trawl.desktop.ui.Entry
import trawl.desktop.ui.Group
import trawl.desktop.ui.MainApps
import trawl.desktop.ui.MainScreen
import trawl.desktop.ui.MainUi
import trawl.desktop.ui.ResultNav
import trawl.desktop.ui.ResultsLayout
import trawl.desktop.ui.SunlightTheme
import trawl.desktop.ui.groupTitle

@OptIn(ExperimentalTestApi::class)
class MainWindowAppsTest {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val dirs = ArrayList<File>()
  private fun tmp(prefix: String = "trawl-main-apps"): File =
    Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  private val origLaunch = MainApps.launchHandler
  private val origReveal = MainApps.revealHandler
  private val origCopy = MainApps.copyPathHandler

  @BeforeTest fun setUp() {
    Strings.use(Locale.ENGLISH)
  }

  @AfterTest fun tearDown() {
    MainApps.launchHandler = origLaunch
    MainApps.revealHandler = origReveal
    MainApps.copyPathHandler = origCopy
    scope.cancel()
    dirs.forEach { it.deleteRecursively() }
  }

  private fun waitFor(what: String, ms: Long = 20_000, ok: () -> Boolean) {
    val end = System.currentTimeMillis() + ms
    while (System.currentTimeMillis() < end) {
      if (ok()) return
      Thread.sleep(40)
    }
    throw AssertionError("Timed out waiting for $what")
  }

  private fun makeFakeMacBundle(root: File, name: String, bundleId: String) {
    val contents = File(root, "$name.app/Contents").apply { mkdirs() }
    File(contents, "Info.plist").writeText(
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <plist version="1.0">
      <dict>
        <key>CFBundleDisplayName</key><string>$name</string>
        <key>CFBundleIdentifier</key><string>$bundleId</string>
      </dict>
      </plist>
      """.trimIndent(),
    )
  }

  private fun fakeCatalog(): AppCatalog {
    val appsDir = tmp("trawl-fake-apps")
    makeFakeMacBundle(appsDir, "Safari", "com.apple.Safari")
    makeFakeMacBundle(appsDir, "Calculator", "com.apple.calculator")
    makeFakeMacBundle(appsDir, "Notes", "com.apple.Notes")
    makeFakeMacBundle(appsDir, "Preview", "com.apple.Preview")
    makeFakeMacBundle(appsDir, "Photo Booth", "com.apple.PhotoBooth")
    makeFakeMacBundle(appsDir, "Visual Studio Code", "com.microsoft.VSCode")
    return AppCatalog(os = Os.MAC, rootsProvider = { listOf(appsDir) })
  }

  private fun controllerWithNotes(): AppController {
    val root = tmp("trawl-notes")
    File(root, "docs").mkdirs()
    File(root, "docs/safari-trip-notes.txt").writeText("Safari itinerary in Serengeti and Kruger National Park.")
    File(root, "docs/budget.txt").writeText("Quarterly family travel budget and packing list.")
    val c = AppController(tmp("trawl-data"), Platform.UserFolders(tmp(), tmp(), tmp()), logSink = {}, scope = scope)
    c.addFolder(root)
    waitFor("both notes indexed") { c.service.search("safari", KindFilter.ALL).hits.isNotEmpty() && c.service.search("budget", KindFilter.ALL).hits.isNotEmpty() }
    return c
  }

  private fun chipMatcher(label: String) =
    hasText(label) and SemanticsMatcher("radio chip") { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton }

  @Test fun mainAppsRulesAndPrecision() {
    val catalog = fakeCatalog()
    // Empty query on All (Recent) is strictly files-only
    assertTrue(MainApps.match(catalog, "", KindFilter.ALL, appsOnlyChip = false, hasDate = false, hasSimilar = false, hasSubType = false).isEmpty())
    assertTrue(MainApps.match(catalog, "   ", KindFilter.ALL, appsOnlyChip = false, hasDate = false, hasSimilar = false, hasSubType = false).isEmpty())

    // Active search on All surfaces strong prefix matches (<= 3) and rejects mid-word noise / generic kind words
    val saf = MainApps.match(catalog, "saf", KindFilter.ALL, appsOnlyChip = false, hasDate = false, hasSimilar = false, hasSubType = false)
    assertEquals(listOf("Safari"), saf.map { it.name })
    assertTrue(MainApps.match(catalog, "view", KindFilter.ALL, appsOnlyChip = false, hasDate = false, hasSimilar = false, hasSubType = false).isEmpty())
    assertTrue(MainApps.match(catalog, "photo", KindFilter.ALL, appsOnlyChip = false, hasDate = false, hasSimilar = false, hasSubType = false).isEmpty())

    // File-only chips, dates, Find Similar, subtypes suppress mixed apps
    assertTrue(MainApps.match(catalog, "saf", KindFilter.PHOTOS, appsOnlyChip = false, hasDate = false, hasSimilar = false, hasSubType = false).isEmpty())
    assertTrue(MainApps.match(catalog, "saf", KindFilter.ALL, appsOnlyChip = false, hasDate = true, hasSimilar = false, hasSubType = false).isEmpty())
    assertTrue(MainApps.match(catalog, "saf", KindFilter.ALL, appsOnlyChip = false, hasDate = false, hasSimilar = true, hasSubType = false).isEmpty())
    assertTrue(MainApps.match(catalog, "saf", KindFilter.ALL, appsOnlyChip = false, hasDate = false, hasSimilar = false, hasSubType = true).isEmpty())

    // Apps chip active: blank query returns full A-Z list; non-blank supports substring & acronym matching
    val allApps = MainApps.match(catalog, "", KindFilter.ALL, appsOnlyChip = true, hasDate = false, hasSimilar = false, hasSubType = false)
    assertEquals(listOf("Calculator", "Notes", "Photo Booth", "Preview", "Safari", "Visual Studio Code"), allApps.map { it.name })
    assertEquals(
      listOf("Visual Studio Code"),
      MainApps.match(catalog, "vsc", KindFilter.ALL, appsOnlyChip = true, hasDate = false, hasSimilar = false, hasSubType = false).map { it.name },
    )
    assertEquals(
      listOf("Preview"),
      MainApps.match(catalog, "view", KindFilter.ALL, appsOnlyChip = true, hasDate = false, hasSimilar = false, hasSubType = false).map { it.name },
    )

    // Inline type:app / type:apps overrides any chip and strips cleanly when switching tabs
    assertEquals(
      listOf("Calculator"),
      MainApps.match(catalog, "type:app calc", KindFilter.PHOTOS, appsOnlyChip = false, hasDate = false, hasSimilar = false, hasSubType = false).map { it.name },
    )
    assertEquals(
      6,
      MainApps.match(catalog, "type:apps", KindFilter.DOCUMENTS, appsOnlyChip = false, hasDate = false, hasSimilar = false, hasSubType = false).size,
    )
    assertEquals("saf", MainApps.stripAppsToken("type:app saf"))
    assertEquals("", MainApps.stripAppsToken("type:apps"))
    assertEquals("safari", MainApps.stripAppsToken("safari"))
  }

  @Test fun resultsLayoutPrependsAppsCleanly() {
    val catalog = fakeCatalog()
    val safari = catalog.searchMixed("saf").single().app
    val docFile = IndexedFile(42L, "file:///safari-notes.txt", "docs", "safari-notes.txt", FileKind.DOCUMENT, "text/plain", 120L, 1000L)
    val docRow = ResultRow(docFile, "Safari itinerary", null, null, strong = true)

    // Apps-only layout: flat rows, zero headers, O(1) lookup
    val only = ResultsLayout.buildAppsOnly(listOf(safari), cols = 3)
    assertEquals(listOf(Entry.App(safari)), only.entries)
    assertEquals(0, only.entryIndexOf(safari.syntheticId))
    assertEquals("Apps", groupTitle(Group.APPS))

    // Mixed layout: Apps header + App row + Documents header + Doc row (documents never sit under Apps header)
    val mixed = ResultsLayout.build(listOf(docRow), showWeak = false, cols = 3, apps = listOf(safari))
    assertEquals(
      listOf(Group.APPS to 1, Group.DOCUMENTS to 1),
      mixed.entries.filterIsInstance<Entry.Header>().map { it.group to it.count },
    )
    assertEquals(listOf(safari.syntheticId, 42L), mixed.ids)
    assertEquals(42L, ResultNav.move(mixed.sections, 3, safari.syntheticId, Dir.DOWN))
    assertEquals(safari.syntheticId, ResultNav.move(mixed.sections, 3, 42L, Dir.UP))
  }

  @Test fun filterBarRowSingleLineRecentsFilesOnlyAndAppsTabParity() = runDesktopComposeUiTest(width = 1120, height = 800) {
    val c = controllerWithNotes()
    val catalog = fakeCatalog()
    val ui = MainUi()
    val launched = ArrayList<AppEntry>()
    val copied = ArrayList<AppEntry>()
    MainApps.launchHandler = { launched += it; true }
    MainApps.revealHandler = { true }
    MainApps.copyPathHandler = { copied += it; true }

    setContent {
      SunlightTheme(ThemeChoice.LIGHT) {
        Box(Modifier.size(1120.dp, 800.dp)) {
          MainScreen(c, ui, appCatalog = catalog)
        }
      }
    }

    // Wait for Recent files to settle on All
    waitUntil(timeoutMillis = 15_000) {
      onAllNodes(hasContentDescription("safari-trip-notes.txt", substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    // 1. All 6 filter chips sit on ONE single non-wrapping horizontal row (same top y coordinate within 2 px)
    val allTop = onAllNodes(chipMatcher(t("filter_all")))[0].fetchSemanticsNode().boundsInRoot.top
    val appsTop = onAllNodes(chipMatcher(t("filter_apps")))[0].fetchSemanticsNode().boundsInRoot.top
    val docsTop = onAllNodes(chipMatcher(t("filter_documents")))[0].fetchSemanticsNode().boundsInRoot.top
    assertTrue(abs(allTop - appsTop) <= 2f, "Apps chip wrapped onto a second row: allTop=$allTop appsTop=$appsTop")
    assertTrue(abs(allTop - docsTop) <= 2f, "Documents chip wrapped onto a second row: allTop=$allTop docsTop=$docsTop")

    // 2. Blank All (Recent) is strictly files-only (zero apps)
    assertTrue(onAllNodesWithText("Calculator").fetchSemanticsNodes().isEmpty(), "Recent view must never show installed apps")
    assertTrue(onAllNodesWithText("Visual Studio Code").fetchSemanticsNodes().isEmpty(), "Recent view must never show installed apps")

    // 3. Active mixed search "Safari" on All surfaces Safari app at top + AppPreviewPane with ZERO Find similar / Remove from index
    c.setQuery("Safari")
    waitUntil(timeoutMillis = 15_000) {
      onAllNodesWithText("com.apple.Safari").fetchSemanticsNodes().isNotEmpty()
    }
    assertTrue(onAllNodesWithText(t("action_open")).fetchSemanticsNodes().isNotEmpty())
    assertTrue(onAllNodesWithText(t("action_show_folder")).fetchSemanticsNodes().isNotEmpty())
    assertTrue(onAllNodesWithText(t("action_copy_path")).fetchSemanticsNodes().isNotEmpty())
    assertTrue(onAllNodesWithText(t("action_find_similar")).fetchSemanticsNodes().isEmpty(), "App preview must NEVER show Find similar")
    assertTrue(onAllNodesWithText(t("action_remove_from_index")).fetchSemanticsNodes().isEmpty(), "App preview must NEVER show Remove from index")

    // Pressing Enter while search box has focus launches selected top app (Safari)
    ui.focusSearch()
    waitForIdle()
    onAllNodes(hasContentDescription(t("search_hint")))[0].performKeyInput { pressKey(Key.Enter) }
    waitFor("Safari launch invoked") { launched.any { it.name == "Safari" } }
    assertEquals(listOf("Safari"), launched.map { it.name })

    // Clicking Copy path in AppPreviewPane copies Safari's bundle path
    onNodeWithText(t("action_copy_path")).performClick()
    waitForIdle()
    assertEquals(listOf("Safari"), copied.map { it.name })

    // 4. Clicking Apps chip shows full A-Z installed apps (with empty query) and hides files + file-only controls
    c.setQuery("")
    onAllNodes(chipMatcher(t("filter_apps")))[0].performClick()
    waitUntil(timeoutMillis = 10_000) {
      onAllNodesWithText("com.apple.calculator").fetchSemanticsNodes().isNotEmpty()
    }
    onAllNodes(chipMatcher(t("filter_apps")))[0].assertIsSelected()
    assertTrue(onAllNodes(hasContentDescription("Visual Studio Code", substring = true)).fetchSemanticsNodes().isNotEmpty())
    assertTrue(onAllNodes(hasContentDescription("budget.txt", substring = true)).fetchSemanticsNodes().isEmpty(), "Apps tab must hide file rows")
    assertTrue(onAllNodesWithText(t("date_any_time")).fetchSemanticsNodes().isEmpty(), "Apps tab hides irrelevant Date chip")
    assertTrue(onAllNodesWithText(t("action_find_similar")).fetchSemanticsNodes().isEmpty(), "Apps tab must never show Find similar")

    // 5. Clicking All chip exits Apps tab cleanly back to files
    onAllNodes(chipMatcher(t("filter_all")))[0].performClick()
    waitUntil(timeoutMillis = 10_000) {
      onAllNodes(hasContentDescription("budget.txt", substring = true)).fetchSemanticsNodes().isNotEmpty()
    }
    assertFalse(ui.appsOnlyChip)

    // 6. Typing inline `type:app vsc` activates Apps mode & finds Visual Studio Code
    c.setQuery("type:app vsc")
    waitUntil(timeoutMillis = 10_000) {
      onAllNodesWithText("com.microsoft.VSCode").fetchSemanticsNodes().isNotEmpty()
    }
    onAllNodes(chipMatcher(t("filter_apps")))[0].assertIsSelected()
    assertTrue(onAllNodesWithText(t("action_find_similar")).fetchSemanticsNodes().isEmpty())
  }

  @Test fun renderMainWindowAppsVisualProofsWhenRequested() {
    val outDirProp = System.getenv("TRAWL_MAIN_APPS_SHOTS_DIR")?.takeIf { it.isNotBlank() } ?: return
    val outDir = File(outDirProp).apply { mkdirs() }
    val c = controllerWithNotes()
    val realCatalog = AppCatalog.shared
    // Warm real macOS app catalog + top icons before rendering so screenshots show crisp real NSWorkspace icons.
    runBlocking {
      val topApps = (realCatalog.search("", limit = 15, includeAllOnBlank = true) + realCatalog.searchMixed("Safari", limit = 3))
        .map { it.app }
        .distinctBy { it.path }
      for (app in topApps) {
        AppIconCache.loadSuspend(app, sizePx = 128)
      }
    }

    fun capture(name: String, theme: ThemeChoice, width: Int, height: Int, query: String, appsOnlyChip: Boolean, waitText: String) {
      runDesktopComposeUiTest(width = width, height = height) {
        val ui = MainUi().apply { this.appsOnlyChip = appsOnlyChip }
        c.setQuery(query)
        setContent {
          SunlightTheme(theme) {
            Surface(Modifier.size(width.dp, height.dp), color = MaterialTheme.colorScheme.background) {
              MainScreen(c, ui, appCatalog = realCatalog)
            }
          }
        }
        waitUntil(timeoutMillis = 15_000) {
          onAllNodesWithText(waitText, substring = true).fetchSemanticsNodes().isNotEmpty() ||
            onAllNodes(hasContentDescription(waitText, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
        val img = onRoot().captureToImage().toAwtImage()
        ImageIO.write(img, "png", File(outDir, name))
      }
    }

    val firstAppName = realCatalog.search("", limit = 1, includeAllOnBlank = true).firstOrNull()?.app?.name ?: t("filter_apps")
    capture("main-apps-tab-light.png", ThemeChoice.LIGHT, 1120, 800, "", appsOnlyChip = true, waitText = firstAppName)
    capture("main-apps-tab-dark.png", ThemeChoice.DARK, 1120, 800, "", appsOnlyChip = true, waitText = firstAppName)
    capture("main-mixed-safari-light.png", ThemeChoice.LIGHT, 1120, 800, "Safari", appsOnlyChip = false, waitText = "com.apple.Safari")
    capture("main-mixed-safari-dark.png", ThemeChoice.DARK, 1120, 800, "Safari", appsOnlyChip = false, waitText = "com.apple.Safari")
    capture("main-compact-720-light.png", ThemeChoice.LIGHT, 720, 560, "", appsOnlyChip = false, waitText = "safari-trip-notes.txt")
  }
}
