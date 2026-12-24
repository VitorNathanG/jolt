package jolt.runtime;

import java.util.function.Supplier;

/** The implementation behind one constructor parameter or list element, which can outlive the implementation. */
final class ImplementationReference implements Supplier<Object> {
    private final String type;
    private final SwitchedValue<Object> implementation;

    ImplementationReference(String type, Object implementation) {
        this.type = type;
        this.implementation = new SwitchedValue<>(implementation);
    }

    String type() { return type; }

    SwitchedValue.Change changeTo(Object replacement) { return implementation.changeTo(replacement); }

    @Override
    public Object get() { return implementation.get(); }
}
