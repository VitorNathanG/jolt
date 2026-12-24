package jolt.json;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Reads and writes JSON as RFC 8259 defines it, without extensions. A name that occurs twice in an object is a mistake,
 * because programs would disagree about its value. So are half of a surrogate pair, a byte order mark, more than 500 nested
 * objects and arrays, and a number with more than 1000 characters.
 */
public final class Json {
    /** Reading, writing and comparing values use the stack for each level. */
    static final int MAX_DEPTH = 500;
    static final String TOO_DEEP = "more than " + MAX_DEPTH + " nested objects and arrays";
    static final String HALF_PAIR = "half of a surrogate pair";

    private Json() {}

    /** Throws a JsonException for the first mistake in the text. */
    public static JsonValue parse(String text) { return new JsonReader(text).read(); }

    /** Reads UTF-8, and throws a JsonException for invalid bytes before any other mistake. */
    public static JsonValue parse(byte[] utf8) {
        ByteBuffer bytes = ByteBuffer.wrap(utf8);
        CharBuffer text = CharBuffer.allocate(utf8.length);
        if (StandardCharsets.UTF_8.newDecoder().decode(bytes, text, true).isError())
            throw new JsonException("byte " + bytes.position() + " is not valid UTF-8");
        return parse(text.flip().toString());
    }

    /**
     * Writes the value without white space. Throws an IllegalArgumentException for what {@link #parse(String)} would reject: half
     * of a surrogate pair, or more than 500 nested objects and arrays.
     */
    public static String write(JsonValue value) { return new JsonWriter().write(value); }

    /** Like {@link #write}, as UTF-8. */
    public static byte[] writeUtf8(JsonValue value) { return write(value).getBytes(StandardCharsets.UTF_8); }
}
