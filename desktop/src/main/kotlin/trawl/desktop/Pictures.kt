package trawl.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.File
import java.io.RandomAccessFile
import javax.imageio.ImageIO
import javax.imageio.ImageReadParam

/** The camera's "which way is up" flag of a JPEG (EXIF tag 0x0112), which ImageIO ignores. Phones and cameras write it on nearly every photo. */
object Exif {
  /** 1 to 8 as the EXIF standard numbers them; 1 (upright) when there is none or the file is not a JPEG. */
  fun orientation(file: File): Int = try {
    RandomAccessFile(file, "r").use { f ->
      val head = ByteArray(minOf(f.length(), 128 * 1024L).toInt())
      f.readFully(head)
      orientation(head)
    }
  } catch (_: Exception) { 1 }

  internal fun orientation(b: ByteArray): Int {
    if (b.size < 4 || b[0] != 0xFF.toByte() || b[1] != 0xD8.toByte()) return 1
    var p = 2
    while (p + 4 <= b.size) {
      if (b[p] != 0xFF.toByte()) return 1
      val marker = b[p + 1].toInt() and 0xFF
      if (marker == 0xD9 || marker == 0xDA) return 1   // end of image / start of scan: no EXIF before the pixels
      val len = ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)
      if (marker == 0xE1 && p + 10 <= b.size && String(b, p + 4, 4, Charsets.ISO_8859_1) == "Exif") return tiffOrientation(b, p + 10, minOf(b.size, p + 2 + len))
      p += 2 + len
    }
    return 1
  }

  private fun tiffOrientation(b: ByteArray, base: Int, end: Int): Int {
    if (base + 8 > end) return 1
    val little = b[base] == 'I'.code.toByte()
    fun u16(at: Int) = if (little) (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) else ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)
    fun u32(at: Int) = if (little) u16(at) or (u16(at + 2) shl 16) else (u16(at) shl 16) or u16(at + 2)
    val ifd = base + u32(base + 4)
    if (ifd < base || ifd + 2 > end) return 1
    val n = u16(ifd)
    for (i in 0 until n) {
      val e = ifd + 2 + i * 12
      if (e + 12 > end) return 1
      if (u16(e) == 0x0112) return u16(e + 8).takeIf { it in 1..8 } ?: 1
    }
    return 1
  }

  /**
   * When a JPEG was taken, in epoch milliseconds: EXIF DateTimeOriginal (tag 0x9003 in the Exif sub-IFD that IFD0's tag 0x8769 points to),
   * read as that camera's local time, or with its OffsetTimeOriginal (0x9011) when the camera wrote one. Null when there is none, it does
   * not parse, or the file is not a JPEG: the caller then keeps the file's modified time. Reads only the first 64 KB (EXIF sits before the pixels).
   */
  fun taken(file: File, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Long? = try {
    RandomAccessFile(file, "r").use { f ->
      val head = ByteArray(minOf(f.length(), 64 * 1024L).toInt())
      f.readFully(head)
      taken(head, zone)
    }
  } catch (_: Exception) { null }

  internal fun taken(b: ByteArray, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Long? {
    if (b.size < 4 || b[0] != 0xFF.toByte() || b[1] != 0xD8.toByte()) return null
    var p = 2
    while (p + 4 <= b.size) {
      if (b[p] != 0xFF.toByte()) return null
      val marker = b[p + 1].toInt() and 0xFF
      if (marker == 0xD9 || marker == 0xDA) return null
      val len = ((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF)
      if (marker == 0xE1 && p + 10 <= b.size && String(b, p + 4, 4, Charsets.ISO_8859_1) == "Exif") return tiffTaken(b, p + 10, minOf(b.size, p + 2 + len), zone)
      p += 2 + len
    }
    return null
  }

  private fun tiffTaken(b: ByteArray, base: Int, end: Int, zone: java.time.ZoneId): Long? {
    if (base + 8 > end) return null
    val little = b[base] == 'I'.code.toByte()
    fun u16(at: Int) = if (little) (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) else ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)
    fun u32(at: Int) = if (little) u16(at) or (u16(at + 2) shl 16) else (u16(at) shl 16) or u16(at + 2)
    /** The entry for [tag] in the IFD at [ifd] (its 12-byte slot), or -1. */
    fun find(ifd: Int, tag: Int): Int {
      if (ifd < base || ifd + 2 > end) return -1
      for (i in 0 until u16(ifd)) {
        val e = ifd + 2 + i * 12
        if (e + 12 > end) return -1
        if (u16(e) == tag) return e
      }
      return -1
    }
    fun ascii(e: Int): String? {
      val n = u32(e + 4)
      if (n < 2 || n > 64) return null
      val at = if (n <= 4) e + 8 else base + u32(e + 8)
      if (at < base || at + n > end) return null
      return String(b, at, n, Charsets.ISO_8859_1).trimEnd('\u0000', ' ')
    }
    val pointer = find(base + u32(base + 4), 0x8769)
    if (pointer < 0) return null
    val exif = base + u32(pointer + 8)
    val e = find(exif, 0x9003)
    if (e < 0) return null
    val text = ascii(e) ?: return null
    val local = try {
      java.time.LocalDateTime.parse(text, java.time.format.DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss"))
    } catch (_: Exception) { return null }
    val offset = find(exif, 0x9011).takeIf { it >= 0 }?.let { ascii(it) }?.let { s -> try { java.time.ZoneOffset.of(s) } catch (_: Exception) { null } }
    val ms = local.atZone(offset ?: zone).toInstant().toEpochMilli()
    return ms.takeIf { it > 0 }   // "0000:00:00" and the like are not a date
  }

  /** [img] turned upright for [orientation]. The same picture back when it already is. */
  fun upright(img: BufferedImage, orientation: Int): BufferedImage {
    if (orientation == 1) return img
    val w = img.width; val h = img.height
    val t = when (orientation) {
      2 -> AffineTransform(-1.0, 0.0, 0.0, 1.0, w.toDouble(), 0.0)
      3 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, w.toDouble(), h.toDouble())
      4 -> AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h.toDouble())
      5 -> AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
      6 -> AffineTransform(0.0, 1.0, -1.0, 0.0, h.toDouble(), 0.0)
      7 -> AffineTransform(0.0, -1.0, -1.0, 0.0, h.toDouble(), w.toDouble())
      8 -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w.toDouble())
      else -> return img
    }
    val swap = orientation >= 5
    val out = BufferedImage(if (swap) h else w, if (swap) w else h, BufferedImage.TYPE_INT_RGB)
    out.createGraphics().apply { drawImage(img, t, null); dispose() }
    return out
  }
}

/**
 * LIFO cancellable decode scheduler for photo thumbnails.
 *
 * When a user scrolls rapidly through thousands of photos, Compose cancels `LaunchedEffect` for scrolled-past tiles.
 * Pending jobs are immediately evicted from the deque in O(1) without touching disk, running jobs (such as macOS
 * `sips` HEIC decodes) are interrupted cleanly, and the newest visible tiles at the current viewport pop first (LIFO).
 */
internal object ThumbDecodeQueue {
  private const val WORKERS = 4

  private class Task(
    val cont: kotlinx.coroutines.CancellableContinuation<ImageBitmap?>,
    val work: () -> ImageBitmap?,
  ) {
    @Volatile var cancelled = false
    @Volatile var runningThread: Thread? = null
  }

  private val lock = java.util.concurrent.locks.ReentrantLock()
  private val notEmpty = lock.newCondition()
  private val deque = ArrayDeque<Task>()

  init {
    for (i in 1..WORKERS) {
      Thread({ workerLoop() }, "trawl-thumb-$i").apply {
        isDaemon = true
        priority = (Thread.NORM_PRIORITY - 1).coerceAtLeast(Thread.MIN_PRIORITY)
        start()
      }
    }
  }

  private fun workerLoop() {
    while (true) {
      val task = lock.lock().let {
        try {
          while (deque.isEmpty()) notEmpty.await()
          // LIFO: decode the most recently composed (currently visible) tiles first!
          deque.removeLast()
        } catch (_: InterruptedException) {
          Thread.interrupted()
          null
        } finally {
          lock.unlock()
        }
      } ?: continue

      if (task.cancelled || !task.cont.isActive) continue
      task.runningThread = Thread.currentThread()
      var result: ImageBitmap? = null
      try {
        if (!task.cancelled && task.cont.isActive) {
          result = runCatching { task.work() }.getOrNull()
        }
      } finally {
        task.runningThread = null
        // Clear any cancellation interrupt so the worker thread stays healthy for the next tile.
        Thread.interrupted()
      }
      if (!task.cancelled && task.cont.isActive) {
        task.cont.resumeWith(Result.success(result))
      }
    }
  }

  suspend fun submit(work: () -> ImageBitmap?): ImageBitmap? =
    kotlinx.coroutines.suspendCancellableCoroutine { cont ->
      val task = Task(cont, work)
      lock.lock()
      try {
        deque.addLast(task)
        notEmpty.signal()
      } finally {
        lock.unlock()
      }
      cont.invokeOnCancellation {
        task.cancelled = true
        lock.lock()
        try {
          deque.remove(task)
        } finally {
          lock.unlock()
        }
        // Interrupt an in-flight decode (e.g., sips subprocess on macOS) if this tile already scrolled out of view.
        task.runningThread?.interrupt()
      }
    }
}

/** Small previews of pictures for the result grid: decoded at a fraction of full size (ImageIO subsampling), turned upright, kept in a small byte-bounded cache. */
object Thumbnails {
  private const val KEEP = 240
  private const val MAX_CACHE_BYTES = 64L * 1024L * 1024L
  private const val MAX_DECODE_PIXELS = 4_000_000L
  private const val FAILED_TTL_MS = 30_000L
  private const val MAX_FAILED_ENTRIES = 512
  private val EXIF_EXTENSIONS = setOf("jpg", "jpeg", "jpe", "tif", "tiff")
  private var cachedBytes = 0L
  private val cache = object : LinkedHashMap<String, ImageBitmap>(KEEP, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>): Boolean {
      val evict = size > KEEP || cachedBytes > MAX_CACHE_BYTES
      if (evict) cachedBytes = (cachedBytes - bitmapBytes(eldest.value)).coerceAtLeast(0L)
      return evict
    }
  }
  private val failedAt = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean = size > MAX_FAILED_ENTRIES
  }

  private fun bitmapBytes(bmp: ImageBitmap): Long = bmp.width.toLong() * bmp.height.toLong() * 4L

  @Synchronized fun cached(key: String): ImageBitmap? = cache[key]

  @Synchronized private fun recentlyFailed(key: String): Boolean {
    val at = failedAt[key] ?: return false
    if (System.currentTimeMillis() - at < FAILED_TTL_MS) return true
    failedAt.remove(key)
    return false
  }

  /** The thumbnail if it is already decoded (no decoding, no waiting), so a tile that scrolls back into view draws at once instead of flashing empty. Pass [modifiedMillis] from [com.craneai.findr.core.IndexedFile] when known to avoid a filesystem stat on the UI thread. */
  fun peek(file: File, side: Int = 360, modifiedMillis: Long? = null): ImageBitmap? =
    cached("${file.absolutePath}|${modifiedMillis ?: file.lastModified()}|$side")

  /** Cancellable LIFO thumbnail load for Compose UI grids: scrolled-past requests are dropped before decoding. */
  suspend fun loadSuspend(file: File, side: Int = 360, modifiedMillis: Long? = null): ImageBitmap? {
    val key = "${file.absolutePath}|${modifiedMillis ?: file.lastModified()}|$side"
    cached(key)?.let { return it }
    if (recentlyFailed(key)) return null
    return ThumbDecodeQueue.submit { load(file, side, modifiedMillis) }
  }

  /** The picture at about [side] px on its short side, or null when ImageIO cannot read it (a damaged file, or a HEIC on a computer with no decoder for it). Blocking: call it off the UI thread. */
  fun load(file: File, side: Int = 360, modifiedMillis: Long? = null): ImageBitmap? {
    val key = "${file.absolutePath}|${modifiedMillis ?: file.lastModified()}|$side"
    cached(key)?.let { return it }
    if (Thread.currentThread().isInterrupted) return null
    val img = decode(file, side)
    if (img == null) {
      if (!Thread.currentThread().isInterrupted) synchronized(this) { failedAt[key] = System.currentTimeMillis() }
      return null
    }
    if (Thread.currentThread().isInterrupted) return null
    val bmp = img.toComposeImageBitmap()
    synchronized(this) {
      failedAt.remove(key)
      cache.put(key, bmp)?.let { prev -> cachedBytes = (cachedBytes - bitmapBytes(prev)).coerceAtLeast(0L) }
      cachedBytes += bitmapBytes(bmp)
      val it = cache.entries.iterator()
      while (it.hasNext() && (cache.size > KEEP || cachedBytes > MAX_CACHE_BYTES)) {
        val e = it.next()
        if (e.key == key) break
        cachedBytes = (cachedBytes - bitmapBytes(e.value)).coerceAtLeast(0L)
        it.remove()
      }
    }
    return bmp
  }

  internal fun decode(file: File, side: Int): BufferedImage? = try {
    if (Thread.currentThread().isInterrupted) return null
    ImageIO.createImageInputStream(file)?.use { iis ->
      val readers = ImageIO.getImageReaders(iis)
      if (!readers.hasNext()) return ImageFormats.thumbnail(file, side)   // hook (Package C): HEIC/AVIF via the computer's decoder
      val r = readers.next()
      try {
        r.input = iis
        val w = r.getWidth(0).coerceAtLeast(1)
        val h = r.getHeight(0).coerceAtLeast(1)
        val safeSide = side.coerceAtLeast(32)
        val shortStep = minOf(w, h) / safeSide
        // Guard against extreme-aspect stitched screenshots / crafted 200x200000 images allocating multi-hundred-MB buffers.
        val longStep = maxOf(w, h) / (safeSide * 3).coerceAtLeast(2048)
        val totalPixels = w.toLong() * h.toLong()
        val pixelStep = if (totalPixels > MAX_DECODE_PIXELS) {
          kotlin.math.ceil(kotlin.math.sqrt(totalPixels.toDouble() / MAX_DECODE_PIXELS.toDouble())).toInt()
        } else 1
        val step = maxOf(1, shortStep, longStep, pixelStep)
        if (Thread.currentThread().isInterrupted) return null
        val param: ImageReadParam = r.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
        val raw = r.read(0, param) ?: return null
        if (Thread.currentThread().isInterrupted) return null
        val ext = file.extension.lowercase()
        if (ext in EXIF_EXTENSIONS) Exif.upright(raw, Exif.orientation(file)) else raw
      } finally { r.dispose() }
    }
  } catch (_: Throwable) { null }
}
