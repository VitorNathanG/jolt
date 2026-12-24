package jolt.processor;

import com.sun.source.util.Trees;
import jolt.api.Service;
import jolt.model.ModuleModel;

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

/** Annotation-processing entry point for compile-time application wiring. Processes one compilation of one module. */
public final class JoltProcessor extends AbstractProcessor {
    private final String module;
    private final Wiring wiring;
    private ProcessorDiagnostics diagnostics;
    private BeanOrderer beanOrderer;
    private BootstrapGenerator generator;
    private ModuleModel model;

    public JoltProcessor(String module, Wiring wiring) {
        this.module = module;
        this.wiring = wiring;
    }

    /** The objects of the module, after a compilation without errors. */
    public ModuleModel model() {
        if (model == null) throw new IllegalStateException("no bootstrap was generated for module " + module);
        return model;
    }

    @Override
    public synchronized void init(ProcessingEnvironment environment) {
        super.init(environment);
        diagnostics = new ProcessorDiagnostics(environment.getMessager());
        beanOrderer = new BeanOrderer(diagnostics);
        generator = new BootstrapGenerator(environment.getFiler(), wiring);
    }

    /** Claims no annotation, because it receives those of the application too. */
    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        if (model == null && !round.processingOver()) generateBootstrap(round);
        return false;
    }

    private void generateBootstrap(RoundEnvironment round) {
        ModuleElement declaration = new DeclarationReader(processingEnv.getElementUtils(), diagnostics).read(round, module);
        if (declaration == null) return;
        Types types = processingEnv.getTypeUtils();
        Elements elements = processingEnv.getElementUtils();
        TypeRules rules = new TypeRules(elements, declaration);
        PositionReader positions = new PositionReader(Trees.instance(processingEnv));
        Map<String, BeanModel> beans = new ApplicationModelReader(types, rules,
                new ReferenceReader(types, elements, rules, diagnostics), positions, diagnostics)
                .read(round.getElementsAnnotatedWith(Service.class), RouteReader.controllersIn(round));
        List<ControllerModel> controllers =
                new RouteReader(types, elements, rules, positions, diagnostics, declaration).read(round, beans.values());
        List<BeanModel> orderedBeans = beanOrderer.order(beans);
        if (diagnostics.hasErrors()) return;
        try {
            model = generator.generate(module, orderedBeans, controllers);
        } catch (IOException e) {
            diagnostics.error(null, "cannot generate Jolt module bootstrap: " + e.getMessage());
        }
    }

    /** Every module needs a bootstrap, also one that uses no annotation. */
    @Override
    public Set<String> getSupportedAnnotationTypes() { return Set.of("*"); }

    @Override
    public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
}
