# Architecture

MotionSalt Downscaler splits control/compute and private storage cleanly across two repositories with Google Colab completely removed:

- **Public compute repo (`motionssalt/MotionSalt-Downscaler`):** Hosts the Android source, backend media helpers, `actions/` pipeline code, and GitHub Actions workflows. Receives only opaque inputs (`job_id`, optional `generation`, `handover_id`). Never receives or logs source URLs, filenames, titles, or tokens.
- **Private storage repo (`motionssalt/motionsalt-download-runner`):** Hosts private job manifests (`jobs/<job_id>.json`), atomic CAS checkpoints (`state/<job_id>.json` + `.prev.json`), private per-job GitHub Releases (`job-<uuid>`), release assets (including `.partNNN` + `.manifest.json` for outputs > `1.9375 GiB`), and private JSON event timelines in the release body.

## Pipeline modules (`actions/`)

- **`actions/storage.py`:** Pure-logic core with zero credentials:
  - Verified limits (`ASSET_LIMIT = 2 GiB`, `SAFETY_MARGIN = 64 MiB`, `DEFAULT_PART_SIZE = 1.9375 GiB`).
  - Streaming splitter (`split_iter` / `split_file`), manifest validation (`validate_manifest`), verified reassembly (`reassemble`).
  - Upload gate (`verify_upload`: exists + `state == "uploaded"` + exact size + SHA-256).
  - Disk guard (`disk_ok`), orphan split-part detection (`orphan_split_parts`).
  - Asset ledger helpers (`record_ledger_entry`, `verify_ledger_against_release`, `rebuild_state_from_release`).
  - Strict deletion guard (`may_delete_release`: stored `release_id` + `^job-<uuid>$` tag + app ownership).
  - Atomic state machine (`pending → claimed → uploading → uploaded → verified → done` / `failed`), leases & heartbeats, `GhContentsStore` (GitHub Contents API CAS using blob SHA with `.prev.json` backup), handover decisions, loop guards (max 20 generations, no-progress stop, exponential backoff), and sweeper candidate filter.
- **`actions/pipeline.py`:** End-to-end processor:
  - Validated private manifest loader, direct HTTP/Drive fetcher (with Drive virus-scan confirm handling), pure-Python bencode `.torrent` parser & `select_files`, `aria2c` torrent/magnet fetcher/inspector (with token stripping and isolated env).
  - Producer-consumer single-file pipeline with `disk_guard` before each file and `df` logging after each file.
  - Intra-process `_STORE_LOCK` serializing heartbeat, CAS state updates, task claims, and transitions; reconciles verified ledger entries to `done` in `_persist_progress` and `_finish_state`.
  - Upload via temporary name (`<name>.uploading`) → verify (`state`, size, SHA-256) → rename via PATCH → delete local file immediately. Never overwrites existing final assets (matching hash skips; mismatch fails safely).
  - Split uploads via `split_iter` deleting each part immediately after verified upload, then uploading `<name>.manifest.json`.
  - `Events` ring buffer (200 entries) preserving `done`, `inspected`, and `failed` summaries ahead of transient progress ticks, published to private release notes (`< 115 KB`).
  - Ledger verification before early-exiting on completed jobs so deleted assets trigger targeted recovery without redoing intact files.
  - Automatic handover at `MSD_SOFT_LIMIT_SECONDS` (default 18,000 s / 5 h): verify ledger against release, persist checkpoint, `prepare_handover`, dispatch `msd-process.yml` with `generation + 1` and unique `handover_id`, poll Actions API until the new run is `in_progress` and holds the lease, then exit gracefully. Bounded exponential backoff; marks `needs_attention` on failure.
  - Test-only simulation hook (`sim_fixture` in private job JSON only, never used for production jobs): starts loopback `scripts/sim_fixture.py`, supports `sim_copy: true` (stream-copy) or `sim_copy: false` (real `libx265` encode).
- **`actions/sweeper.py`:** Scheduled every 15 minutes (`.github/workflows/msd-sweeper.yml`). Finds non-terminal jobs with expired leases, respects 10-minute cooldown, marks explicitly cancelled jobs `cancelled`, and re-dispatches stalled jobs.
- **`actions/release_cleanup.py`:** Guarded deletion of one job's release, assets, tag, `jobs/<id>.json`, staged `jobs/<id>/` files, and `state/<id>*.json`, followed by GitHub re-query confirmation.

## Concurrency & handover architecture

```
msd-process.yml concurrency group: msd-<job_id>-g<generation> (cancel-in-progress: false)
  - Blocks duplicate runs of the SAME generation (plus lease check in code).
  - Allows generation g+1 to start IN PARALLEL, take the lease, and be confirmed
    in_progress BEFORE generation g exits gracefully.
  - Superseded generations (env_gen < state_gen) exit immediately.
```

## Android app modules (`app/`)

- **`:core` (pure JVM Kotlin):**
  - `GitHubClient.kt`: `verifyAndSetup`, `stageTorrentFile`, `stageProcessingJob`, opaque `dispatchProcessingJob`, `findProcessingRun`, `listProcessingRuns`, `listProcessingReleases`, `cancelWorkflowRun`, `retryProcessingRun`, `deleteProcessingReleaseChecked` (guarded delete + GitHub re-query), streaming `downloadProcessingAsset` (PAT stripped on 302 redirect).
  - `SplitStorage.kt`: `SplitManifest`, `SplitPackage`, SHA-256 helpers, `isPartAlreadyVerified` (resume support), atomic `reassembleParts` (verifies every part + final SHA-256 before removing parts).
  - `ActionsModels.kt`: job config (`compact` mode, `storage_mode`: `release` / `download_only`), timeline parser (generation, run ID, lease owner, last heartbeat), release & split asset grouping.
  - `TorrentParser.kt`, `AppInfo.kt`, `OutputSelection.kt`, `RangeSelection.kt`, `Redaction.kt`, `SaveLocation.kt`.
- **`:app` (Jetpack Compose / Material 3):**
  - `SecureCredentialStore.kt` (Android Keystore AES-256-GCM PAT store), `AppPrefs.kt`, `ActionsRepository.kt` (split download/resume/reassembly, guarded delete with confirmed status & retry, 50 GB pre-start warning, Download-only mode, live handover timeline reconnect).
  - UI: `ConnectScreen.kt`, `HomeScreen.kt` (live handover metadata + delete confirmation), `NewJobScreen.kt` (Compact preset, Download-only toggle, 50 GB warning), `DownloadsScreen.kt`, `SettingsScreen.kt`, `Shell.kt`.

## Removed Google Colab components & replacements

| Removed Colab component | Replacement |
| --- | --- |
| `notebooks/MotionSalt_Downscaler_App.ipynb` | `.github/workflows/msd-process.yml` + `actions/pipeline.py` |
| `app/colabhost/` Gradle module | First-launch PAT flow (`ConnectScreen.kt`) + `GitHubClient.kt` |
| `app/.../colab/` manager, pairing/tunnel UI, foreground service, segment downloader | `ActionsRepository.kt` + `GitHubClient.downloadProcessingAsset` + `SplitStorage.kt` |
| 44 legacy `backend/msd/*.py` modules | Retained only `errors.py`, `media.py`, `subtitles_ai.py`, `version.py` (`2.0.0`) |
| `backend/requirements.txt` (FastAPI/uvicorn/libtorrent/qrcode) | `urllib3`, `faster-whisper`, `av>=11,<17` (`ffmpeg`/`aria2c` via apt) |
| `host-frontend/` | Not needed |
| `github-runner/msd-remote-download.yml` & `msd_gh_downloader.py` | `.github/workflows/msd-process.yml` + `actions/pipeline.py` + `actions/sweeper.py` |
| Obsolete workflows (`gofile-live.yml`, `platform-probe.yml`, `tunnel-bench.yml`, `android-instrumented.yml`) | `backend-tests.yml`, `android-build-release.yml`, `msd-process.yml`, `msd-sweeper.yml` |
