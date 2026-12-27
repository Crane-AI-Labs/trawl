package com.craneai.findr.search

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.HighlightMarkers
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.Locator
import com.craneai.findr.core.TranscriptMarks
import com.craneai.findr.engine.QueryLanguage
import com.craneai.findr.engine.SpeechLanguageGate
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Locale

class MultilingualPr1FoundationTest {
  private lateinit var dir: File
  private lateinit var store: IndexStore
  private lateinit var vectors: VectorIndex
  private lateinit var searcher: Searcher
  private var nextId = 1L

  @Before fun open() {
    dir = kotlin.io.path.createTempDirectory("trawl-i18n-pr1").toFile()
    store = IndexStore.open(dir, log = {})
    vectors = VectorIndex(parallelism = 1)
    searcher = Searcher(store, vectors)
  }

  @After fun close() {
    vectors.close()
    store.close()
    dir.deleteRecursively()
  }

  private fun addFile(name: String, kind: FileKind = FileKind.DOCUMENT): Long {
    val id = nextId++
    store.upsertFromCrawl(
      listOf(CrawlRecord("external_primary", id, "content://media/external/file/$id", "Documents/", name, kind, "text/plain", 100L, 1_000L, dateMillis = 1_000L)),
    )
    return store.knownMediaStoreIds("external_primary").getValue(id)
  }

  @Test fun russianAndFrenchGuillemetsSurviveSnippetAndTranscriptTimestampUnaffected() {
    val ruBody = "Договор поставки с компанией ООО «Ромашка» и подтверждение оплаты за декабрь."
    val frBody = "Il a dit « bonjour » au client avant de signer le contrat final."
    val ruId = addFile("doc-ru.txt")
    val frId = addFile("doc-fr.txt")
    store.saveSegments(ruId, listOf(Segment(SegmentKind.CHUNK, Modality.NONE, text = ruBody)), FileState.UNDERSTOOD)
    store.saveSegments(frId, listOf(Segment(SegmentKind.CHUNK, Modality.NONE, text = frBody)), FileState.UNDERSTOOD)

    val ruHits = searcher.search("оплаты", null, KindFilter.ALL, 10).hits
    assertEquals(1, ruHits.size)
    val ruSnippet = ruHits.single().snippet
    assertNotNull(ruSnippet)
    assertTrue("uses control open marker", ruSnippet!!.contains(HighlightMarkers.OPEN))
    assertTrue("preserves literal Russian guillemets", ruSnippet.contains("«Ромашка»"))
    assertEquals(ruBody, HighlightMarkers.stripFromSnippet(ruSnippet))

    val frHits = searcher.search("contrat", null, KindFilter.ALL, 10).hits
    assertEquals(1, frHits.size)
    val frSnippet = frHits.single().snippet
    assertNotNull(frSnippet)
    assertTrue("preserves literal French guillemets", frSnippet!!.contains("« bonjour »"))

    // Audio transcript containing Russian guillemets BEFORE the matched word must jump to the matched word, not «!
    val audioBody = "Компания ООО «Ромашка» подтвердила доставку груза сегодня вечером"
    val audioId = addFile("meeting-ru.m4a", FileKind.AUDIO)
    val marks = TranscriptMarks.encode(
      listOf(
        TranscriptMarks.Mark(0, 0L, 10_000L),
        TranscriptMarks.Mark(audioBody.indexOf("доставку"), 42_000L, 48_000L),
      ),
    )
    store.saveSegments(
      audioId,
      listOf(Segment(SegmentKind.TRANSCRIPT, Modality.NONE, locStart = 0L, locEnd = 60_000L, text = audioBody, marks = marks)),
      FileState.UNDERSTOOD,
    )
    val audioHit = searcher.search("доставку", null, KindFilter.ALL, 10).hits.single()
    val loc = audioHit.locator as? Locator.Time
    assertNotNull("transcript hit has a time locator", loc)
    assertTrue("timestamp lands on 'доставку' (>= 42s), not early guillemet '«': ${loc!!.startMs}", loc.startMs >= 42_000L)
  }

  @Test fun controlHighlightCharsInUserDocumentAreStrippedOnIngest() {
    val poisoned = "Contract \u0001fake\u0002 payment confirmed"
    val id = addFile("ctrl-chars.txt")
    store.saveSegments(id, listOf(Segment(SegmentKind.CHUNK, Modality.NONE, text = poisoned)), FileState.UNDERSTOOD)
    val hit = searcher.search("payment", null, KindFilter.ALL, 10).hits.single()
    val plain = HighlightMarkers.stripFromSnippet(hit.snippet!!)
    assertFalse("no stray control open marker", plain.contains(HighlightMarkers.OPEN))
    assertFalse("no stray control close marker", plain.contains(HighlightMarkers.CLOSE))
    assertEquals("Contract fake payment confirmed", plain)
  }

  @Test fun nonLatinScriptDetectionAndTinyClipGateBlockMixedCodeSwitchedQueries() {
    assertTrue(QueryLanguage.hasNonLatinScript("договор"))
    assertTrue(QueryLanguage.hasNonLatinScript("договор bank"))
    assertTrue(QueryLanguage.hasNonLatinScript("фото beach"))
    assertTrue(QueryLanguage.hasNonLatinScript("فاتورة receipt"))
    assertTrue(QueryLanguage.hasNonLatinScript("東京 tower"))
    assertFalse(QueryLanguage.hasNonLatinScript("receipt cafe 2026"))

    val gateWithoutDict = SpeechLanguageGate(lazyOf(null))
    assertFalse("Cyrillic + English mixed query must skip English-only TinyCLIP", gateWithoutDict.isEnglishQuery("фото beach"))
    assertFalse("Arabic + English mixed query must skip English-only TinyCLIP", gateWithoutDict.isEnglishQuery("فاتورة receipt"))
    assertTrue("Plain English passes when dictionary is absent", gateWithoutDict.isEnglishQuery("dog on the beach"))
  }

  @Test fun fusionWordsUseRootLocaleAndPreserveCombiningMarks() {
    val prev = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"))
      assertEquals(listOf("invoice", "id"), Fusion.words("INVOICE ID"))
    } finally {
      Locale.setDefault(prev)
    }
    val ar = Fusion.words("كِتَابٌ جديد")
    assertEquals("Arabic combining harakat stay attached to their word instead of splitting mid-word", 2, ar.size)
  }
}
