package trawl.desktop.mcp

import com.craneai.findr.index.PrivacyRules
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import trawl.desktop.Os
import trawl.desktop.Platform
import trawl.desktop.SafePath
import trawl.desktop.Settings

/**
 * Complete granular AI agent exposure policy resolved from [Settings] + [PrivacyRules.privateFolders].
 *
 * Ironclad precedence (NEVER violated):
 *  1. Always Hidden ALWAYS WINS:
 *     - `file.sensitive` / `PrivateLook.blurs(file.looksPrivate)` (enforced in SQL + Kotlin)
 *     - Any path inside `privateFolders` (including private ancestors)
 *     - Any path inside `excludedFolders` (`mcpExcludedFolders`)
 *     - Any exact file in `excludedFiles` (`mcpExcludedFiles`)
 *  2. Allowed:
 *     - Any file inside `allowedWatchedRoots` (`mcpAllowedFolders`, or all watched non-private roots when null)
 *     - OR any file inside an explicitly shared subfolder (`allowedSubfolders`, directory entries of `mcpAllowedFiles`)
 *     - OR any exact file listed in `allowedExactFiles` (file entries of `mcpAllowedFiles`)
 *  3. Otherwise: DENIED (fail-closed).
 */
data class McpScopePolicy(
  val allowedWatchedRoots: List<String>,
  val allowedSubfolders: List<String>,
  val allowedExactFiles: List<String>,
  val excludedFolders: List<String>,
  val excludedFiles: List<String>,
  val privateFolders: Set<String>,
  val enforceScope: Boolean,
) {
  /** All allowed folder roots (checked watched roots + explicitly shared subfolders). */
  val allowedFolderRoots: List<String> =
    (allowedWatchedRoots + allowedSubfolders).distinctBy { McpFolderScope.normalizeKey(it) }

  /** Folder URI prefixes allowed in SQL (`null` only when [enforceScope] is false). */
  val allowedUriPrefixes: List<String>? =
    if (!enforceScope) null else McpFolderScope.uriPrefixes(allowedFolderRoots)

  /** Exact file URIs allowed in SQL (both lexical and symlink-resolved canonical forms). */
  val allowedExactUris: Set<String> = McpFolderScope.exactFileUris(allowedExactFiles)

  /** Folder URI prefixes unconditionally excluded in SQL (ALWAYS overrides allow rules). */
  val excludedUriPrefixes: List<String> = McpFolderScope.uriPrefixes(excludedFolders)

  /** Exact file URIs unconditionally excluded in SQL (ALWAYS overrides allow rules). */
  val excludedExactUris: Set<String> = McpFolderScope.exactFileUris(excludedFiles)

  /** True when active scope allows zero folders AND zero individual files. */
  val isEmptyScope: Boolean
    get() = enforceScope && allowedUriPrefixes.isNullOrEmpty() && allowedExactUris.isEmpty()

  /** True when [path] is blocked specifically by a private folder or `mcpExcludedFolders` ancestor. */
  fun isExcludedByFolder(path: String): Boolean =
    McpFolderScope.hasPrivateAncestor(path, privateFolders) ||
      (excludedFolders.isNotEmpty() && McpFolderScope.isPathAllowed(path, excludedFolders))

  /** True when [path] is blocked by private folders, excluded folders, or excluded files (ALWAYS beats allow). */
  fun isExcludedPath(path: String): Boolean =
    isExcludedByFolder(path) ||
      (excludedFiles.isNotEmpty() && McpFolderScope.isExactPathMatch(path, excludedFiles))

  /** True when individual file [filePath] is accessible to AI agents under this policy. */
  fun isFileAllowed(filePath: String): Boolean {
    if (isExcludedPath(filePath)) return false
    if (!enforceScope) return true
    if (allowedFolderRoots.isNotEmpty() && McpFolderScope.isPathAllowed(filePath, allowedFolderRoots)) return true
    if (allowedExactFiles.isNotEmpty() && McpFolderScope.isExactPathMatch(filePath, allowedExactFiles)) return true
    return false
  }

  /** True when folder [folderPath] may be summarized via `trawl_folder_overview`. */
  fun isFolderAllowed(folderPath: String): Boolean {
    if (isExcludedByFolder(folderPath)) return false
    if (!enforceScope) return true
    if (allowedFolderRoots.isEmpty()) return false
    return McpFolderScope.isPathAllowed(folderPath, allowedFolderRoots)
  }
}

/**
 * Per-folder and granular file/subfolder MCP scope resolver (`FOLDERS AGENTS CAN SEE` + `Granular Exceptions`).
 *
 * Computes the exact set of watched non-private folder roots, explicitly shared files/subfolders, and unconditionally
 * excluded files/subfolders visible to AI agents (MCP & CLI) and their canonical URIs for pre-scoring SQL isolation.
 */
object McpFolderScope {
  /** True when [folderPath] itself is marked as a private folder (by exact normalized path or folder name). */
  fun isPrivateRoot(folderPath: String, privateFolders: Set<String>): Boolean {
    if (privateFolders.isEmpty()) return false
    val norm = normalizePath(folderPath)
    val folderName = File(norm).name
    val normPrivate = privateFolders.map { PrivacyRules.normalize(it) }.filter { it.isNotEmpty() }.toSet()
    if (PrivacyRules.normalize(folderName) in normPrivate) return true
    if (PrivacyRules.normalize(norm) in normPrivate) return true
    return false
  }

  /** True when [path] or any of its ancestor folders matches [privateFolders]. */
  fun hasPrivateAncestor(path: String, privateFolders: Set<String>): Boolean {
    if (privateFolders.isEmpty()) return false
    if (isPrivateRoot(path, privateFolders)) return true
    val normPrivate = privateFolders.map { PrivacyRules.normalize(it) }.filter { it.isNotEmpty() }.toSet()
    if (normPrivate.isEmpty()) return false
    val candidates = pathCandidates(path)
    for (cand in candidates) {
      var cur: File? = cand.toFile()
      while (cur != null) {
        val seg = cur.name
        if (seg.isNotEmpty() && PrivacyRules.normalize(seg) in normPrivate) return true
        if (PrivacyRules.normalize(cur.path) in normPrivate) return true
        cur = cur.parentFile
      }
    }
    return false
  }

  /** Resolves the complete granular [McpScopePolicy] from [settings] and [privateFolders]. */
  fun resolvePolicy(settings: Settings, privateFolders: Set<String>): McpScopePolicy {
    val allowedWatched = allowedRoots(settings, privateFolders)
    val extraSubfolders = ArrayList<String>()
    val extraFiles = ArrayList<String>()
    for (raw in settings.mcpAllowedFiles) {
      val trimmed = raw.trim()
      if (trimmed.isEmpty() || hasPrivateAncestor(trimmed, privateFolders)) continue
      if (isDirectoryPath(trimmed)) extraSubfolders += trimmed else extraFiles += trimmed
    }
    val excludedDirs = settings.mcpExcludedFolders.map { it.trim() }.filter { it.isNotEmpty() }
    val excludedFiles = settings.mcpExcludedFiles.map { it.trim() }.filter { it.isNotEmpty() }
    val enforce = !(settings.folders.isEmpty() && settings.mcpAllowedFolders == null && settings.mcpAllowedFiles.isEmpty())
    return McpScopePolicy(
      allowedWatchedRoots = allowedWatched,
      allowedSubfolders = extraSubfolders.distinctBy { normalizeKey(it) },
      allowedExactFiles = extraFiles.distinctBy { normalizeKey(it) },
      excludedFolders = excludedDirs.distinctBy { normalizeKey(it) },
      excludedFiles = excludedFiles.distinctBy { normalizeKey(it) },
      privateFolders = privateFolders,
      enforceScope = enforce,
    )
  }

  fun isDirectoryPath(raw: String): Boolean {
    val f = File(raw)
    if (f.isDirectory) return true
    if (f.isFile) return false
    return raw.endsWith("/") || raw.endsWith("\\")
  }

  /** Exact `file://...` URIs (no trailing slash) for individual files, including lexical and symlink-canonical forms. */
  fun exactFileUris(paths: List<String>): Set<String> {
    if (paths.isEmpty()) return emptySet()
    val out = LinkedHashSet<String>(paths.size * 2)
    for (p in paths) {
      SafePath.of(p)?.toUri()?.toString()?.trimEnd('/')?.let { out += it }
      runCatching { File(p).canonicalFile.toPath().toUri().toString().trimEnd('/') }.getOrNull()?.let { out += it }
    }
    return out
  }

  /** True when [filePath] matches any path in [targets] exactly (comparing lexical and canonical paths). */
  fun isExactPathMatch(filePath: String, targets: List<String>): Boolean {
    if (targets.isEmpty()) return false
    val fileKeys = pathKeys(filePath)
    if (fileKeys.isEmpty()) return false
    for (t in targets) {
      val targetKeys = pathKeys(t)
      if (fileKeys.any { it in targetKeys }) return true
    }
    return false
  }

  /** Adds a specific file or subfolder to `mcpAllowedFiles` (clearing an exact same-path entry from exclude lists). */
  fun addAllowedPath(settings: Settings, rawPath: String): Settings {
    val clean = normalizeStoredPath(rawPath) ?: return settings
    val key = normalizeKey(clean)
    val nextAllowed = (settings.mcpAllowedFiles.filterNot { normalizeKey(it) == key } + clean)
    val nextExFiles = settings.mcpExcludedFiles.filterNot { normalizeKey(it) == key }
    val nextExFolders = settings.mcpExcludedFolders.filterNot { normalizeKey(it) == key }
    return settings.copy(
      mcpAllowedFiles = nextAllowed,
      mcpExcludedFiles = nextExFiles,
      mcpExcludedFolders = nextExFolders,
    )
  }

  /** Removes a path from `mcpAllowedFiles`. */
  fun removeAllowedPath(settings: Settings, rawPath: String): Settings {
    val key = normalizeKey(rawPath)
    return settings.copy(mcpAllowedFiles = settings.mcpAllowedFiles.filterNot { normalizeKey(it) == key })
  }

  /** Adds a specific file or subfolder to `mcpExcludedFiles` or `mcpExcludedFolders` (clearing exact match from `mcpAllowedFiles`). */
  fun addExcludedPath(settings: Settings, rawPath: String, isDir: Boolean = isDirectoryPath(rawPath)): Settings {
    val clean = normalizeStoredPath(rawPath) ?: return settings
    val key = normalizeKey(clean)
    val nextAllowed = settings.mcpAllowedFiles.filterNot { normalizeKey(it) == key }
    return if (isDir) {
      settings.copy(
        mcpAllowedFiles = nextAllowed,
        mcpExcludedFolders = settings.mcpExcludedFolders.filterNot { normalizeKey(it) == key } + clean,
      )
    } else {
      settings.copy(
        mcpAllowedFiles = nextAllowed,
        mcpExcludedFiles = settings.mcpExcludedFiles.filterNot { normalizeKey(it) == key } + clean,
      )
    }
  }

  /** Removes a path from `mcpExcludedFolders` and `mcpExcludedFiles`. */
  fun removeExcludedPath(settings: Settings, rawPath: String): Settings {
    val key = normalizeKey(rawPath)
    return settings.copy(
      mcpExcludedFolders = settings.mcpExcludedFolders.filterNot { normalizeKey(it) == key },
      mcpExcludedFiles = settings.mcpExcludedFiles.filterNot { normalizeKey(it) == key },
    )
  }

  /** Watched folders eligible to be shown in `FOLDERS AGENTS CAN SEE` (private folders are never offered). */
  fun selectableRoots(watchedFolders: List<String>, privateFolders: Set<String>): List<String> =
    watchedFolders.filterNot { isPrivateRoot(it, privateFolders) }

  /**
   * Effective allowed folder roots for AI agents:
   *  - When `settings.mcpAllowedFolders == null`: all watched non-private folders (default).
   *  - When non-null: intersection of `mcpAllowedFolders` with watched non-private folders (fail-closed; may be empty).
   */
  fun allowedRoots(settings: Settings, privateFolders: Set<String>): List<String> {
    val eligible = selectableRoots(settings.folders, privateFolders)
    val explicit = settings.mcpAllowedFolders ?: return eligible
    if (explicit.isEmpty()) return emptyList()
    val allowedKeys = explicit.mapTo(HashSet()) { normalizeKey(it) }
    return eligible.filter { normalizeKey(it) in allowedKeys }
  }

  /**
   * Canonical `file://.../` URI prefixes for [allowedRoots], including both lexical normalized and symlink-resolved
   * canonical forms (e.g. macOS `/var` -> `/private/var`) so URI range checks never miss valid files.
   */
  fun uriPrefixes(allowedRoots: List<String>): List<String> {
    val out = LinkedHashSet<String>()
    for (root in allowedRoots) {
      SafePath.of(root)?.toUri()?.toString()?.let { out += ensureTrailingSlash(it) }
      runCatching { File(root).canonicalFile.toPath().toUri().toString() }.getOrNull()?.let { out += ensureTrailingSlash(it) }
    }
    return out.toList()
  }

  /** True when [filePath] resides inside at least one of [allowedRoots]. */
  fun isPathAllowed(filePath: String, allowedRoots: List<String>): Boolean {
    if (allowedRoots.isEmpty()) return false
    val fileCandidates = pathCandidates(filePath)
    if (fileCandidates.isEmpty()) return false
    for (root in allowedRoots) {
      val rootCandidates = pathCandidates(root)
      for (fc in fileCandidates) {
        for (rc in rootCandidates) {
          if (fc.startsWith(rc)) return true
        }
      }
    }
    return false
  }

  /** Toggles [folderPath] in the explicit allow-list, initializing from [selectableRoots] on the first customization. */
  fun toggleRoot(settings: Settings, privateFolders: Set<String>, folderPath: String, enabled: Boolean): List<String> {
    val eligible = selectableRoots(settings.folders, privateFolders)
    val current = allowedRoots(settings, privateFolders).toMutableList()
    val key = normalizeKey(folderPath)
    if (enabled) {
      val target = eligible.firstOrNull { normalizeKey(it) == key } ?: folderPath
      if (current.none { normalizeKey(it) == key }) current += target
    } else {
      current.removeAll { normalizeKey(it) == key }
    }
    return eligible.filter { r -> current.any { normalizeKey(it) == normalizeKey(r) } }
  }

  /** Computes a 64-bit folder scope bitmask (bit `i` = `selectableRoots[i]` allowed) for compact diagnostics/tests. */
  fun bitmask(settings: Settings, privateFolders: Set<String>): Long {
    val eligible = selectableRoots(settings.folders, privateFolders)
    val allowedKeys = allowedRoots(settings, privateFolders).mapTo(HashSet()) { normalizeKey(it) }
    var mask = 0L
    for (i in 0 until minOf(eligible.size, 63)) {
      if (normalizeKey(eligible[i]) in allowedKeys) mask = mask or (1L shl i)
    }
    return mask
  }

  private fun ensureTrailingSlash(uri: String): String = if (uri.endsWith("/")) uri else "$uri/"

  private fun normalizePath(raw: String): String = SafePath.of(raw)?.toString() ?: raw.trim()

  private fun normalizeStoredPath(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    return SafePath.of(trimmed)?.toString() ?: trimmed
  }

  internal fun normalizeKey(raw: String): String {
    val p = runCatching { File(raw).canonicalFile.path }.getOrElse { normalizePath(raw) }
    return if (Platform.os == Os.WINDOWS) p.lowercase() else p
  }

  private fun pathKeys(raw: String): Set<String> {
    val out = LinkedHashSet<String>(2)
    for (cand in pathCandidates(raw)) {
      val s = cand.toString()
      out += if (Platform.os == Os.WINDOWS) s.lowercase() else s
    }
    return out
  }

  private fun pathCandidates(raw: String): List<Path> {
    val out = LinkedHashSet<Path>()
    SafePath.of(raw)?.let { out.add(it) }
    runCatching { File(raw).canonicalFile.toPath().toAbsolutePath().normalize() }.getOrNull()?.let { out.add(it) }
    return out.toList()
  }
}

/**
 * Installs a 1-word `trawl` command symlink into a writable directory on `PATH` (`/opt/homebrew/bin/trawl`,
 * `/usr/local/bin/trawl`, or `~/.local/bin/trawl`) pointing at the current Trawl executable.
 */
object McpCliInstaller {
  data class Status(
    val installed: Boolean,
    val linkPath: String?,
    val inPath: Boolean,
  )

  data class InstallResult(
    val ok: Boolean,
    val linkPath: String?,
    val inPath: Boolean,
    val error: String? = null,
  )

  fun candidateDirs(
    os: Os = Platform.os,
    home: String = System.getProperty("user.home").orEmpty(),
  ): List<File> = when (os) {
    Os.MAC -> listOf(File("/opt/homebrew/bin"), File("/usr/local/bin"), File(home, ".local/bin"))
    Os.LINUX -> listOf(File(home, ".local/bin"), File("/usr/local/bin"))
    Os.WINDOWS -> listOf(File(home, ".local/bin"))
  }

  fun status(
    executablePath: String = Platform.mcpExecutablePath(),
    dirs: List<File> = candidateDirs(),
    pathEnv: String = System.getenv("PATH").orEmpty(),
  ): Status {
    val pathDirs = pathEnv.split(File.pathSeparatorChar).filter { it.isNotBlank() }.map { normalizeDir(it) }.toSet()
    val execNorm = runCatching { File(executablePath).canonicalPath }.getOrDefault(executablePath)
    for (dir in dirs) {
      val link = File(dir, commandName())
      val path = link.toPath()
      val validInstall = if (Platform.os == Os.WINDOWS) {
        link.isFile
      } else {
        Files.isSymbolicLink(path) && Files.exists(path) && runCatching { link.canonicalPath }.getOrNull() == execNorm
      }
      if (validInstall) {
        return Status(installed = true, linkPath = link.absolutePath, inPath = normalizeDir(dir.absolutePath) in pathDirs)
      }
    }
    return Status(installed = false, linkPath = null, inPath = false)
  }

  fun install(
    executablePath: String = Platform.mcpExecutablePath(),
    dirs: List<File> = candidateDirs(),
    pathEnv: String = System.getenv("PATH").orEmpty(),
  ): InstallResult {
    val exe = File(executablePath)
    if (Platform.os == Os.WINDOWS) {
      val dir = dirs.firstOrNull() ?: return InstallResult(false, null, false, "no writable directory")
      return runCatching {
        dir.mkdirs()
        val cmd = File(dir, "trawl.cmd")
        cmd.writeText("@echo off\r\n\"$executablePath\" %*\r\n")
        val pathDirs = pathEnv.split(File.pathSeparatorChar).map { normalizeDir(it) }.toSet()
        InstallResult(true, cmd.absolutePath, normalizeDir(dir.absolutePath) in pathDirs)
      }.getOrElse { InstallResult(false, null, false, it.message ?: it.javaClass.simpleName) }
    }
    val pathDirs = pathEnv.split(File.pathSeparatorChar).filter { it.isNotBlank() }.map { normalizeDir(it) }.toSet()
    var lastErr: String? = null
    for (dir in dirs) {
      val usable = (dir.isDirectory && Files.isWritable(dir.toPath())) ||
        (!dir.exists() && dir.parentFile?.let { it.isDirectory && Files.isWritable(it.toPath()) } == true) ||
        dir.path.endsWith(".local/bin")
      if (!usable) continue
      val res = runCatching {
        dir.mkdirs()
        val link = File(dir, "trawl").toPath()
        Files.deleteIfExists(link)
        Files.createSymbolicLink(link, exe.toPath())
        InstallResult(true, link.toAbsolutePath().toString(), normalizeDir(dir.absolutePath) in pathDirs)
      }
      if (res.isSuccess) return res.getOrThrow()
      lastErr = res.exceptionOrNull()?.message ?: res.exceptionOrNull()?.javaClass?.simpleName
    }
    return InstallResult(false, null, false, lastErr ?: "no writable bin directory")
  }

  private fun commandName(): String = if (Platform.os == Os.WINDOWS) "trawl.cmd" else "trawl"

  private fun normalizeDir(d: String): String = runCatching { File(d).canonicalPath }.getOrDefault(d).trimEnd('/', '\\')
}
