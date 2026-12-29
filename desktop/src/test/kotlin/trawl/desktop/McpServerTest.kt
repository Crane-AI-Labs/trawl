package trawl.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.FileKind
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.PrivacyRules
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import trawl.desktop.mcp.McpCli
import trawl.desktop.mcp.McpConfig
import trawl.desktop.mcp.McpHttpServer
import trawl.desktop.mcp.McpProtocolHandler
import trawl.desktop.mcp.McpStdioServer
import trawl.desktop.mcp.McpTokenStore
import trawl.desktop.mcp.StandaloneMcpBackend
import trawl.desktop.privacy.Passphrase
import trawl.desktop.privacy.PrivacySettings
import trawl.desktop.privacy.PrivacyStore
import trawl.desktop.privacy.Purpose

/**
 * Comprehensive verification suite for Trawl Desktop's opt-in Local MCP Server:
 *  - MCP JSON-RPC 2.0 protocol (`initialize`, `tools/list`, `ping`, notifications, all 4 read-only tools)
 *  - Pure `stdio` transport (`StandaloneMcpBackend` + `IndexStore.openReadOnly`, zero sockets)
 *  - Optional loopback-only HTTP transport (`127.0.0.1`, `0600` 256-bit Bearer token, token rotation, anti-DNS-rebinding `Host`/`Origin`)
 *  - Disabled-by-default refusal (`-32002`) and zero open sockets/tokens when OFF
 *  - App Lock refusal (`-32001`) in both standalone `stdio` and live HTTP modes
 *  - Zero leakage of sensitive-marked, private-folder, or private-blurred (`looksPrivate >= 0.9`) files across all 4 tools
 */
class McpServerTest {
  private val dirs = ArrayList<File>()
  private val closeables = ArrayList<AutoCloseable>()

  private fun tmpDir(prefix: String): File = Files.createTempDirectory(prefix).toFile().canonicalFile.also { dirs += it }

  @AfterTest fun cleanUp() {
    closeables.reversed().forEach { runCatching { it.close() } }
    closeables.clear()
    dirs.forEach { it.deleteRecursively() }
    dirs.clear()
  }

  private fun unitVec(axis: Int, secondary: Int = -1, secWeight: Float = 0f): FloatArray {
    val v = FloatArray(Fp16.DIM)
    v[axis] = 1f
    if (secondary >= 0) {
      v[secondary] = secWeight
      var sumSq = 0.0
      for (x in v) sumSq += x * x
      val inv = (1.0 / kotlin.math.sqrt(sumSq)).toFloat()
      for (i in v.indices) v[i] *= inv
    }
    return v
  }

  private data class SeededCorpus(
    val dataDir: File,
    val rootDir: File,
    val invoicePdf: File,
    val budgetDoc: File,
    val receiptShot: File,
    val voiceNote: File,
    val secretMarkedDoc: File,
    val privateFolderDoc: File,
    val privateBlurredPhoto: File,
    val unindexedFile: File,
  )

  private fun seedCorpus(mcpEnabled: Boolean = true): SeededCorpus {
    val dataDir = tmpDir("trawl-mcp-data")
    val rootDir = tmpDir("trawl-mcp-root")
    val privateSub = File(rootDir, "PrivateVault").apply { mkdirs() }
    val outsideDir = tmpDir("trawl-mcp-outside")

    val invoicePdf = File(rootDir, "q3-invoice.pdf").apply { writeText("pdf-stub") }
    val budgetDoc = File(rootDir, "q3-budget.txt").apply { writeText("budget-stub") }
    val receiptShot = File(rootDir, "wifi-screenshot.png").apply { writeText("png-stub") }
    val voiceNote = File(rootDir, "rent-voice-note.m4a").apply { writeText("m4a-stub") }
    val secretMarkedDoc = File(rootDir, "secret-tax-return.pdf").apply { writeText("secret-stub") }
    val privateFolderDoc = File(privateSub, "medical-record.txt").apply { writeText("med-stub") }
    val privateBlurredPhoto = File(rootDir, "blurred-private-photo.jpg").apply { writeText("jpg-stub") }
    val unindexedFile = File(outsideDir, "not-in-trawl.txt").apply { writeText("NEVER READ THIS OUTSIDE INDEX") }

    val now = ZonedDateTime.of(2026, 11, 27, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
    val twoYearsAgo = ZonedDateTime.of(2024, 3, 15, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    SettingsStore(dataDir).save(
      Settings(
        onboarded = true,
        folders = listOf(rootDir.absolutePath),
        mcpEnabled = mcpEnabled,
      ),
    )

    val store = IndexStore.open(File(dataDir, "index"), log = {})
    try {
      fun add(
        f: File,
        rel: String,
        kind: FileKind,
        dateMs: Long,
        segments: List<Segment>,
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
          sizeBytes = f.length().coerceAtLeast(100L),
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

      // 1. Ordinary PDF with multi-chunk text + semantic vector on axis 0
      val longChunk = "Quarterly solar invoice total 4820 USD for Kampala warehouse equipment. " + "Line item details. ".repeat(40)
      add(
        invoicePdf,
        "",
        FileKind.PDF,
        now,
        listOf(
          Segment(SegmentKind.CHUNK, Modality.TEXT, locStart = 1L, text = longChunk, vector = unitVec(0)),
          Segment(SegmentKind.CHUNK, Modality.TEXT, locStart = 2L, text = "Payment terms net 30 days. Reference INV-2026-09.", vector = unitVec(0, 1, 0.1f)),
        ),
      )

      // 2. Ordinary document with vector close to invoicePdf (for trawl_find_similar) + older date
      add(
        budgetDoc,
        "",
        FileKind.DOCUMENT,
        twoYearsAgo,
        listOf(
          Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Annual solar budget forecast and warehouse invoice summary.", vector = unitVec(0, 1, 0.25f)),
        ),
      )

      // 3. Ordinary screenshot with OCR text + distinct vector
      add(
        receiptShot,
        "",
        FileKind.SCREENSHOT,
        now,
        listOf(
          Segment(SegmentKind.OCR, Modality.TEXT, text = "HomeNet-5G WiFi password blue-teapot-72", vector = unitVec(2)),
        ),
      )

      // 4. Ordinary audio voice note with transcript + momentMs locator
      add(
        voiceNote,
        "",
        FileKind.AUDIO,
        now,
        listOf(
          Segment(SegmentKind.TRANSCRIPT, Modality.TEXT, locStart = 42_000L, locEnd = 58_000L, text = "Reminder that the apartment rent is due on Friday morning.", vector = unitVec(3)),
        ),
      )

      // 5. Manually marked sensitive PDF with matching words & vector on axis 0 (MUST NEVER LEAK)
      val secretId = add(
        secretMarkedDoc,
        "",
        FileKind.PDF,
        now,
        listOf(
          Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Quarterly solar invoice secret tax filing CONFIDENTIAL_TOKEN_ALPHA", vector = unitVec(0, 1, 0.05f)),
        ),
      )
      store.setMarked(secretId, true)

      // 6. File inside a private folder with matching words & vector on axis 0 (MUST NEVER LEAK)
      add(
        privateFolderDoc,
        "PrivateVault/",
        FileKind.DOCUMENT,
        now,
        listOf(
          Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Quarterly solar invoice private medical record CONFIDENTIAL_TOKEN_BETA", vector = unitVec(0, 1, 0.08f)),
        ),
      )
      store.applyRules(PrivacyRules(privateFolders = setOf("PrivateVault"), markedFiles = store.rules.markedFiles))

      // 7. Private-blurred photo (`looks_private = 0.95f >= 0.9f`) with matching OCR & vector on axis 0 (MUST NEVER LEAK)
      val blurredId = add(
        privateBlurredPhoto,
        "",
        FileKind.IMAGE,
        now,
        listOf(
          Segment(SegmentKind.IMAGE, Modality.IMAGE, vector = unitVec(0, 1, 0.03f)),
          Segment(SegmentKind.OCR, Modality.TEXT, text = "Quarterly solar invoice CONFIDENTIAL_BLURRED_GAMMA"),
        ),
      )
      store.saveLooksPrivate(blurredId, 0.95f)

      // Add orthogonal unrelated files so z-score scaling in Searcher.similar puts axis-0 neighbors well above Z_GATE
      for (i in 4..45) {
        val filler = File(rootDir, "filler-$i.txt").apply { writeText("filler") }
        add(
          filler,
          "",
          FileKind.DOCUMENT,
          twoYearsAgo,
          listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "Unrelated archival memo number $i.", vector = unitVec(i))),
        )
      }
    } finally {
      store.close()
    }

    return SeededCorpus(
      dataDir = dataDir,
      rootDir = rootDir,
      invoicePdf = invoicePdf,
      budgetDoc = budgetDoc,
      receiptShot = receiptShot,
      voiceNote = voiceNote,
      secretMarkedDoc = secretMarkedDoc,
      privateFolderDoc = privateFolderDoc,
      privateBlurredPhoto = privateBlurredPhoto,
      unindexedFile = unindexedFile,
    )
  }

  private fun sendStdio(handler: McpProtocolHandler, vararg requests: JSONObject): List<JSONObject> {
    val input = requests.joinToString("\n", postfix = "\n") { it.toString() }.toByteArray(Charsets.UTF_8)
    val output = ByteArrayOutputStream()
    McpStdioServer(handler).serve(ByteArrayInputStream(input), output)
    return output.toString(Charsets.UTF_8)
      .lineSequence()
      .filter { it.isNotBlank() }
      .map { JSONObject(it) }
      .toList()
  }

  private fun rpc(id: Int, method: String, params: JSONObject = JSONObject()): JSONObject =
    JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params)

  private fun toolCall(id: Int, name: String, args: JSONObject = JSONObject()): JSONObject =
    rpc(id, "tools/call", JSONObject().put("name", name).put("arguments", args))

  private data class RawHttpResponse(val status: Int, val headers: Map<String, String>, val body: String)

  private fun rawHttpPost(
    port: Int,
    path: String = "/mcp",
    method: String = "POST",
    host: String = "127.0.0.1:$port",
    origin: String? = null,
    bearerToken: String? = null,
    body: String = "",
  ): RawHttpResponse {
    Socket("127.0.0.1", port).use { sock ->
      sock.soTimeout = 5000
      val bodyBytes = body.toByteArray(Charsets.UTF_8)
      val req = buildString {
        append("$method $path HTTP/1.1\r\n")
        append("Host: $host\r\n")
        if (origin != null) append("Origin: $origin\r\n")
        if (bearerToken != null) append("Authorization: Bearer $bearerToken\r\n")
        append("Content-Type: application/json\r\n")
        append("Content-Length: ${bodyBytes.size}\r\n")
        append("Connection: close\r\n\r\n")
      }
      val out = sock.getOutputStream()
      out.write(req.toByteArray(Charsets.US_ASCII))
      out.write(bodyBytes)
      out.flush()

      val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
      val statusLine = reader.readLine() ?: error("empty HTTP response")
      val status = statusLine.split(' ')[1].toInt()
      val headers = LinkedHashMap<String, String>()
      while (true) {
        val line = reader.readLine() ?: break
        if (line.isEmpty()) break
        val c = line.indexOf(':')
        if (c > 0) headers[line.substring(0, c).trim().lowercase()] = line.substring(c + 1).trim()
      }
      val rest = reader.readText()
      return RawHttpResponse(status, headers, rest)
    }
  }

  @Test fun stdioInitializeToolsListAndAllFourReadOnlyToolsWorkWithZeroPrivateLeaks() {
    val corpus = seedCorpus(mcpEnabled = true)
    val fixedNow = ZonedDateTime.of(2026, 11, 27, 18, 0, 0, 0, ZoneOffset.UTC)
    val backend = StandaloneMcpBackend(corpus.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend, clock = { fixedNow })

    val responses = sendStdio(
      handler,
      rpc(1, "initialize", JSONObject().put("protocolVersion", "2024-11-05")),
      JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), // notification -> NO response
      rpc(2, "ping"),
      rpc(3, "tools/list"),
      toolCall(4, "trawl_search", JSONObject().put("query", "solar invoice").put("kind", "all").put("limit", 20)),
      toolCall(5, "trawl_search", JSONObject().put("query", "solar invoice").put("dateRange", "today").put("limit", 10)),
      toolCall(6, "trawl_search", JSONObject().put("query", "apartment Friday").put("kind", "audio").put("limit", 5)),
      toolCall(7, "trawl_find_similar", JSONObject().put("path", corpus.invoicePdf.absolutePath).put("limit", 8)),
      toolCall(8, "trawl_read_excerpt", JSONObject().put("path", corpus.invoicePdf.absolutePath).put("maxChars", 256)),
      toolCall(9, "trawl_status"),
    )

    // 9 id'd requests -> exactly 9 responses (notification produced none).
    assertEquals(9, responses.size)

    // 1. initialize
    val initRes = responses[0].getJSONObject("result")
    assertEquals("2024-11-05", initRes.getString("protocolVersion"))
    assertEquals("trawl", initRes.getJSONObject("serverInfo").getString("name"))

    // 2. ping
    assertEquals(2, responses[1].getInt("id"))
    assertTrue(responses[1].has("result"))

    // 3. tools/list: strictly 5 read-only tools
    val tools = responses[2].getJSONObject("result").getJSONArray("tools")
    val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet()
    assertEquals(setOf("trawl_search", "trawl_find_similar", "trawl_read_excerpt", "trawl_folder_overview", "trawl_status"), names)
    for (i in 0 until tools.length()) {
      val ann = tools.getJSONObject(i).getJSONObject("annotations")
      assertTrue(ann.getBoolean("readOnlyHint"))
      assertFalse(ann.getBoolean("destructiveHint"))
    }

    // 4. trawl_search: finds ordinary invoice & budget, NEVER leaks sensitive/private-folder/blurred files
    val searchPayload = responses[3].getJSONObject("result").getJSONObject("structuredContent")
    val searchHits = searchPayload.getJSONArray("results")
    val searchNames = (0 until searchHits.length()).map { searchHits.getJSONObject(it).getString("name") }
    assertTrue(corpus.invoicePdf.name in searchNames, "expected invoice in $searchNames")
    assertTrue(corpus.budgetDoc.name in searchNames, "expected budget in $searchNames")
    assertFalse(corpus.secretMarkedDoc.name in searchNames, "LEAK: sensitive-marked file returned")
    assertFalse(corpus.privateFolderDoc.name in searchNames, "LEAK: private-folder file returned")
    assertFalse(corpus.privateBlurredPhoto.name in searchNames, "LEAK: private-blurred file returned")
    val rawSearchStr = responses[3].toString()
    assertFalse("CONFIDENTIAL_" in rawSearchStr, "LEAK: confidential snippet leaked")
    val invoiceHit = (0 until searchHits.length()).map { searchHits.getJSONObject(it) }.first { it.getString("name") == corpus.invoicePdf.name }
    val budgetHit = (0 until searchHits.length()).map { searchHits.getJSONObject(it) }.first { it.getString("name") == corpus.budgetDoc.name }
    assertEquals(corpus.invoicePdf.absolutePath, invoiceHit.getString("path"))
    assertEquals("pdf", invoiceHit.getString("kind"))
    assertTrue(invoiceHit.getLong("sizeBytes") > 0L)
    assertTrue(invoiceHit.getLong("modifiedMs") > 0L)
    assertEquals("words", invoiceHit.getString("matchReason"))
    assertTrue(budgetHit.optString("snippet").contains("invoice", ignoreCase = true), "expected body snippet for budgetDoc: $budgetHit")

    // 5. trawl_search with dateRange="today" filters out 2-year-old budgetDoc
    val todayHits = responses[4].getJSONObject("result").getJSONObject("structuredContent").getJSONArray("results")
    val todayNames = (0 until todayHits.length()).map { todayHits.getJSONObject(it).getString("name") }
    assertTrue(corpus.invoicePdf.name in todayNames)
    assertFalse(corpus.budgetDoc.name in todayNames, "old file must be excluded by dateRange=today")

    // 6. trawl_search audio transcript returns momentMs interpolated within [42_000, 58_000]
    val audioHits = responses[5].getJSONObject("result").getJSONObject("structuredContent").getJSONArray("results")
    assertEquals(1, audioHits.length())
    val audioHit = audioHits.getJSONObject(0)
    assertEquals(corpus.voiceNote.name, audioHit.getString("name"))
    val momentMs = audioHit.getLong("momentMs")
    assertTrue(momentMs in 42_000L..58_000L, "expected momentMs in [42000, 58000], got $momentMs")

    // 7. trawl_find_similar returns budgetDoc (closest vector) and ZERO sensitive/private-folder/blurred neighbors
    val simPayload = responses[6].getJSONObject("result").getJSONObject("structuredContent")
    assertEquals(corpus.invoicePdf.absolutePath, simPayload.getString("seedPath"))
    val simHits = simPayload.getJSONArray("results")
    val simNames = (0 until simHits.length()).map { simHits.getJSONObject(it).getString("name") }
    assertTrue(corpus.budgetDoc.name in simNames, "expected budgetDoc similar to invoicePdf, got $simNames")
    assertFalse(corpus.secretMarkedDoc.name in simNames, "LEAK: sensitive-marked neighbor returned")
    assertFalse(corpus.privateFolderDoc.name in simNames, "LEAK: private-folder neighbor returned")
    assertFalse(corpus.privateBlurredPhoto.name in simNames, "LEAK: private-blurred neighbor returned")

    // 8. trawl_read_excerpt returns bounded text (<= 256 chars) with truncated=true
    val excerptPayload = responses[7].getJSONObject("result").getJSONObject("structuredContent")
    assertEquals(corpus.invoicePdf.absolutePath, excerptPayload.getString("path"))
    assertTrue(excerptPayload.getBoolean("truncated"))
    assertTrue(excerptPayload.getString("excerpt").length <= 256)
    assertTrue(excerptPayload.getString("excerpt").contains("Quarterly solar invoice"))

    // 9. trawl_status returns visible counts (excluding the 3 private files), watched roots, zero sensitive names
    val statusPayload = responses[8].getJSONObject("result").getJSONObject("structuredContent")
    val statusText = responses[8].toString()
    assertFalse(corpus.secretMarkedDoc.name in statusText)
    assertFalse(corpus.privateFolderDoc.name in statusText)
    assertFalse(corpus.privateBlurredPhoto.name in statusText)
    assertFalse("PrivateVault" in statusText)
    assertEquals(46, statusPayload.getInt("totalVisibleFiles")) // 4 ordinary + 42 fillers; 3 private excluded
    assertTrue(statusPayload.getJSONObject("privacy").getBoolean("excludesPrivateFiles"))
    assertTrue(statusPayload.getJSONObject("privacy").getBoolean("readOnly"))
    val roots = statusPayload.getJSONArray("watchedRoots")
    assertEquals(1, roots.length())
    assertEquals(corpus.rootDir.absolutePath, roots.getString(0))
  }

  @Test fun readExcerptAndFindSimilarRefuseUnindexedSensitiveAndPrivateBlurredPaths() {
    val corpus = seedCorpus(mcpEnabled = true)
    val backend = StandaloneMcpBackend(corpus.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)

    val forbiddenPaths = listOf(
      corpus.unindexedFile.absolutePath,
      corpus.secretMarkedDoc.absolutePath,
      corpus.privateFolderDoc.absolutePath,
      corpus.privateBlurredPhoto.absolutePath,
    )

    val calls = ArrayList<JSONObject>()
    var id = 1
    for (p in forbiddenPaths) {
      calls += toolCall(id++, "trawl_read_excerpt", JSONObject().put("path", p))
      calls += toolCall(id++, "trawl_find_similar", JSONObject().put("path", p))
    }

    val responses = sendStdio(handler, *calls.toTypedArray())
    assertEquals(forbiddenPaths.size * 2, responses.size)
    for (resp in responses) {
      val res = resp.getJSONObject("result")
      assertTrue(res.getBoolean("isError"), "Expected refusal for forbidden path: $resp")
      val msg = res.getJSONArray("content").getJSONObject(0).getString("text")
      assertEquals(McpProtocolHandler.MSG_FILE_INACCESSIBLE, msg)
      assertFalse("NEVER READ THIS" in resp.toString())
      assertFalse("CONFIDENTIAL_" in resp.toString())
    }
  }

  @Test fun disabledByDefaultRefusesToolCallsAndOpensZeroSockets() {
    // 1. Default Settings has mcpEnabled = false and round-trips cleanly.
    val settingsDir = tmpDir("trawl-mcp-settings")
    val store = SettingsStore(settingsDir)
    assertFalse(Settings().mcpEnabled)
    assertFalse(store.load().mcpEnabled)
    val enabled = Settings(onboarded = true, mcpEnabled = true, mcpPort = 39123)
    store.save(enabled)
    assertEquals(enabled, store.load())

    // 2. Standalone stdio refuses all tool calls with -32002 when mcpEnabled = false.
    val corpus = seedCorpus(mcpEnabled = false)
    val backend = StandaloneMcpBackend(corpus.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)

    val responses = sendStdio(
      handler,
      rpc(1, "initialize", JSONObject().put("protocolVersion", "2025-03-26")),
      toolCall(2, "trawl_search", JSONObject().put("query", "invoice")),
      toolCall(3, "trawl_status"),
    )
    assertTrue(responses[0].has("result"))
    assertEquals(McpProtocolHandler.ERR_DISABLED, responses[1].getJSONObject("error").getInt("code"))
    assertEquals(McpProtocolHandler.ERR_DISABLED, responses[2].getJSONObject("error").getInt("code"))

    // 3. AppController with default Settings opens ZERO HTTP server and creates ZERO mcp-token file.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val appData = tmpDir("trawl-mcp-app-off")
    val controller = AppController(appData, Platform.UserFolders(tmpDir("p"), tmpDir("d"), tmpDir("dl")), logSink = {}, scope = scope)
    closeables += AutoCloseable { controller.close(); scope.cancel() }
    assertFalse(controller.settings.value.mcpEnabled)
    assertFalse(controller.mcp.value.enabled)
    assertFalse(controller.mcp.value.httpRunning)
    assertFalse(File(appData, McpTokenStore.FILE_NAME).exists())
  }

  @Test fun appLockRefusesToolCallsInStdioModeWhenLockEnabledOnDisk() {
    val corpus = seedCorpus(mcpEnabled = true)
    // Enable App Lock on disk in privacy.json
    val record = Passphrase.create("correct-horse-battery".toCharArray(), iterations = 1_000)
    PrivacyStore(corpus.dataDir).save(PrivacySettings(lockEnabled = true, passphrase = record))

    val backend = StandaloneMcpBackend(corpus.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)

    val responses = sendStdio(
      handler,
      toolCall(1, "trawl_search", JSONObject().put("query", "invoice")),
      toolCall(2, "trawl_read_excerpt", JSONObject().put("path", corpus.invoicePdf.absolutePath)),
      toolCall(3, "trawl_find_similar", JSONObject().put("path", corpus.invoicePdf.absolutePath)),
      toolCall(4, "trawl_status"),
    )
    assertEquals(4, responses.size)
    for (resp in responses) {
      val err = resp.getJSONObject("error")
      assertEquals(McpProtocolHandler.ERR_LOCKED, err.getInt("code"))
      assertEquals(McpProtocolHandler.MSG_LOCKED, err.getString("message"))
    }
  }

  @Test fun loopbackHttpEnforcesBearerAuthTokenRotationOriginAndHostAntiDnsRebindingAndAppLock() {
    val corpus = seedCorpus(mcpEnabled = true)
    val tokenStore = McpTokenStore(corpus.dataDir)
    val initialToken = tokenStore.readOrCreate()
    assertEquals(McpTokenStore.TOKEN_HEX_LENGTH, initialToken.length)
    assertTrue(McpTokenStore.isValidFormat(initialToken))

    if (Platform.os != Os.WINDOWS) {
      val perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(tokenStore.file.toPath()))
      assertEquals("rw-------", perms, "mcp-token must have 0600 permissions")
    }

    var activeToken = initialToken
    val backend = StandaloneMcpBackend(corpus.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val handler = McpProtocolHandler(backend)
    val server = McpHttpServer(port = 0, tokenProvider = { activeToken }, handler = handler).also { closeables += it }
    val port = server.start()
    assertTrue(port > 0)

    val initBody = rpc(1, "initialize", JSONObject().put("protocolVersion", "2025-03-26")).toString()
    val statusBody = toolCall(2, "trawl_status").toString()
    val searchBody = toolCall(3, "trawl_search", JSONObject().put("query", "wifi password").put("kind", "screenshots")).toString()

    // 1. Missing Bearer token -> 401 Unauthorized
    val noAuth = rawHttpPost(port, body = initBody)
    assertEquals(401, noAuth.status)
    assertTrue(noAuth.headers["www-authenticate"]?.startsWith("Bearer") == true)

    // 2. Wrong Bearer token -> 401 Unauthorized
    val wrongAuth = rawHttpPost(port, bearerToken = "0".repeat(64), body = initBody)
    assertEquals(401, wrongAuth.status)

    // 3. DNS rebinding spoofed Host header -> 403 Forbidden (even with valid Bearer token!)
    val badHost1 = rawHttpPost(port, host = "evil.example:$port", bearerToken = activeToken, body = initBody)
    assertEquals(403, badHost1.status)
    val badHost2 = rawHttpPost(port, host = "127.0.0.1.evil.example:$port", bearerToken = activeToken, body = initBody)
    assertEquals(403, badHost2.status)

    // 4. DNS rebinding / CSRF non-localhost Origin -> 403 Forbidden (even with valid Bearer token!)
    val badOrigin1 = rawHttpPost(port, origin = "https://evil.example", bearerToken = activeToken, body = initBody)
    assertEquals(403, badOrigin1.status)
    val badOrigin2 = rawHttpPost(port, origin = "http://localhost.evil.example:$port", bearerToken = activeToken, body = initBody)
    assertEquals(403, badOrigin2.status)
    val badOrigin3 = rawHttpPost(port, origin = "null", bearerToken = activeToken, body = initBody)
    assertEquals(403, badOrigin3.status)

    // 5. Valid localhost Origin + valid Bearer token -> 200 OK
    val okInit = rawHttpPost(port, origin = "http://127.0.0.1:$port", bearerToken = activeToken, body = initBody)
    assertEquals(200, okInit.status)
    assertEquals("2025-03-26", JSONObject(okInit.body).getJSONObject("result").getString("protocolVersion"))

    // 6. Valid tool calls over HTTP
    val okSearch = rawHttpPost(port, bearerToken = activeToken, body = searchBody)
    assertEquals(200, okSearch.status)
    val hits = JSONObject(okSearch.body).getJSONObject("result").getJSONObject("structuredContent").getJSONArray("results")
    assertEquals(1, hits.length())
    assertEquals(corpus.receiptShot.name, hits.getJSONObject(0).getString("name"))

    // 7. Non-POST -> 405, wrong path -> 404, notification -> 202
    assertEquals(405, rawHttpPost(port, method = "GET", bearerToken = activeToken).status)
    assertEquals(404, rawHttpPost(port, path = "/secret", bearerToken = activeToken, body = initBody).status)
    val notifResp = rawHttpPost(port, bearerToken = activeToken, body = JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized").toString())
    assertEquals(202, notifResp.status)

    // 8. Token rotation: old token immediately rejected (401), new token succeeds (200)
    val rotatedToken = tokenStore.rotate()
    assertNotEquals(initialToken, rotatedToken)
    activeToken = rotatedToken
    assertEquals(401, rawHttpPost(port, bearerToken = initialToken, body = statusBody).status)
    assertEquals(200, rawHttpPost(port, bearerToken = rotatedToken, body = statusBody).status)
  }

  @Test fun appControllerLifecycleTogglesMcpServerRotatesTokenAndHonorsLiveAppLock() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val appData = tmpDir("trawl-mcp-ctrl")
    val docsDir = tmpDir("trawl-mcp-ctrl-docs")
    File(docsDir, "handbook.txt").writeText("Trawl local onboarding guide for engineers.")

    // Pick a free ephemeral port via settings so parallel test runs never collide with default 38411.
    val freePort = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.INET).use { ch ->
      ch.bind(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0))
      (ch.localAddress as java.net.InetSocketAddress).port
    }
    SettingsStore(appData).save(Settings(onboarded = true, folders = listOf(docsDir.absolutePath), mcpEnabled = false, mcpPort = freePort))

    val controller = AppController(appData, Platform.UserFolders(tmpDir("p"), tmpDir("d"), tmpDir("dl")), logSink = {}, scope = scope)
    closeables += AutoCloseable { controller.close(); scope.cancel() }

    // Initially OFF
    assertFalse(controller.mcp.value.enabled)
    assertFalse(controller.mcp.value.httpRunning)

    // Turn ON -> loopback HTTP starts and token is persisted 0600
    controller.setMcpEnabled(true)
    val stateOn = controller.mcp.value
    assertTrue(stateOn.enabled)
    assertTrue(stateOn.httpRunning)
    assertEquals(freePort, stateOn.port)
    assertTrue(McpTokenStore.isValidFormat(stateOn.token))

    // Wait for handbook.txt to be indexed
    val deadline = System.currentTimeMillis() + 20_000L
    while (System.currentTimeMillis() < deadline) {
      val resp = rawHttpPost(freePort, bearerToken = stateOn.token, body = toolCall(1, "trawl_search", JSONObject().put("query", "onboarding")).toString())
      if (resp.status == 200 && JSONObject(resp.body).getJSONObject("result").getJSONObject("structuredContent").getInt("count") >= 1) break
      Thread.sleep(100)
    }

    // Live App Lock enforcement: lock -> -32001; unlock -> 200 OK results
    assertEquals(trawl.desktop.privacy.PrivacyController.ChangeResult.OK, controller.privacy.enableLock("my-strong-passphrase".toCharArray()))
    controller.privacy.onScreenOff()
    assertTrue(controller.privacy.locked.value)

    val lockedResp = rawHttpPost(freePort, bearerToken = stateOn.token, body = toolCall(2, "trawl_search", JSONObject().put("query", "onboarding")).toString())
    assertEquals(200, lockedResp.status)
    val lockedErr = JSONObject(lockedResp.body).getJSONObject("error")
    assertEquals(McpProtocolHandler.ERR_LOCKED, lockedErr.getInt("code"))
    assertEquals(McpProtocolHandler.MSG_LOCKED, lockedErr.getString("message"))

    // Unlock -> tool call succeeds again!
    assertEquals(trawl.desktop.privacy.PassResult.Ok, controller.privacy.authWithPassphrase(Purpose.UNLOCK, "my-strong-passphrase".toCharArray()))
    assertFalse(controller.privacy.locked.value)
    val unlockedResp = rawHttpPost(freePort, bearerToken = stateOn.token, body = toolCall(3, "trawl_search", JSONObject().put("query", "onboarding")).toString())
    assertEquals(200, unlockedResp.status)
    val unlockedHits = JSONObject(unlockedResp.body).getJSONObject("result").getJSONObject("structuredContent").getJSONArray("results")
    assertEquals(1, unlockedHits.length())
    assertEquals("handbook.txt", unlockedHits.getJSONObject(0).getString("name"))

    // Rotate token via controller -> old token rejected, new token accepted
    val rotated = controller.rotateMcpToken()
    assertNotNull(rotated)
    assertNotEquals(stateOn.token, rotated)
    assertEquals(401, rawHttpPost(freePort, bearerToken = stateOn.token, body = toolCall(4, "trawl_status").toString()).status)
    assertEquals(200, rawHttpPost(freePort, bearerToken = rotated, body = toolCall(5, "trawl_status").toString()).status)

    // Turn OFF -> server shuts down cleanly
    controller.setMcpEnabled(false)
    assertFalse(controller.mcp.value.enabled)
    assertFalse(controller.mcp.value.httpRunning)
    val connectFailed = runCatching { rawHttpPost(freePort, bearerToken = rotated, body = toolCall(6, "trawl_status").toString()) }.isFailure
    assertTrue(connectFailed, "Loopback port must be closed immediately when MCP is toggled OFF")
  }

  @Test fun configSnippetsAndAgentPromptFormatCleanly() {
    val json = McpConfig.stdioConfigJson("/Applications/Trawl.app/Contents/MacOS/Trawl")
    val parsed = JSONObject(json)
    val server = parsed.getJSONObject("mcpServers").getJSONObject("trawl")
    assertEquals("/Applications/Trawl.app/Contents/MacOS/Trawl", server.getString("command"))
    assertFalse("\\/" in json, "stdioConfigJson must not escape forward slashes: $json")
    assertEquals(JSONArray().put("--mcp").toString(), server.getJSONArray("args").toString())

    assertEquals(
      "agy mcp add trawl -- /Applications/Trawl.app/Contents/MacOS/Trawl --mcp",
      McpConfig.agyCliCommand("/Applications/Trawl.app/Contents/MacOS/Trawl"),
    )
    assertEquals(
      """agy mcp add trawl -- "/My Apps/Trawl" --mcp""",
      McpConfig.agyCliCommand("/My Apps/Trawl"),
    )
    assertTrue(McpConfig.AGENT_PROMPT.contains(McpConfig.SKILL_URL))
    assertNull(McpTokenStore(tmpDir("trawl-mcp-empty")).readExisting())
  }

  @OptIn(ExperimentalTestApi::class)
  @Test fun settingsScreenRendersMcpSectionToggleAndButtons() = runComposeUiTest {
    Strings.use(java.util.Locale.ENGLISH)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val appData = tmpDir("trawl-mcp-ui")
    val docsDir = tmpDir("trawl-mcp-ui-docs")
    val picsDir = tmpDir("trawl-mcp-ui-pics")
    val freePort = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.INET).use { ch ->
      ch.bind(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0))
      (ch.localAddress as java.net.InetSocketAddress).port
    }
    SettingsStore(appData).save(
      Settings(
        onboarded = true,
        folders = listOf(docsDir.absolutePath, picsDir.absolutePath),
        mcpEnabled = false,
        mcpPort = freePort,
      ),
    )
    val controller = AppController(appData, Platform.UserFolders(tmpDir("p"), tmpDir("d"), tmpDir("dl")), logSink = {}, scope = scope)
    closeables += AutoCloseable { controller.close(); scope.cancel() }

    setContent { trawl.desktop.ui.SunlightTheme(ThemeChoice.LIGHT) { trawl.desktop.ui.SettingsScreen(controller) } }
    // Verify Concept A ("Clear Sidebar"): Offline pill, Models & Speech (OCR + live 5 East African speech packs + collapsed Advanced),
    // Storage (Compact index toggle wired to compactVectors), pinned bottom About, and Integrations (MCP · CLI).
    onNodeWithText(t("settings_privacy_offline_pill")).assertExists()
    onNodeWithText(t("settings_nav_about")).assertExists()
    onNodeWithText(t("settings_nav_models")).performClick()
    waitForIdle()
    onNodeWithText(t("settings_ocr_title")).performScrollTo().assertExists()
    onNodeWithText(t("addons_speech_packs_title")).performScrollTo().assertExists()
    onNodeWithText(t("settings_engine_adv_toggle")).performScrollTo().assertExists().performClick()
    waitForIdle()
    onNodeWithText(t("settings_engine_adv_boundary")).performScrollTo().assertExists()

    // Navigate to Storage: verify Compact index toggle persists compactVectors
    onNodeWithText(t("settings_nav_storage")).performClick()
    waitForIdle()
    assertFalse(controller.settings.value.compactVectors)
    onNodeWithText(t("settings_storage_compact_title")).performScrollTo().assertExists().performClick()
    waitForIdle()
    assertTrue(controller.settings.value.compactVectors, "Compact index toggle must flip Settings.compactVectors")
    onNodeWithText(t("settings_storage_compact_headsup")).performScrollTo().assertExists()

    // Navigate to Integrations (MCP · CLI): verify folder scope checkboxes can be unchecked BEFORE enabling MCP!
    onNodeWithText(t("settings_nav_integrations")).performClick()
    waitForIdle()
    onNodeWithText(picsDir.name).performScrollTo().assertExists().performClick()
    waitForIdle()
    assertEquals(listOf(docsDir.absolutePath), controller.settings.value.mcpAllowedFolders, "Must be able to uncheck folders BEFORE turning MCP ON")

    onNodeWithText(t("mcp_toggle_label")).performScrollTo().assertExists().performClick()
    waitForIdle()

    assertTrue(controller.mcp.value.enabled)
    assertTrue(controller.mcp.value.httpRunning)
    // Per-folder scope checkboxes & Connect rows are visible; Rotate token stays hidden inside collapsed Advanced: Local HTTP
    onNodeWithText(docsDir.name).performScrollTo().assertExists()
    onNodeWithText(picsDir.name).performScrollTo().assertExists()
    onNodeWithText(t("mcp_copy_config")).performScrollTo().assertExists()
    onNodeWithText(t("mcp_copy_agent_prompt")).performScrollTo().assertExists()

    // Expand collapsed Advanced: Local HTTP disclosure to reveal status & Rotate token
    onNodeWithText(t("mcp_adv_http_title")).performScrollTo().assertExists().performClick()
    waitForIdle()
    onNodeWithText(t("mcp_status_ready", freePort)).performScrollTo().assertExists()
    onNodeWithText(t("mcp_rotate_token")).performScrollTo().assertExists()

    // Navigate to pinned bottom About pane: verify version, Licences, Report a problem, and Privacy commitment
    onNodeWithText(t("settings_nav_about")).performClick()
    waitForIdle()
    onNodeWithText(t("licences_title")).performScrollTo().assertExists()
    onNodeWithText(t("settings_report_open")).performScrollTo().assertExists()
  }

  @OptIn(ExperimentalTestApi::class)
  @Test fun conceptASettingsSidebarRendersAllSevenTabsCleanlyAtCompact720x560() = runComposeUiTest {
    Strings.use(java.util.Locale.ENGLISH)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val appData = tmpDir("trawl-concept-a-compact")
    val controller = AppController(appData, Platform.UserFolders(tmpDir("p"), tmpDir("d"), tmpDir("dl")), logSink = {}, scope = scope)
    closeables += AutoCloseable { controller.close(); scope.cancel() }

    setContent {
      trawl.desktop.ui.SunlightTheme(ThemeChoice.LIGHT) {
        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.size(720.dp, 560.dp)) {
          trawl.desktop.ui.SettingsScreen(controller)
        }
      }
    }
    waitForIdle()
    for (key in listOf(
      "settings_nav_general_v2",
      "settings_nav_folders",
      "settings_nav_models",
      "settings_nav_privacy",
      "settings_nav_storage",
      "settings_nav_integrations",
      "settings_nav_about",
    )) {
      val nodes = onAllNodesWithText(t(key)).fetchSemanticsNodes()
      assertTrue(nodes.isNotEmpty(), "Concept A compact sidebar missing tab $key (${t(key)})")
    }
    // At 720dp (< 900dp), sidebar hides the "MCP · CLI" pill while General is active so Integrations fits cleanly.
    assertTrue(
      onAllNodesWithText("MCP · CLI").fetchSemanticsNodes().isEmpty(),
      "Compact 720dp sidebar must fold away the sidebar MCP · CLI badge",
    )
  }

  @Test fun directTopLevelCliAndMcpSubcommandsDispatchCleanly() {
    assertTrue(MainDispatch.isMcpStdio(arrayOf("--mcp")))
    assertTrue(MainDispatch.isMcpStdio(arrayOf("mcp")))
    assertFalse(MainDispatch.isMcpStdio(arrayOf("search", "hello")))

    assertTrue(MainDispatch.isDirectCli(arrayOf("--cli", "status", "--json")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("status", "--json")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("search", "happy man singing", "--json")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("similar", "/a/b.jpg", "--json")))
    assertTrue(MainDispatch.isDirectCli(arrayOf("excerpt", "/a/b.pdf", "--max-chars", "512", "--json")))
    assertFalse(MainDispatch.isDirectCli(arrayOf("--quick")))
    assertFalse(MainDispatch.isDirectCli(emptyArray()))
    assertFalse(MainDispatch.isDirectCli(arrayOf("search", "--index", "bench-idx", "hello")))

    // Also verify direct subcommands without `--cli` execute cleanly through McpCli.execute
    val corpus = seedCorpus(mcpEnabled = true)
    val backend = StandaloneMcpBackend(corpus.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    val (code, out, err) = runCli(backend, "search", "solar invoice", "--json")
    assertEquals(McpCli.EXIT_OK, code, "stderr=$err")
    assertTrue(JSONObject(out).getInt("count") >= 2)
  }

  private fun runCli(
    backend: StandaloneMcpBackend,
    vararg args: String,
    now: ZonedDateTime = ZonedDateTime.of(2026, 11, 27, 18, 0, 0, 0, ZoneOffset.UTC),
  ): Triple<Int, String, String> {
    val outBuf = ByteArrayOutputStream()
    val errBuf = ByteArrayOutputStream()
    val code = McpCli.execute(
      args = args.toList(),
      backend = backend,
      out = java.io.PrintStream(outBuf, true, Charsets.UTF_8),
      err = java.io.PrintStream(errBuf, true, Charsets.UTF_8),
      clock = { now },
    )
    return Triple(code, outBuf.toString(Charsets.UTF_8).trim(), errBuf.toString(Charsets.UTF_8).trim())
  }

  @Test fun cliSubcommandsReturnCompactJsonAndHumanTextWithZeroPrivateLeaks() {
    val corpus = seedCorpus(mcpEnabled = true)
    val backend = StandaloneMcpBackend(corpus.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }

    // 1. status --json
    val (stCode, stOut, stErr) = runCli(backend, "--cli", "status", "--json")
    assertEquals(McpCli.EXIT_OK, stCode, "stderr=$stErr")
    assertEquals("", stErr)
    val stJson = JSONObject(stOut)
    assertEquals(46, stJson.getInt("totalVisibleFiles"))
    assertTrue(stJson.getJSONObject("privacy").getBoolean("excludesPrivateFiles"))
    assertFalse(corpus.secretMarkedDoc.name in stOut)
    assertFalse(corpus.privateFolderDoc.name in stOut)
    assertFalse(corpus.privateBlurredPhoto.name in stOut)

    // 2. status (human-readable)
    val (stHumanCode, stHumanOut, _) = runCli(backend, "--cli", "status")
    assertEquals(McpCli.EXIT_OK, stHumanCode)
    assertTrue("Visible indexed files: 46" in stHumanOut)

    // 3. search --json (filters out all 3 private/sensitive files)
    val (sCode, sOut, sErr) = runCli(backend, "--cli", "search", "solar invoice", "--limit", "20", "--json")
    assertEquals(McpCli.EXIT_OK, sCode, "stderr=$sErr")
    val sJson = JSONObject(sOut)
    val sNames = (0 until sJson.getJSONArray("results").length()).map {
      sJson.getJSONArray("results").getJSONObject(it).getString("name")
    }
    assertTrue(corpus.invoicePdf.name in sNames)
    assertTrue(corpus.budgetDoc.name in sNames)
    assertFalse(corpus.secretMarkedDoc.name in sNames)
    assertFalse(corpus.privateFolderDoc.name in sNames)
    assertFalse(corpus.privateBlurredPhoto.name in sNames)
    assertFalse("CONFIDENTIAL_" in sOut)

    // 4. similar --json (finds budgetDoc, excludes all 3 private neighbors)
    val (simCode, simOut, simErr) = runCli(backend, "--cli", "similar", corpus.invoicePdf.absolutePath, "--limit", "8", "--json")
    assertEquals(McpCli.EXIT_OK, simCode, "stderr=$simErr")
    val simArr = JSONObject(simOut).getJSONArray("results")
    val simNames = (0 until simArr.length()).map { simArr.getJSONObject(it).getString("name") }
    assertTrue(corpus.budgetDoc.name in simNames, "expected budgetDoc in $simNames")
    assertFalse(corpus.secretMarkedDoc.name in simNames)
    assertFalse(corpus.privateFolderDoc.name in simNames)
    assertFalse(corpus.privateBlurredPhoto.name in simNames)

    // 5. excerpt --query --max-chars --json centers on matching chunk ("Payment terms")
    val (exCode, exOut, exErr) = runCli(
      backend,
      "--cli", "excerpt", corpus.invoicePdf.absolutePath, "--query", "Payment terms INV-2026-09", "--max-chars", "256", "--json",
    )
    assertEquals(McpCli.EXIT_OK, exCode, "stderr=$exErr")
    val exJson = JSONObject(exOut)
    assertTrue(exJson.getString("excerpt").startsWith("Payment terms net 30 days"), "expected query-prioritized excerpt: $exOut")
    assertTrue(exJson.getString("excerpt").length <= 256)
    assertTrue(exJson.getBoolean("truncated"))

    // 6. Refuses unindexed, sensitive, private-folder, and private-blurred paths with non-zero exit
    for (forbidden in listOf(corpus.unindexedFile, corpus.secretMarkedDoc, corpus.privateFolderDoc, corpus.privateBlurredPhoto)) {
      val (c1, o1, e1) = runCli(backend, "--cli", "excerpt", forbidden.absolutePath, "--json")
      assertEquals(McpCli.EXIT_NOT_ACCESSIBLE, c1)
      assertEquals("", o1)
      assertEquals(McpProtocolHandler.MSG_FILE_INACCESSIBLE, e1)

      val (c2, o2, e2) = runCli(backend, "--cli", "similar", forbidden.absolutePath, "--json")
      assertEquals(McpCli.EXIT_NOT_ACCESSIBLE, c2)
      assertEquals("", o2)
      assertEquals(McpProtocolHandler.MSG_FILE_INACCESSIBLE, e2)
    }
  }

  @Test fun cliRefusesWhenDisabledByDefaultAndWhenAppLockActive() {
    // 1. Disabled by default -> EXIT_DISABLED with clear stderr and empty stdout
    val offCorpus = seedCorpus(mcpEnabled = false)
    val offBackend = StandaloneMcpBackend(offCorpus.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    for (cmd in listOf(
      arrayOf("--cli", "status", "--json"),
      arrayOf("--cli", "search", "invoice", "--json"),
      arrayOf("--cli", "similar", offCorpus.invoicePdf.absolutePath, "--json"),
      arrayOf("--cli", "excerpt", offCorpus.invoicePdf.absolutePath, "--json"),
    )) {
      val (code, out, err) = runCli(offBackend, *cmd)
      assertEquals(McpCli.EXIT_DISABLED, code)
      assertEquals("", out)
      assertEquals(McpProtocolHandler.MSG_DISABLED, err)
    }

    // 2. App Lock enabled on disk -> EXIT_LOCKED with clear stderr and empty stdout
    val lockedCorpus = seedCorpus(mcpEnabled = true)
    val record = Passphrase.create("correct-horse-battery".toCharArray(), iterations = 1_000)
    PrivacyStore(lockedCorpus.dataDir).save(PrivacySettings(lockEnabled = true, passphrase = record))
    val lockedBackend = StandaloneMcpBackend(lockedCorpus.dataDir, enableEmbeddings = false, log = {}).also { closeables += it }
    for (cmd in listOf(
      arrayOf("--cli", "status", "--json"),
      arrayOf("--cli", "search", "invoice", "--json"),
      arrayOf("--cli", "similar", lockedCorpus.invoicePdf.absolutePath, "--json"),
      arrayOf("--cli", "excerpt", lockedCorpus.invoicePdf.absolutePath, "--json"),
    )) {
      val (code, out, err) = runCli(lockedBackend, *cmd)
      assertEquals(McpCli.EXIT_LOCKED, code)
      assertEquals("", out)
      assertEquals(McpProtocolHandler.MSG_LOCKED, err)
    }
  }
}
