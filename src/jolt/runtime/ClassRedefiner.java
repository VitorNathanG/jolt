package jolt.runtime;

import jolt.compile.CompiledClasses;

import java.lang.instrument.ClassDefinition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/** Applies compatible bytecode changes to already-loaded classes. */
public final class ClassRedefiner {
    public boolean available() { return Agent.available(); }

    /**
     * Replaces, in one operation, every class of the modules whose active and updated outputs differ, and returns the
     * names of the replaced classes. A failure replaces none.
     */
    public List<String> redefine(Collection<String> modules, ModuleLayers active, ModuleLayers updated)
            throws Exception {
        List<ClassDefinition> definitions = new ArrayList<>();
        for (String module : modules) {
            Path output = updated.outputOf(module);
            for (Path updatedClass : CompiledClasses.under(output)) {
                byte[] fresh = Files.readAllBytes(updatedClass);
                byte[] running = Files.readAllBytes(active.outputOf(module).resolve(output.relativize(updatedClass)));
                if (!Arrays.equals(fresh, running))
                    definitions.add(new ClassDefinition(
                            active.loaderOf(module).loaded(CompiledClasses.binaryName(output, updatedClass)), fresh));
            }
        }
        List<String> names = definitions.stream()
                .map(definition -> definition.getDefinitionClass().getName())
                .sorted()
                .toList();
        if (!definitions.isEmpty()) Agent.redefine(definitions);
        return names;
    }
}
