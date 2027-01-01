package com.finalexec.auth;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.concepts.ConceptAggregateRequest;
import com.npdev.kernel.concepts.ConceptAggregateResult;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptGatewayTraceRecord;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptListSlice;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQueryRequest;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.ports.AuditLogStore;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * What the generic record surface may not do, wrapped around the app's one {@link ConceptGateway} so that every
 * route (generated CRUD, paged list, export, batch, search, import, flows) is covered at once. The platform
 * operator (SUPERUSER) and the platform's own system work (schedulers, model seeds) pass.
 *
 * <ul>
 *   <li>A {@code system} concept (password hashes, reset tokens, two-step secrets, sign-in sessions) has no
 *       generic surface: nobody else reads or writes it through the gateway. The platform keeps those rows itself,
 *       over JDBC.</li>
 *   <li>REG-389, only with {@code npdev.auth.mode=jwt}: the identity pack's rows are changed by the screens that
 *       enforce the identity rules (the Users screen keeps one administrator, never grants SUPERUSER and audits
 *       every change), not by the record API, which knows none of those rules. Reads stay open. Without sign-in
 *       there is no Users screen, and the record API is how such an app keeps its people.</li>
 * </ul>
 */
public final class IdentityRowGuardConceptGateway implements ConceptGateway {

    public static final String MANAGED_CODE = "IDENTITY_ROWS_ARE_MANAGED";
    public static final String SYSTEM_CODE = "SYSTEM_CONCEPT";
    private static final String PACK_ID = "identity";

    private final ConceptGateway delegate;
    private final Supplier<CompiledModel> model;
    private final AuditLogStore auditLogStore;
    private final boolean guardIdentityWrites;
    /** The app's own flow and procedure steps: a system concept is refused whoever they run as. */
    private final boolean modelSteps;

    public IdentityRowGuardConceptGateway(ConceptGateway delegate, Supplier<CompiledModel> model,
                                          AuditLogStore auditLogStore, boolean guardIdentityWrites) {
        this(delegate, model, auditLogStore, guardIdentityWrites, false);
    }

    private IdentityRowGuardConceptGateway(ConceptGateway delegate, Supplier<CompiledModel> model,
                                           AuditLogStore auditLogStore, boolean guardIdentityWrites,
                                           boolean modelSteps) {
        this.delegate = delegate;
        this.model = model;
        this.auditLogStore = auditLogStore;
        this.guardIdentityWrites = guardIdentityWrites;
        this.modelSteps = modelSteps;
    }

    /**
     * For the steps of the app's own flows and procedures. Model code (a pack's included) never reads or writes a
     * {@code system} concept -- password hashes, reset tokens, two-step secrets, sessions -- not even in a flow that
     * runs as the system: the raw persistence call already refuses them to every flow
     * ({@link SystemConceptCapabilityGuard}), and the concept steps now agree.
     */
    public static ConceptGateway forModelSteps(ConceptGateway gateway) {
        return gateway instanceof IdentityRowGuardConceptGateway guard
                ? new IdentityRowGuardConceptGateway(
                        guard.delegate, guard.model, guard.auditLogStore, guard.guardIdentityWrites, true)
                : gateway;
    }

    /**
     * The gateway without this guard, for content the app itself ships (its seed files). Never for data that came
     * from a request.
     */
    public static ConceptGateway unguarded(ConceptGateway gateway) {
        return gateway instanceof IdentityRowGuardConceptGateway guard ? guard.delegate : gateway;
    }

    @Override
    public Optional<ConceptRecord> read(ConceptReadRequest request, ExecutionContext context) {
        refuseRead(request.conceptName(), context);
        return delegate.read(request, context);
    }

    @Override
    public Optional<ConceptRecord> readForLabel(ConceptReadRequest request, ExecutionContext context) {
        refuseRead(request.conceptName(), context);
        return delegate.readForLabel(request, context);
    }

    @Override
    public List<ConceptRecord> list(ConceptListRequest request, ExecutionContext context) {
        refuseRead(request.conceptName(), context);
        return delegate.list(request, context);
    }

    @Override
    public ConceptPage query(ConceptQueryRequest request, ExecutionContext context) {
        refuseRead(request.conceptName(), context);
        return delegate.query(request, context);
    }

    @Override
    public ConceptListSlice<ConceptRecord> listCapped(ConceptListRequest request, ExecutionContext context,
                                                      int maxRows) {
        refuseRead(request.conceptName(), context);
        return delegate.listCapped(request, context, maxRows);
    }

    @Override
    public ConceptAggregateResult aggregate(ConceptAggregateRequest request, ExecutionContext context) {
        refuseRead(request.conceptName(), context);
        return delegate.aggregate(request, context);
    }

    @Override
    public ConceptListSlice<ConceptRecord> listDeleted(ConceptListRequest request, ExecutionContext context,
                                                       int maxRows) {
        refuseRead(request.conceptName(), context);
        return delegate.listDeleted(request, context, maxRows);
    }

    @Override
    public boolean canDelete(ConceptReadRequest request, ExecutionContext context) {
        refuseRead(request.conceptName(), context);
        // The delete below would be refused, so the hint says so and the screen offers no Delete.
        return !changedElsewhere(concept(request.conceptName()), context) && delegate.canDelete(request, context);
    }

    @Override
    public boolean canRead(ConceptReadRequest request, ExecutionContext context) {
        refuseRead(request.conceptName(), context);
        return delegate.canRead(request, context);
    }

    @Override
    public boolean canUpdate(ConceptReadRequest request, ExecutionContext context) {
        refuseRead(request.conceptName(), context);
        return !changedElsewhere(concept(request.conceptName()), context) && delegate.canUpdate(request, context);
    }

    @Override
    public Map<String, RowRights> rowRights(
            String conceptName, List<String> ids, String tenantId, ExecutionContext context) {
        refuseRead(conceptName, context);
        Map<String, RowRights> answers = delegate.rowRights(conceptName, ids, tenantId, context);
        if (!changedElsewhere(concept(conceptName), context)) {
            return answers;
        }
        Map<String, RowRights> refused = new java.util.LinkedHashMap<>();
        answers.keySet().forEach(id -> refused.put(id, new RowRights(false, false)));
        return refused;
    }

    @Override
    public ConceptRecord save(ConceptWriteRequest request, ExecutionContext context) {
        refuseWrite(request.conceptName(), context);
        return delegate.save(request, context);
    }

    @Override
    public void authorizeWrite(ConceptReadRequest request, ExecutionContext context) {
        refuseWrite(request.conceptName(), context);
        delegate.authorizeWrite(request, context);
    }

    @Override
    public void authorizeCreate(ConceptWriteRequest request, ExecutionContext context) {
        refuseWrite(request.conceptName(), context);
        delegate.authorizeCreate(request, context);
    }

    @Override
    public void authorizeFlowWrite(String conceptName, String id, Map<String, Object> data, boolean update,
                                   ExecutionContext context) {
        refuseWrite(conceptName, context);
        delegate.authorizeFlowWrite(conceptName, id, data, update, context);
    }

    @Override
    public void authorizeFlowInsert(String conceptName, Map<String, Object> data, ExecutionContext context) {
        refuseWrite(conceptName, context);
        delegate.authorizeFlowInsert(conceptName, data, context);
    }

    /** Writes nothing; {@link #authorizeFlowWrite} has already refused an identity row. */
    @Override
    public Optional<com.npdev.kernel.concepts.FlowWritePreview> previewFlowWrite(
            String conceptName, Map<String, Object> data, boolean update, String tenantId, ExecutionContext actor,
            ExecutionContext guardActor) {
        return delegate.previewFlowWrite(conceptName, data, update, tenantId, actor, guardActor);
    }

    @Override
    public void delete(ConceptReadRequest request, ExecutionContext context) {
        refuseWrite(request.conceptName(), context);
        delegate.delete(request, context);
    }

    @Override
    public boolean restore(ConceptReadRequest request, ExecutionContext context) {
        refuseWrite(request.conceptName(), context);
        return delegate.restore(request, context);
    }

    @Override
    public <T> T runAtomically(Supplier<T> work) {
        return delegate.runAtomically(work);
    }

    @Override
    public <T> T runSerialized(String conceptName, String tenantId, Supplier<T> work) {
        return delegate.runSerialized(conceptName, tenantId, work);
    }

    @Override
    public List<ConceptGatewayTraceRecord> explain() {
        return delegate.explain();
    }

    private void refuseRead(String conceptName, ExecutionContext context) {
        CompiledConcept concept = concept(conceptName);
        if (concept != null && concept.isSystem() && (modelSteps || !isOperatorOrPlatform(context))) {
            refuse("system_concept.read", SYSTEM_CODE, concept,
                    "These records are kept by the platform and are not available through the record API", context);
        }
    }

    private void refuseWrite(String conceptName, ExecutionContext context) {
        CompiledConcept concept = concept(conceptName);
        if (concept == null) {
            return;
        }
        if (concept.isSystem() && (modelSteps || !isOperatorOrPlatform(context))) {
            refuse("system_concept.write", SYSTEM_CODE, concept,
                    "These records are kept by the platform and are not available through the record API", context);
        }
        if (changedElsewhere(concept, context)) {
            refuse("identity_row.write", MANAGED_CODE, concept,
                    "Users and roles are changed on the Users screen, not through the record API", context);
        }
    }

    /** An identity row this caller changes on the Users screen, never here. */
    private boolean changedElsewhere(CompiledConcept concept, ExecutionContext context) {
        return guardIdentityWrites && concept != null && isIdentityConcept(concept) && !isOperatorOrPlatform(context);
    }

    private void refuse(String action, String code, CompiledConcept concept, String message,
                        ExecutionContext context) {
        if (context != null && auditLogStore != null) {
            auditLogStore.append(AuditRecord.create(context.tenantId(), context.actorId(), context.roles(),
                    action, "concept", concept.getName(), "DENY", code, Map.of(), Map.of()));
        }
        throw new ConceptGatewayAccessDeniedException(code, message + " (" + concept.getName() + ").");
    }

    private static boolean isOperatorOrPlatform(ExecutionContext context) {
        return context != null && (ExecutionContext.isSystem(context) || context.hasRole("SUPERUSER"));
    }

    /**
     * REG-389 follow-up: also used by {@link SystemConceptCapabilityGuard} (same package), which judges a flow's
     * raw persistence-capability write against this SAME rule -- that call reaches the database directly and
     * never passes through this gateway at all, so without it a flow whose concept/entity come from the request
     * could write {@code identity::User}/{@code identity::Role}/{@code identity::UserRole} with no check,
     * proved live: an ordinary signed-in user inserted its own {@code identity::UserRole} row and signed back in
     * with the granted role.
     */
    static boolean isIdentityConcept(CompiledConcept concept) {
        return concept.getName().startsWith(PACK_ID + "::")
                || (concept.getOrigin() != null && PACK_ID.equals(concept.getOrigin().packId()));
    }

    /** Matched the way the store resolves a name: ignoring case and surrounding space. */
    private CompiledConcept concept(String conceptName) {
        CompiledModel compiled = model.get();
        if (conceptName == null || compiled == null) {
            return null;
        }
        String wanted = conceptName.trim();
        for (CompiledConcept candidate : compiled.getConcepts()) {
            if (candidate.getName().equalsIgnoreCase(wanted)) {
                return candidate;
            }
        }
        return null;
    }
}
