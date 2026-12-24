package jolt.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Decides which objects satisfy each dependency of a whole application, and the order in which to create objects. */
public final class ObjectGraph {
    private final Map<String, ObjectModel> objects = new LinkedHashMap<>();
    /** Module of each object. */
    private final Map<String, String> owners = new HashMap<>();
    private final Map<String, List<String>> implementations = new HashMap<>();
    private final List<String> creationOrder;

    /**
     * Fails with a {@link WiringException} that has every dependency on one object for which there is none or several,
     * or else the first cycle.
     */
    public ObjectGraph(List<ModuleModel> modules) {
        for (ModuleModel module : modules) module.objects().forEach(object -> add(object, module.module()));
        implementations.values().forEach(Collections::sort);

        List<WiringException.Error> errors = new ArrayList<>();
        for (ObjectModel object : objects.values())
            for (Dependency dependency : object.dependencies()) requireTargets(dependency, object, errors);
        if (!errors.isEmpty()) throw new WiringException(errors);

        CreationOrder order = new CreationOrder(objects.values(), this::targetsOf);
        order.cycle().ifPresent(cycle -> {
            ObjectModel first = objects.get(cycle.types().getFirst());
            throw new WiringException(List.of(
                    errorAt(first.dependencies().get(cycle.dependency()), first, cycle.toString())));
        });
        creationOrder = order.types();
    }

    /** The types of all objects in the order of the modules and their declarations. */
    public List<String> types() { return List.copyOf(objects.keySet()); }

    /** The types of all objects, each after its dependencies, and otherwise in the order of {@link #types}. */
    public List<String> creationOrder() { return creationOrder; }

    /** Type of the only object that implements an interface on which some object depends. */
    public String implementationOf(String type) { return implementations.get(type).getFirst(); }

    /** Types of all objects that implement an interface, in their order. */
    public List<String> implementationsOf(String type) { return implementations.getOrDefault(type, List.of()); }

    /** The objects that one constructor parameter receives: exactly one, or a list of any number. */
    public record Targets(boolean list, List<String> types) {
        public Targets { types = List.copyOf(types); }
    }

    /** The objects for each constructor parameter of an object, in order. */
    public List<Targets> targetsFor(String type) {
        return objects.get(type).dependencies().stream()
                .map(dependency -> new Targets(dependency.kind() == Dependency.Kind.ALL, targetsOf(dependency)))
                .toList();
    }

    /** For each module with direct parameters, the modules whose objects they receive. */
    public Map<String, Set<String>> directDependencies() {
        Map<String, Set<String>> direct = new HashMap<>();
        for (ObjectModel object : objects.values())
            for (Dependency dependency : object.dependencies())
                if (dependency.kind() == Dependency.Kind.DIRECT)
                    direct.computeIfAbsent(owners.get(object.type()), ignored -> new HashSet<>())
                            .add(owners.get(implementationOf(dependency.type())));
        return direct;
    }

    private void add(ObjectModel object, String module) {
        if (objects.putIfAbsent(object.type(), object) != null)
            throw new IllegalStateException("duplicate bean type " + object.type());
        owners.put(object.type(), module);
        for (String type : object.interfaces())
            implementations.computeIfAbsent(type, ignored -> new ArrayList<>()).add(object.type());
    }

    private void requireTargets(Dependency dependency, ObjectModel consumer, List<WiringException.Error> errors) {
        String type = dependency.type();
        switch (dependency.kind()) {
            case CLASS -> {
                if (!objects.containsKey(type))
                    errors.add(errorAt(dependency, consumer,
                            "no bean of type " + type + " required by " + consumer.origin()));
            }
            case INTERFACE, DIRECT -> {
                List<String> found = implementationsOf(type);
                if (found.isEmpty())
                    errors.add(errorAt(dependency, consumer,
                            "no bean implements " + type + " required by " + consumer.origin()));
                if (found.size() > 1)
                    errors.add(errorAt(dependency, consumer, "several beans implement " + type + " required by "
                            + consumer.origin() + ": " + String.join(", ", found)));
            }
            case ALL -> {}
        }
    }

    private WiringException.Error errorAt(Dependency dependency, ObjectModel consumer, String message) {
        return new WiringException.Error(owners.get(consumer.type()), message, dependency.position());
    }

    private List<String> targetsOf(Dependency dependency) {
        return switch (dependency.kind()) {
            case CLASS -> List.of(dependency.type());
            case INTERFACE, DIRECT -> List.of(implementationOf(dependency.type()));
            case ALL -> implementationsOf(dependency.type());
        };
    }
}
