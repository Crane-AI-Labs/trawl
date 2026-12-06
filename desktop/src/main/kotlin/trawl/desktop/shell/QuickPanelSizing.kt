package trawl.desktop.shell

/**
 * How big the quick panel is, and where it sits, for a given screen. Pure numbers in dp (points on a Mac), so it is tested without a window.
 *
 * Quick Widget v2.1 uses a calm three-state animated geometry inside ONE fixed transparent bounding canvas:
 * - State 1 (empty / summon pill, [compact] = true): `720 × 70 dp` floating command bar seated at optical center (`46%` down).
 * - State 2 (active query / list, `preview = false` — default): smoothly grows (`180 ms`) to `720 × 600 dp` full-width list.
 * - State 3 (side preview toggled ON via `Space` / `⌘Y` / `Tab`): smoothly widens (`180 ms`) to `980 × 600 dp` split frame.
 * Either way the panel never exceeds the screen it opens on.
 */
object QuickPanelSizing {
  data class Size(val width: Int, val height: Int)

  /** The panel's card size (without the transparent shadow margin the window adds around it). */
  fun of(screenWidth: Int, screenHeight: Int, preview: Boolean, compact: Boolean = false): Size {
    if (compact) {
      val w = minOf(COMPACT_WIDTH, (screenWidth * 0.90).toInt()).coerceAtLeast(MIN_WIDTH.coerceAtMost(screenWidth))
      val h = COMPACT_HEIGHT.coerceAtMost(screenHeight)
      return Size(w, h)
    }
    val useSplit = preview && screenWidth >= SPLIT_MIN_SCREEN_WIDTH
    val w = if (useSplit) {
      minOf(PREVIEW_WIDTH, (screenWidth * 0.88).toInt())
    } else {
      minOf(LIST_WIDTH, (screenWidth * 0.90).toInt())
    }
    val h = minOf(if (useSplit) PREVIEW_HEIGHT else LIST_HEIGHT, (screenHeight * 0.80).toInt())
    return Size(w.coerceAtLeast(MIN_WIDTH), h.coerceAtLeast(MIN_HEIGHT).coerceAtMost(screenHeight))
  }

  /** Fixed maximum transparent canvas size for [screenWidth] × [screenHeight] so the native OS window never resizes or flashes on re-open. */
  fun boundingCanvas(screenWidth: Int, screenHeight: Int): Size =
    of(screenWidth, screenHeight, preview = true, compact = false)

  /** Vertical offset inside the fixed bounding canvas placing the State 1 compact pill dead in optical center (`46%`). */
  fun compactTopOffset(canvasHeight: Int, compactHeight: Int = COMPACT_HEIGHT): Int =
    ((canvasHeight - compactHeight).coerceAtLeast(0) * 0.46f).toInt()

  /** Left edge for a card of [width] centred on the screen whose left edge is [screenX]. */
  fun left(screenX: Int, screenWidth: Int, width: Int): Int = screenX + (screenWidth - width) / 2

  /**
   * Top edge: optical center of the screen (`44%` of free vertical space), moved up if the card would run off the
   * bottom, and never above the screen. [margin] keeps a little desktop under the card when it has room.
   */
  fun top(screenY: Int, screenHeight: Int, height: Int, margin: Int = 24): Int {
    val centered = ((screenHeight - height).coerceAtLeast(0) * 0.44).toInt()
    val limit = screenHeight - height - margin
    return screenY + minOf(centered, limit).coerceAtLeast(0)
  }

  const val COMPACT_WIDTH = 720
  const val COMPACT_HEIGHT = 70
  const val LIST_WIDTH = 720
  const val LIST_HEIGHT = 600
  const val PREVIEW_WIDTH = 980
  const val PREVIEW_HEIGHT = 600
  const val SPLIT_MIN_SCREEN_WIDTH = 760
  const val MIN_WIDTH = 420
  const val MIN_HEIGHT = 320
}
