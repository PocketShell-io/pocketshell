#!/usr/bin/env bash
# Run `pnpm build:android:debug` (web bundle + `cap sync` + the Android debug
# APK build) with bounded retry/backoff, streaming the build log.
# Why: in the JS workflows this is the job's FIRST Gradle call, and
# `JS release validation` / `JS full suite` restore no Gradle dependency cache,
# so the buildscript classpath is fetched live from Maven Central on every run.
# Run 50023425697 (main @ 9c839ba0e, green the day before) died here on
# `HTTP 429 Too Many Requests` resolving kotlin-stdlib-2.2.0.pom,
# httpmime-4.5.6.pom, ... before any journey ran; attempt 2 at the same SHA
# passed (issue #3226). The existing guard scripts/ci/prefetch-gradle-deps.sh
# only runs AFTER this step and cannot move above it: Gradle configuration needs
# `cap sync` output (android/capacitor-cordova-android-plugins/, gitignored),
# which this build produces.
# The whole `pnpm build:android:debug` is retried, not just `./android/gradlew`:
# the script stays a drop-in for the bare pnpm command (the one documented CI
# build, package.json), and every attempt then regenerates the full set of
# Gradle inputs (`cap sync` output included) consistently.
# Only dependency-resolution/network failures are retried (the same signature
# class scripts/ci/prefetch-gradle-deps.sh retries); a real compile error fails
# at once. This never turns a failure into a pass: when all attempts fail it
# exits non-zero, naming the rate limit and the unresolved artifacts.
set -uo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
LOG="$(mktemp)"
trap 'rm -f -- "$LOG"' EXIT
ATTEMPTS=5
SIGNATURE="Could not (resolve|GET|HEAD|download)|429|Too Many Requests|Read timed out|Connection reset"
for attempt in $(seq 1 "$ATTEMPTS"); do
  status=0
  (cd "$ROOT_DIR" && pnpm build:android:debug) 2>&1 | tee "$LOG" || status=$?
  if [ "$status" -eq 0 ]; then
    echo "Android debug APK built (attempt $attempt)"
    exit 0
  fi
  echo "Android debug build attempt ${attempt}/${ATTEMPTS} failed:" >&2
  grep -E "$SIGNATURE" "$LOG" | head -5 >&2
  # Only retry network/resolution failures; a real compile error fails at once.
  grep -qE "$SIGNATURE" "$LOG" || exit "$status"
  if [ "$attempt" -lt "$ATTEMPTS" ]; then
    echo "retrying in $((attempt * 20))s (Maven Central rate limit / network)" >&2
    sleep $((attempt * 20))
  fi
done
deps="$(grep -oE "Could not (resolve|download|GET) [^ ]+" "$LOG" | sort -u | head -10 | tr '\n' ';')"
rate="no HTTP 429 seen"
grep -qE "429|Too Many Requests" "$LOG" && rate="HTTP 429 (rate limited by Maven Central) seen"
echo "::error title=Android debug build failed::after ${ATTEMPTS} attempts: ${rate}; unresolved: ${deps:-see log}"
echo "FAIL: could not build the Android debug APK after ${ATTEMPTS} attempts (${rate}). Unresolved: ${deps:-unknown}" >&2
tail -60 "$LOG" >&2
exit 1
