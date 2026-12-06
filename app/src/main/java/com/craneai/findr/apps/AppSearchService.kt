package com.craneai.findr.apps

import com.craneai.findr.core.SearchHit
import com.craneai.findr.search.Fusion
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Seam between Android's UI view models (`QuickSearchViewModel`, `SearchViewModel`) and the on-device
 * [AndroidAppCatalog] + [SemanticAppIndex] pair owned by `FindrEngine`.
 */
interface AppSearchService {
  /** Monotonically bumped when cached or newly embedded app vectors become ready (or cleared). */
  val readyGeneration: StateFlow<Int>

  /** True when at least one app embedding vector is loaded and ready for `< 0.2 ms` CSLS semantic search. */
  val semanticReady: Boolean

  /** Stage-1 `< 1 ms` lexical exact/prefix app matching for mixed file+app search. */
  fun searchLexicalMixed(query: String, limit: Int = MIXED_APP_LIMIT): List<AppSearchEntry>

  /**
   * Stage-2 `< 0.2 ms` semantic app matching reusing the engine's already-cached query embedding (zero extra JNI).
   * Always returns empty on Android Go or before the on-device embedding model is installed.
   */
  suspend fun searchSemanticMixed(
    query: String,
    limit: Int = MIXED_APP_LIMIT,
    excludePackageNames: Set<String> = emptySet(),
  ): List<AppSearchEntry>

  companion object {
    const val MIXED_APP_LIMIT = 3

    val NONE: AppSearchService = object : AppSearchService {
      override val readyGeneration: StateFlow<Int> = MutableStateFlow(0)
      override val semanticReady: Boolean = false
      override fun searchLexicalMixed(query: String, limit: Int): List<AppSearchEntry> = emptyList()
      override suspend fun searchSemanticMixed(
        query: String,
        limit: Int,
        excludePackageNames: Set<String>,
      ): List<AppSearchEntry> = emptyList()
    }
  }
}

/** One row in Quick Search's unified blended list (either a launchable app or an indexed file). */
sealed interface QuickDisplayItem {
  val key: String

  data class App(val app: AppSearchEntry) : QuickDisplayItem {
    override val key: String get() = "app:${app.packageName}"
  }

  data class File(val hit: SearchHit) : QuickDisplayItem {
    override val key: String get() = "file:${hit.file.id}"
  }
}

/**
 * Exact Desktop `ControllerQuickSearch.blendAppsAndFiles` blending policy shared by Android Quick Search and Main Search:
 * - Stage-1 exact/prefix lexical app matches ALWAYS stay #1 (`< 1 ms` muscle memory).
 * - If files literally contain every query content word in their filename (e.g. `"meeting notes"` -> `Meeting Notes.pdf`),
 *   those exact-filename files stay ahead of Stage-2 semantic-only app suggestions so file search is never hijacked.
 * - Otherwise (e.g. `"music production"` -> FL Studio Mobile), calibrated semantic app hits surface right at the top.
 */
object AppBlendPolicy {
  fun blendQuickItems(
    lexicalApps: List<AppSearchEntry>,
    semanticApps: List<AppSearchEntry>,
    fileHits: List<SearchHit>,
    query: String,
  ): List<QuickDisplayItem> {
    val lexItems = lexicalApps.map { QuickDisplayItem.App(it) }
    val semItems = semanticApps.map { QuickDisplayItem.App(it) }
    val fileItems = fileHits.map { QuickDisplayItem.File(it) }
    if (lexItems.isEmpty() && semItems.isEmpty()) return fileItems
    if (semItems.isEmpty()) return lexItems + fileItems
    val terms = Fusion.terms(query)
    if (terms.isEmpty() || fileItems.isEmpty()) return lexItems + semItems + fileItems
    val (exactFiles, otherFiles) = fileItems.partition { filenameContainsAllTerms(it.hit.file.name, terms) }
    return if (exactFiles.isEmpty()) {
      lexItems + semItems + fileItems
    } else {
      lexItems + exactFiles + semItems + otherFiles
    }
  }

  /**
   * True when at least one file in [fileHits] literally contains every content word of [query] in its filename stem.
   * Used by Main Search to decide whether Stage-2 semantic-only apps should sit before or after exact-filename files.
   */
  fun hasExactFilenameMatch(fileHits: List<SearchHit>, query: String): Boolean {
    if (fileHits.isEmpty()) return false
    val terms = Fusion.terms(query)
    if (terms.isEmpty()) return false
    return fileHits.any { filenameContainsAllTerms(it.file.name, terms) }
  }

  internal fun filenameContainsAllTerms(fileName: String, terms: List<String>): Boolean {
    val stem = fileName.substringBeforeLast('.', fileName)
    val tokens = Fusion.words(stem)
    if (tokens.isEmpty()) return false
    return terms.all { term -> tokens.any { tok -> tok == term || (term.length >= 3 && tok.startsWith(term)) } }
  }
}
