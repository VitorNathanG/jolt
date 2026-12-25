package jolt.test;

import java.util.Objects;

/** A test that a method with {@link Tests} creates. */
public record NamedTest(String name, TestCall call) {
    public NamedTest {
        Objects.requireNonNull(name);
        Objects.requireNonNull(call);
    }
}
