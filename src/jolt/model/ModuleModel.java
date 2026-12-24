package jolt.model;

import java.util.List;
import java.util.Objects;

/** The objects of a module in the order of their declarations. */
public record ModuleModel(String module, List<ObjectModel> objects) {
    public ModuleModel {
        Objects.requireNonNull(module);
        objects = List.copyOf(objects);
    }
}
