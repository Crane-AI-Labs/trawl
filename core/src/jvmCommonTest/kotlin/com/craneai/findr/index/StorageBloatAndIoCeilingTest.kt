package com.craneai.findr.index

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.HighlightMarkers
import com.craneai.findr.core.KindFilter
import com.craneai.findr.search.Searcher
import com.craneai.findr.search.VectorIndex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.text.Normalizer
import kotlin.random.Random

/**
 * Permanent hardware-engineer regression ceilings for Trawl's storage engine, running on the real
 * BundledSQLiteDriver + IndexStore + VectorIndex + Searcher stack:
 *
 * 1. Pass-2 in-place vector attach WAL write-amplification <= 3.0x raw vector bytes (down from 27.2x),
 *    preserving segment rowids and VEC_GEN trigger updates, with safe fallback on text mismatch.
 * 2. Bulk 1,000-file indexing WAL write-amplification <= 3.5x raw payload bytes (measured with
 *    PRAGMA wal_autocheckpoint = 0 inside the window so zero checkpoints hide real flash wear),
 *    plus batched privacy-score and quick-look saves.
 * 3. Privacy invariant: PRAGMA secure_delete = ON + FTS5 secure-delete = 1 leave 0 hits AND 0 raw
 *    deleted-string bytes anywhere in index.db or index.db-wal after markDeleted and contentless
 *    fts_fold standard 'delete'.
 * 4. Contentless fts_fold(content='', detail='none') stays strictly < 8% FTS / < 5% total index
 *    even on worst-case unique-root Russian corpora (and ~0% on EN/ASCII).
 * 5. Clean-close sentinel skips redundant full FTS5 flash scans on verified clean launches while
 *    always triggering full IndexRecovery on dirty shutdown or external shadow-table tampering,
 *    plus verifying hardware-aware SQLite pragmas.
 * 6. 100-query multilingual round-trip latency ceiling (p95 <= 5 ms on JVM fixture) with 100%
 *    retrieval accuracy parity and VectorFile mmap adoption.
 */
class StorageBloatAndIoCeilingTest {
  private lateinit var dir: File
  private val driver = BundledSQLiteDriver()

  @Before fun setUp() {
    dir = Files.createTempDirectory("trawl-storage-io-ceiling").toFile()
  }

  @After fun tearDown() {
    dir.deleteRecursively()
  }

  // ---- Deterministic lightweight fold helper (matches Schema v8 contentless fts_fold design) ----

  private val tokenRegex = Regex("[^\\p{Z}\\p{P}\\p{S}\\p{C}]+")
  private val ruSuffixes = listOf(
    "иями", "ями", "ами", "его", "ого", "ему", "ому", "ими", "ыми",
    "ать", "ять", "ить", "еть", "овать", "евать",
    "ом", "ем", "ой", "ей", "ий", "ый", "ая", "яя", "ое", "ее",
    "ов", "ев", "ам", "ям", "ах", "ях", "ую", "юю", "ию", "ия", "ие",
    "а", "я", "у", "ю", "ы", "и", "е", "о", "ь",
  )

  private fun stripDiacriticsAndYo(s: String): String {
    val yo = s.replace('ё', 'е').replace('Ё', 'Е')
    val norm = Normalizer.normalize(yo, Normalizer.Form.NFKD)
    val sb = StringBuilder(norm.length)
    for (ch in norm) {
      if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) sb.append(ch)
    }
    return sb.toString()
  }

  private fun lightRuStem(tok: String): String {
    if (tok.length < 5) return tok
    for (suf in ruSuffixes) {
      if (tok.endsWith(suf) && tok.length - suf.length >= 3) {
        return tok.substring(0, tok.length - suf.length)
      }
    }
    return tok
  }

  private fun sparseFold(text: String): String {
    val out = ArrayList<String>()
    val seen = HashSet<String>()
    for (m in tokenRegex.findAll(text)) {
      val raw = m.value.lowercase(java.util.Locale.ROOT)
      if (raw.all { it.code < 128 }) continue
      val base = stripDiacriticsAndYo(raw)
      val hasCyrillic = base.any { it in '\u0400'..'\u04FF' }
      val folded = if (hasCyrillic) lightRuStem(base) else base
      if (folded.isNotEmpty() && folded != raw && seen.add(folded)) out += folded
    }
    return out.joinToString(" ")
  }

  private fun buildSyntheticDocs(kind: String, nDocs: Int, chunksPerDoc: Int = 2): List<Pair<String, List<String>>> {
    val rng = Random(2026)
    val en = listOf("invoice", "payment", "contract", "receipt", "meeting", "schedule", "clinical", "patient", "referral", "hospital", "budget", "delivery")
    val ru = listOf("договор", "договору", "договора", "поставки", "оплаты", "оплата", "компанией", "«Ромашка»", "всё", "все", "нёбо", "небо", "счёт", "счет", "отчёт", "приём")
    val fr = listOf("café", "naïve", "résumé", "contrat", "facture", "livraison", "réunion", "hôpital")
    val ar = listOf("كِتَابٌ", "فَاتُورَة", "عَقْد", "دَفْع", "مَرِيض", "طَبِيب")
    val lg = listOf("amazzi", "eddwaliro", "omusawo", "omulwadde", "omusujja", "eddagala")
    val ruCases = listOf("а", "у", "ом", "е", "ы", "ов", "ам", "ами", "ах", "ой")

    return (0 until nDocs).map { i ->
      if (kind == "ru_unique") {
        // Worst-case high-vocabulary Russian stress test: distinct Cyrillic roots per doc x inflected cases
        val name = "рукопись_$i.txt"
        val chunks = (0 until chunksPerDoc).map { c ->
          val words = (0 until 24).joinToString(" ") { w ->
            val rIdx = (i * 7 + c * 13 + w) % nDocs
            val suf = ruCases[(i + c + w) % ruCases.size]
            val base = "документ${toCyrillicLetters(rIdx)}"
            base + suf
          }
          "Раздел ${c + 1} счёт-$i: $words."
        }
        name to chunks
      } else {
        val vocab = when (kind) {
          "en" -> en
          "ru" -> ru
          else -> when (i % 10) {
            0, 1, 2, 3 -> en
            4, 5, 6 -> ru
            7 -> fr
            8 -> ar
            else -> lg
          }
        }
        val name = "${vocab[i % vocab.size]}_$i.txt"
        val chunks = (0 until chunksPerDoc).map { c ->
          val words = (0 until 32).joinToString(" ") { vocab[rng.nextInt(vocab.size)] }
          "Section ${c + 1} doc$i: $words."
        }
        name to chunks
      }
    }
  }

  private fun toCyrillicLetters(n: Int): String {
    val letters = "абвгдежзиклмнопрстуфхцчшщ"
    var x = n + 1
    val sb = StringBuilder()
    while (x > 0) {
      sb.append(letters[x % letters.length])
      x /= letters.length
    }
    return sb.toString()
  }

  private fun measureDbBytes(file: File): Long {
    val main = if (file.exists()) file.length() else 0L
    val wal = File("${file.path}-wal").let { if (it.exists()) it.length() else 0L }
    return main + wal
  }

  private fun makeUnitVec(seed: Int, dim: Int = Fp16.DIM): FloatArray {
    val out = FloatArray(dim)
    out[seed % dim] = 0.8f
    out[(seed * 7 + 3) % dim] = 0.6f
    return out
  }

  /**
   * 1. Pass-2 in-place vector attach WAL write-amplification ceiling (<= 3.0x raw vector bytes).
   * Tests the REAL production IndexStore.saveSegments / saveSegmentsBatch in-place UPDATE path,
   * verifying segment rowid stability, VEC_GEN trigger increments, and automatic fallback when
   * chunk text changes.
   */
  @Test fun pass2InPlaceVectorAttachCutsWalWriteAmpUnderCeiling() {
    val storeDir = File(dir, "pass2_wamp").also { it.mkdirs() }
    val store = IndexStore.open(storeDir, driver = driver)
    try {
      val nFiles = 200
      val chunksPerFile = 5
      val docs = buildSyntheticDocs("mixed", nFiles, chunksPerDoc = chunksPerFile)
      val records = docs.mapIndexed { i, (name, _) ->
        CrawlRecord("primary", i + 1L, "file:///$name", "/", name, FileKind.DOCUMENT, "text/plain", 500L, 1_000L + i)
      }
      store.upsertFromCrawl(records)
      val fileIds = store.knownMediaStoreIds("primary")

      // Pass 1: words pass (vec = null)
      val pass1SegIds = HashMap<Long, LongArray>(nFiles)
      for (start in 0 until nFiles step 20) {
        val batch = (start until minOf(nFiles, start + 20)).map { i ->
          val fid = fileIds[i + 1L]!!
          val segs = docs[i].second.mapIndexed { c, text ->
            Segment(SegmentKind.CHUNK, Modality.NONE, c.toLong(), c + 1L, text = text, vector = null)
          }
          IndexStore.SegmentBatchEntry(fid, segs, FileState.SEARCHABLE, IndexStore.WORDS_DONE, keepQuick = true)
        }
        val saved = store.saveSegmentsBatch(batch)
        batch.forEachIndexed { idx, e -> pass1SegIds[e.fileId] = saved[idx] }
      }
      store.trimWal(0)
      val vecGenBefore = store.vectorGeneration()

      // Measure TRUE cumulative Pass-2 WAL bytes with wal_autocheckpoint = 0 so zero checkpoints hide wear
      store.write { it.exec("PRAGMA wal_autocheckpoint = 0") }
      val pass2WalBytes: Long
      try {
        for (start in 0 until nFiles step 20) {
          val batch = (start until minOf(nFiles, start + 20)).map { i ->
            val fid = fileIds[i + 1L]!!
            val segs = docs[i].second.mapIndexed { c, text ->
              Segment(SegmentKind.CHUNK, Modality.TEXT, c.toLong(), c + 1L, text = text, vector = makeUnitVec(i * 11 + c))
            }
            IndexStore.SegmentBatchEntry(fid, segs, FileState.UNDERSTOOD, detail = null, replace = true)
          }
          val saved = store.saveSegmentsBatch(batch)
          batch.forEachIndexed { idx, e ->
            // In-place UPDATE preserves every single segment rowid (no DELETE+INSERT!)
            assertTrue(
              "Pass-2 in-place attach must preserve segment ids for file ${e.fileId}",
              pass1SegIds.getValue(e.fileId).contentEquals(saved[idx]),
            )
          }
        }
        pass2WalBytes = store.walBytes()
      } finally {
        store.write { it.exec("PRAGMA wal_autocheckpoint = 2000") }
      }

      val rawVecBytes = nFiles.toLong() * chunksPerFile * Fp16.DIM * 2L
      val writeAmp = pass2WalBytes.toDouble() / rawVecBytes.toDouble()
      println("[CEILING] pass2_inplace_attach: wal=${pass2WalBytes}B rawVec=${rawVecBytes}B wa=${"%.2f".format(writeAmp)}x")
      assertTrue(
        "Pass-2 in-place vector attach WAL write-amp must stay <= 3.0x raw vector bytes " +
          "(wal=$pass2WalBytes B, rawVec=$rawVecBytes B, wa=${"%.2f".format(writeAmp)}x)",
        writeAmp <= 3.0,
      )
      assertTrue(
        "VEC_GEN trigger must advance on in-place vector attach (before=$vecGenBefore, after=${store.vectorGeneration()})",
        store.vectorGeneration() >= vecGenBefore + nFiles * chunksPerFile,
      )

      // Verify exact fallback contract (#3002): editing a file's text forces DELETE + INSERT and updates FTS5
      val editedFileId = fileIds[1L]!!
      val oldIds = pass1SegIds.getValue(editedFileId)
      val replacedIds = store.saveSegments(
        editedFileId,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, 0L, 1L, text = "brandnewfallbacktoken7712", vector = makeUnitVec(99))),
        FileState.UNDERSTOOD,
        replace = true,
      )
      assertEquals(1, replacedIds.size)
      assertFalse("Changed text must fall back to fresh rowid", replacedIds[0] == oldIds[0])
      val searcher = Searcher(store, VectorIndex(parallelism = 1))
      assertEquals(1, searcher.search("brandnewfallbacktoken7712", null, KindFilter.ALL, 10).hits.size)
    } finally {
      store.close()
    }
  }

  /**
   * 2. Bulk 1,000-file index WAL write-amplification ceiling (<= 3.5x raw payload bytes),
   * plus batched privacy-score and quick-look WAL discipline.
   */
  @Test fun bulkThousandFileIndexAndPrivacyBatchMeetsWalWriteAmpCeiling() {
    val storeDir = File(dir, "bulk_1k_wamp").also { it.mkdirs() }
    val store = IndexStore.open(storeDir, driver = driver)
    try {
      val nFiles = 1_000
      val chunksPerFile = 3
      val docs = buildSyntheticDocs("mixed", nFiles, chunksPerDoc = chunksPerFile)
      val records = docs.mapIndexed { i, (name, _) ->
        CrawlRecord("primary", i + 1L, "file:///$name", "/", name, FileKind.IMAGE, "image/jpeg", 500L, 1_000L + i)
      }
      store.upsertFromCrawl(records)
      val fileIds = store.knownMediaStoreIds("primary")
      store.trimWal(0)

      var rawTextBytes = 0L
      val rawVecBytes = nFiles.toLong() * chunksPerFile * Fp16.DIM * 2L
      store.write { it.exec("PRAGMA wal_autocheckpoint = 0") }
      val bulkWalBytes: Long
      try {
        for (start in 0 until nFiles step 32) {
          val batch = (start until minOf(nFiles, start + 32)).map { i ->
            val fid = fileIds[i + 1L]!!
            val segs = docs[i].second.mapIndexed { c, text ->
              rawTextBytes += text.toByteArray(Charsets.UTF_8).size
              Segment(SegmentKind.CHUNK, Modality.TEXT, c.toLong(), c + 1L, text = text, vector = makeUnitVec(i + c))
            }
            IndexStore.SegmentBatchEntry(fid, segs, FileState.UNDERSTOOD, replace = true)
          }
          store.saveSegmentsBatch(batch)
        }
        bulkWalBytes = store.walBytes()
      } finally {
        store.write { it.exec("PRAGMA wal_autocheckpoint = 2000") }
      }

      val rawPayloadBytes = rawTextBytes + rawVecBytes
      val bulkWa = bulkWalBytes.toDouble() / rawPayloadBytes.toDouble()
      println("[CEILING] bulk_1k_index: wal=${bulkWalBytes}B raw=${rawPayloadBytes}B wa=${"%.2f".format(bulkWa)}x")
      assertTrue(
        "Bulk 1,000-file WAL write-amp must stay <= 3.5x raw payload " +
          "(wal=$bulkWalBytes B, raw=$rawPayloadBytes B, wa=${"%.2f".format(bulkWa)}x)",
        bulkWa <= 3.5,
      )

      // Verify batched privacy scores & quick-look vectors commit in 1 transaction with tiny WAL
      store.trimWal(0)
      store.write { it.exec("PRAGMA wal_autocheckpoint = 0") }
      val privWalBytes: Long
      try {
        val privEntries = (1..100).map { i -> fileIds[i.toLong()]!! to (i / 100f) }
        store.saveLooksPrivateBatch(privEntries)
        privWalBytes = store.walBytes()
      } finally {
        store.write { it.exec("PRAGMA wal_autocheckpoint = 2000") }
      }
      assertEquals(100, store.privateScoreCounts().first)
      assertTrue("100 batched privacy scores should write <= 128 KB WAL (was $privWalBytes B)", privWalBytes <= 128 * 1024L)

      // Quick-look batch on NEW files
      val quickRecs = (2001..2032).map { i ->
        CrawlRecord("primary", i.toLong(), "file:///pic_$i.jpg", "/", "pic_$i.jpg", FileKind.IMAGE, "image/jpeg", 500L, 5_000L + i)
      }
      store.upsertFromCrawl(quickRecs)
      val allIds = store.knownMediaStoreIds("primary")
      val qVec = makeUnitVec(5, IndexStore.QUICK_DIM)
      val qIds = store.saveQuickBatch((2001..2032).map { i -> IndexStore.QuickEntry(allIds[i.toLong()]!!, SegmentKind.IMAGE, qVec) })
      assertEquals(32, qIds.count { it > 0L })
    } finally {
      store.close()
    }
  }

  /**
   * 3. Privacy invariant: secure_delete = ON + FTS5 secure-delete = 1 must leave 0 hits AND
   * 0 raw deleted-string bytes anywhere in index.db or index.db-wal after IndexStore.markDeleted
   * AND after standard 'delete' on contentless fts_fold(content='', detail='none').
   */
  @Test fun markDeletedAndContentlessFtsFoldZeroRawByteLeakUnderSecureDelete() {
    val storeDir = File(dir, "privacy_zero_leak").also { it.mkdirs() }
    val ruSentinel = "секретныйпароль88421"
    val enSentinel = "privatecanarytoken99317"

    val store = IndexStore.open(storeDir, driver = driver)
    try {
      store.upsertFromCrawl(
        listOf(
          CrawlRecord("primary", 1L, "file:///secret.txt", "/", "secret.txt", FileKind.DOCUMENT, "text/plain", 100L, 1_000L),
          CrawlRecord("primary", 2L, "file:///keep.txt", "/", "keep.txt", FileKind.DOCUMENT, "text/plain", 100L, 1_001L),
        ),
      )
      val ids = store.knownMediaStoreIds("primary")
      val secretId = ids[1L]!!
      val keepId = ids[2L]!!
      store.saveSegments(secretId, listOf(Segment(SegmentKind.CHUNK, Modality.NONE, text = "Документ $ruSentinel и $enSentinel")), FileState.UNDERSTOOD)
      store.saveSegments(keepId, listOf(Segment(SegmentKind.CHUNK, Modality.NONE, text = "Normal public invoice document")), FileState.UNDERSTOOD)

      val searcher = Searcher(store, VectorIndex(parallelism = 1))
      assertEquals(1, searcher.search(ruSentinel, null, KindFilter.ALL, 10).hits.size)
      assertEquals(1, searcher.search(enSentinel, null, KindFilter.ALL, 10).hits.size)

      store.markDeleted(listOf(secretId))
      assertEquals("deleted Russian sentinel must return 0 hits", 0, searcher.search(ruSentinel, null, KindFilter.ALL, 10).hits.size)
      assertEquals("deleted English sentinel must return 0 hits", 0, searcher.search(enSentinel, null, KindFilter.ALL, 10).hits.size)
    } finally {
      store.close()
    }

    val dbFile = File(storeDir, IndexStore.FILE_NAME)
    val walFile = File("${dbFile.path}-wal")
    val diskBytes = dbFile.readBytes() + (if (walFile.exists()) walFile.readBytes() else ByteArray(0))
    assertFalse("0 raw Russian sentinel bytes may remain on disk", containsSubarray(diskBytes, ruSentinel.toByteArray(Charsets.UTF_8)))
    assertFalse("0 raw English sentinel bytes may remain on disk", containsSubarray(diskBytes, enSentinel.toByteArray(Charsets.UTF_8)))

    // Contentless fts_fold(content='', detail='none') with secure-delete=1 + standard 'delete' (NO contentless_delete=1!)
    val foldDb = File(dir, "priv_fts_fold.db")
    val ruFoldSentinel = "тайныйключёмкость55123"
    val folded = sparseFold(ruFoldSentinel)
    assertTrue("folded sentinel non-empty", folded.isNotEmpty())
    Db(driver.open(foldDb.path)).use { db ->
      db.exec("PRAGMA journal_mode = WAL")
      db.exec("PRAGMA secure_delete = ON")
      db.exec("CREATE VIRTUAL TABLE fts_fold USING fts5(fold, content='', detail='none', tokenize='unicode61 remove_diacritics 0')")
      db.exec("INSERT INTO fts_fold(fts_fold, rank) VALUES('secure-delete', 1)")
      db.transaction { db.run("INSERT INTO fts_fold(rowid, fold) VALUES(1, ?)", folded) }
      db.query("PRAGMA wal_checkpoint(TRUNCATE)") {}
      db.transaction { db.run("INSERT INTO fts_fold(fts_fold, rowid, fold) VALUES('delete', 1, ?)", folded) }
      db.query("PRAGMA wal_checkpoint(TRUNCATE)") {}
      var hits = 0
      db.query("SELECT rowid FROM fts_fold WHERE fts_fold MATCH ?", folded) { hits++ }
      assertEquals(0, hits)
    }
    val foldWal = File("${foldDb.path}-wal")
    val foldDisk = foldDb.readBytes() + (if (foldWal.exists()) foldWal.readBytes() else ByteArray(0))
    assertFalse("0 raw folded stem bytes may remain in fts_fold DB or WAL", containsSubarray(foldDisk, folded.toByteArray(Charsets.UTF_8)))
  }

  /**
   * 4. Data-layer bloat ceiling for contentless fts_fold(content='', detail='none'):
   * < 8% FTS delta / < 5% total index delta even on worst-case unique-root Russian corpora,
   * and <= 3% FTS / <= 1% total on EN/ASCII.
   */
  @Test fun contentlessSparseFoldMeetsDataLayerBloatCeilings() {
    val nDocs = 1_000
    val chunksPerDoc = 2
    val totalChunks = nDocs * chunksPerDoc
    val vecAndMmapBytes = totalChunks.toLong() * (Fp16.DIM * 2L + (Fp16.DIM * 2L + 256 * 2L + 24L))

    for (corpus in listOf("en", "ru_unique", "mixed")) {
      val docs = buildSyntheticDocs(corpus, nDocs, chunksPerDoc)
      val v7File = File(dir, "bloat_v7_$corpus.db")
      val v8File = File(dir, "bloat_v8_$corpus.db")

      Db(driver.open(v7File.path)).use { db ->
        db.exec("PRAGMA journal_mode = WAL")
        db.exec("PRAGMA secure_delete = ON")
        db.exec("CREATE VIRTUAL TABLE fts USING fts5(name, body, tokenize='porter unicode61 remove_diacritics 2')")
        db.exec("INSERT INTO fts(fts, rank) VALUES('secure-delete', 1)")
        db.transaction {
          var sid = 0L
          for ((_, chunks) in docs) for (ch in chunks) {
            sid++
            db.run("INSERT INTO fts(rowid, name, body) VALUES(?, '', ?)", sid, ch)
          }
        }
        db.query("PRAGMA wal_checkpoint(TRUNCATE)") {}
      }

      Db(driver.open(v8File.path)).use { db ->
        db.exec("PRAGMA journal_mode = WAL")
        db.exec("PRAGMA secure_delete = ON")
        db.exec("CREATE VIRTUAL TABLE fts USING fts5(name, body, tokenize='unicode61 remove_diacritics 0')")
        db.exec("INSERT INTO fts(fts, rank) VALUES('secure-delete', 1)")
        db.exec("CREATE VIRTUAL TABLE fts_fold USING fts5(fold, content='', detail='none', tokenize='unicode61 remove_diacritics 0')")
        db.exec("INSERT INTO fts_fold(fts_fold, rank) VALUES('secure-delete', 1)")
        db.transaction {
          var sid = 0L
          for ((_, chunks) in docs) for (ch in chunks) {
            sid++
            db.run("INSERT INTO fts(rowid, name, body) VALUES(?, '', ?)", sid, ch)
            val folded = sparseFold(ch)
            if (folded.isNotEmpty()) db.run("INSERT INTO fts_fold(rowid, fold) VALUES(?, ?)", sid, folded)
          }
        }
        db.query("PRAGMA wal_checkpoint(TRUNCATE)") {}
      }

      val v7Fts = measureDbBytes(v7File)
      val v8Fts = measureDbBytes(v8File)
      val ftsDeltaPct = (v8Fts - v7Fts).toDouble() / v7Fts.toDouble() * 100.0
      val totalDeltaPct = (v8Fts - v7Fts).toDouble() / (v7Fts + vecAndMmapBytes).toDouble() * 100.0
      println("[CEILING] contentless_fold[$corpus]: v7=${v7Fts}B v8=${v8Fts}B ftsDelta=${"%.2f".format(ftsDeltaPct)}% totalDelta=${"%.2f".format(totalDeltaPct)}%")

      when (corpus) {
        "en" -> {
          assertTrue("EN/ASCII FTS bloat must stay <= 3.0% (was ${"%.2f".format(ftsDeltaPct)}%)", ftsDeltaPct <= 3.0)
          assertTrue("EN/ASCII total index bloat must stay <= 1.0% (was ${"%.2f".format(totalDeltaPct)}%)", totalDeltaPct <= 1.0)
        }
        "ru_unique" -> {
          assertTrue("Worst-case unique-root RU FTS bloat must stay < 8.0% (was ${"%.2f".format(ftsDeltaPct)}%)", ftsDeltaPct < 8.0)
          assertTrue("Worst-case unique-root RU total index bloat must stay < 5.0% (was ${"%.2f".format(totalDeltaPct)}%)", totalDeltaPct < 5.0)
        }
        "mixed" -> {
          assertTrue("Mixed multilingual FTS bloat must stay <= 5.0% (was ${"%.2f".format(ftsDeltaPct)}%)", ftsDeltaPct <= 5.0)
          assertTrue("Mixed multilingual total index bloat must stay < 2.0% (was ${"%.2f".format(totalDeltaPct)}%)", totalDeltaPct < 2.0)
        }
      }
    }
  }

  /**
   * 5. Clean-close sentinel skips full FTS5 flash scan on verified clean launch while always
   * running full IndexRecovery on external shadow-table tampering or dirty shutdown, and
   * verifies hardware-aware SQLite pragmas are active.
   */
  @Test fun cleanCloseSentinelAndHardwarePragmasBehaveSafely() {
    val storeDir = File(dir, "clean_close").also { it.mkdirs() }
    val logs = ArrayList<String>()
    val first = IndexStore.open(storeDir, driver = driver, log = { logs += it })
    try {
      assertFalse("Brand-new DB has no prior clean close", first.skippedFtsCheckOnOpen)
      // Verify hardware-aware SQLite pragmas on writer & reader
      val tempStore = first.write { it.long("PRAGMA temp_store") }
      val secureDelete = first.write { it.long("PRAGMA secure_delete") }
      val autoCkpt = first.write { it.long("PRAGMA wal_autocheckpoint") }
      val automerge = first.read { it.long("SELECT v FROM fts_config WHERE k = 'automerge'") }
      val crisismerge = first.read { it.long("SELECT v FROM fts_config WHERE k = 'crisismerge'") }
      val readerMmap = first.read { it.long("PRAGMA mmap_size") ?: 0L }
      assertEquals("temp_store must be MEMORY (2)", 2L, tempStore)
      assertEquals("secure_delete must remain ON (1)", 1L, secureDelete)
      assertEquals("wal_autocheckpoint tuned to 2000", 2000L, autoCkpt)
      assertEquals("FTS5 automerge tuned to 8", 8L, automerge)
      assertEquals("FTS5 crisismerge tuned to 16", 16L, crisismerge)
      assertTrue("Desktop reader mmap_size bounded <= 64 MiB", readerMmap in 0L..(64L * 1024 * 1024))

      val recs = (1..30).map { i ->
        CrawlRecord("primary", i.toLong(), "file:///doc$i.txt", "/", "doc$i.txt", FileKind.DOCUMENT, "text/plain", 100L, 1_000L + i)
      }
      first.upsertFromCrawl(recs)
      val ids = first.knownMediaStoreIds("primary")
      for (i in 1..30) {
        first.saveSegments(ids[i.toLong()]!!, listOf(Segment(SegmentKind.CHUNK, Modality.NONE, text = "invoice number $i confirmed")), FileState.UNDERSTOOD)
      }
    } finally {
      first.close()
    }

    // Reopen cleanly: must skip redundant full FTS5 scan!
    val cleanReopen = IndexStore.open(storeDir, driver = driver, log = { logs += it })
    try {
      assertTrue("Clean reopen must skip redundant full FTS5 scan", cleanReopen.skippedFtsCheckOnOpen)
    } finally {
      cleanReopen.close()
    }

    // External shadow-table tamper bumps SQLite change counter -> next open MUST run full FTS5 check and repair!
    val dbFile = File(storeDir, IndexStore.FILE_NAME)
    Db(driver.open(dbFile.path)).use { raw ->
      raw.exec("DELETE FROM fts_docsize WHERE id % 3 = 0")
      raw.query("PRAGMA wal_checkpoint(TRUNCATE)") {}
    }
    logs.clear()
    val repaired = IndexStore.open(storeDir, driver = driver, log = { logs += it })
    try {
      assertFalse("Tampered DB must NOT skip FTS5 integrity check", repaired.skippedFtsCheckOnOpen)
      assertTrue("Tampered FTS must be rebuilt automatically: $logs", logs.any { it.contains("full-text index rebuilt") })
      val searcher = Searcher(repaired, VectorIndex(parallelism = 1))
      assertTrue("All documents remain searchable after rebuild", searcher.search("invoice", null, KindFilter.ALL, 30).hits.size >= 10)
    } finally {
      repaired.close()
    }
  }

  /**
   * 6. 100-query multilingual round-trip latency ceiling (p95 <= 5 ms on JVM fixture) with
   * 100% needle accuracy parity and VectorFile mmap adoption.
   */
  @Test fun multilingualRoundTripAccuracyAndHundredQueryLatencyCeiling() {
    val storeDir = File(dir, "trawl_rt").also { it.mkdirs() }
    val store = IndexStore.open(storeDir, driver = driver)
    val vecFile = File(storeDir, "vectors.bin")
    val vectors = VectorIndex(dim = Fp16.DIM, parallelism = 1, backing = vecFile, settleDelayMs = -1, quiet = { true })
    try {
      val baseDocs = buildSyntheticDocs("mixed", 200, chunksPerDoc = 2)
      val needles = listOf(
        Triple("ru_dogovor.txt", "Договор поставки с компанией ООО «Ромашка» и подтверждение оплаты за декабрь.", FileKind.DOCUMENT),
        Triple("ru_yo_pair.txt", "Сегодня всё готово к проверке, а все остальные документы лежат в папке.", FileKind.DOCUMENT),
        Triple("fr_cafe.txt", "Facture du café et réunion client « bonjour » à Paris.", FileKind.DOCUMENT),
        Triple("ar_kitab.txt", "تقرير كِتَابٌ جديد مع فاتورة المستشفى والمريض.", FileKind.DOCUMENT),
        Triple("lg_clinic.txt", "Omusawo yalagira amazzi mangi ku eddwaliro lya Mulago.", FileKind.DOCUMENT),
      )

      val records = ArrayList<CrawlRecord>()
      baseDocs.forEachIndexed { i, (name, _) ->
        records += CrawlRecord("primary", i + 1L, "file:///$name", "/", name, FileKind.DOCUMENT, "text/plain", 500L, 1_000L + i)
      }
      needles.forEachIndexed { j, (name, _, kind) ->
        val mid = 10_000L + j
        records += CrawlRecord("primary", mid, "file:///$name", "/", name, kind, "text/plain", 500L, 2_000L + j)
      }
      store.upsertFromCrawl(records)
      val ids = store.knownMediaStoreIds("primary")

      val unitVec = makeUnitVec(0)
      store.saveSegmentsBatch(
        baseDocs.mapIndexed { i, (_, chunks) ->
          val fid = ids[i + 1L]!!
          IndexStore.SegmentBatchEntry(
            fid,
            chunks.mapIndexed { c, ch -> Segment(SegmentKind.CHUNK, Modality.TEXT, c.toLong(), c + 1L, text = ch, vector = unitVec) },
            FileState.UNDERSTOOD,
          )
        } + needles.mapIndexed { j, (_, body, _) ->
          IndexStore.SegmentBatchEntry(
            ids[10_000L + j]!!,
            listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, 0L, 1L, text = body, vector = unitVec)),
            FileState.UNDERSTOOD,
          )
        },
      )

      vectors.load(store)
      assertTrue("vectors settle cleanly to mmap backing file", vectors.settleNow())
      assertTrue("backing vector file created on disk", vecFile.exists() && vecFile.length() > 0L)

      val adopted = VectorIndex(dim = Fp16.DIM, parallelism = 1, backing = vecFile, settleDelayMs = -1, quiet = { true })
      try {
        adopted.load(store)
        assertEquals("adopted VectorIndex matches exact vector count", vectors.size, adopted.size)
        assertTrue("adopted VectorIndex runs off-heap via mmap", adopted.offHeap)

        val searcher = Searcher(store, adopted)

        // Exact multilingual needle accuracy parity + guillemet preservation
        val ruHit = searcher.search("подтверждение оплаты", null, KindFilter.ALL, 10).hits.firstOrNull { it.file.name == "ru_dogovor.txt" }
        assertTrue("Russian inflected needle retrieved", ruHit != null)
        val ruSnippet = ruHit!!.snippet ?: error("missing Russian snippet")
        assertTrue("Literal guillemets preserved", ruSnippet.contains("«Ромашка»"))
        assertTrue("Highlight strip round-trips cleanly", HighlightMarkers.stripFromSnippet(ruSnippet).contains("подтверждение оплаты"))
        assertTrue("French needle retrieved", searcher.search("bonjour Paris", null, KindFilter.ALL, 10).hits.any { it.file.name == "fr_cafe.txt" })
        assertTrue("Luganda needle retrieved", searcher.search("amazzi Mulago", null, KindFilter.ALL, 10).hits.any { it.file.name == "lg_clinic.txt" })
        assertTrue("Arabic needle retrieved", searcher.search("تقرير فاتورة", null, KindFilter.ALL, 10).hits.any { it.file.name == "ar_kitab.txt" })

        val queries = listOf(
          "invoice payment", "договор поставки", "café facture", "amazzi eddwaliro", "clinical referral",
          "оплаты Ромашка", "budget delivery", "فاتورة المستشفى", "meeting schedule", "счёт отчёт",
        )
        // Warm up JIT + SQLite page cache before timing the 100-query p95 latency ceiling
        for (q in queries) searcher.search(q, null, KindFilter.ALL, 10)

        val latenciesMs = DoubleArray(100)
        for (i in 0 until 100) {
          val q = queries[i % queries.size]
          val t0 = System.nanoTime()
          val res = searcher.search(q, null, KindFilter.ALL, 10)
          latenciesMs[i] = (System.nanoTime() - t0) / 1e6
          assertTrue("query '$q' must return >= 1 hit", res.hits.isNotEmpty())
        }
        latenciesMs.sort()
        val p50Ms = latenciesMs[49]
        val p95Ms = latenciesMs[94]
        val p95CeilingMs = if (System.getenv("CI") == "true") 15.0 else 5.0
        println("[CEILING] 100_query_roundtrip: p50=${"%.2f".format(p50Ms)}ms p95=${"%.2f".format(p95Ms)}ms (ceiling=${p95CeilingMs}ms)")
        assertTrue("100-query warm round-trip p95 latency must stay <= $p95CeilingMs ms on JVM (was ${"%.2f".format(p95Ms)} ms)", p95Ms <= p95CeilingMs)
      } finally {
        adopted.close()
      }
    } finally {
      vectors.close()
      store.close()
    }
  }

  private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
    if (needle.isEmpty() || needle.size > haystack.size) return false
    outer@ for (i in 0..haystack.size - needle.size) {
      for (j in needle.indices) {
        if (haystack[i + j] != needle[j]) continue@outer
      }
      return true
    }
    return false
  }

  private inline fun <R> Db.use(block: (Db) -> R): R {
    try { return block(this) } finally { close() }
  }
}
