package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Compiles modules whose files do not exist on disk. */
class ModuleCompilerTest {
    /** Its constructor parameters are on the fourth line. */
    private static final String STORE = """
            package state;
            @jolt.api.Service public class Store<V, R extends Runnable> {
            public Store(
            %s) {}
            sealed interface Closed permits Only {}
            record Only() implements Closed {}
            interface Finalized { void finalize(); }
            interface Cloned { Object clone() throws Exception; }
            interface Sink<T> { void put(T value); }
            interface TextSink { void put(String value); }
            interface ObjectSink { void put(Object value); }
            interface Inherited extends Sink<String>, TextSink {}
            interface Mixed<T> extends Sink<T>, ObjectSink {}
            interface Overloaded<T> { void put(T value); void put(String value); }
            interface Erased<T> { void put(T value); void put(java.util.List<Integer> value); }
            interface Bounded<T> { <S extends T> void use(S item); }
            private interface Hidden {}
            interface HiddenResult { Hidden use(); }
            interface HiddenBound { <T extends Hidden> void use(); }
            }
            """;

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

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Closed                 | a sealed interface cannot be injected",
            "java.util.Comparator   | an injected generic interface needs type arguments",
            "java.util.Comparator<?> | a type argument of an injected interface must not be a wildcard",
            "java.util.Comparator<V> | an injected interface must not contain unresolved type variables",
            "R                      | an injected interface must not be a type variable",
            "Finalized              | an interface that declares finalize() cannot be injected",
            "Cloned                 | clone() of an injected interface can only throw CloneNotSupportedException",
            "Overloaded<String>     | the type arguments make overloads of put conflict",
            "Inherited              | the type arguments make overloads of put conflict",
            "Mixed<String>          | the type arguments make overloads of put conflict",
            "Erased<java.util.List<String>> | the type arguments make overloads of put conflict",
            "Bounded<String[]>      | the type arguments make an array the bound of a type variable of use",
            "java.util.List         | an injected generic interface needs type arguments",
            "java.util.List<? extends Runnable> | a type argument of an injected interface must not be a wildcard",
            "java.util.List<String> | the element type of an injected list must be an interface",
            "java.util.List<Closed> | a sealed interface cannot be injected",
            "Hidden                 | an injected interface must be accessible",
            "java.util.Comparator<Hidden> | an injected interface must be accessible",
            "HiddenResult           | the types of use must be accessible",
            "HiddenBound            | the types of use must be accessible",
            "@jolt.api.Direct String | @Direct needs an interface",
            "@jolt.api.Direct int   | @Direct needs an interface",
            "@jolt.api.Direct V     | @Direct needs an interface",
            "@jolt.api.Direct java.util.List<Runnable> | @Direct cannot be used on a list",
            "@jolt.api.Direct java.util.List | @Direct cannot be used on a list",
            "@jolt.api.Direct java.util.Comparator | an injected generic interface needs type arguments",
            "@jolt.api.Direct java.util.Comparator<?> | a type argument of an injected interface must not be a wildcard",
            "@jolt.api.Direct java.util.Comparator<V> | an injected interface must not contain unresolved type variables",
            "@jolt.api.Direct R     | an injected interface must not be a type variable",
            "@jolt.api.Direct Hidden | an injected interface must be accessible"})
    void impossibleParameterIsAnError(String type, String reason) throws URISyntaxException {
        List<String> errors = compile(STORE.formatted(type + " parameter"), directory.resolve("out"));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(source() + ":4:"), errors::toString);
        assertTrue(errors.getFirst().contains(reason), errors::toString);
    }

    @Test
    void interfaceWithoutPossibleReferenceCanBeDirect() throws URISyntaxException {
        String parameters = "@jolt.api.Direct Closed closed, @jolt.api.Direct Finalized finalized,"
                + " @jolt.api.Direct Overloaded<String> overloaded, @jolt.api.Direct HiddenResult hidden";

        assertEquals(List.of(), compile(STORE.formatted(parameters), directory.resolve("out")));
    }

    @Test
    void serviceThatImplementsARouteSourceIsAnError() throws URISyntaxException {
        List<String> errors = compile("""
                package state;
                @jolt.api.Service public class Store extends Base {}
                class Base implements jolt.web.spi.RouteSource {
                    public String module() { return "state"; }
                    public void register(jolt.web.spi.RouteRegistry routes) {}
                }
                """, directory.resolve("out"));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(source() + ":2:"), errors::toString);
        assertTrue(errors.getFirst().contains("cannot implement jolt.web.spi.RouteSource"), errors::toString);
    }

    /** Generated code would repeat the error, or define the missing type and leave out the class that needs it. */
    @ParameterizedTest
    @ValueSource(strings = {"JoltModuleBootstrap", "Missing", "java.util.Comparator<Missing>", "java.util.List<? extends Missing[]>"})
    void unresolvedParameterIsReportedOnce(String type) throws URISyntaxException {
        List<String> errors = compile("package state;\n@jolt.api.Service public class Store { public Store("
                + type + " missing) {} }", directory.resolve("out"));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(source() + ":2:"), errors::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Missing use();", "void use(java.util.List<Missing[]> values);",
            "<T extends Missing> void use();", "void use() throws Missing;"})
    void unresolvedTypeInAnInjectedInterfaceIsReportedOnce(String method) throws URISyntaxException {
        List<String> errors = compile("package state;\n@jolt.api.Service public class Store { public interface Port { "
                + method + " } public Store(Port port) {} }", directory.resolve("out"));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(source() + ":2:"), errors::toString);
    }

    /**
     * Expressions this deep overflow the stack, which javac does not report as a diagnostic: the first in its parser, and
     * the second in the search for the parameter behind it.
     */
    @ParameterizedTest
    @CsvSource({"(, ), ''", "'', +1, '@jolt.api.Service public'"})
    void failureWithoutDiagnosticsIsAnError(String before, String after, String modifiers) throws Exception {
        String nested = before.repeat(20_000) + "1" + after.repeat(20_000);
        var errors = new FutureTask<>(() -> compile("package state;\n" + modifiers + " class Store { int value = " + nested
                + "; public Store(Runnable task) {} }", directory.resolve("out")));
        new Thread(null, errors, "small stack", 512 * 1024).start();

        assertEquals(List.of("compile error [state] javac failed without reporting an error"), errors.get());
    }

    /**
     * The compiler writes both packages to the directory of {@code state} without an error. Classes with the same name
     * overwrite each other there, and the last one belongs to the file.
     */
    @ParameterizedTest
    @ValueSource(strings = {"Store", "Page"})
    void classWithoutItsOwnFileIsAnError(String other) throws Exception {
        Files.createFile(directory.resolve("case"));
        assumeTrue(Files.exists(directory.resolve("CASE")), "the file system distinguishes case");

        List<String> errors = compile(directory.resolve("out"),
                new SourceFile(directory.resolve("state/a/Store.java"), "package State; public class Store {}"),
                new SourceFile(directory.resolve("state/b/" + other + ".java"),
                        "package state; public class " + other + " {}"));

        assertEquals(List.of("compile error [state] State.Store has no class file with its name, because the file system"
                + " ignores case — packages and classes must not differ only in case"), errors);
    }

    private List<String> compile(String text, Path output) throws URISyntaxException {
        return compile(source(), text, output);
    }

    private static List<String> compile(Path source, String text, Path output) throws URISyntaxException {
        return compile(output, new SourceFile(source, text));
    }

    private static List<String> compile(Path output, SourceFile... sources) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        SourceModule module = new SourceModule("state", List.of(sources), Set.of());
        return ModuleCompiler.forDevelopment(framework).compile(module, output, List.of()).errors();
    }

    private Path source() { return directory.resolve("state/Store.java"); }
}
