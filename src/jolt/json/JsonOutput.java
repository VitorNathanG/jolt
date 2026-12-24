package jolt.json;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

/** Writes one value as UTF-8. */
final class JsonOutput {
    /** Up to this length, copying a String is slower than its characters one by one. */
    private static final int SHORT = 24;
    /** Some virtual machines cannot create larger arrays. */
    private static final int LARGEST_LENGTH = Integer.MAX_VALUE - 8;
    private static final byte[] HEX_DIGITS = "0123456789abcdef".getBytes(StandardCharsets.ISO_8859_1);

    private byte[] text;
    private int size;
    private int depth;

    JsonOutput(int expectedSize) { text = new byte[expectedSize]; }

    byte[] toBytes() { return Arrays.copyOf(text, size); }

    void value(JsonValue value) {
        switch (value) {
            case JsonObject(Map<String, JsonValue> members) -> {
                int start = open();
                for (Map.Entry<String, JsonValue> member : members.entrySet()) {
                    add(',');
                    string(member.getKey());
                    add(':');
                    value(member.getValue());
                }
                close(start, '{', '}');
            }
            case JsonArray array -> {
                int start = open();
                for (JsonValue element : array.elements()) {
                    add(',');
                    value(element);
                }
                close(start, '[', ']');
            }
            case JsonString string -> string(string.value());
            case JsonNumber number -> ascii(number.text());
            case JsonBoolean flag -> ascii(flag.value() ? "true" : "false");
            case JsonNull() -> ascii("null");
        }
    }

    /** Begins an object or array. Each element and member then begins with a comma, of which the bracket replaces the first. */
    private int open() {
        if (depth == Json.MAX_DEPTH) throw new IllegalArgumentException(Json.TOO_DEEP);
        depth++;
        return size;
    }

    private void close(int start, char opening, char closing) {
        depth--;
        if (size == start) add(opening);
        else text[start] = (byte) opening;
        add(closing);
    }

    private void add(char character) {
        reserve(1);
        text[size++] = (byte) character;
    }

    private void reserve(long count) {
        if (count > text.length - size) text = Arrays.copyOf(text, grownLength(text.length, size + count));
    }

    /** The new length of a buffer that needs so many bytes. It doubles, so that the time to fill the buffer grows with its length. */
    static int grownLength(int length, long needed) {
        if (needed > LARGEST_LENGTH) throw new OutOfMemoryError("the text is larger than an array can be");
        return (int) Math.max(needed, Math.clamp(length * 2L, 256, LARGEST_LENGTH));
    }

    private void ascii(String value) { append(value.getBytes(StandardCharsets.ISO_8859_1)); }

    private void append(byte[] bytes) {
        reserve(bytes.length);
        System.arraycopy(bytes, 0, text, size, bytes.length);
        size += bytes.length;
    }

    private void string(String value) {
        int length = value.length();
        if (length <= SHORT) {
            reserve(length + 2);
            byte[] target = text;
            int start = size + 1;
            int index = 0;
            for (; index < length; index++) {
                char unit = value.charAt(index);
                if (unit >= 0x80 || unit < ' ' || unit == '"' || unit == '\\') break;
                target[start + index] = (byte) unit;
            }
            if (index == length) {
                target[size] = '"';
                target[start + length] = '"';
                size = start + length + 1;
                return;
            }
        }
        add('"');
        content(value);
        add('"');
    }

    private void content(String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        // An escape has up to 6 bytes. The room for the rest is reserved again after it.
        reserve(utf8.length + 6L);
        boolean checked = false;
        int at = 0;
        while (at < utf8.length) {
            if (at <= utf8.length - 8) {
                long units = (long) JsonInput.WORD.get(utf8, at);
                JsonInput.WORD.set(text, size, units);
                long found = special(units);
                int count = found == 0 ? 8 : Long.numberOfTrailingZeros(found) >>> 3;
                at += count;
                size += count;
                if (found == 0) continue;
            }
            byte unit = utf8[at++];
            // The JDK writes a question mark for half of a surrogate pair.
            if (unit == '?' && !checked) {
                if (hasHalfPair(value)) throw new IllegalArgumentException(Json.HALF_PAIR);
                checked = true;
            }
            if (unit == '"' || unit == '\\' || unit >= 0 && unit < ' ') {
                escape(unit);
                reserve(utf8.length - at + 6L);
            } else text[size++] = unit;
        }
    }

    /** The highest bit of the first byte that is a quote, a backslash, a control character or a question mark. */
    private static long special(long units) {
        long questions = units ^ JsonInput.EACH * '?';
        return JsonInput.special(units) | (questions - JsonInput.EACH) & ~questions & JsonInput.HIGH_BITS;
    }

    private void escape(byte unit) {
        text[size++] = '\\';
        text[size++] = switch (unit) {
            case '"', '\\' -> unit;
            case '\b' -> 'b';
            case '\f' -> 'f';
            case '\n' -> 'n';
            case '\r' -> 'r';
            case '\t' -> 't';
            default -> 'u';
        };
        if (text[size - 1] != 'u') return;
        text[size++] = '0';
        text[size++] = '0';
        text[size++] = HEX_DIGITS[unit >> 4];
        text[size++] = HEX_DIGITS[unit & 15];
    }

    static boolean hasHalfPair(String value) {
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (!Character.isSurrogate(unit)) continue;
            index++;
            if (index == value.length() || !Character.isSurrogatePair(unit, value.charAt(index))) return true;
        }
        return false;
    }
}
