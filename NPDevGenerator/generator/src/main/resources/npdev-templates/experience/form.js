// Archetype "form": input for a flow. Controls come from fieldMeta types; the primary action starts the flow with the
// typed values. Required/format problems show next to the field, as do the field errors of the server's 400/422 body.
import { enumText, h, humanize, inputKind, selectFields, validateForm } from "./core.js";
import { renderActions } from "./actions.js";
import { pickMap } from "./map.js";
import { loadRows } from "./api.js";

const REFERENCE_CHOICES = 500;

// F4: a reference is a choice of the target's records (REST list: row access applies); refused -> an id box, said so.
function referenceControl(ctx, field, meta, props, swap) {
  const ref = meta.reference;
  const select = h("select", props, h("option", { value: "", text: NPDevI18n.t("experience.form.choose", "Choose...") }));
  const note = h("span", { class: "field-note", "aria-live": "polite" });
  loadRows(ctx.api, { dataUrl: ref.endpoint, orderBy: ref.displayField }, { want: REFERENCE_CHOICES, user: ctx.user }).then(({ rows, truncated }) => {
    for (const row of rows) {
      const v = row[ref.valueField], shown = row[ref.displayField];
      if (v != null && v !== "") select.appendChild(h("option", { value: String(v), text: String(shown == null || shown === "" ? v : shown) }));
    }
    if (truncated) note.textContent = NPDevI18n.t("experience.form.choicesTruncated", "Showing the first {count} choices.", { count: rows.length });
  }).catch(() => {
    const box = h("input", Object.assign({}, props, { type: "text", autocomplete: "off", placeholder: NPDevI18n.t("experience.form.pasteId", "Paste the id") }));
    select.replaceWith(box);
    swap(box);
    note.textContent = NPDevI18n.t("experience.form.choicesUnavailable", "The list of choices is not available to you: paste the id instead.");
  });
  return { el: select, note };
}

function control(field, meta) {
  const kind = inputKind(meta);
  const props = { id: "f-" + field.value, name: field.value, class: "control", required: meta.required && kind.type !== "checkbox" };
  if (kind.control === "select") {
    return h("select", props, h("option", { value: "", text: NPDevI18n.t("experience.form.choose", "Choose...") }),
      kind.options.map((o) => h("option", { value: typeof o === "object" ? o.value : o, text: typeof o === "object" ? (o.label || enumText(o.value)) : enumText(o) })));
  }
  if (kind.control === "textarea") return h("textarea", Object.assign(props, { rows: 3 }));
  return h("input", Object.assign(props, { type: kind.type, step: kind.step, inputmode: kind.inputmode, autocomplete: "off" }));
}

const rawValue = (el) => (el.type === "checkbox" ? el.checked : el.value);

export function render(ctx) {
  const { screen, root } = ctx;
  const fields = selectFields(screen);
  const controls = {};
  const notes = {};
  const form = h("form", { class: "form panel", novalidate: true, onsubmit: (e) => e.preventDefault() });
  for (const field of fields) {
    const meta = (screen.fieldMeta || {})[field.value] || {};
    let hint = null;
    if (meta.reference && meta.reference.endpoint) {
      const props = { id: "f-" + field.value, name: field.value, class: "control", required: Boolean(meta.required) };
      const built = referenceControl(ctx, field, meta, props, (el) => { controls[field.value] = el; });
      controls[field.value] = built.el;
      hint = built.note;
    } else {
      controls[field.value] = control(field, meta);
    }
    notes[field.value] = h("span", { class: "field-error", role: "alert" });
    const label = h("label", { class: meta.type === "boolean" ? "form-field inline" : "form-field", for: "f-" + field.value },
      h("span", { class: "k", text: (field.label || humanize(field.value)) + (meta.required ? " *" : "") }), controls[field.value], hint, notes[field.value]);
    form.appendChild(label);
  }
  // map.pickPoints: tap/drag on a map fills the lat/lng fields above (they stay editable inputs); Leaflet loads only now
  if (screen.map && Array.isArray(screen.map.pickPoints) && screen.map.pickPoints.length) form.appendChild(pickMap(ctx, screen.map, controls).el);
  const setErrors = (errors) => {
    for (const name of Object.keys(notes)) notes[name].textContent = errors[name] || "";
    const first = Object.keys(errors).find((n) => controls[n]);
    if (first) controls[first].focus();
  };
  let current = { values: {}, errors: {} };
  const check = () => {
    const raw = {};
    for (const name of Object.keys(controls)) raw[name] = rawValue(controls[name]);
    current = validateForm(fields, raw, screen.fieldMeta);
    setErrors(current.errors);
    return Object.keys(current.errors).length === 0;
  };
  const actions = renderActions(ctx, screen.actions, {
    inForm: true, scope: () => ({ form: current.values }), beforeRun: check,
    onFieldErrors: (list) => setErrors(Object.fromEntries(list.map((e) => [e.field, e.message])))
  });
  form.appendChild(actions);
  root.appendChild(form);
}
