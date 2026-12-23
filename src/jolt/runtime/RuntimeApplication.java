package jolt.runtime;

import jolt.api.BodyCodec;
import jolt.api.BodyDecodeException;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.spi.HttpHandler;
import jolt.spi.ModuleContext;

import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/** Stable, reflection-free bean and route table populated by generated code. */
final class RuntimeApplication {
    private static final List<String> METHOD_ORDER = List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");

    private final Map<String, Object> beans = new HashMap<>();
    private final Map<String, Set<String>> beansByModule = new HashMap<>();
    private final Map<RouteKey, RegisteredRoute> routes = new LinkedHashMap<>();
    private boolean sealed;

    RuntimeApplication retaining(Set<String> modules) {
        if (!sealed) throw new IllegalStateException("cannot copy an application before it is sealed");
        RuntimeApplication retained = new RuntimeApplication();
        for (String module : modules) {
            Set<String> types = beansByModule.get(module);
            if (types == null) continue;
            Set<String> retainedTypes = new LinkedHashSet<>(types);
            retained.beansByModule.put(module, retainedTypes);
            retainedTypes.forEach(type -> retained.beans.put(type, beans.get(type)));
        }
        routes.forEach((key, route) -> {
            if (modules.contains(route.module())) retained.routes.put(key, route);
        });
        return retained;
    }

    void initialize(String module, jolt.spi.ModuleBootstrap bootstrap) {
        requireMutable();
        Context context = new Context(this, module);
        try {
            bootstrap.initialize(context);
        } finally {
            context.detach();
        }
    }

    void seal() { sealed = true; }

    HttpResponse<byte[]> dispatch(HttpRequest request) {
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
            HttpResponse<byte[]> response = route.handler().handle(request);
            if (response == null || response.body() == null)
                throw new IllegalStateException("route returned a null raw response or body");
            return response;
        } catch (RequestFailure failure) {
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

    private static boolean accepts(HttpRequest request, String producedType) {
        List<String> headers = request.headers().all("Accept");
        if (headers.isEmpty()) return true;
        MediaType produced = mediaType(producedType);
        int bestSpecificity = -1;
        double bestQuality = 0.0;
        for (String header : headers) {
            for (String entry : header.split(",")) {
                String[] parts = entry.split(";");
                double quality = 1.0;
                Map<String, String> parameters = new HashMap<>();
                for (int index = 1; index < parts.length; index++) {
                    String parameter = parts[index].strip();
                    int equals = parameter.indexOf('=');
                    if (equals < 1) continue;
                    String name = parameter.substring(0, equals).strip().toLowerCase(Locale.ROOT);
                    String value = unquote(parameter.substring(equals + 1).strip());
                    if (name.equals("q")) {
                        try { quality = Double.parseDouble(value); }
                        catch (NumberFormatException ignored) { quality = 0.0; }
                    } else parameters.put(name, value);
                }
                String range = baseType(parts[0]);
                int specificity = range.equals(produced.base()) ? 200
                        : range.endsWith("/*") && produced.base().startsWith(range.substring(0, range.length() - 1)) ? 100
                        : range.equals("*/*") ? 0 : -1;
                if (specificity < 0) continue;
                boolean parametersMatch = parameters.entrySet().stream().allMatch(parameter ->
                        parameter.getValue().equalsIgnoreCase(produced.parameters().get(parameter.getKey())));
                if (!parametersMatch) continue;
                specificity += parameters.size();
                if (!Double.isFinite(quality) || quality < 0.0 || quality > 1.0) quality = 0.0;
                if (specificity > bestSpecificity) {
                    bestSpecificity = specificity;
                    bestQuality = quality;
                } else if (specificity == bestSpecificity) {
                    bestQuality = Math.max(bestQuality, quality);
                }
            }
        }
        return bestSpecificity >= 0 && bestQuality > 0.0;
    }

    private static String baseType(String value) {
        int parameters = value.indexOf(';');
        return (parameters < 0 ? value : value.substring(0, parameters)).strip().toLowerCase(Locale.ROOT);
    }

    private static MediaType mediaType(String value) {
        String[] parts = value.split(";");
        Map<String, String> parameters = new HashMap<>();
        for (int index = 1; index < parts.length; index++) {
            String parameter = parts[index].strip();
            int equals = parameter.indexOf('=');
            if (equals > 0) parameters.put(
                    parameter.substring(0, equals).strip().toLowerCase(Locale.ROOT),
                    unquote(parameter.substring(equals + 1).strip()));
        }
        return new MediaType(baseType(parts[0]), Map.copyOf(parameters));
    }

    private static String unquote(String value) {
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1) : value;
    }

    private void requireMutable() {
        if (sealed) throw new IllegalStateException("application is already sealed");
    }

    private static final class Context implements ModuleContext {
        private RuntimeApplication application;
        private final String module;

        private Context(RuntimeApplication application, String module) {
            this.application = application;
            this.module = module;
        }

        private RuntimeApplication application() {
            if (application == null)
                throw new IllegalStateException("module context is no longer available after bootstrap");
            return application;
        }

        private void detach() { application = null; }

        @Override
        public <T> T require(Class<T> type) {
            Object bean = application().beans.get(type.getName());
            if (bean == null)
                throw new IllegalStateException("no bean of type " + type.getName() + " required by " + module);
            return type.cast(bean);
        }

        @Override
        public <T> T export(Class<T> type, T instance) {
            RuntimeApplication application = application();
            application.requireMutable();
            Object previous = application.beans.putIfAbsent(type.getName(), instance);
            if (previous != null)
                throw new IllegalStateException("duplicate bean type " + type.getName());
            application.beansByModule.computeIfAbsent(module, ignored -> new LinkedHashSet<>()).add(type.getName());
            return instance;
        }

        @Override
        public void route(String method, String path, HttpHandler handler) {
            RuntimeApplication application = application();
            application.requireMutable();
            RouteKey key = new RouteKey(method.toUpperCase(Locale.ROOT), path);
            RegisteredRoute previous = application.routes.putIfAbsent(key, new RegisteredRoute(module, handler));
            if (previous != null)
                throw new IllegalStateException("duplicate route " + key.method() + " " + path + " in "
                        + previous.module() + " and " + module);
        }

        @Override
        public Object decode(HttpRequest request, BodyCodec codec, Type targetType) {
            String contentType = request.headers().first("Content-Type").orElse("");
            if (!codec.supports(contentType))
                throw new RequestFailure(HttpResponse.text(415, "unsupported media type\n"));
            try {
                return codec.decode(request.body(), contentType, targetType);
            } catch (BodyDecodeException e) {
                throw new RequestFailure(HttpResponse.text(400, "bad request\n"));
            }
        }

        @Override
        public HttpResponse<byte[]> encode(HttpRequest request,
                                           Supplier<? extends HttpResponse<?>> responseSupplier,
                                           BodyCodec codec, Type sourceType) {
            if (!accepts(request, codec.mediaType()))
                throw new RequestFailure(HttpResponse.text(406, "not acceptable\n"));
            HttpResponse<?> response = responseSupplier.get();
            byte[] encoded = codec.encode(response.body(), codec.mediaType(), sourceType);
            if (encoded == null) throw new IllegalStateException("body codec returned null bytes");
            return response.body(encoded).header("Content-Type", codec.mediaType());
        }
    }

    private record RouteKey(String method, String path) {}
    private record RegisteredRoute(String module, HttpHandler handler) {}
    private record MediaType(String base, Map<String, String> parameters) {}

    private static final class RequestFailure extends RuntimeException {
        private final HttpResponse<byte[]> response;
        private RequestFailure(HttpResponse<byte[]> response) { this.response = response; }
        private HttpResponse<byte[]> response() { return response; }
    }
}
