// The AI Providers tab (AIP-4) -- a window over two CLIs and nothing else. `npdev ai` owns the
// configuration (providers, models, presets, which feature uses which preset, the spend guard, the
// usage log); `npdev providers` owns the keys. Same discipline as the Secrets tab: a key only ever
// travels INTO the store; nothing here receives one back (both listings carry where a key comes from,
// never the key), so a screenshot of this tab cannot leak one.
//
// WHOSE KEYS. Every key belongs to the main key or to one user (`npdev ai users`): the selector above the list (the same
// buttons as in the USERS tab, users.js) decides whose keys the list shows and whom Add/Replace, Test and Remove key act
// on. `npdev ai users report` is the source of what each user has -- and of the profiles (types of user) that users.js
// shows; a key goes in through `npdev providers add --account <user>`, which is the same vault entry `npdev ai users
// key` writes, so the terminal and this window always agree.

const { invoke: providersInvoke } = window.__TAURI__.core;

let providersRows = [];   // `npdev providers list`: the key store's view
let aiProviders = [];
let aiModels = [];
let aiPresets = [];
let aiBindings = [];
let aiUsage = null;
let aiSpend = null;
let providersUsers = [];   // `npdev ai users report`: every user (and the main key) with what it has a key for
let providersProfiles = [];   // the same report: the profiles (types of user), each with its roles and its users
let providersRoles = [];      // the same report: the AI roles (features) a profile may hold
let providersModes = { default: "business", ids: [] };   // the same report: the working modes
let providersShowPaid = false;   // KEYS list: paid providers you have no key for stay hidden until asked for
let providersUser = "";    // whose keys this tab shows and changes: "" is the main key, otherwise a user id

function providersEsc(value) {
  const div = document.createElement("div");
  div.textContent = value == null ? "" : String(value);
  return div.innerHTML;
}

function providersStatus(message, bad) {
  const el = document.getElementById("providers-status");
  el.textContent = message || "";
  el.classList.toggle("err", !!bad);
}

const PROVIDERS_SOURCE_BADGE = {
  vault: ["set", "STORED"],
  env: ["set", "FROM ENV VAR"],
  "none-needed": ["unset", "NO KEY NEEDED"],
  missing: ["unset", "NO KEY"],
};

const AI_SOURCE_LABEL = { shipped: "", mine: "yours", overridden: "changed" };

function aiSourceTag(source) {
  const label = AI_SOURCE_LABEL[source];
  return label ? ` <span class="ai-source">${label}</span>` : "";
}

function usd(value) {
  return value == null ? "?" : `$${parseFloat(Number(value).toFixed(4))}`;
}

/** `npdev ai <args>`; an `ok: false` answer becomes an error carrying the CLI's own message. */
async function aiRun(args) {
  const result = await providersInvoke("ai_command", { args });
  if (result && result.ok === false) throw new Error(result.error || `ai ${args[0]} failed`);
  return result;
}

/** One change, then a full refresh -- every view reads the same configuration. */
async function aiChange(args, done) {
  try {
    await aiRun(args);
    providersStatus(done, false);
    await providersRefresh();
  } catch (error) {
    providersStatus(`${args.slice(0, 2).join(" ")} failed: ${error.message || error}`, true);
  }
}

// ---------------------------------------------------------------------------------------------
// Providers
// ---------------------------------------------------------------------------------------------

function providersRenderStore(store) {
  const el = document.getElementById("providers-store");
  el.innerHTML = store && store.available
    ? `Key store: <b>${providersEsc(store.store)}</b> <span class="dim">(index ${providersEsc(store.vault)})</span>`
    : `<span class="err">No key store on this machine -- ${providersEsc(store ? store.reason : "unknown")}</span>`;
  el.classList.toggle("bad", !(store && store.available));
  if (!(store && store.available)) document.getElementById("ai-help").open = true;   // a problem is never hidden in a fold
}

/** The person picked in "Whose keys", or null for the main key. */
function providersUserRow() {
  return providersUsers.find((u) => !u.main && u.user === providersUser) || null;
}

/** Where this provider's key comes from for the person picked: { source, envVar }. */
function providersKeyState(p) {
  const person = providersUserRow();
  if (!person) return { source: p.keySource, envVar: p.keyEnvVar };
  if (!p.keyEnvVar) return { source: "none-needed", envVar: null };
  const service = person.services.find((s) => s.provider === p.id);
  return service ? { source: service.keySource, envVar: service.keyEnvVar } : { source: "missing", envVar: null };
}

/** How many keys a person (null: the main key) holds: saved in the key store or set through the environment. */
function providersKeyCount(person) {
  const has = (source) => source === "vault" || source === "env";
  return person
    ? person.services.filter((s) => has(s.keySource)).length
    : aiProviders.filter((p) => p.keyEnvVar && has(p.keySource)).length;
}

function providersCountText(count) {
  return count === 0 ? "No keys yet" : count === 1 ? "1 key saved" : `${count} keys saved`;
}

/** One visible button per user (the main key first), in the USERS tab and in this one: a closed drop-down hid them. */
function providersRenderPeople(people) {
  const part = (className, text) => Object.assign(document.createElement("span"), { className, textContent: text });
  const choices = [{ user: "", title: "Main key", sub: "Used when no user applies", extra: "", count: providersKeyCount(null) }]
    .concat(people.map((u) => ({ user: u.user, title: u.displayName, sub: "",
                                 extra: u.profileName || "", count: providersKeyCount(u) })));
  ["providers-people", "users-people"].forEach((host) => document.getElementById(host).replaceChildren(...choices.map((c) => {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "providers-person";
    button.dataset.person = c.user;
    button.setAttribute("aria-pressed", String(c.user === providersUser));
    // spaces between the parts: a screen reader (and textContent) reads "Pack builder Pack builder 2 keys saved"
    const parts = [part("providers-person-name", c.title), " "];
    if (host === "users-people") {   // only the USERS tab shows the profile: it is a type of user, not a thing the keys depend on
      if (c.user) parts.push(part("providers-person-profile", c.extra || "Generic (no profile)"), " ");
    }
    if (c.sub) parts.push(part("providers-person-sub", c.sub), " ");
    parts.push(part("providers-person-count", providersCountText(c.count)));
    button.append(...parts);
    button.addEventListener("click", () => providersPick(c.user));
    return button;
  })));
}

function providersRenderUsers() {
  const people = providersUsers.filter((u) => !u.main);   // the report's own row for the main key is not a person
  if (!people.some((u) => u.user === providersUser)) providersUser = "";
  providersRenderPeople(people);

  const person = providersUserRow();
  const forNote = document.getElementById("providers-form-for");
  forNote.textContent = person
    ? `Saving stores the key for ${person.displayName} only -- the main key and the other users are not touched.`
    : "Saving stores the main key.";
  // The export writes the MAIN keys into an app; it has no per-user form, so it is not offered for a person.
  document.getElementById("providers-export-block").hidden = !!person;
  document.getElementById("providers-export-user-note").hidden = !person;
  usersTabRender();
}

function providersPick(user) {
  providersUser = user;
  usersFormOpen = false;   // a form is for one user: picking another closes it
  usersFormNew = false;
  document.getElementById("providers-form-id").value = "";   // each person starts on the first free provider they have no key for
  providersRenderUsers();
  providersRenderTable();
  providersRenderForm();
}

/** Order of the KEYS list: 0 has a key, 1 free, 2 local, 3 paid without a key (hidden unless asked for). */
function providersRank(p) {
  const source = providersKeyState(p).source;
  if (source === "vault" || source === "env") return 0;
  return { free: 1, local: 2, paid: 3 }[p.kind] || 1;
}

/** What the provider's own terms say about training on your prompts: a small chip, never a paragraph. */
const PROVIDERS_TRAINS_CHIP = { true: ["yes", "may train on prompts"], unknown: ["unknown", "training unknown"], false: ["no", "no training"] };

function providersTrainsChip(p) {
  const chip = PROVIDERS_TRAINS_CHIP[String(p.trainsOnPrompts)];
  return chip ? ` <span class="providers-train ${chip[0]}">${chip[1]}</span>` : "";
}

function providersRenderTable() {
  const el = document.getElementById("providers-list");
  const ranked = aiProviders.map((p, i) => ({ p, i, rank: providersRank(p) })).sort((a, b) => a.rank - b.rank || a.i - b.i);
  const hiddenPaid = ranked.filter((r) => r.rank === 3).length;
  const body = ranked.filter((r) => providersShowPaid || r.rank !== 3).map(({ p }) => {
    const state = providersKeyState(p);
    const [cls, text] = PROVIDERS_SOURCE_BADGE[state.source] || ["unset", state.source];
    const hasKey = state.source === "vault" || state.source === "env" || state.source === "none-needed";
    const id = providersEsc(p.id);
    const technical = [p.id, p.appVendor ? "app" : "", p.protocol, p.baseUrl].filter(Boolean).join(" · ");
    const main = [
      p.keyEnvVar && state.source !== "vault" && p.signupUrl
        ? `<a class="btn ghost" href="${providersEsc(p.signupUrl)}" target="_blank" rel="noreferrer">Get a key</a>` : "",
      p.keyEnvVar ? `<button class="btn${state.source === "vault" ? " ghost" : ""}" data-providers-pick="${id}">${state.source === "vault" ? "Replace key…" : "Add key…"}</button>` : "",
      hasKey && !p.disabled ? `<button class="btn ghost" data-providers-test="${id}">Test</button>` : "",
    ].join("");
    const more = [
      state.source === "vault" ? `<button class="btn ghost" data-providers-remove="${id}">Remove key</button>` : "",
      `<button class="btn ghost" data-ai-provider-toggle="${id}">${p.disabled ? "Enable" : "Disable"}</button>`,
      p.source === "overridden" ? `<button class="btn ghost" data-ai-reset="provider:${id}">Reset</button>` : "",
      p.keyEnvVar && state.source === "vault" && p.signupUrl
        ? `<a class="btn ghost" href="${providersEsc(p.signupUrl)}" target="_blank" rel="noreferrer">Get a key</a>` : "",
    ].join("");
    return `<tr class="${p.disabled ? "ai-off" : ""}">
      <td><b title="${providersEsc(technical)}">${providersEsc(p.name)}</b> <span class="providers-kind ${providersEsc(p.kind)}">${providersEsc(p.kind)}</span>${providersTrainsChip(p)}${aiSourceTag(p.source)}</td>
      <td><span class="secrets-badge ${cls}">${text}</span><div id="providers-test-${id}" class="dim">${p.disabled ? "disabled" : ""}</div></td>
      <td class="providers-actions">${main}
        <details class="ai-row-more"><summary>More</summary><div class="ai-row-more-body">${more}</div></details>
      </td>
    </tr>`;
  }).join("");
  el.innerHTML = `<table class="secrets-list">
    <thead><tr><th>Provider</th><th>Key</th><th><span class="np-sr-only">Actions</span></th></tr></thead>
    <tbody>${body}</tbody>
  </table>
  ${hiddenPaid || providersShowPaid ? `<p><button class="btn ghost" id="providers-paid-toggle">${providersShowPaid ? "Hide paid providers" : `Show paid providers (${hiddenPaid})`}</button></p>` : ""}`;
  const paidToggle = document.getElementById("providers-paid-toggle");
  if (paidToggle) paidToggle.addEventListener("click", () => { providersShowPaid = !providersShowPaid; providersRenderTable(); });

  el.querySelectorAll("[data-providers-pick]").forEach((btn) => btn.addEventListener("click", () => {
    document.getElementById("providers-form-id").value = btn.dataset.providersPick;
    providersFormHint();
    document.getElementById("providers-form-key").focus();
  }));
  el.querySelectorAll("[data-providers-test]").forEach((btn) =>
    btn.addEventListener("click", () => providersTest(btn.dataset.providersTest)));
  el.querySelectorAll("[data-providers-remove]").forEach((btn) =>
    btn.addEventListener("click", () => providersRemove(btn.dataset.providersRemove)));
  el.querySelectorAll("[data-ai-provider-toggle]").forEach((btn) => btn.addEventListener("click", () => {
    const id = btn.dataset.aiProviderToggle;
    const verb = btn.textContent === NPDevI18n.tr("Enable") ? "enable" : "disable";
    aiChange(["providers", verb, id], NPDevI18n.tr(verb === "enable" ? "enabled {id}" : "disabled {id}", { id }));
  }));
  aiBindResets(el);
}

function aiBindResets(el) {
  el.querySelectorAll("[data-ai-reset]").forEach((btn) => btn.addEventListener("click", () => {
    const [section, key] = btn.dataset.aiReset.split(/:(.*)/s);
    aiChange(["reset", section, key], `${section} ${key} is back to the shipped value`);
  }));
}

function providersRenderForm() {
  const select = document.getElementById("providers-form-id");
  const previous = select.value;
  // same order as the list (keyed, free, local, paid), and a newcomer starts on a free provider, not on the first paid one
  const ranked = providersRows.filter((p) => p.keyEnvVar)
    .map((p) => ({ p, i: aiProviders.findIndex((x) => x.id === p.id), rank: providersRank(aiProviders.find((x) => x.id === p.id) || p) }))
    .sort((a, b) => a.rank - b.rank || a.i - b.i);   // ties in the list's own order, so the form and the list agree
  const keyed = ranked.map((r) => r.p);
  select.innerHTML = keyed.map((p) => `<option value="${providersEsc(p.id)}">${providersEsc(p.name)}</option>`).join("");
  const firstFree = ranked.find((r) => r.rank === 1);
  if (firstFree) select.value = firstFree.p.id;
  if (keyed.some((p) => p.id === previous)) select.value = previous;
  providersFormHint();

  document.getElementById("providers-export-choices").innerHTML = providersRows.filter((p) => p.appVendor).map((p) =>
    `<label class="providers-check"><input type="checkbox" value="${providersEsc(p.id)}" ${p.keySource === "missing" ? "disabled" : ""} /> ${providersEsc(p.name)}</label>`
  ).join("");
}

function providersFormHint() {
  const id = document.getElementById("providers-form-id").value;
  const row = providersRows.find((p) => p.id === id);
  const el = document.getElementById("providers-form-hint");
  const paid = document.getElementById("providers-form-paid");
  const envVar = row ? providersKeyState(row).envVar : null;
  paid.hidden = !(row && row.kind === "paid");
  if (!paid.hidden) paid.textContent = "This provider is paid: it bills you. A feature only uses it after you allow that in USES.";
  if (!row || !envVar) { el.textContent = ""; return; }
  // split around <code> so each fragment translates on its own and the variable name is left alone
  const code = document.createElement("code");
  code.textContent = envVar;
  el.replaceChildren(document.createTextNode("Env var that overrides the stored key: "), code, document.createTextNode("."));
}

function providersAnswer(result, verb) {
  if (result && result.ok === false) throw new Error(result.error || `${verb} failed`);
  return result;
}

async function providersSave() {
  const provider = document.getElementById("providers-form-id").value;
  const input = document.getElementById("providers-form-key");
  const key = input.value.trim();
  if (!key) { providersStatus("paste the key first -- a stored key is never shown back", true); return; }
  try {
    const person = providersUserRow();
    const result = providersAnswer(
      await providersInvoke("providers_add", { provider, key, account: person ? person.user : null }), "save");
    input.value = "";
    providersStatus(person
      ? `stored ${provider} for ${person.displayName} (${result.store})`
      : `stored ${provider} (${result.store})`, false);
    await providersRefresh();
  } catch (error) {
    input.value = "";
    providersStatus(`save failed: ${error.message || error}`, true);
  }
}

// One click, no confirmation -- same convention as the Secrets tab: re-adding the key fully recovers.
async function providersRemove(provider) {
  try {
    const person = providersUserRow();
    providersAnswer(await providersInvoke("providers_remove", { provider, account: person ? person.user : null }), "remove");
    providersStatus(person ? `removed ${provider} for ${person.displayName}` : `removed ${provider}`, false);
    await providersRefresh();
  } catch (error) {
    providersStatus(`remove failed: ${error.message || error}`, true);
  }
}

async function providersTest(provider) {
  const cell = document.getElementById(`providers-test-${provider}`);
  if (cell) cell.textContent = "testing…";
  try {
    const person = providersUserRow();
    const result = await providersInvoke("providers_test", { provider, chat: false, account: person ? person.user : null });
    const text = result.ok ? `OK · ${result.models} models · ${result.seconds}s` : `FAILED · ${result.error}`;
    if (cell) {
      cell.textContent = text;
      cell.classList.toggle("err", !result.ok);
    }
  } catch (error) {
    if (cell) cell.textContent = `FAILED · ${error}`;
  }
}

async function providersExport() {
  const appDir = document.getElementById("providers-export-app").value.trim();
  const providers = [...document.querySelectorAll("#providers-export-choices input:checked")].map((i) => i.value);
  if (!appDir) { providersStatus("type the generated app's folder first", true); return; }
  if (providers.length === 0) { providersStatus("check at least one provider to export", true); return; }
  try {
    const result = providersAnswer(await providersInvoke("providers_export", { appDir, providers }), "export");
    const shadowed = (result.shadowedByLinesOutsideBlock || []).length
      ? ` -- WARNING: ${result.shadowedByLinesOutsideBlock.join(", ")} also set outside the managed block`
      : "";
    providersStatus(`wrote ${result.file}${shadowed}`, shadowed !== "");
  } catch (error) {
    providersStatus(`export failed: ${error.message || error}`, true);
  }
}

async function aiDetect(add) {
  const el = document.getElementById("ai-detect-result");
  el.textContent = add ? "adding…" : "searching…";
  try {
    const result = await aiRun(add ? ["detect", "--add"] : ["detect"]);
    const servers = result.servers || [];
    if (servers.length === 0) {
      el.innerHTML = `<span class="dim">No local LLM server answered. Start Ollama or LM Studio and search again.</span>`;
      return;
    }
    el.innerHTML = servers.map((s) => `<div><b>${providersEsc(s.name)}</b> <span class="dim">${providersEsc(s.baseUrl)}</span>
      <div class="dim">${(s.models || []).map(providersEsc).join(", ") || "(no models loaded)"}</div></div>`).join("")
      + (add ? `<div class="dim">added ${(result.added || []).length} model(s)</div>`
             : `<button class="btn ghost" id="ai-detect-add">Add all as local providers</button>`);
    const addButton = document.getElementById("ai-detect-add");
    if (addButton) addButton.addEventListener("click", async () => { await aiDetect(true); await providersRefresh(); });
  } catch (error) {
    el.innerHTML = `<span class="err">${providersEsc(error.message || error)}</span>`;
  }
}

function aiAddProvider() {
  const value = (id) => document.getElementById(id).value.trim();
  const id = value("ai-prov-id");
  const url = value("ai-prov-url");
  if (!id || !url) { providersStatus("a provider needs an id and a base URL", true); return; }
  const kind = value("ai-prov-kind");
  const args = ["providers", "add", id, "--base-url", url, "--protocol", value("ai-prov-protocol"), "--kind", kind];
  if (value("ai-prov-name")) args.push("--name", value("ai-prov-name"));
  if (kind === "local") args.push("--auth-style", "none");
  aiChange(args, `added ${id} -- now add its models in MODELS`);
}

// ---------------------------------------------------------------------------------------------
// Models
// ---------------------------------------------------------------------------------------------

function aiProviderOptions(select, { all } = {}) {
  const previous = select.value;
  const options = aiProviders.filter((p) => !p.disabled)
    .map((p) => `<option value="${providersEsc(p.id)}">${providersEsc(p.name)}</option>`).join("");
  select.innerHTML = (all ? `<option value="">all providers</option>` : "") + options;
  if ([...select.options].some((o) => o.value === previous)) select.value = previous;
}

function aiPrice(m) {
  if (!m.paid) return "free";
  if (!m.price || m.price.in == null) return `<span class="err">no price</span>`;
  return `${usd(m.price.in)} / ${usd(m.price.out)}`;
}

function aiRenderModels() {
  const filter = document.getElementById("ai-models-provider").value;
  const rows = aiModels.filter((m) => !filter || m.provider === filter);
  const body = rows.map((m) => {
    const key = `${providersEsc(m.provider)}|${providersEsc(m.id)}`;
    return `<tr class="${m.enabled === false ? "ai-off" : ""}">
      <td><b>${providersEsc(m.name || m.id)}</b>${aiSourceTag(m.source)}<div class="dim">${providersEsc(m.provider)} · ${providersEsc(m.id)}</div></td>
      <td>${m.contextTokens ? `${Math.round(m.contextTokens / 1000)}K` : ""}</td>
      <td>${aiPrice(m)}</td>
      <td class="dim">${(m.effortLevels || []).map(providersEsc).join(", ")}</td>
      <td class="dim">${m.enabled === false ? "disabled" : providersEsc(m.status || "")}</td>
      <td>
        <button class="btn ghost" data-ai-model-edit="${key}">Edit</button>
        <button class="btn ghost" data-ai-model-toggle="${key}">${m.enabled === false ? "Enable" : "Disable"}</button>
        ${m.source === "overridden" ? `<button class="btn ghost" data-ai-reset="model:${providersEsc(m.provider)}/${providersEsc(m.id)}">Reset</button>` : ""}
      </td>
    </tr>`;
  }).join("");
  const el = document.getElementById("ai-models-list");
  el.innerHTML = `<table class="secrets-list">
    <thead><tr><th>Model</th><th>Context</th><th>USD / M tokens in / out</th><th>Effort</th><th>Status</th><th><span class="np-sr-only">Actions</span></th></tr></thead>
    <tbody>${body || `<tr><td colspan="6" class="dim">no models -- Refresh from server, or add one</td></tr>`}</tbody>
  </table>`;
  el.querySelectorAll("[data-ai-model-toggle]").forEach((btn) => btn.addEventListener("click", () => {
    const [provider, model] = btn.dataset.aiModelToggle.split("|");
    const verb = btn.textContent === NPDevI18n.tr("Enable") ? "enable" : "disable";
    aiChange(["models", verb, provider, model],
      NPDevI18n.tr(verb === "enable" ? "enabled {pm}" : "disabled {pm}", { pm: `${provider}/${model}` }));
  }));
  el.querySelectorAll("[data-ai-model-edit]").forEach((btn) => btn.addEventListener("click", () => {
    const [provider, id] = btn.dataset.aiModelEdit.split("|");
    const m = aiModels.find((x) => x.provider === provider && x.id === id);
    document.getElementById("ai-model-provider").value = provider;
    document.getElementById("ai-model-id").value = id;
    document.getElementById("ai-model-name").value = m.name || "";
    document.getElementById("ai-model-in").value = m.price && m.price.in != null ? m.price.in : "";
    document.getElementById("ai-model-out").value = m.price && m.price.out != null ? m.price.out : "";
    document.getElementById("ai-model-effort").value = (m.effortLevels || []).join(",");
  }));
  aiBindResets(el);
}

function aiSaveModel() {
  const value = (id) => document.getElementById(id).value.trim();
  const provider = value("ai-model-provider");
  const model = value("ai-model-id");
  if (!provider || !model) { providersStatus("pick a provider and type the model id", true); return; }
  const exists = aiModels.some((m) => m.provider === provider && m.id === model);
  const args = ["models", exists ? "set" : "add", provider, model];
  if (value("ai-model-name")) args.push("--name", value("ai-model-name"));
  if (value("ai-model-in")) args.push("--price-in", value("ai-model-in"));
  if (value("ai-model-out")) args.push("--price-out", value("ai-model-out"));
  if (value("ai-model-effort")) args.push("--effort-levels", value("ai-model-effort"));
  aiChange(args, `${exists ? "saved" : "added"} ${provider}/${model}`);
}

function aiRefreshModels() {
  const provider = document.getElementById("ai-models-provider").value;
  if (!provider) { providersStatus("pick one provider to ask for its model list", true); return; }
  providersStatus(`asking ${provider} for its models…`, false);
  aiChange(["models", "refresh", provider], `refreshed the models of ${provider}`);
}

// ---------------------------------------------------------------------------------------------
// Presets
// ---------------------------------------------------------------------------------------------

function aiFeaturesUsing(presetName) {
  return aiBindings.filter((b) => aiChain(b.presets).some((p) => p.name === presetName)).map((b) => b.feature);
}

/** A binding's presets plus every fallback they reach, in the order a call tries them. */
function aiChain(names) {
  const seen = [];
  const visit = (name) => {
    const preset = aiPresets.find((p) => p.name === name);
    if (!preset || seen.includes(preset)) return;
    seen.push(preset);
    (preset.fallback || []).forEach(visit);
  };
  (names || []).forEach(visit);
  return seen;
}

function aiRenderPresets() {
  const body = aiPresets.map((p) => {
    const name = providersEsc(p.name);
    const uses = aiFeaturesUsing(p.name);
    return `<tr class="${p.disabled ? "ai-off" : ""}">
      <td><b>${name}</b>${aiSourceTag(p.source)}<div class="dim">${providersEsc(p.description || "")}</div>
        ${p.problem ? `<div class="err">${providersEsc(p.problem)}</div>` : ""}</td>
      <td>${providersEsc(p.provider)}<div class="dim">${providersEsc(p.model)}</div></td>
      <td class="dim">${[p.effort, p.maxTokens && `${p.maxTokens} tok`].filter(Boolean).map(providersEsc).join(" · ")}</td>
      <td class="dim">${(p.fallback || []).map(providersEsc).join(" → ")}</td>
      <td class="dim">${uses.map(providersEsc).join(", ")}</td>
      <td id="ai-preset-test-${name}" class="dim"></td>
      <td>
        ${p.disabled ? "" : `<button class="btn ghost" data-ai-preset-test="${name}">Test</button>`}
        <button class="btn ghost" data-ai-preset-edit="${name}">Edit</button>
        <button class="btn ghost" data-ai-preset-toggle="${name}">${p.disabled ? "Enable" : "Disable"}</button>
        ${p.source === "mine" ? `<button class="btn ghost" data-ai-preset-remove="${name}">Remove</button>` : ""}
        ${p.source === "overridden" ? `<button class="btn ghost" data-ai-reset="preset:${name}">Reset</button>` : ""}
      </td>
    </tr>`;
  }).join("");
  const el = document.getElementById("ai-presets-list");
  el.innerHTML = `<table class="secrets-list">
    <thead><tr><th>Preset</th><th>Provider / model</th><th>Effort</th><th>Then</th><th>Used by</th><th>Last test</th><th><span class="np-sr-only">Actions</span></th></tr></thead>
    <tbody>${body}</tbody>
  </table>`;
  el.querySelectorAll("[data-ai-preset-test]").forEach((btn) =>
    btn.addEventListener("click", () => aiTestPreset(btn.dataset.aiPresetTest)));
  el.querySelectorAll("[data-ai-preset-edit]").forEach((btn) =>
    btn.addEventListener("click", () => aiEditPreset(btn.dataset.aiPresetEdit)));
  el.querySelectorAll("[data-ai-preset-toggle]").forEach((btn) => btn.addEventListener("click", () => {
    const name = btn.dataset.aiPresetToggle;
    const verb = btn.textContent === NPDevI18n.tr("Enable") ? "enable" : "disable";
    aiChange(["presets", verb, name],
      NPDevI18n.tr(verb === "enable" ? "enabled preset {name}" : "disabled preset {name}", { name }));
  }));
  el.querySelectorAll("[data-ai-preset-remove]").forEach((btn) => btn.addEventListener("click", () =>
    aiChange(["presets", "remove", btn.dataset.aiPresetRemove], `removed preset ${btn.dataset.aiPresetRemove}`)));
  aiBindResets(el);
}

// A test spends a real (one-word) call; a paid preset is refused by the CLI without --allow-paid.
async function aiTestPreset(name) {
  const cell = document.getElementById(`ai-preset-test-${name}`);
  if (cell) { cell.textContent = "testing…"; cell.classList.remove("err"); }
  try {
    const result = await providersInvoke("ai_command", { args: ["test", name] });
    const text = result.ok
      ? `OK · ${result.provider}/${result.model} · ${result.seconds}s · ${result.inputTokens ?? "?"}+${result.outputTokens ?? "?"} tok`
      : `FAILED · ${result.error}`;
    if (cell) {
      cell.textContent = text.length > 140 ? `${text.slice(0, 140)}…` : text;
      cell.title = text;
      cell.classList.toggle("err", !result.ok);
    }
  } catch (error) {
    if (cell) { cell.textContent = `FAILED · ${error}`; cell.classList.add("err"); }
  }
}

function aiPresetModelOptions(selected) {
  const provider = document.getElementById("ai-preset-provider").value;
  const select = document.getElementById("ai-preset-model");
  const models = aiModels.filter((m) => m.provider === provider && m.enabled !== false);
  select.innerHTML = models.map((m) => `<option value="${providersEsc(m.id)}">${providersEsc(m.name || m.id)}</option>`).join("");
  if (selected && models.some((m) => m.id === selected)) select.value = selected;
}

function aiEditPreset(name) {
  const p = aiPresets.find((x) => x.name === name);
  if (!p) return;
  document.getElementById("ai-preset-name").value = p.name;
  document.getElementById("ai-preset-desc").value = p.description || "";
  document.getElementById("ai-preset-provider").value = p.provider;
  aiPresetModelOptions(p.model);
  document.getElementById("ai-preset-effort").value = p.effort || "";
  document.getElementById("ai-preset-max").value = p.maxTokens || "";
  document.getElementById("ai-preset-fallback").value = (p.fallback || []).join(",");
}

function aiSavePreset() {
  const value = (id) => document.getElementById(id).value.trim();
  const name = value("ai-preset-name");
  if (!name || !value("ai-preset-provider") || !value("ai-preset-model")) {
    providersStatus("a preset needs a name, a provider and one of its models", true);
    return;
  }
  const exists = aiPresets.some((p) => p.name === name);
  const args = ["presets", exists ? "set" : "add", name,
                "--provider", value("ai-preset-provider"), "--model", value("ai-preset-model")];
  if (value("ai-preset-desc")) args.push("--description", value("ai-preset-desc"));
  if (value("ai-preset-effort")) args.push("--effort", value("ai-preset-effort"));
  if (value("ai-preset-max")) args.push("--max-tokens", value("ai-preset-max"));
  if (value("ai-preset-fallback")) args.push("--fallback", value("ai-preset-fallback"));
  aiChange(args, NPDevI18n.tr(exists ? "saved preset {name}" : "added preset {name}", { name }));
}

// ---------------------------------------------------------------------------------------------
// Uses: which feature calls what, and what it cost this month
// ---------------------------------------------------------------------------------------------

function aiUsageRows(predicate) {
  const rows = (aiUsage && aiUsage.rows || []).filter(predicate);
  return {
    calls: rows.reduce((n, r) => n + r.calls, 0),
    failed: rows.reduce((n, r) => n + r.failed, 0),
    estUsd: rows.reduce((n, r) => n + (r.estUsd || 0), 0),
    unpriced: rows.reduce((n, r) => n + (r.unpriced || 0), 0),
  };
}

function aiUsageCell(u) {
  if (!u.calls) return `<span class="dim">no calls</span>`;
  const failed = u.failed ? ` <span class="err">(${u.failed} failed)</span>` : "";
  const unpriced = u.unpriced ? ` <span class="err">+${u.unpriced} unpriced</span>` : "";
  return `${u.calls} call(s)${failed} · ${usd(u.estUsd)}${unpriced}`;
}

function aiRenderUses() {
  const allowPaid = (aiSpend && aiSpend.allowPaid) || {};
  const options = (selected) => aiPresets.filter((p) => !p.disabled).map((p) =>
    `<option value="${providersEsc(p.name)}" ${p.name === selected ? "selected" : ""}>${providersEsc(p.name)}</option>`).join("");
  const body = aiBindings.map((b) => {
    const feature = providersEsc(b.feature);
    const [first, ...rest] = b.presets || [];
    const reached = aiChain(b.presets);
    const chain = reached.map((p) => `${providersEsc(p.provider)}/${providersEsc(p.model)}`).join(" → ");
    // only providers whose own terms say they train: "unknown" is on the KEYS chips, here it would repeat on every row
    const trains = [...new Set(reached.map((p) => p.provider))].filter((id) => (aiProviders.find((x) => x.id === id) || {}).trainsOnPrompts === true);
    const trainsNote = trains.length ? `<div class="providers-train yes">${NPDevI18n.tr("may train on prompts: {names}", { names: trains.join(", ") })}</div>` : "";
    return `<tr>
      <td><b>${feature}</b>${aiSourceTag(b.source)}</td>
      <td><select data-ai-bind-first="${feature}">${options(first)}</select>
        <input type="text" class="ai-then" data-ai-bind-rest="${feature}" value="${providersEsc(rest.join(","))}" placeholder="then (optional)" /></td>
      <td class="dim">${chain}${trainsNote}</td>
      <td><label class="providers-check"><input type="checkbox" data-ai-paid="${feature}" ${allowPaid[b.feature] ? "checked" : ""} /> paid calls</label></td>
      <td>${aiUsageCell(aiUsageRows((r) => r.feature === b.feature))}</td>
      <td>
        <button class="btn ghost" data-ai-bind-save="${feature}">Save</button>
        ${b.source === "overridden" ? `<button class="btn ghost" data-ai-reset="binding:${feature}">Reset</button>` : ""}
      </td>
    </tr>`;
  }).join("");
  const el = document.getElementById("ai-uses-list");
  el.innerHTML = `<table class="secrets-list">
    <thead><tr><th>Feature</th><th>Preset, then fallbacks</th><th>Reaches</th><th>Paid</th><th>This month</th><th><span class="np-sr-only">Actions</span></th></tr></thead>
    <tbody>${body}</tbody>
  </table>`;
  el.querySelectorAll("[data-ai-bind-save]").forEach((btn) => btn.addEventListener("click", () => {
    const feature = btn.dataset.aiBindSave;
    const first = el.querySelector(`[data-ai-bind-first="${CSS.escape(feature)}"]`).value;
    const rest = el.querySelector(`[data-ai-bind-rest="${CSS.escape(feature)}"]`).value.split(",")
      .map((s) => s.trim()).filter((s) => s && s !== first);
    aiChange(["bind", feature, [first, ...rest].join(",")], `${feature} now uses ${[first, ...rest].join(" → ")}`);
  }));
  el.querySelectorAll("[data-ai-paid]").forEach((box) => box.addEventListener("change", () => {
    const feature = box.dataset.aiPaid;
    aiChange(box.checked ? ["spend", "allow-paid", feature] : ["spend", "allow-paid", feature, "--off"],
      NPDevI18n.tr(box.checked ? "{feature} may make paid calls" : "{feature} may no longer make paid calls", { feature }));
  }));
  aiBindResets(el);
  aiRenderByProvider();
}

/** Answers "what uses my Gemini key, and what did it cost": features that can reach each provider. */
function aiRenderByProvider() {
  const reach = {};
  aiBindings.forEach((b) => aiChain(b.presets).forEach((p) => {
    (reach[p.provider] = reach[p.provider] || new Set()).add(b.feature);
  }));
  (aiUsage && aiUsage.rows || []).forEach((r) => { reach[r.provider] = reach[r.provider] || new Set(); });
  const body = Object.keys(reach).sort().map((id) => {
    const p = aiProviders.find((x) => x.id === id) || { name: id };
    const [cls, text] = PROVIDERS_SOURCE_BADGE[p.keySource] || ["unset", p.keySource || "?"];
    return `<tr>
      <td><b>${providersEsc(p.name)}</b><div class="dim">${providersEsc(id)}</div></td>
      <td><span class="secrets-badge ${cls}">${text}</span></td>
      <td>${[...reach[id]].map(providersEsc).join(", ") || `<span class="dim">no feature</span>`}</td>
      <td>${aiUsageCell(aiUsageRows((r) => r.provider === id))}</td>
    </tr>`;
  }).join("");
  document.getElementById("ai-by-provider").innerHTML = `<table class="secrets-list">
    <thead><tr><th>Provider</th><th>Key</th><th>Features that may call it</th><th>Calls and cost</th></tr></thead>
    <tbody>${body}</tbody>
  </table>`;
  document.getElementById("ai-usage-since").textContent = aiUsage ? (aiUsage.since || "").slice(0, 10) : "?";
  const unknown = aiUsage && aiUsage.paidCallsWithoutPrice ? ` + ${aiUsage.paidCallsWithoutPrice} paid call(s) of unknown price` : "";
  document.getElementById("ai-usage-total").textContent = aiUsage
    ? `estimated total ${usd(aiUsage.estUsd)}${unknown} · log ${aiUsage.log}` : "";
  const cap = document.getElementById("ai-spend-cap");
  if (document.activeElement !== cap) cap.value = aiSpend && aiSpend.monthlyCapUsd != null ? aiSpend.monthlyCapUsd : "";
}

function aiSaveCap() {
  const value = document.getElementById("ai-spend-cap").value.trim();
  aiChange(["spend", "cap", value || "off"], value ? `monthly cap $${value}` : "monthly cap removed");
}

// ---------------------------------------------------------------------------------------------

async function providersRefresh() {
  const errors = [];
  const load = async (promise, label) => {
    try { return await promise; } catch (error) { errors.push(`${label}: ${error.message || error}`); return null; }
  };
  const [keys, providers, models, presets, bindings, usage, spend, users] = await Promise.all([
    load(providersInvoke("providers_list"), "keys"),
    load(aiRun(["providers"]), "providers"),
    load(aiRun(["models", "--all"]), "models"),
    load(aiRun(["presets"]), "presets"),
    load(aiRun(["bindings"]), "bindings"),
    load(aiRun(["usage"]), "usage"),
    load(aiRun(["spend"]), "spend"),
    load(aiRun(["users", "report"]), "users"),
  ]);
  if (keys) {
    providersRows = keys.providers || [];
    providersRenderStore(keys.store);
  }
  if (providers) aiProviders = providers.providers || [];
  if (models) aiModels = models.models || [];
  if (presets) aiPresets = presets.presets || [];
  if (bindings) aiBindings = bindings.bindings || [];
  if (usage) aiUsage = usage;
  if (spend) aiSpend = spend;
  if (users) {
    providersUsers = users.users || [];
    providersProfiles = users.profiles || [];
    providersRoles = users.roles || [];
    providersModes = users.modes || providersModes;
  }

  providersRenderUsers();
  providersRenderTable();
  providersRenderForm();
  [document.getElementById("ai-models-provider"), document.getElementById("ai-model-provider"),
   document.getElementById("ai-preset-provider")].forEach((select, i) => aiProviderOptions(select, { all: i === 0 }));
  aiRenderModels();
  aiPresetModelOptions(document.getElementById("ai-preset-model").value);
  aiRenderPresets();
  aiRenderUses();
  if (errors.length) providersStatus(`could not load ${errors.join("; ")}`, true);
}

/** One plain sentence under the tabs: what the tab in front is for. */
const AI_TAB_HINT = {
  users: "Each user has its own AI accounts, so one user's free limit is never used up by another.",
  providers: "The AI services, and the key the picked user has for each one.",
  models: "The models each provider offers, with their prices.",
  presets: "A preset is a ready-made choice of provider, model and effort that features can use.",
  uses: "Which feature uses which preset, and what it has cost so far.",
};

function aiShowView(view) {
  document.getElementById("ai-tab-hint").textContent = AI_TAB_HINT[view] || "";
  document.querySelectorAll("#ai-views button").forEach((b) => b.classList.toggle("active", b.dataset.aiView === view));
  document.querySelectorAll("#screen-providers [data-ai-pane]").forEach((pane) => { pane.hidden = pane.dataset.aiPane !== view; });
}

function initProviders() {
  document.querySelectorAll("#ai-views button").forEach((b) => b.addEventListener("click", () => aiShowView(b.dataset.aiView)));
  document.getElementById("providers-refresh").addEventListener("click", () => {
    providersStatus("", false);
    providersRefresh();
  });
  document.getElementById("providers-form-save").addEventListener("click", providersSave);
  document.getElementById("providers-form-id").addEventListener("change", providersFormHint);
  document.getElementById("providers-export-go").addEventListener("click", providersExport);
  document.getElementById("ai-detect-go").addEventListener("click", () => aiDetect(false));
  document.getElementById("ai-prov-add").addEventListener("click", aiAddProvider);
  document.getElementById("ai-models-provider").addEventListener("change", aiRenderModels);
  document.getElementById("ai-models-refresh").addEventListener("click", aiRefreshModels);
  document.getElementById("ai-model-save").addEventListener("click", aiSaveModel);
  document.getElementById("ai-preset-provider").addEventListener("change", () => aiPresetModelOptions(null));
  document.getElementById("ai-preset-save").addEventListener("click", aiSavePreset);
  document.getElementById("ai-spend-cap-save").addEventListener("click", aiSaveCap);
  initUsersTab();
  aiShowView("users");
  providersRefresh();
}

window.__npdevInitProviders = initProviders;
