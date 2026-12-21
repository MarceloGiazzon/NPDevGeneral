package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The shell only requests GET /api/workspace_menus and GET /api/queries/ShellCompanyName when the
 * manifest's {@code shellData} says the model declares them (an undeclared endpoint 404s, and Chromium
 * logs every 4xx fetch as a console error). The block is absent for apps that declare neither, so their
 * manifests stay byte-identical.
 */
public class BusinessUiEmitterShellDataManifestTest {

    private static final String ID_FIELD = "{ \"name\": \"id\", \"type\": \"uuid\", \"id\": true, \"required\": true }";

    private static String model(boolean menuConcept, boolean companyQuery) {
        String menu = menuConcept
                ? ", { \"name\": \"workspace::Menu\", \"fields\": [" + ID_FIELD + ", { \"name\": \"label\", \"type\": \"string\" } ] }"
                : "";
        String queries = companyQuery
                ? ", \"queries\": [ { \"name\": \"ShellCompanyName\", \"concept\": \"Thing\" } ]"
                : ", \"queries\": [ { \"name\": \"AllThings\", \"concept\": \"Thing\" } ]";
        return "{ \"namespace\": \"shell.data\", \"dslVersion\": \"3.0.0\", \"version\": \"1.0\","
                + " \"concepts\": [ { \"name\": \"Thing\", \"fields\": [" + ID_FIELD + ", { \"name\": \"name\", \"type\": \"string\" } ] }"
                + menu + " ]" + queries + " }";
    }

    private static JsonNode emitManifest(String modelJson) throws Exception {
        Path modelPath = Files.createTempFile("npdev-shelldata-", ".json");
        Files.writeString(modelPath, modelJson);
        CompiledModel compiled = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-shelldata-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(compiled, "ADMIN", new SettingResolver(SettingStore.empty()));
        return new ObjectMapper().readTree(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json").toFile());
    }

    @Test
    void noShellDataBlockWhenTheModelDeclaresNeitherTheMenuNorTheQuery() throws Exception {
        assertFalse(emitManifest(model(false, false)).has("shellData"));
    }

    @Test
    void workspaceMenuFlagOnlyWhenTheMenuConceptExists() throws Exception {
        JsonNode shellData = emitManifest(model(true, false)).get("shellData");
        assertNotNull(shellData);
        assertTrue(shellData.get("workspaceMenu").asBoolean());
        assertFalse(shellData.has("companyNameQuery"));
    }

    @Test
    void companyNameQueryFlagOnlyWhenTheReservedQueryExists() throws Exception {
        JsonNode shellData = emitManifest(model(false, true)).get("shellData");
        assertNotNull(shellData);
        assertTrue(shellData.get("companyNameQuery").asBoolean());
        assertFalse(shellData.has("workspaceMenu"));
    }

    @Test
    void bothFlagsWhenBothAreDeclared() throws Exception {
        JsonNode shellData = emitManifest(model(true, true)).get("shellData");
        assertTrue(shellData.get("workspaceMenu").asBoolean());
        assertTrue(shellData.get("companyNameQuery").asBoolean());
    }

    @Test
    void shellGatesBothRequestsOnTheManifestFlags() {
        String js = new TemplateEngine("npdev-templates/").render("shell.js.mustache", java.util.Map.of());
        int fn = js.indexOf("function applyCompanyName()");
        String body = js.substring(fn, js.indexOf("\n  }", fn));
        assertTrue(body.indexOf("shellData.companyNameQuery") >= 0
                        && body.indexOf("shellData.companyNameQuery") < body.indexOf("/api/queries/ShellCompanyName"),
                "the company-name fetch must be gated on manifest.shellData.companyNameQuery");
        int init = js.indexOf("function initWithToken()");
        String initBody = js.substring(init, js.indexOf("window.addEventListener(\"hashchange\"", init));
        assertTrue(initBody.indexOf("shellData.workspaceMenu") >= 0
                        && initBody.indexOf("shellData.workspaceMenu") < initBody.indexOf("/api/workspace_menus"),
                "the menu fetch must be gated on manifest.shellData.workspaceMenu");
    }
}
