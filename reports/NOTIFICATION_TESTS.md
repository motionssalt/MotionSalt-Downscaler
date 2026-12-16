# Notification tests (Q9 audit)

Status key: PASSED = executed in CI with the result shown. PARTIAL = covered only in part (what is missing is stated). NOT RUN = no test exists yet. Nothing here is marked PASSED without a CI log behind it.

## Environment
- GitHub Actions, ubuntu-24.04, Temurin 17, Gradle 9.7.1, AGP 9.4.1, Kotlin 2.4.0, compileSdk 37.1, minSdk 26.
- Emulator: API 34, x86_64, google_apis (reactivecircus/android-emulator-runner), script `scripts/emulator_tests.sh`.
- Evidence (run 49725868397 instrumented, 49725868441 build+JVM tests, 49725868396 backend), commit 4b56279. Logs are on branch `ci-logs` (`logs/instr-*.txt`, `logs/android-tests-*.txt`). Screenshots: `ci-logs:shots/msd-{progress,paused,offline,failed,complete,batch}.png`.

## JVM unit tests (pure notification logic) - PASSED
`DlNotificationsTest` (16 tests) covers: determinate percent/speed/ETA/connections; unknown total gives an indeterminate bar and no invented percent; ETA omitted when not computable; Paused / Waiting for network / Reconnecting as honest states with the right buttons; no Pause button when the server cannot resume; lock-screen public version has the operation only and no file name; completion (size, time, verification, Results channel); plain-language failure with Retry and no traceback; cancelled has no bar; batch summary only when all are finished, with failure counts; grouping key; redaction of secrets in names and log lines; throttle (one per second, skips unchanged, state changes never delayed, held update delivered later, terminal states bypass, one slot per job).
`AlertPlannerQ9Test` / `AlertsTest`: metadata ready/failed announced once, cancelled job, low disk, setup done / job done / job failed once each.
Build and unit-test job 49725868441: BUILD SUCCESSFUL.

## Emulator tests (`DownloadNotificationTest`, API 34) - 10/10 PASSED, 0 failures
a permission denied still downloads; b progress then completion; c pause and resume from notification actions; d network loss then recovery; e service stopped then restored; f failure offers Retry; g cancel removes progress and partial file; h keeps downloading with app in background; i channels separate, progress channel quiet; j batch gets one summary. Notifications were read back through the NotificationManager active-notification list against a local range-capable test server.

## Backend
`backend-tests` run 49725868396: 206 passed.

## Definition-of-done audit
| Item | Result |
|---|---|
| Phone downloader: progress, completion, failure, Pause/Resume/Cancel | PASSED (emulator c, b, f, g) |
| Honest Paused / Waiting for network / Reconnecting | PASSED (JVM + emulator d) |
| Batch summary, channels, throttling, lock-screen privacy | PASSED (JVM; emulator i, j). Lock-screen rendering on a real locked screen: NOT RUN (only the public-version content is unit tested) |
| Notification survives service kill and restart | PASSED for the downloader (emulator e). Session service: PARTIAL, state-restore logic unit tested, no emulator kill test |
| Permission denied path | PASSED (emulator a). Permission granted path: PARTIAL, all other emulator tests run with it granted but no dedicated assertion |
| Tap action opens file or folder | NOT RUN |
| UI Automator on the notification shade | NOT RUN; screenshots were captured with screencap instead |
| Session/processing notifications (setup, connect, link fetch, torrent metadata, inspection, FFmpeg, subtitles, packaging, GoFile) on emulator | NOT RUN. Planner logic is unit tested; there is no emulator Colab, so real backend-driven progress cannot be exercised in CI |
| Lost Colab runtime reported as "Session lost" | PARTIAL, JVM-tested (`LossVerdict`, alerts); not run against a real killed Colab |
| Foreground service type and timeouts | See below |

## Foreground service type and timeouts (finding and decision)
Both services declare `foregroundServiceType="specialUse"`. Android 15 imposes a time limit on `dataSync` and `mediaProcessing` foreground services, not on `specialUse`, so the session is not timed out by that rule. `SessionService.onTimeout` exists as a defensive handler and currently stops the service cleanly (it does not hand over to a user-initiated data-transfer job). I could not confirm current Android documentation for this from the sandbox, so this reading comes from my knowledge and is UNVERIFIED. Remaining risk: Google Play policy review of `specialUse` is irrelevant here (APKs come from GitHub Releases).

## Remaining limitations
Everything marked NOT RUN or PARTIAL above. Real-device behaviour (OEM battery killers on Android phones) is untested; Victor must check that on his phone.
