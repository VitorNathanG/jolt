package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jolt.config.SettingSources;
import jolt.web.runtime.Router;
import org.junit.jupiter.api.Test;

/**
 * The module mail has the settings. The module web uses them by their class, direct by an interface and itself, and base by
 * a reference. The module user depends on direct. The module other is independent and has its own. Each controller counts its calls, so a new one starts at 1.
 */
class SettingsReloadTest extends EngineTest {
    private static final String REJECTED = "reload aborted — previous code keeps running";
    private static final String STARTED = "base 1 25, mail 1 a:25, web 1 a, direct 1 25, other 1 x";
    private static final String UNCHANGED = "base 2 25, mail 2 a:25, web 2 a, direct 2 25, other 2 x";

    private static final String CONTROLLER = """
            package %1$s;
            import jolt.web.*;
            @Controller public final class Page {
                private final %2$s source;
                private int calls;
                public Page(%3$s %2$s source) { this.source = source; }
                @Get("/%1$s") public HttpResponse<byte[]> get() {
                    return HttpResponse.text(200, "%1$s " + ++calls + " " + %4$s);
                }
            }
            """;

    private static final String MAIL = """
            package mail;
            import jolt.api.*;
            @Config("mail") public record Settings(String host, @Default("25") int port) implements base.Limit {
                public Settings {
                    if (host.startsWith("bad")) throw new IllegalArgumentException(host);
                }
                public int limit() { return port; }
            }
            """;

    private void start(String settings, Map<String, String> properties) throws Throwable {
        write("base/Limit.java", "package base; public interface Limit { int limit(); }");
        write("base/Names.java", "package base; public class Names { public static String of(String name) { return name; } }");
        write("base/Page.java", CONTROLLER.formatted("base", "base.Limit", "", "source.limit()"));
        write("mail/Settings.java", MAIL);
        write("mail/Page.java", CONTROLLER.formatted("mail", "mail.Settings", "",
                "base.Names.of(source.host()) + \":\" + source.port()"));
        write("web/Page.java", CONTROLLER.formatted("web", "mail.Settings", "", "source.host()"));
        write("direct/Page.java", CONTROLLER.formatted("direct", "base.Limit", "@jolt.api.Direct", "source.limit()"));
        write("user/User.java", "package user; public class User { direct.Page page; }");
        write("other/Settings.java", "package other; @jolt.api.Config(\"other\") public record Settings(String name) {}");
        write("other/Page.java", CONTROLLER.formatted("other", "other.Settings", "", "source.name()"));
        configure(settings);
        engine = newEngine(Router::of, SettingSources.read(properties, Map.of(), settingsFile()));
        engine.initialize();
    }

    private void start() throws Throwable {
        start("mail.host=a\nother.name=x\n", Map.of());
        assertEquals(STARTED, pages());
    }

    private void configure(String settings) throws IOException { Files.writeString(settingsFile(), settings); }

    private String pages() {
        return Stream.of("/base", "/mail", "/web", "/direct", "/other").map(this::get).collect(Collectors.joining(", "));
    }

    private void reload() throws IOException {
        log.clear();
        engine.reload();
    }

    private void assertLogged(String line) { assertTrue(log.contains(line), log::toString); }

    private void assertOutcome(String outcome) {
        assertTrue(log.getLast().startsWith("profile: " + outcome + " "), log::toString);
    }

    private void assertRejected(String... errors) {
        assertEquals(Stream.concat(Stream.of(errors), Stream.of(REJECTED)).toList(),
                log.stream().filter(line -> line.startsWith("configuration error") || line.equals(REJECTED)).toList(),
                log::toString);
        assertOutcome("configuration-rejected");
    }

    @Test
    void changedValueRecreatesItsUsersWithoutCompilation() throws Throwable {
        start();
        List<Path> outputs = outputFiles();

        configure("mail.host=a\nmail.port=26\nother.name=x\n");
        reload();

        assertEquals("base 2 26, mail 1 a:26, web 1 a, direct 1 26, other 2 x", pages(), log::toString);
        assertEquals(outputs, outputFiles());
        assertEquals(1, published.size());
        assertLogged("change detected: [" + settingsFile() + "]");
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 2: changes in [] — dropped=[")), log::toString);
        assertLogged("recreated for changed settings: [mail] (mail.port)");
        assertLogged("recreated for direct parameters: [direct, user]");
        assertOutcome("tier-2");

        write("mail/Page.java", CONTROLLER.formatted("mail", "mail.Settings", "",
                "\"edited \" + base.Names.of(source.host()) + \":\" + source.port()"));
        reload();

        assertEquals("base 3 26, mail 2 edited a:26, web 2 a, direct 2 26, other 3 x", pages(), log::toString);
        assertOutcome("tier-1");
    }

    @Test
    void changedDefaultGivesTheNewValue() throws Throwable {
        start();

        write("mail/Settings.java", MAIL.replace("\"25\"", "\"27\""));
        reload();

        assertEquals("mail 1 a:27", get("/mail"), log::toString);
        assertTrue(log.stream().noneMatch(line -> line.startsWith("recreated for changed settings")), log::toString);
    }

    /** The application sets a property at its start, which must have no effect. */
    @Test
    void changeWithoutEffectPreservesEverything() throws Throwable {
        write("base/Setter.java", "package base; @jolt.api.Service public class Setter {"
                + " public Setter() { System.setProperty(\"other.name\", \"changed\"); } }");
        try {
            start("mail.host=hidden\nother.name=x\n", Map.of("mail.host", "a"));
            assertEquals(STARTED, pages());
            assertEquals("changed", System.getProperty("other.name"));
            configure("mail.host=changed\nother.name=x\nunrelated=1\n");
            reload();
        } finally {
            System.clearProperty("other.name");
        }

        assertEquals(UNCHANGED, pages(), log::toString);
        assertLogged("no record of the running application has a changed value");
        assertOutcome("no-change");
        reload();
        assertLogged("sources match the running application");
    }

    /** Otherwise the next reload would find the same change of the file again. */
    @Test
    void changeWithoutEffectIsAcceptedTogetherWithEditsOfSources() throws Throwable {
        start();

        write("other/Page.java", CONTROLLER.formatted("other", "other.Settings", "", "\"edited \" + source.name()"));
        configure("mail.host=a\nother.name=x\nunrelated=1\n");
        reload();
        assertOutcome("tier-1");
        assertEquals(1, published.size());

        write("mail/Page.java", "package mail; public class Page { missing }");
        configure("mail.host=a\nother.name=x\nmail.hots=1\n");
        reload();
        assertOutcome("compile-error");
        assertEquals(2, published.size());
        assertEquals(List.of("configuration warning: mail.hots in " + settingsFile()
                + " is not read by any record (running version of [mail])"), warnings());

        reload();
        assertLogged("change detected: [mail/src/main/java/mail/Page.java]");
        assertEquals("base 2 25, mail 2 a:25, web 2 a, direct 2 25, other 2 edited x", pages(), log::toString);
    }

    @Test
    void methodEditTogetherWithAChangedValueRecreatesBothModules() throws Throwable {
        start();

        write("other/Page.java", CONTROLLER.formatted("other", "other.Settings", "", "\"edited \" + source.name()"));
        configure("mail.host=b\nother.name=x\n");
        reload();

        assertEquals("base 2 25, mail 1 b:25, web 1 b, direct 1 25, other 1 edited x", pages(), log::toString);
    }

    @Test
    void changedSignatureTogetherWithAChangedValueOfADependent() throws Throwable {
        start();

        write("base/Names.java", "package base; public class Names { public static String of(CharSequence name) { return name + \"!\"; } }");
        configure("mail.host=b\nother.name=x\n");
        reload();

        assertEquals("base 1 25, mail 1 b!:25, web 1 b, direct 1 25, other 2 x", pages(), log::toString);
    }

    @Test
    void changedValueIsAppliedAlthoughAModuleDoesNotCompile() throws Throwable {
        start();

        write("web/Page.java", "package web; public class Page { missing }");
        configure("mail.host=a\nother.name=y\n");
        reload();
        assertEquals("base 2 25, mail 2 a:25, web 2 a, direct 2 25, other 1 y", pages(), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("pending: [web] did not compile")), log::toString);
        assertOutcome("tier-2");

        write("mail/Settings.java", "package mail; public class Settings { missing }");
        configure("mail.host=b\nother.name=y\n");
        reload();
        assertEquals("base 3 25, mail 1 b:25, web 1 b, direct 1 25, other 2 y", pages(), log::toString);

        configure("other.name=y\nmail.port=x\n");
        reload();
        assertRejected("configuration error: mail.host (String) is missing; looked at property mail.host, variable MAIL_HOST"
                        + " and " + settingsFile() + " (running version of [mail])",
                "configuration error: mail.port in " + settingsFile() + " is not a valid int (running version of [mail])");
        assertEquals("base 4 25, mail 2 b:25, web 2 b, direct 2 25, other 3 y", pages(), log::toString);
    }

    @Test
    void invalidValueIsRejectedWithoutBeingLogged() throws Throwable {
        start();

        configure("mail.host=a\nmail.port=secret\nother.name=x\n");
        reload();
        assertRejected("configuration error: mail.port in " + settingsFile() + " is not a valid int");
        assertFalse(log.toString().contains("secret"), log::toString);

        configure("mail.host=bad secret\nother.name=x\n");
        reload();
        assertRejected("configuration error: mail.Settings (prefix mail) threw java.lang.IllegalArgumentException at"
                + " Settings.java:5; its message is left out because it can contain a value");
        assertFalse(log.toString().contains("secret"), log::toString);

        write("other/Page.java", CONTROLLER.formatted("other", "other.Settings", "", "\"edited \" + source.name()"));
        reload();
        assertOutcome("configuration-rejected");
        assertEquals(UNCHANGED, pages(), log::toString);
        assertEquals(List.of(), published);

        configure("mail.host=a\nother.name=x\n");
        reload();
        assertEquals("base 3 25, mail 3 a:25, web 3 a, direct 3 25, other 3 edited x", pages(), log::toString);
        assertOutcome("tier-1");

        configure("mail.host=b\nother.name=x\n");
        reload();
        assertEquals("mail 1 b:25", get("/mail"), log::toString);
    }

    @Test
    void unusableFileIsRejected() throws Throwable {
        start();

        configure("mail.host=\\u12\n");
        reload();
        assertRejected("configuration error: " + settingsFile() + " has a malformed \\u escape");
        assertEquals(UNCHANGED, pages(), log::toString);

        Files.delete(settingsFile());
        Files.createDirectory(settingsFile());
        String failure = assertThrows(IOException.class, this::reload).toString();
        assertEquals("configuration error: " + settingsFile() + " cannot be read", failure);

        Files.delete(settingsFile());
        configure("mail.host=b\nother.name=x\n");
        reload();
        assertEquals("mail 1 b:25", get("/mail"), log::toString);
    }

    @Test
    void namedFileMustStayPresent() throws Throwable {
        Path named = settingsFile().resolveSibling("named.properties");
        Files.writeString(named, "mail.host=a\nother.name=x\n");
        start("", Map.of("jolt.config", named.toString()));
        assertEquals(STARTED, pages());

        Files.delete(named);
        reload();

        assertRejected("configuration error: " + named + ", named by property jolt.config, does not exist");
        assertEquals(UNCHANGED, pages(), log::toString);
    }

    @Test
    void optionalFileCanDisappearAndReturn() throws Throwable {
        start("mail.port=26\n", Map.of("mail.host", "a", "other.name", "x"));
        assertEquals("mail 1 a:26", get("/mail"));

        Files.delete(settingsFile());
        reload();
        assertEquals("mail 1 a:25", get("/mail"), log::toString);

        configure("mail.port=27\n");
        reload();
        assertEquals("mail 1 a:27", get("/mail"), log::toString);
    }

    @Test
    void removedModuleNeedsNoSettings() throws Throwable {
        start();

        delete("other/Page.java");
        delete("other/Settings.java");
        configure("mail.host=a\n");
        reload();

        assertEquals("mail 2 a:25", get("/mail"), log::toString);
        assertEquals("web 2 a", get("/web"), log::toString);
        assertFalse(engine.moduleOrder().contains("other"));
        assertEquals(1, published.size());
    }

    @Test
    void unreadKeysAreReportedWhenTheyChange() throws Throwable {
        start("mail.host=a\nother.name=x\nmail.hots=secret\nunrelated=1\n", Map.of());
        String warning = "configuration warning: mail.hots in " + settingsFile() + " is not read by any record";
        assertEquals(List.of(warning), warnings());

        configure("mail.host=b\nother.name=x\nmail.hots=other\n");
        reload();
        assertEquals(List.of(), warnings());

        configure("mail.host=b\nother.name=x\n");
        reload();
        assertEquals(List.of(), warnings());

        configure("mail.host=b\nother.name=x\nmail.hots=again\n");
        reload();
        assertEquals(List.of(warning), warnings());
        assertOutcome("no-change");

        configure("other.name=x\nmail.hots=again\nmail.prot=1\n");
        reload();
        assertEquals(List.of(warning, warning.replace("hots", "prot")), warnings());
        assertOutcome("configuration-rejected");
    }

    private List<String> warnings() {
        return log.stream().filter(line -> line.startsWith("configuration warning")).toList();
    }

    @Test
    void settingsOfTwoModulesMustNotShareAVariable() throws Throwable {
        start();

        write("other/Settings.java", "package other; @jolt.api.Config(\"mailHost\") public record Settings(\nString name) {}");
        write("mail/Extra.java", "package mail; @jolt.api.Config(\"mail\") public record Extra(@jolt.api.Default(\"\") String host_name) {}");
        reload();

        assertWiringRejected(log, "other/Settings.java:2", "the settings mail.host_name of mail.Extra and mailHost.name of"
                + " other.Settings have the same variable MAIL_HOST_NAME");
    }
}
