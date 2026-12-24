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
  dependencies between objects. Jolt adds no other restriction to Java, except that
  a `module-info.java` must have the name of its directory and read `jolt`, that
  every source is in the directory of a module and declares a package if it has code,
  that a package belongs to one module and is not reserved for the JDK, Jolt or a
  library, that no class has a name reserved for generated classes, that no class is in
  two libraries, that no library has a package of the JDK or Jolt, and that `requires`
  and `import module` cannot name a library.
- Creation is eager. Every object is created before the application, or a reloaded
  version of it, is published. In development, every class of a module is loaded before
  that too, and those of libraries at their first use; a release resolves the wiring during its build and lets the JVM load classes at
  their first use. An error in the wiring therefore stops the build or the start, or
  rejects the reload, and never appears on first use.
- Constructor dependencies are mandatory.
- A module can depend on an interface that any module implements. It receives a stable
  reference, which forwards each call to the current implementation and preserves the
  consumer when that is recreated. With `@Direct`, whose name is provisional, it
  receives the implementation itself and is recreated with it. A release always
  passes the implementation itself.
- Wiring is generated ahead of execution. It uses no reflection at run time.
- A release build contains no reload infrastructure: no watcher, compiler, agent,
  or per-module classloader.
- Jolt builds what it can reasonably build and validate itself, such as JSON. A
  third-party library is used only where that is unreasonable, as for database
  drivers. JUnit is used only by Jolt's own tests.

## Faster Tests

This comes first; the stages after it continue afterwards. `make test` took 75 to 103
seconds on an Apple M5 with ten processors, mostly because the tests run one after
another and wait for real time limits. A profile found no work in the framework
itself that is worth avoiding for this: most processor time belongs to `javac`.

Done when `make test` runs every present test and check in about 30 seconds on that
computer, and ten runs in a row pass.

- [ ] Let the application set the limits for running requests and for closing objects
  at the end of the process. The tests then use short limits instead of waiting for
  the default ones.
- [ ] Run test classes in parallel, with one worker for every two processors. Run the
  methods of a class in parallel only if they mostly wait or start processes.
- [ ] Build the framework once in `make test`, and run the demo at the same time as
  the JUnit tests.
- [ ] Build releases inside the test process, except in tests of the command itself.
- [ ] Remove fixed pauses and busy waiting from tests where a shorter time or a
  signal shows the same.

## Reliable Base

Done when no known issue stops or blocks an application, and every change is
tested on Linux and macOS.

- [ ] Fix the defects in [KNOWN-ISSUES.md](KNOWN-ISSUES.md).

## Web Framework

Done when a JSON service with a database, configuration, error handling, and typed
request values needs no workaround, and a slow request delays neither other requests
nor the recreation of a module.

### Programming model

- [ ] Convert JSON values to the types of an application and back, with code generated at
  compilation, for typed bodies of routes and for applications without HTTP.
- [ ] Design typed exception-to-response mapping, including mapper specificity,
  inheritance, fallback behavior, ownership, and mapper failure.
- [ ] Design middleware and interceptors, including cross-module ordering,
  short-circuiting, exception interaction, scope, and reload ownership.
- [ ] Validate codecs and detect route collisions across the whole application at
  build time.

### Server and database

- [ ] Build Jolt's own HTTP server. The one of the JDK remains in use until then.
- [ ] Report during the end of the process that it accepts no more requests.
- [ ] Add a connection pool, and allow its type as the result of a `@Kept` method. It
  rolls back unfinished transactions when a connection is returned.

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
- [ ] Define cleanup of retired output versions, the outputs of ended processes, and
  abandoned staging directories.

## Other Kinds Of Applications

Done when each kind runs on the same core without HTTP.

- [ ] Command-line tools: arguments, exit codes, and startup time, which eager
  creation makes grow with the size of the application.
- [ ] Batch jobs: long executions, and what a reload does to one in progress.
- [ ] Desktop applications: windows, the user-interface thread, and state that
  survives a reload.

## Compiler And Language

Jolt uses `javac` until njavac, a separate Java compiler written in Rust,
supports the Java that applications need.

- [ ] Define the contract between Jolt and a compiler: sources and dependencies as
  input, classes and diagnostics as output.
- [ ] Integrate njavac behind that contract, isolated so that its failure cannot
  end the application.
- [ ] Consider additions to the Java syntax.

## Continuous Work

### Reload

Replacing methods in place stays in development because it preserves the state of
the edited module.

- [ ] Reconsider replacement in place, because stable references make recreating a
  module cheaper.
- [ ] Avoid compiling the dependents of a recreated module when its API did not
  change. Compilation takes most of the time of a reload.
- [ ] Fall back safely to Tier 2 when JVM redefinition rejects an otherwise
  compatible candidate.
- [ ] Verify with injected faults that a failure in any candidate build or commit
  step preserves the exact previous application. Cover constructors, static
  initializers, linking, routes, beans, codecs, and the file system.
- [ ] Add classloader reclamation and metaspace soak tests.
- [ ] Make test runs isolated, parallel-safe, and independent of fixed work paths
  and ports.
- [ ] Improve test failures with automatic relevant log output and preserved
  command diagnostics.

### Performance evidence

- [ ] Benchmark Tier 1 and Tier 2 with representative application sizes and DAG
  shapes rather than only the demo.
- [ ] Record latency distributions for compilation, classification, activation,
  and publication.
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

- Lazy creation of objects.
- Optional constructor dependencies.
- Annotation processors of libraries or applications.
- Maven and Gradle plugins. Jolt has its own build command.
- Broad feature parity with Spring, Quarkus, Micronaut, or Jakarta EE.
- Optimizations without representative measurements.
