package com.craneai.findr.quick

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.widget.RemoteViews
import com.craneai.findr.R
import com.craneai.findr.core.KindFilter

/**
 * Responsive home-screen search widget (4x1 compact pill & 4x2 Concept 2B chip dock).
 * Strictly zero periodic wakeups (`updatePeriodMillis="0"`, 0% battery). Each quick-filter tap target
 * uses its own distinct [PendingIntent] requestCode + [QuickSearchActivity.EXTRA_INITIAL_FILTER] so
 * Android never collapses intents and every chip launches pre-filtered in 1 tap.
 */
class QuickSearchWidget : AppWidgetProvider() {
  override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
    for (id in appWidgetIds) {
      val options = manager.getAppWidgetOptions(id)
      manager.updateAppWidget(id, buildResponsiveViews(context, options))
    }
  }

  override fun onAppWidgetOptionsChanged(
    context: Context,
    manager: AppWidgetManager,
    appWidgetId: Int,
    newOptions: Bundle,
  ) {
    super.onAppWidgetOptionsChanged(context, manager, appWidgetId, newOptions)
    manager.updateAppWidget(appWidgetId, buildResponsiveViews(context, newOptions))
  }

  companion object {
    const val REQ_ALL = 100
    const val REQ_PHOTOS = 101
    const val REQ_DOCUMENTS = 102
    const val REQ_AUDIO = 103
    const val REQ_SCREENSHOTS = 104
    const val REQ_VIDEOS = 105

    /** Height threshold (dp) at which Android 8-11 & Go switch from the 4x1 bar to the 4x2 chip dock (layout is 104dp tall). */
    internal const val EXPANDED_MIN_HEIGHT_DP = 108

    internal fun requestCodeFor(filter: KindFilter): Int = when (filter) {
      KindFilter.ALL -> REQ_ALL
      KindFilter.PHOTOS -> REQ_PHOTOS
      KindFilter.DOCUMENTS -> REQ_DOCUMENTS
      KindFilter.AUDIO -> REQ_AUDIO
      KindFilter.SCREENSHOTS -> REQ_SCREENSHOTS
      KindFilter.VIDEOS -> REQ_VIDEOS
    }

    internal fun pendingIntentFor(context: Context, filter: KindFilter): PendingIntent =
      PendingIntent.getActivity(
        context,
        requestCodeFor(filter),
        QuickSearchActivity.intent(context, QuickSearchActivity.SOURCE_WIDGET, initialFilter = filter),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )

    internal fun buildCompactViews(context: Context): RemoteViews =
      RemoteViews(context.packageName, R.layout.widget_quick_search).apply {
        val openAll = pendingIntentFor(context, KindFilter.ALL)
        setOnClickPendingIntent(R.id.widget_root, openAll)
        setOnClickPendingIntent(R.id.widget_search_area, openAll)
        setOnClickPendingIntent(R.id.widget_btn_photos, pendingIntentFor(context, KindFilter.PHOTOS))
        setOnClickPendingIntent(R.id.widget_btn_docs, pendingIntentFor(context, KindFilter.DOCUMENTS))
        setOnClickPendingIntent(R.id.widget_btn_voice, pendingIntentFor(context, KindFilter.AUDIO))
      }

    internal fun buildExpandedViews(context: Context): RemoteViews =
      RemoteViews(context.packageName, R.layout.widget_quick_search_expanded).apply {
        val openAll = pendingIntentFor(context, KindFilter.ALL)
        setOnClickPendingIntent(R.id.widget_root, openAll)
        setOnClickPendingIntent(R.id.widget_search_area, openAll)
        setOnClickPendingIntent(R.id.widget_chip_photos, pendingIntentFor(context, KindFilter.PHOTOS))
        setOnClickPendingIntent(R.id.widget_chip_docs, pendingIntentFor(context, KindFilter.DOCUMENTS))
        setOnClickPendingIntent(R.id.widget_chip_screens, pendingIntentFor(context, KindFilter.SCREENSHOTS))
        setOnClickPendingIntent(R.id.widget_chip_voice, pendingIntentFor(context, KindFilter.AUDIO))
        setOnClickPendingIntent(R.id.widget_chip_video, pendingIntentFor(context, KindFilter.VIDEOS))
      }

    internal fun isExpandedHeight(options: Bundle?): Boolean {
      if (options == null) return false
      val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
      val maxHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
      return minHeight >= EXPANDED_MIN_HEIGHT_DP || maxHeight >= EXPANDED_MIN_HEIGHT_DP + 16
    }

    internal fun buildResponsiveViews(context: Context, options: Bundle?): RemoteViews {
      val compact = buildCompactViews(context)
      val expanded = buildExpandedViews(context)
      return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        RemoteViews(
          mapOf(
            SizeF(180f, 56f) to compact,
            SizeF(250f, EXPANDED_MIN_HEIGHT_DP.toFloat()) to expanded,
          ),
        )
      } else {
        if (isExpandedHeight(options)) expanded else compact
      }
    }
  }
}
