package jolt.test;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Prints the results for a person who starts the main class of the tests directly. */
final class ReportText implements Report {
    private final PrintStream out;
    /** Whether each result of a test passed. */
    private final Map<TestList.Declared, List<Boolean>> results = new HashMap<>();
    private int problems;

    ReportText(PrintStream out) { this.out = out; }

    @Override public void stage(String description, int number, int index, long seconds) {}

    @Override
    public synchronized void count(TestList.Declared test, int count) {
        if (results.remove(test) != null) out.println("repeated " + nameOf(test, test.name) + ", so its results above do not count");
    }

    @Override
    public synchronized void passed(TestList.Declared test, int index, String name) {
        add(test, true);
        out.println("passed " + nameOf(test, name));
    }

    @Override
    public synchronized void failed(TestList.Declared test, int index, String name, String details) {
        add(test, false);
        printFailure(nameOf(test, name), details);
    }

    @Override
    public synchronized void problem(String place, String details) {
        problems++;
        printFailure(place, details);
    }

    /** Without this line, the process ended too early. */
    @Override
    public synchronized void end(boolean anyFailed) {
        long passed = results.values().stream().flatMap(List::stream).filter(result -> result).count();
        long failed = results.values().stream().flatMap(List::stream).filter(result -> !result).count();
        out.println(passed + " passed, " + (failed + problems) + " failed");
    }

    private void add(TestList.Declared test, boolean passed) { results.computeIfAbsent(test, _ -> new ArrayList<>()).add(passed); }

    private static String nameOf(TestList.Declared test, String name) { return test.type + "." + name.replace("\n", "\\n"); }

    private void printFailure(String place, String details) {
        out.println("FAILED " + place + "\n" + details.indent(4).stripTrailing());
    }
}
