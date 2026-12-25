package jolt.wiring;

import java.lang.constant.ClassDesc;
import java.util.Optional;
import jolt.source.JavaText;
import jolt.spi.Setting;

/** Generates the expression that creates a {@link Setting}. */
final class SettingGenerator {
    private SettingGenerator() {}

    static String create(GeneratedSource source, String name, ComponentType type, Optional<String> defaultText) {
        String setting = source.nameOf(Setting.class);
        String last = source.nameOf(type.shape()) + ", " + defaultText.map(JavaText::literal).orElse("null") + ")";
        return switch (type.type()) {
            case Setting.Basic basic -> setting + ".of(" + JavaText.literal(name) + ", " + source.nameOf(basic) + ", " + last;
            case Setting.Constants constants -> setting + ".ofConstants(" + JavaText.literal(name) + ", "
                    + JavaText.literal(constants.name()) + ", " + source.nameOf(ClassDesc.of(constants.name())) + "::values, " + last;
        };
    }
}
