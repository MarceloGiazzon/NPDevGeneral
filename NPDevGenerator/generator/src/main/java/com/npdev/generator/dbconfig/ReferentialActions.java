package com.npdev.generator.dbconfig;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generator.bonds.BondModelSupport;
import com.npdev.generator.bonds.BondModelSupport.Bond;
import com.npdev.generator.bonds.BondModelSupport.Cardinality;
import com.npdev.kernel.storage.sql.SqlDialect;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What each foreign key of an app does when the record it points at is deleted or its natural key changes,
 * on the engine the app is generated for.
 *
 * <p>An engine may refuse to create a table set whose actions reach one table twice
 * ({@link SqlDialect#allowsOneReferentialPathPerTable()}, SQL Server error 1785). There, an action that
 * would be the second path is left out: the record is then refused instead of changed, so nothing is lost
 * and nothing dangles. Each one is reported in {@link #notes()}.
 *
 * <p>The rule, measured on SQL Server 2022: starting from any table, a delete follows {@code CASCADE} keys and
 * also touches the tables whose {@code SET NULL} key points at a deleted one; a key change follows
 * {@code ON UPDATE CASCADE} keys. Within one of the two, no table may be reached twice, the first one included.
 */
final class ReferentialActions {

    private static final String CASCADE = "CASCADE";
    private static final String SET_NULL = "SET NULL";
    private static final String RESTRICT = "RESTRICT";

    private record Edge(String parent, String child, boolean follows) {
    }

    private final SqlDialect dialect;
    private final Map<String, String> clauses = new LinkedHashMap<>();
    private final List<String> notes = new ArrayList<>();
    private final List<Edge> deletes = new ArrayList<>();
    private final List<Edge> updates = new ArrayList<>();

    private ReferentialActions(SqlDialect dialect) {
        this.dialect = dialect;
    }

    static ReferentialActions plan(CompiledModel model, DatabaseEngine engine) {
        ReferentialActions plan = new ReferentialActions(engine.dialect());
        List<Bond> bonds = BondModelSupport.allBonds(model);
        // A junction row belongs to its source record, so that action is placed first. Then the deletes the
        // author asked to cascade, then the ones that empty a field.
        for (Bond bond : bonds) {
            if (bond.cardinality() == Cardinality.MANY_TO_MANY) {
                plan.add(sourceKey(bond), bond.sourceTable(), bond.junctionTable(), CASCADE, false,
                        "the members of " + label(bond));
            }
        }
        for (String wanted : List.of(CASCADE, SET_NULL, RESTRICT)) {
            for (Bond bond : bonds) {
                String onDelete = onDelete(bond);
                if (!wanted.equals(onDelete)) {
                    continue;
                }
                boolean junction = bond.cardinality() == Cardinality.MANY_TO_MANY;
                plan.add(targetKey(bond), bond.targetTable(), junction ? bond.junctionTable() : bond.sourceTable(),
                        onDelete, bond.naturalKeyAnchor(), label(bond));
            }
        }
        return plan;
    }

    /** {@code [ON UPDATE CASCADE] ON DELETE <action>} for the junction table's key to the record that owns the set. */
    String junctionSourceClause(Bond bond) {
        return clauses.get(sourceKey(bond));
    }

    /** {@code [ON UPDATE CASCADE] ON DELETE <action>} for the key to the record a relation points at. */
    String clause(Bond bond) {
        return clauses.get(targetKey(bond));
    }

    /** One line per action the engine cannot take, in the words of the model. */
    List<String> notes() {
        return List.copyOf(notes);
    }

    private void add(String key, String parent, String child, String onDelete, boolean onUpdateCascade, String label) {
        String delete = onDelete;
        if (!RESTRICT.equals(delete) && !place(deletes, new Edge(parent, child, CASCADE.equals(delete)))) {
            delete = RESTRICT;
            notes.add(label + ": " + dialect.name() + " cannot take onDelete '"
                    + (CASCADE.equals(onDelete) ? "cascade" : "nullify") + "' here (a second path to the same table), "
                    + "so deleting a record still in use through it is refused");
        }
        boolean update = onUpdateCascade;
        if (update && !place(updates, new Edge(parent, child, true))) {
            update = false;
            notes.add(label + ": " + dialect.name() + " cannot carry a changed key here (a second path to the same "
                    + "table), so changing the key of a record in use through it is refused");
        }
        clauses.put(key, (update ? " ON UPDATE CASCADE" : "") + " ON DELETE "
                + (RESTRICT.equals(delete) ? dialect.restrictReferentialAction() : delete));
    }

    /** Adds the edge unless the engine would then reach one table twice; says whether it was added. */
    private boolean place(List<Edge> edges, Edge edge) {
        edges.add(edge);
        if (!dialect.allowsOneReferentialPathPerTable()) {
            return true;
        }
        for (Edge start : edges) {
            List<String> reached = new ArrayList<>(List.of(start.parent()));
            if (!eachReachedOnce(edges, start.parent(), reached)) {
                edges.remove(edges.size() - 1);
                return false;
            }
        }
        return true;
    }

    private static boolean eachReachedOnce(List<Edge> edges, String from, List<String> reached) {
        for (Edge edge : edges) {
            if (!edge.parent().equals(from)) {
                continue;
            }
            if (reached.contains(edge.child())) {
                return false;
            }
            reached.add(edge.child());
            if (edge.follows() && !eachReachedOnce(edges, edge.child(), reached)) {
                return false;
            }
        }
        return true;
    }

    /**
     * A key that carries the tenant cannot be emptied: the action would empty {@code tenant_id} too, which no
     * record may lack. Two engines refuse to create it and the others fail at the delete, so it restricts.
     */
    private static String onDelete(Bond bond) {
        String declared = bond.onDeleteSql();
        return SET_NULL.equals(declared) && bond.naturalKeyAnchor() ? RESTRICT : declared;
    }

    private static String sourceKey(Bond bond) {
        return bond.junctionTable() + "#source";
    }

    private static String targetKey(Bond bond) {
        return bond.sourceTable() + "#" + bond.sourceColumn();
    }

    private static String label(Bond bond) {
        return bond.sourceConcept().getName() + "." + bond.sourceField().getName();
    }
}
