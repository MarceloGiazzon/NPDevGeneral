package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * S-3: the app's declared zone ({@code admin.timeZone}) replaces the marker in the emitted {@code npdev-expr.js}, so the
 * browser's today() and isToday() read the same day as the server; a model that declares none is emitted with UTC.
 */
class BusinessUiEmitterTimeZoneTest {

    private static CompiledModel compile(String experiences) throws Exception {
        Path modelPath = Files.createTempFile("npdev-time-zone-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "timezone.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Item", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true },
                      { "name": "name", "type": "string" } ] }
                  ]
                  %s
                }
                """.formatted(experiences));
        return new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
    }

    private static String emittedExpressionEngine(CompiledModel model) throws Exception {
        Path out = Files.createTempDirectory("npdev-time-zone-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        return Files.readString(out.resolve("src/main/resources/static/npdev-expr.js"));
    }

    @Test
    void theDeclaredZoneReplacesTheMarker() throws Exception {
        CompiledModel model = compile(
                ", \"experiences\": [ { \"name\": \"admin\", \"admin\": { \"timeZone\": \"America/Sao_Paulo\" } } ]");
        assertEquals("America/Sao_Paulo", BusinessUiEmitter.appTimeZone(model));
        String js = emittedExpressionEngine(model);
        assertTrue(js.contains("var APP_TIME_ZONE = \"America/Sao_Paulo\";"), "declared zone missing from npdev-expr.js");
        assertFalse(js.contains("@time-zone"), "the marker must be replaced");
    }

    @Test
    void aModelThatDeclaresNoZoneIsEmittedWithUtc() throws Exception {
        CompiledModel model = compile("");
        assertEquals("UTC", BusinessUiEmitter.appTimeZone(model));
        String js = emittedExpressionEngine(model);
        assertTrue(js.contains("var APP_TIME_ZONE = \"UTC\";"), "UTC missing from npdev-expr.js");
        assertFalse(js.contains("@time-zone"), "the marker must be replaced");
    }
}
