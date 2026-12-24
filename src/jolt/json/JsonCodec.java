package jolt.json;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Reads and writes the JSON of one type. A service or controller gets one with a constructor parameter such as
 * {@code JsonCodec<List<Item>>}, for which Jolt generates the code. Several threads can use it at the same time. It accepts
 * only what {@link Json} accepts.
 */
public abstract class JsonCodec<T> {
    private static final int LARGEST_EXPECTED_SIZE = 1 << 16;

    /** The size of the last text with some room, so that most texts need one buffer. Threads can overwrite it at any time. */
    private int expectedSize = 256;

    /** Only generated classes use the constructor and implement the methods below. */
    protected JsonCodec() {}

    protected abstract T readValue(JsonInput in);

    protected abstract void writeValue(JsonOutput out, T value);

    /** Throws a JsonException for the first mistake in the text. */
    public final T read(String text) { return read(JsonInput.of(text)); }

    /** Reads UTF-8. Throws a JsonException for the first mistake. */
    public final T read(byte[] utf8) { return read(new JsonInput(utf8)); }

    private T read(JsonInput in) {
        in.begin();
        T value = readValue(in);
        in.end();
        return value;
    }

    /** Writes the value without white space. Throws a JsonWriteException for a value that JSON cannot represent, such as null in a record. */
    public final String write(T value) { return new String(writeUtf8(value), StandardCharsets.UTF_8); }

    /** Like {@link #write}, as UTF-8. */
    public final byte[] writeUtf8(T value) {
        JsonOutput out = new JsonOutput(expectedSize);
        try {
            writeValue(out, Objects.requireNonNull(value, "value"));
        } catch (JsonWriteException failure) {
            throw failure.complete();
        }
        byte[] text = out.toBytes();
        expectedSize = Math.min(text.length, LARGEST_EXPECTED_SIZE) + 64;
        return text;
    }
}
