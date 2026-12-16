# GitHub Actions Setup, Permissions, Workflows & Troubleshooting

MotionSalt Downscaler runs completely without Google Colab. Processing executes in `motionssalt/MotionSalt-Downscaler` (public, 4 vCPU / 16 GB RAM) while manifests, checkpoints, and outputs stay strictly inside `motionssalt/motionsalt-download-runner` (private).

## 1. Personal Access Token (PAT) permissions

Create a fine-grained PAT on GitHub with:
- **`motionssalt/motionsalt-download-runner` (private):** `Contents: Read and write` (for `jobs/`, `state/`, releases, assets, tags, cleanup).
- **`motionssalt/MotionSalt-Downscaler` (public):** `Actions: Read and write` (to dispatch `msd-process.yml`, poll runs, cancel runs, and allow automatic handover dispatches).

*(Note: `Workflows: write` is never required; the app never modifies workflow files.)*

The PAT is stored encrypted via **Android Keystore AES-256-GCM** (`msd_secure_creds`, excluded from Android backups/device transfer), redacted in local logs/errors, and stripped on 302 redirect URLs when downloading release assets.

## 2. Repository secret `MSD_STORE_TOKEN`

Stored on `motionssalt/MotionSalt-Downscaler` so `msd-process.yml` and `msd-sweeper.yml` can read manifests, maintain checkpoints, upload outputs to `motionsalt/motionsalt-download-runner`, and dispatch continuation runs.

- **Security recommendation:** Rotate any PAT previously pasted into chat, then replace it in **Settings → Replace PAT** and in `MSD_STORE_TOKEN`. For tighter least privilege, scope `MSD_STORE_TOKEN` to `Contents: Read and write` on `motionsalt-download-runner` plus `Actions: Read and write` on `MotionSalt-Downscaler` (required for automatic 5h handover and the 15-minute sweeper).

## 3. Android release signing secrets

Existing secrets on `motionssalt/MotionSalt-Downscaler` used by `android-build-release.yml`:
- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

## 4. Workflows

| Workflow | Trigger | Purpose |
| --- | --- | --- |
| `.github/workflows/msd-process.yml` | `workflow_dispatch` (`job_id`, optional `generation`, `handover_id`) | Preflight checks, installs `ffmpeg`/`aria2c`/`urllib3` (plus `faster-whisper` only when subtitles are requested), frees scratch space if `< 25 GB`, runs `actions/pipeline.py`, logs `df -h /`, cleans `${RUNNER_TEMP}/msd-*`. Timeout: `355 min`. Concurrency group: `msd-${{ inputs.job_id }}-g${{ inputs.generation || '0' }}` (`cancel-in-progress: false`). |
| `.github/workflows/msd-sweeper.yml` | `schedule` (`*/15 * * * *`) + `workflow_dispatch` | Scans `state/*.json` for non-terminal jobs with expired leases, marks cancelled jobs `cancelled`, and re-dispatches stalled jobs (with 10-minute cooldown). |
| `.github/workflows/backend-tests.yml` | Push/PR touching `backend/`, `actions/`, or workflows | Installs `ffmpeg`/`aria2` + `backend/requirements-dev.txt`, runs `pytest` (`test_storage.py`, `test_release_flow.py`, `test_actions_pipeline.py`, `test_media_and_subtitles.py`). |
| `.github/workflows/android-build-release.yml` | Push touching `app/`, `signing/`, or workflow; manual dispatch (`skip_apk` option) | Runs `:core:test` and `:app:testDebugUnitTest`, then builds, verifies (`apksigner` SHA-256 vs `signing/EXPECTED_CERT_SHA256` + `aapt` badging), and publishes signed immutable release `app-v1.0.<run_number>` (4 ABIs). |

## 5. Runner setup (default vs self-hosted)

- **Default:** `ubuntu-24.04` (GitHub-hosted, CPU-only, 4 vCPU / 16 GB RAM on public repos). Works out of the box with zero extra setup.
- **Optional self-hosted / GPU runner:** Set repository variable `MSD_RUNNER_LABEL` on `motionssalt/MotionSalt-Downscaler` to your runner label. Use an **ephemeral, isolated** Linux runner restricted to the default branch. When `nvidia-smi` and a real `hevc_nvenc` probe pass, encoding automatically uses `hevc_nvenc` with CPU `libx265` fallback.
- **Configurable handover threshold:** Set repository variable `MSD_SOFT_LIMIT_SECONDS` (default `18000` = **5 hours**) or pass per-job `soft_limit_seconds` in private test jobs.

## 6. Compression modes & storage options

| Mode | Codec (CPU) | Quality | Default preset | Notes |
| --- | --- | --- | --- | --- |
| `visually_lossless` *(default)* | `libx265` | CRF 20 | `medium` | High visual fidelity; not bit-exact. |
| `balanced` | `libx265` | CRF 25 | `medium` | Smaller files with moderate quality reduction. |
| `compact` | `libx265` | CRF 28 | `medium` | Smallest output preset to save release storage & bandwidth. |
| `lossless` | `libx265` | `lossless=1` | `medium` | Mathematically lossless pixel encoding; **may be larger than the source**. |

Additional options:
- **Storage mode:** `release` (default; private GitHub Release per job) or `download_only` (direct HTTP(S) downloads on Android with **zero GitHub Release storage**).
- **Target height:** Even `144`–`2160` (never upscales). **Presets:** `ultrafast`, `fast`, `medium`, `slow`. **Container:** `mkv` or `mp4`. **Audio:** `copy`, `aac`, `opus`. **Subtitles:** `all` or `none`, plus optional Faster-Whisper `srt` or `embed` (MKV only; MP4 normalizes to external `.srt`).
- **Large-file splitting:** Automatic only when an output exceeds `2 GiB - 64 MiB` (`1.9375 GiB` parts + `.manifest.json`). Individual ZIP packaging (`outputs.zip`) is skipped automatically when any file in a job is split.

## 7. Limits & Terms of Service

See [docs/limits.md](docs/limits.md) for the full verified limits table and source links:
- `< 2 GiB` per release asset (automatically split above `1.9375 GiB`).
- `1,000` assets per release.
- Documented **14 GB SSD** runner disk (guarded by `disk_guard` before each file; incremental upload+verify+delete prevents accumulation).
- **6-hour** job limit (handled by 5-hour automatic handover + 15-minute sweeper).
- **GitHub Acceptable Use / ToS:** No hard cumulative release cap is documented, but splitting files does not remove aggregate storage/bandwidth responsibilities. The app warns before starting jobs estimated at `>= 50 GB` and offers **Download-only mode** and **Compact** mode.

## 8. Troubleshooting

- **Job shows `another run holds a live lease; exiting` right after cancelling:** Cancelling stops the runner before it can release its 5-minute lease. Wait ~5 minutes for lease expiry, then tap **Resume** (the sweeper will mark explicitly cancelled runs `cancelled` rather than restarting them).
- **Job shows `Needs attention` (`handover_failed` / `max generation reached` / `previous generation made no progress`):** Check `MSD_STORE_TOKEN` has `Actions: write` on `MotionSalt-Downscaler` and `Contents: write` on `motionsalt-download-runner`, inspect the private release status, and tap **Resume** once fixed. Checkpoints are never advanced past on failure.
- **Corrupt checkpoint:** Automatic fallback reads `state/<job_id>.prev.json`; if both checkpoints are corrupt/missing, the pipeline rebuilds the ledger from uploaded release assets (`rebuilt: true`).
- **Missing or deleted release asset:** Re-dispatching the job cross-checks `state/<job_id>.json` ledger entries against live release assets, resets only the missing task to `pending`, and preserves all intact assets without overwriting them.
- **Delete refused (`guard_refused`):** Guarded deletion only deletes releases whose ID matches the app's stored `release_id` AND whose tag strictly matches `^job-<uuid>$`. Releases created outside the app or with non-matching tags are never deleted.
- **Split download fails with missing part:** Check the job release still has all `.partNNN` assets listed in `.manifest.json`; partially downloaded verified parts remain cached so retrying resumes only missing parts.
- **`MSD_STORE_TOKEN is not configured`:** Add it under `motionssalt/MotionSalt-Downscaler` → **Settings → Secrets and variables → Actions → Repository secrets**.
- **Storage repository must be private:** Restore `motionsalt-download-runner` visibility to **Private**; both app and workflow refuse public storage repos.
