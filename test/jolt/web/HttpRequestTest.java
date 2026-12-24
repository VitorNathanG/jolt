package jolt.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HttpRequestTest {
    @Test
    void bodyCannotBeChangedThroughItsArrays() {
        byte[] given = {'a'};
        HttpRequest request = new HttpRequest("POST", "/", Map.of(), HttpHeaders.empty(), given);

        given[0] = 'b';
        request.body()[0] = 'c';

        assertEquals("a", request.bodyText());
    }

    @Test
    void queryCannotBeChanged() {
        List<String> given = new ArrayList<>(List.of("1", "2"));
        HttpRequest request = new HttpRequest("GET", "/", Map.of("a", given), HttpHeaders.empty(), new byte[0]);

        given.set(0, "3");

        assertEquals(Map.of("a", List.of("1", "2")), request.query());
        assertThrows(UnsupportedOperationException.class, () -> request.query().get("a").add("4"));
        assertThrows(UnsupportedOperationException.class, () -> request.query().clear());
    }

    @Test
    void pathIsDividedBeforeItIsDecoded() {
        HttpRequest request = new HttpRequest("GET", "//a%2Fb/%C3%A9+%FF/", Map.of(), HttpHeaders.empty(), new byte[0]);

        assertEquals(List.of("", "a/b", "\u00e9+\uFFFD", ""), request.pathSegments());
        assertEquals("//a/b/\u00e9+\uFFFD/", request.path());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a", "/%4/1", "/%+1"})
    void invalidPathIsRejected(String path) {
        assertThrows(IllegalArgumentException.class,
                () -> new HttpRequest("GET", path, Map.of(), HttpHeaders.empty(), new byte[0]));
    }

    @Test
    void firstOfSeveralQueryValuesIsUsed() {
        HttpRequest request = new HttpRequest("GET", "/", Map.of("a", List.of("", "2")), HttpHeaders.empty(), new byte[0]);

        assertEquals("", request.query("a", "fallback"));
        assertEquals("fallback", request.query("b", "fallback"));
    }
}
