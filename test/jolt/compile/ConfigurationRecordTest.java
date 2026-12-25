package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jolt.model.ObjectModel;
import jolt.model.SettingModel;
import jolt.source.ModuleFiles;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Which records can receive the configuration, and what the model has about them. */
class ConfigurationRecordTest {
    private static final String TYPES = "a setting must be a String, boolean, int, long, double, Duration, Path, URI,"
            + " UUID or enum, or a List or Optional of one of these";

    @TempDir
    private Path directory;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "@Config(\"a\") public static class Bean {}             | @Config can only be used on a record",
            "@Config(\"a\") public interface Bean {}                | @Config can only be used on a record",
            "@Config(\"a\") record Bean(int x) {}                   | a configuration record must be public",
            "@Config(\"a\") public record Bean<T>(int x) {}         | a configuration record must not be generic",
            "@Config(\"a\") public record Bean() {}                 | a configuration record must have at least one component",
            "@Config(\"a\") @Service public record Bean(int x) {}   | a class cannot be both @Config and @Service",
            "@Config(\"a\") @Controller public record Bean(int x) {} | a class cannot be both @Config and @Controller",
            "private static class Outer { @Config(\"a\") public record Bean(int x) {} }"
                    + " | a configuration record must be accessible from the generated classes in the package web",
            "@Config(\"a\") public record Bean(int x) implements jolt.web.spi.RouteSource {"
                    + " public String module() { return \"\"; } public void register(jolt.web.spi.RouteRegistry routes) {} }"
                    + " | a configuration record cannot implement jolt.web.spi.RouteSource",
            "@Config(\"a\") public record Bean(int x) implements Outer.Port<String> {} interface Holder<E> {}"
                    + " static class Outer<T> { class Base {} interface Port<T> extends Holder<Base> {} }"
                    + " | the supertypes of web.Web.Outer.Port name an inner class of a generic one, so its type variables must"
                    + " not have the names of those of the classes around it"})
    void invalidDeclarationIsOneError(String declaration, String reason) throws URISyntaxException {
        assertOneError(declaration, 7, reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ".", "a.", "a..b", "a b", "1a", "a_b", "a$b", "class", "a.true"})
    void prefixMustConsistOfIdentifiers(String prefix) throws URISyntaxException {
        assertOneError("@Config(\"" + prefix + "\") public record Bean(int x) {}", 7,
                "the prefix must consist of Java identifiers without $ and _, joined by dots");
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "ftp", "http", "https", "java", "jdk", "line", "native", "os", "path", "stderr", "stdin",
            "stdout", "sun", "user"})
    void prefixMustNotBeginLikeAPropertyOfTheJvm(String first) throws URISyntaxException {
        assertOneError("@Config(\"" + first + ".x\") public record Bean(int x) {}", 7,
                "the prefix must not begin with " + first + ", because the JVM sets properties that do");
    }

    @Test
    void onlyTheBeginningOfAPrefixIsReserved() throws URISyntaxException {
        assertEquals(List.of(), compile("@Config(\"x.file\") public record Bean(int x) {}").errors());
    }

    /** Such a property would hide the variable and the file. Its name begins a line that has four spaces before it. */
    @Test
    void propertiesOfANewJvmCannotBeSettings() throws Exception {
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-XshowSettings:properties", "-version").redirectErrorStream(true);
        builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"));
        Process java = builder.start();
        String output = new String(java.getInputStream().readAllBytes());
        Set<String> beginnings = Pattern.compile("^ {4}(\\w+)\\.\\S+ = ", Pattern.MULTILINE).matcher(output).results()
                .map(property -> property.group(1)).collect(Collectors.toSet());

        assertTrue(beginnings.containsAll(Set.of("java", "os", "user")), output);
        for (String beginning : beginnings)
            assertOneError("@Config(\"" + beginning + "\") public record Bean(int x) {}", 7,
                    "the prefix must not begin with " + beginning + ", because the JVM sets properties that do");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "float x                         | " + TYPES,
            "Integer x                       | " + TYPES,
            "String[] x                      | " + TYPES,
            "Object x                        | " + TYPES,
            "List x                          | " + TYPES,
            "List<?> x                       | " + TYPES,
            "Optional<? extends String> x    | " + TYPES,
            "Optional<List<String>> x        | " + TYPES,
            "List<int[]> x                   | " + TYPES,
            "Set<String> x                   | " + TYPES,
            "Hidden x                        | the enum of a setting must be accessible from the generated classes in the package web",
            "@Default(\"1\") Optional<Integer> x | an Optional cannot have a default",
            "@Default(\"1x\") int x          | the default of a.x is not a valid int",
            "@Default(\"\") Path x           | the default of a.x is not a valid Path",
            "@Default(\"ONE,TWO\") List<Mode> x | the default of a.x is not a valid List<web.Web$Mode>: element 2"})
    void invalidComponentIsOneErrorAtItsName(String component, String reason) throws URISyntaxException {
        String error = assertOneError("@Config(\"a\") public record Bean(\n" + component + ") {}", 8, reason);

        assertEquals(component.length() - 1, error.lines().toList().get(2).indexOf('^'), error);
    }

    @ParameterizedTest
    @CsvSource({"joltHttp, port, JOLT_HTTP_PORT", "jolt, config, JOLT_CONFIG", "Jolt.http, address, JOLT_HTTP_ADDRESS"})
    void variablesOfJoltCannotBeUsed(String prefix, String component, String variable) throws URISyntaxException {
        assertOneError("@Config(\"" + prefix + "\") public record Bean(\nString " + component + ") {}", 8,
                "the variable " + variable + " belongs to Jolt");
    }

    @Test
    void defaultNeedsAConfigurationRecord() throws URISyntaxException {
        assertOneError("public record Bean(\n@Default(\"1\") int x) {}", 8,
                "@Default needs a record with @Config or a query, header or cookie value of a route");
    }

    /** The compiler does not copy the annotations of components to a constructor that the source has with its parameters. */
    @Test
    void defaultOnlyAtAParameterOfTheConstructorIsAnError() throws URISyntaxException {
        assertOneError("@Config(\"a\") public record Bean(int x) {\npublic Bean(@Default(\"1\") int x) { this.x = x; }\n}", 8,
                "@Default needs a record with @Config or a query, header or cookie value of a route");
    }

    @Test
    void validRecordsAreTheFirstObjectsWithTheirSettings() throws URISyntaxException {
        ModuleCompiler.CompilationResult result = compile("""
                @Service public static class A { public A(Bean bean, Port port) {} }
                public interface Port {}
                @Config("app.mail") public record Bean(String host, @Default("25") int maxSize,
                    @Default(" ONE , ONE ") List<Mode> modes, Optional<Double> ratio, @Default("true") boolean on, long size,
                    @Default("PT1S") java.time.Duration delay, @Default("/caf\u00e9") java.nio.file.Path path, java.net.URI uri,
                    java.util.concurrent.TimeUnit unit) implements Port {
                    public Bean { if (host.isEmpty()) throw new IllegalArgumentException(host); }
                    public Bean(String host) { this(host, 1, List.of(), Optional.empty(), true, 1, null, null, null, null); }
                }
                void run() { @Config("1") record Local() {} }
                """);

        assertEquals(List.of(), result.errors());
        List<ObjectModel> objects = result.model().orElseThrow().objects();
        assertEquals(List.of("web.Web$Bean", "web.Web$A"), objects.stream().map(ObjectModel::name).toList());
        assertEquals(List.of("web.Web$Port"), objects.getFirst().interfaces());
        assertEquals(List.of(), objects.getFirst().dependencies());
        List<SettingModel> settings = objects.getFirst().settings();
        assertEquals(List.of("app.mail.host", "app.mail.maxSize", "app.mail.modes", "app.mail.ratio", "app.mail.on",
                "app.mail.size", "app.mail.delay", "app.mail.path", "app.mail.uri", "app.mail.unit"),
                settings.stream().map(SettingModel::key).toList());
        assertEquals("APP_MAIL_MAX_SIZE", settings.get(1).variable());
        assertEquals(9, settings.get(1).position().line());
        assertEquals(List.of(), objects.getLast().settings());
    }

    private String assertOneError(String declaration, int line, String reason) throws URISyntaxException {
        List<String> errors = compile(declaration).errors();

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("Web.java:" + line + ": error: " + reason + "\n"), errors::toString);
        return errors.getFirst();
    }

    /** The declaration starts at line 7. */
    private ModuleCompiler.CompilationResult compile(String declaration) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String source = "package web;\nimport java.nio.file.Path;\nimport java.util.*;\nimport jolt.api.*;\nimport jolt.web.*;\n"
                + "public class Web { public enum Mode { ONE } private enum Hidden { ONE }\n" + declaration + "\n}";
        SourceModule module = ModuleFiles.module("web",
                List.of(new SourceFile(directory.resolve("web/Web.java"), source)), Set.of());
        return ModuleCompiler.forDevelopment(framework, List.of()).compile(module, directory.resolve("out"), List.of());
    }
}
