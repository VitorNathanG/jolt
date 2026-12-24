package jolt.reload;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jolt.compile.CompiledModule;
import jolt.config.SettingSources;
import jolt.model.ModuleModel;
import jolt.source.ApplicationGraph;
import jolt.source.SourceChanges;

/**
 * A version that a reload tries to apply.
 *
 * @param changes the differences between the sources of the running version and the graph
 * @param held modules with edits that are not in the graph
 */
record Candidate<V>(ActiveState<V> current, ApplicationGraph graph, SourceChanges changes, SettingSources settings,
                    Set<String> held) {
    /** The models of all modules in order. Those that are not staged have their running ones. */
    List<ModuleModel> models(Map<String, CompiledModule> staged) {
        return graph.order().stream()
                .map(module -> staged.containsKey(module) ? staged.get(module) : current.layers().compiledOf(module))
                .map(CompiledModule::model).toList();
    }

    /** Compares the resources. The outputs of the staged modules must still be where they were compiled. */
    ResourceChanges changedResources(Map<String, CompiledModule> staged) throws IOException {
        List<ModuleModel> running = current.graph().order().stream()
                .map(module -> current.layers().compiledOf(module).model()).toList();
        return ResourceChanges.between(
                new ResourceChanges.Version(running, current.settings(), current.layers()::outputOf),
                new ResourceChanges.Version(models(staged), settings, module -> staged.containsKey(module)
                        ? staged.get(module).output() : current.layers().outputOf(module)));
    }

    /** A new module is recreated in any case, so it does not count. */
    ChangedSettings changedSettings(Collection<ModuleModel> models) {
        return ChangedSettings.between(current.settings(), settings,
                models.stream().filter(model -> current.graph().names().contains(model.module())).toList());
    }

    /** What to add to a message about a record if its module is held back. */
    String heldOwnerOf(Optional<String> record, List<ModuleModel> models) {
        List<String> owners = models.stream().filter(model -> held.contains(model.module()))
                .filter(model -> model.objects().stream().anyMatch(object -> record.filter(object.name()::equals).isPresent()))
                .map(ModuleModel::module).toList();
        return owners.isEmpty() ? "" : UnreadKeys.runningVersionOf(owners);
    }
}
