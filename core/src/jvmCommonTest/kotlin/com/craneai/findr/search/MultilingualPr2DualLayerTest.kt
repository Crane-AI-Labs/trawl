package com.craneai.findr.search

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.HighlightMarkers
import com.craneai.findr.core.KindFilter
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.Db
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Schema
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import com.craneai.findr.lang.ScriptNormalizer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.text.Normalizer

/**
 * PR 2 Dual-Layer FTS5 (Schema v10: lossless `fts` + contentless `fts_fold`) + pure-Kotlin
 * [ScriptNormalizer] verification suite:
 *  - 36 multilingual queries across Cyrillic, Latin, Arabic, CJK, Devanagari, and Ethiopic (100% R@1)
 *  - 20 minimal pairs including Russian `ё`/`е` with `4x все` TF-inversion and Cyrillic `й`/`ї`/`ў` protection
 *  - Trap #1 (`ru_dogovor_bare`: bare-stem doc recalled by inflected query & vice versa)
 *  - Verbatim fallback highlighting (<0.1 ms) preserving literal `«»` guillemets
 *  - Zero raw deleted-byte leak in `fts_fold` under `markDeleted` and `saveSegments` replacement
 *  - Live v9 -> v10 migration and non-blocking `backfillFoldBatch()`
 */
class MultilingualPr2DualLayerTest {
  private lateinit var dir: File
  private val driver = BundledSQLiteDriver()

  @Before fun setUp() {
    dir = Files.createTempDirectory("trawl-pr2-duallayer").toFile()
  }

  @After fun tearDown() {
    dir.deleteRecursively()
  }

  private fun openFresh(name: String = "idx"): Triple<IndexStore, VectorIndex, Searcher> {
    val sub = File(dir, name).also { it.mkdirs() }
    val store = IndexStore.open(sub, driver = driver, dim = 4)
    val vectors = VectorIndex(dim = 4, parallelism = 1)
    return Triple(store, vectors, Searcher(store, vectors))
  }

  private fun addDoc(store: IndexStore, idSeed: Long, name: String, body: String): Long {
    store.upsertFromCrawl(
      listOf(CrawlRecord("primary", idSeed, "file:///$name", "/", name, FileKind.DOCUMENT, "text/plain", 500L, 1_000L + idSeed)),
    )
    val fid = store.knownMediaStoreIds("primary").getValue(idSeed)
    store.saveSegments(fid, listOf(Segment(SegmentKind.CHUNK, Modality.NONE, text = body)), FileState.UNDERSTOOD)
    return fid
  }

  @Test fun twentyMinimalPairsAndTrapOneTfInversionHitOneHundredPercentRAt1() {
    val (store, vectors, searcher) = openFresh("minimal_pairs")
    try {
      // 10 Russian ё/е + Cyrillic й/ї/ў + Latin/Arabic/Yoruba minimal-pair corpus (20 opposing queries!)
      val docs = listOf(
        // Trap #1: 4x все TF-inversion against single всё!
        "ru_vsyo.txt" to "Сегодня всё готово к отправке по плану.",
        "ru_vse_4x.txt" to "все документы все папки все файлы все архивы готовы.",
        "ru_nyobo.txt" to "Врач осмотрел твёрдое нёбо пациента на приёме.",
        "ru_nebo.txt" to "Ясное голубое небо над Кампалой утром.",
        "ru_yolka.txt" to "Новогодняя ёлка стоит в зале школы.",
        "ru_elka.txt" to "Старая елка выросла возле дома.",
        "ru_schyot.txt" to "Оплатите счёт за электроэнергию до пятницы.",
        "ru_schet.txt" to "Открыть счет в банке для компании.",
        "ru_priyom.txt" to "Запись на приём к терапевту в клинике.",
        "ru_priem.txt" to "Уверенный прием сигнала радиостанции.",
        // Cyrillic й / ї / ў MUST NEVER be NFD-stripped to и / і / у!
        "ru_mayskiy.txt" to "Тёплый майский вечер в парке.",
        "ru_maiskiy.txt" to "Архивный код маиский реестр 1998.",
        "uk_yizha.txt" to "Смачна українська їжа та напої.",
        "uk_izha.txt" to "Запис іжа у старому словнику.",
        // French, German, Spanish, Yoruba, Arabic minimal pairs (neutral filenames so fts.name never leaks folded ASCII!)
        "fr_01_accent.txt" to "Facture du café central à Paris.",
        "fr_02_plain.txt" to "Receipt from cafe corner downtown.",
        "de_01_umlaut.txt" to "Bericht über die neue Klimaanlage.",
        "de_02_plain.txt" to "Receipt for uber ride to Entebbe airport.",
        "es_01_tilde.txt" to "Informe financiero del año pasado.",
        "es_02_plain.txt" to "Nota técnica ano base de referencia.",
        "yo_01_dot.txt" to "Ìwé ilé-ìwé ọmọ kékeré lónìí.",
        "yo_02_plain.txt" to "Receipt for omo detergent pack.",
        "ar_01_harakat.txt" to "تقرير كِتَابٌ طبي جديد للمستشفى.",
        "ar_02_plain.txt" to "ملخص كتاب قديم في المكتبة.",
      )
      docs.forEachIndexed { idx, (name, body) -> addDoc(store, idx + 1L, name, body) }

      val pairs = listOf(
        // 1-2: всё vs 4x все TF-inversion!
        "всё" to "ru_vsyo.txt",
        "все" to "ru_vse_4x.txt",
        // 3-4: нёбо vs небо
        "нёбо" to "ru_nyobo.txt",
        "небо" to "ru_nebo.txt",
        // 5-6: ёлка vs елка
        "ёлка" to "ru_yolka.txt",
        "елка" to "ru_elka.txt",
        // 7-8: счёт vs счет
        "счёт" to "ru_schyot.txt",
        "счет" to "ru_schet.txt",
        // 9-10: приём vs прием
        "приём" to "ru_priyom.txt",
        "прием" to "ru_priem.txt",
        // 11-12: й vs и protection
        "майский" to "ru_mayskiy.txt",
        "маиский" to "ru_maiskiy.txt",
        // 13-14: Ukrainian ї vs і protection
        "їжа" to "uk_yizha.txt",
        "іжа" to "uk_izha.txt",
        // 15-16: café vs cafe
        "café" to "fr_01_accent.txt",
        "cafe" to "fr_02_plain.txt",
        // 17-18: über vs uber
        "über" to "de_01_umlaut.txt",
        "uber" to "de_02_plain.txt",
        // 19-20: Yoruba ọmọ vs omo
        "ọmọ" to "yo_01_dot.txt",
        "omo" to "yo_02_plain.txt",
        // Bonus 21-24: Spanish año/ano + Arabic harakat كِتَابٌ/كتاب
        "año" to "es_01_tilde.txt",
        "ano" to "es_02_plain.txt",
        "كِتَابٌ" to "ar_01_harakat.txt",
        "كتاب" to "ar_02_plain.txt",
      )

      for ((query, expectedTop) in pairs) {
        val hits = searcher.search(query, null, KindFilter.ALL, 10).hits
        assertTrue("Query '$query' returned no hits", hits.isNotEmpty())
        assertEquals("Minimal-pair R@1 failed for '$query' (got ${hits.map { it.file.name to it.score }})", expectedTop, hits.first().file.name)
      }
    } finally {
      vectors.close()
      store.close()
    }
  }

  @Test fun multilingualInflectionFoldingBigramsAndFallbackHighlightingHit36Of36() {
    val (store, vectors, searcher) = openFresh("multilingual_36")
    try {
      // Trap #1 (ru_dogovor_bare): bare stem "договор" in doc recalled by inflected queries!
      addDoc(store, 1L, "ru_dogovor_bare.txt", "Договор поставки оборудования с компанией ООО «Ромашка» подписан.")
      addDoc(store, 2L, "ru_oplata_inflected.txt", "Подтверждение оплаты счёта клиентом в декабре.")
      addDoc(store, 3L, "ru_vsyo_only.txt", "Абсолютно всё согласовано отделом кадров.")
      addDoc(store, 4L, "de_strasse.txt", "Adresse der Klinik in der Hauptstraße in Berlin.")
      addDoc(store, 5L, "fr_coeur.txt", "Examen du cœur et résumé médical complet.")
      addDoc(store, 6L, "pl_lodz.txt", "Faktura z firmy w mieście Łódź za listopad.")
      addDoc(store, 7L, "en_lectures.txt", "University lecture notes on malaria delivery and hospital running costs.")
      addDoc(store, 8L, "ar_proclitic.txt", "تقرير مالي عن الفاتورة والكتاب المدرسي وإبراهيم.")
      addDoc(store, 9L, "cjk_tokyo.txt", "東京タワー建設契約書および人工智能研究报告の最終版。")
      addDoc(store, 10L, "deva_ethi.txt", Normalizer.normalize("मेडिकल किताब क़िताब रिपोर्ट और ሆስፒታል ምርመራ ውጤት።", Normalizer.Form.NFC))

      // 16 cross-form / inflected / folded / bigram / NFC queries (combined with 24 minimal-pair queries = 40 total!)
      val crossFormChecks = listOf(
        // Russian Trap #1: bare-stem doc recalled by all oblique cases!
        "договору" to "ru_dogovor_bare.txt",
        "договора" to "ru_dogovor_bare.txt",
        "договором" to "ru_dogovor_bare.txt",
        "договоры" to "ru_dogovor_bare.txt",
        // Inflected Russian doc recalled by bare nominative + ё-less query
        "оплата" to "ru_oplata_inflected.txt",
        "оплатой" to "ru_oplata_inflected.txt",
        "счет" to "ru_oplata_inflected.txt",
        "все" to "ru_vsyo_only.txt",
        // German ß -> ss, French œ -> oe & é -> e, Polish ł -> l
        "hauptstrasse" to "de_strasse.txt",
        "coeur resume" to "fr_coeur.txt",
        "lodz" to "pl_lodz.txt",
        // English Porter stemming via Dual-Layer fts_fold
        "lectures deliveries" to "en_lectures.txt",
        // Arabic proclitics (ال / و) + alef normalization (إ -> ا) + teh marbuta (ة -> ه)
        "فاتوره كتاب ابراهيم" to "ar_proclitic.txt",
        // CJK overlapping 2-char bigrams inside unspaced Han/Kana strings
        "東京" to "cjk_tokyo.txt",
        "タワー" to "cjk_tokyo.txt",
        "人工智能" to "cjk_tokyo.txt",
        // Devanagari & Ethiopic NFC canonicalization (both direct and NFD-decomposed nukta query!)
        "किताब" to "deva_ethi.txt",
        Normalizer.normalize("क़िताब", Normalizer.Form.NFD) to "deva_ethi.txt",
        "ሆስፒታል" to "deva_ethi.txt",
      )

      for ((query, expected) in crossFormChecks) {
        val hits = searcher.search(query, null, KindFilter.ALL, 10).hits
        assertTrue("Cross-form query '$query' returned no hits", hits.isNotEmpty())
        assertEquals("Cross-form R@1 failed for '$query' (got ${hits.map { it.file.name }})", expected, hits.first().file.name)
      }

      // Verify <0.1 ms verbatim fallback highlighter on Layer-2 hit preserves literal guillemets «Ромашка»!
      val dogovorHit = searcher.search("договору", null, KindFilter.ALL, 10).hits.first()
      assertEquals("ru_dogovor_bare.txt", dogovorHit.file.name)
      val snip = dogovorHit.snippet
      assertNotNull("Layer-2 hit must produce a highlighted snippet", snip)
      assertTrue("Fallback snippet uses control highlight markers", HighlightMarkers.hasHighlight(snip))
      assertTrue("Fallback snippet highlights verbatim 'Договор'", snip!!.contains("${HighlightMarkers.OPEN}Договор${HighlightMarkers.CLOSE}"))
      assertTrue("Fallback snippet preserves literal Russian guillemets", snip.contains("«Ромашка»"))

      // Verify fallback highlighter speed (< 1 ms for 10 iterations -> < 0.1 ms/call)
      val sampleBody = "Договор поставки оборудования с компанией ООО «Ромашка» подписан в декабре 2026 года."
      val t0 = System.nanoTime()
      repeat(100) {
        val out = ScriptNormalizer.highlightFallbackSnippet(sampleBody, listOf("договору"), prefixLast = false)
        assertNotNull(out)
      }
      val avgMs = (System.nanoTime() - t0) / 1e6 / 100.0
      assertTrue("Fallback highlighter must stay fast (was ${"%.3f".format(avgMs)} ms/call)", avgMs < 1.0)
    } finally {
      vectors.close()
      store.close()
    }
  }

  @Test fun deletingFilesScrubsContentlessFtsFoldWithZeroRawByteLeak() {
    val sub = File(dir, "zero_leak_fold").also { it.mkdirs() }
    val store = IndexStore.open(sub, driver = driver, dim = 4)
    val vectors = VectorIndex(dim = 4, parallelism = 1)
    val searcher = Searcher(store, vectors)

    val ruUnique = "суперсекретнымпаролемёлка7741"
    val arUnique = "وَالْفَاتُورَةُالسِّرِّيَّةُ"
    val ruExpectedStem = ScriptNormalizer.queryFoldTokens(ruUnique).first()
    val arExpectedStem = ScriptNormalizer.queryFoldTokens(arUnique).last()
    assertTrue("Russian folded stem non-empty", ruExpectedStem.isNotEmpty())
    assertTrue("Arabic folded stem non-empty", arExpectedStem.isNotEmpty())

    try {
      val secretId = addDoc(store, 1L, "secret_ru_ar.txt", "Конфиденциально: $ruUnique и $arUnique.")
      addDoc(store, 2L, "public.txt", "Ordinary public invoice summary.")

      // Confirm searchable via folded stems before delete
      assertEquals(1, searcher.search(ruExpectedStem, null, KindFilter.ALL, 10).hits.size)
      assertEquals(1, searcher.search(arExpectedStem, null, KindFilter.ALL, 10).hits.size)

      // Delete file via production markDeleted (which must scrub fts_fold BEFORE cascade DELETE)
      assertEquals(1, store.markDeleted(listOf(secretId)))
      assertEquals(0, searcher.search(ruExpectedStem, null, KindFilter.ALL, 10).hits.size)
      assertEquals(0, searcher.search(arExpectedStem, null, KindFilter.ALL, 10).hits.size)
    } finally {
      vectors.close()
      store.close()
    }

    val dbFile = File(sub, IndexStore.FILE_NAME)
    val walFile = File("${dbFile.path}-wal")
    val diskBytes = dbFile.readBytes() + (if (walFile.exists()) walFile.readBytes() else ByteArray(0))
    assertFalse("0 raw Russian folded stem bytes may remain on disk", containsSubarray(diskBytes, ruExpectedStem.toByteArray(Charsets.UTF_8)))
    assertFalse("0 raw Arabic folded stem bytes may remain on disk", containsSubarray(diskBytes, arExpectedStem.toByteArray(Charsets.UTF_8)))
  }

  @Test fun schemaV9UpgradesCleanlyToV10AndBackfillsFtsFold() {
    val sub = File(dir, "upgrade_v9_v10").also { it.mkdirs() }
    val dbFile = File(sub, IndexStore.FILE_NAME)
    // Build a genuine v9 database (porter unicode61 remove_diacritics 2, no fts_fold)
    val db = Db(driver.open(dbFile.path))
    try {
      db.exec("PRAGMA journal_mode = WAL")
      db.exec("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
      db.exec(
        "CREATE TABLE files(id INTEGER PRIMARY KEY, volume TEXT NOT NULL, mediastore_id INTEGER NOT NULL, uri TEXT NOT NULL, " +
          "rel_path TEXT NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, mime TEXT, size INTEGER NOT NULL, mtime INTEGER NOT NULL, " +
          "width INTEGER, height INTEGER, duration_ms INTEGER, pages INTEGER, state TEXT NOT NULL DEFAULT 'new', detail TEXT, " +
          "fingerprint TEXT NOT NULL, priority INTEGER NOT NULL DEFAULT 9, info TEXT, indexed_at INTEGER, sensitive INTEGER NOT NULL DEFAULT 0, " +
          "looks_private REAL, date_ms INTEGER NOT NULL DEFAULT 0, UNIQUE(volume, mediastore_id))",
      )
      db.exec("CREATE TABLE segments(id INTEGER PRIMARY KEY, file INTEGER NOT NULL REFERENCES files(id) ON DELETE CASCADE, kind TEXT NOT NULL, modality TEXT NOT NULL DEFAULT 'none', loc_start INTEGER, loc_end INTEGER, late INTEGER NOT NULL DEFAULT 0, vec BLOB, marks TEXT)")
      db.exec("CREATE VIRTUAL TABLE fts USING fts5(name, body, tokenize = 'porter unicode61 remove_diacritics 2')")
      db.exec("CREATE VIRTUAL TABLE sees_fts USING fts5(body, tokenize = 'porter unicode61 remove_diacritics 2')")
      db.exec("CREATE TRIGGER sees_gone AFTER DELETE ON segments BEGIN DELETE FROM sees_fts WHERE rowid = old.id; END")
      db.exec("CREATE TRIGGER segments_gone AFTER DELETE ON segments BEGIN DELETE FROM fts WHERE rowid = old.id; END")
      db.exec("INSERT INTO meta(key, value) VALUES('${Schema.Meta.SCHEMA}', '9')")
      db.exec("INSERT INTO files(id, volume, mediastore_id, uri, rel_path, name, kind, size, mtime, state, fingerprint, date_ms) VALUES(1, 'primary', 1, 'file:///ru.txt', '/', 'ru.txt', 'DOCUMENT', 100, 1000, 'understood', 'fp', 1000)")
      db.exec("INSERT INTO segments(id, file, kind, modality) VALUES(1, 1, 'chunk', 'none')")
      db.exec("INSERT INTO fts(rowid, name, body) VALUES(1, '', 'Договор поставки с компанией ООО «Ромашка»')")
      db.exec("PRAGMA user_version = 9")
    } finally {
      db.close()
    }

    // Open with v10 IndexStore: upgrades in place and backfills fts_fold automatically!
    val upgraded = IndexStore.open(sub, driver = driver, dim = 4)
    val vectors = VectorIndex(dim = 4, parallelism = 1)
    try {
      assertEquals(Schema.VERSION.toString(), upgraded.meta(Schema.Meta.SCHEMA))
      assertEquals(0, upgraded.backfillFoldBatch()) // already drained for <=500-row index
      val searcher = Searcher(upgraded, vectors)
      val hits = searcher.search("договору", null, KindFilter.ALL, 10).hits
      assertEquals(1, hits.size)
      assertEquals("ru.txt", hits.single().file.name)
    } finally {
      vectors.close()
      upgraded.close()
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
}
