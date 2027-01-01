package com.npdev.dsl.v1.compiled;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Move 6 Move A: the closed catalogue of platform-owned UI string ids and their English defaults.
 * This is the fix for the fault line named in {@code docs/MOVE6_TYPED_SURFACE_PLAN.md} §2 -- every
 * generated app's Aggregate Workbench page mixed English platform text with Portuguese literal
 * fallbacks baked into the compiler/template (e.g. "Save" beside "Adicionar"). An app overrides any
 * subset of these ids via {@code model.backOffice.strings}; every id not overridden keeps this
 * English default, so a model that declares no {@code settings} block renders coherent English
 * instead of today's mix. Referenced by both {@link CompiledSettings} (merges app overrides on top)
 * and {@code AutoPanelExpander} (bakes the resolved value into compiled panelAction/picker labels).
 */
public final class PlatformStrings {
    public static final Map<String, String> DEFAULTS;
    private static final Map<String, String> PORTUGUESE;

    static {
        Map<String, String> d = new LinkedHashMap<>();
        d.put("workbench.header", "Header");
        d.put("workbench.readOnly", "Read-only");
        d.put("workbench.editingDisabled", "Editing is disabled in this state.");
        d.put("workbench.revert", "revert");
        d.put("workbench.revertTitle", "Discard changes in this region");
        d.put("workbench.saved", "Saved");
        d.put("workbench.saving", "Saving");
        d.put("state.phase", "Phase");
        d.put("action.select", "Select");
        d.put("action.add", "Add");
        d.put("action.cancel", "Cancel");
        d.put("action.save", "Save");
        d.put("action.delete", "Delete");
        d.put("action.new", "New");
        d.put("shell.signedInAs", "Signed in as");
        d.put("shell.changePassword", "Change password");
        d.put("shell.inviteUser", "Invite user");
        d.put("shell.signOut", "Sign out");
        d.put("shell.notSignedIn", "Not signed in");
        d.put("shell.toggleMenu", "Collapse/expand menu");
        d.put("shell.quickAccess", "Quick access");
        d.put("shell.toggleRightbar", "Show/hide side panel");
        d.put("shell.security", "Security");
        // The two navigation groups the business UI derives when appShell does not place a
        // concept/panel. Were the literal Portuguese "Dados"/"Paineis" in business-ui-app.mustache,
        // so every English app's sidebar showed Portuguese headings.
        d.put("shell.navData", "Data");
        d.put("shell.navPanels", "Panels");
        // The sentences a person reads when a rule refuses a write (kernel RuleRefusalText).
        d.put("server.rule.reserved", "Already booked at this time. Check: {fields}.");
        d.put("server.rule.refused", "A rule does not allow these values.");
        d.put("server.rule.refusedFields", "A rule does not allow these values. Check: {fields}.");
        d.put("server.rule.change", "A rule does not allow the change from {from} to {to}.");
        d.put("server.rule.changeFields", "A rule does not allow the change from {from} to {to}. Check: {fields}.");
        d.put("server.rule.closed", "This record is {state}, a final state: only an administrator can change or delete it.");
        d.put("server.rule.hiddenField", "{field} is not shown to you on every record, so it cannot be used to total or group records.");
        d.put("server.rule.file", "{field} does not take this file. Upload the file again.");
        d.put("server.rule.notAllowed", "You are not allowed to change this from {from} to {to}.");
        d.put("server.rule.needs", "To change to {to}, fill in: {fields}.");
        d.put("server.rule.parent", "A rule of the related record ({parent}) does not allow this.");
        d.put("server.rule.parentFields", "A rule of the related record ({parent}) does not allow this. Check: {fields}.");
        d.put("server.rule.createState", "A new record starts as {initial}; it cannot be created as {state}.");
        // REG-146: Map.copyOf(d) here (rather than Collections.unmodifiableMap) is what actually
        // made this nondeterministic -- JDK's ImmutableCollections implementation deliberately
        // randomizes iteration order per JVM run (a JEP 269 hash-flood mitigation), discarding the
        // LinkedHashMap insertion order built above despite reading as ordered at this call site.
        // CompiledSettings.getStrings() (a LinkedHashMap seeded from these DEFAULTS, app overrides
        // merged on top) inherited that randomized order, which BusinessUiEmitter then serializes
        // verbatim into every generated app's workbench-page.html.mustache i18n blob --
        // byte-different output between two back-to-back generations of the identical model.
        // Collections.unmodifiableMap preserves the LinkedHashMap's real insertion order while
        // staying just as immutable to callers.
        DEFAULTS = Collections.unmodifiableMap(d);

        // backOffice.locale "pt*" (REG-349: a Portuguese app is Portuguese everywhere, not only in the shell
        // chrome; the rest of the platform text lives in the generator's npdev-i18n catalogue). Brazilian
        // Portuguese, with accents.
        Map<String, String> pt = new LinkedHashMap<>();
        pt.put("workbench.header", "Cabeçalho");
        pt.put("workbench.readOnly", "Somente leitura");
        pt.put("workbench.editingDisabled", "A edição está desativada neste estado.");
        pt.put("workbench.revert", "desfazer");
        pt.put("workbench.revertTitle", "Descartar as alterações desta região");
        pt.put("workbench.saved", "Salvo");
        pt.put("workbench.saving", "Salvando");
        pt.put("state.phase", "Fase");
        pt.put("action.select", "Selecionar");
        pt.put("action.add", "Adicionar");
        pt.put("action.cancel", "Cancelar");
        pt.put("action.save", "Salvar");
        pt.put("action.delete", "Excluir");
        pt.put("action.new", "Novo");
        pt.put("shell.signedInAs", "Conectado como");
        pt.put("shell.changePassword", "Alterar senha");
        pt.put("shell.inviteUser", "Convidar usuário");
        pt.put("shell.signOut", "Sair");
        pt.put("shell.notSignedIn", "Não autenticado");
        pt.put("shell.toggleMenu", "Recolher/expandir menu");
        pt.put("shell.quickAccess", "Acesso rápido");
        pt.put("shell.toggleRightbar", "Mostrar/ocultar painel lateral");
        pt.put("shell.security", "Segurança");
        pt.put("shell.navData", "Dados");
        pt.put("shell.navPanels", "Painéis");
        pt.put("server.rule.reserved", "Já existe uma reserva neste horário. Confira: {fields}.");
        pt.put("server.rule.refused", "Uma regra não permite estes valores.");
        pt.put("server.rule.refusedFields", "Uma regra não permite estes valores. Confira: {fields}.");
        pt.put("server.rule.change", "Uma regra não permite a mudança de {from} para {to}.");
        pt.put("server.rule.changeFields", "Uma regra não permite a mudança de {from} para {to}. Confira: {fields}.");
        pt.put("server.rule.closed", "Este registro está como {state}, um estado final: só um administrador pode alterá-lo ou excluí-lo.");
        pt.put("server.rule.hiddenField", "{field} não aparece para você em todos os registros, então não pode ser usado para totalizar ou agrupar registros.");
        pt.put("server.rule.file", "{field} não aceita este arquivo. Envie o arquivo novamente.");
        pt.put("server.rule.notAllowed", "Você não tem permissão para mudar de {from} para {to}.");
        pt.put("server.rule.needs", "Para mudar para {to}, preencha: {fields}.");
        pt.put("server.rule.parent", "Uma regra do registro relacionado ({parent}) não permite isto.");
        pt.put("server.rule.parentFields",
                "Uma regra do registro relacionado ({parent}) não permite isto. Confira: {fields}.");
        pt.put("server.rule.createState", "Um registro novo começa como {initial}; não pode ser criado como {state}.");
        PORTUGUESE = Collections.unmodifiableMap(pt);
    }

    /** Locale-specific defaults layered over {@link #DEFAULTS} before the app's own strings. */
    public static Map<String, String> localeDefaults(String locale) {
        return locale != null && locale.trim().toLowerCase(java.util.Locale.ROOT).startsWith("pt")
                ? PORTUGUESE : Map.of();
    }

    private PlatformStrings() {
    }
}
