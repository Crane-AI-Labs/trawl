package trawl.desktop

import com.craneai.findr.core.AudioTranscript
import com.craneai.findr.core.SpeechSegment
import com.craneai.findr.core.SpokenWord
import com.craneai.findr.core.WordTimes
import com.craneai.findr.engine.AsrModelFile
import com.craneai.findr.engine.SpeechLanguageGate
import com.craneai.findr.engine.TranscriptPieces
import com.craneai.findr.engine.TranscriptText
import com.craneai.findr.index.IndexStore
import com.craneai.findr.search.LocalStopwords
import java.io.File
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/**
 * The 5 signed East African speech language packs from `models-v1` (`trawl-speech-{lg,sw,nyn,ach,xog}.zip`),
 * pinned byte-for-byte with the exact same sizes and SHA-256 digests as Android's `SpeechPacks.kt`.
 *
 * Each pack installs under `models/speech-<lang>/` and provides a second-pass sherpa-onnx FastConformer CTC
 * recogniser (`OfflineNemoEncDecCtcModelConfig`) for non-English voice notes and videos.
 */
object DesktopSpeechPacks {
  const val SPEECH_LG = "speech-lg"
  const val SPEECH_SW = "speech-sw"
  const val SPEECH_NYN = "speech-nyn"
  const val SPEECH_ACH = "speech-ach"
  const val SPEECH_XOG = "speech-xog"

  class Entry(
    val id: String,
    val language: String,
    val dir: String,
    val folderName: String,
    val nameKey: String,
    val benefitKey: String,
    val beta: Boolean = false,
    val files: List<AsrModelFile>,
  ) {
    val sizeBytes: Long get() = files.sumOf { it.size }
    val archive: Regex = Regex("""(?:findr|trawl)-speech-${Regex.escape(language)}.*\.zip""", RegexOption.IGNORE_CASE)
  }

  /** Luganda: `lg-student` @ 2026112201, CC-BY-SA-4.0. */
  val lg = Entry(
    id = SPEECH_LG,
    language = "lg",
    dir = "speech-lg",
    folderName = "trawl-speech-lg",
    nameKey = "addon_speech_lg_name",
    benefitKey = "addon_speech_lg_benefit",
    files = listOf(
      AsrModelFile("pack.json", 656, "3fb3639f460dda7f6b39f7428e4fdc80f1a2104c916a2be3c63c7717395cc296"),
      AsrModelFile("model.int8.onnx", 131_387_952, "cb7299ae30fa9c0ca36b3f607ed85cc3e543512fa8e132e72f635bf4ff5ca464"),
      AsrModelFile("tokens.txt", 4_537, "a5cd0c3625be3cfc0ac53e8ae21c28e2b0492a44766b4db0787ff017ce4a693a"),
      AsrModelFile("NOTICE.md", 1_864, "ca1cc6471b1d269b8a0cf948e459918f5545d9ad1a88bfeae155f4a2d3e3c3bd"),
      AsrModelFile("MODEL_CARD.md", 2_839, "bf7db3127b41f976b26920483590b4844f9d7cad6b6d5b3ce117faf918d588db"),
      AsrModelFile("licences/WaxalNLP_README.md", 36_256, "60b3ffe00b11d23790e3176d42500f7ea83d8e6e663adef9f560ff438f5c475e"),
      AsrModelFile("licences/fsicoli_cv17_README.md", 4_472, "5d7f13a790c3f4de73ec28608570d7a4619bce675f37bdd42af47dfa6bfb0281"),
      AsrModelFile("licences/nvidia_parakeet-tdt_ctc-110m_README.md", 10_120, "b3b64ddb87cc162ebba6f1cbdc5770d036615c845703622a12a2eb1c6792114a"),
    ),
  )

  /** Swahili: `sw-student` @ 2026112201, CC-BY-4.0. */
  val sw = Entry(
    id = SPEECH_SW,
    language = "sw",
    dir = "speech-sw",
    folderName = "trawl-speech-sw",
    nameKey = "addon_speech_sw_name",
    benefitKey = "addon_speech_sw_benefit",
    files = listOf(
      AsrModelFile("pack.json", 661, "95e261f2ad3d56560d9fefcd5c704f77e4118657fee7d51dbf3ce2cb5011c01b"),
      AsrModelFile("model.int8.onnx", 131_387_883, "120cce74bfb41ace7ef901b260b97a3b25feafccb0d0f78231bb8c960a45a5df"),
      AsrModelFile("tokens.txt", 4_760, "9b4e26d9339334918c0e8f641f3b985a4fa441e49147ffca0f9f6e38094f3224"),
      AsrModelFile("NOTICE.md", 1_448, "5c7ac6282a0fa6e4cd290c33579d2986b6adac4f118371dbbf3bb2a3e634f937"),
      AsrModelFile("MODEL_CARD.md", 2_207, "49d80d909a3a9876d40c7fd7a31efe8bc1d308550b6da2a5b11c257fc3efea11"),
      AsrModelFile("licences/fsicoli_cv17_README.md", 4_472, "5d7f13a790c3f4de73ec28608570d7a4619bce675f37bdd42af47dfa6bfb0281"),
      AsrModelFile("licences/nvidia_parakeet-tdt_ctc-110m_README.md", 10_120, "b3b64ddb87cc162ebba6f1cbdc5770d036615c845703622a12a2eb1c6792114a"),
    ),
  )

  /** Runyankore: `nyn-student` @ 2026112201, CC-BY-SA-4.0. */
  val nyn = Entry(
    id = SPEECH_NYN,
    language = "nyn",
    dir = "speech-nyn",
    folderName = "trawl-speech-nyn",
    nameKey = "addon_speech_nyn_name",
    benefitKey = "addon_speech_nyn_benefit",
    files = listOf(
      AsrModelFile("pack.json", 676, "33a285334f3223b597e69bd95278d531027df532395dc51a965da549b52b41c8"),
      AsrModelFile("model.int8.onnx", 131_255_844, "90e7b8183b1972d96b1f03c6969ef7c652c38709a993b4c68a4435a7d7966846"),
      AsrModelFile("tokens.txt", 2_065, "864638bd98ef0b912aaadde1dfba512e2cac166506452ebbe9a5af17de328fac"),
      AsrModelFile("NOTICE.md", 1_614, "444bbd2901bcb1ae6f1b1386616177e4cdceaa5aa0a24a7eaf3662ad3f1db8c6"),
      AsrModelFile("MODEL_CARD.md", 2_106, "ef927de91f949ad234879770732175d9b3d7dd971b108da42905a21cd87f2fcf"),
      AsrModelFile("licences/WaxalNLP_README.md", 36_256, "60b3ffe00b11d23790e3176d42500f7ea83d8e6e663adef9f560ff438f5c475e"),
      AsrModelFile("licences/nvidia_parakeet-tdt_ctc-110m_README.md", 10_120, "b3b64ddb87cc162ebba6f1cbdc5770d036615c845703622a12a2eb1c6792114a"),
    ),
  )

  /** Acholi: `ach-student` @ 2026112201, CC-BY-SA-4.0. */
  val ach = Entry(
    id = SPEECH_ACH,
    language = "ach",
    dir = "speech-ach",
    folderName = "trawl-speech-ach",
    nameKey = "addon_speech_ach_name",
    benefitKey = "addon_speech_ach_benefit",
    files = listOf(
      AsrModelFile("pack.json", 670, "3ae3cc71f2719c312c81eac5d3674094fa4bdbe163626b53620ae98f137a2094"),
      AsrModelFile("model.int8.onnx", 131_255_845, "0281ac8587a5a8e7287ca40ad6d1623541f8b9522060187d5fd4e2e92568bd3c"),
      AsrModelFile("tokens.txt", 2_170, "54db1d03e089f8ac4f5c64661a8959800cc9523b81fc0ada8cbdeb188cba19d8"),
      AsrModelFile("NOTICE.md", 1_580, "adc5f32970bea868838a6d269f2455187fdda578da9a8653e1dfbe7b518625e0"),
      AsrModelFile("MODEL_CARD.md", 2_178, "5de03e53f1c76a6c17290b32c108e95fc723f37b44893e665ea3990cc4873c18"),
      AsrModelFile("licences/WaxalNLP_README.md", 36_256, "60b3ffe00b11d23790e3176d42500f7ea83d8e6e663adef9f560ff438f5c475e"),
      AsrModelFile("licences/nvidia_parakeet-tdt_ctc-110m_README.md", 10_120, "b3b64ddb87cc162ebba6f1cbdc5770d036615c845703622a12a2eb1c6792114a"),
    ),
  )

  /** Lusoga: `xog-student` @ 2026112201, CC-BY-SA-4.0 (Beta). */
  val xog = Entry(
    id = SPEECH_XOG,
    language = "xog",
    dir = "speech-xog",
    folderName = "trawl-speech-xog",
    nameKey = "addon_speech_xog_name",
    benefitKey = "addon_speech_xog_benefit",
    beta = true,
    files = listOf(
      AsrModelFile("pack.json", 672, "686a65cfb17eed1bf02a7e72299bf872b04b3e95a6dbf7cabb2224ed4840581a"),
      AsrModelFile("model.int8.onnx", 131_255_844, "9b37d6926e8d6c85b1ea847e5fc669679a11bc8dcef98bfec3f8c5af2d210835"),
      AsrModelFile("tokens.txt", 2_138, "a2ec711961200e684acc26ae4c03a58ee446eaf514969ad5d3796e211235fa38"),
      AsrModelFile("NOTICE.md", 1_585, "efeac82a1948695fcf0ebfca7194978d5bd31b45f30ceb52edd5ab15a2b17bb6"),
      AsrModelFile("MODEL_CARD.md", 2_059, "11dca1ae28febb272dd2d2b4d943b6f846c5267bc6670434b54786c36f4ff14c"),
      AsrModelFile("licences/WaxalNLP_README.md", 36_256, "60b3ffe00b11d23790e3176d42500f7ea83d8e6e663adef9f560ff438f5c475e"),
      AsrModelFile("licences/nvidia_parakeet-tdt_ctc-110m_README.md", 10_120, "b3b64ddb87cc162ebba6f1cbdc5770d036615c845703622a12a2eb1c6792114a"),
    ),
  )

  val all: List<Entry> = listOf(lg, sw, nyn, ach, xog)
  val IDS: Set<String> = all.map { it.id }.toSet()

  fun byId(id: String?): Entry? = all.firstOrNull { it.id == id }
  fun dirOf(modelsDir: File, id: String?): File? = byId(id)?.let { File(modelsDir, it.dir) }
}

/** Parsed metadata from an installed speech language pack's `pack.json`. */
class DesktopSpeechPack(
  val id: String,
  val version: Long,
  val language: String,
  val languageName: String,
  val frameMs: Long,
  val lateBiasMs: Long,
  val sampleRate: Int,
  val licence: String,
  val model: String,
  val tokens: String,
) {
  /** Transcript catch-up stamp: `<pack_id>@<pack_version>`, e.g. `lg-student@2026112201`. */
  val stamp: String get() = "$id@$version"

  companion object {
    const val FILE = "pack.json"
    private val ID = Regex("[a-z0-9][a-z0-9-]{0,63}")

    fun parse(json: String): DesktopSpeechPack {
      val o = JSONObject(json)
      val id = o.optString("pack_id")
      require(ID.matches(id)) { "pack_id '$id' is not a pack name" }
      val version = o.optLong("pack_version", -1)
      require(version > 0) { "pack_version missing" }
      val frameMs = o.optLong("frame_ms", -1)
      require(frameMs in 1..1000) { "frame_ms missing or out of range" }
      val rate = o.optInt("sample_rate", 16_000)
      require(rate == 16_000) { "sample_rate $rate: the recognisers are fed 16 kHz" }
      val files = o.optJSONObject("files")
      fun file(name: String): String {
        require(files == null || files.has(name)) { "pack.json does not list $name" }
        return name
      }
      return DesktopSpeechPack(
        id = id,
        version = version,
        language = o.optString("language"),
        languageName = o.optString("language_name"),
        frameMs = frameMs,
        lateBiasMs = o.optLong("late_bias_ms", WordTimes.LATE_BIAS_MS),
        sampleRate = rate,
        licence = o.optString("licence"),
        model = file("model.int8.onnx"),
        tokens = file("tokens.txt"),
      )
    }

    /** The pack installed in [dir], or null when `pack.json` or its ONNX/tokens files are missing or unreadable. */
    fun read(dir: File): DesktopSpeechPack? = try {
      val p = parse(File(dir, FILE).readText())
      p.takeIf { File(dir, it.model).isFile && File(dir, it.tokens).isFile }
    } catch (_: Exception) {
      null
    }
  }
}

/** Word timestamp mapping supporting per-pack `frameMs` and `lateBiasMs` from `pack.json`. */
object DesktopWordTimes {
  fun fromTokens(
    tokens: List<String>,
    timestamps: FloatArray,
    seconds: Double,
    baseMs: Long,
    frameMs: Long = WordTimes.FRAME_MS,
    lateBiasMs: Long = WordTimes.LATE_BIAS_MS,
  ): List<SpokenWord> {
    if (tokens.isEmpty() || tokens.size != timestamps.size) return emptyList()
    val texts = ArrayList<String>()
    val starts = ArrayList<Long>()
    val lasts = ArrayList<Long>()
    val sb = StringBuilder()
    for (i in tokens.indices) {
      val piece = tokens[i].replace('▁', ' ')
      if (piece.isBlank()) continue
      val ms = ((timestamps[i] * 1000f).toLong() - lateBiasMs).coerceAtLeast(0)
      if (sb.isEmpty() || piece[0].isWhitespace()) {
        if (sb.isNotEmpty()) texts += sb.toString()
        sb.setLength(0)
        starts += ms
        lasts += ms
      } else lasts[lasts.size - 1] = ms
      sb.append(piece.trim())
    }
    if (sb.isNotEmpty()) texts += sb.toString()
    val limit = (seconds * 1000).toLong()
    return texts.indices.map { i ->
      val next = if (i + 1 < texts.size) starts[i + 1] else limit
      val end = minOf(lasts[i] + frameMs, maxOf(next, starts[i]))
      SpokenWord(texts[i], baseMs + starts[i], baseMs + end)
    }
  }

  fun forText(
    text: String,
    tokens: List<String>,
    timestamps: FloatArray,
    seconds: Double,
    baseMs: Long,
    frameMs: Long = WordTimes.FRAME_MS,
    lateBiasMs: Long = WordTimes.LATE_BIAS_MS,
  ): List<SpokenWord> {
    if (text.isEmpty()) return emptyList()
    val words = WordTimes.clean(fromTokens(tokens, timestamps, seconds, baseMs, frameMs, lateBiasMs), seconds) { it.text }
    return if (words.joinToString(" ") { it.text } == text) words else emptyList()
  }
}

/** One first-pass segment paired with its optional second-pass speech-pack reading. */
class LocalSpeechSegment(val base: SpeechSegment, val local: SpeechSegment? = null)

/** Audio transcript extended with optional second-pass speech-pack readings and the pack stamp that produced them. */
class DesktopTranscript(
  val transcript: AudioTranscript,
  val segments: List<LocalSpeechSegment> = transcript.speech.map { LocalSpeechSegment(it) },
  val packStamp: String? = null,
)

/**
 * Pure-JVM second-pass local-speech routing and merging rules for Desktop, mirroring Android's `LocalSpeech.kt` (arm G):
 * English windows stay 100% unchanged; non-English spoken windows are re-read with the active speech pack and merged
 * alongside any sure-English segments/runs.
 */
object DesktopLocalSpeech {
  const val SURE_ENGLISH_WORDS = 5
  const val MIN_WORDS = 2
  const val MIN_WORDS_PER_SECOND = 0.4
  const val MIN_DISTINCT = 0.5
  const val WHOLE_NOTE = true
  const val WHOLE_WINDOW_MAX_S = 30
  const val ENGLISH_TOO = false
  const val ENGLISH_NONE = 0
  const val ENGLISH_ALL = 1
  const val ENGLISH_SURE = 2
  const val WHOLE_ENGLISH = ENGLISH_SURE
  const val LOCAL_MIN_HITS = 2
  const val LOCAL_MIN_SHARE = 0.15
  const val NOTE_LOCAL = "local speech pack"

  fun keepsFirstReading(v: SpeechLanguageGate.Verdict): Boolean = v.english && v.wordCount >= SURE_ENGLISH_WORDS

  fun accept(read: SpeechSegment): Boolean {
    val words = read.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.size < MIN_WORDS) return false
    val seconds = maxOf((read.endMs - read.startMs) / 1000.0, 0.5)
    if (words.size / seconds < MIN_WORDS_PER_SECOND) return false
    return words.map { it.lowercase() }.toSet().size.toDouble() / words.size >= MIN_DISTINCT
  }

  fun looksLocal(text: String): Boolean {
    val words = SpeechLanguageGate.tokens(text)
    if (words.isEmpty()) return false
    val hits = words.count { it in LocalStopwords.WORDS }
    return hits >= LOCAL_MIN_HITS && hits.toDouble() / words.size >= LOCAL_MIN_SHARE
  }

  interface Reading {
    fun route(first: List<SpeechSegment>): Set<Int>
    suspend fun beforeEachRead() {}
  }

  class Router(
    private val gate: SpeechLanguageGate,
    private val wholeNote: Boolean = WHOLE_NOTE,
    private val englishToo: Boolean = ENGLISH_TOO,
    private val before: suspend () -> Unit = {},
  ) : Reading {
    override fun route(first: List<SpeechSegment>): Set<Int> {
      val spoken = first.indices.filter { !first[it].sung }
      if (spoken.isEmpty()) return emptySet()
      if (gate.judge(spoken.joinToString(" ") { first[it].text }).english) {
        return if (englishToo && spoken.any { first[it].text.isNotBlank() }) spoken.toSet() else emptySet()
      }
      if (wholeNote) return spoken.toSet()
      return spoken.filter { i -> !keepsFirstReading(gate.judge(first[i].text)) }.toSet()
    }

    override suspend fun beforeEachRead() = before()
  }

  suspend fun readAgain(
    speech: List<SpeechSegment>,
    reading: Reading,
    read: suspend (Int, SpeechSegment) -> SpeechSegment?,
  ): List<LocalSpeechSegment> {
    val picked = reading.route(speech)
    if (picked.isEmpty()) return speech.filter { it.text.isNotBlank() }.map { LocalSpeechSegment(it) }
    val out = ArrayList<LocalSpeechSegment>(speech.size)
    for ((i, s) in speech.withIndex()) {
      var local: SpeechSegment? = null
      if (i in picked) {
        kotlin.coroutines.coroutineContext.ensureActive()
        reading.beforeEachRead()
        local = read(i, s)?.takeIf { it.text.isNotBlank() }
      }
      if (s.text.isNotBlank() || local != null) out += LocalSpeechSegment(s, local)
    }
    return out
  }

  class Merged(val timed: List<SpeechSegment>, val englishRuns: String, val localSegments: Int)

  fun merge(spoken: List<LocalSpeechSegment>, gate: SpeechLanguageGate): Merged {
    val timed = ArrayList<SpeechSegment>()
    val runs = StringBuilder()
    var kept = 0
    fun addRuns(r: String) {
      if (r.isEmpty()) return
      if (runs.isNotEmpty()) runs.append(' ')
      runs.append(r)
    }
    for (entry in spoken) {
      val v = gate.judge(entry.base.text)
      val local = entry.local
      when {
        keepsFirstReading(v) -> timed += entry.base
        local != null && accept(local) -> { timed += local; kept++; addRuns(v.partial) }
        else -> addRuns(v.partial)
      }
    }
    return Merged(timed, runs.toString(), kept)
  }

  fun wholeMerge(spoken: List<LocalSpeechSegment>, gate: SpeechLanguageGate? = null, english: Int = ENGLISH_NONE): Merged {
    val pack = spoken.mapNotNull { entry -> entry.local?.takeIf { it.text.isNotBlank() } }
    val first = spoken.map { it.base }.filter { it.text.isNotBlank() }
    val runs = StringBuilder()
    val kept = when {
      english == ENGLISH_ALL -> first
      english == ENGLISH_SURE && gate != null -> first.filter { s ->
        val v = gate.judge(s.text)
        keepsFirstReading(v).also { sure ->
          if (!sure && v.partial.isNotEmpty()) {
            if (runs.isNotEmpty()) runs.append(' ')
            runs.append(v.partial)
          }
        }
      }
      else -> emptyList()
    }
    return Merged((pack + kept).sortedBy { it.startMs }, runs.toString(), pack.size)
  }

  class Kept(val verdict: SpeechLanguageGate.Verdict, val speech: List<TranscriptText>, val localKept: Int?)

  fun keep(
    dt: DesktopTranscript,
    gate: SpeechLanguageGate,
    wholeNote: Boolean = WHOLE_NOTE,
    english: Int = WHOLE_ENGLISH,
  ): Kept {
    if (dt.segments.none { it.local != null }) {
      val plain = gate.keep(dt.transcript)
      return Kept(plain.verdict, plain.speech, null)
    }
    val spoken = dt.segments.filterNot { it.base.sung }
    val sung = dt.segments.filter { it.base.sung }.map { it.base }
    if (gate.judge(spoken.joinToString(" ") { it.base.text }).english) {
      val plain = gate.keep(AudioTranscript(dt.segments.map { it.base }.filter { it.text.isNotBlank() }, dt.transcript.sounds, dt.transcript.seconds))
      val pack = spoken.mapNotNull { entry -> entry.local?.takeIf { it.text.isNotBlank() } }
      if (!looksLocal(pack.joinToString(" ") { it.text })) return Kept(plain.verdict, plain.speech, 0)
      return Kept(plain.verdict, plain.speech + TranscriptPieces.speech(AudioTranscript(pack, emptyList(), dt.transcript.seconds)), pack.size)
    }
    val merged = if (wholeNote) wholeMerge(spoken, gate, english) else merge(spoken, gate)
    val pieces = TranscriptPieces.speech(AudioTranscript(merged.timed, emptyList(), dt.transcript.seconds)) + TranscriptPieces.ofText(merged.englishRuns)
    val vp = gate.judge(spoken.joinToString(" ") { it.base.text })
    if (sung.isEmpty()) return Kept(vp, pieces, merged.localSegments)
    val sungKept = gate.keep(AudioTranscript(sung, emptyList(), dt.transcript.seconds))
    val vs = sungKept.verdict
    val n = vp.wordCount + vs.wordCount
    val share = if (n == 0) 0.0 else (vp.share * vp.wordCount + vs.share * vs.wordCount) / n
    return Kept(SpeechLanguageGate.Verdict(share, n, vp.english && vs.english), pieces + sungKept.speech, merged.localSegments)
  }

  /** Formats the index-detail line, preserving `speech not English` and recording the pack stamp for catch-up tracking. */
  fun note(v: SpeechLanguageGate.Verdict, speechPieces: Int, localKept: Int?, packStamp: String?): String {
    val stampTag = packStamp?.let { " ${DesktopSpeechCatchUp.stampTag(it)}" }.orEmpty()
    if (v.english) return "$speechPieces speech pieces"
    val head = "${SpeechLanguageGate.NOTE_NOT_ENGLISH} (${Math.round(v.share * 100)}% common words)"
    return when {
      localKept != null && localKept > 0 -> "$head: $NOTE_LOCAL ($speechPieces pieces)$stampTag"
      speechPieces > 0 -> "$head: kept its English parts ($speechPieces pieces)$stampTag"
      else -> "$head: transcript dropped$stampTag"
    }
  }
}

/**
 * Re-queues previously understood non-English audio and video files when a speech language pack is installed,
 * switched, or upgraded to a newer `pack_version`. English files and files already read with [stamp] stay untouched.
 */
object DesktopSpeechCatchUp {
  fun stampTag(stamp: String): String = "[$stamp]"

  fun requeue(store: IndexStore, stamp: String): Int = store.write { db ->
    val tag = stampTag(stamp)
    val where = "kind IN ('AUDIO', 'VIDEO') AND state = 'understood' AND " +
      "detail LIKE '%${SpeechLanguageGate.NOTE_NOT_ENGLISH}%' AND " +
      "(detail IS NULL OR detail NOT LIKE ?)"
    val pattern = "%$tag%"
    val n = (db.long("SELECT COUNT(*) FROM files WHERE $where", pattern) ?: 0L).toInt()
    if (n > 0) db.run("UPDATE files SET state = 'searchable', detail = NULL WHERE $where", pattern)
    n
  }
}
