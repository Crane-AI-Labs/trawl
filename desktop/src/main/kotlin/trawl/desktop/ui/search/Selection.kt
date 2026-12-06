package trawl.desktop.ui.search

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import kotlinx.coroutines.launch
import trawl.desktop.clean.DuplicateScanner
import trawl.desktop.clean.SmartKeepRanker
import trawl.desktop.rethrowIfCancellationOrFatal
import trawl.desktop.t
import trawl.desktop.tn
import trawl.desktop.ui.Icons
import trawl.desktop.ui.Sun
import trawl.desktop.ui.SunDivider
import trawl.desktop.ui.SunIconButton
import trawl.desktop.ui.SunOutlinedButton
import trawl.desktop.ui.SunTextButton
import trawl.desktop.ui.SunType
import trawl.desktop.ui.a11yLive
import trawl.desktop.ui.clean.CleanFileThumb
import trawl.desktop.ui.clean.TrashConfirmDialog
import trawl.desktop.ui.kindIcon

/**
 * Choosing several results (A22): Shift-click for a range, Cmd/Ctrl-click to add or take away one, Shift+arrows to extend, Cmd/Ctrl+A for all.
 * Pure, so every rule is tested without a window. [State.selected] is the cursor (the row that has the focus ring and the preview); [State.picked]
 * is the chosen set (more than one means "several"); [State.anchor] is where a range starts.
 */
object Picking {
  data class State(val selected: Long?, val picked: Set<Long> = emptySet(), val anchor: Long? = null) {
    /** More than one result is chosen. */
    val several: Boolean get() = picked.size > 1
  }

  /** The ids from [from] to [to], both included, in the list's order (either way round). Empty when either is not in the list. */
  fun range(ids: List<Long>, from: Long, to: Long): List<Long> {
    val a = ids.indexOf(from)
    val b = ids.indexOf(to)
    if (a < 0 || b < 0) return emptyList()
    return ids.subList(minOf(a, b), maxOf(a, b) + 1)
  }

  /** A click on [id]: Shift takes the range from the anchor, Cmd/Ctrl toggles that one result, a plain click chooses it alone. Shift wins over Cmd/Ctrl. */
  fun click(s: State, ids: List<Long>, id: Long, shift: Boolean, toggle: Boolean): State = when {
    shift -> {
      val from = s.anchor?.takeIf { it in ids } ?: s.selected?.takeIf { it in ids } ?: id
      State(selected = id, picked = range(ids, from, id).toCollection(LinkedHashSet()), anchor = from)
    }
    toggle -> {
      val base: Set<Long> = if (s.picked.isEmpty() && s.selected != null) linkedSetOf(s.selected) else s.picked
      val next = LinkedHashSet(base).also { if (!it.add(id)) it.remove(id) }
      State(selected = id, picked = next, anchor = id)
    }
    else -> State(selected = id, picked = emptySet(), anchor = id)
  }

  /** Shift+arrow: the cursor moved to [to]; everything from the anchor to it is chosen. */
  fun extend(s: State, ids: List<Long>, to: Long?): State {
    if (to == null) return s
    val from = s.anchor?.takeIf { it in ids } ?: s.selected?.takeIf { it in ids } ?: to
    return State(selected = to, picked = range(ids, from, to).toCollection(LinkedHashSet()), anchor = from)
  }

  /** Cmd/Ctrl+A: every result in the list. The cursor stays where it was. */
  fun all(s: State, ids: List<Long>): State =
    if (ids.isEmpty()) s else State(selected = s.selected?.takeIf { it in ids } ?: ids.first(), picked = ids.toCollection(LinkedHashSet()), anchor = ids.first())

  /** The list changed: only ids still in it stay chosen. */
  fun prune(s: State, ids: List<Long>): State {
    if (s.picked.isEmpty()) return s
    val keep = s.picked.filterTo(LinkedHashSet()) { it in ids }
    return s.copy(picked = keep, anchor = s.anchor?.takeIf { it in ids })
  }

  /** The chosen ids in the list's own order (what Copy puts on the clipboard, first to last as they read). */
  fun inOrder(ids: List<Long>, picked: Set<Long>): List<Long> = ids.filter { it in picked }
}

/** The little box on a chosen result while several are chosen: a ticked square, the same shape as every other checkbox in Trawl. */
@Composable
fun PickMark(on: Boolean, modifier: Modifier = Modifier) {
  val tk = LocalSunlight.current
  Box(
    modifier.size(22.dp).clip(RoundedCornerShape(5.dp)).background(if (on) tk.marker else tk.paper)
      .border(Sun.Border, if (on) tk.onMarker else tk.line, RoundedCornerShape(5.dp)),
    contentAlignment = Alignment.Center,
  ) { if (on) Icon(Icons.Check, contentDescription = null, tint = tk.onMarker, modifier = Modifier.size(16.dp)) }
}

/** What the bar over the list and the reworked Multi-Select Inspector do to the chosen results. */
class PickActions(
  val canShare: Boolean,
  val onCopy: () -> Unit,
  val onShow: () -> Unit,
  val onShare: () -> Unit,
  val onAll: () -> Unit,
  val onClose: () -> Unit,
  val onRemoveFromIndex: (() -> Unit)? = null,
  val onSelectSimilar: (() -> Unit)? = null,
  val onCheckDuplicates: (suspend () -> DuplicateScanner.ScanResult)? = null,
  val onOpenClean: (() -> Unit)? = null,
  val onOrganizeIntoFolders: (() -> Unit)? = null,
  val onMoveToFolder: (() -> Unit)? = null,
  val onTrash: ((permanent: Boolean) -> Unit)? = null,
  val fileOf: (IndexedFile) -> File = { File(SmartKeepRanker.pathOf(it)) },
)

/** The bar over the list while several results are chosen: how many, then Copy, Show in folders, Share (where the computer has it), Select all, and a way out. */
@Composable
fun SelectionBar(count: Int, actions: PickActions, modifier: Modifier = Modifier) {
  val tk = LocalSunlight.current
  Row(
    modifier.fillMaxWidth().background(tk.paper2).padding(horizontal = Sun.S16, vertical = Sun.S4)
      .semantics { contentDescription = t("select_bar_label") },
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S4),
  ) {
    Text(tn("select_count", count, formatCount(count)), style = SunType.Label, color = tk.ink, modifier = Modifier.weight(1f).a11yLive())
    SunIconButton(Icons.Copy, tn("action_copy_n", count, formatCount(count)), actions.onCopy)
    SunIconButton(Icons.FolderOpen, t("action_show_folders"), actions.onShow)
    if (actions.canShare) SunIconButton(Icons.Share, tn("action_share_n", count, formatCount(count)), actions.onShare)
    SunTextButton(onClick = actions.onAll) { Text(t("select_all"), style = SunType.Label) }
    SunIconButton(Icons.Close, t("select_exit"), actions.onClose)
  }
}

/**
 * Reworked right-hand Multi-Select Inspector (Board 1):
 * - Header: `N selected · X MB` + `Clear (Esc)`
 * - Compact visual thumbnail strip (up to 5 thumbnails honoring `PreviewBlur` + `+N` overflow badge) + kind breakdown + `Show/Hide list`
 * - Aligned 2x2 live actions (`Select similar…`, `Check duplicates`, `Copy files`, `Show in folders`) + full-width `Share N files`
 * - Clearly separated Removal Zone distinguishing `Hide from Trawl` (index only, files stay on disk) from `Move N files to Trash` (OS Trash, with confirmation dialog).
 * Zero unwired/placeholder buttons.
 */
@Composable
fun MultiPane(files: List<IndexedFile>, actions: PickActions, modifier: Modifier = Modifier) {
  val tk = LocalSunlight.current
  val n = files.size
  val totalBytes = remember(files) { files.sumOf { it.sizeBytes } }
  val blur = trawl.desktop.privacy.LocalPreviewBlur.current
  val scope = trawl.desktop.rememberSafeCoroutineScope("multi-pane")
  val selectionKey = remember(files) { files.map { it.id } }

  var listExpanded by remember(selectionKey) { mutableStateOf(false) }
  var checkingDups by remember(selectionKey) { mutableStateOf(false) }
  var dupResult by remember(selectionKey) { mutableStateOf<DuplicateScanner.ScanResult?>(null) }
  var dupError by remember(selectionKey) { mutableStateOf<String?>(null) }
  var confirmTrash by remember(selectionKey) { mutableStateOf(false) }

  val kindSummary = remember(files) {
    val counts = LinkedHashMap<FileKind, Int>()
    files.forEach { f -> counts[f.kind] = (counts[f.kind] ?: 0) + 1 }
    counts.entries.take(3).joinToString(" · ") { (kind, c) ->
      when (kind) {
        FileKind.IMAGE -> tn("count_photos", c, formatCount(c))
        FileKind.SCREENSHOT -> tn("count_screenshots", c, formatCount(c))
        FileKind.VIDEO -> tn("count_videos", c, formatCount(c))
        FileKind.AUDIO -> tn("count_recordings", c, formatCount(c))
        FileKind.DOCUMENT, FileKind.PDF -> tn("count_documents_pdfs", c, formatCount(c))
        FileKind.OTHER -> tn("count_files", c, formatCount(c))
      }
    }
  }

  Column(
    modifier.background(tk.paper2).verticalScroll(rememberScrollState()).padding(Sun.S16),
    verticalArrangement = Arrangement.spacedBy(Sun.S8),
  ) {
    // Header: N selected · X MB + Clear (Esc)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Row(Modifier.weight(1f), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        Text(
          tn("select_count", n, formatCount(n)),
          style = SunType.Heading,
          color = tk.ink,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.a11yLive(),
        )
        Text("· ${formatBytes(totalBytes)}", style = SunType.Label, color = tk.ink2, maxLines = 1)
      }
      SunTextButton(onClick = actions.onClose) {
        Text(t("multi_clear_esc"), style = SunType.Label)
      }
    }

    // Compact visual thumbnail strip (up to 5 + overflow badge)
    if (files.isNotEmpty()) {
      val shown = files.take(THUMBS_SHOWN)
      val extra = (n - shown.size).coerceAtLeast(0)
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S8), verticalAlignment = Alignment.CenterVertically) {
        shown.forEach { f ->
          val shape = RoundedCornerShape(8.dp)
          Box(
            Modifier.size(44.dp).clip(shape).background(tk.paper).border(Sun.Hairline, tk.line2, shape),
            contentAlignment = Alignment.Center,
          ) {
            CleanFileThumb(file = f, diskFile = actions.fileOf(f), hidden = blur.hides(f), side = 128, modifier = Modifier.fillMaxSize())
          }
        }
        if (extra > 0) {
          val shape = RoundedCornerShape(8.dp)
          Box(
            Modifier.size(44.dp).clip(shape).background(tk.paper).border(Sun.Hairline, tk.line, shape),
            contentAlignment = Alignment.Center,
          ) {
            Text("+${formatCount(extra)}", style = SunType.Label, color = tk.ink)
          }
        }
      }
    }

    // Kind summary + Show/Hide list toggle
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      Text(kindSummary, style = SunType.Caption, color = tk.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
      SunTextButton(onClick = { listExpanded = !listExpanded }) {
        Text(if (listExpanded) t("multi_hide_list") else t("multi_show_list"), style = SunType.Label)
        Spacer(Modifier.width(4.dp))
        Icon(if (listExpanded) Icons.ExpandLess else Icons.ExpandMore, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
      }
    }

    if (listExpanded) {
      Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(tk.paper)
          .border(Sun.Hairline, tk.line2, RoundedCornerShape(8.dp)).padding(Sun.S12),
        verticalArrangement = Arrangement.spacedBy(Sun.S4),
      ) {
        files.take(NAMES_SHOWN).forEach { f ->
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
            Icon(kindIcon(f.kind), contentDescription = null, tint = tk.ink2, modifier = Modifier.size(Sun.IconSmall))
            Text(
              if (blur.hides(f)) t("hidden_tile") else f.name,
              style = SunType.Body,
              color = tk.ink,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f),
            )
            Text(formatBytes(f.sizeBytes), style = SunType.Caption, color = tk.ink2)
          }
        }
        if (n > NAMES_SHOWN) {
          Text(t("select_more_names", formatCount(n - NAMES_SHOWN)), style = SunType.Caption, color = tk.ink2)
        }
      }
    }

    if (actions.onOrganizeIntoFolders != null || actions.onMoveToFolder != null) {
      SunDivider()
      Text(t("multi_organize_heading"), style = SunType.CaptionBold, color = tk.ink2)
      actions.onOrganizeIntoFolders?.let { organize ->
        Button(
          onClick = organize,
          modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp),
          shape = RoundedCornerShape(10.dp),
          colors = ButtonDefaults.buttonColors(containerColor = tk.marker, contentColor = tk.onMarker),
        ) {
          Icon(Icons.Sparkles, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(t("multi_organize_into_folders"), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
      actions.onMoveToFolder?.let { move ->
        SunOutlinedButton(onClick = move, modifier = Modifier.fillMaxWidth().heightIn(min = 38.dp)) {
          Icon(Icons.DriveFileMove, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
          Spacer(Modifier.width(6.dp))
          Text(t("multi_move_to_folder"), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
    }

    SunDivider()
    Text(t("multi_actions_heading"), style = SunType.CaptionBold, color = tk.ink2)

    // Aligned 2x2 actions grid (strictly live wired actions only)
    if (actions.onSelectSimilar != null || actions.onCheckDuplicates != null) {
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
        if (actions.onSelectSimilar != null) {
          SunOutlinedButton(onClick = actions.onSelectSimilar, modifier = Modifier.weight(1f).heightIn(min = 38.dp)) {
            Icon(Icons.Sparkles, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(6.dp))
            Text(t("action_select_similar"), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }
        if (actions.onCheckDuplicates != null) {
          SunOutlinedButton(
            onClick = {
              if (!checkingDups) {
                checkingDups = true
                dupError = null
                scope.launch {
                  try {
                    dupResult = actions.onCheckDuplicates.invoke()
                  } catch (t: Throwable) {
                    t.rethrowIfCancellationOrFatal()
                    dupError = trawl.desktop.UserErrorMapper.toUserMessage(t, "clean_error_failed")
                  } finally {
                    checkingDups = false
                  }
                }
              }
            },
            enabled = !checkingDups,
            modifier = Modifier.weight(1f).heightIn(min = 38.dp),
          ) {
            Icon(Icons.Copy, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(6.dp))
            Text(
              if (checkingDups) t("multi_checking_dups") else t("multi_check_duplicates"),
              style = SunType.Label,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }
    }

    if (dupError != null) {
      Text(dupError!!, style = SunType.Caption, color = tk.danger)
    } else if (dupResult != null) {
      val res = dupResult!!
      val groups = res.groups
      val cardShape = RoundedCornerShape(8.dp)
      Row(
        Modifier.fillMaxWidth().clip(cardShape).background(tk.paper).border(Sun.Hairline, tk.line2, cardShape)
          .padding(horizontal = Sun.S12, vertical = Sun.S8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        Icon(if (groups.isEmpty()) Icons.Check else Icons.Warning, contentDescription = null, tint = if (groups.isEmpty()) tk.good else tk.ink, modifier = Modifier.size(Sun.IconSmall))
        val msg = if (groups.isEmpty()) {
          t("multi_dups_none", formatCount(n))
        } else {
          val reclaim = groups.sumOf { it.reclaimableBytes }
          tn("multi_dups_found", groups.size, formatCount(groups.size), formatBytes(reclaim))
        }
        Text(msg, style = SunType.Caption, color = tk.ink, modifier = Modifier.weight(1f))
        if (groups.isNotEmpty() && actions.onOpenClean != null) {
          SunTextButton(onClick = actions.onOpenClean) { Text(t("action_clean"), style = SunType.Label) }
        }
      }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S8)) {
      SunOutlinedButton(onClick = actions.onCopy, modifier = Modifier.weight(1f).heightIn(min = 38.dp)) {
        Icon(Icons.Copy, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        Spacer(Modifier.width(6.dp))
        Text(t("multi_copy_files"), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
      SunOutlinedButton(onClick = actions.onShow, modifier = Modifier.weight(1f).heightIn(min = 38.dp)) {
        Icon(Icons.FolderOpen, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        Spacer(Modifier.width(6.dp))
        Text(t("action_show_folders"), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }

    if (actions.canShare) {
      SunOutlinedButton(onClick = actions.onShare, modifier = Modifier.fillMaxWidth().heightIn(min = 38.dp)) {
        Icon(Icons.Share, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
        Spacer(Modifier.width(Sun.S8))
        Text(tn("action_share_n", n, formatCount(n)), style = SunType.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }

    // Clearly separated Removal Zone: Hide from Trawl (index only) vs Move N files to Trash (OS Trash)
    if (actions.onRemoveFromIndex != null || actions.onTrash != null) {
      SunDivider()
      Text(t("multi_remove_heading"), style = SunType.CaptionBold, color = tk.ink2)

      actions.onRemoveFromIndex?.let { remove ->
        val cardShape = RoundedCornerShape(10.dp)
        Row(
          Modifier.fillMaxWidth().clip(cardShape).background(tk.paper).border(Sun.Hairline, tk.line2, cardShape)
            .padding(horizontal = Sun.S12, vertical = Sun.S8),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(Sun.S12),
        ) {
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(t("multi_hide_title"), style = SunType.Label, color = tk.ink)
            Text(t("multi_hide_subtitle"), style = SunType.Caption, color = tk.ink2)
          }
          SunOutlinedButton(onClick = remove) {
            Text(t("multi_hide_action"), style = SunType.Label)
          }
        }
      }

      actions.onTrash?.let {
        val cardShape = RoundedCornerShape(10.dp)
        Row(
          Modifier.fillMaxWidth().clip(cardShape).background(tk.danger.copy(alpha = 0.08f))
            .border(Sun.Hairline, tk.danger.copy(alpha = 0.65f), cardShape)
            .padding(horizontal = Sun.S12, vertical = Sun.S8),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(Sun.S12),
        ) {
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(tn("multi_trash_title", n, formatCount(n)), style = SunType.Label, color = tk.danger)
            Text(t("multi_trash_subtitle", formatBytes(totalBytes)), style = SunType.Caption, color = tk.ink2)
          }
          SunOutlinedButton(onClick = { confirmTrash = true }, danger = true) {
            Icon(Icons.Delete, contentDescription = null, modifier = Modifier.size(Sun.IconSmall))
            Spacer(Modifier.width(4.dp))
            Text(t("multi_trash_action"), style = SunType.Label)
          }
        }
      }
    }
  }

  if (confirmTrash && actions.onTrash != null) {
    TrashConfirmDialog(
      count = n,
      totalBytes = totalBytes,
      onConfirm = { permanent ->
        confirmTrash = false
        actions.onTrash.invoke(permanent)
      },
      onDismiss = { confirmTrash = false },
    )
  }
}

private const val THUMBS_SHOWN = 5
private const val NAMES_SHOWN = 12
