package jolt.spi;

import jolt.api.BodyCodec;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;

import java.lang.reflect.Type;
import java.util.List;
import java.util.function.Consumer;

/** Typed link between generated module wiring and the stable runtime. */
public interface ModuleContext {
    /**
     * Declares an object that the factory creates once all objects are declared and its dependencies exist. The
     * interfaces are all those that it implements, written as in {@link Dependency.OnInterface}.
     */
    <T> void declare(Class<T> type, List<String> interfaces, List<Dependency> dependencies, ObjectFactory<T> factory);

    /** Declares the registration of a controller's routes, which runs once all objects exist. */
    <T> void declareRoutes(Class<T> controller, List<Class<?>> codecs, Consumer<T> registration);

    /** Returns an object that was declared as a codec. */
    <T> T require(Class<T> type);

    void route(String method, String path, HttpHandler handler);
    Object decode(HttpRequest request, BodyCodec codec, Type targetType);
    HttpResponse<byte[]> encode(HttpRequest request, RouteCall route, BodyCodec codec, Type sourceType)
            throws Throwable;

    /** Invocation of a typed route method, which may declare any exception. */
    @FunctionalInterface
    interface RouteCall {
        HttpResponse<?> invoke() throws Throwable;
    }
}
