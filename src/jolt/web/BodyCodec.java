package jolt.web;

import java.lang.reflect.Type;
import java.util.Locale;

/** Pluggable request-body decoder and response-body encoder. */
public interface BodyCodec {
    /** Canonical response media type, including parameters such as charset when needed. */
    String mediaType();

    /** Whether this codec can decode the supplied request Content-Type. */
    default boolean supports(String mediaType) {
        return baseType(mediaType).equals(baseType(mediaType()));
    }

    Object decode(byte[] body, String mediaType, Type targetType) throws BodyDecodeException;

    byte[] encode(Object body, String mediaType, Type sourceType);

    private static String baseType(String value) {
        int parameters = value.indexOf(';');
        String base = parameters < 0 ? value : value.substring(0, parameters);
        return base.strip().toLowerCase(Locale.ROOT);
    }
}
