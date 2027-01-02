package com.npdev.kernel.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/** Compiles the small extension classes the admission tests are written as. */
final class ExtensionCompiler {

    private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");
    private static final Pattern TYPE = Pattern.compile(
            "(?m)^(?:public\\s+)?(?:final\\s+|abstract\\s+)?(?:class|interface|record|enum|@interface)\\s+(\\w+)");

    private ExtensionCompiler() {
    }

    /**
     * Compiles the sources together (each one a whole compilation unit, named by its first top-level type) and returns
     * the directory holding the class files.
     */
    static Path compile(Path work, String... sources) throws IOException {
        Path root = Files.createTempDirectory(work, "ext-");
        Path out = Files.createDirectories(root.resolve("classes"));
        List<Path> files = new ArrayList<>();
        for (String source : sources) {
            Matcher packageMatcher = PACKAGE.matcher(source);
            Matcher typeMatcher = TYPE.matcher(source);
            if (!packageMatcher.find() || !typeMatcher.find()) {
                throw new IllegalArgumentException("fixture needs a package and a top-level type: " + source);
            }
            Path file = root.resolve("src/" + packageMatcher.group(1).replace('.', '/') + "/" + typeMatcher.group(1) + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, source);
            files.add(file);
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            boolean ok = Boolean.TRUE.equals(compiler.getTask(null, manager, null,
                    List.of("-encoding", "UTF-8", "-proc:none", "-d", out.toString()), null,
                    manager.getJavaFileObjectsFromPaths(files)).call());
            if (!ok) {
                throw new IllegalStateException("test fixture failed to compile");
            }
        }
        return out;
    }
}
