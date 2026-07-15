# jolt — DAG-scoped drop-and-rebuild hot reload for the JVM

A working demo of the reload model we designed: a Java subset whose module
imports must form a DAG, compiled in topological order, with edits classified
by an API-vs-body hash split and reloaded with the *minimum* possible impact:

| Edit kind                  | Mechanism                          | What survives                          |
|----------------------------|------------------------------------|----------------------------------------|
| Body-only change (Tier 1)  | `Instrumentation.redefineClasses`  | Everything — same instances, same state |
| API change (Tier 2)        | Drop layer + transitive dependents, rebuild classloaders | Every layer *not* transitively dependent on the change, state included |
| Import cycle               | Rejected before compilation        | Everything — old code keeps running     |

The core invariant: **state has a lifetime equal to its layer.** Nothing is
migrated; a module's state lives exactly as long as no module it depends on
changes. Dependency direction *is* state-durability direction — expensive
state belongs at the bottom of the DAG.

## Layout

```
tool/src/jolt/            the framework (stable layer, system classloader)
  DevLoop.java            watcher, DAG analysis, compiler driver, tiered reload
  ModuleLoader.java       per-module classloader; delegation mirrors the import DAG
  Agent.java              instrumentation agent for Tier-1 in-place swaps
  api/                    Component / Registry / Ids — the rendezvous surface
app-src/                  demo app: core (owns a counter) <- service <- app
steps/                    scripted edits: body change, API change, core change, cycle
```

## Semantics enforced

- Modules compile **only against their declared (transitive) imports**, in
  topological order — declare-before-use at module granularity. (The real
  single-pass compiler would enforce it at declaration granularity within
  files too; javac is used here as the backend, so intra-module forward
  references are tolerated.)
- `api_hash` = SHA-256 of the `javap -p` member-signature listing;
  `body change` = byte-level class difference with equal `api_hash`. This maps
  exactly onto what `redefineClasses` permits, so Tier 1 is taken precisely
  when the JVM guarantees it is safe.
- Cross-layer references flow only through the framework `Registry`
  (system-loaded, stable identity). Dropping a layer evicts its entries, so
  no surviving structure can pin dead code — rebuilt layers re-register
  naturally when their `init` re-runs.
- Classloader delegation edges equal import edges, so a class can only ever
  resolve types from layers at or below itself: the invariant "every reference
  held by surviving code points to surviving classes" holds by construction.

## Run

Requires a JDK 25 (built and tested on Oracle GraalVM 25).

```
export JAVA_HOME=/path/to/graalvm-25
./run.sh            # interactive: edit files under app-src/ and watch
./demo.sh           # scripted 15-second demo of all four behaviors
./test.sh           # demo + 20 assertions over the captured log
```

## What the demo shows

1. Boot: `core, service, app` layers built, counter ticking from #1.
2. Edit `greet()`'s body → **tier 1**: output text changes between two ticks;
   `svc@` instance id and counter both unchanged.
3. Add a method to service → **tier 2**: `dropped=[service, app]`,
   `preserved=[core]` — new `svc@`/`app@` ids, same `core@` id, counter keeps
   counting.
4. Add a method to core → full drop; counter resets to #1.
5. Make core import app → `dependency cycle: app -> core -> app`, reload
   rejected, old code keeps ticking.

## Known simplifications

- Module granularity, not declaration granularity (that's the real compiler's
  job, stage 1 of the plan).
- `static final` constant inlining across modules isn't tracked (a body-level
  constant change could theoretically stale a dependent; the real compiler
  folds constants into `api_hash`).
- No thread draining — ticks are short and run under the reload lock.
- Dead-loader unloading is not verified with weak references yet (planned:
  post-reload GC + `WeakReference` diagnostic naming whatever pins a layer).
