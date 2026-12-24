package jolt.source;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.DirectiveTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.ModuleTree;
import com.sun.source.tree.RequiresTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.lang.model.SourceVersion;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/**
 * The names in one source that can lead to other modules, as the parser of the compiler reads them. The parser recovers
 * from syntax errors, but can lose names then.
 *
 * @param declaredPackage the package, if the source declares one with a complete name
 * @param imported the complete names in imports, which can end in {@code *}
 * @param importedModules the names in {@code import module}
 * @param requiredModules the names in the {@code requires} directives of a module declaration
 * @param qualified the other names of at least two parts, in their longest written form
 * @param error why the source has no package although it needs one, or cannot be parsed at all
 */
record SourceNames(Optional<String> declaredPackage, Set<String> imported, Set<String> importedModules,
                   Set<String> requiredModules, Set<String> qualified, Optional<String> error) {
    private static final JavaCompiler COMPILER = ToolProvider.getSystemJavaCompiler();
    /** The parser gets the text of its source and opens no file, so there is nothing to close. */
    private static final JavaFileManager FILES =
            COMPILER.getStandardFileManager(null, null, StandardCharsets.UTF_8);

    static SourceNames of(SourceFile source) {
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try {
            JavacTask task = (JavacTask) COMPILER.getTask(Writer.nullWriter(), FILES, diagnostics,
                    List.of("-proc:none"), null, List.of(source.toFileObject()));
            return read(source, task.parse().iterator().next(), diagnostics);
        } catch (IOException | RuntimeException | StackOverflowError e) {
            requireNotFatal(e);
            return new SourceNames(Optional.empty(), Set.of(), Set.of(), Set.of(), Set.of(),
                    Optional.of(source.path() + ": javac cannot parse the source"));
        }
    }

    /** The compiler wraps errors of the JVM in exceptions. */
    static void requireNotFatal(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof VirtualMachineError fatal && !(fatal instanceof StackOverflowError)) throw fatal;
    }

    private static SourceNames read(SourceFile source, CompilationUnitTree unit,
                                    DiagnosticCollector<JavaFileObject> diagnostics) {
        Optional<String> declaredPackage = Optional.ofNullable(unit.getPackageName()).map(ExpressionTree::toString)
                .filter(name -> SourceVersion.isName(name) && !source.isDeclaration());
        Set<String> imported = new HashSet<>();
        Set<String> importedModules = new HashSet<>();
        for (ImportTree tree : unit.getImports()) {
            String name = tree.getQualifiedIdentifier().toString();
            if (isComplete(name)) (tree.isModule() ? importedModules : imported).add(name);
        }
        Set<String> requiredModules = new HashSet<>();
        QualifiedNames qualified = new QualifiedNames();
        ModuleTree module = unit.getModule();
        if (module != null) {
            qualified.scan(module.getAnnotations(), null);
            for (DirectiveTree directive : module.getDirectives())
                if (directive instanceof RequiresTree requires)
                    requiredModules.add(requires.getModuleName().toString());
        }
        if (unit.getPackage() != null) qualified.scan(unit.getPackage().getAnnotations(), null);
        qualified.scan(unit.getTypeDecls(), null);
        return new SourceNames(declaredPackage, imported, importedModules, requiredModules, qualified.found,
                source.isDeclaration() || declaredPackage.isPresent()
                        ? Optional.empty() : missingPackage(source, unit, diagnostics));
    }

    /** The parser puts a placeholder that is no name where a part of an unfinished import is missing. */
    private static boolean isComplete(String imported) {
        return SourceVersion.isName(imported.endsWith(".*") ? imported.substring(0, imported.length() - 2) : imported);
    }

    /** An earlier syntax error can hide a package that is there, so it is reported instead. */
    private static Optional<String> missingPackage(SourceFile source, CompilationUnitTree unit,
                                                   DiagnosticCollector<JavaFileObject> diagnostics) {
        if (unit.getPackageName() == null) {
            Optional<String> syntaxError = diagnostics.getDiagnostics().stream()
                    .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                    .map(Diagnostic::toString)
                    .findFirst();
            if (syntaxError.isPresent()) return syntaxError;
            if (unit.getImports().isEmpty() && unit.getTypeDecls().isEmpty() && unit.getModule() == null)
                return Optional.empty();
        }
        return Optional.of(source.path() + ": the source declares no package");
    }

    private static final class QualifiedNames extends TreeScanner<Void, Void> {
        private final Set<String> found = new HashSet<>();

        @Override
        public Void visitMemberSelect(MemberSelectTree tree, Void unused) {
            Optional<String> name = nameOf(tree);
            if (name.isEmpty()) return super.visitMemberSelect(tree, unused);
            found.add(name.get());
            return null;
        }

        /** Nothing if the expression contains more than names, such as a call. */
        private static Optional<String> nameOf(ExpressionTree tree) {
            return switch (tree) {
                case IdentifierTree identifier -> Optional.of(identifier.getName().toString());
                case MemberSelectTree select ->
                        nameOf(select.getExpression()).map(start -> start + "." + select.getIdentifier());
                default -> Optional.empty();
            };
        }
    }
}
