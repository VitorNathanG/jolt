package jolt.model;

import java.util.List;
import java.util.Objects;

/**
 * An object by the {@link Class#getName} of its class, with that of the application class for which it was generated or
 * its own, the interfaces by which others can ask for it, and its constructor dependencies in order.
 */
public record ObjectModel(String type, String origin, List<String> interfaces, List<Dependency> dependencies) {
    public ObjectModel {
        Objects.requireNonNull(type);
        Objects.requireNonNull(origin);
        interfaces = List.copyOf(interfaces);
        dependencies = List.copyOf(dependencies);
    }

    /** Equal for two objects that differ at most in positions. */
    public String wiring() {
        return WiringText.part(type) + WiringText.part(origin) + WiringText.parts(interfaces.stream())
                + WiringText.parts(dependencies.stream().map(Dependency::wiring));
    }
}
