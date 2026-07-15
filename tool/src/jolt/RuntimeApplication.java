package jolt;

import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.spi.HttpHandler;
import jolt.spi.ModuleContext;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Stable, reflection-free bean and route table populated by generated code. */
final class RuntimeApplication {
    private final Map<String, Object> beans = new HashMap<>();
    private final Map<String, Set<String>> beansByModule = new HashMap<>();
    private final Map<RouteKey, RegisteredRoute> routes = new LinkedHashMap<>();

    ModuleContext contextFor(String module) { return new Context(module); }

    HttpResponse dispatch(HttpRequest request) {
        RegisteredRoute route = routes.get(new RouteKey(request.method(), request.path()));
        if (route == null && request.method().equals("HEAD"))
            route = routes.get(new RouteKey("GET", request.path()));
        return route == null ? HttpResponse.text(404, "not found\n") : route.handler().handle(request);
    }

    void evict(String module) {
        for (String type : beansByModule.getOrDefault(module, Set.of())) beans.remove(type);
        beansByModule.remove(module);
        routes.entrySet().removeIf(entry -> entry.getValue().module().equals(module));
    }

    private final class Context implements ModuleContext {
        private final String module;

        private Context(String module) { this.module = module; }

        @Override
        public <T> T require(Class<T> type) {
            Object bean = beans.get(type.getName());
            if (bean == null)
                throw new IllegalStateException("no bean of type " + type.getName() + " required by " + module);
            return type.cast(bean);
        }

        @Override
        public <T> T export(Class<T> type, T instance) {
            Object previous = beans.putIfAbsent(type.getName(), instance);
            if (previous != null)
                throw new IllegalStateException("duplicate bean type " + type.getName());
            beansByModule.computeIfAbsent(module, ignored -> new LinkedHashSet<>()).add(type.getName());
            return instance;
        }

        @Override
        public void get(String path, HttpHandler handler) {
            RouteKey key = new RouteKey("GET", path);
            RegisteredRoute previous = routes.putIfAbsent(key, new RegisteredRoute(module, handler));
            if (previous != null)
                throw new IllegalStateException("duplicate route GET " + path + " in "
                        + previous.module() + " and " + module);
        }
    }

    private record RouteKey(String method, String path) {}
    private record RegisteredRoute(String module, HttpHandler handler) {}
}
