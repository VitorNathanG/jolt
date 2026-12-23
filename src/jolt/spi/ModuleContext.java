package jolt.spi;

import jolt.api.BodyCodec;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;

import java.lang.reflect.Type;

/** Typed link between generated module wiring and the stable runtime. */
public interface ModuleContext {
    <T> T require(Class<T> type);
    <T> T export(Class<T> type, T instance);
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
