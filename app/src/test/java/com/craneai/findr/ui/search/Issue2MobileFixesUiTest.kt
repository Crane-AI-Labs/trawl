package com.craneai.findr.ui.search

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.settings.ScopeAddActionsRow
import com.craneai.findr.ui.theme.FindrTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * End-to-end Compose Robolectric UI verification for Issue #2 mobile fixes (`v1.4.1`):
 *  1. `ScopeAddActionsRow` stacks cleanly at 360 dp phone width with zero text clipping & shows Add errors inline.
 *  2. `EditRecognizedTextDialog` loads, edits, and saves Cyrillic/multilingual recognized text locally.
 *  3. `FileActionSheetContent` exposes Edit text, Move, and Delete actions cleanly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Issue2MobileFixesUiTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private val sampleAudio = IndexedFile(
    id = 42L,
    uri = "content://media/9016-4ef8/file/42",
    relativePath = "пробная/",
    name = "Голос_звонок.m4a",
    kind = FileKind.AUDIO,
    mimeType = "audio/mp4",
    sizeBytes = 120_000L,
    modifiedMillis = 1_700_000_000_000L,
  )

  @Test
  fun scopeAddActionsRowStacksFullWidthOn360dpPhoneAndShowsInlineError() {
    var addFolderClicks = 0
    var addFilesClicks = 0
    rule.setContent {
      FindrTheme {
        Box(Modifier.width(360.dp)) {
          ScopeAddActionsRow(
            onAddFolder = { addFolderClicks++ },
            onAddFiles = { addFilesClicks++ },
            error = "Inline SD card hint",
          )
        }
      }
    }
    val folderNode = rule.onNodeWithTag("scope-add-folder-btn").assertIsDisplayed()
    val filesNode = rule.onNodeWithTag("scope-add-files-btn").assertIsDisplayed()
    rule.onNodeWithTag("scope-add-files-error").assertIsDisplayed()

    // Stacked vertically at 360 dp -> files button sits strictly below folder button (no side-by-side ellipsis!)
    val folderBounds = folderNode.fetchSemanticsNode().boundsInRoot
    val filesBounds = filesNode.fetchSemanticsNode().boundsInRoot
    assertTrue("Expected stacked layout at 360 dp: folder=$folderBounds files=$filesBounds", filesBounds.top >= folderBounds.bottom - 1f)

    folderNode.performClick()
    filesNode.performClick()
    assertEquals(1, addFolderClicks)
    assertEquals(1, addFilesClicks)
  }

  @Test
  fun editRecognizedTextDialogLoadsAndSavesCyrillicText() {
    var savedText: String? = null
    rule.setContent {
      FindrTheme {
        EditRecognizedTextDialog(
          file = sampleAudio,
          loadText = { "Старая запись" },
          onSave = { savedText = it },
          onDismiss = {},
        )
      }
    }
    rule.waitForIdle()
    rule.onNodeWithTag("edit-recognized-text-dialog").assertIsDisplayed()
    rule.onNodeWithText("Старая запись").assertIsDisplayed()

    rule.onNodeWithTag("edit-recognized-text-field").performTextClearance()
    rule.onNodeWithTag("edit-recognized-text-field").performTextInput("Приём у врача, самолёт")
    rule.onNodeWithTag("edit-recognized-text-save-btn").performClick()
    rule.waitForIdle()

    assertEquals("Приём у врача, самолёт", savedText)
  }

  @Test
  fun fileActionSheetExposesEditTextMoveAndDeleteActions() {
    var edited = 0
    var moved = 0
    var trashed = 0
    rule.setContent {
      FindrTheme {
        FileActionSheetContent(
          file = sampleAudio,
          onShare = {},
          onCopy = {},
          onOpen = {},
          onShowFolder = {},
          onMarkSensitive = {},
          onEditText = { edited++ },
          onMove = { moved++ },
          onTrash = { trashed++ },
        )
      }
    }
    rule.onNodeWithTag("sheet-action-edit-text").assertIsDisplayed().performClick()
    rule.onNodeWithTag("sheet-action-move").assertIsDisplayed().performClick()
    rule.onNodeWithTag("sheet-action-trash").assertIsDisplayed().performClick()

    assertEquals(1, edited)
    assertEquals(1, moved)
    assertEquals(1, trashed)
  }
}
