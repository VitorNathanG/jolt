package jolt.test;

import java.util.ArrayList;
import java.util.List;

/** Receives the objects for a class with tests from generated code, and closes them in the reverse order. */
public final class OpenObjects {
    private final List<Object> objects = new ArrayList<>();
    /** Runs after the code of each object. */
    private final Runnable afterEach;

    OpenObjects(Runnable afterEach) { this.afterEach = afterEach; }

    /** Returns the object. An interruption by its constructor does not reach the next one. */
    public Object add(Object object) {
        objects.add(object);
        Thread.interrupted();
        afterEach.run();
        return object;
    }

    /** Closes all objects, also after a failure. */
    void close() throws Throwable {
        TestCall[] closing = objects.reversed().stream().filter(AutoCloseable.class::isInstance)
                .<TestCall>map(object -> () -> close((AutoCloseable) object)).toArray(TestCall[]::new);
        TestCall.run(() -> {}, closing);
    }

    /** An interruption is meant for one object only. */
    private void close(AutoCloseable object) throws Exception {
        try {
            object.close();
        } finally {
            Thread.interrupted();
            afterEach.run();
        }
    }
}
