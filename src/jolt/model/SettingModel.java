package jolt.model;

import java.util.Objects;

/** A setting that a component of a configuration record reads, with the environment variable that can have it. */
public record SettingModel(String key, String variable, Position position) {
    public SettingModel {
        Objects.requireNonNull(key);
        Objects.requireNonNull(variable);
        Objects.requireNonNull(position);
    }
}
