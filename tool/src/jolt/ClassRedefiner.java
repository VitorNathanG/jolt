package jolt;

import java.lang.instrument.ClassDefinition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Applies schema-compatible bytecode changes to already-loaded classes. */
final class ClassRedefiner {
    boolean available() { return Agent.available(); }

    List<String> redefine(ModuleLoader loader, Path activeOutput, Path stagedOutput) throws Exception {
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
