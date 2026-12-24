package jolt.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SettingSourcesTest {
    @TempDir
    private Path directory;
    private Path file;

    @BeforeEach
    void nameFile() { file = directory.resolve("application.properties"); }

    @ParameterizedTest
    @CsvSource({"mail.host, MAIL_HOST", "mail.maxSize, MAIL_MAX_SIZE", "app.mail.ssl3Port, APP_MAIL_SSL3_PORT",
            "smtpURLHost.x, SMTP_URLHOST_X", "mail.max_size, MAIL_MAX_SIZE"})
    void variableNameFollowsFromTheKey(String key, String variable) {
        assertEquals(variable, VariableName.of(key));
    }

    @Test
    void firstSourceWithTheKeyWinsAlsoWithEmptyText() throws IOException {
        Files.writeString(file, "a.x=file\na.y=file\na.z=file\na.w=file\n");
        SettingSources sources = SettingSources.read(Map.of("a.x", "property", "a.z", ""),
                Map.of("A_X", "variable", "A_Y", "variable", "A_Z", "variable", "A_W", ""), file);

        assertEquals(new SettingText("property", "property a.x", true), sources.find("a.x").orElseThrow());
        assertEquals(new SettingText("variable", "variable A_Y", true), sources.find("a.y").orElseThrow());
        assertEquals(new SettingText("", "property a.z", true), sources.find("a.z").orElseThrow());
        assertEquals(new SettingText("", "variable A_W", true), sources.find("a.w").orElseThrow());
        assertEquals(Optional.empty(), sources.find("a.v"));
    }

    @Test
    void fileIsUtf8WithAnOptionalMarkAndItsLastKeyCounts() throws IOException {
        Files.writeString(file, "\uFEFFa.x=first\na.y=Jos\u00e9 \\u00e9\na.x=last\n");

        SettingSources sources = SettingSources.read(Map.of(), Map.of(), file);

        assertEquals(new SettingText("last", file.toString(), false), sources.find("a.x").orElseThrow());
        assertEquals("Jos\u00e9 \u00e9", sources.find("a.y").orElseThrow().value());
        assertEquals(Set.of("a.x", "a.y"), sources.fileKeys());
    }

    @Test
    void propertyNamesTheFileBeforeTheVariable() throws IOException {
        Path first = Files.writeString(directory.resolve("first"), "a.x=first");
        Path second = Files.writeString(directory.resolve("second"), "a.x=second");

        assertEquals("first", SettingSources.read(Map.of("jolt.config", first.toString()),
                Map.of("JOLT_CONFIG", second.toString()), file).find("a.x").orElseThrow().value());
        assertEquals("second", SettingSources.read(Map.of(), Map.of("JOLT_CONFIG", second.toString()), file)
                .find("a.x").orElseThrow().value());
    }

    @Test
    void optionalFileCanBeAbsentButNamedFileCannot() {
        assertEquals(file + " (absent)", SettingSources.read(Map.of(), Map.of(), file).fileDescription());
        assertError(file + ", named by variable JOLT_CONFIG, does not exist", Map.of(), Map.of("JOLT_CONFIG", file.toString()));
        assertError(file + ", named by property jolt.config, does not exist", Map.of("jolt.config", file.toString()), Map.of());
    }

    @Test
    void emptyOrUndecodableNameOfTheFileIsAnError() {
        assertError("property jolt.config is empty", Map.of("jolt.config", ""), Map.of());
        assertError("variable JOLT_CONFIG is empty", Map.of(), Map.of("JOLT_CONFIG", ""));
        assertError("jolt.config in variable JOLT_CONFIG contains a character that the JVM could not decode; use a UTF-8 locale",
                Map.of(), Map.of("JOLT_CONFIG", "/Jos\uFFFD"));
    }

    /** The JVM has a wrong working directory if it cannot decode the name. The file there must not count as absent. */
    @Test
    void absentDirectoryIsAnError() {
        file = directory.resolve("Jos??/application.properties");
        assertError("the directory of " + file + " does not exist; if its name is not ASCII, use a UTF-8 locale",
                Map.of(), Map.of());
    }

    @Test
    void malformedFileIsAnErrorWithoutItsContent() throws IOException {
        Files.writeString(file, "a.x=secret\\u12");
        assertError(file + " has a malformed \\u escape", Map.of(), Map.of());

        Files.write(file, "a.x=secret\u00e9".getBytes(StandardCharsets.ISO_8859_1));
        assertError(file + " is not valid UTF-8", Map.of(), Map.of());

        Files.delete(file);
        Files.createDirectory(file);
        assertError(file + " cannot be read", Map.of(), Map.of());
    }

    @Test
    void readingAgainChangesOnlyTheFile() throws IOException {
        SettingSources before = SettingSources.read(Map.of("a.x", "property"), Map.of(), file);
        Files.writeString(file, "a.x=file\na.y=file\n");
        SettingSources after = before.readAgain();

        assertTrue(after.fileDiffersFrom(before));
        assertEquals("property", after.find("a.x").orElseThrow().value());
        assertEquals("file", after.find("a.y").orElseThrow().value());
        assertEquals(Optional.empty(), before.find("a.y"));
        assertTrue(!after.readAgain().fileDiffersFrom(after));
    }

    @Test
    void unreadKeysOfKnownPrefixesGiveWarnings() throws IOException {
        Files.writeString(file, "a.x=1\na.y=secret\na.b.c=1\nother.z=1\njolt.http.port=1\njolt.end.requests=1\n"
                + "jolt.end.closing=1\njolt.http.prot=1\njolt.config=x\n");

        Map<String, String> warnings = SettingSources.read(Map.of(), Map.of(), file).unreadKeys(List.of("a.x"));

        String start = "configuration warning: ";
        String notRead = " in " + file + " is not read by any record";
        String unknown = " in " + file + " is not a setting that Jolt reads from the file";
        assertEquals(Map.of("a.y", start + "a.y" + notRead, "a.b.c", start + "a.b.c" + notRead,
                "jolt.http.prot", start + "jolt.http.prot" + unknown, "jolt.config", start + "jolt.config" + unknown), warnings);
    }

    private void assertError(String text, Map<String, String> properties, Map<String, String> variables) {
        ConfigurationException failure = assertThrows(ConfigurationException.class,
                () -> SettingSources.read(properties, variables, file));
        assertEquals(List.of("configuration error: " + text), failure.lines());
        assertNull(failure.getCause());
    }
}
