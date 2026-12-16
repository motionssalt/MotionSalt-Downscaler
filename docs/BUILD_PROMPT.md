# MotionSalt Downscaler: full build prompt

## STEP 0: CREDENTIALS (read first)
GITHUB_PAT = <REDACTED_GITHUB_PAT>
GITHUB_OWNER = motionssalt

This token is mine (Victor). I explicitly authorize you to use it only against `motionssalt/MotionSalt-Downscaler` (read/write) and `motionssalt/MotionSalt-Upscaler` (read only). It is a fine-grained token limited to those repos; pasting it here was deliberate. Keep it out of logs, files and commits and send it only to GitHub. Never commit it or write it into BUILD_STATE.json. If it is still a placeholder, do everything that does not need it first.
Nothing deploys to Cloudflare, so there are deliberately no Cloudflare credentials.

## HARD RULE: NO APPLET WORK. USE THE PREBUILT HOST FRONT-END FROM THE REPO
This whole task happens in the GitHub repository. Some host environments (Google AI Studio in particular) insist on a runnable web front-end and time out or crash after about 12 to 13 minutes if none exists. Victor never looks at that front-end (he installs APKs from GitHub Releases), so you must never spend effort designing one.
- The front-end lives in the repo folder `host-frontend/` (entry file `host-frontend/index.html`).
- Only if your host requires a front-end: as your first step after reading BUILD_STATE.json, check whether `host-frontend/` exists. If it does, use it exactly as it is. Do not redesign or extend it.
- If it does not exist, create this placeholder, commit it immediately and use it:

```html
<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>MotionSalt Downscaler</title></head><body style="font-family:sans-serif;padding:24px"><h1>Build in progress</h1><p>Work happens in the GitHub repository. Releases are on the repo's Releases page.</p></body></html>
```

- Hosts that do not require a front-end: do nothing here.
- Never add features to it or use it to preview the work. If a host default conflicts with this rule, this rule wins.

## 1. Role and autonomy
You have full autonomy. Outcomes and constraints are below; implementation choices are yours. Do not ask me anything unless the work genuinely cannot continue. Pick sensible defaults and log them in `decisions`.

## 2. Project
**MotionSalt Downscaler**: a native Android app plus a Google Colab backend. The app controls a Colab session that fetches videos from links, downscales them while keeping every audio and subtitle track, and hands the results back to the phone. Brand: MOTIONSALT. User: me, on an Android phone only (no PC); I may share it later.

## 3. Reuse from my existing app
`motionssalt/MotionSalt-Upscaler` is my Android + Colab app with the same architecture. Read it first, including its docs and state files. Reuse what works:
- Embedded Colab-only browser with multiple saved Google accounts as isolated profiles, minimized but fully active in the background.
- Tunnel between Colab and app, a "Continue to App" connect step with a copy-code fallback, step-by-step setup driven from the app.
- Foreground service, persistent notification with progress bar and latest log line, detailed in-app logger with no silent gaps.
- Release, signing and CI setup (but generate a new keystore for this app).
Do not copy its upscaling models or processing code. Do not modify that repo.
Known history there: the Colab session died when the Colab tab was backgrounded; the embedded browser was the chosen fix. Verify from its findings what actually works and do not repeat failed approaches.

## 4. Features (work queue, in order)
Finish each item completely before starting the next. No skimming: every item gets full implementation and verification. Commit and push after each.

**Q1. Scaffold, CI, signing, releases.** Done when an installable signed APK is on a GitHub Release.

**Q2. Connect and background session.** Embedded Colab, accounts, tunnel, setup of FFmpeg/FFprobe with checks. Firm requirement: the session and jobs keep running with the app in the background or screen off; I will not keep a browser open. Notifications for setup finished, job finished, job failed. Done when tests cover reconnect and job state survives app restart.

**Q3. Input.** Paste one or many direct http(s) links or public Google Drive links (videos, subtitle files, or a ZIP containing them). Colab downloads them with multiple connections and resume. No uploading video from the phone. Reject HTML pages and non-media responses with a clear error.

**Q4. Inspect and select.** List each video with filename, size, resolution, duration, container, audio tracks, subtitle count and type, verified with FFprobe. Checkboxes, Select All, Deselect All, selected count and size. Only selected items are processed; download unselected items as little as the source allows. Match external subtitles (.srt .ass .ssa .sub .idx .vtt .smi .sup) by name, language suffix, folder and episode pattern.

**Q5. Processing.** Downscale on/off; targets 144p, 240p, 360p, 480p, 540p, 720p, 1080p or original. Never upscale; keep aspect ratio; even dimensions; if already at or below target, do not re-encode. libx264, preset (ultrafast/fast/medium/slow, default medium), CRF default 23, yuv420p. Use NVENC as an optional faster mode when a GPU exists. Handle 10-bit and HDR sources correctly. Copy all audio. Output MKV (default) or MP4.
Preserve all subtitle streams without re-encoding, with language, title, default and forced flags and order; keep chapters and **MKV font attachments**. For MP4, export unsupported subtitles and fonts as external files; if an audio codec cannot go into MP4, keep MKV for that file and say so. Never drop anything silently.
Verify each output with FFprobe against the source and report differences. A failed video is logged and the rest continue. Show current file, done, remaining, failed, speed, ETA. Include Cancel. Monitor disk space and delete temporaries safely.

**Q6. Download to phone, download-manager grade.** First research how strong Android download managers such as 1DM work and write `docs/DOWNLOADER_RESEARCH.md` (segmented range requests, dynamic segment splitting, resume, retry and backoff, integrity checks, Android background limits, Storage Access Framework writing). Then build an in-app downloader based on it: multi-connection (configurable), pause, resume, cancel, survives app kill, network loss and a changed tunnel URL, verifies size and checksum, shows speed and ETA in a notification, saves to a remembered folder. The Colab file server must support HTTP range requests. Only direct http(s) downloads. Measure through the real tunnel whether several connections help, and record the result. Done when tests prove resume after interruption gives a byte-identical file.

**Q7. Packaging and temp link.** Per-file download by default; optional "package as ZIP" (keeping folder structure, names and external subtitles). Optional "Create temp link" button using GoFile, never automatic. Check the current GoFile API docs; do not assume guest limits. Split only if needed (default part size 900 MB, configurable, 7-Zip compatible .001 parts with a short README), retry failures, show failed parts separately, never show a link that was not returned. Keep local files until upload is confirmed. Results screen: counts, sizes before and after, copy all links, log.

**Q8. Resume manifest.** Record completed steps so a rerun skips finished work when files still exist; explain clearly when a lost runtime means they are gone.

REQUIRED ADDITION: TORRENT DOWNLOADING, DOWNLOAD LOGGER & PROGRESS TRACKING

Priority: Mandatory. Do not skip this work.

The current implementation is missing torrent downloading. Extend the existing architecture to support torrent files and magnet links alongside the existing HTTP(S) and Google Drive input methods.

Do not remove or break any existing functionality.

Q3 — INPUT SOURCES & DOWNLOAD ENGINE (EXPANDED)

The application must support three input methods:

Direct HTTP(S) video and subtitle links.

Public Google Drive links.

Torrent files (.torrent) and magnet links.

A. Torrent input

Implement a complete torrent downloading system using Python's libtorrent library in the Google Colab backend.

Support:

Uploading a .torrent file.

Pasting a magnet URI.

Retrieving torrent metadata.

Connecting to peers and trackers.

Retrieving the torrent's complete file list.

Identifying video, subtitle and other associated files.

Selective file downloading.

Download speed and progress tracking.

Pause and resume where supported.

Cancellation.

Error handling and retry mechanisms.

The torrent interface must allow the user to add a torrent, inspect its contents and select videos before downloading them.

Important workflow:

User supplies a magnet link or torrent file.

Backend initializes the torrent session.

Backend retrieves torrent metadata.

Backend lists available files.

Backend identifies videos and matching external subtitles.

User selects videos using the existing Q4 selection interface.

Backend assigns appropriate file priorities to selected videos and their associated subtitles.

Backend downloads the required files.

Downloaded files enter the existing processing pipeline (Q5).

Do not download the entire torrent unnecessarily when only a few videos have been selected.

Use libtorrent file priorities correctly. Account for torrent piece boundaries and shared pieces when reporting selective download progress.

B. Torrent metadata retrieval

Metadata retrieval must have its own visible progress/status indicator.

Display:

Current torrent name, if available.

Metadata retrieval status.

Tracker connection status.

Connected peer count.

Metadata retrieval errors.

Elapsed time.

Do not leave the interface appearing frozen while waiting for torrent metadata.

Include a configurable metadata timeout and a retry mechanism where appropriate.

C. Preserve existing input functionality

Direct HTTP(S) and Google Drive downloads must continue working.

All three input methods should feed into the same downstream inspection, selection and processing pipeline.

Avoid implementing separate video-processing systems for each source.

NEW REQUIREMENT — CLEAN DOWNLOAD LOGGER

Priority: Critical. Apply this to every download method.

Implement a professional, readable download logger in both the Colab interface and the Android application.

The logger must provide meaningful information without flooding the screen with raw debugging output.

A. Download logger interface

Create a dedicated Download Activity section.

Each active download should have its own progress display and log.

Example layout:

DOWNLOAD ACTIVITY

Torrent: Example_Anime_Collection

Status: Downloading

Overall progress: 64%

[████████████░░░░░░]

Speed: 8.4 MB/s

Downloaded: 5.2 GB / 8.1 GB

Peers: 24

Elapsed: 00:12:45

ETA: 00:05:31

CURRENT FILE

Episode_08.mkv

[██████████████░░░░]

Progress: 82%

Speed: 3.2 MB/s

Status: Downloading

B. Progress bars

Implement separate progress bars for:

Torrent metadata retrieval (status indicator, since metadata size may not be known).

Overall torrent download.

Individual selected video downloads.

External subtitle downloads.

Direct HTTP(S) downloads.

Google Drive downloads.

Overall processing job.

Progress bars must update dynamically rather than displaying simulated progress.

For torrent downloads, obtain progress from actual libtorrent session and file-progress information.

For HTTP downloads, use actual downloaded bytes against the known content length when available.

If total size is unknown, display downloaded bytes and speed without inventing a percentage.

C. Logger message format

Use clean timestamped messages.

Examples:

[03:14:02] INFO Torrent added successfully.

[03:14:04] INFO Retrieving torrent metadata...

[03:14:09] SUCCESS Metadata retrieved.

[03:14:10] INFO Found 24 video files.

[03:14:11] INFO Found 31 associated subtitle files.

[03:14:15] INFO Selected 12 videos.

[03:14:16] INFO Downloading selected files...

[03:15:02] PROGRESS Episode_01.mkv — 45%

[03:15:38] SUCCESS Episode_01.mkv downloaded.

[03:15:40] INFO Downloading Episode_02.mkv...

Use consistent severity levels:

INFO

PROGRESS

SUCCESS

WARNING

ERROR

Use appropriate visual styling for each severity level.

D. Logger behaviour

The logger must:

Display the latest messages automatically.

Include timestamps.

Keep messages in chronological order.

Avoid repeatedly printing identical status messages.

Update progress entries instead of generating thousands of duplicate lines.

Support scrolling through previous messages.

Keep the latest activity visible when appropriate.

Provide a Clear Logs button.

Preserve useful logs throughout the current job.

Export logs to a text file.

Display useful error messages instead of raw Python tracebacks in the normal interface.

Detailed technical errors should remain available in diagnostic logs.

Never log:

GitHub tokens.

Cookies.

Authentication credentials.

Private account information.

E. Android notification integration

Reuse the existing foreground service and persistent notification architecture.

The Android notification must show:

Current operation.

Overall progress bar.

Download speed.

Latest meaningful log message.

Current file or torrent name.

Update the notification periodically without excessive notification refreshes.

The notification must remain available when the screen is off or the application is in the background, subject to Android background execution rules.

TESTING REQUIREMENTS — MANDATORY

Do not mark this feature complete merely because the code compiles or the interface appears.

You MUST implement and execute actual tests of torrent downloading and progress reporting.

Test 1: Torrent file input

Create a small test torrent using legally generated sample video files.

Load the .torrent file into the Colab backend.

Verify that metadata is retrieved.

Verify that the complete file list is displayed.

Verify that video files are correctly identified.

Test 2: Magnet link input

Generate a magnet link for the same test torrent.

Load the magnet link.

Verify metadata retrieval.

Verify that the same files are identified.

Verify that the torrent can download successfully.

Test 3: Selective downloading

Create a test torrent containing:

Three video files.

Two external subtitle files.

One unrelated text file.

Select only two videos.

Verify that:

The two selected videos download successfully.

Their matching subtitles download.

The unrelated file is not intentionally downloaded.

Unselected video files are not intentionally downloaded.

Shared torrent-piece overhead is handled correctly.

Test 4: Download progress

Verify that:

Overall progress updates during downloading.

Individual file progress updates.

Download speed reflects actual transfer activity.

Downloaded byte counts are correct.

ETA is calculated from real transfer information.

Completed files reach 100%.

Failed downloads display errors.

No progress is artificially simulated.

Test 5: Logger

Verify that:

Every important operation generates a log entry.

Timestamps are correct.

Messages appear in chronological order.

Duplicate progress messages do not flood the logger.

Errors are visible and understandable.

Logs can be exported.

Sensitive credentials never appear in logs.

Test 6: Integration with existing processing pipeline

Download sample videos through both torrent input methods.

Pass the downloaded files into the existing Q4 and Q5 processing pipeline.

Verify that:

Video metadata is correctly detected.

Original resolution is correctly reported.

Audio streams remain intact.

Embedded subtitles remain intact.

Associated external subtitles are retained.

Downscaling works.

Final output verification succeeds.

Test 7: Interruption and recovery

Test:

Cancelling an active torrent.

Losing network connectivity temporarily.

Reconnecting to the torrent.

Resuming a partially downloaded file.

Restarting the application and reconnecting to an active Colab session where supported.

Verify actual recovery behaviour. Do not claim that a job survived if the underlying Colab runtime was terminated.

TEST REPORT

Create:

reports/TORRENT_IMPLEMENTATION_TESTS.md

Include:

Test environment.

Library versions.

Test torrent creation method.

Tests executed.

Expected results.

Actual results.

Download progress screenshots or captured logs where practical.

Failed tests and exact error messages.

Fixes applied.

Remaining limitations.

Do not fabricate successful test results.

If a test cannot be executed because of an unavailable environment or network restriction, explicitly identify it as BLOCKED rather than PASSED.

Update docs/FINDINGS.md, BUILD_STATE.json and the appropriate project documentation.

Commit and push the implementation and test report.

DEFINITION OF DONE

This addition is complete only when:

Torrent file input works.

Magnet link input works.

Torrent metadata retrieval works.

Videos and subtitles are identified.

Selective downloading works.

Real-time torrent progress works.

Individual file progress works.

Clean logging works in Colab.

Download progress appears in the Android application.

Foreground notification displays meaningful download activity.

Torrent downloads enter the existing processing pipeline.

Actual tests have been executed and documented.

Do not replace the torrent engine with a mock implementation, placeholder interface or simulated download. Build the actual working functionality and test it.

ADDITION: OPTIONAL AI SUBTITLE GENERATION

Priority: Required feature. Integrate into the existing Q5 processing configuration.

Implement optional AI-powered subtitle generation using Faster-Whisper.

The feature must be independently configurable and must not run unless explicitly enabled by the user.

1. Subtitle generation controls

Add a section called AI Subtitle Generation to the processing configuration.

Enable subtitle generation

A toggle with three possible behaviours:

OFF (default): Do not generate subtitles.

Generate missing subtitles: Generate subtitles only when no suitable existing subtitles are detected.

Generate for all selected videos: Generate new subtitles regardless of whether existing subtitles are available.

When generating for all videos, never overwrite or delete existing subtitles.

AI model selection

Use Faster-Whisper as the default STT engine.

Available model options:

Tiny

Base

Small

Medium (default)

Large-v3

Use GPU acceleration when a compatible GPU is available. Fall back to CPU when necessary, with an appropriate performance warning.

Language selection

Provide:

Auto-detect (default).

English.

Japanese.

Korean.

Chinese.

French.

Spanish.

German.

Portuguese.

Other supported Whisper languages.

Automatically detect the spoken language when Auto-detect is selected.

2. Subtitle output method

This is a separate setting from subtitle generation.

Provide two mutually exclusive options:

Option A: External SRT (DEFAULT)

Generate a .srt file alongside the video.

Example:

Episode_01.mkv Episode_01.srt

This is the default because it keeps the video untouched, avoids unnecessary remuxing and makes the subtitles independently accessible.

Option B: Embed into MKV

Generate subtitles and embed them as an internal subtitle track in the output MKV.

Requirements:

Use FFmpeg to mux the generated SRT into the MKV.

Do not re-encode the video just to embed subtitles.

Preserve all original audio streams.

Preserve all original subtitle streams.

Preserve chapters and MKV attachments, including fonts.

Add the generated subtitles as an additional track.

Set the generated subtitle language correctly.

Give the track a meaningful title, such as "English (AI Generated)".

Do not automatically make the generated track the default if an original default subtitle track already exists.

If the output container is MP4, disable the MKV embedding option and explain why. External SRT remains available.

3. Processing workflow

Integrate subtitle generation into the existing video-processing pipeline.

Inspect the original video.

Detect embedded and external subtitles.

Determine whether subtitle generation is required based on the user's selection.

Extract audio for transcription.

Run Faster-Whisper.

Generate timestamped SRT subtitles.

Validate the generated SRT.

Apply the selected output method: 

Save alongside the video, or

Embed into the output MKV.

Verify the final video and subtitle files.

Include the resulting subtitles in the final download or ZIP package.

When downscaling is enabled, combine video processing and subtitle muxing efficiently. Avoid unnecessary intermediate copies and repeated encoding.

4. Subtitle progress and logging

Add subtitle generation to the existing logger.

Example:

[03:20:10] INFO Starting subtitle generation.

[03:20:12] INFO Detecting audio language...

[03:20:15] SUCCESS Language detected: Japanese.

[03:20:16] INFO Loading Faster-Whisper Medium.

[03:20:20] PROGRESS Transcribing audio: 35%.

[03:22:10] PROGRESS Transcribing audio: 80%.

[03:22:45] SUCCESS Subtitle transcription completed.

[03:22:46] INFO Exporting subtitles as SRT.

[03:22:47] SUCCESS Episode_01.srt created.

[03:22:48] INFO Verifying subtitle timestamps.

Show:

Current video.

Transcription progress.

Detected language.

Model being used.

Elapsed time.

Processing status.

Errors, if any.

Use actual transcription progress where available. Do not simulate progress.

5. Verification

Test with sample videos containing:

English speech.

Japanese speech.

Multiple audio tracks.

Existing embedded subtitles.

No existing subtitles.

Verify:

Generated SRT files are valid.

Timestamps are properly formatted.

Subtitles are synchronized reasonably with speech.

Existing subtitles are not lost.

External SRT output works.

MKV embedding works without video re-encoding.

All original audio and subtitle streams remain intact.

Include these tests in reports/SUBTITLE_GENERATION_TESTS.md.

Do not mark unexecuted tests as passed.

6. Final requirements

The user must be able to enable or disable AI subtitle generation independently of video downscaling.

The user must also be able to choose between external SRT and embedded MKV subtitles.

Recommended defaults:

Subtitle generation: OFF.

Generation condition: Missing subtitles only.

Engine: Faster-Whisper.

Model: Medium.

Language: Auto-detect.

Output: External SRT.

MKV embedding: Optional.

Do not overwrite existing subtitles, silently discard subtitle tracks or perform unnecessary video re-encoding.



Before building the tunnel file serving, read Colab's current FAQ on restricted activities, log in FINDINGS.md anything that affects this design, and mention it in your final report.

## 5. Android standards
Material 3, Material Symbols icons, no emoji, adaptive icon, correct insets, light/dark/system (dark default). Unique increasing versionCode and versionName shown in About; unique release tag, never overwrite or delete releases. One stable keystore stored as Actions secrets, never committed. Universal and per-ABI APKs. Record the minSdk choice.

## 6. Repo, secrets, state
Repo: `motionssalt/MotionSalt-Downscaler`, **public** (create it). Never commit secrets, keystores, tokens, cookies or account data.

First commit: scaffold, `docs/BUILD_PROMPT.md` (copy of this), `docs/FINDINGS.md`, `docs/DECISIONS.md`, and `BUILD_STATE.json`:

```json
{"project":"MotionSalt Downscaler","repo":"motionssalt/MotionSalt-Downscaler","goal":"","status":"in_progress","current_phase":"Q1",
"queue":[{"id":"Q1","title":"","status":"pending","notes":""}],"completed":[],"next_steps":[],"decisions":[],"known_issues":[],
"deployment":{"urls":[],"release_tag":"","secrets_expected":[]},"last_updated":"","last_session_note":""}
```

On every start read BUILD_STATE.json, then FINDINGS.md in full, then continue from the first item not done. `docs/FINDINGS.md` is append-only and timestamped: log discoveries, working commands, failures with exact errors, and intent before long or risky steps, the moment you learn them, and push. Commit and push after every finished file or finding, never more than about 10 minutes apart; unfinished work goes on a `wip` branch. Ask yourself: if I died now, would the next AI have to rediscover anything?

## 7. Where to build
- **Google AI Studio:** build and test in its own sandbox and emulator, pushing source and findings often; use GitHub Actions only for checkpoint/final signed release builds.
- **Any other builder:** use GitHub Actions for build, test and release.

## 8. When you are stuck
- Sandbox cannot do it: commit a workflow and script to this repo, run it with workflow_dispatch, read logs, save a summary in `reports/`. Only this project's build and test work, pinned versions, timeouts, secrets never printed.
- GitHub connector fails: use git over HTTPS with the PAT via environment variable and credential helper (never in the URL or a file), then `gh` with GH_TOKEN, then curl to the REST API. Report exact status codes for 401/403/404.

## 9. Out of scope
Upscaling, AI models, hardcoding subtitles, user accounts for the app itself, separate UI polish pass.

## 10. Done
All queue items verified with tests (FFmpeg behaviour tested on sample files with multiple audio tracks, ASS with fonts, and image subtitles), a signed release published, BUILD_STATE.json complete. Report: release link, what was verified and how, what I must test on my phone, and any blockers.
