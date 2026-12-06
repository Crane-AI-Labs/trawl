package trawl.desktop

import java.io.File
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the preview's play button is doing. */
sealed interface PlayState {
  data object Idle : PlayState

  /** The decoder is opening the file and the first sound has not arrived. */
  data object Loading : PlayState

  /** Sound is coming out of the speakers. [fromMs] is where in the file it started; [elapsedMs] how much has played. */
  data class Playing(val fromMs: Long, val elapsedMs: Long) : PlayState

  /** The span finished or the person stopped it: back to a play button. */
  data object Done : PlayState

  /** This computer could not play it (no decoder, no sound output, a file that will not open). Said once, quietly. */
  data object Failed : PlayState
}

/** Where decoded sound goes. The real one is Java Sound; tests give a fake. */
interface PcmOut {
  fun write(bytes: ByteArray, length: Int)

  /** Milliseconds of sound that have actually played. */
  fun playedMs(): Long
  fun finish()
  fun close()
}

/**
 * 16-bit little-endian signed PCM played through the system's default output.
 * Supports both 44.1 kHz stereo ([AudioSpec.PLAYBACK_44K_STEREO]) for crisp preview playback and
 * 16 kHz mono ([AudioSpec.ASR_16K_MONO]) fallback.
 */
class JavaSoundOut private constructor(private val line: SourceDataLine) : PcmOut {
  override fun write(bytes: ByteArray, length: Int) { line.write(bytes, 0, length) }
  override fun playedMs(): Long = line.microsecondPosition / 1000
  override fun finish() { line.drain() }
  override fun close() {
    // Stop + flush BEFORE close so CoreAudio/WASAPI discards buffered PCM immediately and unblocks any in-flight write()/drain().
    runCatching { line.stop() }
    runCatching { line.flush() }
    runCatching { line.close() }
  }

  companion object {
    val FORMAT = formatFor(AudioSpec.ASR_16K_MONO)
    val STEREO_FORMAT = formatFor(AudioSpec.PLAYBACK_44K_STEREO)

    fun formatFor(spec: AudioSpec): AudioFormat =
      AudioFormat(spec.sampleRate.toFloat(), 16, spec.channels, true, false)

    /** Null when this computer has no output for that format (a server with no sound card, a machine whose output is busy). */
    fun open(spec: AudioSpec = AudioSpec.ASR_16K_MONO): PcmOut? = runCatching {
      val fmt = formatFor(spec)
      val l = AudioSystem.getSourceDataLine(fmt)
      // ~125 ms hardware buffer aligned to audio frame size: smooth audio with instant (< 5 ms) stop and sub-ms clock accuracy.
      val frameBytes = spec.frameSizeBytes
      val rawBuf = (spec.sampleRate * frameBytes) / 8
      val bufBytes = (rawBuf - (rawBuf % frameBytes)).coerceAtLeast(frameBytes * 64)
      l.open(fmt, bufBytes)
      l.start()
      JavaSoundOut(l)
    }.getOrNull()

    fun open(): PcmOut? = open(AudioSpec.ASR_16K_MONO)
  }
}

/** Identifies one active playback session so video streaming restarts cleanly on every seek/replay. */
data class PlaySession(val id: Long, val file: File, val fromMs: Long, val spanMs: Long)

/**
 * Plays a stretch of an audio or video file from a moment, for the preview: "play from 1:23".
 * Uses 44.1 kHz stereo playback audio when supported (falling back cleanly to 16 kHz mono) and exposes a lock-free
 * hardware audio clock ([livePositionMs]) so [VideoStreamPlayer] locks video frames to audio with <= 16 ms A/V drift.
 *
 * One clip at a time: starting another, or [stop], ends the first. Each clip uses its own decoder process, closed when it ends, so
 * stopping can never leave a helper behind. Nothing is cached or written.
 */
class PreviewPlayer(
  private val decoder: () -> MediaDecoder?,
  private val output: () -> PcmOut? = { JavaSoundOut.open(AudioSpec.ASR_16K_MONO) },
  private val spanMs: Long = DEFAULT_SPAN_MS,
  private val stereoOutput: (() -> PcmOut?)? = null,
  private val onStop: () -> Unit = {},
) {
  private val _state = MutableStateFlow<PlayState>(PlayState.Idle)
  val state: StateFlow<PlayState> = _state.asStateFlow()
  private val _activeFile = MutableStateFlow<File?>(null)
  /** The file whose playback [state] belongs to (null when Idle/stopped), preventing stale state bleed across rapid switches. */
  val activeFile: StateFlow<File?> = _activeFile.asStateFlow()
  private val _session = MutableStateFlow<PlaySession?>(null)
  /** Active playback session (unique [PlaySession.id] per play/seek), null when Idle/Done/Failed. */
  val session: StateFlow<PlaySession?> = _session.asStateFlow()

  private var nextSessionId = 0L
  @Volatile private var run: Run? = null

  private class Run(val id: Long, val file: File, val fromMs: Long) {
    @Volatile var stopped = false
    @Volatile var started = false
    @Volatile var silentStartNanos = 0L
    @Volatile var dec: MediaDecoder? = null
    @Volatile var out: PcmOut? = null
    @Volatile var thread: Thread? = null
  }

  private class Stopped : RuntimeException(null, null, false, false)

  /**
   * Lock-free live playback clock in milliseconds for [file], reading directly from the active audio hardware line
   * ([PcmOut.playedMs]) or silent-video wall clock. Returns `-1L` if [file] is not actively playing yet.
   */
  fun livePositionMs(file: File): Long {
    val r = run ?: return -1L
    if (r.stopped || r.file.absolutePath != file.absolutePath) return -1L
    val o = r.out
    if (o != null && r.started) return r.fromMs + o.playedMs().coerceAtLeast(0L)
    val wall = r.silentStartNanos
    if (wall > 0L) return r.fromMs + ((System.nanoTime() - wall) / 1_000_000L).coerceAtLeast(0L)
    return -1L
  }

  /** Starts [file] at [fromMs]. Returns at once; [state] reports progress. */
  fun play(file: File, fromMs: Long) = play(file, fromMs, allowSilentVideo = false, durationMs = 0L)

  /** Starts [file] at [fromMs]. When [allowSilentVideo] is true, mute videos keep ticking smoothly on a wall clock. */
  @Synchronized fun play(file: File, fromMs: Long, allowSilentVideo: Boolean, durationMs: Long = 0L) {
    stop()
    val clampedFrom = fromMs.coerceAtLeast(0L)
    val id = ++nextSessionId
    val r = Run(id, file, clampedFrom)
    run = r
    _activeFile.value = file
    _session.value = PlaySession(id, file, clampedFrom, spanMs)
    _state.value = PlayState.Loading
    val t = Thread({ clip(r, clampedFrom, allowSilentVideo, durationMs) }, "trawl-preview-play").apply { isDaemon = true }
    r.thread = t
    t.start()
  }

  /** Ends whatever is playing and resets [state] (including Done/Failed) back to [PlayState.Idle] without blocking the UI thread. */
  fun stop() {
    val detached = synchronized(this) {
      val r = run
      run = null
      if (r != null) r.stopped = true
      _activeFile.value = null
      _session.value = null
      _state.value = PlayState.Idle
      r
    }
    runCatching { onStop() }
    if (detached != null) {
      detached.thread?.interrupt()
      stopPool.execute {
        runCatching { detached.out?.close() }
        runCatching { detached.dec?.close() }
      }
    }
  }

  private fun clip(r: Run, fromMs: Long, allowSilentVideo: Boolean, durationMs: Long) {
    var failed = false
    try {
      if (r.stopped) return
      val d = decoder()
      val keepDec = synchronized(this) {
        if (r.stopped) false else { r.dec = d; true }
      }
      if (!keepDec) { runCatching { d?.close() }; return }
      if (d == null) { failed = true; return }
      if (r.stopped) return

      var first = true
      var lastEmitNanos = 0L
      var activeOut: PcmOut? = null

      fun attachOutput(o: PcmOut?): PcmOut? {
        val keepOut = synchronized(this) {
          if (r.stopped) false else { r.out = o; true }
        }
        if (!keepOut) { runCatching { o?.close() }; return null }
        activeOut = o
        return o
      }

      fun writeChunked(o: PcmOut, bytes: ByteArray, total: Int, subChunk: Int) {
        var off = 0
        while (off < total) {
          if (r.stopped || Thread.currentThread().isInterrupted) throw Stopped()
          val step = minOf(subChunk, total - off)
          if (first) {
            first = false
            r.started = true
            synchronized(this) { if (run === r && !r.stopped) _state.value = PlayState.Playing(fromMs, 0) }
            lastEmitNanos = System.nanoTime()
          }
          if (off == 0 && step == total) {
            o.write(bytes, total)
          } else {
            val slice = bytes.copyOfRange(off, off + step)
            o.write(slice, step)
          }
          off += step
          if (r.stopped) throw Stopped()
          val now = System.nanoTime()
          if (now - lastEmitNanos >= UI_STATE_INTERVAL_NS) {
            lastEmitNanos = now
            val elapsed = o.playedMs()
            synchronized(this) { if (run === r && !r.stopped) _state.value = PlayState.Playing(fromMs, elapsed) }
          }
        }
      }

      var handledByStereo = false
      if (stereoOutput != null) {
        val stereoLine = attachOutput(stereoOutput.invoke())
        if (stereoLine != null) {
          handledByStereo = d.audioPlay(r.file, fromMs, spanMs) { bytes, n ->
            writeChunked(stereoLine, bytes, n, STEREO_SUBCHUNK_BYTES)
          }
          if (!handledByStereo && !r.stopped) {
            synchronized(this) { if (r.out === stereoLine) r.out = null }
            activeOut = null
            runCatching { stereoLine.close() }
          }
        }
      }

      if (!handledByStereo && !r.stopped) {
        val monoLine = attachOutput(output())
        if (monoLine == null) { failed = true; return }
        d.audio(r.file, fromMs, spanMs) { bytes, n ->
          writeChunked(monoLine, bytes, n, MONO_SUBCHUNK_BYTES)
        }
      }

      if (!r.stopped) {
        if (first) {
          if (allowSilentVideo) {
            // Release any unused audio hardware line before ticking the silent-video wall clock.
            activeOut?.let { unused ->
              synchronized(this) { if (r.out === unused) r.out = null }
              activeOut = null
              runCatching { unused.close() }
            }
            // Mute video (no audio track): drive playback smoothly on a monotonic wall clock so video still plays at 24-30 FPS.
            val remaining = if (durationMs > fromMs) minOf(spanMs, durationMs - fromMs) else spanMs
            val limitMs = remaining.coerceAtLeast(1_000L)
            val startNanos = System.nanoTime()
            r.silentStartNanos = startNanos
            synchronized(this) { if (run === r && !r.stopped) _state.value = PlayState.Playing(fromMs, 0) }
            while (!r.stopped && !Thread.currentThread().isInterrupted) {
              val elapsed = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
              synchronized(this) { if (run === r && !r.stopped) _state.value = PlayState.Playing(fromMs, elapsed) }
              if (elapsed >= limitMs) break
              try { Thread.sleep(33L) } catch (_: InterruptedException) { break }
            }
          } else {
            failed = true
          }
        } else {
          activeOut?.let { o ->
            val elapsed = o.playedMs()
            synchronized(this) { if (run === r && !r.stopped) _state.value = PlayState.Playing(fromMs, elapsed) }
            o.finish()
          }
        }
      }
    } catch (_: Stopped) {
    } catch (_: Throwable) {
      if (!r.stopped) failed = true
    } finally {
      runCatching { r.out?.close() }
      runCatching { r.dec?.close() }
      // Only the clip that is still current reports its end; a stopped one has already been replaced or reset.
      synchronized(this) {
        if (run === r) {
          run = null
          _session.value = null
          _state.value = if (failed) PlayState.Failed else PlayState.Done
        }
      }
    }
  }

  companion object {
    private val stopPool = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
      Thread(r, "trawl-preview-stop").apply { isDaemon = true }
    }

    /** ~23 ms at 44.1 kHz stereo (frame-aligned to 4 bytes) for crisp playhead updates and immediate stop. */
    private const val STEREO_SUBCHUNK_BYTES = 4096
    /** ~32 ms at 16 kHz mono (frame-aligned to 2 bytes). */
    private const val MONO_SUBCHUNK_BYTES = 1024
    /** Throttle PlayState UI emissions to ~25 Hz (video frames read lock-free livePositionMs directly). */
    private const val UI_STATE_INTERVAL_NS = 40_000_000L

    /** Long enough to hear the passage the search matched, short enough that a wrong click costs nothing. */
    const val DEFAULT_SPAN_MS = 45_000L

    /** Pre-roll applied when playing from a search match moment so the user hears the matched word in context. */
    const val MATCH_PRE_ROLL_MS = 1_500L

    /** Playback start position for a match at [matchMs]: [MATCH_PRE_ROLL_MS] earlier, clamped at 0. */
    fun matchPlayStartMs(matchMs: Long): Long = (matchMs - MATCH_PRE_ROLL_MS).coerceAtLeast(0L)
  }
}
