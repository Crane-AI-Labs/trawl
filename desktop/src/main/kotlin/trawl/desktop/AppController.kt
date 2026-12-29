package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.LearningSpeed
import com.craneai.findr.core.Locator
import com.craneai.findr.core.ModelChoice
import com.craneai.findr.core.ModelPlan
import com.craneai.findr.engine.BundleClass
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.SortOrder
import com.craneai.findr.core.DatePreset
import com.craneai.findr.engine.BundleResult
import com.craneai.findr.engine.IndexPause
import com.craneai.findr.index.IndexStore
import com.craneai.findr.core.PackIds
import java.util.concurrent.atomic.AtomicBoolean
import trawl.desktop.privacy.OrtPrivateScorer
import trawl.desktop.privacy.OsUnlocks
import trawl.desktop.privacy.PrivacyController
import trawl.desktop.privacy.PrivacyIndex
import trawl.desktop.privacy.PrivacyPackFiles
import trawl.desktop.privacy.PrivacyPass
import trawl.desktop.privacy.PrivacyRuntime
import trawl.desktop.privacy.PrivacyStore
import trawl.desktop.privacy.StorePrivacyIndex
import java.io.File
import java.time.LocalDate
import java.net.URI
import java.nio.file.Paths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Screen { FIRST_RUN, MAIN, SETTINGS, LICENCES, CLEAN }

/** One line of the first-run folder list. */
data class FolderChoice(val path: String, val checked: Boolean, val exists: Boolean)

/** One result row, flattened from the phone's SearchHit so the window holds no engine types. */
data class ResultRow(
  val file: IndexedFile,
  val snippet: String?,
  val reason: MatchReason?,
  val page: Int?,
  /** False for the weaker matches that sit under the fold. */
  val strong: Boolean,
  /** Where in a video or recording the match is (ms), for the "at 1:23" badge. Null for every other kind. */
  val startMs: Long? = null,
)

data class ResultsUi(
  val query: String = "",
  val rows: List<ResultRow> = emptyList(),
  val tookMs: Long = 0,
  val indexIncomplete: Boolean = false,
  // ---- SEARCH PACKAGE (A): what the list was made for ----
  /** False while the words-only answer is shown and the meaning answer is still coming (the list may grow; the selection does not move). */
  val complete: Boolean = true,
  /** Sensitive files left out of Recent (the count the lock would open). */
  val hiddenCount: Int = 0,
  /** The order the list is in, and the date it is limited to. */
  val sort: SortOrder = SortOrder.BEST,
  val date: ActiveDate? = null,
  /** "Find similar" is showing this file's neighbours. */
  val similar: SimilarTo? = null,
  /** True for the Recent list (no words, no "Find similar"); a date phrase on its own is still a Recent list. */
  val browse: Boolean = query.isBlank() && similar == null,
  /** How far the computer's clock is behind its own files (ms), so an age never counts from a wrong "now". */
  val skewMs: Long = 0,
  /** The words searched (the query without a date phrase). */
  val words: String = query,
  /** True while more keyset-paginated browse rows exist in SQLite beyond [rows]. */
  val hasMoreBrowse: Boolean = false,
  /** True while the next 120-row browse page is currently being fetched. */
  val loadingMoreBrowse: Boolean = false,
  /** Active kind chip & subtype that produced this snapshot, for explicit scroll-reset keying. */
  val filter: KindFilter = KindFilter.ALL,
  val subType: FileSubType? = null,
  /** Monotonic epoch bumped ONLY on full list replacements (never on infinite-scroll page appends). */
  val epoch: Long = 0L,
  /** Non-empty ONLY when this emission appends a page onto [epoch], enabling O(pageSize) UI layout updates. */
  val appendedTail: List<ResultRow> = emptyList(),
  /** True when any row in [rows] is marked sensitive (maintained incrementally in O(pageSize)). */
  val hasSensitive: Boolean = false,
  /** Subset of [rows] with non-null `looksPrivate` scores (maintained incrementally in O(pageSize) so HiddenChip never scans 5,000 normal photos). */
  val privateCandidateFiles: List<IndexedFile> = emptyList(),
) {
  val browsing: Boolean get() = browse
}

/** What the filter bar shows about the question, ahead of the answer: sort, date, "Find similar". Changes the instant a key is typed or a chip is clicked. */
data class ViewUi(
  val sort: SortOrder = SortOrder.NEWEST,
  val date: ActiveDate? = null,
  val similar: SimilarTo? = null,
  val browse: Boolean = true,
)

/**
 * Snapshot captured right before entering "Find similar" so clearing the chip or pressing Backspace
 * restores the exact prior query, filter, subtype, selected file, and list scroll position.
 */
data class SimilarReturnState(
  val query: String,
  val filter: KindFilter,
  val subType: FileSubType?,
  val selectedId: Long?,
  val scrollIndex: Int,
  val scrollOffset: Int,
)

/** What Trawl keeps on disk and how many files of each kind it knows, for Settings. */
data class StorageUi(
  val indexBytes: Long = 0,
  val modelBytes: Long = 0,
  val cacheBytes: Long = 0,
  /** Measured SQLite DB + WAL + SHM bytes (words & text index). */
  val textDbBytes: Long = 0,
  /** Measured `vectors.bin` (+ `vectors-quick.bin`) bytes (compact SQ8 meaning index). */
  val sq8VectorBytes: Long = 0,
  /** Measured `vectors_fp16.bin` sidecar bytes (full-precision FP16 detail; 0 when Compact or not offloaded). */
  val fp16VectorBytes: Long = 0,
  val photos: Int = 0,
  val screenshots: Int = 0,
  val documents: Int = 0,
  val videos: Int = 0,
  val recordings: Int = 0,
) {
  val totalFiles: Int get() = photos + screenshots + documents + videos + recordings
  val totalBytes: Long get() = indexBytes + modelBytes + cacheBytes
}

data class ModelUi(
  val installed: String? = null,
  /** A trawl-models zip found in Downloads, waiting to be installed. */
  val found: File? = null,
  val installing: Boolean = false,
  val done: Long = 0,
  val total: Long = 0,
  /** Already in the person's words: why it was refused, or that it worked. */
  val message: String? = null,
  val failed: Boolean = false,
  /** Name and modified time of [found], so an old refusal is cleared when a different file turns up. */
  val foundStamp: String? = null,
  /** F3: the zip that was just installed, still in the person's folder. Set only after a good install; cleared by "Delete it", "Keep it" or a new install. */
  val zipOffer: File? = null,
  /** The pack choice is asked on a computer that can hold either pack; a small one is always on Save data and is not asked. */
  val offered: Boolean = false,
  /** The pack in force: the person's answer, else what is installed, else Standard. */
  val choice: ModelChoice = ModelChoice.STANDARD,
  /** What the models on this computer are (null: none installed). */
  val installedChoice: ModelChoice? = null,
  /** The file the person is told to get for [choice]. */
  val fileName: String = "trawl-models.zip",
)

/** State of the opt-in Local MCP server shown in Settings -> AI Agent Access (MCP). */
data class McpUi(
  val enabled: Boolean = false,
  val httpRunning: Boolean = false,
  val port: Int = Settings.DEFAULT_MCP_PORT,
  val token: String = "",
  val executablePath: String = Platform.mcpExecutablePath(),
  val error: String? = null,
  val cliInstalled: Boolean = false,
  val cliLinkPath: String? = null,
)

/**
 * Everything the window shows and does, as state and functions, with no UI types in it (so the same controller drives the window, the
 * demo and the tests). It owns the index service, the watcher and the settings file, and it is the only thing that talks to the OS
 * to open a file.
 */
class AppController(
  val dataDir: File,
  private val userFolders: Platform.UserFolders = Platform.userFolders(),
  logSink: (String) -> Unit = { System.err.println("[trawl] $it") },
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + trawlExceptionHandler("controller")),
  shredFile: (File) -> Long = com.craneai.findr.search.VectorFile::shred,
) : AutoCloseable {
  /** Every line the app writes about itself goes through here: made safe (no names, no paths), kept in logs/trawl.log, passed to [logSink]. */
  val appLog = AppLog(File(dataDir, "logs"), sink = logSink)
  private val log: (String) -> Unit = appLog::log
  private val settingsStore = SettingsStore(dataDir)
  private val modelSetup = ModelSetup(dataDir)
  val modelsDir = File(dataDir, "models")

  /** The still frame on a video's result row (B9): its own decoder process, so the list never waits behind the index worker. */
  val frames = FrameThumbs({ MediaDecoders.choose(dataDir) })

  /** Continuous 24-30 FPS hardware-decoded video preview surface (own helper process, zero contention with [frames]). */
  val videoStreamPlayer = VideoStreamPlayer({ MediaDecoders.choose(dataDir) })

  /** Plays a stretch of a recording or video from a moment, for the previews (the main window's and the quick panel's share it, so only one thing sounds at a time). */
  val previewPlayer = PreviewPlayer(
    decoder = { MediaDecoders.choose(dataDir) },
    output = { JavaSoundOut.open(AudioSpec.ASR_16K_MONO) },
    stereoOutput = { JavaSoundOut.open(AudioSpec.PLAYBACK_44K_STEREO) },
    onStop = { videoStreamPlayer.stop() },
  )

  /**
   * Privacy (package B): the app lock, the sensitive marks and the blur. Built before the index so the index can ask it, at every search,
   * whether sensitive files may be included, and can hand it each index it opens.
   */
  val privacy = PrivacyController(PrivacyStore(dataDir), OsUnlocks.choose(dataDir))
  @Volatile private var privacyIndex: PrivacyIndex? = null
  @Volatile private var privacyStore: IndexStore? = null
  private val indexAccess = IndexAccess()
  private val _forgetting = MutableStateFlow(false)
  val forgetting: StateFlow<Boolean> = _forgetting.asStateFlow()
  private val passRunning = AtomicBoolean(false)
  @Volatile private var passStop = false
  @Volatile private var passThread: Thread? = null
  private var stopPrivacyWatch: () -> Unit = {}

  /** Goes up when something other than the query, the filter or the index changed what the list should show (a lock, a reveal, a mark, the pack). */
  private val refresh = MutableStateFlow(0)
  private fun refreshResults() { refresh.update { it + 1 } }

  /**
   * Add-ons (Privacy pack + the 5 optional East African speech language packs): added from files on disk, never downloaded.
   * Removing a pack releases any native ONNX/sherpa handle before files are deleted; adding a speech pack activates it and queues
   * previously skipped non-English audio/video files for re-transcription.
   */
  val addOns = AddOnManager(
    modelsDir = modelsDir,
    downloads = { listOf(userFolders.downloads, userFolders.documents) },
    choices = privacy,
    host = AddOnHost(
      releaseForRemoval = { id ->
        if (id == PackIds.PRIVACY) {
          stopPass()
          privacyIndex?.clearLooksPrivate()
          refreshResults()
        } else if (id in DesktopSpeechPacks.IDS) {
          service.releaseLocalSpeech()
          if (_settings.value.speechPack == id) save(_settings.value.copy(speechPack = null))
        }
      },
      changed = {
        refreshResults()
        startPass()
        syncSpeechPackAfterAddOnChange()
      },
    ),
    log = log,
  )

  private val initialSettings: Settings = settingsStore.load()
  val service = IndexService(
    dataDir, log, ocrChoice = { Ocrs.choose(dataDir) },
    onStoreOpened = ::bindPrivacy,
    includeSensitive = { privacy.revealed.value && !privacy.locked.value },
    access = indexAccess, shredFile = shredFile,
    initialCompactVectors = initialSettings.compactVectors,
  )
  @Volatile private var skippedPaths: List<java.nio.file.Path> = emptyList()
  @Volatile private var skippedFilePaths: Set<java.nio.file.Path> = emptySet()
  private val watcher = FolderWatcher(log = log, ignore = { Scope.isSkipped(it, skippedPaths) || Scope.isSkippedFile(it, skippedFilePaths) }, onDirty = { service.reconcile(it) })
    .also { w -> service.onWalked = { dir, ms -> w.walked(dir, ms) } }
  init {
    // "Removed 4,213 files from skipped folders": the line the window shows when a skipped folder has taken files out of the index.
    service.onPurged = { n, _ -> say(tn("skipped_removed", n, java.text.NumberFormat.getIntegerInstance().format(n)), good = true) }
    service.onLargeFolder = ::onLargeFolderDetected
  }
  val ocrKind: String = Ocrs.kind()

  /** Crash reports and the problem report: counts and error classes, never names or contents. */
  val reporter: Reporter = Reporter.forDataDir(dataDir, appLog, ::facts, ::privacyFlags)

  /** "Start Trawl when I sign in": offered only from an installed copy (a plain `java` run has no launcher to register). Off until switched on; the system is the record. */
  val autostartAvailable: Boolean = Autostart.launcher() != null
  private val _autostart = MutableStateFlow(autostartAvailable && Autostart.isOn())
  val autostart: StateFlow<Boolean> = _autostart.asStateFlow()

  fun setAutostart(on: Boolean) {
    if (!autostartAvailable) return
    scope.launch(Dispatchers.IO) {
      val ok = Autostart.apply(on, Autostart.launcher())
      _autostart.value = Autostart.isOn()
      if (!ok) { log("start at sign-in: could not switch ${if (on) "on" else "off"}"); say(t("settings_startup_failed")) }
    }
  }

  private val _settings = MutableStateFlow(initialSettings)
  val settings: StateFlow<Settings> = _settings.asStateFlow()

  private val _screen = MutableStateFlow(if (_settings.value.onboarded) Screen.MAIN else Screen.FIRST_RUN)
  val screen: StateFlow<Screen> = _screen.asStateFlow()

  /**
   * Whether the 4-card Quick Tour dialog is currently open.
   * Auto-opens ONLY for fresh first-run users (`onboarded == true && tourDismissed == false`);
   * upgraded existing users (`tourDismissed == null`) never see it automatically.
   */
  private val _tourOpen = MutableStateFlow(initialSettings.onboarded && initialSettings.tourDismissed == false)
  val tourOpen: StateFlow<Boolean> = _tourOpen.asStateFlow()

  private val _choices = MutableStateFlow(userFolders.all.map { FolderChoice(it.absolutePath, it.isDirectory, it.isDirectory) })
  val choices: StateFlow<List<FolderChoice>> = _choices.asStateFlow()

  private val _query = MutableStateFlow("")
  val query: StateFlow<String> = _query.asStateFlow()
  private val _filter = MutableStateFlow(KindFilter.ALL)
  val filter: StateFlow<KindFilter> = _filter.asStateFlow()
  private val _subType = MutableStateFlow<FileSubType?>(null)
  val subType: StateFlow<FileSubType?> = _subType.asStateFlow()
  private val _results = MutableStateFlow(ResultsUi())
  val results: StateFlow<ResultsUi> = _results.asStateFlow()

  val index: StateFlow<IndexUi> = service.ui

  private val _model = MutableStateFlow(ModelUi())
  val model: StateFlow<ModelUi> = _model.asStateFlow()

  private val _watch = MutableStateFlow(WatchInfo())
  val watch: StateFlow<WatchInfo> = _watch.asStateFlow()

  private val largeFolderLock = Any()
  private val largeFolderQueue = ArrayDeque<LargeFolderAlert>()
  private val largeFolderSeenThisRun = HashSet<String>()
  private val _largeFolderAlert = MutableStateFlow<LargeFolderAlert?>(null)
  /** Active large-folder warning banner for the main window (one at a time, persisted once answered so we never nag twice). */
  val largeFolderAlert: StateFlow<LargeFolderAlert?> = _largeFolderAlert.asStateFlow()
  @Volatile internal var notifyLargeFolder: (title: String, body: String) -> Unit = { title, body ->
    scope.launch(Dispatchers.IO) { OsNotifier.notify(title, body) }
  }

  private val _notice = MutableStateFlow<String?>(null)
  val notice: StateFlow<String?> = _notice.asStateFlow()
  /** True when the notice is good news ("Copied"), so it is drawn with the check and not the warning. */
  private val _noticeGood = MutableStateFlow(false)
  val noticeGood: StateFlow<Boolean> = _noticeGood.asStateFlow()

  private val _folderCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
  val folderCounts: StateFlow<Map<String, Int>> = _folderCounts.asStateFlow()

  private val _storage = MutableStateFlow(StorageUi())
  val storage: StateFlow<StorageUi> = _storage.asStateFlow()

  // ---- opt-in Local MCP server (strictly OFF by default; zero sockets opened unless enabled) ----
  private val mcpLock = Any()
  private val mcpTokenStore = trawl.desktop.mcp.McpTokenStore(dataDir)
  @Volatile private var mcpToken: String = ""
  @Volatile private var mcpHttpServer: trawl.desktop.mcp.McpHttpServer? = null
  private val _mcp = MutableStateFlow(McpUi(enabled = _settings.value.mcpEnabled, port = _settings.value.mcpPort))
  val mcp: StateFlow<McpUi> = _mcp.asStateFlow()

  // ---- SEARCH PACKAGE (A): the search state. It sits above `init` because `init` starts the query loop on another thread, which reads these. ----
  /** The one search the window and the quick panel both ask (the panel passes `withSensitive = false`: it can never list sensitive files). */
  val searchApi = SearchApi(service.searchHooks)
  /** Persistent on-device semantic index over installed desktop apps (reuses EmbeddingGemma; zero extra model RAM). */
  val semanticAppIndex = trawl.desktop.apps.SemanticAppIndex(
    cacheFile = File(dataDir, trawl.desktop.apps.SemanticAppIndex.CACHE_FILE_NAME),
    catalog = trawl.desktop.apps.AppCatalog.shared,
    log = log,
  )
  /** The opening text of [f] for the preview when no match is quoted (Recent); null when it has none. Runs off the UI thread. */
  suspend fun leadText(f: com.craneai.findr.core.IndexedFile): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatchingNonFatal { searchApi.leadText(f.id) }.getOrNull() }
  /** The phone's rules for sort and date, run by the same core code (see [SearchSession]); the window only sets the chips. */
  val session = SearchSession(searchApi)
  private val _view = MutableStateFlow(ViewUi())
  val view: StateFlow<ViewUi> = _view.asStateFlow()
  /** Bumped by every chip change, so the question is asked again with the new view. */
  private val viewTick = MutableStateFlow(0)

  init {
    applyLanguage(_settings.value.language)
    refreshModel()
    if (_settings.value.onboarded) startIndexing()
    if (_settings.value.mcpEnabled) syncMcpServer()
    scope.launch { runQueries() }
    scope.launch {
      var lastPrivacy: Pair<Boolean, Boolean>? = null
      combine(privacy.locked, privacy.revealed) { locked, revealed -> locked to revealed }
        .distinctUntilChanged()
        .collect { state ->
          val (locked, _) = state
          if (locked) {
            previewPlayer.stop()
            searchApi.clearQueryCache()
          }
          if (lastPrivacy != null) {
            invalidateCleanCache()
            if (!locked && _screen.value == Screen.CLEAN) scanClean()
          }
          lastPrivacy = state
        }
    }
    scope.launch { keepFolderCounts() }
    scope.launch { keepStorage() }
    scope.launch { watchModels() }
    scope.launch { keepPrivacyFresh() }
    scope.launch(Dispatchers.IO) { runCatching { privacy.refreshOs() } }
    scope.launch(Dispatchers.IO) {
      runCatchingNonFatal { semanticAppIndex.loadCached() }
      service.ui.map { it.modelReady }.distinctUntilChanged().collect { ready ->
        if (ready) {
          val fp = service.embedderFingerprint()
          if (fp.isNotBlank() && fp != ":0") {
            runCatchingNonFatal {
              semanticAppIndex.sync(fp) { title, text -> service.embedDocumentForApp(title, text) }
            }
          }
        }
      }
    }
    stopPrivacyWatch = privacy.startWatcher()
  }

  // ---- privacy -------------------------------------------------------------------------------------------------

  /** Runs on the index's opener thread with each index it opens: the saved marks are applied to it, and the scoring pass looks for work. */
  private fun bindPrivacy(store: IndexStore) {
    store.applyRules(privacy.settings.value.rules)
    privacyStore = store
    val ix = StorePrivacyIndex(store, indexAccess, available = { privacyStore === store })
    privacyIndex = ix
    privacy.bind(ix)
    startPass()
  }

  /** The Privacy pack is on this computer and its engine can run here. */
  fun privacyPackReady(): Boolean = addOns.states.value[PackIds.PRIVACY] is AddOnState.Installed && PrivacyRuntime.usable()

  /** The "looks private" pass (picture scores for the blur): one background thread at a time, only with the pack, and only where its engine runs. */
  private fun startPass() {
    if (_forgetting.value) return
    val ix = privacyIndex ?: return
    if (!privacyPackReady() || !passRunning.compareAndSet(false, true)) return
    passStop = false
    val pass = PrivacyPass(ix, OrtPrivateScorer(PrivacyPackFiles.modelFile(modelsDir)), stopped = { passStop })
    passThread = pass.runInBackground { n ->
      if (pass.modelFailed) log("privacy pass: the model would not run")
      else if (n > 0) log("privacy pass: scored $n pictures")
      passRunning.set(false)
      if (n > 0) refreshResults()
    }
  }

  private fun stopPass(waitForExit: Boolean = false) {
    passStop = true
    passThread?.let { if (waitForExit) it.join() else runCatching { it.join(5_000) } }
  }

  /** A new batch of files gives the scoring pass something to look at. */
  private suspend fun keepPrivacyFresh() {
    service.ui.map { it.generation }.distinctUntilChanged().collectLatest { delay(3_000); startPass() }
  }

  /**
   * For the screenshot driver only (Demo.kt, switched on by TRAWL_DEMO_DIR): gives the picture called [name] a made-up "looks private" score, so the
   * blur can be photographed without any private picture. The scorer's real scores come from [startPass]; this never runs for a person.
   */
  fun demoLooksPrivate(name: String, score: Float): Boolean {
    val f = service.search(name, KindFilter.ALL, 5, withSensitive = true).hits.firstOrNull { it.file.name == name }?.file ?: return false
    privacyIndex?.saveLooksPrivate(f.id, score) ?: return false
    refreshResults()
    return true
  }

  /** Mark or unmark files as sensitive and bring the list up to date. */
  fun markSensitive(ids: List<Long>, on: Boolean): Int = privacy.mark(ids, on).also { refreshResults() }

  /** What a report says about privacy: settings as on/off words and counts, never names. */
  private fun privacyFlags(): List<String> {
    val s = privacy.settings.value
    return listOf(
      "app lock: ${if (s.lockEnabled) "on" else "off"}", "blur: ${if (s.blurEnabled) "on" else "off"}",
      "privacy pack: ${if (addOns.states.value[PackIds.PRIVACY] is AddOnState.Installed) "added" else "not added"}${if (PrivacyRuntime.usable()) "" else " (cannot run here)"}",
      "marked files: ${s.rules.markedFiles.size}", "private folders: ${s.rules.privateFolders.size}",
    )
  }

  // ---- search --------------------------------------------------------------------------------------------------

  /** Last monotonic time the query text changed: background generation refreshes wait out active typing so indexing never interrupts keystrokes. */
  @Volatile private var lastTypedAtNs: Long = System.nanoTime() - TYPING_QUIET_MS * 1_000_000L
  /** Set by Quick Search handoff (`Shell.openFullSearch`) so a newly handed-off query skips typing debounce and `MEANING_DELAY_MS`. */
  @Volatile private var pendingInstantHandoffQuery: String? = null

  fun setQuery(q: String) = setQueryInternal(q, fromHandoff = false)

  /** Sets [q] from Quick Search handoff (skips typing debounce + `MEANING_DELAY_MS`, and is a no-op if [q] is already open & loaded). */
  fun setQueryFromHandoff(q: String) = setQueryInternal(q, fromHandoff = true)

  private fun setQueryInternal(q: String, fromHandoff: Boolean) {
    val trimmed = q.trim()
    val curResults = _results.value
    if (
      trimmed == _query.value.trim() &&
      curResults.query == trimmed &&
      curResults.rows.isNotEmpty() &&
      session.similar == null
    ) {
      // Already open and loaded on this exact query: keep existing results, selection, and scroll position 100% intact!
      return
    }
    lastTypedAtNs = System.nanoTime()
    if (q.isNotBlank() && session.similar != null) {
      beforeSimilar = null
      _pendingSimilarRestore.value = null
    }
    if (fromHandoff && trimmed.isNotEmpty()) {
      pendingInstantHandoffQuery = trimmed
    }
    session.queryChanged(q)
    _query.value = q
    refreshView(q)
  }

  fun setFilter(f: KindFilter) {
    val on = enabledKinds()
    val allowed = f == KindFilter.ALL ||
      (f == KindFilter.PHOTOS && (FileKind.IMAGE in on || FileKind.SCREENSHOT in on)) ||
      f.kinds.any { it in on }
    val next = if (allowed) f else KindFilter.ALL
    if (next != _filter.value) _subType.value = _subType.value?.takeIf { next in it.filters }
    _filter.value = next
  }

  fun setSubType(sub: FileSubType?) {
    _subType.value = sub?.takeIf { _filter.value in it.filters }
    viewTick.value++
  }

  /** The kinds Trawl reads now, per "What to read". */
  fun enabledKinds(): Set<FileKind> = Scope.enabledKinds(_settings.value)

  // ---- SEARCH PACKAGE (A): sort, date, find similar -------------------------------------------------------------


  private fun refreshView(q: String = _query.value) {
    val d = session.derive(q.trim())
    _view.value = ViewUi(d.sort, d.date, session.similar, d.browse)
  }

  private fun viewChanged() { refreshView(); viewTick.value++ }

  fun setSort(order: SortOrder) { session.setSort(order, _query.value.trim()); viewChanged() }
  fun setDatePreset(p: DatePreset) { session.setDatePreset(p); viewChanged() }
  fun setDateRange(from: LocalDate, to: LocalDate) { session.setDateRange(from, to); viewChanged() }
  fun clearDate() { session.clearDate(_query.value.trim()); viewChanged() }

  /** Lists the files whose meaning vectors sit closest to [f]'s across all indexed modalities. */
  fun canFindSimilar(f: IndexedFile): Boolean = f.kind in SearchApi.SIMILAR_KINDS

  /** True when the picture "Find similar" started from is blurred or sensitive: its name is then not written on the chip or the heading (privacy). */
  @Volatile private var similarNameHidden = false
  @Volatile private var beforeSimilar: SimilarReturnState? = null
  private val _pendingSimilarRestore = MutableStateFlow<SimilarReturnState?>(null)
  /** Non-null after [clearSimilar] restores prior query/filter until the UI restores selection and scroll position. */
  val pendingSimilarRestore: StateFlow<SimilarReturnState?> = _pendingSimilarRestore.asStateFlow()
  /** Registered by [MainScreen] to snapshot `(selectedId, firstVisibleItemIndex, firstVisibleItemScrollOffset)` right before entering Find similar. */
  @Volatile internal var captureViewport: () -> Triple<Long?, Int, Int> = { Triple(null, 0, 0) }

  fun findSimilar(
    f: IndexedFile,
    nameHidden: Boolean = false,
    selectedId: Long? = null,
    scrollIndex: Int? = null,
    scrollOffset: Int? = null,
  ) {
    if (!canFindSimilar(f)) return
    if (session.similar == null) {
      val (capSel, capIdx, capOff) = runCatching { captureViewport() }.getOrDefault(Triple(null, 0, 0))
      beforeSimilar = SimilarReturnState(
        query = _query.value,
        filter = _filter.value,
        subType = _subType.value,
        selectedId = selectedId ?: capSel ?: f.id,
        scrollIndex = (scrollIndex ?: capIdx).coerceAtLeast(0),
        scrollOffset = (scrollOffset ?: capOff).coerceAtLeast(0),
      )
    }
    _pendingSimilarRestore.value = null
    similarNameHidden = nameHidden || f.sensitive
    session.findSimilar(f)
    _query.value = ""
    viewChanged()
  }

  fun clearSimilar() {
    val wasSimilar = session.similar != null
    val snap = beforeSimilar
    beforeSimilar = null
    session.clearSimilar()
    if (wasSimilar && snap != null) {
      setFilter(snap.filter)
      _subType.value = snap.subType?.takeIf { _filter.value in it.filters }
      session.queryChanged(snap.query)
      _query.value = snap.query
      _pendingSimilarRestore.value = snap
    }
    viewChanged()
  }

  fun consumeSimilarRestore(state: SimilarReturnState) {
    if (_pendingSimilarRestore.value == state) _pendingSimilarRestore.value = null
  }

  /** A request for the index, without the generation: the same request asked again after the index grew is a refresh (it must not flash). */
  private data class Asked(val query: String, val filter: KindFilter, val tick: Int, val privacy: Triple<Boolean, Boolean, Int>)

  @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
  private suspend fun runQueries() {
    // Typing is answered after a short pause. While browsing Recent, index updates refresh at most every 900 ms; while a non-blank
    // query is open, background refreshes throttle to 2.5 s and wait out active typing so indexing never cancels a search or spins the fan.
    var firstGen = true
    val generation = service.ui.map { it.generation }.distinctUntilChanged().conflate().transform { g ->
      if (!firstGen) {
        while (_query.value.isNotBlank()) {
          val elapsedMs = ((System.nanoTime() - lastTypedAtNs).coerceAtLeast(0L)) / 1_000_000L
          val wait = (TYPING_QUIET_MS - elapsedMs).coerceIn(0L, TYPING_QUIET_MS)
          if (wait <= 0L) break
          delay(wait)
        }
      }
      firstGen = false
      emit(g)
      delay(if (_query.value.isBlank()) GEN_BROWSE_REFRESH_MS else GEN_QUERY_REFRESH_MS)
    }
    var last: Asked? = null
    // Locking, showing the sensitive files and marking one all re-ask the same question (privacy package): they are part of the request.
    val privacyView = combine(privacy.locked, privacy.revealed, refresh) { l, r, n -> Triple(l, r, n) }
    val queryFlow = _query.debounce { q ->
      if (pendingInstantHandoffQuery != null && pendingInstantHandoffQuery == q.trim()) 0L else 120L
    }
    combine(queryFlow, _filter, viewTick, generation, privacyView) { q, f, tick, _, pv -> Asked(q.trim(), f, tick, pv) }.collectLatest { asked ->
      // Locked: no results at all. The window shows only the lock screen, and nothing is looked up behind it (the shell's quick panel asks the same rule).
      if (privacy.locked.value) { searchApi.clearQueryCache(); last = asked; _results.value = ResultsUi(asked.query); return@collectLatest }
      val previous = last
      last = asked
      val again = asked == previous
      // Never wipe a user's deep-scrolled browse pages OR an active selected/scrolled search back to top on a background generation tick!
      val (selectedId, scrollIdx, scrollOff) = runCatching { captureViewport() }.getOrDefault(Triple(null, 0, 0))
      val loadedPages = synchronized(browseLock) { browseLoadedPages }
      if (
        shouldSkipBackgroundBrowseRefresh(again, _results.value, loadedPages, scrollIdx, scrollOff) ||
        shouldSkipBackgroundQueryRefresh(again, _results.value, selectedId, scrollIdx, scrollOff)
      ) {
        return@collectLatest
      }
      // A word being typed holds the meaning answer back for a moment (the next key cancels it); a Quick Search handoff or click answers at once.
      val instantHandoff = pendingInstantHandoffQuery != null && pendingInstantHandoffQuery == asked.query
      if (instantHandoff) pendingInstantHandoffQuery = null
      val typing = previous != null && previous.query != asked.query && !instantHandoff
      // (The screenshot run can hold the meaning back for seconds so the words-first state can be photographed: TRAWL_DEMO_MEANING_DELAY_MS.)
      val delayMs = DEMO_MEANING_DELAY_MS?.takeIf { asked.query.isNotEmpty() } ?: if (typing) MEANING_DELAY_MS else 0L
      try {
        session.load(
          asked.query,
          asked.filter,
          delayMs,
          quiet = again,
          extraExtensions = _subType.value?.extensions.orEmpty(),
          photosIncludesScreenshots = true,
        ) { a -> _results.value = toUi(a, asked.filter, _subType.value) }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        // Never let a single query failure kill the search collector coroutine permanently.
        appLog.logException("search failed", t)
      }
    }
  }

  private data class BrowsePageParams(
    val epoch: Long,
    val filter: KindFilter,
    val view: com.craneai.findr.core.ResultView,
    val extensions: Set<String>,
    val screenshotOnly: Boolean,
    val kindsOverride: Set<FileKind>,
    val balancedInitial: Boolean = false,
  )

  private val browseLock = Any()
  @Volatile private var browseEpoch: Long = 0L
  @Volatile private var browseCursor: IndexStore.RecentCursor? = null
  @Volatile private var browseParams: BrowsePageParams? = null
  @Volatile private var browseLoadedPages: Int = 1
  private val browseSeenIds = HashSet<Long>()
  private val rowIndex = java.util.concurrent.ConcurrentHashMap<Long, ResultRow>()
  private val loadingMoreFlag = AtomicBoolean(false)

  /** O(1) lookup for a currently loaded [ResultRow] by file ID (avoids O(N) `associateBy` on the UI thread). */
  fun rowById(id: Long?): ResultRow? = if (id == null) null else rowIndex[id]

  /** Number of browse pages currently loaded in the active epoch (for testing & diagnostics). */
  internal fun loadedBrowsePagesCount(): Int = synchronized(browseLock) { browseLoadedPages }

  /**
   * Loads the next 120-row keyset-paginated browse page when the user scrolls within ~2 screens of the bottom.
   * All deduplication, list appending ([trawl.desktop.ui.AppendList]), and row-index updates run in O(pageSize)
   * with zero full-list copies and zero redundant pre-load recompositions.
   */
  fun loadMoreBrowse() {
    val cur = _results.value
    if (!cur.browse || !cur.hasMoreBrowse) return
    val params = synchronized(browseLock) { browseParams } ?: return
    val startCursor = synchronized(browseLock) { browseCursor }
    if (startCursor == null && !params.balancedInitial) return
    if (!loadingMoreFlag.compareAndSet(false, true)) return
    scope.launch(Dispatchers.Default) {
      try {
        val freshRows = ArrayList<ResultRow>(SearchApi.BROWSE_PAGE_SIZE)
        val localSeen = HashSet<Long>(SearchApi.BROWSE_PAGE_SIZE * 2)
        var cursor = startCursor
        var more = false
        val maxHops = if (params.balancedInitial) 8 else 1
        for (hop in 0 until maxHops) {
          val next = searchApi.recentPage(
            filter = params.filter,
            view = params.view,
            limit = SearchApi.BROWSE_PAGE_SIZE,
            cursor = cursor,
            extensions = params.extensions,
            screenshotOnly = params.screenshotOnly,
            kindsOverride = params.kindsOverride,
          )
          cursor = next.nextCursor
          more = next.hasMore
          synchronized(browseLock) {
            if (browseEpoch != params.epoch) return@launch
            for (f in next.files) {
              if (f.id !in browseSeenIds && localSeen.add(f.id)) {
                freshRows += ResultRow(f, null, null, null, true)
              }
            }
          }
          if (freshRows.isNotEmpty() || !more || cursor == null) break
        }
        synchronized(browseLock) {
          if (browseEpoch != params.epoch) return@launch
          browseCursor = cursor
          browseParams = params.copy(balancedInitial = false)
          if (freshRows.isNotEmpty()) {
            browseLoadedPages++
            for (r in freshRows) {
              browseSeenIds.add(r.file.id)
              rowIndex[r.file.id] = r
            }
          }
        }
        val addedSensitive = freshRows.any { it.file.sensitive }
        val addedPrivate = freshRows.mapNotNull { r -> r.file.takeIf { it.looksPrivate != null } }
        _results.update { existing ->
          if (!existing.browse || existing.epoch != params.epoch || browseEpoch != params.epoch) existing
          else {
            val nextRows = if (freshRows.isEmpty()) existing.rows
            else trawl.desktop.ui.AppendList.from(existing.rows).appendAll(freshRows)
            val nextPriv = if (addedPrivate.isEmpty()) existing.privateCandidateFiles
            else trawl.desktop.ui.AppendList.from(existing.privateCandidateFiles).appendAll(addedPrivate)
            existing.copy(
              rows = nextRows,
              hasMoreBrowse = more,
              loadingMoreBrowse = false,
              appendedTail = freshRows,
              hasSensitive = existing.hasSensitive || addedSensitive,
              privateCandidateFiles = nextPriv,
            )
          }
        }
      } catch (_: Throwable) {
        // Keep current loaded rows intact on transient SQLite read contention.
      } finally {
        loadingMoreFlag.set(false)
      }
    }
  }

  private fun toUi(a: SessionAnswer, activeFilter: KindFilter = _filter.value, activeSubType: FileSubType? = _subType.value): ResultsUi {
    val d = a.derived
    val sub = activeSubType
    val notReady = !service.ui.value.let { it.phase == Phase.UP_TO_DATE || it.phase == Phase.NOT_STARTED }
    a.recent?.let { r ->
      val combinedExts = d.inline.extensions + sub?.extensions.orEmpty()
      val effectiveKinds = d.inline.effectiveKinds(activeFilter, enabledKinds(), photosIncludesScreenshots = true)
      val files = if (sub != null) r.files.filter { sub.matches(it.name) } else r.files
      val initialRows = trawl.desktop.ui.AppendList.from(files.map { ResultRow(it, null, null, null, true) })
      val epoch = synchronized(browseLock) {
        browseEpoch++
        browseCursor = r.nextCursor
        browseLoadedPages = 1
        browseSeenIds.clear()
        rowIndex.clear()
        for (row in initialRows) {
          browseSeenIds.add(row.file.id)
          rowIndex[row.file.id] = row
        }
        browseParams = BrowsePageParams(
          epoch = browseEpoch,
          filter = activeFilter,
          view = d.view,
          extensions = combinedExts,
          screenshotOnly = d.inline.screenshotOnly,
          kindsOverride = effectiveKinds,
          balancedInitial = r.balancedInitial,
        )
        browseEpoch
      }
      loadingMoreFlag.set(false)
      val privFiles = trawl.desktop.ui.AppendList.from(files.filter { it.looksPrivate != null })
      return ResultsUi(
        query = _query.value.trim(), rows = initialRows, tookMs = 0, indexIncomplete = notReady,
        hiddenCount = r.hidden, sort = d.sort, date = d.date, browse = true, skewMs = a.skewMs, words = "",
        hasMoreBrowse = r.hasMore && epoch > 0L, loadingMoreBrowse = false,
        filter = activeFilter, subType = sub, epoch = epoch, appendedTail = emptyList(),
        hasSensitive = files.any { it.sensitive }, privateCandidateFiles = privFiles,
      )
    }
    val epoch = synchronized(browseLock) {
      browseEpoch++
      browseCursor = null
      browseParams = null
      browseLoadedPages = 1
      browseSeenIds.clear()
      browseEpoch
    }
    loadingMoreFlag.set(false)
    val r = a.hits ?: return ResultsUi(filter = activeFilter, subType = sub, epoch = epoch)
    val allRows = r.hits.mapIndexed { i, h ->
      ResultRow(h.file, h.snippet, h.reason, (h.locator as? Locator.Page)?.page, i < r.strongCount, (h.locator as? Locator.Time)?.startMs)
    }
    val rows = if (sub != null) allRows.filter { sub.matches(it.file.name) } else allRows
    synchronized(browseLock) {
      rowIndex.clear()
      for (row in rows) rowIndex[row.file.id] = row
    }
    val seed = a.similar
    return ResultsUi(
      query = if (seed != null) "" else _query.value.trim(), rows = rows, tookMs = r.tookMs, indexIncomplete = r.indexIncomplete, complete = r.complete,
      hiddenCount = r.hiddenCount, sort = d.sort, date = d.date, similar = seed?.let { if (similarNameHidden) it.copy(name = t("hidden_tile")) else it }, browse = false, skewMs = a.skewMs, words = d.text,
      filter = activeFilter, subType = sub, epoch = epoch, appendedTail = emptyList(),
      hasSensitive = rows.any { it.file.sensitive }, privateCandidateFiles = rows.mapNotNull { row -> row.file.takeIf { it.looksPrivate != null } },
    )
  }

  // ---- folders and first run -----------------------------------------------------------------------------------

  fun toggleChoice(path: String) = _choices.update { l -> l.map { if (it.path == path && it.exists) it.copy(checked = !it.checked) else it } }

  fun addChoice(dir: File) = _choices.update { l ->
    val p = dir.absolutePath
    if (l.any { it.path == p }) l.map { if (it.path == p) it.copy(checked = true) else it } else l + FolderChoice(p, true, dir.isDirectory)
  }

  fun start() {
    val picked = _choices.value.filter { it.checked && it.exists }.map { it.path }
    if (picked.isEmpty()) return
    val cur = _settings.value
    val nextTour = cur.tourDismissed ?: false
    save(cur.copy(onboarded = true, folders = picked, tourDismissed = nextTour))
    _screen.value = Screen.MAIN
    if (!nextTour) _tourOpen.value = true
    startIndexing()
  }

  /** Finishes first-run without picking folders yet so the person can launch apps or add folders later. */
  fun skipFirstRun() {
    if (_model.value.installing) return
    val cur = _settings.value
    val nextTour = cur.tourDismissed ?: false
    save(cur.copy(onboarded = true, folders = emptyList(), tourDismissed = nextTour))
    _screen.value = Screen.MAIN
    if (!nextTour) _tourOpen.value = true
    startIndexing()
  }

  /** Opens the 4-card Quick Tour on demand (Settings -> About -> Show quick tour). */
  fun openQuickTour() {
    _tourOpen.value = true
  }

  /** Closes the Quick Tour and persists [Settings.tourDismissed] when [dontShowAgain] is checked (or clears it if unchecked). */
  fun closeQuickTour(dontShowAgain: Boolean) {
    _tourOpen.value = false
    val cur = _settings.value
    if (cur.tourDismissed != dontShowAgain) {
      save(cur.copy(tourDismissed = dontShowAgain))
    }
  }

  fun addFolder(dir: File) {
    val p = dir.absoluteFile.normalize().path
    if (!dir.isDirectory || _settings.value.folders.any { sameFolder(it, p) }) return
    save(_settings.value.copy(folders = _settings.value.folders + p))
    startIndexing()
  }

  /**
   * Adds individual [files] to Trawl's index without crawling sibling files in their parent folders.
   * Re-adding a previously excluded file cleanly removes it from [Settings.excludedFiles].
   */
  fun addFiles(files: List<File>) {
    val valid = files.filter { it.isFile }.mapNotNull { SafePath.of(it)?.toString() }.distinct()
    if (valid.isEmpty()) return
    val s = _settings.value
    val nextExcluded = s.excludedFiles.filterNot { ex -> valid.any { sameFolder(ex, it) } }
    val nextAdded = Scope.withAddedFiles(s.addedFiles, valid)
    if (nextExcluded == s.excludedFiles && nextAdded == s.addedFiles) return
    save(s.copy(addedFiles = nextAdded, excludedFiles = nextExcluded))
    startIndexing()
  }

  /** Removes an individually added file from Settings and Trawl's index without ever touching the file on disk. */
  fun removeAddedFile(path: String) {
    val norm = SafePath.of(path)?.toString() ?: path
    val s = _settings.value
    val nextAdded = s.addedFiles.filterNot { sameFolder(it, norm) }
    if (nextAdded == s.addedFiles) return
    save(s.copy(addedFiles = nextAdded))
    startIndexing()
  }

  fun removeFolder(path: String) {
    val folders = _settings.value.folders.filterNot { it == path }
    val nextMcpAllowed = _settings.value.mcpAllowedFolders?.filterNot { sameFolder(it, path) }
    save(
      _settings.value.copy(
        folders = folders,
        excludedFolders = Scope.pruneSkipped(_settings.value.excludedFolders, folders),
        excludedFiles = Scope.pruneSkippedFiles(_settings.value.excludedFiles, folders),
        mcpAllowedFolders = nextMcpAllowed,
      ),
    )
    startIndexing()
  }

  // ---- what to read, skipped folders, speed, pause --------------------------------------------------------------

  fun setIndexPhotos(on: Boolean) = changeScope { it.copy(indexPhotos = on) }
  fun setIndexScreenshots(on: Boolean) = changeScope { it.copy(indexScreenshots = on) }
  fun setIndexDocuments(on: Boolean) = changeScope { it.copy(indexDocuments = on) }
  fun setIndexVideos(on: Boolean) = changeScope { it.copy(indexVideos = on) }
  fun setIndexAudio(on: Boolean) = changeScope { it.copy(indexAudio = on) }

  /** Stops reading [dir] (inside a chosen folder): its files leave the index now and the watcher ignores it. Returns why not, or null when done. */
  fun skipFolder(dir: File): Scope.SkipProblem? {
    val problem = Scope.skipProblem(dir, _settings.value.folders)
    if (problem != null) return problem
    changeScope { it.copy(excludedFolders = Scope.withSkipped(it.excludedFolders, dir.absolutePath)) }
    watcher.watch(_settings.value.folders.map(::File))   // folders that are skipped now need no watch of their own
    _watch.value = watcher.info
    return null
  }

  fun unskipFolder(path: String) {
    changeScope { it.copy(excludedFolders = it.excludedFolders.filterNot { p -> p == path }) }
    watcher.watch(_settings.value.folders.map(::File))
    _watch.value = watcher.info
  }

  internal fun onLargeFolderDetected(alert: LargeFolderAlert) {
    val norm = SafePath.of(alert.path)?.toString() ?: alert.path
    val s = _settings.value
    if (s.excludedFolders.any { sameFolder(it, norm) } || s.dismissedLargeFolders.any { sameFolder(it, norm) }) return
    val p = SafePath.of(norm)
    if (p != null && Scope.isSkipped(p, skippedPaths)) return
    val clean = alert.copy(path = norm)
    val shouldNotify = synchronized(largeFolderLock) {
      if (!largeFolderSeenThisRun.add(norm)) return@synchronized false
      if (_largeFolderAlert.value == null) _largeFolderAlert.value = clean else largeFolderQueue.addLast(clean)
      true
    }
    if (shouldNotify) {
      val body = t(
        "large_folder_notify",
        clean.name,
        com.craneai.findr.ui.common.formatCount(clean.fileCount),
        com.craneai.findr.ui.common.formatBytes(clean.totalBytes),
      )
      runCatching { notifyLargeFolder(t("app_name"), body) }
    }
  }

  /** One-click "Exclude folder" from the large-folder banner: excludes & purges the folder and remembers not to nag again. */
  fun excludeLargeFolder(alert: LargeFolderAlert) {
    rememberDismissedLargeFolder(alert.path)
    skipFolder(File(alert.path))
    advanceLargeFolderAlert(alert.path)
  }

  /** "Keep reading" from the large-folder banner: dismisses and persists so Trawl never nags about this folder again. */
  fun keepReadingLargeFolder(alert: LargeFolderAlert) {
    rememberDismissedLargeFolder(alert.path)
    advanceLargeFolderAlert(alert.path)
  }

  private fun rememberDismissedLargeFolder(path: String) {
    val norm = SafePath.of(path)?.toString() ?: path
    if (_settings.value.dismissedLargeFolders.any { sameFolder(it, norm) }) return
    save(_settings.value.copy(dismissedLargeFolders = _settings.value.dismissedLargeFolders + norm))
  }

  private fun advanceLargeFolderAlert(path: String) {
    val norm = SafePath.of(path)?.toString() ?: path
    synchronized(largeFolderLock) {
      largeFolderQueue.removeAll { sameFolder(it.path, norm) }
      if (_largeFolderAlert.value?.let { sameFolder(it.path, norm) } == true) {
        _largeFolderAlert.value = largeFolderQueue.removeFirstOrNull()
      }
    }
  }

  fun setSpeed(s: LearningSpeed) = changeScope { it.copy(learningSpeed = s) }

  /**
   * "Read on battery anyway": lifts the low-battery wait for this stay on the battery (every speed), and moves Gentle, which waits for
   * the charger whatever the charge, to Balanced as the button has always done.
   */
  fun readOnBattery() {
    service.readOnBattery()
    if (_settings.value.learningSpeed == LearningSpeed.GENTLE) setSpeed(LearningSpeed.BALANCED)
  }

  /** "Run anyway" on a heat or power-saving wait: reading goes on for the rest of this run of the app, at the speed the person chose. */
  fun runAnyway(hold: Hold) = service.runAnyway(hold)

  /** The shell tells the index what the windows are doing (see [IndexService.windows]). */
  fun windowShown(visible: Boolean) = service.windows(mainVisible = visible)
  fun windowFocused(focused: Boolean) = service.windows(mainFocused = focused)
  fun panelShown(open: Boolean) = service.windows(panelOpen = open)

  /** The Pause / Resume button. Only Resume clears the pause; a restart keeps it (the phone's rule, [IndexPause]). */
  fun setPaused(paused: Boolean) = changeScope { it.copy(indexPaused = IndexPause.after(if (paused) IndexPause.Event.PAUSE else IndexPause.Event.RESUME, it.indexPaused)) }

  private fun changeScope(change: (Settings) -> Settings) {
    save(change(_settings.value))
    pushConfig()
    if (!enabledKinds().let { on -> _filter.value.kinds.any { it in on } || _filter.value == KindFilter.ALL }) _filter.value = KindFilter.ALL
  }

  /**
   * Removes [files] from Trawl's local index (rows, FTS words, and vectors) and adds their paths to
   * [Settings.excludedFiles] so future scans never re-index them. NEVER deletes or modifies any user file on disk.
   */
  fun removeFromIndex(files: List<IndexedFile>) {
    if (files.isEmpty()) return
    previewPlayer.stop()
    val ids = files.map { it.id }.distinct()
    val paths = files.mapNotNull { runCatching { fileOf(it).absolutePath }.getOrNull() }.distinct()
    var addedChanged = false
    if (paths.isNotEmpty()) {
      val s0 = _settings.value
      val nextAdded = s0.addedFiles.filterNot { af -> paths.any { sameFolder(af, it) } }
      addedChanged = nextAdded != s0.addedFiles
      val updatedExcluded = paths.fold(s0.excludedFiles) { acc, p -> Scope.withSkippedFile(acc, p) }
      save(s0.copy(addedFiles = nextAdded, excludedFiles = updatedExcluded))
    }
    val s = _settings.value
    skippedFilePaths = Scope.paths(s.excludedFiles).toSet()
    service.removeFromIndex(ids)
    pushConfig()
    if (addedChanged) service.setFolders(s.folders.map(::File), s.addedFiles.map(::File))
    val (_, scrollIdx, scrollOff) = runCatching { captureViewport() }.getOrDefault(Triple(null, 0, 0))
    val loadedPages = synchronized(browseLock) { browseLoadedPages }
    val cur = _results.value
    if (cur.browse && (loadedPages > 1 || scrollIdx > 0 || scrollOff > 0)) {
      val idSet = ids.toHashSet()
      synchronized(browseLock) {
        for (id in idSet) {
          browseSeenIds.remove(id)
          rowIndex.remove(id)
        }
      }
      _results.update { existing ->
        if (!existing.browse) existing
        else {
          val kept = trawl.desktop.ui.AppendList.from(existing.rows.filterNot { it.file.id in idSet })
          val keptPriv = trawl.desktop.ui.AppendList.from(existing.privateCandidateFiles.filterNot { it.id in idSet })
          existing.copy(
            rows = kept,
            appendedTail = emptyList(),
            hasSensitive = kept.any { it.file.sensitive },
            privateCandidateFiles = keptPriv,
          )
        }
      }
    } else {
      refreshResults()
    }
    invalidateTopicsCache()
    say(tn("removed_from_index", ids.size, com.craneai.findr.ui.common.formatCount(ids.size)), good = true)
  }

  /** Re-includes a previously removed file so Trawl indexes it again (Settings -> Skipped files). */
  fun restoreExcludedFile(path: String) {
    val norm = SafePath.of(path)?.toString() ?: path
    changeScope { it.copy(excludedFiles = it.excludedFiles.filterNot { p -> sameFolder(p, norm) }) }
    refreshResults()
  }

  private fun pushConfig() {
    val s = _settings.value
    skippedPaths = Scope.paths(s.excludedFolders)
    skippedFilePaths = Scope.paths(s.excludedFiles).toSet()
    service.configure(Scope.enabledKinds(s), skippedPaths, s.learningSpeed, s.indexPaused, skippedFilePaths)
  }

  private fun sameFolder(a: String, b: String) = (SafePath.of(a) ?: a) == (SafePath.of(b) ?: b)

  fun rescan() = service.rescan()

  private val _forgot = MutableStateFlow<Forgot?>(null)
  /** E21: what the last "Forget everything" let go of, for the note under the button. Not kept across runs. */
  val forgot: StateFlow<Forgot?> = _forgot.asStateFlow()

  fun forgetEverything() {
    if (!_forgetting.compareAndSet(false, true)) return
    _forgot.value = null
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
      withContext(Dispatchers.IO + NonCancellable) {
        try {
          stopPass(waitForExit = true)
          privacyStore = null
          privacyIndex = null
          searchApi.clearQueryCache()
          _results.value = ResultsUi(_query.value, indexIncomplete = true)
          invalidateTopicsCache()
          closeDataMap()
          val before = service.forgetAll()
          runCatching { reporter.wipe() }
          _forgot.value = before
        } catch (failure: Throwable) {
          failure.rethrowIfCancellationOrFatal()
          appLog.logException("forgetting failed", failure)
          say(UserErrorMapper.toUserMessage(failure, "settings_forget_failed"))
        } finally {
          _forgetting.value = false
          startPass()
          refreshResults()
        }
      }
    }
  }

  private fun startIndexing() {
    pushConfig()
    pushSpeechPack()
    val folders = _settings.value.folders.map(::File)
    val added = _settings.value.addedFiles.map(::File)
    service.setFolders(folders, added)
    watcher.watch(folders)
    _watch.value = watcher.info
    modelSetup.installedModel()?.let { service.attachModel(it) }
  }

  /** Activates one installed East African speech language pack (or clears it with `null`) and triggers catch-up re-transcription. */
  fun setSpeechPack(packId: String?) {
    val clean = packId?.takeIf { it in DesktopSpeechPacks.IDS && addOns.states.value[it] is AddOnState.Installed }
    if (_settings.value.speechPack != clean) {
      save(_settings.value.copy(speechPack = clean))
    }
    pushSpeechPack()
  }

  private fun syncSpeechPackAfterAddOnChange() {
    val states = addOns.states.value
    val cur = _settings.value.speechPack
    val installedSpeech = DesktopSpeechPacks.all.map { it.id }.filter { states[it] is AddOnState.Installed }
    val next = when {
      cur != null && cur in installedSpeech -> cur
      installedSpeech.isNotEmpty() -> installedSpeech.first()
      else -> null
    }
    if (next != cur) save(_settings.value.copy(speechPack = next))
    pushSpeechPack()
  }

  private fun pushSpeechPack() {
    val id = _settings.value.speechPack
    val dir = DesktopSpeechPacks.dirOf(modelsDir, id)
    val pack = dir?.let { DesktopSpeechPack.read(it) }
    if (dir != null && pack != null) {
      service.setSpeechPack(dir, pack.stamp)
    } else {
      service.setSpeechPack(null, null)
    }
  }

  // ---- models --------------------------------------------------------------------------------------------------

  fun refreshModel() {
    val choice = modelSetup.effectiveChoice(_settings.value.modelChoice)
    val installedChoice = modelSetup.installedChoice()
    // A bundle in Downloads is offered while no model is installed, and, on Save data, for the way up (a Standard file only).
    val found = when {
      modelSetup.installedModel() == null -> modelSetup.findBundle(listOf(userFolders.downloads), prefer = choice)
      modelSetup.choiceOffered && installedChoice == ModelChoice.SAVE_DATA -> modelSetup.findBundle(listOf(userFolders.downloads), standardOnly = true)
      else -> null
    }
    val label = modelSetup.installedLabel()
    val stamp = found?.let { "${it.path}@${it.lastModified()}" }
    _model.update { cur ->
      // A refusal belongs to the file that was refused. When the models change (a different bundle, none, or one installed), the old
      // line is stale and goes; while an install runs, its own progress is the line.
      val stale = cur.failed && !cur.installing && (stamp != cur.foundStamp || label != cur.installed)
      cur.copy(
        installed = label, found = found, foundStamp = stamp, message = if (stale) null else cur.message, failed = cur.failed && !stale,
        offered = modelSetup.choiceOffered, choice = choice, installedChoice = installedChoice, fileName = ModelSetup.archiveName(modelSetup.hardware, choice),
      )
    }
  }

  /**
   * The person's pack choice (first run, and Settings before anything is installed). It only decides which file they are told to
   * get and which one is picked up from Downloads; the models are checked and installed exactly as before. A small computer is not asked.
   */
  fun setModelChoice(choice: ModelChoice) {
    if (!modelSetup.choiceOffered || _model.value.installing) return
    save(_settings.value.copy(modelChoice = choice))
    refreshModel()
  }

  /** While a screen that shows the models is open, notice a bundle that is added or taken away (Downloads is looked at every two seconds). */
  private suspend fun watchModels() {
    while (true) {
      delay(2_000)
      if (_screen.value == Screen.SETTINGS || _screen.value == Screen.FIRST_RUN) {
        if (!_model.value.installing) withContext(Dispatchers.IO) { refreshModel() }
      }
    }
  }

  /** Verifies [zip] with the phone's installer (signature first, then every file) and installs it; the engine picks the model up when it is in. */
  fun installModels(zip: File) {
    if (_model.value.installing) return
    _model.update { it.copy(installing = true, done = 0, total = zip.length(), message = null, failed = false, zipOffer = null) }
    scope.launch(Dispatchers.IO) {
      var last = 0L
      val before = modelSetup.installedClass()
      val result = try {
        modelSetup.install(zip, progress = { d, tot ->
          val now = System.currentTimeMillis()
          if (now - last > 200 || d == tot) { last = now; _model.update { it.copy(done = d, total = tot) } }
        })
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("install failed", t)
        null
      }
      when (result) {
        is BundleResult.Installed -> {
          // What is installed is what the person has: it becomes their answer, so the file on the computer and the choice agree.
          modelSetup.installedChoice()?.let { save(_settings.value.copy(modelChoice = it)) }
          markInstalled(zip)
          // Save data to Standard: the better model reads the files again (the index stays; words inside documents and screenshots
          // come back as each file is read). Say so.
          if (ModelPlan.upgradesStack(before, modelSetup.installedClass() ?: BundleClass.LITE)) _model.update { it.copy(message = t("models_upgraded")) }
          modelSetup.installedModel()?.let { service.attachModel(it) }
          refreshModel()
        }
        is BundleResult.Refused -> _model.update { it.copy(installing = false, message = t(ModelSetup.refusalKey(result.reason, modelSetup.profile)), failed = true) }
        null -> _model.update { it.copy(installing = false, message = t("refusal_damaged"), failed = true) }
      }
    }
  }

  fun declineModels() = save(_settings.value.copy(modelsDeclined = true))

  /** A good install of [zip]: the panel says so and asks whether to delete the zip (F3). */
  internal fun markInstalled(zip: File) {
    _model.update { it.copy(installing = false, installed = modelSetup.installedLabel(), found = null, foundStamp = null, message = t("first_models_ready"), failed = false, zipOffer = ModelZipOffer.forZip(zip, modelsDir)) }
  }

  /** F3, "Keep it": the zip stays where it is and the question goes away. */
  fun keepModelZip() = _model.update { it.copy(zipOffer = null) }

  /** F3, "Delete it": removes the installed zip the person was asked about (their own file, in their own folder), and says what was freed. */
  fun deleteModelZip() {
    val zip = _model.value.zipOffer ?: return
    scope.launch(Dispatchers.IO) {
      val msg = ModelZipOffer.delete(zip)
      _model.update { it.copy(zipOffer = null, message = msg.first, failed = !msg.second) }
    }
  }

  // ---- settings ------------------------------------------------------------------------------------------------

  private val _settingsGeneralTick = MutableStateFlow(0)
  /** Bumped when a caller explicitly routes to Settings -> General (e.g. Quick Tour "Change shortcut"). */
  val settingsGeneralTick: StateFlow<Int> = _settingsGeneralTick.asStateFlow()

  fun openSettings() {
    _screen.value = Screen.SETTINGS
    refreshModel()
    scope.launch(Dispatchers.IO) { addOns.refresh() }
  }

  /** Opens Settings directly on the General section, even if Settings is already open on another tab (e.g. About). */
  fun openGeneralSettings() {
    _settingsGeneralTick.update { it + 1 }
    openSettings()
  }
  fun closeSettings() { _screen.value = Screen.MAIN }
  fun openLicences() { _screen.value = Screen.LICENCES }
  fun closeLicences() { _screen.value = Screen.SETTINGS }

  // ---- Clean & Space Saver (Phase 1: OS Trash only, 3-stage retrospective hashing, visual near-dups & Select Similar) ---

  internal var osTrash: trawl.desktop.clean.OsTrash = trawl.desktop.clean.OsTrash(log = appLog::log)
  private val _cleanSnapshot = MutableStateFlow<trawl.desktop.clean.CleanSnapshot?>(null)
  val cleanSnapshot: StateFlow<trawl.desktop.clean.CleanSnapshot?> = _cleanSnapshot.asStateFlow()
  private val _cleanScanning = MutableStateFlow(false)
  val cleanScanning: StateFlow<Boolean> = _cleanScanning.asStateFlow()
  private val _cleanError = MutableStateFlow<String?>(null)
  val cleanError: StateFlow<String?> = _cleanError.asStateFlow()
  private val _allScreenshots = MutableStateFlow<List<IndexedFile>?>(null)
  val allScreenshots: StateFlow<List<IndexedFile>?> = _allScreenshots.asStateFlow()
  private val _cleanKeepPrefs = MutableStateFlow<Set<Long>>(emptySet())
  val cleanKeepPrefs: StateFlow<Set<Long>> = _cleanKeepPrefs.asStateFlow()
  private val _similarPhotoThreshold = MutableStateFlow(_settings.value.cleanSimilarThreshold.coerceIn(0.80f, 0.99f))
  val similarPhotoThreshold: StateFlow<Float> = _similarPhotoThreshold.asStateFlow()
  private val _similarRescanning = MutableStateFlow(false)
  val similarRescanning: StateFlow<Boolean> = _similarRescanning.asStateFlow()
  private val _cleanTab = MutableStateFlow(trawl.desktop.clean.CleanTab.EXACT_DUPLICATES)
  val cleanTab: StateFlow<trawl.desktop.clean.CleanTab> = _cleanTab.asStateFlow()
  private val _organizePlan = MutableStateFlow<trawl.desktop.clean.OrganizationPlan?>(null)
  val organizePlan: StateFlow<trawl.desktop.clean.OrganizationPlan?> = _organizePlan.asStateFlow()
  private val _organizeLoading = MutableStateFlow(false)
  val organizeLoading: StateFlow<Boolean> = _organizeLoading.asStateFlow()
  private val _organizeError = MutableStateFlow<String?>(null)
  val organizeError: StateFlow<String?> = _organizeError.asStateFlow()
  private val _organizationBatches = MutableStateFlow<List<IndexStore.StoredOrgBatch>>(emptyList())
  val organizationBatches: StateFlow<List<IndexStore.StoredOrgBatch>> = _organizationBatches.asStateFlow()
  private val _lastOrgBatchId = MutableStateFlow<String?>(null)
  val lastOrgBatchId: StateFlow<String?> = _lastOrgBatchId.asStateFlow()
  private val _lastOrgSummary = MutableStateFlow<Pair<Int, Int>?>(null)
  val lastOrgSummary: StateFlow<Pair<Int, Int>?> = _lastOrgSummary.asStateFlow()
  private val _organizeSelectedFiles = MutableStateFlow<List<IndexedFile>?>(null)
  val organizeSelectedFiles: StateFlow<List<IndexedFile>?> = _organizeSelectedFiles.asStateFlow()
  private val _organizeSourceFolder = MutableStateFlow<String?>(null)
  val organizeSourceFolder: StateFlow<String?> = _organizeSourceFolder.asStateFlow()
  private val _organizeDestRoot = MutableStateFlow<String?>(null)
  val organizeDestRoot: StateFlow<String?> = _organizeDestRoot.asStateFlow()
  private val _organizeStrategy = MutableStateFlow(trawl.desktop.clean.OrganizeStrategy.SMART_TOPICS_MAGNET)
  val organizeStrategy: StateFlow<trawl.desktop.clean.OrganizeStrategy> = _organizeStrategy.asStateFlow()
  private val _topicsSnapshot = MutableStateFlow<trawl.desktop.clean.TopicsSnapshot?>(null)
  val topicsSnapshot: StateFlow<trawl.desktop.clean.TopicsSnapshot?> = _topicsSnapshot.asStateFlow()
  private val _topicsLoading = MutableStateFlow(false)
  val topicsLoading: StateFlow<Boolean> = _topicsLoading.asStateFlow()
  private val _topicsError = MutableStateFlow<String?>(null)
  val topicsError: StateFlow<String?> = _topicsError.asStateFlow()
  private val _selectedTopicId = MutableStateFlow<String?>(null)
  val selectedTopicId: StateFlow<String?> = _selectedTopicId.asStateFlow()
  private val _dataMapOpen = MutableStateFlow(false)
  val dataMapOpen: StateFlow<Boolean> = _dataMapOpen.asStateFlow()
  private val _dataMapProjection = MutableStateFlow<trawl.desktop.clean.DataMapProjection?>(null)
  val dataMapProjection: StateFlow<trawl.desktop.clean.DataMapProjection?> = _dataMapProjection.asStateFlow()
  private val _dataMapLoading = MutableStateFlow(false)
  val dataMapLoading: StateFlow<Boolean> = _dataMapLoading.asStateFlow()
  private val _dataMapError = MutableStateFlow<String?>(null)
  val dataMapError: StateFlow<String?> = _dataMapError.asStateFlow()
  private var cleanScanJob: kotlinx.coroutines.Job? = null
  private val cleanScanGen = java.util.concurrent.atomic.AtomicLong(0L)
  private var similarScanJob: kotlinx.coroutines.Job? = null
  private val similarScanGen = java.util.concurrent.atomic.AtomicLong(0L)
  private var organizePlanJob: kotlinx.coroutines.Job? = null
  private val organizePlanGen = java.util.concurrent.atomic.AtomicLong(0L)
  private var topicsJob: kotlinx.coroutines.Job? = null
  private val topicsGen = java.util.concurrent.atomic.AtomicLong(0L)
  private var dataMapJob: kotlinx.coroutines.Job? = null
  private val dataMapGen = java.util.concurrent.atomic.AtomicLong(0L)
  private val organizeApplying = AtomicBoolean(false)
  private val undoingBatchIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
  /** Active modal-dismiss hook registered by CleanScreen so Esc closes QuickLook/Compare/ProtectedFolders before leaving Screen.CLEAN. */
  @Volatile internal var dismissCleanOverlay: (() -> Boolean)? = null

  private fun protectedCleanFolders(): Set<java.nio.file.Path> =
    _settings.value.cleanExcludedFolders.mapNotNull { raw ->
      raw.takeIf { it.isNotBlank() }?.let {
        val f = File(it)
        runCatching { f.canonicalFile.toPath() }.getOrElse { f.toPath().toAbsolutePath().normalize() }
      }
    }.toSet()

  private fun invalidateTopicsCache() {
    topicsGen.incrementAndGet()
    topicsJob?.cancel()
    _topicsSnapshot.value = null
    _topicsLoading.value = false
    _topicsError.value = null
    if (_screen.value == Screen.CLEAN && _cleanTab.value == trawl.desktop.clean.CleanTab.TOPICS) {
      refreshTopics()
    }
  }

  private fun invalidateCleanCache() {
    cleanScanGen.incrementAndGet()
    similarScanGen.incrementAndGet()
    organizePlanGen.incrementAndGet()
    topicsGen.incrementAndGet()
    dataMapGen.incrementAndGet()
    cleanScanJob?.cancel()
    similarScanJob?.cancel()
    organizePlanJob?.cancel()
    topicsJob?.cancel()
    dataMapJob?.cancel()
    _cleanScanning.value = false
    _similarRescanning.value = false
    _organizeLoading.value = false
    _topicsLoading.value = false
    _dataMapLoading.value = false
    _cleanSnapshot.value = null
    _allScreenshots.value = null
    _cleanError.value = null
    _organizePlan.value = null
    _organizeError.value = null
    _organizeSelectedFiles.value = null
    _lastOrgBatchId.value = null
    _lastOrgSummary.value = null
    _topicsSnapshot.value = null
    _topicsError.value = null
    _selectedTopicId.value = null
    _dataMapOpen.value = false
    _dataMapProjection.value = null
    _dataMapError.value = null
  }

  fun selectCleanTab(tab: trawl.desktop.clean.CleanTab) {
    _cleanTab.value = tab
    if (tab == trawl.desktop.clean.CleanTab.UNDO_HISTORY) {
      refreshOrganizationBatches()
    } else if (tab == trawl.desktop.clean.CleanTab.TOPICS && _topicsSnapshot.value == null && !_topicsLoading.value) {
      refreshTopics()
    } else if (tab == trawl.desktop.clean.CleanTab.ORGANIZE && _organizePlan.value == null && !_organizeLoading.value) {
      val selected = _organizeSelectedFiles.value
      if (!selected.isNullOrEmpty()) {
        val dest = _organizeDestRoot.value ?: defaultOrganizeDestForFiles(selected)
        planOrganizeFiles(selected, File(dest).toPath(), _organizeStrategy.value)
      } else {
        val defaultSrc = _organizeSourceFolder.value ?: defaultOrganizeSourceFolder()
        if (defaultSrc != null) {
          val dest = _organizeDestRoot.value ?: defaultSrc
          planOrganizeFolder(File(defaultSrc).toPath(), File(dest).toPath(), _organizeStrategy.value)
        }
      }
    }
  }

  /** Lazily discovers Virtual Smart Collections ("Topics") off the UI thread. Strictly read-only (zero disk moves). */
  fun refreshTopics() {
    val gen = topicsGen.incrementAndGet()
    topicsJob?.cancel()
    _topicsLoading.value = true
    _topicsError.value = null
    val protected = _settings.value.cleanExcludedFolders
    topicsJob = scope.launch(Dispatchers.Default) {
      try {
        val snap = service.discoverTopics(protectedFolders = protected)
        if (topicsGen.get() != gen) return@launch
        if (snap != null) {
          _topicsSnapshot.value = snap
          val curSel = _selectedTopicId.value
          if (curSel == null || snap.topics.none { it.id == curSel }) {
            _selectedTopicId.value = snap.topics.firstOrNull()?.id
          }
        } else {
          _topicsError.value = t("clean_error_unavailable")
        }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (topicsGen.get() != gen) return@launch
        appLog.logException("refreshTopics failed", t)
        _topicsError.value = UserErrorMapper.toUserMessage(t, "topics_error_failed")
      } finally {
        if (topicsGen.get() == gen) _topicsLoading.value = false
      }
    }
  }

  fun selectTopic(topicId: String?) {
    _selectedTopicId.value = topicId
  }

  /** Closes the 3D Data Map (if open) and jumps straight to [topicId] inside Clean & Organize -> Topics. */
  fun openTopicsForTopic(topicId: String?) {
    closeDataMap()
    if (topicId != null) _selectedTopicId.value = topicId
    openClean(trawl.desktop.clean.CleanTab.TOPICS)
  }

  /** Lazily opens the 7-tap "Your Data Map" 3D observatory overlay (0% CPU/GPU/RAM until opened). */
  fun openDataMap() {
    val gen = dataMapGen.incrementAndGet()
    dataMapJob?.cancel()
    _dataMapOpen.value = true
    _dataMapLoading.value = true
    _dataMapError.value = null
    val protected = _settings.value.cleanExcludedFolders
    dataMapJob = scope.launch(Dispatchers.Default) {
      try {
        val built = service.buildDataMapProjection(protectedFolders = protected)
        if (dataMapGen.get() != gen) return@launch
        if (built != null) {
          val (snap, projection) = built
          _dataMapProjection.value = projection
          if (_topicsSnapshot.value == null) {
            _topicsSnapshot.value = snap
            if (_selectedTopicId.value == null) _selectedTopicId.value = snap.topics.firstOrNull()?.id
          }
        } else {
          _dataMapError.value = t("clean_error_unavailable")
        }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (dataMapGen.get() != gen) return@launch
        appLog.logException("openDataMap failed", t)
        _dataMapError.value = UserErrorMapper.toUserMessage(t, "datamap_error_failed")
      } finally {
        if (dataMapGen.get() == gen) _dataMapLoading.value = false
      }
    }
  }

  /** Dismisses the 3D Data Map overlay and immediately frees its projected point arrays. */
  fun closeDataMap() {
    dataMapGen.incrementAndGet()
    dataMapJob?.cancel()
    dataMapJob = null
    _dataMapOpen.value = false
    _dataMapLoading.value = false
    _dataMapError.value = null
    _dataMapProjection.value = null
  }

  /** Subtle quiet status whisper for taps 4..6 of the 7-tap logo Easter egg. */
  fun whisperDataMapTaps(remaining: Int) {
    say(tn("datamap_taps_more", remaining, com.craneai.findr.ui.common.formatCount(remaining)))
  }

  fun openClean(tab: trawl.desktop.clean.CleanTab = trawl.desktop.clean.CleanTab.EXACT_DUPLICATES) {
    _cleanTab.value = tab
    _screen.value = Screen.CLEAN
    scope.launch(Dispatchers.IO) {
      try {
        _cleanKeepPrefs.value = service.readCleanKeepPrefs()
        _organizationBatches.value = service.listOrganizationBatches()
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("openClean prefs/batches load failed", t)
      }
    }
    if (_cleanSnapshot.value == null && !_cleanScanning.value) {
      scanClean()
    }
    if (tab == trawl.desktop.clean.CleanTab.ORGANIZE || tab == trawl.desktop.clean.CleanTab.TOPICS) {
      selectCleanTab(tab)
    }
  }

  /** Opens Clean & Organize directly on the Organize tab pre-loaded with [files] from Multi-Select. */
  fun openOrganizeForFiles(files: List<IndexedFile>) {
    if (files.isEmpty()) return
    val dest = defaultOrganizeDestForFiles(files)
    _organizeSelectedFiles.value = files
    _organizeSourceFolder.value = null
    _organizeDestRoot.value = dest
    _lastOrgBatchId.value = null
    _lastOrgSummary.value = null
    _cleanTab.value = trawl.desktop.clean.CleanTab.ORGANIZE
    _screen.value = Screen.CLEAN
    refreshOrganizationBatches()
    planOrganizeFiles(files, File(dest).toPath(), _organizeStrategy.value)
  }

  /** Switches Organize source from selected files back to folder mode. */
  fun switchOrganizeToFolderMode() {
    _organizeSelectedFiles.value = null
    val defaultSrc = defaultOrganizeSourceFolder()
    if (defaultSrc != null) {
      _organizeSourceFolder.value = defaultSrc
      _organizeDestRoot.value = defaultSrc
      planOrganizeFolder(File(defaultSrc).toPath(), File(defaultSrc).toPath(), _organizeStrategy.value)
    } else {
      _organizePlan.value = null
    }
  }

  private fun defaultOrganizeSourceFolder(): String? {
    val home = System.getProperty("user.home")?.let(::File)
    val downloads = home?.let { File(it, "Downloads") }?.takeIf { it.isDirectory }?.absolutePath
    val watched = _settings.value.folders
    return watched.firstOrNull { File(it).name.equals("Downloads", ignoreCase = true) && File(it).isDirectory }
      ?: downloads?.takeIf { dl -> watched.any { runCatching { File(it).canonicalPath == File(dl).canonicalPath }.getOrDefault(false) } }
      ?: watched.firstOrNull { File(it).isDirectory }
      ?: downloads
  }

  private fun defaultOrganizeDestForFiles(files: List<IndexedFile>): String {
    val parents = files.mapNotNull { File(trawl.desktop.clean.SmartKeepRanker.pathOf(it)).parentFile?.absolutePath }.distinct()
    if (parents.size == 1) return parents[0]
    val home = System.getProperty("user.home")?.let(::File)
    val docs = home?.let { File(it, "Documents") }?.takeIf { it.isDirectory }?.absolutePath
    return docs ?: parents.firstOrNull() ?: _settings.value.folders.firstOrNull() ?: System.getProperty("user.home").orEmpty()
  }

  fun refreshOrganizationBatches() {
    scope.launch(Dispatchers.IO) {
      try {
        _organizationBatches.value = service.listOrganizationBatches()
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("listOrganizationBatches failed", t)
      }
    }
  }

  /** Plans a dry-run folder organization off the UI thread, guarded by `organizePlanGen`. */
  fun planOrganizeFolder(
    folder: java.nio.file.Path,
    destinationRoot: java.nio.file.Path,
    strategy: trawl.desktop.clean.OrganizeStrategy,
  ) {
    val folderStr = runCatching { folder.toFile().canonicalPath }.getOrElse { folder.toAbsolutePath().normalize().toString() }
    val destStr = runCatching { destinationRoot.toFile().canonicalPath }.getOrElse { destinationRoot.toAbsolutePath().normalize().toString() }
    _organizeSelectedFiles.value = null
    _organizeSourceFolder.value = folderStr
    _organizeDestRoot.value = destStr
    _organizeStrategy.value = strategy
    _lastOrgBatchId.value = null
    _lastOrgSummary.value = null
    val gen = organizePlanGen.incrementAndGet()
    organizePlanJob?.cancel()
    _organizeLoading.value = true
    _organizeError.value = null
    val protected = _settings.value.cleanExcludedFolders
    organizePlanJob = scope.launch(Dispatchers.IO) {
      try {
        val plan = service.planOrganizeFolder(
          folderPath = folderStr,
          destinationRoot = destStr,
          strategy = strategy,
          protectedFolders = protected,
        )
        if (organizePlanGen.get() != gen) return@launch
        if (plan != null) {
          _organizePlan.value = plan
        } else {
          _organizeError.value = t("clean_error_unavailable")
        }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (organizePlanGen.get() != gen) return@launch
        appLog.logException("planOrganizeFolder failed", t)
        _organizeError.value = UserErrorMapper.toUserMessage(t, "clean_error_failed")
      } finally {
        if (organizePlanGen.get() == gen) _organizeLoading.value = false
      }
    }
  }

  /** Plans a dry-run organization for explicit selected [files] off the UI thread, guarded by `organizePlanGen`. */
  fun planOrganizeFiles(
    files: List<IndexedFile>,
    destinationRoot: java.nio.file.Path,
    strategy: trawl.desktop.clean.OrganizeStrategy,
  ) {
    val destStr = runCatching { destinationRoot.toFile().canonicalPath }.getOrElse { destinationRoot.toAbsolutePath().normalize().toString() }
    _organizeSelectedFiles.value = files
    _organizeSourceFolder.value = null
    _organizeDestRoot.value = destStr
    _organizeStrategy.value = strategy
    _lastOrgBatchId.value = null
    _lastOrgSummary.value = null
    val gen = organizePlanGen.incrementAndGet()
    organizePlanJob?.cancel()
    _organizeLoading.value = true
    _organizeError.value = null
    val protected = _settings.value.cleanExcludedFolders
    val label = tn("organize_selected_files", files.size, com.craneai.findr.ui.common.formatCount(files.size))
    organizePlanJob = scope.launch(Dispatchers.IO) {
      try {
        val plan = service.planOrganizeFiles(
          files = files,
          sourceLabel = label,
          destinationRoot = destStr,
          strategy = strategy,
          protectedFolders = protected,
        )
        if (organizePlanGen.get() != gen) return@launch
        if (plan != null) {
          _organizePlan.value = plan
        } else {
          _organizeError.value = t("clean_error_unavailable")
        }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (organizePlanGen.get() != gen) return@launch
        appLog.logException("planOrganizeFiles failed", t)
        _organizeError.value = UserErrorMapper.toUserMessage(t, "clean_error_failed")
      } finally {
        if (organizePlanGen.get() == gen) _organizeLoading.value = false
      }
    }
  }

  /** Atomically executes [plan] on `Dispatchers.IO`, refreshes results/batches/clean snapshot, and dispatches [onDone] on EDT. */
  fun applyOrganizationPlan(
    plan: trawl.desktop.clean.OrganizationPlan,
    excludedFileIds: Set<Long> = emptySet(),
    folderRenames: Map<String, String> = emptyMap(),
    onDone: (trawl.desktop.clean.OrganizationApplyResult) -> Unit = {},
  ) {
    if (!organizeApplying.compareAndSet(false, true)) return
    previewPlayer.stop()
    scope.launch(Dispatchers.IO) {
      val result = try {
        service.applyOrganizationPlan(plan, excludedFileIds, folderRenames)
          ?: trawl.desktop.clean.OrganizationApplyResult(null, 0, 0, emptyList(), listOf("index"), mapOf("index" to t("clean_error_unavailable")))
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("applyOrganizationPlan failed", t)
        val msg = UserErrorMapper.toUserMessage(t, "organize_move_failed")
        trawl.desktop.clean.OrganizationApplyResult(null, 0, 0, emptyList(), listOf("apply"), mapOf("apply" to msg))
      } finally {
        organizeApplying.set(false)
      }
      if (result.movedCount > 0) {
        val touchedFolders = plan.folders.count { f -> f.moves.any { it.file.id in result.movedIds } }.coerceAtLeast(1)
        _lastOrgBatchId.value = result.batchId
        _lastOrgSummary.value = result.movedCount to touchedFolders
        _organizationBatches.value = service.listOrganizationBatches()
        refreshResults()
        invalidateTopicsCache()
        if (_cleanSnapshot.value != null) scanClean()
        // Prune moved files from current Organize plan preview so user immediately sees remaining untouched files
        val movedSet = result.movedIds.toHashSet()
        _organizePlan.update { cur ->
          cur?.copy(
            folders = cur.folders.mapNotNull { f ->
              val rem = f.moves.filterNot { it.file.id in movedSet }
              if (rem.isEmpty()) null else f.copy(moves = rem)
            },
          )
        }
        val msg = when {
          result.failedPaths.isNotEmpty() -> t(
            "organize_moved_partial",
            com.craneai.findr.ui.common.formatCount(result.movedCount),
            com.craneai.findr.ui.common.formatCount(result.failedPaths.size),
            result.errors.values.firstOrNull().orEmpty(),
          )
          result.movedCount == 1 && touchedFolders == 1 -> t("organize_moved_notice_one")
          touchedFolders == 1 -> t("organize_moved_notice_one_folder", com.craneai.findr.ui.common.formatCount(result.movedCount))
          else -> t(
            "organize_moved_notice",
            com.craneai.findr.ui.common.formatCount(result.movedCount),
            com.craneai.findr.ui.common.formatCount(touchedFolders),
          )
        }
        say(msg, good = result.failedPaths.isEmpty())
      } else {
        val err = result.errors.values.firstOrNull() ?: t("organize_move_failed")
        say(err, good = false)
      }
      javax.swing.SwingUtilities.invokeLater { onDone(result) }
    }
  }

  /** Atomically moves [files] directly into [targetDir] (from Multi-Select `Move to folder…`), recording a 1-click Undo batch. */
  fun moveFilesToFolder(
    files: List<IndexedFile>,
    targetDir: java.nio.file.Path,
    onDone: (trawl.desktop.clean.OrganizationApplyResult) -> Unit = {},
  ) {
    if (files.isEmpty()) return
    previewPlayer.stop()
    val destStr = runCatching { targetDir.toFile().canonicalPath }.getOrElse { targetDir.toAbsolutePath().normalize().toString() }
    scope.launch(Dispatchers.IO) {
      val result = try {
        service.moveFilesToFolder(files, destStr)
          ?: trawl.desktop.clean.OrganizationApplyResult(null, 0, 0, emptyList(), listOf("index"), mapOf("index" to t("clean_error_unavailable")))
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("moveFilesToFolder failed", t)
        val msg = UserErrorMapper.toUserMessage(t, "organize_move_failed")
        trawl.desktop.clean.OrganizationApplyResult(null, 0, 0, emptyList(), listOf("move"), mapOf("move" to msg))
      }
      if (result.movedCount > 0) {
        _organizationBatches.value = service.listOrganizationBatches()
        refreshResults()
        invalidateTopicsCache()
        if (_cleanSnapshot.value != null) scanClean()
        val msg = when {
          result.failedPaths.isNotEmpty() -> t(
            "organize_moved_partial",
            com.craneai.findr.ui.common.formatCount(result.movedCount),
            com.craneai.findr.ui.common.formatCount(result.failedPaths.size),
            result.errors.values.firstOrNull().orEmpty(),
          )
          result.movedCount == 1 -> t("organize_moved_notice_one")
          else -> t("organize_moved_notice_one_folder", com.craneai.findr.ui.common.formatCount(result.movedCount))
        }
        say(msg, good = result.failedPaths.isEmpty())
      } else {
        val err = result.errors.values.firstOrNull() ?: t("organize_move_failed")
        say(err, good = false)
      }
      javax.swing.SwingUtilities.invokeLater { onDone(result) }
    }
  }

  /** Reverts a recorded organization batch in reverse order, refreshing search results, Clean snapshot, and Undo History. */
  fun undoOrganizationBatch(batchId: String) {
    if (!undoingBatchIds.add(batchId)) return
    previewPlayer.stop()
    scope.launch(Dispatchers.IO) {
      val result = try {
        service.undoOrganizationBatch(batchId)
          ?: trawl.desktop.clean.OrganizationUndoResult(batchId, 0, listOf(batchId), mapOf(batchId to t("clean_error_unavailable")))
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("undoOrganizationBatch failed", t)
        val msg = UserErrorMapper.toUserMessage(t, "organize_undo_failed")
        trawl.desktop.clean.OrganizationUndoResult(batchId, 0, listOf(batchId), mapOf(batchId to msg))
      } finally {
        undoingBatchIds.remove(batchId)
      }
      _organizationBatches.value = service.listOrganizationBatches()
      if (_lastOrgBatchId.value == batchId) {
        _lastOrgBatchId.value = null
        _lastOrgSummary.value = null
      }
      if (result.restoredCount > 0) {
        refreshResults()
        invalidateTopicsCache()
        if (_cleanSnapshot.value != null) scanClean()
        val srcFolder = _organizeSourceFolder.value
        val destRoot = _organizeDestRoot.value
        if (srcFolder != null && destRoot != null && _cleanTab.value == trawl.desktop.clean.CleanTab.ORGANIZE) {
          planOrganizeFolder(File(srcFolder).toPath(), File(destRoot).toPath(), _organizeStrategy.value)
        }
        say(tn("organize_restored_notice", result.restoredCount, com.craneai.findr.ui.common.formatCount(result.restoredCount)), good = result.failedPaths.isEmpty())
      } else {
        val err = result.errors.values.firstOrNull() ?: t("organize_undo_failed")
        say(err, good = false)
      }
    }
  }

  fun closeClean() {
    _screen.value = Screen.MAIN
  }

  /** Scans exact duplicates, visual near-duplicates, old screenshots, and large files off the UI thread. */
  fun scanClean() {
    val gen = cleanScanGen.incrementAndGet()
    similarScanGen.incrementAndGet()
    cleanScanJob?.cancel()
    similarScanJob?.cancel()
    _cleanScanning.value = true
    _similarRescanning.value = false
    _cleanError.value = null
    val simThreshold = _similarPhotoThreshold.value
    val protected = protectedCleanFolders()
    cleanScanJob = scope.launch(Dispatchers.IO) {
      try {
        val prefs = service.readCleanKeepPrefs()
        val snap = service.scanCleanSnapshot(
          similarPhotoThreshold = simThreshold,
          protectedFolders = protected,
        )
        if (cleanScanGen.get() != gen) return@launch
        _cleanKeepPrefs.value = prefs
        if (snap != null) {
          _cleanSnapshot.value = snap
        } else {
          _cleanError.value = t("clean_error_unavailable")
        }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (cleanScanGen.get() != gen) return@launch
        appLog.logException("clean scan failed", t)
        _cleanError.value = UserErrorMapper.toUserMessage(t, "clean_error_failed")
      } finally {
        if (cleanScanGen.get() == gen) {
          _cleanScanning.value = false
        }
      }
    }
  }

  /**
   * Adjusts the Clean → Similar Photos & Bursts cosine threshold (`0.80f..0.99f`) and fast-recomputes ONLY
   * `similarGroups` on `Dispatchers.IO` (skipping exact duplicate re-hashing, guarded by `similarScanGen` & `cleanScanGen`).
   */
  fun setSimilarPhotoThreshold(threshold: Float) {
    val clamped = threshold.coerceIn(0.80f, 0.99f)
    _similarPhotoThreshold.value = clamped
    if (kotlin.math.abs(_settings.value.cleanSimilarThreshold - clamped) >= 0.001f) {
      val updated = _settings.value.copy(cleanSimilarThreshold = clamped)
      _settings.value = updated
      runCatching { settingsStore.save(updated) }.onFailure { appLog.log("settings not saved: ${it.message}") }
    }
    val currentSnap = _cleanSnapshot.value ?: return
    val gen = similarScanGen.incrementAndGet()
    val scanGenAtStart = cleanScanGen.get()
    similarScanJob?.cancel()
    _similarRescanning.value = true
    similarScanJob = scope.launch(Dispatchers.IO) {
      try {
        val exactNonKeeperIds = currentSnap.exactGroups
          .flatMap { g -> g.items.filterNot { it.keepRecommended }.map { it.file.id } }
          .toHashSet()
        val groups = service.scanSimilarPhotoGroups(
          threshold = clamped,
          excludeFileIds = exactNonKeeperIds,
          protectedFolders = protectedCleanFolders(),
        )
        if (similarScanGen.get() != gen || cleanScanGen.get() != scanGenAtStart) return@launch
        if (groups != null) {
          _cleanSnapshot.update { snap -> snap?.copy(similarGroups = groups) }
        } else {
          _cleanError.value = t("clean_error_unavailable")
        }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        if (similarScanGen.get() != gen || cleanScanGen.get() != scanGenAtStart) return@launch
        appLog.logException("similar photo threshold rescan failed", t)
        _cleanError.value = UserErrorMapper.toUserMessage(t, "clean_error_failed")
      } finally {
        if (similarScanGen.get() == gen) {
          _similarRescanning.value = false
        }
      }
    }
  }

  fun loadAllScreenshots() {
    val protected = protectedCleanFolders()
    scope.launch(Dispatchers.IO) {
      try {
        _allScreenshots.value = service.screenshotsOlderThan(Long.MAX_VALUE, protectedFolders = protected)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("loadAllScreenshots failed", t)
        _cleanError.value = UserErrorMapper.toUserMessage(t, "clean_error_failed")
      }
    }
  }

  /** Persists user-chosen kept files (`keepIds`) and removes re-checked files (`unprotectIds`) from `clean_keep_prefs`. */
  fun saveCleanKeepPreferences(keepIds: Set<Long>, unprotectIds: Set<Long> = emptySet(), silent: Boolean = false) {
    if (keepIds.isEmpty() && unprotectIds.isEmpty()) return
    scope.launch(Dispatchers.IO) {
      try {
        service.saveCleanKeepPrefs(keepIds, unprotectIds)
        _cleanKeepPrefs.value = service.readCleanKeepPrefs()
        if (!silent) {
          val msg = if (keepIds.isNotEmpty()) {
            tn("clean_prefs_saved_notice", keepIds.size, com.craneai.findr.ui.common.formatCount(keepIds.size))
          } else {
            t("clean_prefs_updated_notice")
          }
          say(msg, good = true)
        }
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("saveCleanKeepPreferences failed", t)
        say(UserErrorMapper.toUserMessage(t, "clean_error_failed"), good = false)
      }
    }
  }

  /** Clears all saved Clean keep preferences so Smart-Keep recommendations apply fresh again. */
  fun resetCleanKeepPreferences() {
    scope.launch(Dispatchers.IO) {
      try {
        service.clearCleanKeepPrefs()
        _cleanKeepPrefs.value = emptySet()
        say(t("clean_prefs_reset_notice"), good = true)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("resetCleanKeepPreferences failed", t)
        say(UserErrorMapper.toUserMessage(t, "clean_error_failed"), good = false)
      }
    }
  }

  /** Protects [folder] from Clean suggestions while keeping it 100% searchable in Trawl. */
  fun protectCleanFolder(folder: java.nio.file.Path) {
    val norm = runCatching { folder.toFile().canonicalPath }.getOrElse { folder.toAbsolutePath().normalize().toString() }
    val cur = _settings.value.cleanExcludedFolders
    val next = if (cur.any { it == norm }) cur else cur + norm
    val updated = _settings.value.copy(cleanExcludedFolders = next)
    _settings.value = updated
    runCatching { settingsStore.save(updated) }.onFailure { appLog.log("settings not saved: ${it.message}") }
    val label = folder.fileName?.toString()?.takeIf { it.isNotBlank() } ?: norm
    say(t("clean_protected_added_notice", label), good = true)
    if (_allScreenshots.value != null) loadAllScreenshots()
    invalidateTopicsCache()
    scanClean()
  }

  /** Removes [folder] from Clean protected folders and refreshes Clean results. */
  fun unprotectCleanFolder(folder: java.nio.file.Path) {
    val norm = runCatching { folder.toFile().canonicalPath }.getOrElse { folder.toAbsolutePath().normalize().toString() }
    val raw = folder.toString()
    val updated = _settings.value.copy(
      cleanExcludedFolders = _settings.value.cleanExcludedFolders.filterNot { it == norm || it == raw },
    )
    _settings.value = updated
    runCatching { settingsStore.save(updated) }.onFailure { appLog.log("settings not saved: ${it.message}") }
    val label = folder.fileName?.toString()?.takeIf { it.isNotBlank() } ?: norm
    say(t("clean_protected_removed_notice", label), good = true)
    if (_allScreenshots.value != null) loadAllScreenshots()
    invalidateTopicsCache()
    scanClean()
  }

  /**
   * Moves [files] to the OS Trash / Recycle Bin by default, or permanently deletes regular non-symlink files when
   * [permanent] is explicitly opted into via confirmation. Removes ONLY actually-removed IDs from [IndexService],
   * updates Clean & search results immediately, and surfaces any per-file error clearly.
   */
  fun trashFiles(
    files: List<IndexedFile>,
    permanent: Boolean = false,
    onDone: (trawl.desktop.clean.TrashOutcome) -> Unit = {},
  ) {
    if (files.isEmpty()) return
    previewPlayer.stop()
    scope.launch(Dispatchers.IO) {
      val outcome = try {
        if (permanent) osTrash.deletePermanently(files) else osTrash.moveToTrash(files)
      } catch (t: Throwable) {
        t.rethrowIfCancellationOrFatal()
        appLog.logException("trashFiles(permanent=$permanent) failed", t)
        val msg = UserErrorMapper.toUserMessage(t, if (permanent) "clean_delete_permanent_failed" else "clean_trash_failed")
        say(msg, good = false)
        val failOutcome = trawl.desktop.clean.TrashOutcome(emptyList(), 0L, files.map { trawl.desktop.clean.SmartKeepRanker.pathOf(it) }, mapOf("trash" to msg))
        javax.swing.SwingUtilities.invokeLater { onDone(failOutcome) }
        return@launch
      }
      if (outcome.trashedIds.isNotEmpty()) {
        val idSet = outcome.trashedIds.toHashSet()
        service.removeFromIndex(outcome.trashedIds)
        synchronized(browseLock) {
          for (id in idSet) {
            browseSeenIds.remove(id)
            rowIndex.remove(id)
          }
        }
        _results.update { existing ->
          val kept = trawl.desktop.ui.AppendList.from(existing.rows.filterNot { it.file.id in idSet })
          val keptPriv = trawl.desktop.ui.AppendList.from(existing.privateCandidateFiles.filterNot { it.id in idSet })
          existing.copy(
            rows = kept,
            appendedTail = emptyList(),
            hasSensitive = kept.any { it.file.sensitive },
            privateCandidateFiles = keptPriv,
          )
        }
        _cleanSnapshot.update { snap -> snap?.let { pruneCleanSnapshot(it, idSet) } }
        _allScreenshots.update { list -> list?.filterNot { it.id in idSet } }
        invalidateTopicsCache()
        refreshResults()
      }
      when {
        outcome.failedPaths.isEmpty() && outcome.trashedIds.isNotEmpty() -> {
          val n = outcome.trashedIds.size
          val key = if (permanent) "clean_deleted_permanent_notice" else "clean_trashed_notice"
          say(
            tn(key, n, com.craneai.findr.ui.common.formatCount(n), com.craneai.findr.ui.common.formatBytes(outcome.trashedBytes)),
            good = true,
          )
        }
        outcome.trashedIds.isNotEmpty() && outcome.failedPaths.isNotEmpty() -> {
          val err = outcome.errors.values.firstOrNull().orEmpty()
          val key = if (permanent) "clean_deleted_permanent_partial" else "clean_trashed_partial"
          say(
            t(
              key,
              com.craneai.findr.ui.common.formatCount(outcome.trashedIds.size),
              com.craneai.findr.ui.common.formatCount(outcome.failedPaths.size),
              err,
            ),
            good = false,
          )
        }
        else -> {
          val err = outcome.errors.values.firstOrNull()
            ?: t(if (permanent) "clean_delete_permanent_failed" else "clean_trash_failed")
          say(err, good = false)
        }
      }
      javax.swing.SwingUtilities.invokeLater { onDone(outcome) }
    }
  }

  /** Checks for byte-identical duplicates strictly among [files] (for Multi-Select Inspector's `Check duplicates`). */
  suspend fun checkDuplicatesInSelection(files: List<IndexedFile>): trawl.desktop.clean.DuplicateScanner.ScanResult =
    withContext(Dispatchers.IO) {
      service.checkDuplicatesAmong(files)
        ?: trawl.desktop.clean.DuplicateScanner.ScanResult(emptyList(), trawl.desktop.clean.DuplicateScanner.ScanStats(0, 0, 0, 0))
    }

  /** Finds indexed files similar to [seed] above [minSimilarity] (for `Select similar…` slider dialog). */
  suspend fun findSimilarMatches(
    seed: IndexedFile,
    minSimilarity: Float,
    sameKindOnly: Boolean,
    limit: Int = 100,
  ): List<trawl.desktop.clean.SimilarMatch> = withContext(Dispatchers.IO) {
    service.selectSimilarMatches(seed, minSimilarity, sameKindOnly, limit)
  }

  /** Ensures [files] exist in [rowById] so multi-selecting files from `Select similar…` resolves cleanly even across pages. */
  fun cacheFilesForSelection(files: List<IndexedFile>) {
    synchronized(browseLock) {
      for (f in files) {
        rowIndex.putIfAbsent(f.id, ResultRow(file = f, snippet = null, reason = null, page = null, strong = true))
      }
    }
  }

  private fun pruneCleanSnapshot(snap: trawl.desktop.clean.CleanSnapshot, removedIds: Set<Long>): trawl.desktop.clean.CleanSnapshot {
    fun pruneGroups(groups: List<trawl.desktop.clean.DuplicateGroup>): List<trawl.desktop.clean.DuplicateGroup> =
      groups.mapNotNull { g ->
        val kept = g.items.filterNot { it.file.id in removedIds }
        if (kept.size < 2 || kept.all { it.keepRecommended }) {
          null
        } else {
          val hasKeeper = kept.any { it.keepRecommended }
          val normalized = if (hasKeeper) kept else kept.mapIndexed { i, item -> item.copy(keepRecommended = i == 0) }
          val reclaimable = normalized.filterNot { it.keepRecommended }.sumOf { it.file.sizeBytes }
          g.copy(items = normalized, reclaimableBytes = reclaimable)
        }
      }
    return snap.copy(
      exactGroups = pruneGroups(snap.exactGroups),
      similarGroups = pruneGroups(snap.similarGroups),
      oldScreenshots = snap.oldScreenshots.filterNot { it.id in removedIds },
      largeFiles = snap.largeFiles.filterNot { it.id in removedIds },
    )
  }
  fun setTheme(c: ThemeChoice) = save(_settings.value.copy(theme = c))
  fun setTextSize(size: TextSize) = save(_settings.value.copy(textSize = size))
  fun setContrast(c: ContrastChoice) = save(_settings.value.copy(contrast = c))
  fun setCompactVectors(on: Boolean) {
    if (_settings.value.compactVectors == on) return
    save(_settings.value.copy(compactVectors = on))
    scope.launch(Dispatchers.IO) {
      service.setCompactVectors(on)
      _storage.value = readStorage()
    }
  }

  // ---- opt-in Local MCP server ---------------------------------------------------------------------------------

  /** Toggles opt-in Local MCP access ON or OFF. When OFF, the loopback HTTP server is stopped immediately (zero sockets). */
  fun setMcpEnabled(on: Boolean) {
    if (_settings.value.mcpEnabled == on) return
    save(_settings.value.copy(mcpEnabled = on))
    syncMcpServer()
  }

  /** Toggles whether AI agents (MCP & CLI) may search inside [folderPath] (`FOLDERS AGENTS CAN SEE` bitmask scope). */
  fun setMcpFolderAllowed(folderPath: String, allowed: Boolean) {
    val next = trawl.desktop.mcp.McpFolderScope.toggleRoot(
      _settings.value,
      privacy.settings.value.rules.privateFolders,
      folderPath,
      allowed,
    )
    save(_settings.value.copy(mcpAllowedFolders = next))
  }

  /** Effective granular AI agent scope policy combining watched folders, shared exceptions, excludes, and private folders. */
  fun mcpScopePolicy(): trawl.desktop.mcp.McpScopePolicy =
    trawl.desktop.mcp.McpFolderScope.resolvePolicy(_settings.value, privacy.settings.value.rules.privateFolders)

  /** True when [file] is currently accessible to AI agents under the active granular scope and privacy rules. */
  fun isFileAllowedForMcp(file: IndexedFile): Boolean {
    if (trawl.desktop.mcp.McpPrivacy.isExcluded(file)) return false
    return mcpScopePolicy().isFileAllowed(trawl.desktop.mcp.McpPrivacy.pathOf(file))
  }

  /** Fast SQLite-only count of files currently visible to AI agents under the active granular scope. */
  fun mcpVisibleFileCount(): Int = service.searchHooks.access.read(0) {
    service.searchHooks.store()?.let { trawl.desktop.mcp.McpPrivacy.visibleCountsByKind(it, mcpScopePolicy()).values.sum() } ?: 0
  }

  /** Explicitly shares one or more specific files or subfolders with AI agents (`mcpAllowedFiles`). */
  fun addMcpAllowedPaths(paths: List<String>) {
    var cur = _settings.value
    var added = 0
    val privateFolders = privacy.settings.value.rules.privateFolders
    for (p in paths) {
      val trimmed = p.trim()
      if (trimmed.isEmpty()) continue
      if (trawl.desktop.mcp.McpFolderScope.hasPrivateAncestor(trimmed, privateFolders)) continue
      val next = trawl.desktop.mcp.McpFolderScope.addAllowedPath(cur, trimmed)
      if (next != cur) { cur = next; added++ }
    }
    if (added > 0) {
      save(cur)
      say(t("mcp_toast_shared"), good = true)
    }
  }

  /** Removes a previously shared file or subfolder exception (`mcpAllowedFiles`). */
  fun removeMcpAllowedPath(path: String) {
    val next = trawl.desktop.mcp.McpFolderScope.removeAllowedPath(_settings.value, path)
    if (next != _settings.value) save(next)
  }

  /** Explicitly hides one or more specific files or subfolders from AI agents (`mcpExcludedFolders` / `mcpExcludedFiles`). */
  fun addMcpExcludedPaths(paths: List<String>) {
    var cur = _settings.value
    var added = 0
    for (p in paths) {
      val trimmed = p.trim()
      if (trimmed.isEmpty()) continue
      val next = trawl.desktop.mcp.McpFolderScope.addExcludedPath(cur, trimmed)
      if (next != cur) { cur = next; added++ }
    }
    if (added > 0) {
      save(cur)
      say(t("mcp_toast_hidden"), good = true)
    }
  }

  /** Removes a hidden file or subfolder exception (`mcpExcludedFolders` / `mcpExcludedFiles`). */
  fun removeMcpExcludedPath(path: String) {
    val next = trawl.desktop.mcp.McpFolderScope.removeExcludedPath(_settings.value, path)
    if (next != _settings.value) save(next)
  }

  /**
   * Right-click toggle for a file row in Main Window or Quick Panel: shares or hides [file] for AI agents with
   * immediate persistence and honest toast feedback (never overrides private/sensitive files or excluded parent folders silently).
   */
  fun setMcpFileAccessible(file: IndexedFile, allow: Boolean): String {
    if (trawl.desktop.mcp.McpPrivacy.isExcluded(file)) {
      val msg = t("mcp_toast_private_always_hidden")
      say(msg, good = false)
      return msg
    }
    val path = trawl.desktop.mcp.McpPrivacy.pathOf(file)
    val cur = _settings.value
    val privateFolders = privacy.settings.value.rules.privateFolders
    if (!allow) {
      val next = trawl.desktop.mcp.McpFolderScope.addExcludedPath(cur, path, isDir = false)
      save(next)
      val msg = t("mcp_toast_hidden")
      say(msg, good = true)
      return msg
    }
    // Sharing: check if an excluded parent folder or private folder still overrides individual files.
    val policy = trawl.desktop.mcp.McpFolderScope.resolvePolicy(cur, privateFolders)
    if (policy.isExcludedByFolder(path)) {
      val msg = t("mcp_toast_parent_hidden")
      say(msg, good = false)
      return msg
    }
    // Clear exact-file exclusion first; if still not covered by an allowed folder, add to mcpAllowedFiles.
    val unexcluded = trawl.desktop.mcp.McpFolderScope.removeExcludedPath(cur, path)
    val afterUnexclude = trawl.desktop.mcp.McpFolderScope.resolvePolicy(unexcluded, privateFolders)
    val finalSettings = if (afterUnexclude.isFileAllowed(path)) {
      unexcluded
    } else {
      trawl.desktop.mcp.McpFolderScope.addAllowedPath(unexcluded, path)
    }
    save(finalSettings)
    val msg = t("mcp_toast_shared")
    say(msg, good = true)
    return msg
  }

  /** Batch right-click toggle for multiple selected file rows. */
  fun setMcpFilesAccessible(files: List<IndexedFile>, allow: Boolean) {
    val eligible = files.filterNot { trawl.desktop.mcp.McpPrivacy.isExcluded(it) }
    if (eligible.isEmpty()) {
      say(t("mcp_toast_private_always_hidden"), good = false)
      return
    }
    var cur = _settings.value
    val privateFolders = privacy.settings.value.rules.privateFolders
    var blockedByParent = false
    for (f in eligible) {
      val path = trawl.desktop.mcp.McpPrivacy.pathOf(f)
      if (!allow) {
        cur = trawl.desktop.mcp.McpFolderScope.addExcludedPath(cur, path, isDir = false)
      } else {
        val pol = trawl.desktop.mcp.McpFolderScope.resolvePolicy(cur, privateFolders)
        if (pol.isExcludedByFolder(path)) {
          blockedByParent = true
        } else {
          val unex = trawl.desktop.mcp.McpFolderScope.removeExcludedPath(cur, path)
          val after = trawl.desktop.mcp.McpFolderScope.resolvePolicy(unex, privateFolders)
          cur = if (after.isFileAllowed(path)) unex else trawl.desktop.mcp.McpFolderScope.addAllowedPath(unex, path)
        }
      }
    }
    save(cur)
    val msg = when {
      !allow -> t("mcp_toast_hidden")
      blockedByParent -> t("mcp_toast_parent_hidden")
      else -> t("mcp_toast_shared")
    }
    say(msg, good = !blockedByParent)
  }

  /** Installs the 1-word `trawl` CLI command symlink (`/opt/homebrew/bin/trawl` or `~/.local/bin/trawl`). */
  fun installMcpCliCommand(): Boolean {
    val res = trawl.desktop.mcp.McpCliInstaller.install(_mcp.value.executablePath)
    _mcp.update { it.copy(cliInstalled = res.ok || it.cliInstalled, cliLinkPath = res.linkPath ?: it.cliLinkPath) }
    if (res.ok && res.linkPath != null) {
      say(t("mcp_cli_installed_notice", res.linkPath), good = true)
    } else {
      say(t("mcp_cli_install_failed"), good = false)
    }
    return res.ok
  }

  /** Copies the owner-only loopback Bearer token (only from inside the collapsed Advanced Local HTTP disclosure). */
  fun copyMcpToken(): Boolean {
    val tok = _mcp.value.token
    if (tok.isBlank()) return false
    val ok = Clip.copyText(tok)
    say(if (ok) t("mcp_token_copied") else t("mcp_copy_failed"), good = ok)
    return ok
  }

  fun refreshMcpCliStatus() {
    val st = trawl.desktop.mcp.McpCliInstaller.status(_mcp.value.executablePath)
    _mcp.update { it.copy(cliInstalled = st.installed, cliLinkPath = st.linkPath) }
  }

  /** Rotates the 256-bit Bearer token (`0600` in `dataDir/mcp-token`) so any previous HTTP client credentials stop working immediately. */
  fun rotateMcpToken(): String? = synchronized(mcpLock) {
    if (!_settings.value.mcpEnabled) return null
    val fresh = mcpTokenStore.rotate()
    mcpToken = fresh
    _mcp.update { it.copy(token = fresh) }
    log("mcp: rotated local bearer token")
    say(t("mcp_token_rotated"), good = true)
    fresh
  }

  /** Copies the ready-to-paste stdio `mcpServers` JSON snippet for Claude Desktop / Cursor. */
  fun copyMcpConfig(): Boolean {
    val ok = Clip.copyText(trawl.desktop.mcp.McpConfig.stdioConfigJson(_mcp.value.executablePath))
    say(if (ok) t("mcp_config_copied") else t("mcp_copy_failed"), good = ok)
    return ok
  }

  /** Copies the 1-line Claude Code CLI command (`claude mcp add trawl -- ... --mcp`). */
  fun copyClaudeCodeCommand(): Boolean {
    val st = _mcp.value
    val ok = Clip.copyText(trawl.desktop.mcp.McpConfig.claudeCodeCliCommand(st.executablePath, st.cliInstalled))
    say(if (ok) t("mcp_command_copied") else t("mcp_copy_failed"), good = ok)
    return ok
  }

  /** Copies the 1-line Cloudflare-style onboarding prompt that teaches any AI agent to connect to Trawl MCP. */
  fun copyMcpAgentPrompt(): Boolean {
    val ok = Clip.copyText(trawl.desktop.mcp.McpConfig.AGENT_PROMPT)
    say(if (ok) t("mcp_prompt_copied") else t("mcp_copy_failed"), good = ok)
    return ok
  }

  private fun syncMcpServer(): Unit = synchronized(mcpLock) {
    val s = _settings.value
    val cliSt = trawl.desktop.mcp.McpCliInstaller.status()
    if (!s.mcpEnabled) {
      stopMcpServerLocked()
      _mcp.value = McpUi(
        enabled = false, httpRunning = false, port = s.mcpPort, token = "", error = null,
        cliInstalled = cliSt.installed, cliLinkPath = cliSt.linkPath,
      )
      return
    }
    val tok = mcpTokenStore.readOrCreate()
    mcpToken = tok
    val existing = mcpHttpServer
    if (existing != null && existing.isRunning) {
      _mcp.value = McpUi(
        enabled = true, httpRunning = true, port = existing.boundPort, token = tok, error = null,
        cliInstalled = cliSt.installed, cliLinkPath = cliSt.linkPath,
      )
      return
    }
    stopMcpServerLocked()
    val backend = trawl.desktop.mcp.LiveMcpBackend(service, searchApi, { _settings.value }, privacy)
    val handler = trawl.desktop.mcp.McpProtocolHandler(backend)
    val srv = trawl.desktop.mcp.McpHttpServer(
      port = s.mcpPort,
      tokenProvider = { mcpToken },
      handler = handler,
      log = log,
    )
    try {
      val bound = srv.start()
      mcpHttpServer = srv
      _mcp.value = McpUi(
        enabled = true, httpRunning = true, port = bound, token = tok, error = null,
        cliInstalled = cliSt.installed, cliLinkPath = cliSt.linkPath,
      )
    } catch (t: Throwable) {
      runCatching { srv.close() }
      log("mcp http could not start (${t.javaClass.simpleName})")
      _mcp.value = McpUi(
        enabled = true, httpRunning = false, port = s.mcpPort, token = tok, error = t.javaClass.simpleName,
        cliInstalled = cliSt.installed, cliLinkPath = cliSt.linkPath,
      )
    }
  }

  private fun stopMcpServerLocked() {
    runCatching { mcpHttpServer?.close() }
    mcpHttpServer = null
  }

  /** Cmd/Ctrl + Plus, Minus and 0: one step bigger or smaller (or back to Default), then a notice that says where it landed, since the keys are silent. */
  fun zoom(step: Int) {
    val now = _settings.value.textSize
    val next = when { step > 0 -> now.bigger(); step < 0 -> now.smaller(); else -> TextSize.DEFAULT }
    if (next != now) setTextSize(next)
    say(t("text_size_now", t("text_size_${next.id}")), good = true)
  }

  /** A language tag from [Languages], or null to follow the computer. Takes effect at once: the window is drawn again with the new words. */
  fun setLanguage(tag: String?) {
    save(_settings.value.copy(language = tag))
    applyLanguage(tag)
  }

  private fun applyLanguage(tag: String?) = Strings.use(if (tag == null) java.util.Locale.getDefault() else java.util.Locale.forLanguageTag(tag))

  private fun save(s: Settings) {
    _settings.value = s
    runCatching { settingsStore.save(s) }.onFailure { log("settings not saved: ${it.message}") }
  }

  private suspend fun keepFolderCounts() {
    combine(_settings, service.ui.map { it.generation }.distinctUntilChanged()) { s, _ -> s.folders }.collectLatest { folders ->
      delay(700)
      _folderCounts.value = withContext(Dispatchers.Default) { folders.associateWith { service.countUnder(File(it)) } }
    }
  }

  private suspend fun keepStorage() {
    combine(service.ui.map { it.generation }.distinctUntilChanged(), _screen, _model.map { it.installed }.distinctUntilChanged()) { _, s, _ -> s }.collectLatest { screen ->
      if (screen != Screen.SETTINGS) return@collectLatest
      delay(300)
      _storage.value = withContext(Dispatchers.IO) { readStorage() }
    }
  }

  private fun readStorage(): StorageUi {
    val by = service.ui.value.byKind
    fun size(f: File) = runCatching { f.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)
    fun fileLen(f: File) = if (f.isFile) f.length() else 0L
    val idxDir = File(dataDir, "index")
    val textDbBytes = listOf("", "-wal", "-shm").sumOf { fileLen(File(idxDir, com.craneai.findr.index.IndexStore.FILE_NAME + it)) }
    val sq8VectorBytes = fileLen(File(idxDir, IndexService.VECTORS_FILE)) + fileLen(File(idxDir, "vectors-quick.bin"))
    val fp16VectorBytes = fileLen(File(idxDir, com.craneai.findr.search.Fp16Sidecar.FILE_NAME))
    val measuredIndex = maxOf(service.indexBytes(), textDbBytes + sq8VectorBytes + fp16VectorBytes)
    val cacheBytes = size(File(dataDir, "engine-cache")) + size(File(dataDir, "thumbs"))
    return StorageUi(
      indexBytes = measuredIndex,
      modelBytes = modelSetup.bytesOnDisk(),
      cacheBytes = cacheBytes,
      textDbBytes = textDbBytes,
      sq8VectorBytes = sq8VectorBytes,
      fp16VectorBytes = fp16VectorBytes,
      photos = by[FileKind.IMAGE] ?: 0,
      screenshots = by[FileKind.SCREENSHOT] ?: 0,
      documents = (by[FileKind.DOCUMENT] ?: 0) + (by[FileKind.PDF] ?: 0),
      videos = by[FileKind.VIDEO] ?: 0,
      recordings = by[FileKind.AUDIO] ?: 0,
    )
  }

  // ---- report a problem ----------------------------------------------------------------------------------------

  /** The text behind "Copy diagnostics". See [Diagnostics]: counts, sizes, versions and error classes; no names, paths or contents. */
  fun diagnostics(): String = Diagnostics.report(facts())

  private fun facts(): Diagnostics.Facts {
    val s = _settings.value
    val ix = service.ui.value
    val by = ix.byKind
    return run {
      Diagnostics.Facts(
        os = System.getProperty("os.name") ?: "unknown", osVersion = System.getProperty("os.version") ?: "", arch = System.getProperty("os.arch") ?: "",
        cores = Runtime.getRuntime().availableProcessors(), ramMb = Platform.totalRamMb(), ocr = service.ocrName ?: ocrKind, vision = service.visionBackend,
        textThreads = service.textThreads, speed = s.learningSpeed.key, language = s.language ?: "system (${Strings.language})",
        folders = s.folders.size, skippedFolders = s.excludedFolders.size, photosOn = s.indexPhotos, screenshotsOn = s.indexScreenshots, documentsOn = s.indexDocuments,
        videosOn = s.indexVideos, audioOn = s.indexAudio, videos = by[FileKind.VIDEO] ?: 0, recordings = by[FileKind.AUDIO] ?: 0,
        decoder = ix.mediaDecoder, speechPack = ix.speechPack,
        photos = by[FileKind.IMAGE] ?: 0, screenshots = by[FileKind.SCREENSHOT] ?: 0, documents = (by[FileKind.DOCUMENT] ?: 0) + (by[FileKind.PDF] ?: 0),
        unreadable = ix.unreadable, indexBytes = service.indexBytes(), modelBytes = modelSetup.bytesOnDisk(), ratePerMin = ix.ratePerMin,
        models = modelSetup.installedLabel(), errors = appLog.recentErrors(),
      )
    }
  }

  /** Puts [diagnostics] on the clipboard. False where the computer has no clipboard to reach (a server with no screen). */
  fun copyDiagnostics(): Boolean {
    val ok = runCatching {
      val text = java.awt.datatransfer.StringSelection(diagnostics())
      java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(text, null)
    }.isSuccess
    say(if (ok) t("settings_report_copied") else t("settings_report_copy_failed"), good = ok)
    return ok
  }

  fun openLogFolder() {
    scope.launch(Dispatchers.IO) {
      appLog.dir.mkdirs()
      if (!Platform.open(appLog.dir)) say(t("settings_report_logs_failed"))
    }
  }

  /** Opens Trawl's local data directory (where the index lives) in Finder / Explorer / file manager. */
  fun openDataFolder() {
    scope.launch(Dispatchers.IO) {
      dataDir.mkdirs()
      if (!Platform.open(dataDir)) say(t("settings_report_logs_failed"))
    }
  }

  /** Manual zero-network update check: opens Trawl's website in the user's external browser (zero sockets inside Trawl, D43). */
  fun checkForUpdates() {
    scope.launch(Dispatchers.IO) {
      if (!Platform.openBrowser(AppInfo.UPDATES_URL)) say(t("settings_check_updates_failed", AppInfo.UPDATES_URL))
    }
  }

  // ---- files ---------------------------------------------------------------------------------------------------

  fun fileOf(f: IndexedFile): File = Paths.get(URI(f.uri)).toFile()

  fun open(f: IndexedFile) {
    previewPlayer.stop()
    scope.launch(Dispatchers.IO) { if (!Platform.open(fileOf(f))) say(t("open_failed", f.name)) }
  }

  fun showInFolder(f: IndexedFile) {
    scope.launch(Dispatchers.IO) { if (!Platform.showInFolder(fileOf(f))) say(t("show_failed", f.name)) }
  }

  /** Puts the file's full path on the clipboard. False where the computer has no clipboard to reach (a server with no screen). */
  fun copyPath(f: IndexedFile): Boolean {
    val ok = Clip.copyText(fileOf(f).path)
    say(if (ok) t("path_copied") else t("path_copy_failed"), good = ok)
    return ok
  }

  // ---- SEARCH PACKAGE (A): copy the files, share, show several ---------------------------------------------------
  // Every way to copy or share a result goes through [copyFiles] and [share], so one hook (the privacy package's "this one is sensitive,
  // really copy it?" question, audit B7) covers the menu, the button, Ctrl+C and the batch bar alike.

  /** Copies the files themselves to the clipboard (paste into a mail, a chat, a folder); their paths as text where the computer cannot, and the notice says which. */
  fun copyFiles(files: List<IndexedFile>) {
    val some = files.take(Clip.LIMIT)
    if (some.isEmpty()) return
    scope.launch(Dispatchers.IO) {
      val n = some.size
      when (Clip.copyFiles(some.map(::fileOf))) {
        CopyOutcome.FILES -> say(tn("copied_files", n, n.toString()), good = true)
        CopyOutcome.PATHS -> say(tn("copied_paths", n, n.toString()), good = true)
        CopyOutcome.FAILED -> say(t("path_copy_failed"))
      }
      if (files.size > Clip.LIMIT) say(t("select_copy_limit", Clip.LIMIT))
    }
  }

  /** Whether this computer has a share sheet to offer; the Share entries are not drawn where it is false. */
  val canShare: Boolean get() = Share.available

  fun share(files: List<IndexedFile>) {
    if (!Share.available || files.isEmpty()) return
    scope.launch(Dispatchers.IO) { if (!Share.share(files.map(::fileOf))) say(t("share_failed")) }
  }

  /** Shows the files in their folders: one window per folder (the first chosen file in it is selected), at most [SHOW_FOLDERS_MAX] so a big selection cannot open a wall of windows. */
  fun showInFolders(files: List<IndexedFile>) {
    val byFolder = files.map(::fileOf).groupBy { it.parentFile?.path.orEmpty() }
    scope.launch(Dispatchers.IO) {
      byFolder.values.take(SHOW_FOLDERS_MAX).forEach { group -> if (!Platform.showInFolder(group.first())) say(t("show_failed", group.first().name)) }
      if (byFolder.size > SHOW_FOLDERS_MAX) say(t("select_show_limit", SHOW_FOLDERS_MAX))
    }
  }

  fun say(message: String, good: Boolean = false) {
    _noticeGood.value = good
    _notice.value = message
    scope.launch { delay(6000); _notice.compareAndSet(message, null) }
  }

  fun dismissNotice() { _notice.value = null }

  val dataFolder: String get() = dataDir.absolutePath

  internal companion object {
    /**
     * Pure scroll-preservation guard: when a background indexing `generation` tick fires (`again == true`) while the user
     * is browsing Recent and has already scrolled down or loaded multiple pages, skip replacing `_results` with page 1 so
     * loaded pages and viewport scroll position are never wiped or jumped back to index 0.
     */
    internal fun shouldSkipBackgroundBrowseRefresh(
      again: Boolean,
      current: ResultsUi,
      loadedPages: Int,
      scrollIndex: Int,
      scrollOffset: Int,
    ): Boolean = again && current.browse && current.rows.isNotEmpty() && (loadedPages > 1 || scrollIndex > 0 || scrollOffset > 0)

    /** Skips disruptive background indexing/FSEvents refreshes on an already-loaded search when the user has selected/previewed or scrolled. */
    internal fun shouldSkipBackgroundQueryRefresh(
      again: Boolean,
      current: ResultsUi,
      selectedId: Long?,
      scrollIndex: Int,
      scrollOffset: Int,
    ): Boolean = again && !current.browse && current.query.isNotBlank() && current.rows.isNotEmpty() &&
      (selectedId != null || scrollIndex > 0 || scrollOffset > 0)

    /** How long a word being typed holds back the meaning answer; the words answer is on screen before it. */
    const val MEANING_DELAY_MS = 180L
    /** Background index generation refresh cadence while browsing Recent (no embedding) vs. while a search query is open. */
    const val GEN_BROWSE_REFRESH_MS = 900L
    const val GEN_QUERY_REFRESH_MS = 2_500L
    /** Wait this long after the last keystroke before letting a background indexing tick re-run an open query. */
    const val TYPING_QUIET_MS = 1_500L
    private val DEMO_MEANING_DELAY_MS: Long? = System.getenv("TRAWL_DEMO_MEANING_DELAY_MS")?.toLongOrNull()
    const val SHOW_FOLDERS_MAX = 6
  }

  override fun close() {
    passStop = true
    synchronized(mcpLock) { stopMcpServerLocked() }
    runCatching { previewPlayer.stop() }
    stopPrivacyWatch()
    scope.cancel()
    watcher.close()
    runCatching { frames.close() }
    service.close()
  }
}
