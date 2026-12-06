package trawl.desktop.clean

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import java.io.File
import java.nio.file.Files
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import trawl.desktop.Crawler
import trawl.desktop.ui.clean.previewSiblingsFor

class DataMapProjectorTest {
  private fun fakeFile(id: Long, folder: String, name: String, kind: FileKind = FileKind.PDF): IndexedFile {
    val ts = 1_780_000_000_000L - id * 60_000L
    return IndexedFile(
      id = id,
      uri = "file:///var/tmp/trawl-demo/$folder/$name",
      name = name,
      relativePath = "$folder/",
      mimeType = "application/pdf",
      kind = kind,
      sizeBytes = 120_000L,
      modifiedMillis = ts,
      dateMillis = ts,
    )
  }

  private fun unitVec(primaryAxis: Int, jitterAxis: Int, jitter: Float): FloatArray {
    val v = FloatArray(Fp16.DIM)
    v[primaryAxis] = 1.0f
    v[jitterAxis] = jitter
    var s = 0.0
    for (x in v) s += x * x
    val inv = (1.0 / sqrt(s)).toFloat()
    for (i in v.indices) v[i] *= inv
    return v
  }

  @Test fun projectsStratifiedSampleIntoSeparated3DConstellations() {
    val vecs = LinkedHashMap<Long, FloatArray>()
    fun makeTopic(idx: Int, name: String, axis: Int, count: Int): VirtualTopic {
      val files = (0 until count).map { j ->
        val id = (idx + 1) * 100L + j
        val folder = if (j % 2 == 0) "Documents" else "Downloads"
        val f = fakeFile(id, folder, "${name.lowercase()}_$j.pdf")
        vecs[id] = unitVec(axis, 20 + (j % 8), 0.14f + j * 0.01f)
        f
      }
      return VirtualTopic(
        id = "topic:$idx",
        name = name,
        colorIndex = idx,
        files = files,
        folderBreakdown = listOf("Documents" to (count / 2), "Downloads" to (count - count / 2)),
        kindBreakdown = listOf(FileKind.PDF to count),
        cohesion = 0.88f,
      )
    }

    val topics = listOf(
      makeTopic(0, "Taxes", axis = 0, count = 10),
      makeTopic(1, "Kigali Travel", axis = 1, count = 10),
      makeTopic(2, "Solar Inverters", axis = 2, count = 10),
    )
    val ambient = (0 until 8).map { j ->
      val id = 900L + j
      val f = fakeFile(id, "Desktop", "misc_$j.txt", FileKind.DOCUMENT)
      vecs[id] = unitVec(30 + j, 40 + j, 0.25f)
      f
    }

    val snap = TopicsSnapshot(topics, ambient, sampledFiles = 38, tookMs = 12L)
    val proj1 = DataMapProjector.project(snap, vecs, maxPoints = 600)
    val proj2 = DataMapProjector.project(snap, vecs, maxPoints = 600)

    assertEquals(38, proj1.points.size)
    assertEquals(3, proj1.topics.size)
    assertTrue(proj1.edges.isNotEmpty(), "Expected intra-topic mutual neighbor edges")

    // All projected coordinates must be finite and within normalized [-1.25, 1.25] bounds.
    for (p in proj1.points) {
      assertTrue(p.x.isFinite() && p.y.isFinite() && p.z.isFinite(), "Non-finite point: $p")
      assertTrue(p.x in -1.26f..1.26f && p.y in -1.26f..1.26f && p.z in -1.26f..1.26f, "Out-of-bounds point: $p")
    }

    // Edges must strictly stay within the same topic.
    for (e in proj1.edges) {
      assertEquals(e.topicId, proj1.points[e.fromIndex].topicId)
      assertEquals(e.topicId, proj1.points[e.toIndex].topicId)
    }

    // Topic 3D centroids must be clearly separated in space.
    for (i in proj1.topics.indices) {
      for (j in i + 1 until proj1.topics.size) {
        val a = proj1.topics[i]
        val b = proj1.topics[j]
        val d = sqrt(
          ((a.centerX - b.centerX) * (a.centerX - b.centerX) +
            (a.centerY - b.centerY) * (a.centerY - b.centerY) +
            (a.centerZ - b.centerZ) * (a.centerZ - b.centerZ)).toDouble(),
        )
        assertTrue(d > 0.35, "Expected separated 3D topic centroids for ${a.name} vs ${b.name}, got dist=$d")
      }
    }

    // Deterministic projection across runs.
    assertEquals(proj1.points.map { Triple(it.x, it.y, it.z) }, proj2.points.map { Triple(it.x, it.y, it.z) })
  }

  @Test fun respectsMaxPointsCapAndHandlesEmptyInput() {
    val empty = DataMapProjector.project(TopicsSnapshot(emptyList(), emptyList(), 0, 0L), emptyMap())
    assertTrue(empty.points.isEmpty())
    assertTrue(empty.topics.isEmpty())
    assertTrue(empty.edges.isEmpty())

    val vecs = LinkedHashMap<Long, FloatArray>()
    val topics = (0 until 5).map { t ->
      val files = (0 until 20).map { j ->
        val id = t * 100L + j + 1L
        vecs[id] = unitVec(t, 15 + (j % 5), 0.1f)
        fakeFile(id, "Documents", "doc_${t}_$j.pdf")
      }
      VirtualTopic("topic:$t", "Topic $t", t, files, listOf("Documents" to 20), listOf(FileKind.PDF to 20), 0.85f)
    }
    val snap = TopicsSnapshot(topics, emptyList(), sampledFiles = 100, tookMs = 5L)
    val capped = DataMapProjector.project(snap, vecs, maxPoints = 30)
    assertTrue(capped.points.size <= 30, "Expected <= 30 points, got ${capped.points.size}")
    assertEquals(5, capped.topics.size, "Stratified sampling should represent all 5 topics within cap")
  }

  @Test fun projectsWholeDiskMilkyWayFiveThousandStarsFastAndBoundedEdges() {
    val vecs = LinkedHashMap<Long, FloatArray>(6000)
    val topics = (0 until 4).map { t ->
      val files = (0 until 25).map { j ->
        val id = t * 100L + j + 1L
        vecs[id] = unitVec(t, 20 + (j % 12), 0.14f)
        fakeFile(id, "Documents", "topic_${t}_$j.pdf")
      }
      VirtualTopic("topic:$t", "Constellation $t", t, files, listOf("Documents" to 25), listOf(FileKind.PDF to 25), 0.86f)
    }
    val ambient = (0 until 5_200).map { i ->
      val id = 10_000L + i
      vecs[id] = unitVec(i % 10, 40 + (i % 30), 0.28f)
      fakeFile(id, "Archive", "file_$i.pdf")
    }
    val snap = TopicsSnapshot(topics, ambient, sampledFiles = 5_300, tookMs = 10L)
    val proj = DataMapProjector.project(snap, vecs)

    assertEquals(5_300, proj.points.size, "Whole-disk Milky Way default cap (30,000) must project all 5,300 stars")
    assertEquals(4, proj.topics.size)
    assertTrue(proj.edges.isNotEmpty() && proj.edges.size <= 900, "Edges must stay bounded (got ${proj.edges.size})")
    assertTrue(proj.points.all { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() })
    assertTrue(proj.tookMs < 3_000L, "Expected fast 5,300-star projection, took ${proj.tookMs}ms")
  }

  @Test fun projectWholeDiskStreamsFromIndexStoreAndExcludesSensitiveAndProtected() {
    val tmp = Files.createTempDirectory("trawl-datamap-whole-disk").toFile().canonicalFile
    val root = File(tmp, "UserHome").apply { mkdirs() }
    val docsDir = File(root, "Documents").apply { mkdirs() }
    val vaultDir = File(root, "ProtectedVault").apply { mkdirs() }
    val noiseDir = File(root, "Projects/app/node_modules/pkg").apply { mkdirs() }
    val store = IndexStore.open(File(tmp, "index"), log = {})
    try {
      fun insert(file: File, vec: FloatArray, sensitive: Boolean = false): IndexedFile {
        file.writeText("x")
        val p = file.toPath().toAbsolutePath().normalize()
        val ts = 1_780_000_000_000L
        val rec = CrawlRecord(
          volume = Crawler.VOLUME,
          mediaStoreId = Crawler.idOf(p),
          uri = p.toUri().toString(),
          relativePath = file.parentFile?.name?.let { "$it/" } ?: "",
          name = file.name,
          kind = FileKind.PDF,
          mimeType = "application/pdf",
          sizeBytes = 1024L,
          modifiedMillis = ts,
          dateMillis = ts,
        )
        store.upsertFromCrawl(listOf(rec))
        var id = -1L
        store.read { db ->
          db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", Crawler.VOLUME, rec.uri) { id = it.getLong(0) }
        }
        store.saveSegments(id, listOf(Segment(kind = SegmentKind.CHUNK, modality = Modality.TEXT, text = null, vector = vec)), FileState.UNDERSTOOD)
        if (sensitive) store.setMarked(id, true)
        return store.fileById(id)!!
      }

      val topicFiles = (0 until 5).map { i ->
        insert(File(docsDir, "finance_$i.pdf"), unitVec(0, 10 + i, 0.12f))
      }
      val ambientFiles = (0 until 6).map { i ->
        insert(File(docsDir, "notes_$i.pdf"), unitVec(2 + (i % 3), 20 + i, 0.2f))
      }
      val sensitiveFile = insert(File(docsDir, "passport_secret.pdf"), unitVec(0, 30, 0.05f), sensitive = true)
      val protectedFile = insert(File(vaultDir, "private_tax.pdf"), unitVec(0, 31, 0.05f))
      val noiseFile = insert(File(noiseDir, "bundle.pdf"), unitVec(1, 32, 0.05f))

      val topicVecs = topicFiles.associate { f -> f.id to store.embeddingVectorsOfFile(f.id).first() }
      val topic = VirtualTopic("topic:0", "Finance", 0, topicFiles, listOf("Documents" to 5), listOf(FileKind.PDF to 5), 0.9f)
      val snap = TopicsSnapshot(listOf(topic), emptyList(), sampledFiles = 5, tookMs = 1L)

      val proj = DataMapProjector.projectWholeDisk(
        snapshot = snap,
        topicVectorsByFileId = topicVecs,
        store = store,
        protectedFolders = listOf(vaultDir.absolutePath),
        includeSensitive = false,
      )
      val projectedIds = proj.points.map { it.file.id }.toSet()
      assertEquals((topicFiles + ambientFiles).map { it.id }.toSet(), projectedIds, "Whole-disk Milky Way must include all eligible topic + ambient stars")
      assertFalse(sensitiveFile.id in projectedIds, "Sensitive file must be excluded when includeSensitive=false")
      assertFalse(protectedFile.id in projectedIds, "Protected folder file must be excluded")
      assertFalse(noiseFile.id in projectedIds, "Noise node_modules file must be excluded")
      assertEquals(1, proj.topics.size)
      assertTrue(proj.edges.isNotEmpty())
      assertTrue(proj.points.all { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() })
    } finally {
      store.close()
      tmp.deleteRecursively()
    }
  }

  @Test fun projectWholeDiskSmallAmbientOnlyCorpusDoesNotCollapseToOrigin() {
    val tmp = Files.createTempDirectory("trawl-datamap-small-ambient").toFile().canonicalFile
    val docsDir = File(tmp, "UserHome/Documents").apply { mkdirs() }
    val store = IndexStore.open(File(tmp, "index"), log = {})
    try {
      // 10 distinct ambient files with 0 discovered topics (regression for maxPoints/fitAmbientCap stride bug).
      for (i in 0 until 10) {
        val file = File(docsDir, "doc_$i.pdf").apply { writeText("content $i") }
        val p = file.toPath().toAbsolutePath().normalize()
        val ts = 1_780_000_000_000L - i * 1_000L
        val rec = CrawlRecord(
          volume = Crawler.VOLUME,
          mediaStoreId = Crawler.idOf(p),
          uri = p.toUri().toString(),
          relativePath = "Documents/",
          name = file.name,
          kind = FileKind.PDF,
          mimeType = "application/pdf",
          sizeBytes = 512L,
          modifiedMillis = ts,
          dateMillis = ts,
        )
        store.upsertFromCrawl(listOf(rec))
        var id = -1L
        store.read { db ->
          db.query("SELECT id FROM files WHERE volume = ? AND uri = ?", Crawler.VOLUME, rec.uri) { id = it.getLong(0) }
        }
        store.saveSegments(
          id,
          listOf(Segment(kind = SegmentKind.CHUNK, modality = Modality.TEXT, text = null, vector = unitVec(i % 5, 20 + i, 0.25f))),
          FileState.UNDERSTOOD,
        )
      }

      val emptySnap = TopicsSnapshot(emptyList(), emptyList(), sampledFiles = 10, tookMs = 1L)
      val proj = DataMapProjector.projectWholeDisk(
        snapshot = emptySnap,
        topicVectorsByFileId = emptyMap(),
        store = store,
      )
      assertEquals(10, proj.points.size, "Expected all 10 small-disk ambient stars projected")
      val maxRadius = proj.points.maxOf { p -> sqrt((p.x * p.x + p.y * p.y + p.z * p.z).toDouble()) }
      assertTrue(maxRadius > 0.4, "Small ambient-only corpus must NOT collapse to (0,0,0); maxRadius=$maxRadius")
      val distinctCoords = proj.points.map { Triple(Math.round(it.x * 100), Math.round(it.y * 100), Math.round(it.z * 100)) }.toSet()
      assertTrue(distinctCoords.size >= 5, "Expected separated 3D star positions, got ${distinctCoords.size} distinct coords")
    } finally {
      store.close()
      tmp.deleteRecursively()
    }
  }

  @Test fun previewSiblingsForCentersWindowAndAlwaysIncludesClickedStarInLargeConstellation() {
    val pts = (0 until 120).map { i ->
      DataMapPoint(
        file = fakeFile(i + 1L, "Screenshots", "shot_$i.png", FileKind.SCREENSHOT),
        x = 0.1f,
        y = 0.2f,
        z = 0.3f,
        topicId = "topic:screenshots",
        topicName = "Screenshots",
        colorIndex = 0,
        folderLabel = "Screenshots",
      )
    }
    for (clickedIdx in listOf(0, 40, 85, 90, 119)) {
      val siblings = previewSiblingsFor(pts, clickedIdx)
      assertEquals(80, siblings.size, "Expected bounded 80-file QuickLook sibling window for idx=$clickedIdx")
      assertTrue(
        pts[clickedIdx].file in siblings,
        "Clicked star idx=$clickedIdx MUST be included in QuickLook siblings window",
      )
    }
  }
}
