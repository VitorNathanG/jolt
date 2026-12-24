package jolt.web.spi;

import jolt.web.HttpRequest;
import jolt.web.HttpResponse;

/** Direct request target used by generated module code. */
@FunctionalInterface
public interface HttpHandler {
    /** Gets the converted values in the order in which the route was registered with them. */
    HttpResponse<byte[]> handle(HttpRequest request, Bodies bodies, Object[] values) throws Throwable;
}
