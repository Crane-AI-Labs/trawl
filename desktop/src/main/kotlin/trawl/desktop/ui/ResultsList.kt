package trawl.desktop.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.craneai.findr.ui.theme.LocalSunlight
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import trawl.desktop.AppController
import trawl.desktop.t
import trawl.desktop.ui.search.MoreRow
import trawl.desktop.ui.search.PeekHeading

/**
 * The results, one lazy column of compact rows and photo-grid rows. The column is a single keyboard stop (Tab reaches it once; the arrow keys
 * move a selection inside it), so a long list never traps Tab. Keyboard navigation scrolls the selection into view, while mouse scrolling,
 * clicking/opening files, infinite-scroll page appends, and background refreshes never jump the viewport back to the top.
 */
@Composable
fun ResultsList(
  c: AppController,
  built: BuiltResults,
  ui: MainUi,
  state: LazyListState,
  modifier: Modifier = Modifier,
  hasMore: Boolean = false,
  onLoadMore: () -> Unit = {},
) {
  val tk = LocalSunlight.current
  val scope = trawl.desktop.rememberSafeCoroutineScope("results-list")
  val latestBuilt by rememberUpdatedState(built)
  val latestOnLoadMore by rememberUpdatedState(onLoadMore)
  // Infinite keyset pagination trigger: auto-load next 120-row page ~2 screens before reaching the bottom.
  // Uses O(1) built.hasMoreRow and stays mounted across page appends without tearing down/restarting the collector.
  val hasUnexpandedShelf = built.hasMoreRow
  LaunchedEffect(state, hasMore, hasUnexpandedShelf) {
    if (!hasMore || hasUnexpandedShelf) return@LaunchedEffect
    snapshotFlow {
      val info = state.layoutInfo
      val total = info.totalItemsCount
      val scrolled = state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0
      val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
      val nearBottom = scrolled && total > 0 && lastVisible >= total - 20
      if (nearBottom) total else -1
    }.distinctUntilChanged().collect { triggerTotal ->
      if (triggerTotal > 0) latestOnLoadMore()
    }
  }
  // Scroll the selected item into view ONLY when the user explicitly navigates via keyboard / Quick Look stepping
  // (never when `built` grows from infinite-scroll pagination or background refreshes, which would yank scrolled users back to index 0!).
  LaunchedEffect(ui.scrollToSelectionSignal) {
    if (ui.scrollToSelectionSignal == 0) return@LaunchedEffect
    val id = ui.selected ?: return@LaunchedEffect
    val index = latestBuilt.entryIndexOf(id)
    if (index < 0) return@LaunchedEffect
    val info = state.layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == index }
    val top = info.viewportStartOffset
    val bottom = info.viewportEndOffset
    when {
      item == null -> state.scrollToItem(index, scrollOffset = -((bottom - top) / 3))
      item.offset < top + 4 -> state.scrollBy((item.offset - top - 8).toFloat())
      item.offset + item.size > bottom - 4 -> state.scrollBy((item.offset + item.size - bottom + 8).toFloat())
    }
  }
  Box(modifier) {
    Box(
      Modifier.fillMaxSize().focusRequester(ui.listFocus).onFocusChanged { ui.listFocused = it.isFocused }.focusable()
        .semantics { contentDescription = t("results_list_label") },
    ) {
      LazyColumn(state = state, contentPadding = PaddingValues(top = 2.dp, bottom = 16.dp, end = 12.dp), modifier = Modifier.fillMaxSize()) {
        items(built.entries, key = { it.key }, contentType = { it::class }) { entry ->
          when (entry) {
            is Entry.Header -> GroupHeader(entry.group, entry.count, entry.mix)
            is Entry.App -> AppRow(entry.app, c, ui, ui.isPicked(entry.app.syntheticId), ui.listFocused)
            is Entry.Doc -> DocRow(entry.row, c, ui, ui.isPicked(entry.row.file.id), ui.listFocused)
            is Entry.Tiles -> TileRow(entry.rows, built.cols, c, ui, ui.listFocused)
            is Entry.Weak -> WeakToggle(entry.count, entry.expanded) { ui.showWeak = !ui.showWeak }
            // ---- SEARCH PACKAGE (A) ----
            is Entry.Peek -> PeekHeading(entry.count, entry.more) {
              val at = built.entries.indexOfFirst { it is Entry.Header && it.group == Group.PHOTOS }
              if (at >= 0) scope.launch { state.animateScrollToItem(at) }
            }
            is Entry.More -> MoreRow(entry.group, entry.hidden, entry.mix) { ui.recentAll = true }
          }
        }
      }
    }
    VerticalScrollbar(
      rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
      style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.45f), hoverColor = tk.ink2),
    )
  }
}
