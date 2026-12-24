package jolt.web.spi;

/** Accepts the routes of a controller. */
@FunctionalInterface
public interface RouteRegistry {
    void route(String method, String path, HttpHandler handler);
}
