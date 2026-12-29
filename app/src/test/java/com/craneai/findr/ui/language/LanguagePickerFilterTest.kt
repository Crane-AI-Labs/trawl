package com.craneai.findr.ui.language

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguagePickerFilterTest {
  private val french = AppLanguage("fr", "Français", "French")
  private val yoruba = AppLanguage("yo", "Yorùbá", "Yoruba")
  private val amharic = AppLanguage("am", "አማርኛ", "Amharic")
  private val swahili = AppLanguage("sw", "Kiswahili", "Swahili")

  @Test fun matchesNativeEnglishTagAndDiacritics() {
    assertTrue(matchesLanguageQuery(french, ""))
    assertTrue(matchesLanguageQuery(french, "   "))
    assertTrue(matchesLanguageQuery(french, "francais"))
    assertTrue(matchesLanguageQuery(french, "FRANÇAIS"))
    assertTrue(matchesLanguageQuery(french, "french"))
    assertTrue(matchesLanguageQuery(french, "fr"))
    assertTrue(matchesLanguageQuery(yoruba, "yoruba"))
    assertTrue(matchesLanguageQuery(amharic, "አማርኛ"))
    assertTrue(matchesLanguageQuery(amharic, "amharic"))
    assertTrue(matchesLanguageQuery(swahili, "kiswahili"))
    assertFalse(matchesLanguageQuery(swahili, "french"))
  }
}
