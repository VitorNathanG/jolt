package jolt.reload;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;
import jolt.compile.SourceContent;
import jolt.config.SettingSources;
import jolt.model.Dependency;
import jolt.model.ModuleModel;
import jolt.model.ObjectModel;
import jolt.model.ObjectModel.Resource;
import jolt.model.ObjectModel.SourceClass;
import jolt.model.SettingModel;

/**
 * What a reload does with the provided resources, by their names. One that is replaced is only among those that are opened.
 */
record ResourceChanges(SortedSet<String> reused, SortedSet<String> opened, SortedSet<String> removed) {
    /** The models and settings of one version of the application, and the directory with the classes of each module. */
    record Version(Collection<ModuleModel> models, SettingSources settings, Function<String, Path> outputs) {
        private Map<String, ObjectModel> objects() {
            Map<String, ObjectModel> objects = new HashMap<>();
            for (ModuleModel module : models) module.objects().forEach(object -> objects.put(object.name(), object));
            return objects;
        }
    }

    static ResourceChanges between(Version before, Version after) throws IOException {
        Map<String, ObjectModel> running = before.objects();
        Map<String, ObjectModel> candidate = after.objects();
        ResourceChanges changes = new ResourceChanges(new TreeSet<>(), new TreeSet<>(), new TreeSet<>());
        for (ObjectModel object : candidate.values()) {
            if (!(object.kind() instanceof Resource resource)) continue;
            boolean reused = running.containsKey(object.name())
                    && running.get(object.name()).kind() instanceof Resource previous
                    && hasSameSources(previous, resource, before, after)
                    && hasSameSettings(resource, candidate, before.settings(), after.settings());
            (reused ? changes.reused : changes.opened).add(object.name());
        }
        for (ObjectModel object : running.values())
            if (object.kind() instanceof Resource && !candidate.containsKey(object.name())) changes.removed.add(object.name());
        return changes;
    }

    private static boolean hasSameSources(Resource previous, Resource next, Version before, Version after) throws IOException {
        // The first source is that of the method, and a class in another module differs too.
        if (!previous.sources().equals(next.sources())) return false;
        for (SourceClass source : next.sources())
            if (!SourceContent.isEqual(source.name(), before.outputs().apply(source.module()),
                    after.outputs().apply(source.module()))) return false;
        return true;
    }

    /** Records with the same sources have the same keys. */
    private static boolean hasSameSettings(Resource resource, Map<String, ObjectModel> objects, SettingSources before,
                                           SettingSources after) {
        List<String> keys = resource.records().stream().map(Dependency::type).map(objects::get)
                .flatMap(record -> record.settings().stream()).map(SettingModel::key).toList();
        return keys.stream().allMatch(key -> ChangedSettings.textOf(key, before).equals(ChangedSettings.textOf(key, after)));
    }

    /**
     * The changes of a reload that recreates the given modules. A resource whose type arguments name a class of one is not
     * reused, because it can have objects of the replaced class.
     */
    ResourceChanges recreating(Set<String> modules, Collection<ModuleModel> candidate) {
        ResourceChanges changes = new ResourceChanges(new TreeSet<>(reused), new TreeSet<>(opened), removed);
        for (ModuleModel module : candidate)
            for (ObjectModel object : module.objects())
                if (reused.contains(object.name()) && object.kind() instanceof Resource resource
                        && !Collections.disjoint(resource.argumentModules(), modules)) {
                    changes.reused.remove(object.name());
                    changes.opened.add(object.name());
                }
        return changes;
    }

    /** Whether each resource stays the same object. */
    boolean isEmpty() { return opened.isEmpty() && removed.isEmpty(); }

    @Override
    public String toString() { return "provided resources: reused=" + reused + ", opened=" + opened + ", removed=" + removed; }
}
