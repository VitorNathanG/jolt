package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Runs applications whose packages do not have the names of their modules. */
class PackageOwnershipReloadTest extends EngineTest {
    private static final String MAIL = """
            package com.acme.mail;
            public final class Mail { public static String text() { return "first"; } }
            """;
    private static final String BILLING = """
            package billing;
            import com.acme.mail.Mail;
            import jolt.web.*;
            @Controller
            public final class Billing {
                @Get("/mail") public HttpResponse<byte[]> mail() { return HttpResponse.text(200, Mail.text()); }
            }
            """;
    private static final String NOTES = "package notes; public class Notes { int count() { return 1; } }";

    private void start() throws Throwable {
        write("billing/Billing.java", BILLING);
        write("notes/Notes.java", NOTES);
        write("zoo/Mail.java", MAIL);
        engine.initialize();
        assertEquals("first", get("/mail"));
    }

    @Test
    void nestedPackagesOfTwoModulesAreInjectedAndEditedInPlace() throws Throwable {
        String greeting = """
                package com.acme.greeting;
                import com.acme.words.Word;
                @jolt.api.Service
                public final class Greeting {
                    private int calls;
                    public String text() { return Text.LANGUAGE.get() + " Hello " + ++calls; }
                    public Word last() { return new Word(); }
                }
                """;
        write("greeting/Greeting.java", greeting);
        write("greeting/Text.java", "package com.acme.greeting; enum Text { LANGUAGE; String get() { return \"en\"; } }");
        write("words/Word.java", "package com.acme.words; public class Word { public String get() { return \"!\"; } }");
        write("web/Text.java", "package com.acme; enum Text { TITLE; String get() { return \"Page\"; } }");
        write("web/Web.java", """
                package com.acme;
                import com.acme.greeting.Greeting;
                import jolt.web.*;
                @Controller
                public final class Web {
                    private final Greeting greeting;
                    public Web(Greeting greeting) { this.greeting = greeting; }
                    @Get("/") public HttpResponse<byte[]> get() {
                        return HttpResponse.text(200, Text.TITLE.get() + " " + greeting.text() + greeting.last().get());
                    }
                }
                """);
        engine.initialize();
        assertEquals("Page en Hello 1!", get("/"));

        write("greeting/Greeting.java", greeting.replace("Hello", "Welcome"));
        engine.reload();

        assertEquals("Page en Welcome 2!", get("/"), log::toString);
    }

    @Test
    void reservedPackagesFailTheStart() throws IOException {
        write("alpha/Date.java", "package java.mine; public class Date {}");
        write("beta/Years.java", "package java.mine; public class Date {}");
        write("beta/Plain.java", "class Plain {}");
        write("beta/Tool.java", "package jolt; class Tool {}");
        write("beta/Tools.java", "package jolt; class Tools {}");
        write("delta/Tool.java", "package jolt.mine; public class Tool {}");
        write("gamma/module-info.java", "module gamma { requires jolt; }");
        write("gamma/Rows.java", "package com.sun.rowset.internal; public class Rows {}");

        assertStartFailsWith(
                "compile error [alpha] " + source("alpha/Date.java") + ": package java.mine is reserved for the JDK",
                "compile error [beta] " + source("beta/Plain.java") + ": the source declares no package",
                "compile error [beta] " + source("beta/Years.java") + ": package java.mine is reserved for the JDK",
                "compile error [beta] " + source("beta/Tool.java") + ": package jolt is reserved for Jolt",
                "compile error [delta] " + source("delta/Tool.java") + ": package jolt.mine is reserved for Jolt",
                "compile error [gamma] " + source("gamma/Rows.java")
                        + ": package com.sun.rowset.internal is reserved for the JDK");
    }

    @Test
    void packagesNamedSimilarToReservedOnesAreAccepted() throws Throwable {
        write("joltage/Volt.java", "package joltage; public class Volt {}");
        write("rows/Row.java", "package javax.sql.mine; public class Row {}");

        engine.initialize();

        assertEquals(List.of("joltage", "rows"), engine.moduleOrder());
    }

    @Test
    void sourcesWithCodeButWithoutAPackageFailTheStart() throws IOException {
        write("web/module-info.java", "module web { requires jolt; }");
        write("web/Blank.java", "\n");
        write("web/Comment.java", "/* package web; */ // later");
        write("web/Incomplete.java", "package com.acme.;\nimport java.util.List;\nclass Incomplete {}");
        write("web/Page.java", "class Page {}");
        write("web/Unfinished.java", "package com.acme.\nimport java.util.List;\nclass Unfinished {}");

        assertStartFailsWith(
                "compile error [web] " + source("web/Incomplete.java") + ": the source declares no package",
                "compile error [web] " + source("web/Page.java") + ": the source declares no package",
                "compile error [web] " + source("web/Unfinished.java") + ": the source declares no package");
    }

    @Test
    void packageWithoutASemicolonIsReportedOnlyByTheCompiler() throws IOException {
        write("web/Page.java", "package com.acme\npublic class Page {}");

        assertThrows(IllegalStateException.class, engine::initialize);

        assertEquals(1, log.size(), log::toString);
        assertTrue(log.getFirst().contains("';' expected"), log::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = {"java", "user-api"})
    void impossibleDirectoryNameIsReportedBeforeItsImporter(String directory) throws IOException {
        write(directory + "/User.java", "package com.acme.user; public class User {}");
        write("app/App.java", "package app;\nimport com.acme.user.User;\npublic class App { User user; }");

        assertStartFailsWith("compile error [" + directory + "] " + directory + " cannot be the name of a module");
    }

    @Test
    void modulesWithErrorsInTheirPackagesArePendingWhileOtherEditsAreApplied() throws Throwable {
        start();
        log.clear();
        write("notes/Notes.java", NOTES.replace("return 1", "return 2"));
        write("zoo/Mail.java", MAIL.replace("package com.acme.mail;", ""));
        write("zulu/Date.java", "package java.mine; public class Date {}");
        write("zulu/Mail.java", MAIL);
        engine.reload();

        List<String> errors = List.of(
                "compile error [zoo] " + source("zoo/Mail.java") + ": the source declares no package",
                "compile error [zulu] " + source("zulu/Date.java") + ": package java.mine is reserved for the JDK");
        assertEquals(errors, compileErrors(), log::toString);
        assertEquals("change detected: [notes/src/main/java/notes/Notes.java, zoo/src/main/java/zoo/Mail.java, "
                + "zulu/src/main/java/zulu/Date.java, zulu/src/main/java/zulu/Mail.java]",
                log.getFirst());
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 1: ") && line.contains("notes")), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("pending: [zoo, zulu]")), log::toString);
        assertEquals("first", get("/mail"));

        log.clear();
        engine.reload();

        assertEquals(errors, compileErrors(), log::toString);
        assertTrue(log.contains("reload aborted — previous code keeps running"), log::toString);
        assertTrue(log.stream().noneMatch(line -> line.startsWith("pending: ")), log::toString);
        assertOutcome("compile-error");
    }

    @Test
    void packageOfARunningModuleInAnotherOneRejectsTheReload() throws Throwable {
        start();
        write("notes/Notes.java", NOTES.replace("return 1", "return 2"));
        write("jobs/Mail.java", MAIL);
        engine.reload();

        assertConflict("jobs, zoo");

        delete("jobs/Mail.java");
        log.clear();
        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 1: ") && line.contains("notes")), log::toString);
    }

    @Test
    void syntaxErrorBeforeThePackageHoldsOnlyItsModule() throws Throwable {
        start();
        log.clear();
        write("notes/Notes.java", NOTES.replace("return 1", "return 2"));
        write("zoo/Mail.java", "/* licence\n" + MAIL);
        engine.reload();

        assertEquals(1, compileErrors().size(), log::toString);
        assertTrue(compileErrors().getFirst().startsWith("compile error [zoo] "), log::toString);
        assertTrue(compileErrors().getFirst().contains("unclosed comment"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 1: ") && line.contains("notes")), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("pending: [zoo]")), log::toString);
    }

    /** The first value overflows the stack of the parser, and the second one that of a visitor of its tree. */
    @ParameterizedTest
    @CsvSource({"(, first, )", "'', first, .trim()"})
    void sourceThatCannotBeParsedHoldsOnlyItsModule(String before, String text, String after) throws Throwable {
        start();
        log.clear();
        write("notes/Notes.java", NOTES.replace("return 1", "return 2"));
        write("zoo/Mail.java", MAIL.replace("\"first\"",
                before.repeat(200_000) + '"' + text + '"' + after.repeat(200_000)));
        engine.reload();

        assertEquals(1, compileErrors().size(), log::toString);
        assertTrue(compileErrors().getFirst().endsWith("javac cannot parse the source"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 1: ") && line.contains("notes")), log::toString);
        assertEquals("first", get("/mail"));
    }

    @Test
    void unfinishedImportOfADependentHoldsOnlyItsModule() throws Throwable {
        start();
        log.clear();
        write("notes/Notes.java", NOTES.replace("return 1", "return 2"));
        write("zoo/Mail.java", MAIL.replace("public final", "import billing.;\npublic final"));
        engine.reload();

        assertTrue(compileErrors().getFirst().startsWith("compile error [zoo] "), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 1: ") && line.contains("notes")), log::toString);
    }

    @Test
    void qualifiedNameWithoutAnImportReachesAnotherModule() throws Throwable {
        start();
        write("notes/Notes.java", "package notes; public class Notes { public static String text() { return \"named\"; } }");
        write("billing/Billing.java", BILLING.replace("Mail.text()", "Mail.text() + notes.Notes.text()"));
        engine.reload();

        assertEquals("firstnamed", get("/mail"), log::toString);
    }

    @Test
    void namingAModuleThatWasReachableKeepsTheState() throws Throwable {
        write("base/Limit.java", "package base; public class Limit { public static int next(int last) { return last + 1; } }");
        write("lower/Lower.java", "package lower; public class Lower { base.Limit limit; }");
        String counter = """
                package upper;
                import jolt.web.*;
                @Controller
                public final class Counter {
                    private lower.Lower lower;
                    private int count;
                    @Get("/") public HttpResponse<byte[]> get() { count = count + 1; return HttpResponse.text(200, "" + count); }
                }
                """;
        write("upper/Counter.java", counter);
        engine.initialize();
        assertEquals("1", get("/"));

        write("upper/Counter.java", counter.replace("count = count + 1;", "count = base.Limit.next(count);"));
        engine.reload();

        assertEquals("2", get("/"), log::toString);
        assertOutcome("tier-1");
    }

    /** The generated class moves with the main package, although no class of the sources changes. */
    @Test
    void newMainPackageRecreatesTheModule() throws Throwable {
        write("shop/Shop.java", """
                package com.example.shop.pages;
                import jolt.web.*;
                @Controller
                public final class Shop {
                    private int count;
                    @Get("/") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "" + ++count); }
                }
                """);
        engine.initialize();
        assertEquals("1", get("/"));
        assertEquals("2", get("/"));

        write("shop/package-info.java", "package com.example.shop;");
        engine.reload();

        assertOutcome("tier-2");
        assertEquals("1", get("/"), log::toString);
    }

    @Test
    void classThatOnlyItsOwnPackageCanUseIsRejectedNamingTheMainPackage() throws Throwable {
        write("shop/Port.java", "package com.example.shop.api; public interface Port {}");
        write("shop/Outer.java", """
                package com.example.shop.inner;
                class Outer { @jolt.api.Service public static class Store {} }
                """);

        assertThrows(IllegalStateException.class, engine::initialize);
        assertEquals(1, compileErrors().size(), log::toString);
        assertTrue(compileErrors().getFirst().contains("Jolt beans must be accessible from the generated classes in the package"
                + " com.example.shop\n"), log::toString);
    }

    @Test
    void classInTheMainPackageOfSeveralPackagesNeedsNoPublicOuterClass() throws Throwable {
        write("shop/Port.java", "package com.example.shop.api; public interface Port {}");
        write("shop/Outer.java", """
                package com.example.shop;
                import jolt.web.*;
                class Outer {
                    @Controller public static class Page { @Get("/") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "page"); } }
                }
                """);
        engine.initialize();

        assertEquals("page", get("/"));
    }

    @Test
    void moduleThatLosesItsMainPackageIsPending() throws Throwable {
        start();
        write("notes/Notes.java", NOTES.replace("return 1", "return 2"));
        write("zoo/Other.java", "package org.other; class Other {}");
        engine.reload();

        assertEquals(1, compileErrors().size(), log::toString);
        assertTrue(compileErrors().getFirst().startsWith("compile error [zoo] the packages com.acme.mail, org.other have no common start"),
                log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("pending: [zoo]")), log::toString);
        assertEquals("first", get("/mail"));
    }

    @Test
    void packageMovesToAnotherModuleInOneEdit() throws Throwable {
        start();
        write("jobs/Mail.java", MAIL.replace("first", "moved"));
        write("zoo/Mail.java", "package zoo; public class Mail {}");
        engine.reload();

        assertEquals("moved", get("/mail"), log::toString);
    }

    @Test
    void packageOfAModuleThatDoesNotCompileCannotMove() throws Throwable {
        start();
        write("jobs/Mail.java", MAIL.replace("text()", "body()"));
        write("billing/Billing.java", BILLING.replace("Mail.text()", "Mail.body()"));
        write("zoo/Mail.java", "package zoo; public class Mail { Missing missing; }");
        engine.reload();

        assertConflict("jobs, zoo");
    }

    @Test
    void returnOfALongerPackageDiscardsTheOutputsOfItsImportersAndTheirDependents() throws Throwable {
        String page = """
                package page;
                import app.App;
                import jolt.web.*;
                @Controller
                public final class Page {
                    @Get("/") public HttpResponse<byte[]> get() { return HttpResponse.text(200, App.TEXT); }
                }
                """;
        write("app/App.java", """
                package app;
                import com.acme.Greeting.Style;
                public class App { public static final String TEXT = Style.TEXT; }
                """);
        write("base/Greeting.java", """
                package com.acme;
                public class Greeting { public static class Style { public static final String TEXT = "new"; } }
                """);
        write("page/Page.java", page);
        write("zoo/Style.java", """
                package com.acme.Greeting;
                public class Style { public static final String TEXT = "old"; }
                """);
        engine.initialize();
        assertEquals("old", get("/"));

        write("page/Page.java", page.replace("App.TEXT)", "\"edited \" + App.TEXT)"));
        write("zoo/Style.java", "package zoo; public class Style { Missing missing; }");
        engine.reload();

        assertEquals("edited old", get("/"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("pending: [zoo]")), log::toString);
    }

    private void assertConflict(String modules) {
        assertTrue(log.contains("ERROR package com.acme.mail is in more than one module: " + modules
                + " — reload rejected, previous code keeps running"), log::toString);
        assertOutcome("conflict-rejected");
        assertEquals("first", get("/mail"));
    }

    private void assertOutcome(String outcome) {
        assertTrue(log.getLast().contains(outcome), log::toString);
    }

    private void assertStartFailsWith(String... errors) {
        assertThrows(IllegalStateException.class, engine::initialize);
        assertEquals(List.of(errors), log);
    }

    private List<String> compileErrors() {
        return log.stream().filter(line -> line.startsWith("compile error ")).toList();
    }
}
