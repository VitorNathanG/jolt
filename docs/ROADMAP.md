# Jolt Roadmap

> Keep this file limited to outstanding work. When an item is done, remove it;
> do not mark it as completed and do not move it to a completed section.

Jolt is a graph-aware Java development runtime for fast reload with selective
in-memory state preservation. The reload kernel is the product's differentiator;
framework features should not compromise its correctness or obscure that focus.

This document is an ordered set of priorities, not a commitment to specific
APIs. Programming-model work must still begin with an explicit design discussion
covering API shape, ownership, lifetime, failure behavior, and reload semantics.

## Reload Safety Follow-up

- [ ] Define cleanup behavior for retired output versions.
- [ ] Add full causal stack traces and a reload identifier to failure logs.

## Request Concurrency

- [ ] Compile and initialize candidates without holding a request lock.
- [ ] Allow ordinary requests to execute concurrently.
- [ ] Let in-flight requests finish against their original snapshot after a
  reload is published.
- [ ] Confirm that retired classloaders remain reachable only while requests or
  application-owned resources still use them.
- [ ] Measure request latency and reload handoff behavior under concurrent load.

## Graph Evolution

- [ ] Diff the active and candidate graphs to identify added, removed, retained,
  and changed modules.
- [ ] Treat a module rename as an explicit removal plus addition.
- [ ] Handle deletion of a module's final source file.
- [ ] Use the active graph to compute the dependents affected by removals.
- [ ] Use the candidate graph to compute the dependents affected by additions
  and changed dependency edges.
- [ ] Remove obsolete loaders, beans, routes, hashes, and outputs after a
  successful commit.
- [ ] Validate module names, package ownership, overlapping packages, and
  conflicts with stable or JDK packages.

## Module Model

- [ ] Replace line-based import scanning with explicit module metadata or
  dependencies derived from compiler symbols.
- [ ] Separate module identity from the first Java package segment.
- [ ] Support conventional packages such as `com.acme.greeting`.
- [ ] Detect static imports, fully qualified cross-module references, and all
  other supported Java dependency forms correctly.
- [ ] Make source roots, owned packages, and module dependencies explicit and
  diagnosable.
- [ ] Preserve alignment between compile-time visibility and runtime loader
  delegation.

## Reload Classification

- [ ] Replace human-oriented `javap` text hashing with a normalized class-file
  model using the JDK class-file API.
- [ ] Distinguish JVM redefine compatibility from compile-time ABI compatibility.
- [ ] Include constant values, annotation defaults, records, sealed types, nest
  metadata, and generated wiring in classification.
- [ ] Fall back safely to Tier 2 when JVM redefinition rejects an otherwise
  compatible candidate.
- [ ] Support one atomic Tier 1 operation for multiple body-only module edits.
- [ ] Report why a candidate selected Tier 1 or Tier 2.

## Candidate Validation

- [ ] Generate module metadata describing exported beans, required beans,
  codecs, routes, and generated-code compatibility.
- [ ] Validate all required bean dependencies across the candidate graph before
  invoking application constructors.
- [ ] Validate codec availability across modules before activation.
- [ ] Detect duplicate bean exports and route collisions across the complete
  candidate graph.
- [ ] Produce compiler-quality diagnostics for unresolved same-module
  dependencies.
- [ ] Define whether modules without Jolt annotations receive an empty bootstrap
  or are rejected explicitly.

## Test Architecture

- [ ] Keep the full reload demo as an end-to-end acceptance test.
- [ ] Add focused annotation-processor compile tests for diagnostics and
  generated source.
- [ ] Add graph tests for module creation, deletion, rename, source movement,
  dependency changes, and cycles.
- [ ] Add reload fault-injection tests for every candidate build and commit step.
- [ ] Verify that constructor, static-initializer, linking, route, bean, codec,
  and filesystem failures preserve the exact previous application.
- [ ] Test compilation failure in a changed module and in an affected dependent,
  followed by successful recovery.
- [ ] Test route-only, annotation-only, and constructor-only changes to protect
  generated model hashing.
- [ ] Test constants and other compile-time ABI changes.
- [ ] Test agent-unavailable Tier 2 fallback.
- [ ] Add concurrent and long-running request tests across reload publication.
- [ ] Add classloader reclamation and metaspace soak tests.
- [ ] Make test runs isolated, parallel-safe, and independent of fixed work paths
  and ports.

## Build And Developer Experience

- [ ] Add a finite command that compiles and validates application source
  without starting the watcher.
- [ ] Verify JDK 25, the in-process compiler, `javap` or its replacement, agent
  support, GNU Make, Bash, and `curl` during toolchain checks.
- [ ] Improve test failures with automatic relevant log output and preserved
  command diagnostics.
- [ ] Add CI for supported JDK 25 environments on Linux and macOS.
- [ ] Add configurable JVM arguments, watcher interval, HTTP address, output
  root, and diagnostics options.
- [ ] Clean abandoned staging directories automatically.
- [ ] Add structured reload events with timestamps, IDs, outcomes, affected
  modules, preserved modules, and per-phase timings.

## Packaging And Dependencies

- [ ] Decide whether Jolt will become a reload substrate, a standalone
  application framework, or remain a focused experimental runtime before
  broadening the public API.
- [ ] Separate stable application APIs, annotation processing, the development
  runtime and agent, and HTTP integration into clear artifacts if Jolt becomes
  consumable outside this repository.
- [ ] Define Maven and Gradle integration.
- [ ] Support configurable third-party application dependencies and additional
  annotation processors.
- [ ] Define resource loading and reload behavior.
- [ ] Define how a Jolt application is compiled, packaged, and run outside the
  development watcher.
- [ ] Document API, SPI, generated-code, and runtime compatibility rules.

## Performance And Evidence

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

## Programming Model: After Kernel Safety

- [ ] Design typed exception-to-response mapping, including mapper specificity,
  inheritance, fallback behavior, ownership, and mapper failure.
- [ ] Design middleware and interceptors, including cross-module ordering,
  short-circuiting, exception interaction, scope, and reload ownership.
- [ ] Design bean lifecycle and candidate cleanup before introducing additional
  scopes.
- [ ] Design per-request scope together with snapshot ownership, concurrency,
  cleanup, and retired-loader behavior.

## Framework Track

These items become priorities only if Jolt is explicitly developed as a
standalone HTTP framework.

- [ ] Add path parameters and typed query, header, and cookie binding.
- [ ] Preserve repeated query values and define optional and default-value
  semantics.
- [ ] Add typed configuration from environment variables, system properties,
  and files with explicit precedence and reload behavior.
- [ ] Provide optional general-purpose JSON integration without coupling core to
  one serializer.
- [ ] Add provider or factory bindings for interfaces and third-party values
  before considering richer dependency injection features.
- [ ] Add separate minimal, stateful-reload, typed-JSON, and failure-recovery
  examples.

## Deferred

- [ ] Generated route trie, until path-routing requirements or benchmarks
  justify replacing exact map lookup.
- [ ] DI qualifiers, until provider bindings and complete graph validation are
  established.
- [ ] Collection injection for multiple bean implementations.
- [ ] Explicit `HEAD` and `OPTIONS` route annotations.
- [ ] State serialization or migration across incompatible class changes.
- [ ] Production-server features such as TLS, authentication frameworks,
  persistence abstractions, ORM, or templating.

## Not Planned

- Optional constructor dependencies. Constructor dependencies remain mandatory
  unless this decision is explicitly revisited.
- Broad feature parity with Spring, Quarkus, Micronaut, or Jakarta EE.
- Optimizations without representative measurements.
