package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import jolt.json.JsonException;
import jolt.json.JsonWriteException;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import org.junit.jupiter.api.Test;

/** Calls that generated code makes for the routes of a controller. */
class GeneratedRoutesTest extends EngineTest {
    /** Records the types that it receives. Encodes its own name with the body, and decodes only an int. Rejects the body "wrong". */
    private static final String CODEC = """
            package web;
            import java.lang.reflect.Type;
            @jolt.api.Service public class %1$s implements jolt.web.BodyCodec {
                public String mediaType() { return "text/%1$s"; }
                public Object decode(byte[] body, String mediaType, Type type) {
                    Seen.decoded = type;
                    if (new String(body).equals("wrong")) throw new jolt.web.BodyDecodeException("secret");
                    return type == int.class ? (Object) Integer.valueOf(new String(body)) : null;
                }
                public byte[] encode(Object body, String mediaType, Type type) {
                    Seen.encoded = type;
                    return ("%1$s " + body).getBytes();
                }
            }
            """;

    @Test
    void everyKindOfRouteIsCalled() throws Throwable {
        writeCodecs();
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                @Controller @Consumes(In.class) @Produces(Out.class) public class Web {
                    @Get("/static") public static HttpResponse<byte[]> fixed() { return HttpResponse.text(200, "static"); }
                    @Post("/bytes") public HttpResponse<byte[]> bytes(@Body byte[] body) {
                        return HttpResponse.text(200, "bytes " + body.length);
                    }
                    @Post("/text") public HttpResponse<byte[]> text(@Body String body, HttpRequest request) {
                        return HttpResponse.text(200, body + " " + request.path());
                    }
                    @Post("/number") public HttpResponse<Integer> number(HttpRequest request, @Body int body) {
                        return HttpResponse.ok(body + 1);
                    }
                    @Get("/a\\"b\\\\c\\nd") public HttpResponse<byte[]> quoted() { return HttpResponse.text(200, "quoted"); }
                }
                """);
        engine.initialize();

        assertEquals("200 static", send("GET", "/static", "", Map.of()));
        assertEquals("200 bytes 3", send("POST", "/bytes", "abc", Map.of()));
        assertEquals("200 abc /text", send("POST", "/text", "abc", Map.of()));
        assertEquals("200 quoted", send("GET", "/a\"b\\c\nd", "", Map.of()));
        Map<String, List<String>> number = Map.of("Content-Type", List.of("text/In"));
        assertEquals("200 Out 42", send("POST", "/number", "41", number));
        assertEquals("400 bad request\n", send("POST", "/number", "wrong", number));
        assertEquals("415 unsupported media type\n", send("POST", "/number", "41", Map.of()));
        assertEquals("406 not acceptable\n", send("POST", "/number", "41", Map.of("Accept", List.of("text/In"))));
    }

    @Test
    void pathValuesOfEveryTypeArePassedInTheirPlaces() throws Throwable {
        writeCodecs();
        write("base/Level.java", "package base; public enum Level { LOW, HIGH }");
        write("web/Web.java", """
                package web;
                import java.net.URI;
                import java.time.Duration;
                import java.util.*;
                import jolt.web.*;
                @Controller @Consumes(In.class) public class Web {
                    @Post("/{text}/{flag}/{small}/{large}/{ratio}/{wait}/{uri}/{id}/{level}/{unused}")
                    public HttpResponse<byte[]> all(HttpRequest request, @PathValue("level") base.Level level,
                            @PathValue("text") String text, @PathValue("flag") boolean flag, @PathValue("small") int small,
                            @Body int body, @PathValue("large") long large, @PathValue("ratio") double ratio,
                            @PathValue("wait") Duration wait, @PathValue("uri") URI uri, @PathValue("id") UUID id) {
                        return HttpResponse.text(200, String.join(" ", request.method(), level.name(), text, "" + flag,
                                "" + small, "" + body, "" + large, "" + ratio, "" + wait, "" + uri, "" + id));
                    }
                    @Get("/users/{id}") @Get("/{kind}/of/{id}") @Produces(Out.class)
                    public static HttpResponse<Long> user(@PathValue("id") long id) { return HttpResponse.ok(id); }
                    @Get("/{kind}/{name}") public HttpResponse<byte[]> any() { return HttpResponse.text(200, "any"); }
                }
                """);
        engine.initialize();

        String id = "0000000a-000b-000c-000d-00000000000e";
        assertEquals("200 POST HIGH  a/b  true -1 41 3000000000 0.5 PT1M http://a/b " + id,
                send("POST", "/%20a%2Fb%20/true/%20-1/3000000000/0.5/PT1M/http:%2F%2Fa%2Fb/" + id + "/HIGH/x", "41",
                        Map.of("Content-Type", List.of("text/In"))));
        assertEquals("200 Out 42", send("GET", "/users/42", "", Map.of()));
        assertEquals("200 Out 42", send("GET", "/7/of/42", "", Map.of()));
        assertEquals("404 not found\n", send("GET", "/users/x", "", Map.of("Accept", List.of("text/In"))));
    }

    @Test
    void queryValuesAreConvertedByTheTypeOfTheirParameter() throws Throwable {
        write("base/Level.java", "package base; public enum Level { LOW, HIGH }");
        StringBuilder controller = new StringBuilder("package web;\nimport java.util.*;\nimport jolt.api.*;\nimport jolt.web.*;\n"
                + "@Controller public class Web {\n");
        Map.of("text", "String", "maybeText", "Optional<String>", "texts", "List<String>", "number", "int",
                "numberOr7", "@Default(\"7\") int", "maybeNumber", "Optional<Integer>", "numbers", "List<Integer>",
                "level", "@Default(\"LOW\") base.Level", "levels", "List<base.Level>").forEach((name, type) -> controller.append("""
                    @Get("/%1$s") public HttpResponse<byte[]> %1$s(@QueryValue("a") %2$s a) {
                        return HttpResponse.text(200, "" + a);
                    }
                """.formatted(name, type)));
        write("web/Web.java", controller.append("}\n").toString());
        engine.initialize();

        String missing = "400 the query parameter a is missing\n";
        String invalid = "400 the query parameter a is not valid\n";
        assertAnswers("text", missing, Map.of(List.of(""), "200 ", List.of(" b ", "c"), "200  b "));
        assertAnswers("maybeText", "200 Optional.empty", Map.of(List.of(""), "200 Optional[]", List.of("b"), "200 Optional[b]"));
        assertAnswers("texts", "200 []", Map.of(List.of("", "b,c"), "200 [, b,c]"));
        assertAnswers("number", missing, Map.of(List.of(" 2 ", "x"), "200 2", List.of("", "2"), missing, List.of(" "), missing,
                List.of("x"), invalid));
        assertAnswers("numberOr7", "200 7", Map.of(List.of("2"), "200 2", List.of(""), "200 7", List.of("x"), invalid));
        assertAnswers("maybeNumber", "200 Optional.empty", Map.of(List.of("2"), "200 Optional[2]",
                List.of("", "2"), "200 Optional.empty", List.of("x"), invalid));
        assertAnswers("numbers", "200 []", Map.of(List.of("2", "", " 1 "), "200 [2, 1]", List.of("2", "x"), invalid,
                List.of("1,2"), invalid));
        assertAnswers("level", "200 LOW", Map.of(List.of("HIGH"), "200 HIGH", List.of("high"), invalid));
        assertAnswers("levels", "200 []", Map.of(List.of("HIGH", "LOW"), "200 [HIGH, LOW]"));
        assertEquals(missing, send("GET", "/text", "", Map.of("A", List.of("b")), Map.of()));
    }

    private void assertAnswers(String route, String withoutValues, Map<List<String>, String> answers) throws Throwable {
        assertEquals(withoutValues, send("GET", "/" + route, "", Map.of()), route);
        for (Map.Entry<List<String>, String> answer : answers.entrySet()) {
            Map<String, List<String>> query = Map.of("a", answer.getKey());
            assertEquals(answer.getValue(), send("GET", "/" + route, "", query, Map.of()), route + query);
        }
    }

    @Test
    void headerAndCookieValuesAreConvertedByTheTypeOfTheirParameter() throws Throwable {
        write("web/Web.java", """
                package web;
                import java.util.Optional;
                import jolt.api.Default;
                import jolt.web.*;
                @Controller public class Web {
                    @Get("/tenant") public HttpResponse<byte[]> tenant(@HeaderValue("X-Tenant") String tenant) { return text(tenant); }
                    @Get("/count") public HttpResponse<byte[]> count(@HeaderValue("X-Count") @Default("7") int count) { return text(count); }
                    @Get("/theme") public HttpResponse<byte[]> theme(@CookieValue("theme") Optional<String> theme) { return text(theme); }
                    @Get("/size") public HttpResponse<byte[]> size(@CookieValue("size") int size) { return text(size); }
                    @Get("/maybe") public HttpResponse<byte[]> maybe(@CookieValue("size") Optional<Integer> size) { return text(size); }
                    private static HttpResponse<byte[]> text(Object value) { return HttpResponse.text(200, "" + value); }
                }
                """);
        engine.initialize();

        assertEquals("400 the header X-Tenant is missing\n", send("GET", "/tenant", "", Map.of()));
        assertEquals("200 a", send("GET", "/tenant", "", Map.of("x-tenant", List.of("a", "b"))));
        assertEquals("200 ", send("GET", "/tenant", "", Map.of("X-Tenant", List.of(""))));
        assertEquals("200 7", send("GET", "/count", "", Map.of()));
        assertEquals("200 1", send("GET", "/count", "", Map.of("X-Count", List.of("1"))));
        assertEquals("400 the header X-Count is not valid\n", send("GET", "/count", "", Map.of("X-Count", List.of(""))));

        assertEquals("200 Optional.empty", send("GET", "/theme", "", cookies("Theme=a; theme")));
        assertEquals("200 Optional[]", send("GET", "/theme", "", cookies("theme=")));
        assertEquals("200 Optional[\"a=%20\"]", send("GET", "/theme", "", cookies("size=1", "x;\ttheme = \"a=%20\" ;theme=b", "theme=c")));
        assertEquals("400 the cookie size is missing\n", send("GET", "/size", "", Map.of()));
        assertEquals("400 the cookie size is not valid\n", send("GET", "/size", "", cookies("size=")));
        assertEquals("400 the cookie size is not valid\n", send("GET", "/maybe", "", cookies("size=x")));
    }

    private static Map<String, List<String>> cookies(String... headers) { return Map.of("Cookie", List.of(headers)); }

    @Test
    void severalValuesArePassedInTheirPlacesOrTheFirstMistakeIsAnswered() throws Throwable {
        writeCodecs();
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                @Controller @Consumes(In.class) @Produces(Out.class) public class Web {
                    @Post("/{id}") public HttpResponse<String> all(@Body int body, @HeaderValue("b") int b, @QueryValue("a") int a,
                            @PathValue("id") int id) {
                        throw new IllegalStateException("called");
                    }
                    @Get("/{id}") public HttpResponse<byte[]> places(@QueryValue("b") int b, @PathValue("id") int id,
                            @QueryValue("a") int a) {
                        return HttpResponse.text(200, b + " " + id + " " + a);
                    }
                }
                """);
        engine.initialize();

        assertEquals("200 1 2 3", send("GET", "/2", "", Map.of("a", List.of("3"), "b", List.of("1")), Map.of()));
        Map<String, List<String>> unacceptable = Map.of("Accept", List.of("text/In"));
        assertEquals("404 not found\n", send("POST", "/x", "", Map.of(), unacceptable));
        assertEquals("400 the header b is missing\n", send("POST", "/1", "", Map.of("a", List.of("x")), unacceptable));
        Map<String, List<String>> withB = Map.of("Accept", List.of("text/In"), "b", List.of("1"));
        assertEquals("400 the query parameter a is not valid\n", send("POST", "/1", "", Map.of("a", List.of("x")), withB));
        assertEquals("406 not acceptable\n", send("POST", "/1", "", Map.of("a", List.of("1")), withB));
    }

    /** The compiler adds a method with the erased parameter, to which it copies the annotations. */
    @Test
    void routeCanImplementAMethodOfAGenericInterface() throws Throwable {
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                interface Handler<T> { HttpResponse<byte[]> handle(T body); }
                @Controller public class Web implements Handler<String> {
                    @Post("/") public HttpResponse<byte[]> handle(@Body String body) { return HttpResponse.text(200, body); }
                }
                """);
        engine.initialize();

        assertEquals("200 text", send("POST", "/", "text", Map.of()));
    }

    /** The compiler writes the types of the fields, and reflection reads them, independently of generated code. */
    @Test
    void codecsReceiveTheDeclaredTypes() throws Throwable {
        writeCodecs();
        write("web/Outer.java", "package web; public class Outer<T> { public class Inner {} }");
        StringBuilder controller = new StringBuilder("""
                package web;
                import java.util.*;
                import jolt.web.*;
                @Controller @Consumes(In.class) @Produces(Out.class) public class Web {
                    public record User(String name) {}
                """);
        List<String> types = List.of("User", "List<User>", "Map.Entry<String, List<Integer>>", "List<String>[]",
                "List<? extends User>", "Outer<String>.Inner", "Outer<String>.Inner[]", "int[]");
        for (int index = 0; index < types.size(); index++)
            controller.append("""
                        public %2$s field%1$d;
                        @Post("/%1$d") public HttpResponse<%2$s> route%1$d(@Body %2$s body) { return HttpResponse.ok(body); }
                        @Get("/%1$d") public HttpResponse<byte[]> check%1$d() throws Exception {
                            java.lang.reflect.Type type = Web.class.getField("field%1$d").getGenericType();
                            return HttpResponse.text(200, type.equals(Seen.decoded) + " " + type.equals(Seen.encoded));
                        }
                    """.formatted(index, types.get(index)));
        write("web/Web.java", controller.append("}\n").toString());
        engine.initialize();

        for (int index = 0; index < types.size(); index++) {
            assertEquals("200 Out null", send("POST", "/" + index, "", Map.of("Content-Type", List.of("text/In"))));
            assertEquals("200 true true", send("GET", "/" + index, "", Map.of()), types.get(index));
        }
    }

    private static final Map<String, List<String>> JSON = Map.of("Content-Type", List.of("application/json"));

    /** Each route returns the body that it receives, or a value made from it. */
    @Test
    void typedBodiesAreJsonWithoutACodecOfTheApplication() throws Throwable {
        write("base/Item.java", "package base; public record Item(String name, java.util.Optional<Level> level) { public enum Level { LOW } }");
        write("web/Web.java", """
                package web;
                import base.Item;
                import java.util.*;
                import jolt.json.JsonValue;
                import jolt.web.*;
                @Controller public class Web {
                    @Post("/items") public HttpResponse<List<Item>> items(@Body List<Item> body) {
                        return HttpResponse.ok(body.reversed()).status(201).header("X-Size", "" + body.size())
                                .header("Content-Type", "text/plain");
                    }
                    @Post("/level") public static HttpResponse<Item.Level> level(@Body Item body) { return HttpResponse.ok(body.level().get()); }
                    @Post("/sum/{a}") public HttpResponse<Long> sum(@PathValue("a") long a, @Body long body, @QueryValue("b") int b) {
                        return HttpResponse.ok(a + body + b);
                    }
                    @Post("/half") public HttpResponse<Double> half(@Body Integer body) { return HttpResponse.ok(body / 2.0); }
                    @Post("/not") public HttpResponse<Boolean> not(@Body boolean body) { return HttpResponse.ok(!body); }
                    @Post("/value") public HttpResponse<JsonValue> value(@Body JsonValue body) { return HttpResponse.ok(body); }
                    @Post("/text") public HttpResponse<Map<String, String>> text(@Body String body) {
                        return HttpResponse.ok(Map.of("text", body));
                    }
                }
                """);
        engine.initialize();

        HttpResponse<byte[]> items = answer("POST", "/items", "[{\"name\":\"a\",\"level\":\"LOW\"}, {\"name\":\"é\"}]", Map.of(), JSON);
        assertEquals("201 [{\"name\":\"é\"},{\"name\":\"a\",\"level\":\"LOW\"}]", describe(items));
        assertEquals(List.of("application/json; charset=utf-8"), items.headers().all("Content-Type"));
        assertEquals(List.of("2"), items.headers().all("X-Size"));
        assertEquals("200 \"LOW\"", send("POST", "/level", "{\"level\":\"LOW\",\"name\":\"a\"}", JSON));
        assertEquals("200 3000000003", send("POST", "/sum/1", "3000000000", Map.of("b", List.of("2")), JSON));
        assertEquals("200 1.5", send("POST", "/half", "3", JSON));
        assertEquals("200 false", send("POST", "/not", "true", JSON));
        assertEquals("200 null", send("POST", "/value", " null ", JSON));
        assertEquals("200 {\"text\":\"1 \\\"\"}", send("POST", "/text", "1 \"", Map.of()));
    }

    @Test
    void jsonNeedsItsMediaTypeAndAcceptance() throws Throwable {
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                @Controller public class Web {
                    private int calls;
                    @Post("/") public HttpResponse<Integer> next(@Body int body) { calls++; return HttpResponse.ok(body + 1); }
                    @Get("/calls") public HttpResponse<Integer> calls() { return HttpResponse.ok(calls); }
                }
                """);
        engine.initialize();

        for (String type : List.of("application/json", " Application/JSON ;charset=x"))
            assertEquals("200 2", send("POST", "/", "1", Map.of("Content-Type", List.of(type))), type);
        for (String type : List.of("", "text/json", "application/jsonx", "application/problem+json", "application/json, text/json"))
            assertEquals("415 unsupported media type\n", send("POST", "/", "no JSON", Map.of("Content-Type", List.of(type))), type);
        assertEquals("415 unsupported media type\n", send("POST", "/", "1", Map.of()));

        assertEquals("400 line 1, column 1: expected a number\n", send("POST", "/", "\"secret\"", JSON));
        assertEquals("406 not acceptable\n", send("POST", "/", "no JSON",
                Map.of("Content-Type", List.of("application/json"), "Accept", List.of("text/*"))));
        assertEquals("200 2", send("GET", "/calls", "", Map.of("Accept", List.of("application/*;q=0.1"))));
    }

    /** Both sides are independent, and a method can have another codec than its class. */
    @Test
    void codecOfTheApplicationReplacesJsonOnItsSide() throws Throwable {
        writeCodecs();
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                @Controller @Consumes(In.class) public class Web {
                    @Post("/in") public HttpResponse<Integer> in(@Body int body) { return HttpResponse.ok(body + 1); }
                    @Post("/own") @Consumes(Out.class) public HttpResponse<Boolean> own(@Body Integer body) { return HttpResponse.ok(body == null); }
                    @Controller public static class Other {
                        @Post("/out") @Produces(Out.class) public HttpResponse<Integer> out(@Body int body) { return HttpResponse.ok(body + 1); }
                    }
                }
                """);
        engine.initialize();

        Map<String, List<String>> in = Map.of("Content-Type", List.of("text/In"));
        assertEquals("200 2", send("POST", "/in", "1", in));
        assertEquals("415 unsupported media type\n", send("POST", "/in", "1", JSON));
        assertEquals("200 true", send("POST", "/own", "1", Map.of("Content-Type", List.of("text/Out"))));
        assertEquals("200 Out 2", send("POST", "/out", "1", JSON));
    }

    @Test
    void failureOfTheApplicationIsNoMistakeOfTheClient() throws Throwable {
        write("web/Web.java", """
                package web;
                import jolt.web.*;
                @Controller public class Web {
                    public record Item(String name) {}
                    @Post("/read") public HttpResponse<Item> read(@Body Item body) {
                        jolt.json.Json.parse("secret");
                        return null;
                    }
                    @Get("/write") public HttpResponse<Item> write() { return HttpResponse.ok(new Item(null)); }
                }
                """);
        engine.initialize();

        assertThrows(JsonException.class, () -> send("POST", "/read", "{\"name\":\"a\"}", JSON));
        assertThrows(JsonWriteException.class, () -> send("GET", "/write", "", Map.of()));
    }

    @Test
    void bodyCanOnlyBeMissingWithAStatusThatNeedsNone() throws Throwable {
        write("web/Web.java", """
                package web;
                import java.util.List;
                import jolt.web.*;
                @Controller public class Web {
                    @Get("/{status}") public HttpResponse<List<Integer>> empty(@PathValue("status") int status) {
                        return HttpResponse.<List<Integer>>status(status, null).header("X-Route", "called");
                    }
                }
                """);
        engine.initialize();

        for (int status : new int[] {204, 205, 300, 304, 404, 500}) {
            HttpResponse<byte[]> response = answer("GET", "/" + status, "", Map.of(), Map.of());
            assertEquals(status + " ", describe(response));
            assertEquals(List.of(), response.headers().all("Content-Type"));
            assertEquals(List.of("called"), response.headers().all("X-Route"));
        }
        for (int status : new int[] {100, 200, 203, 206, 299})
            assertEquals("a route returned no body with the status " + status,
                    assertThrows(IllegalStateException.class, () -> send("GET", "/" + status, "", Map.of())).getMessage());
    }

    private void writeCodecs() throws Exception {
        write("web/In.java", CODEC.formatted("In"));
        write("web/Out.java", CODEC.formatted("Out"));
        write("web/Seen.java", "package web; class Seen { static java.lang.reflect.Type decoded, encoded; }");
    }

    private String send(String method, String path, String body, Map<String, List<String>> headers) throws Throwable {
        return send(method, path, body, Map.of(), headers);
    }

    private String send(String method, String path, String body, Map<String, List<String>> query,
                        Map<String, List<String>> headers) throws Throwable {
        return describe(answer(method, path, body, query, headers));
    }

    private HttpResponse<byte[]> answer(String method, String path, String body, Map<String, List<String>> query,
                                        Map<String, List<String>> headers) throws Throwable {
        HttpRequest request = new HttpRequest(method, path, query, HttpHeaders.copyOf(headers),
                body.getBytes(StandardCharsets.UTF_8));
        return engine.use(router -> router.dispatch(request));
    }

    private static String describe(HttpResponse<byte[]> response) {
        return response.status() + " " + new String(response.body(), StandardCharsets.UTF_8);
    }
}
