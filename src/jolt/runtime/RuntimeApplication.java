package jolt.runtime;

import jolt.api.BodyCodec;
import jolt.api.BodyDecodeException;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.spi.Dependencies;
import jolt.spi.Dependency;
import jolt.spi.HttpHandler;
import jolt.spi.ModuleBootstrap;
import jolt.spi.ModuleContext;
import jolt.spi.ObjectFactory;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Stable, reflection-free bean and route table populated by generated code. */
final class RuntimeApplication {
    private static final List<String> METHOD_ORDER = List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");

    /** In module order and, within a module, in the order of the declarations. */
    private final SequencedMap<String, RegisteredBean> beans = new LinkedHashMap<>();
    private final Map<RouteKey, RegisteredRoute> routes = new LinkedHashMap<>();
    private final List<Context> contexts = new ArrayList<>();
    private final List<BeanDeclaration<?>> declaredBeans = new ArrayList<>();
    private final List<RouteDeclaration<?>> declaredRoutes = new ArrayList<>();
    private final List<Runnable> referenceSwitches = new ArrayList<>();
    private boolean sealed;

    RuntimeApplication retaining(Set<String> modules) {
        if (!sealed) throw new IllegalStateException("cannot copy an application before it is sealed");
        RuntimeApplication retained = new RuntimeApplication();
        beans.forEach((type, bean) -> {
            if (modules.contains(bean.module())) retained.beans.put(type, bean);
        });
        routes.forEach((key, route) -> {
            if (modules.contains(route.module())) retained.routes.put(key, route);
        });
        return retained;
    }

    /** Collects the declarations of a module without creating objects. */
    void declare(String module, ModuleBootstrap bootstrap) {
        requireMutable();
        Context context = new Context(this, module);
        contexts.add(context);
        bootstrap.initialize(context);
    }

    /**
     * For each module with direct parameters, the modules whose objects they receive. Creates no objects, and fails if a
     * dependency cannot be satisfied.
     */
    Map<String, Set<String>> directDependencies(List<String> moduleOrder) {
        Map<String, String> owners = new HashMap<>();
        moduleOrder.forEach(module -> nodesOf(module).forEach(node -> owners.put(node.type(), module)));
        List<ObjectGraph.Node> listed = moduleOrder.stream().flatMap(this::nodesOf).toList();
        ObjectGraph graph = new ObjectGraph(listed);
        Map<String, Set<String>> direct = new HashMap<>();
        for (ObjectGraph.Node node : listed)
            for (Dependency dependency : node.dependencies())
                if (dependency instanceof Dependency.OnDirect(String type))
                    direct.computeIfAbsent(owners.get(node.type()), ignored -> new HashSet<>())
                            .add(owners.get(graph.implementationOf(type)));
        return direct;
    }

    /**
     * Creates the declared objects, each after its dependencies, and then registers the declared routes. The preserved
     * objects keep their references to the running application until {@link #switchReferences}.
     */
    void createObjects(List<String> moduleOrder) throws Throwable {
        requireMutable();
        List<ObjectGraph.Node> listed = moduleOrder.stream().flatMap(this::nodesOf).toList();
        // Constructors can change objects of the running application, so wiring errors are found before any of them runs.
        ObjectGraph graph = new ObjectGraph(listed);
        declaredRoutes.forEach(declared -> requireCodecs(declared, graph));

        List<RegisteredBean> preserved = List.copyOf(beans.values());
        Map<String, BeanDeclaration<?>> declarations = new HashMap<>();
        declaredBeans.forEach(bean -> declarations.put(bean.node().type(), bean));
        for (String type : graph.creationOrder())
            if (declarations.containsKey(type)) beans.put(type, create(declarations.get(type), graph));
        for (ObjectGraph.Node node : listed) beans.putLast(node.type(), beans.get(node.type()));

        declaredRoutes.forEach(this::register);
        for (RegisteredBean bean : preserved) prepareSwitches(bean, graph);
        contexts.forEach(Context::detach);
        contexts.clear();
        declaredBeans.clear();
        declaredRoutes.clear();
    }

    /** Makes the preserved objects use this application. It cannot fail, so that it can be part of the publication. */
    void switchReferences() {
        referenceSwitches.forEach(Runnable::run);
    }

    private void prepareSwitches(RegisteredBean bean, ObjectGraph graph) {
        for (ImplementationReference reference : bean.references()) {
            Object implementation = implementationOf(reference.type(), graph);
            referenceSwitches.add(() -> reference.switchTo(implementation));
        }
        for (ImplementationList<?> list : bean.lists())
            referenceSwitches.add(list.prepareSwitch(implementationsOf(list.type(), graph)));
    }

    private Stream<ObjectGraph.Node> nodesOf(String module) {
        return Stream.concat(
                beans.values().stream().filter(bean -> bean.module().equals(module)).map(RegisteredBean::node),
                declaredBeans.stream().filter(bean -> bean.module().equals(module)).map(BeanDeclaration::node));
    }

    private static void requireCodecs(RouteDeclaration<?> declared, ObjectGraph graph) {
        for (Class<?> codec : declared.codecs())
            if (!graph.contains(codec.getName()))
                throw new IllegalStateException("no bean of type " + codec.getName()
                        + " required by " + declared.controller().getName());
    }

    private RegisteredBean create(BeanDeclaration<?> bean, ObjectGraph graph) throws Throwable {
        List<ImplementationReference> references = new ArrayList<>();
        List<ImplementationList<?>> lists = new ArrayList<>();
        Object instance = bean.factory().create(new Dependencies() {
            @Override
            public <T> T require(Class<T> type) { return beanOf(type); }

            @Override
            @SuppressWarnings("unchecked")
            public <T> Supplier<T> reference(String type) {
                ImplementationReference reference =
                        new ImplementationReference(type, implementationOf(type, graph));
                references.add(reference);
                return (Supplier<T>) reference;
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> T implementation(String type) { return (T) implementationOf(type, graph); }

            @Override
            public <T> List<T> references(String type, Function<Supplier<T>, T> factory) {
                ImplementationList<T> list = new ImplementationList<>(type, factory, implementationsOf(type, graph));
                lists.add(list);
                return list;
            }
        });
        return new RegisteredBean(bean.module(), bean.node(), references, lists, instance);
    }

    private Object implementationOf(String type, ObjectGraph graph) {
        return beans.get(graph.implementationOf(type)).instance();
    }

    private List<Object> implementationsOf(String type, ObjectGraph graph) {
        return graph.implementationsOf(type).stream().map(name -> beans.get(name).instance()).toList();
    }

    private <T> void register(RouteDeclaration<T> declared) {
        declared.registration().accept(beanOf(declared.controller()));
    }

    private <T> T beanOf(Class<T> type) {
        RegisteredBean bean = beans.get(type.getName());
        if (bean == null) throw new IllegalStateException("undeclared dependency " + type.getName());
        return type.cast(bean.instance());
    }

    void seal() { sealed = true; }

    HttpResponse<byte[]> dispatch(HttpRequest request) throws Throwable {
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
        public <T> void declare(Class<T> type, List<String> interfaces, List<Dependency> dependencies,
                                ObjectFactory<T> factory) {
            RuntimeApplication application = application();
            application.requireMutable();
            application.declaredBeans.add(new BeanDeclaration<>(module,
                    new ObjectGraph.Node(type.getName(), interfaces, dependencies), factory));
        }

        @Override
        public <T> void declareRoutes(Class<T> controller, List<Class<?>> codecs, Consumer<T> registration) {
            RuntimeApplication application = application();
            application.requireMutable();
            application.declaredRoutes.add(new RouteDeclaration<>(controller, codecs, registration));
        }

        @Override
        public <T> T require(Class<T> type) { return application().beanOf(type); }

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
        public HttpResponse<byte[]> encode(HttpRequest request, RouteCall route, BodyCodec codec, Type sourceType)
                throws Throwable {
            if (!accepts(request, codec.mediaType()))
                throw new RequestFailure(HttpResponse.text(406, "not acceptable\n"));
            HttpResponse<?> response = route.invoke();
            byte[] encoded = codec.encode(response.body(), codec.mediaType(), sourceType);
            if (encoded == null) throw new IllegalStateException("body codec returned null bytes");
            return response.body(encoded).header("Content-Type", codec.mediaType());
        }
    }

    private record RegisteredBean(String module, ObjectGraph.Node node, List<ImplementationReference> references,
                                  List<ImplementationList<?>> lists, Object instance) {}
    private record BeanDeclaration<T>(String module, ObjectGraph.Node node, ObjectFactory<T> factory) {}
    private record RouteDeclaration<T>(Class<T> controller, List<Class<?>> codecs, Consumer<T> registration) {}
    private record RouteKey(String method, String path) {}
    private record RegisteredRoute(String module, HttpHandler handler) {}
    private record MediaType(String base, Map<String, String> parameters) {}

    private static final class RequestFailure extends RuntimeException {
        private final HttpResponse<byte[]> response;
        private RequestFailure(HttpResponse<byte[]> response) { this.response = response; }
        private HttpResponse<byte[]> response() { return response; }
    }
}
