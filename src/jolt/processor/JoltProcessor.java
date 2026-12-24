package jolt.processor;

import com.sun.source.util.Trees;
import jolt.api.Service;
import jolt.model.ModuleModel;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Annotation-processing entry point for compile-time application wiring. Processes one compilation of one module. */
public final class JoltProcessor extends AbstractProcessor {
    private final String module;
    private final Wiring wiring;
    private ProcessorDiagnostics diagnostics;
    private BeanOrderer beanOrderer;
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
        TypeRules rules = new TypeRules(types, elements, declaration);
        rejectReservedNames(round);
        PositionReader positions = new PositionReader(Trees.instance(processingEnv));
        Map<String, BeanModel> beans = new ApplicationModelReader(types, rules,
                new ReferenceReader(types, rules, diagnostics), positions, diagnostics)
                .read(round.getElementsAnnotatedWith(Service.class), RouteReader.controllersIn(round));
        List<ControllerModel> controllers =
                new RouteReader(types, elements, rules, positions, diagnostics, declaration).read(round, beans.values());
        List<BeanModel> orderedBeans = beanOrderer.order(beans);
        if (diagnostics.hasErrors()) return;
        BootstrapGenerator generator = new BootstrapGenerator(module, orderedBeans, controllers);
        try {
            write(generator.generate(wiring), orderedBeans);
            model = generator.model();
        } catch (GeneratedClasses.LimitException e) {
            diagnostics.error(null, e.getMessage());
        } catch (IOException e) {
            diagnostics.error(null, "cannot generate Jolt module bootstrap: " + e.getMessage());
        }
    }

    private void write(GeneratedClasses classes, List<BeanModel> beans) throws IOException {
        Element[] origins = beans.stream().map(BeanModel::origin).toArray(Element[]::new);
        for (Map.Entry<String, byte[]> generated : classes.byName().entrySet())
            try (OutputStream file = processingEnv.getFiler().createClassFile(generated.getKey(), origins).openOutputStream()) {
                file.write(generated.getValue());
            }
    }

    private void rejectReservedNames(RoundEnvironment round) {
        for (TypeElement type : ElementFilter.typesIn(round.getRootElements())) {
            String name = type.getSimpleName().toString();
            if (type.getQualifiedName().contentEquals(module + "." + name)
                    && (name.equals(ModuleModel.BOOTSTRAP) || name.startsWith(ModuleModel.BOOTSTRAP + "$")))
                diagnostics.error(type, "the name " + name + " is reserved for generated classes");
        }
    }

    /** Every module needs a bootstrap, also one that uses no annotation. */
    @Override
    public Set<String> getSupportedAnnotationTypes() { return Set.of("*"); }

    @Override
    public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
}
