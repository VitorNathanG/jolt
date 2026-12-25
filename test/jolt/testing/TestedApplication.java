package jolt.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import jolt.library.Libraries;
import jolt.library.LibraryBuilder;
import jolt.release.BuildException;
import jolt.release.ReleaseBuild;
import jolt.source.ModuleFiles;
import jolt.test.Selection;

/** An application with tests in a temporary directory. The tests write what they do to a file. */
final class TestedApplication {
    /** What a run reported, with the errors and compilations before it. */
    record Run(boolean passed, List<String> report, List<String> notes) {
        String text() { return String.join("\n", report) + "\n--\n" + String.join("\n", notes); }

        /** The first lines of the modules, without repeated spaces. */
        List<String> counts() {
            return report.stream().filter(line -> !line.startsWith(" ")).map(line -> line.replaceAll(" +", " ")).toList();
        }

        List<String> compilations() { return notes.stream().filter(note -> note.startsWith("compiled ")).toList(); }

        Run requirePassed() {
            assertTrue(passed, this::text);
            return this;
        }

        Run requireFailed(String... texts) {
            assertTrue(!passed, this::text);
            for (String text : texts) assertTrue(text().contains(text), () -> "no \"" + text + "\" in\n" + text());
            return this;
        }
    }

    final Path source;
    /** Runs after each note. */
    Consumer<String> onNote = _ -> {};
    private final Path directory;
    private final Path trace;
    private Path framework = framework();
    private Path state;
    private ReleaseBuild.LibraryReader libraries = _ -> LibraryBuilder.noLibraries(Path.of("."));

    TestedApplication(Path directory) throws IOException, URISyntaxException {
        this.directory = directory.toRealPath();
        this.source = Files.createDirectory(this.directory.resolve("source"));
        this.trace = this.directory.resolve("trace.txt");
        this.state = this.directory.resolve("state");
    }

    TestedApplication module(String file, String text) throws IOException { return write(ModuleFiles.source(source, file), text); }

    /** Adds imports of all types for tests, and the class Trace with a method add. */
    TestedApplication test(String file, String text) throws IOException {
        Path path = testPath(file);
        String packageLine = text.lines().findFirst().orElseThrow();
        String packageName = packageLine.substring("package ".length(), packageLine.indexOf(';'));
        write(path.resolveSibling("Trace.java"), """
                package %s;
                import java.nio.file.*;
                class Trace {
                    static synchronized void add(String line) {
                        try {
                            Files.writeString(Path.of("%s"), line + "\\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                }
                """.formatted(packageName, trace));
        return write(path, packageLine + " import java.util.*; import jolt.test.*; import static jolt.test.Checks.*;"
                + text.substring(packageLine.length()));
    }

    TestedApplication testFile(String file, String text) throws IOException { return write(testPath(file), text); }

    TestedApplication resource(String module, String name, String text) throws IOException {
        return write(ModuleFiles.resource(source, module, name), text);
    }

    /** Writes to the path from the source root. */
    TestedApplication file(String path, String text) throws IOException { return write(source.resolve(path), text); }

    Path testPath(String file) { return ModuleFiles.test(source, file); }

    private TestedApplication write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        return this;
    }

    void use(Libraries found) { libraries = _ -> found; }

    void useFramework(Path jar) { framework = jar; }

    void storeIn(Path place) { state = place; }

    /** The lines that the tests wrote since the last call. */
    List<String> trace() throws IOException {
        if (!Files.exists(trace)) return List.of();
        List<String> lines = Files.readAllLines(trace);
        Files.delete(trace);
        return lines;
    }

    Path state() { return state; }

    Run run(String... names) { return run(TestOptions.DEFAULT, names); }

    Run runAll() {
        return run(new TestOptions(true, TestOptions.DEFAULT.jobs(), TestOptions.DEFAULT.silence(), new Selection(List.of())));
    }

    Run run(TestOptions options, String... names) { return run(state(), options, names); }

    /** Runs with a new state, which cannot have a result of an earlier run. */
    Run runWithoutState() throws IOException {
        return run(Files.createTempDirectory(directory, "state"), TestOptions.DEFAULT);
    }

    private Run run(Path state, TestOptions options, String... names) {
        List<String> report = new ArrayList<>();
        List<String> notes = new CopyOnWriteArrayList<>();
        try {
            boolean passed = new TestCommand(framework, state, libraries, report::add, note -> {
                notes.add(note);
                onNote.accept(note);
            }).run(source.toString(),
                    new TestOptions(options.all(), options.jobs(), options.silence(), new Selection(List.of(names))));
            return new Run(passed, List.copyOf(report), List.copyOf(notes));
        } catch (BuildException e) {
            notes.addAll(e.errors());
            return new Run(false, List.copyOf(report), List.copyOf(notes));
        } catch (IOException | InterruptedException e) {
            return fail(e);
        }
    }

    /** Starts the generated main class with all outputs of the last run. */
    Run startMain(String... names) throws IOException, InterruptedException {
        List<String> classPath = new ArrayList<>(List.of(framework.toString()));
        try (Stream<Path> files = Files.walk(state)) {
            files.filter(file -> List.of("classes", "generated", "codecs", "data", "resources.jar").contains(file.getFileName().toString()))
                    .map(Path::toString).forEach(classPath::add);
        }
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                String.join(File.pathSeparator, classPath), "jolt.tests.TestMain"));
        command.addAll(List.of(names));
        Path output = directory.resolve("main.txt");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "the main class does not end");
            assertTrue(List.of(0, 1).contains(process.exitValue()), () -> "status " + process.exitValue());
            return new Run(process.exitValue() == 0, Files.readAllLines(output), List.of());
        } finally {
            process.destroyForcibly();
        }
    }

    static TestOptions silentFor(int seconds) {
        return new TestOptions(false, 1, Duration.ofSeconds(seconds), new Selection(List.of()));
    }

    static Path framework() throws URISyntaxException {
        return Path.of(TestCommand.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Requires the same report as that of a run without stored state, apart from what did not run again. */
    static void assertSameResults(Run expected, Run actual) {
        assertEquals(expected.passed(), actual.passed(), actual::text);
        assertEquals(expected.report().stream().map(line -> line.replace(" passed", " unchanged")).toList(),
                actual.report().stream().map(line -> line.replace(" passed", " unchanged")).toList());
    }
}
