# Open issues log

## ISSUE-1  Loading bar in the Colab browser stays at the start although the page has loaded (reported 2026-12-16, release app-v1.0.21)
- Symptom: screenshot shows the bar at about 10% with the Colab notebook fully rendered. The Upscaler app shows the bar moving and finishing.
- Root cause (found by reading both apps): `colabhost/ColabHostController` updates its `snapshot` correctly (`onPageStarted`, `onProgressChanged`, `onPageFinished`). The Upscaler's `ColabHostManager` collects that flow for the life of the app (`observeController`). The Downscaler's `ColabHostManager` copied the snapshot into the UI state only at a few moments (`syncSnapshot` on open, `syncFromController` after closing a popup) and never kept listening. So the UI kept the first value (`progress = 10`, `isLoading = true`) forever. `isLoading` was also never cleared when loading finished.
- Fix (this commit): `observeController()` in `ColabHostManager.init` mirrors progress, loading, title, URL and popup state continuously; the bar is shown only while `isLoading && progress in 1..99`, as in the Upscaler.
- Verification: build, JVM tests and emulator suite green on e195ffb; released as app-v1.0.22. No test covers the embedded browser state, so the behaviour itself is UNVERIFIED until Victor checks on the phone (open Colab, the bar should fill and disappear).

## ISSUE-2  Colab reloads every time the browser is maximised (reported 2026-12-16)
- Symptom: after Minimize, tapping Show Colab reloads the notebook; progress in the page is lost.
- Root cause (from code comparison, not yet observed on a device): the Downscaler mounted the WebView in two different places, a 1 dp box while minimized and the full-screen overlay while visible. Switching moved the WebView between parents (removed, re-attached, resized from 1 dp to full size). The Upscaler keeps the WebView in one permanent full-size slot and only changes the toolbar and padding, and its comment says it is so toggling visibility never detaches it. A 1 dp viewport also makes Colab lay out as if the page were hidden.
- Fix (this commit): `Shell.kt` now keeps one permanent slot (`ColabHostBrowserOverlay`) whenever a WebView exists; the normal app UI is drawn over it while minimized; `ColabHostBrowserOverlay` hides its toolbar and safe-area padding when minimized and its back handler only acts when visible.
- Risk: the reload may have another trigger (Colab's own reconnect logic or Activity recreation). If it still reloads after this build, capture the app log lines around maximise and check for Activity recreation (rotation, theme change).
- Verification: build and emulator suite green on e195ffb, released as app-v1.0.22. On-device check: NOT RUN.

## Why these were missed earlier
Earlier rounds verified the downloader, notifications and backend with CI tests; no test exercised the embedded browser state, and the CHANGELOG marked progress bars as "on-device visual check NOT RUN". The earlier statement that the progress bars were fixed covered the job, download and packaging bars, not this one.

## ISSUE-3  False "libtorrent is not installed in this runtime. Run Setup first." after Setup (fixed in a80d8ce / 03f8943, release app-v1.0.24)
- **Symptom**: After running Setup successfully, submitting a magnet or `.torrent` still failed with `libtorrent is not installed in this runtime. Run Setup first.`
- **Root cause**: `backend/msd/torrent.py` bound `lt` once at module import time when the backend started in Colab before Setup ran, and Setup verified `libtorrent` in a child subprocess rather than refreshing and importing inside the running backend interpreter.
- **Fix**: Added `backend/msd/deps.py` (`DependencyManager`, `refresh_import_system()`, idempotent `ensure()` using `sys.executable -m pip`, per-session `.msd-deps.json` restart detection), updated `torrent.py` (`_load_lt()` on demand), updated `setup.py` (7-step initialization order, `ready` flag gated on `dependencies.state == "installed"`), added `GET /api/v1/setup/diagnostics`, and updated Android (`RuntimeStatus.kt`, `HomeScreen.kt`, `SetupScreen.kt`, `SessionRepository.kt`) to display real runtime states and recovery actions (`Run Setup`, `Retry Setup`, `Verify runtime`, `Reconnect`).
- **Verification**: Verified in GitHub Actions (`backend-tests` run `49785796503` including real fresh-venv `test_fresh_env.py` and `test_deps.py`; `android-build-release` run `49785796499` including `RuntimeStatusTest`). Real Colab confirmation pending Victor.

## ISSUE-4  Notebook defaulted to CPU and lacked real GPU/NVENC verification & diagnostics (fixed in a80d8ce / ae49673 / 03f8943, release app-v1.0.24)
- **Symptom**: Opening the Colab notebook did not request a GPU accelerator by default, and the app/backend lacked real VRAM reporting, NVENC test-encode verification, and a runtime diagnostics panel.
- **Root cause**: `notebooks/MotionSalt_Downscaler_App.ipynb` had `colab.gpuType: "T4"` without `"accelerator": "GPU"`, and `setup.py` / `hardware.py` did not test `h264_nvenc` with an actual encode or fall back at runtime if NVENC failed.
- **Fix**: Added `"accelerator": "GPU"` to notebook metadata; updated the notebook cell to inspect `nvidia-smi` for any allocated GPU model/VRAM and give clear instructions when on CPU (without claiming Python can force a T4, and keeping torrent wording out); added `backend/msd/hardware.py` (model/VRAM, CTranslate2 CUDA, optional PyTorch CUDA, FFmpeg listed encoders + real `h264_nvenc` test encode); updated `processor.py` to retry with CPU `libx264` if `h264_nvenc` fails; defaulted `ProcessPlan.useNvenc` to `true` (stored under `gpu_encode`) when NVENC is verified usable; added VRAM/NVENC/diagnostics UI in `HomeScreen.kt`, `SetupScreen.kt`, and `NewJobScreen.kt`.
- **Verification**: Parsing, real CPU runtime checks, and real FFmpeg `h264_nvenc`-failure-to-`libx264` fallback pass in CI (`test_hardware.py`, `49785796503`); GPU-hardware test `test_real_gpu_nvenc_encodes` is **NOT RUN** (no GPU in CI). Real Colab T4 session verification pending Victor.

## ISSUE-5  Open secure tunnel stuck ~2 minutes on "Trying Cloudflare (QUIC) (attempt 2 of 8)" (reported 2026-12-16, fixed in 293bc6b)
- **Symptom**: Colab cell showed `Open secure tunnel — Running · 114.3s` with `Trying Cloudflare (QUIC) (attempt 2 of 8)`.
- **Root cause**:
  1. `Timeouts` in `backend/msd/tunnel.py` defaulted to `url=25s, reach=60s`, so a failed HTTP/2 attempt plus a second attempt took up to 2+ minutes before reaching SSH fallbacks (`Pinggy`, `localhost.run`).
  2. When UDP/7844 (QUIC) is blocked on a runtime, real `cloudflared` still acquires a `trycloudflare.com` URL over HTTPS, logs `ERR Failed to dial a quic connection`, and stays alive retrying QUIC forever instead of exiting. Because `check_public()` only checked `proc.poll() is None`, it stayed stuck polling for the full `reach=60s` timeout.
  3. `backend/msd/colab.py` ignored `on_status` events with `phase == "checking"`, leaving the card text frozen on `"Trying Cloudflare (QUIC)..."` throughout reachability checks.
- **Fix (`293bc6b`)**:
  - `backend/msd/tunnel.py`: `_Child._drain` sets `self.fatal` when rate-limit (`_RATE`) or QUIC dial failure (`_QUIC` on a `quic` strategy) is logged; `_attempt()` aborts URL wait / `check_public()` immediately when `fatal` is set; tightened `Timeouts(url=15, reach=20, total=160, backoff_base=1.0, backoff_cap=6.0, rounds=2)` and `ConnectTimeout=10` for SSH; added `attempt`/`of` to `checking` events.
  - `backend/msd/colab.py` & `backend/msd/pairing_card.py`: update the card during `phase == "checking"` to show `"Verifying <provider> connection (attempt X of Y)..."`.
- **Verification**: `backend-tests` run `49790785306` on `293bc6b` passed (`235 passed, 1 skipped`, including new `test_quic_hang_after_url_aborts_immediately_and_falls_back` and `test_checking_phase_updates_progress_card`). Live Colab re-run pending Victor.
