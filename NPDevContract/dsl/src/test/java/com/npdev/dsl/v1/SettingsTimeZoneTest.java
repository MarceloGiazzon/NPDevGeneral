package com.npdev.dsl.v1;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledModelCanonicalJson;
import com.npdev.dsl.v1.compiled.CompiledModelCanonicalJsonReader;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.validation.SemanticValidator;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S-3: {@code experiences[].admin.timeZone} -- the app's own IANA time zone. It is parsed, validated (a region id or
 * UTC; a bare offset is refused with a fix hint naming an example), compiled into {@code CompiledSettings}, and
 * survives the canonical-JSON round trip the runtime reads. A model that declares none keeps UTC and writes exactly
 * the canonical JSON it always did.
 */
class SettingsTimeZoneTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String model(String adminExtras) {
        String admin = adminExtras == null ? "" : """
              , "experiences": [ { "name": "admin", "admin": { %s } } ]
            """.formatted(adminExtras);
        return """
            {
              "dslVersion": "3.0.0", "namespace": "demo.tz", "version": "1.0",
              "concepts": [
                { "name": "Order", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
              ]
              %s
            }
            """.formatted(admin);
    }

    private static List<String> validate(String adminExtras) throws Exception {
        return new SemanticValidator().validate(new JsonModelParser().parse(MAPPER.readTree(model(adminExtras))));
    }

    private static CompiledModel compile(String adminExtras) throws Exception {
        return new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree(model(adminExtras))));
    }

    @Test
    void aRegionIdAndUtcAreAccepted() throws Exception {
        for (String id : List.of("America/Sao_Paulo", "Europe/Lisbon", "UTC")) {
            List<String> errors = validate("\"timeZone\": \"" + id + "\"");
            assertTrue(errors.stream().noneMatch(e -> e.contains("timeZone")), id + " -> " + errors);
        }
    }

    @Test
    void anIdJavaRefusesIsRefusedWithAFixHintNamingAnExample() throws Exception {
        for (String bad : List.of("-03:00", "UTC+3", "america/sao_paulo", "Mars/Base", "Sao Paulo")) {
            List<String> errors = validate("\"timeZone\": \"" + bad + "\"");
            assertTrue(errors.stream().anyMatch(e -> e.contains("timeZone '" + bad + "'")
                            && e.contains("suggestedFix") && e.contains("America/Sao_Paulo")),
                    bad + " -> " + errors);
        }
    }

    @Test
    void aModelWithoutAZoneIsUtcAndPassesTheCheck() throws Exception {
        assertTrue(validate(null).stream().noneMatch(e -> e.contains("timeZone")));
        assertTrue(validate("\"locale\": \"pt-BR\"").stream().noneMatch(e -> e.contains("timeZone")));
        CompiledModel plain = compile("\"locale\": \"pt-BR\"");
        assertNull(plain.getSettings().getTimeZone());
        assertEquals(ZoneOffset.UTC, plain.getSettings().zoneId());
        assertEquals(ZoneOffset.UTC, compile(null).getSettings().zoneId());
    }

    @Test
    void theDeclaredZoneIsCompiledAndSurvivesTheCanonicalJsonRoundTrip() throws Exception {
        CompiledModel compiled = compile("\"timeZone\": \"America/Sao_Paulo\"");
        assertEquals("America/Sao_Paulo", compiled.getSettings().getTimeZone());
        assertEquals(ZoneId.of("America/Sao_Paulo"), compiled.getSettings().zoneId());

        String json = CompiledModelCanonicalJson.toJson(compiled);
        assertTrue(json.contains("\"timeZone\""), json);
        CompiledModel restored = CompiledModelCanonicalJsonReader.fromJson(json);
        assertEquals("America/Sao_Paulo", restored.getSettings().getTimeZone());
        assertEquals(ZoneId.of("America/Sao_Paulo"), restored.getSettings().zoneId());
    }

    @Test
    void aModelWithoutAZoneWritesNoTimeZoneKey() throws Exception {
        assertFalse(CompiledModelCanonicalJson.toJson(compile("\"locale\": \"pt-BR\"")).contains("timeZone"));
        assertFalse(CompiledModelCanonicalJson.toJson(compile(null)).contains("timeZone"));
    }

    @Test
    void aHandEditedBadIdInACompiledModelDegradesToUtcInsteadOfFailingABoot() throws Exception {
        String json = CompiledModelCanonicalJson.toJson(compile("\"timeZone\": \"America/Sao_Paulo\""))
                .replace("America/Sao_Paulo", "-03:00");
        assertEquals(ZoneOffset.UTC, CompiledModelCanonicalJsonReader.fromJson(json).getSettings().zoneId());
    }
}
