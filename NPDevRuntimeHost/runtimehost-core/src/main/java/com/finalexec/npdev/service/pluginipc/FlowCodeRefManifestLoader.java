package com.finalexec.npdev.service.pluginipc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reads {@code npdev/plugin-runtime/flow-code-refs.json}, the manifest the generator writes for a flow's trusted-source code
 * (rung 4 / S3.4). Same graceful-absence convention as {@link JavaSourceRuntimeRefManifestLoader}: no resource = no flow
 * code = an empty manifest. A resource that IS there but malformed is NOT tolerated: it throws, because silently skipping an
 * entry would turn "this class may run, in the sandbox" into "this class does not exist" for one flow only.
 */
public final class FlowCodeRefManifestLoader {

    /**
     * Must equal the generator's destination for the flow-code manifest (S3.4 emits it and registers the twin-pair rule
     * that pins the two literals together, like {@link JavaSourceRuntimeRefManifestLoader#MANIFEST_RESOURCE}).
     */
    static final String MANIFEST_RESOURCE = "npdev/plugin-runtime/flow-code-refs.json";

    private final ObjectMapper objectMapper;
    private final ClassLoader classLoader;

    public FlowCodeRefManifestLoader(ObjectMapper objectMapper) {
        this(objectMapper, Thread.currentThread().getContextClassLoader());
    }

    /** Testable seam: a custom classloader over a temp resources tree. */
    public FlowCodeRefManifestLoader(ObjectMapper objectMapper, ClassLoader classLoader) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
    }

    public FlowCodeRefManifest load() {
        try (InputStream in = classLoader.getResourceAsStream(MANIFEST_RESOURCE)) {
            if (in == null) {
                return FlowCodeRefManifest.empty();
            }
            return parse(objectMapper.readTree(in));
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to read " + MANIFEST_RESOURCE, exception);
        }
    }

    private static FlowCodeRefManifest parse(JsonNode root) {
        Map<String, FlowCodeRefManifest.Entry> byCapability = new LinkedHashMap<>();
        for (JsonNode node : root.path("flowCode")) {
            Set<String> allowed = new LinkedHashSet<>();
            node.path("allowedClasses").forEach(name -> allowed.add(name.asText()));
            FlowCodeRefManifest.Entry entry;
            try {
                entry = new FlowCodeRefManifest.Entry(
                        node.path("capability").asText(null),
                        node.path("className").asText(null),
                        node.path("method").asText(null),
                        node.path("contextInterface").asText(null),
                        allowed
                );
            } catch (IllegalArgumentException | NullPointerException exception) {
                throw new IllegalStateException(MANIFEST_RESOURCE + " has an invalid entry: " + exception.getMessage(), exception);
            }
            if (byCapability.put(entry.capability(), entry) != null) {
                throw new IllegalStateException(MANIFEST_RESOURCE + " lists capability twice: " + entry.capability());
            }
        }
        return new FlowCodeRefManifest(byCapability);
    }
}
