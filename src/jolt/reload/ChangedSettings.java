package jolt.reload;

import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import jolt.config.SettingSources;
import jolt.config.SettingText;
import jolt.model.ModuleModel;
import jolt.model.ObjectModel;
import jolt.model.SettingModel;

/** The modules whose configuration records get another text, and the keys that have it. */
record ChangedSettings(SortedSet<String> modules, SortedSet<String> keys) {
    /** Compares the texts themselves. The absence of one differs from every text, and its source does not matter. */
    static ChangedSettings between(SettingSources before, SettingSources after, Collection<ModuleModel> models) {
        SortedSet<String> modules = new TreeSet<>();
        SortedSet<String> keys = new TreeSet<>();
        for (ModuleModel model : models)
            for (String key : keysOf(model))
                if (!textOf(key, before).equals(textOf(key, after))) {
                    modules.add(model.module());
                    keys.add(key);
                }
        return new ChangedSettings(modules, keys);
    }

    static Set<String> keysOf(ModuleModel model) {
        Set<String> keys = new TreeSet<>();
        for (ObjectModel object : model.objects()) object.settings().stream().map(SettingModel::key).forEach(keys::add);
        return keys;
    }

    private static Optional<String> textOf(String key, SettingSources sources) {
        return sources.find(key).map(SettingText::value);
    }

    boolean isEmpty() { return modules.isEmpty(); }

    @Override public String toString() { return modules + " (" + String.join(", ", keys) + ")"; }
}
