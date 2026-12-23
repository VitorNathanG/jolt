package jolt.runtime;

import java.util.function.Supplier;

/** The current implementation of an interface for one constructor parameter, which outlives the implementation. */
final class ImplementationReference implements Supplier<Object> {
    private final String type;
    /** Threads of the application read it while a reload changes it. */
    private volatile Object implementation;

    ImplementationReference(String type, Object implementation) {
        this.type = type;
        this.implementation = implementation;
    }

    String type() { return type; }

    void switchTo(Object replacement) { implementation = replacement; }

    @Override
    public Object get() { return implementation; }
}
