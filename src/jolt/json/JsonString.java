package jolt.json;

import java.util.Objects;

/** A text. One with half of a surrogate pair cannot be written. */
public record JsonString(String value) implements JsonValue {
    public JsonString { Objects.requireNonNull(value, "value"); }
}
