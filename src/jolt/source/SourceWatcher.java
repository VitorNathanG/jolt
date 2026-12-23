package jolt.source;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Low-latency metadata watcher for Java source files. Some programs save by removing or emptying a file before writing
 * it again, so a missing or empty file holds every signal until it returns or has stayed so for a while.
 */
public final class SourceWatcher {
    private static final long SETTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final Path sourceRoot;
    private final long intervalMillis;
    private final Runnable listener;
    private final Map<Path, Long> unsettledSince = new HashMap<>();
    /** Null until the first signal returns, which is different from having accepted an empty tree. */
    private Map<Path, FileStamp> accepted;

    public SourceWatcher(Path sourceRoot, long intervalMillis, Runnable listener) {
        this.sourceRoot = sourceRoot;
        this.intervalMillis = intervalMillis;
        this.listener = listener;
    }

    public void watch() throws Exception {
        while (true) {
            poll(System.nanoTime());
            Thread.sleep(intervalMillis);
        }
    }

    /**
     * Signals at most once, when every file has settled and the snapshot differs from the accepted one or none was
     * accepted yet. Edits made while the listener runs are seen by the next poll.
     */
    void poll(long nowNanos) throws IOException {
        Map<Path, FileStamp> current = snapshot();
        if (!settled(current, nowNanos) || current.equals(accepted)) return;
        listener.run();
        accepted = current;
        unsettledSince.clear();
    }

    private boolean settled(Map<Path, FileStamp> current, long nowNanos) {
        Map<Path, FileStamp> previous = accepted == null ? Map.of() : accepted;
        Set<Path> unsettled = new HashSet<>(previous.keySet());
        unsettled.removeAll(current.keySet());
        current.forEach((path, stamp) -> {
            if (stamp.size() == 0 && !stamp.equals(previous.get(path))) unsettled.add(path);
        });
        unsettledSince.keySet().retainAll(unsettled);
        unsettled.forEach(path -> unsettledSince.putIfAbsent(path, nowNanos));
        return unsettledSince.values().stream().allMatch(since -> nowNanos - since >= SETTLE_NANOS);
    }

    private Map<Path, FileStamp> snapshot() throws IOException {
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            return files.filter(SourceFile::isSource)
                    .collect(Collectors.toMap(path -> path, FileStamp::of));
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** The change time, which programs cannot set, reveals a write that restores the size and modification time. */
    private record FileStamp(long size, FileTime modified, FileTime changed) {
        static FileStamp of(Path path) {
            try {
                Map<String, Object> attributes = Files.readAttributes(path, "unix:size,lastModifiedTime,ctime");
                return new FileStamp((Long) attributes.get("size"), (FileTime) attributes.get("lastModifiedTime"),
                        (FileTime) attributes.get("ctime"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
