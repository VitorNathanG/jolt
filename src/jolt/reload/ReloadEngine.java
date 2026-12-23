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
import java.util.Collection;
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
                    dependencyOutputs(discovered, moduleName, initialLayers.outputView(discovered.names())));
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

        boolean tierOneCandidate = changes.changed().size() == 1
                && candidate.sameStructureAs(current.graph());
        if (tierOneCandidate) {
            String changedModule = changes.changed().iterator().next();
            TierOneResult result = tryTierOne(current, candidate, changedModule, profile);
            if (result.status() != TierOneStatus.NEEDS_TIER_TWO) return;
            applyTierTwo(current, candidate, changes,
                    Map.of(changedModule, result.stagedOutput()),
                    Map.of(changedModule, result.fingerprint()), profile);
        } else {
            applyTierTwo(current, candidate, changes, Map.of(), Map.of(), profile);
        }
    }

    private TierOneResult tryTierOne(ActiveState current, ApplicationGraph candidate, String moduleName,
                                     ReloadProfile profile) throws Exception {
        Path staged = newStagingDirectory(moduleName);
        ModuleCompiler.CompilationResult compilation = timedCompile(
                candidate.module(moduleName), staged,
                dependencyOutputs(candidate, moduleName, current.layers().outputView(candidate.names())), profile);
        if (!compilation.successful()) {
            rejectCompilation(compilation, profile);
            return TierOneResult.rejected();
        }

        long phase = System.nanoTime();
        ModuleFingerprint fingerprint = ModuleFingerprint.of(staged);
        profile.fingerprintedSince(phase);
        boolean compatible = fingerprint.equals(current.layers().fingerprintOf(moduleName));
        if (!compatible || !redefiner.available()) {
            if (compatible)
                log.accept("compatible change but agent unavailable — falling back to tier 2");
            return TierOneResult.needsTierTwo(staged, fingerprint);
        }

        phase = System.nanoTime();
        Path output = promote(staged, moduleName);
        ModuleLayers updatedLayers = current.layers().withOutput(moduleName, output);
        ActiveState updated = new ActiveState(candidate, updatedLayers);
        List<String> redefined;
        boolean committed = false;
        try {
            redefined = redefiner.redefine(current.layers().loaderOf(moduleName),
                    current.layers().outputOf(moduleName), output);
            active.set(updated);
            committed = true;
        } finally {
            if (!committed) deleteFailedOutput(output);
        }
        profile.appliedSince(phase);
        profile.outcome("tier-1");
        log.accept("tier 1: hot-swapped " + redefined
                + " in-place (compatible change) — nothing dropped, all instances and state survive");
        return TierOneResult.applied();
    }

    private boolean applyTierTwo(ActiveState current, ApplicationGraph candidate, SourceChanges changes,
                                  Map<String, Path> precompiled,
                                  Map<String, ModuleFingerprint> precomputedFingerprints,
                                  ReloadProfile profile) throws Exception {
        Set<String> affected = new TreeSet<>(changes.changed());
        affected.addAll(candidate.dependentsOf(changes.changed()));
        List<String> rebuildOrder = candidate.order().stream().filter(affected::contains).toList();
        List<String> preserved = candidate.order().stream().filter(module -> !affected.contains(module)).toList();

        Map<String, Path> dependencyView = current.layers().outputView(candidate.names());
        Map<String, Path> stagedOutputs = new LinkedHashMap<>();
        Map<String, ModuleFingerprint> stagedFingerprints = new LinkedHashMap<>();
        for (String moduleName : rebuildOrder) {
            Path staged = precompiled.get(moduleName);
            if (staged == null) {
                staged = newStagingDirectory(moduleName);
                ModuleCompiler.CompilationResult compilation = timedCompile(candidate.module(moduleName), staged,
                        dependencyOutputs(candidate, moduleName, dependencyView), profile);
                if (!compilation.successful()) {
                    rejectCompilation(compilation, profile);
                    return false;
                }
            }
            stagedOutputs.put(moduleName, staged);
            dependencyView.put(moduleName, staged);

            ModuleFingerprint fingerprint = precomputedFingerprints.get(moduleName);
            if (fingerprint == null) {
                long phase = System.nanoTime();
                fingerprint = ModuleFingerprint.of(staged);
                profile.fingerprintedSince(phase);
            }
            stagedFingerprints.put(moduleName, fingerprint);
        }

        long phase = System.nanoTime();
        ModuleLayers candidateLayers = current.layers().retaining(Set.copyOf(preserved));
        List<Path> promoted = new ArrayList<>();
        boolean committed = false;
        try {
            for (String moduleName : rebuildOrder) {
                Path output = promote(stagedOutputs.get(moduleName), moduleName);
                promoted.add(output);
                candidateLayers.recordOutput(moduleName, output);
                candidateLayers.recordFingerprint(moduleName, stagedFingerprints.get(moduleName));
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
        return true;
    }

    private ModuleCompiler.CompilationResult timedCompile(SourceModule module, Path output,
                                                            Collection<Path> dependencies,
                                                            ReloadProfile profile) {
        long phase = System.nanoTime();
        ModuleCompiler.CompilationResult result = compiler.compile(module, output, dependencies);
        profile.compiledSince(phase);
        return result;
    }

    private Path newStagingDirectory(String module) throws IOException {
        return Directories.recreate(stagingRoot.resolve(module + "-" + System.nanoTime()));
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

    private static Collection<Path> dependencyOutputs(ApplicationGraph graph, String module,
                                                       Map<String, Path> outputs) {
        return graph.dependenciesOf(module).stream().map(outputs::get).toList();
    }

    private void rejectCompilation(ModuleCompiler.CompilationResult result, ReloadProfile profile) {
        profile.outcome("compile-error");
        result.errors().forEach(log);
        log.accept("reload aborted — previous code keeps running");
    }

    private void requireSuccessful(ModuleCompiler.CompilationResult result) {
        if (result.successful()) return;
        result.errors().forEach(log);
        throw new IllegalStateException("initial application compilation failed");
    }

    private enum TierOneStatus { APPLIED, NEEDS_TIER_TWO, REJECTED }

    private record TierOneResult(TierOneStatus status, Path stagedOutput, ModuleFingerprint fingerprint) {
        static TierOneResult applied() { return new TierOneResult(TierOneStatus.APPLIED, null, null); }
        static TierOneResult rejected() { return new TierOneResult(TierOneStatus.REJECTED, null, null); }
        static TierOneResult needsTierTwo(Path output, ModuleFingerprint fingerprint) {
            return new TierOneResult(TierOneStatus.NEEDS_TIER_TWO, output, fingerprint);
        }
    }

}
