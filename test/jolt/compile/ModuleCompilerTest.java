package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Compiles modules whose files do not exist on disk. */
class ModuleCompilerTest {
    @TempDir
    private Path directory;

    @Test
    void compilesTheTextOfTheModule() throws URISyntaxException {
        Path output = directory.resolve("out");

        assertEquals(List.of(), compile("package state;\n@jolt.api.Service public class Store {}", output));

        assertTrue(Files.isRegularFile(output.resolve("state/Store.class")));
        assertTrue(Files.isRegularFile(output.resolve("state/JoltModuleBootstrap.class")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "package state; public final class Store { public static String first() { return \"a\"; } }",
            "package state; public interface Store { String name(); }",
            "package state; @FunctionalInterface public interface Store { @Deprecated String name(); }",
            "// no type yet"})
    void moduleWithoutJoltAnnotationsHasABootstrap(String text) throws URISyntaxException {
        Path output = directory.resolve("out");

        assertEquals(List.of(), compile(text, output));

        assertTrue(Files.isRegularFile(output.resolve("state/JoltModuleBootstrap.class")));
    }

    @Test
    void moduleWithOnlyPackageInfoHasABootstrap() throws URISyntaxException {
        Path output = directory.resolve("out");

        assertEquals(List.of(), compile(directory.resolve("state/package-info.java"), "package state;", output));

        assertTrue(Files.isRegularFile(output.resolve("state/JoltModuleBootstrap.class")));
    }

    @Test
    void errorsNameTheFileAndLine() throws URISyntaxException {
        List<String> errors = compile("package state;\npublic class Store { Missing field; }", directory.resolve("out"));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(source() + ":2:"), errors::toString);
    }

    /** Nesting this deep overflows javac's stack, which it does not report as a diagnostic. */
    @Test
    void failureWithoutDiagnosticsIsAnError() throws Exception {
        String nested = "(".repeat(20_000) + "1" + ")".repeat(20_000);
        var errors = new FutureTask<>(() ->
                compile("package state;\nclass Store { int value = " + nested + "; }", directory.resolve("out")));
        new Thread(null, errors, "small stack", 512 * 1024).start();

        assertEquals(List.of("compile error [state] javac failed without reporting an error"), errors.get());
    }

    private List<String> compile(String text, Path output) throws URISyntaxException {
        return compile(source(), text, output);
    }

    private static List<String> compile(Path source, String text, Path output) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        SourceModule module = new SourceModule("state", List.of(new SourceFile(source, text)), Set.of());
        return new ModuleCompiler(framework).compile(module, output, List.of()).errors();
    }

    private Path source() { return directory.resolve("state/Store.java"); }
}
