package trawl.desktop.ui

import trawl.desktop.ResultRow
import trawl.desktop.apps.AppEntry

/** One block of results that arrow keys walk as a unit: a list (one column) or a photo grid (several). */
data class NavSection(val grid: Boolean, val ids: List<Long>)

/** What the results list draws, top to bottom. Each entry is one lazy-list item. */
sealed interface Entry {
  val key: String

  /** A group label ("Apps", "Documents", "Photos") with its count, shown when multiple groups are present. */
  data class Header(val group: Group, val count: Int, val mix: Mix = Mix.DOCUMENTS) : Entry { override val key get() = "h-${group.name}" }

  /** One installed desktop application row (negative synthetic ID, never stored in SQLite). */
  data class App(val app: AppEntry) : Entry { override val key get() = "app-${app.syntheticId}" }

  /** One document, PDF or other non-picture result: one compact row. */
  data class Doc(val row: ResultRow) : Entry { override val key get() = "d-${row.file.id}" }

  /** One row of the photo grid; the last row of a grid may be short. */
  data class Tiles(val rows: List<ResultRow>) : Entry { override val key get() = "t-${rows.first().file.id}" }

  /** "Show weaker matches (12)" and its collapse. */
  data class Weak(val count: Int, val expanded: Boolean) : Entry { override val key get() = "weak" }

  /** The photo peek's heading: the top few photos sit under it, among the first document rows. [more] says the rest follow under "Photos". */
  data class Peek(val count: Int, val more: Boolean) : Entry { override val key get() = "peek" }

  /** "Show 214 more documents": the Recent list shows a few document rows, then photos; the rest are one click away. */
  data class More(val group: Group, val hidden: Int, val mix: Mix = Mix.DOCUMENTS) : Entry { override val key get() = "more-${group.name}" }
}

enum class Group { APPS, DOCUMENTS, PHOTOS, VIDEOS, AUDIO }

private val MEDIA_QUERY_TOKENS = setOf(
  "video", "videos", "movie", "movies", "clip", "clips", "film", "films", "mp4", "mov", "mkv", "avi", "webm", "m4v",
  "audio", "voice", "voices", "recording", "recordings", "podcast", "podcasts", "song", "songs", "music", "call", "calls",
  "mp3", "m4a", "wav", "flac", "ogg", "aac", "opus", "amr",
)

private val QUERY_WORD_SPLIT = Regex("[^\\p{L}\\p{N}]+")

/** True when [query] explicitly asks for video or audio files/recordings, keeping media hits at the top. */
fun isMediaSpecificQuery(query: String): Boolean =
  query.isNotBlank() && query.lowercase().split(QUERY_WORD_SPLIT).any { it in MEDIA_QUERY_TOKENS }

/** Primary search kinds (Images & Documents) prioritized ahead of Videos/Audio/Other on general queries. */
fun isPrimarySearchKind(kind: com.craneai.findr.core.FileKind): Boolean =
  kind == com.craneai.findr.core.FileKind.IMAGE ||
    kind == com.craneai.findr.core.FileKind.SCREENSHOT ||
    kind == com.craneai.findr.core.FileKind.DOCUMENT ||
    kind == com.craneai.findr.core.FileKind.PDF

/** Maps each result row to its dedicated All-view section (Photos, Documents, Videos, Audio). */
fun groupOf(row: ResultRow): Group = when (row.file.kind) {
  com.craneai.findr.core.FileKind.IMAGE, com.craneai.findr.core.FileKind.SCREENSHOT -> Group.PHOTOS
  com.craneai.findr.core.FileKind.VIDEO -> Group.VIDEOS
  com.craneai.findr.core.FileKind.AUDIO -> Group.AUDIO
  else -> Group.DOCUMENTS
}

/**
 * What the non-picture group holds, so its label does not call a video a document: only documents and PDFs, only videos and recordings,
 * or both. (Pictures are always the other group. The layout and the ranking inside it are unchanged: only the words differ.)
 */
enum class Mix {
  DOCUMENTS, MEDIA, BOTH;

  companion object {
    fun of(rows: List<ResultRow>): Mix {
      val media = rows.count { it.file.kind == com.craneai.findr.core.FileKind.VIDEO || it.file.kind == com.craneai.findr.core.FileKind.AUDIO }
      return when { media == 0 -> DOCUMENTS; media == rows.size -> MEDIA; else -> BOTH }
    }
  }
}

/**
 * How the list is put together. [RESULTS] groups strong matches into documents and photos (the group with the best hit leads, with the photo
 * peek when documents lead). [SORTED] is one flat list in the order given: a chosen sort or date must not be broken up by grouping.
 * [RECENT] is the feed before anything is typed: a few documents, then the photos.
 */
enum class ListStyle { RESULTS, SORTED, RECENT }

/**
 * Immutable structural-sharing append-optimized list backed by fixed-size 128-element blocks.
 * `get(i)` and `size` are O(1); `appendAll(page)` copies only the tiny block-pointer array and tail block,
 * turning 25+ infinite-scroll page appends from O(N^2) into flat O(pageSize) with near-zero GC churn.
 */
class AppendList<T> private constructor(
  private val blocks: Array<Array<Any?>>,
  override val size: Int,
) : AbstractList<T>(), RandomAccess {
  @Suppress("UNCHECKED_CAST")
  override fun get(index: Int): T {
    if (index < 0 || index >= size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
    return blocks[index ushr SHIFT][index and MASK] as T
  }

  /** Returns a new [AppendList] with [items] appended in O(items.size) without copying prior full blocks. */
  fun appendAll(items: List<T>): AppendList<T> {
    if (items.isEmpty()) return this
    val newSize = size + items.size
    val neededBlocks = (newSize + BLOCK_SIZE - 1) ushr SHIFT
    val nextBlocks = blocks.copyOf(neededBlocks)
    var pos = size
    var blockIdx = pos ushr SHIFT
    var offset = pos and MASK
    var curBlock: Array<Any?> = if (offset == 0) {
      arrayOfNulls<Any?>(BLOCK_SIZE).also { nextBlocks[blockIdx] = it }
    } else {
      blocks[blockIdx].copyOf().also { nextBlocks[blockIdx] = it }
    }
    for (item in items) {
      if (offset == BLOCK_SIZE) {
        blockIdx++
        offset = 0
        curBlock = arrayOfNulls<Any?>(BLOCK_SIZE)
        nextBlocks[blockIdx] = curBlock
      }
      curBlock[offset++] = item
    }
    @Suppress("UNCHECKED_CAST")
    return AppendList(nextBlocks as Array<Array<Any?>>, newSize)
  }

  /** Returns a new [AppendList] with the single element at [index] replaced in O(1) (copies only one 128-slot block). */
  fun replaceAt(index: Int, value: T): AppendList<T> {
    if (index < 0 || index >= size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
    val blockIdx = index ushr SHIFT
    val offset = index and MASK
    val nextBlocks = blocks.copyOf()
    val copiedBlock = blocks[blockIdx].copyOf()
    copiedBlock[offset] = value
    nextBlocks[blockIdx] = copiedBlock
    return AppendList(nextBlocks, size)
  }

  companion object {
    private const val SHIFT = 7
    private const val BLOCK_SIZE = 1 shl SHIFT
    private const val MASK = BLOCK_SIZE - 1

    private val EMPTY_BLOCKS: Array<Array<Any?>> = emptyArray()

    fun <T> empty(): AppendList<T> = AppendList(EMPTY_BLOCKS, 0)

    fun <T> from(items: List<T>): AppendList<T> =
      if (items is AppendList<T>) items else empty<T>().appendAll(items)
  }
}

/** The results turned into list entries and arrow-key sections. Built once per (results, weak toggle, column count), so drawing and navigation agree. */
data class BuiltResults(val entries: List<Entry>, val sections: List<NavSection>, val cols: Int) {
  internal var indexTable: HashMap<Long, Int>? = null
  internal var cachedIds: AppendList<Long>? = null
  internal var cachedHasMoreRow: Boolean? = null
  internal var layoutStyle: ListStyle? = null
  internal var layoutForceList: Boolean = false
  internal var layoutRecentDocRows: Int = ResultsLayout.RECENT_DOC_ROWS
  internal var singleCategoryGroup: Group? = null
  internal var photoHeaderIndex: Int = -1
  internal var photoCount: Int = 0
  internal var hasHeaders: Boolean = false

  /** True if any [Entry.More] collapse row is present. O(1) when constructed via [ResultsLayout]. */
  val hasMoreRow: Boolean
    get() = cachedHasMoreRow ?: entries.any { it is Entry.More }

  /** Every selectable id in reading order, which is also Quick Look's order. */
  val ids: List<Long> by lazy { cachedIds ?: sections.flatMap { it.ids } }

  /** O(1) membership test for whether [id] is selectable in this layout snapshot. */
  fun containsId(id: Long): Boolean = entryIndexOf(id) >= 0

  /** The lazy-list item holding [id], or -1; O(1) via prebuilt index table when built by [ResultsLayout]. */
  fun entryIndexOf(id: Long): Int {
    val tbl = indexTable
    if (tbl != null) {
      val idx = tbl[id] ?: return -1
      if (idx !in entries.indices) return -1
      return when (val e = entries[idx]) {
        is Entry.App -> if (e.app.syntheticId == id) idx else -1
        is Entry.Doc -> if (e.row.file.id == id) idx else -1
        is Entry.Tiles -> if (e.rows.any { it.file.id == id }) idx else -1
        else -> -1
      }
    }
    return entries.indexOfFirst {
      when (it) {
        is Entry.App -> it.app.syntheticId == id
        is Entry.Doc -> it.row.file.id == id
        is Entry.Tiles -> it.rows.any { r -> r.file.id == id }
        else -> false
      }
    }
  }
}

object ResultsLayout {
  /** Document rows the photo peek waits for, and the Recent feed's document rows (the phone's own numbers). */
  const val PEEK_AFTER_ROWS = 4
  const val RECENT_DOC_ROWS = 6
  const val PEEK_MAX_CELLS = 6

  private fun finish(
    entries: AppendList<Entry>,
    sections: List<NavSection>,
    cols: Int,
    indexTable: HashMap<Long, Int>,
    ids: AppendList<Long>,
    hasMoreRow: Boolean,
    style: ListStyle,
    forceList: Boolean,
    recentDocRows: Int,
    singleCategoryGroup: Group? = null,
    photoHeaderIndex: Int = -1,
    photoCount: Int = 0,
    hasHeaders: Boolean = false,
  ): BuiltResults = BuiltResults(entries, sections, cols).also { b ->
    b.indexTable = indexTable
    b.cachedIds = ids
    b.cachedHasMoreRow = hasMoreRow
    b.layoutStyle = style
    b.layoutForceList = forceList
    b.layoutRecentDocRows = recentDocRows
    b.singleCategoryGroup = singleCategoryGroup
    b.photoHeaderIndex = photoHeaderIndex
    b.photoCount = photoCount
    b.hasHeaders = hasHeaders
  }

  private fun indexEntries(entries: List<Entry>, target: HashMap<Long, Int>, startIdx: Int = 0) {
    for (i in startIdx until entries.size) {
      when (val e = entries[i]) {
        is Entry.App -> target[e.app.syntheticId] = i
        is Entry.Doc -> target[e.row.file.id] = i
        is Entry.Tiles -> for (r in e.rows) target[r.file.id] = i
        else -> Unit
      }
    }
  }

  /** Builds a flat apps-only layout (used when the `Apps` chip or `type:app` filter is active). */
  fun buildAppsOnly(apps: List<AppEntry>, cols: Int = 1): BuiltResults {
    val c = cols.coerceAtLeast(1)
    if (apps.isEmpty()) {
      return finish(
        AppendList.empty(), emptyList(), c, HashMap(), AppendList.empty(),
        hasMoreRow = false, style = ListStyle.SORTED, forceList = true, recentDocRows = RECENT_DOC_ROWS,
      )
    }
    val unique = apps.distinctBy { it.syntheticId }
    val entries = AppendList.from<Entry>(unique.map { Entry.App(it) })
    val ids = AppendList.from(unique.map { it.syntheticId })
    val table = HashMap<Long, Int>(unique.size * 2)
    indexEntries(entries, table)
    val sections = listOf(NavSection(grid = false, ids = ids))
    return finish(
      entries, sections, c, table, ids,
      hasMoreRow = false, style = ListStyle.SORTED, forceList = true, recentDocRows = RECENT_DOC_ROWS,
    )
  }

  /**
   * Strong matches first, grouped into documents and photos with whichever group holds the best hit leading; then, when there are
   * weaker matches, a toggle and (if expanded) those, grouped the same way. Nothing is reordered inside a group: ranking is the searcher's.
   * When [forceList] is true, every file (including photos and screenshots) renders as an [Entry.Doc] table row instead of [Entry.Tiles].
   * When [apps] is non-empty (mixed active search on `All`), matching installed applications sit cleanly at the top ahead of file results.
   * A file appears once.
   */
  fun build(
    rows: List<ResultRow>,
    showWeak: Boolean,
    cols: Int,
    style: ListStyle = ListStyle.RESULTS,
    recentDocRows: Int = RECENT_DOC_ROWS,
    forceList: Boolean = false,
    query: String = "",
    apps: List<AppEntry> = emptyList(),
  ): BuiltResults {
    val c = cols.coerceAtLeast(1)
    val uniqueApps = if (apps.isEmpty()) emptyList() else apps.distinctBy { it.syntheticId }
    if (rows.isEmpty() && uniqueApps.isNotEmpty()) {
      return buildAppsOnly(uniqueApps, c)
    }
    val entries = ArrayList<Entry>((rows.size + uniqueApps.size + 4).coerceAtLeast(16))
    val sections = ArrayList<NavSection>(8)
    val unique = rows.distinctBy { it.file.id }
    val hasApps = uniqueApps.isNotEmpty()
    if (hasApps) {
      if (unique.isNotEmpty()) entries += Entry.Header(Group.APPS, uniqueApps.size)
      uniqueApps.forEach { entries += Entry.App(it) }
      sections += NavSection(grid = false, ids = AppendList.from(uniqueApps.map { it.syntheticId }))
    }
    val preferMedia = isMediaSpecificQuery(query)
    if (forceList) {
      if (style == ListStyle.RECENT) {
        flat(unique, c, entries, sections, forceList = true)
        val appEntries = AppendList.from(entries)
        val table = HashMap<Long, Int>((unique.size + uniqueApps.size) * 2)
        indexEntries(appEntries, table)
        val ids = AppendList.from(sections.flatMap { it.ids })
        return finish(appEntries, sections, c, table, ids, hasMoreRow = false, style = style, forceList = true, recentDocRows = recentDocRows)
      }
      val orderRows: (List<ResultRow>) -> List<ResultRow> = { list ->
        if (style == ListStyle.RESULTS && !preferMedia) {
          val (primary, secondary) = list.partition { isPrimarySearchKind(it.file.kind) }
          primary + secondary
        } else list
      }
      val strong = orderRows(unique.filter { it.strong })
      val weak = orderRows(unique.filterNot { it.strong })
      if (hasApps && strong.isNotEmpty()) {
        val fileGroup = groupOf(strong.first())
        entries += Entry.Header(fileGroup, strong.size, Mix.of(strong))
      }
      flat(strong, c, entries, sections, forceList = true)
      if (weak.isNotEmpty()) {
        entries += Entry.Weak(weak.size, showWeak)
        if (showWeak) flat(weak, c, entries, sections, forceList = true)
      }
      val appEntries = AppendList.from(entries)
      val table = HashMap<Long, Int>((unique.size + uniqueApps.size) * 2)
      indexEntries(appEntries, table)
      val ids = AppendList.from(sections.flatMap { it.ids })
      return finish(appEntries, sections, c, table, ids, hasMoreRow = false, style = style, forceList = true, recentDocRows = recentDocRows)
    }
    if (style == ListStyle.RECENT) {
      val meta = recent(unique, c, recentDocRows, entries, sections)
      val appEntries = AppendList.from(entries)
      val table = HashMap<Long, Int>((unique.size + uniqueApps.size) * 2)
      indexEntries(appEntries, table)
      val ids = AppendList.from(sections.flatMap { it.ids })
      return finish(
        appEntries, sections, c, table, ids,
        hasMoreRow = meta.hasMoreRow,
        style = style,
        forceList = false,
        recentDocRows = recentDocRows,
        singleCategoryGroup = meta.singleGroup,
        photoHeaderIndex = meta.photoHeaderIndex,
        photoCount = meta.photoCount,
        hasHeaders = meta.hasHeaders,
      )
    }
    val strong = unique.filter { it.strong }
    val weak = unique.filterNot { it.strong }
    var hasMore = false
    if (style == ListStyle.SORTED) {
      if (hasApps && strong.isNotEmpty()) {
        val fileGroup = groupOf(strong.first())
        entries += Entry.Header(fileGroup, strong.size, Mix.of(strong))
      }
      flat(strong, c, entries, sections)
    } else {
      hasMore = addGroups(
        strong, c, entries, sections, headers = true, sectionCap = recentDocRows,
        preferMediaFirst = preferMedia, forceHeaders = hasApps,
      )
    }
    if (weak.isNotEmpty()) {
      entries += Entry.Weak(weak.size, showWeak)
      if (showWeak) {
        if (style == ListStyle.SORTED) flat(weak, c, entries, sections)
        else addGroups(weak, c, entries, sections, headers = false, sectionCap = Int.MAX_VALUE, preferMediaFirst = preferMedia)
      }
    }
    val appEntries = AppendList.from(entries)
    val table = HashMap<Long, Int>((unique.size + uniqueApps.size) * 2)
    indexEntries(appEntries, table)
    val ids = AppendList.from(sections.flatMap { it.ids })
    return finish(appEntries, sections, c, table, ids, hasMoreRow = hasMore, style = style, forceList = false, recentDocRows = recentDocRows)
  }

  /**
   * O(appendedRows.size) incremental layout append for infinite-scroll browse pages.
   * Reuses all prior [AppendList] blocks and the O(1) entry-index table without touching or copying
   * previously built rows, keeping page #25+ flat O(1) (< 1 ms) and never shifting indices above the viewport.
   * Returns `null` if layout parameters changed and a full [build] is needed.
   */
  fun append(
    previous: BuiltResults,
    appendedRows: List<ResultRow>,
    cols: Int,
    style: ListStyle,
    recentDocRows: Int = RECENT_DOC_ROWS,
    forceList: Boolean = false,
  ): BuiltResults? {
    if (appendedRows.isEmpty()) return previous
    val c = cols.coerceAtLeast(1)
    if (previous.cols != c || previous.layoutStyle != style || previous.layoutForceList != forceList || previous.layoutRecentDocRows != recentDocRows) {
      return null
    }
    if (style != ListStyle.RECENT && style != ListStyle.SORTED) return null
    val prevEntries = previous.entries as? AppendList<Entry> ?: return null
    val table = previous.indexTable ?: return null
    val prevIds = previous.cachedIds ?: return null

    // Deduplicate ONLY the incoming page in O(pageSize)
    val seenLocal = HashSet<Long>(appendedRows.size * 2)
    val fresh = ArrayList<ResultRow>(appendedRows.size)
    for (r in appendedRows) {
      val id = r.file.id
      if (!previous.containsId(id) && seenLocal.add(id)) fresh += r
    }
    if (fresh.isEmpty()) return previous

    val newIds = ArrayList<Long>(fresh.size)
    for (r in fresh) newIds += r.file.id

    // Case 1: List view (every item is Entry.Doc)
    if (forceList) {
      val startIdx = prevEntries.size
      val addedEntries = ArrayList<Entry>(fresh.size)
      for (i in fresh.indices) {
        val r = fresh[i]
        addedEntries += Entry.Doc(r)
        table[r.file.id] = startIdx + i
      }
      val nextEntries = prevEntries.appendAll(addedEntries)
      val nextIds = prevIds.appendAll(newIds)
      val nextSections = appendToSections(previous.sections, grid = false, ids = newIds)
      return finish(
        nextEntries, nextSections, c, table, nextIds,
        hasMoreRow = previous.hasMoreRow,
        style = style,
        forceList = true,
        recentDocRows = recentDocRows,
      )
    }

    // Case 2: Single-category RECENT photo grid (e.g., Photos chip scrolling through 5,000+ photos)
    if (style == ListStyle.RECENT && !previous.hasHeaders && previous.singleCategoryGroup != null) {
      val grp = previous.singleCategoryGroup
      val allSameGroup = fresh.all { groupOf(it) == grp }
      if (!allSameGroup) return null // Mixed category appeared for first time -> one-time rebuild with headers
      if (grp == Group.PHOTOS) {
        val (nextEntries, nextSections) = appendTileRun(prevEntries, previous.sections, fresh, c, table)
        val nextIds = prevIds.appendAll(newIds)
        return finish(
          nextEntries, nextSections, c, table, nextIds,
          hasMoreRow = previous.hasMoreRow,
          style = style,
          forceList = false,
          recentDocRows = recentDocRows,
          singleCategoryGroup = Group.PHOTOS,
          photoCount = previous.photoCount + fresh.size,
          hasHeaders = false,
        )
      }
      // Single non-photo category (Documents / Videos / Audio)
      val startIdx = prevEntries.size
      val addedEntries = ArrayList<Entry>(fresh.size)
      for (i in fresh.indices) {
        addedEntries += Entry.Doc(fresh[i])
        table[fresh[i].file.id] = startIdx + i
      }
      return finish(
        prevEntries.appendAll(addedEntries),
        appendToSections(previous.sections, grid = false, ids = newIds),
        c, table, prevIds.appendAll(newIds),
        hasMoreRow = previous.hasMoreRow,
        style = style,
        forceList = false,
        recentDocRows = recentDocRows,
        singleCategoryGroup = grp,
        hasHeaders = false,
      )
    }

    // Case 3: Multi-shelf Balanced Recents (All chip) where Photos is the bottom shelf, OR ListStyle.SORTED
    // Never insert above the viewport! If all fresh items are photos and a Photos shelf is at the bottom,
    // update the Photos header count in O(1) and append tiles; otherwise append chronological flat runs at the tail.
    if (style == ListStyle.RECENT && previous.hasHeaders && previous.photoHeaderIndex >= 0 && fresh.all(::isTile)) {
      val nextPhotoCount = previous.photoCount + fresh.size
      val updatedHeader = prevEntries.replaceAt(previous.photoHeaderIndex, Entry.Header(Group.PHOTOS, nextPhotoCount))
      val (nextEntries, nextSections) = appendTileRun(updatedHeader, previous.sections, fresh, c, table)
      return finish(
        nextEntries, nextSections, c, table, prevIds.appendAll(newIds),
        hasMoreRow = previous.hasMoreRow,
        style = style,
        forceList = false,
        recentDocRows = recentDocRows,
        photoHeaderIndex = previous.photoHeaderIndex,
        photoCount = nextPhotoCount,
        hasHeaders = true,
      )
    }

    // Flat chronological tail append (SORTED or mixed tail continuation below Balanced Recents)
    var curEntries = prevEntries
    var curSections = previous.sections
    var i = 0
    while (i < fresh.size) {
      val tiles = isTile(fresh[i])
      var j = i
      while (j < fresh.size && isTile(fresh[j]) == tiles) j++
      val run = fresh.subList(i, j)
      if (tiles) {
        val (ne, ns) = appendTileRun(curEntries, curSections, run, c, table)
        curEntries = ne
        curSections = ns
      } else {
        val startIdx = curEntries.size
        val added = ArrayList<Entry>(run.size)
        val runIds = ArrayList<Long>(run.size)
        for (k in run.indices) {
          added += Entry.Doc(run[k])
          runIds += run[k].file.id
          table[run[k].file.id] = startIdx + k
        }
        curEntries = curEntries.appendAll(added)
        curSections = appendToSections(curSections, grid = false, ids = runIds)
      }
      i = j
    }
    return finish(
      curEntries, curSections, c, table, prevIds.appendAll(newIds),
      hasMoreRow = previous.hasMoreRow,
      style = style,
      forceList = false,
      recentDocRows = recentDocRows,
      photoHeaderIndex = previous.photoHeaderIndex,
      photoCount = previous.photoCount,
      hasHeaders = previous.hasHeaders,
    )
  }

  private fun appendTileRun(
    prevEntries: AppendList<Entry>,
    prevSections: List<NavSection>,
    photos: List<ResultRow>,
    cols: Int,
    table: HashMap<Long, Int>,
  ): Pair<AppendList<Entry>, List<NavSection>> {
    var entries = prevEntries
    var start = 0
    // If the tail Entry.Tiles row is partially filled (< cols), top it up in O(1) so grid rows stay seamlessly packed.
    val lastIdx = entries.size - 1
    if (lastIdx >= 0) {
      val last = entries[lastIdx]
      if (last is Entry.Tiles && last.rows.size < cols) {
        val take = minOf(cols - last.rows.size, photos.size)
        val merged = ArrayList<ResultRow>(last.rows.size + take)
        merged.addAll(last.rows)
        for (k in 0 until take) {
          val r = photos[k]
          merged.add(r)
          table[r.file.id] = lastIdx
        }
        entries = entries.replaceAt(lastIdx, Entry.Tiles(merged))
        start = take
      }
    }
    if (start < photos.size) {
      val baseIdx = entries.size
      val remaining = photos.size - start
      val chunks = ArrayList<Entry>((remaining + cols - 1) / cols)
      var idx = start
      var rowNum = 0
      while (idx < photos.size) {
        val end = minOf(idx + cols, photos.size)
        val slice = ArrayList<ResultRow>(end - idx)
        for (k in idx until end) {
          val r = photos[k]
          slice.add(r)
          table[r.file.id] = baseIdx + rowNum
        }
        chunks += Entry.Tiles(slice)
        idx = end
        rowNum++
      }
      entries = entries.appendAll(chunks)
    }
    val addedIds = ArrayList<Long>(photos.size)
    for (p in photos) addedIds += p.file.id
    return entries to appendToSections(prevSections, grid = true, ids = addedIds)
  }

  private fun appendToSections(prev: List<NavSection>, grid: Boolean, ids: List<Long>): List<NavSection> {
    if (ids.isEmpty()) return prev
    val out = ArrayList<NavSection>(prev.size + 1)
    if (prev.isNotEmpty() && prev.last().grid == grid) {
      for (i in 0 until prev.lastIndex) out += prev[i]
      val lastIds = AppendList.from(prev.last().ids).appendAll(ids)
      out += NavSection(grid = grid, ids = lastIds)
    } else {
      out.addAll(prev)
      out += NavSection(grid = grid, ids = AppendList.from(ids))
    }
    return out
  }

  private data class RecentMeta(
    val hasMoreRow: Boolean,
    val singleGroup: Group?,
    val photoHeaderIndex: Int,
    val photoCount: Int,
    val hasHeaders: Boolean,
  )

  /** Items in exactly the order given: documents as rows, a run of pictures as grid rows (or all rows when [forceList]), no groups and no headings. */
  private fun flat(rows: List<ResultRow>, cols: Int, entries: MutableList<Entry>, sections: MutableList<NavSection>, forceList: Boolean = false) {
    if (rows.isEmpty()) return
    if (forceList) {
      rows.forEach { entries += Entry.Doc(it) }
      sections += NavSection(grid = false, ids = AppendList.from(rows.map { it.file.id }))
      return
    }
    var i = 0
    while (i < rows.size) {
      val tiles = isTile(rows[i])
      var j = i
      while (j < rows.size && isTile(rows[j]) == tiles) j++
      val run = rows.subList(i, j)
      if (tiles) run.chunked(cols).forEach { entries += Entry.Tiles(it) } else run.forEach { entries += Entry.Doc(it) }
      sections += NavSection(grid = tiles, ids = AppendList.from(run.map { it.file.id }))
      i = j
    }
  }

  /**
   * Before typing: balanced Recents shelves across Documents, Videos, Audio, and Photos so no single category
   * crowds out the others. When only one category is present (e.g., a kind chip is active), emits a flat infinite stream.
   */
  private fun recent(rows: List<ResultRow>, cols: Int, docRows: Int, entries: MutableList<Entry>, sections: MutableList<NavSection>): RecentMeta {
    val docs = ArrayList<ResultRow>()
    val videos = ArrayList<ResultRow>()
    val audio = ArrayList<ResultRow>()
    val photos = ArrayList<ResultRow>()
    for (r in rows) {
      when (groupOf(r)) {
        Group.APPS -> Unit
        Group.DOCUMENTS -> docs += r
        Group.VIDEOS -> videos += r
        Group.AUDIO -> audio += r
        Group.PHOTOS -> photos += r
      }
    }
    var nonEmptyCount = 0
    var onlyGroup: Group? = null
    if (docs.isNotEmpty()) { nonEmptyCount++; onlyGroup = Group.DOCUMENTS }
    if (videos.isNotEmpty()) { nonEmptyCount++; onlyGroup = Group.VIDEOS }
    if (audio.isNotEmpty()) { nonEmptyCount++; onlyGroup = Group.AUDIO }
    if (photos.isNotEmpty()) { nonEmptyCount++; onlyGroup = Group.PHOTOS }
    val headers = nonEmptyCount > 1
    var hasMore = false

    fun addListShelf(group: Group, list: List<ResultRow>, mix: Mix, cap: Int) {
      if (list.isEmpty()) return
      val shown = if (headers && cap < Int.MAX_VALUE && list.size > cap) list.subList(0, cap) else list
      if (headers) entries += Entry.Header(group, list.size, mix)
      shown.forEach { entries += Entry.Doc(it) }
      sections += NavSection(grid = false, ids = AppendList.from(shown.map { it.file.id }))
      if (shown.size < list.size) {
        entries += Entry.More(group, list.size - shown.size, mix)
        hasMore = true
      }
    }

    addListShelf(Group.DOCUMENTS, docs, Mix.DOCUMENTS, docRows)
    addListShelf(Group.VIDEOS, videos, Mix.MEDIA, docRows)
    addListShelf(Group.AUDIO, audio, Mix.MEDIA, if (docRows < Int.MAX_VALUE) minOf(docRows, 4) else Int.MAX_VALUE)
    var photoHeaderIdx = -1
    if (photos.isNotEmpty()) {
      if (headers) {
        photoHeaderIdx = entries.size
        entries += Entry.Header(Group.PHOTOS, photos.size)
      }
      photos.chunked(cols).forEach { entries += Entry.Tiles(it) }
      sections += NavSection(grid = true, ids = AppendList.from(photos.map { it.file.id }))
    }
    return RecentMeta(
      hasMoreRow = hasMore,
      singleGroup = if (nonEmptyCount == 1) onlyGroup else null,
      photoHeaderIndex = photoHeaderIdx,
      photoCount = photos.size,
      hasHeaders = headers,
    )
  }

  private fun addGroups(
    rows: List<ResultRow>,
    cols: Int,
    entries: MutableList<Entry>,
    sections: MutableList<NavSection>,
    headers: Boolean,
    sectionCap: Int = Int.MAX_VALUE,
    preferMediaFirst: Boolean = false,
    forceHeaders: Boolean = false,
  ): Boolean {
    if (rows.isEmpty()) return false
    // Partition into unbroken sections (Photos, Documents and PDFs, Videos, Audio), preserving within-group relevance order.
    // On general queries, Images (Photos/Screenshots) and Documents ALWAYS appear first (ordered between themselves by best hit),
    // followed by Videos and Audio; media-specific queries keep pure first-hit section order so top video/audio hits lead.
    val buckets = LinkedHashMap<Group, MutableList<ResultRow>>()
    for (r in rows) buckets.getOrPut(groupOf(r)) { ArrayList() }.add(r)
    val ordered = if (preferMediaFirst) {
      buckets.entries.toList()
    } else {
      val (primary, secondary) = buckets.entries.partition { it.key == Group.PHOTOS || it.key == Group.DOCUMENTS }
      primary + secondary
    }
    val multiple = ordered.size > 1
    val showGroupHeaders = headers && (multiple || forceHeaders)
    // When multiple sections are present and the leading non-photo section has many rows, cap it cleanly with a "Show N more" toggle
    // instead of splitting the section in half around Photos, so Photos / Videos / Audio are all immediately visible below it.
    val capLeading = multiple && headers && sectionCap < Int.MAX_VALUE && ordered.first().key != Group.PHOTOS
    var hasMore = false

    for ((index, entry) in ordered.withIndex()) {
      val (group, list) = entry
      if (group == Group.PHOTOS) {
        if (showGroupHeaders) entries += Entry.Header(Group.PHOTOS, list.size)
        list.chunked(cols).forEach { entries += Entry.Tiles(it) }
        sections += NavSection(grid = true, ids = AppendList.from(list.map { it.file.id }))
        continue
      }
      val mix = if (group == Group.DOCUMENTS) Mix.DOCUMENTS else Mix.MEDIA
      if (showGroupHeaders) entries += Entry.Header(group, list.size, mix)
      val shown = if (capLeading && index == 0 && list.size > sectionCap) list.take(sectionCap) else list
      shown.forEach { entries += Entry.Doc(it) }
      sections += NavSection(grid = false, ids = AppendList.from(shown.map { it.file.id }))
      if (shown.size < list.size) {
        entries += Entry.More(group, list.size - shown.size, mix)
        hasMore = true
      }
    }
    return hasMore
  }
}

/**
 * Stateful UI-thread helper that resolves [BuiltResults] incrementally in O(pageSize) when [trawl.desktop.ResultsUi]
 * appends a browse page on the same [trawl.desktop.ResultsUi.epoch], falling back to full [ResultsLayout.build]
 * only on fresh queries, filter/sort switches, or layout geometry changes (`cols`, `listMode`, `showWeak`, `recentAll`).
 */
class ResultsLayoutCache {
  private var lastEpoch: Long = -1L
  private var lastRowsCount: Int = -1
  private var lastAppsEmpty: Boolean = true
  private var lastBuilt: BuiltResults? = null

  fun resolve(
    results: trawl.desktop.ResultsUi,
    showWeak: Boolean,
    cols: Int,
    style: ListStyle,
    recentDocRows: Int,
    forceList: Boolean,
    apps: List<AppEntry> = emptyList(),
  ): BuiltResults {
    val prev = lastBuilt
    if (
      prev != null &&
      apps.isEmpty() &&
      lastAppsEmpty &&
      results.epoch == lastEpoch &&
      results.appendedTail.isNotEmpty() &&
      results.rows.size == lastRowsCount + results.appendedTail.size
    ) {
      val incremental = ResultsLayout.append(prev, results.appendedTail, cols, style, recentDocRows, forceList)
      if (incremental != null) {
        lastBuilt = incremental
        lastRowsCount = results.rows.size
        return incremental
      }
    }
    val built = ResultsLayout.build(
      rows = results.rows,
      showWeak = showWeak,
      cols = cols,
      style = style,
      recentDocRows = recentDocRows,
      forceList = forceList,
      query = results.query,
      apps = apps,
    )
    lastEpoch = results.epoch
    lastRowsCount = results.rows.size
    lastAppsEmpty = apps.isEmpty()
    lastBuilt = built
    return built
  }
}

enum class Dir { UP, DOWN, LEFT, RIGHT }

/** Arrow-key movement over [NavSection]s, and which result stays selected when the list changes. Pure, so it is tested without a window. */
object ResultNav {
  private fun locate(sections: List<NavSection>, id: Long?): Pair<Int, Int>? {
    if (id == null) return null
    sections.forEachIndexed { si, s -> val i = s.ids.indexOf(id); if (i >= 0) return si to i }
    return null
  }

  fun first(sections: List<NavSection>): Long? = sections.firstOrNull { it.ids.isNotEmpty() }?.ids?.first()
  fun last(sections: List<NavSection>): Long? = sections.lastOrNull { it.ids.isNotEmpty() }?.ids?.last()

  private fun nextFirst(sections: List<NavSection>, si: Int): Long? =
    (si + 1 until sections.size).firstNotNullOfOrNull { sections[it].ids.firstOrNull() }

  /** Going up into the section above lands on its last item, or the first tile of a grid's last row. */
  private fun prevLanding(sections: List<NavSection>, si: Int, cols: Int): Long? {
    for (p in si - 1 downTo 0) {
      val s = sections[p]
      if (s.ids.isEmpty()) continue
      return if (!s.grid) s.ids.last() else s.ids[(s.ids.size - 1) / cols * cols]
    }
    return null
  }

  /**
   * One arrow press. Down and Up walk a list item by item and a grid by [cols]; Left and Right move only inside a grid. At an edge nothing
   * moves (the selection stays), except that a partly filled last grid row is reached by Down from the row above it.
   */
  fun move(sections: List<NavSection>, cols: Int, current: Long?, dir: Dir): Long? {
    val c = cols.coerceAtLeast(1)
    val (si, i) = locate(sections, current) ?: return first(sections)
    val s = sections[si]
    val n = s.ids.size
    return when (dir) {
      Dir.DOWN ->
        if (!s.grid) { if (i + 1 < n) s.ids[i + 1] else nextFirst(sections, si) }
        else if (i + c < n) s.ids[i + c]
        else if (i / c < (n - 1) / c) s.ids[n - 1]
        else nextFirst(sections, si)
      Dir.UP ->
        if (!s.grid) { if (i > 0) s.ids[i - 1] else prevLanding(sections, si, c) }
        else if (i - c >= 0) s.ids[i - c]
        else prevLanding(sections, si, c)
      Dir.LEFT -> if (s.grid && i > 0) s.ids[i - 1] else null
      Dir.RIGHT -> if (s.grid && i + 1 < n) s.ids[i + 1] else null
    } ?: current
  }

  /** Page Down and Page Up: [rows] presses of Down or Up, stopping at the end. */
  fun page(sections: List<NavSection>, cols: Int, current: Long?, down: Boolean, rows: Int): Long? {
    var at = current ?: return first(sections)
    repeat(rows.coerceAtLeast(1)) {
      val next = move(sections, cols, at, if (down) Dir.DOWN else Dir.UP) ?: return at
      if (next == at) return at
      at = next
    }
    return at
  }

  /** Quick Look's previous and next: straight through reading order, grids included. */
  fun step(ids: List<Long>, current: Long?, delta: Int): Long? {
    if (ids.isEmpty()) return null
    val i = ids.indexOf(current)
    if (i < 0) return ids.first()
    return ids[(i + delta).coerceIn(0, ids.lastIndex)]
  }

  /**
   * Which result is selected after the list changed. A new query selects its best hit, so type then Enter opens it. The same query
   * refreshed (meaning landing on the words, the index growing) keeps the selection by id only when [userMoved]: the person has since
   * chosen a row (arrow key, click) or scrolled away. Otherwise the selection was only ever the best hit of the earlier list, so it
   * follows the new best hit. It falls back to the first result if the selected one is gone.
   */
  fun reconcile(prev: Long?, prevQuery: String, newQuery: String, ids: List<Long>, userMoved: Boolean): Long? {
    if (ids.isEmpty()) return null
    if (userMoved && prevQuery.trim() == newQuery.trim() && prev != null && prev in ids) return prev
    return ids.first()
  }
}
