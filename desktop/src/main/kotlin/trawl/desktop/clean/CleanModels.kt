package trawl.desktop.clean

import com.craneai.findr.core.IndexedFile
import java.io.File
import java.net.URI
import java.nio.file.Paths
import java.util.Locale

enum class CleanBucket {
  EXACT_DUPLICATES,
  SIMILAR_PHOTOS,
  OLD_SCREENSHOTS,
  LARGE_FILES,
}

/** Navigation destinations in the unified Clean & Organize two-section sidebar. */
enum class CleanTab {
  EXACT_DUPLICATES,
  SIMILAR_PHOTOS,
  OLD_SCREENSHOTS,
  LARGE_FILES,
  TOPICS,
  ORGANIZE,
  UNDO_HISTORY,
}

enum class KeepReason {
  PROTECTED_FOLDER,
  PROJECT_ASSET,
  HIGHEST_RES,
  ORIGINAL_DATE,
  ORGANIZED_FOLDER,
  CLEANER_NAME,
  LARGER_FILE,
}

data class CleanGroupItem(
  val file: IndexedFile,
  val keepRecommended: Boolean,
  val keepReason: KeepReason? = null,
  val similarity: Float? = null,
)

data class DuplicateGroup(
  val id: String,
  val kind: CleanBucket,
  val items: List<CleanGroupItem>,
  val reclaimableBytes: Long,
  val matchLabel: String,
)

data class CleanSnapshot(
  val exactGroups: List<DuplicateGroup>,
  val similarGroups: List<DuplicateGroup>,
  val oldScreenshots: List<IndexedFile>,
  val largeFiles: List<IndexedFile>,
  val scannedFiles: Int,
  val tookMs: Long,
) {
  val totalReclaimableExactBytes: Long get() = exactGroups.sumOf { it.reclaimableBytes }
  val totalReclaimableSimilarBytes: Long get() = similarGroups.sumOf { it.reclaimableBytes }
  val totalOldScreenshotsBytes: Long get() = oldScreenshots.sumOf { it.sizeBytes }
  val totalLargeFilesBytes: Long get() = largeFiles.sumOf { it.sizeBytes }
}

data class SimilarMatch(
  val file: IndexedFile,
  val similarity: Float,
)

data class TrashOutcome(
  val trashedIds: List<Long>,
  val trashedBytes: Long,
  val failedPaths: List<String>,
  val errors: Map<String, String> = emptyMap(),
)

/**
 * Transparent, deterministic Smart-Keep ranking for exact duplicates and visual near-duplicates.
 * Never blindly chooses the newest `mtime` (which is usually the duplicate copy!).
 *
 * Precedence:
 *  1. Higher pixel area (`width * height`) + lossless/original format priority (`dng/raw/cr2/nef/arw/heic/png/tiff` > `jpg/jpeg/webp`)
 *  2. Earlier authentic creation date (`dateMillis > 0` else `modifiedMillis`)
 *  3. Organized path preference (penalizes `/Downloads/`, `/Desktop/`, `/WhatsApp/`, `/Trash/` and duplicate suffixes ` (1)`, ` (2)`, ` copy`, `_copy`)
 *  4. Larger byte size, then lowest `id`.
 */
object SmartKeepRanker {
  private val RAW_EXTS = setOf("dng", "raw", "cr2", "cr3", "nef", "arw", "orf", "rw2", "raf", "pef")
  private val LOSSLESS_EXTS = setOf("heic", "heif", "png", "tiff", "tif", "bmp", "wav", "flac", "aiff")
  private val STANDARD_EXTS = setOf("jpg", "jpeg", "webp", "gif", "pdf", "docx", "xlsx", "pptx", "mp4", "mov", "m4a", "mp3")

  private val INBOX_ANCESTOR_SEGMENTS = setOf("downloads", "desktop", "whatsapp", "whatsapp images", "trash")
  private val TEMP_LEAF_SEGMENTS = setOf("tmp", "temp")
  private val DUP_SUFFIX_RE = Regex("""(?i)(?:\s*\(\d+\)|\s+copy(?:\s+\d+)?|[_-]copy(?:\d+)?|\s*-\s*copy(?:\s*\(\d+\))?)$""")
  /** Detects OS-generated copy-suffixed parent folders (`degrees 2`, `Photos (1)`, `Backup copy`, `Assets - Copy`), avoiding years (`2025`) or versioned folders (`v2`, `Part 2`). */
  private val DUP_FOLDER_NUMERIC_RE = Regex(
    """(?i)^(?![\d\s-]+$).*(?<!\b(?:v|ver|version|part|pt|chapter|ch|phase|step|day|week|month|year|q|quarter|track|disc|vol|volume|season|ep|episode|round|stage|sprint|level|tier))\s+([2-9]|1\d)$""",
  )

  internal fun pathOf(file: IndexedFile): String =
    runCatching { Paths.get(URI(file.uri)).toFile().absolutePath }.getOrDefault(file.uri)

  /** Canonicalizes [folders] once for prefix matching against indexed file paths. */
  internal fun normalizeFolders(folders: Set<java.nio.file.Path>): List<java.nio.file.Path> =
    folders.map { p ->
      val f = p.toFile()
      runCatching { f.canonicalFile.toPath() }.getOrElse { p.toAbsolutePath().normalize() }
    }

  /** True when [file] lives directly inside or beneath any folder in [normalizedFolders]. */
  internal fun isUnderAnyNormalizedFolder(file: IndexedFile, normalizedFolders: List<java.nio.file.Path>): Boolean {
    if (normalizedFolders.isEmpty()) return false
    val raw = File(pathOf(file))
    val filePath = runCatching { raw.canonicalFile.toPath() }.getOrElse { raw.toPath().toAbsolutePath().normalize() }
    return normalizedFolders.any { folder -> filePath.startsWith(folder) }
  }

  private fun pixelArea(file: IndexedFile): Long {
    val w = file.width ?: 0
    val h = file.height ?: 0
    return if (w > 0 && h > 0) w.toLong() * h.toLong() else 0L
  }

  private fun formatTier(file: IndexedFile): Int {
    val dot = file.name.lastIndexOf('.')
    val ext = if (dot > 0 && dot < file.name.lastIndex) file.name.substring(dot + 1).lowercase(Locale.ROOT) else ""
    return when (ext) {
      in RAW_EXTS -> 4
      in LOSSLESS_EXTS -> 3
      in STANDARD_EXTS -> 2
      else -> 1
    }
  }

  private fun authenticDate(file: IndexedFile): Long =
    if (file.dateMillis > 0L) file.dateMillis else file.modifiedMillis

  /**
   * Higher is better:
   *  - `2` = clean organized folder (`degrees/large/`)
   *  - `1` = duplicate-suffixed organized folder (`degrees 2/large/`, `Photos (1)/`, `Archive copy/`)
   *  - `0` = inbox/temp/WhatsApp/Downloads/Desktop/Trash
   *  - `-1` = inbox + duplicate-suffixed subfolder (`Downloads/degrees 2/`)
   */
  internal fun folderScore(file: IndexedFile): Int {
    val fullPath = pathOf(file).replace('\\', '/')
    val segments = fullPath.split('/').dropLast(1).filter { it.isNotEmpty() } // parent folders only
    val isInbox = segments.any { seg ->
      val lower = seg.lowercase(Locale.ROOT)
      lower in INBOX_ANCESTOR_SEGMENTS || "whatsapp" in lower
    } || (segments.lastOrNull()?.lowercase(Locale.ROOT) in TEMP_LEAF_SEGMENTS)
    val hasCopyFolder = segments.any { seg ->
      val trimmed = seg.trim()
      trimmed.isNotEmpty() && (DUP_SUFFIX_RE.containsMatchIn(trimmed) || DUP_FOLDER_NUMERIC_RE.matches(trimmed))
    }
    return when {
      !isInbox && !hasCopyFolder -> 2
      !isInbox && hasCopyFolder -> 1
      isInbox && !hasCopyFolder -> 0
      else -> -1
    }
  }

  /** Higher is better: 1 = clean original filename, 0 = duplicate copy suffix (` (1)`, ` (2)`, ` copy`, `_copy`). */
  internal fun nameScore(file: IndexedFile): Int {
    val stem = file.name.substringBeforeLast('.', file.name).trim()
    return if (DUP_SUFFIX_RE.containsMatchIn(stem)) 0 else 1
  }

  private val COMPARATOR: Comparator<IndexedFile> = Comparator { a, b ->
    // 1a. Higher pixel area wins
    val areaCmp = pixelArea(b).compareTo(pixelArea(a))
    if (areaCmp != 0) return@Comparator areaCmp
    // 1b. Lossless / RAW / original format wins
    val fmtCmp = formatTier(b).compareTo(formatTier(a))
    if (fmtCmp != 0) return@Comparator fmtCmp
    // 2. Earlier authentic creation date wins (positive timestamps only)
    val da = authenticDate(a)
    val db = authenticDate(b)
    if (da > 0L && db > 0L && da != db) return@Comparator da.compareTo(db)
    // 3a. Organized folder beats Downloads/Desktop/WhatsApp/Trash
    val folderCmp = folderScore(b).compareTo(folderScore(a))
    if (folderCmp != 0) return@Comparator folderCmp
    // 3b. Cleaner filename beats ` (1)`, ` copy`, `_copy`
    val nameCmp = nameScore(b).compareTo(nameScore(a))
    if (nameCmp != 0) return@Comparator nameCmp
    // 4a. Larger byte size wins
    val sizeCmp = b.sizeBytes.compareTo(a.sizeBytes)
    if (sizeCmp != 0) return@Comparator sizeCmp
    // 4b. Lowest id tie-breaker
    a.id.compareTo(b.id)
  }

  /** Orders [files] best-to-keep first and explains the decisive [KeepReason] separating winner from runner-up. */
  fun rank(files: List<IndexedFile>): Pair<List<IndexedFile>, KeepReason> {
    if (files.size <= 1) return files to KeepReason.ORIGINAL_DATE
    val sorted = files.sortedWith(COMPARATOR)
    val best = sorted[0]
    val next = sorted[1]
    val reason = when {
      pixelArea(best) > pixelArea(next) || formatTier(best) > formatTier(next) -> KeepReason.HIGHEST_RES
      authenticDate(best) > 0L && authenticDate(next) > 0L && authenticDate(best) < authenticDate(next) -> KeepReason.ORIGINAL_DATE
      folderScore(best) > folderScore(next) -> KeepReason.ORGANIZED_FOLDER
      nameScore(best) > nameScore(next) -> KeepReason.CLEANER_NAME
      best.sizeBytes > next.sizeBytes -> KeepReason.LARGER_FILE
      else -> KeepReason.ORIGINAL_DATE
    }
    return sorted to reason
  }
}
