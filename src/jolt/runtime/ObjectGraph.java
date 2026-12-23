package jolt.runtime;

import jolt.spi.Dependency;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.Set;

/** Decides which object satisfies each dependency of a whole application, and the order in which to create objects. */
final class ObjectGraph {
    /** An object by its class name, with every interface that it implements and its constructor dependencies in order. */
    record Node(String type, List<String> interfaces, List<Dependency> dependencies) {
        Node {
            interfaces = List.copyOf(interfaces);
            dependencies = List.copyOf(dependencies);
        }
    }

    private final Map<String, Node> nodes = new LinkedHashMap<>();
    private final Map<String, List<String>> implementations = new HashMap<>();
    private final Set<String> ordered = new LinkedHashSet<>();

    /** Fails if a dependency has no object, an interface has several implementations, or objects need each other. */
    ObjectGraph(Collection<Node> objects) {
        for (Node object : objects) {
            if (nodes.putIfAbsent(object.type(), object) != null)
                throw new IllegalStateException("duplicate bean type " + object.type());
            for (String type : object.interfaces())
                implementations.computeIfAbsent(type, ignored -> new ArrayList<>()).add(object.type());
        }
        for (Node object : nodes.values())
            for (Dependency dependency : object.dependencies()) requireOne(dependency, object.type());
        for (Node object : nodes.values()) visit(object, new LinkedHashSet<>());
    }

    boolean contains(String type) { return nodes.containsKey(type); }

    /** Every object after its dependencies, and otherwise in the given order. */
    List<String> creationOrder() { return List.copyOf(ordered); }

    /** Name of the class that implements an interface on which some object depends. */
    String implementationOf(String type) { return implementations.get(type).getFirst(); }

    private void requireOne(Dependency dependency, String consumer) {
        switch (dependency) {
            case Dependency.OnClass(Class<?> type) -> {
                if (!nodes.containsKey(type.getName()))
                    throw new IllegalStateException("no bean of type " + type.getName() + " required by " + consumer);
            }
            case Dependency.OnInterface(String type) -> {
                List<String> found = implementations.getOrDefault(type, List.of());
                if (found.isEmpty())
                    throw new IllegalStateException("no bean implements " + type + " required by " + consumer);
                if (found.size() > 1)
                    throw new IllegalStateException("several beans implement " + type + " required by " + consumer
                            + ": " + String.join(", ", found));
            }
        }
    }

    private void visit(Node object, SequencedSet<String> path) {
        if (ordered.contains(object.type())) return;
        if (!path.add(object.type())) {
            List<String> cycle = path.stream().dropWhile(type -> !type.equals(object.type())).toList();
            throw new IllegalStateException("dependency cycle between objects: " + String.join(" -> ", cycle)
                    + " -> " + object.type());
        }
        for (Dependency dependency : object.dependencies()) visit(nodes.get(targetOf(dependency)), path);
        path.remove(object.type());
        ordered.add(object.type());
    }

    private String targetOf(Dependency dependency) {
        return switch (dependency) {
            case Dependency.OnClass(Class<?> type) -> type.getName();
            case Dependency.OnInterface(String type) -> implementationOf(type);
        };
    }
}
