package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generator.dbconfig.GeneratedDatabasePlan;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.templates.TemplateEngine;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Emits an app's OWN account of itself, twice over: {@code static/info.json} (the model) and
 * {@code static/info.html} (a renderer over it). MONITOR_PLAN A1 / D2.
 *
 * <p><b>D2-a -- the split is by WHO KNOWS THE FACT, not by who writes the file.</b> Everything here
 * is derivable from the compiled model and the resolved database plan, so it survives copying the
 * app to another machine: URLs (as PATHS, composed against the live origin at render time),
 * monitoring endpoints, flows, concepts, the database engine's NAME.
 *
 * <p>Machine-specific facts -- the jar, the {@code _ops} toolbox, the model file, the DB file, the
 * super-user key file, the port, the PID -- are <b>deliberately absent</b>. {@code npdev monitor
 * probe} supplies them at display time, and the Monitor's inspector overlays them. Baking them is
 * exactly what PORT-1 spent 2026-08-10 removing from six emitters: an app handed to someone else
 * named a drive they did not have.
 *
 * <p><b>D2-b -- the page EMBEDS its JSON; it never {@code fetch()}es it.</b> The ops wrapper also
 * writes a copy at the output root that is meant to be opened via {@code file://} while the app is
 * OFF, and {@code fetch()} from a {@code file://} origin is blocked by every browser -- so a
 * fetch-based page renders EMPTY in precisely the state a user is diagnosing. The same bytes are
 * therefore carried twice: as {@code info.json} for the CLI and the Monitor, and inline in a
 * {@code <script type="application/json">} for the page.
 *
 * <p>Also why the page must not print {@code window.location.origin} blindly: under {@code file://}
 * that string is literally {@code "null"}, so the offline page used to show {@code null/api/flows}.
 * It now detects a non-http origin and says "start the app to get live URLs" instead of showing a
 * URL that cannot work.
 *
 * <p>Deliberately omits DB credentials and the JDBC URL: this file is served unauthenticated
 * (static content is exempt from the API-key filter), so only the engine name is safe to publish.
 */
public final class InfoPageEmitter extends AbstractEmitter {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    /** Pretty-printed so `info.json` is readable by the person diagnosing, and DIFFABLE -- the
     *  determinism check compares emitted bytes across two runs and a one-line blob reports every
     *  change as "the whole file". */
    private static final ObjectWriter JSON_WRITER = OBJECT_MAPPER.writerWithDefaultPrettyPrinter();

    public static final String SCHEMA_VERSION = "npdev-app-info.v1";

    public InfoPageEmitter(TemplateEngine templates, GeneratedSourceWriter writer) {
        super(templates, writer);
    }

    /**
     * @param loginPageEmitted whether this app ships {@code static/login.html} (jwt auth AND the business UI, see
     *                         {@link LoginPageEmitter}); an api-key app has no such page, and listing it sent the reader
     *                         to a 404.
     */
    public void emit(CompiledModel model, GeneratedDatabasePlan databasePlan, boolean loginPageEmitted) {
        Map<String, Object> info = buildInfo(model, databasePlan, loginPageEmitted);
        String json = toJson(info);

        writer.writeRelative("src/main/resources/static/info.json", json + "\n");

        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("namespace", model.getNamespace() == null ? "" : model.getNamespace());
        // The SAME bytes the .json file carries. Escaping "</" is what stops a concept named
        // `</script>` from terminating the tag early.
        ctx.put("infoJson", json.replace("</", "<\\/"));
        // LOTE 3: the page is also opened from file:// (starter.html, app off), where /np-page.css and /npdev-i18n.js
        // cannot load -- so the stylesheet, the catalogue runtime and np-page.js are carried inline, like the data.
        ctx.put("pageCss", PeripheralPageAssetsEmitter.inlineSafe(PeripheralPageAssetsEmitter.pageCss(templates)));
        ctx.put("i18nRuntime", PeripheralPageAssetsEmitter.inlineSafe(PeripheralPageAssetsEmitter.i18nRuntime(templates)));
        ctx.put("pageJs", PeripheralPageAssetsEmitter.inlineSafe(PeripheralPageAssetsEmitter.pageJs(templates)));
        ctx.put("i18nJson", PageI18n.inlineJson(model, "info.", "pages.chrome."));
        writer.writeRelative("src/main/resources/static/info.html", templates.render("info-page.mustache", ctx));
    }

    /**
     * The record list. One row is {@code {section, property, path|value, openable, important}}.
     *
     * <p>A row carries a {@code path} (relative, composed with the live origin at render time) OR a
     * literal {@code value}. It never carries an absolute URL, because the HTTP port is a deployment
     * choice made after generation -- and never an absolute filesystem path, because that is a fact
     * about the generating machine rather than about the app.
     */
    static Map<String, Object> buildInfo(CompiledModel model, GeneratedDatabasePlan databasePlan, boolean loginPageEmitted) {
        List<Map<String, Object>> records = new ArrayList<>();

        records.add(labelled(url("URLs", "Base URL", "/"), "info.row.baseUrl", null));
        records.add(labelled(url("URLs", "Home", "/"), "info.row.home", null));
        if (loginPageEmitted) {
            records.add(labelled(url("URLs", "Login", "/login.html"), "info.row.login", null));
        }
        records.add(labelled(url("URLs", "Operator UI", "/npdev-ui"), "info.row.operatorUi", null));
        records.add(labelled(url("URLs", "Business UI", "/npdev-business-ui/"), "info.row.businessUi", null));
        records.add(labelled(url("URLs", "Control Panel", "/control-panel.html"), "info.row.controlPanel", null));
        records.add(labelled(url("URLs", "Agent Prompter", "/agent-prompter.html"), "info.row.agentPrompter", null));
        records.add(labelled(url("URLs", "App tree", "/app-tree.html"), "info.row.appTree", null));
        records.add(labelled(url("URLs", "Info page (this page)", "/info.html"), "info.row.infoPage", null));
        // OPS-1: the header NAME plus where the key lives -- never a key value. There is no fixed
        // dev credential any more (T1/C2); the first boot generates one into secrets/api-key.env.
        // This file is served unauthenticated, so the real key must never appear here.
        records.add(labelled(literal("URLs", "API key header", "X-Api-Key: <key from secrets/api-key.env>", false),
                "info.row.keyHeader", null));

        records.add(labelled(url("Monitoring", "Health", "/actuator/health"), "info.row.health", null));
        // AMBIGUOUS row settled (helpers/info-field-partition.md): a ROUTE is generated; a COUNT
        // would be probed. Both of these are routes.
        records.add(labelled(url("Monitoring", "Audit", "/api/audit"), "info.row.audit", null));
        records.add(labelled(url("Monitoring", "Storage summary", "/api/admin/storage/summary"), "info.row.storageSummary", null));

        records.add(labelled(url("Flows", "Flows list", "/api/flows"), "info.row.flowsList", null));
        for (String flow : flowNames(model)) {
            records.add(labelled(url("Flows", "Execute " + flow, "/api/flows/" + encodePathSegment(flow) + "/execute"),
                    "info.row.executeFlow", Map.of("name", flow)));
        }

        for (Map<String, String> concept : conceptRoutes(model)) {
            records.add(labelled(url("Concepts", "CRUD " + concept.get("name"), "/api/" + concept.get("route")),
                    "info.row.crudConcept", Map.of("name", concept.get("name"))));
        }

        // AMBIGUOUS row settled: the old ops-wrapper page appeared to list "DB engine" twice, but the
        // two occurrences are the branches of one if/else -- exactly one is ever emitted. So: once.
        records.add(labelled(literal("Database", "DB engine",
                databasePlan == null ? "in-memory" : databasePlan.engine().externalName(), false), "info.row.dbEngine", null));

        Map<String, Object> info = new LinkedHashMap<>();
        info.put("schemaVersion", SCHEMA_VERSION);
        info.put("namespace", model.getNamespace() == null ? "" : model.getNamespace());
        info.put("dbEngine", databasePlan == null ? "in-memory" : databasePlan.engine().externalName());
        info.put("flows", flowNames(model));
        info.put("concepts", conceptRoutes(model));
        info.put("records", records);
        // Stated IN the artefact rather than only in this comment: a reader holding info.json needs
        // to know that the paths it does not contain are not missing, they are probed.
        info.put("probedFacts", List.of(
                "jarPath", "opsDir", "modelPath", "dbFile", "superUserKeyFile",
                "port", "pid", "health", "dockerState"));
        info.put("probedBy", "npdev monitor probe --app-dir <this app>");
        info.put("note", "Portable facts only. Anything true of one machine rather than of this app "
                + "is supplied by `npdev monitor probe` at display time and is never written here.");
        return info;
    }

    /** The catalogue ids of the section headings, keyed by the stable English section name. */
    private static final Map<String, String> SECTION_IDS = Map.of(
            "URLs", "info.section.urls", "Monitoring", "info.section.monitoring", "Flows", "info.section.flows",
            "Concepts", "info.section.concepts", "Database", "info.section.database");

    /**
     * LOTE 3: the page shows a row in the visitor's language. {@code section} and {@code property} stay the stable
     * English the CLI, the Monitor and the browser routines read; {@code sectionId} / {@code labelId} (+ optional
     * {@code labelVars}) are the catalogue ids the page draws them with, the English text being the fallback.
     */
    private static Map<String, Object> labelled(Map<String, Object> row, String labelId, Map<String, String> vars) {
        row.put("sectionId", SECTION_IDS.get(String.valueOf(row.get("section"))));
        row.put("labelId", labelId);
        if (vars != null) {
            row.put("labelVars", new LinkedHashMap<>(vars));
        }
        return row;
    }

    private static Map<String, Object> url(String section, String property, String path) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("section", section);
        row.put("property", property);
        row.put("path", path);
        row.put("openable", true);
        row.put("important", false);
        return row;
    }

    private static Map<String, Object> literal(String section, String property, String value, boolean important) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("section", section);
        row.put("property", property);
        row.put("value", value);
        row.put("openable", false);
        row.put("important", important);
        return row;
    }

    private static List<String> flowNames(CompiledModel model) {
        List<String> names = new ArrayList<>();
        for (CompiledFlow flow : model.getFlows()) {
            if (flow == null || flow.getName() == null || flow.getName().isBlank()) {
                continue;
            }
            names.add(flow.getName());
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    private static List<Map<String, String>> conceptRoutes(CompiledModel model) {
        List<Map<String, String>> concepts = new ArrayList<>();
        for (CompiledConcept concept : model.getConcepts()) {
            if (concept == null || concept.getName() == null) {
                continue;
            }
            if (concept.isSystem()) {
                // REG-339: a system concept has no REST route, so the info page must not advertise one.
                continue;
            }
            String tableName = concept.getTableName();
            if (tableName == null || tableName.isBlank()) {
                continue;
            }
            Map<String, String> row = new LinkedHashMap<>();
            row.put("name", concept.getName());
            // REG-270: the served REST collection name, not the physical table name.
            row.put("route", com.npdev.dsl.v1.compiled.SqlIdentifierSupport.restCollectionName(concept, model.getContexts()));
            concepts.add(row);
        }
        concepts.sort(Comparator.comparing(row -> row.get("name"), String.CASE_INSENSITIVE_ORDER));
        return concepts;
    }

    /** Percent-encodes what a path segment must not contain. Deliberately not URLEncoder, which is
     *  form encoding: it turns a space into '+', which is wrong inside a path. */
    private static String encodePathSegment(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (byte b : value.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            int ch = b & 0xFF;
            boolean unreserved = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9') || ch == '-' || ch == '.' || ch == '_' || ch == '~';
            if (unreserved) {
                out.append((char) ch);
            } else {
                out.append('%').append(String.format("%02X", ch));
            }
        }
        return out.toString();
    }

    private static String toJson(Object value) {
        try {
            return JSON_WRITER.writeValueAsString(value);
        } catch (IOException exception) {
            throw new RuntimeException("Failed serializing info.json", exception);
        }
    }
}
