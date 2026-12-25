package jolt.config;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** The system properties, environment variables and configuration file at one moment. */
public final class SettingSources {
    /** The settings of the HTTP listener. */
    public static final String HTTP_PORT = "jolt.http.port";
    public static final String HTTP_ADDRESS = "jolt.http.address";
    /** The settings of the end of the process. */
    static final String END_REQUESTS = "jolt.end.requests";
    static final String END_CLOSING = "jolt.end.closing";

    private static final String FILE = "jolt.config";
    private static final Path DEFAULT_FILE = Path.of("application.properties");
    private static final String FRAMEWORK_PREFIX = "jolt.";
    private static final Set<String> FRAMEWORK_KEYS = Set.of(HTTP_PORT, HTTP_ADDRESS, END_REQUESTS, END_CLOSING);

    private final Map<String, String> properties;
    private final Map<String, String> variables;
    private final SettingsFile file;
    /** Whether the properties and variables of a process are left out. */
    private final boolean onlyFile;

    private SettingSources(Map<String, String> properties, Map<String, String> variables, SettingsFile file,
                           boolean onlyFile) {
        this.properties = properties;
        this.variables = variables;
        this.file = file;
        this.onlyFile = onlyFile;
    }

    /** Reads the sources of this process. Fails with a {@link ConfigurationException} if the file cannot be used. */
    public static SettingSources ofProcess() {
        Properties properties = System.getProperties();
        return read(properties.stringPropertyNames().stream()
                .collect(Collectors.toMap(name -> name, properties::getProperty)), System.getenv(), DEFAULT_FILE);
    }

    /** Reads the file that a property or variable names, or else the default one, which can be absent. */
    public static SettingSources read(Map<String, String> properties, Map<String, String> variables, Path defaultFile) {
        SettingsFile file = findInProcess(FILE, properties, variables).map(SettingSources::namedFile)
                .orElseGet(() -> SettingsFile.read(defaultFile, Optional.empty()));
        return new SettingSources(Map.copyOf(properties), Map.copyOf(variables), file, false);
    }

    /** Reads only a file, which can be absent. */
    public static SettingSources ofFile(Path file) {
        return new SettingSources(Map.of(), Map.of(), SettingsFile.read(file, Optional.empty()), true);
    }

    private static SettingsFile namedFile(SettingText name) {
        if (name.isUndecodable()) throw new ConfigurationException(name.undecodable(FILE));
        if (name.value().isEmpty()) throw new ConfigurationException(name.source() + " is empty");
        return SettingsFile.read(Path.of(name.value()), Optional.of(name.source()));
    }

    /** The same properties and variables with the present content of the file. */
    public SettingSources readAgain() {
        return new SettingSources(properties, variables, SettingsFile.read(file.path(), file.namedBy()), onlyFile);
    }

    /** The text of the first source that has the key, also if it is empty. */
    public Optional<SettingText> find(String key) {
        return findInProcess(key, properties, variables).or(() -> file.values().map(values -> values.get(key))
                .map(value -> new SettingText(value, file.path().toAbsolutePath().toString(), false)));
    }

    public SettingText findOrDefault(String key, String defaultText) {
        return find(key).orElseGet(() -> SettingText.ofDefault(defaultText));
    }

    private static Optional<SettingText> findInProcess(String key, Map<String, String> properties,
                                                       Map<String, String> variables) {
        String variable = VariableName.of(key);
        return Optional.ofNullable(properties.get(key)).map(value -> new SettingText(value, "property " + key, true))
                .or(() -> Optional.ofNullable(variables.get(variable))
                        .map(value -> new SettingText(value, "variable " + variable, true)));
    }

    public Path file() { return file.path(); }

    /** Where a setting was searched, for the message that it is missing. */
    String searchedFor(String key) {
        return onlyFile ? fileDescription()
                : "property " + key + ", variable " + VariableName.of(key) + " and " + fileDescription();
    }

    /** The absolute path of the file, and whether it is absent. */
    public String fileDescription() { return file.description(); }

    public boolean fileDiffersFrom(SettingSources other) { return !file.values().equals(other.file.values()); }

    /** The prefix of a record in the key of one of its settings, with the dot after it. */
    public static String prefixOf(String key) { return key.substring(0, key.lastIndexOf('.') + 1); }

    Set<String> fileKeys() { return file.values().map(Map::keySet).orElse(Set.of()); }

    /**
     * The keys in the file that have the prefix of a read one, or that of Jolt, but that nothing reads, each with a
     * warning.
     */
    public SortedMap<String, String> unreadKeys(Collection<String> readKeys) {
        Set<String> prefixes = readKeys.stream().map(SettingSources::prefixOf).collect(Collectors.toSet());
        SortedMap<String, String> warnings = new TreeMap<>();
        for (String key : fileKeys()) {
            String start = "configuration warning: " + key + " in " + file.path().toAbsolutePath();
            if (key.startsWith(FRAMEWORK_PREFIX)) {
                if (!FRAMEWORK_KEYS.contains(key))
                    warnings.put(key, start + " is not a setting that Jolt reads from the file");
            } else if (!readKeys.contains(key) && prefixes.stream().anyMatch(key::startsWith)) {
                warnings.put(key, start + " is not read by any record");
            }
        }
        return warnings;
    }
}
