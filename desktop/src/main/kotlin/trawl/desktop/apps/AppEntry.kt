package trawl.desktop.apps

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import java.io.File
import trawl.desktop.Os
import trawl.desktop.Platform

/**
 * One installed desktop application discovered in-memory by [AppCatalog].
 * Zero SQLite rows: lives in memory for sub-millisecond Raycast-style launching, with optional OS-native
 * [semanticProfile] metadata embedded lazily by [SemanticAppIndex] for generalizable intent search.
 */
data class AppEntry(
  /** Human-facing app name (macOS CFBundleDisplayName/CFBundleName, Linux Name=, Windows shortcut stem). */
  val name: String,
  /** Canonical path on disk (`.app` bundle on macOS, `.lnk`/`.exe` on Windows, `.desktop` file on Linux). */
  val path: String,
  /** macOS bundle identifier or Linux desktop ID (e.g. `com.apple.calculator`, `org.gnome.Calculator.desktop`). */
  val bundleId: String? = null,
  /** Optional icon path or Linux icon name/file resolved asynchronously by [AppIconCache]. */
  val iconPath: String? = null,
  /** Cleaned launch command for Linux `.desktop` entries (field codes `%u`/`%f` stripped). */
  val execCommand: String? = null,
  /** Alternate searchable stem (e.g. `.app` folder basename when localized display name differs). */
  val fileStem: String? = null,
  /** OS that owns this entry (explicit for unit tests across macOS/Windows/Linux). */
  val os: Os = Platform.os,
  /** Compact OS-native semantic description (`<= 320` chars) extracted from Info.plist / `.desktop` / `.lnk` for EmbeddingGemma. */
  val semanticProfile: String = "",
  /** Human-readable OS category label (e.g. `"Music & Audio"`, `"Developer Tools"`, `"Graphics & Design"`). */
  val categoryLabel: String = "",
  /** Bundle/shortcut modification timestamp in epoch millis for incremental [SemanticAppIndex] cache invalidation. */
  val mtimeMs: Long = 0L,
) {
  /**
   * Stable negative synthetic ID derived via 64-bit FNV-1a from [path].
   * Guaranteed `< -1_000_000L` so it never collides with positive SQLite `files.id` rows in Quick Panel's LazyColumn keys
   * or Stage-2 anchored refinement.
   */
  val syntheticId: Long = syntheticIdFor(path)

  /** Lightweight synthetic [IndexedFile] wrapper so Quick Panel selection, keys, and keyboard navigation work uniformly. */
  fun toSyntheticFile(): IndexedFile {
    val f = File(path)
    val parent = f.parent ?: ""
    return IndexedFile(
      id = syntheticId,
      uri = f.toURI().toString(),
      relativePath = parent,
      name = name,
      kind = FileKind.OTHER,
      mimeType = "application/x-trawl-app",
      sizeBytes = 0L,
      modifiedMillis = 0L,
    )
  }

  companion object {
    internal fun syntheticIdFor(path: String): Long {
      var h = -3750763034362895579L // FNV-1a 64-bit offset basis (0xcbf29ce484222325)
      for (i in 0 until path.length) {
        h = (h xor path[i].code.toLong()) * 1099511628211L
      }
      val positive = h and Long.MAX_VALUE
      val bounded = (positive % 9_000_000_000_000L) + 1_000_000L
      return -bounded
    }
  }
}

/** Ranked application match returned by [AppCatalog.search]. */
data class AppMatch(
  val app: AppEntry,
  /** Higher is stronger: >= 1000 exact, >= 800 prefix, >= 650 word-prefix, >= 580 acronym/multi-word, >= 450 substring, < 450 fuzzy. */
  val score: Int,
) {
  /** True when strong enough to surface in mixed file+app Quick Panel results without noisy false positives. */
  val isStrongForMixed: Boolean get() = score >= AppCatalog.MIXED_MIN_SCORE
}
