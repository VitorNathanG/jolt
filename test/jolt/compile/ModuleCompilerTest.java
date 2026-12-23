package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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

    @Test
    void errorsNameTheFileAndLine() throws URISyntaxException {
        List<String> errors = compile("package state;\npublic class Store { Missing field; }", directory.resolve("out"));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(source() + ":2:"), errors::toString);
    }

    private List<String> compile(String text, Path output) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        SourceModule module = new SourceModule("state", source().getParent(), List.of(new SourceFile(source(), text)),
                Set.of());
        return new ModuleCompiler(framework).compile(module, output, List.of()).errors();
    }

    private Path source() { return directory.resolve("state/Store.java"); }
}
