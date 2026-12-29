package com.craneai.findr.ui.language

import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.dp
import com.craneai.findr.R
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunTextButton
import com.craneai.findr.ui.theme.SunType
import com.craneai.findr.ui.theme.sunBorder
import java.text.Normalizer
import java.util.Locale

private val COMBINING_MARKS = Regex("\\p{Mn}+")

private fun foldAscii(s: String): String =
  Normalizer.normalize(s, Normalizer.Form.NFD).replace(COMBINING_MARKS, "").lowercase(Locale.ROOT)

/** Matches [lang] against [rawQuery] by native name, English name, or BCP-47 tag (case- and diacritic-tolerant). */
internal fun matchesLanguageQuery(lang: AppLanguage, rawQuery: String): Boolean {
  val q = rawQuery.trim()
  if (q.isEmpty()) return true
  val qLower = q.lowercase(Locale.ROOT)
  val qFold = foldAscii(q)
  return lang.nativeName.lowercase(Locale.ROOT).contains(qLower) ||
    lang.englishName.lowercase(Locale.ROOT).contains(qLower) ||
    lang.tag.lowercase(Locale.ROOT).contains(qLower) ||
    (qFold.isNotEmpty() && (foldAscii(lang.nativeName).contains(qFold) || foldAscii(lang.englishName).contains(qFold)))
}

/** Applies a choice of language: the system recreates the screen on Android 13+, and before that we do. */
fun applyLanguage(activity: Activity?, tag: String?) {
  val context = activity ?: return
  AppLocale.set(context, tag)
  if (AppLocale.needsRecreate) activity.recreate()
}

@Composable
private fun LanguageFilterField(
  query: String,
  onQueryChange: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val t = LocalSunlight.current
  val shape = MaterialTheme.shapes.small
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = Sun.Target)
      .clip(shape)
      .background(t.paper)
      .border(Sun.Border, t.line2, shape)
      .padding(start = Sun.S12, end = Sun.S4),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(Icons.Rounded.Search, contentDescription = null, tint = t.ink2, modifier = Modifier.size(20.dp))
    Spacer(Modifier.width(Sun.S8))
    Box(Modifier.weight(1f).padding(vertical = Sun.S8), contentAlignment = Alignment.CenterStart) {
      if (query.isEmpty()) {
        Text(stringResource(R.string.language_title), style = SunType.Body, color = t.ink2)
      }
      BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        textStyle = SunType.Body.copy(color = t.ink),
        cursorBrush = SolidColor(t.ink),
        modifier = Modifier.fillMaxWidth(),
      )
    }
    if (query.isNotEmpty()) {
      IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(Sun.Target)) {
        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.search_clear), tint = t.ink2, modifier = Modifier.size(18.dp))
      }
    }
  }
}

/**
 * The languages, each in its own name (and, under it, in English when that differs), as one radio group. Selected is the
 * marker under ink with the ink edge, like every Sunlight choice. A "preview" translation says so.
 * [systemOption]: the first row follows the phone's language (Settings); onboarding has no such row.
 * [searchable]: shows a Sunlight filter field above the list so finding any language among 100 takes two keystrokes.
 */
@Composable
fun LanguageList(
  selectedTag: String?,
  onSelect: (String?) -> Unit,
  modifier: Modifier = Modifier,
  systemOption: Boolean = false,
  searchable: Boolean = true,
) {
  var query by rememberSaveable { mutableStateOf("") }
  val filtered = remember(query) { AppLanguages.shipped.filter { matchesLanguageQuery(it, query) } }
  Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
    if (searchable) {
      LanguageFilterField(query = query, onQueryChange = { query = it })
    }
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
      if (systemOption && query.isBlank()) {
        LanguageRow(
          title = stringResource(R.string.language_system),
          subtitle = stringResource(R.string.language_system_hint),
          titleLocale = null,
          preview = false,
          selected = selectedTag == null,
          onClick = { onSelect(null) },
        )
      }
      filtered.forEach { lang ->
        LanguageRow(
          title = lang.nativeName,
          subtitle = lang.englishName.takeIf { it != lang.nativeName },
          titleLocale = lang.tag,
          preview = lang.preview,
          selected = selectedTag != null && selectedTag.substringBefore('-').equals(lang.tag, ignoreCase = true),
          onClick = { onSelect(lang.tag) },
        )
      }
    }
  }
}

@Composable
private fun LanguageRow(title: String, subtitle: String?, titleLocale: String?, preview: Boolean, selected: Boolean, onClick: () -> Unit) {
  val t = LocalSunlight.current
  val shape = MaterialTheme.shapes.small
  val fg = if (selected) t.onMarker else t.ink
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = Sun.SettingsRow)
      .clip(shape)
      .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
      .background(if (selected) t.marker else t.paper)
      .border(Sun.Border, if (selected) t.onMarker else t.line2, shape)
      .padding(horizontal = Sun.S16, vertical = Sun.S8),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    RadioDot(selected, fg)
    Spacer(Modifier.width(Sun.S16))
    Column(Modifier.weight(1f)) {
      // The name is set in its own language, so it is shaped (Arabic) and read aloud (TalkBack) as that language.
      val bold = SunType.BodyLarge.copy(fontWeight = FontWeight.Bold)
      Text(title, style = if (titleLocale != null) bold.merge(TextStyle(localeList = LocaleList(titleLocale))) else bold, color = fg)
      if (subtitle != null) Text(subtitle, style = SunType.Body, color = if (selected) t.onMarker else t.ink2)
    }
    if (preview) {
      Spacer(Modifier.width(Sun.S8))
      Text(
        stringResource(R.string.language_preview),
        style = SunType.CaptionBold,
        color = fg,
        modifier = Modifier.sunBorder(CircleShape, color = fg).padding(horizontal = 10.dp, vertical = 2.dp),
      )
    }
  }
}

@Composable
private fun RadioDot(selected: Boolean, color: androidx.compose.ui.graphics.Color) {
  Box(Modifier.size(24.dp).border(Sun.Border, color, CircleShape), contentAlignment = Alignment.Center) {
    if (selected) Box(Modifier.size(12.dp).clip(CircleShape).background(color))
  }
}

/** Settings: searchable lazy list in a dialog, with "the phone's language" first. Choosing applies at once and closes it. */
@Composable
fun LanguageDialog(onDismiss: () -> Unit) {
  val activity = LocalActivity.current
  val current = activity?.let { AppLocale.current(it) }
  var query by rememberSaveable { mutableStateOf("") }
  val filtered = remember(query) { AppLanguages.shipped.filter { matchesLanguageQuery(it, query) } }
  AlertDialog(
    onDismissRequest = onDismiss,
    modifier = Modifier.sunBorder(MaterialTheme.shapes.medium),
    shape = MaterialTheme.shapes.medium,
    containerColor = MaterialTheme.colorScheme.background,
    tonalElevation = 0.dp,
    title = { Text(stringResource(R.string.language_title), style = SunType.Heading) },
    text = {
      Column(Modifier.fillMaxWidth()) {
        LanguageFilterField(query = query, onQueryChange = { query = it })
        Spacer(Modifier.height(Sun.S8))
        LazyColumn(
          Modifier
            .fillMaxWidth()
            .heightIn(max = 420.dp)
            .selectableGroup(),
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          if (query.isBlank()) {
            item(key = "system", contentType = "lang_row") {
              LanguageRow(
                title = stringResource(R.string.language_system),
                subtitle = stringResource(R.string.language_system_hint),
                titleLocale = null,
                preview = false,
                selected = current == null,
                onClick = { onDismiss(); applyLanguage(activity, null) },
              )
            }
          }
          items(filtered, key = { it.tag }, contentType = { "lang_row" }) { lang ->
            LanguageRow(
              title = lang.nativeName,
              subtitle = lang.englishName.takeIf { it != lang.nativeName },
              titleLocale = lang.tag,
              preview = lang.preview,
              selected = current != null && current.substringBefore('-').equals(lang.tag, ignoreCase = true),
              onClick = { onDismiss(); applyLanguage(activity, lang.tag) },
            )
          }
        }
      }
    },
    confirmButton = { SunTextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_close)) } },
  )
}
