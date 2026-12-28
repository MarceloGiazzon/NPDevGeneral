package com.npdev.kernel;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public record ExecutionContext(
        String tenantId,
        String actorId,
        Map<String, String> tags,
        Set<String> roles
) {
    private static final String DEFAULT_TENANT_ID = "default";
    private static final String DEFAULT_ACTOR_ID = "anonymous";
    private static final String DEFAULT_ROLE = "USER";

    public ExecutionContext {
        tenantId = normalizeTenantId(tenantId);
        actorId = normalizeOrDefault(actorId, DEFAULT_ACTOR_ID);
        tags = normalizeTags(tags);
        roles = normalizeRoles(roles);
    }

    public static ExecutionContext anonymous() {
        return new ExecutionContext(null, DEFAULT_ACTOR_ID, Map.of(), Set.of(DEFAULT_ROLE));
    }

    private static volatile String noSignInTenant;

    /**
     * An app without sign-in has one tenant. With it set, a caller that names none ({@link #anonymous()}, a null or
     * blank tenant) belongs to it, in and outside a request, so writes and reads agree. Only the tenant changes:
     * actor and roles stay the anonymous ones. Null (the default) keeps the "default" sentinel, which an app with
     * accounts or API keys must have: its data is never an unnamed caller's. The RuntimeHost sets this at boot.
     */
    public static void useNoSignInTenant(String tenantId) {
        String normalized = normalize(tenantId);
        noSignInTenant = normalized == null ? null : normalized.toLowerCase(Locale.ROOT);
    }

    /** The tenant set by {@link #useNoSignInTenant}; null when the app has sign-in. */
    public static String noSignInTenant() {
        return noSignInTenant;
    }

    /** False for {@link #anonymous()} (and any context built with no actor): there is no real user. */
    public boolean hasActor() {
        return !DEFAULT_ACTOR_ID.equals(actorId);
    }

    public static ExecutionContext of(String tenantId, String actorId) {
        return new ExecutionContext(tenantId, actorId, Map.of(), Set.of(DEFAULT_ROLE));
    }

    /**
     * LNCH-12: the principal a background trigger (currently: the cron scheduler) runs a flow
     * under -- goes through the SAME role/permission checks a human actor would (role "ADMIN",
     * broad enough to run any flow a trusted internal job needs), deliberately NOT a bypass like
     * the ControlPanel superuser key. The distinct actorId lets an event/audit trail tell a
     * scheduled run apart from one a real admin triggered by hand.
     *
     * <p>One instance per tenant, so {@link #isSystem(ExecutionContext)} can recognise it by identity
     * without an ever-growing registry.
     */
    public static ExecutionContext system(String tenantId) {
        ExecutionContext candidate = new ExecutionContext(tenantId, "system:scheduler", Map.of("trigger", "schedule"), Set.of("ADMIN"));
        return SCHEDULER_CONTEXTS.computeIfAbsent(candidate.tenantId(), ignored -> candidate);
    }

    /**
     * Pigmentampas friction #37: true for a principal the PLATFORM created -- the cron scheduler
     * ({@link #system(String)}) or model seeding ({@link #seeding(String)}) -- exposed to rules and
     * guards as {@code $user.isSystem}. Decided by instance IDENTITY, never by the
     * {@code system:} actor id: usernames, IdP subjects and trusted-source JWT subjects are not
     * barred from that prefix, so {@code $user.id == 'system:scheduler'} is spoofable and this is
     * not. Any {@code withTag}/{@code withRoles} copy, and a flow resumed after {@code awaitEvent}
     * ({@link #resuming}), is not system (fails closed). Static, not an accessor, so no serializer
     * reports it.
     */
    public static boolean isSystem(ExecutionContext context) {
        return context != null
                && (SCHEDULER_CONTEXTS.get(context.tenantId()) == context || isSeeding(context));
    }

    private static final java.util.concurrent.ConcurrentMap<String, ExecutionContext> SCHEDULER_CONTEXTS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * REG-56: the trust level a flow resumes under after parking on {@code awaitEvent} -- whether
     * the resume is triggered by an unrelated caller publishing the awaited event, by the scheduled
     * sweep, or by the {@code resumeFlow} port method. The flow's own steps (including any
     * capabilityCall) were already authorized once at submission time; resuming to completion is
     * not a new privileged request and must not depend on whatever role the resume TRIGGER happens
     * to hold. Before this existed, three different call sites each got it a different way -- the
     * event-driven path used the PUBLISHER's own context (denying resume when the publisher lacks a
     * capability the flow needs, or over-granting when the publisher happens to be an admin), the
     * scheduled sweep used {@link #of(String, String)} which always defaults role to USER (denying
     * every capability-gated resume permanently, admin-submitted or not), and the public {@code
     * resumeFlow} API used {@link #anonymous()} (defaulting tenant too). Mirrors the ADMIN trust
     * level {@link #system(String)} already grants the cron scheduler (LNCH-12), while keeping the
     * flow's OWN actor for audit traceability instead of a synthetic "system:scheduler" identity.
     */
    public static ExecutionContext resuming(String tenantId, String actorId) {
        return new ExecutionContext(tenantId, actorId, Map.of("trigger", "resume"), Set.of("ADMIN"));
    }

    /**
     * The principal model {@code seeds[]} load under (2026-10-07, Pigmentampas: a seeded Member was
     * denied by its own {@code access.write: "username == $user.id"}). Seed rows are authored in the
     * model by the app's owner, so row/field write rules and {@code $user} lifecycle guards -- which
     * scope what a CALLER may write -- do not apply to them; permissions and invariants still do.
     *
     * <p>The mark is IDENTITY, never a tag: tags are caller-influenced (the JWT resolver copies
     * {@code X-Tag-*} headers into them), so only an instance this factory created reports
     * {@link #isSeeding(ExecutionContext)} -- any {@code withTag}/{@code withRoles} copy loses it (fails closed).
     */
    public static ExecutionContext seeding(String tenantId) {
        ExecutionContext context = new ExecutionContext(tenantId, "system:seed", Map.of("trigger", "seed"), Set.of("ADMIN"));
        SEEDING_CONTEXTS.add(context);
        return context;
    }

    /** Static, not an accessor, so no serializer ever reports it as a property of a context. */
    public static boolean isSeeding(ExecutionContext context) {
        return context != null && SEEDING_CONTEXTS.contains(context);
    }

    private static final Set<ExecutionContext> SEEDING_CONTEXTS =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));

    public ExecutionContext withTag(String key, String value) {
        String normalizedKey = normalize(key);
        if (normalizedKey == null) {
            return this;
        }
        Map<String, String> nextTags = new LinkedHashMap<>(tags);
        nextTags.put(normalizedKey, value == null ? "" : value.trim());
        return new ExecutionContext(tenantId, actorId, nextTags, roles);
    }

    public ExecutionContext withRoles(Set<String> nextRoles) {
        return new ExecutionContext(tenantId, actorId, tags, nextRoles);
    }

    public String correlationId() {
        String direct = tags.get("correlationId");
        if (direct != null && !direct.isBlank()) {
            return direct;
        }
        String dashed = tags.get("correlation-id");
        return dashed == null || dashed.isBlank() ? null : dashed;
    }

    public String idempotencyKey() {
        String direct = tags.get("idempotencyKey");
        if (direct != null && !direct.isBlank()) {
            return direct;
        }
        String dashed = tags.get("idempotency-key");
        return dashed == null || dashed.isBlank() ? null : dashed;
    }

    /**
     * R5.6: the caller's requested locale tag (e.g. "pt-BR"), or null when none was supplied --
     * additive, deliberately NOT a new record component. Nothing upstream of {@code
     * ExecutionContext} carries a user locale today (confirmed: no claim, header, or session field
     * anywhere in the auth-context chain reads one), so this reads the SAME generic {@code tags}
     * map every other cross-cutting signal here already uses ({@link #correlationId()},
     * {@link #idempotencyKey()}) rather than widening this record's canonical constructor -- which
     * every adapter/runtimehost/generator caller across the repo constructs positionally, well
     * outside this class's own module. A caller populates it via {@link #withTag(String, String)}
     * with key {@code "locale"}; the generated {@code RuntimeContextService} is the natural place
     * to do that from an {@code Accept-Language} header or {@code X-Tag-locale} header (the
     * existing "any X-Tag-* header becomes a tag" convention), but wiring that is a RuntimeHost
     * change, not a kernel one -- this method only defines the read side of the contract.
     */
    public String locale() {
        String direct = tags.get("locale");
        if (direct != null && !direct.isBlank()) {
            return direct;
        }
        String capitalized = tags.get("Locale");
        return capitalized == null || capitalized.isBlank() ? null : capitalized;
    }

    public Map<String, String> metadata() {
        return tags;
    }

    public boolean hasRole(String role) {
        String normalizedRole = normalizeRole(role);
        return normalizedRole != null && roles.contains(normalizedRole);
    }

    private static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isBlank() ? null : trimmed;
    }

    private static String normalizeOrDefault(String value, String fallback) {
        String normalized = normalize(value);
        return normalized == null ? fallback : normalized;
    }

    /**
     * REG-25: tenantId is the isolation-bucket key, so it is canonicalized to lowercase (not just
     * trimmed) at this single choke point. Every read and write derives its tenant from an
     * {@link ExecutionContext}, so two casings of the same logical tenant ({@code Acme}/{@code acme})
     * converge to one bucket here -- matching {@code TenantRegistryService}, which already lowercases
     * on insert. The reserved "default" sentinel (REG-24) is unaffected (already lowercase). actorId
     * is deliberately NOT lowercased: actor identities are case-sensitive.
     */
    private static String normalizeTenantId(String tenantId) {
        String normalized = normalize(tenantId);
        if (normalized != null) {
            return normalized.toLowerCase(Locale.ROOT);
        }
        String unnamed = noSignInTenant;
        return unnamed == null ? DEFAULT_TENANT_ID : unnamed;
    }

    private static Map<String, String> normalizeTags(Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return Map.of();
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            String key = entry.getKey().trim();
            if (key.isBlank()) {
                continue;
            }
            String value = entry.getValue() == null ? "" : entry.getValue().trim();
            normalized.put(key, value);
        }
        return Map.copyOf(normalized);
    }

    private static Set<String> normalizeRoles(Set<String> roles) {
        if (roles == null || roles.isEmpty()) {
            return Set.of(DEFAULT_ROLE);
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String role : roles) {
            String normalizedRole = normalizeRole(role);
            if (normalizedRole != null) {
                normalized.add(normalizedRole);
            }
        }
        if (normalized.isEmpty()) {
            normalized.add(DEFAULT_ROLE);
        }
        return Set.copyOf(normalized);
    }

    private static String normalizeRole(String role) {
        String normalized = normalize(role);
        return normalized == null ? null : normalized.toUpperCase(Locale.ROOT);
    }
}
