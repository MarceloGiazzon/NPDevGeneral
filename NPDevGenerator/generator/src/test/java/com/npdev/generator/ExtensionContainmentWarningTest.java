package com.npdev.generator;

import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.generator.api.GeneratorFacade;
import com.npdev.generator.emitters.ExtensionContainmentWarning;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** B30: the generator says, once and only for an app with extension Java, that off Linux the system does not block it. */
class ExtensionContainmentWarningTest {

    private static final String MARKER = ExtensionContainmentWarning.MARKER;

    @TempDir
    Path tempDir;

    @Test
    void warnsOnWindowsAndMacForEitherClassList() throws IOException {
        for (String list : new String[] {"plugin-owned-classes.txt", "trusted-owned-classes.txt"}) {
            Path app = appWith(list);
            for (String os : new String[] {"Windows 11", "Mac OS X"}) {
                String warning = ExtensionContainmentWarning.forGeneratedApp(app, os).orElseThrow();
                assertTrue(warning.contains(MARKER), warning);
                assertTrue(warning.contains(os.startsWith("Windows") ? "on Windows" : "on macOS"), warning);
                assertTrue(warning.contains("network") && warning.contains("files"), warning);
                assertTrue(warning.contains("In production it needs Linux"), warning);
                assertFalse(warning.contains("\n"), "one line, so that a caller can pass it on whole");
            }
        }
    }

    @Test
    void saysNothingOnLinuxOrForAnAppWithoutExtensionJava() throws IOException {
        assertTrue(ExtensionContainmentWarning.forGeneratedApp(appWith("plugin-owned-classes.txt"), "Linux").isEmpty());
        Path plain = Files.createDirectories(tempDir.resolve("plain"));
        for (String os : new String[] {"Windows 11", "Mac OS X", "Linux"}) {
            assertTrue(ExtensionContainmentWarning.forGeneratedApp(plain, os).isEmpty(), os);
        }
    }

    @Test
    void theGenerationOfAnAppWithAMountedControllerPrintsItOnce() throws Exception {
        boolean linux = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
        String console = generate(Path.of("..", "..", "NPDevSamples", "probes", "p7-plugin-controller", "Input", "model.json"));
        assertEquals(linux ? 0 : 1, console.split(MARKER, -1).length - 1, console);
    }

    @Test
    void theGenerationOfAnAppWithoutExtensionJavaDoesNot() throws Exception {
        Path model = tempDir.resolve("model.json");
        Files.writeString(model, """
                {"namespace":"sample.probes.plain","dslVersion":"3.0.0","version":"1.0",
                 "concepts":[{"name":"Item","fields":[{"name":"id","type":"uuid","id":true,"required":true},
                   {"name":"label","type":"string","required":true}]}]}
                """);
        String console = generate(model);
        assertFalse(console.contains(MARKER), console);
    }

    private Path appWith(String classList) throws IOException {
        Path app = Files.createTempDirectory(tempDir, "app-");
        Path file = app.resolve("src/main/resources/npdev/plugin-bytecode/" + classList);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "com/example/Extension.class\n");
        return app;
    }

    private String generate(Path model) throws Exception {
        assertTrue(Files.exists(model), "no model at " + model.toAbsolutePath());
        ModelAst ast = new JsonModelParser().parse(model.normalize());
        CompiledModel compiled = new ModelCompiler().compile(ast);
        Path out = Files.createTempDirectory(tempDir, "out-");
        Path migrations = Files.createTempDirectory(tempDir, "migrations-");

        PrintStream originalOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            new GeneratorFacade(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                    .generate(compiled, out, migrations, model.normalize());
        } finally {
            System.setOut(originalOut);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }
}
