package jolt.wiring;

import java.lang.classfile.CodeBuilder;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.Optional;
import java.util.function.Supplier;
import jolt.spi.Setting;

/** Generates the code that creates a {@link Setting}. */
final class SettingGenerator {
    static final ClassDesc SETTING = Bytecode.typeOf(Setting.class);
    private static final ClassDesc SUPPLIER = Bytecode.typeOf(Supplier.class);

    private SettingGenerator() {}

    /** Puts the setting on the stack. */
    static void load(CodeBuilder code, String name, ComponentType type, Optional<String> defaultText) {
        code.loadConstant(name);
        switch (type.type()) {
            case Setting.Basic basic -> {
                loadConstant(code, basic);
                loadShapeAndDefault(code, type.shape(), defaultText);
                code.invokestatic(SETTING, "of", MethodTypeDesc.of(SETTING, ConstantDescs.CD_String,
                        Bytecode.typeOf(Setting.Type.class), Bytecode.typeOf(Setting.Shape.class), ConstantDescs.CD_String));
            }
            case Setting.Constants constants -> {
                ClassDesc owner = ClassDesc.of(constants.name());
                MethodTypeDesc values = MethodTypeDesc.of(owner.arrayType());
                code.loadConstant(constants.name());
                Bytecode.lambda(code, Supplier.class, "get", MethodTypeDesc.of(ConstantDescs.CD_Object),
                        MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, owner, "values", values), values);
                loadShapeAndDefault(code, type.shape(), defaultText);
                code.invokestatic(SETTING, "ofConstants", MethodTypeDesc.of(SETTING, ConstantDescs.CD_String,
                        ConstantDescs.CD_String, SUPPLIER, Bytecode.typeOf(Setting.Shape.class), ConstantDescs.CD_String));
            }
        }
    }

    private static void loadShapeAndDefault(CodeBuilder code, Setting.Shape shape, Optional<String> defaultText) {
        loadConstant(code, shape);
        defaultText.ifPresentOrElse(code::loadConstant, code::aconst_null);
    }

    private static void loadConstant(CodeBuilder code, Enum<?> constant) {
        ClassDesc type = Bytecode.typeOf(constant.getDeclaringClass());
        code.getstatic(type, constant.name(), type);
    }
}
