package jolt.source;

import com.sun.source.util.JavacTask;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import javax.tools.DiagnosticListener;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/** Creates tasks of the compiler that parse sources and resolve no symbols. */
final class SourceParser {
    private static final JavaCompiler COMPILER = ToolProvider.getSystemJavaCompiler();
    /** The parser gets the text of its source and opens no file, so there is nothing to close. */
    private static final JavaFileManager FILES =
            COMPILER.getStandardFileManager(null, null, StandardCharsets.UTF_8);

    private SourceParser() {}

    /** The listener receives every message. Without the option, the compiler drops those after the hundredth error. */
    static JavacTask taskFor(List<SourceFile> sources, DiagnosticListener<JavaFileObject> listener) {
        return (JavacTask) COMPILER.getTask(Writer.nullWriter(), FILES, listener,
                List.of("-proc:none", "-Xmaxerrs", "0"), null,
                sources.stream().map(SourceFile::toFileObject).toList());
    }
}
