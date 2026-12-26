/* NPDev business UI -- editing one cell of the main list.
 * Repo: NPDevGenerator/generator/src/main/resources/npdev-templates/static-assets/business-ui/views/cell-edit.js
 * App:  static/npdev-business-ui/views/cell-edit.js  (verbatim copy; NOT Mustache)
 *
 * The cell becomes a small form holding the SAME control as the edit form, and Save is the record's ordinary update
 * with that one field and the version read when the editor opened, so permissions, rules, the lifecycle and the audit
 * apply exactly as they do in the form. A row click, View and Edit stay what they were: editing starts at the cell's
 * pencil button.
 */
(function () {
  "use strict";
  NPDevViews.registerModule("cellEdit", function (host) {
    const {
      button, canRestoreField, controlValue, createInput, fetchJson, friendlyServerMessage, headers, isFieldRequiredNow,
      loadPanel, notify, npIcon, openForm, panelState, queueOfflineWrite, recordDisplayLabel, registerOpenForm,
      reloadAfterMutation, render, renderFieldValue, typedValue
    } = host;

    const NOT_IN_A_CELL = ["richtext", "custom", "image-select", "multiselect", "password"];
    let active = null;     // the one open editor
    let lastPencil = null; // which pencil holds the grid's single tab stop

    function fieldLabel(field) { return field.label || field.name; }
    function cellKey(recordId, fieldName) { return "__cell." + recordId + "." + fieldName; }

    // Exactly where the edit form would let this person change the field (canRestoreField), less what one cell
    // cannot hold, sensitive fields, and users/roles (they have their own screen). The server still decides on Save.
    function canEditCell(concept, record, field) {
      if (concept.admin || field.sensitive || NOT_IN_A_CELL.indexOf(field.widget) >= 0) { return false; }
      // a read-scoped field the server left out of this record: typing would overwrite a value nobody here can see
      if (field.accessReadScoped && !Object.prototype.hasOwnProperty.call(record, field.name)) { return false; }
      // the server said this row's write rule refuses this person (see loadDeleteHints)
      const hints = panelState(concept).updateHints;
      if (hints && hints[String(record[concept.idField])] === false) { return false; }
      return canRestoreField(concept, record, field);
    }

    function findRecord(concept, recordId) {
      return (panelState(concept).records || []).find(function (row) { return String(row[concept.idField]) === recordId; });
    }

    function findCell(concept, recordId, fieldName) {
      const cells = Array.prototype.filter.call(document.querySelectorAll("td[data-cell-field]"), function (td) {
        return td.dataset.cellConcept === concept.conceptName && td.dataset.cellRecord === recordId && td.dataset.cellField === fieldName;
      });
      return cells[0] || null;
    }

    function focusPencil(concept, recordId, fieldName) {
      const td = findCell(concept, recordId, fieldName);
      const pencil = td && td.querySelector(".cell-edit-btn");
      if (pencil) { pencil.focus(); }
    }

    function markCell(td, concept, recordId, field) {
      td.dataset.cellConcept = concept.conceptName;
      td.dataset.cellRecord = recordId;
      td.dataset.cellField = field.name;
    }

    function showEditor(td) {
      markCell(td, active.concept, active.recordId, active.field);
      td.classList.remove("cell-number", "cell-uuid", "cell-date", "cell-long");
      td.classList.add("cell-editing");
      td.replaceChildren(active.form);
    }

    /** Called for every cell of the list, after its value was drawn. */
    function decorateCell(td, concept, record, field) {
      const recordId = String(record[concept.idField]);
      if (active && active.concept === concept && active.recordId === recordId && active.field.name === field.name) {
        showEditor(td);
        return;
      }
      if (!canEditCell(concept, record, field)) { return; }
      markCell(td, concept, recordId, field);
      td.classList.add("cell-editable");
      const pencil = document.createElement("button");
      pencil.type = "button";
      pencil.className = "cell-edit-btn";
      pencil.tabIndex = -1;
      pencil.appendChild(npIcon("edit"));
      pencil.setAttribute("aria-label", NPDevI18n.t("app.cell.editNamed", "Edit {field} of {label}",
        { field: fieldLabel(field), label: recordDisplayLabel(concept, record) }));
      pencil.setAttribute("title", NPDevI18n.t("app.row.edit", "Edit"));
      pencil.dataset.filterKey = cellKey(recordId, field.name); // render() gives focus back by this
      pencil.dataset.filterScope = concept.conceptName;
      pencil.addEventListener("click", function () { openCell(concept, recordId, field.name); });
      td.appendChild(pencil);
    }

    // The pencil above, below, left or right of this one.
    function neighbourPencil(table, from, key) {
      const rows = Array.prototype.map.call(table.querySelectorAll("tr"), function (tr) {
        return Array.prototype.slice.call(tr.querySelectorAll(".cell-edit-btn"));
      }).filter(function (row) { return row.length > 0; });
      for (let r = 0; r < rows.length; r++) {
        const c = rows[r].indexOf(from);
        if (c < 0) { continue; }
        if (key === "ArrowLeft") { return rows[r][c - 1] || null; }
        if (key === "ArrowRight") { return rows[r][c + 1] || null; }
        const other = key === "ArrowUp" ? rows[r - 1] : key === "ArrowDown" ? rows[r + 1] : null;
        const name = from.parentNode.dataset.cellField;
        return (other && other.find(function (p) { return p.parentNode.dataset.cellField === name; })) || null;
      }
      return null;
    }

    /** Called once per drawn list: one tab stop for all its pencils, arrows move between them. */
    function decorateTable(table, concept) {
      // the edited row or column is no longer in the list (filtered, paged, deleted, hidden)
      if (active && active.concept === concept && !table.contains(active.form)) { drop(); }
      const pencils = Array.prototype.slice.call(table.querySelectorAll(".cell-edit-btn"));
      if (!pencils.length) { return; }
      const keep = pencils.find(function (p) { return p.dataset.filterKey === lastPencil; }) || pencils[0];
      keep.tabIndex = 0;
      table.addEventListener("focusin", function (event) {
        const target = event.target;
        if (!target.classList || !target.classList.contains("cell-edit-btn")) { return; }
        Array.prototype.forEach.call(table.querySelectorAll(".cell-edit-btn"), function (p) { p.tabIndex = -1; });
        target.tabIndex = 0;
        lastPencil = target.dataset.filterKey;
      });
      table.addEventListener("keydown", function (event) {
        const target = event.target;
        if (!target.classList || !target.classList.contains("cell-edit-btn")) { return; }
        if (event.key === "F2") { event.preventDefault(); target.click(); return; }
        const next = neighbourPencil(table, target, event.key);
        if (next) { event.preventDefault(); next.focus(); }
      });
    }

    function control(edit) { return edit.form.elements[edit.field.name]; }

    function focusEditor() {
      if (!active) { return; }
      const named = control(active);
      let target = named && (named._npdevProxy || (named.type !== "hidden" ? named : null));
      if (!target) {
        target = Array.prototype.find.call(active.form.querySelectorAll("input, select, textarea, button"),
          function (node) { return node.type !== "hidden"; });
      }
      if (!target) { return; }
      target.setAttribute("aria-label", fieldLabel(active.field));
      target.dataset.filterKey = cellKey(active.recordId, active.field.name);
      target.dataset.filterScope = active.concept.conceptName;
      target.focus();
      if (target.select && target.type !== "checkbox") { target.select(); }
    }

    // One editor at a time: a changed one is saved first, and stays open when it cannot be saved.
    async function openCell(concept, recordId, fieldName) {
      if (active && active.form.isConnected) {
        if (active.concept === concept && active.recordId === recordId && active.field.name === fieldName) { focusEditor(); return; }
        if (!(await save(0))) { return; }
      }
      active = null;
      start(concept, recordId, fieldName);
    }

    // A picker filtered by another field of the record ($root.<field>) reads it from its own form.
    function addRootValues(form, field, record) {
      ((field.reference && field.reference.defaultFilterExpression) || []).forEach(function (clause) {
        if (!clause.rootRef || clause.rootRef === field.name) { return; }
        const hidden = document.createElement("input");
        hidden.type = "hidden";
        hidden.name = clause.rootRef;
        const value = record[clause.rootRef];
        hidden.value = value === undefined || value === null ? "" : String(value);
        form.appendChild(hidden);
      });
    }

    function start(concept, recordId, fieldName) {
      const record = findRecord(concept, recordId);
      const field = concept.fields.find(function (f) { return f.name === fieldName; });
      const td = findCell(concept, recordId, fieldName);
      if (!record || !field || !td || !canEditCell(concept, record, field)) { return false; }
      const form = document.createElement("form");
      form.className = "cell-editor";
      form.noValidate = true; // the refusal is said by this editor, in the app's language
      form.setAttribute("aria-label", NPDevI18n.t("app.cell.editNamed", "Edit {field} of {label}",
        { field: fieldLabel(field), label: recordDisplayLabel(concept, record) }));
      form.appendChild(createInput(field, record[field.name], record[concept.idField]));
      addRootValues(form, field, record);
      const actions = document.createElement("div");
      actions.className = "cell-editor-actions";
      const saveButton = button(NPDevI18n.t("app.form.save", "Save"), "primary cell-save", function () {});
      saveButton.type = "submit";
      actions.appendChild(saveButton);
      actions.appendChild(button(NPDevI18n.t("app.form.cancel", "Cancel"), "cell-cancel", function () { cancel(); }));
      const asForm = button(NPDevI18n.t("app.cell.openForm", "Edit in the form"), "cell-open-form", function () { editInForm(); });
      asForm.hidden = true; // offered with a refusal: a rule may need two fields changed together
      actions.appendChild(asForm);
      form.appendChild(actions);
      const error = document.createElement("p");
      error.className = "cell-error";
      error.setAttribute("role", "alert");
      error.hidden = true;
      form.appendChild(error);

      const edit = { concept: concept, recordId: recordId, field: field, form: form, record: record,
        baseVersion: record.version, edited: false, saving: false, error: error, saveButton: saveButton, asForm: asForm };
      function typing() { edit.edited = true; }
      form.addEventListener("input", typing);
      form.addEventListener("change", typing);
      form.addEventListener("submit", function (event) { event.preventDefault(); save(0); });
      form.addEventListener("keydown", onKey);
      active = edit;
      registerOpenForm(form, function () { cancel(); });
      showEditor(td);
      edit.initial = controlValue(control(edit));
      focusEditor();
      return true;
    }

    function onKey(event) {
      if (!active || event.defaultPrevented || event.isComposing) { return; } // a picker's own list took the key
      if (event.key === "Escape") { event.preventDefault(); event.stopPropagation(); cancel(); return; }
      const tag = String(event.target.tagName || "").toUpperCase();
      if (tag === "BUTTON") { return; } // Save, Cancel and a picker's own buttons keep their keys
      if (event.key === "Enter") {
        if (tag === "TEXTAREA" && event.shiftKey) { return; }
        event.preventDefault();
        save(0);
      } else if (event.key === "Tab") {
        event.preventDefault();
        save(event.shiftKey ? -1 : 1);
      }
    }

    // The editor goes, the cell shows the record's value again.
    function close(edit) {
      active = null;
      const td = edit.form.parentNode;
      if (!td || !td.dataset || edit.field.type === "uuid") { render(); return; }
      td.classList.remove("cell-editing");
      renderFieldValue(td, edit.field, edit.record[edit.field.name], false);
      decorateCell(td, edit.concept, edit.record, edit.field);
    }

    function cancel() {
      const edit = active;
      if (!edit) { return; }
      close(edit);
      focusPencil(edit.concept, edit.recordId, edit.field.name);
    }

    function drop() {
      const edit = active;
      if (!edit) { return; }
      active = null;
      if (edit.edited) {
        notify(NPDevI18n.t("app.cell.notSaved", "Your change to {field} was not saved.", { field: fieldLabel(edit.field) }), true);
      }
    }

    function editInForm() {
      const edit = active;
      if (!edit) { return; }
      const record = Object.assign({}, edit.record);
      const typed = controlValue(control(edit));
      if (typed !== "") { record[edit.field.name] = typedValue(edit.field, typed); }
      close(edit);
      openForm(edit.concept, "edit", record);
    }

    function show(edit, message) {
      edit.error.textContent = message;
      edit.error.hidden = false;
      edit.asForm.hidden = false;
      const named = control(edit);
      if (named) { (named._npdevProxy || named).setAttribute("aria-invalid", "true"); }
    }

    function busy(edit, on) {
      edit.saving = on;
      edit.saveButton.disabled = on;
      edit.saveButton.textContent = on ? NPDevI18n.t("app.form.saving", "Saving…") : NPDevI18n.t("app.form.save", "Save");
      edit.form.setAttribute("aria-busy", on ? "true" : "false");
    }

    // The next (+1) or previous (-1) editable cell of the same list, in reading order.
    function cellBeside(edit, move) {
      const td = edit.form.parentNode;
      const table = td && td.closest("table");
      if (!table) { return null; }
      const cells = Array.prototype.slice.call(table.querySelectorAll("td[data-cell-field]"));
      const next = cells[cells.indexOf(td) + move];
      return next ? { recordId: next.dataset.cellRecord, field: next.dataset.cellField } : null;
    }

    function moveOn(edit, target) {
      if (active) { return; } // the person already opened another one
      if (!target || !start(edit.concept, target.recordId, target.field)) {
        focusPencil(edit.concept, edit.recordId, edit.field.name);
      }
    }

    // Someone else wrote the record since the editor opened: show what it holds now and let the person choose.
    async function conflict(edit) {
      await loadPanel(edit.concept, true);
      if (active !== edit) { return; }
      const fresh = findRecord(edit.concept, edit.recordId);
      if (!fresh) { drop(); return; }
      edit.record = fresh;
      edit.baseVersion = fresh.version;
      const now = document.createElement("span");
      renderFieldValue(now, edit.field, fresh[edit.field.name], false, true);
      show(edit, NPDevI18n.t("app.cell.conflict", "Someone else changed this record. It now says “{value}”. Save again to replace it, or cancel.",
        { value: now.textContent }));
      focusEditor();
    }

    /** true = the editor closed (saved, or nothing to save); false = it stays, saying why. */
    async function save(move) {
      const edit = active;
      if (!edit || edit.saving) { return false; }
      const concept = edit.concept;
      const field = edit.field;
      const element = control(edit);
      // text the browser cannot read (half a date, letters in a number) reads as empty: never send that as a clear
      const unreadable = Boolean(element.validity && element.validity.badInput);
      const raw = unreadable ? "" : controlValue(element);
      const stored = edit.record[field.name];
      const unchanged = !unreadable && (String(raw) === String(stored === undefined || stored === null ? "" : stored)
        // a control that never showed the stored value (a list of choices still loading) must not clear it
        || (!edit.edited && (raw === "" || raw === edit.initial)));
      const target = move ? cellBeside(edit, move) : null;
      if (unchanged) {
        close(edit);
        moveOn(edit, target);
        return true;
      }
      if (unreadable || (element.validity && element.validity.valid === false)) {
        show(edit, NPDevI18n.t("app.cell.invalid", "That is not a valid value."));
        return false;
      }
      if (raw === "" && isFieldRequiredNow(field, Object.assign({}, edit.record, { [field.name]: "" }))) {
        show(edit, NPDevI18n.t("app.validation.required", "{field} is required.", { field: fieldLabel(field) }));
        return false;
      }
      const payload = {};
      payload[field.name] = typedValue(field, raw);
      if (edit.baseVersion !== undefined && edit.baseVersion !== null) { payload.version = edit.baseVersion; }
      busy(edit, true);
      let saved;
      try {
        saved = await fetchJson(concept.endpointBase + "/" + encodeURIComponent(edit.recordId),
          { method: "PUT", headers: headers(), body: JSON.stringify(payload) });
      } catch (error) {
        busy(edit, false);
        if (error.status === undefined && concept.offlineWrite) {
          const change = {};
          change[field.name] = payload[field.name];
          const basedOn = Object.assign({}, edit.record, { version: edit.baseVersion });
          if (queueOfflineWrite(concept, "edit", edit.recordId, basedOn, change, false)) {
            close(edit);
            notify(NPDevI18n.t("app.offline.savedPending", "You are offline - saved on this device, pending sync."), false);
            render();
            return true;
          }
        }
        if (error.payload && error.payload.code === "version_conflict") {
          await conflict(edit);
          return false;
        }
        show(edit, friendlyServerMessage(error.payload, error.message, concept));
        focusEditor();
        return false;
      }
      edit.record[field.name] = payload[field.name];
      // the next editor on this record may open before the list is back: it must not collide with this very save
      if (saved && saved.version !== undefined && saved.version !== null) { edit.record.version = saved.version; }
      if (active === edit) { close(edit); }
      lastPencil = cellKey(edit.recordId, field.name);
      notify(NPDevI18n.t("app.form.updated", "Record updated."), false);
      await reloadAfterMutation(concept, true); // the rows stay on screen while the fresh ones arrive
      moveOn(edit, target);
      return true;
    }

    return { canEditCell: canEditCell, decorateCell: decorateCell, decorateTable: decorateTable };
  });
})();
