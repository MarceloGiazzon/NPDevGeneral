package com.npdev.generator.emitters.pluginsource.policy;

import com.npdev.kernel.security.UntrustedExtensionBytecodeInspector;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.util.TreeScanner;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * AST policy scanner for mounted plugin Java ({@code plugin:java-source} /
 * {@code plugin:java-controller}): walks a parsed compilation unit and records every escape
 * vector it finds, mirroring the bytecode-level denylist of the shared
 * {@code com.npdev.kernel.security.UntrustedExtensionBytecodeInspector} in source form.
 *
 * <p>Plugin code is real application code -- it may declare packages, import
 * {@code org.springframework.*} / {@code com.npdev.generated.*}, use Lombok-free ordinary Java.
 * Only the escape references are refused, never the surrounding idiom. Since rung 4 / S6b a flow's
 * trusted-source class is scanned by this same visitor (it used to have a stricter visitor of its own). Rule sets are DERIVED at
 * class load from the kernel inspector's constants so the source gate and the boot-time bytecode
 * gate cannot drift apart.
 */
public final class PluginJavaSourcePolicyVisitor extends TreeScanner<Void, Void> {
    private final List<String> violations;
    private final boolean flowClass;

    public PluginJavaSourcePolicyVisitor(List<String> violations) {
        this(violations, false);
    }

    /**
     * @param flowClass true when scanning a flow's trusted-source class (rung 4 / S6b). Plugin code is real application
     *        code, where {@code Foo.class} and {@code getClass()} are ordinary idiom (loggers, Jackson); a flow class is
     *        short, written by an AI or by hand, and runs where no OS sandbox may exist, so it ALSO loses the reflective
     *        roots: any method that obtains a Class or ClassLoader, a class literal, the {@code Class} type itself and the
     *        handle/proxy/module types. That is the D14 F1 hardening of the old trusted-source policy (the bare
     *        {@code getClass()} chain to {@code Runtime.exec}), kept when that policy was deleted.
     */
    public PluginJavaSourcePolicyVisitor(List<String> violations, boolean flowClass) {
        this.violations = violations;
        this.flowClass = flowClass;
    }

    @Override
    public Void visitImport(ImportTree node, Void unused) {
        String qualified = node.getQualifiedIdentifier().toString();
        if (node.isStatic()) {
            if (isForbiddenSystemMethod(qualified)) {
                violations.add("forbidden static import " + qualified);
            }
            return super.visitImport(node, unused);
        }
        if (qualified.endsWith(".*")) {
            for (String prefix : FORBIDDEN_IMPORT_PREFIXES) {
                if (qualified.startsWith(prefix)) {
                    violations.add("forbidden wildcard import " + qualified);
                }
            }
            return super.visitImport(node, unused);
        }
        if (FORBIDDEN_IMPORTS.contains(qualified)) {
            violations.add("forbidden import " + qualified);
        }
        for (String prefix : FORBIDDEN_IMPORT_PREFIXES) {
            if (qualified.startsWith(prefix) && !isExemptImport(qualified, prefix)) {
                violations.add("forbidden import " + qualified);
            }
        }
        return super.visitImport(node, unused);
    }

    @Override
    public Void visitIdentifier(IdentifierTree node, Void unused) {
        String name = node.getName().toString();
        if (FORBIDDEN_IDENTIFIERS.contains(name) || (flowClass && FLOW_CLASS_EXTRA_IDENTIFIERS.contains(name))) {
            violations.add("forbidden identifier " + name);
        }
        return super.visitIdentifier(node, unused);
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree node, Void unused) {
        String selected = node.toString();
        if (isForbiddenQualifiedUse(selected)) {
            violations.add("forbidden qualified use " + selected);
        }
        if (isForbiddenSystemMethod(selected)) {
            violations.add("forbidden method call " + selected);
        }
        // STATIC access on the java.lang.Class type (Class.forName / Class.newInstance / any
        // Class.* static reflection) is the canonical reflective-loading escape. Identifiers
        // named "Class" in TYPE positions (Class<?> params, generic bounds) are NOT flagged --
        // generics erase to Object and compile no java/lang/Class owner reference (the bytecode
        // gate's exact-owner rule agrees), so the identifier-level ban would be a false positive.
        if (selected.startsWith("java.lang.Class.")) {
            violations.add("forbidden reflective access " + selected);
        }
        else if (node.getExpression() instanceof IdentifierTree qualifier
                && qualifier.getName().toString().equals("Class")) {
            violations.add("forbidden reflective access " + selected);
        }
        else if (FORBIDDEN_IDENTIFIERS.contains(node.getIdentifier().toString())) {
            violations.add("forbidden member " + node.getIdentifier());
        }
        if (flowClass) {
            if (node.getIdentifier().contentEquals("class")) {
                // A class literal (Foo.class) is a Class object: the root of every reflective chain.
                violations.add("forbidden class literal " + selected);
            }
            if (FLOW_CLASS_EXTRA_IDENTIFIERS.contains(node.getIdentifier().toString())) {
                violations.add("forbidden member " + node.getIdentifier());
            }
        }
        return super.visitMemberSelect(node, unused);
    }

    @Override
    public Void visitNewClass(NewClassTree node, Void unused) {
        String type = node.getIdentifier().toString();
        if (FORBIDDEN_IDENTIFIERS.contains(type) || isForbiddenQualifiedUse(type)
                || (flowClass && FLOW_CLASS_EXTRA_IDENTIFIERS.contains(type))) {
            violations.add("forbidden constructor " + type);
        }
        return super.visitNewClass(node, unused);
    }

    @Override
    public Void visitMemberReference(MemberReferenceTree node, Void unused) {
        String name = node.getName().toString();
        if (flowClass && FLOW_CLASS_REFLECTIVE_METHOD_NAMES.contains(name)) {
            violations.add("forbidden method reference " + node.getQualifierExpression() + "::" + name);
        }
        return super.visitMemberReference(node, unused);
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
        String select = node.getMethodSelect().toString();
        if (isForbiddenSystemMethod(select) || isForbiddenQualifiedUse(select)) {
            violations.add("forbidden method call " + select);
        }
        else if (flowClass && FLOW_CLASS_REFLECTIVE_METHOD_NAMES.contains(simpleMethodName(select))) {
            // Name-based, qualifier-independent: catches the bare getClass() (implicit this), a chain such as
            // getClass().getClassLoader().loadClass(..) and var-hidden receivers (D14 F1).
            violations.add("forbidden method call " + select);
        }
        return super.visitMethodInvocation(node, unused);
    }

    private static String simpleMethodName(String select) {
        int dot = select.lastIndexOf('.');
        return dot < 0 ? select : select.substring(dot + 1);
    }

    private static boolean isForbiddenSystemMethod(String value) {
        for (String select : FORBIDDEN_SYSTEM_SELECTS) {
            if (value.equals(select) || value.endsWith("." + select)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isForbiddenQualifiedUse(String value) {
        for (String prefix : FORBIDDEN_IMPORT_PREFIXES) {
            if ((value.startsWith(prefix) || value.contains("." + prefix)) && !isExemptImport(value, prefix)) {
                return true;
            }
        }
        return false;
    }

    /** True when {@code qualified} names exactly an exempted class under a banned prefix
     *  (java.io.PrintStream -- mirror of the kernel inspector's prefix exemption). */
    private static boolean isExemptImport(String qualified, String prefix) {
        Set<String> exemptions = FORBIDDEN_IMPORT_PREFIX_EXEMPTIONS.get(prefix);
        if (exemptions == null) {
            return false;
        }
        for (String exempt : exemptions) {
            if (qualified.equals(exempt) || qualified.startsWith(exempt + ".")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Extra simple names refused only in a FLOW class (the plugin list above keeps {@code Class<?>} legal in generic types).
     * Carried over from the deleted trusted-source policy.
     */
    public static final Set<String> FLOW_CLASS_EXTRA_IDENTIFIERS = Set.of(
            "Class",
            "StackWalker",
            "Module",
            "ModuleLayer",
            "ProcessHandle",
            "MethodHandle",
            "VarHandle",
            "Proxy",
            "InvocationHandler",
            "SecurityManager"
    );

    /**
     * Method names that obtain a {@code Class}/{@code ClassLoader} or reflectively reach a member, refused whatever the
     * receiver in a FLOW class: the source policy only sees names, so {@code var cl = getClass().getClassLoader()} must be
     * refused at the root (D14 F1). The bytecode gate refuses the compiled form of the chain; this refuses it at generation.
     */
    public static final Set<String> FLOW_CLASS_REFLECTIVE_METHOD_NAMES = Set.of(
            "getClass",
            "getClassLoader",
            "getContextClassLoader",
            "getSystemClassLoader",
            "getCallerClass",
            "loadClass",
            "findClass",
            "defineClass",
            "forName",
            "getRuntime",
            "getMethod",
            "getMethods",
            "getDeclaredMethod",
            "getDeclaredMethods",
            "getField",
            "getFields",
            "getDeclaredField",
            "getDeclaredFields",
            "getConstructor",
            "getConstructors",
            "getDeclaredConstructor",
            "getDeclaredConstructors",
            "setAccessible",
            "trySetAccessible",
            "invoke",
            "invokeExact",
            "invokeWithArguments"
    );

    /** Import prefixes refused outright -- derived from the kernel inspector's owner prefixes. */
    public static final Set<String> FORBIDDEN_IMPORT_PREFIXES = UntrustedExtensionBytecodeInspector.FORBIDDEN_OWNER_PREFIXES.stream()
            .map(prefix -> prefix.replace('/', '.'))
            .collect(Collectors.toUnmodifiableSet());

    /** Exact classes exempt from a banned import prefix -- derived from the kernel inspector's
     *  owner-prefix exemptions (java.io.PrintStream for console output). */
    public static final Map<String, Set<String>> FORBIDDEN_IMPORT_PREFIX_EXEMPTIONS =
            UntrustedExtensionBytecodeInspector.FORBIDDEN_OWNER_PREFIX_EXEMPTIONS.entrySet().stream()
                    .collect(Collectors.toUnmodifiableMap(
                            entry -> entry.getKey().replace('/', '.'),
                            entry -> entry.getValue().stream()
                                    .map(owner -> owner.replace('/', '.'))
                                    .collect(Collectors.toUnmodifiableSet())
                    ));

    /** Single-type imports refused outright -- derived from the kernel inspector's exact owners. */
    public static final Set<String> FORBIDDEN_IMPORTS = UntrustedExtensionBytecodeInspector.FORBIDDEN_OWNERS.stream()
            .map(owner -> owner.replace('/', '.'))
            .collect(Collectors.toUnmodifiableSet());

    /** Member-select forms of the refused {@code java.lang.System} methods. */
    public static final Set<String> FORBIDDEN_SYSTEM_SELECTS = UntrustedExtensionBytecodeInspector.FORBIDDEN_SYSTEM_METHODS.stream()
            .map(method -> method.substring(method.lastIndexOf('/') + 1))
            .collect(Collectors.toUnmodifiableSet());

    /**
     * Simple names refused wherever they appear (identifier, member select, constructor). Includes
     * the exact-owner classes from the kernel inspector plus the well-known escape classes under
     * the banned prefixes (reachable via wildcard imports, which the bytecode gate still catches
     * by constant-pool footprint -- this list keeps the source gate consistent with it).
     */
    public static final Set<String> FORBIDDEN_IDENTIFIERS = Set.of(
            "Runtime",
            "Process",
            "ProcessBuilder",
            // NOT "Class": Class<?> appears legitimately in generic TYPE positions, which erase to
            // Object and compile no java/lang/Class owner reference (the bytecode gate agrees).
            // TRUE reflective loading (Class.forName / any static Class.* access) is refused by
            // the dedicated member-select rule instead.
            "ClassLoader",
            "ServiceLoader",
            "Thread",
            "ThreadLocal",
            "Timer",
            "Executor",
            "ExecutorService",
            "Executors",
            "ThreadPoolExecutor",
            "ScheduledThreadPoolExecutor",
            "ScheduledExecutorService",
            "ForkJoinPool",
            "ForkJoinTask",
            "CompletableFuture",
            "CompletionService",
            "CompletionStage",
            "FutureTask",
            "Delayed",
            "ScheduledFuture",
            "TimeUnit",
            "File",
            "Files",
            "Path",
            "Paths",
            "URL",
            "URI",
            "Socket",
            "ServerSocket",
            "HttpClient",
            "Method",
            "Field",
            "Constructor",
            "AccessibleObject",
            "MethodHandles",
            "ScriptEngine",
            "ScriptEngineManager"
    );
}