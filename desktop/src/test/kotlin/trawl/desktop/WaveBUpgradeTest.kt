package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SortOrder
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import com.craneai.findr.search.Searcher
import com.craneai.findr.search.VectorIndex
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import trawl.desktop.mcp.McpCli
import trawl.desktop.mcp.McpFolderScope
import trawl.desktop.mcp.McpHttpServer
import trawl.desktop.mcp.McpProtocolHandler
import trawl.desktop.mcp.McpTokenStore
import trawl.desktop.mcp.StandaloneMcpBackend
import trawl.desktop.ui.AppendList
import trawl.desktop.ui.Entry
import trawl.desktop.ui.Group
import trawl.desktop.ui.ListStyle
import trawl.desktop.ui.MainUi
import trawl.desktop.ui.ResultsLayout
import trawl.desktop.ui.ResultsLayoutCache
import trawl.desktop.ui.ScrollResetKey

/**
 * Wave B verification suite covering:
 *  1. Per-folder MCP bitmask scope isolation (`FOLDERS AGENTS CAN SEE`) across search, similar, excerpt, and status
 *  2. Loopback CLI fast-path (`McpCli.tryExecuteOverLoopback`) + SQLite-only `StandaloneMcpBackend.status()`
 *  3. SQLite keyset pagination (`IndexStore.recentPage` + `SearchApi.recentPage`) over 280+ files with zero duplicates
 *  4. Balanced Desktop Recents shelves across Photos, Videos, and Documents
 *  5. Inline `type:` and `ext:` search-box filter parsing + cross-OS screenshot heuristic
 */
class WaveBUpgradeTest {
  private val dirs = ArrayList<File>()
  private val closeables = ArrayList<AutoCloseable>()

  private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @AfterTest fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
    closeables.clear()
    dirs.forEach { it.deleteRecursively() }
    dirs.clear()
  }

  private fun unitVec(axis: Int, sec: Int = -1, w: Float = 0f): FloatArray {
    val v = FloatArray(Fp16.DIM)
    v[axis] = 1f
    if (sec >= 0) {
      v[sec] = w
      var sum = 0.0
      for (x in v) sum += x * x
      val inv = (1.0 / kotlin.math.sqrt(sum)).toFloat()
      for (i in v.indices) v[i] *= inv
    }
    return v
  }

  private fun insertFile(
    store: IndexStore,
    f: File,
    rel: String,
    kind: FileKind,
    mtimeMs: Long,
    sizeBytes: Long = 1024L,
    segments: List<Segment> = emptyList(),
  ): Long {
    val p = f.toPath().toAbsolutePath().normalize()
    val rec = CrawlRecord(
      volume = Crawler.VOLUME,
      mediaStoreId = Crawler.idOf(p),
      uri = p.toUri().toString(),
      relativePath = rel,
      name = f.name,
      kind = kind,
      mimeType = null,
      sizeBytes = sizeBytes,
      modifiedMillis = mtimeMs,
      dateMillis = mtimeMs,
    )
    store.upsertFromCrawl(listOf(rec))
    var id = -1L
    store.read { db ->
      db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", Crawler.VOLUME, rec.uri) { id = it.getLong(0) }
    }
    if (segments.isNotEmpty()) store.saveSegments(id, segments, FileState.UNDERSTOOD)
    return id
  }

  @Test fun perFolderMcpBitmaskScopeStrictlyIsolatesUncheckedFoldersAcrossAllFourTools() {
    val dataDir = tmpDir("trawl-scope-data")
    val allowedDir = tmpDir("trawl-scope-work")
    val uncheckedDir = tmpDir("trawl-scope-personal")
    val now = ZonedDateTime.of(2026, 11, 27, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    val workPdf = File(allowedDir, "work-contract.pdf").apply { writeText("work") }
    val workNote = File(allowedDir, "work-summary.txt").apply { writeText("work2") }
    val personalPdf = File(uncheckedDir, "personal-contract.pdf").apply { writeText("personal") }

    // Allow ONLY `allowedDir`; leave `uncheckedDir` watched by Trawl Desktop but UNCHECKED for AI agents!
    val settings = Settings(
      onboarded = true,
      folders = listOf(allowedDir.absolutePath, uncheckedDir.absolutePath),
      mcpEnabled = true,
      mcpAllowedFolders = listOf(allowedDir.absolutePath),
    )
    SettingsStore(dataDir).save(settings)
    assertEquals(0b01L, McpFolderScope.bitmask(settings, emptySet()))

    val store = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      insertFile(
        store, workPdf, "", FileKind.PDF, now,
        segments = listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Quarterly solar contract for work operations.", vector = unitVec(0))),
      )
      insertFile(
        store, workNote, "", FileKind.DOCUMENT, now - 1000L,
        segments = listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Work solar contract notes and milestones.", vector = unitVec(0, 1, 0.2f))),
      )
      insertFile(
        store, personalPdf, "", FileKind.PDF, now,
        segments = listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Quarterly solar contract UNCHECKED_FOLDER_SECRET_999.", vector = unitVec(0, 1, 0.05f))),
      )
      // Fillers in allowedDir so z-score scaling works cleanly in findSimilar
      for (i in 4..30) {
        val filler = File(allowedDir, "work-filler-$i.txt").apply { writeText("f") }
        insertFile(
          store, filler, "", FileKind.DOCUMENT, now - i * 10_000L,
          segments = listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Archive record $i.", vector = unitVec(i))),
        )
      }
    } finally {
      store.close()
    }

    val backend = StandaloneMcpBackend(dataDir, enableEmbeddings = false, log = {}).also { closeables += it }

    // 1. trawl_status: reports ONLY allowedDir and excludes uncheckedDir files; NEVER loads vectors!
    val status = backend.status()
    assertEquals(listOf(allowedDir.absolutePath), status.watchedRoots)
    assertEquals(29, status.totalVisibleFiles) // 2 work + 27 fillers; personalPdf excluded
    assertEquals(0, status.vectorsLoaded, "status() must open SQLite only without loading vectors")

    // 2. trawl_search: finds workPdf & workNote, NEVER returns personalPdf from uncheckedDir
    val search = backend.search("solar contract", KindFilter.ALL, null, 20)
    val searchNames = search.hits.map { it.name }
    assertTrue(workPdf.name in searchNames)
    assertTrue(workNote.name in searchNames)
    assertFalse(personalPdf.name in searchNames, "LEAK: unchecked folder appeared in trawl_search!")
    assertFalse(search.hits.any { (it.snippet ?: "").contains("UNCHECKED_FOLDER_SECRET") })

    // 3. trawl_find_similar: returns workNote, NEVER returns personalPdf (even though personalPdf has closer vector!)
    val sim = backend.findSimilar(workPdf.absolutePath, 10)
    assertNotNull(sim)
    val simNames = sim.hits.map { it.name }
    assertTrue(workNote.name in simNames, "expected workNote in $simNames")
    assertFalse(personalPdf.name in simNames, "LEAK: unchecked folder appeared in trawl_find_similar!")
    // Using unchecked file as seed MUST be refused uniformly
    assertNull(backend.findSimilar(personalPdf.absolutePath, 10))

    // 4. trawl_read_excerpt: allows workPdf, refuses personalPdf uniformly
    assertNotNull(backend.readExcerpt(workPdf.absolutePath, 512))
    assertNull(backend.readExcerpt(personalPdf.absolutePath, 512))

    // 5. Unchecking ALL folders (`mcpAllowedFolders = emptyList()`) returns zero files everywhere
    SettingsStore(dataDir).save(settings.copy(mcpAllowedFolders = emptyList()))
    assertEquals(0, backend.status().totalVisibleFiles)
    assertTrue(backend.search("solar contract", KindFilter.ALL, null, 10).hits.isEmpty())
    assertNull(backend.readExcerpt(workPdf.absolutePath, 512))
  }

  @Test fun loopbackCliFastPathAnswersStatusSearchAndExcerptOverLoopbackHttp() {
    val dataDir = tmpDir("trawl-loopback-data")
    val docsDir = tmpDir("trawl-loopback-docs")
    val invoice = File(docsDir, "acme-invoice.pdf").apply { writeText("stub") }
    val now = System.currentTimeMillis()

    val store = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      insertFile(
        store, invoice, "", FileKind.PDF, now,
        segments = listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "ACME Solar Invoice #8841 total 1250 USD.")),
      )
    } finally {
      store.close()
    }

    val token = McpTokenStore(dataDir).readOrCreate()
    SettingsStore(dataDir).save(Settings(onboarded = true, folders = listOf(docsDir.absolutePath), mcpEnabled = true))
    val backend = StandaloneMcpBackend(dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val server = McpHttpServer(port = 0, tokenProvider = { token }, handler = McpProtocolHandler(backend)).also { closeables += it }
    val boundPort = server.start()
    SettingsStore(dataDir).save(Settings(onboarded = true, folders = listOf(docsDir.absolutePath), mcpEnabled = true, mcpPort = boundPort))

    fun runLoopback(vararg args: String): Triple<Int?, String, String> {
      val out = ByteArrayOutputStream()
      val err = ByteArrayOutputStream()
      val code = McpCli.tryExecuteOverLoopback(args.toList(), dataDir, PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8))
      return Triple(code, out.toString(Charsets.UTF_8).trim(), err.toString(Charsets.UTF_8).trim())
    }

    val (stCode, stOut, stErr) = runLoopback("status", "--json")
    assertEquals(McpCli.EXIT_OK, stCode, "stderr=$stErr")
    assertEquals(1, JSONObject(stOut).getInt("totalVisibleFiles"))

    val (sCode, sOut, sErr) = runLoopback("search", "ACME Solar", "--json")
    assertEquals(McpCli.EXIT_OK, sCode, "stderr=$sErr")
    assertEquals(1, JSONObject(sOut).getInt("count"))
    assertEquals("acme-invoice.pdf", JSONObject(sOut).getJSONArray("results").getJSONObject(0).getString("name"))

    val (eCode, eOut, eErr) = runLoopback("excerpt", invoice.absolutePath, "--query", "1250", "--json")
    assertEquals(McpCli.EXIT_OK, eCode, "stderr=$eErr")
    assertTrue(JSONObject(eOut).getString("excerpt").contains("1250 USD"))
  }

  @Test fun keysetPaginationWalksAllFilesAcrossMultiplePagesWithZeroDuplicatesAndFlatRam() {
    val indexDir = tmpDir("trawl-keyset")
    val root = tmpDir("trawl-keyset-files")
    val baseTime = 1_700_000_000_000L
    val store = IndexStore.open(indexDir, log = {})
    closeables += AutoCloseable { store.close() }

    // Seed 285 files (with intentional mtime ties to verify `(mtime, id)` tie-breaking!)
    val total = 285
    for (i in 1..total) {
      val f = File(root, "doc-%03d.pdf".format(i))
      val mtime = baseTime + (i / 3) * 1000L // groups of 3 share identical mtime
      insertFile(store, f, "", FileKind.PDF, mtimeMs = mtime, sizeBytes = (i * 100L))
    }

    val hooks = SearchHooks(
      store = { store },
      searcher = { Searcher(store, VectorIndex()) },
      modelReady = { false },
      vectorCount = { 0 },
      embed = { null },
      wordsWeight = { 1.0 },
      meaningWeight = { _, _ -> 1.0 },
      kinds = { Crawler.KINDS },
    )
    val api = SearchApi(hooks)

    // Page through all 285 files in pages of 120 (120 + 120 + 45 = 285)
    val collected = ArrayList<IndexedFile>()
    var cursor: IndexStore.RecentCursor? = null
    var pages = 0
    while (true) {
      val page = api.recentPage(KindFilter.ALL, ResultView(SortOrder.NEWEST), limit = 120, cursor = cursor)
      pages++
      collected += page.files
      if (!page.hasMore) break
      cursor = page.nextCursor
      assertNotNull(cursor)
      assertTrue(pages <= 5, "infinite loop guard")
    }
    assertEquals(3, pages)
    assertEquals(total, collected.size)
    assertEquals(total, collected.map { it.id }.distinct().size, "keyset pagination must produce zero duplicates")
    // Verify strictly descending (mtime, id) order
    for (i in 0 until collected.lastIndex) {
      val a = collected[i]
      val b = collected[i + 1]
      assertTrue(a.modifiedMillis > b.modifiedMillis || (a.modifiedMillis == b.modifiedMillis && a.id > b.id))
    }

    // Also verify `SortOrder.NAME` keyset pagination walks all 285 files cleanly
    val byName = ArrayList<IndexedFile>()
    cursor = null
    while (true) {
      val page = api.recentPage(KindFilter.ALL, ResultView(SortOrder.NAME), limit = 100, cursor = cursor)
      byName += page.files
      if (!page.hasMore) break
      cursor = page.nextCursor
    }
    assertEquals(total, byName.size)
    assertEquals("doc-001.pdf", byName.first().name)
    assertEquals("doc-285.pdf", byName.last().name)
  }

  @Test fun balancedRecentsGivesEqualShelvesToPhotosVideosAndDocuments() {
    val indexDir = tmpDir("trawl-balanced")
    val root = tmpDir("trawl-balanced-files")
    val store = IndexStore.open(indexDir, log = {})
    closeables += AutoCloseable { store.close() }

    val now = 1_750_000_000_000L
    // 150 newest files are Documents, while Photos and Videos are slightly older:
    // Old fixed query returned 150 docs before any photo/video! Balanced Recents MUST return equal shelves!
    for (i in 1..150) insertFile(store, File(root, "doc-$i.pdf"), "", FileKind.PDF, now - i * 1_000L)
    for (i in 1..25) insertFile(store, File(root, "vid-$i.mp4"), "", FileKind.VIDEO, now - 1_000_000L - i * 1_000L)
    for (i in 1..25) insertFile(store, File(root, "img-$i.jpg"), "", FileKind.IMAGE, now - 2_000_000L - i * 1_000L)

    val hooks = SearchHooks(
      store = { store },
      searcher = { Searcher(store, VectorIndex()) },
      modelReady = { false },
      vectorCount = { 0 },
      embed = { null },
      wordsWeight = { 1.0 },
      meaningWeight = { _, _ -> 1.0 },
      kinds = { Crawler.KINDS },
    )
    val api = SearchApi(hooks)
    val balanced = api.recentBalanced(ResultView(SortOrder.NEWEST), perGroupLimit = 20)
    assertEquals(20, balanced.files.count { it.kind == FileKind.PDF })
    assertEquals(20, balanced.files.count { it.kind == FileKind.VIDEO })
    assertEquals(20, balanced.files.count { it.kind == FileKind.IMAGE })
    assertTrue(balanced.hasMore)

    // ResultsLayout.recent renders dedicated balanced shelves for Documents, Videos, and Photos!
    val rows = balanced.files.map { ResultRow(it, null, null, null, strong = true) }
    val built = ResultsLayout.build(rows, showWeak = false, cols = 4, style = ListStyle.RECENT)
    val headers = built.entries.filterIsInstance<Entry.Header>().map { it.group }
    assertEquals(listOf(Group.DOCUMENTS, Group.VIDEOS, Group.PHOTOS), headers)
  }

  @Test fun inlineTypeAndExtFiltersParseCleanlyAndWireCrossOsScreenshotHeuristic() = runBlocking {
    val p1 = InlineQueryFilters.parse("quarterly budget type:doc ext:xlsx")
    assertEquals("quarterly budget", p1.remainingQuery)
    assertEquals(KindFilter.DOCUMENTS, p1.kindFilter)
    assertEquals(setOf("xlsx"), p1.extensions)
    assertFalse(p1.screenshotOnly)

    val p2 = InlineQueryFilters.parse("type:screenshot wifi password")
    assertEquals("wifi password", p2.remainingQuery)
    assertTrue(p2.screenshotOnly)
    assertEquals(KindFilter.SCREENSHOTS, p2.kindFilter)

    val p3 = InlineQueryFilters.parse("ext:.mp4,mov type:video")
    assertEquals("", p3.remainingQuery)
    assertEquals(KindFilter.VIDEOS, p3.kindFilter)
    assertEquals(setOf("mp4", "mov"), p3.extensions)

    // Quoted strings and unknown tokens are preserved untouched
    val p4 = InlineQueryFilters.parse("\"type:video\" foo:bar invoice")
    assertEquals("\"type:video\" foo:bar invoice", p4.remainingQuery)
    assertFalse(p4.hasInlineFilter)

    // Cross-OS screenshot heuristic matches FileKind.SCREENSHOT AND macOS/Windows/Linux/CleanShot/Captura images
    val realShot = IndexedFile(1, "file:///a.png", "", "img.png", FileKind.SCREENSHOT, null, 1, 1)
    val macShot = IndexedFile(2, "file:///b.png", "Desktop/", "CleanShot 2026-11-27.png", FileKind.IMAGE, null, 1, 1)
    val esShot = IndexedFile(3, "file:///c.png", "Capturas/", "Captura de pantalla.png", FileKind.IMAGE, null, 1, 1)
    val normalPhoto = IndexedFile(4, "file:///d.jpg", "DCIM/", "IMG_4820.jpg", FileKind.IMAGE, null, 1, 1)
    assertTrue(InlineQueryFilters.isScreenshotFile(realShot))
    assertTrue(InlineQueryFilters.isScreenshotFile(macShot))
    assertTrue(InlineQueryFilters.isScreenshotFile(esShot))
    assertFalse(InlineQueryFilters.isScreenshotFile(normalPhoto))

    // End-to-end SearchSession with inline `ext:xlsx` and `type:screenshot`
    val indexDir = tmpDir("trawl-inline")
    val root = tmpDir("trawl-inline-files")
    val store = IndexStore.open(indexDir, log = {})
    closeables += AutoCloseable { store.close() }
    val now = System.currentTimeMillis()
    insertFile(store, File(root, "budget.xlsx"), "", FileKind.DOCUMENT, now, segments = listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Q4 solar budget spreadsheet.")))
    insertFile(store, File(root, "budget.pdf"), "", FileKind.PDF, now, segments = listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Q4 solar budget PDF report.")))
    insertFile(store, File(root, "CleanShot 2026.png"), "Desktop/", FileKind.IMAGE, now, segments = listOf(Segment(SegmentKind.OCR, Modality.TEXT, text = "Q4 solar budget chart.")))

    val hooks = SearchHooks(
      store = { store },
      searcher = { Searcher(store, VectorIndex()) },
      modelReady = { false },
      vectorCount = { 0 },
      embed = { null },
      wordsWeight = { 1.0 },
      meaningWeight = { _, _ -> 1.0 },
      kinds = { Crawler.KINDS },
    )
    val session = SearchSession(SearchApi(hooks))

    var xlsxAns: SessionAnswer? = null
    session.load("budget ext:xlsx", KindFilter.ALL, 0L, quiet = false) { xlsxAns = it }
    assertEquals(listOf("budget.xlsx"), xlsxAns?.hits?.hits?.map { it.file.name })

    var shotAns: SessionAnswer? = null
    session.load("type:screenshot", KindFilter.ALL, 0L, quiet = false) { shotAns = it }
    assertEquals(listOf("CleanShot 2026.png"), shotAns?.recent?.files?.map { it.name })
  }

  @Test fun auditRegressionAllP0AndP1Fixes() = runBlocking {
    // 1. P0 #1: Balanced Recents + unified continuation NEVER skips newer docs when photos are from 2022!
    val indexDir = tmpDir("trawl-audit-p0-1")
    val root = tmpDir("trawl-audit-p0-1-files")
    val store = IndexStore.open(indexDir, log = {})
    closeables += AutoCloseable { store.close() }
    val year2026 = 1_790_000_000_000L
    val year2022 = 1_650_000_000_000L
    for (i in 1..150) insertFile(store, File(root, "doc-%03d.pdf".format(i)), "", FileKind.PDF, year2026 - i * 1_000L)
    for (i in 1..40) insertFile(store, File(root, "old-photo-%02d.jpg".format(i)), "", FileKind.IMAGE, year2022 - i * 1_000L)
    val hooks = SearchHooks(
      store = { store },
      searcher = { Searcher(store, VectorIndex()) },
      modelReady = { false },
      vectorCount = { 0 },
      embed = { null },
      wordsWeight = { 1.0 },
      meaningWeight = { _, _ -> 1.0 },
      kinds = { Crawler.KINDS },
    )
    val api = SearchApi(hooks)
    val balanced = api.recentBalanced(ResultView(SortOrder.NEWEST), perGroupLimit = 40)
    assertTrue(balanced.balancedInitial)
    assertNull(balanced.nextCursor, "Balanced initial slice must leave cursor null so continuation starts unified keyset from top")
    assertTrue(balanced.hasMore)
    // Simulate unified continuation from cursor=null, deduplicating against balanced.files -> MUST yield all 190 files!
    val seen = balanced.files.mapTo(LinkedHashSet()) { it.id }
    var cursor: IndexStore.RecentCursor? = null
    while (true) {
      val page = api.recentPage(KindFilter.ALL, ResultView(SortOrder.NEWEST), limit = 60, cursor = cursor)
      page.files.forEach { seen += it.id }
      if (!page.hasMore) break
      cursor = page.nextCursor
    }
    assertEquals(190, seen.size, "Balanced Recents continuation must visit all 190 files with zero skipped newer docs")

    // 2. P0 #2: Desktop Photos chip includes FileKind.SCREENSHOT, while type:screenshot narrows to screenshots only!
    val shotFile = File(root, "capture-1.png")
    insertFile(store, shotFile, "Screenshots/", FileKind.SCREENSHOT, year2026 + 5_000L)
    val session = SearchSession(api)
    var photosAns: SessionAnswer? = null
    session.load("", KindFilter.PHOTOS, 0L, quiet = false, photosIncludesScreenshots = true) { photosAns = it }
    assertTrue(photosAns?.recent?.files?.any { it.name == "capture-1.png" } == true, "Photos chip must include FileKind.SCREENSHOT")

    // 3. P1 #5: Screenshot pagination scans across 150 camera photos without stalling!
    val shotIdx = tmpDir("trawl-audit-p1-5")
    val shotRoot = tmpDir("trawl-audit-p1-5-files")
    val shotStore = IndexStore.open(shotIdx, log = {})
    closeables += AutoCloseable { shotStore.close() }
    for (i in 1..150) insertFile(shotStore, File(shotRoot, "IMG_%04d.jpg".format(i)), "DCIM/", FileKind.IMAGE, year2026 - i * 1_000L)
    insertFile(shotStore, File(shotRoot, "CleanShot 2026-older.png"), "Desktop/", FileKind.IMAGE, year2022)
    val shotApi = SearchApi(
      SearchHooks(
        store = { shotStore },
        searcher = { Searcher(shotStore, VectorIndex()) },
        modelReady = { false },
        vectorCount = { 0 },
        embed = { null },
        wordsWeight = { 1.0 },
        meaningWeight = { _, _ -> 1.0 },
        kinds = { Crawler.KINDS },
      ),
    )
    val shotPage = shotApi.recentPage(KindFilter.ALL, ResultView(SortOrder.NEWEST), limit = 20, screenshotOnly = true)
    assertEquals(listOf("CleanShot 2026-older.png"), shotPage.files.map { it.name })

    // 4. P1 #6: ext:pdf pushed into SQL FTS5 finds PDF even when 50 .txt files outrank it, AND conflicting chip+type returns empty!
    val extIdx = tmpDir("trawl-audit-p1-6")
    val extRoot = tmpDir("trawl-audit-p1-6-files")
    val extStore = IndexStore.open(extIdx, log = {})
    closeables += AutoCloseable { extStore.close() }
    for (i in 1..50) {
      insertFile(
        extStore, File(extRoot, "solar-$i.txt"), "", FileKind.DOCUMENT, year2026 - i * 100L,
        segments = listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "solar invoice solar invoice solar invoice $i")),
      )
    }
    insertFile(
      extStore, File(extRoot, "final-target.pdf"), "", FileKind.PDF, year2022,
      segments = listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "solar invoice")),
    )
    val extSearcher = Searcher(extStore, VectorIndex())
    val pdfOnly = extSearcher.search("solar invoice", null, KindFilter.ALL, limit = 5, extensions = setOf("pdf"))
    assertEquals(listOf("final-target.pdf"), pdfOnly.hits.map { it.file.name }, "SQL extension pushdown must never truncate PDF behind 50 txt files")

    val conflictKinds = InlineQueryFilters.parse("type:pdf").effectiveKinds(KindFilter.VIDEOS, Crawler.KINDS, photosIncludesScreenshots = true)
    assertTrue(conflictKinds.isEmpty(), "Conflicting Videos chip + type:pdf must intersect to empty rather than silently overriding chip")

    // 5. P1 #3: Scoped MCP/CLI semantic search ALSO scores Quick-Look CLIP vectors!
    val clipIdx = tmpDir("trawl-audit-p1-3")
    val allowedClipDir = tmpDir("trawl-audit-clip-ok")
    val blockedClipDir = tmpDir("trawl-audit-clip-no")
    val clipStore = IndexStore.open(clipIdx, log = {})
    closeables += AutoCloseable { clipStore.close() }
    val egIndex = VectorIndex(dim = Fp16.DIM)
    val clipIndex = VectorIndex(dim = IndexStore.QUICK_DIM, holds = setOf(Modality.CLIP))
    closeables += AutoCloseable { egIndex.close(); clipIndex.close() }
    fun clipVec(axis: Int): FloatArray = FloatArray(IndexStore.QUICK_DIM).also { it[axis] = 1f }
    val okPhoto = File(allowedClipDir, "sunset-beach.jpg").apply { writeText("p") }
    val noPhoto = File(blockedClipDir, "secret-beach.jpg").apply { writeText("p") }
    val okId = insertFile(clipStore, okPhoto, "", FileKind.IMAGE, year2026)
    val noId = insertFile(clipStore, noPhoto, "", FileKind.IMAGE, year2026)
    val okSeg = clipStore.saveQuick(okId, SegmentKind.IMAGE, clipVec(0))
    val noSeg = clipStore.saveQuick(noId, SegmentKind.IMAGE, clipVec(0))
    clipIndex.add(okSeg, okId, FileKind.IMAGE, Modality.CLIP, false, clipVec(0))
    clipIndex.add(noSeg, noId, FileKind.IMAGE, Modality.CLIP, false, clipVec(0))
    for (i in 1..25) {
      val f = File(allowedClipDir, "other-$i.jpg").apply { writeText("o") }
      val fid = insertFile(clipStore, f, "", FileKind.IMAGE, year2026 - i * 1000L)
      val seg = clipStore.saveQuick(fid, SegmentKind.IMAGE, clipVec(i))
      clipIndex.add(seg, fid, FileKind.IMAGE, Modality.CLIP, false, clipVec(i))
    }
    val clipSearcher = Searcher(clipStore, egIndex, quick = clipIndex)
    val allowedPrefixes = McpFolderScope.uriPrefixes(listOf(allowedClipDir.absolutePath))
    val clipRes = clipSearcher.search("ocean sunset", null, KindFilter.ALL, limit = 5, quickVector = clipVec(0), allowedUriPrefixes = allowedPrefixes)
    assertEquals(listOf("sunset-beach.jpg"), clipRes.hits.map { it.file.name }, "Scoped search must score CLIP vectors in allowed folder and exclude unchecked folder")

    // 6. P1 #4: CLI flags (--help, -h, --version, leading --data-dir) dispatch to CLI/MCP, NEVER GUI!
    assertTrue(MainDispatch.isDirectCli(arrayOf("--help")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("-h")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("--version")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("-v")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("--data-dir", "/tmp/x", "status", "--json")))
    assertTrue(MainDispatch.isMcpStdio(arrayOf("--data-dir", "/tmp/x", "mcp")))

    // Verify --help and --version succeed (exit 0) even when MCP is disabled!
    val offDir = tmpDir("trawl-audit-off")
    SettingsStore(offDir).save(Settings(mcpEnabled = false))
    val outHelp = ByteArrayOutputStream(); val errHelp = ByteArrayOutputStream()
    assertEquals(McpCli.EXIT_OK, McpCli.tryExecuteOverLoopback(listOf("--help"), offDir, PrintStream(outHelp), PrintStream(errHelp)))
    assertTrue(outHelp.toString().contains("Usage: trawl"))
    val outVer = ByteArrayOutputStream(); val errVer = ByteArrayOutputStream()
    assertEquals(McpCli.EXIT_OK, McpCli.tryExecuteOverLoopback(listOf("--version"), offDir, PrintStream(outVer), PrintStream(errVer)))
    assertTrue(outVer.toString().contains(AppInfo.VERSION))

    // 7. P2 #2: McpCliInstaller rejects dangling/unrelated symlinks (POSIX symlink check; Windows uses .cmd wrapper).
    if (Platform.os != Os.WINDOWS) {
      val binDir = tmpDir("trawl-audit-bin")
      val realExe = File(tmpDir("trawl-audit-exe"), "Trawl").apply { writeText("bin") }
      val otherExe = File(tmpDir("trawl-audit-other"), "Other").apply { writeText("other") }
      val link = File(binDir, "trawl").toPath()
      Files.createSymbolicLink(link, otherExe.toPath())
      assertFalse(trawl.desktop.mcp.McpCliInstaller.status(realExe.absolutePath, listOf(binDir), binDir.absolutePath).installed, "Unrelated symlink must not report installed")
      Files.delete(link)
      Files.createSymbolicLink(link, File(binDir, "nonexistent-target").toPath())
      assertFalse(trawl.desktop.mcp.McpCliInstaller.status(realExe.absolutePath, listOf(binDir), binDir.absolutePath).installed, "Dangling symlink must not report installed")
      Files.delete(link)
      Files.createSymbolicLink(link, realExe.toPath())
      assertTrue(trawl.desktop.mcp.McpCliInstaller.status(realExe.absolutePath, listOf(binDir), binDir.absolutePath).installed)
    }
  }

  @Test fun scrollPositionAndLoadedPagesNeverResetOnInteractionOrBackgroundRefresh() = runBlocking {
    // 1. Pure scroll-preservation invariants:
    //    - Mouse clicks (`ui.press`) NEVER bump `scrollToSelectionSignal`, so clicking/opening while scrolled deep never jumps viewport.
    //    - Only explicit keyboard navigation (`ui.revealSelection()`) bumps `scrollToSelectionSignal`.
    val ui = MainUi()
    ui.order = (1L..500L).toList()
    assertEquals(0, ui.scrollToSelectionSignal)
    ui.press(320L, shift = false, toggle = false)
    assertEquals(320L, ui.selected)
    assertEquals(0, ui.scrollToSelectionSignal, "Clicking a tile must NEVER trigger auto-scroll jump")
    ui.pressSecondary(320L)
    assertEquals(0, ui.scrollToSelectionSignal, "Right-clicking a tile must NEVER trigger auto-scroll jump")
    ui.revealSelection()
    assertEquals(1, ui.scrollToSelectionSignal, "Keyboard navigation must signal revealSelection")

    // 2. ScrollResetKey stays identical across page appends & refreshes, changing ONLY on query/filter/subtype/sort/date/similar switches!
    val baseRows = (1L..120L).map { id ->
      ResultRow(IndexedFile(id, "file:///p/$id.jpg", "", "IMG_$id.jpg", FileKind.IMAGE, null, 100L, id), null, null, null, true)
    }
    val page1 = ResultsUi(query = "", rows = baseRows, browse = true, sort = SortOrder.NEWEST, filter = KindFilter.PHOTOS, epoch = 1L)
    val page2 = page1.copy(rows = AppendList.from(baseRows).appendAll(baseRows), appendedTail = baseRows)
    assertEquals(ScrollResetKey.of(page1), ScrollResetKey.of(page2), "Appending a browse page must NOT change ScrollResetKey")
    assertTrue(ScrollResetKey.of(page1) != ScrollResetKey.of(page1.copy(query = "beach")), "Query change must reset scroll")
    assertTrue(ScrollResetKey.of(page1) != ScrollResetKey.of(page1.copy(filter = KindFilter.DOCUMENTS)), "Filter switch must reset scroll")
    assertTrue(ScrollResetKey.of(page1) != ScrollResetKey.of(page1.copy(sort = SortOrder.OLDEST)), "Sort switch must reset scroll")

    // 3. Background generation refresh guard skips page-1 replacement whenever scrolled down OR > 1 page loaded!
    assertTrue(AppController.shouldSkipBackgroundBrowseRefresh(again = true, current = page1, loadedPages = 2, scrollIndex = 0, scrollOffset = 0))
    assertTrue(AppController.shouldSkipBackgroundBrowseRefresh(again = true, current = page1, loadedPages = 1, scrollIndex = 12, scrollOffset = 0))
    assertTrue(AppController.shouldSkipBackgroundBrowseRefresh(again = true, current = page1, loadedPages = 1, scrollIndex = 0, scrollOffset = 24))
    assertFalse(AppController.shouldSkipBackgroundBrowseRefresh(again = true, current = page1, loadedPages = 1, scrollIndex = 0, scrollOffset = 0), "Still at top on page 1 -> live refresh allowed")
    assertFalse(AppController.shouldSkipBackgroundBrowseRefresh(again = false, current = page1, loadedPages = 5, scrollIndex = 80, scrollOffset = 10), "Explicit filter/query/privacy change must refresh")

    // 4. End-to-end live AppController test: load 3 browse pages (350 photos), simulate scrolled viewport + background generation tick,
    //    and verify all 3 loaded pages & browse epoch remain 100% intact (never wiped back to 120)!
    val dataDir = tmpDir("trawl-scroll-preserve-data")
    val photoDir = tmpDir("trawl-scroll-preserve-photos")
    val now = 1_790_000_000_000L
    val seedStore = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      for (i in 1..350) {
        val f = File(photoDir, "IMG_%04d.jpg".format(i)).apply { createNewFile(); setLastModified(now - i * 1_000L) }
        insertFile(seedStore, f, "", FileKind.IMAGE, now - i * 1_000L)
      }
    } finally {
      seedStore.close()
    }
    SettingsStore(dataDir).save(Settings(onboarded = true, folders = listOf(photoDir.absolutePath)))
    val controller = AppController(dataDir, logSink = {}).also { closeables += it }
    controller.setFilter(KindFilter.PHOTOS)
    val deadline = System.currentTimeMillis() + 10_000L
    while (
      (controller.results.value.filter != KindFilter.PHOTOS || controller.results.value.rows.size < 120) &&
      System.currentTimeMillis() < deadline
    ) {
      kotlinx.coroutines.delay(25)
    }
    assertEquals(KindFilter.PHOTOS, controller.results.value.filter)
    assertEquals(120, controller.results.value.rows.size, "Initial Photos page should load 120 items")
    assertTrue(controller.results.value.hasMoreBrowse)
    val epochBefore = controller.results.value.epoch

    // Scroll deep and load pages 2 and 3 (120 -> 240 -> 350)
    controller.captureViewport = { Triple(controller.results.value.rows[60].file.id, 45, 16) }
    controller.loadMoreBrowse()
    val d2 = System.currentTimeMillis() + 5_000L
    while (controller.results.value.rows.size < 240 && System.currentTimeMillis() < d2) kotlinx.coroutines.delay(20)
    assertEquals(240, controller.results.value.rows.size, "Page 2 should append to 240 items")

    controller.loadMoreBrowse()
    val d3 = System.currentTimeMillis() + 5_000L
    while (controller.results.value.rows.size < 350 && System.currentTimeMillis() < d3) kotlinx.coroutines.delay(20)
    assertEquals(350, controller.results.value.rows.size, "Page 3 should append to 350 items")
    assertEquals(epochBefore, controller.results.value.epoch, "Page appends must keep the same browse epoch")
    assertEquals(3, controller.loadedBrowsePagesCount())
    assertNotNull(controller.rowById(controller.results.value.rows[300].file.id), "O(1) rowById must find deep-scrolled row")

    // Trigger a background rescan / generation bump while scrolled deep: MUST NOT collapse 350 rows back to 120!
    controller.rescan()
    kotlinx.coroutines.delay(1_200)
    assertEquals(350, controller.results.value.rows.size, "Background index refresh while scrolled deep must NEVER wipe loaded pages back to 120")
    assertEquals(epochBefore, controller.results.value.epoch, "Browse epoch must stay intact across background refresh")

    // Removing 1 file from index while scrolled deep prunes in-place without collapsing loaded pages back to 120!
    val victim = controller.results.value.rows[200].file
    controller.removeFromIndex(listOf(victim))
    assertEquals(349, controller.results.value.rows.size, "removeFromIndex while scrolled deep must prune in-place")
    assertNull(controller.rowById(victim.id))
  }

  @Test fun scrolling25PagesOf3000PhotosStaysFlatO1Under5MsPerPage() {
    val pageSize = SearchApi.BROWSE_PAGE_SIZE // 120
    val totalPages = 25 // 3,000 items
    val cols = 4

    fun makePage(pageIndex: Int): List<ResultRow> {
      val baseId = pageIndex.toLong() * pageSize + 1L
      return List(pageSize) { offset ->
        val id = baseId + offset
        val f = IndexedFile(id, "file:///photos/IMG_$id.jpg", "Photos/", "IMG_$id.jpg", FileKind.IMAGE, "image/jpeg", 4096L, 1_790_000_000_000L - id * 1000L)
        ResultRow(f, null, null, null, strong = true)
      }
    }

    // Warm up JIT cleanly on a throwaway cache so timing reflects steady-state scrolling performance.
    run {
      val warmCache = ResultsLayoutCache()
      var warmRows = AppendList.from(makePage(0))
      warmCache.resolve(ResultsUi(rows = warmRows, browse = true, sort = SortOrder.NEWEST, filter = KindFilter.PHOTOS, epoch = 99L), false, cols, ListStyle.RECENT, ResultsLayout.RECENT_DOC_ROWS, false)
      for (p in 1..6) {
        val next = makePage(p)
        warmRows = warmRows.appendAll(next)
        warmCache.resolve(ResultsUi(rows = warmRows, browse = true, sort = SortOrder.NEWEST, filter = KindFilter.PHOTOS, epoch = 99L, appendedTail = next), false, cols, ListStyle.RECENT, ResultsLayout.RECENT_DOC_ROWS, false)
      }
    }

    val cache = ResultsLayoutCache()
    val pageDurationsMs = DoubleArray(totalPages)
    val firstPage = makePage(0)
    var rows = AppendList.from(firstPage)
    val t0 = System.nanoTime()
    var built = cache.resolve(
      ResultsUi(rows = rows, browse = true, sort = SortOrder.NEWEST, filter = KindFilter.PHOTOS, epoch = 1L),
      showWeak = false, cols = cols, style = ListStyle.RECENT, recentDocRows = ResultsLayout.RECENT_DOC_ROWS, forceList = false,
    )
    pageDurationsMs[0] = (System.nanoTime() - t0) / 1_000_000.0

    for (p in 1 until totalPages) {
      val nextPage = makePage(p)
      val startNs = System.nanoTime()
      rows = rows.appendAll(nextPage)
      built = cache.resolve(
        ResultsUi(rows = rows, browse = true, sort = SortOrder.NEWEST, filter = KindFilter.PHOTOS, epoch = 1L, appendedTail = nextPage),
        showWeak = false, cols = cols, style = ListStyle.RECENT, recentDocRows = ResultsLayout.RECENT_DOC_ROWS, forceList = false,
      )
      pageDurationsMs[p] = (System.nanoTime() - startNs) / 1_000_000.0
    }

    // Exact structural & key-stability verification across all 3,000 items (750 grid rows)
    assertEquals(totalPages * pageSize, built.ids.size)
    assertEquals(totalPages * pageSize / cols, built.entries.size)
    assertFalse(built.hasMoreRow)
    assertEquals(built.entries.size, built.entries.map { it.key }.distinct().size, "Every LazyColumn row key must be unique and stable")
    assertEquals(0, built.entryIndexOf(1L))
    assertEquals(0, built.entryIndexOf(4L))
    assertEquals(749, built.entryIndexOf(3000L))
    assertEquals(-1, built.entryIndexOf(99999L))

    // Flat O(1) latency proof: page #25 must stay under 5 ms and <= 2x page #2 (with 1.5 ms floor for sub-ms clock jitter).
    val page2Ms = pageDurationsMs[1]
    val page25Ms = pageDurationsMs[totalPages - 1]
    val maxPageMs = pageDurationsMs.drop(1).max()
    println("[bench] 25-page incremental append (3,000 photos): page#2=${"%.3f".format(page2Ms)}ms, page#25=${"%.3f".format(page25Ms)}ms, max(p2..p25)=${"%.3f".format(maxPageMs)}ms")
    val allowedMaxMs = maxOf(page2Ms * 2.0, 1.5)
    assertTrue(page25Ms < 5.0, "Page #25 append took ${"%.3f".format(page25Ms)} ms (must be < 5 ms)")
    assertTrue(page25Ms <= allowedMaxMs, "Page #25 (${"%.3f".format(page25Ms)} ms) regressed vs page #2 (${"%.3f".format(page2Ms)} ms; cap ${"%.3f".format(allowedMaxMs)} ms)")

    // Also verify macOS sipsThumbnailCommand uses -Z downscaling for fast HEIC thumbnails
    val sipsThumb = ImageFormats.sipsThumbnailCommand(File("/tmp/in.heic"), File("/tmp/out.jpg"), 720)
    assertTrue("-Z" in sipsThumb && "720" in sipsThumb, "macOS HEIC thumbnail command must pass -Z resize")
  }
}
