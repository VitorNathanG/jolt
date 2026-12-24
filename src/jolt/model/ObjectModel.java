package jolt.model;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * An object by its name in the application, with the {@link Class#getName} of the application class for which it was generated
 * or that declares it, and the interfaces by which others can ask for it. The name is that of its class, or for a resource
 * that of the class with its method, # and the name of the method.
 */
public record ObjectModel(String name, String origin, List<String> interfaces, Kind kind) {
    public sealed interface Kind {}

    /** A service, a controller or generated routes, with the dependencies of its constructor in order. */
    public record Component(List<Dependency> dependencies) implements Kind {
        public Component { dependencies = List.copyOf(dependencies); }
    }

    /** A record with one setting for each parameter of its constructor. */
    public record Configuration(List<SettingModel> settings) implements Kind {
        public Configuration { settings = List.copyOf(settings); }
    }

    /**
     * The result of a method, with its declared type, written as in a {@link Dependency}, and the records that the method
     * receives. The source files of the given classes decide whether a reload can keep the object, and so do the modules
     * whose classes the type arguments name.
     */
    public record Resource(String type, List<Dependency> records, List<SourceClass> sources, Set<String> argumentModules)
            implements Kind {
        public Resource {
            Objects.requireNonNull(type);
            records = List.copyOf(records);
            sources = List.copyOf(sources);
            argumentModules = Set.copyOf(argumentModules);
        }
    }

    /** A class of the application by its {@link Class#getName}. */
    public record SourceClass(String module, String name) {
        public SourceClass {
            Objects.requireNonNull(module);
            Objects.requireNonNull(name);
        }
    }

    public ObjectModel {
        Objects.requireNonNull(name);
        Objects.requireNonNull(origin);
        Objects.requireNonNull(kind);
        interfaces = List.copyOf(interfaces);
    }

    /** The objects that must exist before this one. A configuration record needs none. */
    public List<Dependency> dependencies() {
        return switch (kind) {
            case Component component -> component.dependencies();
            case Resource resource -> resource.records();
            case Configuration _ -> List.of();
        };
    }

    /** What the object itself reads from the configuration. */
    public List<SettingModel> settings() {
        return kind instanceof Configuration configuration ? configuration.settings() : List.of();
    }
}
