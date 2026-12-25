package jolt.source;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Low-latency metadata watcher for Java source files, resource files and some other files, which can be absent. Some programs save by
 * removing or emptying a file before writing it again, so a missing or empty file holds every signal until it returns or
 * has stayed so for a while. Others write a temporary file beside the original, so a new resource file does the same until it
 * has existed for a while or is gone.
 */
public final class SourceWatcher {
    private static final long SETTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final Path sourceRoot;
    private final List<Path> otherFiles;
    private final long intervalMillis;
    private final Listener listener;
    private final Consumer<String> log;
    /** Failures logged since the listener last returned, so that retries do not repeat them. */
    private final Set<String> reportedFailures = new HashSet<>();
    private final Map<Path, Long> unsettledSince = new HashMap<>();
    /** Null until the first signal returns, which is different from having accepted an empty tree. */
    private Map<Path, FileStamp> accepted;

    public SourceWatcher(Path sourceRoot, List<Path> otherFiles, long intervalMillis, Listener listener,
                         Consumer<String> log) {
        this.sourceRoot = sourceRoot;
        this.otherFiles = List.copyOf(otherFiles);
        this.intervalMillis = intervalMillis;
        this.listener = listener;
        this.log = log;
    }

    /** Ends only with a fatal error of the JVM. */
    public void watch() {
        while (true) {
            attempt(System.nanoTime());
            try {
                Thread.sleep(intervalMillis);
            } catch (InterruptedException interruptedByApplication) {
                log.accept("watching was interrupted — continuing");
            }
        }
    }

    /** Polls once. After a failure the accepted snapshot and the waits are kept, so the next attempt tries again. */
    void attempt(long nowNanos) {
        try {
            poll(nowNanos);
        } catch (VirtualMachineError e) {
            if (!(e instanceof StackOverflowError)) throw e;
            report(e);
        } catch (Exception | Error e) {
            report(e);
        }
    }

    private void report(Throwable failure) {
        String text = failure.toString();
        if (reportedFailures.add(text)) log.accept("ERROR watching sources: " + text + " — retrying");
    }

    /**
     * Signals at most once, when every file has settled and the snapshot differs from the accepted one or none was
     * accepted yet. Edits made while the listener runs are seen by the next poll. A failure also causes a signal, because
     * a listener that read the sources meanwhile may have missed some.
     */
    private void poll(long nowNanos) throws IOException {
        Map<Path, FileStamp> current = snapshot();
        if (!settled(current, nowNanos) || current.equals(accepted) && reportedFailures.isEmpty()) return;
        listener.sourcesChanged();
        accepted = current;
        unsettledSince.clear();
        reportedFailures.clear();
    }

    private boolean settled(Map<Path, FileStamp> current, long nowNanos) {
        Map<Path, FileStamp> previous = accepted == null ? Map.of() : accepted;
        Set<Path> unsettled = new HashSet<>(previous.keySet());
        unsettled.removeAll(current.keySet());
        current.forEach((path, stamp) -> {
            if (stamp.size() == 0 && !stamp.equals(previous.get(path)) || accepted != null && !previous.containsKey(path) && isResource(path))
                unsettled.add(path);
        });
        unsettledSince.keySet().retainAll(unsettled);
        unsettled.forEach(path -> unsettledSince.putIfAbsent(path, nowNanos));
        return unsettledSince.values().stream().allMatch(since -> nowNanos - since >= SETTLE_NANOS);
    }

    private Map<Path, FileStamp> snapshot() throws IOException {
        Map<Path, FileStamp> stamps = new HashMap<>();
        for (Path file : SourceTree.of(sourceRoot).files().toList()) {
            // A temporary file beside a resource file can be gone since the search.
            if (isResource(file)) stampOf(file).ifPresent(stamp -> stamps.put(file, stamp));
            else stamps.put(file, FileStamp.of(file));
        }
        for (Path file : otherFiles) stampOf(file).ifPresent(stamp -> stamps.put(file, stamp));
        return stamps;
    }

    private boolean isResource(Path file) { return SourceRoot.isInResources(sourceRoot, file); }

    /** A file without readable attributes counts as absent. The listener decides what that means. */
    private static Optional<FileStamp> stampOf(Path file) {
        try {
            return Optional.of(FileStamp.of(file));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** Reacts to changed files. The watcher signals again if this fails. */
    public interface Listener { void sourcesChanged() throws IOException; }
}
