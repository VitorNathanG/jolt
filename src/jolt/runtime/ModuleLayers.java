package jolt.runtime;

import jolt.compile.CompiledClasses;
import jolt.compile.CompiledModule;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.spi.ApplicationObjects;
import jolt.spi.ModuleBootstrap;
import jolt.spi.Settings;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;

/** Builds and owns one candidate or sealed set of module layers. */
public final class ModuleLayers {
    private static final MethodType BOOTSTRAP_FACTORY = MethodType.methodType(ModuleBootstrap.class);

    private final Path outputRoot;
    private final RuntimeApplication application;
    private final Map<String, ModuleLoader> loaders = new HashMap<>();
    private final Map<String, CompiledModule> compiled = new HashMap<>();
    private boolean sealed;

    public ModuleLayers(Path outputRoot) {
        this(outputRoot, new RuntimeApplication());
    }

    private ModuleLayers(Path outputRoot, RuntimeApplication application) {
        this.outputRoot = outputRoot;
        this.application = application;
    }

    /** The objects of all modules, once they are created. */
    public ApplicationObjects objects() { return application; }
    /** The objects that exist by their names, without configuration records, each after those that it needs. */
    public SequencedMap<String, Object> objectsInCreationOrder() { return application.objectsInCreationOrder(); }
    /** The same without the objects that the other layers have too. */
    public SequencedMap<String, Object> objectsWithout(ModuleLayers other) { return application.objectsWithout(other.application); }
    /** The classloaders by their modules that the other layers do not have. */
    public Map<String, WeakReference<ClassLoader>> loadersWithout(ModuleLayers other) {
        Map<String, WeakReference<ClassLoader>> without = new HashMap<>();
        loaders.forEach((module, loader) -> {
            if (other.loaders.get(module) != loader) without.put(module, new WeakReference<>(loader));
        });
        return without;
    }
    public Path initialOutputOf(String module) { return outputRoot.resolve(module); }
    public CompiledModule compiledOf(String module) { return compiled.get(module); }
    public Path outputOf(String module) { return compiled.get(module).output(); }
    public ModuleLoader loaderOf(String module) { return loaders.get(module); }
    /** The resource files of a loaded module by their names. */
    public Map<String, Path> resourcesOf(String module) { return loaders.get(module).resources(); }

    public void record(String module, CompiledModule result) {
        requireMutable();
        compiled.put(module, result);
    }

    /** Layers with the given modules and their objects, and with the given resources, also those of other modules. */
    public ModuleLayers retaining(Set<String> modules, Set<String> resources) {
        if (!sealed) throw new IllegalStateException("cannot copy module layers before they are sealed");
        ModuleLayers retained = new ModuleLayers(outputRoot, application.retaining(modules, resources));
        modules.forEach(module -> {
            if (loaders.containsKey(module)) retained.loaders.put(module, loaders.get(module));
            if (compiled.containsKey(module)) retained.compiled.put(module, compiled.get(module));
        });
        return retained;
    }

    /** The same loaded modules and objects. Some modules have a new compilation with an equal fingerprint. */
    public ModuleLayers withCompiled(Map<String, CompiledModule> replacements) {
        if (!sealed) throw new IllegalStateException("cannot copy module layers before they are sealed");
        ModuleLayers updated = new ModuleLayers(outputRoot, application);
        updated.loaders.putAll(loaders);
        updated.compiled.putAll(compiled);
        updated.compiled.putAll(replacements);
        updated.seal();
        return updated;
    }

    public void seal() {
        requireMutable();
        application.seal();
        sealed = true;
    }

    public boolean sealed() { return sealed; }

    /**
     * Loads the classes of a module and collects its declarations. Its dependencies must be loaded before. The resource files have the
     * names for lookups, and nothing may change them.
     */
    public void load(String module, Set<String> dependencies, Map<String, Path> resources) throws Exception {
        requireMutable();
        CompiledModule source = compiledOf(module);
        if (source == null) throw new IllegalStateException("no output recorded for module " + module);
        Path output = source.output();
        ModuleLoader loader = new ModuleLoader(module, output, CompiledClasses.packagesIn(output), resources,
                dependencies.stream().map(loaders::get).toList(), ModuleLayers.class.getClassLoader());
        for (Path classFile : CompiledClasses.under(output))
            loader.loadClass(CompiledClasses.binaryName(output, classFile));
        loaders.put(module, loader);

        application.declare(source.model(), createBootstrap(source.model(), loader));
    }

    /** Creates the objects of all modules loaded into these layers. The graph has those of all modules. */
    public void createObjects(ObjectGraph graph, Settings settings) throws Throwable {
        requireMutable();
        application.createObjects(graph, settings);
    }

    /**
     * Makes the objects shared with the previous layers use the implementations of these, except in calls that the previous
     * layers still run.
     */
    public void replace(ModuleLayers previous) { application.replace(previous.application); }

    /**
     * Calls the action, in which references and lists of the objects lead to the implementations of these layers, also if
     * others replace them during the call. This does not apply to other threads that the action uses.
     */
    public <R, X extends Throwable> R call(ScopedValue.CallableOp<? extends R, X> action) throws X {
        return application.call(action);
    }

    private void requireMutable() {
        if (sealed) throw new IllegalStateException("module layers are already sealed");
    }

    private static ModuleBootstrap createBootstrap(ModuleModel module, ModuleLoader loader) throws Exception {
        Class<?> generated = loader.loadClass(module.bootstrap());
        MethodHandle factory = MethodHandles.publicLookup()
                .findStatic(generated, "create", BOOTSTRAP_FACTORY);
        try {
            return (ModuleBootstrap) factory.invokeExact();
        } catch (Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("cannot create generated bootstrap for " + module.module(), e);
        }
    }
}
