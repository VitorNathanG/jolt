package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jolt.config.SettingSources;
import jolt.library.Libraries;
import jolt.web.runtime.Router;
import org.junit.jupiter.api.Test;

/** Names packages of libraries, whose classes are never needed. */
class LibraryReloadTest extends EngineTest {
    private static final String CHANGED = "libraries.txt changed; restart to apply it";

    @Test
    void moduleCannotHaveThePackageOfALibrary() throws Throwable {
        useLibraries("", Set.of("acme.shared"));
        write("state/Store.java", "package state; class Store {}");
        engine.initialize();

        write("state/Extra.java", "package acme.shared; class Extra {}");
        engine.reload();

        assertTrue(log.contains("compile error [state] " + source("state/Extra.java")
                + ": package acme.shared is in a library"), log::toString);
        assertTrue(log.getLast().startsWith("profile: compile-error "), log::toString);
    }

    /** The class in the package of the library would be generated. */
    @Test
    void mainPackageOfAModuleCannotBeInALibrary() throws Throwable {
        useLibraries("", Set.of("acme"));
        write("shop/Store.java", "package acme.store; class Store {}");
        write("shop/Page.java", "package acme.page; class Page {}");

        assertThrows(IllegalStateException.class, engine::initialize);

        assertEquals(List.of("compile error [shop] package acme is in a library, but Jolt generates a class of the module there,"
                        + " because its sources share this package"),
                log);
    }

    @Test
    void changedFileIsReportedOnceForEachChange() throws Throwable {
        useLibraries("# start", Set.of());
        write("libraries.txt", "# start");
        write("state/Store.java", "package state; class Store {}");
        engine.initialize();
        engine.reload();
        assertChanges(0);

        write("libraries.txt", "# second");
        Files.write(source("state/Store.java"), new byte[] {(byte) 0xff});
        engine.reload();
        assertChanges(1);
        write("state/Store.java", "package state; class Store {}");
        engine.reload();
        assertChanges(1);

        Files.write(source("libraries.txt"), new byte[] {(byte) 0xff});
        engine.reload();
        assertChanges(1);
        delete("libraries.txt");
        engine.reload();
        assertChanges(2);

        write("libraries.txt", "# start");
        engine.reload();
        assertChanges(2);
    }

    private void assertChanges(int count) {
        assertEquals(count, log.stream().filter(CHANGED::equals).count(), log::toString);
    }

    private void useLibraries(String text, Set<String> packages) throws Exception {
        engine = newEngine(Router::of, SettingSources.read(Map.of(), Map.of(), settingsFile()),
                new Libraries(source("libraries.txt"), text, List.of(), packages));
    }
}
