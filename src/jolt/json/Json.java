package jolt.json;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Reads and writes JSON as RFC 8259 defines it, without extensions. A name that occurs twice in an object is a mistake,
 * because programs would disagree about its value. So are half of a surrogate pair, a byte order mark, more than 500 nested
 * objects and arrays, and a number with more than 1000 characters.
 *
 * <p>A text of about 1 GiB or more can cause an OutOfMemoryError, also if there is enough memory.
 */
public final class Json {
    /** Reading, writing and comparing values use the stack for each level. */
    static final int MAX_DEPTH = 500;
    static final String TOO_DEEP = "more than " + MAX_DEPTH + " nested objects and arrays";
    static final String HALF_PAIR = "half of a surrogate pair";

    private Json() {}

    /** Throws a JsonException for the first mistake in the text. */
    public static JsonValue parse(String text) { return read(JsonInput.of(text)); }

    /** Reads UTF-8, and throws a JsonException for invalid bytes before any other mistake. */
    public static JsonValue parse(byte[] utf8) {
        try {
            return read(new JsonInput(utf8));
        } catch (JsonException mistake) {
            requireUtf8(utf8);
            throw mistake;
        }
    }

    private static JsonValue read(JsonInput in) {
        in.begin();
        JsonValue value = in.value();
        in.end();
        return value;
    }

    private static void requireUtf8(byte[] utf8) {
        ByteBuffer bytes = ByteBuffer.wrap(utf8);
        CoderResult result = StandardCharsets.UTF_8.newDecoder().decode(bytes, CharBuffer.allocate(utf8.length), true);
        if (result.isError()) throw new JsonException("byte " + bytes.position() + " is not valid UTF-8");
    }

    /**
     * Writes the value without white space. Throws an IllegalArgumentException for what {@link #parse(String)} would reject: half
     * of a surrogate pair, or more than 500 nested objects and arrays.
     */
    public static String write(JsonValue value) { return new String(writeUtf8(value), StandardCharsets.UTF_8); }

    /** Like {@link #write}, as UTF-8. */
    public static byte[] writeUtf8(JsonValue value) {
        JsonOutput out = new JsonOutput(256);
        try {
            out.value(Objects.requireNonNull(value, "value"));
        } catch (JsonWriteException failure) {
            throw failure.complete();
        }
        return out.toBytes();
    }
}
