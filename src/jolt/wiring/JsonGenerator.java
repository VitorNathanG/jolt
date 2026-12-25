package jolt.wiring;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import jolt.json.JsonCodec;
import jolt.json.JsonException;
import jolt.json.JsonInput;
import jolt.json.JsonMembers;
import jolt.json.JsonOutput;
import jolt.json.JsonRecord;
import jolt.json.JsonWriteException;
import jolt.source.JavaText;

/**
 * Generates a nested class for each record, enum, List, Map and Optional, and for each type that a codec is asked for. It is a codec,
 * and has static methods to read and write its type, which the classes of other types call directly.
 *
 * <p>A record is read by comparing the start of each expected member as a whole. From the first difference on, a general loop reads the
 * members in any order.
 */
final class JsonGenerator {
    /**
     * A larger record is read into an array, and written by several methods. The virtual machine does not compile methods with more than
     * 8000 bytes, and many local variables or arguments would use much of the stack in nested records.
     */
    private static final int MOST_LOCAL_COMPONENTS = 32;

    private final GeneratedSource source;
    private final Map<JsonType.OfRecord, List<JsonComponent>> records;
    private final Map<JsonType, String> generated = new HashMap<>();
    private final Deque<JsonType> pending = new ArrayDeque<>();

    /** Gets the components of all records that the types contain. */
    JsonGenerator(Map<JsonType.OfRecord, List<JsonComponent>> records, GeneratedSource source) {
        this.records = records;
        this.source = source;
    }

    /** An expression with the codec for the type. */
    String codec(JsonType type) { return classOf(type) + ".INSTANCE"; }

    /** Adds the classes of all codecs that were used, and those that they need. */
    void addClasses() {
        while (!pending.isEmpty()) add(pending.remove());
    }

    /** The class of the codec for the type. The classes have their numbers in the order of their first use. */
    private String classOf(JsonType type) {
        String known = generated.get(type);
        if (known != null) return known;
        String added = "JoltJson" + generated.size();
        generated.put(type, added);
        pending.add(type);
        return added;
    }

    private String nameOf(Class<?> type) { return source.nameOf(type); }

    /** The type of a value, with its type arguments. */
    private String nameOf(JsonType type) {
        return switch (type) {
            case JsonType.Basic _, JsonType.OfEnum _ -> source.nameOf(type.type());
            case JsonType.OfRecord record -> source.nameOf(record.typeSignature());
            case JsonType.OfList(JsonType element) -> nameOf(List.class) + "<" + nameOf(element) + ">";
            case JsonType.OfMap(JsonType value) -> nameOf(Map.class) + "<" + nameOf(String.class) + ", " + nameOf(value) + ">";
            case JsonType.OfOptional(JsonType value) -> source.nameOf(JsonType.OfOptional.TYPE) + "<" + nameOf(value) + ">";
        };
    }

    private void add(JsonType type) {
        String self = classOf(type);
        String values = nameOf(type);
        List<String> parts = new ArrayList<>();
        parts.add("static final " + self + " INSTANCE = new " + self + "();");
        parts.add("""
                %6$s protected %1$s readValue(%2$s input) { return %3$s; }
                %6$s protected void writeValue(%4$s output, %1$s value) { %5$s; }"""
                .formatted(values, nameOf(JsonInput.class), read(type), nameOf(JsonOutput.class), write(type, "value"),
                        source.overrideAnnotation()));
        switch (type) {
            case JsonType.Basic _ -> {}
            case JsonType.OfEnum _ -> addEnum(parts, values);
            case JsonType.OfList(JsonType element) -> addList(parts, values, element);
            case JsonType.OfMap(JsonType value) -> addMap(parts, values, value);
            case JsonType.OfOptional(JsonType value) -> addOptional(parts, values, value);
            case JsonType.OfRecord record -> new RecordSource(record, values).add(parts);
        }
        source.add("static final class " + self + " extends " + nameOf(JsonCodec.class) + "<" + values + "> {\n"
                + parts.stream().map(part -> GeneratedSource.indented(1, part)).collect(Collectors.joining("\n\n")) + "\n}");
    }

    private void addReader(List<String> parts, String values, String content) {
        parts.add("static " + values + " read(" + nameOf(JsonInput.class) + " input) {\n" + GeneratedSource.indented(1, content) + "\n}");
    }

    private void addWriter(List<String> parts, String values, String name, String content) {
        parts.add("static void " + name + "(" + nameOf(JsonOutput.class) + " output, " + values + " value) {\n"
                + GeneratedSource.indented(1, content) + "\n}");
    }

    /** An expression that reads a value. */
    private String read(JsonType type) {
        return type instanceof JsonType.Basic(BasicJson basic, var _) ? "input." + basic.reader + "()" : classOf(type) + ".read(input)";
    }

    /** A call that writes the value of the expression. */
    private String write(JsonType type, String value) {
        if (!(type instanceof JsonType.Basic(BasicJson basic, var values))) return classOf(type) + ".write(output, " + value + ")";
        return "output." + basic.writer + "("
                + (values.equals(basic.read) ? value : nameOf(JsonOutput.class) + ".required(" + value + ")") + ")";
    }

    private void addEnum(List<String> parts, String values) {
        parts.add(1, "private static final " + nameOf(Map.class) + "<" + nameOf(String.class) + ", " + values + "> CONSTANTS = "
                + nameOf(JsonInput.class) + ".constants(" + values + ".values());");
        addReader(parts, values, "return input.constant(CONSTANTS);");
        addWriter(parts, values, "write", "output.constant(value);");
    }

    private void addOptional(List<String> parts, String values, JsonType value) {
        String optional = source.nameOf(JsonType.OfOptional.TYPE);
        addReader(parts, values, "return input.passedNull() ? " + optional + ".empty() : " + optional + ".of(" + read(value) + ");");
        addWriter(parts, values, "write", "// Only a present value is written.\n" + write(value, "value.get()") + ";");
    }

    private void addList(List<String> parts, String values, JsonType element) {
        addReader(parts, values, """
                input.openArray();
                // The index of the element that is being read, or -1 between two of them.
                int index = -1;
                try {
                    // The first two elements need no array, because most lists are short.
                    if (!input.hasElement(0)) return %1$s.of();
                    index = 0;
                    %2$s first = %3$s;
                    index = -1;
                    if (!input.hasElement(1)) return %1$s.of(first);
                    index = 1;
                    %2$s second = %3$s;
                    index = -1;
                    %4$s[] elements = new %4$s[8];
                    elements[0] = first;
                    elements[1] = second;
                    int size = 2;
                    while (input.hasElement(size)) {
                        index = size;
                        if (size == elements.length) elements = %5$s.grown(elements);
                        elements[size] = %3$s;
                        size++;
                        index = -1;
                    }
                    return (%6$s) %5$s.list(elements, size);
                } catch (%7$s mistake) {
                    throw %5$s.atElement(mistake, index);
                }""".formatted(nameOf(List.class), nameOf(element), read(element), nameOf(Object.class), nameOf(JsonInput.class), values,
                nameOf(JsonException.class)));
        addWriter(parts, values, "write", """
                %1$s.required(value);
                int start = output.open();
                int index = 0;
                try {
                    for (%2$s element : value) {
                        output.element();
                        %3$s;
                        index++;
                    }
                } catch (%4$s failure) {
                    throw %1$s.atElement(failure, index);
                }
                output.closeArray(start);""".formatted(nameOf(JsonOutput.class), nameOf(element), write(element, "element"),
                nameOf(JsonWriteException.class)));
    }

    private void addMap(List<String> parts, String values, JsonType value) {
        addReader(parts, values, """
                input.openObject();
                %1$s entries = new %2$s<>();
                // Negative unless a value is being read.
                int member = -1;
                try {
                    while (input.hasMember(entries)) {
                        %3$s name = input.name(entries);
                        member = 0;
                        entries.put(name, %4$s);
                        member = -1;
                    }
                } catch (%5$s mistake) {
                    throw %6$s.atMember(mistake, member);
                }
                return %7$s.unmodifiableMap(entries);""".formatted(values, nameOf(LinkedHashMap.class), nameOf(String.class), read(value),
                nameOf(JsonException.class), nameOf(JsonInput.class), nameOf(Collections.class)));
        addWriter(parts, values, "write", """
                %1$s.required(value);
                int start = output.open();
                try {
                    for (%2$s<%3$s, %4$s> entry : value.entrySet()) {
                        output.name(entry.getKey());
                        %5$s;
                    }
                } catch (%6$s failure) {
                    throw %1$s.atMember(failure);
                }
                output.closeObject(start);""".formatted(nameOf(JsonOutput.class), nameOf(Map.Entry.class), nameOf(String.class),
                nameOf(value), write(value, "entry.getValue()"), nameOf(JsonWriteException.class)));
    }

    /** The methods for one record. */
    private final class RecordSource {
        private final JsonType.OfRecord record;
        private final String values;
        private final List<JsonComponent> components;

        RecordSource(JsonType.OfRecord record, String values) {
            this.record = record;
            this.values = values;
            this.components = records.get(record);
        }

        void add(List<String> parts) {
            String names = components.stream().map(component -> component.name() + (component.isOptional() ? JsonRecord.OPTIONAL : ""))
                    .collect(Collectors.joining(JsonRecord.SEPARATOR));
            String type = nameOf(JsonRecord.class);
            parts.add(1, "private static final " + type + " RECORD = new " + type + "(" + JavaText.literal(names) + ");");
            if (components.size() <= MOST_LOCAL_COMPONENTS) addReader(parts, values, readIntoVariables());
            else {
                addReader(parts, values, readIntoArray());
                String object = nameOf(Object.class);
                parts.add("private static " + object + " readMember(" + nameOf(JsonInput.class) + " input, int member) {\n"
                        + "    return switch (member) {\n"
                        + GeneratedSource.indented(2, cases(index -> read(components.get(index).type())))
                        + "\n    };\n}");
                parts.add("private static " + values + " create(" + object + "[] values) {\n    return "
                        + create(index -> "(" + typeOf(index) + ") values[" + index + "]") + ";\n}");
            }
            addWriters(parts);
        }

        private String typeOf(int index) { return nameOf(components.get(index).type()); }

        /** No other variable has a name with this end. */
        private String variable(int index) { return components.get(index).name() + "Value"; }

        private String readIntoVariables() {
            StringBuilder variables = new StringBuilder();
            StringBuilder expected = new StringBuilder();
            boolean certain = false;
            for (int index = 0; index < components.size(); index++) {
                JsonComponent component = components.get(index);
                variables.append(typeOf(index)).append(' ').append(variable(index)).append(" = ")
                        .append(defaultOf(component)).append(";\n");
                String content = "member = " + index + ";\n" + variable(index) + " = " + read(component.type()) + ";\n"
                        + "found |= 0x" + Long.toHexString(1L << index) + "L;\n";
                String passed = passed(index, certain);
                if (component.isOptional())
                    expected.append("if (").append(passed).append(") {\n").append(GeneratedSource.indented(1, content)).append("\n}\n");
                else expected.append("if (!(").append(passed).append(")) break expected;\n").append(content);
                certain |= !component.isOptional();
            }
            return """
                    int start = input.openObject();
                    // The index of the member that is being read, or -1 between two of them.
                    int member = -1;
                    // A bit for each member that was read.
                    long found = 0;
                    %1$stry {
                        boolean complete = false;
                        // Most texts have the members in the order of the components.
                        expected: {
                    %2$s
                            complete = input.passedEndOfObject();
                        }
                        if (!complete) {
                            %3$s members = input.members(RECORD, found);
                            while (true) {
                                member = -1;
                                member = members.next();
                                if (member < 0) break;
                    %4$s
                            }
                        }
                    } catch (%5$s mistake) {
                        throw RECORD.at(mistake, member);
                    }
                    %6$s""".formatted(variables, GeneratedSource.indented(2, expected.toString()), nameOf(JsonMembers.class),
                    components.isEmpty() ? "" : GeneratedSource.indented(3, "switch (member) {\n" + GeneratedSource.indented(1,
                            cases(index -> variable(index) + " = " + read(components.get(index).type()))) + "\n}"),
                    nameOf(JsonException.class), rejectValues(create(this::variable)));
        }

        /** The index is always that of a component, so the last case needs no check. */
        private String cases(IntFunction<String> content) {
            int last = components.size() - 1;
            return IntStream.rangeClosed(0, last).mapToObj(index -> (index == last ? "default" : "case " + index) + " -> "
                    + content.apply(index) + ";").collect(Collectors.joining("\n"));
        }

        private String defaultOf(JsonComponent component) {
            if (component.isOptional()) return source.nameOf(JsonType.OfOptional.TYPE) + ".empty()";
            if (!component.type().type().isPrimitive()) return "null";
            return component.type() instanceof JsonType.Basic(BasicJson basic, var _) && basic == BasicJson.BOOLEAN ? "false" : "0";
        }

        /** A condition that passes the start of the member. A comma is before it if a member is found, which is certain or not. */
        private String passed(int index, boolean certain) {
            if (certain) return passedStart(index, false);
            return index == 0 ? passedStart(index, true)
                    : "found == 0 ? " + passedStart(index, true) + " : " + passedStart(index, false);
        }

        private String passedStart(int index, boolean first) {
            byte[] start = JsonRecord.startOf(components.get(index).name());
            return "input.passed(" + startOf(start, first ? 1 : 0, "RECORD, " + index + ", " + first) + ")";
        }

        /** Arguments with the bytes from the place on, or others if there are too many. */
        private static String startOf(byte[] start, int from, String others) {
            int length = start.length - from;
            if (length <= 8) return word(start, from) + ", " + length;
            return length <= 16 ? word(start, from) + ", " + word(start, from + 8) + ", " + length : others;
        }

        private String readIntoArray() {
            return """
                    int start = input.openObject();
                    // The index of the member that is being read, or -1 between two of them.
                    int member = -1;
                    %1$s[] values = RECORD.values();
                    %2$s members = input.members(RECORD, 0);
                    try {
                        while (true) {
                            member = -1;
                            member = members.next();
                            if (member < 0) break;
                            values[member] = readMember(input, member);
                        }
                    } catch (%3$s mistake) {
                        throw RECORD.at(mistake, member);
                    }
                    %4$s""".formatted(nameOf(Object.class), nameOf(JsonMembers.class), nameOf(JsonException.class),
                    rejectValues("create(values)"));
        }

        /** Returns the record, or reports that its constructor does not allow the values. */
        private String rejectValues(String create) {
            return """
                    try {
                        return %s;
                    } catch (%s failure) {
                        throw input.rejected(start, failure);
                    }""".formatted(create, nameOf(RuntimeException.class));
        }

        /**
         * Calls the canonical constructor. Type arguments can make another one equal to it, so that only the erased types of the
         * parameters tell them apart.
         */
        private String create(IntFunction<String> value) {
            boolean generic = components.stream().anyMatch(component -> !component.erasure().equals(component.type().type()));
            boolean erased = generic && source.find(record.type()).constructors().stream()
                    .filter(constructor -> constructor.file().methodTypeSymbol().parameterCount() == components.size()).count() > 1;
            return "new " + (erased ? source.nameOf(record.type()) : values) + "(" + GeneratedSource.arguments(
                    IntStream.range(0, components.size()).mapToObj(index -> erased
                            ? "(" + source.nameOf(components.get(index).erasure()) + ") " + value.apply(index) : value.apply(index)).toList()) + ")";
        }

        private void addWriters(List<String> parts) {
            List<String> writers = new ArrayList<>();
            StringBuilder content = new StringBuilder();
            for (int from = 0; from < components.size(); from += MOST_LOCAL_COMPONENTS) {
                String name = "writeFrom" + from;
                content.append(name).append("(output, value);\n");
                addWriter(writers, values, name, writeMembers(from, Math.min(from + MOST_LOCAL_COMPONENTS, components.size())));
            }
            addWriter(parts, values, "write", """
                    %s.required(value);
                    int start = output.open();
                    %soutput.closeObject(start);""".formatted(nameOf(JsonOutput.class), content));
            parts.addAll(writers);
        }

        private String writeMembers(int first, int end) {
            StringBuilder content = new StringBuilder();
            for (int index = first; index < end; index++) {
                JsonComponent component = components.get(index);
                if (index > first) content.append("member = ").append(index).append(";\n");
                String start = "output.member(" + startOf(JsonRecord.startOf(component.name()), 0, "RECORD, " + index) + ");\n";
                String value = "value." + component.name() + "()";
                if (component.isOptional()) {
                    // The accessor is called once, because its results can differ.
                    content.append(typeOf(index)).append(' ').append(variable(index)).append(" = ").append(value).append(";\n")
                            .append("if (").append(nameOf(JsonOutput.class)).append(".isPresent(").append(variable(index)).append(")) {\n")
                            .append(GeneratedSource.indented(1, start + write(component.type(), variable(index)) + ";")).append("\n}\n");
                }
                else content.append(start).append(write(component.type(), value)).append(";\n");
            }
            return """
                    int member = %d;
                    try {
                    %s
                    } catch (%s failure) {
                        throw RECORD.at(failure, member);
                    }""".formatted(first, GeneratedSource.indented(1, content.toString()), nameOf(JsonWriteException.class));
        }
    }

    /** Up to 8 bytes from the place on, of which the first one is the lowest of the word. */
    private static String word(byte[] bytes, int from) {
        long word = 0;
        for (int index = from; index < Math.min(from + 8, bytes.length); index++) word |= (bytes[index] & 0xFFL) << (index - from) * 8;
        return "0x" + Long.toHexString(word) + "L";
    }
}
