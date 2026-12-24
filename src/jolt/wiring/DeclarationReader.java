package jolt.wiring;

import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.ModuleRequireInfo;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Validates the compiled Java declaration of a module. */
final class DeclarationReader {
    /** The name of the class file with a declaration. */
    static final String FILE = "module-info";
    private static final String FRAMEWORK = "jolt";

    private final ModuleErrors errors;

    DeclarationReader(ModuleErrors errors) { this.errors = errors; }

    /** Adds only the first error. Gets the class files of the module, and the directories of those that it can require. */
    void validate(String name, Map<String, Path> own, List<Path> dependencies) throws IOException {
        if (!own.containsKey(FILE)) {
            // The compiler accepts a file without a declaration, which has no place at which to report this.
            errors.addWithoutPosition("module-info.java must declare the module " + name);
            return;
        }
        ModuleAttribute module = read(own.get(FILE));
        if (!nameOf(module).equals(name)) {
            errors.addAtModule("the module must be named " + name + ", not " + nameOf(module));
            return;
        }
        if (!readsFramework(module, dependencies)) {
            errors.addAtModule("the module must require jolt, because Jolt generates a class in every module");
            return;
        }
        module.requires().stream().map(DeclarationReader::nameOf).filter(DeclarationReader::isMissingAtRunTime).findFirst()
                .ifPresent(missing -> errors.addAtModule("the running process does not have the module " + missing));
    }

    /** The name of the module whose class files are in a directory. */
    static String nameIn(Path directory) throws IOException { return nameOf(read(directory.resolve(FILE + ".class"))); }

    private static boolean readsFramework(ModuleAttribute module, List<Path> dependencies) throws IOException {
        if (module.requires().stream().anyMatch(required -> nameOf(required).equals(FRAMEWORK))) return true;
        Map<String, ModuleAttribute> modules = new HashMap<>();
        for (Path directory : dependencies) {
            ModuleAttribute declaration = read(directory.resolve(FILE + ".class"));
            modules.put(nameOf(declaration), declaration);
        }
        return module.requires().stream().anyMatch(required -> offersFramework(nameOf(required), modules, new HashSet<>()));
    }

    private static ModuleAttribute read(Path file) throws IOException {
        return ClassFile.of().parse(file).findAttribute(Attributes.module()).orElseThrow();
    }

    private static String nameOf(ModuleAttribute module) { return module.moduleName().name().stringValue(); }
    private static String nameOf(ModuleRequireInfo required) { return required.requires().name().stringValue(); }

    /** Whether a module that requires the given one also reads the framework. */
    private static boolean offersFramework(String name, Map<String, ModuleAttribute> modules, Set<String> visited) {
        if (name.equals(FRAMEWORK)) return true;
        ModuleAttribute module = modules.get(name);
        return module != null && visited.add(name) && module.requires().stream()
                .filter(required -> (required.requiresFlagsMask() & ClassFile.ACC_TRANSITIVE) != 0)
                .anyMatch(required -> offersFramework(nameOf(required), modules, visited));
    }

    /** The compiler runs in the process of the application, which has only some modules of its JDK. */
    private static boolean isMissingAtRunTime(String module) {
        return ModuleLayer.boot().findModule(module).isEmpty()
                && ModuleFinder.ofSystem().find(module).map(ModuleReference::descriptor)
                        .filter(DeclarationReader::exportsToAll).isPresent();
    }

    /** A module that only requires others, such as java.se, is not needed to use them. */
    private static boolean exportsToAll(ModuleDescriptor module) {
        return module.exports().stream().anyMatch(exported -> !exported.isQualified());
    }
}
