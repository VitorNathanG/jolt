package jolt.source;

import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** The packages that no module can own. */
public final class ReservedPackages {
    private static final Set<String> JDK_PACKAGES = ModuleLayer.boot().modules().stream()
            .flatMap(module -> module.getPackages().stream())
            .collect(Collectors.toUnmodifiableSet());

    private ReservedPackages() {}

    /** For whom a package is reserved, or nothing if a module can own it. */
    public static Optional<String> reservationOf(String name) {
        if (isIn("jolt", name)) return Optional.of("Jolt");
        return isIn("java", name) || JDK_PACKAGES.contains(name) ? Optional.of("the JDK") : Optional.empty();
    }

    private static boolean isIn(String root, String name) { return name.equals(root) || name.startsWith(root + "."); }
}
