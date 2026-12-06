package com.craneai.findr.core

/**
 * Single canonical source of truth for file/type filters across Quick Panel (`type:...`), Main UI, Desktop CLI
 * (`trawl search --kind ...`), and Local MCP (`trawl_search(kind=...)`).
 *
 * Accepts both singular and plural forms plus natural aliases case-insensitively so every Trawl surface behaves
 * identically (`photo`/`photos`/`img`/`image`/`picture`, `doc`/`docs`/`document`/`pdf`, `app`/`apps`, etc.).
 */
enum class FileKindFilter(
  /** Canonical lowercase wire value used in MCP JSON schemas and CLI flags. */
  val wireKey: String,
  /** Human-readable pill / UI display label. */
  val displayLabel: String,
  /** Corresponding indexed-file [KindFilter], or `null` for [APPS] (which searches installed applications, not indexed files). */
  val kindFilter: KindFilter?,
) {
  ALL("all", "All", KindFilter.ALL),
  PHOTOS("photos", "Photos", KindFilter.PHOTOS),
  SCREENSHOTS("screenshots", "Screenshots", KindFilter.SCREENSHOTS),
  DOCUMENTS("documents", "Documents", KindFilter.DOCUMENTS),
  VIDEOS("videos", "Videos", KindFilter.VIDEOS),
  AUDIO("audio", "Audio", KindFilter.AUDIO),
  APPS("apps", "Apps", null),
  ;

  /** Returns the corresponding [KindFilter] for indexed-file queries, or `null` for [APPS]. */
  fun toKindFilter(): KindFilter? = kindFilter

  /** True when this filter targets installed applications rather than indexed files. */
  val isApps: Boolean get() = this == APPS

  companion object {
    /** Canonical lookup table mapping every accepted lowercase alias to its [FileKindFilter]. */
    private val ALIASES: Map<String, FileKindFilter> = buildMap {
      fun add(target: FileKindFilter, vararg aliases: String) {
        for (a in aliases) put(a, target)
      }
      add(ALL, "all", "any", "file", "files")
      add(PHOTOS, "photo", "photos", "img", "imgs", "image", "images", "pic", "pics", "picture", "pictures")
      add(SCREENSHOTS, "screenshot", "screenshots", "screen", "screens", "capture", "captures")
      add(DOCUMENTS, "doc", "docs", "document", "documents", "pdf", "pdfs", "text", "texts")
      add(VIDEOS, "video", "videos", "vid", "vids", "movie", "movies", "clip", "clips")
      add(AUDIO, "audio", "audios", "recording", "recordings", "voice", "voices", "sound", "sounds", "music")
      add(APPS, "app", "apps", "application", "applications", "program", "programs")
    }

    /**
     * Parses [raw] case-insensitively (trimming surrounding whitespace) into a canonical [FileKindFilter],
     * or returns `null` if blank or unrecognized.
     */
    fun parse(raw: String?): FileKindFilter? {
      val norm = raw?.trim()?.lowercase() ?: return null
      if (norm.isEmpty()) return null
      return ALIASES[norm]
    }

    /** Maps a core [KindFilter] to its canonical [FileKindFilter]. */
    fun fromKindFilter(filter: KindFilter): FileKindFilter = when (filter) {
      KindFilter.ALL -> ALL
      KindFilter.PHOTOS -> PHOTOS
      KindFilter.SCREENSHOTS -> SCREENSHOTS
      KindFilter.DOCUMENTS -> DOCUMENTS
      KindFilter.VIDEOS -> VIDEOS
      KindFilter.AUDIO -> AUDIO
    }

    /** All canonical wire keys accepted for indexed-file search (excludes [APPS]). */
    val FILE_WIRE_KEYS: List<String> = entries.filter { !it.isApps }.map { it.wireKey }

    /** All canonical wire keys including [APPS]. */
    val ALL_WIRE_KEYS: List<String> = entries.map { it.wireKey }
  }
}
