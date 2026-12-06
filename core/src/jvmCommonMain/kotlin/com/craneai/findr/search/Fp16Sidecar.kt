package com.craneai.findr.search

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.CRC32
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Flat packed, CRC32-checked binary sidecar (`vectors_fp16.bin`) holding exact FP16 segment vectors outside SQLite.
 *
 * Eliminates SQLite B-tree page slack & overflow-page fragmentation while preserving 100.0% bit-exact FP16 Top-K rescore
 * parity and instant `vectors.bin` SQ8 rebuilds without re-embedding.
 *
 * On-disk format (little-endian):
 *  - Fixed 64-byte header:
 *      [0..7]   Magic "FNDRF161"
 *      [8..11]  Format version (1)
 *      [12..15] Primary vector dim (e.g. 768)
 *      [16..19] Quick-look vector dim (e.g. 512)
 *      [20..27] Total record slots appended (int64)
 *      [28..35] Live record count (int64)
 *      [36..59] Reserved (zeros)
 *      [60..63] Header CRC32 over bytes [0..59]
 *  - Packed records starting at byte 64 (zero page padding):
 *      [0..7]   segmentId (int64)
 *      [8..11]  byteLen (int32, `dim * 2`, or 0 for tombstones)
 *      [12..15] flags (int32; bit 0 = deleted tombstone)
 *      [16..19] crc32 (int32; CRC32 over [segmentId | byteLen | flags | payload])
 *      [20..]   payload (raw little-endian FP16 bytes, `byteLen` bytes)
 *
 * Thread safety: concurrent reads use positional `FileChannel.read(buf, offset)` under a shared read lock; writes/compacts
 * take the exclusive write lock. Every read verifies the record's CRC32 and throws [CorruptRecordException] on mismatch.
 */
class Fp16Sidecar private constructor(
  val file: File,
  val dim: Int,
  val quickDim: Int,
  private var raf: RandomAccessFile,
  private val readOnly: Boolean,
) : Closeable {

  class CorruptRecordException(val segmentId: Long, message: String) : IOException(message)

  data class VerifyResult(val liveRecords: Int, val corruptSegmentIds: List<Long>) {
    val ok: Boolean get() = corruptSegmentIds.isEmpty()
  }

  private val lock = ReentrantReadWriteLock()
  private var channel: FileChannel = raf.channel
  private val offsets = LongLongMap()
  private var writeOffset: Long = HEADER_BYTES.toLong()
  private var totalRecords: Long = 0L
  @Volatile private var closed = false

  val size: Int get() = lock.read { offsets.size }
  val fileBytes: Long get() = lock.read { if (file.isFile) file.length() else 0L }

  /** Appends (or replaces) a single FP16 vector blob for [segmentId]. */
  fun put(segmentId: Long, fp16Blob: ByteArray) = putAll(listOf(segmentId to fp16Blob))

  /** Appends (or replaces) a batch of `(segmentId, fp16Blob)` pairs in one write-lock acquisition. */
  fun putAll(entries: List<Pair<Long, ByteArray>>) {
    if (entries.isEmpty()) return
    lock.write {
      check(!closed) { "Fp16Sidecar is closed" }
      check(!readOnly) { "Fp16Sidecar is read-only" }
      for ((segmentId, blob) in entries) {
        require(blob.isNotEmpty() && blob.size % 2 == 0) { "Invalid FP16 blob length ${blob.size} for segment $segmentId" }
        val recSize = RECORD_HEADER_BYTES + blob.size
        val buf = ByteBuffer.allocate(recSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putLong(0, segmentId)
        buf.putInt(8, blob.size)
        buf.putInt(12, 0)
        buf.position(RECORD_HEADER_BYTES)
        buf.put(blob)
        val crc = recordCrc(segmentId, blob.size, 0, blob)
        buf.putInt(16, crc)
        buf.position(0)
        buf.limit(recSize)
        val at = writeOffset
        writeFully(channel, buf, at)
        offsets.put(segmentId, at)
        writeOffset = at + recSize
        totalRecords++
      }
      writeHeaderLocked()
    }
  }

  /** Marks [segmentIds] deleted by removing them from the index and appending compact 20-byte tombstones. */
  fun removeAll(segmentIds: Collection<Long>) {
    if (segmentIds.isEmpty()) return
    lock.write {
      check(!closed) { "Fp16Sidecar is closed" }
      check(!readOnly) { "Fp16Sidecar is read-only" }
      var removedAny = false
      val empty = ByteArray(0)
      for (segmentId in segmentIds) {
        if (offsets.remove(segmentId) >= 0L) {
          val buf = ByteBuffer.allocate(RECORD_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
          buf.putLong(0, segmentId)
          buf.putInt(8, 0)
          buf.putInt(12, FLAG_DELETED)
          buf.putInt(16, recordCrc(segmentId, 0, FLAG_DELETED, empty))
          buf.position(0)
          buf.limit(RECORD_HEADER_BYTES)
          val at = writeOffset
          writeFully(channel, buf, at)
          writeOffset = at + RECORD_HEADER_BYTES
          totalRecords++
          removedAny = true
        }
      }
      if (removedAny) writeHeaderLocked()
    }
  }

  /** Returns the CRC32-verified FP16 blob for [segmentId], or null if not present. Throws [CorruptRecordException] on CRC mismatch. */
  fun get(segmentId: Long): ByteArray? = lock.read {
    if (closed) return@read null
    val at = offsets.get(segmentId)
    if (at < 0L) return@read null
    readVerifiedLocked(segmentId, at)
  }

  /** Batch lookup returning CRC32-verified FP16 blobs for all requested [segmentIds] present in this sidecar. */
  fun getAll(segmentIds: Collection<Long>): Map<Long, ByteArray> {
    if (segmentIds.isEmpty()) return emptyMap()
    return lock.read {
      if (closed) return@read emptyMap()
      val out = HashMap<Long, ByteArray>(segmentIds.size * 2)
      for (id in segmentIds) {
        val at = offsets.get(id)
        if (at >= 0L) out[id] = readVerifiedLocked(id, at)
      }
      out
    }
  }

  fun contains(segmentId: Long): Boolean = lock.read { !closed && offsets.get(segmentId) >= 0L }

  /** Streams every live CRC32-verified `(segmentId, fp16Blob)` record. */
  fun forEach(sink: (segmentId: Long, blob: ByteArray) -> Unit) = lock.read {
    if (closed) return@read
    offsets.forEach { segId, offset ->
      sink(segId, readVerifiedLocked(segId, offset))
    }
  }

  /** Verifies CRC32 of every live record on disk without throwing, returning any corrupted segment IDs. */
  fun verifyAll(): VerifyResult = lock.read {
    if (closed) return@read VerifyResult(0, emptyList())
    var live = 0
    val corrupt = ArrayList<Long>()
    offsets.forEach { segId, offset ->
      live++
      try {
        readVerifiedLocked(segId, offset)
      } catch (_: IOException) {
        corrupt += segId
      }
    }
    VerifyResult(live, corrupt)
  }

  /** Rewrites only live records into a fresh packed file and atomically swaps it in, reclaiming dead/tombstoned space. */
  fun compact(): Long = lock.write {
    check(!closed) { "Fp16Sidecar is closed" }
    check(!readOnly) { "Fp16Sidecar is read-only" }
    val before = file.length()
    val tmp = File(file.path + ".compact")
    tmp.delete()
    val nextOffsets = LongLongMap(maxOf(16, offsets.size * 2))
    var nextWriteOffset = HEADER_BYTES.toLong()
    var nextCount = 0L
    RandomAccessFile(tmp, "rw").use { outRaf ->
      val outCh = outRaf.channel
      val zeroHeader = ByteBuffer.allocate(HEADER_BYTES)
      writeFully(outCh, zeroHeader, 0L)
      offsets.forEach { segId, oldOffset ->
        val blob = readVerifiedLocked(segId, oldOffset)
        val recSize = RECORD_HEADER_BYTES + blob.size
        val buf = ByteBuffer.allocate(recSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putLong(0, segId)
        buf.putInt(8, blob.size)
        buf.putInt(12, 0)
        buf.putInt(16, recordCrc(segId, blob.size, 0, blob))
        buf.position(RECORD_HEADER_BYTES)
        buf.put(blob)
        buf.position(0)
        buf.limit(recSize)
        writeFully(outCh, buf, nextWriteOffset)
        nextOffsets.put(segId, nextWriteOffset)
        nextWriteOffset += recSize
        nextCount++
      }
      val hdr = encodeHeader(dim, quickDim, nextCount, nextCount)
      writeFully(outCh, hdr, 0L)
      outCh.force(true)
    }
    runCatching { channel.close() }
    runCatching { raf.close() }
    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    raf = RandomAccessFile(file, "rw")
    channel = raf.channel
    offsets.replaceWith(nextOffsets)
    writeOffset = nextWriteOffset
    totalRecords = nextCount
    val after = file.length()
    (before - after).coerceAtLeast(0L)
  }

  fun flush() = lock.write {
    if (!closed && !readOnly) {
      writeHeaderLocked()
      channel.force(true)
    }
  }

  override fun close() = lock.write {
    if (closed) return@write
    closed = true
    if (!readOnly) runCatching { channel.force(false) }
    runCatching { channel.close() }
    runCatching { raf.close() }
    offsets.clear()
  }

  private fun readVerifiedLocked(expectedSegmentId: Long, offset: Long): ByteArray {
    val hdr = ByteBuffer.allocate(RECORD_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    if (!readFully(channel, hdr, offset)) {
      throw CorruptRecordException(expectedSegmentId, "Truncated FP16 record header at offset $offset")
    }
    val segId = hdr.getLong(0)
    val byteLen = hdr.getInt(8)
    val flags = hdr.getInt(12)
    val expectedCrc = hdr.getInt(16)
    if (segId != expectedSegmentId || (flags and FLAG_DELETED) != 0 || byteLen <= 0 || byteLen > MAX_RECORD_BYTES) {
      throw CorruptRecordException(expectedSegmentId, "Invalid FP16 record header at offset $offset (seg=$segId len=$byteLen flags=$flags)")
    }
    val payload = ByteArray(byteLen)
    if (!readFully(channel, ByteBuffer.wrap(payload), offset + RECORD_HEADER_BYTES)) {
      throw CorruptRecordException(expectedSegmentId, "Truncated FP16 payload at offset $offset")
    }
    val actualCrc = recordCrc(segId, byteLen, flags, payload)
    if (actualCrc != expectedCrc) {
      throw CorruptRecordException(expectedSegmentId, "CRC32 mismatch on FP16 segment $expectedSegmentId (expected=$expectedCrc actual=$actualCrc)")
    }
    return payload
  }

  private fun writeHeaderLocked() {
    val hdr = encodeHeader(dim, quickDim, totalRecords, offsets.size.toLong())
    writeFully(channel, hdr, 0L)
  }

  private fun scanAndBuildIndex() {
    val fileLen = channel.size()
    if (fileLen < HEADER_BYTES) throw IOException("FP16 sidecar shorter than header ($fileLen bytes)")
    val hdr = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    if (!readFully(channel, hdr, 0L)) throw IOException("Failed to read FP16 sidecar header")
    val magic = ByteArray(8)
    hdr.position(0); hdr.get(magic)
    if (!magic.contentEquals(MAGIC)) throw IOException("Bad FP16 sidecar magic")
    val ver = hdr.getInt(8)
    if (ver != VERSION) throw IOException("Unsupported FP16 sidecar version: $ver")
    if (hdr.getInt(60) != headerCrc(hdr)) throw IOException("FP16 sidecar header CRC32 mismatch")

    var pos = HEADER_BYTES.toLong()
    var count = 0L
    val recHdr = ByteBuffer.allocate(RECORD_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    while (pos + RECORD_HEADER_BYTES <= fileLen) {
      recHdr.clear()
      if (!readFully(channel, recHdr, pos)) break
      val segId = recHdr.getLong(0)
      val byteLen = recHdr.getInt(8)
      val flags = recHdr.getInt(12)
      if (byteLen < 0 || byteLen > MAX_RECORD_BYTES || pos + RECORD_HEADER_BYTES + byteLen > fileLen) {
        // Torn tail record after a crash: truncate cleanly back to last whole record when writable.
        if (!readOnly) raf.setLength(pos)
        break
      }
      if ((flags and FLAG_DELETED) != 0) {
        offsets.remove(segId)
      } else if (byteLen > 0) {
        offsets.put(segId, pos)
      }
      pos += RECORD_HEADER_BYTES + byteLen
      count++
    }
    writeOffset = pos
    totalRecords = count
  }

  companion object {
    const val FILE_NAME = "vectors_fp16.bin"
    const val HEADER_BYTES = 64
    const val RECORD_HEADER_BYTES = 20
    const val VERSION = 1
    private const val FLAG_DELETED = 1
    private const val MAX_RECORD_BYTES = 65_536
    private const val ZERO_BLOCK = 1 shl 20
    private val MAGIC = "FNDRF161".toByteArray(Charsets.US_ASCII)

    /** Opens an existing sidecar or creates a fresh empty one at [file]. */
    fun openOrCreate(file: File, dim: Int, quickDim: Int = 512): Fp16Sidecar {
      file.parentFile?.mkdirs()
      val exists = file.isFile && file.length() >= HEADER_BYTES
      val raf = RandomAccessFile(file, "rw")
      try {
        val sidecar = Fp16Sidecar(file, dim, quickDim, raf, readOnly = false)
        if (!exists) {
          raf.setLength(0)
          writeFully(sidecar.channel, encodeHeader(dim, quickDim, 0L, 0L), 0L)
          sidecar.channel.force(true)
        } else {
          sidecar.scanAndBuildIndex()
        }
        return sidecar
      } catch (t: Throwable) {
        runCatching { raf.close() }
        throw t
      }
    }

    /** Opens an existing sidecar if present and valid; returns null if the file does not exist. */
    fun openExisting(file: File, dim: Int, quickDim: Int = 512, readOnly: Boolean = false): Fp16Sidecar? {
      if (!file.isFile || file.length() < HEADER_BYTES) return null
      val raf = RandomAccessFile(file, if (readOnly) "r" else "rw")
      return try {
        Fp16Sidecar(file, dim, quickDim, raf, readOnly = readOnly).also { it.scanAndBuildIndex() }
      } catch (t: Throwable) {
        runCatching { raf.close() }
        throw t
      }
    }

    /** Zero-overwrites and deletes [file] (honoring `secure_delete` privacy invariant). */
    fun shredAndDelete(file: File): Long {
      if (!file.isFile) return 0L
      val len = file.length()
      runCatching {
        RandomAccessFile(file, "rw").use { raf ->
          val zero = ByteBuffer.allocate(ZERO_BLOCK)
          var at = 0L
          while (at < len) {
            zero.clear()
            zero.limit(minOf(ZERO_BLOCK.toLong(), len - at).toInt())
            while (zero.hasRemaining()) at += raf.channel.write(zero, at)
          }
          raf.channel.force(true)
        }
      }
      file.delete()
      return len
    }

    private fun encodeHeader(dim: Int, quickDim: Int, totalRecords: Long, liveRecords: Long): ByteBuffer {
      val h = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
      h.position(0); h.put(MAGIC)
      h.putInt(8, VERSION)
      h.putInt(12, dim)
      h.putInt(16, quickDim)
      h.putLong(20, totalRecords)
      h.putLong(28, liveRecords)
      h.putInt(60, headerCrc(h))
      h.position(0)
      h.limit(HEADER_BYTES)
      return h
    }

    private fun headerCrc(h: ByteBuffer): Int {
      val bytes = ByteArray(60)
      val dup = h.duplicate()
      dup.position(0)
      dup.get(bytes)
      return CRC32().also { it.update(bytes) }.value.toInt()
    }

    private fun recordCrc(segmentId: Long, byteLen: Int, flags: Int, payload: ByteArray): Int {
      val meta = ByteArray(16)
      ByteBuffer.wrap(meta).order(ByteOrder.LITTLE_ENDIAN).apply {
        putLong(0, segmentId)
        putInt(8, byteLen)
        putInt(12, flags)
      }
      val crc = CRC32()
      crc.update(meta)
      if (payload.isNotEmpty()) crc.update(payload)
      return crc.value.toInt()
    }

    private fun writeFully(ch: FileChannel, buf: ByteBuffer, position: Long) {
      var at = position
      while (buf.hasRemaining()) {
        val n = ch.write(buf, at)
        if (n <= 0) throw IOException("Short write to FP16 sidecar at $at")
        at += n
      }
    }

    private fun readFully(ch: FileChannel, buf: ByteBuffer, position: Long): Boolean {
      var at = position
      while (buf.hasRemaining()) {
        val n = ch.read(buf, at)
        if (n < 0) return false
        at += n
      }
      return true
    }
  }
}

/**
 * Primitive open-addressed `Long -> Long` hash map (zero boxing, 16 B/slot) mapping `segmentId -> fileOffset`
 * for [Fp16Sidecar]. Negative values mean absent; tombstones use `Long.MIN_VALUE`.
 */
internal class LongLongMap(initialCapacity: Int = 64) {
  private var keys: LongArray
  private var vals: LongArray
  private var mask: Int
  var size: Int = 0
    private set
  private var used: Int = 0

  init {
    var cap = 16
    val want = maxOf(16, initialCapacity * 2)
    while (cap < want && cap < (1 shl 30)) cap = cap shl 1
    keys = LongArray(cap) { EMPTY }
    vals = LongArray(cap) { -1L }
    mask = cap - 1
  }

  fun get(key: Long): Long {
    var slot = mix(key) and mask
    while (true) {
      val k = keys[slot]
      if (k == EMPTY) return -1L
      if (k == key) return vals[slot]
      slot = (slot + 1) and mask
    }
  }

  fun put(key: Long, value: Long) {
    require(key != EMPTY && key != TOMBSTONE) { "Reserved key $key" }
    require(value >= 0L) { "Negative offset $value" }
    if ((used + 1) * 10 >= keys.size * 7) rehash(if (size * 2 >= keys.size) keys.size shl 1 else keys.size)
    var slot = mix(key) and mask
    var firstTombstone = -1
    while (true) {
      val k = keys[slot]
      if (k == EMPTY) {
        val target = if (firstTombstone >= 0) firstTombstone else slot
        keys[target] = key
        vals[target] = value
        size++
        if (firstTombstone < 0) used++
        return
      }
      if (k == key) {
        vals[slot] = value
        return
      }
      if (k == TOMBSTONE && firstTombstone < 0) firstTombstone = slot
      slot = (slot + 1) and mask
    }
  }

  fun remove(key: Long): Long {
    var slot = mix(key) and mask
    while (true) {
      val k = keys[slot]
      if (k == EMPTY) return -1L
      if (k == key) {
        val prev = vals[slot]
        keys[slot] = TOMBSTONE
        vals[slot] = -1L
        size--
        return prev
      }
      slot = (slot + 1) and mask
    }
  }

  inline fun forEach(action: (Long, Long) -> Unit) {
    val ks = keys
    val vs = vals
    for (i in ks.indices) {
      val k = ks[i]
      if (k != EMPTY && k != TOMBSTONE) action(k, vs[i])
    }
  }

  fun clear() {
    keys.fill(EMPTY)
    vals.fill(-1L)
    size = 0
    used = 0
  }

  fun replaceWith(other: LongLongMap) {
    keys = other.keys
    vals = other.vals
    mask = other.mask
    size = other.size
    used = other.used
  }

  private fun rehash(newCap: Int) {
    val oldK = keys
    val oldV = vals
    keys = LongArray(newCap) { EMPTY }
    vals = LongArray(newCap) { -1L }
    mask = newCap - 1
    size = 0
    used = 0
    for (i in oldK.indices) {
      val k = oldK[i]
      if (k != EMPTY && k != TOMBSTONE) put(k, oldV[i])
    }
  }

  private fun mix(x: Long): Int {
    var h = x xor (x ushr 33)
    h *= -49064778989728563L
    h = h xor (h ushr 33)
    return h.toInt()
  }

  companion object {
    private const val EMPTY = Long.MIN_VALUE
    private const val TOMBSTONE = Long.MIN_VALUE + 1L
  }
}
