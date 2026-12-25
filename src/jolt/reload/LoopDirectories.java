package jolt.reload;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import jolt.compile.Directories;

/**
 * The directories with the outputs of one development loop, which other loops in the same working directory do not touch. They
 * remain after its end and are deleted at the start of a later loop, so that those of a killed one do not stay either.
 */
public final class LoopDirectories {
    private static final String PREFIX = "run-";
    private static final String LOCK = "lock";

    private final Path output;
    private final Path staging;
    /** Has the lock that tells other loops that this one runs. The channel must stay reachable, or the lock ends. */
    private final FileChannel lock;

    private LoopDirectories(Path output, Path staging, FileChannel lock) {
        this.output = output;
        this.staging = staging;
        this.lock = lock;
    }

    /** Creates the directories, after deleting those of loops that have ended. */
    public static LoopDirectories open(Path work, Consumer<String> log) throws IOException {
        Path outputs = Files.createDirectories(work.resolve("out"));
        Path stagings = Files.createDirectories(work.resolve("tmp"));
        // Another loop must not see a directory before it has its lock.
        try (FileChannel starts = FileChannel.open(work.resolve("loops.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            starts.lock();
            deleteUnused(outputs, stagings, log);
            Path staging = Files.createTempDirectory(stagings, PREFIX);
            FileChannel lock = FileChannel.open(staging.resolve(LOCK), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            lock.lock();
            return new LoopDirectories(Files.createDirectory(outputs.resolve(staging.getFileName())), staging, lock);
        }
    }

    /**
     * Anything without the lock file of a loop belongs to someone else. This file is deleted last, so that a
     * deletion that was interrupted is repeated.
     */
    private static void deleteUnused(Path outputs, Path stagings, Consumer<String> log) throws IOException {
        List<Path> runs = entriesOf(stagings).stream()
                .filter(entry -> entry.getFileName().toString().startsWith(PREFIX))
                .filter(entry -> Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS))
                .filter(entry -> Files.isRegularFile(entry.resolve(LOCK), LinkOption.NOFOLLOW_LINKS)).toList();
        for (Path run : runs) {
            try {
                if (isLocked(run.resolve(LOCK))) continue;
                Directories.delete(outputs.resolve(run.getFileName()));
                for (Path entry : entriesOf(run)) if (!entry.endsWith(LOCK)) Directories.delete(entry);
                Directories.delete(run);
            } catch (IOException e) {
                log.accept("cannot delete the outputs of an ended loop: " + e);
            }
        }
    }

    private static List<Path> entriesOf(Path directory) throws IOException {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.toList();
        }
    }

    private static boolean isLocked(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE); FileLock free = channel.tryLock()) {
            return free == null;
        }
    }

    public Path output() { return output; }

    public Path staging() { return staging; }
}
