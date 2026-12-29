package trawl.desktop.shell
import java.nio.file.Files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import java.io.File
import java.time.Instant
import java.util.Locale
import javax.imageio.ImageIO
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import trawl.desktop.Os
import trawl.desktop.Strings
import trawl.desktop.ThemeChoice
import trawl.desktop.ui.SunPanel
import trawl.desktop.ui.SunlightTheme
import trawl.desktop.ui.quick.QuickPanel
import trawl.desktop.ui.quick.quickKeyFor

@OptIn(ExperimentalTestApi::class)
class QuickPanelCalcTest {
  private fun sampleFile(id: Long, folder: String, name: String, kind: FileKind = FileKind.PDF, sizeBytes: Long = 1_450_000L): IndexedFile {
    val ts = Instant.parse("2026-11-18T10:00:00Z").toEpochMilli() - id * 86_400_000L
    return IndexedFile(
      id = id,
      uri = "file:///Users/demo/$folder/$name",
      name = name,
      relativePath = "$folder/",
      mimeType = if (kind == FileKind.PDF) "application/pdf" else "text/plain",
      kind = kind,
      sizeBytes = sizeBytes,
      modifiedMillis = ts,
      dateMillis = ts,
    )
  }

  private class FakeCalcApi(
    private val searchFn: (String) -> List<QuickHit>,
    override val locked: MutableStateFlow<Boolean> = MutableStateFlow(false),
  ) : QuickSearchApi {
    val opened = mutableListOf<IndexedFile>()
    val revealed = mutableListOf<IndexedFile>()
    val copiedFiles = mutableListOf<IndexedFile>()
    val copiedTexts = mutableListOf<String>()
    var fullPreviewShows = 0

    override val preview: QuickPreviewApi = object : QuickPreviewApi {
      override val full: FullPreview = object : FullPreview {
        override val available = true
        override val open = MutableStateFlow(false)
        override fun show(files: List<File>, at: Int): Boolean {
          fullPreviewShows++
          return true
        }
        override fun close() { open.value = false }
      }
      override suspend fun picture(file: IndexedFile, side: Int, blurred: Boolean) = null
      override suspend fun frame(file: IndexedFile, momentMs: Long, side: Int) = null
      override suspend fun lead(file: IndexedFile) = "Quarterly tax filing summary and mileage log for 2026."
    }

    override fun search(query: String) = flowOf(searchFn(query))
    override fun open(file: IndexedFile) { opened += file }
    override fun showInFolder(file: IndexedFile) { revealed += file }
    override fun copy(file: IndexedFile) { copiedFiles += file }
    override fun copyText(text: String): Boolean {
      copiedTexts += text
      return true
    }
  }

  @Test fun calcEvaluatesPercentAndUnitsAndCopiesOnEnterOrCmdCWithoutOpeningFiles() {
    Strings.use(Locale.ENGLISH)
    val f1 = sampleFile(1, "Documents/Finance", "URA_VAT_Invoice_2026.pdf")
    val f2 = sampleFile(2, "Downloads", "Tax_Computation_Q4.pdf")
    val api = FakeCalcApi({ q -> if (q.isBlank()) emptyList() else listOf(QuickHit(f1, "VAT 18% on 450,000 UGX"), QuickHit(f2, null)) })
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    var closedCalls = 0
    try {
      val state = QuickPanelState(api, scope, onClose = { closedCalls++ }, debounceMs = 0L)
      state.reset()
      state.setQuery("18% of 450000")

      val calc = assertNotNull(state.calc.value)
      assertEquals("81,000", calc.formatted)
      assertEquals("81000", calc.copyValue)
      assertEquals(0, state.selected.value)
      assertTrue(state.isCalcSelectedNow)
      assertNull(state.current, "Calculator row is not a file hit")

      // Enter copies calc.copyValue cleanly without opening any file or closing Quick Panel
      assertTrue(state.onKey(QuickKey.OPEN))
      assertEquals(listOf("81000"), api.copiedTexts)
      assertTrue(api.opened.isEmpty(), "Enter on Calculator row must NEVER open a file behind it")
      assertEquals(0, closedCalls)

      // Cmd+C / Ctrl+C maps to QuickKey.COPY when calcSelected == true and copies calc.copyValue
      assertEquals(
        QuickKey.COPY,
        quickKeyFor(Key.C, down = true, ctrl = false, meta = true, os = Os.MAC, calcSelected = true),
      )
      assertEquals(
        QuickKey.COPY,
        quickKeyFor(Key.C, down = true, ctrl = true, meta = false, os = Os.WINDOWS, calcSelected = true),
      )
      state.copy()
      assertEquals(listOf("81000", "81000"), api.copiedTexts)
      assertTrue(api.copiedFiles.isEmpty())

      // File-only shortcuts safely no-op on Calculator row
      state.showInFolder()
      assertFalse(state.copyPath())
      assertFalse(state.copyText())
      assertFalse(state.fullPreview())
      assertTrue(api.revealed.isEmpty())
      assertEquals(0, api.fullPreviewShows)

      // Down navigates cleanly from Calculator row (0) -> first file hit (1), Up returns to Calculator (0)
      state.onKey(QuickKey.DOWN)
      assertEquals(1, state.selected.value)
      assertFalse(state.isCalcSelectedNow)
      assertEquals(f1.id, state.current?.file?.id)

      state.onKey(QuickKey.DOWN)
      assertEquals(2, state.selected.value)
      assertEquals(f2.id, state.current?.file?.id)

      state.onKey(QuickKey.UP)
      assertEquals(1, state.selected.value)
      state.onKey(QuickKey.UP)
      assertEquals(0, state.selected.value)
      assertTrue(state.isCalcSelectedNow)

      // Down + Enter opens the file hit cleanly
      state.onKey(QuickKey.DOWN)
      state.onKey(QuickKey.OPEN)
      assertEquals(listOf(f1), api.opened)
      assertEquals(1, closedCalls)
    } finally {
      scope.cancel()
    }
  }

  @Test fun plainNumbersNeverTriggerCalculatorAndLockScreenNeverEvaluatesCalculator() {
    Strings.use(Locale.ENGLISH)
    val locked = MutableStateFlow(false)
    val api = FakeCalcApi({ emptyList() }, locked = locked)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    try {
      val state = QuickPanelState(api, scope, onClose = {}, debounceMs = 0L)
      state.reset()

      state.setQuery("2026")
      assertNull(state.calc.value, "Plain year '2026' must never trigger calculator")

      state.setQuery("2026-11-30")
      assertNull(state.calc.value, "ISO date must never trigger calculator")

      // Lock screen MUST never evaluate or expose calculator
      locked.value = true
      state.setQuery("18% of 450000")
      assertNull(state.calc.value, "Locked Quick Panel must never evaluate calculator")
      assertFalse(state.copyCalc())
      assertTrue(api.copiedTexts.isEmpty())

      // Unlocking evaluates active query; re-locking immediately clears it
      locked.value = false
      assertEquals("81,000", state.calc.value?.formatted)
      locked.value = true
      assertNull(state.calc.value, "Re-locking must immediately clear calc state")
    } finally {
      scope.cancel()
    }
  }

  @Test fun quickPanelCalcUiDisplaysPreviewCardCopiesAndHidesFileOnlyFooterHints() {
    Strings.use(Locale.ENGLISH)
    val f1 = sampleFile(10, "Documents/Taxes", "Uganda_Tax_Receipt.pdf")
    val api = FakeCalcApi({ q -> if (q.contains("450000")) listOf(QuickHit(f1, "VAT 18% on 450,000")) else emptyList() })
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    try {
      val state = QuickPanelState(api, scope, onClose = {}, debounceMs = 0L)
      state.reset()
      state.setQuery("18% of 450000")

      runDesktopComposeUiTest(width = 980, height = 600) {
        setContent {
          SunlightTheme(ThemeChoice.DARK) {
            QuickPanel(state = state, os = Os.MAC, shortcut = "⌘ Space", inset = 0.dp)
          }
        }
        waitForIdle()

        // Default previewing=false shows rich full-width Sun-Gold Calculator card with 1-click Copy button!
        assertFalse(state.previewing.value)
        onNodeWithTag("quick_calc_row").assertIsDisplayed()
        onNodeWithTag("quick_calc_copy_btn").assertIsDisplayed()
        assertTrue(onAllNodesWithText("81,000").fetchSemanticsNodes().isNotEmpty())
        assertTrue(onAllNodesWithText("Nothing matches", substring = true, ignoreCase = true).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("Reveal").fetchSemanticsNodes().isEmpty(), "File-only Reveal hint must be hidden on Calculator row")
        assertTrue(onAllNodesWithText("Copy path").fetchSemanticsNodes().isEmpty(), "File-only Copy path hint must be hidden on Calculator row")

        onNodeWithTag("quick_calc_copy_btn").performClick()
        waitForIdle()
        assertEquals(listOf("81000"), api.copiedTexts)
        onNodeWithText("✓ Copied").assertIsDisplayed()

        // Toggling optional side preview ON (Tab / Cmd+Y / Space) reveals full CalcQuickPreview pane on the right!
        state.togglePreview()
        waitForIdle()
        assertTrue(state.previewing.value)
        onNodeWithTag("quick_calc_preview").assertIsDisplayed()
        assertTrue(onAllNodesWithText("81,000").fetchSemanticsNodes().size >= 2)

        // Arrow down moves to the matching file hit below and restores file preview + Reveal footer action
        state.onKey(QuickKey.DOWN)
        waitForIdle()
        onNodeWithText("Reveal").assertIsDisplayed()
      }
    } finally {
      scope.cancel()
    }
  }

  @Test fun renderQuickPanelCalcScreenshots() {
    Strings.use(Locale.ENGLISH)
    val outDir = System.getenv("TRAWL_SHOTS_OUT_DIR")?.let(::File) ?: Files.createTempDirectory("trawl-quick-widget-v2-shots").toFile()
    outDir.mkdirs()

    fun renderShot(
      theme: ThemeChoice,
      query: String,
      hits: List<QuickHit>,
      fileName: String,
      preview: Boolean = true,
    ) {
      val api = FakeCalcApi({ hits })
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
      try {
        val state = QuickPanelState(api, scope, onClose = {}, debounceMs = 0L)
        state.reset()
        state.setQuery(query)
        if (preview) state.togglePreview()
        val panelSize = QuickPanelSizing.of(1512, 982, preview = preview, compact = false)
        val inset = SunPanel.ShadowInset
        val winW = panelSize.width + inset.value.toInt() * 2
        val winH = panelSize.height + inset.value.toInt() * 2
        val left = QuickPanelSizing.left(0, 1512, winW)
        val top = QuickPanelSizing.top(0, 982, panelSize.height) - inset.value.toInt()

        runDesktopComposeUiTest(width = 1512, height = 982) {
          setContent {
            val bg = if (theme == ThemeChoice.DARK) {
              Brush.linearGradient(listOf(Color(0xFF0E1117), Color(0xFF171B24), Color(0xFF11131A)))
            } else {
              Brush.linearGradient(listOf(Color(0xFFECE5D8), Color(0xFFF4EFE4), Color(0xFFE5DDD0)))
            }
            SunlightTheme(theme) {
              Box(Modifier.fillMaxSize().background(bg)) {
                Box(Modifier.offset(x = left.dp, y = top.dp).size(winW.dp, winH.dp)) {
                  QuickPanel(state = state, os = Os.MAC, shortcut = "⌘ Space", inset = inset)
                }
              }
            }
          }
          waitForIdle()
          ImageIO.write(captureToImage().toAwtImage(), "png", File(outDir, fileName))
        }
      } finally {
        scope.cancel()
      }
    }

    renderShot(
      theme = ThemeChoice.DARK,
      query = "100 km to miles",
      hits = listOf(
        QuickHit(sampleFile(21, "Documents/Travel", "Kigali_Road_Trip_Distances.pdf", FileKind.PDF, 920_000L), "Kampala to Entebbe route ~40 km · regional mileage log"),
        QuickHit(sampleFile(22, "Downloads", "Vehicle_Mileage_Log_2026.xlsx", FileKind.DOCUMENT, 340_000L), "Monthly fuel & km distance summary"),
      ),
      fileName = "qp2-calc-1512x982-dark.png",
      preview = true,
    )

    renderShot(
      theme = ThemeChoice.LIGHT,
      query = "18% of 450000",
      hits = listOf(
        QuickHit(sampleFile(31, "Documents/Finance", "URA_VAT_Assessment_2026.pdf", FileKind.PDF, 1_840_000L), "Standard 18% VAT calculation on 450,000 UGX invoice"),
        QuickHit(sampleFile(32, "Downloads", "Quarterly_Invoice_Summary.pdf", FileKind.PDF, 680_000L), "Net subtotal 450,000 · VAT 18%"),
      ),
      fileName = "qp2-calc-1512x982-light.png",
      preview = false,
    )

    listOf("qp2-calc-1512x982-dark.png", "qp2-calc-1512x982-light.png").forEach { name ->
      val f = File(outDir, name)
      assertTrue(f.exists() && f.length() > 10_000L, "Expected rendered PNG $name")
    }
  }
}
