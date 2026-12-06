package trawl.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skia.Bitmap as SkiaBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

/** Live frame stream state published by [VideoStreamPlayer]. */
sealed interface VideoFrameState {
  data object Idle : VideoFrameState

  /** Decoder does not implement continuous [MediaDecoder.videoStream]; UI falls back to still frames. */
  data class Unsupported(val filePath: String) : VideoFrameState

  /** A live decoded frame ready to paint. [seq] increments monotonically so Compose redraws the double-buffered slot. */
  class Frame(
    val filePath: String,
    val image: ImageBitmap,
    val ptsMs: Long,
    val seq: Long,
  ) : VideoFrameState
}

/** Pure A/V sync decision for one incoming video frame, unit-tested deterministically. */
internal enum class SyncAction { DISPLAY_NOW, WAIT, DROP_LATE }

/**
 * Pure A/V synchronization rules locking video presentation timestamps (PTS) to a live hardware audio clock
 * (with bounded consecutive-drop protection so slow CPUs never visually freeze).
 */
internal object VideoSyncPolicy {
  const val EARLY_WAIT_THRESHOLD_MS = 6L
  const val LATE_DROP_THRESHOLD_MS = -45L
  const val MAX_CONSECUTIVE_DROPS = 3
  const val MAX_SLEEP_SLICE_MS = 20L
  const val MAX_LEAD_CLAMP_MS = 2_000L

  fun decide(ptsMs: Long, clockMs: Long, shownCount: Int, consecutiveDrops: Int): SyncAction {
    val leadMs = ptsMs - clockMs
    return when {
      leadMs > EARLY_WAIT_THRESHOLD_MS -> SyncAction.WAIT
      leadMs < LATE_DROP_THRESHOLD_MS && shownCount > 0 && consecutiveDrops < MAX_CONSECUTIVE_DROPS -> SyncAction.DROP_LATE
      else -> SyncAction.DISPLAY_NOW
    }
  }

  /** How long to sleep on one interruptible wait slice while waiting for [clockMs] to catch up to [ptsMs]. */
  fun sleepSliceMs(ptsMs: Long, clockMs: Long): Long {
    val leadMs = (ptsMs - clockMs).coerceAtMost(MAX_LEAD_CLAMP_MS)
    return (leadMs - 2L).coerceIn(1L, MAX_SLEEP_SLICE_MS)
  }
}

/**
 * Streams continuous hardware-decoded BGRA_8888 frames into a double-buffered Skia [SkiaBitmap] pair
 * (zero per-frame heap allocation after stream header) synchronized to [PreviewPlayer.livePositionMs].
 *
 * Each stream owns a dedicated [MediaDecoder] instance (zero contention with [FrameThumbs] thumbnail queues),
 * closes cleanly on [stop] in `< 5 ms` without blocking the UI thread, and never closes a Skia bitmap while
 * Compose's render thread may still be drawing it.
 */
class VideoStreamPlayer(
  private val decoder: () -> MediaDecoder?,
  private val maxSideDefault: Int = DEFAULT_MAX_SIDE,
  private val maxFpsDefault: Int = DEFAULT_MAX_FPS,
  private val sleepFn: (Long) -> Unit = Thread::sleep,
  private val nanoClock: () -> Long = System::nanoTime,
  private val frameFactory: ((VideoStreamSpec) -> DoubleBufferedSurface)? = null,
) {
  /** Double-buffered pixel upload surface: tests can inject a headless fake without touching native Skia. */
  interface DoubleBufferedSurface {
    fun uploadNext(bgra: ByteArray, length: Int): ImageBitmap
  }

  private class SkiaDoubleBuffer(spec: VideoStreamSpec) : DoubleBufferedSurface {
    init {
      org.jetbrains.skiko.Library.load()
    }
    private val info = ImageInfo(spec.width, spec.height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
    private val rowBytes = spec.width * 4
    private val nativeBitmaps = Array(2) {
      SkiaBitmap().apply { allocPixels(info) }
    }
    private val composeBitmaps = Array(2) { i -> nativeBitmaps[i].asComposeImageBitmap() }
    private var slot = 0

    override fun uploadNext(bgra: ByteArray, length: Int): ImageBitmap {
      slot = 1 - slot
      nativeBitmaps[slot].installPixels(info, bgra, rowBytes)
      return composeBitmaps[slot]
    }
  }

  private val _state = MutableStateFlow<VideoFrameState>(VideoFrameState.Idle)
  val state: StateFlow<VideoFrameState> = _state.asStateFlow()

  /** Cumulative telemetry for benchmarks and diagnostics. */
  @Volatile var lastDisplayedFrames: Int = 0
    private set
  @Volatile var lastDroppedFrames: Int = 0
    private set

  @Volatile private var run: Run? = null
  private var seqCounter = 0L

  private class Run(val file: File) {
    @Volatile var stopped = false
    @Volatile var dec: MediaDecoder? = null
    @Volatile var thread: Thread? = null
  }

  private class Stopped : RuntimeException(null, null, false, false)

  /** Starts streaming [file] from [fromMs] for at most [spanMs], paced by [clockMs] (returning `< 0` until audio begins). */
  @Synchronized fun start(
    file: File,
    fromMs: Long,
    spanMs: Long = PreviewPlayer.DEFAULT_SPAN_MS,
    maxSide: Int = maxSideDefault,
    maxFps: Int = maxFpsDefault,
    clockMs: () -> Long,
  ) {
    stop()
    val r = Run(file)
    run = r
    lastDisplayedFrames = 0
    lastDroppedFrames = 0
    val clampedFrom = fromMs.coerceAtLeast(0L)
    val t = Thread({ streamLoop(r, clampedFrom, spanMs.coerceAtLeast(1_000L), maxSide, maxFps, clockMs) }, "trawl-video-stream").apply {
      isDaemon = true
    }
    r.thread = t
    t.start()
  }

  /** Stops any active video stream immediately without blocking the UI thread and releases its dedicated helper process. */
  fun stop() {
    val detached = synchronized(this) {
      val r = run
      run = null
      if (r != null) r.stopped = true
      _state.value = VideoFrameState.Idle
      r
    }
    if (detached != null) {
      detached.thread?.interrupt()
      stopPool.execute {
        runCatching { detached.dec?.close() }
      }
    }
  }

  private fun streamLoop(
    r: Run,
    fromMs: Long,
    spanMs: Long,
    maxSide: Int,
    maxFps: Int,
    clockMs: () -> Long,
  ) {
    val path = r.file.absolutePath
    try {
      if (r.stopped) return
      val d = decoder()
      val keepDec = synchronized(this) {
        if (r.stopped) false else { r.dec = d; true }
      }
      if (!keepDec) { runCatching { d?.close() }; return }
      if (d == null) {
        synchronized(this) { if (run === r && !r.stopped) _state.value = VideoFrameState.Unsupported(path) }
        return
      }

      var surface: DoubleBufferedSurface? = null
      var shownCount = 0
      var droppedCount = 0
      var consecutiveDrops = 0
      var ptsOffsetMs: Long? = null
      var fallbackWallOriginNanos = 0L

      val supported = d.videoStream(
        file = r.file,
        startMs = fromMs,
        spanMs = spanMs,
        maxSide = maxSide,
        maxFps = maxFps,
        onHeader = { spec ->
          if (r.stopped || Thread.currentThread().isInterrupted) throw Stopped()
          surface = frameFactory?.invoke(spec) ?: SkiaDoubleBuffer(spec)
        },
        onFrame = { rawPtsMs, bgra, len ->
          if (r.stopped || Thread.currentThread().isInterrupted) throw Stopped()
          val surf = surface ?: return@videoStream
          // Anchor container PTS offset on frame 0 so clips with non-zero edit-list start PTS stay locked to fromMs.
          val offset = ptsOffsetMs ?: run {
            val delta = rawPtsMs - fromMs
            val anchor = if (kotlin.math.abs(delta) > 500L) delta else 0L
            ptsOffsetMs = anchor
            anchor
          }
          val ptsMs = rawPtsMs - offset

          // Display frame 0 immediately (zero initial black gap while audio opens), then pace all subsequent frames.
          if (shownCount > 0) {
            var clock = clockMs()
            if (clock < 0L) {
              if (fallbackWallOriginNanos == 0L) fallbackWallOriginNanos = nanoClock()
              clock = fromMs + ((nanoClock() - fallbackWallOriginNanos) / 1_000_000L).coerceAtLeast(0L)
            } else {
              fallbackWallOriginNanos = 0L
            }

            while (!r.stopped && !Thread.currentThread().isInterrupted) {
              val action = VideoSyncPolicy.decide(ptsMs, clock, shownCount, consecutiveDrops)
              when (action) {
                SyncAction.DROP_LATE -> {
                  droppedCount++
                  consecutiveDrops++
                  lastDroppedFrames = droppedCount
                  return@videoStream
                }
                SyncAction.DISPLAY_NOW -> break
                SyncAction.WAIT -> {
                  val sleepMs = VideoSyncPolicy.sleepSliceMs(ptsMs, clock)
                  try {
                    sleepFn(sleepMs)
                  } catch (_: InterruptedException) {
                    throw Stopped()
                  }
                  if (r.stopped || Thread.currentThread().isInterrupted) throw Stopped()
                  val live = clockMs()
                  clock = if (live >= 0L) {
                    fallbackWallOriginNanos = 0L
                    live
                  } else {
                    if (fallbackWallOriginNanos == 0L) fallbackWallOriginNanos = nanoClock()
                    fromMs + ((nanoClock() - fallbackWallOriginNanos) / 1_000_000L).coerceAtLeast(0L)
                  }
                }
              }
            }
          }

          if (r.stopped || Thread.currentThread().isInterrupted) throw Stopped()
          val bmp = surf.uploadNext(bgra, len)
          shownCount++
          consecutiveDrops = 0
          lastDisplayedFrames = shownCount
          val nextSeq = synchronized(this) { ++seqCounter }
          synchronized(this) {
            if (run === r && !r.stopped) {
              _state.value = VideoFrameState.Frame(path, bmp, ptsMs, nextSeq)
            }
          }
        },
      )

      if (!supported && !r.stopped) {
        synchronized(this) { if (run === r && !r.stopped) _state.value = VideoFrameState.Unsupported(path) }
      }
    } catch (_: Stopped) {
    } catch (_: Throwable) {
      if (!r.stopped) {
        synchronized(this) {
          if (run === r && !r.stopped && _state.value !is VideoFrameState.Frame) {
            _state.value = VideoFrameState.Unsupported(path)
          }
        }
      }
    } finally {
      runCatching { r.dec?.close() }
      synchronized(this) {
        if (run === r) run = null
      }
    }
  }

  companion object {
    const val DEFAULT_MAX_SIDE = 854
    const val DEFAULT_MAX_FPS = 30

    private val stopPool = Executors.newFixedThreadPool(2) { r ->
      Thread(r, "trawl-video-stream-stop").apply { isDaemon = true }
    }
  }
}
