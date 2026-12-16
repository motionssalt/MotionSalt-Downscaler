# CHANGELOG

Status words: VERIFIED = executed in CI or locally with a result recorded here. IMPLEMENTED = code present, not executed end to end. NOT RUN = no test exists or it could not run. Nothing here was marked fixed on the strength of a code change alone.

## 2026-12-16 — Actions-only processor migration (partial, not an app release)

- Added an isolated Android Actions preview and verified a real synthetic private release round trip. The processor now verifies uploaded bytes, retries transient release failures, and requires the terminal status write. No Colab removal or APK release.
- Processor now validates private manifests, sanitizes errors, isolates credentials from media subprocesses, reports HTTP/encode progress, handles MP4 text subtitles, supports ZIP output, and skips reprocessing terminal successful jobs.
- Production dispatch now requires private storage access and a restricted processing runner; Colab is unchanged in the released app. See [setup and limits](docs/ACTIONS_SETUP.md).

## 2026-12-16 — Optional GitHub Actions Download Backend, Individual/ZIP File Downloads & Real-Time Progress Broadcasting

### Fix: Honor GitHub Actions for selected torrent files
- Colab still inspects magnets and uploaded `.torrent` metadata. When GitHub Actions is selected, the selection button uses a dedicated dispatch endpoint, not the Colab payload downloader. Unavailable or outdated GitHub/Colab components produce an error, never a silent Colab fallback.
- The runner fetches the authorized selection over the paired tunnel, downloads only the selected videos and their matched subtitles, then transfers subtitles first so Colab can apply them during processing. Keep Colab paired: this torrent path requires direct handoff and does not stage public or temporary media artifacts.
- After installing the new APK, restart the Colab notebook to load the updated backend and use **Settings → GitHub Integration → Connect & Verify** to sync the new workflow and script to the runner repository. In-progress Colab downloads do not move automatically. New selections appear in **Downloads** and in the runner repository’s **Actions** tab.
- Verified locally with a loopback BitTorrent seeder, mocked GitHub dispatch, and actual runner-to-Colab upload for both magnets and uploaded `.torrent` files. Hosted-runner peer connectivity was not tested here.

### Fix: Colab-direct GitHub Actions bridge & magnet link inspection (2026-12-16)
- **Root cause of screenshot failure (`gh_282a9055ce`)**: pasting a `magnet:?` URI into the **Links / Drive** box while GitHub Actions was selected sent the magnet URI directly to `requests.Session().get()` inside `msd_gh_downloader.py`, crashing with `No connection adapters were found for 'magnet:?...'`. In addition, the Magnet and `.torrent` tabs blocked users when GitHub Actions was selected, and `DownloadsScreen.kt` omitted `Failed N` counts and showed `Colab Processing: FAILED` even when no file reached Colab.
- **Direct Colab <-> GitHub Actions bridge** (`backend/msd/github_bridge.py`, `backend/msd/routes_github.py`): when GitHub is connected in Settings and Colab is paired, Android hands the PAT over the authenticated HTTPS tunnel to Colab's **in-memory** bridge (registered in `ctx.bus.add_secret`, never written to disk, wiped on Disconnect/close). Colab directly dispatches workflows, polls `msd-state/{job_id}` via ETags, captures 302 Azure Blob SAS URLs with `allow_redirects=False` (never leaking the PAT), pulls & SHA-256-verifies artifacts directly into Colab, deletes ephemeral artifacts/branches, and cancels runs directly.
- **Magnet / `.torrent` flow restored**: `NewJobScreen.kt` now auto-detects pasted `magnet:?` links in the Links box and routes them directly into metadata inspection so videos list immediately for selection. The Magnet and `.torrent` tabs remain usable even when GitHub Actions is selected (with clear messaging that Colab inspects metadata and handles P2P/torrent traffic while GitHub Actions handles direct HTTP/Drive links).
- **Runner & UI hardening**: `msd_gh_downloader.py` explicitly rejects `magnet:` and `.torrent` URIs before `requests.get()`; `DownloadsScreen.kt` now displays `Failed N` counts and an honest `"Colab Handoff: Not started"` state when a remote download fails before reaching Colab.
- **Verified in CI**: new tests in `backend/tests/test_github_bridge.py`, `test_magnet_uri_rejected_cleanly_by_runner`, and `GitHubIntegrationTest`.

### New GitHub settings & PAT security
- Added an optional **GitHub Integration** section in Settings (`SettingsScreen.kt`): PAT input with show/hide toggle, Connect & Verify button, connection status badge, configurable repository name (default `motionssalt-downloads`), repository status, and Disconnect button.
- Optional by design: users without a PAT continue using Google Colab for both downloading and processing.
- PAT storage uses Android Keystore-backed AES-256-GCM encryption (`SecureCredentialStore.kt`) and wipes credentials on Disconnect.
- PAT values are never hardcoded, never logged, never forwarded to Colab, masked in error messages (`Redaction.redactSecrets`), and stripped via `followRedirects=false` before fetching signed artifact SAS URLs.
- **Required PAT permissions**: fine-grained PAT with **Contents (Read & Write)**, **Actions (Read & Write)**, **Workflows (Read & Write)**, and **Administration (Read & Write)** for automatic repo creation/configuration (or classic `repo` + `workflow`).

### Repository creation & workflow architecture
- `GitHubClient.connectAndPrepareRepo()` validates the token, retrieves the authenticated user, checks for an existing repository (no duplicates), creates a **private** repository automatically if missing, enables Actions with `default_workflow_permissions: write`, and idempotently syncs `.github/scripts/msd_gh_downloader.py` and `.github/workflows/msd-remote-download.yml`.
- **Download backend selector** in New Job lets users choose Google Colab or GitHub Actions (selectable only when connected). Remembers the last choice and never silently switches backends when GitHub is disconnected.

### Transfer mechanism & Colab producer-consumer integration
- Large video files are **never committed to Git**.
- Primary path: **direct chunked streaming transfer** from the GitHub Actions runner to Colab (`/api/v1/transfers/*`) using a short-lived scoped transfer token masked with `::add-mask::`.
- Fallback path: **ephemeral GitHub Actions artifact** (`retention-days: 1`), enforcing a 450 MB budget below GitHub's 500 MB free private-repo artifact quota and providing cleanup APIs once Colab confirms transfer.
- Colab remains responsible for video downscaling, encoding, AI speech-to-text, subtitle embedding, and SRT output. Each completed file is verified (SHA-256 + byte count) and queued for Colab processing immediately without waiting for other downloads to finish.
- Fixed a bug in `github-runner/msd_gh_downloader.py` where `transfer_worker()` used the temp prefix `path.name` (`00_clip.mp4`) instead of `Path(rel_path).name` (`clip.mp4`) for progress events and artifact staging; added collision-safe artifact renaming, Content-Length integrity checks, and transient HTTP retry (429/502/503/504 and `RequestException`).

### Individual & ZIP download modes
- Added file selection mode (`OutputSelection.kt`, `DownloadsScreen.kt`, `PackagingSection.kt`): Select All, Clear Selection, individual checkboxes, selected count, total selected size, **Download Individually** (single or multi-select saved directly to the dedicated output folder preserving original filenames), and **Download as ZIP** (full archive or selected-only archive preserving folder structure).

### Real-time structured progress broadcasting & unified live UI
- `msd_gh_downloader.py` emits structured progress events (`job_id`, `event_id`, `timestamp`, `stage`, `operation`, `filename`, `progress_pct`, `downloaded_bytes`, `total_bytes`, `download_speed_bps`, `transfer_speed_bps`, `eta_s`, `status`, `error`) covering initialization, source inspection, downloading, integrity verification, Colab transfer, retries, cancellation, failure, and completion.
- Progress is broadcast via two low-overhead channels: live push to Colab (`/api/v1/transfers/{id}/events`) and compact JSON updates on orphan branch `msd-state/{job_id}` polled with HTTP `If-None-Match` ETags (minimizing GitHub API rate-limit consumption). No scraping of raw console logs.
- `DownloadsScreen.kt` shows separate **Download**, **Transfer**, and **Colab Processing** status and progress bars per file, honest indeterminate bars when totals are unknown or initializing, DL/Xfer speeds, ETA, Completed/Active/Pending counts, and a clean timestamped Activity Timeline.

### Performance benchmarks & remaining limitations
- Added `scripts/benchmark_backends.py` to record initialization, download, transfer, and total durations for identical synthetic files across direct streaming vs GitHub-style producer-consumer workflows. No claim is made that GitHub Actions is faster in real-world usage without comparable live measurements on real sources and Colab.
- **Limitations**: GitHub Free private repos cap artifact storage at 500 MB (use direct Colab streaming for larger files). GitHub-hosted runner Acceptable Use Terms restrict non-project media workloads (see `docs/PLATFORM_EVALUATION.md`). Live phone UI checks, real PAT end-to-end run, and real Colab T4 benchmarks remain **NOT RUN** in CI.

### Verification notes (2026-12-16)
- Fixed `GitHubSecurityAndStoreTest.kt` to match current `OutputSelectionState`, `BackendAvailability`, and `Redaction.redactSecrets` APIs.
- Fixed `msd_gh_downloader.py` filename bug causing `test_artifact_fallback_and_quota_enforcement` failure; added Content-Length truncation integrity test and structured event field assertions in `backend/tests/test_github_backend.py`.

## 2026-12-16 audit round

### 1. Download performance
- Problem: reported ~40 min per 1 GB via Colab versus seconds on Webtor.
- Root cause: not provable here (no Colab in CI). The 0.43 MB/s implied rate points at the source, torrent peers or the tunnel, not the code path. Segmented range download with resume already existed (`backend/msd/fetcher.py`).
- Change: added `scripts/download_bench.py` and `.github/workflows/platform-probe.yml`; wrote `docs/PERFORMANCE.md`.
- Results (VERIFIED, real runs): with an 8 MB/s per-connection cap, 1/2/4/8/16 connections gave 8.0/16.0/32.0/63.6/124.1 MB/s; with a 12 MB/s link cap they plateau at 12.0. GitHub runner to a CDN: 183 MB/s single, about 660 MB/s with 8 ranges. Tunnel path: no benefit from more connections (run 49722773836).
- Not resolved: before/after on a real slow source through real Colab (NOT RUN). No Webtor-like speed is claimed.

### 2, 6. Progress bars and loading feedback
- Commit 52e6609 and later: determinate bars use real percentages, indeterminate bars are used when the total is unknown (setup, downloads, packaging, job monitor, per-file rows); busy banner in `Shell.kt` blocks duplicate starts. IMPLEMENTED, app builds in CI. On-device visual check: NOT RUN.

### 3. Background operation
- Foreground services with persistent notifications, permission explanations (`ui/Permissions.kt`). Emulator test `h_keepsDownloadingWithAppInBackground` passes for the downloader. Real-device OEM battery behaviour: NOT RUN.

### 4. Dedicated storage
- Files move into `Movies/MotionSalt Downscaler` or `Download/MotionSalt Downscaler` via MediaStore (`dl/SavedFolder.kt`); no all-files permission. Policy logic unit tested (`SavePolicyTest`).
- Regression found and fixed today: the emulator suite went red (4 of 10 tests) because tests read the old app-storage path after the move. Root cause: test read `File(uri.path)` while the record now holds a `content://` URI. Fix: read through ContentResolver (commit 8ef55d5). Re-run result: see "CI results" below.

### 5. Multi-file selection
- Logic extracted into `core/RangeSelection.kt` with 10 JVM tests (drag add and remove, range up and down, extend and shrink, stale anchor, clamping). UI in `NewJobScreen.kt` calls it. Touch behaviour on a real screen: NOT RUN.

### 7. Colab reliability
- Backend: restart-safe downloads, reuse of finished files, integrity gate, duplicate-start guard, interrupted-job marking after restart, stale cleanup, disk guard (`test_resilience.py`, 6 tests, passing in backend CI). A real Colab runtime kill: NOT RUN.

### 8. Torrent wording hidden in Colab
- Notebook text kept neutral; guarded by `test_notebook.py`. Android app and backend module remain explicit.

### 9, 10. Pre-download plan and overlapping download/processing
- Plan saved before download (`core/ProcessPlan.kt`, `ProcessPlanTest`). Streaming job accepts files as they finish; first video is processed before the second finishes (`test_first_video_is_processed_before_second_finishes_downloading`, `test_torrent_streaming.py` with real libtorrent). Backend CI green on 0510914.

### 11. Logger
- Clear, Export, Copy now equal-weight, single-line buttons with padding (`LogsScreen.kt`). Timestamps and level distinctions existed. Visual check on device: NOT RUN.

### 12. Colab vs GitHub Actions
- `docs/PLATFORM_EVALUATION.md`. Recommendation: keep Colab; do not run personal media downloads or transcoding on GitHub-hosted runners because their terms restrict use to the repository's own software project. Use Actions for build, test, release and probes only.

### 13, 14. Documentation and tests
- This file, `docs/ARCHITECTURE_AUDIT.md`, `docs/PERFORMANCE.md`, `docs/PLATFORM_EVALUATION.md`.
- Test summary: backend 206+ tests (CI), core JVM tests including the new selection tests, emulator downloader/notification tests.

## Remaining limitations
- No real Android phone and no real Colab runtime were available; everything touching them is NOT RUN, not passed.
- `reports/NOTIFICATION_TESTS.md` still lists NOT RUN items (tap-to-open, UI Automator shade, session-service kill test, real locked screen).
- Torrent downloading on Colab is against Colab's FAQ; it stays behind an explicit acknowledgement.

## CI results (this round)
- 8ef55d5: android-instrumented success (emulator downloader/notification tests pass again), android-build-release success, backend-tests success on b57a658.
- Fix commit after RangeSelectionTest compile error (line 62, `emptySet()` needed an explicit type): android-build-release (build plus JVM tests including the 10 selection tests) success, android-instrumented success.
- platform-probe run 49777052352 success (numbers in docs/PERFORMANCE.md).

## Release
- Signed release `app-v1.0.21` (commit af66054) is published with all four APKs. An earlier note in this round said no new release existed; that was wrong, releases are published automatically by CI on app changes. What is left is in `docs/REMAINING.md`.

## Post-release issues (2026-12-16, after app-v1.0.21)
- ISSUE-1 (Colab browser loading bar stuck) and ISSUE-2 (Colab reloads on maximise): root causes and fixes in `docs/ISSUES.md`. Status: fixed in app-v1.0.22 (e195ffb), CI green; on-device confirmation pending.

## 2026-12-16 Fix round — False libtorrent error, GPU/NVENC detection, Readiness & Diagnostics (`app-v1.0.24`)

### Root causes
- **False `libtorrent_missing`**: `backend/msd/torrent.py` bound `lt` once at import time before Setup installed `libtorrent`, and Setup verified in a child subprocess without refreshing the running interpreter (`docs/FINDINGS.md`, `ISSUE-3`).
- **Notebook GPU default & NVENC verification**: `notebooks/MotionSalt_Downscaler_App.ipynb` lacked `"accelerator": "GPU"` in root metadata; NVENC availability was not verified with an actual test encode or paired with runtime `libx264` fallback (`ISSUE-4`).

### Modified components
- **Notebook (`notebooks/MotionSalt_Downscaler_App.ipynb`)**:
  - Root metadata: added `"accelerator": "GPU"` alongside `"colab": {"provenance": [], "gpuType": "T4"}` (hint only; Python cannot force T4 allocation).
  - Single code cell: updated GPU query to `nvidia-smi --query-gpu=name,memory.total`, shows allocated GPU model/VRAM or clear `Runtime > Change runtime type > T4 GPU > Save` instruction on CPU; added `python-multipart>=0.0.9` and `av>=11,<17` to the cell's package list. Kept free of torrent terminology (`test_notebook.py`).
- **Backend (`backend/msd/`)**:
  - `deps.py` (new): `DependencyManager` (`not_run`, `installing`, `failed`, `installed`, `needs_verification`), `refresh_import_system()`, idempotent `ensure()` via `sys.executable -m pip`, `.msd-deps.json` restart marker.
  - `hardware.py` (new): `nvidia-smi` parsing for any GPU + VRAM, `nvenc_test()` real `256x256` `h264_nvenc` encode check, `ffmpeg_info()`, `cuda_info()` (CTranslate2 + PyTorch if already loaded), `diagnostics()`.
  - `setup.py`: 7-step initialization order (`python`, `gpu_check`, `ffmpeg`, `dependencies`, `verify`, `download_engine`, `processing_engine`), `ready` gated on `done` + all dependencies `installed`, `/setup/start` no longer short-circuits when `ready` is `False`, GPU capabilities propagated (`gpu_mem_total_mb`, `gpu_mem_free_mb`, `nvenc_reason`, `cuda`, `gpu_hint`).
  - `torrent.py`: dynamic `_load_lt()` via `deps.load("libtorrent")`; accurate `dependency_installing` vs `libtorrent_missing` errors.
  - `selftest.py`: uses `deps.load()` for package checks.
  - `processor.py`: NVENC encode when verified usable + CPU `libx264` runtime fallback on failure (`encoder_fallback_reason`); decoding/filters/audio/subtitles remain on CPU.
  - `routes_setup.py`, `server.py`, `domain.py`: added `GET /api/v1/setup/diagnostics`, `ready`/`dependency_state` in `/health`, wired `DependencyManager`.
- **Android app (`app/`)**:
  - `core/RuntimeStatus.kt` (new), `core/Models.kt`, `core/ProcessPlan.kt`: `RuntimeReadiness` state machine (`Disconnected`, `NotRun`, `Installing`, `Failed`, `Ready`, `NeedsVerification`) + recovery actions, `RuntimeDiagnostics` formatter, `SetupCapabilities` GPU VRAM/reason/CUDA/hint fields, `ProcessPlan.useNvenc` default `true` (`gpu_encode`).
  - `data/SessionRepository.kt`, `ui/HomeScreen.kt`, `ui/SetupScreen.kt`, `ui/NewJobScreen.kt`: live `RuntimeReadiness` state & recovery buttons on both `HomeScreen` and `SetupScreen`, auto-loaded `Runtime Diagnostics` card with live disconnect handling, VRAM & NVENC status in `SetupScreen` and `NewJobScreen`, reset stale `setup`/`runtimeDiagnostics` when switching sessions.
- **Dependencies**:
  - Notebook cell package list synced with `python-multipart>=0.0.9` and `av>=11,<17` (matching `backend/requirements.txt`). `libtorrent>=2.0` and `faster-whisper>=1.0` + `av>=11,<17` managed idempotently by `DependencyManager`.

### Test results
- **VERIFIED (`backend-tests` run `49785796503`)**: 233 passed, 1 skipped (`test_real_gpu_nvenc_encodes`). Covers `test_deps.py` (7), `test_fresh_env.py` (real venv Setup + pip install `libtorrent` + simulated restart `needs_verification` + missing-dependency failure), `test_hardware.py` (5 passed, 1 skipped), `test_setup.py` (4), `test_notebook.py` (2).
- **VERIFIED (`android-build-release` run `49785796499`)**: Gradle build + `:core` JVM tests (including `RuntimeStatusTest` against real backend JSON vectors) passed; signed `app-v1.0.24` APKs published.
- **VERIFIED (`android-instrumented` run `49785796577`)**: 10/10 emulator tests passed.
- **NOT RUN**: `test_real_gpu_nvenc_encodes`, real Colab T4 session, and real Android phone verification (no GPU/Colab/phone in sandbox or CI runners).

### Remaining Colab limitations
- Colab FAQ restricts torrenting and media/file serving on managed runtimes; torrent mode stays behind explicit policy acknowledgement.
- Colab free-tier GPU allocation is subject to Google quota/availability; `"accelerator": "GPU"` + `"gpuType": "T4"` is a hint and cannot guarantee a GPU.
- Idle/backgrounded free Colab runtimes may still be reclaimed by Google.

### Tunnel startup hang (`ISSUE-5`, commit `293bc6b`, live in Colab immediately via `main`)
- **Root cause**: `cloudflared-quic` prints a `trycloudflare.com` URL over HTTPS even when UDP/7844 is blocked, then loops retrying QUIC without exiting; `check_public` waited the full `reach=60s` timeout per attempt, and `colab.py` dropped `phase == "checking"` status updates.
- **Fix**: Abort `check_public` / URL wait immediately when `cloudflared` logs fatal QUIC dial or rate-limit errors, tighten `Timeouts(url=15, reach=20, total=160, backoff_base=1.0, backoff_cap=6.0)`, and show `"Verifying <provider> connection..."` during `phase == "checking"`.
- **Verified**: `backend-tests` run `49790785306` (`235 passed, 1 skipped`), including `test_quic_hang_after_url_aborts_immediately_and_falls_back` and `test_checking_phase_updates_progress_card`.
