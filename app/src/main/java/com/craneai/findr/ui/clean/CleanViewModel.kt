package com.craneai.findr.ui.clean

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.craneai.findr.R
import com.craneai.findr.clean.CleanBucket
import com.craneai.findr.clean.CleanHubTab
import com.craneai.findr.clean.CleanSnapshot
import com.craneai.findr.clean.CleanSnapshotCache
import com.craneai.findr.clean.DataMapProjection
import com.craneai.findr.clean.DataMapProjector
import com.craneai.findr.clean.DuplicateGroup
import com.craneai.findr.clean.DuplicateScanner
import com.craneai.findr.clean.KeepReason
import com.craneai.findr.clean.OrgUndoJournal
import com.craneai.findr.clean.OrganizationApplyResult
import com.craneai.findr.clean.OrganizationPlan
import com.craneai.findr.clean.OrganizationUndoResult
import com.craneai.findr.clean.OrganizeEngine
import com.craneai.findr.clean.OrganizeStrategy
import com.craneai.findr.clean.SafeTrashHelper
import com.craneai.findr.clean.StoredOrgBatch
import com.craneai.findr.clean.TopicsEngine
import com.craneai.findr.clean.TopicsSnapshot
import com.craneai.findr.clean.TrashOutcome
import com.craneai.findr.core.BuildFlags
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.PrivacyCheck
import com.craneai.findr.core.SearchEngine
import com.craneai.findr.core.rethrowIfCancellationOrFatal
import com.craneai.findr.core.trawlExceptionHandler
import com.craneai.findr.engine.FindrEngine
import com.craneai.findr.ui.common.UserErrorMapper
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Abstraction over Clean Reclaim, Topics, Organize/Folder Magnet, and lazy Whole-Disk Data Map (real engine + test fakes). */
interface CleanService {
  suspend fun discoverTopics(includeSensitive: Boolean): TopicsSnapshot
  suspend fun buildDataMap(includeSensitive: Boolean): DataMapProjection
  suspend fun organizableFolders(includeSensitive: Boolean): List<Pair<String, Int>>
  suspend fun planOrganize(relFolder: String, strategy: OrganizeStrategy, includeSensitive: Boolean): OrganizationPlan?
  suspend fun applyOrganize(plan: OrganizationPlan, excludedFileIds: Set<Long>): OrganizationApplyResult
  suspend fun undoOrganize(batchId: String): OrganizationUndoResult
  suspend fun recentUndoBatches(): List<StoredOrgBatch>
  suspend fun scanClean(includeSensitive: Boolean, forceRefresh: Boolean = false): CleanSnapshot =
    CleanSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), 0, 0, 0L)
  suspend fun invalidateCleanSnapshotCache() {}
  suspend fun pruneTrashedFiles(files: List<IndexedFile>): TrashOutcome =
    TrashOutcome(files.map { it.id }, files.sumOf { it.sizeBytes })
  suspend fun deleteDirectFiles(files: List<IndexedFile>): TrashOutcome =
    TrashOutcome(files.map { it.id }, files.sumOf { it.sizeBytes })
}

class RealCleanService(
  private val app: Application,
  private val engine: SearchEngine,
) : CleanService {
  private val journal by lazy { OrgUndoJournal(File(app.filesDir, "org_undo.json")) }
  private val snapshotCache by lazy { CleanSnapshotCache(File(app.cacheDir, CleanSnapshotCache.FILENAME)) }

  private suspend fun storeOrNull() = (engine as? FindrEngine)?.awaitStore()

  override suspend fun discoverTopics(includeSensitive: Boolean): TopicsSnapshot = withContext(Dispatchers.IO) {
    val st = storeOrNull() ?: return@withContext TopicsSnapshot(emptyList(), emptyList(), 0, 0L)
    TopicsEngine(st, journal).discover(includeSensitive = includeSensitive)
  }

  override suspend fun buildDataMap(includeSensitive: Boolean): DataMapProjection = withContext(Dispatchers.IO) {
    val st = storeOrNull() ?: return@withContext DataMapProjection(emptyList(), emptyList(), emptyList(), 0L)
    val (snap, topicVecs) = TopicsEngine(st, journal).discoverWithVectors(includeSensitive = includeSensitive)
    DataMapProjector.projectWholeDisk(
      snapshot = snap,
      topicVectorsByFileId = topicVecs,
      store = st,
      includeSensitive = includeSensitive,
      maxPoints = DataMapProjector.defaultMaxPoints(BuildFlags.go),
    )
  }

  override suspend fun organizableFolders(includeSensitive: Boolean): List<Pair<String, Int>> = withContext(Dispatchers.IO) {
    val st = storeOrNull() ?: return@withContext emptyList()
    st.distinctOrganizableFolders(includeSensitive = includeSensitive)
  }

  override suspend fun planOrganize(
    relFolder: String,
    strategy: OrganizeStrategy,
    includeSensitive: Boolean,
  ): OrganizationPlan? = withContext(Dispatchers.IO) {
    val st = storeOrNull() ?: return@withContext null
    val files = st.filesInRelativeFolder(relFolder, includeSensitive = includeSensitive)
    if (files.isEmpty()) {
      return@withContext OrganizationPlan(
        sourceLabel = relFolder.trimEnd('/'),
        sourceRelFolder = relFolder,
        destinationRoot = File(OrganizeEngine.defaultStorageRoot(), relFolder.trimEnd('/')).absolutePath,
        strategy = strategy,
        folders = emptyList(),
        untouched = emptyList(),
        tookMs = 0L,
      )
    }
    OrganizeEngine(st, journal, context = app).plan(
      files = files,
      sourceRelFolder = relFolder,
      sourceLabel = relFolder.trimEnd('/'),
      strategy = strategy,
      includeSensitive = includeSensitive,
    )
  }

  override suspend fun applyOrganize(plan: OrganizationPlan, excludedFileIds: Set<Long>): OrganizationApplyResult = withContext(Dispatchers.IO) {
    val st = storeOrNull() ?: return@withContext OrganizationApplyResult(null, 0, 0, emptyList(), emptyList(), emptyMap())
    OrganizeEngine(st, journal, context = app).apply(plan, excludedFileIds = excludedFileIds)
  }

  override suspend fun undoOrganize(batchId: String): OrganizationUndoResult = withContext(Dispatchers.IO) {
    val st = storeOrNull() ?: return@withContext OrganizationUndoResult(batchId, 0, listOf(batchId), emptyMap())
    OrganizeEngine(st, journal, context = app).undo(batchId)
  }

  override suspend fun recentUndoBatches(): List<StoredOrgBatch> = withContext(Dispatchers.IO) {
    journal.listRecent(5)
  }

  override suspend fun scanClean(includeSensitive: Boolean, forceRefresh: Boolean): CleanSnapshot = withContext(Dispatchers.IO) {
    val st = storeOrNull() ?: return@withContext CleanSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), 0, 0, 0L)
    DuplicateScanner(st, context = app, snapshotCache = snapshotCache).scanSnapshot(
      includeSensitive = includeSensitive,
      forceRefresh = forceRefresh,
    )
  }

  override suspend fun invalidateCleanSnapshotCache() = withContext(Dispatchers.IO) {
    snapshotCache.invalidate()
  }

  override suspend fun pruneTrashedFiles(files: List<IndexedFile>): TrashOutcome = withContext(Dispatchers.IO) {
    if (files.isEmpty()) return@withContext TrashOutcome(emptyList(), 0L)
    val ids = files.map { it.id }
    val findr = engine as? FindrEngine
    if (findr != null) {
      findr.pruneDeletedFiles(ids)
    } else {
      storeOrNull()?.markDeleted(ids, checkpoint = true)
    }
    TrashOutcome(
      trashedIds = ids,
      trashedBytes = files.sumOf { it.sizeBytes },
    )
  }

  override suspend fun deleteDirectFiles(files: List<IndexedFile>): TrashOutcome = withContext(Dispatchers.IO) {
    val outcome = SafeTrashHelper.deleteDirectFiles(files, context = app)
    if (outcome.trashedIds.isNotEmpty()) {
      val findr = engine as? FindrEngine
      if (findr != null) {
        findr.pruneDeletedFiles(outcome.trashedIds)
      } else {
        storeOrNull()?.markDeleted(outcome.trashedIds, checkpoint = true)
      }
    }
    outcome
  }
}

data class CleanReclaimUiState(
  val activeTab: CleanHubTab = CleanHubTab.CLEAN,
  val activeBucket: CleanBucket? = null,
  val scanning: Boolean = false,
  val snapshot: CleanSnapshot? = null,
  val selectedIds: Set<Long> = emptySet(),
  val trashing: Boolean = false,
  val lastTrash: TrashOutcome? = null,
  val error: String? = null,
)

data class TopicsUiState(
  val loading: Boolean = false,
  val snapshot: TopicsSnapshot? = null,
  val selectedTopicId: String? = null,
  val error: String? = null,
)

data class OrganizeUiState(
  val loadingFolders: Boolean = false,
  val folders: List<Pair<String, Int>> = emptyList(),
  val selectedRelFolder: String? = null,
  val strategy: OrganizeStrategy = OrganizeStrategy.SMART_TOPICS_MAGNET,
  val scanning: Boolean = false,
  val applying: Boolean = false,
  val plan: OrganizationPlan? = null,
  val excludedFileIds: Set<Long> = emptySet(),
  val recentBatches: List<StoredOrgBatch> = emptyList(),
  val lastApply: OrganizationApplyResult? = null,
  val lastUndo: OrganizationUndoResult? = null,
  val error: String? = null,
)

data class DataMapUiState(
  val open: Boolean = false,
  val loading: Boolean = false,
  val projection: DataMapProjection? = null,
  val error: String? = null,
)

/**
 * Coordinates Virtual Topics, Clean & Organize (Folder Magnet + SparseTiledCsls), and the 100% lazy 7-tap
 * "Your Data Map" 3D Observatory. Data Map projection stays null until tap 7 and is freed immediately on close.
 */
class CleanViewModel(
  app: Application,
  private val engine: SearchEngine,
  private val service: CleanService = RealCleanService(app, engine),
) : AndroidViewModel(app) {

  /** On-demand privacy scorer forwarded to [com.craneai.findr.ui.common.PreviewBlur] for blur-until-scored parity. */
  val privacyCheck: PrivacyCheck get() = engine.privacyCheck

  private val errHandler = trawlExceptionHandler(TAG) { t ->
    Log.w(TAG, "clean action error: ${t.javaClass.simpleName}")
  }

  private val _topics = MutableStateFlow(TopicsUiState())
  val topics: StateFlow<TopicsUiState> = _topics.asStateFlow()

  private val _clean = MutableStateFlow(CleanReclaimUiState())
  val clean: StateFlow<CleanReclaimUiState> = _clean.asStateFlow()

  private val _organize = MutableStateFlow(OrganizeUiState())
  val organize: StateFlow<OrganizeUiState> = _organize.asStateFlow()

  private val _dataMap = MutableStateFlow(DataMapUiState())
  val dataMap: StateFlow<DataMapUiState> = _dataMap.asStateFlow()

  private var topicsJob: Job? = null
  private var cleanJob: Job? = null
  private var foldersJob: Job? = null
  private var scanJob: Job? = null
  private var dataMapJob: Job? = null
  private var pendingTrashBatch: Pair<List<IndexedFile>, List<IndexedFile>>? = null

  fun stagePendingTrash(mediaStoreFiles: List<IndexedFile>, directFiles: List<IndexedFile>) {
    pendingTrashBatch = mediaStoreFiles to directFiles
  }

  fun consumePendingTrash(): Pair<List<IndexedFile>, List<IndexedFile>>? {
    val batch = pendingTrashBatch
    pendingTrashBatch = null
    return batch
  }

  private val topicsGen = AtomicLong(0L)
  private val cleanGen = AtomicLong(0L)
  private val foldersGen = AtomicLong(0L)
  private val scanGen = AtomicLong(0L)
  private val dataMapGen = AtomicLong(0L)

  init {
    // Scrub cached Topics, Organize plans, and Data Map immediately whenever sensitive-file visibility changes!
    viewModelScope.launch(errHandler) {
      combine(
        engine.settings.map { it.showSensitive },
        engine.sensitiveRevealed,
      ) { showSensitive, revealed -> showSensitive || revealed }
        .distinctUntilChanged()
        .drop(1)
        .collect {
          clearAllCachesForVisibilityChange()
        }
    }
  }

  private fun clearAllCachesForVisibilityChange() {
    topicsJob?.cancel(); topicsJob = null; topicsGen.incrementAndGet()
    cleanJob?.cancel(); cleanJob = null; cleanGen.incrementAndGet()
    foldersJob?.cancel(); foldersJob = null; foldersGen.incrementAndGet()
    scanJob?.cancel(); scanJob = null; scanGen.incrementAndGet()
    closeDataMap()
    viewModelScope.launch(errHandler) { service.invalidateCleanSnapshotCache() }
    _topics.value = TopicsUiState()
    _clean.value = CleanReclaimUiState(activeTab = _clean.value.activeTab)
    _organize.value = OrganizeUiState(strategy = _organize.value.strategy)
  }

  private fun invalidateTopicsCache() {
    topicsJob?.cancel(); topicsJob = null; topicsGen.incrementAndGet()
    _topics.value = TopicsUiState()
  }

  private fun invalidateCleanCache() {
    cleanJob?.cancel(); cleanJob = null; cleanGen.incrementAndGet()
    viewModelScope.launch(errHandler) { service.invalidateCleanSnapshotCache() }
    _clean.value = _clean.value.copy(snapshot = null, selectedIds = emptySet(), lastTrash = null, error = null)
  }

  private fun invalidateOrganizeCache() {
    foldersJob?.cancel(); foldersJob = null; foldersGen.incrementAndGet()
    scanJob?.cancel(); scanJob = null; scanGen.incrementAndGet()
    _organize.value = OrganizeUiState(strategy = _organize.value.strategy)
  }

  fun selectHubTab(tab: CleanHubTab) {
    _clean.value = _clean.value.copy(
      activeTab = tab,
      activeBucket = if (tab == CleanHubTab.ORGANIZE) null else _clean.value.activeBucket,
      selectedIds = if (tab == CleanHubTab.ORGANIZE) emptySet() else _clean.value.selectedIds,
    )
    if (tab == CleanHubTab.CLEAN) {
      loadClean(false)
    } else {
      loadOrganizeFolders(false)
    }
  }

  /**
   * Opens [bucket] inside the Clean tab:
   *  - `EXACT_DUPLICATES` & `SIMILAR_PHOTOS` automatically pre-select safe extra copies (`!keepRecommended && !PROJECT_ASSET`).
   *  - `LARGE_FILES`, `OLD_SCREENSHOTS`, and `null` (Overview) always start unselected (`emptySet()`).
   */
  fun openCleanBucket(bucket: CleanBucket?) {
    val defaultSelected = defaultSelectionForBucket(bucket, _clean.value.snapshot)
    _clean.value = _clean.value.copy(
      activeTab = CleanHubTab.CLEAN,
      activeBucket = bucket,
      selectedIds = defaultSelected,
      error = null,
    )
  }

  fun loadClean(force: Boolean = false) {
    if (!force && (_clean.value.scanning || _clean.value.snapshot != null)) return
    cleanJob?.cancel()
    val gen = cleanGen.incrementAndGet()
    _clean.value = _clean.value.copy(scanning = true, error = null, selectedIds = emptySet())
    cleanJob = viewModelScope.launch(errHandler) {
      try {
        val snap = service.scanClean(includeSensitive(), forceRefresh = force)
        if (cleanGen.get() != gen) return@launch
        val autoSel = defaultSelectionForBucket(_clean.value.activeBucket, snap)
        _clean.value = _clean.value.copy(scanning = false, snapshot = snap, selectedIds = autoSel, error = null)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (cleanGen.get() != gen) return@launch
        _clean.value = _clean.value.copy(
          scanning = false,
          error = UserErrorMapper.toUserMessage(getApplication(), t, R.string.err_generic_action_failed),
        )
      }
    }
  }

  fun toggleCleanSelected(fileId: Long) {
    val cur = _clean.value.selectedIds
    val next = if (fileId in cur) cur - fileId else cur + fileId
    _clean.value = _clean.value.copy(selectedIds = next)
  }

  /** Atomically applies selection changes from the 50/50 Split Loupe (`Keep Top` / `Keep Bottom`). */
  fun applyCleanSelectionDelta(addIds: Set<Long>, removeIds: Set<Long>) {
    if (addIds.isEmpty() && removeIds.isEmpty()) return
    val next = (_clean.value.selectedIds - removeIds) + addIds
    _clean.value = _clean.value.copy(selectedIds = next)
  }

  fun selectRecommendedInBucket(bucket: CleanBucket) {
    val snap = _clean.value.snapshot ?: return
    val recommendedIds = when (bucket) {
      CleanBucket.EXACT_DUPLICATES -> safeExtraIds(snap.exactGroups)
      CleanBucket.SIMILAR_PHOTOS -> safeExtraIds(snap.similarGroups)
      CleanBucket.OLD_SCREENSHOTS -> snap.oldScreenshots.map { it.id }.toSet()
      CleanBucket.LARGE_FILES -> emptySet()
    }
    _clean.value = _clean.value.copy(selectedIds = recommendedIds)
  }

  private fun defaultSelectionForBucket(bucket: CleanBucket?, snap: CleanSnapshot?): Set<Long> {
    if (bucket == null || snap == null) return emptySet()
    return when (bucket) {
      CleanBucket.EXACT_DUPLICATES -> safeExtraIds(snap.exactGroups)
      CleanBucket.SIMILAR_PHOTOS -> safeExtraIds(snap.similarGroups)
      CleanBucket.LARGE_FILES, CleanBucket.OLD_SCREENSHOTS -> emptySet()
    }
  }

  private fun safeExtraIds(groups: List<DuplicateGroup>): Set<Long> =
    groups
      .flatMap { g -> g.items.filter { !it.keepRecommended && it.keepReason != KeepReason.PROJECT_ASSET }.map { it.file.id } }
      .toSet()

  fun toggleGroupRecommended(group: DuplicateGroup) {
    val removable = group.items.filterNot { it.keepRecommended }.map { it.file.id }
    if (removable.isEmpty()) return
    val cur = _clean.value.selectedIds
    val allSelected = removable.all { it in cur }
    val next = if (allSelected) cur - removable.toSet() else cur + removable
    _clean.value = _clean.value.copy(selectedIds = next)
  }

  fun clearCleanSelection() {
    _clean.value = _clean.value.copy(selectedIds = emptySet())
  }

  fun dismissCleanBanner() {
    _clean.value = _clean.value.copy(lastTrash = null, error = null)
  }

  /** Returns the currently selected [IndexedFile]s inside [activeBucket], deduplicated by id. */
  fun selectedFilesInActiveBucket(): List<IndexedFile> {
    val snap = _clean.value.snapshot ?: return emptyList()
    val sel = _clean.value.selectedIds
    if (sel.isEmpty()) return emptyList()
    val pool = when (_clean.value.activeBucket) {
      CleanBucket.EXACT_DUPLICATES -> snap.exactGroups.flatMap { g -> g.items.map { it.file } }
      CleanBucket.SIMILAR_PHOTOS -> snap.similarGroups.flatMap { g -> g.items.map { it.file } }
      CleanBucket.LARGE_FILES -> snap.largeFiles
      CleanBucket.OLD_SCREENSHOTS -> snap.oldScreenshots
      null -> emptyList()
    }
    return pool.filter { it.id in sel }.distinctBy { it.id }
  }

  /**
   * Called after Android 11+ `MediaStore.createTrashRequest` completes with `RESULT_OK`, PLUS handles any
   * remaining non-MediaStore `directFiles` in the same operation.
   */
  fun finalizeTrashBatch(mediaStoreTrashed: List<IndexedFile>, directFiles: List<IndexedFile>) {
    if (_clean.value.trashing) return
    if (mediaStoreTrashed.isEmpty() && directFiles.isEmpty()) return
    _clean.value = _clean.value.copy(trashing = true, error = null, lastTrash = null)
    viewModelScope.launch(errHandler) {
      try {
        val msOutcome = if (mediaStoreTrashed.isNotEmpty()) {
          service.pruneTrashedFiles(mediaStoreTrashed)
        } else {
          TrashOutcome(emptyList(), 0L)
        }
        val directOutcome = if (directFiles.isNotEmpty()) {
          service.deleteDirectFiles(directFiles)
        } else {
          TrashOutcome(emptyList(), 0L)
        }
        val combinedIds = (msOutcome.trashedIds + directOutcome.trashedIds).distinct()
        val combinedBytes = msOutcome.trashedBytes + directOutcome.trashedBytes
        val combinedFailed = msOutcome.failedNames + directOutcome.failedNames
        val combinedErrors = LinkedHashMap<String, String>().apply {
          putAll(msOutcome.errors)
          putAll(directOutcome.errors)
        }
        val combined = TrashOutcome(
          trashedIds = combinedIds,
          trashedBytes = combinedBytes,
          failedNames = combinedFailed,
          errors = combinedErrors,
        )
        val trashedSet = combinedIds.toSet()
        val pruned = _clean.value.snapshot?.let { SafeTrashHelper.pruneSnapshot(it, trashedSet) }
        if (trashedSet.isNotEmpty()) {
          service.invalidateCleanSnapshotCache()
          invalidateTopicsCache()
          invalidateOrganizeCache()
        }
        val errorMsg = if (combinedFailed.isNotEmpty()) {
          getApplication<Application>().getString(R.string.clean_trash_partial_error, combinedFailed.size)
        } else {
          null
        }
        _clean.value = _clean.value.copy(
          trashing = false,
          snapshot = pruned,
          selectedIds = _clean.value.selectedIds - trashedSet,
          lastTrash = if (combinedIds.isNotEmpty()) combined else null,
          error = errorMsg,
        )
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        _clean.value = _clean.value.copy(
          trashing = false,
          error = UserErrorMapper.toUserMessage(getApplication(), t, R.string.err_generic_action_failed),
        )
      }
    }
  }

  fun reportTrashCancelled() {
    _clean.value = _clean.value.copy(trashing = false)
  }

  private fun includeSensitive(): Boolean =
    engine.settings.value.showSensitive || engine.sensitiveRevealed.value

  fun loadTopics(force: Boolean = false) {
    if (!force && (_topics.value.loading || _topics.value.snapshot != null)) return
    topicsJob?.cancel()
    val gen = topicsGen.incrementAndGet()
    _topics.value = _topics.value.copy(loading = true, error = null)
    topicsJob = viewModelScope.launch(errHandler) {
      try {
        val snap = service.discoverTopics(includeSensitive())
        if (topicsGen.get() != gen) return@launch
        _topics.value = _topics.value.copy(loading = false, snapshot = snap, error = null)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (topicsGen.get() != gen) return@launch
        _topics.value = _topics.value.copy(
          loading = false,
          error = UserErrorMapper.toUserMessage(getApplication(), t, R.string.err_generic_action_failed),
        )
      }
    }
  }

  fun selectTopic(topicId: String?) {
    _topics.value = _topics.value.copy(selectedTopicId = topicId)
  }

  fun loadOrganizeFolders(force: Boolean = false) {
    if (!force && (_organize.value.loadingFolders || _organize.value.folders.isNotEmpty())) return
    foldersJob?.cancel()
    val gen = foldersGen.incrementAndGet()
    _organize.value = _organize.value.copy(loadingFolders = true, error = null)
    foldersJob = viewModelScope.launch(errHandler) {
      try {
        val folders = service.organizableFolders(includeSensitive())
        val batches = service.recentUndoBatches()
        if (foldersGen.get() != gen) return@launch
        val chosen = _organize.value.selectedRelFolder?.takeIf { sel -> folders.any { it.first == sel } }
          ?: folders.firstOrNull { it.first.equals("Download/", ignoreCase = true) || it.first.equals("Downloads/", ignoreCase = true) }?.first
          ?: folders.firstOrNull()?.first
        _organize.value = _organize.value.copy(
          loadingFolders = false,
          folders = folders,
          selectedRelFolder = chosen,
          recentBatches = batches,
          error = null,
        )
        if (chosen != null) scanFolder(chosen, _organize.value.strategy)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (foldersGen.get() != gen) return@launch
        _organize.value = _organize.value.copy(
          loadingFolders = false,
          error = UserErrorMapper.toUserMessage(getApplication(), t, R.string.err_generic_action_failed),
        )
      }
    }
  }

  fun selectFolder(relFolder: String) {
    _organize.value = _organize.value.copy(
      selectedRelFolder = relFolder,
      plan = null,
      excludedFileIds = emptySet(),
      lastApply = null,
      lastUndo = null,
      error = null,
    )
    scanFolder(relFolder, _organize.value.strategy)
  }

  fun selectStrategy(strategy: OrganizeStrategy) {
    _organize.value = _organize.value.copy(
      strategy = strategy,
      plan = null,
      excludedFileIds = emptySet(),
      lastApply = null,
      lastUndo = null,
      error = null,
    )
    _organize.value.selectedRelFolder?.let { scanFolder(it, strategy) }
  }

  fun scanFolder(relFolder: String, strategy: OrganizeStrategy = _organize.value.strategy) {
    scanJob?.cancel()
    val gen = scanGen.incrementAndGet()
    _organize.value = _organize.value.copy(scanning = true, error = null, excludedFileIds = emptySet())
    scanJob = viewModelScope.launch(errHandler) {
      try {
        val plan = service.planOrganize(relFolder, strategy, includeSensitive())
        if (scanGen.get() != gen) return@launch
        _organize.value = _organize.value.copy(scanning = false, plan = plan, error = null)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (scanGen.get() != gen) return@launch
        _organize.value = _organize.value.copy(
          scanning = false,
          error = UserErrorMapper.toUserMessage(getApplication(), t, R.string.err_generic_action_failed),
        )
      }
    }
  }

  fun toggleFileExcluded(fileId: Long) {
    val cur = _organize.value.excludedFileIds
    val next = if (fileId in cur) cur - fileId else cur + fileId
    _organize.value = _organize.value.copy(excludedFileIds = next)
  }

  fun applyCurrentPlan() {
    val plan = _organize.value.plan ?: return
    if (_organize.value.applying || _organize.value.scanning) return
    scanJob?.cancel(); scanJob = null; scanGen.incrementAndGet()
    _organize.value = _organize.value.copy(applying = true, error = null, lastUndo = null)
    viewModelScope.launch(errHandler) {
      try {
        val res = service.applyOrganize(plan, _organize.value.excludedFileIds)
        val batches = service.recentUndoBatches()
        val folders = service.organizableFolders(includeSensitive())
        val firstErr = res.errors.values.firstOrNull()
        if (res.movedCount > 0) {
          invalidateTopicsCache()
          invalidateCleanCache()
        }
        _organize.value = _organize.value.copy(
          applying = false,
          lastApply = res,
          recentBatches = batches,
          folders = folders,
          error = if (res.movedCount == 0 && firstErr != null) firstErr else null,
        )
        _organize.value.selectedRelFolder?.let { scanFolder(it, _organize.value.strategy) }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        _organize.value = _organize.value.copy(
          applying = false,
          error = UserErrorMapper.toUserMessage(getApplication(), t, R.string.err_generic_action_failed),
        )
      }
    }
  }

  fun undoBatch(batchId: String) {
    if (_organize.value.applying) return
    scanJob?.cancel(); scanJob = null; scanGen.incrementAndGet()
    _organize.value = _organize.value.copy(applying = true, error = null, lastApply = null)
    viewModelScope.launch(errHandler) {
      try {
        val res = service.undoOrganize(batchId)
        val batches = service.recentUndoBatches()
        val folders = service.organizableFolders(includeSensitive())
        val firstErr = res.errors.values.firstOrNull()
        if (res.restoredCount > 0) {
          invalidateTopicsCache()
          invalidateCleanCache()
        }
        _organize.value = _organize.value.copy(
          applying = false,
          lastUndo = res,
          recentBatches = batches,
          folders = folders,
          error = if (res.restoredCount == 0 && firstErr != null) firstErr else null,
        )
        _organize.value.selectedRelFolder?.let { scanFolder(it, _organize.value.strategy) }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        _organize.value = _organize.value.copy(
          applying = false,
          error = UserErrorMapper.toUserMessage(getApplication(), t, R.string.err_generic_action_failed),
        )
      }
    }
  }

  /** Strictly lazy 7-tap Data Map launch: cancels any prior job and does zero work until tap 7. */
  fun openDataMap() {
    dataMapJob?.cancel()
    val gen = dataMapGen.incrementAndGet()
    _dataMap.value = DataMapUiState(open = true, loading = true, projection = null, error = null)
    dataMapJob = viewModelScope.launch(errHandler) {
      try {
        val proj = service.buildDataMap(includeSensitive())
        if (dataMapGen.get() != gen || !_dataMap.value.open) return@launch
        _dataMap.value = DataMapUiState(open = true, loading = false, projection = proj, error = null)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (dataMapGen.get() != gen || !_dataMap.value.open) return@launch
        _dataMap.value = DataMapUiState(
          open = true,
          loading = false,
          projection = null,
          error = UserErrorMapper.toUserMessage(getApplication(), t, R.string.err_generic_action_failed),
        )
      }
    }
  }

  /** Immediately cancels any in-flight build and drops the entire Data Map projection so zero memory lingers. */
  fun closeDataMap() {
    dataMapJob?.cancel()
    dataMapJob = null
    dataMapGen.incrementAndGet()
    _dataMap.value = DataMapUiState(open = false, loading = false, projection = null, error = null)
  }

  companion object {
    private const val TAG = "CleanViewModel"
  }
}
