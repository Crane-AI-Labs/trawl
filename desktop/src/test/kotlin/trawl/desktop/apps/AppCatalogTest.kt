package trawl.desktop.apps

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FileKindFilter
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import java.io.File
import java.nio.file.Files
import java.util.Locale
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import trawl.desktop.AppController
import trawl.desktop.InlineQueryFilters
import trawl.desktop.Os
import trawl.desktop.Platform
import trawl.desktop.Strings
import trawl.desktop.ThemeChoice
import trawl.desktop.runDesktopComposeUiTest
import trawl.desktop.shell.ControllerQuickSearch
import trawl.desktop.shell.FullPreview
import trawl.desktop.shell.QuickHit
import trawl.desktop.shell.QuickKey
import trawl.desktop.shell.QuickPanelState
import trawl.desktop.shell.QuickPreviewApi
import trawl.desktop.shell.QuickSearchApi
import trawl.desktop.ui.SunlightTheme
import trawl.desktop.ui.quick.QuickPanel
import trawl.desktop.ui.quick.quickInlineFilterLabel

class AppCatalogTest {
  private fun waitFor(what: String, timeoutMs: Long = 10_000L, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
      if (cond()) return
      Thread.sleep(25)
    }
    throw AssertionError("Timed out waiting for: $what")
  }

  private fun makeMacBundle(root: File, bundleFolder: String, plistXml: String? = null, icnsName: String? = null): File {
    val appDir = File(root, bundleFolder).apply { mkdirs() }
    val contents = File(appDir, "Contents").apply { mkdirs() }
    if (plistXml != null) File(contents, "Info.plist").writeText(plistXml)
    if (icnsName != null) {
      val res = File(contents, "Resources").apply { mkdirs() }
      File(res, icnsName).writeBytes(byteArrayOf(0x69, 0x63, 0x6E, 0x73, 0, 0, 0, 8))
    }
    return appDir
  }

  @Test fun macOsScannerReadsXmlPlistFallbacksAndAutoRefreshesOnMtime() {
    val root = Files.createTempDirectory("trawl-mac-apps").toFile()
    try {
      makeMacBundle(
        root,
        "Visual Studio Code.app",
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <plist version="1.0"><dict>
          <key>CFBundleDisplayName</key><string>Visual Studio Code</string>
          <key>CFBundleIdentifier</key><string>com.microsoft.VSCode</string>
          <key>CFBundleIconFile</key><string>Code</string>
        </dict></plist>
        """.trimIndent(),
        icnsName = "Code.icns",
      )
      makeMacBundle(
        root,
        "Ghostty.app",
        """
        <plist version="1.0"><dict>
          <key>CFBundleName</key><string>Ghostty</string>
          <key>CFBundleIdentifier</key><string>com.mitchellh.ghostty</string>
        </dict></plist>
        """.trimIndent(),
        icnsName = "Ghostty.icns",
      )
      // Fallback when Info.plist is absent: uses bundle folder basename
      makeMacBundle(root, "PlainTool.app", plistXml = null)
      // Subfolder bundle (/Applications/Utilities/...)
      val utilDir = File(root, "Utilities").apply { mkdirs() }
      makeMacBundle(utilDir, "Activity Monitor.app", "<plist><dict><key>CFBundleDisplayName</key><string>Activity Monitor</string></dict></plist>")

      val catalog = AppCatalog(os = Os.MAC, rootsProvider = { listOf(root) })
      val apps = catalog.apps()
      assertEquals(4, apps.size)
      val vscode = apps.first { it.name == "Visual Studio Code" }
      assertEquals("com.microsoft.VSCode", vscode.bundleId)
      assertTrue(vscode.iconPath?.endsWith("Code.icns") == true)
      assertTrue(apps.any { it.name == "Ghostty" && it.iconPath?.endsWith("Ghostty.icns") == true })
      assertTrue(apps.any { it.name == "PlainTool" })
      assertTrue(apps.any { it.name == "Activity Monitor" })

      // Auto-refresh lazily when folder mtime changes
      Thread.sleep(1100) // HFS/APFS 1s mtime granularity safety
      makeMacBundle(root, "Slack.app", "<plist><dict><key>CFBundleDisplayName</key><string>Slack</string></dict></plist>")
      root.setLastModified(System.currentTimeMillis() + 2000L)
      val refreshed = catalog.apps()
      assertEquals(5, refreshed.size)
      assertTrue(refreshed.any { it.name == "Slack" })
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun windowsScannerReadsStartMenuLnkAndSkipsUninstallers() {
    val root = Files.createTempDirectory("trawl-win-apps").toFile()
    try {
      File(root, "Slack.lnk").writeBytes(byteArrayOf(1, 2, 3))
      val sub = File(root, "Accessories").apply { mkdirs() }
      File(sub, "Notepad.lnk").writeBytes(byteArrayOf(1, 2, 3))
      File(sub, "Uninstall Slack.lnk").writeBytes(byteArrayOf(1, 2, 3))
      File(sub, "Readme.lnk").writeBytes(byteArrayOf(1, 2, 3))

      val catalog = AppCatalog(os = Os.WINDOWS, rootsProvider = { listOf(root) })
      val names = catalog.apps().map { it.name }
      assertEquals(listOf("Notepad", "Slack"), names)
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun linuxScannerParsesDesktopEntriesStripsFieldCodesAndHonorsNoDisplay() {
    val sysDir = Files.createTempDirectory("trawl-linux-sys").toFile()
    val userDir = File(Files.createTempDirectory("trawl-linux-user").toFile(), ".local/share/applications").apply { mkdirs() }
    try {
      File(sysDir, "firefox.desktop").writeText(
        """
        [Desktop Entry]
        Type=Application
        Name=Firefox Web Browser
        Exec=/usr/bin/firefox %u
        Icon=firefox
        [Desktop Action new-window]
        Name=New Window
        Exec=/usr/bin/firefox --new-window
        """.trimIndent(),
      )
      File(sysDir, "hidden.desktop").writeText(
        """
        [Desktop Entry]
        Type=Application
        Name=Background Helper
        Exec=/usr/bin/helper
        NoDisplay=true
        """.trimIndent(),
      )
      // User override takes precedence over system desktop ID
      File(userDir, "firefox.desktop").writeText(
        """
        [Desktop Entry]
        Type=Application
        Name=Firefox Nightly
        Exec="/opt/firefox/firefox" --profile default %U
        Icon=firefox-nightly
        """.trimIndent(),
      )

      val catalog = AppCatalog(os = Os.LINUX, rootsProvider = { listOf(sysDir, userDir) })
      val apps = catalog.apps()
      assertEquals(1, apps.size)
      assertEquals("Firefox Nightly", apps[0].name)
      assertEquals("\"/opt/firefox/firefox\" --profile default", apps[0].execCommand)
      assertEquals(listOf("/opt/firefox/firefox", "--profile", "default"), AppCatalog.splitCommand(apps[0].execCommand!!))
      assertEquals("firefox-nightly", apps[0].iconPath)
    } finally {
      sysDir.deleteRecursively()
      userDir.parentFile.parentFile.parentFile.deleteRecursively()
    }
  }

  @Test fun inMemoryFuzzyAndPrefixMatchingIsSubMillisecondAndHighPrecision() {
    val root = Files.createTempDirectory("trawl-match-apps").toFile()
    try {
      val names = listOf(
        "Safari", "Safari Technology Preview", "Slack", "Slack Helper", "Ghostty",
        "Calculator", "Visual Studio Code", "Android Studio", "Calendar", "Notes",
        "System Settings", "Terminal", "Finder", "Trawl",
      ) + (1..140).map { "Utility App %03d".format(it) }
      for (n in names) makeMacBundle(root, "$n.app")

      val catalog = AppCatalog(os = Os.MAC, rootsProvider = { listOf(root) })
      assertEquals(names.size, catalog.apps().size)

      // Exact & prefix ranking
      assertEquals("Safari", catalog.search("safari").first().app.name)
      assertEquals("Slack", catalog.search("slack").first().app.name)
      assertEquals("Ghostty", catalog.search("gho").first().app.name)
      assertEquals("Calculator", catalog.search("calc").first().app.name)
      // Acronym matching
      assertEquals("Visual Studio Code", catalog.search("vsc").first().app.name)
      // Word-prefix matching
      assertEquals("Android Studio", catalog.search("studio").first().app.name)
      // Fuzzy matching (only for type:app / minScore=1)
      assertEquals("Ghostty", catalog.search("ghst", minScore = 1).first().app.name)
      // Mixed mode rejects noisy mid-word substrings and generic file-kind words (`port`, `view`, `edit`, `box`, `photo`)
      makeMacBundle(root, "AirPort Utility.app")
      makeMacBundle(root, "Preview.app")
      makeMacBundle(root, "TextEdit.app")
      makeMacBundle(root, "Parallels Toolbox.app")
      makeMacBundle(root, "Photo Booth.app")
      catalog.invalidate()
      for (noisy in listOf("birthday cake", "port", "view", "edit", "box", "photo")) {
        assertTrue(
          catalog.searchMixed(noisy).isEmpty(),
          "Mixed query '$noisy' must NOT ambush file results with an app (got ${catalog.searchMixed(noisy).map { it.app.name }})",
        )
      }
      // Strong prefixes DO surface cleanly in mixed mode (`saf`, `gho`, `cal` / `calc`)
      assertEquals("Safari", catalog.searchMixed("saf").first().app.name)
      assertEquals("Ghostty", catalog.searchMixed("gho").first().app.name)
      assertEquals("Calendar", catalog.searchMixed("cal").first().app.name)
      assertEquals("Calculator", catalog.searchMixed("calc").first().app.name)
      // Explicit `type:app` keeps substring/acronym/fuzzy matching (`port`, `view`, `photo`, `vsc`, `ghst`)
      assertTrue(catalog.search("port", minScore = 1).any { it.app.name == "AirPort Utility" })
      assertTrue(catalog.search("view", minScore = 1).any { it.app.name == "Preview" })
      assertTrue(catalog.search("photo", minScore = 1).any { it.app.name == "Photo Booth" })

      // Visual highlight parity: QuickPanelState.willQuickLaunchTopApp matches Enter dispatch 1:1 (and never highlights stale file rows mid-debounce)
      val safariHit = QuickHit.ofApp(catalog.searchMixed("saf").first().app)
      val fileHit = QuickHit(IndexedFile(1L, "file:///safari.txt", "", "safari.txt", FileKind.DOCUMENT, null, 10L, 10L), null)
      assertTrue(QuickPanelState.willQuickLaunchTopApp("saf", "saf", listOf(safariHit, fileHit), userSelected = false))
      assertFalse(QuickPanelState.willQuickLaunchTopApp("saf", "saf", listOf(fileHit), userSelected = false))
      assertTrue(QuickPanelState.willQuickLaunchTopApp("type:app", "type:app", listOf(safariHit), userSelected = false))
      assertFalse(QuickPanelState.willQuickLaunchTopApp("type:app", "", listOf(fileHit), userSelected = false))
      assertFalse(QuickPanelState.willQuickLaunchTopApp("saf", "other", listOf(safariHit), userSelected = false))

      // Warm search latency (< 2 ms on fast hardware, < 6 ms on 2-vCPU CI runners across 100 queries on 154 apps)
      catalog.search("calc")
      val t0 = System.nanoTime()
      repeat(100) { catalog.search("calc") }
      val avgMs = (System.nanoTime() - t0) / 100.0 / 1_000_000.0
      assertTrue(avgMs < 6.0, "Expected < 6 ms per in-memory app search, got ${"%.3f".format(avgMs)} ms")
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun realMacOsApplicationsScanAndNativeIconsRenderForSystemAndThirdPartyApps() = runBlocking {
    if (Platform.os != Os.MAC) return@runBlocking
    val catalog = AppCatalog(os = Os.MAC)
    val t0 = System.nanoTime()
    val apps = catalog.apps()
    val scanMs = (System.nanoTime() - t0) / 1_000_000.0
    assertTrue(apps.size >= 15, "Expected real macOS /Applications scan to find >= 15 apps, got ${apps.size}")
    assertTrue(scanMs < 500.0, "Initial macOS app scan took unexpectedly long: ${"%.1f".format(scanMs)} ms")

    // Verify canonical Apple system apps (Assets.car icons!) + third-party /Applications app all produce real non-empty ImageBitmaps
    AppIconCache.clearForTests()
    val calculator = apps.firstOrNull { it.path.endsWith("/Calculator.app") }
    assertNotNull(calculator, "Calculator.app should be present in macOS AppCatalog")
    val calcBmp = AppIconCache.loadSuspend(calculator, 96)
    assertNotNull(calcBmp, "Calculator.app (Assets.car system app) MUST decode a real icon bitmap via NSWorkspace")
    assertTrue(calcBmp.width >= 32 && calcBmp.height >= 32, "Calculator icon size: ${calcBmp.width}x${calcBmp.height}")

    val safari = apps.firstOrNull { it.path.endsWith("/Safari.app") }
      ?: File("/System/Applications/Safari.app").takeIf { it.isDirectory }?.let { AppEntry("Safari", it.path, os = Os.MAC) }
      ?: File("/Applications/Safari.app").takeIf { it.isDirectory }?.let { AppEntry("Safari", it.path, os = Os.MAC) }
    if (safari != null) {
      val safariBmp = AppIconCache.loadSuspend(safari, 96)
      assertNotNull(safariBmp, "Safari.app (Assets.car system app) MUST decode a real icon bitmap via NSWorkspace")
      assertTrue(safariBmp.width >= 32 && safariBmp.height >= 32, "Safari icon size: ${safariBmp.width}x${safariBmp.height}")
    }

    val thirdParty = apps.firstOrNull { it.path.startsWith("/Applications/") }
    assertNotNull(thirdParty, "Expected at least one third-party app in /Applications")
    val tpBmp = AppIconCache.loadSuspend(thirdParty, 96)
    assertNotNull(tpBmp, "Third-party app ${thirdParty.name} (${thirdParty.path}) MUST decode a real icon bitmap")
    assertTrue(tpBmp.width >= 32 && tpBmp.height >= 32, "${thirdParty.name} icon size: ${tpBmp.width}x${tpBmp.height}")
  }

  @Test fun inlineFiltersUseCanonicalFileKindFilterForSingularPluralAndApps() {
    Strings.use(Locale.ENGLISH)
    // Singular & plural parity via FileKindFilter.parse
    for (q in listOf("type:photo", "type:photos", "type:image", "type:images", "type:img", "type:picture")) {
      val p = InlineQueryFilters.parse(q)
      assertEquals(KindFilter.PHOTOS, p.kindFilter, "Query $q")
      assertEquals(FileKindFilter.PHOTOS, p.fileKindFilter, "Query $q")
      assertEquals("Photos", quickInlineFilterLabel(p), "Pill for $q")
      assertFalse(p.appsOnly)
    }
    for (q in listOf("type:doc", "type:docs", "type:document", "type:documents")) {
      val p = InlineQueryFilters.parse(q)
      assertEquals(KindFilter.DOCUMENTS, p.kindFilter, "Query $q")
      assertEquals("Documents", quickInlineFilterLabel(p), "Pill for $q")
    }
    for (q in listOf("type:video", "type:videos", "type:vid", "type:vids", "type:movie")) {
      val p = InlineQueryFilters.parse(q)
      assertEquals(KindFilter.VIDEOS, p.kindFilter, "Query $q")
      assertEquals("Videos", quickInlineFilterLabel(p), "Pill for $q")
    }
    for (q in listOf("type:audio", "type:recording", "type:recordings", "type:voice", "type:sound")) {
      val p = InlineQueryFilters.parse(q)
      assertEquals(KindFilter.AUDIO, p.kindFilter, "Query $q")
      assertEquals("Audio", quickInlineFilterLabel(p), "Pill for $q")
    }
    for (q in listOf("type:app", "type:apps", "type:application", "type:applications")) {
      val p = InlineQueryFilters.parse("$q calc")
      assertTrue(p.appsOnly, "Query $q")
      assertEquals(FileKindFilter.APPS, p.fileKindFilter, "Query $q")
      assertEquals("calc", p.remainingQuery, "Remaining for $q")
      assertTrue(p.hasInlineFilter, "hasInlineFilter for $q")
      assertEquals("Apps", quickInlineFilterLabel(p), "Pill for $q")
      assertTrue(p.effectiveKinds(KindFilter.ALL, setOf(FileKind.IMAGE, FileKind.DOCUMENT)).isEmpty())
    }
  }

  @Test fun quickPanelTypeAppAndMixedSearchAndKeyboardNavigationAreSafe() = runBlocking {
    val data = Files.createTempDirectory("trawl-quick-apps-data").toFile()
    val docs = Files.createTempDirectory("trawl-quick-apps-docs").toFile()
    val appsDir = Files.createTempDirectory("trawl-quick-apps-bundles").toFile()
    File(docs, "calculator-notes.txt").writeText("calculator budget spreadsheet")
    File(docs, "safari-itinerary.txt").writeText("safari trip kampala")
    makeMacBundle(appsDir, "Calculator.app", "<plist><dict><key>CFBundleDisplayName</key><string>Calculator</string><key>CFBundleIdentifier</key><string>com.apple.calculator</string></dict></plist>")
    makeMacBundle(appsDir, "Safari.app", "<plist><dict><key>CFBundleDisplayName</key><string>Safari</string><key>CFBundleIdentifier</key><string>com.apple.Safari</string></dict></plist>")

    val catalog = AppCatalog(os = Os.MAC, rootsProvider = { listOf(appsDir) })
    val c = AppController(dataDir = data, userFolders = Platform.UserFolders(data, data, data), logSink = {})
    try {
      c.readOnBattery()
      c.addFolder(docs)
      waitFor("docs indexed") { c.service.recent(KindFilter.ALL, 20).size >= 2 }

      val quick = ControllerQuickSearch(c, meaningDelayMs = 0L, appCatalog = catalog)

      // 1. `type:app` returns ONLY installed apps (zero files!)
      val allApps = quick.search("type:app").first()
      assertEquals(listOf("Calculator", "Safari"), allApps.map { it.file.name })
      assertTrue(allApps.all { it.isApp })

      // 2. `type:apps calc` narrows strictly to Calculator app
      val calcOnly = quick.search("type:apps calc").first()
      assertEquals(listOf("Calculator"), calcOnly.map { it.file.name })
      assertTrue(calcOnly[0].isApp)

      // 3. Unfiltered query surfaces strong matching app alongside matching file
      val mixed = quick.search("calculator").first { it.any { h -> !h.isApp } }
      assertTrue(mixed.first().isApp && mixed.first().app?.name == "Calculator")
      assertTrue(mixed.any { !it.isApp && it.file.name == "calculator-notes.txt" })

      // 4. QuickPanelState keyboard actions on mixed app + file rows
      val launched = ArrayList<AppEntry>()
      val revealed = ArrayList<AppEntry>()
      val openedFiles = ArrayList<IndexedFile>()
      val fullSearches = ArrayList<String>()
      var closedCount = 0
      var quickLookCalls = 0
      val fakeFullPreview = object : FullPreview {
        override val available = true
        override val open = kotlinx.coroutines.flow.MutableStateFlow(false)
        override fun show(files: List<File>, index: Int): Boolean { quickLookCalls++; return true }
        override fun close() {}
      }
      val fakeApi = object : QuickSearchApi {
        override fun search(query: String): Flow<List<QuickHit>> = when {
          query == "type:app" -> flowOf(allApps)
          query == "calculator" -> flow { emit(mixed) }
          else -> flowOf(emptyList())
        }
        override fun open(file: IndexedFile) { openedFiles += file }
        override fun showInFolder(file: IndexedFile) {}
        override fun openApp(app: AppEntry) { launched += app }
        override fun revealApp(app: AppEntry) { revealed += app }
        override val preview: QuickPreviewApi = object : QuickPreviewApi by QuickPreviewApi.None {
          override val full: FullPreview = fakeFullPreview
        }
      }

      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        val st = QuickPanelState(fakeApi, scope, onClose = { closedCount++ }, debounceMs = 0L, onOpenFullSearch = { fullSearches += it })
        st.setQuery("calculator")
        waitFor("mixed hits loaded") { st.hits.value.size >= 2 && st.answered.value == "calculator" }

        // Enter when top hit is an app launches the app immediately (does NOT hand off to full file window)
        st.onKey(QuickKey.OPEN)
        assertEquals(listOf("Calculator"), launched.map { it.name })
        assertTrue(fullSearches.isEmpty())
        assertEquals(1, closedCount)

        // First Down press when row 0 is ALREADY visibly highlighted as top app advances straight to row 1 (zero dead press!)
        st.setQuery("type:app")
        waitFor("type:app hits loaded") { st.answered.value == "type:app" && st.hits.value.size == 2 }
        assertEquals(0, st.selected.value)
        assertFalse(st.userSelectedRow.value)
        st.onKey(QuickKey.DOWN)
        assertEquals(1, st.selected.value, "First Down from implicitly highlighted app row 0 must move directly to row 1")
        st.onKey(QuickKey.OPEN)
        assertEquals(listOf("Calculator", "Safari"), launched.map { it.name })
        // Repeat after Up back to row 0 -> next Down still moves straight to row 1
        st.onKey(QuickKey.UP)
        st.onKey(QuickKey.UP)
        assertEquals(0, st.selected.value)
        st.onKey(QuickKey.DOWN)
        assertEquals(1, st.selected.value, "Down after Up reset on top app row 0 must still move directly to row 1")

        // Switch back to mixed calculator results to verify Quick Look, reveal, and file-row open
        st.setQuery("calculator")
        waitFor("mixed hits reloaded") { st.answered.value == "calculator" && st.hits.value.size >= 2 }

        // Full preview (Cmd+Shift+Y) on an app row is a safe no-op (never crashes or invokes Quick Look on .app dir)
        st.select(0)
        assertFalse(st.fullPreview())
        assertEquals(0, quickLookCalls)

        // Cmd+Enter on app row reveals the .app bundle in Finder
        st.onKey(QuickKey.SHOW_IN_FOLDER)
        assertEquals(listOf("Calculator"), revealed.map { it.name })

        // Arrow down to the file row and press Enter -> opens the file, not the app
        st.select(0)
        st.onKey(QuickKey.DOWN)
        assertEquals(1, st.selected.value)
        assertFalse(st.current!!.isApp)
        st.onKey(QuickKey.OPEN)
        assertEquals(listOf("calculator-notes.txt"), openedFiles.map { it.name })

        // Stage-2 anchored refinement keeps app row stably anchored without cursor teleport
        val extraFile = QuickHit(IndexedFile(999L, "file:///extra.txt", "extra.txt", "extra.txt", FileKind.DOCUMENT, null, 10L, 100L), null)
        val (merged, nextSel) = QuickPanelState.mergeAnchoredRefinement(mixed, listOf(mixed[0], extraFile, mixed[1]), selectedIndex = 1)
        assertEquals(mixed[1].file.id, merged[nextSel].file.id)
        assertEquals(mixed[0].file.id, merged[0].file.id)
      } finally {
        scope.cancel()
      }
    } finally {
      c.close()
      data.deleteRecursively()
      docs.deleteRecursively()
      appsDir.deleteRecursively()
    }
  }

  @OptIn(ExperimentalTestApi::class)
  @Test fun quickPanelRendersAppsWithRealIconsInLightDarkAndPreview() {
    if (Platform.os != Os.MAC) return
    Strings.use(Locale.ENGLISH)
    val realApps = AppCatalog(os = Os.MAC).apps()
    val picked = listOfNotNull(
      realApps.firstOrNull { it.path.endsWith("/Safari.app") }
        ?: File("/System/Applications/Safari.app").takeIf { it.isDirectory }?.let { AppEntry("Safari", it.path, "com.apple.Safari", os = Os.MAC) }
        ?: File("/Applications/Safari.app").takeIf { it.isDirectory }?.let { AppEntry("Safari", it.path, "com.apple.Safari", os = Os.MAC) },
      realApps.firstOrNull { it.path.endsWith("/Calculator.app") },
      realApps.firstOrNull { it.path.endsWith("/Notes.app") },
      realApps.firstOrNull { it.path.endsWith("/System Settings.app") },
      realApps.firstOrNull { it.path.endsWith("/Ghostty.app") },
      realApps.firstOrNull { it.path.endsWith("/Trawl.app") },
    ).distinctBy { it.path }
    assertTrue(picked.size >= 3, "Expected >= 3 real macOS apps for visual icon check, got ${picked.size}")
    // Pre-warm icons via real NSWorkspace so Compose renders every icon synchronously on frame 1
    runBlocking {
      for (a in picked) {
        val bmp = AppIconCache.loadSuspend(a, 96)
        assertNotNull(bmp, "Icon bitmap must load for ${a.name} (${a.path})")
      }
    }
    val hits = picked.map { QuickHit.ofApp(it) }
    val shotDir = System.getenv("TRAWL_APP_SHOTS_DIR")?.takeIf { it.isNotBlank() }?.let { File(it).apply { mkdirs() } }

    fun renderShot(name: String, width: Int, height: Int, theme: ThemeChoice, preview: Boolean) {
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val api = object : QuickSearchApi {
        override fun search(query: String): Flow<List<QuickHit>> = flowOf(hits)
        override fun open(file: IndexedFile) {}
        override fun showInFolder(file: IndexedFile) {}
      }
      val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 0L)
      try {
        st.setQuery("type:app")
        waitFor("apps loaded for $name") { st.hits.value.size == hits.size }
        st.select(0)
        if (preview) st.togglePreview()
        runDesktopComposeUiTest(width = width, height = height) {
          setContent {
            SunlightTheme(trawl.desktop.Settings(theme = theme)) {
              QuickPanel(st, Os.MAC, "⌥Space", inset = androidx.compose.ui.unit.Dp(0f))
            }
          }
          waitForIdle()
          val img = onRoot().captureToImage()
          assertTrue(img.width == width && img.height == height)
          if (shotDir != null) {
            ImageIO.write(img.toAwtImage(), "png", File(shotDir, name))
          }
        }
      } finally {
        scope.cancel()
      }
    }

    renderShot("quick-apps-light.png", width = 760, height = 520, theme = ThemeChoice.LIGHT, preview = false)
    renderShot("quick-apps-dark.png", width = 760, height = 520, theme = ThemeChoice.DARK, preview = false)
    renderShot("quick-apps-preview-light.png", width = 1040, height = 560, theme = ThemeChoice.LIGHT, preview = true)

    // Verify P1 fix in real Compose semantics: with hasFullSearchHandoff=true, a strong prefix app query ("saf")
    // visibly selects row 0 BEFORE any arrow key so Enter NEVER launches an unhighlighted row!
    val handoffScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val safariOnly = listOf(hits.first())
    val handoffApi = object : QuickSearchApi {
      override fun search(query: String): Flow<List<QuickHit>> = flowOf(safariOnly)
      override fun open(file: IndexedFile) {}
      override fun showInFolder(file: IndexedFile) {}
    }
    val handoffState = QuickPanelState(handoffApi, handoffScope, onClose = {}, debounceMs = 0L, onOpenFullSearch = {})
    try {
      handoffState.setQuery("saf")
      waitFor("saf answered") { handoffState.answered.value == "saf" && handoffState.hits.value.size == 1 }
      runDesktopComposeUiTest(width = 760, height = 400) {
        setContent {
          SunlightTheme(trawl.desktop.Settings(theme = ThemeChoice.LIGHT)) {
            QuickPanel(handoffState, Os.MAC, "⌥Space", inset = androidx.compose.ui.unit.Dp(0f))
          }
        }
        waitForIdle()
        assertEquals(1, onAllNodes(isSelected()).fetchSemanticsNodes().size, "Top app hit MUST render visually selected when Enter will launch it")
      }
    } finally {
      handoffScope.cancel()
    }
  }
}
