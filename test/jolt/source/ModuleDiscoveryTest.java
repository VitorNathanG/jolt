package jolt.source;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
            "import java.util.List;\nimport state.Store;",
            "import module state;"
    })
    void importOfAnotherModuleCreatesAnEdge(String source) throws IOException {
        write("state/Store.java", "package state;");
        write("web/Page.java", source);

        assertEquals(Set.of("state"), importsOf("web"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "import java.util.List;",
            "import static java.util.Map.entry;",
            "import statement.Store;",
            "import org.state.Store;",
            "import web.Row;",
            "import notes.Store;",
            "import module java.sql;",
            "import module state.sql;",
            "import state;",
            "import state.;",
            "import static state.Store.;"
    })
    void otherImportsCreateNoEdge(String source) throws IOException {
        write("state/Store.java", "package state;");
        write("notes/notes.txt", "");
        write("web/Page.java", source);

        assertEquals(Set.of(), importsOf("web"));
    }

    @ParameterizedTest
    @CsvSource({
            "import com.acme.greeting.Greeting ;,             greeting",
            "import com.acme.greeting.*;,                     greeting",
            "import com.acme.greeting.Greeting.Style;,        greeting",
            "import static com.acme.greeting.Greeting.LIMIT;, greeting",
            "import static com.acme.greeting.Greeting.*;,     greeting",
            "import com.acme.Base;,                           base",
            "import static com.acme.Base.LIMIT;,              base"
    })
    void importLeadsToTheOwnerOfTheLongestPackage(String source, String owner) throws IOException {
        write("base/Base.java", "package com.acme;");
        write("greeting/Greeting.java", "package com.acme.greeting;");
        write("web/Page.java", "package com.acme.web;\n" + source);

        assertEquals(Set.of(owner), importsOf("web"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "import com.acme.missing.Row;",
            "import com.acme.missing.*;",
            "import com.acme.web.Row;",
            "import com.acme.greeting;"
    })
    void importWithoutAPackageOfAnotherModuleDoesNotLeadToTheParentPackage(String source) throws IOException {
        write("base/Base.java", "package com.acme;");
        write("greeting/Greeting.java", "package com.acme.greeting;");
        write("web/Page.java", "package com.acme.web;\n" + source);

        assertEquals(Set.of(), importsOf("web"));
    }

    @Test
    void packageAndImportsAreReadAsJavaReadsThem() throws IOException {
        write("jobs/Mail.java", "@Deprecated(since = \"package other;\") package\n com.acme // package other;\n .mail;");
        write("clock/Clock.java", "package clock;");
        write("state/Store.java", "package state;");
        write("other/Other.java", "package other;");
        write("web/Page.java", """
                package web; import com.acme
                  .mail.Mail /* used below */ ; import clock.Clock;
                import st\\u0061te.Store;
                /*
                import other.Other;
                */
                class Page { String text = \"\"\"
                import other.Other;
                \"\"\"; }
                """);

        assertEquals(Set.of("clock", "jobs", "state"), importsOf("web"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "class Page { state.Store store; }",
            "class Page { int next = state.Store.create().next(); }",
            "class Page { int next = first().next(state.Store.LIMIT); }",
            "@state.Store class Page {}",
            "class Page { java.util.List<state.Store> stores; }",
            "class Page { state.Store<String>.Entry entry; }",
            "class Page { Object store = new state.Store(); }",
            "import state.Store; class Page { void broken( { int = ; }",
            "class Page { state.Store store; void broken( { int = ; }"
    })
    void qualifiedNameOfATypeCreatesAnEdge(String source) throws IOException {
        write("state/Store.java", "package state;");
        write("web/Page.java", "package web; " + source);

        assertEquals(Set.of("state"), importsOf("web"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "class Page { int next(Page state) { return state.count; } }",
            "class Page { state.Missing missing; }"
    })
    void otherQualifiedNamesCreateNoEdge(String source) throws IOException {
        write("state/Store.java", "package state;");
        write("web/Page.java", "package web; " + source);

        assertEquals(Set.of(), importsOf("web"));
    }

    @ParameterizedTest
    @CsvSource({
            "package-info.java, @state.Store package web;,         state",
            "module-info.java,  @state.Store module web {},        state",
            "module-info.java,  module web { uses state.Store; },  ''"
    })
    void declarationsNameOtherModulesInAnnotations(String file, String source, String imports) throws IOException {
        write("state/Store.java", "package state;");
        write("web/" + file, source);

        assertEquals(imports, String.join(" ", importsOf("web")));
    }

    @Test
    void qualifiedNameLeadsToTheOwnerOfTheLongestPackage() throws IOException {
        write("base/Base.java", "package com.acme;");
        write("greeting/Greeting.java", "package com.acme.greeting;");
        write("web/Page.java", "package web; class Page { com.acme.greeting.Greeting.Style style; }");

        assertEquals(Set.of("greeting"), importsOf("web"));
    }

    @Test
    void characterThatHidesThePackageIsReported() throws IOException {
        write("web/Page.java", "\uFEFFpackage web;");

        List<String> errors = ApplicationSources.read(root).sourceErrors(Set.of()).get("web");

        assertEquals(1, errors.size());
        assertTrue(errors.getFirst().contains("illegal character"), errors::toString);
    }

    @Test
    void sourceThatCouldNotBeParsedIsParsedAgain() throws Exception {
        Path deep = write("web/Page.java", "package web; class Page { int value = " + "(".repeat(20_000) + "1"
                + ")".repeat(20_000) + "; }");
        ApplicationSources failed = callWithStack(512 * 1024, () -> ApplicationSources.read(root));
        assertEquals(Map.of("web", List.of("compile error [web] " + deep + ": javac cannot parse the source")),
                failed.sourceErrors(Set.of()));

        assertEquals(Map.of(), callWithStack(512 * 1024 * 1024, () -> failed.readAgain(root)).sourceErrors(Set.of()));
    }

    private static <T> T callWithStack(long bytes, Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        new Thread(null, task, "stack of " + bytes, bytes).start();
        return task.get();
    }

    @Test
    void packagesWithSeveralOwnersAreReportedBeforeCycles() throws IOException {
        write("audit/Trail.java", "package com.acme.shared;\nimport jobs.Jobs;");
        write("jobs/Jobs.java", "package jobs;\nimport web.Page;");
        write("jobs/Mail.java", "package com.acme.shared;");
        write("jobs/Row.java", "package com.acme.table;");
        write("web/Page.java", "package web;\nimport jobs.Jobs;");
        write("web/Mail.java", "package com.acme.shared;");
        write("web/Row.java", "package com.acme.table;");

        assertConflict("package com.acme.shared is in more than one module: audit, jobs, web");
    }

    @Test
    void packageWithTheNameOfAnotherModuleIsAConflict() throws IOException {
        write("state/Store.java", "package com.acme.state;");
        write("web/Page.java", "package state;");

        assertConflict("package state is in more than one module: state, web");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "module web { requires jolt; requires transitive static state; }",
            "open module web { requires state; requires ; }"
    })
    void requirementOfAnotherModuleCreatesAnEdge(String declaration) throws IOException {
        write("state/Store.java", "");
        write("web/module-info.java", declaration);

        assertEquals(Set.of("state"), importsOf("web"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "module web { /* requires state; */ }",
            "module web { requires state.sql; }",
            "module web { exports state; }"
    })
    void otherTextInADeclarationCreatesNoEdge(String declaration) throws IOException {
        write("state/Store.java", "");
        write("web/module-info.java", declaration);

        assertEquals(Set.of(), importsOf("web"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"module web { requires data$1; }", "import module data$1;", "import data$1.Store;"})
    void everyJavaIdentifierCanNameAModule(String declaration) throws IOException {
        write("data$1/Store.java", "");
        write("web/module-info.java", declaration);

        assertEquals(Set.of("data$1"), importsOf("web"));
    }

    @Test
    void misplacedDeclarationCreatesNoEdge() throws IOException {
        write("state/Store.java", "");
        write("web/Page.java", "");
        write("web/web/module-info.java", "module web { requires state; }");

        assertEquals(Set.of(), importsOf("web"));
    }

    @Test
    void requirementOfTheFrameworkCreatesNoEdgeToADirectoryNamedLikeIt() throws IOException {
        write("jolt/Tool.java", "import web.Page;");
        write("web/module-info.java", "module web { requires jolt; }");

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

        var failure = assertThrows(SourceEncodingException.class, () -> ApplicationGraph.scan(root));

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

        assertEquals(new SourceModule("state", List.of(first, second), Set.of()),
                new SourceModule("state", List.of(second, first), Set.of()));
    }

    @Test
    void fileChangesInsideAModuleNameOnlyTheFilesInvolved() throws IOException {
        write("state/Kept.java", "");
        Path original = write("state/Original.java", "");
        ApplicationGraph active = ApplicationGraph.scan(root);

        Path added = write("state/Added.java", "");
        assertStateChanged(active, added);
        Files.writeString(added, "class Added {}");
        assertStateChanged(active, added);
        Files.delete(added);
        Files.writeString(original, "class Original {}");
        assertStateChanged(active, original);
        Files.writeString(original, "");
        assertTrue(active.changesTo(ApplicationGraph.scan(root)).isEmpty());
        Path renamed = Files.move(original, root.resolve("state/Renamed.java"));
        assertStateChanged(active, original, renamed);
        Files.delete(renamed);
        assertStateChanged(active, original);
    }

    @Test
    void withoutItsEditsAModuleHasTheRunningSourcesAndImports() throws IOException {
        write("admin/Admin.java", "");
        write("state/Store.java", "");
        write("web/Web.java", "import state.Store;\nimport admin.Admin;");
        ApplicationGraph running = ApplicationGraph.scan(root);
        Files.delete(root.resolve("admin/Admin.java"));
        write("state/Store.java", "// edited");
        write("web/Web.java", "// edited");
        ApplicationGraph candidate = ApplicationGraph.scan(root);

        ApplicationGraph result = candidate.withoutEditsTo("web", running);

        assertEquals(candidate.module("state"), result.module("state"));
        assertEquals(running.module("web").sources(), result.module("web").sources());
        assertEquals(Set.of("state"), result.module("web").imports());
        assertEquals(List.of("state", "web"), result.order());
    }

    @Test
    void withoutItsEditsANewModuleAndTheImportsOfItDisappear() throws IOException {
        write("web/Web.java", "");
        ApplicationGraph running = ApplicationGraph.scan(root);
        write("jobs/Jobs.java", "");
        write("web/Web.java", "import jobs.Jobs;");

        ApplicationGraph result = ApplicationGraph.scan(root).withoutEditsTo("jobs", running);

        assertEquals(Set.of("web"), result.names());
        assertEquals(Set.of(), result.module("web").imports());
    }

    @Test
    void onlyDifferentSourcesCountAsEdits() throws IOException {
        write("admin/Admin.java", "");
        write("state/Store.java", "");
        write("web/Web.java", "import admin.Admin;");
        ApplicationGraph running = ApplicationGraph.scan(root);
        Files.delete(root.resolve("admin/Admin.java"));
        write("state/Entry.java", "");
        write("jobs/Jobs.java", "");
        ApplicationGraph candidate = ApplicationGraph.scan(root);

        assertFalse(candidate.edits("web", running));
        assertTrue(candidate.edits("state", running));
        assertTrue(candidate.edits("jobs", running));
    }

    private void assertStateChanged(ApplicationGraph active, Path... files) throws IOException {
        assertEquals(new SourceChanges(Set.of("state"), Set.of(), Set.of(files)),
                active.changesTo(ApplicationGraph.scan(root)));
    }

    private void assertConflict(String message) {
        assertEquals(message, assertThrows(RuntimeException.class, () -> ApplicationGraph.scan(root)).getMessage());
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
