package com.craneai.findr.core

/**
 * Non-printable control delimiters used by FTS5 `snippet()` to mark matched runs without colliding
 * with native Russian/French guillemets (`«` / `»`) or any visible user text.
 *
 * Legacy snippets emitted before PR 1 (or fixture strings using `«`/`»`) are handled only when
 * the snippet contains no `\u0001`/`\u0002` markers and the caller explicitly opts into legacy parsing;
 * all live FTS5 snippets use [OPEN] and [CLOSE].
 */
object HighlightMarkers {
  const val OPEN: Char = '\u0001'
  const val CLOSE: Char = '\u0002'
  const val OPEN_STR: String = "\u0001"
  const val CLOSE_STR: String = "\u0002"

  /** Strips stray control highlight markers from raw document/OCR/transcript text before FTS5 ingest. */
  fun stripControlMarkers(text: String): String {
    if (text.indexOf(OPEN) < 0 && text.indexOf(CLOSE) < 0) return text
    val sb = StringBuilder(text.length)
    for (c in text) {
      if (c != OPEN && c != CLOSE) sb.append(c)
    }
    return sb.toString()
  }

  /** True when [snippet] contains a live control highlight marker ([OPEN]). */
  fun hasHighlight(snippet: String?): Boolean = snippet != null && snippet.indexOf(OPEN) >= 0

  /** Removes highlight markers from [snippet] while preserving literal `«` and `»` untouched. */
  fun stripFromSnippet(snippet: String): String {
    if (snippet.indexOf(OPEN) >= 0 || snippet.indexOf(CLOSE) >= 0) {
      return stripControlMarkers(snippet)
    }
    return snippet
  }
}
