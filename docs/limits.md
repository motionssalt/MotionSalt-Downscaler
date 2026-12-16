# GitHub limits relevant to MotionSalt Downscaler (checked 2026-12-16)

| Topic | Limit | Source |
|---|---|---|
| Release asset size | Each file strictly under **2 GiB** (`2,147,483,648` bytes) | https://docs.github.com/en/repositories/releasing-projects-on-github/about-releases |
| Assets per release | Up to **1,000** assets per release | https://docs.github.com/en/repositories/releasing-projects-on-github/about-releases |
| Total release storage / bandwidth | No documented cumulative cap on release size or bandwidth, **but** Terms of Service / Acceptable Use Policies prohibit abusing GitHub as a general-purpose CDN or personal media hosting service that harms infrastructure | https://docs.github.com/en/repositories/releasing-projects-on-github/about-releases , https://docs.github.com/en/repositories/working-with-files/managing-large-files/about-large-files-on-github , https://docs.github.com/en/site-policy/acceptable-use-policies/github-acceptable-use-policies |
| Git repo & Git LFS | Repo soft limit < 1–5 GB; single Git blob blocked > 100 MiB; Git LFS is metered | https://docs.github.com/en/repositories/working-with-files/managing-large-files/about-large-files-on-github |
| Standard hosted runner (public repo, `ubuntu-24.04`) | **4 vCPU**, **16 GB RAM**, **14 GB SSD** | https://docs.github.com/en/actions/reference/runners/github-hosted-runners |
| Standard hosted runner (private repo, `ubuntu-24.04`) | **2 vCPU**, **8 GB RAM**, **14 GB SSD** | https://docs.github.com/en/actions/reference/runners/github-hosted-runners |
| Workflow job time limit | **6 hours** per job; **35 days** per workflow run | https://docs.github.com/en/actions/reference/actions-limits |
| API rate limits | `GITHUB_TOKEN`: **1,000 requests/hour** per repo; PAT: **5,000 requests/hour** | https://docs.github.com/en/actions/reference/actions-limits |
| Concurrency groups | At most **1 running** and **1 pending** run per concurrency group (newer pending runs replace older pending ones) | https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-concurrency |
| Events triggered by `GITHUB_TOKEN` | Do not trigger new workflow runs, **except** `workflow_dispatch` and `repository_dispatch` | https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow |

## Consequences and architectural decisions

1. **Per-asset cap (2 GiB) confirmed.** `actions/storage.py` sets `ASSET_LIMIT = 2 * 1024**3` with a `64 MiB` safety margin (`DEFAULT_PART_SIZE = 1.9375 GiB`). Any output exceeding `ASSET_LIMIT - SAFETY_MARGIN` is streamed into `.part001`, `.part002`, ... plus `.manifest.json` and deleted part-by-part after verified upload.
2. **Aggregate storage & ToS risk.** Even though GitHub Releases list no hard cumulative byte cap, splitting large files does not exempt a workload from Acceptable Use Policies or infrastructure impact. **Decision:**
   - Keep **one private GitHub Release per job** (`job-<uuid>` in `motionssalt/motionsalt-download-runner`) and delete releases, tags, and `jobs/` + `state/` files on job removal.
   - Warn in the Android app **before starting** when estimated input/output exceeds a configurable threshold (default **50 GB**).
   - Provide **Download-only mode** (downloads HTTP(S) sources directly on Android with **zero GitHub Release storage**) and a **Compact preset** (`compact`, CRF 28) to reduce output size.
3. **Runner disk (14 GB SSD) is the hard binding constraint.** Source + output + split part must fit in free disk space. `actions/pipeline.py` runs `disk_guard` before processing each file, processes strictly **one file at a time**, deletes each output immediately after verified upload (never accumulating outputs for ZIP), and logs `df` after every file.
4. **Handover across the 6-hour limit.** Because a single concurrency group only allows 1 running job, `msd-process.yml` keys concurrency by generation (`msd-${{ inputs.job_id }}-g${{ inputs.generation || '0' }}`). That blocks duplicate runs of the same generation while allowing generation `g+1` to start, acquire the lease, and confirm takeover before generation `g` exits. Same-repo `workflow_dispatch` works with `GITHUB_TOKEN` or `MSD_STORE_TOKEN` (PAT).
5. **Public vs. private runner split.** Public repos get **4 vCPU / 16 GB RAM** vs. **2 vCPU / 8 GB RAM** on private repos, so encoding runs on `motionssalt/MotionSalt-Downscaler` (with zero source URLs, filenames, or tokens in public logs/inputs) while private manifests, state, and releases live exclusively in `motionssalt/motionsalt-download-runner`.
