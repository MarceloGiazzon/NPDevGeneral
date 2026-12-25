package com.finalexec.api;

import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.concepts.ConceptStoreUniqueViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A concept's {@code access.write} rule refusing a save/delete is a 403, on every route that can
 * reach the Concept Gateway -- generated CRUD, flows, the agent's loopback calls. Without this,
 * {@link ConceptGatewayAccessDeniedException} escaped the generated CRUD controllers as a raw 500
 * (found live on Pigmentampas: a customer creating an order in another customer's name), while the
 * query controller already mapped the same exception to 403 by hand. Same {@code {code, message}}
 * body shape the runtime uses for {@code not_found}. A write the model's declared rules refuse
 * ({@link ConceptGatewaySemanticException}) is the same shape with a 422, for the routes that do not
 * map it themselves.
 */
@RestControllerAdvice
public class ConceptAccessDeniedAdvice {

    @ExceptionHandler(ConceptGatewayAccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> accessDenied(ConceptGatewayAccessDeniedException denied) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", denied.code());
        body.put("message", denied.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
    }

    @ExceptionHandler(ConceptGatewaySemanticException.class)
    public ResponseEntity<Map<String, Object>> refusedByModelRules(ConceptGatewaySemanticException refused) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", refused.code());
        body.put("message", refused.getMessage());
        body.putAll(refused.rule()); // "invariant"/"expression" for tools; the message is for the person
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    /** A value or an id another row already has, one of a deleted record included: the answer the aggregate route gives. */
    @ExceptionHandler(ConceptStoreUniqueViolationException.class)
    public ResponseEntity<Map<String, Object>> alreadyTaken(ConceptStoreUniqueViolationException taken) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "unique_integrity_failed");
        body.put("message", taken.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }
}
