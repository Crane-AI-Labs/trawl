package trawl.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.KindFilter
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import trawl.desktop.mcp.McpFolderScope
import trawl.desktop.mcp.McpPrivacy
import trawl.desktop.mcp.StandaloneMcpBackend

/**
 * Verifies Track 1 Granular AI Agent Exposure:
 *  (a) Exclude ALWAYS beats allow (both individual file and subfolder exclusions, across all 5 MCP tools).
 *  (b) A single explicitly allowed file or subfolder outside an unchecked parent folder IS searchable/readable
 *      without exposing any sibling files.
 *  (c) `trawl_folder_overview` hides excluded subfolders & excluded files from counts, dateRange, subfolders, and samples.
 *  (d) Right-click toggle (`AppController.setMcpFileAccessible`) & Settings `Granular exceptions` UI update scope immediately.
 *  (e) `SettingsStore` stays 100% backward-compatible with legacy `settings.json` and round-trips all new fields (`tourDismissed: Boolean?`).
 */
class McpGranularScopeTest {
  private val dirs = ArrayList<File>()
  private val closeables = ArrayList<AutoCloseable>()

  private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @AfterTest fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
    closeables.clear()
    dirs.forEach { it.deleteRecursively() }
    dirs.clear()
  }

  private fun unitVec(axis: Int, secondary: Int = -1, secWeight: Float = 0f): FloatArray {
    val v = FloatArray(Fp16.DIM)
    v[axis] = 1f
    if (secondary >= 0) {
      v[secondary] = secWeight
      var sumSq = 0.0
      for (x in v) sumSq += x * x
      val inv = (1.0 / kotlin.math.sqrt(sumSq)).toFloat()
      for (i in v.indices) v[i] *= inv
    }
    return v
  }

  private data class Corpus(
    val dataDir: File,
    val docsDir: File,
    val picsDir: File,
    val craneSub: File,
    val taxesSub: File,
    val q4Pdf: File,
    val siblingSecretPdf: File,
    val craneBriefDoc: File,
    val taxReturnPdf: File,
    val passportJpg: File,
    val beachJpg: File,
  )

  private fun seedCorpus(settingsBuilder: (docs: File, pics: File, crane: File, taxes: File, q4: File, passport: File) -> Settings): Corpus {
    val dataDir = tmpDir("trawl-gran-data")
    val docsDir = tmpDir("trawl-gran-docs")
    val picsDir = tmpDir("trawl-gran-pics")
    val craneSub = File(docsDir, "Crane").apply { mkdirs() }
    val taxesSub = File(docsDir, "Taxes").apply { mkdirs() }

    val q4Pdf = File(docsDir, "Q4-plan.pdf").apply { writeText("q4") }
    val siblingSecretPdf = File(docsDir, "Sibling-payroll.pdf").apply { writeText("sibling") }
    val craneBriefDoc = File(craneSub, "crane-brief.txt").apply { writeText("crane") }
    val taxReturnPdf = File(taxesSub, "2025-tax-return.pdf").apply { writeText("tax") }
    val passportJpg = File(picsDir, "Passport.jpeg").apply { writeText("passport") }
    val beachJpg = File(picsDir, "Beach-trip.jpeg").apply { writeText("beach") }

    val tEarly = Instant.parse("2025-02-01T10:00:00Z").toEpochMilli()
    val tLate = Instant.parse("2026-10-15T10:00:00Z").toEpochMilli()
    val tExcludedFuture = Instant.parse("2026-12-20T10:00:00Z").toEpochMilli()

    SettingsStore(dataDir).save(settingsBuilder(docsDir, picsDir, craneSub, taxesSub, q4Pdf, passportJpg))

    val store = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      fun add(f: File, rel: String, kind: FileKind, dateMs: Long, text: String, vec: FloatArray): Long {
        val p = f.toPath().toAbsolutePath().normalize()
        val rec = CrawlRecord(
          volume = Crawler.VOLUME,
          mediaStoreId = Crawler.idOf(p),
          uri = p.toUri().toString(),
          relativePath = rel,
          name = f.name,
          kind = kind,
          mimeType = null,
          sizeBytes = f.length().coerceAtLeast(100L),
          modifiedMillis = dateMs,
          dateMillis = dateMs,
        )
        store.upsertFromCrawl(listOf(rec))
        var id = -1L
        store.read { db ->
          db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", Crawler.VOLUME, rec.uri) { id = it.getLong(0) }
        }
        assertTrue(id > 0L)
        store.saveSegments(id, listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = text, vector = vec)), FileState.UNDERSTOOD)
        return id
      }

      add(q4Pdf, "", FileKind.PDF, tLate, "Granular quarterly roadmap alpha milestone Q4", unitVec(0))
      add(siblingSecretPdf, "", FileKind.PDF, tLate, "Granular quarterly roadmap alpha sibling payroll SECRET_SIBLING", unitVec(0, 1, 0.05f))
      add(craneBriefDoc, "Crane/", FileKind.DOCUMENT, tEarly, "Granular quarterly roadmap alpha Crane engineering brief", unitVec(0, 1, 0.12f))
      add(taxReturnPdf, "Taxes/", FileKind.PDF, tExcludedFuture, "Granular quarterly roadmap alpha TAX_RETURN_EXCLUDED", unitVec(0, 1, 0.08f))
      add(passportJpg, "", FileKind.IMAGE, tExcludedFuture, "Granular quarterly roadmap alpha PASSPORT_EXCLUDED", unitVec(0, 1, 0.06f))
      add(beachJpg, "", FileKind.IMAGE, tEarly, "Granular quarterly roadmap alpha Entebbe beach sunset photo", unitVec(0, 1, 0.18f))

      // Orthogonal fillers inside picsDir so z-score similarity ranking behaves realistically
      for (i in 4..40) {
        val filler = File(picsDir, "filler-$i.txt").apply { writeText("filler") }
        add(filler, "", FileKind.DOCUMENT, tEarly, "Unrelated archive filler item $i", unitVec(i))
      }
    } finally {
      store.close()
    }

    return Corpus(dataDir, docsDir, picsDir, craneSub, taxesSub, q4Pdf, siblingSecretPdf, craneBriefDoc, taxReturnPdf, passportJpg, beachJpg)
  }

  @Test fun excludeAlwaysBeatsAllowForFilesAndSubfoldersAcrossAllFiveTools() {
    val c = seedCorpus { docs, pics, _, taxes, q4, passport ->
      Settings(
        onboarded = true,
        folders = listOf(docs.absolutePath, pics.absolutePath),
        mcpEnabled = true,
        mcpAllowedFolders = listOf(docs.absolutePath, pics.absolutePath),
        // Even if the excluded file & a file inside an excluded subfolder are ALSO explicitly in mcpAllowedFiles, EXCLUDE MUST WIN!
        mcpAllowedFiles = listOf(passport.absolutePath, File(taxes, "2025-tax-return.pdf").absolutePath),
        mcpExcludedFolders = listOf(taxes.absolutePath),
        mcpExcludedFiles = listOf(passport.absolutePath),
      )
    }
    val backend = StandaloneMcpBackend(c.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }

    // 1. trawl_search (word search & empty-query recent browse)
    val searchHits = backend.search("Granular quarterly roadmap alpha", KindFilter.ALL, null, 25).hits.map { it.name }
    assertTrue(c.q4Pdf.name in searchHits)
    assertTrue(c.craneBriefDoc.name in searchHits)
    assertTrue(c.beachJpg.name in searchHits)
    assertFalse(c.taxReturnPdf.name in searchHits, "LEAK: excluded subfolder file returned in search: $searchHits")
    assertFalse(c.passportJpg.name in searchHits, "LEAK: excluded file returned in search: $searchHits")

    val recentHits = backend.search("", KindFilter.ALL, null, 50).hits.map { it.name }
    assertFalse(c.taxReturnPdf.name in recentHits, "LEAK: excluded subfolder file returned in recent browse")
    assertFalse(c.passportJpg.name in recentHits, "LEAK: excluded file returned in recent browse")

    // 2. trawl_read_excerpt refuses excluded file and excluded subfolder file
    assertNotNull(backend.readExcerpt(c.q4Pdf.absolutePath, 1000))
    assertNull(backend.readExcerpt(c.passportJpg.absolutePath, 1000), "LEAK: excluded file excerpt returned")
    assertNull(backend.readExcerpt(c.taxReturnPdf.absolutePath, 1000), "LEAK: excluded subfolder file excerpt returned")

    // 3. trawl_find_similar refuses excluded seeds AND excludes excluded neighbors
    assertNull(backend.findSimilar(c.passportJpg.absolutePath, 10))
    assertNull(backend.findSimilar(c.taxReturnPdf.absolutePath, 10))
    val sim = backend.findSimilar(c.q4Pdf.absolutePath, 10)
    assertNotNull(sim)
    val simNames = sim.hits.map { it.name }
    assertTrue(c.craneBriefDoc.name in simNames || c.beachJpg.name in simNames, "Expected allowed similar neighbors, got $simNames")
    assertFalse(c.taxReturnPdf.name in simNames, "LEAK: excluded subfolder neighbor returned in findSimilar")
    assertFalse(c.passportJpg.name in simNames, "LEAK: excluded file neighbor returned in findSimilar")

    // 4. trawl_folder_overview hides Taxes subfolder & Passport.jpeg from counts, dateRange, subfolders, and samples
    val docsOv = backend.folderOverview(c.docsDir.absolutePath, 25)
    assertNotNull(docsOv)
    assertEquals(3, docsOv.totalVisibleFiles) // q4Pdf + siblingSecretPdf + craneBriefDoc (Taxes/2025-tax-return.pdf excluded!)
    assertEquals(listOf("Crane"), docsOv.subfolders.map { it.name }) // Taxes hidden!
    assertFalse(docsOv.sampleFiles.any { it.name == c.taxReturnPdf.name })
    assertEquals("2026-10-15T10:00:00Z", docsOv.dateRange?.latestIso) // Excluded 2026-12-20 file must NOT shift dateRange!
    assertNull(backend.folderOverview(c.taxesSub.absolutePath, 25), "Excluded subfolder itself must be refused by folderOverview")

    val picsOv = backend.folderOverview(c.picsDir.absolutePath, 25)
    assertNotNull(picsOv)
    assertFalse(picsOv.sampleFiles.any { it.name == c.passportJpg.name })
    assertEquals("2025-02-01T10:00:00Z", picsOv.dateRange?.latestIso) // Excluded 2026-12-20 Passport.jpeg must NOT shift dateRange!

    // 5. trawl_status excludes both hidden files from totalVisibleFiles
    val st = backend.status()
    assertEquals(3 + 1 + 37, st.totalVisibleFiles) // docs(3) + beach(1) + fillers(37); taxes(1) & passport(1) excluded
  }

  @Test fun singleAllowedFileAndSubfolderOutsideUncheckedParentExposeZeroSiblings() {
    val c = seedCorpus { docs, pics, crane, _, q4, _ ->
      Settings(
        onboarded = true,
        folders = listOf(docs.absolutePath, pics.absolutePath),
        mcpEnabled = true,
        // Parent `docs` is UNCHECKED (only `pics` checked), yet specific file `Q4-plan.pdf` + subfolder `Crane/` are shared!
        mcpAllowedFolders = listOf(pics.absolutePath),
        mcpAllowedFiles = listOf(q4.absolutePath, crane.absolutePath),
      )
    }
    val backend = StandaloneMcpBackend(c.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }

    // Search returns Q4-plan.pdf, crane-brief.txt, beach, passport — ZERO siblingSecretPdf, ZERO taxReturnPdf!
    val hits = backend.search("Granular quarterly roadmap alpha", KindFilter.ALL, null, 25).hits.map { it.name }
    assertTrue(c.q4Pdf.name in hits, "Explicitly allowed file Q4-plan.pdf must be searchable: $hits")
    assertTrue(c.craneBriefDoc.name in hits, "Explicitly allowed subfolder Crane/ must be searchable: $hits")
    assertTrue(c.beachJpg.name in hits)
    assertFalse(c.siblingSecretPdf.name in hits, "LEAK: unchecked parent sibling file exposed: $hits")
    assertFalse(c.taxReturnPdf.name in hits, "LEAK: unchecked parent Taxes subfolder exposed: $hits")

    // Read excerpt succeeds on Q4-plan.pdf and crane-brief.txt, refuses siblingSecretPdf!
    assertNotNull(backend.readExcerpt(c.q4Pdf.absolutePath, 1000))
    assertNotNull(backend.readExcerpt(c.craneBriefDoc.absolutePath, 1000))
    assertNull(backend.readExcerpt(c.siblingSecretPdf.absolutePath, 1000))

    // folderOverview succeeds on explicitly shared subfolder `Crane/`, refuses unchecked parent `docs`!
    val craneOv = backend.folderOverview(c.craneSub.absolutePath, 10)
    assertNotNull(craneOv)
    assertEquals(1, craneOv.totalVisibleFiles)
    assertEquals(listOf(c.craneBriefDoc.name), craneOv.sampleFiles.map { it.name })
    assertNull(backend.folderOverview(c.docsDir.absolutePath, 10), "Unchecked parent folder must stay refused")

    // Also test pure single-file scope (ZERO folders checked, ONLY Q4-plan.pdf in mcpAllowedFiles)
    val sOnlyFile = SettingsStore(c.dataDir).load().copy(mcpAllowedFolders = emptyList(), mcpAllowedFiles = listOf(c.q4Pdf.absolutePath))
    SettingsStore(c.dataDir).save(sOnlyFile)
    val singleSearch = backend.search("Granular quarterly roadmap alpha", KindFilter.ALL, null, 25).hits.map { it.name }
    assertEquals(listOf(c.q4Pdf.name), singleSearch)
    assertEquals(1, backend.status().totalVisibleFiles)
    assertNotNull(backend.readExcerpt(c.q4Pdf.absolutePath, 512))
    assertNull(backend.readExcerpt(c.siblingSecretPdf.absolutePath, 512))
    assertNull(backend.readExcerpt(c.beachJpg.absolutePath, 512))
  }

  @Test fun rightClickToggleUpdatesScopeImmediatelyAndRespectsExcludedParentFolder() {
    Strings.use(Locale.ENGLISH)
    val c = seedCorpus { docs, pics, _, taxes, _, _ ->
      Settings(
        onboarded = true,
        folders = listOf(docs.absolutePath, pics.absolutePath),
        mcpEnabled = true,
        mcpAllowedFolders = listOf(pics.absolutePath),
        mcpExcludedFolders = listOf(taxes.absolutePath),
      )
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val controller = AppController(c.dataDir, Platform.UserFolders(tmpDir("p"), tmpDir("d"), tmpDir("dl")), logSink = {}, scope = scope)
    closeables += AutoCloseable { controller.close(); scope.cancel() }

    val store = IndexStore.openReadOnly(File(c.dataDir, "index"), log = {})!!.also { s -> closeables += AutoCloseable { s.close() } }
    val q4File = McpPrivacy.findIndexedFileByPath(store, c.q4Pdf.absolutePath)!!
    val beachFile = McpPrivacy.findIndexedFileByPath(store, c.beachJpg.absolutePath)!!
    val taxFile = McpPrivacy.findIndexedFileByPath(store, c.taxReturnPdf.absolutePath)!!

    // Initially: beach is allowed (in pics), q4 is NOT allowed (docs unchecked), tax is excluded (in Taxes)
    assertTrue(controller.isFileAllowedForMcp(beachFile))
    assertFalse(controller.isFileAllowedForMcp(q4File))
    assertFalse(controller.isFileAllowedForMcp(taxFile))

    // Right-click "Hide from AI agents" on beach -> immediately blocked!
    val hideMsg = controller.setMcpFileAccessible(beachFile, allow = false)
    assertEquals(t("mcp_toast_hidden"), hideMsg)
    assertFalse(controller.isFileAllowedForMcp(beachFile))
    assertTrue(McpFolderScope.isExactPathMatch(c.beachJpg.absolutePath, controller.settings.value.mcpExcludedFiles))

    // Right-click "Share with AI agents" on beach -> removes from mcpExcludedFiles, accessible again!
    val reshareMsg = controller.setMcpFileAccessible(beachFile, allow = true)
    assertEquals(t("mcp_toast_shared"), reshareMsg)
    assertTrue(controller.isFileAllowedForMcp(beachFile))
    assertFalse(McpFolderScope.isExactPathMatch(c.beachJpg.absolutePath, controller.settings.value.mcpExcludedFiles))

    // Right-click "Share with AI agents" on q4 (inside unchecked docs) -> immediately allowed via mcpAllowedFiles!
    val shareQ4Msg = controller.setMcpFileAccessible(q4File, allow = true)
    assertEquals(t("mcp_toast_shared"), shareQ4Msg)
    assertTrue(controller.isFileAllowedForMcp(q4File))
    assertTrue(McpFolderScope.isExactPathMatch(c.q4Pdf.absolutePath, controller.settings.value.mcpAllowedFiles))

    // Right-click "Share with AI agents" on taxFile (inside mcpExcludedFolders) -> honest refusal, still hidden!
    val taxMsg = controller.setMcpFileAccessible(taxFile, allow = true)
    assertEquals(t("mcp_toast_parent_hidden"), taxMsg)
    assertFalse(controller.isFileAllowedForMcp(taxFile))
  }

  @Test fun settingsStoreIsBackwardCompatibleAndRoundTripsGranularFieldsAndTourDismissed() {
    val dir = tmpDir("trawl-gran-settings")
    // Legacy settings.json lacking new fields
    File(dir, "settings.json").writeText("""{"onboarded":true,"folders":["/tmp/a"],"mcpEnabled":false}""")
    val store = SettingsStore(dir)
    val loadedLegacy = store.load()
    assertTrue(loadedLegacy.onboarded)
    assertEquals(emptyList(), loadedLegacy.mcpAllowedFiles)
    assertEquals(emptyList(), loadedLegacy.mcpExcludedFolders)
    assertEquals(emptyList(), loadedLegacy.mcpExcludedFiles)
    assertNull(loadedLegacy.tourDismissed)

    val updated = loadedLegacy.copy(
      mcpAllowedFiles = listOf("/tmp/a/Q4.pdf"),
      mcpExcludedFolders = listOf("/tmp/a/Taxes"),
      mcpExcludedFiles = listOf("/tmp/a/Passport.jpeg"),
      tourDismissed = false,
    )
    store.save(updated)
    assertEquals(updated, store.load())

    val dismissed = updated.copy(tourDismissed = true)
    store.save(dismissed)
    assertEquals(true, store.load().tourDismissed)
  }

  @OptIn(ExperimentalTestApi::class)
  @Test fun settingsMcpSectionRendersGranularExceptionsSummaryAndRemovableChips() = runComposeUiTest {
    Strings.use(Locale.ENGLISH)
    val c = seedCorpus { docs, pics, _, taxes, q4, passport ->
      Settings(
        onboarded = true,
        folders = listOf(docs.absolutePath, pics.absolutePath),
        mcpEnabled = false,
        mcpAllowedFolders = listOf(pics.absolutePath),
        mcpAllowedFiles = listOf(q4.absolutePath),
        mcpExcludedFolders = listOf(taxes.absolutePath),
        mcpExcludedFiles = listOf(passport.absolutePath),
      )
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val controller = AppController(c.dataDir, Platform.UserFolders(tmpDir("p"), tmpDir("d"), tmpDir("dl")), logSink = {}, scope = scope)
    closeables += AutoCloseable { controller.close(); scope.cancel() }

    setContent { trawl.desktop.ui.SunlightTheme(ThemeChoice.LIGHT) { trawl.desktop.ui.SettingsScreen(controller) } }
    onNodeWithText(t("settings_nav_integrations")).performClick()
    waitForIdle()

    onNodeWithText(t("mcp_share_item_btn")).performScrollTo().assertExists()
    onNodeWithText(t("mcp_hide_item_btn")).performScrollTo().assertExists()
    onNodeWithText("${c.docsDir.name}/${c.q4Pdf.name}").performScrollTo().assertExists()
    onNodeWithText("${c.docsDir.name}/${c.taxesSub.name}").performScrollTo().assertExists()
    onNodeWithText("${c.picsDir.name}/${c.passportJpg.name}").performScrollTo().assertExists()

    // Click remove on the first chip (Q4-plan.pdf) -> removed from settings.mcpAllowedFiles immediately!
    val removeButtons = onAllNodesWithContentDescription(t("mcp_chip_remove"))
    removeButtons[0].performScrollTo().performClick()
    waitForIdle()
    assertTrue(controller.settings.value.mcpAllowedFiles.isEmpty())
  }

  @OptIn(ExperimentalTestApi::class)
  @Test fun renderMcpGranularSectionShotsWhenRequested() {
    val outDirPath = (System.getenv("TRAWL_MCP_SHOTS_DIR") ?: System.getProperty("trawl.mcpShotsDir"))
      ?.takeIf { it.isNotBlank() } ?: return
    val outDir = File(outDirPath).apply { mkdirs() }
    Strings.use(Locale.ENGLISH)
    val c = seedCorpus { docs, pics, crane, taxes, q4, passport ->
      Settings(
        onboarded = true,
        folders = listOf(docs.absolutePath, pics.absolutePath),
        mcpEnabled = true,
        mcpPort = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.INET).use { ch ->
          ch.bind(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0))
          (ch.localAddress as java.net.InetSocketAddress).port
        },
        mcpAllowedFolders = listOf(pics.absolutePath),
        mcpAllowedFiles = listOf(q4.absolutePath, crane.absolutePath),
        mcpExcludedFolders = listOf(taxes.absolutePath),
        mcpExcludedFiles = listOf(passport.absolutePath),
      )
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val controller = AppController(c.dataDir, Platform.UserFolders(tmpDir("p"), tmpDir("d"), tmpDir("dl")), logSink = {}, scope = scope)
    closeables += AutoCloseable { controller.close(); scope.cancel() }

    for ((themeName, theme) in listOf("light" to ThemeChoice.LIGHT, "dark" to ThemeChoice.DARK)) {
      for ((sizeName, dims) in listOf("1120x800" to (1120 to 800), "720x560" to (720 to 560))) {
        val (w, h) = dims
        val scene = androidx.compose.ui.ImageComposeScene(width = w, height = h, density = androidx.compose.ui.unit.Density(1f)) {
          trawl.desktop.ui.SunlightTheme(theme) {
            androidx.compose.foundation.layout.Column(
              androidx.compose.ui.Modifier
                .fillMaxSize()
                .background(androidx.compose.material3.MaterialTheme.colorScheme.background)
                .padding(24.dp),
            ) {
              trawl.desktop.ui.settings.McpSection(controller)
            }
          }
        }
        try {
          // Pump frames so LaunchedEffect(visibleFileCount) completes
          repeat(6) {
            Thread.sleep(40)
            scene.render(it * 16_000_000L)
          }
          val img = scene.render(100_000_000L)
          val bytes = img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes
          File(outDir, "mcp-granular-$themeName-$sizeName.png").writeBytes(bytes)
        } finally {
          scene.close()
        }
      }
    }
  }
}
