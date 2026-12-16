# FINDINGS (append-only, timestamped)

## 2026-12-16T02:57:26Z  Session start: access, repo, environment
- GitHub access works with the fine-grained PAT passed as env var GITHUB_PAT through a git credential helper (never in a URL or file). `GET /user` = 200 (login motionssalt). `GET /repos/motionssalt/MotionSalt-Upscaler` = 200. `GET /repos/motionssalt/MotionSalt-Downscaler` = 404 before creation; `POST /user/repos` = 201, so the token can create repos.
- Build sandbox: Ubuntu, python 3.12, 1 CPU, 3 GB RAM, ~10 GB disk, ffmpeg 6.1.1 with libx264/libx265/libass/NVENC encoders compiled in, ffprobe, java, keytool. No Android SDK/Gradle (dl.google.com, services.gradle.org not allowed), so Android builds and Android tests run on GitHub Actions. pypi.org works (libtorrent 2.1.3 cp312 wheel downloads).
- Sandbox cannot download Actions job logs (blob host blocked). Upscaler workaround reused: workflows push a log tail to orphan branch `ci-logs`; read via raw.githubusercontent.com.
- Upscaler repo studied (read-only): backend/msu (tunnel chain cloudflared http2/quic -> pinggy -> localhost.run, supervisor, keep-alive cell, black box/rendezvous worker, vitals), Android app (colabhost module, SessionService, ColabHostManager, signing/CI). Working toolchain from there: AGP 9.4.1, Kotlin 2.4.0, compileSdk 37.1, Gradle 9.7.1, JDK 17, build-tools 37.0.0, Compose BOM 2026.11.01. Known history: Colab session died when the tab was backgrounded; embedded browser (WebView + foreground service + wake/wifi locks) is the chosen fix. Upscaler FINDINGS (K1) say free Colab may still reclaim idle runtimes; nothing in runtime code can fix that; do not fake user activity.

## 2026-12-16T02:57:26Z  COLAB FAQ: restricted activities (read before building tunnel file serving) - AFFECTS DESIGN
Sources fetched today via web search of research.google.com/colaboratory/faq.html ("Which activities are restricted in Colab?", "Why does my Colab runtime keep terminating prematurely?"). The FAQ says these are disallowed from managed runtimes (free runtimes without a positive compute-unit balance "may be terminated at any time without warning"):
1. "file hosting, media serving, or other web service offerings not related to interactive compute with Colab"
2. "downloading torrents or engaging in peer-to-peer file-sharing"
3. "connecting to remote proxies"; remote desktops/SSH shells; bypassing the notebook UI; using multiple accounts to work around limits; mining; DoS; password cracking; deepfakes.
Impact on this project (honest reading):
- TORRENT INPUT (mandatory in the brief) is, by the FAQ's own words, a disallowed activity on managed Colab runtimes. Risk: runtime termination and possible restriction of the Google account used. This is a policy risk to the owner's account, not a technical limit. Mitigations implemented: torrent mode is OFF until the user explicitly acknowledges this risk in the app (the backend refuses torrent calls without the acknowledgement flag); libtorrent is configured for download-only behaviour (upload rate capped very low, no seeding after completion, session stopped when idle); the notice is shown in the app and in the notebook; and the whole backend runs unchanged on any Linux host (own VM, Colab local runtime, Colab Enterprise/GCP) because the notebook is only a launcher.
- FILE SERVING through the tunnel (Q6: phone downloads results over HTTP range requests) is "media serving"/"web service" in the FAQ's wording and the tunnel is a "proxy"-like pattern. The Upscaler already used this pattern and Victor chose it; kept, but: files are served only to the authenticated app, only the job's own outputs, and only while a job result is pending; nothing public; the FAQ risk is documented in the app (About) and README.
- The embedded keep-alive browser is legitimate use of the notebook UI (a real cell executes, a real tab is open). Nothing here simulates activity.
- Final report must mention all of the above.

## 2026-12-16T02:57:26Z  Decisions at start
- host-frontend/: my host does not need a front-end, so none is created (brief: "Hosts that do not require a front-end: do nothing here").
- Package/app id com.motionsalt.downscaler, deep link motionsalt-downscaler://connect?code=MSD1.<...>.

## 2026-12-16T03:03:44Z  Incident: a real PAT literal was put into a test file (caught before it left the machine)
GitHub push protection rejected my first backend commit: backend/tests/test_dlog.py contained the real token as a test string. The commit had not been pushed; I replaced it with a synthetic fake token, amended the local commit and verified the real token is absent from the tree and from `git log -p`. Rule going forward: tests use only synthetic secrets (`github_pat_FAKE...`). Nothing was exposed (push was declined by the server).

## 2026-12-16T03:40:17Z  Session 2: environment check & Q1 completion
- Current sandbox: Debian 12, Python 3.11.2, ffmpeg 6.1 / ffprobe, 4.0 GB RAM, 189 GB disk. PyPI reachable (`libtorrent 2.1.3.0` and `faster_whisper 1.2.1` installed into `/tmp/ms_venv`); `apt-get` times out in sandbox, Android SDK not in sandbox (uses GitHub Actions `android-build-release.yml`).
- Verified release `app-v1.0.1` is published with signed universal + per-ABI APKs (`arm64-v8a`, `armeabi-v7a`, `x86_64`).
- Fixed 4 leftover `MSU` references in `backend/msd/` (`connection.py` `MSD1.`, `priority.py` `MSD_NO_PRIORITY`, `tunnel_diag.py` `MSD1.[redacted]`, `pairing_card.py` `msdTimer`) plus `tests/vectors/connection_codes.json` and `tests/fake_cloudflared.py`.
- `test_auth`, `test_connection`, `test_dlog`, `test_events`, `test_subtitles`, `test_tunnel`, `test_vitals` all pass locally. `test_colab::test_unwritable_content_dir...` and `test_heartbeat`/`test_keepalive`/`test_memguard` await Q2 `setup.py` + `routes_misc.py` (`/api/v1/shutdown`).
- Added `host-frontend/index.html`, synced full prompt (including AI Subtitle Generation) to `docs/BUILD_PROMPT.md` (PAT redacted), added `.github/workflows/backend-tests.yml`.

## 2026-12-16 04:15 UTC — Q5 Backend + AI Subtitle Generation Verified (195/195 Tests Passed)
- Implemented `backend/msd/subtitles_ai.py` (`faster-whisper 1.2.1`, auto-detect + Whisper language map, CUDA `float16` w/ CPU `int8` warning fallback, SRT timestamp validation, non-destructive `safe_srt_target` naming), `backend/msd/processor.py` (`144p..1080p`/`original` downscale with never-upscale & no-reencode pass-through, 10-bit HDR -> `zscale+tonemap` -> 8-bit `yuv420p`, MKV ASS/PGS/chapters/font preservation, MP4 external sidecar `.ass`/`.sup`/font export + DTS audio fallback to MKV, single-pass downscale + MKV SRT embed, FFprobe verification diff), `backend/msd/jobs.py` & `routes_jobs.py`.
- Added real FFmpeg + Faster-Whisper test suites (`test_processor_q5.py`, `test_subtitles_ai.py`) using programmatic HDMV PGS `.sup` bitmap subtitles and real EN/JA speech `.ogg` fixtures. Full suite passed **195/195** locally (`libtorrent 2.1.3.0`, `faster-whisper 1.2.1`, `ffmpeg 4.4.2`).
- Fixed Android `DownloadActivityModelsTest.kt` (`Health` args), CI run `49715269656` passed (tests + APK build).
- Generated `reports/TORRENT_IMPLEMENTATION_TESTS.md` and `reports/SUBTITLE_GENERATION_TESTS.md` honestly documenting executed vs blocked items.

## 2026-12-16T04:26:36Z  Q6 start: notification gap analysis + backend range file server
- Existing: foreground progress notification (setup/job/server-side download), alerts for setup done / job done / job failed / session lost. MISSING: phone-side download (Q6) so no download progress or download-complete/failed notifications, and no range-capable file route (ROUTE_MODULES listed routes_files but it did not exist).
- Added backend/msd/routes_files.py: GET/HEAD /api/v1/files/{job}/{path} with single-range 206, suffix/open ranges, 416, If-Range+ETag, traversal-safe; GET /api/v1/files/{job} lists size+etag+sha256. Tests: backend/tests/test_files_q6.py (6 pass locally).
- Plan: core/Downloader (segmented, resumable, JVM-tested vs local HTTP server) -> DownloadNotificationModel -> Android DownloadService (progress + completed/failed notifications) -> UI.

## 2026-12-16T04:50:00Z  Session 3: backend CI red on two commits - root cause and fix
- backend-tests runs 49716816230 and 49718272041 failed 4 tests: `TypeError: open() got an unexpected keyword argument 'metadata_errors'` raised from faster_whisper/audio.py:46 (`av.open(..., metadata_errors="ignore")`).
- Cause: requirements left `av` unpinned, pip resolved PyAV 19.1.0, which no longer accepts that keyword. faster-whisper 1.2.1 still passes it.
- Verified in a clean venv: av 19.1.0 reproduces the failure; av 16.1.0 decodes audio fine with faster-whisper 1.2.1 (`decode_audio` returned 16000 samples for a 1 s tone).
- Fix: pin `av>=11,<17` in backend/requirements.txt. The notebook installs from this file, so Colab gets the same pin.

## 2026-12-16T05:05:00Z  Q6: segmented downloader engine written and tested locally (kotlinc 2.4.0 from GitHub releases)
- Sandbox trick: `https://github.com/JetBrains/kotlin/releases/download/v2.4.0/kotlin-compiler-2.4.0.zip` downloads fine, so pure-JDK Kotlin in :core can be compiled and run locally instead of waiting for CI. Android-dependent code still needs CI. Local harness uses a JUnit stub + reflective runner (not committed).
- Engine: app/core/.../dl/Downloader.kt (JDK only: HttpURLConnection, threads). Tests: app/core/src/test/.../dl/DownloaderTest.kt, 12 tests against a real local HTTP server with fault injection. 8/8 consecutive local runs green.
- BUG FOUND BY THE TEST (would have silently corrupted resumed files when no checksum is available): on pause/abort, workers dropped their unfinished segments (`finally { active.remove(seg) }`), so the state file was empty and the snapshot claimed 100%. Fix: unfinished segments go back on the queue before persisting.
- Test-design lessons: (1) loopback sockets buffer megabytes, so "bytes the server sent" overstates what a resumed client needed; the meaningful assertion is that no range request starts inside already-finished bytes and that the persisted missing-range total matches what was left at pause. (2) Equal-size segments finish together, so dynamic splitting needs one deliberately slow range to be exercised. (3) A server that ignores Range returns the full body for the 0-0 probe; the probe is aborted immediately.
- Known limitation: when a segment is split, the victim connection may already have buffered bytes beyond the new boundary; those are discarded (a few hundred KB at most on a real network, more on loopback).

## 2026-12-16T09:23:53Z  Session 4: state resync, Q6 tunnel benchmark, Q9 report
- BUILD_STATE.json was stale (Q6-Q8 shown pending although commits fa81ea6..4b56279 exist and CI is green). Resynced.
- Tunnel benchmark (workflow tunnel-bench, run 49722773836, GitHub runner to Cloudflare quick tunnel, 3 rounds): median MB/s by connections: 1=94.0, 2=82.3, 4=72.1, 8=87.1. Single connection was not slower; variance between rounds (72-137) is larger than the differences, so no benefit from multiple connections was demonstrated on this path. Caveat: CI-to-tunnel is not a phone on mobile data, where per-connection throttling may differ. Default stays 4 (configurable); revisit if Victor's phone shows otherwise.
- reports/NOTIFICATION_TESTS.md written from CI logs. Emulator downloader tests 10/10; session-service emulator tests, tap-to-open and UI Automator NOT RUN.
- Foreground service: specialUse on both services; onTimeout currently just stops. See report.

## 2026-12-16T11:00:00Z  Session 5: audit round
- android-instrumented was red on 52e6609, 60baa85, efb4245 (4 of 10 tests): FileNotFoundException on /external/downloads/<id>. Cause: finished files now move to MediaStore and the record holds a content URI; the test still used File(uri.path). Fixed in 8ef55d5 by reading via ContentResolver.
- Probe workflow dispatch returned 404 right after the push; it worked after ~15 s (workflow not indexed yet). First probe version hit speed.cloudflare.com, which returned errors (27 B/s), so those numbers were discarded; second version used cdn.kernel.org.
- GitHub terms (docs.github.com Additional Products and Features): for GitHub-hosted runners, activity unrelated to the production, testing, deployment or publication of the repo's software project is not allowed. Drives the decision to keep media work off Actions.
- Decision: keep Colab. Reason and numbers in docs/PLATFORM_EVALUATION.md.

## 2026-12-16T10:55:00Z  Correction
- Earlier statement that no new release existed was wrong: app-v1.0.21 (af66054) was published by CI. Remaining work is in docs/REMAINING.md.

## 2026-12-16 Fix round: false "libtorrent is not installed ... Run Setup first" REPRODUCED
- Where the string comes from: backend/msd/torrent.py `_require_libtorrent()` (the app only displays it). It tests a module global `lt` bound ONCE at import time.
- Order in Colab: the notebook installs a hardcoded package list that does NOT include libtorrent (and does not read backend/requirements.txt, so the earlier FINDINGS note that the `av` pin reaches Colab via that file was WRONG), then imports the backend in the kernel process (`msd.colab.run` -> Context -> domain.attach -> torrent.py, so `lt = None`), and only later does Setup pip-install it and verify in a CHILD process. The running process never re-imports.
- Evidence (fresh venv without libtorrent, real Setup, real pip, Python 3.12.3): `setup state: done caps libtorrent: 2.1.3.0` / `fresh import in SAME process works: 2.1.3.0` / `ERROR: libtorrent_missing libtorrent is not installed in this runtime. Run Setup first.`
- Ruled out: different interpreter (backend runs inside the kernel, Setup used sys.executable), wrong module name, wheel incompatibility, kernel restart.

## 2026-12-16 Fix round: root causes, GPU metadata investigation, fixes, and verified test results

### Root cause 1 — False "libtorrent is not installed in this runtime. Run Setup first."
- **Origin**: `backend/msd/torrent.py` `_require_libtorrent()` tested a module-level global `lt` bound once at import time (`try: import libtorrent as lt except ImportError: lt = None`).
- **Execution order in Colab**: The notebook cell installs a hardcoded package list (`fastapi`, `uvicorn`, `qrcode`, `requests`, `requests-toolbelt`, `python-multipart`, `faster-whisper`, `av>=11,<17`) that intentionally omits `libtorrent`, starts the backend inside the kernel Python process (`msd.colab.run` -> `Context` -> `domain.attach` -> `torrent.py`, binding `lt = None`), and only later does Setup pip-install `libtorrent` via `sys.executable -m pip` and verify in a child subprocess. The running backend process never refreshed `sys.path`/`importlib` caches or re-imported `libtorrent`.
- **Fix (`a80d8ce`, `03f8943`)**:
  - `backend/msd/deps.py`: added `DependencyManager` tracking per-package state (`not_run`, `installing`, `failed`, `installed`, `needs_verification`), persisted per `session_id` in `<content_dir>/.msd-deps.json` so restarts require re-verification. `load()` calls `site.addsitedir(user)` + `importlib.invalidate_caches()` before `importlib.import_module()`, and `ensure()` is idempotent (skips pip when already importable, installs via `[sys.executable, "-m", "pip", "install", ...]` when missing, verifies by importing in the *same* interpreter, records version, and captures pip errors without ever reporting success on failure).
  - `backend/msd/torrent.py`: replaced the import-time `lt` binding with dynamic `_load_lt()` via `deps.load("libtorrent")` on use; `_require_libtorrent()` distinguishes `dependency_installing` vs `libtorrent_missing` with the real diagnostic reason.
  - `backend/msd/setup.py` & `backend/msd/selftest.py`: ordered 7-step setup (`python` -> `gpu_check` -> `ffmpeg` -> `dependencies` -> `verify` -> `download_engine` -> `processing_engine`), `ready` is `True` only when `state == "done"` AND `dependencies["state"] == "installed"`, `/setup/start` does not short-circuit if `ready` is `False`, and `selftest.py` verifies packages via `deps.load()`.

### Root cause 2 — Colab GPU metadata, hardware detection, and NVENC CPU fallback
- **Original GPU problem**: `notebooks/MotionSalt_Downscaler_App.ipynb` had `"colab": {"provenance": [], "gpuType": "T4"}` in root metadata without `"accelerator": "GPU"`, and the notebook cell only ran `nvidia-smi -L` returning a boolean without GPU model/VRAM or verifying whether `h264_nvenc` could actually encode.
- **Metadata investigation (verified vs unverified)**:
  - *Verified*: Colab `.ipynb` root metadata uses `"accelerator": "GPU"` alongside `"colab": {"gpuType": "T4"}` as the notebook accelerator hint; Python code inside a notebook cell **cannot** force Colab to allocate a T4 GPU.
  - *Unverified (requires real Colab session)*: Whether Colab honors `"accelerator": "GPU"` + `"gpuType": "T4"` automatically when Victor opens the notebook from GitHub, because Colab free-tier GPU allocation depends on user account/region quota and capacity, and Colab may still attach a CPU runtime or a different GPU tier (e.g. L4/V100).
- **Hardware detection & CPU fallback (`backend/msd/hardware.py`, `setup.py`, `processor.py`, `routes_setup.py`)**:
  - `hardware.py` queries `nvidia-smi` for any allocated NVIDIA GPU (model, total/free VRAM MB, driver), reports `NO_GPU_HINT` when none is allocated (never claiming GPU on CPU), inspects FFmpeg encoders, runs a real `0.5s` `256x256` `h264_nvenc` test encode (`nvenc_test()`), and reports CTranslate2 CUDA device count + PyTorch CUDA status only if `torch` is already imported (avoiding unnecessary RAM overhead).
  - `processor.py` uses `h264_nvenc` when enabled and `nvenc_usable` is `True`, keeping decoding/filters/tonemapping/audio/subtitles on CPU, and automatically falls back to CPU `libx264` if `h264_nvenc` fails at runtime (recording `encoder_fallback_reason`).
  - `GET /api/v1/setup/diagnostics` exposes Python version/path, `libtorrent` version & import result, GPU model & free/total VRAM, CUDA & PyTorch status, FFmpeg version & listed GPU encoders, `nvenc_usable` + reason, dependency state, `ready`, and connection uptime.

### CI verification (2026-12-16)
- `backend-tests` (run `49785796503` on `03f8943`): **233 passed, 1 skipped** (`test_real_gpu_nvenc_encodes` skipped: `NOT RUN: needs an NVIDIA GPU`). Includes real fresh-venv pip install + restart + missing-dependency integration (`test_fresh_env.py`), unit tests for `deps.py` (`test_deps.py`), hardware output parsing & real CPU NVENC-failure-to-libx264 fallback (`test_hardware.py`), setup order & diagnostics (`test_setup.py`), and notebook neutrality (`test_notebook.py`).
- `android-build-release` (run `49785796499` on `03f8943`): **passed**, JVM `:core` tests (including `RuntimeStatusTest` against real backend JSON vectors in `backend/tests/vectors/runtime_state/`) passed, signed release `app-v1.0.24` published.
- `android-instrumented` (run `49785796577` on `03f8943`): **passed** (10/10 emulator tests).
- Real Colab T4 hardware encode & real phone verification: **NOT RUN** (sandbox and GitHub runners have no GPU or Colab).

## 2026-12-16T12:48:00Z  GitHub Actions backend & real-time progress broadcasting fixes
- Diagnosed CI failures on `82286f6`:
  - `android-build-release` (run `49797028253`): `:app:compileDebugUnitTestKotlin` failed in `GitHubSecurityAndStoreTest.kt` due to stale helper calls (`selectAll(list)`, `selectedEntries(list)`, `blocked.effective`, `blocked.canSubmit`, `Redaction.scrub`). Updated to match current `OutputSelectionState`, `BackendAvailability`, and `Redaction.redactSecrets` APIs.
  - `backend-tests` (run `49797028150`): `test_artifact_fallback_and_quota_enforcement` failed with `FileNotFoundError: .../out_ok/artifacts/clip.mp4`. Root cause: `github-runner/msd_gh_downloader.py` line 629 set `fname = path.name` (temp prefix `00_clip.mp4`) instead of `Path(rel_path).name` (`clip.mp4`), leaking `00_` into both artifact paths and progress events.
- Fixes applied:
  - `github-runner/msd_gh_downloader.py` (mirrored identically to `app/app/src/main/assets/github/msd_gh_downloader.py`): fixed `fname` resolution in `transfer_worker()`, added collision-safe naming in `artifact_dir`, enforced `Content-Length` byte-count integrity check, and added bounded transient HTTP retry with `status="retrying"` telemetry events.
  - `app/app/src/main/kotlin/com/motionsalt/downscaler/ui/DownloadsScreen.kt`: added indeterminate bars when overall or per-file totals are unknown / runner initializing, avoided showing misleading `0% overall`, added separate Download and Transfer progress bars per file, and expanded timeline preview to 20 events.
  - `backend/tests/test_github_backend.py`: asserted clean artifact/file names, structured event schema keys, and added `test_truncated_download_fails_integrity_check`.
  - `CHANGELOG.md`: documented GitHub settings, PAT permissions, repo setup, workflow/transfer architecture, individual/ZIP modes, security, live progress broadcasting, benchmark harness, and limitations.
- Follow-up on `0d1de68`: `backend-tests` (run `49800046209`) passed GREEN. `android-build-release` (run `49800046198`) compiled cleanly and passed `GitHubSecurityAndStoreTest`, failing only `SessionSurvivalTest.persistedJobsAndPairingSurviveAppRestart` (`expected:<1> but was:<null>`) due to Robolectric booting a second `MsdApp` instance while `SessionRepository.stateStore` stayed pinned to the first instance's `filesDir`. Fixed by saving through `SessionRepository.stateStore`.

## 2026-12-16T13:12:00Z  Fix: magnet crash on GitHub Actions backend & Colab-direct GitHub bridge
- User screenshot (`gh_282a9055ce`) showed `No connection adapters were found for 'magnet:?...'`, `Done 0 · Active 0 · Pending 0` (missing Failed count), and misleading `Colab Processing: FAILED · Failed`.
- Root cause: `NewJobScreen.kt` disabled Magnet/`.torrent` tabs when GitHub Actions was selected and sent pasted `magnet:?` links from Links/Drive straight to `msd_gh_downloader.py` (`requests.Session().get()`). Also Android called GitHub API directly instead of Colab communicating directly with GitHub Actions.
- Fixed by adding `backend/msd/github_bridge.py` + `routes_github.py` (in-memory PAT only, direct Colab dispatch/ETag poll/artifact SAS pull without PAT leak/cleanup/cancel, HTTP 400 magnet guard), syncing config from Android when paired, preferring Colab dispatch in `GitHubDownloadManager.kt`, auto-routing pasted magnets in `NewJobScreen.kt`, re-enabling Magnet/`.torrent` tabs, and guarding `msd_gh_downloader.py` + fixing `DownloadsScreen.kt` failed-state UI.

## Actions pipeline (2026-12-16)
- Work runs in this public repo; job files (jobs/<id>.json) and release assets live in the private motionsalt-download-runner, so no unlicensed media is public.
- A PAT was supplied in the uploaded build prompt; used for MotionSalt-Downscaler only, per its stated scope.
- Needed: add secret MSD_STORE_TOKEN (fine-grained PAT, Contents read/write on motionsalt-download-runner only).
- Not done: Android app migration (PAT setup, dispatch, timeline, downloads), Colab removal, resume/checkpointing, byte-level progress, docs.
- 2026-12-16 correction: a token was in the uploaded prompt file; pushing now. MSD_STORE_TOKEN secret and live msd-process run still unverified.

## 2026-12-16 — GitHub Actions migration, backend and deployment
- The processing workflow accepts only an opaque `job_id`; sources live in `jobs/<id>.json` in the private repository. Verify privacy before fetching the job. Use generated asset names, omit source/tool output from public logs, and keep the storage token out of FFmpeg/aria2 subprocess environments. The runner sends only sanitized stage/error codes to the private release.
- Production dispatch now fails closed without `MSD_STORE_TOKEN` and an explicitly enabled dedicated `msd-media` runner. API checks found the storage repository private, the secret absent, and no registered repository runner. Do not install the uploaded PAT as the secret: it was exposed in the handoff and has access beyond the storage repository. Revoke it and use a new fine-grained credential limited to storage Contents read/write.
- Use GitHub-hosted runners for software tests with synthetic fixtures. Production personal-media work uses only a dedicated isolated runner, restricted to the trusted processing workflow and default branch; do not register a general-purpose self-hosted runner for a public repository. Enable `MSD_PROCESS_RUNNER_READY=true` only after provisioning. See https://docs.github.com/en/site-policy/github-terms/github-terms-for-additional-products-and-features.
- Colab remains in place while Android integration and workflow parity are incomplete; no new signed APK is published for this incomplete cutover.
- Production run 49825571080 confirmed the preflight declined both missing configurations and skipped the processing job. This was an expected deployment failure, not a successful processor run on GitHub Actions.
- Two sandbox smoke runs used a real synthetic FFmpeg fixture and the actual private storage repository. They read a staged test job, encoded 144p, wrote private status and uploaded both the MKV and ZIP, retrieved assets with authentication, compared ZIP/member bytes and probed the output resolution. Test jobs/releases were then removed; no user media was used.
- Seven local processor tests cover progress, mixed success/failure, a real MP4 with video/audio/text subtitle, ZIP integrity, height and manifest checks. The full pre-expansion backend suite also exited zero (one skip). Android protocol implementation is on `migration/actions-android-client` (`0dfb746`); it does not yet wire up the UI or replace Colab. Test-only Android CI: run 49825860436.
- Changed: `actions/pipeline.py`, `.github/workflows/msd-process.yml`, `backend/tests/test_actions_pipeline.py`, migration docs/state; Android branch adds `GitHubClient.kt` protocol methods and `GitHubProcessingClientTest.kt`. Removed Colab components: none, by design until verified parity. No signed migration APK was published.
- Real Faster-Whisper inference against an English speech fixture passed through `actions/pipeline.py` for both external SRT and MKV embedding (9/9 targeted tests total). Backend Actions run 49825573744 passed on the hardening commit; Android Actions run 49825860436 passed JVM and app unit tests on the development branch, with APK publishing skipped. Neither run is a production `msd-process` media run.
