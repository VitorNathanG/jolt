package jolt.web.runtime;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import jolt.config.SettingConverter;
import jolt.spi.ApplicationObjects;
import jolt.spi.Setting;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.spi.Bodies;
import jolt.web.spi.HttpHandler;
import jolt.web.spi.RoutePath;
import jolt.web.spi.RouteSource;

/** Answers requests with the routes of all controllers of one application. */
public final class Router {
    private static final List<String> METHOD_ORDER = List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");

    /** The routes of each method. Within them, the first one that matches a request is used. */
    private final Map<String, SortedMap<RoutePath, RegisteredRoute>> routes = new HashMap<>();
    private final Bodies bodies = new NegotiatedBodies();

    private Router() {}

    /** Fails if two controllers have the same route. Calls no method of the application. */
    public static Router of(ApplicationObjects objects) {
        Router router = new Router();
        for (RouteSource source : objects.implementing(RouteSource.class))
            source.register((method, path, values, handler) -> router.add(method.toUpperCase(Locale.ROOT),
                    new RegisteredRoute(source.module(), RoutePath.of(path), values, handler)));
        return router;
    }

    private void add(String method, RegisteredRoute route) {
        RegisteredRoute previous = routes.computeIfAbsent(method, _ -> new TreeMap<>(RoutePath.BY_PRIORITY))
                .putIfAbsent(route.path(), route);
        if (previous != null) throw new IllegalStateException(
                RoutePath.duplicate(method, previous.path(), previous.module(), route.path(), route.module()));
    }

    public HttpResponse<byte[]> dispatch(HttpRequest request) throws Throwable {
        String method = request.method().toUpperCase(Locale.ROOT);
        List<String> segments = request.pathSegments();
        Optional<Match> match = find(method, segments);
        if (match.isEmpty()) {
            List<String> allowed = METHOD_ORDER.stream().filter(other -> find(other, segments).isPresent()).toList();
            return allowed.isEmpty() ? notFound()
                    : HttpResponse.text(405, "method not allowed\n").header("Allow", String.join(", ", allowed));
        }
        RegisteredRoute route = match.get().route();
        Optional<Object[]> values = route.convert(match.get().texts());
        if (values.isEmpty()) return notFound();
        try {
            HttpResponse<byte[]> response = route.handler().handle(request, bodies, values.get());
            if (response == null || response.body() == null)
                throw new IllegalStateException("route returned a null raw response or body");
            return response;
        } catch (NegotiatedBodies.RequestFailure failure) {
            return failure.response();
        }
    }

    private static HttpResponse<byte[]> notFound() { return HttpResponse.text(404, "not found\n"); }

    /** The routes of GET also answer HEAD. */
    private Optional<Match> find(String method, List<String> segments) {
        return routes.getOrDefault(method.equals("HEAD") ? "GET" : method, Collections.emptySortedMap()).values().stream()
                .flatMap(route -> route.path().match(segments).map(texts -> new Match(route, texts)).stream()).findFirst();
    }

    /** A route with the texts of the parameters of its path. */
    private record Match(RegisteredRoute route, List<String> texts) {}

    private record RegisteredRoute(String module, RoutePath path, Setting[] values, HttpHandler handler) {
        /** The arguments of the handler, or nothing if a text is not valid for the type of its value. */
        Optional<Object[]> convert(List<String> texts) {
            List<String> names = path.parameters();
            Object[] converted = new Object[values.length];
            for (int index = 0; index < values.length; index++) {
                Optional<?> value = SettingConverter.convert(values[index].type(), texts.get(names.indexOf(values[index].name())));
                if (value.isEmpty()) return Optional.empty();
                converted[index] = value.get();
            }
            return Optional.of(converted);
        }
    }
}
