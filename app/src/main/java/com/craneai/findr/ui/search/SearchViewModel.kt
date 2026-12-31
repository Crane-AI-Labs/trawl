package com.craneai.findr.ui.search

import com.craneai.findr.apps.AppSearchEntry
import com.craneai.findr.apps.AppSearchService
import com.craneai.findr.apps.SemanticAppIndex
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.FindrLog.redact
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.craneai.findr.core.ClockSense
import com.craneai.findr.core.DateFilter
import com.craneai.findr.core.DateParser
import com.craneai.findr.core.DatePreset
import com.craneai.findr.core.IndexPhase
import com.craneai.findr.core.IndexStatus
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.PauseReason
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SortOrder
import com.craneai.findr.core.SearchEngine
import com.craneai.findr.core.SearchResults
import com.craneai.findr.engine.FindrEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.WeekFields
import java.util.Locale

/** What the home list is showing right now. */
enum class SearchMode { RECENT, RESULTS }

data class SearchUiState(
  val query: String = "",
  val filter: KindFilter = KindFilter.ALL,
  /** Optional format sub-filter inside [filter] (e.g. PDF, Word, Excel/CSV, PNG, MP4). Null = all types. */
  val subType: FileSubType? = null,
  /** Grid tiles (default) or dense metadata List rows for all files including photos. */
  val viewMode: ResultViewMode = ResultViewMode.GRID,
  val mode: SearchMode = SearchMode.RECENT,
  val feed: List<FeedItem> = emptyList(),
  /** A search is in flight (the previous list stays on screen, so typing never flashes empty). */
  val searching: Boolean = false,
  /** The query ran and nothing matched at all. */
  val nothingFound: Boolean = false,
  /** Results may grow as Findr finishes reading files. */
  val indexIncomplete: Boolean = false,
  /** Results are for `query`; false while the box has moved on and the debounce has not fired yet. */
  val resultsQuery: String = "",
  /** This list is the same question asked again by a refresh (app back in front, files arriving), not a new one: it never moves by itself. */
  val quietRefresh: Boolean = false,
  /** The first list (recent files, for a fresh start) has been built. Drives reportFullyDrawn. */
  val loaded: Boolean = false,
  /** Sensitive files kept out of this list: only counted ("3 hidden"), never named. */
  val hiddenCount: Int = 0,
  /** Sensitive files are in this list (the person unlocked them, or turned the setting on). The window goes FLAG_SECURE. */
  val showsSensitive: Boolean = false,
  /** They are shown only for now (unlocked on the chip), so the chip offers to hide them again. */
  val revealedForNow: Boolean = false,
  /** The embedding engine failed its self-test: results are from words alone, and the screen says Findr is repairing itself. */
  val repairing: Boolean = false,
  /** The order of the list now on screen. Best match only exists with a query; browsing is Newest unless changed. */
  val sort: SortOrder = SortOrder.NEWEST,
  /** The date filter in force (read from the query, or chosen on the chip), or null for any time. */
  val date: ActiveDate? = null,
  /** The files ticked in selection mode (index ids). Selection mode is on exactly while this is not empty. */
  val selected: Set<Long> = emptySet(),
  /** "Find similar" is on: the list is the files like this one (the query is empty). Shown as one chip the person can take away. */
  val similar: SimilarTo? = null,
  /** One-shot scroll position to restore when returning from "Find similar" via Back or chip cross. */
  val pendingScrollRestore: ScrollRestore? = null,
  /** How far the phone's clock is behind its own files, in ms ([com.craneai.findr.core.ClockSense]); 0 for a right clock. Ages on the list count from clock + this. */
  val clockSkewMs: Long = 0L,
  /** Live visible indexed file count per [KindFilter] (from the index; empty until loaded). Never hardcoded. */
  val kindCounts: Map<KindFilter, Int> = emptyMap(),
)

/** The file "Find similar" started from. */
data class SimilarTo(val id: Long, val name: String)

/** Saved list/grid scroll position & anchor file captured before entering "Find similar", restored on exit. */
data class ScrollRestore(
  val firstVisibleItemIndex: Int,
  val firstVisibleItemScrollOffset: Int,
  val anchorFileId: Long? = null,
  val token: Int = 0,
)

/**
 * The date the list is limited to. [phrase] is the text of the query it was read from ("last week"); null when the person chose it
 * from the date chip. Either way it is one chip the person can take away.
 */
data class ActiveDate(val filter: DateFilter, val phrase: String? = null)

/** What, in the indexing status, makes the visible list stale. Not the counts: they change on every file, the list must not reload that often. */
internal fun refreshKey(status: IndexStatus) =
  Triple(status.phase, status.pauseReason, status.filesKnown == 0) to status.indexOpening

/** The date chip's choice when it was made by hand: a quick preset (worked out again at each search, so "Today" stays today) or a picked range. */
private sealed interface ManualDate {
  data class Preset(val preset: DatePreset) : ManualDate
  data class Picked(val filter: DateFilter) : ManualDate
}

class SearchViewModel(
  private val engine: SearchEngine,
  private val clock: () -> ZonedDateTime = { ZonedDateTime.now() },
  private val weekStart: () -> DayOfWeek = { WeekFields.of(Locale.getDefault()).firstDayOfWeek },
  /** Where the browse feed is built (thousands of items, off the UI thread). Tests pass their own dispatcher so they can wait for it. */
  private val feedDispatcher: CoroutineDispatcher = Dispatchers.Default,
  private val appSearch: AppSearchService = (engine as? FindrEngine)?.appSearch ?: AppSearchService.NONE,
) : ViewModel() {
  private data class Request(val query: String, val filter: KindFilter, val immediate: Boolean, val nonce: Int = 0)

  /** Scores an unscored picture on screen, for the blur (PreviewBlur; blur until scored). */
  val privacyCheck: com.craneai.findr.core.PrivacyCheck get() = engine.privacyCheck

  /** What a raw query, the chips and the sorts add up to: the words to search, the date, the order, and whether it is a search at all. */
  private class Derived(val text: String, val date: ActiveDate?, val sort: SortOrder, val similar: Boolean = false) {
    /** Browsing: no words and no "Find similar" (that is a result list of its own, with Best match). */
    val browse get() = text.isEmpty() && !similar
    val view get() = ResultView(sort, date?.filter?.range, date?.phrase)
  }

  // The sort is remembered for the session, one per kind of list: browsing and results. Not saved to disk: a new launch starts at
  // Newest / Best match, the order people expect first.
  private var browseSort = SortOrder.NEWEST
  private var resultsSort = SortOrder.BEST
  private var manualDate: ManualDate? = null
  private var activeSubType: FileSubType? = null
  private var activeViewMode: ResultViewMode = ResultViewMode.GRID
  /** Date phrases the person took off with the chip's cross: read as ordinary words until they leave the query. */
  private val ignored = HashSet<String>()

  /**
   * The dates of the newest files, as of the last load: what [ClockSense] weighs against the phone's clock. A phone whose clock is
   * behind its own files (a TECNO that read 31 August with files dated October) would otherwise resolve "in October" to a month
   * that has not happened. Empty until the first load, and for an engine without an index: the clock then stands.
   */
  @Volatile private var clockEvidence: List<Long> = emptyList()
  private var clockSensedAtMs = Long.MIN_VALUE
  private var clockSensedNonce = Int.MIN_VALUE
  private var kindCountsNonce = Int.MIN_VALUE

  private suspend fun refreshKindCountsIfNeeded(nonce: Int) {
    if (nonce == kindCountsNonce && _state.value.kindCounts.isNotEmpty()) return
    val counts = engine.kindCounts()
    kindCountsNonce = nonce
    if (counts != _state.value.kindCounts) _state.update { it.copy(kindCounts = counts) }
  }

  /** The clock, unless the files prove it behind ([ClockSense]); to the millisecond the clock itself when it is right. */
  private fun now(): ZonedDateTime = ClockSense.now(clock(), clockEvidence)

  /**
   * Reads the newest files' dates again (an index scan) and tells the screen how far behind the clock is, if it is.
   * Cached across consecutive typing keystrokes: refreshes on the first load, whenever the index/reload [nonce]
   * moves, or after [CLOCK_SENSE_TTL_MS] (60 s).
   */
  private suspend fun senseClock(nonce: Int) {
    val clockMs = clock().toInstant().toEpochMilli()
    if (clockSensedAtMs != Long.MIN_VALUE && nonce == clockSensedNonce && kotlin.math.abs(clockMs - clockSensedAtMs) < CLOCK_SENSE_TTL_MS) return
    clockEvidence = engine.newestDates(ClockSense.EVIDENCE_FILES, ClockSense.ceiling(clockMs))
    clockSensedAtMs = clockMs
    clockSensedNonce = nonce
    val skew = ClockSense.skewMs(clockMs, clockEvidence)
    if (_state.value.clockSkewMs != skew) _state.update { it.copy(clockSkewMs = skew) }
  }

  private fun derive(query: String): Derived {
    val parsed = DateParser.parse(query, now(), weekStart(), ignored)
    val date = parsed.date?.let { ActiveDate(it.filter, it.phrase) } ?: when (val m = manualDate) {
      is ManualDate.Preset -> ActiveDate(DateParser.preset(m.preset, now(), weekStart()))
      is ManualDate.Picked -> ActiveDate(m.filter)
      null -> null
    }
    val text = parsed.text.trim()
    val similar = similarTo != null && text.isEmpty()
    return Derived(text, date, if (text.isEmpty() && !similar) browseSort else resultsSort, similar)
  }

  /** Brings the chips in the state up to date at once (the list itself follows when its search lands). */
  private fun showDerived(query: String, withSort: Boolean = true) {
    val d = derive(query)
    // The sort belongs to the list on screen (its chip must never name an order its own menu lacks), so a change of KIND of list
    // (home <-> answers) brings its sort in with the list itself, not with the keystroke. A sort the person picks applies at once.
    _state.update { if (withSort) it.copy(sort = d.sort, date = d.date) else it.copy(date = d.date) }
  }

  /**
   * The home list as it was last built, kept so that clearing the box can put it back in ONE state change. Without it the box was empty
   * for the 0.1 to 1 s the reload takes while the list, header and chips were still the answers' (B1: a frame with the old list under the
   * new header). Only valid for the same chips and while nothing has asked for a reload since ([nonce]).
   */
  private class HomeSnapshot(
    val filter: KindFilter, val subType: FileSubType?, val viewMode: ResultViewMode, val sort: SortOrder, val date: ActiveDate?, val nonce: Int,
    val feed: List<FeedItem>, val hidden: Int, val showsSensitive: Boolean,
  )
  private var home: HomeSnapshot? = null

  /** Puts the cached home list back with the box empty, in one state update. False (nothing changed) when there is no valid one. */
  private fun publishCachedHome(scrollRestore: ScrollRestore? = null): Boolean {
    if (similarTo != null) return false
    val h = home ?: return false
    val r = request.value
    val d = derive("")
    if (h.filter != r.filter || h.subType != activeSubType || h.viewMode != activeViewMode || h.nonce != r.nonce || h.sort != d.sort || h.date != d.date) return false
    lastResults = null
    _state.update {
      it.copy(
        query = "", sort = h.sort, date = h.date, mode = SearchMode.RECENT, feed = h.feed, selected = it.selected.keepIn(h.feed),
        loaded = true, searching = false, nothingFound = false, indexIncomplete = false, resultsQuery = "", similar = null,
        pendingScrollRestore = scrollRestore ?: it.pendingScrollRestore,
        hiddenCount = h.hidden, showsSensitive = h.showsSensitive,
        revealedForNow = engine.sensitiveRevealed.value && !engine.settings.value.showSensitive,
      )
    }
    return true
  }

  private val request = MutableStateFlow(Request("", KindFilter.ALL, immediate = true))
  private val wordsOnlyRequest = MutableStateFlow<Request?>(null)
  private val _state = MutableStateFlow(SearchUiState())
  val state: StateFlow<SearchUiState> = _state

  private var lastResults: SearchResults? = null
  private var lastLexicalApps: List<AppSearchEntry> = emptyList()
  private var lastSemanticApps: List<AppSearchEntry> = emptyList()
  private var weakExpanded = false
  /** The file "Find similar" was started on (whole file: the engine needs its name too). Typing a query leaves it. */
  private var similarTo: IndexedFile? = null
  /** Query active before entering "Find similar" (null or blank when started from Home); restored when leaving Find similar. */
  private var queryBeforeSimilar: String? = null
  /** Scroll position & anchor file captured before entering "Find similar"; restored on Back or chip cross. */
  private var scrollBeforeSimilar: ScrollRestore? = null
  private var scrollRestoreSeq = 0

  // FindrPerf (J2): what the person feels. Time from the last keystroke to the words-first answer being on screen, to the
  // meaning answer, and whether the top result moved between the two. One logcat line each (`adb logcat -s FindrPerf`).
  private var typedAtNs = 0L
  private var wordsTopId: Long? = null
  private var pendingMark: String? = null

  init {
    viewModelScope.launch {
      request.collectLatest { r ->
        // Type-to-filter: the words answer comes on every keystroke (one FTS query, ~60 ms on the Infinix). Only the meaning
        // step waits for a ~250 ms pause in typing (ProgressiveSearch), so the next keystroke cancels it before an embed starts.
        // Chips, clearing and refreshes do not wait at all.
        try {
          load(r)
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          _state.update { it.copy(searching = false) }
        }
      }
    }
    // Results fill in as indexing advances; re-run the current search whenever the phase changes. "Delete everything" while already
    // paused keeps the phase (it only changes why, and empties the index), so the reason and "nothing known" are part of the key:
    // the recent list, the hidden chip and any results must not keep file names the person just deleted.
    viewModelScope.launch {
      engine.status.map { refreshKey(it) }.distinctUntilChanged().drop(1).collect {
        request.update { r -> r.copy(immediate = true, nonce = r.nonce + 1) }
      }
    }
    viewModelScope.launch {
      combine(engine.meaningReady, wordsOnlyRequest) { ready, answered -> answered.takeIf { ready } }.collect { answered ->
        if (answered != null) {
          wordsOnlyRequest.value = null
          request.update { current ->
            if (current == answered) current.copy(immediate = true, nonce = current.nonce + 1) else current
          }
        }
      }
    }
    // The engine's self-test failing (or passing again) changes what a search can do: show the note, and run the search again.
    viewModelScope.launch {
      engine.searchRepairing.collect { r ->
        val changed = _state.value.repairing != r
        _state.update { it.copy(repairing = r) }
        if (changed) request.update { q -> q.copy(immediate = true, nonce = q.nonce + 1) }
      }
    }
    // Unlocking or hiding sensitive results, or flipping the setting, changes what the list holds: run it again at once.
    viewModelScope.launch {
      combine(engine.sensitiveRevealed, engine.settings.map { it.showSensitive }.distinctUntilChanged()) { a, b -> a to b }
        .distinctUntilChanged().drop(1).collect {
          request.update { r -> r.copy(immediate = true, nonce = r.nonce + 1) }
        }
    }
    // Refresh an active unfiltered query when semantic app vectors finish warming up or syncing.
    viewModelScope.launch {
      appSearch.readyGeneration.drop(1).collect {
        val cur = request.value
        if (cur.query.isNotBlank() && cur.filter == KindFilter.ALL && similarTo == null) {
          request.update { r -> r.copy(immediate = true, nonce = r.nonce + 1) }
        }
      }
    }
  }

  private val _markedSensitive = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

  /** Fires after a file is marked sensitive (not unmarked). Home uses it to offer the app lock the first time (onboarding v2). */
  val markedSensitive: SharedFlow<Unit> = _markedSensitive

  /** "Mark as sensitive" / "Not sensitive" on one file. The list reloads, so a newly marked file leaves it at once. */
  fun markSensitive(file: IndexedFile, sensitive: Boolean) {
    viewModelScope.launch {
      engine.setSensitive(file, sensitive)
      if (sensitive) _markedSensitive.tryEmit(Unit)
      request.update { r -> r.copy(immediate = true, nonce = r.nonce + 1) }
    }
  }

  /** "Mark as sensitive" / "Not sensitive" on every file in [files] that the change applies to (marking skips the already sensitive, unmarking skips those only sensitive by their folder). */
  fun markSensitive(files: List<IndexedFile>, sensitive: Boolean) {
    val todo = files.filter { if (sensitive) !it.sensitive else it.markedSensitive }
    if (todo.isEmpty()) return
    viewModelScope.launch {
      todo.forEach { engine.setSensitive(it, sensitive) }
      if (sensitive) _markedSensitive.tryEmit(Unit)
      clearSelection()
      request.update { r -> r.copy(immediate = true, nonce = r.nonce + 1) }
    }
  }

  /** Reads the locally stored OCR / speech transcript / document text for [file]. */
  suspend fun readRecognizedText(file: IndexedFile): String = engine.readRecognizedText(file.id)

  /** Updates the locally indexed recognized text for [file] and refreshes search immediately. */
  suspend fun saveRecognizedText(file: IndexedFile, newText: String): Boolean {
    val ok = engine.updateRecognizedText(file.id, newText)
    if (ok) request.update { r -> r.copy(immediate = true, nonce = r.nonce + 1) }
    return ok
  }

  /** Prunes a user-trashed file from the local index and reloads the current feed immediately. */
  suspend fun onFileDeleted(fileId: Long) {
    engine.pruneDeletedFiles(listOf(fileId))
    request.update { r -> r.copy(immediate = true, nonce = r.nonce + 1) }
  }

  /** Updates a moved file's folder location in the local index and reloads the current feed immediately. */
  suspend fun onFileMoved(fileId: Long, newRelativePath: String, newUri: String?, newName: String? = null) {
    engine.updateFileLocation(fileId, newRelativePath, newUri, newName)
    request.update { r -> r.copy(immediate = true, nonce = r.nonce + 1) }
  }

  fun setQuery(text: String) {
    if (text == request.value.query) return
    if (text.isNotBlank() && similarTo != null) {
      similarTo = null
      queryBeforeSimilar = null
      scrollBeforeSimilar = null
      _state.update { it.copy(similar = null, pendingScrollRestore = null) }
    }
    typedAtNs = System.nanoTime()
    wordsTopId = null
    weakExpanded = false
    // A dismissed date phrase stays dismissed only while it is still in the box.
    val lower = text.lowercase()
    ignored.retainAll { lower.contains(it) }
    // Clearing the box swaps the whole list at once (cached home). Otherwise only the date chip follows the keystroke; the sort comes with the list.
    if (text.isBlank() && publishCachedHome()) {
      request.update { it.copy(query = text, immediate = true) }
      return
    }
    _state.update { it.copy(query = text, searching = text.isNotBlank()) }
    showDerived(text, withSort = false)
    request.update { it.copy(query = text, immediate = false) }
  }

  fun setFilter(filter: KindFilter) {
    if (filter == request.value.filter) return
    val nextSub = activeSubType?.takeIf { filter in it.filters }
    activeSubType = nextSub
    _state.update { it.copy(filter = filter, subType = nextSub) }
    request.update { it.copy(filter = filter, immediate = true) }
  }

  /** Narrows the active [KindFilter] to a specific format (e.g. PDF, Word, Excel/CSV), or null for all types. */
  fun setSubType(subType: FileSubType?) {
    val valid = subType?.takeIf { request.value.filter in it.filters }
    if (valid == activeSubType) return
    activeSubType = valid
    _state.update { it.copy(subType = valid) }
    rerun()
  }

  /** Switches between Grid tiles and dense metadata List rows. */
  fun setViewMode(mode: ResultViewMode) {
    if (mode == activeViewMode) return
    activeViewMode = mode
    _state.update { it.copy(viewMode = mode) }
    rerun()
  }

  private fun applySubType(hits: List<com.craneai.findr.core.SearchHit>, strongCount: Int): Pair<List<com.craneai.findr.core.SearchHit>, Int> {
    val st = activeSubType ?: return hits to strongCount
    val split = strongCount.coerceIn(0, hits.size)
    val strong = hits.subList(0, split).filter { st.matches(it.file.name) }
    val weak = hits.subList(split, hits.size).filter { st.matches(it.file.name) }
    return (strong + weak) to strong.size
  }

  // ---- find similar --------------------------------------------------------------------------------------------------

  /**
   * "Find similar" on [file]: the result list becomes the files whose picture vectors are closest to its own. The query box is
   * emptied (the words and the file cannot both be the question), while any active query and scroll position are remembered so
   * Back or the chip's cross restores them; the kind chips, the date and the sort keep working.
   */
  fun findSimilar(file: IndexedFile, firstVisibleItemIndex: Int = 0, firstVisibleItemScrollOffset: Int = 0) {
    if (similarTo == null) {
      queryBeforeSimilar = request.value.query
      scrollBeforeSimilar = ScrollRestore(
        firstVisibleItemIndex = firstVisibleItemIndex.coerceAtLeast(0),
        firstVisibleItemScrollOffset = firstVisibleItemScrollOffset.coerceAtLeast(0),
        anchorFileId = file.id,
      )
    }
    similarTo = file
    weakExpanded = false
    typedAtNs = 0L
    ignored.clear()
    _state.update {
      it.copy(
        query = "",
        similar = SimilarTo(file.id, file.name),
        pendingScrollRestore = null,
        searching = true,
        selected = emptySet(),
      )
    }
    showDerived("", withSort = false)
    request.update { it.copy(query = "", immediate = true, nonce = it.nonce + 1) }
  }

  /** System Back or the chip's cross: restores the prior query & scroll position when Find similar started from a search or browse list. */
  fun clearSimilar() {
    if (similarTo == null) return
    val prior = queryBeforeSimilar?.takeIf { it.isNotBlank() }
    val savedScroll = scrollBeforeSimilar?.copy(token = ++scrollRestoreSeq)
    queryBeforeSimilar = null
    scrollBeforeSimilar = null
    similarTo = null
    if (prior != null) {
      weakExpanded = false
      _state.update { it.copy(query = prior, similar = null, pendingScrollRestore = savedScroll, searching = true) }
      showDerived(prior, withSort = false)
      request.update { it.copy(query = prior, immediate = true, nonce = it.nonce + 1) }
      return
    }
    if (publishCachedHome(scrollRestore = savedScroll)) { request.update { it.copy(immediate = true) }; return }
    _state.update { it.copy(similar = null, pendingScrollRestore = savedScroll) }
    showDerived(request.value.query, withSort = false)
    weakExpanded = false
    request.update { it.copy(immediate = true, nonce = it.nonce + 1) }
  }

  /** Marks a one-shot [ScrollRestore] applied by the UI so subsequent list updates behave normally. */
  fun consumeScrollRestore(token: Int) {
    _state.update { if (it.pendingScrollRestore?.token == token) it.copy(pendingScrollRestore = null) else it }
  }

  // ---- sort and date -------------------------------------------------------------------------------------------------

  /** The order of whatever list is on screen: results (Best match by default) or browsing (Newest by default). Remembered for the session. */
  fun setSort(order: SortOrder) {
    val browse = derive(request.value.query).browse
    if (browse) browseSort = if (order == SortOrder.BEST) SortOrder.NEWEST else order else resultsSort = order
    rerun()
  }

  fun setDatePreset(preset: DatePreset) { manualDate = ManualDate.Preset(preset); rerun() }

  fun setDateRange(from: LocalDate, to: LocalDate) {
    manualDate = ManualDate.Picked(DateParser.custom(from, to, clock().zone))
    rerun()
  }

  /**
   * The chip's cross. A date read from the words is dismissed (those words are searched as ordinary words from now on, and the box is
   * not edited); a date chosen on the chip is simply cleared. Anything the person chose by hand stays under a dismissed phrase.
   */
  fun clearDate() {
    val phrase = _state.value.date?.phrase
    if (phrase != null) ignored += phrase else manualDate = null
    rerun()
  }

  private fun rerun() {
    showDerived(request.value.query)
    weakExpanded = false
    request.update { it.copy(immediate = true, nonce = it.nonce + 1) }
  }

  // ---- selection -----------------------------------------------------------------------------------------------------

  /** Long-press starts selection with this file; a tap while selecting ticks or unticks it. Unticking the last one ends selection. */
  fun toggleSelected(file: IndexedFile) = _state.update {
    it.copy(selected = if (file.id in it.selected) it.selected - file.id else it.selected + file.id)
  }

  /** Select all ticks everything the list shows; when everything is ticked already it clears instead. */
  fun selectAll() = _state.update {
    val all = it.feed.shownFiles().map { f -> f.id }.toSet()
    it.copy(selected = if (it.selected.containsAll(all)) emptySet() else all)
  }

  fun clearSelection() = _state.update { if (it.selected.isEmpty()) it else it.copy(selected = emptySet()) }

  /** The ticked files, in list order. */
  fun selectedFiles(): List<IndexedFile> = _state.value.let { s -> s.feed.shownFiles().filter { it.id in s.selected } }

  /** The search box gained focus: warm the model while the keyboard comes up (SearchEngine.prewarm is cheap if already warm). */
  fun prewarm() = engine.prewarm()

  /** Scrolling or typing: the index worker waits between files so the grid gets the CPU (SearchEngine.setUserInteracting). */
  fun setInteracting(active: Boolean) {
    engine.setUserInteracting(active || focusHeld)
    // Only the scroll itself, not the held focus: the on-demand privacy score of the pictures on screen waits for a scroll to stop,
    // never for the box's 30 s focus hold, or the results the person is looking at would stay blurred that long (blur until scored).
    engine.setUserScrolling(active)
  }

  /** The results grid is on screen (and not covered by the meter sheet): GPU encodes hold back (SearchEngine.setListVisible). */
  fun setListVisible(visible: Boolean) = engine.setListVisible(visible)

  private var focusHeld = false
  private var focusRelease: kotlinx.coroutines.Job? = null

  /**
   * The search box gained or lost focus. While it has focus the worker starts no new file, so the in-flight encode drains while
   * the person types and the first query does not queue behind it (the engine runs one model call at a time; that wait was
   * about 2 s of J2 during indexing on the A06). Released after 30 s at most, so a box left focused never stalls indexing.
   */
  fun setSearchFocus(focused: Boolean) {
    focusRelease?.cancel()
    focusHeld = focused
    engine.setUserInteracting(focused)
    if (focused) focusRelease = viewModelScope.launch {
      delay(FOCUS_HOLD_MS)
      focusHeld = false
      engine.setUserInteracting(false)
    }
  }

  fun toggleWeak() {
    weakExpanded = !weakExpanded
    val results = lastResults ?: return
    val d = derive(request.value.query)
    val sorted = d.sort != SortOrder.BEST
    val prioritize = !d.similar && shouldPrioritizeImagesAndDocuments(d.text, request.value.filter)
    val (filteredHits, filteredStrong) = applySubType(results.hits, results.strongCount)
    val fileFeed = buildResultFeed(
      filteredHits,
      filteredStrong,
      weakExpanded,
      sorted,
      listMode = activeViewMode == ResultViewMode.LIST,
      prioritizeImagesAndDocs = prioritize,
    )
    val blended = if (!d.similar && request.value.filter == KindFilter.ALL && activeSubType == null && d.date == null) {
      blendMainFeedWithApps(lastLexicalApps, lastSemanticApps, filteredHits, fileFeed, d.text)
    } else {
      fileFeed
    }
    _state.update { it.copy(feed = blended) }
  }

  /** The UI calls this one frame after a new feed was composed: that is when its pixels are on screen. */
  fun feedDrawn() {
    val mark = pendingMark ?: return
    pendingMark = null
    Log.i(PERF, mark.replace("@draw", "${(System.nanoTime() - typedAtNs) / 1_000_000}"))
  }

  private fun markResults(results: SearchResults) {
    if (typedAtNs == 0L) return
    val ids = results.hits.map { it.file.id }
    if (!results.complete) {
      wordsTopId = ids.firstOrNull()
      pendingMark = "words_ms=@draw q=\"${redact(results.query)}\" hits=${ids.size}"
    } else {
      val oldTop = wordsTopId
      val moved = if (oldTop == null) "n/a" else if (oldTop == ids.firstOrNull()) "same" else "moved_to_rank=${ids.indexOf(oldTop) + 1}"
      pendingMark = "meaning_ms=@draw q=\"${redact(results.query)}\" hits=${ids.size} top=$moved"
    }
  }

  private var lastAsked: List<Any?>? = null
  private var lastNonce = 0

  /** Keeps the list on screen when a refresh found the same files in the same order: nothing is recomposed, nothing can move. */
  private fun sameOrNew(old: List<FeedItem>, new: List<FeedItem>, quiet: Boolean): List<FeedItem> =
    if (quiet && old.size == new.size && old.indices.all { old[it].key == new[it].key }) old else new

  private suspend fun load(r: Request) {
    wordsOnlyRequest.value = null
    senseClock(r.nonce)
    refreshKindCountsIfNeeded(r.nonce)
    val d = derive(r.query)
    val q = d.text
    // The same question, chips, sort and date as the last time, only the nonce moved: a refresh. The person is looking at this list.
    val listMode = activeViewMode == ResultViewMode.LIST
    val subType = activeSubType
    val asked = listOf(r.query, r.filter, subType, activeViewMode, d.sort, d.date, similarTo?.id)
    val quiet = (_state.value.loaded || _state.value.mode == SearchMode.RESULTS) && asked == lastAsked && r.nonce != lastNonce
    lastAsked = asked
    lastNonce = r.nonce
    val seed = similarTo.takeIf { q.isEmpty() }
    if (seed != null) {
      _state.update { it.copy(searching = true, date = d.date) }
      val results = engine.similar(seed, r.filter, SIMILAR_LIMIT, d.view)
      if (similarTo?.id != seed.id) return   // left "Find similar" while it ran: the list that follows is not this one
      lastResults = results
      val (filteredHits, filteredStrong) = applySubType(results.hits, results.strongCount)
      val feed = buildResultFeed(filteredHits, filteredStrong, weakExpanded, sorted = d.sort != SortOrder.BEST, listMode = listMode, prioritizeImagesAndDocs = false)
      _state.update {
        it.copy(
          mode = SearchMode.RESULTS,
          sort = d.sort,
          feed = feed,
          selected = it.selected.keepIn(feed),
          searching = false,
          nothingFound = filteredHits.isEmpty(),
          // "Still learning" only when the list is genuinely thin: a full list of similar pictures needs no excuse.
          indexIncomplete = results.indexIncomplete && filteredHits.size < SIMILAR_THIN,
          resultsQuery = "",
          loaded = true,
          hiddenCount = results.hiddenCount,
          showsSensitive = filteredHits.any { h -> h.file.sensitive },
          revealedForNow = engine.sensitiveRevealed.value && !engine.settings.value.showSensitive,
        )
      }
      return
    }
    if (q.isEmpty()) {
      lastResults = null
      lastLexicalApps = emptyList()
      lastSemanticApps = emptyList()
      val rawRecent = engine.recent(r.filter, RECENT_LIMIT, d.view)
      val recent = if (subType == null) rawRecent else rawRecent.filter { subType.matches(it.name) }
      val hidden = engine.recentHiddenCount(r.filter, d.view.dates)
      // The grouped "recent documents, then photos" list is the start screen; a chosen sort or date, or a date typed alone, is one list.
      val grouped = d.sort == SortOrder.NEWEST && d.date == null && subType == null
      val feed = withContext(feedDispatcher) {
        if (grouped) buildRecentFeed(recent, listMode = listMode) else buildSortedFeed(recent, listMode = listMode)
      } // thousands of items: not on the UI thread
      home = HomeSnapshot(r.filter, subType, activeViewMode, d.sort, d.date, r.nonce, feed, hidden, recent.any { f -> f.sensitive })
      _state.update {
        it.copy(
          sort = d.sort,
          date = d.date,
          selected = it.selected.keepIn(feed),
          mode = SearchMode.RECENT,
          feed = sameOrNew(it.feed, feed, quiet),
          quietRefresh = quiet,
          loaded = true,
          searching = false,
          nothingFound = false,
          indexIncomplete = false,
          resultsQuery = "",
          hiddenCount = hidden,
          showsSensitive = recent.any { f -> f.sensitive },
          revealedForNow = engine.sensitiveRevealed.value && !engine.settings.value.showSensitive,
        )
      }
      return
    }
    _state.update { it.copy(searching = true, date = d.date) }
    val allowApps = r.filter == KindFilter.ALL && subType == null && d.date == null && appSearch !== AppSearchService.NONE
    val lexicalApps = if (allowApps) {
      withContext(feedDispatcher) { appSearch.searchLexicalMixed(q, AppSearchService.MIXED_APP_LIMIT) }
    } else {
      emptyList()
    }
    val lexicalPackages = lexicalApps.mapTo(HashSet()) { it.packageName }
    // Word matches arrive at once, meaning matches when the model is free (it may be busy indexing): show each step.
    var phraseWasContent = false
    engine.searchProgressive(q, r.filter, limit = SEARCH_LIMIT, meaningDelayMs = if (r.immediate) 0L else DEBOUNCE_MS, view = d.view).collect { results ->
      if (quiet && !results.complete) return@collect
      // A date read from the words that leaves nothing: unless the phrase is part of what the person is looking for (it is written in
      // a file that also matches the rest of the query), in which case it is searched as ordinary words instead.
      val phrase = d.date?.phrase
      if (results.complete && results.hits.isEmpty() && phrase != null && !phraseWasContent && phraseIsContent(r, phrase)) {
        phraseWasContent = true
        return@collect
      }
      val (filteredHits, filteredStrong) = applySubType(results.hits, results.strongCount)
      val semanticApps = if (
        allowApps &&
        results.complete &&
        lexicalApps.size < AppSearchService.MIXED_APP_LIMIT &&
        q.length >= SemanticAppIndex.MIN_QUERY_CHARS &&
        appSearch.semanticReady
      ) {
        withContext(feedDispatcher) {
          appSearch.searchSemanticMixed(
            query = q,
            limit = AppSearchService.MIXED_APP_LIMIT - lexicalApps.size,
            excludePackageNames = lexicalPackages,
          )
        }
      } else {
        emptyList()
      }
      val hasAnyMatch = filteredHits.isNotEmpty() || lexicalApps.isNotEmpty() || semanticApps.isNotEmpty()
      // A half-typed word that matches nothing keeps the last list for a moment instead of flashing "nothing found" between
      // keystrokes; the next keystroke cancels this wait. A finished search shows its answer exactly as before.
      if (!r.immediate && results.complete && !hasAnyMatch) delay(DEBOUNCE_MS)
      lastResults = results
      lastLexicalApps = lexicalApps
      lastSemanticApps = semanticApps
      val prioritize = shouldPrioritizeImagesAndDocuments(q, r.filter)
      val fileFeed = buildResultFeed(
        filteredHits,
        filteredStrong,
        weakExpanded,
        sorted = d.sort != SortOrder.BEST,
        listMode = listMode,
        prioritizeImagesAndDocs = prioritize,
      )
      val feed = if (allowApps) {
        blendMainFeedWithApps(lexicalApps, semanticApps, filteredHits, fileFeed, q)
      } else {
        fileFeed
      }
      // An answer whose list equals the one already drawn composes nothing new, so the screen's draw hook (keyed on the feed) never
      // fires for it and its mark would wait for the next, different list. The pixels are right already: close the mark now.
      // (With a draw still pending for that same list, pendingMark is not null and that draw closes this mark instead.)
      val alreadyDrawn = pendingMark == null && feed.isNotEmpty() && _state.value.feed == feed
      markResults(results)
      _state.update {
        it.copy(
          mode = SearchMode.RESULTS,
          sort = d.sort,
          feed = sameOrNew(it.feed, feed, quiet),
          quietRefresh = quiet,
          selected = it.selected.keepIn(feed),
          searching = !results.complete,
          nothingFound = results.complete && !hasAnyMatch,
          indexIncomplete = results.indexIncomplete,
          resultsQuery = q,
          hiddenCount = results.hiddenCount,
          showsSensitive = filteredHits.any { h -> h.file.sensitive },
          revealedForNow = engine.sensitiveRevealed.value && !engine.settings.value.showSensitive,
        )
      }
      if (alreadyDrawn) feedDrawn()
      if (results.complete && !engine.meaningReady.value && q.length >= 3 && results.hits.all { it.reason == MatchReason.WORDS }) {
        wordsOnlyRequest.value = r
      }
    }
    if (phraseWasContent) load(r) // the phrase is in `ignored` now: the same query, without the date chip
  }

  /** Asks the query again with [phrase] read as words. If that proves the phrase was content, it stays in [ignored] and this returns true. */
  private suspend fun phraseIsContent(r: Request, phrase: String): Boolean {
    // Dismissing "from september" lets the scan go on to the shorter "september" inside it: dismiss every reading of the same words.
    val added = ArrayList<String>()
    if (ignored.add(phrase)) added += phrase
    while (true) {
      val inner = DateParser.parse(r.query, now(), weekStart(), ignored).date?.phrase ?: break
      if (inner !in phrase) break
      ignored += inner; added += inner
    }
    var proven = false
    try {
      val d = derive(r.query)
      // Only files that matched on words can show the phrase is written in them; a meaning-only hit proves nothing.
      val matched = engine.search(d.text, r.filter, view = d.view).hits.filter { it.reason != MatchReason.MEANING }.map { it.file }
      proven = matched.isNotEmpty() && engine.anyMentions(phrase, matched)
    } finally {
      if (!proven) ignored.removeAll(added.toSet()) // also when a keystroke cancels the probe: the date applies until it is proven wrong
    }
    return proven
  }

  /** Ticks for files that are still in the list: a reload (indexing moved on, a file was marked) must not keep a tick on a file that left. */
  private fun Set<Long>.keepIn(feed: List<FeedItem>): Set<Long> =
    if (isEmpty()) this else feed.shownFiles().mapTo(HashSet()) { it.id }.let { shown -> filterTo(HashSet()) { it in shown } }

  private companion object {
    /** How long typing must pause before the meaning step (the query embed) starts. Words do not wait. */
    const val DEBOUNCE_MS = 250L
    const val FOCUS_HOLD_MS = 30_000L
    /** How long [senseClock] is reused across consecutive keystrokes when the index nonce has not moved. */
    const val CLOCK_SENSE_TTL_MS = 60_000L
    const val PERF = "FindrPerf"

    /** The home grid is the recent library, not one screenful of it: scrolling to the end must not hit a wall at 60. */
    const val RECENT_LIMIT = 5000

    /** Search results scroll lazily across all matching files instead of truncating at a small fixed page. */
    const val SEARCH_LIMIT = 500

    /** How many files "Find similar" lists, at most. */
    const val SIMILAR_LIMIT = 60
    /** Fewer similar pictures than this while the index is unfinished: the list is thin, and the "still learning" note is shown. */
    const val SIMILAR_THIN = 10
  }
}
