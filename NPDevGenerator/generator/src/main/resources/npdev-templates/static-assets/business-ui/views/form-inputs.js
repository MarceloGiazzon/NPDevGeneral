/* NPDev business UI -- form input controls and picker dialog (CARVE-1).
 * Repo: NPDevGenerator/generator/src/main/resources/npdev-templates/static-assets/business-ui/views/form-inputs.js
 * App:  static/npdev-business-ui/views/form-inputs.js  (verbatim copy; NOT Mustache)
 *
 * Moved verbatim out of business-ui-app.mustache. It runs inside a factory registered with
 * NPDevViews.registerModule (registry.js); app.js calls NPDevViews.module("formInputs", host) once,
 * where host carries the app.js helpers/state this code uses, and destructures the returned exports.
 */
(function () {
  "use strict";
  NPDevViews.registerModule("formInputs", function (host) {
    const {
      button, closeModalIn, createCustomWidgetInput, el, fetchJson, fetchReferenceOptionRows, fileHandleUrl, formatValue, headers, humanize, isImageField, isImageFileValue, labelRows, loadReferenceLabel, lookupLabel, openModalInto, referenceCacheKey, referenceOptionsTruncatedText, renderReadFailure, setStatus, state, text, whereExpression
    } = host;

    function createInput(field, value, recordId) {
      if (field.widget === "custom" && field.customWidgetRef) {
        return createCustomWidgetInput(field, value);
      }
      if (field.type === "file") {
        return createFileInput(field, value);
      }
      if (field.type === "array" && field.widget === "multiselect" && field.itemsSchema && field.itemsSchema.type === "enum") {
        return createArrayEnumMultiselectInput(field, Array.isArray(value) ? value : []);
      }
      if (field.type === "array" && field.itemsSchema) {
        return createArrayTableInput(field, Array.isArray(value) ? value : []);
      }
      if (field.type === "object" && field.objectSchema) {
        return createObjectInput(field, value && typeof value === "object" ? value : {});
      }
      const linkMode = linksWithoutRead(field);
      if (linkMode === "refused") {
        return createLinkByIdInput(field, value);
      }
      if (linkMode === "offer") {
        return withPasteIdOption(field, value, recordId);
      }
      if (field.widget === "multiselect" && field.reference) {
        return createMultiSelectInput(field, recordId);
      }
      if (field.widget === "select" && field.reference) {
        return createReferenceSelectInput(field, value);
      }
      if (field.widget === "autocomplete" && field.reference) {
        return createAutocompleteInput(field, value);
      }
      if (field.widget === "lookup" && field.reference) {
        return createLookupInput(field, value);
      }
      if (field.widget === "image-select" && (field.reference || (field.enumValues && field.enumValues.length))) {
        return createImageSelectInput(field, value);
      }
      if (field.enumValues && field.enumValues.length) {
        if (field.widget === "autocomplete") {
          return createEnumAutocompleteInput(field, value);
        }
        return createEnumSelect(field, value);
      }
      if (field.widget === "rating") {
        return createRatingInput(field, value);
      }
      if (field.widget === "richtext") {
        return createRichTextInput(field, value);
      }
      if (field.widget === "uuid") {
        return createUuidInput(field, value);
      }
      if (field.type === "boolean") {
        const input = document.createElement("input");
        input.name = field.name;
        input.type = "checkbox";
        input.checked = Boolean(value);
        if (field.widget === "toggle") {
          input.className = "toggle-switch-input";
        }
        return input;
      }
      if (field.widget === "textarea") {
        const textarea = document.createElement("textarea");
        textarea.name = field.name;
        textarea.rows = 3;
        textarea.value = value === null || value === undefined ? "" : String(value);
        applyFieldPlaceholder(textarea, field);
        return textarea;
      }
      if (field.widget === "slider") {
        return createSliderInput(field, value);
      }
      const input = document.createElement("input");
      input.name = field.name;
      // field.widget === "currency" MUST be checked before the generic number/decimal branch below --
      // a currency field's field.type is "decimal" (or "number"/"integer"), which would otherwise match
      // that earlier, more general branch first in this else-if chain and leave step unset, defaulting
      // the browser's native number-input validation to step=1 and rejecting any 2-decimal amount.
      if (field.widget === "currency") {
        input.type = "number";
        input.step = "0.01";
      } else if (field.widget === "datetime-local" || field.type === "datetime") {
        input.type = "datetime-local";
      } else if (field.widget === "date" || field.type === "date") {
        input.type = "date";
      } else if (field.widget === "number" || field.type === "number" || field.type === "integer" || field.type === "decimal") {
        input.type = "number";
        // Without step="any" the browser takes step=1 and refuses to submit a value with cents (6.75), sending nothing.
        if (field.type !== "integer" && field.type !== "long") { input.step = "any"; }
      } else if (field.widget === "color") {
        input.type = "color";
      } else if (field.widget === "email") {
        input.type = "email";
      } else if (field.widget === "tel") {
        input.type = "tel";
      } else if (field.widget === "url") {
        input.type = "url";
      } else if (field.widget === "password") {
        input.type = "password";
      } else {
        input.type = "text";
      }
      if (input.type === "datetime-local") {
        input.value = datetimeLocalValue(value);
        // remember the stored text and what the control showed for it: an untouched control is saved back as the stored text
        input.dataset.npdevStored = value === null || value === undefined ? "" : String(value);
        input.dataset.npdevShown = input.value;
        // a stored value with seconds is shown whole instead of being refused by the control's default one-minute step
        if (/T\d{2}:\d{2}:\d{2}/.test(input.value)) { input.step = "any"; }
      } else {
        input.value = value === null || value === undefined ? "" : String(value);
      }
      applyFieldPlaceholder(input, field);
      // email / phone / web address: the right phone keyboard and the browser's own autofill (views/mobile.js)
      if (window.npdevMobile && (input.type === "text" || input.type === field.widget)) {
        window.npdevMobile.applyKeyboard(input, field.name, field.widget, field.type);
      }
      if (field.widget === "password") {
        return wrapPasswordInput(input);
      }
      if (field.widget === "currency") {
        return wrapCurrencyInput(input, field);
      }
      return input;
    }

    // ui.placeholder: the model's own hint inside an empty text-like input, shown as written (model text, not catalogue text).
    // Only the input types that draw a placeholder get it (a date, datetime-local or colour control has none to show).
    const PLACEHOLDER_TYPES = ["text", "email", "tel", "url", "password", "number", "textarea"];
    function applyFieldPlaceholder(control, field) {
      const hint = field && typeof field.placeholder === "string" ? field.placeholder.trim() : "";
      if (hint && PLACEHOLDER_TYPES.indexOf(control.type) !== -1) {
        control.placeholder = hint;
      }
    }

    // A stored datetime is an instant in UTC ("2026-12-01T13:30:00Z", or with an offset); an <input type=datetime-local>
    // takes only a wall-clock "yyyy-MM-ddTHH:mm[:ss]" and rejects anything ending in "Z" (it would show EMPTY, and a save
    // would then clear the value). The instant is shown in the person's local time, and submitForm turns the local text
    // back into the same UTC instant (datetimeLocalToInstant), so open + save without a change keeps the stored value.
    function pad2(n) { return n < 10 ? "0" + n : String(n); }
    function datetimeLocalValue(value) {
      if (value === null || value === undefined || value === "") { return ""; }
      const raw = String(value).trim();
      // already a wall-clock text the control accepts: keep it exactly
      if (/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?$/.test(raw)) { return raw; }
      const when = new Date(raw);
      if (isNaN(when.getTime())) { return ""; }
      return when.getFullYear() + "-" + pad2(when.getMonth() + 1) + "-" + pad2(when.getDate())
        + "T" + pad2(when.getHours()) + ":" + pad2(when.getMinutes())
        + (when.getSeconds() || when.getMilliseconds() ? ":" + pad2(when.getSeconds()) : "")
        + (when.getMilliseconds() ? "." + String(when.getMilliseconds() + 1000).slice(1) : "");
    }

    // The save side of datetimeLocalValue: the control's wall-clock text becomes the UTC instant the person meant (the
    // server reads a zone-less text in ITS OWN zone, which is not the person's). An untouched control returns the stored
    // text exactly, so open + save without a change never rewrites the value (not even its precision).
    function datetimeLocalToInstant(control) {
      const shown = control.value;
      if (!shown) { return ""; }
      if (control.dataset && control.dataset.npdevStored && shown === control.dataset.npdevShown) { return control.dataset.npdevStored; }
      const when = new Date(shown);
      return isNaN(when.getTime()) ? shown : when.toISOString();
    }



    // Top-level entry points (called from createInput()'s field dispatch): build the editor and
    // return just the element -- the value round-trips through the hidden input's real form
    // `name` via the existing currentFormValues()/submitForm() JSON.parse path, same as before.
    function createArrayTableInput(field, rows) {
      return createNestedArrayEditor(field.itemsSchema, field.name, rows, null).element;
    }


    function createObjectInput(field, value) {
      return createNestedObjectEditor(field.objectSchema, field.name, value, null).element;
    }


    // Recursive editors for object/array fields, depth-unlimited (mirrors the generator's
    // recursive objectSchema/itemsSchema emission). `schema` is a {type, properties, items?} node
    // -- either a top-level field's own objectSchema/itemsSchema, or a nested property's. `name` is
    // only set at the top level (it becomes the real <input name> submitForm reads); nested calls
    // pass null and instead expose `getValue()`, which the PARENT editor calls during its own
    // syncHidden() so a value of any nesting depth round-trips correctly.
    //
    // `onChange` is how a change at ANY depth reaches the form's top-level hidden input: each level
    // only listens for input events on its OWN direct leaf inputs, so without propagation, editing a
    // deeply-nested leaf (e.g. level 3) would refresh level 3's own hidden snapshot but never the
    // level-1/level-2 ancestors' -- and submitForm only ever reads the level-1 (top-level) hidden
    // input.
    //
    // `getValue` (exposed to the parent, used while the parent ASSEMBLES its own value) and
    // `notifyChange` (used as the child's `onChange`, fired on a leaf edit) MUST be two different
    // functions even though both refresh this level's own hidden snapshot: if the parent's assembly
    // pass called the SAME function that also re-invokes the parent (via onChange), every leaf edit
    // would recurse parent->child->parent->child... infinitely (child.notifyChange calls
    // onChange===parent.notifyChange, which calls child.getValue() to assemble itself -- if getValue
    // were notifyChange, that nested call would re-trigger onChange again, forever). `getValue` is
    // the pure, side-effect-only-on-self computation; `notifyChange` adds "and tell whoever owns me".
    function createNestedObjectEditor(schema, name, value, onChange) {
      const propsSchema = (schema && schema.properties) || {};
      const propNames = Object.keys(propsSchema);
      const wrapper = document.createElement("div");
      wrapper.className = "object-group-editor";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      if (name) { hidden.name = name; }

      const nestedGetters = {};

      function getValue() {
        const out = {};
        propNames.forEach(function (prop) {
          if (nestedGetters[prop]) {
            out[prop] = nestedGetters[prop]();
            return;
          }
          const inp = wrapper.querySelector("[data-prop=\"" + prop + "\"]");
          out[prop] = inp ? text(inp.value).trim() : "";
        });
        hidden.value = JSON.stringify(out);
        return out;
      }

      function notifyChange() {
        getValue();
        if (onChange) { onChange(); }
      }

      const grid = document.createElement("div");
      grid.className = "object-group-grid";
      propNames.forEach(function (prop) {
        const propSchema = propsSchema[prop] || {};
        const existing = value ? value[prop] : null;
        const propLabel = document.createElement("label");
        propLabel.className = "object-group-field";
        const labelText = document.createElement("span");
        labelText.className = "field-label-text";
        labelText.textContent = humanize(prop);
        propLabel.appendChild(labelText);

        if (propSchema.objectSchema) {
          const nested = createNestedObjectEditor(propSchema.objectSchema, null, existing && typeof existing === "object" ? existing : {}, notifyChange);
          nestedGetters[prop] = nested.getValue;
          propLabel.appendChild(nested.element);
        } else if (propSchema.itemsSchema) {
          const nested = createNestedArrayEditor(propSchema.itemsSchema, null, Array.isArray(existing) ? existing : [], notifyChange);
          nestedGetters[prop] = nested.getValue;
          propLabel.appendChild(nested.element);
        } else {
          const inp = document.createElement("input");
          inp.type = "text";
          inp.dataset.prop = prop;
          inp.value = existing === null || existing === undefined ? "" : String(existing);
          inp.addEventListener("input", notifyChange);
          propLabel.appendChild(inp);
        }
        grid.appendChild(propLabel);
      });

      wrapper.appendChild(grid);
      wrapper.appendChild(hidden);
      getValue();
      return { element: wrapper, getValue: getValue };
    }


    function createNestedArrayEditor(schema, name, rows, onChange) {
      const propsSchema = (schema && schema.properties) || {};
      const propNames = Object.keys(propsSchema);
      const wrapper = document.createElement("div");
      wrapper.className = "array-table-editor";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      if (name) { hidden.name = name; }

      const rowGetters = [];

      function getValue() {
        const out = rowGetters.map(function (getRow) { return getRow(); });
        hidden.value = JSON.stringify(out);
        return out;
      }

      function notifyChange() {
        getValue();
        if (onChange) { onChange(); }
      }

      const table = document.createElement("table");
      table.className = "array-editor-table";
      const thead = document.createElement("thead");
      const headRow = document.createElement("tr");
      propNames.forEach(function (prop) {
        const th = document.createElement("th");
        th.textContent = humanize(prop);
        headRow.appendChild(th);
      });
      headRow.appendChild(document.createElement("th"));
      thead.appendChild(headRow);
      table.appendChild(thead);

      const tbody = document.createElement("tbody");

      function addRow(rowData) {
        const tr = document.createElement("tr");
        tr.className = "array-row";
        const cellGetters = {};
        propNames.forEach(function (prop) {
          const td = document.createElement("td");
          const propSchema = propsSchema[prop] || {};
          const existing = rowData ? rowData[prop] : null;
          if (propSchema.objectSchema) {
            const nested = createNestedObjectEditor(propSchema.objectSchema, null, existing && typeof existing === "object" ? existing : {}, notifyChange);
            cellGetters[prop] = nested.getValue;
            td.appendChild(nested.element);
          } else if (propSchema.itemsSchema) {
            const nested = createNestedArrayEditor(propSchema.itemsSchema, null, Array.isArray(existing) ? existing : [], notifyChange);
            cellGetters[prop] = nested.getValue;
            td.appendChild(nested.element);
          } else {
            const inp = document.createElement("input");
            inp.type = "text";
            inp.dataset.prop = prop;
            inp.value = existing !== null && existing !== undefined ? String(existing) : "";
            inp.addEventListener("input", notifyChange);
            td.appendChild(inp);
            cellGetters[prop] = function () { return text(inp.value).trim(); };
          }
          tr.appendChild(td);
        });
        const tdDel = document.createElement("td");
        tdDel.appendChild(button("×", "danger", function () {
          tr.remove();
          const idx = rowGetters.indexOf(rowGetter);
          if (idx >= 0) { rowGetters.splice(idx, 1); }
          notifyChange();
        }));
        tr.appendChild(tdDel);
        tbody.appendChild(tr);

        const rowGetter = function () {
          const item = {};
          propNames.forEach(function (prop) { item[prop] = cellGetters[prop] ? cellGetters[prop]() : ""; });
          return item;
        };
        rowGetters.push(rowGetter);
        notifyChange();
      }

      (Array.isArray(rows) ? rows : []).forEach(addRow);
      table.appendChild(tbody);

      const addBtn = button(NPDevI18n.t("panels.form.addRow", "+ Add row"), "", function () { addRow(null); });
      wrapper.appendChild(table);
      wrapper.appendChild(addBtn);
      wrapper.appendChild(hidden);
      getValue();
      return { element: wrapper, getValue: getValue };
    }


    function createEnumSelect(field, value) {
      const select = document.createElement("select");
      select.name = field.name;
      // F3 (UI review 2026-12-08): the empty choice says what to do instead of being a blank line.
      select.appendChild(new Option(NPDevI18n.t("panels.form.choose", "— choose —"), ""));

      const options = Array.isArray(field.enumOptions) && field.enumOptions.length
        ? field.enumOptions
        : field.enumValues.map(function (option) {
            return {
              value: option,
              label: option,
              deprecated: false,
              default: false,
              group: "",
              description: ""
            };
          });

      options.forEach(function (option) {
        if (!option || option.value === null || option.value === undefined || option.value === "") {
          return;
        }
        const label = option.label || option.value;
        const element = new Option(label, option.value);
        if (option.deprecated) {
          element.disabled = true;
          element.textContent = NPDevI18n.t("panels.form.deprecatedOption", "{label} (deprecated)", { label: label });
        }
        if (option.group) {
          element.dataset.group = option.group;
        }
        if (option.description) {
          element.title = option.description;
        }
        select.appendChild(element);
      });

      const current = text(value);
      const defaultValue = text(field.defaultEnumValue);
      select.value = current || defaultValue || "";
      return select;
    }


    // ---- N1: the reference combobox (UI review 2026-12-08, finding F4) ------------------------------------
    // A single reference is a combobox: type to narrow the list, pick with the keyboard or the pointer, or
    // Browse for a table with columns. The id lives in the hidden input, the only NAMED control of the field;
    // the visible input is the combobox and carries no name, so form.elements, the unsaved-changes snapshot and
    // submitForm still see exactly one control per field.
    // Rules that matter:
    //  - a search is pushed down as where=<displayField>:contains:<text>; the free-text filter parameter only
    //    reads the first 1000 rows of a target, so it is the fallback, never the first choice;
    //  - a stale answer is dropped by a sequence number, never by aborting the fetch (an aborted fetch looks
    //    like a dead connection to fetchJson);
    //  - a pick fires input and change on the hidden input, so the dirty guard and the visibleWhen rules run;
    //  - the list shows only what the list route (or the label route) returned: it cannot show more than Browse.
    const REF_PAGE_SIZE = 20;
    const REF_RECENT_MAX = 5;
    const REF_DEBOUNCE_MS = 250;
    let refComboboxSeq = 0;

    // The target concept's own name in words: a namespaced target keeps no namespace in the text.
    function referenceConceptNoun(reference) {
      const raw = text((reference || {}).targetConcept);
      const at = raw.lastIndexOf("::");
      const bare = at >= 0 ? raw.slice(at + 2) : raw;
      return bare ? humanize(bare) : "";
    }

    // A where clause splits on a comma or a semicolon, so a typed value holding one cannot be pushed down; a target
    // with no display field of its own (the id is the label) has nothing to match against either.
    function referenceCanPushDown(reference, query) {
      return Boolean(reference.displayField) && reference.displayField !== reference.targetIdField && !/[,;]/.test(query);
    }

    // More than one field can be shown or searched: a miss on the display field alone is worth one retry with the filter.
    function referenceHasOtherSearchFields(reference) {
      return (Array.isArray(reference.displayFields) && reference.displayFields.length > 1)
        || (Array.isArray(reference.searchFields) && reference.searchFields.length > 1)
        || Boolean(reference.displayTemplate) || Boolean(reference.labelVia);
    }

    // The query string of one list request: the first page only, sorted as the picker sorts, the declared picker
    // filter ANDed with the typed text.
    function referenceSearchParams(reference, query, declaredWhere, opts) {
      const o = opts || {};
      const q = text(query).trim();
      const params = new URLSearchParams();
      params.set("page", "0");
      params.set("size", String(o.size || REF_PAGE_SIZE));
      const sortField = Array.isArray(reference.orderBy) && reference.orderBy.length
        ? reference.orderBy[0]
        : (reference.displayField || reference.targetIdField);
      if (sortField && !o.dropSort) {
        params.set("sort", sortField);
        params.set("direction", "asc");
      }
      const clauses = declaredWhere ? [declaredWhere] : [];
      if (q) {
        if (!o.forceFilter && referenceCanPushDown(reference, q)) {
          clauses.push(reference.displayField + ":contains:" + q);
        } else {
          params.set("filter", q);
        }
      }
      if (clauses.length) { params.set("where", clauses.join(",")); }
      return params;
    }

    function referenceInvalidSort(error) {
      try {
        return JSON.stringify((error && error.payload) || "").indexOf("invalid_sort") >= 0;
      } catch (ignored) {
        return false;
      }
    }

    // N1 slice 2: ONE search for both ways in, the combobox list and the Browse dialog. The typed text is pushed down
    // as where=<displayField>:contains:<text>; a refused push-down (400/422/5xx), or an empty one on a target searched
    // by more than one field, is retried with the free-text filter; a target that refuses the sort is asked unsorted.
    // Answers { rows, total } with the rows already labelled (REG-336: a satellite by the record it extends).
    async function loadReferenceChoices(reference, query, declaredWhere, size) {
      let forceFilter = false;
      let dropSort = false;
      for (let attempt = 0; attempt < 4; attempt++) {
        const params = referenceSearchParams(reference, query, declaredWhere, { size: size, forceFilter: forceFilter, dropSort: dropSort });
        const pushed = Boolean(query) && !forceFilter && referenceCanPushDown(reference, query);
        let payload;
        try {
          payload = await fetchJson(reference.endpointBase + "?" + params.toString(), { method: "GET", headers: headers() });
        } catch (error) {
          const code = error && error.status;
          if (referenceInvalidSort(error) && !dropSort) {
            dropSort = true;
            continue;
          }
          if (pushed && (code === 400 || code === 422 || code >= 500)) {
            forceFilter = true;
            continue;
          }
          throw error;
        }
        const rows = Array.isArray(payload && payload.content) ? payload.content : [];
        if (!rows.length && pushed && referenceHasOtherSearchFields(reference)) {
          forceFilter = true;
          continue;
        }
        await labelRows(reference, rows);
        const total = payload && typeof payload.totalElements === "number" ? payload.totalElements : rows.length;
        return { rows: rows, total: total };
      }
      return { rows: [], total: 0 };
    }

    // Recents live under the offline-cache prefix the shell wipes at sign-out and on a change of person, so a shared
    // phone never shows one person's labels to the next. The cache key already encodes the display rules.
    function referenceRecentsKey(actorId, reference) {
      return "npdev.offline.v1:recent:" + text(actorId) + ":" + referenceCacheKey(reference, "");
    }

    // The newest pick first, no duplicate id, at most `max` entries.
    function referenceRecentsAdd(list, id, label, max) {
      const key = text(id);
      const out = [{ id: key, label: text(label) }];
      (Array.isArray(list) ? list : []).forEach(function (entry) {
        if (entry && text(entry.id) && text(entry.id) !== key) {
          out.push({ id: text(entry.id), label: text(entry.label) });
        }
      });
      return out.slice(0, max || REF_RECENT_MAX);
    }

    function referenceRecentsRead(storageKey) {
      try {
        const parsed = JSON.parse(window.localStorage.getItem(storageKey) || "[]");
        return (Array.isArray(parsed) ? parsed : []).filter(function (entry) {
          return entry && typeof entry.id === "string" && entry.id && typeof entry.label === "string";
        }).slice(0, REF_RECENT_MAX);
      } catch (error) {
        return [];
      }
    }

    function referenceRecentsWrite(storageKey, list) {
      try {
        if (list.length) {
          window.localStorage.setItem(storageKey, JSON.stringify(list));
        } else {
          window.localStorage.removeItem(storageKey);
        }
      } catch (error) {
        // private mode or a full quota: recents are a convenience, never a requirement
      }
    }

    // A muted second line for an option: the first picker columns that the label does not already show, so two rows
    // with the same name can be told apart. Raw ids are never shown (they mean nothing to this audience).
    function referenceOptionDetail(reference, row) {
      if (reference.displayTemplate || !row) { return ""; }
      const shown = Array.isArray(reference.displayFields) && reference.displayFields.length ? reference.displayFields : [reference.displayField];
      const columns = Array.isArray(reference.pickerColumns) ? reference.pickerColumns : [];
      const parts = [];
      columns.forEach(function (column) {
        if (parts.length >= 2 || !column || shown.indexOf(column) >= 0 || column === reference.targetIdField) { return; }
        const raw = row[column];
        if ((typeof raw === "string" && raw.trim()) || typeof raw === "number") { parts.push(String(raw)); }
      });
      return parts.join(" · ");
    }

    function createReferenceCombobox(field, value, opts) {
      const reference = field.reference || {};
      const withBrowse = !(opts && opts.browse === false);
      const uid = "ref-combo-" + (++refComboboxSeq);
      const noun = referenceConceptNoun(reference);
      const nounOrRecord = noun || NPDevI18n.t("panels.form.recordFallback", "record");
      const comboLabel = NPDevI18n.t("panels.form.comboAria", "{field}, choose {concept}", { field: field.label || field.name, concept: nounOrRecord });

      const wrapper = document.createElement("div");
      wrapper.className = "lookup-control ref-combobox";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      hidden.name = field.name;
      hidden.value = text(value);
      wrapper.appendChild(hidden);

      const input = document.createElement("input");
      input.type = "text";
      input.className = "lookup-display";
      input.setAttribute("role", "combobox");
      input.setAttribute("aria-autocomplete", "list");
      input.setAttribute("aria-haspopup", "listbox");
      input.setAttribute("aria-expanded", "false");
      input.setAttribute("aria-controls", uid + "-list");
      input.setAttribute("aria-label", comboLabel);
      if (field.required) { input.setAttribute("aria-required", "true"); }
      input.setAttribute("autocomplete", "off");
      input.setAttribute("autocapitalize", "off");
      input.setAttribute("enterkeyhint", "search");
      input.spellcheck = false;
      const searchPlaceholder = NPDevI18n.t("panels.form.searchConcept", "Search {concept}…", { concept: noun || NPDevI18n.t("panels.form.recordsFallback", "records") });
      input.placeholder = searchPlaceholder;
      wrapper.appendChild(input);

      let committed = { id: text(value).trim(), label: "" };
      let clearBtn = null;
      let browseBtn = null;
      let browseQuery = "";
      let isOpen = false;
      let typed = false;
      let composing = false;
      let denied = false;
      let locked = false;
      let failed = false;
      let revealOnRender = false;
      let items = [];
      let active = -1;
      let seq = 0;
      let timer = null;
      let recents = null;
      let recentsChecked = false;
      let lastResult = null;

      if (!field.required) {
        clearBtn = button("×", "lookup-clear", function () {
          setValue("", "");
          input.focus();
        });
        const clearLabel = NPDevI18n.t("panels.form.clearSelection", "Clear selection");
        clearBtn.title = clearLabel;
        clearBtn.setAttribute("aria-label", clearLabel);
        clearBtn.hidden = !committed.id;
        wrapper.appendChild(clearBtn);
      }

      if (withBrowse) {
        browseBtn = button(NPDevI18n.t("panels.form.browse", "Browse…"), "lookup-browse", function () {
          closeList();
          // Slice 2: the dialog starts from what was typed (kept by the focusout below, which settles the box before
          // this click runs), and a pick hands the focus back to the combobox.
          const query = browseQuery || currentQuery();
          browseQuery = "";
          openPickerDialog(field, function (id, label) { setValue(id, label); input.focus(); }, browseBtn, query);
        });
        // A pointer press on a button that never takes focus (Safari) settles without a relatedTarget: keep the text first.
        browseBtn.addEventListener("mousedown", function () { browseQuery = currentQuery(); });
        browseBtn.setAttribute("aria-label", NPDevI18n.t("panels.form.browseAria", "Browse {concept}", { concept: nounOrRecord }));
        wrapper.appendChild(browseBtn);
      }

      // The list is always in the DOM (hidden while closed) so aria-controls always resolves.
      const popup = document.createElement("div");
      popup.className = "ref-popup";
      popup.hidden = true;
      const listbox = document.createElement("div");
      listbox.className = "ref-listbox";
      listbox.id = uid + "-list";
      listbox.setAttribute("role", "listbox");
      listbox.setAttribute("aria-label", comboLabel);
      const statusBox = document.createElement("div");
      statusBox.className = "ref-status";
      statusBox.hidden = true;
      popup.appendChild(listbox);
      popup.appendChild(statusBox);
      // Focus stays in the input, and the label this control sits in must not turn a click on the list into a click
      // on the input: both defaults are cancelled for everything inside the list.
      popup.addEventListener("mousedown", function (event) { event.preventDefault(); });
      popup.addEventListener("click", function (event) { event.preventDefault(); });
      wrapper.appendChild(popup);

      const live = document.createElement("div");
      live.className = "ref-live";
      live.setAttribute("role", "status");
      live.setAttribute("aria-live", "polite");
      wrapper.appendChild(live);

      function recentsEnabled() {
        return Boolean(state && state.actorId) && !(Array.isArray(reference.defaultFilterExpression) && reference.defaultFilterExpression.length);
      }

      function recentsStorageKey() {
        return referenceRecentsKey(state.actorId, reference);
      }

      function readRecents() {
        if (recents === null) { recents = referenceRecentsRead(recentsStorageKey()); }
        return recents;
      }

      function rememberRecent(id, label) {
        if (!recentsEnabled() || !id) { return; }
        recents = referenceRecentsAdd(readRecents(), id, label, REF_RECENT_MAX);
        referenceRecentsWrite(recentsStorageKey(), recents);
      }

      // The first time the list opens, each remembered pick is checked once: one that was deleted or is no longer
      // readable disappears, one that was renamed shows its new label.
      function validateRecents() {
        if (recentsChecked || !recentsEnabled()) { return; }
        recentsChecked = true;
        const list = readRecents().slice();
        if (!list.length) { return; }
        Promise.all(list.map(function (entry) {
          return loadReferenceLabel(field, entry.id).then(function (label) {
            const known = state.referenceLabels[referenceCacheKey(reference, entry.id)];
            const gone = known && (known.status === "missing" || known.status === "forbidden");
            return gone ? null : { id: entry.id, label: label || entry.label };
          }, function () { return entry; });
        })).then(function (checked) {
          const kept = checked.filter(Boolean);
          const changed = kept.length !== list.length || kept.some(function (entry, index) { return entry.label !== list[index].label; });
          if (!changed) { return; }
          recents = kept;
          referenceRecentsWrite(recentsStorageKey(), kept);
          if (isOpen && lastResult) { renderResult(lastResult.result, lastResult.query, "none"); }
        });
      }

      function currentQuery() {
        return typed ? input.value.trim() : "";
      }

      // The one place a value is set: hidden id, visible label, then the events the form listens to.
      function setValue(id, label) {
        committed = { id: id, label: label };
        hidden.value = id;
        input.value = label;
        typed = false;
        wrapper.classList.remove("is-unresolved");
        if (clearBtn) { clearBtn.hidden = !id; }
        if (id) { rememberRecent(id, label); }
        hidden.dispatchEvent(new Event("input", { bubbles: true }));
        hidden.dispatchEvent(new Event("change", { bubbles: true }));
      }

      // Leaving the field: uncommitted text goes back to the committed label; an emptied box clears the value.
      function settle() {
        if (!typed) { return; }
        if (input.value.trim() === "" && committed.id) {
          setValue("", "");
        } else {
          input.value = committed.label;
          typed = false;
        }
      }

      function markDenied() {
        if (denied) { return; }
        denied = true;
        input.readOnly = true;
        if (browseBtn) { browseBtn.hidden = true; }
        wrapper.classList.add("is-denied");
      }

      hidden._npdevProxy = input;
      hidden._npdevSetState = function (isDisabled, isReadOnly) {
        const off = Boolean(isDisabled || isReadOnly);
        if (off && !locked) { closeList(); }
        locked = off;
        input.disabled = off;
        input.readOnly = denied;
        if (browseBtn) { browseBtn.disabled = off; }
        if (clearBtn) { clearBtn.disabled = off; }
        wrapper.classList.toggle("is-locked", off);
      };

      function showRefStatus(kind, message, extra) {
        statusBox.textContent = "";
        statusBox.className = "ref-status" + (kind ? " ref-status--" + kind : "");
        statusBox.hidden = !kind;
        if (!kind) { return; }
        const line = document.createElement("span");
        line.className = "ref-status-text";
        line.textContent = message;
        statusBox.appendChild(line);
        if (extra && extra.hint) {
          const hint = document.createElement("span");
          hint.className = "ref-status-hint";
          hint.textContent = extra.hint;
          statusBox.appendChild(hint);
        }
        if (extra && extra.retry) {
          statusBox.appendChild(button(NPDevI18n.t("panels.form.refRetry", "Try again"), "ref-retry", extra.retry));
        }
      }

      function announce(message) {
        live.textContent = message;
      }

      function optionElement(item, index) {
        const option = document.createElement("div");
        option.className = "ref-option";
        option.id = uid + "-opt-" + index;
        option.setAttribute("role", "option");
        option.setAttribute("aria-selected", "false");
        if (committed.id && item.id === committed.id) {
          option.classList.add("is-current");
          option.setAttribute("aria-current", "true");
        }
        const main = document.createElement("span");
        main.className = "ref-option-label";
        main.textContent = item.label;
        option.appendChild(main);
        if (item.sub) {
          const sub = document.createElement("span");
          sub.className = "ref-option-sub";
          sub.textContent = item.sub;
          option.appendChild(sub);
        }
        option.addEventListener("click", function () { pick(item); });
        option.addEventListener("mousemove", function () {
          if (active !== index) { setActive(index, false); }
        });
        return option;
      }

      function groupElement(title) {
        const group = document.createElement("div");
        group.className = "ref-group";
        group.setAttribute("role", "group");
        group.setAttribute("aria-label", title);
        const head = document.createElement("div");
        head.className = "ref-group-label";
        head.setAttribute("aria-hidden", "true");
        head.textContent = title;
        group.appendChild(head);
        return group;
      }

      function renderList(parts) {
        listbox.textContent = "";
        items = [];
        parts.forEach(function (part) {
          if (!part.items.length) { return; }
          const container = part.title ? groupElement(part.title) : listbox;
          part.items.forEach(function (item) {
            container.appendChild(optionElement(item, items.length));
            items.push(item);
          });
          if (container !== listbox) { listbox.appendChild(container); }
        });
        active = -1;
        input.removeAttribute("aria-activedescendant");
      }

      function revealOption(option) {
        const top = option.offsetTop;
        const bottom = top + option.offsetHeight;
        if (top < listbox.scrollTop) {
          listbox.scrollTop = top;
        } else if (bottom > listbox.scrollTop + listbox.clientHeight) {
          listbox.scrollTop = bottom - listbox.clientHeight;
        }
      }

      function setActive(index, reveal) {
        const options = listbox.querySelectorAll(".ref-option");
        active = index;
        Array.prototype.forEach.call(options, function (option, position) {
          const on = position === index;
          option.classList.toggle("is-active", on);
          option.setAttribute("aria-selected", on ? "true" : "false");
        });
        if (index >= 0 && options[index]) {
          input.setAttribute("aria-activedescendant", options[index].id);
          if (reveal) { revealOption(options[index]); }
        } else {
          input.removeAttribute("aria-activedescendant");
        }
      }

      function move(delta, clamp) {
        if (!items.length) { return; }
        let next;
        if (active < 0) {
          next = delta > 0 ? 0 : items.length - 1;
        } else if (clamp) {
          next = Math.max(0, Math.min(items.length - 1, active + delta));
        } else {
          next = (active + delta + items.length) % items.length;
        }
        setActive(next, true);
      }

      function recentItem(entry) {
        return { id: entry.id, label: entry.label, sub: "", row: null };
      }

      function rowItem(row) {
        const isViaRef = reference.via && reference.via !== "" && reference.anchorField && reference.anchorField !== reference.targetIdField;
        const id = isViaRef ? text(row[reference.anchorField]) : text(row[reference.targetIdField]);
        return { id: id, label: lookupLabel(reference, row), sub: referenceOptionDetail(reference, row), row: row };
      }

      function keepInView() {
        if (window.getComputedStyle(popup).position !== "absolute" && popup.scrollIntoView) {
          popup.scrollIntoView({ block: "nearest" });
        }
      }

      function renderResult(result, query, highlight) {
        lastResult = { result: result, query: query };
        listbox.removeAttribute("aria-busy");
        const rowItems = result.rows.map(rowItem);
        const recentItems = (!query && recentsEnabled()) ? readRecents().map(recentItem) : [];
        const titled = recentItems.length > 0;
        renderList([
          { title: titled ? NPDevI18n.t("panels.form.refRecent", "Recent") : "", items: recentItems },
          { title: titled ? NPDevI18n.t("panels.form.refAll", "All choices") : "", items: rowItems }
        ]);
        let message = "";
        if (!rowItems.length && !recentItems.length) {
          if (query) {
            message = NPDevI18n.t("panels.form.noMatches", "No matches for “{query}”.", { query: query });
            showRefStatus("empty", message, withBrowse ? { hint: NPDevI18n.t("panels.form.refTryBrowse", "Try fewer letters, or browse the full list.") } : null);
          } else {
            message = NPDevI18n.t("panels.form.refEmpty", "Nothing to choose from yet.");
            showRefStatus("empty", message);
          }
        } else if (result.total > rowItems.length) {
          showRefStatus("more", NPDevI18n.t("panels.form.refMore", "Showing {shown} of {total}. Keep typing to narrow down.", { shown: rowItems.length, total: result.total.toLocaleString() }));
        } else {
          showRefStatus("", "");
        }
        if (!message) {
          message = items.length === 1
            ? NPDevI18n.t("panels.form.refCountOne", "1 result")
            : NPDevI18n.t("panels.form.refCountMany", "{count} results", { count: items.length });
        }
        announce(message);
        let index = -1;
        if (items.length) {
          if (highlight === "first") {
            index = 0;
          } else if (highlight === "selected" || highlight === "selectedOrFirst") {
            index = committed.id ? items.findIndex(function (item) { return item.id === committed.id; }) : -1;
            if (index < 0 && highlight === "selectedOrFirst") { index = 0; }
          }
        }
        setActive(index, true);
        if (revealOnRender) {
          revealOnRender = false;
          keepInView();
        }
      }

      function renderFailure(error) {
        listbox.removeAttribute("aria-busy");
        renderList([]);
        if (error && error.status === 403) {
          markDenied();
          const message = NPDevI18n.t("panels.form.refNoAccess", "You don't have access to the list of {concept}.", { concept: nounOrRecord });
          showRefStatus("denied", message);
          announce(message);
          return;
        }
        failed = true;
        const message = error && error.message ? error.message : "";
        showRefStatus("error", message, { retry: function () { refresh(currentQuery(), "first"); } });
        announce(message);
      }

      // One search, shared with the Browse dialog (loadReferenceChoices): pushed down first, with its fallbacks.
      async function loadChoices(query) {
        if (!reference.endpointBase || !reference.targetIdField) {
          throw new Error(NPDevI18n.t("panels.form.referenceIncomplete", "Reference metadata is incomplete."));
        }
        return loadReferenceChoices(reference, query, whereExpression(reference.defaultFilterExpression, input), REF_PAGE_SIZE);
      }

      async function refresh(query, highlight) {
        const mine = ++seq;
        if (denied) {
          renderFailure({ status: 403 });
          return;
        }
        failed = false;
        listbox.setAttribute("aria-busy", "true");
        if (!listbox.firstChild) {
          const early = (!query && recentsEnabled()) ? readRecents().map(recentItem) : [];
          if (early.length) {
            renderList([{ title: NPDevI18n.t("panels.form.refRecent", "Recent"), items: early }]);
          }
          showRefStatus("loading", NPDevI18n.t("panels.form.refLoading", "Loading…"));
        } else {
          showRefStatus("loading", NPDevI18n.t("panels.form.refSearching", "Searching…"));
        }
        let result;
        try {
          result = await loadChoices(query);
        } catch (error) {
          if (mine === seq) { renderFailure(error); }
          return;
        }
        if (mine !== seq) { return; }
        renderResult(result, query, highlight);
      }

      function expand() {
        if (isOpen) { return; }
        isOpen = true;
        popup.classList.remove("ref-popup--up");
        if (window.getComputedStyle(popup).position === "absolute") {
          const rect = input.getBoundingClientRect();
          const below = window.innerHeight - rect.bottom;
          popup.classList.toggle("ref-popup--up", below < 220 && rect.top > below);
        }
        popup.hidden = false;
        revealOnRender = true;
        input.setAttribute("aria-expanded", "true");
        wrapper.classList.add("is-open");
      }

      function openList(highlight) {
        if (locked) { return; }
        expand();
        validateRecents();
        refresh(currentQuery(), highlight);
      }

      function closeList() {
        if (!isOpen) { return; }
        isOpen = false;
        clearTimeout(timer);
        seq++;
        popup.hidden = true;
        listbox.removeAttribute("aria-busy");
        input.setAttribute("aria-expanded", "false");
        input.removeAttribute("aria-activedescendant");
        wrapper.classList.remove("is-open");
        active = -1;
        announce("");
      }

      function pick(item) {
        if (item.row) {
          state.referenceLabels[referenceCacheKey(reference, item.id)] = { status: "resolved", label: item.label, row: item.row };
        }
        setValue(item.id, item.label);
        closeList();
      }

      function scheduleSearch() {
        clearTimeout(timer);
        timer = setTimeout(function () {
          if (composing) { return; }
          refresh(currentQuery(), "first");
        }, REF_DEBOUNCE_MS);
      }

      input.addEventListener("input", function () {
        typed = true;
        browseQuery = "";
        expand();
        scheduleSearch();
      });
      input.addEventListener("compositionstart", function () { composing = true; });
      input.addEventListener("compositionend", function () {
        composing = false;
        scheduleSearch();
      });
      input.addEventListener("click", function () {
        if (!isOpen) {
          openList("selected");
        }
        if (!typed && input.value && !input.readOnly) { input.select(); }
      });
      input.addEventListener("keydown", function (event) {
        if (event.isComposing) { return; }
        switch (event.key) {
          case "ArrowDown":
            event.preventDefault();
            if (!isOpen) {
              openList(event.altKey ? "none" : "selectedOrFirst");
            } else if (failed) {
              refresh(currentQuery(), "first");
            } else {
              move(1, false);
            }
            break;
          case "ArrowUp":
            event.preventDefault();
            if (isOpen) { move(-1, false); }
            break;
          case "PageDown":
            if (isOpen) { event.preventDefault(); move(5, true); }
            break;
          case "PageUp":
            if (isOpen) { event.preventDefault(); move(-5, true); }
            break;
          case "Enter":
            if (isOpen) {
              event.preventDefault();
              if (active >= 0 && items[active]) {
                pick(items[active]);
              } else if (failed) {
                refresh(currentQuery(), "first");
              }
            }
            break;
          case "Escape":
            if (isOpen) {
              closeList();
              event.preventDefault();
              event.stopPropagation();
            } else if (typed) {
              input.value = committed.label;
              typed = false;
              event.preventDefault();
              event.stopPropagation();
            }
            break;
          case "Tab":
            if (typed) { browseQuery = currentQuery(); } // for Browse, if that is where Tab lands (see focusout)
            closeList();
            settle();
            break;
          default:
            break;
        }
      });
      wrapper.addEventListener("focusout", function (event) {
        const next = event.relatedTarget;
        if (next && wrapper.contains(next) && next === input) { return; }
        // Tab passes the × button on its way to Browse: the typed text is kept while the focus stays in the field
        // (settle() below puts the committed label back), and dropped once the focus leaves it.
        if (next && wrapper.contains(next)) {
          if (typed) { browseQuery = currentQuery(); }
        } else if (next) {
          browseQuery = "";
        }
        closeList();
        settle();
      });

      // An existing value shows its label: from the cache at once, otherwise after the label lookup. Until then the
      // box reads as loading, and a value the lookup cannot name keeps the raw id (muted) rather than hiding it.
      const rawId = committed.id;
      if (rawId) {
        const key = referenceCacheKey(reference, rawId);
        const cached = state.referenceLabels[key];
        if (cached && cached.label && cached.status !== "pending") {
          committed.label = cached.label;
          input.value = cached.label;
          wrapper.classList.toggle("is-unresolved", cached.status !== "resolved");
        } else {
          input.placeholder = NPDevI18n.t("panels.form.refLoading", "Loading…");
          wrapper.classList.add("is-resolving");
          loadReferenceLabel(field, rawId).then(function (label) {
            const entry = state.referenceLabels[key];
            const shown = label || rawId;
            wrapper.classList.remove("is-resolving");
            input.placeholder = searchPlaceholder;
            if (committed.id !== rawId) { return; }
            committed.label = shown;
            if (!typed) { input.value = shown; }
            wrapper.classList.toggle("is-unresolved", Boolean(entry) && entry.status !== "resolved");
          });
        }
      }

      return wrapper;
    }

    function createLookupInput(field, value) {
      return createReferenceCombobox(field, value, { browse: true });
    }


    // LIFT-UPLOAD-P4: a `file`-typed field. Mirrors createLookupInput's hidden-input-plus-display
    // skeleton -- the "true" submitted value is a FileHandle JSON blob (not user-typed), held in a
    // hidden input, with a status label + optional download link rendered around it. Picking a new
    // file immediately uploads it (multipart, outside the record's own JSON save request) and only
    // updates the hidden input on success; the record's own create/update POST still carries just
    // the returned handle, never raw bytes.
    // Wave 2 (NPDEV_FEATURE_PLAN_2026-09-24.md): field.widget="slider" for an int/integer/long/decimal
    // field -- a native <input type=range> IS a real named form control with its own .value, so no
    // hidden-input wrapper is needed (unlike rating/richtext below, which have no native HTML element).
    // Range bounds come from field.min/field.max (Wave 2 threaded these onto the manifest for the
    // first time -- see BusinessUiEmitter); absent either, the plan's documented default is 0-100.
    function createSliderInput(field, value) {
      const wrapper = document.createElement("div");
      wrapper.className = "slider-control";
      const input = document.createElement("input");
      input.type = "range";
      input.name = field.name;
      const min = (field.min !== undefined && field.min !== null) ? field.min : 0;
      const max = (field.max !== undefined && field.max !== null) ? field.max : 100;
      input.min = String(min);
      input.max = String(max);
      input.step = (field.type === "integer" || field.type === "long") ? "1" : "any";
      input.value = (value === null || value === undefined || value === "") ? String(min) : String(value);
      const label = document.createElement("span");
      label.className = "slider-control-value";
      label.textContent = input.value;
      input.addEventListener("input", function () {
        label.textContent = input.value;
      });
      wrapper.appendChild(input);
      wrapper.appendChild(label);
      return wrapper;
    }


    // field.widget="rating" for an int/integer field: no native star-rating element exists, so (like
    // createFileInput below) a hidden input carries the real named value and a row of clickable star
    // buttons drives it. Star count is field.max if declared and in [1,10], else 5 (the plan's default).
    function createRatingInput(field, value) {
      const wrapper = document.createElement("div");
      wrapper.className = "rating-control";
      const hidden = document.createElement("input");
      hidden.type = "hidden";
      hidden.name = field.name;
      hidden.value = (value === null || value === undefined) ? "" : String(value);
      wrapper.appendChild(hidden);
      const maxStars = (field.max !== undefined && field.max !== null && field.max >= 1 && field.max <= 10)
        ? Math.round(field.max) : 5;
      const stars = [];
      function refresh() {
        const current = parseInt(hidden.value, 10) || 0;
        stars.forEach(function (star, i) {
          const filled = i < current;
          star.textContent = filled ? "★" : "☆";
          star.classList.toggle("rating-star-filled", filled);
        });
      }
      for (let i = 0; i < maxStars; i++) {
        const star = document.createElement("button");
        star.type = "button";
        star.className = "rating-star";
        star.setAttribute("aria-label", NPDevI18n.t("panels.form.rateStar", "Rate {value} of {max}", { value: i + 1, max: maxStars }));
        star.addEventListener("click", function () {
          // Clicking the currently-set star clears the rating back to unset, same as most rating
          // widgets -- otherwise a required field could never be un-rated once clicked.
          hidden.value = (parseInt(hidden.value, 10) === i + 1) ? "" : String(i + 1);
          refresh();
        });
        stars.push(star);
        wrapper.appendChild(star);
      }
      refresh();
      return wrapper;
    }


    // field.widget="richtext" for a string field: a minimal contenteditable with bold/italic/list,
    // sanitized on every change AND once more on blur (a paste can carry markup the input listener
    // hasn't run for yet) so nothing but the whitelist below ever reaches the hidden input that
    // actually gets submitted -- see sanitizeRichText's own docstring for the whitelist and why it
    // parses real DOM instead of a regex.
    function createRichTextInput(field, value) {
      const wrapper = document.createElement("div");
      wrapper.className = "richtext-control";
      const toolbar = document.createElement("div");
      toolbar.className = "richtext-control-toolbar";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      hidden.name = field.name;

      const editor = document.createElement("div");
      editor.className = "richtext-control-editor";
      editor.contentEditable = "true";
      const initialHtml = sanitizeRichText(value === null || value === undefined ? "" : String(value));
      editor.innerHTML = initialHtml;
      hidden.value = initialHtml;

      function makeToolButton(label, command, title) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "richtext-control-tool";
        btn.textContent = label;
        btn.title = title;
        // Without this, clicking the button steals focus from the editor FIRST, so execCommand runs
        // with no selection inside it.
        btn.addEventListener("mousedown", function (e) { e.preventDefault(); });
        btn.addEventListener("click", function () {
          document.execCommand(command, false, null);
          syncHidden();
        });
        return btn;
      }
      toolbar.appendChild(makeToolButton(NPDevI18n.t("panels.form.boldLabel", "B"), "bold", NPDevI18n.t("panels.form.boldTitle", "Bold")));
      toolbar.appendChild(makeToolButton("I", "italic", NPDevI18n.t("panels.form.italicTitle", "Italic")));
      toolbar.appendChild(makeToolButton(NPDevI18n.t("panels.form.listLabel", "• List"), "insertUnorderedList", NPDevI18n.t("panels.form.listTitle", "Bulleted list")));

      function syncHidden() {
        hidden.value = sanitizeRichText(editor.innerHTML);
      }
      editor.addEventListener("input", syncHidden);
      editor.addEventListener("blur", function () {
        const cleaned = sanitizeRichText(editor.innerHTML);
        if (cleaned !== editor.innerHTML) {
          editor.innerHTML = cleaned;
        }
        hidden.value = cleaned;
      });

      wrapper.appendChild(toolbar);
      wrapper.appendChild(editor);
      wrapper.appendChild(hidden);
      return wrapper;
    }


    // field.widget="uuid": read-only monospace display + copy-to-clipboard, and (Wave 2) the DEFAULT
    // widget for a uuid-typed field. Still a real named input (readOnly, not disabled, so its .value
    // keeps round-tripping through submitForm's generic form.elements[field.name] read) -- only the
    // copy button is extra chrome around it.
    function createUuidInput(field, value) {
      const wrapper = document.createElement("div");
      wrapper.className = "uuid-control";
      const input = document.createElement("input");
      input.type = "text";
      input.name = field.name;
      input.value = value === null || value === undefined ? "" : String(value);
      input.readOnly = true;
      input.className = "uuid-control-input";
      wrapper.appendChild(input);
      const copyButton = document.createElement("button");
      copyButton.type = "button";
      copyButton.className = "uuid-control-copy";
      copyButton.textContent = NPDevI18n.t("panels.form.copy", "Copy");
      copyButton.addEventListener("click", function () {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(input.value);
          const original = copyButton.textContent;
          copyButton.textContent = NPDevI18n.t("panels.form.copied", "Copied");
          setTimeout(function () { copyButton.textContent = original; }, 1200);
        }
      });
      wrapper.appendChild(copyButton);
      return wrapper;
    }


    // field.widget="password": the <input type=password> itself is built by createInput's generic
    // dispatch (same value path as any other text-like field) -- this just adds a show/hide toggle
    // around it. Wrapping is safe: form.elements[field.name] finds a named control anywhere in the
    // form regardless of nesting, the same reason createFileInput/createRatingInput's wrappers work.
    function wrapPasswordInput(input) {
      const wrapper = document.createElement("div");
      wrapper.className = "password-control";
      input.className = "password-control-input";
      wrapper.appendChild(input);
      const toggle = document.createElement("button");
      toggle.type = "button";
      toggle.className = "password-control-toggle";
      toggle.textContent = NPDevI18n.t("panels.form.show", "Show");
      toggle.addEventListener("click", function () {
        const showing = input.type === "text";
        input.type = showing ? "password" : "text";
        toggle.textContent = showing ? NPDevI18n.t("panels.form.show", "Show") : NPDevI18n.t("panels.form.hide", "Hide");
      });
      wrapper.appendChild(toggle);
      return wrapper;
    }


    // field.widget="currency": a decimal field rendered as a plain number input (decimal stays a raw
    // string through submitForm -- see its own numericTypes comment -- so no special submit handling
    // is needed here) with a currency-symbol affix read from field.currency (BusinessUiEmitter emits
    // it from the field's declared ui.currency, Wave 2).
    function wrapCurrencyInput(input, field) {
      const wrapper = document.createElement("div");
      wrapper.className = "currency-control";
      const symbol = document.createElement("span");
      symbol.className = "currency-control-symbol";
      symbol.textContent = field.currency || "";
      input.className = "currency-control-input";
      wrapper.appendChild(symbol);
      wrapper.appendChild(input);
      return wrapper;
    }


    // Whitelist-based HTML sanitizer for field.widget="richtext". DOMParser reads the markup into an INERT document
    // (nothing in it runs or loads), and the answer is a NEW tree built from what was read: only the tags below are
    // created, with no attribute, plus text. No element of the input is moved or reused, so the walk cannot miss one.
    // Any other element (a link included) is unwrapped, so its text survives, except RICHTEXT_DROPPED_TAGS, which go
    // with their content. Never assign the raw value to innerHTML, not even on a detached element of this document:
    // <img onerror> runs there. Used on every editor change and when a stored value is first shown, so a value written
    // some other way (the API) is cleaned on read.
    const RICHTEXT_ALLOWED_TAGS = new Set(["B", "STRONG", "I", "EM", "UL", "OL", "LI", "BR", "P"]);
    const RICHTEXT_DROPPED_TAGS = new Set(["SCRIPT", "STYLE", "IFRAME", "TEMPLATE"]);

    function sanitizeRichText(html) {
      const inert = new DOMParser().parseFromString(String(html || ""), "text/html");
      const out = document.createElement("div");
      (function copy(from, to) {
        // Array.prototype.forEach: a <form> can shadow its own childNodes with a named input (DOM clobbering).
        Array.prototype.forEach.call(from.childNodes || [], function (child) {
          if (child.nodeType === Node.TEXT_NODE) {
            to.appendChild(document.createTextNode(child.nodeValue));
            return;
          }
          if (child.nodeType !== Node.ELEMENT_NODE) {
            return;
          }
          const tag = String(child.tagName).toUpperCase();
          if (RICHTEXT_DROPPED_TAGS.has(tag)) {
            return;
          }
          if (!RICHTEXT_ALLOWED_TAGS.has(tag)) {
            copy(child, to);
            return;
          }
          const kept = document.createElement(tag.toLowerCase());
          to.appendChild(kept);
          copy(child, kept);
        });
      })(inert.body, out);
      return out.innerHTML;
    }


    // A10: one visible face for the file chooser. The native input stays (role, keyboard, focus) but is
    // transparent and laid over a styled face, so the browser's own "Choose File / No file chosen" (in
    // the BROWSER's language, beside our own status) never shows. Not a nested <label>: the control
    // already sits inside the field's <label>.
    let fileInputSeq = 0;

    function createFileInput(field, value) {
      const wrapper = document.createElement("div");
      wrapper.className = "file-control";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      hidden.name = field.name;
      hidden.value = value && typeof value === "object" ? JSON.stringify(value) : "";
      wrapper.appendChild(hidden);

      const status = document.createElement("span");
      status.className = "file-control-status";
      status.textContent = value && value.originalName ? value.originalName : NPDevI18n.t("panels.form.noFile", "(no file)");
      wrapper.appendChild(status);

      const downloadLink = document.createElement("a");
      downloadLink.className = "file-control-download";
      downloadLink.target = "_blank";
      downloadLink.rel = "noopener";
      downloadLink.style.display = "none";
      downloadLink.textContent = NPDevI18n.t("panels.form.download", "Download");
      wrapper.appendChild(downloadLink);

      const preview = document.createElement("img");
      preview.className = "file-image file-control-preview";
      preview.alt = field.label || field.name;
      preview.style.display = "none";
      if (isImageField(field) || isImageFileValue(field, value)) {
        wrapper.insertBefore(preview, wrapper.firstChild);
      }

      function refreshDownloadLink(handle) {
        if (handle && handle.key) {
          downloadLink.href = fileHandleUrl(handle);
          downloadLink.style.display = "";
          if (isImageFileValue(field, handle)) {
            if (!preview.parentNode) { wrapper.insertBefore(preview, wrapper.firstChild); }
            preview.src = downloadLink.href;
            preview.style.display = "";
          }
        } else {
          downloadLink.style.display = "none";
          preview.style.display = "none";
        }
      }
      refreshDownloadLink(value);

      const chooseText = NPDevI18n.t("panels.form.chooseFile", "Choose file");
      const replaceText = NPDevI18n.t("panels.form.replaceFile", "Replace file");
      const face = document.createElement("span");
      face.className = "file-picker-button";
      face.setAttribute("aria-hidden", "true");
      face.textContent = value && value.originalName ? replaceText : chooseText;

      const picker = document.createElement("input");
      picker.type = "file";
      if (field.fileContentTypes && field.fileContentTypes.length) {
        picker.accept = field.fileContentTypes.join(",");
      }
      // views/mobile.js: a large photo is made smaller before upload; on a phone a photo field also offers the camera
      const mobile = window.npdevMobile;
      async function upload(source) {
        const chosen = source.files && source.files[0];
        if (!chosen) { return; }
        status.textContent = NPDevI18n.t("panels.form.uploading", "Uploading…");
        try {
          const sent = mobile ? await mobile.shrinkImage(chosen, { maxBytes: field.fileMaxSizeBytes, contentTypes: field.fileContentTypes }) : chosen;
          const formData = new FormData();
          formData.append("file", sent, sent.name || chosen.name);
          const uploadHeaders = headers();
          delete uploadHeaders["Content-Type"]; // let the browser set the multipart boundary
          const response = await fetch(
            "/api/files/" + encodeURIComponent(field.concept || "") + "/" + encodeURIComponent(field.name),
            { method: "POST", headers: uploadHeaders, body: formData }
          );
          if (!response.ok) {
            const errorText = await response.text();
            throw new Error(errorText || NPDevI18n.t("panels.form.uploadFailed", "Upload failed: {status}", { status: response.status }));
          }
          const savedHandle = await response.json();
          hidden.value = JSON.stringify(savedHandle);
          status.textContent = savedHandle.originalName || chosen.name;
          face.textContent = replaceText;
          refreshDownloadLink(savedHandle);
        } catch (error) {
          status.textContent = NPDevI18n.t("panels.form.uploadFailedShort", "Upload failed");
          setStatus(error.message, true);
        }
      }
      picker.onchange = function () { return upload(picker); };
      fileInputSeq += 1;
      status.id = "file-status-" + fileInputSeq;
      status.setAttribute("aria-live", "polite");
      picker.className = "file-picker-input";
      picker.title = chooseText; // replaces the browser-locale native tooltip
      picker.setAttribute("aria-describedby", status.id);
      const box = document.createElement("div");
      box.className = "file-picker";
      box.appendChild(picker);
      box.appendChild(face);
      wrapper.insertBefore(box, status); // order: [preview][button][status][download]

      if (mobile && mobile.isTouch() && mobile.isPhotoField(field.name, field.fileContentTypes)) {
        const camera = document.createElement("input");
        camera.type = "file";
        camera.accept = "image/*";
        camera.setAttribute("capture", "environment");
        camera.hidden = true;
        camera.onchange = function () { return upload(camera); };
        const shoot = document.createElement("button");
        shoot.type = "button";
        shoot.className = "file-picker-button";
        shoot.style.pointerEvents = "auto"; // the class is the face drawn under the transparent native input, which takes no taps
        shoot.style.cursor = "pointer";
        shoot.textContent = NPDevI18n.t("panels.form.takePhoto", "Take photo");
        shoot.onclick = function () { camera.click(); };
        wrapper.insertBefore(shoot, status);
        wrapper.appendChild(camera);
      }

      return wrapper;
    }


    // F11 (REG-372 in the UI): a single reference declared referenceSemantics.linkWithoutRead lets a writer link a row
    // it cannot read; the server checks the id exists when the record is saved. Two cases:
    //   "refused" -- /api/me/permissions said list:false for the target (never guessed): a list or a search would be
    //                refused, so the field IS the "paste the id" box;
    //   "offer"   -- the list is allowed but row-level read rules (conceptAccess.read) may leave it empty for this
    //                person, so the normal picker stays and a "Paste an id instead" button switches to the box.
    function linksWithoutRead(field) {
      const reference = field.reference;
      if (!reference || !reference.linkWithoutRead || reference.multiple) { return false; }
      const known = state.permissions && state.permissions.concepts && state.permissions.concepts[reference.targetConcept];
      return known && known.list === false ? "refused" : "offer";
    }

    function withPasteIdOption(field, value, recordId) {
      const plain = Object.assign({}, field, { reference: Object.assign({}, field.reference, { linkWithoutRead: false }) });
      const wrapper = document.createElement("div");
      wrapper.className = "reference-link-choice";
      let control = createInput(plain, value, recordId);
      wrapper.appendChild(control);
      const toggle = document.createElement("button");
      toggle.type = "button";
      toggle.className = "link-button reference-paste-id-toggle";
      toggle.textContent = NPDevI18n.t("panels.form.linkByIdToggle", "Paste an id instead");
      toggle.addEventListener("click", function () {
        const current = control.querySelector ? control.querySelector("input[type=\"hidden\"][name=\"" + field.name + "\"]") : null;
        const box = createLinkByIdInput(field, current ? current.value : value);
        wrapper.replaceChild(box, control);
        control = box;
        toggle.remove();
        const input = box.querySelector("input");
        if (input) { input.focus(); }
      });
      wrapper.appendChild(toggle);
      return wrapper;
    }

    function createLinkByIdInput(field, value) {
      const reference = field.reference || {};
      const wrapper = document.createElement("div");
      wrapper.className = "reference-link-by-id";
      const input = document.createElement("input");
      input.type = "text";
      input.name = field.name;
      input.value = text(value);
      input.autocomplete = "off";
      input.spellcheck = false;
      input.className = "reference-link-by-id-input";
      const concept = humanize(reference.targetConcept || NPDevI18n.t("panels.form.recordFallback", "record"));
      input.placeholder = NPDevI18n.t("panels.form.linkByIdPlaceholder", "Paste the {concept} id", { concept: concept });
      const hint = document.createElement("p");
      hint.className = "reference-options-truncated hint";
      hint.id = "link-by-id-hint-" + field.name;
      hint.textContent = NPDevI18n.t("panels.form.linkByIdHint",
        "You can link a {concept} without seeing the list: paste its id, given to you by someone who can see it.", { concept: concept });
      input.setAttribute("aria-describedby", hint.id);
      wrapper.appendChild(input);
      wrapper.appendChild(hint);
      return wrapper;
    }

    // A reference list that stopped at fetchReferenceOptionRows' cap says so under the list (one note per control,
    // replaced on reload), so a missing option is never a silent truncation.
    function showReferenceOptionsTruncated(container, result) {
      const old = container.querySelector(":scope > .reference-options-truncated");
      if (old) { old.remove(); }
      if (!result || !result.truncated) { return; }
      const note = document.createElement("p");
      note.className = "reference-options-truncated hint";
      note.textContent = referenceOptionsTruncatedText(result);
      container.appendChild(note);
    }


    // field.widget="select" alternative to the lookup picker dialog for a single (N:1/1:1)
    // reference field: a plain <select> populated from the same reference.endpointBase rows,
    // labelled via the same lookupLabel() the picker uses. Falls back to an empty placeholder
    // option while rows are loading, and re-applies the current value once they arrive (the
    // initial value may resolve before the fetch completes).
    function createReferenceSelectInput(field, value) {
      const reference = field.reference || {};
      const select = document.createElement("select");
      select.name = field.name;
      const placeholder = document.createElement("option");
      placeholder.value = "";
      placeholder.textContent = NPDevI18n.t("panels.form.selectPlaceholder", "— select {concept} —", { concept: humanize(reference.targetConcept || NPDevI18n.t("panels.form.recordFallback", "record")) });
      select.appendChild(placeholder);
      const currentValue = text(value);
      select.value = "";

      async function loadOptions() {
        if (!reference.endpointBase || !reference.targetIdField) {
          return;
        }
        try {
          const result = await fetchReferenceOptionRows(reference, true);
          const rows = result.rows;
          await labelRows(reference, rows); // REG-336: a satellite is labelled by the record it extends
          rows.forEach(function (row) {
            const isViaRef = reference.via && reference.via !== "" && reference.anchorField && reference.anchorField !== reference.targetIdField;
            const id = isViaRef ? text(row[reference.anchorField]) : text(row[reference.targetIdField]);
            const option = document.createElement("option");
            option.value = id;
            option.textContent = lookupLabel(reference, row);
            select.appendChild(option);
            state.referenceLabels[referenceCacheKey(reference, id)] = { status: "resolved", label: option.textContent, row: row };
          });
          if (result.truncated) {
            // Never cut the list in silence: a disabled last option says how many were left out.
            const more = document.createElement("option");
            more.disabled = true;
            more.value = "";
            more.className = "reference-options-truncated";
            more.textContent = referenceOptionsTruncatedText(result);
            select.appendChild(more);
          }
          if (currentValue) {
            select.value = currentValue;
          }
        } catch (error) {
          setStatus(error.message, true);
        }
      }

      loadOptions();
      return select;
    }


    // field.widget="autocomplete": a single reference with a large candidate set. It is the reference combobox
    // (createReferenceCombobox) without the Browse button: same hidden id, same list, same keyboard.
    function createAutocompleteInput(field, value) {
      return createReferenceCombobox(field, value, { browse: false });
    }


    // field.widget="multiselect" for a many-to-many bond field: a real checkbox list, not a native
    // <select multiple> (easier to style/test, and avoids ctrl-click discoverability issues). The
    // field has no scalar value on the record itself (it's not an entity property -- it's rows in a
    // junction table reached via reference.bondEndpointBase/bondFieldName), so on edit this loads the
    // CURRENT members from that bond endpoint rather than reading record[field.name]. Selection state
    // round-trips through a hidden input's JSON-array value, same pattern as the nested array/object
    // editors, so submitForm's existing per-field control read still finds something at
    // form.elements[field.name] -- but submitForm itself must skip this field's value from the regular
    // create/update payload (the backend entity doesn't have this property either) and instead PUT the
    // selected anchors to the bond endpoint once the parent record's id is known.
    function createMultiSelectInput(field, recordId) {
      const reference = field.reference || {};
      const wrapper = document.createElement("div");
      wrapper.className = "multiselect-control";
      wrapper.dataset.bondField = "true";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      hidden.name = field.name;
      hidden.value = "[]";
      wrapper.appendChild(hidden);

      const list = document.createElement("div");
      list.className = "multiselect-list";
      wrapper.appendChild(list);

      let selected = [];

      function syncHidden() {
        hidden.value = JSON.stringify(selected);
      }

      async function loadOptionsAndCurrent() {
        window.NPDevShell.renderLoading(list);
        if (!reference.endpointBase || !reference.anchorField) {
          window.NPDevShell.renderError(list, { message: NPDevI18n.t("panels.form.referenceIncomplete", "Reference metadata is incomplete.") });
          return;
        }
        let rows;
        let truncatedResult = null;
        try {
          const result = await fetchReferenceOptionRows(reference, true);
          rows = result.rows;
          truncatedResult = result.truncated ? result : null;
          await labelRows(reference, rows);
        } catch (error) {
          // B12: the shared read-failure state with Try again (403 = no retry, never the raw "HTTP n" text).
          renderReadFailure(list, error, { retry: loadOptionsAndCurrent });
          return;
        }
        if (recordId && reference.bondEndpointBase && reference.bondFieldName) {
          try {
            const current = await fetchJson(
              reference.bondEndpointBase + "/" + encodeURIComponent(recordId) + "/" + reference.bondFieldName,
              { method: "GET", headers: headers() }
            );
            selected = (Array.isArray(current) ? current : []).map(function (v) { return text(v); });
          } catch (error) {
            selected = [];
          }
        }
        syncHidden();
        list.innerHTML = "";
        showReferenceOptionsTruncated(wrapper, truncatedResult || { truncated: false });
        if (rows.length === 0) {
          window.NPDevShell.renderEmpty(list, { message: NPDevI18n.t("panels.form.noCandidates", "No candidates available to link.") });
          return;
        }
        rows.forEach(function (row) {
          const anchorValue = text(row[reference.anchorField]);
          const item = document.createElement("label");
          item.className = "multiselect-item";
          const checkbox = document.createElement("input");
          checkbox.type = "checkbox";
          checkbox.value = anchorValue;
          checkbox.checked = selected.indexOf(anchorValue) !== -1;
          checkbox.addEventListener("change", function () {
            if (checkbox.checked) {
              if (selected.indexOf(anchorValue) === -1) { selected.push(anchorValue); }
            } else {
              selected = selected.filter(function (v) { return v !== anchorValue; });
            }
            syncHidden();
          });
          item.appendChild(checkbox);
          const labelSpan = document.createElement("span");
          labelSpan.textContent = lookupLabel(reference, row);
          item.appendChild(labelSpan);
          list.appendChild(item);
        });
      }

      loadOptionsAndCurrent();
      return wrapper;
    }


    // field.widget="multiselect" on a plain array field whose itemsSchema is a closed enum (a
    // fixed, declared value set) -- a lighter-weight checkbox list than the generic nested array
    // table editor (createArrayTableInput), for the common "pick some values from a fixed set" case.
    // Unlike the many-to-many bond multiselect (createMultiSelectInput) this IS a real property on
    // the entity: its hidden JSON-array value round-trips through the normal create/update payload,
    // not a separate bond endpoint.
    function createArrayEnumMultiselectInput(field, values) {
      const wrapper = document.createElement("div");
      wrapper.className = "multiselect-control";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      hidden.name = field.name;

      let selected = (Array.isArray(values) ? values : []).map(function (v) { return text(v); });
      hidden.value = JSON.stringify(selected);
      wrapper.appendChild(hidden);

      const list = document.createElement("div");
      list.className = "multiselect-list";
      wrapper.appendChild(list);

      const options = (field.itemsSchema && Array.isArray(field.itemsSchema.enumValues)) ? field.itemsSchema.enumValues : [];
      options.forEach(function (option) {
        const optionValue = text(option);
        const item = document.createElement("label");
        item.className = "multiselect-item";
        const checkbox = document.createElement("input");
        checkbox.type = "checkbox";
        checkbox.value = optionValue;
        checkbox.checked = selected.indexOf(optionValue) !== -1;
        checkbox.addEventListener("change", function () {
          if (checkbox.checked) {
            if (selected.indexOf(optionValue) === -1) { selected.push(optionValue); }
          } else {
            selected = selected.filter(function (v) { return v !== optionValue; });
          }
          hidden.value = JSON.stringify(selected);
        });
        item.appendChild(checkbox);
        const labelSpan = document.createElement("span");
        labelSpan.textContent = humanize(optionValue);
        item.appendChild(labelSpan);
        list.appendChild(item);
      });

      return wrapper;
    }


    // field.widget="autocomplete" on an enum field: a client-side type-to-filter dropdown over the
    // field's own (already fully known) enum option list. Unlike the reference-field autocomplete
    // (createAutocompleteInput) there is no server round-trip -- the whole option set is filtered
    // in the browser as the user types. Reuses the same autocomplete-* CSS classes and suggestion
    // markup as the reference version.
    function createEnumAutocompleteInput(field, value) {
      const wrapper = document.createElement("div");
      wrapper.className = "autocomplete-control";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      hidden.name = field.name;
      hidden.value = text(value);
      wrapper.appendChild(hidden);

      const search = document.createElement("input");
      search.type = "text";
      search.className = "autocomplete-search";
      search.placeholder = NPDevI18n.t("panels.form.searchOptions", "Search options…");
      search.autocomplete = "off";
      wrapper.appendChild(search);

      const suggestions = document.createElement("div");
      suggestions.className = "autocomplete-suggestions";
      suggestions.style.display = "none";
      wrapper.appendChild(suggestions);

      const options = Array.isArray(field.enumOptions) && field.enumOptions.length
        ? field.enumOptions
        : (field.enumValues || []).map(function (option) { return { value: option, label: option, deprecated: false }; });

      if (!field.required) {
        const clearBtn = button("×", "lookup-clear", function () {
          hidden.value = "";
          search.value = "";
        });
        clearBtn.title = NPDevI18n.t("panels.form.clearSelection", "Clear selection");
        wrapper.appendChild(clearBtn);
      }

      function selectOption(option) {
        hidden.value = text(option.value);
        search.value = option.label || option.value;
        suggestions.style.display = "none";
        suggestions.innerHTML = "";
      }

      function renderSuggestions(query) {
        const normalized = query.trim().toLowerCase();
        const matches = options.filter(function (option) {
          if (option.deprecated) { return false; }
          const label = String(option.label || option.value).toLowerCase();
          return !normalized || label.indexOf(normalized) !== -1;
        });
        suggestions.innerHTML = "";
        if (matches.length === 0) {
          suggestions.style.display = "none";
          return;
        }
        matches.forEach(function (option) {
          const item = document.createElement("div");
          item.className = "autocomplete-suggestion";
          item.textContent = option.label || option.value;
          // mousedown (not click) fires before the search input's blur handler hides the dropdown.
          item.addEventListener("mousedown", function (e) {
            e.preventDefault();
            selectOption(option);
          });
          suggestions.appendChild(item);
        });
        suggestions.style.display = "";
      }

      search.addEventListener("input", function () {
        hidden.value = "";
        renderSuggestions(search.value);
      });
      search.addEventListener("focus", function () {
        renderSuggestions(search.value);
      });
      search.addEventListener("blur", function () {
        suggestions.style.display = "none";
      });

      const current = text(value);
      if (current) {
        const match = options.find(function (option) { return text(option.value) === current; });
        search.value = match ? (match.label || match.value) : current;
      }

      return wrapper;
    }


    // field.widget="image-select": a grid of image+label option cards, for either an enum field
    // (image per option.iconHint) or a single reference field (image per candidate row's
    // field.reference.imageField). SemanticValidator only warns (never blocks) when there's no
    // actual image source declared, so both branches degrade to a plain labeled card grid.
    function looksLikeImagePath(value) {
      if (!value) { return false; }
      const trimmed = String(value).trim();
      return /^(https?:)?\//.test(trimmed) || /\.(svg|png|jpe?g|gif|webp)$/i.test(trimmed);
    }


    function renderOptionIcon(iconValue) {
      if (looksLikeImagePath(iconValue)) {
        const img = document.createElement("img");
        img.className = "image-select-icon";
        img.src = iconValue;
        img.alt = "";
        return img;
      }
      const span = document.createElement("span");
      span.className = "image-select-icon image-select-icon-glyph";
      span.textContent = iconValue || "";
      span.setAttribute("aria-hidden", "true");
      return span;
    }


    function createImageSelectInput(field, value) {
      return field.reference ? createReferenceImageSelectInput(field, value) : createEnumImageSelectInput(field, value);
    }


    function createEnumImageSelectInput(field, value) {
      const wrapper = document.createElement("div");
      wrapper.className = "image-select-control";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      hidden.name = field.name;
      hidden.value = text(value);
      wrapper.appendChild(hidden);

      const grid = document.createElement("div");
      grid.className = "image-select-grid";
      wrapper.appendChild(grid);

      const options = Array.isArray(field.enumOptions) && field.enumOptions.length
        ? field.enumOptions
        : (field.enumValues || []).map(function (option) { return { value: option, label: option, iconHint: "" }; });

      const current = text(value);

      function selectCard(card, optionValue) {
        Array.prototype.forEach.call(grid.querySelectorAll(".image-select-card"), function (c) {
          c.classList.remove("selected");
        });
        card.classList.add("selected");
        hidden.value = optionValue;
      }

      options.forEach(function (option) {
        if (option.deprecated) { return; }
        const card = document.createElement("button");
        card.type = "button";
        card.className = "image-select-card";
        if (text(option.value) === current) { card.classList.add("selected"); }
        if (option.iconHint) { card.appendChild(renderOptionIcon(option.iconHint)); }
        const label = document.createElement("span");
        label.textContent = option.label || option.value;
        card.appendChild(label);
        card.addEventListener("click", function () { selectCard(card, text(option.value)); });
        grid.appendChild(card);
      });

      return wrapper;
    }


    function createReferenceImageSelectInput(field, value) {
      const reference = field.reference || {};
      const wrapper = document.createElement("div");
      wrapper.className = "image-select-control";

      const hidden = document.createElement("input");
      hidden.type = "hidden";
      hidden.name = field.name;
      hidden.value = text(value);
      wrapper.appendChild(hidden);

      const grid = document.createElement("div");
      grid.className = "image-select-grid";
      window.NPDevShell.renderLoading(grid);
      wrapper.appendChild(grid);

      const current = text(value);

      function selectCard(card, id) {
        Array.prototype.forEach.call(grid.querySelectorAll(".image-select-card"), function (c) {
          c.classList.remove("selected");
        });
        card.classList.add("selected");
        hidden.value = id;
      }

      async function loadOptions() {
        if (!reference.endpointBase || !reference.targetIdField) {
          window.NPDevShell.renderError(grid, { message: NPDevI18n.t("panels.form.referenceIncomplete", "Reference metadata is incomplete.") });
          return;
        }
        try {
          const result = await fetchReferenceOptionRows(reference, true);
          const rows = result.rows;
          await labelRows(reference, rows); // REG-336: a satellite is labelled by the record it extends
          grid.innerHTML = "";
          showReferenceOptionsTruncated(wrapper, result);
          if (rows.length === 0) {
            window.NPDevShell.renderEmpty(grid, { message: NPDevI18n.t("panels.form.noOptions", "No options available.") });
            return;
          }
          rows.forEach(function (row) {
            const isViaRef = reference.via && reference.via !== "" && reference.anchorField && reference.anchorField !== reference.targetIdField;
            const id = isViaRef ? text(row[reference.anchorField]) : text(row[reference.targetIdField]);
            const card = document.createElement("button");
            card.type = "button";
            card.className = "image-select-card";
            if (id === current) { card.classList.add("selected"); }
            const imageValue = reference.imageField ? row[reference.imageField] : null;
            const cardLabel = lookupLabel(reference, row);
            if (imageValue) { card.appendChild(renderOptionIcon(imageValue)); }
            const label = document.createElement("span");
            label.textContent = cardLabel;
            card.appendChild(label);
            card.addEventListener("click", function () { selectCard(card, id); });
            grid.appendChild(card);
            state.referenceLabels[referenceCacheKey(reference, id)] = { status: "resolved", label: cardLabel, row: row };
          });
        } catch (error) {
          renderReadFailure(grid, error, { retry: loadOptions });
        }
      }

      loadOptions();
      return wrapper;
    }


    function openPickerDialog(field, onSelect, contextElement, initialQuery) {
      const reference = field.reference || {};
      const PICKER_PAGE_SIZE = 30;
      let pickerSeq = 0;
      const content = document.createElement("div");
      content.className = "picker-dialog";

      const searchRow = document.createElement("div");
      searchRow.className = "picker-search-row";
      const searchInput = document.createElement("input");
      searchInput.type = "search";
      searchInput.className = "picker-search";
      searchInput.placeholder = NPDevI18n.t("panels.form.searchConcept", "Search {concept}…", { concept: humanize(reference.targetConcept || NPDevI18n.t("panels.form.recordsFallback", "records")) });
      searchInput.value = text(initialQuery);
      searchRow.appendChild(searchInput);
      content.appendChild(searchRow);

      const tableWrapper = document.createElement("div");
      tableWrapper.className = "picker-table-wrapper";
      content.appendChild(tableWrapper);

      const columns = Array.isArray(reference.pickerColumns) && reference.pickerColumns.length
        ? reference.pickerColumns
        : (Array.isArray(reference.displayFields) && reference.displayFields.length
            ? reference.displayFields
            : [reference.displayField || reference.targetIdField]);

      async function loadPickerRows(filter) {
        if (!reference.endpointBase || !reference.targetIdField) {
          window.NPDevShell.renderError(tableWrapper, { message: NPDevI18n.t("panels.form.referenceIncomplete", "Reference metadata is incomplete.") });
          return;
        }
        const mine = ++pickerSeq;
        window.NPDevShell.renderLoading(tableWrapper);
        // EDIT-18: a resolved selectorRef's orderBy sorts the rows (referenceSearchParams); N1 slice 2: the typed text is
        // searched exactly as the combobox searches it (where=contains first: the free-text filter reads only the first
        // 1000 rows of a target), with the declared picker filter ANDed in.
        const normalizedFilter = filter && filter.trim() ? filter.trim() : "";
        const where = whereExpression(reference.defaultFilterExpression, contextElement);
        try {
          const result = await loadReferenceChoices(reference, normalizedFilter, where, PICKER_PAGE_SIZE);
          if (mine !== pickerSeq) { return; }
          const rows = result.rows;
          tableWrapper.innerHTML = "";
          if (rows.length === 0) {
            window.NPDevShell.renderEmpty(tableWrapper, {
              filtered: Boolean(normalizedFilter),
              message: normalizedFilter ? NPDevI18n.t("panels.form.noMatches", "No matches for “{query}”.", { query: normalizedFilter }) : null
            });
            return;
          }
          const table = document.createElement("table");
          table.className = "records picker-records";
          const thead = document.createElement("thead");
          const headRow = document.createElement("tr");
          // REG-336: a satellite's rows lead with the name of the record it extends (search and sort stay on the columns below).
          if (reference.labelVia) {
            const nameTh = document.createElement("th");
            nameTh.textContent = humanize(reference.labelVia.displayField);
            headRow.appendChild(nameTh);
          }
          columns.forEach(function (col) {
            const th = document.createElement("th");
            th.textContent = humanize(col);
            headRow.appendChild(th);
          });
          thead.appendChild(headRow);
          table.appendChild(thead);
          const tbody = document.createElement("tbody");
          rows.forEach(function (row) {
            const tr = document.createElement("tr");
            tr.className = "picker-row";
            // R7.9: a picker row was only ever a click target -- the focus trap this dialog now sits
            // in (see openModalInto) would otherwise land a Tab-only user on the search box and the
            // Close button with every actual choice unreachable. role="button" follows the same
            // pattern R7.5 used for the SVG dashboard shapes (makeClickableSvg in shell.js.mustache).
            tr.tabIndex = 0;
            tr.setAttribute("role", "button");
            if (reference.labelVia) {
              const nameTd = document.createElement("td");
              nameTd.textContent = row.__viaLabel || "";
              tr.appendChild(nameTd);
            }
            columns.forEach(function (col) {
              const td = document.createElement("td");
              td.textContent = formatValue(row[col]);
              tr.appendChild(td);
            });
            function pickRow() {
              const isViaRef = reference.via && reference.via !== "" && reference.anchorField && reference.anchorField !== reference.targetIdField;
              const id = isViaRef ? text(row[reference.anchorField]) : text(row[reference.targetIdField]);
              const label = lookupLabel(reference, row);
              state.referenceLabels[referenceCacheKey(reference, id)] = { status: "resolved", label: label, row: row };
              // Close first: closing refocuses the opener (Browse), so the caller's own focus move must come after.
              closeModalIn(el.pickerModalRoot);
              onSelect(id, label);
            }
            tr.addEventListener("click", pickRow);
            tr.addEventListener("keydown", function (event) {
              if (event.key === "Enter" || event.key === " ") {
                event.preventDefault();
                pickRow();
              }
            });
            tbody.appendChild(tr);
          });
          table.appendChild(tbody);
          tableWrapper.appendChild(table);
          if (result.total > rows.length) {
            const footer = document.createElement("p");
            footer.className = "picker-footer";
            footer.setAttribute("role", "status");
            footer.textContent = NPDevI18n.t("panels.form.refMore", "Showing {shown} of {total}. Keep typing to narrow down.", { shown: rows.length, total: result.total.toLocaleString() });
            tableWrapper.appendChild(footer);
          }
        } catch (error) {
          if (mine !== pickerSeq) { return; }
          renderReadFailure(tableWrapper, error, { retry: function () { loadPickerRows(filter); } });
        }
      }

      let searchTimer;
      searchInput.addEventListener("input", function () {
        clearTimeout(searchTimer);
        searchTimer = setTimeout(function () { loadPickerRows(searchInput.value); }, 250);
      });

      loadPickerRows(searchInput.value);
      openModalInto(el.pickerModalRoot, NPDevI18n.t("panels.form.selectTitle", "Select {concept}", { concept: humanize(reference.targetConcept || NPDevI18n.t("panels.form.recordFallback", "record")) }), content);
      setTimeout(function () { searchInput.focus(); }, 50);
    }
    return {
      createInput, createReferenceCombobox, sanitizeRichText, datetimeLocalValue, datetimeLocalToInstant,
      referenceSearchParams, referenceCanPushDown, referenceConceptNoun, referenceOptionDetail, referenceRecentsKey, referenceRecentsAdd
    };
  });
})();
