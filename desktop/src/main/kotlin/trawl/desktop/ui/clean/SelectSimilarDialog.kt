package trawl.desktop.ui.clean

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import java.io.File
import kotlin.math.roundToInt
import trawl.desktop.rethrowIfCancellationOrFatal
import trawl.desktop.AppController
import trawl.desktop.clean.SimilarMatch
import trawl.desktop.clean.SimilarPhotoScanner
import trawl.desktop.clean.SmartKeepRanker
import trawl.desktop.privacy.LocalPreviewBlur
import trawl.desktop.t
import trawl.desktop.tn
import trawl.desktop.ui.Badge
import trawl.desktop.ui.FilterChip
import trawl.desktop.ui.Icons
import trawl.desktop.ui.PathText
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunButton
import trawl.desktop.ui.SunDivider
import trawl.desktop.ui.SunIconButton
import trawl.desktop.ui.SunProgress
import trawl.desktop.ui.SunTextButton
import trawl.desktop.ui.SunType
import trawl.desktop.ui.a11yHeading

/**
 * Interactive "Select Similar" modal dialog powered by Trawl's existing offline embeddings:
 * adjusts cosine similarity tightness (`78%..98%`), toggles `Same type only` (default) vs `All file types`,
 * previews matched files with `%` badges, and pushes the selected group into MainScreen multi-select.
 */
@Composable
fun SelectSimilarDialog(
  seed: IndexedFile,
  c: AppController,
  onSelectMatches: (List<IndexedFile>) -> Unit,
  onDismiss: () -> Unit,
) {
  var threshold by remember(seed.id) { mutableFloatStateOf(SimilarPhotoScanner.DEFAULT_SELECT_SIMILAR_THRESHOLD) }
  var sameKindOnly by remember(seed.id) { mutableStateOf(true) }
  var loading by remember(seed.id) { mutableStateOf(true) }
  var allCandidates by remember(seed.id, sameKindOnly) { mutableStateOf<List<SimilarMatch>>(emptyList()) }
  var error by remember(seed.id, sameKindOnly) { mutableStateOf<String?>(null) }

  // Load down to the broadest slider cutoff (0.78f) per scope so dragging the slider filters instantaneously.
  LaunchedEffect(seed.id, sameKindOnly) {
    loading = true
    error = null
    try {
      allCandidates = c.findSimilarMatches(seed, minSimilarity = 0.78f, sameKindOnly = sameKindOnly, limit = 100)
    } catch (t: Throwable) {
      t.rethrowIfCancellationOrFatal()
      c.appLog.logException("findSimilarMatches failed", t)
      error = trawl.desktop.UserErrorMapper.toUserMessage(t, "clean_error_failed")
      allCandidates = emptyList()
    } finally {
      loading = false
    }
  }

  val matched = remember(allCandidates, threshold) {
    allCandidates.filter { it.similarity >= threshold }
  }

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    SelectSimilarDialogContent(
      seed = seed,
      threshold = threshold,
      onThresholdChange = { threshold = it },
      sameKindOnly = sameKindOnly,
      onSameKindOnlyChange = { sameKindOnly = it },
      matches = matched,
      loading = loading,
      error = error,
      fileOf = c::fileOf,
      onSelectAll = {
        val chosen = buildList {
          add(seed)
          matched.forEach { if (it.file.id != seed.id) add(it.file) }
        }
        onSelectMatches(chosen)
      },
      onDismiss = onDismiss,
    )
  }
}

@Composable
internal fun SelectSimilarDialogContent(
  seed: IndexedFile,
  threshold: Float,
  onThresholdChange: (Float) -> Unit,
  sameKindOnly: Boolean,
  onSameKindOnlyChange: (Boolean) -> Unit,
  matches: List<SimilarMatch>,
  loading: Boolean = false,
  error: String? = null,
  fileOf: (IndexedFile) -> File = { File(SmartKeepRanker.pathOf(it)) },
  onSelectAll: () -> Unit = {},
  onDismiss: () -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val shape = RoundedCornerShape(14.dp)
  val pct = (threshold * 100f).roundToInt().coerceIn(78, 98)
  val tightnessWord = when {
    pct >= 94 -> t("select_similar_tight_near")
    pct >= 86 -> t("select_similar_tight_high")
    else -> t("select_similar_tight_broad")
  }
  val seedLabel = if (blur.hides(seed)) t("hidden_tile") else seed.name

  Column(
    modifier
      .widthIn(min = 480.dp, max = 660.dp)
      .heightIn(max = 680.dp)
      .clip(shape)
      .background(tk.paper)
      .border(Sun.Border, tk.line, shape)
      .padding(Sun.S20),
    verticalArrangement = Arrangement.spacedBy(Sun.S12),
  ) {
    // Header
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Icon(Icons.Sparkles, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.Icon))
      Column(Modifier.weight(1f)) {
        Text(t("select_similar_title"), style = SunType.Heading, color = tk.ink, modifier = Modifier.a11yHeading())
        Text(t("select_similar_subtitle"), style = SunType.Caption, color = tk.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
      }
      SunIconButton(Icons.Close, t("action_close"), onDismiss)
    }

    // Seed file strip
    Row(
      Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(tk.paper2)
        .border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp)).padding(horizontal = Sun.S12, vertical = Sun.S8),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(Sun.S8),
    ) {
      Badge(t("select_similar_seed_badge"), marker = true)
      Text(seedLabel, style = SunType.Label, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
      Text(formatBytes(seed.sizeBytes), style = SunType.Caption, color = tk.ink2)
    }

    // Tightness slider card
    Column(
      Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(tk.paper2)
        .border(Sun.Hairline, tk.line2, RoundedCornerShape(10.dp)).padding(horizontal = Sun.S16, vertical = Sun.S12),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(t("select_similar_tightness"), style = SunType.Label, color = tk.ink, modifier = Modifier.weight(1f))
        Text(
          t("select_similar_cutoff_summary", tightnessWord, pct.toString(), formatCount(matches.size)),
          style = SunType.CaptionBold,
          color = tk.ink,
        )
      }
      Slider(
        value = threshold.coerceIn(0.78f, 0.98f),
        onValueChange = { onThresholdChange((it * 100f).roundToInt() / 100f) },
        valueRange = 0.78f..0.98f,
        colors = SliderDefaults.colors(
          thumbColor = tk.ink,
          activeTrackColor = tk.marker,
          inactiveTrackColor = tk.line2.copy(alpha = 0.45f),
        ),
      )
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(t("select_similar_label_broad"), style = SunType.Caption, color = tk.ink2)
        Text(t("select_similar_label_topic"), style = SunType.Caption, color = tk.ink2)
        Text(t("select_similar_label_exact"), style = SunType.Caption, color = tk.ink2)
      }
    }

    // 2-way scope toggle (Same type only default vs All file types)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      FilterChip(
        label = t("select_similar_same_type"),
        icon = null,
        selected = sameKindOnly,
        onClick = { onSameKindOnlyChange(true) },
      )
      FilterChip(
        label = t("select_similar_all_types"),
        icon = null,
        selected = !sameKindOnly,
        onClick = { onSameKindOnlyChange(false) },
      )
    }

    // Live match cards
    Box(Modifier.weight(1f, fill = false).heightIn(min = 160.dp, max = 300.dp).fillMaxWidth()) {
      when {
        loading -> Column(Modifier.fillMaxWidth().padding(vertical = Sun.S20), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
          Text(t("select_similar_loading"), style = SunType.Body, color = tk.ink2)
          SunProgress(null, thickness = 8.dp)
        }
        error != null -> Text(error, style = SunType.Body, color = tk.danger)
        matches.isEmpty() -> Box(
          Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(tk.paper2)
            .border(Sun.Hairline, tk.line2, RoundedCornerShape(10.dp)).padding(Sun.S20),
          contentAlignment = Alignment.Center,
        ) {
          Text(t("select_similar_empty"), style = SunType.Body, color = tk.ink2)
        }
        else -> LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
          items(matches.chunked(3)) { rowMatches ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
              rowMatches.forEach { m ->
                SimilarMatchCard(
                  match = m,
                  hidden = blur.hides(m.file),
                  diskFile = fileOf(m.file),
                  modifier = Modifier.weight(1f),
                )
              }
              repeat(3 - rowMatches.size) { Spacer(Modifier.weight(1f)) }
            }
          }
        }
      }
    }

    SunDivider()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
      SunTextButton(onClick = onDismiss) { Text(t("action_cancel"), style = SunType.Label) }
      Spacer(Modifier.width(Sun.S8))
      SunButton(onClick = onSelectAll, enabled = matches.isNotEmpty() && !loading) {
        Icon(Icons.Check, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        Spacer(Modifier.width(6.dp))
        Text(
          tn("select_similar_confirm", matches.size, formatCount(matches.size)),
          style = SunType.Label,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun SimilarMatchCard(
  match: SimilarMatch,
  hidden: Boolean,
  diskFile: File,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val f = match.file
  val pct = (match.similarity * 100f).roundToInt().coerceIn(1, 99)
  val shape = RoundedCornerShape(8.dp)
  val folder = remember(f.id, hidden) { if (hidden) "" else compactDisplayPath(diskFile.parent.orEmpty(), keepSegments = 2) }
  Column(
    modifier.clip(shape).background(tk.paper2).border(Sun.Hairline, tk.line2, shape).padding(6.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Box(
      Modifier.fillMaxWidth().height(76.dp).clip(RoundedCornerShape(6.dp)).background(tk.paper),
      contentAlignment = Alignment.Center,
    ) {
      CleanFileThumb(file = f, diskFile = diskFile, hidden = hidden, side = 220, modifier = Modifier.fillMaxSize())
      Box(
        Modifier.align(Alignment.BottomStart).padding(4.dp).clip(CircleShape)
          .background(tk.marker).border(Sun.Hairline, tk.onMarker, CircleShape)
          .padding(horizontal = 6.dp, vertical = 1.dp),
      ) {
        Text("$pct%", style = SunType.CaptionBold, color = tk.onMarker)
      }
    }
    Text(if (hidden) t("hidden_tile") else f.name, style = SunType.CaptionBold, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(
      listOfNotNull(folder.takeIf { it.isNotBlank() }, formatBytes(f.sizeBytes)).joinToString(" · "),
      style = SunType.Caption,
      color = tk.ink2,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}
