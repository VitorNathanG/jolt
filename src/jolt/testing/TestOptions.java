package jolt.testing;

import java.time.Duration;
import java.util.List;
import jolt.test.Selection;

/**
 * How tests are run.
 *
 * @param all whether unchanged modules run too
 * @param jobs how many modules can run at the same time
 * @param silence how long a test process can take without a report
 */
public record TestOptions(boolean all, int jobs, Duration silence, Selection selection) {
    public static final TestOptions DEFAULT = new TestOptions(false, Math.max(1, Runtime.getRuntime().availableProcessors() / 2),
            Duration.ofSeconds(60), new Selection(List.of()));

    public TestOptions {
        if (jobs < 1) throw new IllegalArgumentException("at least one module must run at a time");
        if (!silence.isPositive()) throw new IllegalArgumentException("the time without a report must be positive");
    }
}
