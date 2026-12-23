package jolt.compile;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.ModuleExportInfo;
import java.lang.constant.PackageDesc;
import java.lang.module.ModuleDescriptor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;

/** Java module declarations of modules whose sources contain none. They restrict nothing, as a class path does. */
final class ModuleDeclarations {
    /** The modules that code on a class path can use. */
    private static final List<String> JDK_MODULES = ModuleLayer.boot().modules().stream()
            .map(Module::getDescriptor)
            .filter(module -> module.exports().stream().anyMatch(exported -> !exported.isQualified()))
            .map(ModuleDescriptor::name)
            .filter(name -> !name.equals("java.base"))
            .sorted()
            .toList();

    private ModuleDeclarations() {}

    /**
     * Source text that requires the framework, the JDK and the modules compiled into the given directories. It exports
     * nothing, because only the compilation tells which packages have classes.
     */
    static String textFor(String module, Collection<Path> dependencyOutputs) throws IOException {
        StringBuilder text = new StringBuilder("module ").append(module).append(" { requires jolt; ");
        for (Path output : dependencyOutputs) text.append("requires ").append(nameIn(output)).append("; ");
        JDK_MODULES.forEach(name -> text.append("requires ").append(name).append("; "));
        return text.append('}').toString();
    }

    private static String nameIn(Path output) throws IOException {
        try (InputStream declaration = Files.newInputStream(CompiledClasses.declarationIn(output))) {
            return ModuleDescriptor.read(declaration).name();
        }
    }

    /** Makes the compiled declaration export every package that has a class. */
    static void exportAllPackages(Path output) throws IOException {
        List<ModuleExportInfo> exports = CompiledClasses.under(output).stream()
                .map(file -> CompiledClasses.binaryName(output, file))
                .map(name -> name.substring(0, name.lastIndexOf('.')))
                .distinct()
                .sorted()
                .map(name -> ModuleExportInfo.of(PackageDesc.of(name), 0))
                .toList();
        Path declaration = CompiledClasses.declarationIn(output);
        ClassFile classFile = ClassFile.of();
        ClassTransform withExports = (type, element) -> type.with(element instanceof ModuleAttribute module
                ? ModuleAttribute.of(module.moduleName(), module.moduleFlagsMask(), module.moduleVersion().orElse(null),
                        module.requires(), exports, module.opens(), module.uses(), module.provides())
                : element);
        Files.write(declaration, classFile.transformClass(classFile.parse(declaration), withExports));
    }
}
