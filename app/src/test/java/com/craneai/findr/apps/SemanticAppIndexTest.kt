package com.craneai.findr.apps

import android.content.pm.ApplicationInfo
import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FindrSettings
import com.craneai.findr.core.Forgotten
import com.craneai.findr.core.IndexStatus
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import com.craneai.findr.core.MatchReason
import com.craneai.findr.core.ResultView
import com.craneai.findr.core.SearchEngine
import com.craneai.findr.core.SearchHit
import com.craneai.findr.core.SearchResults
import com.craneai.findr.quick.QuickSearchViewModel
import com.craneai.findr.ui.search.FeedItem
import com.craneai.findr.ui.search.SearchViewModel
import com.craneai.findr.ui.search.blendMainFeedWithApps
import com.craneai.findr.ui.search.buildResultFeed
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SemanticAppIndexTest {
  private val dispatcher = StandardTestDispatcher()
  private val tmpDirs = ArrayList<File>()

  private fun tmpDir(prefix: String): File =
    Files.createTempDirectory(prefix).toFile().canonicalFile.also { tmpDirs += it }

  @Before fun setupMain() { Dispatchers.setMain(dispatcher) }

  @After fun tearDown() {
    Dispatchers.resetMain()
    tmpDirs.forEach { it.deleteRecursively() }
    tmpDirs.clear()
  }

  private fun unitVec(dim: Int, vararg axisWeights: Pair<Int, Float>): FloatArray {
    val v = FloatArray(dim)
    for ((ax, w) in axisWeights) v[ax] = w
    var sq = 0.0
    for (x in v) sq += x * x
    val inv = (1.0 / sqrt(sq)).toFloat()
    for (i in v.indices) v[i] *= inv
    return v
  }

  private fun app(
    name: String,
    pkg: String,
    category: String = "",
    profile: String = "$name.",
    updatedMs: Long = 1_000L,
  ) = AppSearchEntry(
    name = name,
    packageName = pkg,
    componentName = "$pkg/.MainActivity",
    categoryLabel = category,
    semanticProfile = profile,
    lastUpdateTimeMs = updatedMs,
  )

  private fun fileHit(id: Long, name: String, kind: FileKind = FileKind.PDF) = SearchHit(
    file = IndexedFile(
      id = id,
      uri = "fake://$id",
      relativePath = "Documents/$name",
      name = name,
      kind = kind,
      mimeType = "application/pdf",
      sizeBytes = 2048L,
      modifiedMillis = 10_000L,
    ),
    score = 9.0,
    reason = MatchReason.WORDS,
  )

  private fun stubEngine(
    hits: List<SearchHit> = emptyList(),
    progressiveSteps: List<SearchResults>? = null,
    filesSearchable: Int = hits.size,
  ): SearchEngine = object : SearchEngine {
    override val status = MutableStateFlow(IndexStatus(filesKnown = filesSearchable, filesSearchable = filesSearchable))
    override val settings = MutableStateFlow(FindrSettings())
    override suspend fun search(query: String, filter: KindFilter, limit: Int, view: ResultView) =
      SearchResults(query, hits.take(limit), hits.size.coerceAtMost(limit), 1L, indexIncomplete = false)
    override fun searchProgressive(query: String, filter: KindFilter, limit: Int, meaningDelayMs: Long, view: ResultView): Flow<SearchResults> =
      if (progressiveSteps != null) flow { progressiveSteps.forEach { emit(it) } }
      else flowOf(SearchResults(query, hits.take(limit), hits.size.coerceAtMost(limit), 1L, indexIncomplete = false))
    override suspend fun recent(filter: KindFilter, limit: Int, view: ResultView) = emptyList<IndexedFile>()
    override fun startIndexing() = Unit
    override fun pauseIndexing() = Unit
    override fun resumeIndexing() = Unit
    override suspend fun deleteIndex() = Forgotten(0, 0)
    override suspend fun updateSettings(transform: (FindrSettings) -> FindrSettings) = Unit
  }

  @Test fun androidCategoryMappingDescriptionCleaningAnd280CharProfileCap() {
    assertEquals("Music & Audio", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_AUDIO))
    assertEquals("Video", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_VIDEO))
    assertEquals("Photography & Images", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_IMAGE))
    assertEquals("Social & Messaging", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_SOCIAL))
    assertEquals("News & Reading", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_NEWS))
    assertEquals("Maps & Navigation", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_MAPS))
    assertEquals("Productivity", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_PRODUCTIVITY))
    assertEquals("Games", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_GAME))
    assertEquals("Accessibility", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_ACCESSIBILITY))
    assertEquals("", AndroidAppCatalog.humanizeAndroidCategory(ApplicationInfo.CATEGORY_UNDEFINED))

    val cleaned = AndroidAppCatalog.cleanAppDescription(
      "Version 4.2.1 — Digital audio workstation and beat maker. Copyright © 2020-2026 SynthLab. https://example.com All rights reserved.",
      "SynthLab",
    )
    assertTrue("Expected meaningful description preserved: $cleaned", cleaned != null && "Digital audio workstation" in cleaned)
    assertFalse("Copyright must be stripped: $cleaned", "Copyright" in cleaned!!)
    assertFalse("URL must be stripped: $cleaned", "https://" in cleaned)
    assertNull(AndroidAppCatalog.cleanAppDescription("SynthLab", "SynthLab"))

    val profile = AndroidAppCatalog.buildSemanticProfile(
      name = "SynthLab",
      category = "Music & Audio",
      desc = cleaned,
      supports = listOf("Audio", "Audio", "MIDI"),
    )
    assertTrue("Profile must include category: $profile", "Category: Music & Audio." in profile)
    assertTrue("Profile must include supports: $profile", "Supports: Audio, MIDI." in profile)
    assertTrue("Profile must stay <= 280 chars", profile.length <= AndroidAppCatalog.MAX_PROFILE_CHARS)

    val longProfile = AndroidAppCatalog.buildSemanticProfile(
      name = "VeryLongApplicationName",
      category = "Productivity",
      desc = "word ".repeat(90),
      supports = listOf("PDF", "Text", "Images", "Audio", "Video"),
    )
    assertTrue("Long profile must be capped <= 280 chars (got ${longProfile.length})", longProfile.length <= AndroidAppCatalog.MAX_PROFILE_CHARS)
  }

  @Test fun lexicalSearchRanksExactAndPrefixAndSuppressesFileKindWordsInMixedMode() {
    val entries = listOf(
      app("Spotify", "com.spotify.music", "Music & Audio"),
      app("Photo Editor", "com.example.photoeditor", "Photography & Images"),
      app("Visual Notes", "com.example.vnotes", "Productivity"),
      app("Audio Recorder", "com.example.recorder", "Music & Audio"),
    )
    val catalog = AndroidAppCatalog(appsProvider = { entries })

    val spot = catalog.searchMixed("spot")
    assertEquals(listOf("com.spotify.music"), spot.map { it.app.packageName })

    // Generic file-kind words MUST NOT hijack file search in mixed mode!
    assertTrue(catalog.searchMixed("photo").isEmpty())
    assertTrue(catalog.searchMixed("photos").isEmpty())
    assertTrue(catalog.searchMixed("audio").isEmpty())
    assertTrue(catalog.searchMixed("video").isEmpty())
    assertTrue(catalog.searchMixed("pdf").isEmpty())

    // Explicit full catalog search still finds acronyms & substrings
    val vn = catalog.search("vn")
    assertEquals("com.example.vnotes", vn.firstOrNull()?.app?.packageName)
  }

  @Test fun fp16CacheRoundTripIncrementalSyncAndGoNullFingerprintNoOp() = runBlocking {
    val cacheFile = File(tmpDir("trawl-android-semapp-cache"), SemanticAppIndex.CACHE_FILE_NAME)
    var currentApps = listOf(
      app("BeatForge", "com.example.beatforge", "Music & Audio", "BeatForge. Category: Music & Audio. Supports: Audio.", 100L),
      app("CodeCraft", "com.example.codecraft", "Productivity", "CodeCraft. Category: Productivity. Supports: Text.", 100L),
    )
    val catalog = AndroidAppCatalog(appsProvider = { currentApps })
    val embedCalls = AtomicInteger(0)

    suspend fun fakeEmbed(title: String, @Suppress("UNUSED_PARAMETER") text: String): FloatArray {
      embedCalls.incrementAndGet()
      return when {
        "BeatForge" in title -> unitVec(64, 0 to 1f)
        "CodeCraft" in title -> unitVec(64, 1 to 1f)
        else -> unitVec(64, 2 to 1f)
      }
    }

    val idx1 = SemanticAppIndex(cacheFile, catalog)
    // Android Go (null model fingerprint) must be a clean 0-embed no-op
    assertEquals(0, idx1.sync(null, ::fakeEmbed))
    assertEquals(0, embedCalls.get())
    assertFalse(idx1.ready)

    // Initial full sync embeds 2 apps and writes atomic app-vectors.bin
    assertEquals(0, idx1.readyGeneration.value)
    assertEquals(2, idx1.sync("eg-v1", ::fakeEmbed))
    assertEquals(1, idx1.readyGeneration.value)
    assertEquals(2, embedCalls.get())
    assertTrue(cacheFile.isFile)

    // Cold reload from disk cache without calling embedder at all
    val idx2 = SemanticAppIndex(cacheFile, catalog)
    assertEquals(2, idx2.loadCached("eg-v1"))
    assertEquals(1, idx2.readyGeneration.value)
    assertEquals(2, idx2.sync("eg-v1", ::fakeEmbed))
    assertEquals("Unchanged apps MUST NOT be re-embedded", 2, embedCalls.get())

    // Install a 3rd app -> ONLY the 1 new app embeds!
    currentApps = currentApps + app("ClipStudio", "com.example.clip", "Video", "ClipStudio. Category: Video.", 100L)
    catalog.invalidate()
    assertEquals(3, idx2.sync("eg-v1", ::fakeEmbed))
    assertEquals("Expected exactly 1 incremental embed for newly installed app", 3, embedCalls.get())

    // Update BeatForge's lastUpdateTimeMs -> ONLY BeatForge re-embeds!
    currentApps = currentApps.map {
      if (it.packageName == "com.example.beatforge") it.copy(lastUpdateTimeMs = 200L) else it
    }
    catalog.invalidate()
    assertEquals(3, idx2.sync("eg-v1", ::fakeEmbed))
    assertEquals("Expected exactly 1 incremental embed for updated app", 4, embedCalls.get())

    // Model fingerprint change invalidates all cached vectors cleanly
    assertEquals(3, idx2.sync("eg-v2", ::fakeEmbed))
    assertEquals("Model fingerprint change must re-embed all 3 apps", 7, embedCalls.get())

    // Clear wipes disk cache and in-memory snapshot
    idx2.clear()
    assertFalse(idx2.ready)
    assertFalse(cacheFile.exists())
  }

  @Test fun loadCachedDoesNotOverwriteFresherSyncSnapshot() = runBlocking {
    val cacheFile = File(tmpDir("trawl-android-semapp-race"), SemanticAppIndex.CACHE_FILE_NAME)
    var currentApps = listOf(app("Alpha", "com.example.alpha", "Productivity", "Alpha.", 100L))
    val catalog = AndroidAppCatalog(appsProvider = { currentApps })

    // Seed disk cache with 1 app
    val seedIdx = SemanticAppIndex(cacheFile, catalog)
    assertEquals(1, seedIdx.sync("eg-v1", embedDoc = { _, _ -> unitVec(64, 0 to 1f) }))

    // Now install a 2nd app and sync into a fresh index BEFORE a late loadCached() runs
    currentApps = currentApps + app("Beta", "com.example.beta", "Music & Audio", "Beta.", 100L)
    catalog.invalidate()
    val liveIdx = SemanticAppIndex(cacheFile, catalog)
    assertEquals(2, liveIdx.sync("eg-v1", embedDoc = { title, _ ->
      if ("Alpha" in title) unitVec(64, 0 to 1f) else unitVec(64, 1 to 1f)
    }))
    val genAfterSync = liveIdx.readyGeneration.value

    // Late loadCached() must NOT overwrite the already-loaded 2-app snapshot or bump readyGeneration
    assertEquals(2, liveIdx.loadCached("eg-v1"))
    assertEquals(2, liveIdx.embeddedCount)
    assertEquals(genAfterSync, liveIdx.readyGeneration.value)
  }

  @Test fun cslsHubnessSuppressesGenericHubAndRejectsFileOnlyQueries() = runBlocking {
    val cacheFile = File(tmpDir("trawl-android-semapp-csls"), SemanticAppIndex.CACHE_FILE_NAME)
    val entries = buildList {
      add(app("GenericHub", "com.example.hub", "Productivity", "GenericHub. Category: Productivity."))
      add(app("SynthStudio", "com.example.synth", "Music & Audio", "SynthStudio. Category: Music & Audio. Supports: Audio."))
      for (i in 0 until 30) {
        add(app("UtilApp$i", "com.example.util$i", "Utilities", "UtilApp$i."))
      }
    }
    val dim = 64
    val catalog = AndroidAppCatalog(appsProvider = { entries })
    val idx = SemanticAppIndex(cacheFile, catalog)
    val synced = idx.sync("fp-csls", embedDoc = { title, _ ->
      when {
        "GenericHub" in title -> unitVec(dim, 0 to 0.90f, 1 to 0.43f) // close to cone mean -> huge hubness r_K
        "SynthStudio" in title -> unitVec(dim, 0 to 0.62f, 1 to 0.78f) // sharp music domain spire
        else -> {
          val n = title.removePrefix("UtilApp").toIntOrNull() ?: 0
          unitVec(dim, 0 to 0.80f, (2 + (n % 28)) to 0.60f)
        }
      }
    })
    assertEquals(32, synced)
    assertTrue("Expected CSLS hubness guard active for 32 anisotropic apps", idx.hubnessActive)

    // Positive query aligned with music axis 1: SynthStudio ranks #1 ahead of GenericHub!
    val musicQueryVec = unitVec(dim, 0 to 0.55f, 1 to 0.83f)
    val musicHits = idx.searchSemantic(musicQueryVec, "music production", limit = 3, mixedMode = true)
    assertTrue("Expected strong music production hit", musicHits.isNotEmpty())
    assertEquals("SynthStudio", musicHits[0].app.name)

    // Negative file-only queries pointing along cone baseline + orthogonal file axis: 0 false positives!
    val flatFileVec = unitVec(dim, 0 to 0.72f, 50 to 0.69f)
    for (neg in listOf("invoice", "passport", "electricity bill", "tax return", "grocery receipt")) {
      assertTrue(
        "File-only query '$neg' must return 0 apps in mixed mode",
        idx.searchSemantic(flatFileVec, neg, limit = 3, mixedMode = true).isEmpty(),
      )
    }

    // Pure numeric/date and generic file-kind words always return 0 apps in mixed mode
    assertTrue(idx.searchSemantic(musicQueryVec, "2026", limit = 3, mixedMode = true).isEmpty())
    assertTrue(idx.searchSemantic(musicQueryVec, "2026-12-03", limit = 3, mixedMode = true).isEmpty())
    assertTrue(idx.searchSemantic(musicQueryVec, "photo", limit = 3, mixedMode = true).isEmpty())
    assertTrue(idx.searchSemantic(musicQueryVec, "pdf", limit = 3, mixedMode = true).isEmpty())
  }

  @Test fun blendPolicyProtectsExactFilenameMatchesAndKeepsLexicalAppsFirst() {
    val notesApp = app("Notes", "com.example.notes", "Productivity")
    val flApp = app("FL Studio Mobile", "com.imageline.FLM", "Music & Audio")
    val exactFile = fileHit(1L, "Meeting Notes.pdf")
    val looseFile = fileHit(2L, "random_doc.pdf")

    // Exact filename match ("meeting notes" -> Meeting Notes.pdf) stays ahead of semantic-only app!
    val withExact = AppBlendPolicy.blendQuickItems(
      lexicalApps = emptyList(),
      semanticApps = listOf(notesApp),
      fileHits = listOf(exactFile, looseFile),
      query = "meeting notes",
    )
    assertEquals(listOf("file:1", "app:com.example.notes", "file:2"), withExact.map { it.key })

    // No exact filename match ("music production") -> semantic app leads right at top!
    val noExact = AppBlendPolicy.blendQuickItems(
      lexicalApps = emptyList(),
      semanticApps = listOf(flApp),
      fileHits = listOf(looseFile),
      query = "music production",
    )
    assertEquals(listOf("app:com.imageline.FLM", "file:2"), noExact.map { it.key })

    // Main feed blend also keeps exact-filename files ahead of semantic-only apps
    val fileFeed = buildResultFeed(listOf(exactFile, looseFile), strongCount = 2, weakExpanded = false)
    val mainExact = blendMainFeedWithApps(emptyList(), listOf(notesApp), listOf(exactFile, looseFile), fileFeed, "meeting notes")
    assertEquals("f1", mainExact.first { it !is FeedItem.Header }.key)
    assertEquals("app-com.example.notes", mainExact.last().key)

    val mainSpire = blendMainFeedWithApps(emptyList(), listOf(flApp), listOf(looseFile), buildResultFeed(listOf(looseFile), 1, false), "music production")
    assertEquals("app-com.imageline.FLM", mainSpire.first { it !is FeedItem.Header }.key)
  }

  @Test fun quickAndMainViewModelsBlendStage1AndStage2RespectLockscreenAndRefreshOnReadyGeneration() = runTest(dispatcher) {
    val synth = app("SynthStudio", "com.example.synth", "Music & Audio")
    val readyGen = MutableStateFlow(0)
    var semReady = false
    val service = object : AppSearchService {
      override val readyGeneration: StateFlow<Int> = readyGen
      override val semanticReady: Boolean get() = semReady
      override fun searchLexicalMixed(query: String, limit: Int): List<AppSearchEntry> =
        if (query.startsWith("syn", ignoreCase = true)) listOf(synth) else emptyList()
      override suspend fun searchSemanticMixed(query: String, limit: Int, excludePackageNames: Set<String>): List<AppSearchEntry> =
        if (semReady && query.equals("music production", ignoreCase = true) && synth.packageName !in excludePackageNames) listOf(synth) else emptyList()
    }

    // 1. Locked QuickSearchViewModel must NEVER expose apps
    val lockedVm = QuickSearchViewModel(stubEngine(), initialBlocked = true, appSearch = service, ioDispatcher = dispatcher)
    lockedVm.setQuery("synth")
    advanceUntilIdle()
    assertTrue("Locked Quick panel must show 0 apps", lockedVm.state.value.resolvedItems.isEmpty())

    // 2. Unlocked QuickSearchViewModel surfaces Stage-1 lexical app even with 0 files, and reacts to readyGeneration for Stage-2!
    val quickVm = QuickSearchViewModel(stubEngine(filesSearchable = 0), appSearch = service, ioDispatcher = dispatcher)
    quickVm.setQuery("synth")
    advanceUntilIdle()
    assertEquals(listOf("app:com.example.synth"), quickVm.state.value.resolvedItems.map { it.key })
    assertFalse("Matched app must suppress nothingFound", quickVm.state.value.nothingFound)
    assertFalse("Matched app must suppress notSetUp", quickVm.state.value.notSetUp)

    // Non-ALL filter suppresses apps
    quickVm.setFilter(KindFilter.PHOTOS)
    advanceUntilIdle()
    assertTrue("Photos chip must not show apps", quickVm.state.value.resolvedItems.none { it is QuickDisplayItem.App })

    // Back to ALL, semantic query before vectors ready -> 0 apps, then readyGeneration bumps -> SynthStudio appears!
    quickVm.setFilter(KindFilter.ALL)
    quickVm.setQuery("music production")
    advanceUntilIdle()
    assertTrue(quickVm.state.value.resolvedItems.isEmpty())

    semReady = true
    readyGen.value = 1
    advanceUntilIdle()
    assertEquals(listOf("app:com.example.synth"), quickVm.state.value.resolvedItems.map { it.key })

    // 3. Main SearchViewModel blends Stage-2 semantic apps and respects KindFilter
    val mainVm = SearchViewModel(stubEngine(), feedDispatcher = dispatcher, appSearch = service)
    mainVm.setQuery("music production")
    advanceUntilIdle()
    assertTrue("Main Search must include semantic app row", mainVm.state.value.feed.any { it is FeedItem.AppRow && it.app.packageName == synth.packageName })
    assertFalse(mainVm.state.value.nothingFound)

    mainVm.setFilter(KindFilter.DOCUMENTS)
    advanceUntilIdle()
    assertTrue("Documents chip in Main Search must suppress apps", mainVm.state.value.feed.none { it is FeedItem.AppRow })
  }
}
