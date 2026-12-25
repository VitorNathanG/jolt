package jolt.test;

/** Code around each test of the classes that name it in {@link With}. Its constructor can ask for objects of the application. */
public interface TestExtension {
    /**
     * Must run the call, which is the test with its setups and teardowns. Every run uses new objects of the test class. The
     * test passes if this method returns and the run that started last passed.
     */
    void around(TestInfo test, TestCall call) throws Throwable;
}
