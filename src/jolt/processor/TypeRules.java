package jolt.processor;

import javax.lang.model.element.Element;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Decides whether the generated bootstrap of a module can use a type, and how sources and class files name it. */
final class TypeRules {
    private final Types types;
    private final Elements elements;
    private final ModuleElement module;

    TypeRules(Types types, Elements elements, ModuleElement module) {
        this.types = types;
        this.elements = elements;
        this.module = module;
    }

    /** Source text of a type with qualified names and without type annotations. Equal types have equal names. */
    String nameOf(TypeMirror type) {
        return switch (type.getKind()) {
            case BOOLEAN -> "boolean";
            case BYTE -> "byte";
            case SHORT -> "short";
            case INT -> "int";
            case LONG -> "long";
            case CHAR -> "char";
            case FLOAT -> "float";
            case DOUBLE -> "double";
            case ARRAY -> nameOf(((ArrayType) type).getComponentType()) + "[]";
            case TYPEVAR -> elementName(((TypeVariable) type).asElement());
            case DECLARED -> declaredName((DeclaredType) type);
            case WILDCARD -> {
                WildcardType wildcard = (WildcardType) type;
                if (wildcard.getSuperBound() != null) yield "? super " + nameOf(wildcard.getSuperBound());
                String bound = wildcard.getExtendsBound() == null ? "java.lang.Object" : nameOf(wildcard.getExtendsBound());
                yield bound.equals("java.lang.Object") ? "?" : "? extends " + bound;
            }
            default -> type.toString();
        };
    }

    /** The class of the erasure of a type. */
    ClassDesc classOf(TypeMirror type) { return ClassDesc.ofDescriptor(descriptorOf(types.erasure(type))); }

    /** The type of a value that generated code converts. */
    BodyType bodyTypeOf(TypeMirror type) {
        return new BodyType(classOf(type), isParameterized(type)
                ? Optional.of((Signature.RefTypeSig) Signature.parseFrom(signatureOf(type))) : Optional.empty());
    }

    Signature.ClassTypeSig classSignatureOf(DeclaredType type) {
        return (Signature.ClassTypeSig) Signature.parseFrom(signatureOf(type));
    }

    /** Whether the type, one that encloses it, or its component type has type arguments. */
    private static boolean isParameterized(TypeMirror type) {
        return switch (type.getKind()) {
            case ARRAY -> isParameterized(((ArrayType) type).getComponentType());
            case DECLARED -> !((DeclaredType) type).getTypeArguments().isEmpty()
                    || isParameterized(((DeclaredType) type).getEnclosingType());
            default -> false;
        };
    }

    /** How a class file writes a type without type variables. */
    private String signatureOf(TypeMirror type) {
        return switch (type.getKind()) {
            case ARRAY -> "[" + signatureOf(((ArrayType) type).getComponentType());
            case DECLARED -> "L" + declaredSignature((DeclaredType) type) + ";";
            case WILDCARD -> {
                WildcardType wildcard = (WildcardType) type;
                if (wildcard.getSuperBound() != null) yield "-" + signatureOf(wildcard.getSuperBound());
                yield wildcard.getExtendsBound() == null ? "*" : "+" + signatureOf(wildcard.getExtendsBound());
            }
            default -> descriptorOf(type);
        };
    }

    private String declaredSignature(DeclaredType type) {
        TypeElement element = (TypeElement) type.asElement();
        String name = isParameterized(type.getEnclosingType())
                ? declaredSignature((DeclaredType) type.getEnclosingType()) + "." + elementName(element)
                : elements.getBinaryName(element).toString().replace('.', '/');
        if (type.getTypeArguments().isEmpty()) return name;
        return type.getTypeArguments().stream().map(this::signatureOf).collect(Collectors.joining("", name + "<", ">"));
    }

    /** What {@link Class#getName} returns at run time for the class of an erased type. */
    String binaryNameOf(TypeMirror erasure) {
        return switch (erasure.getKind()) {
            case ARRAY -> descriptorOf(erasure).replace('/', '.');
            case DECLARED -> elements.getBinaryName((TypeElement) ((DeclaredType) erasure).asElement()).toString();
            default -> nameOf(erasure);
        };
    }

    private String descriptorOf(TypeMirror erasure) {
        return switch (erasure.getKind()) {
            case BOOLEAN -> "Z";
            case BYTE -> "B";
            case SHORT -> "S";
            case INT -> "I";
            case LONG -> "J";
            case CHAR -> "C";
            case FLOAT -> "F";
            case DOUBLE -> "D";
            case VOID -> "V";
            case ARRAY -> "[" + descriptorOf(((ArrayType) erasure).getComponentType());
            default -> "L" + binaryNameOf(erasure).replace('.', '/') + ";";
        };
    }

    private String declaredName(DeclaredType type) {
        TypeElement element = (TypeElement) type.asElement();
        String name = type.getEnclosingType() instanceof DeclaredType outer && outer.getKind() == TypeKind.DECLARED
                ? declaredName(outer) + "." + elementName(element)
                : element.getQualifiedName().toString();
        if (type.getTypeArguments().isEmpty()) return name;
        return type.getTypeArguments().stream().map(this::nameOf).collect(Collectors.joining(", ", name + "<", ">"));
    }

    private static String elementName(Element element) { return element.getSimpleName().toString(); }

    /** Whether the compiler found every class that the type names. */
    boolean isResolved(TypeMirror type) {
        return switch (type.getKind()) {
            case ERROR -> false;
            case ARRAY -> isResolved(((ArrayType) type).getComponentType());
            case DECLARED -> {
                DeclaredType declared = (DeclaredType) type;
                yield (declared.getEnclosingType().getKind() == TypeKind.NONE
                        || isResolved(declared.getEnclosingType()))
                        && declared.getTypeArguments().stream().allMatch(this::isResolved);
            }
            case WILDCARD -> {
                WildcardType wildcard = (WildcardType) type;
                yield (wildcard.getExtendsBound() == null || isResolved(wildcard.getExtendsBound()))
                        && (wildcard.getSuperBound() == null || isResolved(wildcard.getSuperBound()));
            }
            default -> true;
        };
    }

    boolean isConcrete(TypeMirror type) {
        return switch (type.getKind()) {
            case TYPEVAR -> false;
            case ARRAY -> isConcrete(((ArrayType) type).getComponentType());
            case DECLARED -> {
                DeclaredType declared = (DeclaredType) type;
                yield (declared.getEnclosingType().getKind() == TypeKind.NONE
                        || isConcrete(declared.getEnclosingType()))
                        && declared.getTypeArguments().stream().allMatch(this::isConcrete);
            }
            case WILDCARD -> {
                WildcardType wildcard = (WildcardType) type;
                yield (wildcard.getExtendsBound() == null || isConcrete(wildcard.getExtendsBound()))
                        && (wildcard.getSuperBound() == null || isConcrete(wildcard.getSuperBound()));
            }
            default -> true;
        };
    }

    boolean isAccessible(TypeMirror type) {
        return switch (type.getKind()) {
            case ARRAY -> isAccessible(((ArrayType) type).getComponentType());
            case DECLARED -> {
                DeclaredType declared = (DeclaredType) type;
                yield isAccessible((TypeElement) declared.asElement())
                        && (declared.getEnclosingType().getKind() == TypeKind.NONE
                        || isAccessible(declared.getEnclosingType()))
                        && declared.getTypeArguments().stream().allMatch(this::isAccessible);
            }
            case WILDCARD -> {
                WildcardType wildcard = (WildcardType) type;
                yield (wildcard.getExtendsBound() == null || isAccessible(wildcard.getExtendsBound()))
                        && (wildcard.getSuperBound() == null || isAccessible(wildcard.getSuperBound()));
            }
            default -> true;
        };
    }

    /** Whether the modifiers allow the use, and the compiled module reads the one of the type, which exports it. */
    boolean isAccessible(TypeElement element) {
        for (Element current = element; current instanceof TypeElement type; current = current.getEnclosingElement()) {
            Set<Modifier> modifiers = type.getModifiers();
            if (modifiers.contains(Modifier.PRIVATE)) return false;
            if (!modifiers.contains(Modifier.PUBLIC)
                    && !elements.getPackageOf(type).getQualifiedName().contentEquals(module.getQualifiedName())) return false;
        }
        return elements.getTypeElement(module, element.getQualifiedName()) != null;
    }
}
