package jolt.wiring;

import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;

/** Descriptions of classes that Jolt itself knows. */
final class ClassTypes {
    private ClassTypes() {}

    static ClassDesc typeOf(Class<?> type) { return type.describeConstable().orElseThrow(); }

    static ClassDesc wrapperOf(ClassDesc primitive) {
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
