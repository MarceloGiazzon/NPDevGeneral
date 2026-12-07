// The USERS tab -- who uses NPDev and what each kind of user is for. A window over `npdev ai users` and `npdev ai profiles`
// and nothing else: every change is one CLI command (or a few, in order) followed by a full refresh, so the terminal and
// this tab always agree. The Manager may do everything to users and profiles that the terminal can, except show a key.
//
//   * A PROFILE is a type of user, defined by what it is for (pack, app, check, seed...): its purpose, a default working
//     mode and the AI roles (features) whose work its users pay for.
//   * A USER is one person or account: name, e-mail, working mode and its own provider keys. It belongs to one profile or to
//     none (generic).
//
// LIGHT BY DESIGN (a person who has never seen this must not meet everything at once): the tab shows who the users are, then ONE
// card for the picked user (profile, e-mail, which keys, what it is used for) with the next step as the main button. The forms
// open only on Edit / New and close on Save / Cancel; the profiles are folded away; ids are made from names; the working mode
// sits under "More options".
//
// Keys are never typed or shown here: a user's keys go through the KEYS tab (`providers add --account <user>`), and the only
// thing this tab says about them is which providers have one. The state (`providersUsers`, `providersProfiles`,
// `providersRoles`, `providersModes`, the picked user `providersUser`) lives in providers.js, which reads
// `npdev ai users report` once for both tabs.
//
// Free text always travels as `--name=<value>` (one argument): a value that begins with a dash can then never be taken for
// a flag, and the Manager's allow-list (main.rs, ai_command_allowed) can refuse every `--k...` flag without looking at values.

let usersFormOpen = false;       // the user form is showing (after EDIT or NEW USER)
let usersFormNew = false;        // true after NEW USER: the user form creates instead of editing the picked user
let usersFormFor = null;         // what the user form was last filled for, so a refresh never wipes what is being typed
let usersProfileOpen = false;    // the profile form is showing (after Edit on a profile or NEW PROFILE)
let usersProfileEditing = "";    // the profile loaded in the profile form; "" is a new one
let usersProfileFormFor = null;  // the same, for the profile form

/** A plain name for each role (a feature): who the work is for. Unknown roles show their own name. */
const USERS_ROLE_HELP = {
  prompter: "Prompter",
  "scrap-assistant": "Scrap assistant",
  bench: "Benchmark (writing packs)",
  review: "AI review",
  tester: "AI tester",
};

function usersRoleName(role) {
  return USERS_ROLE_HELP[role] || role;
}

function usersEl(id) {
  return document.getElementById(id);
}

function usersSentence(text) {
  return Object.assign(document.createElement("span"), { textContent: text });
}

/** An id the CLI accepts (1-32 of a-z, 0-9, '-' or '_', starting with a letter or digit), made from a name. */
function usersSlug(text) {
  return text.toLowerCase().normalize("NFD").replace(/[̀-ͯ]/g, "").replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "").slice(0, 32).replace(/-+$/, "");
}

/** `<option>`s for a select, keeping the choice that was made if it is still offered. */
function usersFillSelect(select, choices) {
  const previous = select.value;
  select.replaceChildren(...choices.map(([value, label]) => Object.assign(document.createElement("option"), { value, textContent: label })));
  if (choices.some(([value]) => value === previous)) select.value = previous;
}

function usersTabRender() {
  usersTabRenderDetail();
  usersFillSelect(usersEl("users-form-profile"), [["", "(generic: no profile)"]]
    .concat(providersProfiles.map((p) => [p.id, p.displayName])));
  usersFillSelect(usersEl("users-form-mode"), [["", "(the profile's, else the default)"]].concat(providersModes.ids.map((m) => [m, m])));
  usersFillSelect(usersEl("users-profile-mode"), [["", "(none: the default)"]].concat(providersModes.ids.map((m) => [m, m])));
  usersTabFillUserForm();
  usersTabRenderProfiles();
  usersTabFillProfileForm();
}

// ---------------------------------------------------------------------------------------------
// The picked user: one card
// ---------------------------------------------------------------------------------------------

/** The providers (by name) a user -- or the main key, for null -- has a key for. */
function usersKeyNames(person) {
  const has = (source) => source === "vault" || source === "env";
  const name = (id) => (aiProviders.find((p) => p.id === id) || {}).name || id;
  return person
    ? person.services.filter((s) => has(s.keySource)).map((s) => name(s.provider))
    : aiProviders.filter((p) => p.keyEnvVar && has(p.keySource)).map((p) => p.name || p.id);
}

function usersTabRenderDetail() {
  const person = providersUserRow();
  const keys = usersKeyNames(person);
  const fact = (label, value) => [Object.assign(document.createElement("dt"), { textContent: label }),
    Object.assign(document.createElement("dd"), { textContent: value })];
  const list = document.createElement("dl");
  const parts = [list];
  if (person) {
    const used = person.aiRoles.map(usersRoleName);
    list.append(...fact("Profile", person.profileName || "Generic (no profile)"), ...fact("E-mail", person.email || "not set"),
      ...fact("Keys", keys.length ? keys.join(", ") : "none yet"), ...fact("Used for", used.length ? used.join(", ") : "nothing yet"));
  } else {
    parts.unshift(Object.assign(document.createElement("p"), { textContent: "The main key is not a user: it pays when no user and no profile applies." }));
    list.append(...fact("Keys", keys.length ? keys.join(", ") : "none yet"));
  }
  usersEl("users-detail-name").textContent = person ? person.displayName : "Main key";
  usersEl("users-user-info").replaceChildren(...parts);
  // the next step is the main button: no key yet -> add one
  const keysButton = usersEl("users-open-keys");
  keysButton.textContent = keys.length ? "MANAGE KEYS…" : "ADD A KEY…";
  keysButton.classList.toggle("ghost", keys.length > 0);
  usersEl("users-edit").hidden = !person;
  usersEl("users-form-delete").hidden = !person;
}

// ---------------------------------------------------------------------------------------------
// The user form (opens on EDIT / NEW USER)
// ---------------------------------------------------------------------------------------------

function usersTabFillUserForm() {
  const person = providersUserRow();
  const editing = !!person && !usersFormNew;
  usersEl("users-form-panel").hidden = !usersFormOpen;
  if (!usersFormOpen) {
    usersFormFor = null;           // the next time it opens it is filled again
    return;
  }
  const key = editing ? person.user : "(new)";
  usersEl("users-form-title").textContent = editing ? "EDIT USER" : "NEW USER";
  usersEl("users-form-note").textContent = editing
    ? NPDevI18n.tr("Editing {name}.", { name: person.displayName })
    : NPDevI18n.tr("Give it a name. Pick a profile if it has a clear purpose; its keys go in the KEYS tab.");
  usersEl("users-form-id").disabled = editing;
  if (usersFormFor === key) return;
  usersFormFor = key;
  usersEl("users-form-id").value = editing ? person.user : "";
  usersEl("users-form-name").value = editing ? person.displayName : "";
  usersEl("users-form-email").value = editing && person.email ? person.email : "";
  usersEl("users-form-profile").value = editing && person.profile ? person.profile : "";
  usersEl("users-form-mode").value = editing && person.mode ? person.mode : "";
}

function usersTabOpenUserForm(isNew) {
  usersFormNew = isNew;
  usersFormOpen = true;
  usersFormFor = null;
  usersTabFillUserForm();
  usersEl("users-form-name").focus();
}

function usersTabCloseUserForm() {
  usersFormOpen = false;
  usersFormNew = false;
  usersTabFillUserForm();
}

/** Run the CLI commands in order, then refresh. A step that fails leaves the earlier ones done, so the refresh comes first. */
async function usersTabRun(steps, done, select) {
  try {
    for (const args of steps) await aiRun(args);
  } catch (error) {
    await providersRefresh();
    providersStatus(`${steps[0].slice(0, 2).join(" ")} failed: ${error.message || error}`, true);
    return;
  }
  if (select !== undefined) providersUser = select;
  usersFormOpen = false;         // done: both forms close and are filled again from what the CLI now says
  usersFormNew = false;
  usersProfileOpen = false;
  usersFormFor = null;
  usersProfileFormFor = null;
  providersStatus(done, false);
  await providersRefresh();
}

function usersTabSaveUser() {
  const value = (id) => usersEl(id).value.trim();
  const person = providersUserRow();
  const editing = !!person && !usersFormNew;
  const name = value("users-form-name");
  const id = editing ? person.user : (value("users-form-id") || usersSlug(name));
  if (!id) {
    providersStatus("a user needs a name", true);
    return;
  }
  const args = ["users", editing ? "set" : "add", id];
  if (name) args.push(`--name=${name}`);
  if (value("users-form-email")) args.push(`--email=${value("users-form-email")}`);
  else if (editing) args.push("--clear-email");
  if (value("users-form-profile")) args.push(`--profile=${value("users-form-profile")}`);
  else if (editing) args.push("--generic");
  if (value("users-form-mode")) args.push(`--mode=${value("users-form-mode")}`);
  else if (editing) args.push("--clear-mode");
  usersTabRun([args], NPDevI18n.tr(editing ? "saved user {name}" : "added user {name}", { name: name || id }), id);
}

function usersTabDeleteUser() {
  const person = providersUserRow();
  if (!person) return;
  if (!confirm(NPDevI18n.tr("Delete {name}? The keys stored for this user are removed from the key store too.", { name: person.displayName }))) return;
  usersTabRun([["users", "remove", person.user]], NPDevI18n.tr("deleted user {name}", { name: person.displayName }), "");
}

// ---------------------------------------------------------------------------------------------
// Profiles (folded away until asked for)
// ---------------------------------------------------------------------------------------------

function usersTabRenderProfiles() {
  const host = usersEl("users-profiles-list");
  if (!providersProfiles.length) {
    host.innerHTML = `<p class="dim">${providersEsc("No profiles yet. Add one with + NEW PROFILE.")}</p>`;
    return;
  }
  const nameOf = (id) => (providersUsers.find((u) => u.user === id) || {}).displayName || id;
  const body = providersProfiles.map((p) => {
    const id = providersEsc(p.id);
    const roles = p.aiRoles.length
      ? p.aiRoles.map((r) => `<span class="users-chip" title="${providersEsc(r)}">${providersEsc(usersRoleName(r))}</span>`).join(" ")
      : `<span class="dim">nothing yet</span>`;
    const members = p.users.length ? p.users.map((u) => providersEsc(nameOf(u))).join(", ") : `<span class="dim">no users yet</span>`;
    return `<tr>
      <td><b>${providersEsc(p.displayName)}</b>${p.purpose ? `<div class="dim">${providersEsc(p.purpose)}</div>` : ""}</td>
      <td>${roles}</td>
      <td>${members}</td>
      <td>
        <button class="btn ghost" data-users-profile-edit="${id}">Edit</button>
        <button class="btn ghost" data-users-profile-delete="${id}">Delete</button>
      </td>
    </tr>`;
  }).join("");
  host.innerHTML = `<table class="secrets-list">
    <thead><tr><th>Profile</th><th>Used for</th><th>Users</th><th><span class="np-sr-only">Actions</span></th></tr></thead>
    <tbody>${body}</tbody>
  </table>`;
  host.querySelectorAll("[data-users-profile-edit]").forEach((btn) =>
    btn.addEventListener("click", () => usersTabOpenProfileForm(btn.dataset.usersProfileEdit)));
  host.querySelectorAll("[data-users-profile-delete]").forEach((btn) =>
    btn.addEventListener("click", () => usersTabDeleteProfile(btn.dataset.usersProfileDelete)));
}

function usersTabFillProfileForm() {
  usersEl("users-profile-panel").hidden = !usersProfileOpen;
  if (!usersProfileOpen) {
    usersProfileFormFor = null;
    return;
  }
  const profile = providersProfiles.find((p) => p.id === usersProfileEditing) || null;
  if (!profile) usersProfileEditing = "";
  const key = profile ? profile.id : "(new)";
  usersEl("users-profile-note").textContent = profile
    ? NPDevI18n.tr("Editing profile {name}.", { name: profile.displayName })
    : NPDevI18n.tr("A new profile: say what this type of user is for and which AI work its users pay for.");
  usersEl("users-profile-id").disabled = !!profile;
  if (usersProfileFormFor === key) return;
  usersProfileFormFor = key;
  usersEl("users-profile-id").value = profile ? profile.id : "";
  usersEl("users-profile-name").value = profile ? profile.displayName : "";
  usersEl("users-profile-purpose").value = profile ? profile.purpose : "";
  usersEl("users-profile-mode").value = profile && profile.mode ? profile.mode : "";
  usersEl("users-profile-roles").replaceChildren(...providersRoles.map((role) => {
    const holder = providersProfiles.find((p) => p.id !== (profile && profile.id) && p.aiRoles.includes(role));
    const label = document.createElement("label");
    label.className = "users-role";
    label.title = role;
    const box = Object.assign(document.createElement("input"), { type: "checkbox", value: role, checked: !!profile && profile.aiRoles.includes(role) });
    label.append(box, " ", usersSentence(usersRoleName(role)));
    if (holder) label.append(" ", Object.assign(usersSentence(`now with ${holder.displayName}`), { className: "dim" }));
    return label;
  }));
}

/** Open the profile form for the profile `id`, or for a new one when `id` is empty. */
function usersTabOpenProfileForm(id) {
  usersProfileEditing = id;
  usersProfileOpen = true;
  usersProfileFormFor = null;
  usersTabFillProfileForm();
  usersEl("users-profile-name").focus();
}

function usersTabCloseProfileForm() {
  usersProfileOpen = false;
  usersTabFillProfileForm();
}

function usersTabSaveProfile() {
  const value = (id) => usersEl(id).value.trim();
  const name = value("users-profile-name");
  const editing = usersProfileEditing;
  const id = editing || value("users-profile-id") || usersSlug(name);
  if (!id) {
    providersStatus("a profile needs a name", true);
    return;
  }
  const existing = editing ? providersProfiles.find((p) => p.id === id) || null : null;
  const args = ["profiles", editing ? "set" : "add", id];
  if (name) args.push(`--name=${name}`);
  args.push(`--purpose=${value("users-profile-purpose")}`);
  if (value("users-profile-mode")) args.push(`--mode=${value("users-profile-mode")}`);
  else if (editing) args.push("--clear-mode");
  const steps = [args];
  const has = new Set(existing ? existing.aiRoles : []);
  usersEl("users-profile-roles").querySelectorAll("input").forEach((box) => {
    const role = box.value;
    if (box.checked && !has.has(role)) {
      // A role has one owner: ticking one that another profile holds takes it from that profile first.
      if (providersProfiles.some((p) => p.id !== id && p.aiRoles.includes(role))) steps.push(["profiles", "unassign", role]);
      steps.push(["profiles", "assign", id, role]);
    } else if (!box.checked && has.has(role)) {
      steps.push(["profiles", "unassign", role]);
    }
  });
  usersTabRun(steps, NPDevI18n.tr(editing ? "saved profile {name}" : "added profile {name}", { name: name || id }));
}

function usersTabDeleteProfile(id) {
  const profile = providersProfiles.find((p) => p.id === id);
  if (!profile) return;
  const text = profile.users.length
    ? NPDevI18n.tr("Delete profile {name}? Its {n} user(s) become generic: they keep their keys but stop paying for its AI work.",
      { name: profile.displayName, n: profile.users.length })
    : NPDevI18n.tr("Delete profile {name}?", { name: profile.displayName });
  if (!confirm(text)) return;
  if (usersProfileEditing === id) usersProfileEditing = "";
  usersTabRun([["profiles", "remove", id, "--detach"]], NPDevI18n.tr("deleted profile {name}", { name: profile.displayName }));
}

function initUsersTab() {
  usersEl("users-new").addEventListener("click", () => usersTabOpenUserForm(true));
  usersEl("users-edit").addEventListener("click", () => usersTabOpenUserForm(false));
  usersEl("users-open-keys").addEventListener("click", () => aiShowView("providers"));
  usersEl("users-form-save").addEventListener("click", usersTabSaveUser);
  usersEl("users-form-cancel").addEventListener("click", usersTabCloseUserForm);
  usersEl("users-form-delete").addEventListener("click", usersTabDeleteUser);
  usersEl("users-profile-save").addEventListener("click", usersTabSaveProfile);
  usersEl("users-profile-new").addEventListener("click", () => usersTabOpenProfileForm(""));
  usersEl("users-profile-cancel").addEventListener("click", usersTabCloseProfileForm);
}
