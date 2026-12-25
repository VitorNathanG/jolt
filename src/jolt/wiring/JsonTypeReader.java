package jolt.wiring;

import java.lang.classfile.Signature;
import java.lang.classfile.Signature.ArrayTypeSig;
import java.lang.classfile.Signature.BaseTypeSig;
import java.lang.classfile.Signature.ClassTypeSig;
import java.lang.classfile.Signature.RefTypeSig;
import java.lang.classfile.Signature.TypeArg;
import java.lang.classfile.Signature.TypeParam;
import java.lang.classfile.Signature.TypeVarSig;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.stream.Stream;
import javax.lang.model.SourceVersion;
import jolt.json.JsonValue;

/** Reads the types that generated code converts from and to JSON, with the components of all records in them. */
final class JsonTypeReader {
    /** Why a type cannot be converted. */
    static final class UnsupportedTypeException extends Exception {
        private UnsupportedTypeException(String message) { super(message); }
    }

    /** A place that names a type: a component, or nothing for the type that is asked for. */
    private record Use(String user, Optional<String> component) {
        UnsupportedTypeException unsupported(Signature type, String reason) {
            return new UnsupportedTypeException(TypeRules.nameOf(type)
                    + component.map(name -> ", the type of the component " + name + " of " + user + ",").orElse("")
                    + " cannot be converted from and to JSON: " + reason);
        }
    }

    private record PendingRecord(JsonType.OfRecord type, CompiledClass declaration, Map<String, RefTypeSig> arguments) {}

    private static final String POSSIBLE = "possible are records, enums, String, boolean, int, long, double, BigDecimal, UUID, URI,"
            + " Duration, Instant, LocalDate, JsonValue, List<X>, Map<String, X>, and Optional<X> for a component";
    /** Types whose arguments grow without an end also reach the limits. */
    private static final int LARGEST_NESTING = 20;
    private static final int MOST_PARTS = 1000;
    private static final int MOST_RECORDS = 10_000;
    private static final ClassDesc VALUE = ClassTypes.typeOf(JsonValue.class);

    private final ClassFinder classes;
    private final TypeRules rules;
    private final Map<JsonType.OfRecord, List<JsonComponent>> records = new LinkedHashMap<>();

    JsonTypeReader(ClassFinder classes, TypeRules rules) {
        this.classes = classes;
        this.rules = rules;
    }

    /** The components of all records in the types that were read. */
    Map<JsonType.OfRecord, List<JsonComponent>> records() { return Collections.unmodifiableMap(records); }

    /** The user is the name of the class that needs the type, which must not have a type variable. */
    JsonType read(Signature type, String user) throws UnsupportedTypeException {
        SequencedMap<JsonType.OfRecord, List<JsonComponent>> found = new LinkedHashMap<>();
        Deque<PendingRecord> pending = new ArrayDeque<>();
        Use use = new Use(user, Optional.empty());
        requireLimits(type, use);
        JsonType result = typeOf(type, use, pending);
        while (!pending.isEmpty()) {
            PendingRecord record = pending.remove();
            if (records.containsKey(record.type()) || found.containsKey(record.type())) continue;
            if (records.size() + found.size() == MOST_RECORDS)
                throw use.unsupported(type, "a module can convert at most " + MOST_RECORDS + " different records");
            found.put(record.type(), componentsOf(record, pending));
        }
        rejectEndlessValues(found);
        records.putAll(found);
        return result;
    }

    /** Rejects a record that needs a value of its own type, because no value of it can exist without null. */
    private void rejectEndlessValues(SequencedMap<JsonType.OfRecord, List<JsonComponent>> found) throws UnsupportedTypeException {
        Set<JsonType> possible = new HashSet<>(records.keySet());
        // Records come after those that need them, so that one pass is enough for most.
        List<JsonType.OfRecord> endless = new ArrayList<>(found.sequencedKeySet().reversed());
        while (endless.removeIf(record -> neededRecords(found.get(record)).allMatch(component -> possible.contains(component.type()))
                && possible.add(record))) {}
        if (endless.isEmpty()) return;

        // Others can only need one that needs itself, which is found by following the components.
        Set<JsonType> passed = new HashSet<>();
        JsonType.OfRecord record = endless.getLast();
        while (true) {
            JsonComponent component = neededRecords(found.get(record)).filter(needed -> !possible.contains(needed.type())).findFirst()
                    .orElseThrow();
            JsonType.OfRecord next = (JsonType.OfRecord) component.type();
            if (!passed.add(next))
                throw new Use(TypeRules.nameOf(record.typeSignature()), Optional.of(component.name())).unsupported(next.typeSignature(),
                        "a value would need another one without an end, unless it is in an Optional, a List or a Map");
            record = next;
        }
    }

    private static Stream<JsonComponent> neededRecords(List<JsonComponent> components) {
        return components.stream().filter(component -> component.type() instanceof JsonType.OfRecord);
    }

    private List<JsonComponent> componentsOf(PendingRecord record, Deque<PendingRecord> pending) throws UnsupportedTypeException {
        CompiledClass declaration = record.declaration();
        List<JsonComponent> components = new ArrayList<>();
        for (CompiledComponent component : declaration.components()) {
            Use use = new Use(declaration.binaryName(), Optional.of(component.name()));
            Signature type = withArguments(component.type(), record.arguments());
            requireLimits(type, use);
            Optional<Signature> optional = argumentOfOptional(type);
            components.add(new JsonComponent(component.name(), optional.isPresent()
                    ? new JsonType.OfOptional(typeOf(optional.get(), use, pending)) : typeOf(type, use, pending), component.erasure()));
        }
        return List.copyOf(components);
    }

    private static Optional<Signature> argumentOfOptional(Signature type) {
        return type instanceof ClassTypeSig declared && declared.classDesc().equals(JsonType.OfOptional.TYPE)
                ? argumentsOf(declared).stream().findFirst().map(argument -> argument) : Optional.empty();
    }

    private JsonType typeOf(Signature type, Use use, Deque<PendingRecord> pending) throws UnsupportedTypeException {
        if (type instanceof BaseTypeSig base)
            return BasicJson.of(ClassDesc.ofDescriptor(base.signatureString())).orElseThrow(() -> use.unsupported(type, POSSIBLE));
        if (!(type instanceof ClassTypeSig declared)) throw use.unsupported(type, POSSIBLE);
        Optional<JsonType> basic = BasicJson.of(declared.classDesc());
        if (basic.isPresent()) return basic.get();

        List<RefTypeSig> arguments = argumentsOf(declared);
        if (arguments.size() < declared.typeArgs().size()) throw use.unsupported(type, "a type argument must not be a wildcard");
        if (declared.classDesc().equals(ConstantDescs.CD_List) && arguments.size() == 1)
            return new JsonType.OfList(typeOf(arguments.getFirst(), use, pending));
        if (declared.classDesc().equals(ConstantDescs.CD_Map) && arguments.size() == 2 && isString(arguments.getFirst()))
            return new JsonType.OfMap(typeOf(arguments.getLast(), use, pending));
        if (declared.classDesc().equals(JsonType.OfOptional.TYPE))
            throw use.unsupported(type, "an Optional with a type argument can only be the type of a component");

        CompiledClass found = classes.find(declared.classDesc(), use.user());
        if (found.packageName().equals(VALUE.packageName())) throw use.unsupported(type, "use " + JsonValue.class.getName());
        if (!found.isEnum() && !found.isRecord()) throw use.unsupported(type, POSSIBLE);
        if (!rules.isAccessible(found))
            throw use.unsupported(type, "it must be accessible from the generated classes of the module");
        if (!rules.isAccessible(declared, use.user()))
            throw use.unsupported(type, "its type arguments must be accessible from the generated classes of the module");
        if (found.isEnum()) return new JsonType.OfEnum(found.type());
        for (CompiledComponent component : found.components())
            if (!SourceVersion.isName(component.name()))
                throw use.unsupported(type, "Java does not allow the name of its component " + component.name());

        List<TypeParam> variables = found.signature().typeParameters();
        if (variables.size() != arguments.size()) throw use.unsupported(type, "a generic record needs type arguments");
        Map<String, RefTypeSig> byVariable = new HashMap<>();
        for (int index = 0; index < variables.size(); index++)
            byVariable.put(variables.get(index).identifier(), arguments.get(index));
        JsonType.OfRecord record = JsonType.OfRecord.of(declared);
        pending.add(new PendingRecord(record, found, byVariable));
        return record;
    }

    private static boolean isString(Signature type) {
        return type instanceof ClassTypeSig named && named.classDesc().equals(ConstantDescs.CD_String);
    }

    /** The type arguments without wildcards. */
    private static List<RefTypeSig> argumentsOf(ClassTypeSig type) {
        return type.typeArgs().stream().filter(argument -> !TypeRules.isWildcard(argument))
                .map(argument -> ((TypeArg.Bounded) argument).boundType()).toList();
    }

    /** Replaces the type variables of a record, which cannot use those of classes around it. */
    private static Signature withArguments(Signature type, Map<String, RefTypeSig> arguments) {
        return switch (type) {
            case BaseTypeSig base -> base;
            case TypeVarSig variable -> arguments.get(variable.identifier());
            case ArrayTypeSig array -> ArrayTypeSig.of(withArguments(array.componentSignature(), arguments));
            case ClassTypeSig declared when declared.typeArgs().isEmpty() -> declared;
            case ClassTypeSig declared -> ClassTypeSig.of(declared.outerType().orElse(null), declared.className(),
                    declared.typeArgs().stream().map(argument -> switch (argument) {
                        case TypeArg.Unbounded unbounded -> unbounded;
                        case TypeArg.Bounded bounded -> TypeArg.bounded(bounded.wildcardIndicator(),
                                (RefTypeSig) withArguments(bounded.boundType(), arguments));
                    }).toArray(TypeArg[]::new));
        };
    }

    private static void requireLimits(Signature type, Use use) throws UnsupportedTypeException {
        if (partsOf(type, 0, 0) <= MOST_PARTS) return;
        // The name of the type itself would be too long.
        throw new UnsupportedTypeException(use.component().map(name -> "the type of the component " + name + " of " + use.user())
                .orElse("the type") + " cannot be converted from and to JSON: type arguments can have at most " + LARGEST_NESTING + " levels and "
                + MOST_PARTS + " parts");
    }

    /** Adds the number of types that the type names, and stops above the limits. */
    private static int partsOf(Signature type, int level, int before) {
        if (level > LARGEST_NESTING) return MOST_PARTS + 1;
        int parts = before + 1;
        for (Signature part : directPartsOf(type)) {
            if (parts > MOST_PARTS) return parts;
            parts = partsOf(part, level + 1, parts);
        }
        return parts;
    }

    private static List<? extends Signature> directPartsOf(Signature type) {
        return switch (type) {
            case ArrayTypeSig array -> List.of(array.componentSignature());
            case ClassTypeSig declared -> Stream.concat(declared.outerType().stream(), declared.typeArgs().stream()
                    .filter(TypeArg.Bounded.class::isInstance).map(argument -> ((TypeArg.Bounded) argument).boundType())).toList();
            case BaseTypeSig _, TypeVarSig _ -> List.of();
        };
    }
}
