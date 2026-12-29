# Trawl's video and sound reader for Windows: Media Foundation, through the WinRT classes every Windows already has (nothing is bundled).
# Windows PowerShell 5.1, long-lived: one request per line on stdin, tab-separated, the same protocol as native/media-apple.swift:
#   probe        PATH
#   frame        PATH  TIME_MS  MAX_SIDE
#   audio        PATH  START_MS  SPAN_MS
#   audio_play   PATH  START_MS  SPAN_MS
#   video_stream PATH  START_MS  SPAN_MS  MAX_SIDE  MAX_FPS
# Every answer starts with one JSON line on stdout. A picture (JPEG), a stretch of sound (16 kHz mono for `audio` or 44.1 kHz stereo
# for `audio_play`, 16-bit little-endian PCM), or a continuous video stream (each chunk is 8-byte big-endian ptsMs followed by packed
# top-down BGRA_8888 pixels) follows it as length-prefixed chunks: 4 bytes big-endian length, then that many bytes; a length of 0 ends
# the answer. Error text is a fixed short phrase and never repeats the file's path or name. Nothing is sent anywhere.
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Storage.StorageFile, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Storage.StorageFolder, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Media.MediaProperties.MediaEncodingProfile, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Media.Editing.MediaClip, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Media.Editing.MediaComposition, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Media.Transcoding.MediaTranscoder, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapEncoder, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Storage.Streams.InMemoryRandomAccessStream, Windows.Foundation, ContentType = WindowsRuntime]

$ext = [System.WindowsRuntimeSystemExtensions]
$asTaskOp = ($ext.GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
$asTaskAction = ($ext.GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncAction' })[0]
$asTaskProgress = ($ext.GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncActionWithProgress`1' })[0]

# Waits for a WinRT operation and returns its result. PowerShell 5.1 sees these as bare COM objects, so the result type is passed in.
function Await($op, [Type]$t) {
  $task = $asTaskOp.MakeGenericMethod($t).Invoke($null, @($op))
  $task.Wait(-1) | Out-Null
  $task.Result
}
function AwaitAction($op) { $asTaskAction.Invoke($null, @($op)).Wait(-1) | Out-Null }
function AwaitProgress($op, [Type]$progress) {
  $asTaskProgress.MakeGenericMethod($progress).Invoke($null, @($op)).Wait(-1) | Out-Null
}

$in = New-Object System.IO.StreamReader([Console]::OpenStandardInput(), (New-Object System.Text.UTF8Encoding($false)))   # paths arrive as UTF-8
$out = [Console]::OpenStandardOutput()

function Send($h) {
  $b = [System.Text.Encoding]::UTF8.GetBytes(($h | ConvertTo-Json -Compress) + "`n")
  $out.Write($b, 0, $b.Length); $out.Flush()
}
function Fail($why) { Send @{ ok = $false; error = $why; chunked = $false } }
function Chunk([byte[]]$b, [int]$off, [int]$n) {
  $len = [byte[]]@((($n -shr 24) -band 255), (($n -shr 16) -band 255), (($n -shr 8) -band 255), ($n -band 255))
  $out.Write($len, 0, 4)
  if ($n -gt 0) { $out.Write($b, $off, $n) }
}
function EndChunks { Chunk ([byte[]]@()) 0 0; $out.Flush() }

function OpenFile($path) {
  if (-not [System.IO.File]::Exists($path)) { return $null }
  Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($path)) ([Windows.Storage.StorageFile])
}

function Probe($path) {
  $file = OpenFile $path
  if ($null -eq $file) { return Fail 'no such file' }
  try { $profile = Await ([Windows.Media.MediaProperties.MediaEncodingProfile]::CreateFromFileAsync($file)) ([Windows.Media.MediaProperties.MediaEncodingProfile]) } catch { return Fail 'not a media file' }
  $video = ($null -ne $profile.Video) -and ($profile.Video.Width -gt 0)
  $audio = ($null -ne $profile.Audio) -and ($profile.Audio.SampleRate -gt 0)
  if (-not $video -and -not $audio) { return Fail 'no picture or sound in it' }
  $ms = 0
  try {
    if ($video) { $ms = [int64](Await ($file.Properties.GetVideoPropertiesAsync()) ([Windows.Storage.FileProperties.VideoProperties])).Duration.TotalMilliseconds }
    else { $ms = [int64](Await ($file.Properties.GetMusicPropertiesAsync()) ([Windows.Storage.FileProperties.MusicProperties])).Duration.TotalMilliseconds }
  } catch { $ms = 0 }
  $h = @{ ok = $true; hasVideo = $video; hasAudio = $audio; chunked = $false }
  if ($ms -gt 0) { $h.durationMs = $ms }
  Send $h
}

function Frame($path, [int64]$ms, [int]$maxSide) {
  $file = OpenFile $path
  if ($null -eq $file) { return Fail 'no such file' }
  try { $clip = Await ([Windows.Media.Editing.MediaClip]::CreateFromFileAsync($file)) ([Windows.Media.Editing.MediaClip]) } catch { return Fail 'no picture in it' }
  try { $vp = $clip.GetVideoEncodingProperties() } catch { return Fail 'no picture in it' }   # a sound-only file is refused here
  $w = [int]$vp.Width; $h = [int]$vp.Height
  if ($w -le 0 -or $h -le 0) { return Fail 'no picture in it' }
  $longest = [Math]::Max($w, $h)
  if ($longest -gt $maxSide) { $f = $maxSide / $longest; $w = [Math]::Max(2, [int][Math]::Round($w * $f)); $h = [Math]::Max(2, [int][Math]::Round($h * $f)) }
  $at = [double]$ms
  $total = $clip.OriginalDuration.TotalMilliseconds
  if ($total -gt 0 -and $at -ge $total) { $at = [Math]::Max(0, $total - 100) }
  $comp = New-Object Windows.Media.Editing.MediaComposition
  [System.Collections.Generic.ICollection[Windows.Media.Editing.MediaClip]].GetMethod('Add').Invoke($comp.Clips, @($clip))   # PowerShell 5.1 cannot cast the WinRT list itself; the runtime can
  $stream = $null; $net = $null; $ms2 = $null; $mem = $null; $bmp = $null; $r = $null; $ms3 = $null
  try {
    # The nearest keyframe, not the exact frame: much faster, and the phone does the same.
    $stream = Await ($comp.GetThumbnailAsync([TimeSpan]::FromMilliseconds($at), $w, $h, [Windows.Media.Editing.VideoFramePrecision]::NearestKeyFrame)) ([Windows.Graphics.Imaging.ImageStream])
    $net = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($stream)
    $ms2 = New-Object System.IO.MemoryStream
    $net.CopyTo($ms2)
    $bytes = $ms2.ToArray()
    if ($bytes.Length -lt 4) { return Fail 'no picture there' }
    if (-not ($bytes[0] -eq 0xFF -and $bytes[1] -eq 0xD8)) {
      # Not a JPEG already: decode it and write a JPEG.
      $mem = New-Object Windows.Storage.Streams.InMemoryRandomAccessStream
      $dec = Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream.CloneStream())) ([Windows.Graphics.Imaging.BitmapDecoder])
      $bmp = Await ($dec.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])
      $enc = Await ([Windows.Graphics.Imaging.BitmapEncoder]::CreateAsync([Windows.Graphics.Imaging.BitmapEncoder]::JpegEncoderId, $mem)) ([Windows.Graphics.Imaging.BitmapEncoder])
      $enc.SetSoftwareBitmap($bmp)
      AwaitAction ($enc.FlushAsync())
      $r = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($mem.GetInputStreamAt(0))
      $ms3 = New-Object System.IO.MemoryStream
      $r.CopyTo($ms3)
      $bytes = $ms3.ToArray()
    }
    Send @{ ok = $true; chunked = $true; width = $w; height = $h }
    Chunk $bytes 0 $bytes.Length
    EndChunks
  } finally {
    foreach ($obj in @($ms3, $r, $bmp, $mem, $ms2, $net, $stream)) {
      if ($null -ne $obj) { try { $obj.Dispose() } catch { } }
    }
  }
}

function AudioInternal($path, [int64]$startMs, [int64]$spanMs, [int]$sampleRate, [int]$channels, [int]$bitrate) {
  $file = OpenFile $path
  if ($null -eq $file) { return Fail 'no such file' }
  try { $src = Await ([Windows.Media.MediaProperties.MediaEncodingProfile]::CreateFromFileAsync($file)) ([Windows.Media.MediaProperties.MediaEncodingProfile]) } catch { return Fail 'not a media file' }
  if ($null -eq $src.Audio) { Send @{ ok = $true; chunked = $true }; EndChunks; return }   # no sound is not an error: it is silence
  $dir = [System.IO.Path]::GetTempPath()
  $name = 'trawl-' + [guid]::NewGuid().ToString('N') + '.wav'
  $tmp = [System.IO.Path]::Combine($dir, $name)
  try {
    $folder = Await ([Windows.Storage.StorageFolder]::GetFolderFromPathAsync($dir)) ([Windows.Storage.StorageFolder])
    $dest = Await ($folder.CreateFileAsync($name, [Windows.Storage.CreationCollisionOption]::ReplaceExisting)) ([Windows.Storage.StorageFile])
    $profile = [Windows.Media.MediaProperties.MediaEncodingProfile]::CreateWav([Windows.Media.MediaProperties.AudioEncodingQuality]::Medium)
    $profile.Audio.SampleRate = $sampleRate; $profile.Audio.ChannelCount = $channels; $profile.Audio.BitsPerSample = 16; $profile.Audio.Bitrate = $bitrate
    $tc = New-Object Windows.Media.Transcoding.MediaTranscoder
    $tc.TrimStartTime = [TimeSpan]::FromMilliseconds([double]$startMs)
    $tc.TrimStopTime = [TimeSpan]::FromMilliseconds([double]($startMs + $spanMs))
    $prep = Await ($tc.PrepareFileTranscodeAsync($file, $dest, $profile)) ([Windows.Media.Transcoding.PrepareTranscodeResult])
    if (-not $prep.CanTranscode) { return Fail 'could not read the sound' }
    AwaitProgress ($prep.TranscodeAsync()) ([double])
    $wav = [System.IO.File]::ReadAllBytes($tmp)
  } catch { return Fail 'could not read the sound' }
  finally { try { [System.IO.File]::Delete($tmp) } catch { } }
  # Find the "data" chunk of the RIFF file; its size can be unset (0 or -1) in a streamed file, then it runs to the end.
  $pos = 12; $dataAt = -1; $dataLen = 0
  while ($pos + 8 -le $wav.Length) {
    $id = [System.Text.Encoding]::ASCII.GetString($wav, $pos, 4)
    $size = [BitConverter]::ToUInt32($wav, $pos + 4)
    if ($id -eq 'data') { $dataAt = $pos + 8; $dataLen = [int64]$size; break }
    $pos += 8 + $size + ($size % 2)
  }
  if ($dataAt -lt 0) { return Fail 'could not read the sound' }
  if ($dataLen -le 0 -or $dataAt + $dataLen -gt $wav.Length) { $dataLen = $wav.Length - $dataAt }
  Send @{ ok = $true; chunked = $true }
  $step = 16384; $o = $dataAt; $end = $dataAt + [int]$dataLen
  while ($o -lt $end) { $n = [Math]::Min($step, $end - $o); Chunk $wav $o $n; $out.Flush(); $o += $n }
  EndChunks
}

$script:mfLoaded = $false
function EnsureMfVideo {
  if ($script:mfLoaded) { return }
  $src = @'
using System;
using System.IO;
using System.Runtime.InteropServices;

public static class TrawlMfVideo {
  private const uint MF_VERSION = 0x00020070;
  private const int MF_SOURCE_READER_FIRST_VIDEO_STREAM = unchecked((int)0xFFFFFFFC);
  private const int MF_SOURCE_READER_ALL_STREAMS = unchecked((int)0xFFFFFFFE);
  private const int MF_SOURCE_READERF_ENDOFSTREAM = 0x00000002;
  private static readonly Guid MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING = new Guid("FB394F3D-CCF1-42EE-BBB3-32B24E57B925");
  private static readonly Guid MF_MT_MAJOR_TYPE = new Guid("48EBA18E-F8C9-4687-BF11-0A74C9F96A8F");
  private static readonly Guid MF_MT_SUBTYPE = new Guid("F7E34C9A-42E8-4714-B74B-CB29D72C35E5");
  private static readonly Guid MF_MT_FRAME_SIZE = new Guid("1652C33D-D6B2-4012-B834-72030849A37D");
  private static readonly Guid MF_MT_FRAME_RATE = new Guid("C459A2E8-3D2C-4E44-B132-FEE5156C7BB0");
  private static readonly Guid MF_MT_DEFAULT_STRIDE = new Guid("644B4E48-1E02-4516-B0EB-C01CA9D49AC6");
  private static readonly Guid MF_MT_VIDEO_ROTATION = new Guid("C380465D-2271-428C-9B83-ECEA3B4A85C1");
  private static readonly Guid MFMediaType_Video = new Guid("73646976-0000-0010-8000-00AA00389B71");
  private static readonly Guid MFVideoFormat_RGB32 = new Guid("00000016-0000-0010-8000-00AA00389B71");
  private static readonly Guid MFVideoFormat_NV12 = new Guid("3231564E-0000-0010-8000-00AA00389B71");

  [StructLayout(LayoutKind.Explicit, Size = 24)]
  private struct PropVariantI8 {
    [FieldOffset(0)] public ushort vt;
    [FieldOffset(8)] public long hVal;
  }

  [DllImport("mfplat.dll")] private static extern int MFStartup(uint version, uint flags);
  [DllImport("mfplat.dll")] private static extern int MFShutdown();
  [DllImport("mfplat.dll")] private static extern int MFCreateAttributes(out IMFAttributes attrs, uint initSize);
  [DllImport("mfplat.dll")] private static extern int MFCreateMediaType(out IMFMediaType type);
  [DllImport("mfreadwrite.dll", CharSet = CharSet.Unicode)]
  private static extern int MFCreateSourceReaderFromURL(string url, IMFAttributes attrs, out IMFSourceReader reader);

  [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("2CD2D921-C447-44A7-A13C-4ADABFC247E3")]
  private interface IMFAttributes {
    [PreserveSig] int GetItem(ref Guid key, IntPtr val);
    [PreserveSig] int GetItemType(ref Guid key, out int type);
    [PreserveSig] int CompareItem(ref Guid key, IntPtr val, out bool res);
    [PreserveSig] int Compare(IMFAttributes theirs, int matchType, out bool res);
    [PreserveSig] int GetUINT32(ref Guid key, out uint val);
    [PreserveSig] int GetUINT64(ref Guid key, out ulong val);
    [PreserveSig] int GetDouble(ref Guid key, out double val);
    [PreserveSig] int GetGUID(ref Guid key, out Guid val);
    [PreserveSig] int GetStringLength(ref Guid key, out uint len);
    [PreserveSig] int GetString(ref Guid key, IntPtr buf, uint cch, out uint len);
    [PreserveSig] int GetAllocatedString(ref Guid key, out IntPtr buf, out uint len);
    [PreserveSig] int GetBlobSize(ref Guid key, out uint size);
    [PreserveSig] int GetBlob(ref Guid key, IntPtr buf, uint cb, out uint size);
    [PreserveSig] int GetAllocatedBlob(ref Guid key, out IntPtr buf, out uint size);
    [PreserveSig] int GetUnknown(ref Guid key, ref Guid riid, out IntPtr ppv);
    [PreserveSig] int SetItem(ref Guid key, IntPtr val);
    [PreserveSig] int DeleteItem(ref Guid key);
    [PreserveSig] int DeleteAllItems();
    [PreserveSig] int SetUINT32(ref Guid key, uint val);
    [PreserveSig] int SetUINT64(ref Guid key, ulong val);
    [PreserveSig] int SetDouble(ref Guid key, double val);
    [PreserveSig] int SetGUID(ref Guid key, ref Guid val);
    [PreserveSig] int SetString(ref Guid key, [MarshalAs(UnmanagedType.LPWStr)] string val);
    [PreserveSig] int SetBlob(ref Guid key, IntPtr buf, uint cb);
    [PreserveSig] int SetUnknown(ref Guid key, IntPtr unk);
    [PreserveSig] int LockStore();
    [PreserveSig] int UnlockStore();
    [PreserveSig] int GetCount(out uint items);
    [PreserveSig] int GetItemByIndex(uint idx, out Guid key, IntPtr val);
    [PreserveSig] int CopyAllItems(IMFAttributes dest);
  }

  // .NET Framework 4.x [ComImport] does NOT inherit base vtable slots: declare all 30 IMFAttributes slots explicitly in mfobjects.h order.
  [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("44AE0FA8-EA31-4109-8D2E-4CAE4997C555")]
  private interface IMFMediaType {
    [PreserveSig] int GetItem(ref Guid key, IntPtr val);
    [PreserveSig] int GetItemType(ref Guid key, out int type);
    [PreserveSig] int CompareItem(ref Guid key, IntPtr val, out bool res);
    [PreserveSig] int Compare(IMFAttributes theirs, int matchType, out bool res);
    [PreserveSig] int GetUINT32(ref Guid key, out uint val);
    [PreserveSig] int GetUINT64(ref Guid key, out ulong val);
    [PreserveSig] int GetDouble(ref Guid key, out double val);
    [PreserveSig] int GetGUID(ref Guid key, out Guid val);
    [PreserveSig] int GetStringLength(ref Guid key, out uint len);
    [PreserveSig] int GetString(ref Guid key, IntPtr buf, uint cch, out uint len);
    [PreserveSig] int GetAllocatedString(ref Guid key, out IntPtr buf, out uint len);
    [PreserveSig] int GetBlobSize(ref Guid key, out uint size);
    [PreserveSig] int GetBlob(ref Guid key, IntPtr buf, uint cb, out uint size);
    [PreserveSig] int GetAllocatedBlob(ref Guid key, out IntPtr buf, out uint size);
    [PreserveSig] int GetUnknown(ref Guid key, ref Guid riid, out IntPtr ppv);
    [PreserveSig] int SetItem(ref Guid key, IntPtr val);
    [PreserveSig] int DeleteItem(ref Guid key);
    [PreserveSig] int DeleteAllItems();
    [PreserveSig] int SetUINT32(ref Guid key, uint val);
    [PreserveSig] int SetUINT64(ref Guid key, ulong val);
    [PreserveSig] int SetDouble(ref Guid key, double val);
    [PreserveSig] int SetGUID(ref Guid key, ref Guid val);
    [PreserveSig] int SetString(ref Guid key, [MarshalAs(UnmanagedType.LPWStr)] string val);
    [PreserveSig] int SetBlob(ref Guid key, IntPtr buf, uint cb);
    [PreserveSig] int SetUnknown(ref Guid key, IntPtr unk);
    [PreserveSig] int LockStore();
    [PreserveSig] int UnlockStore();
    [PreserveSig] int GetCount(out uint items);
    [PreserveSig] int GetItemByIndex(uint idx, out Guid key, IntPtr val);
    [PreserveSig] int CopyAllItems(IMFAttributes dest);
    [PreserveSig] int GetMajorType(out Guid majorType);
    [PreserveSig] int IsCompressedFormat(out bool compressed);
    [PreserveSig] int IsEqual(IMFMediaType other, out uint flags);
    [PreserveSig] int GetRepresentation(Guid guidRepresentation, out IntPtr representation);
    [PreserveSig] int FreeRepresentation(Guid guidRepresentation, IntPtr representation);
  }

  [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("70AE66F2-C809-4E4F-8915-BDCB406B7993")]
  private interface IMFSourceReader {
    [PreserveSig] int GetStreamSelection(int idx, [MarshalAs(UnmanagedType.Bool)] out bool selected);
    [PreserveSig] int SetStreamSelection(int idx, [MarshalAs(UnmanagedType.Bool)] bool selected);
    [PreserveSig] int GetNativeMediaType(int idx, int typeIdx, out IMFMediaType mediaType);
    [PreserveSig] int GetCurrentMediaType(int idx, out IMFMediaType mediaType);
    [PreserveSig] int SetCurrentMediaType(int idx, IntPtr reserved, IMFMediaType mediaType);
    [PreserveSig] int SetCurrentPosition(ref Guid timeFormat, ref PropVariantI8 position);
    [PreserveSig] int ReadSample(int idx, int flags, out int actualIdx, out int streamFlags, out long timestamp, out IMFSample sample);
    [PreserveSig] int Flush(int idx);
    [PreserveSig] int GetServiceForStream(int idx, ref Guid service, ref Guid riid, out IntPtr obj);
    [PreserveSig] int GetPresentationAttribute(int idx, ref Guid attr, IntPtr val);
  }

  // .NET Framework 4.x [ComImport] does NOT inherit base vtable slots: declare all 30 IMFAttributes slots before IMFSample slots 33..46.
  [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("C40A00F2-B93A-4D80-AE8C-5A1C634F58E4")]
  private interface IMFSample {
    [PreserveSig] int GetItem(ref Guid key, IntPtr val);
    [PreserveSig] int GetItemType(ref Guid key, out int type);
    [PreserveSig] int CompareItem(ref Guid key, IntPtr val, out bool res);
    [PreserveSig] int Compare(IMFAttributes theirs, int matchType, out bool res);
    [PreserveSig] int GetUINT32(ref Guid key, out uint val);
    [PreserveSig] int GetUINT64(ref Guid key, out ulong val);
    [PreserveSig] int GetDouble(ref Guid key, out double val);
    [PreserveSig] int GetGUID(ref Guid key, out Guid val);
    [PreserveSig] int GetStringLength(ref Guid key, out uint len);
    [PreserveSig] int GetString(ref Guid key, IntPtr buf, uint cch, out uint len);
    [PreserveSig] int GetAllocatedString(ref Guid key, out IntPtr buf, out uint len);
    [PreserveSig] int GetBlobSize(ref Guid key, out uint size);
    [PreserveSig] int GetBlob(ref Guid key, IntPtr buf, uint cb, out uint size);
    [PreserveSig] int GetAllocatedBlob(ref Guid key, out IntPtr buf, out uint size);
    [PreserveSig] int GetUnknown(ref Guid key, ref Guid riid, out IntPtr ppv);
    [PreserveSig] int SetItem(ref Guid key, IntPtr val);
    [PreserveSig] int DeleteItem(ref Guid key);
    [PreserveSig] int DeleteAllItems();
    [PreserveSig] int SetUINT32(ref Guid key, uint val);
    [PreserveSig] int SetUINT64(ref Guid key, ulong val);
    [PreserveSig] int SetDouble(ref Guid key, double val);
    [PreserveSig] int SetGUID(ref Guid key, ref Guid val);
    [PreserveSig] int SetString(ref Guid key, [MarshalAs(UnmanagedType.LPWStr)] string val);
    [PreserveSig] int SetBlob(ref Guid key, IntPtr buf, uint cb);
    [PreserveSig] int SetUnknown(ref Guid key, IntPtr unk);
    [PreserveSig] int LockStore();
    [PreserveSig] int UnlockStore();
    [PreserveSig] int GetCount(out uint items);
    [PreserveSig] int GetItemByIndex(uint idx, out Guid key, IntPtr val);
    [PreserveSig] int CopyAllItems(IMFAttributes dest);
    [PreserveSig] int GetSampleFlags(out uint flags);
    [PreserveSig] int SetSampleFlags(uint flags);
    [PreserveSig] int GetSampleTime(out long time);
    [PreserveSig] int SetSampleTime(long time);
    [PreserveSig] int GetSampleDuration(out long dur);
    [PreserveSig] int SetSampleDuration(long dur);
    [PreserveSig] int GetBufferCount(out uint count);
    [PreserveSig] int GetBufferByIndex(uint idx, out IMFMediaBuffer buf);
    [PreserveSig] int ConvertToContiguousBuffer(out IMFMediaBuffer buf);
    [PreserveSig] int AddBuffer(IMFMediaBuffer buf);
    [PreserveSig] int RemoveBufferByIndex(uint idx);
    [PreserveSig] int RemoveAllBuffers();
    [PreserveSig] int GetTotalLength(out uint totalLength);
    [PreserveSig] int CopyToBuffer(IMFMediaBuffer buf);
  }

  [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("045FA593-8799-42B8-BC8D-8968C6453507")]
  private interface IMFMediaBuffer {
    [PreserveSig] int Lock(out IntPtr buf, out uint maxLen, out uint curLen);
    [PreserveSig] int Unlock();
    [PreserveSig] int GetCurrentLength(out uint curLen);
    [PreserveSig] int SetCurrentLength(uint curLen);
    [PreserveSig] int GetMaxLength(out uint maxLen);
  }

  private static void WriteBE32(Stream s, int v) {
    byte[] b = { (byte)((v >> 24) & 0xFF), (byte)((v >> 16) & 0xFF), (byte)((v >> 8) & 0xFF), (byte)(v & 0xFF) };
    s.Write(b, 0, 4);
  }

  public static bool Stream(string path, long startMs, long spanMs, int maxSide, int maxFps, Stream output) {
    int hr = MFStartup(MF_VERSION, 0);
    if (hr < 0) return false;
    IMFAttributes attrs = null;
    IMFSourceReader reader = null;
    IMFMediaType reqType = null;
    IMFMediaType curType = null;
    try {
      if (MFCreateAttributes(out attrs, 1) < 0) return false;
      Guid vpKey = MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING;
      attrs.SetUINT32(ref vpKey, 1);
      if (MFCreateSourceReaderFromURL(path, attrs, out reader) < 0 || reader == null) return false;
      reader.SetStreamSelection(MF_SOURCE_READER_ALL_STREAMS, false);
      if (reader.SetStreamSelection(MF_SOURCE_READER_FIRST_VIDEO_STREAM, true) < 0) return false;
      if (MFCreateMediaType(out reqType) < 0) return false;
      Guid kMajor = MF_MT_MAJOR_TYPE, vVideo = MFMediaType_Video;
      Guid kSub = MF_MT_SUBTYPE, vRgb32 = MFVideoFormat_RGB32, vNv12 = MFVideoFormat_NV12;
      reqType.SetGUID(ref kMajor, ref vVideo);
      reqType.SetGUID(ref kSub, ref vRgb32);
      bool isNv12 = false;
      if (reader.SetCurrentMediaType(MF_SOURCE_READER_FIRST_VIDEO_STREAM, IntPtr.Zero, reqType) < 0) {
        // Windows 11/Server H.264/HEVC decoders universally support native NV12 even without a GPU XVP RGB32 converter.
        reqType.SetGUID(ref kSub, ref vNv12);
        if (reader.SetCurrentMediaType(MF_SOURCE_READER_FIRST_VIDEO_STREAM, IntPtr.Zero, reqType) < 0) return false;
        isNv12 = true;
      }
      if (reader.GetCurrentMediaType(MF_SOURCE_READER_FIRST_VIDEO_STREAM, out curType) < 0 || curType == null) return false;

      Guid kSize = MF_MT_FRAME_SIZE;
      ulong packedSize;
      if (curType.GetUINT64(ref kSize, out packedSize) < 0) return false;
      int srcW = (int)(packedSize >> 32);
      int srcH = (int)(packedSize & 0xFFFFFFFFUL);
      if (srcW <= 0 || srcH <= 0) return false;

      int rotDeg = 0;
      Guid kRot = MF_MT_VIDEO_ROTATION;
      uint uRot = 0;
      if (curType.GetUINT32(ref kRot, out uRot) >= 0) rotDeg = (int)(uRot % 360);
      else {
        IMFMediaType natType = null;
        if (reader.GetNativeMediaType(MF_SOURCE_READER_FIRST_VIDEO_STREAM, 0, out natType) >= 0 && natType != null) {
          try { if (natType.GetUINT32(ref kRot, out uRot) >= 0) rotDeg = (int)(uRot % 360); }
          finally { Marshal.ReleaseComObject(natType); }
        }
      }
      bool swapDims = (rotDeg == 90 || rotDeg == 270);
      int dispW = swapDims ? srcH : srcW;
      int dispH = swapDims ? srcW : srcH;

      int srcStride = isNv12 ? srcW : (srcW * 4);
      Guid kStride = MF_MT_DEFAULT_STRIDE;
      uint uStride;
      if (curType.GetUINT32(ref kStride, out uStride) >= 0 && uStride != 0) srcStride = unchecked((int)uStride);

      double nominalFps = 30.0;
      Guid kRate = MF_MT_FRAME_RATE;
      ulong packedRate;
      if (curType.GetUINT64(ref kRate, out packedRate) >= 0) {
        uint num = (uint)(packedRate >> 32), den = (uint)(packedRate & 0xFFFFFFFFUL);
        if (num > 0 && den > 0) nominalFps = (double)num / den;
      }

      int clampedMaxSide = Math.Max(64, Math.Min(1280, maxSide));
      int clampedMaxFps = Math.Max(1, Math.Min(60, maxFps));
      double scale = Math.Min(1.0, (double)clampedMaxSide / Math.Max(dispW, dispH));
      int outW = Math.Max(2, ((int)Math.Round(dispW * scale) / 2) * 2);
      int outH = Math.Max(2, ((int)Math.Round(dispH * scale) / 2) * 2);
      double effFps = Math.Min(clampedMaxFps, nominalFps > 1.0 ? nominalFps : 30.0);

      long clampedStart = Math.Max(0L, startMs);
      long endMs = clampedStart + Math.Max(1L, spanMs);
      if (clampedStart > 0) {
        Guid empty = Guid.Empty;
        PropVariantI8 pos = new PropVariantI8 { vt = 20 /* VT_I8 */, hVal = clampedStart * 10000L };
        reader.SetCurrentPosition(ref empty, ref pos);
      }

      string fpsStr = effFps.ToString("F2", System.Globalization.CultureInfo.InvariantCulture);
      string hdr = "{\"ok\":true,\"chunked\":true,\"width\":" + outW + ",\"height\":" + outH + ",\"fps\":" + fpsStr + "}\n";
      byte[] hdrBytes = System.Text.Encoding.UTF8.GetBytes(hdr);
      try {
        output.Write(hdrBytes, 0, hdrBytes.Length);
        output.Flush();
      } catch (IOException) {
        return true;
      }

      int outRow = outW * 4;
      byte[] packet = new byte[8 + outRow * outH];
      int absStride = Math.Abs(srcStride);
      int needBytes = isNv12 ? (absStride * (srcH + (srcH + 1) / 2)) : (absStride * srcH);
      byte[] srcCopy = new byte[needBytes];
      int uvBase = absStride * srcH;

      double minStepMs = 1000.0 / clampedMaxFps;
      long lastSentPts = -1;
      while (true) {
        int actualIdx, flags;
        long ts100ns;
        IMFSample sample;
        if (reader.ReadSample(MF_SOURCE_READER_FIRST_VIDEO_STREAM, 0, out actualIdx, out flags, out ts100ns, out sample) < 0) break;
        if ((flags & MF_SOURCE_READERF_ENDOFSTREAM) != 0) { if (sample != null) Marshal.ReleaseComObject(sample); break; }
        if (sample == null) continue;
        try {
          long ptsMs = ts100ns / 10000L;
          if (ptsMs > endMs) break;
          if (lastSentPts >= 0 && (ptsMs - lastSentPts) < minStepMs * 0.85) continue;
          IMFMediaBuffer buf;
          if (sample.ConvertToContiguousBuffer(out buf) < 0 || buf == null) continue;
          try {
            IntPtr ptr; uint maxLen, curLen;
            if (buf.Lock(out ptr, out maxLen, out curLen) < 0) continue;
            try {
              if (curLen < (uint)needBytes) continue;
              Marshal.Copy(ptr, srcCopy, 0, needBytes);
              for (int i = 0; i < 8; i++) packet[i] = (byte)((ptsMs >> (56 - i * 8)) & 0xFF);
              bool bottomUp = !isNv12 && srcStride < 0;
              for (int y = 0; y < outH; y++) {
                int dy = Math.Min(dispH - 1, (int)((long)y * dispH / outH));
                int dstRowOff = 8 + y * outRow;
                for (int x = 0; x < outW; x++) {
                  int dx = Math.Min(dispW - 1, (int)((long)x * dispW / outW));
                  int sx, sy;
                  if (rotDeg == 90) { sx = dy; sy = srcH - 1 - dx; }
                  else if (rotDeg == 180) { sx = srcW - 1 - dx; sy = srcH - 1 - dy; }
                  else if (rotDeg == 270) { sx = srcW - 1 - dy; sy = dx; }
                  else { sx = dx; sy = dy; }
                  int doff = dstRowOff + x * 4;
                  if (isNv12) {
                    int Y = srcCopy[sy * absStride + sx] - 16;
                    if (Y < 0) Y = 0;
                    int uvOff = uvBase + (sy >> 1) * absStride + (sx & ~1);
                    int U = srcCopy[uvOff] - 128;
                    int V = srcCopy[uvOff + 1] - 128;
                    int c = 298 * Y;
                    int r = (c + 409 * V + 128) >> 8;
                    int g = (c - 100 * U - 208 * V + 128) >> 8;
                    int b = (c + 516 * U + 128) >> 8;
                    packet[doff] = (byte)(b < 0 ? 0 : (b > 255 ? 255 : b));
                    packet[doff + 1] = (byte)(g < 0 ? 0 : (g > 255 ? 255 : g));
                    packet[doff + 2] = (byte)(r < 0 ? 0 : (r > 255 ? 255 : r));
                    packet[doff + 3] = 0xFF;
                  } else {
                    int so = (bottomUp ? (srcH - 1 - sy) : sy) * absStride + sx * 4;
                    packet[doff] = srcCopy[so];
                    packet[doff + 1] = srcCopy[so + 1];
                    packet[doff + 2] = srcCopy[so + 2];
                    packet[doff + 3] = 0xFF;
                  }
                }
              }
            } finally { buf.Unlock(); }
          } finally { Marshal.ReleaseComObject(buf); }
          try {
            WriteBE32(output, packet.Length);
            output.Write(packet, 0, packet.Length);
            output.Flush();
          } catch (IOException) {
            return true; // app closed stdout pipe on stop/Esc; exit stream cleanly without emitting Fail JSON
          }
          lastSentPts = ptsMs;
        } finally { Marshal.ReleaseComObject(sample); }
      }
      try {
        WriteBE32(output, 0);
        output.Flush();
      } catch (IOException) { }
      return true;
    } finally {
      if (curType != null) Marshal.ReleaseComObject(curType);
      if (reqType != null) Marshal.ReleaseComObject(reqType);
      if (reader != null) Marshal.ReleaseComObject(reader);
      if (attrs != null) Marshal.ReleaseComObject(attrs);
      MFShutdown();
    }
  }
}
'@
  Add-Type -TypeDefinition $src -Language CSharp
  $script:mfLoaded = $true
}

function VideoStream($path, [int64]$startMs, [int64]$spanMs, [int]$maxSide, [int]$maxFps) {
  if (-not [System.IO.File]::Exists($path)) { return Fail 'no picture in it' }
  EnsureMfVideo
  $ok = [TrawlMfVideo]::Stream($path, $startMs, $spanMs, $maxSide, $maxFps, $out)
  if (-not $ok) { return Fail 'no picture in it' }
}

while ($null -ne ($line = $in.ReadLine())) {
  if ($line.Length -eq 0) { continue }
  $f = $line.Split("`t")
  try {
    switch ($f[0]) {
      'probe' { Probe $f[1] }
      'frame' { Frame $f[1] ([int64]$f[2]) ([int]$f[3]) }
      'audio' { AudioInternal $f[1] ([int64]$f[2]) ([int64]$f[3]) 16000 1 256000 }
      'audio_play' { AudioInternal $f[1] ([int64]$f[2]) ([int64]$f[3]) 44100 2 1411200 }
      'video_stream' { VideoStream $f[1] ([int64]$f[2]) ([int64]$f[3]) ([int]$f[4]) ([int]$f[5]) }
      'quit' { exit 0 }
      default { Fail 'bad request' }
    }
  } catch {
    # The answer to the app stays a fixed phrase; the real reason goes to standard error only when a developer asks for it.
    if ($env:TRAWL_MEDIA_DEBUG) { [Console]::Error.WriteLine($_.Exception.ToString()) }
    Fail 'could not read it'
  }
}
