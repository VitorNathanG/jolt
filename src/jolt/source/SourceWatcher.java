package jolt.source;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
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
    private final Consumer<Set<Path>> listener;
    private final Map<Path, Long> unsettledSince = new HashMap<>();
    private Map<Path, FileStamp> accepted;

    public SourceWatcher(Path sourceRoot, long intervalMillis, Consumer<Set<Path>> listener) {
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

    /** Signals at most once. Edits made while the listener runs differ from the accepted snapshot at the next poll. */
    void poll(long nowNanos) throws IOException {
        Map<Path, FileStamp> current = snapshot();
        if (accepted == null) {
            accepted = current;
            return;
        }
        if (!settled(current, nowNanos) || current.equals(accepted)) return;
        listener.accept(changesBetween(accepted, current));
        accepted = current;
        unsettledSince.clear();
    }

    private boolean settled(Map<Path, FileStamp> current, long nowNanos) {
        Set<Path> unsettled = new HashSet<>(accepted.keySet());
        unsettled.removeAll(current.keySet());
        current.forEach((path, stamp) -> {
            if (stamp.size() == 0 && !stamp.equals(accepted.get(path))) unsettled.add(path);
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

    private static Set<Path> changesBetween(Map<Path, FileStamp> previous, Map<Path, FileStamp> current) {
        Set<Path> changes = new TreeSet<>(Comparator.comparing(Path::toString));
        current.forEach((path, stamp) -> {
            if (!stamp.equals(previous.get(path))) changes.add(path);
        });
        previous.keySet().stream().filter(path -> !current.containsKey(path)).forEach(changes::add);
        return Collections.unmodifiableSet(changes);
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
