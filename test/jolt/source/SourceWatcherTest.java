package jolt.source;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Polls real files at explicit times, in milliseconds. */
class SourceWatcherTest {
    @TempDir
    private Path root;
    private Path store;
    private Path page;
    private SourceWatcher watcher;
    private int signals;
    private Edit duringSignal = () -> {};

    @BeforeEach
    void acceptInitialSources() throws IOException {
        store = write("state/Store.java", "class Store {}");
        page = write("web/Page.java", "class Page {}");
        watcher = new SourceWatcher(root, 5, this::signal);
        assertTrue(signalsAt(0));
        assertFalse(signalsAt(0));
    }

    @Test
    void firstPollSignalsWithoutSources() throws IOException {
        Files.delete(store);
        Files.delete(page);
        watcher = new SourceWatcher(root, 5, this::signal);

        assertTrue(signalsAt(0));
        assertFalse(signalsAt(1));
    }

    @Test
    void emptyFileHoldsTheFirstSignal() throws IOException {
        Files.writeString(store, "");
        watcher = new SourceWatcher(root, 5, this::signal);

        assertSignalsOnlyAfterSettling();
    }

    @Test
    void addedFileSignalsOnce() throws IOException {
        write("state/Added.java", "class Added {}");

        assertTrue(signalsAt(1));
        assertFalse(signalsAt(2));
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
        Files.createDirectory(root.resolve("state/Folder.java"));
        Files.createSymbolicLink(root.resolve("state/Dangling.java"), root.resolve("missing"));

        assertFalse(signalsAt(1));
        assertFalse(signalsAt(200));
    }

    private void assertSignalsOnlyAfterSettling() throws IOException {
        assertFalse(signalsAt(1000));
        assertFalse(signalsAt(1099));
        assertTrue(signalsAt(1100));
        assertFalse(signalsAt(1101));
    }

    private boolean signalsAt(long millis) throws IOException {
        signals = 0;
        watcher.poll(TimeUnit.MILLISECONDS.toNanos(millis));
        assertTrue(signals <= 1);
        return signals == 1;
    }

    private void signal() {
        signals++;
        try {
            duringSignal.apply();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private Path write(String file, String text) throws IOException {
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, text);
    }

    private interface Edit { void apply() throws IOException; }
}
