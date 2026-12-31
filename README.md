<div align="center">

<a href="https://trawlsearch.com">
  <img src="site/favicon.svg" width="88" height="88" alt="Trawl logo" />
</a>

<h1>Trawl</h1>

<p>
  <strong>Private, offline search across your photos, documents, screenshots, voice notes, videos, and apps: by meaning, OCR, or speech, in 100 languages.</strong>
</p>

<p>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-111111?style=flat" alt="Apache-2.0 License" /></a>
  <a href="https://github.com/Crane-AI-Labs/trawl/releases/tag/v1.4.1"><img src="https://img.shields.io/badge/Release-v1.4.1-111111?style=flat&logo=github&logoColor=FFD400" alt="Release v1.4.1" /></a>
  <a href="PRIVACY.md"><img src="https://img.shields.io/badge/Telemetry-None-146B37?style=flat" alt="Zero Telemetry" /></a>
  <a href="https://trawlsearch.com"><img src="https://img.shields.io/badge/Website-trawlsearch.com-FFD400?style=flat&labelColor=111111" alt="trawlsearch.com" /></a>
  <a href="https://app.trawlsearch.com"><img src="https://img.shields.io/badge/Web%20Demo-Try%20in%20Browser-FFD400?style=flat&labelColor=111111" alt="Try Web Demo" /></a>
</p>

<p>
  <a href="#download">Download</a> &nbsp;·&nbsp;
  <a href="#what-trawl-finds">Features</a> &nbsp;·&nbsp;
  <a href="#supported-file-types">File Types</a> &nbsp;·&nbsp;
  <a href="#verifiable-privacy">Why Offline</a> &nbsp;·&nbsp;
  <a href="#benchmarks">Benchmarks</a> &nbsp;·&nbsp;
  <a href="#build-from-source">Build from Source</a>
</p>

</div>

<br />

https://github.com/user-attachments/assets/ccb3d680-b544-4a83-812f-eb773df30507

<br />

## What Trawl Finds

Describe what is *inside* a file, even when its filename is `IMG_4821.jpg`, `Scan_004.pdf`, or `PTT-20260412-WA0008.opus`:

| Capability | Example Queries | How It Works Locally |
|---|---|---|
| **Visual & Scene Search** | `"happy man singing"`, `"sunset by the water"`, `"the dog at the lake"` | On-device multimodal image and video-frame search with smooth 30 fps hardware video preview. No cloud tagging. |
| **Text Inside Images & PDFs (OCR)** | `"wifi password"`, `"receipt from hardware shop"`, `"50000"` *(matches `50k` / `50,000`)* | Reads screenshots, photographed receipts, scanned PDFs, Office docs, and `.xls` sheets with Apple Vision Rev3 multi-script OCR on macOS and on-device OCR across Android, Windows, and Linux. |
| **100 Languages & Dual-Layer Multilingual Search** | Russian, Arabic, French, Swahili, Japanese, Luganda, Spanish, Hindi & 92 more | **100 interface languages** with full RTL BiDi layout plus **Schema v10 dual-layer FTS5** (lossless original text alongside script-folded recall for Cyrillic `ё`/`е`, diacritics, Arabic harakat, and CJK bigrams). |
| **Zero-Forfeit Run-On & Natural Queries** | `"where did I save that boarding pass from entebbe to nairobi..."` | Soft-glue core weighting keeps every word active in FTS5 exact-phrase matching and highlighting (never forfeiting literal OCR phrases) while handling 6 to 35+ word conversational queries cleanly on Desktop and Android. |
| **Spoken Words in Audio & Video** | `"meeting about the budget"`, `"school fees due Friday"` | On-device speech transcription in **English** plus optional offline packs on Desktop 1.3.0+ & Android 1.2.0+ for **5 East African languages**: Luganda, Swahili, Runyankole, Acholi, and Lusoga *(beta)*. |
| **Clean, Organize & Virtual Topics** | Open **Clean**, **Organize**, or **Topics** | Review exact duplicates and similar photos (Desktop Grid/Stack cards + Android 50/50 Split Loupe), organize messy folders into smart collections with 1-click Undo, and browse automatic Virtual Topics. |
| **Semantic App Search & Calculator** | `type:app music production`, `18% of 450000`, `2.5 GB to MB` | Find installed apps by what they do (macOS, Windows, Linux, Android) and evaluate math or unit conversions offline. |
| **Local AI Agents (MCP, Opt-in)** | Connect Claude Code CLI, Claude Desktop, Cursor, or local tools | Opt-in loopback-only (`127.0.0.1` / `stdio`) Model Context Protocol server in Trawl Desktop with 1-click Claude Code CLI setup, expandable agent prompt preview, and per-folder allow/exclude scopes ([`skills/trawl-mcp/SKILL.md`](skills/trawl-mcp/SKILL.md)). |

---

## Supported File Types

Verified across a **241-file real-device format sweep** (0 crashes on damaged, truncated, or misnamed files):

| Category | Read by Content (Meaning, OCR, Speech, Full Text) | Name-Only / Safe Handling |
|---|---|---|
| **Photos** | `JPG`/`JPEG`, `PNG`, `GIF`, `WebP`, `BMP`, `ICO`, `HEIC`, `AVIF`, `TIFF`, `JPEG 2000`, `TGA`, `PCX`, `PPM`, `JPEG XL` | Visual + OCR indexing; skips thumbnail caches, sticker packs, and tiny icons automatically. |
| **Screenshots** | `JPEG`, `PNG` | Full OCR text extraction (including amounts, receipts, Wi-Fi passwords, and IDs) + visual search. |
| **Video** | `MP4`, `MOV`, `M4V`, `3GP`, `3G2`, `MKV`, `WebM`, `AVI`, `FLV`, `MPEG-TS`, `WMV`, `MPEG-PS`, `OGV` | Searches keyframe visuals, on-screen text (OCR), and spoken audio; unsupported codecs fall back safely to filename. |
| **Audio & Voice Notes** | `MP3`, `MP2`, `AAC`, `M4A`, `WAV`, `FLAC`, `OGG`, `OPUS`, `WAPTT` *(WhatsApp)*, `AMR`, `3GA`, `MKA`, `WebM`, `Speex`, `WMA`, `AC-3`, `AIFF`, `CAF`, `AU` | On-device speech transcription + sound labels (voice notes, recordings, meetings). |
| **Documents & Office** | `PDF` *(text + scanned OCR)*, `DOCX`, `DOC`, `ODT`, `RTF`, `XLSX`, `XLS`, `ODS`, `PPTX`, `ODP`, `EPUB` | Extracts full text, tables, slides, and scanned pages; structured previews on Desktop. |
| **Text, Web & Code** | `TXT`, `Markdown` (`.md`), `HTML`, `CSV`, `TSV`, `JSON`, `XML`, `SVG`, `VCF`, and common source code files | Indexed verbatim with exact-phrase + semantic search. |
| **Archives, Clutter & Damaged Files** | `ZIP`, `APK` *(indexed by filename)* | Hidden folders, `.nomedia`, trash, temp/log files, and chat databases stay out of your index; corrupted files are logged and skipped without crashing. |

<p align="center">
  <img src="docs/formats.svg" width="560" alt="Chart of file formats Trawl reads by content vs filename, plus skipped clutter and graceful handling of damaged files." />
</p>

---

## Download

All desktop and mobile releases are free, open source, and published directly on [GitHub Releases (`v1.4.1`)](https://github.com/Crane-AI-Labs/trawl/releases/tag/v1.4.1) with `SHA256SUMS`.

| Platform | Download (`v1.4.1`) | Notes |
|---|---|---|
| **macOS** *(Apple Silicon, 13+)* | [`Trawl-1.4.1-arm64.dmg`](https://github.com/Crane-AI-Labs/trawl/releases/download/v1.4.1/Trawl-1.4.1-arm64.dmg) | Apple Vision Rev3 OCR, Full-Screen Quick Search (`⌘Space`), 100 UI languages & MCP. Right-click -> **Open** on first launch if unsigned. |
| **Windows** *(64-bit x64)* | [`Trawl-1.4.1.msi`](https://github.com/Crane-AI-Labs/trawl/releases/download/v1.4.1/Trawl-1.4.1.msi) | Unsigned release: SmartScreen -> **More info** -> **Run anyway**. |
| **Linux** *(Debian/Ubuntu x64)* | [`trawl_1.4.1_amd64.deb`](https://github.com/Crane-AI-Labs/trawl/releases/download/v1.4.1/trawl_1.4.1_amd64.deb) | `sudo apt install ./trawl_1.4.1_amd64.deb` (`ffmpeg` for video). |
| **Android** *(64-bit, Android 11+)* | [`trawl-1.4.1.apk`](https://github.com/Crane-AI-Labs/trawl/releases/download/v1.4.1/trawl-1.4.1.apk) | Full semantic, OCR, 100 languages, Elastic Lens search bar, Clean Split Loupe, Topics, App Search, 1-tap `⋮` file actions, Add files picker, 4x2 Widget & voice-note search (`~49 MB`, 25x lower flash wear). |
| **Android Go** *(32/64-bit, 2 GB RAM)* | [`trawl-go-1.4.1.apk`](https://github.com/Crane-AI-Labs/trawl/releases/download/v1.4.1/trawl-go-1.4.1.apk) | Lightweight dual-ABI words + OCR edition (`~27 MB`). No model download needed. |
| **Web Demo** *(Any modern browser)* | [**app.trawlsearch.com**](https://app.trawlsearch.com) | Runs locally in WebAssembly + OPFS. Zero file uploads. |
| **iPhone (iOS)** | *In progress* | Native on-device iOS app under active development (`PrivacyInfo.xcprivacy` with "Data Not Collected"). |

### Offline Model Bundles & East African Speech Packs

All AI weights are optional offline zips published in [**`models-v1`**](https://github.com/Crane-AI-Labs/trawl/releases/tag/models-v1). Drop a zip into your `Downloads` folder and Trawl verifies its signature and SHA-256 checksums locally before loading:

- **Core search bundles:**
  - `trawl-models.zip` *(670 MB)*: Desktop & Android devices with 3 GB+ RAM.
  - `trawl-models-lite.zip` *(304 MB)*: Android devices with 2 GB RAM.
- **Offline East African speech packs on Desktop 1.3.0+ & Android 1.2.0+ (~101 MB each):**
  - Luganda (`trawl-speech-lg.zip`), Swahili (`trawl-speech-sw.zip`), Runyankole (`trawl-speech-nyn.zip`), Acholi (`trawl-speech-ach.zip`), and Lusoga beta (`trawl-speech-xog.zip`) on Android 1.2.0+ & Desktop 1.3.0+.

<details>
<summary><strong>Official Android signing certificate (SHA-256)</strong></summary>

```text
3d056763b58093e91006f00b44d98d47bfe5f26140be6105598363e670708d80  (CN=Trawl, O=Crane AI Labs, C=UG)
```

</details>

---

## Verifiable Privacy

Trawl does not ask you to trust a privacy policy; it is built so you can verify it yourself ([`PRIVACY.md`](PRIVACY.md)):

- **Zero internet permission on Android:** `trawl-1.4.1.apk` and `trawl-go-1.4.1.apk` declare **zero `android.permission.INTERNET`** and **zero `QUERY_ALL_PACKAGES`**. Verify any APK yourself:
  ```bash
  aapt dump permissions trawl-1.4.1.apk | grep INTERNET || echo "0 network permissions"
  ```
- **100% on-device storage & indexing:** Your index lives exclusively in local SQLite/FTS5 + quantized vectors on your device. No account, no telemetry, no analytics, no ads, and Trawl only moves or trashes files when you explicitly review and confirm in Clean or Organize.
- **Opt-in loopback-only Local AI Agents (MCP):** Off by default; when enabled on Desktop, binds strictly to `127.0.0.1` or local `stdio`, requires a per-device bearer token, and enforces explicit per-folder allow/exclude scopes.
- **Zero-upload Web Demo with WebCrypto Vault Lock:** [`app.trawlsearch.com`](https://app.trawlsearch.com) indexes selected folders entirely inside your browser (WebAssembly + OPFS, strict `connect-src 'self'` CSP), encrypting local file indexes with client-side WebCrypto (`PBKDF2` + `AES-256-GCM`).

---

## Benchmarks

Measured on real consumer hardware with zero cloud assistance. Full methodology and device traces live at [trawlsearch.com/how-we-measured.html](https://trawlsearch.com/how-we-measured.html).

| Platform & Device | Benchmark | Trawl | Built-in OS Search |
|---|---|---:|---:|
| **macOS** *(Apple M5)* | Opaque-filename corpus *(semantic, OCR, visual, speech)* | **24 / 24** | 6 / 24 *(Spotlight)* |
| **macOS** *(Apple M5)* | Exact document keyword queries *(fair baseline)* | **6 / 6** | 6 / 6 *(Spotlight)* |
| **Core Engine (`v1.4.1`)** | Zero-forfeit run-on & literal-glue queries *(6 to 35 words, 6 languages, 0/6 NegFP)* | **26 / 26 (100% R@1)** | n/a |
| **Android** *(Galaxy A06 & TECNO KN4)* | Semantic, OCR & spoken-word queries | **5 / 5** | 0 / 5 *(Built-in)* |
| **Android** *(Galaxy A06, 4 GB RAM)* | Scroll smoothness (heavy frame jank) | **6.1%** *(4.1x fewer stutters)* | 25.3% *(Samsung Gallery)* |

---

## Build from Source

Requires **JDK 21** (Android SDK platform 36/37 for Android builds). See [`ARCHITECTURE.md`](ARCHITECTURE.md) and [`CONTRIBUTING.md`](CONTRIBUTING.md) for system internals and development workflow.

```bash
# Desktop (macOS / Windows / Linux)
cd desktop && ../gradlew run                         # launch Desktop app locally
cd desktop && ../gradlew test                        # run Desktop test suite

# Android (Full 64-bit & Go 32/64-bit)
./gradlew :app:assembleGoDebug                       # build Trawl Go (no native AARs required)
./gradlew :app:assembleFullDebug                     # build Full edition (after fetching native AARs)
./gradlew :app:testFullDebugUnitTest :app:testGoDebugUnitTest
```

<details>
<summary><strong>Native AARs, model bundles, and release signing</strong></summary>

<br />

- **Native libraries (`app/libs/`, required for the `full` Android flavor):**
  - Fetch `sherpa-onnx` AAR: `scripts/fetch-asr.sh`
  - Build `onnxruntime-slim` AAR: `TRAWL_BUILD_SSH=user@host scripts/ort-slim/build.sh` (see [`scripts/ort-slim/README.md`](scripts/ort-slim/README.md))
- **Model bundles:** Place source weights in `bench-data/` and run `scripts/pack-bundle.sh` (`LITE=1` for 2 GB bundle). Local unsigned testing builds accept unsigned bundles with `-PallowUnsignedModels=true`.
- **Signed Android releases:** Generate a local keystore via `scripts/make-signing-key.sh` (written to `~/.gradle/gradle.properties`, never committed), then run:
  ```bash
  ./gradlew :app:assembleFullRelease :app:assembleGoRelease -PtrawlPublish=true
  ```
- **Desktop installers:** Run `packageDmg` (macOS), `packageMsi` (Windows), or `packageDeb` (Linux) from `desktop/`.

</details>

<details>
<summary><strong>Open models, libraries & credits</strong></summary>

<br />

| Model / Library | Role | License |
|---|---|---|
| [EmbeddingGemma 2](https://huggingface.co/google/embeddinggemma-2) *(Google)* | Semantic search over text & images | Apache-2.0 |
| [TinyCLIP](https://github.com/microsoft/Cream) *(Microsoft)* | Fast photo visual search while indexing | MIT |
| [Parakeet-TDT-CTC-110M](https://huggingface.co/nvidia/parakeet-tdt_ctc-110m) *(NVIDIA)* | On-device English speech transcription | CC-BY-4.0 |
| [nsfw-image-detection-384](https://huggingface.co/Marqo/nsfw-image-detection-384) *(Marqo)* | Optional private-preview blur | Apache-2.0 |
| Silero VAD, CED-mini, Moonshine tiny | Voice activity, sound labels & speech | MIT / Apache-2.0 |
| LiteRT-LM, sherpa-onnx, ONNX Runtime, PdfBox-Android, zstd-jni, Atkinson Hyperlegible | Runtime, OCR/PDF, compression & typography | See [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) |

Inspired in design philosophy by [DigUp](https://github.com/ARahim3/DigUp) (MIT); zero code copied.

</details>

---

## License

Copyright 2026 **Crane AI Labs**. Open source under the [**Apache License, Version 2.0**](LICENSE). See [`NOTICE`](NOTICE) and [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) for bundled model and library attributions.
