package jolt.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class JsonTestSuiteTest {
    private static final Path DIRECTORY = Path.of("test/json-test-suite");
    /** RFC 8259 only recommends that names are unique, but Jolt demands it. */
    private static final Set<String> REPEATED_NAMES = Set.of("y_object_duplicated_key.json", "y_object_duplicated_key_and_value.json");

    static List<String> names() throws IOException {
        try (Stream<Path> files = Files.list(DIRECTORY)) {
            return files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".json")).sorted().toList();
        }
    }

    @ParameterizedTest
    @MethodSource("names")
    void onlyValidFileIsAccepted(String name) throws IOException {
        byte[] text = Files.readAllBytes(DIRECTORY.resolve(name));

        if (isValid(name)) {
            JsonValue value = Json.parse(text);
            assertEquals(value, Json.parse(Json.writeUtf8(value)));
        } else assertThrows(JsonException.class, () -> Json.parse(text));
    }

    /**
     * Of the files that the suite leaves open, Jolt accepts numbers of any magnitude and 500 nested arrays. It rejects invalid
     * UTF-8, halves of surrogate pairs and byte order marks.
     */
    private static boolean isValid(String name) {
        return name.startsWith("y_") && !REPEATED_NAMES.contains(name)
                || name.startsWith("i_number_") || name.equals("i_structure_500_nested_arrays.json");
    }
}
