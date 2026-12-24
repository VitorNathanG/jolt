package jolt.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CacheTest {
    private static final Duration AGE = Duration.ofNanos(10);

    /** The time passes the largest long during the tests. */
    private final AtomicLong time = new AtomicLong(Long.MAX_VALUE - 5);
    private final Cache<String, String> cache = newCache(2, AGE);

    private Cache<String, String> newCache(int entries, Duration age) { return new Cache<>(entries, age, time::get); }

    private static String unexpected(String key) { return fail("loaded " + key); }

    /** A call in a thread of its own. */
    private static final class Call extends FutureTask<String> {
        private final Thread thread = Thread.ofPlatform().daemon().unstarted(this);

        private Call(Callable<String> action) {
            super(action);
            thread.start();
        }

        private void awaitWaiting() throws InterruptedException {
            while (thread.getState() != Thread.State.WAITING) {
                assertTrue(thread.isAlive(), "the call has ended");
                Thread.sleep(1);
            }
        }
    }

    /** A load that ends when the test allows it. */
    private static final class BlockedLoad {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch open = new CountDownLatch(1);
        private final Call call;

        private BlockedLoad(Cache<String, String> cache, Callable<String> result) throws InterruptedException {
            call = new Call(() -> cache.get("a", _ -> {
                started.countDown();
                open.await();
                return result.call();
            }));
            started.await();
        }

        private String end() throws Exception {
            open.countDown();
            return call.get();
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "0 | PT1S  | the maximum number of entries must be at least 1: 0",
        "1 | PT0S  | the maximum age must be positive: PT0S",
        "1 | PT-1S | the maximum age must be positive: PT-1S"})
    void invalidLimitsAreRejected(int entries, Duration age, String message) {
        assertEquals(message, assertThrows(IllegalArgumentException.class, () -> new Cache<>(entries, age)).getMessage());
    }

    @Test
    void valueIsPresentUntilTheMaximumAge() {
        cache.put("put", "1");
        cache.get("loaded", _ -> {
            time.addAndGet(4);
            return "2";
        });

        time.addAndGet(5);
        assertEquals(Optional.of("1"), cache.find("put"));
        assertEquals("2", cache.get("loaded", CacheTest::unexpected));
        time.addAndGet(1);
        assertEquals(Optional.empty(), cache.find("put"));
        assertEquals(Optional.empty(), cache.find("loaded"));
    }

    @Test
    void longestAgeIsValid() {
        Cache<String, String> forever = newCache(1, ChronoUnit.FOREVER.getDuration());
        forever.put("a", "1");

        time.addAndGet(Long.MAX_VALUE - 1);

        assertEquals(Optional.of("1"), forever.find("a"));
    }

    static Stream<Consumer<Cache<String, String>>> uses() {
        return Stream.of(
                cache -> cache.get("a", CacheTest::unexpected),
                cache -> cache.find("a"),
                cache -> cache.put("a", "a"));
    }

    @ParameterizedTest
    @MethodSource("uses")
    void entryThatWasNotUsedForTheLongestTimeIsRemoved(Consumer<Cache<String, String>> use) {
        cache.put("a", "a");
        cache.put("b", "b");

        use.accept(cache);
        cache.get("c", key -> key);

        assertEquals(Optional.of("a"), cache.find("a"));
        assertEquals(Optional.empty(), cache.find("b"));
        assertEquals(Optional.of("c"), cache.find("c"));
    }

    @Test
    void callsForTheSameKeyShareALoad() throws Exception {
        BlockedLoad load = new BlockedLoad(cache, () -> new String("value"));
        Call waiting = new Call(() -> cache.get("a", CacheTest::unexpected));
        Call interrupted = new Call(() -> cache.get("a", CacheTest::unexpected) + Thread.currentThread().isInterrupted());
        waiting.awaitWaiting();
        interrupted.awaitWaiting();
        interrupted.thread.interrupt();

        assertEquals("other", cache.get("b", _ -> "other"));
        cache.put("c", "put");
        assertEquals(Optional.empty(), cache.find("a"));

        String value = load.end();
        assertSame(value, waiting.get());
        assertEquals("valuetrue", interrupted.get());
        assertSame(value, cache.get("a", CacheTest::unexpected));
    }

    static Stream<Throwable> failures() {
        return Stream.of(new IOException("checked"), new CompletionException(new IOException("cause")),
                new CancellationException(), new InterruptedException(), new AssertionError("error"));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void callsShareAFailureThatIsNotStored(Throwable failure) throws Exception {
        BlockedLoad load = new BlockedLoad(cache, () -> {
            if (failure instanceof Error error) throw error;
            throw (Exception) failure;
        });
        Call waiting = new Call(() -> cache.get("a", CacheTest::unexpected));
        waiting.awaitWaiting();

        assertSame(failure, assertThrows(ExecutionException.class, load::end).getCause());
        assertSame(failure, assertThrows(ExecutionException.class, waiting::get).getCause());
        assertEquals("next", cache.get("a", _ -> "next"));
    }

    @Test
    void loadMustReturnAValue() {
        assertThrows(NullPointerException.class, () -> cache.get("a", _ -> null));
        assertEquals("next", cache.get("a", _ -> "next"));
    }

    @ParameterizedTest
    @CsvSource({"put, new", "remove, loaded again", "clear, loaded again"})
    void changeWinsOverStoredAndRunningValues(String change, String expected) throws Exception {
        Consumer<Cache<String, String>> action = changed -> {
            switch (change) {
                case "put" -> changed.put("a", "new");
                case "remove" -> changed.remove("a");
                default -> changed.clear();
            }
        };
        BlockedLoad load = new BlockedLoad(cache, () -> "old");
        Call waiting = new Call(() -> cache.get("a", CacheTest::unexpected));
        waiting.awaitWaiting();

        action.accept(cache);

        assertEquals(expected, cache.get("a", _ -> "loaded again"));
        assertEquals("old", load.end());
        assertEquals("old", waiting.get());
        assertEquals(Optional.of(expected), cache.find("a"));

        cache.put("a", "stored");
        action.accept(cache);
        assertEquals(expected, cache.get("a", _ -> "loaded again"));
    }

    @Test
    void loadThatIsTooOldIsReplaced() throws Exception {
        BlockedLoad old = new BlockedLoad(cache, () -> "old");
        time.addAndGet(AGE.toNanos());
        BlockedLoad successor = new BlockedLoad(cache, () -> "new");

        assertEquals("old", old.end());
        assertEquals(Optional.empty(), cache.find("a"));
        Call waiting = new Call(() -> cache.get("a", CacheTest::unexpected));
        waiting.awaitWaiting();

        assertEquals("new", successor.end());
        assertEquals("new", waiting.get());
        assertEquals(Optional.of("new"), cache.find("a"));
    }

    @Test
    void resultOfALoadThatTookTooLongIsNotStored() {
        String result = cache.get("a", _ -> {
            time.addAndGet(AGE.toNanos());
            cache.put("b", "b");
            cache.put("c", "c");
            cache.put("c", "c");
            return "slow";
        });

        assertEquals("slow", result);
        assertEquals(Optional.empty(), cache.find("a"));
        assertEquals(Optional.of("b"), cache.find("b"), "neither that value nor one for a stored key removes another");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void loadsThatAskForTheKeysOfEachOtherEnd(boolean sameCache) throws Exception {
        Cache<String, String> other = sameCache ? cache : newCache(2, AGE);
        CyclicBarrier bothRun = new CyclicBarrier(2);
        CyclicBarrier bothAsked = new CyclicBarrier(2);
        Call first = new Call(() -> cache.get("a", _ -> {
            bothRun.await();
            String nested = other.get("b", _ -> "nested b");
            bothAsked.await();
            return "a with " + nested;
        }));
        Call second = new Call(() -> other.get("b", _ -> {
            bothRun.await();
            String nested = cache.get("a", _ -> "nested a");
            bothAsked.await();
            return "b with " + nested;
        }));

        assertEquals("a with nested b", first.get());
        assertEquals("b with nested a", second.get());
        assertEquals(Optional.of("a with nested b"), cache.find("a"));
        assertEquals(Optional.of("b with nested a"), other.find("b"));
    }

    @Test
    void threadWaitsAgainAfterItsLoad() throws Exception {
        BlockedLoad load = new BlockedLoad(cache, () -> "value");
        Call waiting = new Call(() -> {
            cache.get("b", _ -> cache.get("c", _ -> "stored by a nested load"));
            return cache.get("a", CacheTest::unexpected);
        });
        waiting.awaitWaiting();
        assertEquals(Optional.of("stored by a nested load"), cache.find("c"));

        assertEquals("value", load.end());
        assertEquals("value", waiting.get());
    }
}
