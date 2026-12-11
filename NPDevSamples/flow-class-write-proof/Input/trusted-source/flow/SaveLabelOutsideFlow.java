import java.util.List;
import java.util.Map;

/**
 * G8 (REG-385) negative control: the same write as SaveLabelFlow, but the FLOW that runs this class declares another concept in its
 * metadata "affectedConcepts", so the host refuses the save before the concept gateway is even asked.
 */
public final class SaveLabelOutsideFlow {

    public Map<String, Object> execute(NPDevProcedureContext ctx) {
        List<Map<String, Object>> saved = ctx.saveMany("Label", List.of(Map.of(
                "id", "00000000-0000-0000-0000-0000000000a1",
                "text", "written by a flow class outside its declared concepts as " + ctx.actorId())));
        return Map.of("savedCount", saved.size(), "actorId", ctx.actorId(), "tenantId", ctx.tenantId());
    }
}
