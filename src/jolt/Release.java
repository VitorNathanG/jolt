package jolt;

import jolt.release.BuildException;
import jolt.release.ReleaseBuild;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;

/** Command that builds an executable JAR from the sources of an application. */
public final class Release {
    public static void main(String[] arguments) throws URISyntaxException {
        if (arguments.length != 2 || arguments[0].isEmpty() || arguments[1].isEmpty())
            fail(List.of("usage: jolt.Release <source root> <file.jar>"));
        Path framework = Path.of(Release.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try {
            new ReleaseBuild(framework, System.err::println).build(arguments[0], arguments[1]);
        } catch (BuildException e) {
            fail(e.errors());
        } catch (IOException e) {
            fail(List.of("the release build failed: " + e));
        }
    }

    private static void fail(List<String> errors) {
        errors.forEach(System.err::println);
        System.exit(1);
    }
}
