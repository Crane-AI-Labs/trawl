package com.craneai.findr.ui.common

import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

/** Pure formatting helpers (no Android types) so they can be unit-tested on the JVM. */

/** 42_000 -> "0:42", 3_725_000 -> "1:02:05". */
fun formatDuration(ms: Long): String {
  val totalSeconds = max(0L, ms) / 1000
  val h = totalSeconds / 3600
  val m = (totalSeconds % 3600) / 60
  val s = totalSeconds % 60
  return if (h > 0) "%d:%02d:%02d".format(Locale.ROOT, h, m, s) else "%d:%02d".format(Locale.ROOT, m, s)
}

/** Decimal units, because that is how phone storage screens count: 388_000_000 -> "388 MB". */
fun formatBytes(bytes: Long): String {
  if (bytes < 1_000) return "$bytes B"
  val units = listOf("KB", "MB", "GB", "TB")
  var value = bytes.toDouble()
  var unit = -1
  while (value >= 1_000 && unit < units.lastIndex) {
    value /= 1_000
    unit++
  }
  return when {
    value >= 100 || unit == 0 -> "%.0f %s".format(Locale.ROOT, value, units[unit])
    value >= 10 -> "%.0f %s".format(Locale.ROOT, value, units[unit])
    else -> "%.1f %s".format(Locale.ROOT, value, units[unit])
  }
}

fun formatCount(n: Int): String = NumberFormat.getIntegerInstance().format(n)

/** Medium localized calendar date (e.g. "Dec 4, 2026"), or empty when [ms] is non-positive. */
fun formatShortDate(ms: Long): String =
  if (ms <= 0L) "" else DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault()).format(Date(ms))

/** What the ETA says, as parts the UI turns into words in the right language. */
sealed interface Eta {
  data object UnderAMinute : Eta
  data class Minutes(val minutes: Int) : Eta
  /** A range, because the rate swings with heat: "5-8 h". `low == high` collapses to a single value. */
  data class Hours(val low: Int, val high: Int) : Eta
}

/**
 * Never a falsely precise countdown: under ~90 minutes we say "about N min", beyond that a range of hours that
 * widens with distance, since the measured rate moves with temperature and use.
 */
fun etaOf(seconds: Long): Eta {
  val s = max(0L, seconds)
  return when {
    s < 60 -> Eta.UnderAMinute
    s < 90 * 60 -> Eta.Minutes(((s + 30) / 60).toInt())
    else -> {
      val hours = s / 3600.0
      val low = max(1, (hours * 0.8).roundToLong().toInt())
      val high = max(low, (hours * 1.25).roundToLong().toInt())
      Eta.Hours(low, high)
    }
  }
}

/** Fraction in 0..1, safe for empty totals. */
fun fraction(part: Int, whole: Int): Float = if (whole <= 0) 0f else (part.toFloat() / whole).coerceIn(0f, 1f)

enum class DayBucket { TODAY, YESTERDAY, THIS_WEEK, EARLIER }

/** Coarse recency bucket for the "Recent" list. Uses the device's calendar days, passed in as epoch-day numbers. */
fun dayBucket(epochDayOfFile: Long, epochDayNow: Long): DayBucket = when (epochDayNow - epochDayOfFile) {
  in Long.MIN_VALUE..0L -> DayBucket.TODAY
  1L -> DayBucket.YESTERDAY
  in 2L..6L -> DayBucket.THIS_WEEK
  else -> DayBucket.EARLIER
}

private val REMOVABLE_VOLUME_ID_RE = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{2,63}$")
private val NON_VOLUME_DOC_PREFIXES = setOf(
  "raw", "msf", "msd", "image", "video", "audio", "document", "tree", "content", "http", "https",
)

/** True when a SAF tree URI belongs to Android's local device/SD-card provider (rejects cloud drives). */
fun isExternalStorageAuthority(authority: String?): Boolean =
  authority.equals("com.android.externalstorage.documents", ignoreCase = true)

/** True when [volumeId] is a valid Android removable storage volume identifier (e.g. `9016-4EF8`, `1234-ABCD`). */
internal fun isRemovableVolumeId(volumeId: String): Boolean =
  volumeId.lowercase(Locale.ROOT) !in NON_VOLUME_DOC_PREFIXES && REMOVABLE_VOLUME_ID_RE.matches(volumeId)

/**
 * Extracts a safe device-relative folder path from an `ExternalStorageProvider` SAF document id:
 * - `"primary:DCIM/Private"` -> `"DCIM/Private"`
 * - `"home:Книги"` -> `"Documents/Книги"`, `"home:"` -> `"Documents"`
 * - `"9016-4EF8:пробная"` -> `"пробная"` (removable SD card / USB volume, full UTF-8/Cyrillic support)
 * Returns null for volume roots (`"primary:"`, `"9016-4EF8:"`), virtual prefixes (`"document:123"`), or traversal (`..`).
 */
fun relativeFolderFromDocumentId(documentId: String): String? {
  val parts = documentId.split(":", limit = 2)
  if (parts.size != 2) return null
  val volume = parts[0].trim()
  val rel = parts[1].replace('\\', '/').trim('/')
  if (rel.any { it.code < 0x20 || it == ':' }) return null
  val segments = if (rel.isEmpty()) emptyList() else rel.split('/')
  if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
  return when {
    volume.equals("primary", ignoreCase = true) -> rel.takeIf { it.isNotEmpty() }
    volume.equals("home", ignoreCase = true) -> if (rel.isEmpty()) "Documents" else "Documents/$rel"
    isRemovableVolumeId(volume) -> rel.takeIf { it.isNotEmpty() }
    else -> null
  }
}
