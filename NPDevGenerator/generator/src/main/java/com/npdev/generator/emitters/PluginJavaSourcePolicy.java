package com.npdev.generator.emitters;

import com.npdev.generator.emitters.pluginsource.policy.PluginControllerRouteVisitor;
import com.npdev.generator.emitters.pluginsource.policy.PluginJavaSourceAllowListVisitor;
import com.npdev.generator.emitters.pluginsource.policy.PluginJavaSourcePolicyVisitor;
import com.npdev.generator.emitters.trustedsource.compile.InMemoryTrustedJavaSource;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.JavacTask;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Plugin Java source AST validation ({@code plugin:java-source} / {@code plugin:java-controller}
 * mounts, conversion hooks and flow classes): parses each emitted file with the platform compiler and
 * refuses generation when it names something an extension may not use. SEC-3 / B30 generation-side
 * admission; the app's boot-time bytecode gate ({@code PluginBytecodeBootGate}, NPDevRuntimeHost) is
 * the compiled-form twin of this check.
 *
 * <p>What an extension may use is a list ({@code ExtensionAllowList}, in the kernel): its own classes,
 * the listed classes of the JDK and of a few libraries, and the web annotations for a controller. The
 * older list of escapes runs first for its messages. Both come from the kernel, so the source gate and
 * the boot gate cannot drift apart.
 *
 * <p>Rung 4 / S6b (owner, 2026-12-10): a flow's trusted-source class is admitted by THIS policy too. It
 * used to have a stricter one of its own (seven allowed imports, no wildcard/static import, no static
 * initializer); that policy was deleted because the class now runs in the sandboxed worker like plugin
 * code, so there is one source policy, with the bytecode gate and the reduced classpath behind it. The
 * browser-AI relay keeps its own import allowlist as a paste-time check for the code it receives
 * (NPDevCli/npdev_relay_extensions.py); a class written by hand is not held to it.
 */
public final class PluginJavaSourcePolicy {

    private PluginJavaSourcePolicy() {
    }

    public static void validatePluginJavaSource(String source, String relativePath) {
        validatePluginJavaSource(source, relativePath, false);
    }

    /**
     * @param flowClass true for a flow's trusted-source class: (1) the emitter writes the package line itself
     *        (TrustedActionRegistryTemplate.packagedProcedureSource), so a source that declares its own would not
     *        compile, and saying so here names the cause at generation instead of in the app's build; (2) the
     *        visitor also refuses the reflective roots (see PluginJavaSourcePolicyVisitor), which plugin code needs.
     */
    public static void validatePluginJavaSource(String source, String relativePath, boolean flowClass) {
        validatePluginJavaSource(source, relativePath, flowClass, Set.of());
    }

    /**
     * @param ownClassNames the extension's own classes, dotted (every .java of its source folder; for a flow class, the
     *        class the flow names): they are usable by name, and for a flow class the file must declare that one
     */
    public static void validatePluginJavaSource(
            String source, String relativePath, boolean flowClass, Set<String> ownClassNames) {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("Plugin Java source AST validation requires a JDK compiler: " + relativePath);
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            JavaFileObject sourceFile = new InMemoryTrustedJavaSource(relativePath, source);
            JavacTask task = (JavacTask) compiler.getTask(
                    null,
                    fileManager,
                    diagnostics,
                    List.of("-proc:none"),
                    null,
                    List.of(sourceFile)
            );
            Iterable<? extends CompilationUnitTree> units = task.parse();
            List<String> violations = new ArrayList<>();
            for (CompilationUnitTree unit : units) {
                if (flowClass && unit.getPackageName() != null) {
                    violations.add("package declaration");
                }
                new PluginJavaSourcePolicyVisitor(violations, flowClass).scan(unit, null);
                new PluginJavaSourceAllowListVisitor(violations, ownClassNames).check(unit, relativePath, flowClass);
            }
            if (!violations.isEmpty()) {
                throw new IllegalStateException(
                        "Forbidden plugin Java source use in " + relativePath + ": "
                                + String.join("; ", new LinkedHashSet<>(violations))
                );
            }
        }
        catch (IOException ex) {
            throw new IllegalStateException("Plugin Java source AST validation failed for " + relativePath + ": " + ex.getMessage(), ex);
        }
        String syntaxErrors = diagnostics.getDiagnostics().stream()
                .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                .map(diagnostic -> "line " + diagnostic.getLineNumber() + ": " + diagnostic.getMessage(Locale.ROOT))
                .reduce((left, right) -> left + "; " + right)
                .orElse("");
        if (!syntaxErrors.isBlank()) {
            throw new IllegalStateException("Plugin Java source syntax error in " + relativePath + ": " + syntaxErrors);
        }
    }

    /** The dotted class names of an extension's sources, from where each file sits under its source folder. */
    public static Set<String> ownClassNames(Path sourceRoot, List<Path> sources) {
        Set<String> names = new LinkedHashSet<>();
        for (Path source : sources) {
            String relative = sourceRoot.relativize(source).toString().replace('\\', '/');
            names.add(relative.substring(0, relative.length() - ".java".length()).replace('/', '.'));
        }
        return names;
    }

    /**
     * B30/SEC-9: parses a mounted {@code plugin:java-controller} class and returns its route table
     * (httpMethod + full path + method name per route), refusing generation if any route method
     * declares a parameter shape {@link PluginControllerRouteVisitor} cannot bind without a live
     * Spring request context. Called from {@code GeneratedPluginMountPlan.loadJavaControllerDescriptor}
     * -- a separate parse pass from {@link #validatePluginJavaSource}'s escape check, since the two
     * run at different generator stages (descriptor loading vs. file emission).
     */
    public static List<PluginControllerRouteVisitor.Route> validateAndExtractControllerRoutes(String source, String relativePath) {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("Plugin controller route extraction requires a JDK compiler: " + relativePath);
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            JavaFileObject sourceFile = new InMemoryTrustedJavaSource(relativePath, source);
            JavacTask task = (JavacTask) compiler.getTask(
                    null,
                    fileManager,
                    diagnostics,
                    List.of("-proc:none"),
                    null,
                    List.of(sourceFile)
            );
            Iterable<? extends CompilationUnitTree> units = task.parse();
            List<String> violations = new ArrayList<>();
            PluginControllerRouteVisitor visitor = new PluginControllerRouteVisitor(violations);
            for (CompilationUnitTree unit : units) {
                visitor.scan(unit, null);
            }
            if (!violations.isEmpty()) {
                throw new IllegalStateException(
                        "Unsupported plugin controller method shape in " + relativePath + ": " + String.join("; ", violations)
                );
            }
            return visitor.routes();
        }
        catch (IOException ex) {
            throw new IllegalStateException("Plugin controller route extraction failed for " + relativePath + ": " + ex.getMessage(), ex);
        }
    }
}