package jolt.testing;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import jolt.test.ReportFile;
import jolt.test.TestRun;

/** Runs the tests of one module in a process of its own, and decides from its reports what passed. */
final class TestProcess {
    /** What failed, and why. */
    record Failure(String place, String details) {}

    /** The output is that of the process. */
    record Outcome(int passed, List<Failure> failures, List<String> notRun, String output) {
        boolean isPassed() { return failures.isEmpty() && notRun.isEmpty(); }
    }

    /** What a process needs. The names select tests in the main class. */
    record Command(List<Path> classPath, Path settings, List<String> names) {}

    /** The results of one test by their index. Their number is zero until it is reported. */
    private record Results(int count, Map<Integer, Boolean> passed) {
        /** Whether the test or one of its results failed. */
        boolean hasFailed(int index) { return Stream.of(WHOLE, index).anyMatch(place -> Boolean.FALSE.equals(passed.get(place))); }

        /** Whether something of the test did not run. The running test does not count, because the end of the process names it. */
        boolean isIncomplete(boolean several, boolean running, int index) {
            if (Boolean.FALSE.equals(passed.get(WHOLE))) return false;
            if (!several) return passed.isEmpty() && !running;
            if (count == 0) return !running;
            return passed.size() + (running && !passed.containsKey(index) ? 1 : 0) != count;
        }
    }

    /** A failure with the number of its test, or -1. */
    private record Numbered(int number, Failure failure) {}

    private static final int WHOLE = TestRun.WHOLE;
    private static final long POLL_MILLIS = 5;
    private static final Duration END = Duration.ofSeconds(1);
    /** The process itself ends a test after its limit, and needs some time for this. */
    private static final int REPORT_SECONDS = 5;
    private static final int LARGEST_OUTPUT = 64 * 1024;

    /** Guarded by the lock of the class, like the flag. */
    private static final Set<Process> RUNNING = new HashSet<>();
    private static boolean terminated;

    static { Runtime.getRuntime().addShutdownHook(new Thread(TestProcess::endAll)); }

    private final Map<Integer, RunnerSource.Expected> expected = new HashMap<>();
    private final List<RunnerSource.Expected> order;
    private final Map<Integer, Results> results = new HashMap<>();
    private final List<Numbered> failures = new ArrayList<>();
    private final Duration silence;
    private boolean ended;
    /** Whether the process saw a failure, also if it could not report it. */
    private boolean failedItself;
    /** Whether the process ended before its last report, so that what it did is not complete. */
    private boolean interrupted;
    private ReportFile.Line.Stage stage = new ReportFile.Line.Stage("the start of the process", WHOLE, WHOLE, 0);

    private TestProcess(List<RunnerSource.Expected> expected, Duration silence) {
        this.order = expected;
        this.silence = silence;
        for (RunnerSource.Expected test : expected) this.expected.put(test.number(), test);
    }

    /** The directory is for the files of this process. */
    static Outcome run(Command command, List<RunnerSource.Expected> expected, Duration silence, Path directory)
            throws IOException, InterruptedException {
        return new TestProcess(expected, silence).run(command, directory);
    }

    /** Modules still wait while this process ends, so none may start afterwards. */
    private static synchronized void endAll() {
        terminated = true;
        RUNNING.forEach(Process::destroyForcibly);
    }

    private static synchronized Process start(ProcessBuilder builder) throws IOException {
        if (terminated) throw new IOException("the run was ended");
        Process process = builder.start();
        RUNNING.add(process);
        return process;
    }

    private static synchronized void forget(Process process) { RUNNING.remove(process); }

    private Outcome run(Command command, Path directory) throws IOException, InterruptedException {
        Path reports = Files.createFile(directory.resolve("reports"));
        Path output = Files.createFile(directory.resolve("output"));
        List<String> arguments = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-D" + TestRun.REPORT + "=" + reports.toAbsolutePath(),
                "-D" + TestRun.SETTINGS + "=" + command.settings().toAbsolutePath(), "-cp",
                String.join(System.getProperty("path.separator"),
                        command.classPath().stream().map(path -> path.toAbsolutePath().toString()).toList()),
                MainSource.NAME));
        arguments.addAll(command.names());
        Process process = start(new ProcessBuilder(arguments).redirectErrorStream(true).redirectOutput(output.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile())));
        try (RandomAccessFile file = new RandomAccessFile(reports.toFile(), "r")) {
            follow(process, new Lines(file));
        } finally {
            process.destroyForcibly().onExit().join();
            forget(process);
        }
        return outcome(textOf(output));
    }

    /** Reads until the last report, the end of the process, or too long a silence. */
    private void follow(Process process, Lines lines) throws IOException, InterruptedException {
        long last = System.nanoTime();
        while (true) {
            // Everything that the process wrote is there once it has ended.
            boolean alive = process.isAlive();
            List<String> read = lines.read();
            for (String line : read) accept(ReportFile.parse(line));
            if (ended) {
                boolean stopped = process.waitFor(END.toMillis(), TimeUnit.MILLISECONDS);
                // A shutdown hook or a thread can still fail.
                for (String line : lines.read()) accept(ReportFile.parse(line));
                if (!failures.isEmpty()) return;
                if (failedItself) fail("the process had a failure that it could not report", "");
                else if (stopped && process.exitValue() != 0)
                    fail("the process ended with status " + process.exitValue() + " after its last test", "");
                return;
            }
            if (!alive) {
                interrupted = true;
                boolean reported = process.exitValue() == TestRun.ENDLESS && stage.number() != WHOLE
                        && resultsOf(stage.number()).hasFailed(stage.index());
                if (!reported) fail("the process ended with status " + process.exitValue() + " during " + stage.description(), "");
                return;
            }
            if (!read.isEmpty()) last = System.nanoTime();
            long allowed = Math.max(silence.toNanos(),
                    stage.seconds() == 0 ? 0 : TimeUnit.SECONDS.toNanos(stage.seconds() + REPORT_SECONDS));
            if (System.nanoTime() - last > allowed) {
                interrupted = true;
                fail(stage.description(), "nothing was reported for " + TimeUnit.NANOSECONDS.toSeconds(allowed)
                        + " seconds, so the process was ended");
                return;
            }
            Thread.sleep(POLL_MILLIS);
        }
    }

    private void accept(ReportFile.Line line) {
        switch (line) {
            case ReportFile.Line.Stage next -> stage = next;
            case ReportFile.Line.Count(int number, int count) -> {
                results.put(number, new Results(count, new HashMap<>()));
                failures.removeIf(failure -> failure.number() == number);
            }
            case ReportFile.Line.Passed(int number, int index) -> {
                if (resultsOf(number).passed().putIfAbsent(index, true) != null) fail(placeOf(number), "it was reported twice");
            }
            case ReportFile.Line.Failed(int number, int index, String name, String details) -> {
                resultsOf(number).passed().put(index, false);
                RunnerSource.Expected test = expected.get(number);
                failures.add(new Numbered(number, new Failure((test == null ? "" : test.type() + ".") + name, details)));
            }
            case ReportFile.Line.Problem(String place, String details) -> fail(place, details);
            case ReportFile.Line.End(boolean failed) -> {
                ended = true;
                failedItself = failed;
            }
        }
    }

    /** Adds a failure that belongs to no single test. */
    private void fail(String place, String details) { failures.add(new Numbered(WHOLE, new Failure(place, details))); }

    private Results resultsOf(int number) { return results.computeIfAbsent(number, _ -> new Results(0, new HashMap<>())); }

    private String placeOf(int number) { return expected.containsKey(number) ? expected.get(number).place() : "a test"; }

    private Outcome outcome(String output) {
        List<String> notRun = new ArrayList<>();
        for (RunnerSource.Expected test : order) {
            boolean running = interrupted && stage.number() == test.number();
            if (resultsOf(test.number()).isIncomplete(test.several(), running, stage.index())) notRun.add(test.place());
        }
        if (!expected.keySet().containsAll(results.keySet())) fail("the report", "it has a test that was not generated");
        int passed = Math.toIntExact(results.values().stream()
                .flatMap(found -> found.passed().values().stream()).filter(value -> value).count());
        return new Outcome(passed, failures.stream().map(Numbered::failure).toList(), List.copyOf(notRun), output);
    }

    /** The end of a long output, which has the last test. */
    private static String textOf(Path output) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(output.toFile(), "r")) {
            long start = Math.max(0, file.length() - LARGEST_OUTPUT);
            file.seek(start);
            byte[] content = new byte[Math.toIntExact(file.length() - start)];
            file.readFully(content);
            return (start == 0 ? "" : "(earlier output is left out)\n") + new String(content, StandardCharsets.UTF_8);
        }
    }

    /** Complete lines at the end of a file that grows. */
    private static final class Lines {
        private final RandomAccessFile file;
        private byte[] rest = new byte[0];

        Lines(RandomAccessFile file) { this.file = file; }

        List<String> read() throws IOException {
            long available = file.length() - file.getFilePointer();
            if (available == 0) return List.of();
            byte[] content = new byte[Math.toIntExact(rest.length + available)];
            System.arraycopy(rest, 0, content, 0, rest.length);
            file.readFully(content, rest.length, Math.toIntExact(available));
            List<String> lines = new ArrayList<>();
            int start = 0;
            for (int index = 0; index < content.length; index++) {
                if (content[index] != '\n') continue;
                lines.add(new String(content, start, index - start, StandardCharsets.UTF_8));
                start = index + 1;
            }
            rest = Arrays.copyOfRange(content, start, content.length);
            return lines;
        }
    }
}
