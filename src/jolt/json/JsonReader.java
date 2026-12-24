package jolt.json;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads one text from its start to its end. */
final class JsonReader {
    private static final char END = '\0';

    private final String text;
    private int position;
    private int depth;

    JsonReader(String text) { this.text = text; }

    JsonValue read() {
        if (text.startsWith("\uFEFF")) throw failure(0, "a byte order mark is not allowed");
        JsonValue value = value("expected a value");
        skipSpace();
        if (position < text.length()) throw failure(position, "expected the end of the text");
        return value;
    }

    private JsonValue value(String expectation) {
        skipSpace();
        return switch (current()) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> new JsonString(string());
            case 't' -> literal("true", new JsonBoolean(true));
            case 'f' -> literal("false", new JsonBoolean(false));
            case 'n' -> literal("null", new JsonNull());
            case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> number();
            default -> throw failure(position, expectation);
        };
    }

    private JsonObject object() {
        open();
        Map<String, JsonValue> members = new LinkedHashMap<>();
        skipSpace();
        if (current() != '}') {
            readMember(members, "expected a name or }");
            while (hasNext('}')) readMember(members, "expected a name");
        }
        close();
        return new JsonObject(members);
    }

    private void readMember(Map<String, JsonValue> members, String expectation) {
        skipSpace();
        int start = position;
        if (current() != '"') throw failure(position, expectation);
        String name = string();
        if (members.containsKey(name)) throw failure(start, "a name occurs twice in an object");
        skipSpace();
        if (current() != ':') throw failure(position, "expected a colon");
        position++;
        members.put(name, value("expected a value"));
    }

    private JsonArray array() {
        open();
        List<JsonValue> elements = new ArrayList<>();
        skipSpace();
        if (current() != ']') {
            elements.add(value("expected a value or ]"));
            while (hasNext(']')) elements.add(value("expected a value"));
        }
        close();
        return new JsonArray(elements);
    }

    private void open() {
        if (depth == Json.MAX_DEPTH) throw failure(position, Json.TOO_DEEP);
        depth++;
        position++;
    }

    private void close() {
        depth--;
        position++;
    }

    /** Passes a comma, or stops at the closing bracket. */
    private boolean hasNext(char closing) {
        skipSpace();
        if (current() == closing) return false;
        if (current() != ',') throw failure(position, "expected a comma or " + closing);
        position++;
        return true;
    }

    private JsonValue literal(String word, JsonValue value) {
        for (int index = 0; index < word.length(); index++, position++)
            if (current() != word.charAt(index)) throw failure(position, "expected " + word);
        return value;
    }

    private JsonNumber number() {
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
        return new JsonNumber(text.substring(start, position));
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

    private String string() {
        position++;
        StringBuilder value = new StringBuilder();
        while (current() != '"') {
            int start = position;
            char unit = unit(start, "wrong escape");
            value.append(unit);
            if (Character.isLowSurrogate(unit)) throw failure(start, Json.HALF_PAIR);
            if (!Character.isHighSurrogate(unit)) continue;
            char second = unit(start, Json.HALF_PAIR);
            if (!Character.isLowSurrogate(second)) throw failure(start, Json.HALF_PAIR);
            value.append(second);
        }
        position++;
        return value.toString();
    }

    /**
     * Reads a character or an escape. A mistake has the given place and reason, except for a control character at that place
     * and the end of the text.
     */
    private char unit(int place, String reason) {
        if (position == text.length()) throw failure(position, "expected a closing quote");
        char character = text.charAt(position);
        if (character < ' ')
            throw failure(place, place == position ? "a control character must be an escape" : reason);
        position++;
        if (character != '\\') return character;
        char kind = afterBackslash();
        return switch (kind) {
            case '"', '\\', '/' -> kind;
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> {
                int code = 0;
                for (int count = 0; count < 4; count++) {
                    char digit = afterBackslash();
                    if (!HexFormat.isHexDigit(digit)) throw failure(place, reason);
                    code = code << 4 | HexFormat.fromHexDigit(digit);
                }
                yield (char) code;
            }
            default -> throw failure(place, reason);
        };
    }

    private char afterBackslash() {
        if (position == text.length()) throw failure(position, "expected the rest of an escape");
        return text.charAt(position++);
    }

    private void skipSpace() {
        while (current() == ' ' || current() == '\t' || current() == '\n' || current() == '\r') position++;
    }

    /** NUL stands for the end, because no rule accepts it. Only the position tells whether the text has ended. */
    private char current() { return position < text.length() ? text.charAt(position) : END; }

    /** Finds the line and column only now, so that a text without a mistake is read once. */
    private JsonException failure(int place, String reason) {
        int line = 1;
        int lineStart = 0;
        for (int index = 0; index < place; index++) {
            if (text.charAt(index) != '\n') continue;
            line++;
            lineStart = index + 1;
        }
        return new JsonException("line " + line + ", column " + (place - lineStart + 1) + ": " + reason);
    }
}
