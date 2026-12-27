package trawl.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import trawl.desktop.shell.HotkeyX11
import trawl.desktop.shell.RecorderKeys
import trawl.desktop.ui.FocusZone
import trawl.desktop.ui.K
import trawl.desktop.ui.KeyAction
import trawl.desktop.ui.KeyContext
import trawl.desktop.ui.KeyMap
import trawl.desktop.ui.Keystroke
import trawl.desktop.ui.PhysicalKeyFallback
import trawl.desktop.ui.Rtl
import trawl.desktop.ui.quick.quickKeyFor
import androidx.compose.ui.input.key.Key

class MultilingualPr1DesktopTest {

  @Test fun slavicPluralRulesCoverOneFewManyAccurately() {
    for (lang in listOf("ru", "uk", "be", "hr", "sr", "ru-RU")) {
      assertEquals("one", Plurals.category(lang, 1), "$lang 1")
      assertEquals("one", Plurals.category(lang, 21), "$lang 21")
      assertEquals("few", Plurals.category(lang, 2), "$lang 2")
      assertEquals("few", Plurals.category(lang, 4), "$lang 4")
      assertEquals("few", Plurals.category(lang, 23), "$lang 23")
      assertEquals("many", Plurals.category(lang, 0), "$lang 0")
      assertEquals("many", Plurals.category(lang, 5), "$lang 5")
      assertEquals("many", Plurals.category(lang, 11), "$lang 11")
      assertEquals("many", Plurals.category(lang, 12), "$lang 12")
      assertEquals("many", Plurals.category(lang, 14), "$lang 14")
      assertEquals("many", Plurals.category(lang, 20), "$lang 20")
      assertEquals("many", Plurals.category(lang, 111), "$lang 111")
    }
    assertEquals("other", Plurals.category("zh", 1))
    assertEquals("other", Plurals.category("ja", 2))
  }

  @Test fun physicalKeyFallbackMapsNonLatinLayoutsUnderCommandModifierOnly() {
    // Russian ЙЦУКЕН physical ANSI positions
    assertEquals(K.LETTER_K, PhysicalKeyFallback.shortcutKeyFor('л'.code, hasCommandModifier = true))
    assertEquals(K.LETTER_F, PhysicalKeyFallback.shortcutKeyFor('а'.code, hasCommandModifier = true))
    assertEquals(K.LETTER_C, PhysicalKeyFallback.shortcutKeyFor('с'.code, hasCommandModifier = true))
    assertEquals(K.LETTER_A, PhysicalKeyFallback.shortcutKeyFor('ф'.code, hasCommandModifier = true))
    assertEquals(K.LETTER_Y, PhysicalKeyFallback.shortcutKeyFor('н'.code, hasCommandModifier = true))
    assertEquals(K.COMMA, PhysicalKeyFallback.shortcutKeyFor('б'.code, hasCommandModifier = true))
    // Arabic / Greek / Hebrew
    assertEquals(K.LETTER_K, PhysicalKeyFallback.shortcutKeyFor('ن'.code, hasCommandModifier = true))
    assertEquals(K.LETTER_F, PhysicalKeyFallback.shortcutKeyFor('φ'.code, hasCommandModifier = true))
    assertEquals(K.LETTER_C, PhysicalKeyFallback.shortcutKeyFor('ב'.code, hasCommandModifier = true))
    // Bare non-Latin typing must NOT trigger shortcuts!
    assertNull(PhysicalKeyFallback.shortcutKeyFor('л'.code, hasCommandModifier = false))
    // Recorder fallback maps Cyrillic char when AWT keyCode is VK_UNDEFINED (0)
    val hk = RecorderKeys.fromEvent(awtCode = 0, ctrl = true, alt = true, shift = false, meta = false, charCode = 'л'.code)
    assertEquals("ctrl+alt+k", hk?.spec)
  }

  @Test fun imeCompositionBlocksEscapeAndEnterStealingInMainAndQuickPanel() {
    val ctx = KeyContext(
      screen = Screen.MAIN, zone = FocusZone.SEARCH, quickLook = false, queryBlank = false,
      hasResults = true, isMac = false, imeComposing = true,
    )
    assertNull(KeyMap.map(Keystroke(K.ESCAPE), ctx))
    assertNull(KeyMap.map(Keystroke(K.ENTER), ctx))
    assertNull(quickKeyFor(Key.Escape, down = true, ctrl = false, meta = false, os = Os.MAC, imeComposing = true))
    assertNull(quickKeyFor(Key.Enter, down = true, ctrl = false, meta = false, os = Os.MAC, imeComposing = true))
    // Cmd+Y physical Cyrillic 'н' still toggles quick preview cleanly
    assertEquals(
      trawl.desktop.shell.QuickKey.TOGGLE_PREVIEW,
      quickKeyFor(Key.Unknown, down = true, ctrl = false, meta = true, os = Os.MAC, codePoint = 'н'.code),
    )
  }

  @Test fun x11ModifierMaskIgnoresXkbGroupBitsAndProvidesEvdevFallback() {
    val ctrlAlt = 0x4 or 0x8
    assertTrue(HotkeyX11.matchesModifiers(ctrlAlt, ctrlAlt), "Group 0 matches")
    assertTrue(HotkeyX11.matchesModifiers(ctrlAlt or 0x2000, ctrlAlt), "Group 1 (Russian ЙЦУКЕН, 0x2000) matches")
    assertTrue(HotkeyX11.matchesModifiers(ctrlAlt or 0x4000 or 0x2, ctrlAlt), "Group 2 (0x4000) + CapsLock matches")
    assertFalse(HotkeyX11.matchesModifiers(ctrlAlt or 0x1 or 0x2000, ctrlAlt), "Extra Shift still rejected")
    assertEquals(65, HotkeyX11.evdevAnsiKeycode("SPACE"))
    assertEquals(45, HotkeyX11.evdevAnsiKeycode("K"))
  }

  @Test fun rtlIsolatesWrapPathsAndSnippetsCleanly() {
    assertEquals("\u2066report_2026.pdf\u2069", Rtl.isolateLtr("report_2026.pdf"))
    assertEquals("\u2068فاتورة invoice.pdf\u2069", Rtl.isolateAuto("فاتورة invoice.pdf"))
    assertEquals("", Rtl.isolateLtr(""))
  }

  @Test fun tesseractDetectsInstalledTraineddataLanguagesWithoutHardcodingEngOnly() {
    val tmp = kotlin.io.path.createTempDirectory("tessdata").toFile()
    try {
      File(tmp, "eng.traineddata").writeText("x")
      File(tmp, "rus.traineddata").writeText("x")
      File(tmp, "ara.traineddata").writeText("x")
      File(tmp, "osd.traineddata").writeText("x")
      assertEquals("eng+rus+ara", TesseractOcr.detectInstalledLangs(searchDirs = listOf(tmp)))
    } finally {
      tmp.deleteRecursively()
    }
  }
}
