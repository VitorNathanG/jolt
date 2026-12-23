package jolt.source;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ModuleDiscoveryTest {
    @TempDir
    private Path root;

    @Test
    void rootWithoutModulesGivesAnEmptyGraph() throws IOException {
        ApplicationGraph graph = ApplicationGraph.scan(root);

        assertEquals(Set.of(), graph.names());
        assertEquals(List.of(), graph.order());
    }

    @Test
    void onlyTopLevelDirectoriesHoldingJavaFilesAreModules() throws IOException {
        write("App.java", "import state.Store;");
        write("state/internal/deep/Store.java", "");
        write("notes/notes.txt", "");
        write("notes/Foo.java.bak", "");
        Files.createDirectory(root.resolve("empty"));

        assertEquals(Set.of("state"), ApplicationGraph.scan(root).names());
    }

    @Test
    void moduleSourcesAreItsJavaFilesAtAnyDepth() throws IOException {
        Path store = write("state/Store.java", "");
        Path entry = write("state/internal/Entry.java", "");
        write("state/notes.txt", "");
        write("state/internal/Entry.java.bak", "");

        List<SourceFile> sources = ApplicationGraph.scan(root).module("state").sources();

        assertEquals(List.of(store, entry), sources.stream().map(SourceFile::path).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "import state.Store;",
            "import state.*;",
            "import static state.Store.LIMIT;",
            "import static state.Store.*;",
            "import java.util.List;\nimport state.Store;"
    })
    void importOfAnotherModuleCreatesAnEdge(String source) throws IOException {
        write("state/Store.java", "");
        write("web/Page.java", source);

        assertEquals(Set.of("state"), importsOf("web"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "import java.util.List;",
            "import static java.util.Map.entry;",
            "import statement.Store;",
            "import staticstate.Store;",
            "import org.state.Store;",
            "import web.internal.Row;",
            "import notes.Store;"
    })
    void otherImportsCreateNoEdge(String source) throws IOException {
        write("state/Store.java", "");
        write("notes/notes.txt", "");
        write("web/Page.java", source);

        assertEquals(Set.of(), importsOf("web"));
    }

    @Test
    void edgesComeFromEveryImportInEveryFile() throws IOException {
        write("audit/Log.java", "");
        write("clock/Clock.java", "");
        write("greeting/Greeting.java", "");
        write("state/Store.java", "");
        write("web/Page.java", "import audit.Log;\nimport clock.Clock;");
        write("web/Route.java", "import greeting.Greeting;");
        write("web/internal/Row.java", "import state.Store;");

        assertEquals(Set.of("audit", "clock", "greeting", "state"), importsOf("web"));
    }

    @Test
    void orderPlacesDependenciesBeforeAlphabeticallyEarlierDependents() throws IOException {
        write("greeting/Greeting.java", "import state.Store;");
        write("state/Store.java", "");

        assertEquals(List.of("state", "greeting"), ApplicationGraph.scan(root).order());
    }

    @Test
    void importCycleIsRejected() throws IOException {
        write("state/Store.java", "import web.Page;");
        write("web/Page.java", "import state.Store;");

        assertThrows(SourceGraph.CycleException.class, () -> ApplicationGraph.scan(root));
    }

    @Test
    void missingRootFails() {
        assertThrows(IOException.class, () -> ApplicationGraph.scan(root.resolve("missing")));
    }

    @Test
    void moduleSourceThatIsNotUtf8FailsNamingTheFile() throws IOException {
        Path store = Files.write(write("state/Store.java", ""), new byte[] {(byte) 0xFF});

        IOException failure = assertThrows(IOException.class, () -> ApplicationGraph.scan(root));

        assertTrue(failure.getMessage().contains(store.toString()), failure::getMessage);
    }

    @Test
    void directoriesAndDanglingLinksNamedLikeSourcesAreIgnored() throws IOException {
        Path store = write("state/Store.java", "");
        Files.createDirectory(root.resolve("state/Folder.java"));
        Files.createSymbolicLink(root.resolve("state/Dangling.java"), root.resolve("missing"));

        assertEquals(List.of(new SourceFile(store, "")), ApplicationGraph.scan(root).module("state").sources());
    }

    @Test
    void linkToAFileIsReadUnderTheNameOfTheLink() throws IOException {
        Path target = write("shared.txt", "class Linked {}");
        Files.createDirectory(root.resolve("state"));
        Path link = Files.createSymbolicLink(root.resolve("state/Linked.java"), target);

        assertEquals(List.of(new SourceFile(link, "class Linked {}")),
                ApplicationGraph.scan(root).module("state").sources());
    }

    @Test
    void textKeepsLineEndingsAndAMissingFinalNewline() throws IOException {
        String text = "class Store {\r\n}\r\n// end";
        write("state/Store.java", text);

        assertEquals(text, ApplicationGraph.scan(root).module("state").sources().getFirst().text());
    }

    @Test
    void modulesWithTheSameSourcesInAnotherOrderAreEqual() {
        SourceFile first = new SourceFile(root.resolve("state/A.java"), "a");
        SourceFile second = new SourceFile(root.resolve("state/B.java"), "b");
        Path directory = root.resolve("state");

        assertEquals(new SourceModule("state", directory, List.of(first, second), Set.of()),
                new SourceModule("state", directory, List.of(second, first), Set.of()));
    }

    private Set<String> importsOf(String module) throws IOException {
        return ApplicationGraph.scan(root).module(module).imports();
    }

    private Path write(String file, String text) throws IOException {
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, text);
    }
}
