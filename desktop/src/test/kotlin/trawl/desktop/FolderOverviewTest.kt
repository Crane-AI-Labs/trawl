package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.PrivacyRules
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
import kotlin.test.assertTrue
import org.json.JSONObject
import trawl.desktop.mcp.McpCli
import trawl.desktop.mcp.McpHttpServer
import trawl.desktop.mcp.McpPrivacy
import trawl.desktop.mcp.McpProtocolHandler
import trawl.desktop.mcp.McpTokenStore
import trawl.desktop.mcp.StandaloneMcpBackend
import trawl.desktop.privacy.Passphrase
import trawl.desktop.privacy.PrivacySettings
import trawl.desktop.privacy.PrivacyStore

/**
 * Verifies Track 1 deliverables:
 *  1. Canonical `FileKindFilter` singular/plural/natural aliases in MCP `trawl_search` & CLI `trawl search --kind`.
 *  2. `trawl_folder_overview` MCP tool + `trawl folder <path>` CLI (both standalone SQLite-only and loopback HTTP).
 *  3. Hard privacy & scope invariants: allow-list refusal, private-folder refusal, MCP OFF & App Lock refusal,
 *     zero sensitive/private-blurred leaks, `<= 120` char bounded snippets (including v8 zstd compressed text dual-read).
 */
class FolderOverviewTest {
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
    val allowedDir: File,
    val disallowedDir: File,
    val invoicesSub: File,
    val photosSub: File,
    val privateSub: File,
    val tEarliest: Long,
    val tLatest: Long,
  )

  private fun seedFixture(mcpEnabled: Boolean = true, restrictToAllowedOnly: Boolean = true): Fixture {
    val dataDir = tmpDir("trawl-fo-data")
    val allowedDir = tmpDir("trawl-fo-allowed")
    val disallowedDir = tmpDir("trawl-fo-disallowed")
    val invoicesSub = File(allowedDir, "Invoices 2026").apply { mkdirs() }
    val photosSub = File(allowedDir, "Site Photos").apply { mkdirs() }
    val privateSub = File(allowedDir, "PrivateVault").apply { mkdirs() }

    val tEarliest = Instant.parse("2025-01-10T08:00:00Z").toEpochMilli()
    val tMid = Instant.parse("2026-04-01T12:00:00Z").toEpochMilli()
    val tLatest = Instant.parse("2026-11-28T10:30:00Z").toEpochMilli()

    SettingsStore(dataDir).save(
      Settings(
        onboarded = true,
        folders = listOf(allowedDir.absolutePath, disallowedDir.absolutePath),
        mcpEnabled = mcpEnabled,
        mcpAllowedFolders = if (restrictToAllowedOnly) listOf(allowedDir.absolutePath) else null,
      ),
    )

    val store = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      fun add(f: File, rel: String, kind: FileKind, dateMs: Long, segments: List<Segment>): Long {
        f.parentFile?.mkdirs()
        if (!f.exists()) f.writeText("stub-${f.name}")
        val p = f.toPath().toAbsolutePath().normalize()
        val rec = CrawlRecord(
          volume = Crawler.VOLUME,
          mediaStoreId = Crawler.idOf(p),
          uri = p.toUri().toString(),
          relativePath = rel,
          name = f.name,
          kind = kind,
          mimeType = null,
          sizeBytes = f.length().coerceAtLeast(64L),
          modifiedMillis = dateMs,
          dateMillis = dateMs,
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

      // Visible files inside allowedDir
      val longOcr = "Kampala solar rooftop installation invoice #INV-9001 with inverter specs, battery bank pricing, " +
        "wiring schedule, commissioning checklist, and warranty terms that exceed one hundred and twenty characters easily."
      add(
        File(invoicesSub, "solar-inv-9001.pdf"),
        "Invoices 2026/",
        FileKind.PDF,
        tLatest,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = longOcr)),
      )
      add(
        File(invoicesSub, "panel-quote.docx"),
        "Invoices 2026/",
        FileKind.DOCUMENT,
        tMid,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Panel supplier quote for 24x 550W monocrystalline panels.")),
      )
      add(
        File(photosSub, "rooftop-array-01.jpg"),
        "Site Photos/",
        FileKind.IMAGE,
        tMid,
        listOf(Segment(SegmentKind.OCR, Modality.TEXT, text = "Site A Roof North Facing")),
      )
      add(
        File(photosSub, "wiring-screenshot.png"),
        "Site Photos/",
        FileKind.SCREENSHOT,
        tEarliest,
        listOf(Segment(SegmentKind.OCR, Modality.TEXT, text = "Inverter dashboard 4.8kW output")),
      )
      add(
        File(allowedDir, "site-walkthrough.m4a"),
        "",
        FileKind.AUDIO,
        tMid,
        listOf(Segment(SegmentKind.TRANSCRIPT, Modality.TEXT, text = "Walkthrough notes for the Kampala warehouse roof.")),
      )

      // Hidden/excluded files inside allowedDir (MUST NEVER appear in counts, dateRange, subfolders, or samples!)
      val tSecretFuture = Instant.parse("2026-12-31T23:59:59Z").toEpochMilli()
      val secretId = add(
        File(allowedDir, "secret-marked.pdf"),
        "",
        FileKind.PDF,
        tSecretFuture,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "CONFIDENTIAL_MARKED_SECRET")),
      )
      store.setMarked(secretId, true)

      add(
        File(privateSub, "private-medical.txt"),
        "PrivateVault/",
        FileKind.DOCUMENT,
        tSecretFuture,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "CONFIDENTIAL_PRIVATE_FOLDER")),
      )
      store.applyRules(PrivacyRules(privateFolders = setOf("PrivateVault"), markedFiles = store.rules.markedFiles))
      PrivacyStore(dataDir).save(
        PrivacySettings(rules = PrivacyRules(privateFolders = setOf("PrivateVault"), markedFiles = store.rules.markedFiles)),
      )

      val blurredId = add(
        File(allowedDir, "blurred-id-card.jpg"),
        "",
        FileKind.IMAGE,
        tSecretFuture,
        listOf(Segment(SegmentKind.OCR, Modality.TEXT, text = "CONFIDENTIAL_BLURRED_PASSPORT")),
      )
      store.saveLooksPrivate(blurredId, 0.96f)

      // Visible file inside disallowedDir (outside mcpAllowedFolders)
      add(
        File(disallowedDir, "unchecked-personal.txt"),
        "",
        FileKind.DOCUMENT,
        tLatest,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "UNCHECKED_FOLDER_CONTENT")),
      )
    } finally {
      store.close()
    }

    return Fixture(dataDir, allowedDir, disallowedDir, invoicesSub, photosSub, privateSub, tEarliest, tLatest)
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

  @Test fun mcpAndCliAcceptSingularAndPluralKindAliasesIdentically() {
    val fx = seedFixture(mcpEnabled = true)
    val backend = StandaloneMcpBackend(fx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)

    // MCP trawl_search accepts both singular ("photo", "doc", "screenshot", "audio") and plural ("photos", "documents")
    for ((kind, query, expectedName) in listOf(
      Triple("photo", "Roof", "rooftop-array-01.jpg"),
      Triple("photos", "Roof", "rooftop-array-01.jpg"),
      Triple("image", "Roof", "rooftop-array-01.jpg"),
      Triple("screenshot", "Inverter", "wiring-screenshot.png"),
      Triple("doc", "solar", "solar-inv-9001.pdf"),
      Triple("pdf", "solar", "solar-inv-9001.pdf"),
      Triple("recording", "walkthrough", "site-walkthrough.m4a"),
    )) {
      val req = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", 1)
        .put("method", "tools/call")
        .put(
          "params",
          JSONObject()
            .put("name", "trawl_search")
            .put("arguments", JSONObject().put("query", query).put("kind", kind)),
        )
      val resp = handler.handleRequest(req)!!
      assertFalse(resp.has("error"), "MCP rejected valid kind alias '$kind': $resp")
      val hits = resp.getJSONObject("result").getJSONObject("structuredContent").getJSONArray("results")
      val names = (0 until hits.length()).map { hits.getJSONObject(it).getString("name") }
      assertTrue(expectedName in names, "Expected $expectedName for kind='$kind', got $names")
    }

    // CLI trawl search --kind photo vs --kind photos produce identical results
    val (c1, o1, e1) = runCli(backend, "search", "Roof", "--kind", "photo", "--json")
    val (c2, o2, e2) = runCli(backend, "search", "Roof", "--kind", "photos", "--json")
    assertEquals(McpCli.EXIT_OK, c1, "stderr=$e1")
    assertEquals(McpCli.EXIT_OK, c2, "stderr=$e2")
    assertEquals(o1, o2, "Singular --kind photo and plural --kind photos must return identical JSON")

    // Invalid kind (and apps, which isn't an indexed-file kind) rejected cleanly
    val badReq = JSONObject()
      .put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call")
      .put("params", JSONObject().put("name", "trawl_search").put("arguments", JSONObject().put("query", "Roof").put("kind", "apps")))
    val badResp = handler.handleRequest(badReq)!!
    assertEquals(McpProtocolHandler.ERR_INVALID_PARAMS, badResp.getJSONObject("error").getInt("code"))
  }

  @Test fun folderOverviewReturnsAccurateCountsSubfoldersDateRangeAndBoundedSnippetsWithZeroLeaks() {
    val fx = seedFixture(mcpEnabled = true)
    val backend = StandaloneMcpBackend(fx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)

    val req = JSONObject()
      .put("jsonrpc", "2.0").put("id", 10).put("method", "tools/call")
      .put(
        "params",
        JSONObject()
          .put("name", McpProtocolHandler.TOOL_FOLDER_OVERVIEW)
          .put("arguments", JSONObject().put("folder", fx.allowedDir.absolutePath).put("limit", 25)),
      )
    val resp = handler.handleRequest(req)!!
    assertFalse(resp.has("error"), "Unexpected error: $resp")
    val result = resp.getJSONObject("result")
    assertFalse(result.getBoolean("isError"))

    val payload = result.getJSONObject("structuredContent")
    val rawText = payload.toString()

    // Zero leaks of sensitive, private-folder, blurred, or unchecked-folder data
    assertFalse("CONFIDENTIAL_" in rawText, "LEAK: confidential text returned")
    assertFalse("PrivateVault" in rawText, "LEAK: private subfolder name returned")
    assertFalse("secret-marked.pdf" in rawText)
    assertFalse("blurred-id-card.jpg" in rawText)
    assertFalse("unchecked-personal.txt" in rawText)

    assertEquals(fx.allowedDir.absolutePath, payload.getString("folder"))
    assertEquals(5, payload.getInt("totalVisibleFiles"))

    val counts = payload.getJSONObject("countsByKind")
    assertEquals(1, counts.getInt("pdf"))
    assertEquals(1, counts.getInt("document"))
    assertEquals(1, counts.getInt("photo"))
    assertEquals(1, counts.getInt("screenshot"))
    assertEquals(1, counts.getInt("audio"))

    // Date range excludes the 2026-12-31 secret files!
    val dr = payload.getJSONObject("dateRange")
    assertEquals(fx.tEarliest, dr.getLong("earliestMs"))
    assertEquals(fx.tLatest, dr.getLong("latestMs"))
    assertEquals("2025-01-10T08:00:00Z", dr.getString("earliestIso"))
    assertEquals("2026-11-28T10:30:00Z", dr.getString("latestIso"))

    // Immediate child subfolders decode percent-encoded spaces ("Invoices 2026", "Site Photos") and exclude PrivateVault
    val subs = payload.getJSONArray("subfolders")
    assertEquals(2, subs.length())
    val subMap = (0 until subs.length()).associate {
      val o = subs.getJSONObject(it)
      o.getString("name") to o.getInt("visibleFiles")
    }
    assertEquals(mapOf("Invoices 2026" to 2, "Site Photos" to 2), subMap)

    // Sample files include bounded snippets <= 120 chars (with dual-read from v8 zstd compressed text!)
    val samples = payload.getJSONArray("sampleFiles")
    assertEquals(5, samples.length())
    var sawTruncatedSolarSnippet = false
    for (i in 0 until samples.length()) {
      val s = samples.getJSONObject(i)
      val snip = s.optString("snippet")
      assertTrue(snip.isNotEmpty(), "Expected snippet for ${s.getString("name")}")
      assertTrue(snip.length <= McpPrivacy.FOLDER_SNIPPET_MAX_CHARS, "Snippet exceeded 120 chars (${snip.length}): $snip")
      if (s.getString("name") == "solar-inv-9001.pdf") {
        assertTrue(snip.startsWith("Kampala solar rooftop"))
        assertTrue(snip.endsWith("…"))
        sawTruncatedSolarSnippet = true
      }
    }
    assertTrue(sawTruncatedSolarSnippet)

    // Subfolder query works & short watched-root basename works too
    val subOverview = backend.folderOverview(fx.invoicesSub.absolutePath, limit = 10)
    assertNotNull(subOverview)
    assertEquals(2, subOverview.totalVisibleFiles)
    assertEquals(0, subOverview.subfolders.size)

    val byName = backend.folderOverview(fx.allowedDir.name, limit = 3)
    assertNotNull(byName)
    assertEquals(5, byName.totalVisibleFiles)
    assertEquals(3, byName.sampleFiles.size)

    // StandaloneMcpBackend.folderOverview MUST stay SQLite-only (zero vectors loaded!)
    assertEquals(0, backend.status().vectorsLoaded)
  }

  @Test fun folderOverviewEnforcesAllowListPrivateFoldersDisabledAndAppLock() {
    val fx = seedFixture(mcpEnabled = true, restrictToAllowedOnly = true)
    val backend = StandaloneMcpBackend(fx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)

    val outsideDir = tmpDir("trawl-fo-outside")
    val nestedInPrivate = File(fx.privateSub, "DeepSub").apply { mkdirs() }

    // Disallowed watched folder, unindexed outside folder, PrivateVault, and PrivateVault/DeepSub must ALL be refused uniformly!
    for (forbidden in listOf(
      fx.disallowedDir.absolutePath,
      outsideDir.absolutePath,
      fx.privateSub.absolutePath,
      nestedInPrivate.absolutePath,
      "${fx.allowedDir.absolutePath}/../${fx.disallowedDir.name}",
    )) {
      val req = JSONObject()
        .put("jsonrpc", "2.0").put("id", 20).put("method", "tools/call")
        .put("params", JSONObject().put("name", McpProtocolHandler.TOOL_FOLDER_OVERVIEW).put("arguments", JSONObject().put("folder", forbidden)))
      val resp = handler.handleRequest(req)!!
      val res = resp.getJSONObject("result")
      assertTrue(res.getBoolean("isError"), "Expected refusal for forbidden folder: $forbidden")
      assertEquals(McpProtocolHandler.MSG_FOLDER_INACCESSIBLE, res.getJSONArray("content").getJSONObject(0).getString("text"))

      val (code, out, err) = runCli(backend, "folder", forbidden, "--json")
      assertEquals(McpCli.EXIT_NOT_ACCESSIBLE, code, "CLI must refuse forbidden folder: $forbidden")
      assertEquals("", out)
      assertEquals(McpProtocolHandler.MSG_FOLDER_INACCESSIBLE, err)
    }

    // MCP OFF -> -32002 / EXIT_DISABLED
    val offFx = seedFixture(mcpEnabled = false)
    val offBackend = StandaloneMcpBackend(offFx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val offHandler = McpProtocolHandler(offBackend)
    val offReq = JSONObject()
      .put("jsonrpc", "2.0").put("id", 21).put("method", "tools/call")
      .put("params", JSONObject().put("name", McpProtocolHandler.TOOL_FOLDER_OVERVIEW).put("arguments", JSONObject().put("folder", offFx.allowedDir.absolutePath)))
    assertEquals(McpProtocolHandler.ERR_DISABLED, offHandler.handleRequest(offReq)!!.getJSONObject("error").getInt("code"))
    val (offCode, _, _) = runCli(offBackend, "folder", offFx.allowedDir.absolutePath, "--json")
    assertEquals(McpCli.EXIT_DISABLED, offCode)

    // App Lock enabled -> -32001 / EXIT_LOCKED
    val rec = Passphrase.create("correct-horse-battery".toCharArray(), iterations = 1_000)
    PrivacyStore(fx.dataDir).save(PrivacySettings(lockEnabled = true, passphrase = rec))
    val lockReq = JSONObject()
      .put("jsonrpc", "2.0").put("id", 22).put("method", "tools/call")
      .put("params", JSONObject().put("name", McpProtocolHandler.TOOL_FOLDER_OVERVIEW).put("arguments", JSONObject().put("folder", fx.allowedDir.absolutePath)))
    assertEquals(McpProtocolHandler.ERR_LOCKED, handler.handleRequest(lockReq)!!.getJSONObject("error").getInt("code"))
    val (lockCode, _, _) = runCli(backend, "folder", fx.allowedDir.absolutePath, "--json")
    assertEquals(McpCli.EXIT_LOCKED, lockCode)
  }

  @Test fun cliFolderSubcommandWorksStandaloneAndOverLoopbackHttp() {
    assertTrue(MainDispatch.isDirectCli(arrayOf("folder", "/tmp/test", "--json")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("folder", "/tmp/test", "--limit", "10")))

    val fx = seedFixture(mcpEnabled = true)
    val token = McpTokenStore(fx.dataDir).readOrCreate()
    val backend = StandaloneMcpBackend(fx.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)
    val server = McpHttpServer(port = 0, tokenProvider = { token }, handler = handler).also { closeables += it }
    val port = server.start()

    // Save ephemeral loopback port into settings so tryExecuteOverLoopback connects to our live test HTTP server
    val curSettings = SettingsStore(fx.dataDir).load()
    SettingsStore(fx.dataDir).save(curSettings.copy(mcpPort = port))

    // 1. Standalone CLI JSON + Human output
    val (cJson, oJson, eJson) = runCli(backend, "folder", fx.allowedDir.absolutePath, "--limit", "10", "--json")
    assertEquals(McpCli.EXIT_OK, cJson, "stderr=$eJson")
    assertEquals(5, JSONObject(oJson).getInt("totalVisibleFiles"))

    val (cHuman, oHuman, eHuman) = runCli(backend, "folder", fx.allowedDir.absolutePath)
    assertEquals(McpCli.EXIT_OK, cHuman, "stderr=$eHuman")
    assertTrue("5 visible file(s)" in oHuman, "Unexpected human output:\n$oHuman")
    assertTrue("Invoices 2026 (2)" in oHuman, "Unexpected human output:\n$oHuman")
    assertTrue("solar-inv-9001.pdf" in oHuman, "Unexpected human output:\n$oHuman")

    // 2. Loopback HTTP fast-path for `trawl folder <path> --json` and human mode + `trawl search --kind photo`
    val lbOut = ByteArrayOutputStream()
    val lbErr = ByteArrayOutputStream()
    val lbCode = McpCli.tryExecuteOverLoopback(
      listOf("folder", fx.allowedDir.absolutePath, "--limit", "10", "--json"),
      fx.dataDir,
      PrintStream(lbOut, true, Charsets.UTF_8),
      PrintStream(lbErr, true, Charsets.UTF_8),
    )
    assertEquals(McpCli.EXIT_OK, lbCode, "stderr=${lbErr.toString(Charsets.UTF_8)}")
    assertEquals(5, JSONObject(lbOut.toString(Charsets.UTF_8).trim()).getInt("totalVisibleFiles"))

    val lbSearchOut = ByteArrayOutputStream()
    val lbSearchErr = ByteArrayOutputStream()
    val lbSearchCode = McpCli.tryExecuteOverLoopback(
      listOf("search", "Roof", "--kind", "photo", "--json"),
      fx.dataDir,
      PrintStream(lbSearchOut, true, Charsets.UTF_8),
      PrintStream(lbSearchErr, true, Charsets.UTF_8),
    )
    assertEquals(McpCli.EXIT_OK, lbSearchCode, "stderr=${lbSearchErr.toString(Charsets.UTF_8)}")
    assertEquals(1, JSONObject(lbSearchOut.toString(Charsets.UTF_8).trim()).getInt("count"))

    // 3. Help mentions `trawl folder`
    val (hCode, hOut, _) = runCli(backend, "--help")
    assertEquals(McpCli.EXIT_OK, hCode)
    assertTrue("trawl folder" in hOut)
  }
}
