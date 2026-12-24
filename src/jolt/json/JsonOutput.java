package jolt.json;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;

/**
 * Writes one value as UTF-8. Its public methods are only for generated code. They throw a JsonWriteException for null and for other values that
 * JSON cannot represent.
 */
public final class JsonOutput {
    /** Up to this length, copying a String is slower than its characters one by one. */
    private static final int SHORT = 24;
    /** The largest number of digits of a BigDecimal, and the largest scale with either sign. The text then has less than 1000 characters. */
    private static final int LARGEST_PRECISION = 900;
    private static final int LARGEST_SCALE = 1000;
    static final String ALLOWED_DECIMAL = "a number with at most 900 digits and a scale from -1000 to 1000";
    /** Two digits for each number below 100. */
    private static final byte[] PAIRS = new byte[200];
    /** Some virtual machines cannot create larger arrays. */
    private static final int LARGEST_LENGTH = Integer.MAX_VALUE - 8;
    private static final byte[] HEX_DIGITS = "0123456789abcdef".getBytes(StandardCharsets.ISO_8859_1);

    static {
        for (int value = 0; value < 100; value++) {
            PAIRS[value * 2] = (byte) ('0' + value / 10);
            PAIRS[value * 2 + 1] = (byte) ('0' + value % 10);
        }
    }

    private byte[] text;
    private int size;
    private int depth;

    JsonOutput(int expectedSize) { text = new byte[expectedSize]; }

    byte[] toBytes() { return Arrays.copyOf(text, size); }

    public void value(JsonValue value) {
        switch (required(value)) {
            case JsonObject(Map<String, JsonValue> members) -> {
                int start = open();
                for (Map.Entry<String, JsonValue> member : members.entrySet()) {
                    name(member.getKey());
                    value(member.getValue());
                }
                closeObject(start);
            }
            case JsonArray array -> {
                int start = open();
                for (JsonValue element : array.elements()) {
                    element();
                    value(element);
                }
                closeArray(start);
            }
            case JsonString string -> string(string.value());
            case JsonNumber number -> ascii(number.text());
            case JsonBoolean flag -> bool(flag.value());
            case JsonNull() -> ascii("null");
        }
    }

    /** Returns the value unless it is null. */
    public static <T> T required(T value) {
        if (value == null) throw new JsonWriteException("null");
        return value;
    }

    public void bool(boolean value) {
        reserve(8);
        JsonInput.WORD.set(text, size, value ? JsonInput.TRUE : JsonInput.FALSE);
        size += value ? 4 : 5;
    }

    public void integer(long value) {
        if (value == Long.MIN_VALUE) {
            ascii(Long.toString(value));
            return;
        }
        reserve(20);
        long rest = value;
        if (value < 0) {
            text[size++] = '-';
            rest = -value;
        }
        int length = 1;
        for (long limit = 10; length < 19 && rest >= limit; limit *= 10) length++;
        size += length;
        int at = size;
        while (rest > Integer.MAX_VALUE) {
            int pair = (int) (rest % 100) * 2;
            rest /= 100;
            text[--at] = PAIRS[pair + 1];
            text[--at] = PAIRS[pair];
        }
        int small = (int) rest;
        while (small >= 100) {
            int pair = small % 100 * 2;
            small /= 100;
            text[--at] = PAIRS[pair + 1];
            text[--at] = PAIRS[pair];
        }
        if (small >= 10) {
            text[--at] = PAIRS[small * 2 + 1];
            text[--at] = PAIRS[small * 2];
        } else text[--at] = (byte) ('0' + small);
    }

    public void number(double value) {
        if (!Double.isFinite(value)) throw new JsonWriteException("not a finite number");
        ascii(Double.toString(value));
    }

    public void decimal(BigDecimal value) {
        if (!isAllowed(required(value))) throw new JsonWriteException("not " + ALLOWED_DECIMAL);
        ascii(value.toString());
    }

    static boolean isAllowed(BigDecimal value) {
        return value.precision() <= LARGEST_PRECISION && value.scale() >= -LARGEST_SCALE && value.scale() <= LARGEST_SCALE;
    }

    /** Writes the text of a value as a string. */
    public void text(Object value) { string(required(value).toString()); }

    /** Writes the name of a constant as a string. */
    public void constant(Enum<?> value) { string(required(value).name()); }

    /**
     * Begins an object or array, and returns its place for the end. Each element and member then begins with a comma, of which the
     * bracket replaces the first.
     */
    public int open() {
        if (depth == Json.MAX_DEPTH) throw new JsonWriteException(Json.TOO_DEEP);
        depth++;
        return size;
    }

    public void closeObject(int start) { close(start, '{', '}'); }

    public void closeArray(int start) { close(start, '[', ']'); }

    /** Begins an element of an array. */
    public void element() { add(','); }

    /** Begins a member whose name is not known at compilation. */
    public void name(String name) {
        add(',');
        string(name);
        add(':');
    }

    /** Begins a member with up to 8 bytes, which are the first ones of the word: a comma, the name and a colon. */
    public void member(long word, int length) {
        reserve(8);
        JsonInput.WORD.set(text, size, word);
        size += length;
    }

    /** Begins a member with 9 to 16 bytes. */
    public void member(long first, long second, int length) {
        reserve(16);
        JsonInput.WORD.set(text, size, first);
        JsonInput.WORD.set(text, size + 8, second);
        size += length;
    }

    /** Begins a member whose name has any length. */
    public void member(JsonRecord record, int member) { append(record.startOf(member)); }

    /** Whether an optional member is written. */
    public static boolean isPresent(Optional<?> value) { return required(value).isPresent(); }

    /** Adds the index of an element to the place of a failure. */
    public static JsonWriteException atElement(JsonWriteException failure, int index) { return failure.within("[" + index + "]"); }

    /** Adds a member to the place of a failure without its name, which is part of the value. */
    public static JsonWriteException atMember(JsonWriteException failure) { return failure.within(".*"); }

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

    public void string(String value) {
        int length = required(value).length();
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
                if (hasHalfPair(value)) throw new JsonWriteException(Json.HALF_PAIR);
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
