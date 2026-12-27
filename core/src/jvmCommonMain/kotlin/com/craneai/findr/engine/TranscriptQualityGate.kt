package com.craneai.findr.engine

import com.craneai.findr.core.AudioTranscript
import com.craneai.findr.core.ScriptFamily
import com.craneai.findr.core.ScriptPack
import java.util.Locale

/**
 * Pack-aware transcript quality gate (Trawl v1.4.0 PR 3).
 *
 * - When [activeAsrPack] is null (or has no non-English ASR), delegates 100% to [SpeechLanguageGate] so the
 *   English-only `common_words` gate keeps rejecting non-English junk emitted by Parakeet/Moonshine.
 * - When [activeAsrPack] is active (e.g. `pack-cyrillic-ru` with GigaAM-v3, `pack-arabic`, `pack-cjk`,
 *   `pack-devanagari`, `pack-african-crane`, `pack-european-25-pro`), bypasses the English `common_words`
 *   word list and validates script coherence plus CTC/RNN-T repetition hallucination bounds instead, so valid
 *   Russian, Ukrainian, Arabic, Hindi, Chinese, East African, and European transcripts are never dropped.
 */
class TranscriptQualityGate(
  private val englishGate: SpeechLanguageGate,
  val activeAsrPack: ScriptPack? = null,
) {
  /** Why a transcript was accepted or rejected. */
  enum class Reason {
    EMPTY_OR_SILENCE,
    ENGLISH_COMMON_WORDS_PASS,
    ENGLISH_COMMON_WORDS_PARTIAL,
    ENGLISH_COMMON_WORDS_REJECT,
    SCRIPT_COHERENCE_PASS,
    WRONG_SCRIPT_REJECT,
    REPETITION_HALLUCINATION_REJECT,
    NOISE_TOKEN_REJECT,
  }

  /** Quality judgement for one transcript string. */
  data class Result(
    val accepted: Boolean,
    val score: Double,
    val tokenCount: Int,
    val reason: Reason,
    val partial: String = "",
    val packId: String? = null,
  )

  /** Combined judgement and indexable transcript pieces. */
  class Kept(val result: Result, val speech: List<TranscriptText>)

  fun judge(transcript: String): Result {
    val pack = activeAsrPack
    if (pack == null || !pack.bypassesEnglishCommonWordGate) {
      val v = englishGate.judge(transcript)
      val reason = when {
        v.wordCount == 0 -> Reason.EMPTY_OR_SILENCE
        v.english -> Reason.ENGLISH_COMMON_WORDS_PASS
        v.partial.isNotEmpty() -> Reason.ENGLISH_COMMON_WORDS_PARTIAL
        else -> Reason.ENGLISH_COMMON_WORDS_REJECT
      }
      return Result(
        accepted = v.english,
        score = v.share,
        tokenCount = v.wordCount,
        reason = reason,
        partial = v.partial,
        packId = null,
      )
    }
    return judgeForPack(transcript, pack)
  }

  /** Judges spoken and sung pools separately (preserving v1.3.1 sung-word separation). */
  fun keep(t: AudioTranscript): Kept {
    val pack = activeAsrPack
    if (pack == null || !pack.bypassesEnglishCommonWordGate) {
      val k = englishGate.keep(t)
      val r = Result(
        accepted = k.verdict.english,
        score = k.verdict.share,
        tokenCount = k.verdict.wordCount,
        reason = when {
          k.verdict.wordCount == 0 -> Reason.EMPTY_OR_SILENCE
          k.verdict.english -> Reason.ENGLISH_COMMON_WORDS_PASS
          k.verdict.partial.isNotEmpty() -> Reason.ENGLISH_COMMON_WORDS_PARTIAL
          else -> Reason.ENGLISH_COMMON_WORDS_REJECT
        },
        partial = k.verdict.partial,
        packId = null,
      )
      return Kept(r, k.speech)
    }

    val sung = t.speech.filter { it.sung }
    if (sung.isEmpty()) {
      val r = judgeForPack(t.speech.joinToString(" ") { it.text }, pack)
      return Kept(r, if (r.accepted) TranscriptPieces.speech(t) else emptyList())
    }
    val spoken = t.speech.filterNot { it.sung }
    val rp = judgeForPack(spoken.joinToString(" ") { it.text }, pack)
    val rs = judgeForPack(sung.joinToString(" ") { it.text }, pack)
    val totalTokens = rp.tokenCount + rs.tokenCount
    val combinedScore = if (totalTokens == 0) 0.0 else (rp.score * rp.tokenCount + rs.score * rs.tokenCount) / totalTokens
    val combined = Result(
      accepted = rp.accepted && rs.accepted,
      score = combinedScore,
      tokenCount = totalTokens,
      reason = if (rp.accepted && rs.accepted) Reason.SCRIPT_COHERENCE_PASS else if (!rp.accepted) rp.reason else rs.reason,
      packId = pack.id,
    )
    val pieces = buildList {
      if (rp.accepted) addAll(TranscriptPieces.speech(AudioTranscript(spoken, emptyList(), t.seconds)))
      if (rs.accepted) addAll(TranscriptPieces.speech(AudioTranscript(sung, emptyList(), t.seconds)))
    }
    return Kept(combined, pieces)
  }

  private fun judgeForPack(transcript: String, pack: ScriptPack): Result {
    val tokens = extractUnits(transcript, pack.scripts)
    if (tokens.isEmpty()) {
      return Result(
        accepted = true,
        score = 0.0,
        tokenCount = 0,
        reason = Reason.EMPTY_OR_SILENCE,
        packId = pack.id,
      )
    }

    var totalLetters = 0
    var matchingLetters = 0
    var i = 0
    while (i < transcript.length) {
      val cp = transcript.codePointAt(i)
      i += Character.charCount(cp)
      if (Character.isLetter(cp)) {
        totalLetters++
        val family = scriptFamilyOf(cp)
        if (family != null && family in pack.scripts) {
          matchingLetters++
        }
      }
    }
    if (totalLetters == 0) {
      return Result(true, 0.0, 0, Reason.EMPTY_OR_SILENCE, packId = pack.id)
    }

    val scriptShare = matchingLetters.toDouble() / totalLetters
    val minShare = if (ScriptFamily.LATIN in pack.scripts) MIN_SCRIPT_SHARE_LATIN else MIN_SCRIPT_SHARE_NON_LATIN
    if (scriptShare < minShare) {
      return Result(
        accepted = false,
        score = scriptShare,
        tokenCount = tokens.size,
        reason = Reason.WRONG_SCRIPT_REJECT,
        packId = pack.id,
      )
    }

    if (hasExcessiveCharRepeat(transcript) || hasExcessiveTokenRepetition(tokens)) {
      return Result(
        accepted = false,
        score = scriptShare,
        tokenCount = tokens.size,
        reason = Reason.REPETITION_HALLUCINATION_REJECT,
        packId = pack.id,
      )
    }

    if (pack.scripts == setOf(ScriptFamily.LATIN) && isPureConsonantSmash(tokens)) {
      return Result(
        accepted = false,
        score = 0.0,
        tokenCount = tokens.size,
        reason = Reason.NOISE_TOKEN_REJECT,
        packId = pack.id,
      )
    }

    return Result(
      accepted = true,
      score = scriptShare,
      tokenCount = tokens.size,
      reason = Reason.SCRIPT_COHERENCE_PASS,
      packId = pack.id,
    )
  }

  private fun extractUnits(text: String, scripts: Set<ScriptFamily>): List<String> {
    if (ScriptFamily.CJK in scripts) {
      // CJK speech transcripts frequently have no spaces; split into CJK characters and non-CJK word runs.
      val out = ArrayList<String>()
      val word = StringBuilder()
      var i = 0
      while (i < text.length) {
        val cp = text.codePointAt(i)
        i += Character.charCount(cp)
        if (scriptFamilyOf(cp) == ScriptFamily.CJK) {
          if (word.isNotEmpty()) {
            out += word.toString().lowercase(Locale.ROOT)
            word.setLength(0)
          }
          out += String(Character.toChars(cp))
        } else if (Character.isLetter(cp) || cp == '\''.code) {
          word.appendCodePoint(cp)
        } else if (word.isNotEmpty()) {
          out += word.toString().lowercase(Locale.ROOT)
          word.setLength(0)
        }
      }
      if (word.isNotEmpty()) out += word.toString().lowercase(Locale.ROOT)
      return out
    }
    return UNICODE_WORD.findAll(text.lowercase(Locale.ROOT).replace('\u2019', '\'').replace('\u2018', '\''))
      .map { it.value }
      .toList()
  }

  private fun hasExcessiveCharRepeat(text: String): Boolean {
    var prev = -1
    var run = 0
    var i = 0
    while (i < text.length) {
      val cp = Character.toLowerCase(text.codePointAt(i))
      i += Character.charCount(cp)
      if (!Character.isLetter(cp)) {
        prev = -1
        run = 0
        continue
      }
      if (cp == prev) {
        run++
        if (run >= MAX_SAME_CHAR_RUN) return true
      } else {
        prev = cp
        run = 1
      }
    }
    return false
  }

  private fun hasExcessiveTokenRepetition(tokens: List<String>): Boolean {
    var run = 1
    for (i in 1 until tokens.size) {
      if (tokens[i] == tokens[i - 1]) {
        run++
        if (run >= MAX_CONSECUTIVE_TOKEN_REPEAT) return true
      } else {
        run = 1
      }
    }
    if (tokens.size >= MIN_TOKENS_FOR_DIVERSITY_CHECK) {
      val uniqueRatio = tokens.toSet().size.toDouble() / tokens.size
      if (uniqueRatio < MIN_UNIQUE_TOKEN_RATIO) return true
    }
    return false
  }

  private fun isPureConsonantSmash(tokens: List<String>): Boolean {
    val longTokens = tokens.filter { it.length >= 3 }
    if (longTokens.size < 2) return false
    val withVowel = longTokens.count { tok -> tok.any { it in LATIN_VOWELS } }
    return withVowel == 0
  }

  companion object {
    /**
     * Non-Latin packs allow technical Latin loanwords ("PDF", "Wi-Fi", "USB") while rejecting
     * wrong-script or English-only hallucinations.
     */
    const val MIN_SCRIPT_SHARE_NON_LATIN = 0.50
    const val MIN_SCRIPT_SHARE_LATIN = 0.70
    const val MAX_SAME_CHAR_RUN = 6
    const val MAX_CONSECUTIVE_TOKEN_REPEAT = 6
    const val MIN_TOKENS_FOR_DIVERSITY_CHECK = 10
    const val MIN_UNIQUE_TOKEN_RATIO = 0.20

    private val UNICODE_WORD = Regex("""[\p{L}\p{M}]+(?:'[\p{L}\p{M}]+)*""")
    private val LATIN_VOWELS = setOf(
      'a', 'e', 'i', 'o', 'u', 'y',
      'á', 'à', 'â', 'ä', 'ã', 'å',
      'é', 'è', 'ê', 'ë',
      'í', 'ì', 'î', 'ï',
      'ó', 'ò', 'ô', 'ö', 'õ',
      'ú', 'ù', 'û', 'ü',
    )

    fun scriptFamilyOf(codePoint: Int): ScriptFamily? = when (Character.UnicodeScript.of(codePoint)) {
      Character.UnicodeScript.LATIN -> ScriptFamily.LATIN
      Character.UnicodeScript.CYRILLIC -> ScriptFamily.CYRILLIC
      Character.UnicodeScript.ARABIC -> ScriptFamily.ARABIC
      Character.UnicodeScript.HAN,
      Character.UnicodeScript.HIRAGANA,
      Character.UnicodeScript.KATAKANA,
      Character.UnicodeScript.HANGUL -> ScriptFamily.CJK
      Character.UnicodeScript.DEVANAGARI -> ScriptFamily.DEVANAGARI
      Character.UnicodeScript.GREEK -> ScriptFamily.GREEK
      else -> null
    }
  }
}
