package jolt.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import jolt.compile.CompileErrors;
import jolt.compile.CompiledClasses;
import jolt.compile.GeneratedCompiler;
import jolt.compile.ModuleCompiler;
import jolt.compile.ModuleFingerprint;
import jolt.compile.TestCompiler;
import jolt.library.Libraries;
import jolt.model.ModuleModel;
import jolt.model.ObjectGraph;
import jolt.model.TestModel;
import jolt.model.WiringException;
import jolt.release.BuildException;
import jolt.release.ReleaseBuild;
import jolt.source.ApplicationGraph;
import jolt.source.ResourceFile;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import jolt.source.TestSources;
import jolt.test.Selection;
import jolt.wiring.ModuleWiring;
import jolt.wiring.TestWiring;

/** Compiles an application and its tests, as far as a store does not have the outputs, and prepares a process for each module. */
final class TestBuild {
    private static final String CLASSES = "classes";
    private static final String GENERATED = "generated";
    private static final String SOURCE = "source";
    private static final String DATA = "data";
    private static final String FINGERPRINT = "fingerprint";
    private static final String FRAMEWORK = "framework.jar";
    private static final String RESOURCES = "resources.jar";

    /** A test that does not run, and why. */
    record DisabledTest(String type, String method, String name, String reason) {
        String place() { return type + "." + name; }
    }

    /**
     * The tests of a module that can run. The key covers everything that decides their results. Selected are all tests of the
     * module, or only some.
     */
    record Prepared(String module, String key, boolean needEveryRun, Path runners, List<Path> classPath, List<RunnerSource.Expected> tests,
                    List<DisabledTest> disabled) {}

    /** The main class, the modules in their order, and the errors of the others. */
    record Result(Optional<Path> main, List<Prepared> modules, Map<String, List<String>> errors) {}

    /** A compiled module of the application. */
    private record Compiled(OutputStore.Output output, String fingerprint, ModuleModel model) {
        Path classes() { return output.resolve(CLASSES); }
        Path generated() { return output.resolve(GENERATED); }
    }

    /** The tests of a module have errors. */
    private static final class ModuleException extends Exception {
        private final transient List<String> errors;

        ModuleException(List<String> errors) { this.errors = errors; }
    }

    private final OutputStore store;
    private final ApplicationGraph application;
    private final TestSources sources;
    private final Libraries libraries;
    private final Path frameworkJar;
    private final Consumer<String> compilations;
    /** The key of what every output depends on. */
    private final String environment;
    private final Map<String, Compiled> modules = new LinkedHashMap<>();
    private final Map<String, RunnerSource.Factory> factories = new HashMap<>();
    /** The JARs with the resource files of modules, each of which is read completely when it is asked for. */
    private final Map<String, OutputStore.Output> resourceJars = new HashMap<>();
    private final TestCompiler compiler;
    private final GeneratedCompiler generatedCompiler;
    private final TestWiring wiring;
    private ObjectGraph graph;
    /** The first part of the name of each package, which a variable would hide. */
    private Set<String> packageStarts;

    /** The consumer gets a description of each compilation. */
    TestBuild(OutputStore store, ApplicationGraph application, TestSources sources, Libraries libraries, Path frameworkJar,
              Consumer<String> compilations) throws IOException {
        this.store = store;
        this.application = application;
        this.sources = sources;
        this.libraries = libraries;
        this.frameworkJar = frameworkJar;
        this.compilations = compilations;
        this.environment = new Key("environment").add(contentOf(frameworkJar)).add(System.getProperty("java.home"))
                .add(Stream.of("java.vendor.version", "java.runtime.version", "java.vm.name", "java.vm.version", "os.arch")
                        .map(name -> name + "=" + System.getProperty(name)).toList())
                .add(ModuleLayer.boot().modules().stream().map(Module::getName).sorted().toList())
                .add(libraries.all().stream().map(Libraries.Library::checksum).toList()).value();
        this.compiler = new TestCompiler(frameworkJar, libraries.jars());
        this.generatedCompiler = new GeneratedCompiler(frameworkJar, libraries.jars());
        this.wiring = new TestWiring(frameworkJar, libraries.jars());
    }

    /** The names and bytes of the files in a JAR, without their dates. */
    private static String contentOf(Path jar) throws IOException {
        SortedMap<String, String> contents = new TreeMap<>();
        try (ZipFile file = new ZipFile(jar.toFile())) {
            for (ZipEntry entry : file.stream().toList())
                contents.put(entry.getName(), Key.of(file.getInputStream(entry).readAllBytes()));
        }
        Key key = new Key("jar");
        contents.forEach((name, digest) -> key.add(name).add(digest));
        return key.value();
    }

    /** Fails if the application has errors, because then no test can run. */
    Result build(Selection selection) throws BuildException, IOException {
        compileApplication();
        Map<String, List<String>> packageErrors = sources.packageErrors(application, libraries.packages());
        List<Prepared> prepared = new ArrayList<>();
        Map<String, Path> moduleClasses = new LinkedHashMap<>();
        Map<String, List<String>> errors = new LinkedHashMap<>();
        for (String module : application.order()) {
            if (!sources.modules().containsKey(module) || !selection.isEmpty() && selection.in(module).isEmpty()) continue;
            try {
                if (packageErrors.containsKey(module)) throw new ModuleException(packageErrors.get(module));
                Prepared tests = prepare(module, selection.in(module));
                prepared.add(tests);
                moduleClasses.put(module, tests.runners());
            } catch (ModuleException e) {
                errors.put(module, e.errors);
            }
        }
        return new Result(moduleClasses.isEmpty() ? Optional.empty() : Optional.of(compileMain(moduleClasses)), prepared, errors);
    }

    /** Compiles the modules in their order, except those that depend on one with errors. */
    private void compileApplication() throws BuildException, IOException {
        Path framework = store.available("framework", new Key("framework").add(environment).value(),
                directory -> ReleaseBuild.writeFramework(frameworkJar, directory.resolve(FRAMEWORK))).resolve(FRAMEWORK);
        ModuleCompiler moduleCompiler = ModuleCompiler.forRelease(framework, libraries.jars());
        List<String> errors = new ArrayList<>();
        for (String name : application.order()) {
            Set<String> dependencies = application.dependenciesOf(name);
            if (!modules.keySet().containsAll(dependencies)) continue;
            errors.addAll(compileModule(application.module(name), dependencies, moduleCompiler));
        }
        if (!errors.isEmpty()) throw new BuildException(errors);
        try {
            graph = new ObjectGraph(modules.values().stream().map(Compiled::model).toList());
        } catch (WiringException e) {
            throw new BuildException(e.errors().stream().map(CompileErrors::of).toList());
        }
        packageStarts = packageStarts();
        modules.values().forEach(module -> {
            for (int index = 0; index < module.model().objects().size(); index++)
                factories.put(module.model().objects().get(index).name(), new RunnerSource.Factory(module.model().bootstrap(), index));
        });
    }

    /** An output that has no errors of the user. */
    private static OutputStore.Output available(OutputStore.Result result) {
        return switch (result) {
            case OutputStore.Result.Available(OutputStore.Output output) -> output;
            case OutputStore.Result.Failed(List<String> errors) -> throw new IllegalStateException(String.join("\n", errors));
        };
    }

    private List<String> compileModule(SourceModule module, Set<String> dependencies, ModuleCompiler moduleCompiler)
            throws IOException {
        List<Path> used = classesOf(dependencies);
        List<ModuleModel> compiled = new ArrayList<>();
        String key = keyOf("module", module, dependencies).value();
        OutputStore.Result result = store.get(module.name() + "/classes", key, directory -> {
            compilations.accept("compiled " + module.name());
            Path classes = directory.resolve(CLASSES);
            ModuleCompiler.CompilationResult written =
                    moduleCompiler.compile(module,
                            new ModuleCompiler.Output(classes, directory.resolve(GENERATED), directory.resolve(SOURCE)), used);
            written.model().ifPresent(compiled::add);
            if (written.errors().isEmpty()) Files.writeString(directory.resolve(FINGERPRINT), fingerprintOf(classes));
            return written.errors();
        });
        if (!(result instanceof OutputStore.Result.Available(OutputStore.Output output)))
            return ((OutputStore.Result.Failed) result).errors();
        if (compiled.isEmpty()) {
            ModuleCompiler.CompilationResult read = moduleCompiler.read(module, output.resolve(CLASSES), used);
            if (!read.errors().isEmpty()) return read.errors();
            compiled.add(read.model().orElseThrow());
        }
        modules.put(module.name(),
                new Compiled(output, Files.readString(output.resolve(FINGERPRINT)), compiled.getFirst()));
        return List.of();
    }

    private static String fingerprintOf(Path classes) throws IOException {
        Key key = new Key("fingerprint");
        new TreeMap<>(ModuleFingerprint.of(classes).classDigests()).forEach((name, digest) -> key.add(name).add(digest));
        return key.value();
    }

    /** Everything that decides the result of a compilation: the sources, and what they can see of other modules. */
    private Key keyOf(String kind, SourceModule module, Collection<String> used) {
        Key key = new Key(kind).add(environment).add(module.name());
        for (SourceFile source : module.sources()) key.add(source.path().toString()).add(source.text());
        return addFingerprints(key.add("modules"), used);
    }

    private Key addFingerprints(Key key, Collection<String> used) {
        for (String name : new TreeSet<>(used)) key.add(name).add(modules.get(name).fingerprint());
        return key;
    }

    private List<Path> classesOf(Collection<String> names) {
        return names.stream().map(modules::get).map(Compiled::classes).toList();
    }

    private Prepared prepare(String module, Selection selection) throws ModuleException, IOException {
        if (sources.modules().get(module).isEmpty()) throw withoutTests(module);
        SourceModule tests = sources.testsOf(module, application);
        Set<String> dependencies = TestSources.dependenciesOf(tests, application);
        Set<String> visible = with(module, dependencies);
        Path moduleOutput = modules.get(module).classes();
        OutputStore.Output compiled = require(store.get(module + "/tests", keyOf("tests", tests, visible).value(), directory -> {
            compilations.accept("compiled the tests of " + module);
            return compiler.compileTests(tests, directory.resolve(CLASSES), moduleOutput, classesOf(dependencies));
        }));
        Map<String, Path> files = CompiledClasses.byName(compiled.resolve(CLASSES));
        Set<String> ownNames = CompiledClasses.byName(moduleOutput).keySet();
        rejectNames(module, ownNames, files.keySet());
        Set<String> allNames = Stream.concat(ownNames.stream(), files.keySet().stream()).collect(Collectors.toSet());

        Map<Path, String> caseFiles = sources.caseFilesOf(module);
        TestWiring.Result.Found found = read(tests, files,
                Stream.concat(Stream.of(moduleOutput), classesOf(dependencies).stream()).toList(), caseFiles);
        rejectUnused(caseFiles.keySet(), found.tests());
        if (found.tests().isEmpty()) throw withoutTests(module);
        requireDifferentNames(module, found.tests());
        rejectNamesOfRunners(module, allNames, found.tests());

        Map<String, String> runners = new TreeMap<>();
        List<RunnerSource.Expected> expected = new ArrayList<>();
        Set<String> created = new TreeSet<>();
        List<String> errors = new ArrayList<>();
        for (TestModel test : found.tests()) {
            Set<String> types = typesIn(test.packageName(), allNames);
            try {
                RunnerSource runner = new RunnerSource(test, module, graph, factories, expected.size(), reserved(types));
                for (String name : with("jolt", with("java", runner.modules().stream().map(used -> startOf(mainPackageOf(used))).toList())))
                    if (types.contains(name) || isImported(name))
                        errors.add(CompileErrors.in(module, "error: a class with the name " + name + " hides a package that the"
                                + " generated source of " + test.tests().name() + " needs"));
                runners.put(RunnerSource.nameOf(test), runner.write());
                expected.addAll(runner.expected());
                created.addAll(runner.modules());
            } catch (WiringException e) {
                e.errors().forEach(error -> errors.add(CompileErrors.of(error)));
            }
        }
        String mainPackage = mainPackageOf(module);
        String start = startOf(mainPackage);
        if (isImported(start)) errors.add(CompileErrors.in(module, "error: the package " + mainPackage + " starts with the name of a class"
                + " that Java imports everywhere, so generated source cannot call the tests"));
        if (MainSource.NAME.endsWith("." + start)) errors.add(CompileErrors.in(module, "error: the package " + mainPackage + " starts with the"
                + " name of the generated main class, so it cannot call the tests"));
        Set<String> mainTypes = typesIn(mainPackage, allNames);
        List<String> others = found.tests().stream().map(TestModel::packageName).filter(name -> !name.equals(mainPackage))
                .map(TestBuild::startOf).filter(name -> !name.equals(start)).toList();
        for (String name : with("jolt", with("java", with(start, others))))
            if (mainTypes.contains(name) || others.contains(name) && isImported(name))
                errors.add(CompileErrors.in(module, "error: a class with the name " + name + " hides a package that the generated source of "
                        + mainPackage + "." + MainSource.MODULE_CLASS + " needs"));
        if (!errors.isEmpty()) throw new ModuleException(errors);
        runners.put(mainPackage + "." + MainSource.MODULE_CLASS,
                MainSource.moduleOf(module, mainPackage, found.tests(), reserved(mainTypes)));

        runners.putAll(found.codecs());

        Set<String> needed = new TreeSet<>(visible);
        for (String name : created) needed.addAll(with(name, application.dependenciesOf(name)));
        OutputStore.Output runnerOutput = compileRunners(module, runners, found, compiled, needed);

        rejectNamesOfResources(module, caseFiles, needed);
        Key run = new Key("run").add(environment).add(runnerOutput.digest()).add(compiled.digest());
        // A directory on a file system that ignores case would find names that differ from those in the JARs.
        List<Path> classPath = new ArrayList<>();
        for (String name : needed) {
            if (application.resourcesOf(name).isEmpty()) continue;
            OutputStore.Output resources = storeResources(name);
            classPath.add(resources.resolve(RESOURCES));
            run.add("resources").add(name).add(resources.digest());
        }
        classPath.addAll(List.of(runnerOutput.resolve(CLASSES), runnerOutput.resolve(DATA), compiled.resolve(CLASSES)));
        for (String name : needed) {
            Compiled used = modules.get(name);
            classPath.addAll(List.of(used.classes(), used.generated()));
            run.add(name).add(used.output().digest());
        }
        classPath.addAll(libraries.jars());
        classPath.add(frameworkJar);
        sources.settings().ifPresentOrElse(settings -> run.add("settings").add(settings), () -> run.add("no settings"));
        return new Prepared(module, run.value(), found.needEveryRun(), runnerOutput.resolve(CLASSES), classPath,
                expected.stream().filter(test -> selection.has(test.type(), test.method())).toList(), disabled(found.tests(), selection));
    }

    /** The class path has one file with each name. */
    private void rejectNamesOfResources(String module, Map<Path, String> caseFiles, Set<String> needed) throws ModuleException {
        List<String> errors = new ArrayList<>();
        for (String name : needed)
            for (ResourceFile resource : application.resourcesOf(name))
                caseFiles.forEach((file, caseName) -> {
                    if (caseName.equals(resource.name())) errors.add(file + ": has the name of the resource file " + resource.path());
                });
        if (!errors.isEmpty()) throw new ModuleException(errors);
    }

    /** The content in the output is that of the key, also if a file changed since it was read. */
    private OutputStore.Output storeResources(String module) throws IOException {
        OutputStore.Output known = resourceJars.get(module);
        if (known != null) return known;
        Key key = new Key("resources");
        for (ResourceFile file : application.resourcesOf(module)) key.add(file.name()).add(file.digest());
        OutputStore.Output stored = store.available(module + "/resources", key.value(),
                directory -> ReleaseBuild.writeResources(application.resourcesOf(module), directory.resolve(RESOURCES)));
        resourceJars.put(module, stored);
        return stored;
    }

    private static Set<String> with(String name, Collection<String> others) {
        Set<String> all = new TreeSet<>(others);
        all.add(name);
        return all;
    }

    private static OutputStore.Output require(OutputStore.Result result) throws ModuleException {
        return switch (result) {
            case OutputStore.Result.Available(OutputStore.Output output) -> output;
            case OutputStore.Result.Failed(List<String> errors) -> throw new ModuleException(errors);
        };
    }

    private static ModuleException error(String module, String text) {
        return new ModuleException(List.of(CompileErrors.in(module, "error: " + text)));
    }

    private ModuleException withoutTests(String module) {
        return error(module, sources.root().resolve(module).resolve("src/test") + ": there is no test");
    }

    /** The class path has one class with each name. */
    private static void rejectNames(String module, Set<String> taken, Set<String> tests) throws ModuleException {
        List<String> errors = new ArrayList<>();
        for (String name : tests) {
            String simple = name.substring(name.lastIndexOf('.') + 1);
            if (taken.contains(name)) errors.add("the module already has a class " + name);
            else if (isGeneratedForTests(simple) || simple.equals(ModuleModel.BOOTSTRAP)
                    || simple.startsWith(ModuleModel.BOOTSTRAP + "$")) errors.add(reserved(name));
        }
        for (String name : taken)
            if (isGeneratedForTests(name.substring(name.lastIndexOf('.') + 1))) errors.add(reserved(name));
        throwIfAny(module, errors);
    }

    private static boolean isGeneratedForTests(String simpleName) {
        return simpleName.startsWith(TestModel.CODECS) || simpleName.equals(MainSource.MODULE_CLASS);
    }

    private static void rejectNamesOfRunners(String module, Set<String> names, List<TestModel> tests) throws ModuleException {
        throwIfAny(module, tests.stream().map(RunnerSource::nameOf).filter(names::contains).map(TestBuild::reserved).toList());
    }

    private static String reserved(String name) { return "the name " + name + " is reserved for a generated class"; }

    private static void throwIfAny(String module, List<String> errors) throws ModuleException {
        if (!errors.isEmpty())
            throw new ModuleException(errors.stream().map(error -> CompileErrors.in(module, "error: " + error)).toList());
    }

    private TestWiring.Result.Found read(SourceModule tests, Map<String, Path> files, List<Path> visible,
                                         Map<Path, String> caseFiles) throws ModuleException, IOException {
        return switch (wiring.read(tests, files, visible, caseFiles)) {
            case TestWiring.Result.Found found -> found;
            case TestWiring.Result.Rejected(List<ModuleWiring.Error> errors) ->
                    throw new ModuleException(errors.stream().map(error -> CompileErrors.of(tests.name(), error)).toList());
        };
    }

    private static Set<TestModel.CaseFile> filesIn(List<TestModel> tests) {
        return tests.stream().flatMap(test -> test.tests().all()).flatMap(group -> group.tests().stream())
                .map(TestModel.Test::content).filter(TestModel.Content.FromFile.class::isInstance)
                .map(content -> ((TestModel.Content.FromFile) content).file()).collect(Collectors.toSet());
    }

    private static void rejectUnused(Set<Path> files, List<TestModel> tests) throws ModuleException {
        Set<String> named = filesIn(tests).stream().map(TestModel.CaseFile::path).collect(Collectors.toSet());
        List<String> errors = files.stream().map(Path::toString).filter(file -> !named.contains(file)).sorted()
                .map(file -> file + ": no test names this file with @JsonCases").toList();
        if (!errors.isEmpty()) throw new ModuleException(errors);
    }

    private static void requireDifferentNames(String module, List<TestModel> tests) throws ModuleException {
        Set<String> names = new HashSet<>();
        for (String name : tests.stream().flatMap(test -> test.tests().all()).map(TestModel.Group::name).toList())
            if (!names.add(name)) throw error(module, "two classes with tests have the name " + name);
    }

    /** The simple names of the classes in a package that are not nested. */
    private static Set<String> typesIn(String packageName, Set<String> names) {
        String start = packageName + ".";
        return names.stream()
                .filter(name -> name.startsWith(start)).map(name -> name.substring(start.length()))
                .filter(name -> name.indexOf('.') < 0 && name.indexOf('$') < 0).collect(Collectors.toSet());
    }

    /** What a variable would hide: classes of the package, and the first part of the name of each package. */
    private Set<String> reserved(Set<String> types) {
        Set<String> reserved = new HashSet<>(types);
        reserved.addAll(packageStarts);
        return reserved;
    }

    private Set<String> packageStarts() throws IOException {
        Set<String> names = new HashSet<>(List.of("jolt", "java"));
        names.addAll(libraries.packages());
        for (Compiled module : modules.values()) {
            names.add(module.model().mainPackage());
            names.addAll(CompiledClasses.packagesIn(module.classes()));
        }
        names.addAll(sources.packages());
        return names.stream().map(TestBuild::startOf).collect(Collectors.toSet());
    }

    private String mainPackageOf(String module) { return application.module(module).mainPackage(); }

    private static String startOf(String packageName) { return packageName.split("\\.", 2)[0]; }

    /** Whether Java imports a class with the name into every source. */
    private static boolean isImported(String name) {
        return Object.class.getResource(name + ".class") != null;
    }

    private OutputStore.Output compileRunners(String module, Map<String, String> runners, TestWiring.Result.Found found,
                                              OutputStore.Output tests, Set<String> needed) throws ModuleException, IOException {
        Key key = new Key("runners").add(environment).add(module).add(tests.digest());
        runners.forEach((name, text) -> key.add(name).add(text));
        SortedMap<String, byte[]> data = new TreeMap<>();
        for (TestModel.CaseFile file : filesIn(found.tests()))
            data.put(file.resource(), sources.caseFiles().get(Path.of(file.path())));
        data.forEach((name, content) -> key.add(name).add(content));
        addFingerprints(key.add("modules"), needed);
        return require(store.get(module + "/runner", key.value(), directory -> {
            compilations.accept("compiled the generated source for " + module);
            Path files = Files.createDirectories(directory.resolve(DATA));
            for (var file : data.entrySet()) {
                Path target = files.resolve(file.getKey());
                Files.createDirectories(target.getParent());
                Files.write(target, file.getValue());
            }
            GeneratedCompiler.write(runners, directory.resolve(SOURCE));
            List<Path> classPath = new ArrayList<>(List.of(tests.resolve(CLASSES)));
            for (String name : needed) classPath.addAll(List.of(modules.get(name).classes(), modules.get(name).generated()));
            return generatedCompiler.compile(module, runners, directory.resolve(CLASSES), classPath);
        }));
    }

    private static List<DisabledTest> disabled(List<TestModel> tests, Selection selection) {
        return tests.stream().flatMap(test -> test.tests().all()).flatMap(group -> group.tests().stream()
                .filter(test -> test.disabled().isPresent() && selection.has(group.name(), test.method()))
                .map(test -> new DisabledTest(group.name(), test.method(), test.name(), test.disabled().get()))).toList();
    }

    /** Returns the directory with the class that calls the tests of all given modules. */
    private Path compileMain(Map<String, Path> moduleClasses) throws IOException {
        SequencedMap<String, String> mainPackages = new LinkedHashMap<>();
        moduleClasses.keySet().forEach(module -> mainPackages.put(module, mainPackageOf(module)));
        Map<String, String> source = Map.of(MainSource.NAME, MainSource.mainOf(mainPackages));
        return available(store.get("main", new Key("main").add(environment).add(source.values()).value(), directory -> {
            compilations.accept("compiled the main class of the tests");
            GeneratedCompiler.write(source, directory.resolve(SOURCE));
            return generatedCompiler.compile("tests", source, directory.resolve(CLASSES), moduleClasses.values());
        })).resolve(CLASSES);
    }
}
