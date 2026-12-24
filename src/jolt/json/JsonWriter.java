package jolt.json;

import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/** Writes one value. */
final class JsonWriter {
    private final StringBuilder text = new StringBuilder();
    private int depth;

    String write(JsonValue value) {
        append(Objects.requireNonNull(value, "value"));
        return text.toString();
    }

    private void append(JsonValue value) {
        switch (value) {
            case JsonObject(Map<String, JsonValue> members) -> {
                open('{');
                String separator = "";
                for (Map.Entry<String, JsonValue> member : members.entrySet()) {
                    text.append(separator);
                    append(member.getKey());
                    text.append(':');
                    append(member.getValue());
                    separator = ",";
                }
                close('}');
            }
            case JsonArray array -> {
                open('[');
                String separator = "";
                for (JsonValue element : array.elements()) {
                    text.append(separator);
                    append(element);
                    separator = ",";
                }
                close(']');
            }
            case JsonString string -> append(string.value());
            case JsonNumber number -> text.append(number.text());
            case JsonBoolean flag -> text.append(flag.value());
            case JsonNull() -> text.append("null");
        }
    }

    private void open(char bracket) {
        if (depth == Json.MAX_DEPTH) throw new IllegalArgumentException(Json.TOO_DEEP);
        depth++;
        text.append(bracket);
    }

    private void close(char bracket) {
        depth--;
        text.append(bracket);
    }

    private void append(String value) {
        text.append('"');
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            switch (unit) {
                case '"' -> text.append("\\\"");
                case '\\' -> text.append("\\\\");
                case '\b' -> text.append("\\b");
                case '\f' -> text.append("\\f");
                case '\n' -> text.append("\\n");
                case '\r' -> text.append("\\r");
                case '\t' -> text.append("\\t");
                default -> {
                    if (unit < ' ') text.append("\\u").append(HexFormat.of().toHexDigits(unit));
                    else if (!Character.isSurrogate(unit)) text.append(unit);
                    else if (index + 1 < value.length() && Character.isSurrogatePair(unit, value.charAt(index + 1)))
                        text.append(unit).append(value.charAt(++index));
                    else throw new IllegalArgumentException(Json.HALF_PAIR);
                }
            }
        }
        text.append('"');
    }
}
