package jolt.testing;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** What is reported about the tests of one module. */
sealed interface ModuleResult {
    /** All tests passed earlier with the same content. */
    record Unchanged(String module, int count, List<TestBuild.DisabledTest> disabled) implements ModuleResult {}

    record Ran(String module, TestProcess.Outcome outcome, List<TestBuild.DisabledTest> disabled) implements ModuleResult {}

    String module();

    List<TestBuild.DisabledTest> disabled();

    default boolean isPassed() { return !(this instanceof Ran ran) || ran.outcome().isPassed(); }

    /** The names of the modules get the same width. */
    default void print(int width, Consumer<String> report) {
        List<String> counts = new ArrayList<>();
        switch (this) {
            case Unchanged unchanged -> counts.add(unchanged.count() + " unchanged");
            case Ran(String _, TestProcess.Outcome outcome, List<TestBuild.DisabledTest> _) -> {
                counts.add(outcome.passed() + " passed");
                if (!outcome.failures().isEmpty()) counts.add(outcome.failures().size() + " failed");
                if (!outcome.notRun().isEmpty()) counts.add(outcome.notRun().size() + " not run");
            }
        }
        if (!disabled().isEmpty()) counts.add(disabled().size() + " disabled");
        report.accept(module() + " ".repeat(width - module().length()) + "  " + String.join(", ", counts));
        for (TestBuild.DisabledTest test : disabled()) report.accept("  disabled: " + inOneLine(test.place() + ": " + test.reason()));
        if (!(this instanceof Ran(String _, TestProcess.Outcome outcome, List<TestBuild.DisabledTest> _))) return;
        for (TestProcess.Failure failure : outcome.failures()) {
            report.accept("  " + inOneLine(failure.place()));
            failure.details().lines().forEach(line -> report.accept("    " + line));
        }
        outcome.notRun().forEach(test -> report.accept("  not run: " + inOneLine(test)));
        if (outcome.isPassed() || outcome.output().isBlank()) return;
        report.accept("  output:");
        outcome.output().lines().forEach(line -> report.accept("    " + line));
    }

    /** A name of the user must not look like another line of the report. */
    private static String inOneLine(String text) { return text.replace("\r", "\\r").replace("\n", "\\n"); }
}
