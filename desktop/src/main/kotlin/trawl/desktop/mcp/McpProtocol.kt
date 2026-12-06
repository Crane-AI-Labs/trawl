package trawl.desktop.mcp

import com.craneai.findr.core.DateParser
import com.craneai.findr.core.DatePreset
import com.craneai.findr.core.DateRange
import com.craneai.findr.core.FileKindFilter
import com.craneai.findr.core.KindFilter
import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.time.temporal.WeekFields
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import trawl.desktop.AppInfo

/**
 * Transport-agnostic Model Context Protocol (MCP) JSON-RPC 2.0 server (`2025-03-26` & `2024-11-05`).
 *
 * Exposes strictly 5 read-only tools over the user's local Trawl index:
 *  1. `trawl_search`
 *  2. `trawl_find_similar`
 *  3. `trawl_read_excerpt`
 *  4. `trawl_folder_overview`
 *  5. `trawl_status`
 *
 * Hard privacy & safety gates enforced on every `tools/call`:
 *  - Opt-in disabled-by-default refusal (`-32002`)
 *  - App Lock refusal (`-32001: Trawl is locked — unlock Trawl to allow AI agent access`)
 *  - Zero sensitive or private-blurred files ever returned
 */
class McpProtocolHandler(
  private val backend: McpBackend,
  private val serverVersion: String = AppInfo.VERSION,
  private val clock: () -> ZonedDateTime = { ZonedDateTime.now() },
  private val weekStart: () -> DayOfWeek = { WeekFields.of(Locale.getDefault()).firstDayOfWeek },
) {
  /** Handles one raw JSON-RPC 2.0 message. Returns null for notifications (which require no response). */
  fun handleJson(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val req = try {
      JSONObject(trimmed)
    } catch (_: JSONException) {
      return errorResponse(JSONObject.NULL, ERR_PARSE, "Parse error: invalid JSON").toString()
    }
    return handleRequest(req)?.toString()
  }

  fun handleRequest(req: JSONObject): JSONObject? {
    val hasId = req.has("id") && !req.isNull("id")
    val id: Any = if (req.has("id")) req.get("id") else JSONObject.NULL
    val jsonrpc = req.optString("jsonrpc", "")
    val method = req.optString("method", "")
    if (jsonrpc != "2.0" || method.isEmpty()) {
      return if (hasId) errorResponse(id, ERR_INVALID_REQUEST, "Invalid JSON-RPC 2.0 request") else null
    }
    // Notifications have no `id` and must not elicit a response.
    if (!hasId) {
      return null
    }
    val params = req.optJSONObject("params") ?: JSONObject()
    return try {
      when (method) {
        "initialize" -> okResponse(id, handleInitialize(params))
        "ping" -> okResponse(id, JSONObject())
        "tools/list" -> okResponse(id, handleToolsList())
        "tools/call" -> handleToolsCall(id, params)
        "resources/list" -> okResponse(id, JSONObject().put("resources", JSONArray()))
        "prompts/list" -> okResponse(id, JSONObject().put("prompts", JSONArray()))
        else -> errorResponse(id, ERR_METHOD_NOT_FOUND, "Method not found: $method")
      }
    } catch (e: InvalidParamsException) {
      errorResponse(id, ERR_INVALID_PARAMS, e.message ?: "Invalid params")
    } catch (_: Throwable) {
      errorResponse(id, ERR_INTERNAL, "Internal server error")
    }
  }

  private fun handleInitialize(params: JSONObject): JSONObject {
    val requested = params.optString("protocolVersion", "")
    val negotiated = if (requested in SUPPORTED_VERSIONS) requested else LATEST_VERSION
    return JSONObject()
      .put("protocolVersion", negotiated)
      .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
      .put(
        "serverInfo",
        JSONObject()
          .put("name", SERVER_NAME)
          .put("version", serverVersion),
      )
      .put(
        "instructions",
        "Read-only access to the user's local Trawl Desktop file index. " +
          "Use trawl_folder_overview to summarize a folder's theme, file counts, subfolders, and representative files; " +
          "trawl_search to find files by meaning or exact words; trawl_find_similar for visually/semantically similar files; " +
          "trawl_read_excerpt for bounded text/OCR/transcript excerpts; and trawl_status for index health. " +
          "Private and sensitive files are automatically excluded.",
      )
  }

  private fun handleToolsList(): JSONObject {
    val readOnlyAnnotations = JSONObject()
      .put("readOnlyHint", true)
      .put("destructiveHint", false)
      .put("idempotentHint", true)
      .put("openWorldHint", false)

    val tools = JSONArray()
      .put(
        JSONObject()
          .put("name", TOOL_SEARCH)
          .put(
            "description",
            "Search the user's already-indexed local files (PDFs, documents, screenshots, photos, videos, audio) " +
              "using Trawl's on-device hybrid semantic + keyword search. Read-only; excludes private/sensitive files.",
          )
          .put(
            "inputSchema",
            JSONObject()
              .put("type", "object")
              .put("additionalProperties", false)
              .put(
                "properties",
                JSONObject()
                  .put(
                    "query",
                    JSONObject()
                      .put("type", "string")
                      .put("description", "Natural-language description, keywords, or exact text to search for."),
                  )
                  .put(
                    "kind",
                    JSONObject()
                      .put("type", "string")
                      .put("enum", JSONArray(FileKindFilter.FILE_WIRE_KEYS))
                      .put("default", "all")
                      .put("description", "Optional file kind filter (accepts plural or singular forms like photo, doc, pdf, screenshot, video, audio)."),
                  )
                  .put(
                    "dateRange",
                    JSONObject()
                      .put("type", "string")
                      .put("enum", JSONArray(listOf("any", "today", "week", "month", "year")))
                      .put("default", "any")
                      .put("description", "Optional date range filter."),
                  )
                  .put(
                    "limit",
                    JSONObject()
                      .put("type", "integer")
                      .put("minimum", 1)
                      .put("maximum", SEARCH_MAX_LIMIT)
                      .put("default", SEARCH_DEFAULT_LIMIT)
                      .put("description", "Maximum number of results to return (1..50, default 10)."),
                  ),
              )
              .put("required", JSONArray().put("query")),
          )
          .put("annotations", JSONObject(readOnlyAnnotations.toString())),
      )
      .put(
        JSONObject()
          .put("name", TOOL_FIND_SIMILAR)
          .put(
            "description",
            "Find nearest-neighbor visually or semantically similar files to an already-indexed local file. " +
              "Read-only; excludes private/sensitive files.",
          )
          .put(
            "inputSchema",
            JSONObject()
              .put("type", "object")
              .put("additionalProperties", false)
              .put(
                "properties",
                JSONObject()
                  .put(
                    "path",
                    JSONObject()
                      .put("type", "string")
                      .put("description", "Absolute path to an already-indexed file."),
                  )
                  .put(
                    "limit",
                    JSONObject()
                      .put("type", "integer")
                      .put("minimum", 1)
                      .put("maximum", SIMILAR_MAX_LIMIT)
                      .put("default", SIMILAR_DEFAULT_LIMIT)
                      .put("description", "Maximum number of similar files to return (1..25, default 8)."),
                  ),
              )
              .put("required", JSONArray().put("path")),
          )
          .put("annotations", JSONObject(readOnlyAnnotations.toString())),
      )
      .put(
        JSONObject()
          .put("name", TOOL_READ_EXCERPT)
          .put(
            "description",
            "Read a bounded, statelessly paginated extracted text, OCR, PDF, Office, or transcript excerpt from Trawl's local index for an already-indexed file. " +
              "Supports progressive disclosure via offset, page (for PDFs/paged docs), startSeconds (for audio/video transcripts), or query jump, " +
              "returning totalChars, hasMore, nextOffset, and continuation hints. Refuses paths outside the index or marked private/sensitive.",
          )
          .put(
            "inputSchema",
            JSONObject()
              .put("type", "object")
              .put("additionalProperties", false)
              .put(
                "properties",
                JSONObject()
                  .put(
                    "path",
                    JSONObject()
                      .put("type", "string")
                      .put("description", "Absolute path to an already-indexed file."),
                  )
                  .put(
                    "maxChars",
                    JSONObject()
                      .put("type", "integer")
                      .put("minimum", McpPrivacy.EXCERPT_MIN_CHARS)
                      .put("maximum", McpPrivacy.EXCERPT_MAX_CHARS)
                      .put("default", McpPrivacy.EXCERPT_DEFAULT_CHARS)
                      .put("description", "Maximum excerpt characters to return (256..16000, default 4000)."),
                  )
                  .put(
                    "query",
                    JSONObject()
                      .put("type", "string")
                      .put("description", "Optional query terms to prioritize matching passages first."),
                  )
                  .put(
                    "offset",
                    JSONObject()
                      .put("type", "integer")
                      .put("minimum", 0)
                      .put("default", 0)
                      .put("description", "Optional 0-based character offset for stateless pagination (default 0). Pass nextOffset to read the next slice."),
                  )
                  .put(
                    "page",
                    JSONObject()
                      .put("type", "integer")
                      .put("minimum", 1)
                      .put("description", "Optional 1-based page number to jump to in paged documents/PDFs."),
                  )
                  .put(
                    "startSeconds",
                    JSONObject()
                      .put("type", "integer")
                      .put("minimum", 0)
                      .put("description", "Optional start timestamp in seconds to jump to in audio/video transcripts."),
                  ),
              )
              .put("required", JSONArray().put("path")),
          )
          .put("annotations", JSONObject(readOnlyAnnotations.toString())),
      )
      .put(
        JSONObject()
          .put("name", TOOL_FOLDER_OVERVIEW)
          .put(
            "description",
            "Summarize an already-indexed folder in Trawl: total visible files, counts by kind, earliest/latest date range, " +
              "top immediate child subfolders, and a diverse sample of files with short (<=120 char) OCR/text snippets. " +
              "Read-only; enforces folder scope allow-list and excludes private/sensitive files.",
          )
          .put(
            "inputSchema",
            JSONObject()
              .put("type", "object")
              .put("additionalProperties", false)
              .put(
                "properties",
                JSONObject()
                  .put(
                    "folder",
                    JSONObject()
                      .put("type", "string")
                      .put("description", "Absolute path to an allowed folder (or a watched folder name like Downloads)."),
                  )
                  .put(
                    "limit",
                    JSONObject()
                      .put("type", "integer")
                      .put("minimum", 1)
                      .put("maximum", FOLDER_MAX_LIMIT)
                      .put("default", FOLDER_DEFAULT_LIMIT)
                      .put("description", "Maximum number of sample files to include (1..50, default 25)."),
                  ),
              )
              .put("required", JSONArray().put("folder")),
          )
          .put("annotations", JSONObject(readOnlyAnnotations.toString())),
      )
      .put(
        JSONObject()
          .put("name", TOOL_STATUS)
          .put(
            "description",
            "Return Trawl's local index status: indexed file counts by kind (excluding private files), watched folders, " +
              "model readiness, and privacy mode. Never returns sensitive filenames.",
          )
          .put(
            "inputSchema",
            JSONObject()
              .put("type", "object")
              .put("additionalProperties", false)
              .put("properties", JSONObject()),
          )
          .put("annotations", JSONObject(readOnlyAnnotations.toString())),
      )
    return JSONObject().put("tools", tools)
  }

  private fun handleToolsCall(id: Any, params: JSONObject): JSONObject {
    // Hard gate 1: opt-in only (OFF by default).
    if (!backend.isEnabled()) {
      return errorResponse(id, ERR_DISABLED, MSG_DISABLED)
    }
    // Hard gate 2: App Lock must be unlocked.
    if (backend.isLocked()) {
      return errorResponse(id, ERR_LOCKED, MSG_LOCKED)
    }
    val name = params.optString("name", "")
    if (name.isEmpty()) throw InvalidParamsException("Missing tool name")
    val args = params.optJSONObject("arguments") ?: JSONObject()

    return when (name) {
      TOOL_SEARCH -> okResponse(id, callSearch(args))
      TOOL_FIND_SIMILAR -> okResponse(id, callFindSimilar(args))
      TOOL_READ_EXCERPT -> okResponse(id, callReadExcerpt(args))
      TOOL_FOLDER_OVERVIEW -> okResponse(id, callFolderOverview(args))
      TOOL_STATUS -> okResponse(id, callStatus())
      else -> errorResponse(id, ERR_METHOD_NOT_FOUND, "Unknown tool: $name")
    }
  }

  private fun callSearch(args: JSONObject): JSONObject {
    if (!args.has("query") || args.isNull("query")) throw InvalidParamsException("Missing required parameter: query")
    val query = args.optString("query")
    val filter = parseKind(args.optString("kind", "all"))
    val dateRange = parseDateRange(args.optString("dateRange", "any"))
    val limit = parseIntParam(args, "limit", SEARCH_DEFAULT_LIMIT, 1, SEARCH_MAX_LIMIT)
    val res = backend.search(query, filter, dateRange, limit)
    val payload = JSONObject()
      .put("query", res.query)
      .put("count", res.hits.size)
      .put("indexIncomplete", res.indexIncomplete)
      .put("results", JSONArray().also { arr -> res.hits.forEach { arr.put(hitToJson(it)) } })
    return toolSuccess(payload)
  }

  private fun callFindSimilar(args: JSONObject): JSONObject {
    val path = args.optString("path", "").trim()
    if (path.isEmpty()) throw InvalidParamsException("Missing required parameter: path")
    val limit = parseIntParam(args, "limit", SIMILAR_DEFAULT_LIMIT, 1, SIMILAR_MAX_LIMIT)
    val res = backend.findSimilar(path, limit)
      ?: return toolError(MSG_FILE_INACCESSIBLE)
    val payload = JSONObject()
      .put("seedPath", res.seedPath)
      .put("count", res.hits.size)
      .put("results", JSONArray().also { arr -> res.hits.forEach { arr.put(hitToJson(it)) } })
    return toolSuccess(payload)
  }

  private fun callReadExcerpt(args: JSONObject): JSONObject {
    val path = args.optString("path", "").trim()
    if (path.isEmpty()) throw InvalidParamsException("Missing required parameter: path")
    val maxChars = parseIntParam(args, "maxChars", McpPrivacy.EXCERPT_DEFAULT_CHARS, McpPrivacy.EXCERPT_MIN_CHARS, McpPrivacy.EXCERPT_MAX_CHARS)
    val query = args.optString("query", "").trim().takeIf { it.isNotEmpty() }
    val offset = parseIntParam(args, "offset", 0, 0, Int.MAX_VALUE)
    val page = parseOptionalIntParam(args, "page", min = 1, max = Int.MAX_VALUE)
    val startSeconds = parseOptionalIntParam(args, "startSeconds", min = 0, max = Int.MAX_VALUE)
    val res = backend.readExcerpt(path, maxChars, query, offset = offset, page = page, startSeconds = startSeconds)
      ?: return toolError(MSG_FILE_INACCESSIBLE)
    return toolSuccess(excerptToJson(res))
  }

  private fun callFolderOverview(args: JSONObject): JSONObject {
    val folder = args.optString("folder", "").trim()
    if (folder.isEmpty()) throw InvalidParamsException("Missing required parameter: folder")
    val limit = parseIntParam(args, "limit", FOLDER_DEFAULT_LIMIT, 1, FOLDER_MAX_LIMIT)
    val res = backend.folderOverview(folder, limit)
      ?: return toolError(MSG_FOLDER_INACCESSIBLE)
    return toolSuccess(folderOverviewToJson(res))
  }

  private fun callStatus(): JSONObject {
    val st = backend.status()
    val counts = JSONObject()
    for ((k, v) in st.countsByKind) counts.put(k, v)
    val payload = JSONObject()
      .put("countsByKind", counts)
      .put("totalVisibleFiles", st.totalVisibleFiles)
      .put("watchedRoots", JSONArray(st.watchedRoots))
      .put("modelReady", st.modelReady)
      .put("vectorsLoaded", st.vectorsLoaded)
      .put(
        "privacy",
        JSONObject()
          .put("appLockEnabled", st.appLockEnabled)
          .put("blurEnabled", st.blurEnabled)
          .put("excludesPrivateFiles", st.excludesPrivateFiles)
          .put("readOnly", st.readOnly),
      )
    return toolSuccess(payload)
  }

  private fun hitToJson(h: McpSearchHit): JSONObject {
    val o = JSONObject()
      .put("id", h.id)
      .put("name", h.name)
      .put("path", h.path)
      .put("kind", h.kind)
      .put("sizeBytes", h.sizeBytes)
      .put("modifiedMs", h.modifiedMs)
      .put("matchReason", h.matchReason)
    if (h.snippet != null) o.put("snippet", h.snippet)
    if (h.momentMs != null) o.put("momentMs", h.momentMs)
    if (h.page != null) o.put("page", h.page)
    return o
  }

  private fun parseKind(raw: String): KindFilter {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return KindFilter.ALL
    return FileKindFilter.parse(trimmed)?.toKindFilter()
      ?: throw InvalidParamsException("Invalid kind: $raw (expected all|photos|screenshots|documents|videos|audio)")
  }

  private fun parseDateRange(raw: String): DateRange? = when (raw.lowercase(Locale.ROOT).trim()) {
    "", "any" -> null
    "today" -> DateParser.preset(DatePreset.TODAY, clock(), weekStart()).range
    "week" -> DateParser.preset(DatePreset.THIS_WEEK, clock(), weekStart()).range
    "month" -> DateParser.preset(DatePreset.THIS_MONTH, clock(), weekStart()).range
    "year" -> DateParser.preset(DatePreset.THIS_YEAR, clock(), weekStart()).range
    else -> throw InvalidParamsException("Invalid dateRange: $raw (expected any|today|week|month|year)")
  }

  private fun parseIntParam(args: JSONObject, key: String, default: Int, min: Int, max: Int): Int {
    if (!args.has(key) || args.isNull(key)) return default
    val v = args.opt(key)
    val n = when (v) {
      is Number -> v.toInt()
      else -> throw InvalidParamsException("Parameter $key must be an integer")
    }
    return n.coerceIn(min, max)
  }

  private fun parseOptionalIntParam(args: JSONObject, key: String, min: Int, max: Int): Int? {
    if (!args.has(key) || args.isNull(key)) return null
    val v = args.opt(key)
    val n = when (v) {
      is Number -> v.toInt()
      else -> throw InvalidParamsException("Parameter $key must be an integer")
    }
    if (n < min) throw InvalidParamsException("Parameter $key must be >= $min")
    return n.coerceIn(min, max)
  }

  private fun toolSuccess(payload: JSONObject): JSONObject = JSONObject()
    .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())))
    .put("structuredContent", payload)
    .put("isError", false)

  private fun toolError(message: String): JSONObject = JSONObject()
    .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
    .put("isError", true)

  private fun okResponse(id: Any, result: JSONObject): JSONObject = JSONObject()
    .put("jsonrpc", "2.0")
    .put("id", id)
    .put("result", result)

  private fun errorResponse(id: Any, code: Int, message: String): JSONObject = JSONObject()
    .put("jsonrpc", "2.0")
    .put("id", id)
    .put("error", JSONObject().put("code", code).put("message", message))

  private class InvalidParamsException(message: String) : IllegalArgumentException(message)

  companion object {
    const val SERVER_NAME = "trawl"
    const val LATEST_VERSION = "2025-03-26"
    val SUPPORTED_VERSIONS = setOf("2025-03-26", "2024-11-05")

    const val TOOL_SEARCH = "trawl_search"
    const val TOOL_FIND_SIMILAR = "trawl_find_similar"
    const val TOOL_READ_EXCERPT = "trawl_read_excerpt"
    const val TOOL_FOLDER_OVERVIEW = "trawl_folder_overview"
    const val TOOL_STATUS = "trawl_status"

    const val SEARCH_DEFAULT_LIMIT = 10
    const val SEARCH_MAX_LIMIT = 50
    const val SIMILAR_DEFAULT_LIMIT = 8
    const val SIMILAR_MAX_LIMIT = 25
    const val FOLDER_DEFAULT_LIMIT = McpPrivacy.FOLDER_DEFAULT_LIMIT
    const val FOLDER_MAX_LIMIT = McpPrivacy.FOLDER_MAX_LIMIT

    const val ERR_PARSE = -32700
    const val ERR_INVALID_REQUEST = -32600
    const val ERR_METHOD_NOT_FOUND = -32601
    const val ERR_INVALID_PARAMS = -32602
    const val ERR_INTERNAL = -32603
    const val ERR_LOCKED = -32001
    const val ERR_DISABLED = -32002

    const val MSG_LOCKED = "Trawl is locked — unlock Trawl to allow AI agent access"
    const val MSG_DISABLED = "Local MCP access is disabled — enable AI Agent Access (MCP) in Trawl Settings"
    const val MSG_FILE_INACCESSIBLE = "File is not accessible via MCP (not in Trawl's index or excluded for privacy)."
    const val MSG_FOLDER_INACCESSIBLE = "Folder is not accessible via MCP (outside allowed folders or marked private)."

    fun excerptToJson(res: McpExcerptResponse): JSONObject {
      val o = JSONObject()
        .put("id", res.id)
        .put("name", res.name)
        .put("path", res.path)
        .put("kind", res.kind)
        .put("sizeBytes", res.sizeBytes)
        .put("modifiedMs", res.modifiedMs)
        .put("offset", res.offset)
        .put("charCount", res.excerpt.length)
        .put("totalChars", res.totalChars)
        .put("truncated", res.truncated)
        .put("hasMore", res.hasMore)
        .put("excerpt", res.excerpt)
      if (res.hasMore && res.nextOffset != null) o.put("nextOffset", res.nextOffset)
      if (res.totalPages != null) o.put("totalPages", res.totalPages)
      if (res.durationSeconds != null) o.put("durationSeconds", res.durationSeconds)
      if (res.hasMore && res.hint != null) o.put("hint", res.hint)
      return o
    }

    fun folderOverviewToJson(res: McpFolderOverviewResponse): JSONObject {
      val counts = JSONObject()
      for ((k, v) in res.countsByKind) counts.put(k, v)
      val dateRangeObj: Any = res.dateRange?.let { dr ->
        JSONObject()
          .put("earliestMs", dr.earliestMs)
          .put("latestMs", dr.latestMs)
          .put("earliestIso", dr.earliestIso)
          .put("latestIso", dr.latestIso)
      } ?: JSONObject.NULL
      val subfoldersArr = JSONArray()
      for (sf in res.subfolders) {
        subfoldersArr.put(
          JSONObject()
            .put("name", sf.name)
            .put("path", sf.path)
            .put("visibleFiles", sf.visibleFiles),
        )
      }
      val samplesArr = JSONArray()
      for (f in res.sampleFiles) {
        val o = JSONObject()
          .put("id", f.id)
          .put("name", f.name)
          .put("path", f.path)
          .put("kind", f.kind)
          .put("sizeBytes", f.sizeBytes)
          .put("modifiedMs", f.modifiedMs)
        if (f.snippet != null) o.put("snippet", f.snippet)
        samplesArr.put(o)
      }
      return JSONObject()
        .put("folder", res.folder)
        .put("totalVisibleFiles", res.totalVisibleFiles)
        .put("countsByKind", counts)
        .put("dateRange", dateRangeObj)
        .put("subfolders", subfoldersArr)
        .put("sampleFiles", samplesArr)
    }
  }
}
