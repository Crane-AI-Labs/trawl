package com.craneai.findr.apps

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import com.craneai.findr.core.FileKindFilter
import com.craneai.findr.ui.common.LaunchGate
import java.util.Locale

/**
 * One launchable Android application with OS-native metadata extracted from [PackageManager].
 *
 * Zero hardcoded app dictionaries: [semanticProfile] is assembled purely from the app's own OS-reported label,
 * API 26+ [ApplicationInfo.category], [ApplicationInfo.loadDescription], and declared `ACTION_VIEW`/`ACTION_SEND`
 * MIME/scheme capabilities.
 */
data class AppSearchEntry(
  val name: String,
  val packageName: String,
  val componentName: String,
  val categoryLabel: String = "",
  val semanticProfile: String = "",
  val lastUpdateTimeMs: Long = 0L,
) {
  /** Stable negative synthetic ID in its own namespace (never collides with positive SQLite file IDs). */
  val syntheticId: Long = syntheticIdOf(packageName)

  companion object {
    internal fun syntheticIdOf(packageName: String): Long {
      var h = -3750763034362895579L // FNV-1a 64-bit
      for (i in 0 until packageName.length) {
        h = (h xor packageName[i].code.toLong()) * 1099511628211L
      }
      val positive = h and Long.MAX_VALUE
      return -(positive.coerceAtLeast(1L))
    }
  }
}

/** One Stage-1 lexical app match with its calibrated ranking score. */
data class AppLexicalMatch(
  val app: AppSearchEntry,
  val score: Int,
)

/**
 * Fast, zero-dictionary in-memory catalog of launchable Android applications.
 *
 * Uses ONLY standard `<queries>` intent declarations (`ACTION_MAIN` + `CATEGORY_LAUNCHER` plus standard
 * `ACTION_VIEW`/`ACTION_SEND` MIME families) — NEVER requires `QUERY_ALL_PACKAGES` and NEVER touches the network.
 */
class AndroidAppCatalog(
  private val appsProvider: () -> List<AppSearchEntry>,
  private val nowMs: () -> Long = { System.currentTimeMillis() },
  private val ttlMs: Long = DEFAULT_CACHE_TTL_MS,
) {
  constructor(context: Context) : this(
    appsProvider = { scanInstalledApps(context.applicationContext) },
  )

  private val lock = Any()
  @Volatile private var cachedApps: List<AppSearchEntry> = emptyList()
  @Volatile private var cachedAtMs: Long = Long.MIN_VALUE

  /** Returns the current in-memory list of launchable apps, refreshing lazily when invalidated or past [ttlMs]. */
  fun apps(): List<AppSearchEntry> {
    val now = nowMs()
    val stamped = cachedAtMs
    if (stamped != Long.MIN_VALUE && now - stamped < ttlMs) return cachedApps
    synchronized(lock) {
      val now2 = nowMs()
      if (cachedAtMs != Long.MIN_VALUE && now2 - cachedAtMs < ttlMs) return cachedApps
      val scanned = appsProvider()
      cachedApps = scanned
      cachedAtMs = now2
      return scanned
    }
  }

  /** Forces a fresh scan on the next [apps] or [search] call (called on package install/update/remove). */
  fun invalidate() {
    synchronized(lock) {
      cachedAtMs = Long.MIN_VALUE
    }
  }

  /**
   * Matches [query] against installed launchable apps in `< 1 ms` purely in memory.
   *
   * - When [query] is blank and [includeAllOnBlank] is true, returns installed apps alphabetically.
   * - When [minScore] is set (e.g. [MIXED_MIN_SCORE] for mixed file+app queries), filters out weak fuzzy matches.
   */
  fun search(
    query: String,
    limit: Int = 12,
    includeAllOnBlank: Boolean = false,
    minScore: Int = 1,
  ): List<AppLexicalMatch> {
    val all = apps()
    if (all.isEmpty() || limit <= 0) return emptyList()
    val q = query.trim()
    if (q.isEmpty()) {
      return if (includeAllOnBlank) all.take(limit).map { AppLexicalMatch(it, EXACT_SCORE) } else emptyList()
    }
    val matches = ArrayList<AppLexicalMatch>(16)
    for (app in all) {
      val score = scoreApp(app, q)
      if (score >= minScore) {
        matches += AppLexicalMatch(app, score)
      }
    }
    matches.sortWith(
      compareByDescending<AppLexicalMatch> { it.score }
        .thenBy { it.app.name.length }
        .thenBy { it.app.name.lowercase(Locale.ROOT) },
    )
    return if (matches.size <= limit) matches else matches.subList(0, limit)
  }

  /**
   * Stricter Stage-1 lexical search used alongside user files:
   * - Requires exact or strong prefix match (`>= MIXED_MIN_SCORE`), rejecting weak mid-word substrings.
   * - Suppresses single generic file-kind words (`"photo"`, `"video"`, `"pdf"`, `"audio"`, etc.) so typing
   *   `"photo"` searches the user's photos instead of hijacking with an app.
   */
  fun searchMixed(query: String, limit: Int = 3): List<AppLexicalMatch> {
    val q = query.trim()
    if (q.isEmpty()) return emptyList()
    val kindWord = FileKindFilter.parse(q)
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
    /** Minimum score required to surface an app alongside file results (exact/prefix only). */
    const val MIXED_MIN_SCORE = PREFIX_SCORE - 80

    const val MAX_PROFILE_CHARS = 280
    private const val DEFAULT_CACHE_TTL_MS = 60_000L

    private val WHITESPACE = Regex("\\s+")
    private val WORD_SPLIT = Regex("[\\s._\\-/]+")
    private val COPYRIGHT_STRIP = Regex(
      "(?i)(copyright|\\(c\\)|©|all rights reserved\\.?|version\\s+[\\d.]+|https?://\\S+|\\b(?:19|20)\\d{2}(?:\\s*[-–]\\s*(?:19|20)\\d{2})?\\b)",
    )

    /**
     * Scans all launchable apps visible through standard `<queries>` intent declarations (zero `QUERY_ALL_PACKAGES`),
     * enriching each entry purely from OS-native metadata (`ApplicationInfo.category`, `loadDescription`, and
     * declared `ACTION_VIEW`/`ACTION_SEND` MIME/scheme families).
     */
    fun scanInstalledApps(context: Context): List<AppSearchEntry> {
      val pm = context.packageManager
      val selfPkg = context.packageName
      val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
      val resolved = queryActivities(pm, launcherIntent)
      if (resolved.isEmpty()) return emptyList()

      val capabilitiesByPkg = collectDeclaredCapabilities(pm)
      val seenPackages = HashSet<String>(resolved.size * 2)
      val out = ArrayList<AppSearchEntry>(resolved.size)

      for (ri in resolved) {
        val ai = ri.activityInfo ?: continue
        val pkg = ai.packageName?.takeIf { it.isNotBlank() } ?: continue
        if (pkg == selfPkg) continue
        if (!seenPackages.add(pkg)) continue

        val appInfo = ai.applicationInfo
        val display = runCatching { ri.loadLabel(pm).toString().trim() }.getOrNull()
          ?.takeIf { it.isNotEmpty() }
          ?: runCatching { appInfo?.loadLabel(pm)?.toString()?.trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
          ?: continue

        val categoryLabel = if (appInfo != null) humanizeAndroidCategory(appInfo.category) else ""
        val rawDesc = if (appInfo != null) {
          runCatching { appInfo.loadDescription(pm)?.toString() }.getOrNull()
        } else {
          null
        }
        val cleanDesc = cleanAppDescription(rawDesc, display).orEmpty()
        val supports = capabilitiesByPkg[pkg]?.toList().orEmpty()
        val profile = buildSemanticProfile(
          name = display,
          category = categoryLabel,
          desc = cleanDesc,
          supports = supports,
        )
        val lastUpdateMs = lastUpdateTimeOf(pm, pkg)
        val component = ComponentName(pkg, ai.name).flattenToShortString()
        out += AppSearchEntry(
          name = display,
          packageName = pkg,
          componentName = component,
          categoryLabel = categoryLabel,
          semanticProfile = profile,
          lastUpdateTimeMs = lastUpdateMs,
        )
      }
      out.sortBy { it.name.lowercase(Locale.ROOT) }
      return out
    }

    /**
     * Batches ~10 standard `ACTION_VIEW` / `ACTION_SEND` queries across MIME families and URI schemes once per scan
     * (never per app) to discover each app's OS-declared media/document/web capabilities without `QUERY_ALL_PACKAGES`.
     */
    internal fun collectDeclaredCapabilities(pm: PackageManager): Map<String, Set<String>> {
      val byPkg = HashMap<String, LinkedHashSet<String>>(128)
      fun probe(intent: Intent, capability: String) {
        val matches = queryActivities(pm, intent)
        for (ri in matches) {
          val pkg = ri.activityInfo?.packageName ?: continue
          val set = byPkg.getOrPut(pkg) { LinkedHashSet(4) }
          if (set.size < 6) set += capability
        }
      }

      val probeUri = Uri.parse("content://trawl.probe/item")
      fun viewMime(mime: String) = Intent(Intent.ACTION_VIEW).setDataAndType(probeUri, mime)
      fun sendMime(mime: String) = Intent(Intent.ACTION_SEND).setType(mime)

      probe(viewMime("audio/*"), "Audio")
      probe(viewMime("video/*"), "Video")
      probe(viewMime("image/*"), "Images")
      probe(viewMime("application/pdf"), "PDF")
      probe(viewMime("text/plain"), "Text")
      probe(
        Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE),
        "Web browser",
      )
      probe(Intent(Intent.ACTION_VIEW, Uri.parse("mailto:info@example.org")), "Email")
      probe(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0")), "Maps")

      probe(sendMime("audio/*"), "Audio")
      probe(sendMime("video/*"), "Video")
      probe(sendMime("image/*"), "Images")
      probe(sendMime("application/pdf"), "PDF")
      return byPkg
    }

    private fun queryActivities(pm: PackageManager, intent: Intent): List<ResolveInfo> = runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
      } else {
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(intent, 0)
      }
    }.getOrDefault(emptyList())

    private fun lastUpdateTimeOf(pm: PackageManager, packageName: String): Long = runCatching {
      val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
      } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(packageName, 0)
      }
      info.lastUpdateTime
    }.getOrDefault(0L)

    /**
     * Maps Android's standard API 26+ [ApplicationInfo.category] enum values to clean English labels for semantic
     * embedding profiles (100% OS-standard constants, zero app dictionaries).
     */
    internal fun humanizeAndroidCategory(category: Int): String = when (category) {
      ApplicationInfo.CATEGORY_AUDIO -> "Music & Audio"
      ApplicationInfo.CATEGORY_VIDEO -> "Video"
      ApplicationInfo.CATEGORY_IMAGE -> "Photography & Images"
      ApplicationInfo.CATEGORY_SOCIAL -> "Social & Messaging"
      ApplicationInfo.CATEGORY_NEWS -> "News & Reading"
      ApplicationInfo.CATEGORY_MAPS -> "Maps & Navigation"
      ApplicationInfo.CATEGORY_PRODUCTIVITY -> "Productivity"
      ApplicationInfo.CATEGORY_GAME -> "Games"
      ApplicationInfo.CATEGORY_ACCESSIBILITY -> "Accessibility"
      else -> ""
    }

    /** Cleans boilerplate copyright/URL/version strings from [ApplicationInfo.loadDescription]. */
    internal fun cleanAppDescription(raw: String?, appName: String): String? {
      if (raw.isNullOrBlank()) return null
      val stripped = raw
        .replace(COPYRIGHT_STRIP, " ")
        .replace(Regex("\\(\\s*\\d*\\s*\\)"), " ")
        .replace(WHITESPACE, " ")
        .trim()
        .trim('.', ',', ';', '-', '–', '|')
        .trim()
      if (stripped.length < 4) return null
      if (stripped.equals(appName, ignoreCase = true)) return null
      return stripped.take(120)
    }

    /**
     * Builds a compact `<= 280`-char natural-language semantic profile purely from OS-native metadata.
     * Zero hardcoded app names or domain synonym tables.
     */
    internal fun buildSemanticProfile(
      name: String,
      category: String,
      desc: String,
      supports: List<String>,
    ): String {
      val sb = StringBuilder(224)
      sb.append(name.trim()).append('.')
      if (category.isNotBlank()) {
        sb.append(" Category: ").append(category.trim()).append('.')
      }
      if (desc.isNotBlank()) {
        sb.append(' ').append(desc.trim().trimEnd('.')).append('.')
      }
      val cleanSupports = supports.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
      if (cleanSupports.isNotEmpty()) {
        sb.append(" Supports: ").append(cleanSupports.joinToString(", ")).append('.')
      }
      val out = sb.toString().replace(WHITESPACE, " ").trim()
      if (out.length <= MAX_PROFILE_CHARS) return out
      val cut = out.substring(0, MAX_PROFILE_CHARS)
      return cut.substringBeforeLast(' ').ifEmpty { cut }
    }

    // ---- Fast < 1 ms in-memory lexical matching (exact parity with Desktop AppCatalog) -------------------------

    internal fun scoreApp(app: AppSearchEntry, rawQuery: String): Int {
      val q = rawQuery.trim().lowercase(Locale.ROOT)
      if (q.isEmpty()) return 0
      return scoreName(app.name, q).coerceAtLeast(0)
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
      // Acronym match (e.g. "yt" -> "YouTube", "gm" -> "Google Maps")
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
      if (span > q.length * 3 && boundaryHits < q.length - 1) return 0
      val base = 220 + maxConsecutive * 28 + boundaryHits * 22 - (span - q.length) * 4
      return base.coerceIn(120, 410)
    }

    /** Launches [app] cleanly via Android's launcher intent, guarding against double-taps and missing activities. */
    fun launch(context: Context, app: AppSearchEntry): Boolean {
      if (!LaunchGate.allowNow()) return true
      val pm = context.packageManager
      val launchIntent = runCatching { pm.getLaunchIntentForPackage(app.packageName) }.getOrNull()
        ?: ComponentName.unflattenFromString(app.componentName)?.let { cn ->
          Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(cn)
        }
        ?: return false
      launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      return try {
        context.startActivity(launchIntent)
        true
      } catch (_: ActivityNotFoundException) {
        false
      } catch (_: SecurityException) {
        false
      }
    }
  }
}
