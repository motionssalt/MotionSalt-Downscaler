# Technical audit and architecture (updated 2026-12-16)

## Components
- `app/` Android (Kotlin, Compose, Material 3). Modules: `core` (pure JVM logic, unit tested), `colabhost` (embedded Colab browser and accounts), `app` (UI, services, MediaStore saving).
- `backend/msd` Python backend that runs in Colab: input and download (`fetcher.py`, `sources.py`, `torrent.py`), job runner (`jobs.py`), FFmpeg processor (`processor.py`), AI subtitles (`subtitles_ai.py`), range file server (`routes_files.py`), packaging (`package.py`), resume manifest (`manifest.py`).
- `notebooks/MotionSalt_Downscaler_App.ipynb` Colab-facing notebook; its wording is neutral about torrents and a test guards that (`tests/test_notebook.py`). Torrent logic stays readable in the Android app and in `backend/msd/torrent.py`.

## Pipeline (audit items 9 and 10)
1. User adds links, a .torrent or a magnet. Backend returns metadata only (no download).
2. User picks videos and sets the output plan (resolution, subtitles mode, MKV or MP4, SRT or embed, etc.) before any download. The plan is saved on the phone (`core/ProcessPlan.kt`, tests in `ProcessPlanTest.kt`) and applied to every file.
3. A streaming job (`JobManager.create_streaming`, `feed`, `end_feed`) accepts each file the moment it finishes downloading and passes the size/integrity gate. Processing of file 1 runs while file 2 downloads. Failed downloads never reach the queue. Tests: `test_streaming_pipeline.py`, `test_torrent_streaming.py`.
4. Downloads are restart-safe: stable work folders, finished files are reused, truncated files are rejected, duplicate starts for the same links are refused, running jobs are marked interrupted after a restart, stale work folders are cleaned while outputs are kept, disk guard before download (`test_resilience.py`).
5. Results leave Colab through the authenticated range server and the phone downloader (segmented, resumable, byte-identical after interruption: `DownloaderTest`, 12 tests).

## Android behaviour
- Saving: files are verified in app storage and then moved into `Movies/MotionSalt Downscaler` (video) or `Download/MotionSalt Downscaler` through MediaStore. No all-files access. Legacy write permission is only used below API 29 (`SavedFolder.kt`, `SaveLocation.kt`, `SavePolicyTest`).
- Selection: `core/RangeSelection.kt` holds the long-press, drag and range logic (10 JVM tests); the UI only feeds it touch positions.
- Background: foreground services of type `specialUse` with a persistent notification; notification model is pure and tested (`DlNotificationsTest`, `AlertsTest`).

## Known gaps (see CHANGELOG "Remaining limitations")
No real-device test, no real-Colab test, tap-to-open and UI Automator notification tests not run.
