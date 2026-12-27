package com.craneai.findr.ui.common

import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.video.VideoFrameDecoder

/**
 * Shared Coil image loader for both the main app and the Quick Search panel: local files and video frames only,
 * zero network, and no disk cache (so cache clears never block the main thread with disk I/O).
 */
internal fun installTrawlImageLoader() {
  SingletonImageLoader.setSafe { context ->
    ImageLoader.Builder(context)
      .diskCache(null)
      .components {
        add(MediaThumbKeyer())
        add(MediaThumbFetcher.Factory())
        add(VideoFrameDecoder.Factory())
      }
      .build()
  }
}

/** Drops in-memory decoded thumbnails, video filmstrips, and app icons when Trawl goes to the background or trims memory. */
internal fun evictBitmapCaches(context: Context) {
  runCatching { SingletonImageLoader.get(context).memoryCache?.clear() }
  VideoStripLoader.clear()
  AppIconCache.clear()
}
