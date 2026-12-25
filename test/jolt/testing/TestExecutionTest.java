package jolt.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/** What tests can do, and what is reported about them. Each test runs an application with one module in its own process. */
@Execution(ExecutionMode.CONCURRENT)
class TestExecutionTest {
    @TempDir
    private Path directory;
    private TestedApplication application;

    @BeforeEach
    void createModule() throws Exception {
        application = new TestedApplication(directory)
                .module("shop/Cart.java", """
                        package shop;
                        @jolt.api.Service public class Cart implements AutoCloseable {
                            public int items;
                            public void close() {
                                if (items < 0) throw new IllegalStateException("negative cart");
                            }
                        }
                        """)
                .module("shop/Color.java", "package shop; enum Color { RED, GREEN }");
    }

    private void test(String members) throws IOException { application.test("shop/CartTest.java", "package shop;\nclass CartTest {\n" + members + "\n}"); }

    @Test
    void eachTestGetsANewObjectAndItsSetupsAndTeardownsInOrder() throws Exception {
        test("""
                int count;
                CartTest() { Trace.add("new"); }
                @Before void first() { Trace.add("first " + count++); }
                @Before void second() { Trace.add("second"); }
                @After void third() { Trace.add("third"); }
                @After void fourth() { Trace.add("fourth"); }
                @Test void b() { Trace.add("b"); }
                @Test void a() { Trace.add("a"); }
                """);
        assertEquals(List.of("shop 2 passed"), application.run().requirePassed().counts());
        assertEquals(List.of("new", "first 0", "second", "b", "fourth", "third", "new", "first 0", "second", "a", "fourth", "third"),
                application.trace());
    }

    @Test
    void teardownsRunAfterAFailedSetupAndLaterFailuresAreAttached() throws Exception {
        test("""
                @Before void fails() { throw new IllegalStateException("setup"); }
                @After void last() { Trace.add("last"); }
                @After void failsToo() { throw new IllegalStateException("teardown"); }
                @Test void neverRuns() { Trace.add("test"); }
                """);
        application.test("shop/OuterTest.java", """
                package shop;
                class OuterTest {
                    @Before void begin() { Trace.add("begin"); }
                    @After void end() { Trace.add("end"); }
                    @Nested class Inner {
                        @Before void fails() { throw new IllegalStateException("inner setup"); }
                        @After void endInner() { Trace.add("endInner"); }
                        @Test void neverRuns() { Trace.add("test"); }
                    }
                }
                """);
        TestedApplication.Run run = application.run().requireFailed("  CartTest.neverRuns\n    java.lang.IllegalStateException: setup\n",
                "  OuterTest.Inner.neverRuns\n    java.lang.IllegalStateException: inner setup\n",
                "    then java.lang.IllegalStateException: teardown", "at CartTest.java:3 (shop.CartTest.fails)");
        assertEquals(List.of("shop 0 passed, 2 failed"), run.counts());
        assertFalse(run.text().contains("jolt.test"), run::text);
        assertFalse(run.text().contains("CartTestRunner") || run.text().contains("JoltModule"), run::text);
        assertEquals(List.of("last", "begin", "endInner", "end"), application.trace());
    }

    @Test
    void literalCasesHaveTheirExactTypes() throws Exception {
        test("""
                enum Size { SMALL, LARGE }
                @Test
                @Case({" a\\"b\\\\u0041\\n\\u00e9", "'", "true", "-128", "-32768", "-2147483648", "-9223372036854775808", "0.1", "1e300", "RED", "LARGE"})
                void all(String text, char character, boolean bool, byte b, short s, int i, long l, float f, double d, Color color, Size size) {
                    assertEquals(" a\\"b\\\\u0041\\n\\u00e9", text);
                    assertTrue(character == '\\'' && bool && b == Byte.MIN_VALUE && s == Short.MIN_VALUE && i == Integer.MIN_VALUE
                            && l == Long.MIN_VALUE && f == 0.1f && d == 1e300 && color == Color.RED && size == Size.LARGE);
                }
                @Test @Case({"-1", "NaN"}) void boxed(Integer number, Double other) { assertTrue(number == -1 && other.isNaN()); }
                void boxed(int number, double other) { throw new AssertionError(); }
                @Test @Case({"\\ud800", "\\ud800"}) void half(char character, String text) { assertTrue(character == 0xd800 && text.charAt(0) == character); }
                @Test @Case({"0f"}) @Case("-0e5") @Case("0x0p3") void zero(float value) { assertTrue(value == 0); }
                @Test @Case({"-Infinity"}) void infinite(double value) { assertEquals(Double.NEGATIVE_INFINITY, value); }
                @Test @Case({"1"}) @Case({"2"}) @Case({"3"}) void several(int value) { assertTrue(value != 2); }
                """);
        TestedApplication.Run run = application.run().requireFailed("  CartTest.several(2)\n    expected true but was false\n");
        assertEquals(List.of("shop 9 passed, 1 failed"), run.counts(), run::text);
    }

    @Test
    void casesComeFromAMethodAndFromAJsonFile() throws Exception {
        application.testFile("shop/items.json", "[{\"name\": \"book\", \"price\": 5}, {\"name\": \"pen\", \"price\": 2}]")
                .testFile("shop/numbers.json", "[1, 2, 3]");
        test("""
                record Item(String name, int price) {}
                static List<Item> items() { Trace.add("items"); return List.of(new Item("book", 5), new Item("pen", -1)); }
                static List<Integer> numbers() { Trace.add("numbers"); return Arrays.asList(1, null); }
                @BeforeAll static void open() { Trace.add("open"); }
                @Test("The price is positive") @CasesFrom("items") void fromMethod(Item item) { Trace.add(item.name()); assertTrue(item.price() > 0); }
                @Test("From the file") @JsonCases("items.json") void fromFile(Item item) { Trace.add(item.name() + item.price()); }
                @Test @JsonCases("numbers.json") void primitives(int number) { Trace.add("number " + number); }
                @Test @CasesFrom("numbers") void boxed(Integer number) { Trace.add("boxed " + number); }
                static List<Class<? extends Number>> types() { return List.of(Integer.class); }
                @Test @CasesFrom("types") void wildcard(Class<?> type) { assertEquals(Integer.class, type); }
                """);
        TestedApplication.Run run = application.run().requireFailed("  CartTest.The price is positive [2] Item[name=pen, price=-1]\n    expected true");
        assertEquals(List.of("shop 9 passed, 1 failed"), run.counts(), run::text);
        assertEquals(List.of("open", "items", "numbers", "book", "pen", "book5", "pen2", "number 1", "number 2", "number 3", "boxed 1", "boxed null"),
                application.trace());
        assertEquals(List.of("shop 2 passed"), application.run("shop/CartTest.fromFile").requirePassed().counts());
    }

    @Test
    void unusableCasesFailTheirTest() throws Exception {
        application.testFile("shop/wrong.json", "[1,\n \"two\"]").testFile("shop/empty.json", "[]");
        test("""
                static List<String> none() { return List.of(); }
                static List<String> missing() { return null; }
                static List<String> broken() { throw new IllegalStateException("no cases today"); }
                @Test @CasesFrom("none") void withNone(String value) {}
                @Test @CasesFrom("missing") void withNull(String value) {}
                @Test @CasesFrom("broken") void withFailure(String value) {}
                @Test @JsonCases("wrong.json") void withMistake(int value) {}
                @Test @JsonCases("empty.json") void withEmptyFile(int value) {}
                @Test void stillRuns() {}
                """);
        TestedApplication.Run run = application.run().requireFailed("  CartTest.withNone\n    there are no cases\n",
                "  CartTest.withNull\n    there are no cases\n", "  CartTest.withFailure\n    java.lang.IllegalStateException: no cases today",
                "  CartTest.withMistake\n    wrong.json: ", "line 2", "  CartTest.withEmptyFile\n    there are no cases\n");
        assertEquals(List.of("shop 1 passed, 5 failed"), run.counts(), run::text);
    }

    /** The order for a superclass, a nested class and two extensions. */
    @Test
    void callsAreNestedFromTheOutermost() throws Exception {
        application.test("shop/Base.java", """
                package shop;
                @With(Logged.class) abstract class Base {
                    @BeforeAll static void open() { Trace.add("open"); }
                    @AfterAll static void close() { Trace.add("close"); }
                    @Before void begin() { Trace.add("begin"); }
                    @Before void replaced() { Trace.add("wrong"); }
                    @After void end() { Trace.add("end"); }
                    @Test void inherited() { Trace.add("inherited"); }
                }
                class Logged implements TestExtension, AutoCloseable {
                    Logged(Cart cart) { Trace.add("logged " + cart.items); }
                    public void around(TestInfo test, TestCall call) throws Throwable {
                        Trace.add("<" + test.type() + "." + test.method());
                        call.run();
                        Trace.add(">");
                    }
                    public void close() { Trace.add("closed first extension"); }
                }
                class Counted implements TestExtension, AutoCloseable {
                    public void around(TestInfo test, TestCall call) throws Throwable { Trace.add("("); call.run(); Trace.add(")"); }
                    public void close() { Trace.add("closed"); }
                }
                """).test("shop/CartTest.java", """
                package shop;
                class CartTest extends Base {
                    @BeforeAll static void prepare() { Trace.add("prepare"); }
                    @AfterAll static void clean() { Trace.add("clean"); }
                    @Override @Before void replaced() { Trace.add("replaced"); }
                    @Test void own() { Trace.add("own"); }
                    @Nested @With({Logged.class, Counted.class}) class Inner {
                        @BeforeAll static void openInner() { Trace.add("openInner"); }
                        @AfterAll static void closeInner() { Trace.add("closeInner"); }
                        @Before void beginInner() { Trace.add("beginInner"); }
                        @After void endInner() { Trace.add("endInner"); }
                        @Test void deep() { Trace.add("deep"); }
                    }
                }
                """);
        assertEquals(List.of("shop 3 passed"), application.run().requirePassed().counts());
        assertEquals(List.of("logged 0", "open", "prepare",
                "<CartTest.inherited", "begin", "replaced", "inherited", "end", ">",
                "<CartTest.own", "begin", "replaced", "own", "end", ">",
                "openInner", "<CartTest.Inner.deep", "(", "begin", "replaced", "beginInner", "deep", "endInner", "end", ")", ">",
                "closeInner", "clean", "close", "closed", "closed first extension"), application.trace());

        assertEquals(List.of("shop 1 passed"), application.run("shop/CartTest.Inner.deep").requirePassed().counts());
        assertTrue(application.trace().containsAll(List.of("open", "openInner", "deep", "closeInner", "close")));
    }

    @Test
    void failuresAroundTheTestsOfAClassAreNotLost() throws Exception {
        application.test("shop/BeforeTest.java", """
                package shop;
                class BeforeTest {
                    @BeforeAll static void fails() { throw new IllegalStateException("before all"); }
                    @AfterAll static void clean() { Trace.add("clean"); }
                    @Test void first() { Trace.add("wrong"); }
                    @Nested class Inner { @Test void second() { Trace.add("wrong"); } }
                }
                """).test("shop/AfterTest.java", """
                package shop;
                class AfterTest {
                    @AfterAll static void fails() { throw new IllegalStateException("after all"); }
                    @Test void passes() {}
                }
                """).test("shop/CloseTest.java", """
                package shop;
                class CloseTest {
                    private final Cart cart;
                    CloseTest(Cart cart) { this.cart = cart; }
                    @Test void passes() { cart.items = -1; }
                }
                """);
        TestedApplication.Run run = application.run().requireFailed(
                "  BeforeTest.first\n    java.lang.IllegalStateException: before all", "  BeforeTest.Inner.second\n",
                "  @AfterAll of AfterTest\n    java.lang.IllegalStateException: after all",
                "  the end of the objects for CloseTest\n    java.lang.IllegalStateException: negative cart");
        assertEquals(List.of("shop 2 passed, 4 failed"), run.counts(), run::text);
        assertEquals(List.of("clean"), application.trace());
    }

    @Test
    void objectsAreSharedByTheTestsOfOneClassOnly() throws Exception {
        String members = """
                    private final Cart cart;
                    CLASS(Cart cart) { this.cart = cart; }
                    @Test void first() { Trace.add("CLASS " + cart.items++); }
                    @Test void second() { Trace.add("CLASS " + cart.items++); }
                }
                """;
        application.test("shop/FirstTest.java", "package shop;\nclass FirstTest {\n" + members.replace("CLASS", "FirstTest"))
                .test("shop/SecondTest.java", "package shop;\nclass SecondTest {\n" + members.replace("CLASS", "SecondTest"));
        application.run().requirePassed();
        assertEquals(List.of("FirstTest 0", "FirstTest 1", "SecondTest 0", "SecondTest 1"), application.trace());
    }

    @Test
    void extensionCanBeARecordWithACompactConstructor() throws Exception {
        application.test("shop/CartTest.java", """
                package shop;
                record Logged(Cart cart) implements TestExtension {
                    static final String NAME = "logged";
                    Logged { if (cart == null) throw new IllegalStateException(); }
                    public void around(TestInfo test, TestCall call) throws Throwable {
                        Trace.add(NAME);
                        call.run();
                    }
                }
                @With(Logged.class) class CartTest { @Test void passes() { Trace.add("test"); } }
                """);
        application.run().requirePassed();
        assertEquals(List.of("logged", "test"), application.trace());
    }

    @Test
    void everyKindOfObjectCanBeInjected() throws Exception {
        application.module("shop/Port.java", "package shop; public interface Port { String name(); }")
                .module("shop/Ports.java", """
                        package shop;
                        import jolt.api.*;
                        class Ports {
                            @Service public static class A implements Port { public String name() { return "a"; } }
                            @Config("other") public record Others(@Default("1") int count) {}
                            @Config("shop") public record Limits(int items, @Default("none") String note) {}
                            @Provides public static StringBuilder text(Limits limits) { return new StringBuilder("kept" + limits.items()); }
                        }
                        """)
                .module("base/Task.java", "package base; public interface Task { int number(); }")
                .module("shop/Tasks.java", """
                        package shop;
                        class Tasks {
                            @jolt.api.Service public static class One implements base.Task { public int number() { return 1; } }
                            @jolt.api.Service public static class Two implements base.Task { public int number() { return 2; } }
                        }
                        """)
                .testFile("application-test.properties", "shop.items=7\n");
        test("""
                private final String text;
                CartTest(Cart cart, Port port, List<base.Task> tasks, Ports.Limits limits, Ports.Others others, StringBuilder kept) {
                    text = cart.items + port.name() + tasks.stream().map(base.Task::number).toList() + limits.items() + limits.note() + kept;
                }
                @Test void allAreThere() { assertEquals("0a[1, 2]7nonekept7", text); }
                """);
        application.run().requirePassed();
        application.testFile("application-test.properties", "shop.note=x\nother.count=many\n");
        TestedApplication.Run run = application.run().requireFailed("  CartTest.allAreThere\n    configuration error: shop.items (int) is missing;"
                + " looked at " + application.source.resolve("application-test.properties"), "is not a valid int");
        assertFalse(run.text().contains("SHOP_ITEMS"), run::text);
    }

    @Test
    void changedSystemPropertiesDoNotChangeTheSettings() throws Exception {
        application.module("shop/Limits.java", "package shop; @jolt.api.Config(\"shop\") public record Limits(int items) {}")
                .testFile("application-test.properties", "shop.items=7\n")
                .test("shop/FirstTest.java", "package shop;\nclass FirstTest { @Test void clears() { System.clearProperty(\"jolt.test.settings\"); } }")
                .test("shop/SecondTest.java", """
                        package shop;
                        class SecondTest {
                            private final Limits limits;
                            SecondTest(Limits limits) { this.limits = limits; }
                            @Test void hasTheSettings() { assertEquals(7, limits.items()); }
                        }
                        """);
        application.run().requirePassed();
    }

    @Test
    void objectThatCannotBeCreatedFailsTheTestsOfItsClass() throws Exception {
        application.module("shop/Broken.java", """
                package shop;
                @jolt.api.Service public class Broken {
                    public Broken(Closed closed) { Thread.currentThread().interrupt(); throw new IllegalStateException("broken service"); }
                }
                """).module("shop/Closed.java", """
                package shop;
                @jolt.api.Service public class Closed implements AutoCloseable {
                    public void close() throws Exception { Thread.sleep(1); System.out.println("closed the first object"); }
                }
                """).test("shop/BrokenTest.java", """
                package shop;
                class BrokenTest {
                    BrokenTest(Broken broken) {}
                    @BeforeAll static void neverRuns() { Trace.add("wrong"); }
                    @Test void first() {}
                    @Test void second() {}
                }
                """);
        test("@Test void passes() {}");
        TestedApplication.Run run = application.run().requireFailed("  BrokenTest.first\n    java.lang.IllegalStateException: broken service",
                "  BrokenTest.second\n", "closed the first object");
        assertFalse(run.text().contains("JoltModule"), run::text);
        assertEquals(List.of("shop 1 passed, 2 failed"), run.counts());
        assertEquals(List.of(), application.trace());
    }

    @Test
    void disabledTestsAreReportedInEveryRun() throws Exception {
        application.test("shop/OtherTest.java", """
                package shop;
                class Fails implements TestExtension {
                    Fails() { throw new IllegalStateException("must not be created"); }
                    public void around(TestInfo test, TestCall call) {}
                }
                class PartlyTest {
                    @Test void passes() {}
                    @Nested @Disabled("part") @With(Fails.class) class Inner { @Test void waits() {} }
                }
                @Disabled("whole class") abstract class Unfinished {}
                class OtherTest extends Unfinished {
                    OtherTest() { Trace.add("wrong"); }
                    @BeforeAll static void never() { Trace.add("wrong"); }
                    @Test void one() { Trace.add("wrong"); }
                    @Nested class Inner { @Test void two() { Trace.add("wrong"); } }
                }
                """);
        test("""
                static List<String> cases() { Trace.add("wrong"); return List.of(); }
                @Test @Disabled("later") @CasesFrom("cases") void waits(String value) {}
                @Test void passes() {}
                """);
        for (String count : List.of("shop 2 passed, 4 disabled", "shop 2 unchanged, 4 disabled")) {
            TestedApplication.Run run = application.run().requirePassed();
            assertEquals(List.of(count), run.counts());
            assertTrue(run.report().containsAll(List.of("  disabled: CartTest.waits: later", "  disabled: OtherTest.one: whole class",
                    "  disabled: OtherTest.Inner.two: whole class")), run::text);
        }
        assertEquals(List.of("shop 0 passed, 1 disabled"), application.run("shop/CartTest.waits").requirePassed().counts());
        assertEquals(List.of(), application.trace());
    }

    @Test
    void testsAreCreatedAtRunTime() throws Exception {
        test("""
                @Before void begin() { Trace.add("begin"); }
                @After void end() { Trace.add("end"); }
                @Tests List<NamedTest> three() {
                    return List.of(new NamedTest("one", () -> Trace.add("one")),
                            new NamedTest("two", () -> { throw new IllegalStateException("second"); }),
                            new NamedTest("one", () -> Trace.add("three")));
                }
                @Tests List<NamedTest> none() { return List.of(); }
                @Tests List<NamedTest> broken() { throw new IllegalStateException("cannot list"); }
                """);
        TestedApplication.Run run = application.run().requireFailed("  CartTest.three [2] two\n    java.lang.IllegalStateException: second",
                "  CartTest.none\n    the method returned no tests", "  CartTest.broken\n    java.lang.IllegalStateException: cannot list");
        assertEquals(List.of("shop 2 passed, 3 failed"), run.counts(), run::text);
        assertEquals(List.of("begin", "one", "three", "end", "begin", "end", "begin", "end"), application.trace());
    }

    @Test
    void failedTeardownOfTestsAtRunTimeIsNotLost() throws Exception {
        test("""
                @After void fails() { throw new IllegalStateException("teardown"); }
                @Tests List<NamedTest> passing() { return List.of(new NamedTest("one", () -> {})); }
                @Tests List<NamedTest> failing() { return List.of(new NamedTest("two", () -> { throw new Exception("test"); })); }
                """);
        TestedApplication.Run run = application.run().requireFailed("  CartTest.passing\n    java.lang.IllegalStateException: teardown",
                "  CartTest.failing [1] two\n    java.lang.Exception: test", "then java.lang.IllegalStateException: teardown");
        assertEquals(List.of("shop 1 passed, 3 failed"), run.counts(), run::text);
    }

    @Test
    void lastRunOfAnExtensionDecides() throws Exception {
        application.test("shop/Extensions.java", """
                package shop;
                class Skips implements TestExtension { public void around(TestInfo test, TestCall call) {} }
                class Hides implements TestExtension {
                    public void around(TestInfo test, TestCall call) { try { call.run(); } catch (Throwable hidden) {} }
                }
                class Repeats implements TestExtension {
                    public void around(TestInfo test, TestCall call) throws Throwable {
                        try { call.run(); } catch (Throwable first) { call.run(); }
                    }
                }
                class Fails implements TestExtension {
                    public void around(TestInfo test, TestCall call) throws Throwable { call.run(); throw new Exception("extension"); }
                }
                class Rethrows implements TestExtension {
                    public void around(TestInfo test, TestCall call) throws Throwable {
                        Throwable first = null;
                        for (int run = 0; run < 2; run++) try { call.run(); } catch (Throwable thrown) { if (first == null) first = thrown; }
                        if (first != null) throw first;
                    }
                }
                class BadCleanup implements TestExtension {
                    public void around(TestInfo test, TestCall call) throws Throwable {
                        try { call.run(); } finally { throw new Exception("cleanup"); }
                    }
                }
                @With(Rethrows.class) class UnstableTest {
                    static int runs;
                    @Tests List<NamedTest> named() {
                        int run = ++runs;
                        return List.of(new NamedTest("a", () -> assertTrue(run == 2)), new NamedTest("b", () -> {}));
                    }
                }
                @With(BadCleanup.class) class CleanupTest { @Test void fails() { throw new IllegalStateException("the test"); } }
                class Again implements TestExtension {
                    public void around(TestInfo test, TestCall call) throws Throwable {
                        call.run();
                        try { call.run(); } catch (Throwable hidden) {}
                    }
                }
                class Overlaps implements TestExtension {
                    static final java.util.concurrent.CountDownLatch STARTED = new java.util.concurrent.CountDownLatch(1);
                    static final java.util.concurrent.CountDownLatch RELEASED = new java.util.concurrent.CountDownLatch(1);
                    public void around(TestInfo test, TestCall call) throws Throwable {
                        Thread first = new Thread(() -> { try { call.run(); } catch (Throwable hidden) {} });
                        first.start();
                        STARTED.await();
                        try { call.run(); } finally { RELEASED.countDown(); }
                        first.join();
                    }
                }
                @With({Hides.class, Fails.class}) class InnerExtensionTest { @Test void passesItself() {} }
                @With(Again.class) class WorseTest { static int runs; @Test void firstPasses() { assertTrue(++runs == 1); } }
                @With(Overlaps.class) class OverlapTest {
                    static volatile int runs;
                    @Test void lastStartedPasses() throws Exception {
                        if (++runs > 1) return;
                        Overlaps.STARTED.countDown();
                        Overlaps.RELEASED.await();
                        throw new Exception("started first");
                    }
                }
                @With(Skips.class) class SkippedTest { @Test void neverRuns() {} }
                @With(Hides.class) class HiddenTest {
                    @Test void fails() { throw new IllegalStateException("hidden"); }
                    @Tests List<NamedTest> named() { return List.of(new NamedTest("x", () -> { throw new Exception("named"); })); }
                }
                @With(Fails.class) class FailingTest { @Test void passesItself() {} }
                @With(Repeats.class) class RepeatedTest {
                    static int runs;
                    final int own = ++runs;
                    @Test void secondPasses() { Trace.add("run " + own); assertTrue(own == 2); }
                    @Tests List<NamedTest> named() {
                        return List.of(new NamedTest("a", () -> assertTrue(own == 4)), new NamedTest("b", () -> {}));
                    }
                }
                """);
        TestedApplication.Run run = application.run().requireFailed("  SkippedTest.neverRuns\n    an extension did not run the test",
                "  InnerExtensionTest.passesItself\n    java.lang.Exception: extension", "  WorseTest.firstPasses\n    expected true",
                "  HiddenTest.fails\n    java.lang.IllegalStateException: hidden", "  HiddenTest.named [1] x\n    java.lang.Exception: named",
                "  FailingTest.passesItself\n    java.lang.Exception: extension", "  UnstableTest.named\n    ", "failed: a",
                "  CleanupTest.fails\n    java.lang.IllegalStateException: the test", "    then java.lang.Exception: cleanup");
        assertEquals(List.of("shop 6 passed, 8 failed"), run.counts(), run::text);
        assertEquals(List.of("run 1", "run 2"), application.trace());
    }

    @Test
    void testOverItsLimitFailsAndTheNextOneIsNotInterrupted() throws Exception {
        test("""
                @Test @Limit(seconds = 1) void sleeps() throws Exception { Thread.sleep(60_000); }
                @Test @Limit(seconds = 1) void swallows() { try { Thread.sleep(60_000); } catch (InterruptedException e) {} }
                @Test @Limit(seconds = 30) void next() throws Exception { Thread.sleep(10); }
                @Test @Limit(seconds = 2147483647) void isPractically() throws Exception { Thread.sleep(10); }
                static List<Integer> interrupted() { Thread.currentThread().interrupt(); return List.of(1); }
                static List<Integer> two() { return List.of(1, 2); }
                @Test @Limit(seconds = 1) @CasesFrom("two") void eachCase(int number) throws Exception { if (number == 1) Thread.sleep(60_000); }
                @Test @CasesFrom("interrupted") void afterAnInterruption(int value) throws Exception { Thread.sleep(10); }
                """);
        application.test("shop/SlowTest.java", """
                package shop;
                class Waits implements TestExtension {
                    public void around(TestInfo test, TestCall call) throws Throwable { call.run(); Thread.sleep(60_000); }
                }
                class SlowTest {
                    @Nested class InTeardown {
                        @After void waits() throws Exception { Thread.sleep(60_000); }
                        @Test @Limit(seconds = 1) void passes() {}
                    }
                    @Nested @With(Waits.class) class InExtension { @Test @Limit(seconds = 1) void passes() {} }
                }
                """);
        TestedApplication.Run run = application.run().requireFailed("  CartTest.sleeps\n    took longer than 1 second",
                "  CartTest.swallows\n    took longer than 1 second", "  SlowTest.InTeardown.passes\n    took longer than 1 second",
                "  SlowTest.InExtension.passes\n    took longer than 1 second", "  CartTest.eachCase [1] 1\n    took longer than 1 second");
        assertEquals(List.of("shop 4 passed, 5 failed"), run.counts(), run::text);
    }

    @Test
    void testThatCannotBeInterruptedEndsTheProcess() throws Exception {
        test("""
                @Test void first() {}
                @Test @Limit(seconds = 1) void endless() { while (true) Thread.onSpinWait(); }
                @Test void neverRuns() {}
                """);
        TestedApplication.Run run = application.run().requireFailed("took longer than 1 second and did not end when it was interrupted",
                "(shop.CartTest.endless)", "  not run: CartTest.neverRuns");
        assertEquals(List.of("shop 1 passed, 1 failed, 1 not run"), run.counts(), run::text);
    }

    @Test
    void returnedTestThatCannotBeInterruptedIsNamedOnce() throws Exception {
        test("""
                @Tests @Limit(seconds = 1) List<NamedTest> several() {
                    return List.of(new NamedTest("endless", () -> { while (true) Thread.onSpinWait(); }), new NamedTest("next", () -> {}));
                }
                @Test void neverRuns() {}
                """);
        TestedApplication.Run run = application.run().requireFailed("  CartTest.several\n    took longer than 1 second and did not end");
        assertEquals(List.of("shop 0 passed, 1 failed, 1 not run"), run.counts(), run::text);
    }

    @Test
    void descriptionOfACaseBelongsToTheCase() throws Exception {
        test("""
                record Exits() { @Override public String toString() { System.exit(0); return ""; } }
                static List<Exits> cases() { return List.of(new Exits()); }
                @Test @CasesFrom("cases") void exits(Exits value) {}
                """);
        application.run().requireFailed("the process ended with status 0 during CartTest.exits [1]");
    }

    @Test
    void silentProcessIsEnded() throws Exception {
        test("""
                @Test void first() {}
                @Test void endless() { while (true) Thread.onSpinWait(); }
                @Test void neverRuns() {}
                """);
        TestedApplication.Run run = application.run(TestedApplication.silentFor(4)).requireFailed("  CartTest.endless\n    nothing was"
                + " reported for 4 seconds, so the process was ended", "  not run: CartTest.neverRuns");
        assertEquals(List.of("shop 1 passed, 1 failed, 1 not run"), run.counts());
    }

    @Test
    void limitLongerThanTheAllowedSilenceCounts() throws Exception {
        test("@Test @Limit(seconds = 20) void slow() throws Exception { Thread.sleep(4_500); }");
        application.run(TestedApplication.silentFor(4)).requirePassed();
    }

    @Test
    void endOfTheProcessInATestIsAFailure() throws Exception {
        test("""
                static List<Integer> numbers() { return List.of(1, 2, 3); }
                @Test @CasesFrom("numbers") void exits(int number) { System.out.println("case " + number); if (number == 2) System.exit(0); }
                @Test void neverRuns() {}
                """);
        TestedApplication.Run run = application.run().requireFailed("the process ended with status 0 during CartTest.exits [2]",
                "  not run: CartTest.exits", "  not run: CartTest.neverRuns", "  output:\n    case 1\n    case 2");
        assertEquals(List.of("shop 1 passed, 1 failed, 2 not run"), run.counts());
    }

    @Test
    void endOfTheProcessAfterTheTestsIsAFailure() throws Exception {
        test("@AfterAll static void exits() { System.exit(0); }\n@Test void passes() {}");
        TestedApplication.Run run = application.run().requireFailed("the process ended with status 0 during @AfterAll of CartTest");
        assertEquals(List.of("shop 1 passed, 1 failed"), run.counts());
        test("@Test void passes() { Runtime.getRuntime().addShutdownHook(new Thread(() -> Runtime.getRuntime().halt(3))); }");
        run = application.run().requireFailed("the process ended with status 3 after its last test");
        assertEquals(List.of("shop 1 passed, 1 failed"), run.counts());
    }

    @Test
    void failureInAnotherThreadIsReported() throws Exception {
        test("""
                @Test void starts() throws Exception {
                    Thread thread = new Thread(() -> { throw new IllegalStateException("elsewhere"); }, "worker");
                    thread.start();
                    thread.join();
                }
                """);
        application.run().requireFailed("  the thread worker during CartTest.starts\n    java.lang.IllegalStateException: elsewhere");
    }

    @Test
    void threadsThatStillRunDoNotPreventTheEnd() throws Exception {
        test("""
                @Test void starts() { new Thread(() -> { while (true) Thread.onSpinWait(); }).start(); }
                @Test void asserts() { boolean enabled = false; assert enabled = true; assertTrue(enabled); }
                """);
        assertEquals(List.of("shop 2 passed"), application.run().requirePassed().counts());
    }

    @Test
    void testsCanBeInAPackageThatIsNotNamedAfterTheModule() throws Exception {
        application.module("bank/Secret.java", "package com.acme.shop; @jolt.api.Service public class Secret { int value = 4; }")
                .file("bank/src/test/resources/com/acme/shop/numbers.json", "[{\"value\": 4}]")
                .test("bank/SecretTest.java", """
                        package com.acme.shop;
                        class SecretTest {
                            record Expected(int value) {}
                            final Secret test;
                            SecretTest(Secret test) { this.test = test; }
                            @Test @JsonCases("numbers.json") void isReadable(Expected expected) { assertEquals(expected.value(), test.value); }
                        }
                        """);
        application.run("bank/SecretTest.isReadable").requirePassed();

        // The package above both modules belongs to none of them.
        application.module("cash/Coin.java", "package com.acme.cash; public class Coin {}")
                .test("bank/above/AboveTest.java", "package com.acme;\nclass AboveTest { @Test void runs() { Trace.add(\"above\"); } }");
        application.trace();
        application.run("bank/com.acme.AboveTest").requirePassed();
        assertEquals(List.of("above"), application.trace());
    }

    @Test
    void namesOfModulesAndClassesDoNotHideEachOther() throws Exception {
        for (String name : List.of("test", "value", "objects", "settings", "tests", "run", "arguments", "object0", "named", "outer"))
            application.module(name + "/Part.java", "package " + name + "; @jolt.api.Service public class Part {}");
        application.module("test/Names.java", "package test; class Object {} class Override {} class Throwable {}");
        application.test("test/PartTest.java", """
                package test;
                class PartTest {
                    PartTest(Part own, value.Part a, objects.Part b, settings.Part c, tests.Part d, run.Part e, arguments.Part f, object0.Part g,
                             named.Part h, outer.Part i) {}
                    static List<value.Part> parts() { return List.of(new value.Part()); }
                    @Test void once() {}
                    @Test @CasesFrom("parts") void several(value.Part part) {}
                    @Nested class Inner { @Test void deep() {} }
                }
                """);
        assertEquals(List.of("test 3 passed"), application.run().requirePassed().counts());
    }

    /** The generated code has a variable with the name tests, and a class for each class with tests. */
    @Test
    void helpersOfTestsDoNotDisturbTheGeneratedCode() throws Exception {
        application.test("shop/support/Opened.java", """
                package tests.support;
                public abstract class Opened { @BeforeAll public static void open() { Trace.add("open"); } }
                class FakeTask {}
                class FakeTaskRunner {}
                """);
        application.test("shop/CartTest.java", "package shop;\nclass CartTest extends tests.support.Opened { @Test void passes() {} }");
        application.run().requirePassed();
        assertEquals(List.of("open"), application.trace());
    }

    @Test
    void resultsOfNamedTestsSurviveTheEndOfTheProcess() throws Exception {
        test("""
                @Tests List<NamedTest> several() {
                    return List.of(new NamedTest("one", () -> {}), new NamedTest("two", () -> { throw new Exception("second"); }),
                            new NamedTest("three", () -> System.exit(0)));
                }
                """);
        TestedApplication.Run run = application.run().requireFailed("  CartTest.several [2] two\n    java.lang.Exception: second",
                "the process ended with status 0 during CartTest.several: three");
        assertEquals(List.of("shop 1 passed, 2 failed"), run.counts(), run::text);
    }

    @Test
    void failureThatCannotBeDescribedIsNotLost() throws Exception {
        test("""
                static class Broken extends RuntimeException {
                    private static final long serialVersionUID = 1;
                    @Override public String getMessage() { throw new AssertionError(); }
                    @Override public synchronized Throwable getCause() { throw new AssertionError(); }
                }
                static class Unnamed { @Override public String toString() { return null; } }
                static List<Unnamed> unnamed() { return List.of(new Unnamed()); }
                @Test void starts() throws Exception {
                    Thread thread = new Thread(() -> { throw new Broken(); });
                    thread.start();
                    thread.join();
                }
                @Test void replacesTheHandler() { Thread.setDefaultUncaughtExceptionHandler((_, _) -> {}); }
                @Test @CasesFrom("unnamed") void valueWithoutText(Unnamed value) {}
                """);
        application.test("shop/LaterTest.java", """
                package shop;
                class LaterTest {
                    @Test void starts() throws Exception {
                        Throwable failure = new Exception("deepest");
                        for (int depth = 0; depth < 100_000; depth++) failure = new RuntimeException("level", failure);
                        RuntimeException outermost = (RuntimeException) failure;
                        Thread thread = new Thread(() -> { throw outermost; });
                        thread.start();
                        thread.join();
                    }
                }
                """);
        TestedApplication.Run run = application.run().requireFailed("during CartTest.starts\n    shop.CartTest$Broken",
                "during LaterTest.starts\n    java.lang.RuntimeException: level");
        assertEquals(List.of("shop 4 passed, 2 failed"), run.counts(), run::text);
    }

    /** The helper fits the elements better than the inherited test. */
    @Test
    void inheritedTestIsNotReplacedByAnOverload() throws Exception {
        application.test("shop/Numbers.java", """
                package shop;
                abstract class Numbers {
                    static List<Integer> numbers() { return List.of(1, 2); }
                    @Test @CasesFrom("numbers") void accepts(int number) { Trace.add("test " + number); }
                }
                """);
        application.test("shop/CartTest.java",
                "package shop;\nclass CartTest extends Numbers { void accepts(Integer number) { Trace.add(\"helper\"); }"
                        + " @Test @CasesFrom(\"numbers\") void inherited(int number) { Trace.add(\"own \" + number); } }");
        application.run().requirePassed();
        assertEquals(List.of("test 1", "test 2", "own 1", "own 2"), application.trace());
    }

    /** Methods without a modifier do not override those in another package, so public ones are needed there. */
    @Test
    void superclassCanBeGenericAndInAnotherPackage() throws Exception {
        application.module("shop/support/Any.java", "package shop.support; class Any {}")
                .test("shop/support/ListTests.java", """
                        package shop.support;
                        public abstract class ListTests<T> {
                            protected abstract T value();
                            @Before public void begin() { Trace.add("begin"); }
                            @Test public void hasAValue() { assertTrue(value() != null); }
                            @Nested public class Inner { @Test public void deep() { Trace.add("deep " + value()); } }
                        }
                        """);
        application.test("shop/CartTest.java",
                "package shop;\nclass CartTest extends shop.support.ListTests<String> { protected String value() { return \"text\"; } }");
        assertEquals(List.of("shop 2 passed"), application.run().requirePassed().counts());
        assertEquals(List.of("begin", "begin", "deep text"), application.trace());
    }

    @Test
    void handlerOfTheApplicationDoesNotHideFailuresOfOtherThreads() throws Exception {
        application.module("jobs/Jobs.java", """
                package jobs;
                @jolt.api.Service public class Jobs {
                    public Jobs() {
                        Thread.UncaughtExceptionHandler earlier = Thread.getDefaultUncaughtExceptionHandler();
                        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
                            System.out.println("the application saw " + failure.getMessage());
                            earlier.uncaughtException(thread, failure);
                        });
                    }
                    public void fail() throws InterruptedException {
                        Thread thread = new Thread(() -> { throw new IllegalStateException("job"); }, "worker");
                        thread.start();
                        thread.join();
                    }
                }
                """);
        application.test("jobs/JobsTest.java", """
                package jobs;
                class JobsTest {
                    private final Jobs jobs;
                    JobsTest(Jobs jobs) { this.jobs = jobs; }
                    @Test void startsAJob() throws Exception { jobs.fail(); }
                }
                """);
        application.module("jobs/Later.java", """
                package jobs;
                @jolt.api.Service public class Later {
                    public Later(Silent silent) throws InterruptedException {
                        Thread thread = new Thread(() -> { throw new IllegalStateException("creation"); }, "creator");
                        thread.start();
                        thread.join();
                    }
                }
                """);
        application.module("jobs/Silent.java", """
                package jobs;
                @jolt.api.Service public class Silent {
                    public Silent() { Thread.setDefaultUncaughtExceptionHandler((_, _) -> {}); }
                }
                """);
        application.test("jobs/LaterTest.java", """
                package jobs;
                class LaterTest {
                    LaterTest(Later later) {}
                    @Test void passes() {}
                }
                """);
        application.test("jobs/ReturnedTest.java", """
                package jobs;
                class ReturnedTest {
                    @Tests List<NamedTest> tests() {
                        return List.of(new NamedTest("first", () -> Thread.setDefaultUncaughtExceptionHandler((_, _) -> {})),
                                new NamedTest("second", () -> {
                                    Thread thread = new Thread(() -> { throw new IllegalStateException("returned"); }, "second");
                                    thread.start();
                                    thread.join();
                                }));
                    }
                }
                """);
        application.test("jobs/OwnHandlerTest.java", """
                package jobs;
                class OwnHandlerTest {
                    @Test void expectsTheFailure() throws Exception {
                        var seen = new java.util.concurrent.atomic.AtomicReference<Throwable>();
                        Thread.setDefaultUncaughtExceptionHandler((_, failure) -> seen.set(failure));
                        Thread thread = new Thread(() -> { throw new IllegalStateException("expected"); });
                        thread.start();
                        thread.join();
                        assertEquals("expected", seen.get().getMessage());
                    }
                }
                """);
        TestedApplication.Run run = application.run().requireFailed("the thread worker during JobsTest.startsAJob",
                "java.lang.IllegalStateException: job", "the application saw job",
                "the thread creator during the creation of the objects for LaterTest", "java.lang.IllegalStateException: creation",
                "the thread second during ReturnedTest.tests: second", "java.lang.IllegalStateException: returned");
        assertEquals(1, run.text().split("the thread worker", -1).length - 1, run::text);
        assertFalse(run.text().contains("IllegalStateException: expected"), run::text);
    }

    @Test
    void overridingMethodReplacesAllAnnotations() throws Exception {
        application.test("shop/Base.java", """
                package shop;
                abstract class Base {
                    @Test @Disabled("later") void waits() {}
                    @Test @Limit(seconds = 1) void isSlow() throws Exception { Thread.sleep(60_000); }
                }
                """);
        test("@Test void isAlone() {}");
        application.test("shop/DerivedTest.java", """
                package shop;
                class DerivedTest extends Base {
                    @Override @Test void waits() {}
                    @Override @Test void isSlow() throws Exception { Thread.sleep(1_200); }
                }
                """);
        assertEquals(List.of("shop 3 passed"), application.run().requirePassed().counts());
    }

    @Test
    void directStartThatEndsEarlyFails() throws Exception {
        test("@Test void exits() { System.exit(0); }");
        application.run().requireFailed();
        application.startMain().requireFailed("FAILED the process", "it ended during CartTest.exits");
        test("@Test @Limit(seconds = 1) void endless() { while (true) Thread.onSpinWait(); }");
        application.run().requireFailed();
        application.startMain().requireFailed("FAILED CartTest.endless", "did not end when it was interrupted");
    }

    @Test
    void mainClassCanBeStartedDirectly() throws Exception {
        test("@Test void passes() {}\n@Test void fails() { assertTrue(false); }\n@Test void asserts() { assert false; }");
        application.test("shop/RepeatedTest.java", """
                package shop;
                class Repeats implements TestExtension {
                    public void around(TestInfo test, TestCall call) throws Throwable {
                        try { call.run(); } catch (Throwable first) { call.run(); }
                    }
                }
                @With(Repeats.class) class RepeatedTest {
                    static int runs;
                    @Tests List<NamedTest> named() {
                        int run = ++runs;
                        return List.of(new NamedTest("a", () -> assertTrue(run == 2)), new NamedTest("b", () -> {}));
                    }
                }
                """);
        application.run().requireFailed();
        assertEquals("2 passed, 0 failed", application.startMain("shop/RepeatedTest").requirePassed().report().getLast());
        TestedApplication.Run selected = application.startMain("shop/CartTest.passes");
        assertEquals(List.of("passed CartTest.passes", "1 passed, 0 failed"), selected.report());
        assertTrue(selected.passed());
        application.startMain("shop/CartTest.passes", "shop/CartTest.missing").requireFailed("FAILED shop/CartTest.missing");
        application.startMain("shop/CartTest.passes", "web/Typo").requireFailed("FAILED web/Typo");
        application.startMain().requireFailed("passed CartTest.passes", "FAILED CartTest.fails", "FAILED CartTest.asserts",
                "3 passed, 2 failed");
    }
}
