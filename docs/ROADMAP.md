# Jolt Roadmap

> Keep this file limited to outstanding work. When an item is done, remove it;
> do not mark it as completed and do not move it to a completed section.

Jolt is a new way to build highly modular applications on the JVM. Applications
are written in Java, and the JDK, the JVM, and the Java language are the base,
not the limit. Web servers, command-line tools, batch jobs, and desktop
applications should all share one core. The web framework is the first component
built on that core. Fast reload that preserves state is a property of the
platform, and no feature may compromise its correctness.

The stages below are ordered. Items inside a stage are not. An item states a
direction, not a final API: agree its design before implementing it, including
ownership, lifetime, failure behavior, and reload semantics.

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

## Reliable Base

Done when no known issue stops or blocks an application, and every change is
tested on Linux and macOS.

- [ ] Fix the defects in [KNOWN-ISSUES.md](KNOWN-ISSUES.md).
- [ ] Define whether modules without Jolt annotations receive an empty bootstrap
  or are rejected explicitly.
- [ ] Add CI for supported JDK 25 environments on Linux and macOS.
- [ ] Verify JDK 25, the in-process compiler, agent support, GNU Make, Bash, and
  `curl` during toolchain checks.
- [ ] Test the Tier 2 fallback when the agent is unavailable.

## Module Model And Core

Done when a module can use an implementation from a module it does not import,
hide its internals, and release its resources, and when the core contains no HTTP
type.

### Interfaces between modules

A module can depend on an interface that a module above it implements. The
following design is agreed:

- The consumer receives a stable reference: a generated class that implements the
  interface and forwards each call to the current implementation. Recreating the
  implementing module changes the target and preserves the consumer.
- A constructor parameter can ask for the implementation itself. Its module is
  then recreated together with the implementing one. The name of the annotation
  is open.
- Objects are created in the order of their own dependencies, which can differ
  from the order in which modules are compiled.
- An interface without an implementation, or with more than one, rejects the
  application. So does a cycle between objects, although a reference could hide
  it.
- Stable references exist only in development. A release passes the implementation
  itself. Code that depends on its concrete type or identity must ask for it
  directly.
- Generated classes have reserved names. A clash with an application class is a
  compilation error that names both.

Outstanding work:

- [ ] Specify and implement stable and direct references between modules.
- [ ] Define when the target changes for requests that are running during a
  reload, so that one request does not use two versions.
- [ ] Define references to interfaces that no application module owns, such as
  those of the JDK or a library.

### Boundaries and identity

- [ ] Let a module declare what it exposes and reject the use of its internals.
- [ ] Separate module identity from the first Java package segment.
- [ ] Support conventional packages such as `com.acme.greeting`.
- [ ] Make source roots, owned packages, and module dependencies explicit and
  diagnosable.
- [ ] Replace line-based import scanning with explicit module metadata or
  dependencies derived from compiler symbols.
- [ ] Detect fully qualified cross-module references and all other supported Java
  dependency forms correctly.
- [ ] Preserve alignment between compile-time visibility and runtime loader
  delegation.
- [ ] Validate module names, package ownership, overlapping packages, and
  conflicts with stable or JDK packages.

### Lifecycle

- [ ] Design how objects release threads, connections, and other resources when
  their module is recreated or removed, when a candidate fails, and at shutdown.

### Core and generated wiring

- [ ] Separate the core contract for modules and objects from routes, requests,
  and codecs.
- [ ] Make code generation independent of the compiler. Evaluate reading
  annotations from compiled classes and generating bytecode, against the current
  annotation processor. Diagnostics must still point to the source.
- [ ] Generate module metadata describing exported beans, required beans,
  codecs, routes, and generated-code compatibility.
- [ ] Validate all required bean dependencies across the candidate graph before
  invoking application constructors.
- [ ] Detect duplicate bean exports across the complete candidate graph.
- [ ] Produce compiler-quality diagnostics for unresolved same-module
  dependencies.

## Web Framework

Done when a JSON service with configuration, error handling, and path parameters
needs no workaround, and a slow request delays neither other requests nor a
reload.

### Requests during a reload

- [ ] Compile and initialize candidates without holding a request lock.
- [ ] Allow ordinary requests to execute concurrently.
- [ ] Let in-flight requests finish against their original snapshot after a
  reload is published.
- [ ] Confirm that retired classloaders remain reachable only while requests or
  application-owned resources still use them.
- [ ] Add concurrent and long-running request tests across reload publication.
- [ ] Measure request latency and reload handoff behavior under concurrent load.

### Programming model

- [ ] Add path parameters and typed query, header, and cookie binding.
- [ ] Preserve repeated query values and define optional and default-value
  semantics.
- [ ] Provide optional general-purpose JSON integration without coupling the web
  component to one serializer.
- [ ] Add typed configuration from environment variables, system properties, and
  files with explicit precedence and reload behavior.
- [ ] Design typed exception-to-response mapping, including mapper specificity,
  inheritance, fallback behavior, ownership, and mapper failure.
- [ ] Design middleware and interceptors, including cross-module ordering,
  short-circuiting, exception interaction, scope, and reload ownership.
- [ ] Design per-request scope together with snapshot ownership, concurrency,
  cleanup, and retired-loader behavior.
- [ ] Validate codec availability and detect route collisions across the complete
  candidate graph before activation.
- [ ] Add separate minimal, stateful-reload, typed-JSON, and failure-recovery
  examples.

## Complete Development Cycle

Done when a separate project can use libraries, run its tests, and produce an
application that runs without the watcher, all without copying Jolt's code.

### Tests of applications

- [ ] Run only the tests of the modules affected by an edit and report the result
  together with the reload.

### Libraries and packaging

- [ ] Support configurable third-party application dependencies, including their
  classloading and what they retain after a reload.
- [ ] Decide how annotation processors of libraries are supported.
- [ ] Add provider or factory bindings for third-party values before considering
  richer dependency injection features.
- [ ] Define resource loading and reload behavior.
- [ ] Produce a release build with a generated entry point and a normal classpath,
  and allow application tests to run against it.
- [ ] Add a finite command that compiles and validates application source without
  starting the watcher.
- [ ] Define Maven and Gradle integration.
- [ ] Separate the core, the web component, code generation, and the development
  runtime and agent into clear artifacts.
- [ ] Document API, SPI, generated-code, and runtime compatibility rules.

### Development runtime

- [ ] Add full causal stack traces and a reload identifier to failure logs.
- [ ] Add structured reload events with timestamps, IDs, outcomes, affected
  modules, preserved modules, and per-phase timings.
- [ ] Report why a candidate selected Tier 1 or Tier 2.
- [ ] Add configurable JVM arguments, watcher interval, HTTP address, output
  root, and diagnostics options.
- [ ] Define cleanup of retired output versions and abandoned staging
  directories.

## Other Kinds Of Applications

Done when each kind runs on the same core without HTTP.

- [ ] Command-line tools: arguments, exit codes, and startup time. They come first
  because they show at the lowest cost whether the core is independent of the
  web.
- [ ] Batch jobs: long executions, and what a reload does to one in progress.
- [ ] Desktop applications: windows, the user-interface thread, and state that
  survives a reload.

## Compiler And Language

Jolt uses `javac` until njavac, a separate Java compiler written in Rust,
supports the Java that applications and Jolt's generated code need. Compilation
takes most of the time of a reload, so this stage aims at the largest cost.

- [ ] Define the contract between Jolt and a compiler: sources and dependencies as
  input, classes and diagnostics as output.
- [ ] Integrate njavac behind that contract, isolated so that its failure cannot
  end the application.
- [ ] Consider additions to the Java syntax.

## Continuous Work

### Reload correctness

- [ ] Distinguish JVM redefine compatibility from compile-time ABI compatibility.
- [ ] Fall back safely to Tier 2 when JVM redefinition rejects an otherwise
  compatible candidate.
- [ ] Keep the full reload demo as an end-to-end acceptance test.
- [ ] Add focused compile tests for the diagnostics and output of code generation.
- [ ] Add reload fault-injection tests for every candidate build and commit step.
- [ ] Verify that constructor, static-initializer, linking, route, bean, codec,
  and filesystem failures preserve the exact previous application.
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
- [ ] Compare selective reload with whole-application restart and whole-loader
  replacement.
- [ ] Measure memory and classloader retention over repeated reloads.
- [ ] Use JFR to identify compiler and classloading bottlenecks before adding
  compiler-context reuse or incremental compilation.
- [ ] Investigate an incremental source index or native recursive watcher only
  when measurements show metadata scans are a bottleneck.

## Deferred

- [ ] Generated route trie, until path-routing requirements or benchmarks
  justify replacing exact map lookup.
- [ ] DI qualifiers, until references between modules and complete graph
  validation are established.
- [ ] Collection injection for multiple bean implementations.
- [ ] Explicit `HEAD` and `OPTIONS` route annotations.
- [ ] State serialization or migration across incompatible class changes.
- [ ] Production-server features such as TLS, authentication frameworks,
  persistence abstractions, ORM, or templating.

## Not Planned

- Lazy loading or lazy creation of objects.
- Optional constructor dependencies.
- Broad feature parity with Spring, Quarkus, Micronaut, or Jakarta EE.
- Optimizations without representative measurements.
