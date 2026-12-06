package com.craneai.findr.ui.settings

import android.app.StatusBarManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.craneai.findr.R
import com.craneai.findr.quick.QuickPrefs
import com.craneai.findr.quick.QuickSearchWidget
import com.craneai.findr.quick.QuickSettingsTile
import com.craneai.findr.quick.TileOffer
import com.craneai.findr.quick.TileOfferState
import com.craneai.findr.ui.common.BrandMark
import com.craneai.findr.ui.common.appString
import com.craneai.findr.ui.theme.LocalSunlight
import com.craneai.findr.ui.theme.Sun
import com.craneai.findr.ui.theme.SunButton
import com.craneai.findr.ui.theme.SunOutlinedButton
import com.craneai.findr.ui.theme.SunType

/**
 * 1-tap Home-Screen Widget & Quick Settings Tile discovery card inside Settings.
 * Uses Android's native `AppWidgetManager.requestPinAppWidget()` when supported by the active launcher,
 * and gracefully shows a plain 1-line manual tip if a launcher disables programmatic pinning.
 */
@Composable
internal fun QuickWidgetDiscoveryCard(
  modifier: Modifier = Modifier,
  pinSupportedOverride: Boolean? = null,
  onRequestPinOverride: (() -> Boolean)? = null,
) {
  val context = LocalContext.current
  val t = LocalSunlight.current
  val pinSupported = remember(context, pinSupportedOverride) {
    pinSupportedOverride ?: isPinWidgetSupported(context)
  }
  var pinRequested by remember { mutableStateOf(false) }
  var tileAdded by remember { mutableStateOf(false) }
  val cardShape = RoundedCornerShape(18.dp)

  Column(
    modifier
      .fillMaxWidth()
      .clip(cardShape)
      .background(t.paper2)
      .border(1.dp, t.line2.copy(alpha = 0.45f), cardShape)
      .padding(14.dp)
      .testTag("settings-quick-widget-card"),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Text(
      text = stringResource(R.string.quick_settings_card_title),
      style = SunType.BodyLarge.copy(fontWeight = FontWeight.Bold),
      color = t.ink,
    )
    Text(
      text = stringResource(R.string.quick_settings_card_body),
      style = SunType.Body,
      color = t.ink2,
    )

    // Live Sunlight/Obsidian mini preview of the 4x1 Home-Screen Widget bar (zero network, zero battery).
    WidgetMiniPreview()

    if (pinSupported) {
      SunButton(
        onClick = {
          val ok = onRequestPinOverride?.invoke() ?: requestPinWidget(context)
          pinRequested = ok
          if (ok) {
            Toast.makeText(context, R.string.quick_settings_widget_requested, Toast.LENGTH_SHORT).show()
          }
        },
        modifier = Modifier.fillMaxWidth().testTag("settings-pin-widget-btn"),
      ) {
        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.quick_settings_add_widget), style = SunType.Label)
      }
      if (pinRequested) {
        Text(
          text = stringResource(R.string.quick_settings_widget_requested),
          style = SunType.Caption,
          color = t.ink2,
        )
      }
    } else {
      Text(
        text = appString(R.string.quick_settings_pin_manual_hint),
        style = SunType.Caption,
        color = t.ink2,
        modifier = Modifier.testTag("settings-pin-manual-hint"),
      )
    }

    if (Build.VERSION.SDK_INT >= TileOffer.MIN_SDK) {
      SunOutlinedButton(
        onClick = {
          requestQuickSettingsTile(context) { added ->
            if (added) {
              tileAdded = true
              Toast.makeText(context, R.string.quick_settings_tile_added, Toast.LENGTH_SHORT).show()
            }
          }
        },
        modifier = Modifier.fillMaxWidth().testTag("settings-add-tile-btn"),
      ) {
        Icon(Icons.Outlined.GridView, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.quick_settings_add_tile), style = SunType.Label)
      }
      if (tileAdded) {
        Text(
          text = stringResource(R.string.quick_settings_tile_added),
          style = SunType.Caption,
          color = t.ink2,
        )
      }
    }
  }
}

@Composable
private fun WidgetMiniPreview() {
  val t = LocalSunlight.current
  val pillShape = RoundedCornerShape(24.dp)
  Row(
    Modifier
      .fillMaxWidth()
      .clip(pillShape)
      .background(t.paper)
      .border(1.dp, t.line2.copy(alpha = 0.45f), pillShape)
      .padding(horizontal = 10.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    BrandMark(26.dp)
    Text(
      text = stringResource(R.string.quick_widget_hint),
      style = SunType.Caption.copy(fontSize = 13.sp),
      color = t.ink2,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.weight(1f).padding(start = 2.dp),
    )
    MiniKindCircle(Icons.Outlined.Photo)
    MiniKindCircle(Icons.Outlined.Description)
    MiniKindCircle(Icons.Outlined.Mic)
  }
}

@Composable
private fun MiniKindCircle(icon: ImageVector) {
  val t = LocalSunlight.current
  Box(
    Modifier
      .size(28.dp)
      .clip(CircleShape)
      .background(t.paper2)
      .border(1.dp, t.line2.copy(alpha = 0.4f), CircleShape),
    contentAlignment = Alignment.Center,
  ) {
    Icon(icon, contentDescription = null, tint = t.ink, modifier = Modifier.size(14.dp))
  }
}

internal fun isPinWidgetSupported(context: Context): Boolean {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
  val mgr = AppWidgetManager.getInstance(context) ?: return false
  return runCatching { mgr.isRequestPinAppWidgetSupported }.getOrDefault(false)
}

internal fun requestPinWidget(context: Context): Boolean {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
  val mgr = AppWidgetManager.getInstance(context) ?: return false
  if (!runCatching { mgr.isRequestPinAppWidgetSupported }.getOrDefault(false)) return false
  val provider = ComponentName(context, QuickSearchWidget::class.java)
  return runCatching { mgr.requestPinAppWidget(provider, null, null) }.getOrDefault(false)
}

private fun requestQuickSettingsTile(context: Context, onResult: (Boolean) -> Unit) {
  if (Build.VERSION.SDK_INT < TileOffer.MIN_SDK) return
  val bar = context.getSystemService(StatusBarManager::class.java) ?: return
  bar.requestAddTileService(
    ComponentName(context, QuickSettingsTile::class.java),
    context.getString(R.string.quick_name),
    Icon.createWithResource(context, R.drawable.ic_quick_search),
    context.mainExecutor,
  ) { result ->
    val added = result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
      result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
    QuickPrefs(context).tileOffer = if (added) TileOfferState.ADDED else TileOfferState.DECLINED
    onResult(added)
  }
}
