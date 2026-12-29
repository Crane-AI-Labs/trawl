package trawl.desktop.clean

import com.craneai.findr.core.FileKind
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
 * Discovers cross-folder Virtual Smart Collections ("Topics") across all watched user folders using Trawl's
 * Front-Weighted + Body TF-IDF + CSLS-SNN clustering engine with ZERO file moves and bounded memory (`< 48 MB`).
 */
class TopicsEngine(
  private val store: IndexStore,
  private val log: (String) -> Unit = { System.err.println("[trawl-topics] $it") },
) {
  /**
   * Samples up to [maxFiles] recent non-sensitive, non-protected user files, excludes build/internal/app-dump noise,
   * and clusters them into [VirtualTopic]s. Never touches disk.
   */
  fun discover(
    protectedFolders: List<String> = emptyList(),
    includeSensitive: Boolean = false,
    maxFiles: Int = DEFAULT_MAX_FILES,
  ): TopicsSnapshot {
    val (snap, _) = discoverInternal(protectedFolders, includeSensitive, maxFiles, keepVectors = false)
    return snap
  }

  /**
   * Same as [discover], also returning bounded working unit vectors for the sampled files so [DataMapProjector]
   * can project the 3D Data Map in one pass without retaining vectors in cached [TopicsSnapshot] state.
   */
  internal fun discoverWithVectors(
    protectedFolders: List<String> = emptyList(),
    includeSensitive: Boolean = false,
    maxFiles: Int = DEFAULT_MAX_FILES,
  ): Pair<TopicsSnapshot, Map<Long, FloatArray>> =
    discoverInternal(protectedFolders, includeSensitive, maxFiles, keepVectors = true)

  private fun discoverInternal(
    protectedFolders: List<String>,
    includeSensitive: Boolean,
    maxFiles: Int,
    keepVectors: Boolean,
  ): Pair<TopicsSnapshot, Map<Long, FloatArray>> {
    val t0 = System.nanoTime()
    val fetchCap = (maxFiles * 2).coerceAtMost(2400)
    val rawFiles = store.recentFilesForTopics(limit = fetchCap, includeSensitive = includeSensitive)
    val normProtected = SmartKeepRanker.normalizeFolders(
      protectedFolders.mapNotNull { it.takeIf(String::isNotBlank)?.let { s -> File(s).toPath() } }.toSet(),
    )

    val eligible = ArrayList<IndexedFile>(minOf(rawFiles.size, maxFiles))
    for (f in rawFiles) {
      if (eligible.size >= maxFiles) break
      if (!includeSensitive && f.sensitive) continue
      if (SmartKeepRanker.isUnderAnyNormalizedFolder(f, normProtected)) continue
      val path = SmartKeepRanker.pathOf(f)
      if (isNoiseFileForTopics(path, f.name)) continue
      eligible += f
    }

    if (eligible.isEmpty()) {
      return TopicsSnapshot(emptyList(), emptyList(), 0, (System.nanoTime() - t0) / 1_000_000L) to emptyMap()
    }

    val spaceEmbeddings = store.fileSpaceEmbeddings(eligible.map { it.id }, maxSegmentsPerFile = OrganizeEngine.FILE_MAX_SEGMENTS)
    val minSize = if (eligible.size >= LARGE_CORPUS_MIN_FILES) LARGE_CORPUS_MIN_CLUSTER else OrganizeEngine.MIN_CLUSTER_SIZE
    val outcome = OrganizeEngine(store, log = log).clusterFiles(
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
        val fl = compactFolderLabel(SmartKeepRanker.pathOf(f))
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
    val snapshot = TopicsSnapshot(
      topics = topics,
      ambientFiles = ambient,
      sampledFiles = eligible.size,
      tookMs = tookMs,
    )
    return snapshot to outcome.workingVectorsByFileId
  }

  companion object {
    const val DEFAULT_MAX_FILES = 1000
    const val MAX_TOPICS = 24
    const val LARGE_CORPUS_MIN_FILES = 40
    const val LARGE_CORPUS_MIN_CLUSTER = 4
    const val OBSERVATORY_PALETTE_SIZE = 6

    private val APP_DUMP_FILENAMES = setOf(
      "meta.json", "output.wav", "texput.log", "package-lock.json", "yarn.lock",
      "pnpm-lock.yaml", ".ds_store", "thumbs.db", "desktop.ini",
    )

    private val APP_DUMP_PATH_PARTS = listOf(
      "/superwhisper/", "/.superwhisper/", "/library/application support/", "/library/caches/",
      "/appdata/local/", "/appdata/roaming/", "/.cache/",
    )

    internal fun isNoiseFileForTopics(path: String, fileName: String): Boolean {
      val lowerName = fileName.lowercase(Locale.ROOT)
      if (lowerName in APP_DUMP_FILENAMES || lowerName.startsWith(".")) return true
      val normPath = path.replace('\\', '/').lowercase(Locale.ROOT)
      if (APP_DUMP_PATH_PARTS.any { part -> part in normPath && (part != "/appdata/local/" || "/appdata/local/temp/" !in normPath) }) return true
      val parentDir = File(path).parent ?: return false
      // Reject build/internal/hidden junk dirs while still ALLOWING Downloads/Desktop/Screenshots user files in Topics!
      val parentNorm = parentDir.replace('\\', '/').trimEnd('/')
      val leaf = parentNorm.substringAfterLast('/').lowercase(Locale.ROOT)
      if (leaf == "downloads" || leaf == "desktop" || leaf == "screenshots") return false
      return IndexStore.isJunkFolderForMagnet(parentDir)
    }

    internal fun compactFolderLabel(filePath: String): String {
      val parent = File(filePath).parentFile ?: return "~"
      val home = System.getProperty("user.home").orEmpty().replace('\\', '/').trimEnd('/')
      val norm = parent.absolutePath.replace('\\', '/').trimEnd('/')
      val underHome = home.isNotEmpty() && norm.startsWith("$home/")
      val rel = if (underHome) norm.removePrefix("$home/") else norm.trimStart('/')
      val parts = rel.split('/').filter { it.isNotEmpty() }
      return when {
        parts.isEmpty() -> "~"
        !underHome -> parts.last()
        parts.size <= 2 -> parts.joinToString("/")
        else -> parts.takeLast(2).joinToString("/")
      }
    }
  }
}
