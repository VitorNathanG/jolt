package jolt.web.spi;

import jolt.spi.Setting;

/** Accepts the routes of a controller. */
@FunctionalInterface
public interface RouteRegistry {
    /** The values have the names of parameters of the path. */
    void route(String method, String path, Setting[] values, HttpHandler handler);
}
