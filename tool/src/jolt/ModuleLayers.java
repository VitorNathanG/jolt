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

/** Owns active module classloaders, API hashes, instances, and routes. */
final class ModuleLayers {
    private static final MethodType BOOTSTRAP_FACTORY = MethodType.methodType(ModuleBootstrap.class);

    private final Path outputRoot;
    private final RuntimeApplication application = new RuntimeApplication();
    private final Map<String, ModuleLoader> loaders = new HashMap<>();
    private final Map<String, Map<String, String>> apiHashes = new HashMap<>();

    ModuleLayers(Path outputRoot) { this.outputRoot = outputRoot; }

    HttpResponse<byte[]> dispatch(HttpRequest request) { return application.dispatch(request); }
    Path outputOf(String module) { return outputRoot.resolve(module); }
    ModuleLoader loaderOf(String module) { return loaders.get(module); }
    Map<String, String> apiHashesOf(String module) { return apiHashes.get(module); }
    void recordApiHashes(String module, Map<String, String> hashes) { apiHashes.put(module, hashes); }

    Map<String, Path> outputView(Set<String> modules) {
        Map<String, Path> outputs = new HashMap<>();
        modules.forEach(module -> outputs.put(module, outputOf(module)));
        return outputs;
    }

    void activate(String module, Set<String> dependencies) throws Exception {
        Map<String, ModuleLoader> dependencyLoaders = new HashMap<>();
        dependencies.forEach(dependency -> dependencyLoaders.put(dependency, loaders.get(dependency)));
        ModuleLoader loader = new ModuleLoader(module, outputOf(module), dependencyLoaders,
                ModuleLayers.class.getClassLoader());
        for (Path classFile : CompiledClasses.under(outputOf(module)))
            loader.loadClass(CompiledClasses.binaryName(outputOf(module), classFile));
        loaders.put(module, loader);

        ModuleBootstrap bootstrap = createBootstrap(module, loader);
        bootstrap.initialize(application.contextFor(module));
    }

    void deactivate(String module) {
        application.evict(module);
        loaders.remove(module);
        apiHashes.remove(module);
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
