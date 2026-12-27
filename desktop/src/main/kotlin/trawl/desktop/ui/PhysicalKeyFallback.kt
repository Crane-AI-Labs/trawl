package trawl.desktop.ui

/**
 * Zero-reflection physical QWERTY shortcut fallback for non-Latin keyboard layouts
 * (Russian ЙЦУКЕН, Ukrainian, Arabic, Greek, Hebrew).
 *
 * On Linux X11 / JVM AWT, pressing `Ctrl+Л` (physical `K` on Russian ЙЦУКЕН) can arrive as
 * `Key.Unknown` (`VK_UNDEFINED`) with a Cyrillic `utf16CodePoint` (`'л'`). Mapping the active
 * character back to its physical ANSI QWERTY shortcut key whenever a command modifier (`Ctrl` or
 * `Meta`) is held keeps `Ctrl/Cmd+K/F/C/A/Y` and `,` working on every modular OpenJDK/jpackage
 * build with ZERO `sun.awt` reflection or `--add-opens`.
 */
object PhysicalKeyFallback {
  private val CHAR_TO_SHORTCUT: Map<Char, K> = mapOf(
    // Russian / Ukrainian / Belarusian (ЙЦУКЕН)
    'л' to K.LETTER_K, 'Л' to K.LETTER_K,
    'а' to K.LETTER_F, 'А' to K.LETTER_F,
    'с' to K.LETTER_C, 'С' to K.LETTER_C,
    'ф' to K.LETTER_A, 'Ф' to K.LETTER_A,
    'н' to K.LETTER_Y, 'Н' to K.LETTER_Y,
    'б' to K.COMMA, 'Б' to K.COMMA,
    // Arabic (101)
    'ن' to K.LETTER_K,
    'ب' to K.LETTER_F,
    'ؤ' to K.LETTER_C,
    'ش' to K.LETTER_A,
    'غ' to K.LETTER_Y,
    'و' to K.COMMA,
    // Greek
    'κ' to K.LETTER_K, 'Κ' to K.LETTER_K,
    'φ' to K.LETTER_F, 'Φ' to K.LETTER_F,
    'ψ' to K.LETTER_C, 'Ψ' to K.LETTER_C,
    'α' to K.LETTER_A, 'Α' to K.LETTER_A,
    'υ' to K.LETTER_Y, 'Υ' to K.LETTER_Y,
    // Hebrew
    'ל' to K.LETTER_K,
    'כ' to K.LETTER_F,
    'ב' to K.LETTER_C,
    'ש' to K.LETTER_A,
    'ט' to K.LETTER_Y,
    'ת' to K.COMMA,
  )

  private val CHAR_TO_HOTKEY_LETTER: Map<Char, String> = mapOf(
    // Russian ЙЦУКЕН full A-Z map for shortcut recorder
    'ф' to "A", 'и' to "B", 'с' to "C", 'в' to "D", 'у' to "E", 'а' to "F", 'п' to "G",
    'р' to "H", 'ш' to "I", 'о' to "J", 'л' to "K", 'д' to "L", 'ь' to "M", 'т' to "N",
    'щ' to "O", 'з' to "P", 'й' to "Q", 'к' to "R", 'ы' to "S", 'е' to "T", 'г' to "U",
    'м' to "V", 'ц' to "W", 'ч' to "X", 'н' to "Y", 'я' to "Z",
    // Arabic (101) common shortcut keys
    'ش' to "A", '\uFEFB' to "B", 'ؤ' to "C", 'ي' to "D", 'ث' to "E", 'ب' to "F", 'ل' to "G",
    'ا' to "H", 'ه' to "I", 'ت' to "J", 'ن' to "K", 'م' to "L", 'ة' to "M", 'ى' to "N",
    'خ' to "O", 'ح' to "P", 'ض' to "Q", 'ق' to "R", 'س' to "S", 'ف' to "T", 'ع' to "U",
    'ر' to "V", 'ص' to "W", 'ء' to "X", 'غ' to "Y", 'ئ' to "Z",
    // Greek
    'α' to "A", 'β' to "B", 'ψ' to "C", 'δ' to "D", 'ε' to "E", 'φ' to "F", 'γ' to "G",
    'η' to "H", 'ι' to "I", 'ξ' to "J", 'κ' to "K", 'λ' to "L", 'μ' to "M", 'ν' to "N",
    'ο' to "O", 'π' to "P", 'ρ' to "R", 'σ' to "S", 'τ' to "T", 'θ' to "U", 'ω' to "V",
    'χ' to "X", 'υ' to "Y", 'ζ' to "Z",
    // Hebrew
    'ש' to "A", 'נ' to "B", 'ב' to "C", 'ג' to "D", 'ק' to "E", 'כ' to "F", 'ע' to "G",
    'י' to "H", 'ן' to "I", 'ח' to "J", 'ל' to "K", 'ך' to "L", 'צ' to "M", 'מ' to "N",
    'ם' to "O", 'פ' to "P", 'ר' to "R", 'ד' to "S", 'א' to "T", 'ו' to "U", 'ה' to "V",
    'ס' to "X", 'ט' to "Y", 'ז' to "Z",
  )

  /**
   * Resolves a physical shortcut [K] when a command modifier (`ctrl || meta`) is held and Compose
   * reported a non-Latin character (or `Key.Unknown`). Returns null when no physical fallback applies.
   */
  fun shortcutKeyFor(codePoint: Int, hasCommandModifier: Boolean): K? {
    if (!hasCommandModifier || codePoint <= 0 || codePoint > Char.MAX_VALUE.code) return null
    return CHAR_TO_SHORTCUT[codePoint.toChar()]
  }

  /** Resolves an ANSI hotkey letter (`"A".."Z"`) from a non-Latin typed char for the Settings shortcut recorder. */
  fun hotkeyLetterFor(codePoint: Int): String? {
    if (codePoint <= 0 || codePoint > Char.MAX_VALUE.code) return null
    return CHAR_TO_HOTKEY_LETTER[codePoint.toChar().lowercaseChar()]
  }
}
