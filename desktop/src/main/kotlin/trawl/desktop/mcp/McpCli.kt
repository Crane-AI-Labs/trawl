package trawl.desktop.mcp

import com.craneai.findr.core.DateParser
import com.craneai.findr.core.DatePreset
import com.craneai.findr.core.DateRange
import com.craneai.findr.core.FileKindFilter
import com.craneai.findr.core.KindFilter
import java.io.File
import java.io.PrintStream
import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.time.temporal.WeekFields
import java.util.Locale
import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject
import trawl.desktop.Platform

/**
 * Thin read-only CLI (`Trawl --cli <subcommand>`) sharing the exact same [StandaloneMcpBackend] and privacy/security
 * guardrails as the Local MCP server (zero duplicated search/index logic):
 *
 *  - `Trawl --cli status [--json]`
 *  - `Trawl --cli search "<query>" [--kind all|photos|screenshots|documents|videos|audio] [--date-range any|today|week|month|year] [--limit N] [--json]`
 *  - `Trawl --cli similar "<path>" [--limit N] [--json]`
 *  - `Trawl --cli excerpt "<path>" [--query Q] [--max-chars N] [--json]`
 *
 * Hard invariants:
 *  - Strictly read-only (`IndexStore.openReadOnly`, `PRAGMA query_only = ON`, zero network sockets).
 *  - OFF by default unless `Settings.mcpEnabled == true` (exits non-zero with clear stderr message).
 *  - Respects App Lock (`privacy.json` lockEnabled -> exits non-zero with clear stderr message).
 *  - Unconditionally excludes sensitive-marked, private-folder, and private-blurred (`looksPrivate >= 0.9`) files.
 */
object McpCli {
  const val EXIT_OK = 0
  const val EXIT_USAGE = 2
  const val EXIT_DISABLED = 3
  const val EXIT_LOCKED = 4
  const val EXIT_NOT_ACCESSIBLE = 5

  fun execute(
    args: List<String>,
    backend: McpBackend,
    out: PrintStream,
    err: PrintStream,
    clock: () -> ZonedDateTime = { ZonedDateTime.now() },
    weekStart: () -> DayOfWeek = { WeekFields.of(Locale.getDefault()).firstDayOfWeek },
  ): Int {
    val parsed = parseArgs(args) ?: run {
      err.println(USAGE)
      return EXIT_USAGE
    }
    if (parsed.help || parsed.subcommand == "help") {
      out.println(USAGE)
      return EXIT_OK
    }
    if (parsed.version || parsed.subcommand == "version") {
      out.println("Trawl ${trawl.desktop.AppInfo.VERSION}")
      return EXIT_OK
    }

    // Hard gate 1: opt-in only (OFF by default).
    if (!backend.isEnabled()) {
      err.println(McpProtocolHandler.MSG_DISABLED)
      return EXIT_DISABLED
    }
    // Hard gate 2: App Lock must not be active.
    if (backend.isLocked()) {
      err.println(McpProtocolHandler.MSG_LOCKED)
      return EXIT_LOCKED
    }

    return when (parsed.subcommand) {
      "status" -> runStatus(backend, parsed.json, out)
      "search" -> runSearch(backend, parsed, out, err, clock, weekStart)
      "similar" -> runSimilar(backend, parsed, out, err)
      "excerpt" -> runExcerpt(backend, parsed, out, err)
      "folder" -> runFolder(backend, parsed, out, err)
      "duplicates" -> runDuplicates(backend, parsed.json, out)
      "organize" -> runOrganize(backend, parsed, out, err)
      else -> {
        err.println("Unknown subcommand: ${parsed.subcommand}")
        err.println(USAGE)
        EXIT_USAGE
      }
    }
  }

  private fun runStatus(backend: McpBackend, asJson: Boolean, out: PrintStream): Int {
    val st = backend.status()
    if (asJson) {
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
      out.println(payload.toString())
    } else {
      out.println("Trawl local index status (read-only, private files excluded)")
      out.println("  Visible indexed files: ${st.totalVisibleFiles}")
      if (st.countsByKind.isNotEmpty()) {
        out.println("  By kind: " + st.countsByKind.entries.joinToString(", ") { "${it.key}=${it.value}" })
      }
      out.println("  Watched roots: ${st.watchedRoots.size}")
      st.watchedRoots.forEach { out.println("    - $it") }
      out.println("  Model ready: ${st.modelReady} (vectors loaded: ${st.vectorsLoaded})")
      out.println("  Privacy: appLock=${st.appLockEnabled}, blur=${st.blurEnabled}, excludesPrivateFiles=${st.excludesPrivateFiles}")
    }
    return EXIT_OK
  }

  private fun runSearch(
    backend: McpBackend,
    parsed: ParsedCli,
    out: PrintStream,
    err: PrintStream,
    clock: () -> ZonedDateTime,
    weekStart: () -> DayOfWeek,
  ): Int {
    val query = parsed.positional.joinToString(" ").trim()
    if (query.isEmpty()) {
      err.println("Missing required <query> for search.")
      err.println(USAGE)
      return EXIT_USAGE
    }
    val filter = parseKind(parsed.kind) ?: run {
      err.println("Invalid --kind: ${parsed.kind} (expected all|photos|screenshots|documents|videos|audio)")
      return EXIT_USAGE
    }
    val dateRange = parseDateRange(parsed.dateRange, clock, weekStart) ?: run {
      if (!parsed.dateRange.isNullOrBlank() && parsed.dateRange.lowercase(Locale.ROOT) != "any") {
        err.println("Invalid --date-range: ${parsed.dateRange} (expected any|today|week|month|year)")
        return EXIT_USAGE
      }
      null
    }
    val limit = (parsed.limit ?: McpProtocolHandler.SEARCH_DEFAULT_LIMIT).coerceIn(1, McpProtocolHandler.SEARCH_MAX_LIMIT)
    val res = backend.search(query, filter, dateRange, limit)
    if (parsed.json) {
      val payload = JSONObject()
        .put("query", res.query)
        .put("count", res.hits.size)
        .put("indexIncomplete", res.indexIncomplete)
        .put("results", JSONArray().also { arr -> res.hits.forEach { arr.put(hitToJson(it)) } })
      out.println(payload.toString())
    } else {
      out.println("Search \"${res.query}\": ${res.hits.size} result(s)")
      for ((idx, h) in res.hits.withIndex()) {
        val loc = buildList {
          h.page?.let { add("p.$it") }
          h.momentMs?.let { add("@${it}ms") }
        }.joinToString(" ")
        val suffix = if (loc.isNotEmpty()) " ($loc)" else ""
        out.println("${idx + 1}. [${h.kind}/${h.matchReason}] ${h.path}$suffix")
        h.snippet?.let { out.println("   $it") }
      }
    }
    return EXIT_OK
  }

  private fun runSimilar(backend: McpBackend, parsed: ParsedCli, out: PrintStream, err: PrintStream): Int {
    val path = parsed.positional.firstOrNull()?.trim().orEmpty()
    if (path.isEmpty()) {
      err.println("Missing required <path> for similar.")
      err.println(USAGE)
      return EXIT_USAGE
    }
    val limit = (parsed.limit ?: McpProtocolHandler.SIMILAR_DEFAULT_LIMIT).coerceIn(1, McpProtocolHandler.SIMILAR_MAX_LIMIT)
    val res = backend.findSimilar(path, limit) ?: run {
      err.println(McpProtocolHandler.MSG_FILE_INACCESSIBLE)
      return EXIT_NOT_ACCESSIBLE
    }
    if (parsed.json) {
      val payload = JSONObject()
        .put("seedPath", res.seedPath)
        .put("count", res.hits.size)
        .put("results", JSONArray().also { arr -> res.hits.forEach { arr.put(hitToJson(it)) } })
      out.println(payload.toString())
    } else {
      out.println("Similar to ${res.seedPath}: ${res.hits.size} result(s)")
      for ((idx, h) in res.hits.withIndex()) {
        out.println("${idx + 1}. [${h.kind}] ${h.path}")
      }
    }
    return EXIT_OK
  }

  private fun runExcerpt(backend: McpBackend, parsed: ParsedCli, out: PrintStream, err: PrintStream): Int {
    val path = parsed.positional.firstOrNull()?.trim().orEmpty()
    if (path.isEmpty()) {
      err.println("Missing required <path> for excerpt.")
      err.println(USAGE)
      return EXIT_USAGE
    }
    if (parsed.page != null && parsed.page < 1) {
      err.println("Invalid --page: ${parsed.page} (expected >= 1)")
      return EXIT_USAGE
    }
    val maxChars = (parsed.maxChars ?: McpPrivacy.EXCERPT_DEFAULT_CHARS)
      .coerceIn(McpPrivacy.EXCERPT_MIN_CHARS, McpPrivacy.EXCERPT_MAX_CHARS)
    val offset = (parsed.offset ?: 0).coerceAtLeast(0)
    val startSeconds = parsed.startSeconds?.coerceAtLeast(0)
    val res = backend.readExcerpt(path, maxChars, parsed.query, offset = offset, page = parsed.page, startSeconds = startSeconds) ?: run {
      err.println(McpProtocolHandler.MSG_FILE_INACCESSIBLE)
      return EXIT_NOT_ACCESSIBLE
    }
    val payload = McpProtocolHandler.excerptToJson(res)
    if (parsed.json) {
      out.println(payload.toString())
    } else {
      renderExcerptHuman(payload, out)
    }
    return EXIT_OK
  }

  private fun renderExcerptHuman(payload: JSONObject, out: PrintStream) {
    val path = payload.optString("path")
    val kind = payload.optString("kind")
    val offset = payload.optInt("offset", 0)
    val charCount = payload.optInt("charCount", 0)
    val totalChars = payload.optInt("totalChars", charCount)
    val hasMore = payload.optBoolean("hasMore", payload.optBoolean("truncated", false))
    val meta = buildList {
      add(kind)
      if (totalChars > 0) add("chars $offset..${offset + charCount} of $totalChars")
      else add("0 chars")
      if (payload.has("totalPages") && !payload.isNull("totalPages")) add("${payload.optInt("totalPages")} pages")
      if (payload.has("durationSeconds") && !payload.isNull("durationSeconds")) add("${payload.optInt("durationSeconds")}s")
      if (hasMore) add("more available")
    }.joinToString(", ")
    out.println("$path ($meta)")
    val text = payload.optString("excerpt")
    if (text.isNotEmpty()) out.println(text)
    if (hasMore) {
      payload.optString("hint").takeIf { it.isNotBlank() }?.let { out.println("\n$it") }
    }
  }

  private fun runFolder(backend: McpBackend, parsed: ParsedCli, out: PrintStream, err: PrintStream): Int {
    val folder = parsed.positional.joinToString(" ").trim()
    if (folder.isEmpty()) {
      err.println("Missing required <path> for folder.")
      err.println(USAGE)
      return EXIT_USAGE
    }
    val limit = (parsed.limit ?: McpProtocolHandler.FOLDER_DEFAULT_LIMIT)
      .coerceIn(1, McpProtocolHandler.FOLDER_MAX_LIMIT)
    val res = backend.folderOverview(folder, limit) ?: run {
      err.println(McpProtocolHandler.MSG_FOLDER_INACCESSIBLE)
      return EXIT_NOT_ACCESSIBLE
    }
    val payload = McpProtocolHandler.folderOverviewToJson(res)
    if (parsed.json) {
      out.println(payload.toString())
    } else {
      renderFolderHuman(payload, out)
    }
    return EXIT_OK
  }

  private fun runDuplicates(backend: McpBackend, asJson: Boolean, out: PrintStream): Int {
    val res = backend.duplicates()
    val dupFileCount = res.groups.sumOf { (it.items.size - 1).coerceAtLeast(0) }
    if (asJson) {
      val groupsArr = JSONArray()
      for (g in res.groups) {
        val itemsArr = JSONArray()
        for (item in g.items) {
          val o = JSONObject()
            .put("id", item.file.id)
            .put("name", item.file.name)
            .put("path", McpPrivacy.pathOf(item.file))
            .put("kind", McpPrivacy.kindLabel(item.file.kind))
            .put("sizeBytes", item.file.sizeBytes)
            .put("modifiedMs", item.file.modifiedMillis)
            .put("keepRecommended", item.keepRecommended)
          if (item.keepReason != null) o.put("keepReason", item.keepReason.name)
          itemsArr.put(o)
        }
        groupsArr.put(
          JSONObject()
            .put("id", g.id)
            .put("reclaimableBytes", g.reclaimableBytes)
            .put("matchLabel", g.matchLabel)
            .put("items", itemsArr),
        )
      }
      val payload = JSONObject()
        .put("groupCount", res.groups.size)
        .put("duplicateFileCount", dupFileCount)
        .put("candidateFiles", res.candidateFiles)
        .put("reclaimableBytes", res.reclaimableBytes)
        .put("readOnly", true)
        .put("groups", groupsArr)
      out.println(payload.toString())
    } else {
      out.println("Exact duplicates (read-only, private files excluded): ${res.groups.size} group(s), $dupFileCount duplicate file(s), ${res.reclaimableBytes} reclaimable bytes")
      for ((idx, g) in res.groups.withIndex()) {
        out.println("${idx + 1}. ${g.matchLabel} (${g.items.size} copies, ${g.reclaimableBytes} reclaimable bytes)")
        for (item in g.items) {
          val tag = if (item.keepRecommended) "[KEEP${item.keepReason?.let { ":$it" } ?: ""}]" else "[DUP]"
          out.println("   $tag ${McpPrivacy.pathOf(item.file)} (${item.file.sizeBytes} bytes)")
        }
      }
    }
    return EXIT_OK
  }

  private fun runOrganize(backend: McpBackend, parsed: ParsedCli, out: PrintStream, err: PrintStream): Int {
    val orgBackend = backend as? OrganizeCliBackend ?: run {
      err.println("Organize is not supported on this backend.")
      return EXIT_USAGE
    }
    if (parsed.dryRun && parsed.apply) {
      err.println("Cannot combine --dry-run and --apply.")
      return EXIT_USAGE
    }
    val undoBatchId = parsed.undoBatchId?.trim()?.takeIf { it.isNotEmpty() }
    if (undoBatchId != null) {
      val res = orgBackend.organizeUndo(undoBatchId)
      if (parsed.json) {
        val errObj = JSONObject()
        for ((k, v) in res.errors) errObj.put(k, v)
        val payload = JSONObject()
          .put("mode", "undo")
          .put("batchId", res.batchId)
          .put("restoredCount", res.restoredCount)
          .put("failedPaths", JSONArray(res.failedPaths))
          .put("errors", errObj)
        out.println(payload.toString())
      } else {
        out.println("Undo batch ${res.batchId}: restored ${res.restoredCount} file(s), ${res.failedPaths.size} error(s)")
        for ((p, msg) in res.errors) out.println("  ! $p: $msg")
      }
      return if (res.restoredCount == 0 && res.failedPaths.isNotEmpty()) EXIT_NOT_ACCESSIBLE else EXIT_OK
    }

    val folder = parsed.positional.joinToString(" ").trim()
    if (folder.isEmpty()) {
      err.println("Missing required <folder> for organize (or pass --undo <batch-id>).")
      err.println(USAGE)
      return EXIT_USAGE
    }
    val strategy = parseOrganizeStrategy(parsed.by) ?: run {
      err.println("Invalid --by: ${parsed.by} (expected smart|similar|type|date|type-date)")
      return EXIT_USAGE
    }

    // Strictly --dry-run by default unless --apply is explicitly passed.
    if (!parsed.apply) {
      val plan = orgBackend.organizePlan(folder, strategy, parsed.dest) ?: run {
        err.println(McpProtocolHandler.MSG_FOLDER_INACCESSIBLE)
        return EXIT_NOT_ACCESSIBLE
      }
      if (parsed.json) {
        out.println(organizationPlanToJson(plan, dryRun = true, applyResult = null).toString())
      } else {
        renderOrganizePlanHuman(plan, dryRun = true, applyResult = null, out = out)
      }
      return EXIT_OK
    }

    val applied = orgBackend.organizeApply(folder, strategy, parsed.dest) ?: run {
      err.println(McpProtocolHandler.MSG_FOLDER_INACCESSIBLE)
      return EXIT_NOT_ACCESSIBLE
    }
    val (plan, res) = applied
    if (parsed.json) {
      out.println(organizationPlanToJson(plan, dryRun = false, applyResult = res).toString())
    } else {
      renderOrganizePlanHuman(plan, dryRun = false, applyResult = res, out = out)
    }
    return EXIT_OK
  }

  private fun parseOrganizeStrategy(raw: String?): trawl.desktop.clean.OrganizeStrategy? =
    when (raw?.lowercase(Locale.ROOT)?.trim().orEmpty()) {
      "", "smart" -> trawl.desktop.clean.OrganizeStrategy.SMART_TOPICS_MAGNET
      "similar" -> trawl.desktop.clean.OrganizeStrategy.SIMILAR_ITEMS
      "type" -> trawl.desktop.clean.OrganizeStrategy.FILE_TYPE
      "date" -> trawl.desktop.clean.OrganizeStrategy.YEAR_MONTH
      "type-date", "typedate" -> trawl.desktop.clean.OrganizeStrategy.TYPE_AND_DATE
      else -> null
    }

  private fun organizationPlanToJson(
    plan: trawl.desktop.clean.OrganizationPlan,
    dryRun: Boolean,
    applyResult: trawl.desktop.clean.OrganizationApplyResult?,
  ): JSONObject {
    val foldersArr = JSONArray()
    for (f in plan.folders) {
      val movesArr = JSONArray()
      for (m in f.moves) {
        val mo = JSONObject()
          .put("id", m.file.id)
          .put("name", m.file.name)
          .put("sourcePath", m.sourcePath)
          .put("kind", McpPrivacy.kindLabel(m.file.kind))
        if (m.matchScore != null) mo.put("matchScore", m.matchScore.toDouble())
        movesArr.put(mo)
      }
      val fo = JSONObject()
        .put("id", f.id)
        .put("name", f.name)
        .put("destDir", f.destDir)
        .put("isExistingFolder", f.isExistingFolder)
        .put("fileCount", f.moves.size)
        .put("moves", movesArr)
      if (f.matchScore != null) fo.put("matchScore", f.matchScore.toDouble())
      foldersArr.put(fo)
    }
    val payload = JSONObject()
      .put("mode", if (dryRun) "dry-run" else "apply")
      .put("dryRun", dryRun)
      .put("sourceLabel", plan.sourceLabel)
      .put("destinationRoot", plan.destinationRoot)
      .put("strategy", plan.strategy.name)
      .put("folderCount", plan.folders.size)
      .put("totalFilesToMove", plan.totalMoves)
      .put("untouchedCount", plan.untouched.size)
      .put("tookMs", plan.tookMs)
      .put("folders", foldersArr)
    if (applyResult != null) {
      val errObj = JSONObject()
      for ((k, v) in applyResult.errors) errObj.put(k, v)
      payload.put("batchId", applyResult.batchId ?: JSONObject.NULL)
      payload.put("movedCount", applyResult.movedCount)
      payload.put("skippedCount", applyResult.skippedCount)
      payload.put("failedPaths", JSONArray(applyResult.failedPaths))
      payload.put("errors", errObj)
    }
    return payload
  }

  private fun renderOrganizePlanHuman(
    plan: trawl.desktop.clean.OrganizationPlan,
    dryRun: Boolean,
    applyResult: trawl.desktop.clean.OrganizationApplyResult?,
    out: PrintStream,
  ) {
    val header = if (dryRun) {
      "Organize preview (dry-run, zero files moved): ${plan.totalMoves} file(s) -> ${plan.folders.size} folder(s), ${plan.untouched.size} untouched"
    } else {
      val moved = applyResult?.movedCount ?: 0
      val skipped = applyResult?.skippedCount ?: 0
      val batch = applyResult?.batchId ?: "none"
      "Organize applied (batch $batch): moved $moved file(s), skipped $skipped, ${applyResult?.failedPaths?.size ?: 0} error(s)"
    }
    out.println(header)
    out.println("  Strategy: ${plan.strategy.name} · Destination: ${plan.destinationRoot}")
    for ((idx, f) in plan.folders.withIndex()) {
      val tag = if (f.isExistingFolder) "[MAGNET]" else "[NEW]"
      val score = f.matchScore?.let { " (${(it * 100).toInt()}%)" }.orEmpty()
      out.println("  ${idx + 1}. $tag ${f.name} -> ${f.destDir} (${f.moves.size} file(s))$score")
      for (m in f.moves) {
        out.println("     - ${m.file.name}")
      }
    }
    if (applyResult != null) {
      for ((p, msg) in applyResult.errors) out.println("  ! $p: $msg")
      if (applyResult.batchId != null) {
        out.println("  Undo anytime: trawl organize --undo ${applyResult.batchId}")
      }
    }
  }

  private fun renderFolderHuman(payload: JSONObject, out: PrintStream) {
    out.println("Folder: ${payload.optString("folder")} (${payload.optInt("totalVisibleFiles", 0)} visible file(s), private files excluded)")
    val counts = payload.optJSONObject("countsByKind")
    if (counts != null && counts.length() > 0) {
      val keys = ArrayList<String>()
      val it = counts.keys()
      while (it.hasNext()) keys += it.next().toString()
      out.println("  By kind: " + keys.joinToString(", ") { k -> "$k=${counts.optInt(k)}" })
    }
    val dr = if (payload.has("dateRange") && !payload.isNull("dateRange")) payload.optJSONObject("dateRange") else null
    if (dr != null) {
      out.println("  Date range: ${dr.optString("earliestIso")} .. ${dr.optString("latestIso")}")
    }
    val subs = payload.optJSONArray("subfolders") ?: JSONArray()
    if (subs.length() > 0) {
      out.println("  Subfolders (${subs.length()}):")
      for (i in 0 until subs.length()) {
        val sf = subs.getJSONObject(i)
        out.println("    - ${sf.optString("name")} (${sf.optInt("visibleFiles")})")
      }
    }
    val samples = payload.optJSONArray("sampleFiles") ?: JSONArray()
    if (samples.length() > 0) {
      out.println("  Sample files (${samples.length()}):")
      for (i in 0 until samples.length()) {
        val f = samples.getJSONObject(i)
        val snippet = f.optString("snippet").takeIf { it.isNotBlank() }
        val suffix = if (snippet != null) " — $snippet" else ""
        out.println("    ${i + 1}. [${f.optString("kind")}] ${f.optString("name")}$suffix")
      }
    }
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

  private fun parseKind(raw: String?): KindFilter? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return KindFilter.ALL
    return FileKindFilter.parse(trimmed)?.toKindFilter()
  }

  private fun parseDateRange(
    raw: String?,
    clock: () -> ZonedDateTime,
    weekStart: () -> DayOfWeek,
  ): DateRange? = when (raw?.lowercase(Locale.ROOT)?.trim().orEmpty()) {
    "", "any" -> null
    "today" -> DateParser.preset(DatePreset.TODAY, clock(), weekStart()).range
    "week" -> DateParser.preset(DatePreset.THIS_WEEK, clock(), weekStart()).range
    "month" -> DateParser.preset(DatePreset.THIS_MONTH, clock(), weekStart()).range
    "year" -> DateParser.preset(DatePreset.THIS_YEAR, clock(), weekStart()).range
    else -> null
  }

  private data class ParsedCli(
    val subcommand: String,
    val positional: List<String>,
    val limit: Int?,
    val maxChars: Int?,
    val kind: String?,
    val dateRange: String?,
    val query: String?,
    val json: Boolean,
    val help: Boolean,
    val version: Boolean = false,
    val offset: Int? = null,
    val page: Int? = null,
    val startSeconds: Int? = null,
    val by: String? = null,
    val dest: String? = null,
    val dryRun: Boolean = false,
    val apply: Boolean = false,
    val undoBatchId: String? = null,
  )

  private fun parseArgs(args: List<String>): ParsedCli? {
    val positional = ArrayList<String>()
    var subcommand: String? = null
    var limit: Int? = null
    var maxChars: Int? = null
    var offset: Int? = null
    var page: Int? = null
    var startSeconds: Int? = null
    var kind: String? = null
    var dateRange: String? = null
    var query: String? = null
    var by: String? = null
    var dest: String? = null
    var dryRun = false
    var apply = false
    var undoBatchId: String? = null
    var json = false
    var help = false
    var version = false

    var i = 0
    while (i < args.size) {
      val a = args[i]
      when (a) {
        "--cli", "--no-embed" -> i++
        "--json" -> { json = true; i++ }
        "--dry-run" -> { dryRun = true; i++ }
        "--apply" -> { apply = true; i++ }
        "--help", "-h" -> { help = true; i++ }
        "--version", "-v" -> { version = true; i++ }
        "--data-dir" -> { if (i + 1 >= args.size) return null; i += 2 }
        "--limit" -> {
          if (i + 1 >= args.size) return null
          limit = args[i + 1].toIntOrNull() ?: return null
          i += 2
        }
        "--max-chars" -> {
          if (i + 1 >= args.size) return null
          maxChars = args[i + 1].toIntOrNull() ?: return null
          i += 2
        }
        "--offset" -> {
          if (i + 1 >= args.size) return null
          offset = args[i + 1].toIntOrNull() ?: return null
          i += 2
        }
        "--page" -> {
          if (i + 1 >= args.size) return null
          page = args[i + 1].toIntOrNull() ?: return null
          i += 2
        }
        "--start-seconds" -> {
          if (i + 1 >= args.size) return null
          startSeconds = args[i + 1].toIntOrNull() ?: return null
          i += 2
        }
        "--kind" -> {
          if (i + 1 >= args.size) return null
          kind = args[i + 1]
          i += 2
        }
        "--date-range" -> {
          if (i + 1 >= args.size) return null
          dateRange = args[i + 1]
          i += 2
        }
        "--query" -> {
          if (i + 1 >= args.size) return null
          query = args[i + 1]
          i += 2
        }
        "--by" -> {
          if (i + 1 >= args.size) return null
          by = args[i + 1]
          i += 2
        }
        "--dest" -> {
          if (i + 1 >= args.size) return null
          dest = args[i + 1]
          i += 2
        }
        "--undo" -> {
          if (i + 1 >= args.size) return null
          undoBatchId = args[i + 1]
          i += 2
        }
        else -> {
          if (a.startsWith("-")) return null
          if (subcommand == null) subcommand = a.lowercase(Locale.ROOT)
          else positional += a
          i++
        }
      }
    }
    if (help) return ParsedCli("help", emptyList(), null, null, null, null, null, json, help = true, version = false)
    if (version) return ParsedCli("version", emptyList(), null, null, null, null, null, json, help = false, version = true)
    val sub = subcommand ?: return null
    return ParsedCli(
      subcommand = sub,
      positional = positional,
      limit = limit,
      maxChars = maxChars,
      kind = kind,
      dateRange = dateRange,
      query = query,
      json = json,
      help = false,
      version = false,
      offset = offset,
      page = page,
      startSeconds = startSeconds,
      by = by,
      dest = dest,
      dryRun = dryRun,
      apply = apply,
      undoBatchId = undoBatchId,
    )
  }

  /**
   * Attempts a `< 100 ms` fast path over loopback `127.0.0.1:<port>/mcp` to a running Trawl Desktop GUI instance
   * (reusing its warm mmap SQ8 vectors and loaded embedder). Returns `null` when the GUI is not running so the caller
   * falls back cleanly to [StandaloneMcpBackend].
   */
  fun tryExecuteOverLoopback(
    args: List<String>,
    dataDir: File,
    out: PrintStream,
    err: PrintStream,
  ): Int? {
    val parsed = parseArgs(args) ?: run {
      err.println(USAGE)
      return EXIT_USAGE
    }
    if (parsed.help || parsed.subcommand == "help") {
      out.println(USAGE)
      return EXIT_OK
    }
    if (parsed.version || parsed.subcommand == "version") {
      out.println("Trawl ${trawl.desktop.AppInfo.VERSION}")
      return EXIT_OK
    }
    val settings = trawl.desktop.SettingsStore(dataDir).load()
    if (!settings.mcpEnabled) {
      err.println(McpProtocolHandler.MSG_DISABLED)
      return EXIT_DISABLED
    }
    if (parsed.subcommand == "duplicates" || parsed.subcommand == "organize") return null
    val token = McpTokenStore(dataDir).readExisting() ?: return null
    val callSpec = toToolCall(parsed, err) ?: return EXIT_USAGE
    val (toolName, toolArgs) = callSpec
    val result = LoopbackMcpClient.callTool(settings.mcpPort, token, toolName, toolArgs)
    val rpc = when (result) {
      is LoopbackMcpClient.CallResult.JsonRpc -> result.response
      LoopbackMcpClient.CallResult.Unavailable -> return null
    }
    if (rpc.has("error") && !rpc.isNull("error")) {
      val e = rpc.getJSONObject("error")
      val code = e.optInt("code", -1)
      val msg = e.optString("message", "MCP error")
      err.println(msg)
      return when (code) {
        McpProtocolHandler.ERR_DISABLED -> EXIT_DISABLED
        McpProtocolHandler.ERR_LOCKED -> EXIT_LOCKED
        else -> EXIT_USAGE
      }
    }
    val resObj = rpc.optJSONObject("result") ?: return null
    if (resObj.optBoolean("isError", false)) {
      val content = resObj.optJSONArray("content")
      val msg = content?.optJSONObject(0)?.optString("text")?.takeIf { it.isNotBlank() } ?: McpProtocolHandler.MSG_FILE_INACCESSIBLE
      err.println(msg)
      return EXIT_NOT_ACCESSIBLE
    }
    val payload = resObj.optJSONObject("structuredContent") ?: return null
    renderLoopbackPayload(parsed.subcommand, payload, parsed.json, out)
    return EXIT_OK
  }

  private fun toToolCall(parsed: ParsedCli, err: PrintStream): Pair<String, JSONObject>? = when (parsed.subcommand) {
    "status" -> McpProtocolHandler.TOOL_STATUS to JSONObject()
    "search" -> {
      val query = parsed.positional.joinToString(" ").trim()
      if (query.isEmpty()) {
        err.println("Missing required <query> for search.")
        err.println(USAGE)
        return null
      }
      val parsedKind = if (parsed.kind.isNullOrBlank()) null else FileKindFilter.parse(parsed.kind)
      if (!parsed.kind.isNullOrBlank() && parsedKind?.toKindFilter() == null) {
        err.println("Invalid --kind: ${parsed.kind} (expected all|photos|screenshots|documents|videos|audio)")
        return null
      }
      val dr = parsed.dateRange?.lowercase(Locale.ROOT)?.trim().orEmpty()
      if (dr.isNotEmpty() && dr !in setOf("any", "today", "week", "month", "year")) {
        err.println("Invalid --date-range: ${parsed.dateRange} (expected any|today|week|month|year)")
        return null
      }
      val limit = (parsed.limit ?: McpProtocolHandler.SEARCH_DEFAULT_LIMIT).coerceIn(1, McpProtocolHandler.SEARCH_MAX_LIMIT)
      val a = JSONObject().put("query", query).put("limit", limit)
      if (parsedKind != null) a.put("kind", parsedKind.wireKey)
      if (dr.isNotEmpty()) a.put("dateRange", dr)
      McpProtocolHandler.TOOL_SEARCH to a
    }
    "similar" -> {
      val path = parsed.positional.firstOrNull()?.trim().orEmpty()
      if (path.isEmpty()) {
        err.println("Missing required <path> for similar.")
        err.println(USAGE)
        return null
      }
      val limit = (parsed.limit ?: McpProtocolHandler.SIMILAR_DEFAULT_LIMIT).coerceIn(1, McpProtocolHandler.SIMILAR_MAX_LIMIT)
      McpProtocolHandler.TOOL_FIND_SIMILAR to JSONObject().put("path", path).put("limit", limit)
    }
    "excerpt" -> {
      val path = parsed.positional.firstOrNull()?.trim().orEmpty()
      if (path.isEmpty()) {
        err.println("Missing required <path> for excerpt.")
        err.println(USAGE)
        return null
      }
      if (parsed.page != null && parsed.page < 1) {
        err.println("Invalid --page: ${parsed.page} (expected >= 1)")
        return null
      }
      val maxChars = (parsed.maxChars ?: McpPrivacy.EXCERPT_DEFAULT_CHARS)
        .coerceIn(McpPrivacy.EXCERPT_MIN_CHARS, McpPrivacy.EXCERPT_MAX_CHARS)
      val a = JSONObject().put("path", path).put("maxChars", maxChars)
      parsed.query?.takeIf { it.isNotBlank() }?.let { a.put("query", it) }
      parsed.offset?.let { a.put("offset", it.coerceAtLeast(0)) }
      parsed.page?.let { a.put("page", it) }
      parsed.startSeconds?.let { a.put("startSeconds", it.coerceAtLeast(0)) }
      McpProtocolHandler.TOOL_READ_EXCERPT to a
    }
    "folder" -> {
      val folder = parsed.positional.joinToString(" ").trim()
      if (folder.isEmpty()) {
        err.println("Missing required <path> for folder.")
        err.println(USAGE)
        return null
      }
      val limit = (parsed.limit ?: McpProtocolHandler.FOLDER_DEFAULT_LIMIT)
        .coerceIn(1, McpProtocolHandler.FOLDER_MAX_LIMIT)
      McpProtocolHandler.TOOL_FOLDER_OVERVIEW to JSONObject().put("folder", folder).put("limit", limit)
    }
    else -> {
      err.println("Unknown subcommand: ${parsed.subcommand}")
      err.println(USAGE)
      null
    }
  }

  private fun renderLoopbackPayload(subcommand: String, payload: JSONObject, asJson: Boolean, out: PrintStream) {
    if (asJson) {
      out.println(payload.toString())
      return
    }
    when (subcommand) {
      "status" -> {
        out.println("Trawl local index status (read-only, private files excluded)")
        out.println("  Visible indexed files: ${payload.optInt("totalVisibleFiles", 0)}")
        val counts = payload.optJSONObject("countsByKind")
        if (counts != null && counts.length() > 0) {
          val keys = ArrayList<String>()
          val it = counts.keys()
          while (it.hasNext()) keys += it.next().toString()
          out.println("  By kind: " + keys.joinToString(", ") { k -> "$k=${counts.optInt(k)}" })
        }
        val roots = payload.optJSONArray("watchedRoots") ?: JSONArray()
        out.println("  Watched roots: ${roots.length()}")
        for (i in 0 until roots.length()) out.println("    - ${roots.optString(i)}")
        out.println("  Model ready: ${payload.optBoolean("modelReady")} (vectors loaded: ${payload.optInt("vectorsLoaded")})")
        val priv = payload.optJSONObject("privacy") ?: JSONObject()
        out.println("  Privacy: appLock=${priv.optBoolean("appLockEnabled")}, blur=${priv.optBoolean("blurEnabled")}, excludesPrivateFiles=${priv.optBoolean("excludesPrivateFiles", true)}")
      }
      "search" -> {
        val results = payload.optJSONArray("results") ?: JSONArray()
        out.println("Search \"${payload.optString("query")}\": ${results.length()} result(s)")
        for (i in 0 until results.length()) {
          val h = results.getJSONObject(i)
          val loc = buildList {
            if (h.has("page") && !h.isNull("page")) add("p.${h.optInt("page")}")
            if (h.has("momentMs") && !h.isNull("momentMs")) add("@${h.optLong("momentMs")}ms")
          }.joinToString(" ")
          val suffix = if (loc.isNotEmpty()) " ($loc)" else ""
          out.println("${i + 1}. [${h.optString("kind")}/${h.optString("matchReason")}] ${h.optString("path")}$suffix")
          h.optString("snippet").takeIf { it.isNotBlank() }?.let { out.println("   $it") }
        }
      }
      "similar" -> {
        val results = payload.optJSONArray("results") ?: JSONArray()
        out.println("Similar to ${payload.optString("seedPath")}: ${results.length()} result(s)")
        for (i in 0 until results.length()) {
          val h = results.getJSONObject(i)
          out.println("${i + 1}. [${h.optString("kind")}] ${h.optString("path")}")
        }
      }
      "excerpt" -> renderExcerptHuman(payload, out)
      "folder" -> renderFolderHuman(payload, out)
    }
  }

  private const val USAGE =
    "Usage: trawl <status|search|similar|excerpt|folder|duplicates|organize> [args] [--json]\n" +
      "  trawl status [--json]\n" +
      "  trawl search \"<query>\" [--kind all|photos|screenshots|documents|videos|audio] [--date-range any|today|week|month|year] [--limit N] [--json]\n" +
      "  trawl similar \"<path>\" [--limit N] [--json]\n" +
      "  trawl excerpt \"<path>\" [--query Q] [--max-chars N] [--offset N] [--page N] [--start-seconds N] [--json]\n" +
      "  trawl folder \"<path>\" [--limit N] [--json]\n" +
      "  trawl duplicates [--json]\n" +
      "  trawl organize \"<folder>\" [--by smart|similar|type|date|type-date] [--dest \"<dir>\"] [--dry-run|--apply] [--json]\n" +
      "  trawl organize --undo <batch-id> [--json]\n" +
      "  trawl mcp          (stdio MCP JSON-RPC 2.0 server)"
}

/** Process entry point for `Trawl --cli ...` / `trawl status|search|similar|excerpt`: headless, loopback fast-path, clean exit. */
object McpCliMain {
  fun run(args: Array<String>) {
    System.setProperty("java.awt.headless", "true")
    val cliOut: PrintStream = System.out
    System.setOut(System.err)

    var dataDirOverride: String? = null
    var noEmbed = false
    var i = 0
    while (i < args.size) {
      when (args[i]) {
        "--data-dir" -> if (i + 1 < args.size) { dataDirOverride = args[i + 1]; i += 2; continue }
        "--no-embed" -> noEmbed = true
      }
      i++
    }
    val dataDir = dataDirOverride?.takeIf { it.isNotBlank() }?.let(::File) ?: Platform.dataDir()
    val argList = args.toList()
    val code = McpCli.tryExecuteOverLoopback(argList, dataDir, cliOut, System.err)
      ?: StandaloneMcpBackend(dataDir, enableEmbeddings = !noEmbed).use { backend ->
        McpCli.execute(argList, backend, cliOut, System.err)
      }
    cliOut.flush()
    System.err.flush()
    exitProcess(code)
  }
}
