package jolt.wiring;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.constant.ClassDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Finds the classes that one compiled module can use, by their exact names. Reads each file once. */
final class ClassFinder {
    /** The compiler found a class that is neither in the application nor in a library, the framework or the JDK. */
    static final class MissingClassException extends RuntimeException {
        MissingClassException(String type, String user) {
            super("cannot find the class " + type + ", which " + user + " needs");
        }
    }

    private final String module;
    private final Map<String, Path> own;
    private final List<Path> dependencies;
    private final PlatformClasses platform;
    private final Map<String, CompiledClass> read = new HashMap<>();
    /** The module of each package from which a class was read. */
    private final Map<String, Path> packages = new HashMap<>();

    /** Gets the class files of the module by the binary names of their classes, and the directories of other modules. */
    ClassFinder(String module, Map<String, Path> own, List<Path> dependencies, PlatformClasses platform) {
        this.module = module;
        this.own = own;
        this.dependencies = dependencies;
        this.platform = platform;
    }

    /** The classes of the module that are not in method bodies, by their names in sources. */
    List<CompiledClass> ownClasses() {
        return own.keySet().stream()
                .filter(name -> !name.equals(DeclarationReader.FILE))
                .map(name -> find(ClassDesc.of(name), name))
                .filter(type -> !type.isInMethodBody())
                .sorted(Comparator.comparing(CompiledClass::qualifiedName))
                .toList();
    }

    /** The classes of the module that are in method bodies. */
    List<CompiledClass> classesInMethodBodies() {
        return own.keySet().stream().map(name -> find(ClassDesc.of(name), name)).filter(CompiledClass::isInMethodBody)
                .sorted(Comparator.comparing(CompiledClass::binaryName)).toList();
    }

    boolean isOwn(CompiledClass type) { return own.containsKey(type.binaryName()); }

    /** Whether a class that was found belongs to a module of the application. */
    boolean isInModule(CompiledClass type) { return isOwn(type) || packages.containsKey(type.packageName()); }

    /** The name of the module of a class that was found, or nothing for any other. */
    Optional<String> moduleOf(CompiledClass type) {
        if (isOwn(type)) return Optional.of(module);
        return Optional.ofNullable(packages.get(type.packageName())).map(directory -> {
            try {
                return DeclarationReader.nameIn(directory);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /** Whether a module of the application has the class. */
    boolean contains(String packageName, String simpleName) {
        String name = packageName + "." + simpleName;
        return own.containsKey(name) || inDependencies(name, packageName).isPresent();
    }

    /** The user is the name of the class that needs the type. */
    CompiledClass find(ClassDesc type, String user) {
        String name = TypeRules.binaryNameOf(type);
        CompiledClass known = read.get(name);
        if (known != null) return known;
        CompiledClass found = Optional.ofNullable(own.get(name)).map(file -> read(file, name))
                .or(() -> PlatformClasses.isJdkPackage(type.packageName())
                        ? Optional.empty() : inDependencies(name, type.packageName()))
                .or(() -> platform.find(name))
                .orElseThrow(() -> new MissingClassException(name, user));
        read.put(name, found);
        return found;
    }

    /** Each package belongs to one module, so that of an earlier class is searched first. */
    private Optional<CompiledClass> inDependencies(String name, String packageName) {
        Path known = packages.get(packageName);
        for (Path directory : known == null ? dependencies : List.of(known)) {
            Path file = directory.resolve(name.replace('.', '/') + ".class");
            if (!Files.exists(file)) continue;
            CompiledClass found = read(file, name);
            // A file system that ignores case also finds a class with another name.
            if (!found.binaryName().equals(name)) continue;
            packages.put(packageName, directory);
            return Optional.of(found);
        }
        return Optional.empty();
    }

    private CompiledClass read(Path file, String name) {
        try {
            return CompiledClass.read(Files.readAllBytes(file), enclosing -> find(enclosing, name));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
