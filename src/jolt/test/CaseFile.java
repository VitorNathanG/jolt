package jolt.test;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import jolt.json.JsonCodec;
import jolt.json.JsonException;

/** Reads the cases of a test from a JSON file for generated code. */
public final class CaseFile {
    private CaseFile() {}

    /** The path is that of a resource on the class path. A mistake is reported with its place. */
    public static <T> List<T> read(String path, JsonCodec<List<T>> codec) throws IOException {
        String name = path.substring(path.lastIndexOf('/') + 1);
        try (InputStream content = CaseFile.class.getClassLoader().getResourceAsStream(path)) {
            if (content == null) throw new FileNotFoundException(name);
            return codec.read(content.readAllBytes());
        } catch (JsonException e) {
            throw new AssertionError(name + ": " + e.getMessage(), e);
        }
    }
}
