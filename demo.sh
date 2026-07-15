#!/usr/bin/env bash
# Live HTTP demo: keeps one listener serving traffic while applying all reload tiers.
set -euo pipefail
cd "$(dirname "$0")"
./build.sh

SCRATCH=work/demo-src
LOG=work/demo.log
HTTP_LOG=work/http-demo.log
FAILURES=work/http-failures.log
PORT="${JOLT_HTTP_PORT:-$((20000 + $$ % 20000))}"
BASE="http://127.0.0.1:$PORT"
rm -rf "$SCRATCH"
mkdir -p "$SCRATCH"
cp -r app-src/. "$SCRATCH"/
: > "$HTTP_LOG"
: > "$FAILURES"

JOLT_HTTP_PORT="$PORT" "$JAVA_HOME/bin/java" -javaagent:work/jolt.jar -cp work/jolt.jar \
  jolt.DevLoop "$SCRATCH" > "$LOG" 2>&1 &
PID=$!
LOAD_PID=
trap 'test -n "$LOAD_PID" && kill "$LOAD_PID" 2>/dev/null || true; kill "$PID" 2>/dev/null || true' EXIT

wait_http() {
  for _ in $(seq 1 300); do
    curl -fsS --max-time 1 "$BASE/health" > /dev/null 2>&1 && return
    sleep 0.01
  done
  echo "HTTP server did not become ready" >&2
  return 1
}

wait_log() {
  local text=$1
  for _ in $(seq 1 500); do
    grep -Fq "$text" "$LOG" && return
    sleep 0.01
  done
  echo "timed out waiting for log: $text" >&2
  return 1
}

request() {
  local label=$1 path=$2 body
  body=$(curl -fsS --max-time 2 "$BASE$path")
  printf '[http] %s %s\n' "$label" "$body" >> "$HTTP_LOG"
}

wait_http
curl -fsS "$BASE/" | grep -q 'JOLT/HTTP'
request baseline-1 '/api/greet?name=Ada'
request baseline-2 '/api/greet?name=Ada'

# Keep probing the same socket throughout every reload.
(
  for _ in $(seq 1 200); do
    curl -fsS --max-time 1 "$BASE/health" > /dev/null 2>&1 || printf 'request failed\n' >> "$FAILURES"
    sleep 0.01
  done
) &
LOAD_PID=$!

cp steps/1_service_body/service/Main.java "$SCRATCH/service/Main.java"
wait_log 'tier 1: hot-swapped [service.Main]'
request tier1 '/api/greet?name=Ada'

cp steps/2_service_api/service/Main.java "$SCRATCH/service/Main.java"
wait_log 'tier 2: API change in [service]'
request tier2 '/api/greet?name=Ada'

cp steps/3_core_change/core/Main.java "$SCRATCH/core/Main.java"
wait_log 'dropped=[core, service, app]'
request core-reset '/api/greet?name=Ada'

cp steps/4_cycle/core/Main.java "$SCRATCH/core/Main.java"
wait_log 'dependency cycle:'
request cycle-survives '/api/greet?name=Ada'

wait "$LOAD_PID"
LOAD_PID=
kill "$PID" 2>/dev/null || true
wait "$PID" 2>/dev/null || true
trap - EXIT

cat "$HTTP_LOG" >> "$LOG"
cat "$LOG"
