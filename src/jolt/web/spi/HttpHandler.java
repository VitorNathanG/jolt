package jolt.web.spi;

import jolt.web.HttpRequest;
import jolt.web.HttpResponse;

/** Direct request target used by generated module code. */
@FunctionalInterface
public interface HttpHandler {
    HttpResponse<byte[]> handle(HttpRequest request, Bodies bodies) throws Throwable;
}
