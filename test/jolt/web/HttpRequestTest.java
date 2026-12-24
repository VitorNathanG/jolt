package jolt.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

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
    void firstOfSeveralQueryValuesIsUsed() {
        HttpRequest request = new HttpRequest("GET", "/", Map.of("a", List.of("", "2")), HttpHeaders.empty(), new byte[0]);

        assertEquals("", request.query("a", "fallback"));
        assertEquals("fallback", request.query("b", "fallback"));
    }
}
