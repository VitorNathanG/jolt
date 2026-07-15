#!/usr/bin/env bash
# Interactive watch mode: edit files under app-src/ and watch them reload.
set -euo pipefail
cd "$(dirname "$0")"
./build.sh
exec "$JAVA_HOME/bin/java" -javaagent:work/jolt.jar -cp work/jolt.jar jolt.DevLoop "${1:-app-src}"
