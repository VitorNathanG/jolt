package jolt.web.spi;

/** The routes of one controller. Only generated classes implement it. */
public interface RouteSource {
    /** The name of the module of the controller. */
    String module();

    /** Adds the routes to a router. Each new router calls it, so an implementation keeps no registry. */
    void register(RouteRegistry routes);
}
