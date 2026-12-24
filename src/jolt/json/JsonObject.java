package jolt.json;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Members in the order of the given map. Objects with the same members in another order are equal. */
public record JsonObject(Map<String, JsonValue> members) implements JsonValue {
    public JsonObject {
        Map<String, JsonValue> copy = new LinkedHashMap<>(members);
        copy.forEach((name, value) -> {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(value, "value");
        });
        members = Collections.unmodifiableMap(copy);
    }
}
