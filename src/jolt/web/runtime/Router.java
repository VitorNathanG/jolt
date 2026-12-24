package jolt.web.runtime;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import jolt.spi.ApplicationObjects;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.spi.Bodies;
import jolt.web.spi.HttpHandler;
import jolt.web.spi.RouteSource;

/** Answers requests with the routes of all controllers of one application. */
public final class Router {
    private static final List<String> METHOD_ORDER = List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");

    private final Map<RouteKey, RegisteredRoute> routes = new LinkedHashMap<>();
    private final Bodies bodies = new NegotiatedBodies();

    private Router() {}

    /** Fails if two controllers have the same route. Calls no method of the application. */
    public static Router of(ApplicationObjects objects) {
        Router router = new Router();
        for (RouteSource source : objects.implementing(RouteSource.class))
            source.register((method, path, handler) -> router.add(source.module(), method, path, handler));
        return router;
    }

    private void add(String module, String method, String path, HttpHandler handler) {
        RouteKey key = new RouteKey(method.toUpperCase(Locale.ROOT), path);
        RegisteredRoute previous = routes.putIfAbsent(key, new RegisteredRoute(module, handler));
        if (previous != null)
            throw new IllegalStateException("duplicate route " + key.method() + " " + path + " in "
                    + previous.module() + " and " + module);
    }

    public HttpResponse<byte[]> dispatch(HttpRequest request) throws Throwable {
        String method = request.method().toUpperCase(Locale.ROOT);
        RegisteredRoute route = routes.get(new RouteKey(method, request.path()));
        if (route == null && method.equals("HEAD"))
            route = routes.get(new RouteKey("GET", request.path()));
        if (route == null) {
            Set<String> allowed = allowedMethods(request.path());
            if (allowed.isEmpty()) return HttpResponse.text(404, "not found\n");
            return HttpResponse.text(405, "method not allowed\n")
                    .header("Allow", String.join(", ", ordered(allowed)));
        }
        try {
            HttpResponse<byte[]> response = route.handler().handle(request, bodies);
            if (response == null || response.body() == null)
                throw new IllegalStateException("route returned a null raw response or body");
            return response;
        } catch (NegotiatedBodies.RequestFailure failure) {
            return failure.response();
        }
    }

    private Set<String> allowedMethods(String path) {
        Set<String> methods = new TreeSet<>();
        routes.keySet().stream().filter(key -> key.path().equals(path)).map(RouteKey::method).forEach(methods::add);
        if (methods.contains("GET")) methods.add("HEAD");
        return methods;
    }

    private static List<String> ordered(Set<String> methods) {
        return METHOD_ORDER.stream().filter(methods::contains).toList();
    }

    private record RouteKey(String method, String path) {}
    private record RegisteredRoute(String module, HttpHandler handler) {}
}
