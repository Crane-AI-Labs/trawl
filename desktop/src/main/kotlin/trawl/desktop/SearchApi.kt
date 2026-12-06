package trawl.desktop

import com.craneai.findr.core.ClockSense
import com.craneai.findr.core.DateFilter
import com.craneai.findr.core.DateParser
import com.craneai.findr.core.DatePreset
import com.craneai.findr.core.DateRange
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SearchResults
import com.craneai.findr.core.SortOrder
import com.craneai.findr.engine.ProgressiveSearch
import com.craneai.findr.engine.QueryVectorCache
import com.craneai.findr.engine.QueryVectors
import com.craneai.findr.index.IndexStore
import com.craneai.findr.search.Searcher
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.temporal.WeekFields
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * What the search side needs from the index service, as plain functions so the search logic (this file) can be tested without a whole
 * service and the service does not grow a second copy of the phone's rules. [IndexService.searchHooks] builds the real one.
 */
class SearchHooks(
  val store: () -> IndexStore?,
  val searcher: () -> Searcher?,
  /** A text model is installed, so a query can be given a meaning vector. */
  val modelReady: () -> Boolean,
  /** How many vectors the matrix holds (0: nothing to search by meaning yet). */
  val vectorCount: () -> Int,
  /** The query's meaning vector; blocks (runs on the default dispatcher). Null when there is no model. */
  val embed: (String) -> FloatArray?,
  val wordsWeight: (String) -> Double,
  val meaningWeight: (String, FloatArray?) -> Double,
  /** The kinds the person has switched on in Settings. */
  val kinds: () -> Set<FileKind>,
  /** A new question was asked: reading steps aside for a moment. */
  val touch: (String, KindFilter) -> Unit = { _, _ -> },
  /** Whether sensitive files may be listed; fails closed. */
  val includeSensitive: () -> Boolean = { false },
  /** Identity of the active embedding model (e.g. name + byte length); when this changes the query vector cache invalidates automatically. */
  val modelFingerprint: () -> String = { "default" },
  val access: IndexAccess = IndexAccess(),
)

/**
 * 1-slot latest-query coalescer around blocking native query embeddings.
 *
 * Native EmbeddingGemma JNI calls cannot be interrupted mid-flight. If rapid typing fires query B and then query C while
 * query A is already inside JNI, B is woken and dropped immediately without ever entering JNI, and only C runs once A returns.
 */
internal class QueryEmbedCoalescer {
  private val mutex = Mutex()
  private val latest = AtomicLong(0L)
  private val waiter = AtomicReference<CancellableContinuation<Unit>?>(null)

  suspend fun embed(query: String, compute: (String) -> FloatArray?): FloatArray? {
    val ticket = latest.incrementAndGet()
    // Wake any earlier queued waiter so it observes supersession and exits without calling JNI.
    waiter.getAndSet(null)?.let { cont -> if (cont.isActive) cont.resume(Unit) }
    while (true) {
      currentCoroutineContext().ensureActive()
      if (latest.get() != ticket) return null
      if (mutex.tryLock()) {
        try {
          currentCoroutineContext().ensureActive()
          if (latest.get() != ticket) return null
          return withContext(Dispatchers.Default) { compute(query) }
        } finally {
          mutex.unlock()
          waiter.getAndSet(null)?.let { cont -> if (cont.isActive) cont.resume(Unit) }
        }
      }
      suspendCancellableCoroutine<Unit> { cont ->
        val prev = waiter.getAndSet(cont)
        if (prev != null && prev.isActive) prev.resume(Unit)
        cont.invokeOnCancellation { waiter.compareAndSet(cont, null) }
        if (latest.get() != ticket || !mutex.isLocked) {
          if (waiter.compareAndSet(cont, null) && cont.isActive) cont.resume(Unit)
        }
      }
    }
  }
}

/** The file "Find similar" started from. */
data class SimilarTo(val id: Long, val name: String)

/**
 * The date the list is limited to. [phrase] is the text of the query it was read from ("last week"); null when the person chose it from
 * the date chip. Either way it is one chip they can take away. Same meaning as the phone's own.
 */
data class ActiveDate(val filter: DateFilter, val phrase: String? = null)

/** What the Recent list asks the index for, and what came back (supports infinite keyset pagination). */
class RecentList(
  val files: List<IndexedFile>,
  val hidden: Int,
  val nextCursor: IndexStore.RecentCursor? = null,
  val hasMore: Boolean = false,
  /** True for the initial balanced Recents shelf slice; continuation starts unified keyset pagination from cursor=null (deduped) so zero newer files are ever skipped. */
  val balancedInitial: Boolean = false,
)

/**
 * The search the window and the quick panel both call. It owns nothing but the questions: the ranking, the sorts, the date ranges and the
 * hiding of sensitive files are the core's ([Searcher], [IndexStore]), the same code the phone runs. Nothing here ranks.
 */
class SearchApi(private val h: SearchHooks) {
  private val coalescers = ConcurrentHashMap<String, QueryEmbedCoalescer>()
  internal val queryCache = QueryVectorCache(capacity = QUERY_CACHE_CAPACITY)

  private fun coalescerFor(lane: String): QueryEmbedCoalescer = coalescers.computeIfAbsent(lane) { QueryEmbedCoalescer() }

  /** Drops all cached in-memory query vectors (on app lock, index wipe, or model change). */
  fun clearQueryCache() = queryCache.clear()

  /**
   * Computes (or returns cached `< 0.01 ms`) query embedding for [query] using the shared [queryCache] so
   * Stage-2 semantic app matching reuses the exact vector file search just computed with zero extra JNI calls.
   */
  suspend fun embedQuery(query: String, lane: String = "apps"): FloatArray? {
    val q = query.trim()
    if (q.isEmpty() || !h.modelReady()) return null
    return queryCache.get(h.modelFingerprint(), q) { norm -> coalescerFor(lane).embed(norm, h.embed) }
  }

  /**
   * Words first (at once), then the fused answer (words and meaning together), as the phone's [ProgressiveSearch] does it. The first
   * emission has `complete = false` when a meaning answer is coming. [meaningDelayMs] holds the embed back while a word is still being
   * typed (the next keystroke cancels this flow first). [coalescerLane] isolates independent surfaces (e.g. main window vs quick panel)
   * so concurrent searches do not supersede each other's meaning embeds.
   */
  fun enabledKinds(): Set<FileKind> = h.kinds()

  fun search(
    query: String,
    filter: KindFilter,
    view: ResultView = ResultView.DEFAULT,
    limit: Int = LIMIT,
    meaningDelayMs: Long = 0,
    withSensitive: Boolean? = null,
    coalescerLane: String = "main",
    allowedUriPrefixes: List<String>? = null,
    excludePrivateBlurred: Boolean = false,
    extensions: Set<String> = emptySet(),
    kindsOverride: Set<FileKind>? = null,
    allowedExactUris: Set<String> = emptySet(),
    excludedUriPrefixes: List<String> = emptyList(),
    excludedExactUris: Set<String> = emptySet(),
  ): Flow<SearchResults> = h.access.flow(SearchResults(query, emptyList(), 0, 0L, indexIncomplete = true)) {
    h.touch(query.trim(), filter)
    val st = h.searcher()
    if (st == null) { emit(SearchResults(query, emptyList(), 0, 0L, indexIncomplete = true)); return@flow }   // the index is still opening
    val on = h.kinds()
    val laneCoalescer = coalescerFor(coalescerLane)
    // A kind that is switched off is out of results even though its files stay in the index (switching it on again is instant). Ask for
    // more than [limit] when something is off, so the hits that are dropped do not leave the list short.
    val ask = if (on.size < Crawler.KINDS.size) limit * 3 else limit
    val progressive = ProgressiveSearch(
      searcher = { h.searcher() ?: st },
      meaningPossible = h.modelReady,
      storedVectors = { h.vectorCount() > 0 },
      ensureVectors = {},   // the desktop loads the matrix when the index opens
      wantsMeaning = { q -> q.length >= ProgressiveSearch.MIN_MEANING_CHARS && h.modelReady() && h.vectorCount() > 0 },
      embed = { q ->
        val vec = queryCache.get(h.modelFingerprint(), q) { norm -> laneCoalescer.embed(norm, h.embed) }
        QueryVectors(vec, null)
      },
      includeSensitive = { withSensitive ?: h.includeSensitive() },
      wordsWeight = { q -> h.wordsWeight(q) },
      meaningWeight = { q, v -> h.meaningWeight(q, v) },
    )
    emitAll(
      progressive.run(
        query, filter, ask, meaningDelayMs, view,
        allowedUriPrefixes = allowedUriPrefixes,
        excludePrivateBlurred = excludePrivateBlurred,
        extensions = extensions,
        kindsOverride = kindsOverride,
        allowedExactUris = allowedExactUris,
        excludedUriPrefixes = excludedUriPrefixes,
        excludedExactUris = excludedExactUris,
      ).map { onlyKinds(it, on, limit) },
    )
  }.flowOn(Dispatchers.Default)

  /** The newest files (or the sort/date the view asks for), for the window before anything is typed. */
  fun recent(
    filter: KindFilter,
    view: ResultView = ResultView.DEFAULT,
    limit: Int = BROWSE_PAGE_SIZE,
    withSensitive: Boolean? = null,
    allowedUriPrefixes: List<String>? = null,
    excludePrivateBlurred: Boolean = false,
    extensions: Set<String> = emptySet(),
    screenshotOnly: Boolean = false,
    kindsOverride: Set<FileKind>? = null,
    allowedExactUris: Set<String> = emptySet(),
    excludedUriPrefixes: List<String> = emptyList(),
    excludedExactUris: Set<String> = emptySet(),
  ): RecentList = recentPage(
    filter = filter,
    view = view,
    limit = limit,
    cursor = null,
    withSensitive = withSensitive,
    allowedUriPrefixes = allowedUriPrefixes,
    excludePrivateBlurred = excludePrivateBlurred,
    extensions = extensions,
    screenshotOnly = screenshotOnly,
    kindsOverride = kindsOverride,
    allowedExactUris = allowedExactUris,
    excludedUriPrefixes = excludedUriPrefixes,
    excludedExactUris = excludedExactUris,
  )

  /**
   * Keyset-paginated browse slice (`WHERE (mtime, id) < (?, ?)` etc.) supporting infinite scrolling through 100k+ files
   * with flat RAM. Requests `limit + 1` rows to compute exact [RecentList.hasMore] without a separate COUNT scan.
   * For [screenshotOnly], advances across up to 8 bounded keyset windows so camera-photo bursts never stall infinite scroll.
   */
  fun recentPage(
    filter: KindFilter,
    view: ResultView = ResultView.DEFAULT,
    limit: Int = BROWSE_PAGE_SIZE,
    cursor: IndexStore.RecentCursor? = null,
    withSensitive: Boolean? = null,
    allowedUriPrefixes: List<String>? = null,
    excludePrivateBlurred: Boolean = false,
    extensions: Set<String> = emptySet(),
    screenshotOnly: Boolean = false,
    kindsOverride: Set<FileKind>? = null,
    allowedExactUris: Set<String> = emptySet(),
    excludedUriPrefixes: List<String> = emptyList(),
    excludedExactUris: Set<String> = emptySet(),
  ): RecentList = h.access.read(RecentList(emptyList(), 0)) {
    val st = h.store() ?: return@read RecentList(emptyList(), 0)
    val enabled = h.kinds()
    val kinds = when {
      kindsOverride != null -> kindsOverride.intersect(enabled)
      screenshotOnly -> setOf(FileKind.SCREENSHOT, FileKind.IMAGE).intersect(enabled)
      else -> filter.kinds.intersect(enabled)
    }
    if (kinds.isEmpty()) return@read RecentList(emptyList(), 0)
    val sensitive = withSensitive ?: h.includeSensitive()
    val nowMs = System.currentTimeMillis()
    if (!screenshotOnly) {
      val fetched = st.recentPage(
        kinds = kinds,
        limit = limit + 1,
        cursor = cursor,
        includeSensitive = sensitive,
        order = view.sort,
        dates = view.dates,
        nowMs = nowMs,
        extensions = extensions,
        allowedUriPrefixes = allowedUriPrefixes,
        excludePrivateBlurred = excludePrivateBlurred,
        allowedExactUris = allowedExactUris,
        excludedUriPrefixes = excludedUriPrefixes,
        excludedExactUris = excludedExactUris,
      )
      val moreRaw = fetched.size > limit
      val window = if (moreRaw) fetched.take(limit) else fetched
      val nextCursor = window.lastOrNull()?.let { IndexStore.RecentCursor.of(it, view.sort, nowMs) }
      val hidden = if (cursor != null || sensitive) 0 else st.recentHiddenCount(kinds, view.dates)
      return@read RecentList(files = window, hidden = hidden, nextCursor = nextCursor, hasMore = moreRaw)
    }
    // Bounded multi-window keyset scan for `type:screenshot` so bursts of non-screenshot camera photos never stall scrolling.
    val matched = ArrayList<IndexedFile>(limit)
    var cur = cursor
    var moreRaw = false
    val rawWindowSize = (limit * 4).coerceAtLeast(BROWSE_PAGE_SIZE)
    for (attempt in 0 until SCREENSHOT_MAX_WINDOWS) {
      val fetched = st.recentPage(
        kinds = kinds,
        limit = rawWindowSize + 1,
        cursor = cur,
        includeSensitive = sensitive,
        order = view.sort,
        dates = view.dates,
        nowMs = nowMs,
        extensions = extensions,
        allowedUriPrefixes = allowedUriPrefixes,
        excludePrivateBlurred = excludePrivateBlurred,
        allowedExactUris = allowedExactUris,
        excludedUriPrefixes = excludedUriPrefixes,
        excludedExactUris = excludedExactUris,
      )
      moreRaw = fetched.size > rawWindowSize
      val window = if (moreRaw) fetched.take(rawWindowSize) else fetched
      for (f in window) {
        if (InlineQueryFilters.isScreenshotFile(f)) matched += f
      }
      cur = window.lastOrNull()?.let { IndexStore.RecentCursor.of(it, view.sort, nowMs) }
      if (matched.size >= limit || !moreRaw || cur == null) break
    }
    val hidden = if (cursor != null || sensitive) 0 else st.recentHiddenCount(kinds, view.dates)
    RecentList(files = matched, hidden = hidden, nextCursor = cur, hasMore = moreRaw)
  }

  /**
   * Balanced initial Recents feed across Photos/Screenshots, Videos, and Documents (plus Audio when enabled) so
   * heavy document imports never crowd out photos or videos. Leaves [RecentList.nextCursor] null with
   * [RecentList.balancedInitial] = true so infinite-scroll continuation starts cleanly from the top of the unified
   * keyset timeline (deduplicated by file ID) without ever skipping newer files from any category.
   */
  fun recentBalanced(
    view: ResultView = ResultView.DEFAULT,
    perGroupLimit: Int = BALANCED_SHELF_LIMIT,
    withSensitive: Boolean? = null,
    extensions: Set<String> = emptySet(),
  ): RecentList = h.access.read(RecentList(emptyList(), 0)) {
    val st = h.store() ?: return@read RecentList(emptyList(), 0)
    val enabled = h.kinds()
    val sensitive = withSensitive ?: h.includeSensitive()
    val nowMs = System.currentTimeMillis()
    val photosKinds = setOf(FileKind.IMAGE, FileKind.SCREENSHOT).intersect(enabled)
    val videoKinds = setOf(FileKind.VIDEO).intersect(enabled)
    val docKinds = setOf(FileKind.DOCUMENT, FileKind.PDF).intersect(enabled)
    val audioKinds = setOf(FileKind.AUDIO).intersect(enabled)

    val combined = LinkedHashMap<Long, IndexedFile>()
    var anyMore = false
    fun fetchBucket(kinds: Set<FileKind>, cap: Int) {
      if (kinds.isEmpty() || cap <= 0) return
      val rows = st.recentPage(
        kinds = kinds,
        limit = cap + 1,
        includeSensitive = sensitive,
        order = view.sort,
        dates = view.dates,
        nowMs = nowMs,
        extensions = extensions,
      )
      if (rows.size > cap) anyMore = true
      rows.take(cap).forEach { combined.putIfAbsent(it.id, it) }
    }
    // Equal initial shelves across Photos, Videos, and Documents (+ smaller Audio slice).
    fetchBucket(photosKinds, perGroupLimit)
    fetchBucket(videoKinds, perGroupLimit)
    fetchBucket(docKinds, perGroupLimit)
    fetchBucket(audioKinds, (perGroupLimit / 2).coerceAtLeast(10))

    val sorted = combined.values.sortedWith(compareByDescending<IndexedFile> { it.modifiedMillis }.thenByDescending { it.id })
    val hidden = if (sensitive) 0 else st.recentHiddenCount(enabled, view.dates)
    RecentList(files = sorted, hidden = hidden, nextCursor = null, hasMore = anyMore, balancedInitial = true)
  }

  /** The files whose pictures are closest to [file]'s own (the phone's "Find similar"). Empty for a file with no picture vector. */
  suspend fun similar(file: IndexedFile, filter: KindFilter, view: ResultView = ResultView.DEFAULT, limit: Int = SIMILAR_LIMIT): SearchResults = withContext(Dispatchers.Default) { h.access.read(SearchResults(file.name, emptyList(), 0, 0L, indexIncomplete = true)) {
    h.touch(file.name, filter)
    val st = h.searcher() ?: return@read SearchResults(file.name, emptyList(), 0, 0L, indexIncomplete = true)
    val on = h.kinds()
    val ask = if (on.size < Crawler.KINDS.size) limit * 3 else limit
    onlyKinds(st.similar(file.id, filter, ask, includeSensitive = h.includeSensitive(), view = view, label = file.name, crossModal = true), on, limit)
  } }

  /** The dates of the newest files: what [ClockSense] weighs against the computer's clock. */
  fun newestDates(clockMs: Long): List<Long> = h.access.read(emptyList()) { h.store()?.newestDates(ClockSense.EVIDENCE_FILES, ClockSense.ceiling(clockMs)) ?: emptyList() }

  /** True when any of [files] holds [phrase] as words (its name or its text), which makes a date phrase part of what is looked for. */
  fun anyMentions(phrase: String, files: List<IndexedFile>): Boolean = h.access.read(false) {
    val st = h.searcher() ?: return@read false
    st.mentioning(phrase, files.map { it.id }).isNotEmpty()
  }

  fun fileById(id: Long): IndexedFile? = h.access.read(null) { h.store()?.fileById(id) }

  /**
   * The opening text of a document, PDF, recording or video as it was indexed: what the preview shows for a file that came up with no match
   * to quote (the Recent list, where nothing was typed). The first stored chunks joined up to about [maxChars], cut at a word; null when the
   * file has no text (a picture, an empty file, one that is not indexed yet). Reads the index only, so it is quick; call it off the UI thread.
   */
  fun leadText(fileId: Long, maxChars: Int = LEAD_CHARS): String? = h.access.read(null) {
    val st = h.store() ?: return@read null
    joinLead(st.storedChunks(fileId, 0, LEAD_CHUNKS).map { it.second }, maxChars)
  }

  companion object {
    /** High ceiling matching Searcher's FTS5 cap (1000) so neither Main Window nor Quick Panel arbitrarily truncates matches. */
    const val LIMIT = 1000
    const val QUERY_CACHE_CAPACITY = 64
    /** Keyset page size for infinite browse scrolling (flat RAM over 100k+ files). */
    const val BROWSE_PAGE_SIZE = 120
    /** Max raw keyset windows scanned per page when filtering `type:screenshot` so camera bursts never stall scrolling. */
    const val SCREENSHOT_MAX_WINDOWS = 8
    /** Equal initial per-category shelf fetch for balanced Desktop Recents (Photos, Videos, Documents). */
    const val BALANCED_SHELF_LIMIT = 40
    /** Legacy alias kept for compatibility with callers referencing RECENT_LIMIT. */
    const val RECENT_LIMIT = BROWSE_PAGE_SIZE
    const val SIMILAR_LIMIT = 60
    /** The preview's lead text: at most this many characters, from at most this many of the file's first chunks. */
    const val LEAD_CHARS = 1200
    const val LEAD_CHUNKS = 6

    /** [chunks] as one run of text of about [maxChars] (whitespace collapsed, cut at a word with an ellipsis); null when there is none. Pure. */
    fun joinLead(chunks: List<String>, maxChars: Int): String? {
      val sb = StringBuilder()
      for (c in chunks) {
        val one = c.replace(Regex("\\s+"), " ").trim()
        if (one.isEmpty()) continue
        if (sb.isNotEmpty()) sb.append(' ')
        sb.append(one)
        if (sb.length > maxChars) break
      }
      if (sb.isEmpty()) return null
      if (sb.length <= maxChars) return sb.toString()
      val cut = sb.lastIndexOf(" ", maxChars).takeIf { it > maxChars / 2 } ?: maxChars
      return sb.substring(0, cut).trimEnd() + "\u2026"
    }
    /** Fewer similar pictures than this while the index is unfinished: the list is thin, and the "still learning" note is shown. */
    const val SIMILAR_THIN = 10
    /** What can be a seed for "Find similar": every indexed modality (photos, screenshots, videos, documents, PDFs, audio). */
    val SIMILAR_KINDS = setOf(
      FileKind.IMAGE, FileKind.SCREENSHOT, FileKind.VIDEO,
      FileKind.DOCUMENT, FileKind.PDF, FileKind.AUDIO,
    )

    /** [r] without the hits of kinds that are switched off, cut to [limit], the strong count kept in step. Pure. */
    fun onlyKinds(r: SearchResults, on: Set<FileKind>, limit: Int): SearchResults {
      if (on.size >= Crawler.KINDS.size) return if (r.hits.size <= limit) r else r.copy(hits = r.hits.take(limit), strongCount = r.strongCount.coerceAtMost(limit))
      val kept = r.hits.withIndex().filter { it.value.file.kind in on }
      val strong = kept.count { it.index < r.strongCount }
      return r.copy(hits = kept.map { it.value }.take(limit), strongCount = strong.coerceAtMost(limit))
    }
  }
}

/** The date chip's choice when it was made by hand: a quick preset (worked out again at each search, so "Today" stays today) or a picked range. */
sealed interface ManualDate {
  data class Preset(val preset: DatePreset) : ManualDate
  data class Picked(val filter: DateFilter) : ManualDate
}

/** What a raw query, the chips and the sorts add up to: the words to search, the date, the order, and whether it is a search at all. */
class Derived(
  val text: String,
  val date: ActiveDate?,
  val sort: SortOrder,
  val similar: Boolean = false,
  val inline: InlineQueryFilters.Parsed = InlineQueryFilters.Parsed(text),
) {
  /** Browsing: no words and no "Find similar" (that is a result list of its own, with Best match). */
  val browse: Boolean get() = text.isEmpty() && !similar
  val view: ResultView get() = ResultView(sort, date?.filter?.range, date?.phrase)
}

/** One answer for the window: what [SearchSession.load] reports as it goes. */
data class SessionAnswer(
  val derived: Derived,
  val query: String,
  val hits: SearchResults?,
  val recent: RecentList?,
  val similar: SimilarTo?,
  val skewMs: Long,
)

/**
 * The phone's view-model rules for sort and date, ported with the same names so the two stay readable side by side:
 *  - the sort is remembered per kind of list (browsing starts at Newest, results at Best match), for the session only;
 *  - a date typed in the words ("last week") is read by the core's [DateParser]; a date chosen on the chip is a preset (worked out again
 *    each time) or a picked range; the chip's cross dismisses a typed phrase (it is then ordinary words) or clears a chosen date;
 *  - a typed date phrase that finds nothing is searched again as words, and kept as words if a file proves the phrase is content;
 *  - "now" is the computer's clock unless the files prove it behind ([ClockSense]).
 * Not thread safe by itself: the controller calls it from one collector at a time and sets the chips from the UI thread (the fields are
 * volatile or copied under [lock]).
 */
class SearchSession(
  private val api: SearchApi,
  private val clock: () -> ZonedDateTime = { ZonedDateTime.now() },
  private val weekStart: () -> DayOfWeek = { WeekFields.of(Locale.getDefault()).firstDayOfWeek },
) {
  private val lock = Any()
  private var browseSort = SortOrder.NEWEST
  private var resultsSort = SortOrder.BEST
  private var manualDate: ManualDate? = null
  private val ignored = HashSet<String>()
  @Volatile private var similarTo: IndexedFile? = null
  @Volatile private var clockEvidence: List<Long> = emptyList()

  val similar: SimilarTo? get() = similarTo?.let { SimilarTo(it.id, it.name) }

  /** The clock, unless the files prove it behind ([ClockSense]); to the millisecond the clock itself when it is right. */
  fun now(): ZonedDateTime = ClockSense.now(clock(), clockEvidence)

  /** How far the computer's clock is behind its own files, in ms; 0 for a right clock. Ages count from clock + this. */
  fun skewMs(): Long = ClockSense.skewMs(clock().toInstant().toEpochMilli(), clockEvidence)

  private fun senseClock() {
    clockEvidence = api.newestDates(clock().toInstant().toEpochMilli())
  }

  fun derive(query: String): Derived = synchronized(lock) {
    val inline = InlineQueryFilters.parse(query)
    val parsed = DateParser.parse(inline.remainingQuery, now(), weekStart(), ignored)
    val date = parsed.date?.let { ActiveDate(it.filter, it.phrase) } ?: when (val m = manualDate) {
      is ManualDate.Preset -> ActiveDate(DateParser.preset(m.preset, now(), weekStart()))
      is ManualDate.Picked -> ActiveDate(m.filter)
      null -> null
    }
    val text = parsed.text.trim()
    val similar = similarTo != null && text.isEmpty() && !inline.hasInlineFilter
    Derived(text, date, if (text.isEmpty() && !similar) browseSort else resultsSort, similar, inline)
  }

  /** A dismissed date phrase stays dismissed only while it is still in the box. Call on each new query text. */
  fun queryChanged(text: String) {
    synchronized(lock) {
      if (text.isNotBlank() && similarTo != null) similarTo = null
      val lower = text.lowercase()
      ignored.retainAll { lower.contains(it) }
    }
  }

  fun setSort(order: SortOrder, query: String) {
    val browse = derive(query).browse
    synchronized(lock) { if (browse) browseSort = if (order == SortOrder.BEST) SortOrder.NEWEST else order else resultsSort = order }
  }

  fun setDatePreset(preset: DatePreset) = synchronized(lock) { manualDate = ManualDate.Preset(preset) }

  fun setDateRange(from: LocalDate, to: LocalDate) = synchronized(lock) { manualDate = ManualDate.Picked(DateParser.custom(from, to, clock().zone)) }

  /**
   * The chip's cross. A date read from the words is dismissed (those words are searched as ordinary words from now on, and the box is not
   * edited); a date chosen on the chip is simply cleared.
   */
  fun clearDate(query: String) {
    val phrase = derive(query).date?.phrase
    synchronized(lock) { if (phrase != null) ignored += phrase else manualDate = null }
  }

  fun findSimilar(file: IndexedFile) = synchronized(lock) { similarTo = file; ignored.clear() }
  fun clearSimilar() = synchronized(lock) { similarTo = null }

  /**
   * Answers [query] for [filter], reporting each step to [report]: words first, then the fused answer; the Recent list when the words are
   * empty; the similar list when "Find similar" is on. [meaningDelayMs] holds the embed back while a word is being typed. Cancel it with the
   * coroutine. With [quiet] a words-only interim answer is not reported (a refresh of a list the person is already reading must not flash).
   */
  suspend fun load(
    query: String,
    filter: KindFilter,
    meaningDelayMs: Long,
    quiet: Boolean,
    extraExtensions: Set<String> = emptySet(),
    photosIncludesScreenshots: Boolean = true,
    report: (SessionAnswer) -> Unit,
  ) {
    withContext(Dispatchers.Default) { senseClock() }
    val d = derive(query)
    val skew = skewMs()
    val seed = similarTo.takeIf { d.text.isEmpty() }
    if (seed != null) {
      val r = api.similar(seed, filter, d.view)
      if (similarTo?.id != seed.id) return   // left "Find similar" while it ran: the list that follows is not this one
      report(SessionAnswer(d, "", r, null, similar, skew))
      return
    }
    val enabledKinds = api.enabledKinds()
    val effectiveKinds = d.inline.effectiveKinds(filter, enabledKinds, photosIncludesScreenshots = photosIncludesScreenshots)
    val combinedExts = d.inline.extensions + extraExtensions
    if (d.text.isEmpty()) {
      if (effectiveKinds.isEmpty()) {
        report(SessionAnswer(d, "", null, RecentList(emptyList(), 0), null, skew))
        return
      }
      val recent = withContext(Dispatchers.Default) {
        if (filter == KindFilter.ALL && !d.inline.hasInlineFilter && combinedExts.isEmpty() && d.view.sort == SortOrder.NEWEST && d.view.dates == null) {
          api.recentBalanced(d.view)
        } else {
          api.recentPage(
            filter = filter,
            view = d.view,
            limit = SearchApi.BROWSE_PAGE_SIZE,
            cursor = null,
            extensions = combinedExts,
            screenshotOnly = d.inline.screenshotOnly,
            kindsOverride = effectiveKinds,
          )
        }
      }
      report(SessionAnswer(d, "", null, recent, null, skew))
      return
    }
    if (effectiveKinds.isEmpty()) {
      report(SessionAnswer(d, d.text, SearchResults(d.text, emptyList(), 0, 0L, indexIncomplete = false), null, null, skew))
      return
    }
    var phraseWasContent = false
    api.search(
      d.text,
      filter,
      d.view,
      meaningDelayMs = meaningDelayMs,
      extensions = combinedExts,
      kindsOverride = effectiveKinds,
    ).collect { rawResults ->
      val results = if (!d.inline.screenshotOnly) rawResults else {
        val kept = rawResults.hits.withIndex().filter { InlineQueryFilters.isScreenshotFile(it.value.file) }
        val strong = kept.count { it.index < rawResults.strongCount }
        rawResults.copy(hits = kept.map { it.value }, strongCount = strong)
      }
      val phrase = d.date?.phrase
      if (results.complete && results.hits.isEmpty() && phrase != null && !phraseWasContent && phraseIsContent(query, filter, phrase)) {
        phraseWasContent = true
        return@collect
      }
      if (quiet && !results.complete) return@collect
      report(SessionAnswer(d, d.text, results, null, null, skew))
    }
    if (phraseWasContent) load(query, filter, 0L, quiet, extraExtensions, photosIncludesScreenshots, report)   // the phrase is in `ignored` now: the same query, without the date chip
  }

  /** Asks the query again with [phrase] read as words. If that proves the phrase was content, it stays in [ignored] and this returns true. */
  private suspend fun phraseIsContent(query: String, filter: KindFilter, phrase: String): Boolean {
    val added = ArrayList<String>()
    synchronized(lock) {
      if (ignored.add(phrase)) added += phrase
      // Dismissing "from september" lets the scan go on to the shorter "september" inside it: dismiss every reading of the same words.
      while (true) {
        val inner = DateParser.parse(query, now(), weekStart(), ignored).date?.phrase ?: break
        if (inner !in phrase) break
        ignored += inner; added += inner
      }
    }
    var proven = false
    try {
      val d = derive(query)
      var last: SearchResults? = null
      api.search(d.text, filter, d.view).collect { last = it }
      // Only files that matched on words can show the phrase is written in them; a meaning-only hit proves nothing.
      val matched = last?.hits.orEmpty().filter { it.reason != MatchReason.MEANING }.map { it.file }
      proven = matched.isNotEmpty() && withContext(Dispatchers.Default) { api.anyMentions(phrase, matched) }
    } finally {
      if (!proven) synchronized(lock) { ignored.removeAll(added.toSet()) }   // also when a keystroke cancels the probe: the date applies until it is proven wrong
    }
    return proven
  }
}

/** The date a file's age is counted from: never later than [now] (a file cannot be from the future, and a wrong date must not say "in 3 min."). */
fun ageBasis(millis: Long, now: Long): Long = if (millis > now) now else millis
