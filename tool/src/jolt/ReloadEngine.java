package jolt;

import jolt.api.HttpRequest;
import jolt.api.HttpResponse;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/** Coordinates initial activation and atomic DAG-scoped reload transactions. */
final class ReloadEngine {
    private final Path sourceRoot;
    private final Path stagingRoot;
    private final Object lock = new Object();
    private final ModuleCompiler compiler;
    private final ApiHasher apiHasher;
    private final ClassRedefiner redefiner;
    private final ModuleLayers layers;
    private final Consumer<String> log;
    private ApplicationGraph graph = ApplicationGraph.empty();

    ReloadEngine(Path sourceRoot, Path outputRoot, Path stagingRoot, Path frameworkJar,
                 Consumer<String> log) {
        this.sourceRoot = sourceRoot;
        this.stagingRoot = stagingRoot;
        this.compiler = new ModuleCompiler(frameworkJar);
        this.apiHasher = new ApiHasher();
        this.redefiner = new ClassRedefiner();
        this.layers = new ModuleLayers(outputRoot);
        this.log = log;
    }

    boolean hotSwapAvailable() { return redefiner.available(); }
    String graphDescription() { return graph.description(); }
    List<String> moduleOrder() { return graph.order(); }

    void initialize() throws Exception {
        ApplicationGraph discovered = ApplicationGraph.scan(sourceRoot);
        for (String moduleName : discovered.order()) {
            SourceModule module = discovered.module(moduleName);
            Path output = Directories.recreate(layers.outputOf(moduleName));
            ModuleCompiler.CompilationResult result = compiler.compile(module, output,
                    dependencyOutputs(discovered, moduleName, layers.outputView(discovered.names())));
            requireSuccessful(result);
            layers.recordApiHashes(moduleName, apiHasher.hashesUnder(output));
            layers.activate(moduleName, discovered.dependenciesOf(moduleName));
        }
        graph = discovered;
    }

    HttpResponse<byte[]> dispatch(HttpRequest request) {
        synchronized (lock) {
            return layers.dispatch(request);
        }
    }

    void reload(Set<Path> changedPaths) {
        ReloadProfile profile = new ReloadProfile();
        synchronized (lock) {
            try {
                ApplicationGraph candidate = scanCandidate(profile);
                if (candidate == null) return;
                Set<String> changedModules = candidate.changedModules(changedPaths);
                if (changedModules.isEmpty()) {
                    profile.outcome("no-module-change");
                    return;
                }

                boolean tierOneCandidate = changedModules.size() == 1 && candidate.sameStructureAs(graph);
                if (tierOneCandidate) {
                    String changedModule = changedModules.iterator().next();
                    TierOneResult result = tryTierOne(candidate, changedModule, profile);
                    if (result.status() == TierOneStatus.APPLIED) graph = candidate;
                    if (result.status() != TierOneStatus.STRUCTURAL) return;
                    if (applyTierTwo(candidate, changedModules,
                            Map.of(changedModule, result.stagedOutput()),
                            Map.of(changedModule, result.apiHashes()), profile)) graph = candidate;
                } else if (applyTierTwo(candidate, changedModules, Map.of(), Map.of(), profile)) {
                    graph = candidate;
                }
            } catch (Exception e) {
                profile.outcome("reload-error");
                log.accept("ERROR during reload: " + e);
            } finally {
                log.accept(profile.summary());
            }
        }
    }

    private ApplicationGraph scanCandidate(ReloadProfile profile) {
        long phase = System.nanoTime();
        try {
            return ApplicationGraph.scan(sourceRoot);
        } catch (SourceGraph.CycleException e) {
            profile.outcome("cycle-rejected");
            log.accept("ERROR " + e.getMessage() + " — reload rejected, previous code keeps running");
            return null;
        } catch (IOException e) {
            profile.outcome("scan-error");
            log.accept("ERROR scanning sources: " + e);
            return null;
        } finally {
            profile.scannedSince(phase);
        }
    }

    private TierOneResult tryTierOne(ApplicationGraph candidate, String moduleName,
                                     ReloadProfile profile) throws Exception {
        Path staged = newStagingDirectory(moduleName);
        ModuleCompiler.CompilationResult compilation = timedCompile(
                candidate.module(moduleName), staged,
                dependencyOutputs(candidate, moduleName, layers.outputView(candidate.names())), profile);
        if (!compilation.successful()) {
            rejectCompilation(compilation, profile);
            return TierOneResult.rejected();
        }

        long phase = System.nanoTime();
        Map<String, String> freshHashes = apiHasher.hashesUnder(staged);
        profile.hashedSince(phase);
        if (!freshHashes.equals(layers.apiHashesOf(moduleName)) || !redefiner.available()) {
            if (!redefiner.available())
                log.accept("body-only change but agent unavailable — falling back to tier 2");
            return TierOneResult.structural(staged, freshHashes);
        }

        phase = System.nanoTime();
        List<String> redefined = redefiner.redefine(layers.loaderOf(moduleName),
                layers.outputOf(moduleName), staged);
        Directories.replace(layers.outputOf(moduleName), staged);
        profile.appliedSince(phase);
        profile.outcome("tier-1");
        log.accept("tier 1: hot-swapped " + redefined
                + " in-place (API unchanged) — nothing dropped, all instances and state survive");
        return TierOneResult.applied();
    }

    private boolean applyTierTwo(ApplicationGraph candidate, Set<String> changedModules,
                                 Map<String, Path> precompiled,
                                 Map<String, Map<String, String>> precomputedHashes,
                                 ReloadProfile profile) throws Exception {
        Set<String> affected = new TreeSet<>(changedModules);
        affected.addAll(candidate.dependentsOf(changedModules));
        List<String> rebuildOrder = candidate.order().stream().filter(affected::contains).toList();
        List<String> preserved = candidate.order().stream().filter(module -> !affected.contains(module)).toList();

        Map<String, Path> dependencyView = layers.outputView(candidate.names());
        Map<String, Path> stagedOutputs = new LinkedHashMap<>();
        Map<String, Map<String, String>> stagedHashes = new LinkedHashMap<>();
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

            Map<String, String> hashes = precomputedHashes.get(moduleName);
            if (hashes == null) {
                long phase = System.nanoTime();
                hashes = apiHasher.hashesUnder(staged);
                profile.hashedSince(phase);
            }
            stagedHashes.put(moduleName, hashes);
        }

        long phase = System.nanoTime();
        for (String moduleName : rebuildOrder.reversed()) layers.deactivate(moduleName);
        for (String moduleName : rebuildOrder) {
            Directories.replace(layers.outputOf(moduleName), stagedOutputs.get(moduleName));
            layers.recordApiHashes(moduleName, stagedHashes.get(moduleName));
            layers.activate(moduleName, candidate.dependenciesOf(moduleName));
        }
        profile.appliedSince(phase);
        profile.outcome("tier-2");
        log.accept("tier 2: API change in " + changedModules + " — dropped=" + rebuildOrder
                + " (loaders, instances, state), preserved=" + preserved
                + (preserved.isEmpty() ? "" : " (their state survives untouched)"));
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

    private enum TierOneStatus { APPLIED, STRUCTURAL, REJECTED }

    private record TierOneResult(TierOneStatus status, Path stagedOutput, Map<String, String> apiHashes) {
        static TierOneResult applied() { return new TierOneResult(TierOneStatus.APPLIED, null, Map.of()); }
        static TierOneResult rejected() { return new TierOneResult(TierOneStatus.REJECTED, null, Map.of()); }
        static TierOneResult structural(Path output, Map<String, String> hashes) {
            return new TierOneResult(TierOneStatus.STRUCTURAL, output, hashes);
        }
    }

}
