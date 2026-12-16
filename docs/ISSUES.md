# Open issues log

## ISSUE-1  Loading bar in the Colab browser stays at the start although the page has loaded (reported 2026-12-16, release app-v1.0.21)
- Symptom: screenshot shows the bar at about 10% with the Colab notebook fully rendered. The Upscaler app shows the bar moving and finishing.
- Root cause (found by reading both apps): `colabhost/ColabHostController` updates its `snapshot` correctly (`onPageStarted`, `onProgressChanged`, `onPageFinished`). The Upscaler's `ColabHostManager` collects that flow for the life of the app (`observeController`). The Downscaler's `ColabHostManager` copied the snapshot into the UI state only at a few moments (`syncSnapshot` on open, `syncFromController` after closing a popup) and never kept listening. So the UI kept the first value (`progress = 10`, `isLoading = true`) forever. `isLoading` was also never cleared when loading finished.
- Fix (this commit): `observeController()` in `ColabHostManager.init` mirrors progress, loading, title, URL and popup state continuously; the bar is shown only while `isLoading && progress in 1..99`, as in the Upscaler.
- Verification: build, JVM tests and emulator suite green on e195ffb; released as app-v1.0.22. No test covers the embedded browser state, so the behaviour itself is UNVERIFIED until Victor checks on the phone (open Colab, the bar should fill and disappear).

## ISSUE-2  Colab reloads every time the browser is maximised (reported 2026-12-16)
- Symptom: after Minimize, tapping Show Colab reloads the notebook; progress in the page is lost.
- Root cause (from code comparison, not yet observed on a device): the Downscaler mounted the WebView in two different places, a 1 dp box while minimized and the full-screen overlay while visible. Switching moved the WebView between parents (removed, re-attached, resized from 1 dp to full size). The Upscaler keeps the WebView in one permanent full-size slot and only changes the toolbar and padding, and its comment says it is so toggling visibility never detaches it. A 1 dp viewport also makes Colab lay out as if the page were hidden.
- Fix (this commit): `Shell.kt` now keeps one permanent slot (`ColabHostBrowserOverlay`) whenever a WebView exists; the normal app UI is drawn over it while minimized; `ColabHostBrowserOverlay` hides its toolbar and safe-area padding when minimized and its back handler only acts when visible.
- Risk: the reload may have another trigger (Colab's own reconnect logic or Activity recreation). If it still reloads after this build, capture the app log lines around maximise and check for Activity recreation (rotation, theme change).
- Verification: build and emulator suite green on e195ffb, released as app-v1.0.22. On-device check: NOT RUN.

## Why these were missed earlier
Earlier rounds verified the downloader, notifications and backend with CI tests; no test exercised the embedded browser state, and the CHANGELOG marked progress bars as "on-device visual check NOT RUN". The earlier statement that the progress bars were fixed covered the job, download and packaging bars, not this one.
