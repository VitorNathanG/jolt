package jolt.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * One classloader per module, with a delegation edge to each module in the
 * compile-time closure of its imports and requirements.
 *
 * Resolution rule, by the package of the class:
 *   - own package             -> define from this module's output dir
 *   - package of lower module -> delegate to that module's loader
 *   - anything else           -> parent (framework classes, libraries and JDK)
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
    private final Map<String, ModuleLoader> imports = new HashMap<>();
    private final Map<String, Class<?>> defined = new LinkedHashMap<>();

    /** No package can be in two of the modules. */
    ModuleLoader(String module, Path outDir, Set<String> packages, Collection<ModuleLoader> dependencies,
                 ClassLoader parent) {
        super("jolt-" + module, parent);
        this.module = module;
        this.outDir = outDir;
        this.packages = Set.copyOf(packages);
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

    /** Class object previously defined by this loader (for Tier-1 redefinition). */
    Class<?> loaded(String name) { return defined.get(name); }

    Collection<Class<?>> allDefined() { return defined.values(); }

    String module() { return module; }
}
