package com.craneai.findr.clean

import com.craneai.findr.core.FileKind
import com.craneai.findr.core.FindrLog as Log
import com.craneai.findr.core.IndexedFile
import com.craneai.findr.core.rethrowIfCancellationOrFatal
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Persistent app-cache snapshot store for instant repeat opens of the Android Clean Hub across sessions.
 *
 * Security & privacy contract:
 *  - Keyed strictly by `(fingerprint, SCHEMA_VERSION)` from `IndexStore.cleanFingerprint(includeSensitive = false)`.
 *  - **NEVER persists `includeSensitive = true` snapshots to disk** (zero private/sensitive leaks!).
 *  - Atomic temp-file write + `REPLACE_EXISTING` swap; corrupt or version-mismatched files are silently discarded
 *    and recomputed on demand.
 */
class CleanSnapshotCache(
  private val cacheFile: File,
) {
  fun readIfFresh(expectedFingerprint: String, includeSensitive: Boolean): CleanSnapshot? {
    if (includeSensitive || expectedFingerprint.isEmpty() || !cacheFile.isFile || cacheFile.length() <= 0L) {
      return null
    }
    return try {
      DataInputStream(BufferedInputStream(FileInputStream(cacheFile), 16 * 1024)).use { dis ->
        if (dis.readInt() != MAGIC) return null
        if (dis.readInt() != SCHEMA_VERSION) return null
        val fp = dis.readUTF()
        if (fp != expectedFingerprint) return null
        val scannedFiles = dis.readInt()
        val imageVectors = dis.readInt()
        val tookMs = dis.readLong()
        val exactGroups = readGroups(dis)
        val similarGroups = readGroups(dis)
        val largeFiles = readFiles(dis)
        val oldScreenshots = readFiles(dis)
        CleanSnapshot(
          exactGroups = exactGroups,
          similarGroups = similarGroups,
          largeFiles = largeFiles,
          oldScreenshots = oldScreenshots,
          scannedFiles = scannedFiles,
          imageVectorsAvailable = imageVectors,
          tookMs = tookMs,
        )
      }
    } catch (t: Throwable) {
      t.rethrowIfCancellationOrFatal()
      Log.d(TAG) { "snapshot cache miss/corrupt (${t.javaClass.simpleName})" }
      null
    }
  }

  fun write(fingerprint: String, includeSensitive: Boolean, snapshot: CleanSnapshot) {
    // Hard privacy invariant: NEVER write sensitive/private file lists to disk cache!
    if (includeSensitive || fingerprint.isEmpty()) return
    try {
      cacheFile.parentFile?.mkdirs()
      val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
      DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 16 * 1024)).use { dos ->
        dos.writeInt(MAGIC)
        dos.writeInt(SCHEMA_VERSION)
        dos.writeUTF(fingerprint)
        dos.writeInt(snapshot.scannedFiles)
        dos.writeInt(snapshot.imageVectorsAvailable)
        dos.writeLong(snapshot.tookMs)
        writeGroups(dos, snapshot.exactGroups)
        writeGroups(dos, snapshot.similarGroups)
        writeFiles(dos, snapshot.largeFiles)
        writeFiles(dos, snapshot.oldScreenshots)
      }
      try {
        Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      } catch (_: Throwable) {
        try {
          Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
          if (!tmp.renameTo(cacheFile)) {
            tmp.copyTo(cacheFile, overwrite = true)
            tmp.delete()
          }
        }
      }
    } catch (t: Throwable) {
      t.rethrowIfCancellationOrFatal()
      Log.d(TAG) { "snapshot cache write ignored (${t.javaClass.simpleName})" }
    }
  }

  fun invalidate() {
    runCatching {
      if (cacheFile.exists()) cacheFile.delete()
      val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
      if (tmp.exists()) tmp.delete()
    }
  }

  private fun writeGroups(dos: DataOutputStream, groups: List<DuplicateGroup>) {
    dos.writeInt(groups.size)
    for (g in groups) {
      dos.writeUTF(g.id)
      dos.writeUTF(g.kind.name)
      dos.writeLong(g.reclaimableBytes)
      dos.writeInt(g.matchPercent ?: -1)
      dos.writeInt(g.items.size)
      for (item in g.items) {
        writeFile(dos, item.file)
        dos.writeBoolean(item.keepRecommended)
        dos.writeUTF(item.keepReason?.name ?: "")
        dos.writeFloat(item.similarity ?: -1f)
      }
    }
  }

  private fun readGroups(dis: DataInputStream): List<DuplicateGroup> {
    val count = dis.readInt()
    if (count !in 0..MAX_GROUPS) throw IOException("Corrupt group count: $count")
    val out = ArrayList<DuplicateGroup>(count)
    repeat(count) {
      val id = dis.readUTF()
      val kind = CleanBucket.valueOf(dis.readUTF())
      val reclaimable = dis.readLong()
      val matchPct = dis.readInt().takeIf { it >= 0 }
      val itemCount = dis.readInt()
      if (itemCount !in 0..MAX_ITEMS_PER_GROUP) throw IOException("Corrupt group item count: $itemCount")
      val items = ArrayList<CleanGroupItem>(itemCount)
      repeat(itemCount) {
        val f = readFile(dis)
        val keep = dis.readBoolean()
        val reasonName = dis.readUTF()
        val reason = reasonName.takeIf { it.isNotEmpty() }?.let { KeepReason.valueOf(it) }
        val sim = dis.readFloat().takeIf { it >= 0f }
        items += CleanGroupItem(f, keep, reason, sim)
      }
      out += DuplicateGroup(id, kind, items, reclaimable, matchPct)
    }
    return out
  }

  private fun writeFiles(dos: DataOutputStream, files: List<IndexedFile>) {
    dos.writeInt(files.size)
    for (f in files) writeFile(dos, f)
  }

  private fun readFiles(dis: DataInputStream): List<IndexedFile> {
    val count = dis.readInt()
    if (count !in 0..MAX_FLAT_FILES) throw IOException("Corrupt flat file count: $count")
    val out = ArrayList<IndexedFile>(count)
    repeat(count) { out += readFile(dis) }
    return out
  }

  private fun writeFile(dos: DataOutputStream, f: IndexedFile) {
    dos.writeLong(f.id)
    dos.writeUTF(f.uri)
    dos.writeUTF(f.relativePath)
    dos.writeUTF(f.name)
    dos.writeUTF(f.kind.name)
    dos.writeUTF(f.mimeType ?: "")
    dos.writeLong(f.sizeBytes)
    dos.writeLong(f.modifiedMillis)
    dos.writeInt(f.width ?: -1)
    dos.writeInt(f.height ?: -1)
    dos.writeLong(f.durationMs ?: -1L)
    dos.writeInt(f.pageCount ?: -1)
    dos.writeInt(f.sensitiveFlags)
    dos.writeFloat(f.looksPrivate ?: -1f)
    dos.writeBoolean(f.privacyUnscored)
    dos.writeLong(f.dateMillis)
  }

  private fun readFile(dis: DataInputStream): IndexedFile = IndexedFile(
    id = dis.readLong(),
    uri = dis.readUTF(),
    relativePath = dis.readUTF(),
    name = dis.readUTF(),
    kind = runCatching { FileKind.valueOf(dis.readUTF()) }.getOrDefault(FileKind.OTHER),
    mimeType = dis.readUTF().ifEmpty { null },
    sizeBytes = dis.readLong(),
    modifiedMillis = dis.readLong(),
    width = dis.readInt().takeIf { it >= 0 },
    height = dis.readInt().takeIf { it >= 0 },
    durationMs = dis.readLong().takeIf { it >= 0L },
    pageCount = dis.readInt().takeIf { it >= 0 },
    sensitiveFlags = dis.readInt(),
    looksPrivate = dis.readFloat().takeIf { it >= 0f },
    privacyUnscored = dis.readBoolean(),
    dateMillis = dis.readLong(),
  )

  companion object {
    private const val TAG = "CleanSnapshotCache"
    const val FILENAME = "clean_snapshot_v1.bin"
    private const val MAGIC = 0x54524353 // "TRCS"
    private const val SCHEMA_VERSION = 1
    private const val MAX_GROUPS = 10_000
    private const val MAX_ITEMS_PER_GROUP = 500
    private const val MAX_FLAT_FILES = 10_000
  }
}
