package web;

import jolt.api.Service;
import jolt.json.Json;
import jolt.json.JsonArray;
import jolt.json.JsonException;
import jolt.json.JsonNumber;
import jolt.json.JsonObject;
import jolt.json.JsonString;
import jolt.json.JsonValue;
import jolt.web.BodyCodec;
import jolt.web.BodyDecodeException;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Codec of the application for its own types, which reads and writes the format with {@code jolt.json}. */
@Service
public final class DemoJsonCodec implements BodyCodec {
    @Override
    public String mediaType() { return "application/json; charset=utf-8"; }

    @Override
    public Object decode(byte[] body, String mediaType, Type targetType) {
        if (targetType != DashboardController.EchoInput.class)
            throw new BodyDecodeException("unsupported demo input type " + targetType);
        JsonValue value;
        try {
            value = Json.parse(body);
        } catch (JsonException e) {
            throw new BodyDecodeException("the body is not JSON", e);
        }
        if (!(value instanceof JsonObject(var members)) || !(members.get("message") instanceof JsonString(var message)))
            throw new BodyDecodeException("expected an object with a message");
        return new DashboardController.EchoInput(message);
    }

    @Override
    public byte[] encode(Object body, String mediaType, Type sourceType) {
        if (!(sourceType instanceof ParameterizedType parameterized)
                || parameterized.getRawType() != List.class
                || parameterized.getActualTypeArguments()[0] != DashboardController.EchoOutput.class)
            throw new IllegalArgumentException("unsupported demo output type " + sourceType);
        @SuppressWarnings("unchecked")
        List<DashboardController.EchoOutput> values = (List<DashboardController.EchoOutput>) body;
        return Json.writeUtf8(new JsonArray(values.stream().map(DemoJsonCodec::json).toList()));
    }

    private static JsonValue json(DashboardController.EchoOutput value) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("method", new JsonString(value.method()));
        members.put("message", new JsonString(value.message()));
        members.put("bytes", JsonNumber.of(value.bytes()));
        members.put("calls", JsonNumber.of(value.calls()));
        return new JsonObject(members);
    }
}
