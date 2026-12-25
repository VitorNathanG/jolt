package jolt.wiring;

import java.lang.annotation.Annotation;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassSignature;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.Signature;
import java.lang.classfile.attribute.InnerClassInfo;
import java.lang.classfile.attribute.RecordComponentInfo;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

/** A part of a compiled class that has annotations, and a place in a source. */
sealed interface Declaration {
    List<java.lang.classfile.Annotation> annotations();

    default boolean has(Class<? extends Annotation> type) { return find(type).isPresent(); }

    /** The value of the only element of an annotation, or nothing if the annotation is absent. */
    default Optional<AnnotationValue> valueOf(Class<? extends Annotation> type) {
        return find(type).map(annotation -> annotation.elements().getFirst().value());
    }

    /** Like {@link #valueOf}, but also nothing if the annotation leaves its value out. */
    default Optional<AnnotationValue> givenValueOf(Class<? extends Annotation> type) {
        return find(type).flatMap(annotation -> annotation.elements().stream().findFirst()).map(element -> element.value());
    }

    /** Like {@link #valueOf}, for an annotation whose element is a String. */
    default Optional<String> textOf(Class<? extends Annotation> type) {
        return valueOf(type).map(value -> ((AnnotationValue.OfString) value).stringValue());
    }

    private Optional<java.lang.classfile.Annotation> find(Class<? extends Annotation> type) {
        ClassDesc name = ClassTypes.typeOf(type);
        return annotations().stream().filter(annotation -> annotation.classSymbol().equals(name)).findFirst();
    }
}

/**
 * A class, as its class file describes it. The file has the access of a nested class only in the entry about itself in the
 * list of nested classes, because the flags of the file cannot represent every access.
 */
final class CompiledClass implements Declaration {
    private final ClassModel file;
    private final Optional<InnerClassInfo> nesting;
    private final Optional<CompiledClass> enclosing;

    /** Uses the function to read the class around a nested one. */
    static CompiledClass read(byte[] content, Function<ClassDesc, CompiledClass> classes) {
        ClassModel file = ClassFile.of().parse(content);
        Optional<InnerClassInfo> nesting = file.findAttribute(Attributes.innerClasses()).stream()
                .flatMap(attribute -> attribute.classes().stream())
                .filter(entry -> entry.innerClass().asInternalName().equals(file.thisClass().asInternalName()))
                .findFirst();
        return new CompiledClass(file, nesting,
                nesting.flatMap(InnerClassInfo::outerClass).map(outer -> classes.apply(outer.asSymbol())));
    }

    private CompiledClass(ClassModel file, Optional<InnerClassInfo> nesting, Optional<CompiledClass> enclosing) {
        this.file = file;
        this.nesting = nesting;
        this.enclosing = enclosing;
    }

    ClassDesc type() { return file.thisClass().asSymbol(); }

    /** What {@link Class#getName} returns at run time. */
    String binaryName() { return TypeRules.binaryNameOf(type()); }

    /** The name in sources, with the names of the classes around it. */
    String qualifiedName() {
        return enclosing.map(outer -> outer.qualifiedName() + "." + simpleName()).orElseGet(this::binaryName);
    }

    String packageName() { return type().packageName(); }

    String simpleName() {
        return nesting.flatMap(InnerClassInfo::innerName).map(name -> name.stringValue())
                .orElseGet(() -> type().displayName());
    }

    /** The simple names of the classes around it, from the outermost, and its own. */
    List<String> names() {
        return Stream.concat(enclosing.stream().flatMap(outer -> outer.names().stream()), Stream.of(simpleName())).toList();
    }

    Optional<CompiledClass> enclosing() { return enclosing; }

    /** The simple names of the classes that it declares as members. */
    List<String> memberTypes() {
        return file.findAttribute(Attributes.innerClasses()).stream().flatMap(attribute -> attribute.classes().stream())
                .filter(entry -> entry.outerClass().filter(outer -> outer.asInternalName().equals(file.thisClass().asInternalName())).isPresent())
                .flatMap(entry -> entry.innerName().stream()).map(name -> name.stringValue()).toList();
    }

    boolean isInterface() { return has(ClassFile.ACC_INTERFACE); }
    boolean isAbstract() { return has(ClassFile.ACC_ABSTRACT); }
    boolean isPublic() { return has(ClassFile.ACC_PUBLIC); }
    boolean isPrivate() { return has(ClassFile.ACC_PRIVATE); }

    private boolean has(int flag) {
        return (nesting.map(InnerClassInfo::flagsMask).orElseGet(() -> file.flags().flagsMask()) & flag) != 0;
    }

    /** Whether it is neither an interface nor an enum nor a record. */
    boolean isOrdinary() {
        return !isInterface() && !isEnum() && !isRecord();
    }

    boolean isEnum() { return has(ClassFile.ACC_ENUM); }
    boolean isRecord() { return file.findAttribute(Attributes.record()).isPresent(); }

    /** The names of the constants of an enum. */
    List<String> enumConstants() {
        return file.fields().stream().filter(field -> (field.flags().flagsMask() & ClassFile.ACC_ENUM) != 0)
                .map(field -> field.fieldName().stringValue()).toList();
    }

    /** The components of a record in order, or nothing for another class. */
    List<CompiledComponent> components() {
        return file.findAttribute(Attributes.record()).stream().flatMap(attribute -> attribute.components().stream())
                .map(component -> new CompiledComponent(this, component)).toList();
    }

    boolean isSealed() { return file.findAttribute(Attributes.permittedSubclasses()).isPresent(); }

    /** Whether each object belongs to an object of the class around it. */
    boolean isInner() { return enclosing.isPresent() && !has(ClassFile.ACC_STATIC); }

    /** Whether it is declared in a method body, or inside such a class. */
    boolean isInMethodBody() {
        return nesting.isPresent() && enclosing.map(CompiledClass::isInMethodBody).orElse(true);
    }

    /** Whether it has type parameters, also as an inner class through the classes around it. */
    boolean isGeneric() {
        return !signature().typeParameters().isEmpty() || isInner() && enclosing.orElseThrow().isGeneric();
    }

    String sourceFile() {
        return file.findAttribute(Attributes.sourceFile()).orElseThrow().sourceFile().stringValue();
    }

    ClassSignature signature() {
        return file.findAttribute(Attributes.signature()).map(attribute -> attribute.asClassSignature())
                .orElseGet(() -> ClassSignature.of(
                        Signature.ClassTypeSig.of(file.superclass().map(type -> type.asSymbol())
                                .orElse(ConstantDescs.CD_Object)),
                        file.interfaces().stream().map(type -> Signature.ClassTypeSig.of(type.asSymbol()))
                                .toArray(Signature.ClassTypeSig[]::new)));
    }

    /** The superclass and the interfaces, as the class names them. */
    List<Signature.ClassTypeSig> supertypes() {
        if (file.superclass().isEmpty()) return List.of();
        ClassSignature signature = signature();
        return Stream.concat(Stream.of(signature.superclassSignature()), signature.superinterfaceSignatures().stream())
                .toList();
    }

    @Override
    public List<java.lang.classfile.Annotation> annotations() {
        return file.findAttribute(Attributes.runtimeInvisibleAnnotations())
                .map(attribute -> attribute.annotations()).orElse(List.of());
    }

    CompiledMethod constructor() { return constructors().getFirst(); }

    List<CompiledMethod> constructors() {
        return methods().stream().filter(method -> method.name().equals(ConstantDescs.INIT_NAME)).toList();
    }

    /**
     * The methods and constructors in the order of their declarations, without those that the compiler added for its own
     * use. It copies annotations to some of these.
     */
    List<CompiledMethod> methods() {
        List<MethodModel> declared = file.methods().stream().filter(method ->
                (method.flags().flagsMask() & (ClassFile.ACC_BRIDGE | ClassFile.ACC_SYNTHETIC)) == 0).toList();
        Map<String, Integer> counts = new HashMap<>();
        declared.forEach(method -> counts.merge(method.methodName().stringValue(), 1, Integer::sum));
        Map<String, Integer> indexes = new HashMap<>();
        List<CompiledMethod> methods = new ArrayList<>();
        for (MethodModel method : declared) {
            String name = method.methodName().stringValue();
            methods.add(new CompiledMethod(this, method, indexes.merge(name, 1, Integer::sum) - 1, counts.get(name)));
        }
        return methods;
    }
}

/** A method or constructor, with its index among all with its name in its class, and their number. */
record CompiledMethod(CompiledClass owner, MethodModel file, int index, int count) implements Declaration {
    String name() { return file.methodName().stringValue(); }

    boolean isPublic() { return has(ClassFile.ACC_PUBLIC); }
    boolean isPrivate() { return has(ClassFile.ACC_PRIVATE); }
    boolean isProtected() { return has(ClassFile.ACC_PROTECTED); }
    boolean isStatic() { return has(ClassFile.ACC_STATIC); }

    private boolean has(int flag) { return (file.flags().flagsMask() & flag) != 0; }

    /**
     * Whether it overrides the method of a superclass, also with a more specific result. One without a modifier is visible
     * only in its package.
     */
    boolean overrides(CompiledMethod other) {
        if (isStatic() || isPrivate() || other.isStatic() || other.isPrivate() || name().equals(ConstantDescs.INIT_NAME)) return false;
        return name().equals(other.name()) && file.methodTypeSymbol().parameterList().equals(other.file.methodTypeSymbol().parameterList())
                && (other.isPublic() || other.isProtected()
                        || owner.packageName().equals(other.owner.packageName()));
    }

    MethodSignature signature() {
        return file.findAttribute(Attributes.signature()).map(attribute -> attribute.asMethodSignature())
                .orElseGet(() -> MethodSignature.of(file.methodTypeSymbol()));
    }

    /** Whether a parameter that a source declares has the annotation. */
    boolean hasOnParameter(Class<? extends Annotation> type) {
        ClassDesc name = ClassTypes.typeOf(type);
        return file.findAttribute(Attributes.runtimeInvisibleParameterAnnotations()).stream()
                .flatMap(attribute -> attribute.parameterAnnotations().stream()).flatMap(List::stream)
                .anyMatch(annotation -> annotation.classSymbol().equals(name));
    }

    /** Whether it is the constructor with the components of a record. */
    boolean isCanonicalConstructor() {
        return owner.isRecord() && name().equals(ConstantDescs.INIT_NAME) && file.methodTypeSymbol().parameterList()
                .equals(owner.components().stream().map(CompiledComponent::erasure).toList());
    }

    /** Must not be used for an inner class or an enum, whose constructors have parameters that no source declares. */
    List<CompiledParameter> parameters() {
        List<Signature> types = signature().arguments();
        List<List<java.lang.classfile.Annotation>> annotations =
                file.findAttribute(Attributes.runtimeInvisibleParameterAnnotations())
                        .map(attribute -> attribute.parameterAnnotations()).orElse(List.of());
        List<CompiledParameter> parameters = new ArrayList<>();
        for (int index = 0; index < types.size(); index++)
            parameters.add(new CompiledParameter(this, index, types.get(index), file.methodTypeSymbol().parameterType(index),
                    annotations.isEmpty() ? List.of() : annotations.get(index)));
        return parameters;
    }

    @Override
    public List<java.lang.classfile.Annotation> annotations() {
        return file.findAttribute(Attributes.runtimeInvisibleAnnotations())
                .map(attribute -> attribute.annotations()).orElse(List.of());
    }
}

/** A parameter by its index, with its type and the erasure of this type. */
record CompiledParameter(CompiledMethod method, int index, Signature type, ClassDesc erasure,
                         List<java.lang.classfile.Annotation> annotations) implements Declaration {}

/** A component of a record. */
record CompiledComponent(CompiledClass owner, RecordComponentInfo file) implements Declaration {
    String name() { return file.name().stringValue(); }

    ClassDesc erasure() { return file.descriptorSymbol(); }

    Signature type() {
        return file.findAttribute(Attributes.signature()).map(attribute -> attribute.asTypeSignature())
                .orElseGet(() -> Signature.of(erasure()));
    }

    @Override
    public List<java.lang.classfile.Annotation> annotations() {
        return file.findAttribute(Attributes.runtimeInvisibleAnnotations())
                .map(attribute -> attribute.annotations()).orElse(List.of());
    }
}
