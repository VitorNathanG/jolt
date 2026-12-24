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

    /**
     * The classes of the controllers stay equal, because they do not have the annotations and their methods have equal
     * signatures. The edits change the HTTP method, the called method, or the controller. Only the last also changes the
     * methods of the generated classes.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "@Post(\"/a\")             | @Get(\"/b\") | @Get(\"/c\")"
                    + " | @Get(\"/a\")              | @Get(\"/b\") | @Get(\"/c\")             | first 1",
            "@Get(\"/b\")              | @Get(\"/a\") | @Get(\"/c\")"
                    + " | @Get(\"/a\")              | @Get(\"/b\") | @Get(\"/c\")             | first 1",
            "@Get(\"/0\")              | @Get(\"/x\") | @Get(\"/a\") @Get(\"/c\")"
                    + " | @Get(\"/0\") @Get(\"/a\") | @Get(\"/x\") | @Get(\"/c\")             | first 1"})
    void editOfOnlyAnnotationsIsUsed(String oldOne, String oldTwo, String oldOther,
                                        String one, String two, String other, String expected) throws Throwable {
        writeControllers(oldOne, oldTwo, oldOther);
        engine.initialize();

        writeControllers(one, two, other);
        engine.reload();

        assertEquals(expected, get("/a"), log::toString);
        assertTrue(log.stream().anyMatch(line -> line.startsWith("tier 2: ")), log::toString);
    }

    private void writeControllers(String one, String two, String other) throws IOException {
        String controller = """
                package web;
                import jolt.web.*;
                @Controller public final class %s {
                    %s public HttpResponse<byte[]> one() { return HttpResponse.text(200, "%s 1"); }
                    %s public HttpResponse<byte[]> two() { return HttpResponse.text(200, "%s 2"); }
                }
                """;
        write("web/First.java", controller.formatted("First", one, "first", two, "first"));
        write("web/Second.java", controller.formatted("Second", other, "second", "", "second"));
    }
}
