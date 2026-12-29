package trawl.desktop

/**
 * The plural category of a whole number, per language, from the CLDR rules for the languages the app ships. A string that depends on a
 * count has one key per category (`key_one`, `key_other`, and for a language that needs them `key_zero`, `key_two`, `key_few`,
 * `key_many`); `other` is the one every language must have. A language this table does not know uses English's rule, so a translator
 * who needs more forms adds the language here and the extra keys to the language's file; no Kotlin elsewhere changes.
 */
object Plurals {
  fun category(language: String, n: Long): String {
    val a = Math.abs(n)
    val base = language.substringBefore('-').substringBefore('_').lowercase(java.util.Locale.ROOT)
    val mod10 = a % 10L
    val mod100 = a % 100L
    return when (base) {
      // CLDR v45 invariant "other" languages (no cardinal plural distinction).
      "yo", "zh", "ja", "ko", "vi", "th", "id", "ms", "my", "km", "lo", "jv", "su", "ig", "wo", "bm" -> "other"
      // CLDR v45 0..1 -> one, else other.
      "fr", "pt", "am", "zu", "hi", "bn", "fa", "gu", "kn", "pa", "ti", "ln", "mg", "ak", "ff", "hy", "si" ->
        if (a == 0L || a == 1L) "one" else "other"
      // CLDR v45 Filipino / Tagalog integer rule (v=0): 1..3 or last digit not 4, 6, 9 -> one.
      "fil", "tl" -> if (a in 1L..3L || (mod10 != 4L && mod10 != 6L && mod10 != 9L)) "one" else "other"
      // CLDR v45 East / South Slavic (1 файл, 2-4 файла, 5-20 файлов).
      "ru", "uk", "be", "hr", "sr", "bs" -> when {
        mod10 == 1L && mod100 != 11L -> "one"
        mod10 in 2L..4L && mod100 !in 12L..14L -> "few"
        else -> "many"
      }
      // CLDR v45 Polish integer rule.
      "pl" -> when {
        a == 1L -> "one"
        mod10 in 2L..4L && mod100 !in 12L..14L -> "few"
        else -> "many"
      }
      // CLDR v45 Czech & Slovak integer rule.
      "cs", "sk" -> when {
        a == 1L -> "one"
        a in 2L..4L -> "few"
        else -> "other"
      }
      // CLDR v45 Slovenian integer rule.
      "sl" -> when {
        mod100 == 1L -> "one"
        mod100 == 2L -> "two"
        mod100 in 3L..4L -> "few"
        else -> "other"
      }
      // CLDR v45 Lithuanian integer rule.
      "lt" -> when {
        mod10 == 1L && mod100 !in 11L..19L -> "one"
        mod10 in 2L..9L && mod100 !in 11L..19L -> "few"
        else -> "other"
      }
      // CLDR v45 Latvian integer rule.
      "lv" -> when {
        mod10 == 0L || mod100 in 11L..19L -> "zero"
        mod10 == 1L && mod100 != 11L -> "one"
        else -> "other"
      }
      // CLDR v45 Romanian integer rule.
      "ro" -> when {
        a == 1L -> "one"
        a == 0L || mod100 in 1L..19L -> "few"
        else -> "other"
      }
      // CLDR v45 Irish integer rule.
      "ga" -> when {
        a == 1L -> "one"
        a == 2L -> "two"
        a in 3L..6L -> "few"
        a in 7L..10L -> "many"
        else -> "other"
      }
      // CLDR v45 Welsh integer rule.
      "cy" -> when (a) {
        0L -> "zero"
        1L -> "one"
        2L -> "two"
        3L -> "few"
        6L -> "many"
        else -> "other"
      }
      // CLDR v45 Hebrew modern integer rule.
      "he", "iw" -> when (a) {
        1L -> "one"
        2L -> "two"
        else -> "other"
      }
      // CLDR v45 Arabic 6-form rule.
      "ar" -> when {
        a == 0L -> "zero"
        a == 1L -> "one"
        a == 2L -> "two"
        mod100 in 3L..10L -> "few"
        mod100 in 11L..99L -> "many"
        else -> "other"
      }
      // CLDR v45 default (one: n==1, other: else): en, de, es, it, nl, sv, da, nb, fi, el, ca, eu, gl, et, bg, af, sw,
      // lg, rw, rn, nyn, ach, teo, lgg, ha, so, xh, st, tn, sn, ny, om, ts, ee, ta, te, ml, mr, or, ne, ur, ps, ku, tg,
      // tr, az, kk, uz, ky, ka, hu.
      else -> if (a == 1L) "one" else "other"
    }
  }

  /** The English noun form for [n], for text that is always English (the diagnostics report). */
  fun english(n: Long, one: String, other: String): String = if (category("en", n) == "one") one else other
}
