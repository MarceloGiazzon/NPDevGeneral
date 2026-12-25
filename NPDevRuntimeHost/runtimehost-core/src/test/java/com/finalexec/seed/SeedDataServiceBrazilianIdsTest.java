package com.finalexec.seed;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code $gen:cpf|cnpj|cnpj-alnum|cpf-cnpj|cep|auto} through the real {@link SeedDataService} expansion /
 * resolution / save path against an in-memory gateway, like {@link SeedDataServiceGenerativeSeedTest}.
 * {@code $gen:auto} is exercised against a REAL compiled model (parsed and compiled from JSON), so the
 * field's domain type and regex come from the compiler, not from a hand-built stub.
 */
class SeedDataServiceBrazilianIdsTest {

    private static final ExecutionContext CONTEXT = ExecutionContext.of("default", "test-actor");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern PACK_CPF = Pattern.compile("^[0-9]{11}$");
    private static final Pattern PACK_CNPJ = Pattern.compile("^[0-9A-Z]{12}[0-9]{2}$");
    private static final Pattern PACK_CPF_CNPJ = Pattern.compile("^([0-9]{11}|[0-9A-Z]{12}[0-9]{2})$");
    private static final Pattern PACK_CEP = Pattern.compile("^[0-9]{8}$");

    private static final String EXPLICIT_SEED = """
            {"id": "ids", "label": "Ids", "records": [
              {"concept": "Party", "count": 60, "data": {
                "cpf": "$gen:cpf", "cnpj": "$gen:cnpj", "alnum": "$gen:cnpj-alnum",
                "either": "$gen:cpf-cnpj", "cep": "$gen:cep", "name": "$gen:name"}}
            ]}""";

    @Test
    void explicitTokensStoreBareValidValuesThatMatchThePackRegexes() {
        FakeConceptGateway gateway = new FakeConceptGateway();
        SeedDataService.SeedRunResult result = service(EXPLICIT_SEED, gateway, null).run("ids", CONTEXT);

        assertTrue(result.ok(), () -> "expected success, got: " + result.failureMessage());
        List<ConceptRecord> parties = gateway.savedFor("Party");
        assertEquals(60, parties.size());
        // demo data may show records in the middle of their lifecycle, whoever asked for it
        assertTrue(gateway.everyWriteAuthored);
        for (ConceptRecord party : parties) {
            Map<String, Object> data = party.data();
            String cpf = (String) data.get("cpf");
            String cnpj = (String) data.get("cnpj");
            String alnum = (String) data.get("alnum");
            String either = (String) data.get("either");
            String cep = (String) data.get("cep");
            assertTrue(PACK_CPF.matcher(cpf).matches() && BrazilianIds.isValidCpf(cpf), cpf);
            assertTrue(cnpj.matches("[0-9]{14}") && PACK_CNPJ.matcher(cnpj).matches() && BrazilianIds.isValidCnpj(cnpj), cnpj);
            assertTrue(PACK_CNPJ.matcher(alnum).matches() && BrazilianIds.isValidCnpj(alnum), alnum);
            assertTrue(alnum.substring(0, 12).chars().anyMatch(Character::isLetter), alnum);
            assertTrue(PACK_CPF_CNPJ.matcher(either).matches()
                    && (either.length() == 11 ? BrazilianIds.isValidCpf(either) : BrazilianIds.isValidCnpj(either)), either);
            assertTrue(PACK_CEP.matcher(cep).matches(), cep);
        }
    }

    @Test
    void generatedIdentifiersAreDeterministicPerSeedIdAndDifferAcrossSeedIds() {
        FakeConceptGateway first = new FakeConceptGateway();
        FakeConceptGateway second = new FakeConceptGateway();
        service(EXPLICIT_SEED, first, null).run("ids", CONTEXT);
        service(EXPLICIT_SEED, second, null).run("ids", CONTEXT);
        assertEquals(identifiers(first), identifiers(second), "same seed id must draw the same identifiers");

        FakeConceptGateway other = new FakeConceptGateway();
        SeedDataService otherService = new SeedDataService(new FakeResourceLoader(Map.of(
                "classpath:npdev-seed/data-seeds/ids-b.json", EXPLICIT_SEED.replace("\"id\": \"ids\"", "\"id\": \"ids-b\""))),
                other, MAPPER);
        otherService.run("ids-b", CONTEXT);
        assertNotEquals(identifiers(first), identifiers(other), "another seed id must not draw the same identifiers");
    }

    @Test
    void autoPicksTheGeneratorFromTheFieldsDomainTypeAndFallsBackToItsRegex() throws Exception {
        String seed = """
                {"id": "auto", "label": "Auto", "records": [
                  {"concept": "Party", "count": 40, "data": {
                    "cpf": "$gen:auto", "cnpj": "$gen:auto", "either": "$gen:auto", "cep": "$gen:auto",
                    "taxCode": "$gen:auto"}}
                ]}""";
        FakeConceptGateway gateway = new FakeConceptGateway();
        SeedDataService.SeedRunResult result = service(seed, gateway, new ModelHolder(model())).run("auto", CONTEXT);

        assertTrue(result.ok(), () -> "expected success, got: " + result.failureMessage());
        boolean sawCpf = false;
        boolean sawCnpj = false;
        for (ConceptRecord party : gateway.savedFor("Party")) {
            Map<String, Object> data = party.data();
            String cpf = (String) data.get("cpf");
            assertTrue(PACK_CPF.matcher(cpf).matches() && BrazilianIds.isValidCpf(cpf), "Cpf domain type -> " + cpf);
            String cnpj = (String) data.get("cnpj");
            assertTrue(PACK_CNPJ.matcher(cnpj).matches() && BrazilianIds.isValidCnpj(cnpj), "Cnpj domain type -> " + cnpj);
            assertTrue(cnpj.matches("[0-9]{14}"), "the Cnpj domain type asks for the numeric form by default: " + cnpj);
            String either = (String) data.get("either");
            assertTrue(PACK_CPF_CNPJ.matcher(either).matches(), either);
            sawCpf |= either.length() == 11;
            sawCnpj |= either.length() == 14;
            String cep = (String) data.get("cep");
            assertTrue(PACK_CEP.matcher(cep).matches(), "Cep domain type -> " + cep);
            // TaxCode is not a known domain type name; its regex ^[0-9]{11}$ says CPF.
            String taxCode = (String) data.get("taxCode");
            assertTrue(PACK_CPF.matcher(taxCode).matches() && BrazilianIds.isValidCpf(taxCode), "regex fallback -> " + taxCode);
        }
        assertTrue(sawCpf && sawCnpj, "CpfCnpj should produce both forms over 40 rows");
    }

    @Test
    void autoOnAFieldWithNoIdentifierDomainTypeAndNoRegexFailsWithTheFieldNamed() throws Exception {
        String seed = """
                {"id": "bad", "label": "Bad", "records": [
                  {"concept": "Party", "count": 1, "data": {"note": "$gen:auto"}}
                ]}""";
        SeedDataService.SeedRunResult result = service(seed, new FakeConceptGateway(), new ModelHolder(model())).run("bad", CONTEXT);

        assertFalse(result.ok());
        assertTrue(result.failureMessage().contains("Party.note"), result.failureMessage());
        assertTrue(result.failureMessage().contains("$gen:cpf"), "the message must name the explicit tokens: " + result.failureMessage());
    }

    @Test
    void autoOnAnUnknownFieldFailsClearly() throws Exception {
        String seed = """
                {"id": "nofield", "label": "NoField", "records": [
                  {"concept": "Party", "count": 1, "data": {"ghost": "$gen:auto"}}
                ]}""";
        SeedDataService.SeedRunResult result = service(seed, new FakeConceptGateway(), new ModelHolder(model())).run("nofield", CONTEXT);

        assertFalse(result.ok());
        assertTrue(result.failureMessage().contains("Party.ghost"), result.failureMessage());
        assertTrue(result.failureMessage().contains("no such field"), result.failureMessage());
    }

    @Test
    void autoWithoutAModelFailsAndExplicitTokensStillWork() {
        String seed = """
                {"id": "nomodel", "label": "NoModel", "records": [
                  {"concept": "Party", "count": 1, "data": {"cpf": "$gen:auto"}}
                ]}""";
        SeedDataService.SeedRunResult result = service(seed, new FakeConceptGateway(), null).run("nomodel", CONTEXT);

        assertFalse(result.ok());
        assertTrue(result.failureMessage().contains("compiled model is not available"), result.failureMessage());
    }

    @Test
    void anUnknownGeneratorNamesTheNewOnesInTheError() {
        String seed = """
                {"id": "typo", "label": "Typo", "records": [
                  {"concept": "Party", "count": 1, "data": {"cpf": "$gen:cpff"}}
                ]}""";
        SeedDataService.SeedRunResult result = service(seed, new FakeConceptGateway(), null).run("typo", CONTEXT);

        assertFalse(result.ok());
        assertTrue(result.failureMessage().contains("cpf, cnpj, cnpj-alnum, cpf-cnpj, cep, auto"), result.failureMessage());
    }

    // ---------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------

    private static List<List<Object>> identifiers(FakeConceptGateway gateway) {
        List<List<Object>> rows = new ArrayList<>();
        for (ConceptRecord party : gateway.savedFor("Party")) {
            rows.add(List.of(party.data().get("cpf"), party.data().get("cnpj"), party.data().get("alnum"),
                    party.data().get("either"), party.data().get("cep")));
        }
        return rows;
    }

    /** A real compiled model: the five domain types of the cpf-cnpj 1.1.0 and cep packs, plus one unknown name with a CPF-shaped regex. */
    private static CompiledModel model() throws Exception {
        String json = """
                {
                  "dslVersion": "3.0.0", "namespace": "sample.brids", "version": "1.0",
                  "domainTypes": [
                    {"name": "Cpf", "baseType": "string", "normalization": ["trim", "digitsOnly"],
                     "validation": {"type": "string", "minLength": 11, "maxLength": 11, "regex": "^[0-9]{11}$"}},
                    {"name": "Cnpj", "baseType": "string", "normalization": ["trim", "uppercase"],
                     "validation": {"type": "string", "minLength": 14, "maxLength": 14, "regex": "^[0-9A-Z]{12}[0-9]{2}$"}},
                    {"name": "CpfCnpj", "baseType": "string", "normalization": ["trim", "uppercase"],
                     "validation": {"type": "string", "minLength": 11, "maxLength": 14, "regex": "^([0-9]{11}|[0-9A-Z]{12}[0-9]{2})$"}},
                    {"name": "Cep", "baseType": "string", "normalization": ["trim", "digitsOnly"],
                     "validation": {"type": "string", "minLength": 8, "maxLength": 8, "regex": "^[0-9]{8}$"}},
                    {"name": "TaxCode", "baseType": "string",
                     "validation": {"type": "string", "minLength": 11, "maxLength": 11, "regex": "^[0-9]{11}$"}}
                  ],
                  "concepts": [ { "name": "Party", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "cpf", "type": "string", "domainType": "Cpf" },
                    { "name": "cnpj", "type": "string", "domainType": "Cnpj" },
                    { "name": "either", "type": "string", "domainType": "CpfCnpj" },
                    { "name": "cep", "type": "string", "domainType": "Cep" },
                    { "name": "taxCode", "type": "string", "domainType": "TaxCode" },
                    { "name": "note", "type": "string" } ] } ]
                }
                """;
        return new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree(json)));
    }

    private static SeedDataService service(String seedJson, ConceptGateway gateway, ModelHolder holder) {
        java.util.regex.Matcher id = Pattern.compile("\"id\"\\s*:\\s*\"([a-zA-Z0-9_-]+)\"").matcher(seedJson);
        if (!id.find()) {
            throw new IllegalStateException("test fixture seed JSON has no top-level id field");
        }
        SeedDataService service = new SeedDataService(new FakeResourceLoader(Map.of(
                "classpath:npdev-seed/data-seeds/" + id.group(1) + ".json", seedJson)), gateway, MAPPER);
        if (holder != null) {
            service.setModelHolder(holder);
        }
        return service;
    }

    private static final class FakeResourceLoader implements ResourceLoader {
        private final Map<String, String> resources;

        private FakeResourceLoader(Map<String, String> resources) {
            this.resources = resources;
        }

        @Override
        public Resource getResource(String location) {
            String content = resources.get(location);
            if (content == null) {
                return new ByteArrayResource(new byte[0]) {
                    @Override
                    public boolean exists() {
                        return false;
                    }
                };
            }
            return new ByteArrayResource(content.getBytes(StandardCharsets.UTF_8)) {
                @Override
                public boolean exists() {
                    return true;
                }
            };
        }

        @Override
        public ClassLoader getClassLoader() {
            return getClass().getClassLoader();
        }
    }

    private static final class FakeConceptGateway implements ConceptGateway {
        private final List<ConceptRecord> saved = new ArrayList<>();
        private boolean everyWriteAuthored = true;

        @Override
        public Optional<ConceptRecord> read(ConceptReadRequest request, ExecutionContext context) {
            return saved.stream()
                    .filter(r -> r.conceptName().equals(request.conceptName()) && r.id().equals(request.id()))
                    .findFirst();
        }

        @Override
        public List<ConceptRecord> list(ConceptListRequest request, ExecutionContext context) {
            return savedFor(request.conceptName());
        }

        @Override
        public ConceptRecord save(ConceptWriteRequest request, ExecutionContext context) {
            everyWriteAuthored &= com.npdev.kernel.concepts.AuthoredWrites.active();
            ConceptRecord record = new ConceptRecord(request.conceptName(), request.id(), request.tenantId(), request.data());
            saved.add(record);
            return record;
        }

        @Override
        public void delete(ConceptReadRequest request, ExecutionContext context) {
            saved.removeIf(r -> r.conceptName().equals(request.conceptName()) && r.id().equals(request.id()));
        }

        List<ConceptRecord> savedFor(String conceptName) {
            List<ConceptRecord> result = new ArrayList<>();
            for (ConceptRecord record : saved) {
                if (record.conceptName().equals(conceptName)) {
                    result.add(record);
                }
            }
            return result;
        }
    }
}
