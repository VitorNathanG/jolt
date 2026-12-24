package jolt.config;

import java.util.Locale;

/** The environment variable that can have a setting. */
public final class VariableName {
    private VariableName() {}

    /** Separates words at dots and before each upper-case letter that follows a lower-case letter or a digit. */
    public static String of(String key) {
        StringBuilder name = new StringBuilder();
        for (int index = 0; index < key.length(); index++) {
            char character = key.charAt(index);
            if (index > 0 && Character.isUpperCase(character) && endsWord(key.charAt(index - 1))) name.append('_');
            name.append(character == '.' ? '_' : character);
        }
        return name.toString().toUpperCase(Locale.ROOT);
    }

    private static boolean endsWord(char character) {
        return Character.isLowerCase(character) || Character.isDigit(character);
    }
}
