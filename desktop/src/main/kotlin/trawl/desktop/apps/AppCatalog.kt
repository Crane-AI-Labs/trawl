package trawl.desktop.apps

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import trawl.desktop.Os
import trawl.desktop.Platform

/**
 * Fast, zero-dependency, cross-platform in-memory catalog of installed desktop applications.
 *
 * - **macOS:** Scans `/Applications`, `/System/Applications`, `/System/Applications/Utilities`, and `~/Applications`
 *   (plus immediate sub-folders like `/Applications/Utilities`), reading `Contents/Info.plist` (both XML and `bplist00`
 *   binary plists directly in JVM without spawning subprocesses — typically `< 15 ms` for ~150 apps).
 * - **Windows:** Scans Start Menu `.lnk` shortcuts under `%ProgramData%\Microsoft\Windows\Start Menu\Programs`
 *   and `%APPDATA%\Microsoft\Windows\Start Menu\Programs`.
 * - **Linux:** Parses `.desktop` files under `/usr/share/applications`, `/usr/local/share/applications`, and
 *   `~/.local/share/applications` (skipping `NoDisplay=true` / `Hidden=true`).
 *
 * Auto-refreshes lazily whenever any scanned root directory's modification timestamp changes.
 */
class AppCatalog(
  private val os: Os = Platform.os,
  private val rootsProvider: () -> List<File> = { defaultRoots(os) },
) {
  private val lock = Any()
  @Volatile private var cachedApps: List<AppEntry> = emptyList()
  @Volatile private var cachedStamp: String? = null
  @Volatile private var lastStampCheckNanos: Long = 0L

  /**
   * Returns the current in-memory list of apps, lazily refreshing if any scanned folder's mtime changed.
   * Throttles filesystem mtime checks to once per 500 ms so rapid typing bursts in Quick Panel perform
   * zero disk syscalls (critical on Windows NTFS where `listFiles()` over 150+ entries exceeds 6 ms).
   */
  fun apps(): List<AppEntry> {
    val now = System.nanoTime()
    val currentStamp = cachedStamp
    if (currentStamp != null && (now - lastStampCheckNanos) < STAMP_CHECK_INTERVAL_NANOS) {
      return cachedApps
    }
    val roots = rootsProvider()
    val stamp = directoryStamp(roots)
    if (stamp == currentStamp) {
      lastStampCheckNanos = now
      return cachedApps
    }
    synchronized(lock) {
      if (stamp == cachedStamp) {
        lastStampCheckNanos = System.nanoTime()
        return cachedApps
      }
      val scanned = scanAll(os, roots)
      cachedApps = scanned
      cachedStamp = stamp
      lastStampCheckNanos = System.nanoTime()
      return scanned
    }
  }

  /** Forces a fresh scan on the next [apps] or [search] call. */
  fun invalidate() {
    synchronized(lock) {
      cachedStamp = null
      lastStampCheckNanos = 0L
    }
  }

  /**
   * Matches [query] against installed apps in `< 1 ms` purely in memory.
   *
   * - When [query] is blank and [includeAllOnBlank] is true (`type:app`), returns all installed apps alphabetically.
   * - When [minScore] is set (e.g. [MIXED_MIN_SCORE] for mixed file+app Quick Panel queries), filters out weak fuzzy matches.
   */
  fun search(
    query: String,
    limit: Int = 12,
    includeAllOnBlank: Boolean = false,
    minScore: Int = 1,
  ): List<AppMatch> {
    val all = apps()
    if (all.isEmpty() || limit <= 0) return emptyList()
    val q = query.trim()
    if (q.isEmpty()) {
      return if (includeAllOnBlank) all.take(limit).map { AppMatch(it, EXACT_SCORE) } else emptyList()
    }
    val matches = ArrayList<AppMatch>(16)
    for (app in all) {
      val score = scoreApp(app, q)
      if (score >= minScore) {
        matches += AppMatch(app, score)
      }
    }
    matches.sortWith(compareByDescending<AppMatch> { it.score }.thenBy { it.app.name.length }.thenBy { it.app.name.lowercase(Locale.ROOT) })
    return if (matches.size <= limit) matches else matches.subList(0, limit)
  }

  /**
   * Stricter search used for unfiltered mixed file+app Quick Panel queries:
   * - Requires exact or strong prefix match (`>= MIXED_MIN_SCORE`, rejecting mid-word substrings like `"view"` -> `Preview` or `"port"` -> `AirPort Utility`).
   * - Suppresses single generic file-kind words (`"photo"`, `"video"`, `"doc"`, `"audio"`, etc.) so typing `"photo"` searches photos instead of launching `Photo Booth`.
   * Full substring/acronym/fuzzy matching remains available via explicit `type:app`.
   */
  fun searchMixed(query: String, limit: Int = 3): List<AppMatch> {
    val q = query.trim()
    if (q.isEmpty()) return emptyList()
    val kindWord = com.craneai.findr.core.FileKindFilter.parse(q)
    if (kindWord != null && !kindWord.isApps) return emptyList()
    return search(q, limit = limit, includeAllOnBlank = false, minScore = MIXED_MIN_SCORE)
  }

  companion object {
    const val EXACT_SCORE = 1000
    const val PREFIX_SCORE = 850
    const val WORD_PREFIX_SCORE = 700
    const val ACRONYM_SCORE = 620
    const val MULTI_WORD_SCORE = 580
    const val SUBSTRING_SCORE = 450
    /** Minimum score required to surface an app alongside file results when no explicit `type:app` filter is active (prefix/exact only). */
    const val MIXED_MIN_SCORE = PREFIX_SCORE - 80
    /** Minimum interval between directory mtime polls so keystroke bursts stay 100% zero-syscall in RAM. */
    private const val STAMP_CHECK_INTERVAL_NANOS = 500_000_000L

    private val WHITESPACE = Regex("\\s+")
    private val WORD_SPLIT = Regex("[\\s._\\-/]+")
    private val LINUX_FIELD_CODES = Regex("%[fFuUdDnNickvm]")
    private val WINDOWS_SKIP_NAMES = listOf("uninstall", "readme", "help", "manual", "website", "release notes")

    /** Shared process-wide catalog used by Quick Panel on desktop. */
    val shared: AppCatalog by lazy { AppCatalog() }

    /** Default application directories for [os]. */
    fun defaultRoots(os: Os = Platform.os, homeDir: String = System.getProperty("user.home").orEmpty()): List<File> = when (os) {
      Os.MAC -> buildList {
        add(File("/Applications"))
        add(File("/System/Applications"))
        add(File("/System/Applications/Utilities"))
        if (homeDir.isNotBlank()) add(File(homeDir, "Applications"))
      }
      Os.WINDOWS -> buildList {
        val programData = System.getenv("ProgramData").orEmpty()
        val appData = System.getenv("APPDATA").orEmpty()
        if (programData.isNotBlank()) add(File(programData, "Microsoft\\Windows\\Start Menu\\Programs"))
        if (appData.isNotBlank()) add(File(appData, "Microsoft\\Windows\\Start Menu\\Programs"))
      }
      Os.LINUX -> buildList {
        add(File("/usr/share/applications"))
        add(File("/usr/local/share/applications"))
        if (homeDir.isNotBlank()) add(File(homeDir, ".local/share/applications"))
      }
    }

    internal fun directoryStamp(roots: List<File>): String = buildString(128) {
      for (r in roots) {
        append(r.path).append('=')
        if (r.isDirectory) {
          append(r.lastModified())
          // Include immediate non-.app subfolders (e.g. /Applications/Utilities) for accurate mtime invalidation.
          val kids = r.listFiles()
          if (kids != null) {
            for (k in kids) {
              if (k.isDirectory && !k.name.endsWith(".app", ignoreCase = true) && !k.name.startsWith('.')) {
                append(';').append(k.name).append(':').append(k.lastModified())
              }
            }
          }
        } else {
          append("-1")
        }
        append('|')
      }
    }

    internal fun scanAll(os: Os, roots: List<File>): List<AppEntry> = when (os) {
      Os.MAC -> scanMacApps(roots)
      Os.WINDOWS -> scanWindowsApps(roots)
      Os.LINUX -> scanLinuxApps(roots)
    }

    // ---- macOS (.app bundles) ---------------------------------------------------------------------------------

    internal fun scanMacApps(roots: List<File>): List<AppEntry> {
      val seenPaths = HashSet<String>(192)
      val seenBundleIds = HashSet<String>(192)
      val out = ArrayList<AppEntry>(160)

      fun addBundle(dir: File) {
        val canonical = dir.absoluteFile.normalize().path
        if (!seenPaths.add(canonical)) return
        val stem = dir.name.removeSuffix(".app").removeSuffix(".APP")
        if (stem.isBlank()) return
        val plistFile = File(dir, "Contents/Info.plist")
        val plist = parseMacInfoPlist(plistFile)
        val bundleId = plist.bundleId?.takeIf { it.isNotBlank() }
        if (bundleId != null && !seenBundleIds.add(bundleId.lowercase(Locale.ROOT))) return
        val display = plist.displayName?.takeIf { it.isNotBlank() }
          ?: plist.bundleName?.takeIf { it.isNotBlank() }
          ?: stem
        val iconPath = resolveMacIconPath(dir, plist.iconFile)
        val altStem = stem.takeIf { !it.equals(display, ignoreCase = true) }
        val categoryLabel = humanizeMacCategory(plist.category)
        val urlCaps = capabilitiesFromUrlSchemes(plist.urlSchemes)
        val desc = cleanMacDescription(plist.getInfo, plist.copyright, display)
        val supports = buildSupportsList(plist.docTypeNames, plist.docExtensions)
        val profile = buildSemanticProfile(
          name = display,
          altName = altStem,
          category = categoryLabel,
          description = listOfNotNull(urlCaps.takeIf { it.isNotEmpty() }?.joinToString(", "), desc).joinToString(". "),
          keywords = emptyList(),
          supports = supports,
        )
        val mtime = maxOf(dir.lastModified(), plistFile.lastModified())
        out += AppEntry(
          name = display,
          path = canonical,
          bundleId = bundleId,
          iconPath = iconPath,
          fileStem = altStem,
          os = Os.MAC,
          semanticProfile = profile,
          categoryLabel = categoryLabel,
          mtimeMs = mtime,
        )
      }

      for (root in roots) {
        if (!root.isDirectory) continue
        val children = root.listFiles() ?: continue
        for (child in children) {
          val n = child.name
          if (n.startsWith('.')) continue
          if (child.isDirectory && n.endsWith(".app", ignoreCase = true)) {
            addBundle(child)
          } else if (child.isDirectory) {
            // One extra level (e.g. /Applications/Utilities, /Applications/Setapp) without descending into app bundles.
            val grand = child.listFiles() ?: continue
            for (g in grand) {
              if (g.isDirectory && !g.name.startsWith('.') && g.name.endsWith(".app", ignoreCase = true)) {
                addBundle(g)
              }
            }
          }
        }
      }
      out.sortBy { it.name.lowercase(Locale.ROOT) }
      return out
    }

    internal data class MacPlistInfo(
      val displayName: String? = null,
      val bundleName: String? = null,
      val bundleId: String? = null,
      val iconFile: String? = null,
      val category: String? = null,
      val getInfo: String? = null,
      val copyright: String? = null,
      val docTypeNames: List<String> = emptyList(),
      val docExtensions: List<String> = emptyList(),
      val urlSchemes: List<String> = emptyList(),
    )

    /**
     * Reads display name, bundle ID, icon, category, description, document types, exported UTI descriptions, and
     * URL schemes from a macOS `Info.plist` supporting BOTH XML (`<?xml`) and binary (`bplist00`) formats purely in
     * JVM with zero subprocesses.
     */
    internal fun parseMacInfoPlist(file: File): MacPlistInfo {
      if (!file.isFile) return MacPlistInfo()
      val bytes = try {
        val len = file.length()
        if (len <= 0L || len > 1024L * 1024L) return MacPlistInfo()
        file.readBytes()
      } catch (_: java.io.IOException) {
        return MacPlistInfo()
      }
      return if (bytes.size >= 8 &&
        bytes[0] == 'b'.code.toByte() && bytes[1] == 'p'.code.toByte() &&
        bytes[2] == 'l'.code.toByte() && bytes[3] == 'i'.code.toByte() &&
        bytes[4] == 's'.code.toByte() && bytes[5] == 't'.code.toByte()
      ) {
        parseBinaryPlist(bytes)
      } else {
        parseXmlPlist(String(bytes, StandardCharsets.UTF_8))
      }
    }

    internal fun parseXmlPlist(xml: String): MacPlistInfo {
      fun extractTopString(key: String): String? {
        val marker = "<key>$key</key>"
        val kIdx = xml.indexOf(marker)
        if (kIdx < 0) return null
        val sStart = xml.indexOf("<string>", kIdx + marker.length)
        if (sStart < 0 || sStart - (kIdx + marker.length) > 120) return null
        val nextKey = xml.indexOf("<key>", kIdx + marker.length)
        if (nextKey in 0 until sStart) return null
        val sEnd = xml.indexOf("</string>", sStart + 8)
        if (sEnd < 0) return null
        return unescapeXml(xml.substring(sStart + 8, sEnd).trim())
      }

      fun extractSection(key: String): String? {
        val marker = "<key>$key</key>"
        val kIdx = xml.indexOf(marker)
        if (kIdx < 0) return null
        val arrStart = xml.indexOf("<array>", kIdx + marker.length)
        if (arrStart < 0 || arrStart - (kIdx + marker.length) > 120) return null
        val nextKey = xml.indexOf("<key>", kIdx + marker.length)
        if (nextKey in 0 until arrStart) return null
        // Track nested <array>...</array> depth cleanly.
        var depth = 0
        var pos = arrStart
        while (pos < xml.length) {
          val open = xml.indexOf("<array>", pos)
          val close = xml.indexOf("</array>", pos)
          if (close < 0) return null
          if (open in 0 until close) {
            depth++
            pos = open + 7
          } else {
            depth--
            pos = close + 8
            if (depth == 0) return xml.substring(arrStart, pos)
          }
        }
        return null
      }

      fun collectStringValues(section: String, key: String, cap: Int): List<String> {
        val out = LinkedHashSet<String>()
        val marker = "<key>$key</key>"
        var pos = 0
        while (out.size < cap) {
          val kIdx = section.indexOf(marker, pos)
          if (kIdx < 0) break
          val afterKey = kIdx + marker.length
          val sStart = section.indexOf("<string>", afterKey)
          val nextKey = section.indexOf("<key>", afterKey)
          if (sStart >= 0 && sStart - afterKey <= 120 && (nextKey < 0 || sStart < nextKey)) {
            val sEnd = section.indexOf("</string>", sStart + 8)
            if (sEnd > sStart) {
              val v = unescapeXml(section.substring(sStart + 8, sEnd).trim())
              if (v.isNotEmpty()) out += v
              pos = sEnd + 9
              continue
            }
          }
          pos = afterKey
        }
        return out.toList()
      }

      fun collectStringArrays(section: String, key: String, cap: Int): List<String> {
        val out = LinkedHashSet<String>()
        val marker = "<key>$key</key>"
        var pos = 0
        while (out.size < cap) {
          val kIdx = section.indexOf(marker, pos)
          if (kIdx < 0) break
          val afterKey = kIdx + marker.length
          val aStart = section.indexOf("<array>", afterKey)
          val nextKey = section.indexOf("<key>", afterKey)
          if (aStart >= 0 && aStart - afterKey <= 120 && (nextKey < 0 || aStart < nextKey)) {
            val aEnd = section.indexOf("</array>", aStart + 7)
            if (aEnd > aStart) {
              val body = section.substring(aStart + 7, aEnd)
              var sp = 0
              while (out.size < cap) {
                val sStart = body.indexOf("<string>", sp)
                if (sStart < 0) break
                val sEnd = body.indexOf("</string>", sStart + 8)
                if (sEnd < 0) break
                val v = unescapeXml(body.substring(sStart + 8, sEnd).trim())
                if (v.isNotEmpty()) out += v
                sp = sEnd + 9
              }
              pos = aEnd + 8
              continue
            }
          }
          pos = afterKey
        }
        return out.toList()
      }

      val docTypeNames = LinkedHashSet<String>()
      val docExts = LinkedHashSet<String>()
      extractSection("CFBundleDocumentTypes")?.let { sec ->
        docTypeNames += collectStringValues(sec, "CFBundleTypeName", 16)
        docExts += collectStringArrays(sec, "CFBundleTypeExtensions", 16)
      }
      extractSection("UTExportedTypeDeclarations")?.let { sec ->
        docTypeNames += collectStringValues(sec, "UTTypeDescription", 12)
      }
      val urlSchemes = extractSection("CFBundleURLTypes")?.let { sec ->
        collectStringArrays(sec, "CFBundleURLSchemes", 16)
      } ?: emptyList()

      return MacPlistInfo(
        displayName = extractTopString("CFBundleDisplayName"),
        bundleName = extractTopString("CFBundleName"),
        bundleId = extractTopString("CFBundleIdentifier"),
        iconFile = extractTopString("CFBundleIconFile") ?: extractTopString("CFBundleIconName"),
        category = extractTopString("LSApplicationCategoryType"),
        getInfo = extractTopString("CFBundleGetInfoString"),
        copyright = extractTopString("NSHumanReadableCopyright"),
        docTypeNames = docTypeNames.toList(),
        docExtensions = docExts.toList(),
        urlSchemes = urlSchemes,
      )
    }

    private fun unescapeXml(s: String): String =
      if ('&' !in s) s
      else s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")

    /**
     * Bounds-checked pure-JVM `bplist00` reader.
     * Extracts root strings plus nested `CFBundleDocumentTypes`, `UTExportedTypeDeclarations`, and `CFBundleURLTypes`.
     */
    internal fun parseBinaryPlist(data: ByteArray): MacPlistInfo {
      if (data.size < 40) return MacPlistInfo()
      try {
        val trailerOff = data.size - 32
        val offsetSize = data[trailerOff + 6].toInt() and 0xFF
        val objRefSize = data[trailerOff + 7].toInt() and 0xFF
        if (offsetSize !in 1..8 || objRefSize !in 1..8) return MacPlistInfo()
        val bb = ByteBuffer.wrap(data, trailerOff + 8, 24).order(ByteOrder.BIG_ENDIAN)
        val numObjects = bb.long
        val topObject = bb.long
        val offsetTableOffset = bb.long
        if (numObjects <= 0L || numObjects > 100_000L || topObject < 0L || topObject >= numObjects) return MacPlistInfo()
        if (offsetTableOffset < 8L || offsetTableOffset + numObjects * offsetSize > trailerOff.toLong()) return MacPlistInfo()

        fun readUInt(pos: Int, size: Int): Long {
          var v = 0L
          for (i in 0 until size) v = (v shl 8) or (data[pos + i].toLong() and 0xFFL)
          return v
        }

        fun objOffset(idx: Long): Int = readUInt((offsetTableOffset + idx * offsetSize).toInt(), offsetSize).toInt()

        fun readLength(markerByte: Int, pos: Int): Pair<Int, Int> {
          val low = markerByte and 0x0F
          if (low != 0x0F) return low to (pos + 1)
          val intMarker = data[pos + 1].toInt() and 0xFF
          if ((intMarker and 0xF0) != 0x10) return -1 to pos
          val lenBytes = 1 shl (intMarker and 0x0F)
          if (lenBytes > 4 || pos + 2 + lenBytes > data.size) return -1 to pos
          val len = readUInt(pos + 2, lenBytes).toInt()
          return len to (pos + 2 + lenBytes)
        }

        fun readString(idx: Long): String? {
          if (idx < 0L || idx >= numObjects) return null
          val pos = objOffset(idx)
          if (pos < 8 || pos >= offsetTableOffset) return null
          val marker = data[pos].toInt() and 0xFF
          val type = (marker ushr 4) and 0x0F
          val (len, start) = readLength(marker, pos)
          if (len < 0) return null
          return when (type) {
            0x05 -> { // ASCII string
              if (start + len > data.size) null else String(data, start, len, StandardCharsets.US_ASCII)
            }
            0x06 -> { // UTF-16BE string
              val byteLen = len * 2
              if (start + byteLen > data.size) null else String(data, start, byteLen, StandardCharsets.UTF_16BE)
            }
            else -> null
          }
        }

        fun readArrayRefs(idx: Long, cap: Int = 64): List<Long> {
          if (idx < 0L || idx >= numObjects) return emptyList()
          val pos = objOffset(idx)
          if (pos < 8 || pos >= offsetTableOffset) return emptyList()
          val marker = data[pos].toInt() and 0xFF
          if (((marker ushr 4) and 0x0F) != 0x0A) return emptyList()
          val (count, start) = readLength(marker, pos)
          if (count <= 0 || start + count.toLong() * objRefSize > data.size) return emptyList()
          val take = minOf(count, cap)
          val out = ArrayList<Long>(take)
          for (i in 0 until take) out += readUInt(start + i * objRefSize, objRefSize)
          return out
        }

        fun forEachDictEntry(idx: Long, onEntry: (String, Long) -> Unit) {
          if (idx < 0L || idx >= numObjects) return
          val pos = objOffset(idx)
          if (pos < 8 || pos >= offsetTableOffset) return
          val marker = data[pos].toInt() and 0xFF
          if (((marker ushr 4) and 0x0F) != 0x0D) return
          val (count, entriesStart) = readLength(marker, pos)
          if (count <= 0 || entriesStart + count.toLong() * 2L * objRefSize > data.size) return
          val valsOff = entriesStart + count * objRefSize
          for (i in 0 until count) {
            val kRef = readUInt(entriesStart + i * objRefSize, objRefSize)
            val key = readString(kRef) ?: continue
            val vRef = readUInt(valsOff + i * objRefSize, objRefSize)
            onEntry(key, vRef)
          }
        }

        var displayName: String? = null
        var bundleName: String? = null
        var bundleId: String? = null
        var iconFile: String? = null
        var iconName: String? = null
        var category: String? = null
        var getInfo: String? = null
        var copyright: String? = null
        val docTypeNames = LinkedHashSet<String>()
        val docExts = LinkedHashSet<String>()
        val urlSchemes = LinkedHashSet<String>()

        forEachDictEntry(topObject) { key, vRef ->
          when (key) {
            "CFBundleDisplayName" -> displayName = readString(vRef)
            "CFBundleName" -> bundleName = readString(vRef)
            "CFBundleIdentifier" -> bundleId = readString(vRef)
            "CFBundleIconFile" -> iconFile = readString(vRef)
            "CFBundleIconName" -> iconName = readString(vRef)
            "LSApplicationCategoryType" -> category = readString(vRef)
            "CFBundleGetInfoString" -> getInfo = readString(vRef)
            "NSHumanReadableCopyright" -> copyright = readString(vRef)
            "CFBundleDocumentTypes" -> {
              for (itemRef in readArrayRefs(vRef, cap = 32)) {
                forEachDictEntry(itemRef) { dk, dv ->
                  if (dk == "CFBundleTypeName" && docTypeNames.size < 16) {
                    readString(dv)?.trim()?.takeIf { it.isNotEmpty() }?.let { docTypeNames += it }
                  } else if (dk == "CFBundleTypeExtensions" && docExts.size < 16) {
                    for (eRef in readArrayRefs(dv, cap = 8)) {
                      if (docExts.size >= 16) break
                      readString(eRef)?.trim()?.takeIf { it.isNotEmpty() }?.let { docExts += it }
                    }
                  }
                }
              }
            }
            "UTExportedTypeDeclarations" -> {
              for (itemRef in readArrayRefs(vRef, cap = 24)) {
                forEachDictEntry(itemRef) { dk, dv ->
                  if (dk == "UTTypeDescription" && docTypeNames.size < 20) {
                    readString(dv)?.trim()?.takeIf { it.isNotEmpty() }?.let { docTypeNames += it }
                  }
                }
              }
            }
            "CFBundleURLTypes" -> {
              for (itemRef in readArrayRefs(vRef, cap = 16)) {
                forEachDictEntry(itemRef) { dk, dv ->
                  if (dk == "CFBundleURLSchemes" && urlSchemes.size < 16) {
                    for (sRef in readArrayRefs(dv, cap = 8)) {
                      if (urlSchemes.size >= 16) break
                      readString(sRef)?.trim()?.takeIf { it.isNotEmpty() }?.let { urlSchemes += it }
                    }
                  }
                }
              }
            }
          }
        }
        return MacPlistInfo(
          displayName = displayName,
          bundleName = bundleName,
          bundleId = bundleId,
          iconFile = iconFile ?: iconName,
          category = category,
          getInfo = getInfo,
          copyright = copyright,
          docTypeNames = docTypeNames.toList(),
          docExtensions = docExts.toList(),
          urlSchemes = urlSchemes.toList(),
        )
      } catch (_: IndexOutOfBoundsException) {
        return MacPlistInfo()
      } catch (_: IllegalArgumentException) {
        return MacPlistInfo()
      }
    }

    private fun resolveMacIconPath(bundleDir: File, iconFile: String?): String? {
      val resDir = File(bundleDir, "Contents/Resources")
      if (!resDir.isDirectory) return null
      if (!iconFile.isNullOrBlank()) {
        val exact = File(resDir, iconFile)
        if (exact.isFile) return exact.path
        if (!iconFile.endsWith(".icns", ignoreCase = true)) {
          val withExt = File(resDir, "$iconFile.icns")
          if (withExt.isFile) return withExt.path
        }
      }
      val fallback = resDir.listFiles { f -> f.isFile && f.name.endsWith(".icns", ignoreCase = true) }?.firstOrNull()
      return fallback?.path
    }

    // ---- Windows (.lnk Start Menu shortcuts) ------------------------------------------------------------------

    internal fun scanWindowsApps(roots: List<File>): List<AppEntry> {
      val seenNames = HashSet<String>(128)
      val out = ArrayList<AppEntry>(128)

      fun walk(dir: File, root: File, depth: Int) {
        if (depth > 3 || !dir.isDirectory) return
        val kids = dir.listFiles() ?: return
        for (f in kids) {
          if (f.name.startsWith('.')) continue
          if (f.isDirectory) {
            walk(f, root, depth + 1)
          } else if (f.isFile && f.name.endsWith(".lnk", ignoreCase = true)) {
            val stem = f.name.substring(0, f.name.length - 4).trim()
            if (stem.isEmpty()) continue
            val lower = stem.lowercase(Locale.ROOT)
            if (WINDOWS_SKIP_NAMES.any { it in lower }) continue
            if (!seenNames.add(lower)) continue
            val parentFolder = dir.takeIf { it != root }?.name?.trim()
              ?.takeIf { it.isNotEmpty() && !it.equals("Programs", ignoreCase = true) && !it.equals("Startup", ignoreCase = true) && !it.equals(stem, ignoreCase = true) }
              .orEmpty()
            val lnkDesc = parseWindowsLnkDescription(f).orEmpty()
            val profile = buildSemanticProfile(
              name = stem,
              altName = null,
              category = parentFolder,
              description = lnkDesc,
              keywords = emptyList(),
              supports = emptyList(),
            )
            out += AppEntry(
              name = stem,
              path = f.absoluteFile.normalize().path,
              os = Os.WINDOWS,
              semanticProfile = profile,
              categoryLabel = parentFolder,
              mtimeMs = f.lastModified(),
            )
          }
        }
      }

      for (root in roots) walk(root, root, 0)
      out.sortBy { it.name.lowercase(Locale.ROOT) }
      return out
    }

    /**
     * Minimal, bounds-checked pure-JVM MS-SHLLINK (`.lnk`) `NAME_STRING` (Description/Comment) reader.
     * Zero subprocesses / COM calls; returns null cleanly on non-`.lnk` or malformed files.
     */
    internal fun parseWindowsLnkDescription(file: File): String? {
      if (!file.isFile) return null
      val bytes = try {
        val len = file.length()
        if (len < 76L || len > 128L * 1024L) return null
        file.readBytes()
      } catch (_: java.io.IOException) {
        return null
      }
      return parseWindowsLnkDescriptionBytes(bytes)
    }

    internal fun parseWindowsLnkDescriptionBytes(bytes: ByteArray): String? {
      if (bytes.size < 76) return null
      val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
      val headerSize = bb.getInt(0)
      if (headerSize != 0x0000004C) return null
      val flags = bb.getInt(20)
      val hasTargetIdList = (flags and 0x01) != 0
      val hasLinkInfo = (flags and 0x02) != 0
      val hasName = (flags and 0x04) != 0
      val isUnicode = (flags and 0x80) != 0
      if (!hasName) return null
      var pos = 76
      if (hasTargetIdList) {
        if (bytes.size - pos < 2) return null
        val idListSize = bb.getShort(pos).toInt() and 0xFFFF
        pos += 2
        if (idListSize > bytes.size - pos) return null
        pos += idListSize
      }
      if (hasLinkInfo) {
        if (bytes.size - pos < 4) return null
        val linkInfoSize = bb.getInt(pos)
        if (linkInfoSize < 4 || linkInfoSize > bytes.size - pos) return null
        pos += linkInfoSize
      }
      if (bytes.size - pos < 2) return null
      val charCount = bb.getShort(pos).toInt() and 0xFFFF
      pos += 2
      if (charCount <= 0 || charCount > 512) return null
      val byteLen = if (isUnicode) charCount * 2 else charCount
      if (byteLen > bytes.size - pos) return null
      val raw = if (isUnicode) {
        String(bytes, pos, byteLen, StandardCharsets.UTF_16LE)
      } else {
        String(bytes, pos, byteLen, StandardCharsets.ISO_8859_1)
      }
      return raw.trim().takeIf { it.isNotEmpty() }
    }

    // ---- Linux (.desktop entries) -----------------------------------------------------------------------------

    internal fun scanLinuxApps(roots: List<File>): List<AppEntry> {
      val seenDesktopIds = HashSet<String>(128)
      val out = ArrayList<AppEntry>(128)

      // Scan user-local overrides first so ~/.local/share/applications takes precedence over /usr/share/applications.
      val ordered = roots.sortedByDescending { it.path.replace('\\', '/').contains(".local/share") }
      for (root in ordered) {
        if (!root.isDirectory) continue
        val kids = root.listFiles { f -> f.isFile && f.name.endsWith(".desktop") } ?: continue
        for (f in kids) {
          if (!seenDesktopIds.add(f.name)) continue
          val entry = parseLinuxDesktopEntry(f) ?: continue
          out += entry
        }
      }
      out.sortBy { it.name.lowercase(Locale.ROOT) }
      return out
    }

    internal fun parseLinuxDesktopEntry(file: File): AppEntry? {
      val lines = try {
        file.readLines(StandardCharsets.UTF_8)
      } catch (_: java.io.IOException) {
        return null
      }
      var inEntry = false
      var type: String? = null
      var name: String? = null
      var genericName: String? = null
      var comment: String? = null
      var categoriesRaw: String? = null
      var keywordsRaw: String? = null
      var mimeTypesRaw: String? = null
      var exec: String? = null
      var icon: String? = null
      var noDisplay = false
      var hidden = false

      for (raw in lines) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith('#')) continue
        if (line.startsWith('[') && line.endsWith(']')) {
          inEntry = line == "[Desktop Entry]"
          continue
        }
        if (!inEntry) continue
        val eq = line.indexOf('=')
        if (eq <= 0) continue
        val k = line.substring(0, eq).trim()
        val v = line.substring(eq + 1).trim()
        when (k) {
          "Type" -> type = v
          "Name" -> if (name == null) name = v
          "GenericName" -> if (genericName == null) genericName = v
          "Comment" -> if (comment == null) comment = v
          "Categories" -> if (categoriesRaw == null) categoriesRaw = v
          "Keywords" -> if (keywordsRaw == null) keywordsRaw = v
          "MimeType" -> if (mimeTypesRaw == null) mimeTypesRaw = v
          "Exec" -> if (exec == null) exec = v
          "Icon" -> if (icon == null) icon = v
          "NoDisplay" -> noDisplay = v.equals("true", ignoreCase = true)
          "Hidden" -> hidden = v.equals("true", ignoreCase = true)
        }
      }
      if (noDisplay || hidden) return null
      if (type != null && type != "Application") return null
      val displayName = name?.takeIf { it.isNotBlank() } ?: return null
      val cleanedExec = exec?.replace(LINUX_FIELD_CODES, "")?.replace(WHITESPACE, " ")?.trim()?.takeIf { it.isNotEmpty() }
        ?: return null

      val cats = humanizeLinuxCategories(categoriesRaw)
      val categoryLabel = cats.firstOrNull().orEmpty()
      val description = listOfNotNull(
        genericName?.takeIf { it.isNotBlank() && !it.equals(displayName, ignoreCase = true) },
        comment?.takeIf { it.isNotBlank() && !it.equals(genericName, ignoreCase = true) && !it.equals(displayName, ignoreCase = true) },
      ).joinToString(". ")
      val keywords = keywordsRaw.orEmpty()
        .split(';')
        .map { it.trim() }
        .filter { it.length >= 2 && !it.equals(displayName, ignoreCase = true) }
        .distinctBy { it.lowercase(Locale.ROOT) }
        .take(8)
      val supports = humanizeMimeTypes(mimeTypesRaw)
      val profile = buildSemanticProfile(
        name = displayName,
        altName = null,
        category = cats.joinToString(", "),
        description = description,
        keywords = keywords,
        supports = supports,
      )

      return AppEntry(
        name = displayName,
        path = file.absoluteFile.normalize().path,
        bundleId = file.name,
        iconPath = icon?.takeIf { it.isNotBlank() },
        execCommand = cleanedExec,
        os = Os.LINUX,
        semanticProfile = profile,
        categoryLabel = categoryLabel,
        mtimeMs = file.lastModified(),
      )
    }

    // ---- Cross-platform OS-native semantic profile builders (100% generalizable, zero app dictionaries) --------

    private val MAC_CATEGORY_MAP = mapOf(
      "music" to "Music & Audio",
      "developer-tools" to "Developer Tools",
      "graphics-design" to "Graphics & Design",
      "video" to "Video",
      "photography" to "Photography",
      "productivity" to "Productivity",
      "finance" to "Finance",
      "utilities" to "Utilities",
      "business" to "Business",
      "education" to "Education",
      "entertainment" to "Entertainment",
      "games" to "Games",
      "healthcare-fitness" to "Health & Fitness",
      "lifestyle" to "Lifestyle",
      "medical" to "Medical",
      "news" to "News",
      "reference" to "Reference",
      "social-networking" to "Social Networking",
      "sports" to "Sports",
      "travel" to "Travel",
      "weather" to "Weather",
    )

    internal fun humanizeMacCategory(raw: String?): String {
      val s = raw?.trim().orEmpty()
      if (s.isEmpty() || s.equals("Unknown", ignoreCase = true)) return ""
      val slug = s.removePrefix("public.app-category.").lowercase(Locale.ROOT)
      if (slug.isEmpty() || slug == "unknown") return ""
      MAC_CATEGORY_MAP[slug]?.let { return it }
      return slug.split('-', '_', '.').filter { it.isNotEmpty() }.joinToString(" ") { w ->
        w.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
      }
    }

    private val LINUX_CATEGORY_SKIP = setOf(
      "gtk", "qt", "gnome", "kde", "xfce", "mate", "cinnamon", "application", "core", "consoleonly", "motif", "java",
    )

    private val LINUX_CATEGORY_MAP = mapOf(
      "audiovideo" to "Audio & Video",
      "audio" to "Music & Audio",
      "music" to "Music",
      "midi" to "MIDI & Music Production",
      "sequencer" to "Music Sequencer",
      "mixer" to "Audio Mixer",
      "recorder" to "Audio Recorder",
      "audiovideoediting" to "Audio & Video Editing",
      "video" to "Video",
      "player" to "Media Player",
      "development" to "Developer Tools",
      "ide" to "Code Editor & IDE",
      "debugger" to "Debugger",
      "texteditor" to "Text Editor",
      "graphics" to "Graphics & Design",
      "3dgraphics" to "3D Graphics & Modeling",
      "2dgraphics" to "2D Graphics",
      "rastergraphics" to "Photo & Image Editing",
      "vectorgraphics" to "Vector Graphics & Design",
      "photography" to "Photography",
      "viewer" to "Viewer",
      "office" to "Productivity & Office",
      "spreadsheet" to "Spreadsheet",
      "wordprocessor" to "Word Processor",
      "presentation" to "Presentation",
      "network" to "Internet & Network",
      "webbrowser" to "Web Browser",
      "email" to "Email",
      "instantmessaging" to "Messaging & Chat",
      "videoconference" to "Video Conferencing",
      "terminalemulator" to "Terminal",
      "system" to "System",
      "utility" to "Utilities",
      "filemanager" to "File Manager",
      "game" to "Games",
      "finance" to "Finance",
      "education" to "Education",
      "science" to "Science",
      "math" to "Mathematics",
    )

    internal fun humanizeLinuxCategories(raw: String?): List<String> {
      if (raw.isNullOrBlank()) return emptyList()
      val out = LinkedHashSet<String>()
      for (token in raw.split(';')) {
        val clean = token.trim()
        if (clean.isEmpty() || clean.startsWith("X-", ignoreCase = true)) continue
        val low = clean.lowercase(Locale.ROOT)
        if (low in LINUX_CATEGORY_SKIP) continue
        val label = LINUX_CATEGORY_MAP[low] ?: clean.replace(Regex("([a-z])([A-Z])"), "$1 $2")
        out += label
        if (out.size >= 4) break
      }
      return out.toList()
    }

    internal fun humanizeMimeTypes(raw: String?): List<String> {
      if (raw.isNullOrBlank()) return emptyList()
      val out = LinkedHashSet<String>()
      for (token in raw.split(';')) {
        val mime = token.trim().lowercase(Locale.ROOT)
        if ('/' !in mime) continue
        val major = mime.substringBefore('/')
        val minor = mime.substringAfter('/')
        val label = when {
          mime == "application/pdf" -> "PDF"
          mime == "text/html" || mime == "application/xhtml+xml" -> "HTML"
          mime == "text/markdown" -> "Markdown"
          mime == "application/json" -> "JSON"
          major == "audio" -> "Audio"
          major == "video" -> "Video"
          major == "image" -> "Images"
          major == "text" && minor.startsWith("x-") -> {
            val lang = minor.removePrefix("x-").substringBefore('-').replace("src", "")
            if (lang.length in 2..16) lang.replaceFirstChar { it.titlecase(Locale.ROOT) } else "Source Code"
          }
          else -> null
        }
        if (label != null) out += label
        if (out.size >= 6) break
      }
      return out.toList()
    }

    private fun capabilitiesFromUrlSchemes(schemes: List<String>): List<String> {
      if (schemes.isEmpty()) return emptyList()
      val low = schemes.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
      val out = LinkedHashSet<String>()
      if ("http" in low && "https" in low) out += "Web browser"
      if ("mailto" in low) out += "Email"
      if ("tel" in low || "sip" in low || "callto" in low) out += "Voice & Video Calls"
      if ("ssh" in low) out += "SSH & Terminal"
      if ("git" in low) out += "Git"
      if ("ftp" in low || "sftp" in low) out += "File Transfer"
      return out.toList()
    }

    private val GENERIC_DOC_TYPES = setOf(
      "all files", "allfiles", "folder", "folders", "volume", "volumes", "document", "documents",
      "untitled", "general", "file", "files", "data", "item", "public.data", "public.content",
    )

    private val SKIP_DOC_EXTS = setOf("*", "tmp", "bin", "dat", "data", "bak", "log")

    private fun buildSupportsList(typeNames: List<String>, exts: List<String>): List<String> {
      val out = LinkedHashSet<String>()
      for (t in typeNames) {
        val clean = t.trim()
        if (clean.length !in 2..48) continue
        if (clean.lowercase(Locale.ROOT) in GENERIC_DOC_TYPES) continue
        out += clean
        if (out.size >= 10) break
      }
      var extCount = 0
      for (e in exts) {
        val clean = e.trim().removePrefix(".").lowercase(Locale.ROOT)
        if (clean.length !in 1..10 || !clean.all { it.isLetterOrDigit() }) continue
        if (clean in SKIP_DOC_EXTS) continue
        if (out.none { it.equals(clean, ignoreCase = true) || it.equals(".$clean", ignoreCase = true) }) {
          out += ".$clean"
          extCount++
          if (extCount >= 8 || out.size >= 14) break
        }
      }
      return out.toList()
    }

    private val COPYRIGHT_STRIP = Regex(
      "(?i)(copyright|\\(c\\)|©|all rights reserved\\.?|version\\s+[\\d.]+|\\b(?:19|20)\\d{2}[-/]\\d{2}[-/]\\d{2}\\b|\\b\\d{2}_[0-9a-f]{6,}\\b|\\b[0-9a-f]{8,}\\b|\\b\\d+\\.\\d+(?:\\.\\d+)*(?:\\s*[-–]\\s*\\d{4})?\\b|\\b(?:19|20)\\d{2}(?:\\s*[-–]\\s*(?:19|20)\\d{2})?\\b)",
    )

    private fun cleanMacDescription(getInfo: String?, copyright: String?, appName: String): String? {
      for (candidate in listOf(getInfo, copyright)) {
        if (candidate.isNullOrBlank()) continue
        val stripped = candidate
          .replace(COPYRIGHT_STRIP, " ")
          .replace(Regex("\\(\\s*\\d*\\s*\\)"), " ")
          .replace(Regex("[,;\\-–|()]+"), " ")
          .replace(Regex("\\b\\d{1,4}\\b"), " ")
          .replace(WHITESPACE, " ")
          .trim()
        if (stripped.length < 4) continue
        if (stripped.equals(appName, ignoreCase = true)) continue
        // Skip bare publisher boilerplate if it's only "Apple Inc." or "Inc."
        if (stripped.equals("Apple Inc.", ignoreCase = true) || stripped.equals("Inc.", ignoreCase = true)) continue
        return stripped.take(96)
      }
      return null
    }

    internal fun buildSemanticProfile(
      name: String,
      altName: String?,
      category: String,
      description: String,
      keywords: List<String>,
      supports: List<String>,
    ): String {
      val sb = StringBuilder(256)
      sb.append(name.trim())
      if (!altName.isNullOrBlank() && !altName.equals(name, ignoreCase = true)) {
        sb.append(" (").append(altName.trim()).append(')')
      }
      sb.append('.')
      if (category.isNotBlank()) {
        sb.append(" Category: ").append(category.trim()).append('.')
      }
      if (description.isNotBlank()) {
        sb.append(' ').append(description.trim().trimEnd('.')).append('.')
      }
      if (keywords.isNotEmpty()) {
        sb.append(" Keywords: ").append(keywords.joinToString(", ")).append('.')
      }
      if (supports.isNotEmpty()) {
        sb.append(" Supports: ").append(supports.joinToString(", ")).append('.')
      }
      val out = sb.toString().replace(WHITESPACE, " ").trim()
      return if (out.length <= 320) out else out.substring(0, 320).substringBeforeLast(' ').ifEmpty { out.substring(0, 320) }
    }

    // ---- Fast <1ms in-memory matching -------------------------------------------------------------------------

    internal fun scoreApp(app: AppEntry, rawQuery: String): Int {
      val q = rawQuery.trim().lowercase(Locale.ROOT)
      if (q.isEmpty()) return 0
      var best = scoreName(app.name, q)
      val stem = app.fileStem
      if (stem != null) {
        best = maxOf(best, scoreName(stem, q) - 10)
      }
      return best.coerceAtLeast(0)
    }

    private fun scoreName(rawName: String, q: String): Int {
      val name = rawName.lowercase(Locale.ROOT)
      if (name == q) return EXACT_SCORE
      if (name.startsWith(q)) {
        val penalty = (name.length - q.length).coerceAtMost(80)
        return PREFIX_SCORE - penalty
      }
      val words = name.split(WORD_SPLIT).filter { it.isNotEmpty() }
      if (words.any { it.startsWith(q) }) {
        val penalty = (name.length - q.length).coerceAtMost(60)
        return WORD_PREFIX_SCORE - penalty
      }
      // Acronym match (e.g. "vsc" -> "Visual Studio Code", "as" -> "Android Studio")
      if (q.length in 2..8 && q.all { it.isLetterOrDigit() } && words.size >= q.length) {
        val initials = buildString(words.size) { for (w in words) append(w[0]) }
        if (initials.startsWith(q)) return ACRONYM_SCORE - (initials.length - q.length) * 5
      }
      // Multi-word query where every word matches a word prefix or substring
      val qWords = q.split(WHITESPACE).filter { it.isNotEmpty() }
      if (qWords.size > 1 && qWords.all { qw -> words.any { w -> w.startsWith(qw) } || qw in name }) {
        return MULTI_WORD_SCORE - (name.length - q.length).coerceIn(0, 50)
      }
      // Direct substring match (at least 2 chars to prevent single-letter noise)
      if (q.length >= 2 && q in name) {
        val pos = name.indexOf(q)
        return SUBSTRING_SCORE + (30 - pos.coerceAtMost(30))
      }
      // Ordered fuzzy subsequence (only for >= 3 chars, requiring real locality)
      if (q.length >= 3) {
        val fuzzy = fuzzySubsequenceScore(name, q)
        if (fuzzy > 0) return fuzzy
      }
      return 0
    }

    private fun fuzzySubsequenceScore(name: String, q: String): Int {
      var qi = 0
      var consecutive = 0
      var maxConsecutive = 0
      var boundaryHits = 0
      var firstHit = -1
      var lastHit = -1
      for (ni in 0 until name.length) {
        if (qi < q.length && name[ni] == q[qi]) {
          if (firstHit < 0) firstHit = ni
          if (lastHit == ni - 1) consecutive++ else consecutive = 1
          if (consecutive > maxConsecutive) maxConsecutive = consecutive
          if (ni == 0 || !name[ni - 1].isLetterOrDigit()) boundaryHits++
          lastHit = ni
          qi++
        }
      }
      if (qi < q.length) return 0
      val span = (lastHit - firstHit + 1).coerceAtLeast(q.length)
      // Reject wildly scattered matches (e.g. "cat" across "Certificate Assistant Tool" with huge span unless boundary-matched)
      if (span > q.length * 3 && boundaryHits < q.length - 1) return 0
      val base = 220 + maxConsecutive * 28 + boundaryHits * 22 - (span - q.length) * 4
      return base.coerceIn(120, 410)
    }

    // ---- Launch & Reveal --------------------------------------------------------------------------------------

    /** Launches [app] cleanly without blocking the UI thread. */
    fun launch(app: AppEntry): Boolean = try {
      when (app.os) {
        Os.MAC -> {
          ProcessBuilder("open", "-a", app.path).redirectErrorStream(true).start()
          true
        }
        Os.WINDOWS -> {
          val target = File(app.path)
          val openedViaDesktop = if (java.awt.Desktop.isDesktopSupported()) {
            try {
              java.awt.Desktop.getDesktop().open(target)
              true
            } catch (_: java.io.IOException) {
              false
            } catch (_: UnsupportedOperationException) {
              false
            } catch (_: IllegalArgumentException) {
              false
            }
          } else {
            false
          }
          if (!openedViaDesktop) {
            // Direct explorer.exe invocation bypasses cmd.exe so '&' and parens in Start Menu .lnk names never split.
            ProcessBuilder("explorer.exe", target.path).redirectErrorStream(true).start()
          }
          true
        }
        Os.LINUX -> {
          val cmd = splitCommand(app.execCommand.orEmpty())
          if (cmd.isNotEmpty()) {
            ProcessBuilder(cmd).redirectErrorStream(true).start()
            true
          } else if (!app.bundleId.isNullOrBlank()) {
            ProcessBuilder("gtk-launch", app.bundleId).redirectErrorStream(true).start()
            true
          } else {
            false
          }
        }
      }
    } catch (_: java.io.IOException) {
      false
    } catch (_: SecurityException) {
      false
    }

    /** Reveals [app] in Finder / Explorer / file manager. */
    fun reveal(app: AppEntry): Boolean = Platform.showInFolder(File(app.path))

    /** Splits a Linux `.desktop` `Exec=` line respecting single/double quotes without invoking a shell. */
    internal fun splitCommand(command: String): List<String> {
      val out = ArrayList<String>()
      val cur = StringBuilder()
      var quote: Char? = null
      var i = 0
      while (i < command.length) {
        val c = command[i]
        when {
          quote != null -> {
            if (c == quote) {
              quote = null
            } else if (c == '\\' && quote == '"' && i + 1 < command.length) {
              cur.append(command[++i])
            } else {
              cur.append(c)
            }
          }
          c == '"' || c == '\'' -> quote = c
          c.isWhitespace() -> {
            if (cur.isNotEmpty()) {
              out += cur.toString()
              cur.setLength(0)
            }
          }
          else -> cur.append(c)
        }
        i++
      }
      if (cur.isNotEmpty()) out += cur.toString()
      return out
    }
  }
}
