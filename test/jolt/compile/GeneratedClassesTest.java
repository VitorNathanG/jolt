package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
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

    @Test
    void referenceForwardsEachNameAndDescriptorOnce() throws Exception {
        assertEquals(List.of(), compile(Form.DEVELOPMENT, "out", """
                package web;
                @jolt.api.Service public class Web {
                    interface Base<T> { Object same(); void put(T value); String toString(); }
                    public interface Port<T> extends Base<T> {
                        String same();
                        boolean equals(Object other);
                        int hashCode();
                        default long add(long first, int second) { return first + second; }
                        private void hidden() {}
                        static void helper() {}
                    }
                    public Web(Port<java.util.List<String>> port) {}
                }
                """));

        ClassModel reference = ClassFile.of().parse(directory.resolve("out/web/JoltModuleBootstrap$JoltReference0.class"));

        assertEquals(List.of("add(JI)J", "put(Ljava/lang/Object;)V", "same()Ljava/lang/Object;",
                        "same()Ljava/lang/String;", "toString()Ljava/lang/String;"),
                reference.methods().stream()
                        .map(method -> method.methodName().stringValue() + method.methodType().stringValue())
                        .filter(method -> !method.startsWith("<init>")).toList());
        assertEquals("Ljava/lang/Object;Lweb/Web$Port<Ljava/util/List<Ljava/lang/String;>;>;",
                reference.findAttribute(Attributes.signature()).orElseThrow().signature().stringValue());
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
                    + " | Jolt beans must be accessible from the generated module bootstrap",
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
    void reservedNameCanBeUsedInOtherPackages() throws Exception {
        assertEquals(List.of(), compile(Form.DEVELOPMENT, "out", "package web.pages; class JoltModuleBootstrap {}"));
    }

    @Test
    void classWithTheNameOfAGeneratedOneInAnotherCaseIsAnError() throws Exception {
        Files.createFile(directory.resolve("case"));
        assumeTrue(Files.exists(directory.resolve("CASE")), "the file system distinguishes case");

        List<String> errors = compile(Form.DEVELOPMENT, "out", "package web; class joltmodulebootstrap {}");

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("web.JoltModuleBootstrap has no class file with its name"), errors::toString);
    }

    /** Class files name every type with its package, unlike sources, in which this type hides the package. */
    @ParameterizedTest
    @EnumSource(Form.class)
    void typeCanHaveTheNameOfAPackage(Form form) throws Exception {
        assertEquals(List.of(), compile(form, "out",
                "package web;\n@jolt.api.Service public class Web { public Web(Runnable task) {} }\nclass java {}"));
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
        SourceModule module = new SourceModule("web",
                List.of(new SourceFile(directory.resolve("web/Web.java"), source)), Set.of());
        return form.compiler().compile(module, directory.resolve(output), List.of()).errors();
    }
}
