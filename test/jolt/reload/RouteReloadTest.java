package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Edits only routes, which generated method code contains. Such code does not count in the comparison of classes. */
class RouteReloadTest extends EngineTest {
    private void writeRoutes(String firstPath, String secondPath, String lastCodec) throws IOException {
        write("web/First.java", """
                package web;
                import jolt.web.*;
                @Controller public final class First {
                    @Get("%s") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "first"); }
                }
                """.formatted(firstPath));
        write("web/Second.java", """
                package web;
                import jolt.web.*;
                @Controller public final class Second {
                    @Get("%s") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "second"); }
                }
                """.formatted(secondPath));
        write("web/Typed.java", """
                package web;
                import jolt.web.*;
                @Controller public final class Typed {
                    @Get("/a") @Produces(Upper.class) public HttpResponse<String> a() { return HttpResponse.ok("a"); }
                    @Get("/b") @Produces(Lower.class) public HttpResponse<String> b() { return HttpResponse.ok("b"); }
                    @Get("/c") @Produces(%s.class) public HttpResponse<String> c() { return HttpResponse.ok("c"); }
                }
                """.formatted(lastCodec));
    }

    private static String codec(String name) {
        return """
                package web;
                import java.lang.reflect.Type;
                @jolt.api.Service public final class %1$s implements jolt.web.BodyCodec {
                    public String mediaType() { return "text/plain"; }
                    public byte[] encode(Object value, String mediaType, Type type) {
                        return ("%1$s " + value).getBytes();
                    }
                    public Object decode(byte[] body, String mediaType, Type type) { return ""; }
                }
                """.formatted(name);
    }

    @ParameterizedTest
    @CsvSource({
            "/three, /two, Upper, /three, first",
            "/two,   /one, Upper, /one,   second",
            "/one,   /two, Lower, /c,     Lower c"
    })
    void editedRoutesAreUsed(String firstPath, String secondPath, String lastCodec, String path, String expected)
            throws Throwable {
        write("web/Upper.java", codec("Upper"));
        write("web/Lower.java", codec("Lower"));
        writeRoutes("/one", "/two", "Upper");
        engine.initialize();
        assertEquals("first", get("/one"));
        assertEquals("Upper c", get("/c"));

        writeRoutes(firstPath, secondPath, lastCodec);
        engine.reload();

        assertEquals(expected, get(path), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 2: ")), log::toString);
    }
}
