package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jolt.model.ModuleModel;
import jolt.source.ModuleFiles;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The class files that Jolt adds to a module, and the names and classes for which it cannot add any. */
class GeneratedClassesTest {
    private enum Form {
        DEVELOPMENT, RELEASE;

        ModuleCompiler compiler() throws URISyntaxException {
            Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return this == DEVELOPMENT ? ModuleCompiler.forDevelopment(framework, List.of()) : ModuleCompiler.forRelease(framework, List.of());
        }
    }

    @TempDir
    private Path directory;

    /** A class in another file cannot implement these. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Port       | Port { Hidden use(); }                        | use of an injected interface uses web.Web.Hidden, which must be accessible from
            Port       | Port { void use(Hidden[] items); }            | use of an injected interface uses web.Web.Hidden, which must be accessible from
            Port       | Port { <T extends Hidden> void use(T item); } | use of an injected interface uses web.Web.Hidden, which must be accessible from
            Port       | Port { <T extends Runnable & Hidden> void use(T item); } | use of an injected interface has a type variable whose bounds must be accessible
            Port       | Port { Object clone() throws Exception; }     | clone of an injected interface declares a checked exception other than CloneNotSupportedException
            Port       | Port extends Both<List<String>> {}            | put of an injected interface has two declarations that its type arguments make equal
            Port       | Port extends Lower<List<String>> {}           | put of an injected interface has two declarations that its type arguments make equal
            Port<Long> | Port<I extends Number & Comparable<I>> extends HasId<I> { I id(); } | id of an injected interface has no declaration whose result fits all others
            """)
    void interfaceThatNoSourceCanImplementNeedsDirect(String type, String declaration, String error) throws Exception {
        String source = """
                package web;
                import java.util.List;
                @jolt.api.Service public class Web {
                    private interface Hidden {} interface Upper<T> { void put(T item); }
                    interface Both<T> { void put(T item); void put(List<Integer> items); }
                    interface Middle<T> extends Upper<T> { void put(List<Integer> items); }
                    interface Lower<T> extends Middle<T> {}
                    interface HasId<I extends Comparable<I>> { I id(); }
                    interface %s
                    public Web(%s%s port) {}
                }
                """;

        List<String> errors = compile(Form.DEVELOPMENT, "out", source.formatted(declaration, "", type));

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("Web.java:10: error: the method " + error), errors::toString);
        assertEquals(List.of(), compile(Form.DEVELOPMENT, "direct", source.formatted(declaration, "@jolt.api.Direct ", type)));
    }

    /** People can read what runs. The directory cannot be a package, so that no class of an application is in it. */
    @ParameterizedTest
    @EnumSource(Form.class)
    void sourceIsBesideTheClassesThatAreCompiledFromIt(Form form) throws Exception {
        assertEquals(List.of(), compile(form, "out",
                "package web;\n@jolt.api.Service public class Web { public Web(jolt.json.JsonCodec<String> texts) {} }"));

        Path output = directory.resolve("out");
        Path source = ModuleCompiler.sourceIn(output).resolve("web/JoltModuleBootstrap.java");
        assertTrue(Files.readString(source).contains("return new Web(JoltJson0.INSTANCE);"));
        assertTrue(Files.isRegularFile(output.resolve("web/JoltModuleBootstrap$JoltJson0.class")));
        try (var files = Files.list(output)) {
            assertEquals(Set.of("jolt-generated-source", "module-info.class", "web"),
                    files.map(file -> file.getFileName().toString()).collect(Collectors.toSet()));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "return 1 | return 2 | true",
            "int size | long size | false",
            "set(String text) | set(Integer text) | false"})
    void earlierClassesAreUsedOnlyIfTheCompilerWouldSeeTheSame(String before, String after, boolean used) throws Exception {
        String source = """
                package web;
                @jolt.api.Service public class Web {
                    public int size() { return 1; }
                    public Web() {}
                    void set(String text) {}
                }
                """;
        Path file = directory.resolve("Web.java");
        Path earlier = directory.resolve("first");
        assertEquals(List.of(), Form.DEVELOPMENT.compiler().compile(ModuleFiles.module("shop", List.of(new SourceFile(file, source)), Set.of()),
                earlier, List.of()).errors());
        Path generated = earlier.resolve("web/JoltModuleBootstrap.class");
        ModuleFingerprint fingerprint = ModuleFingerprint.of(earlier);
        // Only a copy has this content.
        Files.writeString(generated, "copied");

        assertEquals(List.of(), Form.DEVELOPMENT.compiler().compile(
                ModuleFiles.module("shop", List.of(new SourceFile(file, source.replace(before, after))), Set.of()), directory.resolve("second"),
                List.of(), Optional.of(new CompiledModule(earlier, fingerprint, new ModuleModel("shop", "web", List.of())))).errors());

        assertEquals(used, Files.readString(directory.resolve("second/web/JoltModuleBootstrap.class"), StandardCharsets.ISO_8859_1)
                .equals("copied"));
    }

    @Test
    void equalSourcesGiveEqualClasses() throws Exception {
        String source = """
                package web;
                import jolt.web.*;
                @Controller @Produces(Web.class) public class Web implements BodyCodec {
                    public enum Color { RED }
                    public record Part(Color color, java.util.Optional<java.util.List<Long>> sizes) {}
                    public Web(jolt.json.JsonCodec<java.util.Map<String, Part>> parts, jolt.json.JsonCodec<Color> color) {}
                    @Get("/a") @Get("/b") public HttpResponse<java.util.List<String>> get() { return null; }
                    @Get("/c") public HttpResponse<java.util.Set<String>> other() { return null; }
                    public String mediaType() { return "text/plain"; }
                    public Object decode(byte[] body, String mediaType, java.lang.reflect.Type type) { return null; }
                    public byte[] encode(Object body, String mediaType, java.lang.reflect.Type type) { return null; }
                }
                """;
        assertEquals(List.of(), compile(Form.DEVELOPMENT, "first", source));
        assertEquals(List.of(), compile(Form.DEVELOPMENT, "second", source));

        List<Path> classes = CompiledClasses.withDeclaration(directory.resolve("first"));
        for (String last : List.of("JoltType1", "JoltJson4"))
            assertTrue(classes.stream().anyMatch(file -> file.endsWith("JoltModuleBootstrap$" + last + ".class")), classes::toString);
        for (Path file : classes)
            assertArrayEquals(Files.readAllBytes(file),
                    Files.readAllBytes(directory.resolve("second").resolve(directory.resolve("first").relativize(file))),
                    file::toString);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "class JoltModuleBootstrap {}        | the name JoltModuleBootstrap is reserved for generated classes",
            "class JoltModuleBootstrap$Own {}    | the name JoltModuleBootstrap$Own is reserved for generated classes",
            "public class Web { @jolt.api.Service public class Inner {} }"
                    + " | Jolt beans must not be inner classes; declare the class static",
            "class Web { private static class Hidden { @jolt.api.Service public static class Nested {} } }"
                    + " | Jolt beans must be accessible from the generated classes in the package web",
            "@jolt.api.Service public class Web { public <T extends Thread & AutoCloseable> Web(T thread) {} }"
                    + " | an injected class must satisfy all bounds of its type variable",
            "@jolt.api.Service public class Web { public <U extends Thread & AutoCloseable, T extends U> Web(T thread) {} }"
                    + " | an injected class must satisfy all bounds of its type variable",
            "@jolt.api.Service public class Web<T extends Thread & AutoCloseable, U extends T> {"
                    + " public <T extends Thread> Web(U thread) {} }"
                    + " | an injected class must satisfy all bounds of its type variable",
            "@jolt.api.Service public class Web extends Outer<String>.Mid<Integer> {"
                    + " public Web() { new Outer<String>().super(); } }"
                    + " class Outer<T> { class Base {} class Mid<T> extends Base {} }"
                    + " | the supertypes of web.Outer.Mid name an inner class of a generic one",
            "@jolt.api.Service public class Web extends Outer.Mid<String> {}"
                    + " class Outer<T> { class Base {} static class Mid<T> extends Base { Mid() { new Outer().super(); } } }"
                    + " | the supertypes of web.Outer.Mid name an inner class of a generic one",
            "class First<U> { class Base {} } class Outer<T> extends First<T> { class Mid<T> extends Base {} }"
                    + " @jolt.api.Service public class Web extends Outer<String>.Mid<Integer> {"
                    + " public Web() { new Outer<String>().super(); } }"
                    + " | the supertypes of web.Outer.Mid name an inner class of a generic one"})
    void impossibleClassIsAnError(String source, String reason) throws Exception {
        List<String> errors = compile(Form.DEVELOPMENT, "out", "package web;\n" + source);

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("Web.java:2: error: " + reason), errors::toString);
    }

    /** In the last three, a variable T hides another, but the class file shows which one each use means. */
    @ParameterizedTest
    @ValueSource(strings = {
            "class Web { public <T extends Thread & Runnable> Web(T thread) {} }",
            "class Web<T extends Thread, U extends T> { public <T extends Number> Web(U thread) {} }",
            "class Web<T extends Thread, U extends T> { public <T extends U> Web(T thread) {} }",
            "class Web extends Outer.Nested<String> {} class Outer<T> { static class Nested<T> extends Outer<T> {} }"})
    void clearTypeVariablesCanBeUsed(String type) throws Exception {
        assertEquals(List.of(), compile(Form.DEVELOPMENT, "out", "package web; @jolt.api.Service public " + type));
    }

    @Test
    void nameIsReservedInAMainPackageThatIsNotNamedAfterTheModule() throws Exception {
        List<SourceFile> sources = List.of(new SourceFile(directory.resolve("JoltModuleBootstrap.java"),
                "package com.acme; class JoltModuleBootstrap {}"));

        List<String> errors = Form.DEVELOPMENT.compiler().compile(ModuleFiles.module("web", sources, Set.of()), directory.resolve("out"),
                List.of()).errors();

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("the name JoltModuleBootstrap is reserved for generated classes"), errors::toString);
    }

    @Test
    void reservedNameCanBeUsedInOtherPackages() throws Exception {
        List<SourceFile> sources = List.of(new SourceFile(directory.resolve("Page.java"), "package web; class Page {}"),
                new SourceFile(directory.resolve("JoltModuleBootstrap.java"), "package web.pages; class JoltModuleBootstrap {}"));

        assertEquals(List.of(), Form.DEVELOPMENT.compiler().compile(ModuleFiles.module("web", sources, Set.of()), directory.resolve("out"),
                List.of()).errors());
    }

    @Test
    void classWithTheNameOfAGeneratedOneInAnotherCaseIsAnError() throws Exception {
        Files.createFile(directory.resolve("case"));
        assumeTrue(Files.exists(directory.resolve("CASE")), "the file system distinguishes case");

        List<String> errors = compile(Form.DEVELOPMENT, "out", "package web; class joltmodulebootstrap {}");

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("web.JoltModuleBootstrap has no class file with its name"), errors::toString);
    }

    /**
     * In a source, a type can hide a package or a type of Java, and a variable a package. Of two types with the same name, the
     * generated source can import only one, and its variables settings and routes hide a package of the others.
     */
    @ParameterizedTest
    @EnumSource(Form.class)
    void namesOfTheApplicationDoNotHideOthers(Form form) throws Exception {
        List<SourceFile> sources = Stream.of(
                "package web; class java {}", "package web; class Override {}", "package web; class Object {}", "package web; class List {}",
                "package other; public enum State { ON }", "package settings; public enum State { ON }", "package other; public enum Mode { ON }", "package other; public enum CONSTANTS { ON }", "package other; public enum Kind { ON }", "package routes; public enum Mode { ON }",
                "package web; @jolt.api.Config(\"conf\") public record Conf(other.State first, settings.State second) {}",
                "package web; import java.util.Map; public interface Port { enum Kind { OFF } void set(other.Kind kind); <Web extends Number & Runnable> Web use(Web item, Map<Web, other.State> all); }",
                """
                package web;
                import java.util.List;
                import jolt.web.*;
                @Controller public class Web {
                    public Web(Conf conf, @jolt.api.Direct Runnable task, Port port, jolt.json.JsonCodec<List<other.CONSTANTS>> constants) {}
                    @Get("/") public HttpResponse<List<String>> get(@QueryValue("a") other.Mode a, @QueryValue("b") routes.Mode b) { return null; }
                }
                """).map(this::file).toList();

        assertEquals(List.of(), form.compiler().compile(ModuleFiles.module("web", sources, Set.of()), directory.resolve("out"), List.of())
                .errors());
    }

    /** A public type needs a file with its name. */
    private SourceFile file(String text) {
        Matcher type = Pattern.compile("package (\\w+);.*?(?:class|enum|record|interface) (\\w+)", Pattern.DOTALL).matcher(text);
        assertTrue(type.find());
        return new SourceFile(directory.resolve(type.group(1) + "/" + type.group(2) + ".java"), text);
    }

    /** The virtual machine allows 255 arguments, one of which is the new object. */
    @ParameterizedTest
    @CsvSource({"253, 0", "254, 1"})
    void constructorWithMoreArgumentsThanTheVirtualMachineAllowsIsAnError(int codecs, int expected) throws Exception {
        StringBuilder source = new StringBuilder("""
                package web;
                import jolt.web.*;
                @Controller public class Web {
                    static abstract class Codec implements BodyCodec {
                        public String mediaType() { return "text/plain"; }
                        public Object decode(byte[] body, String mediaType, java.lang.reflect.Type type) { return null; }
                        public byte[] encode(Object body, String mediaType, java.lang.reflect.Type type) { return null; }
                    }
                """);
        for (int index = 0; index < codecs; index++)
            source.append("""
                        @jolt.api.Service public static class Codec%1$d extends Codec {}
                        @Get("/%1$d") @Produces(Codec%1$d.class) public HttpResponse<String> get%1$d() { return null; }
                    """.formatted(index));

        List<String> errors = compile(Form.DEVELOPMENT, "out", source.append("}").toString());

        assertEquals(expected, errors.size(), errors::toString);
        assertTrue(errors.stream().allMatch(error -> error.contains("cannot generate web.JoltModuleBootstrap$JoltRoutes0: ")),
                errors::toString);
    }

    private List<String> compile(Form form, String output, String source) throws URISyntaxException {
        return form.compiler().compile(module(source), directory.resolve(output), List.of()).errors();
    }

    private SourceModule module(String source) {
        return ModuleFiles.module("web", List.of(new SourceFile(directory.resolve("web/Web.java"), source)), Set.of());
    }
}
