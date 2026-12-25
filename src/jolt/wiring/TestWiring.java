package jolt.wiring;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import jolt.model.TestModel;
import jolt.source.DeclarationPlaces;
import jolt.source.SourceModule;

/** Finds the tests in compiled classes, and generates the codecs that read their cases. */
public final class TestWiring {
    public sealed interface Result {
        /**
         * The classes with tests by name, whether they depend on something that Jolt cannot see, and the generated sources
         * by the binary names of their classes.
         */
        record Found(List<TestModel> tests, boolean needEveryRun, Map<String, String> codecs) implements Result {}

        record Rejected(List<ModuleWiring.Error> errors) implements Result {}
    }

    private final PlatformClasses platform;

    /** The JAR has the types for tests. */
    public TestWiring(Path frameworkJar, List<Path> libraries) { this.platform = new PlatformClasses(frameworkJar, libraries); }

    /**
     * Reads tests that were compiled without errors. Gets their class files by the binary names of their classes, the
     * directories with the class files of all modules that they can use, first of their own one, and the names under which a
     * test process finds the files with cases.
     */
    public Result read(SourceModule tests, Map<String, Path> files, List<Path> modules, Map<Path, String> caseFiles)
            throws IOException {
        try {
            ClassFinder classes = new ClassFinder(tests.name(), files, modules, platform);
            Set<String> sources = classes.ownClasses().stream().map(CompiledClass::sourceFile).collect(Collectors.toSet());
            PositionReader positions = new PositionReader(new DeclarationPlaces(tests, sources));
            ModuleErrors errors = new ModuleErrors(positions);
            Map<String, String> codecs = new HashMap<>();
            TestReader reader = new TestReader(tests.mainPackage(), classes, positions, errors, caseFiles, codecs);
            List<TestModel> found = reader.read();
            return errors.isEmpty() ? new Result.Found(found, reader.needsEveryRun(), codecs)
                    // Test classes can lead to the same error in a superclass that they share.
                    : new Result.Rejected(errors.all().stream().distinct().toList());
        } catch (ClassFinder.MissingClassException | GeneratedSource.LimitException e) {
            return rejected(e.getMessage());
        } catch (DeclarationPlaces.UnreadableException e) {
            return rejected("Jolt cannot read the compiled tests: " + e.getMessage());
        } catch (StackOverflowError | OutOfMemoryError e) {
            return rejected("Jolt cannot read the compiled tests: " + e);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static Result rejected(String message) {
        return new Result.Rejected(List.of(new ModuleWiring.Error(message, Optional.empty())));
    }
}
