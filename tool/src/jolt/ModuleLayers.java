package jolt;

import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.spi.ModuleBootstrap;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Builds and owns one candidate or sealed set of module layers. */
final class ModuleLayers {
    private static final MethodType BOOTSTRAP_FACTORY = MethodType.methodType(ModuleBootstrap.class);

    private final Path outputRoot;
    private final RuntimeApplication application;
    private final Map<String, ModuleLoader> loaders = new HashMap<>();
    private final Map<String, Map<String, String>> apiHashes = new HashMap<>();
    private final Map<String, Path> outputs = new HashMap<>();
    private boolean sealed;

    ModuleLayers(Path outputRoot) {
        this(outputRoot, new RuntimeApplication());
    }

    private ModuleLayers(Path outputRoot, RuntimeApplication application) {
        this.outputRoot = outputRoot;
        this.application = application;
    }

    HttpResponse<byte[]> dispatch(HttpRequest request) { return application.dispatch(request); }
    Path initialOutputOf(String module) { return outputRoot.resolve(module); }
    Path outputOf(String module) { return outputs.get(module); }
    ModuleLoader loaderOf(String module) { return loaders.get(module); }
    Map<String, String> apiHashesOf(String module) { return apiHashes.get(module); }

    void recordOutput(String module, Path output) {
        requireMutable();
        outputs.put(module, output);
    }

    void recordApiHashes(String module, Map<String, String> hashes) {
        requireMutable();
        apiHashes.put(module, hashes);
    }

    ModuleLayers retaining(Set<String> modules) {
        if (!sealed) throw new IllegalStateException("cannot copy module layers before they are sealed");
        ModuleLayers retained = new ModuleLayers(outputRoot, application.retaining(modules));
        modules.forEach(module -> {
            if (loaders.containsKey(module)) retained.loaders.put(module, loaders.get(module));
            if (apiHashes.containsKey(module)) retained.apiHashes.put(module, apiHashes.get(module));
            if (outputs.containsKey(module)) retained.outputs.put(module, outputs.get(module));
        });
        return retained;
    }

    ModuleLayers withOutput(String module, Path output) {
        ModuleLayers updated = retaining(loaders.keySet());
        updated.outputs.put(module, output);
        updated.seal();
        return updated;
    }

    void seal() {
        requireMutable();
        application.seal();
        sealed = true;
    }

    boolean sealed() { return sealed; }

    Map<String, Path> outputView(Set<String> modules) {
        Map<String, Path> outputs = new HashMap<>();
        modules.forEach(module -> outputs.put(module, outputOf(module)));
        return outputs;
    }

    void activate(String module, Set<String> dependencies) throws Exception {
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

        ModuleBootstrap bootstrap = createBootstrap(module, loader);
        application.initialize(module, bootstrap);
    }

    private void requireMutable() {
        if (sealed) throw new IllegalStateException("module layers are already sealed");
    }

    private static ModuleBootstrap createBootstrap(String module, ModuleLoader loader) throws Exception {
        Class<?> generated = loader.loadClass(module + ".JoltModuleBootstrap");
        MethodHandle factory = MethodHandles.publicLookup()
                .findStatic(generated, "create", BOOTSTRAP_FACTORY);
        try {
            return (ModuleBootstrap) factory.invokeExact();
        } catch (Throwable e) {
            throw new IllegalStateException("cannot create generated bootstrap for " + module, e);
        }
    }
}
