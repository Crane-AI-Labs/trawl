package com.craneai.findr.ui.clean

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.os.ParcelFileDescriptor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.exifinterface.media.ExifInterface
import com.craneai.findr.clean.CleanBucket
import com.craneai.findr.clean.CleanGroupItem
import com.craneai.findr.clean.CleanHubTab
import com.craneai.findr.clean.CleanSnapshot
import com.craneai.findr.clean.DataMapProjection
import com.craneai.findr.clean.DuplicateGroup
import com.craneai.findr.clean.KeepReason
import com.craneai.findr.clean.OrganizationApplyResult
import com.craneai.findr.clean.OrganizationPlan
import com.craneai.findr.clean.OrganizationUndoResult
import com.craneai.findr.clean.OrganizeStrategy
import com.craneai.findr.clean.ProposedFolder
import com.craneai.findr.clean.ProposedMove
import com.craneai.findr.clean.SafeTrashHelper
import com.craneai.findr.clean.StoredOrgBatch
import com.craneai.findr.clean.TopicsSnapshot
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
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.ThemeMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import org.robolectric.shadows.ShadowContentResolver

/**
 * Visual screenshot & interactive UI tests for:
 * - Mobile-First Clean & Organize Hub (`CleanHubScreen`)
 * - Concept A 2-Up Side-by-Side Comparison Cards (`162×158 dp` S24 / `142×138 dp` Go + peek of #3)
 * - 2-Column Visual Gallery Grids (Old Screenshots & Large Videos with duration badges)
 * - Full-Screen 50/50 Sliding Split Loupe (`CleanSplitCompareSheet`) with Privacy Blur & `Keep Top`/`Keep Bottom`
 * - In-App File Preview (`CleanFilePreviewSheet`) with EXIF rotation & Privacy Blur gate
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class CleanHubScreenshotTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private fun saveShot(name: String, tag: String? = null) {
    val dirPath = System.getenv("PARITY_SHOTS_DIR")
      ?: System.getenv("ANDROID_PARITY_SHOTS_DIR")
      ?: "build/parity-shots"
    val dir = File(dirPath).also { it.mkdirs() }
    val node = if (tag != null) rule.onNodeWithTag(tag) else rule.onRoot()
    File(dir, "$name.png").outputStream().use {
      node.captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
    }
  }

  /** Creates a crisp synthetic landscape JPEG file on disk so Split Loupe & thumbnails render real imagery! */
  private fun makeSampleJpeg(name: String, topColor: Int, botColor: Int, accentColor: Int): File {
    val dir = File(RuntimeEnvironment.getApplication().cacheDir, "clean_shot_samples").apply { mkdirs() }
    val out = File(dir, name)
    if (!out.exists()) {
      val bmp = Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888)
      val c = Canvas(bmp)
      val bg = Paint().apply {
        shader = LinearGradient(0f, 0f, 0f, 360f, topColor, botColor, Shader.TileMode.CLAMP)
      }
      c.drawRect(0f, 0f, 480f, 360f, bg)
      val sun = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }
      c.drawCircle(340f, 115f, 52f, sun)
      val hill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.argb(190, 32, 48, 38) }
      c.drawCircle(140f, 380f, 210f, hill)
      c.drawCircle(380f, 395f, 190f, hill)
      out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
      bmp.recycle()
    }
    return out
  }

  private fun sampleFile(
    id: Long,
    name: String,
    rel: String,
    kind: FileKind,
    size: Long,
    looksPrivate: Float? = null,
    durationMs: Long? = null,
    diskFile: File? = null,
  ) = IndexedFile(
    id = id,
    uri = diskFile?.toURI()?.toString() ?: "fake://$id/$name",
    relativePath = rel,
    name = name,
    kind = kind,
    mimeType = null,
    sizeBytes = size,
    modifiedMillis = 1_760_000_000_000L + id * 86_400_000L,
    width = if (kind == FileKind.IMAGE || kind == FileKind.SCREENSHOT) 4032 else null,
    height = if (kind == FileKind.IMAGE || kind == FileKind.SCREENSHOT) 3024 else null,
    durationMs = durationMs,
    looksPrivate = looksPrivate,
  )

  private fun sampleSnapshot(): CleanSnapshot {
    val sunsetOrig = makeSampleJpeg("sunset_orig.jpg", AndroidColor.rgb(248, 165, 72), AndroidColor.rgb(88, 52, 92), AndroidColor.rgb(255, 224, 102))
    val sunsetCopy = makeSampleJpeg("sunset_copy.jpg", AndroidColor.rgb(235, 148, 68), AndroidColor.rgb(74, 46, 84), AndroidColor.rgb(250, 210, 92))
    val sunsetThird = makeSampleJpeg("sunset_third.jpg", AndroidColor.rgb(218, 128, 72), AndroidColor.rgb(60, 42, 74), AndroidColor.rgb(244, 195, 84))

    val repoIcon = sampleFile(1L, "trawl_logo.png", "Projects/trawl-site/public/", FileKind.IMAGE, 840_000L, diskFile = sunsetOrig)
    val looseIcon = sampleFile(2L, "trawl_logo (1).png", "Download/", FileKind.IMAGE, 840_000L, diskFile = sunsetCopy)
    val pdfKeep = sampleFile(3L, "Q3_Supplier_Invoice.pdf", "Documents/Invoices/", FileKind.PDF, 4_200_000L)
    val pdfDup = sampleFile(4L, "Q3_Supplier_Invoice copy.pdf", "Download/", FileKind.PDF, 4_200_000L)

    // 3-shot burst in Similar Photos (tests 2-up + peek of #3 + Split Loupe pager!)
    val burst1 = sampleFile(5L, "IMG_20261110_184201.jpg", "DCIM/Camera/", FileKind.IMAGE, 4_800_000L, diskFile = sunsetOrig)
    val burst2 = sampleFile(6L, "IMG_20261110_184202.jpg", "WhatsApp Images/", FileKind.IMAGE, 1_100_000L, diskFile = sunsetCopy)
    val burst3 = sampleFile(19L, "IMG_20261110_184203.jpg", "DCIM/Camera/", FileKind.IMAGE, 4_500_000L, diskFile = sunsetThird)

    val bigVid1 = sampleFile(7L, "Kampala_Drone_4K.mp4", "Movies/", FileKind.VIDEO, 480_000_000L, durationMs = 42_000L)
    val bigVid2 = sampleFile(17L, "Entebbe_Sunset.mp4", "DCIM/Camera/", FileKind.VIDEO, 165_000_000L, durationMs = 118_000L)
    val bigPdf = sampleFile(18L, "Architecture_Archive.pdf", "Documents/Plans/", FileKind.PDF, 38_000_000L)
    val oldShot1 = sampleFile(8L, "Screenshot_20260902.png", "Pictures/Screenshots/", FileKind.SCREENSHOT, 1_900_000L, diskFile = sunsetOrig)
    val oldShot2 = sampleFile(16L, "Screenshot_20260819.png", "Pictures/Screenshots/", FileKind.SCREENSHOT, 1_400_000L, diskFile = sunsetCopy)

    val exactGroups = listOf(
      DuplicateGroup(
        id = "exact:1",
        kind = CleanBucket.EXACT_DUPLICATES,
        items = listOf(
          CleanGroupItem(pdfKeep, keepRecommended = true, keepReason = KeepReason.ORGANIZED_FOLDER, similarity = 1.0f),
          CleanGroupItem(pdfDup, keepRecommended = false, keepReason = null, similarity = 1.0f),
        ),
        reclaimableBytes = pdfDup.sizeBytes,
      ),
      DuplicateGroup(
        id = "exact:2",
        kind = CleanBucket.EXACT_DUPLICATES,
        items = listOf(
          CleanGroupItem(repoIcon, keepRecommended = true, keepReason = KeepReason.PROJECT_ASSET, similarity = 1.0f),
          CleanGroupItem(looseIcon, keepRecommended = false, keepReason = null, similarity = 1.0f),
        ),
        reclaimableBytes = looseIcon.sizeBytes,
      ),
    )
    val similarGroups = listOf(
      DuplicateGroup(
        id = "similar:5",
        kind = CleanBucket.SIMILAR_PHOTOS,
        items = listOf(
          CleanGroupItem(burst1, keepRecommended = true, keepReason = KeepReason.HIGHEST_RES, similarity = 1.0f),
          CleanGroupItem(burst2, keepRecommended = false, keepReason = null, similarity = 0.98f),
          CleanGroupItem(burst3, keepRecommended = false, keepReason = null, similarity = 0.97f),
        ),
        reclaimableBytes = burst2.sizeBytes + burst3.sizeBytes,
        matchPercent = 98,
      ),
    )
    return CleanSnapshot(
      exactGroups = exactGroups,
      similarGroups = similarGroups,
      largeFiles = listOf(bigVid1, bigVid2, bigPdf),
      oldScreenshots = listOf(oldShot1, oldShot2),
      scannedFiles = 128,
      imageVectorsAvailable = 42,
      tookMs = 19L,
    )
  }

  private fun sampleOrganizeState(): OrganizeUiState {
    val inv1 = sampleFile(11L, "March_Electricity_Invoice.pdf", "Download/", FileKind.PDF, 310_000L)
    val inv2 = sampleFile(12L, "Solar_Panel_Receipt.pdf", "Download/", FileKind.PDF, 240_000L)
    val trip1 = sampleFile(13L, "Entebbe_Boarding_Pass.pdf", "Download/", FileKind.PDF, 195_000L)
    val trip2 = sampleFile(14L, "Kigali_Hotel_Booking.pdf", "Download/", FileKind.PDF, 220_000L)
    return OrganizeUiState(
      folders = listOf("Download/" to 18, "Documents/" to 42, "Pictures/" to 120),
      selectedRelFolder = "Download/",
      strategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
      plan = OrganizationPlan(
        sourceLabel = "Download",
        sourceRelFolder = "Download/",
        destinationRoot = "/storage/emulated/0/Download",
        strategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
        folders = listOf(
          ProposedFolder("magnet:Invoices", "Invoices", "/storage/emulated/0/Documents/Invoices", "Documents/Invoices/", true, 0.85f, listOf(ProposedMove(inv1, "", 0.86f), ProposedMove(inv2, "", 0.84f))),
          ProposedFolder("cluster:Travel", "Travel & Bookings", "/storage/emulated/0/Download/Travel & Bookings", "Download/Travel & Bookings/", false, 0.78f, listOf(ProposedMove(trip1, "", 0.79f), ProposedMove(trip2, "", 0.77f))),
        ),
        untouched = emptyList(),
        tookMs = 15L,
      ),
    )
  }

  @Test fun renderCleanHubOverviewS24LightAndDark() {
    var mode by mutableStateOf(ThemeMode.LIGHT)
    val cleanState = CleanReclaimUiState(activeTab = CleanHubTab.CLEAN, snapshot = sampleSnapshot())
    val orgState = sampleOrganizeState()

    rule.setContent {
      FindrTheme(mode = mode) {
        CleanHubScreen(
          cleanState = cleanState,
          organizeState = orgState,
          hasAllFilesAccess = true,
          onSelectTab = {},
          onLoadClean = {},
          onOpenBucket = {},
          onToggleCleanSelected = {},
          onSelectRecommendedInBucket = {},
          onToggleGroupRecommended = {},
          onClearCleanSelection = {},
          onRequestTrashSelected = {},
          onLoadOrganize = {},
          onSelectOrganizeFolder = {},
          onSelectOrganizeStrategy = {},
          onToggleOrganizeExclude = {},
          onApplyOrganize = {},
          onUndoOrganize = {},
          onAllowAccess = {},
          onOpenExternal = {},
          onShareFile = {},
          onBack = {},
        )
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("clean-hub-segmented-switch").assertIsDisplayed()
    rule.onNodeWithTag("clean-hero-card").assertIsDisplayed()
    rule.onNodeWithTag("clean-bucket-card-exact").assertIsDisplayed()
    rule.onNodeWithTag("clean-bucket-card-similar").assertIsDisplayed()
    rule.onNodeWithTag("clean-bucket-card-large").assertIsDisplayed()
    rule.onNodeWithTag("clean-bucket-card-screenshots").assertIsDisplayed()
    saveShot("clean_hub_overview_s24_light")

    mode = ThemeMode.DARK
    rule.waitForIdle()
    saveShot("clean_hub_overview_s24_dark")
  }

  @Test fun renderConceptA2UpLightDarkGalleryAndFullScreenSplitLoupe() {
    val snap = sampleSnapshot()
    var mode by mutableStateOf(ThemeMode.LIGHT)
    var cleanState by mutableStateOf(
      CleanReclaimUiState(
        activeTab = CleanHubTab.CLEAN,
        activeBucket = CleanBucket.SIMILAR_PHOTOS,
        snapshot = snap,
        selectedIds = setOf(6L, 19L),
      ),
    )
    val orgState = sampleOrganizeState()

    rule.setContent {
      FindrTheme(mode = mode) {
        CleanHubScreen(
          cleanState = cleanState,
          organizeState = orgState,
          hasAllFilesAccess = true,
          onSelectTab = { tab -> cleanState = cleanState.copy(activeTab = tab, activeBucket = null) },
          onLoadClean = {},
          onOpenBucket = { b -> cleanState = cleanState.copy(activeBucket = b, selectedIds = emptySet()) },
          onToggleCleanSelected = { id ->
            val next = if (id in cleanState.selectedIds) cleanState.selectedIds - id else cleanState.selectedIds + id
            cleanState = cleanState.copy(selectedIds = next)
          },
          onApplySplitDecision = { add, remove ->
            cleanState = cleanState.copy(selectedIds = (cleanState.selectedIds - remove) + add)
          },
          onSelectRecommendedInBucket = {},
          onToggleGroupRecommended = {},
          onClearCleanSelection = { cleanState = cleanState.copy(selectedIds = emptySet()) },
          onRequestTrashSelected = {},
          onLoadOrganize = {},
          onSelectOrganizeFolder = {},
          onSelectOrganizeStrategy = {},
          onToggleOrganizeExclude = {},
          onApplyOrganize = {},
          onUndoOrganize = {},
          onAllowAccess = {},
          onOpenExternal = {},
          onShareFile = {},
          onBack = {},
        )
      }
    }
    rule.waitForIdle()

    // 1. Concept A 2-Up Side-by-Side Photo Cards (Light & Dark) with pre-selected safe extras & single `Deselect all` toggle
    rule.onNodeWithTag("clean-selection-toggle-btn").assertIsDisplayed().assert(hasText("Deselect all"))
    rule.onNodeWithTag("clean-media-group-similar:5").assertIsDisplayed()
    rule.onNodeWithTag("clean-compare-btn-similar:5").assertIsDisplayed()
    rule.onNodeWithTag("clean-media-tile-5").assertIsDisplayed()
    rule.onNodeWithTag("clean-media-tile-6").assertIsDisplayed()
    saveShot("clean_hub_concept_a_2up_light")

    mode = ThemeMode.DARK
    rule.waitForIdle()
    saveShot("clean_hub_concept_a_2up_dark")

    // 2. 2-Column Visual Gallery for Large Videos + 52dp non-media PDF row (Light)
    mode = ThemeMode.LIGHT
    cleanState = cleanState.copy(activeBucket = CleanBucket.LARGE_FILES, selectedIds = setOf(7L))
    rule.waitForIdle()
    rule.onNodeWithTag("clean-gallery-card-7").assertIsDisplayed()
    rule.onNodeWithTag("clean-gallery-card-17").assertIsDisplayed()
    rule.onNodeWithTag("clean-file-row-18").assertIsDisplayed()
    saveShot("clean_hub_2col_gallery_light")

    // 3. Full-Screen 50/50 Sliding Split Loupe ("Original on top, sliding duplicates below")
    cleanState = cleanState.copy(activeBucket = CleanBucket.SIMILAR_PHOTOS, selectedIds = emptySet())
    rule.waitForIdle()
    rule.onNodeWithTag("clean-compare-btn-similar:5").performClick()
    rule.waitForIdle()
    // Allow background Dispatchers.IO JPEG decode to finish so Split Loupe screenshot displays real photos!
    repeat(8) {
      Thread.sleep(25)
      rule.waitForIdle()
    }
    rule.onNodeWithTag("split-loupe-overlay").assertIsDisplayed()
    rule.onNodeWithTag("split-loupe-top-pane").assertIsDisplayed()
    rule.onNodeWithTag("split-loupe-bottom-pane").assertIsDisplayed()
    rule.onNodeWithTag("split-loupe-pager-dots").assertIsDisplayed()
    rule.onNodeWithTag("split-loupe-keep-top-btn").assertIsDisplayed()
    rule.onNodeWithTag("split-loupe-keep-bottom-btn").assertIsDisplayed()
    saveShot("clean_hub_split_loupe_s24", tag = "split-loupe-overlay")

    // Tap Keep Top -> marks copy #6 for Trash and advances pager cleanly to copy #19!
    rule.onNodeWithTag("split-loupe-keep-top-btn").performClick()
    rule.waitForIdle()
    assertTrue("Keep Top must mark bottom copy #6 for Trash", 6L in cleanState.selectedIds)

    // Tap Keep Bottom on copy #19 -> marks top keeper #5 for Trash & closes loupe!
    rule.onNodeWithTag("split-loupe-keep-bottom-btn").performClick()
    rule.waitForIdle()
    assertTrue("Keep Bottom must mark top keeper #5 for Trash", 5L in cleanState.selectedIds)
    // Back on the 2-up feed, keeper tile #5 MUST show the Trash toggle (NOT a contradictory ★ KEEP badge)!
    rule.onNodeWithTag("clean-keep-badge-5", useUnmergedTree = true).assertDoesNotExist()
    rule.onNodeWithTag("clean-trash-badge-5", useUnmergedTree = true).assertIsDisplayed()
  }

  @Test fun exactDuplicatesPreviewAndSelectExtrasAndOrganizePreviewWorkWithPrivacyBlur() {
    val snap = sampleSnapshot()
    val privShot1 = sampleFile(51L, "Private_Burst_1.jpg", "DCIM/Private/", FileKind.IMAGE, 3_600_000L, looksPrivate = 0.95f)
    val privShot2 = sampleFile(52L, "Private_Burst_2.jpg", "DCIM/Private/", FileKind.IMAGE, 3_500_000L, looksPrivate = 0.95f)
    val snapWithPrivate = snap.copy(
      similarGroups = listOf(
        DuplicateGroup(
          id = "similar:51",
          kind = CleanBucket.SIMILAR_PHOTOS,
          items = listOf(
            CleanGroupItem(privShot1, keepRecommended = true, keepReason = KeepReason.HIGHEST_RES, similarity = 1.0f),
            CleanGroupItem(privShot2, keepRecommended = false, keepReason = null, similarity = 0.99f),
          ),
          reclaimableBytes = privShot2.sizeBytes,
          matchPercent = 99,
        ),
      ),
    )

    var cleanState by mutableStateOf(
      CleanReclaimUiState(
        activeTab = CleanHubTab.CLEAN,
        activeBucket = CleanBucket.EXACT_DUPLICATES,
        snapshot = snapWithPrivate,
        selectedIds = setOf(2L, 4L),
      ),
    )
    val orgState = sampleOrganizeState()
    var trashedBatchSize = 0
    val blur = PreviewBlur(enabled = true, threshold = PrivateLook.MAIN_APP_THRESHOLD)

    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        CompositionLocalProvider(LocalPreviewBlur provides blur) {
          CleanHubScreen(
            cleanState = cleanState,
            organizeState = orgState,
            hasAllFilesAccess = true,
            onSelectTab = { tab -> cleanState = cleanState.copy(activeTab = tab, activeBucket = null) },
            onLoadClean = {},
            onOpenBucket = { b -> cleanState = cleanState.copy(activeBucket = b, selectedIds = emptySet()) },
            onToggleCleanSelected = { id ->
              val next = if (id in cleanState.selectedIds) cleanState.selectedIds - id else cleanState.selectedIds + id
              cleanState = cleanState.copy(selectedIds = next)
            },
            onApplySplitDecision = { add, remove ->
              cleanState = cleanState.copy(selectedIds = (cleanState.selectedIds - remove) + add)
            },
            onSelectRecommendedInBucket = { b ->
              val ids = when (b) {
                CleanBucket.EXACT_DUPLICATES -> snapWithPrivate.exactGroups.flatMap { g -> g.items.filterNot { it.keepRecommended }.map { it.file.id } }
                CleanBucket.SIMILAR_PHOTOS -> snapWithPrivate.similarGroups.flatMap { g -> g.items.filterNot { it.keepRecommended }.map { it.file.id } }
                else -> emptyList()
              }.toSet()
              cleanState = cleanState.copy(selectedIds = ids)
            },
            onToggleGroupRecommended = {},
            onClearCleanSelection = { cleanState = cleanState.copy(selectedIds = emptySet()) },
            onRequestTrashSelected = { files -> trashedBatchSize = files.size },
            onLoadOrganize = {},
            onSelectOrganizeFolder = {},
            onSelectOrganizeStrategy = {},
            onToggleOrganizeExclude = {},
            onApplyOrganize = {},
            onUndoOrganize = {},
            onAllowAccess = {},
            onOpenExternal = {},
            onShareFile = {},
            onBack = {},
          )
        }
      }
    }
    rule.waitForIdle()
    // Exact Duplicates starts with safe extras pre-selected (#2 + #4; red border on PDF row #4 + single `Deselect all` toggle)!
    rule.onNodeWithTag("clean-keep-badge-1", useUnmergedTree = true).assertIsDisplayed()
    rule.onNodeWithTag("clean-preview-btn-2").assertIsDisplayed()
    rule.onNodeWithTag("clean-selection-toggle-btn").assertIsDisplayed().assert(hasText("Deselect all"))
    saveShot("clean_hub_exact_dups_preview_light")

    // Tap flipping toggle -> clears all selections & flips pill to `Select duplicates`!
    rule.onNodeWithTag("clean-selection-toggle-btn").performClick()
    rule.waitForIdle()
    assertEquals(emptySet<Long>(), cleanState.selectedIds)
    rule.onNodeWithTag("clean-selection-toggle-btn").assertIsDisplayed().assert(hasText("Select duplicates"))
    saveShot("clean_hub_exact_dups_deselected_light")

    // Tap flipping toggle again -> re-selects safe extras (#2 and #4; never PROJECT_ASSET #1 or ORGANIZED_FOLDER #3) & flips back to `Deselect all`!
    rule.onNodeWithTag("clean-selection-toggle-btn").performClick()
    rule.waitForIdle()
    assertEquals(setOf(2L, 4L), cleanState.selectedIds)
    rule.onNodeWithTag("clean-selection-toggle-btn").assertIsDisplayed().assert(hasText("Deselect all"))
    rule.onNodeWithTag("clean-trash-cta").assertIsDisplayed()
    rule.onNodeWithTag("clean-trash-cta").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("clean-trash-confirm-btn").performClick()
    rule.waitForIdle()
    assertEquals(2, trashedBatchSize)

    // Large files: toggle pill is hidden when empty, and appears as `Deselect all` when an item is selected!
    cleanState = cleanState.copy(activeBucket = CleanBucket.LARGE_FILES, selectedIds = emptySet())
    rule.waitForIdle()
    rule.onNodeWithTag("clean-selection-toggle-btn").assertDoesNotExist()
    cleanState = cleanState.copy(selectedIds = setOf(18L))
    rule.waitForIdle()
    rule.onNodeWithTag("clean-selection-toggle-btn").assertIsDisplayed().assert(hasText("Deselect all"))

    // Blurred private photo in Similar Photos: opening Split Loupe MUST show privacy shield & mask folder!
    cleanState = cleanState.copy(activeBucket = CleanBucket.SIMILAR_PHOTOS, selectedIds = emptySet())
    rule.waitForIdle()
    rule.onNodeWithTag("clean-compare-btn-similar:51").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("split-loupe-overlay").assertIsDisplayed()
    rule.onNodeWithTag("split-loupe-shield-top").assertIsDisplayed()
    rule.onNodeWithTag("split-loupe-reveal-top-btn").assertIsDisplayed()
    rule.onNodeWithTag("split-loupe-top-badge").assert(!hasText("Private", substring = true))
    rule.onNodeWithTag("split-loupe-close-btn").performClick()
    rule.waitForIdle()

    // Also verify Old Screenshots shows `Select all` when empty + CleanFilePreviewSheet Privacy Blur gate!
    val privShot = sampleFile(61L, "Private_Screen.png", "DCIM/Private/", FileKind.SCREENSHOT, 1_500_000L, looksPrivate = 0.96f)
    cleanState = cleanState.copy(
      activeBucket = CleanBucket.OLD_SCREENSHOTS,
      snapshot = snapWithPrivate.copy(oldScreenshots = listOf(privShot)),
      selectedIds = emptySet(),
    )
    rule.waitForIdle()
    rule.onNodeWithTag("clean-selection-toggle-btn").assertIsDisplayed().assert(hasText("Select all"))
    rule.onNodeWithTag("clean-preview-btn-61").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("clean-file-preview-sheet").assertIsDisplayed()
    rule.onNodeWithTag("clean-preview-private-shield").assertIsDisplayed()
    rule.onNodeWithTag("clean-preview-open-btn").assertDoesNotExist()
    rule.onNodeWithTag("clean-preview-share-btn").assertDoesNotExist()
    rule.onNodeWithTag("clean-preview-meta").assert(!hasText("DCIM/Private", substring = true))
    rule.onNodeWithTag("clean-preview-reveal-btn").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("clean-preview-open-btn").assertIsDisplayed()
    rule.onNodeWithTag("clean-preview-share-btn").assertIsDisplayed()
    rule.onNodeWithTag("clean-preview-close-btn").performClick()
    rule.waitForIdle()

    // Switch to Organize tab -> verify mobile Folder Picker, Strategy selector, and 48dp thumb + Preview icon!
    cleanState = cleanState.copy(activeTab = CleanHubTab.ORGANIZE, activeBucket = null)
    rule.waitForIdle()
    rule.onNodeWithTag("organize-folder-picker").assertIsDisplayed()
    rule.onNodeWithTag("organize-strategy-selector").assertIsDisplayed()
    rule.onNodeWithTag("organize-preview-btn-11").assertIsDisplayed()
    saveShot("clean_hub_organize_preview_light")

    rule.onNodeWithTag("organize-preview-btn-11").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("clean-file-preview-sheet").assertIsDisplayed()
  }

  @Test
  @Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
  fun renderCleanHubAndroidGo360dp200PctFontScale() {
    var cleanState by mutableStateOf(CleanReclaimUiState(activeTab = CleanHubTab.CLEAN, snapshot = sampleSnapshot()))
    val orgState = sampleOrganizeState()

    rule.setContent {
      val base = LocalDensity.current
      CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
        FindrTheme(mode = ThemeMode.LIGHT) {
          CleanHubScreen(
            cleanState = cleanState,
            organizeState = orgState,
            hasAllFilesAccess = true,
            onSelectTab = {},
            onLoadClean = {},
            onOpenBucket = {},
            onToggleCleanSelected = {},
            onSelectRecommendedInBucket = {},
            onToggleGroupRecommended = {},
            onClearCleanSelection = {},
            onRequestTrashSelected = {},
            onLoadOrganize = {},
            onSelectOrganizeFolder = {},
            onSelectOrganizeStrategy = {},
            onToggleOrganizeExclude = {},
            onApplyOrganize = {},
            onUndoOrganize = {},
            onAllowAccess = {},
            onOpenExternal = {},
            onShareFile = {},
            onBack = {},
          )
        }
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("clean-hub-segmented-switch").assertIsDisplayed()
    rule.onNodeWithTag("clean-hero-card").assertIsDisplayed()
    saveShot("clean_hub_go_360dp_200pct")

    // Also render Concept A 2-up photo comparison on 360dp @ 200% fontScale Android Go!
    cleanState = cleanState.copy(activeBucket = CleanBucket.SIMILAR_PHOTOS, selectedIds = setOf(6L))
    rule.waitForIdle()
    rule.onNodeWithTag("clean-media-group-similar:5").assertIsDisplayed()
    saveShot("clean_hub_concept_a_go_360dp_200pct")
  }

  @Test fun applyExifOrientationRotatesPortraitPhotosCorrectly() {
    val landscape = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
    val rotated = applyExifOrientation(landscape, ExifInterface.ORIENTATION_ROTATE_90)
    assertEquals(20, rotated.width)
    assertEquals(40, rotated.height)
    rotated.recycle()
  }

  @Test fun deleteDirectFilesNeverReportsFalseSuccessWhenContentDeleteThrowsSecurityException() {
    val app = RuntimeEnvironment.getApplication()
    val authority = "com.craneai.findr.test.locked"
    val throwingProvider = object : ContentProvider() {
      override fun onCreate() = true
      override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
      override fun getType(u: Uri): String? = null
      override fun insert(u: Uri, v: ContentValues?): Uri? = null
      override fun delete(u: Uri, s: String?, sa: Array<out String>?): Int {
        throw SecurityException("No All-Files access")
      }
      override fun update(u: Uri, v: ContentValues?, s: String?, sa: Array<out String>?): Int = 0
    }
    ShadowContentResolver.registerProviderInternal(authority, throwingProvider)

    val inaccessibleRoot = File(app.cacheDir, "nonexistent-sd-root")
    val file = IndexedFile(
      id = 99L,
      uri = "content://$authority/doc/99",
      relativePath = "Documents/",
      name = "Locked_Contract.pdf",
      kind = FileKind.PDF,
      mimeType = "application/pdf",
      sizeBytes = 50_000L,
      modifiedMillis = 1_760_000_000_000L,
    )
    val outcome = SafeTrashHelper.deleteDirectFiles(listOf(file), storageRoot = inaccessibleRoot, context = app)
    assertTrue("Must NOT falsely report file deleted when SecurityException occurred", outcome.trashedIds.isEmpty())
    assertEquals(listOf("Locked_Contract.pdf"), outcome.failedNames)
    assertEquals("SecurityException", outcome.errors["Locked_Contract.pdf"])
  }

  @Test fun cleanViewModelPreSelectsSafeExtrasForDuplicatesAndLeavesLargeAndScreenshotsUnselected() {
    val app = RuntimeEnvironment.getApplication()
    val snap = sampleSnapshot()
    val revealedFlow = MutableStateFlow(false)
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
    val invalidations = AtomicInteger(0)
    val stubService = object : CleanService {
      override suspend fun discoverTopics(includeSensitive: Boolean) = TopicsSnapshot(emptyList(), emptyList(), 0, 0L)
      override suspend fun buildDataMap(includeSensitive: Boolean) = DataMapProjection(emptyList(), emptyList(), emptyList(), 0L)
      override suspend fun organizableFolders(includeSensitive: Boolean) = emptyList<Pair<String, Int>>()
      override suspend fun planOrganize(relFolder: String, strategy: OrganizeStrategy, includeSensitive: Boolean) = null
      override suspend fun applyOrganize(plan: OrganizationPlan, excludedFileIds: Set<Long>) = OrganizationApplyResult(null, 0, 0, emptyList(), emptyList(), emptyMap())
      override suspend fun undoOrganize(batchId: String) = OrganizationUndoResult(batchId, 0, emptyList(), emptyMap())
      override suspend fun recentUndoBatches() = emptyList<StoredOrgBatch>()
      override suspend fun scanClean(includeSensitive: Boolean, forceRefresh: Boolean) = snap
      override suspend fun invalidateCleanSnapshotCache() { invalidations.incrementAndGet() }
    }

    val vm = CleanViewModel(app, stubEngine, stubService)
    vm.loadClean()
    repeat(10) {
      shadowOf(android.os.Looper.getMainLooper()).idle()
      Thread.sleep(10)
    }
    assertEquals(snap, vm.clean.value.snapshot)
    assertEquals("Overview starts with empty selection", emptySet<Long>(), vm.clean.value.selectedIds)

    // Exact duplicates -> auto-preselects safe extra copies (#2 + #4), NEVER keepers (#1 PROJECT_ASSET, #3 ORGANIZED_FOLDER)!
    vm.openCleanBucket(CleanBucket.EXACT_DUPLICATES)
    assertEquals(setOf(2L, 4L), vm.clean.value.selectedIds)

    // Similar photos -> auto-preselects safe extra copies (#6 + #19), NEVER keeper (#5 HIGHEST_RES)!
    vm.openCleanBucket(CleanBucket.SIMILAR_PHOTOS)
    assertEquals(setOf(6L, 19L), vm.clean.value.selectedIds)

    // Clear & re-select flips cleanly
    vm.clearCleanSelection()
    assertEquals(emptySet<Long>(), vm.clean.value.selectedIds)
    vm.selectRecommendedInBucket(CleanBucket.SIMILAR_PHOTOS)
    assertEquals(setOf(6L, 19L), vm.clean.value.selectedIds)

    // Large files -> always starts unselected
    vm.openCleanBucket(CleanBucket.LARGE_FILES)
    assertEquals(emptySet<Long>(), vm.clean.value.selectedIds)

    // Old screenshots -> starts unselected, `Select all` selects all screenshots
    vm.openCleanBucket(CleanBucket.OLD_SCREENSHOTS)
    assertEquals(emptySet<Long>(), vm.clean.value.selectedIds)
    vm.selectRecommendedInBucket(CleanBucket.OLD_SCREENSHOTS)
    assertEquals(setOf(8L, 16L), vm.clean.value.selectedIds)

    // Visibility change invalidates CleanSnapshotCache!
    revealedFlow.value = true
    repeat(10) {
      shadowOf(android.os.Looper.getMainLooper()).idle()
      Thread.sleep(10)
    }
    assertTrue("Visibility change must invalidate persistent CleanSnapshotCache", invalidations.get() >= 1)
  }

  @Test fun batchedMediaStoreQueryFailureFallsBackToOpenAssetFileDescriptorInsteadOfDroppingFiles() {
    val app = RuntimeEnvironment.getApplication()
    val payload = ByteArray(8_192) { (it * 23 + 7).toByte() }
    val backingDir = File(app.cacheDir, "media_fallback_test_${System.nanoTime()}").apply { mkdirs() }
    val dbDir = File(backingDir, "db").apply { mkdirs() }
    val inaccessibleRoot = File(backingDir, "empty_root").apply { mkdirs() }
    val realA = File(backingDir, "a.pdf").apply { writeBytes(payload) }
    val realB = File(backingDir, "b.pdf").apply { writeBytes(payload) }
    val realShot = File(backingDir, "old_shot.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

    // Register a `media` provider whose `query()` ALWAYS throws (simulating OEM provider quirk),
    // while `openAssetFileDescriptor()` succeeds!
    val flakyMediaProvider = object : ContentProvider() {
      override fun onCreate() = true
      override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? {
        throw SecurityException("Simulated OEM MediaStore batch query failure")
      }
      override fun getType(u: Uri): String? = null
      override fun insert(u: Uri, v: ContentValues?): Uri? = null
      override fun delete(u: Uri, s: String?, sa: Array<out String>?): Int = 0
      override fun update(u: Uri, v: ContentValues?, s: String?, sa: Array<out String>?): Int = 0
      override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val f = when (uri.lastPathSegment) {
          "501" -> realA
          "502" -> realB
          "503" -> realShot
          else -> return null
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
      }
      override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        val f = when (uri.lastPathSegment) {
          "501" -> realA
          "502" -> realB
          "503" -> realShot
          else -> return null
        }
        val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0L, f.length())
      }
    }
    flakyMediaProvider.attachInfo(
      app,
      android.content.pm.ProviderInfo().apply {
        authority = "media"
        packageName = app.packageName
      },
    )
    ShadowContentResolver.registerProviderInternal("media", flakyMediaProvider)
    fun reusableStream(bytes: ByteArray) = object : java.io.ByteArrayInputStream(bytes) {
      override fun close() { reset() }
    }
    shadowOf(app.contentResolver).registerInputStream(Uri.parse("content://media/external/file/501"), reusableStream(payload))
    shadowOf(app.contentResolver).registerInputStream(Uri.parse("content://media/external/file/502"), reusableStream(payload))

    val store = com.craneai.findr.index.IndexStore.open(dbDir)
    try {
      val now = 1_765_000_000_000L
      val oldMs = now - 45L * 86_400_000L
      store.upsertFromCrawl(
        listOf(
          com.craneai.findr.index.CrawlRecord(volume = "external_primary", mediaStoreId = 501L, uri = "content://media/external/file/501", relativePath = "Documents/", name = "a.pdf", kind = FileKind.PDF, mimeType = "application/pdf", sizeBytes = payload.size.toLong(), modifiedMillis = now, dateMillis = now),
          com.craneai.findr.index.CrawlRecord(volume = "external_primary", mediaStoreId = 502L, uri = "content://media/external/file/502", relativePath = "Download/", name = "b.pdf", kind = FileKind.PDF, mimeType = "application/pdf", sizeBytes = payload.size.toLong(), modifiedMillis = now, dateMillis = now),
          com.craneai.findr.index.CrawlRecord(volume = "external_primary", mediaStoreId = 503L, uri = "content://media/external/images/media/503", relativePath = "Pictures/Screenshots/", name = "old_shot.png", kind = FileKind.SCREENSHOT, mimeType = "image/png", sizeBytes = 4L, modifiedMillis = oldMs, width = 1080, height = 2340, dateMillis = oldMs),
        ),
      )
      val scanner = com.craneai.findr.clean.DuplicateScanner(store, storageRoot = inaccessibleRoot, context = app)
      val snap = scanner.scanSnapshot(nowMs = now)
      assertEquals("Old screenshot must survive failed batched query via openAssetFileDescriptor fallback (scanned=${snap.scannedFiles})", 1, snap.oldScreenshots.size)
      assertEquals("Exact duplicates must survive failed batched query via openAssetFileDescriptor fallback (scanned=${snap.scannedFiles})", 1, snap.exactGroups.size)
      assertEquals(2, snap.exactGroups.single().items.size)
    } finally {
      store.close()
      backingDir.deleteRecursively()
    }
  }
}
