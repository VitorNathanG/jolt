package jolt.model;

import java.util.Objects;

/**
 * What one parameter asks for. A type is written with the {@link Class#getName} of its classes and without annotations. An
 * interface and a generic class of the JDK, a library or Jolt have their type arguments, as in the objects that provide them.
 * Other classes, and the bound of a type variable, have none. The remedy is that for a missing object.
 */
public record Dependency(Kind kind, String type, Position position, Remedy remedy) {
    public enum Kind {
        /** The object of exactly this class, or the only resource with this declared type. */
        CLASS,
        /** A reference to the only object that implements an interface. */
        INTERFACE,
        /** The only object that implements an interface, itself instead of a reference to it. */
        DIRECT,
        /** All objects that implement an interface. There can be none. */
        ALL
    }

    /** How the application can provide the type, if the type itself tells. */
    public enum Remedy {
        UNKNOWN(""),
        SETTING("; a setting belongs in a record with @Config"),
        RESOURCE("; declare a @Provides method with exactly this result type");

        private final String text;

        Remedy(String text) { this.text = text; }
    }

    public Dependency {
        Objects.requireNonNull(kind);
        Objects.requireNonNull(type);
        Objects.requireNonNull(position);
        Objects.requireNonNull(remedy);
    }

    public Dependency(Kind kind, String type, Position position) { this(kind, type, position, Remedy.UNKNOWN); }

    /** The end of the message that no object provides the type. */
    String remedyText() { return remedy.text; }
}
