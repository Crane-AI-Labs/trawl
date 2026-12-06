package com.craneai.findr.clean

import java.io.File
import java.util.Locale

/**
 * Safety classification for files discovered during Android Clean / Organize scanning so Trawl NEVER moves or
 * recommends touching required ML model/tokenizer files, code/web repository assets, DAW/NLE creative project
 * dependencies, or noisy internal app sidecars & social export archives.
 *
 * Mirrors Desktop's `trawl.desktop.clean.DuplicateSafetyGuard` (`0aad5d84` -> `337644b6`).
 */
enum class DuplicateSafetyClass {
  NONE,
  ML_MODEL_DEPENDENCY,
  CODE_PROJECT_ASSET,
  CREATIVE_PROJECT_ASSET,
  APP_EXPORT_NOISE,
}

/**
 * Memoized per-scan file safety classifier (`O(1)` amortized per directory).
 *
 * Precedence:
 *  1. [DuplicateSafetyClass.APP_EXPORT_NOISE] — internal app sidecars & social export boilerplate.
 *  2. [DuplicateSafetyClass.ML_MODEL_DEPENDENCY] — tokenizers, model configs, weights, or siblings inside a model dir.
 *  3. [DuplicateSafetyClass.CREATIVE_PROJECT_ASSET] — DAW / NLE project files & assets inside creative project trees.
 *  4. [DuplicateSafetyClass.CODE_PROJECT_ASSET] — structural repo files or assets inside git/code/web/build trees.
 */
class DuplicateSafetyGuard(
  storageRootPath: String = "",
) {
  private val normalizedRoot: String = normalizeDirKey(storageRootPath)
  private val modelDirCache = HashMap<String, Boolean>(64)
  private val creativeDirCache = HashMap<String, Boolean>(64)
  private val codeAncestorCache = HashMap<String, Boolean>(128)
  private val dirNamesCache = HashMap<String, List<String>>(128)

  fun isProtectedPath(rawPath: String, fileName: String = File(rawPath).name): Boolean =
    classifyPath(rawPath, fileName) != DuplicateSafetyClass.NONE

  /** True when [dir] itself is an ML model, creative project, or code/build tree that Folder Magnet must never target. */
  fun isProtectedDirectory(dir: File): Boolean {
    val norm = normalizeDirKey(dir.path)
    val slashPath = "/${norm.trimStart('/')}/"
    if (APP_NOISE_PATH_MARKERS.any { it in slashPath }) return true
    if (ML_PATH_MARKERS.any { it in slashPath } || isModelDirectory(dir)) return true
    if (CREATIVE_PATH_MARKERS.any { it in slashPath } || isCreativeProjectDirectory(dir)) return true
    if (CODE_PATH_MARKERS.any { it in slashPath } || isInsideCodeProject(dir)) return true
    return false
  }

  fun classifyPath(rawPath: String, fileName: String = File(rawPath).name): DuplicateSafetyClass {
    val normPath = rawPath.replace('\\', '/')
    val lowerPath = "/${normPath.lowercase(Locale.ROOT).trimStart('/')}"
    val lowerName = fileName.lowercase(Locale.ROOT)
    val dot = lowerName.lastIndexOf('.')
    val ext = if (dot > 0 && dot < lowerName.lastIndex) lowerName.substring(dot + 1) else ""
    val parentDir = File(rawPath).parentFile

    // 1. Structured app sidecars & social export boilerplate.
    if (lowerName in APP_NOISE_FILENAMES || APP_NOISE_PATH_MARKERS.any { it in lowerPath }) {
      return DuplicateSafetyClass.APP_EXPORT_NOISE
    }

    // 2. ML model weights, tokenizers, configs, and any file inside a model directory.
    if (
      lowerName in ML_DEPENDENCY_FILENAMES ||
      ext in ML_MODEL_EXTS ||
      ML_PATH_MARKERS.any { it in lowerPath } ||
      (parentDir != null && isModelDirectory(parentDir))
    ) {
      return DuplicateSafetyClass.ML_MODEL_DEPENDENCY
    }

    // 3. DAW / NLE creative project files & assets inside creative project folders.
    if (
      ext in CREATIVE_PROJECT_EXTS ||
      CREATIVE_PATH_MARKERS.any { it in lowerPath } ||
      (parentDir != null && isCreativeProjectDirectory(parentDir))
    ) {
      return DuplicateSafetyClass.CREATIVE_PROJECT_ASSET
    }

    // 4. Code / web / build project structural files & assets inside repos/packages.
    if (
      lowerName in CODE_STRUCTURAL_FILENAMES ||
      CODE_PATH_MARKERS.any { it in lowerPath } ||
      (parentDir != null && isInsideCodeProject(parentDir))
    ) {
      return DuplicateSafetyClass.CODE_PROJECT_ASSET
    }

    return DuplicateSafetyClass.NONE
  }

  private fun listDirLowerNames(dir: File): List<String> {
    val key = normalizeDirKey(dir.path)
    dirNamesCache[key]?.let { return it }
    val names = try {
      if (!dir.isDirectory) emptyList()
      else dir.list()?.map { it.lowercase(Locale.ROOT) } ?: emptyList()
    } catch (_: SecurityException) {
      emptyList()
    }
    dirNamesCache[key] = names
    return names
  }

  private fun isModelDirectory(dir: File): Boolean {
    if (isStopBoundary(dir) || isSharedInboxDir(dir)) return false
    val key = normalizeDirKey(dir.path)
    modelDirCache[key]?.let { return it }
    val result = checkDirHasModelSiblings(dir) ||
      (dir.parentFile?.let { p -> !isStopBoundary(p) && !isSharedInboxDir(p) && checkDirHasModelSiblings(p) } == true)
    modelDirCache[key] = result
    return result
  }

  private fun checkDirHasModelSiblings(dir: File): Boolean {
    val names = listDirLowerNames(dir)
    if (names.isEmpty()) return false
    if ("config.json" !in names) return false
    return names.any { n ->
      n == "tokenizer.json" ||
        n == "tokenizer_config.json" ||
        n == "sentencepiece.bpe.model" ||
        n == "spiece.model" ||
        n == "pytorch_model.bin" ||
        n == "adapter_model.bin" ||
        ML_SIBLING_SUFFIXES.any { n.endsWith(it) }
    }
  }

  private fun isCreativeProjectDirectory(dir: File): Boolean {
    if (isStopBoundary(dir) || isSharedInboxDir(dir)) return false
    val key = normalizeDirKey(dir.path)
    creativeDirCache[key]?.let { return it }
    val result = checkDirHasCreativeProject(dir) ||
      (dir.parentFile?.let { p -> !isStopBoundary(p) && !isSharedInboxDir(p) && checkDirHasCreativeProject(p) } == true)
    creativeDirCache[key] = result
    return result
  }

  private fun checkDirHasCreativeProject(dir: File): Boolean {
    val names = listDirLowerNames(dir)
    if (names.isEmpty()) return false
    return names.any { n -> CREATIVE_SIBLING_SUFFIXES.any { n.endsWith(it) } }
  }

  private fun isInsideCodeProject(startDir: File): Boolean {
    val visited = ArrayList<String>(MAX_ANCESTOR_DEPTH)
    var cur: File? = startDir
    var depth = 0
    var found = false
    var definitive = false
    while (cur != null && depth < MAX_ANCESTOR_DEPTH) {
      if (isStopBoundary(cur) || isSharedInboxDir(cur)) {
        definitive = true
        break
      }
      val key = normalizeDirKey(cur.path)
      val cached = codeAncestorCache[key]
      if (cached != null) {
        found = cached
        definitive = true
        break
      }
      visited += key
      if (dirHasCodeProjectMarker(cur)) {
        found = true
        definitive = true
        break
      }
      cur = cur.parentFile
      depth++
    }
    if (cur == null) definitive = true
    if (definitive) {
      for (k in visited) codeAncestorCache[k] = found
    }
    return found
  }

  private fun dirHasCodeProjectMarker(dir: File): Boolean {
    val names = listDirLowerNames(dir)
    if (names.isEmpty()) return false
    return names.any { n ->
      n in CODE_ROOT_MARKERS ||
        n.endsWith(".xcodeproj") ||
        n.endsWith(".xcworkspace")
    }
  }

  private fun isStopBoundary(dir: File): Boolean {
    val key = normalizeDirKey(dir.path)
    if (key.isEmpty() || key == "/") return true
    if (normalizedRoot.isNotEmpty() && key == normalizedRoot) return true
    if (key == "/storage/emulated/0" || key == "/sdcard") return true
    return false
  }

  /**
   * Top-level shared inbox folders directly under storage root (`Download`, `Documents`, `DCIM`, `Pictures`, `Music`,
   * `Movies`) must not inherit project/model-directory protection from a single stray downloaded `.flp` or `package.json`;
   * dedicated subfolders inside them (e.g. `Download/llama3.2/`, `Music/Afrobeat_Session/`) still get full protection.
   */
  private fun isSharedInboxDir(dir: File): Boolean {
    val name = dir.name.lowercase(Locale.ROOT)
    if (name !in SHARED_INBOX_DIR_NAMES) return false
    val parent = dir.parentFile ?: return false
    return isStopBoundary(parent)
  }

  companion object {
    private const val MAX_ANCESTOR_DEPTH = 24

    private val SHARED_INBOX_DIR_NAMES = setOf(
      "download",
      "downloads",
      "documents",
      "dcim",
      "pictures",
      "music",
      "movies",
      "desktop",
    )

    private val APP_NOISE_FILENAMES = setOf(
      "meta.json",
      "no-data.txt",
      ".ds_store",
      "thumbs.db",
      "desktop.ini",
      ".nomedia",
    )

    private val APP_NOISE_PATH_MARKERS = listOf(
      "/superwhisper/recordings/",
      "/superwhisper/",
      "/.superwhisper/",
      "/your_facebook_activity/",
      "/your_activity_across_facebook/",
      "/android/data/",
      "/android/obb/",
    )

    private val ML_DEPENDENCY_FILENAMES = setOf(
      "tokenizer.json",
      "tokenizer_config.json",
      "vocab.json",
      "vocab.txt",
      "merges.txt",
      "config.json",
      "generation_config.json",
      "special_tokens_map.json",
      "preprocessor_config.json",
      "sentencepiece.bpe.model",
      "spiece.model",
      "tokenizer.model",
      "added_tokens.json",
      "chat_template.jinja",
      "model.safetensors.index.json",
      "pytorch_model.bin.index.json",
    )

    private val ML_MODEL_EXTS = setOf(
      "safetensors",
      "onnx",
      "gguf",
      "ggml",
      "pt",
      "pth",
      "ckpt",
      "mlmodel",
      "litertlm",
      "tflite",
    )

    private val ML_SIBLING_SUFFIXES = listOf(
      ".safetensors",
      ".onnx",
      ".gguf",
      ".ggml",
      ".pt",
      ".pth",
      ".ckpt",
      ".mlmodel",
      ".litertlm",
      ".tflite",
    )

    private val ML_PATH_MARKERS = listOf(
      "/huggingface/hub/",
      "/.cache/huggingface/",
      "/ollama/models/",
      "/checkpoints/",
      "/lm-studio/models/",
      "/.lmstudio/models/",
    )

    private val CREATIVE_PROJECT_EXTS = setOf(
      "flp",
      "flm",
      "als",
      "prproj",
      "drp",
      "rpp",
      "cpr",
      "ptx",
      "aup3",
      "fcpxml",
    )

    private val CREATIVE_SIBLING_SUFFIXES = listOf(
      ".flp",
      ".flm",
      ".als",
      ".logicx",
      ".prproj",
      ".drp",
      ".fcpxml",
      ".band",
      ".aup3",
      ".rpp",
      ".cpr",
      ".ptx",
    )

    private val CREATIVE_PATH_MARKERS = listOf(
      "/image-line/fl studio/projects/",
      "/fl studio/projects/",
      "/flm user files/",
      "/ableton/",
      "/logic/",
      "/logic pro/",
      "/premiere pro/",
      "/adobe premiere pro/",
      "/davinci resolve/",
      "/final cut pro/",
      "/garageband/",
    )

    private val CODE_STRUCTURAL_FILENAMES = setOf(
      "license",
      "license.md",
      "license.txt",
      "readme.md",
      "readme.txt",
      "package.json",
      "package-lock.json",
      "yarn.lock",
      "pnpm-lock.yaml",
      "makefile",
      "dockerfile",
      "info.plist",
      "androidmanifest.xml",
      "__init__.py",
      "cmakelists.txt",
      "cargo.toml",
      "cargo.lock",
      "pyproject.toml",
      "go.mod",
      "go.sum",
      "build.gradle",
      "build.gradle.kts",
      "settings.gradle",
      "settings.gradle.kts",
      "pom.xml",
      "tsconfig.json",
      ".gitignore",
      ".gitattributes",
      "podfile",
      "gemfile",
    )

    private val CODE_PATH_MARKERS = listOf(
      "/node_modules/",
      "/.venv/",
      "/venv/",
      "/site-packages/",
      "/.git/",
      "/__pycache__/",
      "/.gradle/",
      "/pods/",
    )

    private val CODE_ROOT_MARKERS = setOf(
      ".git",
      "package.json",
      "cargo.toml",
      "pyproject.toml",
      "go.mod",
      "build.gradle.kts",
      "build.gradle",
      "pom.xml",
    )

    private fun normalizeDirKey(path: String): String =
      path.replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)
  }
}
