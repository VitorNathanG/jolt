package jolt.model;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Decides which objects satisfy each dependency of a whole application, and the order in which to create objects. */
public final class ObjectGraph {
    private final Map<String, ObjectModel> objects = new LinkedHashMap<>();
    /** Module of each object. */
    private final Map<String, String> owners = new HashMap<>();
    private final Map<String, List<String>> implementations = new HashMap<>();
    /** The names of the resources by the text of their type, if it is a class. Others are among the implementations. */
    private final Map<String, List<String>> resourcesByClass = new HashMap<>();
    private final List<String> creationOrder;

    /**
     * Fails with a {@link WiringException} that has every dependency on one object for which there is none or several and
     * every setting that cannot be distinguished from another one, or else the first cycle.
     */
    public ObjectGraph(List<ModuleModel> modules) {
        for (ModuleModel module : modules) module.objects().forEach(object -> add(object, module.module()));
        implementations.values().forEach(Collections::sort);
        resourcesByClass.values().forEach(Collections::sort);

        List<WiringException.Error> errors = new ArrayList<>();
        for (ObjectModel object : objects.values())
            for (Dependency dependency : object.dependencies()) requireTargets(dependency, object, owners.get(object.name()), errors);
        requireDistinctVariables(errors);
        if (!errors.isEmpty()) throw new WiringException(errors);

        CreationOrder order = new CreationOrder(objects.values(), this::targetsOf);
        order.cycle().ifPresent(cycle -> {
            ObjectModel first = objects.get(cycle.names().getFirst());
            throw new WiringException(List.of(
                    errorAt(first.dependencies().get(cycle.dependency()), owners.get(first.name()), cycle.toString())));
        });
        creationOrder = Stream.concat(namesOf(ObjectModel.Resource.class).stream(), order.names().stream()
                .filter(name -> objects.get(name).kind() instanceof ObjectModel.Component)).toList();
    }

    /** The names of all objects in the order of the modules and their declarations. */
    public List<String> names() { return List.copyOf(objects.keySet()); }

    /** The names of the configuration records in the order of {@link #names}. They are created before all other objects. */
    public List<String> configurations() {
        return namesOf(ObjectModel.Configuration.class);
    }

    private List<String> namesOf(Class<? extends ObjectModel.Kind> kind) {
        return objects.values().stream().filter(object -> kind.isInstance(object.kind())).map(ObjectModel::name).toList();
    }

    /** The names of all other objects: the resources, and then each one after its dependencies. */
    public List<String> creationOrder() { return creationOrder; }

    /** Name of the only object for a class on which some object depends. */
    public String objectOf(String type) { return objects.containsKey(type) ? type : resourcesByClass.get(type).getFirst(); }

    /** Name of the only object that implements an interface on which some object depends. */
    public String implementationOf(String type) { return implementations.get(type).getFirst(); }

    /** Names of all objects that implement an interface, in their order. */
    public List<String> implementationsOf(String type) { return implementations.getOrDefault(type, List.of()); }

    /** The objects that one parameter receives: exactly one, or a list of any number. */
    public record Targets(boolean list, List<String> names) {
        public Targets { names = List.copyOf(names); }
    }

    /** The objects for each parameter with which an object is created, in order. */
    public List<Targets> targetsFor(String name) {
        return objects.get(name).dependencies().stream()
                .map(dependency -> new Targets(dependency.kind() == Dependency.Kind.ALL, targetsOf(dependency)))
                .toList();
    }

    /**
     * The objects for each parameter of a consumer that is no object of the application, such as a test. The module has the
     * source with the consumer. Fails with a {@link WiringException} if an object is missing or not clear.
     */
    public List<Targets> targetsFor(ObjectModel consumer, String module) {
        List<WiringException.Error> errors = new ArrayList<>();
        for (Dependency dependency : consumer.dependencies()) requireTargets(dependency, consumer, module, errors);
        if (!errors.isEmpty()) throw new WiringException(errors);
        return consumer.dependencies().stream()
                .map(dependency -> new Targets(dependency.kind() == Dependency.Kind.ALL, targetsOf(dependency)))
                .toList();
    }

    /** The given objects and all that they need, in an order in which they can be created, with the records first. */
    public List<String> closureOf(Collection<String> names) {
        Set<String> needed = new HashSet<>();
        Deque<String> pending = new ArrayDeque<>(names);
        while (!pending.isEmpty()) {
            String name = pending.pop();
            if (needed.add(name)) targetsFor(name).forEach(targets -> pending.addAll(targets.names()));
        }
        return Stream.concat(configurations().stream(), creationOrder.stream()).filter(needed::contains).toList();
    }

    public String moduleOf(String name) { return owners.get(name); }

    public boolean isConfiguration(String name) { return objects.get(name).kind() instanceof ObjectModel.Configuration; }

    /** For each module with direct parameters, the modules whose objects they receive, except resources. */
    public Map<String, Set<String>> directDependencies() {
        Map<String, Set<String>> direct = new HashMap<>();
        for (ObjectModel object : objects.values())
            for (Dependency dependency : object.dependencies())
                if (dependency.kind() == Dependency.Kind.DIRECT && !isResource(implementationOf(dependency.type())))
                    direct.computeIfAbsent(owners.get(object.name()), ignored -> new HashSet<>())
                            .add(owners.get(implementationOf(dependency.type())));
        return direct;
    }

    /** The modules with an object that receives one of the given resources itself. */
    public Set<String> directConsumersOf(Set<String> names) {
        Set<String> modules = new HashSet<>();
        for (ObjectModel object : objects.values())
            for (Dependency dependency : object.dependencies())
                if (switch (dependency.kind()) {
                    case CLASS, DIRECT -> names.contains(targetsOf(dependency).getFirst());
                    case INTERFACE, ALL -> false;
                }) modules.add(owners.get(object.name()));
        return modules;
    }

    public boolean isResource(String name) { return objects.get(name).kind() instanceof ObjectModel.Resource; }

    private void add(ObjectModel object, String module) {
        if (objects.putIfAbsent(object.name(), object) != null)
            throw new IllegalStateException("duplicate object " + object.name());
        owners.put(object.name(), module);
        for (String type : object.interfaces())
            implementations.computeIfAbsent(type, ignored -> new ArrayList<>()).add(object.name());
        if (object.kind() instanceof ObjectModel.Resource resource && object.interfaces().isEmpty())
            resourcesByClass.computeIfAbsent(resource.type(), ignored -> new ArrayList<>()).add(object.name());
    }

    /** One variable must not have the text of two settings. */
    private void requireDistinctVariables(List<WiringException.Error> errors) {
        record Use(SettingModel setting, String name) {}
        Map<String, Use> uses = new HashMap<>();
        for (ObjectModel object : objects.values())
            for (SettingModel setting : object.settings()) {
                Use first = uses.putIfAbsent(setting.variable(), new Use(setting, object.name()));
                if (first != null && !first.setting().key().equals(setting.key()))
                    errors.add(new WiringException.Error(owners.get(object.name()), "the settings " + first.setting().key()
                            + " of " + first.name() + " and " + setting.key() + " of " + object.name()
                            + " have the same variable " + setting.variable(), setting.position()));
            }
    }

    private void requireTargets(Dependency dependency, ObjectModel consumer, String module,
                                List<WiringException.Error> errors) {
        String type = dependency.type();
        switch (dependency.kind()) {
            case CLASS -> {
                if (objects.containsKey(type)) return;
                List<String> found = resourcesByClass.getOrDefault(type, List.of());
                if (found.isEmpty())
                    errors.add(errorAt(dependency, module, "no bean of type " + type + " required by " + consumer.origin()
                            + dependency.remedyText()));
                if (found.size() > 1)
                    errors.add(errorAt(dependency, module, "several resources have the type " + type + " required by "
                            + consumer.origin() + ": " + String.join(", ", found)
                            + "; give them different result types or keep only one"));
            }
            case INTERFACE, DIRECT -> {
                List<String> found = implementationsOf(type);
                if (found.isEmpty())
                    errors.add(errorAt(dependency, module,
                            "no bean implements " + type + " required by " + consumer.origin() + dependency.remedyText()));
                if (found.size() > 1)
                    errors.add(errorAt(dependency, module, "several beans implement " + type + " required by "
                            + consumer.origin() + ": " + String.join(", ", found)));
            }
            case ALL -> {}
        }
    }

    private static WiringException.Error errorAt(Dependency dependency, String module, String message) {
        return new WiringException.Error(module, message, dependency.position());
    }

    private List<String> targetsOf(Dependency dependency) {
        return switch (dependency.kind()) {
            case CLASS -> List.of(objectOf(dependency.type()));
            case INTERFACE, DIRECT -> List.of(implementationOf(dependency.type()));
            case ALL -> implementationsOf(dependency.type());
        };
    }
}
