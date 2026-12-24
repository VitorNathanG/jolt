package jolt.reload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;

class FilesOutsideModulesTest extends EngineTest {
    private static final String WEB = """
            package web;
            import jolt.web.*;
            @Controller
            public final class Web {
                @Get("/") public HttpResponse<byte[]> get() { return HttpResponse.text(200, "first"); }
            }
            """;

    @Test
    void javaFilesOutsideOfAModuleFailTheStart() throws Exception {
        write("module-info.java", "module app {}");
        Files.write(source("Main.java"), new byte[] {(byte) 0xff});
        write("Empty.java", "");
        write("notes.txt", "");
        Files.createDirectory(source("Directory.java"));
        write("web/Page.java", "class WithoutAPackage {}");

        Exception failure = assertThrows(Exception.class, engine::initialize);

        assertEquals("Java files outside of a module: [Empty.java, Main.java, module-info.java]"
                + " — each module is a directory in the source root", failure.getMessage());
        assertEquals(List.of(), log);
    }

    @Test
    void javaFileOutsideOfAModuleRejectsTheReloadUntilItIsMoved() throws Throwable {
        write("web/Web.java", WEB);
        engine.initialize();

        write("web/Web.java", WEB.replace("first", "second"));
        write("Main.java", "package web; class Main {}");
        engine.reload();

        assertTrue(log.contains("ERROR Java files outside of a module: [Main.java] — each module is a directory in the "
                + "source root — reload rejected, previous code keeps running"), log::toString);
        assertTrue(log.getLast().startsWith("profile: root-rejected "), log::toString);
        assertEquals("first", get("/"));

        delete("Main.java");
        engine.reload();

        assertEquals("second", get("/"), log::toString);
    }
}
