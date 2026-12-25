SHELL := /bin/bash
.SHELLFLAGS := -eu -o pipefail -c

SOURCE ?= examples/visitors
RELEASE ?= work/release/app.jar
TESTS ?= examples/visitors-tests
# Names of modules, classes or tests that run, or nothing for all.
ONLY ?=
# Not empty to run unchanged tests too.
ALL ?=
# How many modules can run at the same time, or nothing for the default.
JOBS ?=
# Seconds after which a process without a report is ended, or nothing for the default.
SILENCE ?=

.PHONY: all build run release app-test demo run-demo unit test clean check-java compile check-boundaries

JUNIT_VERSION := 6.1.3
JUNIT_SHA256 := e62b96ac475dbcde8599ea905d088f65d90778f86e259b856a49fa5c4ea256ec
JUNIT_NAME := junit-platform-console-standalone
JUNIT_JAR := work/lib/$(JUNIT_NAME)-$(JUNIT_VERSION).jar
JUNIT_URL := https://repo1.maven.org/maven2/org/junit/platform/$(JUNIT_NAME)/$(JUNIT_VERSION)/$(notdir $(JUNIT_JAR))

# Allowed dependencies between framework packages, as from:to.
PACKAGE_EDGES := \
  jolt:jolt.config jolt:jolt.http jolt:jolt.library jolt:jolt.lifecycle jolt:jolt.release jolt:jolt.reload jolt:jolt.runtime jolt:jolt.source jolt:jolt.spi jolt:jolt.test jolt:jolt.testing jolt:jolt.web jolt:jolt.web.runtime \
  jolt.compile:jolt.model jolt.compile:jolt.source jolt.compile:jolt.wiring \
  jolt.config:jolt.spi \
  jolt.http:jolt.config jolt.http:jolt.web \
  jolt.library:jolt.source \
  jolt.launch:jolt.config jolt.launch:jolt.http jolt.launch:jolt.lifecycle jolt.launch:jolt.spi jolt.launch:jolt.web jolt.launch:jolt.web.runtime \
  jolt.launch:jolt.web.spi \
  jolt.release:jolt.compile jolt.release:jolt.launch jolt.release:jolt.library jolt.release:jolt.model jolt.release:jolt.source \
  jolt.release:jolt.spi \
  jolt.reload:jolt.compile jolt.reload:jolt.config jolt.reload:jolt.library jolt.reload:jolt.lifecycle jolt.reload:jolt.model jolt.reload:jolt.runtime jolt.reload:jolt.source \
  jolt.reload:jolt.spi \
  jolt.runtime:jolt.compile jolt.runtime:jolt.model jolt.runtime:jolt.spi \
  jolt.test:jolt.config jolt.test:jolt.json jolt.test:jolt.lifecycle jolt.test:jolt.spi \
  jolt.testing:jolt.compile jolt.testing:jolt.library jolt.testing:jolt.model jolt.testing:jolt.release jolt.testing:jolt.source jolt.testing:jolt.test \
  jolt.testing:jolt.wiring \
  jolt.web.runtime:jolt.config jolt.web.runtime:jolt.json jolt.web.runtime:jolt.spi jolt.web.runtime:jolt.web jolt.web.runtime:jolt.web.spi \
  jolt.web.spi:jolt.json jolt.web.spi:jolt.spi jolt.web.spi:jolt.web \
  jolt.wiring:jolt.api jolt.wiring:jolt.cache jolt.wiring:jolt.config jolt.wiring:jolt.json jolt.wiring:jolt.model jolt.wiring:jolt.source jolt.wiring:jolt.spi jolt.wiring:jolt.test jolt.wiring:jolt.web \
  jolt.wiring:jolt.web.spi

all: build

check-java:
	@test -n "$(JAVA_HOME)" || { echo "set JAVA_HOME to a JDK 25 (GraalVM recommended)" >&2; exit 1; }
	@test -x "$(JAVA_HOME)/bin/javac" || { echo "JAVA_HOME does not contain bin/javac: $(JAVA_HOME)" >&2; exit 1; }
	@test -x "$(JAVA_HOME)/bin/java" || { echo "JAVA_HOME does not contain bin/java: $(JAVA_HOME)" >&2; exit 1; }
	@test -x "$(JAVA_HOME)/bin/jar" || { echo "JAVA_HOME does not contain bin/jar: $(JAVA_HOME)" >&2; exit 1; }
	@test -x "$(JAVA_HOME)/bin/jdeps" || { echo "JAVA_HOME does not contain bin/jdeps: $(JAVA_HOME)" >&2; exit 1; }
	@VERSION=$$("$(JAVA_HOME)/bin/javac" -version 2>&1 | grep '^javac ') || true; \
	[[ "$$VERSION" =~ ^javac\ 25([^0-9]|$$) ]] || { \
	  echo "Jolt needs JDK 25, but JAVA_HOME contains $${VERSION:-an unknown version}: $(JAVA_HOME)" >&2; exit 1; }

compile: check-java
	@rm -rf work/tool-classes
	@mkdir -p work/tool-classes
	@find src -name '*.java' > work/sources.txt
	@"$(JAVA_HOME)/bin/javac" -d work/tool-classes @work/sources.txt

# Reject framework package dependencies missing from PACKAGE_EDGES.
check-boundaries: compile
	@"$(JAVA_HOME)/bin/jdeps" -verbose:package -filter:none work/tool-classes > work/package-deps.txt
	@awk -v allowed="$(PACKAGE_EDGES)" ' \
	  BEGIN { count = split(allowed, edges, " "); for (i = 1; i <= count; i++) permitted[edges[i]] = 1 } \
	  $$1 ~ /^jolt(\.|$$)/ && $$2 == "->" && $$3 ~ /^jolt(\.|$$)/ { \
	    seen++; edge = $$1 ":" $$3; \
	    if ($$1 != $$3 && !(edge in permitted)) { print "forbidden package dependency: " $$1 " -> " $$3 > "/dev/stderr"; failed = 1 } \
	  } \
	  END { if (!seen) { print "no framework package dependencies found" > "/dev/stderr"; exit 1 } exit failed }' \
	  work/package-deps.txt

# Build the dev loop, agent, and framework API into work/jolt.jar. With the fixed
# date, equal content gives equal bytes.
build: check-boundaries
	@"$(JAVA_HOME)/bin/jar" --create --file=work/jolt.jar --manifest=MANIFEST.MF --date=2000-01-01T00:00:00Z -C work/tool-classes .
	@echo "built work/jolt.jar"

# Watch SOURCE and reload it in the running JVM.
run: build
	@exec "$(JAVA_HOME)/bin/java" -javaagent:work/jolt.jar -cp work/jolt.jar jolt.DevLoop "$(SOURCE)"

# Build SOURCE into the executable JAR RELEASE.
release: build
	@"$(JAVA_HOME)/bin/java" -cp work/jolt.jar jolt.Release "$(SOURCE)" "$(RELEASE)"
	@echo "built $(RELEASE)"

# Run the tests in TESTS of the application in SOURCE, as far as something
# changed. They use a copy of the JAR, because another build can replace the
# original meanwhile. Its name has the checksum of the copy itself. A command that
# still runs keeps an earlier copy open, so its file can be deleted.
app-test: build
	@set -euo pipefail; \
	mkdir -p work/tests; \
	COPY="work/tests/copy-$$$$"; \
	cp work/jolt.jar "$$COPY"; \
	JAR="work/tests/jolt-$$(cksum < "$$COPY" | tr ' ' '-').jar"; \
	mv "$$COPY" "$$JAR"; \
	find work/tests -maxdepth 1 -name 'jolt-*.jar' ! -path "$$JAR" -delete; \
	exec "$(JAVA_HOME)/bin/java" -cp "$$JAR" jolt.Tests $(if $(ALL),--all) $(if $(JOBS),--jobs=$(JOBS)) \
	  $(if $(SILENCE),--silence=$(SILENCE)) "$(SOURCE)" "$(TESTS)" $(ONLY)

# Whether the log reports matching sources after the bootstrap failure. The first
# signal at startup logs the same line, so the position matters.
RECOVERED := awk '/intentional bootstrap failure/ { failed = 1 } \
  failed && /sources match the running application/ { found = 1 } END { exit !found }'

demo: run-demo
	@cat work/demo.log

# Exercise every reload tier while continuously probing one HTTP listener.
run-demo: build
	@set -euo pipefail; \
	SCRATCH=work/demo-src; \
	LOG=work/demo.log; \
	HTTP_LOG=work/http-demo.log; \
	FAILURES=work/http-failures.log; \
	PORT="$${JOLT_HTTP_PORT:-$$((20000 + $$$$ % 12000))}"; \
	BASE="http://127.0.0.1:$$PORT"; \
	rm -rf "$$SCRATCH"; \
	mkdir -p "$$SCRATCH"; \
	cp -r examples/visitors/. "$$SCRATCH"/; \
	: > "$$HTTP_LOG"; \
	: > "$$FAILURES"; \
	echo '# The demo has no settings.' > work/demo.properties; \
	JOLT_CONFIG=work/demo.properties JOLT_HTTP_ADDRESS=127.0.0.1 JOLT_HTTP_PORT="$$PORT" "$(JAVA_HOME)/bin/java" -javaagent:work/jolt.jar -cp work/jolt.jar \
	  jolt.DevLoop "$$SCRATCH" > "$$LOG" 2>&1 & \
	PID=$$!; \
	LOAD_PID=; \
	trap 'test -n "$$LOAD_PID" && kill "$$LOAD_PID" 2>/dev/null || true; kill "$$PID" 2>/dev/null || true' EXIT; \
	wait_http() { \
	  for _ in $$(seq 1 300); do \
	    curl -fsS --max-time 1 "$$BASE/health" > /dev/null 2>&1 && return; \
	    sleep 0.01; \
	  done; \
	  echo "HTTP server did not become ready" >&2; \
	  return 1; \
	}; \
	wait_log() { \
	  local text=$$1; \
	  for _ in $$(seq 1 500); do \
	    grep -Fq "$$text" "$$LOG" && return; \
	    sleep 0.01; \
	  done; \
	  echo "timed out waiting for log: $$text" >&2; \
	  return 1; \
	}; \
	request() { \
	  local label=$$1 path=$$2 body; \
	  body=$$(curl -fsS --max-time 2 "$$BASE$$path"); \
	  printf '[http] %s %s\n' "$$label" "$$body" >> "$$HTTP_LOG"; \
	}; \
	case_request() { \
	  local label=$$1 method=$$2 path=$$3 content_type=$$4 accept=$$5 data=$$6; \
	  local headers=work/http-case-headers.tmp body_file=work/http-case-body.tmp code allow echo_headers body; \
	  code=$$(curl -sS --max-time 2 -X "$$method" -H "Content-Type: $$content_type" -H "Accept: $$accept" \
	    --data "$$data" -D "$$headers" -o "$$body_file" -w '%{http_code}' "$$BASE$$path"); \
	  allow=$$(tr -d '\r' < "$$headers" | sed -n -E 's/^[Aa][Ll][Ll][Oo][Ww]:[[:space:]]*//p'); \
	  allow=$${allow// /}; \
	  echo_headers=$$(grep -ic '^X-Jolt-Echo:' "$$headers" || true); \
	  body=$$(<"$$body_file"); \
	  printf '[case] %s status=%s allow=%s echo_headers=%s body=%s\n' \
	    "$$label" "$$code" "$$allow" "$$echo_headers" "$$body" >> "$$HTTP_LOG"; \
	}; \
	wait_http; \
	curl -fsS "$$BASE/" | grep -q 'JOLT/HTTP'; \
	case_request unsupported-type POST /api/echo text/plain application/json '{"message":"Ada"}'; \
	case_request not-acceptable POST /api/echo application/json text/plain '{"message":"Ada"}'; \
	case_request rejected-specific POST /api/echo application/json 'application/json;q=0, */*;q=1' '{"message":"Ada"}'; \
	case_request malformed-body POST /api/echo application/json application/json 'not-json'; \
	case_request method-not-allowed GET /api/echo-alias application/json application/json ''; \
	case_request implicit-head-allow POST /health application/json application/json ''; \
	case_request typed-post POST /api/echo application/json application/json '{"message":"Ada"}'; \
	case_request typed-put PUT /api/echo application/json application/json '{"message":"Ada"}'; \
	case_request typed-patch PATCH /api/echo application/json application/json '{"message":"Ada"}'; \
	case_request typed-delete DELETE /api/echo application/json application/json '{"message":"Ada"}'; \
	case_request typed-alias POST /api/echo-alias application/json application/json '{"message":"Ada"}'; \
	request baseline-1 '/api/greet?name=Ada'; \
	request baseline-2 '/api/greet?name=Ada'; \
	( \
	  for _ in $$(seq 1 200); do \
	    curl -fsS --max-time 1 "$$BASE/health" > /dev/null 2>&1 || printf 'request failed\n' >> "$$FAILURES"; \
	    sleep 0.01; \
	  done; \
	) & \
	LOAD_PID=$$!; \
	cp test/fixtures/1_greeting_body/greeting/GreetingService.java "$$SCRATCH/greeting/GreetingService.java"; \
	wait_log 'tier 1: hot-swapped [greeting.GreetingService]'; \
	request tier1 '/api/greet?name=Ada'; \
	cp test/fixtures/2_greeting_api/greeting/GreetingService.java "$$SCRATCH/greeting/GreetingService.java"; \
	wait_log 'tier 2: changes in [greeting]'; \
	request tier2 '/api/greet?name=Ada'; \
	cp test/fixtures/3_state_change/state/VisitorStore.java "$$SCRATCH/state/VisitorStore.java"; \
	wait_log 'dropped=[state, greeting, web]'; \
	request state-reset '/api/greet?name=Ada'; \
	cp test/fixtures/4_bootstrap_failure/greeting/GreetingService.java "$$SCRATCH/greeting/GreetingService.java"; \
	wait_log 'intentional bootstrap failure'; \
	request bootstrap-survives '/api/greet?name=Ada'; \
	cp test/fixtures/2_greeting_api/greeting/GreetingService.java "$$SCRATCH/greeting/GreetingService.java"; \
	for _ in $$(seq 1 500); do $(RECOVERED) "$$LOG" && break; sleep 0.01; done; \
	$(RECOVERED) "$$LOG" || { echo 'timed out waiting for recovery' >&2; exit 1; }; \
	request bootstrap-recovery '/api/greet?name=Ada'; \
	cp test/fixtures/5_cycle/state/VisitorStore.java "$$SCRATCH/state/VisitorStore.java"; \
	wait_log 'dependency cycle:'; \
	request cycle-survives '/api/greet?name=Ada'; \
	wait "$$LOAD_PID"; \
	LOAD_PID=; \
	kill "$$PID" 2>/dev/null || true; \
	wait "$$PID" 2>/dev/null || true; \
	trap - EXIT; \
	cat "$$HTTP_LOG" >> "$$LOG"

# The jar gets its final name only after its digest matches. GNU Make 3.81
# ignores .SHELLFLAGS, so the recipe enables strict error handling itself.
$(JUNIT_JAR):
	@set -euo pipefail; \
	mkdir -p "$(@D)"; \
	PARTIAL="$@.$$$$"; \
	trap 'rm -f "$$PARTIAL"' EXIT; \
	echo "downloading $(JUNIT_URL)"; \
	curl -fsS --proto '=https' --connect-timeout 10 --max-time 120 -o "$$PARTIAL" "$(JUNIT_URL)"; \
	if command -v sha256sum > /dev/null; then DIGEST=$$(sha256sum "$$PARTIAL"); \
	elif command -v shasum > /dev/null; then DIGEST=$$(shasum -a 256 "$$PARTIAL"); \
	else echo "sha256sum or shasum is required to verify JUnit" >&2; exit 1; fi; \
	if [ "$${DIGEST%% *}" != "$(JUNIT_SHA256)" ]; then \
	  echo "JUnit SHA-256 mismatch: expected $(JUNIT_SHA256), got $${DIGEST%% *}" >&2; exit 1; \
	fi; \
	mv "$$PARTIAL" "$@"

# Compile and run the framework's unit tests with the agent that Tier 1 needs.
# Tests and framework share the application class loader, as package-private
# access requires.
# JUnit skips malformed tests, such as private @Test methods, with only a
# warning; treating warnings as critical makes them fail the run.
# Classes run in parallel, with one worker for every two processors, because
# many compile or start processes. The methods of a class run one after another,
# unless it is annotated otherwise. The default executor of JUnit could run more
# tests than that while others wait.
unit: build $(JUNIT_JAR)
	@rm -rf work/test-classes
	@mkdir -p work/test-classes
	@find test/jolt -name '*.java' > work/test-sources.txt
	@"$(JAVA_HOME)/bin/javac" -Xlint:all -Werror -proc:none -cp "work/tool-classes:$(JUNIT_JAR)" \
	  -d work/test-classes @work/test-sources.txt
	@"$(JAVA_HOME)/bin/java" -javaagent:work/jolt.jar -cp "$(JUNIT_JAR):work/jolt.jar:work/test-classes" \
	  org.junit.platform.console.ConsoleLauncher execute \
	  --scan-class-path=work/test-classes --include-classname='.*' --fail-if-no-tests \
	  --config=junit.platform.discovery.issue.severity.critical=warning \
	  --config=junit.jupiter.execution.parallel.enabled=true \
	  --config=junit.jupiter.execution.parallel.mode.default=same_thread \
	  --config=junit.jupiter.execution.parallel.mode.classes.default=concurrent \
	  --config=junit.jupiter.execution.parallel.config.executor-service=worker_thread_pool \
	  --config=junit.jupiter.execution.parallel.config.strategy=dynamic \
	  --config=junit.jupiter.execution.parallel.config.dynamic.factor=0.5 \
	  --disable-banner --details=summary

# Run the unit tests, the demo and its tests at the same time, and assert reload
# behavior, state durability, and availability.
test:
	@$(MAKE) --no-print-directory -j3 unit run-demo app-test \
	  SOURCE=examples/visitors TESTS=examples/visitors-tests ONLY= ALL=1 JOBS= SILENCE=
	@set -euo pipefail; \
	LOG=work/demo.log; \
	FAIL=0; \
	pass() { echo "PASS  $$1"; }; \
	fail() { echo "FAIL  $$1"; FAIL=1; }; \
	check() { if eval "$$1" > /dev/null 2>&1; then pass "$$2"; else fail "$$2"; fi; }; \
	line() { grep "^\[http\] $$1 " "$$LOG" | tail -1; }; \
	case_line() { grep "^\[case\] $$1 " "$$LOG" | tail -1; }; \
	num() { sed -E "s/.*\"$$2\":([0-9]+).*/\1/" <<< "$$1"; }; \
	id() { sed -E "s/.*\"$$2\":\"([0-9a-f]{4})\".*/\1/" <<< "$$1"; }; \
	B1=$$(line baseline-1); \
	B2=$$(line baseline-2); \
	T1=$$(line tier1); \
	T2=$$(line tier2); \
	RESET=$$(line state-reset); \
	BOOTSTRAP=$$(line bootstrap-survives); \
	RECOVERY=$$(line bootstrap-recovery); \
	CYCLE=$$(line cycle-survives); \
	UNSUPPORTED=$$(case_line unsupported-type); \
	UNACCEPTABLE=$$(case_line not-acceptable); \
	REJECTED_SPECIFIC=$$(case_line rejected-specific); \
	MALFORMED=$$(case_line malformed-body); \
	METHOD=$$(case_line method-not-allowed); \
	HEAD_ALLOW=$$(case_line implicit-head-allow); \
	check "grep -q 'HTTP ready at http://127.0.0.1:' '$$LOG'" "stable HTTP listener starts"; \
	check "grep -q 'initial build complete' '$$LOG'" "initial DAG build succeeds"; \
	check "grep '^\[case\] typed-post ' '$$LOG' | grep -q 'status=201' && grep '^\[case\] typed-post ' '$$LOG' | grep -Fq '\"method\":\"POST\"' && grep '^\[case\] typed-post ' '$$LOG' | grep -Fq '\"message\":\"Ada\"' && grep '^\[case\] typed-post ' '$$LOG' | grep -Fq '\"calls\":1' && grep '^\[case\] typed-post ' '$$LOG' | grep -q 'echo_headers=2'" "negotiation runs before typed POST decode, invocation, and encode"; \
	check "grep '^\[case\] typed-put ' '$$LOG' | grep -Fq '\"method\":\"PUT\"' && grep '^\[case\] typed-patch ' '$$LOG' | grep -Fq '\"method\":\"PATCH\"' && grep '^\[case\] typed-delete ' '$$LOG' | grep -Fq '\"method\":\"DELETE\"'" "PUT, PATCH, and DELETE share one generated handler"; \
	check "grep '^\[case\] typed-alias ' '$$LOG' | grep -q 'status=201' && grep '^\[case\] typed-alias ' '$$LOG' | grep -Fq '\"method\":\"POST\"'" "repeatable route annotation registers an alias"; \
	check "grep -q 'status=415' <<< \"$$UNSUPPORTED\"" "Content-Type mismatch returns 415"; \
	check "grep -q 'status=406' <<< \"$$UNACCEPTABLE\"" "unacceptable response format returns 406"; \
	check "grep -q 'status=406' <<< \"$$REJECTED_SPECIFIC\"" "specific Accept rejection overrides wildcard"; \
	check "grep -q 'status=400 .*body=line 1, column 1: ' <<< \"$$MALFORMED\"" "malformed body returns 400 with the place of the mistake"; \
	check "grep -q 'status=405' <<< \"$$METHOD\" && grep -q 'allow=POST' <<< \"$$METHOD\"" "known path method mismatch returns 405 with Allow"; \
	check "grep -q 'status=405' <<< \"$$HEAD_ALLOW\" && grep -q 'allow=GET,HEAD' <<< \"$$HEAD_ALLOW\"" "Allow advertises implicit HEAD fallback"; \
	check 'grep -q "\"version\":\"v1\"" <<< "$$B1"' "baseline endpoint serves v1 rules"; \
	check '[ "$$(num "$$B2" requests)" = 2 ] && [ "$$(num "$$B2" score)" = 2 ]' "state store accumulates HTTP request state"; \
	check "grep -Fq 'tier 1: hot-swapped [greeting.GreetingService]' '$$LOG'" "body edit takes Tier 1"; \
	check 'grep -q "\"version\":\"v2\"" <<< "$$T1" && [ "$$(num "$$T1" score)" = 7 ]' "hot-swapped +5 rule runs immediately"; \
	check '[ "$$(id "$$B2" web)" = "$$(id "$$T1" web)" ] && [ "$$(id "$$B2" greeting)" = "$$(id "$$T1" greeting)" ] && [ "$$(id "$$B2" state)" = "$$(id "$$T1" state)" ]' "Tier 1 preserves every instance"; \
	check "grep -Fq 'dropped=[greeting, web]' '$$LOG'" "greeting API edit rebuilds upper layers"; \
	check 'grep -q "\"version\":\"v3-api\"" <<< "$$T2" && [ "$$(num "$$T2" score)" = 17 ]' "new greeting API and +10 rule are live"; \
	check '[ "$$(id "$$T1" state)" = "$$(id "$$T2" state)" ]' "greeting API edit preserves durable state"; \
	check '[ "$$(id "$$T1" greeting)" != "$$(id "$$T2" greeting)" ] && [ "$$(id "$$T1" web)" != "$$(id "$$T2" web)" ]' "greeting and web instances are replaced"; \
	check "grep -Fq 'dropped=[state, greeting, web]' '$$LOG'" "state API edit rebuilds the full DAG"; \
	check '[ "$$(num "$$RESET" requests)" = 1 ] && [ "$$(num "$$RESET" score)" = 10 ]' "state rebuild visibly resets durable state"; \
	check '[ "$$(id "$$T2" state)" != "$$(id "$$RESET" state)" ]' "state instance is replaced"; \
	check "grep -q 'intentional bootstrap failure' '$$LOG' && grep -q 'reload rejected, previous code keeps running' '$$LOG'" "bootstrap failure rejects the candidate application"; \
	check '[ "$$(num "$$BOOTSTRAP" requests)" = 2 ] && [ "$$(num "$$BOOTSTRAP" score)" = 20 ] && [ "$$(id "$$RESET" web)" = "$$(id "$$BOOTSTRAP" web)" ] && [ "$$(id "$$RESET" greeting)" = "$$(id "$$BOOTSTRAP" greeting)" ] && [ "$$(id "$$RESET" state)" = "$$(id "$$BOOTSTRAP" state)" ]' "bootstrap failure preserves routes, instances, and state"; \
	check "$(RECOVERED) '$$LOG'" "restored source matches the running application after bootstrap failure"; \
	check '[ "$$(num "$$RECOVERY" requests)" = 3 ] && [ "$$(num "$$RECOVERY" score)" = 30 ] && [ "$$(id "$$BOOTSTRAP" web)" = "$$(id "$$RECOVERY" web)" ] && [ "$$(id "$$BOOTSTRAP" greeting)" = "$$(id "$$RECOVERY" greeting)" ] && [ "$$(id "$$BOOTSTRAP" state)" = "$$(id "$$RECOVERY" state)" ]' "recovery keeps the published application consistent"; \
	check "grep -q 'dependency cycle:' '$$LOG'" "dependency cycle is rejected"; \
	check '[ "$$(num "$$CYCLE" requests)" = 4 ] && [ "$$(num "$$CYCLE" score)" = 40 ] && [ "$$(id "$$RECOVERY" state)" = "$$(id "$$CYCLE" state)" ]' "old HTTP code and state keep serving after rejection"; \
	check "[ ! -s work/http-failures.log ]" "health traffic has zero failures across reloads"; \
	check "grep -q 'profile: tier-1' '$$LOG' && grep -q 'profile: tier-2' '$$LOG'" "reload phase profiles are emitted"; \
	check "! grep -Eq 'HTTP request failed|ERROR watching sources' '$$LOG' && ! grep 'ERROR during reload:' '$$LOG' | grep -v 'intentional bootstrap failure'" "no unexpected runtime errors"; \
	echo; \
	if [ "$$FAIL" -eq 0 ]; then echo "ALL TESTS PASSED"; else echo "TESTS FAILED"; exit 1; fi

clean:
	@rm -rf work
