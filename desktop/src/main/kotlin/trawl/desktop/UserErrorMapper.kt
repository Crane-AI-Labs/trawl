package trawl.desktop

import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.util.Locale

/**
 * Translates JVM/OS/SQLite exceptions into warm, localized, zero-jargon user messages.
 *
 * Raw `throwable.message` strings (such as `"Java heap space"`, `"SQLITE_BUSY"`, or OS paths) must NEVER be displayed
 * directly in Compose UI banners or toasts; log full sanitized stack traces via [AppLog.logException] and display
 * [toUserMessage] instead.
 */
object UserErrorMapper {
  private const val MAX_CAUSE_DEPTH = 6

  fun toUserMessage(throwable: Throwable, fallbackKey: String = "clean_error_failed"): String {
    var cur: Throwable? = throwable
    var depth = 0
    while (cur != null && depth < MAX_CAUSE_DEPTH) {
      val mapped = mapSingle(cur)
      if (mapped != null) return mapped
      val next = cur.cause
      if (next === cur) break
      cur = next
      depth++
    }
    return t(fallbackKey)
  }

  private fun mapSingle(err: Throwable): String? {
    if (err is OutOfMemoryError) return t("err_out_of_memory")
    if (err is AccessDeniedException || err is SecurityException) return t("err_permission_denied")
    if (err is NoSuchFileException || err is FileNotFoundException) return t("err_file_missing")

    val msg = err.message.orEmpty().lowercase(Locale.ROOT)
    val cls = err.javaClass.name.lowercase(Locale.ROOT)

    if (err is IOException && (
        "no space left" in msg ||
          "disk full" in msg ||
          "not enough space" in msg ||
          "enospc" in msg
        )
    ) {
      return t("err_disk_full")
    }

    if ("sqlite" in cls || "sqlite_busy" in msg || "sqlite_locked" in msg || "database is locked" in msg) {
      return t("err_index_busy")
    }

    if ("permission denied" in msg || "access is denied" in msg || "operation not permitted" in msg) {
      return t("err_permission_denied")
    }

    if ("java heap space" in msg || "out of memory" in msg) {
      return t("err_out_of_memory")
    }

    return null
  }
}
