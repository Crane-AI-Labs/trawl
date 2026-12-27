package com.craneai.findr.ui.clean

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craneai.findr.R
import com.craneai.findr.clean.VirtualTopic
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.FileThumbnail
import com.craneai.findr.ui.common.LocalPreviewBlur
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunType
import com.craneai.findr.ui.theme.sunContentWidth

/** Six warm Sunlight Observatory accent tones shared across Topics and the 3D Data Map. */
internal val TopicObservatoryColors: List<Color> = listOf(
  Color(0xFFE09F3E), // Sun Gold
  Color(0xFF4EA8DE), // Horizon Blue
  Color(0xFF52B788), // Meadow Green
  Color(0xFFE07A5F), // Terracotta
  Color(0xFFA78BFA), // Dusk Violet
  Color(0xFF2EC4B6), // Lagoon Teal
)

internal fun topicAccentColor(colorIndex: Int): Color =
  TopicObservatoryColors[colorIndex.floorMod(TopicObservatoryColors.size)]

private fun Int.floorMod(m: Int): Int = ((this % m) + m) % m

/**
 * Sunlight Editorial Virtual Smart Collections ("Topics") screen.
 * Read-only cross-folder groupings — zero files moved; Privacy Blur respected via [FileThumbnail].
 */
@Composable
fun TopicsScreen(
  state: TopicsUiState,
  onLoad: (force: Boolean) -> Unit,
  onSelectTopic: (String?) -> Unit,
  onOpenFile: (IndexedFile) -> Unit,
  onOpenOrganize: () -> Unit,
  onBack: () -> Unit,
) {
  LaunchedEffect(Unit) { onLoad(false) }

  val t = LocalSunlight.current
  val selectedTopic = state.snapshot?.topics?.firstOrNull { it.id == state.selectedTopicId }
  val fontScale = LocalDensity.current.fontScale
  val screenWidthDp = LocalConfiguration.current.screenWidthDp
  val columns = if (fontScale >= 1.3f || screenWidthDp < 400) 1 else 2

  Column(
    Modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background)
      .statusBarsPadding()
      .navigationBarsPadding()
      .testTag("topics-screen"),
  ) {
    // Top bar
    Row(
      Modifier
        .sunContentWidth()
        .padding(horizontal = Sun.S8, vertical = Sun.S8)
        .heightIn(min = 48.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(
        onClick = { if (selectedTopic != null) onSelectTopic(null) else onBack() },
        modifier = Modifier.minimumInteractiveComponentSize().testTag("topics-back-btn"),
      ) {
        Icon(
          Icons.AutoMirrored.Outlined.ArrowBack,
          contentDescription = stringResource(R.string.settings_back),
          tint = t.ink,
        )
      }
      Column(Modifier.weight(1f).padding(horizontal = Sun.S4)) {
        Text(
          text = selectedTopic?.name ?: stringResource(R.string.topics_title),
          style = SunType.Title,
          color = t.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.semantics { heading() },
        )
        val subtitle = when {
          selectedTopic != null -> stringResource(
            R.string.topics_card_meta,
            formatCount(selectedTopic.fileCount),
            formatCount(selectedTopic.folderCount),
          )
          state.snapshot != null && state.snapshot.topics.isNotEmpty() -> stringResource(
            R.string.topics_header_summary,
            formatCount(state.snapshot.topics.size),
            formatCount(state.snapshot.sampledFiles),
          )
          else -> stringResource(R.string.topics_subtitle)
        }
        Text(
          text = subtitle,
          style = SunType.Caption,
          color = t.ink2,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
      if (selectedTopic == null) {
        IconButton(
          onClick = { onLoad(true) },
          modifier = Modifier.minimumInteractiveComponentSize().testTag("topics-refresh-btn"),
        ) {
          Icon(
            Icons.Outlined.Refresh,
            contentDescription = stringResource(R.string.topics_refresh),
            tint = t.ink,
          )
        }
      }
    }

    when {
      state.loading && state.snapshot == null -> {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(Sun.Gutter),
          ) {
            CircularProgressIndicator(color = t.ink, strokeWidth = 2.5.dp)
            Text(stringResource(R.string.topics_loading), style = SunType.Body, color = t.ink2)
          }
        }
      }

      state.error != null -> {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(Sun.Gutter),
          ) {
            Text(state.error, style = SunType.Body, color = t.ink)
            Button(
              onClick = { onLoad(true) },
              colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
            ) {
              Text(stringResource(R.string.clean_retry), style = SunType.Label)
            }
          }
        }
      }

      selectedTopic != null -> {
        TopicDetailList(
          topic = selectedTopic,
          onOpenFile = onOpenFile,
        )
      }

      state.snapshot == null || state.snapshot.topics.isEmpty() -> {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.sunContentWidth().padding(Sun.Gutter),
          ) {
            Text(stringResource(R.string.topics_empty_title), style = SunType.Title, color = t.ink)
            Text(stringResource(R.string.topics_empty_body), style = SunType.Body, color = t.ink2)
            Spacer(Modifier.height(4.dp))
            Button(
              onClick = onOpenOrganize,
              colors = ButtonDefaults.buttonColors(containerColor = t.marker, contentColor = t.onMarker),
            ) {
              Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(8.dp))
              Text(stringResource(R.string.organize_title), style = SunType.Label)
            }
          }
        }
      }

      else -> {
        LazyVerticalGrid(
          columns = GridCells.Fixed(columns),
          contentPadding = PaddingValues(horizontal = Sun.Gutter, vertical = Sun.S8),
          horizontalArrangement = Arrangement.spacedBy(Sun.S12),
          verticalArrangement = Arrangement.spacedBy(Sun.S12),
          modifier = Modifier.fillMaxSize().sunContentWidth().testTag("topics-grid"),
        ) {
          items(state.snapshot.topics, key = { it.id }, contentType = { "topic-card" }) { topic ->
            TopicCollectionCard(
              topic = topic,
              onClick = { onSelectTopic(topic.id) },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun TopicCollectionCard(
  topic: VirtualTopic,
  onClick: () -> Unit,
) {
  val t = LocalSunlight.current
  val accent = topicAccentColor(topic.colorIndex)
  val shape = RoundedCornerShape(16.dp)
  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .clip(shape)
      .clickable(onClick = onClick)
      .testTag("topic-card-${topic.id}"),
    shape = shape,
    color = t.paper2,
    border = BorderStroke(Sun.Border, t.line),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Column(
      Modifier.fillMaxWidth().padding(Sun.S12),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      // Representative thumbnails (Privacy Blur respected automatically by FileThumbnail!)
      Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        val previewFiles = topic.files.take(3)
        for (f in previewFiles) {
          FileThumbnail(
            file = f,
            modifier = Modifier
              .weight(1f)
              .height(64.dp)
              .clip(RoundedCornerShape(10.dp))
              .border(1.dp, t.line2.copy(alpha = 0.35f), RoundedCornerShape(10.dp)),
            iconSize = 22.dp,
          )
        }
        repeat((3 - previewFiles.size).coerceAtLeast(0)) {
          Spacer(Modifier.weight(1f).height(64.dp))
        }
      }

      // Accent dot + Topic title
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(accent))
        Text(
          text = topic.name,
          style = SunType.Label,
          color = t.ink,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
      }

      // File count + folder count subtitle
      Text(
        text = stringResource(
          R.string.topics_card_meta,
          formatCount(topic.fileCount),
          formatCount(topic.folderCount),
        ),
        style = SunType.Caption,
        color = t.ink2,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )

      // Top folder names pill row
      val folderLine = topic.folderBreakdown.take(2).joinToString(" · ") { it.first }
      if (folderLine.isNotEmpty()) {
        Text(
          text = folderLine,
          style = SunType.Caption,
          color = t.ink2.copy(alpha = 0.85f),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun TopicDetailList(
  topic: VirtualTopic,
  onOpenFile: (IndexedFile) -> Unit,
) {
  val t = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val storageLabel = stringResource(R.string.organize_storage_label)
  LazyColumn(
    contentPadding = PaddingValues(horizontal = Sun.Gutter, vertical = Sun.S8),
    verticalArrangement = Arrangement.spacedBy(Sun.S8),
    modifier = Modifier.fillMaxSize().sunContentWidth().testTag("topic-detail-list"),
  ) {
    items(topic.files, key = { it.id }, contentType = { "topic-file-row" }) { file ->
      val hidden = blur.hides(file)
      val shape = RoundedCornerShape(12.dp)
      val clickLabel = stringResource(if (hidden) R.string.action_show_picture else R.string.action_open)
      val folder = file.relativePath.trimEnd('/').ifEmpty { storageLabel }
      val subtitle = if (hidden) {
        stringResource(if (blur.checking(file)) R.string.preview_checking_words else R.string.preview_hidden_words)
      } else {
        "$folder · ${formatBytes(file.sizeBytes)}"
      }
      Row(
        Modifier
          .fillMaxWidth()
          .clip(shape)
          .background(t.paper2)
          .border(1.dp, t.line, shape)
          .clickable(onClickLabel = clickLabel) {
            if (hidden) {
              blur.reveal(file)
            } else {
              onOpenFile(file)
            }
          }
          .padding(Sun.S12)
          .testTag("topic-detail-row-${file.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sun.S12),
      ) {
        FileThumbnail(
          file = file,
          modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)),
          iconSize = 22.dp,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = file.name,
            style = SunType.Body,
            color = t.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = subtitle,
            style = SunType.Caption,
            color = t.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}
