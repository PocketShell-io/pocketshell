#!/usr/bin/env bash
# Contract test for scripts/ci/build-android-debug.sh (issue #3226): the CI
# debug build retries only a dependency-resolution/network failure signature
# with backoff, never turns a failure into a pass, and is what every
# "Build Android debug APK" step of the three JS workflows runs.
# A stub `pnpm` and a stub `sleep` on PATH drive the wrapper without a
# toolchain and without waiting; the workflow YAML is parsed as text (no PyYAML).
set -euo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)"
WRAPPER="scripts/ci/build-android-debug.sh"
TEST_ITSELF="tests/scripts/ci-build-android-debug-test.sh"
SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/ci-build-android-debug-test.XXXXXX")"
trap 'rm -rf -- "$SCRATCH"' EXIT

BIN="$SCRATCH/bin"
WORKFLOWS="$ROOT_DIR/.github/workflows"
STATUS='' CALLS='' SLEEPS='' OUT=/dev/null
CHECKS=0

# expect <label> <wanted> <got>
expect() {
  if [[ "$2" != "$3" ]]; then
    echo "FAIL: $1: wanted '$2', got '$3'" >&2
    [[ -f "$OUT" ]] && sed 's/^/  | /' "$OUT" >&2
    exit 1
  fi
  CHECKS=$((CHECKS + 1))
  echo "ok: $1"
}

# expect_in_output <label> <needle>: the wrapper's captured output names the needle.
expect_in_output() {
  if ! grep -qF -- "$2" "$OUT"; then
    echo "FAIL: $1: the wrapper output does not contain '$2'" >&2
    sed 's/^/  | /' "$OUT" >&2
    exit 1
  fi
  CHECKS=$((CHECKS + 1))
  echo "ok: $1"
}

mkdir -p "$BIN"

# Stub pnpm: records the invocation, prints the scenario's lines and exits with
# the scenario's status. A scenario is a directory holding one file per expected
# invocation (1, 2, ...): the exit status on the first line, output lines below.
cat > "$BIN/pnpm" <<'EOF'
#!/usr/bin/env bash
set -uo pipefail
count="$(wc -l < "$STUB_CALLS" | tr -d ' ')"
count=$((count + 1))
printf '%s\n' "$count" >> "$STUB_CALLS"
printf 'stub pnpm invocation %s: %s\n' "$count" "$*"
scenario="$STUB_SCENARIO/$count"
if [ ! -f "$scenario" ]; then
  echo "stub pnpm: unexpected invocation $count (no scenario file)" >&2
  exit 99
fi
status="$(head -n 1 "$scenario")"
tail -n +2 "$scenario"
exit "$status"
EOF

# Stub sleep: records its argument and returns at once, so the test never waits.
cat > "$BIN/sleep" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$STUB_SLEEPS"
EOF
chmod +x "$BIN/pnpm" "$BIN/sleep"

# run_wrapper <scenario-dir> <case-name>: runs the wrapper with the stubs on
# PATH. Leaves its exit status in STATUS, the number of pnpm invocations in
# CALLS, the recorded sleep arguments (one per line) in SLEEPS, the captured
# stdout+stderr in $SCRATCH/<case-name>.out (OUT) and the wrapper's own temp
# directory (TMPDIR) in WRAPPER_TMP.
run_wrapper() {
  local calls="$SCRATCH/$2.calls" sleeps="$SCRATCH/$2.sleeps"
  OUT="$SCRATCH/$2.out"
  WRAPPER_TMP="$SCRATCH/$2.tmp"
  mkdir -p "$WRAPPER_TMP"
  : > "$calls"
  : > "$sleeps"
  STATUS=0
  PATH="$BIN:$PATH" TMPDIR="$WRAPPER_TMP" \
    STUB_CALLS="$calls" STUB_SLEEPS="$sleeps" STUB_SCENARIO="$1" \
    "$ROOT_DIR/$WRAPPER" > "$OUT" 2>&1 || STATUS=$?
  CALLS="$(wc -l < "$calls" | tr -d ' ')"
  SLEEPS="$(cat "$sleeps")"
}

# success_attempt <file> <marker>: pnpm succeeds and prints the marker line.
success_attempt() {
  mkdir -p "$(dirname "$1")"
  printf '0\nSTREAM-MARKER %s\nBUILD SUCCESSFUL in 4m 12s\n' "$2" > "$1"
}

# failed_attempt <file> <exit-status> <marker>: stdin is the failing build's output.
failed_attempt() {
  mkdir -p "$(dirname "$1")"
  { printf '%s\nSTREAM-MARKER %s\n' "$2" "$3"; cat; } > "$1"
}

[[ -x "$ROOT_DIR/$WRAPPER" ]] \
  || { echo "FAIL: $WRAPPER is missing or not executable (the retry wrapper is not implemented)" >&2; exit 1; }

# ---- behaviour -------------------------------------------------------------

# a. The captured 429 signature once, then success: one retry after 20s.
S="$SCRATCH/a"
failed_attempt "$S/1" 1 'attempt 1: failing build output must reach the caller' <<'EOF'

> pocketshell@0.6.0 build:android:debug /home/runner/work/pocketshell/pocketshell
> pnpm build:web && pnpm cap:sync && ./android/gradlew -p android assembleDebug

FAILURE: Build failed with an exception.
* What went wrong:
A problem occurred configuring root project 'android'.
> Could not resolve all artifacts for configuration 'classpath'.
   > Could not resolve org.jetbrains.kotlin:kotlin-stdlib:2.2.0.
     > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.2.0/kotlin-stdlib-2.2.0.pom'.
       Received status code 429 from server: Too Many Requests
   > Could not resolve org.apache.httpcomponents:httpmime:4.5.6.
     > Could not GET 'https://repo.maven.apache.org/maven2/org/apache/httpcomponents/httpmime/4.5.6/httpmime-4.5.6.pom'.
       Received status code 429 from server: Too Many Requests
BUILD FAILED in 1m 3s
 ELIFECYCLE  Command failed with exit code 1.
EOF
success_attempt "$S/2" 'attempt 2: succeeding build output must reach the caller'
run_wrapper "$S" a
expect 'a: a 429 then a good build exits 0' 0 "$STATUS"
expect 'a: exactly two pnpm invocations' 2 "${CALLS:-0}"
expect 'a: sleep called once, with 20' 20 "${SLEEPS:-}"
# f. The build log is streamed: each attempt's marker reaches the caller.
expect_in_output 'f: the failing first attempt output is streamed' 'STREAM-MARKER attempt 1: failing build output must reach the caller'
expect_in_output 'f: the successful attempt output is streamed' 'STREAM-MARKER attempt 2: succeeding build output must reach the caller'
expect 'a: the wrapper cleans up its temp log' '' "$(ls -A "$WRAPPER_TMP")"

# b. Success on the first attempt: no retry, no sleep.
S="$SCRATCH/b"
success_attempt "$S/1" 'attempt 1: first-attempt success'
run_wrapper "$S" b
expect 'b: a first-attempt success exits 0' 0 "$STATUS"
expect 'b: exactly one pnpm invocation' 1 "${CALLS:-0}"
expect 'b: sleep is never called' '' "${SLEEPS:-}"

# c. Real build failures (Kotlin compile error, web bundle type error): fail at
#    once after exactly one attempt.
for case in kt ts; do
  S="$SCRATCH/c-$case"
  if [[ "$case" == kt ]]; then
    failed_attempt "$S/1" 1 'real failure' <<'EOF'
e: file.kt: (1, 1): Unresolved reference: foo
BUILD FAILED in 1m 2s
 ELIFECYCLE  Command failed with exit code 1.
EOF
  else
    failed_attempt "$S/1" 2 'real failure' <<'EOF'
src/views/Terminal.vue(12, 5): error TS2322: Type 'string' is not assignable to type 'number'.
 ELIFECYCLE  Command failed with exit code 2.
EOF
  fi
  run_wrapper "$S" "c-$case"
  label='c: a Kotlin compile error'
  status=1
  if [[ "$case" == ts ]]; then label='c: a web bundle type error'; status=2; fi
  expect "$label exits non-zero ($status)" "$status" "$STATUS"
  expect "$label runs exactly one attempt" 1 "${CALLS:-0}"
  expect "$label never sleeps" '' "${SLEEPS:-}"
done

# d. The 429 signature on every attempt: bounded at 5 attempts, exits non-zero
#    and names the rate limit and the unresolved artifacts.
S="$SCRATCH/d"
for attempt in 1 2 3 4 5; do
  failed_attempt "$S/$attempt" 1 "attempt $attempt" <<'EOF'
FAILURE: Build failed with an exception.
A problem occurred configuring root project 'android'.
> Could not resolve all artifacts for configuration 'classpath'.
   > Could not resolve org.jetbrains.kotlin:kotlin-stdlib:2.2.0.
     > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.2.0/kotlin-stdlib-2.2.0.pom'.
       Received status code 429 from server: Too Many Requests
EOF
done
run_wrapper "$S" d
expect 'd: five 429s exit non-zero' 1 "$STATUS"
expect 'd: exactly five pnpm invocations' 5 "${CALLS:-0}"
expect 'd: sleeps 20 40 60 80' '20
40
60
80' "$SLEEPS"
expect_in_output 'd: names the rate limit' 'HTTP 429 (rate limited by Maven Central) seen'
expect_in_output 'd: is a GitHub annotation' '::error title='
expect_in_output 'd: names the unresolved artifact' 'org.jetbrains.kotlin:kotlin-stdlib:2.2.0'
expect 'd: the wrapper cleans up its temp log' '' "$(ls -A "$WRAPPER_TMP")"

# e. Every member of the retry signature class on its own (the class
#    scripts/ci/prefetch-gradle-deps.sh retries) is retried, 429 included.
while IFS='|' read -r member line; do
  S="$SCRATCH/e-$member"
  failed_attempt "$S/1" 1 'network failure' <<< "$line"
  success_attempt "$S/2" 'after retry'
  run_wrapper "$S" "e-$member"
  expect "e: '$member' is retried and the build exits 0" 0 "$STATUS"
  expect "e: '$member' costs exactly two attempts" 2 "${CALLS:-0}"
  expect "e: '$member' backs off 20s" 20 "${SLEEPS:-}"
done <<'EOF'
Could not resolve|> Could not resolve all files for configuration ':app:debugRuntimeClasspath'.
Could not GET|> Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.2.0/kotlin-stdlib-2.2.0.pom'.
Could not HEAD|> Could not HEAD 'https://repo.maven.apache.org/maven2/org/apache/httpcomponents/httpmime/4.5.6/httpmime-4.5.6.pom'.
Could not download|> Could not download httpmime-4.5.6.jar (org.apache.httpcomponents:httpmime:4.5.6)
429|Received status code 429 from server: Service Unavailable
Too Many Requests|Received status code 403 from server: Too Many Requests
Read timed out|java.net.SocketTimeoutException: Read timed out
Connection reset|java.io.IOException: Connection reset
EOF

# ---- wiring ----------------------------------------------------------------
OUT=/dev/null
# split_steps <workflow> <out-dir>: writes every named step block (its `- name:`
# line up to the next `- name:` line) to <out-dir>/1, <out-dir>/2, ... in file order.
split_steps() {
  awk -v out="$2" '
    function flush() { if (keep) { printf "%s", buffer > (out "/" ++n); close(out "/" n) }; keep = 0; buffer = "" }
    /^ *- name: / { flush(); keep = 1 }
    { if (keep) buffer = buffer $0 "\n" }
    END { flush() }
  ' "$1"
}

# check_workflow <workflow> <expected "Build Android debug APK" steps> <expected script-test list steps (0 or 1)>
check_workflow() {
  local workflow="$1" want_build="$2" want_list="$3"
  local file="$WORKFLOWS/$workflow" dir step build=0 lists=0 bare first_run
  dir="$SCRATCH/steps-$workflow"
  [[ -f "$file" ]] || { echo "FAIL: $workflow: workflow file not found" >&2; exit 1; }
  mkdir -p "$dir"
  split_steps "$file" "$dir"
  expect "$workflow: has named steps" yes "$([[ -e "$dir/1" ]] && echo yes || echo no)"
  for step in "$dir"/*; do
    if head -n 1 "$step" | grep -q -- '- name: Build Android debug APK'; then
      build=$((build + 1))
      # Every "Build Android debug APK" step runs the retry wrapper, and does
      # so unconditionally: no `if:`, no continue-on-error, no env knob.
      first_run="$(sed -n '/^ *run: /{s/^ *run: *//;p;q;}' "$step")"
      expect "$workflow: 'Build Android debug APK' step #$build runs the retry wrapper" "$WRAPPER" "$first_run"
      expect "$workflow: 'Build Android debug APK' step #$build has no if/continue-on-error/env/with key" '' \
        "$(grep -E '^ *(if|continue-on-error|env|with):' "$step" || true)"
    fi
    # The script-test list step is the `run: |` list that runs the port-lock test;
    # the two workflows that have one must run this test in it.
    if grep -qx '[[:space:]]*tests/scripts/js-fixture-port-lock-test.sh[[:space:]]*' "$step"; then
      lists=$((lists + 1))
      expect "$workflow: the script-test list step runs this test" yes \
        "$(grep -qx "[[:space:]]*${TEST_ITSELF}[[:space:]]*" "$step" && echo yes || echo no)"
    fi
  done
  # Pinned step counts: a renamed or removed step must fail here, not slip past the check.
  expect "$workflow: number of 'Build Android debug APK' steps" "$want_build" "$build"
  expect "$workflow: number of script-test list steps" "$want_list" "$lists"
  # Nothing in the workflow runs the bare pnpm build (comment lines excluded).
  bare="$(grep -n 'pnpm build:android:debug' "$file" | grep -v '^[0-9]*:[[:space:]]*#' || true)"
  expect "$workflow: nothing runs 'pnpm build:android:debug' bare" '' "$bare"
}

check_workflow js-release-validation.yml 1 0
check_workflow js-full-suite.yml 1 1
check_workflow js-first-rewrite.yml 2 1

# The required check "JS checks and Android debug APK" is an aggregator with no
# script-test list of its own (its only build-less steps verify group verdicts),
# so the test must gate it through the job it requires: the job holding the
# script-test list has to be in the aggregator's `needs`, and the aggregator
# must fail unless that job succeeded.
# job_id_at <workflow> <line>: the id of the job (`^  <id>:$` header) holding the line.
job_id_at() {
  awk -v n="$2" '
    /^  [A-Za-z0-9_-]+:$/ { id = $0; sub(/^  /, "", id); sub(/:$/, "", id) }
    NR == n { print id; exit }
  ' "$1"
}
# job_text <workflow> <job id>: the job's lines, from its header to the next job header.
job_text() {
  awk -v want="$2" '
    /^  [A-Za-z0-9_-]+:$/ { if (keep) exit; id = $0; sub(/^  /, "", id); sub(/:$/, "", id); keep = (id == want) }
    keep { print }
  ' "$1"
}
file="$WORKFLOWS/js-first-rewrite.yml"
name_lines="$(grep -n '^    name: JS checks and Android debug APK$' "$file" | cut -d: -f1)"
expect 'js-first-rewrite.yml: exactly one job is named JS checks and Android debug APK' 1 "$(printf '%s\n' "$name_lines" | grep -c .)"
required_job="$(job_id_at "$file" "$name_lines")"
list_job="$(job_id_at "$file" "$(grep -n 'tests/scripts/js-fixture-port-lock-test.sh' "$file" | cut -d: -f1)")"
text="$(job_text "$file" "$required_job")"
needs=no
for id in $(printf '%s\n' "$text" | sed -n 's/^    needs: \[\(.*\)\]$/\1/p' | tr ',' ' '); do
  [[ "$id" == "$list_job" ]] && needs=yes
done
expect "js-first-rewrite.yml: the required job needs '$list_job', the job that runs this test" yes "$needs"
expect "js-first-rewrite.yml: the required job fails unless '$list_job' succeeded" yes \
  "$(printf '%s\n' "$text" | grep -q "needs\.${list_job}\.result" && printf '%s\n' "$text" | grep -q '= success' && echo yes || echo no)"

echo "PASS: CI Android debug build retry wrapper contract ($CHECKS checks)"
