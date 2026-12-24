package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The module orders uses the object of mail directly, and billing the one of web. Neither imports the other module. The
 * module web imports orders, and app imports mail and orders.
 */
class DirectReloadTest extends EngineTest {
    private static final String ADDED = "recreated for direct parameters: [billing, orders, web]";

    /** Survives all reloads and tells which objects were created since the last request. */
    private static final String COUNTER = """
            package state;
            import java.util.*;
            import jolt.web.*;
            @Controller
            public final class Counter {
                private final List<String> created = new ArrayList<>();
                private int requests;
                public void created(String name) { created.add(name); }
                @Get("/created") public HttpResponse<byte[]> created() {
                    Collections.sort(created);
                    String names = String.join(" ", created);
                    created.clear();
                    return HttpResponse.text(200, ++requests + " " + names);
                }
            }
            """;

    private static final String MAIL = """
            package mail;
            import state.Counter;
            import state.Notifier;
            @jolt.api.Service
            public final class MailNotifier implements Notifier {
                private int sent = 0;
                public MailNotifier(Counter counter) { counter.created("mail"); }
                public String send(String text) { return "mail " + text + " " + ++sent; }
            }
            """;

    private static final String RECREATED_MAIL = MAIL.replace("sent = 0", "sent = 10").replace("mail \" +", "new \" +");

    private static final String ORDERS = """
            package orders;
            import jolt.api.*;
            import jolt.web.*;
            import state.Counter;
            import state.Notifier;
            @Controller
            public final class Orders {
                private final Notifier first;
                private final Notifier second;
                private int placed;
                public Orders(Counter counter, @Direct Notifier first, Notifier second) {
                    this.first = first;
                    this.second = second;
                    counter.created("orders");
                }
                public Notifier first() { return first; }
                public Notifier second() { return second; }
                @Get("/order") public HttpResponse<byte[]> order() {
                    return HttpResponse.text(200, "order " + ++placed + " " + first.send("text"));
                }
            }
            """;

    private static final String BILLING = """
            package billing;
            import jolt.api.*;
            import jolt.web.*;
            import state.Counter;
            import state.Report;
            @Controller
            public final class Billing {
                private final Report report;
                private int calls = 0;
                public Billing(Counter counter, @Direct Report report) {
                    this.report = report;
                    counter.created("billing");
                }
                @Get("/billing") public HttpResponse<byte[]> billing() {
                    return HttpResponse.text(200, ++calls + " " + report.report());
                }
            }
            """;

    private void start() throws Throwable {
        write("state/Notifier.java", "package state; public interface Notifier { String send(String text); }");
        write("state/Report.java", "package state; public interface Report { String report(); }");
        write("state/Counter.java", COUNTER);
        write("mail/MailNotifier.java", MAIL);
        write("orders/Orders.java", ORDERS);
        write("billing/Billing.java", BILLING);
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                import orders.Orders;
                import state.Counter;
                import state.Report;
                @Controller
                public final class Web implements Report {
                    private int calls;
                    public Web(Counter counter) { counter.created("web"); }
                    public String report() { return "report"; }
                    @Get("/web") public HttpResponse<byte[]> web() { return HttpResponse.text(200, "" + ++calls); }
                }
                """);
        engine.initialize();
    }

    private void startWithApp() throws Throwable {
        write("app/App.java", """
                package app;
                import jolt.web.*;
                import mail.MailNotifier;
                import orders.Orders;
                import state.Counter;
                @Controller
                public final class App {
                    private final MailNotifier mail;
                    private final Orders orders;
                    public App(Counter counter, MailNotifier mail, Orders orders) {
                        this.mail = mail;
                        this.orders = orders;
                        counter.created("app");
                    }
                    @Get("/same") public HttpResponse<byte[]> same() {
                        return HttpResponse.text(200, (orders.first() == mail) + " " + (orders.second() == mail));
                    }
                    @Get("/second") public HttpResponse<byte[]> second() {
                        return HttpResponse.text(200, orders.second().send("second") + ", " + mail.send("own"));
                    }
                }
                """);
        start();
    }

    @Test
    void onlyTheAnnotatedParameterIsTheImplementation() throws Throwable {
        startWithApp();
        assertEquals("true false", get("/same"));
        assertEquals("mail second 1, mail own 2", get("/second"));

        write("orders/Orders.java", ORDERS.replace("@Direct Notifier first, Notifier second",
                "Notifier first, @Direct Notifier second"));
        engine.reload();

        assertEquals("false true", get("/same"), log::toString);
    }

    @Test
    void consumersAreRecreatedWithTheImplementation() throws Throwable {
        startWithApp();
        assertEquals("1 app billing mail orders web", get("/created"));
        assertEquals("order 1 mail text 1", get("/order"));
        assertEquals("1", get("/web"));
        assertEquals("1 report", get("/billing"));

        String editedOrders = ORDERS.replace("\"order \"", "\"edited \"");
        write("mail/MailNotifier.java", MAIL.replace("mail \" +", "edited \" +"));
        write("orders/Orders.java", editedOrders);
        engine.reload();
        assertEquals("edited 2 edited text 2", get("/order"), log::toString);
        assertEquals("2 ", get("/created"));

        write("mail/MailNotifier.java", RECREATED_MAIL);
        engine.reload();
        assertEquals("3 app billing mail orders web", get("/created"), log::toString);
        assertEquals("true false", get("/same"));
        assertEquals("edited 1 new text 11", get("/order"));
        assertEquals("1", get("/web"));
        assertEquals("1 report", get("/billing"));
        assertTrue(log.contains(ADDED), log::toString);

        write("orders/Orders.java", editedOrders.replace("edited", "again"));
        engine.reload();
        assertEquals("again 2 new text 12", get("/order"), log::toString);

        log.clear();
        write("billing/Billing.java", BILLING.replace("calls = 0", "calls = 5"));
        engine.reload();
        assertEquals("4 billing", get("/created"), log::toString);
        assertNoAddedModuleIsLogged();
    }

    /** Billing precedes orders, which leads to it, in the order of the modules and in that of the creation. */
    @Test
    void consumersOfAReplacedModuleAreRecreated() throws Throwable {
        start();
        assertEquals("1 billing mail orders web", get("/created"));
        assertEquals("order 1 mail text 1", get("/order"));

        delete("mail/MailNotifier.java");
        write("sms/SmsNotifier.java", MAIL.replace("mail", "sms").replace("MailNotifier", "SmsNotifier"));
        engine.reload();

        assertEquals("2 billing orders sms web", get("/created"), log::toString);
        assertEquals("order 1 sms text 1", get("/order"));
        assertTrue(log.stream().anyMatch(line -> line.contains("dropped=[billing, orders, sms, web] (loaders")),
                log::toString);
        assertTrue(log.contains(ADDED), log::toString);
    }

    @Test
    void consumerWithAPendingEditIsRecreatedFromItsRunningVersion() throws Throwable {
        start();
        assertEquals("order 1 mail text 1", get("/order"));

        write("orders/Orders.java", ORDERS.replace("placed;", "missing;"));
        write("mail/MailNotifier.java", RECREATED_MAIL);
        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.startsWith("pending: [orders]")), log::toString);
        assertEquals("order 1 new text 11", get("/order"), log::toString);
    }

    @Test
    void rejectionKeepsTheConsumersAndTheirOutputs() throws Throwable {
        start();
        assertEquals("order 1 mail text 1", get("/order"));
        assertEquals("1", get("/web"));
        assertEquals("1 report", get("/billing"));
        List<Path> files = outputFiles();

        write("mail/Taken.java", """
                package mail;
                import jolt.web.*;
                @Controller public final class Taken {
                    @Get("/web") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "taken"); }
                }
                """);
        engine.reload();
        assertRejectedFor("duplicate route GET /web");
        assertNoAddedModuleIsLogged();
        assertEquals(files, outputFiles());
        assertEquals("order 2 mail text 2", get("/order"));
        assertEquals("2", get("/web"));
        assertEquals("2 report", get("/billing"));

        delete("mail/Taken.java");
        write("orders/Orders.java", ORDERS.replace("\"order \"", "\"edited \""));
        engine.reload();
        assertEquals("edited 3 mail text 3", get("/order"), log::toString);
    }

    private void assertNoAddedModuleIsLogged() {
        assertTrue(log.stream().noneMatch(line -> line.startsWith("recreated for")), log::toString);
    }
}
