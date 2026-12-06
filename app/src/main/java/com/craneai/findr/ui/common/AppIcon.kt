package com.craneai.findr.ui.common

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.craneai.findr.ui.theme.LocalSunlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Bounded LRU cache of decoded launcher app icons so 120 Hz list scrolls never call PackageManager per frame. */
object AppIconCache {
  private const val MAX_ENTRIES = 96
  private val lru = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean = size > MAX_ENTRIES
  }

  @Synchronized fun get(key: String): ImageBitmap? = lru[key]

  @Synchronized fun put(key: String, bmp: ImageBitmap) {
    lru[key] = bmp
  }

  /** Evicts all cached icon sizes for [packageName] when that package is updated or removed. */
  @Synchronized fun evict(packageName: String) {
    val prefix = "$packageName@"
    val it = lru.keys.iterator()
    while (it.hasNext()) {
      if (it.next().startsWith(prefix)) it.remove()
    }
  }

  /** Drops all cached icons (e.g. on memory trim or full data wipe). */
  @Synchronized fun clear() {
    lru.clear()
  }
}

/**
 * Renders the real Android launcher icon for [packageName] loaded off the UI thread, falling back cleanly to a
 * Sunlight Editorial [Icons.Rounded.Apps] tile when unavailable.
 */
@Composable
fun AppIcon(
  packageName: String,
  size: Dp = 40.dp,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val px = with(LocalDensity.current) { size.roundToPx().coerceIn(32, 192) }
  val cacheKey = "$packageName@$px"
  val bitmap by produceState<ImageBitmap?>(initialValue = AppIconCache.get(cacheKey), key1 = cacheKey) {
    val hit = AppIconCache.get(cacheKey)
    if (hit != null) {
      value = hit
      return@produceState
    }
    value = null
    val loaded = withContext(Dispatchers.IO) { loadAppIconBitmap(context, packageName, px) }
    if (loaded != null) {
      AppIconCache.put(cacheKey, loaded)
    }
    value = loaded
  }
  val t = LocalSunlight.current
  val shape = RoundedCornerShape(10.dp)
  val img = bitmap
  if (img != null) {
    Image(
      bitmap = img,
      contentDescription = null,
      contentScale = ContentScale.Fit,
      modifier = modifier
        .size(size)
        .clip(shape),
    )
  } else {
    Box(
      modifier = modifier
        .size(size)
        .clip(shape)
        .background(t.paper)
        .border(1.dp, t.line2.copy(alpha = 0.45f), shape),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = Icons.Rounded.Apps,
        contentDescription = null,
        tint = t.ink,
        modifier = Modifier.size(size * 0.56f),
      )
    }
  }
}

private fun loadAppIconBitmap(context: Context, packageName: String, sizePx: Int): ImageBitmap? = runCatching {
  val drawable = context.packageManager.getApplicationIcon(packageName)
  drawableToBitmap(drawable, sizePx)?.asImageBitmap()
}.getOrNull()

private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap? {
  if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
    val src = drawable.bitmap
    return if (src.width == sizePx && src.height == sizePx) src
    else Bitmap.createScaledBitmap(src, sizePx, sizePx, true)
  }
  val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
  val canvas = Canvas(bmp)
  drawable.setBounds(0, 0, sizePx, sizePx)
  drawable.draw(canvas)
  return bmp
}
