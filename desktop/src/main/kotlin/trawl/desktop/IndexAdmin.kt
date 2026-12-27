package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.StorageEstimate
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStats
import com.craneai.findr.index.IndexStore

/**
 * What the detail panel shows, worked out from the index in one pass, and the one-time clean-up that lets files the older build
 * only knew by name be read now that the formats are there. Pure functions over [IndexStore] and its numbers, so each is tested
 * against a real (temporary) index and none of it touches the window.
 */
object IndexAdmin {

  fun configureCodeProjects(store: IndexStore, mode: CodeProjects): Boolean = store.write { db ->
    val before = CodeProjects.of(db.text("SELECT value FROM meta WHERE key = ?", "desktop_code_projects"))
    val reread = (before == CodeProjects.EVERYTHING) != (mode == CodeProjects.EVERYTHING)
    db.transaction {
      if (reread) {
        db.run("DELETE FROM segments WHERE kind != 'name' AND file IN (SELECT id FROM files WHERE kind IN ('DOCUMENT', 'PDF') AND state NOT IN ('new', 'skipped'))")
        db.run("UPDATE files SET state = 'searchable', detail = NULL, info = NULL, indexed_at = NULL WHERE kind IN ('DOCUMENT', 'PDF') AND state NOT IN ('new', 'skipped')")
      }
      db.run("INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", "desktop_code_projects", mode.id)
    }
    reread
  }

  /** Why a file could not be read. [key] is the strings.properties key of the plain sentence. */
  enum class FailReason(val key: String) {
    TOO_BIG("fail_too_big"),
    NOT_TEXT("fail_not_text"),
    DAMAGED("fail_damaged"),
    CANT_OPEN("fail_cant_open"),
    PICTURE("fail_picture"),
    TOO_LONG("fail_too_long"),
    OTHER("fail_other"),
  }

  /**
   * The stored English detail of a failed file, as a reason. The details are the ones [DocFormats.Why], [IndexStore] and the media reader
   * write; anything else (an exception's name) is "could not be read". Never shows the stored text itself: it can name a file.
   */
  fun failReason(detail: String?): FailReason = when (detail?.trim()) {
    DocFormats.Why.TOO_BIG.detail, IndexStore.TOO_LARGE_DETAIL -> FailReason.TOO_BIG
    DocFormats.Why.BINARY.detail -> FailReason.NOT_TEXT
    DocFormats.Why.DAMAGED.detail -> FailReason.DAMAGED
    IndexStore.CANT_OPEN -> FailReason.CANT_OPEN
    "unreadable picture" -> FailReason.PICTURE
    "took too long" -> FailReason.TOO_LONG
    else -> FailReason.OTHER
  }

  /** One kind of file as the panel lists it. [bytes] is the size of the files themselves on disk. */
  data class KindRow(val kind: FileKind, val known: Int, val understood: Int, val waiting: Int, val failed: Int, val bytes: Long)

  /** The files that failed for one [reason]; [example] is one file name, for a person who wants to find it. */
  data class FailGroup(val reason: FailReason, val count: Int, val kinds: Set<FileKind>, val example: String?)

  data class Detail(
    val rows: List<KindRow>,
    val known: Int,
    /** Files whose words are in (the pale level of the meter). */
    val wordsIn: Int,
    val understood: Int,
    val waiting: Int,
    val failed: List<FailGroup>,
    val failedTotal: Int,
    val indexBytes: Long,
    val modelBytes: Long?,
    /** What the index will come to when every file is read, and the memory searching will hold. Null when nothing is known yet. */
    val estimate: StorageEstimate.Result?,
    /** (done, total) while the files read with an older model are being read again, else null. */
    val reembed: Pair<Int, Int>?,
  ) {
    /** How much more room the index still needs. */
    val growthBytes: Long get() = ((estimate?.indexBytes ?: 0L) - indexBytes).coerceAtLeast(0L)
  }

  /** [kinds]: what the person switched on. [withMeaning]: the models are installed, so the estimate counts the vectors. */
  fun detail(store: IndexStore, kinds: Set<FileKind>, modelBytes: Long?, withMeaning: Boolean): Detail {
    val s = store.stats()
    val totals = store.storageTotals().associateBy { it.kind }
    val rows = Crawler.KINDS.sortedBy { it.ordinal }.map { k ->
      val known = s.byKindAndState[k]?.filterKeys { it != FileState.SKIPPED }?.values?.sum() ?: 0
      KindRow(k, known, s.count(k, FileState.UNDERSTOOD), s.waiting(setOf(k)), s.count(k, FileState.FAILED), totals[k]?.bytes ?: 0L)
    }.filter { it.known > 0 }
    val on = rows.filter { it.kind in kinds }
    val failed = failedGroups(store)
    return Detail(
      rows = rows,
      known = on.sumOf { it.known },
      wordsIn = on.sumOf { it.known } - wordsLeft(store, kinds),
      understood = on.sumOf { it.understood },
      waiting = on.sumOf { it.waiting },
      failed = failed,
      failedTotal = failed.sumOf { it.count },
      indexBytes = store.bytesOnDisk(),
      modelBytes = modelBytes,
      estimate = if (totals.isEmpty()) null else StorageEstimate.estimate(totals.values.toList(), kinds, withVectors = withMeaning),
      reembed = store.reembedProgress().over(kinds),
    )
  }

  /** Failed files grouped by reason, biggest first. */
  fun failedGroups(store: IndexStore): List<FailGroup> {
    class Row(val kind: FileKind?, val detail: String?, val n: Int, val name: String?)
    val raw = ArrayList<Row>()
    store.read { db ->
      db.query("SELECT kind, detail, COUNT(*), MIN(CASE WHEN sensitive = 0 THEN name END) FROM files WHERE state = 'failed' GROUP BY kind, detail") {
        raw += Row(runCatching { FileKind.valueOf(it.getText(0)) }.getOrNull(), if (it.isNull(1)) null else it.getText(1), it.getLong(2).toInt(), if (it.isNull(3)) null else it.getText(3))
      }
    }
    return raw.groupBy { failReason(it.detail) }.map { (reason, rs) ->
      FailGroup(reason, rs.sumOf { it.n }, rs.mapNotNull { it.kind }.toSet(), rs.maxByOrNull { it.n }?.name)
    }.sortedByDescending { it.count }
  }

  /** Files whose words the words pass has not read yet, for the kinds that are on. */
  fun wordsLeft(store: IndexStore, on: Set<FileKind>): Int {
    val kindsIn = on.intersect(WordsReader.KINDS).joinToString(",") { "'${it.name}'" }
    if (kindsIn.isEmpty()) return 0
    return store.cached("wordsLeft:$kindsIn") { db ->
      db.long("SELECT COUNT(*) FROM files WHERE +volume = ? AND state IN ('new','searchable') AND detail IS NULL AND kind IN ($kindsIn)", Crawler.VOLUME) ?: 0L
    }.toInt()
  }

  // ---- the one-time clean-up after the formats arrived -------------------------------------------------------------------------

  const val FORMATS_KEY = "desktop_formats_v1"

  /** Documents the first desktop build knew by name only. (txt, md, csv, tsv and pdf were read from the start and are left alone.) */
  val NEWLY_READ_DOCUMENTS = listOf("json", "log", "html", "htm", "rtf", "svg", "docx", "xlsx", "pptx", "odt", "ods", "odp", "epub")

  /** Pictures the first desktop build could not open. */
  val NEWLY_READ_PICTURES = listOf("webp", "heic", "heif", "heics", "heifs", "avif", "avci", "avcs", "psd", "tga", "pnm", "ppm", "pgm", "pbm", "pcx")

  /**
   * Puts the files the older build only knew by name, and the pictures it could not open, back in the queue so they are read once, in
   * the background, with the formats that are there now. Runs once per index (a note in the index says so); a failure here is not
   * allowed to stop the index opening. Returns how many files went back.
   */
  fun rereadNewFormats(store: IndexStore, log: (String) -> Unit = {}): Int {
    if (store.meta(FORMATS_KEY) != null) return 0
    val n = try {
      store.write { db ->
        fun likes(exts: List<String>) = exts.joinToString(" OR ") { "lower(name) LIKE '%.$it'" }
        val docs = db.long("SELECT COUNT(*) FROM files WHERE kind = 'DOCUMENT' AND state != 'skipped' AND (${likes(NEWLY_READ_DOCUMENTS)})") ?: 0L
        if (docs > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE kind = 'DOCUMENT' AND state != 'skipped' AND (${likes(NEWLY_READ_DOCUMENTS)})")
        val pics = db.long("SELECT COUNT(*) FROM files WHERE kind IN ('IMAGE','SCREENSHOT') AND state = 'failed' AND (${likes(NEWLY_READ_PICTURES)})") ?: 0L
        if (pics > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE kind IN ('IMAGE','SCREENSHOT') AND state = 'failed' AND (${likes(NEWLY_READ_PICTURES)})")
        (docs + pics).toInt()
      }
    } catch (t: Throwable) {
      log("formats clean-up skipped: ${t.javaClass.simpleName}")
      return 0
    }
    store.setMeta(FORMATS_KEY, "1")
    if (n > 0) log("$n files go back in the queue: this build reads more formats")
    return n
  }

  const val LEGACY_WORKBOOKS_KEY = "desktop_formats_xls_v1"

  /**
   * Legacy Excel workbooks (.xls), which builds before 1.1.0 knew by name only (core XlsText reads them now), go back in the queue once
   * per index, as [rereadNewFormats] did for the first formats; no other file is touched. Its own note, so an index that already ran
   * that clean-up runs this one too. A failure here is not allowed to stop the index opening. Returns how many files went back.
   */
  fun rereadLegacyWorkbooks(store: IndexStore, log: (String) -> Unit = {}): Int {
    if (store.meta(LEGACY_WORKBOOKS_KEY) != null) return 0
    val which = "kind = 'DOCUMENT' AND state != 'skipped' AND lower(name) LIKE '%.xls'"
    val n = try {
      store.write { db ->
        val docs = db.long("SELECT COUNT(*) FROM files WHERE $which") ?: 0L
        if (docs > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $which")
        docs.toInt()
      }
    } catch (t: Throwable) {
      log("legacy workbook clean-up skipped: ${t.javaClass.simpleName}")
      return 0
    }
    store.setMeta(LEGACY_WORKBOOKS_KEY, "1")
    if (n > 0) log("$n legacy Excel workbooks go back in the queue: this build reads them")
    return n
  }

  /** The note that says the files failed by the full vector index ([rereadVectorOverflow]) went back in the queue. */
  const val VECTOR_OVERFLOW_KEY = "vector-overflow-retry-v1"

  /**
   * Builds up to 1.0.9 kept every vector on the 1 GB heap. A library past ~265,000 vectors ran out of memory growing them, and from
   * then on every file failed with "arraycopy: last destination index ... out of bounds" (the 12 Nov crash on a Mac). The vectors now
   * live in a file, so those files, and the ones that failed on "Java heap space", go back in the queue once. Runs once per index; a
   * failure here does not stop the index opening. Returns how many files went back.
   */
  fun rereadVectorOverflow(store: IndexStore, log: (String) -> Unit = {}): Int {
    if (store.meta(VECTOR_OVERFLOW_KEY) != null) return 0
    val n = try {
      store.write { db ->
        val where = "state = 'failed' AND (detail LIKE 'arraycopy: last destination index % out of bounds for short[%' OR detail = 'Java heap space')"
        val count = db.long("SELECT COUNT(*) FROM files WHERE $where") ?: 0L
        if (count > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $where")
        count.toInt()
      }
    } catch (t: Throwable) {
      log("vector overflow clean-up skipped: ${t.javaClass.simpleName}")
      return 0
    }
    store.setMeta(VECTOR_OVERFLOW_KEY, "1")
    if (n > 0) log("$n files go back in the queue: they failed when the vectors outgrew the memory")
    return n
  }

  /** The note that says the false-video clean-up ([dropFalseTransportStreams]) has run on this index. */
  const val TRANSPORT_KEY = "ts-not-video-cleanup-v1"

  /**
   * Forgets the TypeScript files that an older build took for videos. It listed every `.ts`, `.mts` and `.m2ts` as a video, asked the
   * decoder to open it, and filed the refusal as "can't open this format": thousands of rows for a developer's `node_modules`, each one
   * a probe that cost a process start. The crawl no longer takes them in ([DocFormats.classify]); this removes what it already took.
   *
   * Only a failed video row with one of those extensions whose file is still there and whose first 600 bytes are not a transport
   * stream is dropped ([TransportStream.check]); a real recording that failed for another reason, and a file that has gone (the walk
   * of its folder forgets that), are left alone. Cheap: one query, then one small read per candidate. Runs once per index; a failure here
   * does not stop the index opening. [onDropped] hears the ids so the caller can take their vectors out too. Returns how many rows went.
   */
  fun dropFalseTransportStreams(store: IndexStore, log: (String) -> Unit = {}, onDropped: (List<Long>) -> Unit = {}, check: (java.nio.file.Path) -> Boolean = TransportStream::check): Int {
    if (store.meta(TRANSPORT_KEY) != null) return 0
    val gone = ArrayList<Long>()
    try {
      val candidates = ArrayList<Pair<Long, String>>()
      store.read { db ->
        db.query(
          "SELECT id, uri FROM files WHERE volume = ? AND kind = 'VIDEO' AND state = 'failed' AND detail = ? AND " +
            "(lower(name) LIKE '%.ts' OR lower(name) LIKE '%.mts' OR lower(name) LIKE '%.m2ts')",
          Crawler.VOLUME, IndexStore.CANT_OPEN,
        ) { candidates += it.getLong(0) to it.getText(1) }
      }
      for ((id, uri) in candidates) {
        val path = runCatching { java.nio.file.Paths.get(java.net.URI.create(uri)) }.getOrNull() ?: continue
        if (!java.nio.file.Files.isRegularFile(path)) continue
        if (!check(path)) gone += id
      }
      if (gone.isNotEmpty()) { onDropped(gone); store.markDeleted(gone) }
    } catch (t: Throwable) {
      log("transport-stream clean-up skipped: ${t.javaClass.simpleName}")
      return 0
    }
    store.setMeta(TRANSPORT_KEY, "1")
    if (gone.isNotEmpty()) log("${gone.size} TypeScript files no longer counted as videos were removed from the index")
    return gone.size
  }

  /** The estimate over the kinds on, for the Settings storage line, when [stats] says there is anything to count. */
  fun hasFiles(s: IndexStats) = s.filesKnown > 0
}
