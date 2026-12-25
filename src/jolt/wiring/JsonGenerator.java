package jolt.wiring;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;
import jolt.json.JsonCodec;
import jolt.json.JsonException;
import jolt.json.JsonInput;
import jolt.json.JsonMembers;
import jolt.json.JsonOutput;
import jolt.json.JsonRecord;
import jolt.json.JsonWriteException;

/**
 * Generates a class for each record, enum, List, Map and Optional, and for each type that a codec is asked for. It is a codec, and has
 * static methods to read and write its type, which the classes of other types call directly.
 *
 * <p>A record is read by comparing the start of each expected member as a whole. From the first difference on, a general loop reads the
 * members in any order.
 */
final class JsonGenerator {
    private static final ClassDesc IN = Bytecode.typeOf(JsonInput.class);
    private static final ClassDesc OUT = Bytecode.typeOf(JsonOutput.class);
    private static final ClassDesc CODEC = Bytecode.typeOf(JsonCodec.class);
    private static final ClassDesc MEMBERS = Bytecode.typeOf(JsonMembers.class);
    private static final ClassDesc RECORD = Bytecode.typeOf(JsonRecord.class);
    private static final ClassDesc MISTAKE = Bytecode.typeOf(JsonException.class);
    private static final ClassDesc FAILURE = Bytecode.typeOf(JsonWriteException.class);
    private static final ClassDesc REJECTION = Bytecode.typeOf(RuntimeException.class);
    private static final ClassDesc ITERATOR = Bytecode.typeOf(Iterator.class);
    private static final ClassDesc ENTRY = Bytecode.typeOf(Map.Entry.class);
    private static final ClassDesc LINKED_MAP = Bytecode.typeOf(LinkedHashMap.class);
    private static final ClassDesc ENUM = Bytecode.typeOf(Enum.class);
    private static final ClassDesc OPTIONAL = JsonType.OfOptional.TYPE;
    private static final ClassDesc OBJECT = ConstantDescs.CD_Object;
    private static final ClassDesc OBJECTS = OBJECT.arrayType();
    private static final ClassDesc INT = ConstantDescs.CD_int;
    private static final ClassDesc LONG = ConstantDescs.CD_long;
    private static final ClassDesc BOOLEAN = ConstantDescs.CD_boolean;
    private static final ClassDesc VOID = ConstantDescs.CD_void;
    /**
     * A larger record is read into an array, and written by several methods. The virtual machine does not compile methods with more than
     * 8000 bytes, and many local variables or arguments would use much of the stack in nested records.
     */
    private static final int MOST_LOCAL_COMPONENTS = 32;

    private final String prefix;
    private final Map<JsonType.OfRecord, List<JsonComponent>> records;
    private final GeneratedClasses classes;
    private final Map<JsonType, ClassDesc> generated = new HashMap<>();
    private final Deque<JsonType> pending = new ArrayDeque<>();

    /** The names of the classes start with the prefix. Gets the components of all records that the types contain. */
    JsonGenerator(String prefix, Map<JsonType.OfRecord, List<JsonComponent>> records, GeneratedClasses classes) {
        this.prefix = prefix;
        this.records = records;
        this.classes = classes;
    }

    /** Puts the codec for the type on the stack. */
    void loadCodec(CodeBuilder code, JsonType type) {
        ClassDesc codec = classOf(type);
        code.getstatic(codec, "INSTANCE", codec);
    }

    /** Adds the classes of all codecs that were loaded, and those that they need. */
    void addClasses() {
        while (!pending.isEmpty()) add(pending.remove());
    }

    /** The class of the codec for the type. The classes have their numbers in the order of their first use. */
    ClassDesc classOf(JsonType type) {
        ClassDesc known = generated.get(type);
        if (known != null) return known;
        ClassDesc added = ClassDesc.of(prefix + generated.size());
        generated.put(type, added);
        pending.add(type);
        return added;
    }

    private void add(JsonType type) {
        ClassDesc self = classOf(type);
        ClassDesc values = type.type();
        classes.add(TypeRules.binaryNameOf(self), builder -> {
            builder.withFlags(ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)
                    .withSuperclass(CODEC)
                    .withField("INSTANCE", self, ClassFile.ACC_STATIC | ClassFile.ACC_FINAL)
                    .withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PRIVATE, code -> code
                            .aload(0).invokespecial(CODEC, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void).return_())
                    .withMethodBody("readValue", MethodTypeDesc.of(OBJECT, IN), ClassFile.ACC_PROTECTED, code -> {
                        read(code, type, 1);
                        code.areturn();
                    })
                    .withMethodBody("writeValue", MethodTypeDesc.of(VOID, OUT, OBJECT), ClassFile.ACC_PROTECTED, code -> {
                        code.aload(1).aload(2).checkcast(values);
                        write(code, type);
                        code.return_();
                    });
            switch (type) {
                case JsonType.Basic _ -> addInitializer(builder, self, _ -> {});
                case JsonType.OfEnum _ -> addEnum(builder, self, values);
                case JsonType.OfList(JsonType element) -> addList(builder, self, element);
                case JsonType.OfMap(JsonType value) -> addMap(builder, self, value);
                case JsonType.OfOptional(JsonType value) -> addOptional(builder, self, value);
                case JsonType.OfRecord record -> addRecord(builder, self, values, records.get(record));
            }
        });
    }

    private static void addInitializer(ClassBuilder builder, ClassDesc self, Consumer<CodeBuilder> others) {
        builder.withMethodBody(ConstantDescs.CLASS_INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_STATIC, code -> {
            code.new_(self).dup().invokespecial(self, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                    .putstatic(self, "INSTANCE", self);
            others.accept(code);
            code.return_();
        });
    }

    /** Local variable 0 has the input. */
    private static void addReader(ClassBuilder builder, ClassDesc values, Consumer<CodeBuilder> content) {
        builder.withMethodBody("read", MethodTypeDesc.of(values, IN), ClassFile.ACC_STATIC, content);
    }

    /** Local variable 0 has the output, and 1 the value. The content does not return. */
    private static void addWriter(ClassBuilder builder, ClassDesc values, String name, Consumer<CodeBuilder> content) {
        builder.withMethodBody(name, MethodTypeDesc.of(VOID, OUT, values), ClassFile.ACC_STATIC, code -> {
            content.accept(code);
            code.return_();
        });
    }

    /** Puts a value on the stack that is read from the input in the local variable. */
    private void read(CodeBuilder code, JsonType type, int input) {
        code.aload(input);
        if (type instanceof JsonType.Basic(BasicJson basic, ClassDesc values)) {
            code.invokevirtual(IN, basic.reader, MethodTypeDesc.of(basic.read));
            if (!values.equals(basic.read)) Bytecode.box(code, basic.read);
        } else code.invokestatic(classOf(type), "read", MethodTypeDesc.of(type.type(), IN));
    }

    /** Writes the value on the stack to the output below it. */
    private void write(CodeBuilder code, JsonType type) {
        if (type instanceof JsonType.Basic(BasicJson basic, ClassDesc values)) {
            if (!values.equals(basic.read)) {
                required(code);
                Bytecode.cast(code, basic.read);
            }
            if (basic == BasicJson.INT) code.i2l();
            code.invokevirtual(OUT, basic.writer, MethodTypeDesc.of(VOID, basic.written));
        } else code.invokestatic(classOf(type), "write", MethodTypeDesc.of(VOID, OUT, type.type()));
    }

    private static void required(CodeBuilder code) { code.invokestatic(OUT, "required", MethodTypeDesc.of(OBJECT, OBJECT)); }

    private static void addEnum(ClassBuilder builder, ClassDesc self, ClassDesc values) {
        builder.withField("CONSTANTS", ConstantDescs.CD_Map, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
        addInitializer(builder, self, code -> code
                .invokestatic(values, "values", MethodTypeDesc.of(values.arrayType()))
                .invokestatic(IN, "constants", MethodTypeDesc.of(ConstantDescs.CD_Map, ENUM.arrayType()))
                .putstatic(self, "CONSTANTS", ConstantDescs.CD_Map));
        addReader(builder, values, code -> code.aload(0).getstatic(self, "CONSTANTS", ConstantDescs.CD_Map)
                .invokevirtual(IN, "constant", MethodTypeDesc.of(ENUM, ConstantDescs.CD_Map)).checkcast(values).areturn());
        addWriter(builder, values, "write", code -> code.aload(0).aload(1)
                .invokevirtual(OUT, "constant", MethodTypeDesc.of(VOID, ENUM)));
    }

    private void addOptional(ClassBuilder builder, ClassDesc self, JsonType value) {
        addInitializer(builder, self, _ -> {});
        addReader(builder, OPTIONAL, code -> {
            Label present = code.newLabel();
            code.aload(0).invokevirtual(IN, "passedNull", MethodTypeDesc.of(BOOLEAN)).ifeq(present);
            loadEmpty(code);
            code.areturn().labelBinding(present);
            read(code, value, 0);
            code.invokestatic(OPTIONAL, "of", MethodTypeDesc.of(OPTIONAL, OBJECT)).areturn();
        });
        // Only a present value is written.
        addWriter(builder, OPTIONAL, "write", code -> {
            code.aload(0).aload(1).invokevirtual(OPTIONAL, "get", MethodTypeDesc.of(OBJECT)).checkcast(value.type());
            write(code, value);
        });
    }

    private static void loadEmpty(CodeBuilder code) { code.invokestatic(OPTIONAL, "empty", MethodTypeDesc.of(OPTIONAL)); }

    private void addList(ClassBuilder builder, ClassDesc self, JsonType element) {
        addInitializer(builder, self, _ -> {});
        addReader(builder, ConstantDescs.CD_List, code -> readElements(code, element));
        addWriter(builder, ConstantDescs.CD_List, "write", code -> {
            int start = 2;
            int iterator = 3;
            int index = 4;
            requireValue(code);
            code.aload(0).invokevirtual(OUT, "open", MethodTypeDesc.of(INT)).istore(start)
                    .aload(1).invokeinterface(ConstantDescs.CD_List, "iterator", MethodTypeDesc.of(ITERATOR)).astore(iterator)
                    .iconst_0().istore(index);
            Label next = code.newBoundLabel();
            Label done = code.newLabel();
            hasNext(code, iterator, done);
            code.aload(0).invokevirtual(OUT, "element", ConstantDescs.MTD_void)
                    .aload(0).aload(iterator).invokeinterface(ITERATOR, "next", MethodTypeDesc.of(OBJECT)).checkcast(element.type());
            write(code, element);
            code.iinc(index, 1).goto_(next);
            handle(code, next, FAILURE, () -> code.iload(index)
                    .invokestatic(OUT, "atElement", MethodTypeDesc.of(FAILURE, FAILURE, INT)));
            code.labelBinding(done).aload(0).iload(start).invokevirtual(OUT, "closeArray", MethodTypeDesc.of(VOID, INT));
        });
    }

    /** The first two elements need no array, because most lists are short. */
    private void readElements(CodeBuilder code, JsonType element) {
        // The index of the element that is being read, or -1 between two of them.
        int index = 1;
        int elements = 2;
        int size = 3;
        int[] first = {4, 5};
        code.aload(0).invokevirtual(IN, "openArray", ConstantDescs.MTD_void).iconst_m1().istore(index);
        Label start = code.newBoundLabel();
        for (int count = 0; count < first.length; count++) {
            Label hasElement = code.newLabel();
            code.aload(0).loadConstant(count).invokevirtual(IN, "hasElement", MethodTypeDesc.of(BOOLEAN, INT)).ifne(hasElement);
            for (int earlier = 0; earlier < count; earlier++) code.aload(first[earlier]);
            code.invokestatic(ConstantDescs.CD_List, "of",
                            MethodTypeDesc.of(ConstantDescs.CD_List, Collections.nCopies(count, OBJECT)), true)
                    .areturn().labelBinding(hasElement).loadConstant(count).istore(index);
            read(code, element, 0);
            code.astore(first[count]).iconst_m1().istore(index);
        }
        code.loadConstant(8).anewarray(OBJECT).astore(elements).loadConstant(first.length).istore(size);
        for (int count = 0; count < first.length; count++)
            code.aload(elements).loadConstant(count).aload(first[count]).aastore();
        Label next = code.newBoundLabel();
        Label done = code.newLabel();
        Label hasRoom = code.newLabel();
        code.aload(0).iload(size).invokevirtual(IN, "hasElement", MethodTypeDesc.of(BOOLEAN, INT)).ifeq(done)
                .iload(size).istore(index)
                .iload(size).aload(elements).arraylength().if_icmplt(hasRoom)
                .aload(elements).invokestatic(IN, "grown", MethodTypeDesc.of(OBJECTS, OBJECTS)).astore(elements)
                .labelBinding(hasRoom).aload(elements).iload(size);
        read(code, element, 0);
        code.aastore().iinc(size, 1).iconst_m1().istore(index).goto_(next);
        handle(code, start, MISTAKE, () -> code.iload(index)
                .invokestatic(IN, "atElement", MethodTypeDesc.of(MISTAKE, MISTAKE, INT)));
        code.labelBinding(done).aload(elements).iload(size)
                .invokestatic(IN, "list", MethodTypeDesc.of(ConstantDescs.CD_List, OBJECTS, INT)).areturn();
    }

    private void addMap(ClassBuilder builder, ClassDesc self, JsonType value) {
        addInitializer(builder, self, _ -> {});
        addReader(builder, ConstantDescs.CD_Map, code -> readEntries(code, value));
        addWriter(builder, ConstantDescs.CD_Map, "write", code -> {
            int start = 2;
            int iterator = 3;
            int entry = 4;
            requireValue(code);
            code.aload(0).invokevirtual(OUT, "open", MethodTypeDesc.of(INT)).istore(start)
                    .aload(1).invokeinterface(ConstantDescs.CD_Map, "entrySet", MethodTypeDesc.of(ConstantDescs.CD_Set))
                    .invokeinterface(ConstantDescs.CD_Set, "iterator", MethodTypeDesc.of(ITERATOR)).astore(iterator);
            Label next = code.newBoundLabel();
            Label done = code.newLabel();
            hasNext(code, iterator, done);
            code.aload(iterator).invokeinterface(ITERATOR, "next", MethodTypeDesc.of(OBJECT)).checkcast(ENTRY).astore(entry)
                    .aload(0).aload(entry).invokeinterface(ENTRY, "getKey", MethodTypeDesc.of(OBJECT))
                    .checkcast(ConstantDescs.CD_String)
                    .invokevirtual(OUT, "name", MethodTypeDesc.of(VOID, ConstantDescs.CD_String))
                    .aload(0).aload(entry).invokeinterface(ENTRY, "getValue", MethodTypeDesc.of(OBJECT)).checkcast(value.type());
            write(code, value);
            code.goto_(next);
            handle(code, next, FAILURE, () -> code.invokestatic(OUT, "atMember", MethodTypeDesc.of(FAILURE, FAILURE)));
            code.labelBinding(done).aload(0).iload(start).invokevirtual(OUT, "closeObject", MethodTypeDesc.of(VOID, INT));
        });
    }

    private void readEntries(CodeBuilder code, JsonType value) {
        int entries = 1;
        // Negative unless a value is being read.
        int member = 2;
        code.aload(0).invokevirtual(IN, "openObject", MethodTypeDesc.of(INT)).pop()
                .new_(LINKED_MAP).dup().invokespecial(LINKED_MAP, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void).astore(entries)
                .iconst_m1().istore(member);
        Label next = code.newBoundLabel();
        Label done = code.newLabel();
        code.aload(0).aload(entries).invokevirtual(IN, "hasMember", MethodTypeDesc.of(BOOLEAN, ConstantDescs.CD_Map)).ifeq(done)
                .aload(entries).aload(0).aload(entries)
                .invokevirtual(IN, "name", MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_Map))
                .iconst_0().istore(member);
        read(code, value, 0);
        code.invokevirtual(LINKED_MAP, "put", MethodTypeDesc.of(OBJECT, OBJECT, OBJECT)).pop()
                .iconst_m1().istore(member).goto_(next);
        handle(code, next, MISTAKE, () -> code.iload(member)
                .invokestatic(IN, "atMember", MethodTypeDesc.of(MISTAKE, MISTAKE, INT)));
        code.labelBinding(done).aload(entries)
                .invokestatic(Bytecode.typeOf(Collections.class), "unmodifiableMap", MethodTypeDesc.of(ConstantDescs.CD_Map, ConstantDescs.CD_Map)).areturn();
    }

    private static void requireValue(CodeBuilder code) {
        code.aload(1);
        required(code);
        code.pop();
    }

    private static void hasNext(CodeBuilder code, int iterator, Label done) {
        code.aload(iterator).invokeinterface(ITERATOR, "hasNext", MethodTypeDesc.of(BOOLEAN)).ifeq(done);
    }

    /** Throws what the content makes of an exception from the instructions since the label. No path reaches this place. */
    private static void handle(CodeBuilder code, Label from, ClassDesc exception, Runnable content) {
        Label handler = code.newBoundLabel();
        code.exceptionCatch(from, handler, handler, exception);
        content.run();
        code.athrow();
    }

    private void addRecord(ClassBuilder builder, ClassDesc self, ClassDesc values, List<JsonComponent> components) {
        builder.withField("RECORD", RECORD, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
        String names = components.stream().map(component -> component.name() + (component.isOptional() ? JsonRecord.OPTIONAL : ""))
                .collect(Collectors.joining(JsonRecord.SEPARATOR));
        addInitializer(builder, self, code -> code.new_(RECORD).dup().loadConstant(names)
                .invokespecial(RECORD, ConstantDescs.INIT_NAME, MethodTypeDesc.of(VOID, ConstantDescs.CD_String))
                .putstatic(self, "RECORD", RECORD));
        RecordCode record = new RecordCode(self, values, components);
        if (components.size() <= MOST_LOCAL_COMPONENTS) addReader(builder, values, record::readIntoVariables);
        else {
            addReader(builder, values, record::readIntoArray);
            builder.withMethodBody("readMember", MethodTypeDesc.of(OBJECT, IN, INT),
                            ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, record::readMember)
                    .withMethodBody("create", MethodTypeDesc.of(values, OBJECTS), ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
                            record::createFromArray);
        }
        List<String> parts = new ArrayList<>();
        for (int from = 0; from < components.size(); from += MOST_LOCAL_COMPONENTS) {
            int first = from;
            int end = Math.min(from + MOST_LOCAL_COMPONENTS, components.size());
            String name = "writeFrom" + from;
            parts.add(name);
            addWriter(builder, values, name, code -> record.writeMembers(code, first, end));
        }
        addWriter(builder, values, "write", code -> {
            requireValue(code);
            code.aload(0).invokevirtual(OUT, "open", MethodTypeDesc.of(INT)).istore(2);
            for (String part : parts) code.aload(0).aload(1).invokestatic(self, part, MethodTypeDesc.of(VOID, OUT, values));
            code.aload(0).iload(2).invokevirtual(OUT, "closeObject", MethodTypeDesc.of(VOID, INT));
        });
    }

    /** The methods for one record. */
    private final class RecordCode {
        /** Local variables of both ways to read. The member is the index of the one that is being read, or -1 between two of them. */
        private static final int START = 1;
        private static final int MEMBER = 2;
        private static final int MEMBERS_LEFT = 3;
        /** The array, or a set of bits with the members that are found. */
        private static final int VALUES = 4;
        private static final int FOUND = 4;
        private static final int FIRST_COMPONENT = 6;

        private final ClassDesc self;
        private final ClassDesc values;
        private final List<JsonComponent> components;

        RecordCode(ClassDesc self, ClassDesc values, List<JsonComponent> components) {
            this.self = self;
            this.values = values;
            this.components = components;
        }

        private void begin(CodeBuilder code) {
            code.aload(0).invokevirtual(IN, "openObject", MethodTypeDesc.of(INT)).istore(START).iconst_m1().istore(MEMBER);
        }

        void readIntoVariables(CodeBuilder code) {
            begin(code);
            code.lconst_0().lstore(FOUND);
            int[] variables = new int[components.size()];
            int next = FIRST_COMPONENT;
            for (int index = 0; index < variables.length; index++) {
                variables[index] = next;
                TypeKind kind = kindOf(index);
                next += kind.slotSize();
                loadDefault(code, index);
                code.storeLocal(kind, variables[index]);
            }
            Label from = code.newBoundLabel();
            Label general = code.newLabel();
            Label construct = code.newLabel();
            boolean certain = false;
            for (int index = 0; index < variables.length; index++) {
                boolean optional = components.get(index).isOptional();
                Label following = code.newLabel();
                passStart(code, index, certain, optional ? following : general);
                code.loadConstant(index).istore(MEMBER);
                readInto(code, index, variables[index]);
                code.lload(FOUND).loadConstant(1L << index).lor().lstore(FOUND).labelBinding(following);
                certain |= !optional;
            }
            code.aload(0).invokevirtual(IN, "passedEndOfObject", MethodTypeDesc.of(BOOLEAN)).ifne(construct)
                    .labelBinding(general);
            loadMembers(code, () -> code.lload(FOUND));
            Label nextMember = code.newBoundLabel();
            passToNextMember(code, construct);
            if (!components.isEmpty()) choose(code, MEMBER, index -> {
                readInto(code, index, variables[index]);
                code.goto_(nextMember);
            });
            else code.goto_(nextMember);
            addMemberToMistakes(code, from);
            code.labelBinding(construct);
            rejectValues(code, () -> create(code, index -> code.loadLocal(kindOf(index), variables[index])));
        }

        private TypeKind kindOf(int index) { return TypeKind.from(components.get(index).type().type()); }

        private void loadDefault(CodeBuilder code, int index) {
            if (components.get(index).isOptional()) loadEmpty(code);
            else switch (kindOf(index)) {
                case REFERENCE -> code.aconst_null();
                case LONG -> code.lconst_0();
                case DOUBLE -> code.dconst_0();
                default -> code.iconst_0();
            }
        }

        private void readInto(CodeBuilder code, int index, int variable) {
            read(code, components.get(index).type(), 0);
            code.storeLocal(kindOf(index), variable);
        }

        /** Jumps to the label if the member is not next. A comma is before it if a member is found, which is certain or not. */
        private void passStart(CodeBuilder code, int index, boolean certain, Label otherwise) {
            if (certain) {
                passStart(code, index, false);
                code.ifeq(otherwise);
                return;
            }
            if (index == 0) {
                passStart(code, index, true);
                code.ifeq(otherwise);
                return;
            }
            Label withComma = code.newLabel();
            Label passed = code.newLabel();
            code.lload(FOUND).lconst_0().lcmp().ifne(withComma);
            passStart(code, index, true);
            code.ifeq(otherwise).goto_(passed).labelBinding(withComma);
            passStart(code, index, false);
            code.ifeq(otherwise).labelBinding(passed);
        }

        private void passStart(CodeBuilder code, int index, boolean first) {
            byte[] start = JsonRecord.startOf(components.get(index).name());
            int from = first ? 1 : 0;
            int length = start.length - from;
            code.aload(0);
            if (length <= 8) code.loadConstant(word(start, from)).loadConstant(length)
                    .invokevirtual(IN, "passed", MethodTypeDesc.of(BOOLEAN, LONG, INT));
            else if (length <= 16) code.loadConstant(word(start, from)).loadConstant(word(start, from + 8)).loadConstant(length)
                    .invokevirtual(IN, "passed", MethodTypeDesc.of(BOOLEAN, LONG, LONG, INT));
            else {
                loadRecord(code);
                code.loadConstant(index).loadConstant(from).invokevirtual(IN, "passed", MethodTypeDesc.of(BOOLEAN, RECORD, INT, BOOLEAN));
            }
        }

        void readIntoArray(CodeBuilder code) {
            begin(code);
            loadRecord(code);
            code.invokevirtual(RECORD, "values", MethodTypeDesc.of(OBJECTS)).astore(VALUES);
            loadMembers(code, code::lconst_0);
            Label nextMember = code.newBoundLabel();
            Label construct = code.newLabel();
            passToNextMember(code, construct);
            code.aload(VALUES).iload(MEMBER).aload(0).iload(MEMBER)
                    .invokestatic(self, "readMember", MethodTypeDesc.of(OBJECT, IN, INT)).aastore().goto_(nextMember);
            addMemberToMistakes(code, nextMember);
            code.labelBinding(construct);
            rejectValues(code, () -> code.aload(VALUES).invokestatic(self, "create", MethodTypeDesc.of(values, OBJECTS)));
        }

        /** Local variable 0 has the values. Their types are accessible, which those that the constructor declares need not be. */
        void createFromArray(CodeBuilder code) {
            create(code, index -> Bytecode.cast(code.aload(0).loadConstant(index).aaload(), components.get(index).type().type()));
            code.areturn();
        }

        /** Local variable 1 has the index of the member. */
        void readMember(CodeBuilder code) {
            choose(code, 1, index -> {
                JsonType type = components.get(index).type();
                read(code, type, 0);
                if (type.type().isPrimitive()) Bytecode.box(code, type.type());
                code.areturn();
            });
        }

        private void loadMembers(CodeBuilder code, Runnable loadFound) {
            code.aload(0);
            loadRecord(code);
            loadFound.run();
            code.invokevirtual(IN, "members", MethodTypeDesc.of(MEMBERS, RECORD, LONG)).astore(MEMBERS_LEFT);
        }

        /** Jumps to the label after the last one. */
        private void passToNextMember(CodeBuilder code, Label end) {
            code.iconst_m1().istore(MEMBER).aload(MEMBERS_LEFT).invokevirtual(MEMBERS, "next", MethodTypeDesc.of(INT))
                    .istore(MEMBER).iload(MEMBER).iflt(end);
        }

        /** Runs the code for the component whose index is in the local variable. */
        private void choose(CodeBuilder code, int variable, IntConsumer content) {
            List<SwitchCase> cases = new ArrayList<>();
            for (int index = 0; index < components.size(); index++) cases.add(SwitchCase.of(index, code.newLabel()));
            code.iload(variable).tableswitch(cases.getLast().target(), cases);
            for (SwitchCase choice : cases) {
                code.labelBinding(choice.target());
                content.accept(choice.caseValue());
            }
        }

        private void addMemberToMistakes(CodeBuilder code, Label from) {
            handle(code, from, MISTAKE, () -> {
                loadRecord(code);
                code.swap().iload(MEMBER).invokevirtual(RECORD, "at", MethodTypeDesc.of(MISTAKE, MISTAKE, INT));
            });
        }

        /** Calls the canonical constructor. */
        private void create(CodeBuilder code, IntConsumer loadComponent) {
            code.new_(values).dup();
            for (int index = 0; index < components.size(); index++) loadComponent.accept(index);
            code.invokespecial(values, ConstantDescs.INIT_NAME, MethodTypeDesc.of(VOID,
                    components.stream().map(JsonComponent::erasure).toList()));
        }

        /** Returns the record that the code creates, or reports that its constructor does not allow the values. */
        private void rejectValues(CodeBuilder code, Runnable createRecord) {
            Label from = code.newBoundLabel();
            createRecord.run();
            code.areturn();
            handle(code, from, REJECTION, () -> code.astore(MEMBERS_LEFT).aload(0).iload(START).aload(MEMBERS_LEFT)
                    .invokevirtual(IN, "rejected", MethodTypeDesc.of(REJECTION, INT, REJECTION)));
        }

        private void loadRecord(CodeBuilder code) { code.getstatic(self, "RECORD", RECORD); }

        void writeMembers(CodeBuilder code, int first, int end) {
            int member = 2;
            int optional = 3;
            Label from = code.newLabel();
            code.loadConstant(first).istore(member).labelBinding(from);
            for (int index = first; index < end; index++) {
                JsonComponent component = components.get(index);
                Label following = code.newLabel();
                if (index > first) code.loadConstant(index).istore(member);
                if (component.isOptional()) {
                    loadComponent(code, component);
                    code.astore(optional).aload(optional)
                            .invokestatic(OUT, "isPresent", MethodTypeDesc.of(BOOLEAN, OPTIONAL)).ifeq(following);
                    writeStart(code, index);
                    code.aload(0).aload(optional);
                } else {
                    code.aload(0);
                    loadComponent(code, component);
                    writeStart(code, index);
                }
                write(code, component.type());
                code.labelBinding(following);
            }
            Label done = code.newLabel();
            code.goto_(done);
            handle(code, from, FAILURE, () -> {
                loadRecord(code);
                code.swap().iload(member).invokevirtual(RECORD, "at", MethodTypeDesc.of(FAILURE, FAILURE, INT));
            });
            code.labelBinding(done);
        }

        private void loadComponent(CodeBuilder code, JsonComponent component) {
            code.aload(1).invokevirtual(values, component.name(), MethodTypeDesc.of(component.erasure()));
            if (!component.erasure().equals(component.type().type())) code.checkcast(component.type().type());
        }

        private void writeStart(CodeBuilder code, int index) {
            byte[] start = JsonRecord.startOf(components.get(index).name());
            code.aload(0);
            if (start.length <= 8) code.loadConstant(word(start, 0)).loadConstant(start.length)
                    .invokevirtual(OUT, "member", MethodTypeDesc.of(VOID, LONG, INT));
            else if (start.length <= 16) code.loadConstant(word(start, 0)).loadConstant(word(start, 8)).loadConstant(start.length)
                    .invokevirtual(OUT, "member", MethodTypeDesc.of(VOID, LONG, LONG, INT));
            else {
                loadRecord(code);
                code.loadConstant(index).invokevirtual(OUT, "member", MethodTypeDesc.of(VOID, RECORD, INT));
            }
        }
    }

    /** Up to 8 bytes from the place on, of which the first one is the lowest of the word. */
    private static long word(byte[] bytes, int from) {
        long word = 0;
        for (int index = from; index < Math.min(from + 8, bytes.length); index++) word |= (bytes[index] & 0xFFL) << (index - from) * 8;
        return word;
    }
}
