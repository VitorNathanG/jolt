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
import jolt.library.LibraryBuilder;
import jolt.library.LibraryBuilder.Library;
import jolt.source.ModuleFiles;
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
            private interface Hidden {}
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

    @Test
    void moduleWithoutTypesHasABootstrap() throws URISyntaxException {
        Path output = directory.resolve("out");

        assertEquals(List.of(), compile("// no type yet", output));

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
            "java.util.List         | an injected generic interface needs type arguments",
            "java.util.List<? extends Runnable> | a type argument of an injected interface must not be a wildcard",
            "java.util.List<String> | the element type of an injected list must be an interface",
            "java.util.List<Closed> | a sealed interface cannot be injected",
            "Hidden                 | an injected interface must be accessible",
            "java.util.Comparator<Hidden> | an injected interface must be accessible",
            "java.util.Optional     | an injected generic class needs type arguments",
            "Class<?>               | a type argument of an injected class must not be a wildcard",
            "java.util.Optional<V>  | an injected class must not contain unresolved type variables",
            "java.util.Optional<Hidden> | an injected class must be accessible",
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
        String parameters = "@jolt.api.Direct Closed closed, @jolt.api.Direct Finalized finalized";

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

    /** The class is generated later. Jolt does not judge a module that the compiler rejects. */
    @Test
    void sourceCannotNameTheGeneratedClass() throws URISyntaxException {
        List<String> errors = compile("package state;\n@jolt.api.Service public class Store {"
                + " public Store(JoltModuleBootstrap missing) {} }", directory.resolve("out"));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(source() + ":2:"), errors::toString);
        assertTrue(errors.getFirst().contains("cannot find symbol"), errors::toString);
    }

    /** An expression this deep overflows the stack of the parser, which javac does not report as a diagnostic. */
    @Test
    void failureWithoutDiagnosticsIsAnError() throws Exception {
        String nested = "(".repeat(20_000) + "1" + ")".repeat(20_000);
        var errors = new FutureTask<>(() -> compile("package state;\nclass Store { int value = " + nested + "; }",
                directory.resolve("out")));
        new Thread(null, errors, "small stack", 512 * 1024).start();

        assertEquals(List.of("compile error [state] javac failed without reporting an error"), errors.get());
    }

    /**
     * The compiler writes both packages to the directory of {@code State} without an error. Classes with the same name
     * overwrite each other there, and the last one belongs to the file.
     */
    @ParameterizedTest
    @ValueSource(strings = {"Store", "Page"})
    void classWithoutItsOwnFileIsAnError(String other) throws Exception {
        Files.createFile(directory.resolve("case"));
        assumeTrue(Files.exists(directory.resolve("CASE")), "the file system distinguishes case");

        List<String> errors = compile(directory.resolve("out"),
                new SourceFile(directory.resolve("state/a/Store.java"), "package base.State; public class Store {}"),
                new SourceFile(directory.resolve("state/b/" + other + ".java"),
                        "package base.state; public class " + other + " {}"));

        assertEquals(List.of("compile error [state] base.state." + other + " has no class file with its name, because the file system"
                + " ignores case — packages and classes must not differ only in case"), errors);
    }

    /** Every class of the package is in the directory of {@code state}, so none can be found by its name. */
    @Test
    void onlyTheNamesAreReportedForClassesInAPackageThatDiffersInCase() throws Exception {
        Files.createFile(directory.resolve("case"));
        assumeTrue(Files.exists(directory.resolve("CASE")), "the file system distinguishes case");

        List<String> errors = compile(directory.resolve("out"),
                new SourceFile(directory.resolve("state/a/First.java"), "package base.state; class First {}"),
                new SourceFile(directory.resolve("state/b/Store.java"), "package base.State;\nclass Base {}\nclass Other {}\n"
                        + "@jolt.api.Service public class Store extends Base { public Store(Other other) {} }"));

        assertEquals(List.of("base.State.Base", "base.State.Other", "base.State.Store"), errors.stream()
                .map(error -> error.replaceAll("compile error \\[state] (\\S+) has no class file with its name.*", "$1"))
                .toList());
    }

    @Test
    void missingClassOfALibraryIsNamedWithItsUser() throws Exception {
        Library library = new LibraryBuilder(directory, "base")
                .source("base/Outer.java", "package base; public class Outer { public interface Inner {} }")
                .source("base/Api.java", "package base; public interface Api extends Outer.Inner {}")
                .without("base/Outer.class").install(directory.resolve("libraries"));

        List<String> errors = compile(directory.resolve("out"), List.of(library.jar()), new SourceFile(source(),
                "package state; @jolt.api.Service public class Store { public Store(base.Api api) {} }"));

        assertEquals(List.of("compile error [state] error: cannot find the class base.Outer, which base.Outer$Inner needs"), errors);
    }

    @Test
    void missingClassInAMethodOfAnInjectedInterfaceNeedsDirect() throws Exception {
        Library library = new LibraryBuilder(directory, "base")
                .source("base/Gone.java", "package base; public class Gone {}")
                .source("base/Api.java", "package base; public interface Api { Gone find(); }")
                .without("base/Gone.class").install(directory.resolve("libraries"));
        String source = "package state; @jolt.api.Service public class Store { public Store(%sbase.Api api) {} }";

        List<String> errors = compile(directory.resolve("out"), List.of(library.jar()), new SourceFile(source(), source.formatted("")));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("Store.java:1: error: cannot find the class base.Gone, which base.Api needs; add its library or use @Direct"),
                errors::toString);
        assertEquals(List.of(), compile(directory.resolve("direct"), List.of(library.jar()),
                new SourceFile(source(), source.formatted("@jolt.api.Direct "))));
    }

    @Test
    void typeOfALibraryCanUseAModuleOfTheJdkThatTheModuleDoesNotRequire() throws Exception {
        Library library = new LibraryBuilder(directory, "base").source("base/Wrapper.java", """
                package base;
                public class Wrapper implements java.sql.Wrapper {
                    public <T> T unwrap(Class<T> type) { return null; }
                    public boolean isWrapperFor(Class<?> type) { return false; }
                    public String name() { return ""; }
                }
                """).install(directory.resolve("libraries"));

        assertEquals(List.of(), compile(directory.resolve("out"), List.of(library.jar()),
                new SourceFile(ModuleFiles.source(directory, "state/module-info.java"), "module state { requires jolt; }"),
                new SourceFile(source(), "package state; public class Store { String name = new base.Wrapper().name(); }")));
    }

    private List<String> compile(String text, Path output) throws URISyntaxException {
        return compile(output, new SourceFile(source(), text));
    }

    private static List<String> compile(Path output, SourceFile... sources) throws URISyntaxException {
        return compile(output, List.of(), sources);
    }

    private static List<String> compile(Path output, List<Path> libraries, SourceFile... sources) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        SourceModule module = ModuleFiles.module("state", List.of(sources), Set.of());
        return ModuleCompiler.forDevelopment(framework, libraries).compile(module, output, List.of()).errors();
    }

    private Path source() { return ModuleFiles.source(directory, "state/Store.java"); }
}
