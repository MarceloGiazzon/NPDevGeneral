package com.npdev.kernel.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B30: the gate admits a list, not everything that is not forbidden. One small extension class per thing that is refused
 * because nobody listed it, beside the ordinary Java that has to keep passing. The libraries and Spring are stubbed in
 * the fixtures: the gate reads names, and the kernel has no such dependency.
 */
class UntrustedExtensionAllowListTest {

    private static final String PACKAGE = "com/npdev/samples/ext";

    @TempDir
    Path tempRoot;

    private final UntrustedExtensionBytecodeInspector inspector = new UntrustedExtensionBytecodeInspector();

    // ---- classes nobody listed

    @Test
    void refusesAClassNobodyListedWithoutHavingForbiddenIt() throws Exception {
        refused("java/util/Scanner", "new java.util.Scanner(\"a b\").next();");
        refused("java/security/MessageDigest", "java.security.MessageDigest.getInstance(\"SHA-256\");");
        refused("java/util/ResourceBundle", "java.util.ResourceBundle.getBundle(\"x\");");
        refused("java/util/concurrent/ConcurrentHashMap", "new java.util.concurrent.ConcurrentHashMap<String, String>();");
        refused("java/nio/ByteBuffer", "java.nio.ByteBuffer.allocateDirect(10);");
        refused("java/util/stream/", "java.util.List.of(1, 2).stream().count();");
        refused("java/lang/StackWalker", "StackWalker.getInstance();");
        refused("java/lang/Module", "Object module = (Module) null;");
    }

    @Test
    void refusesTheScreenAndTheClipboard() throws Exception {
        refused("java/awt/Robot", "new java.awt.Robot().createScreenCapture(new java.awt.Rectangle(0, 0, 1, 1));");
        refused("java/awt/Toolkit", "java.awt.Toolkit.getDefaultToolkit().getSystemClipboard();");
    }

    @Test
    void refusesWritingXmlToAnAddress() throws Exception {
        refused("org/w3c/dom/ls/", "org.w3c.dom.ls.DOMImplementationLS ls = null; ls.createLSSerializer().writeToURI(null, \"file:/x\");");
        refused("javax/xml/transform/", "javax.xml.transform.TransformerFactory.newInstance();");
        refused("org/w3c/dom/DOMConfiguration", """
                org.w3c.dom.Document d = null;
                d.getDomConfig().setParameter("schema-location", "http://example/x");
                """);
        refused("javax/xml/parsers/SAXParserFactory", "javax.xml.parsers.SAXParserFactory.newInstance();");
    }

    @Test
    void refusesAProviderThatWouldRunInsideThePlatform() throws Exception {
        refusedClass("java/nio/charset/spi/CharsetProvider", """
                package com.npdev.samples.ext;

                public final class Evil extends java.nio.charset.spi.CharsetProvider {
                    public java.util.Iterator<java.nio.charset.Charset> charsets() {
                        return null;
                    }

                    public java.nio.charset.Charset charsetForName(String name) {
                        return null;
                    }
                }
                """);
        refusedClass("java/util/spi/CurrencyNameProvider", """
                package com.npdev.samples.ext;

                public final class Evil extends java.util.spi.CurrencyNameProvider {
                    public String getSymbol(String code, java.util.Locale locale) {
                        return code;
                    }

                    public java.util.Locale[] getAvailableLocales() {
                        return new java.util.Locale[0];
                    }
                }
                """);
    }

    @Test
    void refusesAnythingInheritedThroughAParentThatIsNotListed() throws Exception {
        refusedClass("java/util/TimerTask", """
                package com.npdev.samples.ext;

                public final class Evil extends java.util.TimerTask {
                    public void run() {
                        cancel();
                    }
                }
                """);
        refusedClass("java/util/ListResourceBundle", """
                package com.npdev.samples.ext;

                public final class Evil extends java.util.ListResourceBundle {
                    protected Object[][] getContents() {
                        return new Object[0][0];
                    }

                    public Object read() {
                        return getObject("x");
                    }
                }
                """);
    }

    // ---- members of the classes that are usable only in part

    @Test
    void refusesDoingMoreThanPrintingWithSystemOut() throws Exception {
        refused("java/io/PrintStream.flush", "System.out.flush();");
        refused("java/io/PrintStream.write", "System.out.write(1);");
        refused("java/io/PrintStream.close", "System.err.close();");
    }

    @Test
    void refusesEverythingOfImageIoButTheReadOfAStream() throws Exception {
        refused("javax/imageio/ImageIO.read", "javax.imageio.ImageIO.read((java.io.File) null);");
        refused("javax/imageio/ImageIO.write", "javax.imageio.ImageIO.write(null, \"png\", (java.io.OutputStream) null);");
        refused("javax/imageio/ImageIO.setUseCache", "javax.imageio.ImageIO.setUseCache(false);");
        refused("javax/imageio/ImageIO.scanForPlugins", "javax.imageio.ImageIO.scanForPlugins();");
        refused("javax/imageio/ImageIO.getImageReaders", "javax.imageio.ImageIO.getImageReaders(null);");
        refused("java/awt/image/BufferedImage.<init>", "new java.awt.image.BufferedImage(1, 1, 1);");
        refused("java/awt/Graphics2D", "java.awt.image.BufferedImage i = null; i.createGraphics();");
    }

    @Test
    void refusesAParserThatReadsByNameOrByClassName() throws Exception {
        refused("javax/xml/parsers/DocumentBuilder.parse",
                "javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(\"http://example/x\");");
        refused("javax/xml/parsers/DocumentBuilderFactory.newDefaultInstance",
                "javax.xml.parsers.DocumentBuilderFactory.newDefaultInstance();");
        refused("javax/xml/parsers/DocumentBuilderFactory.newInstance",
                "javax.xml.parsers.DocumentBuilderFactory.newInstance(\"x.Y\", null);");
        refused("javax/xml/parsers/DocumentBuilderFactory.setXIncludeAware",
                "javax.xml.parsers.DocumentBuilderFactory.newInstance().setXIncludeAware(true);");
    }

    @Test
    void refusesWhatChangesTheWorkerForEveryOtherExtension() throws Exception {
        refused("java/util/Locale.setDefault", "java.util.Locale.setDefault(java.util.Locale.US);");
        refused("java/util/TimeZone.setDefault", "java.util.TimeZone.setDefault(null);");
        refused("java/util/Arrays.parallelSort", "java.util.Arrays.parallelSort(new int[] {2, 1});");
    }

    // ---- declarations

    @Test
    void refusesAClassNamedAsThePlatformOrALibrary() throws Exception {
        for (String name : List.of("com/google/common/hash", "com/finalexec/config", "com/npdev/kernel/security",
                "com/npdev/generated/runtime", "org/springframework/web")) {
            String source = "package " + name.replace('/', '.') + ";\n\npublic final class Evil {\n}\n";
            List<String> violations = violationsOf(name, source);
            assertTrue(violations.stream().anyMatch(v -> v.contains("reserved")), name + ": " + violations);
        }
    }

    @Test
    void refusesANativeMethod() throws Exception {
        refusedClass("native method", """
                package com.npdev.samples.ext;

                public final class Evil {
                    public native void run();
                }
                """);
    }

    @Test
    void refusesSpringOutsideTheControllerPackage() throws Exception {
        // a controller advice in a scanned package would be a live bean of the app's own process
        List<String> violations = violationsOf("com/npdev/generated/trusted", """
                package com.npdev.generated.trusted;

                @org.springframework.web.bind.annotation.RestController
                public final class Evil {
                }
                """, annotationStub("RestController"));
        assertTrue(violations.stream().anyMatch(v -> v.contains("org/springframework/web/bind/annotation/RestController")),
                "" + violations);
    }

    @Test
    void refusesTheSpringAnnotationsThatWrapEveryRequestEvenForAController() throws Exception {
        List<String> violations = violationsOf("com/npdev/generated/plugin/x", """
                package com.npdev.generated.plugin.x;

                @org.springframework.web.bind.annotation.RestControllerAdvice
                public final class Evil {
                }
                """, annotationStub("RestControllerAdvice"));
        assertTrue(violations.stream().anyMatch(v -> v.contains("RestControllerAdvice")), "" + violations);
    }

    // ---- the two exceptions of java.io

    @Test
    void acceptsCatchingAndThrowingTheTwoIoExceptionsAndNothingElseOfJavaIo() throws Exception {
        // DocumentBuilder.parse and ImageIO.read declare IOException: an extension has to be able to name it
        assertAccepted(violationsOfClass("""
                package com.npdev.samples.ext;

                import java.io.ByteArrayOutputStream;
                import java.io.IOException;
                import java.io.UncheckedIOException;

                public final class Evil {
                    public String run(byte[] bytes) {
                        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                            out.write(bytes);
                            if (bytes.length == 0) {
                                throw new IOException("empty");
                            }
                            return out.toString("UTF-8");
                        } catch (IOException problem) {
                            throw new UncheckedIOException("cannot read: " + problem.getMessage(), problem);
                        }
                    }

                    public String cause(UncheckedIOException problem) {
                        return problem.getCause().getMessage();
                    }
                }
                """));
        refused("java/io/FileNotFoundException", "throw new java.io.FileNotFoundException(\"x\");");
        refused("java/io/UnsupportedEncodingException", "throw new java.io.UnsupportedEncodingException(\"x\");");
    }

    // ---- libraries

    @Test
    void refusesTheLibraryClassesThatReachOutside() throws Exception {
        String files = """
                package com.google.common.io;

                public final class Files {
                    public static byte[] toByteArray(String name) {
                        return null;
                    }
                }
                """;
        String reflection = """
                package com.google.common.reflect;

                public final class Reflection {
                    public static String getPackageName(String name) {
                        return name;
                    }
                }
                """;
        List<String> violations = violationsOf(PACKAGE, extension("com.google.common.io.Files.toByteArray(\"/etc/passwd\");"), files);
        assertTrue(violations.stream().anyMatch(v -> v.contains("com/google/common/io/Files")), "" + violations);
        violations = violationsOf(PACKAGE, extension("com.google.common.reflect.Reflection.getPackageName(\"x\");"), reflection);
        assertTrue(violations.stream().anyMatch(v -> v.contains("com/google/common/reflect/Reflection")), "" + violations);
        violations = violationsOf(PACKAGE, extension("org.apache.commons.io.FileUtils.touch(\"x\");"), """
                package org.apache.commons.io;

                public final class FileUtils {
                    public static void touch(String name) {
                    }
                }
                """);
        assertTrue(violations.stream().anyMatch(v -> v.contains("org/apache/commons/io/FileUtils")), "" + violations);
    }

    // ---- what has to keep passing

    @Test
    void acceptsAListedLibraryClass() throws Exception {
        String hashing = """
                package com.google.common.hash;

                public final class Hashing {
                    public static String sha256(String text) {
                        return text;
                    }
                }
                """;
        assertAccepted(violationsOf(PACKAGE, extension("com.google.common.hash.Hashing.sha256(\"x\");"), hashing));
    }

    @Test
    void acceptsAControllerWrittenAgainstTheWebAnnotations() throws Exception {
        assertAccepted(violationsOf("com/npdev/generated/plugin/x", """
                package com.npdev.generated.plugin.x;

                import java.util.Map;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public final class Evil {
                    public Map<String, Object> ping(String name) {
                        return Map.of("hello", "" + name);
                    }
                }
                """, annotationStub("RestController")));
    }

    @Test
    void acceptsWhatTheCompilerWritesByItself() throws Exception {
        // string concatenation, a record's methods, an enum switch from another class (a synthetic $1), a string switch,
        // nested and anonymous classes, arrays, try-with-resources
        assertAccepted(violationsOfClass("""
                package com.npdev.samples.ext;

                import java.io.ByteArrayOutputStream;
                import java.util.ArrayList;
                import java.util.Collections;
                import java.util.Comparator;
                import java.util.List;

                public final class Evil {
                    public enum Colour { RED, GREEN }

                    public record Line(String name, int quantity, double price) {
                    }

                    public static final class Box<T extends Comparable<? super T>> {
                        private final List<T> items = new ArrayList<>();

                        public <U extends T> void add(U item) {
                            items.add(item);
                        }

                        public T first() {
                            Collections.sort(items);
                            return items.get(0);
                        }
                    }

                    public String run(Colour colour, String word, int[][] grid) throws Exception {
                        String text = "colour " + colour + " n=" + grid.length + ' ' + 1.5 + 2L;
                        switch (colour) {
                            case RED -> text += "r";
                            default -> text += "g";
                        }
                        switch (word) {
                            case "a" -> text += "A";
                            case "bb" -> text += "B";
                            default -> text += "?";
                        }
                        Line line = new Line(word, 2, 1.0);
                        text += line.equals(line) + " " + line.hashCode() + line;
                        List<Line> lines = new ArrayList<>();
                        lines.add(line);
                        lines.sort(new Comparator<Line>() {
                            @Override
                            public int compare(Line a, Line b) {
                                return a.name().compareTo(b.name());
                            }
                        });
                        int[][] copy = grid.clone();
                        Colour[] all = Colour.values();
                        Colour again = Colour.valueOf("RED");
                        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                            out.write(copy.length + all.length + again.ordinal());
                            text += out.size();
                        }
                        Box<String> box = new Box<>();
                        box.add(word);
                        return text + box.first() + String.format("%.2f", line.price());
                    }
                }
                """));
    }

    @Test
    void acceptsOrdinaryUseOfTheListedClasses() throws Exception {
        assertAccepted(violationsOfClass("""
                package com.npdev.samples.ext;

                import java.io.ByteArrayInputStream;
                import java.io.ByteArrayOutputStream;
                import java.math.BigDecimal;
                import java.math.RoundingMode;
                import java.nio.charset.StandardCharsets;
                import java.text.NumberFormat;
                import java.time.LocalDate;
                import java.time.format.DateTimeFormatter;
                import java.time.temporal.ChronoUnit;
                import java.util.Arrays;
                import java.util.Locale;
                import java.util.Map;
                import java.util.Properties;
                import java.util.Set;
                import java.util.concurrent.atomic.AtomicLong;
                import java.util.regex.Pattern;

                public final class Evil {
                    private final AtomicLong counter = new AtomicLong();

                    public String run(byte[] bytes) throws Exception {
                        Properties properties = new Properties();
                        properties.load(new ByteArrayInputStream(bytes));
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        properties.store(out, "x");
                        LocalDate today = LocalDate.parse("2027-01-02", DateTimeFormatter.ISO_DATE);
                        long days = ChronoUnit.DAYS.between(today, today.plusDays(1));
                        boolean before = today.isBefore(today.plusDays(days));
                        Set<String> words = Set.of("a", "b");
                        Map<String, Integer> counts = Map.of("a", 1);
                        try {
                            new BigDecimal("1").divide(new BigDecimal("3"), 2, RoundingMode.HALF_UP);
                        } catch (ArithmeticException problem) {
                            problem.printStackTrace();
                            problem.printStackTrace(System.out);
                        }
                        System.out.println(counter.incrementAndGet());
                        System.out.printf("%d%n", days);
                        System.err.print(Pattern.compile("a+").matcher("aa").matches());
                        int[] sorted = {3, 1};
                        Arrays.sort(sorted);
                        return new String(out.toByteArray(), StandardCharsets.UTF_8)
                                + before + words + counts + sorted[0] + getClass()
                                + NumberFormat.getCurrencyInstance(Locale.forLanguageTag("pt-BR")).format(1);
                    }
                }
                """));
    }

    @Test
    void acceptsReadingAnImageAndXmlFromMemory() throws Exception {
        assertAccepted(violationsOfClass("""
                package com.npdev.samples.ext;

                import java.awt.image.BufferedImage;
                import java.io.ByteArrayInputStream;
                import javax.imageio.ImageIO;
                import javax.xml.XMLConstants;
                import javax.xml.parsers.DocumentBuilder;
                import javax.xml.parsers.DocumentBuilderFactory;
                import org.w3c.dom.Document;
                import org.w3c.dom.Element;
                import org.w3c.dom.NodeList;

                public final class Evil {
                    public String run(byte[] bytes) throws Exception {
                        BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
                        int total = image.getWidth() * image.getHeight() + image.getRGB(0, 0);
                        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
                        factory.setNamespaceAware(true);
                        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
                        DocumentBuilder builder = factory.newDocumentBuilder();
                        Document document = builder.parse(new ByteArrayInputStream(bytes));
                        NodeList nodes = document.getElementsByTagName("item");
                        Element first = (Element) nodes.item(0);
                        return total + first.getAttribute("id") + first.getTextContent();
                    }
                }
                """));
    }

    // ---- helpers

    private static String annotationStub(String name) {
        return "package org.springframework.web.bind.annotation;\n\n"
                + "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)\n"
                + "public @interface " + name + " {\n}\n";
    }

    private static String extension(String body) {
        return "package com.npdev.samples.ext;\n\n"
                + "public final class Evil {\n"
                + "    public void run() throws Exception {\n"
                + "        " + body + "\n"
                + "    }\n"
                + "}\n";
    }

    private void refused(String expected, String body) throws Exception {
        refusedClass(expected, extension(body));
    }

    private void refusedClass(String expected, String source) throws Exception {
        List<String> violations = violationsOfClass(source);
        assertTrue(violations.stream().anyMatch(v -> v.contains(expected)), "expected " + expected + ", got " + violations);
    }

    private static void assertAccepted(List<String> violations) {
        assertTrue(violations.isEmpty(), "must pass: " + violations);
    }

    private List<String> violationsOfClass(String source) throws IOException {
        return violationsOf(PACKAGE, source);
    }

    /** The violations of the classes compiled into {@code packagePath}; the other sources are library stubs. */
    private List<String> violationsOf(String packagePath, String source, String... stubs) throws IOException {
        List<String> sources = new ArrayList<>(List.of(stubs));
        sources.add(source);
        Path classes = ExtensionCompiler.compile(tempRoot, sources.toArray(String[]::new));
        List<String> violations = new ArrayList<>();
        boolean fromStubPackage = false;
        for (String stub : stubs) {
            fromStubPackage |= stub.startsWith("package " + packagePath.replace('/', '.') + ";");
        }
        assertFalse(fromStubPackage, "a stub may not share the extension's package");
        try (Stream<Path> files = Files.list(classes.resolve(packagePath))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
                violations.addAll(inspector.inspect(file).violations());
            }
        }
        return violations;
    }
}
