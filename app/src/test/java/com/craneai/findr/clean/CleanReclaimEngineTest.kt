package com.craneai.findr.clean

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.index.CrawlRecord
import com.craneai.findr.index.FileState
import com.craneai.findr.index.IndexStore
import com.craneai.findr.index.Modality
import com.craneai.findr.index.Segment
import com.craneai.findr.index.SegmentKind
import java.io.File
import java.nio.file.Files
import java.util.Random
import kotlin.math.sqrt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanReclaimEngineTest {
  private val tmpDirs = ArrayList<File>()

  private fun tmpDir(prefix: String): File =
    Files.createTempDirectory(prefix).toFile().canonicalFile.also { tmpDirs += it }

  @After fun cleanUp() {
    tmpDirs.forEach { it.deleteRecursively() }
    tmpDirs.clear()
  }

  private fun unitVec(seed: Int, dim: Int = 768, eps: Float = 0f): FloatArray {
    val v = FloatArray(dim)
    v[seed % dim] = 1f
    v[(seed + 1) % dim] = eps
    var sq = 0.0
    for (x in v) sq += x.toDouble() * x
    val inv = (1.0 / sqrt(sq)).toFloat()
    for (i in v.indices) v[i] *= inv
    return v
  }

  private fun insertFile(
    store: IndexStore,
    msId: Long,
    file: File,
    relFolder: String,
    kind: FileKind,
    mtime: Long,
    width: Int? = null,
    height: Int? = null,
    sizeOverride: Long? = null,
  ): Long {
    val size = sizeOverride ?: file.length()
    store.upsertFromCrawl(
      listOf(
        CrawlRecord(
          volume = "external_primary",
          mediaStoreId = msId,
          uri = file.toURI().toString(),
          relativePath = relFolder,
          name = file.name,
          kind = kind,
          mimeType = null,
          sizeBytes = size,
          modifiedMillis = mtime,
          width = width,
          height = height,
          dateMillis = mtime,
        ),
      ),
    )
    return store.knownMediaStoreIds("external_primary")[msId]!!
  }

  @Test fun duplicateScannerDetectsExactDuplicatesRanksSmartKeepAndProtectsMlCodeDawAndAppNoise() {
    val root = tmpDir("trawl-clean-exact")
    val dbDir = tmpDir("trawl-clean-exact-db")
    val cacheFile = File(dbDir, "clean_hashes_v1.bin")
    val store = IndexStore.open(dbDir)
    try {
      val now = 1_765_000_000_000L
      val oldMs = now - 45L * 86_400_000L

      // 1. Clean organized folder vs copy-suffixed folder + Download duplicate
      val payloadA = ByteArray(20_000) { (it * 31).toByte() }
      val fClean = File(root, "Documents/Taxes/Tax_Return.pdf").apply { parentFile!!.mkdirs(); writeBytes(payloadA) }
      val fCopyDir = File(root, "Documents/Taxes 2/Tax_Return.pdf").apply { parentFile!!.mkdirs(); writeBytes(payloadA) }
      val fDownload = File(root, "Download/Tax_Return (1).pdf").apply { parentFile!!.mkdirs(); writeBytes(payloadA) }
      val idClean = insertFile(store, 1L, fClean, "Documents/Taxes/", FileKind.PDF, now - 10_000L)
      val idCopyDir = insertFile(store, 2L, fCopyDir, "Documents/Taxes 2/", FileKind.PDF, now - 10_000L)
      val idDownload = insertFile(store, 3L, fDownload, "Download/", FileKind.PDF, now - 10_000L)

      // 2. All-protected exact dup across two ML model folders -> MUST BE OMITTED!
      val tokBytes = """{"model_type":"gemma","vocab":12345}""".toByteArray()
      val ml1 = File(root, "Download/llamaA/tokenizer.json").apply { parentFile!!.mkdirs(); writeBytes(tokBytes) }
      val ml2 = File(root, "Download/llamaB/tokenizer.json").apply { parentFile!!.mkdirs(); writeBytes(tokBytes) }
      insertFile(store, 4L, ml1, "Download/llamaA/", FileKind.DOCUMENT, now)
      insertFile(store, 5L, ml2, "Download/llamaB/", FileKind.DOCUMENT, now)

      // 3. Mixed repo copy + loose Download copy -> repo copy pinned KEEP · Project file!
      val iconBytes = ByteArray(16_000) { (it * 17 + 5).toByte() }
      val repoDir = File(root, "Projects/trawl-site").apply { mkdirs() }
      File(repoDir, "package.json").writeText("{}")
      val repoIcon = File(repoDir, "public/icon.png").apply { parentFile!!.mkdirs(); writeBytes(iconBytes) }
      val looseIcon = File(root, "Download/icon.png").apply { parentFile!!.mkdirs(); writeBytes(iconBytes) }
      val idRepoIcon = insertFile(store, 6L, repoIcon, "Projects/trawl-site/public/", FileKind.IMAGE, now)
      val idLooseIcon = insertFile(store, 7L, looseIcon, "Download/", FileKind.IMAGE, now)

      // 4. App export noise (superwhisper recordings meta.json) -> MUST BE OMITTED!
      val metaBytes = """{"duration":12.3}""".toByteArray()
      val sw1 = File(root, "Download/superwhisper/recordings/a/meta.json").apply { parentFile!!.mkdirs(); writeBytes(metaBytes) }
      val sw2 = File(root, "Download/superwhisper/recordings/b/meta.json").apply { parentFile!!.mkdirs(); writeBytes(metaBytes) }
      insertFile(store, 8L, sw1, "Download/superwhisper/recordings/a/", FileKind.DOCUMENT, now)
      insertFile(store, 9L, sw2, "Download/superwhisper/recordings/b/", FileKind.DOCUMENT, now)

      // 5. Old screenshot (>= 30d): ordinary one included, code-repo screenshot excluded!
      val userShot = File(root, "Pictures/Screenshots/Screenshot_old.png").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3, 4)) }
      val repoShot = File(repoDir, "docs/Screenshot_repo.png").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(5, 6, 7, 8)) }
      val idUserShot = insertFile(store, 10L, userShot, "Pictures/Screenshots/", FileKind.SCREENSHOT, oldMs)
      insertFile(store, 11L, repoShot, "Projects/trawl-site/docs/", FileKind.SCREENSHOT, oldMs)

      // 6. Large file (>= 25 MB): ordinary video included, ML safetensors excluded!
      val bigVideo = File(root, "Movies/Holiday_4K.mp4").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(9, 9)) }
      val bigWeights = File(root, "Download/gemma.safetensors").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(8, 8)) }
      val idBigVideo = insertFile(store, 12L, bigVideo, "Movies/", FileKind.VIDEO, now, sizeOverride = 32L * 1024L * 1024L)
      insertFile(store, 13L, bigWeights, "Download/", FileKind.OTHER, now, sizeOverride = 90L * 1024L * 1024L)

      val scanner = DuplicateScanner(store, storageRoot = root, hashCacheFile = cacheFile)
      val snap = scanner.scanSnapshot(nowMs = now)

      // Exact duplicates: only 2 groups (Tax_Return + mixed icon); ML tokenizers and superwhisper omitted!
      assertEquals(2, snap.exactGroups.size)

      val taxGroup = snap.exactGroups.first { g -> g.items.any { it.file.id == idClean } }
      assertEquals(idClean, taxGroup.items.first().file.id)
      assertTrue(taxGroup.items.first().keepRecommended)
      assertEquals(KeepReason.ORGANIZED_FOLDER, taxGroup.items.first().keepReason)
      assertEquals(setOf(idCopyDir, idDownload), taxGroup.items.filterNot { it.keepRecommended }.map { it.file.id }.toSet())
      assertEquals(payloadA.size.toLong() * 2L, taxGroup.reclaimableBytes)

      val iconGroup = snap.exactGroups.first { g -> g.items.any { it.file.id == idRepoIcon } }
      val repoItem = iconGroup.items.first { it.file.id == idRepoIcon }
      val looseItem = iconGroup.items.first { it.file.id == idLooseIcon }
      assertTrue(repoItem.keepRecommended)
      assertEquals(KeepReason.PROJECT_ASSET, repoItem.keepReason)
      assertFalse(looseItem.keepRecommended)
      assertEquals(iconBytes.size.toLong(), iconGroup.reclaimableBytes)

      // Old screenshots & large files both respect DuplicateSafetyGuard!
      assertEquals(listOf(idUserShot), snap.oldScreenshots.map { it.id })
      assertEquals(listOf(idBigVideo), snap.largeFiles.map { it.id })

      // Second scan hits hash cache with 0 disk recomputations!
      val second = scanner.scanExact()
      assertTrue("Expected cache hits on repeat scan", second.stats.cacheHits > 0)
      assertEquals(0, second.stats.diskPrehashesComputed)
      assertEquals(0, second.stats.diskFullHashesComputed)
    } finally {
      store.close()
    }
  }

  @Test fun similarPhotoScannerClustersNearDuplicatesProtectsReposAndHandlesZeroVectorsForGo() {
    val root = tmpDir("trawl-clean-similar")
    val dbDir = tmpDir("trawl-clean-similar-db")
    val store = IndexStore.open(dbDir)
    try {
      // Zero-vector Android Go check first
      val goResult = SimilarPhotoScanner(store, storageRoot = root).findSimilarPhotoGroups()
      assertEquals(0, goResult.vectorsLoaded)
      assertTrue(goResult.groups.isEmpty())

      val now = 1_765_000_000_000L
      val burst1 = File(root, "DCIM/Camera/IMG_001.jpg").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
      val burst2 = File(root, "DCIM/Camera/IMG_002.jpg").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 4)) }
      val idB1 = insertFile(store, 20L, burst1, "DCIM/Camera/", FileKind.IMAGE, now - 2000L, width = 4000, height = 3000)
      val idB2 = insertFile(store, 21L, burst2, "DCIM/Camera/", FileKind.IMAGE, now - 1000L, width = 2000, height = 1500)

      // Cross-repo similar images -> MUST BE OMITTED!
      val repoA = File(root, "Projects/appA").apply { mkdirs() }.also { File(it, ".git").mkdirs() }
      val repoB = File(root, "Projects/appB").apply { mkdirs() }.also { File(it, ".git").mkdirs() }
      val imgA = File(repoA, "hero.png").apply { writeBytes(byteArrayOf(5, 6)) }
      val imgB = File(repoB, "hero.png").apply { writeBytes(byteArrayOf(5, 7)) }
      val idA = insertFile(store, 22L, imgA, "Projects/appA/", FileKind.IMAGE, now)
      val idB = insertFile(store, 23L, imgB, "Projects/appB/", FileKind.IMAGE, now)

      // Mixed repo + loose Download similar image -> repo pinned PROJECT_ASSET!
      val imgRepo = File(repoA, "banner.png").apply { writeBytes(byteArrayOf(8, 9)) }
      val imgLoose = File(root, "Download/banner_copy.png").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(8, 10)) }
      val idRepo = insertFile(store, 24L, imgRepo, "Projects/appA/", FileKind.IMAGE, now)
      val idLoose = insertFile(store, 25L, imgLoose, "Download/", FileKind.IMAGE, now)

      // Save visual embeddings (cos >= 0.99 within each pair, orthogonal across pairs)
      store.saveSegments(idB1, listOf(Segment(SegmentKind.IMAGE, Modality.IMAGE, null, vector = unitVec(1, eps = 0.0f))), FileState.UNDERSTOOD)
      store.saveSegments(idB2, listOf(Segment(SegmentKind.IMAGE, Modality.IMAGE, null, vector = unitVec(1, eps = 0.05f))), FileState.UNDERSTOOD)
      store.saveSegments(idA, listOf(Segment(SegmentKind.IMAGE, Modality.IMAGE, null, vector = unitVec(10, eps = 0.0f))), FileState.UNDERSTOOD)
      store.saveSegments(idB, listOf(Segment(SegmentKind.IMAGE, Modality.IMAGE, null, vector = unitVec(10, eps = 0.02f))), FileState.UNDERSTOOD)
      store.saveSegments(idRepo, listOf(Segment(SegmentKind.IMAGE, Modality.IMAGE, null, vector = unitVec(20, eps = 0.0f))), FileState.UNDERSTOOD)
      store.saveSegments(idLoose, listOf(Segment(SegmentKind.IMAGE, Modality.IMAGE, null, vector = unitVec(20, eps = 0.03f))), FileState.UNDERSTOOD)

      val res = SimilarPhotoScanner(store, storageRoot = root).findSimilarPhotoGroups()
      assertEquals(6, res.vectorsLoaded)
      assertEquals(2, res.groups.size)

      val burstGroup = res.groups.first { g -> g.items.any { it.file.id == idB1 } }
      assertEquals(idB1, burstGroup.items.first().file.id)
      assertEquals(KeepReason.HIGHEST_RES, burstGroup.items.first().keepReason)

      val mixedGroup = res.groups.first { g -> g.items.any { it.file.id == idRepo } }
      val pinned = mixedGroup.items.first { it.file.id == idRepo }
      assertTrue(pinned.keepRecommended)
      assertEquals(KeepReason.PROJECT_ASSET, pinned.keepReason)
      assertFalse(mixedGroup.items.first { it.file.id == idLoose }.keepRecommended)
    } finally {
      store.close()
    }
  }

  @Test fun safeTrashHelperDropsZeroByteAllKeeperGroupsAndDeletesDirectFiles() {
    val root = tmpDir("trawl-clean-trash")
    val loose = File(root, "Download/dup.pdf").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3, 4)) }
    fun mk(id: Long, f: File, size: Long) = IndexedFile(
      id = id,
      uri = f.toURI().toString(),
      relativePath = "Download/",
      name = f.name,
      kind = FileKind.PDF,
      mimeType = "application/pdf",
      sizeBytes = size,
      modifiedMillis = 1_760_000_000_000L,
    )
    val fRepoA = mk(1L, File(root, "Projects/a/dup.pdf"), 1024L)
    val fRepoB = mk(2L, File(root, "Projects/b/dup.pdf"), 1024L)
    val fLoose = mk(3L, loose, 1024L)

    val group = DuplicateGroup(
      id = "exact:abc",
      kind = CleanBucket.EXACT_DUPLICATES,
      items = listOf(
        CleanGroupItem(fRepoA, keepRecommended = true, keepReason = KeepReason.PROJECT_ASSET),
        CleanGroupItem(fRepoB, keepRecommended = true, keepReason = KeepReason.PROJECT_ASSET),
        CleanGroupItem(fLoose, keepRecommended = false, keepReason = null),
      ),
      reclaimableBytes = 1024L,
    )
    val snap = CleanSnapshot(listOf(group), emptyList(), emptyList(), emptyList(), 3, 0, 5L)

    // Trashing the only loose copy MUST drop the remaining 2-item all-keeper group (zero 0-B ghost groups!)
    val outcome = SafeTrashHelper.deleteDirectFiles(listOf(fLoose), storageRoot = root)
    assertEquals(listOf(3L), outcome.trashedIds)
    assertFalse(loose.exists())

    val pruned = SafeTrashHelper.pruneSnapshot(snap, outcome.trashedIds.toSet())
    assertTrue("All-keeper group must be pruned after last loose copy is trashed", pruned.exactGroups.isEmpty())
  }

  @Test fun mediaStoreTrashableUriAcceptsOnlyMediaCollectionsAndRejectsFileAndDownloadsUris() {
    assertTrue(SafeTrashHelper.isMediaStoreTrashableUri("content://media/external/images/media/123"))
    assertTrue(SafeTrashHelper.isMediaStoreTrashableUri("content://media/external/video/media/456"))
    assertTrue(SafeTrashHelper.isMediaStoreTrashableUri("content://media/external/audio/media/789"))
    assertTrue(SafeTrashHelper.isMediaStoreTrashableUri("content://media/external_primary/images/media/42"))

    // Non-media tables throw IllegalArgumentException in MediaStore.createTrashRequest() — MUST be rejected!
    assertFalse(SafeTrashHelper.isMediaStoreTrashableUri("content://media/external/file/12"))
    assertFalse(SafeTrashHelper.isMediaStoreTrashableUri("content://media/external/downloads/99"))
    assertFalse(SafeTrashHelper.isMediaStoreTrashableUri("file:///storage/emulated/0/Download/a.pdf"))
    assertFalse(SafeTrashHelper.isMediaStoreTrashableUri("fake://1/photo.jpg"))
  }

  @Test fun similarPhotoScannerNeverMixesIncompatibleImageAndClipModalitiesEvenAtSameDimension() {
    val root = tmpDir("trawl-clean-mod-sep")
    val dbDir = tmpDir("trawl-clean-mod-sep-db")
    val store = IndexStore.open(dbDir, dim = 512, quickDim = 512)
    try {
      val now = 1_765_000_000_000L
      val pImg = File(root, "DCIM/Camera/a.jpg").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2)) }
      val pClip = File(root, "DCIM/Camera/b.jpg").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(3, 4)) }
      val idImg = insertFile(store, 30L, pImg, "DCIM/Camera/", FileKind.IMAGE, now)
      val idClip = insertFile(store, 31L, pClip, "DCIM/Camera/", FileKind.IMAGE, now)

      // Deliberately give both identical 512-dim vectors under different modalities (`image` vs `clip`).
      val sameVec = unitVec(7, dim = 512, eps = 0f)
      store.saveSegments(idImg, listOf(Segment(SegmentKind.IMAGE, Modality.IMAGE, null, vector = sameVec)), FileState.UNDERSTOOD)
      store.saveSegments(idClip, listOf(Segment(SegmentKind.IMAGE, Modality.CLIP, null, vector = sameVec)), FileState.UNDERSTOOD)

      val res = SimilarPhotoScanner(store, storageRoot = root).findSimilarPhotoGroups()
      assertEquals(2, res.vectorsLoaded)
      assertTrue("Incompatible image and clip vectors must NEVER be clustered together", res.groups.isEmpty())
    } finally {
      store.close()
    }
  }

  @Test fun splitCompareDecisionsRespectDuplicateSafetyGuardProjectAssets() {
    fun mkItem(id: Long, keep: Boolean, reason: KeepReason?) = CleanGroupItem(
      file = IndexedFile(
        id = id,
        uri = "fake://$id/img.jpg",
        relativePath = "DCIM/Camera/",
        name = "img_$id.jpg",
        kind = FileKind.IMAGE,
        mimeType = "image/jpeg",
        sizeBytes = 2_000_000L,
        modifiedMillis = 1_760_000_000_000L,
      ),
      keepRecommended = keep,
      keepReason = reason,
    )

    // Standard photo pair: Keep Top trashes bottom; Keep Bottom trashes top!
    val topRegular = mkItem(1L, keep = true, reason = KeepReason.HIGHEST_RES)
    val bottomRegular = mkItem(2L, keep = false, reason = null)
    val dTop = com.craneai.findr.ui.clean.SplitCompareDecisions.keepTop(topRegular, bottomRegular)
    assertEquals(setOf(2L), dTop.addToTrash)
    assertEquals(setOf(1L), dTop.removeFromTrash)
    val dBot = com.craneai.findr.ui.clean.SplitCompareDecisions.keepBottom(topRegular, bottomRegular)
    assertEquals(setOf(1L), dBot.addToTrash)
    assertEquals(setOf(2L), dBot.removeFromTrash)

    // Protected PROJECT_ASSET on top: Keep Bottom MUST NEVER add top to Trash!
    val topProject = mkItem(10L, keep = true, reason = KeepReason.PROJECT_ASSET)
    val bottomLoose = mkItem(11L, keep = false, reason = null)
    val dBotProtected = com.craneai.findr.ui.clean.SplitCompareDecisions.keepBottom(topProject, bottomLoose)
    assertTrue("Protected PROJECT_ASSET must NEVER be marked for Trash by Keep Bottom", dBotProtected.addToTrash.isEmpty())
    assertEquals(setOf(11L), dBotProtected.removeFromTrash)
  }

  @Test fun acceleratedSimilarPhotoScannerMatchesBruteForceExactlyAcrossRandomBoundaryVectorsAndModalities() {
    val minCos = SimilarPhotoScanner.DEFAULT_THRESHOLD

    fun normalize(v: FloatArray, scale: Float = 1f): FloatArray {
      var sq = 0.0
      for (x in v) sq += x.toDouble() * x
      val inv = (scale / sqrt(sq)).toFloat()
      for (i in v.indices) v[i] *= inv
      return v
    }

    fun bruteForcePairs(items: List<IndexStore.CleanImageVector>, threshold: Float): Set<Long> {
      val expected = HashSet<Long>()
      for (i in items.indices) {
        val a = items[i]
        for (j in i + 1 until items.size) {
          val b = items[j]
          if (a.modality != b.modality || a.vector.size != b.vector.size || a.vector.isEmpty()) continue
          if (SimilarPhotoScanner.dot(a.vector, b.vector) >= threshold) {
            expected += (i.toLong() shl 32) or (j.toLong() and 0xFFFFFFFFL)
          }
        }
      }
      return expected
    }

    fun fakeItem(id: Long, modality: String, vec: FloatArray) = IndexStore.CleanImageVector(
      file = IndexedFile(
        id = id,
        uri = "fake://$id/p.jpg",
        relativePath = "DCIM/Camera/",
        name = "IMG_$id.jpg",
        kind = FileKind.IMAGE,
        mimeType = "image/jpeg",
        sizeBytes = 1_000_000L,
        modifiedMillis = 1_760_000_000_000L + id,
      ),
      modality = modality,
      vector = vec,
    )

    // Edge cases: N = 0, 1, 2
    assertEquals(0, SimilarPhotoScanner.findAllSimilarPairsExact(emptyList(), minCos, threads = 4).size)
    assertEquals(0, SimilarPhotoScanner.findAllSimilarPairsExact(listOf(fakeItem(1L, "image", unitVec(0, 512))), minCos, threads = 4).size)
    val twoSame = listOf(
      fakeItem(1L, "image", unitVec(2, 512, eps = 0f)),
      fakeItem(2L, "image", unitVec(2, 512, eps = 0.05f)),
    )
    assertEquals(
      bruteForcePairs(twoSame, minCos),
      SimilarPhotoScanner.findAllSimilarPairsExact(twoSame, minCos, threads = 4).toSet(),
    )

    // N = 500 mixed modalities (512-dim clip + 768-dim image) + tight boundary cosines (0.960..0.990) + slight FP16 norm drift!
    val rng = Random(20261204L)
    val items = ArrayList<IndexStore.CleanImageVector>(500)
    fun randUnit(dim: Int, normDrift: Float = 1f): FloatArray =
      normalize(FloatArray(dim) { rng.nextGaussian().toFloat() }, scale = normDrift)

    // Seed explicit boundary pairs around minCos = 0.965f (including tail-heavy vectors!)
    val targetCosines = floatArrayOf(0.950f, 0.9640f, 0.9648f, 0.9652f, 0.9660f, 0.985f, 0.999f)
    var nextId = 1L
    for ((idx, cosVal) in targetCosines.withIndex()) {
      val dim = if (idx % 2 == 0) 512 else 768
      val mod = if (dim == 512) "clip" else "image"
      val base = randUnit(dim)
      val orthRaw = randUnit(dim)
      val proj = SimilarPhotoScanner.dot(base, orthRaw)
      val orth = FloatArray(dim) { d -> orthRaw[d] - proj * base[d] }
      normalize(orth)
      val sinVal = sqrt(1.0 - cosVal.toDouble() * cosVal).toFloat()
      val partner = FloatArray(dim) { d -> cosVal * base[d] + sinVal * orth[d] }
      // Apply tiny +/-0.0003 norm drift simulating FP16 quantization
      normalize(partner, scale = if (idx % 2 == 0) 1.0002f else 0.9998f)
      items += fakeItem(nextId++, mod, base)
      items += fakeItem(nextId++, mod, partner)
    }

    // Add incompatible-modality twin pair with identical 512-dim vector -> MUST NEVER match!
    val twinVec = randUnit(512)
    items += fakeItem(nextId++, "image", twinVec.copyOf())
    items += fakeItem(nextId++, "clip", twinVec.copyOf())

    // Fill to N = 500 with clustered + random background vectors
    val anchors = List(12) { idx ->
      val dim = if (idx < 8) 512 else 768
      val mod = if (dim == 512) "clip" else "image"
      Triple(mod, dim, randUnit(dim))
    }
    while (items.size < 500) {
      if (items.size % 7 == 0) {
        val (mod, dim, anchor) = anchors[items.size % anchors.size]
        val noise = randUnit(dim)
        val perturbed = FloatArray(dim) { d -> 0.985f * anchor[d] + 0.17f * noise[d] }
        normalize(perturbed)
        items += fakeItem(nextId++, mod, perturbed)
      } else {
        val isClip = items.size % 3 != 0
        val dim = if (isClip) 512 else 768
        val mod = if (isClip) "clip" else "image"
        items += fakeItem(nextId++, mod, randUnit(dim))
      }
    }

    val expected = bruteForcePairs(items, minCos)
    assertTrue("Sanity: expected non-trivial cluster matches in 500-vector set", expected.size >= 15)

    val t0 = System.nanoTime()
    val actualParallel = SimilarPhotoScanner.findAllSimilarPairsExact(items, minCos, threads = 4).toSet()
    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
    val actualSingle = SimilarPhotoScanner.findAllSimilarPairsExact(items, minCos, threads = 1).toSet()

    assertEquals("4-thread accelerated scanner MUST match brute-force 100% identically", expected, actualParallel)
    assertEquals("1-thread accelerated scanner MUST match brute-force 100% identically", expected, actualSingle)
    assertTrue("500-vector exact scan should finish well under 5s (took ${elapsedMs}ms)", elapsedMs < 5_000L)
  }

  @Test fun cleanSnapshotCacheHitsOnMatchingFingerprintInvalidatesOnChangeAndNeverPersistsSensitive() {
    val root = tmpDir("trawl-clean-cache-root")
    val dbDir = tmpDir("trawl-clean-cache-db")
    val cacheFile = File(dbDir, CleanSnapshotCache.FILENAME)
    val hashCache = File(dbDir, "clean_hashes_v1.bin")
    val store = IndexStore.open(dbDir)
    try {
      val now = 1_765_000_000_000L
      val payload = ByteArray(18_000) { (it * 19 + 3).toByte() }
      val f1 = File(root, "Documents/Taxes/A.pdf").apply { parentFile!!.mkdirs(); writeBytes(payload) }
      val f2 = File(root, "Download/A_copy.pdf").apply { parentFile!!.mkdirs(); writeBytes(payload) }
      insertFile(store, 101L, f1, "Documents/Taxes/", FileKind.PDF, now - 5000L)
      insertFile(store, 102L, f2, "Download/", FileKind.PDF, now - 5000L)

      val snapCache = CleanSnapshotCache(cacheFile)
      val scanner = DuplicateScanner(store, storageRoot = root, hashCacheFile = hashCache, snapshotCache = snapCache)

      // 1. Sensitive scan MUST NEVER write or create cacheFile on disk!
      val sensSnap = scanner.scanSnapshot(includeSensitive = true, nowMs = now)
      assertEquals(1, sensSnap.exactGroups.size)
      assertFalse("Sensitive snapshot MUST NEVER be persisted to disk cache", cacheFile.exists())

      // 2. Non-sensitive scan populates disk cache; repeat scan hits cache cleanly!
      val firstSnap = scanner.scanSnapshot(includeSensitive = false, nowMs = now)
      assertEquals(1, firstSnap.exactGroups.size)
      assertTrue("Non-sensitive scan should populate persistent snapshot cache", cacheFile.isFile && cacheFile.length() > 0L)

      val fp = store.cleanFingerprint(includeSensitive = false)
      val dayKey = "$fp:d${now / 86_400_000L}"
      val cached = snapCache.readIfFresh(dayKey, includeSensitive = false)
      assertNotNull("Matching day-bucketed fingerprint must hit CleanSnapshotCache", cached)
      assertEquals(firstSnap.exactGroups.size, cached!!.exactGroups.size)
      assertEquals(firstSnap.scannedFiles, cached.scannedFiles)
      assertEquals(firstSnap.exactGroups.first().items.map { it.file.id }, cached.exactGroups.first().items.map { it.file.id })

      // 3. Hard privacy invariant: readIfFresh(includeSensitive = true) ALWAYS returns null even when cache exists!
      assertNull("Sensitive read must NEVER reuse non-sensitive cache", snapCache.readIfFresh(dayKey, includeSensitive = true))

      // 4. Day-bucket rollover: a 29-day-old screenshot cached on Day D automatically refreshes on Day D + 1!
      val twentyNineDaysAgo = now - 29L * 86_400_000L - 3_600_000L
      val shotFile = File(root, "Pictures/Screenshots/Screenshot_border.png").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(7, 8, 9)) }
      val shotId = insertFile(store, 104L, shotFile, "Pictures/Screenshots/", FileKind.SCREENSHOT, twentyNineDaysAgo)
      val dayDSnap = scanner.scanSnapshot(includeSensitive = false, nowMs = now)
      assertTrue("29-day-old screenshot is not yet old on Day D", dayDSnap.oldScreenshots.none { it.id == shotId })
      val dayDPlus1Snap = scanner.scanSnapshot(includeSensitive = false, nowMs = now + 86_400_000L)
      assertEquals("Day rollover (nowMs + 1 day) must miss Day-D cache and surface 30-day-old screenshot", listOf(shotId), dayDPlus1Snap.oldScreenshots.map { it.id })

      // 5. Fingerprint mismatch returns null; adding a file bumps cleanFingerprint automatically!
      assertNull("Mismatched fingerprint must miss cache", snapCache.readIfFresh("$dayKey|stale", includeSensitive = false))
      val f3 = File(root, "Download/A_copy2.pdf").apply { parentFile!!.mkdirs(); writeBytes(payload) }
      insertFile(store, 103L, f3, "Download/", FileKind.PDF, now - 1000L)
      val fpAfter = store.cleanFingerprint(includeSensitive = false)
      val dayKeyAfter = "$fpAfter:d${now / 86_400_000L}"
      assertFalse("Adding a file must change cleanFingerprint", fp == fpAfter)
      assertNull("Old cache must automatically miss after new file added", snapCache.readIfFresh(dayKeyAfter, includeSensitive = false))

      // 6. Next scan refreshes cache to reflect 3 copies; corrupt count fails fast; invalidate() removes cache file!
      val refreshed = scanner.scanSnapshot(includeSensitive = false, nowMs = now)
      assertEquals(3, refreshed.exactGroups.single().items.size)
      // Write a corrupt count (-1) right after header -> readIfFresh MUST fail fast and return null!
      java.io.DataOutputStream(cacheFile.outputStream()).use { dos ->
        dos.writeInt(0x5443534E)
        dos.writeInt(1)
        dos.writeUTF(dayKeyAfter)
        dos.writeInt(0)
        dos.writeInt(0)
        dos.writeLong(0L)
        dos.writeInt(-1)
      }
      assertNull("Corrupt negative group count must fail fast and return null", snapCache.readIfFresh(dayKeyAfter, includeSensitive = false))
      snapCache.invalidate()
      assertFalse("invalidate() must delete cache file from disk", cacheFile.exists())
      assertNull("Invalidated cache must return null", snapCache.readIfFresh(dayKeyAfter, includeSensitive = false))
    } finally {
      store.close()
    }
  }
}
