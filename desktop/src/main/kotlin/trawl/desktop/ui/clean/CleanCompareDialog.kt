package trawl.desktop.ui.clean

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.ui.common.formatBytes
import com.craneai.findr.ui.common.formatCount
import com.craneai.findr.ui.theme.LocalSunlight
import java.io.File
import trawl.desktop.clean.CleanGroupItem
import trawl.desktop.clean.DuplicateGroup
import trawl.desktop.clean.KeepReason
import trawl.desktop.privacy.LocalPreviewBlur
import trawl.desktop.t
import trawl.desktop.ui.Icons
import trawl.desktop.ui.PreviewFacts
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunButton
import trawl.desktop.ui.SunDivider
import trawl.desktop.ui.SunIconButton
import trawl.desktop.ui.SunOutlinedButton
import trawl.desktop.ui.SunType
import trawl.desktop.ui.a11yHeading

/**
 * Side-by-side visual comparison overlay for Exact Duplicates and Similar Photos & Bursts.
 * Shows the current KEEP copy on the left and a TRASH / alternate copy on the right (with a pager
 * for groups of 3+ copies), letting users verify media visually, launch full QuickLook, swap Keep,
 * or keep both before moving anything to Trash.
 */
@Composable
internal fun CleanCompareOverlay(
  group: DuplicateGroup,
  trashedIds: Set<Long>,
  fileOf: (IndexedFile) -> File,
  onSwapKeeper: (newKeeperId: Long, previousKeeperId: Long) -> Unit,
  onKeepBoth: (leftId: Long, rightId: Long) -> Unit,
  onOpenQuickLook: (IndexedFile) -> Unit,
  onShowInFolder: (IndexedFile) -> Unit,
  onDismiss: () -> Unit,
) {
  if (group.items.size < 2) {
    onDismiss()
    return
  }
  val tk = LocalSunlight.current
  val blur = LocalPreviewBlur.current
  val initialLeftId = remember(group.id) {
    group.items.firstOrNull { it.file.id !in trashedIds }?.file?.id ?: group.items.first().file.id
  }
  var leftId by remember(group.id) { mutableStateOf(initialLeftId) }
  val leftItem = group.items.firstOrNull { it.file.id == leftId } ?: group.items.first()
  val altItems = remember(group.items, leftItem.file.id) {
    group.items.filter { it.file.id != leftItem.file.id }
  }
  if (altItems.isEmpty()) {
    onDismiss()
    return
  }
  var altIndex by remember(group.id) { mutableIntStateOf(0) }
  val safeAltIndex = altIndex.coerceIn(0, altItems.lastIndex)
  val rightItem = altItems[safeAltIndex]
  val leftInTrash = leftItem.file.id in trashedIds
  val rightInTrash = rightItem.file.id in trashedIds
  val shape = RoundedCornerShape(14.dp)

  BoxWithConstraints(
    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f))
      .pointerInput(Unit) { detectTapGestures { onDismiss() } },
    contentAlignment = Alignment.Center,
  ) {
    val compactH = maxHeight < 640.dp
    val cardW = (maxWidth - 48.dp).coerceIn(560.dp, 980.dp)
    val cardMaxH = (maxHeight - 40.dp).coerceAtLeast(360.dp)
    val previewHeight = if (compactH) 144.dp else 220.dp

    Column(
      Modifier.width(cardW).heightIn(max = cardMaxH).clip(shape).background(tk.paper)
        .border(Sun.Border, tk.line, shape)
        .pointerInput(Unit) { detectTapGestures { } }
        .semantics { paneTitle = t("clean_compare_title") }
        .padding(Sun.S16),
      verticalArrangement = Arrangement.spacedBy(Sun.S12),
    ) {
      // Header + optional 3+ copy pager + Close
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S12)) {
        Icon(Icons.Compare, contentDescription = null, tint = tk.ink, modifier = Modifier.size(Sun.Icon))
        Column(Modifier.weight(1f)) {
          Text(t("clean_compare_title"), style = SunType.Heading, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.a11yHeading())
          Text(group.matchLabel, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (altItems.size > 1) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S4)) {
            SunIconButton(
              icon = Icons.ChevronLeft,
              label = t("clean_compare_prev"),
              onClick = { altIndex = if (safeAltIndex > 0) safeAltIndex - 1 else altItems.lastIndex },
            )
            Text(
              t("clean_copy_n_of_m", formatCount(safeAltIndex + 2), formatCount(group.items.size)),
              style = SunType.CaptionBold,
              color = tk.ink,
              maxLines = 1,
            )
            SunIconButton(
              icon = Icons.ChevronRight,
              label = t("clean_compare_next"),
              onClick = { altIndex = (safeAltIndex + 1) % altItems.size },
            )
          }
        }
        SunIconButton(Icons.Close, t("action_close"), onDismiss)
      }

      SunDivider()

      // Side-by-side comparison cards
      Row(
        Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Sun.S12),
      ) {
        CompareSideCard(
          item = leftItem,
          inTrash = leftInTrash,
          hidden = blur.hides(leftItem.file),
          diskFile = fileOf(leftItem.file),
          previewHeight = previewHeight,
          onOpenQuickLook = { onOpenQuickLook(leftItem.file) },
          onShowInFolder = { onShowInFolder(leftItem.file) },
          modifier = Modifier.weight(1f),
        )
        CompareSideCard(
          item = rightItem,
          inTrash = rightInTrash,
          hidden = blur.hides(rightItem.file),
          diskFile = fileOf(rightItem.file),
          previewHeight = previewHeight,
          onOpenQuickLook = { onOpenQuickLook(rightItem.file) },
          onShowInFolder = { onShowInFolder(rightItem.file) },
          modifier = Modifier.weight(1f),
        )
      }

      SunDivider()

      // Action bar: Swap Keep, Keep both, Done (Esc)
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        SunOutlinedButton(
          onClick = {
            val prevLeft = leftItem.file.id
            val nextLeft = rightItem.file.id
            onSwapKeeper(nextLeft, prevLeft)
            leftId = nextLeft
            altIndex = 0
          },
          enabled = leftItem.keepReason != KeepReason.PROJECT_ASSET,
        ) {
          Icon(Icons.SwapHoriz, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(t("clean_swap_keep"), style = SunType.Label)
        }
        SunOutlinedButton(
          onClick = { onKeepBoth(leftItem.file.id, rightItem.file.id) },
          enabled = leftInTrash || rightInTrash,
        ) {
          Icon(Icons.Check, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(t("clean_keep_both"), style = SunType.Label)
        }
        Spacer(Modifier.weight(1f))
        SunButton(onClick = onDismiss) {
          Text(t("clean_compare_done"), style = SunType.Label)
        }
      }
    }
  }
}

@Composable
private fun CompareSideCard(
  item: CleanGroupItem,
  inTrash: Boolean,
  hidden: Boolean,
  diskFile: File,
  previewHeight: Dp,
  onOpenQuickLook: () -> Unit,
  onShowInFolder: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val tk = LocalSunlight.current
  val f = item.file
  val cardShape = RoundedCornerShape(10.dp)
  val accent = if (inTrash) tk.danger else tk.good
  val keepLabel = if (item.keepReason != null) "${t("clean_keep")} · ${keepReasonLabel(item.keepReason)}" else t("clean_keep")
  val pillText = if (inTrash) t("clean_badge_trash") else keepLabel
  val ts = if (f.dateMillis > 0L) f.dateMillis else f.modifiedMillis
  val dateText = remember(ts) { if (ts > 0L) PreviewFacts.date(ts) else "—" }
  val folder = remember(f.id, hidden) {
    if (hidden) t("hidden_label") else compactDisplayPath(diskFile.parent.orEmpty(), keepSegments = 2)
  }
  val resText = remember(f.width, f.height) {
    val w = f.width
    val h = f.height
    if (w != null && h != null && w > 0 && h > 0) "${w}×${h}" else null
  }

  Column(
    modifier.clip(cardShape).background(tk.paper2).border(Sun.Border, accent.copy(alpha = 0.7f), cardShape).padding(Sun.S12),
    verticalArrangement = Arrangement.spacedBy(Sun.S8),
  ) {
    // Status pill + optional resolution badge
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Box(
        Modifier.clip(CircleShape).background(accent.copy(alpha = 0.14f)).border(Sun.Hairline, accent, CircleShape)
          .padding(horizontal = 10.dp, vertical = 3.dp),
      ) {
        Text(pillText, style = SunType.CaptionBold, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
      Spacer(Modifier.weight(1f))
      if (resText != null) {
        Box(
          Modifier.clip(CircleShape).background(tk.paper).border(Sun.Hairline, tk.line2, CircleShape)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        ) {
          Text(resText, style = SunType.CaptionBold, color = tk.ink, maxLines = 1)
        }
      }
    }

    // Large crisp preview frame (side = 520, Fit so nothing is cropped, PreviewBlur-aware)
    Box(
      Modifier.fillMaxWidth().height(previewHeight).clip(RoundedCornerShape(8.dp))
        .background(tk.paper).border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp))
        .pointerHoverIcon(PointerIcon.Hand)
        .clickable(role = Role.Button, onClick = onOpenQuickLook)
        .semantics { contentDescription = t("clean_compare_quicklook") },
      contentAlignment = Alignment.Center,
    ) {
      CleanFileThumb(
        file = f,
        diskFile = diskFile,
        hidden = hidden,
        side = 520,
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize().padding(Sun.S4),
      )
    }

    // File name
    Text(
      if (hidden) t("hidden_tile") else f.name,
      style = SunType.Label,
      color = tk.ink,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )

    // Metadata facts
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      if (resText != null) CompareFactLine(t("clean_fact_resolution"), resText)
      CompareFactLine(t("clean_fact_size"), formatBytes(f.sizeBytes))
      CompareFactLine(t("clean_fact_date"), dateText)
      CompareFactLine(t("clean_fact_folder"), folder)
    }

    // Per-side quick actions: Open in QuickLook + Show in folder
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      SunOutlinedButton(onClick = onOpenQuickLook, modifier = Modifier.weight(1f)) {
        Icon(Icons.Visibility, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        Spacer(Modifier.width(6.dp))
        Text(t("clean_compare_quicklook"), style = SunType.CaptionBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
      SunIconButton(Icons.FolderOpen, t("action_show_folder"), onShowInFolder)
    }
  }
}

@Composable
private fun CompareFactLine(label: String, value: String) {
  val tk = LocalSunlight.current
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
    Text(label, style = SunType.Caption, color = tk.ink2, modifier = Modifier.width(72.dp), maxLines = 1)
    Text(value, style = SunType.CaptionBold, color = tk.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
  }
}
