#!/usr/bin/env bash
# Runs the live HTTP demo and verifies behavior, state durability, and availability.
set -uo pipefail
cd "$(dirname "$0")"

./demo.sh > /dev/null
LOG=work/demo.log
FAIL=0

pass() { echo "PASS  $1"; }
fail() { echo "FAIL  $1"; FAIL=1; }
check() { if eval "$1" > /dev/null 2>&1; then pass "$2"; else fail "$2"; fi; }
line() { grep "^\[http\] $1 " "$LOG" | tail -1; }
num() { sed -E "s/.*\"$2\":([0-9]+).*/\1/" <<< "$1"; }
id() { sed -E "s/.*\"$2\":\"([0-9a-f]{4})\".*/\1/" <<< "$1"; }

B1=$(line baseline-1)
B2=$(line baseline-2)
T1=$(line tier1)
T2=$(line tier2)
RESET=$(line state-reset)
CYCLE=$(line cycle-survives)

check "grep -q 'HTTP ready at http://127.0.0.1:' '$LOG'" "stable HTTP listener starts"
check "grep -q 'initial build complete' '$LOG'" "initial DAG build succeeds"
check 'grep -q "\"version\":\"v1\"" <<< "$B1"' "baseline endpoint serves v1 rules"
check '[ "$(num "$B2" requests)" = 2 ] && [ "$(num "$B2" score)" = 2 ]' "state store accumulates HTTP request state"

check "grep -Fq 'tier 1: hot-swapped [greeting.GreetingService]' '$LOG'" "body edit takes Tier 1"
check 'grep -q "\"version\":\"v2\"" <<< "$T1" && [ "$(num "$T1" score)" = 7 ]' "hot-swapped +5 rule runs immediately"
check '[ "$(id "$B2" web)" = "$(id "$T1" web)" ] && [ "$(id "$B2" greeting)" = "$(id "$T1" greeting)" ] && [ "$(id "$B2" state)" = "$(id "$T1" state)" ]' "Tier 1 preserves every instance"

check "grep -Fq 'dropped=[greeting, web]' '$LOG'" "greeting API edit rebuilds upper layers"
check 'grep -q "\"version\":\"v3-api\"" <<< "$T2" && [ "$(num "$T2" score)" = 17 ]' "new greeting API and +10 rule are live"
check '[ "$(id "$T1" state)" = "$(id "$T2" state)" ]' "greeting API edit preserves durable state"
check '[ "$(id "$T1" greeting)" != "$(id "$T2" greeting)" ] && [ "$(id "$T1" web)" != "$(id "$T2" web)" ]' "greeting and web instances are replaced"

check "grep -Fq 'dropped=[state, greeting, web]' '$LOG'" "state API edit rebuilds the full DAG"
check '[ "$(num "$RESET" requests)" = 1 ] && [ "$(num "$RESET" score)" = 10 ]' "state rebuild visibly resets durable state"
check '[ "$(id "$T2" state)" != "$(id "$RESET" state)" ]' "state instance is replaced"

check "grep -q 'dependency cycle:' '$LOG'" "dependency cycle is rejected"
check '[ "$(num "$CYCLE" requests)" = 2 ] && [ "$(id "$RESET" state)" = "$(id "$CYCLE" state)" ]' "old HTTP code and state keep serving after rejection"
check "[ ! -s work/http-failures.log ]" "health traffic has zero failures across reloads"
check "grep -q 'profile: tier-1' '$LOG' && grep -q 'profile: tier-2' '$LOG'" "reload phase profiles are emitted"
check "! grep -q 'HTTP request failed' '$LOG' && ! grep -q 'ERROR during reload' '$LOG'" "no unexpected runtime errors"

echo
if [ "$FAIL" -eq 0 ]; then echo "ALL TESTS PASSED"; else echo "TESTS FAILED"; exit 1; fi
