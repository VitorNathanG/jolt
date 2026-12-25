package jolt.test;

import jolt.spi.Settings;

/** Implemented by generated code for one class with tests and the nested classes in it. */
public interface TestRunner {
    /** Declares the tests. Their calls run only after the objects exist. */
    void addTo(TestList tests);

    /** Creates the objects and extensions that the class needs. Each of them is passed to the receiver right after its creation. */
    void create(OpenObjects objects, Settings settings) throws Throwable;
}
