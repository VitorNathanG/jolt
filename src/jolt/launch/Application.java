package jolt.launch;

import jolt.spi.Settings;

import java.util.function.Consumer;

/** Implemented by the class that a release build generates for a whole application. */
public interface Application {
    /**
     * Creates every object, first the configuration records and then each after its dependencies. If a record is not
     * valid, no other object is created. The result has the order of the modules and, within a module, of its model. The
     * consumer gets each object except the records right after its creation, so it also has those of a start that fails.
     */
    Object[] createObjects(Settings settings, Consumer<Object> created) throws Throwable;
}
