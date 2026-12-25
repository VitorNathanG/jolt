package jolt.test;

import java.util.ArrayList;
import java.util.List;

/** Runs the tests that a method returned in one run of the method. */
public final class NamedTests {
    /** Receives what happens. The first test has the index zero. */
    interface Events {
        void found(int count);

        void starting(int index, String name);

        /** The failure is null if the test passed. */
        void ended(int index, String name, Throwable failure);
    }

    /** One or more of the tests failed. */
    private static final class FailedException extends RuntimeException {
        private static final long serialVersionUID = 1;

        /** Later failures, such as those of teardowns, are attached to this one. */
        private FailedException(String message) { super(message); }
    }

    private final Events events;
    private volatile FailedException failure;

    NamedTests(Events events) { this.events = events; }

    /** Whether the failure says only that some of these tests failed, which the events tell too. */
    boolean isReported(Throwable thrown) { return thrown == failure && thrown.getSuppressed().length == 0; }

    /** Runs all tests, and then fails if one of them failed. */
    public void run(List<NamedTest> tests) {
        if (tests == null || tests.isEmpty()) throw new AssertionError("the method returned no tests");
        List<NamedTest> all = List.copyOf(tests);
        events.found(all.size());
        List<String> failed = new ArrayList<>();
        for (int index = 0; index < all.size(); index++) {
            NamedTest test = all.get(index);
            events.starting(index, test.name());
            Throwable thrown = null;
            try {
                test.call().run();
            } catch (Throwable broken) {
                thrown = broken;
                failed.add(test.name());
            }
            events.ended(index, test.name(), thrown);
        }
        if (failed.isEmpty()) return;
        failure = new FailedException("failed: " + String.join(", ", failed));
        throw failure;
    }
}
