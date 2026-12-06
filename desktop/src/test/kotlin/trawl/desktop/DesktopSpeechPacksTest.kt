package trawl.desktop

import com.craneai.findr.core.AudioTranscript
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.SpeechSegment
import com.craneai.findr.engine.SpeechLanguageGate
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.SegmentKind
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import java.nio.file.Files
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import trawl.desktop.privacy.PackChoices

class DesktopSpeechPacksTest {
  private class TestChoices : PackChoices {
    val declined = HashSet<String>()
    override fun declined(id: String) = id in declined
    override fun setDeclined(id: String, declined: Boolean) {
      if (declined) this.declined += id else this.declined -= id
    }
  }

  @Test fun `catalog includes all 5 East African speech packs with exact manifests and archive regexes`() {
    assertEquals(
      listOf("speech-lg", "speech-sw", "speech-nyn", "speech-ach", "speech-xog"),
      AddOnCatalog.speechLanguagePacks.map { it.id },
    )
    assertEquals(
      listOf("lg", "sw", "nyn", "ach", "xog"),
      AddOnCatalog.speechLanguagePacks.map { it.languageCode },
    )
    for (def in AddOnCatalog.speechLanguagePacks) {
      assertTrue(def.available, "${def.id} should be installable on desktop")
      assertTrue(def.isSpeechLanguagePack, "${def.id} should be flagged as speech language pack")
      assertFalse(def.bundled, "${def.id} is opt-in, not bundled")
      val files = assertNotNull(def.files)
      assertTrue(files.manifest.any { it.path == "pack.json" })
      assertTrue(files.manifest.any { it.path == "model.int8.onnx" })
      assertTrue(files.manifest.any { it.path == "tokens.txt" })
      assertTrue(def.sizeBytes > 130_000_000L, "${def.id} size=${def.sizeBytes}")
      assertTrue(files.archive.matches("trawl-speech-${def.languageCode}.zip"))
      assertTrue(files.archive.matches("trawl-speech-${def.languageCode} (1).zip"))
      assertTrue(files.archive.matches("findr-speech-${def.languageCode}.zip"))
      assertFalse(files.archive.matches("trawl-models.zip"))
    }
    assertTrue(AddOnCatalog.speechXog.beta, "Lusoga pack is marked beta")
    assertFalse(AddOnCatalog.speechLg.beta)
    // Optional regional speech packs do not crowd first-run onboarding.
    val firstRun = AddOnOffer.idsAtFirstRun(AddOnCatalog.all, emptyMap())
    for (sp in AddOnCatalog.speechLanguagePacks) assertFalse(sp.id in firstRun, "${sp.id} should stay in Settings")
  }

  @Test fun `pack json parser validates fields and produces catch-up stamp`() {
    val json = """
      {
        "pack_id": "lg-student",
        "pack_version": 2026112201,
        "language": "lg",
        "language_name": "Luganda",
        "frame_ms": 80,
        "sample_rate": 16000,
        "licence": "CC-BY-SA-4.0",
        "files": {
          "model.int8.onnx": {"bytes": 131387952},
          "tokens.txt": {"bytes": 4537}
        }
      }
    """.trimIndent()
    val pack = DesktopSpeechPack.parse(json)
    assertEquals("lg-student@2026112201", pack.stamp)
    assertEquals("lg", pack.language)
    assertEquals("Luganda", pack.languageName)
    assertEquals(80L, pack.frameMs)
    assertEquals(16_000, pack.sampleRate)

    assertFailsWith<IllegalArgumentException> { DesktopSpeechPack.parse("""{"pack_id":"BAD!","pack_version":1,"frame_ms":80}""") }
    assertFailsWith<IllegalArgumentException> { DesktopSpeechPack.parse("""{"pack_id":"lg-student","frame_ms":80}""") }
    assertFailsWith<IllegalArgumentException> { DesktopSpeechPack.parse("""{"pack_id":"lg-student","pack_version":1,"frame_ms":0}""") }
    assertFailsWith<IllegalArgumentException> { DesktopSpeechPack.parse("""{"pack_id":"lg-student","pack_version":1,"frame_ms":80,"sample_rate":8000}""") }
  }

  @Test fun `local speech router leaves English untouched and merges local readings for non-English`() {
    val gate = SpeechLanguageGate.fromAssets(ClasspathAssets)
    val router = DesktopLocalSpeech.Router(gate)

    val english = listOf(SpeechSegment(0L, 4_000L, "Please pick up the passport renewal from the office before noon"))
    assertTrue(router.route(english).isEmpty(), "English windows must never trigger a second pass")

    val lugandaJunk = listOf(SpeechSegment(0L, 4_000L, "kabaaka zzz qqq xvx mmm"))
    assertEquals(setOf(0), router.route(lugandaJunk), "Non-English spoken windows must route to the speech pack")

    val localSeg = SpeechSegment(0L, 4_000L, "oli otya mukwano tugende mu katale e kampala")
    val dt = DesktopTranscript(
      transcript = AudioTranscript(listOf(lugandaJunk[0]), emptyList(), 4.0),
      segments = listOf(LocalSpeechSegment(lugandaJunk[0], local = localSeg)),
      packStamp = "lg-student@2026112201",
    )
    val kept = DesktopLocalSpeech.keep(dt, gate)
    assertEquals(1, kept.localKept)
    assertTrue(kept.speech.any { it.text.contains("mukwano") && it.text.contains("kampala") })
    val detail = DesktopLocalSpeech.note(kept.verdict, kept.speech.size, kept.localKept, dt.packStamp)
    assertTrue(detail.contains(SpeechLanguageGate.NOTE_NOT_ENGLISH))
    assertTrue(detail.contains(DesktopLocalSpeech.NOTE_LOCAL))
    assertTrue(detail.contains("[lg-student@2026112201]"))
  }

  @Test fun `speech pack catch-up requeues only non-English media without active pack stamp`() {
    val dir = Files.createTempDirectory("trawl-catchup").toFile()
    try {
      val store = IndexStore.open(dir)
      try {
        val now = System.currentTimeMillis()
        store.upsertFromCrawl(
          listOf(
            CrawlRecord("v", 1L, "file:///en.wav", "Rec/", "en.wav", FileKind.AUDIO, "audio/wav", 1000L, now, durationMs = 5000L),
            CrawlRecord("v", 2L, "file:///lg_old.wav", "Rec/", "lg_old.wav", FileKind.AUDIO, "audio/wav", 1000L, now, durationMs = 5000L),
            CrawlRecord("v", 3L, "file:///lg_sw.mp4", "Vid/", "lg_sw.mp4", FileKind.VIDEO, "video/mp4", 1000L, now, durationMs = 5000L),
            CrawlRecord("v", 4L, "file:///lg_done.wav", "Rec/", "lg_done.wav", FileKind.AUDIO, "audio/wav", 1000L, now, durationMs = 5000L),
          ),
        )
        val ids = HashMap<String, Long>()
        store.read { db -> db.query("SELECT id, name FROM files") { ids[it.getText(1)] = it.getLong(0) } }
        store.setState(ids.getValue("en.wav"), FileState.UNDERSTOOD, "2 speech pieces (speech 0.3 s text 0.1 s)")
        store.setState(ids.getValue("lg_old.wav"), FileState.UNDERSTOOD, "speech not English (12% common words): transcript dropped")
        store.setState(ids.getValue("lg_sw.mp4"), FileState.UNDERSTOOD, "speech not English (8% common words): local speech pack (1 pieces) [sw-student@2026112201]")
        store.setState(ids.getValue("lg_done.wav"), FileState.UNDERSTOOD, "speech not English (5% common words): local speech pack (1 pieces) [lg-student@2026112201]")

        val queued = DesktopSpeechCatchUp.requeue(store, "lg-student@2026112201")
        assertEquals(2, queued)
        assertEquals(FileState.UNDERSTOOD, store.stateOf(ids.getValue("en.wav"))?.first)
        assertEquals(FileState.SEARCHABLE, store.stateOf(ids.getValue("lg_old.wav"))?.first)
        assertEquals(FileState.SEARCHABLE, store.stateOf(ids.getValue("lg_sw.mp4"))?.first)
        assertEquals(FileState.UNDERSTOOD, store.stateOf(ids.getValue("lg_done.wav"))?.first)
        assertEquals(0, DesktopSpeechCatchUp.requeue(store, "lg-student@2026112201"), "idempotent second call")
      } finally {
        store.close()
      }
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test fun `MediaProcessor indexes second-pass local speech segments and stamps detail`() {
    val tmp = Files.createTempDirectory("trawl-mp-speech").toFile()
    try {
      val fakeWav = File(tmp, "note.wav").apply { writeBytes(ByteArray(64)) }
      val decoder = object : MediaDecoder {
        override val name = "fake"
        override fun probe(file: File) = MediaInfo(4_000L, hasVideo = false, hasAudio = true)
        override fun frame(file: File, timeMs: Long, maxSide: Int): ByteArray? = null
        override fun audio(file: File, startMs: Long, spanMs: Long, sink: (ByteArray, Int) -> Unit) = Unit
        override fun close() = Unit
      }
      val embedder = object : MediaEmbedder {
        override fun image(jpeg: ByteArray) = FloatArray(4) { 0.5f }
        override fun document(text: String) = FloatArray(4) { 0.5f }
      }
      val transcriber = object : Transcriber {
        override fun available() = true
        override fun transcribe(decoder: MediaDecoder, file: File, startMs: Long, spanMs: Long, stop: () -> Boolean) =
          AudioTranscript(listOf(SpeechSegment(0L, 4_000L, "zzz qqq xvx mmm")), emptyList(), 4.0)
        override fun transcribeWithLocal(decoder: MediaDecoder, file: File, startMs: Long, spanMs: Long, stop: () -> Boolean): DesktopTranscript {
          val base = SpeechSegment(0L, 4_000L, "zzz qqq xvx mmm")
          val local = SpeechSegment(0L, 4_000L, "webale nnyo mukwano nkwagala nnyo")
          return DesktopTranscript(
            transcript = AudioTranscript(listOf(base), emptyList(), 4.0),
            segments = listOf(LocalSpeechSegment(base, local = local)),
            packStamp = "lg-student@2026112201",
          )
        }
      }
      val gate = SpeechLanguageGate.fromAssets(ClasspathAssets)
      val processor = MediaProcessor(decoder, embedder, transcriber, gate, { null }, tmp)
      val file = IndexedFile(1L, fakeWav.toURI().toString(), "Rec/note.wav", "note.wav", FileKind.AUDIO, "audio/wav", 64L, 1L, durationMs = 4_000L)
      val step = processor.step(file, fakeWav, MediaInfo(4_000L, false, true), null, 1)
      val transcripts = step.segments.filter { it.kind == SegmentKind.TRANSCRIPT }
      assertEquals(1, transcripts.size)
      assertTrue(transcripts[0].text!!.contains("webale nnyo mukwano"))
      assertTrue(step.detail!!.contains("[lg-student@2026112201]"))
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test fun `real trawl-speech-lg zip installs with SHA-256 verification and loads in sherpa-onnx 1_13_8 JVM`() {
    val chunksDir = File(System.getenv("TRAWL_SPEECH_LG_CHUNKS_DIR") ?: "nonexistent-speech-chunks")
    val directZip = System.getenv("TRAWL_SPEECH_LG_ZIP")?.let(::File)?.takeIf { it.isFile }
    val chunkFiles = chunksDir.listFiles { _, name -> name.startsWith("chunk-") && name.endsWith(".bin") }?.sortedBy { it.name }.orEmpty()
    if (directZip == null && chunkFiles.isEmpty()) {
      println("SKIPPED: no local trawl-speech-lg.zip or sliced chunks on this machine")
      return
    }
    assertTrue(DesktopAsr.nativeAvailable(), "sherpa-onnx native library must load on this JVM")

    val work = Files.createTempDirectory("trawl-speech-lg-e2e").toFile()
    try {
      val models = File(work, "models").apply { mkdirs() }
      val downloads = File(work, "downloads").apply { mkdirs() }
      val zipFile = if (directZip != null) {
        directZip
      } else {
        File(downloads, "trawl-speech-lg.zip").also { out ->
          out.outputStream().buffered(1 shl 20).use { os ->
            for (c in chunkFiles) os.write(c.readBytes())
          }
        }
      }

      // 1. Install through real AddOnManager verifying all 8 pinned SHA-256 digests.
      val mgr = AddOnManager(models, { listOf(downloads) }, TestChoices(), executor = { it.run() })
      mgr.install(DesktopSpeechPacks.SPEECH_LG, zipFile)
      val st = mgr.states.value[DesktopSpeechPacks.SPEECH_LG]
      assertIs<AddOnState.Installed>(st, "Expected Installed, got $st")
      assertEquals(DesktopSpeechPacks.lg.sizeBytes, st.bytes)

      // 2. Parse installed pack.json via DesktopSpeechPack.read.
      val packDir = File(models, DesktopSpeechPacks.lg.dir)
      val pack = assertNotNull(DesktopSpeechPack.read(packDir))
      assertEquals("lg-student@2026112201", pack.stamp)
      assertEquals("lg", pack.language)
      assertEquals(80L, pack.frameMs)

      // 3. Load real model.int8.onnx + tokens.txt in sherpa-onnx 1.13.8 JVM OfflineRecognizer and decode 1s audio.
      val t0 = System.nanoTime()
      val modelCfg = OfflineModelConfig.builder()
        .setNemo(OfflineNemoEncDecCtcModelConfig.builder().setModel(File(packDir, pack.model).absolutePath).build())
        .setTokens(File(packDir, pack.tokens).absolutePath)
        .setNumThreads(2)
        .setDebug(false)
        .build()
      val recognizer = OfflineRecognizer(OfflineRecognizerConfig.builder().setOfflineModelConfig(modelCfg).build())
      try {
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        val stream = recognizer.createStream()
        try {
          val samples = FloatArray(16_000) { i -> (0.05 * sin(2.0 * Math.PI * 220.0 * i / 16_000.0)).toFloat() }
          stream.acceptWaveform(samples, 16_000)
          recognizer.decode(stream)
          val result = recognizer.getResult(stream)
          assertNotNull(result.text)
          println("SHERPA_LG_REAL_PROOF: stamp=${pack.stamp} bytes=${st.bytes} loadMs=$loadMs decodedLen=${result.text.length}")
        } finally {
          stream.release()
        }
      } finally {
        recognizer.release()
      }

      // 4. Tampering 1 byte of model.int8.onnx MUST be refused by AddOnManager SHA-256 verification.
      val tamperedFolder = File(work, "tampered-lg")
      packDir.copyRecursively(tamperedFolder)
      val onnx = File(tamperedFolder, "model.int8.onnx")
      java.io.RandomAccessFile(onnx, "rw").use { raf ->
        raf.seek(1_000_000L)
        val b = raf.read()
        raf.seek(1_000_000L)
        raf.write(b xor 0x01)
      }
      val models2 = File(work, "models2").apply { mkdirs() }
      val mgr2 = AddOnManager(models2, { emptyList() }, TestChoices(), executor = { it.run() })
      mgr2.install(DesktopSpeechPacks.SPEECH_LG, tamperedFolder)
      val badState = mgr2.states.value[DesktopSpeechPacks.SPEECH_LG]
      assertIs<AddOnState.Failed>(badState)
      assertEquals(AddOnProblem.BAD_FILES, badState.problem)
      assertFalse(File(models2, "${DesktopSpeechPacks.lg.dir}/model.int8.onnx").exists())
    } finally {
      work.deleteRecursively()
    }
  }
}
