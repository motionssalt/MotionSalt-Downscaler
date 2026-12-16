# Remaining Manual Checks & Known Limits (2026-12-16)

Round 2 (release-based storage, large-file splitting, guarded deletion, 5h automatic handover, sweeper, failure recovery, and 55.36 GB real Actions simulation) is complete and verified. See `docs/FINDINGS.md` and `docs/limits.md`.

## Optional checks on a physical Android phone (cannot run in CI)

1. Install the latest signed APK (`universal` or `arm64-v8a`) over any earlier build and confirm clean upgrade.
2. Paste your PAT on Connect and verify `motionssalt`, `motionsalt-download-runner (private)`, `msd-process.yml (active)`, and `MSD_STORE_TOKEN (Configured)`.
3. Test on device:
   - Live handover timeline metadata (generation, run ID, lease owner, last heartbeat).
   - Split package download, resume after interruption, and automatic reassembly.
   - Guarded job deletion with confirmed removal message.
   - 50 GB pre-start warning, Compact preset, and Download-only mode.
   - Saving to `Movies/MotionSalt Downscaler`, `Download/MotionSalt Downscaler`, or a custom SAF folder + completion notification.

## Recommended security follow-up

- **Rotate the PAT pasted in chat** when convenient, then update **Settings → Replace PAT** in the app and `MSD_STORE_TOKEN` on `motionssalt/MotionSalt-Downscaler`.

## Known limitations

- **No NVIDIA GPU in hosted runners:** Standard `ubuntu-24.04` runners use CPU `libx265` and CPU `int8` Faster-Whisper. Live `hevc_nvenc` was not executed in CI (set `MSD_RUNNER_LABEL` to an isolated GPU runner if desired).
- **2 GiB per-asset GitHub Release limit:** Outputs above `2 GiB - 64 MiB` are automatically split into `1.9375 GiB` parts + `.manifest.json`; `outputs.zip` is skipped when a job contains split outputs.
- **Aggregate storage & GitHub ToS:** Splitting removes the per-asset limit but not aggregate storage/bandwidth responsibilities under GitHub Acceptable Use Policies. Use the 50 GB warning, **Compact** mode, or **Download-only mode** for very large workloads.
- **Real 5-hour wall-clock rollover:** Verified live using a shortened `soft_limit_seconds` threshold (multi-generation handover `gen 0 → gen 1 → gen 2`, including overlap before old run exits and killing gen 0 mid-handover); full 5-hour wall-clock wait was not executed.
- **Live P2P swarm & Google Drive large-file downloads:** Covered by unit tests and synthetic `.torrent` inspect; live third-party swarm speed and Drive confirmation HTML depend on external hosts.
- **Post-cancel 5-minute lease cooldown:** Hard-cancelling a run kills it before `release_lease`; retrying within 5 minutes exits cleanly (`another run holds a live lease`) until the lease expires.
- **Split simulation limit:** The live split test used `split_limit_bytes = 120 MiB` on a 400 MiB file (creating 5 parts + manifest) rather than uploading a > 2 GiB real video to keep test runtime and GitHub storage modest.
- **Large-workload simulation encoding:** The 55.36 GB (`51.55 GiB`) 32-file real Actions simulation encoded synthetic raw 720p25 Matroska with real `libx265` (`compact`, `ultrafast`, 480p), producing 77.14 MiB total uploaded assets.
- **Legacy migration branches:** `migration/actions-android-client` and `migration/private-release-smoke` remain untouched for historical reference; `main` supersedes them.
