package com.craneai.findr.ui.search

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.PrivateLook
import com.craneai.findr.core.SearchHit
import com.craneai.findr.ui.clean.CleanFilePreviewSheet
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.PreviewBlur
import com.craneai.findr.ui.settings.ScopeAddActionsRow
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.ThemeMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Compose UI + Screenshot verification for `#876` & Option A (`#891`):
 *  1. `FolderScopeEditor` `Add a folder` + `Add files` buttons (Light, Dark, Go `360 dp @ 200%`).
 *  2. Direct `⋮` -> `FileActionSheet` (Option A: 1 tap, zero intermediate dropdown) on `FileRow` & `MediaCell`
 *     plus `CleanFilePreviewSheet`, strictly gated behind `LocalPreviewBlur`.
 *  3. Real Compose renders for the public-safe Issue #1 guide screenshot (`Quarterly Budget 2026.pdf`, `Field Notes.docx`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class PickerAndQuickActionsScreenshotTest {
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

  private fun sampleFile(
    id: Long,
    name: String,
    rel: String,
    kind: FileKind,
    sizeBytes: Long = 1_250_000L,
    looksPrivate: Float? = null,
    pageCount: Int? = null,
  ) = IndexedFile(
    id = id,
    uri = "fake://$id/$name",
    relativePath = rel,
    name = name,
    kind = kind,
    mimeType = when (kind) {
      FileKind.PDF -> "application/pdf"
      FileKind.DOCUMENT -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
      else -> "image/jpeg"
    },
    sizeBytes = sizeBytes,
    modifiedMillis = 1_760_000_000_000L,
    pageCount = pageCount,
    looksPrivate = looksPrivate,
  )

  @Test fun renderFolderScopeAddButtonsLightAndDark() {
    var mode by mutableStateOf(ThemeMode.LIGHT)
    rule.setContent {
      FindrTheme(mode = mode) {
        val t = LocalSunlight.current
        Box(Modifier.fillMaxWidth().background(t.paper).padding(Sun.Gutter)) {
          ScopeAddActionsRow(
            onAddFolder = {},
            onAddFiles = {},
            feedback = "Added 2 folders from selected files",
          )
        }
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("scope-add-folder-btn").assertIsDisplayed()
    rule.onNodeWithTag("scope-add-files-btn").assertIsDisplayed()
    rule.onNodeWithTag("scope-add-files-feedback").assertIsDisplayed()
    saveShot("picker_scope_buttons_light")

    mode = ThemeMode.DARK
    rule.waitForIdle()
    saveShot("picker_scope_buttons_dark")
  }

  @Test
  @Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
  fun renderFolderScopeAddButtonsAndQuickActionsGo360dp200Pct() {
    val doc = sampleFile(11L, "Home_Budget_2026.xlsx", "Download/Finances/", FileKind.DOCUMENT)
    rule.setContent {
      val base = LocalDensity.current
      CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
        FindrTheme(mode = ThemeMode.LIGHT) {
          val t = LocalSunlight.current
          Column(
            Modifier.fillMaxWidth().background(t.paper).padding(Sun.Gutter),
            verticalArrangement = Arrangement.spacedBy(Sun.S16),
          ) {
            ScopeAddActionsRow(
              onAddFolder = {},
              onAddFiles = {},
              feedback = "Added 1 folder from selected files",
            )
            FileRow(
              hit = SearchHit(doc, score = 0.9, reason = MatchReason.WORDS),
              onOpen = {},
              onShare = {},
              onCopy = {},
              onToggle = {},
              onMoreOptions = {},
            )
          }
        }
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("scope-add-folder-btn").assertIsDisplayed()
    rule.onNodeWithTag("scope-add-files-btn").assertIsDisplayed()
    rule.onNodeWithTag("result-more-11").assertIsDisplayed()
    saveShot("picker_and_actions_go_360dp_200pct")
  }

  @Test
  @Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
  fun renderFileRowWithQuickActionsOnGo360dpNormalFontUncrushed() {
    val pdf = sampleFile(31L, "Quarterly Budget 2026.pdf", "Documents/Finance/", FileKind.PDF)
    val docx = sampleFile(32L, "Field Notes.docx", "Documents/Projects/", FileKind.DOCUMENT)
    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        val t = LocalSunlight.current
        Column(
          Modifier.fillMaxWidth().background(t.paper).padding(Sun.Gutter),
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          FileRow(
            hit = SearchHit(pdf, score = 0.95, reason = MatchReason.WORDS),
            onOpen = {},
            onShare = {},
            onCopy = {},
            onToggle = {},
            onMoreOptions = {},
          )
          FileRow(
            hit = SearchHit(docx, score = 0.90, reason = MatchReason.WORDS),
            onOpen = {},
            onShare = {},
            onCopy = {},
            onToggle = {},
            listMode = true,
            onMoreOptions = {},
          )
        }
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("result-more-31").assertIsDisplayed()
    rule.onNodeWithTag("result-more-32").assertIsDisplayed()
    saveShot("result_quick_actions_go_360dp_100pct")
  }

  @Test fun optionADirectOverflowOpensFileActionSheetAndHonorsPrivacyBlurGate() {
    val pdf = sampleFile(21L, "Quarterly Budget 2026.pdf", "Documents/Finance/", FileKind.PDF, pageCount = 8)
    val privateRow = sampleFile(71L, "Private_Scan.jpg", "DCIM/Private/", FileKind.IMAGE, looksPrivate = 0.96f)
    val privateCell = sampleFile(72L, "Private_Photo.jpg", "DCIM/Private/", FileKind.IMAGE, looksPrivate = 0.96f)
    val blur = PreviewBlur(enabled = true, threshold = PrivateLook.MAIN_APP_THRESHOLD)

    var mode by mutableStateOf(ThemeMode.LIGHT)
    var sheetFile by mutableStateOf<IndexedFile?>(null)
    var openedFolders = 0
    var copiedPaths = 0
    var openedWith = 0
    var privateSheetOpens = 0

    rule.setContent {
      FindrTheme(mode = mode) {
        CompositionLocalProvider(LocalPreviewBlur provides blur) {
          val t = LocalSunlight.current
          Column(
            Modifier.fillMaxWidth().background(t.paper).padding(Sun.Gutter),
            verticalArrangement = Arrangement.spacedBy(Sun.S12),
          ) {
            FileRow(
              hit = SearchHit(pdf, score = 0.95, reason = MatchReason.WORDS),
              onOpen = {},
              onShare = {},
              onCopy = {},
              onToggle = {},
              onMoreOptions = { sheetFile = pdf },
            )
            FileRow(
              hit = SearchHit(privateRow, score = 0.85, reason = MatchReason.WORDS),
              onOpen = {},
              onShare = {},
              onCopy = {},
              onToggle = {},
              onMoreOptions = { privateSheetOpens++; sheetFile = privateRow },
            )
            Box(Modifier.width(132.dp)) {
              MediaCell(
                hit = SearchHit(privateCell, score = 0.82, reason = MatchReason.WORDS),
                onOpen = {},
                onShare = {},
                onToggle = {},
                onMoreOptions = { privateSheetOpens++; sheetFile = privateCell },
              )
            }
          }
          sheetFile?.let { f ->
            FileActionSheet(
              file = f,
              onShare = { sheetFile = null },
              onCopy = { sheetFile = null },
              onOpen = { sheetFile = null },
              onShowFolder = { sheetFile = null; openedFolders++ },
              onOpenWith = { sheetFile = null; openedWith++ },
              onCopyFilePath = { sheetFile = null; copiedPaths++ },
              onMarkSensitive = { sheetFile = null },
              onDismiss = { sheetFile = null },
            )
          }
        }
      }
    }
    rule.waitForIdle()

    // 1. Public PDF row: 1 tap on `⋮` opens FileActionSheet DIRECTLY (zero intermediate dropdown)!
    rule.onNodeWithTag("result-more-21").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("file-action-sheet").assertIsDisplayed()
    rule.onNodeWithTag("sheet-action-open-folder").assertIsDisplayed()
    rule.onNodeWithTag("sheet-action-copy-path").assertIsDisplayed()
    rule.onNodeWithTag("sheet-action-open-with").assertIsDisplayed()
    saveShot("result_quick_actions_light")

    mode = ThemeMode.DARK
    rule.waitForIdle()
    saveShot("result_quick_actions_dark")

    // Fire Open containing folder, Copy file path, and Open with… directly from FileActionSheet!
    rule.onNodeWithTag("sheet-action-open-folder").performClick()
    rule.waitForIdle()
    assertEquals(1, openedFolders)

    rule.onNodeWithTag("result-more-21").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("sheet-action-copy-path").performClick()
    rule.waitForIdle()
    assertEquals(1, copiedPaths)

    rule.onNodeWithTag("result-more-21").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("sheet-action-open-with").performClick()
    rule.waitForIdle()
    assertEquals(1, openedWith)

    // 2. HARD PRIVACY BLUR GATE on FileRow (#71): 1st tap on `⋮` reveals ONLY — sheet MUST NOT open!
    rule.onNodeWithTag("result-more-71").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("file-action-sheet").assertDoesNotExist()
    assertEquals("Blurred FileRow must NOT open FileActionSheet on first tap", 0, privateSheetOpens)

    // 2nd tap after reveal opens FileActionSheet cleanly!
    rule.onNodeWithTag("result-more-71").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("file-action-sheet").assertIsDisplayed()
    assertEquals(1, privateSheetOpens)
    rule.onNodeWithTag("sheet-action-copy-path").performClick()
    rule.waitForIdle()
    assertEquals(2, copiedPaths)

    // 3. HARD PRIVACY BLUR GATE on MediaCell (#72): 1st tap on `⋮` badge reveals ONLY!
    rule.onNodeWithTag("result-more-72").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("file-action-sheet").assertDoesNotExist()
    assertEquals("Blurred MediaCell must NOT open FileActionSheet on first tap", 1, privateSheetOpens)
  }

  @Test fun renderPublicSafeIssue1GuidePanelsInLightMode() {
    val budget = sampleFile(
      id = 101L,
      name = "Quarterly Budget 2026.pdf",
      rel = "Documents/Finance/",
      kind = FileKind.PDF,
      sizeBytes = 2_400_000L,
      pageCount = 6,
    )
    val notes = sampleFile(
      id = 102L,
      name = "Field Notes.docx",
      rel = "Documents/Projects/",
      kind = FileKind.DOCUMENT,
      sizeBytes = 420_000L,
    )
    var panel by mutableStateOf(1)
    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        val t = LocalSunlight.current
        if (panel == 1) {
          Column(
            Modifier
              .fillMaxWidth()
              .background(t.paper)
              .padding(horizontal = Sun.Gutter, vertical = Sun.S16)
              .testTag("issue1-panel1"),
            verticalArrangement = Arrangement.spacedBy(Sun.S8),
          ) {
            FileRow(
              hit = SearchHit(
                budget,
                score = 0.96,
                reason = MatchReason.WORDS,
                snippet = "Q2 \u0001budget\u0002 allocation and travel forecast",
              ),
              onOpen = {},
              onShare = {},
              onCopy = {},
              onToggle = {},
              onMoreOptions = {},
            )
            FileRow(
              hit = SearchHit(
                notes,
                score = 0.88,
                reason = MatchReason.WORDS,
                snippet = "Site visit notes and \u0001quarterly\u0002 action items",
              ),
              onOpen = {},
              onShare = {},
              onCopy = {},
              onToggle = {},
              onMoreOptions = {},
            )
          }
        } else {
          Column(
            Modifier
              .fillMaxWidth()
              .background(t.paper2)
              .padding(top = Sun.S16)
              .testTag("issue1-panel2"),
          ) {
            // Subtle sheet top cap matching ModalBottomSheet in Light mode
            Column(
              Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(t.paper)
                .border(1.dp, t.line2, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .padding(top = 12.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
            ) {
              Box(
                Modifier
                  .width(36.dp)
                  .height(4.dp)
                  .clip(RoundedCornerShape(2.dp))
                  .background(t.line),
              )
              Box(Modifier.height(12.dp))
              FileActionSheetContent(
                file = budget,
                onShare = {},
                onCopy = {},
                onOpen = {},
                onShowFolder = {},
                onOpenWith = {},
                onCopyFilePath = {},
                onMarkSensitive = {},
              )
            }
          }
        }
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("result-more-101").assertIsDisplayed()
    saveShot("issue1_panel1_results", tag = "issue1-panel1")

    panel = 2
    rule.waitForIdle()
    rule.onNodeWithTag("sheet-action-open-folder").assertIsDisplayed()
    rule.onNodeWithTag("sheet-action-copy-path").assertIsDisplayed()
    rule.onNodeWithTag("sheet-action-open-with").assertIsDisplayed()
    saveShot("issue1_panel2_sheet", tag = "issue1-panel2")
  }

  @Test fun cleanFilePreviewSheetGatesNewQuickActionsBehindPrivacyBlurReveal() {
    val privatePhoto = sampleFile(91L, "Private_ID.jpg", "DCIM/Private/", FileKind.IMAGE, looksPrivate = 0.96f)
    val blur = PreviewBlur(enabled = true, threshold = PrivateLook.MAIN_APP_THRESHOLD)
    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        CompositionLocalProvider(LocalPreviewBlur provides blur) {
          CleanFilePreviewSheet(
            file = privatePhoto,
            onOpenExternal = {},
            onShare = {},
            onDismiss = {},
          )
        }
      }
    }
    rule.waitForIdle()
    // Before reveal: ALL quick actions MUST be absent!
    rule.onNodeWithTag("clean-preview-open-folder-btn").assertDoesNotExist()
    rule.onNodeWithTag("clean-preview-copy-path-btn").assertDoesNotExist()
    rule.onNodeWithTag("clean-preview-open-with-btn").assertDoesNotExist()

    // Tap reveal -> ALL quick actions appear cleanly!
    rule.onNodeWithTag("clean-preview-reveal-btn").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("clean-preview-open-folder-btn").assertIsDisplayed()
    rule.onNodeWithTag("clean-preview-copy-path-btn").assertIsDisplayed()
    rule.onNodeWithTag("clean-preview-open-with-btn").assertIsDisplayed()
  }
}
