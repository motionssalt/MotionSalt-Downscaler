# GitHub Actions processor: deployment and verification

This is the backend deployment guide, not an Android cutover announcement. The released app still uses Colab. Use media you are authorized to process, and use synthetic media for hosted CI.
The debug preview on `migration/actions-android-client` checks the existing repositories and active workflow, rather than writing workflows or provisioning deployment through the app PAT. `MSD_STORE_TOKEN` is an operator credential, not something the app should prompt for. Synthetic CI passed private release download and cleanup using a repository-scoped Actions token; that does not validate the production cross-repository credential or self-hosted runner.

## Repositories and credentials

- The public application repository holds the processor and the `msd-process` workflow. The only dispatch input is an opaque `job_id` (`A–Z`, `a–z`, `0–9`, `_`, `-`, 1–64 characters). Use the default branch; the run name is `msd-<job_id>`.
- `motionssalt/motionsalt-download-runner` must stay private. It holds immutable `jobs/<job_id>.json` manifests and `job-<job_id>` releases. Their JSON release notes hold a bounded recent timeline. Output assets and ZIPs are attached to that private release as they become available. Never submit sensitive URLs or filenames as workflow inputs, use source URLs as job IDs, or commit binaries to either repo. Deleting a manifest does not erase it from Git history; avoid long-lived credentials in source URLs.
- A runner credential belongs in the public deployment repository’s `MSD_STORE_TOKEN` Actions secret; choose a **new** fine-grained PAT scoped only to the private storage repository with **Contents: read/write**. Never use a broad development token for this secret. For a client, use Actions read/write on the processing repository (run/monitor/cancel) and Contents read/write on the storage repository (stage job, read releases). A fine-grained PAT applies each of its repository permissions to all repositories selected for that PAT: use separate credentials if you need different grants. Do not grant permission to edit workflows to the processing client.

## Runner setup

Register an ephemeral Linux processing runner with label `msd-media` only if you can restrict it to the trusted workflow and default branch. Do not attach a general-purpose or persistent runner to public repository workflows. Isolate it from internal services, credentials, and cloud metadata; permit only required egress and use approved media sources. Install `ffmpeg`, `ffprobe`, `aria2c`, and `gh`; the workflow also requires Python 3.12 and a scratch disk sized for incoming files and any requested ZIP. Set `MSD_PROCESS_RUNNER_READY=true` only once deployment and isolation are verified. If your runner configuration cannot enforce workflow-level access, keep production disabled and use a properly restricted runner environment. GitHub-hosted Actions are for synthetic tests and software builds, not as a general-purpose personal-media processor or CDN. See [GitHub Actions terms](https://docs.github.com/en/site-policy/github-terms/github-terms-for-additional-products-and-features).

## Job and output

The private JSON manifest uses `sources` (1–32 URLs), optional `height` (even, 144–2160), `mode` (`visually_lossless`, `balanced`, `lossless`), `subtitles` (`srt` or `embed` for generated subtitles), and `package` (`zip`). CPU HEVC is used: visually lossless is the default CRF 20 preset slow and is not bit-exact; balanced is CRF 25 preset medium; lossless uses x265 lossless mode and can be larger than the source. Resizing changes pixels before encoding, even in lossless mode; leave out `height` if you want to keep dimensions. Stream compatibility can require converting some subtitle formats (e.g. MP4 `mov_text` to SRT). The pipeline has local tests with real Faster-Whisper inference for SRT and MKV embed; the production runner has not been verified.

The processor writes file stage, percentage when measurable, download/encode speed and ETA, and final bytes and percentage saved to the private timeline. Percent saved can be negative. Each GitHub release asset must be **under 2 GiB**. ZIP does not bypass that limit. There is no streaming checkpoint/continuation across the workflow's 355-minute processing timeout yet. A job already marked complete is not reprocessed; this is not resume support. Torrent selection, Android reconnection and downloads, signed migration APK, and Colab removal are not yet verified or released.

## Troubleshooting

- `Unexpected inputs … torrent_selection`: this is not part of the new dispatch contract. Check which workflow/repository the calling app is using. The legacy app and storage-repo download workflow are a separate path from public `msd-process`.
- `MSD_STORE_TOKEN is not configured` or `Dedicated processing runner is not configured`: the preflight intentionally stops before retrieving jobs or media.
- A production preflight pass alone does not establish a working deployment. Stage a synthetic private job, verify the private assets and release timeline, and then test the Android cutover before removing Colab or releasing an APK.
