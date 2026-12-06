package trawl.desktop.shell

import com.craneai.findr.core.CalcResult
import com.craneai.findr.core.InlineCalculator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import trawl.desktop.t

/** The keys the quick panel understands, already separated from any UI toolkit so the rules can be tested without a window. */
enum class QuickKey {
  UP, DOWN, FIRST, LAST, OPEN,
  /** Shift+Enter: jump straight to the highlighted/top file directly. */
  OPEN_TOP,
  /** Cmd+Enter (Mac) / Ctrl+Enter (Win/Linux): explicit opt-in handoff to the full Trawl Main Window. */
  OPEN_FULL_SEARCH,
  /** Cmd+R (Mac) / Ctrl+R (Win/Linux): reveal the selected file or app in Finder / Explorer / file manager. */
  SHOW_IN_FOLDER,
  /** Esc: closes the system Quick Look preview if it is up, else closes the panel immediately and stops playback. */
  CLOSE,
  /** Tab or Cmd/Ctrl+P or Cmd/Ctrl+Y (or Space when split preview is closed): toggle the live inline preview pane. */
  TOGGLE_PREVIEW,
  /** Space (on macOS with split preview open) or Cmd/Ctrl+Shift+Y: native macOS Quick Look of the selected result. */
  FULL_PREVIEW,
  /** Cmd/Ctrl+C on a highlighted row (or Recent): copy the selected file to the clipboard. */
  COPY,
  /** Cmd/Ctrl+Shift+C: copy the selected file's absolute path to the clipboard. */
  COPY_PATH,
  /** Cmd/Ctrl+Shift+T: copy the selected file's matched text / OCR passage to the clipboard. */
  COPY_TEXT,
}

/**
 * The quick panel's whole behaviour: the query, the results, which row is selected, and what each key does. The panel window only draws
 * it and forwards keys. Search is [QuickSearchApi]'s; Stage-1 word matches answer after a short 40 ms pause (0 ms when blank), while
 * Stage-2 meaning embeds are held back by [ControllerQuickSearch] so rapid typing stays snappy and cool.
 *
 * Quick Widget v2 contract:
 * - Row 0 is ALWAYS visibly selected by default when matched hits exist, so pressing `Enter` ALWAYS opens the #1 hit directly
 *   (never hijacking open the full Main Window).
 * - `Cmd+Enter` / `Ctrl+Enter` (and the explicit bottom-left "Open all in Trawl" button) is the opt-in handoff to the full window.
 * - Live inline split preview defaults ON (`previewing = true`) so active results appear in a calm `880 × 528 dp` split frame with zero jump.
 */
class QuickPanelState(
  private val api: QuickSearchApi,
  scope: CoroutineScope,
  private val onClose: () -> Unit,
  private val debounceMs: Long = 40,
  /**
   * Explicit opt-in hand-off to the full Trawl search window via `Cmd+Enter` / `Ctrl+Enter` or clicking "Open all in Trawl".
   */
  private val onOpenFullSearch: ((String) -> Unit)? = null,
) {
  /** Guards coupled transitions across query, hits, selected, answered, userSelectedRow, previewing, and searchElapsedMs. */
  private val stateLock = Any()

  private val _query = MutableStateFlow("")
  val query: StateFlow<String> = _query.asStateFlow()

  private val _hits = MutableStateFlow<List<QuickHit>>(emptyList())
  val hits: StateFlow<List<QuickHit>> = _hits.asStateFlow()

  /** Synchronous offline inline calculation / unit conversion for the current query (null when locked or non-math). */
  private val _calc = MutableStateFlow<CalcResult?>(null)
  val calc: StateFlow<CalcResult?> = _calc.asStateFlow()

  /** Monotonic tick bumped when the calculator result is copied so the Preview button briefly morphs to "✓ Copied". */
  private val _calcCopiedTick = MutableStateFlow(0)
  val calcCopiedTick: StateFlow<Int> = _calcCopiedTick.asStateFlow()

  private val _selected = MutableStateFlow(0)
  val selected: StateFlow<Int> = _selected.asStateFlow()

  /** True once the person explicitly moved the selection (arrows, Home, End, click) for the current query; reset on query change and reset. */
  private val _userSelectedRow = MutableStateFlow(false)
  val userSelectedRow: StateFlow<Boolean> = _userSelectedRow.asStateFlow()

  /** True when the panel supports opt-in hand-off (`Cmd+Enter` / "Open all in Trawl") to the full Trawl window. */
  val hasFullSearchHandoff: Boolean get() = onOpenFullSearch != null

  /** The query the current [hits] answer, or null before the first answer. Lets the panel tell "nothing matches" from "still looking". */
  private val _answered = MutableStateFlow<String?>(null)
  val answered: StateFlow<String?> = _answered.asStateFlow()

  /** Elapsed milliseconds for the most recent non-blank search answer (null on blank query or before first answer). */
  private val _searchElapsedMs = MutableStateFlow<Long?>(null)
  val searchElapsedMs: StateFlow<Long?> = _searchElapsedMs.asStateFlow()

  /** True while Stage-1 fast word hits have landed and Stage-2 deeper meaning refinement is still running in the background. */
  private val _refining = MutableStateFlow(false)
  val refining: StateFlow<Boolean> = _refining.asStateFlow()

  /** The app lock is on: the panel shows only a locked state, and re-asks the moment it is unlocked. */
  val locked: StateFlow<Boolean> get() = api.locked

  /** Whether State 2 (results + live preview) is expanded. False on blank summon so State 1 (`680 × 58 dp`) pill activates even when recent files exist. */
  private val _expanded = MutableStateFlow(false)
  val expanded: StateFlow<Boolean> = _expanded.asStateFlow()

  /** True when the panel should show the sleek State 1 (`680 × 58 dp`) compact summon pill. */
  val isCompactNow: Boolean
    get() = synchronized(stateLock) { isCompactLocked() }

  private fun isCompactLocked(): Boolean = isCompact(_query.value, api.locked.value, _expanded.value)

  private fun hasCalcLocked(): Boolean = !api.locked.value && _calc.value != null

  private fun isCalcSelectedLocked(): Boolean = hasCalcLocked() && _selected.value == 0

  private fun totalRowsLocked(): Int = (if (hasCalcLocked()) 1 else 0) + _hits.value.size

  /** True when the top Calculator row is currently active and selected (index 0 while unlocked). */
  val isCalcSelectedNow: Boolean
    get() = synchronized(stateLock) { isCalcSelectedLocked() }

  /** Explicitly expands from the State 1 compact summon pill into State 2 (Recent / results + live preview). */
  fun expand() {
    synchronized(stateLock) { _expanded.value = true }
  }

  /** Whether the optional side-by-side preview pane is open (defaults OFF so the 720 dp full-width list breathes; toggled via Space / Cmd+Y / Tab). */
  private val _previewing = MutableStateFlow(false)
  val previewing: StateFlow<Boolean> = _previewing.asStateFlow()

  /** Monotonic tick bumped when a file is copied from Quick Search so the status line can flash a brief confirmation. */
  private val _copiedTick = MutableStateFlow(0)
  val copiedTick: StateFlow<Int> = _copiedTick.asStateFlow()

  /** Brief status toast shown in Quick Search (e.g. Path copied, Text copied, or right-click Share/Hide for AI agents). */
  private val _toastMessage = MutableStateFlow<Pair<Int, String>?>(null)
  val toastMessage: StateFlow<Pair<Int, String>?> = _toastMessage.asStateFlow()

  fun mcpEnabled(): Boolean = api.mcpEnabled()

  fun isMcpAccessible(file: com.craneai.findr.core.IndexedFile): Boolean = api.isMcpAccessible(file)

  fun toggleMcpAccess(file: com.craneai.findr.core.IndexedFile): String? {
    val nextAllow = !api.isMcpAccessible(file)
    val msg = api.setMcpAccessible(file, nextAllow) ?: return null
    emitToast(msg)
    return msg
  }

  private fun emitToast(msg: String) {
    val nextId = (_toastMessage.value?.first ?: 0) + 1
    _toastMessage.value = nextId to msg
  }

  /** What the preview draws with (pictures, text, sound) and the system preview, if any. */
  val preview: QuickPreviewApi get() = api.preview

  /** Bumped each time the panel is shown, so the "recent files" list is read afresh. */
  private val refresh = MutableStateFlow(0)

  /**
   * Optional viewport state registered by [trawl.desktop.ui.quick.QuickPanel]: returns
   * `(userScrolledManually, firstVisibleItemIndex)` so Stage-2 updates and the first `Down` press after
   * manual trackpad/wheel scrolling anchor on what the user is actually looking at instead of teleporting to index 0.
   */
  @Volatile internal var viewportState: () -> Pair<Boolean, Int> = { false to 0 }

  init {
    scope.launch { run() }
    // Locking closes the preview at once: what it shows must not stay on screen behind the lock.
    scope.launch {
      api.locked.collect { isLocked ->
        if (isLocked) {
          synchronized(stateLock) {
            _previewing.value = false
            _calc.value = null
            _refining.value = false
          }
          stopPlayback()
          runCatching { api.preview.full.close() }
        } else {
          synchronized(stateLock) {
            _calc.value = InlineCalculator.evaluate(_query.value)
          }
        }
      }
    }
  }

  private fun stopPlayback() {
    runCatching { api.preview.player?.stop() }
  }

  @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
  private suspend fun run() {
    // A blank query (the panel just opened) is answered at once; typing waits for a pause.
    combine(_query.debounce { if (it.isBlank()) 0L else debounceMs }, refresh, api.locked) { q, _, _ -> q }.collectLatest { q ->
      val startNs = System.nanoTime()
      val expectRefinement = q.isNotBlank() && !trawl.desktop.InlineQueryFilters.parse(q).appsOnly
      var emissions = 0
      synchronized(stateLock) { if (_query.value == q) _refining.value = false }
      try {
        api.search(q).collect { rows ->
          emissions++
          val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
          synchronized(stateLock) {
            if (_query.value != q) return@synchronized
            val prevId = currentLocked()?.file?.id
            val calcOffset = if (hasCalcLocked()) 1 else 0
            val isRefinement = _answered.value == q
            val (scrolledAway, firstVis) = runCatching { viewportState() }.getOrDefault(false to 0)
            val userNavigating = isRefinement && (_userSelectedRow.value || _previewing.value || scrolledAway) && _hits.value.isNotEmpty()
            val anchorIdx = if (_userSelectedRow.value || _previewing.value) _selected.value else firstVis
            val (nextHits, nextSel) = if (userNavigating) {
              if (calcOffset == 1 && _selected.value == 0) {
                rows to 0
              } else {
                val hitAnchor = (anchorIdx - calcOffset).coerceAtLeast(0)
                val (merged, mergedHitSel) = mergeAnchoredRefinement(_hits.value, rows, hitAnchor)
                merged to (mergedHitSel + calcOffset)
              }
            } else {
              rows to 0
            }
            _hits.value = nextHits
            _selected.value = nextSel
            _answered.value = q
            _searchElapsedMs.value = if (q.isBlank()) null else elapsedMs
            _refining.value = expectRefinement && emissions == 1
            val nextId = currentLocked()?.file?.id
            if (nextHits.isEmpty() || nextId != prevId) stopPlayback()
          }
        }
      } finally {
        synchronized(stateLock) {
          if (_query.value == q) _refining.value = false
        }
      }
    }
  }

  fun setQuery(q: String) {
    val changed = synchronized(stateLock) {
      if (_query.value == q) return
      _userSelectedRow.value = false
      _selected.value = 0
      _query.value = q
      _calc.value = if (api.locked.value) null else InlineCalculator.evaluate(q)
      _refining.value = false
      if (q.isNotBlank()) _expanded.value = true
      if (q.isBlank()) _searchElapsedMs.value = null
      true
    }
    if (changed) stopPlayback()
  }

  /**
   * Toggles one of the inline quick filter chips (`"all"`, `"ext:pdf"`, `"type:photo"`, `"type:audio"`, `"last 7 days"`)
   * inside the live query text while preserving the person's search words.
   */
  fun toggleInlineFilter(token: String) {
    val cur = _query.value
    val next = applyInlineFilterToken(cur, token)
    if (next != cur) setQuery(next)
  }

  /** The panel was shown again: start from the sleek State 1 compact summon pill, preview off, and fresh recent files. */
  fun reset() {
    stopPlayback()
    synchronized(stateLock) {
      _answered.value = null
      _hits.value = emptyList()
      _calc.value = null
      _calcCopiedTick.value = 0
      _selected.value = 0
      _userSelectedRow.value = false
      _query.value = ""
      _searchElapsedMs.value = null
      _refining.value = false
      _expanded.value = false
      _previewing.value = false
    }
    refresh.value += 1
  }

  /** Toggles the optional side-by-side preview pane on or off. Nothing opens while locked, compact (no visible rows), or with no result. */
  fun togglePreview() {
    val closed = synchronized(stateLock) {
      if (isCompactLocked()) return@synchronized false
      if (_previewing.value) { _previewing.value = false; return@synchronized true }
      if (api.locked.value || (currentLocked() == null && !hasCalcLocked())) return@synchronized false
      _userSelectedRow.value = true
      _previewing.value = true
      false
    }
    if (closed) stopPlayback()
  }

  fun closePreview() {
    synchronized(stateLock) { _previewing.value = false }
    stopPlayback()
  }

  /**
   * The system's own preview (macOS Quick Look) of the selected result, stepping through the other results with the arrow keys. [hides] says
   * which files the privacy blur is covering: those are never handed to the system preview (it would show them sharp), and when the selected
   * one is hidden nothing opens. Returns whether something was shown.
   */
  fun fullPreview(hides: (com.craneai.findr.core.IndexedFile) -> Boolean = { false }): Boolean {
    if (api.locked.value) return false
    val full = api.preview.full
    if (!full.available) return false
    val snapshot = synchronized(stateLock) {
      if (isCompactLocked()) return false
      val now = currentLocked() ?: return false
      now to _hits.value
    }
    val (now, allHits) = snapshot
    if (now.isApp || hides(now.file)) return false
    stopPlayback()
    val shown = allHits.filter { !it.isApp && !hides(it.file) }
    val at = shown.indexOfFirst { it.file.id == now.file.id }
    return full.show(shown.map { api.preview.fileOf(it.file) }, at.coerceAtLeast(0))
  }

  /** The panel is going away: whatever preview or media playback is active stops immediately. */
  fun dismissPreviews() {
    synchronized(stateLock) { _previewing.value = false }
    stopPlayback()
    runCatching { api.preview.full.close() }
  }

  private fun currentLocked(): QuickHit? {
    if (isCalcSelectedLocked()) return null
    val hitIdx = _selected.value - (if (hasCalcLocked()) 1 else 0)
    return _hits.value.getOrNull(hitIdx)
  }

  val current: QuickHit? get() = synchronized(stateLock) { currentLocked() }

  /** Copies the active inline calculator result (`calc.copyValue`) cleanly to the system clipboard without opening any file. */
  fun copyCalc(): Boolean {
    if (api.locked.value) return false
    val c = synchronized(stateLock) {
      if (isCompactLocked()) return false
      _calc.value ?: return false
    }
    val ok = api.copyText(c.copyValue)
    if (ok) {
      _calcCopiedTick.value += 1
      emitToast(t("quick_calc_copied"))
    }
    return ok
  }

  /** True when the rows currently on screen answer the text currently in the box (prevents opening a stale row mid-debounce). */
  private fun hitsMatchQueryLocked(): Boolean {
    val q = _query.value.trim()
    val ans = _answered.value?.trim() ?: return false
    return ans == q
  }

  fun select(i: Int) {
    val moved = synchronized(stateLock) {
      val total = totalRowsLocked()
      if (total > 0) {
        val next = i.coerceIn(0, total - 1)
        val diff = next != _selected.value
        _expanded.value = true
        _selected.value = next
        _userSelectedRow.value = true
        diff
      } else false
    }
    if (moved) stopPlayback()
  }

  private fun dispatchOpen(hit: QuickHit) {
    stopPlayback()
    val app = hit.app
    if (app != null) api.openApp(app) else api.open(hit.file)
    onClose()
  }

  fun openAt(i: Int) {
    if (api.locked.value) return
    val isCalcClick = synchronized(stateLock) {
      val total = totalRowsLocked()
      if (total == 0) return
      val clamped = i.coerceIn(0, total - 1)
      _selected.value = clamped
      _userSelectedRow.value = true
      hasCalcLocked() && clamped == 0
    }
    if (isCalcClick) {
      copyCalc()
      return
    }
    val h = synchronized(stateLock) {
      if (!hitsMatchQueryLocked()) return
      currentLocked() ?: return
    }
    dispatchOpen(h)
  }

  /**
   * Enter:
   * - In State 1 compact pill: safely expands into Recent with row 0 highlighted (never opens an invisible file).
   * - When the top Calculator card is active (`calc != null && selected == 0`): copies `calc.copyValue` immediately.
   * - When the top hit is an installed app (`willQuickLaunchTopApp`): launches the app immediately.
   * - When typing a query without arrowing down (`!_userSelectedRow && !_previewing`) and [onOpenFullSearch] is wired:
   *   opens the full Trawl Main Window with that query!
   * - Once a row is selected via `Down` / click / preview (or on expanded Recent): opens that file directly (never stale mid-debounce).
   */
  fun open() {
    if (api.locked.value) return
    var fullQuery: String? = null
    var copyCalcNow = false
    var hit: QuickHit? = null
    synchronized(stateLock) {
      if (isCompactLocked()) {
        if (totalRowsLocked() > 0) {
          _expanded.value = true
          _selected.value = 0
          _userSelectedRow.value = true
        }
        return
      }
      if (isCalcSelectedLocked()) {
        copyCalcNow = true
      } else {
        val q = _query.value.trim()
        val matched = hitsMatchQueryLocked()
        val top = if (matched) currentLocked() else null
        val isAppQuickLaunch = willQuickLaunchTopApp(q, _answered.value, _hits.value, _userSelectedRow.value)
        val appsOnlyQuery = trawl.desktop.InlineQueryFilters.parse(q).appsOnly
        if (isAppQuickLaunch && top != null) {
          _previewing.value = false
          hit = top
        } else if (q.isNotEmpty() && !_userSelectedRow.value && !_previewing.value && onOpenFullSearch != null && !appsOnlyQuery) {
          _previewing.value = false
          fullQuery = q
        } else if (matched && top != null) {
          _previewing.value = false
          hit = top
        }
      }
    }
    if (copyCalcNow) {
      copyCalc()
      return
    }
    fullQuery?.let { q ->
      stopPlayback()
      runCatching { api.preview.full.close() }
      onOpenFullSearch?.invoke(q)
      return
    }
    hit?.let { dispatchOpen(it) }
  }

  /** Shift+Enter: open the highlighted/top file or app directly (or copy Calculator answer), guarding against stale rows mid-debounce. */
  fun openTop() = openSelected()

  /** Explicit opt-in handoff (`Cmd+Enter` / `Ctrl+Enter` or "Open all in Trawl"): opens the full Trawl Main Window with the current query. */
  fun openFullSearch() {
    if (api.locked.value) return
    val handoff = onOpenFullSearch ?: return
    val q = synchronized(stateLock) { _query.value.trim() }
    stopPlayback()
    runCatching { api.preview.full.close() }
    handoff(q)
  }

  private fun openSelected() {
    if (api.locked.value) return
    val copyCalcNow = synchronized(stateLock) {
      if (isCompactLocked()) {
        // Never blindly open an invisible file from the State 1 compact summon pill: expand into Recent cleanly instead.
        if (totalRowsLocked() > 0) {
          _expanded.value = true
          _selected.value = 0
          _userSelectedRow.value = true
        }
        return
      }
      isCalcSelectedLocked()
    }
    if (copyCalcNow) {
      copyCalc()
      return
    }
    val h = synchronized(stateLock) {
      if (!hitsMatchQueryLocked()) return
      currentLocked() ?: return
    }
    dispatchOpen(h)
  }

  fun showInFolder() {
    if (api.locked.value) return
    val h = synchronized(stateLock) {
      if (isCompactLocked() || !hitsMatchQueryLocked()) return
      currentLocked() ?: return
    }
    stopPlayback()
    val app = h.app
    if (app != null) api.revealApp(app) else api.showInFolder(h.file)
    onClose()
  }

  /** Copies the currently selected file (or calculator result) to the system clipboard without closing Quick Search. */
  fun copy(hides: (com.craneai.findr.core.IndexedFile) -> Boolean = { false }) {
    if (api.locked.value) return
    val copyCalcNow = synchronized(stateLock) {
      if (isCompactLocked()) return
      isCalcSelectedLocked()
    }
    if (copyCalcNow) {
      copyCalc()
      return
    }
    val h = synchronized(stateLock) {
      if (!hitsMatchQueryLocked()) return
      currentLocked() ?: return
    }
    if (h.isApp || hides(h.file)) return
    api.copy(h.file)
    _copiedTick.value += 1
  }

  /** Copies the absolute path of the selected file/app to the clipboard (`Cmd+Shift+C` / `Ctrl+Shift+C`). Blocked when compact or hidden. */
  fun copyPath(hides: (com.craneai.findr.core.IndexedFile) -> Boolean = { false }): Boolean {
    if (api.locked.value) return false
    val h = synchronized(stateLock) {
      if (isCompactLocked() || !hitsMatchQueryLocked()) return false
      currentLocked() ?: return false
    }
    if (!h.isApp && hides(h.file)) return false
    val path = h.app?.path ?: api.preview.fileOf(h.file).path
    if (path.isBlank()) return false
    val ok = api.copyText(path)
    if (ok) emitToast(t("quick_copied_path"))
    return ok
  }

  /** Copies the matched passage / OCR text of the selected file (`Cmd+Shift+T` / `Ctrl+Shift+T`). Blocked when compact, hidden, or app. */
  fun copyText(explicitText: String? = null, hides: (com.craneai.findr.core.IndexedFile) -> Boolean = { false }): Boolean {
    if (api.locked.value) return false
    val h = synchronized(stateLock) {
      if (isCompactLocked() || !hitsMatchQueryLocked()) return false
      currentLocked() ?: return false
    }
    if (h.isApp || hides(h.file)) return false
    val raw = explicitText ?: h.snippet?.replace("«", "")?.replace("»", "")
    val clean = raw?.trim()?.takeIf { it.isNotBlank() } ?: return false
    val ok = api.copyText(clean)
    if (ok) emitToast(t("quick_copied_text"))
    return ok
  }

  /** Returns true when the key was used (so the text field must not also act on it). */
  fun onKey(k: QuickKey): Boolean {
    when (k) {
      QuickKey.DOWN -> {
        val moved = synchronized(stateLock) {
          val n = totalRowsLocked()
          if (n > 0) {
            if (isCompact(_query.value, api.locked.value, _expanded.value)) {
              // Pressing Down from the State 1 compact summon pill expands into Recent with row 0 highlighted.
              _expanded.value = true
              _selected.value = 0
              _userSelectedRow.value = true
              return@synchronized false
            }
            val before = _selected.value
            val topAppHighlighted = willQuickLaunchTopApp(_query.value, _answered.value, _hits.value, _userSelectedRow.value)
            val topAlreadyHighlighted = hasCalcLocked() || _userSelectedRow.value || _previewing.value || topAppHighlighted || onOpenFullSearch == null
            if (!topAlreadyHighlighted) {
              // Row 0 was not highlighted yet (typing with Enter = Search all in Trawl): 1st Down highlights row 0 (or firstVis).
              val (scrolledAway, firstVis) = runCatching { viewportState() }.getOrDefault(false to 0)
              _selected.value = if (scrolledAway && firstVis > 0) firstVis.coerceIn(0, n - 1) else 0
              _userSelectedRow.value = true
            } else {
              val (scrolledAway, firstVis) = runCatching { viewportState() }.getOrDefault(false to 0)
              if (!_userSelectedRow.value && scrolledAway && firstVis > 0) {
                _selected.value = firstVis.coerceIn(0, n - 1)
              } else {
                _selected.value = (_selected.value + 1).coerceAtMost(n - 1)
              }
              _userSelectedRow.value = true
            }
            _selected.value != before
          } else false
        }
        if (moved) stopPlayback()
      }
      QuickKey.UP -> {
        val moved = synchronized(stateLock) {
          val n = totalRowsLocked()
          if (n > 0) {
            val before = _selected.value
            if (onOpenFullSearch != null && _userSelectedRow.value && _selected.value == 0 && !_previewing.value && !hasCalcLocked() && _query.value.isNotBlank()) {
              _userSelectedRow.value = false
            } else {
              _selected.value = (_selected.value - 1).coerceAtLeast(0)
              _userSelectedRow.value = true
            }
            _selected.value != before
          } else false
        }
        if (moved) stopPlayback()
      }
      QuickKey.FIRST -> {
        val moved = synchronized(stateLock) {
          if (totalRowsLocked() > 0) { _expanded.value = true; val diff = _selected.value != 0; _selected.value = 0; _userSelectedRow.value = true; diff } else false
        }
        if (moved) stopPlayback()
      }
      QuickKey.LAST -> {
        val moved = synchronized(stateLock) {
          val n = totalRowsLocked()
          if (n > 0) { _expanded.value = true; val diff = _selected.value != n - 1; _selected.value = n - 1; _userSelectedRow.value = true; diff } else false
        }
        if (moved) stopPlayback()
      }
      QuickKey.OPEN -> open()
      QuickKey.OPEN_TOP -> openTop()
      QuickKey.OPEN_FULL_SEARCH -> openFullSearch()
      QuickKey.SHOW_IN_FOLDER -> showInFolder()
      QuickKey.CLOSE -> {
        stopPlayback()
        when {
          api.preview.full.open.value -> api.preview.full.close()
          synchronized(stateLock) { if (_previewing.value) { _previewing.value = false; true } else false } -> {}
          else -> onClose()
        }
      }
      QuickKey.TOGGLE_PREVIEW -> togglePreview()
      QuickKey.FULL_PREVIEW -> fullPreview()
      QuickKey.COPY -> copy()
      QuickKey.COPY_PATH -> copyPath()
      QuickKey.COPY_TEXT -> copyText()
    }
    return true
  }

  companion object {
    /**
     * Single source of truth shared by [ShellWindows] and [QuickPanel]:
     * State 1 compact summon pill (`680 × 58 dp`) is active whenever the query is blank, the app is unlocked,
     * and the user has not yet expanded into Recent (`Down` / typing / filter chip) — even when recent files exist!
     */
    fun isCompact(query: String, locked: Boolean, expanded: Boolean): Boolean =
      query.isBlank() && !locked && !expanded

    private val KIND_FILTER_TOKENS = setOf("ext:pdf", "type:photo", "type:audio")
    private val LAST_7D_REGEX = Regex("(?i)\\blast\\s+7\\s+days\\b")
    private val MULTI_SPACE = Regex("\\s+")

    /** Pure helper to toggle an inline quick filter chip inside [query] while preserving all other search terms. */
    internal fun applyInlineFilterToken(query: String, token: String): String {
      val trimmed = query.trim()
      if (token.equals("all", ignoreCase = true)) {
        val stripped = LAST_7D_REGEX.replace(trimmed, " ")
          .split(MULTI_SPACE)
          .filter { it.isNotBlank() && it.lowercase() !in KIND_FILTER_TOKENS }
          .joinToString(" ")
        return stripped
      }
      if (token.equals("last 7 days", ignoreCase = true)) {
        return if (LAST_7D_REGEX.containsMatchIn(trimmed)) {
          LAST_7D_REGEX.replace(trimmed, " ").replace(MULTI_SPACE, " ").trim()
        } else {
          if (trimmed.isEmpty()) "last 7 days" else "$trimmed last 7 days"
        }
      }
      val lower = token.lowercase()
      val words = if (trimmed.isEmpty()) emptyList() else trimmed.split(MULTI_SPACE)
      val hadExact = words.any { it.equals(lower, ignoreCase = true) }
      val cleaned = words.filter { it.lowercase() !in KIND_FILTER_TOKENS }
      val result = if (hadExact) cleaned else cleaned + lower
      return result.joinToString(" ").trim()
    }

    /** True when the quick filter token (e.g. `"ext:pdf"`, `"type:photo"`, `"type:audio"`, `"last 7 days"`) is active in [query]. */
    internal fun hasInlineFilterToken(query: String, token: String): Boolean {
      val trimmed = query.trim()
      if (token.equals("all", ignoreCase = true)) {
        return !LAST_7D_REGEX.containsMatchIn(trimmed) &&
          trimmed.split(MULTI_SPACE).none { it.lowercase() in KIND_FILTER_TOKENS }
      }
      if (token.equals("last 7 days", ignoreCase = true)) {
        return LAST_7D_REGEX.containsMatchIn(trimmed)
      }
      return trimmed.split(MULTI_SPACE).any { it.equals(token, ignoreCase = true) }
    }

    /**
     * Single source of truth: true when pressing `Enter` without prior arrow navigation will directly launch row 0 (an installed app).
     */
    internal fun willQuickLaunchTopApp(
      query: String,
      answered: String?,
      hits: List<QuickHit>,
      userSelected: Boolean,
    ): Boolean {
      if (userSelected) return false
      val q = query.trim()
      val ans = answered?.trim()
      val matched = ans != null && ans == q
      return matched && hits.firstOrNull()?.isApp == true
    }

    /**
     * Merges a Stage-2 refinement [incoming] into [current] while the user is actively navigating
     * at [selectedIndex]. Locks rows `0..selectedIndex` in place (updating snippets/metadata from [incoming] if present)
     * and appends remaining [incoming] hits below in ranked order so neither the cursor nor visible rows above it shift.
     */
    internal fun mergeAnchoredRefinement(
      current: List<QuickHit>,
      incoming: List<QuickHit>,
      selectedIndex: Int,
    ): Pair<List<QuickHit>, Int> {
      if (current.isEmpty()) return incoming to 0
      if (incoming.isEmpty()) return emptyList<QuickHit>() to 0
      val anchor = selectedIndex.coerceIn(0, current.lastIndex)
      val incomingById = HashMap<Long, QuickHit>(incoming.size * 2)
      for (h in incoming) incomingById[h.file.id] = h
      val merged = ArrayList<QuickHit>(anchor + 1 + incoming.size)
      val seen = HashSet<Long>((anchor + 1 + incoming.size) * 2)
      for (i in 0..anchor) {
        val prev = current[i]
        val updated = incomingById[prev.file.id] ?: prev
        if (seen.add(updated.file.id)) merged += updated
      }
      for (h in incoming) {
        if (seen.add(h.file.id)) merged += h
      }
      val anchoredId = current[anchor].file.id
      val nextSel = merged.indexOfFirst { it.file.id == anchoredId }.coerceAtLeast(0)
      return merged to nextSel
    }
  }
}
