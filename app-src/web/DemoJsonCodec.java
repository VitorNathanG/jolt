package web;

import jolt.api.BodyCodec;
import jolt.api.BodyDecodeException;
import jolt.api.Service;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Application-local codec that demonstrates the format SPI without adding a JSON dependency. */
@Service
public final class DemoJsonCodec implements BodyCodec {
    @Override
    public String mediaType() { return "application/json; charset=utf-8"; }

    @Override
    public Object decode(byte[] body, String mediaType, Type targetType) {
        if (targetType != DashboardController.EchoInput.class)
            throw new BodyDecodeException("unsupported demo input type " + targetType);
        String json = new String(body, StandardCharsets.UTF_8).strip();
        String prefix = "{\"message\":\"";
        if (!json.startsWith(prefix) || !json.endsWith("\"}"))
            throw new BodyDecodeException("expected a JSON message object");
        return new DashboardController.EchoInput(unescape(json.substring(prefix.length(), json.length() - 2)));
    }

    @Override
    public byte[] encode(Object body, String mediaType, Type sourceType) {
        if (!(sourceType instanceof ParameterizedType parameterized)
                || parameterized.getRawType() != List.class
                || parameterized.getActualTypeArguments()[0] != DashboardController.EchoOutput.class)
            throw new IllegalArgumentException("unsupported demo output type " + sourceType);
        @SuppressWarnings("unchecked")
        List<DashboardController.EchoOutput> values = (List<DashboardController.EchoOutput>) body;
        String json = values.stream().map(DemoJsonCodec::json).collect(java.util.stream.Collectors.joining(",", "[", "]"));
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static String json(DashboardController.EchoOutput value) {
        return "{\"method\":" + string(value.method())
                + ",\"message\":" + string(value.message())
                + ",\"bytes\":" + value.bytes()
                + ",\"calls\":" + value.calls() + "}";
    }

    private static String string(String value) {
        StringBuilder encoded = new StringBuilder("\"");
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            switch (current) {
                case '"' -> encoded.append("\\\"");
                case '\\' -> encoded.append("\\\\");
                case '\b' -> encoded.append("\\b");
                case '\f' -> encoded.append("\\f");
                case '\n' -> encoded.append("\\n");
                case '\r' -> encoded.append("\\r");
                case '\t' -> encoded.append("\\t");
                default -> {
                    if (current < 0x20) encoded.append("\\u%04x".formatted((int) current));
                    else encoded.append(current);
                }
            }
        }
        return encoded.append('"').toString();
    }

    private static String unescape(String value) {
        StringBuilder decoded = new StringBuilder();
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (current == '"' || current < 0x20)
                throw new BodyDecodeException("invalid character in JSON string");
            if (current != '\\') {
                decoded.append(current);
                continue;
            }
            if (++index == value.length()) throw new BodyDecodeException("incomplete JSON escape");
            switch (value.charAt(index)) {
                case '"' -> decoded.append('"');
                case '\\' -> decoded.append('\\');
                case '/' -> decoded.append('/');
                case 'b' -> decoded.append('\b');
                case 'f' -> decoded.append('\f');
                case 'n' -> decoded.append('\n');
                case 'r' -> decoded.append('\r');
                case 't' -> decoded.append('\t');
                case 'u' -> {
                    if (index + 4 >= value.length()) throw new BodyDecodeException("incomplete Unicode escape");
                    try {
                        decoded.append((char) Integer.parseInt(value.substring(index + 1, index + 5), 16));
                    } catch (NumberFormatException e) {
                        throw new BodyDecodeException("invalid Unicode escape", e);
                    }
                    index += 4;
                }
                default -> throw new BodyDecodeException("unsupported JSON escape");
            }
        }
        return decoded.toString();
    }
}
