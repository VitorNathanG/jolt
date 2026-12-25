package jolt.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import jolt.source.ModuleFiles;
import jolt.source.SourceFile;
import jolt.source.SourceModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Services, controllers and routes that Java accepts, but Jolt does not. */
class InvalidObjectsAndRoutesTest {
    private static final String CODEC = """
            @Service public static class Codec implements BodyCodec {
                public String mediaType() { return "text/plain"; }
                public Object decode(byte[] body, String mediaType, java.lang.reflect.Type type) { return null; }
                public byte[] encode(Object body, String mediaType, java.lang.reflect.Type type) { return null; }
            }
            public static abstract class AbstractCodec extends Codec {}
            private static class HiddenCodec extends Codec {}
            """;

    @TempDir
    private Path directory;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "@Service public record Bean() {}         | Jolt beans must be concrete classes",
            "@Service public enum Bean { ONE }        | Jolt beans must be concrete classes",
            "@Service public interface Bean {}        | Jolt beans must be concrete classes",
            "@Service public static abstract class Bean {} | Jolt beans must be public, concrete classes",
            "@Service protected static class Bean {}  | Jolt beans must be public, concrete classes",
            "@Service public static class Bean { public Bean() {} public Bean(Runnable task) {} }"
                    + " | Jolt beans must declare exactly one constructor",
            "@Service public static class Bean { Bean() {} } | the Jolt bean constructor must be public"})
    void invalidObjectIsOneError(String declaration, String reason) throws URISyntaxException {
        assertOneError("public class Web {\n" + declaration + "\n}", 5, reason);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "@Get(\"/\") HttpResponse<byte[]> get() { return null; }        | route methods must be public",
            "@Get(\"/\") public String get() { return null; }               | route methods must return HttpResponse<T>",
            "@Get(\"/\") public HttpResponse get() { return null; }         | route methods must declare the HttpResponse body type",
            "@Get(\"/\") @Produces(Codec.class) public HttpResponse<?> get() { return null; }"
                    + " | the top-level HttpResponse body type must not be a wildcard",
            "@Get(\"/\") @Produces(Codec.class) public <T> HttpResponse<T> get() { return null; }"
                    + " | HttpResponse body types must not contain unresolved type variables",
            "@Get(\"/\") @Produces(Codec.class) public HttpResponse<java.util.List<? extends Hidden[]>> get() { return null; }"
                    + " | HttpResponse body types must be accessible from the generated classes in the package web",
            "@Get(\"/\") public HttpResponse<String> get() { return null; } | an HttpResponse<String> needs @Produces: without a BodyCodec, use HttpResponse<byte[]> with HttpResponse.text",
            "@Get(\"/\") public HttpResponse<Void> get() { return null; }"
                    + " | an HttpResponse<Void> needs @Produces: without a BodyCodec, use HttpResponse<byte[]>",
            "@Get(\"/\") public HttpResponse<Secret> get() { return null; } | web.Web$Secret cannot be converted from and to JSON:"
                    + " it must be accessible from the generated classes in the package web, or @Produces must name a BodyCodec",
            "@Get(\"path\") public HttpResponse<byte[]> get() { return null; } | route path must start with '/'",
            "@Post(\"/\") public HttpResponse<byte[]> post(HttpRequest a, HttpRequest b) { return null; }"
                    + " | route methods accept only one HttpRequest",
            "@Post(\"/\") public HttpResponse<byte[]> post(@Body String a, @Body String b) { return null; }"
                    + " | route methods accept only one @Body parameter",
            "@Post(\"/\") public HttpResponse<byte[]> post(@Body HttpRequest a) { return null; }"
                    + " | an HttpRequest must not have @Body",
            "@Post(\"/\") public HttpResponse<byte[]> post(String a) { return null; }"
                    + " | a route parameter must be an HttpRequest, or have exactly one of @Body, @PathValue, @QueryValue, @HeaderValue and @CookieValue",
            "@Post(\"/{a}\") public HttpResponse<byte[]> post(@Body @PathValue(\"a\") String a) { return null; }"
                    + " | a route parameter must be an HttpRequest, or have exactly one of @Body, @PathValue, @QueryValue, @HeaderValue and @CookieValue",
            "@Get(\"/{a}\") public HttpResponse<byte[]> get(@PathValue(\"a\") HttpRequest a) { return null; }"
                    + " | an HttpRequest must not have @PathValue",
            "@Get(\"/{a}\") public HttpResponse<byte[]> get(@PathValue(\"a\") java.nio.file.Path a) { return null; }"
                    + " | a path value must be a String, boolean, int, long, double, Duration, URI, UUID or enum",
            "@Get(\"/{a}\") public HttpResponse<byte[]> get(@PathValue(\"a\") java.util.List<String> a) { return null; }"
                    + " | a path value must be a String, boolean, int, long, double, Duration, URI, UUID or enum",
            "@Get(\"/{a}\") public HttpResponse<byte[]> get(@PathValue(\"a\") Secret a) { return null; }"
                    + " | the enum of a path value must be accessible from the generated classes in the package web",
            "@Get(\"/{a}\") @Get(\"/b\") @Post(\"/b\") public HttpResponse<byte[]> get(@PathValue(\"a\") String a) { return null; }"
                    + " | the path /b has no parameter named a",
            "@Get(\"/\") public HttpResponse<byte[]> get(@QueryValue(\"\") String a) { return null; }"
                    + " | the name of a query value must not be empty",
            "@Get(\"/\") public HttpResponse<byte[]> get(@QueryValue(\"a\") java.nio.file.Path a) { return null; }"
                    + " | a query value must be a String, boolean, int, long, double, Duration, URI, UUID or enum, or a List or Optional of one of these",
            "@Get(\"/\") public HttpResponse<byte[]> get(@QueryValue(\"a\") Secret a) { return null; }"
                    + " | the enum of a query value must be accessible from the generated classes in the package web",
            "@Get(\"/\") public HttpResponse<byte[]> get(@QueryValue(\"a\") @Default(\"x\") int a) { return null; }"
                    + " | the default of the query parameter a is not a valid int",
            "@Get(\"/\") public HttpResponse<byte[]> get(@QueryValue(\"a\") @Default(\"x\") java.util.List<String> a) { return null; }"
                    + " | a List of query values cannot have a default",
            "@Get(\"/\") public HttpResponse<byte[]> get(@QueryValue(\"a\") @Default(\"x\") java.util.Optional<String> a) { return null; }"
                    + " | an Optional cannot have a default",
            "@Get(\"/{a}\") public HttpResponse<byte[]> get(@PathValue(\"a\") @Default(\"x\") String a) { return null; }"
                    + " | a path value cannot have a default",
            "@Get(\"/\") public HttpResponse<byte[]> get(@Default(\"x\") HttpRequest a) { return null; }"
                    + " | @Default needs a record with @Config or a query, header or cookie value of a route",
            "@Get(\"/\") public HttpResponse<byte[]> get(@Body @Default(\"x\") String a) { return null; }"
                    + " | @Default needs a record with @Config or a query, header or cookie value of a route",
            "public void run(@Default(\"x\") String a) {} | @Default needs a record with @Config or a query, header or cookie value of a route",
            "public Web(@Default(\"x\") Codec a) {} | @Default needs a record with @Config or a query, header or cookie value of a route",
            "@Get(\"/\") public HttpResponse<byte[]> get(@HeaderValue(\"X Tenant\") String a) { return null; }"
                    + " | \"X Tenant\" is not a valid header name",
            "@Get(\"/\") public HttpResponse<byte[]> get(@CookieValue(\"\") String a) { return null; }"
                    + " | \"\" is not a valid cookie name",
            "@Get(\"/\") public HttpResponse<byte[]> get(@HeaderValue(\"a\") java.util.List<String> a) { return null; }"
                    + " | a header value must be a String, boolean, int, long, double, Duration, URI, UUID or enum, or an Optional of one of these",
            "@Get(\"/\") public HttpResponse<byte[]> get(@CookieValue(\"a\") @Default(\"x\") int a) { return null; }"
                    + " | the default of the cookie a is not a valid int",
            "@Get(\"/{a}/{a}\") public HttpResponse<byte[]> get() { return null; }"
                    + " | the path /{a}/{a} has several parameters named a",
            "@Post(\"/\") public HttpResponse<byte[]> post(@Body short a) { return null; }"
                    + " | short cannot be converted from and to JSON: possible are records, enums, String, boolean, int, long, double, BigDecimal,"
                    + " UUID, URI, Duration, Instant, LocalDate, JsonValue, List<X>, Map<String, X>, and Optional<X> for a component,"
                    + " or @Consumes must name a BodyCodec",
            "@Post(\"/\") @Consumes(Codec.class) public <T> HttpResponse<byte[]> post(@Body T a) { return null; }"
                    + " | @Body types must not contain unresolved type variables",
            "@Post(\"/\") @Consumes(Codec.class) public HttpResponse<byte[]> post(@Body Hidden a) { return null; }"
                    + " | @Body types must be accessible from the generated classes in the package web",
            "@Get(\"/\") @Produces(AbstractCodec.class) public HttpResponse<String> get() { return null; }"
                    + " | format codec must be a concrete BodyCodec class",
            "@Post(\"/\") @Consumes(HiddenCodec.class) public HttpResponse<byte[]> post(@Body int a) { return null; }"
                    + " | format codec must be accessible from the generated classes in the package web"})
    void invalidRouteIsOneError(String method, String reason) throws URISyntaxException {
        assertOneError("@Controller\npublic class Web {\n" + method + "\nprivate static class Hidden {}\nprivate enum Secret {}\n" + CODEC + "}",
                6, reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/{a", "/a}", "/{a}x", "/{}", "/{a-b}", "/{a}{b}"})
    void invalidPathParameterIsOneError(String path) throws URISyntaxException {
        assertOneError("@Controller\npublic class Web {\n@Get(\"" + path + "\")"
                + " public HttpResponse<byte[]> get(@PathValue(\"a\") String a) { return null; }\n}", 6,
                "the path " + path + " has an invalid parameter: it must be a whole segment with the form {name},"
                        + " whose name is a Java identifier");
    }

    @Test
    void routesThatDifferOnlyInNamesAreDuplicates() throws URISyntaxException {
        assertOneError("""
                @Controller
                public class Web {
                    @Get("/{a}") public HttpResponse<byte[]> get() { return null; }
                    @Controller public static class Nested {
                        @Get("/{class}") public HttpResponse<byte[]> get() { return null; }
                    }
                }
                """, 7, "duplicate route GET /{class} in web.Web.Nested, which matches the same requests as /{a} in web.Web");
    }

    @Test
    void duplicateRouteIsAnErrorAtTheClass() throws URISyntaxException {
        assertOneError("""
                @Controller
                public class Web {
                    @Get("/") @Get("/") public HttpResponse<byte[]> get() { return null; }
                }
                """, 5, "duplicate route GET / in web.Web and web.Web");
    }

    @Test
    void allErrorsAreReportedAtTheNames() throws URISyntaxException {
        List<String> errors = compile("""
                @Controller public class Web {
                    @Get("/") public HttpResponse<byte[]> get() { return null; }
                    // get(
                    @Get("/{id}") /* get */
                    public HttpResponse<byte[]>
                            get(@Deprecated String
                                    id) { return null; }
                    @Get("/x") public String get(HttpRequest request) { return null; }
                    @Service
                    public static class Bean { public Bean() {} public Bean(int size) {} }
                }
                """).errors();

        String file = "compile error [web] " + directory.resolve("web/Web.java");
        assertEquals(List.of(
                file + ":13: error: Jolt beans must declare exactly one constructor\n"
                        + "    public static class Bean { public Bean() {} public Bean(int size) {} }\n"
                        + " ".repeat(18) + "^",
                file + ":10: error: a route parameter must be an HttpRequest, or have exactly one of @Body, @PathValue, @QueryValue, @HeaderValue and @CookieValue\n"
                        + "                    id) { return null; }\n"
                        + " ".repeat(20) + "^",
                file + ":11: error: route methods must return HttpResponse<T>\n"
                        + "    @Get(\"/x\") public String get(HttpRequest request) { return null; }\n"
                        + " ".repeat(29) + "^"), errors);
    }

    @Test
    void everyWrongPathAndParameterIsAnError() throws URISyntaxException {
        List<String> errors = compile("@Controller public class Web {\n@Get(\"a\") @Get(\"b\")"
                + " public HttpResponse<byte[]> get(int size, @Body HttpRequest request) { return null; }\n}").errors();

        assertEquals(4, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("Web.java:5: error: route path must start with '/'"), errors::toString);
        assertEquals(errors.getFirst(), errors.get(1));
        assertTrue(errors.get(2).contains("a route parameter must be"), errors::toString);
        assertTrue(errors.get(3).contains("an HttpRequest must not have @Body"), errors::toString);
    }

    /** The compiler copies the annotation of the component to the method that it adds. */
    @Test
    void errorAtAnImplicitMethodIsAtItsClass() throws URISyntaxException {
        assertOneError("public class Web {\nrecord Row(\n@Get(\"/\") String path) {}\n}", 5,
                "route methods must belong to a @Controller");
    }

    @Test
    void moreThanAHundredErrorsAreReported() throws URISyntaxException {
        StringBuilder source = new StringBuilder("@Controller public class Web {\n");
        for (int index = 0; index <= 100; index++)
            source.append("@Get(\"/").append(index).append("\") public String get").append(index).append("() { return null; }\n");

        List<String> errors = compile(source.append("}").toString()).errors();

        assertEquals(101, errors.size());
        assertTrue(errors.getLast().contains("Web.java:105: error: route methods must return"), errors.getLast());
    }

    /** The service is a member of a member of a local class. */
    @Test
    void annotationsInMethodBodiesAreIgnored() throws URISyntaxException {
        ModuleCompiler.CompilationResult result = compile("""
                public class Web {
                    void run() {
                        class Local {
                            public static class Member {
                                @Service public static class Bean { public Bean(int size) {} }
                                @Get("/") public String get() { return null; }
                            }
                        }
                    }
                }
                """);

        assertEquals(List.of(), result.errors());
        assertEquals(List.of(), result.model().orElseThrow().objects());
    }

    private void assertOneError(String declaration, int line, String reason) throws URISyntaxException {
        List<String> errors = compile(declaration).errors();

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("Web.java:" + line + ": error: " + reason), errors::toString);
    }

    private ModuleCompiler.CompilationResult compile(String declaration) throws URISyntaxException {
        Path framework = Path.of(ModuleCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String source = "package web;\nimport jolt.api.*;\nimport jolt.web.*;\n" + declaration;
        SourceModule module = ModuleFiles.module("web",
                List.of(new SourceFile(directory.resolve("web/Web.java"), source)), Set.of());
        return ModuleCompiler.forDevelopment(framework, List.of()).compile(module, directory.resolve("out"), List.of());
    }
}
