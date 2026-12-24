package jolt.wiring;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** The classes of the framework, of libraries and of the JDK. They do not change, so each is read only once. */
final class PlatformClasses {
    /** The modules of the running JDK by their packages. */
    private static final Map<String, Module> JDK = jdkPackages();

    private final List<Path> jars;
    private final Map<String, CompiledClass> read = new HashMap<>();

    PlatformClasses(Path frameworkJar, List<Path> libraries) {
        this.jars = Stream.concat(Stream.of(frameworkJar), libraries.stream()).toList();
    }

    private static Map<String, Module> jdkPackages() {
        Map<String, Module> packages = new HashMap<>();
        for (Module module : ModuleLayer.boot().modules())
            for (String name : module.getPackages()) packages.put(name, module);
        return Map.copyOf(packages);
    }

    static boolean isJdkPackage(String name) { return JDK.containsKey(name); }

    Optional<CompiledClass> find(String name) {
        CompiledClass known = read.get(name);
        if (known != null) return Optional.of(known);
        Optional<CompiledClass> found = contentOf(name).map(content -> CompiledClass.read(content,
                enclosing -> find(TypeRules.binaryNameOf(enclosing)).orElseThrow(() ->
                        new ClassFinder.MissingClassException(TypeRules.binaryNameOf(enclosing), name))));
        found.ifPresent(type -> read.put(name, type));
        return found;
    }

    /** Whether a class is in a package of the JDK that not every module can use. */
    static boolean isHidden(CompiledClass type) {
        Module module = JDK.get(type.packageName());
        return module != null && !module.isExported(type.packageName());
    }

    private Optional<byte[]> contentOf(String name) {
        String file = name.replace('.', '/') + ".class";
        Module module = JDK.get(name.substring(0, Math.max(0, name.lastIndexOf('.'))));
        try {
            if (module != null) {
                try (InputStream content = module.getResourceAsStream(file)) {
                    return content == null ? Optional.empty() : Optional.of(content.readAllBytes());
                }
            }
            for (Path path : jars) {
                try (JarFile jar = new JarFile(path.toFile(), false, ZipFile.OPEN_READ, Runtime.version())) {
                    ZipEntry entry = jar.getEntry(file);
                    if (entry == null) continue;
                    try (InputStream content = jar.getInputStream(entry)) {
                        return Optional.of(content.readAllBytes());
                    }
                }
            }
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
