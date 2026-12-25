package com.npdev.runtime.support.crud.bonds;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Many-to-many bond membership for an app whose business rows live only in the ConceptGateway's
 * in-memory store ({@code npdev.storage.mode=in-memory}).
 *
 * <p>A JDBC engine persists a many-to-many bond in a junction table that the generated V1/R__
 * migration creates. An in-memory engine has no business schema at all -- the generator emits only
 * {@code in-memory-logical-stores.json}, the host's datasource is either absent or an empty sandbox --
 * so there is no junction table to write to, and a membership write used to die with
 * {@code Table "<source>_<field>" not found} (HTTP 500), or with "JDBC DataSource is required" when
 * there was no datasource at all. The membership therefore lives here, in process memory, with the
 * same lifetime as every in-memory row: gone on restart.
 *
 * <p>Keyed by tenant first: the in-memory ConceptStore is tenant-keyed, and this store must not let
 * tenant B read or overwrite tenant A's set for a record that happens to share an id string.
 * Targets are identified by their string form (the JDBC path compares the column as text
 * the same way), kept in insertion order, and handed back sorted by that string so a read is
 * deterministic.
 */
public final class InMemoryBondMemberships {

    private final Map<String, Map<String, Object>> membersByKey = new HashMap<>();

    /** The members of one source record's bond, sorted, as the (already normalized) values stored. */
    public synchronized List<Object> list(String tenant, String junctionTable, Object sourceId) {
        Map<String, Object> members = membersByKey.get(key(tenant, junctionTable, sourceId));
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        List<Object> sorted = new ArrayList<>(members.values());
        sorted.sort(Comparator.comparing(String::valueOf));
        return List.copyOf(sorted);
    }

    /** Adds one member; adding one already present is a no-op (a set, as the junction primary key makes it). */
    public synchronized void add(String tenant, String junctionTable, Object sourceId, Object target) {
        membersByKey.computeIfAbsent(key(tenant, junctionTable, sourceId), ignored -> new LinkedHashMap<>())
                .putIfAbsent(String.valueOf(target), target);
    }

    public synchronized void remove(String tenant, String junctionTable, Object sourceId, Object target) {
        String key = key(tenant, junctionTable, sourceId);
        Map<String, Object> members = membersByKey.get(key);
        if (members == null) {
            return;
        }
        members.remove(String.valueOf(target));
        if (members.isEmpty()) {
            membersByKey.remove(key);
        }
    }

    /** Replaces the whole set at once; an empty or null collection clears it. */
    public synchronized void replace(String tenant, String junctionTable, Object sourceId, Collection<?> targets) {
        String key = key(tenant, junctionTable, sourceId);
        if (targets == null || targets.isEmpty()) {
            membersByKey.remove(key);
            return;
        }
        Map<String, Object> replacement = new LinkedHashMap<>();
        for (Object target : targets) {
            replacement.putIfAbsent(String.valueOf(target), target);
        }
        membersByKey.put(key, replacement);
    }

    /** REG-373: the source row is gone -- the JDBC junction's source FK is ON DELETE CASCADE, so its whole set goes with it. */
    public synchronized void removeSource(String tenant, String junctionTable, Object sourceId) {
        membersByKey.remove(key(tenant, junctionTable, sourceId));
    }

    /** REG-373: whether any source row of this junction (in this tenant) holds {@code target} as a member. */
    public synchronized boolean hasMember(String tenant, String junctionTable, Object target) {
        String prefix = prefix(tenant, junctionTable);
        String member = String.valueOf(target);
        for (Map.Entry<String, Map<String, Object>> entry : membersByKey.entrySet()) {
            if (entry.getKey().startsWith(prefix) && entry.getValue().containsKey(member)) {
                return true;
            }
        }
        return false;
    }

    /** The source records of this junction (in this tenant) that hold {@code target}, as their ids' text. */
    public synchronized List<String> sourcesHolding(String tenant, String junctionTable, Object target) {
        String prefix = prefix(tenant, junctionTable);
        String member = String.valueOf(target);
        return membersByKey.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix) && entry.getValue().containsKey(member))
                .map(entry -> entry.getKey().substring(prefix.length()))
                .toList();
    }

    /** REG-373: the target row is gone under a cascade/nullify bond -- drop it from every set of this junction (in this tenant). */
    public synchronized void removeMemberEverywhere(String tenant, String junctionTable, Object target) {
        String prefix = prefix(tenant, junctionTable);
        String member = String.valueOf(target);
        membersByKey.entrySet().removeIf(entry -> {
            if (!entry.getKey().startsWith(prefix)) {
                return false;
            }
            entry.getValue().remove(member);
            return entry.getValue().isEmpty();
        });
    }

    private static String prefix(String tenant, String junctionTable) {
        return tenant + '\u0000' + junctionTable + '\u0000';
    }

    private static String key(String tenant, String junctionTable, Object sourceId) {
        return tenant + '\u0000' + junctionTable + '\u0000' + sourceId;
    }
}
