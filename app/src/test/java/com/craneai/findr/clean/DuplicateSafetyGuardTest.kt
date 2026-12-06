package com.craneai.findr.clean

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.IndexStore
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateSafetyGuardTest {
  private val tmpDirs = ArrayList<File>()

  private fun tmpDir(prefix: String): File =
    Files.createTempDirectory(prefix).toFile().canonicalFile.also { tmpDirs += it }

  @After fun cleanUp() {
    tmpDirs.forEach { it.deleteRecursively() }
    tmpDirs.clear()
  }

  @Test fun classifiesMlModelsCodeReposDawProjectsAndAppNoiseAndLeavesNormalUserFilesAlone() {
    val root = tmpDir("trawl-android-safety")
    val guard = DuplicateSafetyGuard(root.absolutePath)

    // 1. ML model & tokenizer dependencies (explicit names, extensions, paths, AND model-dir siblings)
    val llamaDir = File(root, "Download/llama_v5/llama3.2").apply { mkdirs() }
    val tok = File(llamaDir, "tokenizer.json").apply { writeText("{}") }
    val cfg = File(llamaDir, "config.json").apply { writeText("{}") }
    val weights = File(llamaDir, "model-00001.safetensors").apply { writeText("x") }
    val siblingNote = File(llamaDir, "notes.txt").apply { writeText("model card") }
    assertEquals(DuplicateSafetyClass.ML_MODEL_DEPENDENCY, guard.classifyPath(tok.absolutePath))
    assertEquals(DuplicateSafetyClass.ML_MODEL_DEPENDENCY, guard.classifyPath(cfg.absolutePath))
    assertEquals(DuplicateSafetyClass.ML_MODEL_DEPENDENCY, guard.classifyPath(weights.absolutePath))
    assertEquals(DuplicateSafetyClass.ML_MODEL_DEPENDENCY, guard.classifyPath(siblingNote.absolutePath))
    assertEquals(DuplicateSafetyClass.ML_MODEL_DEPENDENCY, guard.classifyPath(File(root, "Download/encoder.onnx").absolutePath))
    assertEquals(DuplicateSafetyClass.ML_MODEL_DEPENDENCY, guard.classifyPath(File(root, "Download/q4.gguf").absolutePath))
    assertEquals(DuplicateSafetyClass.ML_MODEL_DEPENDENCY, guard.classifyPath(File(root, "Download/gemma.litertlm").absolutePath))
    assertTrue(guard.isProtectedDirectory(llamaDir))

    // 2. Code / web / build project trees
    val repoRoot = File(root, "Projects/astrowind").apply { mkdirs() }
    File(repoRoot, "package.json").writeText("{}")
    val repoAsset = File(repoRoot, "src/assets/images/hero.png").apply {
      parentFile!!.mkdirs()
      writeBytes(byteArrayOf(1, 2, 3))
    }
    assertEquals(DuplicateSafetyClass.CODE_PROJECT_ASSET, guard.classifyPath(repoAsset.absolutePath))
    assertEquals(DuplicateSafetyClass.CODE_PROJECT_ASSET, guard.classifyPath(File(root, "Download/AndroidManifest.xml").absolutePath))
    assertEquals(DuplicateSafetyClass.CODE_PROJECT_ASSET, guard.classifyPath(File(root, "Download/pkg/node_modules/a/index.js").absolutePath))
    assertTrue(guard.isProtectedDirectory(repoAsset.parentFile!!))

    // 3. DAW / creative project folders & sibling audio
    val dawDir = File(root, "Music/Afrobeat_Session").apply { mkdirs() }
    File(dawDir, "Afrobeat_Session.flp").writeBytes(byteArrayOf(4, 5, 6))
    val dawStem = File(dawDir, "Audio/kick_808.wav").apply {
      parentFile!!.mkdirs()
      writeBytes(byteArrayOf(7, 8, 9))
    }
    assertEquals(DuplicateSafetyClass.CREATIVE_PROJECT_ASSET, guard.classifyPath(dawStem.absolutePath))
    assertEquals(DuplicateSafetyClass.CREATIVE_PROJECT_ASSET, guard.classifyPath(File(root, "FLM User Files/My Songs/lead.wav").absolutePath))
    assertTrue(guard.isProtectedDirectory(dawDir))

    // 4. App sidecars & social export noise
    assertEquals(DuplicateSafetyClass.APP_EXPORT_NOISE, guard.classifyPath(File(root, "Download/meta.json").absolutePath))
    assertEquals(DuplicateSafetyClass.APP_EXPORT_NOISE, guard.classifyPath(File(root, "Download/no-data.txt").absolutePath))
    assertEquals(DuplicateSafetyClass.APP_EXPORT_NOISE, guard.classifyPath(File(root, "Download/superwhisper/recordings/clip.wav").absolutePath))
    assertEquals(DuplicateSafetyClass.APP_EXPORT_NOISE, guard.classifyPath(File(root, "Download/your_facebook_activity/posts.json").absolutePath))

    // 5. Ordinary user files outside protected trees stay NONE
    val normalPdf = File(root, "Download/Electricity_Bill_Nov.pdf").apply {
      parentFile!!.mkdirs()
      writeText("bill")
    }
    val normalPhoto = File(root, "DCIM/Camera/IMG_20261204.jpg").apply {
      parentFile!!.mkdirs()
      writeBytes(byteArrayOf(1, 2))
    }
    assertEquals(DuplicateSafetyClass.NONE, guard.classifyPath(normalPdf.absolutePath))
    assertEquals(DuplicateSafetyClass.NONE, guard.classifyPath(normalPhoto.absolutePath))
    assertFalse(guard.isProtectedDirectory(normalPdf.parentFile!!))
  }

  @Test fun deepNestedCodePathDoesNotPoisonAncestorCacheForShallowerRepoFiles() {
    val root = tmpDir("trawl-android-deep-repo")
    val repoRoot = File(root, "Projects/deep-repo").apply { mkdirs() }
    File(repoRoot, ".git").mkdirs()

    // Create a 28-level nested path exceeding MAX_ANCESTOR_DEPTH (24).
    var deepDir = repoRoot
    for (i in 1..28) {
      deepDir = File(deepDir, "d$i")
    }
    deepDir.mkdirs()
    val deepFile = File(deepDir, "deep.png").apply { writeBytes(byteArrayOf(1)) }
    val shallowFile = File(repoRoot, "d1/d2/d3/d4/d5/logo.png").apply { writeBytes(byteArrayOf(2)) }

    val guard = DuplicateSafetyGuard(root.absolutePath)
    // Walking from depth 28 truncates before reaching .git — must NOT poison d5..d1 with cached `false`.
    assertEquals(DuplicateSafetyClass.NONE, guard.classifyPath(deepFile.absolutePath))
    assertEquals(DuplicateSafetyClass.CODE_PROJECT_ASSET, guard.classifyPath(shallowFile.absolutePath))
  }

  @Test fun organizeEngineNeverMovesProtectedMlCodeDawOrAppNoiseFilesAcrossAllStrategies() {
    val root = tmpDir("trawl-android-org-safety")
    val dbDir = tmpDir("trawl-android-org-safety-db")
    val store = IndexStore.open(dbDir)
    try {
      val download = File(root, "Download").apply { mkdirs() }
      val tok = File(download, "tokenizer.json").apply { writeText("{}") }
      val onnx = File(download, "encoder.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
      val flp = File(download, "beat.flp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
      val meta = File(download, "meta.json").apply { writeText("{}") }
      val invoice = File(download, "Invoice_Nov_2026.pdf").apply { writeText("invoice") }
      val receipt = File(download, "Receipt_Dec_2026.pdf").apply { writeText("receipt") }

      fun idxFile(id: Long, f: File, kind: FileKind) = IndexedFile(
        id = id,
        uri = f.toURI().toString(),
        relativePath = "Download/${f.name}",
        name = f.name,
        kind = kind,
        mimeType = null,
        sizeBytes = f.length(),
        modifiedMillis = 1_760_000_000_000L,
      )

      val files = listOf(
        idxFile(1L, tok, FileKind.DOCUMENT),
        idxFile(2L, onnx, FileKind.OTHER),
        idxFile(3L, flp, FileKind.OTHER),
        idxFile(4L, meta, FileKind.DOCUMENT),
        idxFile(5L, invoice, FileKind.PDF),
        idxFile(6L, receipt, FileKind.PDF),
      )

      val engine = OrganizeEngine(store, OrgUndoJournal(File(dbDir, "org_undo.json")), storageRoot = root)
      for (strategy in OrganizeStrategy.entries) {
        val plan = engine.plan(files, sourceRelFolder = "Download/", strategy = strategy)
        val movedIds = plan.folders.flatMap { it.moves }.map { it.file.id }.toSet()
        val untouchedIds = plan.untouched.map { it.id }.toSet()
        for (protectedId in listOf(1L, 2L, 3L, 4L)) {
          assertFalse("Strategy $strategy must NEVER move protected file #$protectedId", protectedId in movedIds)
          assertTrue("Strategy $strategy must keep protected file #$protectedId in untouched", protectedId in untouchedIds)
        }
        if (strategy != OrganizeStrategy.SMART_TOPICS_MAGNET) {
          assertTrue("Strategy $strategy should still organize normal user PDFs", 5L in movedIds && 6L in movedIds)
        }
      }
    } finally {
      store.close()
    }
  }
}
