package jolt.web.spi;

import java.lang.reflect.Type;
import jolt.web.BodyCodec;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;

/** Converts typed bodies for generated handlers. A request that does not allow it is answered without the route. */
public interface Bodies {
    Object decode(HttpRequest request, BodyCodec codec, Type targetType);

    /** Calls the route only if the client accepts the media type of the codec. */
    HttpResponse<byte[]> encode(HttpRequest request, RouteCall route, BodyCodec codec, Type sourceType)
            throws Throwable;

    /** Invocation of a typed route method, which may declare any exception. */
    @FunctionalInterface
    interface RouteCall {
        HttpResponse<?> invoke() throws Throwable;
    }
}
