package jolt.model;

import java.util.Objects;

/**
 * What one constructor parameter asks for. The type of a class is its {@link Class#getName}. An interface is written
 * with its type arguments and without annotations, as in the objects that implement it.
 */
public record Dependency(Kind kind, String type, Position position) {
    public enum Kind {
        /** The object of exactly this class. */
        CLASS,
        /** A reference to the only object that implements an interface. */
        INTERFACE,
        /** The only object that implements an interface, itself instead of a reference to it. */
        DIRECT,
        /** All objects that implement an interface. There can be none. */
        ALL
    }

    public Dependency {
        Objects.requireNonNull(kind);
        Objects.requireNonNull(type);
        Objects.requireNonNull(position);
    }

    String wiring() { return WiringText.part(kind.name()) + WiringText.part(type); }
}
