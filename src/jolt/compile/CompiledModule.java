package jolt.compile;

import jolt.model.ModuleModel;

import java.nio.file.Path;

/** The output directory of a compiled module, with what its classes and objects are. */
public record CompiledModule(Path output, ModuleFingerprint fingerprint, ModuleModel model) {
    /** The same module after its output was moved. */
    public CompiledModule movedTo(Path newOutput) { return new CompiledModule(newOutput, fingerprint, model); }
}
