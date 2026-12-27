package com.craneai.findr.lang

/**
 * Coarse Unicode script classification used by [ScriptNormalizer] to apply
 * script-appropriate folding without cross-script corruption (for example,
 * never applying Unicode NFD diacritic stripping to Cyrillic `й`, `ї`, or `ў`).
 */
enum class UnicodeScript {
  LATIN,
  CYRILLIC,
  ARABIC,
  CJK,
  DEVANAGARI,
  ETHIOPIC,
  OTHER,
  ;

  companion object {
    fun classifyCodePoint(cp: Int): UnicodeScript = when {
      cp in 0x0041..0x024F || cp in 0x1E00..0x1EFF || cp in 0x2C60..0x2C7F -> LATIN
      cp in 0x0400..0x052F || cp in 0x2DE0..0x2DFF || cp in 0xA640..0xA69F -> CYRILLIC
      cp in 0x0600..0x06FF || cp in 0x0750..0x077F || cp in 0x08A0..0x08FF ||
        cp in 0xFB50..0xFDFF || cp in 0xFE70..0xFEFF -> ARABIC
      isCjkIdeograph(cp) || cp in 0xAC00..0xD7AF || cp in 0x1100..0x11FF || cp in 0x3130..0x318F -> CJK
      cp in 0x0900..0x097F || cp in 0xA8E0..0xA8FF -> DEVANAGARI
      cp in 0x1200..0x137F || cp in 0x1380..0x139F || cp in 0x2D80..0x2DDF -> ETHIOPIC
      else -> OTHER
    }

    /** Han ideographs and Japanese Kana (scripts written without inter-word spaces that need bigram indexing). */
    fun isCjkIdeograph(cp: Int): Boolean =
      cp in 0x4E00..0x9FFF ||
        cp in 0x3400..0x4DBF ||
        cp in 0x20000..0x2A6DF ||
        cp in 0xF900..0xFAFF ||
        cp in 0x3040..0x309F ||
        cp in 0x30A0..0x30FF ||
        cp in 0x31F0..0x31FF

    /** Returns the dominant alphabetic script of [token], ignoring digits and combining marks. */
    fun classifyToken(token: String): UnicodeScript {
      var i = 0
      while (i < token.length) {
        val cp = token.codePointAt(i)
        if (Character.isLetter(cp)) {
          val script = classifyCodePoint(cp)
          if (script != OTHER) return script
        }
        i += Character.charCount(cp)
      }
      return OTHER
    }
  }
}
