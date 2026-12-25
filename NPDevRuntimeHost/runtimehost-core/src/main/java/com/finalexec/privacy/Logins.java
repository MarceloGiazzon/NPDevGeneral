package com.finalexec.privacy;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.kernel.ports.ConceptStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The person's logins in the built-in identity pack: which they are, and how one is taken away. */
final class Logins {

    /** Rows that exist only to let a login in, with the field that names their owner. */
    private static final List<String> OWNED_BY_USER = List.of(
            "UserRole", "Credential", "PasswordResetToken", "UserMfa", "ExternalIdentity", "UserSession");

    record Candidate(PrivacyPlanner.Reached user, String linkedBy, boolean ticked, String refusal) {
        String id() {
            return user.record().id();
        }

        String username() {
            return PrivacyPlanner.text(user.record().data().get("username"));
        }
    }

    private final PrivacyModel model;
    private final PrivacyPlanner planner;
    private final CompiledConcept users;

    Logins(PrivacyModel model, PrivacyPlanner planner) {
        this.model = model;
        this.planner = planner;
        this.users = model.builtIn("User");
    }

    /**
     * The logins that are (or may be) this person's: a reached user record is theirs, the one the picked
     * record points at is proposed ticked, and one that only shares an e-mail address is proposed unticked.
     */
    List<Candidate> candidates(PrivacyPlanner.Reached picked, Map<String, PrivacyPlanner.Reached> reached,
                               String actorId) {
        if (users == null) {
            return List.of();
        }
        Map<String, PrivacyPlanner.Reached> found = new LinkedHashMap<>();
        Map<String, String> linkedBy = new LinkedHashMap<>();
        for (PrivacyPlanner.Reached row : reached.values()) {
            if (row.concept().getName().equals(users.getName())) {
                found.put(row.record().id(), row);
                linkedBy.put(row.record().id(), "record");
            }
        }
        CompiledField reference = PrivacyModel.personalReference(picked.concept());
        if (reference != null && PrivacyModel.pointsAt(reference, users)) {
            String via = PrivacyModel.viaField(reference);
            String wanted = PrivacyPlanner.text(picked.record().data().get(reference.getName()));
            for (PrivacyPlanner.Reached row : planner.rows(users)) {
                Object anchor = via == null ? row.record().id() : row.record().data().get(via);
                if (wanted != null && wanted.equals(PrivacyPlanner.text(anchor))) {
                    found.putIfAbsent(row.record().id(), row);
                    linkedBy.putIfAbsent(row.record().id(), "reference");
                }
            }
        }
        Set<String> addresses = addresses(reached);
        for (PrivacyPlanner.Reached row : planner.rows(users)) {
            if (matches(addresses, row, "email") || matches(addresses, row, "username")) {
                found.putIfAbsent(row.record().id(), row);
                linkedBy.putIfAbsent(row.record().id(), "email");
            }
        }
        Set<String> admins = activeAdmins();
        List<Candidate> out = new ArrayList<>();
        found.forEach((id, row) -> {
            String username = PrivacyPlanner.text(row.record().data().get("username"));
            String refusal = username != null && username.equalsIgnoreCase(actorId) ? "ownLogin"
                    : admins.contains(id) && admins.size() == 1 ? "lastAdmin" : null;
            out.add(new Candidate(row, linkedBy.get(id), !"email".equals(linkedBy.get(id)) && refusal == null,
                    refusal));
        });
        return out;
    }

    private static boolean matches(Set<String> addresses, PrivacyPlanner.Reached row, String field) {
        String value = PrivacyPlanner.text(row.record().data().get(field));
        return value != null && addresses.contains(value.toLowerCase(Locale.ROOT));
    }

    private static Set<String> addresses(Map<String, PrivacyPlanner.Reached> reached) {
        Set<String> addresses = new LinkedHashSet<>();
        for (PrivacyPlanner.Reached row : reached.values()) {
            for (CompiledField field : PrivacyModel.personalValues(row.concept())) {
                String value = PrivacyPlanner.text(row.record().data().get(field.getName()));
                if (value != null && value.indexOf('@') > 0) {
                    addresses.add(value.toLowerCase(Locale.ROOT));
                }
            }
        }
        return addresses;
    }

    /** Ids of the active users holding the ADMIN role. */
    Set<String> activeAdmins() {
        CompiledConcept roles = model.builtIn("Role");
        CompiledConcept userRoles = model.builtIn("UserRole");
        if (users == null || roles == null || userRoles == null) {
            return Set.of();
        }
        Set<String> adminRoles = new LinkedHashSet<>();
        for (PrivacyPlanner.Reached role : planner.rows(roles)) {
            if (role.live() && "ADMIN".equalsIgnoreCase(PrivacyPlanner.text(role.record().data().get("name")))) {
                adminRoles.add(role.record().id());
            }
        }
        Set<String> admins = new LinkedHashSet<>();
        for (PrivacyPlanner.Reached grant : planner.rows(userRoles)) {
            if (grant.live() && adminRoles.contains(PrivacyPlanner.text(grant.record().data().get("roleId")))) {
                admins.add(PrivacyPlanner.text(grant.record().data().get("userId")));
            }
        }
        Set<String> active = new LinkedHashSet<>();
        for (PrivacyPlanner.Reached user : planner.rows(users)) {
            if (user.live() && admins.contains(user.record().id())
                    && !"false".equals(String.valueOf(user.record().data().get("active")))) {
                active.add(user.record().id());
            }
        }
        return active;
    }

    /** The rows that belong to one login: role grants, password, second factor, links, sessions, own settings. */
    List<PrivacyPlanner.Reached> belongings(Candidate login) {
        String userId = login.id();
        String username = login.username();
        List<PrivacyPlanner.Reached> out = new ArrayList<>();
        for (CompiledConcept concept : model.concepts()) {
            if (PrivacyModel.isPack(concept, "workspace") && PrivacyModel.simpleName(concept).equals("PropertyValue")) {
                for (PrivacyPlanner.Reached row : planner.rows(concept)) {
                    String scope = PrivacyPlanner.text(row.record().data().get("scopeType"));
                    String owner = PrivacyPlanner.text(row.record().data().get("scopeId"));
                    if (scope != null && scope.toLowerCase(Locale.ROOT).contains("user")
                            && (userId.equals(owner) || (username != null && username.equals(owner)))) {
                        out.add(row);
                    }
                }
            }
        }
        for (String name : OWNED_BY_USER) {
            CompiledConcept concept = model.builtIn(name);
            if (concept == null) {
                continue;
            }
            for (PrivacyPlanner.Reached row : planner.rows(concept)) {
                if (userId.equals(PrivacyPlanner.text(row.record().data().get("userId")))) {
                    out.add(row);
                }
            }
        }
        CompiledConcept permissions = model.builtIn("UserRolePermission");
        if (permissions != null) {
            Set<String> grants = new LinkedHashSet<>();
            out.forEach(row -> grants.add(row.record().id()));
            // permissions first: they point at the grants deleted after them
            out.addAll(0, planner.rows(permissions).stream()
                    .filter(row -> grants.contains(PrivacyPlanner.text(row.record().data().get("userRoleId"))))
                    .toList());
        }
        return out;
    }

    /** Deletes what let the login in and leaves the user row switched off, its old tokens refused. */
    void remove(ConceptStore store, String tenantId, Candidate login) {
        for (PrivacyPlanner.Reached row : belongings(login)) {
            // a concept with soft delete keeps the row: its personal values go first
            Map<String, Object> cleared = new LinkedHashMap<>();
            for (CompiledField field : PrivacyModel.personalValues(row.concept())) {
                if (row.concept().isSoftDelete() && row.record().data().get(field.getName()) != null) {
                    cleared.put(field.getName(), field.isRequired() ? Scrubber.REMOVED : null);
                }
            }
            if (!cleared.isEmpty()) {
                store.overwriteFields(tenantId, row.concept().getName(), row.record().id(), cleared);
            }
            if (row.live()) {
                store.deleteById(tenantId, row.concept().getName(), row.record().id());
            }
        }
        if (PrivacyModel.field(users, "active") == null) {
            return;
        }
        if (!"false".equals(String.valueOf(login.user().record().data().get("active")))) {
            Map<String, Object> off = new LinkedHashMap<>();
            off.put("active", false);
            if (PrivacyModel.field(users, "tokenVersion") != null) {
                Object version = login.user().record().data().get("tokenVersion");
                off.put("tokenVersion", (version instanceof Number number ? number.intValue() : 0) + 1);
            }
            store.overwriteFields(tenantId, users.getName(), login.id(), off);
        }
    }
}
