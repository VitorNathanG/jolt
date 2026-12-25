package jolt.test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;
import jolt.config.ConfigurationException;
import jolt.config.SettingSources;
import jolt.config.SettingsReader;

/** Runs the selected tests one after another in this process. The generated main class passes all tests to it. */
public final class TestRun {
    /** The file to which the results are written. Without this property, they are printed. */
    public static final String REPORT = "jolt.test.report";
    /** The file with the settings for tests, which can be absent. */
    public static final String SETTINGS = "jolt.test.settings";
    /** The index of a test without several results, and the number of no test. */
    public static final int WHOLE = -1;
    /** The status of a process that ended because of a test over its limit, which is already reported. */
    public static final int ENDLESS = 70;
    /** The simple name of the generated class of each module, which calls the tests. */
    public static final String MODULE_CLASS = "JoltModuleTests";
    private static final int LONGEST_VALUE = 200;

    private final Selection selection;
    private final Report report;
    private final Path settings;
    /** Whether a person reads the report, and no other process. */
    private final boolean startedDirectly;
    /** The names of the selection that have a test. */
    private final Set<String> found = new HashSet<>();
    /** Exceptions of other threads. */
    private final Set<Throwable> reported = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
    private final Thread earlyEnd = new Thread(this::failEarlyEnd, "jolt-early-end");
    private volatile boolean failed;
    private volatile String stage = "the start";

    private TestRun(Selection selection, Report report, Path settings, boolean startedDirectly) {
        this.selection = selection;
        this.report = report;
        this.settings = settings;
        this.startedDirectly = startedDirectly;
    }

    /**
     * Each argument selects a module, a class or a test. Without arguments, everything is selected. Also switches on the
     * assertions of Java in all classes that are loaded later.
     */
    public static TestRun of(String... arguments) throws IOException {
        TestRun.class.getClassLoader().setDefaultAssertionStatus(true);
        String file = System.getProperty(REPORT);
        TestRun run = new TestRun(new Selection(List.of(arguments)),
                file == null ? new ReportText(System.out) : new ReportFile(Path.of(file)),
                Path.of(System.getProperty(SETTINGS, "application-test.properties")), file == null);
        // Without another process that misses the last report, only this one can notice that it ends too early.
        if (run.startedDirectly) Runtime.getRuntime().addShutdownHook(run.earlyEnd);
        return run;
    }

    private void failEarlyEnd() {
        try {
            problem("the process", "it ended during " + stage);
            System.out.flush();
        } finally {
            Runtime.getRuntime().halt(1);
        }
    }

    /** Reports uncaught exceptions of other threads, and then calls the handler that the application or a test has set. */
    private final class ThreadWatch implements Thread.UncaughtExceptionHandler {
        private final Thread.UncaughtExceptionHandler next;

        ThreadWatch(Thread.UncaughtExceptionHandler next) { this.next = next; }

        @Override
        public void uncaughtException(Thread thread, Throwable failure) {
            // The next handler can call an earlier watch.
            if (reported.add(failure)) problem("the thread " + thread.getName() + " during " + stage, failure, "");
            if (next != null) next.uncaughtException(thread, failure);
        }
    }

    /**
     * Called after all code that can set a handler: each object, setup and test. Until then the handler is alone, because a
     * test can expect the exception.
     */
    private void watchOtherThreads() {
        Thread.UncaughtExceptionHandler present = Thread.getDefaultUncaughtExceptionHandler();
        if (!(present instanceof ThreadWatch)) Thread.setDefaultUncaughtExceptionHandler(new ThreadWatch(present));
    }

    public boolean selects(String module) { return selection.isEmpty() || !selection.in(module).isEmpty(); }

    /** Runs the selected tests of a class, by the name with which it can be selected in its module. */
    public void test(String module, String name, Supplier<TestRunner> runners) {
        TestList tests = new TestList(name, selection.in(module));
        TestRunner runner;
        try {
            runner = runners.get();
            runner.addTo(tests);
        } catch (Throwable failure) {
            problem(name, failure, "");
            return;
        }
        if (tests.isEmpty()) return;
        for (String selected : selection.names()) {
            Selection one = new Selection(List.of(selected)).in(module);
            if (!one.isEmpty() && tests.hasOneOf(one)) found.add(selected);
        }
        Thread.setDefaultUncaughtExceptionHandler(new ThreadWatch(null));
        String generated = runner.getClass().getName();
        OpenObjects objects = new OpenObjects(this::watchOtherThreads);
        try {
            enter("the creation of the objects for " + name);
            runner.create(objects, new SettingsReader(SettingSources.ofFile(settings), _ -> {}));
            Thread.interrupted();
            run(tests, List.of(), generated);
        } catch (Throwable failure) {
            failAll(tests, failure, generated);
        }
        Thread.interrupted();
        attempt("the end of the objects for " + name, objects::close, generated);
    }

    /** Ends the process, also if threads still run. */
    public void finish() {
        watchOtherThreads();
        for (String name : selection.names()) if (!found.contains(name)) problem(name, "no test that can run has this name");
        report.end(failed);
        try {
            Runtime.getRuntime().removeShutdownHook(earlyEnd);
        } catch (IllegalStateException e) {
            // Another thread already ends the process, and the hook fails it.
        }
        System.exit(failed ? 1 : 0);
    }

    private void enter(String description) { enter(description, WHOLE, WHOLE, 0); }

    private void enter(String description, int number, int index, long seconds) {
        watchOtherThreads();
        stage = description;
        report.stage(description, number, index, seconds);
    }

    private void enter(TestList.Declared test, int index) {
        enter(test.type + "." + test.method + (index == WHOLE ? "" : " [" + (index + 1) + "]"), test.number, index, allowed(test));
    }

    private void problem(String place, String details) {
        failed = true;
        report.problem(place, details);
    }

    /** The failure counts also if it cannot be described. */
    private void problem(String place, Throwable failure, String generated) {
        failed = true;
        problem(place, FailureText.of(failure, generated));
    }

    /** Runs code that belongs to no single test. */
    private void attempt(String description, TestCall call, String generated) {
        enter(description);
        try {
            call.run();
        } catch (Throwable failure) {
            problem(description, failure, generated);
        }
        Thread.interrupted();
    }

    private void failAll(TestList tests, Throwable failure, String generated) {
        for (TestList.Declared test : tests.tests) fail(test, WHOLE, test.name, failure, generated);
        for (TestList nested : tests.nested) failAll(nested, failure, generated);
    }

    private void fail(TestList.Declared test, int index, String name, Throwable failure, String generated) {
        failed = true;
        describe(test, index, name, failure, generated);
    }

    private void describe(TestList.Declared test, int index, String name, Throwable failure, String generated) {
        String details = failure instanceof ConfigurationException invalid ? String.join("\n", invalid.lines())
                : FailureText.of(failure, generated);
        report.failed(test, index, name, details);
    }

    /** Runs the tests of one class and then those of the nested ones, inside the calls that run once. */
    private void run(TestList tests, List<TestExtension> outer, String generated) {
        List<TestExtension> extensions = Stream.concat(outer.stream(), tests.extensions.stream().map(Supplier::get)).toList();
        Throwable failure = null;
        if (!tests.before.isEmpty()) enter("@BeforeAll of " + tests.type);
        try {
            for (TestCall call : tests.before) {
                call.run();
                watchOtherThreads();
            }
        } catch (Throwable thrown) {
            failure = thrown;
        }
        Thread.interrupted();
        if (failure != null) failAll(tests, failure, generated);
        else {
            List<Runnable> prepared = new ArrayList<>();
            for (TestList.Declared test : tests.tests) prepared.add(prepare(test, new Context(tests.type, extensions, generated)));
            prepared.forEach(Runnable::run);
            for (TestList nested : tests.nested) run(nested, extensions, generated);
        }
        for (TestCall call : tests.after) attempt("@AfterAll of " + tests.type, call, generated);
    }

    /** What all tests of a class have in common. */
    private record Context(String type, List<TestExtension> extensions, String generated) {}

    /** Reads the cases before the first test runs. */
    private Runnable prepare(TestList.Declared test, Context context) {
        return switch (test.content) {
            case TestList.Content.One(TestCall call) -> () -> {
                enter(test, WHOLE);
                runOne(test, WHOLE, test.name, call, context);
            };
            case TestList.Content.Many<?> many -> prepareCases(test, many, context);
            case TestList.Content.Named(TestList.NamedTestsCall call) -> () -> runNamed(test, call, context);
        };
    }

    private <T> Runnable prepareCases(TestList.Declared test, TestList.Content.Many<T> many, Context context) {
        enter("reading the cases of " + context.type() + "." + test.method, test.number, WHOLE, 0);
        List<T> cases;
        try {
            List<T> provided = many.cases().get();
            if (provided == null || provided.isEmpty()) throw new AssertionError("there are no cases");
            cases = new ArrayList<>(provided);
        } catch (Throwable failure) {
            return () -> fail(test, WHOLE, test.name, failure, context.generated());
        } finally {
            Thread.interrupted();
        }
        return () -> {
            report.count(test, cases.size());
            for (int index = 0; index < cases.size(); index++) {
                // The description of the value is code of the application too.
                enter(test, index);
                T value = cases.get(index);
                String name = test.name + " [" + (index + 1) + "] " + textOf(value);
                Thread.interrupted();
                runOne(test, index, name, () -> many.call().run(value), context);
            }
        };
    }

    private void runOne(TestList.Declared test, int index, String name, TestCall call, Context context) {
        Throwable failure = failureOf(test, index, name, call, context);
        if (failure == null) report.passed(test, index, name);
        else fail(test, index, name, failure, context.generated());
    }

    private void runNamed(TestList.Declared test, TestList.NamedTestsCall call, Context context) {
        NamedRuns runs = new NamedRuns(test, context);
        enter(test, WHOLE);
        Throwable failure = failureOf(test, WHOLE, test.name, () -> call.run(runs.next()), context);
        runs.end(failure);
    }

    /** Reports the results of the tests that a method returns. Those of a repeated run replace the ones before. */
    private final class NamedRuns {
        private final TestList.Declared test;
        private final Context context;
        /** Guarded by this object, like all reports, because an extension can leave a run in another thread behind. */
        private NamedTests newest;
        private int started;
        private boolean newestFailed;
        private boolean ended;

        NamedRuns(TestList.Declared test, Context context) {
            this.test = test;
            this.context = context;
        }

        synchronized NamedTests next() {
            if (!ended) report.count(test, 0);
            newestFailed = false;
            int run = ++started;
            newest = new NamedTests(new NamedTests.Events() {
                @Override public void found(int count) { ifNewest(run, () -> report.count(test, count)); }

                @Override
                public void starting(int index, String name) {
                    ifNewest(run, () -> enter(context.type() + "." + test.method + ": " + name, test.number, index, allowed(test)));
                }

                @Override
                public void ended(int index, String name, Throwable failure) {
                    String place = test.name + " [" + (index + 1) + "] " + name;
                    ifNewest(run, () -> {
                        if (failure == null) report.passed(test, index, place);
                        else {
                            newestFailed = true;
                            describe(test, index, place, failure, context.generated());
                        }
                    });
                }
            });
            return newest;
        }

        private synchronized void ifNewest(int run, Runnable action) {
            if (!ended && run == started) action.run();
        }

        synchronized void end(Throwable failure) {
            ended = true;
            if (newestFailed) failed = true;
            if (failure != null && (newest == null || !newest.isReported(failure)))
                fail(test, WHOLE, test.name, failure, context.generated());
        }
    }

    private static long allowed(TestList.Declared test) {
        return test.limitSeconds == 0 ? 0 : (long) test.limitSeconds + TimeLimit.GRACE_SECONDS;
    }

    /** Runs a test with its extensions and its limit. Returns null if it passed. */
    private Throwable failureOf(TestList.Declared test, int index, String name, TestCall call, Context context) {
        TestInfo info = new TestInfo(context.type(), test.method, name);
        try {
            TimeLimit.run(test.limitSeconds, () -> ExtendedTest.run(context.extensions(), info, call), context.generated(), problem -> {
                try {
                    report.failed(test, index, name, problem);
                } finally {
                    Runtime.getRuntime().halt(startedDirectly ? 1 : ENDLESS);
                }
            });
            return null;
        } catch (Throwable failure) {
            return failure;
        } finally {
            Thread.interrupted();
        }
    }

    /** A value can fail to describe itself. */
    private static String textOf(Object value) {
        String text = null;
        try {
            text = String.valueOf(value);
        } catch (Throwable broken) {
            // The class describes it.
        }
        if (text == null) text = value.getClass().getName();
        text = text.replace("\r", "\\r").replace("\n", "\\n");
        return text.length() <= LONGEST_VALUE ? text : text.substring(0, LONGEST_VALUE) + "...";
    }
}
