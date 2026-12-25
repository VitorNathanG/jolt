package jolt.compile;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.FieldTransform;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.attribute.ConstantValueAttribute;
import java.lang.classfile.attribute.InnerClassInfo;
import java.lang.classfile.attribute.InnerClassesAttribute;
import java.lang.classfile.attribute.SourceFileAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Digests of a module's compiled classes and declaration, by binary class name, without the parts that can change while
 * existing objects and compiled importers stay valid. Modules with equal fingerprints can replace each other in place.
 *
 * <p>Only known replaceable parts are removed, so an unforeseen difference recreates the module instead of leaving old
 * values in use.
 */
public record ModuleFingerprint(Map<String, String> classDigests) {
    /** Regenerating stack maps would look application classes up in the framework's class loader, so they are dropped. */
    static final ClassFile CLASS_FILE = ClassFile.of(
            ClassFile.LineNumbersOption.DROP_LINE_NUMBERS,
            ClassFile.DebugElementsOption.DROP_DEBUG,
            ClassFile.StackMapsOption.DROP_STACK_MAPS,
            ClassFile.ConstantPoolSharingOption.NEW_POOL);

    private static final MethodTransform WITHOUT_CODE = (method, element) -> {
        if (!(element instanceof CodeModel)) method.with(element);
    };

    private static final FieldTransform WITHOUT_CONSTANT_VALUE = (field, element) -> {
        if (!(element instanceof ConstantValueAttribute)) field.with(element);
    };

    public ModuleFingerprint { classDigests = Map.copyOf(classDigests); }

    /** Reads every class file under a module's compilation output. */
    public static ModuleFingerprint of(Path outputDirectory) throws IOException {
        Map<String, String> digests = new HashMap<>();
        for (Path classFile : CompiledClasses.withDeclaration(outputDirectory))
            digests.put(CompiledClasses.binaryName(outputDirectory, classFile),
                    sha256(withoutReplaceableParts(Files.readAllBytes(classFile))));
        return new ModuleFingerprint(digests);
    }

    /** Whether the classes with accepted names are the same and have equal digests, without regard to the module declaration. */
    boolean hasSameClasses(ModuleFingerprint other, Predicate<String> accepted) {
        return classesWith(accepted).equals(other.classesWith(accepted));
    }

    private Map<String, String> classesWith(Predicate<String> accepted) {
        Map<String, String> classes = new HashMap<>(classDigests);
        classes.keySet().removeIf(name -> name.equals(CompiledClasses.DECLARATION_NAME) || !accepted.test(name));
        return classes;
    }

    private static byte[] withoutReplaceableParts(byte[] classFile) {
        ClassModel model = CLASS_FILE.parse(classFile);
        ClassTransform transform = (type, element) -> {
            switch (element) {
                case SourceFileAttribute _ -> {}
                case InnerClassesAttribute innerClasses -> {
                    List<InnerClassInfo> own = ownEntries(innerClasses, model.thisClass());
                    if (!own.isEmpty()) type.with(InnerClassesAttribute.of(own));
                }
                case FieldModel field when isPrivateStatic(field) -> type.transformField(field, WITHOUT_CONSTANT_VALUE);
                case MethodModel method when !isInitializer(method) -> type.transformMethod(method, WITHOUT_CODE);
                default -> type.with(element);
            }
        };
        return CLASS_FILE.transformClass(model, transform);
    }

    /**
     * Entries about the class itself or its direct members. A method body adds entries for other nested types it uses,
     * and decides the order of all of them.
     */
    private static List<InnerClassInfo> ownEntries(InnerClassesAttribute innerClasses, ClassEntry self) {
        String name = self.asInternalName();
        return innerClasses.classes().stream()
                .filter(entry -> entry.innerClass().asInternalName().equals(name)
                        || entry.outerClass().filter(outer -> outer.asInternalName().equals(name)).isPresent())
                .sorted(Comparator.comparing(entry -> entry.innerClass().asInternalName()))
                .toList();
    }

    /**
     * Only classes compiled from the same source file can inline a private constant, and they are replaced together. A
     * constructor or initializer that inlines it still differs in its own code.
     */
    private static boolean isPrivateStatic(FieldModel field) {
        return field.flags().has(AccessFlag.PRIVATE) && field.flags().has(AccessFlag.STATIC);
    }

    /** Constructors and static initializers have already run for existing objects and classes. */
    private static boolean isInitializer(MethodModel method) {
        return method.methodName().stringValue().startsWith("<");
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
