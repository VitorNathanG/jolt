package jolt.source;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.lang.model.SourceVersion;

/** Reads package declarations from source text, and knows the packages that no module can own. */
final class PackageDeclaration {
    /** Whitespace or a comment, which can separate the parts of a declaration. */
    private static final String GAP = "(?:\\s++|" + SourceGraph.COMMENT + ")";
    private static final Pattern GAPS = Pattern.compile(GAP + "++");

    /** The possessive quantifiers keep a name that ends in a dot from matching without its last part. */
    private static final Pattern PACKAGE = Pattern.compile(SourceGraph.NOT_CODE
            + "|(?<!\\p{javaJavaIdentifierPart})package" + GAP + "++"
            + "(?<name>" + SourceGraph.NAME + "+(?:" + GAP + "*+\\." + GAP + "*+" + SourceGraph.NAME + "+)*+)"
            + "(?!" + GAP + "*+\\.)");

    private static final Set<String> JDK_PACKAGES = ModuleLayer.boot().modules().stream()
            .flatMap(module -> module.getPackages().stream())
            .collect(Collectors.toUnmodifiableSet());

    private PackageDeclaration() {}

    /** The package that a source declares, also if the semicolon is missing. */
    static Optional<String> in(String source) {
        Matcher matcher = PACKAGE.matcher(source);
        while (matcher.find())
            if (matcher.group("name") != null)
                return Optional.of(GAPS.matcher(matcher.group("name")).replaceAll("")).filter(SourceVersion::isName);
        return Optional.empty();
    }

    static boolean isBlank(String source) { return source.isEmpty() || GAPS.matcher(source).matches(); }

    /** For whom a package is reserved, or nothing if a module can own it. */
    static Optional<String> reservationOf(String name) {
        if (isIn("jolt", name)) return Optional.of("Jolt");
        return isIn("java", name) || JDK_PACKAGES.contains(name) ? Optional.of("the JDK") : Optional.empty();
    }

    private static boolean isIn(String root, String name) { return name.equals(root) || name.startsWith(root + "."); }
}
