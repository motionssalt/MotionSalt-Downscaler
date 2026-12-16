# Google Colab vs GitHub Actions (audit item 12)

Sources: GitHub docs (usage limits, billing and administration; Actions limits; GitHub Terms for Additional Products and Features), fetched 2026-12-16; Colab FAQ as logged in `docs/FINDINGS.md`; one measured probe (`platform-probe`).

| Criterion | Colab (free) | GitHub-hosted runner |
|---|---|---|
| Network | Not measured here (no Colab access in CI). | Measured: 183 MB/s single, about 650 MB/s with 8 ranges to a CDN (short transfers). |
| CPU / RAM / disk | Varies by tier and allocation; not measured here. | Measured: 4 CPUs, 16 GB RAM, 85 GB free of 145 GB. No GPU on standard runners. |
| Max run time | Session limits are not guaranteed and idle/total limits apply (per FAQ). | 6 hours per job (docs). |
| Background running | Needs a live runtime; app keeps a browser session open. | Runs without the phone being connected. |
| Parallel jobs | One runtime. | 20 concurrent jobs on Free (docs). |
| Persistence | Runtime disk lost on disconnect; app keeps a resume manifest. | Runner is wiped after each job; results must leave as artifacts or releases. |
| Cost | Free tier, no guarantee. | Free for standard runners in public repos; private repos get 2,000 min/month and 500 MB artifact storage on Free (docs). |
| Large files out | Tunnel to phone (range requests). | Artifacts: 90-day default retention; storage quotas apply; no direct phone range download without extra hosting. |
| Torrents | Disallowed on managed runtimes per Colab FAQ ("downloading torrents or engaging in peer-to-peer file-sharing"). | See policy row. |
| Policy | FAQ also restricts file hosting/media serving and proxies. | Terms: for GitHub-hosted runners, activity "unrelated to the production, testing, deployment, or publication of the software project associated with the repository" is not allowed. Misuse can lead to job termination, restricted Actions use, or disabled repositories. |

## Recommendation
1. Do not move downloading and processing of personal media to GitHub-hosted runners. Even though the runners are fast and free, the Terms limit them to work on the repository's own software project. Bulk video download/transcode, and especially torrents, falls outside that, and the risk lands on the repository and the owner's account. This is an honest reading of the quoted terms, not legal advice.
2. Keep Colab as the execution environment, as the app is built for it, with the documented risks (torrent and file-serving rules in `docs/FINDINGS.md`; torrent mode stays behind an explicit acknowledgement).
3. Use GitHub Actions only for what it is meant for here: building, testing and releasing the app, plus the small benchmark probes already in `.github/workflows`.
4. If Colab proves too unreliable, the sensible alternative is a paid or self-owned machine (a VPS, a home PC, or a cloud VM) running the same `backend/msd` code; the backend has no Colab-only dependency beyond the launcher. Cost and speed of that option were not measured.
