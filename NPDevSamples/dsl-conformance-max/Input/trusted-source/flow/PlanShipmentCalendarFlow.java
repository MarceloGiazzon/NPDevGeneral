import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Writes ten weeks of planned shipments for two warehouses. Each row's id is derived from its warehouse and day,
 * so a second run overwrites the first run's rows instead of adding more.
 */
public final class PlanShipmentCalendarFlow {

    public Map<String, Object> execute(NPDevProcedureContext ctx) {
        String[] warehouses = {"north", "south"};
        LocalDate firstMonday = LocalDate.of(2026, 3, 2);
        List<Map<String, Object>> plan = new ArrayList<>();
        for (int week = 0; week < 10; week++) {
            for (int index = 0; index < warehouses.length; index++) {
                String warehouse = warehouses[index];
                LocalDate day = firstMonday.plusWeeks(week).plusDays(index);
                String key = "planned-shipment:" + warehouse + ":" + day;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString());
                row.put("warehouseId", warehouse);
                row.put("shippedAt", day.toString());
                row.put("unitsShipped", Integer.valueOf(40 + 5 * week + 20 * index));
                plan.add(row);
            }
        }
        ctx.saveMany("WidgetShipmentEvent", plan);
        return Map.of("plannedCount", Integer.valueOf(plan.size()), "plannedBy", ctx.actorId());
    }
}
