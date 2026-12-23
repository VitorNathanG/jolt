package jolt.runtime;

import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.compile.CompiledClasses;
import jolt.compile.ModuleFingerprint;
import jolt.spi.ModuleBootstrap;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Builds and owns one candidate or sealed set of module layers. */
public final class ModuleLayers {
    private static final MethodType BOOTSTRAP_FACTORY = MethodType.methodType(ModuleBootstrap.class);

    private final Path outputRoot;
    private final RuntimeApplication application;
    private final Map<String, ModuleLoader> loaders = new HashMap<>();
    private final Map<String, ModuleFingerprint> fingerprints = new HashMap<>();
    private final Map<String, Path> outputs = new HashMap<>();
    private boolean sealed;

    public ModuleLayers(Path outputRoot) {
        this(outputRoot, new RuntimeApplication());
    }

    private ModuleLayers(Path outputRoot, RuntimeApplication application) {
        this.outputRoot = outputRoot;
        this.application = application;
    }

    public HttpResponse<byte[]> dispatch(HttpRequest request) throws Throwable { return application.dispatch(request); }
    public Path initialOutputOf(String module) { return outputRoot.resolve(module); }
    public Path outputOf(String module) { return outputs.get(module); }
    public ModuleLoader loaderOf(String module) { return loaders.get(module); }
    public ModuleFingerprint fingerprintOf(String module) { return fingerprints.get(module); }

    public void recordOutput(String module, Path output) {
        requireMutable();
        outputs.put(module, output);
    }

    public void recordFingerprint(String module, ModuleFingerprint fingerprint) {
        requireMutable();
        fingerprints.put(module, fingerprint);
    }

    public ModuleLayers retaining(Set<String> modules) {
        if (!sealed) throw new IllegalStateException("cannot copy module layers before they are sealed");
        ModuleLayers retained = new ModuleLayers(outputRoot, application.retaining(modules));
        modules.forEach(module -> {
            if (loaders.containsKey(module)) retained.loaders.put(module, loaders.get(module));
            if (fingerprints.containsKey(module)) retained.fingerprints.put(module, fingerprints.get(module));
            if (outputs.containsKey(module)) retained.outputs.put(module, outputs.get(module));
        });
        return retained;
    }

    public ModuleLayers withOutputs(Map<String, Path> replacements) {
        ModuleLayers updated = retaining(loaders.keySet());
        updated.outputs.putAll(replacements);
        updated.seal();
        return updated;
    }

    public void seal() {
        requireMutable();
        application.seal();
        sealed = true;
    }

    public boolean sealed() { return sealed; }

    /** Loads the classes of a module and collects its declarations. Its dependencies must be loaded before. */
    public void load(String module, Set<String> dependencies) throws Exception {
        requireMutable();
        Map<String, ModuleLoader> dependencyLoaders = new HashMap<>();
        dependencies.forEach(dependency -> dependencyLoaders.put(dependency, loaders.get(dependency)));
        Path output = outputOf(module);
        if (output == null) throw new IllegalStateException("no output recorded for module " + module);
        ModuleLoader loader = new ModuleLoader(module, output, dependencyLoaders,
                ModuleLayers.class.getClassLoader());
        for (Path classFile : CompiledClasses.under(output))
            loader.loadClass(CompiledClasses.binaryName(output, classFile));
        loaders.put(module, loader);

        application.declare(module, createBootstrap(module, loader));
    }

    /** For each module with direct parameters, the modules whose objects they receive. All modules must be loaded. */
    public Map<String, Set<String>> directDependencies(List<String> moduleOrder) {
        return application.directDependencies(moduleOrder);
    }

    /** Creates the objects and registers the routes of all modules loaded into these layers. */
    public void createObjects(List<String> moduleOrder) throws Throwable {
        requireMutable();
        application.createObjects(moduleOrder);
    }

    /** Makes the objects shared with the previous layers use the implementations of these. It cannot fail. */
    public void switchReferences() { application.switchReferences(); }

    private void requireMutable() {
        if (sealed) throw new IllegalStateException("module layers are already sealed");
    }

    private static ModuleBootstrap createBootstrap(String module, ModuleLoader loader) throws Exception {
        Class<?> generated = loader.loadClass(module + ".JoltModuleBootstrap");
        MethodHandle factory = MethodHandles.publicLookup()
                .findStatic(generated, "create", BOOTSTRAP_FACTORY);
        try {
            return (ModuleBootstrap) factory.invokeExact();
        } catch (Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("cannot create generated bootstrap for " + module, e);
        }
    }
}
