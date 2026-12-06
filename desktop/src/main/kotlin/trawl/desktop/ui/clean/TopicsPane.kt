package trawl.desktop.ui.clean

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import trawl.desktop.clean.SmartKeepRanker
import trawl.desktop.clean.TopicsEngine
import trawl.desktop.clean.TopicsSnapshot
import trawl.desktop.clean.VirtualTopic
import trawl.desktop.privacy.LocalPreviewBlur
import trawl.desktop.t
import trawl.desktop.tn
import trawl.desktop.ui.Icons
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunButton
import trawl.desktop.ui.SunCard
import trawl.desktop.ui.SunDivider
import trawl.desktop.ui.SunIconButton
import trawl.desktop.ui.SunOutlinedButton
import trawl.desktop.ui.SunProgress
import trawl.desktop.ui.SunTextButton
import trawl.desktop.ui.SunType
import trawl.desktop.ui.kindIcon
import trawl.desktop.ui.sunFocus

/** Shared warm observatory palette across Topics cards and the 3D Data Map constellations. */
internal val ObservatoryColors: List<Color> = listOf(
  Color(0xFFE8C56E), // Warm Gold
  Color(0xFF7AB8E8), // Glacier Blue
  Color(0xFF7EC99B), // Sage
  Color(0xFFE88B7A), // Coral
  Color(0xFFB59BE8), // Soft Lavender
  Color(0xFFC9B79C), // Warm Sand
)

internal fun observatoryColorFor(index: Int): Color =
  if (index < 0) Color(0xFFB8C2D4) else ObservatoryColors[index % ObservatoryColors.size]

private val TOPIC_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

/**
 * Virtual Smart Collections ("Topics") pane inside Clean & Organize -> ORGANIZE & SORT.
 * Strictly read-only: lets users explore cross-folder themes with zero file moves, search inside a topic,
 * Quick Look any file, and optionally hand off to Organize preview via `Gather into one folder…`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TopicsPane(
  snapshot: TopicsSnapshot?,
  loading: Boolean,
  error: String?,
  selectedTopicId: String?,
  compact: Boolean,
  onSelectTopic: (String) -> Unit,
  onRefresh: () -> Unit,
  onPreview: (IndexedFile, List<IndexedFile>) -> Unit,
  onGatherTopic: (VirtualTopic) -> Unit,
  fileOf: (IndexedFile) -> File,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val topics = snapshot?.topics.orEmpty()
  val activeTopic = remember(topics, selectedTopicId) {
    topics.firstOrNull { it.id == selectedTopicId } ?: topics.firstOrNull()
  }
  var compactDetailOpen by remember(compact) { mutableStateOf(false) }

  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
    // Top bar: title + stats + Refresh
    Row(
      Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(Sun.S12),
    ) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(t("topics_heading"), style = SunType.Heading, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val sub = if (snapshot != null) {
          val nTopics = topics.size
          val nFiles = topics.sumOf { it.fileCount }
          tn("topics_subheading_stats", nTopics, formatCount(nTopics), formatCount(nFiles))
        } else {
          t("topics_subheading_idle")
        }
        Text(sub, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
      SunOutlinedButton(onClick = onRefresh, enabled = !loading) {
        Icon(Icons.Refresh, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        if (!compact) {
          Spacer(Modifier.width(6.dp))
          Text(t("topics_refresh"), style = SunType.Label)
        }
      }
    }

    if (error != null) {
      SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(Sun.S12), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
          Icon(Icons.Warning, contentDescription = null, tint = tk.danger, modifier = Modifier.size(Sun.IconSmall))
          Text(error, style = SunType.Body, color = tk.danger, modifier = Modifier.weight(1f))
          SunTextButton(onClick = onRefresh) { Text(t("topics_refresh"), style = SunType.Label) }
        }
      }
    }

    if (loading && snapshot == null) {
      SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Sun.S20), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
          Text(t("topics_loading_title"), style = SunType.Heading, color = tk.ink)
          Text(t("topics_loading_body"), style = SunType.Body, color = tk.ink2)
          SunProgress(null, thickness = 10.dp)
        }
      }
      return
    }

    if (loading) {
      SunProgress(null, thickness = 6.dp)
    }

    if (topics.isEmpty()) {
      SunCard(color = tk.paper2, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Sun.S20), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
          Text(t("topics_empty_title"), style = SunType.Heading, color = tk.ink)
          Text(t("topics_empty_body"), style = SunType.Body, color = tk.ink2)
        }
      }
      return
    }

    if (compact) {
      if (compactDetailOpen && activeTopic != null) {
        Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sun.S8)) {
          SunTextButton(onClick = { compactDetailOpen = false }) {
            Icon(Icons.Back, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(4.dp))
            Text(t("topics_back_to_list"), style = SunType.Label)
          }
          TopicDetailPane(
            topic = activeTopic,
            onPreview = onPreview,
            onGatherTopic = onGatherTopic,
            fileOf = fileOf,
            modifier = Modifier.weight(1f).fillMaxWidth(),
          )
        }
      } else {
        TopicCardsList(
          topics = topics,
          selectedTopicId = activeTopic?.id,
          onSelect = { id ->
            onSelectTopic(id)
            compactDetailOpen = true
          },
          modifier = Modifier.weight(1f).fillMaxWidth(),
        )
      }
    } else {
      Row(
        Modifier.weight(1f).fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Sun.S16),
      ) {
        TopicCardsList(
          topics = topics,
          selectedTopicId = activeTopic?.id,
          onSelect = onSelectTopic,
          modifier = Modifier.weight(0.46f).fillMaxHeight(),
        )
        if (activeTopic != null) {
          TopicDetailPane(
            topic = activeTopic,
            onPreview = onPreview,
            onGatherTopic = onGatherTopic,
            fileOf = fileOf,
            modifier = Modifier.weight(0.54f).fillMaxHeight(),
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TopicCardsList(
  topics: List<VirtualTopic>,
  selectedTopicId: String?,
  onSelect: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val listState = rememberLazyListState()
  Box(modifier) {
    LazyColumn(
      state = listState,
      modifier = Modifier.fillMaxSize().padding(end = 10.dp),
      verticalArrangement = Arrangement.spacedBy(Sun.S8),
    ) {
      items(topics, key = { it.id }) { topic ->
        val selected = topic.id == selectedTopicId
        val shape = RoundedCornerShape(11.dp)
        val dotColor = observatoryColorFor(topic.colorIndex)
        Column(
          Modifier.fillMaxWidth()
            .sunFocus(shape)
            .clip(shape)
            .background(if (selected) tk.paper2 else tk.paper)
            .border(
              width = if (selected) 2.dp else Sun.Hairline,
              color = if (selected) tk.marker else tk.line2,
              shape = shape,
            )
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(role = Role.Tab) { onSelect(topic.id) }
            .padding(horizontal = Sun.S12, vertical = Sun.S12),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(9.dp).clip(CircleShape).background(dotColor))
            Text(
              topic.name,
              style = SunType.Label,
              color = tk.ink,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f),
            )
            Text(
              t("topics_card_counts", formatCount(topic.fileCount), formatCount(topic.folderCount)),
              style = SunType.Caption,
              color = tk.ink2,
              maxLines = 1,
            )
          }

          if (topic.kindBreakdown.isNotEmpty()) {
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              topic.kindBreakdown.take(4).forEach { (kind, count) ->
                val pillShape = RoundedCornerShape(6.dp)
                val pillTint = kindPillTint(kind)
                Row(
                  Modifier.clip(pillShape)
                    .background(pillTint.copy(alpha = 0.14f))
                    .border(Sun.Hairline, pillTint.copy(alpha = 0.30f), pillShape)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  Text(kindShortLabel(kind), style = SunType.CaptionBold, color = tk.ink, maxLines = 1)
                  Text(formatCount(count), style = SunType.Caption, color = tk.ink2, maxLines = 1)
                }
              }
            }
          }

          val cardBlur = LocalPreviewBlur.current
          val visibleFolders = if (!cardBlur.enabled) {
            topic.folderBreakdown
          } else {
            val counts = LinkedHashMap<String, Int>()
            for (f in topic.files) {
              if (cardBlur.hides(f)) continue
              val fl = TopicsEngine.compactFolderLabel(SmartKeepRanker.pathOf(f))
              counts[fl] = (counts[fl] ?: 0) + 1
            }
            counts.entries
              .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
              .map { it.key to it.value }
          }
          if (visibleFolders.isNotEmpty()) {
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              val shown = visibleFolders.take(3)
              val extra = visibleFolders.size - shown.size
              shown.forEach { (folderLabel, _) ->
                val chipShape = RoundedCornerShape(6.dp)
                Row(
                  Modifier.clip(chipShape)
                    .background(tk.paper2)
                    .border(Sun.Hairline, tk.line2, chipShape)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  Icon(Icons.Folder, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(11.dp))
                  Text(folderLabel, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
              }
              if (extra > 0) {
                Text("+$extra", style = SunType.Caption, color = tk.ink2, modifier = Modifier.align(Alignment.CenterVertically))
              }
            }
          }
        }
      }
    }
    VerticalScrollbar(
      adapter = rememberScrollbarAdapter(listState),
      modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
      style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.45f), hoverColor = tk.ink2),
    )
  }
}

@Composable
private fun TopicDetailPane(
  topic: VirtualTopic,
  onPreview: (IndexedFile, List<IndexedFile>) -> Unit,
  onGatherTopic: (VirtualTopic) -> Unit,
  fileOf: (IndexedFile) -> File,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val shape = RoundedCornerShape(12.dp)
  var filterQuery by remember(topic.id) { mutableStateOf("") }
  var searchFocused by remember(topic.id) { mutableStateOf(false) }
  var selectedFileId by remember(topic.id) { mutableStateOf(topic.files.firstOrNull()?.id) }

  val visibleFiles = remember(topic.files, filterQuery, blur) {
    val q = filterQuery.trim().lowercase(Locale.ROOT)
    if (q.isEmpty()) topic.files
    else topic.files.filter { f ->
      if (blur.hides(f)) {
        t("hidden_tile").lowercase(Locale.ROOT).contains(q)
      } else {
        f.name.lowercase(Locale.ROOT).contains(q) ||
          TopicsEngine.compactFolderLabel(SmartKeepRanker.pathOf(f)).lowercase(Locale.ROOT).contains(q)
      }
    }
  }
  val selectedFile = remember(visibleFiles, selectedFileId) {
    visibleFiles.firstOrNull { it.id == selectedFileId } ?: visibleFiles.firstOrNull()
  }
  val listState = rememberLazyListState()

  Column(
    modifier.clip(shape).background(tk.paper2).border(Sun.Hairline, tk.line2, shape)
      .onPreviewKeyEvent { e ->
        if (e.type == KeyEventType.KeyDown && e.key == Key.Spacebar && selectedFile != null && !searchFocused && filterQuery.isEmpty()) {
          onPreview(selectedFile, visibleFiles)
          true
        } else {
          false
        }
      },
  ) {
    // Topic Header + Search inside topic
    Column(
      Modifier.fillMaxWidth().padding(Sun.S16),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(observatoryColorFor(topic.colorIndex)))
        Text(
          topic.name,
          style = SunType.Heading,
          color = tk.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        val badgeShape = RoundedCornerShape(999.dp)
        Row(
          Modifier.clip(badgeShape)
            .background(tk.good.copy(alpha = 0.14f))
            .border(Sun.Hairline, tk.good.copy(alpha = 0.35f), badgeShape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
          Box(Modifier.size(6.dp).clip(CircleShape).background(tk.good))
          Text(t("topics_virtual_badge"), style = SunType.CaptionBold, color = tk.good, maxLines = 1)
        }
      }

      Text(
        t("topics_detail_sub", formatCount(topic.fileCount), formatCount(topic.folderCount)),
        style = SunType.Caption,
        color = tk.ink2,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )

      // Search inside topic field
      val searchHint = t("topics_search_inside", topic.name)
      val fieldShape = RoundedCornerShape(10.dp)
      Row(
        Modifier.fillMaxWidth().heightIn(min = 36.dp).clip(fieldShape)
          .background(tk.paper).border(Sun.Hairline, tk.line2, fieldShape)
          .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(Icons.Search, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(15.dp))
        Box(Modifier.weight(1f)) {
          BasicTextField(
            value = filterQuery,
            onValueChange = { filterQuery = it },
            singleLine = true,
            textStyle = SunType.Body.copy(color = tk.ink),
            cursorBrush = SolidColor(tk.ink),
            modifier = Modifier.fillMaxWidth()
              .onFocusChanged { searchFocused = it.isFocused }
              .semantics { contentDescription = searchHint },
          )
          if (filterQuery.isEmpty()) {
            Text(
              searchHint,
              style = SunType.Body,
              color = tk.ink2,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
        if (filterQuery.isNotEmpty()) {
          SunIconButton(Icons.Close, t("search_clear"), onClick = { filterQuery = "" })
        }
      }
    }

    SunDivider()

    // Scrollable file list
    Box(Modifier.weight(1f).fillMaxWidth()) {
      if (visibleFiles.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(Sun.S20), contentAlignment = Alignment.Center) {
          Text(t("topics_search_empty"), style = SunType.Body, color = tk.ink2)
        }
      } else {
        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxSize().padding(horizontal = Sun.S12, vertical = Sun.S8).padding(end = 10.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          items(visibleFiles, key = { it.id }) { file ->
            val isSelected = file.id == selectedFile?.id
            val hidden = blur.hides(file)
            val rowShape = RoundedCornerShape(9.dp)
            val folderLabel = remember(file.uri) { TopicsEngine.compactFolderLabel(SmartKeepRanker.pathOf(file)) }
            val dateLabel = remember(file.dateMillis, file.modifiedMillis) {
              val ts = if (file.dateMillis > 0L) file.dateMillis else file.modifiedMillis
              if (ts > 0L) TOPIC_DATE_FMT.format(Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault())) else ""
            }
            Row(
              Modifier.fillMaxWidth()
                .clip(rowShape)
                .background(if (isSelected) tk.paper else Color.Transparent)
                .border(
                  width = if (isSelected) Sun.Hairline else 0.dp,
                  color = if (isSelected) tk.line2 else Color.Transparent,
                  shape = rowShape,
                )
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable {
                  selectedFileId = file.id
                  onPreview(file, visibleFiles)
                }
                .padding(horizontal = 10.dp, vertical = 7.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              TopicFileThumb(file, fileOf)
              Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                  if (hidden) t("hidden_tile") else file.name,
                  style = SunType.Label,
                  color = tk.ink,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                val meta = buildList {
                  if (!hidden) add(folderLabel)
                  if (file.sizeBytes > 0L) add(formatBytes(file.sizeBytes))
                  if (dateLabel.isNotEmpty()) add(dateLabel)
                }.joinToString(" · ")
                Text(meta, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
              }
              SunIconButton(Icons.Visibility, t("clean_preview"), onClick = {
                selectedFileId = file.id
                onPreview(file, visibleFiles)
              })
            }
          }
        }
        VerticalScrollbar(
          adapter = rememberScrollbarAdapter(listState),
          modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
          style = defaultScrollbarStyle().copy(unhoverColor = tk.line2.copy(alpha = 0.45f), hoverColor = tk.ink2),
        )
      }
    }

    SunDivider()

    // Pinned bottom action footer
    Column(
      Modifier.fillMaxWidth().background(tk.paper).padding(Sun.S12),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Sun.S8),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        SunButton(
          onClick = { onGatherTopic(topic) },
          enabled = topic.files.isNotEmpty(),
          modifier = Modifier.weight(1f),
        ) {
          Icon(Icons.Folder, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(t("topics_gather_action"), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        SunOutlinedButton(
          onClick = { selectedFile?.let { onPreview(it, visibleFiles) } },
          enabled = selectedFile != null,
        ) {
          Icon(Icons.Visibility, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(t("clean_preview"), style = SunType.Label, maxLines = 1)
        }
      }
      Text(
        t("topics_gather_trust_note"),
        style = SunType.Caption,
        color = tk.ink2,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun TopicFileThumb(file: IndexedFile, fileOf: (IndexedFile) -> File) {
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val thumbShape = RoundedCornerShape(8.dp)
  val tint = kindPillTint(file.kind)
  Box(
    Modifier.size(34.dp).clip(thumbShape)
      .background(tint.copy(alpha = 0.16f))
      .border(Sun.Hairline, tint.copy(alpha = 0.28f), thumbShape),
    contentAlignment = Alignment.Center,
  ) {
    if (file.kind == FileKind.IMAGE || file.kind == FileKind.SCREENSHOT) {
      CleanFileThumb(
        file = file,
        diskFile = fileOf(file),
        hidden = blur.hides(file),
        side = 96,
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      Icon(kindIcon(file.kind), contentDescription = null, tint = tk.ink, modifier = Modifier.size(16.dp))
    }
  }
}

private fun kindPillTint(kind: FileKind): Color = when (kind) {
  FileKind.PDF -> Color(0xFFE88B7A)
  FileKind.DOCUMENT -> Color(0xFF7AB8E8)
  FileKind.IMAGE -> Color(0xFF7EC99B)
  FileKind.SCREENSHOT -> Color(0xFFB59BE8)
  FileKind.VIDEO -> Color(0xFFE8C56E)
  FileKind.AUDIO -> Color(0xFFC9B79C)
  FileKind.OTHER -> Color(0xFF94A3B8)
}

internal fun kindShortLabel(kind: FileKind): String = when (kind) {
  FileKind.PDF -> t("topics_kind_pdf")
  FileKind.DOCUMENT -> t("topics_kind_docs")
  FileKind.IMAGE -> t("topics_kind_photos")
  FileKind.SCREENSHOT -> t("topics_kind_shots")
  FileKind.VIDEO -> t("topics_kind_video")
  FileKind.AUDIO -> t("topics_kind_audio")
  FileKind.OTHER -> t("topics_kind_other")
}
