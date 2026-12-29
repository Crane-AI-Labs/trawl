package trawl.desktop.clean

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.Fp16
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import trawl.desktop.Strings
import trawl.desktop.ThemeChoice
import trawl.desktop.privacy.LocalPreviewBlur
import trawl.desktop.privacy.PreviewBlur
import trawl.desktop.t
import trawl.desktop.ui.SunlightTheme
import trawl.desktop.ui.clean.CleanScreenContent
import trawl.desktop.ui.clean.DataMapOverlayContent

@OptIn(ExperimentalTestApi::class)
class TopicsAndDataMapUiTest {
  private fun sampleFile(
    id: Long,
    name: String,
    dir: File,
    kind: FileKind = FileKind.PDF,
    sizeBytes: Long = 1_850_000L,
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
      val hues = listOf(0xE8C56E, 0x6EC6D9, 0xE88B7A, 0x9AD18B, 0xB99AE8, 0xF0A870)
      g.color = java.awt.Color(hues[(id.toInt() and 0x7FFFFFFF) % hues.size])
      g.fillRect(0, 0, 96, 72)
      g.color = java.awt.Color(0x161B26)
      g.fillRoundRect(10, 44, 76, 18, 6, 6)
      g.dispose()
      ImageIO.write(img, "png", f)
    } else if (!f.exists()) {
      f.writeText("sample $name")
    }
    val ts = System.currentTimeMillis() - (id % 30L + 1L) * 86_400_000L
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

  private fun fixtureTopicsAndProjection(root: File): Pair<TopicsSnapshot, DataMapProjection> {
    val docs = File(root, "Documents")
    val downloads = File(root, "Downloads")
    val desktop = File(root, "Desktop")
    val pictures = File(root, "Pictures")

    val vecs = LinkedHashMap<Long, FloatArray>()
    // Realistic 3D-subspace topic anchors with natural intra-topic spread so PCA constellations look organic & distinct.
    val anchors = listOf(
      floatArrayOf(0.95f, 0.22f, 0.18f),
      floatArrayOf(-0.88f, 0.36f, -0.24f),
      floatArrayOf(0.18f, -0.92f, 0.31f),
      floatArrayOf(-0.34f, -0.28f, 0.89f),
      floatArrayOf(0.42f, 0.68f, -0.58f),
    )
    fun putClusterVec(id: Long, clusterIdx: Int, itemIdx: Int) {
      val v = FloatArray(Fp16.DIM)
      val anc = anchors[clusterIdx % anchors.size]
      val angle = itemIdx * 2.39996f // golden angle spread inside constellation
      val r = 0.14f + (itemIdx % 5) * 0.055f
      v[0] = anc[0] + kotlin.math.cos(angle) * r
      v[1] = anc[1] + kotlin.math.sin(angle) * r
      v[2] = anc[2] + kotlin.math.sin(angle * 1.7f) * r * 0.85f
      v[3 + clusterIdx] = 0.45f
      v[12 + (itemIdx % 20)] = 0.08f
      var s = 0.0
      for (x in v) s += x * x
      val inv = (1.0 / sqrt(s)).toFloat()
      for (i in v.indices) v[i] *= inv
      vecs[id] = v
    }
    fun putAmbientVec(id: Long, i: Int) {
      val v = FloatArray(Fp16.DIM)
      val theta = i * 2.39996f
      val phi = ((i % 9) - 4) * 0.24f
      v[0] = kotlin.math.cos(theta) * 0.82f
      v[1] = kotlin.math.sin(theta) * 0.82f
      v[2] = phi
      v[40 + (i % 30)] = 0.35f
      var s = 0.0
      for (x in v) s += x * x
      val inv = (1.0 / sqrt(s)).toFloat()
      for (i2 in v.indices) v[i2] *= inv
      vecs[id] = v
    }

    val t1Files = (listOf(
      sampleFile(101, "Trawl_1.1_Launch_Checklist.pdf", docs, FileKind.PDF, 3_420_000L),
      sampleFile(102, "App_Store_Notarization_Log.pdf", downloads, FileKind.PDF, 1_120_000L),
      sampleFile(103, "Hero_Screenshot_Dark.png", desktop, FileKind.SCREENSHOT, 2_890_000L),
      sampleFile(104, "Product_Hunt_Banner.png", pictures, FileKind.IMAGE, 4_120_000L),
      sampleFile(105, "Release_Notes_Draft.docx", docs, FileKind.DOCUMENT, 480_000L),
      sampleFile(106, "Benchmark_Results_Q2.pdf", downloads, FileKind.PDF, 2_210_000L),
    ) + (7..14).map { i ->
      sampleFile(100L + i, "Trawl_Demo_Clip_$i.pdf", if (i % 2 == 0) docs else downloads, FileKind.PDF, 1_100_000L)
    }).onEachIndexed { i, f -> putClusterVec(f.id, 0, i) }

    val t2Files = (listOf(
      sampleFile(201, "Kololo_Apartment_Lease_2026.pdf", docs, FileKind.PDF, 2_950_000L),
      sampleFile(202, "URA_Tax_Receipt_May.pdf", downloads, FileKind.PDF, 840_000L),
      sampleFile(203, "Quarterly_Expenses_Ledger.xlsx", docs, FileKind.DOCUMENT, 1_310_000L),
      sampleFile(204, "Bank_Statement_April.pdf", downloads, FileKind.PDF, 1_650_000L),
      sampleFile(205, "Invoice_Fiber_Internet.pdf", desktop, FileKind.PDF, 520_000L),
    ) + (6..12).map { i ->
      sampleFile(200L + i, "Receipt_Statement_$i.pdf", if (i % 2 == 0) downloads else docs, FileKind.PDF, 740_000L)
    }).onEachIndexed { i, f -> putClusterVec(f.id, 1, i) }

    val t3Files = (listOf(
      sampleFile(301, "Kigali_Flight_Itinerary.pdf", downloads, FileKind.PDF, 910_000L),
      sampleFile(302, "Lake_Kivu_Sunset.jpg", pictures, FileKind.IMAGE, 5_640_000L),
      sampleFile(303, "Hotel_Confirmation_Kigali.pdf", docs, FileKind.PDF, 740_000L),
      sampleFile(304, "Conference_Badge_Photo.png", pictures, FileKind.IMAGE, 3_120_000L),
      sampleFile(305, "Travel_Notes_VoiceMemo.m4a", desktop, FileKind.AUDIO, 6_400_000L),
    ) + (6..12).map { i ->
      sampleFile(300L + i, "Kigali_Photo_$i.jpg", pictures, FileKind.IMAGE, 3_200_000L)
    }).onEachIndexed { i, f -> putClusterVec(f.id, 2, i) }

    val t4Files = (listOf(
      sampleFile(401, "Solar_Inverter_Wiring_Diagram.pdf", docs, FileKind.PDF, 4_800_000L),
      sampleFile(402, "Battery_Bank_Sizing_Calc.xlsx", downloads, FileKind.DOCUMENT, 920_000L),
      sampleFile(403, "Roof_Panel_Layout.png", pictures, FileKind.IMAGE, 3_880_000L),
      sampleFile(404, "Installer_Quote_Kampala.pdf", desktop, FileKind.PDF, 1_240_000L),
    ) + (5..10).map { i ->
      sampleFile(400L + i, "Solar_Array_Spec_$i.pdf", docs, FileKind.PDF, 1_450_000L)
    }).onEachIndexed { i, f -> putClusterVec(f.id, 3, i) }

    val t5Files = (listOf(
      sampleFile(501, "Luganda_ASR_Dataset_Notes.pdf", docs, FileKind.PDF, 2_100_000L),
      sampleFile(502, "Whisper_Eval_Metrics.csv", downloads, FileKind.DOCUMENT, 610_000L),
      sampleFile(503, "Voice_Sample_Kampala.wav", desktop, FileKind.AUDIO, 8_200_000L),
      sampleFile(504, "Phoneme_Alignment_Chart.png", pictures, FileKind.SCREENSHOT, 1_950_000L),
    ) + (5..10).map { i ->
      sampleFile(500L + i, "Speech_Eval_Run_$i.csv", downloads, FileKind.DOCUMENT, 540_000L)
    }).onEachIndexed { i, f -> putClusterVec(f.id, 4, i) }

    val ambient = (0 until 36).map { i ->
      val f = sampleFile(700L + i, "note_archive_$i.pdf", if (i % 2 == 0) docs else downloads, FileKind.PDF, 420_000L)
      putAmbientVec(f.id, i)
      f
    }

    val topics = listOf(
      VirtualTopic(
        id = "topic:0:trawl-launch",
        name = "Trawl Launch",
        colorIndex = 0,
        files = t1Files,
        folderBreakdown = listOf("Documents" to 2, "Downloads" to 2, "Desktop" to 1, "Pictures" to 1),
        kindBreakdown = listOf(FileKind.PDF to 3, FileKind.IMAGE to 1, FileKind.SCREENSHOT to 1, FileKind.DOCUMENT to 1),
        cohesion = 0.86f,
      ),
      VirtualTopic(
        id = "topic:1:finance-housing",
        name = "Finance & Lease",
        colorIndex = 1,
        files = t2Files,
        folderBreakdown = listOf("Documents" to 2, "Downloads" to 2, "Desktop" to 1),
        kindBreakdown = listOf(FileKind.PDF to 4, FileKind.DOCUMENT to 1),
        cohesion = 0.83f,
      ),
      VirtualTopic(
        id = "topic:2:kigali-trip",
        name = "Kigali Trip",
        colorIndex = 2,
        files = t3Files,
        folderBreakdown = listOf("Pictures" to 2, "Downloads" to 1, "Documents" to 1, "Desktop" to 1),
        kindBreakdown = listOf(FileKind.PDF to 2, FileKind.IMAGE to 2, FileKind.AUDIO to 1),
        cohesion = 0.81f,
      ),
      VirtualTopic(
        id = "topic:3:solar-setup",
        name = "Solar Setup",
        colorIndex = 3,
        files = t4Files,
        folderBreakdown = listOf("Documents" to 1, "Downloads" to 1, "Pictures" to 1, "Desktop" to 1),
        kindBreakdown = listOf(FileKind.PDF to 2, FileKind.DOCUMENT to 1, FileKind.IMAGE to 1),
        cohesion = 0.80f,
      ),
      VirtualTopic(
        id = "topic:4:speech-research",
        name = "Speech Models",
        colorIndex = 4,
        files = t5Files,
        folderBreakdown = listOf("Documents" to 1, "Downloads" to 1, "Desktop" to 1, "Pictures" to 1),
        kindBreakdown = listOf(FileKind.PDF to 1, FileKind.DOCUMENT to 1, FileKind.AUDIO to 1, FileKind.SCREENSHOT to 1),
        cohesion = 0.78f,
      ),
    )

    val snapshot = TopicsSnapshot(
      topics = topics,
      ambientFiles = ambient,
      sampledFiles = topics.sumOf { it.fileCount } + ambient.size,
      tookMs = 42L,
    )
    val projection = DataMapProjector.project(snapshot, vecs, maxPoints = 600)
    return snapshot to projection
  }

  @Test fun topicsTabRendersFirstUnderOrganizeFiltersInsideTopicAndTriggersGather() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-topics-ui").toFile()
    try {
      val (topicsSnap, _) = fixtureTopicsAndProjection(tmp)
      var selectedTopicId by mutableStateOf<String?>(topicsSnap.topics.first().id)
      var gathered: VirtualTopic? = null

      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(ThemeChoice.DARK) {
            CleanScreenContent(
              snapshot = CleanSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), 120, 40L),
              selectedTab = CleanTab.TOPICS,
              topicsSnapshot = topicsSnap,
              selectedTopicId = selectedTopicId,
              onSelectTopic = { selectedTopicId = it },
              onGatherTopic = { gathered = it },
            )
          }
        }
        waitForIdle()

        // Topics tab is visible and Virtual badge + first topic files render immediately
        onNodeWithText("Virtual").assertIsDisplayed()
        onNodeWithText("Trawl_1.1_Launch_Checklist.pdf").assertIsDisplayed()

        // Clicking a second topic updates the detail pane
        onNodeWithText("Kigali Trip").performClick()
        waitForIdle()
        assertEquals("topic:2:kigali-trip", selectedTopicId)
        onNodeWithText("Kigali_Flight_Itinerary.pdf").assertIsDisplayed()

        // Typing inside inline topic search filters files live
        onNodeWithContentDescription("Search inside Kigali Trip…").performTextInput("Sunset")
        waitForIdle()
        onNodeWithText("Lake_Kivu_Sunset.jpg").assertIsDisplayed()
        assertTrue(onAllNodesWithText("Kigali_Flight_Itinerary.pdf").fetchSemanticsNodes().isEmpty())

        // Clicking Gather into one folder… triggers onGatherTopic
        onNodeWithText("Gather into one folder…").performClick()
        waitForIdle()
        val picked = assertNotNull(gathered)
        assertEquals("topic:2:kigali-trip", picked.id)
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test fun dataMapOverlayRendersSpotlightAndCleanObservatoryHudWithoutFpsBadge() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-datamap-ui").toFile()
    try {
      val (_, projection) = fixtureTopicsAndProjection(tmp)
      var openedTopicId: String? = null
      var closed = false

      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(ThemeChoice.DARK) {
            DataMapOverlayContent(
              projection = projection,
              loading = false,
              error = null,
              onClose = { closed = true },
              onPreviewFile = { _, _ -> },
              onOpenInTopics = { openedTopicId = it },
              runIntroAnimation = false,
            )
          }
        }
        waitForIdle()

        onNodeWithText("Your Data Map").assertIsDisplayed()
        onNodeWithText("Reset view").assertIsDisplayed()
        onNodeWithText("Esc Close").assertIsDisplayed()

        // Explicit UI polish rule: NO "0 fps" or "on-device" floating badge.
        assertTrue(onAllNodesWithText("0 fps", substring = true, ignoreCase = true).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("on-device", substring = true, ignoreCase = true).fetchSemanticsNodes().isEmpty())

        // Click a Topic Pill -> Spotlight card opens with `Open in Topics →`
        onNodeWithText("Trawl Launch").performClick()
        waitForIdle()
        onNodeWithText("Open in Topics →").assertIsDisplayed()
        onNodeWithText("Open in Topics →").performClick()
        waitForIdle()
        assertEquals("topic:0:trawl-launch", openedTopicId)

        // Esc first clears spotlight, second Esc closes overlay
        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertTrue(!closed, "First Esc should clear spotlight before closing")
        assertTrue(onAllNodesWithText("Open in Topics →").fetchSemanticsNodes().isEmpty())

        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertTrue(closed, "Second Esc should close Your Data Map")
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test fun renderTopicsAndDataMapScreenshots() {
    Strings.use(java.util.Locale.ENGLISH)
    val outDir = System.getenv("TRAWL_SHOTS_OUT_DIR")?.let(::File) ?: Files.createTempDirectory("trawl-topics-and-galaxy-shots").toFile()
    outDir.mkdirs()
    val tmp = Files.createTempDirectory("trawl-shots-fixture").toFile()
    try {
      val (topicsSnap, projection) = fixtureTopicsAndProjection(tmp)

      fun renderTopics(theme: ThemeChoice, fileName: String) {
        runDesktopComposeUiTest(width = 1120, height = 800) {
          setContent {
            SunlightTheme(theme) {
              CleanScreenContent(
                snapshot = CleanSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), 342, 85L),
                selectedTab = CleanTab.TOPICS,
                topicsSnapshot = topicsSnap,
                selectedTopicId = topicsSnap.topics.first().id,
              )
            }
          }
          waitForIdle()
          ImageIO.write(captureToImage().toAwtImage(), "png", File(outDir, fileName))
        }
      }

      renderTopics(ThemeChoice.DARK, "topics-dark-1120x800.png")
      renderTopics(ThemeChoice.LIGHT, "topics-light-1120x800.png")

      // Data Map: default constellation view with one star hovered to showcase reticle + hover card
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(ThemeChoice.DARK) {
            DataMapOverlayContent(
              projection = projection,
              loading = false,
              error = null,
              onClose = {},
              onPreviewFile = { _, _ -> },
              onOpenInTopics = {},
              initialHoveredIndex = 0,
              runIntroAnimation = false,
            )
          }
        }
        waitForIdle()
        ImageIO.write(captureToImage().toAwtImage(), "png", File(outDir, "datamap-dark-1120x800.png"))
      }

      // Data Map: Spotlight view highlighting a constellation + top-right Spotlight Card (`Open in Topics →`)
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          SunlightTheme(ThemeChoice.DARK) {
            DataMapOverlayContent(
              projection = projection,
              loading = false,
              error = null,
              onClose = {},
              onPreviewFile = { _, _ -> },
              onOpenInTopics = {},
              initialSpotlightTopicId = "topic:0:trawl-launch",
              runIntroAnimation = false,
            )
          }
        }
        waitForIdle()
        ImageIO.write(captureToImage().toAwtImage(), "png", File(outDir, "datamap-spotlight-1120x800.png"))
      }

      listOf(
        "topics-dark-1120x800.png",
        "topics-light-1120x800.png",
        "datamap-dark-1120x800.png",
        "datamap-spotlight-1120x800.png",
      ).forEach { name ->
        val f = File(outDir, name)
        assertTrue(f.exists() && f.length() > 10_000L, "Expected rendered PNG $name")
      }
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test fun privacyBlurHidesFilenameAndFolderInTopicsAndDataMapHoverCard() {
    Strings.use(java.util.Locale.ENGLISH)
    val tmp = Files.createTempDirectory("trawl-blur-audit").toFile()
    try {
      val secretDir = File(tmp, "SecretClinic")
      val privatePhoto = sampleFile(901, "private_medical_scan.png", secretDir, FileKind.IMAGE, 2_100_000L)
        .copy(looksPrivate = 0.99f)
      val normalDoc = sampleFile(902, "public_budget_notes.pdf", File(tmp, "Documents"), FileKind.PDF, 600_000L)
      val topic = VirtualTopic(
        id = "topic:0:mixed",
        name = "Mixed",
        colorIndex = 0,
        files = listOf(privatePhoto, normalDoc),
        folderBreakdown = listOf("SecretClinic" to 1, "Documents" to 1),
        kindBreakdown = listOf(FileKind.IMAGE to 1, FileKind.PDF to 1),
        cohesion = 0.8f,
      )
      val snap = TopicsSnapshot(listOf(topic), emptyList(), sampledFiles = 2, tookMs = 1L)
      val proj = DataMapProjection(
        points = listOf(
          DataMapPoint(privatePhoto, 0f, 0f, 0f, topic.id, topic.name, 0, "SecretClinic"),
        ),
        topics = listOf(DataMapTopicChip(topic.id, topic.name, 0, 1, 1, 0f, 0f, 0f)),
        edges = emptyList(),
        tookMs = 1L,
      )
      val blur = PreviewBlur(enabled = true)
      val hiddenLabel = t("hidden_tile")
      var previewCalls = 0

      // 1. TopicsPane masks blurred filename & folder, rejects searching raw filename, and ignores Space while search focused.
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          CompositionLocalProvider(LocalPreviewBlur provides blur) {
            SunlightTheme(ThemeChoice.DARK) {
              CleanScreenContent(
                snapshot = CleanSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), 2, 1L),
                selectedTab = CleanTab.TOPICS,
                topicsSnapshot = snap,
                selectedTopicId = topic.id,
              )
            }
          }
        }
        waitForIdle()
        onNodeWithText(hiddenLabel).assertIsDisplayed()
        assertTrue(onAllNodesWithText("private_medical_scan.png").fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("SecretClinic", substring = true).fetchSemanticsNodes().isEmpty())

        // Typing raw filename of blurred photo must NOT match it in topic search
        val searchNode = onNodeWithContentDescription("Search inside Mixed…")
        searchNode.performClick()
        searchNode.performKeyInput { pressKey(Key.Spacebar) }
        waitForIdle()
        assertEquals(0, previewCalls)
        searchNode.performTextInput("private_medical_scan")
        waitForIdle()
        assertTrue(onAllNodesWithText(hiddenLabel).fetchSemanticsNodes().isEmpty())
      }

      // 2. DataMapHoverCard masks blurred filename & folder, and Esc over previewOpen dismisses ONLY preview.
      var dismissedPreview = 0
      var closedMap = 0
      runDesktopComposeUiTest(width = 1120, height = 800) {
        setContent {
          CompositionLocalProvider(LocalPreviewBlur provides blur) {
            SunlightTheme(ThemeChoice.DARK) {
              DataMapOverlayContent(
                projection = proj,
                loading = false,
                error = null,
                onClose = { closedMap++ },
                onPreviewFile = { _, _ -> previewCalls++ },
                onOpenInTopics = {},
                previewOpen = true,
                onDismissPreview = { dismissedPreview++ },
                initialSpotlightTopicId = topic.id,
                initialHoveredIndex = 0,
                runIntroAnimation = false,
              )
            }
          }
        }
        waitForIdle()
        onNodeWithText(hiddenLabel).assertIsDisplayed()
        assertTrue(onAllNodesWithText("private_medical_scan.png").fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText("SecretClinic", substring = true).fetchSemanticsNodes().isEmpty())

        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(1, dismissedPreview, "Esc over QuickLook must dismiss ONLY preview")
        assertEquals(0, closedMap, "Esc over QuickLook must NOT close Data Map")
        onNodeWithText("Open in Topics →").assertIsDisplayed()
      }
    } finally {
      tmp.deleteRecursively()
    }
  }
}
