package jolt.web.runtime;

import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import jolt.json.JsonCodec;
import jolt.json.JsonException;
import jolt.web.BodyCodec;
import jolt.web.BodyDecodeException;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.spi.Bodies;

/** Converts bodies if the media types of the request and of the codec match, and otherwise fails with the answer. */
final class NegotiatedBodies implements Bodies {
    private static final String JSON = "application/json; charset=utf-8";

    @Override
    public Object decode(HttpRequest request, BodyCodec codec, Type targetType) {
        String contentType = contentTypeOf(request);
        if (!codec.supports(contentType))
            throw new RequestFailure(415, "unsupported media type");
        try {
            return codec.decode(request.body(), contentType, targetType);
        } catch (BodyDecodeException e) {
            throw new RequestFailure(400, "bad request");
        }
    }

    @Override
    public HttpResponse<byte[]> encode(HttpRequest request, RouteCall route, BodyCodec codec, Type sourceType)
            throws Throwable {
        if (!accepts(request, codec.mediaType()))
            throw new RequestFailure(406, "not acceptable");
        HttpResponse<?> response = route.invoke();
        byte[] encoded = codec.encode(response.body(), codec.mediaType(), sourceType);
        if (encoded == null) throw new IllegalStateException("body codec returned null bytes");
        return response.body(encoded).header("Content-Type", codec.mediaType());
    }

    @Override
    public Object readJson(HttpRequest request, JsonCodec<?> codec) {
        if (!baseType(contentTypeOf(request)).equals(baseType(JSON)))
            throw new RequestFailure(415, "unsupported media type");
        try {
            return codec.read(request.body());
        } catch (JsonException mistake) {
            throw new RequestFailure(400, mistake.getMessage());
        }
    }

    @Override
    public HttpResponse<byte[]> writeJson(HttpRequest request, RouteCall route, JsonCodec<Object> codec) throws Throwable {
        if (!accepts(request, JSON)) throw new RequestFailure(406, "not acceptable");
        HttpResponse<?> response = route.invoke();
        Object body = response.body();
        if (body != null) return response.body(codec.writeUtf8(body)).header("Content-Type", JSON);
        int status = response.status();
        if (status != 204 && status != 205 && status < 300)
            throw new IllegalStateException("a route returned no body with the status " + status);
        return response.body(new byte[0]);
    }

    private static String contentTypeOf(HttpRequest request) { return request.headers().first("Content-Type").orElse(""); }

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

    private record MediaType(String base, Map<String, String> parameters) {}
}
