#!/usr/bin/env bash
# Build the jolt tooling (dev loop + agent + framework API) into work/jolt.jar
set -euo pipefail
cd "$(dirname "$0")"
: "${JAVA_HOME:?set JAVA_HOME to a JDK 25 (GraalVM recommended)}"
JAVAC="$JAVA_HOME/bin/javac"; JAR="$JAVA_HOME/bin/jar"
rm -rf work/tool-classes && mkdir -p work/tool-classes
find tool/src -name '*.java' > work/sources.txt
"$JAVAC" -d work/tool-classes @work/sources.txt
"$JAR" cfm work/jolt.jar MANIFEST.MF -C work/tool-classes .
echo "built work/jolt.jar"
