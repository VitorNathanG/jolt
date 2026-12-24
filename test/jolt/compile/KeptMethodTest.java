package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import jolt.model.Dependency;
import jolt.model.ObjectModel;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Which methods can open a resource, and what the model has about them. */
class KeptMethodTest {
    private static final String RESULT = "the result of a @Kept method must be a public class or interface of the JDK without"
            + " type parameters; an object of an application class would keep the classloader of its module";
    private static final String PARAMETER = "a parameter of a @Kept method must be a record with @Config; a resource cannot use"
            + " other objects";

    @TempDir
    private Path directory;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "static Timer open() { return null; }                | a @Kept method must be public and static",
            "public Timer open() { return null; }                | a @Kept method must be public and static",
            "public static <T> Timer open() { return null; }     | a @Kept method must not have type parameters"})
    void invalidMethodIsOneError(String method, String reason) throws URISyntaxException {
        assertOneError("@Kept\n" + method, 8, reason);
    }

    @Test
    void classOfTheMethodMustBeAccessible() throws URISyntaxException {
        assertOneError("private static class Outer {\n@Kept public static Timer open() { return null; } }", 8,
                "the class of a @Kept method must be accessible from the generated module bootstrap");
    }

    @Test
    void secondMethodWithTheSameNameIsTheError() throws URISyntaxException {
        assertOneError("@Kept public static Timer open() { return null; }\n"
                        + "@Kept public static Random open(Settings settings) { return null; }", 8,
                "a class cannot have two @Kept methods with the same name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"void", "int", "String[]", "List<String>", "List", "Settings", "Port", "jolt.web.BodyCodec"})
    void resultMustBeAnUngenericTypeOfTheJdk(String type) throws URISyntaxException {
        assertOneError("@Kept\npublic static " + type + " open() { throw null; }", 8, RESULT);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "int size               | " + PARAMETER,
            "Timer timer            | " + PARAMETER,
            "Plain plain            | " + PARAMETER,
            "@Direct Settings all   | @Direct cannot be used on a parameter of a @Kept method"})
    void invalidParameterIsOneError(String parameter, String reason) throws URISyntaxException {
        assertOneError("@Kept public static Timer open(Settings settings,\n" + parameter + ") { return null; }", 8, reason);
    }

    @Test
    void validMethodsAreObjectsBetweenTheRecordsAndTheServices() throws URISyntaxException {
        ModuleCompiler.CompilationResult result = compile("""
                @Service public static class A { public A(Timer timer) {} }
                @Kept public static Timer second(Settings settings) throws java.io.IOException { return null; }
                @Kept public static Runnable first() { return null; }
                public static Timer second() { return null; }
                public interface Inner { @Kept static Random random() { return null; } }
                void run() { class Local { @Kept static int ignored() { return 1; } } }
                """);

        assertEquals(List.of(), result.errors());
        List<ObjectModel> objects = result.model().orElseThrow().objects();
        assertEquals(List.of("web.Web$Settings", "web.Web#second", "web.Web#first", "web.Web$Inner#random", "web.Web$A"),
                objects.stream().map(ObjectModel::name).toList());
        assertEquals(List.of(List.of(), List.of(), List.of("java.lang.Runnable"), List.of(), List.of()),
                objects.stream().map(ObjectModel::interfaces).toList());
        ObjectModel.Resource second = (ObjectModel.Resource) objects.get(1).kind();
        assertEquals("java.util.Timer", second.type());
        assertEquals(List.of("web.Web$Settings"), second.records().stream().map(Dependency::type).toList());
        assertEquals(List.of(new ObjectModel.SourceClass("web", "web.Web"),
                new ObjectModel.SourceClass("web", "web.Web$Settings"),
                new ObjectModel.SourceClass("web", "web.Web$Mode")), second.sources());
    }

    private void assertOneError(String declaration, int line, String reason) throws URISyntaxException {
        List<String> errors = compile(declaration).errors();

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("Web.java:" + line + ": error: " + reason + "\n"), errors::toString);
    }

    /** The declaration starts at line 7. */
    private ModuleCompiler.CompilationResult compile(String declaration) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String source = "package web;\nimport java.util.*;\nimport jolt.api.*;\npublic class Web { public enum Mode { ONE }\n"
                + "public interface Port {} public record Plain(int x) {}\n"
                + "@Config(\"a\") public record Settings(Mode mode, Optional<Mode> other) {}\n" + declaration + "\n}";
        SourceModule module = new SourceModule("web",
                List.of(new SourceFile(directory.resolve("web/Web.java"), source)), Set.of());
        return ModuleCompiler.forDevelopment(framework).compile(module, directory.resolve("out"), List.of());
    }
}
