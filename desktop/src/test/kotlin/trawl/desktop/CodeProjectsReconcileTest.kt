package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.LearningSpeed
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import com.craneai.findr.search.VectorIndex
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodeProjectsReconcileTest {
  private val root = Files.createTempDirectory("trawl-project-reconcile").toFile().canonicalFile
  private val data = Files.createTempDirectory("trawl-project-data").toFile()

  @AfterTest fun close() { root.deleteRecursively(); data.deleteRecursively() }

  private fun file(name: String, text: String = "school budget planning for the new term") = File(root, name).apply { parentFile.mkdirs(); writeText(text) }

  private fun withStore(index: File, action: (IndexStore) -> Unit) {
    val store = IndexStore.open(index)
    try { action(store) } finally { store.close() }
  }

  private fun waitFor(what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 30_000
    while (System.currentTimeMillis() < deadline) { if (condition()) return; Thread.sleep(50) }
    assertTrue(condition(), "timed out: $what")
  }

  @Test fun switchingToSkipDropsAlreadyIndexedFilesAndSwitchingBackRestoresThem() {
    File(root, "project/.git").mkdirs()
    file("project/README.md")
    file("project/notes/plan.md")
    file("project/photo.jpg", "not a real picture")
    file("personal.txt")
    IndexService(data, decoderChoice = { null }).use { service ->
      service.configure(Crawler.KINDS, emptyList(), LearningSpeed.BALANCED, paused = false)
      service.setFolders(listOf(root))
      waitFor("project files indexed") { service.ui.value.byKind[FileKind.DOCUMENT] == 3 && service.ui.value.byKind[FileKind.IMAGE] == 1 }
      service.configure(Crawler.KINDS, emptyList(), LearningSpeed.BALANCED, paused = true, codeProjects = CodeProjects.SKIP)
      waitFor("project files dropped while paused") { service.ui.value.byKind[FileKind.DOCUMENT] == 1 && (service.ui.value.byKind[FileKind.IMAGE] ?: 0) == 0 }
      assertEquals(0, service.countUnder(File(root, "project")))
      assertEquals(listOf("personal.txt"), service.recent(KindFilter.ALL).map { it.name })
      service.configure(Crawler.KINDS, emptyList(), LearningSpeed.BALANCED, paused = false, codeProjects = CodeProjects.EVERYTHING)
      waitFor("project files restored") { service.ui.value.byKind[FileKind.DOCUMENT] == 3 && service.ui.value.byKind[FileKind.IMAGE] == 1 }
    }
  }

  private fun add(store: IndexStore, path: File, kind: FileKind, segmentKind: SegmentKind, modality: Modality): Long {
    val id = Crawler.idOf(path.toPath())
    store.upsertFromCrawl(listOf(CrawlRecord(Crawler.VOLUME, id, path.toURI().toString(), "", path.name, kind, null, path.length(), path.lastModified())))
    val storedId = store.knownMediaStoreIds(Crawler.VOLUME).getValue(id)
    store.saveSegments(storedId, listOf(Segment(segmentKind, modality, text = "old words", vector = FloatArray(768) { if (it == 0) 1f else 0f })), FileState.UNDERSTOOD)
    return storedId
  }

  @Test fun changingClassificationQueuesOnlyDocumentsAndPersistsTheAppliedMode() {
    val index = File(data, "index")
    withStore(index) { store ->
      val document = add(store, file("results.json"), FileKind.DOCUMENT, SegmentKind.CHUNK, Modality.TEXT)
      val photo = add(store, file("photo.jpg"), FileKind.IMAGE, SegmentKind.IMAGE, Modality.IMAGE)
      val vectors = VectorIndex().apply { load(store) }
      assertFalse(IndexAdmin.configureCodeProjects(store, CodeProjects.DOCUMENTS_ONLY))
      assertTrue(IndexAdmin.configureCodeProjects(store, CodeProjects.EVERYTHING))
      vectors.load(store)
      assertEquals("searchable", store.read { it.text("SELECT state FROM files WHERE id = ?", document) })
      assertEquals(0L, store.read { it.long("SELECT COUNT(*) FROM segments WHERE file = ? AND vec IS NOT NULL", document) })
      assertEquals(1L, store.read { it.long("SELECT COUNT(*) FROM segments WHERE file = ? AND vec IS NOT NULL", photo) })
      assertFalse(IndexAdmin.configureCodeProjects(store, CodeProjects.EVERYTHING))
      store.saveSegments(document, listOf(Segment(SegmentKind.CHUNK, Modality.TEXT, text = "new words", vector = FloatArray(768) { if (it == 0) 1f else 0f })), FileState.UNDERSTOOD)
    }
    withStore(index) { store ->
      assertTrue(IndexAdmin.configureCodeProjects(store, CodeProjects.DOCUMENTS_ONLY))
      assertEquals(0L, store.read { it.long("SELECT COUNT(*) FROM segments WHERE modality = 'text' AND vec IS NOT NULL") })
      assertEquals(1L, store.read { it.long("SELECT COUNT(*) FROM segments WHERE modality = 'image' AND vec IS NOT NULL") })
    }
  }

  @Test fun startupSkipReconcilesFilesIndexedOnAPreviousRun() {
    File(root, "project/.git").mkdirs()
    val document = file("project/README.md")
    withStore(File(data, "index")) { store -> add(store, document, FileKind.DOCUMENT, SegmentKind.CHUNK, Modality.TEXT) }
    IndexService(data, decoderChoice = { null }).use { service ->
      service.configure(Crawler.KINDS, emptyList(), LearningSpeed.BALANCED, paused = true, codeProjects = CodeProjects.SKIP)
      service.setFolders(listOf(root))
      waitFor("previously indexed file dropped") { service.ui.value.phase == Phase.UP_TO_DATE && service.countUnder(root) == 0 }
      assertTrue(service.recent(KindFilter.ALL).isEmpty())
    }
  }

  @Test fun changingModesRebuildsAnAttachedIndexersVectorsInBothDirections() {
    val model = System.getenv("TRAWL_MODEL")?.let(::File)
    assumeTrue(model?.isFile == true, "TRAWL_MODEL is needed for live reconciliation")
    File(root, "project/.git").mkdirs()
    file("project/results.json", (0 until 90).joinToString(",\n", "[", "]") {
      "{\"run\":3,\"step\":812,\"loss\":0.41231,\"reward\":[0.1,-0.3],\"ok\":true}"
    })
    val opened = AtomicReference<IndexStore>()
    fun vectorCount(): Long = opened.get()?.read { it.long("SELECT COUNT(*) FROM segments WHERE vec IS NOT NULL") } ?: -1L
    fun applied(mode: CodeProjects): Boolean = opened.get()?.meta("desktop_code_projects") == mode.id
    IndexService(data, decoderChoice = { null }, onStoreOpened = { opened.set(it) }).use { service ->
      service.configure(Crawler.KINDS, emptyList(), LearningSpeed.BALANCED, paused = false)
      service.setFolders(listOf(root))
      service.attachModel(model!!)
      val deadline = System.currentTimeMillis() + 120_000
      while (!service.ui.value.modelReady && System.currentTimeMillis() < deadline) Thread.sleep(100)
      assertTrue(service.ui.value.modelReady, "model did not attach: ${service.ui.value.error}")
      waitFor("documents-only file read") { service.ui.value.understood == 1 && vectorCount() == 0L }
      service.configure(Crawler.KINDS, emptyList(), LearningSpeed.BALANCED, paused = false, codeProjects = CodeProjects.EVERYTHING)
      waitFor("everything vectors rebuilt") { applied(CodeProjects.EVERYTHING) && service.ui.value.understood == 1 && vectorCount() > 0L }
      println("CODEPROJECTS reconcile everything vectors=${vectorCount()}")
      service.configure(Crawler.KINDS, emptyList(), LearningSpeed.BALANCED, paused = false, codeProjects = CodeProjects.DOCUMENTS_ONLY)
      waitFor("machine vectors removed and document reread") { applied(CodeProjects.DOCUMENTS_ONLY) && service.ui.value.understood == 1 && vectorCount() == 0L }
      println("CODEPROJECTS reconcile documents_only vectors=${vectorCount()}")
    }
  }

  @Test fun skipWatcherStopsAtProjectRootsAndNoticesMarkerChanges() {
    val project = File(root, "project").apply { mkdirs() }
    File(project, ".git").mkdirs()
    val note = file("project/notes/deep/plan.md")
    val reports = CopyOnWriteArrayList<Dirty>()
    FolderWatcher(os = Os.LINUX, maxWatches = { 10_000L }, debounceMs = 100, codeProjects = { CodeProjects.SKIP }, onDirty = { reports.addAll(it) }).use { watcher ->
      watcher.watch(listOf(root))
      assertEquals(2, watcher.info.watchedDirs)
      note.appendText(" more plans")
      Thread.sleep(1200)
      assertTrue(reports.isEmpty(), "$reports")
      File(project, ".git").delete()
      waitFor("git marker removal") { reports.any { it.recursive && it.dir == root.toPath() } }
      waitFor("project descendants watched again") { watcher.info.watchedDirs == 4 }
      reports.clear()
      note.appendText(" school fees")
      waitFor("restored project file change") { reports.any { it.dir == note.parentFile.toPath() } }
      reports.clear()
      File(project, ".git").mkdirs()
      waitFor("git marker addition") { reports.any { it.recursive && it.dir == root.toPath() } }
      waitFor("descendant watches dropped") { watcher.info.watchedDirs == 2 }
    }
  }

  @Test fun nativeTreeWatcherFiltersProjectChangesButReconcilesTheGitMarker() {
    val project = File(root, "project").apply { mkdirs() }
    val note = file("project/notes/plan.md")
    val reports = CopyOnWriteArrayList<Dirty>()
    var emit: ((Dirty) -> Unit)? = null
    val events = object : FsEventsBackend {
      override fun available() = true
      override fun watch(root: java.nio.file.Path, sink: (Dirty) -> Unit): AutoCloseable {
        emit = sink
        return AutoCloseable { emit = null }
      }
    }
    FolderWatcher(os = Os.MAC, fsEvents = events, debounceMs = 100, codeProjects = { CodeProjects.SKIP }, onDirty = { reports.addAll(it) }).use { watcher ->
      watcher.watch(listOf(root))
      val marker = File(project, ".git").apply { mkdirs() }
      MacFsEvents.report(root.toPath(), root.toPath(), marker.path, 0x100 or 0x20000, emit!!)
      waitFor("native marker addition") { reports.any { it.dir == root.toPath() && it.recursive } }
      reports.clear()
      MacFsEvents.report(root.toPath(), root.toPath(), note.path, 0x1000, emit!!)
      Thread.sleep(1200)
      assertTrue(reports.isEmpty(), "$reports")
      marker.delete()
      MacFsEvents.report(root.toPath(), root.toPath(), marker.path, 0x200 or 0x20000, emit!!)
      waitFor("native marker removal") { reports.any { it.dir == root.toPath() && it.recursive } }
    }
  }
}
