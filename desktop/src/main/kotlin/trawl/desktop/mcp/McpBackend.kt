package trawl.desktop.mcp

import com.craneai.findr.core.DateRange
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.Locator
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.PrivateLook
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SearchResults
import com.craneai.findr.core.SortOrder
import com.craneai.findr.engine.QueryLanguage
import com.craneai.findr.engine.SpeechLanguageGate
import com.craneai.findr.engine.WordWeightPolicy
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.PrivacyRules
import com.craneai.findr.index.SegmentKind
import com.craneai.findr.index.intOrNull
import com.craneai.findr.index.longOrNull
import com.craneai.findr.index.textOrNull
import com.craneai.findr.search.LocalKeywords
import com.craneai.findr.search.Searcher
import com.craneai.findr.search.TwoStage
import com.craneai.findr.search.VectorFormat
import com.craneai.findr.search.VectorIndex
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.time.Instant
import kotlinx.coroutines.runBlocking
import trawl.desktop.ClasspathAssets
import trawl.desktop.Crawler
import trawl.desktop.DesktopEmbedder
import trawl.desktop.IndexService
import trawl.desktop.ModelSetup
import trawl.desktop.SafePath
import trawl.desktop.Scope
import trawl.desktop.SearchApi
import trawl.desktop.Settings
import trawl.desktop.SettingsStore
import trawl.desktop.privacy.LoadState
import trawl.desktop.privacy.PrivacyController
import trawl.desktop.privacy.PrivacySettings
import trawl.desktop.privacy.PrivacyStore

data class McpSearchHit(
  val id: Long,
  val name: String,
  val path: String,
  val kind: String,
  val sizeBytes: Long,
  val modifiedMs: Long,
  val snippet: String?,
  val momentMs: Long?,
  val page: Int?,
  val matchReason: String,
)

data class McpSearchResponse(
  val query: String,
  val hits: List<McpSearchHit>,
  val indexIncomplete: Boolean,
)

data class McpSimilarResponse(
  val seedPath: String,
  val hits: List<McpSearchHit>,
)

data class McpExcerptResponse(
  val id: Long,
  val name: String,
  val path: String,
  val kind: String,
  val sizeBytes: Long,
  val modifiedMs: Long,
  val excerpt: String,
  val truncated: Boolean,
  val offset: Int = 0,
  val totalChars: Int = excerpt.length,
  val hasMore: Boolean = truncated,
  val nextOffset: Int? = if (hasMore) offset + excerpt.length else null,
  val totalPages: Int? = null,
  val durationSeconds: Int? = null,
  val hint: String? = null,
)

data class McpStatusResponse(
  val countsByKind: Map<String, Int>,
  val totalVisibleFiles: Int,
  val watchedRoots: List<String>,
  val modelReady: Boolean,
  val vectorsLoaded: Int,
  val appLockEnabled: Boolean,
  val blurEnabled: Boolean,
  val excludesPrivateFiles: Boolean = true,
  val readOnly: Boolean = true,
)

data class McpDateRangeSummary(
  val earliestMs: Long,
  val latestMs: Long,
  val earliestIso: String,
  val latestIso: String,
)

data class McpSubfolderSummary(
  val name: String,
  val path: String,
  val visibleFiles: Int,
)

data class McpFolderSampleFile(
  val id: Long,
  val name: String,
  val path: String,
  val kind: String,
  val sizeBytes: Long,
  val modifiedMs: Long,
  val snippet: String?,
)

data class McpFolderOverviewResponse(
  val folder: String,
  val totalVisibleFiles: Int,
  val countsByKind: Map<String, Int>,
  val dateRange: McpDateRangeSummary?,
  val subfolders: List<McpSubfolderSummary>,
  val sampleFiles: List<McpFolderSampleFile>,
)

data class McpDuplicatesResponse(
  val groups: List<trawl.desktop.clean.DuplicateGroup>,
  val candidateFiles: Int,
  val reclaimableBytes: Long,
)

/**
 * Strictly read-only backend backing both the pure `stdio` (`Trawl --mcp`) and optional loopback HTTP MCP transports.
 * Zero file-mutation or deletion methods exist on this interface.
 */
interface McpBackend {
  /** Opt-in gate: false unless `Settings.mcpEnabled == true`. */
  fun isEnabled(): Boolean

  /** Hard App Lock gate: true when Trawl's App Lock is active/locked (fails closed). */
  fun isLocked(): Boolean

  fun search(query: String, filter: KindFilter, dateRange: DateRange?, limit: Int): McpSearchResponse

  /** Returns null when [path] is not in Trawl's index or is excluded for privacy (uniform refusal, no existence oracle). */
  fun findSimilar(path: String, limit: Int): McpSimilarResponse?

  /** Returns null when [path] is not in Trawl's index or is excluded for privacy (never reads arbitrary files from disk). */
  fun readExcerpt(
    path: String,
    maxChars: Int,
    query: String? = null,
    offset: Int = 0,
    page: Int? = null,
    startSeconds: Int? = null,
  ): McpExcerptResponse?

  /** Returns null when [folder] is outside allowed roots or is a private folder (uniform refusal, no existence oracle). */
  fun folderOverview(folder: String, limit: Int): McpFolderOverviewResponse?

  /** Read-only 3-stage exact duplicate scan strictly within allowed non-private scope (zero file mutation). */
  fun duplicates(): McpDuplicatesResponse

  fun status(): McpStatusResponse
}

/**
 * Local CLI-only organization backend (`trawl organize ...`). Kept intentionally separate from the strictly read-only
 * [McpBackend] so MCP JSON-RPC transports (`McpProtocolHandler`) never expose file-moving tools.
 */
interface OrganizeCliBackend {
  /** Pure read-only organization plan for [folder]; returns null when [folder] or [destDir] is outside allowed scope. */
  fun organizePlan(
    folder: String,
    strategy: trawl.desktop.clean.OrganizeStrategy,
    destDir: String? = null,
  ): trawl.desktop.clean.OrganizationPlan?

  /** Executes an explicit `--apply` organization plan with collision safety + SQLite undo journal. */
  fun organizeApply(
    folder: String,
    strategy: trawl.desktop.clean.OrganizeStrategy,
    destDir: String? = null,
  ): Pair<trawl.desktop.clean.OrganizationPlan, trawl.desktop.clean.OrganizationApplyResult>?

  /** Replays a previous organization batch in reverse order, restoring paths and removing empty created folders. */
  fun organizeUndo(batchId: String): trawl.desktop.clean.OrganizationUndoResult
}

/** Shared privacy & index-reading helpers enforced identically across live and standalone MCP backends. */
object McpPrivacy {
  /**
   * Hard privacy exclusion: every file marked sensitive (manually or via private folder) OR scored as private-looking
   * (`looksPrivate >= PrivateLook.THRESHOLD`, 0.9f) is unconditionally excluded from ALL MCP responses.
   */
  fun isExcluded(file: IndexedFile): Boolean =
    file.sensitive || PrivateLook.blurs(file.looksPrivate, PrivateLook.THRESHOLD)

  fun pathOf(file: IndexedFile): String =
    runCatching { Paths.get(URI(file.uri)).toFile().absolutePath }.getOrDefault(file.uri)

  fun kindLabel(kind: FileKind): String = when (kind) {
    FileKind.IMAGE -> "photo"
    FileKind.SCREENSHOT -> "screenshot"
    FileKind.DOCUMENT -> "document"
    FileKind.PDF -> "pdf"
    FileKind.VIDEO -> "video"
    FileKind.AUDIO -> "audio"
    FileKind.OTHER -> "other"
  }

  fun reasonLabel(reason: MatchReason): String = when (reason) {
    MatchReason.MEANING -> "meaning"
    MatchReason.WORDS -> "words"
    MatchReason.BOTH -> "both"
  }

  fun cleanSnippet(raw: String?): String? =
    raw?.replace("«", "")?.replace("»", "")?.trim()?.takeIf { it.isNotEmpty() }

  /** Resolves an absolute file path to its indexed row, matching normalized or canonical path URIs; null when absent or skipped. */
  fun findIndexedFileByPath(store: IndexStore, rawPath: String): IndexedFile? {
    val trimmed = rawPath.trim()
    if (trimmed.isEmpty()) return null
    val candidates = LinkedHashSet<String>()
    SafePath.of(trimmed)?.toUri()?.toString()?.let { candidates += it }
    runCatching { File(trimmed).canonicalFile.toPath().toUri().toString() }.getOrNull()?.let { candidates += it }
    if (candidates.isEmpty()) return null
    return store.read { db ->
      for (uri in candidates) {
        var found: IndexedFile? = null
        db.query(
          "SELECT ${IndexStore.FILE_COLUMNS}, sensitive, looks_private, date_ms FROM files " +
            "WHERE volume = ? AND uri = ? AND state != 'skipped' LIMIT 1",
          Crawler.VOLUME,
          uri,
        ) { s ->
          found = IndexedFile(
            id = s.getLong(0),
            uri = s.getText(1),
            relativePath = s.getText(2),
            name = s.getText(3),
            kind = runCatching { FileKind.valueOf(s.getText(4)) }.getOrDefault(FileKind.OTHER),
            mimeType = s.textOrNull(5),
            sizeBytes = s.getLong(6),
            modifiedMillis = s.getLong(7),
            width = s.intOrNull(8),
            height = s.intOrNull(9),
            durationMs = s.longOrNull(10),
            pageCount = s.intOrNull(11),
            sensitiveFlags = s.getLong(12).toInt(),
            looksPrivate = if (!s.isNull(13)) s.getDouble(13).toFloat().takeIf { it >= 0f } else null,
            dateMillis = s.getLong(14).takeIf { it > 0L } ?: s.getLong(7),
          )
        }
        if (found != null) return@read found
      }
      null
    }
  }

  private data class IndexedTextSegment(
    val kind: SegmentKind,
    val locStart: Long?,
    val locEnd: Long?,
    val text: String,
  )

  data class ExcerptSlice(
    val excerpt: String,
    val offset: Int,
    val totalChars: Int,
    val hasMore: Boolean,
    val nextOffset: Int?,
    val hint: String?,
  )

  private val EXCERPT_KINDS = listOf(
    SegmentKind.CHUNK,
    SegmentKind.PAGE,
    SegmentKind.OCR,
    SegmentKind.TRANSCRIPT,
    SegmentKind.SOUND,
  )

  /**
   * Reads non-empty text segments of [fileId] in deterministic `ORDER BY s.id`, transparently dual-reading from
   * v8 `segment_text.body_zstd` and `fts.body` along with each segment's kind and `loc_start`/`loc_end` locators.
   */
  private fun readIndexedTextSegments(store: IndexStore, fileId: Long): List<IndexedTextSegment> = store.read { db ->
    val inKinds = EXCERPT_KINDS.joinToString(",") { "'${it.db}'" }
    val out = ArrayList<IndexedTextSegment>()
    if (store.hasSegmentTextTable) {
      db.query(
        "SELECT s.kind, s.loc_start, s.loc_end, st.body_zstd, f.body FROM segments s " +
          "LEFT JOIN segment_text st ON st.segment_id = s.id LEFT JOIN fts f ON f.rowid = s.id " +
          "WHERE s.file = ? AND s.kind IN ($inKinds) ORDER BY s.id",
        fileId,
      ) { s ->
        val kind = SegmentKind.of(s.getText(0))
        val locStart = s.longOrNull(1)
        val locEnd = s.longOrNull(2)
        val zstd = if (s.isNull(3)) null else s.getBlob(3)
        val ftsBody = s.textOrNull(4)
        val text = store.decodeSegmentText(zstd, ftsBody)?.trim()
        if (!text.isNullOrEmpty()) out += IndexedTextSegment(kind, locStart, locEnd, text)
      }
    } else {
      db.query(
        "SELECT s.kind, s.loc_start, s.loc_end, f.body FROM segments s JOIN fts f ON f.rowid = s.id " +
          "WHERE s.file = ? AND s.kind IN ($inKinds) ORDER BY s.id",
        fileId,
      ) { s ->
        val kind = SegmentKind.of(s.getText(0))
        val locStart = s.longOrNull(1)
        val locEnd = s.longOrNull(2)
        val text = s.textOrNull(3)?.trim()
        if (!text.isNullOrEmpty()) out += IndexedTextSegment(kind, locStart, locEnd, text)
      }
    }
    out
  }

  /**
   * Reads bounded, statelessly paginated indexed text strictly from SQLite (`chunk`, `page`, `ocr`, `transcript`, `sound`).
   * Never reads raw files from disk.
   *
   * Supports progressive disclosure via:
   *  - [offset]: 0-based character cursor into the indexed text (clamped `>= 0`).
   *  - [page]: 1-based page jump for paged documents/PDFs using segment `loc_start`/`loc_end` locators.
   *  - [startSeconds]: start timestamp jump (seconds) for audio/video transcripts using segment `loc_start`/`loc_end` ms.
   *  - [query]: prioritizes matching passages first (backwards-compatible targeted jump).
   */
  fun readExcerptSliceFromStore(
    store: IndexStore,
    file: IndexedFile,
    maxChars: Int,
    query: String? = null,
    offset: Int = 0,
    page: Int? = null,
    startSeconds: Int? = null,
  ): ExcerptSlice {
    val cap = maxChars.coerceIn(EXCERPT_MIN_CHARS, EXCERPT_MAX_CHARS)
    val safeOffset = offset.coerceAtLeast(0)
    val totalPages = file.pageCount?.takeIf { it > 0 }
    val durationSeconds = file.durationMs?.takeIf { it > 0L }?.let { (it / 1000L).toInt().coerceAtLeast(1) }
    val segments = readIndexedTextSegments(store, file.id)
    if (segments.isEmpty()) {
      return ExcerptSlice(excerpt = "", offset = 0, totalChars = 0, hasMore = false, nextOffset = null, hint = null)
    }

    val terms = query?.trim()?.lowercase()?.split(Regex("[^\\p{L}\\p{N}]+"))?.filter { it.length >= 2 }?.distinct().orEmpty()
    val useQueryOrder = terms.isNotEmpty() && page == null && startSeconds == null

    val ordered: List<IndexedTextSegment> = if (!useQueryOrder) {
      segments
    } else {
      val scored = segments.mapIndexed { idx, seg ->
        val lower = seg.text.lowercase()
        val hits = terms.count { it in lower }
        Triple(idx, hits, seg)
      }
      val matched = scored.filter { it.second > 0 }
        .sortedWith(compareByDescending<Triple<Int, Int, IndexedTextSegment>> { it.second }.thenBy { it.first })
      val rest = scored.filter { it.second == 0 }
      (matched + rest).map { it.third }
    }

    // Build canonical joined document text and record each segment's exact start char offset.
    val segStarts = IntArray(ordered.size)
    val fullSb = StringBuilder()
    for (i in ordered.indices) {
      if (i > 0) fullSb.append("\n\n")
      segStarts[i] = fullSb.length
      fullSb.append(ordered[i].text)
    }
    val fullText = fullSb.toString()
    val totalChars = fullText.length

    var baseOffset = 0
    if (page != null) {
      val targetPage = page.coerceAtLeast(1).toLong()
      val pagedIndices = ordered.indices.filter { i ->
        val seg = ordered[i]
        (seg.kind == SegmentKind.CHUNK || seg.kind == SegmentKind.PAGE) && seg.locStart != null && seg.locStart > 0L
      }
      if (pagedIndices.isNotEmpty()) {
        val hitIdx = pagedIndices.firstOrNull { i ->
          val seg = ordered[i]
          val lo = seg.locStart ?: return@firstOrNull false
          val hi = seg.locEnd ?: lo
          targetPage in lo..hi || lo >= targetPage
        }
        if (hitIdx == null) {
          return ExcerptSlice(excerpt = "", offset = totalChars, totalChars = totalChars, hasMore = false, nextOffset = null, hint = null)
        }
        baseOffset = segStarts[hitIdx]
      }
    } else if (startSeconds != null) {
      val targetMs = startSeconds.coerceAtLeast(0).toLong() * 1000L
      val timedIndices = ordered.indices.filter { i ->
        val seg = ordered[i]
        (seg.kind == SegmentKind.TRANSCRIPT || seg.kind == SegmentKind.SOUND) && seg.locStart != null
      }
      if (timedIndices.isNotEmpty()) {
        val hitIdx = timedIndices.firstOrNull { i ->
          val seg = ordered[i]
          val lo = seg.locStart ?: return@firstOrNull false
          val hi = seg.locEnd
          (hi != null && hi > targetMs) || lo >= targetMs
        }
        if (hitIdx == null) {
          return ExcerptSlice(excerpt = "", offset = totalChars, totalChars = totalChars, hasMore = false, nextOffset = null, hint = null)
        }
        baseOffset = segStarts[hitIdx]
      }
    }

    val startChar = (baseOffset.toLong() + safeOffset.toLong()).coerceAtMost(totalChars.toLong()).toInt()
    if (startChar >= totalChars) {
      return ExcerptSlice(excerpt = "", offset = totalChars, totalChars = totalChars, hasMore = false, nextOffset = null, hint = null)
    }
    val endChar = minOf(startChar + cap, totalChars)
    val excerpt = fullText.substring(startChar, endChar)
    val hasMore = endChar < totalChars
    val nextOffset = if (hasMore) endChar else null
    val hint = if (hasMore) {
      val extra = buildList {
        add("query")
        if (totalPages != null) add("page")
        if (durationSeconds != null) add("startSeconds")
      }.joinToString("/")
      "Showing chars $startChar..$endChar of $totalChars. Call trawl_read_excerpt with offset=$endChar (or pass $extra) to read more."
    } else {
      null
    }
    return ExcerptSlice(
      excerpt = excerpt,
      offset = startChar,
      totalChars = totalChars,
      hasMore = hasMore,
      nextOffset = nextOffset,
      hint = hint,
    )
  }

  /** Builds a complete [McpExcerptResponse] from an already-authorized [file] and [store]. */
  fun buildExcerptResponse(
    store: IndexStore,
    file: IndexedFile,
    filePath: String,
    maxChars: Int,
    query: String? = null,
    offset: Int = 0,
    page: Int? = null,
    startSeconds: Int? = null,
  ): McpExcerptResponse {
    val slice = readExcerptSliceFromStore(store, file, maxChars, query, offset, page, startSeconds)
    val totalPages = file.pageCount?.takeIf { it > 0 }
    val durationSeconds = file.durationMs?.takeIf { it > 0L }?.let { (it / 1000L).toInt().coerceAtLeast(1) }
    return McpExcerptResponse(
      id = file.id,
      name = file.name,
      path = filePath,
      kind = kindLabel(file.kind),
      sizeBytes = file.sizeBytes,
      modifiedMs = file.modifiedMillis,
      excerpt = slice.excerpt,
      truncated = slice.hasMore,
      offset = slice.offset,
      totalChars = slice.totalChars,
      hasMore = slice.hasMore,
      nextOffset = slice.nextOffset,
      totalPages = totalPages,
      durationSeconds = durationSeconds,
      hint = slice.hint,
    )
  }

  /** Legacy helper preserved for backwards compatibility with internal callers. */
  fun readExcerptFromStore(store: IndexStore, fileId: Long, maxChars: Int, query: String? = null): Pair<String, Boolean> {
    val stub = IndexedFile(
      id = fileId, uri = "", relativePath = "", name = "", kind = FileKind.OTHER,
      mimeType = null, sizeBytes = 0L, modifiedMillis = 0L,
    )
    val slice = readExcerptSliceFromStore(store, stub, maxChars, query)
    return slice.excerpt to slice.hasMore
  }

  /** Aggregate counts by kind excluding sensitive, private-blurred, and policy-excluded files/folders. */
  fun visibleCountsByKind(
    store: IndexStore,
    allowedUriPrefixes: List<String>? = null,
    allowedExactUris: Set<String> = emptySet(),
    excludedUriPrefixes: List<String> = emptyList(),
    excludedExactUris: Set<String> = emptySet(),
  ): Map<String, Int> {
    if (allowedUriPrefixes != null && allowedUriPrefixes.isEmpty() && allowedExactUris.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, Int>()
    store.read { db ->
      val args = ArrayList<Any?>()
      args += PrivateLook.THRESHOLD.toDouble()
      val sql = StringBuilder(
        "SELECT kind, COUNT(*) FROM files " +
          "WHERE state != 'skipped' AND sensitive = 0 AND (looks_private IS NULL OR looks_private < ?)",
      )
      if (!IndexStore.appendUriScopeSql(
          sql, args, "uri",
          allowedUriPrefixes = allowedUriPrefixes,
          allowedExactUris = allowedExactUris,
          excludedUriPrefixes = excludedUriPrefixes,
          excludedExactUris = excludedExactUris,
        )
      ) {
        return@read
      }
      sql.append(" GROUP BY kind")
      db.query(sql.toString(), *args.toTypedArray()) { s ->
        val kind = runCatching { FileKind.valueOf(s.getText(0)) }.getOrNull() ?: return@query
        val label = kindLabel(kind)
        out[label] = (out[label] ?: 0) + s.getLong(1).toInt()
      }
    }
    return out
  }

  fun visibleCountsByKind(store: IndexStore, policy: McpScopePolicy): Map<String, Int> =
    if (policy.isEmptyScope) {
      emptyMap()
    } else {
      visibleCountsByKind(
        store = store,
        allowedUriPrefixes = policy.allowedUriPrefixes,
        allowedExactUris = policy.allowedExactUris,
        excludedUriPrefixes = policy.excludedUriPrefixes,
        excludedExactUris = policy.excludedExactUris,
      )
    }

  fun toMcpHit(
    file: IndexedFile,
    snippet: String?,
    locator: Locator?,
    reason: MatchReason,
  ): McpSearchHit = McpSearchHit(
    id = file.id,
    name = file.name,
    path = pathOf(file),
    kind = kindLabel(file.kind),
    sizeBytes = file.sizeBytes,
    modifiedMs = file.modifiedMillis,
    snippet = cleanSnippet(snippet),
    momentMs = (locator as? Locator.Time)?.startMs,
    page = (locator as? Locator.Page)?.page,
    matchReason = reasonLabel(reason),
  )

  /**
   * Resolves [rawFolder] (supporting `~` expansion and unambiguous allowed-folder basenames like `"Downloads"`) and
   * enforces private-folder refusal, excluded-folder refusal (ALWAYS beats allow), and the active allow-list.
   */
  fun resolveAllowedFolder(
    rawFolder: String,
    policy: McpScopePolicy,
  ): String? {
    val trimmed = rawFolder.trim()
    if (trimmed.isEmpty()) return null
    val home = System.getProperty("user.home").orEmpty()
    var expanded = when {
      trimmed == "~" && home.isNotEmpty() -> home
      (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) && home.isNotEmpty() ->
        File(home, trimmed.substring(2)).path
      else -> trimmed
    }
    if (!File(expanded).isAbsolute) {
      val parts = expanded.replace('\\', '/').trimStart('/').split('/').filter { it.isNotEmpty() }
      if (parts.isEmpty()) return null
      val matches = policy.allowedFolderRoots.filter { File(it).name.equals(parts[0], ignoreCase = true) }
      if (matches.size != 1) return null
      expanded = if (parts.size == 1) matches[0] else File(matches[0], parts.drop(1).joinToString(File.separator)).path
    }
    val safe = SafePath.of(expanded) ?: return null
    val resolved = runCatching { safe.toFile().canonicalFile.absolutePath }.getOrElse { safe.toString() }
    if (!policy.isFolderAllowed(resolved)) return null
    return resolved
  }

  /** Reads a compact single-line snippet (`<= maxChars`, default 120) from indexed OCR/text/transcript segments (dual-read). */
  fun readShortSnippetFromStore(store: IndexStore, fileId: Long, maxChars: Int = FOLDER_SNIPPET_MAX_CHARS): String? {
    val chunks = store.segmentTextsOfFile(
      fileId,
      listOf(SegmentKind.OCR, SegmentKind.CHUNK, SegmentKind.PAGE, SegmentKind.TRANSCRIPT, SegmentKind.SOUND),
    )
    if (chunks.isEmpty()) return null
    val merged = buildString {
      for (c in chunks) {
        val cleaned = cleanSnippet(c)?.replace(WHITESPACE_RE, " ")?.trim() ?: continue
        if (cleaned.isEmpty()) continue
        if (isNotEmpty()) append(' ')
        append(cleaned)
        if (length > maxChars + 16) break
      }
    }.trim()
    if (merged.isEmpty()) return null
    if (merged.length <= maxChars) return merged
    return merged.substring(0, (maxChars - 1).coerceAtLeast(1)).trimEnd() + "…"
  }

  /**
   * Fast SQLite-only (`< 5 ms`, zero vector load) folder summary: counts by kind, earliest/latest dates, top immediate
   * child subfolders, and a diverse/recent sample of files with bounded (`<= 120` char) OCR/text snippets.
   * Unconditionally hides excluded subfolders, excluded files, private folders, sensitive files, and blurred files.
   */
  fun folderOverviewFromStore(
    store: IndexStore,
    rawFolder: String,
    policy: McpScopePolicy,
    limit: Int,
  ): McpFolderOverviewResponse? {
    val resolvedFolder = resolveAllowedFolder(rawFolder, policy) ?: return null
    val folderPrefixes = McpFolderScope.uriPrefixes(listOf(resolvedFolder))
    if (folderPrefixes.isEmpty()) return null
    val cap = limit.coerceIn(1, FOLDER_MAX_LIMIT)

    val countsByKind = LinkedHashMap<String, Int>()
    val presentKinds = ArrayList<Pair<FileKind, Int>>()
    var totalVisible = 0
    var earliestMs: Long? = null
    var latestMs: Long? = null
    val subfolderCounts = HashMap<String, Int>()
    val pickedFiles = ArrayList<IndexedFile>(cap)

    store.read { db ->
      val baseArgs = ArrayList<Any?>().apply { add(PrivateLook.THRESHOLD.toDouble()) }
      val scopeSb = StringBuilder()
      if (!IndexStore.appendUriScopeSql(
          scopeSb, baseArgs, "uri",
          allowedUriPrefixes = folderPrefixes,
          excludedUriPrefixes = policy.excludedUriPrefixes,
          excludedExactUris = policy.excludedExactUris,
        )
      ) {
        return@read
      }
      val scopeClause = scopeSb.toString()

      // 1. Counts by kind + date range in one pass
      db.query(
        "SELECT kind, COUNT(*), " +
          "MIN(CASE WHEN date_ms > 0 THEN date_ms ELSE mtime END), " +
          "MAX(CASE WHEN date_ms > 0 THEN date_ms ELSE mtime END) " +
          "FROM files " +
          "WHERE state != 'skipped' AND sensitive = 0 AND (looks_private IS NULL OR looks_private < ?)$scopeClause " +
          "GROUP BY kind",
        *baseArgs.toTypedArray(),
      ) { s ->
        val kind = runCatching { FileKind.valueOf(s.getText(0)) }.getOrNull() ?: return@query
        val cnt = s.getLong(1).toInt()
        if (cnt <= 0) return@query
        totalVisible += cnt
        presentKinds += kind to cnt
        val label = kindLabel(kind)
        countsByKind[label] = (countsByKind[label] ?: 0) + cnt
        val lo = if (!s.isNull(2)) s.getLong(2) else 0L
        val hi = if (!s.isNull(3)) s.getLong(3) else 0L
        if (lo > 0L) earliestMs = earliestMs?.let { minOf(it, lo) } ?: lo
        if (hi > 0L) latestMs = latestMs?.let { maxOf(it, hi) } ?: hi
      }

      if (totalVisible > 0) {
        // 2. Immediate child subfolder counts (fast URI prefix slicing; private & excluded subfolders never leaked)
        db.query(
          "SELECT uri FROM files " +
            "WHERE state != 'skipped' AND sensitive = 0 AND (looks_private IS NULL OR looks_private < ?)$scopeClause",
          *baseArgs.toTypedArray(),
        ) { s ->
          val uri = s.getText(0)
          val matched = folderPrefixes.firstOrNull { uri.startsWith(it) } ?: return@query
          val rest = uri.substring(matched.length)
          val slash = rest.indexOf('/')
          if (slash > 0) {
            val childName = decodeUriSegment(rest.substring(0, slash))
            val childPath = File(resolvedFolder, childName).absolutePath
            if (childName.isNotEmpty() && !policy.isExcludedByFolder(childPath)) {
              subfolderCounts[childName] = (subfolderCounts[childName] ?: 0) + 1
            }
          }
        }

        // 3. Diverse + recent sampleFiles: round-robin across present FileKinds (newest first within each kind)
        val perKindRows = ArrayList<ArrayDeque<IndexedFile>>(presentKinds.size)
        for ((kind, _) in presentKinds.sortedByDescending { it.second }) {
          val qArgs = ArrayList<Any?>(baseArgs.size + 2).apply {
            add(kind.name)
            addAll(baseArgs)
            add(cap.toLong())
          }
          val bucket = ArrayDeque<IndexedFile>()
          db.query(
            "SELECT ${IndexStore.FILE_COLUMNS}, sensitive, looks_private, date_ms FROM files " +
              "WHERE kind = ? AND state != 'skipped' AND sensitive = 0 AND (looks_private IS NULL OR looks_private < ?)$scopeClause " +
              "ORDER BY CASE WHEN date_ms > 0 THEN date_ms ELSE mtime END DESC, id DESC LIMIT ?",
            *qArgs.toTypedArray(),
          ) { s ->
            val file = IndexedFile(
              id = s.getLong(0),
              uri = s.getText(1),
              relativePath = s.getText(2),
              name = s.getText(3),
              kind = runCatching { FileKind.valueOf(s.getText(4)) }.getOrDefault(FileKind.OTHER),
              mimeType = s.textOrNull(5),
              sizeBytes = s.getLong(6),
              modifiedMillis = s.getLong(7),
              width = s.intOrNull(8),
              height = s.intOrNull(9),
              durationMs = s.longOrNull(10),
              pageCount = s.intOrNull(11),
              sensitiveFlags = s.getLong(12).toInt(),
              looksPrivate = if (!s.isNull(13)) s.getDouble(13).toFloat().takeIf { it >= 0f } else null,
              dateMillis = s.getLong(14).takeIf { it > 0L } ?: s.getLong(7),
            )
            if (!isExcluded(file) && policy.isFileAllowed(pathOf(file))) {
              bucket.addLast(file)
            }
          }
          if (bucket.isNotEmpty()) perKindRows += bucket
        }

        while (pickedFiles.size < cap) {
          var addedAny = false
          for (bucket in perKindRows) {
            if (pickedFiles.size >= cap) break
            val next = bucket.removeFirstOrNull() ?: continue
            pickedFiles += next
            addedAny = true
          }
          if (!addedAny) break
        }
      }
    }

    val e = earliestMs
    val l = latestMs
    val dateRange = if (totalVisible > 0 && e != null && l != null) {
      McpDateRangeSummary(
        earliestMs = e,
        latestMs = l,
        earliestIso = Instant.ofEpochMilli(e).toString(),
        latestIso = Instant.ofEpochMilli(l).toString(),
      )
    } else {
      null
    }

    val subfolders = subfolderCounts.entries
      .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key.lowercase() })
      .take(FOLDER_MAX_SUBFOLDERS)
      .map { (name, count) ->
        McpSubfolderSummary(
          name = name,
          path = File(resolvedFolder, name).absolutePath,
          visibleFiles = count,
        )
      }

    val sampleFiles = pickedFiles
      .sortedWith(compareByDescending<IndexedFile> { it.dateMillis }.thenByDescending { it.id })
      .map { f ->
        McpFolderSampleFile(
          id = f.id,
          name = f.name,
          path = pathOf(f),
          kind = kindLabel(f.kind),
          sizeBytes = f.sizeBytes,
          modifiedMs = f.modifiedMillis,
          snippet = readShortSnippetFromStore(store, f.id, FOLDER_SNIPPET_MAX_CHARS),
        )
      }

    return McpFolderOverviewResponse(
      folder = resolvedFolder,
      totalVisibleFiles = totalVisible,
      countsByKind = countsByKind,
      dateRange = dateRange,
      subfolders = subfolders,
      sampleFiles = sampleFiles,
    )
  }

  /** Builds a read-only [trawl.desktop.clean.OrganizationPlan] strictly within allowed, non-private scope. */
  fun organizePlanFromStore(
    store: IndexStore,
    rawFolder: String,
    strategy: trawl.desktop.clean.OrganizeStrategy,
    rawDestDir: String?,
    settings: Settings,
    policy: McpScopePolicy,
    log: (String) -> Unit = { System.err.println("[trawl-organize] $it") },
  ): trawl.desktop.clean.OrganizationPlan? {
    val resolvedFolder = resolveAllowedFolder(rawFolder, policy) ?: return null
    val resolvedDest = if (rawDestDir.isNullOrBlank()) {
      resolvedFolder
    } else {
      resolveAllowedFolder(rawDestDir, policy) ?: return null
    }
    if (trawl.desktop.clean.OrganizeEngine.isSystemRoot(resolvedDest)) return null
    val indexed = store.indexedFilesInFolder(
      folderPath = resolvedFolder,
      includeSensitive = false,
      excludePrivateBlurred = true,
      limit = 10_000,
    )
    val safeFiles = indexed.filter { !isExcluded(it) && policy.isFileAllowed(pathOf(it)) }
    val protectedFolders = (settings.cleanExcludedFolders + policy.excludedFolders).distinct()
    val label = File(resolvedFolder).name.ifBlank { resolvedFolder }
    return trawl.desktop.clean.OrganizeEngine(store, log = log).plan(
      files = safeFiles,
      sourceLabel = label,
      destinationRoot = resolvedDest,
      strategy = strategy,
      protectedFolders = protectedFolders,
      includeSensitive = false,
      sourceFolderPath = resolvedFolder,
    )
  }

  private fun decodeUriSegment(segment: String): String =
    runCatching { URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8) }.getOrDefault(segment)

  private val WHITESPACE_RE = Regex("\\s+")

  const val EXCERPT_MIN_CHARS = 256
  const val EXCERPT_MAX_CHARS = 16_000
  const val EXCERPT_DEFAULT_CHARS = 4_000
  const val FOLDER_DEFAULT_LIMIT = 25
  const val FOLDER_MAX_LIMIT = 50
  const val FOLDER_MAX_SUBFOLDERS = 20
  const val FOLDER_SNIPPET_MAX_CHARS = 120
  const val PRIVATE_OVERFETCH = 25
}

/**
 * Live backend used by the running Trawl Desktop app (`AppController`): reuses the already-open [IndexService],
 * [SearchApi], in-memory vectors, loaded embedder, and live [PrivacyController] lock state with zero extra RAM.
 */
class LiveMcpBackend(
  private val service: IndexService,
  private val searchApi: SearchApi,
  private val settings: () -> Settings,
  private val privacy: PrivacyController,
) : McpBackend, OrganizeCliBackend {
  override fun isEnabled(): Boolean = settings().mcpEnabled

  override fun isLocked(): Boolean = privacy.locked.value

  private fun currentPolicy(): McpScopePolicy =
    McpFolderScope.resolvePolicy(settings(), privacy.settings.value.rules.privateFolders)

  override fun search(query: String, filter: KindFilter, dateRange: DateRange?, limit: Int): McpSearchResponse {
    val rawQ = query.trim()
    val parsed = trawl.desktop.InlineQueryFilters.parse(rawQ)
    val q = parsed.remainingQuery
    val enabledKinds = service.searchHooks.kinds()
    val effectiveKinds = parsed.effectiveKinds(filter, enabledKinds, photosIncludesScreenshots = false)
    if (effectiveKinds.isEmpty()) return McpSearchResponse(query = rawQ, hits = emptyList(), indexIncomplete = false)
    val policy = currentPolicy()
    if (policy.isEmptyScope) return McpSearchResponse(query = rawQ, hits = emptyList(), indexIncomplete = false)
    val askBase = if (parsed.screenshotOnly) (limit * 8 + McpPrivacy.PRIVATE_OVERFETCH) else (limit + McpPrivacy.PRIVATE_OVERFETCH)
    val ask = askBase.coerceAtMost(SearchApi.LIMIT)
    if (q.isEmpty()) {
      val recent = searchApi.recent(
        filter = KindFilter.ALL,
        view = ResultView(SortOrder.NEWEST, dateRange),
        limit = ask,
        withSensitive = false,
        allowedUriPrefixes = policy.allowedUriPrefixes,
        excludePrivateBlurred = true,
        extensions = parsed.extensions,
        screenshotOnly = parsed.screenshotOnly,
        kindsOverride = effectiveKinds,
        allowedExactUris = policy.allowedExactUris,
        excludedUriPrefixes = policy.excludedUriPrefixes,
        excludedExactUris = policy.excludedExactUris,
      )
      val hits = recent.files
        .filter { !McpPrivacy.isExcluded(it) && parsed.matchesFile(it) && policy.isFileAllowed(McpPrivacy.pathOf(it)) }
        .take(limit)
        .map { f -> McpPrivacy.toMcpHit(f, snippet = null, locator = null, reason = MatchReason.WORDS) }
      return McpSearchResponse(query = rawQ, hits = hits, indexIncomplete = false)
    }
    var latest: SearchResults? = null
    runBlocking {
      searchApi.search(
        query = q,
        filter = KindFilter.ALL,
        view = ResultView(SortOrder.BEST, dateRange),
        limit = ask,
        meaningDelayMs = 0L,
        withSensitive = false,
        coalescerLane = "mcp",
        allowedUriPrefixes = policy.allowedUriPrefixes,
        excludePrivateBlurred = true,
        extensions = parsed.extensions,
        kindsOverride = effectiveKinds,
        allowedExactUris = policy.allowedExactUris,
        excludedUriPrefixes = policy.excludedUriPrefixes,
        excludedExactUris = policy.excludedExactUris,
      ).collect { latest = it }
    }
    val res = latest ?: return McpSearchResponse(query = rawQ, hits = emptyList(), indexIncomplete = true)
    val hits = res.hits
      .filter { !McpPrivacy.isExcluded(it.file) && parsed.matchesFile(it.file) && policy.isFileAllowed(McpPrivacy.pathOf(it.file)) }
      .take(limit)
      .map { h -> McpPrivacy.toMcpHit(h.file, h.snippet, h.locator, h.reason) }
    return McpSearchResponse(query = rawQ, hits = hits, indexIncomplete = res.indexIncomplete)
  }

  override fun findSimilar(path: String, limit: Int): McpSimilarResponse? {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return null
    val hooks = service.searchHooks
    return hooks.access.read(null) {
      val store = hooks.store() ?: return@read null
      val searcher = hooks.searcher() ?: return@read null
      val seed = McpPrivacy.findIndexedFileByPath(store, path) ?: return@read null
      if (McpPrivacy.isExcluded(seed)) return@read null
      val seedPath = McpPrivacy.pathOf(seed)
      if (!policy.isFileAllowed(seedPath)) return@read null
      val enabledKinds = hooks.kinds()
      val ask = (limit + McpPrivacy.PRIVATE_OVERFETCH) * (if (enabledKinds.size < Crawler.KINDS.size) 2 else 1)
      val raw = searcher.similar(
        seed.id,
        KindFilter.ALL,
        ask,
        includeSensitive = false,
        crossModal = true,
        allowedUriPrefixes = policy.allowedUriPrefixes,
        excludePrivateBlurred = true,
        allowedExactUris = policy.allowedExactUris,
        excludedUriPrefixes = policy.excludedUriPrefixes,
        excludedExactUris = policy.excludedExactUris,
      )
      val hits = raw.hits
        .filter { it.file.kind in enabledKinds && !McpPrivacy.isExcluded(it.file) && policy.isFileAllowed(McpPrivacy.pathOf(it.file)) }
        .take(limit)
        .map { h -> McpPrivacy.toMcpHit(h.file, h.snippet, h.locator, h.reason) }
      McpSimilarResponse(seedPath = seedPath, hits = hits)
    }
  }

  override fun readExcerpt(
    path: String,
    maxChars: Int,
    query: String?,
    offset: Int,
    page: Int?,
    startSeconds: Int?,
  ): McpExcerptResponse? {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return null
    val hooks = service.searchHooks
    return hooks.access.read(null) {
      val store = hooks.store() ?: return@read null
      val file = McpPrivacy.findIndexedFileByPath(store, path) ?: return@read null
      if (McpPrivacy.isExcluded(file)) return@read null
      val filePath = McpPrivacy.pathOf(file)
      if (!policy.isFileAllowed(filePath)) return@read null
      McpPrivacy.buildExcerptResponse(store, file, filePath, maxChars, query, offset, page, startSeconds)
    }
  }

  override fun folderOverview(folder: String, limit: Int): McpFolderOverviewResponse? {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return null
    val hooks = service.searchHooks
    return hooks.access.read(null) {
      val store = hooks.store() ?: return@read null
      McpPrivacy.folderOverviewFromStore(store, folder, policy, limit)
    }
  }

  override fun duplicates(): McpDuplicatesResponse {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return McpDuplicatesResponse(emptyList(), 0, 0L)
    val hooks = service.searchHooks
    return hooks.access.read(McpDuplicatesResponse(emptyList(), 0, 0L)) {
      val store = hooks.store() ?: return@read McpDuplicatesResponse(emptyList(), 0, 0L)
      val scan = trawl.desktop.clean.DuplicateScanner(store).scan(
        includeSensitive = false,
        allowedUriPrefixes = policy.allowedUriPrefixes,
        allowedExactUris = policy.allowedExactUris,
        excludedUriPrefixes = policy.excludedUriPrefixes,
        excludedExactUris = policy.excludedExactUris,
        excludePrivateBlurred = true,
      )
      val filtered = scan.groups.mapNotNull { g -> filterMcpDuplicateGroup(g, policy) }
      McpDuplicatesResponse(filtered, scan.stats.candidateFiles, filtered.sumOf { it.reclaimableBytes })
    }
  }

  override fun status(): McpStatusResponse {
    val hooks = service.searchHooks
    val policy = currentPolicy()
    val counts = hooks.access.read(emptyMap()) {
      hooks.store()?.let { McpPrivacy.visibleCountsByKind(it, policy) } ?: emptyMap()
    }
    val ps = privacy.settings.value
    val ui = service.ui.value
    return McpStatusResponse(
      countsByKind = counts,
      totalVisibleFiles = counts.values.sum(),
      watchedRoots = policy.allowedFolderRoots,
      modelReady = ui.modelReady,
      vectorsLoaded = hooks.vectorCount(),
      appLockEnabled = ps.lockEnabled,
      blurEnabled = ps.blurEnabled,
    )
  }

  override fun organizePlan(
    folder: String,
    strategy: trawl.desktop.clean.OrganizeStrategy,
    destDir: String?,
  ): trawl.desktop.clean.OrganizationPlan? {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return null
    val hooks = service.searchHooks
    return hooks.access.read(null) {
      val store = hooks.store() ?: return@read null
      McpPrivacy.organizePlanFromStore(store, folder, strategy, destDir, settings(), policy)
    }
  }

  override fun organizeApply(
    folder: String,
    strategy: trawl.desktop.clean.OrganizeStrategy,
    destDir: String?,
  ): Pair<trawl.desktop.clean.OrganizationPlan, trawl.desktop.clean.OrganizationApplyResult>? {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return null
    val hooks = service.searchHooks
    return hooks.access.read(null) {
      val store = hooks.store() ?: return@read null
      val plan = McpPrivacy.organizePlanFromStore(store, folder, strategy, destDir, settings(), policy) ?: return@read null
      val allowed = if (policy.enforceScope) policy.allowedFolderRoots else null
      val res = trawl.desktop.clean.OrganizeEngine(store).apply(plan, allowedRoots = allowed)
      plan to res
    }
  }

  override fun organizeUndo(batchId: String): trawl.desktop.clean.OrganizationUndoResult {
    val policy = currentPolicy()
    if (policy.isEmptyScope) {
      return trawl.desktop.clean.OrganizationUndoResult(
        batchId = batchId,
        restoredCount = 0,
        failedPaths = listOf(batchId),
        errors = mapOf(batchId to "Undo blocked: no folders allowed in current scope"),
      )
    }
    val allowed = if (policy.enforceScope) policy.allowedFolderRoots else null
    val hooks = service.searchHooks
    return hooks.access.read(
      trawl.desktop.clean.OrganizationUndoResult(
        batchId = batchId,
        restoredCount = 0,
        failedPaths = listOf(batchId),
        errors = mapOf(batchId to "Index store unavailable"),
      ),
    ) {
      val store = hooks.store() ?: return@read trawl.desktop.clean.OrganizationUndoResult(
        batchId = batchId,
        restoredCount = 0,
        failedPaths = listOf(batchId),
        errors = mapOf(batchId to "Index store unavailable"),
      )
      trawl.desktop.clean.OrganizeEngine(store).undo(batchId, allowedRoots = allowed)
    }
  }
}

/**
 * Standalone strictly read-only backend used by `Trawl --mcp` (`stdio` transport) and cold CLI fallback.
 *
 * - Opens `dataDir/index/findr-index.db` via [IndexStore.openReadOnly] (`PRAGMA query_only = ON`) so it never writes,
 *   migrates, or contends with a live Trawl Desktop GUI process.
 * - `status()` and `readExcerpt()` open ONLY SQLite (ZERO vector loading -> `< 150 ms` even on multi-GB indexes).
 * - Re-reads `settings.json` and `privacy.json` dynamically so disabling MCP, unchecking folders, or enabling App Lock
 *   takes effect immediately.
 * - If App Lock is enabled on disk in `privacy.json`, refuses all tool calls (`isLocked() == true`).
 */
class StandaloneMcpBackend(
  private val dataDir: File,
  private val enableEmbeddings: Boolean = true,
  private val log: (String) -> Unit = { System.err.println("[trawl-mcp] $it") },
) : McpBackend, OrganizeCliBackend, AutoCloseable {
  private val settingsStore = SettingsStore(dataDir)
  private val privacyStore = PrivacyStore(dataDir)
  private val modelSetup = ModelSetup(dataDir)
  private val keywords = LocalKeywords.fromAssets(ClasspathAssets)
  private val speechGate = SpeechLanguageGate.fromAssets(ClasspathAssets)
  private val weights = WordWeightPolicy.fromAssets(ClasspathAssets, QueryLanguage(speechGate.words)) { modelFile?.name }

  private val lock = Any()
  private var store: IndexStore? = null
  private var vectors: VectorIndex? = null
  private var vectorsLoadedFromDb = false
  private var searcher: Searcher? = null
  private var embedder: DesktopEmbedder? = null
  private var embedderTried = false
  private var modelFile: File? = null
  @Volatile private var closed = false

  override fun isEnabled(): Boolean = settingsStore.load().mcpEnabled

  override fun isLocked(): Boolean {
    val (ps, state) = privacyStore.load()
    // Fail closed if App Lock is enabled on disk (a standalone stdio process has no interactive unlock session)
    // or if privacy.json is damaged/unreadable.
    return ps.lockEnabled || state == LoadState.DAMAGED
  }

  private fun currentPolicy(): McpScopePolicy =
    McpFolderScope.resolvePolicy(settingsStore.load(), privacyStore.load().first.rules.privateFolders)

  /** Fast SQLite-only open (`< 20 ms`): never touches vectors or models. Used by `status()`, `readExcerpt()`, and `folderOverview()`. */
  private fun ensureStore(): IndexStore? = synchronized(lock) {
    if (closed) return null
    store?.let { return it }
    val opened = IndexStore.openReadOnly(File(dataDir, "index"), readers = 2, log = log) ?: return null
    store = opened
    opened
  }

  /** Opens SQLite + Searcher; loads in-memory vectors ONLY when [loadVectors] is true (capped on multi-GB DBs for search). */
  private fun ensureSearcher(loadVectors: Boolean): Pair<IndexStore, Searcher>? = synchronized(lock) {
    if (closed) return null
    val opened = ensureStore() ?: return null
    var vec = vectors
    if (vec == null) {
      vec = VectorIndex(
        parallelism = VectorIndex.defaultParallelism(),
        backing = null,
        twoStage = TwoStage.DEFAULT,
        format = VectorFormat.SQ8,
      )
      vectors = vec
    }
    if (loadVectors && !vectorsLoadedFromDb) {
      vectorsLoadedFromDb = true
      runCatching { vec.load(opened) }.onFailure { log("vectors load skipped (${it.javaClass.simpleName})") }
    }
    val existingSearcher = searcher
    if (existingSearcher != null) return opened to existingSearcher
    val s = Searcher(opened, vec, indexedKinds = { Scope.enabledKinds(settingsStore.load()) }, keywords = keywords)
    searcher = s
    opened to s
  }

  private fun shouldLoadStandaloneVectorsForSearch(): Boolean {
    val dbFile = File(File(dataDir, "index"), IndexStore.FILE_NAME)
    return dbFile.isFile && dbFile.length() <= STANDALONE_VECTOR_LOAD_MAX_BYTES
  }

  private fun ensureEmbedder(): DesktopEmbedder? = synchronized(lock) {
    if (closed || !enableEmbeddings) return null
    if (embedder != null) return embedder
    if (embedderTried) return null
    embedderTried = true
    val model = modelSetup.installedModel() ?: return null
    modelFile = model
    val loaded = runCatching {
      DesktopEmbedder(model, File(dataDir, "engine-cache")).also { it.warm() }
    }.onFailure { log("embedder unavailable (${it.javaClass.simpleName}); falling back to words search") }.getOrNull()
    embedder = loaded
    loaded
  }

  override fun search(query: String, filter: KindFilter, dateRange: DateRange?, limit: Int): McpSearchResponse {
    val rawQ = query.trim()
    val parsed = trawl.desktop.InlineQueryFilters.parse(rawQ)
    val q = parsed.remainingQuery
    val on = Scope.enabledKinds(settingsStore.load())
    val effectiveKinds = parsed.effectiveKinds(filter, on, photosIncludesScreenshots = false)
    if (effectiveKinds.isEmpty()) return McpSearchResponse(query = rawQ, hits = emptyList(), indexIncomplete = false)
    val policy = currentPolicy()
    if (policy.isEmptyScope) return McpSearchResponse(query = rawQ, hits = emptyList(), indexIncomplete = false)
    val askBase = if (parsed.screenshotOnly) (limit * 8 + McpPrivacy.PRIVATE_OVERFETCH) else (limit + McpPrivacy.PRIVATE_OVERFETCH)
    val ask = (askBase * (if (on.size < Crawler.KINDS.size) 2 else 1)).coerceAtMost(SearchApi.LIMIT)
    if (q.isEmpty()) {
      val st = ensureStore() ?: return McpSearchResponse(query = rawQ, hits = emptyList(), indexIncomplete = true)
      val collected = ArrayList<IndexedFile>(limit)
      var cur: IndexStore.RecentCursor? = null
      val nowMs = System.currentTimeMillis()
      val windows = if (parsed.screenshotOnly) 8 else 1
      for (w in 0 until windows) {
        val batch = st.recentPage(
          kinds = effectiveKinds,
          limit = ask,
          cursor = cur,
          includeSensitive = false,
          order = SortOrder.NEWEST,
          dates = dateRange,
          nowMs = nowMs,
          extensions = parsed.extensions,
          allowedUriPrefixes = policy.allowedUriPrefixes,
          excludePrivateBlurred = true,
          allowedExactUris = policy.allowedExactUris,
          excludedUriPrefixes = policy.excludedUriPrefixes,
          excludedExactUris = policy.excludedExactUris,
        )
        for (f in batch) {
          if (!McpPrivacy.isExcluded(f) && parsed.matchesFile(f) && policy.isFileAllowed(McpPrivacy.pathOf(f))) {
            collected += f
            if (collected.size >= limit) break
          }
        }
        if (collected.size >= limit || batch.size < ask) break
        cur = batch.lastOrNull()?.let { IndexStore.RecentCursor.of(it, SortOrder.NEWEST, nowMs) } ?: break
      }
      val hits = collected.take(limit).map { f -> McpPrivacy.toMcpHit(f, snippet = null, locator = null, reason = MatchReason.WORDS) }
      return McpSearchResponse(query = rawQ, hits = hits, indexIncomplete = false)
    }
    val loadVecs = enableEmbeddings && shouldLoadStandaloneVectorsForSearch()
    val pair = ensureSearcher(loadVectors = loadVecs) ?: return McpSearchResponse(query = rawQ, hits = emptyList(), indexIncomplete = true)
    val (_, sr) = pair
    val hasVectors = (vectors?.size ?: 0) > 0
    val qv = if (hasVectors) ensureEmbedder()?.query(LocalKeywords.embedText(q, keywords)) else null
    val raw = sr.search(
      query = q,
      queryVector = qv,
      filter = KindFilter.ALL,
      limit = ask,
      prefixLast = true,
      includeSensitive = false,
      wordWeight = if (qv != null) weights.meaningWeight(q, qv) else weights.wordsWeight(q),
      view = ResultView(SortOrder.BEST, dateRange),
      allowedUriPrefixes = policy.allowedUriPrefixes,
      excludePrivateBlurred = true,
      extensions = parsed.extensions,
      kindsOverride = effectiveKinds,
      allowedExactUris = policy.allowedExactUris,
      excludedUriPrefixes = policy.excludedUriPrefixes,
      excludedExactUris = policy.excludedExactUris,
    )
    val hits = raw.hits
      .filter { it.file.kind in on && !McpPrivacy.isExcluded(it.file) && parsed.matchesFile(it.file) && policy.isFileAllowed(McpPrivacy.pathOf(it.file)) }
      .take(limit)
      .map { h -> McpPrivacy.toMcpHit(h.file, h.snippet, h.locator, h.reason) }
    return McpSearchResponse(query = rawQ, hits = hits, indexIncomplete = raw.indexIncomplete)
  }

  override fun findSimilar(path: String, limit: Int): McpSimilarResponse? {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return null
    val (st, sr) = ensureSearcher(loadVectors = true) ?: return null
    val seed = McpPrivacy.findIndexedFileByPath(st, path) ?: return null
    if (McpPrivacy.isExcluded(seed)) return null
    val seedPath = McpPrivacy.pathOf(seed)
    if (!policy.isFileAllowed(seedPath)) return null
    val on = Scope.enabledKinds(settingsStore.load())
    val ask = (limit + McpPrivacy.PRIVATE_OVERFETCH) * (if (on.size < Crawler.KINDS.size) 2 else 1)
    val raw = sr.similar(
      seed.id,
      KindFilter.ALL,
      ask,
      includeSensitive = false,
      crossModal = true,
      allowedUriPrefixes = policy.allowedUriPrefixes,
      excludePrivateBlurred = true,
      allowedExactUris = policy.allowedExactUris,
      excludedUriPrefixes = policy.excludedUriPrefixes,
      excludedExactUris = policy.excludedExactUris,
    )
    val hits = raw.hits
      .filter { it.file.kind in on && !McpPrivacy.isExcluded(it.file) && policy.isFileAllowed(McpPrivacy.pathOf(it.file)) }
      .take(limit)
      .map { h -> McpPrivacy.toMcpHit(h.file, h.snippet, h.locator, h.reason) }
    return McpSimilarResponse(seedPath = seedPath, hits = hits)
  }

  override fun readExcerpt(
    path: String,
    maxChars: Int,
    query: String?,
    offset: Int,
    page: Int?,
    startSeconds: Int?,
  ): McpExcerptResponse? {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return null
    val st = ensureStore() ?: return null
    val file = McpPrivacy.findIndexedFileByPath(st, path) ?: return null
    if (McpPrivacy.isExcluded(file)) return null
    val filePath = McpPrivacy.pathOf(file)
    if (!policy.isFileAllowed(filePath)) return null
    return McpPrivacy.buildExcerptResponse(st, file, filePath, maxChars, query, offset, page, startSeconds)
  }

  override fun folderOverview(folder: String, limit: Int): McpFolderOverviewResponse? {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return null
    val st = ensureStore() ?: return null
    return McpPrivacy.folderOverviewFromStore(st, folder, policy, limit)
  }

  override fun duplicates(): McpDuplicatesResponse {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return McpDuplicatesResponse(emptyList(), 0, 0L)
    val st = ensureStore() ?: return McpDuplicatesResponse(emptyList(), 0, 0L)
    val scan = trawl.desktop.clean.DuplicateScanner(st, log = log).scan(
      includeSensitive = false,
      allowedUriPrefixes = policy.allowedUriPrefixes,
      allowedExactUris = policy.allowedExactUris,
      excludedUriPrefixes = policy.excludedUriPrefixes,
      excludedExactUris = policy.excludedExactUris,
      excludePrivateBlurred = true,
    )
    val filtered = scan.groups.mapNotNull { g -> filterMcpDuplicateGroup(g, policy) }
    return McpDuplicatesResponse(filtered, scan.stats.candidateFiles, filtered.sumOf { it.reclaimableBytes })
  }

  override fun status(): McpStatusResponse {
    val ps: PrivacySettings = privacyStore.load().first
    val policy = currentPolicy()
    val st = ensureStore()
    val counts = st?.let { McpPrivacy.visibleCountsByKind(it, policy) } ?: emptyMap()
    val installedModel = modelSetup.installedModel()
    return McpStatusResponse(
      countsByKind = counts,
      totalVisibleFiles = counts.values.sum(),
      watchedRoots = policy.allowedFolderRoots,
      modelReady = installedModel != null,
      vectorsLoaded = vectors?.size ?: 0,
      appLockEnabled = ps.lockEnabled,
      blurEnabled = ps.blurEnabled,
    )
  }

  override fun organizePlan(
    folder: String,
    strategy: trawl.desktop.clean.OrganizeStrategy,
    destDir: String?,
  ): trawl.desktop.clean.OrganizationPlan? {
    val policy = currentPolicy()
    if (policy.isEmptyScope) return null
    val st = ensureStore() ?: return null
    return McpPrivacy.organizePlanFromStore(st, folder, strategy, destDir, settingsStore.load(), policy, log)
  }

  override fun organizeApply(
    folder: String,
    strategy: trawl.desktop.clean.OrganizeStrategy,
    destDir: String?,
  ): Pair<trawl.desktop.clean.OrganizationPlan, trawl.desktop.clean.OrganizationApplyResult>? {
    val s = settingsStore.load()
    val policy = McpFolderScope.resolvePolicy(s, privacyStore.load().first.rules.privateFolders)
    if (policy.isEmptyScope) return null
    return withWritableStore { wStore ->
      val plan = McpPrivacy.organizePlanFromStore(wStore, folder, strategy, destDir, s, policy, log) ?: return@withWritableStore null
      val allowed = if (policy.enforceScope) policy.allowedFolderRoots else null
      val result = trawl.desktop.clean.OrganizeEngine(wStore, log = log).apply(plan, allowedRoots = allowed)
      plan to result
    }
  }

  override fun organizeUndo(batchId: String): trawl.desktop.clean.OrganizationUndoResult {
    val s = settingsStore.load()
    val policy = McpFolderScope.resolvePolicy(s, privacyStore.load().first.rules.privateFolders)
    if (policy.isEmptyScope) {
      return trawl.desktop.clean.OrganizationUndoResult(
        batchId = batchId,
        restoredCount = 0,
        failedPaths = listOf(batchId),
        errors = mapOf(batchId to "Undo blocked: no folders allowed in current scope"),
      )
    }
    val allowed = if (policy.enforceScope) policy.allowedFolderRoots else null
    return withWritableStore { wStore ->
      trawl.desktop.clean.OrganizeEngine(wStore, log = log).undo(batchId, allowedRoots = allowed)
    } ?: trawl.desktop.clean.OrganizationUndoResult(
      batchId = batchId,
      restoredCount = 0,
      failedPaths = listOf(batchId),
      errors = mapOf(batchId to "Index store unavailable"),
    )
  }

  /**
   * Opens a short-lived writable [IndexStore] ONLY for explicit CLI `--apply` / `--undo` commands, closing any
   * cached read-only handle first so SQLite WAL access stays clean and contention-free.
   */
  private fun <T> withWritableStore(block: (IndexStore) -> T): T? = synchronized(lock) {
    if (closed) return null
    runCatching { vectors?.close() }
    vectors = null
    vectorsLoadedFromDb = false
    searcher = null
    runCatching { store?.close() }
    store = null
    val indexDir = File(dataDir, "index")
    if (!File(indexDir, IndexStore.FILE_NAME).isFile) return null
    val wStore = IndexStore.open(indexDir, log = log)
    return try {
      block(wStore)
    } finally {
      wStore.close()
    }
  }

  override fun close(): Unit = synchronized(lock) {
    if (closed) return
    closed = true
    runCatching { embedder?.close() }
    embedder = null
    runCatching { vectors?.close() }
    vectors = null
    searcher = null
    runCatching { store?.close() }
    store = null
  }

  companion object {
    /** Max SQLite DB size for cold standalone heap vector scan; larger DBs stay instant via FTS5 (or GUI loopback fast path). */
    const val STANDALONE_VECTOR_LOAD_MAX_BYTES = 64L * 1024 * 1024
  }
}

/**
 * Filters a [trawl.desktop.clean.DuplicateGroup] through MCP privacy + scope rules, preserving multi-keeper
 * (`PROJECT_ASSET` / `PROTECTED_FOLDER`) semantics:
 *  - Drops groups with `< 2` visible items OR where every visible item is a protected keeper.
 *  - Normalizes index `0` as keeper if scope filtering removed the original keeper.
 *  - Computes `reclaimableBytes` strictly across non-keeper items.
 */
internal fun filterMcpDuplicateGroup(
  g: trawl.desktop.clean.DuplicateGroup,
  policy: McpScopePolicy,
): trawl.desktop.clean.DuplicateGroup? {
  val safeItems = g.items.filter { !McpPrivacy.isExcluded(it.file) && policy.isFileAllowed(McpPrivacy.pathOf(it.file)) }
  if (safeItems.size < 2 || safeItems.all { it.keepRecommended }) return null
  val normalized = if (safeItems.any { it.keepRecommended }) {
    safeItems
  } else {
    safeItems.mapIndexed { idx, item -> item.copy(keepRecommended = idx == 0) }
  }
  val reclaimable = normalized.filterNot { it.keepRecommended }.sumOf { it.file.sizeBytes }
  return g.copy(items = normalized, reclaimableBytes = reclaimable)
}
