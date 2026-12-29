package trawl.desktop.shell

import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.PrivateLook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import com.craneai.findr.core.DateParser
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SortOrder
import java.time.ZonedDateTime
import java.time.temporal.WeekFields
import java.util.Locale
import kotlinx.coroutines.flow.flowOn
import trawl.desktop.AppController
import trawl.desktop.InlineQueryFilters
import trawl.desktop.apps.AppCatalog
import trawl.desktop.apps.AppEntry

/** One row of the quick panel. */
/**
 * [startMs] is where in a video or recording the search matched (null for everything else); the preview shows that frame and plays from it.
 * [app] is non-null for Raycast-style installed application results (zero DB rows; launched directly on Enter).
 */
data class QuickHit(
  val file: IndexedFile,
  val snippet: String?,
  val startMs: Long? = null,
  val app: AppEntry? = null,
) {
  val isApp: Boolean get() = app != null

  companion object {
    fun ofApp(app: AppEntry): QuickHit = QuickHit(app.toSyntheticFile(), snippet = null, startMs = null, app = app)
  }
}

/**
 * What the quick panel needs from search, and nothing more. [ControllerQuickSearch] answers it from [trawl.desktop.SearchApi], the one
 * search entry point the main window and this panel share.
 */
interface QuickSearchApi {
  /** Files matching [query] (the most recent files when it is blank), best first. One emission per call; cancelled when the query changes. */
  fun search(query: String): Flow<List<QuickHit>>
  fun open(file: IndexedFile)
  fun showInFolder(file: IndexedFile)
  /** Launches an installed desktop application hit directly. */
  fun openApp(app: AppEntry) { AppCatalog.launch(app) }
  /** Reveals an installed desktop application bundle/shortcut in Finder / Explorer / file manager. */
  fun revealApp(app: AppEntry) { AppCatalog.reveal(app) }
  /** Copies [file] to the system clipboard (Cmd+C / Ctrl+C in Quick Search). Default no-op for minimal test fakes. */
  fun copy(file: IndexedFile) {}
  /** Copies plain text (e.g. file path or matched OCR/document passage) to the system clipboard. */
  fun copyText(text: String): Boolean = false
  /** True when opt-in Local MCP access is enabled (surfaces right-click AI agent exposure actions on file rows). */
  fun mcpEnabled(): Boolean = false
  /** True when [file] is currently accessible to AI agents under the active granular MCP policy. */
  fun isMcpAccessible(file: IndexedFile): Boolean = false
  /** Toggles whether AI agents may access [file], returning an instant user-facing toast message. */
  fun setMcpAccessible(file: IndexedFile, allow: Boolean): String? = null
  /** True while the app lock is on: the panel then shows a locked state and [search] answers nothing. */
  val locked: StateFlow<Boolean> get() = NEVER_LOCKED
  /** The blur is on and the Privacy pack can score pictures: the panel covers pictures that look private. Default: no. */
  fun blurOn(): Boolean = false
  /** What the preview draws with. The default draws nothing (tests that do not preview). */
  val preview: QuickPreviewApi get() = QuickPreviewApi.None
  companion object { private val NEVER_LOCKED: StateFlow<Boolean> = MutableStateFlow(false) }
}

/**
 * The quick panel's search, through the same [trawl.desktop.SearchApi] as the main window (the phone's progressive search: words at once,
 * then the fused answer, so the list may update once as the meaning lands). Uses the full [trawl.desktop.SearchApi.LIMIT] (no arbitrary
 * tiny truncation) so the user can scroll through every matching file lazily, with Images & Documents prioritized before Videos/Audio
 * unless the query explicitly asks for video/audio.
 */
class ControllerQuickSearch(
  private val c: AppController,
  private val limit: Int = trawl.desktop.SearchApi.LIMIT,
  /** The system's own big preview (macOS Quick Look), or none. */
  full: FullPreview = NoFullPreview,
  /** Stage-2 meaning hold-back while typing: Stage-1 words answer immediately, while native EmbeddingGemma waits for a real pause. */
  private val meaningDelayMs: Long = MEANING_DELAY_MS,
  private val recentLimit: Int = trawl.desktop.SearchApi.RECENT_LIMIT,
  /** Fast in-memory installed application catalog for `type:app` and Raycast-style mixed launching. */
  private val appCatalog: AppCatalog = AppCatalog.shared,
) : QuickSearchApi {
  override val preview: QuickPreviewApi = ControllerPreview(c, full, c.previewPlayer)

  override val locked: StateFlow<Boolean> get() = c.privacy.locked

  override fun blurOn(): Boolean = c.privacy.settings.value.blurEnabled && c.privacyPackReady()

  override fun mcpEnabled(): Boolean = c.settings.value.mcpEnabled

  override fun isMcpAccessible(file: IndexedFile): Boolean = c.isFileAllowedForMcp(file)

  override fun setMcpAccessible(file: IndexedFile, allow: Boolean): String = c.setMcpFileAccessible(file, allow)

  /**
   * Locked: nothing at all. Unlocked: never sensitive files, even when the main window has them shown (the panel is a glance over other
   * windows and has no way to reveal them), and no text excerpt for a picture that looks private (the panel's own, lower, bar).
   * Inline `type:`/`ext:` filters (matching Main Window via [InlineQueryFilters]) and date phrases (`DateParser`) are parsed before
   * querying; `type:app`/`type:apps` queries [appCatalog] directly in `< 1 ms`, and unfiltered queries surface strong app matches cleanly
   * alongside file results.
   */
  override fun search(query: String): Flow<List<QuickHit>> = flow {
    if (c.privacy.locked.value) { emit(emptyList()); return@flow }
    val q = query.trim()
    val blur = blurOn()
    val inline = InlineQueryFilters.parse(q)
    if (inline.appsOnly) {
      val lexical = appCatalog.search(
        query = inline.remainingQuery,
        limit = APP_ONLY_LIMIT,
        includeAllOnBlank = true,
        minScore = 1,
      ).map { QuickHit.ofApp(it.app) }
      emit(lexical)
      val appQuery = inline.remainingQuery.trim()
      if (appQuery.length >= trawl.desktop.apps.SemanticAppIndex.MIN_QUERY_CHARS && c.semanticAppIndex.ready) {
        val qv = c.searchApi.embedQuery(appQuery, lane = "quick-apps")
        if (qv != null) {
          val seenIds = lexical.mapTo(HashSet()) { it.app!!.syntheticId }
          val semHits = c.semanticAppIndex.searchSemantic(
            queryVec = qv,
            queryText = appQuery,
            limit = SEMANTIC_APP_ONLY_LIMIT,
            mixedMode = false,
            excludeIds = seenIds,
          ).map { QuickHit.ofApp(it.app) }
          if (semHits.isNotEmpty()) emit(lexical + semHits)
        }
      }
      return@flow
    }
    val parsed = DateParser.parse(inline.remainingQuery, ZonedDateTime.now(), WeekFields.of(Locale.getDefault()).firstDayOfWeek, emptySet())
    val text = parsed.text.trim()
    val dates = parsed.date?.filter?.range
    val phrase = parsed.date?.phrase
    val enabledKinds = c.searchApi.enabledKinds()
    val effectiveKinds = inline.effectiveKinds(KindFilter.ALL, enabledKinds, photosIncludesScreenshots = true)
    if (effectiveKinds.isEmpty()) {
      emit(emptyList())
      return@flow
    }
    val filter = inline.kindFilter ?: KindFilter.ALL
    if (text.isEmpty()) {
      emit(
        c.searchApi.recent(
          filter = filter,
          view = ResultView(SortOrder.NEWEST, dates, phrase),
          limit = recentLimit,
          withSensitive = false,
          extensions = inline.extensions,
          screenshotOnly = inline.screenshotOnly,
          kindsOverride = effectiveKinds,
        ).files.map { QuickHit(it, null) },
      )
    } else {
      val allowMixedApps = !inline.hasInlineFilter && dates == null
      val lexicalAppHits = if (allowMixedApps) {
        appCatalog.searchMixed(query = text, limit = MIXED_APP_LIMIT).map { QuickHit.ofApp(it.app) }
      } else {
        emptyList()
      }
      val lexicalAppIds = lexicalAppHits.mapTo(HashSet()) { it.app!!.syntheticId }
      emitAll(
        c.searchApi.search(
          query = text,
          filter = filter,
          view = ResultView(SortOrder.BEST, dates, phrase),
          limit = limit,
          meaningDelayMs = meaningDelayMs,
          withSensitive = false,
          coalescerLane = "quick",
          extensions = inline.extensions,
          kindsOverride = effectiveKinds,
        ).map { r ->
          val filteredHits = if (!inline.screenshotOnly) r.hits else r.hits.filter { InlineQueryFilters.isScreenshotFile(it.file) }
          val mapped = filteredHits.map {
            QuickHit(
              it.file,
              if (blur && PrivateLook.blurs(it.file.looksPrivate)) null else it.snippet,
              (it.locator as? com.craneai.findr.core.Locator.Time)?.startMs,
            )
          }
          val ordered = if (inline.hasInlineFilter) mapped else prioritizeHits(mapped, text)
          val filesRanked = promoteExactFilenameMatches(ordered, text)
          // Stage 2: blend calibrated semantic app hits using the already-cached query vector (zero extra JNI!).
          val semanticAppHits = if (
            allowMixedApps &&
            r.complete &&
            lexicalAppHits.size < MIXED_APP_LIMIT &&
            text.length >= trawl.desktop.apps.SemanticAppIndex.MIN_QUERY_CHARS &&
            c.semanticAppIndex.ready
          ) {
            val qv = c.searchApi.embedQuery(text, lane = "quick")
            if (qv != null) {
              c.semanticAppIndex.searchSemantic(
                queryVec = qv,
                queryText = text,
                limit = MIXED_APP_LIMIT - lexicalAppHits.size,
                mixedMode = true,
                excludeIds = lexicalAppIds,
              ).map { QuickHit.ofApp(it.app) }
            } else {
              emptyList()
            }
          } else {
            emptyList()
          }
          blendAppsAndFiles(lexicalAppHits, semanticAppHits, filesRanked, text)
        },
      )
    }
  }.flowOn(Dispatchers.Default)

  override fun open(file: IndexedFile) = c.open(file)
  override fun showInFolder(file: IndexedFile) = c.showInFolder(file)
  override fun openApp(app: AppEntry) {
    val ok = AppCatalog.launch(app)
    if (!ok) c.appLog.log("app launch failed: ${app.path}")
  }
  override fun revealApp(app: AppEntry) {
    val ok = AppCatalog.reveal(app)
    if (!ok) c.appLog.log("app reveal failed: ${app.path}")
  }
  override fun copy(file: IndexedFile) = c.copyFiles(listOf(file))
  override fun copyText(text: String): Boolean = trawl.desktop.Clip.copyText(text)

  companion object {
    const val MEANING_DELAY_MS = 280L
    const val APP_ONLY_LIMIT = 60
    const val SEMANTIC_APP_ONLY_LIMIT = 8
    const val MIXED_APP_LIMIT = 3

    /**
     * Blends Stage-1 lexical apps, Stage-2 semantic apps, and ranked file hits cleanly:
     *  - Stage-1 exact/prefix app matches ALWAYS stay first (`< 1 ms` Raycast muscle memory).
     *  - If files have literal exact-filename matches for every query word (e.g. `"meeting notes"` -> `Meeting Notes.pdf`),
     *    those exact-filename files stay ahead of semantic-only app suggestions so file search is never hijacked.
     *  - Otherwise (e.g. `"music production"` -> `GarageBand` / `FL Studio`, `"3d modeling"` -> `Blender`),
     *    calibrated semantic app hits surface right at the top cleanly.
     */
    internal fun blendAppsAndFiles(
      lexicalApps: List<QuickHit>,
      semanticApps: List<QuickHit>,
      filesRanked: List<QuickHit>,
      query: String,
    ): List<QuickHit> {
      if (lexicalApps.isEmpty() && semanticApps.isEmpty()) return filesRanked
      if (semanticApps.isEmpty()) return lexicalApps + filesRanked
      val terms = com.craneai.findr.search.Fusion.terms(query)
      if (terms.isEmpty() || filesRanked.isEmpty()) return lexicalApps + semanticApps + filesRanked
      val (exactFiles, otherFiles) = filesRanked.partition { filenameContainsAllTerms(it.file.name, terms) }
      return if (exactFiles.isEmpty()) {
        lexicalApps + semanticApps + filesRanked
      } else {
        lexicalApps + exactFiles + semanticApps + otherFiles
      }
    }

    /**
     * Keeps Images (Photos + Screenshots) and Documents (Documents + PDFs) ahead of Videos/Audio/Other while preserving
     * exact Searcher relevance order within each tier. Media-specific queries keep raw relevance order untouched.
     */
    fun prioritizeHits(hits: List<QuickHit>, query: String): List<QuickHit> {
      if (hits.size <= 1 || trawl.desktop.ui.isMediaSpecificQuery(query)) return hits
      val (primary, secondary) = hits.partition { trawl.desktop.ui.isPrimarySearchKind(it.file.kind) }
      if (primary.isEmpty() || secondary.isEmpty()) return hits
      return primary + secondary
    }

    /**
     * Keeps files whose filename literally contains every content word of [query] (e.g. `Compute Card.jpeg` for `"card"`)
     * stably ahead of semantic-only hits (e.g. `Scan 1.jpeg`) so Stage-2 meaning refinements never flip exact filename
     * matches behind unrelated scans. Preserves exact relative Searcher ranking within each tier.
     */
    fun promoteExactFilenameMatches(hits: List<QuickHit>, query: String): List<QuickHit> {
      if (hits.size <= 1) return hits
      val terms = com.craneai.findr.search.Fusion.terms(query)
      if (terms.isEmpty()) return hits
      val (exactName, rest) = hits.partition { filenameContainsAllTerms(it.file.name, terms) }
      if (exactName.isEmpty() || rest.isEmpty()) return hits
      return exactName + rest
    }

    internal fun filenameContainsAllTerms(fileName: String, terms: List<String>): Boolean {
      val stem = fileName.substringBeforeLast('.', fileName)
      val tokens = com.craneai.findr.search.Fusion.words(stem)
      if (tokens.isEmpty()) return false
      return terms.all { t ->
        tokens.any { w -> w == t || (t.length >= 3 && (w == "${t}s" || w == "${t}es")) }
      }
    }
  }
}
