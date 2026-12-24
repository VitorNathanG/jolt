package jolt.wiring;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Collects the errors of a module, which prevent the generation. */
final class ModuleErrors {
    private final PositionReader positions;
    private final List<ModuleWiring.Error> errors = new ArrayList<>();

    ModuleErrors(PositionReader positions) { this.positions = positions; }

    void add(Declaration declaration, String message) {
        errors.add(new ModuleWiring.Error(message, Optional.of(positions.nameOf(declaration))));
    }

    void addAtModule(String message) {
        errors.add(new ModuleWiring.Error(message, Optional.of(positions.ofModule())));
    }

    void addWithoutPosition(String message) { errors.add(new ModuleWiring.Error(message, Optional.empty())); }

    boolean isEmpty() { return errors.isEmpty(); }

    List<ModuleWiring.Error> all() { return List.copyOf(errors); }
}
