// Archetype "form": input for a flow. Controls come from fieldMeta types; the primary action starts the flow with the
// typed values. Required/format problems show next to the field, as do the field errors of the server's 400/422 body.
import { enumText, h, humanize, inputKind, selectFields, validateForm } from "./core.js";
import { renderActions } from "./actions.js";
import { pickMap } from "./map.js";
import { loadRows } from "./api.js";
import "./mobile.js";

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

// A file field. The chosen file is uploaded at once (a large photo is made smaller in the browser first) and the handle
// the server answers with is the field's value. On a phone a photo field also offers the camera.
function fileControl(ctx, field, meta, id) {
  const mobile = globalThis.npdevMobile;
  const types = meta.contentTypes || [];
  const state = { value: null, busy: false, turn: 0 };
  const status = h("span", { class: "field-note", "aria-live": "polite", text: NPDevI18n.t("experience.form.noFile", "No file yet") });
  const preview = h("img", { class: "file-preview", alt: "", hidden: true });
  const input = h("input", { id, name: field.value, type: "file", accept: types.join(",") || null, required: Boolean(meta.required), hidden: true });
  const camera = mobile.isTouch() && mobile.isPhotoField(field.value, types)
    ? h("input", { name: field.value + "-camera", type: "file", accept: "image/*", capture: "environment", hidden: true }) : null;
  const take = async (source) => {
    const chosen = source.files && source.files[0];
    if (!chosen) return;
    source.value = ""; // picking the same file again after a failed upload must fire "change"
    const turn = ++state.turn;
    state.value = null;
    state.busy = true;
    status.textContent = NPDevI18n.t("experience.form.uploading", "Uploading...");
    try {
      const file = await mobile.shrinkImage(chosen, { maxBytes: meta.maxSizeBytes, contentTypes: types });
      const handle = await ctx.api.upload(meta.upload, file, file.name || chosen.name);
      if (turn !== state.turn) return;
      state.value = handle;
      status.textContent = (handle && handle.originalName) || file.name || chosen.name;
      if (String(file.type).startsWith("image/")) { preview.setAttribute("src", URL.createObjectURL(file)); preview.removeAttribute("hidden"); }
    } catch (e) {
      if (turn !== state.turn) return;
      status.textContent = e.status === 413 ? NPDevI18n.t("experience.form.fileTooLarge", "This file is too big.")
        : e.status === 415 ? NPDevI18n.t("experience.form.fileType", "This kind of file is not accepted here.") : e.message;
    }
    state.busy = false;
  };
  const button = (source, text) => {
    source.addEventListener("change", () => take(source));
    return h("button", { type: "button", class: "btn", text, onclick: () => source.click() });
  };
  const shoot = camera ? button(camera, NPDevI18n.t("experience.form.takePhoto", "Take photo")) : null;
  const choose = button(input, NPDevI18n.t("experience.form.chooseFile", "Choose file"));
  input.npdevFile = state;
  input.focus = () => (shoot || choose).focus();
  return { el: input, view: h("div", { class: "file-field" }, preview, shoot, choose, input, camera, status) };
}

function control(field, meta) {
  const kind = inputKind(meta);
  const props = { id: "f-" + field.value, name: field.value, class: "control", required: meta.required && kind.type !== "checkbox" };
  if (kind.control === "select") {
    return h("select", props, h("option", { value: "", text: NPDevI18n.t("experience.form.choose", "Choose...") }),
      kind.options.map((o) => h("option", { value: typeof o === "object" ? o.value : o, text: typeof o === "object" ? (o.label || enumText(o.value)) : enumText(o) })));
  }
  if (kind.control === "textarea") return h("textarea", Object.assign(props, { rows: 3 }));
  const input = h("input", Object.assign(props, { type: kind.type, step: kind.step, inputmode: kind.inputmode, autocomplete: "off" }));
  // email / phone / web address: the right phone keyboard and the browser's own autofill
  if (kind.type === "text") globalThis.npdevMobile.applyKeyboard(input, field.value, meta.widget, meta.type);
  return input;
}

const rawValue = (el) => (el.npdevFile ? el.npdevFile.value : el.type === "checkbox" ? el.checked : el.value);

export function render(ctx) {
  const { screen, root } = ctx;
  const fields = selectFields(screen);
  const controls = {};
  const notes = {};
  const form = h("form", { class: "form panel", novalidate: true, onsubmit: (e) => e.preventDefault() });
  for (const field of fields) {
    const meta = (screen.fieldMeta || {})[field.value] || {};
    let hint = null;
    let view = null;
    if (meta.reference && meta.reference.endpoint) {
      const props = { id: "f-" + field.value, name: field.value, class: "control", required: Boolean(meta.required) };
      const built = referenceControl(ctx, field, meta, props, (el) => { controls[field.value] = el; });
      controls[field.value] = built.el;
      hint = built.note;
    } else if (meta.type === "file" && meta.upload) {
      const built = fileControl(ctx, field, meta, "f-" + field.value);
      controls[field.value] = built.el;
      view = built.view;
    } else {
      controls[field.value] = control(field, meta);
    }
    notes[field.value] = h("span", { class: "field-error", role: "alert" });
    const title = (field.label || humanize(field.value)) + (meta.required ? " *" : "");
    // a file field holds buttons, so it is a named group rather than a <label>
    const wrap = view ? { class: "form-field", role: "group", "aria-label": title }
      : { class: meta.type === "boolean" ? "form-field inline" : "form-field", for: "f-" + field.value };
    form.appendChild(h(view ? "div" : "label", wrap, h("span", { class: "k", text: title }), view || controls[field.value], hint, notes[field.value]));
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
    for (const name of Object.keys(controls)) {
      if (controls[name].npdevFile && controls[name].npdevFile.busy) current.errors[name] = NPDevI18n.t("experience.form.waitUpload", "Wait for the upload to finish.");
    }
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
