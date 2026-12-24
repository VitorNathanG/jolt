package jolt.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import jolt.spi.Setting;
import jolt.spi.Setting.Basic;
import jolt.spi.Setting.Constants;
import jolt.spi.Setting.Shape;

/** Converts the text of a setting, or of a value in a request, to its value. */
public final class SettingConverter {
    /** The value, or why there is none. The reason does not contain the text, which can be a secret. */
    sealed interface Result {
        record Valid(Object value) implements Result {}

        record Invalid(String reason) implements Result {}
    }

    private SettingConverter() {}

    /** Converts a stripped text that is not empty. */
    private interface ElementConverter { Optional<?> convert(Setting.Type type, String text); }

    /**
     * The value of a text in the format of a setting with one value, or nothing if it is not valid. Fails if the class of
     * an enum cannot be initialized.
     */
    public static Optional<?> convert(Setting.Type type, String text) {
        return element(type, text, SettingConverter::valueOf);
    }

    /** Fails if the class of an enum cannot be initialized. */
    static Result convert(Setting setting, String text) {
        return convert(setting, text, SettingConverter::valueOf);
    }

    /**
     * Why a default cannot be used, found without the enum, whose constants have the given names. The locale of the
     * process can allow a path that this one does not.
     */
    public static Optional<String> problemWithDefault(Setting setting, String text, Collection<String> constants) {
        Result result = convert(setting, text, (type, element) -> switch (type) {
            case Constants _ -> Optional.of(element).filter(constants::contains);
            case Basic.PATH -> Optional.of(element).filter(path -> path.indexOf('\0') < 0);
            case Basic basic -> valueOf(basic, element);
        });
        return result instanceof Result.Invalid(String reason) ? Optional.of(reason) : Optional.empty();
    }

    private static Result convert(Setting setting, String text, ElementConverter converter) {
        if (setting.shape() == Shape.LIST) return convertList(setting, text.strip(), converter);
        return element(setting.type(), text, converter).<Result>map(value -> new Result.Valid(
                        setting.shape() == Shape.OPTIONAL ? Optional.of(value) : value))
                .orElseGet(() -> invalid(setting, ""));
    }

    private static Result convertList(Setting setting, String text, ElementConverter converter) {
        if (text.isEmpty()) return new Result.Valid(List.of());
        String[] parts = text.split(",", -1);
        List<Object> values = new ArrayList<>();
        for (String part : parts) {
            Optional<?> value = part.isBlank() ? Optional.empty()
                    : element(setting.type(), part.strip(), converter);
            if (value.isEmpty()) return invalid(setting, ": element " + (values.size() + 1));
            values.add(value.get());
        }
        return new Result.Valid(List.copyOf(values));
    }

    private static Result invalid(Setting setting, String place) {
        return new Result.Invalid("is not a valid " + setting.typeName() + place);
    }

    private static Optional<?> element(Setting.Type type, String text, ElementConverter converter) {
        if (type == Basic.STRING) return Optional.of(text);
        String stripped = text.strip();
        return stripped.isEmpty() ? Optional.empty() : converter.convert(type, stripped);
    }

    private static Optional<?> valueOf(Setting.Type type, String text) {
        return switch (type) {
            case Constants constants -> Stream.of(constants.values().get())
                    .filter(constant -> constant.name().equals(text)).findFirst();
            case Basic basic -> basicValue(basic, text);
        };
    }

    /** The exceptions contain the text, so nothing keeps them. */
    private static Optional<?> basicValue(Basic type, String text) {
        try {
            return switch (type) {
                case STRING -> Optional.of(text);
                case BOOLEAN -> switch (text) {
                    case "true" -> Optional.of(true);
                    case "false" -> Optional.of(false);
                    default -> Optional.empty();
                };
                case INT -> Optional.of(Integer.parseInt(text));
                case LONG -> Optional.of(Long.parseLong(text));
                case DOUBLE -> Optional.of(Double.parseDouble(text)).filter(Double::isFinite);
                case DURATION -> Optional.of(Duration.parse(text));
                case PATH -> Optional.of(Path.of(text));
                case URI -> Optional.of(new URI(text));
                // The parser also accepts groups of other lengths.
                case UUID -> Optional.of(UUID.fromString(text)).filter(id -> id.toString().equalsIgnoreCase(text));
            };
        } catch (IllegalArgumentException | DateTimeParseException | URISyntaxException e) {
            return Optional.empty();
        }
    }
}
