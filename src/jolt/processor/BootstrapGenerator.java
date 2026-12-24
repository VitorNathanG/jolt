package jolt.processor;

import jolt.model.ModuleModel;
import jolt.model.ObjectModel;
import jolt.spi.Dependencies;
import jolt.spi.ModuleBootstrap;
import jolt.spi.ModuleContext;
import jolt.spi.ObjectFactory;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassSignature;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Signature;
import java.lang.classfile.TypeKind;
import java.lang.classfile.attribute.ExceptionsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Generates the classes that create and connect the objects of a module with direct calls. */
final class BootstrapGenerator {
    private static final ClassDesc CONTEXT = Bytecode.typeOf(ModuleContext.class);
    private static final ClassDesc DEPENDENCIES = Bytecode.typeOf(Dependencies.class);
    private static final ClassDesc SUPPLIER = Bytecode.typeOf(Supplier.class);
    private static final MethodTypeDesc INITIALIZE = MethodTypeDesc.of(ConstantDescs.CD_void, CONTEXT);
    private static final MethodTypeDesc CREATE = MethodTypeDesc.of(ConstantDescs.CD_Object, DEPENDENCIES);
    private static final MethodTypeDesc REFERENCE_CONSTRUCTOR = MethodTypeDesc.of(ConstantDescs.CD_void, SUPPLIER);

    private final String name;
    private final List<ControllerModel> controllers;
    private final RouteGenerator routes;
    private final List<ConstructedObject> objects;
    private final ModuleModel model;
    private final GeneratedClasses classes = new GeneratedClasses();
    /** The generated class for each interface, by the text that selects the implementation. */
    private final Map<String, ClassDesc> references = new LinkedHashMap<>();

    BootstrapGenerator(String module, List<BeanModel> beans, List<ControllerModel> controllers) {
        this.name = ModuleModel.bootstrapOf(module);
        this.controllers = controllers;
        this.routes = new RouteGenerator(module, controllers, classes);
        this.objects = Stream.concat(beans.stream().map(BeanModel::object), routes.objects().stream()).toList();
        this.model = new ModuleModel(module, objects.stream().map(ConstructedObject::model).toList());
    }

    /** The objects that the generated classes declare or create. */
    ModuleModel model() { return model; }

    GeneratedClasses generate(Wiring wiring) {
        Consumer<ClassBuilder> content = switch (wiring) {
            case DEVELOPMENT -> {
                objects.stream().flatMap(object -> object.dependencies().stream()).forEach(this::addReference);
                yield this::addDeclarations;
            }
            case RELEASE -> this::addFactories;
        };
        classes.add(name, type -> content.accept(
                type.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)));
        routes.addClasses();
        return classes;
    }

    private void addDeclarations(ClassBuilder type) {
        type.withMethodBody("create", MethodTypeDesc.of(Bytecode.typeOf(ModuleBootstrap.class)),
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, code -> {
                            Bytecode.lambda(code, ModuleBootstrap.class, "initialize", INITIALIZE,
                                    ownMethod("initialize", INITIALIZE), INITIALIZE);
                            code.areturn();
                        })
                .withMethodBody("model_" + modelHash(), ConstantDescs.MTD_void,
                        ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, CodeBuilder::return_)
                .withMethodBody("initialize", INITIALIZE, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, this::declare);
        for (int index = 0; index < objects.size(); index++)
            addFactory(type, ClassFile.ACC_PRIVATE, index, CREATE,
                    (code, _, dependency) -> loadDependency(code, dependency));
    }

    /** Local variable 0 has the context. */
    private void declare(CodeBuilder code) {
        for (int index = 0; index < objects.size(); index++) {
            code.aload(0).loadConstant(objects.get(index).type());
            Bytecode.lambda(code, ObjectFactory.class, "create", CREATE,
                    ownMethod(ModuleModel.factoryOf(index), CREATE), CREATE);
            code.invokeinterface(CONTEXT, "declare", MethodTypeDesc.of(
                    ConstantDescs.CD_void, ConstantDescs.CD_Class, Bytecode.typeOf(ObjectFactory.class)));
        }
        code.return_();
    }

    /** Public methods, whose parameters have types that every package can use. */
    private void addFactories(ClassBuilder type) {
        for (int index = 0; index < objects.size(); index++) {
            List<ClassDesc> parameters = objects.get(index).dependencies().stream()
                    .map(dependency -> dependency instanceof DependencyModel.OnAll
                            ? ConstantDescs.CD_List : ConstantDescs.CD_Object).toList();
            addFactory(type, ClassFile.ACC_PUBLIC, index, MethodTypeDesc.of(ConstantDescs.CD_Object, parameters),
                    (code, parameter, dependency) ->
                            Bytecode.cast(code.aload(parameter), dependency.parameterType()));
        }
    }

    /** Puts the argument for one parameter of a constructor on the stack, with the erased type of that parameter. */
    private interface ArgumentLoader {
        void load(CodeBuilder code, int parameter, DependencyModel dependency);
    }

    /** The index is that in the model. A constructor can declare any exception, also one that others cannot name. */
    private void addFactory(ClassBuilder type, int access, int index, MethodTypeDesc descriptor, ArgumentLoader loader) {
        ConstructedObject object = objects.get(index);
        List<DependencyModel> dependencies = object.dependencies();
        type.withMethod(ModuleModel.factoryOf(index), descriptor, access | ClassFile.ACC_STATIC, method -> method
                .with(ExceptionsAttribute.ofSymbols(ConstantDescs.CD_Throwable))
                .withCode(code -> {
                    code.new_(object.type()).dup();
                    for (int parameter = 0; parameter < dependencies.size(); parameter++)
                        loader.load(code, parameter, dependencies.get(parameter));
                    code.invokespecial(object.type(), ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void,
                            dependencies.stream().map(DependencyModel::parameterType).toList())).areturn();
                }));
    }

    /** Local variable 0 has the dependencies. */
    private void loadDependency(CodeBuilder code, DependencyModel dependency) {
        switch (dependency) {
            case DependencyModel.OnClass(ClassDesc type, var _) -> {
                Bytecode.loadClass(code.aload(0), type);
                code.invokeinterface(DEPENDENCIES, "require",
                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Class));
                Bytecode.cast(code, type);
            }
            case DependencyModel.OnInterface(ReferenceModel reference, var _) -> {
                ClassDesc type = references.get(reference.text());
                code.new_(type).dup().aload(0).loadConstant(reference.text())
                        .invokeinterface(DEPENDENCIES, "reference", MethodTypeDesc.of(SUPPLIER, ConstantDescs.CD_String))
                        .invokespecial(type, ConstantDescs.INIT_NAME, REFERENCE_CONSTRUCTOR);
            }
            case DependencyModel.OnDirect(ClassDesc type, var selected) -> {
                code.aload(0).loadConstant(selected.type()).invokeinterface(DEPENDENCIES, "implementation",
                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_String));
                Bytecode.cast(code, type);
            }
            case DependencyModel.OnAll(ReferenceModel reference, var _) -> {
                ClassDesc type = references.get(reference.text());
                code.aload(0).loadConstant(reference.text());
                Bytecode.lambda(code, Function.class, "apply",
                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object),
                        MethodHandleDesc.ofConstructor(type, SUPPLIER), MethodTypeDesc.of(type, SUPPLIER));
                code.invokeinterface(DEPENDENCIES, "references", MethodTypeDesc.of(
                        ConstantDescs.CD_List, ConstantDescs.CD_String, Bytecode.typeOf(Function.class)));
            }
        }
    }

    private void addReference(DependencyModel dependency) {
        switch (dependency) {
            case DependencyModel.OnClass _, DependencyModel.OnDirect _ -> {}
            case DependencyModel.OnInterface(ReferenceModel reference, var _) -> addReference(reference);
            case DependencyModel.OnAll(ReferenceModel reference, var _) -> addReference(reference);
        }
    }

    /** A class that passes every call to the current implementation, which can change after a reload. */
    private void addReference(ReferenceModel reference) {
        if (references.containsKey(reference.text())) return;
        String generated = name + "$JoltReference" + references.size();
        ClassDesc self = ClassDesc.of(generated);
        references.put(reference.text(), self);
        classes.add(generated, type -> {
            type.withFlags(ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)
                    .withInterfaceSymbols(reference.type())
                    .with(SignatureAttribute.of(ClassSignature.of(Signature.ClassTypeSig.of(ConstantDescs.CD_Object),
                            reference.signature())))
                    .withField("implementation", SUPPLIER, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL)
                    .withMethodBody(ConstantDescs.INIT_NAME, REFERENCE_CONSTRUCTOR, 0, code -> code
                            .aload(0).invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                            .aload(0).aload(1).putfield(self, "implementation", SUPPLIER)
                            .return_());
            for (ForwardedMethod method : reference.methods())
                type.withMethodBody(method.name(), method.descriptor(), ClassFile.ACC_PUBLIC,
                        code -> forward(code, self, reference.type(), method));
        });
    }

    private static void forward(CodeBuilder code, ClassDesc self, ClassDesc type, ForwardedMethod method) {
        MethodTypeDesc descriptor = method.descriptor();
        code.aload(0).getfield(self, "implementation", SUPPLIER)
                .invokeinterface(SUPPLIER, "get", MethodTypeDesc.of(ConstantDescs.CD_Object))
                .checkcast(type);
        for (int parameter = 0; parameter < descriptor.parameterCount(); parameter++)
            code.loadLocal(TypeKind.from(descriptor.parameterType(parameter)), code.parameterSlot(parameter));
        code.invokeinterface(type, method.name(), descriptor).return_(TypeKind.from(descriptor.returnType()));
    }

    private DirectMethodHandleDesc ownMethod(String method, MethodTypeDesc descriptor) {
        return MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, ClassDesc.of(name), method, descriptor);
    }

    /** The comparison of two versions ignores method code, so a method name carries what that code depends on. */
    private String modelHash() {
        String text = Stream.concat(
                        model.objects().stream().map(ObjectModel::wiring),
                        controllers.stream().map(ControllerModel::fingerprint))
                .collect(Collectors.joining("\n"));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
