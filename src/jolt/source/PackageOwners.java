package jolt.source;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** The module that owns each package of an application. */
final class PackageOwners {
    private final Map<String, String> owners = new HashMap<>();
    private final Map<String, Set<String>> fileNames = new HashMap<>();

    /** Fails if a package has more than one owner, or if one is the main package of several modules. */
    PackageOwners(Map<String, List<SourceFile>> modules, Map<String, String> mainPackages) {
        Map<String, Set<String>> claims = new TreeMap<>();
        modules.forEach((module, sources) -> {
            add(claims, mainPackages.get(module), module);
            for (SourceFile source : sources)
                source.names().declaredPackage().ifPresent(name -> {
                    add(claims, name, module);
                    fileNames.computeIfAbsent(name, ignored -> new HashSet<>()).add(source.typeName());
                });
        });
        claims.forEach((name, claimants) -> {
            if (claimants.size() > 1)
                throw new SourceGraph.ConflictException(
                        "package " + name + " is in more than one module: " + String.join(", ", claimants)
                                + (claimants.stream().allMatch(module -> SourceModule.packagesOf(modules.get(module)).contains(name)) ? ""
                                : " — Jolt generates a class of each module in the package that all its sources share"));
            // No name can lead to a main package without sources.
            if (fileNames.containsKey(name)) owners.put(name, claimants.iterator().next());
        });
    }

    private static void add(Map<String, Set<String>> claims, String name, String module) {
        claims.computeIfAbsent(name, ignored -> new TreeSet<>()).add(module);
    }

    /**
     * The owner of the longest package in an imported name, which can end in a type, {@code *}, or members of a type.
     * With members, the package must have a source with the name of the type: the name can also be that of a missing
     * package, which belongs to no module. The name of a package itself has no owner, because it names no type.
     */
    Optional<String> ownerOfImport(String name) {
        if (owners.containsKey(name)) return Optional.empty();
        return packageIn(name).filter(found -> {
            String rest = name.substring(found.length() + 1);
            return rest.indexOf('.') < 0 || hasTypeAtTheStartOf(rest, found);
        }).map(owners::get);
    }

    /**
     * The owner of the longest package in a qualified name outside of an import, if the package has a source with the name
     * of the part that follows. Otherwise the name can also start with a variable that is named like a package.
     */
    Optional<String> ownerOfType(String name) {
        return packageIn(name).filter(found -> hasTypeAtTheStartOf(name.substring(found.length() + 1), found))
                .map(owners::get);
    }

    /** The longest package that is followed by another part. */
    private Optional<String> packageIn(String name) {
        for (int end = name.lastIndexOf('.'); end > 0; end = name.lastIndexOf('.', end - 1)) {
            String start = name.substring(0, end);
            if (owners.containsKey(start)) return Optional.of(start);
        }
        return Optional.empty();
    }

    private boolean hasTypeAtTheStartOf(String rest, String packageName) {
        int members = rest.indexOf('.');
        return fileNames.getOrDefault(packageName, Set.of()).contains(members < 0 ? rest : rest.substring(0, members));
    }
}
