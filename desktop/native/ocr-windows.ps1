# Windows.Media.Ocr as a long-lived helper (Windows PowerShell 5.1): one image path per line on stdin, one JSON line per image
# on stdout ({"path":..., "text":...}). The same protocol as native/ocr-stdin.swift. The recogniser is the on-device WinRT
# engine (Language.OCR capability); nothing is sent anywhere.
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Media.Ocr.OcrResult, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Graphics.Imaging, ContentType = WindowsRuntime]
$null = [Windows.Graphics.Imaging.SoftwareBitmap, Windows.Graphics.Imaging, ContentType = WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapPixelFormat, Windows.Graphics.Imaging, ContentType = WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapAlphaMode, Windows.Graphics.Imaging, ContentType = WindowsRuntime]
$null = [Windows.Storage.StorageFile, Windows.Storage, ContentType = WindowsRuntime]
$null = [Windows.Storage.FileAccessMode, Windows.Storage, ContentType = WindowsRuntime]
$null = [Windows.Storage.Streams.IRandomAccessStream, Windows.Storage.Streams, ContentType = WindowsRuntime]
$asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
  $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function Wait($op, [Type]$t) { $task = $asTask.MakeGenericMethod($t).Invoke($null, @($op)); $task.Wait(-1) | Out-Null; $task.Result }
$availableLangs = @()
try {
  $availableLangs = @([Windows.Media.Ocr.OcrEngine]::AvailableRecognizerLanguages | ForEach-Object { $_.LanguageTag })
} catch { $availableLangs = @() }
$engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages()
if ($null -eq $engine -and $availableLangs.Count -gt 0) {
  foreach ($langObj in [Windows.Media.Ocr.OcrEngine]::AvailableRecognizerLanguages) {
    $engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage($langObj)
    if ($null -ne $engine) { break }
  }
}
$stdout = [Console]::Out
while ($null -ne ($path = [Console]::In.ReadLine())) {
  if ($path -eq '__HANDSHAKE__') {
    $stdout.WriteLine((@{
      ready = ($null -ne $engine)
      languages = $availableLangs
      error = if ($null -eq $engine) { 'no_ocr_language_pack_installed' } else { '' }
    } | ConvertTo-Json -Compress))
    $stdout.Flush()
    continue
  }
  $text = ''
  $err = ''
  if ($null -eq $engine) {
    $err = 'no_ocr_language_pack_installed'
  } else {
    $stream = $null
    $raw = $null
    $converted = $null
    try {
      $file = Wait ([Windows.Storage.StorageFile]::GetFileFromPathAsync($path)) ([Windows.Storage.StorageFile])
      $stream = Wait ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
      $decoder = Wait ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
      $raw = Wait ($decoder.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])
      $bitmap = $raw
      if ($raw.BitmapPixelFormat -ne [Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8 -or $raw.BitmapAlphaMode -eq [Windows.Graphics.Imaging.BitmapAlphaMode]::Straight) {
        $converted = [Windows.Graphics.Imaging.SoftwareBitmap]::Convert($raw, [Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8, [Windows.Graphics.Imaging.BitmapAlphaMode]::Premultiplied)
        $bitmap = $converted
      }
      $result = Wait ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])
      $text = ($result.Lines | ForEach-Object { $_.Text }) -join "`n"
    } catch {
      $text = ''
      $err = $_.Exception.Message
    } finally {
      if ($null -ne $converted) { $converted.Dispose() }
      if ($null -ne $raw) { $raw.Dispose() }
      if ($null -ne $stream) { $stream.Dispose() }
    }
  }
  $payload = @{ path = $path; text = $text }
  if ($err -ne '') { $payload['error'] = $err }
  $stdout.WriteLine(($payload | ConvertTo-Json -Compress))
  $stdout.Flush()
}
