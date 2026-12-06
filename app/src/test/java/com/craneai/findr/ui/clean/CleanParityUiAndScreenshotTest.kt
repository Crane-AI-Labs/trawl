package com.craneai.findr.ui.clean

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import com.craneai.findr.clean.DataMapEdge
import com.craneai.findr.clean.DataMapPoint
import com.craneai.findr.clean.DataMapProjection
import com.craneai.findr.clean.DataMapTopicChip
import com.craneai.findr.clean.OrganizationApplyResult
import com.craneai.findr.clean.OrganizationPlan
import com.craneai.findr.clean.OrganizationUndoResult
import com.craneai.findr.clean.OrganizeStrategy
import com.craneai.findr.clean.ProposedFolder
import com.craneai.findr.clean.ProposedMove
import com.craneai.findr.clean.StoredOrgBatch
import com.craneai.findr.clean.TopicsSnapshot
import com.craneai.findr.clean.VirtualTopic
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FindrSettings
import com.craneai.findr.core.Forgotten
import com.craneai.findr.core.IndexStatus
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.PrivateLook
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SearchEngine
import com.craneai.findr.core.SearchResults
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.PreviewBlur
import com.craneai.findr.ui.search.SlimTopStrip
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.ThemeMode
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
 * UI, accessibility (`360dp @ 200% fontScale`), 7-tap Data Map trigger, Privacy Blur, and Light/Dark visual
 * screenshot verification for TopicsScreen, OrganizeScreen, and DataMapOverlay.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp-xxhdpi")
class CleanParityUiAndScreenshotTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private fun saveShot(name: String) {
    val dir = File(System.getenv("ANDROID_PARITY_SHOTS_DIR") ?: "build/parity-shots").also { it.mkdirs() }
    File(dir, "$name.png").outputStream().use {
      rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
    }
  }

  private fun sampleFile(
    id: Long,
    name: String,
    rel: String,
    kind: FileKind,
    size: Long = 240_000L,
    looksPrivate: Float? = null,
  ) = IndexedFile(
    id = id,
    uri = "fake://$id/$name",
    relativePath = rel,
    name = name,
    kind = kind,
    mimeType = null,
    sizeBytes = size,
    modifiedMillis = 1_720_000_000_000L + id * 1000L,
    looksPrivate = looksPrivate,
  )

  private fun sampleTopicsState(): TopicsUiState {
    val t1Files = listOf(
      sampleFile(1L, "Solar_Inverter_Invoice_2026.pdf", "Download/", FileKind.PDF, 312_000L),
      sampleFile(2L, "UMEME_Receipt_March.pdf", "Documents/Bills/", FileKind.PDF, 185_000L),
      sampleFile(3L, "Hardware_Tax_Receipt.jpg", "DCIM/Receipts/", FileKind.IMAGE, 940_000L),
      sampleFile(4L, "Supplier_Payment_Slip.pdf", "Download/", FileKind.PDF, 128_000L),
    )
    val t2Files = listOf(
      sampleFile(5L, "Kampala_Entebbe_Boarding.pdf", "Download/", FileKind.PDF, 420_000L),
      sampleFile(6L, "Serena_Hotel_Booking.pdf", "Documents/Travel/", FileKind.PDF, 290_000L),
      sampleFile(7L, "Bwindi_Private_Portrait.jpg", "DCIM/Camera/", FileKind.IMAGE, 2_100_000L, looksPrivate = 0.92f),
    )
    val t3Files = listOf(
      sampleFile(8L, "Crane_AI_NDA_Signed.pdf", "Documents/Legal/", FileKind.PDF, 512_000L),
      sampleFile(9L, "Board_Resolution_2026.pdf", "Documents/Legal/", FileKind.PDF, 388_000L),
      sampleFile(10L, "Partnership_Agreement.pdf", "Download/", FileKind.PDF, 640_000L),
    )
    val snap = TopicsSnapshot(
      topics = listOf(
        VirtualTopic("topic:0:receipts", "Solar — Receipts & Invoices", 0, t1Files, listOf("Download" to 2, "Documents/Bills" to 1, "DCIM/Receipts" to 1), listOf(FileKind.PDF to 3, FileKind.IMAGE to 1), 0.78f),
        VirtualTopic("topic:1:travel", "Kampala — Travel & Bookings", 1, t2Files, listOf("Download" to 1, "Documents/Travel" to 1, "DCIM/Camera" to 1), listOf(FileKind.PDF to 2, FileKind.IMAGE to 1), 0.74f),
        VirtualTopic("topic:2:legal", "Legal & Governance", 2, t3Files, listOf("Documents/Legal" to 2, "Download" to 1), listOf(FileKind.PDF to 3), 0.81f),
      ),
      ambientFiles = emptyList(),
      sampledFiles = 42,
      tookMs = 38L,
    )
    return TopicsUiState(loading = false, snapshot = snap)
  }

  private fun sampleOrganizeState(): OrganizeUiState {
    val inv1 = sampleFile(11L, "March_Electricity_Invoice.pdf", "Download/", FileKind.PDF)
    val inv2 = sampleFile(12L, "Solar_Panel_Receipt.pdf", "Download/", FileKind.PDF)
    val apk1 = sampleFile(13L, "trawl-1.2.0-arm64.apk", "Download/", FileKind.OTHER)
    val apk2 = sampleFile(14L, "keyboard-offline.apk", "Download/", FileKind.OTHER)
    val trip1 = sampleFile(15L, "Entebbe_Flight_Ticket.pdf", "Download/", FileKind.PDF)
    val trip2 = sampleFile(16L, "Kigali_Hotel_Confirmation.pdf", "Download/", FileKind.PDF)
    val plan = OrganizationPlan(
      sourceLabel = "Download",
      sourceRelFolder = "Download/",
      destinationRoot = "/storage/emulated/0/Download",
      strategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
      folders = listOf(
        ProposedFolder("magnet:Documents/Invoices/", "Invoices", "/storage/emulated/0/Documents/Invoices", "Documents/Invoices/", true, 0.84f, listOf(ProposedMove(inv1, "", 0.86f), ProposedMove(inv2, "", 0.82f))),
        ProposedFolder("cluster:0:Travel", "Travel & Bookings", "/storage/emulated/0/Download/Travel & Bookings", "Download/Travel & Bookings/", false, 0.77f, listOf(ProposedMove(trip1, "", 0.78f), ProposedMove(trip2, "", 0.76f))),
        ProposedFolder("fallback-installers:Installers", "Installers", "/storage/emulated/0/Download/Installers", "Download/Installers/", false, null, listOf(ProposedMove(apk1, "", null), ProposedMove(apk2, "", null))),
      ),
      untouched = emptyList(),
      tookMs = 24L,
    )
    return OrganizeUiState(
      folders = listOf("Download/" to 18, "Documents/" to 42, "Pictures/" to 120),
      selectedRelFolder = "Download/",
      strategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
      plan = plan,
    )
  }

  private fun sampleDataMapState(): DataMapUiState {
    val pts = ArrayList<DataMapPoint>()
    val edges = ArrayList<DataMapEdge>()
    val topics = listOf(
      Triple("t0", "Receipts & Invoices", 0),
      Triple("t1", "Travel & Bookings", 1),
      Triple("t2", "Legal & Governance", 2),
    )
    val chips = ArrayList<DataMapTopicChip>()
    var id = 100L
    for ((ti, meta) in topics.withIndex()) {
      val angle = ti * 2.1
      val cx = (cos(angle) * 0.55).toFloat()
      val cy = (sin(angle) * 0.45).toFloat()
      val cz = ((ti - 1) * 0.35f)
      val start = pts.size
      repeat(8) { k ->
        val f = sampleFile(id++, "${meta.second.replace(" ", "_")}_$k.pdf", "Documents/", FileKind.PDF)
        val a2 = k * 0.8
        pts += DataMapPoint(f, cx + (cos(a2) * 0.14).toFloat(), cy + (sin(a2) * 0.14).toFloat(), cz + ((k % 3) - 1) * 0.08f, meta.first, meta.second, meta.third, "Documents")
      }
      for (k in 0 until 7) edges += DataMapEdge(start + k, start + k + 1, meta.third, meta.first)
      chips += DataMapTopicChip(meta.first, meta.second, meta.third, 8, 2, cx, cy, cz)
    }
    repeat(48) { k ->
      val f = sampleFile(id++, "ambient_$k.jpg", "Pictures/", FileKind.IMAGE)
      val a = k * 0.45
      pts += DataMapPoint(f, (cos(a) * 0.92).toFloat(), (sin(a * 1.3) * 0.80).toFloat(), (sin(a * 0.7) * 0.70).toFloat(), null, null, -1, "Pictures")
    }
    return DataMapUiState(
      open = true,
      loading = false,
      projection = DataMapProjection(pts, chips, edges, tookMs = 19L),
    )
  }

  @Test fun sevenTapLogoTriggersDataMapEasterEgg() {
    var launched = 0
    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        SlimTopStrip(
          visible = true,
          statusText = null,
          totalFiles = 1_240,
          onOpenSettings = {},
          onOpenTopics = {},
          onOpenDataMap = { launched++ },
        )
      }
    }
    repeat(6) { rule.onNodeWithTag("trawl-logo-header").performClick() }
    assertEquals("6 taps must NOT trigger Data Map yet", 0, launched)
    rule.onNodeWithTag("trawl-logo-header").performClick()
    assertEquals("7th tap on Trawl logo must launch Data Map", 1, launched)
  }

  @Test fun renderTopicsLightAndDarkAndVerifyTopicDetailNavigation() {
    val state = sampleTopicsState()
    val blur = PreviewBlur(enabled = true, threshold = PrivateLook.MAIN_APP_THRESHOLD)
    var selected: String? = null

    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        CompositionLocalProvider(LocalPreviewBlur provides blur) {
          TopicsScreen(state, onLoad = {}, onSelectTopic = { selected = it }, onOpenFile = {}, onOpenOrganize = {}, onBack = {})
        }
      }
    }
    rule.onNodeWithTag("topics-grid").assertIsDisplayed()
    rule.onNodeWithText("Solar — Receipts & Invoices").assertIsDisplayed()
    saveShot("topics_light")
    rule.onNodeWithTag("topic-card-topic:0:receipts").performClick()
    assertEquals("topic:0:receipts", selected)
  }

  @Test fun renderTopicsDark() {
    val state = sampleTopicsState()
    val blur = PreviewBlur(enabled = true, threshold = PrivateLook.MAIN_APP_THRESHOLD)
    rule.setContent {
      FindrTheme(mode = ThemeMode.DARK) {
        CompositionLocalProvider(LocalPreviewBlur provides blur) {
          TopicsScreen(state, onLoad = {}, onSelectTopic = {}, onOpenFile = {}, onOpenOrganize = {}, onBack = {})
        }
      }
    }
    rule.onNodeWithTag("topics-grid").assertIsDisplayed()
    saveShot("topics_dark")
  }

  @Test fun renderOrganizeLightAndDarkAndVerifyHonestAccessGate() {
    val state = sampleOrganizeState()
    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        OrganizeScreen(
          state = state,
          hasAllFilesAccess = true,
          onLoad = {},
          onSelectFolder = {},
          onSelectStrategy = {},
          onToggleExclude = {},
          onApply = {},
          onUndo = {},
          onAllowAccess = {},
          onBack = {},
        )
      }
    }
    rule.onNodeWithTag("organize-plan-list").assertIsDisplayed()
    rule.onNodeWithTag("organize-apply-btn").assertIsDisplayed()
    saveShot("organize_light")
  }

  @Test fun renderOrganizeDarkAndNoAccessGate() {
    val state = sampleOrganizeState()
    rule.setContent {
      FindrTheme(mode = ThemeMode.DARK) {
        OrganizeScreen(
          state = state,
          hasAllFilesAccess = false,
          onLoad = {},
          onSelectFolder = {},
          onSelectStrategy = {},
          onToggleExclude = {},
          onApply = {},
          onUndo = {},
          onAllowAccess = {},
          onBack = {},
        )
      }
    }
    rule.onNodeWithTag("organize-access-banner").assertIsDisplayed()
    saveShot("organize_dark")
  }

  @Test fun renderDataMapObservatoryWithSelectedStar() {
    val state = sampleDataMapState()
    val blur = PreviewBlur(enabled = true, threshold = PrivateLook.MAIN_APP_THRESHOLD)
    rule.setContent {
      FindrTheme(mode = ThemeMode.DARK) {
        CompositionLocalProvider(LocalPreviewBlur provides blur) {
          DataMapOverlay(
            state = state,
            onClose = {},
            onRetry = {},
            onOpenFile = {},
            runIntroAnimation = false,
            initialSelectedIndex = 0,
          )
        }
      }
    }
    rule.onNodeWithTag("datamap-canvas").assertIsDisplayed()
    rule.onNodeWithTag("datamap-star-card").assertIsDisplayed()
    rule.onNodeWithTag("datamap-topic-chips").assertIsDisplayed()
    saveShot("datamap_observatory")
  }

  @Test
  @Config(qualifiers = "w360dp-h640dp-hdpi")
  fun androidGo360dp200PercentFontScaleRendersCleanlyWithoutCrashOrClip() {
    val orgState = sampleOrganizeState()
    rule.setContent {
      val base = LocalDensity.current
      CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
        FindrTheme(mode = ThemeMode.LIGHT) {
          OrganizeScreen(
            state = orgState,
            hasAllFilesAccess = true,
            onLoad = {},
            onSelectFolder = {},
            onSelectStrategy = {},
            onToggleExclude = {},
            onApply = {},
            onUndo = {},
            onAllowAccess = {},
            onBack = {},
          )
        }
      }
    }
    rule.onNodeWithTag("organize-screen").assertIsDisplayed()
    rule.onNodeWithTag("organize-apply-btn").assertIsDisplayed()
    val bounds = rule.onNodeWithTag("organize-apply-btn").fetchSemanticsNode().boundsInRoot
    assertTrue("Apply button must stay inside 360dp window", bounds.right <= rule.onRoot().fetchSemanticsNode().boundsInRoot.right + 1f)
    saveShot("organize_go_360dp_200pct")
  }

  @Test fun topicsDetailAndDataMapRespectPrivacyBlurRevealGateBeforeOpening() {
    val privatePhoto = sampleFile(77L, "Private_Beach.jpg", "DCIM/Private/", FileKind.IMAGE, looksPrivate = 0.94f)
    val topicState = TopicsUiState(
      loading = false,
      snapshot = TopicsSnapshot(
        topics = listOf(VirtualTopic("t-priv", "Summer Photos", 0, listOf(privatePhoto), listOf("DCIM/Private" to 1), listOf(FileKind.IMAGE to 1), 0.8f)),
        ambientFiles = emptyList(),
        sampledFiles = 1,
        tookMs = 1L,
      ),
      selectedTopicId = "t-priv",
    )
    val blur = PreviewBlur(enabled = true, threshold = PrivateLook.MAIN_APP_THRESHOLD)
    var openedCount = 0

    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        CompositionLocalProvider(LocalPreviewBlur provides blur) {
          TopicsScreen(topicState, onLoad = {}, onSelectTopic = {}, onOpenFile = { openedCount++ }, onOpenOrganize = {}, onBack = {})
        }
      }
    }
    // 1st tap on blurred row reveals the photo and MUST NOT launch FileActions.open!
    rule.onNodeWithTag("topic-detail-row-77").performClick()
    assertEquals("First tap on blurred private photo must reveal, not open", 0, openedCount)
    // 2nd tap after reveal opens the file.
    rule.onNodeWithTag("topic-detail-row-77").performClick()
    assertEquals("Second tap after reveal must open the photo", 1, openedCount)
  }

  @Test fun dataMapStarCardRespectsPrivacyBlurRevealAnd200PercentStacking() {
    val privatePhoto = sampleFile(88L, "Private_Portrait_Long_Name.jpg", "DCIM/Secret/", FileKind.IMAGE, looksPrivate = 0.95f)
    val state = DataMapUiState(
      open = true,
      loading = false,
      projection = DataMapProjection(
        points = listOf(DataMapPoint(privatePhoto, 0f, 0f, 0f, "t0", "Portraits", 0, "DCIM/Secret")),
        topics = listOf(DataMapTopicChip("t0", "Portraits", 0, 1, 1, 0f, 0f, 0f)),
        edges = emptyList(),
        tookMs = 5L,
      ),
    )
    val blur = PreviewBlur(enabled = true, threshold = PrivateLook.MAIN_APP_THRESHOLD)
    var opened = 0
    rule.setContent {
      val base = LocalDensity.current
      CompositionLocalProvider(
        LocalDensity provides Density(base.density, fontScale = 2.0f),
        LocalPreviewBlur provides blur,
      ) {
        FindrTheme(mode = ThemeMode.DARK) {
          DataMapOverlay(state, onClose = {}, onRetry = {}, onOpenFile = { opened++ }, runIntroAnimation = false, initialSelectedIndex = 0)
        }
      }
    }
    rule.onNodeWithTag("datamap-star-card").assertIsDisplayed()
    rule.onNodeWithTag("datamap-open-star-btn").performClick()
    assertEquals("First tap on blurred star action must reveal, not open", 0, opened)
    rule.onNodeWithTag("datamap-open-star-btn").performClick()
    assertEquals("Second tap after reveal must open star file", 1, opened)
  }

  @Test fun cleanViewModelClearsCachesOnSensitiveToggleAndCancelsStaleFolderScans() {
    val app = RuntimeEnvironment.getApplication()
    val revealedFlow = MutableStateFlow(true)
    val settingsFlow = MutableStateFlow(FindrSettings(showSensitive = false))
    val stubEngine = object : SearchEngine {
      override val status: StateFlow<IndexStatus> = MutableStateFlow(IndexStatus())
      override val settings: StateFlow<FindrSettings> = settingsFlow
      override val sensitiveRevealed: StateFlow<Boolean> = revealedFlow
      override suspend fun search(query: String, filter: KindFilter, limit: Int, view: ResultView) = SearchResults(query, emptyList(), 0, 0, false)
      override suspend fun recent(filter: KindFilter, limit: Int, view: ResultView) = emptyList<IndexedFile>()
      override fun startIndexing() {}
      override fun pauseIndexing() {}
      override fun resumeIndexing() {}
      override suspend fun deleteIndex() = Forgotten(0, 0, 0)
      override suspend fun updateSettings(transform: (FindrSettings) -> FindrSettings) { settingsFlow.value = transform(settingsFlow.value) }
    }
    val slowGate = CompletableDeferred<Unit>()
    val stubService = object : CleanService {
      override suspend fun discoverTopics(includeSensitive: Boolean) = sampleTopicsState().snapshot!!
      override suspend fun buildDataMap(includeSensitive: Boolean) = sampleDataMapState().projection!!
      override suspend fun organizableFolders(includeSensitive: Boolean) = listOf("Download/" to 10, "Documents/" to 4)
      override suspend fun planOrganize(relFolder: String, strategy: OrganizeStrategy, includeSensitive: Boolean): OrganizationPlan {
        if (relFolder == "Download/") slowGate.await()
        return OrganizationPlan(relFolder.trimEnd('/'), relFolder, "/storage/emulated/0/$relFolder", strategy, emptyList(), emptyList(), 1L)
      }
      override suspend fun applyOrganize(plan: OrganizationPlan, excludedFileIds: Set<Long>) = OrganizationApplyResult(null, 0, 0, emptyList(), emptyList(), emptyMap())
      override suspend fun undoOrganize(batchId: String) = OrganizationUndoResult(batchId, 0, emptyList(), emptyMap())
      override suspend fun recentUndoBatches() = emptyList<StoredOrgBatch>()
    }

    val vm = CleanViewModel(app, stubEngine, stubService)
    vm.loadTopics()
    vm.openDataMap()
    vm.selectFolder("Download/") // slow scan in flight
    vm.selectFolder("Documents/") // fast scan cancels Download/
    slowGate.complete(Unit)
    repeat(10) {
      shadowOf(android.os.Looper.getMainLooper()).idle()
      Thread.sleep(15)
    }
    assertEquals("Fast Documents/ scan must win and never be overwritten by cancelled Download/ scan", "Documents/", vm.organize.value.plan?.sourceRelFolder)
    assertTrue("Topics snapshot loaded", vm.topics.value.snapshot != null)
    assertTrue("Data Map open before lock", vm.dataMap.value.open)

    // Flip sensitiveRevealed true -> false: ALL caches and Data Map MUST clear immediately!
    revealedFlow.value = false
    repeat(10) {
      shadowOf(android.os.Looper.getMainLooper()).idle()
      Thread.sleep(15)
    }
    assertNull("Topics cache must clear when sensitive files are hidden/locked", vm.topics.value.snapshot)
    assertNull("Organize plan must clear when sensitive files are hidden/locked", vm.organize.value.plan)
    assertTrue("Organize folders must clear when sensitive files are hidden/locked", vm.organize.value.folders.isEmpty())
    assertEquals("Data Map must close & free projection when sensitive files are hidden/locked", false, vm.dataMap.value.open)
    assertNull("Data Map projection must be null after close", vm.dataMap.value.projection)
  }
}
