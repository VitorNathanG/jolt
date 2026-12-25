package jolt.test;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * One extension around a test, which can run it several times or in another thread. For the extension, the test includes all
 * extensions inside. The run that started last decides.
 */
final class ExtendedTest {
    private static final class Run {
        /** Null after a run that passed. */
        private volatile Throwable failure = new AssertionError("the test did not end before its extensions");
    }

    private final TestCall test;
    private volatile Run newest;

    private ExtendedTest(TestCall test) { this.test = test; }

    /** The first extension is the outermost. None can hide a failure of the test or of an extension inside. */
    static void run(List<TestExtension> extensions, TestInfo info, TestCall test) throws Throwable {
        TestCall call = test;
        for (TestExtension extension : extensions.reversed()) {
            TestCall inner = call;
            call = () -> new ExtendedTest(inner).run(extension, info);
        }
        call.run();
    }

    private void run(TestExtension extension, TestInfo info) throws Throwable {
        Throwable thrown = null;
        try {
            extension.around(info, this::runTest);
        } catch (Throwable failure) {
            thrown = failure;
        }
        Run last = newest;
        if (last == null && thrown == null) throw new AssertionError("an extension did not run the test");
        Throwable failure = last == null ? null : last.failure;
        if (failure == null) {
            if (thrown != null) throw thrown;
            return;
        }
        if (thrown == null) throw failure;
        if (contains(thrown, failure, Collections.newSetFromMap(new IdentityHashMap<>()))) throw thrown;
        if (!contains(failure, thrown, Collections.newSetFromMap(new IdentityHashMap<>()))) failure.addSuppressed(thrown);
        throw failure;
    }

    private void runTest() throws Throwable {
        Run run = new Run();
        newest = run;
        try {
            test.run();
            run.failure = null;
        } catch (Throwable thrown) {
            run.failure = thrown;
            throw thrown;
        }
    }

    /** Whether a failure is another one, or has it as a cause or attached. */
    private static boolean contains(Throwable failure, Throwable wanted, Set<Throwable> visited) {
        if (failure == wanted) return true;
        if (failure == null || !visited.add(failure)) return false;
        try {
            if (contains(failure.getCause(), wanted, visited)) return true;
            for (Throwable suppressed : failure.getSuppressed()) if (contains(suppressed, wanted, visited)) return true;
        } catch (Throwable broken) {
            // The exception cannot tell its cause.
        }
        return false;
    }
}
