package jolt.launch;

/** Implemented by the class that a release build generates for a whole application. */
public interface Application {
    /**
     * Creates every object, each after its dependencies. The result has the order of the modules and, within a module, of
     * its model.
     */
    Object[] createObjects() throws Throwable;
}
