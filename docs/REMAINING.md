# What is left (2026-12-16)

Latest signed release: `app-v1.0.21` (commit af66054), universal plus arm64-v8a, armeabi-v7a, x86_64 APKs. Backend, JVM and emulator CI are green on that commit.

## Needs Victor (cannot be done from CI)
1. Install app-v1.0.21 on the phone and check: moving progress bars on every screen, long-press drag and range selection in both directions, Clear/Export/Copy buttons in the logger, files appearing in Movies/MotionSalt Downscaler and Download/MotionSalt Downscaler, downloads and processing continuing with the screen off.
2. Run one real job in a real Colab runtime with a slow link and compare the first-download speed in the app log with the same link in a browser. This is the only way to find the root cause of the 40 min per GB report. Torrent runs stay behind the Colab-policy acknowledgement.
3. Kill the Colab runtime mid-job and confirm the app says "Session lost" and recovers or reports honestly.
4. Check battery optimisation behaviour on the phone's brand (OEM background killers are untestable in CI).

## Not run (no test exists or CI cannot do it), from reports/NOTIFICATION_TESTS.md
- Tap-to-open on completion notifications.
- UI Automator test of the notification shade (screenshots were taken with screencap).
- Session-service kill and restore on the emulator (logic is unit tested only).
- Dedicated assertion for the notification-permission granted path.
- Real locked-screen rendering of the public notification version.
- Setup, connect, link fetch, torrent metadata, inspection, FFmpeg, subtitle, ZIP and GoFile progress on an emulator (needs a live backend).
- Foreground-service `onTimeout` currently stops the service; a handover to a user-initiated transfer job was not built, and the Android documentation could not be re-checked from the sandbox.

## Known limits and risks
- Colab FAQ disallows torrents, file/media serving and proxies on managed runtimes; the account may be restricted. See docs/FINDINGS.md.
- No before/after benchmark on a real slow source through Colab. Only emulation, a runner-to-CDN probe and a tunnel test exist (docs/PERFORMANCE.md).
- GitHub terms reading in docs/PLATFORM_EVALUATION.md is my interpretation, not legal advice.
- When a segment is split in the phone downloader, a few hundred KB of buffered bytes can be discarded (efficiency only, not correctness).
