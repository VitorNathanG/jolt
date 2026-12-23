package jolt.processor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
                List<String> cycle = beans.keySet().stream()
                        .filter(name -> !completed.contains(name)).sorted().toList();
                diagnostics.error(null, "constructor dependency cycle inside module: " + cycle);
                return List.of();
            }
        }
        return List.copyOf(ordered);
    }

    private static boolean appendReadyBeans(Map<String, BeanModel> beans, Set<String> completed,
                                            List<BeanModel> ordered) {
        boolean progressed = false;
        for (BeanModel bean : beans.values()) {
            if (completed.contains(bean.typeName())) continue;
            boolean ready = bean.dependencies().stream()
                    .filter(DependencyModel.OnClass.class::isInstance)
                    .map(dependency -> ((DependencyModel.OnClass) dependency).type())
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
