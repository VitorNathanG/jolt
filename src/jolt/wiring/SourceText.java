package jolt.wiring;

import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.stream.Collectors;
import jolt.source.JavaText;

/** Writes types and values as in a source. */
final class SourceText {
    /** Decides how a source names a class that is not nested. */
    @FunctionalInterface
    interface Names {
        String nameOf(String packageName, String simpleName);
    }

    private final Names names;
    private final ClassFinder classes;

    SourceText(Names names, ClassFinder classes) {
        this.names = names;
        this.classes = classes;
    }

    /** A source without imports. */
    static SourceText withoutImports(String packageName, ClassFinder classes) {
        return new SourceText((owner, name) -> owner.equals(packageName) ? name : owner + "." + name, classes);
    }

    String nameOf(CompiledClass type) {
        List<String> nested = type.names();
        return Stream.concat(Stream.of(names.nameOf(type.packageName(), nested.getFirst())), nested.stream().skip(1))
                .collect(Collectors.joining("."));
    }

    /** A type variable keeps its name. The user is the name of the class that needs it. */
    String nameOf(Signature type, String user) {
        return switch (type) {
            case Signature.BaseTypeSig base -> ClassDesc.ofDescriptor(base.signatureString()).displayName();
            case Signature.ArrayTypeSig array -> nameOf(array.componentSignature(), user) + "[]";
            case Signature.TypeVarSig variable -> variable.identifier();
            case Signature.ClassTypeSig declared -> {
                String name = declared.outerType().map(outer -> nameOf(outer, user) + "." + declared.className())
                        .orElseGet(() -> nameOf(classes.find(declared.classDesc(), user)));
                yield declared.typeArgs().isEmpty() ? name : declared.typeArgs().stream()
                        .map(argument -> nameOf(argument, user)).collect(Collectors.joining(", ", name + "<", ">"));
            }
        };
    }

    private String nameOf(Signature.TypeArg argument, String user) {
        return switch (argument) {
            case Signature.TypeArg.Unbounded _ -> "?";
            case Signature.TypeArg.Bounded bounded -> switch (bounded.wildcardIndicator()) {
                case NONE -> "";
                case EXTENDS -> "? extends ";
                case SUPER -> "? super ";
            } + nameOf(bounded.boundType(), user);
        };
    }

    /** The class of the values of a primitive type, or the type itself. */
    static Signature.RefTypeSig boxed(Signature type) {
        return type instanceof Signature.BaseTypeSig base
                ? Signature.ClassTypeSig.of(ClassTypes.wrapperOf(ClassDesc.ofDescriptor(base.signatureString())))
                : (Signature.RefTypeSig) type;
    }

    /** An expression of exactly the type, or nothing if the text is no value of it. */
    Optional<String> valueOf(String text, ClassDesc type, String user) {
        if (type.equals(ConstantDescs.CD_String)) return Optional.of(JavaText.literal(text));
        if (type.isPrimitive()) return primitive(text, type);
        Optional<ClassDesc> primitive = primitiveOf(type);
        if (primitive.isPresent())
            return primitive(text, primitive.get()).map(value -> "(" + TypeRules.binaryNameOf(type) + ") (" + value + ")");
        CompiledClass found = classes.find(type, user);
        return found.enumConstants().contains(text) ? Optional.of(nameOf(found) + "." + text) : Optional.empty();
    }

    /** Whether values of the type can be written. */
    boolean canWrite(ClassDesc type, String user) {
        if (type.isPrimitive() || type.equals(ConstantDescs.CD_String)) return true;
        if (type.isArray()) return false;
        return primitiveOf(type).isPresent() || classes.find(type, user).isEnum();
    }

    private static Optional<ClassDesc> primitiveOf(ClassDesc wrapper) {
        return Stream.of(ConstantDescs.CD_boolean, ConstantDescs.CD_char, ConstantDescs.CD_byte, ConstantDescs.CD_short,
                        ConstantDescs.CD_int, ConstantDescs.CD_long, ConstantDescs.CD_float, ConstantDescs.CD_double)
                .filter(primitive -> wrapper.equals(ClassTypes.wrapperOf(primitive))).findFirst();
    }

    private static Optional<String> primitive(String text, ClassDesc type) {
        try {
            return switch (type.descriptorString()) {
                case "Z" -> text.equals("true") || text.equals("false") ? Optional.of(text) : Optional.empty();
                case "C" -> text.length() == 1 ? Optional.of(JavaText.literal(text.charAt(0))) : Optional.empty();
                case "B" -> Optional.of("(byte) " + Byte.parseByte(text));
                case "S" -> Optional.of("(short) " + Short.parseShort(text));
                case "I" -> Optional.of(String.valueOf(Integer.parseInt(text)));
                case "J" -> Optional.of(Long.parseLong(text) + "L");
                case "F" -> floating(text, Float.parseFloat(text), "java.lang.Float", "f");
                case "D" -> floating(text, Double.parseDouble(text), "java.lang.Double", "");
                default -> Optional.empty();
            };
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** A number or a constant in a source. Like in Java, a number must not become infinite or zero by rounding. */
    private static Optional<String> floating(String text, Number value, String type, String suffix) {
        double number = value.doubleValue();
        if (Double.isNaN(number)) return Optional.of(type + ".NaN");
        if (Double.isInfinite(number)) return text.contains("Infinity")
                ? Optional.of(type + (number > 0 ? ".POSITIVE_INFINITY" : ".NEGATIVE_INFINITY")) : Optional.empty();
        String lowerCase = text.toLowerCase(Locale.ROOT);
        int prefix = lowerCase.indexOf('x');
        String digits = lowerCase.substring(prefix + 1).split(prefix < 0 ? "e" : "p", 2)[0];
        boolean hasDigits = digits.chars().anyMatch(digit -> Character.digit(digit, prefix < 0 ? 10 : 16) > 0);
        return number == 0 && hasDigits ? Optional.empty() : Optional.of(value + suffix);
    }
}
