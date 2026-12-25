package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The module cache has two maps and the module shop receives them. The type of one map names classes of base and price, and the
 * other only those of the JDK. Both modules also depend on help. Each other module can cause the recreation of price.
 */
class CacheReloadTest extends EngineTest {
    private static final Map<String, String> SOURCES = Map.of(
            "base/Base.java", "package base; public class Base { public static final int LEAST = 1; }",
            "api/Port.java", "package api; public interface Port {}",
            "impl/Impl.java", """
                    package impl;
                    @jolt.api.Service public class Impl implements api.Port { private final int version = 1; }
                    """,
            "pool/Texts.java", """
                    package pool;
                    public class Texts { @jolt.api.Provides public static StringBuilder text() { return new StringBuilder("a"); } }
                    """,
            "price/Price.java", """
                    package price;
                    public record Price(int amount) { public int doubled() { return amount * 2; } }
                    """,
            "price/Maker.java", """
                    package price;
                    import jolt.api.*;
                    @Service public class Maker implements java.util.function.Supplier<Price> {
                        @Config("price") public record Settings(@Default("1") int size) {}
                        public Maker(Settings settings, StringBuilder text, @Direct api.Port port) {}
                        public Price get() { return new Price(base.Base.LEAST); }
                    }
                    """,
            "help/Help.java", "package help; public class Help { public static final int VERSION = 1; }",
            "cache/Caches.java", """
                    package cache;
                    import java.util.concurrent.*;
                    import jolt.api.Provides;
                    import price.Price;
                    public class Caches {
                        @Provides public static ConcurrentMap<base.Base, Price> prices() { return new ConcurrentHashMap<>(); }
                        @Provides public static ConcurrentHashMap<String, String> names() { return new ConcurrentHashMap<>(); }
                    }
                    """,
            "cache/Other.java", "package cache; class Other { static final int VERSION = help.Help.VERSION; }",
            "shop/Shop.java", """
                    package shop;
                    import java.util.*;
                    import java.util.concurrent.*;
                    @jolt.api.Service public class Shop implements java.util.function.Supplier<List<?>> {
                        static final int VERSION = help.Help.VERSION;
                        private final List<?> maps;
                        public Shop(ConcurrentMap<base.Base, price.Price> prices, ConcurrentHashMap<String, String> names) {
                            maps = List.of(prices, names);
                        }
                        public List<?> get() { return maps; }
                    }
                    """);

    private ReloadEngine<Map<String, Supplier<?>>> application;

    /** Each map has one entry afterwards. */
    private void start() throws Throwable {
        for (Map.Entry<String, String> source : SOURCES.entrySet()) write(source.getKey(), source.getValue());
        Files.writeString(settingsFile(), "price.size=1\n");
        initialize();
        map(0).put("entry", suppliedBy("price.Maker"));
        map(1).put("entry", "name");
    }

    private void initialize() throws Throwable {
        application = newEngine(EngineTest::byClassName);
        application.initialize();
    }

    private void reload(String outcome) throws Exception { reloadElsewhere(application, outcome); }

    private void edit(String file, String old, String replacement) throws Exception {
        String text = Files.readString(source(file));
        assertTrue(text.contains(old), old);
        write(file, text.replace(old, replacement));
    }

    private Object suppliedBy(String type) throws Throwable { return application.use(view -> view.get(type).get()); }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(int index) throws Throwable {
        return (Map<String, Object>) ((List<?>) suppliedBy("shop.Shop")).get(index);
    }

    private void assertResources(String reused, String opened) {
        assertEquals("provided resources: reused=[" + reused + "], opened=[" + opened + "], removed=[]",
                log.stream().filter(line -> line.startsWith("provided resources: ")).reduce((_, last) -> last).orElse(""));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "price/Price.java            | Price(int   | Price(Integer",
        "base/Base.java              | LEAST = 1   | LEAST = 2",
        "../application.properties   | size=1      | size=2",
        "pool/Texts.java             | \"a\"       | \"b\"",
        "impl/Impl.java              | version = 1 | version = 2"})
    void recreationOfTheModuleOfTheEntriesReplacesTheMap(String file, String old, String replacement) throws Throwable {
        start();
        WeakReference<ClassLoader> replaced =
                new WeakReference<>(suppliedBy("price.Maker").getClass().getClassLoader());

        edit(file, old, replacement);
        reload("tier-2");

        assertNull(map(0).get("entry"), log::toString);
        assertEquals("name", map(1).get("entry"));
        boolean resource = file.startsWith("pool");
        assertResources("cache.Caches#names" + (resource ? "" : ", pool.Texts#text"),
                "cache.Caches#prices" + (resource ? ", pool.Texts#text" : ""));
        assertEquals(resource ? List.of("recreated for replaced provided resources: [cache, price, shop]") : List.of(),
                log.stream().filter(line -> line.startsWith("recreated for replaced provided resources")).toList());
        awaitRelease(replaced);
    }

    @Test
    void entriesSurviveWhileTheModuleOfTheirClassDoes() throws Throwable {
        start();
        Object price = map(0).get("entry");

        edit("help/Help.java", "VERSION = 1", "VERSION = 2");
        reload("tier-2");
        assertTrue(log.stream().anyMatch(line -> line.contains("dropped=[help, cache, shop]")), log::toString);
        assertSame(price, map(0).get("entry"));

        edit("price/Price.java", "* 2", "* 3");
        reload("tier-1");
        assertSame(price, map(0).get("entry"));

        edit("price/Price.java", "int amount", "missing amount");
        edit("help/Help.java", "VERSION = 2", "VERSION = 3");
        reload("tier-2");
        assertSame(price, map(0).get("entry"));
        assertResources("cache.Caches#names, cache.Caches#prices, pool.Texts#text", "");
    }

    /** The loads are lambdas of the consumer, whose module is recreated first. */
    @Test
    void cacheOfJoltKeepsItsEntriesButNotItsLoads() throws Throwable {
        write("price/Price.java", "package price; public record Price(int amount) {}");
        write("cache/Caches.java", """
                package cache;
                import java.time.Duration;
                import jolt.cache.Cache;
                public class Caches {
                    @jolt.api.Provides public static Cache<String, price.Price> prices() { return new Cache<>(9, Duration.ofDays(1)); }
                }
                """);
        write("shop/Shop.java", """
                package shop;
                import jolt.cache.Cache;
                import price.Price;
                @jolt.api.Service public class Shop implements java.util.function.Supplier<Object> {
                    private final Cache<String, Price> prices;
                    public Shop(Cache<String, Price> prices) {
                        this.prices = prices;
                        try {
                            prices.get("failed", _ -> { throw new java.io.IOException(); });
                        } catch (java.io.IOException e) {
                            // Nothing is stored.
                        }
                    }
                    public Object get() { return prices.get("a", _ -> new Price(1)); }
                }
                """);
        initialize();
        Object price = suppliedBy("shop.Shop");
        WeakReference<ClassLoader> replaced =
                new WeakReference<>(application.use(view -> view.get("shop.Shop").getClass().getClassLoader()));

        edit("shop/Shop.java", "public Object get()", "public void added() {} public Object get()");
        reload("tier-2");
        assertSame(price, suppliedBy("shop.Shop"));
        awaitRelease(replaced);

        edit("price/Price.java", "int amount", "Integer amount");
        reload("tier-2");
        assertNotSame(price.getClass(), suppliedBy("shop.Shop").getClass());
    }

    /** The packages stay the same, so the module of the resource has the same sources. */
    @Test
    void renamedModuleOfTheEntriesReplacesTheMap() throws Throwable {
        start();

        Files.move(source("price"), source("renamed"));
        reload("tier-2");

        assertNull(map(0).get("entry"), log::toString);
        assertEquals("name", map(1).get("entry"));
    }

    @Test
    void typeArgumentsSelectTheResource() throws Throwable {
        write("maps/Maps.java", """
                package maps;
                import java.util.Map;
                import java.util.concurrent.*;
                import jolt.api.*;
                public class Maps {
                    @Provides public static ConcurrentHashMap<String, Integer> numbers() { return new ConcurrentHashMap<>(Map.of("a", 1)); }
                    @Provides public static ConcurrentHashMap<String, String> texts() { return new ConcurrentHashMap<>(Map.of("a", "class")); }
                    @Provides public static ConcurrentMap<String, String> shared() { return new ConcurrentHashMap<>(Map.of("a", "interface")); }
                    @Provides public static ConcurrentMap<String, Integer> other() { return new ConcurrentHashMap<>(); }
                    @Service public static class Box<T> { public String toString() { return "box"; } }
                }
                """);
        write("user/User.java", """
                package user;
                import java.util.List;
                import java.util.concurrent.*;
                import jolt.api.*;
                @Service public class User implements java.util.function.Supplier<List<?>> {
                    private final List<?> found;
                    public User(ConcurrentHashMap<String, String> texts, ConcurrentHashMap<String, Integer> numbers,
                            ConcurrentMap<String, String> shared, @Direct ConcurrentMap<String, String> direct,
                            List<ConcurrentMap<String, String>> all, maps.Maps.Box<String> box) {
                        found = List.of(texts.get("a"), numbers.get("a"), shared.get("a"), direct.get("a"), all.size(), box.toString());
                    }
                    public List<?> get() { return found; }
                }
                """);
        initialize();

        assertEquals(List.of("class", 1, "interface", "interface", 1, "box"), suppliedBy("user.User"));
    }

    /** Both types are written price.Price.Item in sources. */
    @Test
    void nestedClassIsNotThatOfAPackageWithTheSameName() throws Throwable {
        String caches = """
                import java.util.concurrent.atomic.AtomicReference;
                import jolt.api.*;
                public class Caches {
                    @Provides public static AtomicReference<%1$s> item() { return new AtomicReference<>(new %1$s()); }
                    @Service public static class User implements java.util.function.Supplier<Object> {
                        private final Object item;
                        public User(AtomicReference<%1$s> item) { this.item = item.get(); }
                        public Object get() { return item.getClass().getName(); }
                    }
                }
                """;
        write("price/Price.java", "package price; public class Price { public static class Item {} }");
        write("price/Caches.java", "package price;\n" + caches.formatted("Price.Item"));
        write("other/Item.java", "package price.Price; public class Item {}");
        write("other/Caches.java", "package price.Price;\n" + caches.formatted("Item"));
        initialize();

        assertEquals("price.Price$Item", suppliedBy("price.Caches$User"));
        assertEquals("price.Price.Item", suppliedBy("price.Price.Caches$User"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "java.time.Duration | java.time.Duration",
        "java.util.concurrent.atomic.AtomicReference<String> | java.util.concurrent.atomic.AtomicReference"})
    void resourceIsNotSuggestedForATypeVariable(String bound, String name) throws Throwable {
        write("good/Good.java", "package good; public class Good {}");
        initialize();

        write("bad/User.java", """
                package bad;
                @jolt.api.Service public class User<T extends %s> {
                    @jolt.api.Provides public static java.util.concurrent.atomic.AtomicReference<String> text() { return null; }
                    public User(T value) {}
                }
                """.formatted(bound));
        reload("wiring-rejected");

        assertWiringRejected(log, "User.java:4", "no bean of type " + name + " required by bad.User\n");
    }
}
