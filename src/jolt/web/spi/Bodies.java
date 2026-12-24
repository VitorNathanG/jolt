package jolt.web.spi;

import java.lang.reflect.Type;
import jolt.json.JsonCodec;
import jolt.web.BodyCodec;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;

/** Converts typed bodies for generated handlers. A request that does not allow it is answered without the route. */
public interface Bodies {
    Object decode(HttpRequest request, BodyCodec codec, Type targetType);

    /** Calls the route only if the client accepts the media type of the codec. */
    HttpResponse<byte[]> encode(HttpRequest request, RouteCall route, BodyCodec codec, Type sourceType)
            throws Throwable;

    /** Reads a body whose media type is that of JSON. */
    Object readJson(HttpRequest request, JsonCodec<?> codec);

    /**
     * Calls the route only if the client accepts JSON, and writes the body that it returns. The body can be null with a status that
     * needs none, which are 204, 205 and all from 300.
     */
    HttpResponse<byte[]> writeJson(HttpRequest request, RouteCall route, JsonCodec<Object> codec) throws Throwable;

    /** Invocation of a typed route method, which may declare any exception. */
    @FunctionalInterface
    interface RouteCall {
        HttpResponse<?> invoke() throws Throwable;
    }
}
