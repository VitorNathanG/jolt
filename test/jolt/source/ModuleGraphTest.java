package jolt.source;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Checks graph operations on every small graph against an independently computed reachability matrix. */
class ModuleGraphTest {
    private static final String CYCLE_PREFIX = "dependency cycle: ";
    private static final List<Digraph> GRAPHS = graphsOfUpToFourModules();
    private static final List<Digraph> ACYCLIC = GRAPHS.stream().filter(graph -> !graph.isCyclic()).toList();

    /** The expected totals are the known counts of labelled digraphs and labelled acyclic digraphs. */
    @Test
    void enumerationCoversEveryGraph() {
        assertEquals(1 + 1 + 4 + 64 + 4096, Set.copyOf(GRAPHS).size());
        assertEquals(1 + 1 + 3 + 25 + 543, ACYCLIC.size());
    }

    @Test
    void acyclicGraphsPlaceEveryModuleAfterItsDependencies() {
        checkEach(ACYCLIC, graph -> {
            List<String> order = SourceGraph.topologicalOrder(graph.modules("app"));
            assertEquals(graph.names(), order.stream().sorted().toList());
            for (String module : graph.names()) {
                for (String dependency : graph.importsOf(module)) {
                    assertTrue(order.indexOf(dependency) < order.indexOf(module), () -> "ordered as " + order);
                }
            }
        });
    }

    @Test
    void cyclicGraphsAreRejectedWithAnExistingCycle() {
        checkEach(GRAPHS.stream().filter(Digraph::isCyclic).toList(), graph -> {
            String message = assertThrows(SourceGraph.CycleException.class,
                    () -> SourceGraph.topologicalOrder(graph.modules("app"))).getMessage();
            assertTrue(message.startsWith(CYCLE_PREFIX), message);
            List<String> path = List.of(message.substring(CYCLE_PREFIX.length()).split(" -> ", -1));
            List<String> cycle = path.subList(0, path.size() - 1);
            assertTrue(path.size() >= 3, message);
            assertEquals(path.getFirst(), path.getLast(), message);
            assertEquals(cycle.size(), Set.copyOf(cycle).size(), message);
            for (int i = 0; i < cycle.size(); i++) {
                assertTrue(graph.names().contains(path.get(i)), message);
                assertTrue(graph.importsOf(path.get(i)).contains(path.get(i + 1)), message);
            }
        });
    }

    @Test
    void dependenciesAreExactlyTheReachableModules() {
        checkEach(ACYCLIC, graph -> {
            ApplicationGraph application = graph.application("app");
            for (String module : graph.names()) {
                assertEquals(graph.reachableFrom(module), application.dependenciesOf(module),
                        () -> "dependencies of " + module);
            }
        });
    }

    @Test
    void dependentsAreExactlyTheOtherModulesReachingASeed() {
        checkEach(ACYCLIC, graph -> {
            ApplicationGraph application = graph.application("app");
            for (List<String> seeds : subsets(graph.names())) {
                Set<String> expected = new TreeSet<>();
                for (String module : graph.names()) {
                    if (!seeds.contains(module) && graph.reachableFrom(module).stream().anyMatch(seeds::contains))
                        expected.add(module);
                }
                assertEquals(expected, application.dependentsOf(Set.copyOf(seeds)), () -> "dependents of " + seeds);
            }
        });
    }

    /** Directories and source files differ in every pair, so only names and edges can make structures equal. */
    @Test
    void structureComparesOnlyModuleNamesAndEdges() {
        List<Digraph> graphs = subsets(List.of("a", "b", "c")).stream()
                .flatMap(names -> graphsOver(names).stream()).toList();
        checkEach(graphs, left -> checkEach(graphs, right ->
                assertEquals(left.equals(right), left.application("left").sameStructureAs(right.application("right")))));
    }

    /** Names the graph in every failure, including exceptions thrown by the code under test. */
    private static void checkEach(List<Digraph> graphs, Consumer<Digraph> property) {
        for (Digraph graph : graphs) assertDoesNotThrow(() -> property.accept(graph), graph::toString);
    }

    private static List<Digraph> graphsOfUpToFourModules() {
        List<String> names = List.of("a", "b", "c", "d");
        List<Digraph> graphs = new ArrayList<>();
        for (int size = 0; size <= names.size(); size++) graphs.addAll(graphsOver(names.subList(0, size)));
        return graphs;
    }

    private static List<Digraph> graphsOver(List<String> names) {
        List<Digraph> graphs = new ArrayList<>();
        for (int edges = 0; edges < 1 << names.size() * names.size(); edges++) {
            Digraph graph = new Digraph(names, edges);
            if (!graph.hasSelfEdge()) graphs.add(graph);
        }
        return graphs;
    }

    private static List<List<String>> subsets(List<String> names) {
        List<List<String>> subsets = new ArrayList<>();
        for (int members = 0; members < 1 << names.size(); members++) {
            List<String> subset = new ArrayList<>();
            for (int i = 0; i < names.size(); i++) if ((members >> i & 1) == 1) subset.add(names.get(i));
            subsets.add(subset);
        }
        return subsets;
    }

    /** Adjacency matrix packed into an int: bit {@code from * size + to} means that from imports to. */
    private record Digraph(List<String> names, int edges) {
        boolean hasEdge(int from, int to) { return (edges >> from * names.size() + to & 1) == 1; }

        boolean hasSelfEdge() {
            for (int i = 0; i < names.size(); i++) if (hasEdge(i, i)) return true;
            return false;
        }

        boolean isCyclic() { return names.stream().anyMatch(name -> reachableFrom(name).contains(name)); }

        Set<String> importsOf(String module) {
            Set<String> imports = new TreeSet<>();
            for (int to = 0; to < names.size(); to++)
                if (hasEdge(names.indexOf(module), to)) imports.add(names.get(to));
            return imports;
        }

        /** Modules at the end of a path of at least one edge, by Warshall's transitive closure. */
        Set<String> reachableFrom(String module) {
            int size = names.size();
            boolean[][] reaches = new boolean[size][size];
            for (int from = 0; from < size; from++)
                for (int to = 0; to < size; to++) reaches[from][to] = hasEdge(from, to);
            for (int via = 0; via < size; via++)
                for (int from = 0; from < size; from++)
                    for (int to = 0; to < size; to++)
                        reaches[from][to] |= reaches[from][via] && reaches[via][to];
            Set<String> reachable = new TreeSet<>();
            for (int to = 0; to < size; to++) if (reaches[names.indexOf(module)][to]) reachable.add(names.get(to));
            return reachable;
        }

        Map<String, SourceModule> modules(String root) {
            Map<String, SourceModule> modules = new TreeMap<>();
            for (String name : names) {
                Path directory = Path.of(root, name);
                modules.put(name, new SourceModule(name, directory, List.of(new SourceFile(directory.resolve("Source.java"), "")),
                        importsOf(name)));
            }
            return modules;
        }

        ApplicationGraph application(String root) { return new ApplicationGraph(modules(root), names); }

        @Override
        public String toString() {
            return names.stream().map(name -> name + " imports " + importsOf(name)).toList().toString();
        }
    }
}
