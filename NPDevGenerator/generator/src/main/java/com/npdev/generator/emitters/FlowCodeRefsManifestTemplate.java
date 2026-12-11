package com.npdev.generator.emitters;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.npdev.generator.emitters.trustedsource.model.TrustedProcedure;

import java.util.List;

/**
 * Rung 4 / S3.4: the data form of every flow's trusted-source code, written to
 * {@code npdev/plugin-runtime/flow-code-refs.json} so the runtime host can run the author's class in a sandboxed worker
 * ({@code isolation=child}) instead of in the app JVM. Sibling of {@code java-source-runtime-refs.json}; the twin that reads
 * it is {@code FlowCodeRefManifestLoader} in the RuntimeHost (twin-pair rule {@code npdev-flow-code-refs-manifest} pins the
 * path and the key names on both sides).
 *
 * <p>One entry per trusted flow procedure, in model flow order, with no maps, timestamps or absolute paths, so two emissions
 * of the same model are byte-identical. {@code allowedClasses} is empty on purpose: the entry's own {@code className} and
 * {@code contextInterface} are always let through by the loader, and the restricted class loader only vetoes names then
 * delegates to its parent, so the author's nested and helper classes need no listing.</p>
 */
final class FlowCodeRefsManifestTemplate {

    /** Output path inside a generated app; the runtime reads {@code npdev/plugin-runtime/flow-code-refs.json} from the classpath. */
    static final String RESOURCE_PATH = "src/main/resources/npdev/plugin-runtime/flow-code-refs.json";

    private static final String PACKAGE_NAME = "com.npdev.generated.trusted";
    private static final String CONTEXT_INTERFACE = PACKAGE_NAME + ".NPDevProcedureContext";

    private FlowCodeRefsManifestTemplate() {
    }

    /** @param procedures the model's trusted flow procedures; the caller writes nothing when this is empty */
    static String manifestJson(List<TrustedProcedure> procedures) {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode root = mapper.createObjectNode();
        ArrayNode flowCode = root.putArray("flowCode");
        for (TrustedProcedure procedure : procedures) {
            ObjectNode entry = flowCode.addObject();
            entry.put("capability", TrustedActionRegistryTemplate.descriptorCapabilityId(procedure));
            entry.put("className", PACKAGE_NAME + "." + procedure.className());
            entry.put("method", procedure.method());
            entry.put("contextInterface", CONTEXT_INTERFACE);
            entry.putArray("allowedClasses");
        }
        // A fixed '\n' (not the platform's separator) so the file is identical wherever the app is generated.
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter().withObjectIndenter(indenter).withArrayIndenter(indenter);
        try {
            return mapper.writer(printer).writeValueAsString(root) + "\n";
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException("Unable to write the flow-code manifest", exception);
        }
    }
}
