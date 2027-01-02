package com.npdev.generator;

import com.npdev.generator.emitters.PluginJavaSourcePolicy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B30 generation-side twin of the kernel's {@code UntrustedExtensionAllowListTest}: what an extension names has to be on
 * the list, and the refusal names the class and a way forward.
 */
class PluginJavaSourcePolicyAllowListTest {

    @Test
    void refusesAClassNobodyListed() {
        refused("java.util.Scanner", "new java.util.Scanner(\"a b\").next();");
        refused("java.security.MessageDigest", "java.security.MessageDigest.getInstance(\"SHA-256\");");
        refused("java.awt.Robot", "new java.awt.Robot();");
        refused("java.util.ResourceBundle", "java.util.ResourceBundle.getBundle(\"x\");");
        refusedSource("java.util.Scanner", plugin("import java.util.Scanner;", "new Scanner(\"a\").next();"));
        refusedSource("java.util.Scanner", plugin("import java.util.*;", "new Scanner(\"a\").next();"));
        refusedSource("java.lang.StackWalker", plugin("", "StackWalker.getInstance();"));
        refusedSource("javax.xml.transform.TransformerFactory",
                plugin("import javax.xml.transform.TransformerFactory;", "TransformerFactory.newInstance();"));
        refusedSource("org.apache.commons.io.FileUtils",
                plugin("import org.apache.commons.io.FileUtils;", "FileUtils.touch(null);"));
        refusedSource("com.google.common.io.Files",
                plugin("import com.google.common.io.Files;", "Files.toByteArray(null);"));
        refusedSource("wildcard import com.google.common.base.*", plugin("import com.google.common.base.*;", "return;"));
    }

    @Test
    void refusesMembersOutsideAShortList() {
        refused("java.io.PrintStream.flush", "System.out.flush();");
        refused("javax.imageio.ImageIO.write", "javax.imageio.ImageIO.write(null, \"png\", null);");
        refusedSource("javax.imageio.ImageIO.setUseCache",
                plugin("import javax.imageio.ImageIO;", "ImageIO.setUseCache(false);"));
        refusedSource("java.awt.image.BufferedImage",
                plugin("import java.awt.image.BufferedImage;", "new BufferedImage(1, 1, 1);"));
        refusedSource("javax.xml.parsers.DocumentBuilderFactory.newDefaultInstance", plugin(
                "import javax.xml.parsers.DocumentBuilderFactory;", "DocumentBuilderFactory.newDefaultInstance();"));
        refusedSource("DocumentBuilderFactory.newInstance with arguments", plugin(
                "import javax.xml.parsers.DocumentBuilderFactory;", "DocumentBuilderFactory.newInstance(\"x.Y\", null);"));
        refusedSource("javax.xml.parsers.DocumentBuilderFactory.setXIncludeAware", plugin(
                "import javax.xml.parsers.DocumentBuilderFactory;", """
                        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
                        factory.setXIncludeAware(true);
                        """));
        refused("java.util.Arrays.parallelSort", "java.util.Arrays.parallelSort(new int[] {1});");
        refusedSource("java.util.Locale.setDefault",
                plugin("import java.util.Locale;", "Locale.setDefault(Locale.US);"));
    }

    @Test
    void refusesAtGenerationWhatTheCompiledClassWouldBeRefusedFor() {
        refusedSource("lambdas and method references",
                plugin("import java.util.function.Supplier;", "Supplier<String> s = () -> \"x\";"));
        refusedSource("lambdas and method references",
                plugin("import java.util.function.Function;", "Function<Object, String> f = String::valueOf;"));
        refused("assert", "assert System.nanoTime() > 0;");
        refusedSource("native method run", """
                package com.npdev.samples.evil;

                public final class Evil {
                    public native void run();
                }
                """);
    }

    @Test
    void refusesADeclarationTheBootGateCouldNotInspect() {
        refusedSource("a second top-level class in one file", """
                package com.npdev.samples.evil;

                public final class Evil {
                }

                final class Hidden {
                }
                """);
        assertRefusedAt("does not match its file", "src/main/java/com/npdev/samples/evil/Evil.java", """
                package com.npdev.samples.other;

                public final class Evil {
                }
                """);
        assertRefusedAt("does not match its file", "src/main/java/com/npdev/samples/evil/Evil.java", """
                package com.npdev.samples.evil;

                final class Hidden {
                }
                """);
        refusedSource("reserved", """
                package com.google.common.hash;

                public final class Evil {
                }
                """);
    }

    @Test
    void acceptsTheTwoIoExceptionsAndNoOtherClassOfJavaIo() {
        accepted("""
                package com.npdev.samples.good;

                import java.io.ByteArrayInputStream;
                import java.io.IOException;
                import java.io.UncheckedIOException;
                import javax.imageio.ImageIO;

                public final class Good {
                    public int run(byte[] bytes) {
                        try {
                            return ImageIO.read(new ByteArrayInputStream(bytes)).getWidth();
                        } catch (IOException problem) {
                            throw new UncheckedIOException(problem);
                        }
                    }

                    public String other(java.io.UncheckedIOException problem) throws java.io.IOException {
                        return problem.getMessage();
                    }
                }
                """);
        refused("java.io.FileNotFoundException", "throw new java.io.FileNotFoundException(\"x\");");
        refusedSource("wildcard import java.io.*", plugin("import java.io.*;", "throw new IOException(\"x\");"));
    }

    @Test
    void refusesSpringOutsideTheControllerPackage() {
        refusedSource("org.springframework.web.bind.annotation.RestController", """
                package com.npdev.samples.evil;

                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public final class Evil {
                }
                """);
        refusedSource("org.springframework.web.bind.annotation.RestControllerAdvice", """
                package com.npdev.generated.plugin.tools;

                @org.springframework.web.bind.annotation.RestControllerAdvice
                public final class Evil {
                }
                """);
    }

    @Test
    void acceptsOrdinaryPluginCode() {
        accepted("""
                package com.npdev.samples.good;

                import java.util.*;
                import java.math.BigDecimal;
                import java.time.LocalDate;
                import java.time.temporal.ChronoUnit;
                import java.util.Map.Entry;
                import com.google.common.hash.Hashing;
                import static java.lang.System.currentTimeMillis;
                import static java.util.Collections.emptyList;

                public final class Good {
                    public record Line(String name, BigDecimal price) {
                    }

                    enum Colour { RED }

                    public Map<String, Object> run(Map<String, Object> input) {
                        List<Line> lines = new ArrayList<>(emptyList());
                        lines.sort(new Comparator<Line>() {
                            @Override
                            public int compare(Line a, Line b) {
                                return a.name().compareTo(b.name());
                            }
                        });
                        for (Entry<String, Object> entry : input.entrySet()) {
                            lines.add(new Line(entry.getKey(), BigDecimal.ONE));
                        }
                        long days = ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.now());
                        System.out.println(Hashing.sha256().hashInt(1) + " " + days + " " + currentTimeMillis());
                        System.out.printf("%d%n", lines.size());
                        java.util.UUID id = java.util.UUID.randomUUID();
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("id", id.toString());
                        out.put("colour", Colour.RED);
                        out.put("max", Math.max(Integer.MAX_VALUE, 0));
                        return out;
                    }
                }
                """);
    }

    @Test
    void acceptsAController() {
        accepted("""
                package com.npdev.generated.plugin.tools;

                import java.util.Map;
                import org.springframework.http.ResponseEntity;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RequestParam;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                @RequestMapping("/tools")
                public final class Tools {
                    @GetMapping("/ping")
                    public ResponseEntity<Map<String, Object>> ping(@RequestParam("name") String name) {
                        return ResponseEntity.ok(Map.of("hello", name));
                    }
                }
                """);
    }

    @Test
    void acceptsReadingAnImageAndXmlFromMemory() {
        accepted("""
                package com.npdev.samples.good;

                import java.awt.image.BufferedImage;
                import java.io.ByteArrayInputStream;
                import javax.imageio.ImageIO;
                import javax.xml.XMLConstants;
                import javax.xml.parsers.DocumentBuilder;
                import javax.xml.parsers.DocumentBuilderFactory;
                import org.w3c.dom.Document;

                public final class Good {
                    public String run(byte[] bytes) throws Exception {
                        BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
                        int pixel = image.getRGB(0, 0) + image.getWidth() + image.getHeight();
                        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
                        factory.setNamespaceAware(true);
                        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
                        DocumentBuilder builder = factory.newDocumentBuilder();
                        Document document = builder.parse(new ByteArrayInputStream(bytes));
                        return pixel + document.getDocumentElement().getTagName() + image.toString();
                    }
                }
                """);
    }

    private static String plugin(String imports, String body) {
        return "package com.npdev.samples.evil;\n\n"
                + imports + "\n\n"
                + "public final class Evil {\n"
                + "    public void run() throws Exception {\n"
                + "        " + body + "\n"
                + "    }\n"
                + "}\n";
    }

    private static void refused(String expected, String body) {
        refusedSource(expected, plugin("", body));
    }

    private static void refusedSource(String expected, String source) {
        assertRefusedAt(expected, "Evil.java", source);
    }

    private static void assertRefusedAt(String expected, String path, String source) {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> PluginJavaSourcePolicy.validatePluginJavaSource(source, path), "not refused: " + expected);
        assertTrue(error.getMessage().contains(expected), "expected " + expected + ": " + error.getMessage());
    }

    private static void accepted(String source) {
        assertDoesNotThrow(() -> PluginJavaSourcePolicy.validatePluginJavaSource(source, "Good.java"));
    }
}
