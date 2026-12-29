package com.craneai.findr.lang

import com.craneai.findr.core.HighlightMarkers
import com.craneai.findr.search.SnippetEdges
import java.text.Normalizer
import java.util.Locale

/**
 * Pure-Kotlin (<50 KB, zero CGO) multilingual normalizer, stemmer, and sparse fold generator
 * for Trawl's Dual-Layer FTS5 architecture (Schema v10):
 *
 *  - Layer 1 (`fts`, `unicode61 remove_diacritics 0`): lossless exact-form index preserving
 *    Russian `ё` vs `е`, Cyrillic `й/ї/ў`, French/German/Spanish/Yoruba diacritics, and Arabic harakat.
 *  - Layer 2 (`fts_fold`, `content='', detail='none', unicode61 remove_diacritics 0`):
 *    contentless, sparse posting-only index storing ONLY tokens whose normalized/stemmed/bigram
 *    form differs from Layer 1 (or CJK overlapping bigrams).
 *
 * Script rules:
 *  - Cyrillic: explicit `ё -> е` ONLY (never NFD-strips `й`, `ї`, or `ў`) + pure-Kotlin BSD-3 Snowball Russian stemmer.
 *  - Latin: ligatures/special letters (`ß->ss`, `ł->l`, `đ->d`, `œ->oe`, `æ->ae`, `ø->o`, `ı->i`),
 *    NFD combining-mark strip, and pure-Kotlin Porter1 English stemmer.
 *  - Arabic: strips tatweel + harakat/tanwin, normalizes alef (`أ/إ/آ/ٱ->ا`), teh-marbuta (`ة->ه`),
 *    alef-maksura (`ى->ي`), hamza carriers (`ؤ->و`, `ئ->ي`), and strips proclitics (`وال`, `ال`, `و`).
 *  - CJK (Han/Kana): overlapping 2-char bigrams (plus 1-char unigram for single ideographs).
 *  - Devanagari / Ethiopic: Unicode NFC canonicalization.
 */
object ScriptNormalizer {

  /** Token span in UTF-16 code units inside a source string. */
  data class TokenSpan(val text: String, val start: Int, val end: Int)

  /**
   * Splits [text] on anything outside `[\p{L}\p{M}\p{N}]`, keeping combining marks attached to
   * their base letter (matching `Fusion.words` and `fts unicode61 remove_diacritics 0`).
   */
  fun tokenizeSpans(text: String): List<TokenSpan> {
    if (text.isEmpty()) return emptyList()
    val out = ArrayList<TokenSpan>()
    var tokStart = -1
    var i = 0
    while (i < text.length) {
      val cp = text.codePointAt(i)
      val charCount = Character.charCount(cp)
      val type = Character.getType(cp)
      val keep = Character.isLetterOrDigit(cp) ||
        (tokStart >= 0 && (type == Character.NON_SPACING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt()))
      if (keep) {
        if (tokStart < 0) tokStart = i
      } else if (tokStart >= 0) {
        out += TokenSpan(text.substring(tokStart, i), tokStart, i)
        tokStart = -1
      }
      i += charCount
    }
    if (tokStart >= 0) {
      out += TokenSpan(text.substring(tokStart, text.length), tokStart, text.length)
    }
    return out
  }

  /**
   * Computes the deduplicated, space-separated sparse fold payload for Layer 2 (`fts_fold`).
   * Emits ONLY tokens that differ from the raw lowercase Layer-1 tokens (plus CJK bigrams).
   * Returns `""` when every token is already identically indexed in Layer 1.
   */
  fun buildSparseFold(name: String, body: String): String {
    if (name.isBlank() && body.isBlank()) return ""
    val seen = LinkedHashSet<String>()
    if (name.isNotBlank()) collectSparseFold(name, seen)
    if (body.isNotBlank()) collectSparseFold(body, seen)
    if (seen.isEmpty()) return ""
    return seen.joinToString(" ")
  }

  /**
   * Returns true iff [token] is a single token under SQLite FTS5 `unicode61 remove_diacritics 0`.
   * FTS5 `detail='none'` rejects multi-token phrases (tokens containing apostrophes `'`, hyphens,
   * or Indic `Mc` spacing combining marks), so only single-token folded forms enter `fts_fold`.
   */
  fun isSafeFoldToken(token: String): Boolean {
    if (token.isEmpty()) return false
    var i = 0
    while (i < token.length) {
      val cp = token.codePointAt(i)
      if (!Character.isLetterOrDigit(cp)) return false
      i += Character.charCount(cp)
    }
    return true
  }

  private fun collectSparseFold(text: String, out: LinkedHashSet<String>) {
    for (span in tokenizeSpans(text)) {
      val raw = span.text.lowercase(Locale.ROOT)
      if (raw.isEmpty()) continue
      // Handle embedded CJK ideograph runs (e.g. "東京tower" or "人工智能")
      if (containsCjkIdeograph(raw)) {
        for (bg in cjkBigrams(raw)) {
          if (bg != raw && isSafeFoldToken(bg)) out += bg
        }
      }
      val forms = foldTokenForms(raw)
      for (f in forms) {
        if (f.isNotEmpty() && f != raw && isSafeFoldToken(f)) out += f
      }
    }
  }

  /**
   * Returns all normalized/stemmed/bigram search tokens for a query [term] to query `fts_fold`.
   * Unlike [buildSparseFold], this INCLUDES a stem even when `stem == raw` (e.g. bare Russian
   * query `"договор"` -> `["договор"]`) so bare-stem queries recall inflected documents whose
   * `fts_fold` row stores `"договор"` for `"договору"`/`"договора"`.
   * Filters to [isSafeFoldToken] so `fts_fold` (`detail='none'`) never receives a multi-token phrase.
   */
  fun queryFoldTokens(term: String): List<String> {
    val raw = term.lowercase(Locale.ROOT).trim()
    if (raw.isEmpty()) return emptyList()
    val out = LinkedHashSet<String>()
    if (containsCjkIdeograph(raw)) {
      for (bg in cjkBigrams(raw)) {
        if (isSafeFoldToken(bg)) out += bg
      }
    }
    val forms = foldTokenForms(raw)
    for (f in forms) {
      if (isSafeFoldToken(f)) out += f
    }
    if (out.isEmpty() && isSafeFoldToken(raw)) out += raw
    return out.toList()
  }

  /**
   * Returns folded/stemmed tokens for a prefix query (`prefixLast = true`), including Porter1
   * English stemming (`"toy"` -> `"toi"` for prefix disambiguation) and script/diacritic folding.
   */
  fun queryPrefixFoldTokens(term: String): List<String> = queryFoldTokens(term)

  /**
   * Canonical primary folded form of a single lowercase token, used for contiguous stemmed/folded
   * phrase verification and verbatim fallback highlighting.
   */
  fun primaryFold(token: String): String {
    val raw = token.lowercase(Locale.ROOT)
    val forms = foldTokenForms(raw)
    return forms.lastOrNull() ?: raw
  }

  /**
   * Returns all normalized/stemmed forms for a single lowercase [raw] token in increasing
   * normalization order (e.g. diacritic-stripped form before stemmed form).
   */
  fun foldTokenForms(raw: String): List<String> {
    if (raw.isEmpty()) return emptyList()
    return when (UnicodeScript.classifyToken(raw)) {
      UnicodeScript.CYRILLIC -> foldCyrillic(raw)
      UnicodeScript.LATIN -> foldLatin(raw)
      UnicodeScript.ARABIC -> foldArabic(raw)
      UnicodeScript.DEVANAGARI, UnicodeScript.ETHIOPIC -> {
        val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
        if (nfc != raw) listOf(nfc) else listOf(raw)
      }
      UnicodeScript.CJK -> {
        val bgs = cjkBigrams(raw)
        if (bgs.isNotEmpty()) bgs else listOf(raw)
      }
      UnicodeScript.OTHER -> listOf(raw)
    }
  }

  // ---- Cyrillic: explicit ё -> е ONLY (never NFD-strip й/ї/ў) + Snowball Russian stemmer ----

  private fun foldCyrillic(raw: String): List<String> {
    // Explicit ё -> е ONLY. Never NFD-decompose Cyrillic so й (U+0439), ї (U+0457), ў (U+045E) remain distinct.
    val yoFolded = if (raw.indexOf('ё') >= 0) raw.replace('ё', 'е') else raw
    val stemmed = stemRussianSnowball(yoFolded)
    val out = ArrayList<String>(2)
    if (yoFolded != raw) out += yoFolded
    if (stemmed != yoFolded) out += stemmed
    if (out.isEmpty()) out += stemmed
    return out
  }

  // ---- Latin: special letters + NFD diacritic strip + Porter1 English stemmer ----

  private fun foldLatin(raw: String): List<String> {
    val folded = foldLatinDiacritics(raw)
    val stemmed = stemEnglishPorter(folded)
    val out = ArrayList<String>(2)
    if (folded != raw) out += folded
    if (stemmed != folded) out += stemmed
    if (out.isEmpty()) out += stemmed
    return out
  }

  internal fun foldLatinDiacritics(raw: String): String {
    var needsWork = false
    for (i in raw.indices) {
      if (raw[i].code >= 128) { needsWork = true; break }
    }
    if (!needsWork) return raw
    val expanded = StringBuilder(raw.length + 4)
    for (ch in raw) {
      when (ch) {
        'ß' -> expanded.append("ss")
        'ł' -> expanded.append('l')
        'đ' -> expanded.append('d')
        'œ' -> expanded.append("oe")
        'æ' -> expanded.append("ae")
        'ø' -> expanded.append('o')
        'ı' -> expanded.append('i')
        else -> expanded.append(ch)
      }
    }
    val nfd = Normalizer.normalize(expanded.toString(), Normalizer.Form.NFD)
    val sb = StringBuilder(nfd.length)
    for (i in nfd.indices) {
      val ch = nfd[i]
      if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) sb.append(ch)
    }
    return sb.toString()
  }

  // ---- Arabic: harakat/tanwin/tatweel strip + alef/teh-marbuta/yeh norm + proclitics (وال / ال / و) ----

  private fun foldArabic(raw: String): List<String> {
    val sb = StringBuilder(raw.length)
    for (ch in raw) {
      val code = ch.code
      // Strip tatweel and Arabic combining harakat / tanwin / shadda / Quranic marks
      if (ch == '\u0640' || code in 0x064B..0x065F || code == 0x0670 || code in 0x06D6..0x06ED) continue
      when (ch) {
        'أ', 'إ', 'آ', 'ٱ' -> sb.append('ا')
        'ى' -> sb.append('ي')
        'ة' -> sb.append('ه')
        'ؤ' -> sb.append('و')
        'ئ' -> sb.append('ي')
        else -> sb.append(ch)
      }
    }
    val norm = sb.toString()
    if (norm.isEmpty()) return listOf(raw)
    val out = LinkedHashSet<String>()
    out += norm
    // Strip common proclitics while preserving >= 3-letter root stem
    if (norm.startsWith("وال") && norm.length >= 6) {
      out += norm.substring(1) // ال...
      out += norm.substring(3) // bare stem
    } else if (norm.startsWith("ال") && norm.length >= 5) {
      out += norm.substring(2)
    } else if (norm.startsWith("و") && norm.length >= 4) {
      out += norm.substring(1)
    }
    return out.toList()
  }

  // ---- CJK overlapping 2-char bigrams + 1-char unigram ----

  private fun containsCjkIdeograph(s: String): Boolean {
    var i = 0
    while (i < s.length) {
      val cp = s.codePointAt(i)
      if (UnicodeScript.isCjkIdeograph(cp)) return true
      i += Character.charCount(cp)
    }
    return false
  }

  internal fun cjkBigrams(s: String): List<String> {
    val out = LinkedHashSet<String>()
    val run = ArrayList<Int>()
    fun flushRun() {
      if (run.size == 1) {
        out += String(Character.toChars(run[0]))
      } else if (run.size >= 2) {
        for (k in 0 until run.size - 1) {
          val sb = StringBuilder(4)
          sb.appendCodePoint(run[k])
          sb.appendCodePoint(run[k + 1])
          out += sb.toString()
        }
      }
      run.clear()
    }
    var i = 0
    while (i < s.length) {
      val cp = s.codePointAt(i)
      if (UnicodeScript.isCjkIdeograph(cp)) run += cp else flushRun()
      i += Character.charCount(cp)
    }
    flushRun()
    return out.toList()
  }

  // ---- Contiguous stemmed/folded phrase verification (preserves Porter + Russian/Arabic phrase bonus) ----

  /**
   * True when [body] contains [terms] contiguously in order under [foldTokenForms] normalization
   * (with optional prefix match on the last term when [prefixLast] is true).
   */
  fun containsFoldedPhrase(body: String, terms: List<String>, prefixLast: Boolean): Boolean {
    if (terms.size < 2 || body.isEmpty()) return false
    val spans = tokenizeSpans(body)
    if (spans.size < terms.size) return false
    val docForms = Array(spans.size) { idx ->
      val raw = spans[idx].text.lowercase(Locale.ROOT)
      val set = HashSet<String>(4)
      set += raw
      set.addAll(foldTokenForms(raw))
      set
    }
    val qForms = Array(terms.size) { idx ->
      val raw = terms[idx].lowercase(Locale.ROOT)
      val set = HashSet<String>(4)
      set += raw
      set.addAll(queryFoldTokens(raw))
      set
    }
    val lastIdx = terms.lastIndex
    val lastRaw = terms[lastIdx].lowercase(Locale.ROOT)
    val lastFolded = foldTokenForms(lastRaw)
    val maxStart = spans.size - terms.size
    outer@ for (s in 0..maxStart) {
      for (k in 0 until terms.size) {
        val dSet = docForms[s + k]
        val matched = if (k == lastIdx && prefixLast) {
          dSet.any { df -> df.startsWith(lastRaw) || lastFolded.any { lf -> df.startsWith(lf) } }
        } else {
          qForms[k].any { qf -> qf in dSet }
        }
        if (!matched) continue@outer
      }
      return true
    }
    return false
  }

  /** True when a file's [name] holds every term in [terms] via raw or folded/stemmed match. */
  fun nameMatchesAllTerms(name: String, terms: List<String>, prefixLast: Boolean): Boolean {
    if (terms.isEmpty() || name.isBlank()) return false
    val docSet = HashSet<String>()
    for (span in tokenizeSpans(name)) {
      val raw = span.text.lowercase(Locale.ROOT)
      docSet += raw
      docSet.addAll(foldTokenForms(raw))
      if (containsCjkIdeograph(raw)) docSet.addAll(cjkBigrams(raw))
    }
    val lastIdx = terms.lastIndex
    return terms.indices.all { i ->
      val raw = terms[i].lowercase(Locale.ROOT)
      val qf = queryFoldTokens(raw)
      if (i == lastIdx && prefixLast) {
        docSet.any { d -> d.startsWith(raw) || qf.any { f -> d.startsWith(f) } }
      } else {
        raw in docSet || qf.any { f -> f in docSet }
      }
    }
  }

  // ---- <0.1 ms Verbatim Fallback Highlighter (for Layer-2 fts_fold hits without Layer-1 snippet) ----

  /**
   * Produces a highlighted snippet from verbatim [body] when a match came through `fts_fold`
   * (so SQLite's `snippet(fts, ...)` had no col-1 match). Wraps matching verbatim spans in
   * [HighlightMarkers.OPEN]..[HighlightMarkers.CLOSE] without ever touching literal `«»` guillemets.
   */
  fun highlightFallbackSnippet(body: String, terms: List<String>, prefixLast: Boolean, maxLen: Int = 180): String? {
    if (body.isBlank() || terms.isEmpty()) return null
    val qRaw = terms.map { it.lowercase(Locale.ROOT) }
    val qFoldSets = qRaw.map { t ->
      val s = HashSet<String>(4)
      s += t
      s.addAll(queryFoldTokens(t))
      s
    }
    val lastIdx = qRaw.lastIndex

    // Check CJK substring matches directly on raw body when any query term contains CJK ideographs
    val matchedRanges = ArrayList<IntRange>()
    val spans = tokenizeSpans(body)
    for (span in spans) {
      val raw = span.text.lowercase(Locale.ROOT)
      if (containsCjkIdeograph(raw)) {
        for (q in qRaw) {
          if (!containsCjkIdeograph(q)) continue
          var pos = raw.indexOf(q)
          while (pos >= 0) {
            matchedRanges += (span.start + pos) until (span.start + pos + q.length)
            pos = raw.indexOf(q, pos + q.length)
          }
        }
      }
      val dForms = foldTokenForms(raw)
      var hit = false
      for (i in qRaw.indices) {
        val qSet = qFoldSets[i]
        if (raw in qSet || dForms.any { it in qSet }) {
          hit = true; break
        }
        if (prefixLast && i == lastIdx && qRaw[i].length >= 3) {
          if (raw.startsWith(qRaw[i]) || dForms.any { df -> qSet.any { qf -> df.startsWith(qf) } }) {
            hit = true; break
          }
        }
      }
      if (hit) matchedRanges += span.start until span.end
    }
    if (matchedRanges.isEmpty()) return null

    // Merge overlapping/adjacent ranges in ascending order
    matchedRanges.sortBy { it.first }
    val merged = ArrayList<IntRange>(matchedRanges.size)
    for (r in matchedRanges) {
      if (merged.isEmpty() || r.first > merged.last().last + 1) {
        merged += r
      } else {
        val prev = merged.removeAt(merged.lastIndex)
        merged += prev.first..maxOf(prev.last, r.last)
      }
    }

    val sb = StringBuilder(body.length + merged.size * 2)
    var cursor = 0
    for (r in merged) {
      if (r.first > cursor) sb.append(body, cursor, r.first)
      sb.append(HighlightMarkers.OPEN)
      sb.append(body, r.first, r.last + 1)
      sb.append(HighlightMarkers.CLOSE)
      cursor = r.last + 1
    }
    if (cursor < body.length) sb.append(body, cursor, body.length)

    val marked = sb.toString().replace(Regex("\\s+"), " ").trim()
    if (marked.length <= maxLen) return marked
    val firstMark = marked.indexOf(HighlightMarkers.OPEN).coerceAtLeast(0)
    val winStart = (firstMark - maxLen / 3).coerceAtLeast(0).coerceAtMost(marked.length)
    val winEnd = (winStart + maxLen).coerceAtMost(marked.length)
    return SnippetEdges.window(marked, winStart, winEnd, highlights = true)
  }

  // ---- Pure-Kotlin BSD-3 Snowball Russian Stemmer ----
  // Implements Martin Porter's Snowball Russian stemming algorithm (https://snowballstem.org/algorithms/russian/stemmer.html).

  private const val RU_VOWELS = "аеиоуюяыэ"
  private fun isRuVowel(ch: Char): Boolean = RU_VOWELS.indexOf(ch) >= 0

  private val RU_PERFECTIVE_GERUND_1 = arrayOf("вшись", "вши", "в") // preceded by а or я
  private val RU_PERFECTIVE_GERUND_2 = arrayOf("ившись", "ывшись", "ивши", "ывши", "ив", "ыв")
  private val RU_REFLEXIVE = arrayOf("ся", "сь")
  private val RU_ADJECTIVE = arrayOf(
    "ими", "ыми", "его", "ого", "ему", "ому", "ее", "ие", "ые", "ое",
    "ей", "ий", "ый", "ой", "ем", "им", "ым", "ом", "их", "ых",
    "ую", "юю", "ая", "яя", "ою", "ею",
  )
  private val RU_PARTICIPLE_1 = arrayOf("ем", "нн", "вш", "ющ", "щ") // preceded by а or я
  private val RU_PARTICIPLE_2 = arrayOf("ивш", "ывш", "ующ")
  private val RU_VERB_1 = arrayOf(
    "ете", "йте", "ешь", "нно", "ла", "на", "ли", "ем", "ло", "но",
    "ет", "ют", "ны", "ть", "й", "л", "н",
  ) // preceded by а or я
  private val RU_VERB_2 = arrayOf(
    "ейте", "уйте", "ила", "ыла", "ена", "ите", "или", "ыли", "ило", "ыло",
    "ено", "ует", "уют", "ены", "ить", "ыть", "ишь", "ила", "ей", "уй",
    "ил", "ыл", "им", "ым", "ен", "ят", "ит", "ыт", "ую", "ю",
  )
  private val RU_NOUN = arrayOf(
    "иями", "ями", "ами", "ией", "иям", "ием", "иях", "ев", "ов", "ие",
    "ье", "еи", "ии", "ей", "ой", "ий", "ям", "ем", "ам", "ом",
    "ах", "ях", "ию", "ью", "ия", "ья", "а", "е", "и", "й",
    "о", "у", "ы", "ь", "ю", "я",
  )
  private val RU_DERIVATIONAL = arrayOf("ость", "ост")
  private val RU_SUPERLATIVE = arrayOf("ейше", "ейш")

  internal fun stemRussianSnowball(word: String): String {
    val w = if (word.indexOf('ё') >= 0) word.replace('ё', 'е') else word
    val n = w.length
    if (n < 3) return w

    // Find RV (region after first vowel)
    var rv = n
    for (i in 0 until n) {
      if (isRuVowel(w[i])) { rv = i + 1; break }
    }
    if (rv >= n) return w

    // Find R1 and R2
    var r1 = n
    for (i in 1 until n) {
      if (!isRuVowel(w[i]) && isRuVowel(w[i - 1])) { r1 = i + 1; break }
    }
    var r2 = n
    if (r1 < n) {
      for (i in (r1 + 1) until n) {
        if (!isRuVowel(w[i]) && isRuVowel(w[i - 1])) { r2 = i + 1; break }
      }
    }

    var end = n

    fun stripFrom(regionStart: Int, suffixes: Array<String>, requireAYaBefore: Boolean = false): Boolean {
      for (suf in suffixes) {
        val cut = end - suf.length
        if (cut < regionStart) continue
        if (requireAYaBefore && (cut <= regionStart || (w[cut - 1] != 'а' && w[cut - 1] != 'я'))) continue
        if (w.regionMatches(cut, suf, 0, suf.length)) {
          end = cut
          return true
        }
      }
      return false
    }

    // Step 1: Perfective gerund, else Reflexive + (Adjectival | Verb | Noun)
    val strippedGerund = stripFrom(rv, RU_PERFECTIVE_GERUND_2) || stripFrom(rv, RU_PERFECTIVE_GERUND_1, requireAYaBefore = true)
    if (!strippedGerund) {
      stripFrom(rv, RU_REFLEXIVE)
      val strippedAdj = stripFrom(rv, RU_ADJECTIVE)
      if (strippedAdj) {
        if (!stripFrom(rv, RU_PARTICIPLE_2)) stripFrom(rv, RU_PARTICIPLE_1, requireAYaBefore = true)
      } else {
        val strippedVerb = stripFrom(rv, RU_VERB_2) || stripFrom(rv, RU_VERB_1, requireAYaBefore = true)
        if (!strippedVerb) {
          stripFrom(rv, RU_NOUN)
        }
      }
    }

    // Step 2: remove trailing 'и' in RV
    if (end > rv && w[end - 1] == 'и') end--

    // Step 3: Derivational in R2
    if (end > r2) stripFrom(r2, RU_DERIVATIONAL)

    // Step 4: undouble 'нн', or superlative + undouble 'нн', or remove trailing 'ь'
    if (end - 2 >= rv && w[end - 1] == 'н' && w[end - 2] == 'н') {
      end--
    } else {
      val hadSuper = stripFrom(rv, RU_SUPERLATIVE)
      if (hadSuper && end - 2 >= rv && w[end - 1] == 'н' && w[end - 2] == 'н') {
        end--
      } else if (!hadSuper && end > rv && w[end - 1] == 'ь') {
        end--
      }
    }

    return if (end == n) w else w.substring(0, end)
  }

  // ---- Pure-Kotlin Porter1 English Stemmer (matches SQLite FTS5 porter tokenizer) ----

  internal fun stemEnglishPorter(word: String): String {
    if (word.length < 3) return word
    for (i in word.indices) {
      val c = word[i]
      if (c !in 'a'..'z') return word
    }
    val b = word.toCharArray()
    var k = b.size - 1

    fun cons(i: Int): Boolean = when (b[i]) {
      'a', 'e', 'i', 'o', 'u' -> false
      'y' -> if (i == 0) true else !cons(i - 1)
      else -> true
    }

    fun m(j: Int): Int {
      var n = 0
      var i = 0
      while (true) {
        if (i > j) return n
        if (!cons(i)) break
        i++
      }
      i++
      while (true) {
        while (true) {
          if (i > j) return n
          if (cons(i)) break
          i++
        }
        i++; n++
        while (true) {
          if (i > j) return n
          if (!cons(i)) break
          i++
        }
        i++
      }
    }

    fun vowelInStem(j: Int): Boolean {
      for (i in 0..j) if (!cons(i)) return true
      return false
    }

    fun doublec(j: Int): Boolean = j >= 1 && b[j] == b[j - 1] && cons(j)

    fun cvc(i: Int): Boolean {
      if (i < 2 || !cons(i) || cons(i - 1) || !cons(i - 2)) return false
      val ch = b[i]
      return ch != 'w' && ch != 'x' && ch != 'y'
    }

    var j = k
    fun ends(s: String): Boolean {
      val l = s.length
      val o = k - l + 1
      if (o < 0) return false
      for (i in 0 until l) if (b[o + i] != s[i]) return false
      j = k - l
      return true
    }

    fun setto(s: String) {
      val l = s.length
      val o = j + 1
      for (i in 0 until l) b[o + i] = s[i]
      k = j + l
    }

    fun r(s: String) { if (m(j) > 0) setto(s) }

    // Step 1a & 1b
    if (b[k] == 's') {
      if (ends("sses")) k -= 2
      else if (ends("ies")) setto("i")
      else if (b[k - 1] != 's') k--
    }
    if (ends("eed")) {
      if (m(j) > 0) k--
    } else if ((ends("ed") || ends("ing")) && vowelInStem(j)) {
      k = j
      if (ends("at")) setto("ate")
      else if (ends("bl")) setto("ble")
      else if (ends("iz")) setto("ize")
      else if (doublec(k)) {
        k--
        val ch = b[k]
        if (ch == 'l' || ch == 's' || ch == 'z') k++
      } else if (m(k) == 1 && cvc(k)) setto("e")
    }

    // Step 1c
    if (ends("y") && vowelInStem(j)) b[k] = 'i'

    // Step 2
    if (k > 0) {
      when (b[k - 1]) {
        'a' -> if (ends("ational")) r("ate") else if (ends("tional")) r("tion")
        'c' -> if (ends("enci")) r("ence") else if (ends("anci")) r("ance")
        'e' -> if (ends("izer")) r("ize")
        'l' -> if (ends("bli")) r("ble") else if (ends("alli")) r("al") else if (ends("entli")) r("ent") else if (ends("eli")) r("e") else if (ends("ousli")) r("ous")
        'o' -> if (ends("ization")) r("ize") else if (ends("ation")) r("ate") else if (ends("ator")) r("ate")
        's' -> if (ends("alism")) r("al") else if (ends("iveness")) r("ive") else if (ends("fulness")) r("ful") else if (ends("ousness")) r("ous")
        't' -> if (ends("aliti")) r("al") else if (ends("iviti")) r("ive") else if (ends("biliti")) r("ble")
        'g' -> if (ends("logi")) r("log")
      }
    }

    // Step 3
    if (k > 0) {
      when (b[k]) {
        'e' -> if (ends("icate")) r("ic") else if (ends("ative")) r("") else if (ends("alize")) r("al")
        'i' -> if (ends("iciti")) r("ic")
        'l' -> if (ends("ical")) r("ic") else if (ends("ful")) r("")
        's' -> if (ends("ness")) r("")
      }
    }

    // Step 4
    if (k > 1) {
      val hit = when (b[k - 1]) {
        'a' -> ends("al")
        'c' -> ends("ance") || ends("ence")
        'e' -> ends("er")
        'i' -> ends("ic")
        'l' -> ends("able") || ends("ible")
        'n' -> ends("ant") || ends("ement") || ends("ment") || ends("ent")
        'o' -> (ends("ion") && j >= 0 && (b[j] == 's' || b[j] == 't')) || ends("ou")
        's' -> ends("ism")
        't' -> ends("ate") || ends("iti")
        'u' -> ends("ous")
        'v' -> ends("ive")
        'z' -> ends("ize")
        else -> false
      }
      if (hit && m(j) > 1) k = j
    }

    // Step 5a & 5b
    j = k
    if (b[k] == 'e') {
      val a = m(k)
      if (a > 1 || (a == 1 && !cvc(k - 1))) k--
    }
    if (b[k] == 'l' && doublec(k) && m(k) > 1) k--

    return String(b, 0, k + 1)
  }
}
