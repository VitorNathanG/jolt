package jolt.reload;

import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.compile.ModuleCompiler;
import jolt.compile.ModuleFingerprint;
import jolt.runtime.ClassRedefiner;
import jolt.runtime.ModuleLayers;
import jolt.source.ApplicationGraph;
import jolt.source.SourceChanges;
import jolt.source.SourceEncodingException;
import jolt.source.SourceGraph;
import jolt.source.SourceModule;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Coordinates initial activation and atomic DAG-scoped reload transactions. */
public final class ReloadEngine {
    private static final String REJECTED = " — reload rejected, previous code keeps running";

    private final Path sourceRoot;
    private final Path outputRoot;
    private final Path stagingRoot;
    private final Object lock = new Object();
    private final ModuleCompiler compiler;
    private final ClassRedefiner redefiner;
    private final Consumer<String> log;
    private final AtomicReference<ActiveState> active;

    public ReloadEngine(Path sourceRoot, Path outputRoot, Path stagingRoot, Path frameworkJar,
                        Consumer<String> log) {
        this.sourceRoot = sourceRoot;
        this.outputRoot = outputRoot;
        this.stagingRoot = stagingRoot;
        this.compiler = new ModuleCompiler(frameworkJar);
        this.redefiner = new ClassRedefiner();
        this.log = log;
        ModuleLayers emptyLayers = new ModuleLayers(outputRoot);
        emptyLayers.seal();
        this.active = new AtomicReference<>(new ActiveState(ApplicationGraph.empty(), emptyLayers));
    }

    public boolean hotSwapAvailable() { return redefiner.available(); }
    public String graphDescription() { return active.get().graphDescription(); }
    public List<String> moduleOrder() { return active.get().moduleOrder(); }

    public void initialize() throws Exception {
        ApplicationGraph discovered = ApplicationGraph.scan(sourceRoot);
        ModuleLayers initialLayers = new ModuleLayers(outputRoot);
        for (String moduleName : discovered.order()) {
            SourceModule module = discovered.module(moduleName);
            Path output = Directories.recreate(initialLayers.initialOutputOf(moduleName));
            initialLayers.recordOutput(moduleName, output);
            ModuleCompiler.CompilationResult result = compiler.compile(module, output,
                    discovered.dependenciesOf(moduleName).stream().map(initialLayers::outputOf).toList());
            requireSuccessful(result);
            initialLayers.recordFingerprint(moduleName, ModuleFingerprint.of(output));
            initialLayers.activate(moduleName, discovered.dependenciesOf(moduleName));
        }
        initialLayers.seal();
        active.set(new ActiveState(discovered, initialLayers));
    }

    public HttpResponse<byte[]> dispatch(HttpRequest request) {
        synchronized (lock) {
            return active.get().dispatch(request);
        }
    }

    /**
     * Applies every difference between the sources on disk and the running application, or changes nothing. Fails when
     * the sources cannot be read, in which case the caller can try again.
     */
    public void reload() throws IOException {
        ReloadProfile profile = new ReloadProfile();
        synchronized (lock) {
            Optional<ApplicationGraph> candidate = scanCandidate(profile);
            try {
                if (candidate.isPresent()) apply(candidate.get(), profile);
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

    /** Returns nothing when the sources were read but are not a valid application graph. */
    private Optional<ApplicationGraph> scanCandidate(ReloadProfile profile) throws IOException {
        long phase = System.nanoTime();
        try {
            return Optional.of(ApplicationGraph.scan(sourceRoot));
        } catch (SourceGraph.CycleException e) {
            profile.outcome("cycle-rejected");
            log.accept("ERROR " + e.getMessage() + REJECTED);
            return Optional.empty();
        } catch (SourceEncodingException e) {
            profile.outcome("encoding-rejected");
            log.accept("ERROR " + e.getMessage() + REJECTED);
            return Optional.empty();
        } finally {
            profile.scannedSince(phase);
        }
    }

    private void apply(ApplicationGraph candidate, ReloadProfile profile) throws Exception {
        ActiveState current = active.get();
        SourceChanges changes = current.graph().changesTo(candidate);
        if (changes.isEmpty()) {
            profile.outcome("no-change");
            log.accept("sources match the running application");
            return;
        }
        log.accept("change detected: " + changes.files().stream().map(sourceRoot::relativize).toList());

        Map<String, StagedModule> staged = new LinkedHashMap<>();
        if (redefiner.available() && candidate.sameStructureAs(current.graph())) {
            boolean compatible = true;
            for (String module : candidate.order()) {
                if (!compatible || !changes.changed().contains(module)) continue;
                if (!stage(module, current, candidate, staged, profile)) return;
                compatible = staged.get(module).fingerprint().equals(current.layers().fingerprintOf(module));
            }
            if (compatible) {
                applyTierOne(current, candidate, staged, profile);
                return;
            }
        }
        applyTierTwo(current, candidate, changes, staged, profile);
    }

    /**
     * Compiles a module against the staged outputs of its dependencies, or the active outputs of those not staged.
     * Returns false after reporting compilation errors.
     */
    private boolean stage(String module, ActiveState current, ApplicationGraph candidate,
                          Map<String, StagedModule> staged, ReloadProfile profile) throws IOException {
        List<Path> dependencies = candidate.dependenciesOf(module).stream()
                .map(name -> staged.containsKey(name) ? staged.get(name).output() : current.layers().outputOf(name))
                .toList();
        Path output = Directories.recreate(stagingRoot.resolve(module + "-" + System.nanoTime()));
        long phase = System.nanoTime();
        ModuleCompiler.CompilationResult compilation = compiler.compile(candidate.module(module), output, dependencies);
        profile.compiledSince(phase);
        if (!compilation.successful()) {
            profile.outcome("compile-error");
            compilation.errors().forEach(log);
            log.accept("reload aborted — previous code keeps running");
            return false;
        }
        phase = System.nanoTime();
        staged.put(module, new StagedModule(output, ModuleFingerprint.of(output)));
        profile.fingerprintedSince(phase);
        return true;
    }

    private void applyTierOne(ActiveState current, ApplicationGraph candidate, Map<String, StagedModule> staged,
                              ReloadProfile profile) throws Exception {
        long phase = System.nanoTime();
        Map<String, Path> promoted = new LinkedHashMap<>();
        List<String> redefined;
        boolean committed = false;
        try {
            for (var module : staged.entrySet())
                promoted.put(module.getKey(), promote(module.getValue().output(), module.getKey()));
            ModuleLayers updatedLayers = current.layers().withOutputs(promoted);
            ActiveState updated = new ActiveState(candidate, updatedLayers);
            redefined = redefiner.redefine(promoted.keySet(), current.layers(), updatedLayers);
            active.set(updated);
            committed = true;
        } finally {
            if (!committed) promoted.values().forEach(this::deleteFailedOutput);
        }
        profile.appliedSince(phase);
        profile.outcome("tier-1");
        log.accept("tier 1: hot-swapped " + redefined
                + " in-place (compatible change) — nothing dropped, all instances and state survive");
    }

    private void applyTierTwo(ActiveState current, ApplicationGraph candidate, SourceChanges changes,
                              Map<String, StagedModule> staged, ReloadProfile profile) throws Exception {
        Set<String> affected = new TreeSet<>(changes.changed());
        affected.addAll(candidate.dependentsOf(changes.changed()));
        List<String> rebuildOrder = candidate.order().stream().filter(affected::contains).toList();
        List<String> preserved = candidate.order().stream().filter(module -> !affected.contains(module)).toList();

        for (String module : rebuildOrder)
            if (!staged.containsKey(module) && !stage(module, current, candidate, staged, profile)) return;

        long phase = System.nanoTime();
        ModuleLayers candidateLayers = current.layers().retaining(Set.copyOf(preserved));
        List<Path> promoted = new ArrayList<>();
        boolean committed = false;
        try {
            for (String moduleName : rebuildOrder) {
                Path output = promote(staged.get(moduleName).output(), moduleName);
                promoted.add(output);
                candidateLayers.recordOutput(moduleName, output);
                candidateLayers.recordFingerprint(moduleName, staged.get(moduleName).fingerprint());
            }
            for (String moduleName : rebuildOrder)
                candidateLayers.activate(moduleName, candidate.dependenciesOf(moduleName));
            candidateLayers.seal();
            active.set(new ActiveState(candidate, candidateLayers));
            committed = true;
        } finally {
            if (!committed) {
                for (Path output : promoted) deleteFailedOutput(output);
            }
        }
        profile.appliedSince(phase);
        profile.outcome("tier-2");
        log.accept("tier 2: changes in " + changes.changed() + " — dropped=" + rebuildOrder
                + " (loaders, instances, state), preserved=" + preserved
                + (preserved.isEmpty() ? "" : " (their state survives untouched)")
                + (changes.removed().isEmpty() ? "" : ", removed=" + changes.removed()));
    }

    private Path promote(Path staged, String module) throws IOException {
        Path output = outputRoot.resolve(".versions").resolve(module + "-" + System.nanoTime());
        return Directories.move(staged, output);
    }

    private void deleteFailedOutput(Path output) {
        try {
            Directories.delete(output);
        } catch (IOException cleanupFailure) {
            log.accept("ERROR cleaning failed candidate output " + output + ": " + cleanupFailure);
        }
    }

    private void requireSuccessful(ModuleCompiler.CompilationResult result) {
        if (result.successful()) return;
        result.errors().forEach(log);
        throw new IllegalStateException("initial application compilation failed");
    }

    private record StagedModule(Path output, ModuleFingerprint fingerprint) {}
}
