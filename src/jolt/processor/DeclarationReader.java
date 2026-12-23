package jolt.processor;

import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.util.Iterator;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import jolt.api.HttpRequest;

/** Reads and validates the Java declaration of the compiled module. */
final class DeclarationReader {
    private final Elements elements;
    private final ProcessorDiagnostics diagnostics;

    DeclarationReader(Elements elements, ProcessorDiagnostics diagnostics) {
        this.elements = elements;
        this.diagnostics = diagnostics;
    }

    /** Returns null if no bootstrap can be generated for the module, after the reason was reported. */
    ModuleElement read(RoundEnvironment round, String name) {
        Iterator<ModuleElement> declarations = ElementFilter.modulesIn(round.getRootElements()).iterator();
        if (!declarations.hasNext()) {
            // The compiler accepts a file without a declaration, which gives no element at which to report this.
            diagnostics.error(null, "module-info.java must declare the module " + name);
            return null;
        }
        ModuleElement module = declarations.next();
        if (!module.getQualifiedName().contentEquals(name)) {
            diagnostics.error(module, "the module must be named " + name + ", not " + module.getQualifiedName());
            return null;
        }
        if (elements.getTypeElement(module, HttpRequest.class.getName()) == null) {
            diagnostics.error(module, "the module must require jolt, because Jolt generates a class in every module");
            return null;
        }
        for (ModuleElement.RequiresDirective required : ElementFilter.requiresIn(module.getDirectives())) {
            String dependency = required.getDependency().getQualifiedName().toString();
            if (isMissingAtRunTime(dependency)) {
                diagnostics.error(module, "the running process does not have the module " + dependency);
                return null;
            }
        }
        return module;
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
