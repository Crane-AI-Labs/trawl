package com.craneai.findr.index

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.craneai.findr.core.ClockSense
import com.craneai.findr.core.DateRange
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.HighlightMarkers
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.SortOrder
import com.craneai.findr.core.StorageEstimate
import com.craneai.findr.engine.QuickMix
import com.craneai.findr.lang.ScriptNormalizer
import com.craneai.findr.search.Fp16Sidecar
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The on-disk index: files, their segments (fp16 vectors) and an FTS5 table, in one WAL-mode SQLite file.
 *
 * One writer connection (serialised by a lock) and a small pool of read connections, so searching never waits for
 * the indexer's transactions. Every mutation is a single transaction: a kill at any point costs at most the file
 * being saved. The index is a cache of what is on the phone, so if it cannot be opened it is moved aside and rebuilt.
 *
 * Uses the bundled SQLite driver only: the phone's own SQLite has no FTS5.
 */
class IndexStore private constructor(
  val file: File,
  private val writer: Db,
  private val readers: ArrayBlockingQueue<Db>,
  private val dim: Int,
  private val log: (String) -> Unit,
  /** Dimension of [Modality.CLIP] vectors (the quick-look pass); every other modality is [dim]. */
  private val quickDim: Int = QUICK_DIM,
  cleanClose: Boolean = false,
  /** True when [open] verified a clean shutdown and skipped the full FTS5 scan. */
  val skippedFtsCheckOnOpen: Boolean = false,
  private val readOnly: Boolean = false,
  initialStorage: StorageConfig = StorageConfig.DEFAULT,
) {
  @Volatile var storage: StorageConfig = initialStorage
    private set

  private fun dimOf(modality: Modality) = if (modality == Modality.CLIP) quickDim else dim

  /** True when the database has the v8+ `segment_text` & `compression_dicts` tables (false on read-only legacy v7 opens). */
  val hasSegmentTextTable: Boolean = (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'segment_text'") ?: 0L) > 0L

  /** True when this store was opened strictly read-only (`openReadOnly`). */
  val isReadOnly: Boolean get() = readOnly

  /** True when the additive downgrade-safe `file_hashes` table exists in this database. */
  @Volatile var hasFileHashesTable: Boolean =
    (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'file_hashes'") ?: 0L) > 0L
    private set

  /** True when the additive downgrade-safe `clean_keep_prefs` table exists in this database. */
  @Volatile var hasCleanKeepPrefsTable: Boolean =
    (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'clean_keep_prefs'") ?: 0L) > 0L
    private set

  /** True when the additive downgrade-safe `organization_batches` / `organization_moves` undo journal tables exist. */
  @Volatile var hasOrganizationTables: Boolean =
    (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'organization_batches'") ?: 0L) > 0L &&
      (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'organization_moves'") ?: 0L) > 0L
    private set

  private val textCompressor: TextCompressor = TextCompressor { dictId -> loadDictBytesFromDb(dictId) }
  private val sidecarFile: File = File(file.parentFile, Fp16Sidecar.FILE_NAME)
  @Volatile private var fp16Sidecar: Fp16Sidecar? = openSidecarOnStart()

  private fun openSidecarOnStart(): Fp16Sidecar? {
    if (storage.compactVectors) {
      if (!readOnly && sidecarFile.isFile) {
        Fp16Sidecar.shredAndDelete(sidecarFile)
        log("compact vectors enabled: removed ${Fp16Sidecar.FILE_NAME}")
      }
      return null
    }
    return try {
      if (sidecarFile.isFile) {
        Fp16Sidecar.openExisting(sidecarFile, dim, quickDim, readOnly = readOnly)
      } else if (storage.offloadFp16Sidecar && !readOnly) {
        Fp16Sidecar.openOrCreate(sidecarFile, dim, quickDim)
      } else {
        null
      }
    } catch (t: Throwable) {
      log("fp16 sidecar could not be opened (${com.craneai.findr.core.FindrLog.brief(t)})")
      null
    }
  }

  private fun loadDictBytesFromDb(dictId: Int): ByteArray? {
    if (!hasSegmentTextTable) return if (dictId == TextCompressor.STATIC_DICT_ID) TextCompressor.staticGenericDict() else null
    var bytes: ByteArray? = null
    read { db ->
      db.query("SELECT bytes FROM compression_dicts WHERE dict_id = ?", dictId) {
        if (!it.isNull(0)) bytes = it.getBlob(0)
      }
    }
    if (bytes == null && dictId == TextCompressor.STATIC_DICT_ID) return TextCompressor.staticGenericDict()
    return bytes
  }

  /** Decodes a segment's body from `segment_text.body_zstd` when present, falling back transparently to `fts.body`. */
  fun decodeSegmentText(bodyZstd: ByteArray?, ftsBody: String?): String? =
    if (bodyZstd != null) textCompressor.decompress(bodyZstd) else ftsBody

  /** True when the flat packed `vectors_fp16.bin` sidecar is currently open and active. */
  fun hasFp16Sidecar(): Boolean = fp16Sidecar != null

  /** The time that decides which files are recent ([Schema.priority]); tests set it. */
  @Volatile var clock: () -> Long = System::currentTimeMillis
  private val writeLock = ReentrantLock()
  @Volatile private var closed = false
  @Volatile private var cleanCloseMarked = cleanClose
  /** What the person has marked private; stamped onto rows as the crawler writes them. Persisted by the engine, not here. */
  @Volatile var rules: PrivacyRules = PrivacyRules.NONE
  /**
   * The speech pack in use, as its stamp `<pack_id>@<pack_version>` (engine/SpeechPack.kt), or null when none is: while set, the
   * soundtrack catch-up also queues the not-English voice notes and videos that were not read with it ([SoundtrackCatchUp.PACK_KEY]),
   * and its saves stamp them. Set by the engine before each run; validated as one token.
   */
  @Volatile var speechPackStamp: String? = null
    set(v) { field = v?.takeIf { s -> s.isNotEmpty() && s.all { it.isLetterOrDigit() || it == '-' || it == '@' || it == '.' } } }
  @Volatile private var rulesDirty = false
    private set
  @Volatile private var modelFingerprint: String = writer.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.MODEL_FINGERPRINT) ?: ""

  // ---- connections ---------------------------------------------------------------------------------------------

  /** Clears the clean-close marker before the first mutation after open (caller must hold [writeLock]). */
  private fun markDirty() {
    if (cleanCloseMarked) {
      setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
      cleanCloseMarked = false
    }
  }

  fun <T> write(block: (Db) -> T): T = writeLock.withLock {
    check(!readOnly) { "IndexStore is read-only" }
    markDirty()
    try { block(writer) } finally { changes.incrementAndGet() }
  }

  /** Runs the full table + FTS5 integrity check on demand (e.g. asynchronously after a `fastOpen`). */
  fun verifyIntegrity() = writeLock.withLock {
    if (IndexRecovery.check(writer, log)) {
      try {
        setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
        cleanCloseMarked = false
      } finally {
        changes.incrementAndGet()
      }
    }
  }

  /** How many writes this store has finished. A count that has not moved since a value was worked out means that value is still true ([cached]). */
  private val changes = java.util.concurrent.atomic.AtomicLong()
  val changeCount: Long get() = changes.get()
  private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Any?>>()

  /**
   * [block]'s answer from a read connection, worked out again only after a write has finished since it was last worked out. The count is
   * taken before the read, so a write that lands during it makes the next call work it out again: a cached answer is never newer than its
   * count, only possibly older than the data by a write that was still running, which the count then already shows.
   */
  @Suppress("UNCHECKED_CAST")
  fun <T> cached(key: String, block: (Db) -> T): T {
    val c = changes.get()
    cache[key]?.let { if (it.first == c) return it.second as T }
    val v = read(block)
    cache[key] = c to v
    return v
  }

  /** Runs [block] on a pooled read connection. Safe from any thread; blocks only if every reader is busy. */
  fun <T> read(block: (Db) -> T): T {
    var db: Db? = null
    while (db == null) {
      if (closed) throw IllegalStateException("IndexStore is closed")
      db = readers.poll() ?: readers.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    if (closed) {
      runCatching { db.close() }
      throw IllegalStateException("IndexStore is closed")
    }
    try {
      return block(db)
    } finally {
      if (closed) {
        runCatching { db.close() }
      } else {
        readers.put(db)
        if (closed) {
          while (true) runCatching { (readers.poll() ?: break).close() }
        }
      }
    }
  }

  /**
   * Incrementally merges up to [pages] b-tree pages of FTS5 inverted-index segments (`INSERT INTO fts(fts, rank) VALUES('merge', ?)`).
   * Non-blocking (`tryLock`): skips immediately when another write holds [writeLock] or the store is closed, and WAL mode
   * keeps concurrent read searches completely unblocked. Returns true when a merge slice executed cleanly.
   */
  fun mergeFts(pages: Int = 64): Boolean {
    if (readOnly || pages <= 0 || closed) return false
    if (!writeLock.tryLock()) return false
    return try {
      if (closed) return false
      markDirty()
      runCatching { writer.run("INSERT INTO fts(fts, rank) VALUES('merge', ?)", pages) }.isSuccess
    } finally {
      writeLock.unlock()
    }
  }

  fun close() {
    closed = true
    while (true) runCatching { (readers.poll() ?: break).close() }
    writeLock.withLock {
      if (!readOnly) {
        if (!cleanCloseMarked) {
          runCatching {
            writer.exec("PRAGMA analysis_limit = 400")
            writer.exec("PRAGMA optimize")
          }
          val fp = cleanCloseFingerprint(writer)
          if (runCatching {
              writer.transaction {
                setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "1")
                if (fp != null) setMetaIn(writer, CLEAN_CLOSE_FP_KEY, fp)
              }
            }.isSuccess
          ) {
            cleanCloseMarked = true
          }
        }
        runCatching { writer.query("PRAGMA wal_checkpoint(TRUNCATE)") { } }
      }
      runCatching { fp16Sidecar?.close() }
      fp16Sidecar = null
      runCatching { textCompressor.close() }
      runCatching { writer.close() }
    }
    while (true) runCatching { (readers.poll() ?: return).close() }
  }

  // ---- meta ----------------------------------------------------------------------------------------------------

  fun meta(key: String): String? = read { it.text("SELECT value FROM meta WHERE key = ?", key) }

  fun setMeta(key: String, value: String?) = write { db ->
    if (value == null) db.run("DELETE FROM meta WHERE key = ?", key)
    else db.run("INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", key, value)
  }

  /**
   * Tells the store which model and settings produced (or will produce) the vectors. If it differs from what the
   * index was built with, every file is queued to be understood again; names and words from extraction are kept
   * out too, since chunking may have changed. Returns true when that happened. Names are untouched.
   *
   * With [keepStale] (the tuned model, whose image vectors sit close to the old ones) nothing is deleted: every image, frame
   * and audio vector is marked [Schema.Late.STALE] and stays searchable, and only the files that hold one go back in the
   * queue, with their words kept (the words pass would otherwise replace the stale vectors before the new ones exist). Each
   * file's new read then replaces its stale vectors in one transaction ([saveSegments]), so photos are never missing from
   * search. Text vectors are left to [ensureTextFingerprint], which is what a text-model change is. [Schema.Meta.REEMBED_TOTAL]
   * records how many files were queued, for the meter.
   *
   * The first call on a fresh install has nothing to re-read, but the first crawl already stamped the files with an empty
   * model name, so they are restamped here too. Without that the second crawl saw every file as changed, threw away what
   * had been read and queued it all again (255 files "changed", 26 understood falling to 2).
   */
  fun ensureModelFingerprint(fingerprint: String, keepStale: Boolean = false): Boolean = write { db ->
    val old = db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.MODEL_FINGERPRINT)
    modelFingerprint = fingerprint
    if (old == fingerprint) return@write false
    db.transaction {
      if (old != null) {
        if (keepStale) {
          db.run("DELETE FROM segments WHERE kind = 'sees'")
          db.run("UPDATE segments SET late = ${Schema.Late.STALE} WHERE vec IS NOT NULL AND modality IN ('${Modality.IMAGE.db}', '${Modality.AUDIO.db}')")
          db.run(
            "UPDATE files SET state = 'searchable', detail = ?, info = NULL, indexed_at = NULL WHERE state IN ('understood', 'partial') AND $HAS_STALE",
            WORDS_DONE,
          )
          val queued = db.long("SELECT COUNT(*) FROM files WHERE state IN ('new', 'searchable', 'partial') AND $HAS_STALE") ?: 0
          setMetaIn(db, Schema.Meta.REEMBED_TOTAL, queued.toString())
        } else {
          // Quick-look vectors come from another model and stay valid; they keep photos searchable until they are understood again.
          deleteFoldRows(db, "s.kind != 'name' AND s.modality != 'clip'")
          db.run("DELETE FROM segments WHERE kind != 'name' AND modality != 'clip'")
          db.run("UPDATE files SET state = 'searchable', detail = NULL, info = NULL, indexed_at = NULL WHERE state NOT IN ('skipped', 'new')")
        }
      }
      db.run("UPDATE files SET fingerprint = size || ':' || mtime || ':' || ?", fingerprint)
      db.run("INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", Schema.Meta.MODEL_FINGERPRINT, fingerprint)
    }
    old != null
  }

  /**
   * The progressive re-embed after a model upgrade ([ensureModelFingerprint] with `keepStale`): per kind, the files that still
   * hold a stale vector and wait to be read again, and how many files the upgrade queued in all. A file that failed or was
   * switched off is not waiting. Empty once every stale vector has been replaced.
   */
  fun reembedProgress(): ReembedProgress = cached("reembedProgress") { db ->
    val waiting = HashMap<FileKind, Int>()
    db.query("SELECT kind, COUNT(*) FROM files WHERE state IN ('new', 'searchable', 'partial') AND $HAS_STALE GROUP BY kind") {
      val kind = runCatching { FileKind.valueOf(it.getText(0)) }.getOrNull() ?: return@query
      waiting[kind] = it.getLong(1).toInt()
    }
    ReembedProgress(waiting, db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.REEMBED_TOTAL)?.toIntOrNull() ?: 0)
  }

  /**
   * The text model's own fingerprint, beside [ensureModelFingerprint] (which then names the image and audio space).
   * When only the text model changes (a language-tuned backbone trained to keep image and audio vectors where they
   * were, D4), photos and video frames keep their vectors: documents are queued again (their words and vectors stay
   * until then), and the text vectors of recordings and videos (transcripts, sound lines) are re-embedded in place from
   * their stored words, through [textToRedo] and [replaceTextVectors]. An index without the key records it and does
   * nothing. Returns (documents queued, segments to re-embed).
   */
  fun ensureTextFingerprint(fingerprint: String): Pair<Int, Int> = write { db ->
    val old = db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.TEXT_FINGERPRINT)
    if (old == fingerprint) return@write 0 to 0
    var docs = 0
    var segments = 0
    db.transaction {
      if (old != null) {
        val docWhere = "kind IN ('DOCUMENT', 'PDF') AND state IN ('understood', 'partial')"
        docs = (db.long("SELECT COUNT(*) FROM files WHERE $docWhere") ?: 0).toInt()
        db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $docWhere")
        // The lite profile embeds the text read from pictures (modality ocr_text): those pictures are read again too (OCR and
        // the quick-look model are fast). No standard-profile index has such rows.
        val pictureWhere = "state IN ('understood', 'partial') AND id IN (SELECT file FROM segments WHERE modality = 'ocr_text')"
        docs += (db.long("SELECT COUNT(*) FROM files WHERE $pictureWhere") ?: 0).toInt()
        db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $pictureWhere")
        val until = db.long("SELECT COALESCE(MAX(id), 0) FROM segments") ?: 0
        segments = (db.long("SELECT COUNT(*) $REDO_FROM", 0L, until) ?: 0).toInt()
        if (segments > 0) setMetaIn(db, Schema.Meta.TEXT_REDO, "0:$until")
      }
      setMetaIn(db, Schema.Meta.TEXT_FINGERPRINT, fingerprint)
    }
    docs to segments
  }

  /** The next text vectors to re-embed after a text-model change, oldest first: (segment, file, words). */
  fun textToRedo(limit: Int): List<TextToRedo> = read { db ->
    val range = db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.TEXT_REDO) ?: return@read emptyList()
    val (after, until) = range.split(':').map { it.toLong() }
    val out = ArrayList<TextToRedo>()
    db.query(
      "SELECT s.id, s.file, x.body $REDO_FROM ORDER BY s.id LIMIT ?", after, until, limit,
    ) { out += TextToRedo(it.getLong(0), it.getLong(1), if (it.isNull(2)) "" else it.getText(2)) }
    out
  }

  /** Stores re-embedded text vectors and moves the redo past `through`; the redo ends when nothing is left. */
  fun replaceTextVectors(vectors: List<Pair<Long, FloatArray>>, through: Long) = write { db ->
    db.transaction {
      for ((id, v) in vectors) {
        require(v.size == dim) { "vector has ${v.size} dimensions, index uses $dim" }
        db.run("UPDATE segments SET vec = ? WHERE id = ?", Fp16.toBlob(v), id)
      }
      val range = db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.TEXT_REDO)
      if (range != null) {
        val until = range.substringAfter(':').toLong()
        val left = db.long("SELECT COUNT(*) $REDO_FROM", through, until) ?: 0
        if (left == 0L) db.run("DELETE FROM meta WHERE key = ?", Schema.Meta.TEXT_REDO)
        else setMetaIn(db, Schema.Meta.TEXT_REDO, "$through:$until")
      }
    }
  }

  // ---- crawl ---------------------------------------------------------------------------------------------------

  data class UpsertResult(
    val added: Int = 0, val changed: Int = 0, val unchanged: Int = 0, val skipped: Int = 0,
    /** Files that were searchable and now are not (their folder was switched off or excluded): the engine drops their vectors from memory. */
    val newlySkipped: List<Long> = emptyList(),
    /** Files whose content changed: their segments (and vectors) were deleted here, so the engine drops the old vectors from memory too. */
    val reset: List<Long> = emptyList(),
  ) {
    operator fun plus(o: UpsertResult) = UpsertResult(added + o.added, changed + o.changed, unchanged + o.unchanged, skipped + o.skipped, newlySkipped + o.newlySkipped, reset + o.reset)
  }

  /**
   * Adds or updates files from a crawl, one transaction per call (the crawler sends batches). A new file gets its
   * name into the keyword index at once, so it is findable by name within minutes. A file whose size or date changed
   * loses what was extracted from it and is queued again; a file that only moved or was renamed keeps its vectors.
   * Skipped files are recorded with the reason but not made searchable.
   */
  fun upsertFromCrawl(records: List<CrawlRecord>): UpsertResult = write { db ->
    var result = UpsertResult()
    val rulesBefore = rules
    val dirtyBefore = rulesDirty
    try {
      db.transaction {
        val nowMs = provenNow(db, records.filter { it.skipReason == null })
        for (r in records) result += upsertOne(db, r, nowMs)
        syncRulesFingerprintIfTracked(db, rulesBefore, rules)
      }
    } catch (t: Throwable) {
      rules = rulesBefore
      rulesDirty = dirtyBefore
      throw t
    }
    result
  }

  /**
   * The "now" the recent-first priority counts from: the clock, unless the files prove it behind ([ClockSense]). The files being added
   * ([batch]) count as evidence with what the index already holds, so the first batches of a crawl on a phone with a wrong clock are
   * judged too; a file in both counts once (the batch's date wins), so a re-crawl cannot make one odd file look like three.
   * A right clock gives `clock()` itself.
   */
  private fun provenNow(db: Db, batch: List<CrawlRecord>): Long {
    val clockMs = clock()
    val dates = HashMap<Pair<String, Long>, Long>()
    db.query(
      "SELECT volume, mediastore_id, date_ms FROM files WHERE state != 'skipped' AND date_ms <= ? ORDER BY date_ms DESC LIMIT ?",
      ClockSense.ceiling(clockMs), ClockSense.EVIDENCE_FILES,
    ) { dates[it.getText(0) to it.getLong(1)] = it.getLong(2) }
    for (r in batch) dates[r.volume to r.mediaStoreId] = if (r.dateMillis > 0) r.dateMillis else r.modifiedMillis
    return ClockSense.nowMs(clockMs, dates.values)
  }

  /**
   * The dates of the [limit] newest files (not skipped) dated no later than [notAfterMs], newest first: what [ClockSense] weighs against
   * the phone's clock. Junk dates far in the future are left out by [notAfterMs] ([ClockSense.ceiling]). An index scan, so it is cheap.
   */
  fun newestDates(limit: Int, notAfterMs: Long): List<Long> = read { db ->
    val out = ArrayList<Long>(limit)
    db.query("SELECT date_ms FROM files WHERE state != 'skipped' AND date_ms <= ? ORDER BY date_ms DESC LIMIT ?", notAfterMs, limit) { out += it.getLong(0) }
    out
  }

  private fun fingerprintOf(r: CrawlRecord) = "${r.sizeBytes}:${r.modifiedMillis}:$modelFingerprint"

  private fun upsertOne(db: Db, r: CrawlRecord, nowMs: Long): UpsertResult {
    val skipped = r.skipReason != null
    var id = -1L; var oldFp = ""; var oldState = FileState.NEW; var oldRel = ""; var oldName = ""; var oldDate = 0L; var oldKind = ""
    db.query("SELECT id, fingerprint, state, rel_path, name, date_ms, kind FROM files WHERE volume = ? AND mediastore_id = ?", r.volume, r.mediaStoreId) {
      id = it.getLong(0); oldFp = it.getText(1); oldState = FileState.of(it.getText(2)); oldRel = it.getText(3); oldName = it.getText(4); oldDate = it.getLong(5); oldKind = it.getText(6)
    }
    val date = if (r.dateMillis > 0) r.dateMillis else r.modifiedMillis
    val fp = fingerprintOf(r)
    val state = if (skipped) FileState.SKIPPED else FileState.SEARCHABLE
    if (id < 0) {
      db.run(
        """
        INSERT INTO files(volume, mediastore_id, uri, rel_path, name, kind, mime, size, mtime, width, height, duration_ms, pages,
                          state, detail, fingerprint, priority, sensitive, date_ms)
        VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        r.volume, r.mediaStoreId, r.uri, r.relativePath, r.name, r.kind.name, r.mimeType, r.sizeBytes, r.modifiedMillis,
        r.width, r.height, r.durationMs, r.pageCount, state.db, r.skipReason, fp, Schema.priority(r.kind, r.modifiedMillis, nowMs),
        flagsFor(r), date,
      )
      id = db.lastInsertId()
      if (!skipped) addName(db, id, r)
      return if (skipped) UpsertResult(skipped = 1) else UpsertResult(added = 1)
    }
    val sameContent = oldFp == fp && (oldState == FileState.SKIPPED) == skipped
    if (sameContent) {
      // Same bytes, but the rules now call it something else (xlsx, pptx, epub and csv were name-only OTHER files before the
      // office readers): it keeps its name entry and is queued to be read as what it is now.
      if (!skipped && oldKind != r.kind.name) {
        db.run(
          "UPDATE files SET uri = ?, rel_path = ?, name = ?, kind = ?, mime = ?, state = ?, detail = NULL, priority = ?, indexed_at = NULL WHERE id = ?",
          r.uri, r.relativePath, r.name, r.kind.name, r.mimeType, state.db, Schema.priority(r.kind, r.modifiedMillis, nowMs), id,
        )
        return UpsertResult(changed = 1)
      }
      if (oldRel == r.relativePath && oldName == r.name) {
        // Same bytes: only the shown date may have changed (the migration to date_ms re-reads every row for the capture dates).
        if (oldDate != date) db.run("UPDATE files SET date_ms = ? WHERE id = ?", date, id)
        return UpsertResult(unchanged = 1, skipped = if (skipped) 1 else 0)
      }
      // Moved or renamed: same bytes, so keep the vectors and only fix the name.
      // A move can carry a file into or out of a private folder, so the flags are worked out again.
      db.run(
        "UPDATE files SET uri = ?, rel_path = ?, name = ?, sensitive = ?, date_ms = ? WHERE id = ?",
        r.uri, r.relativePath, r.name, flagsFor(r, oldRel, oldName), date, id,
      )
      if (!skipped) {
        deleteFoldRows(db, "s.file = ? AND s.kind = 'name'", id)
        db.run("DELETE FROM segments WHERE file = ? AND kind = 'name'", id)
        addName(db, id, r)
      }
      return UpsertResult(changed = 1, skipped = if (skipped) 1 else 0)
    }
    // Changed (or skip status flipped): forget what was read, start again from the name. Deleting the segments takes
    // the vectors with them and, through the trigger, the words; a file turned off here is gone from search at once.
    deleteFoldRows(db, "s.file = ?", id)
    db.run("DELETE FROM segments WHERE file = ?", id)
    db.run(
      """
      UPDATE files SET uri = ?, rel_path = ?, name = ?, kind = ?, mime = ?, size = ?, mtime = ?, width = ?, height = ?,
        duration_ms = ?, pages = ?, state = ?, detail = ?, fingerprint = ?, priority = ?, info = NULL, indexed_at = NULL,
        looks_private = NULL, sensitive = ?, date_ms = ?
      WHERE id = ?
      """,
      r.uri, r.relativePath, r.name, r.kind.name, r.mimeType, r.sizeBytes, r.modifiedMillis, r.width, r.height,
      r.durationMs, r.pageCount, state.db, r.skipReason, fp, Schema.priority(r.kind, r.modifiedMillis, nowMs),
      flagsFor(r, oldRel, oldName), date, id,
    )
    if (!skipped) addName(db, id, r)
    return UpsertResult(changed = 1, skipped = if (skipped) 1 else 0, newlySkipped = if (skipped && oldState != FileState.SKIPPED) listOf(id) else emptyList(), reset = listOf(id))
  }

  /**
   * The paused crawl's only write ([Crawler.sync] with `pruneOnly`): files the index already holds that a skip rule now
   * covers (a folder the person skipped, a new `.nomedia`) lose what was read from them, as a normal crawl would do.
   * Records for files the index doesn't hold, or holds as skipped already, are ignored: nothing is added.
   */
  fun forgetNowSkipped(records: List<CrawlRecord>): UpsertResult = write { db ->
    var result = UpsertResult()
    val rulesBefore = rules
    val dirtyBefore = rulesDirty
    try {
      db.transaction {
        for (r in records) {
          if (r.skipReason == null) continue
          val state = db.text("SELECT state FROM files WHERE volume = ? AND mediastore_id = ?", r.volume, r.mediaStoreId) ?: continue
          if (FileState.of(state) == FileState.SKIPPED) continue
          result += upsertOne(db, r, clock())   // a skipped file's priority is not used
        }
        syncRulesFingerprintIfTracked(db, rulesBefore, rules)
      }
    } catch (t: Throwable) {
      rules = rulesBefore
      rulesDirty = dirtyBefore
      throw t
    }
    result
  }

  /** The name segment: file name in the `name` column (weighted up), the folders as low-weight words in `body`. */
  private fun addName(db: Db, fileId: Long, r: CrawlRecord) {
    db.run("INSERT INTO segments(file, kind, modality) VALUES(?, 'name', 'none')", fileId)
    val segment = db.lastInsertId()
    val cleanName = HighlightMarkers.stripControlMarkers(r.name)
    val cleanPath = HighlightMarkers.stripControlMarkers(r.relativePath.trim('/').replace('/', ' '))
    db.run("INSERT INTO fts(rowid, name, body) VALUES(?, ?, ?)", segment, cleanName, cleanPath)
    val fold = ScriptNormalizer.buildSparseFold(cleanName, cleanPath)
    if (fold.isNotEmpty()) db.run("INSERT INTO fts_fold(rowid, fold) VALUES(?, ?)", segment, fold)
  }

  /**
   * Explicitly deletes matching rows from contentless `fts_fold` BEFORE deleting their `segments`/`files` rows.
   * Recomputes the sparse fold from `fts` and invokes SQLite FTS5's standard `'delete'` command so `secure-delete=1`
   * immediately scrubs every posting list with 0 raw byte leakage (avoiding `contentless_delete=1` residual leaks).
   */
  private fun deleteFoldRows(db: Db, whereClause: String, vararg args: Any?) {
    val rows = ArrayList<Triple<Long, String, String>>()
    // Join `fts_fold_docsize` so we only issue FTS5 contentless `'delete'` for rowids actually present in
    // `fts_fold`; issuing `'delete'` on an unbackfilled v9->v10 rowid raises SQLITE_CORRUPT_VTAB (error 11).
    db.query(
      "SELECT f.rowid, COALESCE(f.name, ''), COALESCE(f.body, '') FROM fts f JOIN segments s ON s.id = f.rowid JOIN fts_fold_docsize fd ON fd.id = f.rowid WHERE $whereClause",
      *args,
    ) {
      rows += Triple(it.getLong(0), it.getText(1), it.getText(2))
    }
    for ((rowid, name, body) in rows) {
      val fold = ScriptNormalizer.buildSparseFold(name, body)
      if (fold.isNotEmpty()) {
        db.run("INSERT INTO fts_fold(fts_fold, rowid, fold) VALUES('delete', ?, ?)", rowid, fold)
      }
    }
  }

  /**
   * Non-blocking background backfill for `fts_fold` after a v9 -> v10 schema upgrade.
   * Processes up to [limit] `fts` rows past [Schema.Meta.FTS_FOLD_CURSOR] in one transaction and clears
   * the cursor once caught up. Returns the number of rows scanned (0 when no backfill is pending).
   */
  fun backfillFoldBatch(limit: Int = 500): Int = write { db ->
    val cursor = db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.FTS_FOLD_CURSOR)?.toLongOrNull() ?: return@write 0
    val rows = ArrayList<Triple<Long, String, String>>()
    db.query(
      "SELECT c.id, COALESCE(c.c0, ''), COALESCE(c.c1, '') FROM fts_content c WHERE c.id > ? ORDER BY c.id LIMIT ?",
      cursor, limit,
    ) {
      rows += Triple(it.getLong(0), it.getText(1), it.getText(2))
    }
    val existingFold = HashSet<Long>()
    if (rows.isNotEmpty()) {
      db.query(
        "SELECT id FROM fts_fold_docsize WHERE id >= ? AND id <= ?",
        rows.first().first, rows.last().first,
      ) { existingFold += it.getLong(0) }
    }
    db.transaction {
      var lastId = cursor
      for ((rowid, name, body) in rows) {
        if (rowid !in existingFold) {
          val fold = ScriptNormalizer.buildSparseFold(name, body)
          if (fold.isNotEmpty()) db.run("INSERT INTO fts_fold(rowid, fold) VALUES(?, ?)", rowid, fold)
        }
        lastId = rowid
      }
      if (rows.size < limit) {
        db.run("DELETE FROM meta WHERE key = ?", Schema.Meta.FTS_FOLD_CURSOR)
      } else {
        setMetaIn(db, Schema.Meta.FTS_FOLD_CURSOR, lastId.toString())
      }
    }
    rows.size
  }

  /**
   * Removes files (and, through the cascade, their segments and words). Returns how many existed.
   *
   * Deleted means gone from the file too: secure_delete zeroes the freed rows, FTS5's secure-delete takes the words out
   * of its index at once, and a truncating checkpoint empties the write-ahead log, which would otherwise keep old copies
   * of the pages until they were overwritten (the research notes, "Deleted files").
   */
  fun markDeleted(fileIds: Collection<Long>, checkpoint: Boolean = true): Int = write { db ->
    var n = 0
    db.transaction {
      for (id in fileIds) {
        deleteFoldRows(db, "s.file = ?", id)
        db.run("DELETE FROM files WHERE id = ?", id)
        n += (db.long("SELECT changes()") ?: 0L).toInt()   // the file row only: the cascade's rows are not counted
      }
    }
    if (n > 0 && checkpoint) truncateWal(db)
    n
  }

  /** Copies the write-ahead log into the database and empties it. Best effort: a reader mid-query makes it a no-op. */
  private fun truncateWal(db: Db) {
    runCatching { db.query("PRAGMA wal_checkpoint(TRUNCATE)") { } }
  }

  /** MediaStore ids this store holds for [volume], for the crawler's periodic diff (deletes cannot be queried). */
  fun knownMediaStoreIds(volume: String): Map<Long, Long> = read { db ->
    val out = HashMap<Long, Long>()
    db.query("SELECT mediastore_id, id FROM files WHERE volume = ?", volume) { out[it.getLong(0)] = it.getLong(1) }
    out
  }

  /** Deletes every file of [volume] whose MediaStore id is no longer present. Returns the deleted file ids. */
  fun deleteMissing(volume: String, present: Set<Long>): List<Long> {
    val gone = knownMediaStoreIds(volume).filterKeys { it !in present }.values.toList()
    markDeleted(gone)
    return gone
  }

  // ---- privacy -------------------------------------------------------------------------------------------------

  /**
   * Takes the person's privacy marks and brings every row in line with them. Only rows whose flags change are written,
   * and when [newRules] matches the stored [Schema.Meta.RULES_FINGERPRINT] this short-circuits in O(1) without scanning
   * `files` or writing to disk. Returns how many rows changed. The marks live in the settings, so this runs again after
   * "Delete index" or a rebuild, and nothing marked becomes findable by accident.
   */
  fun applyRules(newRules: PrivacyRules): Int = writeLock.withLock {
    val fp = rulesFingerprint(newRules)
    if (writer.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.RULES_FINGERPRINT) == fp) {
      rules = newRules
      rulesDirty = false
      return@withLock 0
    }
    markDirty()
    try {
      val pending = ArrayList<Pair<Long, Int>>()
      var learned = newRules
      writer.query("SELECT id, volume, mediastore_id, rel_path, sensitive, name FROM files") {
        val want = newRules.flagsFor(it.getText(1), it.getLong(2), it.getText(3), it.getText(5))
        if (want != it.getLong(4).toInt()) pending += it.getLong(0) to want
        // A marked file found under a new MediaStore id keeps its mark: remember the new id too.
        learned = learned.learn(it.getText(1), it.getLong(2), it.getText(3), it.getText(5))
      }
      val learnedFp = if (learned === newRules) fp else rulesFingerprint(learned)
      writer.transaction {
        for ((id, flags) in pending) writer.run("UPDATE files SET sensitive = ? WHERE id = ?", flags, id)
        setMetaIn(writer, Schema.Meta.RULES_FINGERPRINT, learnedFp)
      }
      rules = learned
      rulesDirty = learned != newRules
      pending.size
    } finally {
      changes.incrementAndGet()
    }
  }

  /**
   * Marks or unmarks one file by hand. Returns the rules now in force (the engine keeps `markedFiles` in the settings), or null
   * when the file is gone. A file in a private folder stays hidden after being unmarked; only the folder mark lifts that.
   */
  fun setMarked(fileId: Long, on: Boolean): PrivacyRules? = write { db ->
    var found = false; var volume = ""; var msId = 0L; var rel = ""; var name = ""
    db.query("SELECT volume, mediastore_id, rel_path, name FROM files WHERE id = ?", fileId) {
      found = true; volume = it.getText(0); msId = it.getLong(1); rel = it.getText(2); name = it.getText(3)
    }
    if (!found) return@write null
    val rulesBefore = rules
    val updated = if (on) rulesBefore.withMark(volume, msId, rel, name) else rulesBefore.withoutMark(volume, msId, rel, name)
    db.transaction {
      db.run("UPDATE files SET sensitive = ? WHERE id = ?", updated.flagsFor(volume, msId, rel, name), fileId)
      syncRulesFingerprintIfTracked(db, rulesBefore, updated)
    }
    rules = updated
    rulesDirty = false
    updated
  }

  /** Advances [Schema.Meta.RULES_FINGERPRINT] when the store was already synced to [before] and mutated inline to [after]. */
  private fun syncRulesFingerprintIfTracked(db: Db, before: PrivacyRules, after: PrivacyRules) {
    if (after == before) return
    val current = db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.RULES_FINGERPRINT) ?: return
    if (current == rulesFingerprint(before)) {
      setMetaIn(db, Schema.Meta.RULES_FINGERPRINT, rulesFingerprint(after))
    }
  }

  /** The flags this crawled file gets; also lets the rules learn its new id or path ([PrivacyRules.learn]). */
  private fun flagsFor(r: CrawlRecord, oldRel: String? = null, oldName: String? = null): Int {
    val before = rules
    val after = before.learn(r.volume, r.mediaStoreId, r.relativePath, r.name, oldRel, oldName)
    if (after !== before) { rules = after; rulesDirty = true }
    return after.flagsFor(r.volume, r.mediaStoreId, r.relativePath, r.name)
  }

  /**
   * The rules, but only when a crawl or rule-apply taught them something new (a marked file's new id, or its new name) that the
   * settings do not hold yet. The engine saves them, then this returns null until the next change.
   */
  fun takeLearnedRules(): PrivacyRules? = writeLock.withLock {
    if (rulesDirty) {
      rulesDirty = false
      rules
    } else {
      null
    }
  }

  /** Whether one file carries any sensitive flag. The index sheet uses it to avoid naming the file being read. */
  fun isSensitive(fileId: Long): Boolean = read { (it.long("SELECT sensitive FROM files WHERE id = ?", fileId) ?: 0L) != 0L }

  /** How many files carry a sensitive flag (all kinds), for the settings line. */
  fun sensitiveCount(): Int = read { (it.long("SELECT COUNT(*) FROM files WHERE sensitive != 0 AND state != 'skipped'") ?: 0).toInt() }

  // ---- work queue ----------------------------------------------------------------------------------------------

  /**
   * Gives rows saved by an older build the recent-first priority ([Schema.priority]), once per scheme: the crawl only sets
   * priority when a file is added or changes, so without this an existing install would keep its kind-only order for
   * the whole backlog. Rows set to -1 by [prioritize] keep it. Returns the rows changed (0 when already done).
   */
  fun reprioritiseOnce(): Int = write { db ->
    if (db.text("SELECT value FROM meta WHERE key = ?", PRIORITY_SCHEME_KEY) == PRIORITY_SCHEME) return@write 0
    val byKind = FileKind.entries.joinToString(" ") { "WHEN '${it.name}' THEN ${1 + Schema.kindPriority(it)}" }
    val cutoff = provenNow(db, emptyList()) - Schema.RECENT_MS
    var n = 0
    db.transaction {
      n = (db.long("SELECT COUNT(*) FROM files WHERE priority >= 0") ?: 0).toInt()
      db.run("UPDATE files SET priority = CASE WHEN mtime >= ? THEN 0 ELSE CASE kind $byKind ELSE 10 END END WHERE priority >= 0", cutoff)
      setMetaIn(db, PRIORITY_SCHEME_KEY, PRIORITY_SCHEME)
    }
    n
  }

  /**
   * Files waiting to be understood, in the order people look for things ([Schema.QUEUE_ORDER]): files from the last
   * [Schema.RECENT_DAYS] days first (newest day first, cheap screenshots and small documents ahead of photos within a day),
   * then the older backlog (small documents, screenshots, photos, long documents, videos, audio), newest first within each. [includePartial] adds long files that were read in part, for the
   * later pass that runs once nothing else is waiting.
   */
  fun nextPending(limit: Int, kinds: Set<FileKind>, includePartial: Boolean = false): List<PendingFile> = read { db ->
    if (kinds.isEmpty()) return@read emptyList()
    val states = if (includePartial) "'new','searchable','partial'" else "'new','searchable'"
    val out = ArrayList<PendingFile>()
    db.query(
      "SELECT $FILE_COLUMNS, state, detail FROM files WHERE state IN ($states) AND kind IN (${kindList(kinds)}) ORDER BY ${Schema.QUEUE_ORDER}, mtime DESC, id LIMIT ?",
      limit,
    ) { out += PendingFile(fileOf(it), FileState.of(it.getText(12)), it.textOrNull(13)) }
    out
  }

  /**
   * Where "the backlog" ends: the id of the newest file known when the first crawl finished. Files with a higher id arrived
   * since, and are "new" (IndexPolicy: they get full quality at once on battery, a few at a time). Set once, then fixed;
   * an index with no files yet has none (returns 0 and stores nothing, so the first crawl that finds files sets it).
   */
  fun backlogMark(): Long = write { db ->
    db.text("SELECT value FROM meta WHERE key = ?", BACKLOG_MARK)?.toLongOrNull()?.let { return@write it }
    val newest = db.long("SELECT MAX(id) FROM files") ?: 0L
    if (newest > 0) setMetaIn(db, BACKLOG_MARK, newest.toString())
    newest
  }

  /** Files that arrived after [afterId] (see [backlogMark]) and still wait for full quality, the kinds that are cheap enough, newest first. */
  fun nextNewPending(
    limit: Int, kinds: Set<FileKind>, afterId: Long, maxVideoBytes: Long = Long.MAX_VALUE, maxAudioBytes: Long = Long.MAX_VALUE,
  ): List<PendingFile> = read { db ->
    if (kinds.isEmpty() || afterId <= 0) return@read emptyList()
    val out = ArrayList<PendingFile>()
    // A video or recording longer than the caps (judged by size) is not "new work on battery": it waits for the charger.
    db.query(
      "SELECT $FILE_COLUMNS, state, detail FROM files WHERE state IN ('new','searchable') AND id > ? AND kind IN (${kindList(kinds)}) " +
        "AND (kind != 'VIDEO' OR size <= ?) AND (kind != 'AUDIO' OR size <= ?) ORDER BY priority, mtime DESC, id LIMIT ?",
      afterId, maxVideoBytes, maxAudioBytes, limit,
    ) { out += PendingFile(fileOf(it), FileState.of(it.getText(12)), it.textOrNull(13)) }
    out
  }

  /** Long files read in part, waiting for their later steps. */
  fun nextPartial(limit: Int, kinds: Set<FileKind>): List<PendingFile> = read { db ->
    if (kinds.isEmpty()) return@read emptyList()
    val out = ArrayList<PendingFile>()
    db.query(
      "SELECT $FILE_COLUMNS, state, detail FROM files WHERE state = 'partial' AND kind IN (${kindList(kinds)}) ORDER BY priority, mtime DESC, id LIMIT ?",
      limit,
    ) { out += PendingFile(fileOf(it), FileState.of(it.getText(12)), it.textOrNull(13)) }
    out
  }

  /**
   * Files whose words aren't in yet: the fast pass (document text, text read from images) that runs before anything
   * is embedded, so a phone is searchable by its words within minutes. Marked done by detail = [WORDS_DONE].
   * Its own order ([Schema.WORDS_ORDER]): in the older backlog, documents' text before photos' OCR.
   */
  fun nextWithoutWords(limit: Int, kinds: Set<FileKind>): List<PendingFile> = read { db ->
    if (kinds.isEmpty()) return@read emptyList()
    val out = ArrayList<PendingFile>()
    db.query(
      "SELECT $FILE_COLUMNS, state, detail FROM files WHERE state IN ('new','searchable') AND detail IS NULL AND kind IN (${kindList(kinds)}) ORDER BY ${Schema.WORDS_ORDER}, mtime DESC, id LIMIT ?",
      limit,
    ) { out += PendingFile(fileOf(it), FileState.of(it.getText(12)), it.textOrNull(13)) }
    out
  }

  // ---- kill-loop breaker -----------------------------------------------------------------------------------------
  //
  // A file that makes the phone's low-memory killer (or a native crash) take the whole process down would be picked up again
  // by the restarted worker, forever. The worker marks the step it is reading (the file, and which step of it: a long video
  // is read a window at a time) and clears the mark when the step is over, however it went. A mark still there at the next
  // start means the process died inside that step. The mark carries the count of deaths, so the second death in the same step
  // ends it. Only deaths with memory pressure recorded during that attempt can label the file too large or skip a window.
  // Other repeated interruptions fail neutrally and wait for an app update, without discarding any windows.

  /** What [recoverInflight] did: [skippedWindow] true: only [step] was left out and the file goes on; false: the file was failed. */
  data class Recovery(val fileId: Long, val step: Int, val skippedWindow: Boolean, val detail: String? = null)

  @Volatile private var inflightActive = false

  /** Marks step [step] of [fileId] as the one being read. The death count survives only while it is the same step of the same file. */
  fun markInflight(fileId: Long, step: Int = 0, windowed: Boolean = false) = write { db ->
    val previous = inflight(db)?.takeIf { it.fileId == fileId && it.step == step }
    setMetaIn(db, INFLIGHT_KEY, Inflight(fileId, step, previous?.deaths ?: 0, windowed, false, previous?.memoryDeaths ?: 0).value)
    inflightActive = true
  }

  fun noteInflightMemoryPressure() {
    if (!inflightActive) return
    write { db ->
      if (!inflightActive) return@write
      val mark = inflight(db) ?: return@write
      if (!mark.memoryPressure) setMetaIn(db, INFLIGHT_KEY, mark.copy(memoryPressure = true).value)
    }
  }

  /** The worker is done with the step it marked (however that went): no process death happened inside it. */
  fun clearInflight() = write { db ->
    inflightActive = false
    db.run("DELETE FROM meta WHERE key = ?", INFLIGHT_KEY)
  }

  /**
   * Called when a worker starts. A mark left behind means the last process died inside that step: count it. At [maxDeaths]
   * the step is given up on (see above) and what was done is returned; below that it stays marked with the higher count and
   * gets another chance.
   */
  fun recoverInflight(maxDeaths: Int = 2): Recovery? = write { db ->
    inflightActive = false
    db.transaction {
      val mark = inflight(db) ?: return@transaction null
      val deaths = mark.deaths + 1
      val memoryDeaths = mark.memoryDeaths + if (mark.memoryPressure) 1 else 0
      if (deaths < maxDeaths) {
        setMetaIn(db, INFLIGHT_KEY, mark.copy(deaths = deaths, memoryPressure = false, memoryDeaths = memoryDeaths).value)
        return@transaction null
      }
      clearInflight()
      val memoryRelated = memoryDeaths >= maxDeaths
      val detail = db.text("SELECT detail FROM files WHERE id = ?", mark.fileId)
      val skipped = detail?.let { SKIPPED.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 0
      if (memoryRelated && mark.windowed && skipped < 1) {
        setState(mark.fileId, FileState.PARTIAL, "next=${mark.step + 1} skipped=${skipped + 1}")
        return@transaction Recovery(mark.fileId, mark.step, skippedWindow = true)
      }
      val failure = if (memoryRelated) TOO_LARGE_DETAIL else INTERRUPTED_DETAIL
      setState(mark.fileId, FileState.FAILED, failure)
      Recovery(mark.fileId, mark.step, skippedWindow = false, detail = failure)
    }
  }

  private data class Inflight(
    val fileId: Long, val step: Int, val deaths: Int, val windowed: Boolean, val memoryPressure: Boolean, val memoryDeaths: Int,
  ) {
    val value get() = "$fileId:$step:$deaths:${if (windowed) "w" else "f"}:${if (memoryPressure) "p" else "-"}:$memoryDeaths"
  }

  private fun inflight(db: Db): Inflight? {
    val parts = db.text("SELECT value FROM meta WHERE key = ?", INFLIGHT_KEY)?.split(':') ?: return null
    val id = parts.getOrNull(0)?.toLongOrNull() ?: return null
    return Inflight(id, parts.getOrNull(1)?.toIntOrNull() ?: 0, parts.getOrNull(2)?.toIntOrNull() ?: 0,
      parts.getOrNull(3) == "w", parts.getOrNull(4) == "p", parts.getOrNull(5)?.toIntOrNull() ?: 0)
  }

  /**
   * Trawl Go: files of every kind except [readable] have nothing more to learn (no model reads videos or sound files), so they
   * finish as they are, found by their names. Returns how many were finished.
   */
  fun finishNameOnly(readable: Set<FileKind>): Int = write { db ->
    val where = "state IN ('new','searchable') AND kind NOT IN (${kindList(readable)})"
    val n = (db.long("SELECT COUNT(*) FROM files WHERE $where") ?: 0).toInt()
    if (n > 0) db.run("UPDATE files SET state = 'understood', detail = ?, indexed_at = ? WHERE $where", NAME_ONLY, System.currentTimeMillis())
    n
  }

  /**
   * Gives failed files another go: after an app update, a failure may have been the old build's bug (a model that
   * wouldn't load failed 38 documents in seconds once). They restart from the words pass. Returns how many.
   */
  fun retryFailed(): Int = write { db ->
    val n = (db.long("SELECT COUNT(*) FROM files WHERE state = 'failed'") ?: 0).toInt()
    if (n > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE state = 'failed'")
    n
  }

  fun retryFailedAfterUpdate(build: String): Int = write { db ->
    db.transaction {
      if (db.text("SELECT value FROM meta WHERE key = ?", RETRY_KEY) == build) return@transaction 0
      val count = retryFailed()
      setMetaIn(db, RETRY_KEY, build)
      count
    }
  }

  fun retryTimedOut(): Int = write { db ->
    val where = "state = 'failed' AND detail = 'took too long'"
    val count = (db.long("SELECT COUNT(*) FROM files WHERE $where") ?: 0).toInt()
    if (count > 0) db.run("UPDATE files SET state = 'partial', detail = 'next=0 timeouts=1' WHERE $where")
    count
  }

  /**
   * Files understood while the speech models were missing (FileProcessor notes it in the detail): once the models are in,
   * they go back in the queue so their soundtrack gets read. Their frames stay searchable meanwhile.
   */
  fun retryMissingSpeech(): Int = write { db ->
    val where = "state = 'understood' AND detail LIKE '%$SPEECH_MISSING%'"
    val n = (db.long("SELECT COUNT(*) FROM files WHERE $where") ?: 0).toInt()
    if (n > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $where")
    n
  }

  /**
   * Files whose speech was judged by an older language gate ([com.craneai.findr.engine.SpeechLanguageGate.VERSION]; FileProcessor writes the
   * verdict in the detail, "N speech pieces" or "speech not English ..."): they go back in the queue so the current rule decides again.
   * Their words and vectors stay searchable until they are read again. Returns how many.
   */
  fun requeueSpeechJudgedAgain(): Int = write { db ->
    val where = "kind IN ('VIDEO', 'AUDIO') AND state IN ('understood', 'partial') AND " +
      "(detail LIKE '%${com.craneai.findr.engine.SpeechLanguageGate.NOTE_ENGLISH}%' OR detail LIKE '%${com.craneai.findr.engine.SpeechLanguageGate.NOTE_NOT_ENGLISH}%')"
    val n = (db.long("SELECT COUNT(*) FROM files WHERE $where") ?: 0).toInt()
    if (n > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $where")
    n
  }

  /**
   * The lite profile's pictures and videos read while the quick-look model was missing or off (detail [QUICK_MISSING]): once
   * it can run, they go back in the queue for their picture vectors. Their words and OCR vectors stay searchable meanwhile.
   */
  fun retryMissingQuick(): Int = write { db ->
    val where = "state = 'understood' AND detail LIKE '%$QUICK_MISSING%'"
    val n = (db.long("SELECT COUNT(*) FROM files WHERE $where") ?: 0).toInt()
    if (n > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $where")
    n
  }

  /**
   * Recordings without an audio vector go back in the queue when "Deeper sound search" turns on: left with only their name
   * ([AUDIO_OFF], or "speech models missing" on a long one), or read for speech and sound labels only (a long file, or any file
   * while speech to text worked). Reading again replaces their words, and the deeper switch adds the sound windows. A recording
   * that already has its audio windows (a short one read without speech models) stays as it is.
   */
  fun retryAudioOff(): Int = write { db ->
    val where = "kind = 'AUDIO' AND state = 'understood' AND NOT EXISTS (SELECT 1 FROM segments s WHERE s.file = files.id AND s.kind = '${SegmentKind.AUDIO.db}')"
    val n = (db.long("SELECT COUNT(*) FROM files WHERE $where") ?: 0).toInt()
    if (n > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $where")
    n
  }

  /**
   * Files of these kinds that were read (in full or in part) go back in the queue, keeping their words and vectors
   * until they are read again. For when the way they are read changes: a part-read document's later steps embed the
   * chunks its first step stored, so a fixed extractor would otherwise never reach it.
   */
  fun requeueRead(
    kinds: Collection<com.craneai.findr.core.FileKind>,
    extensions: Collection<String> = emptyList(),   // limit to these name endings (or a mime type starting `mimePrefix`)
    mimePrefix: String? = null,
    detailLacks: String? = null,                    // only files whose detail doesn't mention this (e.g. never read for speech)
  ): Int = write { db ->
    if (kinds.isEmpty()) return@write 0
    val inKinds = kinds.joinToString(",") { "'${it.name}'" }
    val args = extensions.map { "%.${it.lowercase()}" } + listOfNotNull(mimePrefix?.let { "$it%" })
    val which = if (args.isEmpty()) "" else " AND (" + (extensions.map { "lower(name) LIKE ?" } +
      listOfNotNull(mimePrefix?.let { "mime LIKE ?" })).joinToString(" OR ") + ")"
    val lacks = if (detailLacks == null) "" else " AND (detail IS NULL OR detail NOT LIKE ?)"
    val all = args + listOfNotNull(detailLacks?.let { "%$it%" })
    val where = "kind IN ($inKinds) AND state IN ('understood', 'partial')$which$lacks"
    val n = (db.long("SELECT COUNT(*) FROM files WHERE $where", *all.toTypedArray()) ?: 0).toInt()
    if (n > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $where", *all.toTypedArray())
    n
  }

  /** Moves files to the front of the queue (the user is looking at them). */
  fun prioritize(fileIds: Collection<Long>) = write { db ->
    db.transaction { for (id in fileIds) db.run("UPDATE files SET priority = -1 WHERE id = ? AND state IN ('new','searchable','partial')", id) }
  }

  fun setState(fileId: Long, state: FileState, detail: String? = null) = write { db ->
    // A worker that was mid-file when the file was switched off must not bring it back: only a crawl un-skips a file.
    val guard = if (state == FileState.SKIPPED) "" else " AND state != 'skipped'"
    db.run("UPDATE files SET state = ?, detail = ?, indexed_at = ? WHERE id = ?$guard", state.db, detail, System.currentTimeMillis(), fileId)
  }

  /**
   * Saves what was read from a file and moves it to [newState], in one transaction: a crash or an exception leaves
   * the file exactly as it was. By default the file's earlier non-name segments are replaced; pass
   * `replace = false` to append (the later steps of a long file). Returns the new segment ids in input order,
   * which the engine hands to the vector index.
   *
   * A replace also drops the file's quick-look vector (EmbeddingGemma's own vectors supersede it, so the end state is
   * EmbeddingGemma's quality), unless [keepQuick]: the words pass, which adds no vectors, keeps it.
   */
  /** One file's segment write inside [saveSegmentsBatch]. */
  class SegmentBatchEntry(
    val fileId: Long,
    val segments: List<Segment>,
    val newState: FileState,
    val detail: String? = null,
    val replace: Boolean = true,
    val info: String? = null,
    val pageCount: Int? = null,
    val keepQuick: Boolean = false,
  )

  private class ExistingSegmentRow(
    val id: Long,
    val kind: String,
    val locStart: Long?,
    val locEnd: Long?,
    val marks: String?,
    val body: String?,
  )

  fun saveSegments(
    fileId: Long,
    segments: List<Segment>,
    newState: FileState,
    detail: String? = null,
    replace: Boolean = true,
    info: String? = null,
    pageCount: Int? = null,
    keepQuick: Boolean = false,
  ): LongArray = write { db ->
    val sidecarWrites = ArrayList<Pair<Long, ByteArray>>()
    val sidecarDeletes = ArrayList<Long>()
    val ids = db.transaction {
      saveSegmentsInTx(db, fileId, segments, newState, detail, replace, info, pageCount, keepQuick, sidecarWrites, sidecarDeletes)
    }
    if (sidecarDeletes.isNotEmpty()) fp16Sidecar?.removeAll(sidecarDeletes)
    if (sidecarWrites.isNotEmpty()) ensureSidecarForWrite().putAll(sidecarWrites)
    ids
  }

  /**
   * Saves segments for multiple files in ONE WAL transaction, amortizing SQLite commit overhead across bulk
   * indexing passes while applying the exact same in-place vector attach fast path as [saveSegments].
   */
  fun saveSegmentsBatch(entries: List<SegmentBatchEntry>): List<LongArray> {
    if (entries.isEmpty()) return emptyList()
    return write { db ->
      val sidecarWrites = ArrayList<Pair<Long, ByteArray>>()
      val sidecarDeletes = ArrayList<Long>()
      val out = db.transaction {
        entries.map { e ->
          saveSegmentsInTx(db, e.fileId, e.segments, e.newState, e.detail, e.replace, e.info, e.pageCount, e.keepQuick, sidecarWrites, sidecarDeletes)
        }
      }
      if (sidecarDeletes.isNotEmpty()) fp16Sidecar?.removeAll(sidecarDeletes)
      if (sidecarWrites.isNotEmpty()) ensureSidecarForWrite().putAll(sidecarWrites)
      out
    }
  }

  private fun saveSegmentsInTx(
    db: Db,
    fileId: Long,
    segments: List<Segment>,
    newState: FileState,
    detail: String?,
    replace: Boolean,
    info: String?,
    pageCount: Int?,
    keepQuick: Boolean,
    sidecarWrites: MutableList<Pair<Long, ByteArray>>? = null,
    sidecarDeletes: MutableList<Long>? = null,
  ): LongArray {
    val ids = LongArray(segments.size)
    // Turned off while this file was being read: save nothing (see setState).
    if (FileState.of(db.text("SELECT state FROM files WHERE id = ?", fileId)) == FileState.SKIPPED) return ids
    val useSidecar = storage.offloadFp16Sidecar && !storage.compactVectors
    var attachedInPlace = false
    if (replace && !useSidecar && !storage.compactVectors && !storage.writeCompressedText &&
      segments.isNotEmpty() && segments.none { it.kind == SegmentKind.NAME || it.kind == SegmentKind.SEES || it.modality == Modality.CLIP }
    ) {
      for (s in segments) {
        val vector = s.vector
        val modality = if (vector == null) Modality.NONE else s.modality.takeIf { it != Modality.NONE } ?: Modality.TEXT
        require(vector == null || vector.size == dimOf(modality)) { "vector has ${vector?.size} dimensions, $modality uses ${dimOf(modality)}" }
      }
      // Pass-2 in-place vector attach: when existing non-name/non-clip chunks match incoming text and layout
      // verbatim, UPDATE vec/modality/late in place instead of DELETE + re-INSERT. Avoids FTS5 secure-delete
      // posting-list rewrites on unchanged text (cuts Pass-2 WAL flash wear ~10x-27x while preserving
      // secure_delete=ON for real file deletions and firing vec_gen_update triggers identically).
      val existing = ArrayList<ExistingSegmentRow>(segments.size)
      db.query(
        "SELECT s.id, s.kind, s.loc_start, s.loc_end, s.marks, x.body " +
          "FROM segments s LEFT JOIN fts x ON x.rowid = s.id " +
          "WHERE s.file = ? AND s.kind != 'name' AND s.modality != 'clip' ORDER BY s.id",
        fileId,
      ) {
        existing += ExistingSegmentRow(
          it.getLong(0),
          it.getText(1),
          it.longOrNull(2),
          it.longOrNull(3),
          it.textOrNull(4),
          it.textOrNull(5),
        )
      }
      if (existing.size == segments.size && existing.indices.all { i ->
          val e = existing[i]
          val s = segments[i]
          val cleanBody = if (s.text.isNullOrBlank()) null else HighlightMarkers.stripControlMarkers(s.text)
          e.kind == s.kind.db && e.locStart == s.locStart && e.locEnd == s.locEnd && e.marks == s.marks && e.body == cleanBody
        }
      ) {
        if (!keepQuick) db.run("DELETE FROM segments WHERE file = ? AND modality = 'clip'", fileId)
        segments.forEachIndexed { i, s ->
          val vector = s.vector
          val modality = if (vector == null) Modality.NONE else s.modality.takeIf { it != Modality.NONE } ?: Modality.TEXT
          val rowId = existing[i].id
          db.run(
            "UPDATE segments SET modality = ?, late = ?, vec = ? WHERE id = ?",
            modality.db, s.late, vector?.let(Fp16::toBlob), rowId,
          )
          ids[i] = rowId
        }
        attachedInPlace = true
      }
    }
    if (!attachedInPlace) {
      if (replace) {
        val whereDel = "file = ? AND kind != 'name'" + if (keepQuick) " AND modality != 'clip'" else ""
        if (fp16Sidecar != null && sidecarDeletes != null) {
          val beforeDel = sidecarDeletes.size
          db.query("SELECT id FROM segments WHERE $whereDel AND modality != 'none'", fileId) { sidecarDeletes += it.getLong(0) }
          if (sidecarDeletes.size > beforeDel) bumpVecGen(db, quick = false)
        }
        val where = "s.file = ? AND s.kind != 'name'" + if (keepQuick) " AND s.modality != 'clip'" else ""
        deleteFoldRows(db, where, fileId)
        db.run("DELETE FROM segments WHERE $whereDel", fileId)
      }
      segments.forEachIndexed { i, s -> ids[i] = insertSegment(db, fileId, s, sidecarWrites, useSidecar) }
    }
    db.run(
      "UPDATE files SET state = ?, detail = ?, indexed_at = ?, info = COALESCE(?, info), pages = COALESCE(?, pages) WHERE id = ?",
      newState.db, detail, System.currentTimeMillis(), info, pageCount, fileId,
    )
    return ids
  }

  /** One segment row and its keyword/compressed-text row, inside the caller's transaction. Returns the segment id. */
  private fun insertSegment(
    db: Db,
    fileId: Long,
    s: Segment,
    sidecarWrites: MutableList<Pair<Long, ByteArray>>? = null,
    useSidecar: Boolean = storage.offloadFp16Sidecar && !storage.compactVectors,
  ): Long {
    val vector = s.vector
    require(s.kind != SegmentKind.SEES || (vector == null && s.modality == Modality.NONE && s.locStart == null && s.locEnd == null && s.marks == null))
    val modality = if (vector == null) Modality.NONE else s.modality.takeIf { it != Modality.NONE } ?: Modality.TEXT
    require(vector == null || vector.size == dimOf(modality)) { "vector has ${vector?.size} dimensions, $modality uses ${dimOf(modality)}" }
    val blob = vector?.let(Fp16::toBlob)
    val dbBlob = if (blob != null && !useSidecar && !storage.compactVectors) blob else null
    db.run(
      "INSERT INTO segments(file, kind, modality, loc_start, loc_end, late, vec, marks) VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
      fileId, s.kind.db, modality.db, s.locStart, s.locEnd, s.late, dbBlob, s.marks,
    )
    val id = db.lastInsertId()
    if (blob != null && dbBlob == null) {
      if (useSidecar) sidecarWrites?.add(id to blob)
      bumpVecGen(db, quick = modality == Modality.CLIP)
    }
    if (!s.text.isNullOrBlank()) {
      val clean = HighlightMarkers.stripControlMarkers(s.text)
      if (s.kind == SegmentKind.SEES) {
        db.run("INSERT INTO sees_fts(rowid, body) VALUES(?, ?)", id, clean)
      } else if (s.kind == SegmentKind.NAME) {
        db.run("INSERT INTO fts(rowid, name, body) VALUES(?, ?, '')", id, clean)
        val fold = ScriptNormalizer.buildSparseFold(clean, "")
        if (fold.isNotEmpty()) db.run("INSERT INTO fts_fold(rowid, fold) VALUES(?, ?)", id, fold)
      } else {
        db.run("INSERT INTO fts(rowid, name, body) VALUES(?, '', ?)", id, clean)
        val fold = ScriptNormalizer.buildSparseFold("", clean)
        if (fold.isNotEmpty()) db.run("INSERT INTO fts_fold(rowid, fold) VALUES(?, ?)", id, fold)
        if (storage.writeCompressedText && hasSegmentTextTable) {
          val dictId = ensureActiveDictInTx(db)
          val compressed = textCompressor.compress(clean, dictId)
          db.run("INSERT OR REPLACE INTO segment_text(segment_id, body_zstd) VALUES(?, ?)", id, compressed)
        }
      }
    }
    return id
  }

  fun nextOldSees(limit: Int): List<PendingFile> = read { db ->
    val out = ArrayList<PendingFile>()
    db.query("SELECT $FILE_COLUMNS, state, detail FROM files WHERE $OLD_SEES ORDER BY date_ms DESC, id LIMIT ?", limit) {
      out += PendingFile(fileOf(it), FileState.of(it.getText(12)), it.textOrNull(13))
    }
    out
  }

  fun seesFrames(fileId: Long): SeesCatchUp.Frames? = read { db ->
    val generation = db.long("SELECT value FROM meta WHERE key = ?", Schema.Meta.VEC_GEN) ?: 0L
    var fingerprint: String? = null
    var indexedAt: Long? = null
    db.query("SELECT fingerprint, indexed_at FROM files WHERE id = ? AND $OLD_SEES", fileId) {
      fingerprint = it.getText(0)
      indexedAt = it.longOrNull(1)
    }
    val readFingerprint = fingerprint ?: return@read null
    val frames = ArrayList<FloatArray>()
    db.query("SELECT vec FROM segments WHERE file = ? AND kind = 'frame' AND modality = 'image' AND vec IS NOT NULL AND late != ${Schema.Late.STALE} ORDER BY id", fileId) {
      frames += Fp16.blobToFloats(it.getBlob(0))
    }
    if (generation != (db.long("SELECT value FROM meta WHERE key = ?", Schema.Meta.VEC_GEN) ?: 0L)) return@read null
    SeesCatchUp.Frames(fileId, generation, readFingerprint, indexedAt, frames)
  }

  fun saveSeesCatchUp(frames: SeesCatchUp.Frames, line: String?): Boolean = write { db ->
    db.transaction {
      if (frames.generation != (db.long("SELECT value FROM meta WHERE key = ?", Schema.Meta.VEC_GEN) ?: 0L) ||
        (db.long("SELECT COUNT(*) FROM files WHERE id = ? AND fingerprint = ? AND indexed_at IS ? AND $OLD_SEES", frames.fileId, frames.fingerprint, frames.indexedAt) ?: 0L) == 0L) return@transaction false
      db.run("DELETE FROM segments WHERE file = ? AND kind = 'sees'", frames.fileId)
      if (!line.isNullOrBlank()) insertSegment(db, frames.fileId, Segment(SegmentKind.SEES, text = line))
      stampIn(db, frames.fileId, SeesCatchUp.KEY, SeesCatchUp.VERSION)
      true
    }
  }

  // ---- older videos (VideoCatchUp) ----------------------------------------------------------------------------

  /** Understood videos an earlier build read ([VideoCatchUp]: no stamp), newest first: the catch-up's queue. */
  fun nextOldVideos(limit: Int): List<PendingFile> = read { db ->
    val out = ArrayList<PendingFile>()
    db.query("SELECT $FILE_COLUMNS, state, detail FROM files WHERE $OLD_VIDEO ORDER BY date_ms DESC, id LIMIT ?", limit) {
      out += PendingFile(fileOf(it), FileState.of(it.getText(12)), it.textOrNull(13))
    }
    out
  }

  /** How many videos the catch-up has left, and their length in ms (a video with no known length counts 0). */
  fun oldVideosLeft(): Pair<Int, Long> = read { db ->
    var n = 0; var ms = 0L
    db.query("SELECT COUNT(*), COALESCE(SUM(duration_ms), 0) FROM files WHERE $OLD_VIDEO") { n = it.getLong(0).toInt(); ms = it.getLong(1) }
    n to ms
  }

  /** What a video holds before its catch-up: its picture rows, its words, line by line, and whether those words carry vectors. */
  fun videoRows(fileId: Long): VideoCatchUp.OldRows = read { db ->
    val frames = ArrayList<VideoCatchUp.FrameRow>()
    db.query("SELECT id, loc_start, loc_end, marks FROM segments WHERE file = ? AND kind = 'frame' AND loc_start IS NOT NULL ORDER BY id", fileId) {
      frames += VideoCatchUp.FrameRow(it.getLong(0), it.getLong(1), it.longOrNull(2), it.textOrNull(3))
    }
    val lines = ArrayList<String>()
    var vectors = false
    db.query("SELECT x.body, s.vec IS NOT NULL FROM segments s LEFT JOIN fts x ON x.rowid = s.id WHERE s.file = ? AND s.kind = 'ocr' ORDER BY s.id", fileId) {
      it.textOrNull(0)?.let { body -> lines += body.lines() }
      if (it.getLong(1) != 0L) vectors = true
    }
    VideoCatchUp.OldRows(frames, lines, vectors)
  }

  /**
   * Saves one video's catch-up in one transaction: the keyframe [marks] (segment id to mark) onto picture rows that have none, the
   * video's words as read today ([ocr]) in place of its old ones (beside them when [keepOld]), and the stamp. Nothing else of the file
   * is touched: not its picture vectors, speech, sounds or name, nor its state, detail or dates. False, with nothing written, when the
   * file was changed, switched off or read again since it was picked (that new read is today's already).
   */
  fun saveVideoCatchUp(fileId: Long, marks: Map<Long, String>, ocr: List<Segment>, keepOld: Boolean): Boolean = write { db ->
    require(ocr.all { it.kind == SegmentKind.OCR }) { "a catch-up writes words only" }
    db.transaction {
      if ((db.long("SELECT COUNT(*) FROM files WHERE id = ? AND $OLD_VIDEO", fileId) ?: 0L) == 0L) return@transaction false
      for ((id, mark) in marks) db.run("UPDATE segments SET marks = ? WHERE id = ? AND file = ? AND kind = 'frame' AND marks IS NULL", mark, id, fileId)
      if (!keepOld) {
        deleteFoldRows(db, "s.file = ? AND s.kind = 'ocr'", fileId)
        db.run("DELETE FROM segments WHERE file = ? AND kind = 'ocr'", fileId)
      }
      for (s in ocr) insertSegment(db, fileId, s)
      stampIn(db, fileId, VideoCatchUp.KEY, VideoCatchUp.VERSION)
      true
    }
  }

  /** The catch-up gives up on a video (it could not be read again, or took too long): it keeps the reading it has and leaves the queue. */
  fun stampVideo(fileId: Long) = write { db -> if ((db.long("SELECT COUNT(*) FROM files WHERE id = ? AND $OLD_VIDEO", fileId) ?: 0L) > 0L) stampIn(db, fileId, VideoCatchUp.KEY, VideoCatchUp.VERSION) }

  /**
   * Before a video's catch-up: notes it as in flight. False when the process already died inside this same video's catch-up
   * [maxDeaths] times; the video is then stamped as it is (it keeps its reading) so it can never hold the queue in a kill loop.
   */
  fun beginVideoCatchUp(fileId: Long, maxDeaths: Int = 2): Boolean = beginCatchUp(CATCHUP_INFLIGHT, fileId, maxDeaths) { stampVideo(fileId) }

  /** The video's catch-up is over, however it went: no process death happened inside it. */
  fun endVideoCatchUp() = setMeta(CATCHUP_INFLIGHT, null)

  /** The in-flight guard every catch-up shares: [giveUp] runs (stamping the file as it is) when the process already died inside this file [maxDeaths] times. */
  private fun beginCatchUp(key: String, fileId: Long, maxDeaths: Int, giveUp: () -> Unit): Boolean {
    val was = meta(key)?.split(':')
    val deaths = if (was?.getOrNull(0)?.toLongOrNull() == fileId) (was.getOrNull(1)?.toIntOrNull() ?: 0) + 1 else 0
    if (deaths >= maxDeaths) {
      giveUp()
      setMeta(key, null)
      return false
    }
    setMeta(key, "$fileId:$deaths")
    return true
  }

  /** Sets [key]'s stamp on one file, keeping its other stamps. */
  private fun stampIn(db: Db, fileId: Long, key: String, version: Int) {
    val now = db.text("SELECT info FROM files WHERE id = ?", fileId)
    db.run("UPDATE files SET info = ? WHERE id = ?", ReadingStamps.put(now, key, version), fileId)
  }

  // ---- older soundtracks (SoundtrackCatchUp) ------------------------------------------------------------------

  /**
   * The catch-up's queue: understood videos and recordings whose speech an earlier build read ([SoundtrackCatchUp]: no stamp) and,
   * while a speech pack is in use ([speechPackStamp]), those judged not English that were not read with it.
   */
  private fun oldSoundtrack(): String {
    val pack = speechPackStamp ?: return OLD_SOUNDTRACK
    return "$SOUNDTRACK_JUDGED AND (NOT (${ReadingStamps.sqlHas(SoundtrackCatchUp.KEY, SoundtrackCatchUp.VERSION)}) OR " +
      "(detail LIKE '%${com.craneai.findr.engine.SpeechLanguageGate.NOTE_NOT_ENGLISH}%' AND NOT (${ReadingStamps.sqlHas(SoundtrackCatchUp.PACK_KEY, pack)})))"
  }

  /** Sets the soundtrack stamps of one file: today's reading, and the speech pack in use when there is one. */
  private fun stampSoundtrackIn(db: Db, fileId: Long) {
    stampIn(db, fileId, SoundtrackCatchUp.KEY, SoundtrackCatchUp.VERSION)
    speechPackStamp?.let { pack ->
      val now = db.text("SELECT info FROM files WHERE id = ?", fileId)
      db.run("UPDATE files SET info = ? WHERE id = ?", ReadingStamps.put(now, SoundtrackCatchUp.PACK_KEY, pack), fileId)
    }
  }

  /** Understood videos and recordings the soundtrack catch-up has to read ([oldSoundtrack]), newest first, of [kinds]: its queue. */
  fun nextOldSoundtracks(limit: Int, kinds: Set<FileKind>): List<PendingFile> = read { db ->
    if (kinds.isEmpty()) return@read emptyList()
    val out = ArrayList<PendingFile>()
    val inList = kinds.joinToString(",") { "'${it.name}'" }
    db.query("SELECT $FILE_COLUMNS, state, detail FROM files WHERE ${oldSoundtrack()} AND kind IN ($inList) ORDER BY date_ms DESC, id LIMIT ?", limit) {
      out += PendingFile(fileOf(it), FileState.of(it.getText(12)), it.textOrNull(13))
    }
    out
  }

  /** How many files the soundtrack catch-up has left, and their length in ms. */
  fun oldSoundtracksLeft(): Pair<Int, Long> = read { db ->
    var n = 0; var ms = 0L
    db.query("SELECT COUNT(*), COALESCE(SUM(duration_ms), 0) FROM files WHERE ${oldSoundtrack()}") { n = it.getLong(0).toInt(); ms = it.getLong(1) }
    n to ms
  }

  /**
   * Stamps, without opening them, the queue's files the current change cannot alter ([SoundtrackCatchUp.needsRead] false: a complete
   * "Sounds:" line that names no singing). Returns how many. Files with no sounds line, a full line, or singing stay queued. Only v1's
   * stamp is written: a not-English file still waits for the speech pack in use, if any.
   */
  fun stampUnaffectedSoundtracks(): Int = write { db ->
    val ids = ArrayList<Long>()
    db.query("SELECT s.file, x.body FROM segments s JOIN fts x ON x.rowid = s.id WHERE s.kind = '${SegmentKind.SOUND.db}' AND s.file IN (SELECT id FROM files WHERE $OLD_SOUNDTRACK)") {
      if (!SoundtrackCatchUp.needsRead(it.textOrNull(1))) ids += it.getLong(0)
    }
    db.transaction { for (id in ids.distinct()) stampIn(db, id, SoundtrackCatchUp.KEY, SoundtrackCatchUp.VERSION) }
    ids.distinct().size
  }

  /**
   * Saves one file's soundtrack catch-up in one transaction: its transcript pieces ([transcript], words and text vectors) in place of the
   * old ones, the "Sounds:" lines too when [sounds] holds any (one per window of a long file, [SoundtrackCatchUp.REFRESH_SOUNDS]; a
   * reading with none keeps the old lines), and the stamp. Nothing else of the file
   * is touched: not its pictures, their vectors or words, its audio vectors or name, nor its state, detail or dates. False, with nothing
   * written, when the file was changed, switched off or read again since it was picked (that new read is today's already).
   */
  fun saveSoundtrackCatchUp(fileId: Long, transcript: List<Segment>, sounds: List<Segment> = emptyList()): Boolean = write { db ->
    require(transcript.all { it.kind == SegmentKind.TRANSCRIPT }) { "a soundtrack catch-up writes transcript pieces only" }
    require(sounds.all { it.kind == SegmentKind.SOUND })
    db.transaction {
      if ((db.long("SELECT COUNT(*) FROM files WHERE id = ? AND ${oldSoundtrack()}", fileId) ?: 0L) == 0L) return@transaction false
      deleteFoldRows(db, "s.file = ? AND s.kind = '${SegmentKind.TRANSCRIPT.db}'", fileId)
      db.run("DELETE FROM segments WHERE file = ? AND kind = '${SegmentKind.TRANSCRIPT.db}'", fileId)
      if (sounds.isNotEmpty()) {
        deleteFoldRows(db, "s.file = ? AND s.kind = '${SegmentKind.SOUND.db}'", fileId)
        db.run("DELETE FROM segments WHERE file = ? AND kind = '${SegmentKind.SOUND.db}'", fileId)
      }
      for (t in transcript) insertSegment(db, fileId, t)
      for (s in sounds) insertSegment(db, fileId, s)
      stampSoundtrackIn(db, fileId)
      true
    }
  }

  /** The catch-up gives up on a file (it could not be read again, or took too long): it keeps the reading it has and leaves the queue. */
  fun stampSoundtrack(fileId: Long) = write { db -> if ((db.long("SELECT COUNT(*) FROM files WHERE id = ? AND ${oldSoundtrack()}", fileId) ?: 0L) > 0L) stampSoundtrackIn(db, fileId) }

  /** Before a soundtrack catch-up: false (the file stamped as it is) when the process already died twice inside this file's. */
  fun beginSoundtrackCatchUp(fileId: Long, maxDeaths: Int = 2): Boolean = beginCatchUp(SoundtrackCatchUp.INFLIGHT, fileId, maxDeaths) { stampSoundtrack(fileId) }

  fun endSoundtrackCatchUp() = setMeta(SoundtrackCatchUp.INFLIGHT, null)

  // ---- looks private (blur a preview; never rank or hide) -----------------------------------------------------

  /**
   * Pictures and videos that have not been scored yet, photos and screenshots first, newest first. Every file gets one
   * score for life (until it changes or the model does), so this queue only ever shrinks.
   */
  fun nextForPrivateScore(limit: Int, kinds: Set<FileKind>): List<IndexedFile> = read { db ->
    val visual = kinds.intersect(QUICK_KINDS)
    if (visual.isEmpty()) return@read emptyList()
    val out = ArrayList<IndexedFile>()
    db.query(
      "SELECT $FILE_COLUMNS FROM files WHERE looks_private IS NULL AND state != 'skipped' AND kind IN (${kindList(visual)}) " +
        "ORDER BY CASE WHEN kind = 'VIDEO' THEN 1 ELSE 0 END, mtime DESC, id LIMIT ?",
      limit,
    ) { out += fileOf(it) }
    out
  }

  /** Saves a picture's score (0..1). A null [score] records "tried, can't be read", so it isn't tried again on every run. */
  fun saveLooksPrivate(fileId: Long, score: Float?) = write { db ->
    db.run("UPDATE files SET looks_private = ? WHERE id = ?", (score ?: UNREADABLE_SCORE).toDouble(), fileId)
  }

  /** Saves a batch of picture privacy scores in ONE transaction (cuts per-photo WAL commit churn ~16x-32x). */
  fun saveLooksPrivateBatch(entries: List<Pair<Long, Float?>>) {
    if (entries.isEmpty()) return
    write { db ->
      db.transaction {
        for ((fileId, score) in entries) {
          db.run("UPDATE files SET looks_private = ? WHERE id = ?", (score ?: UNREADABLE_SCORE).toDouble(), fileId)
        }
      }
    }
  }

  /** The scores a model wrote mean nothing to another model: a different [model] clears them (they are redone in the background). */
  fun ensurePrivateModel(model: String): Boolean = write { db ->
    if (db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.PRIVATE_MODEL) == model) return@write false
    db.transaction {
      db.run("UPDATE files SET looks_private = NULL WHERE looks_private IS NOT NULL")
      db.run("INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", Schema.Meta.PRIVATE_MODEL, model)
    }
    true
  }

  /**
   * Forgets every score. The "Blur private-looking previews" pack was removed: without it nothing is blurred, so no stale mark may
   * linger (adding the pack again scores the library afresh). Returns how many were cleared.
   */
  fun clearLooksPrivate(): Int = write { db ->
    var n = 0
    db.query("SELECT COUNT(looks_private) FROM files") { n = it.getLong(0).toInt() }
    if (n > 0) db.run("UPDATE files SET looks_private = NULL WHERE looks_private IS NOT NULL")
    n
  }

  /** How many pictures and videos have a score, out of how many can have one (for the status line and the tests). */
  fun privateScoreCounts(): Pair<Int, Int> = read { db ->
    var scored = 0; var all = 0
    db.query(
      "SELECT COUNT(looks_private), COUNT(*) FROM files WHERE state != 'skipped' AND kind IN (${kindList(QUICK_KINDS)})",
    ) { scored = it.getLong(0).toInt(); all = it.getLong(1).toInt() }
    scored to all
  }

  // ---- quick look (D2) -----------------------------------------------------------------------------------------

  /**
   * The quick-look pass's queue: pictures and videos that EmbeddingGemma hasn't understood and that have no quick-look
   * row yet, newest first. Videos ride along with the photos, about [videoShare] of each batch ([QuickMix]; before, they waited
   * for every photo, so a gallery of 16,000 photos left its videos findable by name only for hours); 0 puts them last again.
   * A file EmbeddingGemma understands leaves the queue, and so does one already tried.
   */
  fun nextForQuickLook(limit: Int, kinds: Set<FileKind>, videoShare: Double = 0.0): List<PendingFile> = read { db ->
    val visual = kinds.intersect(QUICK_KINDS)
    if (visual.isEmpty()) return@read emptyList()
    fun query(of: Set<FileKind>): List<PendingFile> {
      if (of.isEmpty()) return emptyList()
      val out = ArrayList<PendingFile>()
      db.query(
        "SELECT $FILE_COLUMNS, state, detail FROM files f WHERE f.state IN ('new','searchable','failed') AND f.kind IN (${kindList(of)}) " +
          "AND NOT EXISTS (SELECT 1 FROM segments s WHERE s.file = f.id AND s.modality = 'clip') " +
          "ORDER BY f.mtime DESC, f.id LIMIT ?",
        limit,
      ) { out += PendingFile(fileOf(it), FileState.of(it.getText(12)), it.textOrNull(13)) }
      return out
    }
    QuickMix.pick(query(visual - FileKind.VIDEO), query(visual.intersect(setOf(FileKind.VIDEO))), limit, videoShare)
  }

  /**
   * Saves a file's quick-look vector without touching its words or its state. A null [vector] records "tried, nothing
   * usable" (an unreadable picture), so the pass doesn't retry it on every run. Nothing is saved, and -1 returned, when
   * EmbeddingGemma has understood the file meanwhile: its own vectors supersede, and a late quick vector would sit beside
   * them. Returns the segment id.
   */
  /** One quick-look vector write inside [saveQuickBatch]. */
  class QuickEntry(
    val fileId: Long,
    val kind: SegmentKind,
    val vector: FloatArray?,
    val locStart: Long? = null,
    val locEnd: Long? = null,
  )

  fun saveQuick(fileId: Long, kind: SegmentKind, vector: FloatArray?, locStart: Long? = null, locEnd: Long? = null): Long = write { db ->
    require(vector == null || vector.size == quickDim) { "quick-look vector has ${vector?.size} dimensions, expected $quickDim" }
    val sidecarWrites = ArrayList<Pair<Long, ByteArray>>()
    val sidecarDeletes = ArrayList<Long>()
    val id = db.transaction {
      saveQuickInTx(db, fileId, kind, vector, locStart, locEnd, sidecarWrites, sidecarDeletes)
    }
    if (sidecarDeletes.isNotEmpty()) fp16Sidecar?.removeAll(sidecarDeletes)
    if (sidecarWrites.isNotEmpty()) ensureSidecarForWrite().putAll(sidecarWrites)
    id
  }

  /** Saves a batch of quick-look vectors in ONE transaction, returning segment ids (-1 when skipped/understood meanwhile). */
  fun saveQuickBatch(entries: List<QuickEntry>): LongArray {
    if (entries.isEmpty()) return LongArray(0)
    for (e in entries) {
      require(e.vector == null || e.vector.size == quickDim) { "quick-look vector has ${e.vector?.size} dimensions, expected $quickDim" }
    }
    return write { db ->
      val ids = LongArray(entries.size)
      val sidecarWrites = ArrayList<Pair<Long, ByteArray>>()
      val sidecarDeletes = ArrayList<Long>()
      db.transaction {
        entries.forEachIndexed { i, e ->
          ids[i] = saveQuickInTx(db, e.fileId, e.kind, e.vector, e.locStart, e.locEnd, sidecarWrites, sidecarDeletes)
        }
      }
      if (sidecarDeletes.isNotEmpty()) fp16Sidecar?.removeAll(sidecarDeletes)
      if (sidecarWrites.isNotEmpty()) ensureSidecarForWrite().putAll(sidecarWrites)
      ids
    }
  }

  private fun saveQuickInTx(
    db: Db,
    fileId: Long,
    kind: SegmentKind,
    vector: FloatArray?,
    locStart: Long?,
    locEnd: Long?,
    sidecarWrites: MutableList<Pair<Long, ByteArray>>? = null,
    sidecarDeletes: MutableList<Long>? = null,
  ): Long {
    val state = FileState.of(db.text("SELECT state FROM files WHERE id = ?", fileId))
    if (state !in QUICK_STATES) return -1L
    val useSidecar = storage.offloadFp16Sidecar && !storage.compactVectors
    val blob = vector?.let(Fp16::toBlob)
    val dbBlob = if (blob != null && !useSidecar && !storage.compactVectors) blob else null
    if (fp16Sidecar != null && sidecarDeletes != null) {
      db.query("SELECT id FROM segments WHERE file = ? AND modality = 'clip'", fileId) { sidecarDeletes += it.getLong(0) }
    }
    db.run("DELETE FROM segments WHERE file = ? AND modality = 'clip'", fileId)
    db.run(
      "INSERT INTO segments(file, kind, modality, loc_start, loc_end, late, vec) VALUES(?, ?, 'clip', ?, ?, 0, ?)",
      fileId, kind.db, locStart, locEnd, dbBlob,
    )
    val id = db.lastInsertId()
    if (blob != null && dbBlob == null) {
      if (useSidecar) sidecarWrites?.add(id to blob)
      bumpVecGen(db, quick = true)
    }
    return id
  }

  /** The file has a quick-look picture vector (not just the "tried, unreadable" mark). */
  fun hasQuickVector(fileId: Long): Boolean = read { db ->
    if ((db.long("SELECT COUNT(*) FROM segments WHERE file = ? AND modality = 'clip' AND vec IS NOT NULL", fileId) ?: 0) > 0) return@read true
    val sidecar = fp16Sidecar ?: return@read false
    var found = false
    db.query("SELECT id FROM segments WHERE file = ? AND modality = 'clip'", fileId) {
      if (!found && sidecar.contains(it.getLong(0))) found = true
    }
    found
  }

  /**
   * Like [ensureModelFingerprint], for the quick-look model: a different export or preprocessing makes the stored quick
   * vectors incomparable with new queries, so they all go (the pass redoes them in minutes). Returns true when that happened.
   */
  fun ensureQuickFingerprint(fingerprint: String): Boolean = write { db ->
    val old = db.text("SELECT value FROM meta WHERE key = ?", QUICK_FINGERPRINT)
    if (old == fingerprint) return@write false
    db.transaction {
      if (old != null) db.run("DELETE FROM segments WHERE modality = 'clip'")
      db.run("INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", QUICK_FINGERPRINT, fingerprint)
    }
    old != null
  }

  // ---- reading -------------------------------------------------------------------------------------------------

  /**
   * A long document's chunks as its first step stored them (reading order; page and text), so later steps embed from
   * the index instead of reading the whole file again: a 592-page PDF took ~110 s to extract on every 40-chunk step.
   */
  fun storedChunks(fileId: Long, from: Int, limit: Int): List<Pair<Long?, String>> = read { db ->
    val out = ArrayList<Pair<Long?, String>>()
    if (hasSegmentTextTable) {
      db.query(
        "SELECT s.loc_start, st.body_zstd, f.body FROM segments s " +
          "LEFT JOIN segment_text st ON st.segment_id = s.id LEFT JOIN fts f ON f.rowid = s.id " +
          "WHERE s.file = ? AND s.kind = 'chunk' AND s.late = 0 AND (st.body_zstd IS NOT NULL OR f.body IS NOT NULL) " +
          "ORDER BY s.id LIMIT ? OFFSET ?",
        fileId, limit, from,
      ) {
        val loc = if (it.isNull(0)) null else it.getLong(0)
        val zstd = if (it.isNull(1)) null else it.getBlob(1)
        val ftsBody = it.textOrNull(2)
        decodeSegmentText(zstd, ftsBody)?.let { text -> out += loc to text }
      }
    } else {
      db.query(
        "SELECT s.loc_start, f.body FROM segments s JOIN fts f ON f.rowid = s.id " +
          "WHERE s.file = ? AND s.kind = 'chunk' AND s.late = 0 ORDER BY s.id LIMIT ? OFFSET ?",
        fileId, limit, from,
      ) { out += (if (it.isNull(0)) null else it.getLong(0)) to it.getText(1) }
    }
    out
  }

  fun storedChunkCount(fileId: Long): Int = read { db ->
    (db.long("SELECT COUNT(*) FROM segments WHERE file = ? AND kind = 'chunk' AND late = 0", fileId) ?: 0).toInt()
  }

  fun fileById(id: Long): IndexedFile? = filesByIds(listOf(id))[id]

  fun filesByIds(ids: Collection<Long>): Map<Long, IndexedFile> = read { db ->
    val out = LinkedHashMap<Long, IndexedFile>()
    ids.distinct().chunked(400).forEach { chunk ->
      db.query("SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files WHERE id IN (${chunk.joinToString(",")}) AND state != 'skipped'") {
        out[it.getLong(0)] = fileOf(it, sensitiveAt = 12, scoredAt = 13, dateAt = 14)
      }
    }
    out
  }

  /**
   * Which of [ids] are genuinely mid-indexing: new, searchable or partial, the same states [IndexStats.waiting]
   * counts. Used only by [com.craneai.findr.search.Searcher] to tell a file that is still waiting for its meaning
   * vectors apart from one that will never have any (a name-only match, say) -- [com.craneai.findr.search.Fusion.score]'s
   * `pending` -- so a weak meaning-only match from an already-understood file does not bury a strong word match from
   * one still waiting its turn. Always empty once a file reaches `understood`, `failed` or `skipped`, so a fully
   * indexed corpus is never affected.
   */
  fun pendingMeaning(ids: Collection<Long>): Set<Long> = read { db ->
    if (ids.isEmpty()) return@read emptySet()
    val out = HashSet<Long>()
    ids.distinct().chunked(400).forEach { chunk ->
      db.query("SELECT id FROM files WHERE id IN (${chunk.joinToString(",")}) AND state IN ('new','searchable','partial')") { out += it.getLong(0) }
    }
    out
  }

  /** Keyset pagination cursor for O(log N) infinite scrolling over [recentPage]. */
  data class RecentCursor(
    val primaryLong: Long = 0L,
    val primaryText: String? = null,
    val id: Long = 0L,
    val isFuture: Boolean = false,
  ) {
    companion object {
      fun of(file: IndexedFile, order: SortOrder, nowMs: Long = System.currentTimeMillis()): RecentCursor {
        val ceiling = ClockSense.ceiling(nowMs)
        return when (order) {
          SortOrder.BEST, SortOrder.NEWEST -> RecentCursor(primaryLong = file.modifiedMillis, id = file.id, isFuture = file.modifiedMillis > ceiling)
          SortOrder.OLDEST -> RecentCursor(primaryLong = file.modifiedMillis, id = file.id)
          SortOrder.CREATED_NEWEST -> RecentCursor(primaryLong = file.dateMillis, id = file.id, isFuture = file.dateMillis > ceiling)
          SortOrder.CREATED_OLDEST -> RecentCursor(primaryLong = file.dateMillis, id = file.id)
          SortOrder.LARGEST, SortOrder.SMALLEST -> RecentCursor(primaryLong = file.sizeBytes, id = file.id)
          SortOrder.NAME -> RecentCursor(primaryText = file.name, id = file.id)
        }
      }
    }
  }

  /**
   * The files of the given kinds, newest first by default (what the home screen shows before anything is typed). [order] reorders
   * them in SQL ([SortOrder.BEST] means newest; a junk far-future date sorts after the real ones, see [ClockSense.isJunkFuture]) and [dates] keeps only files whose `date_ms` falls in the range, so a few tens of
   * thousands of files never reach the UI to be filtered there.
   */
  fun recent(
    kinds: Set<FileKind>, limit: Int, includeSensitive: Boolean = false,
    order: SortOrder = SortOrder.NEWEST, dates: DateRange? = null, nowMs: Long = System.currentTimeMillis(),
  ): List<IndexedFile> = recentPage(
    kinds = kinds,
    limit = limit,
    cursor = null,
    includeSensitive = includeSensitive,
    order = order,
    dates = dates,
    nowMs = nowMs,
  )

  /**
   * Keyset-paginated slice of files (`WHERE (mtime, id) < (?, ?)` etc.) so browse/recents can scroll through 100k+ files
   * with flat RAM and zero SQLite `OFFSET` table scans. Optional [extensions] (lowercase, without leading dot) filters in SQL.
   */
  fun recentPage(
    kinds: Set<FileKind>,
    limit: Int,
    cursor: RecentCursor? = null,
    includeSensitive: Boolean = false,
    order: SortOrder = SortOrder.NEWEST,
    dates: DateRange? = null,
    nowMs: Long = System.currentTimeMillis(),
    extensions: Set<String> = emptySet(),
    allowedUriPrefixes: List<String>? = null,
    excludePrivateBlurred: Boolean = false,
    allowedExactUris: Set<String> = emptySet(),
    excludedUriPrefixes: List<String> = emptyList(),
    excludedExactUris: Set<String> = emptySet(),
  ): List<IndexedFile> = read { db ->
    val cleanKinds = kinds - FileKind.OTHER
    if (cleanKinds.isEmpty() || limit <= 0) return@read emptyList()
    val ceiling = ClockSense.ceiling(nowMs)
    val args = ArrayList<Any?>()
    val clauses = StringBuilder("state != 'skipped' AND kind IN (${kindList(cleanKinds)}) ")
    clauses.append(dateClause(dates))
    if (!includeSensitive) clauses.append("AND sensitive = 0 ")
    if (excludePrivateBlurred) {
      clauses.append("AND (looks_private IS NULL OR looks_private < ?) ")
      args += com.craneai.findr.core.PrivateLook.THRESHOLD.toDouble()
    }
    if (!appendUriScopeSql(clauses, args, "uri", allowedUriPrefixes, allowedExactUris, excludedUriPrefixes, excludedExactUris)) {
      return@read emptyList()
    }
    clauses.append(" ")
    val cleanExts = extensions.mapNotNull { it.trim().trimStart('.').lowercase().takeIf(String::isNotEmpty) }.distinct()
    if (cleanExts.isNotEmpty()) {
      clauses.append("AND (")
      cleanExts.forEachIndexed { idx, ext ->
        if (idx > 0) clauses.append(" OR ")
        clauses.append("lower(name) LIKE ?")
        args += "%.$ext"
      }
      clauses.append(") ")
    }
    if (cursor != null) {
      when (order) {
        SortOrder.BEST, SortOrder.NEWEST -> {
          if (!cursor.isFuture) {
            clauses.append("AND ((mtime <= ? AND (mtime, id) < (?, ?)) OR mtime > ?) ")
            args += ceiling; args += cursor.primaryLong; args += cursor.id; args += ceiling
          } else {
            clauses.append("AND (mtime > ? AND (mtime, id) < (?, ?)) ")
            args += ceiling; args += cursor.primaryLong; args += cursor.id
          }
        }
        SortOrder.OLDEST -> {
          clauses.append("AND (mtime, id) > (?, ?) ")
          args += cursor.primaryLong; args += cursor.id
        }
        SortOrder.CREATED_NEWEST -> {
          if (!cursor.isFuture) {
            clauses.append("AND ((date_ms <= ? AND (date_ms, id) < (?, ?)) OR date_ms > ?) ")
            args += ceiling; args += cursor.primaryLong; args += cursor.id; args += ceiling
          } else {
            clauses.append("AND (date_ms > ? AND (date_ms, id) < (?, ?)) ")
            args += ceiling; args += cursor.primaryLong; args += cursor.id
          }
        }
        SortOrder.CREATED_OLDEST -> {
          clauses.append("AND (date_ms, id) > (?, ?) ")
          args += cursor.primaryLong; args += cursor.id
        }
        SortOrder.LARGEST -> {
          clauses.append("AND (size, id) < (?, ?) ")
          args += cursor.primaryLong; args += cursor.id
        }
        SortOrder.SMALLEST -> {
          clauses.append("AND (size, id) > (?, ?) ")
          args += cursor.primaryLong; args += cursor.id
        }
        SortOrder.NAME -> {
          val nm = cursor.primaryText.orEmpty()
          clauses.append("AND (name COLLATE NOCASE > ? OR (name COLLATE NOCASE = ? AND id > ?)) ")
          args += nm; args += nm; args += cursor.id
        }
      }
    }
    val by = when (order) {
      SortOrder.BEST, SortOrder.NEWEST -> "(mtime > $ceiling), mtime DESC, id DESC"
      SortOrder.OLDEST -> "mtime, id"
      SortOrder.CREATED_NEWEST -> "(date_ms > $ceiling), date_ms DESC, id DESC"
      SortOrder.CREATED_OLDEST -> "date_ms, id"
      SortOrder.LARGEST -> "size DESC, id DESC"
      SortOrder.SMALLEST -> "size, id"
      SortOrder.NAME -> "name COLLATE NOCASE, id"
    }
    args += limit
    val out = ArrayList<IndexedFile>(minOf(limit, 256))
    db.query(
      "SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files WHERE ${clauses}ORDER BY $by LIMIT ?",
      *args.toTypedArray(),
    ) { out += fileOf(it, sensitiveAt = 12, scoredAt = 13, dateAt = 14) }
    out
  }

  /**
   * File IDs (not skipped) whose `uri` falls under at least one of [uriPrefixes], optionally excluding sensitive and
   * private-blurred files. Used for pre-scoring MCP per-folder scope isolation BEFORE vector dot-product scoring.
   */
  fun fileIdsUnderUriPrefixes(
    uriPrefixes: List<String>,
    includeSensitive: Boolean = false,
    excludePrivateBlurred: Boolean = false,
  ): Set<Long> = fileIdsInUriScope(
    allowedUriPrefixes = uriPrefixes,
    includeSensitive = includeSensitive,
    excludePrivateBlurred = excludePrivateBlurred,
  )

  /**
   * File IDs (not skipped) matching granular URI allow/exclude scope (folder prefixes + exact file URIs, with
   * exclusions always overriding allow rules), optionally excluding sensitive and private-blurred files.
   */
  fun fileIdsInUriScope(
    allowedUriPrefixes: List<String>? = null,
    allowedExactUris: Set<String> = emptySet(),
    excludedUriPrefixes: List<String> = emptyList(),
    excludedExactUris: Set<String> = emptySet(),
    includeSensitive: Boolean = false,
    excludePrivateBlurred: Boolean = false,
  ): Set<Long> = read { db ->
    val args = ArrayList<Any?>()
    val sb = StringBuilder("SELECT id FROM files WHERE state != 'skipped'")
    if (!includeSensitive) sb.append(" AND sensitive = 0")
    if (excludePrivateBlurred) {
      sb.append(" AND (looks_private IS NULL OR looks_private < ?)")
      args += com.craneai.findr.core.PrivateLook.THRESHOLD.toDouble()
    }
    if (!appendUriScopeSql(sb, args, "uri", allowedUriPrefixes, allowedExactUris, excludedUriPrefixes, excludedExactUris)) {
      return@read emptySet()
    }
    val out = HashSet<Long>()
    db.query(sb.toString(), *args.toTypedArray()) { out += it.getLong(0) }
    out
  }

  /** `AND date_ms >= from AND date_ms < until ` (with the trailing space), or nothing. Longs only, so nothing to escape. */
  private fun dateClause(dates: DateRange?): String =
    if (dates == null) "" else (dates.fromMs?.let { "AND date_ms >= $it " } ?: "") + (dates.untilMs?.let { "AND date_ms < $it " } ?: "")

  /** The ids of the files (not skipped) whose date falls in [dates]: the allow-list the meaning search checks its rows against. */
  fun idsInDateRange(dates: DateRange): Set<Long> = read { db ->
    val out = HashSet<Long>()
    db.query("SELECT id FROM files WHERE state != 'skipped' ${dateClause(dates)}") { out += it.getLong(0) }
    out
  }

  /** Sensitive files of the given kinds that [recent] leaves out. */
  fun recentHiddenCount(kinds: Set<FileKind>, dates: DateRange? = null): Int = read { db ->
    val kinds = kinds - FileKind.OTHER
    if (kinds.isEmpty()) return@read 0
    (db.long("SELECT COUNT(*) FROM files WHERE state != 'skipped' AND sensitive != 0 AND kind IN (${kindList(kinds)}) ${dateClause(dates)}") ?: 0).toInt()
  }

  fun stateOf(fileId: Long): Pair<FileState, String?>? = read { db ->
    var out: Pair<FileState, String?>? = null
    db.query("SELECT state, detail FROM files WHERE id = ?", fileId) { out = FileState.of(it.getText(0)) to it.textOrNull(1) }
    out
  }

  /** The text of a segment as stored in `segment_text` (compressed) or `fts` (page text, chunk, OCR). */
  fun textOf(segmentId: Long): String? = read { db ->
    if (hasSegmentTextTable) {
      var out: String? = null
      db.query(
        "SELECT st.body_zstd, f.body FROM segments s LEFT JOIN segment_text st ON st.segment_id = s.id LEFT JOIN fts f ON f.rowid = s.id WHERE s.id = ?",
        segmentId,
      ) {
        val zstd = if (it.isNull(0)) null else it.getBlob(0)
        val ftsBody = it.textOrNull(1)
        out = decodeSegmentText(zstd, ftsBody)
      }
      out
    } else {
      db.text("SELECT body FROM fts WHERE rowid = ?", segmentId)
    }
  }

  /**
   * Returns all non-empty segment texts of [fileId] matching [kinds] in segment-id order,
   * transparently dual-reading from `segment_text.body_zstd` and `fts.body`.
   */
  fun segmentTextsOfFile(fileId: Long, kinds: Collection<SegmentKind>): List<String> = read { db ->
    if (kinds.isEmpty()) return@read emptyList()
    val inKinds = kinds.joinToString(",") { "'${it.db}'" }
    val out = ArrayList<String>()
    if (hasSegmentTextTable) {
      db.query(
        "SELECT st.body_zstd, f.body FROM segments s " +
          "LEFT JOIN segment_text st ON st.segment_id = s.id LEFT JOIN fts f ON f.rowid = s.id " +
          "WHERE s.file = ? AND s.kind IN ($inKinds) ORDER BY s.id",
        fileId,
      ) {
        val zstd = if (it.isNull(0)) null else it.getBlob(0)
        val ftsBody = it.textOrNull(1)
        val text = decodeSegmentText(zstd, ftsBody)?.trim()
        if (!text.isNullOrEmpty()) out += text
      }
    } else {
      db.query(
        "SELECT f.body FROM segments s JOIN fts f ON f.rowid = s.id " +
          "WHERE s.file = ? AND s.kind IN ($inKinds) ORDER BY s.id",
        fileId,
      ) {
        val text = it.textOrNull(0)?.trim()
        if (!text.isNullOrEmpty()) out += text
      }
    }
    out
  }

  /** The `info` string the engine stored with a file (where a long file's reading got to, for instance). */
  fun infoOf(fileId: Long): String? = read { it.text("SELECT info FROM files WHERE id = ?", fileId) }

  /**
   * Returns all user-editable recognized text for [fileId] (OCR, speech transcript, or extracted text segments)
   * joined with blank lines in segment order.
   */
  fun recognizedTextOfFile(fileId: Long): String =
    segmentTextsOfFile(fileId, listOf(SegmentKind.OCR, SegmentKind.TRANSCRIPT, SegmentKind.CHUNK, SegmentKind.PAGE))
      .joinToString("\n\n")

  /**
   * Replaces a file's recognized text segments (`ocr`, `transcript`, `chunk`, `page`) locally in SQLite without
   * altering the original file on disk, keeping `segments`, `fts`, `fts_fold`, and `segment_text` 100% consistent.
   * Preserves `name`, visual (`image`/`frame`), `sound`, and `sees` segments untouched.
   */
  fun updateRecognizedText(fileId: Long, newText: String): Boolean {
    if (readOnly) return false
    return write { db ->
      db.transaction {
        val kindStr = db.text("SELECT kind FROM files WHERE id = ?", fileId) ?: return@transaction false
        val fileKind = runCatching { FileKind.valueOf(kindStr) }.getOrDefault(FileKind.OTHER)
        val targetSegKind = when (fileKind) {
          FileKind.IMAGE, FileKind.SCREENSHOT -> SegmentKind.OCR
          FileKind.AUDIO, FileKind.VIDEO -> SegmentKind.TRANSCRIPT
          else -> SegmentKind.CHUNK
        }
        deleteFoldRows(db, "s.file = ? AND s.kind IN ('ocr', 'transcript', 'chunk', 'page')", fileId)
        db.run("DELETE FROM segments WHERE file = ? AND kind IN ('ocr', 'transcript', 'chunk', 'page')", fileId)
        val cleaned = HighlightMarkers.stripControlMarkers(newText).trim()
        if (cleaned.isNotEmpty()) {
          insertSegment(db, fileId, Segment(targetSegKind, text = cleaned))
        }
        true
      }
    }
  }

  /**
   * Updates a moved file's `relative_path` (and optional `uri`/`name`) in place inside SQLite, refreshing its
   * `name` FTS5 + `fts_fold` entries so Search reflects the new folder immediately without waiting for a rescan.
   */
  fun updateFileLocation(
    fileId: Long,
    newRelativePath: String,
    newUri: String? = null,
    newName: String? = null,
  ): Boolean {
    if (readOnly) return false
    return write { db ->
      db.transaction {
        var curName: String? = null
        var curUri: String? = null
        db.query("SELECT name, uri FROM files WHERE id = ?", fileId) {
          curName = it.getText(0)
          curUri = it.getText(1)
        }
        val finalName = newName?.takeIf { it.isNotBlank() } ?: curName ?: return@transaction false
        val finalUri = newUri?.takeIf { it.isNotBlank() } ?: curUri ?: return@transaction false
        val normalizedRel = newRelativePath.replace('\\', '/').trim('/').let { if (it.isEmpty()) "" else "$it/" }
        db.run(
          "UPDATE files SET rel_path = ?, uri = ?, name = ? WHERE id = ?",
          normalizedRel,
          finalUri,
          finalName,
          fileId,
        )
        deleteFoldRows(db, "s.file = ? AND s.kind = 'name'", fileId)
        db.run("DELETE FROM segments WHERE file = ? AND kind = 'name'", fileId)
        val cleanName = HighlightMarkers.stripControlMarkers(finalName)
        val cleanPath = HighlightMarkers.stripControlMarkers(normalizedRel.trim('/').replace('/', ' '))
        db.run("INSERT INTO segments(file, kind, modality) VALUES(?, 'name', 'none')", fileId)
        val segId = db.lastInsertId()
        db.run("INSERT INTO fts(rowid, name, body) VALUES(?, ?, ?)", segId, cleanName, cleanPath)
        val fold = ScriptNormalizer.buildSparseFold(cleanName, cleanPath)
        if (fold.isNotEmpty()) db.run("INSERT INTO fts_fold(rowid, fold) VALUES(?, ?)", segId, fold)
        true
      }
    }
  }

  // ---- Virtual Topics, Organize / Folder Magnet & Data Map queries (read-only + in-place move update; zero schema bump) ----

  /** Unit-normalized front-weighted file embedding tagged with its modality space (`"text_vision"` vs `"sound"`). */
  class FileSpaceEmbedding(val space: String, val vector: FloatArray)

  /** Bounded-memory semantic profile of an existing user folder for Folder Magnet matching (`csls_top3`). */
  class FolderProfile(
    val folderPath: String,
    val folderName: String,
    val fileCount: Int,
    val centroid: FloatArray,
    val exemplars: List<FloatArray>,
    val cohesion: Float,
    val p25Internal: Float,
    val centered: Boolean,
    val dominantCoarseKinds: Set<String>,
  )

  class FolderProfilesResult(
    val corpusMean: FloatArray?,
    val profiles: List<FolderProfile>,
  )

  /**
   * Reads bounded per-file front-weighted (`0.5^i`) unit embeddings partitioned by modality space (`"text_vision"`
   * vs `"sound"`, excluding `'none'` and `'clip'`) using indexed `segments` lookups capped at [maxSegmentsPerFile].
   */
  fun fileSpaceEmbeddings(
    fileIds: Collection<Long>,
    maxSegmentsPerFile: Int = 4,
  ): Map<Long, FileSpaceEmbedding> = read { db ->
    if (fileIds.isEmpty() || maxSegmentsPerFile <= 0) return@read emptyMap()
    val out = HashMap<Long, FileSpaceEmbedding>(fileIds.size)
    for (fileId in fileIds.distinct()) {
      var tvSum: DoubleArray? = null
      var tvWeight = 0.0
      var tvSegWeight = 1.0
      var soundSum: DoubleArray? = null
      var soundWeight = 0.0
      var soundSegWeight = 1.0
      db.query(
        "SELECT s.modality, s.vec FROM segments s " +
          "WHERE s.file = ? AND s.modality != 'none' AND s.modality != 'clip' AND s.vec IS NOT NULL " +
          "ORDER BY s.id ASC LIMIT ?",
        fileId,
        maxSegmentsPerFile,
      ) { s ->
        val modality = s.getText(0)
        val blob = if (!s.isNull(1)) s.getBlob(1) else null
        if (blob != null && blob.size >= 4) {
          val unit = normalizeUnitInPlace(Fp16.blobToFloats(blob)) ?: return@query
          if (modality == "sound") {
            val acc = soundSum ?: DoubleArray(unit.size).also { soundSum = it }
            if (acc.size == unit.size) {
              val w = soundSegWeight
              for (i in unit.indices) acc[i] += unit[i].toDouble() * w
              soundWeight += w
              soundSegWeight *= 0.5
            }
          } else {
            val acc = tvSum ?: DoubleArray(unit.size).also { tvSum = it }
            if (acc.size == unit.size) {
              val w = tvSegWeight
              for (i in unit.indices) acc[i] += unit[i].toDouble() * w
              tvWeight += w
              tvSegWeight *= 0.5
            }
          }
        }
      }
      val chosenTv = tvSum
      val chosenSound = soundSum
      if (chosenTv != null && tvWeight > 0.0) {
        val unit = normalizeUnitInPlace(FloatArray(chosenTv.size) { (chosenTv[it] / tvWeight).toFloat() })
        if (unit != null) out[fileId] = FileSpaceEmbedding(SPACE_TEXT_VISION, unit)
      } else if (chosenSound != null && soundWeight > 0.0) {
        val unit = normalizeUnitInPlace(FloatArray(chosenSound.size) { (chosenSound[it] / soundWeight).toFloat() })
        if (unit != null) out[fileId] = FileSpaceEmbedding(SPACE_SOUND, unit)
      }
    }
    out
  }

  /** Recent non-skipped indexed files ordered newest first for read-only Virtual Smart Collections (`TopicsEngine`). */
  fun recentFilesForTopics(
    limit: Int = 800,
    includeSensitive: Boolean = false,
  ): List<IndexedFile> = read { db ->
    if (limit <= 0) return@read emptyList()
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    val out = ArrayList<IndexedFile>(minOf(limit, 1024))
    db.query(
      "SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files " +
        "WHERE state != 'skipped'$sens " +
        "ORDER BY date_ms DESC, id ASC LIMIT ?",
      limit,
    ) { s -> out += fileOf(s, sensitiveAt = 12, scoredAt = 13, dateAt = 14) }
    out
  }

  /**
   * Streams primary unit-normalized embeddings for up to [limit] eligible non-skipped files (newest first) without
   * retaining a giant `Map<Long, FloatArray>` in memory — keeps Whole-Disk Data Map within `< 32 MB` peak heap.
   */
  fun streamPrimaryVectorsForDataMap(
    includeSensitive: Boolean = false,
    limit: Int = 15_000,
    fileFilter: (IndexedFile) -> Boolean = { true },
    onFile: (IndexedFile, FloatArray) -> Unit,
  ): Int = read { db ->
    if (limit <= 0) return@read 0
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    val candidates = ArrayList<IndexedFile>(minOf(limit, 2048))
    db.query(
      "SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files " +
        "WHERE state != 'skipped'$sens " +
        "ORDER BY date_ms DESC, id ASC",
    ) { s ->
      if (candidates.size >= limit * 2) return@query
      val file = fileOf(s, sensitiveAt = 12, scoredAt = 13, dateAt = 14)
      if (fileFilter(file)) candidates += file
    }
    var emitted = 0
    for (file in candidates) {
      if (emitted >= limit) break
      var blob: ByteArray? = null
      db.query(
        "SELECT vec FROM segments WHERE file = ? AND modality != 'none' AND modality != 'clip' AND modality != 'sound' AND vec IS NOT NULL ORDER BY id ASC LIMIT 1",
        file.id,
      ) { s ->
        if (blob == null && !s.isNull(0)) blob = s.getBlob(0)
      }
      val bytes = blob ?: continue
      if (bytes.size < 4) continue
      val unit = normalizeUnitInPlace(Fp16.blobToFloats(bytes)) ?: continue
      onFile(file, unit)
      emitted++
    }
    emitted
  }

  /** Reads bounded indexed text snippets (OCR, chunks, pages, transcripts) per file for 0-LLM naming & sparse TF-IDF. */
  fun indexedTextSnippetsForFiles(
    fileIds: Collection<Long>,
    maxCharsPerFile: Int = 900,
  ): Map<Long, String> = read { db ->
    if (fileIds.isEmpty() || maxCharsPerFile <= 0) return@read emptyMap()
    val out = HashMap<Long, String>(fileIds.size)
    for (fileId in fileIds.distinct()) {
      val sb = StringBuilder(minOf(maxCharsPerFile, 512))
      db.query(
        "SELECT fts.body FROM segments s JOIN fts ON fts.rowid = s.id " +
          "WHERE s.file = ? AND s.kind IN ('chunk','page','ocr','transcript') " +
          "ORDER BY s.id ASC LIMIT 6",
        fileId,
      ) { s ->
        if (sb.length >= maxCharsPerFile || s.isNull(0)) return@query
        val body = s.getText(0).trim()
        if (body.isNotEmpty()) {
          if (sb.isNotEmpty()) sb.append(' ')
          val room = maxCharsPerFile - sb.length
          if (body.length <= room) sb.append(body) else sb.append(body, 0, room)
        }
      }
      if (sb.isNotEmpty()) out[fileId] = sb.toString()
    }
    out
  }

  /** Lists user-facing top folders (`rel_path`) sorted by file count descending for the Organize folder picker. */
  fun distinctOrganizableFolders(
    includeSensitive: Boolean = false,
    limit: Int = 24,
  ): List<Pair<String, Int>> = read { db ->
    if (limit <= 0) return@read emptyList()
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    val out = ArrayList<Pair<String, Int>>()
    db.query(
      "SELECT rel_path, COUNT(*) AS cnt FROM files " +
        "WHERE state != 'skipped'$sens AND rel_path != '' " +
        "GROUP BY rel_path ORDER BY cnt DESC, rel_path ASC LIMIT ?",
      limit * 2,
    ) { s ->
      val rel = normalizeRelFolder(s.getText(0))
      val cnt = s.getLong(1).toInt()
      if (rel.isNotEmpty() && cnt >= 2 && !isSystemOrHiddenRelPath(rel)) {
        out += rel to cnt
      }
    }
    out.take(limit)
  }

  /** Returns all non-skipped files directly inside [relFolder] (exact `rel_path` match, normalized with trailing `/`). */
  fun filesInRelativeFolder(
    relFolder: String,
    includeSensitive: Boolean = false,
    limit: Int = 2000,
  ): List<IndexedFile> = read { db ->
    val norm = normalizeRelFolder(relFolder)
    if (norm.isEmpty() || limit <= 0) return@read emptyList()
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    val out = ArrayList<IndexedFile>()
    db.query(
      "SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files " +
        "WHERE state != 'skipped'$sens AND (rel_path = ? OR rel_path = ?) " +
        "ORDER BY date_ms DESC, id ASC LIMIT ?",
      norm,
      norm.trimEnd('/'),
      limit,
    ) { s -> out += fileOf(s, sensitiveAt = 12, scoredAt = 13, dateAt = 14) }
    out
  }

  /**
   * Builds bounded-memory (`< 16 MB` peak) [FolderProfile]s grouped by Android `rel_path` for Folder Magnet matching:
   * excludes transient/junk/hidden folders and excludes [excludeRelFolder] (exact-only by default so already-organized
   * subfolders such as `Download/Receipts & Invoices/` continue acting as live Folder Magnets on future runs!).
   */
  fun folderProfiles(
    excludeRelFolder: String? = null,
    minFiles: Int = 4,
    includeSensitive: Boolean = false,
    maxFolders: Int = 120,
    maxFilesPerFolder: Int = 16,
    maxSegmentsPerFile: Int = 4,
    excludeExactOnly: Boolean = true,
  ): FolderProfilesResult {
    if (maxFolders <= 0 || minFiles <= 0 || maxFilesPerFolder <= 0 || maxSegmentsPerFile <= 0) {
      return FolderProfilesResult(null, emptyList())
    }
    val exNorm = excludeRelFolder?.let(::normalizeRelFolder)?.takeIf { it.isNotEmpty() }
    fun isExcluded(rel: String): Boolean {
      if (exNorm == null) return false
      return if (excludeExactOnly) {
        rel.equals(exNorm, ignoreCase = true)
      } else {
        rel.equals(exNorm, ignoreCase = true) || rel.startsWith(exNorm, ignoreCase = true)
      }
    }

    val repCap = (maxFilesPerFolder + 6).coerceAtLeast(minFiles)
    class ProfileBucket(
      var totalCount: Int = 0,
      val repFileIds: ArrayList<Long> = ArrayList(minOf(repCap, 24)),
      val kindCounts: HashMap<String, Int> = HashMap(6),
    )
    val buckets = HashMap<String, ProfileBucket>()
    val sens = if (includeSensitive) "" else " AND sensitive = 0"

    read { db ->
      db.query(
        "SELECT id, rel_path, kind FROM files WHERE state != 'skipped'$sens AND rel_path != '' " +
          "ORDER BY date_ms DESC, id ASC",
      ) { s ->
        val id = s.getLong(0)
        val rel = normalizeRelFolder(s.getText(1))
        if (rel.isEmpty() || isExcluded(rel) || isJunkFolderForMagnet(rel)) return@query
        val kindStr = s.getText(2)
        val b = buckets.getOrPut(rel) { ProfileBucket() }
        b.totalCount++
        val coarse = coarseKindOf(runCatching { FileKind.valueOf(kindStr) }.getOrDefault(FileKind.OTHER))
        b.kindCounts[coarse] = (b.kindCounts[coarse] ?: 0) + 1
        if (b.repFileIds.size < repCap) b.repFileIds += id
      }
    }
    if (buckets.isEmpty()) return FolderProfilesResult(null, emptyList())

    val qualified = buckets.entries
      .filter { it.value.totalCount >= minFiles }
      .sortedWith(compareByDescending<Map.Entry<String, ProfileBucket>> { it.value.totalCount }.thenBy { it.key })
      .take(maxFolders)
    if (qualified.isEmpty()) return FolderProfilesResult(null, emptyList())

    val neededIds = ArrayList<Long>(qualified.size * maxFilesPerFolder)
    for ((_, b) in qualified) {
      for (i in 0 until minOf(b.repFileIds.size, maxFilesPerFolder)) neededIds += b.repFileIds[i]
    }
    val embs = fileSpaceEmbeddings(neededIds, maxSegmentsPerFile = maxSegmentsPerFile)

    class RawFolderVecs(
      val relPath: String,
      val folderName: String,
      val fileCount: Int,
      val vecs: List<FloatArray>,
      val dominantKinds: Set<String>,
    )
    val rawFolders = ArrayList<RawFolderVecs>(qualified.size)
    var dim = 0
    for ((rel, b) in qualified) {
      val vecs = ArrayList<FloatArray>(maxFilesPerFolder)
      for (fid in b.repFileIds) {
        if (vecs.size >= maxFilesPerFolder) break
        val e = embs[fid] ?: continue
        if (e.space != SPACE_TEXT_VISION) continue
        if (dim == 0) dim = e.vector.size
        if (e.vector.size == dim) vecs += e.vector
      }
      if (vecs.size < minFiles) continue
      val threshold = b.totalCount * 0.25f
      val domKinds = b.kindCounts.entries.filter { it.value.toFloat() >= threshold }.map { it.key }.toSet()
        .ifEmpty { setOf(b.kindCounts.maxByOrNull { it.value }?.key ?: "other") }
      val leaf = rel.trimEnd('/').substringAfterLast('/')
      rawFolders += RawFolderVecs(rel, leaf.ifEmpty { rel }, b.totalCount, vecs, domKinds)
    }
    if (rawFolders.isEmpty() || dim <= 0) return FolderProfilesResult(null, emptyList())

    // Compute corpus mean across folder centroids for anisotropy mean-centering.
    val rawMeans = rawFolders.map { rf ->
      val sum = DoubleArray(dim)
      for (v in rf.vecs) for (d in 0 until dim) sum[d] += v[d].toDouble()
      normalizeUnitInPlace(FloatArray(dim) { (sum[it] / rf.vecs.size).toFloat() }) ?: rf.vecs[0]
    }
    val corpusAcc = DoubleArray(dim)
    for (c in rawMeans) for (d in 0 until dim) corpusAcc[d] += c[d].toDouble()
    val corpusMeanRaw = FloatArray(dim) { (corpusAcc[it] / rawMeans.size).toFloat() }
    var meanSq = 0.0
    for (x in corpusMeanRaw) meanSq += x.toDouble() * x
    val meanNorm = Math.sqrt(meanSq).toFloat()
    val useCentering = rawFolders.size >= 4 && meanNorm in 0.20f..0.96f
    val corpusMean = if (useCentering) corpusMeanRaw else null

    val profiles = ArrayList<FolderProfile>(rawFolders.size)
    for (rf in rawFolders) {
      val workVecs = if (corpusMean != null) {
        rf.vecs.mapNotNull { v ->
          val diff = FloatArray(dim) { d -> v[d] - corpusMean[d] }
          normalizeUnitInPlace(diff)
        }
      } else {
        rf.vecs
      }
      if (workVecs.size < minFiles) continue
      val sum = DoubleArray(dim)
      for (v in workVecs) for (d in 0 until dim) sum[d] += v[d].toDouble()
      val centroid = normalizeUnitInPlace(FloatArray(dim) { (sum[it] / workVecs.size).toFloat() }) ?: continue
      val sims = FloatArray(workVecs.size) { idx ->
        var d = 0f
        val v = workVecs[idx]
        for (j in 0 until dim) d += v[j] * centroid[j]
        d
      }
      sims.sort()
      val cohesion = sims.average().toFloat()
      val p25 = sims[(sims.size - 1) / 4]
      profiles += FolderProfile(
        folderPath = rf.relPath,
        folderName = rf.folderName,
        fileCount = rf.fileCount,
        centroid = centroid,
        exemplars = workVecs,
        cohesion = cohesion,
        p25Internal = p25,
        centered = corpusMean != null,
        dominantCoarseKinds = rf.dominantKinds,
      )
    }
    return FolderProfilesResult(corpusMean, profiles)
  }

  /**
   * Updates an indexed file's location (`uri`, `rel_path`, `name`, and optional `mediastore_id`) and refreshes its
   * FTS `'name'` segment in-place so all existing embeddings, OCR, and text chunks stay warm with ZERO re-indexing.
   */
  fun updateFileLocation(
    fileId: Long,
    newUri: String,
    newRelPath: String,
    newName: String,
    newMediaStoreId: Long? = null,
  ): Boolean {
    if (readOnly) return false
    return write { db ->
      db.transaction {
        var existingVolume: String? = null
        var existingState: String? = null
        db.query("SELECT volume, state FROM files WHERE id = ?", fileId) { s ->
          existingVolume = s.getText(0)
          existingState = s.getText(1)
        }
        val vol = existingVolume ?: return@transaction false
        val canUpdateMsId = newMediaStoreId != null &&
          (db.long("SELECT id FROM files WHERE volume = ? AND mediastore_id = ? AND id != ?", vol, newMediaStoreId, fileId) == null)
        if (canUpdateMsId) {
          db.run(
            "UPDATE files SET uri = ?, rel_path = ?, name = ?, mediastore_id = ? WHERE id = ?",
            newUri, newRelPath, newName, newMediaStoreId, fileId,
          )
        } else {
          db.run(
            "UPDATE files SET uri = ?, rel_path = ?, name = ? WHERE id = ?",
            newUri, newRelPath, newName, fileId,
          )
        }
        if (existingState != FileState.SKIPPED.db) {
          deleteFoldRows(db, "s.file = ? AND s.kind = 'name'", fileId)
          db.run("DELETE FROM segments WHERE file = ? AND kind = 'name'", fileId)
          db.run("INSERT INTO segments(file, kind, modality) VALUES(?, 'name', 'none')", fileId)
          val segId = db.lastInsertId()
          val cleanName = HighlightMarkers.stripControlMarkers(newName)
          val cleanRel = HighlightMarkers.stripControlMarkers(newRelPath.trim('/').replace('/', ' '))
          db.run("INSERT INTO fts(rowid, name, body) VALUES(?, ?, ?)", segId, cleanName, cleanRel)
          val fold = ScriptNormalizer.buildSparseFold(cleanName, cleanRel)
          if (fold.isNotEmpty()) db.run("INSERT INTO fts_fold(rowid, fold) VALUES(?, ?)", segId, fold)
        }
        true
      }
    }
  }

  // ---- Clean & Reclaim queries (read-only + additive desktop caches; zero schema bump) -------------------------

  data class CachedFileHash(
    val fileId: Long,
    val size: Long,
    val mtime: Long,
    val prehash: ByteArray?,
    val fullHash: ByteArray?,
  ) {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is CachedFileHash) return false
      return fileId == other.fileId && size == other.size && mtime == other.mtime &&
        prehash.contentEquals(other.prehash) && fullHash.contentEquals(other.fullHash)
    }

    override fun hashCode(): Int {
      var r = fileId.hashCode()
      r = 31 * r + size.hashCode()
      r = 31 * r + mtime.hashCode()
      r = 31 * r + (prehash?.contentHashCode() ?: 0)
      r = 31 * r + (fullHash?.contentHashCode() ?: 0)
      return r
    }
  }

  /**
   * Stage-1 exact-duplicate pre-filter: returns groups of `>= 2` non-skipped files sharing the exact same positive
   * byte size, largest first (`0` disk I/O for unique-size files). Supports optional MCP URI scope & private-blur gates.
   */
  fun sameSizeCandidateGroups(
    includeSensitive: Boolean = false,
    limitGroups: Int = 2000,
    allowedUriPrefixes: List<String>? = null,
    allowedExactUris: Set<String> = emptySet(),
    excludedUriPrefixes: List<String> = emptyList(),
    excludedExactUris: Set<String> = emptySet(),
    excludePrivateBlurred: Boolean = false,
  ): List<List<IndexedFile>> = read { db ->
    if (limitGroups <= 0) return@read emptyList()
    fun buildFilter(args: MutableList<Any?>): String? {
      val sb = StringBuilder("state != 'skipped' AND size > 0")
      if (!includeSensitive) sb.append(" AND sensitive = 0")
      if (excludePrivateBlurred) {
        sb.append(" AND (looks_private IS NULL OR looks_private < ?)")
        args += com.craneai.findr.core.PrivateLook.THRESHOLD.toDouble()
      }
      if (!appendUriScopeSql(sb, args, "uri", allowedUriPrefixes, allowedExactUris, excludedUriPrefixes, excludedExactUris)) {
        return null
      }
      return sb.toString()
    }
    val outerArgs = ArrayList<Any?>()
    val outerFilter = buildFilter(outerArgs) ?: return@read emptyList()
    val innerArgs = ArrayList<Any?>()
    val innerFilter = buildFilter(innerArgs) ?: return@read emptyList()
    val allArgs = ArrayList<Any?>(outerArgs.size + innerArgs.size).apply {
      addAll(outerArgs)
      addAll(innerArgs)
    }
    val bySize = LinkedHashMap<Long, MutableList<IndexedFile>>()
    db.query(
      "SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files " +
        "WHERE $outerFilter AND size IN (SELECT size FROM files WHERE $innerFilter GROUP BY size HAVING COUNT(*) > 1) " +
        "ORDER BY size DESC, id ASC",
      *allArgs.toTypedArray(),
    ) { s ->
      val f = fileOf(s, sensitiveAt = 12, scoredAt = 13, dateAt = 14)
      bySize.getOrPut(f.sizeBytes) { ArrayList(4) }.add(f)
    }
    bySize.values.filter { it.size > 1 }.take(limitGroups)
  }

  /** Reads cached prehash/full_hash for [fileId] ONLY if `(size, mtime)` still match the file on disk. */
  fun readFileHash(fileId: Long, expectedSize: Long, expectedMtime: Long): CachedFileHash? {
    if (!hasFileHashesTable) return null
    return read { db ->
      var out: CachedFileHash? = null
      db.query("SELECT size, mtime, prehash, full_hash FROM file_hashes WHERE file_id = ?", fileId) { s ->
        val sz = s.getLong(0)
        val mt = s.getLong(1)
        if (sz == expectedSize && mt == expectedMtime) {
          val pre = if (s.isNull(2)) null else s.getBlob(2)
          val full = if (s.isNull(3)) null else s.getBlob(3)
          out = CachedFileHash(fileId, sz, mt, pre, full)
        }
      }
      out
    }
  }

  /** Persists computed prehash and/or full SHA-256 hash into the additive `file_hashes` cache. Safe no-op on read-only stores. */
  fun upsertFileHash(fileId: Long, size: Long, mtime: Long, prehash: ByteArray?, fullHash: ByteArray?) {
    if (readOnly) return
    write { db ->
      if (!hasFileHashesTable) {
        db.exec(CREATE_FILE_HASHES_SQL)
        hasFileHashesTable = true
      }
      db.run(
        "INSERT INTO file_hashes(file_id, size, mtime, prehash, full_hash) VALUES(?, ?, ?, ?, ?) " +
          "ON CONFLICT(file_id) DO UPDATE SET " +
          "size = excluded.size, " +
          "mtime = excluded.mtime, " +
          "prehash = COALESCE(excluded.prehash, CASE WHEN file_hashes.size = excluded.size AND file_hashes.mtime = excluded.mtime THEN file_hashes.prehash ELSE NULL END), " +
          "full_hash = COALESCE(excluded.full_hash, CASE WHEN file_hashes.size = excluded.size AND file_hashes.mtime = excluded.mtime THEN file_hashes.full_hash ELSE NULL END)",
        fileId, size, mtime, prehash, fullHash,
      )
    }
  }

  /** Reads all file IDs the user explicitly saved as "keep / never pre-select for Trash" in Clean. */
  fun readCleanKeepPrefs(): Set<Long> {
    if (!hasCleanKeepPrefsTable) return emptySet()
    return read { db ->
      val out = LinkedHashSet<Long>()
      db.query("SELECT file_id FROM clean_keep_prefs") { out.add(it.getLong(0)) }
      out
    }
  }

  /** Persists [keepIds] and removes [removeIds] in `clean_keep_prefs`. Safe no-op on read-only stores. */
  fun saveCleanKeepPrefs(
    keepIds: Collection<Long>,
    removeIds: Collection<Long> = emptyList(),
    nowMs: Long = System.currentTimeMillis(),
  ) {
    if (readOnly || (keepIds.isEmpty() && removeIds.isEmpty())) return
    write { db ->
      if (!hasCleanKeepPrefsTable) {
        db.exec(CREATE_CLEAN_KEEP_PREFS_SQL)
        hasCleanKeepPrefsTable = true
      }
      db.transaction {
        for (id in removeIds) db.run("DELETE FROM clean_keep_prefs WHERE file_id = ?", id)
        for (id in keepIds) {
          db.run(
            "INSERT INTO clean_keep_prefs(file_id, saved_at) VALUES(?, ?) " +
              "ON CONFLICT(file_id) DO UPDATE SET saved_at = excluded.saved_at",
            id, nowMs,
          )
        }
      }
    }
  }

  /** Clears all saved Clean keep preferences. Safe no-op on read-only stores. */
  fun clearCleanKeepPrefs() {
    if (readOnly || !hasCleanKeepPrefsTable) return
    write { db -> db.run("DELETE FROM clean_keep_prefs") }
  }

  /**
   * Streams unit-normalized EmbeddingGemma vectors (excluding CLIP) one file at a time in constant memory (`< 1 MB`),
   * ordered newest first (`date_ms`/`mtime DESC`).
   */
  fun streamFileEmbeddings(
    kinds: Set<FileKind>? = null,
    includeSensitive: Boolean = false,
    maxFiles: Int = 16_000,
    maxSegmentsPerFile: Int = 6,
    excludeFileId: Long? = null,
    onFileVectors: (IndexedFile, List<FloatArray>) -> Unit,
  ) {
    if (maxFiles <= 0 || maxSegmentsPerFile <= 0) return
    if (kinds != null && kinds.isEmpty()) return
    read { db ->
      val sidecar = fp16Sidecar
      val hasSidecar = sidecar != null && sidecar.size > 0
      val sens = if (includeSensitive) "" else " AND sensitive = 0"
      val kindClause = if (kinds == null) "" else " AND kind IN (${kindList(kinds)})"
      val exclClause = if (excludeFileId == null) "" else " AND id != $excludeFileId"
      val vecClause = if (hasSidecar) "(s.vec IS NOT NULL OR s.modality != 'none')" else "s.vec IS NOT NULL"
      val pageSize = 500
      val pageFiles = ArrayList<IndexedFile>(pageSize)
      val fileVecs = ArrayList<FloatArray>(maxSegmentsPerFile)
      var lastDateMs: Long? = null
      var lastId: Long = 0L
      var emitted = 0

      while (emitted < maxFiles) {
        pageFiles.clear()
        val cursorClause = if (lastDateMs == null) "" else " AND (date_ms < ? OR (date_ms = ? AND id > ?))"
        val queryArgs = if (lastDateMs == null) {
          arrayOf<Any?>(pageSize)
        } else {
          arrayOf<Any?>(lastDateMs, lastDateMs, lastId, pageSize)
        }
        var pageLastRawDateMs = 0L
        db.query(
          "SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files " +
            "WHERE state != 'skipped'$sens$kindClause$exclClause$cursorClause " +
            "ORDER BY date_ms DESC, id ASC LIMIT ?",
          *queryArgs,
        ) { s ->
          pageFiles += fileOf(s, sensitiveAt = 12, scoredAt = 13, dateAt = 14)
          pageLastRawDateMs = s.getLong(14)
        }
        if (pageFiles.isEmpty()) break
        lastDateMs = pageLastRawDateMs
        lastId = pageFiles.last().id

        for (file in pageFiles) {
          if (emitted >= maxFiles) break
          fileVecs.clear()
          db.query(
            "SELECT s.id, s.vec FROM segments s " +
              "WHERE s.file = ? AND s.modality != 'none' AND s.modality != 'clip' AND $vecClause " +
              "ORDER BY s.id ASC LIMIT ?",
            file.id,
            maxSegmentsPerFile,
          ) { s ->
            val segId = s.getLong(0)
            val blob = if (!s.isNull(1)) s.getBlob(1) else sidecar?.get(segId)
            if (blob != null && blob.size >= 4) {
              normalizeUnitInPlace(Fp16.blobToFloats(blob))?.let { fileVecs += it }
            }
          }
          if (fileVecs.isNotEmpty()) {
            emitted++
            onFileVectors(file, fileVecs)
          }
        }
        if (pageFiles.size < pageSize) break
      }
    }
  }

  /**
   * Reads bounded unit-normalized EmbeddingGemma vectors (excluding CLIP) grouped by file from `segments.vec` /
   * `Fp16Sidecar`. Prefer [streamFileEmbeddings] for large corpus scans.
   */
  fun embeddingVectorsForClean(
    kinds: Set<FileKind>? = null,
    includeSensitive: Boolean = false,
    limit: Int = 16_000,
    maxSegmentsPerFile: Int = 4,
  ): List<Pair<IndexedFile, List<FloatArray>>> {
    if (limit <= 0 || maxSegmentsPerFile <= 0) return emptyList()
    val out = ArrayList<Pair<IndexedFile, List<FloatArray>>>()
    streamFileEmbeddings(
      kinds = kinds,
      includeSensitive = includeSensitive,
      maxFiles = limit,
      maxSegmentsPerFile = maxSegmentsPerFile,
    ) { file, vecs ->
      out += file to ArrayList(vecs)
    }
    return out
  }

  /**
   * Reads up to [maxSegments] unit-normalized EmbeddingGemma vectors (excluding CLIP) for a single indexed [fileId],
   * regardless of file age or corpus size limit, so `Select similar…` works on 30k+ file indexes in bounded memory.
   */
  fun embeddingVectorsOfFile(fileId: Long, maxSegments: Int = 24): List<FloatArray> = read { db ->
    if (maxSegments <= 0) return@read emptyList()
    val sidecar = fp16Sidecar
    val hasSidecar = sidecar != null && sidecar.size > 0
    val vecClause = if (hasSidecar) "(s.vec IS NOT NULL OR s.modality != 'none')" else "s.vec IS NOT NULL"
    val out = ArrayList<FloatArray>()
    db.query(
      "SELECT s.id, s.vec FROM segments s " +
        "WHERE s.file = ? AND s.modality != 'none' AND s.modality != 'clip' AND $vecClause " +
        "ORDER BY s.id ASC LIMIT ?",
      fileId,
      maxSegments,
    ) { s ->
      val segId = s.getLong(0)
      val blob = if (!s.isNull(1)) s.getBlob(1) else sidecar?.get(segId)
      if (blob != null && blob.size >= 4) {
        normalizeUnit(Fp16.blobToFloats(blob))?.let { out.add(it) }
      }
    }
    out
  }

  data class FolderCentroid(
    val folderPath: String,
    val folderName: String,
    val fileCount: Int,
    val vector: FloatArray,
  ) {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is FolderCentroid) return false
      return folderPath == other.folderPath && folderName == other.folderName &&
        fileCount == other.fileCount && vector.contentEquals(other.vector)
    }

    override fun hashCode(): Int {
      var r = folderPath.hashCode()
      r = 31 * r + folderName.hashCode()
      r = 31 * r + fileCount
      r = 31 * r + vector.contentHashCode()
      return r
    }
  }

  data class StoredOrgBatch(
    val id: String,
    val createdAtMs: Long,
    val sourceLabel: String,
    val strategy: String,
    val fileCount: Int,
    val folderCount: Int,
    val undoneAtMs: Long? = null,
  )

  data class StoredOrgMove(
    val id: Long = 0L,
    val batchId: String,
    val fileId: Long,
    val originalPath: String,
    val destPath: String,
    val createdDir: String? = null,
  )

  /**
   * Returns indexed files located inside [folderPath] (either immediate direct children when [directChildrenOnly] is
   * true, or recursively when false), ordered newest first. Handles both lexical and symlink-resolved canonical URIs.
   */
  fun indexedFilesInFolder(
    folderPath: String,
    directChildrenOnly: Boolean = true,
    includeSensitive: Boolean = false,
    excludePrivateBlurred: Boolean = false,
    limit: Int = 10_000,
  ): List<IndexedFile> = read { db ->
    if (limit <= 0 || folderPath.isBlank()) return@read emptyList()
    val prefixes = LinkedHashSet<String>()
    fun addPrefix(raw: String) {
      val uri = runCatching { File(raw).toPath().toAbsolutePath().normalize().toUri().toString() }.getOrNull() ?: return
      prefixes += if (uri.endsWith("/")) uri else "$uri/"
    }
    addPrefix(folderPath)
    runCatching { File(folderPath).canonicalPath }.getOrNull()?.let { addPrefix(it) }
    if (prefixes.isEmpty()) return@read emptyList()

    val args = ArrayList<Any?>()
    val sb = StringBuilder("SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files WHERE state != 'skipped'")
    if (!includeSensitive) sb.append(" AND sensitive = 0")
    if (excludePrivateBlurred) {
      sb.append(" AND (looks_private IS NULL OR looks_private < ?)")
      args += com.craneai.findr.core.PrivateLook.THRESHOLD.toDouble()
    }
    sb.append(" AND (")
    prefixes.forEachIndexed { idx, p ->
      if (idx > 0) sb.append(" OR ")
      val (lo, hi) = uriPrefixBounds(p)
      sb.append("(uri >= ? AND uri < ?)")
      args += lo
      args += hi
    }
    sb.append(") ORDER BY (CASE WHEN date_ms > 0 THEN date_ms ELSE mtime END) DESC, id ASC")
    val out = ArrayList<IndexedFile>()
    db.query(sb.toString(), *args.toTypedArray()) { s ->
      if (out.size >= limit) return@query
      val f = fileOf(s, sensitiveAt = 12, scoredAt = 13, dateAt = 14)
      if (directChildrenOnly) {
        val matched = prefixes.firstOrNull { f.uri.startsWith(it) } ?: return@query
        val rest = f.uri.substring(matched.length)
        if ('/' in rest) return@query
      }
      out += f
    }
    out
  }

  /**
   * Computes L2-normalized mean embedding vectors per existing parent directory (grouped from `files.uri`) in
   * constant memory (`< 4 MB` heap even on 1.6M+ segment indexes).
   */
  fun folderCentroids(
    excludePrefix: String? = null,
    minFiles: Int = 3,
    includeSensitive: Boolean = false,
    maxFolders: Int = 200,
    maxFilesPerFolder: Int = 25,
    maxSegmentsPerFile: Int = 4,
  ): List<FolderCentroid> {
    if (maxFolders <= 0 || minFiles <= 0 || maxFilesPerFolder <= 0 || maxSegmentsPerFile <= 0) return emptyList()
    val excludedDirs = HashSet<String>()
    if (!excludePrefix.isNullOrBlank()) {
      runCatching { File(excludePrefix).toPath().toAbsolutePath().normalize().toString() }.getOrNull()?.let { excludedDirs += it }
      runCatching { File(excludePrefix).canonicalPath }.getOrNull()?.let { excludedDirs += it }
    }
    fun isExcludedDir(dirPath: String): Boolean {
      if (excludedDirs.isEmpty()) return false
      val norm = runCatching { File(dirPath).canonicalPath }.getOrDefault(dirPath)
      return excludedDirs.any { ex ->
        norm == ex || norm.startsWith("$ex${File.separator}") || dirPath == ex || dirPath.startsWith("$ex${File.separator}")
      }
    }
    val repCap = (maxFilesPerFolder + 8).coerceAtLeast(minFiles)
    class FolderBucket(var totalCount: Int = 0, val repFileIds: ArrayList<Long> = ArrayList(minOf(repCap, 32)))
    val rawBuckets = HashMap<String, FolderBucket>()
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    read { db ->
      db.query("SELECT id, uri FROM files WHERE state != 'skipped'$sens ORDER BY date_ms DESC, id ASC") { s ->
        val id = s.getLong(0)
        val uri = s.getText(1)
        val slash = uri.lastIndexOf('/')
        if (slash <= 7) return@query
        val parentUri = uri.substring(0, slash)
        val b = rawBuckets.getOrPut(parentUri) { FolderBucket() }
        b.totalCount++
        if (b.repFileIds.size < repCap) b.repFileIds += id
      }
    }
    if (rawBuckets.isEmpty()) return emptyList()
    val canonicalBuckets = HashMap<String, FolderBucket>()
    for ((parentUri, b) in rawBuckets) {
      val dirPath = runCatching { java.nio.file.Paths.get(java.net.URI(parentUri)).toFile().canonicalPath }.getOrNull() ?: continue
      if (dirPath.isBlank() || isExcludedDir(dirPath)) continue
      val merged = canonicalBuckets.getOrPut(dirPath) { FolderBucket() }
      merged.totalCount += b.totalCount
      for (id in b.repFileIds) {
        if (merged.repFileIds.size >= repCap) break
        merged.repFileIds += id
      }
    }
    val candidates = canonicalBuckets.entries
      .filter { it.value.totalCount >= minFiles }
      .sortedWith(compareByDescending<Map.Entry<String, FolderBucket>> { it.value.totalCount }.thenBy { it.key })
      .take(maxFolders)
    if (candidates.isEmpty()) return emptyList()
    return read { db ->
      val sidecar = fp16Sidecar
      val hasSidecar = sidecar != null && sidecar.size > 0
      val vecClause = if (hasSidecar) "(s.vec IS NOT NULL OR s.modality != 'none')" else "s.vec IS NOT NULL"
      val out = ArrayList<FolderCentroid>(candidates.size)
      for ((dirPath, bucket) in candidates) {
        var folderSum: DoubleArray? = null
        var embeddedFiles = 0
        for (fileId in bucket.repFileIds) {
          if (embeddedFiles >= maxFilesPerFolder) break
          var fileMean: DoubleArray? = null
          var validSegs = 0
          db.query(
            "SELECT s.id, s.vec FROM segments s " +
              "WHERE s.file = ? AND s.modality != 'none' AND s.modality != 'clip' AND $vecClause " +
              "ORDER BY s.id ASC LIMIT ?",
            fileId, maxSegmentsPerFile,
          ) { s ->
            val segId = s.getLong(0)
            val blob = if (!s.isNull(1)) s.getBlob(1) else sidecar?.get(segId)
            if (blob != null && blob.size >= 4) {
              val unit = normalizeUnitInPlace(Fp16.blobToFloats(blob)) ?: return@query
              val acc = fileMean ?: DoubleArray(unit.size).also { fileMean = it }
              if (acc.size == unit.size) {
                for (i in unit.indices) acc[i] += unit[i].toDouble()
                validSegs++
              }
            }
          }
          val fm = fileMean
          if (fm == null || validSegs == 0) continue
          val fileUnit = normalizeUnit(FloatArray(fm.size) { (fm[it] / validSegs).toFloat() }) ?: continue
          val fSum = folderSum ?: DoubleArray(fileUnit.size).also { folderSum = it }
          if (fSum.size != fileUnit.size) continue
          for (i in fileUnit.indices) fSum[i] += fileUnit[i].toDouble()
          embeddedFiles++
        }
        val fSum = folderSum
        if (fSum != null && embeddedFiles >= minFiles) {
          val unit = normalizeUnit(FloatArray(fSum.size) { (fSum[it] / embeddedFiles).toFloat() }) ?: continue
          val name = File(dirPath).name.ifBlank { dirPath }
          out += FolderCentroid(folderPath = dirPath, folderName = name, fileCount = bucket.totalCount, vector = unit)
        }
      }
      out.sortWith(compareByDescending<FolderCentroid> { it.fileCount }.thenBy { it.folderPath })
      out
    }
  }

  /**
   * Desktop filesystem [FolderProfile] builder grouped by canonical directory path from `files.uri`
   * (used by Desktop Organize Folder Magnet; keeps Android's `rel_path`-based [folderProfiles] untouched).
   */
  fun desktopFolderProfiles(
    excludePrefix: String? = null,
    minFiles: Int = 4,
    includeSensitive: Boolean = false,
    maxFolders: Int = 200,
    maxFilesPerFolder: Int = 20,
    maxSegmentsPerFile: Int = 4,
    excludeExactOnly: Boolean = false,
  ): FolderProfilesResult {
    if (maxFolders <= 0 || minFiles <= 0 || maxFilesPerFolder <= 0 || maxSegmentsPerFile <= 0) {
      return FolderProfilesResult(null, emptyList())
    }
    val excludedDirs = HashSet<String>()
    if (!excludePrefix.isNullOrBlank()) {
      runCatching { File(excludePrefix).toPath().toAbsolutePath().normalize().toString() }.getOrNull()?.let { excludedDirs += it }
      runCatching { File(excludePrefix).canonicalPath }.getOrNull()?.let { excludedDirs += it }
    }
    fun isExcludedDir(dirPath: String): Boolean {
      if (excludedDirs.isEmpty()) return false
      val norm = runCatching { File(dirPath).canonicalPath }.getOrDefault(dirPath)
      return if (excludeExactOnly) {
        excludedDirs.any { ex -> norm == ex || dirPath == ex }
      } else {
        excludedDirs.any { ex ->
          norm == ex || norm.startsWith("$ex${File.separator}") || dirPath == ex || dirPath.startsWith("$ex${File.separator}")
        }
      }
    }
    val repCap = (maxFilesPerFolder + 8).coerceAtLeast(minFiles)
    class ProfileBucket(
      var totalCount: Int = 0,
      val repFileIds: ArrayList<Long> = ArrayList(minOf(repCap, 32)),
      val kindCounts: HashMap<String, Int> = HashMap(6),
    )
    val rawBuckets = HashMap<String, ProfileBucket>()
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    read { db ->
      db.query("SELECT id, uri, kind FROM files WHERE state != 'skipped'$sens ORDER BY date_ms DESC, id ASC") { s ->
        val id = s.getLong(0)
        val uri = s.getText(1)
        val kindStr = s.getText(2)
        val slash = uri.lastIndexOf('/')
        if (slash <= 7) return@query
        val parentUri = uri.substring(0, slash)
        val b = rawBuckets.getOrPut(parentUri) { ProfileBucket() }
        b.totalCount++
        val coarse = coarseKindOf(runCatching { FileKind.valueOf(kindStr) }.getOrDefault(FileKind.OTHER))
        b.kindCounts[coarse] = (b.kindCounts[coarse] ?: 0) + 1
        if (b.repFileIds.size < repCap) b.repFileIds += id
      }
    }
    if (rawBuckets.isEmpty()) return FolderProfilesResult(null, emptyList())
    val canonicalBuckets = HashMap<String, ProfileBucket>()
    for ((parentUri, b) in rawBuckets) {
      val dirPath = runCatching { java.nio.file.Paths.get(java.net.URI(parentUri)).toFile().canonicalPath }.getOrNull() ?: continue
      if (dirPath.isBlank() || isExcludedDir(dirPath) || isJunkFolderForMagnet(dirPath)) continue
      val merged = canonicalBuckets.getOrPut(dirPath) { ProfileBucket() }
      merged.totalCount += b.totalCount
      for ((k, c) in b.kindCounts) merged.kindCounts[k] = (merged.kindCounts[k] ?: 0) + c
      for (id in b.repFileIds) {
        if (merged.repFileIds.size >= repCap) break
        merged.repFileIds += id
      }
    }
    val candidates = canonicalBuckets.entries
      .filter { it.value.totalCount >= minFiles }
      .sortedWith(compareByDescending<Map.Entry<String, ProfileBucket>> { it.value.totalCount }.thenBy { it.key })
      .take(maxFolders)
    if (candidates.isEmpty()) return FolderProfilesResult(null, emptyList())
    val exemplarCap = minOf(16, maxFilesPerFolder)
    data class RawFolderVecs(
      val dirPath: String,
      val totalCount: Int,
      val kindCounts: Map<String, Int>,
      val vecs: List<FloatArray>,
    )
    val rawFolders = ArrayList<RawFolderVecs>(candidates.size)
    var corpusSum: DoubleArray? = null
    var corpusVecCount = 0
    read { db ->
      val sidecar = fp16Sidecar
      val hasSidecar = sidecar != null && sidecar.size > 0
      val vecClause = if (hasSidecar) "(s.vec IS NOT NULL OR s.modality != 'none')" else "s.vec IS NOT NULL"
      for ((dirPath, bucket) in candidates) {
        val folderVecs = ArrayList<FloatArray>(exemplarCap)
        for (fileId in bucket.repFileIds) {
          if (folderVecs.size >= exemplarCap) break
          var fileMean: DoubleArray? = null
          var validSegs = 0
          db.query(
            "SELECT s.id, s.vec FROM segments s " +
              "WHERE s.file = ? AND s.modality NOT IN ('none', 'clip', 'sound') AND $vecClause " +
              "ORDER BY s.id ASC LIMIT ?",
            fileId, maxSegmentsPerFile,
          ) { s ->
            val segId = s.getLong(0)
            val blob = if (!s.isNull(1)) s.getBlob(1) else sidecar?.get(segId)
            if (blob != null && blob.size >= 4) {
              val unit = normalizeUnitInPlace(Fp16.blobToFloats(blob)) ?: return@query
              val acc = fileMean ?: DoubleArray(unit.size).also { fileMean = it }
              if (acc.size == unit.size) {
                for (i in unit.indices) acc[i] += unit[i].toDouble()
                validSegs++
              }
            }
          }
          val fm = fileMean
          if (fm == null || validSegs == 0) continue
          val fileUnit = normalizeUnit(FloatArray(fm.size) { (fm[it] / validSegs).toFloat() }) ?: continue
          folderVecs += fileUnit
        }
        if (folderVecs.size >= minFiles) {
          rawFolders += RawFolderVecs(dirPath, bucket.totalCount, bucket.kindCounts, folderVecs)
          for (v in folderVecs) {
            val cSum = corpusSum ?: DoubleArray(v.size).also { corpusSum = it }
            if (cSum.size == v.size) {
              for (i in v.indices) cSum[i] += v[i].toDouble()
              corpusVecCount++
            }
          }
        }
      }
    }
    if (rawFolders.isEmpty()) return FolderProfilesResult(null, emptyList())
    val cSum = corpusSum
    val rawMean = if (cSum != null && corpusVecCount > 0) FloatArray(cSum.size) { (cSum[it] / corpusVecCount).toFloat() } else null
    val meanNorm = rawMean?.let { l2Norm(it) } ?: 0f
    val shouldCenter = rawFolders.size >= 4 && rawMean != null && meanNorm in 0.20f..0.96f
    val corpusMean = if (shouldCenter) rawMean else null
    val profiles = ArrayList<FolderProfile>(rawFolders.size)
    for (rf in rawFolders) {
      val working = if (corpusMean != null) rf.vecs.mapNotNull { v -> subtractAndNormalize(v, corpusMean) } else rf.vecs
      if (working.size < minFiles) continue
      val dimSize = working[0].size
      val sum = DoubleArray(dimSize)
      for (v in working) {
        if (v.size != dimSize) continue
        for (i in 0 until dimSize) sum[i] += v[i].toDouble()
      }
      val centroid = normalizeUnit(FloatArray(dimSize) { (sum[it] / working.size).toFloat() }) ?: continue
      val sims = DoubleArray(working.size) { i -> dotProduct(working[i], centroid).toDouble() }
      sims.sort()
      val cohesion = sims.average().toFloat()
      val p25 = percentileSorted(sims, 0.25).toFloat()
      val totalKindCount = rf.kindCounts.values.sum().coerceAtLeast(1)
      val domKinds = rf.kindCounts.entries
        .filter { (_, c) -> c.toFloat() / totalKindCount.toFloat() >= 0.20f }
        .mapTo(LinkedHashSet()) { it.key }
      if (domKinds.isEmpty()) rf.kindCounts.maxByOrNull { it.value }?.key?.let { domKinds += it }
      val name = File(rf.dirPath).name.ifBlank { rf.dirPath }
      profiles += FolderProfile(
        folderPath = rf.dirPath,
        folderName = name,
        fileCount = rf.totalCount,
        centroid = centroid,
        exemplars = working,
        cohesion = cohesion,
        p25Internal = p25,
        centered = shouldCenter,
        dominantCoarseKinds = domKinds,
      )
    }
    profiles.sortWith(compareByDescending<FolderProfile> { it.fileCount }.thenBy { it.folderPath })
    return FolderProfilesResult(corpusMean = corpusMean, profiles = profiles)
  }

  /** Persists a completed organization batch and all its atomic moves in one transaction. Safe no-op on read-only stores. */
  fun saveOrganizationBatch(batch: StoredOrgBatch, moves: List<StoredOrgMove>) {
    if (readOnly) return
    write { db ->
      db.transaction {
        if (!hasOrganizationTables) {
          db.exec(CREATE_ORG_BATCHES_SQL)
          db.exec(CREATE_ORG_MOVES_SQL)
          hasOrganizationTables = true
        }
        db.run(
          "INSERT OR REPLACE INTO organization_batches(id, created_at, source_label, strategy, file_count, folder_count, undone_at) " +
            "VALUES(?, ?, ?, ?, ?, ?, ?)",
          batch.id, batch.createdAtMs, batch.sourceLabel, batch.strategy, batch.fileCount, batch.folderCount, batch.undoneAtMs,
        )
        for (m in moves) {
          db.run(
            "INSERT INTO organization_moves(batch_id, file_id, original_path, dest_path, created_dir) VALUES(?, ?, ?, ?, ?)",
            batch.id, m.fileId, m.originalPath, m.destPath, m.createdDir,
          )
        }
      }
    }
  }

  /** Reads a single organization batch header by [batchId], or null if missing. */
  fun readOrganizationBatch(batchId: String): StoredOrgBatch? {
    if (!hasOrganizationTables || batchId.isBlank()) return null
    return read { db ->
      var found: StoredOrgBatch? = null
      db.query(
        "SELECT id, created_at, source_label, strategy, file_count, folder_count, undone_at " +
          "FROM organization_batches WHERE id = ? LIMIT 1",
        batchId,
      ) { s ->
        found = StoredOrgBatch(
          id = s.getText(0),
          createdAtMs = s.getLong(1),
          sourceLabel = s.getText(2),
          strategy = s.getText(3),
          fileCount = s.getLong(4).toInt(),
          folderCount = s.getLong(5).toInt(),
          undoneAtMs = s.longOrNull(6),
        )
      }
      found
    }
  }

  /** Lists recent organization batches (newest first). */
  fun listOrganizationBatches(limit: Int = 30): List<StoredOrgBatch> {
    if (!hasOrganizationTables || limit <= 0) return emptyList()
    return read { db ->
      val out = ArrayList<StoredOrgBatch>()
      db.query(
        "SELECT id, created_at, source_label, strategy, file_count, folder_count, undone_at " +
          "FROM organization_batches ORDER BY created_at DESC LIMIT ?",
        limit,
      ) { s ->
        out += StoredOrgBatch(
          id = s.getText(0),
          createdAtMs = s.getLong(1),
          sourceLabel = s.getText(2),
          strategy = s.getText(3),
          fileCount = s.getLong(4).toInt(),
          folderCount = s.getLong(5).toInt(),
          undoneAtMs = s.longOrNull(6),
        )
      }
      out
    }
  }

  /** Reads all moves recorded for [batchId] in original application order (`id ASC`). */
  fun readOrganizationMoves(batchId: String): List<StoredOrgMove> {
    if (!hasOrganizationTables || batchId.isBlank()) return emptyList()
    return read { db ->
      val out = ArrayList<StoredOrgMove>()
      db.query(
        "SELECT id, batch_id, file_id, original_path, dest_path, created_dir " +
          "FROM organization_moves WHERE batch_id = ? ORDER BY id ASC",
        batchId,
      ) { s ->
        out += StoredOrgMove(
          id = s.getLong(0),
          batchId = s.getText(1),
          fileId = s.getLong(2),
          originalPath = s.getText(3),
          destPath = s.getText(4),
          createdDir = s.textOrNull(5),
        )
      }
      out
    }
  }

  /** Marks [batchId] as undone at [undoneAtMs]. Safe no-op on read-only stores. */
  fun markOrganizationBatchUndone(batchId: String, undoneAtMs: Long) {
    if (readOnly || !hasOrganizationTables) return
    write { db -> db.run("UPDATE organization_batches SET undone_at = ? WHERE id = ?", undoneAtMs, batchId) }
  }

  private fun normalizeUnit(vec: FloatArray): FloatArray? {
    var sumSq = 0.0
    for (v in vec) sumSq += v.toDouble() * v.toDouble()
    if (sumSq <= 1e-12) return null
    val inv = (1.0 / kotlin.math.sqrt(sumSq)).toFloat()
    return FloatArray(vec.size) { vec[it] * inv }
  }

  private fun l2Norm(vec: FloatArray): Float {
    var sumSq = 0.0
    for (v in vec) sumSq += v.toDouble() * v.toDouble()
    return kotlin.math.sqrt(sumSq).toFloat()
  }

  private fun subtractAndNormalize(vec: FloatArray, mean: FloatArray): FloatArray? {
    if (vec.size != mean.size) return null
    val shifted = FloatArray(vec.size) { vec[it] - mean[it] }
    return normalizeUnitInPlace(shifted)
  }

  private fun dotProduct(a: FloatArray, b: FloatArray): Float {
    var s = 0f
    for (i in a.indices) s += a[i] * b[i]
    return s
  }

  private fun percentileSorted(sorted: DoubleArray, q: Double): Double {
    if (sorted.isEmpty()) return 0.0
    if (sorted.size == 1) return sorted[0]
    val pos = q.coerceIn(0.0, 1.0) * (sorted.size - 1)
    val lo = pos.toInt()
    val hi = (lo + 1).coerceAtMost(sorted.size - 1)
    val frac = pos - lo
    return sorted[lo] * (1.0 - frac) + sorted[hi] * frac
  }

  /** Returns non-skipped screenshots whose authentic capture/modified timestamp is strictly older than [cutoffMs]. */
  fun screenshotsOlderThan(
    cutoffMs: Long,
    includeSensitive: Boolean = false,
    limit: Int = 500,
  ): List<IndexedFile> = read { db ->
    if (limit <= 0) return@read emptyList()
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    val out = ArrayList<IndexedFile>()
    db.query(
      "SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files " +
        "WHERE state != 'skipped' AND kind = 'SCREENSHOT'$sens " +
        "AND (CASE WHEN date_ms > 0 THEN date_ms ELSE mtime END) > 0 " +
        "AND (CASE WHEN date_ms > 0 THEN date_ms ELSE mtime END) < ? " +
        "ORDER BY (CASE WHEN date_ms > 0 THEN date_ms ELSE mtime END) ASC, id ASC LIMIT ?",
      cutoffMs,
      limit,
    ) { s -> out += fileOf(s, sensitiveAt = 12, scoredAt = 13, dateAt = 14) }
    out
  }

  /** Returns non-skipped files at least [minBytes] in size, largest first. */
  fun largeFilesAtLeast(
    minBytes: Long,
    includeSensitive: Boolean = false,
    limit: Int = 500,
  ): List<IndexedFile> = read { db ->
    if (limit <= 0 || minBytes <= 0L) return@read emptyList()
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    val out = ArrayList<IndexedFile>()
    db.query(
      "SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files " +
        "WHERE state != 'skipped'$sens AND size >= ? " +
        "ORDER BY size DESC, id ASC LIMIT ?",
      minBytes,
      limit,
    ) { s -> out += fileOf(s, sensitiveAt = 12, scoredAt = 13, dateAt = 14) }
    out
  }

  /** Visual embedding tagged with its exact [modality] (`"image"` vs `"clip"`) so dissimilar embedding spaces are never mixed. */
  class CleanImageVector(
    val file: IndexedFile,
    val modality: String,
    val vector: FloatArray,
  )

  /**
   * Fast aggregate fingerprint of the visible file + vector corpus for [com.craneai.findr.clean.CleanSnapshotCache]
   * invalidation (`1` indexed SQLite aggregate + `2` meta lookups, `< 2 ms`).
   */
  fun cleanFingerprint(includeSensitive: Boolean = false): String = read { db ->
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    var count = 0L
    var sumSize = 0L
    var maxMtime = 0L
    var maxId = 0L
    db.query(
      "SELECT COUNT(*), COALESCE(SUM(size), 0), COALESCE(MAX(mtime), 0), COALESCE(MAX(id), 0) " +
        "FROM files WHERE state != 'skipped'$sens",
    ) { s ->
      count = s.getLong(0)
      sumSize = s.getLong(1)
      maxMtime = s.getLong(2)
      maxId = s.getLong(3)
    }
    val vGen = db.long("SELECT CAST(value AS INTEGER) FROM meta WHERE key = ?", Schema.Meta.VEC_GEN) ?: 0L
    val qGen = db.long("SELECT CAST(value AS INTEGER) FROM meta WHERE key = ?", Schema.Meta.VEC_GEN_QUICK) ?: 0L
    "$count:$sumSize:$maxMtime:$maxId:$vGen:$qGen:${if (includeSensitive) 1 else 0}"
  }

  /**
   * Returns bounded primary unit-normalized visual vectors for `IMAGE` / `SCREENSHOT` files (preferring full `image`
   * embeddings and falling back to `clip` quick-look vectors when full embeddings are not yet present), tagged with
   * their exact modality. Uses chunked `WHERE file IN (...)` SQLite queries (eliminating N+1 query storms!).
   * Returns `emptyList()` cleanly on Android Go / zero-vector corpora.
   */
  fun imageVectorsForClean(
    includeSensitive: Boolean = false,
    limit: Int = 4000,
  ): List<CleanImageVector> = read { db ->
    if (limit <= 0) return@read emptyList()
    val sens = if (includeSensitive) "" else " AND sensitive = 0"
    val candidates = ArrayList<IndexedFile>(minOf(limit, 1024))
    db.query(
      "SELECT $FILE_COLUMNS, sensitive, looks_private, date_ms FROM files " +
        "WHERE state != 'skipped' AND kind IN ('IMAGE', 'SCREENSHOT')$sens " +
        "ORDER BY date_ms DESC, id ASC LIMIT ?",
      limit,
    ) { s -> candidates += fileOf(s, sensitiveAt = 12, scoredAt = 13, dateAt = 14) }
    if (candidates.isEmpty()) return@read emptyList()

    val imgByFile = HashMap<Long, ByteArray>(candidates.size)
    val clipByFile = HashMap<Long, ByteArray>(candidates.size)
    candidates.chunked(400).forEach { chunk ->
      val inClause = chunk.joinToString(",") { it.id.toString() }
      db.query(
        "SELECT file, modality, vec FROM segments " +
          "WHERE file IN ($inClause) AND modality IN ('image', 'clip') AND vec IS NOT NULL " +
          "ORDER BY id ASC",
      ) { s ->
        if (s.isNull(2)) return@query
        val fid = s.getLong(0)
        val mod = s.getText(1)
        if (mod == "image") {
          if (fid !in imgByFile) imgByFile[fid] = s.getBlob(2)
        } else if (mod == "clip") {
          if (fid !in clipByFile) clipByFile[fid] = s.getBlob(2)
        }
      }
    }

    val out = ArrayList<CleanImageVector>(candidates.size)
    for (file in candidates) {
      val img = imgByFile[file.id]
      val clip = clipByFile[file.id]
      val (chosenMod, bytes) = when {
        img != null -> "image" to img
        clip != null -> "clip" to clip
        else -> continue
      }
      if (bytes.size < 4) continue
      val unit = normalizeUnitInPlace(Fp16.blobToFloats(bytes)) ?: continue
      out += CleanImageVector(file = file, modality = chosenMod, vector = unit)
    }
    out
  }

  /** Files per kind and state: the first of [stats]' counts, alone, for callers that only need to know what is still waiting. */
  private fun fileCounts(db: Db): Map<FileKind, MutableMap<FileState, Int>> {
    val byKind = HashMap<FileKind, MutableMap<FileState, Int>>()
    db.query("SELECT kind, state, COUNT(*) FROM files GROUP BY kind, state") {
      val kind = runCatching { FileKind.valueOf(it.getText(0)) }.getOrNull() ?: return@query
      byKind.getOrPut(kind) { HashMap() }[FileState.of(it.getText(1))] = it.getLong(2).toInt()
    }
    return byKind
  }

  /**
   * Files of [kinds] that still need reading: exactly `stats().waiting(kinds)`, without the other counts [stats] makes. Those scan
   * every segment and its vector (about 0.8 s on a phone at 100,000 vectors), and a search asks this on every keystroke.
   */
  fun waiting(kinds: Set<FileKind>): Int = cachedFileCounts().waiting(kinds)

  private fun cachedFileCounts(): IndexStats = cached("fileStats") { db -> IndexStats(fileCounts(db), 0, 0, 0) }

  /**
   * The cheap half of [stats]: files per kind and state, nothing else ([IndexStats.segments], vectors and the quick-look counts are 0).
   * It reads the files table only and is kept until the next write finishes, so asking again and again (the desktop's status, the phone's
   * search on every keystroke) costs nothing while the index is quiet.
   */
  fun fileStats(): IndexStats = cachedFileCounts().copy(bytesOnDisk = bytesOnDisk())

  /**
   * Live visible file counts grouped into each [KindFilter] bucket (excluding `skipped` and [FileKind.OTHER], and
   * hiding sensitive files unless [includeSensitive] is true). Cached until the next write finishes.
   */
  fun visibleKindCounts(includeSensitive: Boolean): Map<KindFilter, Int> = cached("visibleKindCounts:$includeSensitive") { db ->
    val raw = HashMap<FileKind, Int>()
    val sql = if (includeSensitive) {
      "SELECT kind, COUNT(*) FROM files WHERE state != 'skipped' AND kind != 'OTHER' GROUP BY kind"
    } else {
      "SELECT kind, COUNT(*) FROM files WHERE state != 'skipped' AND kind != 'OTHER' AND sensitive = 0 GROUP BY kind"
    }
    db.query(sql) {
      val kind = runCatching { FileKind.valueOf(it.getText(0)) }.getOrNull() ?: return@query
      raw[kind] = it.getLong(1).toInt()
    }
    buildMap {
      for (filter in KindFilter.entries) {
        val count = if (filter == KindFilter.ALL) {
          raw.values.sum()
        } else {
          filter.kinds.sumOf { raw[it] ?: 0 }
        }
        put(filter, count)
      }
    }
  }

  /** [stats]: the files' counts, with the size on disk as it is now. The heavy counts over every segment are kept until the next write. */
  fun stats(): IndexStats {
    val f = cachedFileCounts()
    val h = cached("segmentStats") { db -> segmentCounts(db) }
    return IndexStats(f.byKindAndState, h.segments, h.vectors, bytesOnDisk(), h.quickOnly, h.quickUnreadable, h.tooLarge)
  }

  private fun segmentCounts(db: Db): IndexStats {
    val byKind = emptyMap<FileKind, Map<FileState, Int>>()
    var segments = 0; var vectors = 0
    db.query("SELECT COUNT(*), COUNT(vec) FROM segments WHERE kind != 'name'") { segments = it.getLong(0).toInt(); vectors = it.getLong(1).toInt() }
    val quick = HashMap<FileKind, Int>()
    val unreadable = HashMap<FileKind, Int>()
    // Single pass over the covering partial index `segments_clip(file, vec IS NOT NULL) WHERE modality = 'clip'`.
    db.query(
      "SELECT f.kind, (s.vec IS NOT NULL), COUNT(DISTINCT s.file) FROM segments s JOIN files f ON f.id = s.file " +
        "WHERE s.modality = 'clip' AND f.state NOT IN ('understood', 'skipped', 'failed') GROUP BY f.kind, (s.vec IS NOT NULL)",
    ) {
      val kind = runCatching { FileKind.valueOf(it.getText(0)) }.getOrNull() ?: return@query
      val hasVec = it.getLong(1) != 0L
      val count = it.getLong(2).toInt()
      if (count > 0) {
        if (hasVec) quick[kind] = count else unreadable[kind] = count
      }
    }
    val tooLarge = (db.long("SELECT COUNT(*) FROM files WHERE state = 'failed' AND detail = ?", TOO_LARGE_DETAIL) ?: 0).toInt()
    return IndexStats(byKind, segments, vectors, 0, quick, unreadable, tooLarge)
  }

  /** What the crawl knows, per kind, of the files that will be read (skipped ones left out): the input of the storage estimate. */
  fun storageTotals(): List<StorageEstimate.KindTotals> = read { db ->
    val out = ArrayList<StorageEstimate.KindTotals>()
    db.query("SELECT kind, COUNT(*), COALESCE(SUM(size), 0), COALESCE(SUM(duration_ms), 0) FROM files WHERE state != 'skipped' GROUP BY kind") {
      val kind = runCatching { FileKind.valueOf(it.getText(0)) }.getOrNull() ?: return@query
      out += StorageEstimate.KindTotals(kind, it.getLong(1).toInt(), it.getLong(2), it.getLong(3))
    }
    out
  }

  /** The write-ahead log's size on disk. It grows with every batch and only shrinks when checkpointed with TRUNCATE. */
  fun walBytes(): Long = walBytesOf(file)

  /**
   * Folds the write-ahead log back into the database when it has grown past [aboveBytes] (0: always).
   *
   * Mid-run calls (`aboveBytes > 0`, `truncate = false`) use non-blocking `PASSIVE` checkpoints so concurrent search
   * readers are never stalled, escalating to `TRUNCATE` only when the WAL exceeds [WAL_TRUNCATE_HIGH_WATER_BYTES]
   * or when [truncate] is true (default when `aboveBytes == 0L`, e.g. end-of-run or after deletes). Returns the bytes
   * given back to disk.
   */
  fun trimWal(aboveBytes: Long = 0, truncate: Boolean = aboveBytes == 0L): Long {
    val before = walBytes()
    if (before <= aboveBytes) return 0
    val mode = if (truncate || before >= WAL_TRUNCATE_HIGH_WATER_BYTES) "TRUNCATE" else "PASSIVE"
    writeLock.withLock { runCatching { writer.query("PRAGMA wal_checkpoint($mode)") { } } }
    val after = walBytes()
    val freed = (before - after).coerceAtLeast(0)
    if (freed > 0) log("wal: checkpointed ${before / 1024} KB -> ${after / 1024} KB")
    return freed
  }

  fun bytesOnDisk(): Long =
    listOf("", "-wal", "-shm").sumOf { File(file.path + it).let { f -> if (f.exists()) f.length() else 0L } } +
      (if (sidecarFile.isFile) sidecarFile.length() else 0L)

  /**
   * Streams every stored vector (id order) to [sink], for building the in-memory matrix. The blob is fp16, little
   * endian. Transparently reads from both SQLite `segments.vec` and the flat packed `vectors_fp16.bin` sidecar.
   * Rows come from a read connection, so indexing can carry on meanwhile.
   */
  fun forEachVector(sink: (segmentId: Long, fileId: Long, fileKind: FileKind, modality: Modality, late: Int, blob: ByteArray) -> Unit) = read { db ->
    val sidecar = fp16Sidecar
    if (sidecar != null && sidecar.size > 0) {
      forEachVectorWithSidecar(db, "WHERE (s.vec IS NOT NULL OR s.modality != 'none') AND f.state != 'skipped'", emptyArray(), sidecar, sink)
    } else {
      forEachVectorOn(db, "WHERE s.vec IS NOT NULL AND f.state != 'skipped'", emptyArray(), sink)
    }
  }

  /** The vectors of one file, for refreshing the in-memory matrix after it was saved. */
  fun forEachVectorOfFile(fileId: Long, sink: (segmentId: Long, fileId: Long, fileKind: FileKind, modality: Modality, late: Int, blob: ByteArray) -> Unit) = read { db ->
    val sidecar = fp16Sidecar
    if (sidecar != null && sidecar.size > 0) {
      forEachVectorWithSidecar(db, "WHERE (s.vec IS NOT NULL OR s.modality != 'none') AND s.file = ? AND f.state != 'skipped'", arrayOf(fileId), sidecar, sink)
    } else {
      forEachVectorOn(db, "WHERE s.vec IS NOT NULL AND s.file = ? AND f.state != 'skipped'", arrayOf(fileId), sink)
    }
  }

  /**
   * Fetches exact fp16 vector BLOBs for a bounded set of segment primary keys (e.g. Top-100 SQ8 rescore).
   * Reads from SQLite `segments.vec` and seamlessly falls back to `vectors_fp16.bin` sidecar for offloaded rows.
   * One primary-key lookup per 400-id batch (< 1 ms). Missing or null-vec ids are omitted.
   */
  fun vectorsBySegmentIds(ids: Collection<Long>): Map<Long, ByteArray> = read { db ->
    if (ids.isEmpty()) return@read emptyMap()
    val distinct = ids.distinct()
    val out = HashMap<Long, ByteArray>(distinct.size * 2)
    distinct.chunked(400).forEach { chunk ->
      db.query("SELECT id, vec FROM segments WHERE id IN (${chunk.joinToString(",")}) AND vec IS NOT NULL") {
        out[it.getLong(0)] = it.getBlob(1)
      }
    }
    val sidecar = fp16Sidecar
    if (sidecar != null && out.size < distinct.size) {
      val missing = distinct.filter { it !in out }
      if (missing.isNotEmpty()) out.putAll(sidecar.getAll(missing))
    }
    out
  }

  /** True when at least one searchable vector is stored (in SQLite `segments.vec` or `vectors_fp16.bin`). */
  fun hasVectors(): Boolean = read { db ->
    var found = false
    db.query("SELECT 1 FROM segments s JOIN files f ON f.id = s.file WHERE s.vec IS NOT NULL AND f.state != 'skipped' LIMIT 1") { found = true }
    if (found) return@read true
    val sidecar = fp16Sidecar ?: return@read false
    if (sidecar.size == 0) return@read false
    db.query("SELECT s.id FROM segments s JOIN files f ON f.id = s.file WHERE s.modality != 'none' AND f.state != 'skipped'") {
      if (!found && sidecar.contains(it.getLong(0))) found = true
    }
    found
  }

  fun vectorCount(): Int = read { db ->
    val dbCount = (db.long("SELECT COUNT(*) FROM segments s JOIN files f ON f.id = s.file WHERE s.vec IS NOT NULL AND f.state != 'skipped'") ?: 0).toInt()
    val sidecar = fp16Sidecar
    if (sidecar == null || sidecar.size == 0) return@read dbCount
    var extra = 0
    db.query("SELECT s.id FROM segments s JOIN files f ON f.id = s.file WHERE s.vec IS NULL AND s.modality != 'none' AND f.state != 'skipped'") {
      if (sidecar.contains(it.getLong(0))) extra++
    }
    dbCount + extra
  }

  /**
   * The vector generation: how many changes to the searchable vectors this index has seen (counted by triggers, see
   * [Schema.VEC_GEN_TRIGGERS]). One primary-key lookup. The vector file is trusted on the next start only if it settled at this number.
   */
  fun vectorGeneration(quickLook: Boolean = false): Long =
    read { it.long("SELECT CAST(value AS INTEGER) FROM meta WHERE key = ?", if (quickLook) Schema.Meta.VEC_GEN_QUICK else Schema.Meta.VEC_GEN) ?: 0L }

  private fun forEachVectorOn(
    db: Db, where: String, args: Array<Any?>,
    sink: (Long, Long, FileKind, Modality, Int, ByteArray) -> Unit,
  ) {
    db.query("SELECT s.id, s.file, f.kind, s.modality, s.late, s.vec FROM segments s JOIN files f ON f.id = s.file $where ORDER BY s.id", *args) {
      val kind = runCatching { FileKind.valueOf(it.getText(2)) }.getOrDefault(FileKind.OTHER)
      sink(it.getLong(0), it.getLong(1), kind, Modality.of(it.getText(3)), it.getLong(4).toInt(), it.getBlob(5))
    }
  }

  private fun forEachVectorWithSidecar(
    db: Db, where: String, args: Array<Any?>, sidecar: Fp16Sidecar,
    sink: (Long, Long, FileKind, Modality, Int, ByteArray) -> Unit,
  ) {
    db.query("SELECT s.id, s.file, f.kind, s.modality, s.late, s.vec FROM segments s JOIN files f ON f.id = s.file $where ORDER BY s.id", *args) {
      val segId = it.getLong(0)
      val blob = if (!it.isNull(5)) it.getBlob(5) else sidecar.get(segId)
      if (blob != null) {
        val kind = runCatching { FileKind.valueOf(it.getText(2)) }.getOrDefault(FileKind.OTHER)
        sink(segId, it.getLong(1), kind, Modality.of(it.getText(3)), it.getLong(4).toInt(), blob)
      }
    }
  }

  // ---- v8+ compression dictionaries, segment_text, FP16 sidecar & targeted re-embed ----------------------------

  private fun ensureSidecarForWrite(): Fp16Sidecar {
    fp16Sidecar?.let { return it }
    val created = Fp16Sidecar.openOrCreate(sidecarFile, dim, quickDim)
    fp16Sidecar = created
    return created
  }

  private fun bumpVecGen(db: Db, quick: Boolean) {
    val key = if (quick) Schema.Meta.VEC_GEN_QUICK else Schema.Meta.VEC_GEN
    db.run("INSERT INTO meta(key, value) VALUES(?, '1') ON CONFLICT(key) DO UPDATE SET value = CAST(value AS INTEGER) + 1", key)
  }

  private fun ensureActiveDictInTx(db: Db): Int {
    val active = db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.ACTIVE_DICT_ID)?.toIntOrNull()
    if (active != null && active > 0) return active
    val staticBytes = TextCompressor.staticGenericDict()
    db.run(
      "INSERT OR IGNORE INTO compression_dicts(dict_id, created_at, sample_count, bytes) VALUES(?, ?, 0, ?)",
      TextCompressor.STATIC_DICT_ID, clock(), staticBytes,
    )
    setMetaIn(db, Schema.Meta.ACTIVE_DICT_ID, TextCompressor.STATIC_DICT_ID.toString())
    textCompressor.registerDict(TextCompressor.STATIC_DICT_ID, staticBytes)
    return TextCompressor.STATIC_DICT_ID
  }

  /** Ensures the bundled Day-1 static generic 64 KB dictionary (`dict_id = 1`) exists in `compression_dicts`. */
  fun ensureStaticDict(): Int = write { db -> db.transaction { ensureActiveDictInTx(db) } }

  /** Returns the active `dict_id` used for new `segment_text` writes (defaults to 1). */
  fun activeDictId(): Int = read { db ->
    db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.ACTIVE_DICT_ID)?.toIntOrNull() ?: TextCompressor.STATIC_DICT_ID
  }

  /** All dictionary IDs currently stored in `compression_dicts`, ascending. */
  fun compressionDictIds(): List<Int> = read { db ->
    if (!hasSegmentTextTable) return@read emptyList()
    val out = ArrayList<Int>()
    db.query("SELECT dict_id FROM compression_dicts ORDER BY dict_id") { out += it.getLong(0).toInt() }
    out
  }

  /**
   * Trains a new append-only on-device 64 KB personal zstd dictionary (`dict_id = 2+`) from the user's own
   * indexed text chunks once at least [minChunks] chunks exist.
   */
  fun maybeTrainPersonalDict(
    minChunks: Int = TextCompressor.MIN_PERSONAL_DICT_CHUNKS,
    dictSize: Int = TextCompressor.DICT_SIZE_BYTES,
  ): Int? {
    if (!hasSegmentTextTable) return null
    val samples = ArrayList<ByteArray>()
    var totalChunks = 0
    read { db ->
      db.query(
        "SELECT st.body_zstd, f.body FROM segments s " +
          "LEFT JOIN segment_text st ON st.segment_id = s.id LEFT JOIN fts f ON f.rowid = s.id " +
          "WHERE s.kind != 'name' AND (st.body_zstd IS NOT NULL OR f.body IS NOT NULL) ORDER BY s.id",
      ) {
        val zstd = if (it.isNull(0)) null else it.getBlob(0)
        val ftsBody = it.textOrNull(1)
        val text = decodeSegmentText(zstd, ftsBody)
        if (!text.isNullOrBlank()) {
          totalChunks++
          samples += text.toByteArray(Charsets.UTF_8)
        }
      }
    }
    if (totalChunks < minChunks) return null
    val dictBytes = TextCompressor.trainPersonalDict(samples, dictSize = dictSize)
    return write { db ->
      db.transaction {
        ensureActiveDictInTx(db)
        val maxId = (db.long("SELECT COALESCE(MAX(dict_id), 1) FROM compression_dicts") ?: 1L).toInt()
        val nextId = maxOf(2, maxId + 1)
        db.run(
          "INSERT INTO compression_dicts(dict_id, created_at, sample_count, bytes) VALUES(?, ?, ?, ?)",
          nextId, clock(), totalChunks, dictBytes,
        )
        setMetaIn(db, Schema.Meta.ACTIVE_DICT_ID, nextId.toString())
        textCompressor.registerDict(nextId, dictBytes)
        nextId
      }
    }
  }

  /** Backfills `segment_text` by compressing all existing non-name `fts.body` rows with the active dictionary. */
  fun compressExistingText(recompressAll: Boolean = false): Int = write { db ->
    if (!hasSegmentTextTable) return@write 0
    var written = 0
    db.transaction {
      val dictId = ensureActiveDictInTx(db)
      val rows = ArrayList<Pair<Long, String>>()
      val sql = if (recompressAll) {
        "SELECT s.id, st.body_zstd, f.body FROM segments s LEFT JOIN segment_text st ON st.segment_id = s.id LEFT JOIN fts f ON f.rowid = s.id WHERE s.kind != 'name' AND (st.body_zstd IS NOT NULL OR f.body IS NOT NULL)"
      } else {
        "SELECT s.id, NULL, f.body FROM segments s JOIN fts f ON f.rowid = s.id LEFT JOIN segment_text st ON st.segment_id = s.id WHERE s.kind != 'name' AND st.segment_id IS NULL AND f.body IS NOT NULL AND f.body != ''"
      }
      db.query(sql) {
        val id = it.getLong(0)
        val zstd = if (it.isNull(1)) null else it.getBlob(1)
        val ftsBody = it.textOrNull(2)
        decodeSegmentText(zstd, ftsBody)?.takeIf { t -> t.isNotBlank() }?.let { t -> rows += id to t }
      }
      for ((id, text) in rows) {
        val compressed = textCompressor.compress(text, dictId)
        db.run("INSERT OR REPLACE INTO segment_text(segment_id, body_zstd) VALUES(?, ?)", id, compressed)
        written++
      }
    }
    written
  }

  /** Removes dictionaries from `compression_dicts` that are neither active nor referenced by any row in `segment_text`. */
  fun pruneUnusedDicts(): Int = write { db ->
    if (!hasSegmentTextTable) return@write 0
    val active = db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.ACTIVE_DICT_ID)?.toIntOrNull()
      ?: TextCompressor.STATIC_DICT_ID
    val referenced = HashSet<Int>()
    referenced += active
    db.query("SELECT body_zstd FROM segment_text") {
      if (!it.isNull(0)) TextCompressor.dictIdOf(it.getBlob(0))?.let { id -> referenced += id }
    }
    val toDelete = ArrayList<Int>()
    db.query("SELECT dict_id FROM compression_dicts") {
      val id = it.getLong(0).toInt()
      if (id !in referenced) toDelete += id
    }
    if (toDelete.isEmpty()) return@write 0
    db.transaction {
      for (id in toDelete) db.run("DELETE FROM compression_dicts WHERE dict_id = ?", id)
    }
    for (id in toDelete) textCompressor.evictDict(id)
    toDelete.size
  }

  /** Explicit opt-in migration of `fts` to contentless FTS5 (`content='', contentless_delete=1`). */
  fun migrateToContentlessFts(): Boolean = write { db ->
    if (!hasSegmentTextTable) return@write false
    if (db.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.CONTENTLESS_FTS) == "1") return@write false
    compressExistingText(recompressAll = false)
    val names = ArrayList<Triple<Long, String, String>>()
    val bodies = ArrayList<Pair<Long, String>>()
    db.query("SELECT s.id, f.name, REPLACE(TRIM(f.rel_path, '/'), '/', ' ') FROM segments s JOIN files f ON f.id = s.file WHERE s.kind = 'name'") {
      names += Triple(it.getLong(0), it.getText(1), it.getText(2))
    }
    db.query("SELECT segment_id, body_zstd FROM segment_text") {
      bodies += it.getLong(0) to textCompressor.decompress(it.getBlob(1))
    }
    db.transaction {
      db.exec("DROP TRIGGER IF EXISTS segments_gone")
      db.exec("DROP TABLE fts")
      db.exec("CREATE VIRTUAL TABLE fts USING fts5(name, body, content='', contentless_delete=1, tokenize = '${Schema.FTS_TOKENIZER}')")
      db.exec("INSERT INTO fts(fts, rank) VALUES('secure-delete', 1)")
      db.exec("CREATE TRIGGER segments_gone AFTER DELETE ON segments BEGIN DELETE FROM fts WHERE rowid = old.id; END")
      for ((id, name, rel) in names) db.run("INSERT INTO fts(rowid, name, body) VALUES(?, ?, ?)", id, name, rel)
      for ((id, body) in bodies) db.run("INSERT INTO fts(rowid, name, body) VALUES(?, '', ?)", id, body)
      setMetaIn(db, Schema.Meta.CONTENTLESS_FTS, "1")
    }
    true
  }

  /** Migrates existing SQLite `segments.vec` FP16 blobs into `vectors_fp16.bin`, verifies CRC32, and clears `segments.vec`. */
  fun offloadFp16ToSidecar(): Int = write { db ->
    if (storage.compactVectors) return@write 0
    val rows = ArrayList<Pair<Long, ByteArray>>()
    db.query("SELECT id, vec FROM segments WHERE vec IS NOT NULL ORDER BY id") {
      rows += it.getLong(0) to it.getBlob(1)
    }
    if (rows.isEmpty()) return@write 0
    val sidecar = ensureSidecarForWrite()
    sidecar.putAll(rows)
    sidecar.flush()
    val check = sidecar.verifyAll()
    check(check.ok) { "FP16 sidecar verification failed during offload: ${check.corruptSegmentIds.size} corrupt records" }
    db.transaction { db.exec("UPDATE segments SET vec = NULL WHERE vec IS NOT NULL") }
    rows.size
  }

  /** Verifies CRC32 integrity of every live record in `vectors_fp16.bin`, or null if no sidecar is open. */
  fun verifyFp16Sidecar(): Fp16Sidecar.VerifyResult? = fp16Sidecar?.verifyAll()

  /** Dynamically toggles opt-in Compact Index (SQ8-only) mode on a live open store under [writeLock]. */
  fun setCompactVectors(on: Boolean): Int = writeLock.withLock {
    check(!readOnly) { "IndexStore is read-only" }
    storage = storage.copy(compactVectors = on)
    if (on) {
      val active = fp16Sidecar
      fp16Sidecar = null
      runCatching { active?.close() }
      if (sidecarFile.isFile) {
        Fp16Sidecar.shredAndDelete(sidecarFile)
        log("compact vectors enabled: closed and removed ${Fp16Sidecar.FILE_NAME}")
      }
      return@withLock 0
    }
    if (storage.offloadFp16Sidecar && fp16Sidecar == null) {
      fp16Sidecar = Fp16Sidecar.openOrCreate(sidecarFile, dim, quickDim)
    }
    val sidecar = fp16Sidecar
    val missingFileIds = HashSet<Long>()
    writer.query(
      "SELECT DISTINCT s.file, s.id FROM segments s JOIN files f ON f.id = s.file " +
        "WHERE f.state IN ('understood', 'partial') AND s.modality != 'none' AND s.vec IS NULL",
    ) {
      val fid = it.getLong(0)
      val segId = it.getLong(1)
      if (sidecar == null || !sidecar.contains(segId)) missingFileIds += fid
    }
    if (missingFileIds.isEmpty()) return@withLock 0
    markDirty()
    var requeued = 0
    try {
      writer.transaction {
        missingFileIds.chunked(400).forEach { chunk ->
          val list = chunk.joinToString(",")
          writer.run(
            "UPDATE files SET state = 'searchable', detail = NULL, indexed_at = NULL WHERE id IN ($list) AND state IN ('understood', 'partial')",
          )
          requeued += (writer.long("SELECT changes()") ?: 0L).toInt()
        }
      }
    } finally {
      changes.incrementAndGet()
    }
    if (requeued > 0) log("compact vectors disabled: queued $requeued files for background FP16 detail rebuild")
    requeued
  }

  /** Targeted background re-embed queue: resets ONLY [fileIds] back to `searchable`. */
  fun requeueFilesForReembed(fileIds: Collection<Long>): Int = write { db ->
    if (fileIds.isEmpty()) return@write 0
    var requeued = 0
    db.transaction {
      fileIds.distinct().chunked(400).forEach { chunk ->
        val list = chunk.joinToString(",")
        db.run(
          "UPDATE files SET state = 'searchable', detail = NULL, indexed_at = NULL WHERE id IN ($list) AND state IN ('understood', 'partial')",
        )
        requeued += (db.long("SELECT changes()") ?: 0L).toInt()
      }
    }
    requeued
  }

  // ---- helpers -------------------------------------------------------------------------------------------------

  private fun kindList(kinds: Set<FileKind>) = kinds.joinToString(",") { "'${it.name}'" }

  companion object {
    /** Text vectors (transcripts, sound lines) of recordings and videos in a segment-id range: (after, until]. */
    private const val REDO_FROM = "FROM segments s JOIN files f ON f.id = s.file JOIN fts x ON x.rowid = s.id " +
      "WHERE s.id > ? AND s.id <= ? AND s.vec IS NOT NULL AND s.modality IN ('text', 'sound') AND f.kind IN ('VIDEO', 'AUDIO')"
    const val FILE_NAME = "findr-index.db"
    /** Opening: tries after a non-damage error, the first wait (it doubles), and how long SQLite itself waits on a lock. */
    const val OPEN_RETRIES = 5
    const val OPEN_BACKOFF_MS = 250L
    private const val OPEN_BUSY_MS = 10_000
    /** Hardware-tiered page cache sizes (KB), WAL auto-checkpoint, FTS5 merge tuning, and Desktop-only read mmap. */
    private const val CLEAN_CLOSE_FP_KEY = "clean_close_fp"
    private const val WAL_AUTOCHECKPOINT_PAGES = 2000
    private const val FTS_AUTOMERGE = 8L
    private const val FTS_CRISISMERGE = 16L
    private const val DESKTOP_WRITER_CACHE_KB = 8_000
    private const val DESKTOP_READER_CACHE_KB = 4_000
    private const val DESKTOP_MMAP_BYTES = 64L * 1024 * 1024
    private const val ANDROID_WRITER_CACHE_KB = 4_000
    private const val ANDROID_READER_CACHE_KB = 2_000
    /** High-water mark where a mid-run PASSIVE [trimWal] escalates to TRUNCATE to cap WAL disk growth. */
    const val WAL_TRUNCATE_HIGH_WATER_BYTES = 16L * 1024 * 1024
    /** A file with at least one vector from the previous model (see [Schema.Late.STALE]). */
    private const val HAS_STALE = "EXISTS (SELECT 1 FROM segments s WHERE s.file = files.id AND s.late = ${Schema.Late.STALE})"
    private val OLD_SEES = "kind = 'VIDEO' AND state = 'understood' AND NOT (${ReadingStamps.sqlHas(SeesCatchUp.KEY, SeesCatchUp.VERSION)}) AND NOT ($HAS_STALE)"
    private const val BACKLOG_MARK = "backlog_mark_file_id"

    /** id, uri, rel_path, name, kind, mime, size, mtime, width, height, duration_ms, pages (state, detail follow when asked). */
    /** `files.detail` once the words pass has read a file (its meaning comes later). */
    const val WORDS_DONE = "words"
    /** Trawl Go: a file with nothing to read (a video, a sound file) is done, findable by its name. */
    const val NAME_ONLY = "name"
    /** In `files.detail` when a soundtrack was skipped because the speech models weren't installed yet. */
    const val SPEECH_MISSING = "speech models missing"
    /** In `files.detail` when the lite profile read a picture or video without the quick-look model (pack missing or off). */
    const val QUICK_MISSING = "no quick look"
    const val AUDIO_OFF = "audio off"
    /** The detail of a picture, video or sound this phone's decoders cannot open (FAILED, still found by name). */
    const val CANT_OPEN = "this phone can't open this format"
    private const val PRIORITY_SCHEME_KEY = "priority_scheme"
    private const val PRIORITY_SCHEME = "recent-${Schema.RECENT_DAYS}d-then-kind"
    /**
     * The quick-look model's vector size (TinyCLIP-61M/32: 512; equals QuickLookPack.DIM, a test keeps them equal). Rows of an
     * earlier quick-look model are dropped by the fingerprint check (FindrEngine, QuickLookPass), whatever their size.
     */
    const val QUICK_DIM = 512
    /** Kinds the quick-look pass covers: pictures, and a video's first frame. */
    val QUICK_KINDS = setOf(FileKind.IMAGE, FileKind.SCREENSHOT, FileKind.VIDEO)
    /** Files a quick-look vector may be saved for: not yet understood by EmbeddingGemma (a failed one too: it may never be). */
    /** Repeated deaths with memory pressure recorded during each reading attempt. */
    const val TOO_LARGE_DETAIL = "too large for this phone's memory"
    const val INTERRUPTED_DETAIL = "reading interrupted repeatedly; will retry after an app update"
    private const val INFLIGHT_KEY = "inflight_file"
    private const val RETRY_KEY = "retried_failures_for_build"
    /** "fileId:deaths": the video whose catch-up is running ([beginVideoCatchUp]). */
    private const val CATCHUP_INFLIGHT = "video_catchup_inflight"
    /** An understood video an earlier build read: the catch-up's queue ([VideoCatchUp]). */
    private val OLD_VIDEO = "kind = 'VIDEO' AND state = 'understood' AND NOT (${ReadingStamps.sqlHas(VideoCatchUp.KEY, VideoCatchUp.VERSION)})"
    /** Understood videos and recordings whose speech was judged (FileProcessor writes the verdict in the detail) by a build without the soundtrack stamp. */
    private val SOUNDTRACK_JUDGED = "kind IN ('VIDEO', 'AUDIO') AND state = 'understood' AND " +
      "(detail LIKE '%${com.craneai.findr.engine.SpeechLanguageGate.NOTE_ENGLISH}%' OR detail LIKE '%${com.craneai.findr.engine.SpeechLanguageGate.NOTE_NOT_ENGLISH}%')"
    private val OLD_SOUNDTRACK = "$SOUNDTRACK_JUDGED AND NOT (${ReadingStamps.sqlHas(SoundtrackCatchUp.KEY, SoundtrackCatchUp.VERSION)})"
    private val SKIPPED = Regex("skipped=(\\d+)")

    private val QUICK_STATES = setOf(FileState.NEW, FileState.SEARCHABLE, FileState.FAILED)
    private const val QUICK_FINGERPRINT = "quick_model_fingerprint"
    /** In `files.looks_private` for a picture that could not be read. */
    const val UNREADABLE_SCORE = -1f
    const val FILE_COLUMNS = "id, uri, rel_path, name, kind, mime, size, mtime, width, height, duration_ms, pages"
    const val SPACE_TEXT_VISION = "text_vision"
    const val SPACE_SOUND = "sound"

    fun coarseKindOf(kind: FileKind): String = when (kind) {
      FileKind.IMAGE, FileKind.SCREENSHOT -> "image"
      FileKind.DOCUMENT, FileKind.PDF -> "doc"
      FileKind.VIDEO -> "video"
      FileKind.AUDIO -> "audio"
      FileKind.OTHER -> "other"
    }

    fun normalizeRelFolder(raw: String): String {
      val clean = raw.replace('\\', '/').trim().trimStart('/')
      if (clean.isEmpty()) return ""
      return if (clean.endsWith("/")) clean else "$clean/"
    }

    private fun normalizeUnitInPlace(v: FloatArray): FloatArray? {
      var sq = 0.0
      for (x in v) sq += x.toDouble() * x
      if (sq <= 1e-12) return null
      val inv = (1.0 / Math.sqrt(sq)).toFloat()
      for (i in v.indices) v[i] *= inv
      return v
    }

    private val JUNK_ANCESTOR_SEGMENTS = setOf(
      "node_modules", ".git", ".next", "_next", "_working", ".gradle", ".idea", ".vscode",
      "build", "dist", "target", "__pycache__", ".venv", "venv",
      ".cache", "cache", "caches", "android", "obb", ".thumbnails", ".trashed", ".trash",
      "\$recycle.bin", "lost.dir", "stickers_used", "stickers",
    )

    private val TRANSIENT_LEAF_NAMES = setOf(
      "download", "downloads", "desktop", "screenshots", "trash", "tmp", "temp", "recents",
    )

    private fun isSystemOrHiddenRelPath(relPath: String): Boolean {
      val norm = relPath.replace('\\', '/').trim('/')
      if (norm.isEmpty()) return true
      val segs = norm.lowercase().split('/')
      return segs.any { it.startsWith(".") || it in JUNK_ANCESTOR_SEGMENTS }
    }

    fun isJunkFolderForMagnet(dirPath: String): Boolean {
      val norm = dirPath.replace('\\', '/').trimEnd('/')
      if (norm.isEmpty()) return true
      val lower = norm.lowercase()
      if ("/skin/icons" in lower) return true
      val leaf = norm.substringAfterLast('/')
      if (leaf.startsWith(".") || leaf.startsWith("_")) return true
      if (leaf.lowercase() in TRANSIENT_LEAF_NAMES) return true
      val segments = lower.split('/')
      for (seg in segments) {
        if (seg.isEmpty()) continue
        if (seg in JUNK_ANCESTOR_SEGMENTS) return true
        if ("whatsapp" in seg) return true
      }
      return false
    }

    /**
     * [sensitiveAt] / [scoredAt]: the column the query selected `sensitive` / `looks_private` as (the lists the UI shows; the
     * work queues don't need them).
     */
    private fun fileOf(s: androidx.sqlite.SQLiteStatement, sensitiveAt: Int = -1, scoredAt: Int = -1, dateAt: Int = -1) = IndexedFile(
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
      sensitiveFlags = if (sensitiveAt >= 0) s.getLong(sensitiveAt).toInt() else 0,
      looksPrivate = if (scoredAt >= 0 && !s.isNull(scoredAt)) s.getDouble(scoredAt).toFloat().takeIf { it >= 0f } else null,
      privacyUnscored = scoredAt >= 0 && s.isNull(scoredAt) && runCatching { FileKind.valueOf(s.getText(4)) }.getOrNull() in QUICK_KINDS,
      dateMillis = if (dateAt >= 0) s.getLong(dateAt).takeIf { it > 0 } ?: s.getLong(7) else s.getLong(7),
    )

    /**
     * Opens (creating if needed) the index in [dir], and never deletes learned data for a problem that can be mended
     * (the rules are in [IndexRecovery]; each outcome logs one line with the reason and no file name):
     *  - an error that is no proof of damage (busy, locked, out of memory or space, an I/O error) is retried [retries] times with
     *    a growing wait of [backoffMs], and then thrown with the file untouched;
     *  - a full-text index that fails its check is rebuilt in place by [create];
     *  - damage to a main table is confirmed by a second look, then every readable row is copied into a new file;
     *  - only an index with nothing readable, or one from a newer Trawl (a downgrade), is deleted and started again.
     * It used to be moved aside as `*.corrupt-<time>`, which kept a full copy of the user's text that nothing ever removed;
     * any such copy, and any half-made salvage file, is deleted here.
     */
    private fun walBytesOf(file: File): Long = File(file.path + "-wal").let { if (it.exists()) it.length() else 0L }

    /** Deterministic, order-independent SHA-256 fingerprint of [r] for O(1) [applyRules] short-circuiting. */
    internal fun rulesFingerprint(r: PrivacyRules): String {
      val md = java.security.MessageDigest.getInstance("SHA-256")
      fun feed(tag: String, items: List<String>) {
        md.update(tag.toByteArray(Charsets.UTF_8))
        md.update(0)
        for (s in items) {
          val b = s.toByteArray(Charsets.UTF_8)
          md.update(b.size.toString().toByteArray(Charsets.UTF_8))
          md.update(':'.code.toByte())
          md.update(b)
          md.update(0)
        }
      }
      feed("f", r.privateFolders.map { PrivacyRules.normalize(it) }.filter { it.isNotEmpty() }.distinct().sorted())
      feed("m", r.markedFiles.sorted())
      return md.digest().joinToString("") { "%02x".format(it) }
    }

    const val CREATE_FILE_HASHES_SQL =
      "CREATE TABLE IF NOT EXISTS file_hashes(" +
        "file_id INTEGER PRIMARY KEY REFERENCES files(id) ON DELETE CASCADE, " +
        "size INTEGER NOT NULL, " +
        "mtime INTEGER NOT NULL, " +
        "prehash BLOB, " +
        "full_hash BLOB)"

    const val CREATE_CLEAN_KEEP_PREFS_SQL =
      "CREATE TABLE IF NOT EXISTS clean_keep_prefs(" +
        "file_id INTEGER PRIMARY KEY REFERENCES files(id) ON DELETE CASCADE, " +
        "saved_at INTEGER NOT NULL)"

    const val CREATE_ORG_BATCHES_SQL =
      "CREATE TABLE IF NOT EXISTS organization_batches(" +
        "id TEXT PRIMARY KEY, " +
        "created_at INTEGER NOT NULL, " +
        "source_label TEXT NOT NULL, " +
        "strategy TEXT NOT NULL, " +
        "file_count INTEGER NOT NULL, " +
        "folder_count INTEGER NOT NULL, " +
        "undone_at INTEGER)"

    const val CREATE_ORG_MOVES_SQL =
      "CREATE TABLE IF NOT EXISTS organization_moves(" +
        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
        "batch_id TEXT NOT NULL REFERENCES organization_batches(id) ON DELETE CASCADE, " +
        "file_id INTEGER NOT NULL, " +
        "original_path TEXT NOT NULL, " +
        "dest_path TEXT NOT NULL, " +
        "created_dir TEXT)"

    /**
     * Computes an exact half-open `[lo, hi)` UTF-8/UTF-16 lexicographic range for a folder URI prefix ending in `'/'`
     * (ASCII 47 -> `'0'` ASCII 48), avoiding SQL `LIKE` escaping issues with `%` / `_` in folder names.
     */
    fun uriPrefixBounds(rawPrefix: String): Pair<String, String> {
      val lo = if (rawPrefix.endsWith("/")) rawPrefix else "$rawPrefix/"
      val hi = lo.substring(0, lo.length - 1) + '0'
      return lo to hi
    }

    /**
     * Appends SQL predicates for granular URI scope: allow folder prefixes + allow exact file URIs, minus excluded
     * folder prefixes + excluded exact file URIs (exclusions ALWAYS win). Returns false if an active allow-list
     * matches nothing (caller should immediately return empty).
     */
    fun appendUriScopeSql(
      sb: StringBuilder,
      args: MutableList<Any?>,
      col: String = "uri",
      allowedUriPrefixes: List<String>? = null,
      allowedExactUris: Set<String> = emptySet(),
      excludedUriPrefixes: List<String> = emptyList(),
      excludedExactUris: Set<String> = emptySet(),
    ): Boolean {
      if (allowedUriPrefixes != null) {
        if (allowedUriPrefixes.isEmpty() && allowedExactUris.isEmpty()) return false
        sb.append(" AND (")
        var first = true
        for (prefix in allowedUriPrefixes) {
          if (!first) sb.append(" OR ")
          first = false
          val (lo, hi) = uriPrefixBounds(prefix)
          sb.append("($col >= ? AND $col < ?)")
          args += lo
          args += hi
        }
        if (allowedExactUris.isNotEmpty()) {
          if (!first) sb.append(" OR ")
          sb.append("$col IN (")
          allowedExactUris.forEachIndexed { idx, uri ->
            if (idx > 0) sb.append(",")
            sb.append("?")
            args += uri
          }
          sb.append(")")
        }
        sb.append(")")
      }
      if (excludedUriPrefixes.isNotEmpty()) {
        sb.append(" AND NOT (")
        excludedUriPrefixes.forEachIndexed { idx, prefix ->
          if (idx > 0) sb.append(" OR ")
          val (lo, hi) = uriPrefixBounds(prefix)
          sb.append("($col >= ? AND $col < ?)")
          args += lo
          args += hi
        }
        sb.append(")")
      }
      if (excludedExactUris.isNotEmpty()) {
        sb.append(" AND $col NOT IN (")
        excludedExactUris.forEachIndexed { idx, uri ->
          if (idx > 0) sb.append(",")
          sb.append("?")
          args += uri
        }
        sb.append(")")
      }
      return true
    }

    /**
     * Opens an existing index strictly read-only (`PRAGMA query_only = ON` on every connection): never creates, migrates,
     * repairs, or checkpoints the database, so a standalone reader (such as `Trawl --mcp` stdio mode) can query concurrently
     * alongside a running Trawl Desktop process with zero write-lock contention. Returns null if no usable index exists yet.
     */
    fun openReadOnly(
      dir: File,
      driver: SQLiteDriver = BundledSQLiteDriver(),
      dim: Int = Fp16.DIM,
      readers: Int = 2,
      log: (String) -> Unit = {},
      quickDim: Int = QUICK_DIM,
      storage: StorageConfig = StorageConfig.DEFAULT,
    ): IndexStore? {
      val file = File(dir, FILE_NAME)
      if (!file.isFile) return null
      val opened = ArrayList<Db>()
      return try {
        val anchor = Db(driver.open(file.path)).also { opened += it }
        anchor.exec("PRAGMA busy_timeout = 5000")
        anchor.exec("PRAGMA query_only = ON")
        anchor.exec("PRAGMA temp_store = MEMORY")
        anchor.exec("PRAGMA cache_size = -$DESKTOP_READER_CACHE_KB")
        val version = anchor.long("PRAGMA user_version") ?: 0L
        if (version <= 0L || version > Schema.VERSION) {
          opened.forEach { runCatching { it.close() } }
          return null
        }
        val pool = ArrayBlockingQueue<Db>(readers.coerceAtLeast(1))
        repeat(readers.coerceAtLeast(1)) {
          val reader = Db(driver.open(file.path)).also { opened += it }
          reader.exec("PRAGMA busy_timeout = 5000")
          reader.exec("PRAGMA query_only = ON")
          reader.exec("PRAGMA temp_store = MEMORY")
          reader.exec("PRAGMA cache_size = -$DESKTOP_READER_CACHE_KB")
          runCatching { reader.query("PRAGMA mmap_size = $DESKTOP_MMAP_BYTES") { } }
          pool.put(reader)
        }
        IndexStore(file, anchor, pool, dim, log, quickDim, cleanClose = true, skippedFtsCheckOnOpen = true, readOnly = true, initialStorage = storage)
      } catch (t: Throwable) {
        opened.forEach { runCatching { it.close() } }
        log("read-only index open failed (${t.javaClass.simpleName})")
        null
      }
    }

    fun open(
      dir: File,
      driver: SQLiteDriver = BundledSQLiteDriver(),
      dim: Int = Fp16.DIM,
      readers: Int = 2,
      log: (String) -> Unit = { com.craneai.findr.core.FindrLog.w("FindrIndex", it) },
      quickDim: Int = QUICK_DIM,
      retries: Int = OPEN_RETRIES,
      backoffMs: Long = OPEN_BACKOFF_MS,
      /** Called with the error each time a transient failure is about to be retried (before the wait), so a caller can say "trying again" at once. */
      onRetry: (Throwable) -> Unit = {},
      /**
       * When true, skips the blocking full-table + FTS5 [IndexRecovery.check] on open if the store was closed cleanly
       * ([Schema.Meta.CLEAN_CLOSE] == `'1'`), the WAL is empty, and no schema migration is needed. Callers may invoke
       * [verifyIntegrity] asynchronously off the cold-start critical path.
       */
      fastOpen: Boolean = false,
      storage: StorageConfig = StorageConfig.DEFAULT,
    ): IndexStore {
      dir.mkdirs()
      val file = File(dir, FILE_NAME)
      dir.listFiles { f -> f.name.startsWith("$FILE_NAME.corrupt-") }?.forEach { it.delete() }
      IndexRecovery.deleteWithSidecars(File(file.path + IndexRecovery.SALVAGE_SUFFIX))
      var tries = 0
      var looks = 0
      var salvaged = false
      while (true) {
        try {
          return create(file, driver, dim, readers, log, quickDim, fastOpen, storage)
        } catch (t: Throwable) {
          val brief = com.craneai.findr.core.FindrLog.brief(t)
          when {
            t is IndexRecovery.TooNew -> {
              log("${t.message}; keeping it untouched") // log-safe: TooNew message holds only schema version integers
              throw t
            }
            IndexRecovery.isDamage(t) || (t is androidx.sqlite.SQLiteException && IndexRecovery.notADatabase(file)) -> {
              if (salvaged) return startFresh(file, driver, dim, readers, log, quickDim, "still failing after a salvage: $brief", t, storage)
              if (++looks == 1) {   // a second look first: a check that fails once may only have met a file another process was still closing
                log("index failed a check ($brief); looking again")
                Thread.sleep(backoffMs)
                continue
              }
              log("index is damaged ($brief); copying out everything readable")
              com.craneai.findr.diag.Diag.handled(com.craneai.findr.diag.HandledKind.INDEX_CORRUPT, t)
              val kept = IndexRecovery.salvage(file, driver, log)
              if (kept == null) return startFresh(file, driver, dim, readers, log, quickDim, "nothing readable: $brief", t, storage)
              log("kept ${kept.files} files and ${kept.segments} segments; ${kept.unreadable} unreadable rows, their files will be read again")
              salvaged = true
            }
            t is androidx.sqlite.SQLiteException && tries < retries -> {
              tries++
              log("index could not be opened ($brief); keeping it, try $tries of $retries")
              runCatching { onRetry(t) }
              Thread.sleep(backoffMs * (1L shl (tries - 1)))
            }
            else -> {
              log("index could not be opened ($brief); keeping it untouched")
              throw t
            }
          }
        }
      }
    }

    /** The last resort: nothing in the file can be used. The reason is logged first; the deleted file leaves no copy behind. */
    private fun startFresh(
      file: File, driver: SQLiteDriver, dim: Int, readers: Int, log: (String) -> Unit, quickDim: Int, reason: String, cause: Throwable,
      storage: StorageConfig = StorageConfig.DEFAULT,
    ): IndexStore {
      log("index unusable ($reason); deleting it and starting fresh")
      com.craneai.findr.diag.Diag.handled(com.craneai.findr.diag.HandledKind.INDEX_CORRUPT, cause)
      IndexRecovery.deleteWithSidecars(file)
      IndexRecovery.deleteWithSidecars(File(file.path + IndexRecovery.SALVAGE_SUFFIX))
      Fp16Sidecar.shredAndDelete(File(file.parentFile, Fp16Sidecar.FILE_NAME))
      return create(file, driver, dim, readers, log, quickDim, fastOpen = false, storage = storage)
    }

    private fun setMetaIn(db: Db, key: String, value: String) =
      db.run("INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", key, value)

    private fun isAndroidRuntime(): Boolean {
      val vm = System.getProperty("java.vm.name") ?: ""
      val vendor = System.getProperty("java.vendor") ?: ""
      return vm.contains("Dalvik", ignoreCase = true) || vendor.contains("Android", ignoreCase = true)
    }

    /**
     * Fast structural fingerprint of segments + FTS5 shadow tables (`~0.3 ms` on 30k segments vs `100-286 ms`
     * for full `fts integrity-check`). Stored in `meta.clean_close_fp` on clean shutdown and verified on open;
     * because `meta` is disjoint from these tables, stamping it never invalidates the fingerprint, while any
     * crash (dirty WAL / cleared CLEAN_CLOSE) or external shadow-table tamper immediately triggers full FTS check.
     */
    internal fun cleanCloseFingerprint(db: Db, includeFold: Boolean = true): String? = runCatching {
      val segs = db.long("SELECT COUNT(*) FROM segments") ?: return null
      val docsize = db.long("SELECT COUNT(*) FROM fts_docsize") ?: return null
      val data = db.long("SELECT COUNT(*) FROM fts_data") ?: return null
      val content = db.long("SELECT COUNT(*) FROM fts_content") ?: return null
      val foldData = if (includeFold) db.long("SELECT COUNT(*) FROM fts_fold_data") ?: 0L else 0L
      "$segs:$docsize:$data:$content:$foldData"
    }.getOrNull()

    private fun create(
      file: File, driver: SQLiteDriver, dim: Int, readerCount: Int, log: (String) -> Unit, quickDim: Int, fastOpen: Boolean,
      storage: StorageConfig = StorageConfig.DEFAULT,
    ): IndexStore {
      val opened = ArrayList<Db>()
      try {
        // Inspect WAL state BEFORE opening SQLite so opening cannot mask uncommitted frames.
        val preWalHasFrames = walBytesOf(file) > 0L
        val android = isAndroidRuntime()
        val writerCacheKb = if (android) ANDROID_WRITER_CACHE_KB else DESKTOP_WRITER_CACHE_KB
        val readerCacheKb = if (android) ANDROID_READER_CACHE_KB else DESKTOP_READER_CACHE_KB
        val mmapBytes = if (android) 0L else DESKTOP_MMAP_BYTES

        val writer = Db(driver.open(file.path)).also { opened += it }
        writer.exec("PRAGMA busy_timeout = $OPEN_BUSY_MS")   // an open may have to wait for a process that is still closing the file
        writer.query("PRAGMA journal_mode = WAL") { }
        writer.exec("PRAGMA synchronous = NORMAL")
        writer.exec("PRAGMA foreign_keys = ON")
        // Deleted rows are zeroed on disk, not just unlinked, so a forensic copy can't read back a deleted file's words.
        writer.exec("PRAGMA secure_delete = ON")
        // Keep temp B-trees (FTS5 / ORDER BY / GROUP BY) off flash, tune WAL checkpointing, and bound cache/mmap by platform.
        writer.exec("PRAGMA temp_store = MEMORY")
        writer.exec("PRAGMA cache_size = -$writerCacheKb")
        writer.exec("PRAGMA wal_autocheckpoint = $WAL_AUTOCHECKPOINT_PAGES")
        if (mmapBytes > 0L) runCatching { writer.query("PRAGMA mmap_size = $mmapBytes") { } }
        val version = writer.long("PRAGMA user_version") ?: 0
        if (version > Schema.VERSION) throw IndexRecovery.TooNew("index was made by a newer Trawl (schema $version)")
        var cleanOnOpen = false
        var skippedFtsCheck = false
        if (version > 0) {
          val markedClean = writer.text("SELECT value FROM meta WHERE key = ?", Schema.Meta.CLEAN_CLOSE) == "1"
          val skipCheck = fastOpen && version == Schema.VERSION && !preWalHasFrames && markedClean
          if (skipCheck) {
            cleanOnOpen = true
            skippedFtsCheck = true
          } else {
            val savedFp = if (!preWalHasFrames && markedClean) {
              runCatching { writer.text("SELECT value FROM meta WHERE key = ?", CLEAN_CLOSE_FP_KEY) }.getOrNull()
            } else null
            val fpClean = savedFp != null && savedFp == cleanCloseFingerprint(writer, includeFold = version >= 10L)
            // Skip FTS5 integrity-check on schema < 10 because the v9 -> v10 migration drops and rebuilds `fts` from `fts_content`.
            val checkFts = !fpClean && version >= 10L
            val repaired = IndexRecovery.check(writer, log, checkFts = checkFts)
            skippedFtsCheck = !checkFts
            if (repaired && markedClean) {
              setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
            } else {
              cleanOnOpen = markedClean && fpClean
            }
          }
        }
        if (version == 0L) {
          writer.transaction {
            Schema.CREATE.forEach { writer.exec(it) }
            writer.run("INSERT INTO meta(key, value) VALUES(?, ?)", Schema.Meta.SCHEMA, Schema.VERSION.toString())
            writer.exec("PRAGMA user_version = ${Schema.VERSION}")
          }
          log("created index schema ${Schema.VERSION}")
        }
        check(Schema.MIGRATIONS.size.toLong() == Schema.VERSION - 1) { "Schema.MIGRATIONS doesn't cover every version" }
        // A fresh index was just created at the current version, so there is nothing to migrate (until now no migration
        // existed, which hid that the loop used to start at 0 and would have run step 1 -> 2 on a brand-new database).
        for (from in (if (version == 0L) Schema.VERSION else version) until Schema.VERSION) {
          // On v9 -> v10, `DROP TABLE fts` immediately rewrites the same rows into the new `fts` table; disabling
          // SQLite's page-zeroing strictly around this DDL avoids slow flash zero-fill without exposing deleted user data.
          val fastDdl = from == 9L
          if (fastDdl) writer.exec("PRAGMA secure_delete = OFF")
          try {
            writer.transaction {
              setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
              Schema.MIGRATIONS[(from - 1).toInt()].forEach { writer.exec(it) }
              writer.run("UPDATE meta SET value = ? WHERE key = ?", (from + 1).toString(), Schema.Meta.SCHEMA)
              writer.exec("PRAGMA user_version = ${from + 1}")
            }
          } finally {
            if (fastDdl) writer.exec("PRAGMA secure_delete = ON")
          }
          cleanOnOpen = false
          log("upgraded index schema $from -> ${from + 1}")
        }
        // FTS5 keeps a deleted row's words in its index until a merge, unless secure-delete is on (SQLite 3.42+). Stored
        // in the table's config, so it is set once per index; checking first keeps an open from writing.
        val ftsNeedsConfig = writer.long("SELECT v FROM fts_config WHERE k = 'secure-delete'") != 1L ||
          writer.long("SELECT v FROM fts_config WHERE k = 'automerge'") != FTS_AUTOMERGE ||
          writer.long("SELECT v FROM fts_config WHERE k = 'crisismerge'") != FTS_CRISISMERGE
        if (ftsNeedsConfig) {
          writer.transaction {
            setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
            writer.run("INSERT INTO fts(fts, rank) VALUES('secure-delete', 1)")
            writer.run("INSERT INTO fts(fts, rank) VALUES('automerge', ?)", FTS_AUTOMERGE)
            writer.run("INSERT INTO fts(fts, rank) VALUES('crisismerge', ?)", FTS_CRISISMERGE)
          }
          cleanOnOpen = false
        }
        // Older Desktop v9 indexes (pre-sees_fts) arrive at schema 9 -> 10 without sees_fts/sees_gone. Heal them
        // idempotently before touching sees_fts_config so upgrading users never hit "no such table: sees_fts_config".
        val hasSeesFts = (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'sees_fts'") ?: 0L) > 0L
        if (!hasSeesFts) {
          writer.transaction {
            setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
            writer.exec("CREATE VIRTUAL TABLE IF NOT EXISTS sees_fts USING fts5(body, tokenize = '${Schema.SEES_FTS_TOKENIZER}')")
            writer.exec("CREATE TRIGGER IF NOT EXISTS sees_gone AFTER DELETE ON segments BEGIN DELETE FROM sees_fts WHERE rowid = old.id; END")
          }
          cleanOnOpen = false
          log("created missing sees_fts virtual table during index open")
        }
        val seesNeedsConfig = writer.long("SELECT v FROM sees_fts_config WHERE k = 'secure-delete'") != 1L ||
          writer.long("SELECT v FROM sees_fts_config WHERE k = 'automerge'") != FTS_AUTOMERGE ||
          writer.long("SELECT v FROM sees_fts_config WHERE k = 'crisismerge'") != FTS_CRISISMERGE
        if (seesNeedsConfig) {
          writer.transaction {
            setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
            writer.run("INSERT INTO sees_fts(sees_fts, rank) VALUES('secure-delete', 1)")
            writer.run("INSERT INTO sees_fts(sees_fts, rank) VALUES('automerge', ?)", FTS_AUTOMERGE)
            writer.run("INSERT INTO sees_fts(sees_fts, rank) VALUES('crisismerge', ?)", FTS_CRISISMERGE)
          }
          cleanOnOpen = false
        }
        val foldNeedsConfig = writer.long("SELECT v FROM fts_fold_config WHERE k = 'secure-delete'") != 1L ||
          writer.long("SELECT v FROM fts_fold_config WHERE k = 'automerge'") != FTS_AUTOMERGE ||
          writer.long("SELECT v FROM fts_fold_config WHERE k = 'crisismerge'") != FTS_CRISISMERGE
        if (foldNeedsConfig) {
          writer.transaction {
            setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
            writer.run("INSERT INTO fts_fold(fts_fold, rank) VALUES('secure-delete', 1)")
            writer.run("INSERT INTO fts_fold(fts_fold, rank) VALUES('automerge', ?)", FTS_AUTOMERGE)
            writer.run("INSERT INTO fts_fold(fts_fold, rank) VALUES('crisismerge', ?)", FTS_CRISISMERGE)
          }
          cleanOnOpen = false
        }
        // Idempotently ensure compression & additive Clean/Organize tables exist on upgraded databases.
        if (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'compression_dicts'") == 0L ||
          writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'segment_text'") == 0L
        ) {
          writer.transaction {
            setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
            writer.exec(Schema.COMPRESSION_DICTS_DDL)
            writer.exec(Schema.SEGMENT_TEXT_DDL)
          }
          cleanOnOpen = false
        }
        if (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'file_hashes'") == 0L) {
          writer.transaction {
            setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
            writer.exec(CREATE_FILE_HASHES_SQL)
          }
          cleanOnOpen = false
        }
        if (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'clean_keep_prefs'") == 0L) {
          writer.transaction {
            setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
            writer.exec(CREATE_CLEAN_KEEP_PREFS_SQL)
          }
          cleanOnOpen = false
        }
        if (writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'organization_batches'") == 0L ||
          writer.long("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'organization_moves'") == 0L
        ) {
          writer.transaction {
            setMetaIn(writer, Schema.Meta.CLEAN_CLOSE, "0")
            writer.exec(CREATE_ORG_BATCHES_SQL)
            writer.exec(CREATE_ORG_MOVES_SQL)
          }
          cleanOnOpen = false
        }
        val pool = ArrayBlockingQueue<Db>(readerCount)
        repeat(readerCount) {
          val reader = Db(driver.open(file.path)).also { opened += it }
          reader.exec("PRAGMA busy_timeout = 5000")
          reader.exec("PRAGMA query_only = ON")
          reader.exec("PRAGMA temp_store = MEMORY")
          reader.exec("PRAGMA cache_size = -$readerCacheKb")
          if (mmapBytes > 0L) runCatching { reader.query("PRAGMA mmap_size = $mmapBytes") { } }
          pool.put(reader)
        }
        val store = IndexStore(file, writer, pool, dim, log, quickDim, cleanClose = cleanOnOpen, skippedFtsCheckOnOpen = skippedFtsCheck, initialStorage = storage)
        // After a v9 -> v10 upgrade, fold up to 500 rows immediately (small indexes finish in <20 ms; larger
        // indexes drain lazily via backfillFoldBatch() without blocking cold start).
        if (version in 1L until 10L) runCatching { store.backfillFoldBatch(500) }
        return store
      } catch (t: Throwable) {
        opened.forEach { runCatching { it.close() } }
        throw t
      }
    }
  }
}
