package jolt.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import jolt.spi.Setting;
import jolt.spi.Setting.Basic;
import jolt.spi.Setting.Shape;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

class SettingsReaderTest {
    private enum Mode { FAST, SAFE }

    private static final Setting.Constants MODE = new Setting.Constants("app.Mode", Mode::values);

    @TempDir
    private Path directory;
    private final List<String> read = new ArrayList<>();

    static List<Arguments> validTexts() {
        return List.of(
                Arguments.of(Basic.STRING, " a b ", " a b "),
                Arguments.of(Basic.STRING, "", ""),
                Arguments.of(Basic.BOOLEAN, " true ", true),
                Arguments.of(Basic.BOOLEAN, "false", false),
                Arguments.of(Basic.INT, " -2147483648 ", Integer.MIN_VALUE),
                Arguments.of(Basic.LONG, "9223372036854775807", Long.MAX_VALUE),
                Arguments.of(Basic.DOUBLE, "2.5e3", 2500.0),
                Arguments.of(Basic.DURATION, "PT10S", Duration.ofSeconds(10)),
                Arguments.of(Basic.PATH, " /a/b ", Path.of("/a/b")),
                Arguments.of(Basic.URI, "http://a/b?c", URI.create("http://a/b?c")),
                Arguments.of(Basic.UUID, " 0000000A-000b-000c-000d-00000000000E ", new UUID(0xA000B000CL, 0xD00000000000EL)),
                Arguments.of(MODE, " SAFE ", Mode.SAFE));
    }

    @ParameterizedTest
    @MethodSource("validTexts")
    void validTextBecomesItsValue(Setting.Type type, String text, Object value) {
        assertEquals(List.of(value), valuesOf(type, Shape.ONE, text));
        assertEquals(List.of(Optional.of(value)), valuesOf(type, Shape.OPTIONAL, text));
    }

    static List<Arguments> invalidTexts() {
        return List.of(
                Arguments.of(Basic.BOOLEAN, "True", "boolean"),
                Arguments.of(Basic.BOOLEAN, "yes", "boolean"),
                Arguments.of(Basic.INT, "2147483648", "int"),
                Arguments.of(Basic.INT, "1.0", "int"),
                Arguments.of(Basic.LONG, "9223372036854775808", "long"),
                Arguments.of(Basic.DOUBLE, "NaN", "double"),
                Arguments.of(Basic.DOUBLE, "1e999", "double"),
                Arguments.of(Basic.DURATION, "10s", "Duration"),
                Arguments.of(Basic.PATH, "a\0b", "Path"),
                Arguments.of(Basic.URI, "http://a b", "URI"),
                Arguments.of(Basic.UUID, "a", "UUID"),
                Arguments.of(Basic.UUID, "000000a-0000b-000c-000d-00000000000e", "UUID"),
                Arguments.of(MODE, "safe", "app.Mode"),
                Arguments.of(MODE, " ", "app.Mode"));
    }

    @ParameterizedTest
    @MethodSource("invalidTexts")
    void invalidTextIsAnErrorThatDoesNotContainIt(Setting.Type type, String text, String name) {
        ConfigurationException failure = failureOf(Map.of("a.x", text), new Setting("x", type, Shape.ONE, Optional.empty()));

        assertEquals(List.of("configuration error: a.x in property a.x is not a valid " + name), failure.lines());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    @ParameterizedTest
    @EnumSource(value = Basic.class, names = "STRING", mode = EnumSource.Mode.EXCLUDE)
    void blankTextIsInvalidForEveryTypeButText(Basic type) {
        String line = failureOf(Map.of("a.x", "  "), new Setting("x", type, Shape.ONE, Optional.empty())).lines().getFirst();
        assertTrue(line.startsWith("configuration error: a.x in property a.x is not a valid "), line);
        assertEquals(1, failureOf(Map.of("a.x", ""), new Setting("x", type, Shape.OPTIONAL, Optional.empty())).lines().size());
    }

    @Test
    void listIsSplitAtCommas() {
        assertEquals(List.of(List.of(1, 2)), valuesOf(Basic.INT, Shape.LIST, " 1, 2 "));
        assertEquals(List.of(List.of("a b", "c")), valuesOf(Basic.STRING, Shape.LIST, "a b , c"));
        assertEquals(List.of(List.of(Mode.SAFE, Mode.FAST)), valuesOf(MODE, Shape.LIST, "SAFE,FAST"));
        assertEquals(List.of(List.of()), valuesOf(Basic.INT, Shape.LIST, "  "));
        assertThrows(UnsupportedOperationException.class,
                () -> ((Collection<?>) valuesOf(Basic.INT, Shape.LIST, "1").getFirst()).clear());
    }

    @Test
    void invalidElementIsNamedByItsPlace() {
        Setting numbers = new Setting("x", Basic.INT, Shape.LIST, Optional.empty());
        String start = "configuration error: a.x in property a.x is not a valid List<Integer>: element ";

        assertEquals(List.of(start + 2), failureOf(Map.of("a.x", "1,b"), numbers).lines());
        assertEquals(List.of(start + 2), failureOf(Map.of("a.x", "1,"), numbers).lines());
        assertEquals(List.of("configuration error: a.x in property a.x is not a valid List<String>: element 1"),
                failureOf(Map.of("a.x", ",b"), new Setting("x", Basic.STRING, Shape.LIST, Optional.empty())).lines());
    }

    @Test
    void absentTextUsesTheDefaultOrIsAbsent() {
        assertEquals(List.of(25, Optional.empty()), create(Map.of(),
                new Setting("x", Basic.INT, Shape.ONE, Optional.of("25")),
                new Setting("y", Basic.STRING, Shape.OPTIONAL, Optional.empty())));
        assertEquals(List.of(26), create(Map.of("a.x", "26"), new Setting("x", Basic.INT, Shape.ONE, Optional.of("25"))));
    }

    /** The JVM uses this character for what it cannot decode, but it did not decode the file. */
    @Test
    void replacementCharacterIsValidInTheFile() throws IOException {
        Files.writeString(directory.resolve("application.properties"), "a.x=Jos\uFFFD");

        assertEquals(List.of("Jos\uFFFD"), create(Map.of(), new Setting("x", Basic.STRING, Shape.ONE, Optional.empty())));
    }

    @Test
    void allErrorsAreCollectedAndNoInvalidRecordIsConstructed() {
        SettingsReader reader = readerOf(Map.of("a.y", "secret", "a.z", "Jos\uFFFD"));
        Object created = reader.create("a", "app.A", new Setting[] {
                new Setting("x", Basic.STRING, Shape.ONE, Optional.empty()),
                new Setting("y", Basic.INT, Shape.ONE, Optional.empty()),
                new Setting("z", Basic.STRING, Shape.ONE, Optional.empty()),
                new Setting("w", Basic.INT, Shape.OPTIONAL, Optional.empty())},
                values -> { throw new AssertionError("constructed"); });
        reader.create("b", "app.B", new Setting[] {new Setting("v", Basic.INT, Shape.LIST, Optional.empty())},
                values -> values);

        assertNull(created);
        ConfigurationException failure = assertThrows(ConfigurationException.class, reader::failIfInvalid);
        Path file = directory.resolve("application.properties");
        assertEquals(List.of(
                "configuration error: a.x (String) is missing; looked at property a.x, variable A_X and " + file + " (absent)",
                "configuration error: a.y in property a.y is not a valid int",
                "configuration error: a.z in property a.z contains a character that the JVM could not decode;"
                        + " use a UTF-8 locale or the file",
                "configuration error: b.v (List<Integer>) is missing; looked at property b.v, variable B_V and " + file
                        + " (absent)"), failure.lines());
        assertEquals(List.of("app.A", "app.A", "app.A", "app.B"),
                failure.errors().stream().map(error -> error.record().orElseThrow()).toList());
        assertEquals(List.of("a.x", "a.y", "a.z", "a.w", "b.v"), read);
    }

    @Test
    void failedConstructorIsReportedByItsPlaceOnly() {
        ConfigurationException failure = failureOf(values -> {
            throw thrownByTheApplication(new IllegalArgumentException("secret", new IllegalStateException("secret")));
        });

        assertEquals(List.of("configuration error: app.A (prefix a) threw java.lang.IllegalArgumentException at A.java:12;"
                + " its message is left out because it can contain a value"), failure.lines());
        assertNull(failure.getCause());
    }

    /** Gives the exception a trace through the JDK, Jolt and generated code. */
    private static <T extends Throwable> T thrownByTheApplication(T failure) {
        failure.setStackTrace(new StackTraceElement[] {
                new StackTraceElement(null, "java.base", "25", "java.util.Objects", "requireNonNull", "Objects.java", 1),
                new StackTraceElement("jolt.spi.Setting", "of", "Setting.java", 2),
                new StackTraceElement("app.JoltModuleBootstrap", "construct0", "JoltModuleBootstrap.java", 9),
                new StackTraceElement("app.A", "<init>", "A.java", 12),
                new StackTraceElement("app.B", "run", "B.java", 13)});
        return failure;
    }

    private static final class Unreadable extends RuntimeException {
        private static final long serialVersionUID = 1;

        @Override public StackTraceElement[] getStackTrace() { throw new AssertionError("secret"); }
        @Override public String toString() { throw new IllegalStateException("secret"); }
    }

    @Test
    void failureWithoutAPlaceIsReportedWithoutIt() {
        assertEquals(List.of("configuration error: app.A (prefix a) threw " + Unreadable.class.getName()
                        + "; its message is left out because it can contain a value"),
                failureOf(values -> { throw new Unreadable(); }).lines());
    }

    @Test
    void failedInitializationIsReportedByItsCause() {
        String line = failureOf(values -> {
            throw new ExceptionInInitializerError(thrownByTheApplication(new IllegalStateException("secret")));
        }).lines().getFirst();

        assertTrue(line.startsWith("configuration error: app.A (prefix a) threw java.lang.IllegalStateException at A.java:12;"),
                line);
    }

    @Test
    void failedConstantsAreReportedAndReadingGoesOn() {
        Setting broken = new Setting("x", new Setting.Constants("app.Mode", () -> { throw new IllegalStateException("secret"); }),
                Shape.ONE, Optional.empty());
        List<String> lines = failureOf(Map.of("a.x", "FAST"), broken, new Setting("y", Basic.INT, Shape.ONE, Optional.empty()))
                .lines();

        assertEquals(2, lines.size(), lines::toString);
        assertTrue(lines.getFirst().contains("threw java.lang.IllegalStateException"), lines::toString);
        assertTrue(lines.getLast().contains("a.y (int) is missing"), lines::toString);
        assertEquals(List.of("a.x", "a.y"), read);
    }

    @Test
    void fatalErrorOfTheJvmIsNotCollected() {
        assertThrows(OutOfMemoryError.class, () -> readerOf(Map.of()).create("a", "app.A", new Setting[0],
                values -> { throw new OutOfMemoryError("test"); }));
        assertEquals(1, failureOf(values -> { throw new StackOverflowError(); }).lines().size());
    }

    private List<Object> valuesOf(Setting.Type type, Shape shape, String text) {
        return create(Map.of("a.x", text), new Setting("x", type, shape, Optional.empty()));
    }

    private List<Object> create(Map<String, String> properties, Setting... settings) {
        SettingsReader reader = readerOf(properties);
        Object created = reader.create("a", "app.A", settings, List::of);
        reader.failIfInvalid();
        return List.copyOf((Collection<?>) created);
    }

    private ConfigurationException failureOf(Map<String, String> properties, Setting... settings) {
        SettingsReader reader = readerOf(properties);
        assertNull(reader.create("a", "app.A", settings, values -> { throw new AssertionError("constructed"); }));
        return assertThrows(ConfigurationException.class, reader::failIfInvalid);
    }

    private ConfigurationException failureOf(Function<Object[], Object> constructor) {
        SettingsReader reader = readerOf(Map.of());
        assertNull(reader.create("a", "app.A", new Setting[0], constructor));
        return assertThrows(ConfigurationException.class, reader::failIfInvalid);
    }

    /** Remembers the read keys when it is asked for a result. */
    private SettingsReader readerOf(Map<String, String> properties) {
        return new SettingsReader(SettingSources.read(properties, Map.of(), directory.resolve("application.properties")),
                read::addAll);
    }
}
