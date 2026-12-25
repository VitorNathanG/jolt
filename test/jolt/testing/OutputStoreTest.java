package jolt.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OutputStoreTest {
    @TempDir
    private Path directory;

    private static OutputStore.Output store(OutputStore store, String name, String key) throws Exception {
        return store.available(name, key, output -> Files.writeString(output.resolve("file"), key));
    }

    /** Some file systems find the earlier output also under the other name. */
    @Test
    void usedOutputWhoseNameChangedOnlyInCaseIsKept() throws Exception {
        try (OutputStore store = OutputStore.open(directory, _ -> {})) {
            store(store, "libraries/Base", "a1");
            store(store, "libraries/unused", "b2");
            store(store, "old/classes", "c3");
        }
        try (OutputStore store = OutputStore.open(directory, _ -> {})) {
            OutputStore.Output used = store(store, "libraries/base", "a1");
            assertTrue(Files.exists(directory.resolve("outputs/libraries/unused-b2")));
            assertTrue(Files.exists(directory.resolve("outputs/old/classes-c3")));
            store.deleteUnused(Set.of());
            assertEquals("a1", Files.readString(used.resolve("file")));
            assertFalse(Files.exists(directory.resolve("outputs/libraries/unused-b2")));
            assertFalse(Files.exists(directory.resolve("outputs/old")));
        }
    }
}
