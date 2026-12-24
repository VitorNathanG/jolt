package jolt.config;

/**
 * The text of a setting, and the source that has it, as messages name it.
 *
 * @param decodedByJvm whether it is from a property or a variable
 */
public record SettingText(String value, String source, boolean decodedByJvm) {
    /** The JVM puts this character where it cannot decode a variable or an argument. */
    private static final char UNDECODABLE = '\uFFFD';

    static SettingText ofDefault(String text) { return new SettingText(text, "its default", false); }

    /** Fails with a {@link ConfigurationException} if the text is not the one that was written. */
    public void requireDecoded(String key) {
        if (isUndecodable()) throw new ConfigurationException(undecodable(key) + " or the file");
    }

    /** Whether the text differs both from the one at the start and from the previous one. */
    public boolean changedSince(SettingText start, SettingText previous) {
        return !value.equals(start.value) && !value.equals(previous.value);
    }

    String undecodable(String key) {
        return key + " in " + source + " contains a character that the JVM could not decode; use a UTF-8 locale";
    }

    boolean isUndecodable() { return decodedByJvm && value.indexOf(UNDECODABLE) >= 0; }

    /** Leaves out the value, which can be a secret. */
    @Override public String toString() { return "text from " + source; }
}
