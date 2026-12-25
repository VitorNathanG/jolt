package jolt.wiring;

import java.lang.classfile.Signature;
import java.lang.classfile.Signature.ClassTypeSig;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import jolt.json.JsonValue;

/** A type for which Jolt can generate the conversion from and to JSON. */
sealed interface JsonType {
    /** The erasure. */
    ClassDesc type();

    /** The type of the objects that a codec converts. */
    default JsonType boxed() { return this; }

    record Basic(BasicJson basic, ClassDesc type) implements JsonType {
        @Override public JsonType boxed() { return type.isPrimitive() ? new Basic(basic, ClassTypes.wrapperOf(type)) : this; }
    }

    record OfEnum(ClassDesc type) implements JsonType {}

    /** A record with its type arguments. Its components are not a part of it, because it can contain itself. */
    record OfRecord(ClassDesc type, String signature) implements JsonType {
        static OfRecord of(ClassTypeSig type) { return new OfRecord(type.classDesc(), type.signatureString()); }

        Signature typeSignature() { return Signature.parseFrom(signature); }
    }

    record OfList(JsonType element) implements JsonType {
        @Override public ClassDesc type() { return ConstantDescs.CD_List; }
    }

    /** A map whose keys are texts. */
    record OfMap(JsonType value) implements JsonType {
        @Override public ClassDesc type() { return ConstantDescs.CD_Map; }
    }

    record OfOptional(JsonType value) implements JsonType {
        static final ClassDesc TYPE = ClassTypes.typeOf(Optional.class);

        @Override public ClassDesc type() { return TYPE; }
    }
}

/** A component with the erasure of its declared type, which is another one than that of its values for a type variable. */
record JsonComponent(String name, JsonType type, ClassDesc erasure) {
    boolean isOptional() { return type instanceof JsonType.OfOptional; }
}

/** A type that has methods of its own for reading and writing, by their names and the type that they return or receive. */
enum BasicJson {
    STRING("string", "string", ConstantDescs.CD_String, ConstantDescs.CD_String),
    BOOLEAN("booleanValue", "bool", ConstantDescs.CD_boolean, ConstantDescs.CD_boolean),
    INT("intValue", "integer", ConstantDescs.CD_int, ConstantDescs.CD_long),
    LONG("longValue", "integer", ConstantDescs.CD_long, ConstantDescs.CD_long),
    DOUBLE("doubleValue", "number", ConstantDescs.CD_double, ConstantDescs.CD_double),
    DECIMAL("decimal", "decimal", ClassTypes.typeOf(BigDecimal.class), ClassTypes.typeOf(BigDecimal.class)),
    UNIQUE_ID("uuid", "text", ClassTypes.typeOf(UUID.class), ConstantDescs.CD_Object),
    ADDRESS("uri", "text", ClassTypes.typeOf(URI.class), ConstantDescs.CD_Object),
    DURATION("duration", "text", ClassTypes.typeOf(Duration.class), ConstantDescs.CD_Object),
    INSTANT("instant", "text", ClassTypes.typeOf(Instant.class), ConstantDescs.CD_Object),
    DATE("date", "text", ClassTypes.typeOf(LocalDate.class), ConstantDescs.CD_Object),
    VALUE("value", "value", ClassTypes.typeOf(JsonValue.class), ClassTypes.typeOf(JsonValue.class));

    private static final Map<ClassDesc, BasicJson> WRAPPERS = Map.of(ConstantDescs.CD_Boolean, BOOLEAN,
            ConstantDescs.CD_Integer, INT, ConstantDescs.CD_Long, LONG, ConstantDescs.CD_Double, DOUBLE);

    final String reader;
    final String writer;
    final ClassDesc read;
    final ClassDesc written;

    BasicJson(String reader, String writer, ClassDesc read, ClassDesc written) {
        this.reader = reader;
        this.writer = writer;
        this.read = read;
        this.written = written;
    }

    /** Also finds a primitive type by its wrapper class. */
    static Optional<JsonType> of(ClassDesc type) {
        for (BasicJson basic : values()) if (basic.read.equals(type)) return Optional.of(new JsonType.Basic(basic, type));
        return Optional.ofNullable(WRAPPERS.get(type)).map(basic -> new JsonType.Basic(basic, type));
    }
}
