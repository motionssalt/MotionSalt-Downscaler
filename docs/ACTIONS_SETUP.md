# GitHub Actions Setup, Configuration, Limits & Troubleshooting

MotionSalt Downscaler uses **GitHub Actions** as its sole backend. This guide covers PAT permissions, repository secrets, workflows, runner options, compression modes, limits, and troubleshooting.

Use only media you are authorized to process.

## Repositories

| Role | Repository | Visibility | Contents |
| --- | --- | --- | --- |
| Processor | `motionssalt/MotionSalt-Downscaler` | Public | Android app source, `actions/pipeline.py`, `.github/workflows/msd-process.yml` |
| Storage | `motionssalt/motionsalt-download-runner` | **Private (required)** | `jobs/<job_id>.json`, optional `jobs/<job_id>/t<i>.torrent`, `job-<job_id>` releases (timeline JSON + output assets) |

The app and workflow both **refuse to run** if the storage repository is not private.

## Credentials & PAT permissions

### 1. Android app PAT (entered once on first launch)
When you open the app, paste a GitHub fine-grained Personal Access Token on the Connect screen (or update it later under **Settings → Replace PAT** / **Disconnect**).

Required fine-grained PAT permissions:
- **On `motionssalt/MotionSalt-Downscaler` (processor):**
  - `Actions`: **Read and write** (dispatch, monitor, cancel, and resume `msd-process.yml` runs)
  - `Metadata`: **Read-only** (automatically included)
  - `Secrets`: **Read-only** *(optional — allows the app to display `MSD_STORE_TOKEN: Configured` instead of `Unknown`)*
- **On `motionssalt/motionsalt-download-runner` (private storage):**
  - `Contents`: **Read and write** (write `jobs/<job_id>.json` and `.torrent` files; read/download/delete `job-<job_id>` releases)
  - `Administration`: **Read and write** *(optional — only needed if the private storage repository does not exist yet and you want the app to create it automatically)*

*(Note: In GitHub fine-grained PATs, each selected repository permission applies to all selected repositories. The app never requires `Workflows: write` and never modifies workflow files.)*

The PAT is stored encrypted via **Android Keystore AES-256-GCM** (`msd_secure_creds`, excluded from backup/device-transfer rules), masked in local logs/errors, and never forwarded on 302 redirect URLs when downloading release assets.

### 2. Repository secret `MSD_STORE_TOKEN`
`MSD_STORE_TOKEN` is stored on `motionssalt/MotionSalt-Downscaler` so `msd-process.yml` can read private manifests and upload outputs to `motionsalt/motionsalt-download-runner`.

- **Current status:** **Already configured** on `motionssalt/MotionSalt-Downscaler` using the PAT provided during migration, so no manual configuration is required to start using the app.
- **Recommended security follow-up:**
  1. Rotate the PAT that was pasted into the migration chat once you finish setting up the app, then replace it in **Settings → Replace PAT** and in `MSD_STORE_TOKEN`.
  2. For tighter least privilege on `MSD_STORE_TOKEN`, create a dedicated fine-grained PAT scoped to:
     - `motionssalt/motionsalt-download-runner` with `Contents: Read and write` (required), and
     - `motionssalt/MotionSalt-Downscaler` with `Actions: Read and write` **only if** you want automatic continuation dispatches when a single job exceeds 5h20m. (If scoped strictly to the storage repo, long jobs checkpoint cleanly with stage `paused_timeout`, and you simply tap **Resume** in the app.)

### 3. Android release signing secrets
Existing secrets on `motionssalt/MotionSalt-Downscaler` used by `android-build-release.yml`:
- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

## Workflows

| Workflow | Trigger | Purpose |
| --- | --- | --- |
| `.github/workflows/msd-process.yml` | `workflow_dispatch` (`job_id` only) | Preflight checks, installs `ffmpeg`/`aria2c`/`urllib3` (and `faster-whisper` only when subtitles are requested), runs `actions/pipeline.py`, cleans `${RUNNER_TEMP}/msd-*`. Timeout: 355 min. Concurrency group: `msd-<job_id>` (`cancel-in-progress: false`). |
| `.github/workflows/backend-tests.yml` | Push/PR touching `backend/`, `actions/`, or workflow files | Installs `ffmpeg`/`aria2` + `backend/requirements-dev.txt`, runs `pytest` (`test_actions_pipeline.py` and `test_media_and_subtitles.py`). |
| `.github/workflows/android-build-release.yml` | Push touching `app/`, `signing/`, or workflow; manual dispatch (`skip_apk` option) | Runs `:core:test` and `:app:testDebugUnitTest`, then builds, verifies (`apksigner` SHA-256 against `signing/EXPECTED_CERT_SHA256` + `aapt` badging), and publishes signed immutable release `app-v1.0.<run_number>` (4 APKs). |

## Runner setup (default vs self-hosted)

- **Default:** `ubuntu-24.04` (GitHub-hosted, CPU-only). Works out of the box with zero extra setup. If free disk space is below 25 GB, the workflow automatically frees preinstalled SDKs (`/usr/share/dotnet`, `/opt/ghc`, `/usr/local/lib/android`, `/usr/share/swift`).
- **Optional self-hosted / GPU runner:** Set repository variable `MSD_RUNNER_LABEL` on `motionssalt/MotionSalt-Downscaler` to your runner's label (for example `msd-media`). Use an **ephemeral, isolated** Linux runner restricted to the default branch and trusted workflow—never attach a general-purpose persistent machine to a public repository. If an NVIDIA GPU with working NVENC is present (`nvidia-smi` + `hevc_nvenc` probe pass), the pipeline automatically uses `hevc_nvenc` and falls back to `libx265` on runtime failure.

## Compression modes & output options

| Mode | Codec (CPU) | Quality | Default preset | Notes |
| --- | --- | --- | --- | --- |
| `visually_lossless` *(default)* | `libx265` | CRF 20 | `medium` | Best balance of visual fidelity and file size; not bit-exact. |
| `balanced` | `libx265` | CRF 25 | `medium` | Smaller files with moderate quality reduction. |
| `lossless` | `libx265` | `lossless=1` | `medium` | Mathematically lossless pixel encoding; **may produce files larger than the source**. Resizing still changes pixels before encoding. |

Additional options:
- **Target height:** Optional even value `144`–`2160` (e.g. `480`, `720`, `1080`). Source videos are never upscaled.
- **Presets:** `ultrafast`, `fast`, `medium` (default), `slow`.
- **Container:** `mkv` (default) or `mp4`.
- **Audio:** `copy` (default), `aac`, or `opus`.
- **Existing subtitles:** `all` (default; MP4 `mov_text`/`tx3g` is converted to `srt` for MKV) or `none`. Data streams are always dropped (`-map -0:d? -dn`).
- **AI subtitles (Faster-Whisper):** `srt` (external sidecar) or `embed` (muxed into MKV; automatically normalized to `srt` when container is `mp4`). Models: `tiny`, `base`, `small`, `medium`, `large-v3`. `subtitles_when`: `all` or `missing_only`.
- **Packaging:** Individual assets uploaded as each file finishes, plus optional `outputs.zip` (`ZIP_STORED`).

## Limits & important notes

- **2 GiB per-asset limit:** Every GitHub Release asset must be **strictly under 2 GiB** (`2,147,483,648` bytes). This applies to individual encoded videos **and** to `outputs.zip`. If a file exceeds 2 GiB, it fails with `output_too_large`; lower the target height, use `balanced` mode, or disable ZIP packaging for multi-file jobs.
- **6-hour job timeout:** GitHub-hosted runs have a 360-minute hard cap (`timeout-minutes: 355`). The pipeline checks a soft limit at **5h20m** (`MSD_SOFT_LIMIT_SECONDS=19200`), checkpoints verified uploaded files, and dispatches a continuation run (up to 20 continuations per job). If continuation dispatch is unavailable, it records `paused_timeout` so you can resume manually from the app.
- **CPU encoding speed:** Standard GitHub-hosted runners have no GPU. `libx265` on CPU (and Faster-Whisper CPU `int8` inference) is noticeably slower than a dedicated GPU. Use `fast` or `ultrafast` presets for large/long videos on hosted runners.
- **Disk space:** Scratch space on hosted runners is finite (tens of GB after cleanup). Very large multi-file torrents/batches should be split into smaller jobs.
- **Torrent / magnet peer connectivity:** `.torrent` parsing and metadata inspection run via `aria2c`. Public tracker/DHT reachability depends on the runner network and swarm health; very small or private-tracker swarms may time out during inspection or download.
- **Git history of manifests:** Deleting a `jobs/<job_id>.json` file in Git does not erase it from Git commit history. Avoid putting long-lived passwords or private tokens inside source URLs.
- **GitHub Actions Terms of Service:** Review [GitHub Additional Product Terms](https://docs.github.com/en/site-policy/github-terms/github-terms-for-additional-products-and-features) regarding acceptable workloads on GitHub-hosted runners; for heavy recurring personal-media processing, prefer an isolated self-hosted runner via `MSD_RUNNER_LABEL`.

## Troubleshooting

- **`Unexpected inputs provided: ["torrent_selection"]`:** Caused by an old APK or the legacy `msd-remote-download.yml` workflow in the storage repo. That legacy workflow has been deleted from `motionsalt-download-runner` (commit `2c3ef91`). Install `app-v1.0.39` or newer.
- **`MSD_STORE_TOKEN is not configured`:** The secret is missing on `motionssalt/MotionSalt-Downscaler`. Add it under **Settings → Secrets and variables → Actions → Repository secrets**.
- **`Storage repository ... must be private`:** Change `motionsalt-download-runner` visibility back to **Private**; the app and workflow intentionally refuse public storage repositories.
- **Job ended with `Paused (time limit)` (`paused_timeout`):** The run reached the 5h20m soft limit and could not auto-dispatch a continuation (for example if `MSD_STORE_TOKEN` lacks `Actions: write` on the processor repo). Tap **Resume** on the job screen; already-uploaded files are skipped automatically.
- **Magnet inspection failed (`inspect_failed`):** Metadata could not be fetched from peers within the timeout. Retry with a better-seeded magnet or pick a `.torrent` file directly.
- **App shows offline banner:** Polling backs off automatically from 5 s up to 30 s when GitHub is unreachable and resumes automatically when the connection returns.
