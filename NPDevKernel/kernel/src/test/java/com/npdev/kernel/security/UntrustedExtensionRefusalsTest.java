package com.npdev.kernel.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B30: one small extension class per thing the boot-time bytecode gate refuses on top of the original escape list --
 * the nine families, creating a PrintStream, the System members outside the platform's short list, and the
 * system-property readers hidden in Integer/Long/Boolean.
 */
class UntrustedExtensionRefusalsTest {

    @TempDir
    Path tempRoot;

    private final UntrustedExtensionBytecodeInspector inspector = new UntrustedExtensionBytecodeInspector();

    @Test
    void refusesBeans() throws Exception {
        refused("java.beans.XMLDecoder", "new java.beans.XMLDecoder(new java.io.ByteArrayInputStream(new byte[0])).readObject();");
        refused("java.beans.Introspector", "java.beans.Introspector.flushCaches();");
    }

    @Test
    void refusesMachineManagement() throws Exception {
        refused("java.lang.management.ManagementFactory", "java.lang.management.ManagementFactory.getRuntimeMXBean().getName();");
        refused("javax.management.ObjectName", "new javax.management.ObjectName(\"a:b=c\");");
    }

    @Test
    void refusesLogRecords() throws Exception {
        refused("java.util.logging.FileHandler", "new java.util.logging.FileHandler(\"out.log\");");
        refused("java.util.logging.Logger", "java.util.logging.Logger.getLogger(\"x\").info(\"hi\");");
        refused("java.lang.System.getLogger", "System.getLogger(\"x\").log(System.Logger.Level.INFO, \"hi\");");
        refused("java.lang.System.LoggerFinder", "System.LoggerFinder.getLoggerFinder();");
    }

    @Test
    void refusesProcesses() throws Exception {
        refused("java.lang.ProcessHandle", "ProcessHandle.current().destroy();");
        refused("java.lang.ProcessHandle", "System.out.println(ProcessHandle.current().info().command());");
    }

    @Test
    void refusesFormattingToAFile() throws Exception {
        refused("java.util.Formatter", "new java.util.Formatter(\"out.txt\").format(\"x\").close();");
    }

    @Test
    void refusesCompression() throws Exception {
        refused("java.util.zip.ZipFile", "new java.util.zip.ZipFile(\"a.zip\").close();");
        refused("java.util.jar.JarFile", "new java.util.jar.JarFile(\"a.jar\").close();");
    }

    @Test
    void refusesDatabases() throws Exception {
        refused("java.sql.DriverManager", "java.sql.DriverManager.getConnection(\"jdbc:h2:file:./x\").close();");
        refused("javax.sql.DataSource", "javax.sql.DataSource source = null; source.getConnection();");
    }

    @Test
    void refusesTheNamingService() throws Exception {
        refused("javax.naming.InitialContext", "new javax.naming.InitialContext().lookup(\"ldap://example/x\");");
    }

    @Test
    void refusesPreferences() throws Exception {
        refused("java.util.prefs.Preferences", "java.util.prefs.Preferences.userRoot().put(\"a\", \"b\");");
    }

    @Test
    void refusesCreatingAPrintStream() throws Exception {
        refused("java.io.PrintStream", "new java.io.PrintStream(\"owned.txt\").println(1);");
        refusedClass("java.io.PrintStream", """
                package com.npdev.samples.evil;

                public final class Evil extends java.io.PrintStream {
                    public Evil() throws Exception {
                        super("owned.txt");
                    }
                }
                """);
    }

    @Test
    void refusesNativeLoading() throws Exception {
        refused("java.lang.System.load", "System.load(\"/tmp/x.so\");");
        refused("java.lang.System.loadLibrary", "System.loadLibrary(\"x\");");
    }

    @Test
    void refusesEverySystemMemberOutsideTheShortList() throws Exception {
        refused("java.lang.System.setOut", "System.setOut(System.err);");
        refused("java.lang.System.in", "System.out.println(System.in);");
        refused("java.lang.System.gc", "System.gc();");
        refused("java.lang.System.clearProperty", "System.clearProperty(\"java.home\");");
        refused("java.lang.System.console", "System.console();");
        refused("java.lang.System.getSecurityManager", "System.getSecurityManager();");
        refused("java.lang.System.inheritedChannel", "System.inheritedChannel();");
        refused("java.lang.System.mapLibraryName", "System.mapLibraryName(\"x\");");
    }

    @Test
    void refusesReadingSystemPropertiesThroughTheBoxedTypes() throws Exception {
        refused("java.lang.Integer.getInteger", "Integer.getInteger(\"user.timezone\");");
        refused("java.lang.Long.getLong", "Long.getLong(\"user.timezone\");");
        refused("java.lang.Boolean.getBoolean", "Boolean.getBoolean(\"user.timezone\");");
    }

    @Test
    void acceptsTheSystemMembersOnTheShortList() throws Exception {
        accepted("""
                package com.npdev.samples.clean;

                public final class Ok {
                    public long run(int[] from, int[] to) {
                        System.arraycopy(from, 0, to, 0, from.length);
                        System.out.println(System.identityHashCode(from) + System.lineSeparator());
                        System.out.printf("%d%n", to.length);
                        System.err.print(System.nanoTime());
                        return System.currentTimeMillis();
                    }
                }
                """);
    }

    @Test
    void acceptsTheNeighboursOfTheNewRefusals() throws Exception {
        accepted("""
                package com.npdev.samples.clean;

                import java.time.format.DateTimeFormatter;
                import java.time.LocalDate;

                public final class Ok {
                    public String run(String text) {
                        int number = Integer.parseInt(text);
                        boolean flag = Boolean.parseBoolean(text);
                        try {
                            return String.format("%d %b %s", number, flag, DateTimeFormatter.ISO_DATE.format(LocalDate.of(2027, 1, 2)));
                        } catch (IllegalArgumentException problem) {
                            problem.printStackTrace();
                            problem.printStackTrace(System.out);
                            return problem.getMessage();
                        }
                    }
                }
                """);
    }

    private void refused(String named, String body) throws Exception {
        refusedClass(named, """
                package com.npdev.samples.evil;

                public final class Evil {
                    public void run() throws Exception {
                        %s
                    }
                }
                """.formatted(body));
    }

    private void refusedClass(String named, String source) throws Exception {
        Path classes = ExtensionCompiler.compile(tempRoot, source);
        UntrustedExtensionBytecodeInspector.BytecodeInspectionResult result =
                inspector.inspect(classes.resolve("com/npdev/samples/evil/Evil.class"));
        assertFalse(result.passed(), named + " must be refused, source was: " + source);
        assertTrue(mentions(result.violations(), named), "a violation must name " + named + ": " + result.violations());
    }

    private void accepted(String source) throws Exception {
        Path classes = ExtensionCompiler.compile(tempRoot, source);
        UntrustedExtensionBytecodeInspector.BytecodeInspectionResult result =
                inspector.inspect(classes.resolve("com/npdev/samples/clean/Ok.class"));
        assertTrue(result.passed(), result.violations().toString());
    }

    /** A violation names the class in internal form or dotted form, whichever the rule reports. */
    private static boolean mentions(List<String> violations, String dotted) {
        return violations.stream()
                .map(violation -> violation.replace('/', '.').replace('$', '.'))
                .anyMatch(violation -> violation.contains(dotted));
    }
}
