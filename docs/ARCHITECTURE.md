# Architecture

MotionSalt Downscaler splits **compute** (public repository) from **data** (private repository) so unlicensed or private media, filenames, and source links are never exposed publicly.

## High-level data flow

```text
Android App (:app + :core)
  │  PAT stored in Android Keystore (AES-256-GCM)
  │
  ├── 1. PUT jobs/<job_id>/t<i>.torrent (optional) ──► motionsalt-download-runner (PRIVATE)
  ├── 2. PUT jobs/<job_id>.json (manifest)         ──► motionsalt-download-runner (PRIVATE)
  ├── 3. POST workflow_dispatch { job_id }         ──► motionssalt/MotionSalt-Downscaler (PUBLIC)
  │                                                         │
  │                                                         ▼ msd-process.yml -> actions/pipeline.py
  │                                                         │ (reads manifest via MSD_STORE_TOKEN)
  │                                                         │ (strips token before media subprocesses)
  │                                                         │
  │                                                         ▼ creates/updates release `job-<job_id>`
  ├── 4. Poll runs + private release notes         ◄── motionsalt-download-runner (PRIVATE)
  └── 5. GET release asset (302 strips PAT!)       ◄── signed object storage URL -> phone folder
```

## Privacy & credential isolation

1. **Opaque dispatch:** `msd-process.yml` accepts only `job_id` matching `^[A-Za-z0-9_-]{1,64}$` and sets `run-name: msd-<job_id>`.
2. **Fail-closed privacy check:** Before writing or reading any manifest, both the Android app (`GitHubClient.stageProcessingJob`) and the workflow/pipeline confirm `private == true` on the storage repository.
3. **Subprocess isolation:** `actions/pipeline.py` removes `GH_TOKEN` from `os.environ` into a module-level variable at startup. Only `gh` invocations receive `_gh_env()`; `ffmpeg`, `ffprobe`, `aria2c`, and `faster-whisper` run with `_safe_media_env()` (no tokens) and redirected stdout/stderr.
4. **Opaque asset names & sanitized public logs:** Uploaded assets use generated names (`file1-1.mkv`, `file1-1.srt`, `meta-1.torrent`, `outputs.zip`). Human-readable titles and display names are written strictly to the private `job-<job_id>` release notes via `gh release edit --notes-file -` stdin (never passed in CLI arguments).
5. **Redirect PAT stripping:** `GitHubClient.downloadProcessingAsset` issues the authenticated asset API call with `followRedirects = false`, validates the redirect host whitelist, and streams the 302 target URL with **no `Authorization` header**, verifying exact byte size and SHA-256 digest when present.

## Private manifest schema (`jobs/<job_id>.json`)

```json
{
  "action": "process",
  "title": "Optional private title",
  "sources": [
    { "url": "https://example.com/video.mp4", "name": "video.mp4" },
    { "torrent_path": "jobs/<job_id>/t0.torrent", "name": "pack.torrent", "select_files": [1, 2] },
    { "torrent_release_tag": "job-insp-...", "torrent_asset": "meta-1.torrent", "select_files": [2] }
  ],
  "height": 720,
  "mode": "visually_lossless",
  "preset": "medium",
  "container": "mkv",
  "audio": "copy",
  "subtitle_keep": "all",
  "subtitles": "srt",
  "subtitles_when": "all",
  "subtitle_model": "base",
  "subtitle_language": "auto",
  "package": "zip"
}
```

- `action`: `"process"` (default) or `"inspect"` (magnet/torrent metadata-only; uploads `meta-1.torrent` and emits `inspected` event with file list to private release notes).
- `sources`: 1–32 entries (plain URL strings are also accepted for backward compatibility).

## Pipeline execution (`actions/pipeline.py`)

- **Bencode parser:** Pure-Python decoder (`parse_torrent_bytes`) extracts torrent name, infohash, and 1-based file indices matching `aria2c --select-file`.
- **Google Drive:** `backend/msd/media.py` rewrites share URLs and `resolve_drive_confirm` parses large-file HTML confirmation pages with cookie forwarding.
- **Producer-consumer concurrency:** A bounded queue (`maxsize=1`) downloads the next source/file while encoding and uploading the current file.
- **FFmpeg & Whisper:** Restricts FFmpeg inputs with `-protocol_whitelist file,pipe` and `-format_whitelist`. Verifies encoded output with `ffmpeg -xerror -f null -` before uploading. Enforces `< 2 GiB` strictly. Reuses `backend/msd/subtitles_ai.py` for Faster-Whisper inference.
- **Private timeline:** Buffers up to 200 recent JSON events in the `job-<job_id>` release body (trimmed below 115 KB while preserving `done`, `inspected`, and `failed` events; terminal `job` writes are retried and required). Each event records `file`, `stage`, and optional `percent`, `speed_bps`, `bytes`, `total_bytes`, `eta_s`, `original_bytes`, `final_bytes`, `reduction_pct`, `display_name`, `asset_name`, `srt_asset`, `error`.
- **Upload recovery:** `upload_asset` deletes stale `state != "uploaded"` (`starter`) assets before retrying, reuses identical already-uploaded assets matching SHA-256 + byte size, and retries up to 3 times with backoff.
- **Checkpoints, resume & continuation:** On startup, `_extract_checkpoint()` reads prior `done` events and cross-checks them against `state == "uploaded"` release assets. Verified outputs are skipped on resume (and re-downloaded only if needed to assemble `outputs.zip`). At `MSD_SOFT_LIMIT_SECONDS` (default 19,200 s / 5h20m), the pipeline emits `continuing` and dispatches `gh workflow run msd-process.yml -f job_id=<id>` (up to 20 continuations), or emits `paused_timeout` if self-dispatch fails.
- **Idempotency:** Already-complete jobs exit early with `"job already complete"` without reprocessing.

## Android app modules (`app/`)

- **`:core` (pure JVM Kotlin, unit-tested without Android):**
  - `GitHubClient.kt`: `verifyAndSetup`, `stageTorrentFile`, idempotent `stageProcessingJob`, opaque `dispatchProcessingJob`, `findProcessingRun` (picks newest run ID for retries/continuations), `listProcessingRuns`, `listProcessingReleases`, `cancelWorkflowRun`, `retryProcessingRun`, `deleteProcessingRelease`, streaming `downloadProcessingAsset`.
  - `ActionsModels.kt`: `ActionsDefaults`, `ActionsConnection`, `JobConfig`, `JobRecord` (timeline & release parser), `FileProgress`, `ReleaseAsset`, `InspectedTorrent`, `DownloadItem`, `ActionsFormat`.
  - `TorrentParser.kt`: Pure-Kotlin bencode `.torrent` parser and `select_files` range parser/formatter.
  - Retained helpers: `AppInfo.kt`, `OutputSelection.kt`, `RangeSelection.kt`, `Redaction.kt`, `SaveLocation.kt`.
- **`:app` (Jetpack Compose / Material 3):**
  - `data/SecureCredentialStore.kt`: Android Keystore AES-256-GCM PAT store (`msd_secure_creds`, excluded from backup in `backup_rules.xml` and `data_extraction_rules.xml`).
  - `data/AppPrefs.kt`: Connection state, job config, cached job history, output folder, auto-download toggle, theme/nav preferences.
  - `data/ActionsRepository.kt`: Single `StateFlow` owner — PAT verify/replace/disconnect, duplicate prevention (`manifestHash` + `pendingSubmission` ID reuse), `.torrent` staging, magnet inspect, cross-device history sync, 5 s polling with backoff up to 30 s when offline, cancel/resume/delete, authenticated downloads to SAF tree or `Movies`/`Download/MotionSalt Downscaler`, completion notifications, redacted local log.
  - `ui/`: `ConnectScreen.kt`, `HomeScreen.kt` (jobs list + `JobDetailScreen` with live timeline & download-while-processing), `NewJobScreen.kt`, `DownloadsScreen.kt`, `SettingsScreen.kt`, `Shell.kt`, `MsdApp.kt`, `Destinations.kt`.

## Removed Google Colab components & replacements

| Removed Colab component | Replacement |
| --- | --- |
| `notebooks/MotionSalt_Downscaler_App.ipynb` | `.github/workflows/msd-process.yml` + `actions/pipeline.py` |
| `app/colabhost/` Gradle module (embedded WebView Colab host) | First-launch PAT flow (`ConnectScreen.kt`) + `GitHubClient.kt` |
| `app/.../colab/` manager & pairing/tunnel UI, foreground Colab service, `dl/` segment downloader | `ActionsRepository.kt` + `GitHubClient.downloadProcessingAsset` + `HomeScreen`/`DownloadsScreen`/`SettingsScreen` |
| `backend/msd/` server/FastAPI/tunnel/libtorrent/Colab/bridge modules (44 files) | Retained only `errors.py`, `media.py`, `subtitles_ai.py`, `version.py` (`2.0.0`) |
| `backend/requirements.txt` (`fastapi`, `uvicorn`, `libtorrent`, `qrcode`, `requests*`, `python-multipart`) | `urllib3`, `faster-whisper`, `av>=11,<17` (plus `aria2c` and `ffmpeg` via apt) |
| `host-frontend/` | Not needed (no hosted pairing page) |
| `github-runner/msd-remote-download.yml` & `msd_gh_downloader.py` (and `app/.../assets/github/` copy + live copy in `motionsalt-download-runner`) | `.github/workflows/msd-process.yml` + `actions/pipeline.py` |
| Obsolete workflows (`gofile-live.yml`, `platform-probe.yml`, `tunnel-bench.yml`, `android-instrumented.yml`) & `scripts/` Colab/tunnel benchmarks | `backend-tests.yml`, `android-build-release.yml`, `msd-process.yml`, `scripts/ci_publish_log.sh` |
