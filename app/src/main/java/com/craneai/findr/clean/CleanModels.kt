package com.craneai.findr.clean

import com.craneai.findr.core.IndexedFile
import java.io.File
import java.net.URI
import java.util.Locale

/** Top-level 2-segment tabs of the mobile-first Android Clean & Organize Hub. */
enum class CleanHubTab {
  CLEAN,
  ORGANIZE,
}

/** Storage reclaim categories on the Clean tab. */
enum class CleanBucket {
  EXACT_DUPLICATES,
  SIMILAR_PHOTOS,
  LARGE_FILES,
  OLD_SCREENSHOTS,
}

/** Transparent explanation of why [SmartKeepRanker] or [DuplicateSafetyGuard] pinned an item as KEEP. */
enum class KeepReason {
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
  val matchPercent: Int? = null,
)

data class CleanSnapshot(
  val exactGroups: List<DuplicateGroup>,
  val similarGroups: List<DuplicateGroup>,
  val largeFiles: List<IndexedFile>,
  val oldScreenshots: List<IndexedFile>,
  val scannedFiles: Int,
  val imageVectorsAvailable: Int,
  val tookMs: Long,
) {
  val totalReclaimableExactBytes: Long get() = exactGroups.sumOf { it.reclaimableBytes }
  val totalReclaimableSimilarBytes: Long get() = similarGroups.sumOf { it.reclaimableBytes }
  val totalLargeFilesBytes: Long get() = largeFiles.sumOf { it.sizeBytes }
  val totalOldScreenshotsBytes: Long get() = oldScreenshots.sumOf { it.sizeBytes }

  /** Total safe auto-reclaimable bytes across exact duplicates, similar burst photos, and old screenshots. */
  val totalQuickReclaimBytes: Long
    get() = totalReclaimableExactBytes + totalReclaimableSimilarBytes + totalOldScreenshotsBytes

  /** Count of recommended extra copies across exact + similar groups plus old screenshots. */
  val totalQuickReclaimCount: Int
    get() = exactGroups.sumOf { g -> g.items.count { !it.keepRecommended } } +
      similarGroups.sumOf { g -> g.items.count { !it.keepRecommended } } +
      oldScreenshots.size

  val hasAnyFindings: Boolean
    get() = exactGroups.isNotEmpty() || similarGroups.isNotEmpty() || largeFiles.isNotEmpty() || oldScreenshots.isNotEmpty()
}

data class TrashOutcome(
  val trashedIds: List<Long>,
  val trashedBytes: Long,
  val failedNames: List<String> = emptyList(),
  val errors: Map<String, String> = emptyMap(),
)

/**
 * Resolves an [IndexedFile]'s real path on shared storage (or `file://` path in unit tests) so
 * [DuplicateSafetyGuard], [SmartKeepRanker], and [DuplicateScanner] inspect authentic folder hierarchies
 * even when [IndexedFile.uri] is an opaque Android `content://media/...` URI.
 */
object CleanPathResolver {
  fun resolvePath(file: IndexedFile, storageRoot: File): String {
    if (file.uri.startsWith("file://", ignoreCase = true)) {
      val fromUri = runCatching { File(URI(file.uri)).absolutePath }.getOrNull()
      if (!fromUri.isNullOrBlank()) return fromUri
    }
    val relFolder = file.relativePath.replace('\\', '/').trim('/').let { rel ->
      if (rel == file.name || rel.endsWith("/${file.name}")) rel.removeSuffix(file.name).trim('/') else rel
    }
    val base = storageRoot.absolutePath.trimEnd('/')
    return if (relFolder.isEmpty()) "$base/${file.name}" else "$base/$relFolder/${file.name}"
  }

  fun resolveDiskFile(file: IndexedFile, storageRoot: File): File =
    File(resolvePath(file, storageRoot))
}

/**
 * Transparent, deterministic Smart-Keep ranking for exact duplicates and visual near-duplicates.
 * Mirrors Desktop's `trawl.desktop.clean.SmartKeepRanker` (`0aad5d84` -> `337644b6`):
 * never blindly keeps the newest `mtime` (which is usually the duplicate copy!).
 *
 * Precedence:
 *  1. Higher pixel area (`width * height`) + lossless/RAW format priority
 *  2. Earlier authentic creation date (`dateMillis > 0` else `modifiedMillis`)
 *  3. Organized folder preference (clean organized folder `2` > copy-suffixed folder `1` > inbox `0` > inbox+copy `-1`)
 *  4. Cleaner filename (`1`) beats copy suffixes (` (1)`, ` (2)`, ` copy`, `_copy` -> `0`)
 *  5. Larger byte size, then lowest `id`.
 */
object SmartKeepRanker {
  private val RAW_EXTS = setOf("dng", "raw", "cr2", "cr3", "nef", "arw", "orf", "rw2", "raf", "pef")
  private val LOSSLESS_EXTS = setOf("heic", "heif", "png", "tiff", "tif", "bmp", "wav", "flac", "aiff")
  private val STANDARD_EXTS = setOf("jpg", "jpeg", "webp", "gif", "pdf", "docx", "xlsx", "pptx", "mp4", "mov", "m4a", "mp3")

  private val INBOX_SEGMENTS = setOf(
    "download",
    "downloads",
    "desktop",
    "whatsapp",
    "whatsapp images",
    "whatsapp documents",
    "whatsapp video",
    "screenshots",
    "trash",
    "tmp",
    "temp",
  )

  private val DUP_SUFFIX_RE = Regex("""(?i)(?:\s*\(\d+\)|\s+copy(?:\s+\d+)?|[_-]copy(?:\d+)?|\s*-\s*copy(?:\s*\(\d+\))?)$""")

  /** Detects OS-generated copy-suffixed parent folders (`degrees 2`, `Photos (1)`, `Backup copy`) while sparing years (`2025`) and parts (`Part 2`). */
  private val DUP_FOLDER_NUMERIC_RE = Regex(
    """(?i)^(?![\d\s-]+$).*(?<!\b(?:v|ver|version|part|pt|chapter|ch|phase|step|day|week|month|year|q|quarter|track|disc|vol|volume|season|ep|episode|round|stage|sprint|level|tier))\s+([2-9]|1\d)$""",
  )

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
   *  - `2` = clean organized folder (`Documents/Invoices/`, `DCIM/Camera/`)
   *  - `1` = copy-suffixed organized folder (`Documents/Invoices 2/`, `Photos (1)/`)
   *  - `0` = inbox/temp/Download/WhatsApp/Screenshots
   *  - `-1` = inbox + copy-suffixed subfolder (`Download/Invoices 2/`)
   */
  internal fun folderScore(file: IndexedFile, storageRoot: File = OrganizeEngine.defaultStorageRoot()): Int {
    val rel = file.relativePath.replace('\\', '/').trim('/')
    val segments = if (rel.isNotEmpty()) {
      rel.split('/').filter { it.isNotEmpty() && !it.equals(file.name, ignoreCase = true) }
    } else {
      CleanPathResolver.resolvePath(file, storageRoot).replace('\\', '/').split('/').dropLast(1)
    }
    val isInbox = segments.any { seg ->
      val lower = seg.lowercase(Locale.ROOT)
      lower in INBOX_SEGMENTS || "whatsapp" in lower
    }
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

  internal fun nameScore(file: IndexedFile): Int {
    val stem = file.name.substringBeforeLast('.', file.name).trim()
    return if (DUP_SUFFIX_RE.containsMatchIn(stem)) 0 else 1
  }

  private fun comparator(storageRoot: File): Comparator<IndexedFile> = Comparator { a, b ->
    val areaCmp = pixelArea(b).compareTo(pixelArea(a))
    if (areaCmp != 0) return@Comparator areaCmp
    val fmtCmp = formatTier(b).compareTo(formatTier(a))
    if (fmtCmp != 0) return@Comparator fmtCmp
    val da = authenticDate(a)
    val db = authenticDate(b)
    if (da > 0L && db > 0L && da != db) return@Comparator da.compareTo(db)
    val folderCmp = folderScore(b, storageRoot).compareTo(folderScore(a, storageRoot))
    if (folderCmp != 0) return@Comparator folderCmp
    val nameCmp = nameScore(b).compareTo(nameScore(a))
    if (nameCmp != 0) return@Comparator nameCmp
    val sizeCmp = b.sizeBytes.compareTo(a.sizeBytes)
    if (sizeCmp != 0) return@Comparator sizeCmp
    a.id.compareTo(b.id)
  }

  /** Orders [files] best-to-keep first and returns the decisive [KeepReason] separating winner from runner-up. */
  fun rank(files: List<IndexedFile>, storageRoot: File = OrganizeEngine.defaultStorageRoot()): Pair<List<IndexedFile>, KeepReason> {
    if (files.size <= 1) return files to KeepReason.ORIGINAL_DATE
    val sorted = files.sortedWith(comparator(storageRoot))
    val best = sorted[0]
    val next = sorted[1]
    val reason = when {
      pixelArea(best) > pixelArea(next) || formatTier(best) > formatTier(next) -> KeepReason.HIGHEST_RES
      authenticDate(best) > 0L && authenticDate(next) > 0L && authenticDate(best) < authenticDate(next) -> KeepReason.ORIGINAL_DATE
      folderScore(best, storageRoot) > folderScore(next, storageRoot) -> KeepReason.ORGANIZED_FOLDER
      nameScore(best) > nameScore(next) -> KeepReason.CLEANER_NAME
      best.sizeBytes > next.sizeBytes -> KeepReason.LARGER_FILE
      else -> KeepReason.ORIGINAL_DATE
    }
    return sorted to reason
  }
}
