package jolt.spi;

import jolt.api.HttpRequest;
import jolt.api.HttpResponse;

/** Direct request target used by generated module code. */
@FunctionalInterface
public interface HttpHandler {
    HttpResponse handle(HttpRequest request);
}
