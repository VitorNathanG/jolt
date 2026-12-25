package jolt.testing;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.Stream;
import jolt.library.Libraries;
import jolt.library.LibraryException;
import jolt.library.LibraryFile;
import jolt.release.BuildException;
import jolt.release.ReleaseBuild;
import jolt.source.ApplicationGraph;
import jolt.source.SourceEncodingException;
import jolt.source.SourceRoot;
import jolt.source.TestSources;
import jolt.test.Selection;

/** Compiles and runs the tests of an application that a change can affect. */
public final class TestCommand {
    private static final String LIBRARY = "library.jar";
    private static final String FRAMEWORK = "jolt.jar";

    private final Path frameworkJar;
    private final Path state;
    private final ReleaseBuild.LibraryReader libraries;
    private final Consumer<String> report;
    private final Consumer<String> notes;

    /** The state of earlier runs is kept in a directory. The report has the results, and the notes tell what is done. */
    public TestCommand(Path frameworkJar, Path state, Consumer<String> report, Consumer<String> notes) {
        this(frameworkJar, state, file -> Libraries.of(file, notes), report, notes);
    }

    TestCommand(Path frameworkJar, Path state, ReleaseBuild.LibraryReader libraries, Consumer<String> report,
                Consumer<String> notes) {
        this.frameworkJar = frameworkJar;
        this.state = state;
        this.libraries = libraries;
        this.report = report;
        this.notes = notes;
    }

    /** Returns whether every selected test passed, now or earlier with the same content, or is disabled. */
    public boolean run(String sourceRoot, String testRoot, TestOptions options)
            throws BuildException, IOException, InterruptedException {
        Path root = ReleaseBuild.existingRoot(sourceRoot);
        if (!Files.isDirectory(Path.of(testRoot)))
            throw new BuildException(List.of("there is no directory with tests: " + Path.of(testRoot).toAbsolutePath()));
        Path tests = ReleaseBuild.existingRoot(testRoot);
        Path stored = resolvedPathOf(state);
        if (stored.startsWith(root) || stored.startsWith(tests))
            throw new BuildException(List.of("the results of tests are stored in " + stored + ", which must not be in the source root"
                    + " or the tests: start the command in another directory"));
        if (tests.startsWith(root) || root.startsWith(tests))
            throw new BuildException(List.of("the tests must not be in the source root or around it: " + tests));
        SourceRoot.noteAboutLinks(root).ifPresent(notes);
        if (stored.toString().contains(File.pathSeparator))
            throw new BuildException(List.of("a class path cannot have a path with \"" + File.pathSeparator + "\": " + stored));
        // A command that starts while this one waits can delete the file.
        byte[] framework = Files.readAllBytes(frameworkJar);
        String place = new Key("place").add(root.toString()).add(tests.toString()).value().substring(0, 16);
        try (OutputStore store = OutputStore.open(stored.resolve(place), notes)) {
            // This can have waited for another run, so the sources are read only now.
            Libraries libraries = copyOf(librariesOf(root), store);
            ApplicationGraph application = ReleaseBuild.read(root, libraries.packages());
            TestSources sources = testsIn(tests, application);
            if (!sources.errors().isEmpty()) throw new BuildException(sources.errors());
            if (sources.modules().isEmpty()) throw new BuildException(List.of("no tests in " + tests));
            for (String name : options.selection().names())
                if (name.endsWith("/") || !sources.modules().containsKey(moduleIn(name)))
                    throw new BuildException(List.of("no test has the name " + name));
            TestBuild.Result build = new TestBuild(store, application, sources, libraries, copyOf(framework, store), notes)
                    .build(options.selection());
            build.errors().values().forEach(errors -> errors.forEach(notes));
            requireSelected(build, options.selection());
            if (options.selection().isEmpty() && build.errors().isEmpty()) store.deleteUnused(sources.modules().keySet());
            return run(build, sources, store, options);
        }
    }

    /**
     * The tests use copies of all JARs, which nothing replaces while they run. Each is alone in its directory, so that the
     * manifest of a library cannot add a file beside it.
     */
    private static Libraries copyOf(Libraries libraries, OutputStore store) throws BuildException, IOException {
        List<Libraries.Library> copies = new ArrayList<>();
        for (Libraries.Library library : libraries.all()) {
            String name = "libraries/" + library.jar().getFileName().toString().replaceFirst("\\.jar$", "");
            OutputStore.Result copy = store.get(name, new Key("library").add(library.checksum()).value(), directory -> {
                Path jar = Files.copy(library.jar(), directory.resolve(LIBRARY));
                return library.isIn(jar) ? List.of() : List.of(library.jar() + " changed after it was checked");
            });
            switch (copy) {
                case OutputStore.Result.Available(OutputStore.Output output) ->
                        copies.add(new Libraries.Library(output.resolve(LIBRARY), library.checksum()));
                case OutputStore.Result.Failed(List<String> errors) -> throw new BuildException(errors);
            }
        }
        return new Libraries(libraries.file(), libraries.text(), copies, libraries.packages());
    }

    private static Path copyOf(byte[] content, OutputStore store) throws IOException {
        return store.available("jolt", new Key("jolt").add(content).value(), directory -> Files.write(directory.resolve(FRAMEWORK), content))
                .resolve(FRAMEWORK);
    }

    /** Resolves links in the part of a path that exists. */
    private static Path resolvedPathOf(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (!Files.exists(existing)) existing = existing.getParent();
        return existing.toRealPath().resolve(existing.relativize(absolute));
    }

    private static TestSources testsIn(Path root, ApplicationGraph application) throws BuildException, IOException {
        try {
            return TestSources.read(root, application.names());
        } catch (SourceEncodingException e) {
            throw new BuildException(List.of(e.getMessage()));
        }
    }

    private Libraries librariesOf(Path root) throws BuildException {
        try {
            return libraries.read(LibraryFile.in(root));
        } catch (LibraryException e) {
            throw new BuildException(e.errors());
        }
    }

    private static String moduleIn(String name) { return name.split("/", 2)[0]; }

    /** Each name must select a test, unless the tests of its module have errors, which are already reported. */
    private static void requireSelected(TestBuild.Result build, Selection selection) throws BuildException {
        List<String> missing = new ArrayList<>();
        for (String name : selection.names()) {
            String module = moduleIn(name);
            if (build.errors().containsKey(module)) continue;
            Selection one = new Selection(List.of(name)).in(module);
            TestBuild.Prepared tests = build.modules().stream().filter(found -> found.module().equals(module)).findFirst().orElseThrow();
            if (!canRun(name, tests) && tests.disabled().stream().noneMatch(test -> one.has(test.type(), test.method())))
                missing.add("no test has the name " + name);
        }
        if (!missing.isEmpty()) throw new BuildException(missing);
    }

    /** Whether a name selects a test that is not disabled. */
    private static boolean canRun(String name, TestBuild.Prepared tests) {
        Selection one = new Selection(List.of(name)).in(tests.module());
        return !one.isEmpty() && tests.tests().stream().anyMatch(test -> one.has(test.type(), test.method()));
    }

    private boolean run(TestBuild.Result build, TestSources sources, OutputStore store, TestOptions options)
            throws IOException, InterruptedException {
        Path settings = store.temporary("settings").resolve(TestSources.SETTINGS);
        if (sources.settings().isPresent()) Files.write(settings, sources.settings().get());
        Map<String, Future<ModuleResult>> results = new LinkedHashMap<>();
        int width = Stream.concat(build.modules().stream().map(TestBuild.Prepared::module), build.errors().keySet().stream())
                .mapToInt(String::length).max().orElse(0);
        boolean passed = build.errors().isEmpty();
        try (ExecutorService jobs = Executors.newFixedThreadPool(options.jobs())) {
            for (int index = 0; index < build.modules().size(); index++) {
                TestBuild.Prepared tests = build.modules().get(index);
                Path directory = store.temporary("process-" + index);
                results.put(tests.module(), jobs.submit(() -> run(tests, build.main().orElseThrow(), settings, directory, store, options)));
            }
            try {
                for (TestBuild.Prepared tests : build.modules()) {
                    ModuleResult result = results.get(tests.module()).get();
                    // The process read a copy of the file.
                    result.print(width, line -> report.accept(line.replace(settings.toAbsolutePath().toString(),
                            sources.root().resolve(TestSources.SETTINGS).toString())));
                    passed &= result.isPassed();
                }
            } catch (ExecutionException e) {
                jobs.shutdownNow();
                if (e.getCause() instanceof IOException failure) throw failure;
                throw new IllegalStateException(e.getCause());
            }
        }
        for (String module : new TreeMap<>(build.errors()).keySet())
            report.accept(module + " ".repeat(width - module.length()) + "  not run, because its tests have errors");
        return passed;
    }

    /** A pass is stored only for all tests of a module, and one from before does not outlive the start of the process. */
    private static ModuleResult run(TestBuild.Prepared tests, Path main, Path settings, Path directory, OutputStore store,
                                    TestOptions options) throws IOException, InterruptedException {
        String module = tests.module();
        Selection selection = options.selection();
        Optional<OutputStore.Pass> pass = store.passOf(module).filter(found -> found.key().equals(tests.key()));
        if (pass.isPresent() && !options.all() && selection.isEmpty() && !tests.needEveryRun())
            return new ModuleResult.Unchanged(module, pass.get().count(), tests.disabled());
        store.deletePass(module);
        if (tests.tests().isEmpty())
            return new ModuleResult.Ran(module, new TestProcess.Outcome(0, List.of(), List.of(), ""), tests.disabled());
        List<String> names = selection.isEmpty() ? List.of(module)
                : selection.names().stream().filter(name -> canRun(name, tests)).toList();
        List<Path> classPath = Stream.concat(tests.classPath().stream(), Stream.of(main)).toList();
        TestProcess.Outcome outcome = TestProcess.run(new TestProcess.Command(classPath, settings, names), tests.tests(),
                options.silence(), directory);
        if (outcome.isPassed() && selection.in(module).isComplete())
            store.storePass(module, new OutputStore.Pass(tests.key(), outcome.passed()));
        return new ModuleResult.Ran(module, outcome, tests.disabled());
    }
}
