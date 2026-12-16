#!/usr/bin/env bash
# Runs inside the emulator step: instrumented tests, then collects shade screenshots even when tests fail.
set -uo pipefail
cd "$(dirname "$0")/../app"
status=0
timeout 25m gradle --no-daemon --console=plain :app:connectedDebugAndroidTest 2>&1 | tee "$RUNNER_TEMP/instr.log" || status=$?
mkdir -p "$RUNNER_TEMP/shots"
for n in progress complete paused offline failed batch; do adb pull "/sdcard/Download/msd-$n.png" "$RUNNER_TEMP/shots/" || true; done
{
  echo "api=$(adb shell getprop ro.build.version.sdk) status=$status"
  for f in app/build/outputs/androidTest-results/connected/debug/*.xml; do cat "$f"; done 2>/dev/null | grep -E '<testsuite |<testcase |<failure|AssertionError|Exception' | head -80
  ls -l "$RUNNER_TEMP/shots"
  grep -E "^e: |FAILED|What went wrong|BUILD" -A3 "$RUNNER_TEMP/instr.log" | head -80
} > "$RUNNER_TEMP/summary.txt"
exit $status
