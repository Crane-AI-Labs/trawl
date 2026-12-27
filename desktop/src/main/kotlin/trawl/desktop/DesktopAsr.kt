package trawl.desktop

import com.craneai.findr.core.AudioTranscript
import com.craneai.findr.core.FixedBlocks
import com.craneai.findr.core.SoundTags
import com.k2fsa.sherpa.onnx.AudioTagging
import com.k2fsa.sherpa.onnx.AudioTaggingConfig
import com.k2fsa.sherpa.onnx.AudioTaggingModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import com.craneai.findr.core.SpeechSegment as Spoken
import com.craneai.findr.core.SungReader
import com.craneai.findr.core.SpokenWord
import com.craneai.findr.core.WordTimes
import com.craneai.findr.engine.LocalSpeech
import com.craneai.findr.engine.SpeechPack

/**
 * 16 kHz mono 16-bit little-endian PCM, arriving in pieces of any size, as floats in [-1, 1). A piece may end in the middle of a sample:
 * the odd byte waits for the next one.
 */
class PcmAssembler {
  private var carry = -1
  /** Converts [length] bytes of [bytes]; the result holds only whole samples (possibly none). */
  fun add(bytes: ByteArray, length: Int): FloatArray {
    val total = length + (if (carry >= 0) 1 else 0)
    val n = total / 2
    val out = FloatArray(n)
    var i = 0
    var k = 0
    if (carry >= 0 && length > 0) { out[0] = sample(carry, bytes[0].toInt()); k = 1; i = 1 }
    else if (carry >= 0) return out
    while (k < n) { out[k++] = sample(bytes[i].toInt() and 0xff, bytes[i + 1].toInt()); i += 2 }
    carry = if (i < length) bytes[i].toInt() and 0xff else -1
    return out
  }
  private fun sample(lo: Int, hi: Int): Float = ((hi shl 8) or (lo and 0xff)).toShort() / 32768f
}

/**
 * Speech to words on the desktop with sherpa-onnx, the phone's engine (SherpaAsrEngine) and its settings: the Silero VAD cuts the sound
 * into speech (at 0.5, no segment over 15 s, and [SpeechSplit] cuts any that still are), Parakeet-TDT-CTC 110M int8 reads each piece,
 * and CED-mini puts AudioSet labels on every 10 s so sounds without words (a dog, a siren, applause) are findable. The models are the
 * `asr` pack of trawl-models.zip, installed under models/asr/. Everything loads on first use and stays while the indexer runs.
 *
 * The decoder (see [MediaDecoder]) runs on its own thread while the VAD and the recogniser work through what has arrived, so a file costs
 * about the slower of the two, not their sum.
 */
class DesktopAsr(
  private val dir: File,
  private val threads: () -> Int = { 2 },
  /** The speech pack in use (engine/SpeechPack.kt), or null: a second recogniser for the speech the English one cannot read, as on the phone. */
  private val packDir: () -> File? = { null },
  /** Which segments of a window the pack reads again ([LocalSpeech.Router] over the language gate); null: none. */
  private val reading: () -> LocalSpeech.Reading? = { null },
  /**
   * 0: the pack reads the picked VAD segments, one at a time. Above 0 (whole-window reading, the default): once a window is routed the
   * pack reads ALL of the window's sound, cut at quiet points into pieces of at most this many seconds, in place of its spoken segments.
   */
  private val wholeWindowMaxS: Int = if (LocalSpeech.WHOLE_NOTE) LocalSpeech.WHOLE_WINDOW_MAX_S else 0,
) : Transcriber, AutoCloseable {
  /** What the pack cost: reads, wall time and seconds of audio it was handed (the e2e reports seconds of reading per audio minute). */
  @Volatile var packReads = 0; private set
  @Volatile var packReadNs = 0L; private set
  @Volatile var packAudioSamples = 0L; private set
  private var recognizer: OfflineRecognizer? = null
  private var local: Pair<String, OfflineRecognizer>? = null   // the pack's stamp and its recogniser, kept while this engine is
  private var vad: Vad? = null
  private var tagger: AudioTagging? = null
  private var loadedThreads = 0

  private val parakeet = File(dir, PARAKEET_DIR)
  private val vadModel = File(dir, VAD_FILE)
  private val ced = File(dir, CED_DIR)

  /** The speech pack is on disk (the recogniser and the voice detector; the sound labels are optional). */
  fun installed(): Boolean = PARAKEET_FILES.all { File(parakeet, it).isFile } && vadModel.isFile

  @Volatile private var nativeOk: Boolean? = null

  /** Installed, and the native library of this computer loads. */
  override fun available(): Boolean {
    if (!installed()) return false
    nativeOk?.let { return it }
    return try {
      Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizer")   // its static initialiser loads the native library
      true
    } catch (t: Throwable) { false }.also { nativeOk = it }
  }

  /**
   * Reads [startMs] to [startMs] + [spanMs] of [file]. Times in the result are the file's own (the window's offset is added).
   * [stop] is asked between pieces of sound; a true answer ends the work with a [java.util.concurrent.CancellationException].
   */
  @Synchronized override fun transcribe(decoder: MediaDecoder, file: File, startMs: Long, spanMs: Long, stop: () -> Boolean): AudioTranscript {
    check(available()) { "speech models are not installed in $dir" }
    val rec = recognizerNow()
    val detector = vad ?: buildVad().also { vad = it }
    val tags = if (File(ced, "model.int8.onnx").isFile) tagger ?: buildTagger()?.also { tagger = it } else null
    detector.reset()
    // The speech pack's second read, when one is in use: the phone's SherpaAsrEngine.readAgain, through the same LocalSpeech rules.
    val second = reading()?.let { r -> packDir()?.let { d -> SpeechPack.read(d)?.let { p -> Triple(r, d, p) } } }
    val heardAudio = java.util.IdentityHashMap<Spoken, FloatArray>()

    val speech = ArrayList<Spoken>()
    val sounds = ArrayList<SoundTags>()
    var fed = 0L
    var tagBuffer = FloatArray(0)
    var tagStart = 0L
    val maxSamples = MediaSchedule.ASR_MAX_SPEECH_S * RATE
    // Stretches the labeller calls singing are read whole, not in the VAD's fragments (SungReader, sung-words.md).
    val sung = SungReader(RATE, maxSamples, MIN_SPEECH_SAMPLES, { x, n, cap -> SpeechSplit.ranges(x, n, cap, RATE) }) { piece, from ->
      val at = startMs + from * 1000L / RATE
      val heard = read(rec, piece, at)
      if (heard.text.isBlank()) null else Spoken(at, at + piece.size * 1000L / RATE, heard.text, heard.words, sung = true)
    }

    fun drain() {
      while (!detector.empty()) {
        val seg = detector.front()
        detector.pop()
        val samples = seg.samples
        if (samples.size < MIN_SPEECH_SAMPLES || sung.covers(seg.start.toLong())) continue
        // The VAD only splits at a pause, so continuous speech or music can come out a minute long; cap what the recogniser is given.
        for (r in SpeechSplit.ranges(samples, samples.size, maxSamples, RATE)) {
          if (r.last + 1 - r.first < MIN_SPEECH_SAMPLES) continue
          val piece = if (r.first == 0 && r.last + 1 == samples.size) samples else samples.copyOfRange(r.first, r.last + 1)
          val at = startMs + (seg.start + r.first) * 1000L / RATE
          val heard = read(rec, piece, at)
          // With a second read in view a blank segment stays, so it can be read again (dropped after it unless the pack kept something).
          if (heard.text.isNotBlank() || second != null) {
            val s = Spoken(at, at + piece.size * 1000L / RATE, heard.text, heard.words)
            speech += s
            if (second != null) heardAudio[s] = piece
          }
        }
      }
    }

    fun tag() {
      if (tags == null) return
      while (tagBuffer.size >= TAG_SAMPLES) {
        val w = tagBuffer.copyOfRange(0, TAG_SAMPLES)
        val labels = label(tags, w)
        sounds += SoundTags(startMs + tagStart * 1000L / RATE, startMs + (tagStart + TAG_SAMPLES) * 1000L / RATE, labels)
        sung.window(tagStart, w, labels)
        tagBuffer = tagBuffer.copyOfRange(TAG_SAMPLES, tagBuffer.size)
        tagStart += TAG_SAMPLES
      }
    }

    // The detector's output depends on how its input is cut into calls, and a decoder's pipe reads vary from run to run, so the sound is
    // re-cut into the same blocks every time (FixedBlocks); the labels and the detector see each block together, so which windows are
    // labelled singing when a piece of speech comes out is repeatable too.
    val feed = FixedBlocks(VAD_FEED)
    val window = if (second != null && wholeWindowMaxS > 0) Unit else null   // whole-window reading keeps the window's sound
    val windowSamples = java.util.ArrayList<FloatArray>()
    fun feedBlock(b: FloatArray) {
      if (window != null) windowSamples += b
      if (tags != null) { tagBuffer += b; tag() }   // labels first, so the VAD pieces of a sung stretch are not read twice
      detector.acceptWaveform(b)
      drain()
    }

    // Decode on its own thread; a bounded queue keeps a fast decoder from running far ahead of a slow recogniser.
    val queue = ArrayBlockingQueue<Any>(QUEUE_SLOTS)
    val failure = AtomicReference<Throwable?>(null)
    val done = Any()
    val decoding = Thread({
      val assembler = PcmAssembler()
      try {
        decoder.audio(file, startMs, spanMs) { bytes, n ->
          val x = assembler.add(bytes, n)
          if (x.isNotEmpty()) {
            while (!queue.offer(x, 200, TimeUnit.MILLISECONDS)) if (Thread.currentThread().isInterrupted) throw InterruptedException()
          }
        }
      } catch (t: Throwable) { failure.set(t) }
      finally { runCatching { while (!queue.offer(done, 200, TimeUnit.MILLISECONDS)) if (Thread.currentThread().isInterrupted) break } }
    }, "trawl-media-decode").apply { isDaemon = true; start() }

    try {
      while (true) {
        if (stop() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("transcription stopped")
        val item = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
        if (item === done) break
        val x = item as FloatArray
        fed += x.size
        feed.add(x, ::feedBlock)
      }
    } finally { decoding.interrupt() }
    failure.get()?.let { if (fed == 0L) throw it as? com.craneai.findr.core.FormatNotReadable ?: com.craneai.findr.core.FormatNotReadable("sound not decoded: ${it.message}", it) }
    feed.finish(::feedBlock)
    if (tags != null && tagBuffer.size >= RATE) {   // the last, shorter stretch (at least a second)
      val labels = label(tags, tagBuffer)
      sounds += SoundTags(startMs + tagStart * 1000L / RATE, startMs + (tagStart + tagBuffer.size) * 1000L / RATE, labels)
      sung.window(tagStart, tagBuffer, labels)
    }
    sung.finish()
    detector.flush()
    drain()
    val first = SungReader.merge(speech, sung, startMs, RATE)
    val heardAll = when {
      second == null -> first
      window != null -> readWholeWindow(second.first, second.second, second.third, first, windowSamples, startMs, stop)
      else -> readAgain(second.first, second.second, second.third, first, heardAudio, stop)
    }
    return AudioTranscript(heardAll, sounds.filter { it.labels.isNotEmpty() }, fed.toDouble() / RATE)
  }

  /** The second read ([LocalSpeech.readAgain]), one segment at a time, with the pack's own frame and lateness. The pack's model stays loaded. */
  private fun readAgain(reading: LocalSpeech.Reading, packDir: File, pack: SpeechPack, speech: List<Spoken>, audio: Map<Spoken, FloatArray>, stop: () -> Boolean): List<Spoken> =
    kotlinx.coroutines.runBlocking {
      LocalSpeech.readAgain(speech, reading) read@{ _, s ->
        if (stop()) throw java.util.concurrent.CancellationException("transcription stopped")
        val samples = audio[s] ?: return@read null
        packRead(packDir, pack, samples, s.startMs).let { heard -> Spoken(s.startMs, s.endMs, heard.text, heard.words) }
      }
    }

  private fun packRead(packDir: File, pack: SpeechPack, samples: FloatArray, at: Long): Heard {
    val rec = localNow(packDir, pack)
    val t = System.nanoTime()
    return read(rec, samples, at, pack.frameMs, pack.lateBiasMs).also { packReads++; packReadNs += System.nanoTime() - t; packAudioSamples += samples.size }
  }

  /**
   * Whole-window reading: when [reading] routes the window, its spoken segments are replaced by the pack's reading of ALL the window's sound
   * (pieces of at most [wholeWindowMaxS] s, cut at quiet points), each a blank segment carrying the reading as [Spoken.local]; sung
   * segments stay as they are. A window that is not routed is the first pass, blanks dropped.
   */
  private fun readWholeWindow(reading: LocalSpeech.Reading, packDir: File, pack: SpeechPack, first: List<Spoken>, blocks: List<FloatArray>, startMs: Long, stop: () -> Boolean): List<Spoken> {
    if (reading.route(first).isEmpty()) return first.filter { it.text.isNotBlank() }
    val all = FloatArray(blocks.sumOf { it.size }).also { a -> var o = 0; for (b in blocks) { b.copyInto(a, o); o += b.size } }
    // The English model's segments stay, without a second reading, so the language gate still judges the window on its words (and the
    // index detail still says "speech not English", which the pack's catch-up needs); whole-note keep uses only the pack's readings.
    val out = ArrayList<Spoken>(first.filter { it.text.isNotBlank() })
    for (r in SpeechSplit.ranges(all, all.size, wholeWindowMaxS * RATE, RATE)) {
      if (stop()) throw java.util.concurrent.CancellationException("transcription stopped")
      if (r.last + 1 - r.first < MIN_SPEECH_SAMPLES) continue
      val at = startMs + r.first * 1000L / RATE
      val end = startMs + (r.last + 1) * 1000L / RATE
      val heard = packRead(packDir, pack, all.copyOfRange(r.first, r.last + 1), at)
      if (heard.text.isNotBlank()) out += Spoken(at, end, "", local = Spoken(at, end, heard.text, heard.words))
    }
    return out.sortedBy { it.startMs }
  }

  private fun localNow(packDir: File, pack: SpeechPack): OfflineRecognizer {
    local?.takeIf { it.first == pack.stamp }?.let { return it.second }
    local?.second?.release(); local = null
    val model = OfflineModelConfig.builder()
      .setNemo(OfflineNemoEncDecCtcModelConfig.builder().setModel(File(packDir, pack.model).absolutePath).build())
      .setTokens(File(packDir, pack.tokens).absolutePath).setNumThreads(threads().coerceIn(1, 8)).setDebug(false).build()
    return OfflineRecognizer(OfflineRecognizerConfig.builder().setOfflineModelConfig(model).build()).also { local = pack.stamp to it }
  }

  private fun recognizerNow(): OfflineRecognizer {
    val want = threads().coerceIn(1, 8)
    if (recognizer != null && want != loadedThreads) { recognizer?.release(); recognizer = null }
    return recognizer ?: buildRecognizer(want).also { recognizer = it; loadedThreads = want }
  }

  /** What the recogniser heard in one stretch: the cleaned text, and (when the model gave times) its words, [baseMs] being where the stretch begins in the file. */
  private class Heard(val text: String, val words: List<SpokenWord>)

  private fun read(rec: OfflineRecognizer, samples: FloatArray, baseMs: Long, frameMs: Long = WordTimes.FRAME_MS, lateBiasMs: Long = WordTimes.LATE_BIAS_MS): Heard {
    val stream = rec.createStream()
    try {
      stream.acceptWaveform(samples, RATE)
      rec.decode(stream)
      val r = rec.getResult(stream)
      val seconds = samples.size.toDouble() / RATE
      val text = clean(r.text, seconds)
      return Heard(text, WordTimes.forText(text, r.tokens.asList(), r.timestamps, seconds, baseMs, frameMs, lateBiasMs))
    } finally { stream.release() }
  }

  private fun label(tg: AudioTagging, samples: FloatArray): List<String> {
    val stream = tg.createStream()
    try {
      stream.acceptWaveform(samples, RATE)
      return tg.compute(stream, TAG_TOP_K).filter { it.prob >= TAG_MIN_PROB }.map { it.name }.distinct()
    } finally { stream.release() }
  }

  private fun buildRecognizer(numThreads: Int): OfflineRecognizer {
    fun f(n: String) = File(parakeet, n).absolutePath
    val model = OfflineModelConfig.builder()
      .setNemo(OfflineNemoEncDecCtcModelConfig.builder().setModel(f("model.int8.onnx")).build())
      .setTokens(f("tokens.txt")).setNumThreads(numThreads).setDebug(false).build()
    return OfflineRecognizer(OfflineRecognizerConfig.builder().setOfflineModelConfig(model).build())
  }

  private fun buildVad(): Vad = Vad(
    VadModelConfig.builder()
      .setSileroVadModelConfig(
        SileroVadModelConfig.builder().setModel(vadModel.absolutePath).setThreshold(0.5f).setMinSilenceDuration(0.4f)
          .setMinSpeechDuration(0.15f).setWindowSize(512).setMaxSpeechDuration(MediaSchedule.ASR_MAX_SPEECH_S.toFloat()).build(),
      )
      .setSampleRate(RATE).setNumThreads(1).setDebug(false).build(),
  )

  private fun buildTagger(): AudioTagging? = try {
    AudioTagging(
      AudioTaggingConfig.builder()
        .setModel(AudioTaggingModelConfig.builder().setCED(File(ced, "model.int8.onnx").absolutePath).setNumThreads(2).setDebug(false).build())
        .setLabels(File(ced, "class_labels_indices.csv").absolutePath).setTopK(TAG_TOP_K).build(),
    )
  } catch (t: Throwable) { null }   // sound labels are an extra: without them the words still work

  /** Gives the memory back (the models take about 0.3 to 0.8 GB while loaded). */
  fun release() {
    local?.second?.release(); local = null
    recognizer?.release(); recognizer = null
    vad?.release(); vad = null
    tagger?.release(); tagger = null
  }

  override fun close() = release()

  companion object {
    const val PARAKEET_DIR = "parakeet-tdt-ctc-110m-int8"
    val PARAKEET_FILES = listOf("model.int8.onnx", "tokens.txt")
    const val VAD_FILE = "silero_vad.onnx"
    const val CED_DIR = "ced-mini-int8"
    private const val RATE = 16_000
    private const val VAD_FEED = 512 * 16        // 0.5 s per call
    private const val MIN_SPEECH_SAMPLES = (0.3 * RATE).toInt()
    private const val TAG_SAMPLES = 10 * RATE
    private const val TAG_TOP_K = 5
    private const val TAG_MIN_PROB = 0.15f
    private const val QUEUE_SLOTS = 8

    /**
     * Small decoders sometimes loop on noise ("the the the the..."). Drops text that is faster than anyone speaks (more than 7 words
     * a second) and cuts a word repeated more than 4 times in a row to 4.
     */
    fun clean(raw: String, seconds: Double): String = WordTimes.clean(raw, seconds)
  }
}
