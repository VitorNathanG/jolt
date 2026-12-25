# Using Jolt

> This guide is intentionally high-level and user-oriented. It explains how to
> build an application with Jolt without describing compiler, classloader, or
> reload-engine internals.

Jolt runs Java applications during development. It watches source files, recompiles
changes, and preserves application state whenever the changed code remains compatible
with the running application. It also builds an application into one executable JAR,
which contains none of this.

Jolt is currently a proof of concept intended for local development and
experimentation, not production deployment.

## Requirements

- JDK 25 with `java`, `javac`, `jar`, and `jdeps`.
- macOS or Linux.
- GNU Make and Bash.
- `curl` for the demonstration and tests.
- `sha256sum` or `shasum`, and network access to download JUnit when Jolt's own tests first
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

`make run` watches `examples/visitors/` by default. A different source root can be
selected when starting the runtime:

```bash
make run SOURCE=/path/to/application-source
```

The files have the places of a Maven project with several modules. Each directory in the source root with Java files in
`src/main/java` is one module, and its name is the name of the module:

```text
application-source/
  libraries.txt                                      optional
  application-test.properties                        settings for tests, optional
  state/
    src/main/java/com/example/visitors/state/
      VisitorStore.java
  greeting/
    src/main/java/com/example/visitors/greeting/
      GreetingService.java
    src/main/resources/com/example/visitors/greeting/
      words.txt
    src/test/java/com/example/visitors/greeting/
      GreetingServiceTest.java
    src/test/resources/com/example/visitors/greeting/
      visits.json
```

There is no `pom.xml`. Modules depend on lower modules through normal Java imports and qualified names. For
example, `import com.example.visitors.state.VisitorStore`, or this name in the code, makes the
module depend on `state`.
Module dependencies must not form a cycle.

An application has one source root:

- A Java file in any other place, such as `state/VisitorStore.java`, belongs to no module.
  Jolt does not start with one, and rejects every reload until it is moved. Tests in `src/test` are read only by the
  [command for tests](#test-an-application).
- Files and directories whose name starts with a dot are ignored, and so are directories with the name
  `jolt-generated-source`, which Jolt uses for its own source.
- Files in `src/main/resources` of a module are its [resource files](#resource-files). Other files beside the
  sources, such as in `src/main/java`, have no effect.
- Links to directories are not followed at any depth. At the start, the log names
  those in places where sources or resource files can be.
- During development, Jolt lists every directory in the root that is not hidden, except `src/test` of the modules, every 5 ms. Keep large directories
  and those of other tools outside, and start Jolt in another directory, because its output is in `work`.
- An empty root is valid. The log says that there are no modules, and the first one
  can be added while Jolt runs.

The name of a module's directory must be a Java identifier. Java keywords, `true`, `false`,
`null`, `java`, and `jolt` are not possible.

### Packages

The packages of a module can have any name. As usual in Java, begin them with a reversed domain name, such as
`com.example.shop`. The directories in `src/main/java` do not have to match the packages.

- Every source with code declares a package.
- Each package belongs to one module. `com.acme` and `com.acme.greeting` are two
  packages, which can be in different modules.
- The packages of a module have a common start, and the longest one is its main package. With `com.example.shop.cart` and
  `com.example.shop.payment`, it is `com.example.shop`, also without a source there. Jolt generates a class in it that creates the
  objects of the module, so classes and constructors that Jolt uses must be public if they are in
  any other package. In the main package, the name `JoltModuleBootstrap` and those that
  start with `JoltModuleBootstrap$` are reserved.
- The main package belongs to its module, so no other module can declare it or have the same one. If `com.example.a` and
  `com.example.b` are in one module, the main package is `com.example`. Another module with two such packages is an error. Give
  each module a package of its own, and put all others below it.
- A new source can change the main package. The module is then recreated.
- Packages of the JDK, and `java`, `jolt` and everything below these two, are
  reserved. A module cannot have a package of a [library](#libraries) either.
- On a file system that ignores case, the packages of a module must not differ only in case, and neither must its classes. Jolt
  reports this as a compilation error. A class whose name differs from
  `JoltModuleBootstrap` only in case is such an error too, which names the generated class.

Jolt finds dependencies from the names that the Java compiler's parser reads in each
source, before it compiles anything. This has some limits:

- A variable that is named like a package can be mistaken for it: with a variable
  `state`, `state.Store` counts if the package `state` has a source `Store.java`. If
  this causes a cycle, rename the variable or write `this.state.Store`.
- The class `JoltModuleBootstrap` is generated after the sources of its module are compiled, so
  these cannot name it. A qualified name of it, or a static import from it, does not count in another module.
- A qualified name stops counting when the source of its type is renamed or removed.
  The compiler then reports the name as an error of the module that uses it.

### Hide the internals of a module

By default, a module exposes all its packages. To choose them, add an ordinary
Java module declaration directly in `src/main/java`:

```java
// state/src/main/java/module-info.java
module state {
    requires jolt;
    exports com.example.visitors.state;
}
```

Other modules can now use this package, but not `com.example.visitors.state.internal`: naming it
is a compilation error. An object of a class there can still
implement an interface of the exported package and be injected into other modules.

- The declaration has the name of the module's directory.
- Every module must read `jolt`, also if its sources do not use it, because Jolt
  generates a class in every module. `requires jolt` does this, and so does a
  required module with `requires transitive jolt`.
- The module can use only the modules that it requires, and `java.base`. This
  applies to other modules of the application and to those of the JDK, such as
  `java.sql`. `requires` makes it depend on a module without an import. [Libraries](#libraries) need no directive.
- `requires transitive` and `exports ... to` work as in Java.
- A JDK module that exports packages and that the running process does not have,
  such as an incubator module, is an error.
- `opens`, `uses` and `provides` have no effect. The packages of a module are
  protected by the compiler, not at run time.

Modules with and without a declaration can depend on each other. One without can
use every JDK module of the running process and every module that it reaches
through its imports and qualified names, as far as those export their packages.

### Resource files

A module reads the files in its `src/main/resources` at run time, and those of the modules on which it depends:

```java
try (InputStream words = GreetingService.class.getResourceAsStream("words.txt")) { ... }
```

As usual in Java, the name is relative to the package of the class, so this file is
`src/main/resources/com/example/visitors/greeting/words.txt`. A name that starts with a slash begins at `src/main/resources`.

- The name of a file, with its path, can exist in only one module. Put files in directories with the name of the package.
- Resource files create no dependency between modules. A module that only reads a file of another one needs `import module` in one of its sources, or
  `requires` in its `module-info.java` if it has one.
- Names distinguish upper and lower case on every file system. Hidden files are ignored, so a directory such as `.well-known` is not
  available either.
- These files are errors: Java sources, names that end with `.class`, the file `META-INF/MANIFEST.MF`, signatures of a JAR directly in
  `META-INF`, names that are not valid UTF-8, files of a directory in the root without Java sources in `src/main/java`, and files in
  `src/main/resources` directly in the root.
- A changed, new or deleted file [recreates its module](#reload-behavior) and those that depend on it. A running request
  keeps the files of its version. A provided resource stays open, also if its method read the file, and so do entries of a
  [cache](#caches) that were computed from it. To read it again, change the compiled code of the source file with the `@Provides` method, or restart Jolt.
- `getResource` returns an address that begins with `file:` during development and with `jar:` in a release and in tests, so read the
  stream instead of making a path from it.
- A directory cannot be listed. A library that searches one on the class path, for example for migrations of a database, finds nothing, also with the
  loader of the application. Give it a list of names or a directory of the file system.
- A library finds the files during development only if it receives a class, a loader, a stream or the content. In a release and in tests it also finds
  them by itself, so a library that searches its own configuration, such as `logback.xml`, uses its defaults during development. Give it the path in
  the system property that it has for this. The difference includes `ServiceLoader`, so do not rely on files in `META-INF/services` of a module.
- If a library has a file with the same name, the one of the module comes first. The files of the JDK come before it in a release and in tests, but
  after it during development.

## Services

Use `@Service` for an application singleton. A service must be a public,
concrete class with either an implicit public no-argument constructor or one
explicit public constructor. A nested class must be static. The classes around it must
be public or, in the [main package](#packages) of the module, at least not private.

```java
package com.example.visitors.greeting;

import com.example.visitors.state.VisitorStore;
import jolt.api.Service;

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

Constructor parameters are required dependencies. Jolt creates every object after
its dependencies. A parameter whose type is a class receives the object of exactly
that class, or the [provided resource](#provided-resources) with exactly that result type.

A constructor may declare checked exceptions. If it throws, the application does
not start, or the reload is rejected.

### Interfaces

A parameter whose type is an interface other than `java.util.List` receives the
only service, controller or [configuration record](#configuration) that implements it, or
[provided resource](#provided-resources) with that result type. The
implementation can be in any module, also in one that imports the module of the consumer:

```java
package com.example.shop.orders;

public interface Notifier {
    void send(String text);
}
```

```java
package com.example.shop.orders;

@Service
public final class Orders {
    public Orders(Notifier notifier) { ... }
}
```

```java
package com.example.shop.mail;

import com.example.shop.orders.Notifier;

@Service
public final class MailNotifier implements Notifier { ... }
```

- Type arguments count. `Repository<Order>` and `Repository<User>` are different
  interfaces, and each needs its own implementation.
- The application does not start, or the reload is rejected, if no object
  implements the interface, if several do, or if objects need each other in a
  cycle. The error shows the constructor parameter in the source. All missing and
  ambiguous dependencies are reported at once, before any class is loaded.
- The consumer receives a reference that forwards every call, not the
  implementation itself. A cast to the implementing class fails. `equals` and
  `hashCode` belong to the reference, so they do not change after a reload.
- When only the implementation is recreated, the consumer survives and uses the
  new one from the next request on. Results that it stored earlier, such as a
  session, still belong to the old one, which can be [closed](#release-resources).
- The constructors of a reload that has not been published yet can call surviving
  objects. Those still use the old implementation.

These rules about references do not apply to [`@Direct`](#direct-parameters).

No reference is possible to some interfaces, and Jolt reports the reason as a
compilation error:

- sealed interfaces and those that declare `finalize()`;
- interfaces with a method that Jolt cannot write in Java: one with a parameter, result or exception of a type to which the [main package](#packages) of the
  module has no access or that is missing, with a name that Java does not allow, or a `clone()` with another checked exception than
  `CloneNotSupportedException`;
- interfaces that inherit a method from several others without a result that fits all of them;
- interfaces that extend a generic one with a type argument that makes two of its methods equal in class files, such as
  `put(T)` and `put(List<Integer>)` with a list for `T`;
- generic interfaces without type arguments, with a wildcard as one, or with type
  variables in them, and a type variable in place of the interface;
- interfaces to which the main package of the module has no access, also as type arguments.
  Another module must export their package, and a module with a declaration must also
  read that module, unless the source names a nested type through a class that inherits
  it.

### Direct parameters

With `@Direct`, a parameter receives the implementation itself instead of a
reference:

```java
import jolt.api.Direct;

@Service
public final class Orders {
    public Orders(@Direct Notifier notifier) { ... }
}
```

- Use it when the code depends on the class or identity of the implementation, or
  when no reference to the interface is possible.
- It costs state. When the implementation is recreated, the module of the consumer
  and all modules that depend on it are recreated too, and so on for the objects that
  others use directly. The log names the modules that were recreated only for this
  reason.
- The implementation is selected as for a reference. The interface can be sealed,
  declare `finalize()` and have any methods. The other restrictions remain.
- `@Direct` is an error on a class, whose object is always passed itself, and on a
  list.

### Lists of implementations

A parameter of type `java.util.List` receives all services, controllers and configuration
records that implement its element type, and the provided resources with that result type, from any module:

```java
@Service
public final class Broadcast {
    public Broadcast(List<Notifier> notifiers) { ... }
}
```

- The elements are references like those of a single parameter, and the element
  type must be an interface with the same restrictions. `List<String>` is a
  compilation error.
- The order is that of the qualified class names. A provided resource has the name of its method,
  such as `app.Resources#client`.
- The list is empty if nothing implements the interface. Check the annotations and
  type arguments if an implementation is missing: a class that implements a
  generic interface without type arguments, or with its own type variable, does
  not count.
- If the supertypes of a class name an inner class of a generic class with a type
  variable, no other variable of the class or of one around it can have the same name.
  Class files do not show which of them is meant, so Jolt reports a compilation error for
  a service, controller or configuration record with such a class in its hierarchy. Rename one of the variables.
- An implementation cannot ask for the list that contains it, because objects
  would need each other in a cycle.
- The list cannot be modified. It equals any list with the same elements, so its
  hash code can change after a reload.
- Reloads that add, remove, or recreate implementations change the list and
  preserve the consumer. An element stays the same object while its class remains
  a service, controller or configuration record that implements the interface, or its method
  remains a provided resource with that result type.
- Keep the received list and read it when needed. A copy, or a map built from it in
  the constructor, does not receive implementations that are added later, and an
  element that left the list still calls the old object, which can be [closed](#release-resources).
- Outside of the thread of a request, iterate over the list instead of combining `size` and
  `get`, because a reload can change it between two calls. An iterator or stream
  keeps the elements with which it started.

### Release resources

Jolt closes every service and controller that implements `java.lang.AutoCloseable`, directly or by a
supertype, when a reload has replaced or removed it and no request can use it any more, or when the
process ends. The same rules apply to [provided resources](#provided-resources) that are replaced or removed. For example:

```java
@Service
public final class Cleanup implements AutoCloseable {
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    public Cleanup(Sessions sessions) {
        scheduler.scheduleWithFixedDelay(sessions::removeExpired, 1, 1, TimeUnit.MINUTES);
    }

    @Override
    public void close() throws InterruptedException {
        scheduler.shutdownNow();
        scheduler.awaitTermination(1, TimeUnit.SECONDS);
    }
}
```

- An object is closed once: after a reload that recreated or removed its module, when a reload is rejected
  after it created the object, when the start fails, or at the [end of the process](#end-of-the-process).
- An object is closed before the ones that it needs, one after the other. The log lists them as
  `closed: [web.Web, state.Store]`. An exception is logged, and the next object is closed.
- Close only what the object opened itself. Jolt closes the services and resources that it received, which can
  survive it.
- Limit every wait in `close`. All objects that are closed together have 4 seconds, or the
  [configured time](#limits-at-the-end). Then Jolt logs which one is still closing and continues without them. A service that extends an `ExecutorService` waits in the inherited `close`
  until its tasks have ended.
- If a constructor fails after it opened something, it must close that itself, because Jolt never gets
  the object. The same applies to objects that the application creates.
- `close` should tolerate a second call if the application calls it too.
- A configuration record is not closed.

These rules apply to reloads:

- After a published reload, the replaced objects are closed when all requests have ended that started
  before it. A reload and other requests do not wait for that. A request that never ends delays all later closing.
- Only requests delay the closing. A thread, executor or `CompletableFuture` that a request or an object started can still
  call a closed object. End such work in `close`.
- An object that anything still refers to stays in memory after `close`, with all classes of its module. Jolt [reports](#replaced-modules-in-memory)
  that if it repeats.
- If a reload is rejected, it waits for `close`, so that the next attempt can open the same resources.
- The new object is created before the old one is closed. If both need the same port or file lock, the new
  constructor fails, and every reload that recreates the object is rejected.
- Save data when it changes if another version of the object also uses it, for example in a file. `close` can complete
  a write that has already begun, but must not write the data again. The new object, or the running one after a rejected
  reload, can have changed it meanwhile, and `close` would overwrite that without an error.
- `close` is the place where an object removes what it registered in a surviving object, such as a listener. Until
  then, the registrations of the old and the new object exist together.
- A surviving object can have stored something that it got from a closed one, such as a connection, which
  then no longer works. Ask the reference each time, or use [`@Direct`](#direct-parameters).

## Provided Resources

A public static method with `@Provides` opens an object of the JDK or a library, or a [cache](#caches) of Jolt, that survives
reloads. Examples are an HTTP client and an executor:

```java
public final class ClientResource {
    @Provides
    public static HttpClient client(ClientSettings settings) {
        return HttpClient.newBuilder().connectTimeout(settings.timeout()).build();
    }
}

@Service
public final class Weather {
    public Weather(HttpClient client) { ... }
}
```

- The result type is a public class or interface of the JDK or a [library](#libraries), except `List`, or a `jolt.cache.Cache`. The object can have
  another class of the JDK or a library, such as the `DataSource` of a database driver. An object of an application class would
  keep the old classes in memory, so it is rejected. A generic type needs type
  arguments that are not wildcards, and the main package of the module must have access to them.
- The parameters are [configuration records](#configuration) of the own module or one below it.
- The object must not get a class, the loader or the address of a [resource file](#resource-files) of the application, because it would keep a replaced version in use.
  Give it a stream or the content.
- The method can declare any exception. If it throws or returns null, the application does not start, or the reload
  is rejected and the running resource stays in use.
- The class can be a class, record, enum or interface. It and those around it must be public or, in the
  [main package](#packages) of the module, at least not private. It cannot have two `@Provides` methods with the same name.
- Resources are created after all configuration records and before all other objects, also those that nobody asks for.

A constructor receives the resource by exactly its result type with all type arguments, not by a supertype. If the
result type is an interface, the rules for [interfaces](#interfaces) apply, including `@Direct` and lists. A parameter with a
generic class of the JDK, a library or Jolt needs type arguments that are not wildcards and contain no type variables. The
module of the consumer does not have to depend on that of the resource. In the whole application, only one resource of a type can be injected directly. A second one needs another
result type or type argument, such as `ThreadPoolExecutor` instead of `ExecutorService`, or a service that owns it, which does not survive
reloads. Several resources of an interface can be injected as a list.

### When a resource is opened again

A reload keeps the resource until one of these changes:

- the compiled code of the source file with the method, of its records, or of the enums in these records;
- the text of a setting of these records, also if a new key has the text of the default;
- the module that contains it;
- for a type such as `ConcurrentMap<String, Price>`, the module of a class that its type arguments name, if it is recreated.

Comments and formatting change nothing. Every edit that changes the compiled code of one of these files opens the resource
again, so give each one a class of its own. An edit in another file, such as that of a method that the `@Provides` method or the
constructor of a record calls, usually does not, so such code belongs in the same file. A restart of Jolt opens everything again.

The new resource is opened while the old one is still open. Both must not need the same port or file lock. Modules whose
objects received the old one by its class or with `@Direct` are recreated, with the modules that depend on them. Others keep their state, and their
references lead to the new one. The old one is [closed](#release-resources) after the last request that can use it. After
every reload that recreates a module, the log shows what happened:

```text
provided resources: reused=[app.ClientResource#client], opened=[], removed=[]
```

### Caches

`jolt.cache.Cache` has a limit of entries and a maximum age. As a provided resource, it keeps its entries across reloads:

```java
public final class PriceCache {
    @Config("prices")
    public record Limits(@Default("10000") int entries, @Default("PT10M") Duration age) {}

    @Provides
    public static Cache<String, Price> prices(Limits limits) { return new Cache<>(limits.entries(), limits.age()); }
}

@Service
public final class Shop {
    private final Cache<String, Price> prices;

    public Shop(Cache<String, Price> prices) { this.prices = prices; }

    public Price price(String product) throws SQLException { return prices.get(product, this::load); }

    private Price load(String product) throws SQLException { ... }
}
```

- `get` returns the value of a key, or loads and stores it. Calls for a key that is being loaded wait for that load and
  receive its value. Other keys do not wait.
- If a load fails, nothing is stored. Its call and all waiting ones throw the same exception, and the next call loads again.
  If calls for a key have different loads, a waiting one can throw a checked exception that its own load does not declare.
- `find` returns a stored value without loading, `put` stores one, `remove` removes one, and `clear` removes all.
- A new key above the limit removes the entry that was not used for the longest time. A value is not returned once it has
  reached the maximum age, which begins with its load or `put`. It can stay in memory until its key is used or the limit
  removes it.
- Keys and values cannot be null. To store that something does not exist, use `Optional` as the type of the values.

Loads and changes need some care:

- Call `remove`, or `clear` after a change of many values such as an import, once the change is committed. Before that,
  another request can load the old value again. `put` and `remove` prevent that a running load of the same key stores its
  value, and `clear` does so for all keys.
- Jolt cannot know whether the value given to `put` is already old. If it was read before a change and is put after
  `remove`, it stays until its maximum age.
- Give each load a time limit of its own. Calls that wait for a load cannot be interrupted, and wait forever if it hangs.
  Later calls start a new load once the old one has reached the maximum age. A load that takes that long is never stored.
- A load can use a cache. If the key that it asks for is already being loaded, the load does not wait but computes that value itself, so several
  calls can load the same value at the same time. A load must not wait for another thread that calls `get`, such as one of a parallel
  stream, or for a lock that a caller of `get` holds. Both can wait forever.

The cache is replaced by an empty one when the module of `Price` is recreated, because its entries have the old class. It keeps
them when only the modules of `PriceCache` or `Shop` are recreated. A cache with only classes of the JDK, a library or Jolt, such as
`Cache<String, String>`, keeps them in both cases. The other changes [listed above](#when-a-resource-is-opened-again),
such as one of the file with its method or of a limit, replace a cache of either kind.

The following rules apply to a cache and to a provided `ConcurrentMap`. The map has no limits, so unlimited keys fill the memory:

- Put `Price` in a small lower module that rarely changes and depends on few others, and not in the file of the `@Provides` method.
- The method must create the cache. One from a static field of a module that survives would bring the old entries back.
- A reload does not load entries again. If the code that computes them changes, the old values stay. To empty the cache,
  call `clear`, change one of its limits or the compiled code of the file with the method, or restart Jolt.
- Every application object that can be reached from an entry must have a class in a module that the type names, or in one
  below it. `Object`, types without their type arguments, unbounded wildcards, and interfaces or superclasses can hide a class of
  another module, as type arguments and as types of fields. If that module is recreated, the cache keeps the old objects: they run
  old code, a cast to the new class fails, and `instanceof` is false. Jolt does not reject this, but
  [reports](#replaced-modules-in-memory) it if several versions of the module stay in memory. Prefer records whose fields have JDK types, records or enums.
- The same applies to a comparator, a lambda or a subclass inside of a resource. Jolt checks only the class of the outer
  object.
- In the whole application, only one resource of a type can be injected directly. A record of its own as the key or value
  distinguishes a cache, such as `Cache<ProductName, String>`. Its module then decides how long the entries live.
- Requests on an earlier version and constructors of a rejected reload use the same cache. They can store entries, and a call
  of `Cache.get` can receive the value or the exception of their load.

### Tasks and listeners

A provided resource outlives the services that use it. A service that gives it a task, a listener or a callback must
remove that in `close`. Otherwise old code continues beside the new one, and its module
[stays in memory](#replaced-modules-in-memory):

```java
public final class SchedulerResource {
    @Provides
    public static ScheduledExecutorService scheduler() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
    }
}

@Service
public final class Cleanup implements AutoCloseable {
    private final ScheduledFuture<?> task;

    public Cleanup(@Direct ScheduledExecutorService scheduler, Sessions sessions) {
        task = scheduler.scheduleWithFixedDelay(sessions::removeExpired, 1, 1, TimeUnit.MINUTES);
    }

    @Override
    public void close() { task.cancel(false); }
}
```

- Such a service needs the resource itself, by its class or with `@Direct`. It is then recreated with the resource and
  gives its task to the new one. With a reference or a list it would survive, and its periodic tasks would end with the old
  scheduler.
- Give the task at the end of the constructor. If the constructor throws afterwards, it must cancel the task itself.
- Never close a resource that a service received, also not with `try (executor)` or `shutdown`. Jolt would continue to use
  the closed object until it is replaced or Jolt is restarted. The service ends only its own work.
- The new service exists before the old one is closed, so `close` must remove only what this object registered. If a
  resource identifies registrations by a key, such as a `WatchService` by the directory, the old service would remove that of
  the new one. A service should own such a resource.
- Tasks must remove their thread locals, because the threads outlive the module.

### What the method must observe

- Do not put lambdas or objects of the application into the resource, such as a `ThreadFactory`. They would keep the
  old classes in memory and run old code. Entries are possible under the conditions for [caches](#caches), and so are the
  factories of the JDK, such as
  `Thread.ofPlatform().name("worker-", 0).factory()`. Jolt checks only the class of the resource itself.
- A resource that implements `AutoCloseable` must be a new object at each call, because Jolt closes each result. Jolt
  rejects one that another resource already uses, but does not recognize one that it closed earlier.
- Jolt closes only the returned object. An executor that the method gives to an `HttpClient` stays open. If the method
  throws after it opened something, it must close that itself.
- Jolt calls only `close`. That of an executor or an HTTP client waits for running work, which the services that started it
  should end in their own `close`. After the [limit](#limits-at-the-end) Jolt continues without the resource, but others that are closed together with it wait.
- An object without `AutoCloseable` is replaced without closing. Do not keep one that owns a thread or a connection, such as
  a `Timer`.
- In a release without routes, idle threads of an executor keep the process alive, unless they are daemon threads.

At the end of the process, resources are closed after all services. A release opens a resource once and passes it to its
consumers directly.

## Libraries

Every module can use the classes of libraries, such as a database driver. The file `libraries.txt` directly in
the source root lists them, one in a line, with the names that Maven uses:

```text
# Database
org.postgresql:postgresql:42.7.4 sha256:<64 hexadecimal digits>
```

To add a library:

- Write its line without the checksum, and start Jolt. It downloads the JAR, prints the complete line with its checksum, and
  ends.
- Compare the checksum with the one that the publisher of the library shows, and copy the line into the file.
- Start Jolt again. It downloads the JAR once more, and keeps it if it has this checksum.

Jolt downloads from Maven Central (`https://repo.maven.apache.org/maven2/`) during a start in development and during a release
build, and only libraries that are not in its directory. The place of a JAR there is
`~/.jolt/libraries/<group>/<artifact>/<version>/<artifact>-<version>.jar`. Without access to the network, put the JAR there
yourself. Set a proxy with the properties of the JVM, for example
`JDK_JAVA_OPTIONS="-Dhttps.proxyHost=proxy.example -Dhttps.proxyPort=3128"`. A download fails if the server does not accept
a connection within 10 seconds after its name was resolved, or sends nothing for 30 seconds. If the process ends during a download, a
file whose name begins with `.download-` can remain. It is never used and can be deleted.

Jolt compares the checksums at every start during development and in every release build. It does not read which other
libraries one needs, so list these too. A missing one appears as a compilation error or, because classes of
libraries are loaded at their first use, as a `NoClassDefFoundError` while the application runs.

These rules apply:

- Empty lines, and lines that begin with `#`, have no effect. A group and artifact can occur only once.
- The order of the lines is the order of the class path. It decides about files with the same name in several libraries, and
  about the order in which `ServiceLoader` finds providers.
- A class can be in only one library. A module cannot have a package of a library, also not as its
  [main package](#packages). A library cannot have a package of the JDK or Jolt, which excludes some old ones. Otherwise, the same class name could
  mean different classes in development and in a release.
- `requires` and `import module` cannot name a library, and do not have to. A module with its own `module-info.java` still
  requires the modules of the JDK whose types it uses through the library, such as `java.sql`.
- Annotations of Jolt in a library have no effect. Its annotation processors and compiler plugins do not run.
- Place no other files in the directory of a JAR. Java also uses a JAR that the manifest of a library names in `Class-Path`,
  without a check, if it exists there. Tests of applications use copies of the listed JARs and do not find it.

`ServiceLoader` and `DriverManager` find the providers in libraries. Such a provider can also replace a service of the JDK, for
example its HTTP server.

A change of `libraries.txt` needs a restart, which Jolt logs. Until then, the application continues with the
libraries of the start, and their static state survives every reload. A library that keeps an object or class of a module
also keeps the [replaced module in memory](#replaced-modules-in-memory). During development, a library cannot find
the class of a module by its name, which it can in a release. Pass it an object or a class instead.

Libraries need the agent during development, which `make run` starts. A [release](#release-an-application) needs no agent and
has its own copies of the libraries.

## Configuration

A record with `@Config` receives settings. Jolt creates it before all other objects, and any
constructor can ask for it:

```java
@Config("mail")
public record MailSettings(String host, @Default("25") int port, Optional<String> user,
                           @Default("PT10S") Duration timeout) {}
```

The key of a component is the prefix, a dot, and its name, such as `mail.host`. The first
source that has the key wins, also with empty text:

- the system property `mail.host`
- the environment variable `MAIL_HOST`. Dots become underscores, and an upper-case letter after a
  lower-case one or a digit gets an underscore before it, so `mail.maxSize` is `MAIL_MAX_SIZE`
- the configuration file
- `@Default`

A component without any of them is an error, except an `Optional`, which is then empty.

### Types

- A component can be a `String`, `boolean`, `int`, `long`, `double`, `Duration`, `Path`, `URI`, `UUID`, an enum,
  or a `List` or `Optional` of one of these. Other types and invalid defaults are compilation errors.
- Durations have the form of `Duration.parse`, such as `PT10S`, and enums the exact name of a constant.
- A `UUID` has the form of `UUID.toString`, such as `123e4567-e89b-12d3-a456-426614174000`, with letters in
  either case.
- Spaces around a value count only for a `String`. Empty text is valid only for a `String` and a `List`.
- The elements of a list are separated by commas, so an element cannot contain one.
- The canonical constructor can check the values and throw.
- The first word of a prefix cannot be one with which the JVM sets properties itself, such as `user` or
  `http`, because these would win over the variable and the file. Variables that begin with `JOLT_`
  belong to Jolt.

### The file

The file is `application.properties` in the working directory and can be absent. The property
`jolt.config` or the variable `JOLT_CONFIG` names another one, which must exist. A file with a
mistake in its format stops every application that is started in that directory. To run an
application with its own file:

```bash
JOLT_CONFIG=/path/to/app/application.properties make run SOURCE=/path/to/app
```

It has the format of `java.util.Properties` in UTF-8. A backslash must be written twice. Spaces at the
end of a line and a `#` after a value belong to the value. A key with the prefix of a record that
no record reads gives a warning.

### Things to know

- All missing and invalid values of records are reported together, and the process ends with status 1 before any
  other object is created or resource opened. Errors name the key and the source, never the value of a record.
- If the constructor of a record throws, Jolt reports the class of the exception and its line, which can be one in a
  [library](#libraries), but not its
  message, which can contain a value. The `toString` of a record contains all of them.
- Every variable of the process counts, also those that a platform adds. Kubernetes sets
  `MAIL_PORT` for a service named `mail`.
- The JVM decodes variables and options with the encoding of the locale. Text that is not ASCII needs a
  UTF-8 locale or belongs in the file. A working directory with such a name always needs the locale. Jolt
  reports characters that could not be decoded, but cannot detect wrong ones from another 8-bit locale.
- Options with system properties stand before `-jar`. `make run` receives them through the variable
  `JDK_JAVA_OPTIONS`.

### Changes during development

Jolt watches the file. A changed value recreates the modules whose records read it, the modules that
depend on them, and those that use one of their objects through `@Direct`, without compiling them.
It also opens the [provided resources](#provided-resources) again whose records read it, and recreates the modules that receive
one of them by its class or with `@Direct`, with those that depend on them. [Caches](#caches) whose type names a class of a
recreated module are replaced. Other changes of the file recreate nothing. An invalid value of a record is reported, and the
application continues with the previous ones. Variables and properties need a restart.

If sources were edited in the same reload as a changed value, the edited modules and those that depend on
them are recreated too, also after an edit that would otherwise keep their objects.

A service that asks for a record by an interface without `@Direct` survives. Its reference leads to the
new record, but what its constructor stored remains.

A program that removes or empties the file for longer than Jolt waits, or while a reload reads
it, can cause one reload without its values.

### Address and port

`jolt.http.port` is 8080 by default, and 0 selects a free port. `jolt.http.address` is `127.0.0.1`,
so only the same machine can connect. Both come from the same sources, for example from
`JOLT_HTTP_PORT` and `JOLT_HTTP_ADDRESS`. A change needs a restart.

The address `0.0.0.0` accepts connections from other machines, without TLS and without a limit on the
size of requests.

### Limits at the end

Two durations limit the [end of the process](#end-of-the-process). They come from the same sources, for example from
`JOLT_END_REQUESTS` and `JOLT_END_CLOSING`, and must be longer than zero and at most one hour (`PT1H`):

- `jolt.end.requests` is the time for running requests, by default `PT5S`.
- `jolt.end.closing` is the time for objects that are closed together, by default `PT4S`. It also applies to the objects of
  a failed start, and to those that a reload replaces. A rejected reload waits up to this time until the objects that it created are closed, and no other reload
  runs meanwhile.

The start fails if a value is invalid. A change needs a restart.

A container platform should wait at least for both limits and two more seconds before it kills a process, and longer if the
application has slow shutdown hooks. Kubernetes waits 30 seconds by default.

## Controllers

Use `@Controller` for a public singleton that handles HTTP requests. Controllers
use the same constructor-injection rules as services. The types for HTTP are in the
package `jolt.web`.

```java
package com.example.visitors.web;

import com.example.visitors.greeting.GreetingService;
import jolt.web.Controller;
import jolt.web.Get;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;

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

Jolt supports routes with these repeatable annotations:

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

### Path parameters

A segment of a path with the form `{name}` is a parameter. It matches every segment that is not empty:

```java
@Get("/users/{id}/orders")
public HttpResponse<byte[]> orders(@PathValue("id") long id) { ... }
```

- A `@PathValue` can be a `String`, `boolean`, `int`, `long`, `double`, `Duration`, `URI`, `UUID` or enum, in the
  [format of settings](#types). A request whose value is not valid gets the `404` of an unknown path. Several
  texts can have the same value: `042`, `+42` and `%2042` are the number 42.
- The name is a Java identifier and occurs once in the path. It belongs to its route, so another route can use another name at
  the same place. A method does not need to use every parameter.
- If several routes match, the one with a literal at the first difference is used: `/users/me` before
  `/users/{id}`. No other route is tried if a value is not valid. Only routes for the method of the request count, so
  `DELETE /users/me` calls the route `DELETE /users/{id}` if there is none for `/users/me` itself.
- Two routes for the same method that differ only in names are duplicates.
- Write literals as decoded text, such as `/a b` for the request `/a%20b`. A final slash is significant.

A path is divided at its slashes before it is decoded. A `String` can therefore contain `/` from `%2F`, `..` or control
characters. Do not make it part of a file name without a check.

## Requests

A route may accept one `HttpRequest`, one `@Body` parameter and any number of `@PathValue`, `@QueryValue`,
`@HeaderValue` and `@CookieValue` parameters, in any order.

### Query values

```java
@Get("/orders")
public HttpResponse<byte[]> orders(@QueryValue("status") List<Status> statuses,
                                   @QueryValue("page") @Default("1") int page,
                                   @QueryValue("customer") Optional<UUID> customer) { ... }
```

- A `@QueryValue` can have the types of a path value, or a `List` or `Optional` of one of them.
- A single value and an `Optional` use the first of several values. A `List` has all of them. Unlike in settings, a comma
  does not divide a value.
- An empty value, or one that has only spaces, counts as missing, because a form sends every field. A `List` leaves it
  out. For a `String` and a `List<String>`, it is a value like any other, so `?name=` does not use the default.
- A missing value is the `@Default`, an empty `Optional` or an empty `List`. Otherwise the answer is `400` with the text
  `the query parameter page is missing`. For a value that is not valid, it is `the query parameter page is not valid`,
  also if there is a default.
- The compilation checks the text of a default. An `Optional` or a `List` cannot have one. `@Default` at a
  parameter that is not a query, header or cookie value is a compilation error.
- Mistakes in the path are answered first, then those in the query, headers and cookies in the order of the
  parameters, and then those in the headers `Accept` and `Content-Type` and in the body.
- A checkbox without a `value` sends `on`, which is not a `boolean`. Give it the value `true`, and the parameter
  `@Default("false")`.

The fields of a form that is sent with `POST` are in the body, not in the query.

### Header and cookie values

```java
@Get("/dashboard")
public HttpResponse<byte[]> dashboard(@HeaderValue("X-Tenant") String tenant,
                                      @CookieValue("theme") @Default("LIGHT") Theme theme) { ... }
```

They follow the rules of query values, with answers such as `the header X-Tenant is missing` and
`the cookie theme is not valid`. These rules differ:

- They cannot be a `List`. A proxy can join several headers with one name. `request.headers().all(name)` has the values as
  they arrived.
- An empty value does not count as missing. For a type other than `String` the answer is `400`, also with a `@Default` or
  in an `Optional`.
- The case of the name of a header does not matter, but that of a cookie does.
- The value of a cookie is not decoded, and quotes around it stay. Spaces around it are removed. The server reads each byte of a header as one
  character, so other characters than ASCII must be encoded by the client.

### The complete request

`HttpRequest` provides access to:

- The HTTP method and path. `request.path()` is decoded, so an encoded slash looks like any other. Decide about access with
  `request.pathSegments()`, which has the decoded text of each segment.
- Query values. `request.query(name, fallback)` returns the first value of a name, and `request.query()` all
  values of each name in the order of the request. For `?tag=a&tag=b&debug`, `tag` has the values `a` and `b`, and
  `debug` has one empty value.
- Case-insensitive, multi-value headers.
- Raw body bytes.
- UTF-8 body text.

Jolt reads the whole body into memory before it calls a handler, so a handler may
access it more than once. There is no limit on its size or on the time that a
client takes to send it. Every response waits for the complete body, also when no
route uses it.

A route method may declare checked exceptions. Any exception or error that it
throws is logged and produces a `500` response. While the process ends, a new request can get a `503` response.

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

A route receives and returns its own types as JSON:

```java
@Controller
public final class ItemController {
    @Post("/items")
    public HttpResponse<Item> create(@Body CreateItem input) {
        return HttpResponse.ok(new Item(input.name())).status(201);
    }
}
```

Jolt generates the conversion for [these types](#your-own-types). A type that it cannot convert is an error of the compilation.

- `@Body String` and `@Body byte[]` receive the body as it is, and `HttpResponse<byte[]>` returns one as it is. Without
  `@Produces`, an `HttpResponse<String>` is an error. Return `HttpResponse.text` instead. For a response that never has a body, use
  `HttpResponse<byte[]>` with an empty array, because `HttpResponse<Void>` is an error too.
- The request needs the `Content-Type` `application/json`. Its parameters are ignored, and the text is always read as UTF-8. The
  response has `application/json; charset=utf-8`, which replaces a `Content-Type` of the route.
- A body can be `null` with the status 204, 205 or any from 300. The response then has no body and no `Content-Type`, unless the route
  sets one. With any other status, `null` is answered with `500`, so that a forgotten value does not look like a success.
- A value that cannot be written, such as a record with `null`, is answered with `500`, and the log has its place.

A `BodyCodec` converts other formats or types. It is a service, which `@Consumes` selects for requests and `@Produces` for responses, on
a route or for all routes of a controller. If only one of them is there, the other side is JSON. The codec gets the complete type, such
as `List<Item>`. [An example](#values-of-any-form) uses `jolt.json`.

Mistakes in requests with typed bodies are answered without calling the route:

- `400 Bad Request` for a body that cannot be converted. For generated JSON, the text of the answer has the place and the reason, such as
  `line 1, column 9, name: expected a string`, but no part of the body.
- `406 Not Acceptable` if the format of the response does not satisfy `Accept`.
- `415 Unsupported Media Type` if the `Content-Type` of the request is not supported.

## JSON

`jolt.json` reads and writes JSON. It does not need HTTP. A `JsonCodec` converts the types of an application, and `Json`
converts texts whose form is not known.

### Your own types

[Routes](#typed-bodies) convert their bodies by themselves. For other JSON, a service or controller gets a `JsonCodec` with a constructor
parameter. Jolt generates its code when it compiles the module:

```java
public record Item(String name, int count, Optional<String> note) {}

@Service
public final class Catalog {
    private final JsonCodec<List<Item>> items;

    public Catalog(JsonCodec<List<Item>> items) { this.items = items; }

    public List<Item> read(Path file) throws IOException { return items.read(Files.readAllBytes(file)); }

    public byte[] text(List<Item> values) { return items.writeUtf8(values); }
}
```

`read` accepts a `String` or UTF-8 bytes, `write` returns a `String`, and `writeUtf8` returns bytes. Bytes need one conversion
less. The whole text is in memory. Several threads can use a codec at the same time.

| Type | JSON |
|---|---|
| record, also nested, generic, or from another module or a library | object with the names of the components |
| enum | string with the name of the constant |
| `String` | string |
| `boolean`, `int`, `long`, `double` and their wrapper classes | `true` or `false`, number |
| `BigDecimal` | number with at most 900 digits and a scale from -1000 to 1000 |
| `UUID`, `URI` | string |
| `Duration`, `Instant`, `LocalDate` | string such as `PT1.5S`, `2026-01-31T12:00:00Z` or `2026-01-31` |
| `List<X>` | array |
| `Map<String, X>` | object |
| `JsonValue` | any value |
| `Optional<X>`, only as the type of a component | the value, or no member |

Any other type is an error of the compilation at the parameter or route, which names the component that has it. A record can contain
itself only in a `List`, a `Map` or an `Optional`. A record, its type arguments and
enums must be accessible from the [main package](#packages) of the module. Type arguments can have at most 20 levels and 1000 parts, and a module can convert at most 10,000 different records.

When a codec reads:

- Members can have any order. A missing one is an error, unless its component is an `Optional`.
- `null` makes an `Optional` empty, and is a `JsonNull` for a `JsonValue`. It is an error for all other types.
- Members that the record does not have are ignored. A misspelled name of an optional member is therefore not noticed.
- An `int` or `long` accepts `1.0` and `1e2`, but not `1.5`. A `double` rounds.
- Lists and maps cannot be modified. A map keeps the order of the text.
- Jolt calls the canonical constructor. If it throws an `IllegalArgumentException`, a `DateTimeException` or a `JsonException`, the
  text is rejected with the reason `the values are not allowed`. The message of the constructor is left out, because it can contain a
  value. Other exceptions reach the caller.

A `JsonException` names the place, such as `line 1, column 42, items[2].price: expected a number`. The name of a member of a
map is replaced by `*`, because it comes from the text.

Texts are written without white space, with the values that the accessors return. `null` in a value, `NaN`, infinity and other values
without a form in JSON cause a `JsonWriteException`, such as `items[2].name: null`.

Do not store a codec in a [provided resource](#provided-resources). It belongs to the module whose constructor receives it, and would keep its
replaced classes in memory.

### Values of any form

`Json.parse` returns a `JsonValue`, which is a `JsonObject`,
`JsonArray`, `JsonString`, `JsonNumber`, `JsonBoolean` or `JsonNull`. This `BodyCodec` converts one type by hand:

```java
public record Item(String name, int count) {}

@Service
public final class ItemCodec implements BodyCodec {
    public String mediaType() { return "application/json"; }

    public Object decode(byte[] body, String mediaType, Type targetType) {
        if (targetType != Item.class) throw new IllegalArgumentException("no codec for " + targetType);
        JsonValue value;
        try {
            value = Json.parse(body);
        } catch (JsonException e) {
            throw new BodyDecodeException("the body is not JSON", e);
        }
        if (value instanceof JsonObject(var members)
                && members.get("name") instanceof JsonString(var name)
                && members.get("count") instanceof JsonNumber count && count.toInt().isPresent())
            return new Item(name, count.toInt().getAsInt());
        throw new BodyDecodeException("expected an item");
    }

    public byte[] encode(Object body, String mediaType, Type sourceType) {
        if (sourceType != Item.class) throw new IllegalArgumentException("no codec for " + sourceType);
        return Json.writeUtf8(json((Item) body));
    }

    private static JsonValue json(Item item) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("name", new JsonString(item.name()));
        members.put("count", JsonNumber.of(item.count()));
        return new JsonObject(members);
    }
}
```

```java
@Post("/items/doubled")
@Consumes(ItemCodec.class)
@Produces(ItemCodec.class)
public HttpResponse<Item> doubled(@Body Item item) {
    return HttpResponse.ok(new Item(item.name(), item.count() * 2));
}
```

- Jolt gives the codec the type of the parameter or of the response. One codec can serve several types if it distinguishes them.
- Any exception except `BodyDecodeException` is answered with `500`. The answer to a `BodyDecodeException` is `400` with the
  text `bad request`. Its message and cause reach neither the client nor the log.
- A list is written as `new JsonArray(items.stream().map(ItemCodec::json).toList())`. `json` returns a `JsonValue` for
  this, because a `List<JsonObject>` is not a `List<JsonValue>`.
- `members.get(name)` is Java's `null` for a missing member, and a `JsonNull` for one with the value `null`.
- An object keeps the order of its map. `Map.of` has no fixed order, so use a `LinkedHashMap`.

### What is accepted

- The format is that of RFC 8259, without comments and trailing commas. Also rejected are a name that occurs twice in an
  object, invalid UTF-8, a byte order mark, half of a surrogate pair, more than 500 nested objects and arrays, and
  numbers with more than 1000 characters.
- A `JsonException` has the place and the reason, such as `line 3, column 14: expected a comma or }`. It contains no
  part of the text, which can have secrets. `toString()` of a value does contain its content.
- `Json.write` rejects with an `IllegalArgumentException` what `Json.parse` would not read.
- The values need many times the memory of their text, and the size of a request body has no limit.

### Numbers

A `JsonNumber` keeps the number as it is written, so `1` and `1.0` are not equal. `toInt()`, `toLong()`, `toDouble()` and
`toBigDecimal()` are empty if the type cannot have the value: `1.5` is no `int`, but `1.0` and `1e2` are. For
`toBigDecimal()`, the exponent as written must also be in its range. Only `toDouble()` rounds.

`JsonNumber.of` creates a number from a `long`, `double` or `BigDecimal`. It rejects `NaN` and infinity, which JSON does not have.

A short number can have a huge exponent. Before you calculate with a `BigDecimal` from outside, check its `scale()`: adding 1
to `1e1000000000` needs a billion digits.

## Reload Behavior

Jolt chooses the smallest safe reload for each source change.

- A change inside method or lambda bodies updates the existing classes. Current
  service and controller instances remain alive. The same applies to a private
  static constant that only methods use.
- A change to any other constant, a field or static initializer, a constructor,
  a class member, an annotation that is not only in the source, a route, the modules
  that a module can use, or a directive in `module-info.java` rebuilds the changed
  module and the modules that depend on it. It also recreates the modules that use
  one of their objects through `@Direct`, and the modules that depend on those.
  The in-memory state of all of them is lost.
- Edits to several modules detected together update the existing classes only if
  every edit allows it, and no resource file or setting changed with them. Otherwise the previous rule applies to all edited modules.
- Some method-body edits also rebuild the module, because the JVM cannot apply
  them to existing classes or would not rerun the initialization they need. For
  example: adding or removing a lambda or anonymous class, changing which
  variables a lambda captures, adding the first `assert` to a class, or adding a
  case to a `switch` over an enum.
- A change to an annotation of Jolt also rebuilds the module if the application stays
  the same, for example another order of two routes.
- An edit of a source file with a [provided resource](#provided-resources) always rebuilds the module if it changes the
  compiled code of the file. The same applies to its records and their enums.
- A changed, new or deleted [resource file](#resource-files) recreates its module, those that depend on it, and those that use one of their
  objects through `@Direct`. Nothing is compiled for it. If the module has an edit that does not compile, it also keeps its running files.
- State in unaffected lower modules remains alive. Provided resources stay the same objects also when their module is
  rebuilt, except [caches](#caches) whose type names a class of a rebuilt module.
- Deleting a module that no other module uses removes it, and its
  routes return `404 Not Found`. Deleting one that is still used, or that has the only
  implementation for a parameter that asks for a single one, rejects the reload.
- An edited module that does not compile keeps its running version, and a new one
  is left out. The other edits are applied, and the log lists the module as
  pending. Its edit is tried again at every reload. The running version still
  counts as an implementation of its interfaces, so moving an implementation out
  of it can reject the reload, and a list can contain both the old and the new
  one. A list lacks the implementations of an edit that is pending.
  A source without a package, with one that is reserved or in a library, or that
  the compiler cannot parse at all counts as such an error, and so do sources without a common main package.
- Jolt checks services, controllers, configuration records, provided resources and routes only after the compiler accepts the
  module, so their errors can appear when the last error of the compiler is fixed.
- A compilation error in a module that you did not edit rejects the reload, for
  example when an edited API breaks a module that uses it. So does a dependency
  cycle, a package or a name of a resource file in more than one module, a Java file outside of a module, a forbidden resource file, a
  missing or ambiguous dependency between objects of different modules, an invalid
  setting, a mistake in the format of the configuration file, or a failure while the new
  application starts. Every edit then waits for the fix.
- A package can move to another module in one edit. If only its old module does
  not compile, both modules have the package, and the reload is rejected. The same applies to a resource file.
  If only its new module does not compile, no module has the file until it does.
- When you rename a module that no other module uses and its new version does
  not compile, the old one is still removed. Its routes return `404 Not Found`
  until the new version compiles. If the old one had the only implementation for a
  parameter that asks for a single one, the reload is rejected instead.
- If sources or the configuration file cannot be read, Jolt reports it once and tries again until they can.
  A source that is not valid UTF-8 rejects the reload instead.
- Saving a file without changing its content reloads nothing.

When a file vanishes or becomes empty, Jolt waits up to 100 ms for new content,
because some editors save that way. A new resource file also waits 100 ms, because it can be a temporary one. Other edits made meanwhile wait with it. An
operation over many files, such as a branch switch, can be applied in parts, and
a module may lose its state on the way.

A fatal JVM error during a reload or in `close`, such as lack of memory, ends the process with
status 1. Jolt also needs a restart after `SOURCE` is replaced with a symbolic
link, or after such a link is pointed to another directory.

The practical rule is that in-memory state survives only while the module
classloader that owns it survives. A provided resource is an object of the JDK, a library or Jolt and does not depend on one, except that a
[cache](#caches) is replaced when a module is recreated of which its type names a class. Jolt does not serialize or migrate state.

When objects survive, the values they already stored survive too. If a
constructor, initializer or `@Provides` method calls a method or lambda of any module, and an edit
changes that method, lambda, or a private constant it uses, surviving objects and
static fields keep the old result. Restart Jolt, or also edit the constructor, initializer or
`@Provides` method, to compute it again.

Watch the process output after saving a file to see which reload tier was used,
which modules were replaced, and which modules were preserved.

### Requests during a reload

Requests run concurrently, in development and in a release, so controllers and services must be
safe for concurrent calls. A reload does not wait for running requests, and they do not wait
for it. A request finishes on the version in which it started: its controller, and
the implementations behind the references and lists of its objects, stay the same until it returns.

- An edit that is applied in place also changes the methods that a running request calls next.
- Only the thread of the request stays on its version. Threads that it starts, executors,
  `CompletableFuture` and parallel streams see the newest implementations, even if the request waits for
  them. If a reload is published meanwhile, one response can combine two versions. To avoid that, call
  references and read lists in the thread of the request.
- What a request writes to an object that was recreated meanwhile is lost with that object.
- What it writes to a surviving object stays, also if it replaces what a constructor of the new version
  wrote there.
- A recreated class differs from the earlier one with the same name. If a surviving object holds objects of such a class,
  for example in a map in a static field, a request on one version cannot cast those that another version stored. A
  [provided cache](#caches) avoids this if its type names the classes of its entries.
- The constructors of a reload run at the same time as requests. An object that a constructor registers in a surviving
  one can be called before the new version is published, and also if the reload is then rejected, when it is
  [closed](#release-resources).

### Replaced modules in memory

The classes and objects of a replaced module are freed only if nothing refers to them any more. If several versions of a
module stay in memory, Jolt logs:

```text
ERROR replaced versions of modules are still in memory: mail (3 versions), pool (6 versions). Something still refers to them, not necessarily in these modules: for example a running thread, or a listener or an entry in a provided resource or in a module that was not recreated. End or remove it in close, or do not store it there. Then restart Jolt to free them
```

Not every module in the line has a mistake: an old object also keeps the old objects of other modules that it uses, and
an old class those of lower modules.

To find the cause:

- Look at `close` in the services of these modules. Frequent causes are threads that a service does not stop, listeners and tasks
  that it does not remove, entries in an object or a static field of a module that was not recreated, or in a
  [provided cache](#caches) whose type does not name their class, thread locals
  in the threads of a provided executor, and registrations in the JDK, such as shutdown hooks.
- `jcmd <pid> Thread.dump_to_file <file>` writes all threads to a file. Look for those that a service did not stop. Idle threads of
  an executor show no class of the application there. `Thread.print` lacks the virtual threads.
- `jcmd <pid> GC.heap_dump <file>` writes the memory to a file for a tool such as VisualVM. Look for the objects of the class
  `jolt.runtime.ModuleLoader` whose name is `jolt-` and the module. Jolt itself refers to the running one. For an old one, the path to a root of the garbage
  collection without weak and soft references shows the cause. The file contains all values in memory, also passwords.
- Give `jcmd` an absolute file name that does not exist yet.

To confirm a fix, first find steps that cause the line after a restart. Recreate the modules of the line at least six times, for example
by changing the initial value of a field that is not static, and use the application in between as before. The log names
recreated modules after `dropped=`. Then apply the fix, restart Jolt and repeat the same steps. The line must stay away, also some
seconds after the last request and the last `closed:` line. If the steps did not cause it before the fix, its absence proves nothing.

Costs and limits of this report:

- When three more replaced versions of a module are not freed yet, Jolt asks the JVM for a garbage collection, and for a second one if there
  seems to be something to report. Each one pauses all requests: for about 5 to 30 ms with up to 200 MB of objects and up to 270 ms with 1.8 GB, measured on a computer with 10
  processors. It takes longer with fewer.
- Usually the line appears when three to five versions of a module are in memory, and again when the number rises. It appears later after a long request,
  slow closing or a collection that freed no classes, or if an earlier check counted versions that have been freed since then. A request that never ends prevents it for all later versions.
- One or two versions are not reported. Neither are threads that refer to nothing of the module, such as idle ones of an executor.
- Work that has not ended yet, cleanup that needs more than two collections, a soft reference of the JVM, an attached debugger, or several
  reloads within a few seconds can cause the line too.
- Jolt does not count the versions of rejected reloads. One that stays in memory also keeps the lower modules that it used.
- With `-XX:+DisableExplicitGC`, `-XX:+ExplicitGCInvokesConcurrent` or `-Xnoclassgc`, Jolt reports nothing.

## End Of The Process

At `SIGTERM`, `SIGINT`, `System.exit`, or the end of the last thread that is not a daemon, an application ends in this order, in
development and in a release:

- The HTTP server refuses new connections. Running requests can finish within 5 seconds by default. Another one that arrives on an open
  connection gets a `503` response.
- The objects are [closed](#release-resources) within 4 seconds by default, first those of earlier versions. If some are already
  being closed after a reload, the others can have only half of this time. A running reload is not
  waited for and publishes nothing. The objects that it created can stay open.

If a limit is reached, Jolt logs that and continues, so a request that takes longer can meet closed objects. The limits are
[settings](#limits-at-the-end). The process also waits for shutdown hooks of the application, which run at the same time.

Jolt does not end a process while a thread of the application runs that is not a daemon. Nothing is closed after `SIGKILL`,
`Runtime.halt`, or a fatal JVM error.

If the start fails, Jolt reports the error, closes the objects that were created, and ends the process with status 1. It does
not wait for threads and does not run shutdown hooks.

## Test An Application

Jolt generates source code that calls your tests directly, compiles it, and runs it in ordinary Java processes. The next run
compiles and runs only what a change can affect.

The tests of a module are in its `src/test/java`. Their classes can be in all packages of this module, and in new ones that belong to
no other. They can use what the other modules export,
and all packages of their own module. As usual in Java, members without a modifier are visible only in the same package.
JSON files with cases are in `src/test/resources`:

```text
application-source/
  application-test.properties                        settings for tests, optional
  greeting/
    src/test/java/com/example/visitors/greeting/
      VisitsTest.java
    src/test/resources/com/example/visitors/greeting/
      visits.json
```

The development loop and releases never read `src/test`.

```java
class VisitsTest {
    record Visits(String visitor, int times) {}

    private final GreetingService greetings;

    VisitsTest(GreetingService greetings) { this.greetings = greetings; }

    @Before
    void greetAda() { greetings.greet("Ada", "web"); }

    @Test
    void visitorIsKnown() { assertTrue(greetings.stats("Ada", "web").visits() > 0); }

    @Test
    @Case({"Bob", "1"})
    @Case({"Eve", "3"})
    void visitsAreCounted(String visitor, int times) { ... }

    @Test("Visits from the file are counted")
    @JsonCases("visits.json")
    void listedAreCounted(Visits visits) { ... }
}
```

The annotations and the class `Checks` with `assertEquals`, `assertTrue` and `assertThrows` are in `jolt.test`. Releases and
this command reject an application that uses the package itself.

### Run the tests

```bash
make app-test SOURCE=/path/to/application-source
```

```text
state     6 unchanged
greeting  6 passed, 1 failed
  GreetingServiceTest.visitsAreCounted("  Eve ", 3)
    expected 3 but was 2
    at GreetingServiceTest.java:30 (com.example.visitors.greeting.GreetingServiceTest.visitsAreCounted)
web       2 passed
```

The command ends with an error if a test failed or did not finish, or if there is an error in a test or the application. If the
application has an error, no test runs. An error in the tests of one module does not stop those of others, unless a file or directory
is misplaced or cannot be read. What the tests of a
module print is shown only if the module fails.

| Variable | Meaning |
|---|---|
| `ONLY` | Modules, classes or tests to run, such as `greeting`, `greeting/VisitsTest` or `greeting/VisitsTest.visitorIsKnown`, separated by spaces. They always run. A name without a test is an error |
| `ALL=1` | Runs unchanged tests too. Use it for continuous integration |
| `JOBS` | How many modules run at the same time, by default one for every two processors. With `JOBS=1`, they run one after another |
| `SILENCE` | Seconds, by default 60. A process that reports nothing for this time is ended. A test with a longer `@Limit` has the time of its limit |

A test is selected by the name of its method, also if it has another name in the report. The name of a method selects all its
cases and overloads. The class of a nested test is written as `VisitsTest.Inner`. A class outside of the main package of the module
needs its package, as in `greeting/com.example.visitors.greeting.words.WordTest`.

`java -cp work/jolt.jar jolt.Tests [--all] [--jobs=n] [--silence=seconds] <source root> [names]` does the same without Make. The state of
earlier runs is in `work/tests` of the working directory. A second run at the same time waits for the first.

### Injected objects

A constructor receives objects as in a release: by class or interface, all implementations as a `List`, a configuration record or
a provided resource. A test of a lower module can also ask for objects of a higher one.

- Jolt creates only the objects that a test class needs, once for each class. All tests of the class share them. They are closed
  before the next class starts.
- Every test, and every case, gets a new object of the test class itself.
- To replace a dependency, create the object yourself: `new CartService(new FakeCatalog())`.
- Settings come only from `application-test.properties` in the source root, and the command prints whether this file exists. Environment variables, system properties and the file
  of the development loop are ignored.

### Setups, limits and nested tests

| Annotation | Meaning |
|---|---|
| `@Before`, `@After` | Method that runs before or after each test. Teardowns run in reverse order, also if a setup or the test failed |
| `@BeforeAll`, `@AfterAll` | Static method that runs once around all tests of the class |
| `@Disabled("reason")` | The test or class does not run. Every report of the command shows the reason |
| `@Limit(seconds = 2)` | The test fails if it takes longer, together with its setups, teardowns and extensions. Each case has the full time |
| `@Nested` | Inner class with tests of its own. The setups of the outer class run first |
| `@With(Logged.class)` | Extensions that run around each test. The first is the outermost |
| `@EveryRun` | The tests of the module run every time, also without a change. Also possible on the class of an extension |

- Tests run in the order of the source, and classes in the order of their names.
- Annotated methods of a superclass count for each subclass. Its setups run first and its teardowns last. A method that overrides one of
  them needs the annotation too. The others, such as `@Limit`, `@Disabled` and `@Case`, also count only if the overriding method has
  them. `@With`, `@Disabled` and `@EveryRun` on a class also apply to subclasses and nested classes.
- Injected objects exist before `@BeforeAll` runs, and are closed after `@AfterAll`.
- Java cannot stop a thread by force. A test over its limit is interrupted. If it does not end within one second, its process
  ends, and the remaining tests of the module are reported as not run.
- A failure that belongs to no single test, such as one in `@AfterAll`, in another thread or while an object is closed, fails the module.

An extension implements `TestExtension`. Jolt creates it once for a test class, and its constructor can receive objects:

```java
class Logged implements TestExtension {
    @Override
    public void around(TestInfo test, TestCall call) throws Throwable {
        System.out.println("start of " + test.method());
        call.run();
        System.out.println("end of " + test.method());
    }
}
```

It can repeat the call, which creates new test objects, and the run that started last decides. A failure that the extension
catches stays a failure, also one of another extension inside.
An extension that never runs its test fails it.

### Cases

| Source | The test method has |
|---|---|
| `@Case({"Bob", "1"})`, repeatable | one parameter for each value, of a primitive type or its wrapper, `String` or an enum |
| `@CasesFrom("regulars")` | one parameter with the type of the elements in the `List` that this static method of the class, or of a superclass among the tests, returns |
| `@JsonCases("visits.json")` | one parameter of a type that Jolt can [read from JSON](#your-own-types). The file has an array and is in the directory of `src/test/resources` for the package of the class that declares the method |

A record holds several values for the last two. Without any case, the test fails.

A method with `@Tests` creates tests at run time and returns them as `List<NamedTest>`. They run one after another between one setup
and one teardown, and each is reported on its own. `@Limit` counts for all of them together.

### What runs again

The tests of a module run or are skipped together. They are skipped if all of them passed before with the same classes of the
tests, of the module, and of all modules that they or their injected objects use. The resource files of these modules, the test settings, the JSON files, the
libraries, the JDK and Jolt must be the same too. The settings count for the tests of all modules.

Jolt does not know about files that a test opens itself, databases, the clock, or environment variables. Put `@EveryRun` on a class
whose result depends on them.

A selection of classes or tests never counts for later runs. After it, the whole module runs again.

### Things to know

- Modules run at the same time, each in its own process. If they use the same database or port, choose `JOBS=1`.
- `src/test/java` can have only Java sources, and `src/test/resources` only the JSON files that tests name. Any other file in `src/test` is
  an error. Hidden files are ignored.
- Mistakes that would silently skip a test are errors: an annotation without effect, a private test, a wrong value of a case, files in
  `src/test` of a directory that is no module, or files there without a test. A module without files there needs no test.
- Tests can use the libraries of the application, but have none of their own. They read the resource files of the modules that they or their injected
  objects use, and a JSON file with cases must not have the name of one.
- Every class with tests that is not abstract must run them itself. Make a class abstract if only others extend it, and put
  `@Nested` on one inside another.
- Tests cannot add objects to the application, so `@Service`, `@Controller`, `@Config` and `@Provides` are errors in them.
- An exception in another thread is reported through the default handler of Java for uncaught ones. Jolt also sees
  it if an object of the application sets another handler, and calls that one too. A handler that is set
  is alone until the object is created, or until the setup or test ends, because a test can expect an exception. A setup of a test
  counts with its test. Each test that a `@Tests` method returns counts by itself, so it must set such a handler itself.
- Do not run the command in the source root, because it stores its state in the working directory.
- A test cannot receive a `JsonCodec`.

## Release An Application

Build one executable JAR and start it:

```bash
make release SOURCE=/path/to/application-source RELEASE=/path/to/app.jar
java -jar /path/to/app.jar
```

`java -cp work/jolt.jar jolt.Release <source root> <file.jar>` does the same without
Make. The JAR needs JDK 25, but not Jolt. An error ends the build with status 1 and
keeps a JAR that already exists. The build first reports errors of the libraries. Without any, it
reports sources that the compiler cannot parse at all, those with a package that is missing,
reserved or in a library, and modules without a main package. Without these, it compiles all modules and reports their errors, except for
modules that depend on one with errors. Two builds of the same sources with the same JDK and Jolt
give identical files. With libraries, the content also depends on the name of the JAR, because it
contains the name of their directory. The name of the JAR must not end with `.java`.

If the application uses [libraries](#libraries), the build also writes copies of them to a directory beside the JAR, for
`app.jar` to `app-libraries`:

- Move or copy the JAR and this directory together. The JAR can get another name, but the directory must keep its own.
- The application checks at its start that it can open every library. Otherwise it names the missing and damaged files and ends
  with status 1. It does not compare checksums, and it never downloads anything.
- The names of the copies contain the version and a part of the checksum. A further build adds those that it needs and
  replaces damaged ones, but deletes none, because an earlier JAR can still use them. To remove old ones, delete the directory
  when no application uses it, and build again.

The build also writes the source of the generated classes to a directory beside the JAR, for `app.jar` to `app-source`. It is only
for people: the application does not read it, and the next build replaces it, but keeps files with names that Jolt does not generate. If the target is in the source root of the application, the build
writes none, because it would become a part of the application. If the source cannot be written, the build says so and still writes the JAR.
Jolt never reads Java files below a directory with the name `jolt-generated-source`, which it uses for its own.

At its start, the application reads its [configuration](#configuration) and creates all objects. It
then serves its routes on the configured address and port. If a value is invalid, an object
cannot be created, or two modules have the same route, the process prints the error, closes the objects that exist, and
ends with status 1. The build does not detect any of these.

A release differs from development:

- A parameter for an interface, and each element of a list, is the implementation itself.
  Its identity, `equals`, `hashCode`, class and lock are those of the implementation. In
  development they are those of a reference, unless the parameter has `@Direct`.
- Without routes, no HTTP server is started, and the process ends when no thread of the
  application is left, except daemon threads. In development, the HTTP server always runs.
- A source root without modules is an error.
- An application can use only the packages `jolt.api`, `jolt.cache`, `jolt.config`, `jolt.http`, `jolt.json`,
  `jolt.launch`, `jolt.lifecycle`, `jolt.spi`, `jolt.web` and those below `jolt.web`. The use of another package of Jolt
  is a compilation error.
- All modules have the same classloader, so a module can find the classes of every other
  by name. In development it finds only those of modules on which it depends. Exports are
  enforced only by the compiler in both.
- Classes are loaded when they are first used. A JDK module that was added on the
  command line of the build must also be added at the start, or the code that uses it fails
  when it runs.
- The lines about closing go to the error output, because an application without routes can write its results to the
  standard output.
- An end while objects are being created closes those that exist. In development it closes nothing. The object whose
  constructor or `@Provides` method runs at that moment can stay open.

These limits apply to a release:

- The HTTP server has no TLS and does not limit the size of request bodies. By default it accepts
  connections only from its own machine.
- An application can have roughly 40,000 objects, and a module 10,000.
- The JAR contains the classes and the resource files of all modules, so every module can read every file. Its target cannot be in `src/main/resources` of a module.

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

Run the unit tests, the tests of the demo and the complete integration suite:

```bash
make test
```

Remove generated classes, temporary sources, logs, and the downloaded JUnit jar:

```bash
make clean
```

`make build` compiles the runtime only. Application sources are compiled when
Jolt starts, when a release is built, when their tests run, or while the integration suite runs.

## Current Boundaries

- Jolt is a local-development proof of concept, not a production server.
- [Libraries](#libraries) are downloaded only from Maven Central. Others must be placed by hand.
- Dependency injection supports singleton beans.
- A path parameter is a whole segment. There are no patterns, and no parameter for the rest of a path.
- Jolt has no configuration profiles, persistence, security, or state
  migration facilities.
