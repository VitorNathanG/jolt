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

    /** Fails if a package has more than one owner. */
    PackageOwners(Map<String, List<SourceFile>> modules) {
        Map<String, Set<String>> claims = new TreeMap<>();
        modules.forEach((module, sources) -> {
            // The generated bootstrap is in the package with the name of the module.
            if (SourceModule.isPossibleName(module)) add(claims, module, module);
            for (SourceFile source : sources)
                source.declaredPackage().ifPresent(name -> {
                    add(claims, name, module);
                    fileNames.computeIfAbsent(name, ignored -> new HashSet<>()).add(source.typeName());
                });
        });
        claims.forEach((name, claimants) -> {
            if (claimants.size() > 1)
                throw new SourceGraph.ConflictException(
                        "package " + name + " is in more than one module: " + String.join(", ", claimants));
            owners.put(name, claimants.iterator().next());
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
    Optional<String> ownerOf(String imported) {
        if (owners.containsKey(imported)) return Optional.empty();
        for (int end = imported.lastIndexOf('.'); end > 0; end = imported.lastIndexOf('.', end - 1)) {
            String name = imported.substring(0, end);
            if (!owners.containsKey(name)) continue;
            String rest = imported.substring(end + 1);
            int members = rest.indexOf('.');
            return members < 0 || fileNames.getOrDefault(name, Set.of()).contains(rest.substring(0, members))
                    ? Optional.of(owners.get(name)) : Optional.empty();
        }
        return Optional.empty();
    }
}
