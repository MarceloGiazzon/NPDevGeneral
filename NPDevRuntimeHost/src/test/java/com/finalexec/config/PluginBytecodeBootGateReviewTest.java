package com.finalexec.config;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** B30, what the review of the allowlist found at boot: a class that replaces another, and the generator's package. */
class PluginBytecodeBootGateReviewTest {

    @TempDir
    Path tempRoot;

    @Test
    void anExtensionClassThatExistsTwiceIsRefused() throws Exception {
        String classFile = "com/acme/shared/Helper.class";
        Path app = compile("app", "com.acme.shared", "Helper");
        Path library = compile("library", "com.acme.shared", "Helper");
        list(app, classFile);
        try (URLClassLoader alone = loader(app)) {
            List<String> violations = new PluginBytecodeBootGate(alone).scan();
            assertTrue(violations.isEmpty(), "one copy must pass: " + violations);
        }
        try (URLClassLoader both = loader(app, library)) {
            List<String> violations = new PluginBytecodeBootGate(both).scan();
            assertTrue(violations.stream().anyMatch(v -> v.contains("on the classpath twice")), violations.toString());
        }
    }

    @Test
    void aPluginClassInTheFlowPackageIsRefused() throws Exception {
        // built from segments: this test needs no generated runtime, so it must also run in a bare template checkout,
        // where the build leaves out test sources that name one
        String generated = "com.npdev" + ".generated.trusted";
        Path app = compile("app", generated, "GeneratedActionRegistry");
        list(app, generated.replace('.', '/') + "/GeneratedActionRegistry.class");
        try (URLClassLoader loader = loader(app)) {
            List<String> violations = new PluginBytecodeBootGate(loader).scan();
            assertTrue(violations.stream().anyMatch(v -> v.contains("flow package")), violations.toString());
        }
    }

    private static URLClassLoader loader(Path... roots) throws Exception {
        URL[] urls = new URL[roots.length];
        for (int i = 0; i < roots.length; i++) {
            urls[i] = roots[i].toUri().toURL();
        }
        return new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
    }

    private static void list(Path root, String classFile) throws Exception {
        Path manifest = root.resolve("npdev/plugin-bytecode/plugin-owned-classes.txt");
        Files.createDirectories(manifest.getParent());
        Files.writeString(manifest, classFile + "\n", StandardCharsets.UTF_8);
    }

    private Path compile(String where, String packageName, String className) throws Exception {
        Path source = tempRoot.resolve(where + "-src/" + packageName.replace('.', '/') + "/" + className + ".java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package " + packageName + ";\n\npublic class " + className + " {\n}\n");
        Path out = Files.createDirectories(tempRoot.resolve(where));
        int result = ToolProvider.getSystemJavaCompiler().run(
                null, null, null, "-proc:none", "-d", out.toString(), source.toString());
        if (result != 0) {
            throw new IllegalStateException("test fixture failed to compile");
        }
        return out;
    }
}
