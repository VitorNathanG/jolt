package jolt.runtime;

import jolt.compile.CompiledClasses;

import java.lang.instrument.ClassDefinition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Applies schema-compatible bytecode changes to already-loaded classes. */
public final class ClassRedefiner {
    public boolean available() { return Agent.available(); }

    public List<String> redefine(ModuleLoader loader, Path activeOutput, Path stagedOutput) throws Exception {
        List<ClassDefinition> definitions = new ArrayList<>();
        for (Path stagedClass : CompiledClasses.under(stagedOutput)) {
            String name = CompiledClasses.binaryName(stagedOutput, stagedClass);
            byte[] fresh = Files.readAllBytes(stagedClass);
            byte[] active = Files.readAllBytes(activeOutput.resolve(stagedOutput.relativize(stagedClass)));
            if (!Arrays.equals(fresh, active))
                definitions.add(new ClassDefinition(loader.loaded(name), fresh));
        }
        if (!definitions.isEmpty()) Agent.redefine(definitions);
        return definitions.stream()
                .map(definition -> definition.getDefinitionClass().getName())
                .sorted()
                .toList();
    }
}
