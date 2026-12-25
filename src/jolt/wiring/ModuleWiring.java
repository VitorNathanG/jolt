package jolt.wiring;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import jolt.api.Config;
import jolt.api.Service;
import jolt.model.ModuleModel;
import jolt.model.Position;
import jolt.source.DeclarationPlaces;
import jolt.source.SourceModule;
import jolt.web.Controller;

/** Finds the objects of compiled modules, and generates the source that creates and connects them. */
public final class ModuleWiring {
    /** Why a module cannot be used. The position is in one of its sources, if one of them has the cause. */
    public record Error(String message, Optional<Position> position) {}

    public sealed interface Result {
        /** The objects, and the generated sources by the binary names of their classes. */
        record Generated(ModuleModel model, Map<String, String> sources) implements Result {}

        record Rejected(List<Error> errors) implements Result {}
    }

    private final Wiring wiring;
    private final PlatformClasses platform;

    public ModuleWiring(Path frameworkJar, List<Path> libraries, Wiring wiring) {
        this.wiring = wiring;
        this.platform = new PlatformClasses(frameworkJar, libraries);
    }

    /**
     * Reads a module that was compiled without errors. Gets its class files by the binary names of their classes, with the
     * module declaration, and the directories with the class files of the modules that it can use.
     */
    public Result read(SourceModule module, Map<String, Path> files, List<Path> dependencies) throws IOException {
        try {
            ModuleErrors errors = new ModuleErrors(new PositionReader(new DeclarationPlaces(module, Set.of())));
            new DeclarationReader(errors).validate(module.name(), files, dependencies);
            return errors.isEmpty() ? read(module, new ClassFinder(module.name(), files, dependencies, platform))
                    : new Result.Rejected(errors.all());
        } catch (ClassFinder.MissingClassException | GeneratedSource.LimitException e) {
            return rejected(e.getMessage());
        } catch (DeclarationPlaces.UnreadableException e) {
            return rejected("Jolt cannot read the compiled classes: " + e.getMessage());
        } catch (StackOverflowError | OutOfMemoryError e) {
            return rejected("Jolt cannot read the compiled classes: " + e);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static Result rejected(String message) {
        return new Result.Rejected(List.of(new Error(message, Optional.empty())));
    }

    private Result read(SourceModule module, ClassFinder classes) {
        List<CompiledClass> ownClasses = classes.ownClasses();
        Set<String> sourcesOfObjects = ownClasses.stream()
                .filter(type -> type.has(Service.class) || type.has(Controller.class) || type.has(Config.class)
                        || ResourceReader.hasResources(type))
                .map(CompiledClass::sourceFile).collect(Collectors.toSet());
        PositionReader positions = new PositionReader(new DeclarationPlaces(module, sourcesOfObjects));
        ModuleErrors errors = new ModuleErrors(positions);
        TypeRules rules = new TypeRules(module.mainPackage(), classes);
        rejectReservedNames(module.mainPackage(), ownClasses, errors);
        ConfigurationReader configurationReader = new ConfigurationReader(classes, rules, positions, errors);
        List<ConfigurationModel> configurations = configurationReader.read(ownClasses);
        List<ResourceModel> resources =
                new ResourceReader(classes, rules, configurationReader, positions, errors).read(ownClasses);
        JsonTypeReader json = new JsonTypeReader(classes, rules);
        Map<String, BeanModel> beans = new ApplicationModelReader(rules, new ReferenceReader(classes, rules, errors),
                configurationReader, json, positions, errors).read(ownClasses);
        List<ControllerModel> controllers =
                new RouteReader(classes, rules, configurationReader, json, positions, errors).read(ownClasses, beans.values());
        List<BeanModel> orderedBeans = new BeanOrderer(errors).order(beans);
        if (!errors.isEmpty()) return new Result.Rejected(errors.all());
        BootstrapGenerator generator =
                new BootstrapGenerator(module.name(), module.mainPackage(), classes, configurations, resources, orderedBeans, controllers, json.records());
        return new Result.Generated(generator.model(), generator.generate(wiring));
    }

    private static void rejectReservedNames(String mainPackage, List<CompiledClass> classes, ModuleErrors errors) {
        for (CompiledClass type : classes) {
            String name = type.simpleName();
            if (type.enclosing().isEmpty() && type.packageName().equals(mainPackage)
                    && (name.equals(ModuleModel.BOOTSTRAP) || name.startsWith(ModuleModel.BOOTSTRAP + "$")))
                errors.add(type, "the name " + name + " is reserved for generated classes");
        }
    }
}
