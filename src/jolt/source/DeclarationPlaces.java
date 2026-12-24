package jolt.source;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ModifiersTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticListener;
import javax.tools.JavaFileObject;

/** Finds declarations of compiled classes in the sources of their module. Parses a source when it is first needed. */
public final class DeclarationPlaces {
    /** A line, counted from one and without its terminator, and the offset in that line. */
    public record Place(String file, int line, String text, int offset) {}

    /** The parser fails, or the sources do not have a declaration of the compiled classes. */
    public static final class UnreadableException extends RuntimeException {
        private UnreadableException(String message, Throwable cause) { super(message, cause); }
    }

    private final SourceModule module;
    private final Map<String, List<SourceFile>> sources;
    private final List<SourceFile> expected;
    private final Map<SourceFile, ParsedSource> parsed = new HashMap<>();

    /**
     * The sources with the expected file names are parsed together when one of them is needed, because the start of the
     * parser takes longer than a small source.
     */
    public DeclarationPlaces(SourceModule module, Set<String> expectedFileNames) {
        this.module = module;
        this.sources = module.sources().stream()
                .collect(Collectors.groupingBy(SourceFile::nameInClassFiles));
        this.expected = expectedFileNames.stream()
                .flatMap(name -> sources.getOrDefault(name, List.of()).stream()).toList();
    }

    /** The keyword of the module declaration, which the module must have. */
    public Place ofModule() {
        ParsedSource source = parse(module.declaration().orElseThrow());
        return source.nameOf(source.unit.getModule());
    }

    /** Finds a class by the names of the classes around it, from the outermost, and its own. */
    public TypePlaces ofType(String fileName, String packageName, List<String> names) {
        return sources.getOrDefault(fileName, List.of()).stream()
                .map(this::parse)
                .filter(source -> packageName.equals(Objects.toString(source.unit.getPackageName())))
                .flatMap(source -> source.find(names).stream())
                .findFirst()
                .orElseThrow(() -> new UnreadableException(
                        "no " + fileName + " declares " + packageName + "." + String.join(".", names), null));
    }

    private ParsedSource parse(SourceFile source) {
        if (!parsed.containsKey(source)) parseTogether(expected.contains(source) ? expected : List.of(source));
        return parsed.get(source);
    }

    private void parseTogether(List<SourceFile> sources) {
        LastPosition reported = new LastPosition();
        try {
            JavacTask task = SourceParser.taskFor(sources, reported);
            Iterator<? extends CompilationUnitTree> units = task.parse().iterator();
            Trees trees = Trees.instance(task);
            for (SourceFile source : sources) parsed.put(source, new ParsedSource(source, units.next(), trees, reported));
        } catch (IOException | RuntimeException e) {
            throw new UnreadableException("the parser fails with " + e, e);
        }
    }

    /** Remembers where the last message of the parser was. */
    private static final class LastPosition implements DiagnosticListener<JavaFileObject> {
        private long value;

        @Override public void report(Diagnostic<? extends JavaFileObject> diagnostic) { value = diagnostic.getPosition(); }
    }

    private record ParsedSource(SourceFile source, CompilationUnitTree unit, Trees trees, LastPosition reported) {
        private Optional<TypePlaces> find(List<String> names) {
            List<? extends Tree> declarations = unit.getTypeDecls();
            ClassTree found = null;
            for (String name : names) {
                Optional<ClassTree> next = declarations.stream()
                        .filter(ClassTree.class::isInstance).map(ClassTree.class::cast)
                        .filter(type -> type.getSimpleName().contentEquals(name)).findFirst();
                if (next.isEmpty()) return Optional.empty();
                found = next.get();
                declarations = found.getMembers();
            }
            return Optional.of(new TypePlaces(this, found));
        }

        /** Where the compiler reports an error about a declaration. Only a message for its tree tells this. */
        private Place nameOf(Tree declaration) {
            reported.value = Diagnostic.NOPOS;
            trees.printMessage(Diagnostic.Kind.ERROR, "", declaration, unit);
            if (reported.value == Diagnostic.NOPOS)
                throw new UnreadableException("the parser gives no position for a declaration in " + source, null);
            return placeAt(reported.value);
        }

        private Place startOf(Tree tree) { return placeAt(trees.getSourcePositions().getStartPosition(unit, tree)); }

        private Place startOf(ModifiersTree modifiers, String annotation) {
            List<? extends AnnotationTree> annotations = modifiers.getAnnotations();
            String simpleName = annotation.substring(annotation.lastIndexOf('.') + 1);
            return startOf(find(annotations, annotation).or(() -> find(annotations, simpleName)).orElseThrow(() ->
                    new UnreadableException(source + " has no annotation " + annotation + " at the declaration", null)));
        }

        private static Optional<AnnotationTree> find(List<? extends AnnotationTree> annotations, String name) {
            return annotations.stream().map(AnnotationTree.class::cast)
                    .filter(annotation -> annotation.getAnnotationType().toString().equals(name)).findFirst();
        }

        private Place placeAt(long position) {
            int start = Math.toIntExact(position);
            LineMap lines = unit.getLineMap();
            long line = lines.getLineNumber(start);
            int lineStart = Math.toIntExact(lines.getStartPosition(line));
            String text = source.text();
            int lineEnd = start;
            while (lineEnd < text.length() && text.charAt(lineEnd) != '\n' && text.charAt(lineEnd) != '\r') lineEnd++;
            return new Place(source.path().toString(), Math.toIntExact(line),
                    text.substring(lineStart, lineEnd), start - lineStart);
        }
    }

    /** Places in the declaration of a class. */
    public static final class TypePlaces {
        private final ParsedSource source;
        private final ClassTree tree;

        private TypePlaces(ParsedSource source, ClassTree tree) {
            this.source = source;
            this.tree = tree;
        }

        /** The keyword, such as class or record, at which errors about the class are reported. */
        public Place keyword() { return source.nameOf(tree); }

        /** The first modifier or annotation, or the keyword if there is none. */
        public Place start() { return source.startOf(tree); }

        /** Finds an annotation by its qualified name, or else the first one written with its simple name. */
        public Place annotation(String name) { return source.startOf(tree.getModifiers(), name); }

        /** The name of a component of a record. */
        public Place component(String name) {
            return source.nameOf(tree.getMembers().stream()
                    .filter(VariableTree.class::isInstance).map(VariableTree.class::cast)
                    .filter(member -> member.getName().contentEquals(name)).findFirst().orElseThrow());
        }

        /**
         * One of the methods with a name, in the order of their declarations. A constructor has the name that it has in
         * class files. Nothing if the source has another number of them, because the compiler added one.
         */
        public Optional<MethodPlaces> method(String name, int index, int count) {
            List<MethodTree> methods = tree.getMembers().stream()
                    .filter(MethodTree.class::isInstance).map(MethodTree.class::cast)
                    .filter(method -> method.getName().contentEquals(name)).toList();
            return methods.size() == count ? Optional.of(new MethodPlaces(source, methods.get(index))) : Optional.empty();
        }
    }

    /** Places in the declaration of a method or constructor. */
    public static final class MethodPlaces {
        private final ParsedSource source;
        private final MethodTree tree;

        private MethodPlaces(ParsedSource source, MethodTree tree) {
            this.source = source;
            this.tree = tree;
        }

        public Place name() { return source.nameOf(tree); }

        /** Finds an annotation by its qualified name, or else the first one written with its simple name. */
        public Place annotation(String name) { return source.startOf(tree.getModifiers(), name); }

        public Place parameterName(int index) { return source.nameOf(parameter(index)); }

        /** The start of the type of a parameter, which follows its annotations and modifiers. */
        public Place parameterType(int index) { return source.startOf(parameter(index).getType()); }

        private VariableTree parameter(int index) { return tree.getParameters().get(index); }
    }
}
