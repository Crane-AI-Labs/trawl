package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.LearningSpeed
import com.craneai.findr.core.LogSink
import com.craneai.findr.core.LogSinks
import com.craneai.findr.core.MatchReason
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The desktop keeps its vectors in a mapped file next to the database, as the phone does (the 12 Nov crash: 265,720 heap vectors and a
 * 1 GB heap). Closing the app flushes the file and marks it settled; the next start adopts that same file instead of rebuilding it from
 * SQLite, and answers the same meaning queries the same way. Needs the real model (TRAWL_MODEL); with none it passes without checking.
 */
class VectorFileDesktopTest {
  private fun tmp() = Files.createTempDirectory("trawl-vecfile").toFile().canonicalFile

  private fun waitFor(what: String, ms: Long = 180_000, ok: () -> Boolean) {
    val end = System.currentTimeMillis() + ms
    while (System.currentTimeMillis() < end) { if (ok()) return; Thread.sleep(5) }
    throw AssertionError("timed out waiting for $what")
  }

  private val docs = listOf(
    "garden" to "tomatoes basil watering schedule for the raised beds and the compost heap",
    "budget" to "quarterly budget meeting minutes revenue forecast and travel spending",
    "school" to "parent teacher conference notes about reading progress and maths homework",
    "health" to "clinic appointment reminder bring the vaccination card and the previous results",
  )
  /** Words the documents hold plus words they do not, so the vectors move the scores. */
  private val asked = listOf("watering the vegetable beds", "budget forecast for travel", "homework and reading progress", "clinic vaccination visit")

  private class Header(val settled: Boolean, val rows: Long)

  private fun header(f: File): Header = RandomAccessFile(f, "r").use { raf ->
    val b = ByteArray(64); raf.readFully(b)
    val h = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
    Header(settled = h.getInt(20) == 0, rows = h.getLong(24))
  }


  @Test fun closeSettlesTheFileAndTheNextStartAdoptsIt() {
    val model = System.getenv("TRAWL_MODEL")?.let(::File)?.takeIf { it.isFile } ?: return
    val root = tmp(); val data = tmp()
    val n = 40
    repeat(n) { i -> val (name, body) = docs[i % docs.size]; File(root, "docs/$name-$i.txt").apply { parentFile.mkdirs(); writeText("$body. Note $i.") } }
    val kinds = setOf(FileKind.DOCUMENT)
    val vectors = File(File(data, "index"), IndexService.VECTORS_FILE)

    // Each answer as (file, reason, score): a vector that came back different would move a score.
    fun answers(ix: IndexService) = asked.map { q -> ix.search(q, KindFilter.ALL).hits.map { Triple(it.file.id, it.reason, "%.6f".format(it.score)) } }

    val before: List<List<Triple<Long, MatchReason, String>>>
    IndexService(data).use { ix ->
      ix.configure(kinds, emptyList(), LearningSpeed.FAST, paused = false)
      ix.setFolders(listOf(root))
      ix.attachModel(model)
      waitFor("every document understood") { ix.ui.value.phase == Phase.UP_TO_DATE && ix.ui.value.understood >= n }
      before = answers(ix)
      assertTrue(vectors.isFile, "the vectors are in their own file")
    }
    val closed = header(vectors)
    assertTrue(closed.settled, "closing settles the file")
    assertTrue(closed.rows >= n, "the file holds every vector (${closed.rows})")
    assertTrue(before.all { it.isNotEmpty() }, "every query is answered before the restart: $before")
    // The index says which it did: "adopted" (mapped as it was) or "rebuilt from the database".
    val said = java.util.concurrent.CopyOnWriteArrayList<String>()
    val sinkBefore = LogSinks.sink
    LogSinks.sink = LogSink { _, tag, msg, _ -> if (tag == "VectorIndex") said += msg }

    IndexService(data).use { ix ->
      ix.configure(kinds, emptyList(), LearningSpeed.BALANCED, paused = false)
      ix.setFolders(listOf(root))
      waitFor("the index to answer words") { ix.search(asked[0], KindFilter.ALL).hits.isNotEmpty() }
      val wordsOnly = answers(ix)   // no model yet: no query vector
      ix.attachModel(model)
      waitFor("the model and the index") { ix.ui.value.modelReady && ix.ui.value.phase == Phase.UP_TO_DATE }
      val after = answers(ix)
      assertEquals(before, after, "the adopted file answers as before")
      assertNotEquals(wordsOnly, after, "the vectors take part in the answers")
    }
    LogSinks.sink = sinkBefore
    assertTrue(said.any { it.startsWith("vector file adopted") } && said.none { "rebuilt" in it }, "the start adopted the file: $said")
    assertTrue(header(vectors).settled)
    root.deleteRecursively(); data.deleteRecursively()
  }
}
