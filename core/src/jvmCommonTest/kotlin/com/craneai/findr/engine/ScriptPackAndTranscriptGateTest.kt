package com.craneai.findr.engine

import com.craneai.findr.core.AudioTranscript
import com.craneai.findr.core.PackIds
import com.craneai.findr.core.ScriptFamily
import com.craneai.findr.core.ScriptPack
import com.craneai.findr.core.ScriptPackBlockReason
import com.craneai.findr.core.ScriptPackEligibility
import com.craneai.findr.core.ScriptPackRegistry
import com.craneai.findr.core.SpeechSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the PR 3 modular [ScriptPack] registry, 2-4 GB phone hard-block on `pack-european-25-pro`,
 * +0.0 MB base APK delta, and [TranscriptQualityGate] script-coherence gating vs English-only fallback.
 */
class ScriptPackAndTranscriptGateTest {
  private val commonWords = EnglishWords(
    listOf(
      "at", "call", "done", "hello", "here", "home", "is", "market",
      "me", "morning", "my", "please", "send", "the", "today", "tomorrow", "you",
    ).sorted().joinToString("\n").toByteArray(Charsets.US_ASCII),
  )
  private val englishGate = SpeechLanguageGate(lazyOf(commonWords), lazyOf(commonWords))

  @Test fun registryDefinesAllSixModularPacksWithZeroBaseApkDelta() {
    assertEquals(
      setOf(
        ScriptPackRegistry.PACK_CYRILLIC_RU,
        ScriptPackRegistry.PACK_ARABIC,
        ScriptPackRegistry.PACK_CJK,
        ScriptPackRegistry.PACK_DEVANAGARI,
        ScriptPackRegistry.PACK_AFRICAN_CRANE,
        ScriptPackRegistry.PACK_EUROPEAN_25_PRO,
      ),
      ScriptPackRegistry.all.map { it.id }.toSet(),
    )
    assertTrue(ScriptPackRegistry.all.all { it.baseApkDeltaMb == 0.0 })
    assertEquals(12.4, ScriptPackRegistry.cyrillicRu.ocrSizeMb, 1e-6)
    assertEquals(238.4, ScriptPackRegistry.cyrillicRu.totalWithAsrMb, 1e-6)
    assertEquals("GigaAM-v3-CTC-int8", ScriptPackRegistry.cyrillicRu.asrEngine)
    assertEquals(PackIds.SPEECH_PACKS, ScriptPackRegistry.africanCrane.linkedSpeechPackIds)
    assertTrue(ScriptPackRegistry.forLanguage("ru").any { it.id == ScriptPackRegistry.PACK_CYRILLIC_RU })
    assertTrue(ScriptPackRegistry.forLanguage("uk-UA").any { it.id == ScriptPackRegistry.PACK_CYRILLIC_RU })
    assertNotNull(ScriptPackRegistry.byId(ScriptPackRegistry.PACK_EUROPEAN_25_PRO))
  }

  @Test fun european25ProIsHardBlockedOn2To4GbPhonesAndAllowedOnDesktopOrFlagship() {
    val eu25 = ScriptPackRegistry.european25Pro
    assertTrue(eu25.desktopOrFlagshipOnly)
    for (phoneRamMb in listOf(2_048, 3_072, 4_096, 6_144)) {
      val e = eu25.eligibility(totalRamMb = phoneRamMb, isDesktop = false, includeAsr = true)
      assertEquals(
        "RAM $phoneRamMb MB must hard-block pack-european-25-pro",
        ScriptPackEligibility.Blocked(ScriptPackBlockReason.DESKTOP_OR_FLAGSHIP_ONLY),
        e,
      )
      assertFalse(ScriptPackRegistry.eligibleFor(phoneRamMb, isDesktop = false).any { it.id == eu25.id })
    }
    assertTrue(eu25.eligibility(totalRamMb = 8_192, isDesktop = false).isAllowed)
    assertTrue(eu25.eligibility(totalRamMb = 4_096, isDesktop = true).isAllowed)
  }

  @Test fun androidGoAllowsZeroAsrPacksWhileKeepingOcrEligibilityClean() {
    assertEquals(
      ScriptPackEligibility.Blocked(ScriptPackBlockReason.ANDROID_GO_NO_ASR),
      ScriptPackRegistry.cyrillicRu.eligibility(totalRamMb = 2_048, isDesktop = false, includeAsr = true, isAndroidGo = true),
    )
    assertTrue(
      ScriptPackRegistry.cyrillicRu.eligibility(totalRamMb = 2_048, isDesktop = false, includeAsr = false, isAndroidGo = true).isAllowed,
    )
    assertEquals(
      ScriptPackEligibility.Blocked(ScriptPackBlockReason.DESKTOP_OR_FLAGSHIP_ONLY),
      ScriptPackRegistry.european25Pro.eligibility(totalRamMb = 2_048, isDesktop = false, includeAsr = false, isAndroidGo = true),
    )
  }

  @Test fun englishOnlyAsrStillUsesCommonWordsGate() {
    val gate = englishGate.forAsrPack(activeAsrPack = null)
    val ok = gate.judge("hello please send the market call today")
    assertTrue(ok.accepted)
    assertEquals(TranscriptQualityGate.Reason.ENGLISH_COMMON_WORDS_PASS, ok.reason)

    val junk = gate.judge("Ekku Kamoldavva Kitiwa Tishin Shina Holy de me")
    assertFalse(junk.accepted)
    assertEquals(TranscriptQualityGate.Reason.ENGLISH_COMMON_WORDS_REJECT, junk.reason)
  }

  @Test fun russianGigaAmPackPassesValidRussianAndLoanwordsInsteadOfDroppingThem() {
    val ruGate = englishGate.forAsrPack(ScriptPackRegistry.cyrillicRu)

    val pureRussian = ruGate.judge("Привет, отправь пожалуйста договор аренды и чек за электричество сегодня вечером.")
    assertTrue(pureRussian.accepted)
    assertEquals(TranscriptQualityGate.Reason.SCRIPT_COHERENCE_PASS, pureRussian.reason)
    assertEquals(ScriptPackRegistry.PACK_CYRILLIC_RU, pureRussian.packId)
    assertEquals(1.0, pureRussian.score, 1e-6)

    // Realistic Russian voice note mentioning PDF / Wi-Fi loanwords still passes (>= 50% Cyrillic).
    val withLoanwords = ruGate.judge("Отправь мне этот PDF файл по Wi-Fi пожалуйста")
    assertTrue(withLoanwords.accepted)
    assertEquals(TranscriptQualityGate.Reason.SCRIPT_COHERENCE_PASS, withLoanwords.reason)

    // Ukrainian Cyrillic also passes under pack-cyrillic-ru.
    val ukrainian = ruGate.judge("Надішли будь ласка рахунок за світло і копію паспорта.")
    assertTrue(ukrainian.accepted)
    assertEquals(TranscriptQualityGate.Reason.SCRIPT_COHERENCE_PASS, ukrainian.reason)
  }

  @Test fun cyrillicPackRejectsWrongScriptAndRepetitionHallucinations() {
    val ruGate = englishGate.forAsrPack(ScriptPackRegistry.cyrillicRu)

    val wrongScript = ruGate.judge("hello please send the invoice by email today")
    assertFalse(wrongScript.accepted)
    assertEquals(TranscriptQualityGate.Reason.WRONG_SCRIPT_REJECT, wrongScript.reason)

    val ctcLoop = ruGate.judge("да да да да да да да да")
    assertFalse(ctcLoop.accepted)
    assertEquals(TranscriptQualityGate.Reason.REPETITION_HALLUCINATION_REJECT, ctcLoop.reason)

    val charStretch = ruGate.judge("привеееееет всем")
    assertFalse(charStretch.accepted)
    assertEquals(TranscriptQualityGate.Reason.REPETITION_HALLUCINATION_REJECT, charStretch.reason)
  }

  @Test fun arabicCjkDevanagariAndAfricanCranePacksValidateTheirOwnScripts() {
    val arGate = englishGate.forAsrPack(ScriptPackRegistry.arabic)
    assertTrue(arGate.judge("أرسل لي فاتورة الكهرباء من فضلك اليوم").accepted)
    assertFalse(arGate.judge("hello world invoice receipt").accepted)

    val cjkGate = englishGate.forAsrPack(ScriptPackRegistry.cjk)
    assertTrue(cjkGate.judge("请把今天的电费收据和合同发给我").accepted)
    assertFalse(cjkGate.judge("please send me the receipt").accepted)

    val hiGate = englishGate.forAsrPack(ScriptPackRegistry.devanagari)
    assertTrue(hiGate.judge("कृपया आज बिजली का बिल और रसीद भेज दें").accepted)
    assertFalse(hiGate.judge("please send electricity bill").accepted)

    val craneGate = englishGate.forAsrPack(ScriptPackRegistry.africanCrane)
    // Valid Luganda transcript passes under pack-african-crane (would be dropped by EN common_words!).
    assertTrue(craneGate.judge("Nze nja kujja ku katale enkya naye weebale nnyo mukwano").accepted)
    // Consonant keyboard smash is still rejected.
    val smash = craneGate.judge("zzzz qqqq xxxx vvvv")
    assertFalse(smash.accepted)
    assertEquals(TranscriptQualityGate.Reason.NOISE_TOKEN_REJECT, smash.reason)
  }

  @Test fun keepPreservesSungAndSpokenSeparationForScriptPacks() {
    val ruGate = englishGate.forAsrPack(ScriptPackRegistry.cyrillicRu)
    val tx = AudioTranscript(
      speech = listOf(
        SpeechSegment(0, 2_000, "Отправь договор аренды сегодня вечером", sung = false),
        SpeechSegment(2_500, 5_000, "да да да да да да да да", sung = true),
      ),
      sounds = emptyList(),
      seconds = 5.0,
    )
    val kept = ruGate.keep(tx)
    assertFalse(kept.result.accepted)
    assertEquals(1, kept.speech.size)
    assertTrue(kept.speech[0].text.contains("договор"))
  }

  @Test fun silenceAndDigitsOnlyRemainEmptyAccepted() {
    val ruGate = englishGate.forAsrPack(ScriptPackRegistry.cyrillicRu)
    for (s in listOf("", "   ", "123 456 !!!")) {
      val r = ruGate.judge(s)
      assertTrue(r.accepted)
      assertEquals(0, r.tokenCount)
      assertEquals(TranscriptQualityGate.Reason.EMPTY_OR_SILENCE, r.reason)
    }
  }
}
