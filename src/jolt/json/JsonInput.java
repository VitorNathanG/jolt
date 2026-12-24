package jolt.json;

import java.io.ByteArrayOutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads one text from its start to its end. Most strings are read eight bytes at a time. What this cannot read, also every mistake,
 * is read again one character at a time, which alone decides what is rejected.
 */
final class JsonInput {
    static final VarHandle WORD = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    /** Multiplied by a byte, a word with eight times this byte. */
    static final long EACH = 0x0101010101010101L;
    static final long HIGH_BITS = 0x8080808080808080L;
    /** The meaning of each character after a backslash. An u and those that are not allowed have 0. */
    private static final byte[] MEANINGS = new byte[256];
    private static final char END = '\0';
    private static final char REPLACEMENT = '\uFFFD';

    static {
        String kinds = "\"\\/bfnrt";
        String meanings = "\"\\/\b\f\n\r\t";
        for (int index = 0; index < kinds.length(); index++) MEANINGS[kinds.charAt(index)] = (byte) meanings.charAt(index);
    }

    /** UTF-8, in which half of a surrogate pair can have the three bytes of its number if the text comes from a String. */
    private final byte[] text;
    private final boolean hasHalfPairs;
    private int position;
    private int depth;
    /** Used again by all strings with escapes. */
    private byte[] unescaped = {};

    JsonInput(byte[] utf8) { this(utf8, false); }

    private JsonInput(byte[] text, boolean hasHalfPairs) {
        this.text = text;
        this.hasHalfPairs = hasHalfPairs;
    }

    static JsonInput of(String text) {
        return JsonOutput.hasHalfPair(text) ? new JsonInput(withHalfPairs(text), true)
                : new JsonInput(text.getBytes(StandardCharsets.UTF_8), false);
    }

    private static byte[] withHalfPairs(String text) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(text.length());
        for (int index = 0; index < text.length(); index++) {
            int code = text.codePointAt(index);
            bytes.writeBytes(isHalf(code)
                    ? new byte[] {(byte) (0xE0 | code >> 12), (byte) (0x80 | code >> 6 & 0x3F), (byte) (0x80 | code & 0x3F)}
                    : Character.toString(code).getBytes(StandardCharsets.UTF_8));
            index += Character.charCount(code) - 1;
        }
        return bytes.toByteArray();
    }

    /** Must be called before the value is read. */
    void begin() {
        if (text.length >= 3 && text[0] == (byte) 0xEF && text[1] == (byte) 0xBB && text[2] == (byte) 0xBF)
            throw failure(0, "a byte order mark is not allowed");
    }

    /** Must be called after the value is read. */
    void end() {
        skipSpace();
        if (position < text.length) throw failure(position, "expected the end of the text");
    }

    JsonValue value() {
        skipSpace();
        return switch (current()) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> new JsonString(string());
            case 't' -> literal("true", new JsonBoolean(true));
            case 'f' -> literal("false", new JsonBoolean(false));
            case 'n' -> literal("null", new JsonNull());
            case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> new JsonNumber(number());
            default -> throw noValue();
        };
    }

    private JsonObject object() {
        open();
        Map<String, JsonValue> members = new LinkedHashMap<>();
        while (hasNext(members.isEmpty(), '}')) members.put(name(members), value());
        return new JsonObject(members);
    }

    private JsonArray array() {
        open();
        List<JsonValue> elements = new ArrayList<>();
        while (hasNext(elements.isEmpty(), ']')) elements.add(value());
        return new JsonArray(elements);
    }

    private void open() {
        if (depth == Json.MAX_DEPTH) throw failure(position, Json.TOO_DEEP);
        depth++;
        position++;
    }

    /** Passes the closing bracket, or what is before the next element or member. */
    private boolean hasNext(boolean first, char closing) {
        skipSpace();
        if (current() == closing) {
            depth--;
            position++;
            return false;
        }
        if (first) return true;
        if (current() != ',') throw failure(position, "expected a comma or " + closing);
        position++;
        return true;
    }

    /** Reads a name with its colon, which must not be among the earlier ones. */
    private String name(Map<String, ?> earlier) {
        skipSpace();
        int start = position;
        if (current() != '"') throw failure(position, follows('{') ? "expected a name or }" : "expected a name");
        String name = string();
        if (earlier.containsKey(name)) throw failure(start, "a name occurs twice in an object");
        skipSpace();
        if (current() != ':') throw failure(position, "expected a colon");
        position++;
        return name;
    }

    private JsonException noValue() {
        return failure(position, follows('[') ? "expected a value or ]" : "expected a value");
    }

    /** Whether only white space is between the character and the position. */
    private boolean follows(char character) {
        int before = position - 1;
        while (before >= 0 && isSpace(text[before])) before--;
        return before >= 0 && text[before] == character;
    }

    private <T> T literal(String word, T value) {
        for (int index = 0; index < word.length(); index++, position++)
            if (current() != word.charAt(index)) throw failure(position, "expected " + word);
        return value;
    }

    private String number() {
        int start = position;
        if (current() == '-') position++;
        if (current() == '0') position++;
        else passDigits(start);
        if (current() == '.') {
            passInNumber(start);
            passDigits(start);
        }
        if (current() == 'e' || current() == 'E') {
            passInNumber(start);
            if (current() == '+' || current() == '-') passInNumber(start);
            passDigits(start);
        }
        return new String(text, start, position - start, StandardCharsets.ISO_8859_1);
    }

    private void passDigits(int start) {
        if (!isDigit(current())) throw failure(position, "expected a digit");
        while (isDigit(current())) passInNumber(start);
    }

    private void passInNumber(int start) {
        if (position - start == JsonNumber.MAX_LENGTH) throw failure(start, JsonNumber.TOO_LONG);
        position++;
    }

    private static boolean isDigit(char character) { return character >= '0' && character <= '9'; }

    /** The position is that of the opening quote. */
    private String string() {
        int start = position + 1;
        int at = start;
        while (at <= text.length - 8) {
            long units = (long) WORD.get(text, at);
            long found = special(units) | units & HIGH_BITS;
            if (found == 0) {
                at += 8;
                continue;
            }
            at += Long.numberOfTrailingZeros(found) >>> 3;
            if (text[at] != '"') break;
            position = at + 1;
            return new String(text, start, at - start, StandardCharsets.ISO_8859_1);
        }
        at = nextSpecial(text, at);
        String value = null;
        if (at < text.length && text[at] == '"') {
            position = at + 1;
            value = decoded(text, start, at);
        } else if (at < text.length && text[at] == '\\') value = withEscapes(start, at);
        return value == null ? exactString(start) : value;
    }

    /** The highest bit of the first byte that is a quote, a backslash or a control character. Later bits can be wrong. */
    static long special(long units) {
        long quotes = units ^ EACH * '"';
        long slashes = units ^ EACH * '\\';
        return ((quotes - EACH) & ~quotes | (slashes - EACH) & ~slashes | (units - EACH * ' ') & ~units) & HIGH_BITS;
    }

    private static int nextSpecial(byte[] text, int from) {
        int at = from;
        while (at <= text.length - 8) {
            long found = special((long) WORD.get(text, at));
            if (found != 0) return at + (Long.numberOfTrailingZeros(found) >>> 3);
            at += 8;
        }
        while (at < text.length && text[at] != '"' && text[at] != '\\' && (text[at] < 0 || text[at] >= ' ')) at++;
        return at;
    }

    /** Null if the bytes are perhaps not valid. */
    private static String decoded(byte[] bytes, int start, int end) {
        String value = new String(bytes, start, end - start, StandardCharsets.UTF_8);
        return value.indexOf(REPLACEMENT) < 0 ? value : null;
    }

    /**
     * Null for a mistake, if the string has an escape for half of a surrogate pair without one for the other half, and if it has the
     * character that stands for bytes that are not valid.
     */
    private String withEscapes(int start, int firstEscape) {
        byte[] text = this.text;
        byte[] target = unescaped;
        int size = 0;
        int from = start;
        int at = firstEscape;
        while (true) {
            int count = at - from;
            // The largest escape has four bytes.
            if (count + 4L > target.length - size)
                target = Arrays.copyOf(target, JsonOutput.grownLength(target.length, size + count + 4L));
            System.arraycopy(text, from, target, size, count);
            size += count;
            if (at == text.length || text[at] != '\\') break;
            if (at + 1 == text.length) return null;
            byte meaning = MEANINGS[text[at + 1] & 0xFF];
            if (meaning != 0) {
                target[size++] = meaning;
                from = at + 2;
            } else {
                int code = escapedUnit(at);
                from = at + 6;
                if (Character.isHighSurrogate((char) code)) {
                    int low = escapedUnit(from);
                    if (low < 0 || !Character.isLowSurrogate((char) low)) return null;
                    code = Character.toCodePoint((char) code, (char) low);
                    from += 6;
                } else if (code < 0 || Character.isLowSurrogate((char) code)) return null;
                size = append(target, size, code);
            }
            at = nextSpecial(text, from);
        }
        unescaped = target;
        if (at == text.length || text[at] != '"') return null;
        position = at + 1;
        return decoded(target, 0, size);
    }

    /** The number in an escape with u at the place, or -1. */
    private int escapedUnit(int place) {
        if (place > text.length - 6 || text[place] != '\\' || text[place + 1] != 'u') return -1;
        int code = 0;
        for (int index = place + 2; index < place + 6; index++) {
            int digit = Character.digit(text[index], 16);
            if (digit < 0) return -1;
            code = code << 4 | digit;
        }
        return code;
    }

    private static int append(byte[] target, int size, int code) {
        if (code < 0x80) {
            target[size] = (byte) code;
            return size + 1;
        }
        int at = size;
        if (code < 0x800) target[at++] = (byte) (0xC0 | code >> 6);
        else {
            if (code < 0x10000) target[at++] = (byte) (0xE0 | code >> 12);
            else {
                target[at++] = (byte) (0xF0 | code >> 18);
                target[at++] = (byte) (0x80 | code >> 12 & 0x3F);
            }
            target[at++] = (byte) (0x80 | code >> 6 & 0x3F);
        }
        target[at++] = (byte) (0x80 | code & 0x3F);
        return at;
    }

    /** Reads one character at a time, and reports the first mistake. */
    private String exactString(int start) {
        position = start;
        StringBuilder value = new StringBuilder();
        while (current() != '"') {
            int place = position;
            int code = character(place, "wrong escape");
            if (isHalf(code)) {
                int second = Character.isHighSurrogate((char) code) ? character(place, Json.HALF_PAIR) : code;
                if (!isHalf(second) || !Character.isSurrogatePair((char) code, (char) second))
                    throw failure(place, Json.HALF_PAIR);
                code = Character.toCodePoint((char) code, (char) second);
            }
            value.appendCodePoint(code);
        }
        position++;
        return value.toString();
    }

    private static boolean isHalf(int code) { return code >= Character.MIN_SURROGATE && code <= Character.MAX_SURROGATE; }

    /**
     * Reads a character or an escape. A mistake has the given place and reason, except for a control character at that place,
     * bytes that are not valid and the end of the text.
     */
    private int character(int place, String reason) {
        if (position == text.length) throw failure(position, "expected a closing quote");
        byte unit = text[position];
        if (unit < 0) return codePoint();
        if (unit < ' ') throw failure(place, place == position ? "a control character must be an escape" : reason);
        position++;
        if (unit != '\\') return unit;
        byte kind = afterBackslash();
        if (kind != 'u') {
            byte meaning = MEANINGS[kind & 0xFF];
            if (meaning == 0) throw failure(place, reason);
            return meaning;
        }
        int code = 0;
        for (int count = 0; count < 4; count++) {
            byte digit = afterBackslash();
            if (!HexFormat.isHexDigit(digit)) throw failure(place, reason);
            code = code << 4 | HexFormat.fromHexDigit(digit);
        }
        return code;
    }

    private byte afterBackslash() {
        if (position == text.length) throw failure(position, "expected the rest of an escape");
        return text[position++];
    }

    /** Reads a character that has several bytes. */
    private int codePoint() {
        int first = text[position] & 0xFF;
        int length = first >= 0xF0 ? 4 : first >= 0xE0 ? 3 : 2;
        int code = first & 0xFF >> length + 1;
        for (int index = 1; index < length; index++) {
            int next = index < text.length - position ? text[position + index] : 0;
            if ((next & 0xC0) != 0x80) throw failure(position, "not valid UTF-8");
            code = code << 6 | next & 0x3F;
        }
        int smallest = length == 2 ? 0x80 : length == 3 ? 0x800 : 0x10000;
        if (first < 0xC0 || first >= 0xF8 || code < smallest || code > Character.MAX_CODE_POINT || isHalf(code) && !hasHalfPairs)
            throw failure(position, "not valid UTF-8");
        position += length;
        return code;
    }

    private void skipSpace() {
        while (position < text.length && isSpace(text[position])) position++;
    }

    private static boolean isSpace(byte unit) { return unit == ' ' || unit == '\n' || unit == '\r' || unit == '\t'; }

    /**
     * The byte at the position. NUL stands for the end and for bytes of other characters than ASCII, because no rule accepts it
     * outside of strings. Only the position tells whether the text has ended.
     */
    private char current() { return position < text.length && text[position] > 0 ? (char) text[position] : END; }

    /** Finds the line and column only now, so that other texts need no count of them. A column has one UTF-16 unit. */
    private JsonException failure(int place, String reason) {
        int line = 1;
        int column = 1;
        for (int index = 0; index < place; index++) {
            int unit = text[index] & 0xFF;
            if (unit == '\n') {
                line++;
                column = 1;
            } else if (unit >= 0xF0) column += 2;
            else if ((unit & 0xC0) != 0x80) column++;
        }
        return new JsonException("line " + line + ", column " + column + ": " + reason);
    }
}
