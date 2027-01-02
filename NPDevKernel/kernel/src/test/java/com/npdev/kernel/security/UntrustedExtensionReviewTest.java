package com.npdev.kernel.security;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B30, what the review of the allowlist found: ways out that name only listed classes. Each is a class the compiled
 * half of the gate has to refuse.
 */
class UntrustedExtensionReviewTest {

    @TempDir
    Path tempRoot;

    private final UntrustedExtensionBytecodeInspector inspector = new UntrustedExtensionBytecodeInspector();

    @Test
    void anAnnotationTypeOfItsOwnIsRefused() throws Exception {
        // Spring reads annotations on annotations: a class wearing this one would be a controller of the app's process.
        String restController = """
                package org.springframework.web.bind.annotation;

                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface RestController {
                }
                """;
        refused("com/npdev/generated/plugin/p", "annotation type", """
                package com.npdev.generated.plugin.p;

                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                @org.springframework.web.bind.annotation.RestController
                public @interface Live {
                }
                """, restController);
    }

    @Test
    void wearingAnAnnotationOfItsOwnIsRefused() throws Exception {
        // a hand-made annotation class can drop its annotation flag, and the component scan still reads through it
        Path classes = ExtensionCompiler.compile(tempRoot, """
                package com.acme.ext;

                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface Mark {
                }
                """, """
                package com.acme.ext;

                @Mark
                public class Worn {
                }
                """);
        List<String> violations = inspector.inspect(classes.resolve("com/acme/ext/Worn.class"),
                Set.of("com/acme/ext/Worn", "com/acme/ext/Mark")).violations();
        assertTrue(violations.stream().anyMatch(v -> v.contains("annotation com/acme/ext/Mark is one of")),
                "the wearer must be refused: " + violations);
    }

    @Test
    void aFinalizerIsRefused() throws Exception {
        refused("com/acme/ext", "finalize()", """
                package com.acme.ext;

                public class Late {
                    protected void finalize() {
                    }
                }
                """);
    }

    @Test
    void theProcessDefaultTimeZoneCannotBeSetThroughASubclass() throws Exception {
        refused("com/acme/ext", "SimpleTimeZone.setDefault", """
                package com.acme.ext;

                public class Zone {
                    public void run() {
                        java.util.SimpleTimeZone.setDefault(new java.util.SimpleTimeZone(0, "x"));
                    }
                }
                """);
        refused("com/acme/ext", "Zone$Mine.setDefault", """
                package com.acme.ext;

                public class Zone {
                    static abstract class Mine extends java.util.TimeZone {
                    }

                    public void run() {
                        Mine.setDefault(new java.util.SimpleTimeZone(0, "x"));
                    }
                }
                """);
    }

    @Test
    void aClassThatWouldReplaceALibraryClassIsRefused() throws Exception {
        for (String name : List.of("org.slf4j", "org.h2.tools", "org.apache.catalina", "ch.qos.logback",
                "com.zaxxer.hikari", "com.npdev.cli", "com.npdev.Generated.runtime.config", "Org.Slf4J")) {
            refused(name.replace('.', '/'), "reserved for the platform or a library",
                    "package " + name + ";\n\npublic class Taken {\n}\n");
        }
    }

    @Test
    void aPackageOfOnesOwnIsStillAccepted() throws Exception {
        for (String name : List.of("org.acme.billing", "com.acme.ext", "sample.ridehailing", "com.npdev.samples.ext")) {
            List<String> violations = violations(name.replace('.', '/'), "package " + name + ";\n\npublic class Mine {\n}\n");
            assertTrue(violations.isEmpty(), name + " must pass: " + violations);
        }
    }

    private void refused(String packagePath, String expected, String source, String... stubs) throws IOException {
        List<String> violations = violations(packagePath, source, stubs);
        assertTrue(violations.stream().anyMatch(v -> v.contains(expected)), "expected " + expected + ", got " + violations);
    }

    private List<String> violations(String packagePath, String source, String... stubs) throws IOException {
        List<String> sources = new ArrayList<>(List.of(stubs));
        sources.add(source);
        Path classes = ExtensionCompiler.compile(tempRoot, sources.toArray(String[]::new));
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.list(classes.resolve(packagePath))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
                violations.addAll(inspector.inspect(file).violations());
            }
        }
        return violations;
    }
}
