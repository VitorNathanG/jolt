# Jolt, torn apart: how the HTTP hot-reload demo works

This document is a piece-by-piece teardown of the sample application and the
small framework that makes its hot reload behavior possible. It follows the
actual code in this repository rather than describing a hypothetical production
system.

The short version is:

1. Jolt treats each top-level source directory as a module.
2. Java imports between those modules form a directed acyclic graph (DAG).
3. Every module gets its own classloader.
4. A body-only edit is applied to the existing classes with JVM instrumentation.
5. A structural edit replaces the changed module's classloader and every
   classloader that depends on it.
6. State survives exactly as long as the classloader layer that owns it.
7. The HTTP listener lives above all reloadable layers, so its socket never has
   to be rebound.

That combination is the entire trick. The rest of the framework is machinery
for preserving those invariants.

## Repository map

```text
.
├── app-src/
│   ├── core/Main.java       durable visitor/request state
│   ├── service/Main.java    reloadable scoring and response rules
│   └── app/Main.java        HTTP routes and browser dashboard
├── steps/
│   ├── 1_service_body/      body-only service edit
│   ├── 2_service_api/       service schema/API edit
│   ├── 3_core_change/       core schema/API edit
│   └── 4_cycle/             deliberately invalid dependency cycle
├── tool/src/jolt/
│   ├── DevLoop.java         watcher, compiler, graph, reload engine, HTTP host
│   ├── ModuleLoader.java    one classloader per module
│   ├── Agent.java           JVM Instrumentation entry point
│   └── api/                 stable types shared across every layer
├── MANIFEST.MF              declares the Java agent and redefine capability
├── build.sh                 builds the stable Jolt framework jar
├── run.sh                   interactive development entry point
├── demo.sh                  scripted HTTP reload sequence
└── test.sh                  assertions over behavior, state, and availability
```

The most important boundary is between `tool/src/jolt` and `app-src`:

- The framework is loaded once by the system/application classloader.
- Application modules are loaded by disposable `ModuleLoader` instances.
- Types that must cross that boundary live in `jolt.api`.

## Scope of the cleaned HTTP PoC

The committed repository intentionally contains one demonstration surface:
HTTP. There is no terminal renderer, periodic application ticker, legacy
greeter sample, or benchmark harness in the source tree.

The files under `steps/` are not abandoned application variants. They are the
four fixtures consumed by `demo.sh` and `test.sh` to exercise body redefinition,
partial layer replacement, full layer replacement, and cycle rejection. The
ignored `work/` directory is created only at build/test time and contains no
source of truth.

The minimal live lifecycle is therefore:

```text
construct module -> init(registry) -> handle HTTP requests -> drop module
```

Process-lifetime infrastructure stays in Jolt; request behavior and demo state
stay in the three reloadable modules.

## The runtime topology

The sample's imports produce this graph:

```mermaid
flowchart BT
    core[core module<br/>durable maps and counters]
    service[service module<br/>scoring and JSON rules]
    app[app module<br/>HTTP router and dashboard]
    stable[Jolt stable layer<br/>HTTP socket, Registry, API types]

    service -->|imports| core
    app -->|imports| service
    core -. implements Component .-> stable
    service -. implements Component .-> stable
    app -. implements Component .-> stable
```

Jolt stores the dependency-first topological order as:

```text
[core, service, app]
```

This order drives compilation and construction. Its reverse drives teardown:

```text
construct: core -> service -> app
drop:      app -> service -> core
```

The direction matters. `service` may hold a reference to `core`, but `core`
must never hold a reference to `service` or `app`. Therefore, if `core` is
dropped, anything that can reference it is dropped too. If `service` is
dropped, `core` can remain because it cannot reference upward.

## Stable code versus reloadable code

There are two different kinds of lifetime in this process.

### Process lifetime

The following objects live for the life of the JVM:

- `DevLoop`
- the `HttpServer` and listening socket
- the framework `Registry`
- `jolt.api.Component`
- `jolt.api.HttpRequest`
- `jolt.api.HttpResponse`
- `jolt.api.Ids`
- the Java instrumentation `Agent`

They are loaded from `work/jolt.jar` by the ordinary application classloader.

### Layer lifetime

Each application module owns:

- one `ModuleLoader`
- all `Class<?>` identities defined by that loader
- one `<module>.Main` component instance
- the instance fields and state reachable from that component

Replacing a module layer means discarding that entire group and constructing a
new one. Nothing migrates automatically.

This gives Jolt's central rule:

> State has the same lifetime as the module layer that owns it.

## Boot: from shell script to live HTTP service

### 1. `build.sh` creates the stable framework jar

[`build.sh`](build.sh) compiles everything below `tool/src` and packages it as
`work/jolt.jar`.

This is the only build step that invokes `$JAVA_HOME/bin/javac` as an external
process. Reload compilation later happens in-process through the Java compiler
API.

### 2. `MANIFEST.MF` turns the jar into an agent

[`MANIFEST.MF`](MANIFEST.MF) contains:

```text
Main-Class: jolt.DevLoop
Premain-Class: jolt.Agent
Can-Redefine-Classes: true
```

`Premain-Class` tells the JVM which class receives the `Instrumentation`
instance when the process starts with `-javaagent:work/jolt.jar`.

`Can-Redefine-Classes: true` requests the capability used by Tier 1.

### 3. `run.sh` starts the agent and dev loop

[`run.sh`](run.sh) executes the JVM with the same jar in two roles:

```bash
java -javaagent:work/jolt.jar -cp work/jolt.jar jolt.DevLoop app-src
```

- `-javaagent` initializes `Agent.premain` before `main`.
- `-cp` makes the framework and stable API types available normally.
- `jolt.DevLoop` scans and runs the reloadable application.

### 4. `DevLoop.run` builds the initial graph

[`DevLoop.java`](tool/src/jolt/DevLoop.java) performs the initial boot under one
reload lock:

1. Scan module directories and imports.
2. Reject cycles.
3. Compute dependency-first topological order.
4. Compile every module in that order.
5. Compute and retain each class's API hash.
6. Build one classloader layer and component per module.
7. Snapshot source metadata for the watcher.
8. Start the stable HTTP server.
9. Enter the source watch loop.

## How Jolt discovers the module DAG

`DevLoop.scan()` uses a deliberately small module model:

- Every immediate child directory under the source root is a module.
- The directory name is the module name.
- Java sources may be nested below that directory.
- Imports whose first package segment matches another module create edges.

For example:

```java
// service/Main.java
import core.*;
```

creates `service -> core`.

The import parser is a regular expression, not a Java parser:

```text
^\s*import\s+([A-Za-z_][A-Za-z0-9_]*)\.
```

That is enough for this demo, but it intentionally omits static imports,
comments, unusual formatting, modules with unrelated package roots, and the
rest of Java's grammar.

### Cycle detection

`topoSort` performs depth-first search with three implicit states:

- absent: unvisited
- `1`: currently visiting
- `2`: complete

Finding an edge to a `visiting` module means the current DFS path contains a
cycle. Jolt includes that path in the error:

```text
dependency cycle: app -> service -> core -> app
```

Crucially, cycle validation happens before `adoptGraph` mutates the active
graph and before any live layer is dropped. A bad edit therefore leaves the
running application untouched.

## Compilation is in-process and DAG-scoped

`DevLoop.compile()` obtains the JDK compiler through:

```java
JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
```

Each compilation creates a new standard file manager and `CompilationTask`,
but it does not launch a `javac` subprocess.

The classpath for module `m` contains only:

1. `work/jolt.jar`, for stable framework/API types.
2. Compiled output for the transitive dependency closure of `m`.

For the sample:

| Compiling | Visible application outputs |
|---|---|
| `core` | none |
| `service` | `core` |
| `app` | `service`, `core` transitively |

That restricted classpath enforces the same dependency direction at compile
time that the custom classloaders enforce at runtime.

Compilation uses these options:

```text
-cp <jolt plus dependency outputs>
-d <staging output>
-proc:none
-nowarn
```

Reloads compile into fresh staging directories. A compile failure only logs
diagnostics and discards the candidate; it does not disturb running code.

## API hashing: deciding Tier 1 versus Tier 2

After compilation, `apiHashesOf()` runs the JDK's `javap` tool in-process via
`java.util.spi.ToolProvider` for every generated class.

It uses `javap -p`, removes the non-semantic `Compiled from` line, and hashes
the remaining member listing with SHA-256.

The `-p` detail is important: private members are included. In this demo,
“API” therefore means the complete class schema, not only its public API.

| Edit | Hash result | Reload path |
|---|---|---|
| Change a method body or string literal | unchanged | Tier 1 candidate |
| Add/remove/change any method signature | changed | Tier 2 |
| Add/remove/change a field | changed | Tier 2 |
| Add a private helper method | changed | Tier 2 |
| Add a public method | changed | Tier 2 |

This is conservative by design. JVM class redefinition allows method bodies to
change but generally does not allow the class schema to change. Hashing the
full member listing prevents Jolt from asking the JVM to perform a structural
redefinition it cannot safely honor.

## `ModuleLoader`: runtime isolation and identity

[`ModuleLoader.java`](tool/src/jolt/ModuleLoader.java) is a child classloader
with three resolution rules.

Given a requested class name:

1. If its top-level package equals this loader's module, load bytes from this
   module's output directory and call `defineClass`.
2. If the top-level package belongs to an imported module, delegate to that
   module's `ModuleLoader`.
3. Otherwise, delegate to the parent application classloader for JDK and Jolt
   framework classes.

```mermaid
flowchart TD
    request[loadClass name]
    own{Top package is me?}
    imported{Known imported module?}
    define[Read .class bytes<br/>define in this loader]
    dep[Delegate to dependency loader]
    parent[Delegate to parent<br/>JDK + jolt.api]

    request --> own
    own -->|yes| define
    own -->|no| imported
    imported -->|yes| dep
    imported -->|no| parent
```

Java class identity is the pair `(binary class name, defining classloader)`.
Consequently, two successive `service.Main` classes loaded by different
`ModuleLoader` instances are different Java types even though their source
name is identical.

Tier 1 keeps the defining loader and `Class<?>` identity. Tier 2 replaces them.

## Components and the stable API bridge

### `Component`

[`Component.java`](tool/src/jolt/api/Component.java) is the lifecycle contract
implemented by each module's `Main` class.

- `init(Registry)` resolves lower-layer components after construction.
- `handle(HttpRequest)` is called on the top component for HTTP traffic.

Those are the only lifecycle hooks. Keeping the boundary this small makes it
clear that the HTTP host drives the application and that no legacy periodic
execution path participates in reload behavior.

Because `Component` is parent-loaded, every reloadable `Main` class implements
the exact same stable interface identity.

### `Registry`

[`Registry.java`](tool/src/jolt/api/Registry.java) is a stable
`ConcurrentHashMap<String,Object>` owned by `DevLoop`.

When a layer is built:

1. Instantiate `<module>.Main`.
2. Store it in the local component map.
3. Register it by module name.
4. Invoke `init`.

Because construction follows topological order, dependencies are already
registered when a component initializes. `service.init`, for example, can
resolve `core` safely.

When a layer is dropped, its registry entry is evicted before Jolt removes its
component and classloader references.

The registry alone is not the whole safety argument. The DAG ensures a
surviving lower layer cannot reference a dropped upper layer, while transitive
dependent dropping ensures no surviving upper layer can retain a dropped
lower layer.

### HTTP request and response records

[`HttpRequest.java`](tool/src/jolt/api/HttpRequest.java) carries method, path,
decoded query parameters, and body into reloadable code.

[`HttpResponse.java`](tool/src/jolt/api/HttpResponse.java) carries status,
content type, and bytes back to the stable server. Its factory methods create
plain-text, JSON, and HTML responses.

These types must be stable because an `HttpRequest` is created by framework
code and consumed by app-layer code, while `HttpResponse` travels in the
opposite direction.

## The stable HTTP host

`DevLoop.startHttpServer()` binds `127.0.0.1` on `JOLT_HTTP_PORT`, defaulting to
`8080`. It creates one root context and uses a virtual-thread-per-task executor.

The socket is owned by the stable `DevLoop`, not by `app.Main`. Rebuilding the
application therefore never closes or rebinds the port.

### Request dispatch

```mermaid
sequenceDiagram
    participant Browser
    participant Host as DevLoop / HttpServer
    participant App as app.Main
    participant Service as service.Main
    participant Core as core.Main

    Browser->>Host: GET /api/greet?name=Ada
    Host->>Host: Parse stable HttpRequest
    Host->>Host: Acquire reload lock
    Host->>App: handle(request)
    App->>Service: greetJson("Ada", appId)
    Service->>Core: visit("Ada", points)
    Core-->>Service: Snapshot
    Service-->>App: JSON string
    App-->>Host: HttpResponse.json(...)
    Host->>Host: Release reload lock
    Host-->>Browser: 200 application/json
```

`handleHttp` looks up `components.get(topo.getLast())` for every request. It
does not permanently cache the current `app.Main`. The next request after a
Tier 2 reload therefore dispatches naturally to the newly registered instance.

The request handler and reload path synchronize on the same lock. This yields
simple atomic semantics:

- A request that acquired the lock first finishes on the old layers.
- A reload that acquired the lock first commits before the request resolves
  the top component.
- No request can observe a half-dropped or half-built graph.

The cost is serialization: even though HTTP exchanges arrive on virtual
threads, application handlers execute one at a time under this lock. This is
appropriate for a small correctness demo, not a high-throughput server design.

## The sample application

### `core`: durable state

[`app-src/core/Main.java`](app-src/core/Main.java) owns the data whose survival
the demo makes visible:

- `requests`: number of mutating greeting calls
- `visits`: per-visitor request counts
- `scores`: per-visitor accumulated points
- `startedAt`: layer creation time
- `id`: short identity of this component instance

`visit(visitor, points)` increments state and returns a `Snapshot`.
`snapshot(visitor)` reads state without mutating it. Both are synchronized,
which makes the maps safe independently of the outer dev-loop lock.

`Snapshot` is a public nested record because `service` consumes its values.
Its generated accessor methods are part of core's API hash.

The key architectural choice is not the maps themselves; it is their location.
Putting them in the bottom module means body edits in `service` and structural
edits in `service`/`app` do not destroy them.

### `service`: reloadable behavior

[`app-src/service/Main.java`](app-src/service/Main.java) resolves `core.Main`
during `init` and owns the business rules:

- normalize a visitor name
- choose how many points a greeting awards
- choose message, rule label, and version text
- ask core to mutate or read state
- serialize the resulting snapshot as JSON

The point amount passed to `core.visit` is the behavioral source of truth. The
rule label included in JSON is presentation text and can be edited separately.

The hand-written JSON encoder is deliberately tiny so the demo has no external
dependencies. It is not intended as a general JSON implementation.

### `app`: reloadable routing and frontend

[`app-src/app/Main.java`](app-src/app/Main.java) is the top component. It
resolves `service.Main` and exposes:

| Route | Behavior |
|---|---|
| `GET /` | Return the embedded HTML/CSS/JavaScript dashboard |
| `GET /api/greet?name=Ada` | Mutate visitor state using the active rule |
| `GET /api/stats?name=Ada` | Read state without awarding points |
| `GET /health` | Return a small liveness response |
| anything else | `404` |
| non-GET/HEAD | `405` |

The dashboard displays:

- active version and rule
- total requests
- selected visitor visits and score
- visitor count
- core uptime
- short app/service/core instance identities

It currently requests `/api/stats` on a requested 1 ms timer. Browsers may
clamp timers, and asynchronous fetches may overlap. The stats endpoint is
read-only, so this load does not inflate score or request state. This aggressive
polling is useful for making reload continuity visually obvious, but a real UI
would use a slower interval, backpressure, server-sent events, or WebSockets.

## Instance IDs: seeing lifetime instead of guessing

[`Ids.java`](tool/src/jolt/api/Ids.java) formats the low 16 bits of
`System.identityHashCode` as four hexadecimal characters.

Every API response includes:

```json
"instances": {
  "app": "a53a",
  "service": "ec30",
  "core": "0526"
}
```

These are diagnostic labels, not globally unique identifiers. Their purpose is
to make object survival visible across adjacent demo steps.

## The watcher

`DevLoop.watchLoop()` takes a metadata snapshot every 5 ms. Each `.java` file
is represented by:

- nanosecond-resolution modification time
- file size

It compares the new map with the previous map to detect created, modified, and
deleted Java sources.

There is intentionally no debounce. The goal is minimum reaction latency.
This also means an editor that performs multi-stage saves can produce multiple
reload attempts, and a file observed mid-write may cause a transient compile
error followed by a successful reload on the next change.

The implementation uses fast metadata polling because the JDK `WatchService`
backend tested on macOS delivered events much later than this loop. For a large
source tree, scanning every 5 ms would be too expensive and should be replaced
with a native watcher or an indexed/hybrid strategy.

## Tier 1: body-only in-place redefinition

[`Agent.java`](tool/src/jolt/Agent.java) stores the `Instrumentation` object
received by `premain` and exposes `redefine`.

Tier 1 is attempted only when:

- exactly one module changed
- the dependency graph is unchanged
- the new source compiles
- every generated class has the same API hash as before
- JVM class redefinition is available

The flow is:

```mermaid
flowchart TD
    edit[One module changed]
    compile[Compile into staging dir]
    hash[Compute complete member hashes]
    same{Hashes unchanged?}
    defs[Compare old/new class bytes]
    redefine[Instrumentation.redefineClasses]
    replace[Replace compiled output on disk]
    tier2[Continue to Tier 2]

    edit --> compile --> hash --> same
    same -->|yes| defs --> redefine --> replace
    same -->|no| tier2
```

For changed classfiles, Jolt creates `ClassDefinition` objects pairing the
already loaded `Class<?>` with new bytecode. The JVM updates method bodies in
place.

What does not change:

- the module's `ModuleLoader`
- Java class identity
- the component object
- all instance fields
- references held by other layers
- registry entries

That is why changing `service.greetJson` can alter scoring rules immediately
without replacing `service`, `app`, or `core`.

## Tier 2: transactional layer replacement

An API/schema change cannot use JVM redefinition. Jolt computes the affected
set as:

```text
changed modules + every transitive dependent
```

For a service API edit:

```text
changed   = [service]
affected  = [service, app]
preserved = [core]
```

For a core API edit:

```text
changed   = [core]
affected  = [core, service, app]
preserved = []
```

### Stage before commit

Jolt compiles every affected module into a fresh directory before touching the
live graph. Each later module compiles against the already staged output of its
affected dependencies.

When Tier 1 classification already compiled the changed module, Tier 2 reuses
that staged output and its API hashes instead of compiling it twice.

If any affected module fails, the method returns before commit. Old components,
classloaders, output directories, and state continue running.

### Commit

After all candidates compile:

1. Drop affected layers in reverse topological order.
2. Evict their registry entries.
3. Remove framework references to their components and loaders.
4. Move staged output into the active output directories.
5. Store new API hashes.
6. Build new layers in dependency-first order.
7. Register and initialize their new components.

The reload lock prevents HTTP handlers from observing the commit halfway
through.

There is no explicit state migration. Preserved state survives because its old
component and classloader were never dropped. Affected state disappears because
the old objects become unreachable from the framework and are eventually
eligible for garbage collection.

## Reload failure behavior

The framework tries to preserve the last good application in each failure
case.

| Failure | Behavior |
|---|---|
| Dependency cycle | Reject before adopting graph or compiling |
| Scan error | Log and keep previous graph |
| Compile error | Discard staging output; keep live layers |
| Exception during reload | Log `ERROR during reload`; previous state depends on whether commit began |
| HTTP handler exception | Return `500`; log failure |

The strongest transactional guarantee covers graph validation and staging
compilation. The small demo does not implement rollback for an unexpected
exception after Tier 2 commit has started.

## Profiling the reload

Every change prints a profile:

```text
[jolt] profile: tier-2 scan=0.58ms compile=28.60ms api-hash=3.05ms apply=1.27ms total=34.63ms
```

The fields mean:

- `scan`: rescan imports and validate the graph
- `compile`: in-process Java compilation across required modules
- `api-hash`: in-process `javap` member listing and SHA-256 hashing
- `apply`: JVM redefinition or classloader/component replacement
- `total`: wall-clock time inside `onChange` after detection

`total` can exceed the sum of named phases because graph bookkeeping, byte
comparison, logging, staging-directory operations, and other overhead are not
all assigned to a phase.

Watcher detection time is not included in `total`.

## Walking through the scripted demo

[`demo.sh`](demo.sh) never modifies `app-src` directly. It copies the sample to
`work/demo-src`, starts Jolt against that scratch tree on a temporary local
port, and drives the server with `curl`.

It also sends 200 background health requests across the reload sequence. Any
failed request is recorded in `work/http-failures.log`.

### Baseline

Two greeting requests establish durable state:

```text
requests: 0 -> 1 -> 2
score:    0 -> 1 -> 2
```

All three instance IDs remain constant.

### Step 1: service body edit

[`steps/1_service_body/service/Main.java`](steps/1_service_body/service/Main.java)
keeps the same complete class schema but changes method bodies and presentation.

The scoring behavior changes to `+5`:

```text
before: requests=2 score=2
after:  requests=3 score=7
```

Expected lifetime result:

```text
app ID:     same
service ID: same
core ID:    same
core state: preserved
```

### Step 2: service API edit

[`steps/2_service_api/service/Main.java`](steps/2_service_api/service/Main.java)
adds the public `mode()` method. That changes the schema hash and forces Tier 2.

The affected set is `[service, app]`; core is preserved. The new rule awards
10 points:

```text
before: requests=3 score=7
after:  requests=4 score=17
```

Expected lifetime result:

```text
app ID:     new
service ID: new
core ID:    same
core state: preserved
HTTP socket: same
```

### Step 3: core API edit

[`steps/3_core_change/core/Main.java`](steps/3_core_change/core/Main.java) adds
`generation()`. Because every application layer transitively depends on core,
all three layers are replaced.

The next `+10` request starts from fresh core state:

```text
requests=1 score=10
```

Expected lifetime result:

```text
app ID:     new
service ID: new
core ID:    new
core state: reset
HTTP socket: same
```

### Step 4: dependency cycle

[`steps/4_cycle/core/Main.java`](steps/4_cycle/core/Main.java) imports `app.*`.
Together with the existing edges, that creates:

```text
app -> service -> core -> app
```

Jolt rejects the edit before replacing anything. Another request reaches the
previous v3 code and continues from the existing post-reset state:

```text
requests=2 score=20
```

All application instance IDs remain the same as immediately before the invalid
edit.

## What `test.sh` proves

[`test.sh`](test.sh) parses the captured Jolt and HTTP logs and asserts:

- the stable HTTP listener starts
- the initial DAG compiles
- baseline state accumulates
- body edit selects Tier 1
- Tier 1 preserves all component identities
- the changed scoring behavior runs immediately
- service API change drops exactly service and app
- core identity and state survive that partial drop
- service and app receive new identities
- core API change drops the full DAG
- durable state resets when core is replaced
- dependency cycles are rejected
- old handlers and state continue after rejection
- all 200 health requests succeed through reloads
- phase profiles are emitted
- no unexpected HTTP or reload errors occur

## Why the HTTP port survives

A tempting implementation would let `app.Main` create `HttpServer`. That would
make the server, executor, socket, and handler threads part of the reloadable
app layer. Replacing app would then require stopping and rebinding the server,
introducing downtime and making old threads capable of pinning the old loader.

Jolt instead uses a stable-host/reloadable-handler split:

```text
stable process layer: socket, parser, response writer, dispatch lock
reloadable app layer: route selection and business behavior
```

This pattern generalizes beyond HTTP. A production system could keep stable:

- network listeners
- protocol parsers
- connection pools
- metrics exporters
- thread/executor infrastructure
- durable external resource handles

and dispatch into reloadable application layers through a deliberately small,
stable interface.

## Correctness invariants

The demo depends on all of these being true at once:

1. The module graph is acyclic.
2. Compilation visibility matches declared graph edges.
3. Runtime classloader delegation matches those same edges.
4. A dropped module's transitive dependents are also dropped.
5. Surviving lower layers cannot reference dropped upper layers.
6. Framework-owned maps and registry entries release dropped components and
   loaders.
7. HTTP dispatch and layer commit are mutually exclusive under the reload lock.
8. Tier 1 is used only when the complete class schema is unchanged.
9. Tier 2 compiles all candidates before dropping live code.
10. Stable boundary types are always parent-loaded.

Break one of these and the model can fail through stale references, type
identity conflicts, partially rebuilt graphs, or classloader leaks.

## Known simplifications and sharp edges

This repository is a focused executable model, not a production reload server.

### Watcher

- Metadata polling scales poorly to large trees.
- There is no debounce or atomic multi-file edit protocol.
- A theoretically unchanged `(mtime,size)` pair could hide a content edit.

### Compiler and API classifier

- Import discovery uses a regex rather than compiler symbols.
- Module granularity is coarser than declaration granularity.
- Every affected module is compiled as a unit.
- `javap` output is a convenient schema approximation, not a formal ABI model.
- Cross-module inlined constants are not specially tracked.

### Layer lifecycle

- Dead classloader collection is not verified with weak references.
- There is no explicit post-reload GC diagnostic.
- Unexpected exceptions during the Tier 2 commit do not roll back.
- Static threads or global callbacks created by reloadable code could pin old
  classloaders; the sample modules deliberately create none.

### HTTP

- All application handlers serialize under one lock.
- Request bodies are read fully into memory with no limit.
- Query parsing is intentionally minimal.
- JSON is assembled by hand.
- There is no authentication, TLS, access logging, graceful shutdown, or
  streaming response support.
- The frontend's 1 ms polling can create overlapping requests and has no
  client-side backpressure.

## How to extend the sample safely

When adding a module, decide its desired state lifetime first.

- Put expensive or durable state low in the DAG.
- Put volatile behavior and presentation high in the DAG.
- Do not let lower modules import higher modules.
- Resolve lower-layer component instances in `init`, after the registry has
  constructed dependencies.
- Keep process-lifetime resources in the stable framework layer.
- Keep the `jolt.api` boundary small and backward-compatible.

When adding a demo edit:

1. Copy the complete replacement source under a new `steps/<name>` directory.
2. Decide whether it should preserve or alter member signatures.
3. Add a behavior/state/identity observation to `demo.sh`.
4. Add explicit assertions to `test.sh`.
5. Verify both the reload classification and the visible state lifetime.

## Mental model

The easiest way to reason about Jolt is to stop thinking of hot reload as
“replace a file” and instead think:

> Preserve the largest valid prefix of the dependency DAG, then replace the
> smallest invalid suffix.

Body-only changes are the special case where the JVM can preserve the layer
itself and replace only executable method bodies. Structural changes replace
class identities and object state at the affected DAG boundary. The stable HTTP
host sits outside that graph and turns the result into a service that remains
reachable while its implementation changes underneath it.
