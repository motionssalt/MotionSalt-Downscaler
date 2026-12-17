# Downloader Research (Fix Round 2)

Date: 2026-12-16  
Scope: Native Android download manager for MotionSalt Downscaler (`app/`), fetching outputs produced by GitHub Actions into private GitHub Releases (`motionssalt/motionsalt-download-runner`) as well as Direct HTTP(S) (`download_only` mode).

Everything marked **[measured]** comes from live probes or tests in this repository; everything marked **[doc]** comes from the cited documentation; everything marked **[design]** is an architectural decision for this app.

---

## 1. IDM Dynamic Segmentation [doc]

Source: Internet Download Manager — *Dynamic Segmentation and Performance* (`https://cn.internetdownloadmanager.com/support/segmentation.html`).

- **No static pre-splitting:** Rather than dividing the file into fixed `1/N` slices once at start, IDM maintains active byte ranges dynamically throughout the transfer.
- **In-half division rule:** When a connection slot becomes free (at ramp-up or when a worker finishes its assigned range), the planner locates the **largest unfinished segment** and splits its remaining un-downloaded tail **in half** (subject to a minimum segment threshold so tiny tails are not over-fragmented). The original connection keeps the first half (updating its end boundary cleanly) while the free connection starts at the midpoint.
- **Connection reuse:** Finished connections immediately pick up the next split or pending segment rather than tearing down and wasting TCP/TLS handshakes.
- **Laggard mitigation:** If one socket stalls or hits a slow CDN edge, other faster connections finish their halves and repeatedly bisect the slow connection's remaining range until the file completes without a long tail wait.

---

## 2. How FDM, 1DM, and aria2 Handle Resume and Retries [doc]

- **aria2** (open-source reference concepts; re-implemented cleanly from documentation without copying GPL code):
  - Tracks completed piece bitfields/ranges in a `.aria2` control file alongside the output file (`-c` / `--continue`).
  - Splitting is governed by `--split` (max segments), `--max-connection-per-server` (`-x`), and `--min-split-size` (`-k`, refusing to split below `2 * min_split_size`).
  - Retries (`--max-tries`, `--retry-wait`) distinguish transient socket/5xx/429 failures from fatal 4xx errors and support configurable backoff/timeouts (`--timeout`, `--connect-timeout`).
- **Free Download Manager (FDM)** (public documentation at `freedownloadmanager.org`):
  - Uses a companion metadata/partial file (`.fdmdownload`) recording segment progress and source metadata, issuing HTTP `Range` checks on resume, and retrying dropped segments on timeouts/network interruptions.
- **1DM (Android):**
  - Closed-source proprietary app; internals are not publicly documented and no internal implementation claims are made. Publicly documented user-facing behaviors relevant to our UX include: Storage Access Framework (SAF) folder output, parallel segmented connections, link-refresh / expired-URL replacement while preserving already-downloaded segments, speed limits, Wi-Fi-only filtering, and queue concurrency limits.

---

## 3. Android Background Execution: UIDT (API 34+) and Foreground Service Limits [doc]

Sources:
- Android Developers — *User-initiated data transfer jobs* (`https://developer.android.com/develop/background-work/background-tasks/uidt`)
- Android Developers — *Foreground service types & Android 15/16 timeouts* (`developer.android.com/develop/background-work/services/fgs/timeout`)

### User-Initiated Data Transfer (UIDT) Jobs — Android 14+ (API 34+)
- Permission: `<uses-permission android:name="android.permission.RUN_USER_INITIATED_JOBS" />`.
- Scheduled via `JobScheduler` with `JobInfo.Builder.setUserInitiated(true)`, `setRequiredNetworkType(NETWORK_TYPE_ANY | NETWORK_TYPE_UNMETERED)`, `setEstimatedNetworkBytes(downBytes, upBytes)`, and `setBackoffCriteria(...)`.
- Exempt from App Standby Bucket quotas and standard JobScheduler execution windows; runs immediately for long user-requested transfers.
- **Mandatory notification:** Inside `JobService.onStartJob(params)`, the service must call `setNotification(params, notifId, notification, JOB_END_NOTIFICATION_POLICY_DETACH)` (using `DETACH` lets the app replace/keep a Finished or Failed summary notification after `jobFinished`).
- **Visibility restriction:** Scheduling `setUserInitiated(true)` requires the app to be visible (or in a state allowed to launch foreground activities). Attempting to schedule UIDT purely from background/boot (`BOOT_COMPLETED`) can be rejected by the OS (`IllegalStateException` / `SecurityException`). Therefore:
  - Foreground / user-tapped starts on API 34+ schedule a UIDT job.
  - On `BOOT_COMPLETED`, if UIDT scheduling is not permitted by the platform, the app posts a high-priority **"Resume downloads"** notification whose `PendingIntent` opens/triggers the user-initiated transfer with one tap.
- **Task Manager termination:** If the user stops the transfer from Android's system Task Manager, the process is killed immediately **without** calling `onStopJob()`. Therefore segment state MUST be persisted atomically on disk during transfer so no progress is lost.

### Foreground Service Limits — Android 8–13 (API 26–33) & Android 15+
- On API 26–33, `DownloadService` runs as a foreground service (`startForegroundService` + `ServiceCompat.startForeground` with `FOREGROUND_SERVICE_TYPE_DATA_SYNC`).
- On Android 15+ (API 35+), `dataSync` foreground services are limited to **6 hours total per 24 hours** while in the background (timer resets when the app enters foreground), after which `Service.onTimeout(int, int)` fires and the app crashes if `stopSelf()` is not called immediately.
- By using **UIDT (`JobService`) as the primary execution engine on API 34+** and **Foreground Service (`dataSync`) on API 26–33**, downloads avoid the Android 15+ 6-hour `dataSync` timeout while still implementing defensive `onTimeout()` state saving in the FGS class.

### Wake Locks & Wi-Fi Locks
- `PowerManager.PARTIAL_WAKE_LOCK` keeps the CPU awake during active socket I/O while the screen is off.
- `WifiManager.WIFI_MODE_FULL_LOW_LATENCY` (API 29+) / `WIFI_MODE_FULL_HIGH_PERF` (API 26–28) prevents 802.11 power-save latency spikes while actively downloading on Wi-Fi.
- **Strict invariant:** Both locks are acquired ONLY while at least one transfer is actively receiving bytes (`DOWNLOADING`) and released immediately on pause, waiting-for-network, completion, or cancellation.

---

## 4. Actual Download Source Limits [measured + doc]

### A. Primary Source: GitHub Releases Private Assets (`motionssalt/motionsalt-download-runner`)
Live probes executed on 2026-12-16 against `https://api.github.com/repos/motionssalt/MotionSalt-Downscaler/releases/tags/app-v1.0.41` and its 302 redirect target:

1. **Authorization & Redirect Flow:**
   - `GET /repos/{owner}/{repo}/releases/assets/{asset_id}` with `Authorization: Bearer <PAT>` and `Accept: application/octet-stream` returns `HTTP 302 Found`.
   - `Location` points to `https://release-assets.githubusercontent.com/...` served by **`Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0`** with an Azure SAS query string (`sp`, `sv`, `sr`, `se`, `sig`, `jwt`, etc.).
   - **PAT isolation:** The `Authorization` header MUST be sent ONLY to `api.github.com` and MUST be stripped before following the 302 redirect to `release-assets.githubusercontent.com` (Azure Blob rejects or leaks credentials if forwarded).
2. **Link Expiry [measured]:**
   - Observed SAS expiry `se=2026-12-17T01:08:15Z` against request time `00:09:53Z` — **~58–60 minutes TTL**.
   - Any transfer lasting longer than ~45–55 minutes (or paused and resumed later) will receive `401`/`403`/`404` from the expired SAS URL. The source adapter MUST re-query `api.github.com/.../releases/assets/{asset_id}` to obtain a fresh 302 `Location` without resetting downloaded segments.
3. **Range Support & Protocol [measured]:**
   - `HEAD` on signed URL: `200 OK`, `Accept-Ranges: bytes`, `Content-Length`, `ETag`, `Last-Modified`.
   - `GET` with `Range: bytes=0-0`: **`206 Partial Content`**, `Content-Range: bytes 0-0/<total>`, `ETag`.
   - Protocol: Negotiates **HTTP/2** (`HTTP/2 206`) over TLS (`ALPN h2`).
4. **CRITICAL — `If-Range` vs `If-Match` behavior [measured]:**
   - Sending `If-Range: "wrong-etag"` with `Range: bytes=10-19` to `release-assets.githubusercontent.com` **still returned `206 Partial Content`** (Azure Blob SAS endpoint ignored the `If-Range` mismatch!).
   - Sending `If-Match: "wrong-etag"` returned **`412 Precondition Failed`**.
   - **Design consequence:** Never rely on `If-Range` alone to detect file mutation. Our downloader sends `If-Match: <probed-etag>` when resuming on strong-ETag endpoints AND verifies response `ETag`, `Content-Range` total length, and GitHub's `sha256` asset `digest` explicitly.
5. **Rate Limits & File Size Caps:**
   - `api.github.com` allows `5,000` authenticated requests/hour (`X-RateLimit-Limit: 5000`); CDN range requests to `release-assets.githubusercontent.com` do not consume the `api.github.com` quota, though transient `429` / `503` throttling can occur under high concurrency.
   - Single GitHub Release asset hard cap: `< 2 GiB` (`2,147,483,648 B`); `actions/pipeline.py` splits larger outputs into `1.9375 GiB` `.partNNN` assets + `<name>.manifest.json` with per-part and whole-file SHA-256 checksums.

### B. Secondary Source: Direct HTTP(S) (`download_only` mode)
- Arbitrary public servers; capabilities vary per origin.
- Probe sends `Range: bytes=0-0` (falling back to `HEAD` if needed).
- If the server answers `200 OK` without `Content-Range` (or `Accept-Ranges: none`), `supportsRanges = false`: the engine falls back to **1 connection** and marks the UI item **No resume support**.
- Servers returning `200 OK` HTML error pages (`Content-Type: text/html` or `<!doctype html>`) when a binary file is expected are rejected explicitly as server error pages rather than saved as corrupt media.

---

## 5. Network Priority and Why Parallel Downloads Slow Other Apps [design + networking]

Users notice that aggressive download managers (IDM / 1DM) cause web browsing or streaming in other apps to slow down.

- **Real cause:** At a shared bottleneck link (home router queue, Wi-Fi airtime, or cellular bearer), standard TCP congestion control (CUBIC/BBR) distributes throughput roughly proportionally across active TCP flows (with HTTP/1.1 opening `N` separate TCP sockets, or multiple connections competing for queue slots). A download running 16 parallel connections against 1 browser tab naturally claims ~94% of bottleneck capacity, while holding a Wi-Fi low-latency lock and wake lock keeps the radio continuously scheduled.
- **What an unprivileged Android app CANNOT do:** Without root access or registering a device-wide `VpnService` (which intercepts all device traffic and conflicts with real VPNs), Android sandboxing provides **no API** to throttle, deprioritize, or inspect other apps' network traffic. `TrafficStats` / `SO_PRIORITY` only affect the calling app's own packets and are ignored or overwritten by most mobile carriers and routers.
- **What we DO implement (honest & non-invasive):**
  - **Turbo mode:** Raises active segment connections (default 16 or user-configured up to 32), uses separate HTTP/1.1 connections when HTTP/2 multiplexing hits single-TCP-flow bottlenecking (tuned in D4), holds `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY`, and disables per-item speed throttling.
  - **Balanced mode:** Uses moderate connections (tuned default from D4, e.g. 4–8), gentler retry backoff, and optional user speed limit (token bucket) so interactive apps stay responsive.
