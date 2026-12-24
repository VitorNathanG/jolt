package jolt.runtime;

import jolt.spi.Dependency;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.Set;

/** Decides which objects satisfy each dependency of a whole application, and the order in which to create objects. */
final class ObjectGraph {
    /**
     * An object by its class name, with the class for which it was generated, the interfaces by which others can ask
     * for it, and its constructor dependencies in order.
     */
    record Node(String type, String origin, List<String> interfaces, List<Dependency> dependencies) {
        Node {
            interfaces = List.copyOf(interfaces);
            dependencies = List.copyOf(dependencies);
        }
    }

    private final Map<String, Node> nodes = new LinkedHashMap<>();
    private final Map<String, List<String>> implementations = new HashMap<>();
    private final Set<String> ordered = new LinkedHashSet<>();

    /** Fails if a dependency on one object has none or several, or if objects need each other. */
    ObjectGraph(Collection<Node> objects) {
        for (Node object : objects) {
            if (nodes.putIfAbsent(object.type(), object) != null)
                throw new IllegalStateException("duplicate bean type " + object.type());
            for (String type : object.interfaces())
                implementations.computeIfAbsent(type, ignored -> new ArrayList<>()).add(object.type());
        }
        implementations.values().forEach(Collections::sort);
        for (Node object : nodes.values())
            for (Dependency dependency : object.dependencies()) requireTargets(dependency, object.origin());
        for (Node object : nodes.values()) visit(object, new LinkedHashSet<>());
    }

    /** Every object after its dependencies, and otherwise in the given order. */
    List<String> creationOrder() { return List.copyOf(ordered); }

    /** Name of the only class that implements an interface on which some object depends. */
    String implementationOf(String type) { return implementations.get(type).getFirst(); }

    /** Names of all classes that implement an interface, in their order. */
    List<String> implementationsOf(String type) { return implementations.getOrDefault(type, List.of()); }

    private void requireTargets(Dependency dependency, String consumer) {
        switch (dependency) {
            case Dependency.OnClass(Class<?> type) -> {
                if (!nodes.containsKey(type.getName()))
                    throw new IllegalStateException("no bean of type " + type.getName() + " required by " + consumer);
            }
            case Dependency.OnInterface(String type) -> requireOne(type, consumer);
            case Dependency.OnDirect(String type) -> requireOne(type, consumer);
            case Dependency.OnAll all -> {}
        }
    }

    private void requireOne(String type, String consumer) {
        List<String> found = implementationsOf(type);
        if (found.isEmpty())
            throw new IllegalStateException("no bean implements " + type + " required by " + consumer);
        if (found.size() > 1)
            throw new IllegalStateException("several beans implement " + type + " required by " + consumer
                    + ": " + String.join(", ", found));
    }

    private void visit(Node object, SequencedSet<String> path) {
        if (ordered.contains(object.type())) return;
        if (!path.add(object.type())) {
            List<String> cycle = path.stream().dropWhile(type -> !type.equals(object.type())).toList();
            throw new IllegalStateException("dependency cycle between objects: " + String.join(" -> ", cycle)
                    + " -> " + object.type());
        }
        for (Dependency dependency : object.dependencies())
            for (String target : targetsOf(dependency)) visit(nodes.get(target), path);
        path.remove(object.type());
        ordered.add(object.type());
    }

    private List<String> targetsOf(Dependency dependency) {
        return switch (dependency) {
            case Dependency.OnClass(Class<?> type) -> List.of(type.getName());
            case Dependency.OnInterface(String type) -> List.of(implementationOf(type));
            case Dependency.OnDirect(String type) -> List.of(implementationOf(type));
            case Dependency.OnAll(String type) -> implementationsOf(type);
        };
    }
}
