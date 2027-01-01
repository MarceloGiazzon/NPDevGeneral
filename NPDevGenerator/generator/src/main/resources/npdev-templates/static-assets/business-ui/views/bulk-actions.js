/* NPDev business UI -- bulk selection and bulk actions (CARVE-1).
 * Repo: NPDevGenerator/generator/src/main/resources/npdev-templates/static-assets/business-ui/views/bulk-actions.js
 * App:  static/npdev-business-ui/views/bulk-actions.js  (verbatim copy; NOT Mustache)
 *
 * Moved verbatim out of business-ui-app.mustache. It runs inside a factory registered with
 * NPDevViews.registerModule (registry.js); app.js calls NPDevViews.module("bulkActions", host) once,
 * where host carries the app.js helpers/state this code uses, and destructures the returned exports.
 */
(function () {
  "use strict";
  NPDevViews.registerModule("bulkActions", function (host) {
    const {
      buildCsv, button, closeModal, conceptAllows, createInput, csvFilenameFor,downloadCsv, fetchJson, formFields, headerRow, headers, importCellToPayloadValue, neutralizeCsvFormula, notify, offerUndoDelete, onlyTargetStates, openDetailsMany, openModal, reloadAfterMutation, render, setStatus, textCell, visibleFields
    } = host;

    // ---------------------------------------------------------------------------------------------
    // R7.8: bulk selection + bulk actions (delete, set-field-on-selected) on the generic concept grid
    // (renderTable below -- NOT the declared-Panel table renderDeclaredColumnsTable, which binds to
    // an author-defined dataSource that need not even be a plain concept and already has its own
    // action model via entry.actions/rowOps; extending bulk actions there is a separate, larger
    // change this item does not cover).
    //
    // Design decision recorded in the roadmap item: a SERVER-SIDE batched endpoint, not a client-side
    // loop, so one request gets one coherent audit trail instead of N independent ones. The batch
    // endpoint (business-concept-crud-controller.mustache, POST {conceptName}/batch) does not do its
    // own persistence -- it loops the SAME ConceptBinding.update()/delete() references the existing
    // single-record PUT/DELETE endpoints already call (business-concept-crud-controller.mustache),
    // which is the proven governed path: checkCrudPermission, ConceptGateway.save/delete (row-level
    // access + invariants), and the audit trail, all per row, exactly as a single PUT/DELETE already
    // gets. A row a caller lacks permission for comes back as one failed outcome (code "forbidden"),
    // never a whole-batch rejection -- so a mixed-permission selection still applies to every row it
    // can and reports the rest, mirroring how a single unauthorized PUT/DELETE already fails today
    // (a 403 from checkCrudPermission), just captured per id instead of aborting the HTTP response.
    //
    // No client-side "may I do this" catalog exists to consult before offering these actions (the
    // generic grid's existing View/Edit/Delete buttons are unconditional today too -- permission is
    // enforced server-side, never hidden client-side); Delete/Set field are offered to every caller
    // the same way, and a forbidden row is reported as a per-row failure rather than pre-filtered out.

    // Candidate fields for "set field on selected": the same flat-scalar shape importableFields (CSV
    // import) already established -- non-readOnly, no array/object/file -- minus reference fields
    // (typing a raw foreign-key id across many rows blind is error-prone and out of this item's
    // scope) and minus custom widgets (no generic way to drive one without a record to bind into).
    function bulkEditableFields(concept) {
      return formFields(concept, "edit").filter(function (field) {
        if (field.type === "array" || field.type === "object" || field.type === "file") { return false; }
        if (field.widget === "multiselect" || field.widget === "custom") { return false; }
        return !field.reference;
      });
    }


    function selectedRecordIds(panel) {
      return panel.selectedIds || (panel.selectedIds = []);
    }


    function isRowSelected(panel, id) {
      return selectedRecordIds(panel).indexOf(String(id)) !== -1;
    }


    function toggleRowSelected(panel, id, selected) {
      const ids = selectedRecordIds(panel);
      const key = String(id);
      const at = ids.indexOf(key);
      if (selected && at === -1) {
        ids.push(key);
      } else if (!selected && at !== -1) {
        ids.splice(at, 1);
      }
    }


    function clearSelection(panel) {
      panel.selectedIds = [];
    }


    // Reuses importCellToPayloadValue's boolean/numeric coercion (the same rules submitForm applies
    // to a typed form field) so a bulk-set value round-trips to the same JSON shape a normal edit
    // would send, rather than a third, slightly different parsing path.
    function bulkValueFromControl(field, control) {
      if (control.type === "checkbox") {
        return control.checked;
      }
      return importCellToPayloadValue(field, control.value);
    }


    async function postConceptBatch(concept, operation, ids, extra) {
      const body = Object.assign({ operation: operation, ids: ids }, extra || {});
      return fetchJson(concept.endpointBase + "/batch", {
        method: "POST",
        headers: headers(),
        body: JSON.stringify(body)
      });
    }


    // Reuses .import-preview-table/.badge-* wholesale (business-ui-style.mustache) rather than
    // introducing a second results-table style -- one row per requested id, "OK" or the server's own
    // error code, and its message when it failed.
    function showBatchResultsModal(concept, operationKind, response) {
      const results = Array.isArray(response.results) ? response.results : [];
      const body = document.createElement("div");
      body.className = "import-modal-body";
      const summary = document.createElement("p");
      summary.className = "import-summary";
      const isDelete = operationKind === "delete";
      summary.textContent = isDelete
        ? NPDevI18n.t("panels.bulk.summaryDelete", "Delete complete: {succeeded} succeeded, {failed} failed (of {requested} selected).", { succeeded: response.succeeded || 0, failed: response.failed || 0, requested: response.requested || results.length })
        : NPDevI18n.t("panels.bulk.summarySetField", "Set field complete: {succeeded} succeeded, {failed} failed (of {requested} selected).", { succeeded: response.succeeded || 0, failed: response.failed || 0, requested: response.requested || results.length });
      body.appendChild(summary);
      const wrap = document.createElement("div");
      wrap.className = "import-preview-wrap";
      wrap.setAttribute("tabindex", "0");
      wrap.setAttribute("role", "region");
      wrap.setAttribute("aria-label", NPDevI18n.t("panels.bulk.resultsRegion", "Bulk action results table"));
      const table = document.createElement("table");
      table.className = "import-preview-table";
      const thead = document.createElement("thead");
      thead.appendChild(headerRow([NPDevI18n.t("panels.bulk.headerRecord", "Record"), NPDevI18n.t("panels.bulk.headerResult", "Result"), NPDevI18n.t("panels.bulk.headerMessage", "Message")]));
      table.appendChild(thead);
      const tbody = document.createElement("tbody");
      results.forEach(function (row) {
        const tr = document.createElement("tr");
        tr.appendChild(textCell(row.id));
        const statusTd = document.createElement("td");
        const badge = document.createElement("span");
        badge.className = "badge " + (row.ok ? "badge-success" : "badge-danger");
        // A row other records point at: say that, not the store's code and sentence.
        const inUse = !row.ok && isDelete && row.code === "reference_integrity_failed";
        badge.textContent = row.ok ? NPDevI18n.t("panels.bulk.resultOk", "OK") : (row.code || NPDevI18n.t("panels.bulk.resultError", "Error"));
        if (inUse) { badge.textContent = NPDevI18n.t("panels.bulk.resultError", "Error"); }
        statusTd.appendChild(badge);
        tr.appendChild(statusTd);
        tr.appendChild(textCell(row.ok ? "" : (inUse ? NPDevI18n.t("panels.bulk.inUse", "Not deleted: other records use it.") : (row.message || ""))));
        tbody.appendChild(tr);
      });
      table.appendChild(tbody);
      wrap.appendChild(table);
      body.appendChild(wrap);
      openModal(isDelete
        ? NPDevI18n.t("panels.bulk.resultsTitleDelete", "Delete results — {concept}", { concept: concept.displayName })
        : NPDevI18n.t("panels.bulk.resultsTitleSetField", "Set field results — {concept}", { concept: concept.displayName }), body);
    }


    async function runBulkDelete(concept, panel) {
      const ids = selectedRecordIds(panel).slice();
      if (!ids.length) { return; }
      // A soft-delete concept can be brought back, so its question must not say it cannot.
      const counted = { count: ids.length, concept: concept.displayName };
      const confirmed = concept.softDelete
        ? window.confirm(NPDevI18n.t("panels.bulk.confirmDeleteRecoverable", "Delete {count} selected {concept} record(s)? You can restore them from Trash.", counted))
        : window.confirm(NPDevI18n.t("panels.bulk.confirmDelete", "Delete {count} selected {concept} record(s)? This cannot be undone.", counted));
      if (!confirmed) {
        return;
      }
      try {
        const response = await postConceptBatch(concept, "delete", ids);
        clearSelection(panel);
        showBatchResultsModal(concept, "delete", response);
        const message = NPDevI18n.t("panels.bulk.notifyDeleted", "Deleted {succeeded} of {count} selected record(s).", { succeeded: response.succeeded || 0, count: ids.length });
        const deletedIds = (Array.isArray(response.results) ? response.results : []).filter(function (row) { return row.ok; }).map(function (row) { return row.id; });
        if (concept.softDelete && deletedIds.length) {
          offerUndoDelete(concept, deletedIds, message);
        } else {
          notify(message, (response.failed || 0) > 0);
        }
        if ((response.succeeded || 0) > 0) {
          await reloadAfterMutation(concept);
        } else {
          render();
        }
      } catch (error) {
        notify(error.message, true);
      }
    }


    // The field-picker dialog IS the confirm step (an explicit "Set field" click after choosing both
    // field and value), plus a window.confirm restating exactly what is about to happen -- the same
    // belt-and-suspenders pattern deleteRecord/runBulkDelete use for the single/bulk delete actions.
    function openBulkSetFieldDialog(concept, panel) {
      const ids = selectedRecordIds(panel).slice();
      if (!ids.length) { return; }
      const fields = bulkEditableFields(concept);
      if (!fields.length) {
        notify(NPDevI18n.t("panels.bulk.noEditableFields", "No editable fields are available for bulk update on {concept}.", { concept: concept.displayName }), true);
        return;
      }
      const body = document.createElement("div");
      body.className = "import-modal-body";
      const intro = document.createElement("p");
      intro.className = "import-intro";
      intro.textContent = NPDevI18n.t("panels.bulk.setFieldIntro", "Set a field to a new value on {count} selected {concept} record(s).", { count: ids.length, concept: concept.displayName });
      body.appendChild(intro);

      const fieldLabel = document.createElement("label");
      const fieldLabelText = document.createElement("span");
      fieldLabelText.className = "field-label-text";
      fieldLabelText.textContent = NPDevI18n.t("panels.bulk.fieldLabel", "Field");
      fieldLabel.appendChild(fieldLabelText);
      const fieldSelect = document.createElement("select");
      fields.forEach(function (field) {
        const option = document.createElement("option");
        option.value = field.name;
        option.textContent = field.label || field.name;
        fieldSelect.appendChild(option);
      });
      fieldLabel.appendChild(fieldSelect);
      body.appendChild(fieldLabel);

      const valueWrap = document.createElement("div");
      body.appendChild(valueWrap);

      let valueControl = null;
      function renderValueControl() {
        const field = fields.find(function (f) { return f.name === fieldSelect.value; }) || fields[0];
        valueWrap.innerHTML = "";
        const valueLabel = document.createElement("label");
        const valueLabelText = document.createElement("span");
        valueLabelText.className = "field-label-text";
        valueLabelText.textContent = NPDevI18n.t("panels.bulk.newValueLabel", "New value");
        valueLabel.appendChild(valueLabelText);
        valueControl = createInput(onlyTargetStates(field), "", null);
        valueLabel.appendChild(valueControl);
        valueWrap.appendChild(valueLabel);
      }
      fieldSelect.addEventListener("change", renderValueControl);
      renderValueControl();

      const actions = document.createElement("div");
      actions.className = "modal-actions form-actions";
      const applyButton = button(NPDevI18n.t("panels.bulk.setFieldApply", "Set field"), "primary", async function () {
        const field = fields.find(function (f) { return f.name === fieldSelect.value; }) || fields[0];
        if (!field || !valueControl) { return; }
        const value = bulkValueFromControl(field, valueControl);
        if (!window.confirm(NPDevI18n.t("panels.bulk.confirmSetField", "Set {field} to \"{value}\" on {count} record(s)?", { field: field.label || field.name, value: value, count: ids.length }))) {
          return;
        }
        applyButton.disabled = true;
        try {
          const response = await postConceptBatch(concept, "setField", ids, { field: field.name, value: value });
          clearSelection(panel);
          closeModal();
          showBatchResultsModal(concept, "setField", response);
          notify(NPDevI18n.t("panels.bulk.notifyUpdated", "Updated {succeeded} of {count} selected record(s).", { succeeded: response.succeeded || 0, count: ids.length }),(response.failed || 0) > 0);
          if ((response.succeeded || 0) > 0) {
            await reloadAfterMutation(concept);
          } else {
            render();
          }
        } catch (error) {
          notify(error.message, true);
        } finally {
          applyButton.disabled = false;
        }
      });
      actions.appendChild(button(NPDevI18n.t("panels.bulk.cancel", "Cancel"), "", closeModal));
      actions.appendChild(applyButton);
      body.appendChild(actions);

      openModal(NPDevI18n.t("panels.bulk.setFieldTitle", "Set field — {concept}", { concept: concept.displayName }), body);
    }


    // Selection is page-scoped (loadPanel clears it on every fetch), so the selected rows are always
    // present in panel.records -- copy/download/open read them from there, in on-screen order, with no
    // extra request.
    function selectedRecords(concept, panel) {
      return panel.records.filter(function (record) { return isRowSelected(panel, record[concept.idField]); });
    }


    function selectAllOnPage(concept, panel) {
      panel.records.forEach(function (record) { toggleRowSelected(panel, record[concept.idField], true); });
      render();
    }


    function openSelected(concept, panel) {
      const records = selectedRecords(concept, panel);
      if (records.length) { openDetailsMany(concept, records); }
    }


    function cellText(value) {
      if (value === null || value === undefined) { return ""; }
      return typeof value === "object" ? JSON.stringify(value) : String(value);
    }


    // Tab-separated, header row first -- what a spreadsheet puts on the clipboard for a selected range, so
    // a paste into Excel / Sheets / a mail lands in cells. Formula-lead cells are neutralised exactly like
    // the CSV export (a pasted "=..." would otherwise execute).
    function buildTsv(columns, rows) {
      function tsvCell(value) {
        const cell = neutralizeCsvFormula(cellText(value));
        return /[\t\r\n"]/.test(cell) ? "\"" + cell.replace(/"/g, "\"\"") + "\"" : cell;
      }
      const lines = [columns.map(function (column) { return tsvCell(column.label); }).join("\t")];
      rows.forEach(function (row) {
        lines.push(columns.map(function (column) { return tsvCell(row[column.name]); }).join("\t"));
      });
      return lines.join("\r\n");
    }


    function selectedExport(concept, panel) {
      const columns = visibleFields(concept, panel).map(function (field) {
        // type + id let buildCsv write a number column with the person's decimal separator (csv-io.js).
        return { name: field.name, label: field.label || field.name, type: field.type, id: field.id };
      });
      return { columns: columns, rows: selectedRecords(concept, panel) };
    }


    // navigator.clipboard only exists in a secure context (https / localhost); a FinalApp reached over
    // plain http on a LAN address needs the textarea + execCommand path.
    async function writeClipboard(value) {
      if (navigator.clipboard && navigator.clipboard.writeText && window.isSecureContext) {
        await navigator.clipboard.writeText(value);
        return;
      }
      const area = document.createElement("textarea");
      area.value = value;
      area.setAttribute("readonly", "");
      area.style.position = "fixed";
      area.style.opacity = "0";
      document.body.appendChild(area);
      area.select();
      const ok = document.execCommand("copy");
      document.body.removeChild(area);
      if (!ok) { throw new Error(NPDevI18n.t("panels.bulk.clipboardBlocked", "The browser blocked copying to the clipboard.")); }
    }


    async function copySelected(concept, panel) {
      const picked = selectedExport(concept, panel);
      if (!picked.rows.length) { return; }
      try {
        await writeClipboard(buildTsv(picked.columns, picked.rows));
        notify(NPDevI18n.t("panels.bulk.notifyCopied", "Copied {count} selected row(s) to the clipboard.", { count: picked.rows.length }), false);
      } catch (error) {
        notify(error.message, true);
      }
    }


    // The merge: every selected row, one file.
    function downloadSelected(concept, panel) {
      const picked = selectedExport(concept, panel);
      if (!picked.rows.length) { return; }
      downloadCsv(buildCsv(picked.columns, picked.rows), csvFilenameFor(concept).replace(/\.csv$/, "-selected.csv"));
      notify(NPDevI18n.t("panels.bulk.statusDownloaded", "{count} selected row(s) downloaded.", { count: picked.rows.length }), false);
    }


    // Renders null (nothing appended by the caller) while nothing is selected, so an app generated
    // before this feature and one generated after render byte-identical grids until a user actually
    // checks a row.
    function buildBulkActionsBar(concept, panel) {
      const ids = selectedRecordIds(panel);
      if (!ids.length) { return null; }
      const bar = document.createElement("div");
      bar.className = "bulk-actions-bar";
      // B14: a named group, so assistive tech announces "Actions for the selected rows" on entry. (No
      // live region: the bar is rebuilt on every render, which makes announcements unreliable.)
      bar.setAttribute("role", "group");
      bar.setAttribute("aria-label", NPDevI18n.t("panels.bulk.barLabel", "Actions for the selected rows"));
      const count = document.createElement("span");
      count.className = "bulk-actions-count";
      count.textContent = NPDevI18n.t("panels.bulk.selectedCount", "{count} selected", { count: ids.length });
      bar.appendChild(count);
      if (ids.length < panel.records.length) {
        bar.appendChild(button(NPDevI18n.t("panels.bulk.selectAll", "Select all"), "", function () { selectAllOnPage(concept, panel); }));
      }
      bar.appendChild(button(NPDevI18n.t("panels.bulk.deselectAll", "Deselect all"), "", function () { clearSelection(panel); render(); }));
      // ui.selectionTools: on unless the concept declares it false (the manifest carries the key only then).
      if (concept.selectionTools !== false) {
        bar.appendChild(button(NPDevI18n.t("panels.bulk.openSelected", "Open selected"), "", function () { openSelected(concept, panel); }));
        bar.appendChild(button(NPDevI18n.t("panels.bulk.copySelected", "Copy selected"), "", function () { copySelected(concept, panel); }));
        bar.appendChild(button(NPDevI18n.t("panels.bulk.downloadSelected", "Download selected"), "", function () { downloadSelected(concept, panel); }));
      }
      // Not offered where the server says this person may not (same answer as the row buttons).
      if (conceptAllows(concept, "update")) {
        bar.appendChild(button(NPDevI18n.t("panels.bulk.setFieldOpen", "Set field…"), "", function () { openBulkSetFieldDialog(concept, panel); }));
      }
      if (conceptAllows(concept, "delete")) {
        bar.appendChild(button(NPDevI18n.t("panels.bulk.deleteSelected", "Delete selected"), "danger", function () { runBulkDelete(concept, panel); }));
      }
      return bar;
    }
    return { isRowSelected, toggleRowSelected, postConceptBatch, buildBulkActionsBar };
  });
})();
