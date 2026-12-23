package jolt.processor;

import javax.annotation.processing.Messager;
import javax.lang.model.element.Element;
import javax.tools.Diagnostic;

/** Owns annotation-processor diagnostics and tracks whether generation is safe. */
final class ProcessorDiagnostics {
    private final Messager messager;
    private boolean errors;

    ProcessorDiagnostics(Messager messager) { this.messager = messager; }

    void error(Element element, String message) {
        errors = true;
        messager.printMessage(Diagnostic.Kind.ERROR, message, element);
    }

    /** Prevents the generation because of an error that the compiler reports itself. */
    void errorReportedByCompiler() { errors = true; }

    boolean hasErrors() { return errors; }
}
