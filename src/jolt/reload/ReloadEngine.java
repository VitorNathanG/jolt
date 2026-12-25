package jolt.reload;

import jolt.compile.CompileErrors;
import jolt.compile.CompiledModule;
import jolt.compile.Directories;
import jolt.compile.ModuleCompiler;
import jolt.compile.ModuleFingerprint;
import jolt.config.ConfigurationException;
import jolt.config.SettingSources;
import jolt.config.SettingsReader;
import jolt.config.UnreadableFileException;
import jolt.library.Libraries;
import jolt.lifecycle.Failures;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.model.WiringException;
import jolt.runtime.ClassRedefiner;
import jolt.runtime.ModuleLayers;
import jolt.source.ApplicationGraph;
import jolt.source.ApplicationSources;
import jolt.source.ChangedFileException;
import jolt.source.SourceChanges;
import jolt.source.SourceEncodingException;
import jolt.source.SourceGraph;
import jolt.source.SourceModule;
import jolt.spi.ApplicationObjects;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
    private final Libraries libraries;
    private final Object lock = new Object();
    private final ModuleCompiler compiler;
    private final ClassRedefiner redefiner;
    private final Function<ApplicationObjects, V> component;
    private final Consumer<SettingSources> published;
    private final Consumer<String> log;
    private final UnreadKeys unreadKeys;
    /** The text of the file with the libraries at the previous reload. */
    private String librariesText;
    /** Also contains edits that were not applied. */
    private ApplicationSources lastRead = ApplicationSources.none();
    private final ApplicationVersions<V> versions;

    /**
     * The component builds a view for each version of the objects. It must not call methods of the
     * application: their references still lead to the previous version, and a replacement in place keeps the view. The
     * limit is that for closing objects. The other consumer gets the settings that a reload publishes.
     */
    public ReloadEngine(Path sourceRoot, Path outputRoot, Path stagingRoot, Path frameworkJar, Libraries libraries,
                        SettingSources settings, Duration closingLimit,
                        Function<ApplicationObjects, V> component, Consumer<SettingSources> published, Consumer<String> log) {
        this.sourceRoot = sourceRoot;
        this.outputRoot = outputRoot;
        this.stagingRoot = stagingRoot;
        this.compiler = ModuleCompiler.forDevelopment(frameworkJar, libraries.jars());
        this.libraries = libraries;
        this.librariesText = libraries.text();
        this.redefiner = new ClassRedefiner();
        this.component = component;
        this.published = published;
        this.log = log;
        this.unreadKeys = new UnreadKeys(log);
        ModuleLayers emptyLayers = new ModuleLayers(outputRoot);
        emptyLayers.seal();
        this.versions = new ApplicationVersions<>(new ActiveState<>(ApplicationGraph.empty(), emptyLayers, settings,
                Optional.empty(), new ApplicationVersions.Version()), closingLimit, log);
    }

    public boolean hotSwapAvailable() { return redefiner.available(); }
    public String graphDescription() { return versions.current().graphDescription(); }
    public List<String> moduleOrder() { return versions.current().moduleOrder(); }

    /** Publishes the first version. After a failure, {@link #end} closes the objects that were created. */
    public void initialize() throws Throwable {
        lastRead = lastRead.readAgain(sourceRoot);
        lastRead.requireOnlyModules();
        requireNone(lastRead.sourceErrors(libraries.packages()).values().stream().flatMap(List::stream).toList());
        ApplicationGraph discovered = lastRead.graph();
        ModuleLayers initialLayers = new ModuleLayers(outputRoot);
        ResourceCopies resources = newResourceCopies();
        resources.create(discovered.order(), discovered, ApplicationGraph.empty(), initialLayers);
        for (String moduleName : discovered.order()) {
            SourceModule module = discovered.module(moduleName);
            Path output = Directories.recreate(initialLayers.initialOutputOf(moduleName));
            ModuleCompiler.CompilationResult result = compiler.compile(module, output,
                    discovered.dependenciesOf(moduleName).stream().map(initialLayers::outputOf).toList());
            requireNone(result.errors());
            initialLayers.record(moduleName, new CompiledModule(output, ModuleFingerprint.of(output), modelIn(result)));
        }
        List<ModuleModel> models =
                discovered.order().stream().map(module -> initialLayers.compiledOf(module).model()).toList();
        ObjectGraph objects = resolveInitial(models);
        for (String moduleName : discovered.order())
            initialLayers.load(moduleName, discovered.dependenciesOf(moduleName), resources.of(moduleName));
        SettingSources settings = versions.current().settings();
        unreadKeys.check(settings, models, Set.of());
        try {
            initialLayers.createObjects(objects, new SettingsReader(settings, _ -> {}));
            V view = component.apply(initialLayers.objects());
            initialLayers.seal();
            versions.replace(new ActiveState<>(discovered, initialLayers, settings, Optional.of(view),
                    new ApplicationVersions.Version()));
        } catch (Throwable failure) {
            versions.keepUnpublished(initialLayers.objectsInCreationOrder());
            throw failure;
        }
    }

    /**
     * Calls with the view of the running application. Calls run concurrently, also with a reload, and each one stays in the
     * version in which it started, except that a replacement in place also changes the methods that it calls. The objects of
     * the version stay open during the call. Fails after the {@link #end} of the application.
     */
    public <R> R use(ViewCall<V, R> action) throws Throwable {
        ActiveState<V> state = versions.enter();
        try {
            V view = state.view().orElseThrow(() -> new IllegalStateException("the application has not started"));
            return state.layers().call(() -> action.call(view));
        } finally {
            versions.leave(state.version());
        }
    }

    /**
     * Applies the differences between the sources and the configuration file on disk and the running application, except
     * edits to modules that do not compile, cannot be parsed, or whose packages are missing, reserved, in a library or
     * without a common start, or changes nothing. Fails when a file cannot be read, or changed since it was read, in which case
     * the caller can try again. Does nothing after the {@link #end} of the application.
     */
    public void reload() throws IOException {
        if (versions.ended()) return;
        ReloadProfile profile = new ReloadProfile();
        synchronized (lock) {
            reportChangedLibraries();
            Optional<SettingSources> settings = readSettings(profile);
            Optional<ApplicationSources> sources = settings.isPresent() ? readSources(profile) : Optional.empty();
            try {
                if (sources.isPresent()) apply(sources.get(), settings.get(), profile);
                if (settings.isPresent() && versions.current().settings() == settings.get()) published.accept(settings.get());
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
            } catch (RejectedSettingsException e) {
                rejectSettings(e.lines, profile);
            } catch (ChangedFileException e) {
                // The next attempt reads every file again.
                lastRead = ApplicationSources.none();
                profile.outcome("reload-error");
                throw e;
            } catch (Throwable e) {
                if (e instanceof VirtualMachineError fatal && Failures.isFatal(fatal)) throw fatal;
                reject(e, profile);
            } finally {
                log.accept(profile.summary());
            }
        }
    }

    /**
     * Ends the application: closes its objects, and those of earlier versions that are still open, within a limit. A running
     * reload is not waited for and publishes nothing any more.
     */
    public void end() { versions.end(); }

    /** The settings of a candidate are not valid. */
    private static final class RejectedSettingsException extends Exception {
        private static final long serialVersionUID = 1;
        private final transient List<String> lines;

        private RejectedSettingsException(List<String> lines) { this.lines = lines; }
    }

    /** The caller logs the description of this exception. */
    private static final class UnreadableSettingsException extends IOException {
        private static final long serialVersionUID = 1;

        private UnreadableSettingsException(UnreadableFileException cause) { super(cause.lines().getFirst()); }

        @Override public String toString() { return getMessage(); }
    }

    private void rejectSettings(List<String> errors, ReloadProfile profile) {
        profile.outcome("configuration-rejected");
        errors.forEach(log);
        log.accept(ABORTED);
    }

    private void rejectGraph(RuntimeException reason, String outcome, ReloadProfile profile) {
        profile.outcome(outcome);
        log.accept("ERROR " + reason.getMessage() + REJECTED);
    }

    private void reject(Throwable failure, ReloadProfile profile) {
        profile.outcome("reload-error");
        log.accept("ERROR during reload: " + Failures.describe(failure) + REJECTED);
    }

    /** The running libraries stay in use. A file that cannot be read counts as unchanged. */
    private void reportChangedLibraries() {
        String text = libraries.presentText().orElse(librariesText);
        if (!text.equals(librariesText) && !text.equals(libraries.text()))
            log.accept(libraries.file().getFileName() + " changed; restart to apply it");
        librariesText = text;
    }

    /** Returns nothing when the configuration file cannot be used. */
    private Optional<SettingSources> readSettings(ReloadProfile profile) throws IOException {
        long phase = System.nanoTime();
        try {
            return Optional.of(versions.current().settings().readAgain());
        } catch (UnreadableFileException e) {
            throw new UnreadableSettingsException(e);
        } catch (ConfigurationException e) {
            rejectSettings(e.lines(), profile);
            return Optional.empty();
        } finally {
            profile.scannedSince(phase);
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

    private void apply(ApplicationSources sources, SettingSources settings, ReloadProfile profile) throws Throwable {
        sources.requireOnlyModules();
        ActiveState<V> current = versions.current();
        boolean settingsChanged = settings.fileDiffersFrom(current.settings());
        Map<String, List<String>> sourceErrors = timedScan(() -> sources.sourceErrors(libraries.packages()), profile);
        Set<String> pending = new TreeSet<>(sourceErrors.keySet());
        if (!pending.isEmpty()) {
            logChanges(sources.filesChangedFrom(current.graph()), settings, settingsChanged);
            sourceErrors.values().forEach(errors -> errors.forEach(log));
        }
        ApplicationGraph candidate = timedScan(sources.withoutEditsTo(pending, current.graph())::graph, profile);
        SourceChanges changes = current.graph().changesTo(candidate);
        if (pending.isEmpty()) {
            if (changes.isEmpty() && !settingsChanged) {
                profile.outcome("no-change");
                log.accept("sources match the running application");
                return;
            }
            logChanges(changes.files(), settings, settingsChanged);
        }

        Map<String, CompiledModule> staged = new HashMap<>();
        while (!changes.isEmpty()) {
            Optional<String> uncompilable =
                    tryApply(new Candidate<>(current, candidate, changes, settings, pending), staged, profile);
            if (uncompilable.isEmpty()) {
                logPending(pending);
                return;
            }
            String module = uncompilable.get();
            if (!candidate.edits(module, current.graph())) {
                if (pending.contains(module))
                    log.accept("the running version of [" + module + "] does not compile with the other edits");
                abortCompilation(profile);
                return;
            }
            pending.add(module);
            ApplicationGraph remaining = candidate.withoutEditsTo(module, current.graph());
            discardRewired(staged, candidate, remaining);
            candidate = remaining;
            changes = current.graph().changesTo(candidate);
        }
        applySettings(new Candidate<>(current, candidate, changes, settings, pending), profile);
    }

    /** Applies the settings to the running sources, because no edit of a source can be applied. */
    private void applySettings(Candidate<V> candidate, ReloadProfile profile) throws Throwable {
        ActiveState<V> current = candidate.current();
        List<ModuleModel> models = candidate.models(Map.of());
        if (!candidate.changedSettings(models).isEmpty()) {
            applyTierTwo(candidate, List.of(), Map.of(), profile);
            logPending(candidate.held());
            return;
        }
        unreadKeys.check(candidate.settings(), models, candidate.held());
        versions.update(new ActiveState<>(current.graph(), current.layers(), candidate.settings(), current.view(),
                current.version()));
        if (candidate.held().isEmpty()) {
            profile.outcome("no-change");
            log.accept("no record of the running application has a changed value");
        } else {
            abortCompilation(profile);
        }
    }

    private void abortCompilation(ReloadProfile profile) {
        profile.outcome("compile-error");
        log.accept(ABORTED);
    }

    private void logPending(Set<String> pending) {
        if (!pending.isEmpty())
            log.accept("pending: " + pending + " did not compile — other edits were applied without "
                    + (pending.size() == 1 ? "it" : "them"));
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

    private void logChanges(Set<Path> files, SettingSources settings, boolean settingsChanged) {
        log.accept("change detected: " + Stream.concat(files.stream().sorted().map(sourceRoot::relativize),
                settingsChanged ? Stream.of(settings.file().toAbsolutePath()) : Stream.empty()).toList());
    }

    /** Applies the changes, or changes nothing and returns the first module that does not compile. */
    private Optional<String> tryApply(Candidate<V> attempt, Map<String, CompiledModule> staged, ReloadProfile profile)
            throws Throwable {
        ActiveState<V> current = attempt.current();
        ApplicationGraph candidate = attempt.graph();
        SourceChanges changes = attempt.changes();
        List<String> changed = candidate.order().stream().filter(changes.changed()::contains).toList();
        boolean compatible = redefiner.available() && candidate.sameStructureAs(current.graph());
        for (String module : changed) {
            if (!compatible) break;
            if (!stage(module, current, candidate, staged, profile)) return Optional.of(module);
            compatible = staged.get(module).fingerprint().equals(current.layers().compiledOf(module).fingerprint());
        }
        if (compatible && changes.resourceFiles().isEmpty() && attempt.changedSettings(attempt.models(staged)).isEmpty()
                && attempt.changedResources(staged).isEmpty()) {
            unreadKeys.check(attempt.settings(), attempt.models(staged), attempt.held());
            applyTierOne(attempt, changed, staged, profile);
            return Optional.empty();
        }

        Set<String> affected = new TreeSet<>(changes.changed());
        affected.addAll(candidate.dependentsOf(changes.changed()));
        List<String> rebuildOrder = candidate.order().stream().filter(affected::contains).toList();
        for (String module : rebuildOrder)
            if (!stage(module, current, candidate, staged, profile)) return Optional.of(module);
        staged.keySet().retainAll(rebuildOrder);
        applyTierTwo(attempt, rebuildOrder, staged, profile);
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
        boolean compatible = staged.entrySet().stream().allMatch(entry -> hasEqualFingerprint(entry.getKey(), entry.getValue(), current));
        ModuleCompiler.CompilationResult compilation = compiler.compile(candidate.module(module), output, dependencies,
                compatible && hasSameDependencies(module, current, candidate)
                        ? Optional.ofNullable(current.layers().compiledOf(module)) : Optional.empty());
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

    private static <V> boolean hasEqualFingerprint(String module, CompiledModule staged, ActiveState<V> current) {
        CompiledModule running = current.layers().compiledOf(module);
        return running != null && running.fingerprint().equals(staged.fingerprint());
    }

    private static <V> boolean hasSameDependencies(String module, ActiveState<V> current, ApplicationGraph candidate) {
        return current.graph().names().contains(module)
                && current.graph().dependenciesOf(module).equals(candidate.dependenciesOf(module));
    }

    private void applyTierOne(Candidate<V> attempt, List<String> changed, Map<String, CompiledModule> staged,
                              ReloadProfile profile) throws Exception {
        ActiveState<V> current = attempt.current();
        long phase = System.nanoTime();
        Map<String, CompiledModule> promoted = new LinkedHashMap<>();
        List<String> redefined;
        boolean committed = false;
        try {
            for (String module : changed) promoted.put(module, promote(staged.get(module), module));
            ModuleLayers updatedLayers = current.layers().withCompiled(promoted);
            ActiveState<V> updated = new ActiveState<>(attempt.graph(), updatedLayers, attempt.settings(), current.view(),
                    current.version());
            redefined = redefiner.redefine(promoted.keySet(), current.layers(), updatedLayers);
            versions.update(updated);
            committed = true;
        } finally {
            if (!committed) promoted.values().forEach(module -> deleteFailedOutput(module.output()));
        }
        profile.appliedSince(phase);
        profile.outcome("tier-1");
        log.accept("tier 1: hot-swapped " + redefined
                + " in-place (compatible change) — nothing dropped, all instances and state survive");
    }

    /** The staged modules are those of the rebuild order. */
    private void applyTierTwo(Candidate<V> attempt, List<String> rebuildOrder, Map<String, CompiledModule> staged,
                              ReloadProfile profile) throws Throwable {
        long phase = System.nanoTime();
        ActiveState<V> current = attempt.current();
        ApplicationGraph candidate = attempt.graph();
        Map<String, CompiledModule> promoted = new HashMap<>();
        List<ModuleModel> models = attempt.models(staged);
        ObjectGraph objects = new ObjectGraph(models);
        unreadKeys.check(attempt.settings(), models, attempt.held());
        ChangedSettings changedSettings = attempt.changedSettings(models);
        Set<String> selected = new HashSet<>(rebuildOrder);
        selected.addAll(changedSettings.modules());
        selected.addAll(candidate.dependentsOf(changedSettings.modules()));
        selected.addAll(attempt.changes().resourceFiles());
        selected.addAll(candidate.dependentsOf(attempt.changes().resourceFiles()));
        ResourceChanges changedResources = attempt.changedResources(staged);
        Set<String> forResources = new TreeSet<>(objects.directConsumersOf(changedResources.opened()));
        forResources.addAll(candidate.dependentsOf(forResources));
        forResources.removeAll(selected);
        selected.addAll(forResources);
        Set<String> recreated = new TreeSet<>(selected);
        addDirectConsumers(recreated, objects.directDependencies(), candidate);
        // The modules that receive these resources depend on a module of the type arguments, so they are recreated already.
        ResourceChanges resources = changedResources.recreating(recreated, models);
        ResourceCopies resourceFiles = newResourceCopies();
        boolean committed = false;
        try {
            resourceFiles.create(recreated, candidate, current.graph(), current.layers());
            for (String module : rebuildOrder) promoted.put(module, promote(staged.get(module), module));
            ModuleLayers candidateLayers = load(recreated, resources.reused(), current, candidate, promoted, resourceFiles);
            publish(candidateLayers, objects, attempt, models);
            committed = true;
        } finally {
            if (!committed) {
                for (CompiledModule module : promoted.values()) deleteFailedOutput(module.output());
                resourceFiles.created().forEach(this::deleteFailedOutput);
            }
        }
        profile.appliedSince(phase);
        profile.outcome("tier-2");
        List<String> dropped = candidate.order().stream().filter(recreated::contains).toList();
        List<String> preserved = candidate.order().stream().filter(module -> !recreated.contains(module)).toList();
        log.accept("tier 2: changes in " + attempt.changes().changed() + " — dropped=" + dropped
                + " (loaders, instances, state), preserved=" + preserved
                + (preserved.isEmpty() ? "" : " (their state survives untouched)")
                + (attempt.changes().removed().isEmpty() ? "" : ", removed=" + attempt.changes().removed()));
        if (!changedSettings.isEmpty()) log.accept("recreated for changed settings: " + changedSettings);
        if (!attempt.changes().resourceFiles().isEmpty()) log.accept("recreated for changed resource files: " + attempt.changes().resourceFiles());
        if (!forResources.isEmpty()) log.accept("recreated for replaced provided resources: " + forResources);
        Set<String> added = new TreeSet<>(recreated);
        added.removeAll(selected);
        if (!added.isEmpty()) log.accept("recreated for direct parameters: " + added);
        if (!resources.isEmpty() || !resources.reused().isEmpty()) log.accept(resources.toString());
    }

    /** Creates the objects of loaded layers and publishes them, or closes them again. */
    private void publish(ModuleLayers layers, ObjectGraph objects, Candidate<V> attempt, List<ModuleModel> models)
            throws Throwable {
        try {
            createObjects(layers, objects, attempt, models);
            V view = component.apply(layers.objects());
            layers.seal();
            versions.replace(new ActiveState<>(attempt.graph(), layers, attempt.settings(), Optional.of(view),
                    new ApplicationVersions.Version()));
        } catch (Throwable failure) {
            if (!Failures.isFatal(failure)) versions.closeRejected(layers.objectsWithout(attempt.current().layers()));
            throw failure;
        }
    }

    private static void createObjects(ModuleLayers layers, ObjectGraph objects, Candidate<?> attempt,
                                      List<ModuleModel> models) throws Throwable {
        try {
            layers.createObjects(objects, new SettingsReader(attempt.settings(), _ -> {}));
        } catch (ConfigurationException e) {
            throw new RejectedSettingsException(e.errors().stream()
                    .map(error -> error.line() + attempt.heldOwnerOf(error.record(), models)).toList());
        }
    }

    /** Loads the recreated modules above the preserved ones. Those that were not compiled use their running outputs. */
    private static ModuleLayers load(Set<String> recreated, Set<String> reusedResources, ActiveState<?> current,
                                     ApplicationGraph candidate, Map<String, CompiledModule> compiled,
                                     ResourceCopies resourceFiles) throws Exception {
        Set<String> preserved = new HashSet<>(candidate.names());
        preserved.removeAll(recreated);
        ModuleLayers layers = current.layers().retaining(preserved, reusedResources);
        for (String module : candidate.order()) {
            if (!recreated.contains(module)) continue;
            layers.record(module, compiled.containsKey(module) ? compiled.get(module)
                    : current.layers().compiledOf(module));
            layers.load(module, candidate.dependenciesOf(module), resourceFiles.of(module));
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

    private ResourceCopies newResourceCopies() { return new ResourceCopies(outputRoot.resolve(".resources")); }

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
