/* NPDev business UI -- the Imports dialog for the model's declared dataImports[] (DATA-IMPORT).
 * Repo: NPDevGenerator/generator/src/main/resources/npdev-templates/static-assets/business-ui/views/data-imports.js
 * App:  static/npdev-business-ui/views/data-imports.js  (verbatim copy; NOT Mustache)
 *
 * Talks to DataImportController (/api/imports). Unlike csv-io.js's "Import CSV" (parsed in the browser, one POST
 * per row, fine for a few hundred rows), a declared import runs on the server: the file is streamed as the request
 * body, never parsed here, so a dictionary of a million lines costs the browser nothing. The preview sends only the
 * first 256 KB. The catalog is ADMIN/SUPERUSER-gated on the server; a caller who fails that check simply gets no
 * Imports button.
 */
(function () {
  "use strict";
  NPDevViews.registerModule("dataImports", function (host) {
    const { button, fetchJson, headers, notify, openModal, reloadAfterMutation, onCatalogLoaded } = host;

    const PREVIEW_BYTES = 256 * 1024;
    const POLL_MS = 1000;
    const state = { catalog: null, loading: false, failed: false };

    async function loadDataImportCatalog() {
      if (state.catalog || state.loading || state.failed) {
        return;
      }
      state.loading = true;
      try {
        const catalog = await fetchJson("/api/imports", { method: "GET", headers: headers() });
        state.catalog = catalog && Array.isArray(catalog.imports) ? catalog : { imports: [], runs: [], inbox: [] };
      } catch (error) {
        state.failed = true; // not an admin, or an app without the endpoint: no button, no noise
      }
      state.loading = false;
      if (state.catalog && state.catalog.imports.length && onCatalogLoaded) {
        onCatalogLoaded();
      }
    }

    function dataImportsFor(concept) {
      if (!state.catalog || !concept) {
        return [];
      }
      return state.catalog.imports.filter(function (recipe) { return recipe.concept === concept.conceptName; });
    }

    function rawHeaders() {
      const result = Object.assign({}, headers());
      result["Content-Type"] = "application/octet-stream";
      return result;
    }

    function el(tag, className, textContent) {
      const node = document.createElement(tag);
      if (className) { node.className = className; }
      if (textContent !== undefined && textContent !== null) { node.textContent = String(textContent); }
      return node;
    }

    function countsLine(counts) {
      const c = counts || {};
      return NPDevI18n.t("panels.dataImport.counts", "{read} read · {created} created · {updated} updated · {unchanged} unchanged · {notFound} not found · {filtered} filtered · {rejected} rejected", {
        read: c.read || 0, created: c.created || 0, updated: c.updated || 0, unchanged: c.unchanged || 0,
        notFound: c.notFound || 0, filtered: c.filtered || 0, rejected: c.rejected || 0
      });
    }

    function statusLabel(status) {
      switch (status) {
        case "QUEUED": return NPDevI18n.t("panels.dataImport.statusQueued", "Waiting to start");
        case "RUNNING": return NPDevI18n.t("panels.dataImport.statusRunning", "Importing…");
        case "SUCCEEDED": return NPDevI18n.t("panels.dataImport.statusSucceeded", "Finished");
        case "FAILED": return NPDevI18n.t("panels.dataImport.statusFailed", "Failed");
        case "CANCELLED": return NPDevI18n.t("panels.dataImport.statusCancelled", "Cancelled");
        case "UNDONE": return NPDevI18n.t("panels.dataImport.statusUndone", "Undone");
        default: return String(status || "");
      }
    }

    function actionLabel(action) {
      switch (action) {
        case "create": return NPDevI18n.t("panels.dataImport.actionCreate", "create");
        case "update": return NPDevI18n.t("panels.dataImport.actionUpdate", "update");
        case "unchanged": return NPDevI18n.t("panels.dataImport.actionUnchanged", "unchanged");
        case "skip": return NPDevI18n.t("panels.dataImport.actionSkip", "skip");
        case "filtered": return NPDevI18n.t("panels.dataImport.actionFiltered", "filtered");
        case "reject": return NPDevI18n.t("panels.dataImport.actionReject", "reject");
        default: return String(action || "");
      }
    }

    function describeRecipe(recipe) {
      const box = el("div", "data-import-recipe");
      if (recipe.description) {
        box.appendChild(el("p", "data-import-description", recipe.description));
      }
      const facts = el("ul", "data-import-facts");
      const format = recipe.format === "csv" && recipe.delimiter && recipe.delimiter !== ","
        ? NPDevI18n.t("panels.dataImport.formatWithDelimiter", "{format}, separated by \"{delimiter}\"", { format: recipe.format.toUpperCase(), delimiter: recipe.delimiter === " " ? "␠" : recipe.delimiter })
        : String(recipe.format || "").toUpperCase();
      facts.appendChild(el("li", null, NPDevI18n.t("panels.dataImport.factFormat", "File: {format} ({encoding}); gzip is detected by itself.", { format: format, encoding: recipe.encoding || "UTF-8" })));
      if (recipe.columns && recipe.columns.length) {
        facts.appendChild(el("li", null, NPDevI18n.t("panels.dataImport.factColumns", "Columns, in order: {columns}", { columns: recipe.columns.join(", ") })));
      }
      if (recipe.key && recipe.key.length) {
        facts.appendChild(el("li", null, NPDevI18n.t("panels.dataImport.factKey", "Mode {mode}: a row whose {key} already exists is updated ({fields}).", { mode: recipe.mode, key: recipe.key.join(" + "), fields: (recipe.updateFields || []).join(", ") })));
      } else {
        facts.appendChild(el("li", null, NPDevI18n.t("panels.dataImport.factInsert", "Every accepted row is created.")));
      }
      if (recipe.undoable) {
        facts.appendChild(el("li", null, NPDevI18n.t("panels.dataImport.factUndoable", "A finished run can be undone: the rows it created are deleted.")));
      }
      box.appendChild(facts);
      const p = recipe.provenance || {};
      if (p.source || p.license || p.attribution) {
        const prov = el("p", "data-import-provenance");
        prov.textContent = NPDevI18n.t("panels.dataImport.provenance", "Source: {source} · License: {license}", { source: p.source || "—", license: p.license || "—" })
          + (p.attribution ? " · " + p.attribution : "");
        if (p.url) {
          prov.appendChild(document.createTextNode(" · "));
          const link = el("a", null, p.url);
          link.href = p.url;
          link.target = "_blank";
          link.rel = "noopener noreferrer";
          prov.appendChild(link);
        }
        box.appendChild(prov);
      }
      return box;
    }

    function previewTable(preview, recipe) {
      const fields = Object.keys(recipe.fields || {});
      const table = el("table", "import-preview-table data-import-preview");
      const head = el("tr");
      head.appendChild(el("th", null, NPDevI18n.t("panels.dataImport.headerLine", "Line")));
      head.appendChild(el("th", null, NPDevI18n.t("panels.dataImport.headerAction", "Result")));
      fields.forEach(function (name) { head.appendChild(el("th", null, name)); });
      const thead = el("thead");
      thead.appendChild(head);
      table.appendChild(thead);
      const tbody = el("tbody");
      (preview.rows || []).forEach(function (row) {
        const tr = el("tr", "data-import-row-" + row.action);
        tr.dataset.importAction = row.action;
        tr.appendChild(el("td", null, row.line));
        tr.appendChild(el("td", null, actionLabel(row.action)));
        fields.forEach(function (name) {
          const value = row.data ? row.data[name] : null;
          tr.appendChild(el("td", null, value === null || value === undefined ? "" : (typeof value === "object" ? JSON.stringify(value) : value)));
        });
        tbody.appendChild(tr);
        if (row.notes && row.notes.length) {
          const note = el("tr", "import-row-note");
          const td = el("td", null, row.notes.join(" "));
          td.colSpan = fields.length + 2;
          note.appendChild(td);
          tbody.appendChild(note);
        }
      });
      table.appendChild(tbody);
      return table;
    }

    async function downloadRejected(runId) {
      const response = await fetch("/api/imports/runs/" + encodeURIComponent(runId) + "/rejected.csv", { headers: headers() });
      if (!response.ok) {
        notify(NPDevI18n.t("panels.dataImport.rejectedUnavailable", "The rejected rows could not be downloaded (HTTP {status}).", { status: response.status }), true);
        return;
      }
      const blob = await response.blob();
      const link = document.createElement("a");
      link.href = URL.createObjectURL(blob);
      link.download = "import-" + runId + "-rejected.csv";
      document.body.appendChild(link);
      link.click();
      link.remove();
      setTimeout(function () { URL.revokeObjectURL(link.href); }, 1000);
    }

    function openDataImportsDialog(concept) {
      const recipes = dataImportsFor(concept);
      if (!recipes.length) {
        return;
      }
      const canUseServerSources = Boolean(state.catalog && state.catalog.canUseServerSources);
      const body = el("div", "import-modal-body data-import-body");
      let recipe = recipes[0];

      if (recipes.length > 1) {
        const pick = el("label", "data-import-pick");
        pick.appendChild(el("span", null, NPDevI18n.t("panels.dataImport.chooseRecipe", "Import")));
        const select = el("select");
        recipes.forEach(function (r, index) {
          const option = el("option", null, r.label || r.name);
          option.value = String(index);
          select.appendChild(option);
        });
        select.addEventListener("change", function () {
          recipe = recipes[Number(select.value)];
          paintRecipe();
        });
        pick.appendChild(select);
        body.appendChild(pick);
      }
      const recipeBox = el("div");
      body.appendChild(recipeBox);

      const dropzone = el("div", "import-dropzone");
      dropzone.dataset.state = "idle";
      const fileInput = el("input", "import-dropzone-input");
      fileInput.type = "file";
      fileInput.setAttribute("aria-label", NPDevI18n.t("panels.dataImport.fileLabel", "File to import"));
      const dropTitle = el("span", "import-dropzone-title", NPDevI18n.t("panels.dataImport.dropTitle", "Drop the file here"));
      const dropHint = el("span", "import-dropzone-hint", NPDevI18n.t("panels.dataImport.dropHint", "or choose it; it is sent to the server as it is, of any size"));
      dropzone.appendChild(fileInput);
      dropzone.appendChild(dropTitle);
      dropzone.appendChild(dropHint);
      body.appendChild(dropzone);

      let inboxSelect = null;
      if (canUseServerSources && state.catalog.inbox && state.catalog.inbox.length) {
        const inboxLabel = el("label", "data-import-inbox");
        inboxLabel.appendChild(el("span", null, NPDevI18n.t("panels.dataImport.inboxLabel", "…or a file already on the server (data/imports/inbox)")));
        inboxSelect = el("select");
        inboxSelect.appendChild(el("option", null, "—"));
        inboxSelect.options[0].value = "";
        state.catalog.inbox.forEach(function (name) {
          const option = el("option", null, name);
          option.value = name;
          inboxSelect.appendChild(option);
        });
        inboxLabel.appendChild(inboxSelect);
        body.appendChild(inboxLabel);
      }

      const previewWrap = el("div", "import-preview-wrap");
      previewWrap.setAttribute("tabindex", "0");
      previewWrap.setAttribute("role", "region");
      previewWrap.setAttribute("aria-label", NPDevI18n.t("panels.dataImport.previewRegion", "Import preview"));
      const summary = el("div", "import-summary");
      summary.setAttribute("aria-live", "polite");
      const runBox = el("div", "data-import-run");
      body.appendChild(previewWrap);
      body.appendChild(summary);
      body.appendChild(runBox);

      const actions = el("div", "modal-actions form-actions");
      const previewButton = button(NPDevI18n.t("panels.dataImport.preview", "Preview"), "", async function () {
        const file = fileInput.files && fileInput.files[0];
        if (!file) {
          summary.textContent = NPDevI18n.t("panels.dataImport.chooseFileFirst", "Choose a file first.");
          return;
        }
        previewButton.disabled = true;
        summary.textContent = NPDevI18n.t("panels.dataImport.previewing", "Reading the first rows…");
        try {
          const preview = await fetchJson("/api/imports/" + encodeURIComponent(recipe.name) + "/preview?rows=20",
            { method: "POST", headers: rawHeaders(), body: file.slice(0, PREVIEW_BYTES) });
          previewWrap.innerHTML = "";
          previewWrap.appendChild(previewTable(preview, recipe));
          summary.textContent = NPDevI18n.t("panels.dataImport.previewSummary", "First rows of {file}: {counts}. Nothing was written.", { file: file.name, counts: countsLine(preview.counts) });
        } catch (error) {
          summary.textContent = error.message;
        }
        previewButton.disabled = false;
      });
      const startButton = button(NPDevI18n.t("panels.dataImport.start", "Start import"), "primary", async function () {
        const file = fileInput.files && fileInput.files[0];
        const inboxName = inboxSelect && inboxSelect.value;
        if (!file && !inboxName) {
          summary.textContent = NPDevI18n.t("panels.dataImport.chooseFileFirst", "Choose a file first.");
          return;
        }
        startButton.disabled = true;
        try {
          const base = "/api/imports/" + encodeURIComponent(recipe.name) + "/runs";
          const run = file
            ? await fetchJson(base + "?fileName=" + encodeURIComponent(file.name), { method: "POST", headers: rawHeaders(), body: file })
            : await fetchJson(base + "/inbox?file=" + encodeURIComponent(inboxName), { method: "POST", headers: headers() });
          follow(run);
        } catch (error) {
          summary.textContent = error.message;
          startButton.disabled = false;
        }
      });
      actions.appendChild(previewButton);
      actions.appendChild(startButton);
      let urlButton = null;
      if (canUseServerSources) {
        urlButton = button(NPDevI18n.t("panels.dataImport.fetchUrl", "Fetch from the declared address"), "", async function () {
          urlButton.disabled = true;
          summary.textContent = NPDevI18n.t("panels.dataImport.fetching", "The server is downloading the file…");
          try {
            follow(await fetchJson("/api/imports/" + encodeURIComponent(recipe.name) + "/runs/url", { method: "POST", headers: headers() }));
          } catch (error) {
            summary.textContent = error.message;
            urlButton.disabled = false;
          }
        });
        actions.appendChild(urlButton);
      }
      body.appendChild(actions);

      const history = el("div", "data-import-history");
      body.appendChild(history);

      fileInput.addEventListener("change", function () {
        const file = fileInput.files && fileInput.files[0];
        dropzone.dataset.state = file ? "ready" : "idle";
        dropTitle.textContent = file ? file.name : NPDevI18n.t("panels.dataImport.dropTitle", "Drop the file here");
        previewWrap.innerHTML = "";
        summary.textContent = "";
      });

      function paintRecipe() {
        recipeBox.innerHTML = "";
        recipeBox.appendChild(describeRecipe(recipe));
        if (urlButton) {
          urlButton.hidden = !recipe.url;
        }
        previewWrap.innerHTML = "";
        summary.textContent = "";
        paintHistory();
      }

      // An earlier run's time in the person's region and time zone, never the raw ISO instant the API returns.
      function formatRunTime(iso) {
        const at = new Date(iso || "");
        return isNaN(at.getTime()) ? String(iso || "") : at.toLocaleString(NPDevI18n.tag ? NPDevI18n.tag() : undefined);
      }

      function paintHistory() {
        history.innerHTML = "";
        const runs = ((state.catalog && state.catalog.runs) || []).filter(function (r) { return r.importName === recipe.name; });
        if (!runs.length) {
          return;
        }
        history.appendChild(el("h4", null, NPDevI18n.t("panels.dataImport.historyTitle", "Earlier runs")));
        const list = el("ul");
        runs.slice(0, 5).forEach(function (r) {
          const item = el("li", null, NPDevI18n.t("panels.dataImport.historyItem", "{when} · {source} · {status} · {counts}", {
            when: formatRunTime(r.createdAt), source: r.source || "", status: statusLabel(r.status), counts: countsLine(r.counts)
          }));
          item.appendChild(document.createTextNode(" "));
          item.appendChild(runButtons(r, function () { paintHistory(); }));
          list.appendChild(item);
        });
        history.appendChild(list);
      }

      function runButtons(run, onChange) {
        const wrap = el("span", "data-import-run-actions");
        if (run.counts && run.counts.rejected > 0) {
          wrap.appendChild(button(NPDevI18n.t("panels.dataImport.downloadRejected", "Rejected rows (CSV)"), "", function () { downloadRejected(run.id); }));
        }
        if (run.undoable) {
          let armed = false;
          const undo = button(NPDevI18n.t("panels.dataImport.undo", "Undo"), "", async function () {
            if (!armed) {
              armed = true;
              undo.textContent = NPDevI18n.t("panels.dataImport.undoConfirm", "Delete the {count} row(s) this run created?", { count: run.counts ? run.counts.created : 0 });
              return;
            }
            undo.disabled = true;
            try {
              const done = await fetchJson("/api/imports/runs/" + encodeURIComponent(run.id) + "/undo", { method: "POST", headers: headers() });
              Object.assign(run, done);
              notify(NPDevI18n.t("panels.dataImport.undone", "{count} row(s) deleted.", { count: done.undoneRows || 0 }), false);
              await reloadAfterMutation(concept);
              onChange();
            } catch (error) {
              notify(error.message, true);
              undo.disabled = false;
            }
          });
          wrap.appendChild(undo);
        }
        return wrap;
      }

      function follow(run) {
        runBox.innerHTML = "";
        const line = el("p", "data-import-progress");
        runBox.appendChild(line);
        const cancel = button(NPDevI18n.t("panels.dataImport.cancel", "Cancel"), "", async function () {
          cancel.disabled = true;
          try {
            await fetchJson("/api/imports/runs/" + encodeURIComponent(run.id) + "/cancel", { method: "POST", headers: headers() });
          } catch (error) {
            notify(error.message, true);
          }
        });
        runBox.appendChild(cancel);
        let current = run;
        async function tick() {
          line.textContent = statusLabel(current.status) + " — " + countsLine(current.counts)
            + (current.message ? " — " + current.message : "");
          if (current.status === "QUEUED" || current.status === "RUNNING") {
            setTimeout(async function () {
              try {
                current = await fetchJson("/api/imports/runs/" + encodeURIComponent(run.id), { method: "GET", headers: headers() });
              } catch (error) {
                line.textContent = error.message;
                return;
              }
              tick();
            }, POLL_MS);
            return;
          }
          cancel.remove();
          startButton.disabled = false;
          if (urlButton) { urlButton.disabled = false; }
          runBox.appendChild(runButtons(current, function () { follow(current); }));
          if (state.catalog) {
            state.catalog.runs = [current].concat((state.catalog.runs || []).filter(function (r) { return r.id !== current.id; }));
            paintHistory();
          }
          notify(NPDevI18n.t("panels.dataImport.finished", "Import {status}: {counts}", { status: statusLabel(current.status), counts: countsLine(current.counts) }), current.status !== "SUCCEEDED");
          if ((current.counts && (current.counts.created || current.counts.updated))) {
            await reloadAfterMutation(concept);
          }
        }
        tick();
      }

      paintRecipe();
      openModal(NPDevI18n.t("panels.dataImport.title", "Import into {concept}", { concept: concept.displayName }), body);
    }

    return { loadDataImportCatalog, dataImportsFor, openDataImportsDialog };
  });
})();
