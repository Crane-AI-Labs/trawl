package trawl.desktop.clean

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import trawl.desktop.Settings
import trawl.desktop.Strings
import trawl.desktop.ThemeChoice
import trawl.desktop.ui.SunlightTheme
import trawl.desktop.ui.clean.CleanScreenContent
import trawl.desktop.ui.clean.CleanSelection
import trawl.desktop.ui.clean.SelectSimilarDialogContent
import trawl.desktop.ui.search.MultiPane
import trawl.desktop.ui.search.PickActions

@OptIn(ExperimentalTestApi::class)
class CleanUiTest {
  private fun sampleFile(
    id: Long,
    name: String,
    dir: File,
    kind: FileKind = FileKind.PDF,
    sizeBytes: Long = 7_400_000L,
    width: Int? = null,
    height: Int? = null,
    dateMillis: Long = System.currentTimeMillis() - 60L * 86_400_000L,
  ): IndexedFile {
    val f = File(dir, name).apply { parentFile?.mkdirs() }
    val mime = when (kind) {
      FileKind.PDF -> "application/pdf"
      FileKind.IMAGE, FileKind.SCREENSHOT -> "image/png"
      FileKind.VIDEO -> "video/mp4"
      FileKind.AUDIO -> "audio/mpeg"
      else -> "application/octet-stream"
    }
    if ((kind == FileKind.IMAGE || kind == FileKind.SCREENSHOT) && !f.exists()) {
      val img = java.awt.image.BufferedImage(96, 72, java.awt.image.BufferedImage.TYPE_INT_RGB)
      val g = img.createGraphics()
      val hues = listOf(0x3B82F6, 0x10B981, 0xF59E0B, 0x8B5CF6, 0xEC4899, 0x14B8A6)
      g.color = java.awt.Color(hues[(id.toInt().and(0x7FFFFFFF)) % hues.size])
      g.fillRect(0, 0, 96, 72)
      g.color = java.awt.Color(0xFFFFFF)
      g.fillOval(18, 14, 28, 28)
      g.color = java.awt.Color(0x1E293B)
      g.fillRect(10, 48, 76, 14)
      g.dispose()
      ImageIO.write(img, "png", f)
    }
    return IndexedFile(
      id = id,
      uri = f.toURI().toString(),
      name = name,
      relativePath = dir.name,
      mimeType = mime,
      kind = kind,
      sizeBytes = sizeBytes,
      modifiedMillis = dateMillis,
      dateMillis = dateMillis,
      width = width,
      height = height,
    )
  }

  private fun sampleSnapshot(root: File): CleanSnapshot {
    val docs = File(root, "Documents/UTM")
    val dl = File(root, "Downloads")
    val desk = File(root, "Desktop")
    val pics = File(root, "Pictures")
    val wa = File(root, "Downloads/WhatsApp")

    val certOrig = sampleFile(1L, "UTM_Degree_Certificate.pdf", docs, FileKind.PDF, 7_400_000L)
    val certDup1 = sampleFile(2L, "UTM_Degree_Certificate (1).pdf", dl, FileKind.PDF, 7_400_000L)
    val certDup2 = sampleFile(3L, "UTM_Degree_Certificate.pdf", desk, FileKind.PDF, 7_400_000L)

    val heic = sampleFile(4L, "IMG_4812.HEIC", pics, FileKind.IMAGE, 4_200_000L, width = 4032, height = 3024)
    val waJpg = sampleFile(5L, "WhatsApp Image 2026-02-14.jpg", wa, FileKind.IMAGE, 310_000L, width = 1600, height = 1200)
    val deskJpg = sampleFile(6L, "Boarding Pass copy.jpg", desk, FileKind.IMAGE, 240_000L, width = 1280, height = 960)

    val oldShot = sampleFile(
      7L,
      "Screenshot 2025-11-04 at 10.12.png",
      desk,
      FileKind.SCREENSHOT,
      1_450_000L,
      width = 2560,
      height = 1600,
      dateMillis = System.currentTimeMillis() - 120L * 86_400_000L,
    )
    val largeVid = sampleFile(8L, "Product_Launch_Demo.mov", File(root, "Movies"), FileKind.VIDEO, 620_000_000L)
    val largeZip = sampleFile(9L, "Archive_2025.zip", dl, FileKind.DOCUMENT, 120_000_000L)

    val exactGroup = DuplicateGroup(
      id = "exact:abc",
      kind = CleanBucket.EXACT_DUPLICATES,
      items = listOf(
        CleanGroupItem(certOrig, keepRecommended = true, keepReason = KeepReason.ORGANIZED_FOLDER, similarity = 1.0f),
        CleanGroupItem(certDup1, keepRecommended = false, keepReason = null, similarity = 1.0f),
        CleanGroupItem(certDup2, keepRecommended = false, keepReason = null, similarity = 1.0f),
      ),
      reclaimableBytes = 14_800_000L,
      matchLabel = "Exact match",
    )
    val similarGroup = DuplicateGroup(
      id = "similar:4",
      kind = CleanBucket.SIMILAR_PHOTOS,
      items = listOf(
        CleanGroupItem(heic, keepRecommended = true, keepReason = KeepReason.HIGHEST_RES, similarity = 1.0f),
        CleanGroupItem(waJpg, keepRecommended = false, keepReason = null, similarity = 0.982f),
        CleanGroupItem(deskJpg, keepRecommended = false, keepReason = null, similarity = 0.971f),
      ),
      reclaimableBytes = 550_000L,
      matchLabel = "97% similar",
    )
    return CleanSnapshot(
      exactGroups = listOf(exactGroup),
      similarGroups = listOf(similarGroup),
      oldScreenshots = listOf(oldShot),
      largeFiles = listOf(largeVid, largeZip),
      scannedFiles = 1240,
      tookMs = 420L,
    )
  }

  @Test
  fun cleanSelectionSwapsKeeperAndGuardsAgainstTrashingAllCopies() {
    val tmp = Files.createTempDirectory("trawl-clean-sel").toFile()
    try {
      val snap = sampleSnapshot(tmp)
      val group = snap.exactGroups.first()
      val initial = CleanSelection.defaultExactTrashIds(snap.exactGroups)
      assertEquals(setOf(2L, 3L), initial)

      val swapped = CleanSelection.swapKeeper(initial, group, 2L)
      assertEquals(setOf(1L, 3L), swapped)

      // Toggling the sole kept copy (2L) off-keep is blocked unless allowTrashAll=true.
      assertEquals(swapped, CleanSelection.toggleItem(swapped, group, 2L, allowTrashAll = false))
      // Toggling a trashed copy (1L) un-trashes it so both 1L and 2L are kept.
      val bothKept = CleanSelection.toggleItem(swapped, group, 1L, allowTrashAll = false)
      assertEquals(setOf(3L), bothKept)
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun cleanScreenCoversFourBucketsSwapAndTrashConfirmation() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-clean-ui").toFile()
    val snap = sampleSnapshot(tmp)
    val trashed = ArrayList<Pair<IndexedFile, Boolean>>()
    try {
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            CleanScreenContent(
              snapshot = snap,
              onTrashFiles = { files, permanent -> files.forEach { trashed.add(it to permanent) } },
            )
          }
        }
        waitForIdle()

        // All 4 sidebar buckets + Safe by design card visible
        onAllNodesWithText("Exact Duplicates")[0].assertIsDisplayed()
        onNodeWithText("Similar Photos & Bursts").assertIsDisplayed()
        onNodeWithText("Old Screenshots").assertIsDisplayed()
        onNodeWithText("Large Files").assertIsDisplayed()
        onNodeWithText("Safe by design").assertIsDisplayed()

        // Predictable per-card click in Exact Duplicates (Grid default): clicking Copy 2 unchecks Copy 2 ONLY
        // (leaving Copy 1 untouched/kept, never flipping other cards!) and renders plain "KEEP" (never "KEEP · KEEP")
        onNodeWithText("UTM_Degree_Certificate (1).pdf").performClick()
        waitForIdle()
        onNodeWithText("KEEP").assertIsDisplayed()
        onNodeWithText("★ KEEP").assertIsDisplayed()
        onNodeWithText("Organized folder").assertIsDisplayed()
        assertEquals(0, onAllNodesWithText("KEEP · KEEP").fetchSemanticsNodes().size)
        onNodeWithText("Move 1 file to Trash", substring = true).assertIsDisplayed()

        // Checking Copy 1 + Copy 2 + Copy 3 shows the subtle amber warning banner
        onNodeWithText("UTM_Degree_Certificate (1).pdf").performClick()
        onNodeWithText("★ KEEP").performClick()
        waitForIdle()
        onNodeWithText("All copies in this group are marked for Trash", substring = true).assertIsDisplayed()

        // Flipping toggle: Deselect all -> flips to Select duplicates -> restores recommended 2 extras
        onNodeWithText("Deselect all").performClick()
        waitForIdle()
        onNodeWithText("Select duplicates").assertIsDisplayed().performClick()
        waitForIdle()

        // Pre-selected 2 exact extras -> clicking Move button opens confirmation dialog before trashing
        onNodeWithText("Move 2 files to Trash", substring = true).performClick()
        waitForIdle()
        assertTrue(trashed.isEmpty(), "Must require confirmation before moving files to Trash")
        onNodeWithText("Move 2 files to Trash?").assertIsDisplayed()
        onNodeWithText("Delete permanently", substring = true).assertIsDisplayed()
        onNodeWithText("Move 2 files to Trash").performClick()
        waitForIdle()
        assertEquals(setOf(2L, 3L), trashed.map { it.first.id }.toSet())
        assertTrue(trashed.all { !it.second }, "Default confirmation must use safe OS Trash (permanent=false)")

        // Opt-in permanent delete inside confirmation dialog switches button label and passes permanent=true
        trashed.clear()
        onNodeWithText("Move 2 files to Trash", substring = true).performClick()
        waitForIdle()
        onNodeWithText("Delete permanently", substring = true).performClick()
        waitForIdle()
        onNodeWithText("Delete 2 files permanently").assertIsDisplayed()
        onNodeWithText("Delete 2 files permanently").performClick()
        waitForIdle()
        assertEquals(setOf(2L, 3L), trashed.map { it.first.id }.toSet())
        assertTrue(trashed.all { it.second }, "Checked opt-in checkbox must pass permanent=true")

        // Switch to Similar Photos & Bursts: safe extra copies are pre-selected by default (keeping highest-res safe!)
        onNodeWithText("Similar Photos & Bursts").performClick()
        waitForIdle()
        onNodeWithText("IMG_4812.HEIC").assertIsDisplayed()
        onNodeWithText("WhatsApp Image 2026-02-14.jpg").assertIsDisplayed()
        onNodeWithText("Move 2 files to Trash", substring = true).assertIsDisplayed()
        onNodeWithText("Deselect all").performClick()
        waitForIdle()
        onNodeWithText("Move to Trash").assertIsDisplayed()
        onNodeWithText("Select duplicates").assertIsDisplayed().performClick()
        waitForIdle()
        onNodeWithText("Move 2 files to Trash", substring = true).assertIsDisplayed()

        // Switch to Old Screenshots & Large Files (both default to Grid with 0 pre-selected)
        onNodeWithText("Old Screenshots").performClick()
        waitForIdle()
        onNodeWithText("> 30 days").assertIsDisplayed()
        onNodeWithText("> 90 days").assertIsDisplayed()
        onNodeWithText("Screenshot 2025-11-04 at 10.12.png").assertIsDisplayed()
        onNodeWithText("Move to Trash").assertIsDisplayed()

        onNodeWithText("Large Files").performClick()
        waitForIdle()
        onNodeWithText("≥ 50 MB").assertIsDisplayed()
        onNodeWithText("≥ 500 MB").assertIsDisplayed()
        onNodeWithText("Product_Launch_Demo.mov").assertIsDisplayed()
        onNodeWithText("Move to Trash").assertIsDisplayed()
        onNodeWithText("≥ 500 MB").performClick()
        waitForIdle()
        assertEquals(0, onAllNodesWithText("Archive_2025.zip").fetchSemanticsNodes().size)
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun multiPaneWiresOrganizeActionsAndSeparatesHideFromTrash() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-multi-ui").toFile()
    val files = (1L..7L).map { id ->
      sampleFile(id, "Invoice_$id.pdf", File(tmp, "Documents"), FileKind.PDF, 1_200_000L * id)
    }
    var hiddenCalled = false
    var trashedPermanent: Boolean? = null
    var selectSimilarCalled = false
    var organizeCalled = false
    var moveCalled = false
    var dupsChecked = false
    try {
      runDesktopComposeUiTest(width = 480, height = 760) {
        setContent {
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            MultiPane(
              files = files,
              actions = PickActions(
                canShare = true,
                onCopy = {},
                onShow = {},
                onShare = {},
                onAll = {},
                onClose = {},
                onRemoveFromIndex = { hiddenCalled = true },
                onOrganizeIntoFolders = { organizeCalled = true },
                onMoveToFolder = { moveCalled = true },
                onSelectSimilar = { selectSimilarCalled = true },
                onCheckDuplicates = {
                  dupsChecked = true
                  DuplicateScanner.ScanResult(emptyList(), DuplicateScanner.ScanStats(7, 0, 0, 0))
                },
                onTrash = { permanent -> trashedPermanent = permanent },
              ),
              modifier = Modifier.fillMaxSize(),
            )
          }
        }
        waitForIdle()

        // Header + overflow badge + Show list toggle
        onNodeWithText("7 selected").assertIsDisplayed()
        onNodeWithText("+2").assertIsDisplayed()
        onNodeWithText("Show list").performClick()
        waitForIdle()
        onNodeWithText("Invoice_1.pdf").assertIsDisplayed()

        // Phase 2 live ORGANIZE section buttons wired end-to-end
        onNodeWithText("Organize into folders…").assertIsDisplayed().performClick()
        assertTrue(organizeCalled, "Organize into folders must invoke callback")
        onNodeWithText("Move to folder…").assertIsDisplayed().performClick()
        assertTrue(moveCalled, "Move to folder must invoke callback")

        // Live wired actions
        onNodeWithText("Select similar…").performClick()
        assertTrue(selectSimilarCalled)

        onNodeWithText("Check duplicates").performClick()
        waitForIdle()
        assertTrue(dupsChecked)
        onNodeWithText("No exact duplicates among these 7 files.").assertIsDisplayed()

        // Separated Removal Zone: Hide from Trawl vs Move to Trash (with confirmation + opt-in permanent delete!)
        onNodeWithText("Hide from Trawl").performScrollTo().assertIsDisplayed()
        onNodeWithText("Removes from search only · files stay on disk").performScrollTo().assertIsDisplayed()
        onNodeWithText("Hide").performScrollTo().performClick()
        assertTrue(hiddenCalled)

        onNodeWithText("Move 7 files to Trash").performScrollTo().assertIsDisplayed()
        onNodeWithText("Trash").performScrollTo().performClick()
        waitForIdle()
        assertEquals(null, trashedPermanent, "Must open confirmation dialog before Trash")
        onNodeWithText("Move 7 files to Trash?").assertIsDisplayed()
        onNodeWithText("Delete permanently", substring = true).performClick()
        waitForIdle()
        onNodeWithText("Delete 7 files permanently").performClick()
        waitForIdle()
        assertEquals(true, trashedPermanent)
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun selectSimilarDialogFiltersByTightnessAndScopeToggle() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-sim-ui").toFile()
    val seed = sampleFile(10L, "Boarding_Pass_1.jpg", File(tmp, "Pictures"), FileKind.IMAGE, 2_100_000L)
    val m1 = SimilarMatch(sampleFile(11L, "Ethiopia_Pass.jpg", File(tmp, "Downloads"), FileKind.IMAGE, 1_800_000L), 0.94f)
    val m2 = SimilarMatch(sampleFile(12L, "E_Ticket.pdf", File(tmp, "Downloads"), FileKind.PDF, 420_000L), 0.89f)
    val m3 = SimilarMatch(sampleFile(13L, "Campus_Photo.jpg", File(tmp, "Pictures"), FileKind.IMAGE, 900_000L), 0.81f)

    var threshold by mutableFloatStateOf(0.88f)
    var sameKindOnly by mutableStateOf(true)
    var confirmed = false
    try {
      runDesktopComposeUiTest(width = 720, height = 700) {
        setContent {
          val filtered = listOf(m1, m2, m3).filter {
            it.similarity >= threshold && (!sameKindOnly || it.file.kind == seed.kind)
          }
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            SelectSimilarDialogContent(
              seed = seed,
              threshold = threshold,
              onThresholdChange = { threshold = it },
              sameKindOnly = sameKindOnly,
              onSameKindOnlyChange = { sameKindOnly = it },
              matches = filtered,
              onSelectAll = { confirmed = true },
            )
          }
        }
        waitForIdle()

        // Default: sameKindOnly=true, threshold=0.88 -> only m1 (IMAGE, 0.94)
        onNodeWithText("Select similar files").assertIsDisplayed()
        onNodeWithText("Ethiopia_Pass.jpg").assertIsDisplayed()
        assertEquals(0, onAllNodesWithText("E_Ticket.pdf").fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithText("Campus_Photo.jpg").fetchSemanticsNodes().size)

        // Toggle to All file types -> m2 (PDF, 0.89) appears immediately
        onNodeWithText("All file types").performClick()
        waitForIdle()
        onNodeWithText("E_Ticket.pdf").assertIsDisplayed()
        onNodeWithText("Select all 2 matches").performClick()
        assertTrue(confirmed)
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun cleanPreviewAndCompareModalSupportSwapKeepKeepBothAndEscPrecedence() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-clean-cmp").toFile()
    val snap = sampleSnapshot(tmp)
    var backCount = 0
    var stopMediaCount = 0
    var registeredEsc: (() -> Boolean)? = null
    try {
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            CleanScreenContent(
              snapshot = snap,
              onBack = { backCount++ },
              onStopMedia = { stopMediaCount++ },
              registerEscHandler = { registeredEsc = it },
            )
          }
        }
        waitForIdle()

        // 1. Click Preview (Eye icon) on Exact Duplicates row -> opens Quick Look overlay
        onAllNodesWithContentDescription("Preview")[0].performClick()
        waitForIdle()
        onNodeWithContentDescription("Large preview").assertIsDisplayed()

        // Esc closes Preview overlay first, stops media, and does NOT leave CleanScreen
        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(0, onAllNodesWithContentDescription("Large preview").fetchSemanticsNodes().size)
        assertTrue(stopMediaCount >= 1, "Closing QuickLook must stop previewPlayer")
        assertEquals(0, backCount, "Esc with QuickLook open must not leave CleanScreen")

        // 2. Click Compare on Exact Duplicates group -> opens side-by-side Compare modal with 3-copy pager
        onNodeWithText("Compare").performClick()
        waitForIdle()
        onNodeWithText("Compare copies").assertIsDisplayed()
        onNodeWithText("Copy 2 of 3").assertIsDisplayed()
        onNodeWithText("Swap Keep").assertIsDisplayed()
        onNodeWithText("Keep both").assertIsDisplayed()

        // Page to Copy 3 of 3
        onNodeWithContentDescription("Next copy").performClick()
        waitForIdle()
        onNodeWithText("Copy 3 of 3").assertIsDisplayed()

        // Swap Keep updates keeper live without closing Compare
        onNodeWithText("Swap Keep").performClick()
        waitForIdle()
        onNodeWithText("Compare copies").assertIsDisplayed()

        // Keep both unchecks the right copy from Trash so Trash count drops from 2 to 1
        onNodeWithText("Keep both").performClick()
        waitForIdle()
        onNodeWithText("Move 1 file to Trash", substring = true).assertIsDisplayed()

        // Open in QuickLook from inside Compare -> Esc closes QuickLook FIRST, keeping Compare open!
        onAllNodesWithText("Open in QuickLook")[0].performClick()
        waitForIdle()
        onNodeWithContentDescription("Large preview").assertIsDisplayed()
        assertEquals(true, registeredEsc?.invoke(), "Registered App.kt Esc hook must dismiss QuickLook first")
        waitForIdle()
        assertEquals(0, onAllNodesWithContentDescription("Large preview").fetchSemanticsNodes().size)
        onNodeWithText("Compare copies").assertIsDisplayed()
        assertEquals(0, backCount)

        // Next Esc closes Compare without leaving CleanScreen
        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(0, onAllNodesWithText("Compare copies").fetchSemanticsNodes().size)
        assertEquals(0, backCount)

        // Final Esc with no overlay open calls onBack
        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(1, backCount)
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun similarPhotosSliderStaysVisibleWhenEmptyAndOldScreenshotsSupportsGridListToggle() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-clean-slider-grid").toFile()
    val snap = sampleSnapshot(tmp)
    val emptySimilarSnap = snap.copy(similarGroups = emptyList())
    var threshold by mutableFloatStateOf(SimilarPhotoScanner.DEFAULT_THRESHOLD)
    val observedThresholds = ArrayList<Float>()
    try {
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            CleanScreenContent(
              snapshot = if (threshold >= 0.96f) emptySimilarSnap else snap,
              similarThreshold = threshold,
              onSimilarThresholdChange = {
                threshold = it
                observedThresholds += it
              },
              initialBucket = CleanBucket.SIMILAR_PHOTOS,
            )
          }
        }
        waitForIdle()

        // Even with 0 groups at 96.5%, the Similarity tightness slider MUST remain visible!
        onNodeWithText("Similarity tightness").assertIsDisplayed()
        onNodeWithText("Broad (80%)").assertIsDisplayed()
        onNodeWithText("Balanced (90%)").assertIsDisplayed()
        onNodeWithText("Strict (97%)").assertIsDisplayed()
        onNodeWithText("No similar photo bursts found").assertIsDisplayed()

        // Drag/set threshold lower via real Slider semantics -> invokes onSimilarThresholdChange and reveals groups!
        onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
          .performSemanticsAction(SemanticsActions.SetProgress) { it(0.88f) }
        mainClock.advanceTimeBy(250L)
        waitForIdle()
        assertTrue(observedThresholds.any { it <= 0.89f }, "Slider interaction must invoke onSimilarThresholdChange")
        onNodeWithText("IMG_4812.HEIC").assertIsDisplayed()

        // Switch to Old Screenshots -> verify Grid (default) | List toggle works cleanly
        onNodeWithText("Old Screenshots").performClick()
        waitForIdle()
        onNodeWithText("Grid").assertIsDisplayed()
        onNodeWithText("List").assertIsDisplayed()
        onNodeWithText("Screenshot 2025-11-04 at 10.12.png").assertIsDisplayed()
        onNodeWithText("List").performClick()
        waitForIdle()
        onNodeWithText("Screenshot 2025-11-04 at 10.12.png").assertIsDisplayed()
        onNodeWithText("Grid").performClick()
        waitForIdle()
        onNodeWithText("Screenshot 2025-11-04 at 10.12.png").assertIsDisplayed()
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun groupCheckboxAutoSavePrefsOverflowMenuAndProtectedFoldersDialogWorkEndToEnd() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-clean-group-prefs").toFile()
    val snap = sampleSnapshot(tmp)
    var savedPrefs by mutableStateOf<Set<Long>>(emptySet())
    var protectedFolders by mutableStateOf<List<String>>(emptyList())
    var shownInFolder: IndexedFile? = null
    val pickedFolder = File(tmp, "Projects/ImportantRepo").apply { mkdirs() }
    try {
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            CleanScreenContent(
              snapshot = snap,
              cleanKeepPrefs = savedPrefs,
              onAutoSaveKeepPrefs = { keepIds, unprotectIds ->
                savedPrefs = (savedPrefs - unprotectIds) + keepIds
              },
              onResetKeepPrefs = { savedPrefs = emptySet() },
              protectedFolders = protectedFolders,
              onProtectFolder = { p -> protectedFolders = protectedFolders + p.toString() },
              onUnprotectFolder = { p -> protectedFolders = protectedFolders.filterNot { it == p.toString() } },
              onPickProtectFolder = { pickedFolder.toPath() },
              onShowInFolder = { shownInFolder = it },
              initialBucket = CleanBucket.EXACT_DUPLICATES,
            )
          }
        }
        waitForIdle()

        // No manual "Save preferences" button — keeping files auto-remembers by default!
        assertEquals(0, onAllNodesWithText("Save preferences").fetchSemanticsNodes().size)

        // 1. Group-header checkbox starts checked (2 extras selected) -> click deselects whole group AND auto-saves!
        onNodeWithContentDescription("Keep all copies in group").performClick()
        waitForIdle()
        onNodeWithText("Move to Trash").assertIsDisplayed()
        assertTrue(2L in savedPrefs && 3L in savedPrefs, "Deselecting group must auto-remember kept copies")

        // Click again -> re-selects the 2 extra copies and clears their saved keep prefs
        onNodeWithContentDescription("Select extra copies in group for Trash").performClick()
        waitForIdle()
        onNodeWithText("Move 2 files to Trash (15 MB)").assertIsDisplayed()
        assertTrue(savedPrefs.isEmpty(), "Re-checking group extras must clear saved keep prefs")

        // 2. Uncheck Copy 2 (id=2) -> AUTOMATICALLY persists id=2 & displays "Saved" badge!
        onNodeWithText("UTM_Degree_Certificate (1).pdf").performClick()
        waitForIdle()
        assertTrue(2L in savedPrefs, "Unchecking an extra copy must auto-persist in cleanKeepPrefs")
        onNodeWithText("Saved").assertIsDisplayed()
        onNodeWithText("Reset saved (1)").assertIsDisplayed()

        // Deselect all -> Select duplicates MUST NOT re-select saved file id=2!
        onNodeWithText("Deselect all").performClick()
        waitForIdle()
        onNodeWithText("Select duplicates").performClick()
        waitForIdle()
        onNodeWithText("Move 1 file to Trash", substring = true).assertIsDisplayed()

        // Reset saved clears preferences cleanly
        onNodeWithText("Reset saved (1)").performClick()
        waitForIdle()
        assertTrue(savedPrefs.isEmpty())

        // 3. Overflow menu (⋯) on Exact Duplicates card exposes Preview, Show in folder, Always keep, Protect folder
        onAllNodesWithContentDescription("More actions")[1].performClick()
        waitForIdle()
        onNodeWithText("Show in folder").assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals(2L, shownInFolder?.id)

        onAllNodesWithContentDescription("More actions")[1].performClick()
        waitForIdle()
        onNodeWithText("Always keep this file").assertIsDisplayed().performClick()
        waitForIdle()
        assertTrue(2L in savedPrefs, "Menu 'Always keep this file' must save preference")

        // 4. Similar Photos pre-selects 2 safe extras -> group checkbox deselects whole group & re-selects 2 extras
        onNodeWithText("Similar Photos & Bursts").performClick()
        waitForIdle()
        onNodeWithText("Move 2 files to Trash", substring = true).assertIsDisplayed()
        onNodeWithContentDescription("Keep all copies in group").performClick()
        waitForIdle()
        onNodeWithText("Move to Trash").assertIsDisplayed()
        onNodeWithContentDescription("Select extra copies in group for Trash").performClick()
        waitForIdle()
        onNodeWithText("Move 2 files to Trash", substring = true).assertIsDisplayed()

        // 5. Old Screenshots & Large Files respect "Always keep this file" during Select all & clear Saved when explicitly toggled
        onNodeWithText("Old Screenshots").performClick()
        waitForIdle()
        onAllNodesWithContentDescription("More actions")[0].performClick()
        waitForIdle()
        onNodeWithText("Always keep this file").performClick()
        waitForIdle()
        assertTrue(7L in savedPrefs)
        onNodeWithText("Saved").assertIsDisplayed()
        onNodeWithText("Select all").performClick()
        waitForIdle()
        onNodeWithText("Move to Trash").assertIsDisplayed() // Saved screenshot MUST NOT be selected by Select all!
        // Explicitly toggling the Saved screenshot selects it AND clears its Saved preference
        onNodeWithText("Screenshot 2025-11-04 at 10.12.png").performClick()
        waitForIdle()
        assertFalse(7L in savedPrefs, "Explicitly selecting a Saved screenshot for Trash must clear its Saved pref")
        onNodeWithText("Move 1 file to Trash", substring = true).assertIsDisplayed()

        onNodeWithText("Large Files").performClick()
        waitForIdle()
        onAllNodesWithContentDescription("More actions")[0].performClick()
        waitForIdle()
        onNodeWithText("Always keep this file").performClick()
        waitForIdle()
        assertTrue(8L in savedPrefs)
        onNodeWithText("Select all").performClick()
        waitForIdle()
        // Only the 1 non-saved large file (Archive_2025.zip, id=9) is selected!
        onNodeWithText("Move 1 file to Trash", substring = true).assertIsDisplayed()

        // 6. Protected folders dialog: add 6 folders -> list scrolls cleanly to folder #6 without clipping -> badge updates!
        onNodeWithText("Protected folders").performClick()
        waitForIdle()
        onNodeWithText("Protected folders for Clean").assertIsDisplayed()
        onNodeWithText("Protect a folder…").performClick()
        waitForIdle()
        assertEquals(1, protectedFolders.size)
        protectedFolders = (1..6).map { File(tmp, "Projects/Repo_$it").apply { mkdirs() }.absolutePath }
        waitForIdle()
        onNodeWithText("Repo_6", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Done").performClick()
        waitForIdle()
        onNodeWithText("Protected (6)").assertIsDisplayed()
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun projectAssetIsLockedAndGridListToggleWorksAcrossAllFourBuckets() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-clean-grid-lock").toFile()
    try {
      val base = sampleSnapshot(tmp)
      val projectDir = File(tmp, "Projects/Trawl/assets")
      val dlDir = File(tmp, "Downloads")
      val projLogo = sampleFile(20L, "logo_brand.png", projectDir, FileKind.IMAGE, 950_000L, width = 1024, height = 1024)
      val dupLogo = sampleFile(21L, "logo_brand_copy.png", dlDir, FileKind.IMAGE, 950_000L, width = 1024, height = 1024)
      val projectGroup = DuplicateGroup(
        id = "exact:proj",
        kind = CleanBucket.EXACT_DUPLICATES,
        items = listOf(
          CleanGroupItem(projLogo, keepRecommended = true, keepReason = KeepReason.PROJECT_ASSET, similarity = 1.0f),
          CleanGroupItem(dupLogo, keepRecommended = false, keepReason = null, similarity = 1.0f),
        ),
        reclaimableBytes = 950_000L,
        matchLabel = "Exact match",
      )
      val snap = base.copy(exactGroups = listOf(projectGroup))

      // Pure selection guard: PROJECT_ASSET can never enter Trash via default, toggleItem, toggleGroup, or swapKeeper
      assertEquals(setOf(21L), CleanSelection.defaultExactTrashIds(listOf(projectGroup)))
      assertEquals(setOf(21L), CleanSelection.toggleItem(setOf(21L), projectGroup, 20L, allowTrashAll = true))
      assertEquals(emptySet(), CleanSelection.swapKeeper(setOf(21L), projectGroup, 21L))

      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.EXACT_DUPLICATES)
          }
        }
        waitForIdle()

        // Exact Duplicates: Grid default -> PROJECT_ASSET locked, clicking it NEVER marks it for Trash
        onNodeWithText("Project file").assertIsDisplayed().performClick()
        onAllNodesWithText("logo_brand.png")[1].performClick()
        waitForIdle()
        onNodeWithText("Move 1 file to Trash", substring = true).assertIsDisplayed()

        // Switch Exact Duplicates to List (Stack) and back to Grid -> Compare stays intact
        onNodeWithText("List").performClick()
        waitForIdle()
        onNodeWithText("TRASH · Duplicate").assertIsDisplayed()
        onNodeWithText("Project file").assertIsDisplayed()
        onNodeWithText("Compare").assertIsDisplayed()
        onNodeWithText("Grid").performClick()
        waitForIdle()

        // Similar Photos: Grid default -> List (Stack) -> Compare stays intact
        onNodeWithText("Similar Photos & Bursts").performClick()
        waitForIdle()
        onNodeWithText("List").performClick()
        waitForIdle()
        onAllNodesWithText("TRASH · Duplicate")[0].assertIsDisplayed()
        onNodeWithText("Compare").assertIsDisplayed()
        onNodeWithText("Grid").performClick()
        waitForIdle()

        // Old Screenshots: Grid default -> List -> Grid
        onNodeWithText("Old Screenshots").performClick()
        waitForIdle()
        onNodeWithText("List").performClick()
        waitForIdle()
        onNodeWithText("Screenshot 2025-11-04 at 10.12.png").assertIsDisplayed()
        onNodeWithText("Grid").performClick()
        waitForIdle()

        // Large Files: Grid default -> click card selects -> Deselect all flips to Select all -> switch to List
        onNodeWithText("Large Files").performClick()
        waitForIdle()
        onNodeWithText("Product_Launch_Demo.mov").performClick()
        waitForIdle()
        onNodeWithText("Move 1 file to Trash", substring = true).assertIsDisplayed()
        onNodeWithText("Deselect all").assertIsDisplayed().performClick()
        waitForIdle()
        onNodeWithText("Select all").assertIsDisplayed()
        onNodeWithText("List").performClick()
        waitForIdle()
        onNodeWithText("Archive_2025.zip").assertIsDisplayed()
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  /** Renders Light & Dark `1120x800` and `720x560` PNGs for visual inspection when `TRAWL_CLEAN_SHOTS_DIR` is set. */
  @Test
  fun renderPhase1CleanAndMultiSelectShotsIfRequested() {
    val outDir = System.getenv("TRAWL_CLEAN_SHOTS_DIR")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
    outDir.mkdirs()
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-clean-shots").toFile()
    val snap = sampleSnapshot(tmp)
    val multiFiles = (1L..8L).map { id ->
      sampleFile(
        id,
        when (id.toInt()) {
          1 -> "Boarding_Pass_1.jpg"
          2 -> "Ethiopia_Pass_Feb.jpg"
          3 -> "Screenshot_Flight.png"
          4 -> "E_Ticket_KGL.pdf"
          5 -> "Visa_Receipt.pdf"
          else -> "Trip_Photo_$id.jpg"
        },
        File(tmp, "Documents"),
        if (id in 4L..5L) FileKind.PDF else if (id == 3L) FileKind.SCREENSHOT else FileKind.IMAGE,
        1_600_000L * id,
      )
    }
    val similarMatches = listOf(
      SimilarMatch(multiFiles[1], 0.94f),
      SimilarMatch(multiFiles[2], 0.91f),
      SimilarMatch(multiFiles[3], 0.89f),
      SimilarMatch(multiFiles[4], 0.88f),
    )

    fun saveShot(name: String, w: Int, h: Int, theme: ThemeChoice, content: @androidx.compose.runtime.Composable () -> Unit) {
      runDesktopComposeUiTest(width = w, height = h) {
        setContent {
          SunlightTheme(Settings(theme = theme)) { content() }
        }
        waitForIdle()
        val img = captureToImage().toAwtImage()
        ImageIO.write(img, "png", File(outDir, name))
      }
    }

    try {
      saveShot("clean-exact-dark-1120x800.png", 1120, 800, ThemeChoice.DARK) {
        CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.EXACT_DUPLICATES)
      }
      saveShot("clean-exact-light-1120x800.png", 1120, 800, ThemeChoice.LIGHT) {
        CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.EXACT_DUPLICATES)
      }
      // Capture Exact Duplicates Stack (List) mode (Dark, 1120x800) to verify crisp 2 dp red borders on docs
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.EXACT_DUPLICATES)
          }
        }
        waitForIdle()
        onNodeWithText("List").performClick()
        waitForIdle()
        ImageIO.write(captureToImage().toAwtImage(), "png", File(outDir, "clean-exact-stack-dark-1120x800.png"))
      }
      saveShot("clean-similar-dark-1120x800.png", 1120, 800, ThemeChoice.DARK) {
        CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.SIMILAR_PHOTOS)
      }
      saveShot("clean-similar-light-1120x800.png", 1120, 800, ThemeChoice.LIGHT) {
        CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.SIMILAR_PHOTOS)
      }
      saveShot("clean-screenshots-grid-dark-1120x800.png", 1120, 800, ThemeChoice.DARK) {
        CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.OLD_SCREENSHOTS)
      }
      // Capture Large Files Grid (Dark & Light, 1120x800) with 1 card selected to inspect red border & non-hollow tiles
      for ((theme, suffix) in listOf(ThemeChoice.DARK to "dark", ThemeChoice.LIGHT to "light")) {
        runDesktopComposeUiTest(width = 1120, height = 800) {
          setContent {
            SunlightTheme(Settings(theme = theme)) {
              CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.LARGE_FILES)
            }
          }
          waitForIdle()
          onNodeWithText("Product_Launch_Demo.mov").performClick()
          waitForIdle()
          ImageIO.write(captureToImage().toAwtImage(), "png", File(outDir, "clean-large-$suffix-1120x800.png"))
        }
      }
      saveShot("clean-compact-dark-720x560.png", 720, 560, ThemeChoice.DARK) {
        CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.EXACT_DUPLICATES)
      }
      saveShot("clean-compact-similar-light-720x560.png", 720, 560, ThemeChoice.LIGHT) {
        CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.SIMILAR_PHOTOS)
      }
      saveShot("clean-compact-light-720x560.png", 720, 560, ThemeChoice.LIGHT) {
        CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.LARGE_FILES)
      }
      saveShot("multipane-dark-1120x800.png", 1120, 800, ThemeChoice.DARK) {
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
          MultiPane(
            files = multiFiles,
            actions = PickActions(
              canShare = true,
              onCopy = {},
              onShow = {},
              onShare = {},
              onAll = {},
              onClose = {},
              onRemoveFromIndex = {},
              onSelectSimilar = {},
              onCheckDuplicates = { DuplicateScanner.ScanResult(snap.exactGroups, DuplicateScanner.ScanStats(8, 0, 0, 0)) },
              onOpenClean = {},
              onTrash = { _ -> },
            ),
            modifier = Modifier.width(460.dp),
          )
        }
      }
      saveShot("multipane-light-720x560.png", 720, 560, ThemeChoice.LIGHT) {
        Box(Modifier.fillMaxSize().padding(12.dp), contentAlignment = Alignment.Center) {
          MultiPane(
            files = multiFiles,
            actions = PickActions(
              canShare = true,
              onCopy = {},
              onShow = {},
              onShare = {},
              onAll = {},
              onClose = {},
              onRemoveFromIndex = {},
              onSelectSimilar = {},
              onCheckDuplicates = { DuplicateScanner.ScanResult(emptyList(), DuplicateScanner.ScanStats(8, 0, 0, 0)) },
              onTrash = { _ -> },
            ),
            modifier = Modifier.width(440.dp),
          )
        }
      }
      saveShot("select-similar-dark-720x560.png", 720, 560, ThemeChoice.DARK) {
        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
          SelectSimilarDialogContent(
            seed = multiFiles[0],
            threshold = 0.88f,
            onThresholdChange = {},
            sameKindOnly = false,
            onSameKindOnlyChange = {},
            matches = similarMatches,
          )
        }
      }
      saveShot("select-similar-light-720x560.png", 720, 560, ThemeChoice.LIGHT) {
        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
          SelectSimilarDialogContent(
            seed = multiFiles[0],
            threshold = 0.88f,
            onThresholdChange = {},
            sameKindOnly = false,
            onSameKindOnlyChange = {},
            matches = similarMatches,
          )
        }
      }
      // Capture TrashConfirmDialog (default OS Trash + unchecked opt-in permanent delete checkbox)
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.EXACT_DUPLICATES)
          }
        }
        waitForIdle()
        onNodeWithText("Move 2 files to Trash (15 MB)").performClick()
        waitForIdle()
        ImageIO.write(captureToImage().toAwtImage(), "png", File(outDir, "clean-confirm-dark-1120x800.png"))
      }
      // Capture Side-by-Side Compare modal (Dark & Light, 1120x800) on 3-photo Similar Photos group
      for ((theme, suffix) in listOf(ThemeChoice.DARK to "dark", ThemeChoice.LIGHT to "light")) {
        runDesktopComposeUiTest(width = 1120, height = 800) {
          setContent {
            SunlightTheme(Settings(theme = theme)) {
              CleanScreenContent(snapshot = snap, initialBucket = CleanBucket.SIMILAR_PHOTOS)
            }
          }
          waitForIdle()
          onNodeWithText("Compare").performClick()
          waitForIdle()
          ImageIO.write(captureToImage().toAwtImage(), "png", File(outDir, "clean-compare-$suffix-1120x800.png"))
        }
      }
    } finally {
      tmp.deleteRecursively()
    }
  }
}
