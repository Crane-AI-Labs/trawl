package com.craneai.findr.index

import com.craneai.findr.core.FileKind

/**
 * The index file's layout. One SQLite file holds everything, so a crash can never leave vectors out of step with the
 * rows that describe them. Differences from the first sketch, and why:
 *  - `files` is unique on (volume, mediastore_id): MediaStore ids are only unique per volume, and an SD card has its own.
 *  - `segments.text` is gone. The words live once, in `fts.body`, and snippets read them back from there; keeping a
 *    second copy would double the text on disk for nothing.
 *  - `segments.late` flags vectors from the later steps of a long file (see [Segment]).
 *  - A trigger drops the keyword row when a segment goes, so a cascade from `files` can never leave words behind.
 */
object Schema {
  const val VERSION = 10L

  /**
   * `meta.vec_gen` (EmbeddingGemma's modalities) and `meta.vec_gen_quick` (the quick-look pass's) count every change to what
   * the matching in-memory vector index holds: a vector added, replaced, re-flagged or removed, and a file that becomes or
   * stops being skipped. Each index keeps its vectors in a memory-mapped file ([com.craneai.findr.search.VectorFile]) and
   * trusts it on the next start only if the generation it last settled at is the generation now: a change the file did not
   * see (the app was killed between the database commit and the file update) can therefore never be missed, and the vectors
   * are never re-read from SQLite when nothing changed. Two counters, because the quick-look vectors come and go all day and
   * must not make the other file look out of date.
   */
  private fun bump(key: String) =
    "INSERT INTO meta(key, value) VALUES('$key', '1') ON CONFLICT(key) DO UPDATE SET value = CAST(value AS INTEGER) + 1;"

  private fun vecGenTriggers(name: String, key: String, own: (String) -> String): List<String> = listOf(
    """
    CREATE TRIGGER ${name}_insert AFTER INSERT ON segments WHEN new.vec IS NOT NULL AND ${own("new.modality")} BEGIN
      ${bump(key)}
    END
    """,
    """
    CREATE TRIGGER ${name}_update AFTER UPDATE OF vec, late, file, modality ON segments WHEN ${own("new.modality")} OR ${own("old.modality")} BEGIN
      ${bump(key)}
    END
    """,
    """
    CREATE TRIGGER ${name}_delete AFTER DELETE ON segments WHEN old.vec IS NOT NULL AND ${own("old.modality")} BEGIN
      ${bump(key)}
    END
    """,
  )

  val VEC_GEN_TRIGGERS: List<String> =
    vecGenTriggers("vec_gen", Meta.VEC_GEN) { "$it != 'clip'" } +
      vecGenTriggers("vec_gen_quick", Meta.VEC_GEN_QUICK) { "$it = 'clip'" } +
      """
    CREATE TRIGGER vec_gen_file AFTER UPDATE OF state, kind ON files WHEN (new.state = 'skipped') != (old.state = 'skipped') OR new.kind != old.kind BEGIN
      ${bump(Meta.VEC_GEN)}
      ${bump(Meta.VEC_GEN_QUICK)}
    END
    """

  val COMPRESSION_DICTS_DDL: String = """
    CREATE TABLE IF NOT EXISTS compression_dicts(
      dict_id INTEGER PRIMARY KEY,
      created_at INTEGER NOT NULL,
      sample_count INTEGER NOT NULL,
      bytes BLOB NOT NULL
    )
    """.trimIndent()

  val SEGMENT_TEXT_DDL: String = """
    CREATE TABLE IF NOT EXISTS segment_text(
      segment_id INTEGER PRIMARY KEY REFERENCES segments(id) ON DELETE CASCADE,
      body_zstd BLOB NOT NULL
    )
    """.trimIndent()

  /** Additive v9 partial and range indexes (used in both [CREATE] and migration 8 -> 9). */
  private val V9_INDEXES: List<String> = listOf(
    "CREATE INDEX IF NOT EXISTS files_volume_uri ON files(volume, uri)",
    "CREATE INDEX IF NOT EXISTS files_sensitive ON files(kind, date_ms) WHERE sensitive != 0 AND state != 'skipped'",
    "CREATE INDEX IF NOT EXISTS files_unscored_private ON files(kind, mtime DESC) WHERE looks_private IS NULL AND state != 'skipped'",
    "CREATE INDEX IF NOT EXISTS files_words_pending ON files(kind, state) WHERE detail IS NULL AND state IN ('new', 'searchable')",
    "CREATE INDEX IF NOT EXISTS segments_clip ON segments(file, vec IS NOT NULL) WHERE modality = 'clip'",
  )

  /**
   * Steps from one schema version to the next: MIGRATIONS[0] takes an index from version 1 to 2, and so on. An app
   * update upgrades the index in place, one transaction per step, instead of throwing a user's index away. To change
   * the layout: bump VERSION, change CREATE, add the step here, and freeze the old layout as
   * src/test/resources/schema/v<old>.sql (kotlin-fhir-engine's schema discipline, the research notes).
   * SchemaMigrationTest fails if CREATE changes without that.
   */
  val MIGRATIONS: List<List<String>> = listOf(
    // 1 -> 2: `files.sensitive`, the privacy flag bits (see [Sensitive]). SQLite splices an added column in right after the
    // last column definition, so CREATE below spells it the same way and a fresh index matches an upgraded one.
    listOf("ALTER TABLE files ADD COLUMN sensitive INTEGER NOT NULL DEFAULT 0"),
    // 2 -> 3: the "looks private" score of a picture (see PrivateLook). NULL: not scored yet; negative: tried, the picture can't be read.
    listOf("ALTER TABLE files ADD COLUMN looks_private REAL"),
    // 3 -> 4: the vector generation counters (see [VEC_GEN_TRIGGERS]). Triggers only: no column, no data moves.
    VEC_GEN_TRIGGERS,
    // 4 -> 5: `files.date_ms`, the date a person would give a file: the EXIF capture date of a photo (MediaStore DATE_TAKEN) when
    // it has one, otherwise the modified time. Every row starts at its mtime; clearing the MediaStore generations makes the next
    // crawl read every row again, which brings in the capture dates (the unchanged branch of upsertOne refreshes only this column).
    listOf(
      "ALTER TABLE files ADD COLUMN date_ms INTEGER NOT NULL DEFAULT 0",
      "UPDATE files SET date_ms = mtime",
      "CREATE INDEX files_date ON files(date_ms DESC)",
      "DELETE FROM meta WHERE key LIKE 'ms_generation:%'",
    ),
    // 5 -> 6: `segments.marks`, where each spoken segment sits inside a transcript piece (see [com.craneai.findr.core.TranscriptMarks]),
    // so a hit can say when the matched words were said. NULL on every old row, which keeps working (placed by character position).
    listOf("ALTER TABLE segments ADD COLUMN marks TEXT"),
    // 6 -> 7: `files(kind, state)`, so the per-kind-and-state counts behind every status (and the phone's "is anything waiting") read a
    // small index instead of the whole table: 115 ms -> 12 ms on 180,000 files (the research notes, "desktop-cpu-stats"). No data moves.
    listOf("CREATE INDEX files_kind_state ON files(kind, state)"),
    listOf(
      "CREATE VIRTUAL TABLE sees_fts USING fts5(body, tokenize = '$SEES_FTS_TOKENIZER')",
      "CREATE TRIGGER sees_gone AFTER DELETE ON segments BEGIN DELETE FROM sees_fts WHERE rowid = old.id; END",
    ),
    // 8 -> 9: partial and range indexes for folder prefix counts/removals, sensitive counts, unscored privacy queue, words-pending queue,
    // and quick-look clip lookups/counts. Indexes only: no column changes, no data moves.
    V9_INDEXES,
    // 9 -> 10: Dual-Layer FTS5 (lossless `fts` with `unicode61 remove_diacritics 0` + contentless sparse `fts_fold`).
    // Copies existing `fts_content` verbatim through a temp table so `sqlite_master.sql` matches a fresh v10 index identically.
    // `fts_fold` is backfilled lazily in non-blocking batches via [IndexStore.backfillFoldBatch].
    listOf(
      "CREATE TEMP TABLE _fts_v10_migrate(id INTEGER PRIMARY KEY, name TEXT, body TEXT)",
      "INSERT INTO _fts_v10_migrate(id, name, body) SELECT id, c0, c1 FROM fts_content",
      "DROP TABLE fts",
      "CREATE VIRTUAL TABLE fts USING fts5(name, body, tokenize = '$FTS_TOKENIZER')",
      "INSERT INTO fts(fts, rank) VALUES('secure-delete', 1)",
      "INSERT INTO fts(fts, rank) VALUES('automerge', 8)",
      "INSERT INTO fts(fts, rank) VALUES('crisismerge', 16)",
      "INSERT INTO fts(rowid, name, body) SELECT id, name, body FROM _fts_v10_migrate",
      "DROP TABLE _fts_v10_migrate",
      FTS_FOLD_CREATE,
      "INSERT INTO meta(key, value) VALUES('${Meta.FTS_FOLD_CURSOR}', '0') ON CONFLICT(key) DO UPDATE SET value = '0'",
    ),
  )

  /**
   * Lossless FTS5 tokenizer (`remove_diacritics 0`): preserves exact script distinctions (Russian `ё` vs `е`,
   * Cyrillic `й/ї/ў`, Latin diacritics, Arabic harakat). Language-aware folding and stemming live in [FTS_FOLD_CREATE].
   */
  const val FTS_TOKENIZER = "unicode61 remove_diacritics 0"
  /** Visual caption `sees_fts` holds English vision tags only and retains Porter stemming. */
  const val SEES_FTS_TOKENIZER = "porter unicode61 remove_diacritics 2"
  /** Contentless, posting-only (`detail='none'`) sparse fold layer paired with lossless `fts`. */
  const val FTS_FOLD_CREATE = "CREATE VIRTUAL TABLE fts_fold USING fts5(fold, content='', detail='none', tokenize = '$FTS_TOKENIZER')"

  val CREATE = listOf(
    """
    CREATE TABLE meta(
      key TEXT PRIMARY KEY,
      value TEXT NOT NULL
    )
    """,
    """
    CREATE TABLE files(
      id INTEGER PRIMARY KEY,
      volume TEXT NOT NULL,
      mediastore_id INTEGER NOT NULL,
      uri TEXT NOT NULL,
      rel_path TEXT NOT NULL,
      name TEXT NOT NULL,
      kind TEXT NOT NULL,
      mime TEXT,
      size INTEGER NOT NULL,
      mtime INTEGER NOT NULL,
      width INTEGER,
      height INTEGER,
      duration_ms INTEGER,
      pages INTEGER,
      state TEXT NOT NULL DEFAULT 'new',
      detail TEXT,
      fingerprint TEXT NOT NULL,
      priority INTEGER NOT NULL DEFAULT 9,
      info TEXT,
      indexed_at INTEGER, sensitive INTEGER NOT NULL DEFAULT 0, looks_private REAL, date_ms INTEGER NOT NULL DEFAULT 0,
      UNIQUE(volume, mediastore_id)
    )
    """,
    "CREATE INDEX files_work ON files(state, priority, mtime DESC)",
    "CREATE INDEX files_kind_mtime ON files(kind, mtime DESC)",
    "CREATE INDEX files_date ON files(date_ms DESC)",
    "CREATE INDEX files_kind_state ON files(kind, state)",
    """
    CREATE TABLE segments(
      id INTEGER PRIMARY KEY,
      file INTEGER NOT NULL REFERENCES files(id) ON DELETE CASCADE,
      kind TEXT NOT NULL,
      modality TEXT NOT NULL DEFAULT 'none',
      loc_start INTEGER,
      loc_end INTEGER,
      late INTEGER NOT NULL DEFAULT 0,
      vec BLOB
    , marks TEXT)
    """,
    "CREATE INDEX segments_file ON segments(file)",
    COMPRESSION_DICTS_DDL,
    SEGMENT_TEXT_DDL,
    "CREATE VIRTUAL TABLE fts USING fts5(name, body, tokenize = '$FTS_TOKENIZER')",
    FTS_FOLD_CREATE,
    "CREATE VIRTUAL TABLE sees_fts USING fts5(body, tokenize = '$SEES_FTS_TOKENIZER')",
    "CREATE TRIGGER sees_gone AFTER DELETE ON segments BEGIN DELETE FROM sees_fts WHERE rowid = old.id; END",
    """
    CREATE TRIGGER segments_gone AFTER DELETE ON segments BEGIN
      DELETE FROM fts WHERE rowid = old.id;
    END
    """,
  ) + V9_INDEXES + VEC_GEN_TRIGGERS

  /**
   * `files.sensitive` is a set of bits, so each reason a file is hidden can be added and removed on its own. A file is
   * sensitive while any bit is set. Only the person sets them: there is no classifier (the research notes).
   */
  object Sensitive {
    /** The person marked this file ("Mark as sensitive"). */
    const val MARKED = 1
    /** The file sits in a folder the person marked private. */
    const val FOLDER = 2
  }

  /**
   * What `segments.late` holds (an INTEGER, so this adds no column and needs no schema version). 0: a current vector that
   * sets the z-scale. [LATER_STEP]: a vector from a later step of a long file, scored on the scale but not moving it.
   * [STALE]: a vector made by the previous model, kept searchable until its file is read again with the new one (the
   * progressive re-embed, [IndexStore.ensureModelFingerprint]); it too is scored but does not move the scale. A new read
   * replaces the whole file's segments in one transaction, so a stale vector disappears exactly when its successor appears.
   */
  object Late {
    const val CURRENT = 0
    const val LATER_STEP = 1
    const val STALE = 2
  }

  /** A file modified within this many days runs before the older backlog, whatever its kind. */
  const val RECENT_DAYS = 14L
  const val RECENT_MS = RECENT_DAYS * 24 * 60 * 60 * 1000

  /**
   * The order of the work queue, stored with the row so the queue stays an index scan: files from the last [RECENT_DAYS] days
   * come first (0, newest first by mtime), then the older backlog by kind (1 + [kindPriority]). A voice note received today
   * used to wait behind the whole photo backlog. A file stays at the front after it ages past the window: that's fine, it
   * only reorders the backlog. 'Prioritize' sets -1 and is kept by [IndexStore.reprioritise].
   */
  fun priority(kind: FileKind, mtimeMs: Long, nowMs: Long): Int =
    if (mtimeMs >= nowMs - RECENT_MS) 0 else 1 + kindPriority(kind)

  /**
   * The words pass's own order (document text, text read from images): recent and prioritized files keep their place, then the
   * older backlog runs documents first, then screenshots, then photos, then big documents. Measured on the TECNO KN3 with a
   * realistic phone (internal/research/usage-sim.md): a document's text takes a median 0.05 s, a photo's OCR 0.7 s, so in
   * [kindPriority]'s order 1,000 old photos kept every old document unsearchable by its words for about 12 minutes (5,000 for an
   * hour), for work that cost the documents 3 s in all. A document over [WORDS_BIG_DOC_BYTES] (the 1,161-page clinical guidelines
   * took 49 s) goes after the photos, so a few long PDFs can't hold up everyone's screenshots and receipts.
   * An ORDER BY expression, not a column: the queue is fetched 8 files at a time, so a sort per fetch is noise.
   */
  const val WORDS_BIG_DOC_BYTES = 5L * 1024 * 1024

  private const val DAY_MS = 24L * 60 * 60 * 1000
  private const val SMALL_DOC = "kind IN ('DOCUMENT','PDF') AND size <= $WORDS_BIG_DOC_BYTES"

  /**
   * Inside the recent window, files of the same day are not equal: a screenshot or a small document is understood in a
   * fraction of the time a long file or a recording takes, and is the thing someone searches for first. So within the window the
   * queue runs newest DAY first (a file from today is never behind one from last week), then cheap-first inside the day, then
   * newest first by time. Measured before and after in internal/research/index-order.md.
   * Only the sort changes: no row is rewritten, the stored priority is as before, so nothing needs migrating.
   */
  private const val RECENT_DAY = "CASE WHEN priority = 0 THEN -(mtime / $DAY_MS) ELSE 0 END"

  /** [IndexStore.nextWithoutWords]: recent and prioritized files first (newest day, then small documents' text, screenshots, photos, the rest). */
  val WORDS_ORDER = "CASE WHEN priority <= 0 THEN priority ELSE CASE " +
    "WHEN $SMALL_DOC THEN 1 WHEN kind = 'SCREENSHOT' THEN 2 " +
    "WHEN kind = 'IMAGE' THEN 3 WHEN kind IN ('DOCUMENT','PDF') THEN 4 ELSE 5 END END, " +
    "$RECENT_DAY, " +
    "CASE WHEN priority <> 0 THEN 0 WHEN $SMALL_DOC THEN 0 WHEN kind = 'SCREENSHOT' THEN 1 WHEN kind = 'IMAGE' THEN 2 " +
    "WHEN kind IN ('DOCUMENT','PDF') THEN 3 ELSE 4 END"

  /**
   * [IndexStore.nextPending], the full-meaning queue: prioritized (-1), then the recent window (newest day first, then screenshots and
   * small documents, then photos, then the rest, newest first), then the older backlog small documents first (a document is a
   * few chunks), screenshots, photos, long documents, videos, audio. A recording or video is still served by its own fair turns
   * (MediaShare), whatever its place here.
   */
  val QUEUE_ORDER = "CASE WHEN priority <= 0 THEN priority ELSE CASE " +
    "WHEN $SMALL_DOC THEN 1 WHEN kind = 'SCREENSHOT' THEN 2 WHEN kind = 'IMAGE' THEN 3 " +
    "WHEN kind IN ('DOCUMENT','PDF') THEN 4 WHEN kind = 'VIDEO' THEN 5 WHEN kind = 'AUDIO' THEN 6 ELSE 9 END END, " +
    "$RECENT_DAY, " +
    "CASE WHEN priority <> 0 THEN 0 WHEN $SMALL_DOC OR kind = 'SCREENSHOT' THEN 0 WHEN kind = 'IMAGE' THEN 1 ELSE 2 END"

  /** Within the older backlog: what people look for first. Lower runs earlier. */
  fun kindPriority(kind: FileKind): Int = when (kind) {
    FileKind.SCREENSHOT -> 0
    FileKind.IMAGE -> 1
    FileKind.DOCUMENT, FileKind.PDF -> 2
    FileKind.VIDEO -> 3
    FileKind.AUDIO -> 4
    FileKind.OTHER -> 9
  }

  object Meta {
    const val MODEL_FINGERPRINT = "model_fingerprint"
    /** The text model alone (D4): when only it changes, text is re-embedded and image/audio vectors stay. */
    const val TEXT_FINGERPRINT = "text_fingerprint"
    /** "after:until": text vectors of recordings and videos still to re-embed after a text-model change. */
    const val TEXT_REDO = "text_redo"
    /** How many files the last model upgrade queued for a progressive re-embed: the M of "N of M" on the meter. */
    const val REEMBED_TOTAL = "reembed_total"
    const val SCHEMA = "schema_version"
    /** Bumped by triggers on every change to EmbeddingGemma's searchable vectors ([VEC_GEN_TRIGGERS]). Absent means none yet. */
    const val VEC_GEN = "vec_gen"
    /** The same for the quick-look vectors (modality `clip`). */
    const val VEC_GEN_QUICK = "vec_gen_quick"
    /** Which model wrote the `files.looks_private` scores; a different one clears them so the pictures are scored again. */
    const val PRIVATE_MODEL = "private_model"
    /** `'1'` after a clean [IndexStore.close] + WAL truncate, cleared to `'0'` on first write; lets `fastOpen` skip full integrity checks. */
    const val CLEAN_CLOSE = "clean_close"
    /** Deterministic SHA-256 fingerprint of the [PrivacyRules] last synced onto `files.sensitive`, for O(1) [IndexStore.applyRules] short-circuit. */
    const val RULES_FINGERPRINT = "rules_fingerprint"
    /** Highest `fts` rowid backfilled into `fts_fold` after a v9 -> v10 upgrade; absent once backfill is complete. */
    const val FTS_FOLD_CURSOR = "fts_fold_backfill_cursor"
    /** Active `compression_dicts.dict_id` used for new compressed `segment_text` writes (1 = bundled generic dict, 2+ = on-device personal dict). */
    const val ACTIVE_DICT_ID = "active_dict_id"
    /** `'1'` once `fts` has been explicitly migrated to contentless FTS5 (`content=''`); absent/0 on standard dual-read indexes. */
    const val CONTENTLESS_FTS = "contentless_fts"
    fun mediaVersion(volume: String) = "ms_version:$volume"
    fun mediaGeneration(volume: String) = "ms_generation:$volume"
  }
}
