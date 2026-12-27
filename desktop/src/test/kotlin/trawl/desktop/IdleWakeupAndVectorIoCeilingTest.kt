package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.LearningSpeed
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import com.craneai.findr.search.TwoStage
import com.craneai.findr.search.VectorFile
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Permanent hardware-engineer regression ceilings for desktop idle wakeups and off-heap [TwoStage.DEFAULT] vector cache settlement.
 */
class IdleWakeupAndVectorIoCeilingTest {
  private fun tmp(prefix: String) = Files.createTempDirectory(prefix).toFile().canonicalFile

  private fun waitFor(what: String, ms: Long = 20_000, ok: () -> Boolean) {
    val end = System.currentTimeMillis() + ms
    while (System.currentTimeMillis() < end) { if (ok()) return; Thread.sleep(25) }
    throw AssertionError("timed out waiting for $what")
  }

  private fun unit(random: Random): FloatArray {
    val v = FloatArray(768) { (random.nextDouble() * 2 - 1).toFloat() }
    val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
    return FloatArray(768) { v[it] / n }
  }

  @Test fun folderWatcherEmitsZeroIdleWakeupsAndStillReportsRealChangesPromptly() {
    val root = tmp("trawl-idle-watch")
    val sub = File(root, "docs").apply { mkdirs() }
    val got = CopyOnWriteArrayList<Dirty>()
    FolderWatcher(debounceMs = 250, maxWaitMs = 2000, pollSeconds = 30, onDirty = { got.addAll(it) }).use { w ->
      w.watch(listOf(root))
      Thread.sleep(600)
      got.clear()
      val ticksBefore = w.tickCount.get()
      val pumpsBefore = w.pumpWakeups.get()

      Thread.sleep(2200)
      assertEquals(0L, w.tickCount.get() - ticksBefore, "FolderWatcher must fire 0 flush ticks while idle")
      assertEquals(0L, w.pumpWakeups.get() - pumpsBefore, "FolderWatcher must incur 0 WatchService pump wakeups while idle")

      File(sub, "report.txt").writeText("hardware wakeup check")
      waitFor("change report") { got.any { d -> sub.toPath().startsWith(d.dir) && (d.recursive || d.dir == sub.toPath()) } }

      Thread.sleep(500)
      val ticksAfterChange = w.tickCount.get()
      Thread.sleep(1500)
      assertEquals(0L, w.tickCount.get() - ticksAfterChange, "FolderWatcher must return to 0 idle ticks after flush")
    }
    root.deleteRecursively()
  }

  @Test fun indexServiceCoalescesIdleWakeupsWhenUpToDateAndWakesImmediatelyOnNewWork() {
    val root = tmp("trawl-idle-root")
    val data = tmp("trawl-idle-data")
    for (i in 1..5) File(root, "note$i.txt").writeText("clean note number $i about Kampala clinic triage")
    val kinds = setOf(FileKind.DOCUMENT)
    IndexService(data, decoderChoice = { null }).use { ix ->
      ix.configure(kinds, emptyList(), LearningSpeed.BALANCED, paused = false)
      ix.setFolders(listOf(root))
      waitFor("UP_TO_DATE") { ix.ui.value.phase == Phase.UP_TO_DATE && (ix.ui.value.byKind[FileKind.DOCUMENT] ?: 0) == 5 }
      Thread.sleep(1200)
      val pubBefore = ix.publishCount.get()
      val loopBefore = ix.idleLoopCount.get()

      Thread.sleep(3500)
      assertEquals(0L, ix.publishCount.get() - pubBefore, "UP_TO_DATE idle must emit 0 redundant SQLite status publishes")
      assertTrue(
        ix.idleLoopCount.get() - loopBefore <= 1L,
        "UP_TO_DATE idle woke ${ix.idleLoopCount.get() - loopBefore} times in 3.5s (ceiling <= 1)",
      )

      File(root, "note6.txt").writeText("urgent new file after idle")
      val t0 = System.nanoTime()
      ix.reconcile(listOf(Dirty(root.toPath(), false)))
      waitFor("new file indexed", 4_000) { (ix.ui.value.byKind[FileKind.DOCUMENT] ?: 0) == 6 && ix.ui.value.phase == Phase.UP_TO_DATE }
      val wakeMs = (System.nanoTime() - t0) / 1_000_000
      assertTrue(wakeMs < 3_000, "idle wakeup + index took ${wakeMs}ms (expected < 3000ms)")
    }
    root.deleteRecursively(); data.deleteRecursively()
  }

  @Test fun desktopIndexServiceSettlesOffHeapTwoStageVectorFileForColdStartAdoption() {
    val data = tmp("trawl-vec-desktop")
    val indexDir = File(data, "index")
    val expectedGen: Long
    val st = IndexStore.open(indexDir)
    try {
      val rng = Random(2026)
      val recs = (1L..12L).map { i ->
        CrawlRecord(Crawler.VOLUME, i, "file:///desktop/doc$i.txt", "", "doc$i.txt", FileKind.DOCUMENT, null, 100L, 1L)
      }
      st.upsertFromCrawl(recs)
      val ids = st.knownMediaStoreIds(Crawler.VOLUME)
      for (i in 1L..12L) {
        st.saveSegments(ids.getValue(i), listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, 1L, 1L, "doc $i", unit(rng))), FileState.UNDERSTOOD)
      }
      expectedGen = st.vectorGeneration(false)
    } finally {
      st.close()
    }

    IndexService(data, decoderChoice = { null }).use { ix ->
      waitFor("store opened") { !ix.ui.value.opening && ix.ui.value.openProblem == null }
      Thread.sleep(300)
    }

    val vecFile = File(indexDir, IndexService.VECTORS_FILE)
    assertTrue(vecFile.isFile && vecFile.length() > VectorFile.HEADER, "Desktop IndexService must create off-heap index/vectors.bin")
    val adopted = VectorFile.openExisting(vecFile, dim = 768, stageDim = TwoStage.DEFAULT.stageDim)
    assertNotNull(adopted, "index/vectors.bin must be cleanly settled on close() with TwoStage.DEFAULT layout")
    assertEquals(12, adopted.count)
    assertEquals(expectedGen, adopted.generation)
    adopted.close()
    data.deleteRecursively()
  }
}
