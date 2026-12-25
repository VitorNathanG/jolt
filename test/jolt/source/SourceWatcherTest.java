package jolt.source;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Polls real files at explicit times, in milliseconds. */
class SourceWatcherTest {
    @TempDir
    private Path directory;
    private Path root;
    private Path settings;
    private Path libraries;
    private Path store;
    private Path page;
    private SourceWatcher watcher;
    private final List<String> log = new ArrayList<>();
    private int signals;
    private Edit duringSignal = () -> {};

    @BeforeEach
    void acceptInitialSources() throws IOException {
        root = directory.resolve("source");
        settings = directory.resolve("application.properties");
        libraries = root.resolve("libraries.txt");
        store = write("state/Store.java", "class Store {}");
        page = write("web/Page.java", "class Page {}");
        watcher = new SourceWatcher(root, List.of(settings, libraries), 5, this::signal, log::add);
        assertTrue(signalsAt(0));
        assertFalse(signalsAt(0));
    }

    @Test
    void firstPollSignalsWithoutSources() throws IOException {
        Files.delete(store);
        Files.delete(page);
        watcher = new SourceWatcher(root, List.of(settings, libraries), 5, this::signal, log::add);

        assertTrue(signalsAt(0));
        assertFalse(signalsAt(1));
    }

    @Test
    void emptyFileHoldsTheFirstSignal() throws IOException {
        Files.writeString(store, "");
        watcher = new SourceWatcher(root, List.of(settings, libraries), 5, this::signal, log::add);

        assertSignalsOnlyAfterSettling();
    }

    @Test
    void addedFileSignalsOnce() throws IOException {
        write("state/Added.java", "class Added {}");

        assertTrue(signalsAt(1));
        assertFalse(signalsAt(2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"application.properties", "source/libraries.txt"})
    void fileThatIsNoSourceIsObserved(String name) throws IOException {
        Path file = directory.resolve(name);
        Files.writeString(file, "a.x=1");
        assertTrue(signalsAt(1));
        assertFalse(signalsAt(2));

        Files.writeString(file, "a.x=10");
        assertTrue(signalsAt(3));

        Files.delete(file);
        assertSignalsOnlyAfterSettling();
    }

    /** Java files outside of modules and forbidden resource files reject a reload, which must notice when they come and go. */
    @Test
    void exactlyTheFilesThatAReloadReadsOrRejectsAreObserved() throws IOException {
        Path outside = root.resolve("notes/Outside.java");
        Files.createDirectories(outside.getParent());
        Files.writeString(outside, "class Outside {}");
        assertTrue(signalsAt(1));
        Files.delete(outside);
        assertFalse(signalsAt(2));
        assertTrue(signalsAt(102));
        Path forbidden = resource("notes/Outside.class");
        assertFalse(signalsAt(102));
        assertTrue(signalsAt(202));
        Files.delete(forbidden);
        assertFalse(signalsAt(202));
        assertTrue(signalsAt(302));

        for (String ignored : List.of("state/src/test/java/state/StoreTest.java", ".idea/Hidden.java", "state/src/main/java/.Hidden.java",
                "state/src/main/resources/.notes.txt", "work/" + SourceFile.GENERATED + "/Generated.java")) {
            Path file = root.resolve(ignored);
            Files.createDirectories(file.getParent());
            for (String text : List.of("class A {}", "class Edited {}", "")) {
                Files.writeString(file, text);
                assertFalse(signalsAt(303), ignored);
                assertFalse(signalsAt(500), ignored);
            }
            Files.writeString(store, "class Store { String after = \"" + ignored + "\"; }");
            assertTrue(signalsAt(501), ignored);
            Files.delete(file);
            assertFalse(signalsAt(502), ignored);
            assertFalse(signalsAt(700), ignored);
        }
    }

    private Path resource(String name) throws IOException { return ModuleFiles.writeResource(root, "state", name, "text"); }

    /** A program can write a temporary file first, which is no resource file of the application. */
    @Test
    void newResourceFileWaitsAndOneThatReplacesAnotherDoesNot() throws IOException {
        Path file = resource("notes.txt");
        assertFalse(signalsAt(1));
        assertFalse(signalsAt(100));
        assertTrue(signalsAt(101));
        Path temporary = resource("notes.txt~");
        Files.writeString(temporary, "longer text");
        assertFalse(signalsAt(102));

        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);

        assertTrue(signalsAt(103));
        assertFalse(signalsAt(104));
        assertFalse(signalsAt(300));
    }

    @Test
    void temporaryFileThatDisappearsGivesNoSignal() throws IOException {
        Path temporary = resource("notes.txt~");
        assertFalse(signalsAt(1));
        Files.delete(temporary);
        assertFalse(signalsAt(2));
        assertFalse(signalsAt(300));
    }

    @Test
    void editThatChangesTheSizeSignals() throws IOException {
        Files.writeString(store, "class Store { int longer; }");

        assertTrue(signalsAt(1));
    }

    @Test
    void newModificationTimeSignals() throws IOException {
        Files.setLastModifiedTime(store, FileTime.from(1, TimeUnit.DAYS));

        assertTrue(signalsAt(1));
    }

    /** The rewrite repeats because some file systems advance the change time only every few milliseconds. */
    @Test
    void rewriteThatRestoresSizeAndModificationTimeSignals() throws IOException {
        FileTime modified = Files.getLastModifiedTime(store);
        Object changed = Files.getAttribute(store, "unix:ctime");
        for (int i = 0; i < 1000 && Files.getAttribute(store, "unix:ctime").equals(changed); i++) {
            Files.writeString(store, "class Other {}");
            Files.setLastModifiedTime(store, modified);
        }
        assertNotEquals(changed, Files.getAttribute(store, "unix:ctime"));
        assertEquals(modified, Files.getLastModifiedTime(store));

        assertTrue(signalsAt(1));
    }

    @Test
    void deletedFileSignalsAfterStayingAway() throws IOException {
        Files.delete(store);

        assertSignalsOnlyAfterSettling();
    }

    @Test
    void truncatedFileSignalsAfterStayingEmpty() throws IOException {
        Files.writeString(store, "");

        assertSignalsOnlyAfterSettling();
    }

    @Test
    void newEmptyFileSignalsAfterStayingEmpty() throws IOException {
        write("state/Added.java", "");

        assertSignalsOnlyAfterSettling();
    }

    @Test
    void deletedFileThatReturnsSignalsAtOnce() throws IOException {
        Files.delete(store);
        assertFalse(signalsAt(1));
        Files.writeString(store, "");
        assertFalse(signalsAt(2));
        Files.writeString(store, "class Store { int next; }");

        assertTrue(signalsAt(3));
        assertFalse(signalsAt(200));
    }

    @Test
    void eachMissingFileHasItsOwnWait() throws IOException {
        Files.delete(store);
        assertFalse(signalsAt(0));
        Files.delete(page);
        assertFalse(signalsAt(60));

        assertFalse(signalsAt(100));
        assertFalse(signalsAt(159));
        assertTrue(signalsAt(160));
    }

    @Test
    void fileThatVanishesAndReturnsDoesNotExtendAnotherWait() throws IOException {
        Files.delete(store);
        assertFalse(signalsAt(0));
        Files.delete(page);
        assertFalse(signalsAt(60));
        Files.writeString(page, "class Page {}");
        assertFalse(signalsAt(90));

        assertTrue(signalsAt(100));
    }

    @Test
    void fileThatReturnsAndVanishesAgainStartsANewWait() throws IOException {
        Files.delete(store);
        assertFalse(signalsAt(0));
        Files.delete(page);
        assertFalse(signalsAt(50));
        Files.writeString(store, "class Store {}");
        assertFalse(signalsAt(60));
        Files.delete(store);
        assertFalse(signalsAt(90));

        assertFalse(signalsAt(150));
        assertFalse(signalsAt(189));
        assertTrue(signalsAt(190));
    }

    @Test
    void missingFileHoldsOtherEdits() throws IOException {
        Files.delete(store);
        Files.writeString(page, "class Page { int edited; }");

        assertSignalsOnlyAfterSettling();
    }

    @Test
    void editDuringASignalIsSeenByTheNextPoll() throws IOException {
        Files.writeString(store, "class Store { int first; }");
        duringSignal = () -> Files.writeString(store, "class Store { int second; }");
        assertTrue(signalsAt(1));
        duringSignal = () -> {};

        assertTrue(signalsAt(2));
        assertFalse(signalsAt(3));
    }

    @Test
    void fileRecreatedEmptyDuringItsSignalStartsANewWait() throws IOException {
        Files.delete(store);
        assertFalse(signalsAt(0));
        duringSignal = () -> Files.writeString(store, "");
        assertTrue(signalsAt(100));
        duringSignal = () -> {};

        assertFalse(signalsAt(101));
        assertFalse(signalsAt(200));
        assertTrue(signalsAt(201));
    }

    @Test
    void directoriesAndDanglingLinksNamedLikeSourcesAreIgnored() throws IOException {
        Files.createDirectory(ModuleFiles.source(root, "state/Folder.java"));
        Files.createSymbolicLink(ModuleFiles.source(root, "state/Dangling.java"), root.resolve("missing"));

        assertFalse(signalsAt(1));
        assertFalse(signalsAt(200));
        assertEquals(List.of(), log);
    }

    @Test
    void missingRootIsReportedOnceAndItsEditsAreSeenWhenItReturns() throws IOException {
        for (int outage = 1; outage <= 2; outage++) {
            log.clear();
            Path away = Files.move(root, directory.resolve("away"));
            assertFalse(signalsAt(1));
            assertFalse(signalsAt(2));
            assertEquals(1, log.size(), log::toString);
            assertTrue(log.getFirst().contains("NoSuchFileException"), log::toString);

            Files.writeString(ModuleFiles.source(away, "state/Store.java"), "class Store { int outage" + outage + "; }");
            Files.move(away, root);

            assertTrue(signalsAt(3));
            assertFalse(signalsAt(4));
        }
    }

    @Test
    void outageWithoutChangesSignalsOnce() throws IOException {
        Path away = Files.move(root, directory.resolve("away"));
        assertFalse(signalsAt(1));
        Files.move(away, root);

        assertTrue(signalsAt(2));
        assertFalse(signalsAt(3));
    }

    @Test
    void outageKeepsTheWaitOfAMissingFile() throws IOException {
        Files.delete(store);
        assertFalse(signalsAt(0));
        Path away = Files.move(root, directory.resolve("away"));
        assertFalse(signalsAt(50));
        Files.move(away, root);

        assertFalse(signalsAt(99));
        assertTrue(signalsAt(100));
    }

    static Stream<Throwable> survivableFailures() {
        return Stream.of(new IOException("unreadable"), new IllegalStateException("unexpected"),
                new StackOverflowError(), new AssertionError("broken"));
    }

    @ParameterizedTest
    @MethodSource("survivableFailures")
    void failedListenerIsCalledAgainWithoutRepeatingTheReport(Throwable failure) throws IOException {
        Files.delete(store);
        assertFalse(signalsAt(0));
        duringSignal = () -> SourceWatcherTest.<IOException>throwUnchecked(failure);
        assertTrue(signalsAt(100));
        assertTrue(signalsAt(101));
        assertEquals(List.of("ERROR watching sources: " + failure + " — retrying"), log);
        duringSignal = () -> { throw new IOException("another"); };
        assertTrue(signalsAt(102));
        duringSignal = () -> SourceWatcherTest.<IOException>throwUnchecked(failure);
        assertTrue(signalsAt(103));
        assertEquals(2, log.size(), log::toString);
        duringSignal = () -> {};

        assertTrue(signalsAt(104));
        assertFalse(signalsAt(105));
    }

    @Test
    void watchingSurvivesAnInterruptionAndEndsWithAFatalError() {
        duringSignal = () -> {
            if (signals == 2) throw new OutOfMemoryError("fatal");
            Thread.currentThread().interrupt();
            Files.writeString(store, "class Store { int edited; }");
        };
        signals = 0;
        watcher = new SourceWatcher(root, List.of(settings, libraries), 1, this::signal, log::add);

        assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> assertThrows(OutOfMemoryError.class, watcher::watch));

        assertEquals(2, signals);
        assertEquals(List.of("watching was interrupted — continuing"), log);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void throwUnchecked(Throwable failure) throws T { throw (T) failure; }

    private void assertSignalsOnlyAfterSettling() throws IOException {
        assertFalse(signalsAt(1000));
        assertFalse(signalsAt(1099));
        assertTrue(signalsAt(1100));
        assertFalse(signalsAt(1101));
    }

    private boolean signalsAt(long millis) throws IOException {
        signals = 0;
        watcher.attempt(TimeUnit.MILLISECONDS.toNanos(millis));
        assertTrue(signals <= 1);
        return signals == 1;
    }

    private void signal() throws IOException {
        signals++;
        duringSignal.apply();
    }

    private Path write(String file, String text) throws IOException {
        return ModuleFiles.write(root, file, text);
    }

    private interface Edit { void apply() throws IOException; }
}
