package trawl.desktop

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FileKindFilter
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import java.util.Locale

/**
 * Inline search-box filter parser supporting:
 *  - `type:video`/`type:videos`, `type:photo`/`type:photos`, `type:screenshot`/`type:screenshots`,
 *    `type:doc`/`type:documents`, `type:pdf`/`type:pdfs`, `type:audio`/`type:recordings`, `type:app`/`type:apps`
 *  - `ext:mp4`, `ext:pdf`, `ext:xlsx`, `ext:jpg,png` (leading dot optional)
 *
 * Delegates canonical singular/plural/alias matching to [FileKindFilter.parse] so Quick Panel, Main UI,
 * CLI, and MCP share one single source of truth.
 */
object InlineQueryFilters {
  data class Parsed(
    val remainingQuery: String,
    val kindFilter: KindFilter? = null,
    val screenshotOnly: Boolean = false,
    val extensions: Set<String> = emptySet(),
    val hasInlineFilter: Boolean = kindFilter != null || screenshotOnly || extensions.isNotEmpty(),
    val appsOnly: Boolean = false,
    val fileKindFilter: FileKindFilter? = null,
  ) {
    /**
     * Exact allowed [FileKind] set combining Desktop [chipFilter] (where `Photos` covers both `IMAGE` and `SCREENSHOT`
     * when [photosIncludesScreenshots] is true), [enabledKinds], and any inline `type:` filter by intersection.
     */
    fun effectiveKinds(
      chipFilter: KindFilter,
      enabledKinds: Set<FileKind>,
      photosIncludesScreenshots: Boolean = false,
    ): Set<FileKind> {
      if (appsOnly) return emptySet()
      val chipKinds = when {
        chipFilter == KindFilter.ALL -> enabledKinds
        chipFilter == KindFilter.PHOTOS && photosIncludesScreenshots -> setOf(FileKind.IMAGE, FileKind.SCREENSHOT).intersect(enabledKinds)
        else -> chipFilter.kinds.intersect(enabledKinds)
      }
      val inlineKinds = when {
        screenshotOnly -> setOf(FileKind.SCREENSHOT, FileKind.IMAGE).intersect(enabledKinds)
        kindFilter != null -> kindFilter.kinds.intersect(enabledKinds)
        else -> return chipKinds
      }
      return chipKinds.intersect(inlineKinds)
    }

    /** Intersects [chipFilter] with any inline `type:` filter (returns null when the two filters conflict / intersect to empty). */
    fun effectiveKindFilter(chipFilter: KindFilter, photosIncludesScreenshots: Boolean = false): KindFilter? {
      if (appsOnly) return null
      if (screenshotOnly) {
        val ok = chipFilter == KindFilter.ALL || chipFilter == KindFilter.SCREENSHOTS || (chipFilter == KindFilter.PHOTOS && photosIncludesScreenshots)
        return if (ok) KindFilter.ALL else null
      }
      val inline = kindFilter ?: return chipFilter
      if (chipFilter == KindFilter.ALL) return inline
      if (chipFilter == inline) return inline
      if (chipFilter == KindFilter.PHOTOS && inline == KindFilter.SCREENSHOTS && photosIncludesScreenshots) return KindFilter.SCREENSHOTS
      return null
    }

    /** True when [file] satisfies all inline `type:screenshot` and `ext:` constraints. */
    fun matchesFile(file: IndexedFile): Boolean {
      if (appsOnly) return false
      if (screenshotOnly && !isScreenshotFile(file)) return false
      if (kindFilter != null && !screenshotOnly && file.kind !in kindFilter.kinds) return false
      if (extensions.isNotEmpty()) {
        val ext = FileSubType.extensionOf(file.name) ?: return false
        if (ext !in extensions) return false
      }
      return true
    }
  }

  private val SCREENSHOT_NAME_PATTERNS = listOf(
    "screenshot", "screen shot", "screen_shot", "screen-shot", "scrnshot",
    "captura", "capture d'ecran", "capture d’ecran", "capture d'écran", "capture d’écran",
    "bildschirmfoto", "schermafbeelding", "schermata", "skarmavbild", "skärmavbild",
    "snip", "cleanshot", "shottr", "monosnap", "flameshot", "greenshot", "lightshot",
    "snagit", "gyazo", "spectacle",
  )

  /**
   * Cross-OS screenshot matcher: honors [FileKind.SCREENSHOT] directly AND matches common macOS/Windows/Linux
   * screenshot naming/folder conventions on [FileKind.IMAGE] so `type:screenshot` works across all OSes.
   */
  fun isScreenshotFile(file: IndexedFile): Boolean {
    if (file.kind == FileKind.SCREENSHOT) return true
    if (file.kind != FileKind.IMAGE) return false
    val lowerName = file.name.lowercase(Locale.ROOT)
    val lowerRel = file.relativePath.lowercase(Locale.ROOT)
    return SCREENSHOT_NAME_PATTERNS.any { p -> p in lowerName || p in lowerRel }
  }

  /**
   * Parses inline `type:...` and `ext:...` tokens from [rawQuery], leaving quoted phrases and ordinary words intact.
   * Unrecognized `type:foo` tokens stay in [Parsed.remainingQuery] as ordinary words so searches never silently drop text.
   */
  fun parse(rawQuery: String): Parsed {
    val trimmed = rawQuery.trim()
    if (trimmed.isEmpty() || (':' !in trimmed)) {
      return Parsed(remainingQuery = trimmed)
    }

    val kept = ArrayList<String>()
    var kindFilter: KindFilter? = null
    var fileKindFilter: FileKindFilter? = null
    var screenshotOnly = false
    var appsOnly = false
    val extensions = LinkedHashSet<String>()

    var i = 0
    val n = trimmed.length
    while (i < n) {
      while (i < n && trimmed[i].isWhitespace()) i++
      if (i >= n) break
      // Keep quoted phrases untouched.
      if (trimmed[i] == '"') {
        val start = i
        i++
        while (i < n && trimmed[i] != '"') i++
        if (i < n) i++
        kept += trimmed.substring(start, i)
        continue
      }
      val start = i
      while (i < n && !trimmed[i].isWhitespace()) i++
      val token = trimmed.substring(start, i)
      val colon = token.indexOf(':')
      if (colon <= 0 || colon == token.lastIndex) {
        kept += token
        continue
      }
      val key = token.substring(0, colon).lowercase(Locale.ROOT)
      val value = token.substring(colon + 1).lowercase(Locale.ROOT)
      when (key) {
        "type", "kind", "is" -> {
          val canonical = FileKindFilter.parse(value) ?: if (value == "ss") FileKindFilter.SCREENSHOTS else null
          if (canonical != null) {
            fileKindFilter = canonical
            when (canonical) {
              FileKindFilter.APPS -> {
                appsOnly = true
                kindFilter = null
                screenshotOnly = false
              }
              FileKindFilter.ALL -> {
                appsOnly = false
                kindFilter = null
                screenshotOnly = false
              }
              FileKindFilter.SCREENSHOTS -> {
                appsOnly = false
                kindFilter = KindFilter.SCREENSHOTS
                screenshotOnly = true
              }
              FileKindFilter.DOCUMENTS -> {
                appsOnly = false
                kindFilter = KindFilter.DOCUMENTS
                screenshotOnly = false
                if (value == "pdf" || value == "pdfs") extensions += "pdf"
              }
              else -> {
                appsOnly = false
                kindFilter = canonical.kindFilter
                screenshotOnly = false
              }
            }
          } else {
            kept += token
          }
        }
        "ext", "extension", "format" -> {
          val parts = value.split(',').map { it.trim().trimStart('.') }.filter { it.isNotEmpty() && it.all { ch -> ch.isLetterOrDigit() } }
          if (parts.isNotEmpty()) {
            extensions += parts
          } else {
            kept += token
          }
        }
        else -> kept += token
      }
    }

    return Parsed(
      remainingQuery = kept.joinToString(" ").trim(),
      kindFilter = kindFilter,
      screenshotOnly = screenshotOnly,
      extensions = extensions,
      hasInlineFilter = kindFilter != null || screenshotOnly || appsOnly || extensions.isNotEmpty(),
      appsOnly = appsOnly,
      fileKindFilter = fileKindFilter,
    )
  }
}
