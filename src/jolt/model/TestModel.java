package jolt.model;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * A class with tests that is not nested in another one, with everything that generated source needs to call them. Types and
 * calls are written as in a source of the same package.
 */
public record TestModel(String packageName, Group tests) {
    /** The simple name of the generated class in each package that reads JSON files for tests. */
    public static final String CODECS = "JoltTestJson";

    /**
     * The tests of one class.
     *
     * @param name selects the class in its module
     * @param extensions those that the classes around this one do not have, from the outermost
     * @param before the methods in the order of their calls, like the other lists of methods
     */
    public record Group(String name, Created object, List<Created> extensions, List<String> beforeAll, List<String> afterAll,
                        List<String> before, List<String> after, List<Test> tests, List<Group> nested) {
        public Group {
            extensions = List.copyOf(extensions);
            beforeAll = List.copyOf(beforeAll);
            afterAll = List.copyOf(afterAll);
            before = List.copyOf(before);
            after = List.copyOf(after);
            tests = List.copyOf(tests);
            nested = List.copyOf(nested);
        }

        /** Whether one of its tests, or of those in nested classes, is not disabled. */
        public boolean canRun() { return all().anyMatch(group -> group.tests().stream().anyMatch(test -> test.disabled().isEmpty())); }

        /** This one and all that are nested in it, in the order in which they run. */
        public Stream<Group> all() { return Stream.concat(Stream.of(this), nested.stream().flatMap(Group::all)); }
    }

    /** An object that is created for the tests. The model has one dependency for each type of a parameter. */
    public record Created(ObjectModel model, String type, List<String> parameterTypes) {
        public Created { parameterTypes = List.copyOf(parameterTypes); }
    }

    /**
     * A test, whose method has a parameter only if there are cases.
     *
     * @param text its name in the report, if that is not the one of the method
     * @param disabled the reason why it does not run
     * @param limitSeconds zero without a limit
     * @param parameterType the type of the parameter, if the values are known only at run time
     */
    public record Test(String method, Optional<String> text, Optional<String> disabled, int limitSeconds,
                       Optional<String> parameterType, Content content) {
        /** The name in the report. */
        public String name() { return text.orElse(method); }
    }

    /** How often a test runs, and with which values. */
    public sealed interface Content {
        record Once() implements Content {}

        /** The arguments of each call. */
        record Literals(List<Arguments> cases) implements Content {
            public Literals { cases = List.copyOf(cases); }
        }

        /** The call returns a list with the values. */
        record FromMethod(String call) implements Content {}

        /** The codec reads a list of the type, which is no primitive one. */
        record FromFile(CaseFile file, String elementType, String codec) implements Content {}

        /** The method returns tests. */
        record AtRunTime() implements Content {}
    }

    /** Arguments as they are written in a source, and as a report shows them. */
    public record Arguments(String source, String text) {}

    /** The path of a file with cases, and the name under which a test process finds it. */
    public record CaseFile(String path, String resource) {}
}
