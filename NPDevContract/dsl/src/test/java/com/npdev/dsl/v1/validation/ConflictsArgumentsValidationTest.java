package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** B35: {@code conflicts()} takes one resource field or a list of them; every argument is a field name. */
class ConflictsArgumentsValidationTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "!conflicts(nurseId, startsAt, minutes, id)",
            "!conflicts([nurseId, pharmacistId], startsAt, minutes, id)",
            "!overlapsProvider([nurseId], startsAt, minutes)"
    })
    void acceptsFieldNames(String expression) throws Exception {
        assertEquals(List.of(), errors(expression));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "!conflicts(['nurseId', 'pharmacistId'], startsAt, minutes, id)",
            "!conflicts([nurseId, nurseId], startsAt, minutes, id)",
            "!conflicts([], startsAt, minutes, id)",
            "!conflicts('nurseId', startsAt, minutes, id)",
            "status == 'DRAFT' || !conflicts(nurseId, [startsAt], minutes, id)"
    })
    void refusesAnythingElseBecauseTheRunningAppCouldNotReadIt(String expression) throws Exception {
        List<String> errors = errors(expression);

        assertTrue(errors.stream().anyMatch(error -> error.contains("takes field names")), errors.toString());
    }

    @Test
    void aMisspelledFieldInTheListIsStillAnUnknownField() throws Exception {
        List<String> errors = errors("!conflicts([nurseId, pharmacist], startsAt, minutes, id)");

        assertTrue(errors.stream().anyMatch(error -> error.contains("unknown field pharmacist")), errors.toString());
    }

    private static List<String> errors(String expression) throws Exception {
        String model = """
                {"dslVersion":"3.0.0","namespace":"visits.test","version":"1.0","concepts":[
                  {"name":"Visit","fields":[
                    {"name":"id","type":"uuid","id":true,"required":true},
                    {"name":"nurseId","type":"string"},
                    {"name":"pharmacistId","type":"string"},
                    {"name":"status","type":"string"},
                    {"name":"startsAt","type":"datetime","required":true},
                    {"name":"minutes","type":"int","required":true}],
                   "invariants":[{"name":"NoDoubleBooking","expr":%s}]}]}"""
                .formatted(new ObjectMapper().writeValueAsString(expression));
        return new SemanticValidator().validate(new JsonModelParser().parse(new ObjectMapper().readTree(model)));
    }
}
