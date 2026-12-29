package trawl.desktop.shell

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import trawl.desktop.AppController
import trawl.desktop.Platform
import trawl.desktop.SearchApi

class QuickPanelCompletenessTest {
  private fun waitFor(what: String, timeoutMs: Long = 20_000L, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
      if (cond()) return
      Thread.sleep(40)
    }
    throw AssertionError("Timed out waiting for: $what")
  }

  private fun hit(id: Long, kind: FileKind, name: String) = QuickHit(
    IndexedFile(id, "file:///$name", name, name, kind, null, 100L, 1_000L),
    snippet = null,
  )

  @Test fun controllerQuickSearchReturnsAllMatchingItemsWithoutArbitrary30Cap() = runBlocking {
    val data = Files.createTempDirectory("trawl-quick-all-data").toFile()
    val docs = Files.createTempDirectory("trawl-quick-all-docs").toFile()
    val totalFiles = 45
    for (i in 1..totalFiles) {
      File(docs, "quarterly-budget-%02d.txt".format(i)).writeText("quarterly budget allocation item $i")
    }
    val c = AppController(
      dataDir = data,
      userFolders = Platform.UserFolders(data, data, data),
      logSink = {},
    )
    try {
      c.readOnBattery()
      c.addFolder(docs)
      waitFor("all $totalFiles files indexed") { c.service.recent(KindFilter.ALL, 100).size >= totalFiles }

      val quick = ControllerQuickSearch(c)
      val hits = quick.search("quarterly").first { it.size >= totalFiles }
      assertEquals(totalFiles, hits.size, "Quick Panel must return ALL $totalFiles matching items without 30-item truncation")
      assertTrue(SearchApi.LIMIT >= 1000, "SearchApi.LIMIT must stay >= 1000")

      // QuickPanelState exposes all 45 hits and navigates all the way to the last hit
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        val fakeApi = object : QuickSearchApi {
          override fun search(query: String): Flow<List<QuickHit>> = flowOf(hits)
          override fun open(file: IndexedFile) {}
          override fun showInFolder(file: IndexedFile) {}
        }
        val state = QuickPanelState(fakeApi, scope, onClose = {}, debounceMs = 0L)
        state.setQuery("quarterly")
        waitFor("QuickPanelState receives all $totalFiles hits") { state.hits.value.size == totalFiles }
        assertEquals(totalFiles, state.hits.value.size)
        state.onKey(QuickKey.LAST)
        assertEquals(totalFiles - 1, state.selected.value)
      } finally {
        scope.cancel()
      }
    } finally {
      c.close()
      data.deleteRecursively()
      docs.deleteRecursively()
    }
  }

  @Test fun quickPanelPrioritizesImagesAndDocumentsBeforeVideosAndAudioUnlessMediaQuery() {
    val hits = listOf(
      hit(1, FileKind.VIDEO, "clip.mp4"),
      hit(2, FileKind.AUDIO, "memo.m4a"),
      hit(3, FileKind.IMAGE, "receipt.jpg"),
      hit(4, FileKind.DOCUMENT, "memo.md"),
      hit(5, FileKind.SCREENSHOT, "screen.png"),
      hit(6, FileKind.PDF, "contract.pdf"),
    )

    // General query: Images & Documents appear first (preserving relative relevance), Videos & Audio follow
    val general = ControllerQuickSearch.prioritizeHits(hits, "kampala")
    assertEquals(listOf(3L, 4L, 5L, 6L, 1L, 2L), general.map { it.file.id })

    // Media-specific queries keep top video/audio match first
    val videoQuery = ControllerQuickSearch.prioritizeHits(hits, "clip video")
    assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), videoQuery.map { it.file.id })

    val audioQuery = ControllerQuickSearch.prioritizeHits(hits, "voice recording")
    assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), audioQuery.map { it.file.id })
  }

  @Test fun quickPanelSupportsInlineTypeAndExtFiltersStandaloneAndWithWords() = runBlocking {
    val data = Files.createTempDirectory("trawl-quick-inline-data").toFile()
    val root = Files.createTempDirectory("trawl-quick-inline-files").toFile()
    val now = 1_790_000_000_000L
    val photo = File(root, "sunset-beach.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    val shot = File(root, "CleanShot 2026-11-28.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    val pdf = File(root, "beach-invoice.pdf").apply { writeText("beach invoice pdf") }
    val txt = File(root, "beach-notes.txt").apply { writeText("beach notes txt") }
    val vid = File(root, "beach-clip.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    val seedStore = com.craneai.findr.index.IndexStore.open(File(data, "index"), log = {})
    try {
      fun seed(f: File, kind: FileKind, mtime: Long, text: String? = null) {
        val p = f.toPath().toAbsolutePath().normalize()
        val rec = com.craneai.findr.index.CrawlRecord(
          volume = trawl.desktop.Crawler.VOLUME,
          mediaStoreId = trawl.desktop.Crawler.idOf(p),
          uri = p.toUri().toString(),
          relativePath = "",
          name = f.name,
          kind = kind,
          mimeType = null,
          sizeBytes = f.length(),
          modifiedMillis = mtime,
          dateMillis = mtime,
        )
        seedStore.upsertFromCrawl(listOf(rec))
        var id = -1L
        seedStore.read { db -> db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", trawl.desktop.Crawler.VOLUME, rec.uri) { id = it.getLong(0) } }
        if (text != null) {
          seedStore.saveSegments(
            id,
            listOf(com.craneai.findr.index.Segment(com.craneai.findr.index.SegmentKind.CHUNK, com.craneai.findr.index.Modality.TEXT, text = text)),
            com.craneai.findr.index.FileState.UNDERSTOOD,
          )
        }
      }
      seed(photo, FileKind.IMAGE, now - 1_000L, "sunset beach ocean")
      seed(shot, FileKind.IMAGE, now - 2_000L, "beach wifi screenshot")
      seed(pdf, FileKind.PDF, now - 3_000L, "beach invoice contract")
      seed(txt, FileKind.DOCUMENT, now - 4_000L, "beach invoice notes")
      seed(vid, FileKind.VIDEO, now - 5_000L, "beach wave video")
    } finally {
      seedStore.close()
    }

    trawl.desktop.SettingsStore(data).save(trawl.desktop.Settings(onboarded = true, folders = listOf(root.absolutePath), indexPaused = true))
    val c = AppController(dataDir = data, userFolders = Platform.UserFolders(data, data, data), logSink = {})
    try {
      waitFor("index opened") { c.searchApi.recent(KindFilter.ALL).files.size == 5 }
      val quick = ControllerQuickSearch(c, meaningDelayMs = 0L)

      // Standalone `type:photo` returns ONLY photos + screenshots (zero docs/PDFs/videos)
      val photosOnly = quick.search("type:photo").first()
      assertEquals(setOf("sunset-beach.jpg", "CleanShot 2026-11-28.png"), photosOnly.map { it.file.name }.toSet())

      // Standalone `type:video` returns ONLY videos
      val videosOnly = quick.search("type:video").first()
      assertEquals(listOf("beach-clip.mp4"), videosOnly.map { it.file.name })

      // Standalone `type:screenshot` returns ONLY screenshots via cross-OS heuristic
      val shotsOnly = quick.search("type:screenshot").first()
      assertEquals(listOf("CleanShot 2026-11-28.png"), shotsOnly.map { it.file.name })

      // Standalone `ext:pdf` returns ONLY PDFs
      val pdfsOnly = quick.search("ext:pdf").first()
      assertEquals(listOf("beach-invoice.pdf"), pdfsOnly.map { it.file.name })

      // Query words + inline filter (`beach type:photo`, `beach ext:pdf`, `beach type:video`)
      val beachPhotos = quick.search("beach type:photo").first()
      assertTrue(beachPhotos.isNotEmpty() && beachPhotos.all { it.file.kind == FileKind.IMAGE || it.file.kind == FileKind.SCREENSHOT })
      val beachPdfs = quick.search("beach ext:pdf").first()
      assertEquals(listOf("beach-invoice.pdf"), beachPdfs.map { it.file.name })
      val beachVideos = quick.search("beach type:video").first()
      assertEquals(listOf("beach-clip.mp4"), beachVideos.map { it.file.name })

      // Inline filter pill label formatting
      trawl.desktop.Strings.use(java.util.Locale.ENGLISH)
      assertEquals("Photos", trawl.desktop.ui.quick.quickInlineFilterLabel(trawl.desktop.InlineQueryFilters.parse("type:photo")))
      assertEquals("Screenshot", trawl.desktop.ui.quick.quickInlineFilterLabel(trawl.desktop.InlineQueryFilters.parse("type:screenshot")))
      assertEquals("Documents · .pdf", trawl.desktop.ui.quick.quickInlineFilterLabel(trawl.desktop.InlineQueryFilters.parse("type:doc ext:pdf invoice")))
      assertEquals(".mp4", trawl.desktop.ui.quick.quickInlineFilterLabel(trawl.desktop.InlineQueryFilters.parse("ext:mp4")))
      assertEquals(null, trawl.desktop.ui.quick.quickInlineFilterLabel(trawl.desktop.InlineQueryFilters.parse("plain query")))
    } finally {
      c.close()
      data.deleteRecursively()
      root.deleteRecursively()
    }
  }

  @Test fun stage2UpgradeNeverJumpsBackToDocumentPileAndLocksCursorOnceUserPressesDown() = runBlocking {
    val docA = hit(10, FileKind.PDF, "doc-a.pdf")
    val docB = hit(11, FileKind.DOCUMENT, "doc-b.txt")
    val photo1 = hit(20, FileKind.IMAGE, "photo-1.jpg")
    val photo2 = hit(21, FileKind.IMAGE, "photo-2.jpg")

    // Scenario A: User has NOT pressed Down when Stage 2 upgrades top results to photos ->
    // selection MUST stay at index 0 (photo1, NEVER following unchosen Stage-1 docA down to index 2!),
    // and pressing Down MUST walk visual order strictly 0 -> 1 -> 2 -> 3!
    run {
      val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
      val api = object : QuickSearchApi {
        override fun search(query: String): Flow<List<QuickHit>> = kotlinx.coroutines.flow.flow {
          if (query.isBlank()) { emit(emptyList()); return@flow }
          emit(listOf(docA, docB))
          gate.await()
          emit(listOf(photo1, photo2, docA, docB))
        }
        override fun open(file: IndexedFile) {}
        override fun showInFolder(file: IndexedFile) {}
      }
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 10L, onOpenFullSearch = {})
      try {
        st.setQuery("beach")
        waitFor("stage 1") { st.answered.value == "beach" && st.hits.value.size == 2 }
        assertEquals(0, st.selected.value)
        gate.complete(Unit)
        waitFor("stage 2") { st.hits.value.size == 4 }
        assertEquals(listOf(20L, 21L, 10L, 11L), st.hits.value.map { it.file.id })
        assertEquals(0, st.selected.value, "Unselected user must stay at index 0 (photo-1), NEVER jump down to doc-a!")
        assertEquals("photo-1.jpg", st.current?.file?.name)

        // Pressing Down walks visual order strictly: photo1 (0) -> photo2 (1) -> docA (2) -> docB (3)
        st.onKey(QuickKey.DOWN); assertEquals(0, st.selected.value); assertEquals("photo-1.jpg", st.current?.file?.name)
        st.onKey(QuickKey.DOWN); assertEquals(1, st.selected.value); assertEquals("photo-2.jpg", st.current?.file?.name)
        st.onKey(QuickKey.DOWN); assertEquals(2, st.selected.value); assertEquals("doc-a.pdf", st.current?.file?.name)
        st.onKey(QuickKey.DOWN); assertEquals(3, st.selected.value); assertEquals("doc-b.txt", st.current?.file?.name)
      } finally {
        scope.cancel()
      }
    }

    // Scenario B: User ALREADY pressed Down during Stage 1 -> Stage 2 arrives with photos ->
    // user's selected file stays anchored at its exact index (zero jump!), newly arrived photos append calmly below,
    // and pressing Down advances strictly to visual index i + 1!
    run {
      val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
      val api = object : QuickSearchApi {
        override fun search(query: String): Flow<List<QuickHit>> = kotlinx.coroutines.flow.flow {
          if (query.isBlank()) { emit(emptyList()); return@flow }
          emit(listOf(docA, docB))
          gate.await()
          emit(listOf(photo1, photo2, docA, docB))
        }
        override fun open(file: IndexedFile) {}
        override fun showInFolder(file: IndexedFile) {}
      }
      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      val st = QuickPanelState(api, scope, onClose = {}, debounceMs = 10L, onOpenFullSearch = {})
      try {
        st.setQuery("beach")
        waitFor("stage 1") { st.answered.value == "beach" && st.hits.value.size == 2 }
        st.onKey(QuickKey.DOWN) // selects row 0 (docA)
        assertEquals(0, st.selected.value)
        assertEquals("doc-a.pdf", st.current?.file?.name)
        gate.complete(Unit)
        waitFor("stage 2 merged") { st.hits.value.size == 4 }
        assertEquals(0, st.selected.value, "Selected row must stay anchored at exact index 0 when Stage 2 arrives")
        assertEquals("doc-a.pdf", st.current?.file?.name, "Selected file ID must remain anchored across Stage 2")
        assertEquals(listOf(10L, 20L, 21L, 11L), st.hits.value.map { it.file.id })
        // Pressing Down moves strictly to visual index 1 (photo-1), never jumping backwards
        st.onKey(QuickKey.DOWN)
        assertEquals(1, st.selected.value)
        assertEquals("photo-1.jpg", st.current?.file?.name)
      } finally {
        scope.cancel()
      }
    }

    // Scenario C: Exact filename matches (`Compute Card.jpeg`, `card_9_large1a5a.jpeg`) stay ahead of
    // semantic-only scans (`Scan 1.jpeg`, `Scan 2.jpeg`) on Stage 2!
    val scan1 = hit(101, FileKind.IMAGE, "Scan 1.jpeg")
    val scan2 = hit(102, FileKind.IMAGE, "Scan 2.jpeg")
    val computeCard = hit(103, FileKind.IMAGE, "Compute Card.jpeg")
    val card9 = hit(104, FileKind.IMAGE, "card_9_large1a5a.jpeg")
    val promoted = ControllerQuickSearch.promoteExactFilenameMatches(
      listOf(scan1, scan2, computeCard, card9),
      "card",
    )
    assertEquals(
      listOf("Compute Card.jpeg", "card_9_large1a5a.jpeg", "Scan 1.jpeg", "Scan 2.jpeg"),
      promoted.map { it.file.name },
      "Exact filename matches for 'card' must stay ahead of semantic-only scans on Stage 2",
    )
  }

  @Test fun quickPanelFindsNationalIdAndTypePhotoNationalIdCleanly() = runBlocking {
    val data = Files.createTempDirectory("trawl-quick-natid-data").toFile()
    val root = Files.createTempDirectory("trawl-quick-natid-files").toFile()
    val now = 1_790_000_000_000L
    val idPhoto = File(root, "National ID Front.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    val idOcrPhoto = File(root, "IMG_20260410.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    val idDoc = File(root, "national_id_copy.pdf").apply { writeText("Republic of Uganda National ID card") }
    val idVideo = File(root, "id_intro.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    val otherPhoto = File(root, "holiday.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    val seedStore = com.craneai.findr.index.IndexStore.open(File(data, "index"), log = {})
    try {
      fun seed(f: File, kind: FileKind, mtime: Long, ocrOrBody: String? = null, segKind: com.craneai.findr.index.SegmentKind = com.craneai.findr.index.SegmentKind.CHUNK) {
        val p = f.toPath().toAbsolutePath().normalize()
        val rec = com.craneai.findr.index.CrawlRecord(
          volume = trawl.desktop.Crawler.VOLUME,
          mediaStoreId = trawl.desktop.Crawler.idOf(p),
          uri = p.toUri().toString(),
          relativePath = "",
          name = f.name,
          kind = kind,
          mimeType = null,
          sizeBytes = f.length(),
          modifiedMillis = mtime,
          dateMillis = mtime,
        )
        seedStore.upsertFromCrawl(listOf(rec))
        var id = -1L
        seedStore.read { db -> db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", trawl.desktop.Crawler.VOLUME, rec.uri) { id = it.getLong(0) } }
        if (ocrOrBody != null) {
          seedStore.saveSegments(
            id,
            listOf(com.craneai.findr.index.Segment(segKind, com.craneai.findr.index.Modality.NONE, text = ocrOrBody)),
            com.craneai.findr.index.FileState.UNDERSTOOD,
          )
        }
      }
      seed(idPhoto, FileKind.IMAGE, now - 1_000L, "REPUBLIC OF UGANDA NATIONAL ID CARD", com.craneai.findr.index.SegmentKind.OCR)
      seed(idOcrPhoto, FileKind.IMAGE, now - 2_000L, "National Identification Number ID 901234", com.craneai.findr.index.SegmentKind.OCR)
      seed(idDoc, FileKind.PDF, now - 3_000L, "Scanned copy of National ID for bank KYC")
      seed(idVideo, FileKind.VIDEO, now - 4_000L, "national id registration walkthrough", com.craneai.findr.index.SegmentKind.TRANSCRIPT)
      seed(otherPhoto, FileKind.IMAGE, now - 5_000L, "mountain sunrise")
    } finally {
      seedStore.close()
    }

    trawl.desktop.SettingsStore(data).save(trawl.desktop.Settings(onboarded = true, folders = listOf(root.absolutePath), indexPaused = true))
    val c = AppController(dataDir = data, userFolders = Platform.UserFolders(data, data, data), logSink = {})
    try {
      waitFor("index opened") { c.searchApi.recent(KindFilter.ALL).files.size == 5 }
      val quick = ControllerQuickSearch(c, meaningDelayMs = 0L)

      // 1. Multi-word query with uppercase 2-letter token ("national ID"): exact-filename photo & PDF surface ahead of video!
      val natHits = quick.search("national ID").first()
      assertTrue(natHits.isNotEmpty(), "'national ID' must return hits in Quick Search")
      assertTrue(
        natHits.take(2).any { it.file.name == "National ID Front.jpg" },
        "Exact-filename 'National ID Front.jpg' must rank in top 2 for 'national ID', got ${natHits.map { it.file.name }}",
      )
      assertTrue(
        natHits.any { it.file.name == "national_id_copy.pdf" },
        "'national_id_copy.pdf' must match 'national ID', got ${natHits.map { it.file.name }}",
      )

      // 2. Standalone `type:photo`: returns ONLY photos (never PDF or video)
      val photoHits = quick.search("type:photo").first()
      assertEquals(setOf("National ID Front.jpg", "IMG_20260410.jpg", "holiday.jpg"), photoHits.map { it.file.name }.toSet())

      // 3. Combined `type:photo national ID`: returns matching photos ONLY, with exact filename first
      val filteredNatHits = quick.search("type:photo national ID").first()
      assertTrue(filteredNatHits.isNotEmpty(), "'type:photo national ID' must return matching photos")
      assertTrue(filteredNatHits.all { it.file.kind == FileKind.IMAGE || it.file.kind == FileKind.SCREENSHOT })
      assertEquals("National ID Front.jpg", filteredNatHits.first().file.name)
    } finally {
      c.close()
      data.deleteRecursively()
      root.deleteRecursively()
    }
  }
}
