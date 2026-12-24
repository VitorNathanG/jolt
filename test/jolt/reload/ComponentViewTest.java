package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Runs an application without HTTP, whose component only lists the objects. */
class ComponentViewTest extends EngineTest {
    private static final String UPPER = """
            package alpha;
            import zeta.Port;
            @jolt.api.Service public final class Upper implements Port {
                private final int start = 1;
                public int next() { return start + 1; }
            }
            """;

    /** The object of the lower module is created last, and its class has the last name. */
    @Test
    void viewHasTheObjectsOfItsVersionInModuleOrder() throws Throwable {
        ReloadEngine<List<Object>> engine = newEngine(objects -> objects.implementing(Object.class));
        write("alpha/Upper.java", UPPER);
        write("zeta/Port.java", "package zeta; public interface Port { int next(); }");
        write("zeta/User.java", """
                package zeta;
                @jolt.api.Service public final class User { public User(Port port) { port.next(); } }
                """);
        assertThrows(IllegalStateException.class, () -> engine.use(view -> view));

        engine.initialize();
        List<Object> first = engine.use(view -> view);
        assertEquals(List.of("zeta.User", "alpha.Upper"),
                first.stream().map(object -> object.getClass().getName()).toList());

        write("alpha/Upper.java", UPPER.replace("start + 1", "start + 2"));
        engine.reload();
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 1: ")), log::toString);
        assertSame(first, engine.use(view -> view));

        write("alpha/Upper.java", UPPER.replace("start = 1", "start = 5"));
        engine.reload();
        List<Object> second = engine.use(view -> view);
        assertEquals(2, second.size(), log::toString);
        assertSame(first.getFirst(), second.getFirst());
        assertNotSame(first.getLast(), second.getLast());
    }
}
