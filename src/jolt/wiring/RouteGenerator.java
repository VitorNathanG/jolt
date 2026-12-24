package jolt.wiring;

import jolt.json.JsonCodec;
import jolt.model.Dependency;
import jolt.model.ModuleModel;
import jolt.web.BodyCodec;
import jolt.web.HttpRequest;
import jolt.web.HttpResponse;
import jolt.web.spi.Bodies;
import jolt.web.spi.HttpHandler;
import jolt.web.spi.RequestValue;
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
    private static final ClassDesc JSON_CODEC = Bytecode.typeOf(JsonCodec.class);
    private static final ClassDesc TYPE = Bytecode.typeOf(Type.class);
    private static final ClassDesc TYPE_REF = Bytecode.typeOf(TypeRef.class);
    private static final ClassDesc CALL = Bytecode.typeOf(Bodies.RouteCall.class);
    /** The virtual machine allows 255 arguments. The constructor also has the new object and the controller. */
    private static final int MAXIMUM_CODECS = 253;
    private static final ClassDesc VALUE = Bytecode.typeOf(RequestValue.class);
    private static final ClassDesc VALUES = ConstantDescs.CD_Object.arrayType();
    private static final MethodTypeDesc HANDLE = MethodTypeDesc.of(RESPONSE, REQUEST, BODIES, VALUES);

    private final String module;
    private final List<ControllerModel> controllers;
    private final JsonGenerator json;
    private final GeneratedClasses classes;
    /** The generated class for each type that no class represents, by its signature. */
    private final Map<String, ClassDesc> types = new LinkedHashMap<>();

    RouteGenerator(String module, List<ControllerModel> controllers, JsonGenerator json, GeneratedClasses classes) {
        this.module = module;
        this.controllers = controllers;
        this.json = json;
        this.classes = classes;
    }

    /** Each depends on its controller and the codecs that the annotations of its routes name, and implements nothing that others can ask for. */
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
                route.conversions().filter(BodyConversion.ByCodec.class::isInstance)
                        .flatMap(conversion -> ((BodyConversion.ByCodec) conversion).type().signature().stream())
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

    /**
     * The class for one controller. A method for each route calls the controller. Its local variables have the request, the
     * bodies and the values.
     */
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
                if (route.response() instanceof BodyConversion.Raw) {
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
                RouteModel route = routes.get(index);
                code.aload(1).loadConstant(route.httpMethod()).loadConstant(route.path().toString());
                loadRequestValues(code, route.values());
                code.aload(0);
                Bytecode.lambda(code, HttpHandler.class, "handle", HANDLE, handler("handle" + index), HANDLE, self);
                code.invokeinterface(Bytecode.typeOf(RouteRegistry.class), "route",
                        MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String, ConstantDescs.CD_String,
                                VALUE.arrayType(), Bytecode.typeOf(HttpHandler.class)));
            }
            code.return_();
        }

        private void loadRequestValues(CodeBuilder code, List<ParameterModel.OfValue> values) {
            code.loadConstant(values.size()).anewarray(VALUE);
            for (int index = 0; index < values.size(); index++) {
                ParameterModel.OfValue value = values.get(index);
                code.dup().loadConstant(index).new_(VALUE).dup();
                SettingGenerator.loadConstant(code, value.source());
                SettingGenerator.load(code, value.name(), value.type(), value.defaultText());
                code.invokespecial(VALUE, ConstantDescs.INIT_NAME, MethodTypeDesc.of(ConstantDescs.CD_void,
                        Bytecode.typeOf(RequestValue.Source.class), SettingGenerator.SETTING)).aastore();
            }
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
            code.aload(2).aload(1).aload(0).aload(1).aload(2).aload(3);
            Bytecode.lambda(code, Bodies.RouteCall.class, "invoke", MethodTypeDesc.of(RESPONSE), handler(call),
                    MethodTypeDesc.of(RESPONSE), self, REQUEST, BODIES, VALUES);
            switch (route.response()) {
                case BodyConversion.ByCodec(CodecModel codec, BodyType type) -> {
                    loadCodec(code, codec);
                    loadType(code, type);
                    code.invokeinterface(BODIES, "encode", MethodTypeDesc.of(RESPONSE, REQUEST, CALL, CODEC, TYPE));
                }
                case BodyConversion.AsJson(JsonType type) -> {
                    json.loadCodec(code, type);
                    code.invokeinterface(BODIES, "writeJson", MethodTypeDesc.of(RESPONSE, REQUEST, CALL, JSON_CODEC));
                }
                case BodyConversion.Raw _ -> throw new IllegalStateException("a raw response is not converted");
            }
            code.areturn();
        }

        private void call(CodeBuilder code, RouteModel route) {
            if (!route.isStatic()) code.aload(0).getfield(self, "controller", controller);
            for (ParameterModel parameter : route.parameters()) loadArgument(code, parameter, route);
            MethodTypeDesc descriptor = MethodTypeDesc.of(RESPONSE,
                    route.parameters().stream().map(ParameterModel::erasure).toList());
            if (route.isStatic()) code.invokestatic(controller, route.method(), descriptor);
            else code.invokevirtual(controller, route.method(), descriptor);
            code.areturn();
        }

        private void loadArgument(CodeBuilder code, ParameterModel parameter, RouteModel route) {
            switch (parameter) {
                case ParameterModel.OfRequest _ -> code.aload(1);
                case ParameterModel.OfValue value -> Bytecode.cast(
                        code.aload(3).loadConstant(route.values().indexOf(value)).aaload(), value.erasure());
                case ParameterModel.OfBody body -> loadBody(code, body);
            }
        }

        private void loadBody(CodeBuilder code, ParameterModel.OfBody body) {
            switch (body.conversion()) {
                case BodyConversion.Raw.BYTES -> code.aload(1).invokevirtual(REQUEST, "body", MethodTypeDesc.of(body.erasure()));
                case BodyConversion.Raw.TEXT ->
                        code.aload(1).invokevirtual(REQUEST, "bodyText", MethodTypeDesc.of(ConstantDescs.CD_String));
                case BodyConversion.ByCodec(CodecModel codec, BodyType type) -> {
                    code.aload(2).aload(1);
                    loadCodec(code, codec);
                    loadType(code, type);
                    code.invokeinterface(BODIES, "decode", MethodTypeDesc.of(ConstantDescs.CD_Object, REQUEST, CODEC, TYPE));
                    Bytecode.cast(code, body.erasure());
                }
                case BodyConversion.AsJson(JsonType type) -> {
                    code.aload(2).aload(1);
                    json.loadCodec(code, type);
                    code.invokeinterface(BODIES, "readJson", MethodTypeDesc.of(ConstantDescs.CD_Object, REQUEST, JSON_CODEC));
                    Bytecode.cast(code, body.erasure());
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
