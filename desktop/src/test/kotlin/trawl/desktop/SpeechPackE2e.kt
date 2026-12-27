package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.KindFilter
import com.craneai.findr.engine.LocalSpeech
import com.craneai.findr.engine.QueryLanguage
import com.craneai.findr.engine.SpeechLanguageGate
import com.craneai.findr.engine.SpeechPack
import com.craneai.findr.engine.WordWeightPolicy
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.textOrNull
import com.craneai.findr.search.LocalKeywords
import com.craneai.findr.search.Searcher
import com.craneai.findr.search.VectorIndex
import java.io.File
import java.io.RandomAccessFile
import java.util.Random

/**
 * End-to-end check of a speech pack (the opt-in speech add-on), off the phone, through Trawl's own reading and search code with no port
 * in between: WAV -> [MediaIndexer] -> [MediaProcessor] (the phone's soundtrack step) -> [DesktopAsr] (Silero VAD, Parakeet, then the
 * pack's second read through [LocalSpeech.Router] / [LocalSpeech.readAgain], frame and lateness from its pack.json) -> [LocalSpeech.keep]
 * -> pieces embedded by [DesktopEmbedder] -> the real [IndexStore] and [VectorIndex] -> the real [Searcher] with the keyword table and the
 * word weight, as IndexService searches. Only the decoder is a stand-in: the WAVs are already 16 kHz mono PCM ([WavDecoder]).
 *
 * One run = one test set x one arm (A: no pack, B: with the pack at `pack=`). Arguments are key=value, see [run]. Writes
 * `<set>.<arm>.utterances.jsonl`, `<set>.<arm>.queries.jsonl` (the October harness's fields, so prize-style scoring reads them) and a summary.
 * Queries: 1 and 2 words a person would type, picked from the reference by the October rule (5+ letters, not a stopword, seed 7).
 */
object SpeechPackE2e {
  private const val TOP = 50

  class Utt(val id: String, val secs: Double, val wav: File, val ref: String)

  /** 16 kHz mono 16-bit WAV files, handed over as the PCM a real decoder would give, in 16 KiB pieces. */
  class WavDecoder : MediaDecoder {
    override val name = "wav-e2e"
    private fun data(f: File): Pair<Long, Long> {
      val b = RandomAccessFile(f, "r").use { r -> ByteArray(minOf(r.length(), 4096L).toInt()).also { r.readFully(it) } }
      require(String(b, 0, 4) == "RIFF" && String(b, 8, 4) == "WAVE") { "$f is not a WAV" }
      var p = 12
      while (p + 8 <= b.size) {
        val id = String(b, p, 4)
        val len = (b[p + 4].toLong() and 0xff) or ((b[p + 5].toLong() and 0xff) shl 8) or ((b[p + 6].toLong() and 0xff) shl 16) or ((b[p + 7].toLong() and 0xff) shl 24)
        if (id == "fmt ") {
          val ch = (b[p + 10].toInt() and 0xff) or ((b[p + 11].toInt() and 0xff) shl 8)
          val rate = (b[p + 12].toInt() and 0xff) or ((b[p + 13].toInt() and 0xff) shl 8) or ((b[p + 14].toInt() and 0xff) shl 16)
          val bits = (b[p + 22].toInt() and 0xff) or ((b[p + 23].toInt() and 0xff) shl 8)
          require(rate == 16_000 && ch == 1 && bits == 16) { "$f: need 16 kHz mono 16-bit, got $rate Hz $ch ch $bits bit" }
        } else if (id == "data") return (p + 8L) to minOf(len, f.length() - p - 8)
        p += 8 + len.toInt() + (len.toInt() and 1)
      }
      error("$f has no data chunk")
    }
    override fun probe(file: File) = MediaInfo(data(file).second / 32, hasVideo = false, hasAudio = true)
    override fun frame(file: File, timeMs: Long, maxSide: Int): ByteArray? = null
    override fun audio(file: File, startMs: Long, spanMs: Long, sink: (ByteArray, Int) -> Unit) {
      val (at, len) = data(file)
      RandomAccessFile(file, "r").use { r ->
        var off = minOf(len, startMs * 32)
        val end = minOf(len, (startMs + spanMs) * 32)
        val buf = ByteArray(16_384)
        r.seek(at + off)
        while (off < end) {
          val n = r.read(buf, 0, minOf(buf.size.toLong(), end - off).toInt())
          if (n <= 0) break
          sink(buf, n)
          off += n
        }
      }
    }
    override fun close() = Unit
  }

  /** The app's Router, counting what it is asked and what it picks. */
  class CountingReading(private val inner: LocalSpeech.Reading) : LocalSpeech.Reading {
    var windowsRouted = 0; private set
    var segmentsPicked = 0; private set
    var reads = 0; private set
    override fun route(first: List<com.craneai.findr.core.SpeechSegment>): Set<Int> =
      inner.route(first).also { if (it.isNotEmpty()) { windowsRouted++; segmentsPicked += it.size } }
    override suspend fun beforeEachRead() { reads++; inner.beforeEachRead() }
  }

  /** TSV: id, secs, wav (relative to the manifest's folder), reference. */
  private fun manifest(tsv: File, wavRoot: File, limit: Int): List<Utt> =
    tsv.readLines().filter { it.isNotBlank() }.map { l -> val c = l.split('\t'); Utt(c[0], c[1].toDouble(), File(wavRoot, c[2]), c[3]) }
      .let { if (limit > 0) it.take(limit) else it }

  private val ENGLISH_STOP = ("about above after again against because before being below between both cannot could during each other further " +
    "having their there these they them then than this that those through under until very were what when where which while whose will with would " +
    "your yours from into onto over also been does doing done just more most much must only same should such some than very shall might many " +
    "first second third other another every never always often still since though although however without within among along around across").split(' ').toSet()

  /** English function words plus the 40 words most utterances of the set share (the October harness's data-driven stoplist). */
  fun stopwordsOf(utts: List<Utt>): Set<String> {
    val df = HashMap<String, Int>()
    utts.forEach { u -> u.ref.split(' ').filter { it.isNotEmpty() }.toSet().forEach { df.merge(it, 1, Int::plus) } }
    return ENGLISH_STOP + df.entries.sortedByDescending { it.value }.take(40).map { it.key }
  }

  private val CAND = Regex("^\\p{L}{5,}$")

  fun pickWords(u: Utt, stop: Set<String>, seed: Long): List<String>? {
    val cands = u.ref.split(' ').filter { CAND.matches(it) && it !in stop }.distinct()
    if (cands.isEmpty()) return null
    return cands.shuffled(Random(seed xor u.id.hashCode().toLong())).take(2)
  }

  private fun q(s: String) = buildString {
    append('"'); for (c in s) when { c == '"' -> append("\\\""); c == '\\' -> append("\\\\"); c == '\n' -> append("\\n"); c == '\t' -> append("\\t"); c < ' ' -> append(' '); else -> append(c) }; append('"')
  }
  private fun obj(vararg kv: Pair<String, Any?>) = kv.joinToString(",", "{", "}") { (k, v) ->
    q(k) + ":" + when (v) { null -> "null"; is String -> q(v); is Double -> if (v.isNaN()) "null" else "%.4f".format(java.util.Locale.ROOT, v); else -> v.toString() }
  }

  @JvmStatic fun run(args: Array<String>) {
    val a = args.associate { it.substringBefore('=') to it.substringAfter('=') }
    fun req(k: String) = a[k] ?: error("missing $k=")
    // A: no pack. B: the pack reads the segments the gate drops (shipped rule). C: whole note, every VAD segment of a routed window read
    // by the pack and the English words dropped. D: whole window, all of a routed window's sound read by the pack in pieces of <= wholeMaxS.
    // E: D, and the windows the gate calls English are read by the pack too, its words kept beside the English ones when they look local.
    // F: D keeping ALL the English model's words beside the pack's. G: D keeping the English words the segment rule keeps (sure segments, runs).
    val name = req("name"); val arm = req("arm"); require(arm in setOf("A", "B", "C", "D", "E", "F", "G"))
    val wholeNote = arm in setOf("C", "D", "E", "F", "G")
    val wholeMaxS = if (arm in setOf("D", "E", "F", "G")) a["wholeMaxS"]?.toInt() ?: 30 else 0
    val wholeEnglish = when (arm) { "F" -> LocalSpeech.ENGLISH_ALL; "G" -> LocalSpeech.ENGLISH_SURE; else -> LocalSpeech.ENGLISH_NONE }
    val englishToo = arm == "E"
    val out = File(req("out")).also { it.mkdirs() }
    val threads = a["threads"]?.toInt() ?: 2
    val utts = manifest(File(req("tsv")), File(req("wavroot")), a["limit"]?.toInt() ?: 0)
    val stop = stopwordsOf(utts)
    val gate = SpeechLanguageGate.fromAssets(ClasspathAssets)
    val packDir = if (arm != "A") File(req("pack")) else null
    val pack = packDir?.let { checkNotNull(SpeechPack.read(it)) { "no speech pack in $it" } }
    val tag = "$name.$arm"
    println("[$tag] ${utts.size} utterances, ${"%.1f".format(utts.sumOf { it.secs } / 60)} min, threads=$threads, pack=${pack?.stamp} frame=${pack?.frameMs} ms")

    val modelFile = File(req("model"))
    val embedder = DesktopEmbedder(modelFile, File(req("work"), "litert-cache-$tag"), visionGpu = false).also { it.useThreads(threads); it.warm() }
    val weights = WordWeightPolicy.fromAssets(ClasspathAssets, QueryLanguage(gate.words)) { modelFile.name }
    val keywords = LocalKeywords.fromAssets(ClasspathAssets)
    val indexDir = File(req("work"), "index-$tag").also { it.deleteRecursively() }
    val store = IndexStore.open(indexDir)
    val vectors = VectorIndex()
    val now = System.currentTimeMillis()
    val names = HashMap<String, String>()   // utterance id -> file name in the index (no id or word of the reference in it)
    utts.forEachIndexed { i, u -> names[u.id] = "Voice note %04d.wav".format(i + 1) }
    store.upsertFromCrawl(utts.map { u ->
      CrawlRecord("e2e", Indexer.fnv64(u.id), u.wav.toURI().toString(), "Recordings/", names.getValue(u.id), FileKind.AUDIO, "audio/wav",
        u.wav.length(), now, durationMs = (u.secs * 1000).toLong())
    })

    val router = if (pack != null) CountingReading(LocalSpeech.Router(gate, wholeNote = wholeNote, englishToo = englishToo)) else null
    val asr = DesktopAsr(File(req("speech")), { threads }, packDir = { packDir }, reading = { router }, wholeWindowMaxS = wholeMaxS)
    val decoder = WavDecoder()
    val media = object : MediaEmbedder {
      override val vision = !embedder.textOnly
      override fun image(jpeg: ByteArray) = embedder.image(jpeg)
      override fun document(text: String) = embedder.document(text)
    }
    val processor = MediaProcessor(decoder, media, asr, gate, { null }, File(req("work"), "tmp-$tag"), wholeNote = wholeNote, wholeEnglish = wholeEnglish)
    val indexer = MediaIndexer(store, vectors, decoder, processor)
    val pending = store.nextPending(utts.size + 10, setOf(FileKind.AUDIO), includePartial = true)
    check(pending.size == utts.size) { "queued ${pending.size} of ${utts.size}" }
    val byName = names.entries.associate { (id, n) -> n to id }
    val t0 = System.nanoTime()
    for ((n, p) in pending.withIndex()) {
      indexer.read(p) { true }
      if ((n + 1) % 50 == 0) println("[$tag] ${n + 1}/${utts.size} read in ${"%.0f".format((System.nanoTime() - t0) / 1e9)} s")
    }
    val readSec = (System.nanoTime() - t0) / 1e9
    asr.close()

    // What each voice note became in the index: its transcript text and its detail line.
    val idOfName = store.read { db -> HashMap<String, Long>().also { m -> db.query("SELECT id, name FROM files") { m[it.getText(1)] = it.getLong(0) } } }
    val uttLines = ArrayList<String>()
    val textOf = HashMap<String, String>()
    var notEnglish = 0; var localNotes = 0; var empty = 0
    for (u in utts) {
      val fid = idOfName.getValue(names.getValue(u.id))
      val (detail, state) = store.read { db -> var d: String? = null; var s: String? = null; db.query("SELECT detail, state FROM files WHERE id = ?", fid) { d = it.textOrNull(0); s = it.textOrNull(1) }; d to s }
      val text = store.read { db -> val sb = StringBuilder(); db.query("SELECT x.body FROM segments s JOIN fts x ON x.rowid = s.id WHERE s.file = ? AND s.kind = 'transcript' ORDER BY s.id", fid) { sb.append(it.textOrNull(0) ?: "").append(' ') }; sb.toString().trim() }
      textOf[u.id] = text
      if (detail?.contains(SpeechLanguageGate.NOTE_NOT_ENGLISH) == true) notEnglish++
      if (detail?.contains(SpeechLanguageGate.NOTE_LOCAL) == true) localNotes++
      if (text.isEmpty()) empty++
      uttLines += obj("set" to name, "arm" to arm, "id" to u.id, "secs" to u.secs, "ref" to u.ref, "indexed" to text, "state" to state, "note" to detail)
    }
    File(out, "$tag.utterances.jsonl").writeText(uttLines.joinToString("\n") + "\n")

    val searcher = Searcher(store, vectors, keywords = keywords)
    val qLines = ArrayList<String>()
    val r1 = HashMap<Int, IntArray>()   // words -> (queries, first, top5)
    for (u in utts) {
      val words = pickWords(u, stop, 7L) ?: continue
      for (w in buildList { add(words.take(1)); if (words.size >= 2) add(words) }) {
        val query = w.joinToString(" ")
        val qv = embedder.query(LocalKeywords.embedText(query, keywords))
        val res = searcher.search(query, qv, KindFilter.ALL, TOP, prefixLast = true, wordWeight = weights.meaningWeight(query, qv))
        val rank = res.hits.map { it.file.name }.indexOf(names.getValue(u.id)).let { if (it < 0) null else it + 1 }
        val t = r1.getOrPut(w.size) { IntArray(3) }
        t[0]++; if (rank == 1) t[1]++; if (rank != null && rank <= 5) t[2]++
        qLines += obj("set" to name, "arm" to arm, "id" to u.id, "mode" to "words+meaning", "query" to query, "nwords" to w.size,
          "rank" to rank, "top1IsTarget" to (rank == 1), "top1" to res.hits.firstOrNull()?.file?.name?.let { byName[it] }, "hits" to res.hits.size,
          "wordsInIndexedText" to w.count { x -> textOf.getValue(u.id).split(' ').any { it == x } })
      }
    }
    File(out, "$tag.queries.jsonl").writeText(qLines.joinToString("\n") + "\n")
    val minutes = utts.sumOf { it.secs } / 60
    val summary = buildString {
      append("{\n")
      append("  \"set\": ${q(name)}, \"arm\": ${q(arm)}, \"pack\": ${pack?.stamp?.let(::q) ?: "null"}, \"frameMs\": ${pack?.frameMs}, \"pool\": ${utts.size},\n")
      append("  \"audioMin\": ${"%.2f".format(java.util.Locale.ROOT, minutes)}, \"readSec\": ${"%.1f".format(java.util.Locale.ROOT, readSec)}, \"threads\": $threads,\n")
      append("  \"notEnglishNotes\": $notEnglish, \"readAgainNotes\": $localNotes, \"emptyNotes\": $empty,\n")
      append("  \"windowsRouted\": ${router?.windowsRouted ?: 0}, \"segmentsPicked\": ${router?.segmentsPicked ?: 0}, \"packReads\": ${asr.packReads},\n")
      append("  \"englishToo\": $englishToo, \"wholeNote\": $wholeNote, \"wholeMaxS\": $wholeMaxS, \"packReadSec\": ${"%.1f".format(java.util.Locale.ROOT, asr.packReadNs / 1e9)}, \"packAudioMin\": ${"%.2f".format(java.util.Locale.ROOT, asr.packAudioSamples / 16000.0 / 60)},\n")
      append("  \"packSecPerAudioMin\": ${"%.2f".format(java.util.Locale.ROOT, asr.packReadNs / 1e9 / minutes)}, \"packRtfOnItsAudio\": ${"%.4f".format(java.util.Locale.ROOT, if (asr.packAudioSamples > 0) asr.packReadNs / 1e9 / (asr.packAudioSamples / 16000.0) else 0.0)},\n")
      for ((nw, t) in r1.toSortedMap()) append("  \"words+meaning/${nw}w\": {\"queries\": ${t[0]}, \"first\": ${"%.4f".format(java.util.Locale.ROOT, t[1].toDouble() / t[0])}, \"top5\": ${"%.4f".format(java.util.Locale.ROOT, t[2].toDouble() / t[0])}},\n")
      append("  \"done\": true\n}\n")
    }
    File(out, "$tag.summary.json").writeText(summary)
    print(summary)
    println("[$tag] DONE")
    store.close(); embedder.close()
  }
}

fun main(args: Array<String>) = SpeechPackE2e.run(args)
