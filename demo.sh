#!/usr/bin/env bash
# Scripted demo: starts the dev loop on a scratch copy of app-src, then applies
# the four edit steps with pauses, capturing the full log to work/demo.log.
set -euo pipefail
cd "$(dirname "$0")"
./build.sh
SCRATCH=work/demo-src LOG=work/demo.log
rm -rf "$SCRATCH" && mkdir -p "$SCRATCH" && cp -r app-src/. "$SCRATCH"/

"$JAVA_HOME/bin/java" -javaagent:work/jolt.jar -cp work/jolt.jar jolt.DevLoop "$SCRATCH" > "$LOG" 2>&1 &
PID=$!
trap 'kill $PID 2>/dev/null || true' EXIT

sleep 3.0
cp steps/1_service_body/service/Main.java "$SCRATCH/service/Main.java";  sleep 3.0   # tier 1
cp steps/2_service_api/service/Main.java  "$SCRATCH/service/Main.java";  sleep 3.0   # tier 2 partial
cp steps/3_core_change/core/Main.java     "$SCRATCH/core/Main.java";     sleep 3.0   # tier 2 full
cp steps/4_cycle/core/Main.java           "$SCRATCH/core/Main.java";     sleep 3.0   # rejected

kill $PID 2>/dev/null || true; wait $PID 2>/dev/null || true
trap - EXIT
cat "$LOG"
