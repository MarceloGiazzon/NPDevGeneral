package com.npdev.kernel.security;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The admission gate for third-party Java extensions, on compiled classes (B30, SEC-3): the generator's plugin-source
 * admission and the generated app's boot gate both rest on it.
 *
 * <p>The rule is an ALLOWLIST ({@link ExtensionAllowList}): a class file is admitted only when everything it names is
 * the extension's own, is listed, or is something the Java compiler writes by itself (string concatenation, records,
 * switches, nested classes). A class nobody listed is refused without anyone having forbidden it, including what a
 * later Java adds.
 *
 * <p>The older DENYLIST below runs first and stays: its messages are more precise for the well-known escapes, it also
 * reads every raw Utf8 constant, and {@code PluginRestrictedClassLoader} loads by it.
 *
 * <p>It is a static-analysis barrier against DIRECT references, not a sandbox: anything a listed class does on an
 * extension's behalf is outside its view, which is why a class is only listed after its methods have been read.
 */
public final class UntrustedExtensionBytecodeInspector {

    /** Owners refused by PREFIX match (trailing {@code /}). */
    public static final Set<String> FORBIDDEN_OWNER_PREFIXES = Set.of(
            "java/io/",
            "java/nio/file/",
            "java/net/",
            "java/lang/reflect/",
            // NOTE: java/lang/invoke/ is NOT banned wholesale. The compiler lowers ordinary
            // string concatenation ('+') to invokedynamic through java/lang/invoke/StringConcatFactory
            // -- a boot gate that refused that would refuse almost every real plugin. Only the
            // AUTHOR-CONTROLLABLE method-handle classes and LambdaMetafactory are banned (the
            // latter keeps the documented 'no lambdas' conservatism of SEC-3: any lambda lowers
            // through it).
            "javax/script/",
            "sun/",
            "jdk/",
            // Nine families added 2027-01 (beta review): each one reaches a file, a process, another machine or the
            // machine itself without naming any of the classes above.
            "java/beans/",              // XMLDecoder runs the calls its input spells out
            "java/lang/management/",    // machine management
            "javax/management/",
            "com/sun/management/",
            "java/util/logging/",       // FileHandler and SocketHandler
            "java/util/zip/",           // ZipFile/JarFile open files by name
            "java/util/jar/",
            "java/sql/",                // a JDBC URL is a file or a server
            "javax/sql/",
            "javax/naming/",            // naming service (remote lookups)
            "java/util/prefs/"          // preferences (the Windows registry)
    );

    /**
     * Exact classes exempt from an otherwise-banned prefix. {@code java/io/PrintStream} (reached
     * only through {@code System.out}/{@code System.err} references) is console output, not
     * filesystem IO -- the shipped lib-probe capability logs a diagnostic line to the app log this
     * way. It stays safe because a PrintStream instance can only come from {@code System.out/err}
     * or by wrapping a banned stream class (whose own references ARE caught).
     * {@code java/io/ByteArrayInputStream}/{@code java/io/ByteArrayOutputStream} wrap or produce an
     * in-memory {@code byte[]} ONLY -- no constructor or method touches a file descriptor, socket,
     * or any OS resource -- so a plugin needing to adapt an in-memory buffer to a Stream-based JDK
     * API (e.g. {@code DocumentBuilder.parse(InputStream)}, which has no {@code byte[]} overload)
     * is not doing filesystem/network escape (REG-219). That adaptation is exactly where the
     * original REG-219 fix fell short: passing a {@code ByteArrayInputStream} to a parameter typed
     * {@code InputStream} makes javac emit the CALLEE's declared parameter type -- {@code
     * java/io/InputStream}, the abstract supertype, not the concrete class actually constructed --
     * into the invoke's method-descriptor constant, which the original exemption (matched only
     * against the two concrete class names) did not cover. {@code java/io/InputStream}/{@code
     * java/io/OutputStream} are exempted here for the same reason as the concrete buffer classes:
     * the abstract types carry no I/O capability themselves (every OS-touching method they declare
     * is abstract), so referencing them is not itself an escape -- only construction of a concrete
     * dangerous subclass (still an exact-string match, e.g. {@code java/io/FileInputStream}, and so
     * still refused) is (REG-221). {@code java/io/IOException} and {@code java/io/UncheckedIOException} are exception
     * types and hold no I/O at all: the listed in-memory parsers declare them, so an extension must be able to catch
     * them by name.
     */
    public static final Map<String, Set<String>> FORBIDDEN_OWNER_PREFIX_EXEMPTIONS = Map.of(
            "java/io/", Set.of(
                    "java/io/PrintStream",
                    "java/io/ByteArrayInputStream", "java/io/ByteArrayOutputStream",
                    "java/io/InputStream", "java/io/OutputStream",
                    "java/io/IOException", "java/io/UncheckedIOException"
            )
    );

    /** Owners refused by exact-class match (boundary-checked). */
    public static final Set<String> FORBIDDEN_OWNERS = Set.of(
            "java/lang/Runtime",
            "java/lang/Process",
            "java/lang/ProcessBuilder",
            "java/lang/Class",
            "java/lang/ClassLoader",
            "java/util/ServiceLoader",
            "java/lang/ProcessHandle",
            "java/lang/ProcessHandle$Info",
            "java/lang/ProcessBuilder$Redirect",
            // A Formatter opens a file when it is given a name; String.format needs none of it.
            "java/util/Formatter",
            // Log records: System.getLogger and the finder behind it.
            "java/lang/System$Logger",
            "java/lang/System$LoggerFinder",
            "java/lang/Thread",
            "java/lang/ThreadLocal",
            "java/util/Timer",
            // Author-controllable method-handle machinery (java/lang/invoke/StringConcatFactory,
            // the compiler's string-concatenation implementation, is deliberately NOT banned, and
            // java/lang/invoke/ is not a prefix rule). LambdaMetafactory being banned is the
            // documented 'no lambdas' conservatism of SEC-3.
            "java/lang/invoke/MethodHandle",
            "java/lang/invoke/MethodHandles",
            "java/lang/invoke/MethodHandles$Lookup",
            "java/lang/invoke/MethodType",
            "java/lang/invoke/VarHandle",
            "java/lang/invoke/CallSite",
            "java/lang/invoke/MethodHandleInfo",
            "java/lang/invoke/MutableCallSite",
            "java/lang/invoke/VolatileCallSite",
            "java/lang/invoke/LambdaMetafactory",
            // java/util/concurrent/ is not banned wholesale (AtomicLong etc. are benign) -- only
            // the executor/scheduler/async machinery that lets a plugin detach work that outlives
            // the wall-clock timeout, or coordinate its own threads. TimeUnit is included because
            // TimeUnit.sleep() delegates to Thread.sleep.
            "java/util/concurrent/Executor",
            "java/util/concurrent/ExecutorService",
            "java/util/concurrent/Executors",
            "java/util/concurrent/ThreadPoolExecutor",
            "java/util/concurrent/ScheduledThreadPoolExecutor",
            "java/util/concurrent/ScheduledExecutorService",
            "java/util/concurrent/ForkJoinPool",
            "java/util/concurrent/ForkJoinTask",
            "java/util/concurrent/CompletableFuture",
            "java/util/concurrent/CompletionService",
            "java/util/concurrent/CompletionStage",
            "java/util/concurrent/FutureTask",
            "java/util/concurrent/Delayed",
            "java/util/concurrent/ScheduledFuture",
            "java/util/concurrent/TimeUnit"
    );

    /** java.lang.System methods refused by reconstructed member reference. */
    public static final Set<String> FORBIDDEN_SYSTEM_METHODS = Set.of(
            "java/lang/System.getenv",
            "java/lang/System.getProperty",
            "java/lang/System.getProperties",
            "java/lang/System.setProperty",
            "java/lang/System.setProperties",
            "java/lang/System.exit"
    );

    /**
     * The only {@code java.lang.System} members an extension may use. Everything else on System -- load and
     * loadLibrary (native code), setOut, in, console, getLogger, gc... -- is refused, including members a later Java
     * adds.
     */
    public static final Set<String> ALLOWED_SYSTEM_MEMBERS = Set.of(
            "out", "err", "currentTimeMillis", "nanoTime", "arraycopy", "identityHashCode", "lineSeparator"
    );

    /**
     * Classes an extension may use but never construct (nor extend, which calls the constructor). A PrintStream built
     * from a file name writes that file; the only PrintStreams an extension needs are {@code System.out/err}.
     */
    public static final Set<String> FORBIDDEN_CONSTRUCTIONS = Set.of("java/io/PrintStream");

    /** Members refused on otherwise usable classes: they read system properties, which System.getProperty refuses. */
    public static final Set<String> FORBIDDEN_MEMBERS = Set.of(
            "java/lang/Integer.getInteger",
            "java/lang/Long.getLong",
            "java/lang/Boolean.getBoolean"
    );

    /**
     * Every class this class file's constant pool references (class refs + member-reference
     * owners), in internal form (e.g. {@code com/google/common/hash/Hashing}) -- UNFILTERED by what
     * {@link #inspect} refuses. For a caller that needs to know what a class file
     * DEPENDS ON rather than whether it violates policy (SEC-10: {@code PluginChildClasspath} uses
     * this to find which third-party classpath entries a plugin's own compiled code genuinely
     * references, since there is no {@code libraries[]} manifest declaring it up front). Reuses the
     * SAME class reader {@link #inspect} does, so a format change to one never silently
     * diverges from the other.
     */
    public Set<String> referencedClassNames(InputStream input, String displayName) throws IOException {
        ExtensionClassFile file = ExtensionClassFile.read(input, displayName);
        Set<String> referenced = new LinkedHashSet<>(file.classNames());
        for (ExtensionClassFile.MemberRef member : file.memberRefs()) {
            referenced.add(member.owner());
        }
        return referenced;
    }

    /** Inspects one class on its own: its nested classes are its own, every other class has to be listed. */
    public BytecodeInspectionResult inspect(Path classFile) throws IOException {
        return inspect(classFile, Set.of());
    }

    /**
     * Inspects one class of an extension made of several.
     *
     * @param ownClasses the extension's own top-level classes in internal form, each of them inspected too
     */
    public BytecodeInspectionResult inspect(Path classFile, Set<String> ownClasses) throws IOException {
        try (InputStream input = Files.newInputStream(classFile)) {
            return inspect(input, classFile.toString(), ownClasses);
        }
    }

    /**
     * Inspects a class file supplied as a stream (e.g. a classpath resource resolved at boot),
     * naming it with {@code displayName} in the result.
     */
    public BytecodeInspectionResult inspect(InputStream input, String displayName) throws IOException {
        return inspect(input, displayName, Set.of());
    }

    /** {@link #inspect(Path, Set)} for a class supplied as a stream. */
    public BytecodeInspectionResult inspect(InputStream input, String displayName, Set<String> ownClasses)
            throws IOException {
        ExtensionClassFile file = ExtensionClassFile.read(input, displayName);
        Set<String> violations = new LinkedHashSet<>();
        Set<String> reported = new LinkedHashSet<>();
        checkDenylist(file, reported, violations);
        new ExtensionAllowListCheck(file, ownClasses, reported, violations).run();
        return new BytecodeInspectionResult(displayName, violations.isEmpty(), List.copyOf(violations));
    }

    private static void checkDenylist(ExtensionClassFile file, Set<String> reported, Set<String> violations)
            throws IOException {
        // Raw-Utf8 sweep: catches forbidden types appearing only in method/field descriptors
        // (e.g. Ljava/io/File;) even when no resolved reference exists.
        for (String constant : file.texts()) {
            checkForbiddenPrefixes(constant, reported, violations);
            for (String method : FORBIDDEN_SYSTEM_METHODS) {
                if (constant.contains(method)) {
                    reported.add(method);
                    violations.add(refusal("forbidden method " + method, ExtensionRefusalHints.forClass("java/lang/System")));
                }
            }
        }

        // Class-reference owners (type positions, compiler-generated CONSTANT_Class data): PREFIX
        // rules only. The exact-owner list is deliberately NOT applied here -- javac emits
        // java/lang/invoke/MethodHandles$Lookup / MethodType / CallSite / StringConcatFactory as
        // PLAIN CLASS REFS for any string concatenation or lambda indy site, so an exact-owner
        // match would refuse ordinary source the author never wrote. What a plugin INVOKES is what
        // the exact rules judge (member owners, below).
        for (String owner : file.classNames()) {
            checkForbiddenPrefixes(owner, reported, violations);
        }

        // Member-reference owners (method/field/interface-method targets -- what the plugin
        // actually invokes or reads): PREFIX rules and the exact-class list both apply.
        for (ExtensionClassFile.MemberRef reference : file.memberRefs()) {
            String owner = reference.owner();
            String name = reference.name();
            String member = owner + "." + name;
            checkForbiddenPrefixes(owner, reported, violations);
            if (FORBIDDEN_OWNERS.contains(owner)) {
                reported.add(owner);
                violations.add(refusal("forbidden owner " + owner, ExtensionRefusalHints.forClass(owner)));
            }
            if (owner.equals("java/lang/System") && !ALLOWED_SYSTEM_MEMBERS.contains(name)) {
                reported.add(member);
                violations.add(refusal("forbidden method " + member, ExtensionRefusalHints.forClass(owner)));
            }
            if (name.equals("<init>") && FORBIDDEN_CONSTRUCTIONS.contains(owner)) {
                reported.add(member);
                violations.add(refusal("forbidden constructor " + owner, ExtensionRefusalHints.forClass(owner)));
            }
            if (FORBIDDEN_MEMBERS.contains(member)) {
                reported.add(member);
                violations.add(refusal("forbidden method " + member, ExtensionRefusalHints.forMember(owner, name)));
            }
        }
    }

    /** One violation per class under a forbidden prefix that {@code value} names, each naming the class. */
    private static void checkForbiddenPrefixes(String value, Set<String> reported, Set<String> violations) {
        for (String prefix : FORBIDDEN_OWNER_PREFIXES) {
            Set<String> exemptions = FORBIDDEN_OWNER_PREFIX_EXEMPTIONS.getOrDefault(prefix, Set.of());
            for (int at = value.indexOf(prefix); at >= 0; at = value.indexOf(prefix, at + prefix.length())) {
                int end = at + prefix.length();
                while (end < value.length() && (value.charAt(end) == '/' || Character.isJavaIdentifierPart(value.charAt(end)))) {
                    end++;
                }
                String named = value.substring(at, end);
                if (!exemptions.contains(named)) {
                    reported.add(named);
                    violations.add(refusal("forbidden owner " + prefix + " (" + named + ")", ExtensionRefusalHints.forClass(named)));
                }
            }
        }
    }

    private static String refusal(String what, String instead) {
        return what + " -- " + instead;
    }

    public record BytecodeInspectionResult(String classFile, boolean passed, List<String> violations) {
    }
}
