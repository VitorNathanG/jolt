package jolt.test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The tests of a class, which generated code declares in the order of the source. The number of a test identifies it among all
 * tests of its module.
 */
public final class TestList {
    /** Provides the values of the cases of a test. */
    @FunctionalInterface
    public interface Cases<T> {
        List<T> get() throws Throwable;
    }

    /** Runs a test with one value. */
    @FunctionalInterface
    public interface CaseCall<T> {
        void run(T value) throws Throwable;
    }

    /** Runs tests that a method returned. */
    @FunctionalInterface
    public interface NamedTestsCall {
        void run(NamedTests tests) throws Throwable;
    }

    /** What a test runs. */
    sealed interface Content {
        record One(TestCall call) implements Content {}

        record Many<T>(Cases<T> cases, CaseCall<T> call) implements Content {}

        record Named(NamedTestsCall call) implements Content {}
    }

    /** A declared test. */
    public static final class Declared {
        final int number;
        final String type;
        final String method;
        final String name;
        final Content content;
        /** Zero if there is no limit. */
        int limitSeconds;

        private Declared(int number, String type, String method, String name, Content content) {
            this.number = number;
            this.type = type;
            this.method = method;
            this.name = name;
            this.content = content;
        }

        public void limit(int seconds) { limitSeconds = seconds; }
    }

    final String type;
    final List<TestCall> before = new ArrayList<>();
    final List<TestCall> after = new ArrayList<>();
    final List<Supplier<TestExtension>> extensions = new ArrayList<>();
    final List<Declared> tests = new ArrayList<>();
    final List<TestList> nested = new ArrayList<>();
    private final Selection selection;

    /** The name of the class is the one by which it can be selected. */
    TestList(String type, Selection selection) {
        this.type = type;
        this.selection = selection;
    }

    /** Adds a call that runs once before the tests, after those that were added earlier. */
    public void beforeAll(TestCall call) { before.add(call); }

    /** Adds a call that runs once after the tests, after those that were added earlier. */
    public void afterAll(TestCall call) { after.add(call); }

    /** Adds an extension inside those that were added earlier. It exists only after the objects were created. */
    public void extension(Supplier<TestExtension> extension) { extensions.add(extension); }

    public Declared add(int number, String method, String name, TestCall call) {
        return add(new Declared(number, type, method, name, new Content.One(call)));
    }

    /** Adds a test that runs once for each value. */
    public <T> Declared addCases(int number, String method, String name, Cases<T> cases, CaseCall<T> call) {
        return add(new Declared(number, type, method, name, new Content.Many<>(cases, call)));
    }

    /** Adds a method that returns tests. */
    public Declared addNamed(int number, String method, String name, NamedTestsCall call) {
        return add(new Declared(number, type, method, name, new Content.Named(call)));
    }

    /** Adds the tests of a nested class, which run after those of this one and inside its calls and extensions. */
    public void nested(String type, Consumer<TestList> content) {
        TestList list = new TestList(type, selection);
        content.accept(list);
        if (!list.isEmpty()) nested.add(list);
    }

    boolean isEmpty() { return tests.isEmpty() && nested.isEmpty(); }

    /** Whether one of the added tests is in a selection for its module. */
    boolean hasOneOf(Selection names) {
        return tests.stream().anyMatch(test -> names.has(type, test.method)) || nested.stream().anyMatch(list -> list.hasOneOf(names));
    }

    private Declared add(Declared test) {
        if (selection.has(type, test.method)) tests.add(test);
        return test;
    }
}
