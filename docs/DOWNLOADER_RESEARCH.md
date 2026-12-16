# Downloader research (Q6)

Date: 2026-12-16. Goal: design the phone-side downloader (Colab -> phone over the tunnel) the way strong Android download managers do it.

## What I could and could not verify
- **1DM** is closed source. I found no primary documentation of its internals, so nothing below is claimed to be "how 1DM works". The techniques are taken from sources I could actually read: IDM's published description of its segmentation, Android's own documentation on foreground service limits and user-initiated data transfer, and the HTTP range semantics the Colab file server implements.
- Anything marked **[measured]** comes from tests in this repo; anything marked **[doc]** comes from the cited documentation; anything marked **[design]** is my decision.

## 1. Segmented range requests [doc + design]
IDM's documentation describes splitting a file into segments that download over parallel connections and are assembled at the end. The server must support `Range`. This project's file server (`backend/msd/routes_files.py`) returns `206` with `Content-Range`, supports suffix and open ranges, `416`, `ETag` and `If-Range`.
Probe: the client sends `Range: bytes=0-0` instead of `HEAD` (some servers mishandle `HEAD`). A `206` with `Content-Range: bytes 0-0/TOTAL` gives the size and proves range support; a plain `200` means ranges are ignored and the download runs single-stream and non-resumable, and the UI says so.

## 2. Dynamic segment splitting [doc + measured]
IDM states that it divides the file dynamically rather than once up front: when a connection becomes free it finds the largest unfinished segment and divides it in half, so every connection stays busy, and it reuses connections instead of renegotiating. Implemented: `takeOrSplit()` takes the largest remaining range, keeps the first half with its owner and hands the tail to the idle worker, under a per-segment lock so a split can never cut through a write in progress. [measured] `dynamicSplittingKeepsIdleConnectionsBusy` makes one range slow on purpose and asserts that extra range requests are issued.
Not done: connection reuse across segments (HTTP keep-alive is left to `HttpURLConnection`'s pool).

## 3. Resume [design + measured]
Progress is persisted as the list of **still-missing byte ranges** (plain text, written atomically via temp file + rename, at most every 500 ms and on pause/stop). Re-downloading a few bytes after a crash is harmless because writes are positional and idempotent; losing track of bytes is not, so the file only ever records bytes as finished after they are written.
On resume the client validates size and `ETag` (sent as `If-Range`). If the remote file changed, the server answers `200` instead of `206`, which the client treats as "file changed": it refuses to splice old and new data.
[measured] Test `interruptedDownloadResumesByteIdenticalAfterProcessRestart` pauses mid-way, drops all objects, creates new ones over the same file and state file, and asserts: persisted missing-byte total matches what was left, no range request starts inside finished data, SHA-256 identical.
**Bug caught by that test** (see FINDINGS): on pause, unfinished segments were dropped instead of re-queued; the state file was empty and progress claimed 100%.

## 4. Retry, backoff, honest states [design + measured]
Exponential backoff (500 ms doubling to 30 s) with up to 25% jitter, sliced into 50 ms sleeps so pause/cancel react immediately. Status handling: `401/403/404/410` mean the link may have changed (tunnel URL rotated) so the source is asked to `refresh()`; after three failed refreshes the user gets "The download link is no longer valid". `408/425/429/5xx` and socket errors are transient. `416` or a `200` to a range request means the file changed. The state shown follows reality: `DOWNLOADING` -> `WAITING_FOR_NETWORK` (no byte for 1.5 s while retrying) -> `RECONNECTING` (a retry is in flight) -> back to `DOWNLOADING` on the first new byte. After 10 minutes with no progress the download stops as a retryable network failure with finished parts kept.
Redirects are followed manually; `Authorization` and `Cookie` are dropped when the host changes.

## 5. Integrity [design + measured]
Final size must equal the probed size. The Colab file listing publishes a SHA-256 per file; when present it is verified, mismatch deletes the state and reports "failed its integrity check". When no checksum is available the result is labelled "size only" rather than "verified".

## 6. Do several connections help through the real tunnel? [not yet measured]
Whether 1, 2, 4 or 8 connections are faster through the real Cloudflare quick tunnel can only be measured with a live Colab session. That measurement is **not done** and is listed as a to-do for the phone test; the connection count is configurable (default 4) until measured. Do not read the localhost tests as speed evidence: loopback has no bandwidth-delay product.

## 7. Android background limits [doc]
- Apps targeting Android 15+ may run `dataSync` foreground services for **6 hours total per 24 hours** while in the background; the timer resets when the user brings the app to the foreground. At the limit the system calls `Service.onTimeout(int, int)` and the service has a few seconds to call `stopSelf()`, otherwise the app is crashed with a `RemoteServiceException`. Starting another `dataSync` service after the budget is spent throws `ForegroundServiceStartNotAllowedException`.
- Android 14+ offers **user-initiated data transfer (UIDT) jobs** (`JobInfo.Builder.setUserInitiated(true)`, permission `RUN_USER_INITIATED_JOBS`, mandatory notification, not subject to standby-bucket quotas). They **must be scheduled while the app is visible** (or in a few special cases), the user can stop them from the Task Manager (which kills the process without calling `onStopJob`), and state must be persisted because `onStopJob` is not guaranteed.
- **Decision [design]:** the downloader runs in a foreground service of type `dataSync` started from user action (so the app is visible at start). It implements `onTimeout` by pausing every download (state is already persisted), stopping itself, and posting a "Paused by Android's background time limit - tap to continue" notification in the Results channel; tapping brings the app to the foreground (timer reset) and resumes. Handing over to a UIDT job from `onTimeout` is **not possible** because the app is in the background at that moment, so I do not claim that. UIDT as the primary mechanism is a possible later improvement; it needs Android 14+ and a JobService.
- Network loss is handled in the engine (backoff) and by a `ConnectivityManager` callback that nudges waiting downloads to retry immediately when a network returns.
- Battery optimisation: explained in the app with a button that opens the system screen; never forced.

## 8. Writing to the user's folder (Storage Access Framework) [doc + design]
SAF gives the app a tree URI the user picked; the permission is persisted with `takePersistableUriPermission` so it survives restarts, and its loss must be detected and notified ("lost permission to the save folder"). Positional writes go through a `ParcelFileDescriptor` opened in `"rw"` mode on the document URI and its `FileChannel`, which is what `DlSink` abstracts (`FileSink` for plain files, a SAF sink in the app). Because some providers do not support `rw` or `seek`, the app downloads into app-private storage first (`filesDir/downloads`) when `rw` is unavailable and then copies into the chosen folder, verifying size afterwards. Partial data and the state file always live in app-private storage so a SAF provider quirk cannot corrupt resume state.

## Sources read
- Android Developers, "Foreground service timeouts" and "Behavior changes: apps targeting Android 15" (dataSync 6 h/24 h, `onTimeout`).
- Android Developers, "User-initiated data transfer" (UIDT jobs, `RUN_USER_INITIATED_JOBS`, visibility requirement, stop behaviour).
- Internet Download Manager, "Dynamic Segmentation and Performance" (in-half division of the largest segment, connection reuse).
