package com.craneai.findr.quick

import android.app.KeyguardManager
import android.app.StatusBarManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.video.VideoFrameDecoder
import com.craneai.findr.FindrApp
import com.craneai.findr.MainActivity
import com.craneai.findr.R
import com.craneai.findr.apps.AndroidAppCatalog
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.FindrLog.redact
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.PackCatalog
import com.craneai.findr.core.PackState
import com.craneai.findr.privacy.PrivacyPrefs
import com.craneai.findr.privacy.followSecureWindow
import com.craneai.findr.ui.app.UiPrefs
import com.craneai.findr.ui.common.FileActions
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.MediaThumbFetcher
import com.craneai.findr.ui.common.MediaThumbKeyer
import com.craneai.findr.ui.common.OpenResult
import com.craneai.findr.ui.common.PreviewBlur
import com.craneai.findr.ui.common.appString
import com.craneai.findr.ui.common.blurHintOnce
import com.craneai.findr.ui.language.AppLocale
import com.craneai.findr.ui.privacy.LocalPrivacy
import com.craneai.findr.ui.privacy.SensitiveLeaveDialog
import com.craneai.findr.ui.theme.FindrTheme
import kotlinx.coroutines.launch

/**
 * Quick search: a translucent Concept 2B floating panel over whatever app is in front, opened from the
 * Quick Settings tile, the launcher shortcut, or the 4x1/4x2 home-screen widget.
 *
 * Disables Android's launcher widget-to-activity zoom morph, applies synchronous frame-1 `FLAG_SECURE`
 * when privacy requires it, and mounts a single stable `QuickSearchPanel` synchronously on frame 1 so
 * typing and animations survive cold-start engine warmup with zero flicker.
 */
class QuickSearchActivity : FragmentActivity() {   // FragmentActivity: the phone's unlock prompt (BiometricPrompt) needs one
  private val engine get() = (application as FindrApp).engine
  private val viewModel: QuickSearchViewModel by viewModels {
    QuickSearchViewModel.factory(engine, initialFilter, initialBlocked = deviceLocked || lockEnabledSync)
  }
  private val prefs by lazy { QuickPrefs(this) }
  private val created = SystemClock.uptimeMillis()

  /** Bumped when the panel is opened again while it is already open, so the box is cleared and focused afresh. */
  private var reopen by mutableIntStateOf(0)
  private var offerShown by mutableStateOf(false)
  private var cameFromTile = false
  private val privacy get() = (application as FindrApp).privacy

  /** The phone is locked (a held phone): the panel shows nothing. Read again each time the panel comes to the front. */
  private var deviceLocked by mutableStateOf(true)
  private var lockEnabledSync = false

  /** True once `FindrApp.awaitEngine()` completes; Compose mounts a single panel immediately on frame 1 before this flips. */
  private var engineReady by mutableStateOf(false)

  /** Initial Concept 2B filter requested by the home widget tap target (`EXTRA_INITIAL_FILTER`). */
  private var initialFilter by mutableStateOf(KindFilter.ALL)

  /** Pending filter tapped on frame 1 while the engine is still warming up. */
  private var warmFilter by mutableStateOf(KindFilter.ALL)

  /** A sensitive file the person asked to Share or Copy, waiting for the plain confirmation. Second is true for Copy. */
  private var leaving by mutableStateOf<Pair<IndexedFile, Boolean>?>(null)
  private var tapUptime = 0L

  // Android 12 and older: the app's own language choice (ui/language/AppLocale). From 13 the system applies it.
  override fun attachBaseContext(base: Context) = super.attachBaseContext(AppLocale.wrap(base))

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    disableTransition(open = true)
    readIntent(intent)
    refreshDeviceLocked()
    // Apply FLAG_SECURE before frame 1 whenever hide-in-recents or app lock is enabled (no cold-start window gap).
    val syncPrivacy = runCatching { PrivacyPrefs(this) }.getOrNull()
    lockEnabledSync = syncPrivacy?.lockEnabled?.value ?: false
    if (syncPrivacy?.hideInRecents?.value == true || lockEnabledSync) {
      window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    enableEdgeToEdge()
    installImageLoader()
    logStartup()
    val app = application as FindrApp
    if (app.isReady) {
      followSecureWindow(privacy.secureWindow)
      engineReady = true
    } else {
      lifecycleScope.launch {
        app.awaitEngine()
        if (!isFinishing) {
          followSecureWindow(privacy.secureWindow)
          engineReady = true
        }
      }
    }
    // Mount Compose synchronously on frame 1 so One UI / Pixel Launcher never show a blank stretch frame.
    showContent()
  }

  override fun finish() {
    super.finish()
    disableTransition(open = false)
  }

  private fun disableTransition(open: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      overrideActivityTransition(
        if (open) OVERRIDE_TRANSITION_OPEN else OVERRIDE_TRANSITION_CLOSE,
        0,
        0,
      )
    } else {
      @Suppress("DEPRECATION")
      overridePendingTransition(0, 0)
    }
  }

  private fun showContent() {
    val ui = UiPrefs(this)
    setContent {
      FindrTheme(mode = ui.themeMode.value, palette = ui.palette.value) {
        val text = rememberTextFieldState()
        val ready = engineReady

        val state: QuickUiState
        val mode: QuickMode
        val blur: PreviewBlur
        val activePrivacy = if (ready) privacy else null

        if (ready) {
          val liveState by viewModel.state.collectAsStateWithLifecycle()
          val appLocked by privacy.locked.collectAsStateWithLifecycle()
          state = liveState
          mode = quickMode(deviceLocked, appLocked)
          blur = remember {
            PreviewBlur(
              // Blur needs the "Blur private-looking previews" add-on: without its pack nothing carries a score, so nothing is blurred.
              enabled = prefs.blurPrivate && engine.settings.value.privateScoring &&
                engine.packs.states.value[PackCatalog.PRIVACY] is PackState.Installed,
              // Showing a blurred picture needs the phone unlocked: the panel can be opened from a lock screen.
              allowReveal = { !(getSystemService(KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked },
              onFirstBlur = blurHintOnce(this@QuickSearchActivity),
              onDenied = { Toast.makeText(this@QuickSearchActivity, R.string.quick_unlock_to_show, Toast.LENGTH_SHORT).show() },
              // A picture not scored yet is blurred until it is, and scored first while it is on screen (blur until scored).
              check = engine.privacyCheck,
            )
          }
          // Hand over any filter or text the person interacted with during frame-1 warmup.
          LaunchedEffect(Unit) {
            viewModel.setBlocked(mode != QuickMode.SEARCH)
            viewModel.setFilter(warmFilter)
            val typed = text.text.toString()
            if (typed.isNotEmpty()) viewModel.setQuery(typed)
          }
          // Locked: stop searching and drop what was on screen, before anything can be drawn.
          LaunchedEffect(mode) { viewModel.setBlocked(mode != QuickMode.SEARCH) }
          // No screenshots and a blank card in recents while a sensitive result is on screen, or when the person asked for it: told as
          // this composition is applied, before its frame is drawn (the window follows it, see followSecureWindow; UI audit P10).
          val showing = mode == QuickMode.SEARCH && state.showsSensitive
          SideEffect { privacy.setSensitiveOnScreen("quick", showing) }
          DisposableEffect(Unit) { onDispose { privacy.setSensitiveOnScreen("quick", false) } }
          // With the lock on, ask for the unlock by itself each time the panel comes to the front.
          val owner = LocalLifecycleOwner.current
          val promptTitle = appString(R.string.lock_prompt_title)
          val promptSubtitle = stringResource(R.string.lock_prompt_subtitle)
          LaunchedEffect(mode, owner) {
            if (mode != QuickMode.APP_LOCKED) return@LaunchedEffect
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
              if (privacy.shouldAutoPrompt()) privacy.requestUnlock(this@QuickSearchActivity, promptTitle, promptSubtitle)
            }
          }
        } else {
          state = QuickUiState(filter = warmFilter)
          mode = quickMode(deviceLocked = deviceLocked, appLocked = lockEnabledSync)
          blur = remember { PreviewBlur(enabled = false) }
        }

        val promptTitle = appString(R.string.lock_prompt_title)
        val promptSubtitle = stringResource(R.string.lock_prompt_subtitle)
        // Single stable QuickSearchPanel node across !ready -> ready so entrance animation & IME focus never flicker.
        CompositionLocalProvider(LocalPrivacy provides activePrivacy, LocalPreviewBlur provides blur) {
          QuickSearchPanel(
            state = state,
            mode = mode,
            text = text,
            reopen = reopen,
            offerTile = if (ready) offerShown else false,
            onQuery = { if (ready) viewModel.setQuery(it) },
            onFilter = {
              warmFilter = it
              if (ready) viewModel.setFilter(it)
            },
            onFocused = { if (ready) viewModel.prewarm() },
            onTyping = { if (ready) viewModel.setInteracting(it) },
            onHitsDrawn = { if (ready) viewModel.hitsDrawn() },
            onResultsShown = { if (ready) maybeOffer(it) },
            onClose = ::finish,
            // A sensitive item leaves the phone (Share) or goes on the clipboard (Copy) only after a plain confirmation.
            onShare = { if (it.sensitive) leaving = it to false else act(it, QuickActions.share(this, it), closeAfter = true) },
            onCopy = { if (it.sensitive) leaving = it to true else act(it, QuickActions.copy(this, it), closeAfter = true) },
            onOpen = { act(it, QuickActions.open(this, it), closeAfter = true) },
            onShowFolder = { actionFor(it, FileActions.showInFolder(this, it)) },
            onMarkSensitive = { file, on ->
              if (ready) {
                viewModel.markSensitive(file, on)
                Toast.makeText(this, if (on) R.string.snack_marked_sensitive else R.string.snack_unmarked_sensitive, Toast.LENGTH_SHORT).show()
              }
            },
            onUnlock = { if (ready) privacy.requestUnlock(this, promptTitle, promptSubtitle) },
            onOpenFindr = { openFullApp(text.text.toString(), state.filter) },
            onAddTile = ::requestTile,
            onDeclineTile = { prefs.tileOffer = TileOfferState.DECLINED; offerShown = false },
            onOpenApp = { app ->
              if (AndroidAppCatalog.launch(this, app)) {
                finish()
              } else {
                Toast.makeText(this, getString(R.string.app_open_failed, app.name), Toast.LENGTH_SHORT).show()
              }
            },
          )
          leaving?.let { (file, copy) ->
            SensitiveLeaveDialog(
              copy = copy,
              onConfirm = {
                leaving = null
                act(file, if (copy) QuickActions.copy(this@QuickSearchActivity, file) else QuickActions.share(this@QuickSearchActivity, file), closeAfter = true)
              },
              onDismiss = { leaving = null },
            )
          }
        }
      }
    }
  }

  private fun openFullApp(query: String, filter: KindFilter) {
    // A launcher intent (as the icon sends): Android then treats Trawl as the root of its task and Back sends it to the background
    // instead of ending it. Without the action and category the task's root was not a "launcher activity" and Back finished it.
    startActivity(
      Intent(this, MainActivity::class.java)
        .setAction(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .putExtra(MainActivity.EXTRA_HANDOFF_QUERY, query.trim())
        .putExtra(MainActivity.EXTRA_HANDOFF_FILTER, filter.name),
    )
    finish()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    readIntent(intent)
    if (engineReady) viewModel.resetForReopen(initialFilter)
    reopen++
  }

  override fun onStart() {
    super.onStart()
    refreshDeviceLocked()
  }

  override fun onResume() {
    super.onResume()
    refreshDeviceLocked()
  }

  private fun refreshDeviceLocked() {
    deviceLocked = getSystemService(KeyguardManager::class.java).isDeviceLocked
  }

  override fun onStop() {
    super.onStop()
    if (engineReady) viewModel.setInteracting(false)
    leaving = null
    // A panel that lost the screen (Home, a call, the chooser) is finished: the next tap should open a fresh one.
    // The phone's own unlock prompt is the one exception: it must be able to answer.
    if (!isChangingConfigurations && (!engineReady || !privacy.authInFlight())) finish()
  }

  private fun readIntent(i: Intent) {
    cameFromTile = i.getStringExtra(EXTRA_SOURCE) == SOURCE_TILE
    tapUptime = i.getLongExtra(EXTRA_TAP_UPTIME, 0L)
    val parsed = parseInitialFilter(i)
    initialFilter = parsed
    warmFilter = parsed
    // Someone who got here through the tile already has it; never offer it to them.
    if (cameFromTile && prefs.tileOffer == TileOfferState.NEW) prefs.tileOffer = TileOfferState.ADDED
  }

  private fun actionFor(file: IndexedFile, result: OpenResult) = act(
    file,
    when (result) { OpenResult.OPENED, OpenResult.COPIED -> ActionResult.DONE; OpenResult.NO_APP -> ActionResult.NO_APP; OpenResult.SAMPLE -> ActionResult.FAILED },
    closeAfter = true,
  )

  private fun act(file: IndexedFile, result: ActionResult, closeAfter: Boolean) {
    when (result) {
      ActionResult.DONE -> Unit
      ActionResult.NO_APP -> Toast.makeText(this, R.string.quick_no_app, Toast.LENGTH_SHORT).show()
      ActionResult.FAILED -> Toast.makeText(this, R.string.quick_copy_failed, Toast.LENGTH_SHORT).show()
    }
    Log.i(TAG, "action file=${redact(file.name)} result=$result")
    if (result == ActionResult.DONE && closeAfter) finish()
  }

  /** Called after a search finished: the first one that found something is when the tile is offered, once. */
  private fun maybeOffer(hits: Int) {
    if (offerShown || !TileOffer.shouldOffer(prefs.tileOffer, Build.VERSION.SDK_INT, hits, cameFromTile)) return
    prefs.tileOffer = TileOfferState.OFFERED // asked once, whatever the answer
    offerShown = true
  }

  private fun requestTile() {
    offerShown = false
    if (Build.VERSION.SDK_INT < TileOffer.MIN_SDK) return
    val bar = getSystemService(StatusBarManager::class.java)
    bar.requestAddTileService(
      android.content.ComponentName(this, QuickSettingsTile::class.java),
      getString(R.string.quick_name),
      android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_quick_search),
      mainExecutor,
    ) { result ->
      val added = result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
        result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
      prefs.tileOffer = if (added) TileOfferState.ADDED else TileOfferState.DECLINED
      Log.i(TAG, "requestAddTileService result=$result")
    }
  }

  /** Same loader as the main screen: thumbnails of videos come from a frame of the file itself. No network. */
  private fun installImageLoader() {
    SingletonImageLoader.setSafe { context ->
      ImageLoader.Builder(context).components {
        add(MediaThumbKeyer())
        add(MediaThumbFetcher.Factory())
        add(VideoFrameDecoder.Factory())
      }.build()
    }
  }

  /** Logcat lines the timing runs read: how old the process is (cold or warm), first frame, keyboard up. Tag QuickPerf. */
  private fun logStartup() {
    val processAge = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
    Log.i(PERF, "panel_create process_age_ms=$processAge source=${if (cameFromTile) SOURCE_TILE else "other"} filter=$initialFilter")
    val decor = window.decorView
    decor.viewTreeObserver.registerFrameCommitCallback {
      val now = SystemClock.uptimeMillis()
      val sinceTap = if (tapUptime > 0) " tap_to_first_frame_ms=${now - tapUptime}" else ""
      Log.i(PERF, "panel_first_frame create_to_frame_ms=${now - created}$sinceTap")
    }
    var imeLogged = false
    ViewCompat.setOnApplyWindowInsetsListener(decor) { v, insets ->
      if (!imeLogged && insets.isVisible(WindowInsetsCompat.Type.ime())) {
        imeLogged = true
        val now = SystemClock.uptimeMillis()
        val sinceTap = if (tapUptime > 0) " tap_to_keyboard_ms=${now - tapUptime}" else ""
        Log.i(PERF, "panel_keyboard create_to_keyboard_ms=${now - created}$sinceTap")
      }
      ViewCompat.onApplyWindowInsets(v, insets)
    }
  }

  companion object {
    const val EXTRA_SOURCE = "source"
    const val EXTRA_TAP_UPTIME = "tap_uptime_ms"
    const val EXTRA_INITIAL_FILTER = "initial_filter"
    const val SOURCE_TILE = "tile"
    const val SOURCE_WIDGET = "widget"
    const val SOURCE_SHORTCUT = "shortcut"
    private const val TAG = "QuickSearch"
    private const val PERF = "QuickPerf"

    /** Parses [EXTRA_INITIAL_FILTER] safely, defaulting to [KindFilter.ALL] for missing/unknown values. */
    fun parseInitialFilter(intent: Intent?): KindFilter {
      val raw = intent?.getStringExtra(EXTRA_INITIAL_FILTER)?.trim()?.uppercase() ?: return KindFilter.ALL
      return KindFilter.entries.firstOrNull { it.name == raw } ?: KindFilter.ALL
    }

    /** The one way in for tile and widget: a new task of our own, one panel at a time. */
    fun intent(
      context: Context,
      source: String,
      initialFilter: KindFilter = KindFilter.ALL,
    ): Intent =
      Intent(context, QuickSearchActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(EXTRA_SOURCE, source)
        .putExtra(EXTRA_INITIAL_FILTER, initialFilter.name)
  }
}
