# Using Jolt

> This guide is intentionally high-level and user-oriented. It explains how to
> build an application with Jolt without describing compiler, classloader, or
> reload-engine internals.

Jolt is a development runtime for Java HTTP applications. It watches source
files, recompiles changes, and preserves application state whenever the changed
code remains compatible with the running application.

Jolt is currently a proof of concept intended for local development and
experimentation, not production deployment.

## Requirements

- JDK 25 with `java`, `javac`, `jar`, and `jdeps`.
- macOS or Linux.
- GNU Make and Bash.
- `curl` for the demonstration and tests.
- `sha256sum` or `shasum`, and network access to download JUnit when tests first
  run or run after `make clean`.
- `JAVA_HOME` set to the JDK 25 installation.

```bash
export JAVA_HOME=/path/to/jdk-25
```

## Start The Example

Run the included application from the repository root:

```bash
make run
```

Open <http://127.0.0.1:8080> in a browser. To use another port:

```bash
JOLT_HTTP_PORT=9090 make run
```

Jolt continues running and watches the application source tree. Edit a Java
file and save it to trigger compilation and reload.

## Application Source

By default, Jolt watches `examples/visitors/`. A different source tree can be selected
when starting the runtime:

```bash
make run SOURCE=/path/to/application-source
```

Each nonempty top-level directory is one source module. The directory name must
match the first segment of the Java package used by its source files.

```text
application-source/
  state/
    VisitorStore.java       package state;
  greeting/
    GreetingService.java    package greeting;
  web/
    GreetingController.java package web;
```

Modules depend on lower modules through normal Java imports. For example,
`import state.VisitorStore` makes the importing module depend on `state`.
Module dependencies must not form a cycle.

## Services

Use `@Service` for an application singleton. A service must be a public,
concrete class with either an implicit public no-argument constructor or one
explicit public constructor.

```java
package greeting;

import jolt.api.Service;
import state.VisitorStore;

@Service
public final class GreetingService {
    private final VisitorStore visitors;

    public GreetingService(VisitorStore visitors) {
        this.visitors = visitors;
    }

    public String greet(String name) {
        return "Hello, " + name + "!";
    }
}
```

Constructor parameters are required dependencies. Jolt creates same-module
services in dependency order and obtains dependencies exported by lower
modules. Dependencies are matched by their exact Java type.

A constructor may declare checked exceptions. If it throws, the application does
not start, or the reload is rejected.

## Controllers

Use `@Controller` for a public singleton that handles HTTP requests. Controllers
use the same constructor-injection rules as services.

```java
package web;

import greeting.GreetingService;
import jolt.api.Controller;
import jolt.api.Get;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;

@Controller
public final class GreetingController {
    private final GreetingService greetings;

    public GreetingController(GreetingService greetings) {
        this.greetings = greetings;
    }

    @Get("/api/greet")
    public HttpResponse<byte[]> greet(HttpRequest request) {
        String name = request.query("name", "world");
        return HttpResponse.text(200, greetings.greet(name));
    }
}
```

Route methods must be public and return `HttpResponse<T>`.

## Routes

Jolt supports exact-path routes with these repeatable annotations:

- `@Get`
- `@Post`
- `@Put`
- `@Patch`
- `@Delete`

The HTTP method and path together identify a route. A method can have multiple
route annotations when several paths or methods should use the same handler.

Jolt automatically uses a matching `GET` route for `HEAD` requests. A request
to a known path with an unsupported method receives `405 Method Not Allowed`
and an `Allow` header.

Path parameters are not currently supported. Use exact paths and read query
values from `HttpRequest`.

## Requests

A route may accept one `HttpRequest`, one `@Body` parameter, both in either
order, or no parameters.

`HttpRequest` provides access to:

- The HTTP method and path.
- Query values with optional defaults.
- Case-insensitive, multi-value headers.
- Raw body bytes.
- UTF-8 body text.

Jolt reads the whole body into memory before it calls a handler, so a handler may
access it more than once. There is no limit on its size or on the time that a
client takes to send it. Every response waits for the complete body, also when no
route uses it.

A route method may declare checked exceptions. Any exception or error that it
throws is logged and produces a `500` response.

## Responses

Return `HttpResponse<T>` from every route. Raw response helpers are available
when the application has already encoded the body:

```java
return HttpResponse.text(200, "hello");
return HttpResponse.json("{\"status\":\"ok\"}");
return HttpResponse.html("<h1>Hello</h1>");
```

Responses are immutable. Fluent methods return a new response with the desired
status or headers:

```java
return HttpResponse.text(200, "created")
        .status(201)
        .header("Location", "/items/123")
        .addHeader("X-Result", "created");
```

## Typed Bodies

Use a DI-managed `BodyCodec` service to decode typed request bodies and encode
typed response bodies. Select codecs with `@Consumes` and `@Produces` on a
controller or route method.

```java
@Controller
@Consumes(JsonCodec.class)
@Produces(JsonCodec.class)
public final class ItemController {
    @Post("/items")
    public HttpResponse<Item> create(@Body CreateItem input) {
        return HttpResponse.ok(new Item(input.name())).status(201);
    }
}
```

The codec class must implement `BodyCodec` and be registered as a Jolt service.
Jolt passes complete type information to the codec, including generic payloads
such as `List<Item>`.

Jolt core does not include a general JSON codec. Applications currently provide
their own codec implementation, as demonstrated by
`examples/visitors/web/DemoJsonCodec.java`.

Typed body handling can return:

- `400 Bad Request` when a codec rejects malformed input.
- `406 Not Acceptable` when the response format does not satisfy `Accept`.
- `415 Unsupported Media Type` when the request `Content-Type` is unsupported.

## Reload Behavior

Jolt chooses the smallest safe reload for each source change.

- A change inside method or lambda bodies updates the existing classes. Current
  service and controller instances remain alive. The same applies to a private
  static constant that only methods use.
- A change to any other constant, a field or static initializer, a constructor,
  a class member, an annotation kept in the class file, a route, or the imports
  between modules rebuilds the changed module and modules that depend on it. Their in-memory state is lost.
- Edits to several modules detected together update the existing classes only if
  every edit allows it. Otherwise all edited modules and the modules that depend
  on them are rebuilt.
- Some method-body edits also rebuild the module, because the JVM cannot apply
  them to existing classes or would not rerun the initialization they need. For
  example: adding or removing a lambda or anonymous class, changing which
  variables a lambda captures, adding the first `assert` to a class, or adding a
  case to a `switch` over an enum.
- State in unaffected lower modules remains alive.
- Deleting a module that no other module imports removes it, and its routes
  return `404 Not Found`. Deleting one that is still imported rejects the reload.
- An edited module that does not compile keeps its running version, and a new one
  is left out. The other edits are applied, and the log lists the module as
  pending. Its edit is tried again at every reload.
- A compilation error in a module that you did not edit rejects the reload, for
  example when an edited API breaks a module that uses it. So does a dependency
  cycle or a failure while the new application starts. Every edit then waits for
  the fix.
- When you rename a module that no other module imports and its new version does
  not compile, the old one is still removed. Its routes return `404 Not Found`
  until the new version compiles.
- If sources cannot be read, Jolt reports it once and tries again until they can.
  A source that is not valid UTF-8 rejects the reload instead.
- Saving a file without changing its content reloads nothing.

When a file vanishes or becomes empty, Jolt waits up to 100 ms for new content,
because some editors save that way. Other edits made meanwhile wait with it. An
operation over many files, such as a branch switch, can be applied in parts, and
a module may lose its state on the way.

A fatal JVM error during a reload, such as lack of memory, ends the process with
status 1. Jolt also needs a restart after `SOURCE` is replaced with a symbolic
link, or after such a link is pointed to another directory.

The practical rule is that in-memory state survives only while the module
classloader that owns it survives. Jolt does not serialize or migrate state.

When objects survive, the values they already stored survive too. If a
constructor or initializer calls a method or lambda, in the same module or a
lower one, and an edit changes that method, lambda, or a private constant it
uses, surviving objects and static fields keep the old result. Restart Jolt, or
also edit the constructor or initializer, to compute it again.

Watch the process output after saving a file to see which reload tier was used,
which modules were replaced, and which modules were preserved.

## Validate The Repository

Build the Jolt runtime without starting the application:

```bash
make build
```

Run the deterministic reload demonstration:

```bash
make demo
```

Run the framework's unit tests:

```bash
make unit
```

Run the unit tests and the complete integration suite:

```bash
make test
```

Remove generated classes, temporary sources, logs, and the downloaded JUnit jar:

```bash
make clean
```

`make build` compiles the runtime only. Application sources are compiled when
Jolt starts or while the integration suite runs.

## Current Boundaries

- Jolt is a local-development proof of concept, not a production server.
- Source modules are coupled to top-level Java package names.
- External classpath dependencies are not yet configurable; applications can
  use the JDK, Jolt, and other discovered source modules.
- Dependency injection supports singleton beans and exact-type constructor
  dependencies.
- Routing uses exact paths and has no path-parameter binding.
- Core provides a codec SPI but no bundled general-purpose serializer.
- Jolt has no production configuration, persistence, security, graceful
  shutdown, or state migration facilities.
