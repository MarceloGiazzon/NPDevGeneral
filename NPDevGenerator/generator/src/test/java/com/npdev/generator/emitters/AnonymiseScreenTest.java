package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "Anonymise personal data" (LGPD/GDPR) in the generated UI: which kinds of record offer it, and what the shared
 * screen ({@code npdev-business-ui/privacy.js}) asks, sends and prints. The shipped script is run in node over a
 * small stand-in for the page.
 */
class AnonymiseScreenTest {

    private static final TemplateEngine TEMPLATES = new TemplateEngine("npdev-templates/");
    private static final String UI = "src/main/resources/static/npdev-business-ui/";

    private static CompiledModel model() throws Exception {
        return model("");
    }

    /** {@code more}: further top-level members of the model, starting with a comma. */
    private static CompiledModel model(String more) throws Exception {
        Path source = Files.createTempDirectory("npdev-anonymise-model-");
        Path pack = Path.of("..", "..", "NPDevContract", "packs", "identity", "pack.json").toAbsolutePath().normalize();
        Files.createDirectories(source.resolve("packs/identity"));
        Files.copy(pack, source.resolve("packs/identity/pack.json"));
        Files.writeString(source.resolve("model.json"), """
                {
                  "dslVersion": "3.0.0", "namespace": "clinic.privacy", "version": "1.0",
                  "packs": [ { "$ref": "packs/identity/pack.json", "as": "identity" } ],
                  "concepts": [
                    { "name": "Patient", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "fullName", "type": "string", "required": true, "personal": true } ] },
                    { "name": "Household", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "label", "type": "string" } ] },
                    { "name": "Member", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "householdId", "type": "reference", "reference": { "target": "Household" },
                          "personal": true } ] },
                    { "name": "Invoice", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "patientId", "type": "reference", "reference": { "target": "Patient" } },
                        { "name": "amount", "type": "int" } ] }
                  ]%s
                }
                """.formatted(more));
        return new ModelCompiler().compile(
                new JsonModelParser().parse(new ModelSourceResolver().resolve(source.resolve("model.json"))));
    }

    private static Path emit() throws Exception {
        CompiledModel model = model();
        Path out = Files.createTempDirectory("npdev-anonymise-out-");
        GeneratedSourceWriter writer = new GeneratedSourceWriter(out, new RegenerationPolicy());
        new PeripheralPageAssetsEmitter(TEMPLATES, writer).emit(model);
        new BusinessUiEmitter(TEMPLATES, writer).emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        new UsersPageEmitter(TEMPLATES, writer).emit("Clinic", true, model);
        return out;
    }

    @Test
    @DisplayName("the action is offered on kinds that hold personal data or are pointed at as a person, and only there")
    void theManifestMarksTheKindsThatCanBeThePickedPerson() throws Exception {
        Path out = emit();
        JsonNode manifest = new ObjectMapper().readTree(Files.readString(out.resolve(UI + "generated-ui-manifest.json")));
        Map<String, Boolean> offered = new LinkedHashMap<>();
        manifest.path("concepts").forEach(c -> offered.put(c.path("conceptName").asText(), c.path("anonymisable").asBoolean()));

        assertEquals(true, offered.get("Patient"), offered.toString());
        assertEquals(true, offered.get("Household"), "pointed at by a personal reference: " + offered);
        assertEquals(true, offered.get("Member"), offered.toString());
        assertEquals(true, offered.get("identity::User"), offered.toString());
        assertEquals(false, offered.get("Invoice"), offered.toString());
        assertEquals(false, offered.get("identity::Role"), offered.toString());

        String index = Files.readString(out.resolve(UI + "index.html"));
        assertTrue(index.indexOf("./privacy.js") > 0 && index.indexOf("./privacy.js") < index.indexOf("./app.js"),
                "app.js finds the screen loaded");
        assertTrue(Files.readString(out.resolve("src/main/resources/static/npdev-sw.js"))
                .contains("/npdev-business-ui/privacy.js"), "precached with the rest of the shell");
        String users = Files.readString(out.resolve("src/main/resources/static/users.html"));
        assertTrue(users.contains("data-anonymise-concept=\"identity::User\""), "the Users screen offers it too");
        assertTrue(users.contains("<script src=\"/npdev-business-ui/privacy.js\"></script>"));
    }

    @Test
    @DisplayName("the experience screens offer it too: on the detail screen of such a kind, and only there")
    void theExperienceDetailScreenOffersItWhereTheRecordViewDoes() throws Exception {
        Path out = experienceClient("""
                , "experiences": [ { "name": "desk", "for": ["USER"], "home": "patient" } ],
                  "screens": [
                    { "name": "patient", "kind": "detail", "concept": "Patient", "fields": ["fullName"] },
                    { "name": "invoice", "kind": "detail", "concept": "Invoice", "fields": ["amount"] },
                    { "name": "patients", "kind": "list", "concept": "Patient", "columns": ["fullName"] } ]
                """);
        JsonNode screens = new ObjectMapper()
                .readTree(Files.readString(out.resolve("src/main/resources/npdev/experiences.json"))).path("screens");
        assertEquals("Patient", screens.path(0).path("anonymiseConcept").asText(), screens.toString());
        assertFalse(screens.path(1).has("anonymiseConcept"), "nothing in an invoice is about its own person");
        assertFalse(screens.path(2).has("anonymiseConcept"), "a list is not the record view");
        String index = Files.readString(out.resolve("src/main/resources/static/x/index.html"));
        assertTrue(index.contains("<script src=\"/npdev-business-ui/privacy.js\"></script>"), index);
        assertTrue(Files.readString(out.resolve("src/main/resources/static/x/strings.js"))
                .contains("privacy.action.open"), "its words, in the reader's language");

        Path without = experienceClient("""
                , "experiences": [ { "name": "desk", "for": ["USER"], "home": "invoice" } ],
                  "screens": [ { "name": "invoice", "kind": "detail", "concept": "Invoice", "fields": ["amount"] } ]
                """);
        assertFalse(Files.readString(without.resolve("src/main/resources/static/x/index.html")).contains("privacy.js"));
        assertFalse(Files.readString(without.resolve("src/main/resources/static/x/strings.js")).contains("privacy."));
    }

    private static Path experienceClient(String more) throws Exception {
        Path out = Files.createTempDirectory("npdev-anonymise-x-");
        new ExperienceEmitter(TEMPLATES, new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(model(more));
        return out;
    }

    @Test
    @DisplayName("preview, type the word, run, receipt: in Portuguese, with every code in plain words")
    void theScreenAsksForTheWordThenShowsThePrintableReceipt() throws Exception {
        JsonNode seen = drive("""
                const preview = { concept: "Patient", id: "p-1", records: [{ concept: "Patient", live: 1, trashed: 0 }],
                  logins: [{ id: "u-2", username: "ana@example.test", linkedBy: "email", ticked: false, refusal: null },
                           { id: "u-3", username: "ana", linkedBy: "reference", ticked: true, refusal: null }],
                  unmarkedText: [{ concept: "Invoice", fields: ["note"] }], failingInvariants: [], files: 2, waitingFlows: 0 };
                const receipt = { date: "2026-12-25T12:00:00Z", concept: "Patient", id: "p-1",
                  records: [{ concept: "Patient", live: 1, trashed: 0 }], loginsRemoved: 1, filesDeleted: 2, failedFiles: 0,
                  cannotReach: ["server-logs", "backups", "exported-files", "sent-messages", "external-ai", "agent-memory",
                    "browser-caches", "replaced-uploads", "unmarked-text", "unlinked-records", "import-inbox", "in-memory-logs"] };
                reply = (path) => ({ status: 200, body: path.endsWith("preview") ? preview : receipt });
                let done = 0;
                window.NPDevPrivacy.open({ concept: "Patient", id: "p-1", name: "Ana", headers: () => ({ Authorization: "Bearer t" }),
                  onDone: () => { done++; } });
                await settle();
                const run = buttonNamed("Anonimizar");
                const before = run.disabled;
                const box = all("input").find(n => n.type === "text");
                box.value = "anonymise"; fire(box, "input");
                const englishWord = run.disabled;
                box.value = "anonimizar "; fire(box, "input");
                const typed = run.disabled;
                const ticks = all("input").filter(n => n.type === "checkbox").map(n => [n.value, n.checked, n.disabled]);
                fire(run, "click");
                await settle();
                const text = document.body.textContent;
                fire(buttonNamed("Imprimir"), "click");
                fire(buttonNamed("Fechar"), "click");
                return { before, englishWord, typed, ticks, sent: requests[1], text, printed, done,
                  left: document.body.childNodes.length };
                """);

        assertTrue(seen.path("before").asBoolean(), "nothing runs before the word is typed");
        assertTrue(seen.path("englishWord").asBoolean(), "the word to type is the one shown");
        assertFalse(seen.path("typed").asBoolean(), seen.toString());
        assertEquals("[[\"u-2\",false,false],[\"u-3\",true,false]]", seen.path("ticks").toString(),
                "an account found by e-mail only is offered unticked");
        JsonNode sent = seen.path("sent");
        assertEquals("/api/admin/privacy/anonymise", sent.path("url").asText());
        assertEquals("{\"concept\":\"Patient\",\"id\":\"p-1\",\"logins\":[\"u-3\"],\"confirm\":true}",
                sent.path("body").toString());
        assertEquals("1", sent.path("headers").path("X-NPDev-Request").asText());
        assertEquals("Bearer t", sent.path("headers").path("Authorization").asText());
        String text = seen.path("text").asText();
        assertTrue(text.contains("Comprovante de anonimização"), text);
        assertTrue(text.contains("Cópias de segurança feitas antes de hoje"), text);
        assertFalse(text.contains("Outras cópias ("), "every code of PrivacyService has its own words: " + text);
        assertFalse(text.matches("(?s).*\\b(server-logs|in-memory-logs|unlinked-records)\\b.*"), text);
        assertEquals(1, seen.path("printed").asInt());
        assertEquals(1, seen.path("done").asInt(), "the page is refreshed once, when the receipt is closed");
        assertEquals(1, seen.path("left").asInt(), "only the print copy stays until the browser says it printed");
    }

    @Test
    @DisplayName("the only administrator cannot be anonymised, and a refusal is said in words")
    void refusalsAreSaidInPlainWords() throws Exception {
        JsonNode seen = drive("""
                reply = () => ({ status: 200, body: { concept: "identity::User", id: "u-1",
                  records: [{ concept: "identity::User", live: 1, trashed: 0 }],
                  logins: [{ id: "u-1", username: "root", linkedBy: "record", ticked: false, refusal: "lastAdmin" }],
                  unmarkedText: [], failingInvariants: [], files: 0, waitingFlows: 0 } });
                window.NPDevPrivacy.open({ concept: "identity::User", id: "u-1", name: "root", headers: () => ({}) });
                await settle();
                const blocked = document.body.textContent;
                const canRun = Boolean(buttonNamed("Anonimizar"));
                fire(buttonNamed("Cancelar"), "click");
                reply = () => ({ status: 422, body: { code: "noPersonalData" } });
                window.NPDevPrivacy.open({ concept: "Invoice", id: "i-1", name: "i-1", headers: () => ({}) });
                await settle();
                const refused = document.body.textContent;
                return { blocked, canRun, refused };
                """);

        assertTrue(seen.path("blocked").asText().contains("único administrador ativo"), seen.toString());
        assertFalse(seen.path("canRun").asBoolean(), "no way to run a request the server will refuse");
        assertTrue(seen.path("refused").asText().contains("não há o que anonimizar"), seen.toString());
        assertFalse(seen.path("refused").asText().contains("noPersonalData"), seen.toString());
    }

    @Test
    @DisplayName("the key step: Enter submits it, and an empty key is said instead of ignored")
    void theKeyStepAnswersEnterAndSaysWhenTheKeyIsEmpty() throws Exception {
        JsonNode seen = drive("""
                reply = () => ({ status: 403, body: null });
                window.NPDevPrivacy.open({ concept: "Patient", id: "p-1", name: "Ana", headers: () => ({}),
                  authMode: () => Promise.resolve("none") });
                await settle();
                const key = () => all("input").find(n => n.type === "password");
                fire(buttonNamed("Continuar"), "click");
                const emptyClick = document.body.textContent;
                const afterEmpty = requests.length;
                key().value = "  k-1  "; press(key(), "a");
                const otherKey = requests.length;
                press(key(), "Enter");
                await settle();
                return { emptyClick, afterEmpty, otherKey, sent: requests[1], text: document.body.textContent };
                """);

        assertTrue(seen.path("emptyClick").asText().contains("Digite primeiro a chave de Super User."), seen.toString());
        assertEquals(1, seen.path("afterEmpty").asInt(), "nothing is sent for an empty key");
        assertEquals(1, seen.path("otherKey").asInt(), "typing is not submitting");
        assertEquals("k-1", seen.path("sent").path("headers").path("X-Super-User-Key").asText(), seen.toString());
        assertTrue(seen.path("text").asText().contains("Essa chave não foi aceita."), seen.toString());
    }

    @Test
    @DisplayName("a finished run drops this browser's saved reads, and only those")
    void aFinishedRunForgetsTheSavedReads() throws Exception {
        JsonNode seen = drive("""
                const saved = ["npdev.offline.v1:e:dev|developer:/api/concepts/patients",
                  "npdev.offline.v1:i:dev|developer", "npdev.offline.v1:recentRecords:dev|developer",
                  "npdev.offline.v1:e:dev|other:/api/concepts/patients"];
                const kept = ["npdev.offline.v1:q:dev|developer", "npdev.offline.v1:principal", "npdev.shell.token"];
                saved.concat(kept).forEach(k => { localStorage[k] = "Ana"; });
                const held = () => saved.concat(kept).filter(k => k in localStorage);
                reply = (path) => path.endsWith("preview")
                  ? { status: 200, body: { concept: "Patient", id: "p-1", records: [], logins: [], unmarkedText: [],
                      failingInvariants: [], files: 0, waitingFlows: 0 } }
                  : { status: 200, body: { date: "2026-12-25T12:00:00Z", concept: "Patient", id: "p-1", records: [],
                      cannotReach: [] } };
                window.NPDevPrivacy.open({ concept: "Patient", id: "p-1", name: "Ana", headers: () => ({}) });
                await settle();
                const beforeRun = held().length;
                const box = all("input").find(n => n.type === "text");
                box.value = "anonimizar"; fire(box, "input");
                fire(buttonNamed("Anonimizar"), "click");
                await settle();
                return { beforeRun, after: held(), kept };
                """);

        assertEquals(7, seen.path("beforeRun").asInt(), "a preview forgets nothing");
        assertEquals(seen.path("kept").toString(), seen.path("after").toString(),
                "lists and opened records go, whoever saved them; unsent writes and the sign-in stay");
    }

    private static JsonNode drive(String scenario) throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        Path out = emit();
        Path script = out.resolve("drive.js");
        Files.writeString(script, PAGE_STAND_IN + """
                (async () => {
                %s
                })().then(result => console.log(JSON.stringify(result)), error => { console.error(error); process.exit(1); });
                """.formatted(scenario), StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(),
                out.resolve("src/main/resources/static/npdev-i18n.js").toString(),
                out.resolve(UI + "generated-ui-manifest.json").toString(),
                out.resolve(UI + "privacy.js").toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        return new ObjectMapper().readTree(output.substring(output.lastIndexOf('\n') + 1));
    }

    private static boolean nodeAvailable() {
        try {
            Process process = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception unavailable) {
            return false;
        }
    }

    /** Just enough of a browser: elements, text, clicks, a dialog, fetch and print. The reader's language is pt. */
    private static final String PAGE_STAND_IN = """
            const fs = require("fs"), vm = require("vm");
            class Node {
              constructor(tag) { this.tagName = tag; this.childNodes = []; this.listeners = {}; this.attributes = {};
                this.className = ""; this.own = ""; this.parentNode = null; this.value = ""; this.disabled = false; this.checked = false;
                const self = this;
                this.classList = { add: c => { self.className += " " + c; },
                  remove: c => { self.className = self.className.split(" ").filter(x => x !== c).join(" "); } }; }
              get textContent() { return this.own + this.childNodes.map(n => n.textContent).join(" "); }
              set textContent(v) { this.childNodes = []; this.own = String(v); }
              appendChild(child) { child.parentNode = this; this.childNodes.push(child); return child; }
              remove() { if (this.parentNode) { this.parentNode.childNodes = this.parentNode.childNodes.filter(n => n !== this); } }
              setAttribute(k, v) { this.attributes[k] = v; }
              addEventListener(type, fn) { (this.listeners[type] = this.listeners[type] || []).push(fn); }
              removeEventListener() {}
              cloneNode() { const copy = new Node(this.tagName); copy.own = this.textContent; return copy; }
              focus() {}
              showModal() { this.open = true; }
              close() { this.open = false; fire(this, "close"); }
            }
            const fire = (node, type) => (node.listeners[type] || []).forEach(fn => fn({ preventDefault() {} }));
            const press = (node, key) => (node.listeners.keydown || []).forEach(fn => fn({ key, preventDefault() {} }));
            const head = new Node("head"), body = new Node("body");
            const walk = (node, out) => { out.push(node); node.childNodes.forEach(n => walk(n, out)); return out; };
            const all = tag => walk(body, []).filter(n => n.tagName === tag);
            const buttonNamed = name => all("button").find(n => n.textContent === name);
            const settle = () => new Promise(done => setTimeout(done, 20));
            let printed = 0, reply = () => ({ status: 500, body: null });
            const requests = [];
            globalThis.window = globalThis;
            window.addEventListener = () => {};
            window.removeEventListener = () => {};
            window.print = () => { printed++; };
            // Object.keys(localStorage) lists the stored keys in a browser, so the methods must not be listed here.
            globalThis.localStorage = Object.defineProperties({}, {
              getItem: { value: k => (k === "npdev.ui.locale" ? "pt-BR" : null) }, setItem: { value() {} },
              removeItem: { value(k) { delete this[k]; } } });
            globalThis.document = { head, body, createElement: tag => new Node(tag),
              getElementById: id => walk(head, []).find(n => n.id === id) || null, documentElement: new Node("html"),
              addEventListener() {}, querySelectorAll: () => [] };
            globalThis.fetch = (url, init) => {
              requests.push({ url, headers: init.headers, body: JSON.parse(init.body) });
              const answer = reply(url);
              return Promise.resolve({ status: answer.status, text: () => Promise.resolve(JSON.stringify(answer.body)) });
            };
            vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));
            window.NPDevI18n.use(JSON.parse(fs.readFileSync(process.argv[3], "utf8")));
            vm.runInThisContext(fs.readFileSync(process.argv[4], "utf8"));
            """;
}
