package jolt.test;

/** Code of a test, which can fail with any exception. */
@FunctionalInterface
public interface TestCall {
    void run() throws Throwable;

    /**
     * Used by generated code: runs all teardowns in their order after the test, also if it or one of them fails. The first
     * failure is thrown and has the later ones.
     */
    static void run(TestCall test, TestCall... teardowns) throws Throwable {
        Throwable first = failureOf(test);
        for (TestCall teardown : teardowns) first = joined(first, failureOf(teardown));
        if (first != null) throw first;
    }

    private static Throwable failureOf(TestCall call) {
        try {
            call.run();
            return null;
        } catch (Throwable failure) {
            return failure;
        }
    }

    private static Throwable joined(Throwable first, Throwable second) {
        if (first == null) return second;
        if (second != null && second != first) first.addSuppressed(second);
        return first;
    }
}
