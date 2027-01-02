package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledStateTransition;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every status change of the built-in sales, purchasing and inventory packs says who may make it. The packs are composed
 * the way their dom-* consumer samples compose them (real role bindings, real lock), and each transition's guard is asked
 * about a role it must refuse and the roles it must allow. The guard is judged on its own here: for most of these the
 * row's write rule names the same roles, so a request through the API cannot tell whether the transition declares them.
 */
class BusinessPackTransitionGuardTest {

    private static final String TENANT = "tenant-a";

    private record Move(String concept, String from, String to, List<String> allowed, List<String> refused) {}

    private static final List<Move> SALES = List.of(
            new Move("sales::SalesOrder", "DRAFT", "CANCELLED",
                    List.of("ADMIN", "SALES_MGR", "REP"), List.of("ACCT", "USER")),
            new Move("sales::Invoice", "ISSUED", "PAID",
                    List.of("ADMIN", "SALES_MGR", "ACCT"), List.of("REP", "USER")),
            new Move("sales::Invoice", "ISSUED", "VOID",
                    List.of("ADMIN", "SALES_MGR", "ACCT"), List.of("REP", "USER")));

    private static final List<Move> PURCHASING = List.of(
            new Move("purchasing::PurchaseOrder", "DRAFT", "CANCELLED",
                    List.of("ADMIN", "PURCH_MGR", "BUYER"), List.of("PAYABLES", "USER")),
            new Move("purchasing::SupplierBill", "OPEN", "PAID",
                    List.of("ADMIN", "PURCH_MGR", "PAYABLES"), List.of("BUYER", "USER")),
            new Move("purchasing::SupplierBill", "OPEN", "VOID",
                    List.of("ADMIN", "PURCH_MGR", "PAYABLES"), List.of("BUYER", "USER")));

    private static final List<Move> INVENTORY = List.of(
            new Move("inventory::StockMovement", "DRAFT", "POSTED",
                    List.of("ADMIN", "WH_MANAGER", "KEEPER"), List.of("USER")),
            new Move("inventory::StockMovement", "DRAFT", "CANCELLED",
                    List.of("ADMIN", "WH_MANAGER", "KEEPER"), List.of("USER")),
            new Move("inventory::StockMovement", "POSTED", "REVERSED",
                    List.of("ADMIN", "WH_MANAGER"), List.of("KEEPER", "USER")));

    @Test
    void everySalesStatusChangeSaysWhoMayMakeIt() throws Exception {
        assertWhoMay("sales", SALES);
    }

    @Test
    void everyPurchasingStatusChangeSaysWhoMayMakeIt() throws Exception {
        assertWhoMay("purchasing", PURCHASING);
    }

    @Test
    void everyInventoryStatusChangeSaysWhoMayMakeIt() throws Exception {
        assertWhoMay("inventory", INVENTORY);
    }

    @Test
    void aStockkeeperCannotReverseAPostedMovementButTheInventoryManagerCan() throws Exception {
        CompiledModel model = compose("inventory");
        InMemoryConceptStore store = new InMemoryConceptStore(model);
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model);
        store.save(new ConceptRecord("products::Product", "p1", TENANT, new LinkedHashMap<>(Map.of(
                "id", "p1", "sku", "SKU1", "name", "Widget", "kind", "GOOD", "unit", "UNIT", "active", true))));
        store.save(new ConceptRecord("inventory::StorageLocation", "l1", TENANT, new LinkedHashMap<>(Map.of(
                "id", "l1", "warehouseId", "w1", "code", "A1", "kind", "STORAGE", "active", true))));
        Map<String, Object> posted = new LinkedHashMap<>(Map.of(
                "id", "m1", "type", "RECEIPT", "productId", "p1", "toLocationId", "l1", "quantity", 5,
                "status", "POSTED"));
        store.save(new ConceptRecord("inventory::StockMovement", "m1", TENANT, posted));
        Map<String, Object> reversed = new LinkedHashMap<>(posted);
        reversed.put("status", "REVERSED");
        ConceptWriteRequest reverse = new ConceptWriteRequest("inventory::StockMovement", "m1", TENANT, reversed);

        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> gateway.save(reverse, as("KEEPER")));

        assertEquals("CONCEPT_LIFECYCLE_GUARD_FAILED", refused.code());
        assertEquals("REVERSED", gateway.save(reverse, as("WH_MANAGER")).data().get("status"));
    }

    private static void assertWhoMay(String pack, List<Move> moves) throws Exception {
        CompiledModel model = compose(pack);
        ConfiguredConceptGatewaySemanticPolicy policy = ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model);

        List<String> silent = new ArrayList<>();
        int declared = 0;
        for (CompiledConcept concept : model.getConcepts()) {
            if (!concept.getName().startsWith(pack + "::") || concept.getLifecycle() == null) {
                continue;
            }
            for (CompiledStateTransition transition : concept.getLifecycle().getTransitions()) {
                declared++;
                if (transition.getGuard() == null || transition.getGuard().isBlank()) {
                    silent.add(concept.getName() + " " + transition.getFrom() + " -> " + transition.getTo());
                }
            }
        }
        assertTrue(declared > 0, "no lifecycle transition found for pack " + pack);

        List<String> wrong = new ArrayList<>();
        for (Move move : moves) {
            for (String role : move.allowed()) {
                ConceptSemanticDecision decision = decide(policy, move, role);
                if (!decision.allowed()) {
                    wrong.add(role + " was refused " + move.concept() + " " + move.from() + " -> " + move.to()
                            + " (" + decision.code() + ")");
                }
            }
            for (String role : move.refused()) {
                ConceptSemanticDecision decision = decide(policy, move, role);
                if (decision.allowed() || !"CONCEPT_LIFECYCLE_GUARD_FAILED".equals(decision.code())) {
                    wrong.add(role + " was not refused by a guard " + move.concept() + " " + move.from() + " -> "
                            + move.to() + " (" + decision.code() + ")");
                }
            }
        }
        assertTrue(silent.isEmpty() && wrong.isEmpty(),
                "transitions that do not say who may make them: " + silent + "; " + String.join("; ", wrong));
    }

    private static ConceptSemanticDecision decide(ConfiguredConceptGatewaySemanticPolicy policy, Move move, String role) {
        ConceptRecord before = new ConceptRecord(move.concept(), "r1", TENANT,
                new LinkedHashMap<>(Map.of("id", "r1", "status", move.from())));
        return policy.validateLifecycleTransition(new ConceptGatewayRequestContext(
                ConceptGatewayOperation.SAVE, move.concept(), "r1", TENANT,
                new LinkedHashMap<>(Map.of("id", "r1", "status", move.to())), as(role), Optional.of(before)));
    }

    private static ExecutionContext as(String role) {
        return new ExecutionContext(TENANT, role.toLowerCase(java.util.Locale.ROOT), Map.of(), Set.of(role));
    }

    /** The dom-* consumer of the pack, whose copy of the pack must be the built-in one byte for byte. */
    private static CompiledModel compose(String pack) throws Exception {
        Path root = repoRoot();
        Path input = root.resolve("NPDevSamples").resolve("dom-" + pack).resolve("Input");
        Path builtIn = root.resolve("NPDevContract").resolve("packs").resolve(pack).resolve("pack.json");
        assertArrayEquals(Files.readAllBytes(builtIn),
                Files.readAllBytes(input.resolve("packs").resolve(pack).resolve("pack.json")),
                "the sample's copy of the " + pack + " pack differs from " + builtIn);
        return new ModelCompiler().compile(
                new JsonModelParser().parse(new ModelSourceResolver().resolve(input.resolve("model.json"))));
    }

    private static Path repoRoot() throws IOException {
        for (Path at = Path.of("").toAbsolutePath(); at != null; at = at.getParent()) {
            if (Files.isDirectory(at.resolve("NPDevContract")) && Files.isDirectory(at.resolve("NPDevGenerator"))
                    && Files.isDirectory(at.resolve("NPDevKernel"))) {
                return at;
            }
        }
        throw new IOException("repository root not found above " + Path.of("").toAbsolutePath());
    }
}
