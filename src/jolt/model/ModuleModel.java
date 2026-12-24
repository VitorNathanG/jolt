package jolt.model;

import java.util.List;
import java.util.Objects;

/** The objects of a module in the order of their declarations. */
public record ModuleModel(String module, List<ObjectModel> objects) {
    /** Simple name of the class that is generated in the package with the name of each module. */
    public static final String BOOTSTRAP = "JoltModuleBootstrap";

    public ModuleModel {
        Objects.requireNonNull(module);
        objects = List.copyOf(objects);
    }

    /** Name of the generated class that creates the objects of a module. */
    public static String bootstrapOf(String module) { return module + "." + BOOTSTRAP; }

    /** Name of the method of this class that creates the object at an index of the model in a release. */
    public static String factoryOf(int index) { return "create" + index; }
}
