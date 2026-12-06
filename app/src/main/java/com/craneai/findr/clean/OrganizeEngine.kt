package com.craneai.findr.clean

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import com.craneai.findr.R
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.SparseTiledCsls
import com.craneai.findr.core.rethrowIfCancellationOrFatal
import com.craneai.findr.index.IndexStore
import com.craneai.findr.ui.common.UserErrorMapper
import java.io.File
import java.io.IOException
import java.net.URI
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
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

/** Strategy for organizing files in a folder. */
enum class OrganizeStrategy {
  SMART_TOPICS_MAGNET,
  FILE_TYPE,
  YEAR_MONTH,
}

data class ProposedMove(
  val file: IndexedFile,
  val sourcePath: String,
  val matchScore: Float?,
)

data class ProposedFolder(
  val id: String,
  val name: String,
  val destDir: String,
  val destRelPath: String,
  val isExistingFolder: Boolean,
  val matchScore: Float?,
  val moves: List<ProposedMove>,
)

data class OrganizationPlan(
  val sourceLabel: String,
  val sourceRelFolder: String,
  val destinationRoot: String,
  val strategy: OrganizeStrategy,
  val folders: List<ProposedFolder>,
  val untouched: List<IndexedFile>,
  val tookMs: Long,
) {
  val totalMoves: Int get() = folders.sumOf { it.moves.size }
}

data class OrganizationApplyResult(
  val batchId: String?,
  val movedCount: Int,
  val skippedCount: Int,
  val movedIds: List<Long>,
  val failedPaths: List<String>,
  val errors: Map<String, String>,
)

data class OrganizationUndoResult(
  val batchId: String,
  val restoredCount: Int,
  val failedPaths: List<String>,
  val errors: Map<String, String>,
)

data class StoredOrgMove(
  val batchId: String,
  val fileId: Long,
  val originalPath: String,
  val originalRelPath: String,
  val originalUri: String,
  val destPath: String,
  val createdDir: String?,
)

data class StoredOrgBatch(
  val id: String,
  val createdAtMs: Long,
  val sourceLabel: String,
  val strategy: String,
  val fileCount: Int,
  val folderCount: Int,
  val undoneAtMs: Long?,
  val moves: List<StoredOrgMove>,
)

/**
 * Atomic JSON undo ledger stored inside app-private `filesDir` (zero SQLite schema migration risk, survives restarts).
 */
class OrgUndoJournal(private val journalFile: File) {
  @Synchronized
  fun listRecent(limit: Int = 10): List<StoredOrgBatch> =
    readAll().filter { it.undoneAtMs == null }.sortedByDescending { it.createdAtMs }.take(limit)

  @Synchronized
  fun find(batchId: String): StoredOrgBatch? = readAll().firstOrNull { it.id == batchId }

  @Synchronized
  fun save(batch: StoredOrgBatch) {
    val all = readAll().filterNot { it.id == batch.id }.toMutableList()
    all.add(0, batch)
    writeAll(all.take(MAX_BATCHES))
  }

  @Synchronized
  fun markUndone(batchId: String, undoneAtMs: Long) {
    val updated = readAll().map { b -> if (b.id == batchId) b.copy(undoneAtMs = undoneAtMs) else b }
    writeAll(updated)
  }

  /** Prunes already-restored moves from a partially undone batch so retrying Undo only replays remaining moves. */
  @Synchronized
  fun pruneRestoredMoves(batchId: String, restoredDestPaths: Set<String>) {
    if (restoredDestPaths.isEmpty()) return
    val updated = readAll().map { b ->
      if (b.id != batchId) b
      else {
        val left = b.moves.filterNot { it.destPath in restoredDestPaths }
        b.copy(moves = left, fileCount = left.size)
      }
    }
    writeAll(updated)
  }

  private fun readAll(): List<StoredOrgBatch> {
    if (!journalFile.isFile) return emptyList()
    return runCatching {
      val root = JSONArray(journalFile.readText(Charsets.UTF_8))
      val out = ArrayList<StoredOrgBatch>(root.length())
      for (i in 0 until root.length()) {
        val obj = root.getJSONObject(i)
        val movesJson = obj.optJSONArray("moves") ?: JSONArray()
        val moves = ArrayList<StoredOrgMove>(movesJson.length())
        for (j in 0 until movesJson.length()) {
          val m = movesJson.getJSONObject(j)
          moves += StoredOrgMove(
            batchId = obj.getString("id"),
            fileId = m.getLong("fileId"),
            originalPath = m.getString("originalPath"),
            originalRelPath = m.optString("originalRelPath", ""),
            originalUri = m.optString("originalUri", ""),
            destPath = m.getString("destPath"),
            createdDir = m.optString("createdDir", "").takeIf { it.isNotEmpty() },
          )
        }
        out += StoredOrgBatch(
          id = obj.getString("id"),
          createdAtMs = obj.getLong("createdAtMs"),
          sourceLabel = obj.optString("sourceLabel", ""),
          strategy = obj.optString("strategy", ""),
          fileCount = obj.optInt("fileCount", moves.size),
          folderCount = obj.optInt("folderCount", 1),
          undoneAtMs = if (obj.isNull("undoneAtMs")) null else obj.optLong("undoneAtMs"),
          moves = moves,
        )
      }
      out
    }.getOrDefault(emptyList())
  }

  private fun writeAll(batches: List<StoredOrgBatch>) {
    journalFile.parentFile?.mkdirs()
    val root = JSONArray()
    for (b in batches) {
      val obj = JSONObject()
      obj.put("id", b.id)
      obj.put("createdAtMs", b.createdAtMs)
      obj.put("sourceLabel", b.sourceLabel)
      obj.put("strategy", b.strategy)
      obj.put("fileCount", b.fileCount)
      obj.put("folderCount", b.folderCount)
      if (b.undoneAtMs != null) obj.put("undoneAtMs", b.undoneAtMs) else obj.put("undoneAtMs", JSONObject.NULL)
      val movesArr = JSONArray()
      for (m in b.moves) {
        val mo = JSONObject()
        mo.put("fileId", m.fileId)
        mo.put("originalPath", m.originalPath)
        mo.put("originalRelPath", m.originalRelPath)
        mo.put("originalUri", m.originalUri)
        mo.put("destPath", m.destPath)
        mo.put("createdDir", m.createdDir ?: "")
        movesArr.put(mo)
      }
      obj.put("moves", movesArr)
      root.put(obj)
    }
    val tmp = File(journalFile.parentFile, journalFile.name + ".tmp")
    tmp.writeText(root.toString(), Charsets.UTF_8)
    try {
      Files.move(tmp.toPath(), journalFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } catch (_: Throwable) {
      if (!tmp.renameTo(journalFile)) {
        journalFile.writeText(root.toString(), Charsets.UTF_8)
        tmp.delete()
      }
    }
  }

  companion object {
    private const val MAX_BATCHES = 20
  }
}

/**
 * Android Clean & Organize engine featuring:
 *  - Folder Magnet (`csls_top3` hybrid matching against existing organized folders + subfolders)
 *  - Pure-Kotlin [SparseTiledCsls] clustering (ZERO `N × N` matrix — safe on 2 GB Android Go!)
 *  - File-coverage-weighted c-TF-IDF & 7 Domain Archetype folder naming (zero LLM required)
 *  - Un-embedded clutter catchers (`Screenshots`, `WhatsApp Media`, `Installers`, `Archives`)
 *  - Atomic collision-free moves, in-place SQLite location updates, and persistent 1-tap Undo
 */
class OrganizeEngine(
  private val store: IndexStore,
  private val journal: OrgUndoJournal,
  private val storageRoot: File = defaultStorageRoot(),
  private val context: Context? = null,
  private val clock: () -> Long = System::currentTimeMillis,
  private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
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

  fun plan(
    files: List<IndexedFile>,
    sourceRelFolder: String,
    sourceLabel: String = sourceRelFolder.trimEnd('/').ifEmpty { "Storage" },
    strategy: OrganizeStrategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
    includeSensitive: Boolean = false,
  ): OrganizationPlan {
    val t0 = System.nanoTime()
    val normSourceRel = IndexStore.normalizeRelFolder(sourceRelFolder)
    val destRootFile = File(storageRoot, normSourceRel.trimEnd('/'))
    val normDestRoot = runCatching { destRootFile.canonicalPath }.getOrDefault(destRootFile.absolutePath)
    val distinct = files.distinctBy { it.id }

    val safetyGuard = DuplicateSafetyGuard(
      runCatching { storageRoot.canonicalPath }.getOrDefault(storageRoot.absolutePath),
    )
    val eligible = ArrayList<IndexedFile>(distinct.size)
    val untouched = ArrayList<IndexedFile>()
    for (f in distinct) {
      if ((!includeSensitive && f.sensitive) || safetyGuard.isProtectedPath(resolveFilePath(f), f.name)) {
        untouched += f
      } else {
        eligible += f
      }
    }

    val proposedFolders = when (strategy) {
      OrganizeStrategy.SMART_TOPICS_MAGNET ->
        planSmartTopicsAndMagnet(eligible, normSourceRel, normDestRoot, includeSensitive, untouched, safetyGuard)
      OrganizeStrategy.FILE_TYPE ->
        planByFileType(eligible, normSourceRel, normDestRoot)
      OrganizeStrategy.YEAR_MONTH ->
        planByYearMonth(eligible, normSourceRel, normDestRoot)
    }

    // Omit no-op moves where the file is already inside its proposed destination folder.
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
      sourceRelFolder = normSourceRel,
      destinationRoot = normDestRoot,
      strategy = strategy,
      folders = cleanedFolders,
      untouched = untouched,
      tookMs = tookMs,
    )
  }

  private data class PendingMediaScan(val path: String, val fileId: Long, val relPath: String, val name: String)

  private fun isInsideStorageRoot(file: File, storageRootCanon: Path): Boolean {
    if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(file.toPath())) return false
    val canon = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return false
    return canon.startsWith(storageRootCanon)
  }

  /**
   * Atomically executes [plan] with storage-root jail enforcement, collision-free naming, symlink rejection,
   * system-root protection, guaranteed undo-journal persistence in `finally`, in-place SQLite location updates,
   * and MediaStore rescan with `content://` URI refresh.
   */
  fun apply(
    plan: OrganizationPlan,
    excludedFileIds: Set<Long> = emptySet(),
  ): OrganizationApplyResult {
    val batchId = "org-${clock()}-${UUID.randomUUID().toString().take(8)}"
    val recordedMoves = ArrayList<StoredOrgMove>()
    val movedIds = ArrayList<Long>()
    val failedPaths = ArrayList<String>()
    val errors = LinkedHashMap<String, String>()
    var skippedCount = 0
    val touchedFolders = HashSet<String>()
    val scanPaths = ArrayList<String>()
    val pendingUriScans = HashMap<String, PendingMediaScan>()

    val storageRootCanon = runCatching { storageRoot.canonicalFile.toPath() }.getOrDefault(storageRoot.toPath().toAbsolutePath().normalize())
    val baseDestRoot = runCatching { File(plan.destinationRoot).canonicalFile }.getOrDefault(File(plan.destinationRoot))

    try {
      for (folder in plan.folders) {
        val rawTargetDir = File(folder.destDir)
        val targetDirFile = runCatching { rawTargetDir.canonicalFile }.getOrDefault(rawTargetDir)
        val activeMoves = folder.moves.filter { it.file.id !in excludedFileIds }
        skippedCount += (folder.moves.size - activeMoves.size)
        if (activeMoves.isEmpty()) continue

        if (isSystemRoot(targetDirFile.absolutePath) || !isInsideStorageRoot(rawTargetDir, storageRootCanon)) {
          val msg = friendlyError(SecurityException("Refused move outside storage root"))
          for (m in activeMoves) {
            failedPaths += m.sourcePath
            errors[m.sourcePath] = msg
          }
          continue
        }

        var newlyCreatedTopDir: File? = null
        var dirReady = targetDirFile.isDirectory
        var dirCreateFailed = false

        for (move in activeMoves) {
          val srcFile = File(move.sourcePath)
          val srcPath = srcFile.toPath()
          if (!Files.exists(srcPath, LinkOption.NOFOLLOW_LINKS)) {
            val msg = friendlyError(java.io.FileNotFoundException("missing"))
            failedPaths += move.sourcePath
            errors[move.sourcePath] = msg
            continue
          }
          if (!Files.isRegularFile(srcPath, LinkOption.NOFOLLOW_LINKS)) {
            val msg = friendlyError(SecurityException("non-regular file"))
            failedPaths += move.sourcePath
            errors[move.sourcePath] = msg
            continue
          }
          val srcParent = runCatching { srcFile.canonicalFile.parentFile }.getOrNull()
          if (srcParent != null && srcParent == targetDirFile) {
            skippedCount++
            continue
          }
          if (!dirReady) {
            if (dirCreateFailed) {
              failedPaths += move.sourcePath
              errors[move.sourcePath] = friendlyError(SecurityException("mkdir failed"))
              continue
            }
            newlyCreatedTopDir = findHighestMissingDir(targetDirFile, baseDestRoot)
            if (!targetDirFile.exists() && !targetDirFile.mkdirs() && !targetDirFile.isDirectory) {
              dirCreateFailed = true
              val msg = friendlyError(SecurityException("mkdir failed"))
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
            val userMsg = friendlyError(t)
            failedPaths += move.sourcePath
            errors[move.sourcePath] = userMsg
            log("apply move failed: ${t.javaClass.simpleName}")
            continue
          }

          // Record on-disk move IMMEDIATELY so even a subsequent SQLite error never loses 1-tap Undo!
          val canonicalDest = runCatching { destFile.canonicalFile }.getOrDefault(destFile)
          val newRel = relativeFolderOf(canonicalDest)
          recordedMoves += StoredOrgMove(
            batchId = batchId,
            fileId = move.file.id,
            originalPath = move.sourcePath,
            originalRelPath = move.file.relativePath,
            originalUri = move.file.uri,
            destPath = canonicalDest.absolutePath,
            createdDir = newlyCreatedTopDir?.absolutePath,
          )
          movedIds += move.file.id
          touchedFolders += targetDirFile.absolutePath
          scanPaths += move.sourcePath
          scanPaths += canonicalDest.absolutePath
          if (!move.file.uri.startsWith("file://")) {
            pendingUriScans[canonicalDest.absolutePath] = PendingMediaScan(
              path = canonicalDest.absolutePath,
              fileId = move.file.id,
              relPath = newRel,
              name = canonicalDest.name,
            )
          }

          val newUri = if (move.file.uri.startsWith("file://")) canonicalDest.toURI().toString() else move.file.uri
          runCatching {
            store.updateFileLocation(
              fileId = move.file.id,
              newUri = newUri,
              newRelPath = newRel,
              newName = canonicalDest.name,
            )
          }.onFailure { t ->
            t.rethrowIfCancellationOrFatal()
            log("apply db update deferred: ${t.javaClass.simpleName}")
          }
        }
      }
    } finally {
      if (recordedMoves.isNotEmpty()) {
        val batch = StoredOrgBatch(
          id = batchId,
          createdAtMs = clock(),
          sourceLabel = plan.sourceLabel,
          strategy = plan.strategy.name,
          fileCount = recordedMoves.size,
          folderCount = touchedFolders.size,
          undoneAtMs = null,
          moves = recordedMoves,
        )
        runCatching { journal.save(batch) }.onFailure { t ->
          t.rethrowIfCancellationOrFatal()
          log("undo journal save failed: ${t.javaClass.simpleName}")
        }
      }
      notifyMediaScanner(scanPaths, pendingUriScans)
    }

    if (recordedMoves.isEmpty()) {
      return OrganizationApplyResult(null, 0, skippedCount, emptyList(), failedPaths, errors)
    }
    return OrganizationApplyResult(batchId, recordedMoves.size, skippedCount, movedIds, failedPaths, errors)
  }

  /** Replays an organization batch in reverse, restoring files & pruning newly created empty folders. */
  fun undo(batchId: String): OrganizationUndoResult {
    val batch = journal.find(batchId)
    if (batch == null || batch.undoneAtMs != null || batch.moves.isEmpty()) {
      val msg = friendlyError(java.io.FileNotFoundException("batch"))
      return OrganizationUndoResult(batchId, 0, listOf(batchId), mapOf(batchId to msg))
    }

    val storageRootCanon = runCatching { storageRoot.canonicalFile.toPath() }.getOrDefault(storageRoot.toPath().toAbsolutePath().normalize())
    var restored = 0
    val restoredDestPaths = HashSet<String>()
    val failedPaths = ArrayList<String>()
    val errors = LinkedHashMap<String, String>()
    val dirsToPrune = LinkedHashSet<File>()
    val topBoundaries = LinkedHashSet<String>()
    val scanPaths = ArrayList<String>()
    val pendingUriScans = HashMap<String, PendingMediaScan>()

    for (m in batch.moves.asReversed()) {
      val curFile = File(m.destPath)
      val curPath = curFile.toPath()
      if (!Files.exists(curPath, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(curPath, LinkOption.NOFOLLOW_LINKS)) {
        failedPaths += m.destPath
        errors[m.destPath] = friendlyError(java.io.FileNotFoundException("moved file missing"))
        continue
      }
      val origFile = File(m.originalPath)
      val origParent = origFile.parentFile
      if (origParent == null || isSystemRoot(origParent.absolutePath) || !isInsideStorageRoot(origParent, storageRootCanon)) {
        failedPaths += m.destPath
        errors[m.destPath] = friendlyError(SecurityException("Refused undo outside storage root"))
        continue
      }
      if (!origParent.exists()) origParent.mkdirs()
      val restoreTarget = if (origFile.exists()) {
        resolveCollisionFreeDest(origParent, origFile.name)
      } else {
        origFile
      }
      try {
        moveRegularFileNoOverwrite(curPath, restoreTarget.toPath())
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        failedPaths += m.destPath
        errors[m.destPath] = friendlyError(t)
        log("undo move failed: ${t.javaClass.simpleName}")
        continue
      }
      val canonicalRestored = runCatching { restoreTarget.canonicalFile }.getOrDefault(restoreTarget)
      val restoredRel = m.originalRelPath.ifEmpty { relativeFolderOf(canonicalRestored) }
      val restoredUri = if (m.originalUri.startsWith("file://")) canonicalRestored.toURI().toString() else m.originalUri
      runCatching {
        store.updateFileLocation(
          fileId = m.fileId,
          newUri = restoredUri,
          newRelPath = restoredRel,
          newName = canonicalRestored.name,
        )
      }.onFailure { t ->
        t.rethrowIfCancellationOrFatal()
        log("undo db update deferred: ${t.javaClass.simpleName}")
      }
      restored++
      restoredDestPaths += m.destPath
      scanPaths += m.destPath
      scanPaths += canonicalRestored.absolutePath
      if (!m.originalUri.startsWith("file://")) {
        pendingUriScans[canonicalRestored.absolutePath] = PendingMediaScan(
          path = canonicalRestored.absolutePath,
          fileId = m.fileId,
          relPath = restoredRel,
          name = canonicalRestored.name,
        )
      }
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

    val sortedDirs = dirsToPrune.distinctBy { it.path }.sortedByDescending { it.path.length }
    for (dir in sortedDirs) removeEmptyDirsUpTo(dir, topBoundaries)
    notifyMediaScanner(scanPaths, pendingUriScans)

    if (restored > 0 && failedPaths.isEmpty()) {
      journal.markUndone(batchId, clock())
    } else if (restoredDestPaths.isNotEmpty()) {
      // Partial undo: prune already-restored entries so a retry Undo only attempts remaining moves.
      journal.pruneRestoredMoves(batchId, restoredDestPaths)
    }
    return OrganizationUndoResult(batchId, restored, failedPaths, errors)
  }

  fun recentUndoBatches(limit: Int = 5): List<StoredOrgBatch> = journal.listRecent(limit)

  // ---- Folder Magnet (`csls_top3`) + SparseTiledCsls Clustering ----

  private fun planSmartTopicsAndMagnet(
    files: List<IndexedFile>,
    sourceRelFolder: String,
    destRoot: String,
    includeSensitive: Boolean,
    untouched: MutableList<IndexedFile>,
    safetyGuard: DuplicateSafetyGuard,
  ): List<ProposedFolder> {
    if (files.isEmpty()) return emptyList()
    val spaceEmbeddings = store.fileSpaceEmbeddings(files.map { it.id }, maxSegmentsPerFile = FILE_MAX_SEGMENTS)

    // 1. Folder Magnet: anisotropy-corrected CSLS-top3 hybrid matching against existing folders & subfolders.
    val profilesResult = store.folderProfiles(
      excludeRelFolder = sourceRelFolder,
      minFiles = MAGNET_MIN_FOLDER_FILES,
      includeSensitive = includeSensitive,
      excludeExactOnly = true,
    )
    val corpusMean = profilesResult.corpusMean
    val profiles = profilesResult.profiles.filterNot { p ->
      val dir = File(storageRoot, p.folderPath.trimEnd('/'))
      (p.centered && p.cohesion < MAGNET_MIN_COHESION) ||
        isTransientFolder(p.folderPath) ||
        isSystemRoot(dir.absolutePath) ||
        safetyGuard.isProtectedDirectory(dir)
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
        val queryHubness = if (useCslsMagnet && centeredVec != null) computeQueryHubness(centeredVec, profiles) else 0f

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
          val marginOk = (secondBestScore == Float.NEGATIVE_INFINITY) || (bestScore - secondBestScore >= MAGNET_MIN_MARGIN)
          if (bestScore >= effThresh && marginOk) {
            val entry = magnetBuckets.getOrPut(bestProfile.folderPath) { bestProfile to ArrayList() }
            entry.second += ProposedMove(f, resolveFilePath(f), bestScore.coerceIn(0f, 1f))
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
      val dir = File(storageRoot, profile.folderPath.trimEnd('/')).absolutePath
      result += ProposedFolder(
        id = "magnet:${profile.folderPath}",
        name = profile.folderName,
        destDir = dir,
        destRelPath = profile.folderPath,
        isExistingFolder = true,
        matchScore = avg,
        moves = moves.sortedByDescending { it.matchScore ?: 0f },
      )
    }

    // 2. Remaining files: SparseTiledCsls clustering + 0-LLM Domain/c-TF-IDF naming + un-embedded clutter catchers.
    val clustered = clusterAndName(remaining, spaceEmbeddings, sourceRelFolder, destRoot, untouched)
    val resultByDir = HashMap<String, Int>(result.size * 2)
    result.forEachIndexed { idx, pf -> resultByDir[pf.destDir] = idx }
    for (pf in clustered) {
      val existingIdx = resultByDir[pf.destDir]
      if (existingIdx != null) {
        val cur = result[existingIdx]
        result[existingIdx] = cur.copy(isExistingFolder = true, moves = cur.moves + pf.moves)
      } else {
        resultByDir[pf.destDir] = result.size
        result += pf
      }
    }
    result.sortWith(compareByDescending<ProposedFolder> { it.isExistingFolder }.thenByDescending { it.moves.size }.thenBy { it.name })
    return result
  }

  /**
   * Shared Zero-LLM clustering core powered by [SparseTiledCsls] (ZERO `N × N` matrix — safe on 2 GB Android Go)
   * + File-Coverage-Weighted c-TF-IDF & 7 Domain Archetype folder naming. Used by both [OrganizeEngine] and [TopicsEngine].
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

    for ((spaceName, spaceItems) in bySpace) {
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

      val sparseItems = ArrayList<SparseTiledCsls.Item>(n)
      for (i in 0 until n) {
        val f = spaceItems[i].first
        val combinedText = buildString {
          append(f.name.substringBeforeLast('.', f.name))
          val snip = snippets[f.id]
          if (!snip.isNullOrBlank()) {
            append(' ')
            append(snip.take(TFIDF_SNIPPET_MAX_CHARS))
          }
        }
        sparseItems += SparseTiledCsls.Item(
          id = f.id,
          vector = workVecs[i],
          text = combinedText,
          modality = spaceName,
          coarseKind = IndexStore.coarseKindOf(f.kind),
        )
      }

      val sparseRes = SparseTiledCsls.cluster(
        items = sparseItems,
        config = SparseTiledCsls.Config(
          minClusterSize = minClusterSize,
          centerAnisotropic = false, // already mean-centered above with exact 0.20..0.96 guard
        ),
      )

      for (cl in sparseRes.clusters) {
        val idxs = cl.memberIndices
        val clFiles = idxs.map { spaceItems[it].first }
        val clVecs = idxs.map { workVecs[it] }
        val cent = computeUnitCentroid(clVecs, dim) ?: continue
        keptClusters += RawCluster(clFiles, clVecs, cent)
      }
      for (idx in sparseRes.unclusteredIndices) {
        untouchedEmbedded += spaceItems[idx].first
      }
    }

    if (keptClusters.isEmpty()) {
      return ClusteringOutcome(emptyList(), unembedded, untouchedEmbedded, workingById)
    }

    val rawNames = nameClustersByCTfIdf(keptClusters.map { it.files }, snippets)
    val byKey = LinkedHashMap<String, MutableList<Pair<String, RawCluster>>>()
    for (i in keptClusters.indices) {
      val cleanName = sanitizeFolderName(rawNames[i])
      val key = cleanName.lowercase(Locale.ROOT)
      byKey.getOrPut(key) { ArrayList() }.add(cleanName to keptClusters[i])
    }

    val named = byKey.values.map { group ->
      val displayName = group.first().first
      if (group.size == 1) {
        val fc = group[0].second
        val scores = FloatArray(fc.workVecs.size) { m -> dot(fc.workVecs[m], fc.centroid).coerceIn(0f, 1f) }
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
            val s = dot(fc.workVecs[m], fc.centroid).coerceIn(0f, 1f)
            mergedScores[cursor++] = s
            subSum += s
          }
          weightedCohSum += subSum
        }
        val dim = largestFc.centroid.size
        val mergedCentroid = if (mergedVecs.all { it.size == dim }) {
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
    sourceRelFolder: String,
    destRoot: String,
    untouched: MutableList<IndexedFile>,
  ): List<ProposedFolder> {
    val outcome = clusterFiles(files, spaceEmbeddings, minClusterSize = MIN_CLUSTER_SIZE, collectWorkingVectors = false)
    untouched += outcome.untouchedEmbedded

    val out = ArrayList<ProposedFolder>(outcome.clusters.size + 4)
    outcome.clusters.forEachIndexed { idx, fc ->
      val moves = fc.files.mapIndexed { mIdx, f ->
        ProposedMove(f, resolveFilePath(f), fc.memberScores.getOrElse(mIdx) { fc.cohesion })
      }
      val destFile = File(destRoot, fc.name)
      out += ProposedFolder(
        id = "cluster:$idx:${fc.name}",
        name = fc.name,
        destDir = destFile.absolutePath,
        destRelPath = IndexStore.normalizeRelFolder("$sourceRelFolder${fc.name}"),
        isExistingFolder = destFile.isDirectory,
        matchScore = fc.cohesion,
        moves = moves,
      )
    }

    // Un-embedded clutter catchers: Screenshots, WhatsApp Media, Installers, Archives (works on Android Go too!).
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
      fun emitBucket(idPrefix: String, baseName: String, bucket: List<IndexedFile>) {
        if (bucket.size < MIN_CLUSTER_SIZE) {
          untouched += bucket
          return
        }
        val existingIdx = out.indexOfFirst { it.name.equals(baseName, ignoreCase = true) }
        val newMoves = bucket.map { ProposedMove(it, resolveFilePath(it), null) }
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
          destRelPath = IndexStore.normalizeRelFolder("$sourceRelFolder$baseName"),
          isExistingFolder = dirFile.isDirectory,
          matchScore = null,
          moves = newMoves,
        )
      }
      emitBucket("fallback-shots", "Screenshots", shotFiles)
      emitBucket("fallback-wa", "WhatsApp Media", waFiles)
      emitBucket("fallback-installers", "Installers", installerFiles)
      emitBucket("fallback-archives", "Archives", archiveFiles)
    }
    return out
  }

  private fun planByFileType(
    files: List<IndexedFile>,
    sourceRelFolder: String,
    destRoot: String,
  ): List<ProposedFolder> {
    val grouped = LinkedHashMap<String, MutableList<ProposedMove>>()
    for (f in files) {
      val ext = f.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
      val bucket = when {
        ext in INSTALLER_EXTS -> "Installers"
        ext in ARCHIVE_EXTS -> "Archives"
        else -> fileTypeFolderName(f.kind)
      }
      grouped.getOrPut(bucket) { ArrayList() }.add(ProposedMove(f, resolveFilePath(f), null))
    }
    return grouped.entries.map { (name, moves) ->
      val dir = File(destRoot, name)
      ProposedFolder(
        id = "type:$name",
        name = name,
        destDir = dir.absolutePath,
        destRelPath = IndexStore.normalizeRelFolder("$sourceRelFolder$name"),
        isExistingFolder = dir.isDirectory,
        matchScore = null,
        moves = moves,
      )
    }.sortedByDescending { it.moves.size }
  }

  private fun planByYearMonth(
    files: List<IndexedFile>,
    sourceRelFolder: String,
    destRoot: String,
  ): List<ProposedFolder> {
    val grouped = LinkedHashMap<String, MutableList<ProposedMove>>()
    for (f in files) {
      val ym = yearMonthOf(f)
      grouped.getOrPut(ym) { ArrayList() }.add(ProposedMove(f, resolveFilePath(f), null))
    }
    return grouped.entries.map { (ym, moves) ->
      val dir = File(destRoot, ym)
      ProposedFolder(
        id = "date:$ym",
        name = ym,
        destDir = dir.absolutePath,
        destRelPath = IndexStore.normalizeRelFolder("$sourceRelFolder$ym"),
        isExistingFolder = dir.isDirectory,
        matchScore = null,
        moves = moves,
      )
    }.sortedByDescending { it.name }
  }

  internal fun resolveFilePath(file: IndexedFile): String {
    if (file.uri.startsWith("file://")) {
      runCatching { File(URI(file.uri)).absolutePath }.getOrNull()?.let { return it }
    }
    val rel = file.relativePath.replace('\\', '/').trim('/')
    return if (rel.isEmpty()) File(storageRoot, file.name).absolutePath else File(File(storageRoot, rel), file.name).absolutePath
  }

  private fun relativeFolderOf(file: File): String {
    val rootPath = runCatching { storageRoot.canonicalFile.toPath() }.getOrDefault(storageRoot.toPath().toAbsolutePath().normalize())
    val parentPath = runCatching { file.parentFile?.canonicalFile?.toPath() }.getOrNull() ?: return ""
    return if (parentPath.startsWith(rootPath)) {
      val rel = rootPath.relativize(parentPath).toString().replace('\\', '/')
      if (rel.isEmpty()) "" else IndexStore.normalizeRelFolder(rel)
    } else {
      file.parentFile?.name?.let { IndexStore.normalizeRelFolder(it) } ?: ""
    }
  }

  private fun notifyMediaScanner(
    paths: List<String>,
    pendingUriScans: Map<String, PendingMediaScan> = emptyMap(),
  ) {
    val ctx = context ?: return
    if (paths.isEmpty()) return
    runCatching {
      val listener = if (pendingUriScans.isEmpty()) {
        null
      } else {
        MediaScannerConnection.OnScanCompletedListener { scannedPath, uri ->
          val pending = scannedPath?.let { pendingUriScans[it] } ?: return@OnScanCompletedListener
          if (uri != null) {
            runCatching {
              store.updateFileLocation(pending.fileId, uri.toString(), pending.relPath, pending.name)
            }
          }
        }
      }
      MediaScannerConnection.scanFile(ctx.applicationContext, paths.distinct().toTypedArray(), null, listener)
    }
  }

  private fun friendlyError(t: Throwable): String {
    val ctx = context
    return if (ctx != null) {
      UserErrorMapper.toUserMessage(ctx, t, R.string.err_generic_action_failed)
    } else {
      when (UserErrorMapper.toStringRes(t, R.string.err_generic_action_failed)) {
        R.string.err_out_of_memory -> "Ran low on memory for this action."
        R.string.err_permission_denied -> "Permission needed to access that file or folder."
        R.string.err_file_missing -> "File was moved or removed before finishing."
        R.string.err_disk_full -> "Storage is full."
        R.string.err_index_busy -> "Library is busy updating. Try again shortly."
        else -> "Could not finish organizing that file."
      }
    }
  }

  // ---- Vector & Folder Magnet math ----

  private fun scoreAgainstProfile(
    qVec: FloatArray,
    profile: IndexStore.FolderProfile,
    top3Weight: Float = 0.65f,
    centroidWeight: Float = 0.35f,
  ): Float {
    val centroidSim = dot(qVec, profile.centroid)
    if (profile.exemplars.size < 3) return centroidSim
    var top1 = Float.NEGATIVE_INFINITY
    var top2 = Float.NEGATIVE_INFINITY
    var top3 = Float.NEGATIVE_INFINITY
    for (ex in profile.exemplars) {
      if (ex.size != qVec.size) continue
      val d = dot(qVec, ex)
      when {
        d > top1 -> { top3 = top2; top2 = top1; top1 = d }
        d > top2 -> { top3 = top2; top2 = d }
        d > top3 -> { top3 = d }
      }
    }
    if (top3 == Float.NEGATIVE_INFINITY) return centroidSim
    return top3Weight * ((top1 + top2 + top3) / 3f) + centroidWeight * centroidSim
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
        val d = dot(ci, cj)
        if (d > top[k - 1]) {
          var pos = k - 1
          while (pos > 0 && d > top[pos - 1]) {
            top[pos] = top[pos - 1]
            pos--
          }
          top[pos] = d
        }
      }
      var sum = 0f; var cnt = 0
      for (v in top) if (v > Float.NEGATIVE_INFINITY) { sum += v; cnt++ }
      hub[i] = if (cnt > 0) sum / cnt.toFloat() else 0f
    }
    return hub
  }

  private fun computeQueryHubness(qVec: FloatArray, profiles: List<IndexStore.FolderProfile>): Float {
    val k = minOf(MAGNET_HUBNESS_K, profiles.size).coerceAtLeast(1)
    val top = FloatArray(k) { Float.NEGATIVE_INFINITY }
    for (p in profiles) {
      if (p.centroid.size != qVec.size) continue
      val d = dot(qVec, p.centroid)
      if (d > top[k - 1]) {
        var pos = k - 1
        while (pos > 0 && d > top[pos - 1]) {
          top[pos] = top[pos - 1]
          pos--
        }
        top[pos] = d
      }
    }
    var sum = 0f; var cnt = 0
    for (v in top) if (v > Float.NEGATIVE_INFINITY) { sum += v; cnt++ }
    return if (cnt > 0) sum / cnt.toFloat() else 0f
  }

  private fun computeBatchMean(items: List<Pair<IndexedFile, FloatArray>>, dim: Int): FloatArray {
    val acc = DoubleArray(dim)
    for ((_, v) in items) for (d in 0 until dim) acc[d] += v[d].toDouble()
    val inv = 1.0 / items.size.coerceAtLeast(1)
    return FloatArray(dim) { (acc[it] * inv).toFloat() }
  }

  private fun l2Norm(v: FloatArray): Float {
    var sq = 0.0
    for (x in v) sq += x.toDouble() * x
    return sqrt(sq).toFloat()
  }

  private fun subtractAndNormalize(v: FloatArray, mean: FloatArray): FloatArray? {
    if (v.size != mean.size) return null
    val out = FloatArray(v.size)
    var sq = 0.0
    for (i in v.indices) {
      val c = v[i] - mean[i]
      out[i] = c
      sq += c.toDouble() * c
    }
    if (sq <= 1e-12) return null
    val inv = (1.0 / sqrt(sq)).toFloat()
    for (i in out.indices) out[i] *= inv
    return out
  }

  private fun computeUnitCentroid(vecs: List<FloatArray>, dim: Int): FloatArray? {
    if (vecs.isEmpty()) return null
    val acc = DoubleArray(dim)
    for (v in vecs) {
      if (v.size != dim) continue
      for (d in 0 until dim) acc[d] += v[d].toDouble()
    }
    var sq = 0.0
    for (d in 0 until dim) sq += acc[d] * acc[d]
    if (sq <= 1e-12) return null
    val inv = 1.0 / sqrt(sq)
    return FloatArray(dim) { (acc[it] * inv).toFloat() }
  }

  private fun dot(a: FloatArray, b: FloatArray): Float {
    val n = minOf(a.size, b.size)
    var s = 0f
    for (i in 0 until n) s += a[i] * b[i]
    return s
  }

  companion object {
    private const val TAG = "TrawlOrganize"
    const val FILE_MAX_SEGMENTS = 4
    const val MIN_CLUSTER_SIZE = 2
    const val TFIDF_SNIPPET_MAX_CHARS = 900
    const val MAGNET_MIN_FOLDER_FILES = 4
    const val MAGNET_MIN_COHESION = 0.22f
    const val MAGNET_CSLS_ALPHA = 0.45f
    const val MAGNET_CSLS_FLOOR = 0.28f
    const val MAGNET_CSLS_P25_SCALE = 0.85f
    const val MAGNET_CENTERED_FLOOR = 0.36f
    const val MAGNET_P25_SCALE = 0.90f
    const val MAGNET_THRESHOLD = 0.62f
    const val MAGNET_MIN_MARGIN = 0.05f
    const val MAGNET_HUBNESS_K = 4

    fun defaultStorageRoot(): File = runCatching {
      @Suppress("USELESS_ELVIS")
      Environment.getExternalStorageDirectory() ?: File("/storage/emulated/0")
    }.getOrNull() ?: File("/storage/emulated/0")

    private val INSTALLER_EXTS = setOf("apk", "xapk", "apks", "aab", "dmg", "pkg", "exe", "msi", "deb", "rpm", "appimage")
    private val ARCHIVE_EXTS = setOf("zip", "tar", "gz", "tgz", "7z", "rar", "bz2", "xz")
    private val TRANSIENT_FOLDERS = setOf("download", "downloads", "desktop", "screenshots", "trash", "tmp", "temp")
    private val MEDIA_KINDS = setOf(FileKind.VIDEO, FileKind.AUDIO, FileKind.IMAGE, FileKind.SCREENSHOT)
    private val YEAR_MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM", Locale.ROOT).withZone(ZoneOffset.UTC)
    private val PRETTY_MONTH_FMT = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH).withZone(ZoneOffset.UTC)
    private val CAMEL_BOUNDARY_RE = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
    private val TOKEN_SPLIT_RE = Regex("[^\\p{L}\\p{N}]+")
    private val DIGITS_ONLY_RE = Regex("^\\d+$")
    private val WA_CODE_RE = Regex("^wa\\d+$")
    private val HEX_HASH_RE = Regex("^[0-9a-f]{7,}$")
    private val TRIPLE_CHAR_RE = Regex("(.)\\1\\1")
    private val CONSONANT_RUN_5_RE = Regex("[bcdfghjklmnpqrstvwxz]{5,}")
    private val CONSONANT_Y_RUN_4_RE = Regex("[bcdfghjklmnpqrstvwxyz]{4,}")
    private val RARE_CODE_BIGRAM_RE = Regex("(?:yg|gy|gn|qx|xq|qz|zq|vx|xv|zx|xz|jx|xj|jq|qj|kv|vk|bv|vb|fq|qf|wq|qw)")
    private val RARE_CODE_END_RE = Regex("(?:gn|gy|yg|vx|zx|qx|jq)$")
    private val INVALID_FS_CHARS_RE = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")

    private val ALLOWED_TWO_CHAR = setOf("cv", "ai", "ml", "hr", "ui", "ux", "id", "qa", "pr", "ip", "io")
    private val KNOWN_ACRONYMS = setOf(
      "pdf", "cv", "ai", "ml", "llm", "hr", "ui", "ux", "api", "sdk", "gpu", "cpu", "npu", "sql",
      "nda", "kyc", "aml", "ctf", "sow", "vat", "tax", "adgm", "ugx", "usd", "eur", "gbp", "mcp",
    )

    private val STOPWORDS = setOf(
      "the", "and", "for", "with", "from", "that", "this", "into", "onto", "over", "under", "about",
      "your", "our", "their", "his", "her", "its", "are", "was", "were", "been", "being", "have", "has", "had",
      "not", "but", "all", "any", "can", "may", "will", "shall", "more", "most", "some", "such", "than", "then",
      "pdf", "doc", "docx", "txt", "rtf", "csv", "xlsx", "xls", "ppt", "pptx", "jpg", "jpeg", "png", "webp", "heic",
      "mp4", "mov", "m4a", "mp3", "wav", "img", "dsc", "pxl", "mvimg", "vid", "aud", "scan",
      "screenshot", "screen", "shot", "photo", "image", "picture", "file", "files", "document", "documents", "copy",
      "final", "draft", "untitled", "new", "page", "pages", "http", "https", "www", "com", "org", "net",
      "gmail", "download", "downloads", "attachment", "attachments", "whatsapp", "wa0", "signed",
      "version", "ver", "rev", "inbox", "desktop", "folder", "unknown", "default", "temp", "tmp",
      "backup", "old", "edit", "edited", "resized", "compressed",
      "please", "list", "anticipated", "yeah", "okay", "hello", "invalid", "fail", "failed", "pass", "passed",
      "true", "false", "null", "error", "status", "value", "values", "total", "date", "name", "names",
      "item", "items", "section", "table", "click", "form", "sheet", "template", "limited", "ltd", "inc", "llc",
      "user", "full", "output", "meta", "data", "text", "part", "type", "info", "summary", "review",
      "test", "tests", "check", "lesson", "learning", "objectives", "response", "responses", "official",
      "music", "show", "clip", "clips", "recording", "recordings", "video", "videos", "audio",
      "balance", "amount", "number", "note", "notes", "dear", "regards", "thank", "thanks", "sincerely",
      "attached", "kindly", "using", "used", "make", "made", "need", "needs", "should", "would", "could",
      "must", "without", "within", "sample", "example", "blank", "none", "misc", "general",
      "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
      "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
      "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
      "mon", "tue", "wed", "thu", "fri", "sat", "sun",
    )

    private data class DomainArchetype(val name: String, val keywords: Set<String>) {
      val blockedStems: Set<String> = buildSet {
        name.lowercase(Locale.ROOT).split(TOKEN_SPLIT_RE).filter { it.isNotBlank() }.forEach { add(simpleStem(it)) }
        keywords.forEach { add(simpleStem(it)) }
      }
    }

    private val DOMAIN_ARCHETYPES: List<DomainArchetype> = listOf(
      DomainArchetype("Receipts & Invoices", setOf("receipt", "receipts", "invoice", "invoices", "payment", "payments", "billing", "paid", "subtotal", "vat", "tax")),
      DomainArchetype("Travel & Bookings", setOf("boarding", "flight", "flights", "ticket", "tickets", "hotel", "hotels", "booking", "bookings", "itinerary", "evisa", "visa", "passport", "agoda", "airlines", "airline", "trip", "destinations", "travel", "airport")),
      DomainArchetype("Official Letters", setOf("letter", "letters", "embassy", "employer", "employment", "introduction", "reference", "signed")),
      DomainArchetype("CVs & Profiles", setOf("resume", "resumes", "cv", "cover", "speaker", "profile", "profiles", "abstract", "bio", "curriculum", "vitae", "applicant", "candidate")),
      DomainArchetype("Legal & Governance", setOf("adgm", "articles", "incorporation", "resolution", "resolutions", "agreement", "agreements", "contract", "contracts", "nda", "policy", "policies", "aml", "ctf", "compliance", "legal", "counsel", "terms", "shareholder", "shareholders", "consent", "kyc", "sow", "franchise", "certificate", "certificates")),
      DomainArchetype("Banking & Financing", setOf("statement", "statements", "account", "accounts", "bank", "banking", "transaction", "transactions", "transfer", "remittance", "financing", "loan", "export", "valuation", "credit", "debit")),
      DomainArchetype("AI & Model Evals", setOf("gemma", "tinyaya", "medgemma", "rubrics", "rubric", "eval", "evals", "benchmark", "benchmarks", "openvoice", "nvidia", "model", "models", "dataset", "datasets", "training", "lora", "rag")),
    )

    private val ALL_ARCHETYPE_KEYWORDS: Set<String> = DOMAIN_ARCHETYPES.flatMap { it.keywords }.toSet()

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
      var hasLetter = false; var hasDigit = false
      for (c in tok) {
        if (c.isLetter()) hasLetter = true
        else if (c.isDigit()) hasDigit = true
      }
      if (hasLetter && hasDigit) return true
      if (tok.all { it in 'a'..'z' }) {
        if (CONSONANT_RUN_5_RE.containsMatchIn(tok)) return true
        var vowels = 0
        for (c in tok) if (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y') vowels++
        if (tok.length >= 4 && vowels == 0) return true
        if (tok.length >= 8 && vowels.toDouble() / tok.length.toDouble() < 0.18) return true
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
          val a = tokens[k]; val b = tokens[k + 1]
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
        val isPureMedia = cluster.count { it.kind in MEDIA_KINDS }.toDouble() / cluster.size.coerceAtLeast(1) >= 0.80
        pureMediaFlag[i] = isPureMedia
        val weightedTf = HashMap<String, Double>()
        val fileHits = HashMap<String, Int>()
        val fnHits = HashMap<String, Int>()
        for (f in cluster) {
          val seenInFile = HashSet<String>()
          val seenFnInFile = HashSet<String>()
          val fnTokens = tokenize(f.name.substringBeforeLast('.', f.name))
          recordFileTerms(weightedTf, fileHits, seenInFile, fnTokens, 6.0, 8.0, fnHits, seenFnInFile)
          if (!isPureMedia) {
            val snip = snippets[f.id]?.take(450)
            if (!snip.isNullOrBlank()) {
              recordFileTerms(weightedTf, fileHits, seenInFile, tokenize(snip).distinct().take(60), 1.0, 1.4)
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
          val cov = hits.toDouble() / clusterSize.toDouble()
          val score = tf * cov.pow(1.3) * idf * (if (' ' in term) 1.35 else 1.0)
          term to score
        }.sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
      }

      fun pickPhrase(ranked: List<Pair<String, Double>>, maxWords: Int, blockedStems: Set<String> = emptySet()): List<String> {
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
              val s0 = simpleStem(parts[0]); val s1 = simpleStem(parts[1])
              if (s0 != s1 && s0 !in usedStems && s1 !in usedStems) {
                chosenWords += prettyWord(parts[0])
                chosenWords += prettyWord(parts[1])
                usedStems += s0; usedStems += s1
                if (!pickedBigram) { pickedBigram = true; topBigramScore = score }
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
        val strongMediaMin = if (size >= 5) maxOf(3, ceil(size * 0.40).toInt()) else 2

        if (cluster.count { it.kind == FileKind.VIDEO }.toDouble() / size >= 0.75) {
          val subj = pickPhrase(rankedTerms(i, strongMediaMin, filenameOnly = true), maxWords = 2)
          return@map if (subj.isNotEmpty()) "${subj.joinToString(" ")} Videos" else "Video Clips"
        }
        if (cluster.count { it.kind == FileKind.AUDIO }.toDouble() / size >= 0.75) {
          val subj = pickPhrase(rankedTerms(i, strongMediaMin, filenameOnly = true), maxWords = 2)
          return@map if (subj.isNotEmpty()) "${subj.joinToString(" ")} Audio" else "Audio & Voice Clips"
        }
        if (cluster.count { it.kind == FileKind.SCREENSHOT }.toDouble() / size >= 0.75) {
          val subj = pickPhrase(rankedTerms(i, strongMediaMin, filenameOnly = true), maxWords = 2)
          return@map if (subj.isNotEmpty()) "${subj.joinToString(" ")} Screenshots" else "Screenshots"
        }
        if (cluster.count { it.kind == FileKind.IMAGE }.toDouble() / size >= 0.75) {
          val subj = pickPhrase(rankedTerms(i, strongMediaMin, filenameOnly = true), maxWords = 2)
          return@map if (subj.isNotEmpty()) "${subj.joinToString(" ")} Photos" else "Photos"
        }

        var bestArch: DomainArchetype? = null
        var bestArchScore = 0.0
        var bestArchMatches = 0
        for (arch in DOMAIN_ARCHETYPES) {
          var matchedFiles = 0
          var score = 0.0
          for (f in cluster) {
            val fnHit = tokenizeForArchetypes(f.name.substringBeforeLast('.', f.name)).any { it in arch.keywords }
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
          val minArchHits = if (size >= 3) maxOf(2, ceil(size * 0.45).toInt()) else ceil(size * 0.45).toInt().coerceAtLeast(1)
          if (matchedFiles >= minArchHits && (score > bestArchScore || (score == bestArchScore && matchedFiles > bestArchMatches))) {
            bestArch = arch; bestArchScore = score; bestArchMatches = matchedFiles
          }
        }
        if (bestArch != null) {
          val subjectMinHits = maxOf(2, ceil(size * 0.40).toInt())
          val subject = pickPhrase(rankedTerms(i, subjectMinHits, filenameOnly = true), 2, bestArch.blockedStems)
            .ifEmpty { pickPhrase(rankedTerms(i, subjectMinHits, filenameOnly = false), 2, bestArch.blockedStems) }
          return@map if (subject.isNotEmpty()) "${subject.joinToString(" ")} — ${bestArch.name}" else bestArch.name
        }

        val minHits = if (size >= 3) 2 else 1
        val ranked = rankedTerms(i, minHits).ifEmpty { rankedTerms(i, 1) }
        val chosenWords = pickPhrase(ranked, maxWords = 3)
        when {
          chosenWords.size >= 2 -> chosenWords.joinToString(" ")
          chosenWords.size == 1 -> "${chosenWords[0]} ${fallbackKindLabel(cluster)}"
          else -> fallbackTopicName(cluster)
        }
      }
    }

    private fun tokenizeForArchetypes(text: String): List<String> =
      CAMEL_BOUNDARY_RE.replace(text, " ").split(TOKEN_SPLIT_RE).mapNotNull { raw ->
        if (raw.isEmpty() || looksLikeIdOrGibberish(raw)) null else raw.lowercase(Locale.ROOT)
      }

    private fun tokenize(text: String): List<String> =
      CAMEL_BOUNDARY_RE.replace(text, " ").split(TOKEN_SPLIT_RE).mapNotNull { raw ->
        if (raw.isEmpty() || looksLikeIdOrGibberish(raw)) return@mapNotNull null
        val tok = raw.lowercase(Locale.ROOT)
        if (tok in STOPWORDS) null else tok
      }

    private fun prettyWord(word: String): String {
      val lower = word.lowercase(Locale.ROOT)
      if (lower in KNOWN_ACRONYMS) return lower.uppercase(Locale.ENGLISH)
      return lower.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ENGLISH) else it.toString() }
    }

    private fun fallbackKindLabel(files: List<IndexedFile>): String = when (files.groupingBy { it.kind }.eachCount().maxByOrNull { it.value }?.key ?: FileKind.OTHER) {
      FileKind.IMAGE -> "Photos"
      FileKind.SCREENSHOT -> "Screenshots"
      FileKind.DOCUMENT, FileKind.PDF -> "Documents"
      FileKind.VIDEO -> "Videos"
      FileKind.AUDIO -> "Audio"
      FileKind.OTHER -> "Files"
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
        throw IOException("Refused overwrite of existing destination")
      }
      try {
        Files.move(src, dest, StandardCopyOption.ATOMIC_MOVE)
      } catch (_: AtomicMoveNotSupportedException) {
        Files.move(src, dest)
      }
    }

    internal fun isSystemRoot(path: String): Boolean {
      val norm = runCatching { File(path).canonicalPath }.getOrDefault(path).replace('\\', '/').trimEnd('/')
      if (norm.isEmpty() || norm == "/") return true
      val lower = norm.lowercase(Locale.ROOT)
      val banned = listOf("/system", "/vendor", "/product", "/apex", "/proc", "/sys", "/dev", "/etc", "/bin", "/sbin", "/usr")
      return banned.any { p -> lower == p || lower.startsWith("$p/") }
    }

    private fun isTransientFolder(relPath: String): Boolean {
      val leaf = relPath.replace('\\', '/').trimEnd('/').substringAfterLast('/').lowercase(Locale.ROOT)
      return leaf in TRANSIENT_FOLDERS || "whatsapp" in leaf
    }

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
        val within = topBoundaries.any { b -> curPath == b || curPath.startsWith(b + File.separator) }
        if (!within) break
        val children = cur.listFiles() ?: break
        if (children.isNotEmpty()) break
        if (!runCatching { Files.deleteIfExists(cur.toPath()) }.getOrDefault(false)) break
        if (curPath in topBoundaries) break
        cur = cur.parentFile
      }
    }

    private fun fileTypeFolderName(kind: FileKind): String = when (kind) {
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
  }
}
