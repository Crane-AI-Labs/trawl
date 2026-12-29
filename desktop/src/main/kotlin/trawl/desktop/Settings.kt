package trawl.desktop

import com.craneai.findr.core.LearningSpeed
import com.craneai.findr.core.ModelChoice
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

enum class ThemeChoice(val id: String) {
  SYSTEM("system"), LIGHT("light"), DARK("dark");

  companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } ?: SYSTEM }
}

/**
 * How big the text is, across the whole app (the main window, Settings, first run, dialogs and the quick panel). It scales the type only:
 * boxes, icons and targets keep their size, so a bigger setting reads larger without the window turning into a magnifier.
 * [scale] is what Compose multiplies its font scale by. Cmd/Ctrl + Plus and Minus step through these four, Cmd/Ctrl + 0 returns to [DEFAULT].
 */
enum class TextSize(val id: String, val scale: Float) {
  SMALL("small", 0.9f), DEFAULT("default", 1.0f), LARGE("large", 1.3f), LARGER("larger", 1.5f);

  fun bigger(): TextSize = entries.getOrElse(ordinal + 1) { this }
  fun smaller(): TextSize = entries.getOrElse(ordinal - 1) { this }

  companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } ?: DEFAULT }
}

/**
 * Contrast: [SYSTEM] follows the computer's own high-contrast setting where Trawl can read it (see OsContrast), [STANDARD] is the Sunlight
 * colours as designed, [HIGH] is pure black and white text with strong edges whatever the computer says.
 */
enum class ContrastChoice(val id: String) {
  SYSTEM("system"), STANDARD("standard"), HIGH("high");

  companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } ?: SYSTEM }
}

/** What the person chose. Small, and the only thing besides the index and the models that Trawl writes to disk. */
data class Settings(
  val onboarded: Boolean = false,
  /** Absolute paths of the folders Trawl reads, in the order added. */
  val folders: List<String> = emptyList(),
  /** Absolute paths of individual files added outside chosen folders (indexed without crawling siblings). */
  val addedFiles: List<String> = emptyList(),
  val theme: ThemeChoice = ThemeChoice.SYSTEM,
  /** Models the person declined at first run ("Not now"): the first-run card is not shown again, Settings still offers them. */
  val modelsDeclined: Boolean = false,
  /** "What to read": off stops reading that kind and takes it out of results. Documents also covers PDFs. */
  val indexPhotos: Boolean = true,
  val indexScreenshots: Boolean = true,
  val indexDocuments: Boolean = true,
  /** Videos (their pictures and their sound) and recordings (voice notes, music, calls). Both need the computer's decoder; Settings says when it is missing. */
  val indexVideos: Boolean = true,
  val indexAudio: Boolean = true,
  /** Absolute paths of folders inside the chosen folders that are never read. */
  val excludedFolders: List<String> = emptyList(),
  /** Absolute paths of individual files removed from Trawl's index (never deleted on disk, skipped on future scans). */
  val excludedFiles: List<String> = emptyList(),
  /** Absolute paths of unusually large subfolders the person has already acknowledged (excluded or "Keep reading") so we never nag twice. */
  val dismissedLargeFolders: List<String> = emptyList(),
  /** How hard Trawl works while reading: [LearningSpeed.BALANCED] is how it has always worked. */
  val learningSpeed: LearningSpeed = LearningSpeed.BALANCED,
  /** The person's Pause: kept across restarts, cleared only by Resume. */
  val indexPaused: Boolean = false,
  /** A language tag the person picked ("lg", "sw"), or null to follow the computer. */
  val language: String? = null,
  /** Text size for the whole app (see [TextSize]). */
  val textSize: TextSize = TextSize.DEFAULT,
  val contrast: ContrastChoice = ContrastChoice.SYSTEM,
  /** Which model pack the person wants (Standard or Save data), or null when they have not said: the pack on the computer, then Standard, decide. */
  val modelChoice: ModelChoice? = null,
  /** Opt-in Local MCP server for local AI assistants (Claude Desktop, Cursor, Antigravity). STRICTLY OFF by default (D43). */
  val mcpEnabled: Boolean = false,
  /** Loopback-only HTTP port (127.0.0.1) used while [mcpEnabled] is true and Trawl Desktop is running. */
  val mcpPort: Int = DEFAULT_MCP_PORT,
  /**
   * Optional explicit allow-list of watched folder roots visible to AI agents (MCP & CLI).
   * `null` means "default: all watched non-private folders"; an explicit list (including empty) restricts agents strictly to those roots.
   */
  val mcpAllowedFolders: List<String>? = null,
  /** Additional specific files or subfolders explicitly shared with AI agents (even if their parent watched folder is unchecked). */
  val mcpAllowedFiles: List<String> = emptyList(),
  /** Specific subfolders explicitly hidden from AI agents — ALWAYS overrides [mcpAllowedFolders] and [mcpAllowedFiles]. */
  val mcpExcludedFolders: List<String> = emptyList(),
  /** Specific files explicitly hidden from AI agents — ALWAYS overrides [mcpAllowedFolders] and [mcpAllowedFiles]. */
  val mcpExcludedFiles: List<String> = emptyList(),
  /** Quick tour state: `null` for upgraded existing users (no surprise popup), `false` for fresh first-run (show tour once), `true` once dismissed/completed. */
  val tourDismissed: Boolean? = null,
  /** Opt-in Compact Index (SQ8-only) storage mode: skips/removes `vectors_fp16.bin` to maximize disk savings on tight-storage devices. */
  val compactVectors: Boolean = false,
  /** Active optional East African speech language pack id (`speech-lg`, `speech-sw`, `speech-nyn`, `speech-ach`, `speech-xog`), or null for English-only ASR. */
  val speechPack: String? = null,
  /** Folders protected from Clean & Space Saver suggestions while staying 100% searchable in Trawl. */
  val cleanExcludedFolders: List<String> = emptyList(),
  /** Persisted cosine similarity threshold (`0.80f..0.99f`, default `0.965f`) for Clean -> Similar Photos & Bursts. */
  val cleanSimilarThreshold: Float = DEFAULT_CLEAN_SIMILAR_THRESHOLD,
) {
  companion object {
    const val DEFAULT_MCP_PORT = 38411
    const val DEFAULT_CLEAN_SIMILAR_THRESHOLD = 0.965f
    const val MIN_CLEAN_SIMILAR_THRESHOLD = 0.80f
    const val MAX_CLEAN_SIMILAR_THRESHOLD = 0.99f
  }
}

/** `settings.json` in the data folder, written through a temp file and a rename so a crash never leaves half a file. */
class SettingsStore(private val dir: File) {
  private val file = File(dir, "settings.json")

  fun load(): Settings = try {
    val o = JSONObject(file.readText())
    Settings(
      onboarded = o.optBoolean("onboarded", false),
      folders = o.optJSONArray("folders")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
      addedFiles = o.optJSONArray("addedFiles")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } } ?: emptyList(),
      theme = ThemeChoice.of(o.optString("theme")),
      modelsDeclined = o.optBoolean("modelsDeclined", false),
      indexPhotos = o.optBoolean("indexPhotos", true),
      indexScreenshots = o.optBoolean("indexScreenshots", true),
      indexDocuments = o.optBoolean("indexDocuments", true),
      indexVideos = o.optBoolean("indexVideos", true),
      indexAudio = o.optBoolean("indexAudio", true),
      excludedFolders = o.optJSONArray("excludedFolders")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } } ?: emptyList(),
      excludedFiles = o.optJSONArray("excludedFiles")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } } ?: emptyList(),
      dismissedLargeFolders = o.optJSONArray("dismissedLargeFolders")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } } ?: emptyList(),
      learningSpeed = LearningSpeed.of(o.optString("learningSpeed")) ?: LearningSpeed.BALANCED,
      indexPaused = o.optBoolean("indexPaused", false),
      language = o.optString("language").takeIf { it.isNotBlank() },
      textSize = TextSize.of(o.optString("textSize")),
      contrast = ContrastChoice.of(o.optString("contrast")),
      modelChoice = ModelChoice.parse(o.optString("modelChoice")),
      mcpEnabled = o.optBoolean("mcpEnabled", false),
      mcpPort = o.optInt("mcpPort", Settings.DEFAULT_MCP_PORT).takeIf { it in 1024..65535 } ?: Settings.DEFAULT_MCP_PORT,
      mcpAllowedFolders = if (o.has("mcpAllowedFolders") && !o.isNull("mcpAllowedFolders")) {
        o.optJSONArray("mcpAllowedFolders")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } }
      } else null,
      mcpAllowedFiles = o.optJSONArray("mcpAllowedFiles")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } } ?: emptyList(),
      mcpExcludedFolders = o.optJSONArray("mcpExcludedFolders")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } } ?: emptyList(),
      mcpExcludedFiles = o.optJSONArray("mcpExcludedFiles")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } } ?: emptyList(),
      tourDismissed = if (o.has("tourDismissed") && !o.isNull("tourDismissed")) o.optBoolean("tourDismissed") else null,
      compactVectors = o.optBoolean("compactVectors", false),
      speechPack = o.optString("speechPack", "").takeIf { it in DesktopSpeechPacks.IDS },
      cleanExcludedFolders = o.optJSONArray("cleanExcludedFolders")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } } ?: emptyList(),
      cleanSimilarThreshold = if (o.has("cleanSimilarThreshold") && !o.isNull("cleanSimilarThreshold")) {
        o.optDouble("cleanSimilarThreshold", Settings.DEFAULT_CLEAN_SIMILAR_THRESHOLD.toDouble())
          .takeIf { it.isFinite() }?.toFloat()
          ?.coerceIn(Settings.MIN_CLEAN_SIMILAR_THRESHOLD, Settings.MAX_CLEAN_SIMILAR_THRESHOLD)
          ?: Settings.DEFAULT_CLEAN_SIMILAR_THRESHOLD
      } else {
        Settings.DEFAULT_CLEAN_SIMILAR_THRESHOLD
      },
    )
  } catch (_: Exception) {
    Settings()   // no file yet, or one we cannot read: start from the first-run screen
  }

  fun save(s: Settings) {
    dir.mkdirs()
    OwnerOnlyPermissions.hardenDir(dir)
    val part = File(dir, "settings.json.part")
    val json = JSONObject().put("onboarded", s.onboarded).put("folders", JSONArray(s.folders)).put("addedFiles", JSONArray(s.addedFiles)).put("theme", s.theme.id)
      .put("modelsDeclined", s.modelsDeclined).put("indexPhotos", s.indexPhotos).put("indexScreenshots", s.indexScreenshots)
      .put("indexDocuments", s.indexDocuments).put("indexVideos", s.indexVideos).put("indexAudio", s.indexAudio).put("excludedFolders", JSONArray(s.excludedFolders)).put("excludedFiles", JSONArray(s.excludedFiles)).put("dismissedLargeFolders", JSONArray(s.dismissedLargeFolders)).put("learningSpeed", s.learningSpeed.key)
      .put("indexPaused", s.indexPaused).put("language", s.language ?: "").put("textSize", s.textSize.id).put("contrast", s.contrast.id).put("modelChoice", s.modelChoice?.id ?: "")
      .put("mcpEnabled", s.mcpEnabled).put("mcpPort", s.mcpPort)
      .put("mcpAllowedFiles", JSONArray(s.mcpAllowedFiles))
      .put("mcpExcludedFolders", JSONArray(s.mcpExcludedFolders))
      .put("mcpExcludedFiles", JSONArray(s.mcpExcludedFiles))
      .put("compactVectors", s.compactVectors)
      .put("speechPack", s.speechPack ?: "")
      .put("cleanExcludedFolders", JSONArray(s.cleanExcludedFolders))
      .put(
        "cleanSimilarThreshold",
        s.cleanSimilarThreshold
          .coerceIn(Settings.MIN_CLEAN_SIMILAR_THRESHOLD, Settings.MAX_CLEAN_SIMILAR_THRESHOLD)
          .toDouble(),
      )
    if (s.mcpAllowedFolders != null) json.put("mcpAllowedFolders", JSONArray(s.mcpAllowedFolders))
    if (s.tourDismissed != null) json.put("tourDismissed", s.tourDismissed)
    part.writeText(json.toString(2))
    OwnerOnlyPermissions.hardenFile(part)
    Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    OwnerOnlyPermissions.hardenFile(file)
  }
}
