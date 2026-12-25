package com.finalexec.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.npdev.dsl.v1.compiled.CompiledCapability;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.TenantScope;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A flow's persistence call goes to the database without passing the record-surface guard, so a flow that takes its
 * concept from the request could read password hashes. System concepts and platform tables are refused here.
 */
class SystemConceptCapabilityGuardTest {

    private static final String CREDENTIAL = "identity::Credential";
    private static final String USER_ROLE = "identity::UserRole";

    private final List<CapabilityCall> reached = new ArrayList<>();
    private final SystemConceptCapabilityGuard guard = new SystemConceptCapabilityGuard(
            (call, state) -> {
                reached.add(call);
                return CapabilityResult.success("row");
            },
            SystemConceptCapabilityGuardTest::model);

    @Test
    void aSystemConceptIsRefusedForEveryPersistenceOperation() {
        for (CapabilityCall call : List.of(
                persistence("findById", CREDENTIAL, "c1"),
                persistence("query", CREDENTIAL, Map.of()),
                persistence("save", CREDENTIAL, Map.of("passwordHash", "x")),
                persistence("delete", CREDENTIAL, "c1"),
                persistence("exists", CREDENTIAL, "passwordHash", "x"),
                persistence("unique", CREDENTIAL, "passwordHash", "x"),
                persistence("findById", TenantScope.of("t1"), CREDENTIAL, "c1"))) {
            assertRefused(guard.invoke(call, Map.of()), call.operation());
        }
        assertTrue(reached.isEmpty(), "a refused call reached the adapter: " + reached);
    }

    @Test
    void theRefusalMatchesTheTableHoweverItIsSpelled() {
        // The adapter derives a table from a name the model does not declare, so these all reach the same table.
        for (String spelling : List.of("identity_v1_credential", "identity_v1_credentials", "IdentityV1Credential",
                "\"identity_v1_credentials\"", "[identity_v1_credentials]", " IDENTITY::CREDENTIAL ",
                "identity credential")) {
            assertRefused(guard.invoke(persistence("findById", spelling, "c1"), Map.of()), spelling);
        }
        assertRefused(guard.invoke(persistence("query", "npdev_api_key", Map.of()), Map.of()), "platform table");
        assertTrue(reached.isEmpty(), "a refused call reached the adapter: " + reached);
    }

    @Test
    void aSaveThatNamesNoConceptIsJudgedByTheFlowsOwnEntity() {
        CapabilityCall save = persistence("save", Map.of("passwordHash", "x"));

        assertRefused(guard.invoke(save, Map.of("_npdevEntityName", CREDENTIAL)), "save");
        assertTrue(guard.invoke(save, Map.of("_npdevEntityName", "Invoice")).ok());
    }

    @Test
    void aNameThatReachesNoDeclaredConceptIsRefused() {
        // A database may match more spellings than this class folds (accents, wide letters), so what is not
        // recognised is refused instead of trusted.
        for (String unknown : List.of("some_other_table", "identity_v1_us\u00e9r_roles", "\uff49dentity_v1_user_roles", "")) {
            for (String operation : List.of("findById", "query", "save", "delete")) {
                assertRefusedWith(guard.invoke(persistence(operation, unknown, Map.of()), Map.of()),
                        SystemConceptCapabilityGuard.UNDECLARED_CODE, operation + " " + unknown);
            }
        }
        assertTrue(reached.isEmpty(), "a refused call reached the adapter: " + reached);
        assertTrue(guard.invoke(persistence("findById", "invoices", "i1"), Map.of()).ok(), "a declared concept's table");
    }

    @Test
    void aPersistenceCapabilityUnderAnotherNameIsStillOne() {
        CapabilityCall byModel = new CapabilityCall("records", null, null, "findById", List.of(CREDENTIAL, "c1"));
        // REG-389 follow-up: the DSL's real type string is "PersistenceCapability" (see
        // ModelCompiler#addImplicitDeploymentDefaults, which emits exactly this spelling) -- never the bare
        // "persistence" a stale fixture once used here, which made this assertion pass for the wrong reason.
        CapabilityCall byType = new CapabilityCall("vault", "PersistenceCapability", null, "findById",
                List.of(CREDENTIAL, "c1"));

        assertRefused(guard.invoke(byModel, Map.of()), "declared type");
        assertRefused(guard.invoke(byType, Map.of()), "call type");
        assertTrue(reached.isEmpty());
    }

    @Test
    void ordinaryConceptsAndOtherCapabilitiesPass() {
        assertTrue(guard.invoke(persistence("findById", "Invoice", "i1"), Map.of()).ok());
        assertTrue(guard.invoke(persistence("findById", USER_ROLE, "r1"), Map.of()).ok());
        assertTrue(guard.invoke(new CapabilityCall("fileStorage", null, null, "delete", List.of("credentials")),
                Map.of()).ok());
        assertEquals(3, reached.size());
    }

    /**
     * REG-389 follow-up, proved live: a flow's raw persistence capability writes identity::User/Role/UserRole
     * (identity-pack, but not system) with no check at all -- an ordinary signed-in user inserted its own
     * identity::UserRole row and signed back in with the granted role. {@code guardIdentityWrites=true} (the
     * jwt-mode wiring) closes this the same way IdentityRowGuardConceptGateway already closes the record API.
     */
    @Test
    void anUnprivilegedActorCannotWriteAnIdentityConceptThroughPersistenceInJwtMode() {
        List<CapabilityCall> localReached = new ArrayList<>();
        SystemConceptCapabilityGuard jwtGuard = new SystemConceptCapabilityGuard(
                (call, state) -> {
                    localReached.add(call);
                    return CapabilityResult.success("row");
                },
                SystemConceptCapabilityGuardTest::model, true);

        CapabilityCall save = persistence("save", USER_ROLE, Map.of("userId", "u1", "roleId", "r1"));
        CapabilityCall delete = persistence("delete", USER_ROLE, "existing-row");
        Map<String, Object> ordinaryUser = Map.of("actorRoles", List.of("USER"));

        assertRefusedWith(jwtGuard.invoke(save, ordinaryUser), IdentityRowGuardConceptGateway.MANAGED_CODE,
                "identity write, ordinary actor");
        assertRefusedWith(jwtGuard.invoke(delete, ordinaryUser), IdentityRowGuardConceptGateway.MANAGED_CODE,
                "identity delete, ordinary actor");
        assertTrue(localReached.isEmpty(), "a refused write reached the adapter: " + localReached);
    }

    @Test
    void anIdentityWriteIsJudgedByItsTableHoweverItIsNamedInJwtMode() {
        List<CapabilityCall> localReached = new ArrayList<>();
        SystemConceptCapabilityGuard jwtGuard = new SystemConceptCapabilityGuard(
                (call, state) -> {
                    localReached.add(call);
                    return CapabilityResult.success("row");
                },
                SystemConceptCapabilityGuardTest::model, true);
        Map<String, Object> ordinaryUser = Map.of("actorRoles", List.of("USER"));

        for (String spelling : List.of("identity_v1_user_roles", "identity_v1_user_role", "IdentityV1UserRole",
                "\"identity_v1_user_roles\"", "[identity_v1_user_roles]", " IDENTITY::USERROLE ",
                "identity user role")) {
            for (String capability : List.of("persistence", "records")) {
                assertRefusedWith(jwtGuard.invoke(new CapabilityCall(capability, null, null, "save",
                                List.of(spelling, Map.of("userId", "u1", "roleId", "r1"))), ordinaryUser),
                        IdentityRowGuardConceptGateway.MANAGED_CODE, capability + " save " + spelling);
                assertRefusedWith(jwtGuard.invoke(new CapabilityCall(capability, null, null, "delete",
                                List.of(TenantScope.of("t1"), spelling, "existing-row")), ordinaryUser),
                        IdentityRowGuardConceptGateway.MANAGED_CODE, capability + " delete " + spelling);
            }
        }
        assertRefusedWith(jwtGuard.invoke(persistence("save", Map.of("userId", "u1")),
                        Map.of("actorRoles", List.of("USER"), "_npdevEntityName", "identity_v1_user_roles")),
                IdentityRowGuardConceptGateway.MANAGED_CODE, "save by the flow's own entity");
        assertTrue(localReached.isEmpty(), "a refused write reached the adapter: " + localReached);
    }

    @Test
    void aSuperuserOrPlatformActorStillWritesAnIdentityConceptThroughPersistenceInJwtMode() {
        SystemConceptCapabilityGuard jwtGuard = new SystemConceptCapabilityGuard(
                (call, state) -> CapabilityResult.success("row"), SystemConceptCapabilityGuardTest::model, true);

        CapabilityCall save = persistence("save", USER_ROLE, Map.of("userId", "u1", "roleId", "r1"));
        assertTrue(jwtGuard.invoke(save, Map.of("actorRoles", List.of("ADMIN", "SUPERUSER"))).ok(), "superuser");
        assertTrue(jwtGuard.invoke(save, Map.of("actorSystem", true)).ok(), "platform");
    }

    @Test
    void readingAnIdentityConceptThroughPersistenceStaysOpenInJwtMode() {
        SystemConceptCapabilityGuard jwtGuard = new SystemConceptCapabilityGuard(
                (call, state) -> CapabilityResult.success("row"), SystemConceptCapabilityGuardTest::model, true);

        assertTrue(jwtGuard.invoke(persistence("findById", USER_ROLE, "r1"), Map.of()).ok(), "read, no roles at all");
    }

    @Test
    void anIdentityWriteIsNotRefusedWhenTheModeIsNotJwt() {
        // guardIdentityWrites=false is the default 2-arg constructor's behaviour (apikey/default mode): unchanged.
        CapabilityCall save = persistence("save", USER_ROLE, Map.of("userId", "u1", "roleId", "r1"));
        assertTrue(guard.invoke(save, Map.of("actorRoles", List.of("USER"))).ok(), "apikey mode does not guard this");
    }

    private static void assertRefused(CapabilityResult result, String what) {
        assertRefusedWith(result, IdentityRowGuardConceptGateway.SYSTEM_CODE, what);
    }

    private static void assertRefusedWith(CapabilityResult result, String code, String what) {
        assertTrue(!result.ok(), what + " was not refused");
        assertEquals(code, result.error().code(), what);
    }

    private static CapabilityCall persistence(String operation, Object... args) {
        return new CapabilityCall("persistence", null, null, operation, List.of(args));
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(USER_ROLE, concept(USER_ROLE, "identity_v1_user_roles", false));
        concepts.put(CREDENTIAL, concept(CREDENTIAL, "identity_v1_credentials", true));
        concepts.put("Invoice", concept("Invoice", "invoices", false));
        // REG-389 follow-up: "PersistenceCapability" is the real DSL type string (ModelCompiler never emits
        // the bare "persistence" this fixture used to carry).
        return new CompiledModel("demo", "1.0.0", "v1", concepts,
                List.of(new CompiledCapability("records", "PersistenceCapability", List.of())),
                List.of(), List.of(), List.of());
    }

    private static CompiledConcept concept(String name, String table, boolean system) {
        return new CompiledConcept(name, name, table,
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false)),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null,
                false, false, null, List.of(), List.of(), null, system);
    }
}
