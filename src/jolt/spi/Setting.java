package jolt.spi;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * What one component of a configuration record, or one value of a request, asks for: its name, the type of its value or
 * elements, and its default.
 */
public record Setting(String name, Type type, Shape shape, Optional<String> defaultText) {
    /** Whether it receives the value itself, an Optional, or a List. */
    public enum Shape { ONE, OPTIONAL, LIST }

    public sealed interface Type {
        /** The name in messages, where a wrapper class can stand for a primitive type. */
        String nameIn(Shape shape);
    }

    public enum Basic implements Type {
        STRING("String"), BOOLEAN("boolean", "Boolean"), INT("int", "Integer"), LONG("long", "Long"),
        DOUBLE("double", "Double"), DURATION("Duration"), PATH("Path"), URI("URI"), UUID("UUID");

        private final String name;
        private final String elementName;

        Basic(String name) { this(name, name); }

        Basic(String name, String elementName) {
            this.name = name;
            this.elementName = elementName;
        }

        @Override public String nameIn(Shape shape) { return shape == Shape.ONE ? name : elementName; }
    }

    /** An enum by the {@link Class#getName} of its class. The supplier can fail, because it initializes that class. */
    public record Constants(String name, Supplier<Enum<?>[]> values) implements Type {
        @Override public String nameIn(Shape shape) { return name; }
    }

    /** The type in messages. An Optional has that of its element, because its absence is valid. */
    public String typeName() {
        String name = type.nameIn(shape);
        return shape == Shape.LIST ? "List<" + name + ">" : name;
    }

    /** Used by generated code. The default is null if there is none. */
    public static Setting of(String name, Type type, Shape shape, String defaultText) {
        return new Setting(name, type, shape, Optional.ofNullable(defaultText));
    }

    /** Used by generated code, like {@link #of}, for an enum. */
    public static Setting ofConstants(String name, String type, Supplier<Enum<?>[]> values, Shape shape,
                                      String defaultText) {
        return of(name, new Constants(type, values), shape, defaultText);
    }
}
