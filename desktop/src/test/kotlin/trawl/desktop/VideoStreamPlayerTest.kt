package trawl.desktop

import androidx.compose.ui.graphics.ImageBitmap
import com.craneai.findr.core.FormatNotReadable
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Unit & integration tests for 24-30 FPS hardware [VideoStreamPlayer], A/V sync, 44.1 kHz stereo [PreviewPlayer], and protocol framing. */
class VideoStreamPlayerTest {
  private class StubImageBitmap(override val width: Int, override val height: Int) : ImageBitmap {
    override val colorSpace get() = androidx.compose.ui.graphics.colorspace.ColorSpaces.Srgb
    override val config get() = androidx.compose.ui.graphics.ImageBitmapConfig.Argb8888
    override val hasAlpha get() = false
    override fun readPixels(buffer: IntArray, startX: Int, startY: Int, width: Int, height: Int, bufferOffset: Int, stride: Int) {}
    override fun prepareToDraw() {}
  }

  private class FakeSurface(val spec: VideoStreamSpec) : VideoStreamPlayer.DoubleBufferedSurface {
    val uploads = AtomicInteger(0)
    val slotsUsed = CopyOnWriteArrayList<Int>()
    private val images = Array<ImageBitmap>(2) { StubImageBitmap(spec.width.coerceAtLeast(2), spec.height.coerceAtLeast(2)) }
    private var slot = 0

    override fun uploadNext(bgra: ByteArray, length: Int): ImageBitmap {
      slot = 1 - slot
      uploads.incrementAndGet()
      slotsUsed.add(slot)
      return images[slot]
    }
  }

  private class FakeVideoDecoder(
    private val framePts: List<Long>,
    private val width: Int = 8,
    private val height: Int = 4,
    private val fps: Double = 30.0,
    private val supported: Boolean = true,
    private val blockAfterFirst: CountDownLatch? = null,
    private val audioStereoChunks: Int = 0,
    private val audioMonoChunks: Int = 0,
    private val supportsStereo: Boolean = true,
  ) : MediaDecoder {
    override val name = "fake-video"
    @Volatile var closed = false
    val stereoCalled = AtomicBoolean(false)
    val monoCalled = AtomicBoolean(false)
    var lastStartMs = -1L

    override fun probe(file: File) = MediaInfo(5_000L, hasVideo = true, hasAudio = audioStereoChunks > 0 || audioMonoChunks > 0)
    override fun frame(file: File, timeMs: Long, maxSide: Int): ByteArray? = null

    override fun audio(file: File, startMs: Long, spanMs: Long, sink: (ByteArray, Int) -> Unit) {
      monoCalled.set(true)
      repeat(audioMonoChunks) { sink(ByteArray(1024), 1024) }
    }

    override fun audioPlay(file: File, startMs: Long, spanMs: Long, sink: (ByteArray, Int) -> Unit): Boolean {
      stereoCalled.set(true)
      if (!supportsStereo) return false
      repeat(audioStereoChunks) { sink(ByteArray(4096), 4096) }
      return true
    }

    override fun videoStream(
      file: File,
      startMs: Long,
      spanMs: Long,
      maxSide: Int,
      maxFps: Int,
      onHeader: (VideoStreamSpec) -> Unit,
      onFrame: (ptsMs: Long, bgra: ByteArray, length: Int) -> Unit,
    ): Boolean {
      lastStartMs = startMs
      if (!supported) return false
      onHeader(VideoStreamSpec(width, height, fps))
      val buf = ByteArray(width * height * 4) { 0x7F }
      for ((idx, pts) in framePts.withIndex()) {
        if (closed) break
        onFrame(pts, buf, buf.size)
        if (idx == 0) blockAfterFirst?.await(3, TimeUnit.SECONDS)
      }
      return true
    }

    override fun close() { closed = true }
  }

  private class FakePcmOut(private val bytesPerMs: Long = 176L) : PcmOut {
    val written = AtomicInteger(0)
    @Volatile var closed = false
    @Volatile var finished = false
    override fun write(bytes: ByteArray, length: Int) { written.addAndGet(length) }
    override fun playedMs(): Long = written.get() / bytesPerMs
    override fun finish() { finished = true }
    override fun close() { closed = true }
  }

  private fun waitUntil(what: String, timeoutMs: Long = 3_000L, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
      if (cond()) return
      Thread.sleep(5)
    }
    throw AssertionError("Timed out waiting for $what")
  }

  @Test fun syncPolicyWaitsEarlyDisplaysInWindowDropsLateWithBoundedStreak() {
    assertEquals(SyncAction.WAIT, VideoSyncPolicy.decide(ptsMs = 120, clockMs = 100, shownCount = 1, consecutiveDrops = 0))
    assertEquals(SyncAction.DISPLAY_NOW, VideoSyncPolicy.decide(ptsMs = 104, clockMs = 100, shownCount = 1, consecutiveDrops = 0))
    assertEquals(SyncAction.DISPLAY_NOW, VideoSyncPolicy.decide(ptsMs = 70, clockMs = 100, shownCount = 1, consecutiveDrops = 0))
    assertEquals(SyncAction.DROP_LATE, VideoSyncPolicy.decide(ptsMs = 40, clockMs = 100, shownCount = 1, consecutiveDrops = 0))
    // First frame is never dropped even if late; 4th consecutive late frame is forced through to prevent visual freeze.
    assertEquals(SyncAction.DISPLAY_NOW, VideoSyncPolicy.decide(ptsMs = 10, clockMs = 500, shownCount = 0, consecutiveDrops = 0))
    assertEquals(
      SyncAction.DISPLAY_NOW,
      VideoSyncPolicy.decide(ptsMs = 10, clockMs = 500, shownCount = 5, consecutiveDrops = VideoSyncPolicy.MAX_CONSECUTIVE_DROPS),
    )
    assertEquals(18L, VideoSyncPolicy.sleepSliceMs(ptsMs = 120, clockMs = 100))
    assertEquals(VideoSyncPolicy.MAX_SLEEP_SLICE_MS, VideoSyncPolicy.sleepSliceMs(ptsMs = 5_000, clockMs = 100))
  }

  @Test fun videoStreamPlayerPacesEarlyFramesDropsLateFramesAndAlternatesDoubleBuffer() {
    val clock = AtomicLong(0L)
    val sleeps = CopyOnWriteArrayList<Long>()
    // Frame 0 @0ms (shown immediately), frames 1..3 @33,66,99ms (wait until clock catches up),
    // then clock jumps to 500ms so frames @133,166ms are late and dropped, frame @500ms shown!
    val pts = listOf(0L, 33L, 66L, 133L, 166L, 500L)
    var surface: FakeSurface? = null
    val dec = FakeVideoDecoder(framePts = pts)
    val player = VideoStreamPlayer(
      decoder = { dec },
      sleepFn = { ms ->
        sleeps.add(ms)
        val cur = clock.addAndGet(ms + 5L)
        if (cur >= 66L && cur < 500L) clock.set(500L)
      },
      frameFactory = { spec -> FakeSurface(spec).also { surface = it } },
    )
    val clip = File("/tmp/sample.mp4")
    player.start(clip, fromMs = 0L, spanMs = 5_000L) { clock.get() }
    waitUntil("stream finishes and closes decoder") { dec.closed }

    val surf = assertNotNull(surface)
    assertTrue(sleeps.isNotEmpty(), "early frames must sleep rather than blasting ahead of audio clock")
    assertTrue(player.lastDroppedFrames >= 1, "late frames behind audio clock must be dropped (got ${player.lastDroppedFrames})")
    assertTrue(player.lastDisplayedFrames >= 3, "expected displayed frames >= 3, got ${player.lastDisplayedFrames}")
    assertEquals(player.lastDisplayedFrames, surf.uploads.get())
    // Verify strict alternating double-buffer slot usage (0, 1, 0, 1...)
    surf.slotsUsed.zipWithNext { a, b -> assertTrue(a != b, "double buffer slots must alternate cleanly") }
    player.stop()
    assertEquals(VideoFrameState.Idle, player.state.value)
  }

  @Test fun videoStreamAnchorsNonZeroEditListPtsOffset() {
    // Container starts PTS at 50_000ms while user plays from 0ms; must anchor to 0ms instead of sleeping 50 seconds.
    val pts = listOf(50_000L, 50_033L, 50_066L)
    val clock = AtomicLong(0L)
    val dec = FakeVideoDecoder(framePts = pts)
    val player = VideoStreamPlayer(
      decoder = { dec },
      sleepFn = { clock.addAndGet(it + 2L) },
      frameFactory = { FakeSurface(it) },
    )
    player.start(File("/tmp/offset.mp4"), fromMs = 0L, spanMs = 5_000L) { clock.get() }
    waitUntil("anchored stream completes promptly") { dec.closed }
    assertEquals(3, player.lastDisplayedFrames)
    val finalState = player.state.value as VideoFrameState.Frame
    assertEquals(66L, finalState.ptsMs, "anchored PTS must align to fromMs")
    player.stop()
  }

  @Test fun rapidStartSeekStopNeverLeaksDecoders() {
    val opened = CopyOnWriteArrayList<FakeVideoDecoder>()
    val latches = CopyOnWriteArrayList<CountDownLatch>()
    val player = VideoStreamPlayer(
      decoder = {
        val gate = CountDownLatch(1).also { latches.add(it) }
        FakeVideoDecoder(framePts = listOf(0L, 33L, 66L, 100L), blockAfterFirst = gate).also { opened.add(it) }
      },
      frameFactory = { FakeSurface(it) },
    )
    val f = File("/tmp/rapid.mp4")
    repeat(15) { i ->
      player.start(f, fromMs = i * 500L, spanMs = 10_000L) { i * 500L }
      Thread.sleep(3)
    }
    player.stop()
    latches.forEach { it.countDown() }
    waitUntil("all spawned video decoders closed") { opened.all { it.closed } }
    assertTrue(opened.isNotEmpty())
    assertEquals(VideoFrameState.Idle, player.state.value)
  }

  @Test fun unsupportedDecoderReportsUnsupportedForFallback() {
    val dec = FakeVideoDecoder(framePts = emptyList(), supported = false)
    val player = VideoStreamPlayer(decoder = { dec }, frameFactory = { FakeSurface(it) })
    val f = File("/tmp/unsupported.mp4")
    player.start(f, fromMs = 0L) { 0L }
    waitUntil("unsupported state reported") { player.state.value is VideoFrameState.Unsupported }
    assertEquals(f.absolutePath, (player.state.value as VideoFrameState.Unsupported).filePath)
    waitUntil("decoder closed") { dec.closed }
  }

  @Test fun previewPlayerUsesStereoAudioPlayWithMonoFallbackMuteVideoAndStopHook() {
    // 1. Prefers 44.1 kHz stereo audioPlay when available
    val stereoOut = FakePcmOut(bytesPerMs = 176L)
    val monoOut = FakePcmOut(bytesPerMs = 32L)
    val stereoDec = FakeVideoDecoder(emptyList(), audioStereoChunks = 3, supportsStereo = true)
    val stopHookFired = AtomicInteger(0)
    val p1 = PreviewPlayer(
      decoder = { stereoDec },
      output = { monoOut },
      stereoOutput = { stereoOut },
      onStop = { stopHookFired.incrementAndGet() },
    )
    val f = File("/tmp/music.mp4")
    p1.play(f, 2_000L)
    waitUntil("stereo clip finishes") { p1.state.value is PlayState.Done }
    assertTrue(stereoDec.stereoCalled.get() && !stereoDec.monoCalled.get(), "stereo audioPlay must be used when supported")
    assertEquals(4096 * 3, stereoOut.written.get())
    assertEquals(0, monoOut.written.get())
    p1.stop()
    assertTrue(stopHookFired.get() >= 1)

    // 2. Falls back cleanly to 16 kHz mono when decoder rejects audioPlay
    val stereoOut2 = FakePcmOut(bytesPerMs = 176L)
    val monoOut2 = FakePcmOut(bytesPerMs = 32L)
    val monoOnlyDec = FakeVideoDecoder(emptyList(), audioMonoChunks = 3, supportsStereo = false)
    val p2 = PreviewPlayer(decoder = { monoOnlyDec }, output = { monoOut2 }, stereoOutput = { stereoOut2 })
    p2.play(f, 0L)
    waitUntil("mono fallback finishes") { p2.state.value is PlayState.Done }
    assertTrue(monoOnlyDec.stereoCalled.get() && monoOnlyDec.monoCalled.get())
    assertTrue(stereoOut2.closed, "unused stereo line must be closed on fallback")
    assertEquals(1024 * 3, monoOut2.written.get())

    // 3. Mute video with allowSilentVideo=true ticks wall clock instead of failing
    val silentDec = FakeVideoDecoder(emptyList(), audioStereoChunks = 0, audioMonoChunks = 0, supportsStereo = true)
    val p3 = PreviewPlayer(decoder = { silentDec }, output = { FakePcmOut() }, stereoOutput = { FakePcmOut() })
    p3.play(f, 1_000L, allowSilentVideo = true, durationMs = 5_000L)
    waitUntil("silent video enters Playing") { p3.state.value is PlayState.Playing }
    assertTrue(p3.livePositionMs(f) >= 1_000L, "livePositionMs must report active silent video position")
    p3.stop()
    assertEquals(-1L, p3.livePositionMs(f))
  }

  @Test fun ffmpegParseVideoStreamSpecHandlesPortraitRotationAndEvenScaling() {
    val portrait = """{"streams":[{"width":1920,"height":1080,"r_frame_rate":"60/1","tags":{"rotate":"90"}}]}"""
    val spec = assertNotNull(FfmpegDecoder.parseVideoStreamSpec(portrait, maxSide = 854, maxFps = 30))
    assertEquals(480, spec.width)
    assertEquals(854, spec.height)
    assertEquals(30.0, spec.fps)
    assertEquals(0, spec.width % 2)
    assertEquals(0, spec.height % 2)

    val landscape = """{"streams":[{"width":640,"height":360,"r_frame_rate":"24000/1001"}]}"""
    val spec2 = assertNotNull(FfmpegDecoder.parseVideoStreamSpec(landscape, maxSide = 854, maxFps = 30))
    assertEquals(640, spec2.width)
    assertEquals(360, spec2.height)
    assertTrue(spec2.fps in 23.9..24.1)
  }

  @Test fun helperDecoderStreamsFramedBgraVideoAndAudioPlayOverPipe() {
    assumeTrue(Platform.os != Os.WINDOWS)
    val dir = Files.createTempDirectory("trawl-vstream-proto").toFile()
    try {
      // Build a real framed binary payload: 2x2 BGRA (16 bytes) + 8-byte ptsMs = 24-byte chunk
      val payloadFile = File(dir, "frame.bin")
      ByteArrayOutputStream().also { baos ->
        val d = DataOutputStream(baos)
        d.writeInt(24)          // chunkLen = 8 + 16
        d.writeLong(1234L)      // ptsMs
        d.write(ByteArray(16) { it.toByte() })
        d.writeInt(0)           // endChunks
      }.toByteArray().let { payloadFile.writeBytes(it) }

      val script = File(dir, "helper.sh")
      script.writeText(
        """
        while IFS="${'\t'}" read cmd path a b c d; do
          case "${'$'}cmd" in
            audio_play) printf '{"ok":true,"chunked":true}\n\000\000\000\004ABCD\000\000\000\000' ;;
            video_stream) printf '{"ok":true,"chunked":true,"width":2,"height":2,"fps":24}\n'; cat "${payloadFile.absolutePath}" ;;
            *) printf '{"ok":false,"error":"bad request","chunked":false}\n' ;;
          esac
        done
        """.trimIndent() + "\n",
      )

      HelperDecoder(listOf("sh", script.absolutePath), "fake-proto").use { dec ->
        val pcm = ByteArrayOutputStream()
        assertTrue(dec.audioPlay(File("/x/a.mp4"), 0L, 5_000L) { b, n -> pcm.write(b, 0, n) })
        assertContentEquals("ABCD".toByteArray(), pcm.toByteArray())

        var gotSpec: VideoStreamSpec? = null
        var gotPts = -1L
        var gotPixels: ByteArray? = null
        val ok = dec.videoStream(
          file = File("/x/a.mp4"),
          startMs = 0L,
          spanMs = 5_000L,
          maxSide = 854,
          maxFps = 30,
          onHeader = { gotSpec = it },
          onFrame = { pts, bgra, len -> gotPts = pts; gotPixels = bgra.copyOf(len) },
        )
        assertTrue(ok)
        assertEquals(VideoStreamSpec(2, 2, 24.0), gotSpec)
        assertEquals(1234L, gotPts)
        assertContentEquals(ByteArray(16) { it.toByte() }, gotPixels)
      }
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test fun realMacMediaAppleStreamsUprightPortraitVideoAndStereoAudio() {
    assumeTrue(Platform.os == Os.MAC, "macOS AVFoundation helper test")
    assumeTrue(MediaDecoders.ffmpegPresent(), "ffmpeg needed to synthesize test clip")
    val dir = Files.createTempDirectory("trawl-mac-vstream").toFile()
    try {
      // Synthesize a 1.5s 640x360 landscape stream + remux with 90-degree rotation metadata (iPhone portrait style) + 440Hz tone.
      val rawClip = File(dir, "raw.mp4")
      val clip = File(dir, "portrait.mp4")
      val gen = ProcessBuilder(
        "ffmpeg", "-v", "error", "-y",
        "-f", "lavfi", "-i", "testsrc=duration=1.5:size=640x360:rate=30",
        "-f", "lavfi", "-i", "sine=frequency=440:duration=1.5",
        "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac",
        "-shortest", rawClip.absolutePath,
      ).redirectErrorStream(true).start()
      assertEquals(0, gen.waitFor(), "ffmpeg clip generation failed")
      // FFmpeg 7+/8+/9+ uses input option `-display_rotation:v:0 90`; older FFmpeg 4-6 uses `-metadata:s:v:0 rotate=90`.
      val rotModern = ProcessBuilder(
        "ffmpeg", "-v", "error", "-y",
        "-display_rotation:v:0", "90", "-i", rawClip.absolutePath,
        "-c", "copy", clip.absolutePath,
      ).redirectErrorStream(true).start()
      if (rotModern.waitFor() != 0) {
        val rotLegacy = ProcessBuilder(
          "ffmpeg", "-v", "error", "-y", "-i", rawClip.absolutePath,
          "-c", "copy", "-metadata:s:v:0", "rotate=90", clip.absolutePath,
        ).redirectErrorStream(true).start()
        assertEquals(0, rotLegacy.waitFor(), "ffmpeg rotation remux failed")
      }

      val dec = assertNotNull(MediaDecoders.choose(dir))
      dec.use { d ->
        var spec: VideoStreamSpec? = null
        var frames = 0
        val ok = d.videoStream(
          file = clip,
          startMs = 0L,
          spanMs = 2_000L,
          maxSide = 480,
          maxFps = 30,
          onHeader = { spec = it },
          onFrame = { _, _, len -> if (len > 0) frames++ },
        )
        assertTrue(ok, "media-apple must support video_stream")
        val s = assertNotNull(spec)
        assertTrue(s.height > s.width, "90-degree rotated portrait video must decode upright (got ${s.width}x${s.height})")
        assertEquals(480, s.height)
        assertTrue(frames >= 30, "expected >= 30 frames from 1.5s 30fps clip, got $frames")

        val stereo = ByteArrayOutputStream()
        assertTrue(d.audioPlay(clip, 0L, 1_000L) { b, n -> stereo.write(b, 0, n) })
        // 1.0s of 44.1kHz stereo s16le = 176,400 bytes
        assertTrue(stereo.size() in 140_000..200_000, "expected ~176KB stereo PCM for 1s, got ${stereo.size()}")
      }

      // Also verify FfmpegDecoder continuous video_stream + audio_play on the same portrait clip!
      FfmpegDecoder().use { ff ->
        var ffSpec: VideoStreamSpec? = null
        var ffFrames = 0
        assertTrue(
          ff.videoStream(clip, 0L, 1_000L, maxSide = 480, maxFps = 24, onHeader = { ffSpec = it }) { _, _, len ->
            if (len > 0) ffFrames++
          },
        )
        val fs = assertNotNull(ffSpec)
        assertTrue(fs.height > fs.width, "ffmpeg videoStream must respect 90-degree rotation (got ${fs.width}x${fs.height})")
        assertTrue(ffFrames >= 15, "expected >= 15 frames from ffmpeg stream, got $ffFrames")
        val ffStereo = ByteArrayOutputStream()
        assertTrue(ff.audioPlay(clip, 0L, 1_000L) { b, n -> ffStereo.write(b, 0, n) })
        assertTrue(ffStereo.size() in 140_000..200_000)
      }
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test fun windowsMediaFoundationComVtablesMatchMfObjectsLayout() {
    // Regression lock: .NET Framework 4.x [ComImport] does NOT inherit base interface vtable slots.
    // Every IMFAttributes-derived interface in media-windows.ps1 must explicitly declare all 30 IMFAttributes slots.
    val script = File("native/media-windows.ps1").takeIf { it.isFile } ?: File("desktop/native/media-windows.ps1")
    assertTrue(script.isFile, "media-windows.ps1 must exist")
    val src = script.readText()
    assertFalse(src.contains("interface IMFMediaType : IMFAttributes"), "IMFMediaType must not rely on C# interface inheritance for COM vtable")
    assertFalse(src.contains("interface IMFSample : IMFAttributes"), "IMFSample must not rely on C# interface inheritance for COM vtable")

    fun countSlots(iface: String): List<String> {
      val rx = Regex("""private interface $iface\s*\{([^}]*)\}""", RegexOption.DOT_MATCHES_ALL)
      val body = assertNotNull(rx.find(src)?.groupValues?.get(1), "interface $iface not found")
      return Regex("""\[PreserveSig\]\s+int\s+(\w+)\(""").findAll(body).map { it.groupValues[1] }.toList()
    }

    val attrSlots = countSlots("IMFAttributes")
    val typeSlots = countSlots("IMFMediaType")
    val sampleSlots = countSlots("IMFSample")
    assertEquals(30, attrSlots.size, "IMFAttributes must declare all 30 mfobjects.h methods")
    assertEquals("CopyAllItems", attrSlots.last())
    assertEquals(attrSlots, typeSlots.take(30), "IMFMediaType slots 0..29 must match IMFAttributes exactly")
    assertEquals(attrSlots, sampleSlots.take(30), "IMFSample slots 0..29 must match IMFAttributes exactly")
    // ConvertToContiguousBuffer is IMFSample's 9th method (index 30 + 8 = 38 -> COM vtable slot 41 after IUnknown's 3)
    assertEquals("ConvertToContiguousBuffer", sampleSlots[38])
  }
}
