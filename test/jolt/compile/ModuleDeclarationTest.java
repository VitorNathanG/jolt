package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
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
    private static final String ROW = "package state.internal; public record Row(String name) {}";

    @TempDir
    private Path directory;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "module other { requires jolt; } | the module must be named web, not other",
            "module web {}                   | the module must require jolt, because Jolt generates a class in every module",
            "module web { requires state; }  | the module must require jolt",
            "module web { requires jolt; requires jdk.incubator.vector; }"
                    + " | the running process does not have the module jdk.incubator.vector"})
    void invalidDeclarationIsOneErrorAtTheFile(String declaration, String reason) throws URISyntaxException {
        compileState(STATE, "package state; public class Store {}");

        List<String> errors = compile("web",
                Map.of("module-info.java", declaration, "Web.java", "package web; public class Web {}"), "state");

        assertOneError(errors, "web/module-info.java", reason);
    }

    @Test
    void fileWithoutADeclarationIsAnError() throws URISyntaxException {
        List<String> errors = compile("web", Map.of("module-info.java", "// module web { requires jolt; }",
                "Web.java", "package web; public class Web {}"));

        assertEquals(List.of("compile error [web] error: module-info.java must declare the module web"), errors);
    }

    @Test
    void missingRequirementCausesNoErrorInGeneratedCode() throws URISyntaxException {
        List<String> errors = compile("web", Map.of("module-info.java", "module web {}",
                "Web.java", "package web; @jolt.api.Service public class Web {}"));

        assertTrue(errors.stream().anyMatch(error -> error.contains("the module must require jolt")), errors::toString);
        assertTrue(errors.stream().noneMatch(error -> error.contains("JoltModuleBootstrap")), errors::toString);
    }

    @Test
    void joltCanBeReadThroughAnotherModule() throws URISyntaxException {
        compileState("module state { requires transitive jolt; }", "package state; public class Store {}");

        assertEquals(List.of(), compile("web", Map.of("module-info.java", "module web { requires state; }",
                "Web.java", "package web; @jolt.api.Service public class Web {}"), "state"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"internal/module-info.java", "web/module-info.java"})
    void declarationInASubdirectoryIsAnError(String file) throws URISyntaxException {
        List<String> errors = compile("web",
                Map.of(file, "module web { requires jolt; }", "Web.java", "package web; public class Web {}"));

        assertOneError(errors, "web/" + file, "module-info.java must be directly in the directory of the module");
    }

    @ParameterizedTest
    @ValueSource(strings = {"state.v2", "default", "java", "jolt"})
    void directoryThatCannotNameAModuleIsAnError(String name) throws URISyntaxException {
        assertEquals(List.of("compile error [" + name + "] " + name + " cannot be the name of a module"),
                compile(name, Map.of("Store.java", "class Store {}")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "exports state;                                    | state.internal.Row",
            "exports state; exports state.internal to other;   | state.internal.Row",
            "requires base; exports state;                     | base.Order"})
    void signatureTypeThatTheConsumerCannotUseIsAnErrorAtTheParameter(String directives, String type)
            throws URISyntaxException {
        compileNotifier(directives, type);

        assertOneError(compileConsumer(""), "web/Web.java:3:",
                "the types of use must be accessible from the generated module bootstrap");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "exports state; exports state.internal to web;     | state.internal.Row",
            "requires transitive base; exports state;          | base.Order",
            "exports state;                                    | jolt.web.HttpRequest"})
    void signatureTypeThatTheConsumerCanUseIsAccepted(String directives, String type) throws URISyntaxException {
        compileNotifier(directives, type);

        assertEquals(List.of(), compileConsumer(""));
    }

    @Test
    void directParameterNeedsOnlyTheInterface() throws URISyntaxException {
        compileNotifier("exports state;", "state.internal.Row");

        assertEquals(List.of(), compileConsumer("@jolt.api.Direct "));
    }

    /** The source names the nested class only through the class that inherits it. */
    @Test
    void inheritedTypeOfAHiddenPackageIsAnErrorAtTheParameter() throws URISyntaxException {
        compile("state", Map.of("module-info.java", STATE,
                "Base.java", "package state; public class Base extends state.internal.Hidden {}",
                "internal/Hidden.java", "package state.internal; public class Hidden { public static class Rows {} }"));

        List<String> errors = compile("web", Map.of("Web.java", """
                package web;
                @jolt.api.Service public class Web extends state.Base {
                    public Web(Rows rows) {}
                }
                """), "state");

        assertOneError(errors, "web/Web.java:3:", "must be accessible from the generated module bootstrap");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            WEB + " | @Service public class Web { public Web(state.internal.Port port) {} }",
            WEB + " | import state.internal.Port; @Service public class Web { public Web(Port port) {} }",
            WEB + " | import state.internal.*; @Service public class Web { public Web(Port port) {} }",
            "| @Controller @Produces(Codec.class) public class Web { @Get(\"/\")"
                    + " public HttpResponse<state.internal.Row> get() { return null; } }",
            "| @Controller @Consumes(Codec.class) public class Web { @Post(\"/\")"
                    + " public HttpResponse<byte[]> post(@Body state.internal.Row row) { return null; } }",
            "| @Controller @Produces(state.internal.Codec.class) public class Web { @Get(\"/\")"
                    + " public HttpResponse<String> get() { return null; } }"})
    void hiddenTypeNamedInTheSourceIsReportedOnlyByTheCompiler(String declaration, String type)
            throws URISyntaxException {
        compile("state", Map.of("module-info.java", STATE,
                "Store.java", "package state; public class Store {}",
                "internal/Row.java", ROW,
                "internal/Port.java", "package state.internal; public interface Port {}",
                "internal/Codec.java", codec("state.internal")));

        Map<String, String> files = new HashMap<>(Map.of(
                "Codec.java", codec("web"), "Web.java", "package web;\nimport jolt.api.*; import jolt.web.*;\n" + type));
        if (declaration != null) files.put("module-info.java", declaration);

        assertOneError(compile("web", files, "state"), "web/Web.java:3:", "package state.internal is not visible");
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

    /** Generated code names the types of the module by their package. */
    @ParameterizedTest
    @ValueSource(strings = {"Routes0", "Reference0"})
    void packageCanHaveTheNameOfANestedClassInOtherBootstraps(String name) throws URISyntaxException {
        assertEquals(List.of(), compile(name, Map.of(
                "Port.java", "package " + name + "; public interface Port {}",
                "Web.java", "package " + name + "; @jolt.web.Controller public class Web { public Web(Port port) {}"
                        + " @jolt.web.Get(\"/\") public jolt.web.HttpResponse<byte[]> get() { return null; } }")));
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

    private void compileNotifier(String directives, String type) throws URISyntaxException {
        assertEquals(List.of(), compile("base", Map.of("module-info.java", "module base { requires jolt; exports base; }",
                "Order.java", "package base; public record Order(int id) {}")));
        assertEquals(List.of(), compile("state", Map.of(
                "module-info.java", "module state { requires jolt; " + directives + " }",
                "Notifier.java", "package state; public interface Notifier { " + type + " use(); }",
                "internal/Row.java", ROW), "base"));
    }

    private List<String> compileConsumer(String annotation) throws URISyntaxException {
        return compile("web", Map.of("module-info.java", WEB, "Web.java", """
                package web;
                @jolt.api.Service public class Web {
                    public Web(%sstate.Notifier notifier) {}
                }
                """.formatted(annotation)), "base", "state");
    }

    private void compileState(String declaration, String store) throws URISyntaxException {
        assertEquals(List.of(), compile("state", Map.of("module-info.java", declaration, "Store.java", store)));
    }

    @Test
    void codecInAnyPackageOfItsModuleMustBeABean() throws URISyntaxException {
        List<String> errors = compile("web", Map.of(
                "Codec.java", codecThatIsNoBean("com.acme.codec"), "Web.java", controllerWith("com.acme.codec.Codec")));

        assertTrue(errors.getFirst().contains("a same-module format codec must be a @Service or @Controller bean"),
                errors::toString);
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
        return codec(packageName).replace("@jolt.api.Service ", "");
    }

    private static String codec(String packageName) {
        return """
                package %s;
                @jolt.api.Service public class Codec implements jolt.web.BodyCodec {
                    public String mediaType() { return "text/plain"; }
                    public Object decode(byte[] body, String mediaType, java.lang.reflect.Type type) { return null; }
                    public byte[] encode(Object body, String mediaType, java.lang.reflect.Type type) { return null; }
                }
                """.formatted(packageName);
    }

    private void assertOneError(List<String> errors, String location, String reason) {
        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(directory.resolve(location).toString()), errors::toString);
        assertTrue(errors.getFirst().contains(reason), errors::toString);
    }

    /** Compiles a module above others that are already compiled. */
    private List<String> compile(String name, Map<String, String> files, String... lower) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<SourceFile> sources = files.entrySet().stream()
                .map(file -> new SourceFile(directory.resolve(name).resolve(file.getKey()), file.getValue()))
                .toList();
        List<Path> outputs = Stream.of(lower).map(module -> directory.resolve("out").resolve(module)).toList();
        return ModuleCompiler.forDevelopment(framework)
                .compile(new SourceModule(name, sources, Set.of()), directory.resolve("out").resolve(name), outputs)
                .errors();
    }
}
