package com.craneai.findr.clean

import com.craneai.findr.core.BuildFlags
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.IndexStore
import java.io.File
import java.util.Locale

/** A read-only cross-folder Virtual Smart Collection discovered without moving any file on disk. */
data class VirtualTopic(
  val id: String,
  val name: String,
  val colorIndex: Int,
  val files: List<IndexedFile>,
  val folderBreakdown: List<Pair<String, Int>>,
  val kindBreakdown: List<Pair<FileKind, Int>>,
  val cohesion: Float,
) {
  val fileCount: Int get() = files.size
  val folderCount: Int get() = folderBreakdown.size
}

/** Snapshot of discovered cross-folder [VirtualTopic]s. Strictly read-only (zero disk writes). */
data class TopicsSnapshot(
  val topics: List<VirtualTopic>,
  val ambientFiles: List<IndexedFile>,
  val sampledFiles: Int,
  val tookMs: Long,
)

/**
 * Discovers cross-folder Virtual Smart Collections ("Topics") across all indexed Android folders using
 * [OrganizeEngine.clusterFiles] backed by pure-Kotlin [com.craneai.findr.core.SparseTiledCsls] (ZERO `N × N` matrix,
 * `< 4 MB` RAM even on 2 GB Android Go) with zero disk writes.
 */
class TopicsEngine(
  private val store: IndexStore,
  private val journal: OrgUndoJournal = OrgUndoJournal(File("/dev/null")),
  private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
  fun discover(
    includeSensitive: Boolean = false,
    maxFiles: Int = defaultMaxFiles(),
  ): TopicsSnapshot = discoverInternal(includeSensitive, maxFiles, keepVectors = false).first

  internal fun discoverWithVectors(
    includeSensitive: Boolean = false,
    maxFiles: Int = defaultMaxFiles(),
  ): Pair<TopicsSnapshot, Map<Long, FloatArray>> =
    discoverInternal(includeSensitive, maxFiles, keepVectors = true)

  private fun discoverInternal(
    includeSensitive: Boolean,
    maxFiles: Int,
    keepVectors: Boolean,
  ): Pair<TopicsSnapshot, Map<Long, FloatArray>> {
    val t0 = System.nanoTime()
    val fetchCap = (maxFiles * 2).coerceAtMost(2000)
    val rawFiles = store.recentFilesForTopics(limit = fetchCap, includeSensitive = includeSensitive)

    val eligible = ArrayList<IndexedFile>(minOf(rawFiles.size, maxFiles))
    for (f in rawFiles) {
      if (eligible.size >= maxFiles) break
      if (!includeSensitive && f.sensitive) continue
      if (isNoiseFileForTopics(f.relativePath, f.name)) continue
      eligible += f
    }

    if (eligible.isEmpty()) {
      return TopicsSnapshot(emptyList(), emptyList(), 0, (System.nanoTime() - t0) / 1_000_000L) to emptyMap()
    }

    val spaceEmbeddings = store.fileSpaceEmbeddings(eligible.map { it.id }, maxSegmentsPerFile = OrganizeEngine.FILE_MAX_SEGMENTS)
    val minSize = if (eligible.size >= LARGE_CORPUS_MIN_FILES) LARGE_CORPUS_MIN_CLUSTER else OrganizeEngine.MIN_CLUSTER_SIZE
    val outcome = OrganizeEngine(store, journal, log = log).clusterFiles(
      files = eligible,
      spaceEmbeddings = spaceEmbeddings,
      minClusterSize = minSize,
      collectWorkingVectors = keepVectors,
    )

    val sortedClusters = outcome.clusters
      .sortedWith(compareByDescending<OrganizeEngine.DiscoveredCluster> { it.files.size }.thenByDescending { it.cohesion }.thenBy { it.name })
    val keptClusters = sortedClusters.take(MAX_TOPICS)
    val overflowFiles = sortedClusters.drop(MAX_TOPICS).flatMap { it.files }

    val topics = keptClusters.mapIndexed { idx, c ->
      val folderCounts = LinkedHashMap<String, Int>()
      val kindCounts = LinkedHashMap<FileKind, Int>()
      for (f in c.files) {
        val fl = compactFolderLabel(f.relativePath)
        folderCounts[fl] = (folderCounts[fl] ?: 0) + 1
        kindCounts[f.kind] = (kindCounts[f.kind] ?: 0) + 1
      }
      val folderBreakdown = folderCounts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .map { it.key to it.value }
      val kindBreakdown = kindCounts.entries
        .sortedWith(compareByDescending<Map.Entry<FileKind, Int>> { it.value }.thenBy { it.key.ordinal })
        .map { it.key to it.value }
      val sortedFiles = c.files.sortedWith(compareByDescending<IndexedFile> { it.dateMillis }.thenBy { it.name.lowercase(Locale.ROOT) })
      VirtualTopic(
        id = "topic:$idx:${c.name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-")}",
        name = c.name,
        colorIndex = idx % OBSERVATORY_PALETTE_SIZE,
        files = sortedFiles,
        folderBreakdown = folderBreakdown,
        kindBreakdown = kindBreakdown,
        cohesion = c.cohesion,
      )
    }

    val ambient = (outcome.untouchedEmbedded + outcome.unembedded + overflowFiles)
      .distinctBy { it.id }
      .sortedByDescending { it.dateMillis }

    val tookMs = (System.nanoTime() - t0) / 1_000_000L
    val snapshot = TopicsSnapshot(topics, ambient, eligible.size, tookMs)
    return snapshot to outcome.workingVectorsByFileId
  }

  companion object {
    private const val TAG = "TrawlTopics"
    const val DEFAULT_MAX_FILES_FULL = 800
    const val DEFAULT_MAX_FILES_GO = 400
    const val MAX_TOPICS = 24
    const val LARGE_CORPUS_MIN_FILES = 40
    const val LARGE_CORPUS_MIN_CLUSTER = 3
    const val OBSERVATORY_PALETTE_SIZE = 6

    fun defaultMaxFiles(): Int = if (BuildFlags.go) DEFAULT_MAX_FILES_GO else DEFAULT_MAX_FILES_FULL

    private val APP_DUMP_FILENAMES = setOf(
      "meta.json", "output.wav", "texput.log", "package-lock.json", "yarn.lock",
      "pnpm-lock.yaml", ".ds_store", "thumbs.db", "desktop.ini", ".nomedia",
    )

    internal fun isNoiseFileForTopics(relPath: String, fileName: String): Boolean {
      val lowerName = fileName.lowercase(Locale.ROOT)
      if (lowerName in APP_DUMP_FILENAMES || lowerName.startsWith(".")) return true
      val norm = relPath.replace('\\', '/').trim('/')
      if (norm.isEmpty()) return false
      val leaf = norm.substringAfterLast('/').lowercase(Locale.ROOT)
      if (leaf == "download" || leaf == "downloads" || leaf == "screenshots" || leaf == "camera") return false
      return IndexStore.isJunkFolderForMagnet(norm)
    }

    internal fun compactFolderLabel(relPath: String): String {
      val parts = relPath.replace('\\', '/').trim('/').split('/').filter { it.isNotEmpty() }
      return when {
        parts.isEmpty() -> "Storage"
        parts.size <= 2 -> parts.joinToString("/")
        else -> parts.takeLast(2).joinToString("/")
      }
    }
  }
}
