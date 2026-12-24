package jolt.processor;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LineMap;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.Trees;
import jolt.model.Position;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;

/** Finds the places of declarations in the sources that are being compiled. */
final class PositionReader {
    private final Trees trees;

    PositionReader(Trees trees) { this.trees = trees; }

    /** The start of the type of a parameter, which follows its annotations and modifiers. */
    Position ofType(VariableElement parameter) {
        TreePath path = trees.getPath(parameter);
        return startOf(((VariableTree) path.getLeaf()).getType(), path.getCompilationUnit());
    }

    Position of(TypeElement type) {
        TreePath path = trees.getPath(type);
        return startOf(path.getLeaf(), path.getCompilationUnit());
    }

    /** The start of an annotation that the element has. */
    Position of(Element element, Class<? extends Annotation> annotation) {
        AnnotationMirror mirror = element.getAnnotationMirrors().stream()
                .filter(candidate -> ((TypeElement) candidate.getAnnotationType().asElement())
                        .getQualifiedName().contentEquals(annotation.getName()))
                .findFirst().orElseThrow();
        TreePath path = trees.getPath(element, mirror);
        return startOf(path.getLeaf(), path.getCompilationUnit());
    }

    private Position startOf(Tree tree, CompilationUnitTree unit) {
        int start = Math.toIntExact(trees.getSourcePositions().getStartPosition(unit, tree));
        LineMap lines = unit.getLineMap();
        long line = lines.getLineNumber(start);
        int lineStart = Math.toIntExact(lines.getStartPosition(line));
        try {
            CharSequence text = unit.getSourceFile().getCharContent(true);
            int lineEnd = start;
            while (lineEnd < text.length() && text.charAt(lineEnd) != '\n' && text.charAt(lineEnd) != '\r') lineEnd++;
            return new Position(unit.getSourceFile().getName(), Math.toIntExact(line),
                    text.subSequence(lineStart, lineEnd).toString(), start - lineStart);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
