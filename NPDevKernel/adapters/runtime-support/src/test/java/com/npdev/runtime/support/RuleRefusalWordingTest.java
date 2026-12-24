package com.npdev.runtime.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.i18n.RuleRefusalText;
import com.npdev.kernel.ports.InvariantEngine;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A refused rule is worded for the person (labels, their language); the expression stays for tools. */
class RuleRefusalWordingTest {

    private static final String MODEL = """
        { "namespace": "rule.wording", "dslVersion": "3.0.0", "version": "1.0",
          %s
          "concepts": [
            { "name": "Booking",
              "fields": [
                { "name": "id", "type": "uuid", "id": true, "required": true },
                { "name": "startsOn", "type": "integer", "ui": { "label": { "default": "Starts", "pt-BR": "In\\u00edcio" } } },
                { "name": "endsOn", "type": "integer", "ui": { "label": { "default": "Ends", "pt-BR": "Fim" } } },
                { "name": "note", "type": "string" } ],
              "invariants": [ { "name": "EndsAfterStart", "expr": "endsOn > startsOn && note != 'startsOn'" } ] }
          ]
        }
        """;

    @AfterEach
    void noRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static CompiledModel model(String settings) throws Exception {
        return new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL.formatted(settings))));
    }

    private static InvariantEngine.Violation refusal(CompiledModel model) {
        Map<String, Object> payload = new LinkedHashMap<>(Map.of(
                "id", java.util.UUID.randomUUID().toString(), "startsOn", 5, "endsOn", 2, "note", "x"));
        CompiledConcept booking = model.findConcept("Booking").orElseThrow();
        List<String> refs = booking.getInvariants().stream().map(invariant -> invariant.getRef()).toList();
        List<InvariantEngine.Violation> violations = CelInvariantEngine.fromCompiledModel(model)
                .evaluate(new InvariantEngine.InvariantEvaluationRequest("Booking", payload, refs,
                        new InvariantEngine.EvaluationMetadata("f", "s", 0,
                                com.npdev.kernel.FlowStepDefinition.InvariantCheckpoint.PRE, null),
                        Map.of()))
                .violations();
        assertEquals(1, violations.size(), violations.toString());
        return violations.get(0);
    }

    private static void requestWith(String header, String value) {
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> "getHeader".equals(method.getName()) && header.equals(args[0]) ? value : null);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @Test
    void namesTheFieldsByLabelAndKeepsTheExpressionForTools() throws Exception {
        InvariantEngine.Violation violation = refusal(model(""));
        assertEquals("A rule does not allow these values. Check: Ends, Starts, Note.", violation.message());
        assertEquals("INVARIANT_FAIL", violation.code());
        assertEquals("endsOn > startsOn && note != 'startsOn'", violation.details().get("expression"));
    }

    @Test
    void speaksTheLanguageThePersonChose() throws Exception {
        CompiledModel model = model("");
        requestWith("X-Tag-locale", "pt-BR");
        assertEquals("Uma regra não permite estes valores. Confira: Fim, Início, Note.", refusal(model).message());
    }

    @Test
    void anAppDeclaredPortugueseStaysPortugueseForAnEnglishBrowser() throws Exception {
        CompiledModel model = model("\"experiences\": [ { \"name\": \"admin\", \"admin\": { \"locale\": \"pt-BR\" } } ],");
        requestWith("Accept-Language", "en-US,en;q=0.9");
        assertEquals("Uma regra não permite estes valores. Confira: Fim, Início, Note.", refusal(model).message());
    }

    @Test
    void anAppThatDeclaresNoLanguageFollowsTheBrowser() throws Exception {
        CompiledModel model = model("");
        requestWith("Accept-Language", "pt-BR,pt;q=0.9");
        assertEquals("Uma regra não permite estes valores. Confira: Fim, Início, Note.", refusal(model).message());
    }

    @Test
    void aRefusedStatusChangeAndAnEmptyRequiredFieldAreWordedToo() throws Exception {
        CompiledModel model = model("");
        CompiledConcept booking = model.findConcept("Booking").orElseThrow();
        assertEquals("A rule does not allow the change from Draft to Done. Check: Ends.",
                RuleRefusalText.changeRefused(model.getSettings(), booking, "status", "Draft", "Done",
                        List.of("endsOn"), null));
        assertEquals("Para mudar para Done, preencha: Fim.",
                RuleRefusalText.needs(model.getSettings(), booking, "status", "Done", List.of("endsOn"), "pt-BR"));
        assertEquals("Você não tem permissão para mudar de Draft para Done.",
                RuleRefusalText.notAllowed(model.getSettings(), booking, "status", "Draft", "Done", "pt"));
    }

    @Test
    void readsOnlyThisRecordsFields() throws Exception {
        CompiledConcept booking = model("").findConcept("Booking").orElseThrow();
        assertEquals(List.of("endsOn"), RuleRefusalText.fieldsNamedBy(booking, "record.endsOn > 0"));
        assertEquals(List.of("note"), RuleRefusalText.fieldsNamedBy(booking, "note != 'endsOn' && $user.startsOn == 1"));
        assertEquals(List.of("startsOn"), RuleRefusalText.fieldsNamedBy(booking, "startsOn.endsOn > 0"));
        assertEquals(List.of(), RuleRefusalText.fieldsNamedBy(booking, "other.endsOn > 0"));
    }
}
