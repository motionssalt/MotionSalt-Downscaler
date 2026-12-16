# CHANGELOG

Status words: VERIFIED = executed in CI or locally with a result recorded here. IMPLEMENTED = code present, not executed end to end. NOT RUN = no test exists or it could not run. Nothing here was marked fixed on the strength of a code change alone.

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
