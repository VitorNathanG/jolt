package jolt.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EndSettingsTest {
    @TempDir
    private Path directory;

    private EndSettings settings(Map<String, String> properties) {
        return EndSettings.in(SettingSources.read(properties, Map.of(), directory.resolve("application.properties")),
                Duration.ofSeconds(7), Duration.ofSeconds(8));
    }

    @Test
    void eachLimitHasItsOwnKeyAndDefault() throws IOException {
        assertEquals(Duration.ofSeconds(7), settings(Map.of()).requestLimit());
        assertEquals(Duration.ofSeconds(8), settings(Map.of()).closingLimit());

        Files.writeString(directory.resolve("application.properties"), "jolt.end.closing=PT0.5S\n");
        EndSettings changed = settings(Map.of("jolt.end.requests", " PT1H "));

        assertEquals(Duration.ofHours(1), changed.requestLimit());
        assertEquals(Duration.ofMillis(500), changed.closingLimit());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "5", "PT0S", "-PT1S", "PT1H0.001S", "PT9223372036854775807S"})
    void unusableLimitIsAnErrorWithoutItsValue(String text) {
        EndSettings settings = settings(Map.of("jolt.end.requests", text, "jolt.end.closing", text));

        String reason = " is not a duration longer than zero and at most PT1H, such as PT5S";
        assertError("jolt.end.requests in property jolt.end.requests" + reason, settings::requestLimit);
        assertError("jolt.end.closing in property jolt.end.closing" + reason, settings::closingLimit);
    }

    @Test
    void undecodableLimitIsAnError() {
        assertError("jolt.end.closing in property jolt.end.closing contains a character that the JVM could not decode;"
                + " use a UTF-8 locale or the file", settings(Map.of("jolt.end.closing", "PT5\uFFFD"))::closingLimit);
    }

    private static void assertError(String text, Executable action) {
        assertEquals(List.of("configuration error: " + text), assertThrows(ConfigurationException.class, action).lines());
    }
}
