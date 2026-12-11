package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generator.emitters.trustedsource.model.ManifestEntry;
import com.npdev.generator.emitters.trustedsource.model.TrustedFlow;
import com.npdev.generator.emitters.trustedsource.model.TrustedPanel;
import com.npdev.generator.emitters.trustedsource.model.TrustedProcedure;
import com.npdev.generator.emitters.trustedsource.model.TrustedReference;
import com.npdev.generator.emitters.trustedsource.model.TrustedWidget;
import com.npdev.generator.output.GeneratedSourceWriter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.npdev.generator.emitters.TrustedActionKernelRunnerTemplate.generatedActionKernelRunnerSource;
import static com.npdev.generator.emitters.TrustedActionRegistryTemplate.generatedActionRegistrySource;
import static com.npdev.generator.emitters.TrustedActionRegistryTemplate.packagedProcedureSource;
import static com.npdev.generator.emitters.TrustedActionSupportTemplates.generatedActionCapabilityAdapterSource;
import static com.npdev.generator.emitters.TrustedActionSupportTemplates.generatedActionCapabilityDispatcherFactorySource;
import static com.npdev.generator.emitters.TrustedActionSupportTemplates.generatedActionCapabilityRegistryContributorSource;
import static com.npdev.generator.emitters.TrustedActionSupportTemplates.generatedActionCapabilityRequestSource;
import static com.npdev.generator.emitters.TrustedActionSupportTemplates.generatedActionCapabilityResultSource;
import static com.npdev.generator.emitters.TrustedActionSupportTemplates.generatedActionDescriptorSource;
import static com.npdev.generator.emitters.TrustedActionSupportTemplates.generatedActionExecutionRequestSource;
import static com.npdev.generator.emitters.TrustedActionSupportTemplates.generatedActionExecutionResponseSource;
import static com.npdev.generator.emitters.TrustedActionSupportTemplates.procedureContextSource;
import static com.npdev.generator.emitters.TrustedFlowCodaRunnerTemplate.generatedFlowCodaRunnerSource;
import static com.npdev.generator.emitters.TrustedFlowSupportTemplates.generatedFlowDescriptorSource;
import static com.npdev.generator.emitters.TrustedFlowSupportTemplates.generatedFlowExecutionRequestSource;
import static com.npdev.generator.emitters.TrustedFlowSupportTemplates.generatedFlowExecutionResponseSource;
import static com.npdev.generator.emitters.TrustedFlowSupportTemplates.generatedFlowRegistrySource;
import static com.npdev.generator.emitters.UntrustedExtensionControllerTemplate.controllerSource;
import static com.npdev.generator.emitters.UntrustedExtensionManifest.generationManifest;
import static com.npdev.generator.emitters.UntrustedExtensionManifest.readManifest;
import static com.npdev.generator.emitters.UntrustedExtensionManifest.referencesFrom;
import static com.npdev.generator.emitters.UntrustedExtensionManifest.toPanel;
import static com.npdev.generator.emitters.UntrustedExtensionManifest.toProcedure;
import static com.npdev.generator.emitters.UntrustedExtensionManifest.toWidget;
import static com.npdev.generator.emitters.UntrustedExtensionManifest.trustedFlowsFrom;
import static com.npdev.generator.emitters.UntrustedExtensionManifest.validateHash;

public final class UntrustedExtensionEmitter {
    private static final String PACKAGE_PATH = "com/npdev/generated/trusted";
    private static final String TRUSTED_OWNED_CLASSES_RESOURCE_PATH = "src/main/resources/npdev/plugin-bytecode/trusted-owned-classes.txt";

    private final GeneratedSourceWriter writer;

    public UntrustedExtensionEmitter(GeneratedSourceWriter writer) {
        this.writer = writer;
    }

    /**
     * @return generated-output-relative paths this call wrote, keyed by {@code kind + "::" + owner}
     *         (the same {@code reference.kind()}/{@code reference.id()} pair {@link
     *         ExtensionInventoryEmitter} keys its own entries by) -- Path A P5.3
     *         (NPDEV_PATH_A_REALIGNMENT_PLAN.md): {@link com.npdev.generator.assembly.FinalAppAssembler}
     *         needs to know exactly which files a customization-provenance-declared owner produced, to
     *         classify and preserve/block a regeneration conflict at file granularity. Empty when this
     *         model declares no untrusted-extension references.
     */
    public Map<String, List<String>> emit(CompiledModel model, Path modelSourcePath) throws IOException {
        List<TrustedReference> references = referencesFrom(model);
        if (references.isEmpty()) {
            return Map.of();
        }
        if (modelSourcePath == null || modelSourcePath.getParent() == null) {
            throw new IllegalStateException("Untrusted extension references require a model source path for sibling manifest discovery.");
        }

        Path sourceRoot = modelSourcePath.toAbsolutePath().normalize().getParent();
        Path manifestPath = sourceRoot.resolve("untrusted-extension-manifest.json").normalize();
        if (!Files.isRegularFile(manifestPath)) {
            throw new IllegalStateException("Untrusted extension references require untrusted-extension-manifest.json next to the model.");
        }

        List<ManifestEntry> entries = readManifest(manifestPath, sourceRoot);
        Map<String, TrustedReference> referenceByKey = new LinkedHashMap<>();
        for (TrustedReference reference : references) {
            referenceByKey.put(key(reference.kind(), reference.relativePath()), reference);
        }

        Map<String, ManifestEntry> entryByKey = new LinkedHashMap<>();
        for (ManifestEntry entry : entries) {
            String key = key(entry.kind(), entry.relativePath());
            if (entryByKey.put(key, entry) != null) {
                throw new IllegalStateException("Duplicate untrusted extension manifest entry: " + key);
            }
            if (!referenceByKey.containsKey(key)) {
                throw new IllegalStateException("Unexpected untrusted extension manifest entry with no model reference: " + entry.relativePath());
            }
        }
        for (TrustedReference reference : references) {
            if (!entryByKey.containsKey(key(reference.kind(), reference.relativePath()))) {
                throw new IllegalStateException("Untrusted extension model reference has no manifest entry: " + reference.relativePath());
            }
        }

        List<TrustedProcedure> procedures = new ArrayList<>();
        List<TrustedPanel> panels = new ArrayList<>();
        List<TrustedWidget> widgets = new ArrayList<>();
        Map<String, List<String>> generatedPathsByOwner = new LinkedHashMap<>();
        for (TrustedReference reference : references) {
            ManifestEntry entry = entryByKey.get(key(reference.kind(), reference.relativePath()));
            validateHash(sourceRoot, entry);
            String ownerKey = reference.kind() + "::" + reference.id();
            if ("flow".equals(reference.kind())) {
                TrustedProcedure procedure = toProcedure(reference, entry, sourceRoot);
                procedures.add(procedure);
                generatedPathsByOwner.computeIfAbsent(ownerKey, k -> new ArrayList<>())
                        .add("src/main/java/" + PACKAGE_PATH + "/" + procedure.className() + ".java");
            } else if ("panel".equals(reference.kind())) {
                TrustedPanel panel = toPanel(reference, entry, sourceRoot);
                panels.add(panel);
                List<String> paths = generatedPathsByOwner.computeIfAbsent(ownerKey, k -> new ArrayList<>());
                paths.add("src/main/resources/trusted-source/panel/" + panel.resourceName());
                paths.add("src/main/resources/trusted-source/panel/" + panel.cssResourceName());
                paths.add("src/main/resources/trusted-source/panel/" + panel.jsResourceName());
            } else if ("widget".equals(reference.kind())) {
                TrustedWidget widget = toWidget(entry, sourceRoot);
                widgets.add(widget);
                generatedPathsByOwner.computeIfAbsent(ownerKey, k -> new ArrayList<>())
                        .add("src/main/resources/trusted-source/widget/" + widget.relativePath());
            }
        }
        List<TrustedFlow> flows = trustedFlowsFrom(model);

        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/NPDevProcedureContext.java",
                procedureContextSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionDescriptor.java",
                generatedActionDescriptorSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionExecutionRequest.java",
                generatedActionExecutionRequestSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionExecutionResponse.java",
                generatedActionExecutionResponseSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionCapabilityRequest.java",
                generatedActionCapabilityRequestSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionCapabilityResult.java",
                generatedActionCapabilityResultSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionCapabilityAdapter.java",
                generatedActionCapabilityAdapterSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionCapabilityDispatcherFactory.java",
                generatedActionCapabilityDispatcherFactorySource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionCapabilityRegistryContributor.java",
                generatedActionCapabilityRegistryContributorSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionKernelRunner.java",
                generatedActionKernelRunnerSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedFlowDescriptor.java",
                generatedFlowDescriptorSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedFlowExecutionRequest.java",
                generatedFlowExecutionRequestSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedFlowExecutionResponse.java",
                generatedFlowExecutionResponseSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedFlowCodaRunner.java",
                generatedFlowCodaRunnerSource()
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedFlowRegistry.java",
                generatedFlowRegistrySource(flows)
        );
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedActionRegistry.java",
                generatedActionRegistrySource(procedures)
        );
        for (TrustedProcedure procedure : procedures) {
            writer.writeRelative(
                    "src/main/java/" + PACKAGE_PATH + "/" + procedure.className() + ".java",
                    packagedProcedureSource(procedure)
            );
        }
        if (!procedures.isEmpty()) {
            // D14 F1b: the boot gate inspects the flow classes' bytecode like it does a plugin's -- they ship in the app's jar and
            // a worker loads them from there (rung 4 / S6: the app's own JVM never runs them). Twin of
            // PluginBytecodeBootGate.TRUSTED_OWNED_CLASSES_RESOURCE.
            writer.writeRelative(
                    TRUSTED_OWNED_CLASSES_RESOURCE_PATH,
                    procedures.stream()
                            .map(procedure -> PACKAGE_PATH + "/" + procedure.className() + ".class")
                            .sorted()
                            .collect(java.util.stream.Collectors.joining("\n")) + "\n"
            );
            // Rung 4 / S3.4: the same classes as DATA for the runtime host, so isolation=child can run each flow's class in a
            // sandboxed worker. Absent when no flow has code (the loader reads absence as "no flow code").
            writer.writeRelative(
                    FlowCodeRefsManifestTemplate.RESOURCE_PATH,
                    FlowCodeRefsManifestTemplate.manifestJson(procedures)
            );
        }
        for (TrustedPanel panel : panels) {
            writer.writeRelative(
                    "src/main/resources/trusted-source/panel/" + panel.resourceName(),
                    panel.source()
            );
            writer.writeRelative(
                    "src/main/resources/trusted-source/panel/" + panel.cssResourceName(),
                    panel.cssSource()
            );
            writer.writeRelative(
                    "src/main/resources/trusted-source/panel/" + panel.jsResourceName(),
                    panel.jsSource()
            );
        }
        for (TrustedWidget widget : widgets) {
            writer.writeRelative(
                    "src/main/resources/trusted-source/widget/" + widget.relativePath(),
                    widget.source()
            );
        }
        writer.writeRelative(
                "src/main/java/" + PACKAGE_PATH + "/GeneratedTrustedSourceRuntimeController.java",
                controllerSource(procedures, panels, widgets, flows)
        );
        writer.writeRelative(
                "src/main/resources/trusted-source/trusted-source-generation-manifest.json",
                generationManifest(entries, procedures, panels, widgets, manifestPath)
        );
        return generatedPathsByOwner;
    }

    private static String key(String kind, String relativePath) {
        return kind + "::" + relativePath.replace('\\', '/');
    }
}
