package jolt.test;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import jolt.lifecycle.Failures;

/** Describes failures with the places in the code of the application and its tests. */
final class FailureText {
    private static final int MOST_FRAMES = 30;
    /** The simple name of the generated class that creates the objects of a module. */
    private static final String BOOTSTRAP = "JoltModuleBootstrap";
    /** How many exceptions are described, because a chain of causes can be longer than the stack. */
    private static final int MOST_FAILURES = 50;

    private final Set<Throwable> described = Collections.newSetFromMap(new IdentityHashMap<>());
    private final StringBuilder text = new StringBuilder();
    /** The generated class, whose frames tell nothing. */
    private final String runner;

    private FailureText(String runner) { this.runner = runner; }

    static String of(Throwable failure, String runner) {
        FailureText text = new FailureText(runner);
        text.add("", failure);
        return text.text.toString().stripTrailing();
    }

    /** The place where a thread is. */
    static String of(StackTraceElement[] stack, String runner) {
        FailureText text = new FailureText(runner);
        text.addFrames(stack);
        return text.text.toString().stripTrailing();
    }

    private void add(String start, Throwable failure) {
        if (described.size() == MOST_FAILURES || !described.add(failure)) return;
        text.append(start).append(headerOf(failure)).append('\n');
        try {
            addFrames(failure.getStackTrace());
            if (failure.getCause() != null) add("caused by ", failure.getCause());
            for (Throwable suppressed : failure.getSuppressed()) add("then ", suppressed);
        } catch (Throwable broken) {
            text.append("(the exception cannot describe itself)\n");
        }
    }

    /** The class of a failed check tells nothing. */
    private static String headerOf(Throwable failure) {
        try {
            if (failure.getClass() == AssertionError.class && failure.getMessage() != null) return failure.getMessage();
            return Failures.describe(failure);
        } catch (Throwable broken) {
            return failure.getClass().getName();
        }
    }

    private void addFrames(StackTraceElement[] stack) {
        int added = 0;
        for (StackTraceElement frame : stack) {
            if (isOfJolt(frame.getClassName())) continue;
            if (added++ == MOST_FRAMES) {
                text.append("at ...\n");
                return;
            }
            String place = frame.getFileName() == null ? "unknown source"
                    : frame.getFileName() + (frame.getLineNumber() > 0 ? ":" + frame.getLineNumber() : "");
            text.append("at ").append(place).append(" (").append(frame.getClassName()).append('.').append(frame.getMethodName())
                    .append(")\n");
        }
    }

    private boolean isOfJolt(String type) {
        return type.startsWith("jolt.") || type.equals(runner) || type.startsWith(runner + "$")
                || type.endsWith("." + TestRun.MODULE_CLASS) || type.endsWith("." + BOOTSTRAP);
    }
}
