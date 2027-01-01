package com.npdev.runtime.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.ConfiguredConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.EventBus;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The generated REST create, step by step as the generated service runs it, for
 * {@code access.write: ownerId == $user.id} with {@code defaultExpression: "$user.id"}: a blank owner -- left out, null
 * or empty text -- is the caller in the row rule, in the gateway's store and in the entity that is saved.
 */
class GeneratedCrudRuntimeSupportBlankOwnerTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"blankowner.rest","version":"1.0","concepts":[
              {"name":"Claim","access":{"write":"ownerId == $user.id"},"fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"ownerId","type":"string","defaultExpression":"$user.id"},
                {"name":"title","type":"string"},
                {"name":"state","type":"string","default":"open"}]},
              {"name":"Ticket","access":{"write":"visibility != 'public' || $user.roles.contains('ADMIN')"},"fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"title","type":"string"},
                {"name":"priority","type":"string","default":"normal",
                 "access":{"write":"$user.roles.contains('ADMIN')"}},
                {"name":"visibility","type":"string","default":"public"}]}]}""";

    /** What the generator emits for the concept, as far as an update touches it. */
    public static final class Ticket {
        private String title;
        private String priority;
        private String visibility;

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public String getPriority() {
            return priority;
        }

        public void setPriority(String priority) {
            this.priority = priority;
        }

        public String getVisibility() {
            return visibility;
        }

        public void setVisibility(String visibility) {
            this.visibility = visibility;
        }
    }

    /** What the generator emits for the concept, as far as the create path touches it. */
    public static final class Claim {
        private String ownerId;
        private String title;
        private String state;

        public String getState() {
            return state;
        }

        public void setState(String state) {
            this.state = state;
        }

        public String getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(String ownerId) {
            this.ownerId = ownerId;
        }

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }
    }

    private InMemoryConceptStore store;
    private DefaultConceptGateway gateway;
    private GeneratedCrudRuntimeSupport support;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);
        support = new GeneratedCrudRuntimeSupport(
                () -> model,
                new KernelRunner((EventBus) event -> { }, (entityName, payload) -> List.of()))
                .withFieldDefaults(ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model))
                .withConceptGateway(gateway);
        signedInAs("alice");
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static void signedInAs(String actor) {
        Map<String, Object> claims = Map.of("tenant_id", "acme", "actor_id", actor);
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAttribute" -> "npdev.auth.claims".equals(args[0]) ? claims : null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    /** {@code createFromSource}: the payload, the write-rule gate, the gateway's save, the entity. */
    private Claim create(Map<String, Object> body) {
        ExecutionContext context = support.resolveCurrentCrudContext();
        Map<String, Object> payload = support.buildCreateInvariantPayload("Claim", body);
        String id = UUID.randomUUID().toString();
        payload.put("id", id);
        gateway.authorizeFlowWrite("Claim", id, payload, false, context);
        gateway.save(new ConceptWriteRequest("Claim", id, null, payload), context);
        Claim entity = new Claim();
        support.applyCreateFields("Claim", body, payload, entity);
        assertEquals(entity.getOwnerId(), store.findById("acme", "Claim", id).orElseThrow().data().get("ownerId"),
                "the entity and the gateway's row agree");
        return entity;
    }

    private static Map<String, Object> body(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    @Test
    void aBlankOwnerIsTheCaller() {
        assertEquals("alice", create(body("title", "left out")).getOwnerId());
        assertEquals("alice", create(body("title", "null", "ownerId", null)).getOwnerId());
        assertEquals("alice", create(body("title", "empty", "ownerId", "")).getOwnerId());
        assertEquals("alice", create(body("title", "own", "ownerId", "alice")).getOwnerId());
    }

    @Test
    void anotherPersonsLoginIsRefused() {
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> create(body("ownerId", "bob")));
        assertEquals(0, store.findAll("acme", "Claim").size());
    }

    /** The write rules judge the default for an empty text, so the create must store the default, not the text. */
    @Test
    void aCreatesEmptyTextIsTheFieldsDefault() {
        assertEquals("open", support.buildCreateInvariantPayload("Claim", body("state", "")).get("state"));
        assertEquals("open", create(body("title", "empty state", "state", "")).getState());
        assertEquals("", create(body("title", "")).getTitle(), "no default: an empty text is a value");
    }

    /**
     * {@code updateFromSource}: the payload, the write-rule gate, the gateway's save, then the entity the service saves.
     * Returns the entity after holding it against the gateway's row.
     */
    private Ticket update(String id, Ticket existing, Map<String, Object> body) {
        ExecutionContext context = support.resolveCurrentCrudContext();
        Map<String, Object> payload =
                support.buildUpdateInvariantPayload("Ticket", UUID.fromString(id), existing, body);
        GeneratedCrudRuntimeSupport.judgingRestUpdate(
                () -> gateway.authorizeFlowWrite("Ticket", id, payload, true, context));
        GeneratedCrudRuntimeSupport.writeWithRowVersion(
                "Ticket", body, null, () -> gateway.save(new ConceptWriteRequest("Ticket", id, null, payload), context));
        support.applyUpdateFields("Ticket", body, existing);
        ConceptRecord written = store.findById("acme", "Ticket", id).orElseThrow();
        assertEquals(existing.getPriority(), written.data().get("priority"), "the gateway's row and the entity agree");
        assertEquals(existing.getVisibility(), written.data().get("visibility"), "the gateway's row and the entity agree");
        return existing;
    }

    private Ticket storedTicket(String id, String priority, String visibility) {
        store.save(new ConceptRecord("Ticket", id, "acme",
                body("id", id, "priority", priority, "visibility", visibility)));
        Ticket entity = new Ticket();
        entity.setPriority(priority);
        entity.setVisibility(visibility);
        return entity;
    }

    @Test
    void anEmptyTextSomebodyElseStoredDoesNotRefuseAnotherChange() {
        String id = UUID.randomUUID().toString();
        Ticket stored = storedTicket(id, "", "private"); // an administrator emptied the priority

        Ticket saved = update(id, stored, body("title", "changed"));

        assertEquals("changed", saved.getTitle());
        assertEquals("", saved.getPriority());
    }

    /** The rule is asked about the empty text because the empty text is what this update stores. */
    @Test
    void anUpdateThatEmptiesAFieldIsJudgedOnTheEmptyTextItStores() {
        String id = UUID.randomUUID().toString();

        Ticket saved = update(id, storedTicket(id, "high", "private"), body("visibility", ""));

        assertEquals("", saved.getVisibility());
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> update(id, saved, body("visibility", "public")));
    }

    @Test
    void anUpdatesEmptyOwnerStaysEmptySoTheRuleRefusesIt() {
        Claim stored = new Claim();
        stored.setOwnerId("alice");
        Map<String, Object> payload = support.buildUpdateInvariantPayload(
                "Claim", UUID.randomUUID(), stored, body("ownerId", ""));
        assertEquals("", payload.get("ownerId"));
    }
}
