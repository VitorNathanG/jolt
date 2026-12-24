package jolt.model;

import java.util.List;
import java.util.Objects;

/**
 * An object by the {@link Class#getName} of its class, with that of the application class for which it was generated or
 * its own, the interfaces by which others can ask for it, and its constructor dependencies in order. Only a configuration
 * record has settings, one for each parameter of its constructor instead of dependencies.
 */
public record ObjectModel(String type, String origin, List<String> interfaces, List<Dependency> dependencies,
                          List<SettingModel> settings) {
    public ObjectModel {
        Objects.requireNonNull(type);
        Objects.requireNonNull(origin);
        interfaces = List.copyOf(interfaces);
        dependencies = List.copyOf(dependencies);
        settings = List.copyOf(settings);
    }

    public boolean isConfiguration() { return !settings.isEmpty(); }
}
