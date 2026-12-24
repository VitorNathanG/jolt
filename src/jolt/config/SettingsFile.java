package jolt.config;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * The content of the configuration file when it was read.
 *
 * @param namedBy the source of its path, or nothing for the file that can be absent
 * @param values nothing if the file is absent
 */
record SettingsFile(Path path, Optional<String> namedBy, Optional<Map<String, String>> values) {
    private static final String BYTE_ORDER_MARK = "\uFEFF";

    static SettingsFile read(Path path, Optional<String> namedBy) {
        String name = path.toAbsolutePath() + namedBy.map(source -> ", named by " + source + ",").orElse("");
        try {
            return new SettingsFile(path, namedBy, Optional.of(parse(decode(Files.readAllBytes(path)))));
        } catch (NoSuchFileException e) {
            if (namedBy.isPresent()) throw new ConfigurationException(name + " does not exist");
            // If the JVM cannot decode the name of the working directory, it looks for the file in another one.
            if (!Files.isDirectory(path.toAbsolutePath().getParent()))
                throw new ConfigurationException("the directory of " + name
                        + " does not exist; if its name is not ASCII, use a UTF-8 locale");
            return new SettingsFile(path, namedBy, Optional.empty());
        } catch (CharacterCodingException e) {
            throw new ConfigurationException(name + " is not valid UTF-8");
        } catch (IOException e) {
            throw new UnreadableFileException(name + " cannot be read");
        } catch (IllegalArgumentException e) {
            throw new ConfigurationException(name + " has a malformed \\u escape");
        }
    }

    String description() { return path.toAbsolutePath() + (values.isPresent() ? "" : " (absent)"); }

    /** Leaves out the values, which can be secrets. */
    @Override public String toString() { return description(); }

    private static String decode(byte[] content) throws CharacterCodingException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        return text.startsWith(BYTE_ORDER_MARK) ? text.substring(1) : text;
    }

    private static Map<String, String> parse(String text) throws IOException {
        Properties properties = new Properties();
        properties.load(new StringReader(text));
        return properties.stringPropertyNames().stream().collect(Collectors.toMap(key -> key, properties::getProperty));
    }
}
