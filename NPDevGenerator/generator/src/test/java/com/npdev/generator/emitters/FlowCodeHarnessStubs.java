package com.npdev.generator.emitters;

/**
 * Rung 4 / S6: the product no longer has an in-process path for a flow's trusted-source class, so the generator-module harnesses
 * (which compile the emitted sources against minimal stand-ins of the RuntimeHost types, because this module cannot depend on the
 * RuntimeHost) need a stand-in for the SANDBOXED WORKER that runs the class. This is test-only source text, written into the
 * harness's own output tree; it ships nowhere. The sandbox, the pool, the IPC and the callback bridge are proved against the real
 * classes in {@code runtimehost-core} ({@code PluginIpcFlowCodeChildProcessTest}, {@code FlowCodeHostTest}) and on a real booted
 * app ({@code run-behavior-probes.ps1 -SampleId flow-class-write-proof}); what the harnesses prove is the GENERATED code around
 * the worker -- dispatch, idempotency, events, audit, trace, correlation.
 */
final class FlowCodeHarnessStubs {

    private FlowCodeHarnessStubs() {
    }

    /** A {@code FlowCodeHost} whose "worker" is a function the harness registers per capability id, run in the harness JVM. */
    static String flowCodeHostSource() {
        return """
                package com.finalexec.npdev.service.pluginipc;
                import com.npdev.generated.trusted.NPDevProcedureContext;
                import java.util.Map;
                import java.util.Set;
                import java.util.concurrent.ConcurrentHashMap;
                import java.util.function.Function;
                public final class FlowCodeHost {
                    /** capability id -> the author's class, as the harness wires it (test-only). */
                    public static final Map<String, Function<NPDevProcedureContext, Map<String, Object>>> CLASSES = new ConcurrentHashMap<>();

                    public FlowCodeOutcome runAction(String capability, FlowContextBridge bridge, Set<String> affectedConcepts) {
                        Function<NPDevProcedureContext, Map<String, Object>> author = CLASSES.get(capability);
                        if (author == null) {
                            throw new IllegalStateException("harness: no author class registered for " + capability);
                        }
                        try {
                            Map<String, Object> output = author.apply((NPDevProcedureContext) bridge);
                            return new FlowCodeOutcome(output == null ? Map.of() : output, null, null);
                        } catch (RuntimeException exception) {
                            String message = exception.getMessage() == null ? "" : exception.getMessage().trim();
                            return new FlowCodeOutcome(null, exception.getClass().getSimpleName() + ": " + message, null);
                        }
                    }
                }
                """;
    }
}
