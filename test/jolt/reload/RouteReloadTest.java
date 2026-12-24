package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.junit.jupiter.api.Test;

/** Edits only routes, which generated method code contains. Such code does not count in the comparison of classes. */
class RouteReloadTest extends EngineTest {
    private void writeTyped(String lastCodec) throws IOException {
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

    @Test
    void editedCodecIsUsed() throws Throwable {
        write("web/Upper.java", codec("Upper"));
        write("web/Lower.java", codec("Lower"));
        writeTyped("Upper");
        engine.initialize();
        assertEquals("Upper c", get("/c"));

        writeTyped("Lower");
        engine.reload();

        assertEquals("Lower c", get("/c"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 2: ")), log::toString);
    }

    /** The class of the controller differs only in its annotations, and the generated classes only in method code. */
    @Test
    void editOfOnlyAnnotationsIsUsed() throws Throwable {
        writeController("/b", "/a");
        engine.initialize();
        assertEquals("two", get("/a"));

        writeController("/a", "/b");
        engine.reload();

        assertEquals("one", get("/a"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 2: ")), log::toString);
    }

    private void writeController(String one, String two) throws IOException {
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                @Controller public final class Web {
                    @Get("%s") public HttpResponse<byte[]> one() { return HttpResponse.text(200, "one"); }
                    @Get("%s") public HttpResponse<byte[]> two() { return HttpResponse.text(200, "two"); }
                }
                """.formatted(one, two));
    }
}
