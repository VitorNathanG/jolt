package jolt.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
