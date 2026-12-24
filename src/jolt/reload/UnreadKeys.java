package jolt.reload;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import jolt.config.SettingSources;
import jolt.model.ModuleModel;

/** Warns about keys in the configuration file that nothing reads, but not again while they stay the same. */
final class UnreadKeys {
    private final Consumer<String> log;
    private Set<String> previous = Set.of();

    UnreadKeys(Consumer<String> log) { this.log = log; }

    /** A held module takes part with its running version, if there is one. */
    void check(SettingSources sources, Collection<ModuleModel> models, Set<String> held) {
        Set<String> read = models.stream().flatMap(model -> ChangedSettings.keysOf(model).stream())
                .collect(Collectors.toSet());
        SortedMap<String, String> warnings = sources.unreadKeys(read);
        if (!warnings.keySet().equals(previous))
            warnings.forEach((key, warning) -> log.accept(warning + ownerOf(key, models, held)));
        previous = Set.copyOf(warnings.keySet());
    }

    private static String ownerOf(String key, Collection<ModuleModel> models, Set<String> held) {
        List<String> owners = models.stream().filter(model -> held.contains(model.module()))
                .filter(model -> ChangedSettings.keysOf(model).stream()
                        .anyMatch(read -> key.startsWith(SettingSources.prefixOf(read))))
                .map(ModuleModel::module).toList();
        return owners.isEmpty() ? "" : runningVersionOf(owners);
    }

    /** Follows a message about modules whose edits are not applied. */
    static String runningVersionOf(List<String> modules) { return " (running version of " + modules + ")"; }
}
