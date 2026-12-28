package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.security.PermissionGrant;
import com.npdev.kernel.security.PermissionRequirement;
import com.npdev.kernel.security.PermissionSubject;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A concept added after generation is judged by the live model; everything else by the generated manifest. */
class LiveConceptPermissionEvaluatorTest {

    /** As generated: the model had only {@code Placeholder}, which no role names, so it is the super-user's. */
    private static final List<PermissionGrant> MANIFEST = List.of(
            new PermissionGrant("read:placeholder", "", "", "admin"),
            new PermissionGrant("flow.execute", "", "", "admin"));

    private static final String AFTER_RELOAD = """
            { "namespace": "live.permissions", "dslVersion": "3.0.0", "version": "1.0", "concepts": [
              { "name": "Placeholder", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] },
              { "name": "Widget", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
            ],
              "roles": [ { "name": "clerk", "concepts": { "Widget": [ "read", "create" ] } } ] }
            """;

    private static CompiledModel compile(String json) throws Exception {
        Path modelPath = Files.createTempFile("npdev-live-permissions-", ".json");
        Files.writeString(modelPath, json);
        return new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
    }

    private static boolean allows(LiveConceptPermissionEvaluator evaluator, String permission, String... roles) {
        return evaluator.evaluate(
                new PermissionSubject("someone", "tenant-a", List.of(roles), List.of()),
                new PermissionRequirement(permission, "concept", "any")).allowed();
    }

    @Test
    void aConceptAddedAfterGenerationIsJudgedByTheLiveModelsRoles() throws Exception {
        AtomicReference<CompiledModel> live = new AtomicReference<>(compile(AFTER_RELOAD));
        LiveConceptPermissionEvaluator evaluator = new LiveConceptPermissionEvaluator(MANIFEST, live::get, null);

        assertTrue(allows(evaluator, "read:Widget", "CLERK"));
        assertTrue(allows(evaluator, "list:widget", "CLERK"), "read implies list, as in the generated grants");
        assertTrue(allows(evaluator, "create:widget", "CLERK"));
        assertFalse(allows(evaluator, "delete:widget", "CLERK"));
        assertTrue(allows(evaluator, "delete:widget", "ADMIN"));
        assertFalse(allows(evaluator, "read:widget", "USER"), "a role names it, so only that role and the super-user");
        assertFalse(allows(evaluator, "read:widget"));
        assertFalse(allows(evaluator, "read:nothing", "ADMIN"), "a name that is no concept stays with the manifest");
        assertFalse(allows(evaluator, "flow.execute", "CLERK"), "not an operation on a concept");
    }

    @Test
    void theManifestIsTheOnlyVoiceForAConceptItNames() throws Exception {
        CompiledModel model = compile(AFTER_RELOAD);
        LiveConceptPermissionEvaluator evaluator = new LiveConceptPermissionEvaluator(
                List.of(new PermissionGrant("read:widget", "", "", "admin")), () -> model, "ADMIN");

        assertFalse(allows(evaluator, "read:widget", "CLERK"));
        assertFalse(allows(evaluator, "create:widget", "CLERK"));
        assertTrue(allows(evaluator, "read:widget", "ADMIN"));
    }

    @Test
    void theAppsOwnSuperUserRoleIsTheOneThatMayDoEverything() throws Exception {
        CompiledModel model = compile(AFTER_RELOAD);
        LiveConceptPermissionEvaluator evaluator = new LiveConceptPermissionEvaluator(MANIFEST, () -> model, "OWNER");

        assertTrue(allows(evaluator, "delete:widget", "OWNER"));
        assertFalse(allows(evaluator, "delete:widget", "ADMIN"));
    }

    @Test
    void aBuiltInPacksConceptIsTheSuperUsers() throws Exception {
        CompiledModel model = compile(AFTER_RELOAD);
        CompiledConcept users = new CompiledConcept("identity::User", "identity::User", "identity_users", List.of());

        assertEquals(false, LiveConceptCrudSupport.rolePermits(model, users, "read", "USER"::equals, "ADMIN"));
        assertEquals(true, LiveConceptCrudSupport.rolePermits(model, users, "read", "ADMIN"::equals, "ADMIN"));
    }
}
