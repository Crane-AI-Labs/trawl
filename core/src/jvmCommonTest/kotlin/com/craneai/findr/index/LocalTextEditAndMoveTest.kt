package com.craneai.findr.index

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.KindFilter
import com.craneai.findr.search.Searcher
import com.craneai.findr.search.VectorIndex
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies local recognized-text editing (`updateRecognizedText` + `recognizedTextOfFile`) and in-place move
 * updates (`updateFileLocation`) keep `segments`, lossless `fts`, and folded `fts_fold` (Cyrillic `ё`/`е` +
 * diacritics) 100% consistent without touching visual/name segments or leaving stale FTS entries.
 */
class LocalTextEditAndMoveTest {
  private fun withTempStore(block: (IndexStore, Searcher) -> Unit) {
    val dir = Files.createTempDirectory("trawl-edit-move").toFile()
    val store = IndexStore.open(dir, BundledSQLiteDriver(), dim = 256)
    val vectors = VectorIndex(256, parallelism = 1)
    val searcher = Searcher(store, vectors)
    try {
      block(store, searcher)
    } finally {
      store.close()
      dir.deleteRecursively()
    }
  }

  @Test
  fun editRecognizedTextUpdatesExactAndCyrillicFoldedSearchAndClearsOldTerms() = withTempStore { store, searcher ->
    val uri = "content://media/9016-4ef8/audio/media/101"
    store.upsertFromCrawl(
      listOf(
        CrawlRecord(
          volume = "9016-4ef8",
          mediaStoreId = 101L,
          uri = uri,
          relativePath = "пробная/",
          name = "Голос_звонок.m4a",
          kind = FileKind.AUDIO,
          mimeType = "audio/mp4",
          sizeBytes = 4096L,
          modifiedMillis = 1_700_000_000_000L,
          dateMillis = 1_700_000_000_000L,
        ),
      ),
    )
    val fileId = store.read { db -> db.long("SELECT id FROM files WHERE uri = ?", uri)!! }
    store.saveSegments(fileId, listOf(Segment(SegmentKind.TRANSCRIPT, text = "Старая ошибка распознавания")), FileState.UNDERSTOOD)
    assertEquals("Старая ошибка распознавания", store.recognizedTextOfFile(fileId))

    // Edit locally in SQLite with Cyrillic ё so both exact and folded е queries must match!
    assertTrue(store.updateRecognizedText(fileId, "Приём у врача в четверг, самолёт в Казань"))
    assertEquals("Приём у врача в четверг, самолёт в Казань", store.recognizedTextOfFile(fileId))

    // Folded Cyrillic е matches stored ё via fts_fold!
    val hitsFolded = searcher.search("прием самолет Казань", queryVector = null, filter = KindFilter.ALL, limit = 10).hits
    assertEquals(1, hitsFolded.size)
    assertEquals(fileId, hitsFolded.single().file.id)

    // Old pre-edit text must no longer match!
    val staleHits = searcher.search("ошибка распознавания", queryVector = null, filter = KindFilter.ALL, limit = 10).hits
    assertTrue("Stale text must be purged from FTS & fts_fold", staleHits.isEmpty())

    // Filename segment must stay intact after editing recognized text!
    val nameHits = searcher.search("Голос_звонок", queryVector = null, filter = KindFilter.ALL, limit = 10).hits
    assertEquals(1, nameHits.size)
    assertEquals(fileId, nameHits.single().file.id)

    // Clearing text to blank removes editable segments without error
    assertTrue(store.updateRecognizedText(fileId, "   "))
    assertEquals("", store.recognizedTextOfFile(fileId))
    assertTrue(searcher.search("самолет", queryVector = null, filter = KindFilter.ALL, limit = 10).hits.isEmpty())
    assertFalse(store.updateRecognizedText(999_999L, "missing"))
  }

  @Test
  fun updateFileLocationRefreshesRelativePathAndNameFtsImmediately() = withTempStore { store, searcher ->
    val uri = "content://media/external_primary/images/media/202"
    store.upsertFromCrawl(
      listOf(
        CrawlRecord(
          volume = "external_primary",
          mediaStoreId = 202L,
          uri = uri,
          relativePath = "Download/",
          name = "receipt.jpg",
          kind = FileKind.IMAGE,
          mimeType = "image/jpeg",
          sizeBytes = 2048L,
          modifiedMillis = 1_700_000_000_000L,
          dateMillis = 1_700_000_000_000L,
        ),
      ),
    )
    val fileId = store.read { db -> db.long("SELECT id FROM files WHERE uri = ?", uri)!! }
    assertTrue(store.updateFileLocation(fileId, "Финансы/Чеки", "file:///storage/emulated/0/Финансы/Чеки/receipt.jpg"))

    val updated = store.recent(limit = 5, kinds = setOf(FileKind.IMAGE)).single()
    assertEquals("Финансы/Чеки/", updated.relativePath)
    assertEquals("file:///storage/emulated/0/Финансы/Чеки/receipt.jpg", updated.uri)

    val hits = searcher.search("Финансы Чеки receipt", queryVector = null, filter = KindFilter.ALL, limit = 10).hits
    assertEquals(1, hits.size)
    assertEquals(fileId, hits.single().file.id)
  }
}
