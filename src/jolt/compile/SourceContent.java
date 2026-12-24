package jolt.compile;

import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.attribute.SourceFileAttribute;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Compares what the compiler made of one source file, including the code of all methods. */
public final class SourceContent {
    private static final ClassTransform WITHOUT_FILE_NAME = (type, element) -> {
        if (!(element instanceof SourceFileAttribute)) type.with(element);
    };

    private SourceContent() {}

    /**
     * Whether the source file of a class has the same content in two outputs of its module, apart from its own name and data
     * for debuggers. The class must exist in both.
     */
    public static boolean isEqual(String className, Path first, Path second) throws IOException {
        if (first.equals(second)) return true;
        Map<String, byte[]> before = classesWith(className, first);
        Map<String, byte[]> after = classesWith(className, second);
        return before.keySet().equals(after.keySet()) && before.entrySet().stream()
                .allMatch(type -> Arrays.equals(type.getValue(), after.get(type.getKey())));
    }

    /** All classes from the source file of a class. They are in the directory of their package. */
    private static Map<String, byte[]> classesWith(String className, Path output) throws IOException {
        Path file = CompiledClasses.fileOf(className, output);
        String source = sourceOf(ModuleFingerprint.CLASS_FILE.parse(file)).orElseThrow();
        List<Path> files;
        try (Stream<Path> found = Files.list(file.getParent())) {
            files = found.filter(CompiledClasses::isClassFile).toList();
        }
        Map<String, byte[]> classes = new TreeMap<>();
        for (Path candidate : files) {
            ClassModel type = ModuleFingerprint.CLASS_FILE.parse(candidate);
            if (sourceOf(type).filter(source::equals).isPresent())
                classes.put(CompiledClasses.binaryName(output, candidate),
                        ModuleFingerprint.CLASS_FILE.transformClass(type, WITHOUT_FILE_NAME));
        }
        return classes;
    }

    /** Generated classes and the module declaration of Jolt have none. */
    private static Optional<String> sourceOf(ClassModel type) {
        return type.findAttribute(Attributes.sourceFile()).map(attribute -> attribute.sourceFile().stringValue());
    }
}
