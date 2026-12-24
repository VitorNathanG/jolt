package jolt.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import jolt.spi.ApplicationObjects;
import jolt.spi.Setting;
import jolt.spi.Setting.Basic;
import jolt.spi.Setting.Shape;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.spi.RequestValue;
import jolt.web.spi.RequestValue.Source;
import jolt.web.spi.RoutePath;
import jolt.web.spi.RouteRegistry;
import jolt.web.spi.RouteSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Selects routes, each of which answers with itself and the texts of its path parameters. */
class RouterTest {
    /** The routes of one module. */
    private record Routes(String module, List<String> routes) implements RouteSource {
        @Override
        public void register(RouteRegistry registry) {
            for (String route : routes) {
                String[] parts = route.split(" ", 2);
                RequestValue[] values = RoutePath.of(parts[1]).parameters().stream()
                        .map(name -> new RequestValue(Source.PATH, Setting.of(name, Basic.STRING, Shape.ONE, null)))
                        .toArray(RequestValue[]::new);
                registry.route(parts[0], parts[1], values,
                        (_, _, arguments) -> HttpResponse.text(200, route + " " + Arrays.toString(arguments)));
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "GET /users/{id}, GET /users/me            | GET /users/me       | GET /users/me []",
            "GET /users/{id}, GET /users/me            | GET /users/42       | GET /users/{id} [42]",
            "GET /a/{x}/c, GET /{x}/b/d                | GET /a/b/d          | GET /{x}/b/d [a]",
            "GET /a/{x}/{y}, GET /{x}/b/c              | GET /a/b/c          | GET /a/{x}/{y} [b, c]",
            "GET /users/me, DELETE /users/{id}         | DELETE /users/me    | DELETE /users/{id} [me]",
            "GET /users/{id}, GET /users/{user}/orders | GET /users/1/orders | GET /users/{user}/orders [1]",
            "GET /users/{id}, POST /users/{name}       | HEAD /users/1       | GET /users/{id} [1]",
            "GET /a b                                  | GET /a%20b          | GET /a b []",
            "GET /a/b, GET /{x}                        | GET /a%2Fb          | GET /{x} [a/b]",
            "GET /users/{id}/, GET /users/{id}         | GET /users/42/      | GET /users/{id}/ [42]",
            "GET /{x}                                  | GET /               | 404",
            "GET /users/{id}, GET /users               | GET /users/         | 404",
            "GET /users/{id}                           | GET /users/42/      | 404",
            "GET /users/me, DELETE /users/{id}         | POST /users/me      | 405 GET, HEAD, DELETE"})
    void routeIsSelectedInEveryOrderOfDeclaration(String routes, String request, String expected) throws Throwable {
        List<String> declared = List.of(routes.split(", "));

        assertEquals(expected, answer(new Routes("web", declared), request));
        assertEquals(expected, answer(new Routes("web", declared.reversed()), request));
    }

    @Test
    void routesOfTwoModulesThatDifferOnlyInNamesAreDuplicates() {
        assertEquals("duplicate route GET /users/{name} in two, which matches the same requests as /users/{id} in one",
                assertThrows(IllegalStateException.class, () -> Router.of(objects(new Routes("one", List.of("GET /users/{id}")),
                        new Routes("two", List.of("GET /users/{name}"))))).getMessage());
    }

    private static String answer(Routes routes, String request) throws Throwable {
        String[] parts = request.split(" ", 2);
        HttpResponse<byte[]> response = Router.of(objects(routes))
                .dispatch(new HttpRequest(parts[0], parts[1], Map.of(), HttpHeaders.empty(), new byte[0]));
        return switch (response.status()) {
            case 200 -> new String(response.body(), StandardCharsets.UTF_8);
            case 405 -> "405 " + response.headers().first("Allow").orElseThrow();
            default -> String.valueOf(response.status());
        };
    }

    private static ApplicationObjects objects(RouteSource... sources) {
        return new ApplicationObjects() {
            @Override
            public <T> List<T> implementing(Class<T> type) { return Arrays.stream(sources).map(type::cast).toList(); }
        };
    }
}
