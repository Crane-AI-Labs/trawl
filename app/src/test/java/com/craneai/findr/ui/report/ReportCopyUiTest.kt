package com.craneai.findr.ui.report

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.craneai.findr.diag.BuiltReport
import com.craneai.findr.ui.theme.FindrTheme
import com.craneai.findr.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReportCopyUiTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  @Test fun reportDialogCopyButtonWritesFullReportToClipboardAndShowsConfirmation() {
    val reportText = "Trawl Problem Report\nApp: 1.3.0 (14)\nStack: Sample diagnostic payload"
    val fakeReport = BuiltReport(
      text = reportText,
      summary = "Trawl 1.3.0 diagnostic",
      subject = "Trawl problem report",
      events = 1,
    )

    rule.setContent {
      FindrTheme(mode = ThemeMode.LIGHT) {
        ReportDialog(
          note = null,
          onDismiss = {},
          onSent = {},
          initialReport = fakeReport,
        )
      }
    }
    rule.waitForIdle()

    rule.onNodeWithTag("report-copy-btn").assertIsDisplayed().performClick()
    rule.waitForIdle()

    rule.onNodeWithTag("report-copied-msg").assertIsDisplayed()
    val app = RuntimeEnvironment.getApplication()
    val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    assertEquals(reportText, cm.primaryClip?.getItemAt(0)?.text?.toString())
  }
}
