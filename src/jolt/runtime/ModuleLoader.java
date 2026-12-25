package jolt.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * One classloader per module, with a delegation edge to each module in the
 * compile-time closure of its imports and requirements.
 *
 * Resolution rule, by the package of the class:
 *   - own package             -> define from this module's output dir
 *   - package of lower module -> delegate to that module's loader
 *   - anything else           -> parent (framework classes, libraries and JDK)
 *
 * A resource file is found by its exact name: that of this module or of a
 * lower one comes before those of the parent.
 *
 * A module's classes can therefore only ever resolve types from layers at
 * or below itself — the runtime enforces the same acyclicity the compiler
 * checked, and dropping a layer means dropping its loader (and with it,
 * every class identity and instance of that layer). Packages that a module
 * does not export are not protected here, only by the compiler.
 */
public final class ModuleLoader extends ClassLoader {

    private final String module;
    private final Path outDir;
    private final Set<String> packages;
    /** The resource files of this module by their names. Nothing changes them. */
    private final Map<String, Path> resources;
    private final List<ModuleLoader> dependencies;
    private final Map<String, ModuleLoader> imports = new HashMap<>();
    private final Map<String, Class<?>> defined = new LinkedHashMap<>();

    /** No package and no name of a resource file can be in two of the modules. The dependencies include the indirect ones. */
    ModuleLoader(String module, Path outDir, Set<String> packages, Map<String, Path> resources, List<ModuleLoader> dependencies,
                 ClassLoader parent) {
        super("jolt-" + module, parent);
        this.module = module;
        this.outDir = outDir;
        this.packages = Set.copyOf(packages);
        this.resources = Map.copyOf(resources);
        this.dependencies = List.copyOf(dependencies);
        dependencies.forEach(loader -> loader.packages.forEach(name -> imports.put(name, loader)));
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        String packageName = name.substring(0, Math.max(0, name.lastIndexOf('.')));
        if (packages.contains(packageName)) {
            Class<?> c = own(name);
            if (resolve) resolveClass(c);
            return c;
        }
        ModuleLoader dep = imports.get(packageName);
        if (dep != null) return dep.loadClass(name, resolve);
        return super.loadClass(name, resolve);
    }

    private synchronized Class<?> own(String name) throws ClassNotFoundException {
        Class<?> c = defined.get(name);
        if (c != null) return c;
        Path file = outDir.resolve(name.replace('.', '/') + ".class");
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            throw new ClassNotFoundException(name, e);
        }
        c = defineClass(name, bytes, 0, bytes.length);
        defined.put(name, c);
        return c;
    }

    @Override
    public URL getResource(String name) { return resource(name).orElseGet(() -> super.getResource(name)); }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        List<URL> found = new ArrayList<>(resource(name).stream().toList());
        found.addAll(Collections.list(super.getResources(name)));
        return Collections.enumeration(found);
    }

    /** An address cannot lead to every name if the locale has only ASCII. */
    @Override
    public InputStream getResourceAsStream(String name) {
        Optional<Path> file = resourceFile(name);
        if (file.isEmpty()) return super.getResourceAsStream(name);
        try {
            return Files.newInputStream(file.get());
        } catch (IOException e) {
            return null;
        }
    }

    private Optional<URL> resource(String name) { return resourceFile(name).map(ModuleLoader::urlOf); }

    private Optional<Path> resourceFile(String name) {
        return Stream.concat(Stream.of(this), dependencies.stream()).map(loader -> loader.resources.get(name)).filter(Objects::nonNull).findFirst();
    }

    private static URL urlOf(Path file) {
        try {
            return file.toUri().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The resource files of this module only. */
    Map<String, Path> resources() { return resources; }

    /** Class object previously defined by this loader (for Tier-1 redefinition). */
    Class<?> loaded(String name) { return defined.get(name); }

    Collection<Class<?>> allDefined() { return defined.values(); }

    String module() { return module; }
}
