package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import jolt.library.LibraryBuilder;
import jolt.model.Dependency;
import jolt.model.ObjectModel;
import jolt.source.ModuleFiles;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Which methods can open a resource, and what the model has about them. */
class ProvidesMethodTest {
    private static final String RESULT = "the result of a @Provides method must be a public class or interface of the JDK or a"
            + " library, or a jolt.cache.Cache; an object of an application class would keep the classloader of its module";
    private static final String LIST = "the result of a @Provides method must not be a List, because a List parameter receives all"
            + " implementations";
    private static final String ARGUMENTS = "a generic result of a @Provides method needs type arguments that are not wildcards";
    private static final String ACCESS = "the type arguments of a @Provides method must be accessible from the generated"
            + " classes in the package web";
    private static final String PARAMETER = "a parameter of a @Provides method must be a record with @Config; a resource cannot use"
            + " other objects";

    @TempDir
    private Path directory;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "static Timer open() { return null; }                | a @Provides method must be public and static",
            "public Timer open() { return null; }                | a @Provides method must be public and static",
            "public static <T> Timer open() { return null; }     | a @Provides method must not have type parameters"})
    void invalidMethodIsOneError(String method, String reason) throws URISyntaxException {
        assertOneError("@Provides\n" + method, 8, reason);
    }

    @Test
    void classOfTheMethodMustBeAccessible() throws URISyntaxException {
        assertOneError("private static class Outer {\n@Provides public static Timer open() { return null; } }", 8,
                "the class of a @Provides method must be accessible from the generated classes in the package web");
    }

    @Test
    void secondMethodWithTheSameNameIsTheError() throws URISyntaxException {
        assertOneError("@Provides public static Timer open() { return null; }\n"
                        + "@Provides public static Random open(Settings settings) { return null; }", 8,
                "a class cannot have two @Provides methods with the same name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"void", "int", "String[]", "Settings", "Port", "jolt.web.BodyCodec"})
    void unusableResultTypeIsOneError(String type) throws URISyntaxException {
        assertOneError("@Provides\npublic static " + type + " open() { throw null; }", 8, RESULT);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "List<String>            | " + LIST,
            "List                    | " + LIST,
            "Map                     | " + ARGUMENTS,
            "jolt.cache.Cache        | " + ARGUMENTS,
            "jolt.cache.Cache<String, ?> | " + ARGUMENTS,
            "Map<String, ?>          | " + ARGUMENTS,
            "Map<?, Hidden>          | " + ARGUMENTS,
            "Map<String, Hidden>     | " + ACCESS,
            "Map<String, Set<Hidden[]>> | " + ACCESS})
    void unusableGenericResultIsOneError(String type, String reason) throws URISyntaxException {
        assertOneError("private static class Hidden {}\n@Provides\npublic static " + type + " open() { throw null; }", 9, reason);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ArrayList<String>              | false | java.util.ArrayList<java.lang.String>",
            "Map.Entry<String, String>      | false | java.util.Map$Entry<java.lang.String, java.lang.String>",
            "Map<String, jolt.web.HttpResponse<byte[]>> | false | java.util.Map<java.lang.String,"
                    + " jolt.web.HttpResponse<byte[]>>",
            "Map<Class<?>, List>            | false | java.util.Map<java.lang.Class<?>, java.util.List>",
            "Map<Plain, String>             | true  | java.util.Map<web.Web$Plain, java.lang.String>",
            "Map<String, Plain[]>           | true  | java.util.Map<java.lang.String, web.Web$Plain[]>",
            "Map<String, List<Plain>>       | true  | java.util.Map<java.lang.String, java.util.List<web.Web$Plain>>",
            "Set<Class<? extends Plain>>    | true  | java.util.Set<java.lang.Class<? extends web.Web$Plain>>",
            "Set<Comparator<? super Plain>> | true  | java.util.Set<java.util.Comparator<? super web.Web$Plain>>"})
    void typeArgumentsNameTheModulesOfTheirClasses(String type, boolean application, String text) throws URISyntaxException {
        ModuleCompiler.CompilationResult result = compile("@Provides public static " + type + " open() { return null; }");

        assertEquals(List.of(), result.errors());
        ObjectModel.Resource resource = (ObjectModel.Resource) result.model().orElseThrow().objects().stream()
                .filter(object -> object.name().equals("web.Web#open")).findFirst().orElseThrow().kind();
        assertEquals(text, resource.type());
        assertEquals(application ? Set.of("web") : Set.of(), resource.argumentModules());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "base.Pool.Entry  | base.Pool$Entry",
            "base.Box<String> | base.Box<java.lang.String>",
            "jolt.cache.Cache<String, base.Pool> | jolt.cache.Cache<java.lang.String, base.Pool>"})
    void constructorReceivesATypeOfALibraryOrACache(String type, String text) throws Exception {
        ModuleCompiler.CompilationResult result = compileWithLibrary(type, type);

        assertEquals(List.of(), result.errors());
        List<ObjectModel> objects = result.model().orElseThrow().objects();
        assertEquals(List.of("web.Web$Settings", "web.Web$User#open", "web.Web$User"),
                objects.stream().map(ObjectModel::name).toList());
        assertEquals(text, ((ObjectModel.Resource) objects.get(1).kind()).type());
        assertEquals(List.of(text), objects.get(2).dependencies().stream().map(Dependency::type).toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "base.Box<String>  | base.Box  | an injected generic class needs type arguments",
            "base.Pool.Guarded | base.Pool | " + RESULT})
    void unusableTypeOfALibraryIsOneError(String result, String parameter, String reason) throws Exception {
        List<String> errors = compileWithLibrary(result, parameter).errors();

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains(": error: " + reason + "\n"), errors::toString);
    }

    /** The class with the method extends one of the library, so that it can name a protected type. */
    private ModuleCompiler.CompilationResult compileWithLibrary(String result, String parameter) throws Exception {
        Path library = new LibraryBuilder(directory, "base")
                .source("base/Pool.java", "package base; public class Pool { public static class Entry {}\n"
                        + "protected static class Guarded {} }")
                .source("base/Box.java", "package base; public class Box<T> {}").install(directory.resolve("libraries")).jar();
        return compile("@Service public static class User extends base.Pool { public User(" + parameter
                + " needed) {}\n@Provides public static " + result + " open() { return null; } }", List.of(library));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "int size               | " + PARAMETER,
            "Timer timer            | " + PARAMETER,
            "Plain plain            | " + PARAMETER,
            "@Direct Settings all   | @Direct cannot be used on a parameter of a @Provides method"})
    void invalidParameterIsOneError(String parameter, String reason) throws URISyntaxException {
        assertOneError("@Provides public static Timer open(Settings settings,\n" + parameter + ") { return null; }", 8, reason);
    }

    @Test
    void validMethodsAreObjectsBetweenTheRecordsAndTheServices() throws URISyntaxException {
        ModuleCompiler.CompilationResult result = compile("""
                @Service public static class A { public A(Timer timer) {} }
                @Provides public static Timer second(Settings settings) throws java.io.IOException { return null; }
                @Provides public static Runnable first() { return null; }
                public static Timer second() { return null; }
                public interface Inner { @Provides static Random random() { return null; } }
                void run() { class Local { @Provides static int ignored() { return 1; } } }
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
        return compile(declaration, List.of());
    }

    private ModuleCompiler.CompilationResult compile(String declaration, List<Path> libraries) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String source = "package web;\nimport java.util.*;\nimport jolt.api.*;\npublic class Web { public enum Mode { ONE }\n"
                + "public interface Port {} public record Plain(int x) {}\n"
                + "@Config(\"a\") public record Settings(Mode mode, Optional<Mode> other) {}\n" + declaration + "\n}";
        SourceModule module = ModuleFiles.module("web",
                List.of(new SourceFile(directory.resolve("web/Web.java"), source)), Set.of());
        return ModuleCompiler.forDevelopment(framework, libraries).compile(module, directory.resolve("out"), List.of());
    }
}
