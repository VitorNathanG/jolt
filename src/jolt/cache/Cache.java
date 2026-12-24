package jolt.cache;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Values by key, with a limit of entries and a maximum age. A new key above the limit removes the entry that was not used for
 * the longest time. A value that has reached the maximum age is no longer returned, but stays in memory until its key is used
 * or the limit removes it. Several threads can use a cache at the same time. Keys need {@code equals} and {@code hashCode}
 * that do not change and do not use the cache. No key or value is null.
 */
public final class Cache<K, V> {
    /** Computes the value of a key. */
    @FunctionalInterface
    public interface Load<K, V, X extends Exception> {
        V load(K key) throws X;
    }

    private record Entry<V>(V value, long start) {}

    /** The load whose result is stored and for which other calls wait. It has a value or a failure when it has ended. */
    private static final class RunningLoad<V> {
        private final long start;
        private final CompletableFuture<Void> end = new CompletableFuture<>();
        private V value;
        private Throwable failure;

        private RunningLoad(long start) { this.start = start; }
    }

    /** Bound in a thread that loads a value for any cache. */
    private static final ScopedValue<Boolean> LOADING = ScopedValue.newInstance();

    private final int maximumEntries;
    private final long maximumAge;
    private final LongSupplier clock;
    private final Object lock = new Object();
    /** The entry that was not used for the longest time is the first. */
    private final LinkedHashMap<K, Entry<V>> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<K, RunningLoad<V>> loads = new HashMap<>();

    /** The age of a value begins when its load begins, or when it is put. */
    public Cache(int maximumEntries, Duration maximumAge) { this(maximumEntries, maximumAge, System::nanoTime); }

    Cache(int maximumEntries, Duration maximumAge, LongSupplier clock) {
        if (maximumEntries < 1)
            throw new IllegalArgumentException("the maximum number of entries must be at least 1: " + maximumEntries);
        if (!maximumAge.isPositive())
            throw new IllegalArgumentException("the maximum age must be positive: " + maximumAge);
        this.maximumEntries = maximumEntries;
        this.maximumAge = TimeUnit.NANOSECONDS.convert(maximumAge);
        this.clock = clock;
    }

    /**
     * Returns the value of the key, or loads and stores it. Calls for a key that is being loaded wait for that load, even if
     * they are interrupted, and return its value or throw its exception. A call that finds a load that has already reached the
     * maximum age starts a new one, and the value of the old one is not stored. {@link #put} and {@link #remove} for the key, and {@link #clear}, also prevent
     * that a running load stores its value. If calls for a key have different loads, a waiting one can throw a checked
     * exception that its own load does not declare.
     *
     * <p>A load can call this method, also for another cache. If that key is being loaded, the call does not wait but loads the
     * value itself, without storing it. A load must not wait for another thread that calls this method.
     */
    public <X extends Exception> V get(K key, Load<? super K, ? extends V, X> load) throws X {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(load, "load");
        RunningLoad<V> running;
        boolean own;
        synchronized (lock) {
            long now = clock.getAsLong();
            V present = present(key, now);
            if (present != null) return present;
            running = loads.get(key);
            own = running == null || isTooOld(running.start, now);
            if (own) {
                running = new RunningLoad<>(now);
                loads.put(key, running);
            }
        }
        if (own) run(key, running, load);
        else if (LOADING.isBound()) return loaded(key, load);
        else running.end.join();
        if (running.failure != null) Cache.<X>rethrow(running.failure);
        return running.value;
    }

    /** The stored value of the key. It neither loads a value nor waits for a load. */
    public Optional<V> find(K key) {
        Objects.requireNonNull(key, "key");
        synchronized (lock) {
            return Optional.ofNullable(present(key, clock.getAsLong()));
        }
    }

    public void put(K key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        synchronized (lock) {
            loads.remove(key);
            store(key, new Entry<>(value, clock.getAsLong()));
        }
    }

    public void remove(K key) {
        Objects.requireNonNull(key, "key");
        synchronized (lock) {
            loads.remove(key);
            entries.remove(key);
        }
    }

    public void clear() {
        synchronized (lock) {
            loads.clear();
            entries.clear();
        }
    }

    /** Waiting calls continue also if the load fails or its value cannot be stored. */
    private void run(K key, RunningLoad<V> running, Load<? super K, ? extends V, ?> load) {
        try {
            running.value = ScopedValue.where(LOADING, true).call(() -> loaded(key, load));
        } catch (Throwable failure) {
            running.failure = failure;
        } finally {
            try {
                end(key, running);
            } finally {
                running.end.complete(null);
            }
        }
    }

    /** Stores the value, unless the key was changed or got another load since this one began. */
    private void end(K key, RunningLoad<V> running) {
        synchronized (lock) {
            if (loads.remove(key, running) && running.failure == null && !isTooOld(running.start, clock.getAsLong()))
                store(key, new Entry<>(running.value, running.start));
        }
    }

    private static <K, V, X extends Exception> V loaded(K key, Load<? super K, ? extends V, X> load) throws X {
        return Objects.requireNonNull(load.load(key), "a load must return a value");
    }

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void rethrow(Throwable failure) throws X { throw (X) failure; }

    private V present(K key, long now) {
        Entry<V> entry = entries.get(key);
        if (entry == null) return null;
        if (!isTooOld(entry.start(), now)) return entry.value();
        entries.remove(key);
        return null;
    }

    private void store(K key, Entry<V> entry) {
        entries.put(key, entry);
        if (entries.size() > maximumEntries) entries.pollFirstEntry();
    }

    private boolean isTooOld(long start, long now) { return now - start >= maximumAge; }
}
