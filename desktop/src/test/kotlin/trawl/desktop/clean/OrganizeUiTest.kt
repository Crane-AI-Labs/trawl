package trawl.desktop.clean

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.craneai.findr.index.IndexStore
import trawl.desktop.Settings
import trawl.desktop.SettingsStore
import trawl.desktop.Strings
import trawl.desktop.ThemeChoice
import trawl.desktop.ui.SunlightTheme
import trawl.desktop.ui.clean.CleanScreenContent
import trawl.desktop.ui.search.MultiPane
import trawl.desktop.ui.search.PickActions

@OptIn(ExperimentalTestApi::class)
class OrganizeUiTest {
  private fun sampleFile(
    id: Long,
    name: String,
    dir: File,
    kind: FileKind = FileKind.PDF,
    sizeBytes: Long = 2_400_000L,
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
    val ts = System.currentTimeMillis() - 45L * 86_400_000L
    return IndexedFile(
      id = id,
      uri = f.toURI().toString(),
      name = name,
      relativePath = dir.name,
      mimeType = mime,
      kind = kind,
      sizeBytes = sizeBytes,
      modifiedMillis = ts,
      dateMillis = ts,
      width = if (kind == FileKind.IMAGE || kind == FileKind.SCREENSHOT) 1920 else null,
      height = if (kind == FileKind.IMAGE || kind == FileKind.SCREENSHOT) 1080 else null,
    )
  }

  private fun samplePlan(root: File): OrganizationPlan {
    val dl = File(root, "Downloads")
    val docs = File(root, "Documents")

    val b1 = sampleFile(101L, "Boarding_Pass_KGL.jpg", dl, FileKind.IMAGE, 1_400_000L)
    val b2 = sampleFile(102L, "Hotel_Booking_Addis.pdf", dl, FileKind.PDF, 620_000L)
    val b3 = sampleFile(103L, "Visa_Confirmation.pdf", dl, FileKind.PDF, 380_000L)

    val i1 = sampleFile(104L, "Invoice_2026_03.pdf", dl, FileKind.PDF, 510_000L)
    val i2 = sampleFile(105L, "Receipt_Cloud_Feb.pdf", dl, FileKind.PDF, 290_000L)
    val i3 = sampleFile(106L, "Tax_Summary_2025.pdf", dl, FileKind.PDF, 840_000L)

    val m1 = sampleFile(107L, "README_notes.txt", dl, FileKind.DOCUMENT, 12_000L)
    val m2 = sampleFile(108L, "Random_Clip.png", dl, FileKind.SCREENSHOT, 440_000L)

    val existingTravel = ProposedFolder(
      id = "existing-travel",
      name = "Travel & Trips",
      destDir = File(docs, "Travel & Trips").absolutePath,
      isExistingFolder = true,
      matchScore = 0.91f,
      moves = listOf(
        ProposedMove(b1, File(dl, b1.name).absolutePath, 0.93f),
        ProposedMove(b2, File(dl, b2.name).absolutePath, 0.90f),
        ProposedMove(b3, File(dl, b3.name).absolutePath, 0.89f),
      ),
    )
    val newFinance = ProposedFolder(
      id = "new-finance",
      name = "Invoices & Receipts",
      destDir = File(dl, "Invoices & Receipts").absolutePath,
      isExistingFolder = false,
      matchScore = 0.87f,
      moves = listOf(
        ProposedMove(i1, File(dl, i1.name).absolutePath, 0.89f),
        ProposedMove(i2, File(dl, i2.name).absolutePath, 0.86f),
        ProposedMove(i3, File(dl, i3.name).absolutePath, 0.85f),
      ),
    )
    return OrganizationPlan(
      sourceLabel = dl.absolutePath,
      destinationRoot = dl.absolutePath,
      strategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
      folders = listOf(existingTravel, newFinance),
      untouched = listOf(m1, m2),
      tookMs = 180L,
    )
  }

  private fun sampleCleanSnapshot(root: File): CleanSnapshot {
    val docs = File(root, "Documents/Finance/2026_Quarterly_Reports")
    val dl = File(root, "Downloads")
    val desk = File(root, "Desktop")
    val f1 = sampleFile(1L, "Annual_Board_Financial_Summary_2026_Final_Signed.pdf", docs, FileKind.PDF, 7_400_000L)
    val f2 = sampleFile(2L, "Annual_Board_Financial_Summary_2026_Final_Signed (1).pdf", dl, FileKind.PDF, 7_400_000L)
    val f3 = sampleFile(3L, "Annual_Board_Financial_Summary_2026_Final_Signed.pdf", desk, FileKind.PDF, 7_400_000L)
    val exact = DuplicateGroup(
      id = "exact:fin",
      kind = CleanBucket.EXACT_DUPLICATES,
      items = listOf(
        CleanGroupItem(f1, keepRecommended = true, keepReason = KeepReason.ORGANIZED_FOLDER, similarity = 1.0f),
        CleanGroupItem(f2, keepRecommended = false, keepReason = null, similarity = 1.0f),
        CleanGroupItem(f3, keepRecommended = false, keepReason = null, similarity = 1.0f),
      ),
      reclaimableBytes = 14_800_000L,
      matchLabel = "Exact match",
    )
    return CleanSnapshot(
      exactGroups = listOf(exact),
      similarGroups = emptyList(),
      oldScreenshots = emptyList(),
      largeFiles = emptyList(),
      scannedFiles = 1842,
      tookMs = 310L,
    )
  }

  @Test
  fun unifiedSidebarOrganizePlanRenameApplyAndUndoHistoryWorkEndToEnd() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-org-ui").toFile()
    val dl = File(tmp, "Downloads").apply { mkdirs() }
    val desk = File(tmp, "Desktop").apply { mkdirs() }
    val snap = sampleCleanSnapshot(tmp)
    val plan = samplePlan(tmp)
    var activeTab by mutableStateOf(CleanTab.EXACT_DUPLICATES)
    var strategy by mutableStateOf(OrganizeStrategy.SMART_TOPICS_MAGNET)
    var appliedRenames by mutableStateOf<Map<String, String>>(emptyMap())
    var appliedExcluded by mutableStateOf<Set<Long>>(emptySet())
    var lastBatchId by mutableStateOf<String?>(null)
    var lastSummary by mutableStateOf<Pair<Int, Int>?>(null)
    var batches by mutableStateOf(
      listOf(
        IndexStore.StoredOrgBatch(
          id = "batch-old-1",
          createdAtMs = System.currentTimeMillis() - 3_600_000L,
          sourceLabel = dl.absolutePath,
          strategy = "smart",
          fileCount = 12,
          folderCount = 3,
          undoneAtMs = null,
        ),
      ),
    )
    var undoneBatchId: String? = null
    var backCount = 0

    try {
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(Settings(theme = ThemeChoice.DARK)) {
            CleanScreenContent(
              snapshot = snap,
              selectedTab = activeTab,
              onSelectTab = { activeTab = it },
              onBack = { backCount++ },
              organizePlan = plan.copy(strategy = strategy),
              organizationBatches = batches,
              lastOrgBatchId = lastBatchId,
              lastOrgSummary = lastSummary,
              organizeQuickFolders = listOf(dl.absolutePath, desk.absolutePath),
              organizeSourceFolder = dl.absolutePath,
              organizeStrategy = strategy,
              onSelectOrganizeStrategy = { strategy = it },
              onApplyOrganize = { p, excluded, renames ->
                appliedExcluded = excluded
                appliedRenames = renames
                lastBatchId = "batch-new-2"
                val moved = p.totalMoves - excluded.size
                lastSummary = moved to p.folders.size
                batches = listOf(
                  IndexStore.StoredOrgBatch(
                    id = "batch-new-2",
                    createdAtMs = System.currentTimeMillis(),
                    sourceLabel = p.sourceLabel,
                    strategy = p.strategy.cliKey,
                    fileCount = moved,
                    folderCount = p.folders.size,
                    undoneAtMs = null,
                  ),
                ) + batches
              },
              onUndoBatch = { bid ->
                undoneBatchId = bid
                batches = batches.map { b ->
                  if (b.id == bid) b.copy(undoneAtMs = System.currentTimeMillis()) else b
                }
                if (lastBatchId == bid) {
                  lastBatchId = null
                  lastSummary = null
                }
              },
            )
          }
        }
        waitForIdle()

        // 1. Unified 2-section sidebar visible: FREE UP SPACE + ORGANIZE & SORT
        onNodeWithText("Clean & Organize").assertIsDisplayed()
        onNodeWithText("FREE UP SPACE").assertIsDisplayed()
        onNodeWithText("ORGANIZE & SORT").assertIsDisplayed()
        onNodeWithText("Organize a Folder").assertIsDisplayed()
        onNodeWithText("Undo History").assertIsDisplayed()

        // 2. Switch to Organize a Folder -> verify source/dest/strategies/cards/outliers
        onNodeWithText("Organize a Folder").performClick()
        waitForIdle()
        assertEquals(CleanTab.ORGANIZE, activeTab)
        onNodeWithText("Smart + Folder Magnet").assertIsDisplayed()
        onNodeWithText("Similar items").assertIsDisplayed()
        onNodeWithText("File type").assertIsDisplayed()
        onNodeWithText("Year & month").assertIsDisplayed()
        onNodeWithText("Type + Date").assertIsDisplayed()

        // Switch strategy chip -> updates strategy cleanly
        onNodeWithText("File type").performClick()
        waitForIdle()
        assertEquals(OrganizeStrategy.FILE_TYPE, strategy)

        // Existing folder magnet vs New folder badges
        onNodeWithText("Existing folder", substring = true).assertIsDisplayed()
        onNodeWithText("New folder").assertIsDisplayed()
        onNodeWithText("Travel & Trips").assertIsDisplayed()
        onNodeWithText("Invoices & Receipts").assertIsDisplayed()

        // Rename New Folder inline -> pressing Esc cancels ONLY rename (restores prior name & never exits Clean!)
        onNodeWithContentDescription("Rename folder").performClick()
        waitForIdle()
        onNodeWithText("Invoices & Receipts").performTextClearance()
        onNodeWithText("").performTextInput("Oops Temp")
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(0, backCount, "Esc while editing a folder name must NOT exit Clean & Organize")
        onNodeWithText("Invoices & Receipts").assertIsDisplayed()

        // Rename New Folder inline and click Move directly WITHOUT pressing Enter or ✓ -> live name MUST apply!
        onNodeWithContentDescription("Rename folder").performClick()
        waitForIdle()
        onNodeWithText("Invoices & Receipts").performTextClearance()
        onNodeWithText("").performTextInput("Finance 2026")
        waitForIdle()

        // Exclude one file (id=103L) -> Apply count drops from 6 to 5
        onNodeWithText("Visa_Confirmation.pdf").performClick()
        waitForIdle()
        onNodeWithText("Move 5 files into 2 folders").assertIsDisplayed()

        // Expand "Leave untouched" outlier strip
        onNodeWithText("Show files").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("README_notes.txt").performScrollTo().assertIsDisplayed()

        // Click Sun-Gold Apply button -> applies renames + excludes + reveals inline [ Undo ] bar!
        onNodeWithText("Move 5 files into 2 folders").performClick()
        waitForIdle()
        assertEquals(setOf(103L), appliedExcluded)
        assertEquals("Finance 2026", appliedRenames["new-finance"])
        onNodeWithText("Moved 5 files into 2 folders", substring = true).assertIsDisplayed()
        onNodeWithText("Undo").assertIsDisplayed()

        // 3. Switch to Undo History -> undo batch-old-1 -> shows "Undone" badge
        onNodeWithText("Undo History").performClick()
        waitForIdle()
        assertEquals(CleanTab.UNDO_HISTORY, activeTab)
        onAllNodesWithText("Undo History")[0].assertIsDisplayed()
        onNodeWithText("12 files · 3 folders", substring = true).assertIsDisplayed()
        onAllNodesWithText("Undo")[1].performClick()
        waitForIdle()
        assertEquals("batch-old-1", undoneBatchId)
        onNodeWithText("Undone").assertIsDisplayed()
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun similarThresholdPersistsInSettingsStore() {
    val tmp = Files.createTempDirectory("trawl-sim-thresh-settings").toFile()
    try {
      val store = SettingsStore(File(tmp, "settings.json"))
      val initial = store.load()
      assertEquals(0.965f, initial.cleanSimilarThreshold, 0.0001f)
      store.save(initial.copy(cleanSimilarThreshold = 0.875f))
      val reloaded = store.load()
      assertEquals(0.875f, reloaded.cleanSimilarThreshold, 0.0001f)
    } finally {
      tmp.deleteRecursively()
    }
  }

  /** Renders all 6 Phase 2 visual proof PNGs when `TRAWL_PHASE2_SHOTS_DIR` is set. */
  @Test
  fun renderPhase2CleanAndOrganizeShotsIfRequested() {
    val outDir = System.getenv("TRAWL_PHASE2_SHOTS_DIR")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
    outDir.mkdirs()
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-phase2-shots").toFile()
    val dl = File(tmp, "Downloads").apply { mkdirs() }
    val desk = File(tmp, "Desktop").apply { mkdirs() }
    val docs = File(tmp, "Documents").apply { mkdirs() }
    val snap = sampleCleanSnapshot(tmp)
    val plan = samplePlan(tmp)
    val batches = listOf(
      IndexStore.StoredOrgBatch(
        id = "batch-1",
        createdAtMs = System.currentTimeMillis() - 900_000L,
        sourceLabel = dl.absolutePath,
        strategy = "smart",
        fileCount = 14,
        folderCount = 4,
        undoneAtMs = null,
      ),
      IndexStore.StoredOrgBatch(
        id = "batch-2",
        createdAtMs = System.currentTimeMillis() - 86_400_000L,
        sourceLabel = desk.absolutePath,
        strategy = "type",
        fileCount = 9,
        folderCount = 3,
        undoneAtMs = System.currentTimeMillis() - 43_200_000L,
      ),
    )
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
        docs,
        if (id in 4L..5L) FileKind.PDF else if (id == 3L) FileKind.SCREENSHOT else FileKind.IMAGE,
        1_600_000L * id,
      )
    }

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
      saveShot("organize-dark-1120x800.png", 1120, 800, ThemeChoice.DARK) {
        CleanScreenContent(
          snapshot = snap,
          selectedTab = CleanTab.ORGANIZE,
          organizePlan = plan,
          organizationBatches = batches,
          organizeQuickFolders = listOf(dl.absolutePath, desk.absolutePath, docs.absolutePath),
          organizeSourceFolder = dl.absolutePath,
          organizeStrategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
        )
      }
      saveShot("organize-light-1120x800.png", 1120, 800, ThemeChoice.LIGHT) {
        CleanScreenContent(
          snapshot = snap,
          selectedTab = CleanTab.ORGANIZE,
          organizePlan = plan,
          organizationBatches = batches,
          organizeQuickFolders = listOf(dl.absolutePath, desk.absolutePath, docs.absolutePath),
          organizeSourceFolder = dl.absolutePath,
          organizeStrategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
        )
      }
      saveShot("undo-history-dark-1120x800.png", 1120, 800, ThemeChoice.DARK) {
        CleanScreenContent(
          snapshot = snap,
          selectedTab = CleanTab.UNDO_HISTORY,
          organizePlan = plan,
          organizationBatches = batches,
        )
      }
      saveShot("multipane-phase2-dark-1120x800.png", 1120, 800, ThemeChoice.DARK) {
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
              onOrganizeIntoFolders = {},
              onMoveToFolder = {},
              onSelectSimilar = {},
              onCheckDuplicates = { DuplicateScanner.ScanResult(emptyList(), DuplicateScanner.ScanStats(8, 0, 0, 0)) },
              onTrash = { _ -> },
            ),
            modifier = Modifier.width(460.dp),
          )
        }
      }
      saveShot("clean-exact-polished-dark-1120x800.png", 1120, 800, ThemeChoice.DARK) {
        CleanScreenContent(
          snapshot = snap,
          cleanKeepPrefs = setOf(2L),
          selectedTab = CleanTab.EXACT_DUPLICATES,
          organizePlan = plan,
          organizationBatches = batches,
        )
      }
      saveShot("organize-compact-dark-720x560.png", 720, 560, ThemeChoice.DARK) {
        CleanScreenContent(
          snapshot = snap,
          selectedTab = CleanTab.ORGANIZE,
          organizePlan = plan,
          organizationBatches = batches,
          organizeQuickFolders = listOf(dl.absolutePath, desk.absolutePath, docs.absolutePath),
          organizeSourceFolder = dl.absolutePath,
          organizeStrategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
        )
      }
      assertNotNull(File(outDir, "organize-dark-1120x800.png").takeIf { it.length() > 0 })
    } finally {
      tmp.deleteRecursively()
    }
  }
}
