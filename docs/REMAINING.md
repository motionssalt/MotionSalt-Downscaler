# What is left (2026-12-16)

Latest signed release: `app-v1.0.24` (commit `03f8943`), universal plus arm64-v8a, armeabi-v7a, x86_64 APKs. Backend (233 passed, 1 GPU test skipped as NOT RUN), JVM and emulator CI (10/10) are green on that commit.

## Needs Victor on phone + real Colab T4 session (cannot be done from CI)
1. **Install `app-v1.0.24` on the phone** and open the Colab notebook from GitHub inside the embedded browser:
   - Confirm ISSUE-1/ISSUE-2 fixes: Colab loading bar completes cleanly and Minimize/Show Colab does not reload the page.
   - Check whether Colab automatically selects a GPU (`T4`) from the notebook metadata, or whether `Runtime > Change runtime type > T4 GPU` is still needed under current quota.
2. **In the Colab cell output & app Setup/Diagnostics**:
   - Pair the app and verify `Home` / `Setup` show `Setup not run` before Setup, live step progress (`Detect Python` -> `Detect hardware and GPU` -> `Verify FFmpeg and NVENC` -> `Install missing packages` -> `Verify toolchain` -> `Initialize download engine` -> `Initialize processing engine`), and `Ready` only after completion.
   - Open **Runtime Diagnostics** on `SetupScreen` and verify Python version/path, `libtorrent` version + `(import OK)`, GPU model + free/total VRAM (or `None (CPU)` on CPU runtime), CUDA devices, PyTorch status, FFmpeg version, GPU encoders, and `NVENC test encode: passed` (on GPU).
   - Submit a `.torrent` or magnet link (after policy ack) and confirm **no** false `libtorrent is not installed` error occurs.
   - Run a short video downscale job on a T4 GPU runtime and verify `h264_nvenc` is used (and test CPU fallback if on CPU runtime).
   - Test runtime restart (`Runtime > Restart session`, run cell again, reconnect): confirm the app shows `Restarted, needs verification` with `Verify runtime` and skips reinstalling already-present packages.
   - Kill/disconnect the Colab runtime mid-session and confirm the app shows `Runtime disconnected` with `Reconnect` (or `Session lost` after timeout).
3. **Existing phone-only checks carried forward**:
   - Moving progress bars on every screen, long-press drag & range selection in both directions, Clear/Export/Copy buttons in Activity & Logs, files saved to `Movies/MotionSalt Downscaler` and `Download/MotionSalt Downscaler`, background operation with screen off and OEM battery optimization.
   - Compare one real slow HTTP link in the app log vs a browser to measure real Colab download throughput.

## Not run (no test exists or CI cannot do it)
- `test_real_gpu_nvenc_encodes` (skipped in CI because GitHub runners have no NVIDIA GPU).
- Notification checks from `reports/NOTIFICATION_TESTS.md`: tap-to-open on completion notifications, UI Automator shade test, session-service kill/restore on emulator, notification-permission granted path assertion, locked-screen public notification rendering, live-backend emulator flow, foreground-service `onTimeout` handover.

## Known limits and risks
- Colab FAQ disallows torrents, file/media serving and proxies on managed runtimes; account restriction risk remains (mitigated by explicit acknowledgement + minimal seeding).
- Colab notebook GPU metadata is a request hint; Python code cannot force a T4 if Colab has no GPU capacity.
- GitHub-hosted runners must not be used for personal media downloads/transcoding (`docs/PLATFORM_EVALUATION.md`).
- When a segment is split in the phone downloader, a few hundred KB of buffered bytes can be discarded (efficiency only, not correctness).
