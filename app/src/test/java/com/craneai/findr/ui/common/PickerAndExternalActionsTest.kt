package com.craneai.findr.ui.common

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.PrivateLook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PickerAndExternalActionsTest {

  @Before fun resetGate() {
    LaunchGate.shared.reset()
  }

  private fun sampleFile(
    id: Long = 1L,
    uri: String = "content://media/external/file/101",
    rel: String = "Documents/Invoices/",
    name: String = "Q4_Report.pdf",
    kind: FileKind = FileKind.PDF,
    mime: String? = "application/pdf",
    looksPrivate: Float? = null,
  ) = IndexedFile(
    id = id,
    uri = uri,
    relativePath = rel,
    name = name,
    kind = kind,
    mimeType = mime,
    sizeBytes = 240_000L,
    modifiedMillis = 1_760_000_000_000L,
    looksPrivate = looksPrivate,
  )

  @Test fun externalStorageDocIdParserHandlesRootNestedRawAndRejectsTraversal() {
    assertEquals("Download", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("primary:Download/Q4.xlsx"))
    assertEquals("Download/Invoices", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("primary:Download/Invoices/Q4.xlsx"))
    assertEquals("Documents", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("primary:Documents/Budget.csv"))
    assertEquals("Documents", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("home:Budget.pdf"))
    assertEquals("Documents/Invoices", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("home:Invoices/Q4.xlsx"))
    assertEquals("Documents/Work", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("raw:/storage/emulated/0/Documents/Work/a.pdf"))
    assertEquals("Download", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("raw:/storage/emulated/0/Download/sheet.xlsx"))

    // Removable SD card volumes (including Russian/Cyrillic folder names, Issue #2)
    assertEquals("Download", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("1234-ABCD:Download/file.pdf"))
    assertEquals("пробная", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("9016-4EF8:пробная/Голос.m4a"))
    assertEquals("Документы/Книги", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("9016-4EF8:Документы/Книги/текст.pdf"))
    assertEquals("пробная", FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("raw:/storage/9016-4EF8/пробная/ыы.txt"))

    // Root file with no parent folder, virtual prefixes, private app paths, and traversal segments MUST be rejected!
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("primary:root_only.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("9016-4EF8:root_only.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("primary:"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("9016-4EF8:"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("home:"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("home:../Secret/a.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("home:Invoices/../Secret/a.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("document:12345/file.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("primary:Download/../Secret/a.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("9016-4EF8:пробная/../Secret/a.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("primary:../a.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("primary:Download/./a.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("raw:/storage/emulated/0/Documents/../Secret/a.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("raw:/storage/9016-4EF8/пробная/../Secret/a.pdf"))
    assertNull(FileDocumentFolderResolver.relativeParentFromExternalStorageDocId("raw:/data/user/0/com.craneai.findr/files/a.pdf"))
  }

  @Test fun fileDocumentUriResolverHandlesExternalDownloadsMediaCloudAndDeduplication() {
    val app = RuntimeEnvironment.getApplication()
    val fakeMediaProvider = object : ContentProvider() {
      override fun onCreate() = true
      override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor {
        @Suppress("DEPRECATION")
        val cursor = MatrixCursor(arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATA))
        when (sa?.firstOrNull()) {
          "701" -> cursor.addRow(arrayOf("Download/Taxes/", "/storage/emulated/0/Download/Taxes/2025.pdf"))
          "702" -> cursor.addRow(arrayOf(null, "/storage/emulated/0/Download/Receipts/bill.pdf"))
          "801" -> cursor.addRow(arrayOf("Documents/Work/", null))
          "802" -> cursor.addRow(arrayOf("DCIM/Camera/", null))
          "803" -> cursor.addRow(arrayOf("Movies/Trips/", null))
          "804" -> cursor.addRow(arrayOf("Music/Voice/", null))
        }
        return cursor
      }
      override fun getType(u: Uri): String? = null
      override fun insert(u: Uri, v: ContentValues?): Uri? = null
      override fun delete(u: Uri, s: String?, sa: Array<out String>?): Int = 0
      override fun update(u: Uri, v: ContentValues?, s: String?, sa: Array<out String>?): Int = 0
    }
    fakeMediaProvider.attachInfo(app, ProviderInfo().apply { authority = "media"; packageName = app.packageName })
    ShadowContentResolver.registerProviderInternal("media", fakeMediaProvider)

    val extRootDownload = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/Q4.xlsx")
    val extNestedDocs = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents/Work/a.pdf")
    val extRaw = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "raw:/storage/emulated/0/Download/Budget.csv")
    val dlMsf = DocumentsContract.buildDocumentUri("com.android.providers.downloads.documents", "msf:701")
    val dlNumeric = DocumentsContract.buildDocumentUri("com.android.providers.downloads.documents", "702")
    val mediaDoc = DocumentsContract.buildDocumentUri("com.android.providers.media.documents", "document:801")
    val mediaImg = DocumentsContract.buildDocumentUri("com.android.providers.media.documents", "image:802")
    val mediaVid = DocumentsContract.buildDocumentUri("com.android.providers.media.documents", "video:803")
    val mediaAud = DocumentsContract.buildDocumentUri("com.android.providers.media.documents", "audio:804")
    val cloudUri = "content://com.google.android.apps.docs.storage/document/acc%3D1%3Bdoc%3D99".toUri()
    val traversalUri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/../Secret/a.pdf")

    assertEquals("Download", relativeParentFolderFromFileDocumentUri(app, extRootDownload))
    assertEquals("Documents/Work", relativeParentFolderFromFileDocumentUri(app, extNestedDocs))
    assertEquals("Download", relativeParentFolderFromFileDocumentUri(app, extRaw))
    assertEquals("Download/Taxes", relativeParentFolderFromFileDocumentUri(app, dlMsf))
    assertEquals("Download/Receipts", relativeParentFolderFromFileDocumentUri(app, dlNumeric))
    assertEquals("Documents/Work", relativeParentFolderFromFileDocumentUri(app, mediaDoc))
    assertEquals("DCIM/Camera", relativeParentFolderFromFileDocumentUri(app, mediaImg))
    assertEquals("Movies/Trips", relativeParentFolderFromFileDocumentUri(app, mediaVid))
    assertEquals("Music/Voice", relativeParentFolderFromFileDocumentUri(app, mediaAud))
    assertNull("Cloud-only provider must return null cleanly", relativeParentFolderFromFileDocumentUri(app, cloudUri))
    assertNull("Path traversal URI must be rejected", relativeParentFolderFromFileDocumentUri(app, traversalUri))

    // Deduplicates folders and counts unsupported URIs accurately!
    val batch = FileDocumentFolderResolver.resolveParentFoldersFromPickedFiles(
      app,
      listOf(extRootDownload, extRaw, extNestedDocs, mediaDoc, cloudUri, traversalUri),
    )
    assertEquals(listOf("Download", "Documents/Work"), batch.folders)
    assertEquals(2, batch.skippedCount)
  }

  @Test fun openContainingFolderUsesMimeTypeDirAndFallsBackToResourceFolderChooser() {
    val app = RuntimeEnvironment.getApplication()
    val file = sampleFile(rel = "Documents/Invoices/", name = "Q4_Report.pdf")

    // 1. Primary intent shape
    val primary = ExternalFileActions.buildOpenContainingFolderIntent(file)
    assertEquals(Intent.ACTION_VIEW, primary.action)
    assertEquals(DocumentsContract.Document.MIME_TYPE_DIR, primary.type)
    assertEquals(
      DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents/Invoices"),
      primary.data,
    )
    assertTrue((primary.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

    // 2. Fallback when primary throws ActivityNotFoundException -> direct ACTION_VIEW with resource/folder!
    // (Not wrapped in ACTION_CHOOSER so 0 file managers genuinely throws ActivityNotFoundException -> NO_APP.)
    val started = mutableListOf<Intent>()
    val fallbackCtx = object : ContextWrapper(app) {
      override fun startActivity(intent: Intent) {
        started += intent
        if (started.size == 1) throw ActivityNotFoundException("no MIME_TYPE_DIR handler")
      }
    }
    assertEquals(OpenResult.OPENED, ExternalFileActions.openContainingFolder(fallbackCtx, file))
    assertEquals(2, started.size)
    assertEquals(Intent.ACTION_VIEW, started[1].action)
    assertEquals(ExternalFileActions.FALLBACK_FOLDER_MIME, started[1].type)
    assertTrue((started[1].flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

    // 3. When BOTH throw ActivityNotFoundException -> returns OpenResult.NO_APP cleanly!
    LaunchGate.shared.reset()
    val noAppCtx = object : ContextWrapper(app) {
      override fun startActivity(intent: Intent) {
        throw ActivityNotFoundException("no file manager installed")
      }
    }
    assertEquals(OpenResult.NO_APP, ExternalFileActions.openContainingFolder(noAppCtx, file))
  }

  @Test fun copyFilePathWritesCleanPlainTextPathToClipboardAndRejectsSample() {
    val app = RuntimeEnvironment.getApplication()
    val file = sampleFile(rel = "Documents/Invoices/", name = "Q4_Report.pdf")

    assertEquals(OpenResult.COPIED, ExternalFileActions.copyFilePath(app, file))
    val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val text = cm.primaryClip?.getItemAt(0)?.text?.toString()
    assertNotNull(text)
    assertTrue("Clipboard path should end with Documents/Invoices/Q4_Report.pdf (got $text)", text!!.endsWith("Documents/Invoices/Q4_Report.pdf"))

    val sample = sampleFile(uri = "fake://1/Q4_Report.pdf")
    assertEquals(OpenResult.SAMPLE, ExternalFileActions.copyFilePath(app, sample))
  }

  @Test fun openWithAlwaysLaunchesChooserWithReadGrantAndMimeType() {
    val app = RuntimeEnvironment.getApplication()
    val file = sampleFile(uri = "content://media/external/file/42", mime = "application/pdf")
    val started = mutableListOf<Intent>()
    val recordingCtx = object : ContextWrapper(app) {
      override fun startActivity(intent: Intent) {
        started += intent
      }
    }

    assertEquals(OpenResult.OPENED, ExternalFileActions.openWith(recordingCtx, file))
    assertEquals(1, started.size)
    val chooser = started.single()
    assertEquals(Intent.ACTION_CHOOSER, chooser.action)
    assertTrue((chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
    @Suppress("DEPRECATION")
    val inner = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
    assertNotNull(inner)
    assertEquals(Intent.ACTION_VIEW, inner!!.action)
    assertEquals("application/pdf", inner.type)
    assertEquals("content://media/external/file/42".toUri(), inner.data)
    assertTrue((inner.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
  }

  @Test fun privacyBlurGateBlocksAllThreeActionsUntilFileIsRevealed() {
    val privatePhoto = sampleFile(
      id = 77L,
      uri = "content://media/external/images/media/77",
      rel = "DCIM/Private/",
      name = "Private_ID.jpg",
      kind = FileKind.IMAGE,
      mime = "image/jpeg",
      looksPrivate = 0.96f,
    )
    val blur = PreviewBlur(enabled = true, threshold = PrivateLook.MAIN_APP_THRESHOLD)
    assertTrue("Private photo must initially be hidden by blur", blur.hides(privatePhoto))

    var executions = 0
    // First attempt -> MUST NOT execute action; MUST reveal instead!
    val allowedFirst = ExternalFileActions.guardPrivacyBlur(blur, privatePhoto) { executions++ }
    assertFalse("Blurred file must block action on first tap", allowedFirst)
    assertEquals("Action must NOT run while file is blurred", 0, executions)
    assertFalse("guardPrivacyBlur must reveal file so subsequent tap succeeds", blur.hides(privatePhoto))

    // Second attempt after reveal -> executes cleanly!
    val allowedSecond = ExternalFileActions.guardPrivacyBlur(blur, privatePhoto) { executions++ }
    assertTrue("Revealed file must allow action", allowedSecond)
    assertEquals(1, executions)
  }

  @Test fun indexViewModelAddFoldersBatchesIntoSingleSettingsUpdate() {
    val settingsFlow = kotlinx.coroutines.flow.MutableStateFlow(com.craneai.findr.core.FindrSettings())
    var updateCalls = 0
    val stubEngine = object : com.craneai.findr.core.SearchEngine {
      override val status = kotlinx.coroutines.flow.MutableStateFlow(com.craneai.findr.core.IndexStatus())
      override val settings = settingsFlow
      override val sensitiveRevealed = kotlinx.coroutines.flow.MutableStateFlow(false)
      override suspend fun search(query: String, filter: com.craneai.findr.core.KindFilter, limit: Int, view: com.craneai.findr.core.ResultView) =
        com.craneai.findr.core.SearchResults(query, emptyList(), 0, 0, false)
      override suspend fun recent(filter: com.craneai.findr.core.KindFilter, limit: Int, view: com.craneai.findr.core.ResultView) = emptyList<IndexedFile>()
      override fun startIndexing() {}
      override fun pauseIndexing() {}
      override fun resumeIndexing() {}
      override suspend fun deleteIndex() = com.craneai.findr.core.Forgotten(0, 0, 0)
      override suspend fun updateSettings(transform: (com.craneai.findr.core.FindrSettings) -> com.craneai.findr.core.FindrSettings) {
        updateCalls++
        settingsFlow.value = transform(settingsFlow.value)
      }
    }
    val vm = com.craneai.findr.ui.index.IndexViewModel(stubEngine)
    vm.addFolders(listOf("Download", "Documents/Work", "Download/Taxes"))
    repeat(10) {
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      Thread.sleep(10)
    }
    assertEquals("addFolders must issue exactly 1 atomic updateSettings call, not N", 1, updateCalls)
    assertEquals(setOf("Download", "Documents/Work", "Download/Taxes"), settingsFlow.value.includedFolders)
  }
}
