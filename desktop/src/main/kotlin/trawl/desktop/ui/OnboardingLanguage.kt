package trawl.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp
import com.craneai.findr.ui.theme.LocalSunlight
import java.text.Normalizer
import java.util.Locale
import trawl.desktop.AppController
import trawl.desktop.AppLanguage
import trawl.desktop.Languages
import trawl.desktop.t

private val COMBINING_MARKS = Regex("\\p{Mn}+")

private fun foldAscii(s: String): String =
  Normalizer.normalize(s, Normalizer.Form.NFD).replace(COMBINING_MARKS, "").lowercase(Locale.ROOT)

/** Filters [languages] by native name, English name, or BCP-47 tag (case- and diacritic-tolerant). */
internal fun filterLanguages(languages: List<AppLanguage>, rawQuery: String): List<AppLanguage> {
  val q = rawQuery.trim()
  if (q.isEmpty()) return languages
  val qLower = q.lowercase(Locale.ROOT)
  val qFold = foldAscii(q)
  return languages.filter { l ->
    l.nativeName.lowercase(Locale.ROOT).contains(qLower) ||
      l.englishName.lowercase(Locale.ROOT).contains(qLower) ||
      l.tag.lowercase(Locale.ROOT).contains(qLower) ||
      (qFold.isNotEmpty() && (foldAscii(l.nativeName).contains(qFold) || foldAscii(l.englishName).contains(qFold)))
  }
}

/** Shared Sunlight filter input for the onboarding and Settings language pickers. */
@Composable
internal fun LanguageFilterBox(
  query: String,
  onQueryChange: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(12.dp)
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = 44.dp)
      .clip(shape)
      .background(tk.paper)
      .border(Sun.Border, tk.line2, shape)
      .padding(start = Sun.S12, end = Sun.S4),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(Icons.Search, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(18.dp))
    Spacer(Modifier.width(Sun.S8))
    Box(Modifier.weight(1f).padding(vertical = Sun.S8), contentAlignment = Alignment.CenterStart) {
      if (query.isEmpty()) {
        Text(t("language_title"), style = SunType.Body, color = tk.ink2)
      }
      BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        textStyle = SunType.Body.copy(color = tk.ink),
        cursorBrush = SolidColor(tk.ink),
        modifier = Modifier.fillMaxWidth().a11yLabel(t("language_title")),
      )
    }
    if (query.isNotEmpty()) {
      A11yIconButton(Icons.Close, t("search_clear"), { onQueryChange("") })
    }
  }
}

/**
 * The first thing a new person sees: the language, before anything is explained in a language they may not read. It lists the shipped
 * languages in their own words (searchable by native name, English name, or code) and preselects the one the computer is set to
 * (English when the computer's language is not shipped). Choosing one redraws the window in it at once, so the person sees the effect;
 * Continue goes on to the usual first-run page.
 */
object LanguagePage {
  /** Whether the page still has to be shown this run. Held here, not in a `remember`: choosing a language redraws the whole window from the top. */
  var pending: Boolean by mutableStateOf(true)

  /** The language the computer is set to, among the shipped ones; English when it is none of them. */
  fun preselect(computer: Locale = Locale.getDefault(), shipped: List<AppLanguage> = Languages.shipped): AppLanguage =
    shipped.firstOrNull { it.tag.equals(computer.language, ignoreCase = true) } ?: shipped.first { it.tag == "en" }

  /** The language ticked on the page: the person's pick when there is one, else the computer's. */
  fun selected(saved: String?, computer: Locale = Locale.getDefault()): AppLanguage = Languages.byTag(saved) ?: preselect(computer)
}

@Composable
fun LanguagePageScreen(c: AppController) {
  val settings by c.settings.collectAsState()
  LanguagePageContent(LanguagePage.selected(settings.language), LanguagePage.preselect(), { c.setLanguage(it) }, { LanguagePage.pending = false })
}

/** The page itself, with no controller, so it can be drawn on its own (the screenshots do). */
@Composable
fun LanguagePageContent(selected: AppLanguage, computer: AppLanguage, onPick: (String) -> Unit, onContinue: () -> Unit) {
  val tk = LocalSunlight.current
  var query by remember { mutableStateOf("") }
  val ordered = remember(query, selected.tag, computer.tag) {
    val base = filterLanguages(Languages.shipped, query)
    if (query.isNotBlank()) base
    else {
      // Keep the selected and computer languages immediately reachable at the top when the list grows large.
      val pinned = listOf(selected, computer).distinctBy { it.tag }
      val pinnedTags = pinned.map { it.tag }.toSet()
      val headNeedsPin = pinned.any { p -> base.indexOfFirst { it.tag == p.tag } >= 8 }
      if (headNeedsPin) pinned + base.filterNot { it.tag in pinnedTags } else base
    }
  }
  val rows = remember(ordered) { ordered.chunked(2) }
  Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Column(Modifier.widthIn(max = 760.dp).padding(horizontal = Sun.S24, vertical = Sun.S32)) {
      Wordmark(markSize = 48.dp)
      Spacer(Modifier.height(Sun.S16))
      Text(t("language_title"), style = SunType.Display, color = MaterialTheme.colorScheme.onBackground)
      Spacer(Modifier.height(Sun.S12))
      Text(t("language_intro", t("app_name")), style = SunType.BodyLarge, color = tk.ink)
      Spacer(Modifier.height(Sun.S16))
      LanguageFilterBox(query = query, onQueryChange = { query = it })
      Spacer(Modifier.height(Sun.S12))
      LazyColumn(
        Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 400.dp),
        verticalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        items(rows, key = { pair -> pair.joinToString(",") { it.tag } }, contentType = { "lang_pair" }) { pair ->
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
            pair.forEach { l ->
              val label = if (l.preview) "${l.nativeName} (${t("settings_language_preview")})" else l.nativeName
              FilterChip(label, null, l.tag == selected.tag, { onPick(l.tag) }, Modifier.weight(1f))
            }
            if (pair.size == 1) Spacer(Modifier.weight(1f))
          }
        }
      }
      Spacer(Modifier.height(Sun.S12))
      // Said in the language on screen; it names the computer's language in its own words so it reads in any of them.
      Text("${computer.nativeName}: ${t("language_this_computer")}", style = SunType.Caption, color = tk.ink2)
      Spacer(Modifier.height(Sun.S24))
      SunButton(onClick = onContinue) { Text(t("language_continue"), style = SunType.Label) }
    }
  }
}
