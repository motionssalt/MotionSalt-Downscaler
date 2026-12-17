#!/usr/bin/env bash
# Runs the connected tests inside the emulator-runner and publishes the log (with logcat) to ci-logs.
cd "$GITHUB_WORKSPACE/app"
log="$RUNNER_TEMP/instrumented.log"
status=0
gradle --no-daemon --console=plain :app:connectedDebugAndroidTest 2>&1 | tee "$log" || status=$?
{ echo "=== logcat (msd / AndroidRuntime / test) ==="; adb logcat -d -t 4000 | grep -E "AndroidRuntime|FATAL|motionsalt|TestRunner|NotificationInstrumented|ForegroundService|JobScheduler" | tail -250; } >> "$log" 2>&1 || true
find . -path '*androidTest-results*' -name '*.xml' -exec sh -c 'echo "=== $1"; head -c 6000 "$1"' _ {} \; >> "$log" 2>&1 || true
cd "$GITHUB_WORKSPACE"
scripts/ci_publish_log.sh "instrumented-api${API_LEVEL}-$GITHUB_RUN_ID" "$log" || true
exit $status
