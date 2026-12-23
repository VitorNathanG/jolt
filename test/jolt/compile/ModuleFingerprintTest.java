package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import jolt.runtime.Agent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ModuleFingerprintTest {
    /**
     * The constructor and static initializer of Sample choose between two types that only a module class loader can
     * resolve. Methods come before the constructor because javac numbers constants in source order.
     */
    private static final String BASE = """
            package sample;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;
            import java.util.List;

            @Marker("class1")
            public class Sample extends FirstBase {
                public static final String PUBLIC = "public1";
                static final String PACKAGE = "package1";
                private static final String USED_BY_METHOD = "usedByMethod1";
                private static final String USED_BY_CONSTRUCTOR = "usedByConstructor1";
                static String fromStatic = "static1";
                static Object chosenByClass;
                @Marker("field1") String fromField = "initializer1";
                Runnable lambdaInField = () -> System.out.println("fieldLambda1");
                Object chosenByObject;

                String body() { return "body1"; }
                String constant() { return USED_BY_METHOD; }
                Runnable lambdaInMethod() { return () -> System.out.println("methodLambda1"); }
                void members() { new Loud(); new Quiet(); }
                int number() { return 1; }
                List<String> generic() { return null; }
                void checked() {}
                @Marker("method1") void annotated(@Marker("parameter1") int parameter) {}

                public Sample() {
                    int local = 1;
                    System.out.println("constructor1" + USED_BY_CONSTRUCTOR + local);
                    chosenByObject = fromField.isEmpty() ? new Loud() : new Quiet();
                }
                static {
                    chosenByClass = fromStatic.isEmpty() ? new Loud() : new Quiet();
                }

                interface Style {}
                static class Loud implements Style {}
                static class Quiet implements Style {}
            }

            class FirstBase {}
            class SecondBase {}
            class Removable {}
            class WithoutMembers { Object value() { return "plain1"; } }
            interface Constants { String VALUE = "interface1"; }
            enum Level { LOW(1); Level(int value) {} }
            sealed interface Shape permits Circle, Square {}
            final class Circle implements Shape {}
            final class Square implements Shape {}
            record Point(@Component("component1") int x) {}
            @Retention(RetentionPolicy.RUNTIME) @interface Marker { String value() default "default1"; }
            @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.RECORD_COMPONENT) @interface Component { String value(); }
            """;

    private record Edit(String description, String before, String after) {
        String source() {
            assertEquals(2, BASE.split(Pattern.quote(before), -1).length, "edit must match once");
            return BASE.replace(before, after);
        }

        @Override public String toString() { return description; }
    }

    static Stream<Edit> compatibleEdits() {
        String manyConstants = IntStream.range(0, 300).mapToObj(i -> "System.out.println(\"text" + i + "\");")
                .collect(Collectors.joining());
        return Stream.of(
                new Edit("method body", "body1", "body2"),
                new Edit("private constant used by a method", "usedByMethod1", "usedByMethod2"),
                new Edit("lambda body in a method", "methodLambda1", "methodLambda2"),
                new Edit("lambda body in a field initializer", "fieldLambda1", "fieldLambda2"),
                new Edit("local renamed in a constructor", "int local = 1;\n        System.out.println(\"constructor1\" + USED_BY_CONSTRUCTOR + local);",
                        "int renamed = 1;\n        System.out.println(\"constructor1\" + USED_BY_CONSTRUCTOR + renamed);"),
                new Edit("blank lines before a constructor", "    public Sample()", "\n\n    public Sample()"),
                new Edit("blank lines before a static initializer", "    static {", "\n\n    static {"),
                new Edit("member types used in another order", "new Loud(); new Quiet();", "new Quiet(); new Loud();"),
                new Edit("body with more than 256 constants", "return \"body1\";", manyConstants + "return \"body1\";"),
                new Edit("first use of a nested type", "return \"plain1\";", "return java.util.Map.entry(1, 2).getKey();"),
                new Edit("first string concatenation", "return \"plain1\";", "return \"plain\" + hashCode();"));
    }

    static Stream<Edit> incompatibleEdits() {
        return Stream.of(
                new Edit("public constant", "public1", "public2"),
                new Edit("package-private constant", "package1", "package2"),
                new Edit("interface constant", "interface1", "interface2"),
                new Edit("private constant used by a constructor", "usedByConstructor1", "usedByConstructor2"),
                new Edit("private constant becomes a computed value", "\"usedByMethod1\"", "String.valueOf(1)"),
                new Edit("static field initializer", "static1", "static2"),
                new Edit("instance field initializer", "initializer1", "initializer2"),
                new Edit("constructor body", "constructor1", "constructor2"),
                new Edit("type chosen by a constructor", "fromField.isEmpty() ? new Loud() : new Quiet()",
                        "fromField.isEmpty() ? new Loud() : new Loud()"),
                new Edit("enum constant argument", "LOW(1)", "LOW(2)"),
                new Edit("return type", "int number()", "long number()"),
                new Edit("generic signature", "List<String> generic()", "List<Integer> generic()"),
                new Edit("throws clause", "void checked() {}", "void checked() throws Exception {}"),
                new Edit("class annotation", "class1", "class2"),
                new Edit("field annotation", "field1", "field2"),
                new Edit("method annotation", "method1", "method2"),
                new Edit("parameter annotation", "parameter1", "parameter2"),
                new Edit("record component annotation", "component1", "component2"),
                new Edit("annotation default", "default1", "default2"),
                new Edit("order of permitted subclasses", "permits Circle, Square", "permits Square, Circle"),
                new Edit("nested type access", "interface Style", "private interface Style"),
                new Edit("superclass", "extends FirstBase", "extends SecondBase"),
                new Edit("added interface", "extends FirstBase", "extends FirstBase implements Cloneable"),
                new Edit("added method", "void checked() {}", "void checked() {} private void added() {}"),
                new Edit("added lambda", "return \"body1\";", "Runnable added = () -> {}; return \"body1\";"),
                new Edit("first assertion", "return \"plain1\";", "assert hashCode() != 0; return \"plain1\";"),
                new Edit("added class", "class Removable {}", "class Removable {} class Added {}"),
                new Edit("removed class", "class Removable {}", ""));
    }

    @TempDir
    private static Path directory;
    private static Path base;

    @BeforeAll
    static void compileBase() throws IOException {
        base = compile(BASE);
    }

    @Test
    void compilingTheSameSourceAgainKeepsTheFingerprint() throws IOException {
        assertEquals(ModuleFingerprint.of(base), ModuleFingerprint.of(compile(BASE)));
    }

    @ParameterizedTest
    @MethodSource("compatibleEdits")
    void compatibleEditKeepsTheFingerprintAndIsAcceptedByTheJvm(Edit edit) throws Exception {
        Path after = compile(edit.source());

        assertEquals(ModuleFingerprint.of(base), ModuleFingerprint.of(after));

        var loader = new OutputLoader(base);
        List<ClassDefinition> definitions = new ArrayList<>();
        for (Path classFile : CompiledClasses.under(after))
            definitions.add(new ClassDefinition(loader.loadClass(CompiledClasses.binaryName(after, classFile)),
                    Files.readAllBytes(classFile)));
        Agent.redefine(definitions);
    }

    @ParameterizedTest
    @MethodSource("incompatibleEdits")
    void incompatibleEditChangesTheFingerprint(Edit edit) throws IOException {
        assertNotEquals(ModuleFingerprint.of(base), ModuleFingerprint.of(compile(edit.source())));
    }

    /** Compiles with local variable tables, which javac omits by default. */
    private static Path compile(String source) throws IOException {
        Path output = Files.createTempDirectory(directory, "classes");
        Path file = Files.writeString(Files.createTempDirectory(directory, "source").resolve("Sample.java"), source);
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            assertTrue(compiler.getTask(null, files, null, List.of("-g", "-proc:none", "-d", output.toString()), null,
                    files.getJavaFileObjects(file)).call());
        }
        return output;
    }

    private static final class OutputLoader extends ClassLoader {
        private final Path output;

        OutputLoader(Path output) {
            super(null);
            this.output = output;
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            try {
                byte[] bytes = Files.readAllBytes(output.resolve(name.replace('.', '/') + ".class"));
                return defineClass(name, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }
}
