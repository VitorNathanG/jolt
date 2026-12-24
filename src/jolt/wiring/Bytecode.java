package jolt.wiring;

import java.lang.classfile.CodeBuilder;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;

/** Instructions for which Java has an expression. */
final class Bytecode {
    private static final DirectMethodHandleDesc LAMBDA = ConstantDescs.ofCallsiteBootstrap(
            typeOf(LambdaMetafactory.class), "metafactory", typeOf(CallSite.class),
            typeOf(MethodType.class), typeOf(MethodHandle.class), typeOf(MethodType.class));

    private Bytecode() {}

    static ClassDesc typeOf(Class<?> type) { return type.describeConstable().orElseThrow(); }

    /**
     * Creates an object of a functional interface that calls the implementation. The captured values are on the stack. The
     * descriptor is that of the only abstract method of the interface.
     */
    static void lambda(CodeBuilder code, Class<?> type, String method, MethodTypeDesc descriptor,
                       DirectMethodHandleDesc implementation, MethodTypeDesc called, ClassDesc... captured) {
        code.invokedynamic(DynamicCallSiteDesc.of(LAMBDA, method, MethodTypeDesc.of(typeOf(type), captured),
                descriptor, implementation, called));
    }

    /** The class of a primitive type is not a constant that an instruction can load. */
    static void loadClass(CodeBuilder code, ClassDesc type) {
        if (type.isPrimitive()) code.getstatic(wrapperOf(type), "TYPE", ConstantDescs.CD_Class);
        else code.loadConstant(type);
    }

    /** Converts the object on the stack to a type, as a cast in Java. */
    static void cast(CodeBuilder code, ClassDesc type) {
        if (type.isPrimitive())
            code.checkcast(wrapperOf(type))
                    .invokevirtual(wrapperOf(type), type.displayName() + "Value", MethodTypeDesc.of(type));
        else code.checkcast(type);
    }

    /** Converts the primitive value on the stack to an object. */
    static void box(CodeBuilder code, ClassDesc primitive) {
        code.invokestatic(wrapperOf(primitive), "valueOf", MethodTypeDesc.of(wrapperOf(primitive), primitive));
    }

    private static ClassDesc wrapperOf(ClassDesc primitive) {
        return switch (primitive.descriptorString()) {
            case "Z" -> ConstantDescs.CD_Boolean;
            case "B" -> ConstantDescs.CD_Byte;
            case "S" -> ConstantDescs.CD_Short;
            case "I" -> ConstantDescs.CD_Integer;
            case "J" -> ConstantDescs.CD_Long;
            case "C" -> ConstantDescs.CD_Character;
            case "F" -> ConstantDescs.CD_Float;
            case "D" -> ConstantDescs.CD_Double;
            default -> throw new IllegalArgumentException("no value has the type " + primitive.displayName());
        };
    }
}
