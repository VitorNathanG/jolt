package jolt.processor;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Annotation-processing entry point for compile-time application wiring. */
public final class JoltProcessor extends AbstractProcessor {
    static final String MODULE_OPTION = "jolt.module";

    private ProcessorDiagnostics diagnostics;
    private ApplicationModelReader modelReader;
    private BeanOrderer beanOrderer;
    private BootstrapGenerator generator;
    private boolean generated;

    @Override
    public synchronized void init(ProcessingEnvironment environment) {
        super.init(environment);
        diagnostics = new ProcessorDiagnostics(environment.getMessager());
        modelReader = new ApplicationModelReader(
                environment.getTypeUtils(), environment.getElementUtils(), diagnostics);
        beanOrderer = new BeanOrderer(diagnostics);
        generator = new BootstrapGenerator(environment.getFiler(), getClass().getName());
    }

    /** Claims no annotation, because it receives those of the application too. */
    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        if (!generated && !round.processingOver()) generateBootstrap(round);
        return false;
    }

    private void generateBootstrap(RoundEnvironment round) {
        String module = processingEnv.getOptions().get(MODULE_OPTION);
        if (module == null || module.isBlank()) {
            diagnostics.error(null, "missing processor option -A" + MODULE_OPTION + "=<name>");
            return;
        }

        Map<String, BeanModel> beans = modelReader.read(round, module);
        List<BeanModel> orderedBeans = beanOrderer.order(beans);
        if (diagnostics.hasErrors()) return;
        try {
            generator.generate(module, orderedBeans);
            generated = true;
        } catch (IOException e) {
            diagnostics.error(null, "cannot generate Jolt module bootstrap: " + e.getMessage());
        }
    }

    /** Every module needs a bootstrap, also one that uses no annotation. */
    @Override
    public Set<String> getSupportedAnnotationTypes() { return Set.of("*"); }

    @Override
    public Set<String> getSupportedOptions() { return Set.of(MODULE_OPTION); }

    @Override
    public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
}
