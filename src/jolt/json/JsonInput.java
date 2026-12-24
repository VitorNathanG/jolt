package jolt.json;

import java.io.ByteArrayOutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Reads one text from its start to its end. Its public methods are only for generated code. Those that read a value also pass the white
 * space before it, and throw a JsonException if the next value has another type.
 *
 * <p>Most strings are read eight bytes at a time. What this cannot read, also every mistake, is read again one character at a time, which
 * alone decides what is rejected.
 */
public final class JsonInput {
    static final VarHandle WORD = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    /** Multiplied by a byte, a word with eight times this byte. */
    static final long EACH = 0x0101010101010101L;
    static final long HIGH_BITS = 0x8080808080808080L;
    /** The meaning of each character after a backslash. An u and those that are not allowed have 0. */
    private static final byte[] MEANINGS = new byte[256];
    private static final char END = '\0';
    private static final byte[] NO_BYTES = {};
    private static final char[] NO_UNITS = {};
    /** The bytes of the words, the first one in the lowest bits. */
    static final long TRUE = 0x65757274L;
    static final long FALSE = 0x65736C6166L;
    /** All decimal numbers with so many digits fit into a long. */
    private static final int LONG_DIGITS = 18;
    /** All integers up to this one, and all powers below, are exact as a double, so that one division of them rounds correctly. */
    private static final long LARGEST_EXACT = 1L << 53;
    private static final double[] POWERS_OF_TEN = {1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14,
            1e15, 1e16, 1e17, 1e18};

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
    private int startOfName;
    /** The digits of the last number that {@link #passShortDecimal} passed, and how many of them follow the point. */
    private long digits;
    private int scale;
    /** Used again by all strings with escapes. */
    private byte[] unescaped = NO_BYTES;
    /** Used again by all strings with characters outside of ASCII. */
    private char[] units = NO_UNITS;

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

    public JsonValue value() {
        return switch (next()) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> new JsonString(quoted());
            case 't' -> literal("true", new JsonBoolean(true));
            case 'f' -> literal("false", new JsonBoolean(false));
            case 'n' -> literal("null", new JsonNull());
            case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> new JsonNumber(number());
            default -> throw noValue();
        };
    }

    public String string() {
        if (next() != '"') throw noValue("expected a string");
        return quoted();
    }

    public boolean booleanValue() {
        if (isNext(position, TRUE, 4)) {
            position += 4;
            return true;
        }
        if (isNext(position, FALSE, 5)) {
            position += 5;
            return false;
        }
        return switch (next()) {
            case 't' -> literal("true", true);
            case 'f' -> literal("false", false);
            default -> throw noValue("expected true or false");
        };
    }

    public int intValue() { return (int) integer(Integer.MIN_VALUE, Integer.MAX_VALUE, "expected an int"); }

    public long longValue() { return integer(Long.MIN_VALUE, Long.MAX_VALUE, "expected a long"); }

    private long integer(long smallest, long largest, String expectation) {
        byte[] text = this.text;
        int start = startOfNumber();
        int first = text[start] == '-' ? start + 1 : start;
        int at = first;
        long value = 0;
        if (at <= text.length - 8) {
            long digits = (long) WORD.get(text, at) ^ EACH * '0';
            // The highest bit of the first byte that is no digit. Later bits can be wrong.
            long others = (digits + EACH * (0x7F - 9) | digits) & HIGH_BITS;
            int count = Long.numberOfTrailingZeros(others) >>> 3;
            if (count > 0) {
                // Adds neighbours, then pairs, then groups of four. The missing digits before the number are zeros.
                digits <<= 64 - count * 8;
                digits = digits * 10 + (digits >>> 8) & 0x00FF00FF00FF00FFL;
                digits = digits * 100 + (digits >>> 16) & 0x0000FFFF0000FFFFL;
                value = digits * 10000 + (digits >>> 32) & 0xFFFFFFFFL;
                at += count;
            }
        }
        while (at < text.length && text[at] >= '0' && text[at] <= '9') value = value * 10 + text[at++] - '0';
        if (at == first || at - first > LONG_DIGITS || text[first] == '0' && at - first > 1
                || at < text.length && (text[at] == '.' || (text[at] | 0x20) == 'e')) value = otherInteger(start, expectation);
        else {
            position = at;
            if (first > start) value = -value;
        }
        if (value < smallest || value > largest) throw failure(start, expectation);
        return value;
    }

    /** Reads a number in any form, such as 1.0 or 1e2. */
    private long otherInteger(int start, String expectation) {
        return new JsonNumber(number()).toLong().orElseThrow(() -> failure(start, expectation));
    }

    /** Rounds to the nearest double. */
    public double doubleValue() {
        int start = startOfNumber();
        if (passShortDecimal(start) && digits <= LARGEST_EXACT) {
            double value = digits / POWERS_OF_TEN[scale];
            return text[start] == '-' ? -value : value;
        }
        position = start;
        return new JsonNumber(number()).toDouble().orElseThrow(() -> failure(start, "expected a double"));
    }

    public BigDecimal decimal() {
        int start = startOfNumber();
        if (passShortDecimal(start)) return BigDecimal.valueOf(text[start] == '-' ? -digits : digits, scale);
        position = start;
        return new JsonNumber(number()).toBigDecimal().filter(JsonOutput::isAllowed)
                .orElseThrow(() -> failure(start, "expected " + JsonOutput.ALLOWED_DECIMAL));
    }

    private int startOfNumber() {
        char first = next();
        if (first != '-' && !isDigit(first)) throw noValue("expected a number");
        return position;
    }

    /** Passes a number without an exponent whose digits fit into a long. Otherwise, the position has no meaning. */
    private boolean passShortDecimal(int start) {
        byte[] text = this.text;
        int first = text[start] == '-' ? start + 1 : start;
        int at = first;
        long value = 0;
        while (at < text.length && text[at] >= '0' && text[at] <= '9') value = value * 10 + text[at++] - '0';
        int count = at - first;
        if (count == 0 || count > 1 && text[first] == '0') return false;
        int fraction = 0;
        if (at < text.length && text[at] == '.') {
            int point = at++;
            while (at < text.length && text[at] >= '0' && text[at] <= '9') value = value * 10 + text[at++] - '0';
            fraction = at - point - 1;
            if (fraction == 0) return false;
        }
        if (count + fraction > LONG_DIGITS || at < text.length && (text[at] | 0x20) == 'e') return false;
        digits = value;
        scale = fraction;
        position = at;
        return true;
    }

    public UUID uuid() {
        // The parser also accepts groups of other lengths.
        return converted("expected a UUID", text -> {
            UUID value = UUID.fromString(text);
            if (!value.toString().equalsIgnoreCase(text)) throw new IllegalArgumentException();
            return value;
        });
    }

    public URI uri() { return converted("expected a URI", URI::create); }

    public Duration duration() { return converted("expected a duration such as PT1.5S", Duration::parse); }

    public Instant instant() { return converted("expected a time such as 2026-01-31T12:00:00Z", Instant::parse); }

    public LocalDate date() { return converted("expected a date such as 2026-01-31", LocalDate::parse); }

    private <T> T converted(String expectation, Function<String, T> conversion) {
        skipSpace();
        int start = position;
        String value = string();
        try {
            return conversion.apply(value);
        } catch (IllegalArgumentException | DateTimeException e) {
            throw failure(start, expectation);
        }
    }

    /** Reads the name of a constant, which must be in the map. */
    public <E extends Enum<E>> E constant(Map<String, E> constants) {
        skipSpace();
        int start = position;
        E constant = constants.get(string());
        if (constant == null) throw failure(start, "expected one of the allowed names");
        return constant;
    }

    /** The constants of an enum by their names. */
    public static <E extends Enum<E>> Map<String, E> constants(E[] values) {
        Map<String, E> constants = new HashMap<>();
        for (E value : values) constants.put(value.name(), value);
        return constants;
    }

    /** Whether the next value is null, which is passed only then. */
    public boolean passedNull() {
        return next() == 'n' && literal("null", true);
    }

    /** Begins an object, and returns the place of its bracket. */
    public int openObject() {
        if (next() != '{') throw noValue("expected an object");
        open();
        return position - 1;
    }

    public void openArray() {
        if (next() != '[') throw noValue("expected an array");
        open();
    }

    /** Whether the array has another element after so many. */
    public boolean hasElement(int count) { return hasNext(count == 0, ']'); }

    /** Whether the object has another member after those in the map. */
    public boolean hasMember(Map<String, ?> earlier) { return hasNext(earlier.isEmpty(), '}'); }

    /** Passes the closing bracket of an object if it is next, without white space. */
    public boolean passedEndOfObject() {
        if (position == text.length || text[position] != '}') return false;
        position++;
        depth--;
        return true;
    }

    /** Passes up to 8 bytes if they are next. They are the first ones of the word. */
    public boolean passed(long word, int length) {
        if (!isNext(position, word, length)) return false;
        position += length;
        return true;
    }

    /** Passes 9 to 16 bytes if they are next. */
    public boolean passed(long first, long second, int length) {
        if (!isNext(position, first, 8) || !isNext(position + 8, second, length - 8)) return false;
        position += length;
        return true;
    }

    private boolean isNext(int place, long word, int length) {
        if (place <= text.length - 8) return ((long) WORD.get(text, place) ^ word) << 64 - length * 8 == 0;
        if (place > text.length - length) return false;
        for (int index = 0; index < length; index++)
            if (text[place + index] != (byte) (word >>> index * 8)) return false;
        return true;
    }

    /** Passes the start of a member if it is next. The first one of an object begins without a comma. */
    public boolean passed(JsonRecord record, int member, boolean first) {
        byte[] expected = record.startOf(member);
        int from = first ? 1 : 0;
        if (text.length - position < expected.length - from
                || !Arrays.equals(text, position, position + expected.length - from, expected, from, expected.length)) return false;
        position += expected.length - from;
        return true;
    }

    /** The other members after those whose bits are set. */
    public JsonMembers members(JsonRecord record, long found) { return new JsonMembers(this, record, found); }

    /**
     * The exception for a failed constructor whose values are in the object that begins at the place. It is a mistake in the text
     * without the message of the constructor, which can contain a value, if the constructor does not allow the values.
     */
    public RuntimeException rejected(int start, RuntimeException failure) {
        return failure instanceof IllegalArgumentException || failure instanceof DateTimeException || failure instanceof JsonException
                ? failure(start, "the values are not allowed") : failure;
    }

    public static Object[] grown(Object[] elements) { return Arrays.copyOf(elements, elements.length * 2); }

    public static List<?> list(Object[] elements, int size) { return List.of(Arrays.copyOf(elements, size)); }

    /** Adds the index of an element to the place of a mistake, unless it is negative. */
    public static JsonException atElement(JsonException mistake, int index) {
        return index < 0 ? mistake : mistake.within("[" + index + "]");
    }

    /** Adds a member to the place of a mistake without its name, which comes from the text, unless the number is negative. */
    public static JsonException atMember(JsonException mistake, int member) {
        return member < 0 ? mistake : mistake.within(".*");
    }

    private JsonObject object() {
        open();
        Map<String, JsonValue> members = new LinkedHashMap<>();
        while (hasMember(members)) members.put(name(members), value());
        return new JsonObject(members);
    }

    private JsonArray array() {
        open();
        List<JsonValue> elements = new ArrayList<>();
        while (hasElement(elements.size())) elements.add(value());
        return new JsonArray(elements);
    }

    private void open() {
        if (depth == Json.MAX_DEPTH) throw failure(position, Json.TOO_DEEP);
        depth++;
        position++;
    }

    /** Passes the closing bracket, or what is before the next element or member. */
    boolean hasNext(boolean first, char closing) {
        char next = next();
        if (next == closing) {
            depth--;
            position++;
            return false;
        }
        if (first) return true;
        if (next != ',') throw failure(position, "expected a comma or " + closing);
        position++;
        return true;
    }

    /** Reads a name with its colon, which must not be among the earlier ones. */
    public String name(Map<String, ?> earlier) {
        String name = name();
        if (earlier.containsKey(name)) throw repeatedName();
        passColon();
        return name;
    }

    /** Reads a name without its colon. */
    String name() {
        skipSpace();
        startOfName = position;
        if (current() != '"') throw failure(position, follows('{') ? "expected a name or }" : "expected a name");
        return quoted();
    }

    /** The mistake that the last name is not the first one of its kind. */
    JsonException repeatedName() { return failure(startOfName, "a name occurs twice in an object"); }

    void passColon() {
        if (next() != ':') throw failure(position, "expected a colon");
        position++;
    }

    /** A mistake at the last character that was passed. */
    JsonException failureAtEnd(String reason) { return failure(position - 1, reason); }

    private JsonException noValue() {
        return failure(position, follows('[') ? "expected a value or ]" : "expected a value");
    }

    /** The mistake that the next value has another type, or that there is none. */
    private JsonException noValue(String expectation) {
        return switch (current()) {
            case '{', '[', '"', 't', 'f', 'n', '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> failure(position, expectation);
            default -> noValue();
        };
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
    private String quoted() {
        byte[] text = this.text;
        int start = position + 1;
        int at = start;
        while (at <= text.length - 8) {
            long word = (long) WORD.get(text, at);
            long found = special(word) | word & HIGH_BITS;
            if (found != 0) {
                at += Long.numberOfTrailingZeros(found) >>> 3;
                break;
            }
            at += 8;
        }
        while (at < text.length && text[at] >= ' ' && text[at] != '"' && text[at] != '\\') at++;
        if (at == text.length || text[at] != '"') return otherString(start, at);
        position = at + 1;
        return new String(text, start, at - start, StandardCharsets.ISO_8859_1);
    }

    /** Reads a string with escapes or other characters than ASCII, of which the first one is at the place, or with a mistake. */
    private String otherString(int start, int first) {
        int at = nextSpecial(text, first);
        String value = null;
        if (at < text.length && text[at] == '"') {
            position = at + 1;
            value = decoded(text, start, at);
        } else if (at < text.length && text[at] == '\\') value = withEscapes(start, at, at == first);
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

    /** Null if the bytes are not valid. */
    private String decoded(byte[] bytes, int start, int end) {
        if (units.length < end - start) units = new char[JsonOutput.grownLength(units.length, end - start)];
        char[] units = this.units;
        int size = 0;
        int at = start;
        while (at < end) {
            if (at <= end - 8) {
                long word = (long) WORD.get(bytes, at);
                if ((word & HIGH_BITS) == 0) {
                    units[size] = (char) (word & 0xFF);
                    units[size + 1] = (char) (word >>> 8 & 0xFF);
                    units[size + 2] = (char) (word >>> 16 & 0xFF);
                    units[size + 3] = (char) (word >>> 24 & 0xFF);
                    units[size + 4] = (char) (word >>> 32 & 0xFF);
                    units[size + 5] = (char) (word >>> 40 & 0xFF);
                    units[size + 6] = (char) (word >>> 48 & 0xFF);
                    units[size + 7] = (char) (word >>> 56);
                    size += 8;
                    at += 8;
                    continue;
                }
            }
            int first = bytes[at++];
            if (first >= 0) {
                units[size++] = (char) first;
                continue;
            }
            int length = first >= (byte) 0xF0 ? 3 : first >= (byte) 0xE0 ? 2 : 1;
            if (first < (byte) 0xC2 || first > (byte) 0xF4 || at > end - length) return null;
            int code = first & 0x3F >> length;
            for (int index = 0; index < length; index++) {
                byte next = bytes[at++];
                if (next >= (byte) 0xC0) return null;
                code = code << 6 | next & 0x3F;
            }
            if (length == 1) units[size++] = (char) code;
            else if (length == 2) {
                if (code < 0x800 || isHalf(code)) return null;
                units[size++] = (char) code;
            } else {
                if (code < 0x10000 || code > Character.MAX_CODE_POINT) return null;
                units[size++] = Character.highSurrogate(code);
                units[size++] = Character.lowSurrogate(code);
            }
        }
        return new String(units, 0, size);
    }

    /** Null for a mistake, and if the string has an escape for half of a surrogate pair without one for the other half. */
    private String withEscapes(int start, int firstEscape, boolean isAscii) {
        byte[] text = this.text;
        int at = firstEscape;
        int size = at - start;
        byte[] target = withRoom(unescaped, size);
        System.arraycopy(text, start, target, 0, size);
        // Has the highest bit of a byte if one of the characters is not in ASCII.
        long seen = isAscii ? 0 : HIGH_BITS;
        while (true) {
            target = withRoom(target, size);
            if (at <= text.length - 8) {
                long word = (long) WORD.get(text, at);
                WORD.set(target, size, word);
                long found = special(word);
                int count = found == 0 ? 8 : Long.numberOfTrailingZeros(found) >>> 3;
                seen |= found == 0 ? word : word & (1L << count * 8) - 1;
                at += count;
                size += count;
                if (found == 0) continue;
            }
            if (at == text.length) return null;
            byte unit = text[at];
            if (unit == '"') break;
            if (unit != '\\') {
                if (unit >= 0 && unit < ' ') return null;
                seen |= unit;
                target[size++] = unit;
                at++;
                continue;
            }
            if (at + 1 == text.length) return null;
            byte meaning = MEANINGS[text[at + 1] & 0xFF];
            if (meaning != 0) {
                target[size++] = meaning;
                at += 2;
                continue;
            }
            int code = escapedUnit(at);
            at += 6;
            if (Character.isHighSurrogate((char) code)) {
                int low = escapedUnit(at);
                if (low < 0 || !Character.isLowSurrogate((char) low)) return null;
                code = Character.toCodePoint((char) code, (char) low);
                at += 6;
            } else if (code < 0 || Character.isLowSurrogate((char) code)) return null;
            if (code >= 0x80) seen = HIGH_BITS;
            size = append(target, size, code);
        }
        unescaped = target;
        position = at + 1;
        return (seen & HIGH_BITS) == 0 ? new String(target, 0, size, StandardCharsets.ISO_8859_1) : decoded(target, 0, size);
    }

    /** The buffer, or a larger copy, with room for a word and an escape after it, which has up to four bytes. */
    private static byte[] withRoom(byte[] buffer, int size) {
        return size <= buffer.length - 12 ? buffer : Arrays.copyOf(buffer, JsonOutput.grownLength(buffer.length, size + 12L));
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
            if ((next & 0xC0) != 0x80) throw mistake(position, "not valid UTF-8");
            code = code << 6 | next & 0x3F;
        }
        int smallest = length == 2 ? 0x80 : length == 3 ? 0x800 : 0x10000;
        if (first < 0xC0 || first >= 0xF8 || code < smallest || code > Character.MAX_CODE_POINT || isHalf(code) && !hasHalfPairs)
            throw mistake(position, "not valid UTF-8");
        position += length;
        return code;
    }

    /** Skips white space, and returns the current character. */
    private char next() {
        if (position < text.length && text[position] > ' ') return (char) text[position];
        skipSpace();
        return current();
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

    /** Bytes that are not valid are the mistake at the position, whatever was expected there. */
    private JsonException failure(int place, String reason) {
        if (place == position && place < text.length && text[place] < 0) codePoint();
        return mistake(place, reason);
    }

    /** Finds the line and column only now, so that other texts need no count of them. A column has one UTF-16 unit. */
    private JsonException mistake(int place, String reason) {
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
        return new JsonException("line " + line + ", column " + column, reason);
    }
}
