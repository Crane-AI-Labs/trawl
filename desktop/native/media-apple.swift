// Trawl's video and sound reader for macOS: AVFoundation, the decoders every Mac already has (nothing is bundled).
//
// It stays running and answers one request per line on standard input, the way ocr-stdin.swift does, so the cost of starting it is paid
// Requests are tab-separated:
//   probe        PATH
//   frame        PATH  TIME_MS  MAX_SIDE
//   audio        PATH  START_MS  SPAN_MS
//   audio_play   PATH  START_MS  SPAN_MS
//   video_stream PATH  START_MS  SPAN_MS  MAX_SIDE  MAX_FPS
// Every answer starts with one JSON line on standard output. A picture (JPEG), a stretch of sound (16 kHz mono for `audio` or 44.1 kHz
// stereo for `audio_play`, 16-bit little-endian PCM), or a continuous video stream (each chunk is 8-byte big-endian ptsMs followed by
// packed top-down BGRA_8888 pixels) follows it as length-prefixed chunks: 4 bytes big-endian length, then that many bytes; a length of 0
// ends the answer. The same protocol is written by media-windows.ps1, so one reader in the app serves both and either can be tried by hand:
//   printf 'probe\t/some/clip.mp4\n' | media-apple
//
// Compile: swiftc -O -target arm64-apple-macos13.0 media-apple.swift -o media-apple
// Error text is kept short and never repeats the file's path or name.

import AVFoundation
import CoreImage
import CoreMedia
import CoreVideo
import Darwin
import Foundation
import ImageIO

signal(SIGPIPE, SIG_IGN)
setvbuf(stdout, nil, _IOFBF, 1 << 16)

@discardableResult
func writeBytes(_ p: UnsafeRawPointer, _ n: Int) -> Bool {
  var off = 0
  while off < n {
    let w = fwrite(p + off, 1, n - off, stdout)
    if w <= 0 { return false }   // the app closed the pipe (stop / Esc / quit)
    off += w
  }
  return true
}

func writeLine(_ obj: [String: Any]) {
  let data = (try? JSONSerialization.data(withJSONObject: obj, options: [])) ?? Data("{\"ok\":false,\"error\":\"internal\"}".utf8)
  var ok = true
  data.withUnsafeBytes { if let b = $0.baseAddress { ok = writeBytes(b, data.count) } }
  if !ok || !writeBytes([UInt8(10)], 1) { exit(0) }
  fflush(stdout)
}

func fail(_ why: String) { writeLine(["ok": false, "error": why, "chunked": false]) }

@discardableResult
func writeChunk(_ p: UnsafeRawPointer, _ n: Int, flush: Bool = false) -> Bool {
  var len = UInt32(n).bigEndian
  let hOk = withUnsafeBytes(of: &len) { writeBytes($0.baseAddress!, 4) }
  if !hOk { return false }
  if n > 0 && !writeBytes(p, n) { return false }
  if flush && fflush(stdout) != 0 { return false }
  return true
}

func endChunks() {
  var zero = UInt32(0).bigEndian
  _ = withUnsafeBytes(of: &zero) { writeBytes($0.baseAddress!, 4) }
  fflush(stdout)
}

func openAsset(_ path: String) -> AVURLAsset? {
  guard FileManager.default.fileExists(atPath: path) else { return nil }
  return AVURLAsset(url: URL(fileURLWithPath: path), options: [AVURLAssetPreferPreciseDurationAndTimingKey: false])
}

func probe(_ path: String) async {
  guard let asset = openAsset(path) else { return fail("no such file") }
  guard let (readable, duration) = try? await asset.load(.isReadable, .duration), readable else { return fail("not a media file") }
  let seconds = CMTimeGetSeconds(duration)
  // A cover picture inside an audio file is a video track with one frame; it has no length of its own.
  var video = false
  for t in (try? await asset.loadTracks(withMediaType: .video)) ?? [] {
    guard let (range, rate) = try? await t.load(.timeRange, .nominalFrameRate) else { continue }
    if (range.duration.isValid && CMTimeGetSeconds(range.duration) > 0.5) || rate > 1 { video = true; break }
  }
  let audio = !(((try? await asset.loadTracks(withMediaType: .audio)) ?? []).isEmpty)
  if !video && !audio { return fail("no picture or sound in it") }
  var out: [String: Any] = ["ok": true, "hasVideo": video, "hasAudio": audio, "chunked": false]
  if seconds.isFinite && seconds > 0 { out["durationMs"] = Int((seconds * 1000).rounded()) }
  writeLine(out)
}

func frame(_ path: String, _ ms: Int64, _ maxSide: Int) async {
  guard let asset = openAsset(path) else { return fail("no such file") }
  guard let (readable, dur) = try? await asset.load(.isReadable, .duration), readable,
        let videoTracks = try? await asset.loadTracks(withMediaType: .video), !videoTracks.isEmpty else { return fail("no picture in it") }
  let gen = AVAssetImageGenerator(asset: asset)
  gen.appliesPreferredTrackTransform = true            // upright, as the person sees it
  // 0.25 s tolerance stays hardware-fast while preventing jumps backwards to distant 5-10 s keyframes during scrubbing/playback.
  let tol = CMTime(value: 250, timescale: 1000)
  gen.requestedTimeToleranceBefore = tol
  gen.requestedTimeToleranceAfter = tol
  let side = CGFloat(max(32, maxSide))
  gen.maximumSize = CGSize(width: side, height: side)  // a bounding box: the picture keeps its shape
  var at = CMTime(value: max(0, ms), timescale: 1000)
  if dur.isValid && CMTimeCompare(at, dur) >= 0 { at = CMTimeMaximum(.zero, CMTimeSubtract(dur, CMTime(value: 100, timescale: 1000))) }
  guard let image = try? await gen.image(at: at).image else { return fail("no picture there") }
  let data = NSMutableData()
  guard let dest = CGImageDestinationCreateWithData(data, "public.jpeg" as CFString, 1, nil) else { return fail("could not encode") }
  CGImageDestinationAddImage(dest, image, [kCGImageDestinationLossyCompressionQuality: 0.9] as CFDictionary)
  guard CGImageDestinationFinalize(dest), data.length > 0 else { return fail("could not encode") }
  writeLine(["ok": true, "chunked": true, "width": image.width, "height": image.height])
  writeChunk(data.bytes, data.length)
  endChunks()
}

func streamAudio(_ path: String, _ startMs: Int64, _ spanMs: Int64, sampleRate: Int, channels: Int, flushEach: Bool) async {
  guard let asset = openAsset(path) else { return fail("no such file") }
  guard let readable = try? await asset.load(.isReadable), readable else { return fail("not a media file") }
  let tracks = (try? await asset.loadTracks(withMediaType: .audio)) ?? []
  if tracks.isEmpty { writeLine(["ok": true, "chunked": true]); endChunks(); return }   // no sound is not an error: it is silence
  guard let reader = try? AVAssetReader(asset: asset) else { return fail("could not read the sound") }
  let settings: [String: Any] = [
    AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: sampleRate, AVNumberOfChannelsKey: channels,
    AVLinearPCMBitDepthKey: 16, AVLinearPCMIsFloatKey: false, AVLinearPCMIsBigEndianKey: false, AVLinearPCMIsNonInterleaved: false,
  ]
  // The mix output takes every sound track, mixes them down and resamples to the requested rate/channels.
  let output = AVAssetReaderAudioMixOutput(audioTracks: tracks, audioSettings: settings)
  guard reader.canAdd(output) else { return fail("could not read the sound") }
  reader.add(output)
  reader.timeRange = CMTimeRange(start: CMTime(value: max(0, startMs), timescale: 1000), duration: CMTime(value: max(1, spanMs), timescale: 1000))
  guard reader.startReading() else { return fail("could not read the sound") }
  writeLine(["ok": true, "chunked": true])
  var scratch = [UInt8](repeating: 0, count: 1 << 16)
  while let sample = output.copyNextSampleBuffer() {
    guard let block = CMSampleBufferGetDataBuffer(sample) else { continue }
    let total = CMBlockBufferGetDataLength(block)
    if total > scratch.count { scratch = [UInt8](repeating: 0, count: total) }
    if total > 0, CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: total, destination: &scratch) == kCMBlockBufferNoErr {
      let ok = scratch.withUnsafeBytes { writeChunk($0.baseAddress!, total, flush: flushEach) }
      if !ok {
        reader.cancelReading()
        exit(0)
      }
    }
  }
  endChunks()   // a read that failed half-way simply ends early: the app keeps the sound it got
}

func orientationFromTransform(_ t: CGAffineTransform) -> (CGImagePropertyOrientation, Bool) {
  let a = Int(t.a.rounded()), b = Int(t.b.rounded()), c = Int(t.c.rounded()), d = Int(t.d.rounded())
  switch (a, b, c, d) {
  case (1, 0, 0, 1): return (.up, true)
  case (-1, 0, 0, 1): return (.upMirrored, false)
  case (-1, 0, 0, -1): return (.down, false)
  case (1, 0, 0, -1): return (.downMirrored, false)
  case (0, 1, -1, 0): return (.right, false)
  case (0, 1, 1, 0): return (.rightMirrored, false)
  case (0, -1, 1, 0): return (.left, false)
  case (0, -1, -1, 0): return (.leftMirrored, false)
  default: return (.up, false)
  }
}

func videoStream(_ path: String, _ startMs: Int64, _ spanMs: Int64, _ maxSide: Int, _ maxFps: Int) async {
  guard let asset = openAsset(path) else { return fail("no picture in it") }
  guard let readable = try? await asset.load(.isReadable), readable else { return fail("no picture in it") }
  let videoTracks = (try? await asset.loadTracks(withMediaType: .video)) ?? []
  var chosen: AVAssetTrack? = nil
  var natSize = CGSize.zero
  var prefTransform = CGAffineTransform.identity
  var nominalFps: Float = 30.0
  for tr in videoTracks {
    if let (sz, tf, rate) = try? await tr.load(.naturalSize, .preferredTransform, .nominalFrameRate), sz.width > 0, sz.height > 0 {
      chosen = tr
      natSize = sz
      prefTransform = tf
      if rate.isFinite && rate > 1.0 { nominalFps = rate }
      break
    }
  }
  guard let track = chosen else { return fail("no picture in it") }
  let (orientation, isIdentity) = orientationFromTransform(prefTransform)
  let dispRect = CGRect(origin: .zero, size: natSize).applying(prefTransform)
  let dispW = max(2.0, abs(Double(dispRect.width)))
  let dispH = max(2.0, abs(Double(dispRect.height)))
  let clampedMaxSide = max(64, min(1280, maxSide))
  let clampedMaxFps = max(1, min(60, maxFps))
  let scale = min(1.0, Double(clampedMaxSide) / max(dispW, dispH))
  let outW = max(2, (Int((dispW * scale).rounded()) / 2) * 2)
  let outH = max(2, (Int((dispH * scale).rounded()) / 2) * 2)
  let effectiveFps = min(Double(clampedMaxFps), Double(nominalFps))

  guard let reader = try? AVAssetReader(asset: asset) else { return fail("no picture in it") }
  var outSettings: [String: Any] = [
    kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_32BGRA),
  ]
  if isIdentity {
    // Hardware VideoToolbox decode-time scaling directly into target even BGRA dimensions.
    outSettings[kCVPixelBufferWidthKey as String] = outW
    outSettings[kCVPixelBufferHeightKey as String] = outH
  }
  let output = AVAssetReaderTrackOutput(track: track, outputSettings: outSettings)
  output.alwaysCopiesSampleData = false
  guard reader.canAdd(output) else { return fail("no picture in it") }
  reader.add(output)
  let clampedStart = max(0, startMs)
  let clampedSpan = max(1, spanMs)
  reader.timeRange = CMTimeRange(
    start: CMTime(value: clampedStart, timescale: 1000),
    duration: CMTime(value: clampedSpan, timescale: 1000)
  )
  guard reader.startReading() else { return fail("no picture in it") }

  writeLine([
    "ok": true,
    "chunked": true,
    "width": outW,
    "height": outH,
    "fps": effectiveFps,
  ])

  let rowBytes = outW * 4
  let frameBytes = rowBytes * outH
  var packet = [UInt8](repeating: 0, count: 8 + frameBytes)
  let minStepMs = 1000.0 / Double(clampedMaxFps)
  var lastSentPtsMs: Int64 = -1
  var ciContext: CIContext? = nil
  let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()

  var pipeBroken = false
  while !pipeBroken {
    let keepGoing: Bool = autoreleasepool {
      guard let sample = output.copyNextSampleBuffer() else { return false }
      let pts = CMSampleBufferGetPresentationTimeStamp(sample)
      guard pts.isValid && pts.isNumeric else { return true }
      let ptsSec = CMTimeGetSeconds(pts)
      guard ptsSec.isFinite else { return true }
      let ptsMs = Int64((ptsSec * 1000.0).rounded())
      if lastSentPtsMs >= 0 && Double(ptsMs - lastSentPtsMs) < minStepMs * 0.85 {
        return true
      }
      guard let pb = CMSampleBufferGetImageBuffer(sample) else { return true }

      var ptsBE = ptsMs.bigEndian
      withUnsafeBytes(of: &ptsBE) { src in
        packet.withUnsafeMutableBytes { dst in
          dst.baseAddress!.copyMemory(from: src.baseAddress!, byteCount: 8)
        }
      }

      let pbW = CVPixelBufferGetWidth(pb)
      let pbH = CVPixelBufferGetHeight(pb)
      if isIdentity && pbW == outW && pbH == outH {
        CVPixelBufferLockBaseAddress(pb, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(pb, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(pb) else { return true }
        let srcStride = CVPixelBufferGetBytesPerRow(pb)
        packet.withUnsafeMutableBytes { dst in
          let pix = dst.baseAddress! + 8
          if srcStride == rowBytes {
            pix.copyMemory(from: base, byteCount: frameBytes)
          } else {
            for y in 0..<outH {
              (pix + y * rowBytes).copyMemory(from: base + y * srcStride, byteCount: rowBytes)
            }
          }
        }
      } else {
        let ctx = ciContext ?? {
          let c = CIContext(options: [.useSoftwareRenderer: false, .cacheIntermediates: false])
          ciContext = c
          return c
        }()
        var img = CIImage(cvPixelBuffer: pb)
        if orientation != .up {
          img = img.oriented(orientation)
        }
        let ext = img.extent
        guard ext.width > 0 && ext.height > 0 else { return true }
        if ext.origin.x != 0 || ext.origin.y != 0 {
          img = img.transformed(by: CGAffineTransform(translationX: -ext.origin.x, y: -ext.origin.y))
        }
        img = img.transformed(by: CGAffineTransform(scaleX: CGFloat(outW) / ext.width, y: CGFloat(outH) / ext.height))
        packet.withUnsafeMutableBytes { dst in
          ctx.render(
            img,
            toBitmap: dst.baseAddress! + 8,
            rowBytes: rowBytes,
            bounds: CGRect(x: 0, y: 0, width: outW, height: outH),
            format: .BGRA8,
            colorSpace: colorSpace
          )
        }
      }

      let ok = packet.withUnsafeBytes { writeChunk($0.baseAddress!, packet.count, flush: true) }
      if !ok {
        pipeBroken = true
        return false
      }
      lastSentPtsMs = ptsMs
      return true
    }
    if !keepGoing { break }
  }

  if pipeBroken {
    reader.cancelReading()
    exit(0)
  }
  endChunks()
}

while let line = readLine(strippingNewline: true) {
  let f = line.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
  guard let cmd = f.first, !cmd.isEmpty else { continue }
  switch cmd {
  case "probe" where f.count >= 2: await probe(f[1])
  case "frame" where f.count >= 4: await frame(f[1], Int64(f[2]) ?? 0, Int(f[3]) ?? 336)
  case "audio" where f.count >= 4: await streamAudio(f[1], Int64(f[2]) ?? 0, Int64(f[3]) ?? 15_000, sampleRate: 16000, channels: 1, flushEach: false)
  case "audio_play" where f.count >= 4: await streamAudio(f[1], Int64(f[2]) ?? 0, Int64(f[3]) ?? 45_000, sampleRate: 44100, channels: 2, flushEach: true)
  case "video_stream" where f.count >= 6: await videoStream(f[1], Int64(f[2]) ?? 0, Int64(f[3]) ?? 45_000, Int(f[4]) ?? 854, Int(f[5]) ?? 30)
  case "quit": exit(0)
  default: fail("bad request")
  }
}
