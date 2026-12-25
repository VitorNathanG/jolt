package jolt.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import jolt.spi.Setting;
import jolt.spi.Setting.Shape;
import jolt.spi.Settings;

/** Creates configuration records from one state of the sources, and collects all errors. */
public final class SettingsReader implements Settings {
    private static final String GENERATED_FILE = "JoltModuleBootstrap.java";
    private static final String FRAMEWORK_PACKAGE = "jolt.";

    private final SettingSources sources;
    private final Consumer<? super Collection<String>> readKeys;
    private final Set<String> keys = new LinkedHashSet<>();
    private final List<ConfigurationException.Error> errors = new ArrayList<>();

    /** The consumer gets the keys that all records read, before the errors are reported. */
    public SettingsReader(SettingSources sources, Consumer<? super Collection<String>> readKeys) {
        this.sources = sources;
        this.readKeys = readKeys;
    }

    @Override
    public Object create(String prefix, String type, Setting[] settings, Function<Object[], Object> constructor) {
        int previousErrors = errors.size();
        Object[] values = new Object[settings.length];
        for (int index = 0; index < settings.length; index++) {
            Setting setting = settings[index];
            String key = prefix + "." + setting.name();
            keys.add(key);
            values[index] = attempt(prefix, type, () -> read(key, type, setting));
        }
        return errors.size() > previousErrors ? null : attempt(prefix, type, () -> constructor.apply(values));
    }

    @Override
    public void failIfInvalid() {
        readKeys.accept(List.copyOf(keys));
        if (!errors.isEmpty()) throw new ConfigurationException(errors);
    }

    /** Returns null after an error. */
    private Object read(String key, String type, Setting setting) {
        Optional<SettingText> found = sources.find(key)
                .or(() -> setting.defaultText().map(text -> SettingText.ofDefault(text)));
        if (found.isEmpty()) {
            if (setting.shape() == Shape.OPTIONAL) return Optional.empty();
            return error(type, key + " (" + setting.typeName() + ") is missing; looked at "
                    + sources.searchedFor(key));
        }
        SettingText text = found.get();
        if (text.isUndecodable()) return error(type, text.undecodable(key) + " or the file");
        return switch (SettingConverter.convert(setting, text.value())) {
            case SettingConverter.Result.Valid(Object value) -> value;
            case SettingConverter.Result.Invalid(String reason) -> error(type, key + " in " + text.source() + " " + reason);
        };
    }

    private Object error(String type, String text) {
        errors.add(new ConfigurationException.Error(Optional.of(type), text));
        return null;
    }

    /**
     * Calls code of the application, which can throw any exception and can put a value in its message. Only a fatal error of
     * the JVM ends the creation of the other records.
     */
    private Object attempt(String prefix, String type, Supplier<Object> attempt) {
        try {
            return attempt.get();
        } catch (Throwable failure) {
            throwIfFatal(failure);
            Throwable reported = failure instanceof ExceptionInInitializerError && failure.getCause() != null
                    ? failure.getCause() : failure;
            return error(type, type + " (prefix " + prefix + ") threw " + reported.getClass().getName() + placeOf(reported)
                    + "; its message is left out because it can contain a value");
        }
    }

    /** Where the application threw the exception. An exception can fail to give its stack trace. */
    private static String placeOf(Throwable failure) {
        try {
            return Stream.of(failure.getStackTrace()).filter(SettingsReader::isInApplication).findFirst()
                    .map(frame -> " at " + frame.getFileName() + ":" + frame.getLineNumber()).orElse("");
        } catch (Throwable broken) {
            throwIfFatal(broken);
            return "";
        }
    }

    private static void throwIfFatal(Throwable failure) {
        if (failure instanceof VirtualMachineError fatal && !(failure instanceof StackOverflowError)) throw fatal;
    }

    /** Classes of the JDK are in named modules. */
    private static boolean isInApplication(StackTraceElement frame) {
        return frame.getModuleName() == null && frame.getFileName() != null && frame.getLineNumber() > 0
                && !frame.getClassName().startsWith(FRAMEWORK_PACKAGE) && !frame.getFileName().equals(GENERATED_FILE);
    }
}
