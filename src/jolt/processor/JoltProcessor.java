package jolt.processor;

import jolt.api.Service;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Annotation-processing entry point for compile-time application wiring. */
public final class JoltProcessor extends AbstractProcessor {
    static final String MODULE_OPTION = "jolt.module";

    private ProcessorDiagnostics diagnostics;
    private BeanOrderer beanOrderer;
    private BootstrapGenerator generator;
    private boolean generated;

    @Override
    public synchronized void init(ProcessingEnvironment environment) {
        super.init(environment);
        diagnostics = new ProcessorDiagnostics(environment.getMessager());
        beanOrderer = new BeanOrderer(diagnostics);
        generator = new BootstrapGenerator(environment.getFiler());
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

        ModuleElement declaration = new DeclarationReader(processingEnv.getElementUtils(), diagnostics).read(round, module);
        if (declaration == null) return;
        Types types = processingEnv.getTypeUtils();
        Elements elements = processingEnv.getElementUtils();
        TypeRules rules = new TypeRules(elements, declaration);
        Map<String, BeanModel> beans = new ApplicationModelReader(types, rules,
                new ReferenceReader(types, elements, rules, diagnostics), diagnostics)
                .read(round.getElementsAnnotatedWith(Service.class), RouteReader.controllersIn(round));
        List<ControllerModel> controllers =
                new RouteReader(types, elements, rules, diagnostics, declaration).read(round, beans.values());
        List<BeanModel> orderedBeans = beanOrderer.order(beans);
        if (diagnostics.hasErrors()) return;
        try {
            generator.generate(module, orderedBeans, controllers);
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
