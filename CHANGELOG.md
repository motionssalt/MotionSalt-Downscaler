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
- ISSUE-1 (Colab browser loading bar stuck) and ISSUE-2 (Colab reloads on maximise): root causes and fixes in `docs/ISSUES.md`. Status: fix committed, CI result and on-device confirmation recorded there once available.
