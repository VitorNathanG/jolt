package jolt.model;

import java.util.List;
import java.util.Objects;

/** The objects of a module in the order of their declarations, and the package in which classes for it are generated. */
public record ModuleModel(String module, String mainPackage, List<ObjectModel> objects) {
    /** Simple name of the class that is generated in the main package of each module. */
    public static final String BOOTSTRAP = "JoltModuleBootstrap";

    public ModuleModel {
        Objects.requireNonNull(module);
        Objects.requireNonNull(mainPackage);
        objects = List.copyOf(objects);
    }

    /** Name of the generated class that creates the objects of a module. */
    public String bootstrap() { return bootstrapIn(mainPackage); }

    /** Name of this class for a module with the main package. */
    public static String bootstrapIn(String mainPackage) { return mainPackage + "." + BOOTSTRAP; }

    /** Name of the method of this class that creates the object at an index of the model. */
    public static String factoryOf(int index) { return "create" + index; }
}
