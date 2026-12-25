package jolt.testing;

import java.util.List;
import java.util.SequencedMap;
import java.util.Set;
import java.util.stream.Collectors;
import jolt.model.TestModel;
import jolt.test.TestRun;
import jolt.source.JavaText;

/** Writes the main class of all tests, and the class of each module that it calls. */
final class MainSource {
    /** The name of the main class. */
    static final String NAME = "jolt.tests.TestMain";
    /** The simple name of the class of each module, in its main package. */
    static final String MODULE_CLASS = TestRun.MODULE_CLASS;

    private MainSource() {}

    /** Calls the tests of the modules in the given order, each with its main package. */
    static String mainOf(SequencedMap<String, String> modules) {
        Set<String> reserved = modules.values().stream().map(name -> name.split("\\.", 2)[0]).collect(Collectors.toSet());
        String run = free("run", reserved);
        return """
                package jolt.tests;

                public final class TestMain {
                    public static void main(String[] %2$s) throws Throwable {
                        var %1$s = jolt.test.TestRun.of(%2$s);
                %3$s        %1$s.finish();
                    }
                }
                """.formatted(run, free("arguments", reserved), modules.entrySet().stream().map(module -> "        if (" + run + ".selects("
                        + JavaText.literal(module.getKey()) + ")) " + module.getValue() + "." + MODULE_CLASS + ".run(" + run + ");\n")
                .collect(Collectors.joining()));
    }

    /** Runs the classes with tests in the given order. */
    static String moduleOf(String module, String mainPackage, List<TestModel> tests, Set<String> reserved) {
        String run = free("run", reserved);
        return """
                package %1$s;

                public final class %2$s {
                    public static void run(jolt.test.TestRun %3$s) throws java.lang.Throwable {
                %4$s    }
                }
                """.formatted(mainPackage, MODULE_CLASS, run, tests.stream().map(test -> "        " + run + ".test("
                        + JavaText.literal(module) + ", " + JavaText.literal(test.tests().name()) + ", "
                        + (test.packageName().equals(mainPackage) ? RunnerSource.simpleNameOf(test) : RunnerSource.nameOf(test))
                        + "::new);\n").collect(Collectors.joining()));
    }

    /** A name for a variable that hides none of the reserved names. */
    static String free(String name, Set<String> reserved) {
        String free = name;
        while (reserved.contains(free)) free += "_";
        return free;
    }
}
