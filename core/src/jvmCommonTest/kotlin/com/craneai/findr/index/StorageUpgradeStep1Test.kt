package com.craneai.findr.index

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexOpenProblem
import com.craneai.findr.core.KindFilter
import com.craneai.findr.search.Fp16Sidecar
import com.craneai.findr.search.Searcher
import com.craneai.findr.search.VectorFormat
import com.craneai.findr.search.VectorIndex
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * End-to-end verification for Core Storage Upgrade Step 1:
 *  (a) `IndexRecovery.TooNew` NEVER wipes a newer database (bytes untouched, typed `IndexOpenProblem.TOO_NEW`).
 *  (b) Lossless `zstd -3` with static (`dict_id = 1`) + on-device personal 64 KB dictionary (`dict_id = 2+`),
 *      100% byte-exact UTF-8 round-trip, >= 2.2x ratio on realistic < 512 B chunks, p99 decompress < 250 us,
 *      immutable old dictionaries until unreferenced, dual-read & opt-in contentless FTS5 migration.
 *  (c) Flat packed CRC32-checked `vectors_fp16.bin` sidecar with 100.0% identical Top-10 search parity vs SQLite
 *      `segments.vec`, 1-bit flip CRC32 detection, plus opt-in Compact Index (SQ8-only) mode with targeted
 *      per-chunk `vectors.bin` CRC32 corruption detection -> requeue of ONLY affected files.
 *  (d) Seamless `v7 -> v8` upgrade and dual-read downgrade safety (default Step 1 writes stay v7-compatible).
 */
class StorageUpgradeStep1Test {
  private lateinit var dir: File

  @Before fun setUp() {
    dir = Files.createTempDirectory("trawl-step1-storage").toFile()
  }

  @After fun tearDown() {
    dir.deleteRecursively()
  }

  private fun unitVec(dim: Int, rng: Random): FloatArray {
    val v = FloatArray(dim) { (rng.nextDouble() * 2.0 - 1.0).toFloat() }
    var sum = 0.0
    for (x in v) sum += x.toDouble() * x
    val inv = (1.0 / sqrt(sum)).toFloat()
    for (i in v.indices) v[i] *= inv
    return v
  }

  private fun realisticChunks(count: Int): List<String> {
    val vendors = listOf("Carrefour Acacia Mall", "Crane AI Labs", "Kampala Solar Ltd", "URA Tax Portal", "Nairobi Logistics", "Makerere Clinic")
    val topics = listOf("Quarterly Storage Audit", "PAYE Filing Confirmation", "Receipt & VAT Summary", "Voice Memo Transcript", "Field Survey Notes", "Release Sign-off Checklist")
    val notes = listOf(
      "All receipts and PDF invoices stay strictly offline on this device with zero telemetry.",
      "Risiti ya malipo imethibitishwa kwa M-Pesa na benki; tafadhali hifadhi nakala hii.",
      "Ebbaluwa y'obukakafu ekakasiddwa mu Kampala Uganda; tewali kiva ku kompyuta yo.",
      "Verified CRC32 checksums, schema migration path, and downgrade safety without silent wipes.",
      "Summary of monthly operating expenses, electricity bill, rent transfer, and hardware budget.",
      "Meeting follow-up: confirm backup schedule, archive old contracts, and review Q4 roadmap.",
    )
    return List(count) { i ->
      val vendor = vendors[i % vendors.size]
      val topic = topics[(i / 3) % topics.size]
      val note = notes[(i / 7) % notes.size]
      val ref = "REF-2026-${(10000 + i * 17) % 99999}"
      val amt = "${(25 + (i * 13) % 950)},${(100 + (i * 7) % 899)}"
      "Document #$i | $topic | $vendor | Date: 2026-${((i % 12) + 1).toString().padStart(2, '0')}-${((i % 28) + 1).toString().padStart(2, '0')} | Ref: $ref | Amount: UGX $amt | $note"
    }
  }

  // ---- (a) TooNew downgrade safety -----------------------------------------------------------------------------

  @Test fun tooNewNeverDeletesDatabaseAndClassifiesToTooNew() {
    val sub = File(dir, "toonew")
    val store = IndexStore.open(sub, log = {})
    val records = (1L..10L).map { i ->
      CrawlRecord("primary", i, "file:///docs/doc_$i.pdf", "Docs/", "doc_$i.pdf", FileKind.PDF, "application/pdf", 1024L * i, 1_700_000_000_000L + i)
    }
    store.upsertFromCrawl(records)
    store.close()

    val dbFile = File(sub, IndexStore.FILE_NAME)
    val rawDb = Db(BundledSQLiteDriver().open(dbFile.path))
    try {
      rawDb.exec("PRAGMA user_version = ${Schema.VERSION + 1}")
    } finally {
      rawDb.close()
    }
    val snapshotBytes = dbFile.readBytes()
    val logs = ArrayList<String>()

    val thrown = try {
      IndexStore.open(sub, log = { logs += it })
      fail("Expected IndexRecovery.TooNew to be thrown")
      throw AssertionError()
    } catch (t: IndexRecovery.TooNew) {
      t
    }

    assertEquals(IndexOpenProblem.TOO_NEW, IndexOpenProblems.classify(thrown))
    assertEquals(IndexOpenProblem.TOO_NEW, IndexOpenProblems.classify(RuntimeException("wrapped", thrown)))
    assertTrue("must log keeping untouched: $logs", logs.any { it.contains("keeping it untouched") })
    assertFalse("must NEVER delete newer DB: $logs", logs.any { it.contains("deleting it") })
    assertArrayEquals("database file bytes must be 100% untouched", snapshotBytes, dbFile.readBytes())
    assertNull("openReadOnly must also refuse newer schema without touching disk", IndexStore.openReadOnly(sub))
    assertArrayEquals("openReadOnly must leave bytes 100% untouched", snapshotBytes, dbFile.readBytes())
  }

  // ---- (b) zstd -3 + static & personal 64 KB dictionary --------------------------------------------------------

  @Test fun zstdPersonalDictionaryRoundTripRatioLatencyAndImmutability() {
    val sub = File(dir, "zstd-dict")
    val store = IndexStore.open(sub, log = {}, storage = StorageConfig(writeCompressedText = true))
    try {
      // Seed 1 file with 2,100 realistic < 512 B chunks using Day-1 static dictionary (dict_id = 1).
      val chunks = realisticChunks(2_100)
      assertTrue("chunks should be realistic < 512 B", chunks.all { it.toByteArray(Charsets.UTF_8).size < 512 })
      store.upsertFromCrawl(
        listOf(CrawlRecord("primary", 1L, "file:///docs/corpus.pdf", "Docs/", "corpus.pdf", FileKind.PDF, "application/pdf", 500_000L, 1_700_000_000_000L)),
      )
      val fileId = store.fileIdsUnderUriPrefixes(listOf("file:///docs/")).single()
      val segs = chunks.mapIndexed { idx, text -> Segment(SegmentKind.CHUNK, Modality.NONE, locStart = idx.toLong(), text = text) }
      val ids = store.saveSegments(fileId, segs, FileState.UNDERSTOOD)

      // Verify dict_id = 1 was seeded automatically and all 2,100 chunks are dual-readable byte-for-byte.
      assertEquals(listOf(1), store.compressionDictIds())
      assertEquals(1, store.activeDictId())
      assertEquals(chunks[0], store.textOf(ids[0]))
      assertEquals(chunks[2099], store.textOf(ids[2099]))

      // Train on-device personal 64 KB dictionary (dict_id = 2) since >= 2,000 chunks exist.
      val trainedId = store.maybeTrainPersonalDict(minChunks = 2_000)
      assertEquals(2, trainedId)
      assertEquals(2, store.activeDictId())
      assertEquals(listOf(1, 2), store.compressionDictIds())

      // Old dict_id = 1 is STILL referenced by the 2,100 chunks, so pruneUnusedDicts() MUST keep it immutable!
      assertEquals("old dict referenced by rows must not be pruned", 0, store.pruneUnusedDicts())
      assertEquals(listOf(1, 2), store.compressionDictIds())

      // Recompress with personal dict_id = 2 and verify exact UTF-8, compression ratio >= 2.2x, and p99 decompress < 250 us.
      val recompressed = store.compressExistingText(recompressAll = true)
      assertEquals(2_100, recompressed)

      // Now zero rows reference dict_id = 1, so pruneUnusedDicts() removes dict_id = 1 cleanly!
      assertEquals(1, store.pruneUnusedDicts())
      assertEquals(listOf(2), store.compressionDictIds())

      // Measure compression ratio + p99 decompress latency directly on all 2,100 stored blobs.
      val storedBlobs = ArrayList<Pair<Long, ByteArray>>(2_100)
      store.read { db ->
        db.query("SELECT segment_id, body_zstd FROM segment_text ORDER BY segment_id") {
          storedBlobs += it.getLong(0) to it.getBlob(1)
        }
      }
      assertEquals(2_100, storedBlobs.size)
      val rawTotalBytes = chunks.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }
      val compressedTotalBytes = storedBlobs.sumOf { it.second.size.toLong() }
      val ratio = rawTotalBytes.toDouble() / compressedTotalBytes.toDouble()

      // Warm up JIT & pooled ThreadLocal ZstdDecompressCtx
      val dictBytes = store.read { db ->
        var b: ByteArray? = null
        db.query("SELECT bytes FROM compression_dicts WHERE dict_id = 2") { b = it.getBlob(0) }
        b!!
      }
      TextCompressor { id -> if (id == 2) dictBytes else null }.use { codec ->
        for (i in 0 until 300) {
          assertEquals(chunks[i], codec.decompress(storedBlobs[i].second))
        }
        val latenciesNs = LongArray(storedBlobs.size)
        for (i in storedBlobs.indices) {
          val t0 = System.nanoTime()
          val decoded = codec.decompress(storedBlobs[i].second)
          val dt = System.nanoTime() - t0
          latenciesNs[i] = dt
          assertEquals("chunk $i must round-trip 100% byte-exact UTF-8", chunks[i], decoded)
        }
        latenciesNs.sort()
        val p50Us = latenciesNs[latenciesNs.size / 2] / 1_000.0
        val p99Us = latenciesNs[(latenciesNs.size * 99) / 100] / 1_000.0
        println("STEP1-ZSTD: chunks=${chunks.size} raw=${rawTotalBytes}B compressed=${compressedTotalBytes}B ratio=${"%.2f".format(ratio)}x p50=${"%.1f".format(p50Us)}us p99=${"%.1f".format(p99Us)}us")
        assertTrue("expected >= 2.2x compression ratio on realistic < 512 B chunks, got ${"%.2f".format(ratio)}x", ratio >= 2.2)
        assertTrue("expected p99 decompress < 250 us, got ${"%.1f".format(p99Us)} us", p99Us < 250.0)
      }

      // Edge-case UTF-8 round-trip: empty, tiny (raw 0x00), plain zstd (0x02), emoji, Arabic, Luganda.
      TextCompressor().use { codec ->
        for (sample in listOf("", "hi", "a".repeat(20), "مرحبا بكم في Trawl 🔍 — ebifaananyi by'omu Kampala! " + "word ".repeat(30))) {
          val withDict = codec.compress(sample, TextCompressor.STATIC_DICT_ID)
          assertEquals(sample, codec.decompress(withDict))
          val plain = codec.compress(sample, dictId = null)
          assertEquals(sample, codec.decompress(plain))
        }
      }

      // Verify opt-in contentless FTS5 migration preserves FTS5 keyword search & dual-read snippets!
      assertTrue(store.migrateToContentlessFts())
      assertEquals("1", store.meta(Schema.Meta.CONTENTLESS_FTS))
      val vectors = VectorIndex(dim = 16, parallelism = 1)
      val searcher = Searcher(store, vectors)
      val res = searcher.search("Carrefour", null, KindFilter.ALL, limit = 5)
      assertEquals(1, res.hits.size)
      assertNotNull("snippet must still render from segment_text under contentless FTS5", res.hits[0].snippet)
      assertTrue(res.hits[0].snippet!!.contains("Carrefour"))
      vectors.close()
    } finally {
      store.close()
    }
  }

  // ---- (c) vectors_fp16.bin CRC32 sidecar + 100.0% Top-10 parity + Compact SQ8 mode ----------------------------

  @Test fun fp16SidecarMatchesSqliteTop10BitForBitAndDetectsBitFlip() {
    val dim = 128
    val sub = File(dir, "fp16-sidecar")
    val rng = Random(42)
    val fileCount = 60

    val store = IndexStore.open(sub, dim = dim, log = {})
    val records = (1L..fileCount.toLong()).map { i ->
      CrawlRecord("primary", i, "file:///photos/img_$i.jpg", "Photos/", "img_$i.jpg", FileKind.IMAGE, "image/jpeg", 10_000L + i, 1_700_000_000_000L + i)
    }
    store.upsertFromCrawl(records)
    val fileIds = store.fileIdsUnderUriPrefixes(listOf("file:///photos/")).sorted()
    val segIds = ArrayList<Long>()
    for ((idx, fid) in fileIds.withIndex()) {
      val vec = unitVec(dim, rng)
      val ids = store.saveSegments(fid, listOf(Segment(SegmentKind.IMAGE, Modality.IMAGE, text = "photo caption $idx", vector = vec)), FileState.UNDERSTOOD)
      segIds += ids[0]
    }

    // 1. Baseline search with SQ8 VectorIndex + exact FP16 Top-100 rescore from SQLite segments.vec.
    val vecFile = File(sub, "vectors.bin")
    val sq8Index1 = VectorIndex(dim = dim, parallelism = 1, backing = vecFile, settleDelayMs = -1, format = VectorFormat.SQ8)
    sq8Index1.load(store)
    sq8Index1.settleNow()
    val queries = List(10) { unitVec(dim, rng) }
    val baselineSearcher = Searcher(store, sq8Index1)
    val baselineTop10 = queries.map { q ->
      baselineSearcher.search("visual query", q, KindFilter.ALL, limit = 10).hits.map { it.file.id to it.score }
    }
    sq8Index1.close()

    // 2. Offload FP16 vectors from SQLite segments.vec -> flat packed CRC32-checked vectors_fp16.bin.
    val offloaded = store.offloadFp16ToSidecar()
    assertEquals(fileCount, offloaded)
    assertTrue(File(sub, Fp16Sidecar.FILE_NAME).isFile)
    val sqliteNonNullVecs = store.read { it.long("SELECT COUNT(*) FROM segments WHERE vec IS NOT NULL") ?: -1L }
    assertEquals("SQLite segments.vec must be NULL after offload", 0L, sqliteNonNullVecs)
    assertEquals(fileCount, store.vectorCount())
    assertTrue(store.hasVectors())
    assertTrue(store.verifyFp16Sidecar()!!.ok)
    store.close()

    // 3. Re-open store (auto-detects vectors_fp16.bin in Step 1 read-ready mode!), rebuild vectors.bin from sidecar, and verify 100.0% Top-10 parity!
    vecFile.delete()
    val reopened = IndexStore.open(sub, dim = dim, log = {})
    assertTrue(reopened.hasFp16Sidecar())
    assertEquals(fileCount, reopened.vectorCount())
    val sq8Index2 = VectorIndex(dim = dim, parallelism = 1, backing = vecFile, settleDelayMs = -1, format = VectorFormat.SQ8)
    sq8Index2.load(reopened)
    assertEquals(fileCount, sq8Index2.size)
    val sidecarSearcher = Searcher(reopened, sq8Index2)
    val sidecarTop10 = queries.map { q ->
      sidecarSearcher.search("visual query", q, KindFilter.ALL, limit = 10).hits.map { it.file.id to it.score }
    }
    for (qi in queries.indices) {
      assertEquals("Top-10 file order for query $qi must be 100.0% identical", baselineTop10[qi].map { it.first }, sidecarTop10[qi].map { it.first })
      for (rank in baselineTop10[qi].indices) {
        assertEquals("Top-10 score[$qi][$rank] must match bit-for-bit", baselineTop10[qi][rank].second, sidecarTop10[qi][rank].second, 1e-12)
      }
    }
    sq8Index2.close()
    reopened.close()

    // 4. Flip a single bit in the first record payload of vectors_fp16.bin -> CRC32 MUST catch it!
    val sidecarFile = File(sub, Fp16Sidecar.FILE_NAME)
    RandomAccessFile(sidecarFile, "rw").use { raf ->
      val targetPos = (Fp16Sidecar.HEADER_BYTES + Fp16Sidecar.RECORD_HEADER_BYTES + 10).toLong()
      raf.seek(targetPos)
      val orig = raf.read()
      raf.seek(targetPos)
      raf.write(orig xor 0x01)
    }
    val afterFlip = IndexStore.open(sub, dim = dim, log = {})
    try {
      val verify = afterFlip.verifyFp16Sidecar()!!
      assertFalse("1-bit flip must fail verifyFp16Sidecar", verify.ok)
      assertEquals(listOf(segIds[0]), verify.corruptSegmentIds)
      var caughtCrc = false
      try {
        afterFlip.vectorsBySegmentIds(listOf(segIds[0]))
      } catch (_: Fp16Sidecar.CorruptRecordException) {
        caughtCrc = true
      }
      assertTrue("vectorsBySegmentIds must throw CorruptRecordException on 1-bit flip", caughtCrc)
    } finally {
      afterFlip.close()
    }
  }

  @Test fun compactVectorsModeRemovesSidecarAndTargetsOnlyCorruptedChunkFiles() {
    val dim = 32
    val rowsPerChunk = 8
    val sub = File(dir, "compact-mode")
    val rng = Random(99)

    // Create a store with FP16 sidecar populated first.
    val initial = IndexStore.open(sub, dim = dim, log = {}, storage = StorageConfig(offloadFp16Sidecar = true))
    val records = (1L..16L).map { i ->
      CrawlRecord("primary", i, "file:///notes/f_$i.txt", "Notes/", "f_$i.txt", FileKind.DOCUMENT, "text/plain", 512L, 1_700_000_000_000L + i)
    }
    initial.upsertFromCrawl(records)
    val fileIds = initial.fileIdsUnderUriPrefixes(listOf("file:///notes/")).sorted()
    for (fid in fileIds) {
      initial.saveSegments(fid, listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "note $fid", vector = unitVec(dim, rng))), FileState.UNDERSTOOD)
    }
    val vecFile = File(sub, "vectors.bin")
    val vecIndex = VectorIndex(dim = dim, parallelism = 1, backing = vecFile, settleDelayMs = -1, rowsPerChunk = rowsPerChunk, format = VectorFormat.SQ8)
    vecIndex.load(initial)
    vecIndex.settleNow()
    assertEquals(16, vecIndex.size)
    assertTrue("sidecar should exist before compact mode", File(sub, Fp16Sidecar.FILE_NAME).isFile)
    initial.close()

    // Reopen in opt-in Compact Index (SQ8-only) mode -> vectors_fp16.bin is removed cleanly!
    val compact = IndexStore.open(sub, dim = dim, log = {}, storage = StorageConfig(compactVectors = true))
    try {
      assertFalse("compact mode must remove vectors_fp16.bin", File(sub, Fp16Sidecar.FILE_NAME).isFile)
      assertFalse(compact.hasFp16Sidecar())
      assertEquals("healthy vectors.bin has 0 corrupted files", emptySet<Long>(), vecIndex.corruptedFileIds())

      // Flip 1 byte inside chunk 1 (rows 8..15) of vectors.bin!
      val chunk1Offset = com.craneai.findr.search.VectorFile.HEADER +
        com.craneai.findr.search.VectorFile.chunkBytesFor(dim, rowsPerChunk, 0, VectorFormat.SQ8) +
        (rowsPerChunk * com.craneai.findr.search.VectorFile.META_ROW) + 16
      RandomAccessFile(vecFile, "rw").use { raf ->
        raf.seek(chunk1Offset)
        val b = raf.read()
        raf.seek(chunk1Offset)
        raf.write(b xor 0xFF)
      }

      val affected = vecIndex.corruptedFileIds()
      assertEquals("must pinpoint ONLY the 8 files in corrupted chunk 1", 8, affected.size)
      val chunk0Files = fileIds.take(8).toSet()
      val chunk1Files = fileIds.drop(8).toSet()
      assertEquals(chunk1Files, affected)
      assertTrue("healthy chunk 0 files must not be flagged", affected.intersect(chunk0Files).isEmpty())

      // Targeted re-embed requeues ONLY the 8 affected files; the 8 healthy files stay UNDERSTOOD!
      val requeued = compact.requeueFilesForReembed(affected)
      assertEquals(8, requeued)
      for (fid in chunk0Files) assertEquals(FileState.UNDERSTOOD, compact.stateOf(fid)!!.first)
      for (fid in chunk1Files) assertEquals(FileState.SEARCHABLE, compact.stateOf(fid)!!.first)
    } finally {
      vecIndex.close()
      compact.close()
    }
  }

  @Test fun liveCompactVectorsToggleSafelyClosesSidecarAndRequeuesOnDisable() {
    val dim = 32
    val sub = File(dir, "live-compact-toggle")
    val rng = Random(123)
    val store = IndexStore.open(sub, dim = dim, log = {}, storage = StorageConfig(offloadFp16Sidecar = true))
    val vecIndex = VectorIndex(dim = dim, parallelism = 1, format = VectorFormat.SQ8)
    try {
      val records = (1L..6L).map { i ->
        CrawlRecord("primary", i, "file:///docs/f_$i.txt", "Docs/", "f_$i.txt", FileKind.DOCUMENT, "text/plain", 256L, 1_700_000_000_000L + i)
      }
      store.upsertFromCrawl(records)
      val fileIds = store.fileIdsUnderUriPrefixes(listOf("file:///docs/")).sorted()
      val segIds = ArrayList<Long>()
      for (fid in fileIds.take(4)) {
        val v = unitVec(dim, rng)
        val ids = store.saveSegments(fid, listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "doc $fid", vector = v)), FileState.UNDERSTOOD)
        segIds += ids[0]
        vecIndex.add(ids[0], fid, FileKind.DOCUMENT, Modality.TEXT, false, v)
      }
      assertTrue(store.hasFp16Sidecar())
      assertTrue(File(sub, Fp16Sidecar.FILE_NAME).isFile)

      // 1. Toggle Compact ON while store & sidecar are LIVE OPEN: must close & null sidecar BEFORE shred/delete (zero CorruptRecordException!).
      assertEquals(0, store.setCompactVectors(true))
      assertFalse(store.hasFp16Sidecar())
      assertFalse(File(sub, Fp16Sidecar.FILE_NAME).isFile)
      assertTrue(store.storage.compactVectors)
      assertEquals(emptyMap<Long, ByteArray>(), store.vectorsBySegmentIds(segIds))
      val searcher = Searcher(store, vecIndex)
      assertTrue(searcher.search("doc", unitVec(dim, rng), KindFilter.ALL, limit = 4).hits.isNotEmpty())

      // New write while Compact ON omits both SQLite vec and sidecar.
      val newFid = fileIds[4]
      val newVec = unitVec(dim, rng)
      val newIds = store.saveSegments(newFid, listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "compact doc", vector = newVec)), FileState.UNDERSTOOD)
      assertEquals(0L, store.read { it.long("SELECT COUNT(*) FROM segments WHERE id = ? AND vec IS NOT NULL", newIds[0]) })
      assertFalse(File(sub, Fp16Sidecar.FILE_NAME).isFile)

      // 2. Toggle Compact OFF: re-enables FP16 writes AND queues all 5 understood files missing FP16 blobs back to SEARCHABLE!
      val requeued = store.setCompactVectors(false)
      assertEquals(5, requeued)
      assertFalse(store.storage.compactVectors)
      for (fid in fileIds.take(5)) {
        assertEquals(FileState.SEARCHABLE, store.stateOf(fid)!!.first)
      }
      // Subsequent write stores FP16 again cleanly!
      val rebuiltIds = store.saveSegments(fileIds[5], listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "rebuilt", vector = unitVec(dim, rng))), FileState.UNDERSTOOD)
      assertTrue(store.vectorsBySegmentIds(listOf(rebuiltIds[0])).containsKey(rebuiltIds[0]))
    } finally {
      vecIndex.close()
      store.close()
    }
  }

  // ---- (d) Seamless v7 -> v8 upgrade & dual-read downgrade safety ---------------------------------------------

  @Test fun v7UpgradesToV8SeamlesslyAndDefaultWritesStayDowngradeSafe() {
    val sub = File(dir, "v7-upgrade")
    sub.mkdirs()
    val dbFile = File(sub, IndexStore.FILE_NAME)

    // Create a genuine v7 database without compression_dicts or segment_text.
    val db = Db(BundledSQLiteDriver().open(dbFile.path))
    try {
      db.exec("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
      db.exec(
        """
        CREATE TABLE files(
          id INTEGER PRIMARY KEY, volume TEXT NOT NULL, mediastore_id INTEGER NOT NULL, uri TEXT NOT NULL,
          rel_path TEXT NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, mime TEXT, size INTEGER NOT NULL,
          mtime INTEGER NOT NULL, width INTEGER, height INTEGER, duration_ms INTEGER, pages INTEGER,
          state TEXT NOT NULL DEFAULT 'new', detail TEXT, fingerprint TEXT NOT NULL, priority INTEGER NOT NULL DEFAULT 9,
          info TEXT, indexed_at INTEGER, sensitive INTEGER NOT NULL DEFAULT 0, looks_private REAL,
          date_ms INTEGER NOT NULL DEFAULT 0, UNIQUE(volume, mediastore_id)
        )
        """.trimIndent(),
      )
      db.exec("CREATE INDEX files_work ON files(state, priority, mtime DESC)")
      db.exec("CREATE INDEX files_kind_mtime ON files(kind, mtime DESC)")
      db.exec("CREATE INDEX files_date ON files(date_ms DESC)")
      db.exec("CREATE INDEX files_kind_state ON files(kind, state)")
      db.exec(
        """
        CREATE TABLE segments(
          id INTEGER PRIMARY KEY, file INTEGER NOT NULL REFERENCES files(id) ON DELETE CASCADE,
          kind TEXT NOT NULL, modality TEXT NOT NULL DEFAULT 'none', loc_start INTEGER, loc_end INTEGER,
          late INTEGER NOT NULL DEFAULT 0, vec BLOB, marks TEXT
        )
        """.trimIndent(),
      )
      db.exec("CREATE INDEX segments_file ON segments(file)")
      db.exec("CREATE VIRTUAL TABLE fts USING fts5(name, body, tokenize = '${Schema.FTS_TOKENIZER}')")
      db.exec("CREATE TRIGGER segments_gone AFTER DELETE ON segments BEGIN DELETE FROM fts WHERE rowid = old.id; END")
      Schema.VEC_GEN_TRIGGERS.forEach { db.exec(it) }
      db.exec("INSERT INTO meta(key, value) VALUES('${Schema.Meta.SCHEMA}', '7')")
      db.exec("INSERT INTO files(id, volume, mediastore_id, uri, rel_path, name, kind, size, mtime, state, fingerprint, date_ms) VALUES(1, 'primary', 100, 'file:///legacy.pdf', 'Docs/', 'legacy.pdf', 'PDF', 4096, 1700000000000, 'understood', '4096:1700000000000:', 1700000000000)")
      db.exec("INSERT INTO segments(id, file, kind, modality) VALUES(10, 1, 'chunk', 'none')")
      db.exec("INSERT INTO fts(rowid, name, body) VALUES(10, '', 'legacy v7 text body survives upgrade')")
      db.exec("PRAGMA user_version = 7")
    } finally {
      db.close()
    }

    // Read-only open on unmigrated v7 DB must work cleanly without touching segment_text!
    val roV7 = IndexStore.openReadOnly(sub)
    assertNotNull(roV7)
    assertFalse(roV7!!.hasSegmentTextTable)
    assertEquals("legacy v7 text body survives upgrade", roV7.textOf(10L))
    roV7.close()

    // Full open upgrades v7 -> Schema.VERSION seamlessly with default Step 1 config (all new write flags OFF).
    val upgraded = IndexStore.open(sub, dim = 16, log = {})
    try {
      assertEquals(Schema.VERSION, upgraded.read { it.long("PRAGMA user_version") })
      assertEquals(Schema.VERSION.toString(), upgraded.meta(Schema.Meta.SCHEMA))
      assertTrue(upgraded.hasSegmentTextTable)
      assertEquals("legacy v7 text body survives upgrade", upgraded.textOf(10L))

      // New default write keeps v7-compatible storage: fts.body + segments.vec populated, segment_text empty, no sidecar!
      upgraded.upsertFromCrawl(
        listOf(CrawlRecord("primary", 101L, "file:///new.pdf", "Docs/", "new.pdf", FileKind.PDF, "application/pdf", 2048L, 1_700_000_001_000L)),
      )
      val newFileId = upgraded.fileIdsUnderUriPrefixes(listOf("file:///new.pdf")).singleOrNull()
        ?: upgraded.read { it.long("SELECT id FROM files WHERE mediastore_id = 101")!! }
      val newIds = upgraded.saveSegments(
        newFileId,
        listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "default step 1 write stays downgrade safe", vector = unitVec(16, Random(7)))),
        FileState.UNDERSTOOD,
      )
      assertEquals("default step 1 write stays downgrade safe", upgraded.textOf(newIds[0]))
      assertEquals(0L, upgraded.read { it.long("SELECT COUNT(*) FROM segment_text") })
      assertEquals(1L, upgraded.read { it.long("SELECT COUNT(*) FROM segments WHERE id = ? AND vec IS NOT NULL", newIds[0]) })
      assertFalse(File(sub, Fp16Sidecar.FILE_NAME).isFile)
    } finally {
      upgraded.close()
    }
  }
}
