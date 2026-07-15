# Jolt

Jolt is a small, executable proof of concept for DAG-scoped hot reload on the
JVM. It runs a stateful HTTP application, recompiles Java source in-process,
and replaces only the smallest safe part of the application's module graph.

The current repository contains one demo surface: HTTP. The listening socket
lives in Jolt's stable framework layer, while routes, business rules, and state
live in three reloadable application layers.

```text
stable Jolt runtime and HTTP socket
                 │ dispatches each request
                 ▼
          app (routes + dashboard)
                 │ imports
                 ▼
          service (live rules)
                 │ imports
                 ▼
          core (durable state)
```

An edit to `service` can change live behavior without losing `core` state. An
edit to `core` intentionally replaces the full graph and resets that state.

> This is a focused PoC, not a production application server. See
> [ARCHITECTURE.md](ARCHITECTURE.md) for the complete source-level teardown,
> invariants, and limitations.

## What it demonstrates

| Change | Reload mechanism | Result |
|---|---|---|
| Method-body change | Tier 1: `Instrumentation.redefineClasses` | Existing classes, objects, references, and state survive |
| Field or method schema change | Tier 2: replace changed module and all transitive dependents | Unaffected lower layers and their state survive |
| Dependency cycle | Reject before commit | Last good application keeps serving requests |
| Compile failure | Discard staged output | Last good application keeps serving requests |

The core rule is:

> State lives exactly as long as the classloader layer that owns it.

Jolt does not migrate state. It preserves state by not replacing layers that
remain valid.

## Requirements

- JDK 25 with `javac`, `javap`, and JVM class redefinition support
- Bash
- `curl` for `demo.sh` and `test.sh`

The PoC is developed and tested with GraalVM Community JDK 25.

Set `JAVA_HOME` before running it:

```bash
export JAVA_HOME=/path/to/graalvm-jdk-25
```

## Run the live HTTP app

```bash
./run.sh
```

This builds `work/jolt.jar`, starts the application, watches `app-src/`, and
binds:

```text
http://127.0.0.1:8080
```

Use another port with:

```bash
JOLT_HTTP_PORT=9090 ./run.sh
```

Open the root URL for the live dashboard. It displays the active rule, request
state, visitor score, layer uptime, and short identities for the current
`app`, `service`, and `core` component instances.

The frontend requests `/api/stats` on a requested 1 ms interval. Browsers may
clamp the timer, and asynchronous requests may overlap. This deliberately
aggressive setting makes reload continuity visible; it is not a recommended
production polling strategy.

Stop the process with `Ctrl-C`.

## HTTP endpoints

### Dashboard

```http
GET /
```

Returns the embedded HTML/CSS/JavaScript dashboard.

### Mutating greeting

```bash
curl 'http://127.0.0.1:8080/api/greet?name=Ada'
```

Awards points using the currently loaded service rule and returns the updated
state:

```json
{
  "message": "Hello, Ada!",
  "rule": "classic +1",
  "version": "v1",
  "visitor": "Ada",
  "requests": 1,
  "visits": 1,
  "score": 1,
  "visitors": 1,
  "uptime_ms": 120,
  "instances": {
    "app": "a53a",
    "service": "ec30",
    "core": "0526"
  }
}
```

The four-character instance values are diagnostic labels derived from object
identity. They make layer survival and replacement visible; they are not
globally unique IDs.

### Read-only stats

```bash
curl 'http://127.0.0.1:8080/api/stats?name=Ada'
```

Returns the same state shape without incrementing requests, visits, or score.

### Health

```bash
curl 'http://127.0.0.1:8080/health'
```

Returns:

```json
{"status":"up"}
```

## Run the scripted reload sequence

```bash
./demo.sh
```

The script operates on `work/demo-src`; it does not modify `app-src`. It starts
the server on a temporary local port, sends requests, applies the four fixtures
under `steps/`, and prints the combined reload and HTTP log.

The sequence is:

| Step | Source change | Expected state and identity result |
|---|---|---|
| Baseline | `classic +1` | Two requests produce `requests=2`, `score=2` |
| Service body | Switch to `turbo +5` | Tier 1; all IDs survive; next score is `7` |
| Service API | Add `mode()`, switch to `rocket +10` | Service/app IDs change; core ID and state survive; score becomes `17` |
| Core API | Add `generation()` | Full reload; all app-layer IDs change; next request starts at `requests=1`, `score=10` |
| Cycle | Make core import app | Reload rejected; previous v3 code continues at `requests=2`, `score=20` |

While these changes run, the script sends 200 health requests to the same
listener. Any failed request is recorded and fails the test suite.

## Run the tests

```bash
./test.sh
```

The test suite executes the scripted HTTP demo and verifies:

- initial DAG compilation and HTTP startup
- Tier 1 body redefinition
- exact instance preservation for body changes
- partial Tier 2 replacement for a service API change
- preservation of core identity and state
- full replacement and state reset for a core API change
- cycle rejection with old code still serving
- zero failed health requests during reloads
- reload profiling output
- absence of unexpected reload and HTTP errors

Generated classes, logs, staged outputs, and scratch source trees live under
the ignored `work/` directory.

## Reload model

### Module graph

Every immediate source directory is treated as a module. Imports between those
top-level package names define graph edges:

```text
app -> service -> core
```

Jolt rejects cycles, compiles dependencies first, and gives every module its
own `ModuleLoader`. Runtime delegation follows the same graph as compilation.

### Tier 1: body-only change

For a single-module edit with an unchanged graph, Jolt:

1. Compiles the changed module into a staging directory.
2. Runs in-process `javap -p` over every generated class.
3. Hashes the complete member listings.
4. Compares those hashes with the active class schemas.
5. Uses JVM instrumentation to redefine changed class bodies in place.

Because `javap -p` includes private members, adding even a private field or
method changes the schema hash and does not take Tier 1. This is intentionally
conservative.

### Tier 2: structural change

If a class schema changes, Jolt:

1. Finds the changed module and all transitive dependents.
2. Compiles every affected module into staging directories.
3. Leaves the live graph untouched if any compilation fails.
4. Drops affected layers in dependent-first order.
5. Rebuilds them in dependency-first order.

A service API change replaces `service` and `app` but preserves `core`. A core
API change replaces all three.

## Why the HTTP socket stays alive

The JDK `HttpServer`, virtual-thread executor, request parsing, response
writing, and listening socket belong to `DevLoop`, which is loaded once by the
stable application classloader.

Each request resolves the current top component and calls its stable
`Component.handle(HttpRequest)` interface. Replacing `app.Main` changes the
next request's target without rebinding the port.

HTTP handlers and reload commits share one lock. This prevents requests from
observing a half-rebuilt graph, but it also serializes application handler
execution. The stable socket demonstrates availability, not production-grade
throughput.

## Source watcher and profiling

Jolt compares Java source modification time and file size every 5 ms. There is
no debounce: it begins a reload as soon as a change becomes visible.

Every attempt emits phase timing:

```text
[jolt] profile: tier-1 scan=0.68ms compile=17.27ms api-hash=1.71ms apply=4.29ms total=25.48ms
```

- `scan`: discover modules/imports and validate the graph
- `compile`: in-process Java compilation
- `api-hash`: in-process `javap` and hashing
- `apply`: class redefinition or layer replacement
- `total`: time inside reload handling after source detection

Detection latency is not included in `total`.

## Repository layout

```text
app-src/
  app/Main.java                 reloadable routes and dashboard
  service/Main.java             reloadable scoring and JSON behavior
  core/Main.java                durable in-memory visitor state

steps/
  1_service_body/               Tier 1 fixture
  2_service_api/                partial Tier 2 fixture
  3_core_change/                full Tier 2 fixture
  4_cycle/                      rejected graph fixture

tool/src/jolt/
  DevLoop.java                  watcher, graph, compiler, reload engine, HTTP host
  ModuleLoader.java             per-module classloader and DAG delegation
  Agent.java                    Instrumentation bridge for Tier 1
  api/                          stable component, registry, request, and response types

build.sh                        build stable framework jar
run.sh                          interactive HTTP development mode
demo.sh                         scripted live-reload sequence
test.sh                         HTTP, state, identity, and availability assertions
ARCHITECTURE.md                 detailed implementation teardown
```

The files under `steps/` are active test/demo fixtures, not abandoned versions
of the application.

## Current limitations

- Module and dependency discovery use directories and an import regex rather
  than Java compiler symbols.
- Compilation and invalidation operate at module granularity.
- The API hash is based on `javap` output, not a formal JVM ABI model.
- Cross-module inlined constants are not specially tracked.
- Metadata polling every 5 ms is suitable only for this small source tree.
- There is no editor-save debounce or atomic multi-file edit protocol.
- HTTP application handlers are serialized under the reload lock.
- Request bodies are read fully into memory with no configured limit.
- Query parsing and JSON generation are intentionally minimal.
- There is no TLS, authentication, streaming, graceful shutdown, or
  production observability.
- The frontend's 1 ms polling has no cancellation or backpressure.
- Old classloader collection is not verified with weak-reference diagnostics.
- An unexpected exception after a Tier 2 commit begins has no rollback path.

For the full explanation of class identity, graph invariants, staging and
commit behavior, HTTP dispatch, failure modes, and extension guidance, read
[ARCHITECTURE.md](ARCHITECTURE.md).
