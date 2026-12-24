package jolt.web.spi;

/** Accepts the routes of a controller. */
@FunctionalInterface
public interface RouteRegistry {
    /** The values of the path have the names of its parameters. */
    void route(String method, String path, RequestValue[] values, HttpHandler handler);
}
