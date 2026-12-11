package com.finalexec.npdev.service.pluginipc;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Rung 4 / S3.2: the data form of a flow's trusted-source code -- which author class runs for which capability, which
 * method of it, which generated context interface it is written against, and EXACTLY which classes the child's restricted
 * loader may let through for it. The runtime-side twin of what the generator emits as
 * {@code npdev/plugin-runtime/flow-code-refs.json} (S3.4); sibling of {@link JavaSourceRuntimeRefManifest}. An empty manifest
 * means "this app declares no flow code".
 *
 * <p>Fail-closed at construction: every class name must sit under
 * {@link PluginRestrictedClassLoader#TRUSTED_FLOW_CODE_PACKAGE_PREFIX}, so a manifest can never name a JDK, kernel or
 * RuntimeHost class as something to let through.</p>
 */
public record FlowCodeRefManifest(Map<String, Entry> byCapability) {

    public FlowCodeRefManifest {
        byCapability = Map.copyOf(Objects.requireNonNull(byCapability, "byCapability"));
    }

    public static FlowCodeRefManifest empty() {
        return new FlowCodeRefManifest(Map.of());
    }

    /** Exact match: a capability id is the generated action's own id, never a pattern. */
    public Optional<Entry> entryForCapability(String capability) {
        return Optional.ofNullable(capability == null ? null : byCapability.get(capability));
    }

    /**
     * @param capability       the generated action capability id the call carries ({@code generated.action.<id>})
     * @param className        the author's class, binary name (a nested class is {@code Outer$Inner})
     * @param method           the author's entry method; it takes exactly the context interface and returns a Map
     * @param contextInterface the generated context interface the author's class is written against
     * @param allowedClasses   every class the restricted loader may let through for this entry; {@code className} and
     *                         {@code contextInterface} are always part of it, whatever the manifest lists
     */
    public record Entry(
            String capability,
            String className,
            String method,
            String contextInterface,
            Set<String> allowedClasses
    ) {

        public Entry {
            capability = requireText(capability, "capability");
            className = requireTrustedClass(className, "className");
            contextInterface = requireTrustedClass(contextInterface, "contextInterface");
            method = requireJavaIdentifier(method, "method");
            Set<String> allowed = new LinkedHashSet<>();
            allowed.add(className);
            allowed.add(contextInterface);
            for (String extra : Objects.requireNonNull(allowedClasses, "allowedClasses")) {
                allowed.add(requireTrustedClass(extra, "allowedClasses[]"));
            }
            allowedClasses = Set.copyOf(allowed);
        }

        private static String requireText(String value, String field) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("flow-code entry: " + field + " must be non-blank");
            }
            return value;
        }

        private static String requireTrustedClass(String value, String field) {
            if (!PluginRestrictedClassLoader.isTrustedFlowCodeClassName(value)) {
                throw new IllegalArgumentException("flow-code entry: " + field + " must be a class under "
                        + PluginRestrictedClassLoader.TRUSTED_FLOW_CODE_PACKAGE_PREFIX + " but was: " + value);
            }
            return value;
        }

        private static String requireJavaIdentifier(String value, String field) {
            if (value == null || value.isEmpty() || !Character.isJavaIdentifierStart(value.charAt(0))
                    || !value.chars().allMatch(Character::isJavaIdentifierPart)) {
                throw new IllegalArgumentException("flow-code entry: " + field + " must be a Java identifier but was: " + value);
            }
            return value;
        }
    }
}
