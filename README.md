# MotionSalt Downscaler

MotionSalt Downscaler is an Android video downscaling and compression app powered entirely by **GitHub Actions** and a **private** GitHub Release storage repository. Google Colab has been completely removed.

- **Processor repository (public):** `motionssalt/MotionSalt-Downscaler`
- **Storage repository (private):** `motionssalt/motionsalt-download-runner`
- **Latest signed release:** Check [Releases](https://github.com/motionssalt/MotionSalt-Downscaler/releases/latest) (universal, `arm64-v8a`, `armeabi-v7a`, `x86_64`)

## Quick start

1. Install the signed APK for your device from the [latest release](https://github.com/motionssalt/MotionSalt-Downscaler/releases/latest) (signed with the existing release key, so it installs cleanly over earlier builds).
2. Open the app and paste your GitHub Personal Access Token (PAT) on the first-launch Connect screen.
3. Tap **Connect**. The app verifies your account, confirms the private storage repository (`motionsalt-download-runner`), checks that `msd-process.yml` is active, and checks `MSD_STORE_TOKEN` on `motionssalt/MotionSalt-Downscaler`.
4. Create a job in **New Job** using direct HTTP(S) links, Google Drive links, `.torrent` files, or `magnet:?` URIs, choose your compression, storage mode, and subtitle options, and download outputs as they finish.

## Key features

- **Privacy-preserving split:** The public workflow receives only opaque inputs (`job_id`, optional `generation`, `handover_id`). Source URLs, `.torrent` files, titles, live progress, checkpoints, and outputs live strictly in the private storage repository (`jobs/<job_id>.json`, `state/<job_id>.json`, and `job-<job_id>` releases). Zero filenames, URLs, or tokens appear in public workflow logs.
- **Release-based incremental storage:** One private GitHub Release per job (`job-<uuid>`). Processes strictly one source file at a time: download → probe → encode → `ffmpeg -xerror` verify → upload under temporary `.uploading` name → verify `state == "uploaded"`, size, and SHA-256 → rename to final name → delete local files immediately. Never overwrites existing final assets. Maintains a per-job asset ledger in `state/<job_id>.json`.
- **Large-file splitting & automatic reassembly:** Outputs strictly above the 2 GiB asset limit (with 64 MiB safety margin; part size `1.9375 GiB`) are streamed one part at a time into `name.ext.part001`, `.part002`, ... plus `name.ext.manifest.json` (with per-part and whole SHA-256 plus `cat` reconstruction instructions). The Android app downloads all parts with auth, verifies every part hash, resumes partially downloaded sets, reassembles automatically in order, verifies the final SHA-256, and cleans up parts.
- **Pre-start size warning & alternatives:** Warns before starting when estimated workload exceeds 50 GB. Offers **Download-only mode** (direct HTTP(S) downloads on Android with **zero GitHub Release storage**) and **Compact** mode (`libx265` CRF 28).
- **Compression & AI subtitles:** HEVC (`libx265` on CPU; automatic `hevc_nvenc` when a real GPU probe succeeds, with CPU fallback) — `visually_lossless` (CRF 20), `balanced` (CRF 25), `compact` (CRF 28), and `lossless` (`lossless=1`). Optional Faster-Whisper `.srt` or embedded MKV subtitles (`all` / `missing_only`).
- **Automatic 5h handover & recovery:** Targets 5 hours (`MSD_SOFT_LIMIT_SECONDS=18000`) inside GitHub's 6-hour limit (`timeout-minutes: 355`). Uses generation-scoped concurrency groups (`msd-<job_id>-g<generation>`), CAS state files (`state/<job_id>.json` + `.prev.json` backup), 5-minute leases with 60s heartbeats, loop guards (max 20 generations, no-progress stop, exponential backoff), automatic `workflow_dispatch` handover with takeover confirmation before the old run exits, release-ledger rebuild fallback if both checkpoints are corrupt, and a scheduled 15-minute sweeper (`msd-sweeper.yml`).
- **Guarded automatic release cleanup:** Deleting a job in the app checks the stored release ID and strict `^job-<uuid>$` tag ownership before deleting the release, assets, tag, `jobs/<id>.json`, staged `.torrent` files, and `state/<id>*.json`, then re-queries GitHub to confirm removal.
- **Live handover timeline & security:** Shows handover generation, active run ID, lease owner, and last heartbeat in the app and reconnects across handovers. PAT is stored in Android Keystore AES-256-GCM (excluded from backups) and stripped on 302 asset redirects.

## GitHub storage & runner limits

See [docs/limits.md](docs/limits.md) for verified official GitHub documentation links and the chosen alternative strategy. In brief: `< 2 GiB` per release asset, `1,000` assets per release, no documented cumulative release storage cap (but ToS/Acceptable Use rules prohibit abusing GitHub as general-purpose binary/media hosting), **14 GB SSD** documented runner disk (4 vCPU / 16 GB RAM on public repos; 2 vCPU / 8 GB RAM on private repos), and **6-hour** job limit.

## Documentation

- [Setup, PAT permissions, workflows, compression & troubleshooting](docs/ACTIONS_SETUP.md)
- [Architecture & removed Colab components](docs/ARCHITECTURE.md)
- [Verified GitHub limits & alternative decision](docs/limits.md)
- [Changelog](CHANGELOG.md)
- [Remaining manual checks & limits](docs/REMAINING.md)
- [Build state](BUILD_STATE.json) and [findings / real Actions verification results](docs/FINDINGS.md)
