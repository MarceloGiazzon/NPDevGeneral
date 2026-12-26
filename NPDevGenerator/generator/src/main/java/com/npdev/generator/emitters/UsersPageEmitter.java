package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.templates.TemplateEngine;

import java.util.Map;

/**
 * Emits {@code static/users.html} for every jwt-mode app -- the tenant administrator's Users screen (list,
 * invite, roles, deactivate/reactivate, reset two-step sign-in, end sessions), backed by
 * {@code AppUsersController} ({@code /api/app-users}). Same jwt-mode gating and fixed-content
 * (deterministic) shape as {@link SecurityPageEmitter}: the page holds no user and no role; both are read at
 * run time, and the server decides who may see them.
 */
public final class UsersPageEmitter extends AbstractEmitter {

    public static final String RELATIVE_PATH = "src/main/resources/static/users.html";

    public UsersPageEmitter(TemplateEngine templates, GeneratedSourceWriter writer) {
        super(templates, writer);
    }

    /** Emit the page. {@code jwtMode == false} is a no-op (apiKey apps have no user accounts to manage). */
    public void emit(String appName, boolean jwtMode, CompiledModel model) {
        if (!jwtMode) {
            return;
        }
        writer.writeRelative(RELATIVE_PATH, templates.render("users-page.html.mustache", Map.of(
                "appName", appName == null || appName.isBlank() ? "NPDev Generated App" : appName.trim(),
                "i18nJson", PageI18n.inlineJson(model),
                "anonymiseConcept", anonymiseConcept(model)
        )));
    }

    /**
     * The identity pack's User concept when the model marks data on it as personal, else "" (no "Anonymise personal
     * data" on the Users screen: the server would refuse with noPersonalData, e.g. an older identity pack).
     */
    private static String anonymiseConcept(CompiledModel model) {
        if (model == null) {
            return "";
        }
        return model.getConcepts().stream()
                .filter(concept -> concept.getOrigin() != null && "identity".equalsIgnoreCase(concept.getOrigin().packId()))
                .filter(concept -> concept.getName().equals("User") || concept.getName().endsWith("::User"))
                .filter(concept -> BusinessUiEmitter.isAnonymisable(concept, model.getConcepts()))
                .map(CompiledConcept::getName)
                .findFirst()
                .orElse("");
    }
}
