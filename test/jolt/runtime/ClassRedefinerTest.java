package jolt.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jolt.compile.CompiledModule;
import jolt.compile.ModuleCompiler;
import jolt.compile.ModuleFingerprint;
import jolt.source.ApplicationGraph;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The class of the second module extends the class of the first. */
class ClassRedefinerTest {
    private static final List<String> MODULES = List.of("first", "second");

    @TempDir
    private Path directory;
    private ModuleLayers active;

    @BeforeEach
    void loadModules() throws Exception {
        active = new ModuleLayers(directory);
        for (String module : MODULES) {
            active.record(module, compile(module, "return 1;"));
            active.load(module, dependenciesOf(module));
        }
        active.seal();
    }

    @Test
    void classesOfSeveralModulesAreReplaced() throws Exception {
        List<String> replaced = replaceWith("return 2;", "return 3;");

        assertEquals(List.of("first.First", "second.Second"), replaced);
        assertEquals(2, valueOf("first"));
        assertEquals(3, valueOf("second"));
    }

    @Test
    void classRefusedByTheJvmKeepsTheOtherModulesUnchanged() throws Exception {
        String withAnotherMethod = "return 3; } public static int added() { return 0;";

        assertThrows(UnsupportedOperationException.class, () -> replaceWith("return 2;", withAnotherMethod));

        assertEquals(1, valueOf("first"));
        assertEquals(1, valueOf("second"));
    }

    private List<String> replaceWith(String first, String second) throws Exception {
        ModuleLayers updated = active.withCompiled(Map.of("first", compile("first", first),
                "second", compile("second", second)));
        return new ClassRedefiner().redefine(MODULES, active, updated);
    }

    private int valueOf(String module) throws Exception {
        return (int) active.loaderOf(module).loaded(className(module)).getMethod("get").invoke(null);
    }

    private static Set<String> dependenciesOf(String module) {
        return module.equals("first") ? Set.of() : Set.of("first");
    }

    private static String className(String module) { return module.equals("first") ? "first.First" : "second.Second"; }

    private CompiledModule compile(String module, String body) throws Exception {
        Path version = Files.createTempDirectory(directory, module);
        String declaration = module.equals("first") ? "class First" : "class Second extends first.First";
        Path source = version.resolve("source").resolve(className(module).replace('.', '/') + ".java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package " + module + "; @jolt.api.Service public " + declaration
                + " { public static int get() { " + body + " } }");
        Path output = Files.createDirectory(version.resolve("output"));
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var result = ModuleCompiler.forDevelopment(framework, List.of()).compile(
                ApplicationGraph.scan(version.resolve("source")).module(module), output,
                dependenciesOf(module).stream().map(active::outputOf).toList());
        assertEquals(List.of(), result.errors());
        return new CompiledModule(output, ModuleFingerprint.of(output), result.model().orElseThrow());
    }
}
