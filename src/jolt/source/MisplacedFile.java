package jolt.source;

/** A file that no module can have. The path is that from the source root. */
public record MisplacedFile(String path, Reason reason) {
    public enum Reason {
        JAVA("Java files outside of a module", "the sources of a module are in <module>/" + SourceTree.MAIN),
        NO_MODULE("resource files without a module", "a module needs Java files in <module>/" + SourceTree.MAIN),
        RESERVED("resource files with a reserved name", "in a release, the JVM reads files with such names itself"),
        UNREADABLE_NAME("resource files whose name is not valid UTF-8", "no lookup can find them");

        private final String description;
        private final String explanation;

        Reason(String description, String explanation) {
            this.description = description;
            this.explanation = explanation;
        }

        String description() { return description; }
        String explanation() { return explanation; }
    }
}
