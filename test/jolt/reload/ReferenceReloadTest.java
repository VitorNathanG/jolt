package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The lower module state uses an object of the upper module mail through an interface. */
class ReferenceReloadTest extends EngineTest {
    private static final String NOTIFIER = """
            package state;
            public interface Notifier {
                String send(String text);
                boolean equals(Object other);
                int hashCode();
                String toString();
            }
            """;

    private static final String ORDERS = """
            package state;
            @jolt.api.Service
            public final class Orders {
                private final Notifier notifier;
                private final int identity;
                private final String first;
                private int count;
                public Orders(Notifier notifier) {
                    this.notifier = notifier;
                    identity = notifier.hashCode();
                    first = notifier.send("first");
                }
                public String first() { return first; }
                public String place() { return ++count + " " + notifier.send("order"); }
                public boolean hasSameNotifier() { return notifier.hashCode() == identity && notifier.equals(notifier); }
            }
            """;

    private static final String MAIL = """
            package mail;
            import state.Notifier;
            @jolt.api.Service
            public final class MailNotifier implements Notifier {
                private int sent = 0;
                public String send(String text) { return "mail " + text + " " + ++sent; }
            }
            """;

    private static final String CONTROLLER = """
            package mail;
            import state.Orders;
            import jolt.web.*;
            @Controller
            public final class Mails {
                private final Orders orders;
                private final MailNotifier notifier;
                public Mails(Orders orders, MailNotifier notifier) { this.orders = orders; this.notifier = notifier; }
                @Get("/first") public HttpResponse<byte[]> first() { return HttpResponse.text(200, orders.first()); }
                @Get("/order") public HttpResponse<byte[]> order() { return HttpResponse.text(200, orders.place()); }
                @Get("/direct") public HttpResponse<byte[]> direct() {
                    return HttpResponse.text(200, notifier.send("direct"));
                }
                @Get("/same") public HttpResponse<byte[]> same() {
                    return HttpResponse.text(200, "" + orders.hasSameNotifier());
                }
            }
            """;

    /** Recreated by a reload together with the notifier, and calls the preserved orders in its constructor. */
    private static final String PROBE = """
            package mail;
            import state.Orders;
            import jolt.web.*;
            @Controller
            public final class Probe {
                private final String seen;
                public Probe(MailNotifier notifier, Orders orders) { seen = orders.place(); }
                @Get("/probe") public HttpResponse<byte[]> seen() { return HttpResponse.text(200, seen); }
            }
            """;

    private static final String RECREATED_MAIL = MAIL.replace("sent = 0", "sent = 10").replace("mail \"", "new \"");

    @BeforeEach
    void startApplication() throws Throwable {
        write("state/Notifier.java", NOTIFIER);
        write("state/Orders.java", ORDERS);
        write("mail/MailNotifier.java", MAIL);
        write("mail/Mails.java", CONTROLLER);
        engine.initialize();
    }

    @Test
    void lowerObjectUsesTheOnlyObjectOfAnUpperModule() {
        assertEquals("mail first 1", get("/first"));
        assertEquals("1 mail order 2", get("/order"));
        assertEquals("mail direct 3", get("/direct"));
        assertEquals("2 mail order 4", get("/order"));
    }

    @Test
    void consumerSurvivesReloadsOfItsImplementation() throws IOException {
        assertEquals("1 mail order 2", get("/order"));

        write("mail/MailNotifier.java", MAIL.replace("mail \"", "edited \""));
        engine.reload();
        assertEquals("2 edited order 3", get("/order"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 1: ")), log::toString);
        assertEquals("true", get("/same"));

        for (int start : List.of(10, 20)) {
            write("mail/MailNotifier.java", MAIL.replace("sent = 0", "sent = " + start));
            engine.reload();
            assertEquals(start / 10 + 2 + " mail order " + (start + 1), get("/order"), log::toString);
            assertEquals("mail direct " + (start + 2), get("/direct"));
            assertEquals("true", get("/same"));
        }
        assertEquals("mail first 1", get("/first"));
    }

    @Test
    void preservedConsumerUsesTheOldImplementationUntilPublication() throws IOException {
        write("mail/MailNotifier.java", RECREATED_MAIL);
        write("mail/Probe.java", PROBE);
        engine.reload();

        assertEquals("1 mail order 2", get("/probe"), log::toString);
        assertEquals("2 new order 11", get("/order"));
    }

    @Test
    void rejectionAfterEveryConstructorKeepsTheOldImplementation() throws IOException {
        write("taken/Taken.java", """
                package taken;
                import jolt.web.*;
                @Controller public final class Taken {
                    @Get("/probe") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "taken"); }
                }
                """);
        engine.reload();
        write("mail/MailNotifier.java", RECREATED_MAIL);
        write("mail/Probe.java", PROBE);
        engine.reload();

        assertRejectedFor("duplicate route GET /probe in mail and taken");
        assertEquals("taken", get("/probe"));
        assertEquals("2 mail order 3", get("/order"), log::toString);
    }

    /** A preserved object decides when the objects that it uses are created, and none of them is created in listed order. */
    @Test
    void reloadCreatesObjectsInTheOrderOfAStartup() throws IOException {
        write("base/First.java", "package base; public interface First {}");
        write("base/Second.java", "package base; public interface Second {}");
        write("base/Third.java", "package base; public interface Third {}");
        write("base/Early.java", "package base; @jolt.api.Service public class Early {"
                + " public Early(First first, Second second) {} }");
        write("base/Late.java", "package base; @jolt.api.Service public class Late { public Late(Third third) {} }");
        write("made/A.java", "package made;\nimport base.Late;\nimport base.Second;\n@jolt.api.Service public class A implements Second {"
                + " public A(Late late) { Made.order += \"A\"; } }");
        write("made/B.java", "package made;\nimport base.Third;\n@jolt.api.Service public class B implements Third {"
                + " public B() { Made.order += \"B\"; } }");
        write("made/C.java", "package made;\nimport base.First;\n@jolt.api.Service public class C implements First {"
                + " public C() { Made.order += \"C\"; } }");
        String made = """
                package made;
                import jolt.web.*;
                @Controller public class Made {
                    static String order = "first ";
                    @Get("/made") public HttpResponse<byte[]> get() { return HttpResponse.text(200, order); }
                }
                """;
        write("made/Made.java", made);
        engine.reload();
        assertEquals("first CBA", get("/made"), log::toString);

        write("made/Made.java", made.replace("first", "second"));
        engine.reload();

        assertEquals("second CBA", get("/made"), log::toString);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "implements Notifier | ''                   | no bean implements state.Notifier required by state.Orders",
            "sent = 0;           | sent = 0; public MailNotifier(state.Orders orders) {}"
                    + " | dependency cycle between objects: state.Orders -> mail.MailNotifier -> state.Orders"})
    void upperModuleThatBreaksTheWiringIsRejected(String original, String replacement, String reason) throws IOException {
        assertEquals("1 mail order 2", get("/order"));
        write("mail/MailNotifier.java", MAIL.replace(original, replacement));
        engine.reload();

        assertWiringRejected(log, "state/Orders.java:8", reason + "\n");
        assertEquals("2 mail order 3", get("/order"), log::toString);
    }

    @Test
    void secondImplementationIsRejected() throws IOException {
        assertEquals("1 mail order 2", get("/order"));
        List<Path> outputs = outputFiles();
        write("mail/SecondNotifier.java", MAIL.replace("MailNotifier", "SecondNotifier"));
        engine.reload();

        assertWiringRejected(log, "state/Orders.java:8", "several beans implement state.Notifier required by"
                + " state.Orders: mail.MailNotifier, mail.SecondNotifier\n");
        assertEquals(outputs, outputFiles());
        assertEquals("2 mail order 3", get("/order"), log::toString);
    }

    @Test
    void implementationMovesToAnotherModule() throws IOException {
        assertEquals("1 mail order 2", get("/order"));

        write("sms/SmsNotifier.java", MAIL.replace("mail", "sms").replace("MailNotifier", "SmsNotifier"));
        delete("mail/MailNotifier.java");
        write("mail/Mails.java", """
                package mail;
                import state.Orders;
                import jolt.web.*;
                @Controller public final class Mails {
                    private final Orders orders;
                    public Mails(Orders orders) { this.orders = orders; }
                    @Get("/order") public HttpResponse<byte[]> order() { return HttpResponse.text(200, orders.place()); }
                }
                """);
        engine.reload();

        assertEquals("2 sms order 1", get("/order"), log::toString);
    }

    @Test
    void unrelatedModulesAreConnectedByAnInterfaceOfTheJdk() throws IOException {
        write("lengths/Lengths.java", """
                package lengths;
                @jolt.api.Service public final class Lengths implements java.util.Comparator<String> {
                    private int calls;
                    public int compare(String left, String right) { return ++calls; }
                }
                """);
        String sorter = """
                package sorter;
                import jolt.web.*;
                @Controller public final class Sorter {
                    private final java.util.Comparator<String> order;
                    private final String name = "first";
                    public Sorter(java.util.Comparator<String> order) { this.order = order; }
                    @Get("/sort") public HttpResponse<byte[]> sort() {
                        return HttpResponse.text(200, name + " " + order.compare("", ""));
                    }
                }
                """;
        write("sorter/Sorter.java", sorter);
        engine.reload();
        assertEquals("first 1", get("/sort"), log::toString);

        write("sorter/Sorter.java", sorter.replace("\"first\"", "\"second\""));
        engine.reload();

        assertEquals("second 2", get("/sort"), log::toString);
    }

    @Test
    void implementationIsSelectedByItsTypeArguments() throws IOException {
        write("data/Repository.java", "package data; public interface Repository<T> { String name(); }");
        write("data/Order.java", "package data; public record Order() {}");
        write("data/User.java", "package data; public record User() {}");
        write("data/Base.java", "package data; abstract class Base<E> implements Repository<E> {}");
        write("data/Users.java", "package data; interface Users extends Repository<User> {}");
        write("data/StoredOrders.java", """
                package data;
                @jolt.api.Service public final class StoredOrders extends Base<Order> {
                    public String name() { return "orders"; }
                }
                """);
        write("data/StoredUsers.java", """
                package data;
                @jolt.api.Service public final class StoredUsers implements Users {
                    public String name() { return "users"; }
                }
                """);
        write("data/Data.java", """
                package data;
                import jolt.web.*;
                @Controller public final class Data {
                    private final String names;
                    public Data(Repository<User> users, Repository<Order> orders,
                                java.util.List<Repository<Order>> all) {
                        names = users.name() + " " + orders.name() + " " + all.size() + " " + all.getFirst().name();
                    }
                    @Get("/data") public HttpResponse<byte[]> names() { return HttpResponse.text(200, names); }
                }
                """);
        engine.reload();

        assertEquals("users orders 1 orders", get("/data"), log::toString);
    }

    /** The damaged class would be copied if only the module with the reference counted, whose source is equal. */
    @Test
    void generatedClassesAreCompiledAgainAfterAChangeInALowerModule() throws Throwable {
        write("state/Port.java", "package state; public interface Port { String text(); }");
        write("state/Real.java", "package state; @jolt.api.Service public class Real implements Port { public String text() { return \"a\"; } }");
        write("page/Page.java", """
                package page;
                import jolt.web.*;
                @Controller public class Page {
                    private final state.Port port;
                    public Page(state.Port port) { this.port = port; }
                    @Get("/page") public HttpResponse<byte[]> page() { return HttpResponse.text(200, port.text()); }
                }
                """);
        engine.reload();
        for (Path file : outputFiles())
            if (file.endsWith("page/JoltModuleBootstrap.class")) Files.writeString(file, "damaged");

        write("state/Port.java", "package state; public interface Port { String text(); int ADDED = 1; }");
        write("state/Real.java", "package state; @jolt.api.Service public class Real implements Port { public String text() { return \"b\"; } }");
        engine.reload();

        assertEquals("b", get("/page"), log::toString);
    }

    @Test
    void referenceForwardsEveryKindOfMethod() throws IOException {
        write("calls/Named.java", """
                package calls;
                interface Named {
                    CharSequence shared() throws java.io.IOException, InterruptedException;
                    java.util.ArrayList raw();
                    <E extends Enum<E> & Runnable> String bounded(E item) throws java.io.IOException;
                    String order(java.util.List<Integer> numbers);
                    String order(Iterable<String> texts);
                }
                """);
        write("calls/Labeled.java", "package calls; interface Labeled {"
                + " String shared() throws Exception; java.util.List<String> raw(); String[] array(); java.util.List<String> texts(); <E extends Enum<E> & Runnable> String bounded(E item); }");
        write("calls/Calls.java", """
                package calls;
                import java.util.List;
                interface Calls<T extends Comparable<T>> extends Arrays, Named, Labeled {
                    T checked(T value) throws java.io.IOException;
                    default String overridden() { return "default"; }
                    default String inherited() { return hidden(); }
                    <S extends T> List<S> repeat(S item);
                    String join(int first, String... parts);
                    void remember(String text);
                    int count(List<? extends Object> items);
                    double sum(long first, int second, double third, String last);
                    <X extends java.io.IOException> void failing() throws X;
                    private String hidden() { return "private"; }
                    static String helper() { return "static"; }
                }
                """);
        write("calls/Arrays.java", "package calls; interface Arrays { Object[] array(); java.util.List<?> texts(); }");
        write("calls/Kind.java", "package calls; enum Kind implements Runnable { ONE; public void run() {} }");
        write("calls/RealCalls.java", """
                package calls;
                import java.util.List;
                @jolt.api.Service public final class RealCalls implements Calls<String> {
                    private String remembered;
                    public String shared() { return "shared"; }
                    public String checked(String value) throws java.io.IOException { throw new java.io.IOException(value); }
                    public String overridden() { return "overridden"; }
                    public <S extends String> List<S> repeat(S item) { return List.of(item, item); }
                    public String join(int first, String... parts) { return first + String.join("+", parts); }
                    public int count(List<? extends Object> items) { return items.size(); }
                    public double sum(long first, int second, double third, String last) {
                        return first * 1000 + second * 100 + third * 10 + last.length();
                    }
                    public java.util.ArrayList raw() { return new java.util.ArrayList<>(List.of("raw")); }
                    public <X extends java.io.IOException> void failing() throws X {}
                    public void remember(String text) { remembered = text; }
                    public String toString() { return remembered; }
                    public String[] array() { return new String[] {"array"}; }
                    public List<String> texts() { return List.of("texts"); }
                    public <E extends Enum<E> & Runnable> String bounded(E item) { return "bounded " + item; }
                    public String order(List<Integer> numbers) { return "numbers"; }
                    public String order(Iterable<String> texts) { return "texts"; }
                }
                """);
        write("calls/Caller.java", """
                package calls;
                import java.io.IOException;
                import jolt.web.*;
                @Controller public final class Caller {
                    private final Calls<String> calls;
                    public Caller(Calls<String> calls) { this.calls = calls; }
                    @Get("/calls") public HttpResponse<byte[]> call() throws IOException, InterruptedException {
                        calls.remember("remembered");
                        calls.<IOException>failing();
                        String thrown = "";
                        try {
                            calls.checked("thrown");
                        } catch (IOException e) {
                            thrown = e.getMessage();
                        }
                        return HttpResponse.text(200, String.join(" ", calls.shared(), thrown, calls.overridden(),
                                calls.inherited(), calls.repeat("twice").toString(), calls.join(1, "a", "b"),
                                "" + calls.count(java.util.List.of(1, 2)), calls.raw().toString(),
                                Calls.helper(), calls.toString(), ((Named) calls).shared(),
                                ((Named) calls).raw().toString(), "" + calls.sum(1, 2, 3.5, "last"),
                                calls.array()[0], ((Labeled) calls).texts().getFirst(), calls.bounded(Kind.ONE), calls.order(java.util.List.of(1)),
                                calls.order((Iterable<String>) java.util.List.of("a"))));
                    }
                }
                """);
        engine.reload();

        assertEquals("shared thrown overridden private [twice, twice] 1a+b 2 [raw] static remembered"
                + " shared [raw] 1239.0 array texts bounded ONE numbers texts", get("/calls"), log::toString);
    }
}
