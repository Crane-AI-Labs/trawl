package com.craneai.findr.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craneai.findr.R
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunType

/**
 * Sunlight modal dialog allowing users to inspect and edit the locally recognized OCR / speech / document text
 * stored in Trawl's local SQLite search index without altering the original file on disk.
 */
@Composable
internal fun EditRecognizedTextDialog(
  file: IndexedFile,
  loadText: suspend () -> String,
  onSave: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  val t = LocalSunlight.current
  var loading by remember(file.id) { mutableStateOf(true) }
  var text by remember(file.id) { mutableStateOf("") }

  LaunchedEffect(file.id) {
    loading = true
    text = runCatching { loadText() }.getOrDefault("")
    loading = false
  }

  AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = t.paper,
    title = {
      Text(
        text = stringResource(R.string.edit_text_title),
        style = SunType.BodyLarge.copy(fontWeight = FontWeight.Bold),
        color = t.ink,
      )
    },
    text = {
      Column(
        Modifier.fillMaxWidth().testTag("edit-recognized-text-dialog"),
        verticalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        Text(
          text = file.name,
          style = SunType.Label,
          color = t.ink,
          maxLines = 2,
          overflow = TextOverflow.MiddleEllipsis,
        )
        Text(
          text = stringResource(R.string.edit_text_hint),
          style = SunType.Caption,
          color = t.ink2,
        )
        if (loading) {
          Column(
            Modifier.fillMaxWidth().heightIn(min = 120.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
          ) {
            CircularProgressIndicator(color = t.ink, strokeWidth = 2.5.dp)
          }
        } else {
          OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = {
              Text(
                stringResource(R.string.edit_text_placeholder),
                style = SunType.Body,
                color = t.ink2,
              )
            },
            textStyle = SunType.Body.copy(color = t.ink),
            minLines = 5,
            maxLines = 12,
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 140.dp, max = 320.dp)
              .testTag("edit-recognized-text-field"),
          )
        }
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.settings_cancel), style = SunType.Label, color = t.ink2)
      }
    },
    confirmButton = {
      TextButton(
        onClick = { onSave(text) },
        enabled = !loading,
        modifier = Modifier.testTag("edit-recognized-text-save-btn"),
      ) {
        Text(stringResource(R.string.edit_text_save), style = SunType.Label, color = t.ink)
      }
    },
  )
}
