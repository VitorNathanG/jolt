package jolt.web.runtime;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import jolt.config.SettingConverter;
import jolt.spi.Setting;
import jolt.spi.Setting.Basic;
import jolt.spi.Setting.Shape;
import jolt.web.HttpHeaders;
import jolt.web.HttpRequest;
import jolt.web.spi.RequestValue;
import jolt.web.spi.RequestValue.Source;
import jolt.web.spi.RoutePath;

/** Converts the values that a route asks for, and otherwise fails with the answer. The path texts are in the order of its parameters. */
record RequestValues(RoutePath path, List<String> pathTexts, HttpRequest request) {
    /**
     * Converts the values of the path first, because the route does not accept the path if one of them is not valid, and
     * then all others in their order.
     */
    Object[] convert(RequestValue[] values) {
        Object[] converted = new Object[values.length];
        for (int index = 0; index < values.length; index++)
            if (values[index].source() == Source.PATH) converted[index] = convert(values[index]);
        for (int index = 0; index < values.length; index++)
            if (values[index].source() != Source.PATH) converted[index] = convert(values[index]);
        return converted;
    }

    static RequestFailure unknownPath() { return new RequestFailure(404, "not found"); }

    private Object convert(RequestValue value) {
        Setting setting = value.setting();
        List<String> texts = textsOf(value.source(), setting);
        if (setting.shape() == Shape.LIST) return texts.stream().<Object>map(text -> valid(value, text)).toList();
        Optional<Object> first = texts.stream().findFirst().map(text -> valid(value, text));
        if (setting.shape() == Shape.OPTIONAL) return first;
        return first.or(() -> setting.defaultText().map(text -> valid(value, text)))
                .orElseThrow(() -> failure(value, "missing"));
    }

    /** The texts with the name of the setting. Only a List uses more than the first one. */
    private List<String> textsOf(Source source, Setting setting) {
        String name = setting.name();
        return switch (source) {
            case PATH -> List.of(pathTexts.get(path.parameters().indexOf(name)));
            case QUERY -> request.query().getOrDefault(name, List.of()).stream()
                    .limit(setting.shape() == Shape.LIST ? Long.MAX_VALUE : 1)
                    // A form sends every field, also an empty one, which is a value only for a String.
                    .filter(text -> setting.type() == Basic.STRING || !text.isBlank()).toList();
            case HEADER -> request.headers().first(name).stream().toList();
            case COOKIE -> cookies(request.headers(), name).toList();
        };
    }

    /** The values of the cookies with the name. A part without an equals sign is no cookie. */
    private static Stream<String> cookies(HttpHeaders headers, String name) {
        return headers.all("Cookie").stream().flatMap(header -> Stream.of(header.split(";")))
                .map(cookie -> cookie.split("=", 2)).filter(cookie -> cookie.length == 2 && cookie[0].strip().equals(name))
                .map(cookie -> cookie[1].strip());
    }

    private static Object valid(RequestValue value, String text) {
        return SettingConverter.convert(value.setting().type(), text).orElseThrow(() -> failure(value, "not valid"));
    }

    /** The answer does not contain the type, because the name of an enum is internal. */
    private static RequestFailure failure(RequestValue value, String problem) {
        return value.source() == Source.PATH ? unknownPath()
                : new RequestFailure(400, value.source().describe(value.setting().name()) + " is " + problem);
    }
}
