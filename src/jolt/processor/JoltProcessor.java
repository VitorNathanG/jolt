package jolt.processor;

import jolt.api.Controller;
import jolt.api.Delete;
import jolt.api.Get;
import jolt.api.Patch;
import jolt.api.Post;
import jolt.api.Put;
import jolt.api.Service;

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

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        if (generated || round.processingOver()) return false;
        String module = processingEnv.getOptions().get(MODULE_OPTION);
        if (module == null || module.isBlank()) {
            diagnostics.error(null, "missing processor option -A" + MODULE_OPTION + "=<name>");
            return true;
        }

        Map<String, BeanModel> beans = modelReader.read(round, module);
        List<BeanModel> orderedBeans = beanOrderer.order(beans);
        if (diagnostics.hasErrors()) return true;
        try {
            generator.generate(module, orderedBeans);
            generated = true;
        } catch (IOException e) {
            diagnostics.error(null, "cannot generate Jolt module bootstrap: " + e.getMessage());
        }
        return true;
    }

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return Set.of(
                Service.class.getName(), Controller.class.getName(),
                Get.class.getName(), Get.Routes.class.getCanonicalName(),
                Post.class.getName(), Post.Routes.class.getCanonicalName(),
                Put.class.getName(), Put.Routes.class.getCanonicalName(),
                Patch.class.getName(), Patch.Routes.class.getCanonicalName(),
                Delete.class.getName(), Delete.Routes.class.getCanonicalName());
    }

    @Override
    public Set<String> getSupportedOptions() { return Set.of(MODULE_OPTION); }

    @Override
    public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
}
