package jolt.source;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.stream.Stream;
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
    void directoriesInTheRootWithJavaFilesInTheDirectoryForSourcesAreModules() throws IOException {
        file("App.java", "import state.Store;");
        file("state/src/main/java/deep/below/Store.java", "package state;");
        file("notes/src/main/java/notes.txt", "");
        file("notes/src/main/java/Foo.java.bak", "");
        file("only-tests/src/test/java/Any.java", "");
        file("group/part/src/main/java/Part.java", "");
        Files.createDirectory(root.resolve("empty"));

        assertEquals(Set.of("state"), ApplicationGraph.scan(root).names());
    }

    /** The name of a directory counts, also if the file system would find it by another spelling. */
    @Test
    void javaFilesInOtherPlacesAreOutsideOfModules() throws IOException {
        file("App.java", "");
        file("audit/Audit.java", "");
        file("group/part/src/main/java/Part.java", "");
        file("jobs/src/main/Jobs.java", "");
        file("jobs/src/main/resources/Template.java", "");
        file("jobs/src/other/java/Jobs.java", "");
        file("src/main/java/Main.java", "");
        file("state/src/main/java/Store.java", "package state;");
        file("zoo/Src/main/java/Zoo.java", "");
        file("zulu/src/main/Java/Zulu.java", "");

        ApplicationSources sources = ApplicationSources.read(root);

        assertEquals(Set.of("state"), sources.modules().keySet());
        assertEquals(List.of("App.java", "audit/Audit.java", "group/part/src/main/java/Part.java", "jobs/src/main/Jobs.java",
                "jobs/src/main/resources/Template.java", "jobs/src/other/java/Jobs.java", "src/main/java/Main.java",
                "zoo/Src/main/java/Zoo.java", "zulu/src/main/Java/Zulu.java"), sources.outside());
    }

    @Test
    void testsAndHiddenAndGeneratedFilesAreNotRead() throws IOException {
        file("state/src/main/java/Store.java", "package state;");
        for (String path : List.of("state/src/test/java/StoreTest.java", "state/src/test/Loose.java", ".idea/A.java", ".idea/src/main/java/A.java",
                "state/.cache/A.java", "state/src/main/java/.hidden/A.java", "state/src/main/java/.A.java", ".A.java",
                "work/" + SourceFile.GENERATED + "/A.java", "state/src/main/java/" + SourceFile.GENERATED + "/A.java"))
            file(path, "wrong");
        List<Path> unreadable = Stream.of("state/src/test", ".idea", "state/.cache", "state/src/main/java/.hidden", "work/" + SourceFile.GENERATED)
                .map(root::resolve).toList();
        ApplicationSources sources;
        try {
            for (Path directory : unreadable) Files.setPosixFilePermissions(directory, Set.of());
            sources = ApplicationSources.read(root);
        } finally {
            for (Path directory : unreadable) Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }

        assertEquals(List.of(), sources.outside());
        assertEquals(1, sources.modules().get("state").size());
        assertEquals(Set.of("state"), sources.modules().keySet());
    }

    /** The directory of the tests of a module is not special in other places. */
    @Test
    void filesInOtherDirectoriesWithTheNamesOfTestsAreFound() throws IOException {
        file("state/src/main/java/src/test/Store.java", "package state;");
        file("src/test/Store.java", "");
        file("group/part/src/test/Part.java", "");

        ApplicationSources sources = ApplicationSources.read(root);

        assertEquals(Set.of("state"), sources.modules().keySet());
        assertEquals(List.of("group/part/src/test/Part.java", "src/test/Store.java"), sources.outside());
    }

    @Test
    void hiddenDirectoryAroundTheRootDoesNotHideIt() throws IOException {
        Path hidden = root.resolve(".projects").resolve(SourceFile.GENERATED);
        ModuleFiles.write(hidden, "state/Store.java", "package state;");

        assertEquals(Set.of("state"), ApplicationGraph.scan(hidden).names());
    }

    @ParameterizedTest
    @ValueSource(strings = {"linked", "state/src", "state/src/main", "state/src/main/java", "state/src/main/java/state"})
    void linkInPlaceOfADirectoryWithSourcesIsNotFollowed(String place) throws IOException {
        Path elsewhere = Files.createDirectory(root.resolve(".elsewhere"));
        file(".elsewhere/src/main/java/state/Store.java", "package state;");
        Path link = root.resolve(place);
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, elsewhere);

        assertEquals(ApplicationSources.none(), ApplicationSources.read(root));
        assertEquals("ignored links to directories: [" + place + "] — a module and its sources must be in directories themselves",
                SourceRoot.noteAboutLinks(root).orElseThrow());
    }

    @ParameterizedTest
    @CsvSource({
            "com.acme.shop,           '',                      com.acme.shop",
            "com.acme.shop.cart,      com.acme.shop.pay,       com.acme.shop",
            "com.acme.shop.cart,      com.acme.shop,           com.acme.shop",
            "com.acme.shop,           com.acme.shopping,       com.acme",
            "state,                   state.inner,             state",
            "com.acme,                org.acme,                ''",
            "shop,                    shopping,                ''"
    })
    void mainPackageIsTheLongestOneAroundAllPackages(String first, String second, String expected) {
        List<SourceFile> sources = new ArrayList<>(List.of(new SourceFile(Path.of("module-info.java"), "module any {}"),
                new SourceFile(Path.of("Comment.java"), "// none"), new SourceFile(Path.of("package-info.java"), "package " + first + ";")));
        if (!second.isEmpty()) sources.add(new SourceFile(Path.of("B.java"), "package " + second + ";"));

        assertEquals(expected, SourceModule.mainPackageOf(sources).orElse(""));
    }

    @Test
    void sourcesThatNeedAnotherMainPackageAreErrorsOfTheirModule() throws IOException {
        write("alpha/A.java", "package com.acme;");
        write("alpha/B.java", "package org.acme;");
        write("beta/module-info.java", "module beta {}");
        write("gamma/A.java", "package org.shop.a;");
        write("gamma/B.java", "package org.shop.b;");
        write("sql/A.java", "package javax.sql.a;");
        write("sql/B.java", "package javax.sql.b;");
        write("state/Store.java", "package state;");

        Map<String, List<String>> errors = ApplicationSources.read(root).sourceErrors(Set.of("org.shop"));

        assertEquals(Set.of("alpha", "beta", "gamma", "sql"), errors.keySet());
        assertEquals(List.of("compile error [alpha] the packages com.acme, org.acme have no common start, but Jolt generates a class of the"
                + " module in the package that they share"), errors.get("alpha"));
        assertEquals(List.of("compile error [beta] no source of the module declares a package"), errors.get("beta"));
        assertEquals(List.of("compile error [gamma] package org.shop is in a library, but Jolt generates a class of the module there, because"
                + " its sources share this package"), errors.get("gamma"));
        assertEquals(List.of("compile error [sql] package javax.sql is reserved for the JDK, but Jolt generates a class of the module there,"
                + " because its sources share this package"), errors.get("sql"));
    }

    private void file(String path, String text) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    @Test
    void moduleSourcesAreItsJavaFilesAtAnyDepth() throws IOException {
        Path store = write("state/Store.java", "package state;");
        Path entry = write("state/internal/Entry.java", "package state;");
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
        write("web/Page.java", "package web; " + source);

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
        write("web/Page.java", "package web; " + source);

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
        write("web/Page.java", "package web;");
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
        write("audit/Trail.java", "package com.acme.shared;\nimport com.acme.shared.jobs.Jobs;");
        write("jobs/Jobs.java", "package com.acme.shared.jobs;\nimport com.acme.shared.web.Page;");
        write("jobs/Mail.java", "package com.acme.shared;");
        write("jobs/Row.java", "package com.acme.shared.table;");
        write("web/Page.java", "package com.acme.shared.web;\nimport com.acme.shared.jobs.Jobs;");
        write("web/Mail.java", "package com.acme.shared;");
        write("web/Row.java", "package com.acme.shared.table;");

        assertConflict("package com.acme.shared is in more than one module: audit, jobs, web");
    }

    @Test
    void mainPackageThatAnotherModuleUsesIsAConflict() throws IOException {
        String reason = " — Jolt generates a class of each module in the package that all its sources share";
        write("shop/Cart.java", "package com.example.shop.cart;");
        write("shop/Pay.java", "package com.example.shop.pay;");
        write("shopping/List.java", "package com.example.shopping;");
        assertEquals(List.of("shop", "shopping"), ApplicationGraph.scan(root).order());

        write("web/Page.java", "package com.example.shop;");
        assertConflict("package com.example.shop is in more than one module: shop, web" + reason);

        write("web/Page.java", "package com.example.shop.web.page;");
        write("web/Row.java", "package com.example.shop.web.row;");
        write("shopping/List.java", "package com.example.a;");
        write("shopping/Item.java", "package com.example.b;");
        write("other/A.java", "package com.example.c;");
        write("other/B.java", "package com.example.d;");
        assertConflict("package com.example is in more than one module: other, shopping" + reason);
    }

    @Test
    void nameInAMainPackageWithoutSourcesLeadsNowhere() throws IOException {
        write("shop/Cart.java", "package com.example.shop.cart;");
        write("shop/Pay.java", "package com.example.shop.pay;");
        write("web/Page.java", "package web; import com.example.shop.*; import com.example.shop.JoltModuleBootstrap; import shop.Cart;");

        assertEquals(Set.of(), importsOf("web"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "module web { requires jolt; requires transitive static state; }",
            "open module web { requires state; requires ; }"
    })
    void requirementOfAnotherModuleCreatesAnEdge(String declaration) throws IOException {
        write("state/Store.java", "package state;");
        write("web/Page.java", "package web;");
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
        write("state/Store.java", "package state;");
        write("web/Page.java", "package web;");
        write("web/module-info.java", declaration);

        assertEquals(Set.of(), importsOf("web"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"module web { requires data$1; }", "import module data$1;", "import data$1.Store;"})
    void everyJavaIdentifierCanNameAModule(String declaration) throws IOException {
        write("data$1/Store.java", "package data$1;");
        write("web/Page.java", "package web;");
        write("web/module-info.java", declaration);

        assertEquals(Set.of("data$1"), importsOf("web"));
    }

    @Test
    void misplacedDeclarationCreatesNoEdge() throws IOException {
        write("state/Store.java", "package state;");
        write("web/Page.java", "package web;");
        write("web/inner/module-info.java", "package web; module web { requires state; }");

        assertEquals(Set.of(), importsOf("web"));
    }

    @Test
    void requirementOfTheFrameworkCreatesNoEdgeToADirectoryNamedLikeIt() throws IOException {
        write("jolt/Tool.java", "package jolt; import web.Page;");
        write("web/Page.java", "package web;");
        write("web/module-info.java", "module web { requires jolt; }");

        assertEquals(Set.of(), importsOf("web"));
    }

    @Test
    void edgesComeFromEveryImportInEveryFile() throws IOException {
        write("audit/Log.java", "package audit;");
        write("clock/Clock.java", "package clock;");
        write("greeting/Greeting.java", "package greeting;");
        write("state/Store.java", "package state;");
        write("web/Page.java", "package web; import audit.Log;\nimport clock.Clock;");
        write("web/Route.java", "package web; import greeting.Greeting;");
        write("web/internal/Row.java", "package web; import state.Store;");

        assertEquals(Set.of("audit", "clock", "greeting", "state"), importsOf("web"));
    }

    @Test
    void orderPlacesDependenciesBeforeAlphabeticallyEarlierDependents() throws IOException {
        write("greeting/Greeting.java", "package greeting; import state.Store;");
        write("state/Store.java", "package state;");

        assertEquals(List.of("state", "greeting"), ApplicationGraph.scan(root).order());
    }

    @Test
    void importCycleIsRejected() throws IOException {
        write("state/Store.java", "package state; import web.Page;");
        write("web/Page.java", "package web; import state.Store;");

        assertThrows(SourceGraph.CycleException.class, () -> ApplicationGraph.scan(root));
    }

    @Test
    void missingRootFails() {
        assertThrows(IOException.class, () -> ApplicationGraph.scan(root.resolve("missing")));
    }

    @Test
    void moduleSourceThatIsNotUtf8FailsNamingTheFile() throws IOException {
        Path store = Files.write(write("state/Store.java", "package state;"), new byte[] {(byte) 0xFF});

        var failure = assertThrows(SourceEncodingException.class, () -> ApplicationGraph.scan(root));

        assertTrue(failure.getMessage().contains(store.toString()), failure::getMessage);
    }

    @Test
    void directoriesAndDanglingLinksNamedLikeSourcesAreIgnored() throws IOException {
        Path store = write("state/Store.java", "package state;");
        Files.createDirectory(ModuleFiles.source(root, "state/Folder.java"));
        Files.createSymbolicLink(ModuleFiles.source(root, "state/Dangling.java"), root.resolve("missing"));

        assertEquals(List.of(new SourceFile(store, "package state;")), ApplicationGraph.scan(root).module("state").sources());
    }

    @Test
    void linkToAFileIsReadUnderTheNameOfTheLink() throws IOException {
        Path target = write("shared.txt", "package state; class Linked {}");
        Files.createDirectories(ModuleFiles.source(root, "state/Linked.java").getParent());
        Path link = Files.createSymbolicLink(ModuleFiles.source(root, "state/Linked.java"), target);

        assertEquals(List.of(new SourceFile(link, "package state; class Linked {}")),
                ApplicationGraph.scan(root).module("state").sources());
    }

    @Test
    void textKeepsLineEndingsAndAMissingFinalNewline() throws IOException {
        String text = "package state; class Store {\r\n}\r\n// end";
        write("state/Store.java", text);

        assertEquals(text, ApplicationGraph.scan(root).module("state").sources().getFirst().text());
    }

    @Test
    void modulesWithTheSameSourcesInAnotherOrderAreEqual() {
        SourceFile first = new SourceFile(ModuleFiles.source(root, "state/A.java"), "package state;");
        SourceFile second = new SourceFile(ModuleFiles.source(root, "state/B.java"), "package state.b;");

        assertEquals(ModuleFiles.module("state", List.of(first, second), Set.of()),
                ModuleFiles.module("state", List.of(second, first), Set.of()));
    }

    @Test
    void fileChangesInsideAModuleNameOnlyTheFilesInvolved() throws IOException {
        write("state/Kept.java", "package state;");
        Path original = write("state/Original.java", "package state;");
        ApplicationGraph active = ApplicationGraph.scan(root);

        Path added = write("state/Added.java", "package state;");
        assertStateChanged(active, added);
        Files.writeString(added, "package state; class Added {}");
        assertStateChanged(active, added);
        Files.delete(added);
        Files.writeString(original, "package state; class Original {}");
        assertStateChanged(active, original);
        Files.writeString(original, "package state;");
        assertTrue(active.changesTo(ApplicationGraph.scan(root)).isEmpty());
        Path renamed = Files.move(original, ModuleFiles.source(root, "state/Renamed.java"));
        assertStateChanged(active, original, renamed);
        Files.delete(renamed);
        assertStateChanged(active, original);
    }

    @Test
    void withoutItsEditsAModuleHasTheRunningSourcesAndImports() throws IOException {
        write("admin/Admin.java", "package admin;");
        write("state/Store.java", "package state;");
        write("web/Web.java", "package web; import state.Store;\nimport admin.Admin;");
        ApplicationGraph running = ApplicationGraph.scan(root);
        Files.delete(ModuleFiles.source(root, "admin/Admin.java"));
        write("state/Store.java", "package state; // edited");
        write("web/Web.java", "package web; // edited");
        ApplicationGraph candidate = ApplicationGraph.scan(root);

        ApplicationGraph result = candidate.withoutEditsTo("web", running);

        assertEquals(candidate.module("state"), result.module("state"));
        assertEquals(running.module("web").sources(), result.module("web").sources());
        assertEquals(Set.of("state"), result.module("web").imports());
        assertEquals(List.of("state", "web"), result.order());
    }

    @Test
    void withoutItsEditsANewModuleAndTheImportsOfItDisappear() throws IOException {
        write("web/Web.java", "package web;");
        ApplicationGraph running = ApplicationGraph.scan(root);
        write("jobs/Jobs.java", "package jobs;");
        write("web/Web.java", "package web; import jobs.Jobs;");

        ApplicationGraph result = ApplicationGraph.scan(root).withoutEditsTo("jobs", running);

        assertEquals(Set.of("web"), result.names());
        assertEquals(Set.of(), result.module("web").imports());
    }

    @Test
    void onlyDifferentSourcesCountAsEdits() throws IOException {
        write("admin/Admin.java", "package admin;");
        write("state/Store.java", "package state;");
        write("web/Web.java", "package web; import admin.Admin;");
        ApplicationGraph running = ApplicationGraph.scan(root);
        Files.delete(ModuleFiles.source(root, "admin/Admin.java"));
        write("state/Entry.java", "package state;");
        write("jobs/Jobs.java", "package jobs;");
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
        return ModuleFiles.write(root, file, text);
    }
}
