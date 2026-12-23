# Repository Guide

## Toolchain and Commands

- Jolt runs on macOS and Linux. Set `JAVA_HOME` to JDK 25. Jolt needs that JDK's `java`, `javac`, `jar`, `jdeps`, and in-process compiler; the tests also need GNU Make, Bash, `curl`, and `sha256sum` or `shasum`.
- `make build` compiles only `src/` into ignored `work/jolt.jar`; it does not compile `examples/visitors/`.
- `make run` builds the JAR, compiles `examples/visitors/` in the running JVM, starts HTTP on `127.0.0.1:8080`, and watches indefinitely. Override with `SOURCE=/path/to/src make run` and/or `JOLT_HTTP_PORT=9090 make run`.
- `make unit` builds `work/jolt.jar`, then compiles and runs the JUnit tests in `test/jolt/`, which mirror the framework packages, with Jolt's agent active. Restart a running dev loop after it if the framework changed. When `work/lib/` lacks the pinned JUnit jar, it downloads it, which needs network access. JUnit is a test-only dependency; `make build` never uses it.
- `make test` runs `make unit`, then the complete reload demo on a temporary port, and writes `work/demo.log`, `work/http-demo.log`, and `work/http-failures.log`. There are no single-test, lint, formatter, or separate typecheck commands.
- Use `make build` for a focused framework/processor compile check; use `make unit` for module discovery, graph logic, and reload classification; use `make test` whenever application wiring, reload behavior, HTTP output, or fixtures may be affected. `make clean` removes everything under `work/`, including the JUnit jar.

## Architecture Boundaries

- `src/jolt/` is the stable, system-classloader layer. `DevLoop` is the composition root; `ReloadEngine` builds and atomically publishes `ActiveState` snapshots; `SourceGraph`, `ModuleCompiler`, `ModuleLayers`, and `RuntimeApplication` implement discovery, compilation, classloading, and dispatch. `make build` rejects framework package dependencies not listed in the `Makefile`. Read `docs/ARCHITECTURE.md` before changing these boundaries or reload invariants.
- `examples/visitors/` is reloadable application code. Each nonempty top-level directory is one module. Its sources can declare packages of any name that is not reserved for the JDK or Jolt; each package belongs to one module, and the package named after the module always belongs to it, because the bootstrap is generated there. Modules build bottom-up as `state`, `greeting`, `web` (`web -> greeting -> state`).
- Module edges are inferred by a small line-based import scanner: only an `import` that is complete on its line and whose longest known package belongs to another module, an `import module` of one, or a `requires` directive in the module's own `module-info.java` creates an edge. Fully qualified cross-module references without one of these will not wire the compile/classloader DAG correctly; cycles are rejected.
- Every module is compiled as a Java module on a module path, never on a class path. `ModuleDeclarations` supplies the declaration of a module without `module-info.java` and exports all its packages; a declared module exposes only what it exports and must read the module `jolt`. Exports are enforced by the compiler only: `module-info.class` counts in the fingerprint but is never loaded or redefined.
- The annotation processor generates `<module>.JoltModuleBootstrap` during each module compilation. Runtime DI and routes use this generated direct wiring, not reflection. Generated classes belong in `work/out/` or `work/tmp/`; never edit or commit `work/`.

## Reload and Test Contracts

- A reload that leaves the `ModuleFingerprint` of every changed module equal, with the same modules and imports, uses Tier 1 and preserves every object. The fingerprint ignores ordinary method code, private static constant values, debug data, and metadata derived from method bodies. Every other class-file difference forces Tier 2 for all changed modules and their transitive dependents, including constants, constructors, initializers, annotations, module directives, and the route model. Tier 2 also recreates the modules with a `@Direct` parameter whose implementation is recreated, and their dependents, from their running outputs. State survives only while its owning module classloader survives.
- The watcher only signals. `ReloadEngine.reload()` compares the sources on disk with the active graph, compiles the text it compared, and publishes the graph it compiled only on success, so a rejected edit stays pending. An edited module that does not compile, or has a source with a missing or reserved package, keeps its running sources in that graph while other edits are applied; a compilation error in an unedited module rejects the reload. Failures to read sources are retried; only a fatal JVM error, never a stack overflow, ends the process.
- `test/fixtures/1_greeting_body` through `test/fixtures/5_cycle` are complete replacement source fixtures copied in sequence by `make demo`. Step 4 intentionally fails during candidate bootstrap and must leave the previous `ActiveState` untouched. `Makefile` assertions depend on fixture versions, JSON fields, instance IDs, scores, module drop order, and exact reload log fragments; update fixtures and assertions together with related baseline or logging changes.
- Initial and reload-time application compilation happens through `ModuleCompiler` inside `DevLoop`. A successful `make build` therefore cannot detect errors in `examples/visitors/` or generated application wiring.

## Roadmap Decisions

- `docs/ROADMAP.md` records accepted, deferred, and excluded programming-model directions. Before implementing any roadmap item, use the question flow to agree its API and semantics with the user; roadmap examples are not finalized designs.
