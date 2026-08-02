# Jolt

Jolt is an executable proof of concept for fast, DAG-scoped Java hot reload. It
runs a stateful HTTP application, recompiles changed source in-process, and
replaces only the smallest safe part of the application.

Application code uses compile-time dependency injection and routing:

```java
@Service
public final class GreetingService {
    private final VisitorStore visitors;

    public GreetingService(VisitorStore visitors) {
        this.visitors = visitors;
    }
}

@Controller
public final class DashboardController {
    private final String id = Ids.shortId(this);
    private final GreetingService greetings;

    public DashboardController(GreetingService greetings) {
        this.greetings = greetings;
    }

    @Get("/api/greet")
    public HttpResponse<byte[]> greet(HttpRequest request) {
        return HttpResponse.json(
                greetings.greetJson(request.query("name", "world"), id));
    }
}
```

Application classes are ordinary named Java types. Source-retained annotations
describe singleton roles and HTTP routes, while public constructors describe
dependencies. During Jolt's in-process `javac` task, an annotation processor
generates direct `new` calls, typed dependency lookups, and method references.
Runtime request dispatch is a route-table lookup followed by an `HttpHandler`
interface call.

> Jolt remains a focused PoC, not a production application server. See
> [ARCHITECTURE.md](ARCHITECTURE.md) for its complete design and limitations.

## The demo

The HTTP sample has three source modules whose imports form a DAG:

```text
stable Jolt runtime + HTTP socket
               │
               ▼
web/DashboardController
               │ constructor dependency
               ▼
greeting/GreetingService
               │ constructor dependency
               ▼
state/VisitorStore
```

- `VisitorStore` owns durable counters and scores.
- `GreetingService` owns reloadable scoring and response rules.
- `DashboardController` owns the dashboard and HTTP endpoints.

The top-level directory and Java package identify a module. Ordinary Java
imports identify module edges. The graph must be acyclic.

## Requirements

- JDK 25 with `javac`, `javap`, and JVM class redefinition support
- GNU Make and Bash
- `curl` for the demo and integration tests

Set `JAVA_HOME` to a JDK installation:

```bash
export JAVA_HOME=/path/to/jdk-25
```

## Run it

```bash
make run
```

Open <http://127.0.0.1:8080>. Use a different port with:

```bash
JOLT_HTTP_PORT=9090 make run
```

To watch another source tree, pass it as a Make variable:

```bash
make run SOURCE=/path/to/app-src
```

Jolt watches `app-src/` every 5 ms. The dashboard requests live stats again 1 ms
after each previous request completes. Browsers may clamp the timer, but the
frontend never overlaps its requests. This is a development demo, not a
production polling pattern.

## HTTP API

| Method and path | Purpose |
|---|---|
| `GET /` | Embedded live dashboard |
| `GET /api/greet?name=Ada` | Apply the active scoring rule and return state |
| `GET /api/stats?name=Ada` | Read state without mutating it |
| `POST`, `PUT`, `PATCH`, `DELETE /api/echo` | Exercise typed body conversion and method routing |
| `POST /api/echo-alias` | Repeatable-route alias for the typed echo handler |
| `GET /health` | Stable listener health check |

Example:

```bash
curl 'http://127.0.0.1:8080/api/greet?name=Ada'
```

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
    "web": "a53a",
    "greeting": "ec30",
    "state": "0526"
  }
}
```

The short instance labels make object survival visible. They are diagnostic
identity values, not durable IDs.

## Programming model

### Services

Annotate a public concrete class with `@Service`. It may have an implicit
public no-argument constructor or exactly one explicit public constructor.
Constructor parameters are dependencies:

```java
@Service
public final class BillingService {
    public BillingService(AccountStore accounts, Clock clock) { ... }
}
```

Dependencies in lower source modules are retrieved by generated, typed code.
Dependencies declared in the same module are constructed in dependency order.
Constructor cycles are compile errors.

### Controllers and routes

Annotate a public concrete class with `@Controller`. It follows the same
constructor rules as a service. Repeatable `@Get`, `@Post`, `@Put`, `@Patch`,
and `@Delete` annotations map public methods by method and exact path. A route
accepts at most one `HttpRequest` and one `@Body` parameter, in either order:

```java
@Post("/users")
@Consumes(JsonCodec.class)
@Produces(JsonCodec.class)
public HttpResponse<User> create(HttpRequest request, @Body CreateUser input) {
    return HttpResponse.ok(new User(input.name()))
            .status(201)
            .header("Location", "/users/" + input.name());
}
```

`@Consumes` and `@Produces` may also be controller defaults. Their codec class
must be a DI-managed service implementing `BodyCodec`. Generated wiring passes
the codec raw bytes, the media type, and the complete `java.lang.reflect.Type`,
so parameterized payloads such as `HttpResponse<List<User>>` retain their type
arguments. Content negotiation failures produce `415` or `406`, and a
`BodyDecodeException` produces `400`.

`HttpResponse<T>` is immutable and fluent. Existing `text`, `json`, `html`, and
raw-byte helpers remain available when the application has already encoded the
body. `HttpRequest` exposes case-insensitive multi-value headers and lazily
caches raw body bytes. The processor turns routes and conversion into a direct
`HttpHandler`; requests do not pass through `Method.invoke` or an annotation
scanner.

### Generated code

Every module compilation produces `<module>.JoltModuleBootstrap`. The generated
bootstrap for `state` constructs and exports its local service:

```java
return context -> {
    VisitorStore store = new VisitorStore();
    context.export(VisitorStore.class, store);
};
```

The `greeting` bootstrap obtains its lower-module dependency by type:

```java
return context -> {
    GreetingService service = new GreetingService(
            context.require(VisitorStore.class));
    context.export(GreetingService.class, service);
};
```

The `web` bootstrap constructs its controller and installs direct handlers:

```java
return context -> {
    DashboardController controller = new DashboardController(
            context.require(GreetingService.class));
    context.export(DashboardController.class, controller);
    context.route("GET", "/api/greet", request -> controller.greet(request));
};
```

The actual generated file is placed in that module's compilation output under
`work/out/`. Jolt loads it through the module classloader and calls its
fixed-signature factory with a `MethodHandle`. This is dynamic linking, but not
reflective application discovery or invocation.

## Reload model

| Change | Mechanism | Result |
|---|---|---|
| Method body only | Tier 1: `Instrumentation.redefineClasses` | All existing objects and state survive |
| Public API, constructor wiring, annotation, or route | Tier 2: replace changed module and transitive dependents | Lower unaffected layers survive |
| Dependency cycle | Reject before commit | Last good application continues serving |
| Compilation error | Discard staged output | Last good application continues serving |
| Bootstrap or activation error | Discard candidate snapshot | Last good application continues serving |

Generated wiring includes a model hash in the bootstrap ABI. Consequently,
changing a route or constructor cannot be misclassified as a body-only edit.

The governing rule is:

> State lives exactly as long as the classloader layer that owns it.

Jolt does not serialize or migrate state. It preserves state by leaving valid
lower layers untouched.

## Deterministic demonstration

```bash
make demo
```

The target copies `app-src/` to `work/demo-src`, keeps traffic flowing through
one HTTP socket, and applies these fixtures:

| Step | Edit | Expected result |
|---|---|---|
| Baseline | `classic +1` | Two requests produce score 2 |
| Greeting body | Switch to `turbo +5` | Tier 1; all instances survive; score becomes 7 |
| Greeting API | Add `mode()`, switch to `rocket +10` | Greeting and web rebuild; state survives; score becomes 17 |
| State API | Add `generation()` | Full application DAG rebuild; state resets |
| Bootstrap failure | Make rebuilt web reject the new greeting instance | Candidate is discarded; routes, instances, and state survive |
| Cycle | Make state import web | Reload rejected; last good code keeps serving |

Each accepted reload emits a profile:

```text
profile: tier-1 scan=0.99ms compile=39.18ms api-hash=3.19ms apply=7.24ms total=53.41ms
```

Compilation uses `ToolProvider.getSystemJavaCompiler()` inside the warm Jolt
VM. `javap` also runs in-process. No external `javac` or `javap` process is
spawned.

## Tests

```bash
make test
```

The integration suite verifies the stable listener, generated wiring, typed
body codecs, all supported HTTP methods, aliases, negotiation failures, both
reload tiers, state preservation, failed-bootstrap rollback, cycle rejection,
phase profiles, and zero failed health requests during reloads.

The Makefile also provides `make build` to create `work/jolt.jar` without
starting Jolt and `make clean` to remove generated artifacts and logs.

## Repository layout

```text
app-src/
  state/VisitorStore.java
  greeting/GreetingService.java
  web/DashboardController.java
  web/DemoJsonCodec.java
tool/src/jolt/
  DevLoop.java                 process composition root
  ActiveState.java             atomically published application snapshot
  ReloadEngine.java            reload transaction coordination
  ModuleCompiler.java          isolated in-process javac tasks
  ApiHasher.java               compiled API classification
  ClassRedefiner.java          Tier 1 bytecode activation
  ModuleLayers.java            active classloaders and bootstraps
  HttpHost.java                stable HTTP transport adapter
  SourceWatcher.java           5 ms metadata change detection
  SourceGraph.java             source discovery and DAG operations
  ModuleLoader.java            one classloader per source module
  RuntimeApplication.java      stable typed beans and direct route table
  processor/
    JoltProcessor.java         processing lifecycle coordinator
    ApplicationModelReader.java model validation
    BeanOrderer.java           constructor dependency ordering
    BootstrapGenerator.java    direct wiring source generation
  api/                         application annotations and HTTP values
  spi/                         generated-code/runtime contracts
steps/                         scripted reload fixtures
Makefile                       build, run, demo, test, and clean targets
```

Generated artifacts and logs live under `work/`, which is ignored by Git.

## License

Jolt is available under the [MIT License](LICENSE).

## Current limitations

- Source modules and top-level packages are intentionally coupled.
- Dependency discovery is a small import parser, not a full Java frontend.
- Only singleton services and exact-type constructor injection are supported.
- Routing supports exact paths only; path parameters are not implemented.
- Core provides a codec SPI but no general JSON or XML implementation.
- Tier 1 is limited by JVM class-redefinition rules.
- Requests serialize with the complete reload transaction through one runtime
  lock, including compilation and activation.
- No graceful shutdown, production configuration, persistence, security,
  observability integration, or state migration is provided.

Those constraints keep the repository centered on its experiment: whether a
warm JVM can compile and safely activate a small Java change fast enough to
feel immediate while retaining unaffected live state.
