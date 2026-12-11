package com.npdev.generated.trusted;

import java.util.List;
import java.util.Map;

/**
 * Test fixture: the SAME shape the generator emits for every app ({@code TrustedActionSupportTemplates.procedureContextSource}).
 * Lives in the package a real flow's author source is generated into, because the flow-code loader only lets that package
 * through. Never shipped: runtimehost-core's tests are not part of an assembled app.
 */
public interface NPDevProcedureContext {
    String tenantId();

    String actorId();

    List<Map<String, Object>> saveMany(String concept, List<Map<String, Object>> records);
}
