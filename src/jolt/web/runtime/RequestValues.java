package jolt.web.runtime;

import java.util.List;
import java.util.Optional;
import jolt.config.SettingConverter;
import jolt.spi.Setting;
import jolt.spi.Setting.Basic;
import jolt.spi.Setting.Shape;
import jolt.web.HttpRequest;
import jolt.web.spi.RequestValue;
import jolt.web.spi.RequestValue.Source;
import jolt.web.spi.RoutePath;

/** Converts the values that a route asks for, and otherwise fails with the answer. */
final class RequestValues {
    private RequestValues() {}

    /**
     * Gets the texts of the parameters of the path in their order. The values of the path are converted first, because the
     * route does not accept the path if one of them is not valid.
     */
    static Object[] convert(RequestValue[] values, RoutePath path, List<String> pathTexts, HttpRequest request) {
        Object[] converted = new Object[values.length];
        for (int index = 0; index < values.length; index++) {
            Setting setting = values[index].setting();
            if (values[index].source() == Source.PATH)
                converted[index] = SettingConverter
                        .convert(setting.type(), pathTexts.get(path.parameters().indexOf(setting.name())))
                        .orElseThrow(RequestValues::unknownPath);
        }
        for (int index = 0; index < values.length; index++) {
            Setting setting = values[index].setting();
            if (values[index].source() == Source.QUERY)
                converted[index] = queryValue(setting, request.query().getOrDefault(setting.name(), List.of()));
        }
        return converted;
    }

    static RequestFailure unknownPath() { return new RequestFailure(404, "not found"); }

    private static Object queryValue(Setting setting, List<String> texts) {
        if (setting.shape() == Shape.LIST)
            return texts.stream().filter(text -> isPresent(setting, text)).<Object>map(text -> valid(setting, text)).toList();
        Optional<Object> first = texts.stream().limit(1).filter(text -> isPresent(setting, text))
                .<Object>map(text -> valid(setting, text)).findFirst();
        if (setting.shape() == Shape.OPTIONAL) return first;
        return first.or(() -> setting.defaultText().map(text -> valid(setting, text)))
                .orElseThrow(() -> new RequestFailure(400, "the query parameter " + setting.name() + " is missing"));
    }

    /** A form sends every field, also an empty one, which is a value only for a String. */
    private static boolean isPresent(Setting setting, String text) {
        return setting.type() == Basic.STRING || !text.isBlank();
    }

    /** The answer does not contain the type, because the name of an enum is internal. */
    private static Object valid(Setting setting, String text) {
        return SettingConverter.convert(setting.type(), text)
                .orElseThrow(() -> new RequestFailure(400, "the query parameter " + setting.name() + " is not valid"));
    }
}
