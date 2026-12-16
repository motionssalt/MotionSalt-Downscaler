# Remaining Manual Checks & Known Limits (2026-12-16)

Latest signed release: **`app-v1.0.39`** (commit `7ed9d46`, [release page](https://github.com/motionssalt/MotionSalt-Downscaler/releases/tag/app-v1.0.39)).
The GitHub Actions migration and Colab removal are complete and verified in CI (see `docs/FINDINGS.md` and `BUILD_STATE.json`). Only checks requiring a physical Android phone, real user media, or optional security hardening remain.

## Optional first-use checks on a physical phone (cannot run in CI)

1. Install `MotionSalt-Downscaler-1.0.39-universal.apk` (or `arm64-v8a`) over any existing install and confirm the upgrade succeeds cleanly.
2. Paste your PAT on the Connect screen, tap **Connect**, and confirm `motionssalt`, `motionsalt-download-runner (private)`, `msd-process.yml (active)`, and `MSD_STORE_TOKEN (Configured)` all appear green.
3. Submit a small test job (HTTP link, Google Drive link, or `.torrent` file) and confirm:
   - Live per-file progress updates in `JobDetailScreen`.
   - Downloading a finished asset saves cleanly into `Movies/MotionSalt Downscaler`, `Download/MotionSalt Downscaler`, or a chosen SAF folder, and plays in your video player.
   - Completion notification triggers when a job finishes.
   - Airplane-mode disconnect shows the offline state and reconnects smoothly once online.

## Recommended security follow-up (optional, does not block use)

- **Rotate the PAT shared in the migration chat** at your convenience, then update it in the app (**Settings → Replace PAT**) and in `motionssalt/MotionSalt-Downscaler` → `MSD_STORE_TOKEN`.
- Optionally scope `MSD_STORE_TOKEN` to a dedicated fine-grained PAT (`Contents: Read and write` on `motionsalt-download-runner`, plus `Actions: Read and write` on `MotionSalt-Downscaler` only if you want automatic 5h20m continuation dispatches).

## Known limitations

- **No NVIDIA GPU in hosted runners:** Standard `ubuntu-24.04` runners encode on CPU (`libx265`) and run Faster-Whisper on CPU (`int8`). `hevc_nvenc` detection and runtime fallback are implemented and unit-tested, but a live GPU encode was not executed because no GPU runner is attached. Set `MSD_RUNNER_LABEL` to an isolated GPU runner if desired.
- **2 GiB per-asset GitHub Release limit:** Individual output files and `outputs.zip` must each be strictly under 2 GiB.
- **6-hour job limit:** Workflow runs cap at 355 minutes; the pipeline checkpoints and auto-continues at 5h20m (up to 20 continuations) or stops at `paused_timeout` for manual Resume. Real wall-clock 5h20m rollover was not waited out live (verified via unit test with mocked clock/deadline).
- **Torrent / magnet peer connectivity:** `.torrent` parsing and live `inspect` action were verified end-to-end on GitHub Actions; live P2P swarm downloads and Google Drive large-file confirmation downloads depend on remote peers/Google responses and were verified via unit tests rather than third-party media.
- **GitHub Actions Terms of Service:** Hosted runners are subject to GitHub's acceptable-use rules; heavy ongoing personal-media workloads should use an isolated self-hosted runner via `MSD_RUNNER_LABEL`.
- **Legacy migration branches:** `migration/actions-android-client` (main repo) and `migration/private-release-smoke` (storage repo) are superseded by `main` and kept intact only for reference; they may be deleted at any time.
