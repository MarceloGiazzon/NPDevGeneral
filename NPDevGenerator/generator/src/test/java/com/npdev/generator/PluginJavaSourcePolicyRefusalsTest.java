package com.npdev.generator;

import com.npdev.generator.emitters.PluginJavaSourcePolicy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B30 generation-side twin of the kernel's {@code UntrustedExtensionRefusalsTest}: the same refusals, said while the
 * app is being generated instead of when it boots.
 */
class PluginJavaSourcePolicyRefusalsTest {

    @Test
    void refusesTheNineFamilies() {
        refused("java.beans", "new java.beans.XMLDecoder(new java.io.ByteArrayInputStream(new byte[0])).readObject();");
        refused("java.lang.management", "java.lang.management.ManagementFactory.getRuntimeMXBean().getName();");
        refused("javax.management", "new javax.management.ObjectName(\"a:b=c\");");
        refused("java.util.logging", "java.util.logging.Logger.getLogger(\"x\").info(\"hi\");");
        refused("ProcessHandle", "ProcessHandle.current().destroy();");
        refused("Formatter", "new java.util.Formatter(\"out.txt\").close();");
        refused("java.util.zip", "new java.util.zip.ZipFile(\"a.zip\").close();");
        refused("java.util.jar", "new java.util.jar.JarFile(\"a.jar\").close();");
        refused("java.sql", "java.sql.DriverManager.getConnection(\"jdbc:h2:file:./x\").close();");
        refused("javax.sql", "javax.sql.DataSource source = null;");
        refused("javax.naming", "new javax.naming.InitialContext().lookup(\"x\");");
        refused("java.util.prefs", "java.util.prefs.Preferences.userRoot().put(\"a\", \"b\");");
    }

    @Test
    void refusesThemBehindAWildcardImport() {
        refusedSource("Formatter", """
                package com.npdev.samples.evil;

                import java.util.*;

                public final class Evil {
                    public void run() throws Exception {
                        new Formatter("out.txt").close();
                    }
                }
                """);
    }

    @Test
    void refusesCreatingAPrintStream() {
        refused("PrintStream", "new java.io.PrintStream(\"owned.txt\").println(1);");
        refusedSource("PrintStream", """
                package com.npdev.samples.evil;

                import java.io.PrintStream;

                public final class Evil extends PrintStream {
                    public Evil() throws Exception {
                        super("owned.txt");
                    }
                }
                """);
    }

    @Test
    void refusesSystemMembersOutsideTheShortList() {
        refused("System.load", "System.load(\"/tmp/x.so\");");
        refused("System.loadLibrary", "System.loadLibrary(\"x\");");
        refused("System.setOut", "System.setOut(System.err);");
        refused("System.in", "System.out.println(System.in);");
        refused("System.gc", "java.lang.System.gc();");
        refused("Integer.getInteger", "Integer.getInteger(\"user.timezone\");");
    }

    @Test
    void refusesStaticImportsThatHideTheMember() {
        refusedSource("java.lang.System.*", """
                package com.npdev.samples.evil;

                import static java.lang.System.*;

                public final class Evil {
                    public void run() {
                        load("x");
                    }
                }
                """);
        refusedSource("java.nio.file.Files", """
                package com.npdev.samples.evil;

                import static java.nio.file.Files.*;

                public final class Evil {
                    public void run() {
                    }
                }
                """);
    }

    @Test
    void acceptsTheSystemMembersOnTheShortList() {
        assertDoesNotThrow(() -> PluginJavaSourcePolicy.validatePluginJavaSource("""
                package com.npdev.samples.clean;

                import static java.lang.System.arraycopy;

                public final class Ok {
                    public long run(int[] from, int[] to) {
                        arraycopy(from, 0, to, 0, from.length);
                        System.out.println(System.identityHashCode(from) + System.lineSeparator());
                        System.err.printf("%d%n", System.nanoTime());
                        return java.lang.System.currentTimeMillis();
                    }
                }
                """, "capabilities/ok/src/main/java/Ok.java"));
    }

    private static void refused(String named, String body) {
        refusedSource(named, """
                package com.npdev.samples.evil;

                public final class Evil {
                    public void run() throws Exception {
                        %s
                    }
                }
                """.formatted(body));
    }

    private static void refusedSource(String named, String source) {
        IllegalStateException refusal = assertThrows(IllegalStateException.class,
                () -> PluginJavaSourcePolicy.validatePluginJavaSource(source, "capabilities/evil/src/main/java/Evil.java"),
                "must be refused (" + named + "): " + source);
        assertTrue(refusal.getMessage().contains("Forbidden plugin Java source use"), refusal.getMessage());
        assertTrue(refusal.getMessage().contains(named), "the message must name " + named + ": " + refusal.getMessage());
    }
}
