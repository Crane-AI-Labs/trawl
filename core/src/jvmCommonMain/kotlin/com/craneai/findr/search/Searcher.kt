package com.craneai.findr.search

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FrameMoment
import com.craneai.findr.core.HighlightMarkers
import com.craneai.findr.core.DateParser
import com.craneai.findr.core.DateRange
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.Locator
import com.craneai.findr.core.TranscriptMarks
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SortOrder
import com.craneai.findr.core.sortRanked
import com.craneai.findr.core.SearchHit
import com.craneai.findr.core.SearchResults
import com.craneai.findr.engine.Chunker
import com.craneai.findr.index.Db
import com.craneai.findr.index.Fp16
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.SegmentKind
import com.craneai.findr.index.longOrNull
import com.craneai.findr.lang.ScriptNormalizer

/**
 * Hybrid search over the index: meaning (EmbeddingGemma vectors, scored in memory) fused with words (FTS5), by
 * DigUp's method. See [Fusion] for the arithmetic; this class gathers its inputs.
 *
 *  - Meaning: every vector is scored against the query, put on one per-query scale, and each file keeps its best
 *    segment. The scale is the vectors' own distribution, so "nothing found" needs no tuned threshold.
 *  - Words: FTS5 with Porter stemming over file names, folders, document text and OCR; a word found in no file is
 *    retried as a prefix ("grok" finds "Grok4"), and the share of the query's words each file holds is its coverage.
 *  - Search works on a partial index: with no [queryVector], or before vectors exist, names and words still answer.
 *
 * Safe to call from any thread; each call reads a consistent set of vector rows ([VectorIndex.read]) and uses the
 * store's reader connections, so indexing can run at the same time.
 *
 * @param indexedKinds the kinds the engine currently indexes (settings), so `indexIncomplete` is not stuck true
 *   forever because, say, audio indexing is off
 */
class Searcher(
  private val store: IndexStore,
  private val vectors: VectorIndex,
  private val indexedKinds: () -> Set<FileKind> = { FileKind.entries.toSet() - FileKind.OTHER },
  private val zGate: Double = Fusion.Z_GATE,
  private val wordWeight: Double = Fusion.WORD_WEIGHT,
  /** The quick-look vectors (D2: pictures EmbeddingGemma hasn't understood yet), scored against [search]'s `quickVector`. */
  private val quick: VectorIndex? = null,
  /**
   * The local-language -> English keyword table ([LocalKeywords]: Luganda, Swahili, and the [LocalLanguage]s), read on the first query
   * holding a local grammar word ([LocalLanguages.mayBeLocal]); an English query never reads it. Null: no table, every query as before.
   */
  private val keywords: Lazy<LocalKeywords?>? = null,
) {

  private class Meaning(val z: Double, val segmentId: Long)
  private class WordMatch(val file: Long, val segment: Long, val snippet: String?)
  /**
   * [phrase]: the files with all of the query's words (two or more) side by side in one chunk or OCR text.
   * [prefixOnly]: the files where the last word, typed as a prefix ("toy*"), matched only as the start of a longer word (it reaches "toilet": stemming makes "toy" "toi"),
   * never as a whole word. Empty when the query's last word is not a prefix.
   */
  private class Words(
    val matches: List<WordMatch>, val coverage: Map<Long, Double>, val phrase: Set<Long>, val prefixOnly: Set<Long> = emptySet(),
    /** [named]: the files whose NAME holds all of the query's words (two or more): the best words signal there is. */
    val named: Set<Long> = emptySet(),
    /** [exactCoverage]: share of query terms matched strictly in lossless `fts` (used for minimal-pair tie-breaking). */
    val exactCoverage: Map<Long, Double> = emptyMap(),
    /** True when cross-lingual [LocalKeywords] expansion ran, so translated English plurals keep equal score with native words. */
    val crossLingual: Boolean = false,
    /** Effective number of distinct query patterns scored (accounts for unspaced CJK sentence bigram expansion). */
    val termCount: Int = 0,
    /** Non-glue core content coverage for long/run-on queries (empty for short queries); never forfeits glue words from FTS5/phrase/snippets. */
    val coreCoverage: Map<Long, Double> = emptyMap(),
    /** Number of non-glue core terms scored when [coreCoverage] is active, else 0. */
    val coreTermCount: Int = 0,
  ) {
    companion object { val NONE = Words(emptyList(), emptyMap(), emptySet()) }
  }

  /** 1-slot cache of the last FTS5 words pass so ProgressiveSearch's fused Stage 2 reuses Stage 1's exact words in 0 ms when the index has not changed. */
  private data class WordsCacheKey(
    val rev: Long,
    val query: String,
    val kinds: Set<FileKind>,
    val prefixLast: Boolean,
    val dates: DateRange?,
    val datePhrase: String?,
    val sees: Boolean,
    val maxWordFiles: Int,
    val allowedUriPrefixes: List<String>? = null,
    val excludePrivateBlurred: Boolean = false,
    val extensions: Set<String> = emptySet(),
    val allowedExactUris: Set<String> = emptySet(),
    val excludedUriPrefixes: List<String> = emptyList(),
    val excludedExactUris: Set<String> = emptySet(),
  )
  @Volatile private var lastWords: Pair<WordsCacheKey, Words>? = null

  /**
   * @param prefixLast treat the last word as unfinished ("recei" finds "receipt"), for search-as-you-type
   * @param quickVector the query in the quick-look model's space (null: that modality sits this query out, e.g. a
   *   non-English query, which CLIP's English-only text tower can't read)
   */
  fun search(
    query: String,
    queryVector: FloatArray?,
    filter: KindFilter,
    limit: Int,
    prefixLast: Boolean = false,
    quickVector: FloatArray? = null,
    includeSensitive: Boolean = false,
    /** This query's word weight; the engine passes the one for the query's language ([com.craneai.findr.engine.QueryLanguage]). */
    wordWeight: Double = this.wordWeight,
    /**
     * The sort and the date range. The date range is applied inside the word query and to the meaning rows, before any limit, and
     * never moves the relevance floor (the z-scale still comes from every row). A sort other than [SortOrder.BEST] orders the
     * strong matches among themselves and the weak ones among themselves, so it can never lift a weak match above a strong one.
     */
    view: ResultView = ResultView.DEFAULT,
    /** Optional folder URI prefix allow-list enforced BEFORE FTS5 ranking and BEFORE vector dot-product scoring (MCP scope isolation). */
    allowedUriPrefixes: List<String>? = null,
    /** When true, unconditionally excludes sensitive and private-blurred (`looks_private >= 0.9`) files before scoring and ranking. */
    excludePrivateBlurred: Boolean = false,
    /** Optional lowercase extension allow-list (without leading dot) pushed directly into SQL FTS5 & candidate filtering before LIMIT. */
    extensions: Set<String> = emptySet(),
    /** Optional explicit [FileKind] set overriding `filter.kinds` (e.g. Desktop Photos chip covering IMAGE + SCREENSHOT). */
    kindsOverride: Set<FileKind>? = null,
    /** Optional exact file URIs allowed alongside [allowedUriPrefixes] (MCP granular file sharing). */
    allowedExactUris: Set<String> = emptySet(),
    /** Optional folder URI prefixes explicitly excluded (ALWAYS overrides allow rules). */
    excludedUriPrefixes: List<String> = emptyList(),
    /** Optional exact file URIs explicitly excluded (ALWAYS overrides allow rules). */
    excludedExactUris: Set<String> = emptySet(),
  ): SearchResults {
    val effectiveKinds = kindsOverride ?: filter.kinds
    val started = System.nanoTime()
    var hidden = 0
    fun results(hits: List<SearchHit>, strong: Int) = SearchResults(
      query = query, hits = hits, strongCount = strong,
      tookMs = (System.nanoTime() - started) / 1_000_000,
      indexIncomplete = store.waiting(effectiveKinds.intersect(indexedKinds())) > 0,
      hiddenCount = hidden,
    )
    if (limit <= 0 || effectiveKinds.isEmpty()) return results(emptyList(), 0)
    if (allowedUriPrefixes != null && allowedUriPrefixes.isEmpty() && allowedExactUris.isEmpty()) return results(emptyList(), 0)

    val cleanExts = extensions.mapNotNull { it.trim().trimStart('.').lowercase().takeIf(String::isNotEmpty) }.toSet()
    val rawWordCount = Fusion.words(query).size
    val terms = Fusion.terms(query)
    val hinted = Fusion.kindHints(query)
    val sees = FileKind.VIDEO in hinted
    val dates = view.dates
    // A date read from the query is a filter, except for the files that carry those very words in their name or text: "Church choir
    // schedule Oct 2026.docx" (modified in September) is what "church choir schedule oct 2026" asks for, not something to hide.
    val carriers = if (dates != null && view.datePhrase != null && DateParser.namesCalendarDate(view.datePhrase)) carrying(view.datePhrase) else emptySet()
    val wordsRev = store.changeCount
    val maxWordFiles = limit.coerceIn(MAX_WORD_FILES, MAX_WORD_FILES_CAP)
    val wordsKey = WordsCacheKey(
      wordsRev, query, effectiveKinds, prefixLast, dates, view.datePhrase, sees, maxWordFiles,
      allowedUriPrefixes, excludePrivateBlurred, cleanExts, allowedExactUris, excludedUriPrefixes, excludedExactUris,
    )
    val cachedWords = lastWords
    val found = if (cachedWords != null && cachedWords.first == wordsKey) {
      cachedWords.second
    } else {
      // The table is read only for a query holding a local grammar word (LocalLanguages.mayBeLocal); an English query never reads it.
      val table = if (LocalLanguages.mayBeLocal(query)) keywords?.value else null
      // Another local language (Runyankole, Kinyarwanda, Acholi: LocalKeywords.languageOf), or null: Luganda/Swahili or not local.
      val language = table?.languageOf(query)
      val local = language == null && Fusion.isLocal(query)
      // A Luganda or Swahili query's words as the table reads them (LocalKeywords.words: "ng'ombe" stays one word); another local
      // language's without its grammar words, matching its English words; any other query's as before.
      val computed = if (table != null && language != null) {
        words(
          table.terms(query, language), effectiveKinds, prefixLast, dates, carriers,
          nounClasses = language.bantu, english = { table.english(language, it) }, sees = sees, maxWordFiles = maxWordFiles,
          allowedUriPrefixes = allowedUriPrefixes, excludePrivateBlurred = excludePrivateBlurred, extensions = cleanExts,
          allowedExactUris = allowedExactUris, excludedUriPrefixes = excludedUriPrefixes, excludedExactUris = excludedExactUris,
          rawWordCount = rawWordCount,
        )
      } else {
        val lgsw = if (local) table else null
        words(
          lgsw?.terms(query) ?: terms, effectiveKinds, prefixLast, dates, carriers,
          nounClasses = local, english = lgsw?.let { t -> { t.english(it) } }, sees = sees, maxWordFiles = maxWordFiles,
          allowedUriPrefixes = allowedUriPrefixes, excludePrivateBlurred = excludePrivateBlurred, extensions = cleanExts,
          allowedExactUris = allowedExactUris, excludedUriPrefixes = excludedUriPrefixes, excludedExactUris = excludedExactUris,
          rawWordCount = rawWordCount,
        )
      }
      if (store.changeCount == wordsRev) lastWords = wordsKey to computed
      computed
    }
    val inRange = dates?.let { d -> store.idsInDateRange(d).let { if (carriers.isEmpty()) it else it + carriers } }
    val hasUriScope = allowedUriPrefixes != null || excludedUriPrefixes.isNotEmpty() || excludedExactUris.isNotEmpty()
    val scopedFileIds = if (hasUriScope) {
      store.fileIdsInUriScope(
        allowedUriPrefixes = allowedUriPrefixes,
        allowedExactUris = allowedExactUris,
        excludedUriPrefixes = excludedUriPrefixes,
        excludedExactUris = excludedExactUris,
        includeSensitive = includeSensitive && !excludePrivateBlurred,
        excludePrivateBlurred = excludePrivateBlurred,
      )
    } else null
    val termCount = found.termCount.coerceAtLeast(terms.size)
    val minCov = Fusion.minCoverageFor(termCount)
    val minCoreCov = if (found.coreTermCount > 0) Fusion.minCoverageFor(found.coreTermCount) else 2.0
    val lexicalQualified = HashSet<Long>()
    for ((file, share) in found.coverage) if (share >= minCov) lexicalQualified += file
    for ((file, share) in found.coreCoverage) if (share >= minCoreCov) lexicalQualified += file
    val best = meaning(queryVector, effectiveKinds, quickVector, lexicalQualified, inRange, scopedFileIds)
    val words = found.matches
    val coverage = found.coverage

    // A file qualifies by standing out in meaning (z >= zGate), by covering enough query terms (all terms OR
    // non-glue core content terms on long/run-on queries, without ever forfeiting glue words from FTS5 or phrases),
    // or on long queries (5+ terms) by joint semantic+lexical agreement (z >= 1.5 AND >= 2 distinct query words matched).
    val lookup = Fusion.isLookup(terms)
    val candidates = HashSet<Long>(lexicalQualified)
    for ((file, m) in best) {
      if (m.z >= zGate) {
        candidates += file
      } else if (termCount >= 5 && m.z >= Fusion.JOINT_Z_GATE && (coverage[file] ?: 0.0) * termCount >= 1.999) {
        candidates += file
      }
    }
    if (candidates.isEmpty()) return results(emptyList(), 0)

    val kindOf = store.filesByIds(candidates)   // also drops anything skipped or deleted since the vectors loaded
    // The pending bonus only matters when meaning scoring is actually happening this query (best non-empty: a query
    // vector answered and at least one row got a z) -- that is the only way an already-understood file's weak meaning
    // match could outrank a pending file's words in the first place. A words-only query (no embedding yet, or none
    // asked for) has nothing for a pending file to lose to, so it is left exactly as before: no DB round trip, and
    // the word/phrase arithmetic below is unchanged (SearcherTest pins its exact values with no query vector).
    val pending = if (best.isEmpty()) emptySet() else store.pendingMeaning(candidates.filterTo(HashSet()) { best[it] == null })
    val scored = ArrayList<Pair<Long, Double>>(candidates.size)
    val literal = HashSet<Long>()   // every word of the query, written out in the file (see the promotion below)
    // Apply exact-form minimal-pair tie-breaker (+0.35) only when at least one candidate matched via Layer-2 fold
    // (exactCoverage < coverage) AND candidates actually differ in exactCoverage (maxExact > minExact) on a
    // non-cross-lingual query. Preserves all exact-only & uniform-stem scores while guaranteeing exact forms beat folded forms.
    val hasExactVsFoldCompetition = if (found.crossLingual || candidates.size < 2) {
      false
    } else {
      var hasFolded = false
      var minEx = Double.POSITIVE_INFINITY
      var maxEx = Double.NEGATIVE_INFINITY
      for (f in candidates) {
        val cov = coverage[f] ?: 0.0
        if (cov <= 0.0) continue
        val ex = found.exactCoverage[f] ?: 0.0
        if (ex < cov - 1e-9) hasFolded = true
        if (ex < minEx) minEx = ex
        if (ex > maxEx) maxEx = ex
      }
      hasFolded && maxEx > minEx + 1e-9
    }
    for (file in candidates) {
      val info = kindOf[file] ?: continue
      // Sensitive files (the person's own marks) are dropped here, before the limit, so a page of hits is never short
      // because hidden files took its places. They are counted, so the "N hidden" chip can offer them after unlock.
      if (info.sensitive && !includeSensitive) { hidden++; continue }
      if (excludePrivateBlurred && (info.sensitive || com.craneai.findr.core.PrivateLook.blurs(info.looksPrivate, com.craneai.findr.core.PrivateLook.THRESHOLD))) continue
      if (scopedFileIds != null && file !in scopedFileIds) continue
      if (cleanExts.isNotEmpty()) {
        val dot = info.name.lastIndexOf('.')
        val ext = if (dot > 0 && dot < info.name.lastIndex) info.name.substring(dot + 1).lowercase() else ""
        if (ext !in cleanExts) continue
      }
      val kind = info.kind
      if ((coverage[file] ?: 0.0) >= LITERAL_COVERAGE && file !in found.prefixOnly) literal += file
      val exactBonus = if (hasExactVsFoldCompetition) Fusion.EXACT_FORM_BONUS * (found.exactCoverage[file] ?: 0.0) else 0.0
      val covAll = coverage[file] ?: 0.0
      val effAll = Fusion.effectiveCoverage(covAll, termCount)
      val effCov = if (found.coreTermCount > 0) {
        val effCore = Fusion.effectiveCoverage(found.coreCoverage[file] ?: 0.0, found.coreTermCount)
        // Soft non-penalizing glue coverage: absent fluff never hurts, while present literal words strictly boost rank.
        maxOf(effAll, effCore * 0.90 + effAll * 0.10)
      } else {
        effAll
      }
      scored += file to Fusion.score(
        best[file]?.z, effCov, lookup, kind in hinted, wordWeight, phrase = file in found.phrase, pending = file in pending, named = file in found.named, exactBonus = exactBonus,
      )
    }
    scored.sortWith(compareByDescending<Pair<Long, Double>> { it.second }.thenBy { it.first })
    var strongCount = Fusion.strongCount(scored.map { it.second })
    // A file that holds every word of the query, as written, is never filed under "weaker matches": meaning's z has no ceiling, a
    // literal hit's score has one (about the word weight), so one confident picture match pushed every literal hit below the fold
    // ("toy": toy photos first, the receipt that says "toy" under weaker). The literal hits in the tail move up to just behind the
    // strong ones, in their own order. The strong ones, and so the top of the list, are untouched.
    if (literal.isNotEmpty() && strongCount < scored.size) {
      val tail = scored.subList(strongCount, scored.size).toList()
      val up = tail.filter { it.first in literal }
      if (up.isNotEmpty()) {
        val head = scored.subList(0, strongCount).toList()
        scored.clear(); scored += head; scored += up; scored += tail.filter { it.first !in literal }
        strongCount += up.size
      }
    }
    val strongIds = HashSet<Long>(); for (i in 0 until strongCount) strongIds += scored[i].first
    val top = sortRanked(scored, strongCount, view.sort) { kindOf.getValue(it.first) }.take(limit)

    val keywordOf = HashMap<Long, WordMatch>()
    for (w in words) keywordOf.putIfAbsent(w.file, w)

    // Which segment each hit points at: the best meaning segment if it stands out, else the one the words matched.
    val pointedAt = LinkedHashMap<Long, Long>()
    for ((file, _) in top) {
      val semantic = best[file]
      val keyword = keywordOf[file]
      val useMeaning = semantic != null && (semantic.z >= zGate || keyword == null)
      val segment = if (useMeaning) semantic.segmentId else keyword?.segment
      if (segment != null) pointedAt[file] = segment
    }
    val facts = segmentFacts(pointedAt.values + top.mapNotNull { keywordOf[it.first]?.segment })

    val hits = ArrayList<SearchHit>(top.size)
    for ((file, score) in top) {
      val segment = pointedAt[file] ?: continue
      val info = kindOf[file] ?: continue
      val here = facts[segment] ?: continue
      val keyword = keywordOf[file]
      val semantic = best[file]

      // Quote the matched words only when they come from the segment we point at, so a PDF hit on page 5 never
      // shows page 2's words. A picture's vector has no text of its own and may borrow its OCR words, which
      // describe the same picture; a file name's match is not worth quoting.
      var snippet = keyword?.takeIf { it.segment == segment }?.snippet?.takeIf { HighlightMarkers.hasHighlight(it) }
      if (snippet == null && here.text.isNullOrBlank() && here.locStart == null && HighlightMarkers.hasHighlight(keyword?.snippet) &&
        facts[keyword!!.segment]?.kind != SegmentKind.NAME
      ) snippet = keyword.snippet
      // Layer-2 (`fts_fold`) fallback highlighter (<0.1 ms): when the match came through folded/stemmed forms so
      // `snippet(fts, ...)` produced no highlight markers, highlight the verbatim source token directly.
      val byWords = (coverage[file] ?: 0.0) >= Fusion.MIN_COVERAGE
      if (snippet == null && byWords && here.kind in TEXT_SEGMENTS && !here.text.isNullOrBlank()) {
        snippet = ScriptNormalizer.highlightFallbackSnippet(here.text, terms, prefixLast)
      }
      // A passage found by meaning alone still shows what it says.
      if (snippet == null && here.kind in TEXT_SEGMENTS) snippet = here.text?.let { lead(it, charsBefore(here)) }
      else snippet = tidied(snippet, if (keyword != null && snippet === keyword.snippet) facts[keyword.segment] else here)

      val byMeaning = semantic != null && semantic.z >= zGate
      val reason = when {
        byMeaning && byWords -> MatchReason.BOTH
        byWords -> MatchReason.WORDS
        else -> MatchReason.MEANING
      }
      // When the segment pointed at has no moment (a meaning hit on the "Sounds:" line, which stands for none), the words that matched
      // may still have one: a caption or a spoken phrase. Display only: the score, the order and the reason are decided above.
      val locator = locatorOf(here, keyword?.takeIf { it.segment == segment }?.snippet, terms)
        ?: keyword?.takeIf { it.segment != segment }?.let { k -> facts[k.segment]?.takeIf { it.kind == SegmentKind.OCR || it.kind == SegmentKind.TRANSCRIPT }?.let { locatorOf(it, k.snippet, terms) } }
      hits += SearchHit(info, score, reason, snippet, locator)
    }
    // The strong ones are the first [strongCount] of the full ranking (within the ratio of the top score, plus the literal hits promoted
    // behind them), sorted among themselves by any other sort: that is exactly the hits whose files are in [strongIds].
    return results(hits, hits.count { it.file.id in strongIds })
  }

  // ---- find similar ----------------------------------------------------------------------------------------------

  /**
   * "More like this": the files whose picture vectors sit closest to [fileId]'s own, in one space (see [SimilarSpace]).
   *
   * No query is embedded and no words are used. The seed's stored vectors (a photo has one, a video up to [SIMILAR_SEED_VECTORS]
   * evenly spaced key frames) are each scored against every row of the same space and modality; a file's z is its best over
   * all seed vectors and all its rows (max, which the pre-registered eval kept: the research notes). The z is put
   * on the scale of that same space (a seed vector's cosines against the other pictures), so "nothing is really like this"
   * gives an empty list, with no tuned threshold, exactly as a search that finds nothing does.
   *
   * The seed itself is never offered. The kind filter, the date range, the sort, the hidden-file rule and `indexIncomplete`
   * mean what they mean in [search]. Documents are not offered a seed (a null [SimilarSeed]); nor is a picture that has no
   * picture vector yet.
   *
   * @return the results; `query` is [label] (the seed's name) for the screen to show
   */
  fun similar(
    fileId: Long,
    filter: KindFilter,
    limit: Int,
    includeSensitive: Boolean = false,
    view: ResultView = ResultView.DEFAULT,
    label: String = "",
    /** When true, accepts any EmbeddingGemma modality (text, image, audio, sound) as seed and matches across all modalities allowed by [filter]. */
    crossModal: Boolean = false,
    /** Optional folder URI prefix allow-list enforced BEFORE vector dot-product scoring (MCP scope isolation). */
    allowedUriPrefixes: List<String>? = null,
    /** When true, unconditionally excludes sensitive and private-blurred files before scoring. */
    excludePrivateBlurred: Boolean = false,
    /** Optional exact file URIs allowed alongside [allowedUriPrefixes]. */
    allowedExactUris: Set<String> = emptySet(),
    /** Optional folder URI prefixes explicitly excluded (ALWAYS overrides allow rules). */
    excludedUriPrefixes: List<String> = emptyList(),
    /** Optional exact file URIs explicitly excluded (ALWAYS overrides allow rules). */
    excludedExactUris: Set<String> = emptySet(),
    /** The seed's quick-look vector, made on demand (the image tower, ~0.1 s): called at most once, and only when [similarSeed] needs it. */
    quickSeed: (() -> FloatArray?)? = null,
  ): SearchResults {
    val started = System.nanoTime()
    var hidden = 0
    fun results(hits: List<SearchHit>, strong: Int) = SearchResults(
      query = label, hits = hits, strongCount = strong, tookMs = (System.nanoTime() - started) / 1_000_000,
      indexIncomplete = store.waiting(filter.kinds.intersect(indexedKinds())) > 0, hiddenCount = hidden,
    )
    if (limit <= 0) return results(emptyList(), 0)
    if (allowedUriPrefixes != null && allowedUriPrefixes.isEmpty() && allowedExactUris.isEmpty()) return results(emptyList(), 0)
    val seedFile = store.fileById(fileId) ?: return results(emptyList(), 0)
    // A hidden seed (the lock closed after its result was drawn) must not draw out its neighbours.
    if (seedFile.sensitive && !includeSensitive) return results(emptyList(), 0)
    if (excludePrivateBlurred && (seedFile.sensitive || com.craneai.findr.core.PrivateLook.blurs(seedFile.looksPrivate, com.craneai.findr.core.PrivateLook.THRESHOLD))) {
      return results(emptyList(), 0)
    }
    val hasUriScope = allowedUriPrefixes != null || excludedUriPrefixes.isNotEmpty() || excludedExactUris.isNotEmpty()
    val scopedFileIds = if (hasUriScope) {
      store.fileIdsInUriScope(
        allowedUriPrefixes = allowedUriPrefixes,
        allowedExactUris = allowedExactUris,
        excludedUriPrefixes = excludedUriPrefixes,
        excludedExactUris = excludedExactUris,
        includeSensitive = includeSensitive && !excludePrivateBlurred,
        excludePrivateBlurred = excludePrivateBlurred,
      )
    } else null
    if (scopedFileIds != null && (fileId !in scopedFileIds || scopedFileIds.size <= 1)) return results(emptyList(), 0)
    val seed = similarSeed(fileId, crossModal = crossModal, quickSeed = quickSeed) ?: return results(emptyList(), 0)

    val index = seed.space.index(vectors, quick) ?: return results(emptyList(), 0)
    val allowed = BooleanArray(FileKind.entries.size).also { a -> filter.kinds.forEach { a[it.ordinal] = true } }
    val inRange = view.dates?.let { store.idsInDateRange(it) }
    val best = HashMap<Long, Meaning>()
    fun offer(file: Long, z: Double, segment: Long) {
      if (file == fileId) return
      if (inRange != null && file !in inRange) return
      if (scopedFileIds != null && file !in scopedFileIds) return
      val current = best[file]
      if (current == null || z > current.z) best[file] = Meaning(z, segment)
    }
    index.read {
      val only = if (crossModal && seed.space == SimilarSpace.EMBEDDING_GEMMA) -1 else seed.space.modality.ordinal
      for (vector in seed.vectors) {
        if (scopedFileIds != null) {
          exactSimilarScoped(index, vector, allowed, only, fileId, scopedFileIds, ::offer)
        } else if (index === vectors && inRange == null && vectors.twoStageApplies()) {
          twoStageMeaning(vector, allowed, emptySet(), ::offer, only = only, skip = fileId, isSimilar = true)
        } else {
          exactSimilar(index, vector, allowed, only, fileId, ::offer)
        }
      }
    }

    val candidates = best.filterValues { it.z >= zGate }.keys
    if (candidates.isEmpty()) return results(emptyList(), 0)
    val kindOf = store.filesByIds(candidates)   // also drops anything skipped or deleted since the vectors loaded
    val scored = ArrayList<Pair<Long, Double>>(candidates.size)
    for (file in candidates) {
      val info = kindOf[file] ?: continue
      if (info.sensitive && !includeSensitive) { hidden++; continue }
      if (excludePrivateBlurred && (info.sensitive || com.craneai.findr.core.PrivateLook.blurs(info.looksPrivate, com.craneai.findr.core.PrivateLook.THRESHOLD))) continue
      if (scopedFileIds != null && file !in scopedFileIds) continue
      scored += file to best.getValue(file).z
    }
    scored.sortWith(compareByDescending<Pair<Long, Double>> { it.second }.thenBy { it.first })
    val strongCount = Fusion.strongCount(scored.map { it.second })
    val top = sortRanked(scored, strongCount, view.sort) { kindOf.getValue(it.first) }.take(limit)
    val facts = segmentFacts(top.mapNotNull { best[it.first]?.segmentId })
    val hits = top.mapNotNull { (file, score) ->
      val info = kindOf[file] ?: return@mapNotNull null
      SearchHit(info, score, MatchReason.MEANING, null, best[file]?.segmentId?.let { facts[it] }?.let { locatorOf(it, null, emptyList()) })
    }
    return results(hits, if (view.sort == SortOrder.BEST) Fusion.strongCount(hits.map { it.score }) else minOf(strongCount, hits.size))
  }

  /** The exact scan for [similar]: every row of [index] scored, using symmetric Mean-Centered + CSLS when anisotropic (`>= 64` rows & `||μ|| >= 0.30`). */
  private fun exactSimilar(
    index: VectorIndex, vector: FloatArray, allowed: BooleanArray, only: Int, skip: Long, offer: (Long, Double, Long) -> Unit,
  ) {
    val rows = (0 until index.size).filter { (only < 0 || index.modalityOrdinal(it) == only) && index.fileId(it) != skip }.toIntArray()
    if (rows.isEmpty()) return
    val hubModel = index.hubnessModel()
    if (hubModel.anyActiveFor(only)) {
      val seedCenteredByMod = buildSeedCenteredByMod(vector, hubModel.banks)
      if (rows.size <= HUBNESS_EXACT_ALL_LIMIT) {
        val rawScores = index.scoresAt(vector, rows)
        val adj = index.computeCenteredCslsScores(rows, seedCenteredByMod, hubModel.banks, HUBNESS_SIMILAR_ALPHA, rawScores)
        val mods = IntArray(rows.size) { if (only < 0) index.modalityOrdinal(rows[it]) else only }
        val z = Fusion.meaning(
          adj, mods, BooleanArray(rows.size) { !index.isLate(rows[it]) }, BooleanArray(rows.size) { index.isStale(rows[it]) },
        )
        for (i in rows.indices) {
          val row = rows[i]
          if (allowed[index.kindOrdinal(row)]) offer(index.fileId(row), z[i], index.segmentId(row))
        }
        return
      }
      // Larger exact-mode index (513..19,999 rows): score scale sample + Top-HUBNESS_RERANK_K candidates per modality.
      val scale = estimateSimilarHubnessScale(index, vector, seedCenteredByMod, hubModel, only, skip)
      val stageVec = if (only >= 0) (seedCenteredByMod[only] ?: vector) else vector
      val rough = index.scores(stageVec)
      val groups = Modality.entries.size
      val tops = Array(groups) { TopK(HUBNESS_RERANK_K) }
      for (row in rows) {
        if (!allowed[index.kindOrdinal(row)]) continue
        tops[index.modalityOrdinal(row)].offer(row, rough[row])
      }
      val candList = ArrayList<Int>()
      for (g in 0 until groups) for (r in tops[g].rows()) candList += r
      if (candList.isEmpty()) return
      val candRows = candList.toIntArray().also { it.sort() }
      val fallback = index.scoresAt(vector, candRows)
      val adj = index.computeCenteredCslsScores(candRows, seedCenteredByMod, hubModel.banks, HUBNESS_SIMILAR_ALPHA, fallback)
      for (i in candRows.indices) {
        val row = candRows[i]
        val mod = if (only < 0) index.modalityOrdinal(row) else only
        offer(index.fileId(row), scale.z(adj[i], mod), index.segmentId(row))
      }
      return
    }
    val scores = index.scores(vector)
    val sub = FloatArray(rows.size) { scores[rows[it]] }
    val mods = IntArray(rows.size) { if (only < 0) index.modalityOrdinal(rows[it]) else only }
    val z = Fusion.meaning(
      sub, mods, BooleanArray(rows.size) { !index.isLate(rows[it]) }, BooleanArray(rows.size) { index.isStale(rows[it]) },
    )
    for (i in rows.indices) {
      val row = rows[i]
      if (allowed[index.kindOrdinal(row)]) offer(index.fileId(row), z[i], index.segmentId(row))
    }
  }

  /** Pre-filtered [similar] scan: resolves only rows belonging to [scopedFileIds] BEFORE vector dot-product scoring (zero dot products or stats from disallowed folders). */
  private fun exactSimilarScoped(
    index: VectorIndex,
    vector: FloatArray,
    allowed: BooleanArray,
    only: Int,
    skip: Long,
    scopedFileIds: Set<Long>,
    offer: (Long, Double, Long) -> Unit,
  ) {
    val scopedIds = scopedFileIds.toLongArray().also { it.sort() }
    val rawRows = index.rowsOfFiles(scopedIds)
    val rows = rawRows.filter { (only < 0 || index.modalityOrdinal(it) == only) && index.fileId(it) != skip }.toIntArray()
    if (rows.isEmpty()) return
    val scopedBanks = index.buildScopedHubnessBanks(rows)
    val anyActive = if (only >= 0) scopedBanks[only] != null else scopedBanks.any { it != null }
    val sub = if (anyActive) {
      val seedCenteredByMod = buildSeedCenteredByMod(vector, scopedBanks)
      if (rows.size <= HUBNESS_EXACT_ALL_LIMIT) {
        val raw = index.scoresAt(vector, rows)
        index.computeCenteredCslsScores(rows, seedCenteredByMod, scopedBanks, HUBNESS_SIMILAR_ALPHA, raw)
      } else {
        val groups = Modality.entries.size
        val sampleIdx = ArrayList<Int>()
        val perModCount = IntArray(groups)
        for (i in rows.indices) if (!index.isLate(rows[i])) perModCount[index.modalityOrdinal(rows[i])]++
        val seen = IntArray(groups)
        for (i in rows.indices) {
          if (index.isLate(rows[i])) continue
          val m = index.modalityOrdinal(rows[i])
          val tot = perModCount[m]
          val cap = minOf(tot, VectorIndex.HUBNESS_SCALE_SAMPLE)
          val s = seen[m]
          if (cap > 0 && (s + 1).toLong() * cap / tot > s.toLong() * cap / tot) sampleIdx += i
          seen[m] = s + 1
        }
        val sampleRows = IntArray(sampleIdx.size) { rows[sampleIdx[it]] }
        val sampleMods = IntArray(sampleIdx.size) { if (only < 0) index.modalityOrdinal(sampleRows[it]) else only }
        val sampleFallback = index.scoresAt(vector, sampleRows)
        val sampleAdj = index.computeCenteredCslsScores(sampleRows, seedCenteredByMod, scopedBanks, HUBNESS_SIMILAR_ALPHA, sampleFallback)
        val scale = Fusion.estimateScale(sampleAdj, sampleMods, perModCount)
        val stageVec = if (only >= 0) (seedCenteredByMod[only] ?: vector) else vector
        val rough = index.scoresAt(stageVec, rows)
        val tops = Array(groups) { TopK(HUBNESS_RERANK_K) }
        for (i in rows.indices) {
          val row = rows[i]
          if (!allowed[index.kindOrdinal(row)]) continue
          tops[index.modalityOrdinal(row)].offer(row, rough[i])
        }
        val candList = ArrayList<Int>()
        for (g in 0 until groups) for (r in tops[g].rows()) candList += r
        val candRows = candList.toIntArray().also { it.sort() }
        val candFallback = index.scoresAt(vector, candRows)
        val candAdj = index.computeCenteredCslsScores(candRows, seedCenteredByMod, scopedBanks, HUBNESS_SIMILAR_ALPHA, candFallback)
        for (i in candRows.indices) {
          val row = candRows[i]
          val mod = if (only < 0) index.modalityOrdinal(row) else only
          offer(index.fileId(row), scale.z(candAdj[i], mod), index.segmentId(row))
        }
        return
      }
    } else {
      index.scoresAt(vector, rows)
    }
    val mods = IntArray(rows.size) { if (only < 0) index.modalityOrdinal(rows[it]) else only }
    val z = Fusion.meaning(
      sub, mods, BooleanArray(rows.size) { !index.isLate(rows[it]) }, BooleanArray(rows.size) { index.isStale(rows[it]) },
    )
    for (i in rows.indices) {
      val row = rows[i]
      if (allowed[index.kindOrdinal(row)]) offer(index.fileId(row), z[i], index.segmentId(row))
    }
  }

  /** Which vector space a seed is searched in. Never both: EmbeddingGemma's and the quick-look model's cosines are not comparable. */
  enum class SimilarSpace(val modality: Modality) {
    /** EmbeddingGemma picture vectors (a photo, a screenshot, a video's key frames in the full profile). */
    EMBEDDING_GEMMA(Modality.IMAGE),
    /** The quick-look (TinyCLIP) vectors: pictures, and video frames in the lite profile, EmbeddingGemma has not understood. */
    QUICK_LOOK(Modality.CLIP);

    fun index(eg: VectorIndex, quick: VectorIndex?): VectorIndex? = if (this == EMBEDDING_GEMMA) eg else quick
  }

  /** A seed's vectors, all of one [space], at most [SIMILAR_SEED_VECTORS] of them evenly spaced in segment order. */
  class SimilarSeed(val space: SimilarSpace, val vectors: List<FloatArray>, val embedded: Boolean = false)

  /**
   * Whether EmbeddingGemma has understood too few pictures for its space to answer "find similar": fewer picture rows than the
   * quick-look space holds, i.e. under half of the pictures understood. (EmbeddingGemma's row replaces a file's quick-look row,
   * so while the index is half built the two spaces split the pictures between them, and an understood seed finds almost
   * nothing in a nearly empty space: on the Infinix, 7 to 11 EmbeddingGemma rows against 3.4 thousand quick-look ones.)
   * A small library that is fully understood has no quick-look rows left and so stays in its own space, however few rows.
   */
  fun egSparse(): Boolean {
    val quickRows = quick?.size ?: return false
    if (quickRows == 0) return false
    val image = Modality.IMAGE.ordinal
    val egRows = vectors.read { (0 until vectors.size).count { vectors.modalityOrdinal(it) == image } }
    return egRows < quickRows
  }

  /**
   * Reads [fileId]'s stored vectors and picks its space: EmbeddingGemma picture vectors if it has any and that space is not
   * [egSparse]; otherwise the quick-look space, with the seed's stored quick-look vector, or one made by [quickSeed]
   * (once, on demand) if it has none. A seed is never searched in two spaces. Null when no usable vector exists.
   */
  fun similarSeed(fileId: Long, crossModal: Boolean = false, quickSeed: (() -> FloatArray?)? = null): SimilarSeed? {
    val egBlobs = ArrayList<ByteArray>()
    val egOtherBlobs = ArrayList<ByteArray>()
    val quickBlobs = ArrayList<ByteArray>()
    store.forEachVectorOfFile(fileId) { _, _, _, modality, _, blob ->
      when {
        modality == Modality.IMAGE && blob.size == vectors.dim * 2 -> egBlobs += blob
        crossModal && modality in vectors.holds && blob.size == vectors.dim * 2 -> egOtherBlobs += blob
        modality == Modality.CLIP && quick != null && blob.size == quick.dim * 2 -> quickBlobs += blob
      }
    }
    fun pick(blobs: List<ByteArray>): List<FloatArray> {
      val n = blobs.size
      val take = minOf(n, SIMILAR_SEED_VECTORS)
      // evenly spaced across the file, the first and the last included (a video's key frames come in time order)
      return (0 until take).map { i -> Fp16.blobToFloats(blobs[if (take == 1) 0 else (i.toLong() * (n - 1) / (take - 1)).toInt()]) }
    }
    val chosenEg = if (egBlobs.isNotEmpty()) egBlobs else egOtherBlobs
    val useQuick = quick != null && (chosenEg.isEmpty() || (egBlobs.isNotEmpty() && egSparse()))
    if (!useQuick) return if (chosenEg.isNotEmpty()) SimilarSeed(SimilarSpace.EMBEDDING_GEMMA, pick(chosenEg)) else null
    if (quickBlobs.isNotEmpty()) return SimilarSeed(SimilarSpace.QUICK_LOOK, pick(quickBlobs))
    val made = quickSeed?.invoke()?.takeIf { it.size == quick.dim }
    return when {
      made != null -> SimilarSeed(SimilarSpace.QUICK_LOOK, listOf(made), embedded = true)
      chosenEg.isNotEmpty() -> SimilarSeed(SimilarSpace.EMBEDDING_GEMMA, pick(chosenEg))   // no quick vector to be had: the sparse space still answers
      else -> null
    }
  }

  // ---- meaning ---------------------------------------------------------------------------------------------------

  /**
   * Each allowed file's best segment, by z on this query's scale (empty when there is no usable query vector).
   *
   * EmbeddingGemma's rows are scored against [queryVector] and the quick-look rows against [quickVector], each in its own
   * space. EmbeddingGemma's rows get exactly the z they would get with no quick-look pass (their own [Fusion.meaning]), so
   * documents, videos and everything already understood score as before. The quick-look rows get their z from one
   * [Fusion.meaning] over all rows, where they are a modality of their own (centred on their own mean, one shared deviation).
   * This `split` mode beat the plain shared scale in the half-done states (eval-en + 1,000 COCO photos: overall r@1 0.81 vs
   * 0.78 at half done, photos 0.68 vs 0.57) and tied it elsewhere except CLIP-only photos (0.63 vs 0.69); the research notes.
   */
  private fun meaning(
    queryVector: FloatArray?, allowedKinds: Set<FileKind>, quickVector: FloatArray?, wordFiles: Set<Long>,
    /** With a date range: the ids of the files inside it. Rows of other files are scored (the scale needs them) but not offered. */
    inRange: Set<Long>? = null,
    /** Optional pre-filtered allowed file IDs: when non-null, ONLY rows belonging to these files are dot-producted and scaled. */
    scopedFileIds: Set<Long>? = null,
  ): Map<Long, Meaning> {
    val eg = queryVector?.takeIf { it.size == vectors.dim }
    val qi = quick?.takeIf { quickVector != null && quickVector.size == it.dim }
    if (eg == null && qi == null) return emptyMap()
    if (scopedFileIds != null && scopedFileIds.isEmpty()) return emptyMap()
    val allowed = BooleanArray(FileKind.entries.size).also { a -> allowedKinds.forEach { a[it.ordinal] = true } }
    val best = HashMap<Long, Meaning>()
    fun offer(file: Long, z: Double, segment: Long) {
      if (inRange != null && file !in inRange) return
      if (scopedFileIds != null && file !in scopedFileIds) return
      val current = best[file]
      if (current == null || z > current.z) best[file] = Meaning(z, segment)
    }
    vectors.read {
      withQuick(qi) {
        if (scopedFileIds != null) {
          // Pre-filter vector rows (EmbeddingGemma AND Quick-Look CLIP) BEFORE any dot-product computation.
          val sortedIds = scopedFileIds.toLongArray().also { it.sort() }
          val egRows = if (eg != null) vectors.rowsOfFiles(sortedIds) else IntArray(0)
          val n = egRows.size
          var quickRows = IntArray(0)
          var quickScores = FloatArray(0)
          if (qi != null && qi.size > 0) {
            val covered = HashSet<Long>(n * 2)
            val image = Modality.IMAGE.ordinal
            for (i in 0 until n) {
              val row = egRows[i]
              if (vectors.modalityOrdinal(row) == image) covered += vectors.fileId(row)
            }
            quickRows = qi.rowsOfFiles(sortedIds).filter { qi.fileId(it) !in covered }.toIntArray()
            if (quickRows.isNotEmpty()) quickScores = qi.scoresAt(quickVector!!, quickRows)
          }
          val m = quickRows.size
          if (n + m == 0) return@withQuick
          val egScores = if (n > 0) vectors.scoresAt(eg!!, egRows) else FloatArray(0)
          if (n > 0 && vectors.isQuantized) rescoreTopFp16Rows(eg!!, egRows, egScores, allowed, -1, -1L)
          if (n > 0) {
            val scopedBanks = vectors.buildScopedHubnessBanks(egRows)
            if (scopedBanks.any { it != null }) {
              applySearchHubnessToSubset(egRows, egScores, scopedBanks, allowed, wordFiles)
            }
          }
          val scores = FloatArray(n + m)
          val modality = IntArray(n + m)
          val setsScale = BooleanArray(n + m)
          val stale = BooleanArray(n + m)
          for (i in 0 until n) {
            val row = egRows[i]
            scores[i] = egScores[i]; modality[i] = vectors.modalityOrdinal(row)
            stale[i] = vectors.isStale(row); setsScale[i] = !vectors.isLate(row)
          }
          for (j in 0 until m) {
            val row = quickRows[j]
            scores[n + j] = quickScores[j]; modality[n + j] = qi!!.modalityOrdinal(row); setsScale[n + j] = true
          }
          val zEg = if (m == 0) Fusion.meaning(scores, modality, setsScale, stale)
            else if (n == 0) DoubleArray(0)
            else Fusion.meaning(scores.copyOf(n), modality.copyOf(n), setsScale.copyOf(n), stale.copyOf(n))
          val zAll = if (m == 0) zEg else Fusion.meaning(scores, modality, setsScale, stale)
          for (i in 0 until n) {
            val row = egRows[i]
            if (allowed[vectors.kindOrdinal(row)]) offer(vectors.fileId(row), zEg[i], vectors.segmentId(row))
          }
          for (j in 0 until m) {
            val row = quickRows[j]
            if (allowed[qi!!.kindOrdinal(row)]) offer(qi.fileId(row), zAll[n + j], qi.segmentId(row))
          }
          return@withQuick
        }
        val n = if (eg != null) vectors.size else 0
        // Quick rows of files EmbeddingGemma has picture vectors for are left out: its vectors supersede (normally the quick
        // row was already dropped when the file was understood; this keeps the end state EmbeddingGemma's even if one lingers).
        // Only picture vectors count: in the lite profile a picture's text (OCR) has EmbeddingGemma vectors beside its quick one.
        var quickRows = IntArray(0)
        var quickScores = FloatArray(0)
        if (qi != null && qi.size > 0) {
          val covered = HashSet<Long>(n * 2)
          val image = Modality.IMAGE.ordinal
          for (row in 0 until n) if (vectors.modalityOrdinal(row) == image) covered += vectors.fileId(row)
          quickScores = qi.scores(quickVector!!)
          quickRows = (0 until qi.size).filter { qi.fileId(it) !in covered }.toIntArray()
        }
        val m = quickRows.size
        if (n + m == 0) return@withQuick
        // A big index with nothing from the quick-look pass to add is scanned in two stages (see [twoStageMeaning]); every other
        // case, and every index below the size threshold, takes the exact path below, unchanged.
        // A date range takes the exact path too: the first pass keeps the best rows of the whole index, and the files in range may not be among them.
        if (m == 0 && inRange == null && vectors.twoStageApplies()) { twoStageMeaning(eg!!, allowed, wordFiles, ::offer); return@withQuick }
        val egScores = if (n > 0) vectors.scores(eg!!) else FloatArray(0)
        if (n > 0 && vectors.isQuantized) {
          rescoreTopFp16Full(eg!!, egScores, allowed)
        }
        val hubModel = if (n > 0) vectors.hubnessModel() else null
        if (n > 0 && hubModel != null && hubModel.anyActive) {
          applySearchHubnessToFull(egScores, hubModel, allowed, wordFiles)
        }
        val scores = FloatArray(n + m)
        val modality = IntArray(n + m)
        val setsScale = BooleanArray(n + m)
        val stale = BooleanArray(n + m)
        for (row in 0 until n) {
          scores[row] = egScores[row]; modality[row] = vectors.modalityOrdinal(row)
          stale[row] = vectors.isStale(row); setsScale[row] = !vectors.isLate(row)
        }
        for (j in 0 until m) {
          scores[n + j] = quickScores[quickRows[j]]; modality[n + j] = qi!!.modalityOrdinal(quickRows[j]); setsScale[n + j] = true
        }
        // EmbeddingGemma's rows on their own scale (unchanged by the quick-look pass); quick rows on the shared one.
        val zEg = if (m == 0) Fusion.meaning(scores, modality, setsScale, stale)
          else Fusion.meaning(scores.copyOf(n), modality.copyOf(n), setsScale.copyOf(n), stale.copyOf(n))
        val zAll = if (m == 0) zEg else Fusion.meaning(scores, modality, setsScale, stale)
        for (row in 0 until n) if (allowed[vectors.kindOrdinal(row)]) offer(vectors.fileId(row), zEg[row], vectors.segmentId(row))
        for (j in 0 until m) {
          val row = quickRows[j]
          if (allowed[qi!!.kindOrdinal(row)]) offer(qi.fileId(row), zAll[n + j], qi.segmentId(row))
        }
      }
    }
    return best
  }

  /**
   * [meaning]'s EmbeddingGemma half without scoring every row at full width (the caller holds the vectors' read lock).
   *
   * The candidates are the best rows of a cheap first pass ([VectorIndex.stageCandidates]) plus the rows of the files the words
   * found (those files' meaning enters their score even below the gate); they are scored exactly. The z-scale, which the exact path
   * takes from all rows, is estimated from [TwoStage.scaleSample] exactly scored scale rows per modality, evenly spaced
   * ([Fusion.estimateScale]). A row outside the candidates is simply not offered: it would have ranked below them.
   */
  private fun twoStageMeaning(
    eg: FloatArray, allowed: BooleanArray, wordFiles: Set<Long>, offer: (Long, Double, Long) -> Unit,
    /** Find-similar: score only rows of this modality (ordinal) and leave out the seed's own rows, scale included. */
    only: Int = -1, skip: Long = -1L,
    /** When true (`Searcher.similar`), uses symmetric Mean-Centered + CSLS on anisotropic modalities. */
    isSimilar: Boolean = false,
  ) {
    val hubModel = vectors.hubnessModel()
    if (isSimilar && hubModel.anyActiveFor(only)) {
      val seedCenteredByMod = buildSeedCenteredByMod(eg, hubModel.banks)
      val scale = estimateSimilarHubnessScale(vectors, eg, seedCenteredByMod, hubModel, only, skip)
      val stageQuery = if (only >= 0) (seedCenteredByMod[only] ?: eg) else eg
      val rows = vectors.stageCandidates(stageQuery, allowed)
      if (rows.isEmpty()) return
      val rawScores = vectors.scoresAt(eg, rows)
      if (vectors.isQuantized) {
        rescoreTopFp16Rows(eg, rows, rawScores, allowed, only, skip)
      }
      val groups = Modality.entries.size
      val tops = Array(groups) { TopK(HUBNESS_RERANK_K) }
      val stageRough = if (stageQuery === eg) rawScores else vectors.scoresAt(stageQuery, rows)
      for (i in rows.indices) {
        val row = rows[i]
        val mod = vectors.modalityOrdinal(row)
        if ((only >= 0 && mod != only) || (skip >= 0 && vectors.fileId(row) == skip)) continue
        if (!allowed[vectors.kindOrdinal(row)]) continue
        tops[mod].offer(i, stageRough[i])
      }
      val pickPosList = ArrayList<Int>()
      for (g in 0 until groups) for (pos in tops[g].rows()) pickPosList += pos
      val pickPos = pickPosList.toIntArray()
      val pickRows = IntArray(pickPos.size) { rows[pickPos[it]] }
      val pickFallback = FloatArray(pickPos.size) { rawScores[pickPos[it]] }
      val adj = vectors.computeCenteredCslsScores(pickRows, seedCenteredByMod, hubModel.banks, HUBNESS_SIMILAR_ALPHA, pickFallback)
      for (j in pickPos.indices) {
        val row = pickRows[j]
        val mod = vectors.modalityOrdinal(row)
        offer(vectors.fileId(row), scale.z(adj[j], mod), vectors.segmentId(row))
      }
      return
    }

    if (!isSimilar && hubModel.anyActiveFor(only)) {
      val sampleRows = hubModel.sampleRows
      val sampleMods = hubModel.sampleModalities
      val sampleScores = vectors.scoresAt(eg, sampleRows)
      for (i in sampleRows.indices) {
        if (hubModel.bank(sampleMods[i]) != null) {
          sampleScores[i] -= HUBNESS_SEARCH_ALPHA * hubModel.sampleRawHubness[i]
        }
      }
      val scale = Fusion.estimateScale(sampleScores, sampleMods, hubModel.groupRows)

      val staged = vectors.stageCandidates(eg, allowed)
      val ofWords = vectors.rowsOfFiles(wordFiles.toLongArray().also { it.sort() })
      val rows = mergeSorted(staged, ofWords)
      val scores = vectors.scoresAt(eg, rows)
      if (vectors.isQuantized && rows.isNotEmpty()) {
        rescoreTopFp16Rows(eg, rows, scores, allowed, only, skip)
      }
      if (rows.isNotEmpty()) {
        applySearchHubnessToCandidates(rows, scores, hubModel.banks, allowed, wordFiles, only, skip)
      }
      for (i in rows.indices) {
        val row = rows[i]
        val mod = vectors.modalityOrdinal(row)
        if ((only >= 0 && mod != only) || (skip >= 0 && vectors.fileId(row) == skip)) continue
        if (allowed[vectors.kindOrdinal(row)]) offer(vectors.fileId(row), scale.z(scores[i], mod), vectors.segmentId(row))
      }
      return
    }

    val ss = vectors.scaleSample(only, skip)
    val sampleScores = vectors.scoresAt(eg, ss.pickedRows)
    val scale = Fusion.estimateScale(sampleScores, ss.pickedModalities, ss.groupRows)

    val staged = vectors.stageCandidates(eg, allowed)
    val ofWords = vectors.rowsOfFiles(wordFiles.toLongArray().also { it.sort() })
    val rows = mergeSorted(staged, ofWords)
    val scores = vectors.scoresAt(eg, rows)
    if (vectors.isQuantized && rows.isNotEmpty()) {
      rescoreTopFp16Rows(eg, rows, scores, allowed, only, skip)
    }
    for (i in rows.indices) {
      val row = rows[i]
      val m = vectors.modalityOrdinal(row)
      if ((only >= 0 && m != only) || (skip >= 0L && vectors.fileId(row) == skip)) continue
      if (allowed[vectors.kindOrdinal(row)]) offer(vectors.fileId(row), scale.z(scores[i], m), vectors.segmentId(row))
    }
  }

  private fun buildSeedCenteredByMod(seedVec: FloatArray, banks: Array<VectorIndex.HubnessBank?>): Array<FloatArray?> {
    val qUnit = normaliseQuery(seedVec)
    return Array(banks.size) { m -> banks[m]?.center(qUnit) }
  }

  private fun estimateSimilarHubnessScale(
    index: VectorIndex,
    seedVec: FloatArray,
    seedCenteredByMod: Array<FloatArray?>,
    hubModel: VectorIndex.HubnessModel,
    only: Int,
    skip: Long,
  ): Fusion.Scale {
    val keptIdx = ArrayList<Int>(hubModel.sampleRows.size)
    for (i in hubModel.sampleRows.indices) {
      val row = hubModel.sampleRows[i]
      val m = hubModel.sampleModalities[i]
      if (only >= 0 && m != only) continue
      if (skip >= 0 && index.fileId(row) == skip) continue
      keptIdx += i
    }
    val sRows = IntArray(keptIdx.size) { hubModel.sampleRows[keptIdx[it]] }
    val sMods = IntArray(keptIdx.size) { hubModel.sampleModalities[keptIdx[it]] }
    val sVecs = index.readFloatVectors(sRows)
    val sRaw = index.scoresAt(seedVec, sRows)
    val sScores = FloatArray(keptIdx.size) { idx ->
      val m = sMods[idx]
      val bank = hubModel.bank(m)
      val qCentered = seedCenteredByMod[m]
      if (bank != null && qCentered != null) {
        val vCentered = bank.center(sVecs, idx * index.dim)
        if (vCentered != null) {
          val c = VectorIndex.dotUnrolled(qCentered, 0, vCentered, 0, index.dim)
          c - HUBNESS_SIMILAR_ALPHA * hubModel.sampleCenteredHubness[keptIdx[idx]]
        } else {
          sRaw[idx]
        }
      } else {
        sRaw[idx]
      }
    }
    val groupRows = if (only >= 0) {
      IntArray(hubModel.groupRows.size) { g -> if (g == only) hubModel.groupRows[g] else 0 }
    } else {
      hubModel.groupRows
    }
    return Fusion.estimateScale(sScores, sMods, groupRows)
  }

  /** Diagnostic/test hook: exact hubness row count passed to `computeRawHubness` on the most recent search. */
  @Volatile internal var lastExactHubnessRowCount: Int = 0

  /**
   * Applies exact `r_doc` hubness tax to Top-[HUBNESS_RERANK_K] semantic candidates plus Top-[HUBNESS_RERANK_K]
   * keyword-matched (`wordFiles`) candidates per active modality, and baseline tax to remaining rows.
   * Strictly bounds `exactCount <= groups * 2 * HUBNESS_RERANK_K` so common-word queries never explode.
   */
  private fun applySearchHubnessToCandidates(
    rows: IntArray,
    scores: FloatArray,
    banks: Array<VectorIndex.HubnessBank?>,
    allowed: BooleanArray,
    wordFiles: Set<Long>,
    only: Int,
    skip: Long,
  ) {
    val groups = Modality.entries.size
    val tops = Array(groups) { TopK(HUBNESS_RERANK_K) }
    val wordTops = if (wordFiles.isNotEmpty()) Array(groups) { TopK(HUBNESS_RERANK_K) } else null
    val exactPos = BooleanArray(rows.size)
    for (i in rows.indices) {
      val row = rows[i]
      val mod = vectors.modalityOrdinal(row)
      if (banks[mod] == null) continue
      if ((only >= 0 && mod != only) || (skip >= 0 && vectors.fileId(row) == skip)) continue
      if (!allowed[vectors.kindOrdinal(row)]) continue
      if (wordTops != null && vectors.fileId(row) in wordFiles) {
        wordTops[mod].offer(i, scores[i])
      } else {
        tops[mod].offer(i, scores[i])
      }
    }
    for (g in 0 until groups) {
      if (banks[g] == null) continue
      for (pos in tops[g].rows()) exactPos[pos] = true
      if (wordTops != null) {
        for (pos in wordTops[g].rows()) exactPos[pos] = true
      }
    }
    var exactCount = 0
    for (b in exactPos) if (b) exactCount++
    lastExactHubnessRowCount = exactCount
    if (exactCount > 0) {
      val pickPos = IntArray(exactCount)
      val pickRows = IntArray(exactCount)
      var p = 0
      for (i in exactPos.indices) {
        if (exactPos[i]) {
          pickPos[p] = i
          pickRows[p] = rows[i]
          p++
        }
      }
      val hub = vectors.computeRawHubness(pickRows, banks)
      for (j in pickPos.indices) {
        scores[pickPos[j]] -= HUBNESS_SEARCH_ALPHA * hub[j]
      }
    }
    for (i in rows.indices) {
      if (exactPos[i]) continue
      val bank = banks[vectors.modalityOrdinal(rows[i])] ?: continue
      scores[i] -= HUBNESS_SEARCH_ALPHA * bank.baselineRawHubness
    }
  }

  private fun applySearchHubnessToSubset(
    rows: IntArray,
    scores: FloatArray,
    banks: Array<VectorIndex.HubnessBank?>,
    allowed: BooleanArray,
    wordFiles: Set<Long>,
  ) {
    if (rows.size <= HUBNESS_EXACT_ALL_LIMIT) {
      val hub = vectors.computeRawHubness(rows, banks)
      for (i in rows.indices) {
        if (banks[vectors.modalityOrdinal(rows[i])] != null) {
          scores[i] -= HUBNESS_SEARCH_ALPHA * hub[i]
        }
      }
    } else {
      applySearchHubnessToCandidates(rows, scores, banks, allowed, wordFiles, -1, -1L)
    }
  }

  private fun applySearchHubnessToFull(
    scores: FloatArray,
    hubModel: VectorIndex.HubnessModel,
    allowed: BooleanArray,
    wordFiles: Set<Long>,
  ) {
    val n = scores.size
    if (n <= HUBNESS_EXACT_ALL_LIMIT) {
      lastExactHubnessRowCount = n
      val allRows = IntArray(n) { it }
      val hub = vectors.computeRawHubness(allRows, hubModel.banks)
      for (r in 0 until n) {
        if (hubModel.bank(vectors.modalityOrdinal(r)) != null) {
          scores[r] -= HUBNESS_SEARCH_ALPHA * hub[r]
        }
      }
      return
    }
    val groups = Modality.entries.size
    val tops = Array(groups) { TopK(HUBNESS_RERANK_K) }
    val wordTops = if (wordFiles.isNotEmpty()) Array(groups) { TopK(HUBNESS_RERANK_K) } else null
    val exactRow = BooleanArray(n)
    for (r in 0 until n) {
      val mod = vectors.modalityOrdinal(r)
      if (hubModel.bank(mod) == null) continue
      if (!allowed[vectors.kindOrdinal(r)]) continue
      if (wordTops != null && vectors.fileId(r) in wordFiles) {
        wordTops[mod].offer(r, scores[r])
      } else {
        tops[mod].offer(r, scores[r])
      }
    }
    for (g in 0 until groups) {
      if (hubModel.bank(g) == null) continue
      for (r in tops[g].rows()) exactRow[r] = true
      if (wordTops != null) {
        for (r in wordTops[g].rows()) exactRow[r] = true
      }
    }
    var exactCount = 0
    for (b in exactRow) if (b) exactCount++
    lastExactHubnessRowCount = exactCount
    if (exactCount > 0) {
      val pickRows = IntArray(exactCount)
      var p = 0
      for (r in 0 until n) if (exactRow[r]) pickRows[p++] = r
      val hub = vectors.computeRawHubness(pickRows, hubModel.banks)
      for (j in pickRows.indices) {
        scores[pickRows[j]] -= HUBNESS_SEARCH_ALPHA * hub[j]
      }
    }
    val sampleApplied = BooleanArray(n)
    for (i in hubModel.sampleRows.indices) {
      val r = hubModel.sampleRows[i]
      if (!exactRow[r] && hubModel.bank(hubModel.sampleModalities[i]) != null) {
        scores[r] -= HUBNESS_SEARCH_ALPHA * hubModel.sampleRawHubness[i]
        sampleApplied[r] = true
      }
    }
    for (r in 0 until n) {
      if (exactRow[r] || sampleApplied[r]) continue
      val bank = hubModel.bank(vectors.modalityOrdinal(r)) ?: continue
      scores[r] -= HUBNESS_SEARCH_ALPHA * bank.baselineRawHubness
    }
  }

  /**
   * Exact fp16 rescore of the Top-[FP16_RESCORE_K] SQ8 candidates per modality from SQLite `segments.vec` (PK lookup, < 1 ms).
   * Restores 1.0000 Recall@10 parity with exact fp16 while keeping `vectors.bin` pure SQ8 (-49% to -62% smaller).
   */
  private fun rescoreTopFp16Rows(
    eg: FloatArray,
    rows: IntArray,
    scores: FloatArray,
    allowed: BooleanArray,
    only: Int,
    skip: Long,
  ) {
    val groups = Modality.entries.size
    val tops = Array(groups) { TopK(FP16_RESCORE_K) }
    for (i in rows.indices) {
      val row = rows[i]
      val mod = vectors.modalityOrdinal(row)
      if ((only >= 0 && mod != only) || (skip >= 0 && vectors.fileId(row) == skip)) continue
      if (!allowed[vectors.kindOrdinal(row)]) continue
      tops[mod].offer(i, scores[i])
    }
    val pickPos = ArrayList<Int>()
    val segIds = ArrayList<Long>()
    for (g in 0 until groups) {
      for (pos in tops[g].rows()) {
        pickPos += pos
        segIds += vectors.segmentId(rows[pos])
      }
    }
    if (segIds.isEmpty()) return
    val blobs = store.vectorsBySegmentIds(segIds)
    if (blobs.isEmpty()) return
    val q = normaliseQuery(eg)
    val dim = vectors.dim
    val expectBytes = dim * 2
    for (j in pickPos.indices) {
      val blob = blobs[segIds[j]] ?: continue
      if (blob.size != expectBytes) continue
      scores[pickPos[j]] = fp16BlobDot(q, blob, dim)
    }
  }

  private fun rescoreTopFp16Full(eg: FloatArray, scores: FloatArray, allowed: BooleanArray) {
    val groups = Modality.entries.size
    val tops = Array(groups) { TopK(FP16_RESCORE_K) }
    for (row in scores.indices) {
      if (!allowed[vectors.kindOrdinal(row)]) continue
      tops[vectors.modalityOrdinal(row)].offer(row, scores[row])
    }
    val pickRows = ArrayList<Int>()
    val segIds = ArrayList<Long>()
    for (g in 0 until groups) {
      for (row in tops[g].rows()) {
        pickRows += row
        segIds += vectors.segmentId(row)
      }
    }
    if (segIds.isEmpty()) return
    val blobs = store.vectorsBySegmentIds(segIds)
    if (blobs.isEmpty()) return
    val q = normaliseQuery(eg)
    val dim = vectors.dim
    val expectBytes = dim * 2
    for (j in pickRows.indices) {
      val blob = blobs[segIds[j]] ?: continue
      if (blob.size != expectBytes) continue
      scores[pickRows[j]] = fp16BlobDot(q, blob, dim)
    }
  }

  private fun normaliseQuery(v: FloatArray): FloatArray {
    var sum = 0.0
    for (x in v) sum += x.toDouble() * x
    val norm = Math.sqrt(sum).toFloat()
    return if (norm == 0f || Math.abs(norm - 1f) < 1e-6f) v else FloatArray(v.size) { v[it] / norm }
  }

  private fun fp16BlobDot(q: FloatArray, blob: ByteArray, dim: Int): Float {
    val table = Halves.TO_FLOAT
    var a0 = 0f; var a1 = 0f; var a2 = 0f; var a3 = 0f
    var i = 0
    while (i + 4 <= dim) {
      val b = i * 2
      val h0 = (blob[b].toInt() and 0xFF) or ((blob[b + 1].toInt() and 0xFF) shl 8)
      val h1 = (blob[b + 2].toInt() and 0xFF) or ((blob[b + 3].toInt() and 0xFF) shl 8)
      val h2 = (blob[b + 4].toInt() and 0xFF) or ((blob[b + 5].toInt() and 0xFF) shl 8)
      val h3 = (blob[b + 6].toInt() and 0xFF) or ((blob[b + 7].toInt() and 0xFF) shl 8)
      a0 += table[h0] * q[i]
      a1 += table[h1] * q[i + 1]
      a2 += table[h2] * q[i + 2]
      a3 += table[h3] * q[i + 3]
      i += 4
    }
    while (i < dim) {
      val b = i * 2
      val h = (blob[b].toInt() and 0xFF) or ((blob[b + 1].toInt() and 0xFF) shl 8)
      a0 += table[h] * q[i]
      i++
    }
    return (a0 + a1) + (a2 + a3)
  }

  /** The union of two ascending row lists, ascending, each row once. */
  private fun mergeSorted(a: IntArray, b: IntArray): IntArray {
    val out = IntArray(a.size + b.size)
    var i = 0; var j = 0; var n = 0
    while (i < a.size || j < b.size) {
      val next = if (j >= b.size || (i < a.size && a[i] <= b[j])) a[i++] else b[j++]
      if (n == 0 || out[n - 1] != next) out[n++] = next
    }
    return out.copyOf(n)
  }

  /** Holds [index]'s read lock too (when there is one), so its rows can't move between scoring and looking them up. */
  private fun withQuick(index: VectorIndex?, block: () -> Unit) = if (index == null) block() else index.read(block)

  // ---- words -----------------------------------------------------------------------------------------------------

  /**
   * The matches (one per file, best first by BM25, name weighted 3x), each file's share of the query's words, and the files
   * where the words form a phrase ([Fusion.phraseQuery]) in one passage of text (not a file name or folder, which are
   * words of their own). Same index, same Porter stemming and the same unfinished last word as the word patterns.
   *
   * [nounClasses]: a Luganda or Swahili query ([Fusion.isLocal]); each word then also matches its other Luganda noun-class forms
   * ([Fusion.nounClassForms], "ekifaananyi" finds "ebifaananyi"), and any of them counts as that word being there.
   * [english] (a local query only): each word group's English words ([LocalKeywords.english], "lisiiti" finds "receipt"); each word
   * also matches them, and they count as that word being there too: a word's share of the coverage is the same, whichever form matched.
   */
  private fun words(
    terms: List<String>, allowedKinds: Set<FileKind>, prefixLast: Boolean, dates: DateRange? = null, carriers: Set<Long> = emptySet(),
    nounClasses: Boolean = false, english: ((List<List<String>>) -> List<List<String>>)? = null,
    sees: Boolean = false, maxWordFiles: Int = MAX_WORD_FILES,
    allowedUriPrefixes: List<String>? = null,
    excludePrivateBlurred: Boolean = false,
    extensions: Set<String> = emptySet(),
    allowedExactUris: Set<String> = emptySet(),
    excludedUriPrefixes: List<String> = emptyList(),
    excludedExactUris: Set<String> = emptySet(),
    rawWordCount: Int = terms.size,
  ): Words {
    if (terms.isEmpty() || allowedKinds.isEmpty()) return Words.NONE
    if (allowedUriPrefixes != null && allowedUriPrefixes.isEmpty() && allowedExactUris.isEmpty()) return Words.NONE
    val kinds = allowedKinds.joinToString(",") { "'${it.name}'" }
    val inDates = dateClause("f", dates, carriers)
    val scopeArgs = ArrayList<Any?>()
    val scopeSb = StringBuilder()
    if (excludePrivateBlurred) {
      scopeSb.append(" AND f.sensitive = 0 AND (f.looks_private IS NULL OR f.looks_private < ?)")
      scopeArgs += com.craneai.findr.core.PrivateLook.THRESHOLD.toDouble()
    }
    if (!IndexStore.appendUriScopeSql(scopeSb, scopeArgs, "f.uri", allowedUriPrefixes, allowedExactUris, excludedUriPrefixes, excludedExactUris)) {
      return Words.NONE
    }
    if (extensions.isNotEmpty()) {
      scopeSb.append(" AND (")
      extensions.forEachIndexed { idx, ext ->
        if (idx > 0) scopeSb.append(" OR ")
        scopeSb.append("lower(f.name) LIKE ?")
        scopeArgs += "%.$ext"
      }
      scopeSb.append(")")
    }
    val scopeSql = scopeSb.toString()
    fun scopedArgs(first: String): Array<Any?> = Array(1 + scopeArgs.size) { idx -> if (idx == 0) first else scopeArgs[idx - 1] }
    val unfilteredAllKinds = allowedKinds == KindFilter.ALL.kinds && dates == null && scopeSql.isEmpty()
    return try {
      store.read { db ->
        // Expand long unspaced CJK sentences (> 4 CJK bigrams) into individual bigrams (capped at 20) so a
        // full conversational Japanese/Chinese sentence doesn't require ALL 35 bigrams via AND.
        // Short CJK words (<= 4 bigrams, e.g. "京都旅行", "新幹線", "犬") stay untouched with strict AND precision.
        val expandedTerms = ArrayList<String>(terms.size)
        for (raw in terms) {
          val nfc = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFC)
          val fToks = ScriptNormalizer.queryFoldTokens(nfc)
          val isLongCjkSentence = fToks.size > 4 && fToks.all {
            it.length == 2 && it.codePoints().anyMatch(com.craneai.findr.lang.UnicodeScript::isCjkIdeograph)
          }
          if (isLongCjkSentence) {
            val seenBi = HashSet<String>()
            for (bi in fToks) {
              if (seenBi.add(bi)) {
                expandedTerms += bi
                if (seenBi.size >= 20) break
              }
            }
          } else {
            expandedTerms += raw
          }
        }
        val activeTerms = if (expandedTerms.isNotEmpty()) expandedTerms else terms
        // Include NFC canonical form alongside raw NFD inputs (e.g. macOS filenames / Indic nukta) without collapsing diacritics or ё/й/ї/ў.
        val normTerms = activeTerms.map { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFC) }
        val classForms = activeTerms.mapIndexed { idx, raw ->
          val nfc = normTerms[idx]
          val base = if (nounClasses) Fusion.nounClassForms(nfc) else listOf(nfc)
          if (raw != nfc && raw !in base) base + raw else base
        }
        val englishWords = english?.invoke(classForms)
        val forms = if (englishWords == null) classForms else classForms.mapIndexed { i, g -> g + englishWords[i] }
        val effectiveMaxWordFiles = if (normTerms.size >= 6) maxOf(maxWordFiles, 250) else maxWordFiles
        // Two-letter prefixes ("yo"*, "ma"*) expand across hundreds of thousands of FTS5 postings while typing; match them exact until 3+ letters.
        val usePrefixLast = prefixLast && normTerms.last().length >= 3
        val star = BooleanArray(normTerms.size) { usePrefixLast && it == normTerms.lastIndex }
        // One word's pattern: `"word"`, or `("form1" OR "form2" ...)` for its noun-class forms; `*` after each when it is a prefix.
        fun group(i: Int, prefix: Boolean): String {
          val s = if (prefix) "*" else ""
          return if (forms[i].size == 1) "\"${forms[i][0]}\"$s" else forms[i].joinToString(" OR ", "(", ")") { "\"$it\"$s" }
        }
        // Folded/stemmed/bigram pattern for Layer 2 (`fts_fold`). Multi-bigram CJK terms require all bigrams (AND).
        fun foldGroup(i: Int, prefix: Boolean): String? {
          val s = if (prefix) "*" else ""
          val clauses = ArrayList<String>(forms[i].size)
          for (form in forms[i]) {
            val fToks = if (prefix) ScriptNormalizer.queryPrefixFoldTokens(form) else ScriptNormalizer.queryFoldTokens(form)
            if (fToks.isEmpty()) continue
            val isCjkBigramSeq = fToks.size >= 2 && fToks.all { it.length == 2 && it.codePoints().anyMatch(com.craneai.findr.lang.UnicodeScript::isCjkIdeograph) }
            clauses += if (fToks.size == 1) {
              "\"${fToks[0]}\"$s"
            } else if (isCjkBigramSeq) {
              fToks.joinToString(" AND ", "(", ")") { "\"$it\"" }
            } else {
              fToks.joinToString(" OR ", "(", ")") { "\"$it\"$s" }
            }
          }
          if (clauses.isEmpty()) return null
          return if (clauses.size == 1) clauses[0] else clauses.joinToString(" OR ", "(", ")")
        }
        val patterns = normTerms.indices.map { group(it, star[it]) }.toMutableList()
        val foldPatterns = normTerms.indices.map { foldGroup(it, star[it]) }.toMutableList()
        val coreIndices = Fusion.coreTermIndices(normTerms, rawWordCount)
        val coreCoverage = HashMap<Long, Double>()
        // A word that is in no file as typed (neither in lossless `fts`, nor via folded forms in `fts`/`fts_fold`, nor in `sees_fts`) matches as a prefix.
        for (i in normTerms.indices) {
          if (normTerms[i].length >= 3 && !star[i] &&
            !isIndexed(db, patterns[i]) &&
            !(foldPatterns[i]?.let { fp -> isFoldIndexed(db, fp) || (fp != patterns[i] && isIndexed(db, fp)) } ?: false) &&
            !(sees && seesIndexed(db, patterns[i]))
          ) {
            star[i] = true
            patterns[i] = group(i, true)
            foldPatterns[i] = foldGroup(i, true)
          }
        }
        val words = ArrayList<WordMatch>()
        val seen = HashSet<Long>()
        val rawExactFiles = HashSet<Long>()
        // Single-term pure-ASCII prefix fast path ("toy*" + Porter "toi*"): combine into ONE Layer-1 `fts` scan
        // because pure ASCII has no diacritic/ё minimal-pair collisions and whole-word disambiguation separates prefix-only hits.
        val singleAsciiPrefixFold = patterns.size == 1 && star[0] &&
          normTerms[0].all { it.code < 128 } &&
          foldPatterns[0] != null && foldPatterns[0] != patterns[0]
        val mainFtsMatch = if (singleAsciiPrefixFold) "(${patterns[0]}) OR (${foldPatterns[0]})" else patterns.joinToString(" OR ")
        // Layer 1 (lossless `fts`): native BM25 rank-ordered scan, preserving exact script distinctions.
        db.query(
          """
          SELECT s.file, s.id, snippet(fts, 1, char(1), char(2), '…', 12) FROM fts
          JOIN segments s ON s.id = fts.rowid
          JOIN files f ON f.id = s.file
          WHERE fts MATCH ? AND fts.rank MATCH 'bm25(3.0, 1.0)' AND f.state != 'skipped' AND f.kind IN ($kinds)$inDates$scopeSql
          ORDER BY fts.rank LIMIT 1000
          """,
          *scopedArgs(mainFtsMatch),
        ) { row ->
          val file = row.getLong(0)
          rawExactFiles += file
          if (words.size < effectiveMaxWordFiles && seen.add(file)) words += WordMatch(file, row.getLong(1), if (row.isNull(2)) null else row.getText(2))
        }
        // Layer 2 (FoldRecall = fts(fold(q)) UNION fts_fold(fold(q))):
        // Sparse `fts_fold` omits tokens where fold(w)==w (they already live in `fts`), so querying BOTH `fts_fold`
        // AND `fts` with fold(q) achieves 100% recall for bare-stem docs ("договор" <- "договору", "review" <- "reviews",
        // "все" <- "всё") while keeping `rawExactFiles` strictly lossless!
        val activeFoldPats = foldPatterns.filterNotNull()
        val distinctFoldForFts = if (singleAsciiPrefixFold) {
          emptyList()
        } else {
          foldPatterns.indices.mapNotNull { i ->
            val fp = foldPatterns[i]
            if (fp != null && fp != patterns[i]) fp else null
          }
        }
        if (distinctFoldForFts.isNotEmpty() && words.size < effectiveMaxWordFiles) {
          runCatching {
            db.query(
              """
              SELECT s.file, s.id FROM fts
              JOIN segments s ON s.id = fts.rowid
              JOIN files f ON f.id = s.file
              WHERE fts MATCH ? AND fts.rank MATCH 'bm25(3.0, 1.0)' AND f.state != 'skipped' AND f.kind IN ($kinds)$inDates$scopeSql
              ORDER BY fts.rank LIMIT 1000
              """,
              *scopedArgs(distinctFoldForFts.joinToString(" OR ")),
            ) { row ->
              val file = row.getLong(0)
              if (words.size < effectiveMaxWordFiles && seen.add(file)) words += WordMatch(file, row.getLong(1), null)
            }
          }
        }
        var mainFoldHadHits = false
        val foldPatsToQuery = activeFoldPats.filter { !isFoldKnownAbsent(it) }
        if (foldPatsToQuery.isNotEmpty() && words.size < effectiveMaxWordFiles) {
          val revBefore = store.changeCount
          var foldHits = 0
          runCatching {
            db.query(
              """
              SELECT s.file, s.id FROM fts_fold
              JOIN segments s ON s.id = fts_fold.rowid
              JOIN files f ON f.id = s.file
              WHERE fts_fold MATCH ? AND f.state != 'skipped' AND f.kind IN ($kinds)$inDates$scopeSql
              LIMIT 1000
              """,
              *scopedArgs(foldPatsToQuery.joinToString(" OR ")),
            ) { row ->
              foldHits++
              val file = row.getLong(0)
              if (words.size < effectiveMaxWordFiles && seen.add(file)) words += WordMatch(file, row.getLong(1), null)
            }
          }
          mainFoldHadHits = foldHits > 0
          // When an unfiltered query over all kinds finds 0 rows in fts_fold, cache each pattern as absent for this changeCount.
          if (foldHits == 0 && unfilteredAllKinds) {
            for (fp in foldPatsToQuery) recordFoldIndexed(revBefore, fp, false)
          }
        }
        if (sees && FileKind.VIDEO in allowedKinds) {
          var added = 0
          db.query(
            "SELECT s.file, s.id FROM sees_fts JOIN segments s ON s.id = sees_fts.rowid JOIN files f ON f.id = s.file " +
              "WHERE sees_fts MATCH ? AND s.kind = 'sees' AND f.kind = 'VIDEO' AND f.state != 'skipped'$inDates$scopeSql ORDER BY sees_fts.rank LIMIT 1000",
            *scopedArgs(patterns.joinToString(" OR ")),
          ) { row ->
            if (added < maxWordFiles && seen.add(row.getLong(0))) {
              words += WordMatch(row.getLong(0), row.getLong(1), null)
              added++
            }
          }
        }
        val coverage = HashMap<Long, Double>()
        val exactCoverage = HashMap<Long, Double>()
        val prefixOnly = HashSet<Long>()
        if (words.isNotEmpty()) {
          if (patterns.size == 1 && !star[0]) {
            for (w in words) {
              coverage[w.file] = 1.0
              if (w.file in rawExactFiles) exactCoverage[w.file] = 1.0
            }
          } else {
            val fileIdx = LongIntMap(words.size)
            for (idx in words.indices) fileIdx.put(words[idx].file, idx)
            val files = words.joinToString(",") { it.file.toString() }
            // Covering-index scan (segments_file) maps each candidate segment rowid -> file index in RAM so FTS5 coverage
            // and prefix-only checks scan pure FTS rowids instead of probing the multi-GB `segments` vec-BLOB table per hit.
            val segToFile = LongIntMap(maxOf(words.size * 4, 64))
            db.query("SELECT id, file FROM segments WHERE file IN ($files)") { row ->
              val idx = fileIdx.get(row.getLong(1))
              if (idx >= 0) segToFile.put(row.getLong(0), idx)
            }
            val seenBuf = BooleanArray(words.size)
            fun filesMatchingRaw(pat: String): HashSet<Long> {
              java.util.Arrays.fill(seenBuf, false)
              val out = HashSet<Long>()
              db.query("SELECT rowid FROM fts WHERE fts MATCH ?", pat) { row ->
                val idx = segToFile.get(row.getLong(0))
                if (idx >= 0 && !seenBuf[idx]) {
                  seenBuf[idx] = true
                  out += words[idx].file
                }
              }
              if (sees) seesFiles(db, pat, files, out)
              return out
            }
            fun filesMatchingFold(rawPat: String, foldPat: String?): HashSet<Long> {
              if (foldPat == null) return HashSet()
              java.util.Arrays.fill(seenBuf, false)
              val out = HashSet<Long>()
              if (mainFoldHadHits && !isFoldKnownAbsent(foldPat)) {
                runCatching {
                  db.query("SELECT rowid FROM fts_fold WHERE fts_fold MATCH ?", foldPat) { row ->
                    val idx = segToFile.get(row.getLong(0))
                    if (idx >= 0 && !seenBuf[idx]) {
                      seenBuf[idx] = true
                      out += words[idx].file
                    }
                  }
                }
              }
              if (foldPat != rawPat) {
                runCatching {
                  db.query("SELECT rowid FROM fts WHERE fts MATCH ?", foldPat) { row ->
                    val idx = segToFile.get(row.getLong(0))
                    if (idx >= 0 && !seenBuf[idx]) {
                      seenBuf[idx] = true
                      out += words[idx].file
                    }
                  }
                }
              }
              return out
            }
            for ((i, pattern) in patterns.withIndex()) {
              val matched = if (patterns.size == 1) {
                HashSet<Long>(words.size * 2).also { s ->
                  for (w in words) { s += w.file; coverage[w.file] = 1.0 }
                  for (f in rawExactFiles) exactCoverage[f] = 1.0
                }
              } else {
                val rawMatched = filesMatchingRaw(pattern)
                val foldMatched = filesMatchingFold(pattern, foldPatterns[i])
                val union = HashSet<Long>(rawMatched.size + foldMatched.size)
                union.addAll(rawMatched)
                union.addAll(foldMatched)
                for (f in union) coverage.merge(f, 1.0 / patterns.size, Double::plus)
                if (coreIndices.isNotEmpty() && i in coreIndices) {
                  val step = 1.0 / coreIndices.size
                  for (f in union) coreCoverage.merge(f, step, Double::plus)
                }
                for (f in rawMatched) exactCoverage.merge(f, 1.0 / patterns.size, Double::plus)
                union
              }
              if (star[i]) {
                // One more query, only for a prefix: the files with the word whole ("toy", "toys") tell the others ("toilet") apart.
                val wholeRaw = group(i, false)
                val wholeFold = foldGroup(i, false)
                val combinedWholeFts = if (wholeFold != null && wholeFold != wholeRaw) "($wholeRaw) OR ($wholeFold)" else wholeRaw
                val whole = filesMatchingRaw(combinedWholeFts)
                if (mainFoldHadHits && wholeFold != null && !isFoldKnownAbsent(wholeFold)) {
                  runCatching {
                    db.query("SELECT rowid FROM fts_fold WHERE fts_fold MATCH ?", wholeFold) { row ->
                      val idx = segToFile.get(row.getLong(0))
                      if (idx >= 0) whole += words[idx].file
                    }
                  }
                }
                prefixOnly += matched - whole
              }
            }
          }
        }
        // The files whose name holds every word of a 2+ word query ("Minutes of PTA meeting 12 Sept.docx" for "minutes of pta meeting 12
        // sept"). Checks exact lossless `fts` first, then verifies folded/stemmed names for remaining full-coverage candidates.
        val named = HashSet<Long>()
        if (patterns.size >= 2 && words.isNotEmpty()) {
          val files = words.joinToString(",") { it.file.toString() }
          db.query(
            "SELECT DISTINCT s.file FROM fts JOIN segments s ON s.id = fts.rowid WHERE fts MATCH ? AND s.kind = 'name' AND s.file IN ($files)",
            "name : (" + patterns.joinToString(" AND ") + ")",
          ) { named += it.getLong(0) }
          val needFoldName = words.map { it.file }.filter {
            it !in named && (coverage[it] ?: 0.0) >= LITERAL_COVERAGE && (exactCoverage[it] ?: 0.0) < LITERAL_COVERAGE
          }.take(24)
          if (needFoldName.isNotEmpty()) {
            val nList = needFoldName.joinToString(",")
            db.query("SELECT s.file, fts.name FROM segments s JOIN fts ON fts.rowid = s.id WHERE s.kind = 'name' AND s.file IN ($nList)") { row ->
              val fid = row.getLong(0)
              val nm = if (row.isNull(1)) "" else row.getText(1)
              if (ScriptNormalizer.nameMatchesAllTerms(nm, terms, usePrefixLast)) named += fid
            }
          }
        }
        val phrase = HashSet<Long>()
        if (words.isNotEmpty() && coverage.values.any { it >= 1.0 - 1e-9 }) {
          Fusion.phraseQuery(terms, usePrefixLast)?.let { phrasePattern ->
            db.query(
              """
              SELECT DISTINCT s.file FROM fts
              JOIN segments s ON s.id = fts.rowid
              JOIN files f ON f.id = s.file
              WHERE fts MATCH ? AND s.kind IN ($PHRASE_KINDS) AND f.state != 'skipped' AND f.kind IN ($kinds)$inDates LIMIT 1000
              """,
              phrasePattern,
            ) { phrase += it.getLong(0) }
          }
          // Folded/stemmed contiguous phrase check ONLY on full-coverage candidates that matched at least one term via Layer-2 fold
          // (exactCoverage < 1.0), avoiding full-corpus Kotlin re-stemming when SQLite native `fts` already checked exact phrases.
          val needFoldPhrase = words.map { it.file }.filter {
            it !in phrase && (coverage[it] ?: 0.0) >= 1.0 - 1e-9 && (exactCoverage[it] ?: 0.0) < 1.0 - 1e-9
          }.take(24)
          if (terms.size >= 2 && needFoldPhrase.isNotEmpty()) {
            val pList = needFoldPhrase.joinToString(",")
            db.query(
              "SELECT s.file, fts.body FROM segments s JOIN fts ON fts.rowid = s.id " +
                "WHERE s.file IN ($pList) AND s.kind IN ($PHRASE_KINDS)",
            ) { row ->
              val fid = row.getLong(0)
              if (fid !in phrase && !row.isNull(1) && ScriptNormalizer.containsFoldedPhrase(row.getText(1), terms, usePrefixLast)) {
                phrase += fid
              }
            }
          }
        }
        Words(
          words, coverage, phrase, prefixOnly, named, exactCoverage,
          crossLingual = english != null, termCount = patterns.size,
          coreCoverage = coreCoverage, coreTermCount = coreIndices.size,
        )
      }
    } catch (e: androidx.sqlite.SQLiteException) {
      Words.NONE   // a query FTS5 cannot parse is "no word matches", not a crash
    }
  }

  /** ` AND f.date_ms >= from AND f.date_ms < until` for the files table aliased [alias] (the numbers are Longs, so nothing to escape). */
  private fun dateClause(alias: String, dates: DateRange?, carriers: Set<Long> = emptySet()): String {
    if (dates == null) return ""
    val range = (dates.fromMs?.let { " AND $alias.date_ms >= $it" } ?: "") + (dates.untilMs?.let { " AND $alias.date_ms < $it" } ?: "")
    if (carriers.isEmpty() || range.isEmpty()) return range
    // the files that carry the date as words are let through whatever their modified date
    return " AND (${range.removePrefix(" AND ")} OR $alias.id IN (${carriers.joinToString(",")}))"
  }

  /**
   * The files that have [phrase] (the words a date was read from: "oct 2026") written side by side in their name, folder or text.
   * At most [MAX_CARRIERS], which is far more than a person has files named after a month.
   */
  private fun carrying(phrase: String): Set<Long> {
    val terms = Fusion.terms(phrase)
    val pattern = Fusion.phraseQuery(terms, prefixLast = false) ?: terms.singleOrNull()?.let { "\"$it\"" } ?: return emptySet()
    return try {
      store.read { db ->
        val out = HashSet<Long>()
        db.query(
          "SELECT DISTINCT s.file FROM fts JOIN segments s ON s.id = fts.rowid JOIN files f ON f.id = s.file WHERE fts MATCH ? AND f.state != 'skipped' LIMIT $MAX_CARRIERS",
          pattern,
        ) { out += it.getLong(0) }
        out
      }
    } catch (e: androidx.sqlite.SQLiteException) {
      emptySet()
    }
  }

  /**
   * The files among [files] that have every content word of [phrase] in their text or name (in any of their segments). This is how a
   * date typed in a query is told from a date that is part of what is looked for: "September" in "your PAYE return for September has
   * not been filed" is written in the screenshot, "September" in "invoices from September" is not written in anything.
   */
  fun mentioning(phrase: String, files: Collection<Long>): Set<Long> {
    val terms = Fusion.terms(phrase)
    if (terms.isEmpty() || files.isEmpty()) return emptySet()
    val list = files.distinct().joinToString(",")
    return try {
      store.read { db ->
        var all: Set<Long>? = null
        for (term in terms) {
          val has = HashSet<Long>()
          db.query("SELECT DISTINCT s.file FROM fts JOIN segments s ON s.id = fts.rowid WHERE fts MATCH ? AND s.file IN ($list)", "\"$term\"") { has += it.getLong(0) }
          all = all?.intersect(has) ?: has
          if (all.isEmpty()) break
        }
        all ?: emptySet()
      }
    } catch (e: androidx.sqlite.SQLiteException) {
      emptySet()
    }
  }

  private val indexedCacheLock = Any()
  private var indexedCacheRev = -1L
  private val indexedCache = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > IS_INDEXED_CACHE_MAX
  }

  private fun isIndexed(db: Db, pattern: String): Boolean {
    val rev = store.changeCount
    synchronized(indexedCacheLock) {
      if (indexedCacheRev != rev) {
        indexedCache.clear()
        indexedCacheRev = rev
      }
      indexedCache[pattern]?.let { return it }
    }
    var found = false
    db.query("SELECT 1 FROM fts WHERE fts MATCH ? LIMIT 1", pattern) { found = true }
    synchronized(indexedCacheLock) {
      if (store.changeCount == rev) {
        if (indexedCacheRev != rev) {
          indexedCache.clear()
          indexedCacheRev = rev
        }
        indexedCache[pattern] = found
      }
    }
    return found
  }

  private fun isFoldKnownAbsent(pattern: String): Boolean {
    val rev = store.changeCount
    synchronized(indexedCacheLock) {
      if (indexedCacheRev != rev) {
        indexedCache.clear()
        indexedCacheRev = rev
        return false
      }
      return indexedCache["F:$pattern"] == false
    }
  }

  private fun recordFoldIndexed(rev: Long, pattern: String, found: Boolean) {
    synchronized(indexedCacheLock) {
      if (store.changeCount == rev) {
        if (indexedCacheRev != rev) {
          indexedCache.clear()
          indexedCacheRev = rev
        }
        indexedCache["F:$pattern"] = found
      }
    }
  }

  private fun isFoldIndexed(db: Db, pattern: String): Boolean {
    val key = "F:$pattern"
    val rev = store.changeCount
    synchronized(indexedCacheLock) {
      if (indexedCacheRev != rev) {
        indexedCache.clear()
        indexedCacheRev = rev
      }
      indexedCache[key]?.let { return it }
    }
    var found = false
    runCatching {
      db.query("SELECT 1 FROM fts_fold WHERE fts_fold MATCH ? LIMIT 1", pattern) { found = true }
    }
    recordFoldIndexed(rev, pattern, found)
    return found
  }

  // ---- hit details ---------------------------------------------------------------------------------------------------

  private fun seesIndexed(db: Db, pattern: String): Boolean {
    var found = false
    db.query("SELECT 1 FROM sees_fts JOIN segments s ON s.id = sees_fts.rowid JOIN files f ON f.id = s.file WHERE sees_fts MATCH ? AND f.kind = 'VIDEO' AND f.state != 'skipped' LIMIT 1", pattern) { found = true }
    return found
  }

  private fun seesFiles(db: Db, pattern: String, files: String, matched: MutableSet<Long>) {
    db.query("SELECT DISTINCT s.file FROM sees_fts JOIN segments s ON s.id = sees_fts.rowid JOIN files f ON f.id = s.file WHERE sees_fts MATCH ? AND s.file IN ($files) AND f.kind = 'VIDEO'", pattern) {
      matched += it.getLong(0)
    }
  }

  private class SegmentFacts(val id: Long, val file: Long, val kind: SegmentKind, val locStart: Long?, val locEnd: Long?, val text: String?, val marks: String? = null)

  private fun segmentFacts(ids: Collection<Long>): Map<Long, SegmentFacts> {
    val out = HashMap<Long, SegmentFacts>()
    if (ids.isEmpty()) return out
    val list = ids.distinct().joinToString(",")
    store.read { db ->
      if (store.hasSegmentTextTable) {
        db.query(
          "SELECT s.id, s.file, s.kind, s.loc_start, s.loc_end, st.body_zstd, fts.body, s.marks " +
            "FROM segments s LEFT JOIN segment_text st ON st.segment_id = s.id LEFT JOIN fts ON fts.rowid = s.id " +
            "WHERE s.id IN ($list)",
        ) {
          val zstd = if (it.isNull(5)) null else it.getBlob(5)
          val ftsBody = if (it.isNull(6)) null else it.getText(6)
          out[it.getLong(0)] = SegmentFacts(
            it.getLong(0), it.getLong(1), SegmentKind.of(it.getText(2)), it.longOrNull(3), it.longOrNull(4),
            store.decodeSegmentText(zstd, ftsBody),
            if (it.isNull(7)) null else it.getText(7),
          )
        }
      } else {
        db.query("SELECT s.id, s.file, s.kind, s.loc_start, s.loc_end, fts.body, s.marks FROM segments s LEFT JOIN fts ON fts.rowid = s.id WHERE s.id IN ($list)") {
          out[it.getLong(0)] = SegmentFacts(
            it.getLong(0), it.getLong(1), SegmentKind.of(it.getText(2)), it.longOrNull(3), it.longOrNull(4), if (it.isNull(5)) null else it.getText(5),
            if (it.isNull(6)) null else it.getText(6),
          )
        }
      }
    }
    return out
  }

  private fun locatorOf(s: SegmentFacts, snippet: String?, terms: List<String>): Locator? = when (s.kind) {
    SegmentKind.PAGE -> s.locStart?.let { Locator.Page(it.toInt()) }
    // A picture match shows the moment its picture really comes from (the keyframe), not the start of the stretch it stands for.
    SegmentKind.FRAME -> s.locStart?.let { Locator.Time(FrameMoment.at(it, s.locEnd, s.marks), s.locEnd) }
    SegmentKind.AUDIO -> s.locStart?.let { Locator.Time(it, s.locEnd) }
    SegmentKind.TRANSCRIPT -> transcriptMoment(s, snippet, terms)
    // The words read off a video's frames are timed line by line, like speech (see CaptionTimeline); a picture's or a scan's OCR text has no time.
    SegmentKind.OCR -> transcriptMoment(s, snippet, terms)
    // The "Sounds:" line lists each label once for the whole file; it stands for no moment.
    else -> null
  }

  /**
   * When the matched words of a transcript piece are said. A piece is up to ~400 characters of speech, and a short video is one piece
   * from 0:00, so its own start would read "at 0:00" for a phrase said at 0:40. The matched word's place in the piece (the quoted
   * stretch's first « », else the first query word in the text) is mapped through the piece's per-word times, or per-segment times
   * for a recogniser that gave none ([com.craneai.findr.core.TranscriptMarks]); a piece from before those existed is placed by character position between its start and
   * end. A piece with no time (the language gate's partial English runs) has none to show, and a hit by meaning alone, with no matched
   * word, points at the start of the piece it found.
   */
  private fun transcriptMoment(s: SegmentFacts, snippet: String?, terms: List<String>): Locator? {
    val start = s.locStart ?: return null
    val body = s.text
    val at = body?.let { TranscriptMarks.matchOffset(it, snippet, terms) }
      ?.let { TranscriptMarks.timeAt(TranscriptMarks.decode(s.marks), body.length, start, s.locEnd, it) }
    return Locator.Time(at ?: start, s.locEnd)
  }

  /**
   * The first stretch of a passage, cut at a word boundary. [before] is the source just before the passage (see [SnippetEdges]): a
   * chunk that begins inside a word loses the half word and starts with an ellipsis.
   */
  private fun lead(text: String, before: CharSequence = "", limit: Int = 200): String? {
    val t = SnippetEdges.tidy(text.trim().replace(Regex("\\s+"), " "), before)
    if (t.isEmpty()) return null
    if (t.length <= limit) return t
    return SnippetEdges.window(t, 0, limit, highlights = false)
  }

  /**
   * [snippet] with the half words at its ends dropped. The source around it is the segment's own text: the characters beside the quoted
   * stretch, or, where it begins the chunk, the end of the chunk before it ([charsBefore]). Unchanged when the stretch cannot be placed.
   */
  private fun tidied(snippet: String?, from: SegmentFacts?): String? {
    val text = from?.text
    if (snippet == null || text == null) return snippet
    val plain = HighlightMarkers.stripFromSnippet(snippet.removePrefix("…").removeSuffix("…"))
    if (plain.isEmpty()) return snippet
    val at = text.indexOf(plain)
    if (at < 0) return snippet
    val before = if (at > 0) text.substring(maxOf(0, at - 2), at) else charsBefore(from)
    val end = at + plain.length
    return SnippetEdges.tidy(snippet, before, text.substring(end, minOf(text.length, end + 2)))
  }

  /**
   * The (up to two) characters of the file's text just before this chunk begins; "" when it begins the text or the neighbour cannot be
   * placed. [Chunker] starts a chunk [Chunker.OVERLAP_CHARS] before the end of the one before it, so the chunk's first characters are that
   * chunk's last ones, and the character before them is read off the neighbour. If the two do not line up (a first chunk, another page,
   * text cut some other way) the start is taken to be clean. One small query, and only for a chunk that starts like a word.
   */
  private fun charsBefore(chunk: SegmentFacts): String {
    val text = chunk.text
    val k = Chunker.OVERLAP_CHARS
    if (chunk.kind != SegmentKind.CHUNK || text == null || text.length < k) return ""
    if (!text[0].isLetterOrDigit() && text[0] != '\'' && text[0] != '’') return ""
    var previous: String? = null
    try {
      store.read { db ->
        if (store.hasSegmentTextTable) {
          db.query(
            "SELECT st.body_zstd, fts.body FROM segments s LEFT JOIN segment_text st ON st.segment_id = s.id LEFT JOIN fts ON fts.rowid = s.id WHERE s.file = ? AND s.kind = 'chunk' AND s.id < ? ORDER BY s.id DESC LIMIT 1",
            chunk.file, chunk.id,
          ) {
            val zstd = if (it.isNull(0)) null else it.getBlob(0)
            val ftsBody = if (it.isNull(1)) null else it.getText(1)
            previous = store.decodeSegmentText(zstd, ftsBody)
          }
        } else {
          db.query(
            "SELECT fts.body FROM segments s JOIN fts ON fts.rowid = s.id WHERE s.file = ? AND s.kind = 'chunk' AND s.id < ? ORDER BY s.id DESC LIMIT 1",
            chunk.file, chunk.id,
          ) { previous = if (it.isNull(0)) null else it.getText(0) }
        }
      }
    } catch (e: androidx.sqlite.SQLiteException) {
      return ""
    }
    val prev = previous ?: return ""
    if (prev.length <= k || !prev.regionMatches(prev.length - k, text, 0, k)) return ""
    return prev.substring(maxOf(0, prev.length - k - 2), prev.length - k)
  }

  private companion object {
    const val MAX_WORD_FILES = 100
    const val MAX_WORD_FILES_CAP = 500
    const val MAX_CARRIERS = 2000
    const val IS_INDEXED_CACHE_MAX = 256
    /** A file whose words cover this much of the query (every word, allowing for float sums) holds all of it. */
    const val LITERAL_COVERAGE = 0.999
    /** How many of a video's key frames stand for it as a find-similar seed. */
    const val SIMILAR_SEED_VECTORS = 8
    /** Top SQ8 candidates per modality rescored against exact fp16 BLOBs from SQLite. */
    const val FP16_RESCORE_K = 100
    /** Top candidates per active modality reranked with exact 0-byte-per-row CSLS hubness normalization. */
    const val HUBNESS_RERANK_K = 160
    /** Below this row count, exact-mode queries compute exact hubness for every row directly (< 2 ms). */
    const val HUBNESS_EXACT_ALL_LIMIT = 512
    /** CSLS hubness tax weight (`cos(q, d) - alpha * r_k(d)`) for asymmetric semantic search. */
    const val HUBNESS_SEARCH_ALPHA = 0.35f
    /** Symmetric Mean-Centered + CSLS hubness weight for `similar()`. */
    const val HUBNESS_SIMILAR_ALPHA = 0.35f
    /** The segments whose text is the file's own words: chunks, pages, OCR and what was said or heard. Not names or folders. */
    val PHRASE_KINDS = listOf(SegmentKind.CHUNK, SegmentKind.PAGE, SegmentKind.OCR, SegmentKind.TRANSCRIPT, SegmentKind.SOUND)
      .joinToString(",") { "'${it.db}'" }
    val TEXT_SEGMENTS = setOf(SegmentKind.CHUNK, SegmentKind.PAGE, SegmentKind.OCR, SegmentKind.TRANSCRIPT, SegmentKind.SOUND)
  }
}
