package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject
import trawl.desktop.mcp.McpCli
import trawl.desktop.mcp.McpHttpServer
import trawl.desktop.mcp.McpProtocolHandler
import trawl.desktop.mcp.McpTokenStore
import trawl.desktop.mcp.StandaloneMcpBackend
import trawl.desktop.privacy.Passphrase
import trawl.desktop.privacy.PrivacySettings
import trawl.desktop.privacy.PrivacyStore

/**
 * Verifies Progressive Disclosure + Stateless Cursor/Page/Timestamp Pagination on
 * `trawl_read_excerpt` (MCP) and `trawl excerpt` (CLI):
 *  - Multi-page `offset=0` -> `nextOffset` -> ... -> final page (`hasMore=false`) exact reconstruction
 *  - PDF 1-based `page` jump + `totalPages` metadata + out-of-range/invalid page handling
 *  - Audio/video `startSeconds` jump + `durationSeconds` metadata + past-end handling
 *  - `offset >= totalChars` & negative `offset` clamping
 *  - `query` + `maxChars` backwards compatibility
 *  - CLI `--offset` / `--page` / `--start-seconds` (standalone & loopback HTTP, JSON & human)
 *  - Privacy & security invariants (App Lock, MCP OFF, sensitive/excluded/unindexed refusal)
 */
class McpExcerptPaginationTest {
  private val dirs = ArrayList<File>()
  private val closeables = ArrayList<AutoCloseable>()

  private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @AfterTest fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
    closeables.clear()
    dirs.forEach { it.deleteRecursively() }
    dirs.clear()
  }

  private data class Fixture(
    val dataDir: File,
    val rootDir: File,
    val pagedPdf: File,
    val voiceNote: File,
    val plainDoc: File,
    val secretPdf: File,
    val excludedDoc: File,
    val expectedPdfFullText: String,
    val expectedAudioFullText: String,
  )

  private fun seedFixture(mcpEnabled: Boolean = true): Fixture {
    val dataDir = tmpDir("trawl-ex-data")
    val rootDir = tmpDir("trawl-ex-root")

    val pagedPdf = File(rootDir, "solar-handbook.pdf").apply { writeText("pdf-stub") }
    val voiceNote = File(rootDir, "board-meeting.m4a").apply { writeText("m4a-stub") }
    val plainDoc = File(rootDir, "readme.txt").apply { writeText("txt-stub") }
    val secretPdf = File(rootDir, "secret-contract.pdf").apply { writeText("sec-stub") }
    val excludedDoc = File(rootDir, "hidden-memo.txt").apply { writeText("hid-stub") }

    SettingsStore(dataDir).save(
      Settings(
        onboarded = true,
        folders = listOf(rootDir.absolutePath),
        mcpEnabled = mcpEnabled,
        mcpExcludedFiles = listOf(excludedDoc.absolutePath),
      ),
    )

    val p1 = "PAGE1_HEADER: Kampala Solar Microgrid Technical Handbook. " + "Overview of solar irradiance and site layout. ".repeat(6)
    val p2 = "PAGE2_HEADER: Battery Bank Sizing and Inverter Wiring. " + "Lithium iron phosphate cell balancing specifications. ".repeat(6)
    val p3 = "PAGE3_HEADER: Grid Protection and Earthing Standards. " + "Surge arrestor ratings and ground impedance limits. ".repeat(6)
    val p4 = "PAGE4_HEADER: Commissioning Checklist and Acceptance Tests. " + "Insulation resistance verification protocol. ".repeat(6)
    val p5 = "PAGE5_HEADER: Maintenance Schedule and Warranty Terms INV-FINAL-99."

    val a1 = "Opening remarks at zero seconds covering quarterly revenue targets."
    val a2 = "At forty seconds we review Kampala warehouse inverter procurement timeline."
    val a3 = "At one hundred twenty seconds we finalize the Q4 engineering hiring budget."
    val a4 = "Closing action items at three minutes with sign-off dates."

    val now = Instant.parse("2026-12-03T08:00:00Z").toEpochMilli()
    val store = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      fun add(
        f: File,
        kind: FileKind,
        segments: List<Segment>,
        pageCount: Int? = null,
        durationMs: Long? = null,
      ): Long {
        val p = f.toPath().toAbsolutePath().normalize()
        val rec = CrawlRecord(
          volume = Crawler.VOLUME,
          mediaStoreId = Crawler.idOf(p),
          uri = p.toUri().toString(),
          relativePath = "",
          name = f.name,
          kind = kind,
          mimeType = null,
          sizeBytes = f.length().coerceAtLeast(128L),
          modifiedMillis = now,
          dateMillis = now,
          pageCount = pageCount,
          durationMs = durationMs,
        )
        store.upsertFromCrawl(listOf(rec))
        var id = -1L
        store.read { db ->
          db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", Crawler.VOLUME, rec.uri) { id = it.getLong(0) }
        }
        assertTrue(id > 0L)
        store.saveSegments(id, segments, FileState.UNDERSTOOD)
        return id
      }

      add(
        pagedPdf,
        FileKind.PDF,
        listOf(
          Segment(SegmentKind.CHUNK, Modality.TEXT, locStart = 1L, locEnd = 1L, text = p1),
          Segment(SegmentKind.CHUNK, Modality.TEXT, locStart = 2L, locEnd = 2L, text = p2),
          Segment(SegmentKind.CHUNK, Modality.TEXT, locStart = 3L, locEnd = 3L, text = p3),
          Segment(SegmentKind.CHUNK, Modality.TEXT, locStart = 4L, locEnd = 4L, text = p4),
          Segment(SegmentKind.CHUNK, Modality.TEXT, locStart = 5L, locEnd = 5L, text = p5),
        ),
        pageCount = 5,
      )

      add(
        voiceNote,
        FileKind.AUDIO,
        listOf(
          Segment(SegmentKind.TRANSCRIPT, Modality.TEXT, locStart = 0L, locEnd = 35_000L, text = a1),
          Segment(SegmentKind.TRANSCRIPT, Modality.TEXT, locStart = 40_000L, locEnd = 75_000L, text = a2),
          Segment(SegmentKind.TRANSCRIPT, Modality.TEXT, locStart = 120_000L, locEnd = 165_000L, text = a3),
          Segment(SegmentKind.TRANSCRIPT, Modality.TEXT, locStart = 180_000L, locEnd = 210_000L, text = a4),
        ),
        durationMs = 210_000L,
      )

      add(
        plainDoc,
        FileKind.DOCUMENT,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Short plain text note without page numbers or duration.")),
      )

      val secretId = add(
        secretPdf,
        FileKind.PDF,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, locStart = 1L, locEnd = 1L, text = "TOP_SECRET_NEVER_LEAK")),
        pageCount = 1,
      )
      store.setMarked(secretId, true)

      add(
        excludedDoc,
        FileKind.DOCUMENT,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "EXCLUDED_BY_MCP_RULE_NEVER_LEAK")),
      )
    } finally {
      store.close()
    }

    return Fixture(
      dataDir = dataDir,
      rootDir = rootDir,
      pagedPdf = pagedPdf,
      voiceNote = voiceNote,
      plainDoc = plainDoc,
      secretPdf = secretPdf,
      excludedDoc = excludedDoc,
      expectedPdfFullText = listOf(p1, p2, p3, p4, p5).joinToString("\n\n") { it.trim() },
      expectedAudioFullText = listOf(a1, a2, a3, a4).joinToString("\n\n") { it.trim() },
    )
  }

  private fun callExcerpt(handler: McpProtocolHandler, args: JSONObject, id: Int = 1): JSONObject {
    val req = JSONObject()
      .put("jsonrpc", "2.0")
      .put("id", id)
      .put("method", "tools/call")
      .put("params", JSONObject().put("name", McpProtocolHandler.TOOL_READ_EXCERPT).put("arguments", args))
    return handler.handleRequest(req)!!
  }

  private fun runCli(backend: StandaloneMcpBackend, vararg args: String): Triple<Int, String, String> {
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val code = McpCli.execute(
      args = args.toList(),
      backend = backend,
      out = PrintStream(out, true, Charsets.UTF_8),
      err = PrintStream(err, true, Charsets.UTF_8),
    )
    return Triple(code, out.toString(Charsets.UTF_8).trim(), err.toString(Charsets.UTF_8).trim())
  }

  @Test fun statelessCursorPaginationReconstructsFullDocumentWithAccurateMetadataAndHints() {
    val fx = seedFixture()
    val backend = StandaloneMcpBackend(fx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)

    // Verify tools/list advertises offset, page, and startSeconds cleanly
    val listResp = handler.handleRequest(JSONObject().put("jsonrpc", "2.0").put("id", 0).put("method", "tools/list"))!!
    val tools = listResp.getJSONObject("result").getJSONArray("tools")
    val excerptTool = (0 until tools.length()).map { tools.getJSONObject(it) }
      .first { it.getString("name") == McpProtocolHandler.TOOL_READ_EXCERPT }
    val props = excerptTool.getJSONObject("inputSchema").getJSONObject("properties")
    assertTrue(props.has("offset"))
    assertTrue(props.has("page"))
    assertTrue(props.has("startSeconds"))

    // Paginate through the entire PDF in 300-char slices and reconstruct exact text
    val reconstructed = StringBuilder()
    var cursor = 0
    var pagesRead = 0
    val expectedTotal = fx.expectedPdfFullText.length
    while (true) {
      val resp = callExcerpt(
        handler,
        JSONObject()
          .put("path", fx.pagedPdf.absolutePath)
          .put("maxChars", 300)
          .put("offset", cursor),
        id = pagesRead + 1,
      )
      assertFalse(resp.has("error"), "Unexpected error at cursor=$cursor: $resp")
      val payload = resp.getJSONObject("result").getJSONObject("structuredContent")
      assertEquals(cursor, payload.getInt("offset"))
      assertEquals(expectedTotal, payload.getInt("totalChars"))
      assertEquals(5, payload.getInt("totalPages"))
      assertFalse(payload.has("durationSeconds"))
      val slice = payload.getString("excerpt")
      assertEquals(slice.length, payload.getInt("charCount"))
      assertTrue(slice.length <= 300)
      reconstructed.append(slice)
      pagesRead++

      val hasMore = payload.getBoolean("hasMore")
      assertEquals(hasMore, payload.getBoolean("truncated"))
      if (hasMore) {
        val next = payload.getInt("nextOffset")
        assertEquals(cursor + slice.length, next)
        val hint = payload.getString("hint")
        assertTrue("offset=$next" in hint, "Expected offset=$next in hint: $hint")
        assertTrue("page" in hint, "Expected page hint for PDF: $hint")
        cursor = next
      } else {
        assertFalse(payload.has("nextOffset"), "Final page must omit nextOffset")
        assertFalse(payload.has("hint"), "Final page must omit hint")
        break
      }
      assertTrue(pagesRead < 20, "Infinite pagination guard triggered")
    }
    assertTrue(pagesRead >= 4, "Expected multi-page pagination, got $pagesRead slices")
    assertEquals(fx.expectedPdfFullText, reconstructed.toString())

    // Plain doc without pages/duration omits totalPages & durationSeconds
    val plainPayload = callExcerpt(handler, JSONObject().put("path", fx.plainDoc.absolutePath))
      .getJSONObject("result").getJSONObject("structuredContent")
    assertFalse(plainPayload.getBoolean("hasMore"))
    assertFalse(plainPayload.has("totalPages"))
    assertFalse(plainPayload.has("durationSeconds"))
    assertFalse(plainPayload.has("nextOffset"))
    assertFalse(plainPayload.has("hint"))
  }

  @Test fun pdfPageJumpAndAudioStartSecondsJumpWorkAndHandleBoundariesGracefully() {
    val fx = seedFixture()
    val backend = StandaloneMcpBackend(fx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)

    // 1. PDF page=3 jump starts cleanly at PAGE3_HEADER and supports continuation via nextOffset
    val p3Resp = callExcerpt(
      handler,
      JSONObject().put("path", fx.pagedPdf.absolutePath).put("page", 3).put("maxChars", 260),
    )
    val p3 = p3Resp.getJSONObject("result").getJSONObject("structuredContent")
    assertTrue(p3.getString("excerpt").startsWith("PAGE3_HEADER:"), "got: ${p3.getString("excerpt")}")
    assertEquals(fx.expectedPdfFullText.indexOf("PAGE3_HEADER:"), p3.getInt("offset"))
    assertTrue(p3.getBoolean("hasMore"))
    assertEquals(5, p3.getInt("totalPages"))

    // Continue from p3.nextOffset seamlessly
    val nextAfterP3 = callExcerpt(
      handler,
      JSONObject().put("path", fx.pagedPdf.absolutePath).put("offset", p3.getInt("nextOffset")).put("maxChars", 4000),
    ).getJSONObject("result").getJSONObject("structuredContent")
    assertTrue("PAGE4_HEADER:" in nextAfterP3.getString("excerpt"))
    assertTrue("PAGE5_HEADER:" in nextAfterP3.getString("excerpt"))
    assertFalse(nextAfterP3.getBoolean("hasMore"))

    // Out-of-range page=99 returns empty gracefully
    val p99 = callExcerpt(
      handler,
      JSONObject().put("path", fx.pagedPdf.absolutePath).put("page", 99),
    ).getJSONObject("result").getJSONObject("structuredContent")
    assertEquals("", p99.getString("excerpt"))
    assertEquals(0, p99.getInt("charCount"))
    assertFalse(p99.getBoolean("hasMore"))
    assertFalse(p99.has("nextOffset"))

    // Invalid page=0 returns JSON-RPC -32602
    val badPage = callExcerpt(handler, JSONObject().put("path", fx.pagedPdf.absolutePath).put("page", 0))
    assertEquals(McpProtocolHandler.ERR_INVALID_PARAMS, badPage.getJSONObject("error").getInt("code"))

    // 2. Audio startSeconds=45 hits the 40s..75s segment; startSeconds=120 hits 120s segment; durationSeconds=210
    val a45 = callExcerpt(
      handler,
      JSONObject().put("path", fx.voiceNote.absolutePath).put("startSeconds", 45),
    ).getJSONObject("result").getJSONObject("structuredContent")
    assertEquals(210, a45.getInt("durationSeconds"))
    assertFalse(a45.has("totalPages"))
    assertTrue(a45.getString("excerpt").startsWith("At forty seconds we review"), "got: ${a45.getString("excerpt")}")

    val a120 = callExcerpt(
      handler,
      JSONObject().put("path", fx.voiceNote.absolutePath).put("startSeconds", 120),
    ).getJSONObject("result").getJSONObject("structuredContent")
    assertTrue(a120.getString("excerpt").startsWith("At one hundred twenty seconds"), "got: ${a120.getString("excerpt")}")

    // Past-end startSeconds=999 returns empty gracefully
    val a999 = callExcerpt(
      handler,
      JSONObject().put("path", fx.voiceNote.absolutePath).put("startSeconds", 999),
    ).getJSONObject("result").getJSONObject("structuredContent")
    assertEquals("", a999.getString("excerpt"))
    assertFalse(a999.getBoolean("hasMore"))
  }

  @Test fun offsetPastEndNegativeOffsetAndQueryBackwardsCompatibilityWork() {
    val fx = seedFixture()
    val backend = StandaloneMcpBackend(fx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)

    // offset >= totalChars -> graceful empty slice, hasMore=false, no nextOffset/hint
    val pastEnd = callExcerpt(
      handler,
      JSONObject().put("path", fx.pagedPdf.absolutePath).put("offset", 999_999),
    ).getJSONObject("result").getJSONObject("structuredContent")
    assertEquals("", pastEnd.getString("excerpt"))
    assertEquals(fx.expectedPdfFullText.length, pastEnd.getInt("offset"))
    assertEquals(fx.expectedPdfFullText.length, pastEnd.getInt("totalChars"))
    assertFalse(pastEnd.getBoolean("hasMore"))
    assertFalse(pastEnd.getBoolean("truncated"))
    assertFalse(pastEnd.has("nextOffset"))
    assertFalse(pastEnd.has("hint"))

    // negative offset clamps cleanly to 0
    val neg = callExcerpt(
      handler,
      JSONObject().put("path", fx.pagedPdf.absolutePath).put("offset", -42).put("maxChars", 256),
    ).getJSONObject("result").getJSONObject("structuredContent")
    assertEquals(0, neg.getInt("offset"))
    assertTrue(neg.getString("excerpt").startsWith("PAGE1_HEADER:"))

    // query + maxChars backwards compatibility: centers on matching segment (PAGE5) and still exposes pagination metadata
    val qResp = callExcerpt(
      handler,
      JSONObject().put("path", fx.pagedPdf.absolutePath).put("query", "Warranty Terms INV-FINAL-99").put("maxChars", 256),
    ).getJSONObject("result").getJSONObject("structuredContent")
    assertTrue(qResp.getString("excerpt").startsWith("PAGE5_HEADER:"), "got: ${qResp.getString("excerpt")}")
    assertTrue(qResp.getBoolean("truncated"))
    assertTrue(qResp.getBoolean("hasMore"))
    assertEquals(256, qResp.getInt("nextOffset"))
    assertNotNull(qResp.optString("hint").takeIf { it.isNotBlank() })
  }

  @Test fun cliExcerptFlagsWorkStandaloneAndOverLoopbackAndPreservePrivacyGates() {
    val fx = seedFixture(mcpEnabled = true)
    val token = McpTokenStore(fx.dataDir).readOrCreate()
    val backend = StandaloneMcpBackend(fx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)
    val server = McpHttpServer(port = 0, tokenProvider = { token }, handler = handler).also { closeables += it }
    val port = server.start()
    SettingsStore(fx.dataDir).save(SettingsStore(fx.dataDir).load().copy(mcpPort = port))

    // 1. Standalone CLI --page 4 --max-chars 260 --json
    val (c1, o1, e1) = runCli(backend, "excerpt", fx.pagedPdf.absolutePath, "--page", "4", "--max-chars", "260", "--json")
    assertEquals(McpCli.EXIT_OK, c1, "stderr=$e1")
    val j1 = JSONObject(o1)
    assertTrue(j1.getString("excerpt").startsWith("PAGE4_HEADER:"))
    assertEquals(5, j1.getInt("totalPages"))
    assertTrue(j1.getBoolean("hasMore"))

    // 2. Standalone CLI --offset <nextOffset> --json
    val (c2, o2, e2) = runCli(backend, "excerpt", fx.pagedPdf.absolutePath, "--offset", j1.getInt("nextOffset").toString(), "--max-chars", "4000", "--json")
    assertEquals(McpCli.EXIT_OK, c2, "stderr=$e2")
    val j2 = JSONObject(o2)
    assertTrue("PAGE5_HEADER:" in j2.getString("excerpt"))
    assertFalse(j2.getBoolean("hasMore"))

    // 3. Standalone CLI --start-seconds 120 --json
    val (c3, o3, e3) = runCli(backend, "excerpt", fx.voiceNote.absolutePath, "--start-seconds", "120", "--json")
    assertEquals(McpCli.EXIT_OK, c3, "stderr=$e3")
    val j3 = JSONObject(o3)
    assertTrue(j3.getString("excerpt").startsWith("At one hundred twenty seconds"))
    assertEquals(210, j3.getInt("durationSeconds"))

    // 4. Human-readable CLI output shows char range & continuation hint when hasMore == true
    val (cHuman, oHuman, _) = runCli(backend, "excerpt", fx.pagedPdf.absolutePath, "--max-chars", "256")
    assertEquals(McpCli.EXIT_OK, cHuman)
    assertTrue("chars 0..256 of" in oHuman, "Unexpected human output:\n$oHuman")
    assertTrue("offset=256" in oHuman, "Expected continuation hint in human output:\n$oHuman")

    // 5. Loopback HTTP fast-path forwards --page, --offset, and --start-seconds cleanly
    val lbOut = ByteArrayOutputStream()
    val lbErr = ByteArrayOutputStream()
    val lbCode = McpCli.tryExecuteOverLoopback(
      listOf("excerpt", fx.pagedPdf.absolutePath, "--page", "2", "--max-chars", "260", "--json"),
      fx.dataDir,
      PrintStream(lbOut, true, Charsets.UTF_8),
      PrintStream(lbErr, true, Charsets.UTF_8),
    )
    assertEquals(McpCli.EXIT_OK, lbCode, "stderr=${lbErr.toString(Charsets.UTF_8)}")
    assertTrue(JSONObject(lbOut.toString(Charsets.UTF_8).trim()).getString("excerpt").startsWith("PAGE2_HEADER:"))

    // 6. Help advertises --offset, --page, --start-seconds; invalid --page 0 -> EXIT_USAGE
    val (_, helpOut, _) = runCli(backend, "--help")
    assertTrue("--offset" in helpOut && "--page" in helpOut && "--start-seconds" in helpOut)
    val (badCode, _, _) = runCli(backend, "excerpt", fx.pagedPdf.absolutePath, "--page", "0")
    assertEquals(McpCli.EXIT_USAGE, badCode)

    // 7. Privacy & security gates still refuse sensitive, excluded, unindexed, MCP OFF, and App Lock even with pagination params
    assertNull(backend.readExcerpt(fx.secretPdf.absolutePath, 1000, offset = 0, page = 1))
    assertNull(backend.readExcerpt(fx.excludedDoc.absolutePath, 1000, offset = 0))
    assertNull(backend.readExcerpt(File(tmpDir("unindexed"), "nope.txt").absolutePath, 1000, offset = 0))

    val rec = Passphrase.create("correct-horse-battery".toCharArray(), iterations = 1_000)
    PrivacyStore(fx.dataDir).save(PrivacySettings(lockEnabled = true, passphrase = rec))
    val lockedResp = callExcerpt(handler, JSONObject().put("path", fx.pagedPdf.absolutePath).put("page", 1))
    assertEquals(McpProtocolHandler.ERR_LOCKED, lockedResp.getJSONObject("error").getInt("code"))

    val offFx = seedFixture(mcpEnabled = false)
    val offBackend = StandaloneMcpBackend(offFx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val offHandler = McpProtocolHandler(offBackend)
    val offResp = callExcerpt(offHandler, JSONObject().put("path", offFx.pagedPdf.absolutePath).put("offset", 0))
    assertEquals(McpProtocolHandler.ERR_DISABLED, offResp.getJSONObject("error").getInt("code"))
  }
}
