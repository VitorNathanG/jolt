package jolt.processor;

import jolt.model.CreationOrder;
import jolt.model.Dependency;
import jolt.model.ObjectModel;

import javax.lang.model.element.VariableElement;
import javax.lang.model.util.ElementFilter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Orders same-module beans by constructor dependencies and rejects cycles. */
final class BeanOrderer {
    private final ProcessorDiagnostics diagnostics;

    BeanOrderer(ProcessorDiagnostics diagnostics) { this.diagnostics = diagnostics; }

    List<BeanModel> order(Map<String, BeanModel> beans) {
        List<BeanModel> ordered = new ArrayList<>();
        Set<String> completed = new HashSet<>();
        while (ordered.size() < beans.size()) {
            boolean progressed = appendReadyBeans(beans, completed, ordered);
            if (!progressed) {
                reportCycle(beans);
                return List.of();
            }
        }
        return List.copyOf(ordered);
    }

    /** Only dependencies on classes are known to be satisfied inside the module. */
    private void reportCycle(Map<String, BeanModel> beans) {
        Map<String, BeanModel> byBinaryName =
                beans.values().stream().collect(Collectors.toMap(BeanModel::binaryName, bean -> bean));
        List<ObjectModel> objects = beans.values().stream().map(BeanModel::object).toList();
        CreationOrder.Cycle cycle = new CreationOrder(objects, dependency ->
                dependency.kind() == Dependency.Kind.CLASS && byBinaryName.containsKey(dependency.type())
                        ? List.of(dependency.type()) : List.of()).cycle().orElseThrow();
        BeanModel first = byBinaryName.get(cycle.types().getFirst());
        VariableElement parameter = ElementFilter.constructorsIn(first.origin().getEnclosedElements())
                .getFirst().getParameters().get(cycle.dependency());
        diagnostics.error(parameter, cycle.toString());
    }

    private static boolean appendReadyBeans(Map<String, BeanModel> beans, Set<String> completed,
                                            List<BeanModel> ordered) {
        boolean progressed = false;
        for (BeanModel bean : beans.values()) {
            if (completed.contains(bean.typeName())) continue;
            boolean ready = bean.dependencies().stream()
                    .filter(DependencyModel.OnClass.class::isInstance)
                    .map(dependency -> ((DependencyModel.OnClass) dependency).typeName())
                    .filter(beans::containsKey)
                    .allMatch(completed::contains);
            if (ready) {
                ordered.add(bean);
                completed.add(bean.typeName());
                progressed = true;
            }
        }
        return progressed;
    }
}
