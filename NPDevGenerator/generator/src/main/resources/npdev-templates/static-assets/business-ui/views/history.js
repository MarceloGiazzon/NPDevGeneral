/* NPDev business UI -- record History detail section (UI-4).
 * Repo: NPDevGenerator/generator/src/main/resources/npdev-templates/static-assets/business-ui/views/history.js
 * App:  static/npdev-business-ui/views/history.js  (verbatim copy; NOT Mustache)
 *
 * Data: GET /api/audit?resourceType=<CONCEPT UPPER>&resourceId=<id>&limit=50
 *   (npdev-runtime-audit-controller.mustache; rows newest-first -- JdbcAuditLogStore ORDER BY ts_ms DESC,
 *    InProcAuditLogStore DESC_ORDER). Each row: { auditId, timestampMs, actorId, action
 *    ("CRUD_CREATE"|"CRUD_UPDATE"|"CRUD_DELETE"|...), outcome, meta: { operation, fieldDiff, fieldChanges } }.
 *   resourceType is the concept name UPPERCASED by GeneratedCrudRuntimeSupport.appendCrudAudit
 *   (Locale.ROOT); the JDBC store compares it exactly, so the client must upper-case too.
 *   Requires Permission.READ_AUDIT (built-in ADMIN only, RolePermissions.java:34-35) -> 403 otherwise.
 *
 * ctx (built by app.js openDetails, UI-4 step 5):
 *   { concept, record, helpers: { fetchJson(url, opts), headers(), field(name), renderValue(el, field, value),
 *     canRestore(field), restoreValue(field, value) } }
 *
 * A past value can be put back one field at a time. canRestore answers whether this person may edit the field;
 * restoreValue writes it through the record's ordinary update, so the server's permissions, rules and audit apply.
 */
(function () {
  "use strict";

  // Pure: prefer the structured meta.fieldChanges (JSON string, UI-4 server step) and fall back to
  // parsing the legacy "a: x -> y; b: p -> q" meta.fieldDiff (ambiguous if a value contains "; ").
  function parseChanges(meta) {
    if (!meta) { return []; }
    if (meta.fieldChanges) {
      try {
        var parsed = JSON.parse(meta.fieldChanges);
        if (Array.isArray(parsed)) { return parsed; }
      } catch (ignored) { /* fall through to the legacy string */ }
    }
    if (!meta.fieldDiff) { return []; }
    return String(meta.fieldDiff).split("; ").map(function (part) {
      var colon = part.indexOf(": ");
      var arrow = part.indexOf(" -> ", colon + 2);
      if (colon < 0 || arrow < 0) { return { field: part, before: "", after: "" }; }
      return { field: part.slice(0, colon), before: part.slice(colon + 2, arrow), after: part.slice(arrow + 4) };
    });
  }

  function actionLabel(action) {
    switch (action) {
      case "CRUD_CREATE": return NPDevI18n.t("views.history.actionCreated", "Created");
      case "CRUD_UPDATE": return NPDevI18n.t("views.history.actionUpdated", "Updated");
      case "CRUD_DELETE": return NPDevI18n.t("views.history.actionDeleted", "Deleted");
      case "CRUD_RESTORE": return NPDevI18n.t("views.history.actionRestored", "Restored");
      default: return action;
    }
  }

  function shown(value) {
    return value === null || value === undefined || value === "null" || value === "" ? "—" : String(value);
  }

  // Field types whose recorded text is drawn like the record's own value (the person's region, a choice's label).
  var TYPED = ["int", "integer", "long", "short", "byte", "double", "float", "number", "decimal", "money", "date",
    "datetime", "boolean"];
  var WHOLE = ["int", "integer", "long", "short", "byte", "double", "float", "number"];
  // The history holds these only as text that cannot be read back.
  var STRUCTURED = ["object", "array", "file"];

  function fill(ctx, cell, field, value) {
    var plain = shown(value);
    if (field && plain !== "—" && ctx.helpers.renderValue
        && (TYPED.indexOf(field.type) >= 0 || (field.enumValues && field.enumValues.length))) {
      ctx.helpers.renderValue(cell, field, value);
    } else {
      cell.textContent = plain;
    }
  }

  // A recorded value as the update route takes it, or undefined when it cannot be put back: a redacted (secret) value,
  // a structure, or "empty" for a required field. A decimal stays text, so no digit is lost.
  function pastValue(field, text) {
    if (!field || text === "***" || STRUCTURED.indexOf(field.type) >= 0) { return undefined; }
    if (text === null || text === undefined || text === "null") { return field.required ? undefined : null; }
    if (field.type === "boolean") { return text === "true" ? true : (text === "false" ? false : undefined); }
    if (WHOLE.indexOf(field.type) >= 0) {
      var number = Number(text);
      if (text === "" || !isFinite(number)) { return undefined; }
      return Number.isInteger(number) && !Number.isSafeInteger(number) ? String(text) : number;
    }
    return String(text);
  }

  function holdsAlready(field, current, past) {
    if (past === null) { return current === null || current === undefined || current === ""; }
    if (current === null || current === undefined) { return false; }
    if (typeof past === "number" || field.type === "decimal" || field.type === "money") { return Number(current) === Number(past); }
    if (field.type === "datetime") { return Date.parse(current) === Date.parse(past); }
    return String(current) === String(past);
  }

  // The button under a past value, or null when there is nothing to offer: only a change that happened (an allowed
  // update), only a value the record does not hold now, only a field this person may edit.
  function restoreButton(ctx, row, change, field) {
    if (row.action !== "CRUD_UPDATE" || (row.outcome && row.outcome !== "ALLOW")) { return null; }
    if (!ctx.helpers.canRestore || !field || !ctx.helpers.canRestore(field)) { return null; }
    // Anonymising wrote "[removed]" over the old value: restoring it would save that text in the record.
    if (String(change.before).indexOf("[removed]") >= 0) { return null; }
    var past = pastValue(field, change.before);
    if (past === undefined || holdsAlready(field, ctx.record[field.name], past)) { return null; }
    var button = document.createElement("button");
    button.type = "button";
    button.className = "history-restore";
    button.textContent = NPDevI18n.t("views.history.restore", "Restore this value");
    button.setAttribute("aria-label", NPDevI18n.t("views.history.restoreLabel", "Restore this value of {field}",
      { field: field.label || field.name }));
    button.addEventListener("click", async function () {
      button.disabled = true; // one write per click; a refusal gives the button back
      try {
        await ctx.helpers.restoreValue(field, past);
      } finally {
        button.disabled = false;
      }
    });
    return button;
  }

  function renderEntries(ctx, rows, target) {
    target.innerHTML = "";
    if (!rows.length) {
      target.textContent = NPDevI18n.t("views.history.empty", "No recorded changes yet.");
      return;
    }
    var list = document.createElement("ol");
    list.className = "history-list";
    rows.forEach(function (row) {
      var item = document.createElement("li");
      item.className = "history-entry";
      var head = document.createElement("div");
      head.className = "history-head";
      head.textContent = new Date(row.timestampMs).toLocaleString(NPDevI18n.tag()) + " · " + (row.actorId || NPDevI18n.t("views.history.systemActor", "system"))
        + " · " + actionLabel(row.action) + (row.outcome && row.outcome !== "ALLOW" ? " (" + row.outcome + ")" : "");
      item.appendChild(head);
      var changes = parseChanges(row.meta).filter(function (c) { return c.field !== "version"; });
      if (changes.length) {
        var table = document.createElement("table");
        table.className = "history-changes";
        changes.forEach(function (change) {
          var field = ctx.helpers.field(change.field);
          var tr = document.createElement("tr");
          var name = document.createElement("th");
          name.textContent = field ? (field.label || field.name) : change.field;
          var before = document.createElement("td");
          var after = document.createElement("td");
          var masked = field && field.widget === "password";
          if (masked) {
            before.textContent = "••••";
            after.textContent = "••••";
          } else {
            // the value and the button have a node each: renderValue may replace what is inside the value's
            var past = document.createElement("span");
            fill(ctx, past, field, change.before);
            before.appendChild(past);
            var restore = restoreButton(ctx, row, change, field);
            if (restore) { before.appendChild(restore); }
            fill(ctx, after, field, change.after);
          }
          tr.appendChild(name); tr.appendChild(before); tr.appendChild(after);
          table.appendChild(tr);
        });
        item.appendChild(table);
      }
      list.appendChild(item);
    });
    target.appendChild(list);
  }

  function render(ctx) {
    var section = document.createElement("section");
    section.className = "detail-history";
    var title = document.createElement("h3");
    title.textContent = NPDevI18n.t("views.history.title", "History");
    section.appendChild(title);
    var body = document.createElement("div");
    var load = document.createElement("button");
    load.type = "button";
    load.textContent = NPDevI18n.t("views.history.show", "Show history");
    body.appendChild(load);
    section.appendChild(body);

    load.addEventListener("click", showHistory);
    async function showHistory() {
      body.textContent = NPDevI18n.t("views.history.loading", "Loading…");
      var params = new URLSearchParams();
      params.set("resourceType", String(ctx.concept.conceptName).toUpperCase());
      params.set("resourceId", String(ctx.record[ctx.concept.idField]));
      params.set("limit", "50");
      try {
        var rows = await ctx.helpers.fetchJson("/api/audit?" + params.toString(), { method: "GET", headers: ctx.helpers.headers() });
        renderEntries(ctx, Array.isArray(rows) ? rows : [], body);
      } catch (error) {
        if (error && error.status === 403) {
          body.textContent = NPDevI18n.t("views.history.forbidden", "Change history is visible to users with the audit permission.");
        } else if (ctx.helpers.renderReadFailure) {
          // B12: the shared read-failure state, with Try again re-running this read.
          ctx.helpers.renderReadFailure(body, error, { retry: showHistory });
        } else {
          body.textContent = NPDevI18n.t("views.history.loadFailed", "Could not load history: {message}",
            { message: error && error.message ? error.message : NPDevI18n.t("views.history.errorWord", "error") });
        }
      }
    }
    return section;
  }

  window.NPDevViews.registerDetailSection("history", { render: render, _parseChanges: parseChanges });
})();
