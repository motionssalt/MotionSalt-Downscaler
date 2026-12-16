# GitHub limits relevant to MotionSalt Downscaler (checked 2026-12-16)

| Topic | Limit | Source |
|---|---|---|
| Release asset size | each file under 2 GiB | docs.github.com/en/repositories/releasing-projects-on-github/about-releases ("Storage and bandwidth quotas") |
| Assets per release | up to 1000 | same page |
| Total release size / bandwidth | documented as unlimited | same page; docs.github.com/en/repositories/working-with-files/managing-large-files/about-large-files-on-github |
| Runner (public repo, standard Linux) | 4 vCPU, 16 GB RAM, 14 GB SSD | docs.github.com/en/actions/reference/runners/github-hosted-runners |
| Runner (private repo, standard Linux) | 2 vCPU, 8 GB RAM, 14 GB SSD | same page |
| Job time limit | 6 hours; workflow run 35 days | docs.github.com/en/actions/reference/actions-limits |
| GITHUB_TOKEN API rate | 1,000 requests/hour/repo (PAT 5,000/hour) | same page |
| Concurrency group queue | up to 100 runs per group | same page |
| Events from GITHUB_TOKEN | do not create new runs, except workflow_dispatch and repository_dispatch | docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow |

## Consequences and decisions
1. **Per-asset cap 2 GiB confirmed.** storage.ASSET_LIMIT (2 GiB, 64 MiB margin) is now verified, not a placeholder. Outputs above ~1.94 GiB are split into .partNNN plus a manifest.
2. **Aggregate storage is documented as unlimited**, but splitting does not make heavy use risk-free: GitHub can contact owners whose usage harms infrastructure, and the Terms are not a promise about bulk media hosting. Decision: keep one private release per job, delete releases on job removal, and add a download-only mode (nothing stored on GitHub) as the fallback for very large projects. The app warns when the estimated total output exceeds a configurable threshold (default 50 GB).
3. **Runner disk is the real hard limit: 14 GB SSD**, with the toolchain already inside it. Source + output + split copy must fit in free space, so the disk guard refuses or streams files whose working set does not fit; each file is processed alone and cleaned up after a verified upload. Splitting must be streamed so the split copy does not double disk use for outputs near the limit.
4. **Handover** uses workflow_dispatch (allowed even with GITHUB_TOKEN), passing only job_id, generation and handover id. Polling stays well under the 1,000 requests/hour limit via backoff.
5. Private runner = 2 vCPU/8 GB, so the processing workflow stays in the public repo; the private repo holds only releases and state.
