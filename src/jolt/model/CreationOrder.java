package jolt.model;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Orders objects depth-first: each one after its dependencies, and otherwise in the given order. The search stops at
 * the first cycle.
 */
public final class CreationOrder {
    /** The types of the objects, and the index of the first dependency of the first object that leads to the second. */
    public record Cycle(List<String> types, int dependency) {
        /** Describes the cycle in a message. */
        @Override
        public String toString() {
            return "dependency cycle between objects: " + Stream.concat(types.stream(), Stream.of(types.getFirst()))
                    .collect(Collectors.joining(" -> "));
        }
    }

    private final Map<String, ObjectModel> objects = new LinkedHashMap<>();
    private final Function<Dependency, List<String>> targets;
    private final Set<String> ordered = new LinkedHashSet<>();
    private Optional<Cycle> cycle = Optional.empty();

    /** The targets of a dependency are types of the objects. */
    public CreationOrder(Collection<ObjectModel> objects, Function<Dependency, List<String>> targets) {
        this.targets = targets;
        objects.forEach(object -> this.objects.put(object.type(), object));
        for (ObjectModel object : objects)
            if (cycle.isEmpty()) visit(object.type(), new LinkedHashMap<>());
    }

    public Optional<Cycle> cycle() { return cycle; }

    /** The types of all objects if there is no cycle. */
    List<String> types() { return List.copyOf(ordered); }

    /** The path has the objects that wait for this one, each with the index of the dependency that led here. */
    private void visit(String type, SequencedMap<String, Integer> path) {
        if (ordered.contains(type)) return;
        if (path.containsKey(type)) {
            cycle = Optional.of(new Cycle(
                    path.keySet().stream().dropWhile(waiting -> !waiting.equals(type)).toList(), path.get(type)));
            return;
        }
        List<Dependency> dependencies = objects.get(type).dependencies();
        for (int index = 0; index < dependencies.size(); index++) {
            path.put(type, index);
            for (String target : targets.apply(dependencies.get(index))) {
                visit(target, path);
                if (cycle.isPresent()) return;
            }
        }
        path.remove(type);
        ordered.add(type);
    }
}
