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
    public HttpResponse<Greeting> greet(HttpRequest request) {
        return HttpResponse.ok(greetings.greet(request.query("name", "world"), id));
    }
}
```

Application classes are ordinary named Java types. Annotations
describe singleton roles and HTTP routes, while public constructors describe
dependencies. After Jolt's in-process `javac` task, Jolt reads them from the class files and
generates direct `new` calls, typed dependency lookups, and direct route calls.
Runtime request dispatch is a route-table lookup and the conversion of request values,
followed by an `HttpHandler` interface call.

> Jolt remains a focused PoC, not a production application server. See
> [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for its complete design and limitations.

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

A top-level directory with sources in `src/main/java` is a module, as in a Maven project with several modules, but without
`pom.xml`. Its sources can declare packages of any name with a common start, such as
`com.example`, but each package belongs to only one module. Ordinary
Java imports, qualified names, and the `requires` directives of an optional
`module-info.java` identify module edges. The graph must be acyclic. A module with a `module-info.java` exposes
only the packages that it exports; using the others in another module is a
compilation error.

## Requirements

- JDK 25 with `javac`, `jdeps`, and JVM class redefinition support
- macOS or Linux
- GNU Make and Bash
- `curl` for the demo and tests
- `sha256sum` or `shasum`, and network access to download JUnit when Jolt's own tests first
  run or run after `make clean`

The build rejects other JDK versions. Set `JAVA_HOME` to a JDK 25 installation:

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
make run SOURCE=/path/to/application-source
```

Jolt watches `examples/visitors/` every 5 ms. When a file vanishes or becomes
empty, it waits up to 100 ms for new content before reloading.

The dashboard requests live stats again 1 ms after each previous request
completes. Browsers may clamp the timer, but the frontend never overlaps its
requests. This is a development demo, not a
production polling pattern.

## Release it

```bash
make release SOURCE=/path/to/application-source RELEASE=/path/to/app.jar
java -jar /path/to/app.jar
```

The first command compiles all modules, connects their objects, and writes one
executable JAR. By default it builds the demo into `work/release/app.jar`. The JAR
has no compiler, watcher, agent, or reload code. It starts the HTTP server only if
the application has routes. Copies of the libraries that the application uses are in
a directory beside it, and the generated source is in another one. [Using Jolt](docs/USAGE.md#release-an-application)
explains the differences from development.

## Test it

```bash
make app-test SOURCE=/path/to/application-source
```

```java
class GreetingServiceTest {
    private final GreetingService greetings;

    GreetingServiceTest(GreetingService greetings) { this.greetings = greetings; }

    @Test
    @Case({"Bob", "1"})
    @Case({"Eve", "3"})
    void visitsAreCounted(String visitor, int times) {
        for (int visit = 0; visit < times; visit++) greetings.greet(visitor, "web");
        assertEquals(times, greetings.stats(visitor, "web").visits());
    }
}
```

Jolt generates source code that calls the tests directly, and runs each module in its own process. The next run compiles only
what changed, and skips the tests of modules that a change cannot affect. The tests of a module are in its `src/test/java`. By default
the command runs those of the demo. [Using Jolt](docs/USAGE.md#test-an-application) has the details.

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

A parameter whose type is a class receives the object of exactly that class, from
the same module or a lower one, or a [provided resource](#provided-resources) with that result
type from any module. A parameter whose type is an interface other than
`List` receives the only object that implements it, or the provided resource with that
result type, from any module, also one above:

```java
@Service
public final class Orders {
    public Orders(Notifier notifier) { ... }  // implemented in another module
}
```

When the implementing module is recreated, `Orders` keeps its state and uses the
new implementation. A missing implementation, several of them, or a cycle between
objects rejects the application.

With `@Direct Notifier notifier`, `Orders` receives the implementation itself
instead of a reference to it. Its module and those that depend on it then lose their
state whenever that object is recreated.

A `List<Notifier>` parameter receives all implementations and the provided resources with that
result type, ordered by class name, where a resource has the name of its method.
The list can be empty, and it follows reloads that add or remove implementations.

### Configuration

A record with `@Config` receives settings from system properties, environment variables, and a
file, and is injected like any object:

```java
@Config("mail")
public record MailSettings(String host, @Default("25") int port) {}
```

`mail.host` comes from the property of that name, `MAIL_HOST`, or `application.properties`. All missing
and invalid values stop the start together. In development, a changed value in the file
recreates only the modules that use it, directly or through a provided resource. [Using Jolt](docs/USAGE.md#configuration) has the details.

### Provided resources

A public static method with `@Provides` opens an object of the JDK or a library, or a cache of Jolt, that survives
reloads, also when its module is recreated:

```java
@Provides
public static HttpClient client(ClientSettings settings) {
    return HttpClient.newBuilder().connectTimeout(settings.timeout()).build();
}
```

Constructors ask for it by its result type. It is opened again when the compiled code of its source file, its records
or their enums, or one of their settings changes. A provided `Cache<String, Price>` has limits of size and age. It is replaced when the
module of `Price` is recreated. [Using Jolt](docs/USAGE.md#provided-resources) explains what services that use it must observe.

### Controllers and routes

Annotate a public concrete class with `@Controller`. It follows the same
constructor rules as a service. Repeatable `@Get`, `@Post`, `@Put`, `@Patch`,
and `@Delete` annotations map public methods by method and path. A segment such as `{id}`
is a parameter, which a method receives with `@PathValue("id") long id`. Likewise,
`@QueryValue("page") @Default("1") int page` receives a value of the query, and
`@HeaderValue` and `@CookieValue` one of a header or cookie. A route also accepts at most one `HttpRequest` and one `@Body` parameter, in any order:

```java
@Post("/users")
public HttpResponse<User> create(HttpRequest request, @Body CreateUser input) {
    return HttpResponse.ok(new User(input.name()))
            .status(201)
            .header("Location", "/users/" + input.name());
}
```

Jolt generates the code that converts both bodies from and to JSON. Another request format or an unsupported
`Accept` header produces `415` or `406`, and a body that does not fit the type `400` with the place of the mistake.

`@Consumes(UserCodec.class)` and `@Produces(UserCodec.class)` select another conversion, on a route or as the default of its
controller. The class must be a DI-managed service implementing `BodyCodec`. Generated wiring passes
the codec raw bytes, the media type, and the complete `java.lang.reflect.Type`,
so parameterized payloads such as `HttpResponse<List<User>>` retain their type
arguments. A `BodyDecodeException` produces `400`.

`HttpResponse<T>` is immutable and fluent. Existing `text`, `json`, `html`, and
raw-byte helpers remain available when the application has already encoded the
body. `HttpRequest` exposes case-insensitive multi-value headers and the
complete raw body bytes. Jolt turns routes and conversion into a direct
`HttpHandler`; requests do not pass through `Method.invoke` or an annotation
scanner.

### Generated code

Every module compilation writes the source of the class `JoltModuleBootstrap` in the package that all sources of the module share, and compiles it. Both
files stay on the disk: during development in the output of the module, such as
`work/out/run-<id>/greeting/jolt-generated-source/`, and for a release in a directory beside the JAR. The one for
`greeting` creates its service with the object of the lower module:

```java
public static ModuleBootstrap create() { return JoltModuleBootstrap::initialize; }

private static void initialize(ModuleContext context) {
    context.declare("com.example.visitors.greeting.GreetingService", JoltModuleBootstrap::create0);
}

private static Object create0(Dependencies dependencies) throws Throwable {
    return new GreetingService(dependencies.require(VisitorStore.class));
}
```

For the routes of its controller, `web` also has a nested class. The bootstrap
declares it as one more object, which receives the controller, and each `BodyCodec` that an annotation names:

```java
static final class JoltRoutes0 implements RouteSource {
    @Override
    public void register(RouteRegistry routes) {
        routes.route("GET", "/api/greet", new RequestValue[] {}, this::handle6);
        ...
    }

    private HttpResponse<byte[]> handle6(HttpRequest request, Bodies bodies, Object[] values) throws Throwable {
        return bodies.writeJson(request, () -> controller.greet(request), (JsonCodec) JoltJson2.INSTANCE);
    }
}
```

For a parameter that receives references to one or all implementations of an interface,
there is also a class that forwards its methods to an implementation.

The compilation also returns a model of the module: its objects, the interfaces that
they implement, and their dependencies with the place of each in the source. Jolt
finds the objects for every dependency from the models of all modules, before it loads
one of their classes. A missing or ambiguous dependency is reported like an error of
the compiler:

```text
compile error [web] app/web/src/main/java/com/example/web/Web.java:7: error: no bean implements com.example.state.Notifier required by com.example.web.Web
            Notifier notifier,
            ^
```

Then Jolt loads the modules and creates the objects. The web component builds its router
from the objects that contain routes.

In a release, the bootstrap instead has a method with a direct call of the constructor or
`@Provides` method for each object, and a generated main class calls these methods in the right order. A
parameter for an interface then receives the implementation itself.

During development, the generated files are placed in that module's compilation output under
`work/out/`. Jolt loads the bootstrap through the module classloader and calls its
fixed-signature factory with a `MethodHandle`. This is dynamic linking, but not
reflective application discovery or invocation.

## Reload model

| Change | Mechanism | Result |
|---|---|---|
| Method bodies, or private static constants used only by methods, in one or more modules, but not in the source file of a provided resource, of its records or of their enums | Tier 1: `Instrumentation.redefineClasses` | All existing objects and state survive |
| Class member, other constant, constructor, field or static initializer, class-file annotation, directive in `module-info.java`, or route, in at least one module | Tier 2: replace all changed modules, their transitive dependents, and the modules that use their objects through `@Direct`, with their own dependents | Lower unaffected layers survive |
| Source file of a provided resource, of its records or of their enums, with other compiled code | Tier 2, also for a method body, and for the modules that receive the resource itself, with their dependents | The new resource is opened, then the old one is closed |
| Module deleted, used by no other, and without the only implementation that a parameter for a single one needs | Remove it with its beans and routes | Other modules survive |
| Dependency cycle, a missing or ambiguous dependency between objects, a package or a resource file in several modules, a forbidden resource file, or a Java file outside of a module | Reject before commit | Last good application continues serving |
| Compilation error, a source that cannot be parsed, a package that is missing, reserved or in a library, or packages without a common start, in an edited module | Keep its running version, or leave a new module out, and apply the other edits | The edit stays pending |
| Compilation error in a module that was not edited | Discard staged output | Last good application continues serving |
| Changed, new or deleted file in `src/main/resources` | Tier 2 for its module, its dependents, and those that use their objects through `@Direct` | All other modules and all provided resources survive, except caches with values of a recreated module, and nothing is compiled for it |
| Changed value in the configuration file | Tier 2 for the modules whose records read it, those that receive a provided resource itself whose records read it, the dependents of both, and those that use their objects through `@Direct` | All other modules survive, nothing is compiled for it, and provided resources whose records read it are opened again |
| Invalid setting, or a configuration file with a mistake in its format | Reject before commit | Last good application continues serving with its settings |
| Bootstrap or activation error | Close the created objects and discard the candidate snapshot | Last good application continues serving |
| Fatal JVM error, such as lack of memory | Log it and stop | The process ends with status 1 |

Tier 2 keeps a provided resource that none of these rows replaces, unless its type arguments name a class of a replaced module.
It is then opened again.

A rejected edit stays pending: the next reload compares the sources with the
running application again, so fixing the cause applies both changes. Saving the
same content changes nothing.

Annotations and constructors are part of the compared class files. Consequently,
changing a route or constructor cannot be misclassified as a body-only edit.

The governing rule is:

> State lives exactly as long as the classloader layer that owns it.

Jolt does not serialize or migrate state. It preserves state by leaving valid
lower layers untouched. Provided resources are objects of the JDK, a library or Jolt, so they belong to no layer. One
whose type arguments name application classes lives at most as long as their layers.

Services, controllers and provided resources that implement `AutoCloseable` are closed when a reload has
replaced them and no request uses them any more, and at the end of the process. If several replaced versions of a
module stay in memory, for example because of a thread that was not stopped, the log
[names the module](docs/USAGE.md#replaced-modules-in-memory).

## Deterministic demonstration

```bash
make demo
```

The target copies `examples/visitors/` to `work/demo-src`, keeps traffic flowing through
one HTTP socket, and applies these fixtures:

| Step | Edit | Expected result |
|---|---|---|
| Baseline | `classic +1` | Two requests produce score 2 |
| Greeting body | Switch to `turbo +5` | Tier 1; all instances survive; score becomes 7 |
| Greeting API | Add `mode()`, switch to `rocket +10` | Greeting and web rebuild; state survives; score becomes 17 |
| State API | Add `generation()` | Full application DAG rebuild; state resets |
| Bootstrap failure | Make rebuilt web reject the new greeting instance | Candidate is discarded; routes, instances, and state survive |
| Cycle | Make state import web | Reload rejected; last good code keeps serving |

Each reload emits a profile:

```text
profile: tier-1 scan=1.64ms compile=44.60ms fingerprint=1.05ms apply=10.95ms total=61.41ms
```

Compilation uses `ToolProvider.getSystemJavaCompiler()` inside the warm Jolt
VM. No external `javac` process is spawned.

## Tests

```bash
make test
```

This runs the JUnit tests of the framework, the tests of the demo and the integration suite at the same
time. Run only the JUnit tests with `make unit`. They also build releases and start them. JUnit is
used only by the tests of Jolt itself and is not part of `work/jolt.jar`.

The integration suite verifies the stable listener, generated wiring, typed
bodies, all supported HTTP methods, aliases, negotiation failures, both
reload tiers, state preservation, failed-bootstrap rollback, cycle rejection,
phase profiles, and zero failed health requests during reloads.

The Makefile also provides `make build` to create `work/jolt.jar` without
starting Jolt and `make clean` to remove generated artifacts, logs, and
the downloaded JUnit jar.

## Repository layout

```text
examples/visitors/
  state/                         one directory for each module
  greeting/
    src/main/java/               packages below com.example.visitors
    src/main/resources/          files that the module reads at run time
    src/test/java/               tests of the module
    src/test/resources/          JSON files with cases for them
  web/
src/jolt/
  DevLoop.java                   development loop
  Release.java                   command that builds a release
  Tests.java                     command that tests an application
  source/                        discovery, module DAG, change detection, places of declarations
  compile/                       in-process javac and class fingerprints
  model/                         objects of modules, resolution of their dependencies
  config/                        settings from properties, variables and a file
  library/                       third-party libraries and their checksums
  runtime/                       classloaders, objects, JVM agent
  reload/                        reload transaction and active snapshot
  release/                       release build: main class, JAR, copies of libraries and generated source
  launch/                        start of a released application
  test/                          annotations and checks for tests of applications, and their execution
  testing/                       generated source, compilation and processes for these tests
  lifecycle/                     start and end of a process, closing of objects
  wiring/                        objects and routes from class files, and generated source
  web/                           web component: annotations, HTTP values, router
  http/                          stable HTTP transport adapter
  api/                           annotations for objects of all applications
  cache/                         cache with limits of size and age
  json/                          JSON values, and codecs for the types of applications
  spi/                           generated-code/runtime contracts
test/jolt/                       framework unit tests
test/fixtures/                   scripted reload fixtures
test/json-test-suite/            third-party files for tests of the JSON parser
docs/                            architecture, usage, and roadmap
Makefile                         build, run, release, app-test, demo, unit, test, and clean targets
```

Generated artifacts and logs live under `work/`, which is ignored by Git.

## License

Jolt is available under the [MIT License](LICENSE).

## Current limitations

- Dependency discovery reads names from the compiler's parser without resolving them,
  so a variable that is named like a package can add an unneeded dependency.
- Exports are checked when a module is compiled, not at run time.
- Libraries are downloaded only from Maven Central. Others must be placed by hand.
- Only singleton services are supported.
- A path parameter is always a whole segment.
- Tier 1 is limited by JVM class-redefinition rules. For example, adding a
  lambda to a method body recreates the module.
- Tier 1 does not recompute stored values. After an edit to a method or lambda
  that a constructor, initializer or `@Provides` method calls, existing objects and static fields
  keep the old result.
- Edits are applied without the modules that do not compile, so the application
  can run half of a change that spans modules until the rest is fixed.
- A request that runs during a reload finishes on the version in which it started, but
  threads and parallel streams that it uses see the newest one.
- The HTTP server has no TLS and does not limit the size of request bodies. By default it
  accepts connections only from its own machine.
- No configuration profiles, persistence, security,
  observability integration, or state migration is provided.

Those constraints keep the repository centered on its experiment: whether a
warm JVM can compile and safely activate a small Java change fast enough to
feel immediate while retaining unaffected live state.
