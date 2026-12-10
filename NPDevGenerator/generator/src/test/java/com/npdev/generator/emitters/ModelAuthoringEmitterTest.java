package com.npdev.generator.emitters;

import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.dsl.v1.parser.ResolvedModelSource;
import com.npdev.dsl.v1.validation.SemanticValidator;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EDIT-12: proves {@link ModelAuthoringEmitter} emits a page that (a) exists and mentions the
 * client-side capability it replaces a slice of, (b) never calls back into this app's own server --
 * neither to fetch nor, critically, to POST an edited model anywhere -- keeping R10.1's deleted
 * draft write-back door shut, and (c) is byte-for-byte deterministic across two emissions of the
 * same model, same bar {@code ModelSurfaceEmitterTest} holds R10.2's sibling page to.
 */
class ModelAuthoringEmitterTest {
    @TempDir
    Path temp;

    @Test
    void emitsModelAuthoringHtmlWithExpectedCapabilities() throws Exception {
        Path modelPath = writeSimpleModel();
        CompiledModel compiled = compile(modelPath);

        Path generated = temp.resolve("generated");
        TemplateEngine templates = new TemplateEngine("npdev-templates/");
        GeneratedSourceWriter writer = new GeneratedSourceWriter(generated, new RegenerationPolicy());
        new ModelAuthoringEmitter(templates, writer).emit(compiled);

        Path page = generated.resolve("src/main/resources/static/model-authoring.html");
        assertTrue(Files.exists(page), "Expected model-authoring.html to be written");
        String html = Files.readString(page);

        assertTrue(html.contains("showDirectoryPicker"), "Expected the File System Access API entry point:\n" + html);
        assertTrue(html.contains("edit12.authoring.test"), "Expected the namespace substitution to work:\n" + html);
        assertTrue(html.contains("model.json"), "Expected the imported/exported file name to appear:\n" + html);

        // All seven scaffolding actions the frozen AuthoringApp.js bundle offered. Asserted by the
        // user-visible label rather than the element id, because the label is what makes the
        // capability reachable -- an id can exist on a control nothing renders.
        for (String action : List.of("Add concept", "Add field", "Add flow", "Add panel",
                "Add invariant", "Add state", "Add transition")) {
            assertTrue(html.contains(action), "Expected scaffolding action \"" + action + "\":\n" + html);
        }

        // Both starter templates it offered, by their own names.
        assertTrue(html.contains("Business Record Starter"), "Expected the Business Record starter:\n" + html);
        assertTrue(html.contains("Approval Workflow Starter"), "Expected the Approval Workflow starter:\n" + html);

        // Editing what exists, not only adding -- the third criterion EDIT-12's guard names.
        for (String action : List.of("Rename concept", "Rename field", "Change field type",
                "Remove field", "Remove state", "Delete concept")) {
            assertTrue(html.contains(action), "Expected editing action \"" + action + "\":\n" + html);
        }

        // LOTE 3 (O1): the page wears the shared peripheral-page style, theme and way back to the app, and its static
        // labels come from the catalogue; the catalogue script carries an attribute so the first BARE script is still
        // the page's own (the tests below split the page there).
        assertTrue(html.contains("href=\"/np-page.css\""), "Expected the shared page stylesheet:\n" + html);
        assertTrue(html.contains("<a class=\"npp-back\" data-np-back href=\"/\""), "Expected the back-to-app link:\n" + html);
        assertTrue(html.contains("<script data-np=\"i18n\">NPDevI18n.use("), "Expected the inline text catalogue:\n" + html);
        assertTrue(html.contains("\"modelauthoring.add.concept\"") && html.contains("\"pages.chrome.backToApp\""),
                "Expected the page's own ids and the shared back-link id in the catalogue:\n" + html);
        assertTrue(html.contains("Adicionar conceito"), "Expected the Portuguese catalogue to travel with the page:\n" + html);
        assertTrue(html.indexOf("<script data-np=\"i18n\">") < html.indexOf("<script>"),
                "The catalogue script must come before the page's own bare script:\n" + html);
    }

    /**
     * A rename that does not record {@code renamedFrom} is not a rename -- a regeneration classifies
     * it as an unrelated drop-and-create and the table's (or column's) data is destroyed. These pin
     * the three decisions that make the stamp correct rather than merely present.
     */
    @Test
    void renamesRecordRenamedFromOnlyWhenThereIsSomethingOnDiskToRename() throws Exception {
        Path generated = temp.resolve("generated5");
        new ModelAuthoringEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(generated, new RegenerationPolicy())).emit(compile(writeSimpleModel()));
        String html = Files.readString(generated.resolve("src/main/resources/static/model-authoring.html"));

        // (1) The stamp is gated on the model AS IMPORTED: something created in this session has no
        // table or column on disk, so stamping it would name something that never existed.
        assertTrue(html.contains("function snapshotOnDisk"),
                "Expected the imported model to be snapshotted so renames can tell what is on disk:\n" + html);
        assertTrue(html.contains("function stampRenamedFrom"),
                "Expected one helper to own the renamedFrom decision:\n" + html);
        assertTrue(html.contains("if (!existedOnDisk) { return false; }"),
                "A concept/field created in this session must NOT be stamped:\n" + html);

        // (2) Across A -> B -> C the stamp must keep naming A, the name that is actually on disk.
        assertTrue(html.contains("if (!entry.renamedFrom) { entry.renamedFrom = previousName; }"),
                "A repeated rename must not overwrite the original on-disk name:\n" + html);

        // (3) A field's snapshot is keyed by its concept's ON-DISK name, so renaming the concept
        // first does not silently lose the field-level stamp (found by driving a real browser).
        assertTrue(html.contains("(concept.renamedFrom || concept.name).toLowerCase()"),
                "A field's on-disk lookup must use its concept's on-disk name:\n" + html);

        // References are repointed by a generic walk, not a hand-listed set of places.
        assertTrue(html.contains("function repointConceptReferences") && html.contains("CONCEPT_REFERENCE_KEYS"),
                "Expected a generic reference repoint rather than named sections:\n" + html);

        // Free-text expressions are reported, never rewritten.
        assertTrue(html.contains("function expressionsMentioning"),
                "Expected affected expressions to be reported rather than silently rewritten:\n" + html);
    }

    /**
     * The scaffolds this page produces have to be shapes the DSL actually accepts, or the page hands
     * a user a model.json the generator will reject -- which is worse than not scaffolding at all.
     * These assert the specific structural decisions EDIT-12 records: a lifecycle carries the status
     * field it names, a flow gets a real step rather than an empty shell, and a concept gets its id.
     */
    @Test
    void scaffoldedShapesMatchWhatTheDslRequires() throws Exception {
        Path generated = temp.resolve("generated3");
        new ModelAuthoringEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(generated, new RegenerationPolicy())).emit(compile(writeSimpleModel()));
        String html = Files.readString(generated.resolve("src/main/resources/static/model-authoring.html"));

        // concept.fields is required, and an id field is the platform convention. REG-209 (B1 lift):
        // every scaffolded field/concept now also stamps a uid (generateUid()) -- part of the same
        // literal this assertion already pins.
        assertTrue(html.contains("{ name: 'id', type: 'uuid', id: true, required: true, uid: generateUid() }"),
                "Every scaffolded concept must carry its id field, stamped with a uid:\n" + html);

        // LifecycleValidation: statusField must NAME a field the concept declares, that field must be
        // of type `enum`, and its enumValues must cover every state (a transition may only name values
        // among them). All three are why the states are the single source of truth and the field is
        // rebuilt from them, rather than the two being edited separately.
        assertTrue(html.contains("function syncStatusEnum"),
                "Expected the status enum to be rebuilt from the states by one helper:\n" + html);
        assertTrue(html.contains("statusField.type = 'enum';"),
                "A scaffolded lifecycle's status field must be typed enum, not string:\n" + html);
        assertTrue(html.contains("statusField.enumValues = lifecycle.states.map"),
                "The status field's enumValues must be derived from the declared states:\n" + html);

        // ...and a lifecycle also needs exactly one initial state and at least one transition, which
        // the page reports while still incomplete rather than leaving to a later failed build.
        assertTrue(html.contains("function lifecycleAdvice"),
                "Expected the page to report an incomplete lifecycle:\n" + html);

        // flowStep.type is required; a flow declaring an input mode but never persisting is a
        // warned-about defect, so the scaffold emits the persistence step its mode implies.
        assertTrue(html.contains("type: mode === 'create' ? 'createConcept' : 'updateConcept'"),
                "A scaffolded flow must persist what its declared mode implies:\n" + html);
        assertTrue(html.contains("type: 'return'"),
                "A scaffolded flow must return a value:\n" + html);

        // panel.route is required alongside panel.name.
        assertTrue(html.contains("function routeFromName"),
                "A scaffolded panel must always get a route, derived when not supplied:\n" + html);

        // ux-metadata warns on any concept or field with no user-visible label; a scaffolding tool
        // that emits a warning per item it adds trains the user to ignore the validator.
        assertTrue(html.contains("function labelled"),
                "Every scaffolded concept and field must get a ui.label:\n" + html);
    }

    /**
     * AI-6: a maker can author a choice list (enum), a relationship (reference) and a file field
     * from the Add-field, Add-concept and Change-field-type forms instead of hand-editing JSON. The
     * DSL requires enumValues for an enum and reference.target for a reference; the page must produce
     * exactly those, and refuse an enum with no values / a reference with no target.
     */
    @Test
    void emitsEnumReferenceAndFileFieldKinds() throws Exception {
        Path generated = temp.resolve("generated-field-kinds");
        new ModelAuthoringEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(generated, new RegenerationPolicy())).emit(compile(writeSimpleModel()));
        String html = Files.readString(generated.resolve("src/main/resources/static/model-authoring.html"));

        assertTrue(html.contains("'enum', 'reference', 'file'"),
                "The field-type pickers must offer enum, reference and file:\n" + html);
        assertTrue(html.contains("function applyFieldKind"),
                "Expected one helper turning the extras inputs into DSL-valid field shapes:\n" + html);
        assertTrue(html.contains("field.reference = { target: targetName }"),
                "A reference field must carry reference.target:\n" + html);
        assertTrue(html.contains("field.enumValues = list"),
                "An enum field must carry enumValues:\n" + html);
        assertTrue(html.contains("An enum field needs at least one value."),
                "An enum with no values must be refused rather than exported:\n" + html);
        assertTrue(html.contains("id=\"np-new-field-extras\"") && html.contains("id=\"np-retype-extras\""),
                "Both the Add-field and Change-field-type forms need the type-specific inputs:\n" + html);
        assertFalse(html.contains("reference-typed and enum fields in the Add-field forms"),
                "The deferred note must no longer claim enum/reference authoring is missing:\n" + html);
    }

    /**
     * Every button the page renders must actually be wired to a handler. This guard exists because
     * slice 2 shipped an Export button with no {@code addEventListener} for one revision: the page
     * looked complete, every unit assertion still passed (the markup and the handler function both
     * existed), and only driving it in a real browser showed the click doing nothing. A control
     * that renders but is inert is invisible to any test that only greps for its label.
     */
    @Test
    void everyRenderedButtonIsWiredToAHandler() throws Exception {
        Path generated = temp.resolve("generated4");
        new ModelAuthoringEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(generated, new RegenerationPolicy())).emit(compile(writeSimpleModel()));
        String html = Files.readString(generated.resolve("src/main/resources/static/model-authoring.html"));

        int scriptOpen = html.indexOf("<script>");
        String markup = html.substring(0, scriptOpen);
        String script = html.substring(scriptOpen);

        Matcher buttons = Pattern.compile("<button id=\"([^\"]+)\"").matcher(markup);
        List<String> found = new ArrayList<>();
        while (buttons.find()) {
            found.add(buttons.group(1));
        }
        assertFalse(found.isEmpty(), "Expected the page to render identified buttons:\n" + markup);

        for (String id : found) {
            // Wired either through a cached variable (var fooBtn = el('id'); fooBtn.addEventListener)
            // or inline (el('id').addEventListener). Both forms have to name the id somewhere in the
            // script, and the script has to attach a listener to whatever that lookup returned.
            assertTrue(script.contains("'" + id + "'"),
                    "Button \"" + id + "\" is rendered but its id is never looked up in the script -- "
                            + "a control that renders and does nothing:\n" + script);
        }

        // ...and the count of click listeners has to keep up with the count of buttons, so adding a
        // button without wiring it fails here rather than silently shipping inert.
        int clickListeners = script.split("addEventListener\\('click'", -1).length - 1;
        assertTrue(clickListeners >= found.size(),
                "Rendered " + found.size() + " identified button(s) but attached only " + clickListeners
                        + " click listener(s) -- at least one control is inert:\n" + script);
    }

    /**
     * LOTE 3 sweep (2026-12-09): axe flagged the field-row type select (rule "select-name", critical), and the two
     * selects the "reference" kind adds had the same hole. Every select the script creates must be named for screen
     * readers through nameControl(), so a select added later cannot ship unnamed.
     */
    @Test
    void everySelectTheScriptCreatesIsNamedForScreenReaders() throws Exception {
        Path generated = temp.resolve("generated-select-names");
        new ModelAuthoringEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(generated, new RegenerationPolicy())).emit(compile(writeSimpleModel()));
        String html = Files.readString(generated.resolve("src/main/resources/static/model-authoring.html"));
        String script = html.substring(html.indexOf("<script>"));

        Matcher selects = Pattern.compile("var (\\w+) = document\\.createElement\\('select'\\)").matcher(script);
        int found = 0;
        while (selects.find()) {
            found++;
            String variable = selects.group(1);
            assertTrue(script.contains("nameControl(" + variable + ","),
                    "The select \"" + variable + "\" is created without an accessible name -- name it with "
                            + "nameControl(" + variable + ", id, text):\n" + script);
        }
        assertTrue(found >= 3, "Expected the script to create the type select and the two reference selects, found "
                + found);
    }

    @Test
    void neverCallsBackIntoThisAppsOwnServer() throws Exception {
        Path modelPath = writeSimpleModel();
        CompiledModel compiled = compile(modelPath);

        Path generated = temp.resolve("generated2");
        TemplateEngine templates = new TemplateEngine("npdev-templates/");
        GeneratedSourceWriter writer = new GeneratedSourceWriter(generated, new RegenerationPolicy());
        new ModelAuthoringEmitter(templates, writer).emit(compiled);
        String html = Files.readString(generated.resolve("src/main/resources/static/model-authoring.html"));

        int scriptOpen = html.indexOf("<script>");
        assertTrue(scriptOpen >= 0, "Expected an executable <script> tag:\n" + html);
        int scriptClose = html.indexOf("</script>", scriptOpen);
        String scriptBody = html.substring(scriptOpen, scriptClose);

        // No network call of any kind -- import/export goes straight to the user's own chosen local
        // folder via the File System Access API, never through this app's server.
        assertFalse(scriptBody.contains("fetch("), "model-authoring.html's script must not fetch anything:\n" + scriptBody);
        assertFalse(scriptBody.contains("XMLHttpRequest"), "model-authoring.html's script must not use XHR:\n" + scriptBody);

        // The specific regression this test exists to prevent: R10.1 deleted this platform's only
        // server-side draft write-back endpoints on purpose. Re-adding a POST of an edited model to
        // any /api/... path would reopen that exact door.
        assertFalse(html.toLowerCase(java.util.Locale.ROOT).contains("/api/"),
                "model-authoring.html must not name any /api/... endpoint -- it must never write a "
                        + "model back through this app's own server:\n" + html);
    }

    @Test
    void emissionIsByteForByteDeterministicAcrossTwoRuns() throws Exception {
        Path modelPath = writeSimpleModel();
        CompiledModel compiled = compile(modelPath);

        Path outA = temp.resolve("run-a");
        Path outB = temp.resolve("run-b");
        new ModelAuthoringEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(outA, new RegenerationPolicy())).emit(compiled);
        new ModelAuthoringEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(outB, new RegenerationPolicy())).emit(compiled);

        byte[] htmlA = Files.readAllBytes(outA.resolve("src/main/resources/static/model-authoring.html"));
        byte[] htmlB = Files.readAllBytes(outB.resolve("src/main/resources/static/model-authoring.html"));
        assertTrue(java.util.Arrays.equals(htmlA, htmlB),
                "model-authoring.html must be byte-for-byte identical across two emissions of the same "
                        + "compiled model -- no timestamps, no unordered-map iteration (generator determinism "
                        + "is gate-checked byte-for-byte, scripts/hygiene/check-deterministic-generation.ps1)");
    }

    private CompiledModel compile(Path modelPath) throws Exception {
        ResolvedModelSource resolvedSource = new ModelSourceResolver().resolve(modelPath);
        ModelAst ast = new JsonModelParser().parse(resolvedSource);
        List<String> errors = new SemanticValidator().validate(ast);
        assertTrue(errors.isEmpty(), "Expected model to validate, got: " + errors);
        return new ModelCompiler().compile(ast);
    }

    private Path writeSimpleModel() throws Exception {
        Path path = temp.resolve("model.json");
        Files.writeString(path, """
                {
                  "namespace": "edit12.authoring.test",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Widget",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "name", "type": "string", "required": true }
                      ]
                    }
                  ]
                }
                """);
        return path;
    }
}
