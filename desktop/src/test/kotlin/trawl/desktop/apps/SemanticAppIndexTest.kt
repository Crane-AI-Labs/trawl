package trawl.desktop.apps

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.KindFilter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import trawl.desktop.Os
import trawl.desktop.shell.ControllerQuickSearch
import trawl.desktop.shell.QuickHit
import trawl.desktop.ui.MainApps

class SemanticAppIndexTest {
  private val tmpDirs = ArrayList<File>()

  private fun tmpDir(prefix: String): File =
    Files.createTempDirectory(prefix).toFile().canonicalFile.also { tmpDirs += it }

  @AfterTest fun cleanUp() {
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

  private fun makeXmlMacApp(root: File, bundleFolder: String, plistXml: String): File {
    val bundle = File(root, "$bundleFolder.app")
    val contents = File(bundle, "Contents").apply { mkdirs() }
    File(contents, "Info.plist").writeText(plistXml, StandardCharsets.UTF_8)
    return bundle
  }

  @Test fun macXmlPlistExtractsCategoryDocTypesUtisUrlSchemesAndCleanDescription() {
    val root = tmpDir("trawl-semapp-mac-xml")
    makeXmlMacApp(
      root,
      "SynthLab 2026",
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <plist version="1.0">
      <dict>
        <key>CFBundleDisplayName</key><string>SynthLab</string>
        <key>CFBundleIdentifier</key><string>com.example.synthlab</string>
        <key>LSApplicationCategoryType</key><string>public.app-category.music</string>
        <key>CFBundleGetInfoString</key><string>5.1.0 2026-03-17, Modular Audio Workstation, Copyright © 2020-2026 SynthLab Audio. All rights reserved.</string>
        <key>CFBundleDocumentTypes</key>
        <array>
          <dict>
            <key>CFBundleTypeName</key><string>SynthLab Project</string>
            <key>CFBundleTypeExtensions</key><array><string>slp</string><string>mid</string><string>wav</string></array>
          </dict>
          <dict>
            <key>CFBundleTypeName</key><string>All Files</string>
            <key>CFBundleTypeExtensions</key><array><string>*</string></array>
          </dict>
        </array>
        <key>UTExportedTypeDeclarations</key>
        <array>
          <dict>
            <key>UTTypeDescription</key><string>MIDI Patch Bank</string>
          </dict>
        </array>
      </dict>
      </plist>
      """.trimIndent(),
    )
    makeXmlMacApp(
      root,
      "WebSurf",
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <plist version="1.0">
      <dict>
        <key>CFBundleName</key><string>WebSurf</string>
        <key>CFBundleIdentifier</key><string>com.example.websurf</string>
        <key>CFBundleURLTypes</key>
        <array>
          <dict>
            <key>CFBundleURLSchemes</key><array><string>http</string><string>https</string></array>
          </dict>
        </array>
      </dict>
      </plist>
      """.trimIndent(),
    )

    val apps = AppCatalog(os = Os.MAC, rootsProvider = { listOf(root) }).apps()
    assertEquals(2, apps.size)
    val synth = apps.first { it.name == "SynthLab" }
    assertEquals("Music & Audio", synth.categoryLabel)
    assertEquals("SynthLab 2026", synth.fileStem)
    assertTrue(synth.mtimeMs > 0L)
    assertTrue("Music & Audio" in synth.semanticProfile, "Expected category in profile: ${synth.semanticProfile}")
    assertTrue("SynthLab Project" in synth.semanticProfile, "Expected doc type in profile: ${synth.semanticProfile}")
    assertTrue("MIDI Patch Bank" in synth.semanticProfile, "Expected exported UTI in profile: ${synth.semanticProfile}")
    assertTrue(".slp" in synth.semanticProfile && ".mid" in synth.semanticProfile)
    assertFalse("All Files" in synth.semanticProfile, "Generic 'All Files' must be stripped")
    assertFalse("Copyright" in synth.semanticProfile, "Copyright boilerplate must be stripped")
    assertTrue(synth.semanticProfile.length <= 320)

    val browser = apps.first { it.name == "WebSurf" }
    assertTrue("Web browser" in browser.semanticProfile, "Expected IANA http/https capability: ${browser.semanticProfile}")
    assertEquals("Board Games", AppCatalog.humanizeMacCategory("public.app-category.board-games"))
    assertEquals("", AppCatalog.humanizeMacCategory("Unknown"))
  }

  @Test fun linuxDesktopEntryExtractsGenericNameCommentCategoriesKeywordsAndMimeTypes() {
    val root = tmpDir("trawl-semapp-linux")
    File(root, "ardour.desktop").writeText(
      """
      [Desktop Entry]
      Type=Application
      Name=Ardour
      GenericName=Digital Audio Workstation
      Comment=Record, mix and master multi-track audio and MIDI
      Categories=AudioVideo;Audio;Midi;Sequencer;GTK;X-CustomTag;
      Keywords=daw;music;recording;beat;
      MimeType=audio/x-wav;audio/midi;application/x-ardour;
      Exec=/usr/bin/ardour %U
      """.trimIndent(),
      StandardCharsets.UTF_8,
    )

    val apps = AppCatalog(os = Os.LINUX, rootsProvider = { listOf(root) }).apps()
    assertEquals(1, apps.size)
    val ardour = apps.single()
    assertEquals("Audio & Video", ardour.categoryLabel)
    assertTrue("Digital Audio Workstation" in ardour.semanticProfile, ardour.semanticProfile)
    assertTrue("MIDI & Music Production" in ardour.semanticProfile, ardour.semanticProfile)
    assertTrue("Keywords: daw, music, recording, beat" in ardour.semanticProfile, ardour.semanticProfile)
    assertTrue("Supports: Audio" in ardour.semanticProfile, ardour.semanticProfile)
    assertFalse("GTK" in ardour.semanticProfile, "Toolkit meta-category GTK must be skipped")
    assertFalse("X-CustomTag" in ardour.semanticProfile, "X-* custom category must be skipped")
  }

  @Test fun windowsLnkExtractsParentCategoryAndShellLinkDescription() {
    val root = tmpDir("trawl-semapp-win")
    val sub = File(root, "Audio Production").apply { mkdirs() }
    val desc = "Beat & Synthesizer Studio"
    val descBytes = desc.toByteArray(StandardCharsets.UTF_16LE)
    val lnkBytes = ByteBuffer.allocate(76 + 2 + descBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
      putInt(0, 0x0000004C) // HeaderSize
      putInt(20, 0x04 or 0x80) // HasName | IsUnicode
      putShort(76, desc.length.toShort())
      position(78)
      put(descBytes)
    }.array()
    File(sub, "BeatBox.lnk").writeBytes(lnkBytes)

    val apps = AppCatalog(os = Os.WINDOWS, rootsProvider = { listOf(root) }).apps()
    assertEquals(1, apps.size)
    val app = apps.single()
    assertEquals("Audio Production", app.categoryLabel)
    assertTrue("Audio Production" in app.semanticProfile, app.semanticProfile)
    assertTrue("Beat & Synthesizer Studio" in app.semanticProfile, app.semanticProfile)

    // Regression: corrupt .lnk with linkInfoSize = Int.MAX_VALUE must NOT overflow `pos` or throw IndexOutOfBoundsException!
    val malformedMaxInt = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN).apply {
      putInt(0, 0x0000004C)
      putInt(20, 0x02 or 0x04 or 0x80) // HasLinkInfo | HasName | IsUnicode
      putInt(76, Int.MAX_VALUE) // linkInfoSize = 0x7FFFFFFF -> would overflow pos + linkInfoSize to negative!
    }.array()
    assertEquals(null, AppCatalog.parseWindowsLnkDescriptionBytes(malformedMaxInt))

    val malformedZeroLinkInfo = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN).apply {
      putInt(0, 0x0000004C)
      putInt(20, 0x02 or 0x04)
      putInt(76, 0) // invalid linkInfoSize < 4
    }.array()
    assertEquals(null, AppCatalog.parseWindowsLnkDescriptionBytes(malformedZeroLinkInfo))

    val malformedIdList = ByteBuffer.allocate(84).order(ByteOrder.LITTLE_ENDIAN).apply {
      putInt(0, 0x0000004C)
      putInt(20, 0x01 or 0x04)
      putShort(76, 0x7FFF.toShort()) // idListSize exceeds remaining bytes
    }.array()
    assertEquals(null, AppCatalog.parseWindowsLnkDescriptionBytes(malformedIdList))
  }

  @Test fun cacheRoundTripAndIncrementalSyncReembedsOnlyChangedOrNewApps() = runBlocking {
    val appsRoot = tmpDir("trawl-semapp-cache-apps")
    val cacheDir = tmpDir("trawl-semapp-cache-data")
    val cacheFile = File(cacheDir, SemanticAppIndex.CACHE_FILE_NAME)

    val app1 = makeXmlMacApp(
      appsRoot,
      "BeatForge",
      "<plist><dict><key>CFBundleName</key><string>BeatForge</string><key>LSApplicationCategoryType</key><string>public.app-category.music</string></dict></plist>",
    )
    makeXmlMacApp(
      appsRoot,
      "CodeCraft",
      "<plist><dict><key>CFBundleName</key><string>CodeCraft</string><key>LSApplicationCategoryType</key><string>public.app-category.developer-tools</string></dict></plist>",
    )

    val catalog = AppCatalog(os = Os.MAC, rootsProvider = { listOf(appsRoot) })
    val embedCalls = AtomicInteger(0)
    fun fakeEmbed(title: String, @Suppress("UNUSED_PARAMETER") text: String): FloatArray {
      embedCalls.incrementAndGet()
      return when {
        "BeatForge" in title -> unitVec(64, 0 to 1f)
        "CodeCraft" in title -> unitVec(64, 1 to 1f)
        else -> unitVec(64, 2 to 1f)
      }
    }

    val idx1 = SemanticAppIndex(cacheFile, catalog)
    assertEquals(0, idx1.readyGeneration.value)
    assertEquals(2, idx1.sync("fp-v1", ::fakeEmbed))
    assertEquals(1, idx1.readyGeneration.value, "sync() must bump readyGeneration so open UI refreshes")
    assertEquals(2, embedCalls.get())
    assertTrue(cacheFile.isFile)

    // Cold reload from disk cache without calling embedder at all.
    val idx2 = SemanticAppIndex(cacheFile, catalog)
    assertEquals(0, idx2.readyGeneration.value)
    assertEquals(2, idx2.loadCached("fp-v1"))
    assertEquals(1, idx2.readyGeneration.value, "loadCached() must bump readyGeneration")
    assertEquals(2, idx2.sync("fp-v1", ::fakeEmbed))
    assertEquals(2, embedCalls.get(), "Unchanged apps MUST NOT be re-embedded")

    // Install a 3rd app -> ONLY the 1 new app should be embedded!
    makeXmlMacApp(
      appsRoot,
      "ClipStudio",
      "<plist><dict><key>CFBundleName</key><string>ClipStudio</string><key>LSApplicationCategoryType</key><string>public.app-category.video</string></dict></plist>",
    )
    catalog.invalidate()
    assertEquals(3, idx2.sync("fp-v1", ::fakeEmbed))
    assertEquals(3, embedCalls.get(), "Expected exactly 1 incremental embed for newly installed app")

    // Update BeatForge's Info.plist -> ONLY BeatForge re-embeds!
    val plist1 = File(app1, "Contents/Info.plist")
    plist1.writeText(
      "<plist><dict><key>CFBundleName</key><string>BeatForge</string><key>LSApplicationCategoryType</key><string>public.app-category.music</string><key>CFBundleGetInfoString</key><string>Audio Synthesizer</string></dict></plist>",
    )
    catalog.invalidate()
    assertEquals(3, idx2.sync("fp-v1", ::fakeEmbed))
    assertEquals(4, embedCalls.get(), "Expected exactly 1 incremental embed for updated app")

    // Changing model fingerprint invalidates all cached vectors cleanly.
    assertEquals(3, idx2.sync("fp-v2", ::fakeEmbed))
    assertEquals(7, embedCalls.get(), "Model fingerprint change must re-embed all 3 apps")
  }

  @Test fun cslsHubnessSuppressesGenericHubAndPrecisionGateRejectsFlatFileOnlyCloud() = runBlocking {
    val appsRoot = tmpDir("trawl-semapp-csls-apps")
    val cacheFile = File(tmpDir("trawl-semapp-csls-data"), SemanticAppIndex.CACHE_FILE_NAME)

    // 32 apps in an anisotropic cone (axis 0 = shared cone baseline so hubnessActive == true):
    //  - GenericHub sits close to the cone center + leaks slightly onto every topic axis (high local hubness r_K!)
    //  - SynthStudio sits sharply on music axis 1
    //  - 30 background apps spread across orthogonal axes 2..31 inside the shared cone
    makeXmlMacApp(appsRoot, "GenericHub", "<plist><dict><key>CFBundleName</key><string>GenericHub</string></dict></plist>")
    makeXmlMacApp(appsRoot, "SynthStudio", "<plist><dict><key>CFBundleName</key><string>SynthStudio</string></dict></plist>")
    for (i in 0 until 30) {
      makeXmlMacApp(appsRoot, "UtilApp$i", "<plist><dict><key>CFBundleName</key><string>UtilApp$i</string></dict></plist>")
    }

    val dim = 64
    val catalog = AppCatalog(os = Os.MAC, rootsProvider = { listOf(appsRoot) })
    val idx = SemanticAppIndex(cacheFile, catalog)
    val synced = idx.sync("fp-csls") { title, _ ->
      when {
        "GenericHub" in title -> unitVec(dim, 0 to 0.90f, 1 to 0.43f) // closer to cone mean -> huge hubness r_K
        "SynthStudio" in title -> unitVec(dim, 0 to 0.62f, 1 to 0.78f) // domain-specific music spire!
        else -> {
          val n = title.removePrefix("UtilApp").toIntOrNull() ?: 0
          unitVec(dim, 0 to 0.80f, (2 + (n % 28)) to 0.60f)
        }
      }
    }
    assertEquals(32, synced)
    assertTrue(idx.hubnessActive, "Expected CSLS hubness guard active for 32 anisotropic apps")

    // Positive query aligned with music axis 1 (inside the cone): SynthStudio MUST rank #1 ahead of GenericHub!
    val musicQueryVec = unitVec(dim, 0 to 0.55f, 1 to 0.83f)
    val musicHits = idx.searchSemantic(musicQueryVec, "music production", limit = 3, mixedMode = true)
    assertTrue(musicHits.isNotEmpty(), "Expected strong music production hit")
    assertEquals("SynthStudio", musicHits[0].app.name, "CSLS must rank domain-specific SynthStudio #1; got ${musicHits.map { it.app.name }}")

    // Negative file-only query ("invoice") pointing purely along shared cone baseline + unseen axis 50:
    // Flat muddy cosine cloud across all 32 apps (low z-score) -> MUST return 0 apps in mixedMode!
    val invoiceQueryVec = unitVec(dim, 0 to 0.72f, 50 to 0.69f)
    val invoiceHits = idx.searchSemantic(invoiceQueryVec, "invoice", limit = 3, mixedMode = true)
    assertTrue(invoiceHits.isEmpty(), "File-only query 'invoice' must return 0 apps in mixed mode; got $invoiceHits")

    // Pure numeric/date and generic file-kind queries MUST always return 0 apps in mixed mode.
    assertTrue(idx.searchSemantic(musicQueryVec, "2026", limit = 3, mixedMode = true).isEmpty())
    assertTrue(idx.searchSemantic(musicQueryVec, "2026-12-03", limit = 3, mixedMode = true).isEmpty())
    assertTrue(idx.searchSemantic(musicQueryVec, "photo", limit = 3, mixedMode = true).isEmpty())

    // MainApps.matchSemantic respects existing deduplication & KindFilter guards.
    val synthEntry = musicHits[0].app
    val dedup = MainApps.matchSemantic(
      semanticIndex = idx,
      queryVec = musicQueryVec,
      rawQuery = "music production",
      filter = KindFilter.ALL,
      appsOnlyChip = false,
      hasDate = false,
      hasSimilar = false,
      hasSubType = false,
      existing = listOf(synthEntry),
    )
    assertFalse(dedup.any { it.syntheticId == synthEntry.syntheticId }, "Already-matched lexical app must be deduped")
    assertTrue(
      MainApps.matchSemantic(idx, musicQueryVec, "music production", KindFilter.DOCUMENTS, false, false, false, false, emptyList()).isEmpty(),
      "Non-ALL KindFilter must suppress mixed semantic apps",
    )
  }

  @Test fun quickSearchBlendKeepsLexicalAppsFirstAndProtectsExactFilenameMatches() {
    val lexApp = QuickHit.ofApp(AppEntry("Notes", "/System/Applications/Notes.app", os = Os.MAC))
    val semApp = QuickHit.ofApp(AppEntry("FL Studio", "/Applications/FL Studio 2025.app", os = Os.MAC))
    val exactFile = QuickHit(
      IndexedFile(
        id = 1L,
        uri = "file:///var/tmp/trawl-u/Meeting Notes.pdf",
        relativePath = "Documents/",
        name = "Meeting Notes.pdf",
        kind = FileKind.PDF,
        mimeType = "application/pdf",
        sizeBytes = 1024L,
        modifiedMillis = 1000L,
      ),
      snippet = "agenda",
    )
    val looseFile = QuickHit(
      IndexedFile(
        id = 2L,
        uri = "file:///var/tmp/trawl-u/random.pdf",
        relativePath = "Documents/",
        name = "random.pdf",
        kind = FileKind.PDF,
        mimeType = "application/pdf",
        sizeBytes = 1024L,
        modifiedMillis = 1000L,
      ),
      snippet = "some note",
    )

    // When a file literally matches every query word ("meeting notes"), exact file stays ahead of semantic-only app!
    val withExact = ControllerQuickSearch.blendAppsAndFiles(
      lexicalApps = emptyList(),
      semanticApps = listOf(lexApp),
      filesRanked = listOf(exactFile, looseFile),
      query = "meeting notes",
    )
    assertEquals(listOf(exactFile.file.id, lexApp.file.id, looseFile.file.id), withExact.map { it.file.id })

    // When NO file matches all query words ("music production"), semantic app surfaces right at the top!
    val noExact = ControllerQuickSearch.blendAppsAndFiles(
      lexicalApps = emptyList(),
      semanticApps = listOf(semApp),
      filesRanked = listOf(looseFile),
      query = "music production",
    )
    assertEquals(listOf(semApp.file.id, looseFile.file.id), noExact.map { it.file.id })
  }
}
