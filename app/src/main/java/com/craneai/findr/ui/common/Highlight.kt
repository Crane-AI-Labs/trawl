package com.craneai.findr.ui.common

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.craneai.findr.core.HighlightMarkers

/** One run of a snippet; `matched` runs were wrapped in [HighlightMarkers.OPEN] / [HighlightMarkers.CLOSE]. */
data class SnippetRun(val text: String, val matched: Boolean)

/**
 * Splits a highlighted snippet into runs.
 * FTS5 snippets wrap matched terms in non-printable `\u0001` / `\u0002` control markers so literal
 * Russian/French guillemets (`«` / `»`) in semantic-only or keyword snippets are never stripped or
 * falsely highlighted.
 */
fun parseSnippet(snippet: String): List<SnippetRun> {
  val runs = ArrayList<SnippetRun>()
  val buf = StringBuilder()
  var matched = false
  fun flush() {
    if (buf.isNotEmpty()) runs += SnippetRun(buf.toString(), matched)
    buf.clear()
  }
  for (c in snippet) {
    when (c) {
      HighlightMarkers.OPEN -> { flush(); matched = true }
      HighlightMarkers.CLOSE -> { flush(); matched = false }
      else -> buf.append(c)
    }
  }
  flush()
  return runs
}

fun highlightedSnippet(snippet: String, style: SpanStyle): AnnotatedString = buildAnnotatedString {
  for (run in parseSnippet(snippet)) {
    if (run.matched) withStyle(style) { append(run.text) } else append(run.text)
  }
}

/** The plain words of a snippet with the markers removed, for TalkBack. */
fun plainSnippet(snippet: String): String = parseSnippet(snippet).joinToString("") { it.text }
