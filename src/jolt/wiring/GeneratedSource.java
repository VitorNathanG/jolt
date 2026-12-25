package jolt.wiring;

import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The source of one generated class, whose members are added in their order. It imports the types that it names, because an import
 * also finds a type if a class in the package of the source has the name of the first part of a package.
 */
final class GeneratedSource {
    /** The content of a class needs more than the format of class files allows. */
    static final class LimitException extends RuntimeException {
        LimitException(String type, String reason) { super("cannot generate " + type + ": " + reason); }
    }

    /** The names of generated classes start with it, so types of others with such a name are not imported. */
    private static final String PREFIX = "Jolt";
    /** Variables and fields that are visible where generated code names a class before a dot, where they would hide it. */
    private static final List<String> VARIABLES =
            List.of("context", "dependencies", "settings", "values", "routes", "controller", "request", "bodies", "input", "output",
                    "CONSTANTS", "INSTANCE");
    private static final String INDENTATION = "    ";

    private final String packageName;
    private final String className;
    private final ClassFinder classes;
    private final SourceText text;
    /** The type that each simple name means, or an empty text for a name that must not be used. */
    private final Map<String, String> meanings = new HashMap<>();
    private final SortedSet<String> imports = new TreeSet<>();
    private final List<String> members = new ArrayList<>();

    GeneratedSource(String packageName, String className, ClassFinder classes) {
        this.packageName = packageName;
        this.className = className;
        this.classes = classes;
        this.text = new SourceText(this::nameOf, classes);
        reserve(VARIABLES);
    }

    String binaryName() { return packageName + "." + className; }

    String className() { return className; }

    /** Makes the source name other types with such a simple name by their package. Must be called before it names any type. */
    void reserve(Collection<String> simpleNames) { simpleNames.forEach(name -> meanings.put(name, "")); }

    /** Whether a variable hides the package in an expression, so that a type of it must be imported there. */
    boolean hidesPackageOf(ClassDesc type) { return VARIABLES.contains(type.packageName().split("\\.", 2)[0]); }

    /** A class of the application can have the name of the annotation. */
    String overrideAnnotation() { return "@" + nameOf(Override.class); }

    private String nameOf(String typePackage, String simpleName) {
        String qualified = typePackage + "." + simpleName;
        if (simpleName.startsWith(PREFIX)) return qualified;
        String meaning = meanings.putIfAbsent(simpleName, qualified);
        if (meaning != null) return meaning.equals(qualified) ? simpleName : qualified;
        // Every source knows the types of java.lang, unless its package has one with the same name.
        boolean known = typePackage.equals(packageName)
                || typePackage.equals("java.lang") && !classes.contains(packageName, simpleName);
        if (!known) imports.add(qualified);
        return simpleName;
    }

    /** The name of a type of the JDK or the framework, also of a nested one. */
    String nameOf(Class<?> type) {
        String[] names = type.getCanonicalName().substring(type.getPackageName().length() + 1).split("\\.");
        return nameOf(type.getPackageName(), names[0])
                + Arrays.stream(names).skip(1).map(name -> "." + name).collect(Collectors.joining());
    }

    /** The name of a class without type arguments. */
    String nameOf(ClassDesc type) {
        if (type.isArray()) return nameOf(type.componentType()) + "[]";
        return type.isPrimitive() ? type.displayName() : text.nameOf(classes.find(type, binaryName()));
    }

    String nameOf(Signature type) { return text.nameOf(type, binaryName()); }

    CompiledClass find(ClassDesc type) { return classes.find(type, binaryName()); }

    /** The name of a constant of an enum in the framework. */
    String nameOf(Enum<?> constant) { return nameOf(constant.getDeclaringClass()) + "." + constant.name(); }

    /** The lines have an indentation relative to that of the member. */
    void add(String member) { members.add(member); }

    boolean isEmpty() { return members.isEmpty(); }

    /** Lines with the given number of levels before each. */
    static String indented(int levels, String lines) {
        return lines.lines().map(line -> line.isEmpty() ? line : INDENTATION.repeat(levels) + line)
                .collect(Collectors.joining("\n"));
    }

    /** The arguments of a call after its opening parenthesis, each on its own line if they are long. */
    static String arguments(List<String> arguments) {
        String line = String.join(", ", arguments);
        return line.length() <= 90 ? line
                : "\n" + arguments.stream().map(argument -> indented(2, argument)).collect(Collectors.joining(",\n"));
    }

    String write(String modifiers) {
        return "package " + packageName + ";\n\n"
                + imports.stream().map(name -> "import " + name + ";\n").collect(Collectors.joining())
                + (imports.isEmpty() ? "" : "\n")
                + "/** Generated by Jolt. A change here has no effect. */\n" + modifiers + " class " + className + " {\n"
                + members.stream().map(member -> indented(1, member)).collect(Collectors.joining("\n\n")) + "\n}\n";
    }
}
