package com.craneai.findr.core

/**
 * Script family handled by an optional modular script/ASR pack (Trawl v1.4.0 PR 3).
 * Every pack ships as an optional on-demand add-on so the base APK and Trawl Go stay at +0.0 MB.
 */
enum class ScriptFamily {
  LATIN,
  CYRILLIC,
  ARABIC,
  CJK,
  DEVANAGARI,
  GREEK,
}

/** Why a [ScriptPack] cannot be installed on a given device profile. */
enum class ScriptPackBlockReason {
  DESKTOP_OR_FLAGSHIP_ONLY,
  INSUFFICIENT_RAM,
  ANDROID_GO_NO_ASR,
}

/** Result of checking whether a device may install a [ScriptPack]. */
sealed interface ScriptPackEligibility {
  data object Allowed : ScriptPackEligibility
  data class Blocked(val reason: ScriptPackBlockReason) : ScriptPackEligibility

  val isAllowed: Boolean get() = this is Allowed
}

/**
 * Modular script OCR + optional ASR add-on pack metadata. Pure JVM data with zero Android or network
 * dependencies so core, Android (Full & Go), and Desktop share identical sizing and RAM guardrails.
 */
data class ScriptPack(
  val id: String,
  val scripts: Set<ScriptFamily>,
  val languages: Set<String>,
  val ocrEngine: String?,
  val asrEngine: String?,
  val ocrSizeMb: Double,
  val asrSizeMb: Double,
  val minRamMbOcr: Int,
  val minRamMbAsr: Int,
  val desktopOrFlagshipOnly: Boolean = false,
  val baseApkDeltaMb: Double = 0.0,
  val linkedSpeechPackIds: List<String> = emptyList(),
) {
  /** Combined download size in MB when both OCR and ASR components are installed. */
  val totalWithAsrMb: Double get() = Math.round((ocrSizeMb + asrSizeMb) * 10.0) / 10.0

  /** True when this pack includes an on-device non-English or multilingual ASR engine. */
  val hasAsr: Boolean get() = asrEngine != null && asrSizeMb > 0.0

  /** True when this pack bundles an extra script OCR recogniser beyond built-in Latin OCR. */
  val hasOcr: Boolean get() = ocrEngine != null && ocrSizeMb > 0.0

  /**
   * True when the English-only [com.craneai.findr.engine.SpeechLanguageGate] common-word filter must be
   * bypassed in favour of script-coherence gating because this pack's ASR natively decodes non-English speech.
   */
  val bypassesEnglishCommonWordGate: Boolean get() = hasAsr

  /**
   * Evaluates whether a device with [totalRamMb] RAM may install this pack.
   * Desktop/flagship packs such as `pack-european-25-pro` are hard-blocked on 2-4 GB (and < 8 GB) phones.
   */
  fun eligibility(
    totalRamMb: Int,
    isDesktop: Boolean = false,
    includeAsr: Boolean = true,
    isAndroidGo: Boolean = false,
  ): ScriptPackEligibility {
    if (desktopOrFlagshipOnly && !isDesktop && totalRamMb < FLAGSHIP_MIN_RAM_MB) {
      return ScriptPackEligibility.Blocked(ScriptPackBlockReason.DESKTOP_OR_FLAGSHIP_ONLY)
    }
    if (isAndroidGo && includeAsr && hasAsr) {
      return ScriptPackEligibility.Blocked(ScriptPackBlockReason.ANDROID_GO_NO_ASR)
    }
    val requiredRam = if (includeAsr && hasAsr) minRamMbAsr else minRamMbOcr
    if (!isDesktop && totalRamMb < requiredRam) {
      return ScriptPackEligibility.Blocked(ScriptPackBlockReason.INSUFFICIENT_RAM)
    }
    return ScriptPackEligibility.Allowed
  }

  companion object {
    /** Minimum phone RAM (8 GB) required for desktop/flagship-tier packs on mobile. */
    const val FLAGSHIP_MIN_RAM_MB = 8_192
  }
}

/**
 * Canonical registry of optional modular script & multilingual ASR packs for Trawl v1.4.0+.
 * Base APK impact across every entry is 0.0 MB (all packs are opt-in add-ons).
 */
object ScriptPackRegistry {
  const val PACK_CYRILLIC_RU = "pack-cyrillic-ru"
  const val PACK_ARABIC = "pack-arabic"
  const val PACK_CJK = "pack-cjk"
  const val PACK_DEVANAGARI = "pack-devanagari"
  const val PACK_AFRICAN_CRANE = "pack-african-crane"
  const val PACK_EUROPEAN_25_PRO = "pack-european-25-pro"

  val cyrillicRu = ScriptPack(
    id = PACK_CYRILLIC_RU,
    scripts = setOf(ScriptFamily.CYRILLIC),
    languages = setOf("ru", "uk", "be", "bg", "sr", "kk"),
    ocrEngine = "paddleocr-cyrillic-v5-int8",
    asrEngine = "GigaAM-v3-CTC-int8",
    ocrSizeMb = 12.4,
    asrSizeMb = 226.0,
    minRamMbOcr = 2_048,
    minRamMbAsr = 3_072,
  )

  val arabic = ScriptPack(
    id = PACK_ARABIC,
    scripts = setOf(ScriptFamily.ARABIC),
    languages = setOf("ar", "fa", "ur"),
    ocrEngine = "paddleocr-arabic-v5-int8",
    asrEngine = "fastconformer-ar-int8",
    ocrSizeMb = 13.8,
    asrSizeMb = 198.0,
    minRamMbOcr = 2_048,
    minRamMbAsr = 3_072,
  )

  val cjk = ScriptPack(
    id = PACK_CJK,
    scripts = setOf(ScriptFamily.CJK),
    languages = setOf("zh", "ja", "ko"),
    ocrEngine = "paddleocr-cjk-v5-int8",
    asrEngine = "paraformer-zh-int8",
    ocrSizeMb = 18.2,
    asrSizeMb = 215.0,
    minRamMbOcr = 2_048,
    minRamMbAsr = 3_072,
  )

  val devanagari = ScriptPack(
    id = PACK_DEVANAGARI,
    scripts = setOf(ScriptFamily.DEVANAGARI),
    languages = setOf("hi", "mr", "ne"),
    ocrEngine = "paddleocr-devanagari-v5-int8",
    asrEngine = "fastconformer-hi-int8",
    ocrSizeMb = 12.9,
    asrSizeMb = 184.0,
    minRamMbOcr = 2_048,
    minRamMbAsr = 3_072,
  )

  val africanCrane = ScriptPack(
    id = PACK_AFRICAN_CRANE,
    scripts = setOf(ScriptFamily.LATIN),
    languages = setOf("lg", "nyn", "ach", "sw", "xog"),
    ocrEngine = null,
    asrEngine = "crane-fastconformer-ctc-int8",
    ocrSizeMb = 0.0,
    asrSizeMb = 131.4,
    minRamMbOcr = 2_048,
    minRamMbAsr = 2_048,
    linkedSpeechPackIds = PackIds.SPEECH_PACKS,
  )

  val european25Pro = ScriptPack(
    id = PACK_EUROPEAN_25_PRO,
    scripts = setOf(ScriptFamily.LATIN, ScriptFamily.CYRILLIC, ScriptFamily.GREEK),
    languages = setOf(
      "en", "fr", "de", "es", "pt", "it", "nl", "pl", "ru", "uk",
      "cs", "sk", "bg", "hr", "sl", "ro", "hu", "fi", "sv", "da",
      "et", "lv", "lt", "el", "mt",
    ),
    ocrEngine = null,
    asrEngine = "Parakeet-TDT-0.6B-v3-int8",
    ocrSizeMb = 0.0,
    asrSizeMb = 640.0,
    minRamMbOcr = ScriptPack.FLAGSHIP_MIN_RAM_MB,
    minRamMbAsr = ScriptPack.FLAGSHIP_MIN_RAM_MB,
    desktopOrFlagshipOnly = true,
  )

  val all: List<ScriptPack> = listOf(
    cyrillicRu,
    arabic,
    cjk,
    devanagari,
    africanCrane,
    european25Pro,
  )

  fun byId(id: String?): ScriptPack? = id?.let { key -> all.firstOrNull { it.id == key } }

  /** Packs that cover a BCP 47 language code (e.g. "ru", "uk", "hi", "zh", "lg"). */
  fun forLanguage(tag: String): List<ScriptPack> {
    val base = tag.substringBefore('-').substringBefore('_').lowercase(java.util.Locale.ROOT)
    return all.filter { base in it.languages }
  }

  /** Packs eligible to install on a device with [totalRamMb] RAM. */
  fun eligibleFor(
    totalRamMb: Int,
    isDesktop: Boolean = false,
    includeAsr: Boolean = true,
    isAndroidGo: Boolean = false,
  ): List<ScriptPack> = all.filter { it.eligibility(totalRamMb, isDesktop, includeAsr, isAndroidGo).isAllowed }
}
