import java.util.List;
import java.util.Map;

/** Rung 4 S5 proof: writes one Label through the context; the concept's write rule judges the CALLER's roles. */
public final class SaveLabelFlow {

    public Map<String, Object> execute(NPDevProcedureContext ctx) {
        List<Map<String, Object>> saved = ctx.saveMany("Label", List.of(Map.of(
                "id", "00000000-0000-0000-0000-0000000000a1",
                "text", "written by a flow class as " + ctx.actorId())));
        return Map.of("savedCount", saved.size(), "actorId", ctx.actorId(), "tenantId", ctx.tenantId());
    }
}
