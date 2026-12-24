package com.npdev.generator.dbconfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The generated PowerShell launchers hand paths to {@code java} through {@code Start-Process -ArgumentList},
 * which joins its items with spaces and quotes none of them: an app kept in a folder such as
 * {@code My Apps} never started. These tests run the emitted scripts, with the real {@code java}, from such a
 * folder; the jars are stand-ins that only write down the arguments they received. Windows only: the scripts'
 * POSIX twins are what other systems run.
 */
class LauncherPathWithSpacesTest {

    private static final String FOLDER = "Zoe's apps & more";

    @Test
    void startAppPassesTheJarPathToJavaAsOneArgument(@TempDir Path tempDir) throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"), "PowerShell launchers are the Windows path");
        Path appRoot = tempDir.resolve(FOLDER).resolve("Final App");
        emit(tempDir, appRoot, "H2Local");
        Path jar = appRoot.resolve("build").resolve("libs").resolve("FinalExec-1.0.jar");
        jar(jar, "probe.Recorder", recorder(tempDir, "probe", "Recorder"));

        String said = run(tempDir, appRoot.resolve("_ops").resolve("Start-App.ps1"));

        List<String> received = waitFor(appRoot.resolve("received.txt"), said);
        awaitExit(appRoot.resolve("_ops").resolve("app.pid"));
        assertTrue(received.get(0).startsWith("--server.port="), received + "\n" + said);
        assertTrue(received.get(1).startsWith("--spring.profiles.active="), received + "\n" + said);
        assertEquals(2, received.size(), received + "\n" + said);
    }

    @Test
    void theH2ServerGetsItsJarAndItsBaseFolderAsOneArgumentEach(@TempDir Path tempDir) throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"), "PowerShell launchers are the Windows path");
        Path appRoot = tempDir.resolve(FOLDER).resolve("Final App");
        emit(tempDir, appRoot, "H2Server");
        Path h2 = tempDir.resolve("h2-stand-in.jar");
        jar(h2, null, recorder(tempDir, "org.h2.tools", "Server"));
        Path bootJar = appRoot.resolve("build").resolve("libs").resolve("FinalExec-1.0.jar");
        Files.createDirectories(bootJar.getParent());
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(bootJar))) {
            out.putNextEntry(new JarEntry("BOOT-INF/lib/h2-9.9.9.jar"));
            out.write(Files.readAllBytes(h2));
            out.closeEntry();
        }

        String said = run(tempDir, appRoot.resolve("_ops").resolve("Create-Environment.ps1"));

        List<String> received = waitFor(appRoot.resolve("received.txt"), said);
        awaitExit(appRoot.resolve("_ops").resolve("h2server.pid"));
        int baseDir = received.indexOf("-baseDir");
        assertTrue(baseDir >= 0, received + "\n" + said);
        assertEquals(appRoot.toRealPath(), Path.of(received.get(baseDir + 1)).toRealPath(), received + "\n" + said);
        assertEquals("-ifNotExists", received.get(baseDir + 2), received + "\n" + said);
    }

    private static void emit(Path tempDir, Path appRoot, String engine) throws Exception {
        Path source = Files.createDirectories(tempDir.resolve("src").resolve("quoting-app"));
        Files.writeString(source.resolve("manifest.json"), "{\"id\": \"quoting-app\", \"title\": \"quoting-app\"}\n");
        Path definition = source.resolve("db.definition.json");
        Files.writeString(definition, """
                {
                  "database": { "engine": "%s", "host": "localhost", "port": 59713, "username": "sa", "password": "",
                                 "createInternalTables": true, "createBusinessTables": true,
                                 "externallyProvisioned": false },
                  "schemaLifecycle": { "strategy": "KeepExistingIfCompatible", "scope": "NpdevOwnedTablesOnly" }
                }
                """.formatted(engine));
        GeneratedDatabasePlan plan = new UserDatabaseDefinitionLoader().load(definition, null);
        Files.createDirectories(appRoot);
        new OperationalRunbookEmitter().emit(null, null, appRoot, plan);
    }

    /** A class that writes its arguments, one per line, to {@code received.txt} in its working folder. */
    private static Path recorder(Path tempDir, String packageName, String className) throws Exception {
        Path source = Files.createDirectories(tempDir.resolve("code").resolve(className))
                .resolve(className + ".java");
        Files.writeString(source, """
                package %s;
                public class %s {
                    public static void main(String[] args) throws Exception {
                        java.nio.file.Path part = java.nio.file.Path.of("received.part");
                        java.nio.file.Files.write(part, java.util.List.of(args));
                        java.nio.file.Files.move(part, java.nio.file.Path.of("received.txt"));
                    }
                }
                """.formatted(packageName, className));
        Path classes = Files.createDirectories(source.getParent().resolve("classes"));
        int exit = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", classes.toString(), source.toString());
        assertEquals(0, exit, "could not compile the stand-in");
        return classes.resolve(packageName.replace('.', '/')).resolve(className + ".class");
    }

    private static void jar(Path jar, String mainClass, Path compiled) throws Exception {
        Files.createDirectories(jar.getParent());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (mainClass != null) {
            manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, mainClass);
        }
        String path = compiled.toString().replace('\\', '/');
        String entry = path.substring(path.indexOf("/classes/") + "/classes/".length());
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new JarEntry(entry));
            out.write(Files.readAllBytes(compiled));
            out.closeEntry();
        }
    }

    /** Runs the script with the waits and the network answers it would get from a real app stubbed out. */
    private static String run(Path tempDir, Path script) throws Exception {
        Path wrapper = tempDir.resolve("run.ps1");
        Files.writeString(wrapper, """
                param([string]$Script)
                function Start-Sleep { }
                function Get-NetTCPConnection { }
                function Invoke-RestMethod { [pscustomobject]@{ status = 'UP' } }
                & $Script
                """);
        ProcessBuilder builder = new ProcessBuilder("pwsh", "-NoProfile", "-NonInteractive", "-ExecutionPolicy",
                "Bypass", "-File", wrapper.toString(), "-Script", script.toString());
        builder.redirectErrorStream(true);
        builder.redirectOutput(tempDir.resolve("script.log").toFile());
        String key = builder.environment().keySet().stream().filter("PATH"::equalsIgnoreCase).findFirst().orElse("PATH");
        List<String> path = new ArrayList<>();
        path.add(Path.of(System.getProperty("java.home"), "bin").toString());
        // Without the Manager on the PATH the script cannot read anything from the machine's credential store.
        Arrays.stream(builder.environment().getOrDefault(key, "").split(File.pathSeparator))
                .filter(folder -> !folder.isBlank() && !new File(folder, "npdev-manager.exe").isFile())
                .forEach(path::add);
        builder.environment().put(key, String.join(File.pathSeparator, path));
        builder.environment().remove("NPDEV_MANAGER_EXE");
        Process process = builder.start();
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("the script did not finish");
        }
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        Files.copy(tempDir.resolve("script.log"), said);
        return said.toString(StandardCharsets.UTF_8);
    }

    /** The stand-in holds the test's files open until it has exited, and the temporary folder must go. */
    private static void awaitExit(Path pidFile) throws Exception {
        var process = ProcessHandle.of(Long.parseLong(Files.readString(pidFile).strip()));
        if (process.isPresent()) {
            process.get().onExit().get(30, TimeUnit.SECONDS);
        }
    }

    private static List<String> waitFor(Path file, String said) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!Files.exists(file)) {
            if (System.nanoTime() > deadline) {
                Path ops = file.resolveSibling("_ops");
                StringBuilder errors = new StringBuilder();
                for (String log : List.of("app.stderr.log", "h2server.stderr.log")) {
                    if (Files.exists(ops.resolve(log))) {
                        // The JVM writes its own errors in the machine's code page, not necessarily UTF-8.
                        errors.append(Files.readString(ops.resolve(log), StandardCharsets.ISO_8859_1));
                    }
                }
                throw new AssertionError("java never received the arguments. script said:\n" + said
                        + "\njava said:\n" + errors);
            }
            Thread.sleep(100);
        }
        return Files.readAllLines(file);
    }
}
