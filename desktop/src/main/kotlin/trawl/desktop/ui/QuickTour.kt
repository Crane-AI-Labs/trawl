package trawl.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.craneai.findr.ui.theme.LocalSunlight
import trawl.desktop.t

internal const val QUICK_TOUR_CARD_COUNT = 4

/**
 * 4-card Sunlight walkthrough shown once after fresh first-run (`settings.tourDismissed == false`)
 * and re-openable anytime from Settings -> About -> Show quick tour.
 *
 * Existing upgraded users (`tourDismissed == null && onboarded == true`) never see this dialog automatically.
 */
@Composable
fun QuickTourDialog(
  initialStep: Int = 0,
  initialDontShowAgain: Boolean = true,
  onDismiss: (dontShowAgain: Boolean) -> Unit,
  onChangeShortcut: ((dontShowAgain: Boolean) -> Unit)? = null,
) {
  var step by remember(initialStep) { mutableIntStateOf(initialStep.coerceIn(0, QUICK_TOUR_CARD_COUNT - 1)) }
  var dontShowAgain by remember(initialDontShowAgain) { mutableStateOf(initialDontShowAgain) }
  Dialog(
    onDismissRequest = { onDismiss(dontShowAgain) },
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    QuickTourCard(
      step = step,
      dontShowAgain = dontShowAgain,
      onStepChange = { step = it.coerceIn(0, QUICK_TOUR_CARD_COUNT - 1) },
      onToggleDontShowAgain = { dontShowAgain = !dontShowAgain },
      onDismiss = { onDismiss(dontShowAgain) },
      onChangeShortcut = onChangeShortcut?.let { cb -> { cb(dontShowAgain) } },
    )
  }
}

/**
 * The modal card surface for [QuickTourDialog]. Kept standalone so tests and screenshot harnesses
 * can render any card directly as well as inside the dialog overlay.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuickTourCard(
  step: Int,
  dontShowAgain: Boolean,
  onStepChange: (Int) -> Unit,
  onToggleDontShowAgain: () -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
  onChangeShortcut: (() -> Unit)? = null,
) {
  val tk = LocalSunlight.current
  val scheme = MaterialTheme.colorScheme
  val clamped = step.coerceIn(0, QUICK_TOUR_CARD_COUNT - 1)
  val title = t("tour_overline")

  Surface(
    modifier = modifier
      .padding(Sun.S16)
      .widthIn(max = 580.dp)
      .fillMaxWidth()
      .testTag("quick_tour_dialog")
      .semantics { paneTitle = title }
      .onPreviewKeyEvent { e ->
        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (e.key) {
          Key.Escape -> { onDismiss(); true }
          Key.DirectionRight -> if (clamped < QUICK_TOUR_CARD_COUNT - 1) { onStepChange(clamped + 1); true } else false
          Key.DirectionLeft -> if (clamped > 0) { onStepChange(clamped - 1); true } else false
          else -> false
        }
      },
    shape = MaterialTheme.shapes.medium,
    color = scheme.background,
    contentColor = scheme.onBackground,
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
    border = BorderStroke(Sun.Border, scheme.outline),
  ) {
    Column(Modifier.fillMaxWidth()) {
      // Header: pill + step counter + close button
      Row(
        Modifier.fillMaxWidth().padding(start = Sun.S24, end = Sun.S12, top = Sun.S16, bottom = Sun.S8),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Badge(title, marker = true)
        Spacer(Modifier.width(Sun.S12))
        Text(
          t("tour_step", clamped + 1, QUICK_TOUR_CARD_COUNT),
          style = SunType.CaptionBold,
          color = tk.ink2,
          modifier = Modifier.testTag("quick_tour_step"),
        )
        Spacer(Modifier.weight(1f))
        SunIconButton(Icons.Close, t("tour_close"), onDismiss)
      }

      // 4-segment progress indicator (clickable to jump between cards, survives greyscale via border + fill)
      Row(
        Modifier.fillMaxWidth().padding(horizontal = Sun.S24),
        horizontalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        for (i in 0 until QUICK_TOUR_CARD_COUNT) {
          val active = i <= clamped
          val shape = CircleShape
          Box(
            Modifier
              .weight(1f)
              .height(6.dp)
              .clip(shape)
              .background(if (active) tk.marker else tk.paper2)
              .border(Sun.Hairline, if (active) tk.onMarker else tk.line2, shape)
              .pointerHoverIcon(PointerIcon.Hand)
              .clickable(role = Role.Button, onClick = { onStepChange(i) })
              .semantics { contentDescription = t("tour_step", i + 1, QUICK_TOUR_CARD_COUNT) },
          )
        }
      }

      Spacer(Modifier.height(Sun.S12))

      // Scrollable card body so compact 720x560 windows and 1.5x text scale never clip or truncate
      Column(
        Modifier
          .weight(1f, fill = false)
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = Sun.S24, vertical = Sun.S4),
        verticalArrangement = Arrangement.spacedBy(Sun.S12),
      ) {
        when (clamped) {
          0 -> TourCardQuickPanel(onChangeShortcut = onChangeShortcut)
          1 -> TourCardSmartFilters()
          2 -> TourCardPrivateOffline()
          else -> TourCardAiAgentAccess()
        }
      }

      Spacer(Modifier.height(Sun.S12))
      SunDivider()

      // Footer: Don't show again checkbox + Skip / Back / Next or Done
      Column(
        Modifier.fillMaxWidth().padding(horizontal = Sun.S24, vertical = Sun.S12),
        verticalArrangement = Arrangement.spacedBy(Sun.S8),
      ) {
        CheckRow(
          label = t("tour_dont_show_again"),
          detail = null,
          checked = dontShowAgain,
          enabled = true,
          onToggle = onToggleDontShowAgain,
          modifier = Modifier.testTag("quick_tour_dont_show_again"),
        )
        FlowRow(
          Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalArrangement = Arrangement.spacedBy(Sun.S8),
        ) {
          SunTextButton(
            onClick = onDismiss,
            modifier = Modifier.testTag("quick_tour_skip"),
          ) {
            Text(t("tour_skip"), style = SunType.Label)
          }
          Row(horizontalArrangement = Arrangement.spacedBy(Sun.S8), verticalAlignment = Alignment.CenterVertically) {
            if (clamped > 0) {
              SunOutlinedButton(
                onClick = { onStepChange(clamped - 1) },
                modifier = Modifier.testTag("quick_tour_back"),
              ) {
                Text(t("action_back"), style = SunType.Label)
              }
            }
            if (clamped < QUICK_TOUR_CARD_COUNT - 1) {
              SunButton(
                onClick = { onStepChange(clamped + 1) },
                modifier = Modifier.testTag("quick_tour_next"),
              ) {
                Text(t("tour_next"), style = SunType.Label)
              }
            } else {
              SunButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("quick_tour_done"),
              ) {
                Text(t("action_done"), style = SunType.Label)
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun TourHeader(icon: ImageVector, title: String, body: String) {
  val tk = LocalSunlight.current
  Row(horizontalArrangement = Arrangement.spacedBy(Sun.S16), verticalAlignment = Alignment.Top) {
    Box(
      Modifier
        .size(44.dp)
        .clip(RoundedCornerShape(10.dp))
        .background(tk.marker)
        .border(Sun.Border, tk.onMarker, RoundedCornerShape(10.dp)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(icon, contentDescription = null, tint = tk.onMarker, modifier = Modifier.size(22.dp))
    }
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
      Text(title, style = SunType.Title, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.a11yHeading())
      Text(body, style = SunType.Body, color = tk.ink2)
    }
  }
}

@Composable
private fun TourDetailRow(icon: ImageVector, title: String, body: String, trailing: (@Composable () -> Unit)? = null) {
  val tk = LocalSunlight.current
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S12), verticalAlignment = Alignment.Top) {
    Icon(icon, contentDescription = null, tint = tk.ink, modifier = Modifier.padding(top = 2.dp).size(Sun.Icon))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(title, style = SunType.Label, color = tk.ink)
      Text(body, style = SunType.Caption, color = tk.ink2)
    }
    if (trailing != null) trailing()
  }
}

/** Card 1: Find anything from anywhere (live active shortcut keycaps + Change shortcut link + open apps). */
@Composable
private fun TourCardQuickPanel(onChangeShortcut: (() -> Unit)? = null) {
  val shell = trawl.desktop.ui.quick.LocalShell.current
  val status = shell?.hotkey?.status?.collectAsState()?.value
  val activeKeys = remember(shell, status) {
    val os = shell?.os ?: trawl.desktop.Platform.os
    val live = (status as? trawl.desktop.shell.HotkeyStatus.Active)?.hotkey
      ?: shell?.hotkey?.active
      ?: trawl.desktop.shell.Hotkey.default(os)
    live.parts(os)
  }
  TourHeader(Icons.Bolt, t("tour_card1_title"), t("tour_card1_body"))
  SunCard(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      Column(verticalArrangement = Arrangement.spacedBy(Sun.S4)) {
        TourDetailRow(
          icon = Icons.Search,
          title = t("tour_card1_shortcut_label"),
          body = t("tour_card1_shortcut_sub"),
          trailing = { ReadableKeyCombo(activeKeys) },
        )
        if (onChangeShortcut != null) {
          Row(Modifier.fillMaxWidth().padding(start = Sun.Icon + Sun.S12 - 10.dp)) {
            SunTextButton(
              onClick = onChangeShortcut,
              modifier = Modifier.testTag("quick_tour_change_shortcut"),
            ) {
              Text(t("tour_card1_change_shortcut"), style = SunType.CaptionBold)
            }
          }
        }
      }
      SunDivider()
      TourDetailRow(
        icon = Icons.Apps,
        title = t("tour_card1_apps_label"),
        body = t("tour_card1_apps_sub"),
        trailing = { Badge(t("badge_app"), marker = true) },
      )
    }
  }
}

@Composable
private fun ReadableKeyCombo(keys: List<String>) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(6.dp)
  Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
    keys.forEach { key ->
      Text(
        key,
        style = SunType.CaptionBold,
        color = tk.ink,
        maxLines = 1,
        modifier = Modifier
          .clip(shape)
          .background(tk.paper)
          .border(Sun.Hairline, tk.line2, shape)
          .padding(horizontal = 6.dp, vertical = 3.dp),
      )
    }
  }
}

/** Card 2: Search the way you think (human examples first + gentle power-tip). */
@Composable
private fun TourCardSmartFilters() {
  val tk = LocalSunlight.current
  TourHeader(Icons.Sparkles, t("tour_card2_title"), t("tour_card2_body"))
  SunCard(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      ExampleQueryRow(t("tour_card2_ex1_query"), t("tour_card2_photo_desc"))
      SunDivider()
      ExampleQueryRow(t("tour_card2_ex2_query"), t("tour_card2_doc_desc"))
      SunDivider()
      ExampleQueryRow(t("tour_card2_ex3_query"), t("tour_card2_app_desc"))
      SunDivider()
      Text(t("tour_card2_tip"), style = SunType.Caption, color = tk.ink2)
    }
  }
}

@Composable
private fun ExampleQueryRow(query: String, description: String) {
  val tk = LocalSunlight.current
  val shape = RoundedCornerShape(100.dp)
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sun.S12), verticalAlignment = Alignment.CenterVertically) {
    Row(
      modifier = Modifier
        .clip(shape)
        .background(tk.paper)
        .border(Sun.Hairline, tk.line2, shape)
        .padding(horizontal = 10.dp, vertical = 4.dp),
      horizontalArrangement = Arrangement.spacedBy(5.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(Icons.Search, contentDescription = null, tint = tk.ink2, modifier = Modifier.size(12.dp))
      Text(query, style = SunType.CaptionBold, color = tk.ink, maxLines = 1)
    }
    Text(description, style = SunType.Body, color = tk.ink2, modifier = Modifier.weight(1f))
  }
}

/** Card 3: 100% Private & Offline (Private folders, App Lock, zero internet). */
@Composable
private fun TourCardPrivateOffline() {
  TourHeader(Icons.Shield, t("tour_card3_title"), t("tour_card3_body"))
  SunCard(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      TourDetailRow(Icons.Folder, t("tour_card3_private_title"), t("tour_card3_private_body"))
      SunDivider()
      TourDetailRow(Icons.Lock, t("tour_card3_lock_title"), t("tour_card3_lock_body"))
      SunDivider()
      TourDetailRow(Icons.Check, t("tour_card3_offline_title"), t("tour_card3_offline_body"))
    }
  }
}

/** Card 4: Optional AI Agent Access (Local MCP + trawl CLI + granular file/folder permissions — OFF by default). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TourCardAiAgentAccess() {
  val tk = LocalSunlight.current
  TourHeader(Icons.Terminal, t("tour_card4_title"), t("tour_card4_body"))
  SunCard(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(Sun.S16), verticalArrangement = Arrangement.spacedBy(Sun.S12)) {
      FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Sun.S8),
        verticalArrangement = Arrangement.spacedBy(Sun.S6),
      ) {
        Badge(t("tour_card4_badge"), marker = true)
        Text(t("tour_card4_badge_note"), style = SunType.Caption, color = tk.ink2)
      }
      SunDivider()
      TourDetailRow(Icons.Plug, t("tour_card4_mcp_title"), t("tour_card4_mcp_body"))
      SunDivider()
      TourDetailRow(Icons.Terminal, t("tour_card4_cli_title"), t("tour_card4_cli_body"))
      SunDivider()
      TourDetailRow(Icons.Shield, t("tour_card4_perms_title"), t("tour_card4_perms_body"))
    }
  }
}
