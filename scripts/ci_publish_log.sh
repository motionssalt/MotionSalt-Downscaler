#!/usr/bin/env bash
# Publishes a text log from a CI run to the orphan branch `ci-logs` so it can be read through
# raw.githubusercontent.com (the build sandbox cannot reach the Actions log blob host).
# Usage: scripts/ci_publish_log.sh <name> <file>. Needs GITHUB_TOKEN and contents: write. Never include secrets in the file.
set -euo pipefail
name="$1"; file="$2"
tmp=$(mktemp -d)
git clone --quiet --depth 1 --branch ci-logs "https://x-access-token:${GITHUB_TOKEN}@github.com/${GITHUB_REPOSITORY}.git" "$tmp" 2>/dev/null || {
  git init --quiet "$tmp"; git -C "$tmp" checkout --quiet -b ci-logs
  git -C "$tmp" remote add origin "https://x-access-token:${GITHUB_TOKEN}@github.com/${GITHUB_REPOSITORY}.git"; }
mkdir -p "$tmp/logs"
tail -c 120000 "$file" > "$tmp/logs/${name}.txt"
git -C "$tmp" config user.name "ci"; git -C "$tmp" config user.email "ci@users.noreply.github.com"
git -C "$tmp" add -A; git -C "$tmp" commit --quiet -m "log ${name} run ${GITHUB_RUN_ID}" || true
git -C "$tmp" push --quiet origin ci-logs || { git -C "$tmp" pull --quiet --rebase origin ci-logs && git -C "$tmp" push --quiet origin ci-logs; } || true
