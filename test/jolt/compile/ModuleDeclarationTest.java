package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import jolt.source.ModuleFiles;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Compiles modules with and without a module-info.java, whose files do not exist on disk. */
class ModuleDeclarationTest {
    private static final String STATE = "module state { requires jolt; exports state; }";
    private static final String WEB = "module web { requires jolt; requires state; }";

    @TempDir
    private Path directory;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "module other { requires jolt; } | the module must be named web, not other",
            "module web {}                   | the module must require jolt, because Jolt generates a class in every module",
            "module web { requires state; }  | the module must require jolt",
            "module web { requires jolt; requires jdk.incubator.vector; }"
                    + " | the running process does not have the module jdk.incubator.vector"})
    void invalidDeclarationIsOneErrorAtItsLine(String declaration, String reason) throws URISyntaxException {
        compileState(STATE, "package state; public class Store {}");

        List<String> errors = compile("web",
                Map.of("module-info.java", "// The module web\n" + declaration,
                        "Web.java", "package web; public class Web {}"), "state");

        assertOneError(errors, "web/module-info.java:2:", reason);
    }

    @Test
    void fileWithoutADeclarationIsAnError() throws URISyntaxException {
        List<String> errors = compile("web", Map.of("module-info.java", "// module web { requires jolt; }",
                "Web.java", "package web; public class Web {}"));

        assertEquals(List.of("compile error [web] error: module-info.java must declare the module web"), errors);
    }

    @Test
    void joltCanBeReadThroughOtherModules() throws URISyntaxException {
        compileState("module state { requires transitive jolt; }", "package state; public class Store {}");
        compile("greeting", Map.of("module-info.java", "module greeting { requires transitive state; }",
                "Greeting.java", "package greeting; public class Greeting {}"), "state");

        assertEquals(List.of(), compile("web", Map.of("module-info.java", "module web { requires greeting; }",
                "Web.java", "package web; @jolt.api.Service public class Web {}"), "state", "greeting"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"internal/module-info.java", "web/inner/module-info.java"})
    void declarationInASubdirectoryIsAnError(String file) throws URISyntaxException {
        List<String> errors = compile("web",
                Map.of(file, "module web { requires jolt; }", "Web.java", "package web; public class Web {}"));

        assertOneError(errors, "web/" + file, "module-info.java must be directly in src/main/java of the module");
    }

    @ParameterizedTest
    @ValueSource(strings = {"state.v2", "default", "java", "jolt"})
    void directoryThatCannotNameAModuleIsAnError(String name) throws URISyntaxException {
        assertEquals(List.of("compile error [" + name + "] " + name + " cannot be the name of a module"),
                compile(name, Map.of("Store.java", "class Store {}")));
    }

    @Test
    void consumerNeedsNoAccessToTheTypesInTheMethodsOfAnInterface() throws URISyntaxException {
        assertEquals(List.of(), compile("state", Map.of("module-info.java", STATE,
                "Notifier.java", "package state; public interface Notifier { state.internal.Row use(); }",
                "internal/Row.java", "package state.internal; public record Row(String name) {}")));

        assertEquals(List.of(), compile("web", Map.of("module-info.java", WEB, "Web.java", """
                package web;
                @jolt.api.Service public class Web {
                    public Web(state.Notifier notifier) {}
                }
                """), "state"));
    }

    @Test
    void classThatIsNotPublicInAnotherPackageCannotBeInjected() throws URISyntaxException {
        List<String> errors = compile("web", Map.of(
                "Page.java", "package com.acme.web; public class Page {}",
                "pages/Page.java", """
                        package com.acme.pages;
                        @jolt.api.Service public class Page { public Page(Hidden hidden) {} }
                        class Hidden {}
                        """));

        assertOneError(errors, "web/pages/Page.java:2:", "an injected class must be accessible from the generated classes in the package com.acme");
    }

    @Test
    void hiddenTypeNamedInTheSourceIsReportedOnlyByTheCompiler() throws URISyntaxException {
        compile("state", Map.of("module-info.java", STATE,
                "Store.java", "package state; public class Store {}",
                "internal/Port.java", "package state.internal; public interface Port {}"));

        List<String> errors = compile("web", Map.of("module-info.java", WEB, "Web.java", """
                package web;
                @jolt.api.Service public class Web { public Web(state.internal.Port port) {} }
                """), "state");

        assertOneError(errors, "web/Web.java:2:", "package state.internal is not visible");
    }

    /** The compiler reports the conflict in the declaration, which here is not a file of the user. */
    @Test
    void errorInASuppliedDeclarationNamesNoFile() throws URISyntaxException {
        compile("base", Map.of("First.java", "package shared; public class First {}"));
        compile("state", Map.of("Second.java", "package shared; public class Second {}"));

        List<String> errors = compile("web", Map.of("Web.java", "package web; public class Web {}"), "base", "state");

        assertTrue(errors.stream().anyMatch(error -> error.contains("[web] module web reads package shared from both")),
                errors::toString);
        assertTrue(errors.stream().noneMatch(error -> error.contains("module-info.java")), errors::toString);
    }

    @Test
    void routeOutsideAControllerIsReportedOnce() throws URISyntaxException {
        List<String> errors = compile("web", Map.of(
                "package-info.java", "/** Pages. */ package web;",
                "Web.java", "package web; public interface Web { @jolt.web.Get(\"/\") String get(); }"));

        assertOneError(errors, "web/Web.java:1:", "route methods must belong to a @Controller");
    }

    @Test
    void routesOfAClassWithTwoRolesAreNotJudged() throws URISyntaxException {
        List<String> errors = compile("web", Map.of("Web.java", "package web; @jolt.api.Service @jolt.web.Controller"
                + " public class Web { @jolt.web.Get(\"/\") public String get() { return null; } }"));

        assertOneError(errors, "web/Web.java:1:", "a class cannot be both @Service and @Controller");
    }

    @Test
    void cycleInsideAModuleIsReportedAtTheParameterThatEntersIt() throws URISyntaxException {
        String service = "package jobs;\n@jolt.api.Service public class %s {\npublic %1$s(%s) {} }";
        List<String> errors = compile("jobs", Map.of(
                "A.java", service.formatted("A", "B b"),
                "B.java", service.formatted("B", "D d,\nC c"),
                "C.java", service.formatted("C", "B b"),
                "D.java", service.formatted("D", "")));

        assertOneError(errors, "jobs/B.java:4:", "dependency cycle between objects: jobs.B -> jobs.C -> jobs.B\n");
    }

    private void compileState(String declaration, String store) throws URISyntaxException {
        assertEquals(List.of(), compile("state", Map.of("module-info.java", declaration, "Store.java", store)));
    }

    @Test
    void codecInAnyPackageOfItsModuleMustBeABean() throws URISyntaxException {
        List<String> errors = compile("web", Map.of(
                "Codec.java", codecThatIsNoBean("web.codec"), "Web.java", controllerWith("web.codec.Codec")));

        assertOneError(errors, "web/Web.java:3:", "a same-module format codec must be a @Service or @Controller bean");
    }

    /** On a file system that ignores case, the path of the interface also leads to the class of the first module. */
    @Test
    void typeIsNotConfusedWithOneOfAnotherModuleThatDiffersInCase() throws URISyntaxException {
        compile("base", Map.of("Port.java", "package shared; public class Port {}"));
        compile("state", Map.of("Port.java", "package Shared; public interface Port {}"));

        assertEquals(List.of(), compile("web", Map.of("Web.java", """
                package web;
                @jolt.api.Service public class Web { public Web(java.util.List<Shared.Port> ports) {} }
                """), "base", "state"));
    }

    @Test
    void codecOfAnotherModuleIsNotJudgedByItsPackage() throws URISyntaxException {
        compile("state", Map.of("Codec.java", codecThatIsNoBean("web.codec")));

        assertEquals(List.of(), compile("web", Map.of("Web.java", controllerWith("web.codec.Codec")), "state"));
    }

    private static String controllerWith(String codec) {
        return """
                package web;
                import jolt.web.*;
                @Controller @Produces(%s.class) public class Web {
                    @Get("/") public HttpResponse<String> get() { return null; }
                }
                """.formatted(codec);
    }

    private static String codecThatIsNoBean(String packageName) {
        return """
                package %s;
                public class Codec implements jolt.web.BodyCodec {
                    public String mediaType() { return "text/plain"; }
                    public Object decode(byte[] body, String mediaType, java.lang.reflect.Type type) { return null; }
                    public byte[] encode(Object body, String mediaType, java.lang.reflect.Type type) { return null; }
                }
                """.formatted(packageName);
    }

    private void assertOneError(List<String> errors, String location, String reason) {
        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(ModuleFiles.source(directory, location.replaceFirst(":.*", "")) + location.replaceFirst("^[^:]*", "")), errors::toString);
        assertTrue(errors.getFirst().contains(reason), errors::toString);
    }

    /** Compiles a module above others that are already compiled. */
    private List<String> compile(String name, Map<String, String> files, String... lower) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<SourceFile> sources = files.entrySet().stream()
                .map(file -> new SourceFile(ModuleFiles.source(directory, name + "/" + file.getKey()), file.getValue()))
                .toList();
        List<Path> outputs = Stream.of(lower).map(module -> directory.resolve("out").resolve(module)).toList();
        return ModuleCompiler.forDevelopment(framework, List.of())
                .compile(ModuleFiles.module(name, sources, Set.of()), directory.resolve("out").resolve(name), outputs)
                .errors();
    }
}
