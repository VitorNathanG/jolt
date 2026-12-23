package jolt.source;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Low-latency metadata watcher for Java source files. */
public final class SourceWatcher {
    private final Path sourceRoot;
    private final long intervalMillis;

    public SourceWatcher(Path sourceRoot, long intervalMillis) {
        this.sourceRoot = sourceRoot;
        this.intervalMillis = intervalMillis;
    }

    public void watch(Consumer<Set<Path>> listener) throws Exception {
        Map<Path, FileStamp> previous = snapshot();
        while (true) {
            Thread.sleep(intervalMillis);
            Map<Path, FileStamp> current = snapshot();
            if (current.equals(previous)) continue;
            listener.accept(changesBetween(previous, current));
            previous = current;
        }
    }

    private Map<Path, FileStamp> snapshot() throws IOException {
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            return files.filter(path -> path.toString().endsWith(".java"))
                    .collect(Collectors.toMap(path -> path, this::stamp));
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private FileStamp stamp(Path path) {
        try {
            return new FileStamp(Files.getLastModifiedTime(path).to(TimeUnit.NANOSECONDS), Files.size(path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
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

    private record FileStamp(long modifiedNanos, long size) {}
}
