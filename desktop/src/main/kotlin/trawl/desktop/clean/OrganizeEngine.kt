package trawl.desktop.clean

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.SparseTiledCsls
import com.craneai.findr.index.IndexStore
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.math.ln
import trawl.desktop.Crawler
import trawl.desktop.SafePath
import trawl.desktop.mcp.McpFolderScope
import trawl.desktop.rethrowIfCancellationOrFatal

/**
 * Zero-LLM Organize & Folder Magnet engine backed by Trawl's existing SQLite embeddings, OCR/text snippets,
 * atomic collision-free moves, in-place SQLite URI updates, and persistent SQLite undo journal.
 */
class OrganizeEngine(
  private val store: IndexStore,
  private val clock: () -> Long = System::currentTimeMillis,
  private val log: (String) -> Unit = { System.err.println("[trawl-organize] $it") },
  private val largeNThreshold: Int = LARGE_N_THRESHOLD,
) {
  /**
   * Builds a pure, read-only [OrganizationPlan] for [files] using [strategy] without mutating disk or SQLite.
   * Files inside [protectedFolders] (and sensitive files when [includeSensitive] is false) are kept in `untouched`.
   */
  fun plan(
    files: List<IndexedFile>,
    sourceLabel: String,
    destinationRoot: String,
    strategy: OrganizeStrategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
    protectedFolders: List<String> = emptyList(),
    includeSensitive: Boolean = false,
    sourceFolderPath: String? = null,
  ): OrganizationPlan {
    val t0 = System.nanoTime()
    val normDestRoot = normalizeDir(destinationRoot)
    val distinct = files.distinctBy { it.id }

    val eligible = ArrayList<IndexedFile>(distinct.size)
    val untouched = ArrayList<IndexedFile>()
    for (f in distinct) {
      val path = SmartKeepRanker.pathOf(f)
      if ((!includeSensitive && f.sensitive) || isInsideAny(path, protectedFolders)) {
        untouched += f
      } else {
        eligible += f
      }
    }

    val proposedFolders = when (strategy) {
      OrganizeStrategy.SMART_TOPICS_MAGNET ->
        planSmartTopicsAndMagnet(eligible, normDestRoot, protectedFolders, includeSensitive, sourceFolderPath, untouched)
      OrganizeStrategy.SIMILAR_ITEMS ->
        planByEmbeddings(eligible, normDestRoot, untouched)
      OrganizeStrategy.FILE_TYPE ->
        planByFileType(eligible, normDestRoot)
      OrganizeStrategy.YEAR_MONTH ->
        planByYearMonth(eligible, normDestRoot)
      OrganizeStrategy.TYPE_AND_DATE ->
        planByTypeAndDate(eligible, normDestRoot)
    }

    // Omit no-op moves where the file is already inside its proposed destination folder so previews are exact.
    val cleanedFolders = proposedFolders.mapNotNull { folder ->
      val destCanon = runCatching { File(folder.destDir).canonicalFile }.getOrDefault(File(folder.destDir))
      val kept = ArrayList<ProposedMove>(folder.moves.size)
      for (m in folder.moves) {
        val srcParent = runCatching { File(m.sourcePath).canonicalFile.parentFile }.getOrNull()
        if (srcParent != null && srcParent == destCanon) {
          untouched += m.file
        } else {
          kept += m
        }
      }
      if (kept.isEmpty()) null else folder.copy(moves = kept)
    }

    val tookMs = (System.nanoTime() - t0) / 1_000_000L
    return OrganizationPlan(
      sourceLabel = sourceLabel,
      destinationRoot = normDestRoot,
      strategy = strategy,
      folders = cleanedFolders,
      untouched = untouched,
      tookMs = tookMs,
    )
  }

  /**
   * Atomically executes [plan] with hard safety invariants:
   *  - Refuses directories, symlinks (`NOFOLLOW_LINKS`), missing files, system roots, or out-of-scope destinations.
   *  - NEVER overwrites an existing file (deterministic collision suffix `name (2).ext`, `name (3).ext`).
   *  - Updates `IndexStore.updateFileLocation` in-place (preserving all embeddings & OCR with zero re-indexing).
   *  - Records every actual move in `organization_batches` + `organization_moves` for 1-click Undo.
   */
  fun apply(
    plan: OrganizationPlan,
    excludedFileIds: Set<Long> = emptySet(),
    folderRenames: Map<String, String> = emptyMap(),
    allowedRoots: List<String>? = null,
  ): OrganizationApplyResult {
    val batchId = "org-${clock()}-${UUID.randomUUID().toString().take(8)}"
    val recordedMoves = ArrayList<IndexStore.StoredOrgMove>()
    val movedIds = ArrayList<Long>()
    val failedPaths = ArrayList<String>()
    val errors = LinkedHashMap<String, String>()
    var skippedCount = 0
    val touchedFolders = HashSet<String>()

    val baseDestRoot = File(plan.destinationRoot).canonicalFile

    for (folder in plan.folders) {
      val renamed = folderRenames[folder.id]?.trim()?.takeIf { it.isNotEmpty() }
      val targetDirFile = if (renamed != null && !folder.isExistingFolder) {
        val cleanName = sanitizeFolderName(renamed)
        val parent = File(folder.destDir).parentFile ?: baseDestRoot
        File(parent, cleanName).canonicalFile
      } else {
        File(folder.destDir).canonicalFile
      }

      val activeMoves = folder.moves.filter { it.file.id !in excludedFileIds }
      skippedCount += (folder.moves.size - activeMoves.size)
      if (activeMoves.isEmpty()) continue

      val destError = validateDestinationDir(targetDirFile.absolutePath, allowedRoots)
      if (destError != null) {
        for (m in activeMoves) {
          failedPaths += m.sourcePath
          errors[m.sourcePath] = destError
        }
        continue
      }

      // Track the highest directory that does not yet exist so Undo can clean up newly created empty folders.
      // Created lazily on the first valid non-skipped move so failed/skipped batches never leave empty directories.
      var newlyCreatedTopDir: File? = null
      var dirReady = targetDirFile.isDirectory
      var dirCreateFailed = false

      for (move in activeMoves) {
        val srcFile = File(move.sourcePath)
        val srcPath = srcFile.toPath()
        if (!Files.exists(srcPath, LinkOption.NOFOLLOW_LINKS)) {
          val msg = "Source file no longer exists: ${srcFile.name}"
          failedPaths += move.sourcePath
          errors[move.sourcePath] = msg
          log("apply skipped missing file id=${move.file.id}: $msg")
          continue
        }
        if (!Files.isRegularFile(srcPath, LinkOption.NOFOLLOW_LINKS)) {
          val msg = "Refused non-regular file or symlink: ${srcFile.name}"
          failedPaths += move.sourcePath
          errors[move.sourcePath] = msg
          log("apply refused non-regular/symlink id=${move.file.id}: $msg")
          continue
        }

        // Skip no-op move when file is already inside targetDirFile.
        val srcParent = runCatching { srcFile.canonicalFile.parentFile }.getOrNull()
        if (srcParent != null && srcParent == targetDirFile) {
          skippedCount++
          continue
        }

        if (!dirReady) {
          if (dirCreateFailed) {
            failedPaths += move.sourcePath
            errors[move.sourcePath] = "Could not create folder ${targetDirFile.name}"
            continue
          }
          newlyCreatedTopDir = findHighestMissingDir(targetDirFile, baseDestRoot)
          if (!targetDirFile.exists() && !targetDirFile.mkdirs() && !targetDirFile.isDirectory) {
            dirCreateFailed = true
            val msg = "Could not create folder ${targetDirFile.name}"
            failedPaths += move.sourcePath
            errors[move.sourcePath] = msg
            continue
          }
          dirReady = true
        }

        val destFile = resolveCollisionFreeDest(targetDirFile, srcFile.name)
        val destPath = destFile.toPath()
        try {
          moveRegularFileNoOverwrite(srcPath, destPath)
        } catch (t: Throwable) {
          t.rethrowIfCancellationOrFatal()
          val userMsg = trawl.desktop.UserErrorMapper.toUserMessage(t, "organize_move_failed")
          failedPaths += move.sourcePath
          errors[move.sourcePath] = userMsg
          log("apply move failed id=${move.file.id}: ${t.javaClass.simpleName}")
          continue
        }

        val canonicalDest = runCatching { destFile.canonicalFile }.getOrDefault(destFile)
        val newUri = canonicalDest.toPath().toUri().toString()
        val newRelPath = computeRelativePath(canonicalDest, baseDestRoot)
        store.updateFileLocation(
          fileId = move.file.id,
          newUri = newUri,
          newRelPath = newRelPath,
          newName = canonicalDest.name,
          newMediaStoreId = Crawler.idOf(canonicalDest.toPath()),
        )
        movedIds += move.file.id
        touchedFolders += targetDirFile.absolutePath
        recordedMoves += IndexStore.StoredOrgMove(
          batchId = batchId,
          fileId = move.file.id,
          originalPath = move.sourcePath,
          destPath = canonicalDest.absolutePath,
          createdDir = newlyCreatedTopDir?.absolutePath,
        )
      }
    }

    if (recordedMoves.isEmpty()) {
      return OrganizationApplyResult(
        batchId = null,
        movedCount = 0,
        skippedCount = skippedCount,
        movedIds = emptyList(),
        failedPaths = failedPaths,
        errors = errors,
      )
    }

    val batch = IndexStore.StoredOrgBatch(
      id = batchId,
      createdAtMs = clock(),
      sourceLabel = plan.sourceLabel,
      strategy = plan.strategy.name,
      fileCount = recordedMoves.size,
      folderCount = touchedFolders.size,
      undoneAtMs = null,
    )
    store.saveOrganizationBatch(batch, recordedMoves)
    return OrganizationApplyResult(
      batchId = batchId,
      movedCount = recordedMoves.size,
      skippedCount = skippedCount,
      movedIds = movedIds,
      failedPaths = failedPaths,
      errors = errors,
    )
  }

  /** Moves [files] directly into [targetDir] using the exact same atomic move + collision safety + SQLite undo journal. */
  fun moveFilesToFolder(
    files: List<IndexedFile>,
    targetDir: String,
    allowedRoots: List<String>? = null,
  ): OrganizationApplyResult {
    val normTarget = normalizeDir(targetDir)
    val folderName = File(normTarget).name.ifBlank { normTarget }
    val moves = files.distinctBy { it.id }.map { ProposedMove(it, SmartKeepRanker.pathOf(it), null) }
    val plan = OrganizationPlan(
      sourceLabel = folderName,
      destinationRoot = File(normTarget).parent ?: normTarget,
      strategy = OrganizeStrategy.FILE_TYPE,
      folders = listOf(
        ProposedFolder(
          id = "manual:$normTarget",
          name = folderName,
          destDir = normTarget,
          isExistingFolder = File(normTarget).isDirectory,
          matchScore = null,
          moves = moves,
        ),
      ),
      untouched = emptyList(),
      tookMs = 0L,
    )
    return apply(plan, allowedRoots = allowedRoots)
  }

  /**
   * Replays an organization batch in reverse order: restores original paths (with collision safety if a new file was
   * created there), updates `IndexStore.updateFileLocation` in-place, removes newly-created folders ONLY if empty,
   * and marks `undone_at` in SQLite.
   */
  fun undo(batchId: String, allowedRoots: List<String>? = null): OrganizationUndoResult {
    val batch = store.readOrganizationBatch(batchId)
    if (batch == null) {
      return OrganizationUndoResult(
        batchId = batchId,
        restoredCount = 0,
        failedPaths = listOf(batchId),
        errors = mapOf(batchId to "Organization batch not found: $batchId"),
      )
    }
    if (batch.undoneAtMs != null) {
      return OrganizationUndoResult(
        batchId = batchId,
        restoredCount = 0,
        failedPaths = listOf(batchId),
        errors = mapOf(batchId to "Organization batch already undone: $batchId"),
      )
    }
    val moves = store.readOrganizationMoves(batchId)
    if (moves.isEmpty()) {
      return OrganizationUndoResult(
        batchId = batchId,
        restoredCount = 0,
        failedPaths = listOf(batchId),
        errors = mapOf(batchId to "Organization batch not found or empty: $batchId"),
      )
    }
    if (allowedRoots != null) {
      val outOfScope = moves.firstOrNull { m ->
        !isInsideAny(m.destPath, allowedRoots) || !isInsideAny(m.originalPath, allowedRoots)
      }
      if (outOfScope != null) {
        return OrganizationUndoResult(
          batchId = batchId,
          restoredCount = 0,
          failedPaths = listOf(batchId),
          errors = mapOf(batchId to "Undo blocked: batch touches paths outside allowed folder scope"),
        )
      }
    }

    var restored = 0
    val failedPaths = ArrayList<String>()
    val errors = LinkedHashMap<String, String>()
    val dirsToPrune = LinkedHashSet<File>()
    val topBoundaries = LinkedHashSet<String>()

    for (m in moves.asReversed()) {
      val curFile = File(m.destPath)
      val curPath = curFile.toPath()
      if (!Files.exists(curPath, LinkOption.NOFOLLOW_LINKS)) {
        val msg = "Moved file no longer exists at ${curFile.name}"
        failedPaths += m.destPath
        errors[m.destPath] = msg
        log("undo missing file id=${m.fileId}: $msg")
        continue
      }
      if (!Files.isRegularFile(curPath, LinkOption.NOFOLLOW_LINKS)) {
        val msg = "Refused non-regular file or symlink during undo: ${curFile.name}"
        failedPaths += m.destPath
        errors[m.destPath] = msg
        continue
      }

      val origFile = File(m.originalPath)
      val origParent = origFile.parentFile
      if (origParent != null && !origParent.exists()) {
        origParent.mkdirs()
      }
      val restoreTarget = if (origParent != null && origFile.exists()) {
        resolveCollisionFreeDest(origParent, origFile.name)
      } else {
        origFile
      }

      try {
        moveRegularFileNoOverwrite(curPath, restoreTarget.toPath())
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        val userMsg = trawl.desktop.UserErrorMapper.toUserMessage(t, "organize_undo_failed")
        failedPaths += m.destPath
        errors[m.destPath] = userMsg
        log("undo move failed id=${m.fileId}: ${t.javaClass.simpleName}")
        continue
      }

      val canonicalRestored = runCatching { restoreTarget.canonicalFile }.getOrDefault(restoreTarget)
      val rel = canonicalRestored.parentFile?.name?.let { "$it/" } ?: ""
      store.updateFileLocation(
        fileId = m.fileId,
        newUri = canonicalRestored.toPath().toUri().toString(),
        newRelPath = rel,
        newName = canonicalRestored.name,
        newMediaStoreId = Crawler.idOf(canonicalRestored.toPath()),
      )
      restored++
      val createdBoundary = m.createdDir?.takeIf { it.isNotBlank() }?.let {
        runCatching { File(it).canonicalFile }.getOrDefault(File(it))
      }
      if (createdBoundary != null) {
        topBoundaries += createdBoundary.path
        dirsToPrune += createdBoundary
        curFile.parentFile?.let { p ->
          val pCanon = runCatching { p.canonicalFile }.getOrDefault(p)
          if (pCanon.path == createdBoundary.path || pCanon.path.startsWith(createdBoundary.path + File.separator)) {
            dirsToPrune += pCanon
          }
        }
      }
    }

    // Remove newly created folders ONLY if completely empty (deepest first, never above recorded createdDir).
    val sortedDirs = dirsToPrune
      .distinctBy { it.path }
      .sortedByDescending { it.path.length }
    for (dir in sortedDirs) {
      removeEmptyDirsUpTo(dir, topBoundaries)
    }

    if (restored > 0 && failedPaths.isEmpty()) {
      store.markOrganizationBatchUndone(batchId, clock())
    }
    return OrganizationUndoResult(
      batchId = batchId,
      restoredCount = restored,
      failedPaths = failedPaths,
      errors = errors,
    )
  }

  // ---- Strategy planners ---------------------------------------------------------------------------------------

  private fun planSmartTopicsAndMagnet(
    files: List<IndexedFile>,
    destRoot: String,
    protectedFolders: List<String>,
    includeSensitive: Boolean,
    sourceFolderPath: String?,
    untouched: MutableList<IndexedFile>,
  ): List<ProposedFolder> {
    if (files.isEmpty()) return emptyList()
    val spaceEmbeddings = store.fileSpaceEmbeddings(files.map { it.id }, maxSegmentsPerFile = FILE_MAX_SEGMENTS)

    // 1. Folder Magnet: anisotropy-corrected CSLS-top3 hybrid matching with cohesion, kind, and margin gates.
    // Exclude ONLY the exact sourceFolderPath so already-organized child subfolders inside it (e.g. Downloads/Receipts & Invoices)
    // continue acting as live Folder Magnets on future runs!
    val profilesResult = store.desktopFolderProfiles(
      excludePrefix = sourceFolderPath,
      minFiles = MAGNET_MIN_FOLDER_FILES,
      includeSensitive = includeSensitive,
      excludeExactOnly = true,
    )
    val corpusMean = profilesResult.corpusMean
    val profiles = profilesResult.profiles.filterNot { p ->
      (p.centered && p.cohesion < MAGNET_MIN_COHESION) ||
        isTransientFolder(p.folderPath) ||
        isInsideAny(p.folderPath, protectedFolders) ||
        isSystemRoot(p.folderPath)
    }

    val useCslsMagnet = corpusMean != null && profiles.size >= 4 && profiles.all { it.centered }
    val folderHubness = if (useCslsMagnet) computeFolderHubness(profiles) else null

    val magnetBuckets = LinkedHashMap<String, Pair<IndexStore.FolderProfile, MutableList<ProposedMove>>>()
    val remaining = ArrayList<IndexedFile>(files.size)

    for (f in files) {
      val emb = spaceEmbeddings[f.id]
      if (emb != null && emb.space == IndexStore.SPACE_TEXT_VISION && profiles.isNotEmpty()) {
        val fileCoarse = IndexStore.coarseKindOf(f.kind)
        val centeredVec = if (corpusMean != null) subtractAndNormalize(emb.vector, corpusMean) else null
        val queryHubness = if (useCslsMagnet && centeredVec != null) {
          computeQueryHubness(centeredVec, profiles)
        } else 0f

        var bestProfile: IndexStore.FolderProfile? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var secondBestScore = Float.NEGATIVE_INFINITY

        for (d in profiles.indices) {
          val p = profiles[d]
          if (fileCoarse !in p.dominantCoarseKinds) continue
          val qVec = if (p.centered) (centeredVec ?: continue) else emb.vector
          if (p.centroid.size != qVec.size) continue
          val score = if (useCslsMagnet && folderHubness != null) {
            val raw = scoreAgainstProfile(qVec, p, top3Weight = 0.65f, centroidWeight = 0.35f)
            raw - MAGNET_CSLS_ALPHA * 0.5f * (queryHubness + folderHubness[d])
          } else {
            scoreAgainstProfile(qVec, p, top3Weight = 0.60f, centroidWeight = 0.40f)
          }
          if (score > bestScore) {
            secondBestScore = bestScore
            bestScore = score
            bestProfile = p
          } else if (score > secondBestScore) {
            secondBestScore = score
          }
        }

        if (bestProfile != null) {
          val effThresh = when {
            useCslsMagnet -> maxOf(MAGNET_CSLS_FLOOR, MAGNET_CSLS_P25_SCALE * bestProfile.p25Internal)
            bestProfile.centered -> maxOf(MAGNET_CENTERED_FLOOR, MAGNET_P25_SCALE * bestProfile.p25Internal)
            else -> MAGNET_THRESHOLD
          }
          val marginOk = (secondBestScore == Float.NEGATIVE_INFINITY) ||
            (bestScore - secondBestScore >= MAGNET_MIN_MARGIN)
          if (bestScore >= effThresh && marginOk) {
            val entry = magnetBuckets.getOrPut(bestProfile.folderPath) { bestProfile to ArrayList() }
            entry.second += ProposedMove(f, SmartKeepRanker.pathOf(f), bestScore.coerceIn(0f, 1f))
            continue
          }
        }
      }
      remaining += f
    }

    val result = ArrayList<ProposedFolder>()
    for ((_, pair) in magnetBuckets) {
      val (profile, moves) = pair
      val avg = moves.mapNotNull { it.matchScore }.average().toFloat()
      result += ProposedFolder(
        id = "magnet:${profile.folderPath}",
        name = profile.folderName,
        destDir = profile.folderPath,
        isExistingFolder = true,
        matchScore = avg,
        moves = moves.sortedByDescending { it.matchScore ?: 0f },
      )
    }

    // 2. Remaining files: Round-6 clustering (or linear Auto-E-Means for N > 1,500) + c-TF-IDF naming + un-embedded fallbacks.
    val clustered = clusterAndName(remaining, spaceEmbeddings, destRoot, untouched)
    val resultByDir = HashMap<String, Int>(result.size * 2)
    result.forEachIndexed { idx, pf -> resultByDir[normalizeDir(pf.destDir)] = idx }
    for (pf in clustered) {
      val normDir = normalizeDir(pf.destDir)
      val existingIdx = resultByDir[normDir]
      if (existingIdx != null) {
        val cur = result[existingIdx]
        result[existingIdx] = cur.copy(
          isExistingFolder = true,
          moves = cur.moves + pf.moves,
        )
      } else {
        resultByDir[normDir] = result.size
        result += pf
      }
    }
    result.sortWith(compareByDescending<ProposedFolder> { it.isExistingFolder }.thenByDescending { it.moves.size }.thenBy { it.name })
    return result
  }

  private fun planByEmbeddings(
    files: List<IndexedFile>,
    destRoot: String,
    untouched: MutableList<IndexedFile>,
  ): List<ProposedFolder> {
    if (files.isEmpty()) return emptyList()
    val spaceEmbeddings = store.fileSpaceEmbeddings(files.map { it.id }, maxSegmentsPerFile = FILE_MAX_SEGMENTS)
    return clusterAndName(files, spaceEmbeddings, destRoot, untouched)
      .sortedWith(compareByDescending<ProposedFolder> { it.moves.size }.thenBy { it.name })
  }

  internal data class DiscoveredCluster(
    val name: String,
    val files: List<IndexedFile>,
    val workVecs: List<FloatArray>,
    val centroid: FloatArray,
    val cohesion: Float,
    val memberScores: FloatArray,
  )

  internal data class ClusteringOutcome(
    val clusters: List<DiscoveredCluster>,
    val unembedded: List<IndexedFile>,
    val untouchedEmbedded: List<IndexedFile>,
    val workingVectorsByFileId: Map<Long, FloatArray>,
  )

  /**
   * Reusable Round-6 Zero-LLM clustering core shared by `OrganizeEngine` and `TopicsEngine`:
   * Front-Weighted Segment Pooling + Modality Isolation + Mean-Centered CSLS-SNN + Full-Body Sparse TF-IDF Hybrid
   * Fusion (`0.60 * CSLS-SNN + 0.40 * TF-IDF`) + Lance-Williams UPGMA + Stage-2 Outlier Pruning + Bigram c-TF-IDF Naming.
   */
  internal fun clusterFiles(
    files: List<IndexedFile>,
    spaceEmbeddings: Map<Long, IndexStore.FileSpaceEmbedding>,
    minClusterSize: Int = MIN_CLUSTER_SIZE,
    collectWorkingVectors: Boolean = false,
  ): ClusteringOutcome {
    val bySpace = LinkedHashMap<String, MutableList<Pair<IndexedFile, FloatArray>>>()
    val unembedded = ArrayList<IndexedFile>()
    for (f in files) {
      val emb = spaceEmbeddings[f.id]
      if (emb != null) {
        bySpace.getOrPut(emb.space) { ArrayList() }.add(f to emb.vector)
      } else {
        unembedded += f
      }
    }

    val allEmbeddedIds = bySpace.values.flatten().map { it.first.id }
    val snippets = if (allEmbeddedIds.isNotEmpty()) {
      store.indexedTextSnippetsForFiles(allEmbeddedIds, maxCharsPerFile = TFIDF_SNIPPET_MAX_CHARS)
    } else {
      emptyMap()
    }

    data class RawCluster(
      val files: List<IndexedFile>,
      val workVecs: List<FloatArray>,
      val centroid: FloatArray,
    )

    val keptClusters = ArrayList<RawCluster>()
    val untouchedEmbedded = ArrayList<IndexedFile>()
    val workingById = if (collectWorkingVectors) HashMap<Long, FloatArray>(allEmbeddedIds.size) else HashMap(0)

    // Strictly isolate modality spaces (`text_vision` vs `sound`) before mean-centering, TF-IDF fusion & UPGMA.
    for ((_, spaceItems) in bySpace) {
      if (spaceItems.size < minClusterSize) {
        spaceItems.forEach { (f, v) ->
          untouchedEmbedded += f
          if (collectWorkingVectors) workingById[f.id] = v
        }
        continue
      }

      val n = spaceItems.size
      val dim = spaceItems[0].second.size
      val batchMean = computeBatchMean(spaceItems, dim)
      val meanNorm = l2Norm(batchMean)
      val centered = n >= 4 && meanNorm in 0.20f..0.96f

      val workVecs = Array(n) { i ->
        val raw = spaceItems[i].second
        val w = if (centered) (subtractAndNormalize(raw, batchMean) ?: raw) else raw
        if (collectWorkingVectors) workingById[spaceItems[i].first.id] = w
        w
      }
      val coarseKinds = Array(n) { i -> IndexStore.coarseKindOf(spaceItems[i].first.kind) }

      // For folders with N > 600 embedded files (up to 10,000!), switch to shared Sparse Tiled Exact CSLS-SNN-UPGMA
      // (ZERO N×N matrix, ~0.2 MB at N=881, ~2.5 MB at N=10,000, matching/beating Dense purity!).
      if (n > largeNThreshold) {
        val tokenLists = Array<List<String>>(n) { i ->
          val f = spaceItems[i].first
          val raw = buildString {
            append(f.name.substringBeforeLast('.', f.name))
            val snip = snippets[f.id]
            if (!snip.isNullOrBlank()) {
              append(' ')
              append(snip.take(TFIDF_SNIPPET_MAX_CHARS))
            }
          }
          val uni = tokenize(raw)
          if (uni.isEmpty()) {
            emptyList()
          } else {
            val combined = ArrayList<String>(uni.size * 2)
            combined.addAll(uni)
            for (k in 0 until uni.size - 1) {
              if (uni[k] != uni[k + 1]) combined += "${uni[k]} ${uni[k + 1]}"
            }
            combined
          }
        }
        val sparseRes = SparseTiledCsls.cluster(
          vectors = workVecs,
          coarseKinds = coarseKinds,
          tokenLists = tokenLists,
          config = SparseTiledCsls.VectorConfig(
            minClusterSize = minClusterSize,
            minTfIdfFiles = TFIDF_MIN_TEXT_FILES,
          ),
          alreadyCentered = centered,
        )
        for (idxs in sparseRes.clusters) {
          val finalVecs = idxs.map { workVecs[it] }
          val finalCentroid = computeUnitCentroid(finalVecs, dim) ?: continue
          keptClusters += RawCluster(
            files = idxs.map { spaceItems[it].first },
            workVecs = finalVecs,
            centroid = finalCentroid,
          )
        }
        for (idx in sparseRes.untouched) untouchedEmbedded += spaceItems[idx].first
        continue
      }

      // Pure-Kotlin pairwise centered cosine + CSLS-SNN hubness correction when centered & N >= 8.
      val useCslsSnn = centered && n >= 8
      val cos = FloatArray(n * n)
      for (i in 0 until n) {
        val vi = workVecs[i]
        for (j in i + 1 until n) {
          val vj = workVecs[j]
          val rawSim = if (vi.size == vj.size) SimilarPhotoScanner.dot(vi, vj) else -1f
          cos[i * n + j] = rawSim
          cos[j * n + i] = rawSim
        }
      }

      val semanticSim = FloatArray(n * n)
      if (useCslsSnn) {
        // Keep neighborhood strictly local (<= n/3, capped at 7) so small folders (8..20 files) never saturate SNN Jaccard.
        val k = minOf(CSLS_SNN_K, maxOf(2, n / 3))
        val rK = FloatArray(n)
        val nbSets = Array(n) { IntArray(k + 1) }
        val topIdx = IntArray(k)
        val topVal = FloatArray(k)

        for (i in 0 until n) {
          topVal.fill(Float.NEGATIVE_INFINITY)
          topIdx.fill(-1)
          val row = i * n
          for (j in 0 until n) {
            if (j == i) continue
            val v = cos[row + j]
            if (v > topVal[k - 1]) {
              var pos = k - 1
              while (pos > 0 && v > topVal[pos - 1]) {
                topVal[pos] = topVal[pos - 1]
                topIdx[pos] = topIdx[pos - 1]
                pos--
              }
              topVal[pos] = v
              topIdx[pos] = j
            }
          }
          var sumTop = 0f
          val setArr = nbSets[i]
          for (m in 0 until k) {
            sumTop += topVal[m]
            setArr[m] = topIdx[m]
          }
          rK[i] = sumTop / k.toFloat()
          setArr[k] = i
          setArr.sort()
        }

        val medR = medianOf(rK)
        for (i in 0 until n) {
          val row = i * n
          val setI = nbSets[i]
          val rI = rK[i]
          for (j in i + 1 until n) {
            val c = cos[row + j]
            val csls = if (c <= 0f) c else 0.60f * c + 0.40f * (c - 0.5f * (rI + rK[j]) + medR)
            val inter = sortedIntersectionSize(setI, nbSets[j])
            val union = setI.size + nbSets[j].size - inter
            val snn = if (union > 0) inter.toFloat() / union.toFloat() else 0f
            val s = 0.80f * csls + 0.20f * snn
            semanticSim[row + j] = s
            semanticSim[j * n + i] = s
          }
        }
      } else {
        System.arraycopy(cos, 0, semanticSim, 0, cos.size)
      }

      // Full-Body Sparse TF-IDF Hybrid Fusion (`0.60 * CSLS-SNN + 0.40 * TF-IDF`) when centered & >= 6 files carry text tokens.
      val tfidfResult = if (centered) computeSparseTfIdfCosine(spaceItems.map { it.first }, snippets) else null
      val useTfIdfHybrid = tfidfResult != null && tfidfResult.filesWithTokens >= TFIDF_MIN_TEXT_FILES
      val tfidfSim = if (useTfIdfHybrid) tfidfResult.simMatrix else null

      val sim = FloatArray(n * n)
      for (i in 0 until n) {
        val ki = coarseKinds[i]
        val row = i * n
        for (j in i + 1 until n) {
          val base = if (tfidfSim != null) {
            0.60f * semanticSim[row + j] + 0.40f * tfidfSim[row + j]
          } else {
            semanticSim[row + j]
          }
          val s = base - (if (ki != coarseKinds[j]) KIND_MISMATCH_PENALTY else 0f)
          sim[row + j] = s
          sim[j * n + i] = s
        }
      }

      val active = BooleanArray(n) { true }
      val sizes = IntArray(n) { 1 }
      val members = Array(n) { i -> ArrayList<Int>(4).apply { add(i) } }
      val mergeThreshold = when {
        useTfIdfHybrid -> UPGMA_HYBRID_THRESHOLD
        useCslsSnn -> UPGMA_CSLS_SNN_THRESHOLD
        centered -> UPGMA_CENTERED_THRESHOLD
        else -> CLUSTER_THRESHOLD
      }

      while (true) {
        var bestA = -1
        var bestB = -1
        var bestSim = Float.NEGATIVE_INFINITY
        for (i in 0 until n) {
          if (!active[i]) continue
          val row = i * n
          for (j in i + 1 until n) {
            if (!active[j]) continue
            val s = sim[row + j]
            if (s > bestSim) {
              bestSim = s
              bestA = i
              bestB = j
            }
          }
        }
        if (bestA < 0 || bestSim < mergeThreshold) break

        val sa = sizes[bestA]
        val sb = sizes[bestB]
        val sab = sa + sb
        val rowA = bestA * n
        val rowB = bestB * n
        for (k in 0 until n) {
          if (!active[k] || k == bestA || k == bestB) continue
          val updated = (sa * sim[rowA + k] + sb * sim[rowB + k]) / sab.toFloat()
          sim[rowA + k] = updated
          sim[k * n + bestA] = updated
        }
        members[bestA].addAll(members[bestB])
        members[bestB].clear()
        sizes[bestA] = sab
        active[bestB] = false
      }

      // Stage-2 member outlier pruning (when mean-centered) + singleton cleanup.
      val pruneThreshold = if (useCslsSnn || useTfIdfHybrid) MEMBER_OUTLIER_CSLS_THRESHOLD else MEMBER_OUTLIER_THRESHOLD
      for (i in 0 until n) {
        if (!active[i]) continue
        val idxs = members[i]
        if (idxs.size < minClusterSize) {
          idxs.forEach { untouchedEmbedded += spaceItems[it].first }
          continue
        }
        val initialCentroid = computeUnitCentroid(idxs.map { workVecs[it] }, dim)
        if (initialCentroid == null) {
          idxs.forEach { untouchedEmbedded += spaceItems[it].first }
          continue
        }
        val keptIdxs = if (centered && idxs.size >= 3) {
          val kept = ArrayList<Int>(idxs.size)
          for (idx in idxs) {
            if (SimilarPhotoScanner.dot(workVecs[idx], initialCentroid) >= pruneThreshold) {
              kept += idx
            } else {
              untouchedEmbedded += spaceItems[idx].first
            }
          }
          kept
        } else if (centered && idxs.size == 2 && cos[idxs[0] * n + idxs[1]] < pruneThreshold) {
          idxs.forEach { untouchedEmbedded += spaceItems[it].first }
          emptyList()
        } else {
          idxs
        }

        if (keptIdxs.size < minClusterSize) {
          keptIdxs.forEach { untouchedEmbedded += spaceItems[it].first }
          continue
        }
        val finalVecs = keptIdxs.map { workVecs[it] }
        val finalCentroid = computeUnitCentroid(finalVecs, dim) ?: initialCentroid
        keptClusters += RawCluster(
          files = keptIdxs.map { spaceItems[it].first },
          workVecs = finalVecs,
          centroid = finalCentroid,
        )
      }
    }

    if (keptClusters.isEmpty()) {
      return ClusteringOutcome(emptyList(), unembedded, untouchedEmbedded, workingById)
    }

    val rawNames = nameClustersByCTfIdf(keptClusters.map { it.files }, snippets)
    val byKey = LinkedHashMap<String, MutableList<Pair<String, RawCluster>>>()
    for (idx in keptClusters.indices) {
      val baseName = sanitizeFolderName(rawNames[idx])
      byKey.getOrPut(baseName.lowercase(Locale.ROOT)) { ArrayList() } += baseName to keptClusters[idx]
    }
    val named = byKey.values.map { group ->
      val displayName = group.first().first
      if (group.size == 1) {
        val fc = group[0].second
        val scores = FloatArray(fc.workVecs.size) { m -> SimilarPhotoScanner.dot(fc.workVecs[m], fc.centroid).coerceIn(0f, 1f) }
        val coh = if (scores.isNotEmpty()) scores.average().toFloat() else 0f
        DiscoveredCluster(displayName, fc.files, fc.workVecs, fc.centroid, coh, scores)
      } else {
        val totalCount = group.sumOf { it.second.files.size }
        val mergedFiles = ArrayList<IndexedFile>(totalCount)
        val mergedVecs = ArrayList<FloatArray>(totalCount)
        val mergedScores = FloatArray(totalCount)
        var cursor = 0
        var weightedCohSum = 0.0
        val largestFc = group.maxBy { it.second.files.size }.second
        for ((_, fc) in group) {
          mergedFiles += fc.files
          mergedVecs += fc.workVecs
          var subSum = 0.0
          for (m in fc.workVecs.indices) {
            // Compute each file's score against its OWN native-space sub-cluster centroid (safe across 512-D + 768-D merges).
            val s = SimilarPhotoScanner.dot(fc.workVecs[m], fc.centroid).coerceIn(0f, 1f)
            mergedScores[cursor++] = s
            subSum += s
          }
          weightedCohSum += subSum
        }
        val dim = largestFc.centroid.size
        val sameDim = mergedVecs.all { it.size == dim }
        val mergedCentroid = if (sameDim) {
          computeUnitCentroid(mergedVecs, dim) ?: largestFc.centroid
        } else {
          largestFc.centroid
        }
        val coh = if (totalCount > 0) (weightedCohSum / totalCount).toFloat().coerceIn(0f, 1f) else 0f
        DiscoveredCluster(displayName, mergedFiles, mergedVecs, mergedCentroid, coh, mergedScores)
      }
    }
    return ClusteringOutcome(named, unembedded, untouchedEmbedded, workingById)
  }

  private fun clusterAndName(
    files: List<IndexedFile>,
    spaceEmbeddings: Map<Long, IndexStore.FileSpaceEmbedding>,
    destRoot: String,
    untouched: MutableList<IndexedFile>,
  ): List<ProposedFolder> {
    val outcome = clusterFiles(files, spaceEmbeddings, minClusterSize = MIN_CLUSTER_SIZE, collectWorkingVectors = false)
    untouched += outcome.untouchedEmbedded

    val out = ArrayList<ProposedFolder>(outcome.clusters.size + 2)

    outcome.clusters.forEachIndexed { idx, fc ->
      val moves = fc.files.mapIndexed { mIdx, f ->
        val score = fc.memberScores.getOrElse(mIdx) { fc.cohesion }
        ProposedMove(f, SmartKeepRanker.pathOf(f), score)
      }
      val destFile = File(destRoot, fc.name)
      out += ProposedFolder(
        id = "cluster:$idx:${fc.name}",
        name = fc.name,
        destDir = destFile.absolutePath,
        isExistingFolder = destFile.isDirectory,
        matchScore = fc.cohesion,
        moves = moves,
      )
    }

    // Un-embedded fallbacks: group >= 2 WhatsApp media, Screenshots, Installers, or Archives cleanly.
    if (outcome.unembedded.isNotEmpty()) {
      val waFiles = ArrayList<IndexedFile>()
      val shotFiles = ArrayList<IndexedFile>()
      val installerFiles = ArrayList<IndexedFile>()
      val archiveFiles = ArrayList<IndexedFile>()
      for (f in outcome.unembedded) {
        val ext = f.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        when {
          f.name.startsWith("WhatsApp ", ignoreCase = true) -> waFiles += f
          f.kind == FileKind.SCREENSHOT -> shotFiles += f
          ext in INSTALLER_EXTS -> installerFiles += f
          ext in ARCHIVE_EXTS -> archiveFiles += f
          else -> untouched += f
        }
      }
      fun emitUnembeddedBucket(idPrefix: String, baseName: String, bucket: List<IndexedFile>) {
        if (bucket.size < MIN_CLUSTER_SIZE) {
          untouched += bucket
          return
        }
        val existingIdx = out.indexOfFirst { it.name.equals(baseName, ignoreCase = true) }
        val newMoves = bucket.map { ProposedMove(it, SmartKeepRanker.pathOf(it), null) }
        if (existingIdx >= 0) {
          val cur = out[existingIdx]
          out[existingIdx] = cur.copy(moves = cur.moves + newMoves)
          return
        }
        val dirFile = File(destRoot, baseName)
        out += ProposedFolder(
          id = "$idPrefix:$baseName",
          name = baseName,
          destDir = dirFile.absolutePath,
          isExistingFolder = dirFile.isDirectory,
          matchScore = null,
          moves = newMoves,
        )
      }
      emitUnembeddedBucket("fallback-shots", "Screenshots", shotFiles)
      emitUnembeddedBucket("fallback-wa", "WhatsApp Media", waFiles)
      emitUnembeddedBucket("fallback-installers", "Installers", installerFiles)
      emitUnembeddedBucket("fallback-archives", "Archives", archiveFiles)
    }

    return out
  }

  private data class SparseTfIdfResult(
    val simMatrix: FloatArray,
    val filesWithTokens: Int,
  )

  /**
   * Pure-Kotlin sparse sublinear TF-IDF cosine (unigrams + bigrams, `min_df = 2`, inverted-index accumulation)
   * over filename stem + compact body snippets (`<= 900` chars). Runs in `< 15 ms` for `N <= 500`.
   */
  private fun computeSparseTfIdfCosine(
    files: List<IndexedFile>,
    snippets: Map<Long, String>,
  ): SparseTfIdfResult {
    val n = files.size
    val sim = FloatArray(n * n)
    if (n < 2) return SparseTfIdfResult(sim, 0)

    val perDocCounts = Array<HashMap<String, Int>>(n) { HashMap() }
    val df = HashMap<String, Int>()
    var filesWithTokens = 0

    for (i in 0 until n) {
      val f = files[i]
      val counts = perDocCounts[i]
      val stemToks = tokenize(f.name.substringBeforeLast('.', f.name))
      for (tok in stemToks) counts[tok] = (counts[tok] ?: 0) + 2
      for (k in 0 until stemToks.size - 1) {
        if (stemToks[k] != stemToks[k + 1]) {
          val bi = "${stemToks[k]} ${stemToks[k + 1]}"
          counts[bi] = (counts[bi] ?: 0) + 2
        }
      }
      val snip = snippets[f.id]
      if (!snip.isNullOrBlank()) {
        val bodyToks = tokenize(snip)
        for (tok in bodyToks) counts[tok] = (counts[tok] ?: 0) + 1
        for (k in 0 until bodyToks.size - 1) {
          if (bodyToks[k] != bodyToks[k + 1]) {
            val bi = "${bodyToks[k]} ${bodyToks[k + 1]}"
            counts[bi] = (counts[bi] ?: 0) + 1
          }
        }
      }
      if (counts.isNotEmpty()) {
        filesWithTokens++
        for (term in counts.keys) df[term] = (df[term] ?: 0) + 1
      }
    }

    if (filesWithTokens < TFIDF_MIN_TEXT_FILES) return SparseTfIdfResult(sim, filesWithTokens)

    // Build L2-normalized sparse TF-IDF weights and inverted postings for terms with df >= 2.
    val postings = HashMap<String, ArrayList<Pair<Int, Float>>>()
    for (i in 0 until n) {
      val counts = perDocCounts[i]
      if (counts.isEmpty()) continue
      val keptTerms = ArrayList<Pair<String, Double>>(counts.size)
      var normSq = 0.0
      for ((term, tf) in counts) {
        val docFreq = df[term] ?: 0
        if (docFreq < 2) continue
        val subTf = 1.0 + ln(tf.toDouble())
        val idf = ln((n.toDouble() + 1.0) / (docFreq.toDouble() + 1.0)) + 1.0
        val w = subTf * idf
        keptTerms += term to w
        normSq += w * w
      }
      if (normSq <= 1e-12) continue
      val invNorm = 1.0 / kotlin.math.sqrt(normSq)
      for ((term, w) in keptTerms) {
        postings.getOrPut(term) { ArrayList() }.add(i to (w * invNorm).toFloat())
      }
    }

    // Accumulate pairwise sparse dot products only across co-occurring postings (cap ultra-common postings at N).
    for ((_, list) in postings) {
      val sz = list.size
      if (sz < 2) continue
      for (a in 0 until sz) {
        val (docA, wA) = list[a]
        val rowA = docA * n
        for (b in a + 1 until sz) {
          val (docB, wB) = list[b]
          val prod = wA * wB
          sim[rowA + docB] += prod
          sim[docB * n + docA] += prod
        }
      }
    }
    return SparseTfIdfResult(sim, filesWithTokens)
  }

  private fun planByFileType(files: List<IndexedFile>, destRoot: String): List<ProposedFolder> {
    val grouped = LinkedHashMap<String, MutableList<ProposedMove>>()
    for (f in files) {
      val bucket = fileTypeFolderName(f.kind)
      grouped.getOrPut(bucket) { ArrayList() }.add(ProposedMove(f, SmartKeepRanker.pathOf(f), null))
    }
    return grouped.entries.map { (name, moves) ->
      val dir = File(destRoot, name).absolutePath
      ProposedFolder(
        id = "type:$name",
        name = name,
        destDir = dir,
        isExistingFolder = File(dir).isDirectory,
        matchScore = null,
        moves = moves,
      )
    }.sortedByDescending { it.moves.size }
  }

  private fun planByYearMonth(files: List<IndexedFile>, destRoot: String): List<ProposedFolder> {
    val grouped = LinkedHashMap<String, MutableList<ProposedMove>>()
    for (f in files) {
      val ym = yearMonthOf(f)
      grouped.getOrPut(ym) { ArrayList() }.add(ProposedMove(f, SmartKeepRanker.pathOf(f), null))
    }
    return grouped.entries.map { (ym, moves) ->
      val dir = File(destRoot, ym).absolutePath
      ProposedFolder(
        id = "date:$ym",
        name = ym,
        destDir = dir,
        isExistingFolder = File(dir).isDirectory,
        matchScore = null,
        moves = moves,
      )
    }.sortedByDescending { it.name }
  }

  private fun planByTypeAndDate(files: List<IndexedFile>, destRoot: String): List<ProposedFolder> {
    val grouped = LinkedHashMap<String, MutableList<ProposedMove>>()
    for (f in files) {
      val typeFolder = fileTypeShortFolderName(f.kind)
      val ym = yearMonthOf(f)
      val key = "$typeFolder/$ym"
      grouped.getOrPut(key) { ArrayList() }.add(ProposedMove(f, SmartKeepRanker.pathOf(f), null))
    }
    return grouped.entries.map { (rel, moves) ->
      val dir = File(destRoot, rel).absolutePath
      ProposedFolder(
        id = "type-date:$rel",
        name = rel,
        destDir = dir,
        isExistingFolder = File(dir).isDirectory,
        matchScore = null,
        moves = moves,
      )
    }.sortedWith(compareByDescending<ProposedFolder> { it.moves.size }.thenBy { it.name })
  }

  // ---- Vector & c-TF-IDF helpers -------------------------------------------------------------------------------

  private fun scoreAgainstProfile(
    qVec: FloatArray,
    profile: IndexStore.FolderProfile,
    top3Weight: Float = 0.65f,
    centroidWeight: Float = 0.35f,
  ): Float {
    val centroidSim = SimilarPhotoScanner.dot(qVec, profile.centroid)
    if (profile.exemplars.size < 3) return centroidSim
    var top1 = Float.NEGATIVE_INFINITY
    var top2 = Float.NEGATIVE_INFINITY
    var top3 = Float.NEGATIVE_INFINITY
    for (ex in profile.exemplars) {
      if (ex.size != qVec.size) continue
      val d = SimilarPhotoScanner.dot(qVec, ex)
      when {
        d > top1 -> { top3 = top2; top2 = top1; top1 = d }
        d > top2 -> { top3 = top2; top2 = d }
        d > top3 -> { top3 = d }
      }
    }
    if (top3 == Float.NEGATIVE_INFINITY) return centroidSim
    val top3Mean = (top1 + top2 + top3) / 3f
    return top3Weight * top3Mean + centroidWeight * centroidSim
  }

  private fun computeFolderHubness(profiles: List<IndexStore.FolderProfile>): FloatArray {
    val m = profiles.size
    val k = minOf(MAGNET_HUBNESS_K, m - 1).coerceAtLeast(1)
    val hub = FloatArray(m)
    val top = FloatArray(k)
    for (i in 0 until m) {
      top.fill(Float.NEGATIVE_INFINITY)
      val ci = profiles[i].centroid
      for (j in 0 until m) {
        if (i == j) continue
        val cj = profiles[j].centroid
        if (ci.size != cj.size) continue
        val d = SimilarPhotoScanner.dot(ci, cj)
        if (d > top[k - 1]) {
          var pos = k - 1
          while (pos > 0 && d > top[pos - 1]) {
            top[pos] = top[pos - 1]
            pos--
          }
          top[pos] = d
        }
      }
      var sum = 0f
      var cnt = 0
      for (v in top) {
        if (v > Float.NEGATIVE_INFINITY) { sum += v; cnt++ }
      }
      hub[i] = if (cnt > 0) sum / cnt.toFloat() else 0f
    }
    return hub
  }

  private fun computeQueryHubness(qVec: FloatArray, profiles: List<IndexStore.FolderProfile>): Float {
    val k = minOf(MAGNET_HUBNESS_K, profiles.size).coerceAtLeast(1)
    val top = FloatArray(k) { Float.NEGATIVE_INFINITY }
    for (p in profiles) {
      if (p.centroid.size != qVec.size) continue
      val d = SimilarPhotoScanner.dot(qVec, p.centroid)
      if (d > top[k - 1]) {
        var pos = k - 1
        while (pos > 0 && d > top[pos - 1]) {
          top[pos] = top[pos - 1]
          pos--
        }
        top[pos] = d
      }
    }
    var sum = 0f
    var cnt = 0
    for (v in top) {
      if (v > Float.NEGATIVE_INFINITY) { sum += v; cnt++ }
    }
    return if (cnt > 0) sum / cnt.toFloat() else 0f
  }

  private fun medianOf(values: FloatArray): Float {
    if (values.isEmpty()) return 0f
    val copy = values.copyOf().also { it.sort() }
    val mid = copy.size / 2
    return if (copy.size % 2 == 1) copy[mid] else 0.5f * (copy[mid - 1] + copy[mid])
  }

  private fun sortedIntersectionSize(a: IntArray, b: IntArray): Int {
    var i = 0
    var j = 0
    var count = 0
    while (i < a.size && j < b.size) {
      val va = a[i]
      val vb = b[j]
      when {
        va == vb -> { count++; i++; j++ }
        va < vb -> i++
        else -> j++
      }
    }
    return count
  }

  private fun computeBatchMean(items: List<Pair<IndexedFile, FloatArray>>, dim: Int): FloatArray {
    val sum = DoubleArray(dim)
    var count = 0
    for ((_, v) in items) {
      if (v.size != dim) continue
      for (i in 0 until dim) sum[i] += v[i].toDouble()
      count++
    }
    val denom = count.coerceAtLeast(1)
    return FloatArray(dim) { (sum[it] / denom).toFloat() }
  }

  private fun computeUnitCentroid(vecs: List<FloatArray>, dim: Int): FloatArray? {
    if (vecs.isEmpty()) return null
    val sum = DoubleArray(dim)
    var count = 0
    for (v in vecs) {
      if (v.size != dim) continue
      for (i in 0 until dim) sum[i] += v[i].toDouble()
      count++
    }
    if (count == 0) return null
    return normalizeUnit(FloatArray(dim) { (sum[it] / count).toFloat() })
  }

  private fun l2Norm(vec: FloatArray): Float {
    var sumSq = 0.0
    for (v in vec) sumSq += v.toDouble() * v.toDouble()
    return kotlin.math.sqrt(sumSq).toFloat()
  }

  private fun subtractAndNormalize(vec: FloatArray, mean: FloatArray): FloatArray? {
    if (vec.size != mean.size) return null
    return normalizeUnit(FloatArray(vec.size) { vec[it] - mean[it] })
  }

  companion object {
    const val MAGNET_THRESHOLD = 0.85f
    const val MAGNET_CENTERED_FLOOR = 0.60f
    const val MAGNET_P25_SCALE = 0.90f
    const val MAGNET_CSLS_FLOOR = 0.52f
    const val MAGNET_CSLS_P25_SCALE = 0.85f
    const val MAGNET_CSLS_ALPHA = 0.35f
    const val MAGNET_HUBNESS_K = 3
    const val MAGNET_MIN_COHESION = 0.35f
    const val MAGNET_MIN_MARGIN = 0.05f
    const val MAGNET_MIN_FOLDER_FILES = 4
    const val CLUSTER_THRESHOLD = 0.78f
    const val UPGMA_CENTERED_THRESHOLD = 0.22f
    const val UPGMA_CSLS_SNN_THRESHOLD = 0.18f
    const val UPGMA_HYBRID_THRESHOLD = 0.16f
    const val TFIDF_SNIPPET_MAX_CHARS = 900
    const val TFIDF_MIN_TEXT_FILES = 6
    const val CSLS_SNN_K = 7
    const val KIND_MISMATCH_PENALTY = 0.14f
    const val MEMBER_OUTLIER_THRESHOLD = 0.28f
    const val MEMBER_OUTLIER_CSLS_THRESHOLD = 0.26f
    const val MIN_CLUSTER_SIZE = 2
    const val FILE_MAX_SEGMENTS = 8
    const val LARGE_N_THRESHOLD = 600

    private val INSTALLER_EXTS = setOf("dmg", "pkg", "msi", "exe", "deb", "rpm", "appimage", "apk", "xapk", "iso")
    private val ARCHIVE_EXTS = setOf("zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar")

    private val YEAR_MONTH_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM", Locale.ROOT).withZone(ZoneOffset.UTC)
    private val PRETTY_MONTH_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH).withZone(ZoneOffset.UTC)
    private val CAMEL_BOUNDARY_RE = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
    private val TOKEN_SPLIT_RE = Regex("[^\\p{L}\\p{N}]+")
    private val DIGITS_ONLY_RE = Regex("^\\d+$")
    private val WA_CODE_RE = Regex("^wa\\d+$")
    private val HEX_HASH_RE = Regex("^(?=[0-9a-f]*\\d)[0-9a-f]{4,}$")
    private val TRIPLE_CHAR_RE = Regex("(.)\\1\\1")
    private val CONSONANT_RUN_5_RE = Regex("[bcdfghjklmnpqrstvwxz]{5,}")
    private val CONSONANT_Y_RUN_4_RE = Regex("[bcdfghjklmnpqrstvwxyz]{4,}")
    private val RARE_CODE_END_RE = Regex("y[bcdfghjklmnpqrstvwxz]{2}$")
    private val RARE_CODE_BIGRAM_RE = Regex("(yg|gx|xq|qx|zx|xz|vx|xv|jx|xj|jq|qj|zq|qz|fq|qf|kq|qk|vq|qv|wq|qw|bq|qb|pq|qp|dq|qd)")
    private val INVALID_FS_CHARS_RE = Regex("""[/\\:*?"<>|\u0000-\u001F]+""")

    private val MEDIA_KINDS = setOf(FileKind.VIDEO, FileKind.AUDIO, FileKind.IMAGE, FileKind.SCREENSHOT)
    private val ALLOWED_TWO_CHAR = setOf("ai", "cv")
    private val KNOWN_ACRONYMS = setOf(
      "adgm", "kyc", "aml", "ctf", "cv", "ai", "uat", "sow", "pdf", "ugx", "usd",
      "eur", "gbp", "kes", "rwf", "tzs", "ura", "nda", "llm", "ocr", "mcp", "sdk",
      "api", "cli", "sql", "csv", "rag", "asr", "tts",
    )

    private val TRANSIENT_FOLDERS = setOf(
      "downloads", "desktop", "trash", "tmp", "temp", "cache", "caches",
      "whatsapp", "whatsapp images", "whatsapp documents", "screenshots",
    )

    private val STOPWORDS = setOf(
      "the", "and", "for", "with", "that", "this", "from", "are", "was", "were", "have", "has", "had",
      "but", "not", "you", "your", "our", "all", "can", "will", "into", "out", "about", "more", "than",
      "when", "what", "which", "who", "how", "why", "its", "their", "them", "they", "there", "here",
      "been", "being", "also", "just", "only", "very", "some", "any", "each", "other", "such", "over",
      "under", "between", "through", "during", "before", "after", "above", "below", "same", "these",
      "those", "pdf", "jpg", "jpeg", "png", "heic", "heif", "webp", "avif", "gif", "bmp", "tiff",
      "docx", "doc", "xlsx", "pptx", "txt", "csv", "zip", "rar", "dmg", "pkg", "exe", "iso",
      "mp4", "mov", "m4a", "mp3", "wav", "img", "dsc", "pxl", "mvimg", "vid", "aud", "scan",
      "screenshot", "screen", "shot", "photo", "image", "picture", "file", "files", "document", "documents", "copy",
      "final", "draft", "untitled", "new", "page", "pages", "http", "https", "www", "com", "org", "net",
      "gmail", "download", "downloads", "attachment", "attachments", "whatsapp", "wa0", "signed",
      "version", "ver", "rev", "inbox", "desktop", "folder", "unknown", "default", "temp", "tmp",
      "backup", "old", "edit", "edited", "resized", "compressed",
      // Form, status, transcript & boilerplate filler
      "please", "list", "anticipated", "yeah", "okay", "hello", "invalid", "fail", "failed", "pass", "passed",
      "true", "false", "null", "error", "status", "value", "values", "total", "date", "name", "names",
      "item", "items", "section", "table", "click", "form", "sheet", "template", "limited", "ltd", "inc", "llc",
      "user", "full", "output", "meta", "data", "text", "part", "type", "info", "summary", "review",
      "test", "tests", "check", "lesson", "learning", "objectives", "response", "responses", "official",
      "music", "show", "clip", "clips", "recording", "recordings", "video", "videos", "audio",
      "balance", "amount", "number", "note", "notes", "dear", "regards", "thank", "thanks", "sincerely",
      "attached", "kindly", "using", "used", "make", "made", "need", "needs", "should", "would", "could",
      "must", "without", "within", "sample", "example", "blank", "none", "misc", "general",
      // Months & weekdays
      "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
      "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
      "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
      "mon", "tue", "wed", "thu", "fri", "sat", "sun",
    )

    private data class DomainArchetype(
      val name: String,
      val keywords: Set<String>,
    ) {
      val blockedStems: Set<String> = buildSet {
        name.lowercase(Locale.ROOT).split(TOKEN_SPLIT_RE).filter { it.isNotBlank() }.forEach { add(simpleStem(it)) }
        keywords.forEach { add(simpleStem(it)) }
      }
    }

    private val DOMAIN_ARCHETYPES: List<DomainArchetype> = listOf(
      DomainArchetype(
        name = "Receipts & Invoices",
        keywords = setOf("receipt", "receipts", "invoice", "invoices", "payment", "payments", "billing", "paid", "subtotal", "vat", "tax"),
      ),
      DomainArchetype(
        name = "Travel & Bookings",
        keywords = setOf(
          "boarding", "flight", "flights", "ticket", "tickets", "hotel", "hotels", "booking", "bookings",
          "itinerary", "evisa", "visa", "passport", "agoda", "airlines", "airline", "trip", "destinations", "travel", "airport",
        ),
      ),
      DomainArchetype(
        name = "Official Letters",
        keywords = setOf("letter", "letters", "embassy", "employer", "employment", "introduction", "reference", "signed"),
      ),
      DomainArchetype(
        name = "CVs & Profiles",
        keywords = setOf("resume", "resumes", "cv", "cover", "speaker", "profile", "profiles", "abstract", "bio", "curriculum", "vitae", "applicant", "candidate"),
      ),
      DomainArchetype(
        name = "Legal & Governance",
        keywords = setOf(
          "adgm", "articles", "incorporation", "resolution", "resolutions", "agreement", "agreements", "contract", "contracts",
          "nda", "policy", "policies", "aml", "ctf", "compliance", "legal", "counsel", "terms", "shareholder", "shareholders",
          "consent", "kyc", "sow", "franchise", "certificate", "certificates",
        ),
      ),
      DomainArchetype(
        name = "Banking & Financing",
        keywords = setOf("statement", "statements", "account", "accounts", "bank", "banking", "transaction", "transactions", "transfer", "remittance", "financing", "loan", "export", "valuation", "credit", "debit"),
      ),
      DomainArchetype(
        name = "AI & Model Evals",
        keywords = setOf("gemma", "tinyaya", "medgemma", "rubrics", "rubric", "eval", "evals", "benchmark", "benchmarks", "openvoice", "nvidia", "model", "models", "dataset", "datasets", "training", "lora", "rag"),
      ),
    )

    internal val ALL_ARCHETYPE_KEYWORDS: Set<String> = DOMAIN_ARCHETYPES.flatMap { it.keywords }.toSet()

    internal fun simpleStem(word: String): String {
      val w = word.lowercase(Locale.ROOT)
      return when {
        w.length > 4 && w.endsWith("ies") -> w.dropLast(3) + "y"
        w.length > 4 && (w.endsWith("sses") || w.endsWith("shes") || w.endsWith("ches") || w.endsWith("xes")) -> w.dropLast(2)
        w.length > 3 && w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us") && !w.endsWith("is") -> w.dropLast(1)
        else -> w
      }
    }

    internal fun looksLikeIdOrGibberish(rawToken: String): Boolean {
      val tok = rawToken.lowercase(Locale.ROOT)
      if (tok in KNOWN_ACRONYMS || tok in ALL_ARCHETYPE_KEYWORDS) return false
      if (tok.length !in 3..24) return tok !in ALLOWED_TWO_CHAR
      if (DIGITS_ONLY_RE.matches(tok) || WA_CODE_RE.matches(tok) || HEX_HASH_RE.matches(tok)) return true
      if (TRIPLE_CHAR_RE.containsMatchIn(tok)) return true
      var hasLetter = false
      var hasDigit = false
      for (c in tok) {
        if (c.isLetter()) hasLetter = true
        else if (c.isDigit()) hasDigit = true
      }
      if (hasLetter && hasDigit) return true

      // Vowel-ratio and consonant-run heuristics strictly for ASCII words (preserve non-Latin scripts cleanly)
      if (tok.all { it in 'a'..'z' }) {
        if (CONSONANT_RUN_5_RE.containsMatchIn(tok)) return true
        var vowels = 0
        for (c in tok) {
          if (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y') vowels++
        }
        if (tok.length >= 4 && vowels == 0) return true
        if (tok.length >= 8 && vowels.toDouble() / tok.length.toDouble() < 0.18) return true
        // Reject random invoice/customer codes (e.g. Stripe "EDOIGYGN") even when vowel count looks normal
        val allUpper = rawToken.length >= 6 && rawToken.all { it in 'A'..'Z' }
        if (allUpper && (CONSONANT_Y_RUN_4_RE.containsMatchIn(tok) || RARE_CODE_BIGRAM_RE.containsMatchIn(tok))) return true
        if (tok.length >= 6 && CONSONANT_Y_RUN_4_RE.containsMatchIn(tok) && (RARE_CODE_BIGRAM_RE.containsMatchIn(tok) || RARE_CODE_END_RE.containsMatchIn(tok))) return true
      }
      return false
    }

    internal fun nameClustersByCTfIdf(
      clusters: List<List<IndexedFile>>,
      snippets: Map<Long, String>,
    ): List<String> {
      val nClusters = clusters.size
      if (nClusters == 0) return emptyList()

      val weightedTfPerCluster = ArrayList<HashMap<String, Double>>(nClusters)
      val fileHitsPerCluster = ArrayList<HashMap<String, Int>>(nClusters)
      val fnFileHitsPerCluster = ArrayList<HashMap<String, Int>>(nClusters)
      val docFreq = HashMap<String, Int>()
      val pureMediaFlag = BooleanArray(nClusters)

      fun recordFileTerms(
        weightedTf: HashMap<String, Double>,
        fileHits: HashMap<String, Int>,
        seenInFile: HashSet<String>,
        tokens: List<String>,
        uniWeight: Double,
        biWeight: Double,
        fnHits: HashMap<String, Int>? = null,
        seenFnInFile: HashSet<String>? = null,
      ) {
        val localCounts = HashMap<String, Int>()
        for (tok in tokens) {
          val c = (localCounts[tok] ?: 0) + 1
          if (c <= 2) {
            localCounts[tok] = c
            weightedTf[tok] = (weightedTf[tok] ?: 0.0) + uniWeight
          }
          if (seenInFile.add(tok)) fileHits[tok] = (fileHits[tok] ?: 0) + 1
          if (fnHits != null && seenFnInFile != null && seenFnInFile.add(tok)) {
            fnHits[tok] = (fnHits[tok] ?: 0) + 1
          }
        }
        for (k in 0 until tokens.size - 1) {
          val a = tokens[k]
          val b = tokens[k + 1]
          if (a == b || simpleStem(a) == simpleStem(b)) continue
          val bi = "$a $b"
          val c = (localCounts[bi] ?: 0) + 1
          if (c <= 2) {
            localCounts[bi] = c
            weightedTf[bi] = (weightedTf[bi] ?: 0.0) + biWeight
          }
          if (seenInFile.add(bi)) fileHits[bi] = (fileHits[bi] ?: 0) + 1
          if (fnHits != null && seenFnInFile != null && seenFnInFile.add(bi)) {
            fnHits[bi] = (fnHits[bi] ?: 0) + 1
          }
        }
      }

      for (i in clusters.indices) {
        val cluster = clusters[i]
        val mediaRatio = cluster.count { it.kind in MEDIA_KINDS }.toDouble() / cluster.size.coerceAtLeast(1)
        val isPureMedia = mediaRatio >= 0.80
        pureMediaFlag[i] = isPureMedia

        val weightedTf = HashMap<String, Double>()
        val fileHits = HashMap<String, Int>()
        val fnHits = HashMap<String, Int>()

        for (f in cluster) {
          val seenInFile = HashSet<String>()
          val seenFnInFile = HashSet<String>()
          val stem = f.name.substringBeforeLast('.', f.name)
          val fnTokens = tokenize(stem)
          recordFileTerms(weightedTf, fileHits, seenInFile, fnTokens, uniWeight = 6.0, biWeight = 8.0, fnHits = fnHits, seenFnInFile = seenFnInFile)

          if (!isPureMedia) {
            val snip = snippets[f.id]?.take(450)
            if (!snip.isNullOrBlank()) {
              val bodyTokens = tokenize(snip).distinct().take(60)
              recordFileTerms(weightedTf, fileHits, seenInFile, bodyTokens, uniWeight = 1.0, biWeight = 1.4)
            }
          }
        }
        weightedTfPerCluster += weightedTf
        fileHitsPerCluster += fileHits
        fnFileHitsPerCluster += fnHits
        for (t in weightedTf.keys) docFreq[t] = (docFreq[t] ?: 0) + 1
      }

      fun rankedTerms(clusterIdx: Int, minFileHits: Int, filenameOnly: Boolean = false): List<Pair<String, Double>> {
        val clusterSize = clusters[clusterIdx].size.coerceAtLeast(1)
        val weightedTf = weightedTfPerCluster[clusterIdx]
        val hitsMap = if (filenameOnly) fnFileHitsPerCluster[clusterIdx] else fileHitsPerCluster[clusterIdx]
        return hitsMap.entries.mapNotNull { (term, hits) ->
          if (hits < minFileHits) return@mapNotNull null
          val tf = weightedTf[term] ?: return@mapNotNull null
          val df = (docFreq[term] ?: 1).coerceAtLeast(1)
          val idf = ln(1.0 + (nClusters.toDouble() + 1.0) / df.toDouble())
          val fileCoverage = hits.toDouble() / clusterSize.toDouble()
          val isBigram = ' ' in term
          val score = tf * Math.pow(fileCoverage, 1.3) * idf * (if (isBigram) 1.35 else 1.0)
          term to score
        }.sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
      }

      fun pickPhrase(
        ranked: List<Pair<String, Double>>,
        maxWords: Int,
        blockedStems: Set<String> = emptySet(),
      ): List<String> {
        val chosenWords = ArrayList<String>(maxWords)
        val usedStems = HashSet<String>(blockedStems)
        var pickedBigram = false
        var topBigramScore = 0.0
        for ((term, score) in ranked) {
          if (chosenWords.size >= maxWords) break
          if (pickedBigram && chosenWords.size >= 2 && score < topBigramScore * 0.55) break
          if (' ' in term) {
            val parts = term.split(' ')
            if (parts.size == 2 && chosenWords.size + 2 <= maxWords) {
              val s0 = simpleStem(parts[0])
              val s1 = simpleStem(parts[1])
              if (s0 != s1 && s0 !in usedStems && s1 !in usedStems) {
                chosenWords += prettyWord(parts[0])
                chosenWords += prettyWord(parts[1])
                usedStems += s0
                usedStems += s1
                if (!pickedBigram) {
                  pickedBigram = true
                  topBigramScore = score
                }
              }
            }
          } else {
            val st = simpleStem(term)
            if (st !in usedStems) {
              chosenWords += prettyWord(term)
              usedStems += st
            }
          }
        }
        return chosenWords
      }

      return clusters.indices.map { i ->
        val cluster = clusters[i]
        val size = cluster.size.coerceAtLeast(1)

        // 1. Pure media clusters (Video / Audio / Screenshots / Photos): immune to Whisper prose chatter.
        val videoCount = cluster.count { it.kind == FileKind.VIDEO }
        val audioCount = cluster.count { it.kind == FileKind.AUDIO }
        val shotCount = cluster.count { it.kind == FileKind.SCREENSHOT }
        val imgCount = cluster.count { it.kind == FileKind.IMAGE }
        val strongMediaMin = if (size >= 5) maxOf(3, kotlin.math.ceil(size * 0.40).toInt()) else 2

        if (videoCount.toDouble() / size >= 0.75) {
          val subj = pickPhrase(rankedTerms(i, strongMediaMin, filenameOnly = true), maxWords = 2)
          return@map if (subj.isNotEmpty()) "${subj.joinToString(" ")} Videos" else "Video Clips"
        }
        if (audioCount.toDouble() / size >= 0.75) {
          val subj = pickPhrase(rankedTerms(i, strongMediaMin, filenameOnly = true), maxWords = 2)
          return@map if (subj.isNotEmpty()) "${subj.joinToString(" ")} Audio" else "Audio & Voice Clips"
        }
        if (shotCount.toDouble() / size >= 0.75) {
          val subj = pickPhrase(rankedTerms(i, strongMediaMin, filenameOnly = true), maxWords = 2)
          return@map if (subj.isNotEmpty()) "${subj.joinToString(" ")} Screenshots" else "Screenshots"
        }
        if (imgCount.toDouble() / size >= 0.75) {
          val subj = pickPhrase(rankedTerms(i, strongMediaMin, filenameOnly = true), maxWords = 2)
          return@map if (subj.isNotEmpty()) "${subj.joinToString(" ")} Photos" else "Photos"
        }

        // 2. Domain Archetypes (0-LLM human-grade labels with plural-stem-deduplicated optional subject prefix).
        var bestArch: DomainArchetype? = null
        var bestArchScore = 0.0
        var bestArchMatches = 0
        for (arch in DOMAIN_ARCHETYPES) {
          var matchedFiles = 0
          var score = 0.0
          for (f in cluster) {
            val fnRaw = tokenizeForArchetypes(f.name.substringBeforeLast('.', f.name))
            val fnHit = fnRaw.any { it in arch.keywords }
            val bodyHit = if (!pureMediaFlag[i]) {
              val snip = snippets[f.id]?.take(450)
              !snip.isNullOrBlank() && tokenizeForArchetypes(snip).any { it in arch.keywords }
            } else false
            if (fnHit || bodyHit) {
              matchedFiles++
              if (fnHit) score += 2.0
              if (bodyHit) score += 1.0
            }
          }
          val minArchHits = if (size >= 3) maxOf(2, kotlin.math.ceil(size * 0.45).toInt()) else kotlin.math.ceil(size * 0.45).toInt().coerceAtLeast(1)
          if (matchedFiles >= minArchHits && (score > bestArchScore || (score == bestArchScore && matchedFiles > bestArchMatches))) {
            bestArch = arch
            bestArchScore = score
            bestArchMatches = matchedFiles
          }
        }

        if (bestArch != null) {
          val subjectMinHits = maxOf(2, kotlin.math.ceil(size * 0.40).toInt())
          val fnSubj = pickPhrase(
            rankedTerms(i, subjectMinHits, filenameOnly = true),
            maxWords = 2,
            blockedStems = bestArch.blockedStems,
          )
          val subject = fnSubj.ifEmpty {
            pickPhrase(
              rankedTerms(i, subjectMinHits, filenameOnly = false),
              maxWords = 2,
              blockedStems = bestArch.blockedStems,
            )
          }
          return@map if (subject.isNotEmpty()) "${subject.joinToString(" ")} — ${bestArch.name}" else bestArch.name
        }

        // 3. File-coverage-weighted c-TF-IDF fallback (requiring fileHits >= 2 when cluster size >= 3).
        val minHits = if (size >= 3) 2 else 1
        val ranked = rankedTerms(i, minHits).ifEmpty { rankedTerms(i, 1) }
        val chosenWords = pickPhrase(ranked, maxWords = 3)

        if (chosenWords.size >= 2) {
          chosenWords.joinToString(" ")
        } else if (chosenWords.size == 1) {
          val kindFallback = fallbackKindLabel(cluster)
          "${chosenWords[0]} $kindFallback"
        } else {
          fallbackTopicName(cluster)
        }
      }
    }

    private fun tokenizeForArchetypes(text: String): List<String> =
      CAMEL_BOUNDARY_RE.replace(text, " ")
        .split(TOKEN_SPLIT_RE)
        .mapNotNull { raw ->
          if (raw.isEmpty() || looksLikeIdOrGibberish(raw)) null
          else raw.lowercase(Locale.ROOT)
        }

    private fun tokenize(text: String): List<String> =
      CAMEL_BOUNDARY_RE.replace(text, " ")
        .split(TOKEN_SPLIT_RE)
        .mapNotNull { raw ->
          if (raw.isEmpty() || looksLikeIdOrGibberish(raw)) return@mapNotNull null
          val tok = raw.lowercase(Locale.ROOT)
          if (tok in STOPWORDS) null else tok
        }

    private fun prettyWord(word: String): String {
      val lower = word.lowercase(Locale.ROOT)
      if (lower in KNOWN_ACRONYMS) return lower.uppercase(Locale.ENGLISH)
      return lower.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ENGLISH) else it.toString() }
    }

    private fun fallbackKindLabel(files: List<IndexedFile>): String {
      val dominant = files.groupingBy { it.kind }.eachCount().maxByOrNull { it.value }?.key ?: FileKind.OTHER
      return when (dominant) {
        FileKind.IMAGE -> "Photos"
        FileKind.SCREENSHOT -> "Screenshots"
        FileKind.DOCUMENT, FileKind.PDF -> "Documents"
        FileKind.VIDEO -> "Videos"
        FileKind.AUDIO -> "Audio"
        FileKind.OTHER -> "Files"
      }
    }

    private fun fallbackTopicName(files: List<IndexedFile>): String {
      val kind = fallbackKindLabel(files)
      val newest = files.maxOfOrNull { if (it.dateMillis > 0L) it.dateMillis else it.modifiedMillis } ?: 0L
      return if (newest > 0L) "$kind — ${PRETTY_MONTH_FMT.format(Instant.ofEpochMilli(newest))}" else kind
    }

    internal fun sanitizeFolderName(raw: String): String {
      val cleaned = raw.trim().replace(INVALID_FS_CHARS_RE, " ").replace(Regex("\\s+"), " ").trim('.').trim()
      return cleaned.take(64).ifBlank { "Organized Files" }
    }

    internal fun resolveCollisionFreeDest(destDir: File, fileName: String): File {
      val direct = File(destDir, fileName)
      if (!Files.exists(direct.toPath(), LinkOption.NOFOLLOW_LINKS)) return direct
      val dot = fileName.lastIndexOf('.')
      val stem = if (dot > 0) fileName.substring(0, dot) else fileName
      val ext = if (dot > 0) fileName.substring(dot) else ""
      for (n in 2..9999) {
        val candidate = File(destDir, "$stem ($n)$ext")
        if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) return candidate
      }
      return File(destDir, "$stem (${UUID.randomUUID().toString().take(6)})$ext")
    }

    private fun moveRegularFileNoOverwrite(src: Path, dest: Path) {
      if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Refused overwrite of existing destination: ${dest.fileName}")
      }
      try {
        Files.move(src, dest, StandardCopyOption.ATOMIC_MOVE)
      } catch (_: AtomicMoveNotSupportedException) {
        Files.move(src, dest)
      }
    }

    private fun validateDestinationDir(destDirPath: String, allowedRoots: List<String>?): String? {
      if (isSystemRoot(destDirPath)) return "Refused move into system folder: $destDirPath"
      if (allowedRoots != null && !McpFolderScope.isPathAllowed(destDirPath, allowedRoots)) {
        return "Destination folder is outside allowed folders: $destDirPath"
      }
      return null
    }

    internal fun isSystemRoot(path: String): Boolean {
      val rawNorm = path.replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)
      val canonNorm = runCatching { File(path).canonicalPath }.getOrDefault(path).replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)
      if (rawNorm.isEmpty() || rawNorm == "/" || canonNorm.isEmpty() || canonNorm == "/") return true
      val bannedPrefixes = listOf(
        "/system", "/usr", "/bin", "/sbin", "/etc", "/private/etc", "/library", "/applications", "/dev", "/proc", "/sys",
        "c:/windows", "c:/program files", "c:/program files (x86)", "c:/programdata",
      )
      return bannedPrefixes.any { p -> rawNorm == p || rawNorm.startsWith("$p/") || canonNorm == p || canonNorm.startsWith("$p/") }
    }

    private fun isTransientFolder(folderPath: String): Boolean {
      val name = File(folderPath).name.lowercase(Locale.ROOT)
      return name in TRANSIENT_FOLDERS || "whatsapp" in name
    }

    private fun isInsideAny(path: String, roots: List<String>): Boolean {
      if (roots.isEmpty()) return false
      return McpFolderScope.isPathAllowed(path, roots)
    }

    private fun normalizeDir(raw: String): String =
      SafePath.of(raw)?.let { p -> runCatching { p.toFile().canonicalPath }.getOrElse { p.toString() } } ?: raw.trim()

    private fun findHighestMissingDir(targetDir: File, stopAt: File): File? {
      if (targetDir.exists()) return null
      var cur: File = targetDir
      var highest: File = targetDir
      val stopCanonical = runCatching { stopAt.canonicalPath }.getOrDefault(stopAt.path)
      while (true) {
        val parent = cur.parentFile ?: break
        val parentPath = runCatching { parent.canonicalPath }.getOrDefault(parent.path)
        if (parent.exists() || parentPath == stopCanonical) break
        highest = parent
        cur = parent
      }
      return highest
    }

    private fun removeEmptyDirsUpTo(dir: File, topBoundaries: Set<String>) {
      if (topBoundaries.isEmpty()) return
      var cur: File? = dir
      while (cur != null && cur.isDirectory) {
        val curPath = runCatching { cur.canonicalPath }.getOrDefault(cur.path)
        val withinBoundary = topBoundaries.any { b -> curPath == b || curPath.startsWith(b + File.separator) }
        if (!withinBoundary) break
        val children = cur.listFiles() ?: break
        if (children.isNotEmpty()) break
        val deleted = runCatching { Files.deleteIfExists(cur.toPath()) }.getOrDefault(false)
        if (!deleted) break
        if (curPath in topBoundaries) break
        cur = cur.parentFile
      }
    }

    private fun computeRelativePath(destFile: File, rootDir: File): String {
      val rootPath = rootDir.toPath().toAbsolutePath().normalize()
      val parentPath = destFile.parentFile?.toPath()?.toAbsolutePath()?.normalize() ?: return ""
      return if (parentPath.startsWith(rootPath)) {
        val rel = rootPath.relativize(parentPath).toString().replace('\\', '/')
        if (rel.isEmpty()) "" else "$rel/"
      } else {
        destFile.parentFile?.name?.let { "$it/" } ?: ""
      }
    }

    private fun fileTypeFolderName(kind: FileKind): String = when (kind) {
      FileKind.IMAGE -> "Photos"
      FileKind.SCREENSHOT -> "Screenshots"
      FileKind.DOCUMENT, FileKind.PDF -> "Documents & PDFs"
      FileKind.VIDEO -> "Videos"
      FileKind.AUDIO -> "Audio"
      FileKind.OTHER -> "Other"
    }

    private fun fileTypeShortFolderName(kind: FileKind): String = when (kind) {
      FileKind.IMAGE -> "Photos"
      FileKind.SCREENSHOT -> "Screenshots"
      FileKind.DOCUMENT, FileKind.PDF -> "Documents"
      FileKind.VIDEO -> "Videos"
      FileKind.AUDIO -> "Audio"
      FileKind.OTHER -> "Other"
    }

    private fun yearMonthOf(file: IndexedFile): String {
      val ts = if (file.dateMillis > 0L) file.dateMillis else file.modifiedMillis
      return if (ts > 0L) YEAR_MONTH_FMT.format(Instant.ofEpochMilli(ts)) else "Undated"
    }

    private fun normalizeUnit(vec: FloatArray): FloatArray? {
      var sumSq = 0.0
      for (v in vec) sumSq += v.toDouble() * v.toDouble()
      if (sumSq <= 1e-12) return null
      val inv = (1.0 / kotlin.math.sqrt(sumSq)).toFloat()
      return FloatArray(vec.size) { vec[it] * inv }
    }
  }
}
