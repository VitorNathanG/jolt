package jolt.wiring;

import jolt.model.Dependency;
import jolt.model.ModuleModel;
import jolt.spi.Dependencies;
import jolt.spi.ModuleBootstrap;
import jolt.spi.ModuleContext;
import jolt.spi.ObjectFactory;
import jolt.spi.Setting;
import jolt.spi.Settings;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Generates the classes that create and connect the objects of a module with direct calls. */
final class BootstrapGenerator {
    private static final ClassDesc CONTEXT = Bytecode.typeOf(ModuleContext.class);
    private static final ClassDesc DEPENDENCIES = Bytecode.typeOf(Dependencies.class);
    private static final ClassDesc SUPPLIER = Bytecode.typeOf(Supplier.class);
    private static final ClassDesc SETTINGS = Bytecode.typeOf(Settings.class);
    private static final ClassDesc SETTING = Bytecode.typeOf(Setting.class);
    /** Creates a configuration record from the values of its components. */
    private static final MethodTypeDesc CONSTRUCT =
            MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object.arrayType());
    private static final MethodTypeDesc INITIALIZE = MethodTypeDesc.of(ConstantDescs.CD_void, CONTEXT);
    private static final MethodTypeDesc CREATE = MethodTypeDesc.of(ConstantDescs.CD_Object, DEPENDENCIES);
    private static final MethodTypeDesc REFERENCE_CONSTRUCTOR = MethodTypeDesc.of(ConstantDescs.CD_void, SUPPLIER);

    private final String name;
    private final RouteGenerator routes;
    private final List<GeneratedObject> objects;
    private final ModuleModel model;
    private final GeneratedClasses classes = new GeneratedClasses();
    /** The generated class for each interface, by the text that selects the implementation. */
    private final Map<String, ClassDesc> references = new LinkedHashMap<>();

    BootstrapGenerator(String module, List<ConfigurationModel> configurations, List<ResourceModel> resources,
                       List<BeanModel> beans, List<ControllerModel> controllers) {
        this.name = ModuleModel.bootstrapOf(module);
        this.routes = new RouteGenerator(module, controllers, classes);
        this.objects = Stream.of(configurations.stream(), resources.stream(), beans.stream().map(BeanModel::object),
                routes.objects().stream()).<GeneratedObject>flatMap(part -> part).toList();
        this.model = new ModuleModel(module, objects.stream().map(GeneratedObject::model).toList());
    }

    /** The objects that the generated classes declare or create. */
    ModuleModel model() { return model; }

    GeneratedClasses generate(Wiring wiring) {
        Consumer<ClassBuilder> content = switch (wiring) {
            case DEVELOPMENT -> {
                objects.stream().filter(ConstructedObject.class::isInstance).map(ConstructedObject.class::cast)
                        .flatMap(object -> object.dependencies().stream()).forEach(this::addReference);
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
                .withMethodBody("initialize", INITIALIZE, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, this::declare);
        for (int index = 0; index < objects.size(); index++) {
            switch (objects.get(index)) {
                case ConstructedObject object -> addFactory(type, ClassFile.ACC_PRIVATE, index, CREATE,
                        code -> construct(code, object, fromContainer(code)));
                case ResourceModel resource -> addFactory(type, ClassFile.ACC_PRIVATE, index, CREATE,
                        code -> open(code, resource, fromContainer(code)));
                case ConfigurationModel configuration ->
                        addFactory(type, ClassFile.ACC_PRIVATE, index, configuration, CREATE, code -> code.aload(0)
                                .invokeinterface(DEPENDENCIES, "settings", MethodTypeDesc.of(SETTINGS)));
            }
        }
    }

    /** Local variable 0 has the context. */
    private void declare(CodeBuilder code) {
        for (int index = 0; index < objects.size(); index++) {
            code.aload(0).loadConstant(objects.get(index).model().name());
            Bytecode.lambda(code, ObjectFactory.class, "create", CREATE,
                    ownMethod(ModuleModel.factoryOf(index), CREATE), CREATE);
            code.invokeinterface(CONTEXT, "declare", MethodTypeDesc.of(
                    ConstantDescs.CD_void, ConstantDescs.CD_String, Bytecode.typeOf(ObjectFactory.class)));
        }
        code.return_();
    }

    /** Public methods, whose parameters have types that every package can use. */
    private void addFactories(ClassBuilder type) {
        for (int index = 0; index < objects.size(); index++) {
            switch (objects.get(index)) {
                case ConstructedObject object -> addFactory(type, ClassFile.ACC_PUBLIC, index,
                        factoryTypeFor(object.dependencies()), code -> construct(code, object, fromParameters(code)));
                case ResourceModel resource -> addFactory(type, ClassFile.ACC_PUBLIC, index,
                        factoryTypeFor(resource.dependencies()), code -> open(code, resource, fromParameters(code)));
                case ConfigurationModel configuration -> addFactory(type, ClassFile.ACC_PUBLIC, index, configuration,
                        MethodTypeDesc.of(ConstantDescs.CD_Object, SETTINGS), code -> code.aload(0));
            }
        }
    }

    private static MethodTypeDesc factoryTypeFor(List<DependencyModel> dependencies) {
        return MethodTypeDesc.of(ConstantDescs.CD_Object, dependencies.stream().map(dependency ->
                dependency instanceof DependencyModel.OnAll ? ConstantDescs.CD_List : ConstantDescs.CD_Object).toList());
    }

    /** Puts the argument for one parameter on the stack, with the erased type of that parameter. */
    private interface ArgumentLoader {
        void load(int parameter, DependencyModel dependency);
    }

    private ArgumentLoader fromContainer(CodeBuilder code) {
        return (_, dependency) -> loadDependency(code, dependency);
    }

    private static ArgumentLoader fromParameters(CodeBuilder code) {
        return (parameter, dependency) -> Bytecode.cast(code.aload(parameter), dependency.parameterType());
    }

    /** The index is that in the model. The called code can declare any exception, also one that others cannot name. */
    private static void addFactory(ClassBuilder type, int access, int index, MethodTypeDesc descriptor,
                                   Consumer<CodeBuilder> createObject) {
        type.withMethod(ModuleModel.factoryOf(index), descriptor, access | ClassFile.ACC_STATIC, method -> method
                .with(ExceptionsAttribute.ofSymbols(ConstantDescs.CD_Throwable))
                .withCode(code -> {
                    createObject.accept(code);
                    code.areturn();
                }));
    }

    private static void construct(CodeBuilder code, ConstructedObject object, ArgumentLoader loader) {
        code.new_(object.type()).dup();
        loadArguments(object.dependencies(), loader);
        code.invokespecial(object.type(), ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void,
                object.dependencies().stream().map(DependencyModel::parameterType).toList()));
    }

    private static void open(CodeBuilder code, ResourceModel resource, ArgumentLoader loader) {
        loadArguments(resource.dependencies(), loader);
        CompiledClass owner = resource.method().owner();
        code.invokestatic(owner.type(), resource.method().name(), resource.method().file().methodTypeSymbol(),
                owner.isInterface());
        code.loadConstant("the resource " + resource.model().name() + " is null; a @Kept method must return an object")
                .invokestatic(Bytecode.typeOf(Objects.class), "requireNonNull",
                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_String));
    }

    private static void loadArguments(List<DependencyModel> dependencies, ArgumentLoader loader) {
        for (int parameter = 0; parameter < dependencies.size(); parameter++)
            loader.load(parameter, dependencies.get(parameter));
    }

    /** Leaves reading, conversion and errors to the settings, which the given code puts on the stack. */
    private void addFactory(ClassBuilder type, int access, int index, ConfigurationModel configuration,
                            MethodTypeDesc descriptor, Consumer<CodeBuilder> loadSettings) {
        List<ComponentModel> components = configuration.components();
        String constructor = "construct" + index;
        type.withMethodBody(ModuleModel.factoryOf(index), descriptor, access | ClassFile.ACC_STATIC, code -> {
            loadSettings.accept(code);
            code.loadConstant(configuration.prefix()).loadConstant(configuration.origin().binaryName())
                    .loadConstant(components.size()).anewarray(SETTING);
            for (int component = 0; component < components.size(); component++) {
                loadSetting(code.dup().loadConstant(component), components.get(component));
                code.aastore();
            }
            Bytecode.lambda(code, Function.class, "apply",
                    MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object),
                    ownMethod(constructor, CONSTRUCT), CONSTRUCT);
            code.invokeinterface(SETTINGS, "create", MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_String,
                    ConstantDescs.CD_String, SETTING.arrayType(), Bytecode.typeOf(Function.class))).areturn();
        });
        type.withMethodBody(constructor, CONSTRUCT, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> {
            code.new_(configuration.origin().type()).dup();
            for (int component = 0; component < components.size(); component++)
                Bytecode.cast(code.aload(0).loadConstant(component).aaload(), components.get(component).erasure());
            code.invokespecial(configuration.origin().type(), ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void,
                    components.stream().map(ComponentModel::erasure).toList())).areturn();
        });
    }

    private static void loadSetting(CodeBuilder code, ComponentModel component) {
        code.loadConstant(component.name());
        switch (component.type().type()) {
            case Setting.Basic basic -> {
                loadConstant(code, basic);
                loadShapeAndDefault(code, component);
                code.invokestatic(SETTING, "of", MethodTypeDesc.of(SETTING, ConstantDescs.CD_String,
                        Bytecode.typeOf(Setting.Type.class), Bytecode.typeOf(Setting.Shape.class), ConstantDescs.CD_String));
            }
            case Setting.Constants constants -> {
                ClassDesc type = ClassDesc.of(constants.name());
                MethodTypeDesc values = MethodTypeDesc.of(type.arrayType());
                code.loadConstant(constants.name());
                Bytecode.lambda(code, Supplier.class, "get", MethodTypeDesc.of(ConstantDescs.CD_Object),
                        MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, type, "values", values), values);
                loadShapeAndDefault(code, component);
                code.invokestatic(SETTING, "ofConstants", MethodTypeDesc.of(SETTING, ConstantDescs.CD_String,
                        ConstantDescs.CD_String, SUPPLIER, Bytecode.typeOf(Setting.Shape.class), ConstantDescs.CD_String));
            }
        }
    }

    private static void loadShapeAndDefault(CodeBuilder code, ComponentModel component) {
        loadConstant(code, component.type().shape());
        component.defaultText().ifPresentOrElse(code::loadConstant, code::aconst_null);
    }

    private static void loadConstant(CodeBuilder code, Enum<?> constant) {
        ClassDesc type = Bytecode.typeOf(constant.getDeclaringClass());
        code.getstatic(type, constant.name(), type);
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
            case DependencyModel.OnResource(ClassDesc type, var selected) -> loadSelected(code, "resource", selected, type);
            case DependencyModel.OnDirect(ClassDesc type, var selected) ->
                    loadSelected(code, "implementation", selected, type);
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

    private static void loadSelected(CodeBuilder code, String method, Dependency selected, ClassDesc type) {
        code.aload(0).loadConstant(selected.type()).invokeinterface(DEPENDENCIES, method,
                MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_String));
        Bytecode.cast(code, type);
    }

    private void addReference(DependencyModel dependency) {
        switch (dependency) {
            case DependencyModel.OnClass _, DependencyModel.OnResource _, DependencyModel.OnDirect _ -> {}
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
}
