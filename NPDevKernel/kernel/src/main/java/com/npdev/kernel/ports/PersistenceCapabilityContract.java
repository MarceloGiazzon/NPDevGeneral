package com.npdev.kernel.ports;

public interface PersistenceCapabilityContract {
    /**
     * REG-264: key the kernel stamps into the entity of a flow {@code updateConcept} step's
     * {@code save} (value {@link #WRITE_MODE_UPDATE}). {@code save} alone cannot tell an update from a
     * create -- both are an upsert -- so without it an update of an id that does not exist silently
     * created the row where the REST PUT answers 404. An adapter that sees it must refuse a save whose
     * row is absent and must strip the key before persisting; adapters ignore the absence of it.
     */
    String WRITE_MODE_KEY = "__npdevWriteMode";
    String WRITE_MODE_UPDATE = "update";

    /**
     * The value of {@link #WRITE_MODE_KEY} for a {@code createConcept} step with {@code ifExists: "skip"}: a save that may
     * only add a row. An adapter that sees it must never write over a row that already has the id, a soft-deleted one
     * included; it refuses with a message that says "unique constraint", which the step turns into a skip. The access check
     * of such a step relies on this and judges the payload alone.
     */
    String WRITE_MODE_INSERT = "insert";

    /**
     * REG-337: key the kernel stamps into the entity of a flow's {@code save}, naming the flow's
     * authenticated acting user (the runtime-owned {@code actorId} of the flow state -- never a value
     * from the step's own payload, which the kernel strips first). The adapter's create-time defaulting
     * pass needs it to resolve a {@code $user.id} {@code defaultExpression}, so a record a flow creates
     * is owned by the person who started the flow exactly as a REST create is. An adapter that sees it
     * must strip it before persisting; adapters ignore the absence of it (no actor = anonymous).
     */
    String ACTOR_KEY = "__npdevActorId";

    /**
     * The id of the row a {@code save} of {@code record} writes: {@code id}, else {@code <concept>Id}. Null when it names
     * none (missing or blank), and the adapter then mints one. The access check of a flow's write
     * ({@code DefaultConceptGateway#authorizeFlowWrite}) and every adapter read the id here, so the row judged is the row
     * written.
     */
    static Object writtenRowId(Object concept, java.util.Map<String, Object> record) {
        Object id = record.get("id");
        String name = concept == null ? "" : String.valueOf(concept).trim();
        if (id == null && !name.isEmpty() && !"default".equalsIgnoreCase(name)) {
            id = record.get(name.substring(0, 1).toLowerCase(java.util.Locale.ROOT) + name.substring(1) + "Id");
        }
        return id == null || String.valueOf(id).isBlank() ? null : id;
    }

    Object save(Object entity);

    Object findById(Object concept, Object id);

    Object query(Object concept, Object criteria);

    Object delete(Object concept, Object id);

    Object exists(Object concept, Object field, Object value);

    Object unique(Object concept, Object field, Object value);
}

