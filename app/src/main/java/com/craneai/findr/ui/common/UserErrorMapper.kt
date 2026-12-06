package com.craneai.findr.ui.common

import android.content.Context
import androidx.annotation.StringRes
import com.craneai.findr.R
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.util.Locale

/**
 * Translates JVM/Android/SQLite exceptions into warm, localized, zero-jargon user messages.
 *
 * Raw `throwable.message` strings (such as `"Java heap space"`, `"SQLITE_BUSY"`, or file paths) must NEVER be shown
 * directly in Compose banners, dialogs, or snackbars; log sanitized diagnostics and display [toUserMessage] instead.
 */
object UserErrorMapper {
  private const val MAX_CAUSE_DEPTH = 6

  @StringRes
  fun toStringRes(
    throwable: Throwable,
    @StringRes fallbackRes: Int = R.string.err_generic_action_failed,
  ): Int {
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
    return fallbackRes
  }

  fun toUserMessage(
    context: Context,
    throwable: Throwable,
    @StringRes fallbackRes: Int = R.string.err_generic_action_failed,
  ): String {
    val resId = toStringRes(throwable, fallbackRes)
    val appName = context.getString(R.string.app_name)
    return context.getString(resId, appName)
  }

  private fun mapSingle(err: Throwable): Int? {
    if (err is OutOfMemoryError) return R.string.err_out_of_memory
    if (err is AccessDeniedException || err is SecurityException) return R.string.err_permission_denied
    if (err is NoSuchFileException || err is FileNotFoundException) return R.string.err_file_missing

    val msg = err.message.orEmpty().lowercase(Locale.ROOT)
    val cls = err.javaClass.name.lowercase(Locale.ROOT)

    if (err is IOException && (
        "no space left" in msg ||
          "disk full" in msg ||
          "not enough space" in msg ||
          "enospc" in msg
        )
    ) {
      return R.string.err_disk_full
    }

    if ("sqlite" in cls || "sqlite_busy" in msg || "sqlite_locked" in msg || "database is locked" in msg) {
      return R.string.err_index_busy
    }

    if ("permission denied" in msg || "access is denied" in msg || "operation not permitted" in msg) {
      return R.string.err_permission_denied
    }

    if ("java heap space" in msg || "out of memory" in msg) {
      return R.string.err_out_of_memory
    }

    return null
  }
}
