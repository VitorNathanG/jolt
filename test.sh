#!/usr/bin/env bash
# Runs the scripted demo and asserts the reload-semantics guarantees hold.
set -uo pipefail
cd "$(dirname "$0")"

./demo.sh > /dev/null
LOG=work/demo.log
FAIL=0

pass() { echo "PASS  $1"; }
fail() { echo "FAIL  $1"; FAIL=1; }
check() { if eval "$1" > /dev/null 2>&1; then pass "$2"; else fail "$2"; fi; }

id_of()   { sed -E "s/.*$2@([0-9a-f]{4}).*/\1/" <<< "$1"; }
tick_of() { sed -E 's/.*tick#([0-9]+).*/\1/'     <<< "$1"; }

# ---- baseline -------------------------------------------------------------
check "grep -q '(greeter v1) tick#1 ' $LOG"                       "app boots and ticks from #1 on v1 code"
check "grep -q 'module DAG' $LOG && grep -q 'initial build complete' $LOG" "DAG computed and initial topological build succeeds"

LAST_V1=$(grep 'greeter v1' "$LOG" | tail -1)
FIRST_V2=$(grep 'greeter v2' "$LOG" | head -1)
FIRST_V3=$(grep 'greeter v3' "$LOG" | head -1)

# ---- tier 1: body-only hot swap -------------------------------------------
check "grep -q 'tier 1: hot-swapped \[service.Main\]' $LOG"       "tier 1 classified: body-only edit hot-swapped in place"
check "[ -n \"$FIRST_V2\" ]"                                       "v2 behavior visible after hot swap"
check "[ \"$(id_of \"$LAST_V1\" svc)\" = \"$(id_of \"$FIRST_V2\" svc)\" ]" "tier 1: service INSTANCE survived (same svc@id before/after)"
check "[ \"$(tick_of \"$FIRST_V2\")\" -gt \"$(tick_of \"$LAST_V1\")\" ]"   "tier 1: counter kept counting (no state dropped anywhere)"

# ---- tier 2 partial: API change in the middle layer ------------------------
LAST_V2=$(grep 'greeter v2' "$LOG" | tail -1)
check "grep -q 'tier 2: API change in \[service\]' $LOG"          "tier 2 classified: API change detected in service"
check "grep -q 'dropped=\[service, app\]' $LOG"                   "tier 2: exactly the changed module + its dependents dropped"
check "grep -q 'preserved=\[core\]' $LOG"                          "tier 2: layers below the change preserved"
check "[ \"$(id_of \"$LAST_V2\" svc)\" != \"$(id_of \"$FIRST_V3\" svc)\" ]" "tier 2: service instance replaced (new svc@id)"
check "[ \"$(id_of \"$LAST_V2\" core)\" = \"$(id_of \"$FIRST_V3\" core)\" ]" "tier 2: core instance SURVIVED (same core@id)"
check "[ \"$(tick_of \"$FIRST_V3\")\" -gt \"$(tick_of \"$LAST_V2\")\" ]"    "tier 2: core's counter state survived the partial drop"

# ---- tier 2 full: API change at the bottom of the DAG ----------------------
check "grep -q 'dropped=\[core, service, app\]' $LOG"             "core edit: full transitive drop (everything depends on core)"
RESET_LINE=$(grep 'greeter v3' "$LOG" | awk '/tick#1 /{print; exit}')
check "[ -n \"$RESET_LINE\" ]"                                     "core edit: counter RESET to #1 (bottom-layer state dropped)"
check "[ \"$(id_of \"$FIRST_V3\" core)\" != \"$(id_of \"$RESET_LINE\" core)\" ]" "core edit: core instance replaced (new core@id)"

# ---- cycle rejection --------------------------------------------------------
check "grep -q 'dependency cycle' $LOG"                            "import cycle detected and named"
check "grep -q 'reload rejected, previous code keeps running' $LOG" "cyclic edit rejected without touching the running app"
CYCLE_LN=$(grep -n 'dependency cycle' "$LOG" | head -1 | cut -d: -f1)
check "tail -n +$((CYCLE_LN + 1)) $LOG | grep -q 'greeter v3'"     "app still ticking old code after rejected reload"

# ---- hygiene ----------------------------------------------------------------
check "! grep -q 'ERROR during reload' $LOG"                       "no unexpected reload errors"
check "! grep -q 'tick failed' $LOG"                               "no tick failures"

echo
if [ "$FAIL" -eq 0 ]; then echo "ALL TESTS PASSED"; else echo "TESTS FAILED"; exit 1; fi
