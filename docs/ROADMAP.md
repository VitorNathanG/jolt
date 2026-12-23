# Jolt Roadmap

> Keep this file limited to outstanding work. When an item is done, remove it;
> do not mark it as completed and do not move it to a completed section.

Jolt is a new way to build highly modular applications on the JVM. Applications
are written in Java, and the JDK, the JVM, and the Java language are the base,
not the limit. Web servers, command-line tools, batch jobs, and desktop
applications should all share one core. The web framework is the first component
built on that core. Fast reload that preserves state is a property of
development, and no feature may compromise its correctness.

The stages below are ordered. Items inside a stage are not. An item states a
direction, not a final API: agree its design before implementing it, including
ownership, lifetime, failure behavior, and reload semantics. Names of annotations
in this file are provisional.

## Principles

- Dependencies between modules form no cycle, and neither do the constructor
  dependencies between objects. Jolt adds no other restriction to Java.
- Creation is eager. Every class is loaded and every object is created before the
  application, or a reloaded version of it, is published. An error in the wiring
  therefore appears at startup or rejects the reload, never on first use.
- Constructor dependencies are mandatory.
- Wiring is generated ahead of execution. It uses no reflection at run time.
- A release build contains no reload infrastructure: no watcher, compiler, agent,
  or per-module classloader.
- Jolt builds what it can reasonably build and validate itself, such as JSON. A
  third-party library is used only where that is unreasonable, as for database
  drivers. JUnit is used only by Jolt's own tests.

## Reliable Base

Done when no known issue stops or blocks an application, and every change is
tested on Linux and macOS.

- [ ] Fix the defects in [KNOWN-ISSUES.md](KNOWN-ISSUES.md). Modules without Jolt
  annotations must work like any other.
- [ ] Add CI for supported JDK 25 environments on Linux and macOS.
- [ ] Check the version of the JDK before building.
- [ ] Test the Tier 2 fallback when the agent is unavailable.

## Module Model And Core

Done when a module can use an implementation from a module it does not import,
hide its internals, and release its resources, and when a minimal application
without HTTP runs from a release build.

### Interfaces between modules

A module can depend on an interface that a module above it implements. The
following design is agreed:

- The consumer receives a stable reference: a generated class that implements the
  interface and forwards each call to the current implementation. Recreating the
  implementing module changes the target and preserves the consumer.
- A constructor parameter can ask for the implementation itself, for example with
  `@Direct`. Its module is then recreated together with the implementing one.
- A parameter can ask for a list of all implementations. A parameter for a single
  one rejects the application if there is none or more than one.
- Objects are created in the order of their own dependencies, which can differ
  from the order in which modules are compiled.
- A cycle between objects rejects the application, although a reference could
  hide it.
- Stable references exist only in development. A release passes the implementation
  itself. Code that depends on its concrete type or identity must ask for it
  directly.
- Generated classes have reserved names. A clash with an application class is a
  compilation error that names both.
- An object that the consumer keeps from an implementation, such as a session,
  still belongs to the old version after a reload.

Outstanding work:

- [ ] Specify and implement stable and direct references between modules.
- [ ] Specify lists of implementations: their order, and what a reload that adds
  or removes an implementation does to the consumer.
- [ ] Define when the target of a reference changes for requests that are running
  during a reload.
- [ ] Define references to interfaces that no application module owns, such as
  those of the JDK or a library.

### Boundaries and identity

- [ ] Let a module declare what it exposes, and reject the use of its internals at
  build time.
- [ ] Separate module identity from the first Java package segment, and support
  conventional packages such as `com.acme.greeting`.
- [ ] Make source roots, owned packages, and module dependencies explicit and
  diagnosable.
- [ ] Derive dependencies from explicit module metadata or compiler symbols
  instead of scanning import lines, so that qualified references also count.
- [ ] Validate module names, package ownership, overlapping packages, and
  conflicts with stable or JDK packages.

### Core and wiring

- [ ] Separate the core contract for modules and objects from routes, requests,
  and codecs, and from classloaders and fingerprints.
- [ ] Resolve the object graph of the whole application at build time, with
  compiler-quality errors for missing, duplicate, and cyclic dependencies.
- [ ] Make code generation independent of the compiler. Evaluate reading
  annotations from compiled classes and generating bytecode, against the current
  annotation processor. Diagnostics must still point to the source.
- [ ] Produce a minimal release build with a generated entry point and a normal
  classpath.
- [ ] Add typed configuration: environment variables, system properties, and
  files are read at startup into ordinary Java types, with explicit precedence. A
  missing or invalid value stops the startup. Define what a changed value does in
  development.

### Lifecycle and kept resources

- [ ] Design how objects release threads, connections, and other resources when
  their module is recreated or removed, when a candidate fails, and at shutdown.
- [ ] Let the application declare a resource that Jolt keeps across reloads, such
  as a connection pool, for example with `@Kept`. Its classes are loaded below all
  application modules. When its configuration or the method that creates it
  changes, open the new one, switch to it, and close the old one after its
  requests finish. If opening fails, keep the old one. In a release it is an
  ordinary object that is closed at shutdown.
- [ ] Keep in-memory caches across reloads. Entries of JDK types survive. Entries
  of application types are dropped only when the module of their class is
  recreated.
- [ ] Warn when the classloader of a replaced module is not freed, for example
  because a kept resource holds a listener from it.

### Third-party libraries

- [ ] Support libraries pinned by version and checksum, loaded in the same layer
  as kept resources. Changing one needs a restart. Define how they are obtained.

## Web Framework

Done when a JSON service with a database, configuration, error handling, and path
parameters needs no workaround, and a slow request delays neither other requests
nor the recreation of a module.

### Requests during a reload

A request can finish on the version in which it started only if the reload
recreates modules. Replacing methods in place also changes the code of running
requests, at their next call.

- [ ] Compile and initialize candidates without holding a request lock.
- [ ] Allow ordinary requests to execute concurrently.
- [ ] Let in-flight requests finish against their original snapshot after modules
  are recreated.
- [ ] Confirm that retired classloaders remain reachable only while requests or
  application-owned resources still use them.
- [ ] Add concurrent and long-running request tests across reload publication.
- [ ] Measure request latency and reload handoff behavior under concurrent load.

### Programming model

- [ ] Add path parameters and typed query, header, and cookie binding.
- [ ] Preserve repeated query values and define optional and default-value
  semantics.
- [ ] Build Jolt's own JSON support, kept separate from the web component.
- [ ] Design typed exception-to-response mapping, including mapper specificity,
  inheritance, fallback behavior, ownership, and mapper failure.
- [ ] Design middleware and interceptors, including cross-module ordering,
  short-circuiting, exception interaction, scope, and reload ownership.
- [ ] Validate codecs and detect route collisions across the whole application at
  build time.

### Server and database

- [ ] Build Jolt's own HTTP server. The one of the JDK remains in use until then.
- [ ] Define graceful shutdown.
- [ ] Add a connection pool as a kept resource. It rolls back unfinished
  transactions when a connection is returned.

### Demo

- [ ] Grow the demo into a proper web application that uses the features of each
  stage. Keep the sources of the reload tests separate and small, so that changes
  to the demo do not break them.

## Complete Development Cycle

Done when a separate project can be created, tested, and released with Jolt's
build command, without copying Jolt's code.

- [ ] Provide Jolt's own build command. It validates, tests, and releases an
  application, and exits without starting the watcher.
- [ ] Provide a test mechanism for applications that runs only the tests of the
  modules affected by an edit and reports the result together with the reload.
- [ ] Allow application tests to run against the release build.
- [ ] Define how files other than sources are packaged and reloaded.
- [ ] Separate the core, the web component, code generation, and the development
  runtime and agent into clear artifacts.
- [ ] Document API, SPI, generated-code, and runtime compatibility rules.
- [ ] Add full causal stack traces and a reload identifier to failure logs.
- [ ] Add structured reload events with timestamps, IDs, outcomes, affected
  modules, preserved modules, and per-phase timings.
- [ ] Report why a candidate selected Tier 1 or Tier 2.
- [ ] Add configurable JVM arguments, watcher interval, output root, and
  diagnostics options.
- [ ] Define cleanup of retired output versions and abandoned staging
  directories.

## Other Kinds Of Applications

Done when each kind runs on the same core without HTTP.

- [ ] Command-line tools: arguments, exit codes, and startup time, which eager
  creation makes grow with the size of the application.
- [ ] Batch jobs: long executions, and what a reload does to one in progress.
- [ ] Desktop applications: windows, the user-interface thread, and state that
  survives a reload.

## Compiler And Language

Jolt uses `javac` until njavac, a separate Java compiler written in Rust,
supports the Java that applications and Jolt's generated code need.

- [ ] Define the contract between Jolt and a compiler: sources and dependencies as
  input, classes and diagnostics as output.
- [ ] Integrate njavac behind that contract, isolated so that its failure cannot
  end the application.
- [ ] Consider additions to the Java syntax.

## Continuous Work

### Reload

Replacing methods in place stays in development because it preserves the state of
the edited module.

- [ ] Reconsider replacement in place once stable references make recreating a
  module cheaper.
- [ ] Avoid compiling the dependents of a recreated module when its API did not
  change. Compilation takes most of the time of a reload.
- [ ] Fall back safely to Tier 2 when JVM redefinition rejects an otherwise
  compatible candidate.
- [ ] Verify with injected faults that a failure in any candidate build or commit
  step preserves the exact previous application. Cover constructors, static
  initializers, linking, routes, beans, codecs, and the file system.
- [ ] Add focused compile tests for the diagnostics and output of code generation.
- [ ] Test route-only, annotation-only, and constructor-only changes to protect
  generated model hashing.
- [ ] Add classloader reclamation and metaspace soak tests.
- [ ] Make test runs isolated, parallel-safe, and independent of fixed work paths
  and ports.
- [ ] Improve test failures with automatic relevant log output and preserved
  command diagnostics.

### Performance evidence

- [ ] Benchmark Tier 1 and Tier 2 with representative application sizes and DAG
  shapes rather than only the demo.
- [ ] Record latency distributions for compilation, classification, activation,
  publication, and request waiting.
- [ ] Measure memory and classloader retention over repeated reloads.
- [ ] Use JFR to identify compiler and classloading bottlenecks before optimizing
  them.
- [ ] Investigate an incremental source index or native recursive watcher only
  when measurements show metadata scans are a bottleneck.

## Deferred

- [ ] Per-request objects. Handlers receive request data as parameters, and
  creating objects on demand would be an exception to eager creation.
- [ ] Conversion of kept records to a new version of their class, matching
  components by name and type.
- [ ] Other state serialization or migration across incompatible class changes.
- [ ] Connections and caches that survive a restart of the process, through a
  helper process or files.
- [ ] DI qualifiers, until references between modules and the whole-application
  graph are established.
- [ ] Provider or factory bindings for objects of libraries, beyond kept
  resources.
- [ ] Explicit `HEAD` and `OPTIONS` route annotations.
- [ ] Production-server features such as TLS, authentication frameworks,
  persistence abstractions, ORM, or templating.

## Not Planned

- Lazy loading or lazy creation of objects.
- Optional constructor dependencies.
- Annotation processors of libraries or applications.
- Maven and Gradle plugins. Jolt has its own build command.
- Broad feature parity with Spring, Quarkus, Micronaut, or Jakarta EE.
- Optimizations without representative measurements.
