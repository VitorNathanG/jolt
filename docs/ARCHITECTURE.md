# Jolt architecture

This document dissects the HTTP proof of concept from application source to
generated wiring, compilation, class loading, reload classification, live
request dispatch, and the release build. Unless a section says otherwise, it describes
the development loop.

## 1. What Jolt is testing

Jolt asks whether a warm JVM can make Java development feedback feel immediate
without restarting an HTTP server or throwing away unrelated application
state. It combines two mechanisms:

1. JVM class redefinition for changes that existing objects and compiled
   importers can absorb.
2. Classloader replacement for every other change, such as those to APIs,
   constants, initializers, or object wiring.

The second mechanism is scoped by a directed acyclic graph of source modules.
If a module needs replacement, Jolt replaces that module and everything that
can use its classes. Dependencies below it remain alive, also when they use an
object of the replaced module through an interface, unless they ask for the object
itself.

This is deliberately narrower than Spring Boot DevTools, Quarkus, or a complete
application server. The PoC owns one HTTP listener, a small programming model,
an in-process compiler, and a reload transaction.

## 2. Runtime shape

```text
system classloader (stable for process lifetime)
  jolt.DevLoop
  jolt.runtime.RuntimeApplication
  jolt.web.runtime.Router
  jolt.api.* / jolt.cache.* / jolt.json.* / jolt.spi.* / jolt.web.*
  HttpServer and listening socket
  libraries of the application
         │
         ├── state ModuleLoader
         │     VisitorStore instance
         │
         ├── greeting ModuleLoader ──delegates state.*──▶ state loader
         │     GreetingService instance
         │
         └── web ModuleLoader ──delegates greeting.*──▶ greeting loader
               DashboardController instance
               generated routes with direct calls
```

The stable layer owns infrastructure that must survive application reloads.
Each source module owns its class identities and singleton instances. Loader
delegation edges mirror the imports, qualified names and `requires` directives of the
sources.

The complete active graph, loaders, fingerprints, beans, router, and versioned
output paths are reachable through one `ActiveState`. Reload builds a separate
candidate and publishes it with one atomic reference update only after every
new module has loaded and bootstrapped successfully.

The demo graph is:

```text
web -> greeting -> state
```

Construction happens dependencies-first: `state`, `greeting`, `web`. Dropping
happens in reverse. An upper object can reference a lower object directly. A lower
object can use an upper one only through an interface. It receives a reference that
survives the replacement of the upper module, or the object itself, and is then
replaced together with it. A provided resource is an object of the JDK, a library or Jolt, so every module can also receive it by its class.

## 3. Application programming model

Application source consists of ordinary named Java classes whose roles, routes,
and body formats are described by annotations:

- `@Service` marks an application singleton.
- `@Controller` marks an HTTP endpoint singleton.
- Repeatable `@Get`, `@Post`, `@Put`, `@Patch`, and `@Delete` map controller methods.
- `@Body` marks a typed request-body parameter, and `@PathValue`, `@QueryValue`, `@HeaderValue` and
  `@CookieValue` one that receives a converted value of that part of the request.
- `@Consumes` and `@Produces` select DI-managed `BodyCodec` services instead of the generated JSON.
- `@Direct` asks for the implementation of an interface instead of a reference.
- `@Config` marks a record that receives settings, and `@Default` gives one of them, or a query,
  header or cookie value, a default.
- `@Provides` marks a static method that opens a resource, which survives the replacement of its module.

Dependencies are public constructor parameters. `ModuleWiring`
orders same-module construction, generates typed access to dependencies from
lower modules, to provided resources, and to one or all implementations of interfaces from any module, and
generates a class with direct calls for the routes of each controller.

### 3.1 `VisitorStore`

[`VisitorStore`](../examples/visitors/state/src/main/java/com/example/visitors/state/VisitorStore.java) is the only class of the
bottom module, `state`:

```java
@Service
public final class VisitorStore {
    public synchronized Snapshot visit(String visitor, int points) { ... }
    public synchronized Snapshot snapshot(String visitor) { ... }
}
```

It owns:

- total mutating request count;
- visits per visitor;
- score per visitor;
- creation time, used for uptime;
- a short diagnostic object identity.

Its synchronized methods protect the mutable maps because the stable HTTP
server uses one virtual thread per request. This is the durable layer: edits to
`greeting` or `web` cannot invalidate its class identity, so its instance and
maps can survive.

`Snapshot` is nested in `VisitorStore`, making its record shape part of the
state module's public ABI. Changing that shape correctly affects every module
that consumes it.

### 3.2 `GreetingService`

[`GreetingService`](../examples/visitors/greeting/src/main/java/com/example/visitors/greeting/GreetingService.java)
is a normal constructor-injected service:

```java
@Service
public final class GreetingService {
    private final VisitorStore visitors;

    public GreetingService(VisitorStore visitors) {
        this.visitors = visitors;
    }
}
```

The `import com.example.visitors.state.VisitorStore` line has two roles:

1. It is an ordinary Java dependency used by `javac`.
2. Jolt finds the module that owns the package `com.example.visitors.state` and creates the graph edge
   `greeting -> state`.

The service normalizes visitor names, applies the current scoring rule, and
returns a `Greeting`, a record that the controller passes on as JSON. The reload fixtures contain changed copies
of the service, which use the same record.

### 3.3 `DashboardController`

[`DashboardController`](../examples/visitors/web/src/main/java/com/example/visitors/web/DashboardController.java)
declares the HTTP surface:

```java
@Controller
public final class DashboardController {
    public DashboardController(GreetingService greetings) { ... }

    @Get("/api/greet")
    public HttpResponse<Greeting> greet(HttpRequest request) { ... }
}
```

The controller also maps `POST`, `PUT`, `PATCH`, and `DELETE /api/echo` plus a
repeatable `POST /api/echo-alias`. These routes exercise typed input, parameterized output, content
negotiation, and request-body reuse. Generated code converts their types and `Greeting`.
The root response is `dashboard.html`, a resource file of the module with HTML, CSS, and JavaScript, so the PoC
needs no frontend build.

The browser schedules `/api/stats` again 1 ms after each response completes.
Browsers can clamp that timer, but one serialized promise chain prevents polling
and button requests from overlapping. This is not a recommended production
polling design.

### 3.4 Stable HTTP values

[`HttpRequest.java`](../src/jolt/web/HttpRequest.java) and
[`HttpResponse.java`](../src/jolt/web/HttpResponse.java) are loaded by the
system classloader. Both the stable server and every reloadable module
therefore see the same type identities.

`HttpRequest` contains method, path, all decoded query values, immutable headers,
and the complete body. It divides the path as the client sent it before it decodes the segments, so `%2F` stays within
one. `HttpResponse<T>`
is an immutable fluent value containing status, multi-value headers, and a typed
body. Raw byte, text, HTML, and JSON factories bypass codec conversion.

## 4. Compile-time dependency injection and routing

The programming model is reflection-free at runtime because application
discovery occurs during compilation.

### 4.1 Compilation and generation

[`ModuleCompiler`](../src/jolt/compile/ModuleCompiler.java) obtains the compiler with:

```java
JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
```

It creates one isolated JSR 199 compilation task per module, without annotation processing.
If the compiler reports an error, Jolt reads nothing. Otherwise
[`ModuleWiring`](../src/jolt/wiring/ModuleWiring.java) reads the class files, checks them, and
returns the model of the module with the source of a generated class. [`GeneratedCompiler`](../src/jolt/compile/GeneratedCompiler.java)
writes this source to the disk and compiles it in a second task. No external `javac` process and no preliminary build phase are involved.

Jolt therefore needs three things from a compiler: its error messages, the class files, and
the names of all classes that it wrote. The class files must have their methods in the order of
declaration, a `SourceFile` attribute, and flags on bridges and other synthetic methods.

Before it reads a class, `ModuleCompiler` checks that there is a file with the name of every
class that `javac` wrote, and it checks the generated ones after compiling them. On a file system
that ignores case, `javac` writes packages or classes whose names differ only in case to the same
place and reports success. A generated class never replaces an existing file.

The second task has a class path instead of a module path, because generated code uses types that a module does not export. In the output
of a module, its classes first have a directory of their own: beside the module declaration, javac would compile them as a part of
that module. On a file system that ignores case, the task also checks the real name of each directory of a package.

A reload copies the generated classes of the running version instead of compiling them again if their source is equal, if the fingerprints of all
other classes of the module are equal, and if the dependencies differ at most in what a fingerprint ignores. An edit of a method therefore needs
one task.

### 4.2 Reading and validation

The annotations of Jolt are in the class files, but are not visible to reflection.
[`ClassFinder`](../src/jolt/wiring/ClassFinder.java) finds a class by its exact name in the module,
in the modules below it, in the JDK, in the framework, or in a library. No class is loaded. Reading a
[`CompiledClass`](../src/jolt/wiring/CompiledClass.java) follows some rules of class files:

- The access of a nested class, and whether it is static, are in the entry about itself in its
  `InnerClasses` attribute. The flags of the file cannot represent private or protected.
- Type arguments come from `Signature` attributes. `TypeRules` substitutes them through the supertypes. The
  supertypes of a type without its arguments have none, as in Java.
- Classes in method bodies are ignored. So are bridges and other synthetic methods, because the
  compiler copies annotations to bridges.

[`DeclarationReader`](../src/jolt/wiring/DeclarationReader.java),
[`ApplicationModelReader`](../src/jolt/wiring/ApplicationModelReader.java),
[`ConfigurationReader`](../src/jolt/wiring/ConfigurationReader.java),
[`ResourceReader`](../src/jolt/wiring/ResourceReader.java) and
[`RouteReader`](../src/jolt/wiring/RouteReader.java) verify at compile time that:

- the Java module has the name of the directory, reads the module `jolt`, and
  requires no JDK module with exported packages that the running process lacks;
- beans are public concrete classes, not inner ones, to which the bootstrap has access;
- each bean has an implicit no-arg constructor or exactly one public explicit
  constructor;
- constructor dependencies on classes inside a module are acyclic;
- the class of a constructor parameter satisfies all bounds of its type variable, which the
  descriptor of the constructor does not show;
- the supertypes of a bean or configuration record do not name an inner class with a type variable that another one
  hides, because class files do not show which is meant;
- a constructor parameter with a generic class of the JDK, a library or Jolt, except `JsonCodec`, has type arguments by which a resource can be selected;
- the type argument of a `JsonCodec` has no wildcards and type variables, and can be converted;
- a reference can be generated for each interface that a constructor asks for, as a
  parameter without `@Direct` or as the element type of a list;
- parameters with `@Direct` have an interface other than `List`, for which an
  implementation can be selected;
- no service, controller or configuration record implements `RouteSource`, which only generated classes do;
- configuration records have a valid prefix, supported types, and defaults that can be converted;
- `@Provides` methods are public and static, have names that differ within a class, a public type of the JDK or a library or `jolt.cache.Cache` as their
  result, which is not a `List` and has accessible type arguments that are not wildcards if it is generic, and only configuration records as parameters;
- route annotations belong to a controller;
- route methods are public;
- route paths begin with `/`, and their parameters are whole segments with different names;
- no two routes of a compilation module match the same requests with the same priority;
- route methods return `HttpResponse<T>`;
- route methods accept at most one `HttpRequest` and one `@Body` parameter, path values that
  all their paths have, and query, header and cookie values, all with supported types;
- `@Default` belongs to a component of a configuration record or to a single query, header or cookie value, and can be converted;
- typed bodies without `@Consumes` or `@Produces` have types that can be converted from or to JSON, and the codecs that these annotations
  name are classes that generated code can use.

`ModuleWiring` itself rejects classes with a name that is reserved for generated ones.
[`BeanOrderer`](../src/jolt/wiring/BeanOrderer.java) validates same-module
constructor ordering and cycles. Such a cycle is an error of the module, so a reload
holds the module back. [`ModuleErrors`](../src/jolt/wiring/ModuleErrors.java)
collects all errors, which prevent the generation. They look like errors of the compiler, so
mistakes do not wait for startup or a request.

Exports are checked only for types of the JDK, whose packages the JVM can hide at run time. For
modules of the application, the compiler checks each name in a source.

Class files have no positions of declarations. When one is needed, for a dependency or an error,
[`DeclarationPlaces`](../src/jolt/source/DeclarationPlaces.java) parses the source and finds the
declaration by its names, and an overloaded method by its place among those with its name. The
sources of all services, controllers, configuration records and classes with `@Provides` methods of a module are parsed in one task, because the start of
the parser takes longer than a small source. A method that the compiler added, such as an accessor
of a record, has the position of its class, and so do all methods with its name. An annotation of
another package with the simple name of `@Consumes` or `@Produces` can take the position of that one.

### 4.3 Generated bootstrap

For each module,
[`BootstrapGenerator`](../src/jolt/wiring/BootstrapGenerator.java) creates
`JoltModuleBootstrap` in the main package of the module, which does nothing if the module declares no
service, controller, configuration record or provided resource. It is one Java source, in which every other generated class is a nested one. In development,
it is in the directory `jolt-generated-source` of the output. This name cannot be that of a package, and Java files below it are never read as sources, so the
output can be in a source root.

[`GeneratedSource`](../src/jolt/wiring/GeneratedSource.java) imports the types that the source names. An import finds a type also if
a class of the application has the name of the first part of a package. If two types have the same simple name, only the first is imported. That is one
whose package a variable of the generated code would hide, if there is any. The bootstrap
declares each object by its name with a method that calls the constructor directly:

```java
context.declare("com.example.visitors.greeting.GreetingService", JoltModuleBootstrap::create0);

private static Object create0(Dependencies dependencies) throws Throwable {
    return new GreetingService(dependencies.require(VisitorStore.class));
}
```

What the object implements and needs is in the model of the module (section 4.5).
For each distinct interface, with its type arguments, to which the constructors of the module
need references, there is a class that forwards its methods:

```java
return new Orders((Notifier) new JoltReference0(dependencies.reference("state.Notifier")));

static final class JoltReference0 implements Notifier {
    private final Supplier<?> implementation;
    ...
    @Override public void send(String argument0) { ((Notifier) implementation.get()).send(argument0); }
}
```

It implements the interface without type arguments, because these can make two methods of it equal, which no class can implement. Each name with
its erased parameters has one method, with the most specific result and the exceptions that all declarations allow. javac adds the bridges for the
others. A method of an interface that is not generic has the types of its declaration, with type arguments and variables, so javac infers nothing and
selects no other overload. An interface with a method that cannot be written this way can only be injected with `@Direct`. So can one whose type arguments give two
different methods the same erased parameters, because one method cannot tell which of them a caller means. The class forwards
`toString`, but not `equals` and `hashCode`, so its identity does not
change with the implementation. A `List<Notifier>` parameter uses the same class:
`dependencies.references("state.Notifier", JoltReference0::new)`. A parameter with
`@Direct` needs no class: `dependencies.implementation("state.Notifier")`. Neither does one with a generic class of the
JDK, a library or Jolt, which, except for `JsonCodec`, only a resource can have:
`dependencies.resource("java.util.concurrent.atomic.AtomicReference<java.lang.String>")`.

For each controller with routes, there is one more class, and the bootstrap declares an
object of it after all others. The object depends on the controller and on the codecs that the
annotations of its routes name, so a missing codec is an ordinary wiring error, which names the controller:

```java
static final class JoltRoutes0 implements RouteSource {
    ...
    @Override public String module() { return "web"; }

    @Override
    public void register(RouteRegistry routes) {
        routes.route("GET", "/api/greet", new RequestValue[] {}, this::handle0);
    }

    private HttpResponse<byte[]> handle0(HttpRequest request, Bodies bodies, Object[] values) throws Throwable {
        return bodies.writeJson(request, () -> controller.greet(request), (JsonCodec) JoltJson2.INSTANCE);
    }
}
```

Its model has no interfaces, so no constructor can receive it. Typed routes add
generated calls to `bodies.readJson` and `bodies.writeJson` around the direct controller
invocation, or to `decode` and `encode` for a named `BodyCodec`. The body is read inside the call that `writeJson` or `encode` makes, so after the client
accepted the format of the response. The JSON methods get a constant with the generated codec, as described below, so the object of the
routes does not depend on it. For each parameterized payload type of a `BodyCodec` there is a subclass of
`TypeRef`, `JoltModuleBootstrap$JoltType0`, whose signature reflection reads.

A `RequestValue` describes a value of the path, the query, a header or a cookie with a `Setting`, as
for a component of a configuration record. The router converts all values of a request before it calls the handler, which takes each from its place in `values` and casts it.

A configuration record is declared with its settings. `Settings` reads them, and calls the
constructor only if all are valid, so generated code needs no branches:

```java
return dependencies.settings().create("mail", "mail.MailSettings",
        new Setting[] {Setting.of("host", ...), Setting.of("port", ...)}, JoltModuleBootstrap::construct0);
```

A resource is declared with a call of its method, whose result must not be null:

```java
return Objects.requireNonNull(Resources.client(dependencies.require(ClientSettings.class)), "...");
```

A constructor parameter of the type `JsonCodec<X>` is no dependency. The generated code passes a constant,
`JoltModuleBootstrap$JoltJson0.INSTANCE`. There is one such class for each type of a `JsonCodec` or of a body that a route converts, and each record, enum, `List`, `Map`
and `Optional` in it, with static methods that call each other directly:

```java
static Item read(JsonInput input) {
    int start = input.openObject();
    ...
    expected: {
        // The usual order without white space, whose names are compared as numbers of eight bytes.
        if (!(input.passed(0x3a22656d616e22L, 7))) break expected;
        nameValue = input.string();
        ...
        complete = input.passedEndOfObject();
    }
    // What is left, in any order.
    if (!complete) {
        JsonMembers members = input.members(RECORD, found);
        ...
    }
}
```

`JsonTypeReader` reads the types from signatures and record components in class files. It follows records with a work list, so a record can
contain itself. Limits for nested type arguments end types that grow without an end. A record with more than 32 components
is read into an array and written by several methods, because the virtual machine does not compile a method with more than 8000
bytes of instructions. The classes are the same in a release.

If a generated class exceeds a limit of class files, that is a compilation error of the module. So is the name of a record component or a method in a
library that Java does not allow, because no source can use it.

Consequently, runtime initialization uses normal constructors and the request
path calls a generated `HttpHandler`. It never scans runtime
annotations, reads constructor metadata, calls `Constructor.newInstance`, or
uses `Method.invoke`.

The generated class exposes a fixed `create(): ModuleBootstrap` factory. Jolt
loads the known class name and links that known signature through
`MethodHandles.publicLookup().findStatic`. Dynamic class loading is unavoidable
for hot replacement; reflective application discovery is not.

A release has another form of the class (section 14).

### 4.4 Changes of the wiring

Generated wiring is method code, which the fingerprint ignores, so the fingerprint must see
a changed wiring elsewhere. It does, because everything from which the wiring is generated counts
in a class of the module or of one below it: annotations, signatures, descriptors, access, and
supertypes. A changed route path or constructor therefore forces Tier 2, and so does an edit of
an annotation that leaves the wiring equal, such as another order. Changes only inside an
application method remain eligible for Tier 1, unless its source file decides whether a provided resource is
reused (section 11.3). Two compilations of a module with equal fingerprints have
models that differ at most in positions and in the names of the modules below it that contain the
classes. These names change only if a package moves, which changes the fingerprints of those modules.

Whatever a generator uses in addition must also count in the fingerprint.

### 4.5 Object model

With the bootstrap, `ModuleWiring` creates a
[`ModuleModel`](../src/jolt/model/ModuleModel.java) from the same data. It lists the
objects in the order of their declarations. Each has:

- its name, which is that of its class, or for a resource that of the class with the method, `#`, and the name of the method;
- the class that errors name, which differs for generated routes;
- all interfaces that a service, controller or configuration record implements, as text with their type
  arguments. A resource lists only its declared type, if that is an interface, and generated routes none;
- its dependencies in the order of the parameters. Each has a kind, a type, a position in the source, and the hint
  that an error gives if the application could provide the type;
- the settings of a configuration record, each with its key, the name of its variable, and a position;
- the declared type of a resource with its type arguments, the modules whose classes these name, and the classes whose source
  files decide whether it is kept.

Classes have the names that `Class.getName` returns, such as `state.Stores$Memory`, so
that they match the loaded ones. The texts of types use them too, because a source name can mean a nested class or one of a
package with the name of the outer class. A dependency on a class of the application has no type arguments, since its only
object fits all of them. A position contains the text of its line, because the
file can have changed since the compilation.

The model exists only in memory. `ModuleLayers` keeps it with the output and fingerprint
of the module, also when Tier 1 replaces them. The types in `jolt.model` depend neither
on the compiler nor on loaded classes.

[`ObjectGraph`](../src/jolt/model/ObjectGraph.java) resolves the models of all modules
before any of their classes is loaded. It rejects the application if a dependency on one
object has none or several, if two different settings have the same variable, or if objects form a cycle. A list accepts any number of
implementations. All missing and ambiguous dependencies are reported together, and a
cycle only if there are none. [`CompileErrors`](../src/jolt/compile/CompileErrors.java)
gives them the form of compiler errors.

[`CreationOrder`](../src/jolt/model/CreationOrder.java) puts each object after its
dependencies, which can differ from the order of the modules, and finds cycles.
`BeanOrderer` uses the same search for a cycle inside a module.

### 4.6 Configuration

[`SettingSources`](../src/jolt/config/SettingSources.java) is a snapshot of the system properties, the
environment variables and the configuration file. It is taken once at the start, so an application
that sets a property does not change its settings. A reload replaces only the content of the file. For tests of
applications, it has only their own file, without properties and variables.

[`SettingsReader`](../src/jolt/config/SettingsReader.java) is the implementation of `Settings` for both forms
of the wiring. All records are created before any other object. It collects the errors of all of them, and the
start or the reload fails after the last record.
[`SettingConverter`](../src/jolt/config/SettingConverter.java) converts the texts, and checks defaults during the
compilation of a module. The build and the process therefore accept the same defaults, except those for a
`Path`, which can depend on the locale of the process. The router uses the same conversion for each text of a request.

Errors never contain the value of a record. Exceptions of conversions and constructors are therefore not kept as
causes, and only the class and place of the latter are reported.

[`EndSettings`](../src/jolt/config/EndSettings.java) converts the limits for the end of the process. It gets their defaults from
its caller, because `jolt.config` does not depend on `jolt.lifecycle`. The start checks them before it creates any object. A reload
only reports that a changed one needs a restart.

`jolt.config` can read the file again, but knows neither versions nor modules. `jolt.reload` compares the texts of
two snapshots.

## 5. Objects and components

### 5.1 Container

[`RuntimeApplication.java`](../src/jolt/runtime/RuntimeApplication.java) creates and
owns the objects that generated code declares through `ModuleContext`. It knows nothing
about HTTP.

Loading a module only collects its declarations, which must be the objects of its model.
Once all modules are loaded, the container creates the objects in the order of the
resolved graph: configuration records, resources, and then all others. Constructors can change preserved objects, so the graph is resolved
before any of them runs. A component finds its errors, such as a duplicate route in two
modules, only afterwards.

Each parameter for a reference to a single implementation has an
[`ImplementationReference`](../src/jolt/runtime/ImplementationReference.java), which
leads to the implementation. References of new objects are complete before
their constructor runs. Those of preserved objects are switched together with the
publication of the new snapshot, after everything that can fail. A direct parameter
has no such reference, because its object is recreated with the implementation.

Each list parameter has an
[`ImplementationList`](../src/jolt/runtime/ImplementationList.java), which holds an
immutable set of elements with one reference for each implementation. A reload prepares the
next set, which keeps the elements of objects, by their names, that still implement the
interface, and replaces the whole set at publication. The list keeps the
function that makes an element, because later reloads can add implementations.

The target of a reference and the elements of a list are each a
[`SwitchedValue`](../src/jolt/runtime/SwitchedValue.java). Each container has an
[`ObjectVersion`](../src/jolt/runtime/ObjectVersion.java), to which the requests belong that
start in it. A scoped value binds it to the thread of the request. Publication has this order:

- The previous version receives an immutable map with the value that every reference and list of the
  preserved objects had until then, also if it stays the same.
- All values change to those of the candidate.
- The engine publishes the new snapshot, so later requests belong to the new version.

A read takes the newest value first and then looks for an entry in the version of its request. If the newest
value was already changed, the map is therefore visible. A reference or list of that version without an
entry can no longer change, because its object was not preserved or its element left the list. One map is thus
enough for a request that spans several reloads. A read outside of a request returns the newest value.

The current version, its container and its loaders refer to nothing that only an earlier version uses. The
classloaders of that one can therefore be collected when its last request ends, unless the application
still refers to its objects or they wait to be closed.

Objects are keyed internally by their names in the model. The generated code
still calls a generic, typed API:

```java
dependencies.require(VisitorStore.class)
```

The graph finds the object for the class, which can be a resource. A resource with a generic class is found by the text of its
type, because a class object has no type arguments. There is no user-authored string key or cast. A name key is necessary because
the stable runtime cannot statically depend on reloadable application classes,
and class identities change when a layer is rebuilt.

The container also records which module declared each bean. A candidate container
copies the beans of preserved modules, then adds rebuilt modules without mutating the
active container. Bootstrap contexts detach from the container after initialization.

It takes over a reused resource also from a module that is recreated, and then does not call the method that is
declared for it. A new resource is rejected if its class belongs to an application module. One that implements `AutoCloseable` is
also rejected if it is the object of another resource of the candidate or of the running version, because it would be closed
while that one is in use.

### 5.2 Closing

Services, controllers and resources that implement `AutoCloseable` are closed when no version uses them. Nothing is generated for that: the
runtime checks the objects. Log lines have the names of the model. A [`ClosingGroup`](../src/jolt/lifecycle/ClosingGroup.java) selects the closeable objects of a list
in creation order, closes them in the reverse, and refers to no other object.

[`ApplicationVersions`](../src/jolt/reload/ApplicationVersions.java) owns the published snapshot. Each version of the objects
counts its requests. All snapshots with the same objects share this count, also after Tier 1.

- Publication adds the previous version to a queue, with the group of its objects that the new one does not contain.
- After a publication and after each request, versions without requests leave the front of the queue, and their
  groups can be closed. An object can belong to several versions, so each one waits for all earlier ones, also if they
  have nothing to close.
- The groups are closed one after the other in a separate thread, because an older object can use one that a later version
  replaced. A group that exceeds the limit for closing continues, but no longer delays the next.
- The group of a rejected candidate is closed at once, before the reason is logged. No other version has its objects.

One lock covers entering and leaving a version, publication, the start of a group and the end of the engine. It is never held
while application code runs, so a constructor that calls `System.exit` cannot block the end.

The order in a group is that of the object graph, not that of the creation in time: a reload can recreate an
implementation and preserve its consumer, which is then older and still must be closed first. At the end, all remaining groups form one
group, earlier versions first. It waits up to half of the limit for groups that are already being closed, because their
objects can use its own.

#### Replaced classloaders

Publication also notes the classloaders that the new version does not have, with weak references. They are released together with
the objects of their version. [`ReplacedLoaders`](../src/jolt/reload/ReplacedLoaders.java) decides which modules to report:

- A check is due when a module has three released classloaders in memory that no earlier check has noted. One without a result counts
  as an earlier one. The closing thread runs it when no group waits, without the lock. If there is nothing to close, a thread is started only for a due check. If the
  JVM cannot create it, the check stays due, and the next version without requests tries again.
- It requests one collection. If the number of a module is at least three and higher than in the previous check, it waits 100 ms and requests
  a second one. The first can still find a reload, request or closing that has just ended, and only starts the actions of
  a `Cleaner`.
- Before each collection, [`ClassUnloading`](../src/jolt/reload/ClassUnloading.java) creates an unreachable classloader with
  a class. If the collection does not free it, the check has no result. Options of the JVM can keep all classes, or free
  only other objects.
- After the end of the engine has begun, no check starts. A running one tests this before the second collection and before it logs.

Without the collection, a classloader in memory would prove nothing, because the JVM rarely frees them. A check for every
reload would pause requests each time. The imports of a module do not tell whether it is the cause, because objects refer to others in both
directions through references and lists.

### 5.3 Components

A component turns the objects of an application into a view that others use. The web
router is the only one so far. `ReloadEngine` receives a function that builds the view
from an [`ApplicationObjects`](../src/jolt/spi/ApplicationObjects.java), which lists the
objects of a type in module order. It knows nothing else about the component:

- The view of a candidate is built after all its objects exist. If that fails, the
  candidate is rejected.
- The view is published together with the application. `ReloadEngine.use` calls with it
  in the version to which it belongs. The caller does not keep it.
- Tier 1 keeps the view, because the objects stay the same. A component therefore calls
  no method of an application class while it builds the view: a changed result would
  not reach it. At that time, references also still lead to the previous
  implementations.

### 5.4 Router

[`Router`](../src/jolt/web/runtime/Router.java) is the view of the web component. It
collects the routes of all generated `RouteSource` objects. A route has a method, a
[`RoutePath`](../src/jolt/web/spi/RoutePath.java), its values, a direct `HttpHandler` and the module that declared
it. Preserved route objects register their routes again in each new router. They keep no
reference to a router, so an old one does not stay reachable.

The routes of each method are sorted by their segments, with a parameter after every literal. `Router.dispatch` takes the
first one that matches, converts its values with `RequestValues` and makes one interface call. A path value that is not valid gives
`404`, and any other that is missing or not valid `400`.
`HEAD` falls back to the corresponding `GET` handler; the HTTP adapter omits
the response body. A known path with an unsupported method returns `405` and an
`Allow` header that includes implicit `HEAD`. `NegotiatedBodies` validates request
`Content-Type` and response `Accept` before codec calls, producing `415`, `406`,
or `400` without invoking the controller when conversion cannot proceed.

## 6. Source graph

[`SourceGraph.java`](../src/jolt/source/SourceGraph.java) owns
all graph algorithms. [`SourceTree`](../src/jolt/source/SourceTree.java) finds the files: a directory in the source root is a module if it
has Java files in `src/main/java`, any other Java file is outside of a module, and hidden files, generated source and `src/test` are left
out. All other regular files in its `src/main/resources` are resource files. `SourceWatcher` uses the same search, so it signals exactly for the
files that a reload reads or rejects.

A [`ResourceFile`](../src/jolt/source/ResourceFile.java) has the name for lookups, which comes from the names in the directories, and a digest of the content instead of the
content. A file is read again only if its size, its modification time or its change time differs, or if it changed less than a second before it was
read. `ApplicationSources.graph` rejects a name in two modules, because a release has one file with each name.

A module owns the packages that its sources declare, and its main package, which contains the generated bootstrap. This is the
longest package that is equal to or above all others of the module. `SourceModule` has it, derived once from the
sources without tests, and `ModuleModel` passes it on. The name of the module is not used for it, because packages usually begin with a reversed
domain name, and a setting for it would have to be kept equal to the sources by hand.

Each `.java` file of a module is read once, as UTF-8. Directories and dangling links
with that extension are ignored. [`SourceNames`](../src/jolt/source/SourceNames.java)
then takes the package, the imports, the `requires` directives and all other qualified
names from the syntax tree of javac's parser. It resolves nothing: symbols exist only
after a module is compiled against its dependencies, which the graph has to find first.
A class of another module can be used without its name only through a class that is
named, so the names are sufficient.

Parsing 500 files takes about half a second in a new process. A reload therefore takes
over each `SourceFile` whose path and text did not change, with its names.

The graph is built in these steps:

- [`ApplicationSources`](../src/jolt/source/ApplicationSources.java) fails if a Java file belongs to no module. It then finds the errors of
  single modules: a source that the parser cannot read, a source with code but without
  a package, a package reserved for the JDK or Jolt, a package of a library, packages without a common start, and
  a main package that is reserved or in a library. The JDK packages
  are those of the boot layer, exported or not.
- [`PackageOwners`](../src/jolt/source/PackageOwners.java) assigns each package to its
  module, and fails if it has several, or if a main package belongs to another module too. No name leads to a main package
  without sources.
- `SourceGraph` finds the imports of each module: imported and qualified names in
  packages of other modules, `import module` with the name of one, and the `requires`
  directives in its `module-info.java`.

An imported name belongs to the owner of its longest package, unless the whole name is
a package. If more than a type
follows that package, as in `com.acme.Greeting.Style`, the package must have a source
with the name of the type. Otherwise the name could be that of a missing package,
such as `com.acme.jobs.Jobs`. An edge to the owner of `com.acme` could then report a
cycle that does not exist.

A qualified name outside of an import always needs a source with the name of the type.
Otherwise `state.count` with a variable `state` would lead to a module `state`. Only
public types can be used in another package, and those have such a source.

Depth-first topological sorting follows. An active node encountered twice identifies
a cycle and produces a path such as:

```text
dependency cycle: greeting -> state -> web -> greeting
```

In the rest of this document, the imports of a module include its requirements and the
qualified names in its code.

Without symbols, a variable that is named like a package, and has a member that is
named like a source of that package, creates an edge that is not needed. In rare cases
this reports a cycle that does not exist.

`dependenciesOf` computes the transitive module path and loader closure for one
module. `dependentsOf` computes the upward affected set for Tier 2, to which
`ReloadEngine` adds the modules that use a recreated object or a newly opened resource
directly, and their dependents.

`changesTo` compares two graphs by module name, imports, the path and text of
every source file, and the resource files, which are reported apart because they need no compilation. Added modules count as changed. An importer of a removed module
loses that import, so it counts as changed too, and the dependents of the changed
modules cover everything that must be compiled again. A parameter for a single
implementation that loses it is found later, when `ObjectGraph` resolves the
application.

## 7. Compilation

Each module is compiled from the text that was read for the graph, so an edit during a
reload cannot mix two versions of a file. Modules compile in topological order
and see only:

- `work/jolt.jar`, containing the stable API and SPI;
- compilation outputs of its transitive dependencies;
- the libraries of the application.

It cannot accidentally compile against an upper or unrelated module. This
matches the runtime classloader restrictions.

Every module is compiled as a Java module, with the framework and the lower
outputs on the module path. The class path has only the libraries. The framework is an automatic module
named `jolt`. If the sources contain no `module-info.java`,
[`ModuleDeclarations`](../src/jolt/compile/ModuleDeclarations.java) supplies one that
requires the framework, the lower modules, and every JDK module that code on a
class path can use. After the compilation, it adds an export to the compiled
declaration for each package with a class. Such a module therefore behaves as on a
class path, and a module with a declaration can require it.

Libraries are not modules for the compiler, also if they have a declaration, so their names and packages cannot
conflict as those of modules do. Options let the compiled module and every lower one read the class path: the compiler
looks up a type in a class file from the module of that class. Another option adds the JDK modules, because a
library can use one that no module requires.

The compiler starts plugins that it finds in its class path or in that of the process. [`CompilerFiles`](../src/jolt/source/CompilerFiles.java)
therefore gives it a class loader with only the classes of the JDK, also for tasks that only parse.

The JVM stays warm. `JavaCompiler` runs `javac` in-process, and the JDK
class-file API reads the compiled classes for the wiring and for classification.

Each process keeps its compilation output in its own directory under `work/out` and
stages it in one under `work/tmp`. Both remain after it ends, also if it was killed.
Each start deletes those of processes that have ended, which no longer hold the lock in their directory, and nothing
without such a lock file. Failed output
never replaces the last good classes.

## 8. Module classloaders

[`ModuleLoader.java`](../src/jolt/runtime/ModuleLoader.java) creates one loader per
source module. Its resolution policy is:

1. Classes in the packages of its own output come only from there.
2. Classes in the packages of its transitive dependencies delegate to the
   corresponding module loader.
3. Classes of the framework, the JDK and libraries delegate to the parent system loader.
4. Resource files are found by their exact names in a map: those of its own module, then those of its transitive dependencies, then those of the
   parent. Loaders of dependencies are not asked for other files, so none of the parent is found twice.

Each loader defines its classes in its unnamed module. The compiled declaration is
never loaded, so exports are enforced only by the compiler.

Therefore two builds of `com.example.visitors.greeting.GreetingService` belong to different types
if their module loaders differ, even though the binary name is identical.
Dropping the final strong references to a loader makes its class definitions
and instances eligible for garbage collection.

The agent adds the JARs of [`Libraries`](../src/jolt/library/Libraries.java) to the system loader before the first
module is compiled and the HTTP server is created. `DriverManager` and `ServiceLoader` then behave as with an ordinary
class path, except that a library cannot find classes of modules by name. The JARs cannot be removed again, so a change
needs a restart. A module cannot have a package of a library, because its own loader would hide the
classes of the library there.

All class files of modules are eagerly defined when a layer is built. Tier 1 can therefore
find the existing `Class<?>` for every new definition without reflective
search.

## 9. HTTP host

[`HttpHost`](../src/jolt/http/HttpHost.java) creates one JDK `HttpServer`.
[`ListenerSettings`](../src/jolt/http/ListenerSettings.java) takes its address and port from the
configuration when the server starts. By default they are `127.0.0.1` and 8080. A reload only
reports that a changed one needs a restart. The server uses a virtual-thread executor and owns exchange/request/response
adaptation.

The socket belongs to the stable layer, never to `DashboardController`. An
application reload replaces the router or the code behind it; it does not
close or rebind the listener. This is why health traffic continues through
both reload tiers.

Request handling:

```text
HttpExchange
  -> read the whole body into a stable HttpRequest
  -> take the published snapshot
  -> Router lookup and conversion of the request values
  -> direct HttpHandler invocation
  -> stable HttpResponse
  -> write exchange
```

Reading the body before taking the snapshot keeps a client that stalls from keeping
an earlier version in use. Each body stays in memory during its request, without
a limit on its size or on the time that it takes to arrive.

Requests do not wait for reloads. Each one takes a lock for a moment when it starts and when it ends, reads one snapshot from
[`ReloadEngine`](../src/jolt/reload/ReloadEngine.java) and uses its router and its version of the
objects until it ends, while reloads compile, create objects and publish. Of the steps of a reload, only
the replacement of methods in place pauses them, for a moment. The collections of a check for
[replaced classloaders](#replaced-classloaders) pause them too.

`HttpHost.stop` lets running requests finish within a limit. The server of the JDK then refuses new connections, but still accepts
requests on open ones, which get `503`. `HttpHost` counts the requests itself, because the JDK waits for the whole limit
after a client that disconnected before its response was complete. The JDK accepts only whole seconds, so its own limit is rounded up. Requests count from the time when their body is
complete, so a client that stalls does not delay the stop.

## 10. Change detection

[`SourceWatcher`](../src/jolt/source/SourceWatcher.java) scans the metadata of Java and resource files
every 5 ms, and that of the configuration file and of `libraries.txt`, which can be absent. A stamp contains the size, the modification time, and the change
time, which programs cannot set. When the current map differs from the last
accepted snapshot, it signals a reload.

The signal carries no paths. `ReloadEngine` scans the sources and compares their
text with the running application, so a rejected edit stays pending until it is
fixed or reverted, and saving the same content changes nothing. Before that, it compares `libraries.txt` with its text at the
start and at the previous reload, and logs a change. The first
settled poll signals even when nothing changed, which applies edits made during
initialization.

This is deliberate. macOS `WatchService` latency measured poorly for the PoC,
while metadata scanning of this tiny source tree is sub-millisecond and
predictable. Most edits signal at the next poll, because responsiveness is
the experiment.

Some programs save by removing or emptying a file before writing it again. A path
that vanished, or that is empty and new or changed, therefore holds every signal
until it has content again or has stayed so for 100 ms. Others write a temporary file and move it over the original. A new path in
`src/main/resources` therefore holds every signal in the same way, until it is gone or has existed for 100 ms, because every name can be one of a resource
file there. Each path has its own
wait. Other edits wait with it, because a reload reads the whole tree.

A failure to list or read sources, or any unexpected error, keeps the accepted
snapshot and the waits. The next poll tries again, and repeated failures are
logged once. Only a fatal JVM error, such as lack of memory, ends the loop.
`DevLoop` then logs it and halts the process with status 1, so that old code does
not keep serving. It does not wait for shutdown hooks registered by the
application, which may never finish after such an error.

`SourceRoot` resolves links in the source root once, at startup.

Every poll lists all directories in the root that are not hidden, except those with tests. On one Mac, this took 0.8 ms for the demo and
55 ms with 10,000 other files in 500 directories. With 10,000 small resource files and 100 MB in ten large ones, it took 180 ms, a reload of a method
in another module 300 ms, and one for a changed resource file 340 ms. Larger projects would require a native recursive watcher or incremental index.

## 11. Change classification

When the set of modules is the same, and each can use the same others directly or
indirectly, Jolt compiles
the changed modules to staging, dependencies first. After each one it computes the
`ModuleFingerprint`: one SHA-256 digest per class file, including the compiled
module declaration, taken after removing the
parts that can change while existing objects and compiled importers stay valid.

- If the fingerprints of all changed modules are equal, they use Tier 1 together, unless a provided resource must be
  opened again (section 11.3), or a resource file or a setting changed.
- The first different fingerprint selects Tier 2 for all changed modules and their
  dependents. The remaining ones are compiled against the staged outputs.

Added or removed modules, changes in the modules that one can use, and runs without the
agent use Tier 2.

The removed parts are:

- the code of every method except constructors and static initializers;
- line numbers, local variable tables, the source file name, and stack maps;
- the values of private static constants, which only classes from the same
  source file can inline and which are redefined together with them;
- `InnerClasses` entries about types other than the class and its direct
  members, and the order of the remaining entries. Both depend on which types
  method bodies use.

Everything else counts, so an unforeseen difference recreates the module. The
comparison includes the generated classes, but a changed wiring is visible in the classes
from which it was generated (section 4.4).

Known limits:

- A constructor, initializer or `@Provides` method may call a method or lambda of any module, also of
  an upper one through an interface. If a Tier 1 reload changes that method,
  lambda, or a private constant it uses, existing objects and static fields keep
  the old result.
- Values that methods stored before the edit stay stored, and a method already
  running finishes with the old code.
- Swapping two lambdas or anonymous classes of the same shape inside one method
  gives objects created earlier the other body.
- Reflection on a private static constant returns the old value after Tier 1.
- Edits to `throws` clauses and class-file annotations use Tier 2 although the
  JVM could redefine the class, because importers and reflection may depend on
  them, and the wiring is generated from the annotations of Jolt. Reordering members
  also uses Tier 2.

An edited module that does not compile is held back: the candidate takes its
running sources, or leaves a new module out. Modules with a source that cannot be
parsed, with a package that is missing, reserved or in a library, or with packages without a common start are held back together before the graph
is built, because their errors can hide imports of them. Imports and order are computed again after each compilation error,
and the choice is repeated without compiling the staged modules again. They
precede the held module in dependency order, so their outputs stay valid. The
exceptions are modules whose imports changed, because a package returned with the
held module, and their dependents. These are compiled again. A module
counts as edited only if its own sources differ. If any other module does not
compile, including the running version of a held one, the whole reload is rejected.

The published graph contains the running sources of held modules. The next
reload therefore still finds their edits on disk and tries them again.

A reload reads the configuration file before the sources. A module of both versions is affected if one of
its records in the candidate gets another text than in the running version. The source of a text does not
matter. An affected module forces Tier 2, for the changed modules too, and is recreated with its
dependents from the running outputs. If no source changed, or all edits are held back, the new values are applied to
the running sources. A changed default is an edit of a source.

### 11.1 Tier 1

For compatible changes in one or more modules:

1. Compile each changed module once into staging.
2. Verify that every fingerprint is unchanged.
3. Move staged outputs to unique versioned output directories.
4. Prepare a new snapshot that points at those output versions.
5. Build the `ClassDefinition` values of all modules and call
   `Instrumentation.redefineClasses` once, through
   [`Agent.java`](../src/jolt/runtime/Agent.java). The JVM replaces all of the
   classes or none.
6. Atomically publish the updated snapshot.

No loaders, objects, handlers, or state are replaced. Existing method
references invoke the redefined method bodies because the underlying class
identity remains the same.

### 11.2 Tier 2

For any other change:

1. Compute changed modules plus all transitive dependents. Removed modules are
   left out of the candidate, with their loaders, beans, routes, and outputs.
2. Compile every affected module, dependencies-first, into staging.
3. If a compilation fails, hold the module back or abort without mutation.
4. Resolve all dependencies from the models of the staged and the preserved modules. An
   error rejects the reload.
5. Add the modules with changed settings or resource files and their transitive dependents. Decide which resources are
   reused, and add the modules that receive one of the others by its class or directly, with their transitive
   dependents. Then add every module with a direct parameter whose implementation, except a resource, belongs to a recreated
   module, and its transitive dependents, until none is missing. Last, open the resources again whose type
   arguments name a class of a recreated module (section 11.3).
6. Copy the changed resource files of recreated modules, and move staged outputs to unique versioned output directories.
7. Copy preserved loaders, instances, reused resources, fingerprints, models, and outputs into a
   candidate snapshot, then create candidate loaders and collect the generated
   declarations, bottom-up.
8. Create the objects, configuration records first and then resources, and let the component build its view from them.
9. Seal the candidate container. Keep the present targets of references and lists in the previous version for its requests,
   switch those of preserved objects to the new implementations, and atomically publish the complete snapshot.
10. Release the replaced classloaders and close the replaced objects once no request can use them. The reload waits neither for that
    nor for a [check of the classloaders](#replaced-classloaders).

A greeting API edit affects `[greeting, web]` while preserving `[state]`. A
state API edit affects `[state, greeting, web]` and resets the in-memory state.

[`ResourceCopies`](../src/jolt/reload/ResourceCopies.java) gives a module with changed resource files a new complete directory below `.resources` in the output.
Files and whole directories that are equal to those of the running version are linked to its copies, so relative addresses inside of a module
work, and the cost depends on the files beside a change and not on all. The digest is computed again while a file is copied. If it
differs, or the file is gone, the reload publishes nothing and fails like one that cannot read a source, so the watcher repeats it. A version therefore never has a
mixture of files that were not read together, and later edits do not reach running requests. The start copies the files before the
first compilation, because that takes the longest time.

The modules added for settings, resource files, provided resources and direct parameters are not compiled. The candidate contains
their running sources and those of their dependencies, so new loaders read their
running outputs. The graph of the candidate decides which modules are added, because an
edit can move an implementation to another module. All are known before the first loader
is created, because a loader delegates to those of lower modules. Loading runs no
constructor or static initializer of the application.

Modules compiled before Tier 2 was selected are reused. Jolt compiles the same
version of a module only once in one reload, unless holding another module back
changes its imports or those of its dependencies.

### 11.3 Provided resources

[`ResourceChanges`](../src/jolt/reload/ResourceChanges.java) compares the resources of the running version and the candidate
before staged outputs are moved. A resource is reused if the candidate has one with the same name, and all of these are equal:

- the modules and classes whose source files count for it: that of the method, its records, and the enums in them;
- the content of these files. [`SourceContent`](../src/jolt/compile/SourceContent.java) reads it from the class files with the
  same package and `SourceFile` attribute, including the code of all methods, and without that attribute and debug data;
- the texts of the settings of its records.

The fingerprint cannot decide this, because it ignores method code, and because it covers the whole module. A module that was not
compiled has the same output in both versions, so nothing is read for it. The output of the running version always has the
content with which its resources were opened, because every other content replaces them. For the same reason, a resource that
is not reused excludes Tier 1.

A changed file belongs to a module that is compiled again. The module of the resource is that one or depends on it, so it is
always among the recreated ones. Modules that receive the resource itself can be anywhere in the graph, so they are added
separately.

The type arguments of a resource can name application classes, of which it can have objects. Such a resource is also opened again if the
module of one of these classes is recreated for any reason. This is decided last, when all recreated modules are
known, and adds none: every module that names the type depends on that of the class, and so does the module of the resource. A
request on an earlier version keeps the old object, so no request finds an object with another version of a class that the type names.

### 11.4 Rejected reloads

An error in the format of the configuration file ends a reload before the sources are read. An invalid value
is found when the records of the candidate are created. In both cases the running version keeps its
snapshot, so the change stays pending.

Java files outside of a module, forbidden resource files, graph cycles, packages and names of resource files with several owners and
sources that are not valid UTF-8 are detected before Jolt adopts the new graph. A cycle or a second owner can also appear
when an edited module is held back. Compilation errors in modules that were not edited, including those that
still import a deleted one, and errors in the dependencies between objects occur against
staging directories. Class loading, constructor, generated bootstrap, route, and
output-promotion failures occur against a separate candidate. A stack overflow in
application code counts as such a failure. In each case the active snapshot keeps serving.
The objects of a failed candidate are closed, and its output versions and copies of resource files deleted.

Application constructors can still cause arbitrary external side effects or
mutate preserved objects. Jolt can make publication transactional,
but it cannot roll back user code side effects. An object can undo its own ones when it is closed.

## 12. Profiling

Every reload records:

- `scan`: source discovery and graph validation;
- `compile`: warm in-process compilation;
- `fingerprint`: class-file normalization and hashing;
- `apply`: redefinition or loader/container replacement;
- `total`: wall time for the complete reload. If the reload is rejected, this includes the closing of its objects.

Typical output from the integration run is:

```text
profile: tier-1 scan=1.64ms compile=44.60ms fingerprint=1.05ms apply=10.95ms total=61.41ms
profile: tier-2 scan=1.25ms compile=182.53ms fingerprint=5.97ms apply=4.74ms total=196.37ms
```

The dominant cost is compiler work, not file detection or handler activation.
Measurements are made in the already-running VM; they do not include JVM
startup. OS caches, JIT state, source size, and hardware still affect results.

### Requests during reloads

These latencies of `/api/greet` come from a copy of the demo whose sources changed every 600 ms, 13 times for each kind of
reload. The requests were sent at a fixed rate, and each latency counts from the time at which the request was due, so it
includes pauses. The client ran on the same computer, with 10 processors and macOS. The demo still built its
JSON from texts.

| Requests each second | Sources | Median | 99% | 99.9% | Slowest |
|---|---|---|---|---|---|
| 1000 | unchanged | 0.54 ms | 0.85 ms | 5.3 ms | 8.1 ms |
| 1000 | method body of `greeting`, Tier 1 | 0.50 ms | 2.6 ms | 8.7 ms | 10.1 ms |
| 1000 | `web` recreated | 0.51 ms | 1.1 ms | 9.6 ms | 12.5 ms |
| 1000 | all modules recreated | 0.51 ms | 1.0 ms | 9.1 ms | 11.9 ms |
| 5000 | unchanged | 0.13 ms | 0.33 ms | 2.4 ms | 5.3 ms |
| 5000 | method body of `greeting`, Tier 1 | 0.13 ms | 1.3 ms | 6.6 ms | 7.9 ms |
| 5000 | `web` recreated | 0.13 ms | 0.28 ms | 7.5 ms | 11.0 ms |
| 5000 | all modules recreated | 0.13 ms | 0.35 ms | 8.3 ms | 11.8 ms |

No request failed. The JVM stopped all threads for 7 to 8 ms in the median to replace methods, and for 8 to 10 ms in the median for the
collections that look for replaced modules in memory. The publication of a new version needs no such pause. The pause of a collection
grows with the objects in memory, which are few in the demo.

## 13. Deterministic proof

The [`Makefile`](../Makefile) `demo` target builds Jolt, copies `examples/visitors` to a
scratch tree, chooses a temporary local port, starts the stable server, and
sends 200 health probes while applying five fixtures.

1. [`test/fixtures/1_greeting_body`](../test/fixtures/1_greeting_body) changes only behavior and
   takes Tier 1. All three instance IDs survive.
2. [`test/fixtures/2_greeting_api`](../test/fixtures/2_greeting_api) adds `mode()`. Greeting and
   web rebuild; state identity and accumulated score survive.
3. [`test/fixtures/3_state_change`](../test/fixtures/3_state_change) adds `generation()`. The full
   application DAG rebuilds and counters reset.
4. [`test/fixtures/4_bootstrap_failure`](../test/fixtures/4_bootstrap_failure) makes the rebuilt
   web constructor reject its new greeting dependency. Candidate activation
   fails after greeting activation, and the previous routes, instances, and
   state keep serving. Restoring the source then matches the running application,
   so nothing is compiled.
5. [`test/fixtures/5_cycle`](../test/fixtures/5_cycle) imports `web` from `state`. The cycle is
   rejected and the previous application keeps serving.

The `test` target runs the JUnit tests in `test/jolt/` and the tests of the demo at the same
time as this sequence. When all have succeeded, it also asserts generated method routing,
route aliases, typed input and output, content negotiation failures, identity
transitions, profiles, cycle rejection, and zero health failures.

## 14. Release build

[`Release`](../src/jolt/Release.java) is a command that builds one executable JAR.
[`ReleaseBuild`](../src/jolt/release/ReleaseBuild.java) discovers, checks and compiles the
modules with the code that development uses, and resolves the same `ObjectGraph`.

### 14.1 Wiring

A release has no container. The bootstrap of a module is generated in the form
[`Wiring.RELEASE`](../src/jolt/wiring/Wiring.java): one method for each object of the
model, with its index in the name, instead of declarations.

```java
public static Object create0(Object dependency0, List<?> dependency1) throws Throwable {
    return new Orders((Notifier) dependency0, (List<Task>) dependency1);
}
```

The parameters have types that every package can use, because the constructor can need a
type that is visible only in its module. Models, diagnostics, and the classes for routes and
types are the same in both forms. There are no reference classes.

[`ApplicationSource`](../src/jolt/release/ApplicationSource.java) generates the source of
`jolt.application.Main`, which calls these methods in the creation order of the graph. It
passes the implementation itself for an interface, and an unmodifiable list for a list. A
module does not have to export its bootstrap, because all classes are on one class path. The
calls are divided into several methods, because one can have at most 64 KB. The constant pool
of the class still limits an application to roughly 40,000 objects, and that of a bootstrap
a module to roughly 10,000. The main package of a module can start with the name of a class in `java.lang`, which hides it in the main class. A small class that
imports its bootstrap then passes on the calls.

[`SourceCopies`](../src/jolt/release/SourceCopies.java) writes the generated source to a directory beside the JAR.

The alternatives were a small container that runs the bootstraps of development, and one
generated class without bootstraps. The container would need the resolved graph at run time
and be a second implementation of `Dependencies`. One class could not use types that are
package-private.

### 14.2 Compilation and JAR

Modules are compiled against a JAR with only the framework packages of a release, so the use
of any other package is an error in the source. After an error, the modules that do not
depend on a failed one are still compiled.

[`ReleaseJar`](../src/jolt/release/ReleaseJar.java) sorts the entries and gives them one
fixed local time, so equal content gives equal bytes. Resource files are streamed into it, and one that no longer has the content that was read ends the
build. A file with a name that the JVM reads itself, such as the manifest, a signature or a class, is rejected with the sources. The writer leaves out `module-info.class`,
which has no meaning on a class path.

The build works in a new directory beside the target and moves the finished JAR over the
target in one step. An interrupted build can leave the directory `.jolt-release-*` behind.
Its name is hidden, so discovery skips it if the target is in the source root.

[`LibraryCopies`](../src/jolt/release/LibraryCopies.java) copies the libraries to the working directory and compares their
checksums there. After everything else succeeded, it moves each that is missing or damaged in the directory beside the target
to its place there, and then the JAR replaces the earlier one. The names contain a part of the checksum, so
the copies of an earlier JAR stay valid if the build ends in between.
`Class-Path` in the manifest names them. One JAR with the content of all would break signatures and need rules for equal
files, and the JVM has no classloader for JARs in a JAR.

### 14.3 Start

The JVM ignores a missing library, whose classes would then fail at their first use.
[`PackagedLibraries`](../src/jolt/launch/PackagedLibraries.java) therefore opens each one first. This is early enough, because
the generated main class names no types of libraries.

[`Launcher`](../src/jolt/launch/Launcher.java) then reads the configuration, lets the main class create all
objects, and starts the router and the HTTP host if an object is a `RouteSource`. The main class passes each object to the launcher
right after its creation, a resource with its name. The launcher keeps them reachable and can close those of a start that fails or is interrupted.

[`ApplicationProcess`](../src/jolt/lifecycle/ApplicationProcess.java) is the same for a release and the development loop:

- It registers one shutdown hook before anything starts. The hook stops the HTTP host and then closes the objects. It does so
  in a daemon thread and waits for that within a limit, because output that nobody reads could block it. For the same reason, it reads
  the limits without the lock that is held while the server starts and logs its address.
- [`EndLimits`](../src/jolt/lifecycle/EndLimits.java) derives this limit from those for requests and for closing. The defaults apply until the
  settings are read, and an end that has begun keeps its limits.
- A failed start and an end during the start exclude each other. What happens first decides. After a failure, the
  objects are closed and the process halts with status 1, without waiting for threads or shutdown hooks of the application, and the
  hook only waits for that. After an end, no server starts any more, and a failure is not reported.
- After a fatal error of the JVM, the process halts with status 1 without closing anything.

An interrupted release refuses further objects, so its start stops after at most one more constructor of a service or controller, or `@Provides` method. In
development, the objects belong to the engine only once they are published or the start has failed.

The JVM loads each class at its first use. An error in the wiring still cannot appear then,
because the graph is resolved during the build and all objects exist before the first
request. Loading every class at the start would find only missing supertypes in addition.

## 15. Tests of applications

[`Tests`](../src/jolt/Tests.java) is a command that compiles and runs the tests of an application. It uses the discovery, the
compiler and the wiring of a release, but not the development loop.
[`TestCommand`](../src/jolt/testing/TestCommand.java) has its steps from the sources to the results.

### 15.1 Compilation

Test classes are in the package of the code that they test, so they are compiled as an addition to their module, like with the
option `--patch-module` of javac. [`TestCompiler`](../src/jolt/compile/TestCompiler.java) gives javac the sources from memory and the
finished classes of the module. The output of the module itself never contains tests, and its sources cannot use `jolt.test`.

[`TestReader`](../src/jolt/wiring/TestReader.java) reads the annotations from the class files, as for services and routes.
[`TestBuild`](../src/jolt/testing/TestBuild.java) resolves the objects of each test class with the `ObjectGraph` of the application, and
generates Java source from the result:

- A runner for each test class, in the same package. It creates the objects through the bootstraps of the release and
  calls constructors, setups, tests and teardowns directly.
- The class `JoltModuleTests` for each module, which lists its test classes.
- The class `jolt.tests.TestMain`, which is the only main class. Its arguments select modules, classes or tests.

The class `JoltModuleTests` is in the main package of the module. The codecs for types of JSON files are nested classes of `JoltTestJson` in the package of the tests, from the same `JsonGenerator` as
for the application. All generated source is in `work/tests`.

This source is compiled on a class path, where it can reach bootstraps in packages that a module does not export. javac checks
that the elements of a list of cases fit the parameter of the test.

### 15.2 What is compiled and run again

[`OutputStore`](../src/jolt/testing/OutputStore.java) keeps each output in a directory whose name ends with its key, such as `greeting/tests-<key>`:

| Output | Its key covers |
|---|---|
| Classes of a module | Its sources, and the fingerprints of all modules below it |
| Test classes of a module | Their sources, and the fingerprints of the module and all others that they use |
| Generated source of a module | Its text, the classes of the tests, the JSON files, and the fingerprints of the module, the modules that the tests use, and those whose objects are created |
| Resource files of a module, as a JAR | Their names and content |
| Pass of a module | The bytes of all classes of the application and the tests that the process can load, their resource files, the test settings and the JSON files |

Every key also covers the libraries, the JDK, and the content of the JAR of Jolt. The `ModuleFingerprint` is the one of reloads,
so a change in the body of a method does not compile the modules above, but runs their tests.

The class path of a test process has only what the key of its pass covers, and the main class, which only passes the selection
on. A dependency that Jolt missed therefore fails with a missing class, instead of hiding that a result is old. The JARs of the
libraries and of Jolt are stored copies too, each alone in its directory. Another program can replace the originals during a run,
and the manifest of a library can name a file beside it.

The resource files are in JARs, whose names are exact on every file system. They are the first entries of the class path, before all directories, in which a file system that
ignores case would find other names.

An output is written in a staging directory and moved to its place when it is complete, with digests of its files. A
missing or damaged one is computed again. A lock lets a second command wait, which reads the sources only
afterwards. Outputs without a use are deleted before the tests start, but only if all tests were asked for and everything
compiled and connected, so an error that is undone compiles nothing.

The stored pass is deleted before the process starts, and written after all tests of the module have passed. A selection of
some tests never writes one.

### 15.3 Test process

Each module that must run has its own process with the main class, so a crash, `System.exit` or a static field affects no
other module. [`TestRun`](../src/jolt/test/TestRun.java) runs in this process and writes each result to a file.
[`TestProcess`](../src/jolt/testing/TestProcess.java) follows this file from outside and compares it with the generated tests. A module
passes only if every selected test reported a pass and the end was reported, which comes after the objects are closed.
The exit status alone proves nothing. A person can also start the main class directly. It then reads `application-test.properties`
in the working directory and prints the results. Without the last line, which has the counts, the run is not complete.

The results of tests that a method returns are reported at once, so that they survive a crash. If an extension repeats the
method, a new count replaces them. Of several runs under an extension, the one that started last decides. For an outer extension,
a run includes the extensions inside, so it cannot hide their failures.

Before each step, the process reports what it does and how long it can take. If nothing arrives for longer, it is
ended, and the report names the step. [`TimeLimit`](../src/jolt/test/TimeLimit.java) interrupts a test after its limit, and ends the process if the
test does not end within a second.

`jolt.test` contains both the annotations for tests and what runs in this process. It is not part of a release.

## 16. Framework source responsibilities

Compiled class references between framework packages follow only these
directions:

| Package | Depends on |
|---|---|
| `jolt` | `config`, `http`, `library`, `lifecycle`, `release`, `reload`, `runtime`, `source`, `spi`, `test`, `testing`, `web`, `web.runtime` |
| `jolt.testing` | `compile`, `library`, `model`, `release`, `source`, `test`, `wiring` |
| `jolt.release` | `compile`, `library`, `model`, `source` |
| `jolt.launch` | `config`, `http`, `lifecycle`, `spi`, `web`, `web.runtime`, `web.spi` |
| `jolt.reload` | `compile`, `config`, `library`, `lifecycle`, `model`, `runtime`, `source`, `spi` |
| `jolt.runtime` | `compile`, `model`, `spi` |
| `jolt.compile` | `model`, `source`, `wiring` |
| `jolt.wiring` | `api`, `cache`, `config`, `json`, `model`, `source`, `spi`, `test`, `web`, `web.spi` |
| `jolt.test` | `config`, `json`, `lifecycle`, `spi` |
| `jolt.http` | `config`, `web` |
| `jolt.config` | `spi` |
| `jolt.library` | `source` |
| `jolt.web.runtime` | `config`, `json`, `spi`, `web`, `web.spi` |
| `jolt.web.spi` | `json`, `spi`, `web` |
| `jolt.api`, `jolt.cache`, `jolt.json`, `jolt.lifecycle`, `jolt.model`, `jolt.source`, `jolt.spi`, `jolt.web` | none |

The packages for modules, objects and reloads therefore refer to no HTTP type directly.
`jolt.wiring` reads objects and routes. Of the web component, only `RouteReader`, `RouteGenerator`, the
models of routes and the check for `RouteSource` in `ConfigurationReader` use more than the annotation `@Controller`. A release contains `jolt.api`, `jolt.cache`, `jolt.config`, `jolt.http`, `jolt.json`, `jolt.launch`,
`jolt.lifecycle`, `jolt.spi`, `jolt.web`,
`jolt.web.runtime` and `jolt.web.spi`, which use no other package.

`make build` runs `jdeps` over the compiled classes and fails on any other
reference between them. `jdeps` cannot see the links that are strings:

- `BootstrapGenerator`, `RouteGenerator` and `SettingGenerator` name the methods of types in `jolt.spi`, `jolt.web`
  and `jolt.web.spi`, but the types themselves by their classes.
- `ModuleDeclarations` requires the module `jolt`, and `DeclarationReader` checks that a module reads it. The manifest of the framework JAR defines
  that name, and `ReleaseBuild` that of the reduced one.
- `ReleaseJar` lists the framework packages of a release.
- `ApplicationSource` names the types and methods of `jolt.launch` and `Settings` in source text.
- `RunnerSource` and `MainSource` name the types and methods of `jolt.test` in source text.

| Source | Responsibility |
|---|---|
| `DevLoop` | Composition root, process configuration, and exit after a fatal error |
| `ApplicationProcess` | Start of an application, its failure, and the end of the process |
| `EndLimits` | Limits for the end of the process, and the times that follow from them |
| `ClosingGroup` / `Failures` | Closing of objects within a limit, and the description of exceptions |
| `Release` / `ReleaseBuild` | Command for a release, and its steps from the sources to the target |
| `ApplicationSource` / `SourceCopies` / `ReleaseJar` | Main class of a release, the generated source beside its JAR, and the JAR |
| `LibraryCopies` / `PackagedLibraries` | Copies of the libraries beside a released JAR, and their check at its start |
| `Launcher` / `Application` / `CreatedObjects` | Start of a released application, and the contracts with its main class |
| `Tests` / `TestCommand` / `TestOptions` | Command that runs the tests of an application, and its steps |
| `TestSources` | Files in `src/test` of the modules, and their errors |
| `TestCompiler` | Compilation of tests as an addition to their module |
| `TestWiring` / `TestReader` / `TestModel` | Tests, setups and cases from class files, and their validation |
| `SourceText` / `JavaText` | Types, values and texts as Java source |
| `TestBuild` / `RunnerSource` / `MainSource` | What is compiled and what a pass depends on, and the generated source |
| `OutputStore` / `Key` | Outputs and passes of earlier runs |
| `TestProcess` / `ModuleResult` | Process for the tests of a module, and its result |
| `TestRun` / `TestList` / `ReportFile` | Execution of the tests in that process, and its reports |
| `ActiveState` | One atomically published graph, layer, container, view, fingerprint, output, and settings snapshot |
| `LoopDirectories` | Output directories of each development loop, and deletion of those of ended ones |
| `ReloadEngine` / `ReloadProfile` | Initial activation, reload transactions, and phase timing |
| `ApplicationVersions` | Publication, requests of each version, and when to close replaced objects |
| `ReplacedLoaders` / `ClassUnloading` | Report of modules whose replaced classloaders stay in memory, and the collection for it |
| `ModuleCompiler` / `CompileErrors` | Isolated in-process compilation of one source module, and the form of its errors |
| `GeneratedCompiler` | Compilation of generated source, and its files |
| `CompiledModule` / `Directories` | Output, fingerprint and model of one compilation, and operations on output directories |
| `CompiledClasses` | Names and files of compiled classes, and classes without a file of their name |
| `ModuleDeclarations` | Java module declarations of modules whose sources contain none |
| `ModuleFingerprint` / `ClassRedefiner` | Change classification and Tier 1 activation |
| `ResourceCopies` | The resource files that the modules of a candidate read |
| `ResourceChanges` / `SourceContent` | Which resources a reload keeps, and the comparison of what was compiled from one source file |
| `ModuleLayers` | Active loaders, compiled modules, and generated bootstrap linking |
| `HttpHost` / `ListenerSettings` | Stable HTTP transport and value adaptation, and its address and port |
| `SettingSources` / `SettingsFile` / `VariableName` | Snapshot of properties, variables and the configuration file, and the names of variables |
| `SettingsReader` / `SettingConverter` / `ConfigurationException` | Values of configuration records with their errors, and the conversion that the router shares |
| `EndSettings` | Texts of the limits for the end of the process, and their conversion |
| `Candidate` / `ChangedSettings` / `UnreadKeys` | Version that a reload tries to apply, the modules whose settings it changes, and warnings about keys |
| `Libraries` / `LibraryFile` / `LibraryException` | JARs and packages of the libraries, the file that lists them, and their errors |
| `LibraryRepository` | Download of a missing library |
| `SourceWatcher` | Low-latency signal that the metadata of sources, the configuration file or the list of libraries changed |
| `SourceRoot` | Validation of the source root, and links in it that are not followed |
| `SourceTree` / `MisplacedFile` | Places of the sources and resource files of each module, and files that no module can have |
| `ResourceFile` / `FileStamp` | Name and digest of a resource file, and when it is read again |
| `ApplicationGraph` / `SourceChanges` | One validated, immutable module-graph snapshot, and the differences between two |
| `ApplicationSources` | Sources before their graph is known, the resource files, the errors of single modules, and files that no module can have |
| `SourceGraph` / `SourceModule` / `SourceFile` | Text and main package of the sources, cycle detection, dependency closures |
| `SourceNames` / `SourceParser` / `CompilerFiles` | Names in one source, the tasks of the compiler's parser, and files for the compiler without its extensions |
| `DeclarationPlaces` | Positions of compiled declarations in the sources of a module |
| `PackageOwners` / `ReservedPackages` | Unique owner of each package, owners of names, reserved packages |
| `ModuleLoader` | Enforce the module graph, but not exports, through classloader delegation, and find resource files |
| `RuntimeApplication` | Creation and ownership of the objects |
| `Router` / `RequestValues` / `NegotiatedBodies` / `RequestFailure` | Route lookup and dispatch, conversion of values and typed bodies, and answers to mistakes in them |
| `ModuleModel` / `ObjectModel` / `Dependency` / `Position` | Objects of a module, what they need, where the source says so, and the names of the generated class and its methods |
| `ObjectGraph` / `CreationOrder` | Objects for each dependency, wiring errors, creation order and cycles |
| `ImplementationReference` | Implementation behind one parameter or list element |
| `ImplementationList` | References to all implementations of an interface for one parameter |
| `ObjectVersion` / `SwitchedValue` | Version to which a request belongs, and the values that a reload replaces |
| `ModuleWiring` / `Wiring` | Steps from class files to the model and generated source, and the form of the generated code |
| `ClassFinder` / `PlatformClasses` / `CompiledClass` | Class files of the module, of others, and of the JDK, the framework and libraries, and what they say |
| `DeclarationReader` | Validation of the Java module declaration |
| `ApplicationModelReader` / `BeanOrderer` | Validation of the objects and their dependency order |
| `RouteReader` | Validation of the routes of controllers |
| `ConfigurationReader` / `ResourceReader` | Validation of configuration records, and of methods that open resources |
| `ReferenceReader` / `TypeRules` / `TypeVariables` | Interfaces of objects and parameters, which types and resources generated code can use, the texts that select them, and the bounds of type variables |
| `PositionReader` / `ModuleErrors` | Positions of compiled declarations, and the errors at them |
| `BootstrapGenerator` / `RouteGenerator` / `SettingGenerator` | Classes that create and connect objects, those that call routes, and the code for settings in both |
| `JsonTypeReader` / `JsonGenerator` | Types that are converted from and to JSON, and the classes that do it |
| `GeneratedSource` / `ClassTypes` | Source of a generated class with its imports, and the types of loaded classes in class files |
| `Agent` | Expose JVM instrumentation for Tier 1 and for libraries |
| `jolt.api` | Annotations for objects and settings of all kinds of applications |
| `jolt.test` | Annotations and checks for tests of applications, and what runs in a test process |
| `jolt.cache` | Cache with limits of size and age, whose calls wait for a running load of their key |
| `jolt.json` | JSON values, codecs for the types of applications, and the reader and writer of both |
| `jolt.spi` | Contracts of the core with generated code and components |
| `jolt.web` | Annotations for controllers, and stable HTTP value types |
| `jolt.web.spi` | Contracts of the router with generated routes, and the paths of routes |

`DevLoop` constructs these collaborators and connects the watcher, router and HTTP host
to `ReloadEngine`. `ReloadEngine` owns the reload use case: it coordinates graph
state, staged compilation, versioned outputs, candidate layers, atomic
`ActiveState` publication, and profiling without implementing
those mechanisms itself.

## 17. Invariants

The development loop depends on these invariants:

1. The imports and requirements between modules form a DAG, and each package and each name of a resource file has one
   owner.
2. A module compiles against only stable APIs, libraries and lower dependencies.
3. Loader delegation mirrors the compile graph.
4. Stable/request boundary types are parent-loaded.
5. Everything from which wiring is generated counts in the fingerprint of the module or of
   one below it. If all of these are equal, the models are equal except for positions.
6. Tier 1 never changes a class schema.
7. Tier 2 replaces every module that can use a replaced class or received a replaced
   object or resource through a direct parameter or by its class, and switches every reference and list that
   Jolt gave to a preserved object. Only elements that left a list keep their last
   implementation.
8. Failed staging never mutates active code.
9. Each request uses the router, objects, references, lists and resource files of one version. The previous version
   keeps the values of all references and lists of preserved objects before any of them changes, and
   the snapshot is published after all changes. Tier 1 keeps the version.
10. The current version, its container and its loaders refer to nothing that only an earlier version uses, unless the
    application gave it to a provided resource or a preserved object.
11. An object is closed at most once, after all requests on the versions that contain it, and no request starts on a version
    whose objects may be closed. The end of the process breaks the first part only when its limit is reached.
12. The HTTP socket is owned outside the reloadable graph.

Breaking any of these can cause stale references, linkage errors, incorrect
state preservation, or listener downtime.

## 18. Deliberate limitations and next steps

The PoC does not yet provide qualifiers, scopes, maps or sets of beans, a method that
runs after all objects are created, middleware, exception mappers, an XML codec, configuration profiles, persistence, or
security. Optional constructor dependencies are intentionally excluded.

Change detection and reloads have these limits:

- While a source or the configuration file cannot be read, no edit is applied, and Jolt scans again every
  5 ms.
- Pointing a linked source root to another directory, or replacing the root with a
  link, needs a restart.
- A fatal error in an HTTP handler produces a `500` response like any other failure
  and does not end the process.
- A stack overflow that crosses the first initialization of a class that the
  reload does not replace, in a preserved module, a library, Jolt, or the JDK, can leave that
  class unusable until Jolt is restarted.
- A module that cannot be activated, an unedited module that does not compile, a
  missing or ambiguous dependency between objects, a package with several owners, a
  cycle, an invalid setting, a configuration file with a mistake in its format, or a Java file outside of a module
  blocks every edit until it is fixed. The last rule keeps the state of a module whose file was moved by mistake.
- If an edit leaves a package without a source, or a file changes its name or package
  while others use its type by a qualified name or import its nested types or static
  members, these can lose their edge to the module. They can then be compiled first, and their error can reject the reload
  before that of the edited module is reported.
- Edits applied without a held module may be only part of a change that spans
  modules. A module removed in the same reload, and imported by no other, stays
  removed, also when its renamed version is held back. If it had the only
  implementation for a parameter that asks for a single one, the reload is
  rejected.
- The running version of a held module can conflict with the other edits, for
  example through an API, a route, an import cycle, or a package or implementation
  that moved to another module. The reload is then rejected. A list instead contains
  both the old and the new implementation, and lacks those of a held edit.
- Only the thread of a request stays on its version. Other threads can see several references and lists change one
  after the other when a reload is published. This includes parallel streams and executors for which a request
  waits, so one response can combine two versions. A handler that needs one version calls references and
  reads lists in its own thread.
- A request can call an object of another version through a preserved object, such as a registry. Classes of
  recreated modules differ between versions, so code of one version cannot cast objects of the other. A request on an
  earlier version can also store such an object there after the publication, where it stays.
- Constructors of a candidate run at the same time as requests and can wait for a lock that a request holds, or the reverse.
- A rejected reload can have run constructors of modules that nobody edited, because
  they are dependents of an edited one or were added for changed settings, resources or direct parameters. Changes
  that these constructors made to preserved objects remain.
- Objects that a preserved consumer obtained from a replaced implementation, or
  results that it stored, are not updated.
- An error in one module can cause errors in the edited modules that import it,
  which are then held back too.
- A failure inside `javac` counts as a compilation error of its module. Lack of memory
  does so only while a module is compiled. While sources are parsed for the graph, it ends the
  process.
- If the JVM refuses a change whose fingerprints are equal, the whole reload is
  rejected.
- An incompatible edit in one module, or a changed setting, also recreates every other module changed in
  the same reload, the dependents of all of them, and the modules that use one of
  their objects, or a resource that is opened again, directly, with their own dependents.
- Objects that a removed module registered inside a preserved module stay
  reachable through it, also after they are closed. A report needs three versions of one module in memory and cannot name the
  cause. Classloaders of rejected reloads are not counted.
- Only requests delay the closing of replaced objects, not other threads that use them. A request that never ends
  delays all later closing and keeps the replaced closeable objects in memory.
- A file written slowly in several nonempty parts can be read midway, and an
  operation over many files, such as a branch switch, can be applied in parts.
  The last part is always compared again, but a module may lose its state on the
  way.
- A source that stays empty for 100 ms is applied as an empty one, so its objects and routes are missing until it is
  written. If no source of the module declares a package any more, the module keeps its running version instead.
- Paths that vanish, or new resource files that appear, one after another, less than 100 ms apart, postpone reloads
  until they stop.
- An edit of a method that is detected together with a changed resource file recreates its module, which loses its state.
- Each version of a changed resource file stays in the output directory until the next start.
- Files created and removed between two polls, and writes that keep the size
  within one tick of the file system clock, may be missed until another change. Such
  a file can also cause a rejection that is not tried again until then.

The most valuable next engineering steps would be:

1. Measure the search for a route in applications with many of them, and replace it with a tree if it is slow.
2. Measure compiler phase costs with JFR and investigate reusable compiler
   contexts or an incremental frontend.

The application model follows the compile-time framework pattern: named domain
classes, typed constructor injection, declarative routes, compile-time
validation, generated direct calls, and interface dispatch on the request
path.
