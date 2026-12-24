package jolt.wiring;

import jolt.model.Dependency;
import jolt.model.ModuleModel;
import jolt.web.BodyCodec;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.spi.Bodies;
import jolt.web.spi.HttpHandler;
import jolt.web.spi.RouteRegistry;
import jolt.web.spi.RouteSource;
import jolt.web.spi.TypeRef;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassSignature;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Signature;
import java.lang.classfile.attribute.ExceptionsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** Generates a class with the routes of each controller, of which the bootstrap creates an object. */
final class RouteGenerator {
    private static final ClassDesc REQUEST = Bytecode.typeOf(HttpRequest.class);
    private static final ClassDesc RESPONSE = Bytecode.typeOf(HttpResponse.class);
    private static final ClassDesc BODIES = Bytecode.typeOf(Bodies.class);
    private static final ClassDesc CODEC = Bytecode.typeOf(BodyCodec.class);
    private static final ClassDesc TYPE = Bytecode.typeOf(Type.class);
    private static final ClassDesc TYPE_REF = Bytecode.typeOf(TypeRef.class);
    private static final ClassDesc CALL = Bytecode.typeOf(Bodies.RouteCall.class);
    /** The virtual machine allows 255 arguments. The constructor also has the new object and the controller. */
    private static final int MAXIMUM_CODECS = 253;
    private static final MethodTypeDesc HANDLE = MethodTypeDesc.of(RESPONSE, REQUEST, BODIES);

    private final String module;
    private final List<ControllerModel> controllers;
    private final GeneratedClasses classes;
    /** The generated class for each type that no class represents, by its signature. */
    private final Map<String, ClassDesc> types = new LinkedHashMap<>();

    RouteGenerator(String module, List<ControllerModel> controllers, GeneratedClasses classes) {
        this.module = module;
        this.controllers = controllers;
        this.classes = classes;
    }

    /** Each depends on its controller and the codecs of its routes, and implements nothing that others can ask for. */
    List<ConstructedObject> objects() {
        List<ConstructedObject> objects = new ArrayList<>();
        for (ControllerModel controller : controllers) {
            String origin = controller.bean().binaryName();
            DependencyModel onController = new DependencyModel.OnClass(ClassDesc.of(origin),
                    new Dependency(Dependency.Kind.CLASS, origin, controller.position()));
            objects.add(ConstructedObject.of(className(objects.size()), origin, List.of(), Stream.concat(
                    Stream.of(onController),
                    controller.codecs().stream().map(codec ->
                            new DependencyModel.OnClass(codec.type(), codec.dependency()))).toList()));
        }
        return objects;
    }

    void addClasses() {
        for (ControllerModel controller : controllers)
            for (RouteModel route : controller.routes())
                Stream.concat(route.parameters().stream()
                                        .filter(parameter -> parameter.kind() == ParameterKind.TYPED_BODY)
                                        .map(ParameterModel::type),
                                Stream.ofNullable(route.responseBodyType()))
                        .flatMap(type -> type.signature().stream())
                        .forEach(this::addType);
        for (int index = 0; index < controllers.size(); index++) {
            ControllerRoutes routes = new ControllerRoutes(ClassDesc.of(className(index)), controllers.get(index));
            classes.add(className(index), routes::write);
        }
    }

    private String className(int index) { return ModuleModel.bootstrapOf(module) + "$JoltRoutes" + index; }

    /** A subclass of TypeRef, whose signature is the only place in a class file from which reflection reads such a type. */
    private void addType(Signature.RefTypeSig signature) {
        if (types.containsKey(signature.signatureString())) return;
        String name = ModuleModel.bootstrapOf(module) + "$JoltType" + types.size();
        types.put(signature.signatureString(), ClassDesc.of(name));
        Signature.ClassTypeSig parent = Signature.ClassTypeSig.of(TYPE_REF, Signature.TypeArg.of(signature));
        classes.add(name, type -> type
                .withFlags(ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)
                .withSuperclass(TYPE_REF)
                .with(SignatureAttribute.of(ClassSignature.of(parent)))
                .withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, 0, code -> code
                        .aload(0).invokespecial(TYPE_REF, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void).return_()));
    }

    /** The class for one controller. A method for each route calls the controller, and has the request and the bodies. */
    private final class ControllerRoutes {
        private final ClassDesc self;
        private final ClassDesc controller;
        private final List<RouteModel> routes;
        private final List<ClassDesc> codecs;

        ControllerRoutes(ClassDesc self, ControllerModel model) {
            this.self = self;
            this.controller = ClassDesc.of(model.bean().binaryName());
            this.routes = model.routes();
            this.codecs = model.codecs().stream().map(CodecModel::type).toList();
        }

        void write(ClassBuilder type) {
            if (codecs.size() > MAXIMUM_CODECS) throw new IllegalArgumentException("the routes of a controller use "
                    + codecs.size() + " codecs, but can use at most " + MAXIMUM_CODECS);
            type.withFlags(ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)
                    .withInterfaceSymbols(Bytecode.typeOf(RouteSource.class))
                    .withField("controller", controller, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
            for (int index = 0; index < codecs.size(); index++)
                type.withField("codec" + index, codecs.get(index), ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
            type.withMethodBody(ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void,
                            Stream.concat(Stream.of(controller), codecs.stream()).toList()), 0, this::initialize)
                    .withMethodBody("module", MethodTypeDesc.of(ConstantDescs.CD_String), ClassFile.ACC_PUBLIC,
                            code -> code.loadConstant(module).areturn())
                    .withMethodBody("register",
                            MethodTypeDesc.of(ConstantDescs.CD_void, Bytecode.typeOf(RouteRegistry.class)),
                            ClassFile.ACC_PUBLIC, this::register);
            for (int index = 0; index < routes.size(); index++) {
                RouteModel route = routes.get(index);
                if (route.responseBodyType() == null) {
                    addHandler(type, "handle" + index, code -> call(code, route));
                } else {
                    String call = "call" + index;
                    addHandler(type, "handle" + index, code -> encode(code, route, call));
                    addHandler(type, call, code -> call(code, route));
                }
            }
        }

        private void initialize(CodeBuilder code) {
            code.aload(0).invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                    .aload(0).aload(1).putfield(self, "controller", controller);
            for (int index = 0; index < codecs.size(); index++)
                code.aload(0).aload(index + 2).putfield(self, "codec" + index, codecs.get(index));
            code.return_();
        }

        /** Local variable 1 has the registry. */
        private void register(CodeBuilder code) {
            for (int index = 0; index < routes.size(); index++) {
                code.aload(1).loadConstant(routes.get(index).httpMethod()).loadConstant(routes.get(index).path()).aload(0);
                Bytecode.lambda(code, HttpHandler.class, "handle", HANDLE, handler("handle" + index), HANDLE, self);
                code.invokeinterface(Bytecode.typeOf(RouteRegistry.class), "route",
                        MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String, ConstantDescs.CD_String,
                                Bytecode.typeOf(HttpHandler.class)));
            }
            code.return_();
        }

        private void addHandler(ClassBuilder type, String name, Consumer<CodeBuilder> content) {
            type.withMethod(name, HANDLE, ClassFile.ACC_PRIVATE, method -> method
                    .with(ExceptionsAttribute.ofSymbols(ConstantDescs.CD_Throwable))
                    .withCode(content));
        }

        private DirectMethodHandleDesc handler(String name) {
            return MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.SPECIAL, self, name, HANDLE);
        }

        /** Passes on the call of the route, which must not happen, nor a body be decoded, if the client rejects the answer. */
        private void encode(CodeBuilder code, RouteModel route, String call) {
            code.aload(2).aload(1).aload(0).aload(1).aload(2);
            Bytecode.lambda(code, Bodies.RouteCall.class, "invoke", MethodTypeDesc.of(RESPONSE), handler(call),
                    MethodTypeDesc.of(RESPONSE), self, REQUEST, BODIES);
            loadCodec(code, route.producesCodec());
            loadType(code, route.responseBodyType());
            code.invokeinterface(BODIES, "encode", MethodTypeDesc.of(RESPONSE, REQUEST, CALL, CODEC, TYPE)).areturn();
        }

        private void call(CodeBuilder code, RouteModel route) {
            if (!route.isStatic()) code.aload(0).getfield(self, "controller", controller);
            for (ParameterModel parameter : route.parameters()) loadArgument(code, parameter, route.consumesCodec());
            MethodTypeDesc descriptor = MethodTypeDesc.of(RESPONSE,
                    route.parameters().stream().map(parameter -> parameter.type().erasure()).toList());
            if (route.isStatic()) code.invokestatic(controller, route.method(), descriptor);
            else code.invokevirtual(controller, route.method(), descriptor);
            code.areturn();
        }

        private void loadArgument(CodeBuilder code, ParameterModel parameter, CodecModel consumes) {
            switch (parameter.kind()) {
                case REQUEST -> code.aload(1);
                case RAW_BYTES -> code.aload(1).invokevirtual(REQUEST, "body", MethodTypeDesc.of(parameter.type().erasure()));
                case RAW_STRING -> code.aload(1).invokevirtual(REQUEST, "bodyText", MethodTypeDesc.of(ConstantDescs.CD_String));
                case TYPED_BODY -> {
                    code.aload(2).aload(1);
                    loadCodec(code, consumes);
                    loadType(code, parameter.type());
                    code.invokeinterface(BODIES, "decode", MethodTypeDesc.of(ConstantDescs.CD_Object, REQUEST, CODEC, TYPE));
                    Bytecode.cast(code, parameter.type().erasure());
                }
            }
        }

        private void loadCodec(CodeBuilder code, CodecModel codec) {
            code.aload(0).getfield(self, "codec" + codecs.indexOf(codec.type()), codec.type());
        }

        private void loadType(CodeBuilder code, BodyType type) {
            if (type.signature().isEmpty()) {
                Bytecode.loadClass(code, type.erasure());
                return;
            }
            ClassDesc generated = types.get(type.signature().orElseThrow().signatureString());
            code.new_(generated).dup().invokespecial(generated, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                    .invokevirtual(generated, "type", MethodTypeDesc.of(TYPE));
        }
    }
}
