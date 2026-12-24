package jolt.reload;

import jolt.compile.CompileErrors;
import jolt.compile.CompiledModule;
import jolt.compile.Directories;
import jolt.compile.ModuleCompiler;
import jolt.compile.ModuleFingerprint;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.model.WiringException;
import jolt.runtime.ClassRedefiner;
import jolt.runtime.ModuleLayers;
import jolt.source.ApplicationGraph;
import jolt.source.ApplicationSources;
import jolt.source.SourceChanges;
import jolt.source.SourceEncodingException;
import jolt.source.SourceGraph;
import jolt.source.SourceModule;
import jolt.spi.ApplicationObjects;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Coordinates initial activation and atomic DAG-scoped reload transactions.
 *
 * @param <V> the view of the application that a component, such as a web router, builds from its objects
 */
public final class ReloadEngine<V> {
    /** Uses the view during the call and does not keep it. */
    @FunctionalInterface
    public interface ViewCall<V, R> {
        R call(V view) throws Throwable;
    }

    private static final String REJECTED = " — reload rejected, previous code keeps running";
    private static final String ABORTED = "reload aborted — previous code keeps running";

    private final Path sourceRoot;
    private final Path outputRoot;
    private final Path stagingRoot;
    private final Object lock = new Object();
    private final ModuleCompiler compiler;
    private final ClassRedefiner redefiner;
    private final Function<ApplicationObjects, V> component;
    private final Consumer<String> log;
    /** Also contains edits that were not applied. */
    private ApplicationSources lastRead = ApplicationSources.none();
    private final AtomicReference<ActiveState<V>> active;

    /**
     * The component builds a view for each version whose objects are recreated. It must not call methods of the
     * application: their references still lead to the previous version, and a replacement in place keeps the view.
     */
    public ReloadEngine(Path sourceRoot, Path outputRoot, Path stagingRoot, Path frameworkJar,
                        Function<ApplicationObjects, V> component, Consumer<String> log) {
        this.sourceRoot = sourceRoot;
        this.outputRoot = outputRoot;
        this.stagingRoot = stagingRoot;
        this.compiler = ModuleCompiler.forDevelopment(frameworkJar);
        this.redefiner = new ClassRedefiner();
        this.component = component;
        this.log = log;
        ModuleLayers emptyLayers = new ModuleLayers(outputRoot);
        emptyLayers.seal();
        this.active = new AtomicReference<>(
                new ActiveState<>(ApplicationGraph.empty(), emptyLayers, Optional.empty()));
    }

    public boolean hotSwapAvailable() { return redefiner.available(); }
    public String graphDescription() { return active.get().graphDescription(); }
    public List<String> moduleOrder() { return active.get().moduleOrder(); }

    public void initialize() throws Throwable {
        lastRead = lastRead.readAgain(sourceRoot);
        lastRead.requireOnlyModules();
        requireNone(lastRead.sourceErrors().values().stream().flatMap(List::stream).toList());
        ApplicationGraph discovered = lastRead.graph();
        ModuleLayers initialLayers = new ModuleLayers(outputRoot);
        for (String moduleName : discovered.order()) {
            SourceModule module = discovered.module(moduleName);
            Path output = Directories.recreate(initialLayers.initialOutputOf(moduleName));
            ModuleCompiler.CompilationResult result = compiler.compile(module, output,
                    discovered.dependenciesOf(moduleName).stream().map(initialLayers::outputOf).toList());
            requireNone(result.errors());
            initialLayers.record(moduleName, new CompiledModule(output, ModuleFingerprint.of(output), modelIn(result)));
        }
        ObjectGraph objects = resolveInitial(
                discovered.order().stream().map(module -> initialLayers.compiledOf(module).model()).toList());
        for (String moduleName : discovered.order())
            initialLayers.load(moduleName, discovered.dependenciesOf(moduleName));
        initialLayers.createObjects(objects);
        V view = component.apply(initialLayers.objects());
        initialLayers.seal();
        active.set(new ActiveState<>(discovered, initialLayers, Optional.of(view)));
    }

    /** Calls with the view of the running application, which no reload replaces during the call. */
    public <R> R use(ViewCall<V, R> action) throws Throwable {
        synchronized (lock) {
            return action.call(active.get().view()
                    .orElseThrow(() -> new IllegalStateException("the application has not started")));
        }
    }

    /**
     * Applies the differences between the sources on disk and the running application, except edits to modules that do
     * not compile, cannot be parsed, or whose packages are missing or reserved, or changes nothing. Fails when the
     * sources cannot be read, in which case the caller can try again.
     */
    public void reload() throws IOException {
        ReloadProfile profile = new ReloadProfile();
        synchronized (lock) {
            Optional<ApplicationSources> sources = readSources(profile);
            try {
                if (sources.isPresent()) apply(sources.get(), profile);
            } catch (SourceGraph.RootException e) {
                rejectGraph(e, "root-rejected", profile);
            } catch (SourceGraph.ConflictException e) {
                rejectGraph(e, "conflict-rejected", profile);
            } catch (SourceGraph.CycleException e) {
                rejectGraph(e, "cycle-rejected", profile);
            } catch (WiringException e) {
                profile.outcome("wiring-rejected");
                logErrors(e);
                log.accept(ABORTED);
            } catch (VirtualMachineError e) {
                if (!(e instanceof StackOverflowError)) throw e;
                reject(e, profile);
            } catch (Throwable e) {
                reject(e, profile);
            } finally {
                log.accept(profile.summary());
            }
        }
    }

    private void rejectGraph(RuntimeException reason, String outcome, ReloadProfile profile) {
        profile.outcome(outcome);
        log.accept("ERROR " + reason.getMessage() + REJECTED);
    }

    private void reject(Throwable failure, ReloadProfile profile) {
        profile.outcome("reload-error");
        log.accept("ERROR during reload: " + describe(failure) + REJECTED);
    }

    /** Application exceptions can fail to describe themselves. */
    private static String describe(Throwable failure) {
        try {
            return failure.toString();
        } catch (Exception | StackOverflowError broken) {
            return failure.getClass().getName();
        }
    }

    /** Returns nothing when a source is not valid text. */
    private Optional<ApplicationSources> readSources(ReloadProfile profile) throws IOException {
        long phase = System.nanoTime();
        try {
            lastRead = lastRead.readAgain(sourceRoot);
            return Optional.of(lastRead);
        } catch (SourceEncodingException e) {
            profile.outcome("encoding-rejected");
            log.accept("ERROR " + e.getMessage() + REJECTED);
            return Optional.empty();
        } finally {
            profile.scannedSince(phase);
        }
    }

    private void apply(ApplicationSources sources, ReloadProfile profile) throws Throwable {
        sources.requireOnlyModules();
        ActiveState<V> current = active.get();
        Map<String, List<String>> sourceErrors = timedScan(sources::sourceErrors, profile);
        Set<String> pending = new TreeSet<>(sourceErrors.keySet());
        if (!pending.isEmpty()) {
            logChanges(sources.filesChangedFrom(current.graph()));
            sourceErrors.values().forEach(errors -> errors.forEach(log));
        }
        ApplicationGraph candidate = timedScan(sources.withoutEditsTo(pending, current.graph())::graph, profile);
        SourceChanges changes = current.graph().changesTo(candidate);
        if (pending.isEmpty()) {
            if (changes.isEmpty()) {
                profile.outcome("no-change");
                log.accept("sources match the running application");
                return;
            }
            logChanges(changes.files());
        }

        Map<String, CompiledModule> staged = new HashMap<>();
        while (!changes.isEmpty()) {
            Optional<String> uncompilable = tryApply(current, candidate, changes, staged, profile);
            if (uncompilable.isEmpty()) {
                if (!pending.isEmpty())
                    log.accept("pending: " + pending + " did not compile — other edits were applied without "
                            + (pending.size() == 1 ? "it" : "them"));
                return;
            }
            String module = uncompilable.get();
            if (!candidate.edits(module, current.graph())) {
                if (pending.contains(module))
                    log.accept("the running version of [" + module + "] does not compile with the other edits");
                break;
            }
            pending.add(module);
            ApplicationGraph remaining = candidate.withoutEditsTo(module, current.graph());
            discardRewired(staged, candidate, remaining);
            candidate = remaining;
            changes = current.graph().changesTo(candidate);
        }
        profile.outcome("compile-error");
        log.accept(ABORTED);
    }

    /**
     * Discards the outputs of modules whose imports changed when a module was held back, and of their dependents. The
     * others stay valid, because staged modules precede the held one in dependency order.
     */
    private static void discardRewired(Map<String, CompiledModule> staged, ApplicationGraph before,
                                       ApplicationGraph after) {
        Set<String> rewired = staged.keySet().stream()
                .filter(module -> !after.module(module).imports().equals(before.module(module).imports()))
                .collect(Collectors.toSet());
        staged.keySet().removeAll(rewired);
        staged.keySet().removeAll(after.dependentsOf(rewired));
    }

    private static <T> T timedScan(Supplier<T> part, ReloadProfile profile) {
        long phase = System.nanoTime();
        try {
            return part.get();
        } finally {
            profile.scannedSince(phase);
        }
    }

    private void logChanges(Set<Path> files) {
        log.accept("change detected: " + files.stream().sorted().map(sourceRoot::relativize).toList());
    }

    /** Applies the changes, or changes nothing and returns the first module that does not compile. */
    private Optional<String> tryApply(ActiveState<V> current, ApplicationGraph candidate, SourceChanges changes,
                                      Map<String, CompiledModule> staged, ReloadProfile profile) throws Throwable {
        List<String> changed = candidate.order().stream().filter(changes.changed()::contains).toList();
        boolean compatible = redefiner.available() && candidate.sameStructureAs(current.graph());
        for (String module : changed) {
            if (!compatible) break;
            if (!stage(module, current, candidate, staged, profile)) return Optional.of(module);
            compatible = staged.get(module).fingerprint().equals(current.layers().compiledOf(module).fingerprint());
        }
        if (compatible) {
            applyTierOne(current, candidate, changed, staged, profile);
            return Optional.empty();
        }

        Set<String> affected = new TreeSet<>(changes.changed());
        affected.addAll(candidate.dependentsOf(changes.changed()));
        List<String> rebuildOrder = candidate.order().stream().filter(affected::contains).toList();
        for (String module : rebuildOrder)
            if (!stage(module, current, candidate, staged, profile)) return Optional.of(module);
        applyTierTwo(current, candidate, changes, rebuildOrder, staged, profile);
        return Optional.empty();
    }

    /**
     * Compiles a module that is not staged yet, against the staged outputs of its dependencies or the active outputs of
     * those not staged.
     * Returns false after reporting compilation errors.
     */
    private boolean stage(String module, ActiveState<V> current, ApplicationGraph candidate,
                          Map<String, CompiledModule> staged, ReloadProfile profile) throws IOException {
        if (staged.containsKey(module)) return true;
        List<Path> dependencies = candidate.dependenciesOf(module).stream()
                .map(name -> staged.containsKey(name) ? staged.get(name).output() : current.layers().outputOf(name))
                .toList();
        Path output = Directories.recreate(stagingRoot.resolve(module + "-" + System.nanoTime()));
        long phase = System.nanoTime();
        ModuleCompiler.CompilationResult compilation = compiler.compile(candidate.module(module), output, dependencies);
        profile.compiledSince(phase);
        if (!compilation.errors().isEmpty()) {
            compilation.errors().forEach(log);
            return false;
        }
        phase = System.nanoTime();
        staged.put(module, new CompiledModule(output, ModuleFingerprint.of(output), modelIn(compilation)));
        profile.fingerprintedSince(phase);
        return true;
    }

    private void applyTierOne(ActiveState<V> current, ApplicationGraph candidate, List<String> changed,
                              Map<String, CompiledModule> staged, ReloadProfile profile) throws Exception {
        long phase = System.nanoTime();
        Map<String, CompiledModule> promoted = new LinkedHashMap<>();
        List<String> redefined;
        boolean committed = false;
        try {
            for (String module : changed) promoted.put(module, promote(staged.get(module), module));
            ModuleLayers updatedLayers = current.layers().withCompiled(promoted);
            ActiveState<V> updated = new ActiveState<>(candidate, updatedLayers, current.view());
            redefined = redefiner.redefine(promoted.keySet(), current.layers(), updatedLayers);
            active.set(updated);
            committed = true;
        } finally {
            if (!committed) promoted.values().forEach(module -> deleteFailedOutput(module.output()));
        }
        profile.appliedSince(phase);
        profile.outcome("tier-1");
        log.accept("tier 1: hot-swapped " + redefined
                + " in-place (compatible change) — nothing dropped, all instances and state survive");
    }

    private void applyTierTwo(ActiveState<V> current, ApplicationGraph candidate, SourceChanges changes,
                              List<String> rebuildOrder, Map<String, CompiledModule> staged, ReloadProfile profile)
            throws Throwable {
        long phase = System.nanoTime();
        Map<String, CompiledModule> promoted = new HashMap<>();
        Set<String> recreated = new TreeSet<>(rebuildOrder);
        ObjectGraph objects = new ObjectGraph(candidate.order().stream()
                .map(module -> recreated.contains(module) ? staged.get(module) : current.layers().compiledOf(module))
                .map(CompiledModule::model).toList());
        addDirectConsumers(recreated, objects.directDependencies(), candidate);
        boolean committed = false;
        try {
            for (String module : rebuildOrder) promoted.put(module, promote(staged.get(module), module));
            ModuleLayers candidateLayers = load(recreated, current, candidate, promoted);
            candidateLayers.createObjects(objects);
            V view = component.apply(candidateLayers.objects());
            candidateLayers.seal();
            ActiveState<V> updated = new ActiveState<>(candidate, candidateLayers, Optional.of(view));
            candidateLayers.switchReferences();
            active.set(updated);
            committed = true;
        } finally {
            if (!committed) {
                for (CompiledModule module : promoted.values()) deleteFailedOutput(module.output());
            }
        }
        profile.appliedSince(phase);
        profile.outcome("tier-2");
        List<String> dropped = candidate.order().stream().filter(recreated::contains).toList();
        List<String> preserved = candidate.order().stream().filter(module -> !recreated.contains(module)).toList();
        log.accept("tier 2: changes in " + changes.changed() + " — dropped=" + dropped
                + " (loaders, instances, state), preserved=" + preserved
                + (preserved.isEmpty() ? "" : " (their state survives untouched)")
                + (changes.removed().isEmpty() ? "" : ", removed=" + changes.removed()));
        Set<String> added = new TreeSet<>(recreated);
        rebuildOrder.forEach(added::remove);
        if (!added.isEmpty()) log.accept("recreated for direct parameters: " + added);
    }

    /** Loads the recreated modules above the preserved ones. Those that were not compiled use their running outputs. */
    private static ModuleLayers load(Set<String> recreated, ActiveState<?> current, ApplicationGraph candidate,
                                     Map<String, CompiledModule> compiled) throws Exception {
        Set<String> preserved = new HashSet<>(candidate.names());
        preserved.removeAll(recreated);
        ModuleLayers layers = current.layers().retaining(preserved);
        for (String module : candidate.order()) {
            if (!recreated.contains(module)) continue;
            layers.record(module, compiled.containsKey(module) ? compiled.get(module)
                    : current.layers().compiledOf(module));
            layers.load(module, candidate.dependenciesOf(module));
        }
        return layers;
    }

    /** Adds the modules that directly use an object of a recreated one, and their dependents, until none is missing. */
    private static void addDirectConsumers(Set<String> recreated, Map<String, Set<String>> directDependencies,
                                           ApplicationGraph candidate) {
        int previous;
        do {
            previous = recreated.size();
            Set<String> consumers = new HashSet<>();
            directDependencies.forEach((consumer, implementing) -> {
                if (!Collections.disjoint(implementing, recreated)) consumers.add(consumer);
            });
            recreated.addAll(consumers);
            recreated.addAll(candidate.dependentsOf(consumers));
        } while (recreated.size() > previous);
    }

    private CompiledModule promote(CompiledModule staged, String module) throws IOException {
        Path output = outputRoot.resolve(".versions").resolve(module + "-" + System.nanoTime());
        return staged.movedTo(Directories.move(staged.output(), output));
    }

    private void deleteFailedOutput(Path output) {
        try {
            Directories.delete(output);
        } catch (IOException cleanupFailure) {
            log.accept("ERROR cleaning failed candidate output " + output + ": " + cleanupFailure);
        }
    }

    private void requireNone(List<String> compilationErrors) {
        if (compilationErrors.isEmpty()) return;
        compilationErrors.forEach(log);
        throw new IllegalStateException("initial application compilation failed");
    }

    private ObjectGraph resolveInitial(List<ModuleModel> modules) {
        try {
            return new ObjectGraph(modules);
        } catch (WiringException e) {
            logErrors(e);
            throw new IllegalStateException("initial application wiring failed");
        }
    }

    private void logErrors(WiringException failure) {
        failure.errors().forEach(error -> log.accept(CompileErrors.of(error)));
    }

    private static ModuleModel modelIn(ModuleCompiler.CompilationResult result) { return result.model().orElseThrow(); }
}
