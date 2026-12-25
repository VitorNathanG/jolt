package jolt;

import jolt.release.BuildException;
import jolt.test.Selection;
import jolt.testing.TestCommand;
import jolt.testing.TestOptions;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Command that runs the tests of an application. */
public final class Tests {
    private static final String USAGE = "usage: jolt.Tests [--all] [--jobs=<number>] [--silence=<seconds>] <source root> <test root>"
            + " [<module> | <module>/<class> | <module>/<class>.<test>]...";
    private static final Path STATE = Path.of("work", "tests");

    public static void main(String[] arguments) throws URISyntaxException, InterruptedException {
        boolean all = false;
        int jobs = TestOptions.DEFAULT.jobs();
        Duration silence = TestOptions.DEFAULT.silence();
        List<String> names = new ArrayList<>();
        for (String argument : arguments) {
            if (argument.equals("--all")) all = true;
            else if (argument.startsWith("--jobs=")) jobs = numberIn(argument);
            else if (argument.startsWith("--silence=")) silence = Duration.ofSeconds(numberIn(argument));
            else if (argument.startsWith("--") || argument.isEmpty()) fail(List.of(USAGE));
            else names.add(argument);
        }
        if (names.size() < 2) fail(List.of(USAGE));
        Path framework = Path.of(Tests.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try {
            boolean passed = new TestCommand(framework, STATE, System.out::println, System.err::println).run(names.get(0), names.get(1),
                    new TestOptions(all, jobs, silence, new Selection(names.subList(2, names.size()))));
            if (!passed) System.exit(1);
        } catch (BuildException e) {
            fail(e.errors());
        } catch (IOException e) {
            fail(List.of("the tests cannot run: " + e));
        }
    }

    private static int numberIn(String option) {
        try {
            int number = Integer.parseInt(option.substring(option.indexOf('=') + 1));
            if (number > 0) return number;
        } catch (NumberFormatException e) {
            // The message is the same as for zero.
        }
        fail(List.of(option + " needs a positive number", USAGE));
        throw new IllegalStateException("the process ends");
    }

    private static void fail(List<String> errors) {
        errors.forEach(System.err::println);
        System.exit(1);
    }
}
