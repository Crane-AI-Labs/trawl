package com.craneai.findr.index

/**
 * Storage layout options for [IndexStore].
 *
 * Step 1 defaults keep every new write path OFF so Release N is 100% read-ready for v8 (`segment_text`,
 * `compression_dicts`, `vectors_fp16.bin`) while producing v7-compatible default writes for seamless downgrades.
 */
data class StorageConfig(
  /** Write lossless `zstd -3` compressed segment bodies into `segment_text` alongside FTS indexing. */
  val writeCompressedText: Boolean = false,
  /** Store exact FP16 vectors in the flat packed CRC32-checked `vectors_fp16.bin` sidecar instead of SQLite `segments.vec`. */
  val offloadFp16Sidecar: Boolean = false,
  /**
   * Opt-in Compact Index (SQ8-only) mode: skips/removes `vectors_fp16.bin` (and omits SQLite FP16 blobs on new writes)
   * to maximize disk savings on tight-storage devices. CRC32 checks on `vectors.bin` detect chunk corruption and trigger
   * targeted background re-embed of only the affected files.
   */
  val compactVectors: Boolean = false,
  /** Opt-in contentless FTS5 (`content=''`, `contentless_delete=1`) paired with [writeCompressedText]. */
  val useContentlessFts: Boolean = false,
) {
  companion object {
    val DEFAULT = StorageConfig()
  }
}
