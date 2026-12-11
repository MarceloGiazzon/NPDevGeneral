package com.finalexec.npdev.service.pluginipc;

import java.util.List;
import java.util.Map;

/**
 * Rung 4 / S3.3: what the HOST can do on behalf of a sandboxed flow -- the host-side twin of the generated
 * {@code NPDevProcedureContext}. Deliberately a neutral interface in runtimehost-core (which cannot see generated code):
 * the generated {@code AdapterProcedureContext}, the real implementation over the kernel's concept gateway, implements it
 * too, so the callback handler never grows a third copy of the save logic (S3.4 wires that).
 *
 * <p>Every method is something the host already does for in-process flow code. The sandboxed child gets no other way to
 * reach data.</p>
 */
public interface FlowContextBridge {

    String tenantId();

    String actorId();

    /** Saves each record, returning the rows as stored. Not atomic: records saved before a failure stay saved. */
    List<Map<String, Object>> saveMany(String concept, List<Map<String, Object>> records);
}
