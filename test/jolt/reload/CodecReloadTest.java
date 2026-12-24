package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The converters of the module web contain records of the modules below it, one of which hides a package. */
class CodecReloadTest extends EngineTest {
    private static final String PRICE = """
            package money.internal;
            public record Price(int cents, Currency currency) {
                public enum Currency { EUR, BRL }
            }
            """;
    private static final String WEB = """
            package web;
            import java.util.*;
            import jolt.json.*;
            import jolt.web.*;
            @Controller
            public final class Web {
                private final JsonCodec<List<goods.Item>> items;
                private final JsonCodec<?> count;
                private final Clock clock;
                private int calls;
                public Web(JsonCodec<List<goods.Item>> items, Clock clock, JsonCodec<Integer> count) {
                    this.items = items;
                    this.clock = clock;
                    this.count = count;
                }
                @Get("/items") public HttpResponse<byte[]> items() {
                    return HttpResponse.text(200, ++calls + " " + clock.time() + " " + again("%s"));
                }
                private String again(String text) {
                    try {
                        return items.write(items.read(text));
                    } catch (JsonException mistake) {
                        return mistake.getMessage();
                    }
                }
                @Get("/count") public HttpResponse<byte[]> count() {
                    try {
                        return HttpResponse.text(200, "" + count.read("[1]"));
                    } catch (JsonException mistake) {
                        return HttpResponse.text(200, mistake.getMessage());
                    }
                }
                @jolt.api.Service public static class Clock { public int time() { return 12; } }
            }
            """;
    private static final String TEXT = "[{'name':'tea','price':{'cents':5,'currency':'EUR'}}]";

    private static String web(String text) { return WEB.replace("%s", text.replace("'", "\\\"")); }

    private void start() throws Throwable {
        write("money/module-info.java", "module money { requires jolt; exports money; }");
        write("money/Marker.java", "package money; public interface Marker { record Priced(money.internal.Price price) {} }");
        write("money/internal/Price.java", PRICE);
        write("goods/Item.java", "package goods; public record Item(String name, money.Marker.Priced price) {}");
        write("web/Web.java", web(TEXT.replace("{'cents':5,'currency':'EUR'}", "{'price':{'cents':5,'currency':'EUR'}}")));
        engine.initialize();
    }

    private static String items(int calls, String price) {
        return calls + " 12 [{\"name\":\"tea\",\"price\":{\"price\":" + price.replace('\'', '"') + "}}]";
    }

    @Test
    void changedMethodKeepsTheObjectsWithTheirCodecs() throws Throwable {
        start();
        assertEquals(items(1, "{'cents':5,'currency':'EUR'}"), get("/items"));

        write("web/Web.java", web(TEXT.replace("{'cents':5,'currency':'EUR'}", "{'price':{'cents':7,'currency':'BRL'}}")));
        engine.reload();

        assertEquals(items(2, "{'cents':7,'currency':'BRL'}"), get("/items"), log::toString);
    }

    @Test
    void changedRecordsBelowChangeTheConverters() throws Throwable {
        start();

        write("money/internal/Price.java", PRICE.replace("int cents", "Optional<Integer> cents, boolean net")
                .replace("public record", "import java.util.Optional;\npublic record"));
        engine.reload();
        assertEquals("1 12 line 1, column 60, [0].price.price: the member net is missing", get("/items"), log::toString);

        write("money/internal/Price.java", PRICE.replace("EUR, BRL", "BRL"));
        engine.reload();
        assertEquals("1 12 line 1, column 55, [0].price.price.currency: expected one of the allowed names", get("/items"));

        write("money/internal/Price.java", PRICE.replace("BRL }", "BRL, USD }"));
        write("web/Web.java", web(TEXT.replace("{'cents':5,'currency':'EUR'}", "{'price':{'cents':5,'currency':'USD'}}")));
        engine.reload();
        assertEquals(items(1, "{'cents':5,'currency':'USD'}"), get("/items"));
    }

    /** Only the generic signature of the constructor changes. */
    @Test
    void changedTypeArgumentChangesTheConverter() throws Throwable {
        start();
        assertEquals("line 1, column 1: expected a number", get("/count"));

        write("web/Web.java", web(TEXT).replace("JsonCodec<Integer> count", "JsonCodec<List<Integer>> count"));
        engine.reload();

        assertEquals("[1]", get("/count"), log::toString);
    }

    @Test
    void typeWithoutAJsonFormRejectsTheReload() throws Throwable {
        start();

        write("money/internal/Price.java", PRICE.replace("int cents", "float cents"));
        engine.reload();

        assertTrue(log.stream().anyMatch(line -> line.contains("web/Web.java:11: error: float, the type of the component cents of"
                + " money.internal.Price, cannot be converted from and to JSON: ")), log::toString);
        assertTrue(get("/items").startsWith("1 12 "), log::toString);
    }
}
