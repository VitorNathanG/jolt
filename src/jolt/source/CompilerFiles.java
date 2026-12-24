package jolt.source;

import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaFileManager;

/**
 * Files of the compiler. The compiler asks for a class loader only to find its extensions, such as plugins, which it starts
 * without being asked. That of the standard file manager also finds those in the class path of this process, which contains
 * the libraries of the application.
 */
public class CompilerFiles extends ForwardingJavaFileManager<JavaFileManager> {
    public CompilerFiles(JavaFileManager files) { super(files); }

    /** Finds only classes of the JDK. */
    @Override
    public final ClassLoader getClassLoader(Location location) { return ClassLoader.getPlatformClassLoader(); }
}
