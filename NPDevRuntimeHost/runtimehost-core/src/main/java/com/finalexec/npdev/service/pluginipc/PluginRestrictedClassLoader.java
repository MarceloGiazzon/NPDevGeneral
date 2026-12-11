package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.security.UntrustedExtensionBytecodeInspector;

import java.util.Set;

/**
 * SEC-10 (B30 lift): loads a {@code plugin:java-source}/{@code plugin:java-controller} class itself
 * (never the host-side handler classes that reflect into it), denying two things a restricted
 * child-process classpath cannot: (1) the SAME escape-class denylist {@link
 * UntrustedExtensionBytecodeInspector} already refuses at admission time, closing the gap where a class
 * name is constructed at runtime rather than appearing as a static bytecode reference; (2) any
 * {@code com.npdev.generated.*} or {@code com.finalexec.*} class OUTSIDE the one package a mounted
 * plugin is admitted under ({@code com.npdev.generated.plugin.} -- the SAME prefix
 * {@code GeneratedPluginMountPlan.PLUGIN_CONTROLLER_PACKAGE_PREFIX} already enforces at generation
 * time) -- this is the "proxy class elsewhere on the app classpath" escape named in B30's own
 * residue, closed here because the app's own compiled-classes directory cannot be physically split
 * from the plugin classes living inside it (they are one Gradle compilation unit), so the real
 * boundary has to be enforced by the loader, not by {@link PluginChildClasspath}'s physical
 * reduction alone.
 *
 * <p>Deliberately mirrors {@link UntrustedExtensionBytecodeInspector}'s own prefix-exemption semantics
 * (not a fresh, stricter denylist) -- a plugin already admitted past the bytecode gate must not
 * fail to RUN here for a reference the admission gate itself would have allowed (e.g.
 * {@code java/io/PrintStream}, reached only via {@code System.out}/{@code System.err}).</p>
 */
final class PluginRestrictedClassLoader extends ClassLoader {

    static final String ALLOWED_GENERATED_PREFIX = "com/npdev/generated/plugin/";
    /**
     * Rung 4 / S3.2: the one package a flow's trusted-source author class (and the generated context interface it is
     * written against) is emitted into. A flow-code class is let through ONLY by exact name, see
     * {@link #PluginRestrictedClassLoader(ClassLoader, Set)}, and only a name under this prefix may even be listed.
     */
    static final String TRUSTED_FLOW_CODE_PACKAGE_PREFIX = "com.npdev.generated.trusted.";
    private static final String GENERATED_PREFIX = "com/npdev/generated/";
    private static final String RUNTIME_HOST_PREFIX = "com/finalexec/";

    static {
        ClassLoader.registerAsParallelCapable();
    }

    private final Set<String> allowedFlowCodeClassNames;

    PluginRestrictedClassLoader(ClassLoader parent) {
        this(parent, Set.of());
    }

    /**
     * Rung 4 / S3.2: a loader for a flow's author class. Everything {@link #isDenied} refuses stays refused, with ONE
     * exception: the exact class names in {@code allowedFlowCodeClassNames} (the author's class, the context interface it
     * implements against, its own helper classes -- all listed by the generated {@code flow-code-refs.json}). Never by
     * prefix, so a sibling generated class that is not listed (the registry, the kernel adapters, anything under
     * {@code com.finalexec}) is still denied, and a name outside {@link #TRUSTED_FLOW_CODE_PACKAGE_PREFIX} cannot be
     * listed at all: a corrupted manifest must not be able to open {@code java.io.File} or {@code com.finalexec.*}.
     */
    PluginRestrictedClassLoader(ClassLoader parent, Set<String> allowedFlowCodeClassNames) {
        super(parent);
        for (String name : allowedFlowCodeClassNames) {
            if (!isTrustedFlowCodeClassName(name)) {
                throw new IllegalArgumentException(
                        "B30: a flow-code class may only be listed under " + TRUSTED_FLOW_CODE_PACKAGE_PREFIX + " : " + name);
            }
        }
        this.allowedFlowCodeClassNames = Set.copyOf(allowedFlowCodeClassNames);
    }

    /** A binary class name the generator could have emitted a flow's author source under -- nothing else may be listed. */
    static boolean isTrustedFlowCodeClassName(String name) {
        return name != null
                && name.length() > TRUSTED_FLOW_CODE_PACKAGE_PREFIX.length()
                && name.startsWith(TRUSTED_FLOW_CODE_PACKAGE_PREFIX)
                && name.matches("[A-Za-z0-9_$.]+")
                && !name.contains("..")
                && !name.endsWith(".");
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> alreadyLoaded = findLoadedClass(name);
            if (alreadyLoaded != null) {
                if (resolve) {
                    resolveClass(alreadyLoaded);
                }
                return alreadyLoaded;
            }
            if (!allowedFlowCodeClassNames.contains(name) && isDenied(name.replace('.', '/'))) {
                throw new ClassNotFoundException("B30: plugin class access denied: " + name);
            }
            return super.loadClass(name, resolve);
        }
    }

    /** Package-visible for {@code PluginRestrictedClassLoaderTest} -- pure logic, no classloading needed. */
    static boolean isDenied(String internalName) {
        if (internalName.startsWith(GENERATED_PREFIX) && !internalName.startsWith(ALLOWED_GENERATED_PREFIX)) {
            return true;
        }
        if (internalName.startsWith(RUNTIME_HOST_PREFIX)) {
            return true;
        }
        for (String prefix : UntrustedExtensionBytecodeInspector.FORBIDDEN_OWNER_PREFIXES) {
            if (internalName.startsWith(prefix)) {
                Set<String> exemptions = UntrustedExtensionBytecodeInspector.FORBIDDEN_OWNER_PREFIX_EXEMPTIONS.get(prefix);
                return exemptions == null || !exemptions.contains(internalName);
            }
        }
        return UntrustedExtensionBytecodeInspector.FORBIDDEN_OWNERS.contains(internalName);
    }
}
