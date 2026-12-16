# MotionSalt Downscaler

MotionSalt Downscaler is an Android video downscaling and compression app powered entirely by **GitHub Actions** and a **private** GitHub storage repository. Google Colab has been completely removed.

- **Latest signed release:** [`app-v1.0.39`](https://github.com/motionssalt/MotionSalt-Downscaler/releases/latest) (universal, `arm64-v8a`, `armeabi-v7a`, `x86_64`)
- **Processor repository (public):** `motionssalt/MotionSalt-Downscaler`
- **Storage repository (private):** `motionssalt/motionsalt-download-runner`

## Quick start

1. Install the signed APK for your device from the [latest release](https://github.com/motionssalt/MotionSalt-Downscaler/releases/latest) (signed with the existing release key, so it installs cleanly over earlier builds).
2. Open the app and paste your GitHub Personal Access Token (PAT) on the first-launch Connect screen.
3. Tap **Connect**. The app verifies your account, confirms the private storage repository (`motionsalt-download-runner`), checks that `msd-process.yml` is active, and checks `MSD_STORE_TOKEN` (already configured on `motionssalt/MotionSalt-Downscaler`).
4. Create a job in **New Job** using direct HTTP(S) links, Google Drive links, `.torrent` files, or `magnet:?` URIs, choose your compression and subtitle options, and download outputs as they finish.

## Key features

- **Privacy-preserving split:** The public workflow receives only an opaque `job_id`. Source URLs, `.torrent` files, titles, live progress, and output files live strictly in the private storage repository (`jobs/<job_id>.json` and `job-<job_id>` releases). Filenames, URLs, and tokens are never logged in public workflow logs.
- **Sources:** Direct HTTP(S) links, Google Drive (including large-file confirmation handling), `.torrent` files with on-device file selection, and `magnet:?` links with remote metadata inspection and file selection.
- **Compression & encoding:** HEVC (`libx265` on CPU; automatic `hevc_nvenc` only when `nvidia-smi` and a real NVENC probe succeed, with CPU fallback).
  - **Visually lossless** (default): CRF 20 (`medium` preset).
  - **Balanced:** CRF 25 (`medium` preset).
  - **True lossless:** `lossless=1` (`medium` preset) — the app warns that output files may be larger than the source.
  - Configurable target resolution (never upscales), preset (`ultrafast`/`fast`/`medium`/`slow`), container (`mkv`/`mp4`), audio (`copy`/`aac`/`opus`), and existing subtitle handling (`all`/`none`).
- **AI subtitles:** Optional Faster-Whisper generation as external `.srt` or embedded inside MKV (automatically normalized to external `.srt` for MP4), selectable model, language (including auto-detect), and `all` vs `missing_only` mode.
- **Streaming workflow & live progress:** Downloads the next file while encoding/uploading the current file; emits per-file stage, percentage, speed, size, ETA, and original/final bytes with `% saved` to private release notes. Download completed files while remaining files in the job are still processing, individually, multi-selected, or packed in `outputs.zip`.
- **Resilience:** Offline reconnect with backoff polling, duplicate-job prevention, cancel, retry/resume (re-dispatching the same `job_id` skips verified completed files), checkpoints with automatic continuation before GitHub's 6-hour job limit (5h20m soft limit, up to 20 continuations), stale-upload recovery, and automatic temp cleanup.
- **Secure Android storage:** PAT is encrypted at rest with Android Keystore AES-256-GCM (excluded from Android backups) and stripped on 302 asset redirects. Outputs save to `Movies/MotionSalt Downscaler`, `Download/MotionSalt Downscaler`, or a user-selected SAF folder.

## Documentation

- [Setup, PAT permissions, workflows, compression, limits & troubleshooting](docs/ACTIONS_SETUP.md)
- [Architecture & removed Colab components](docs/ARCHITECTURE.md)
- [Changelog](CHANGELOG.md)
- [Remaining manual checks & limits](docs/REMAINING.md)
- [Build state](BUILD_STATE.json) and [findings / verification log](docs/FINDINGS.md)
