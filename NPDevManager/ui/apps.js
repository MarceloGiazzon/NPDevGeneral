// Apps screen, three things:
//   * NPDevStage: one line saying which step creating or building an app is on, and how long it has taken.
//   * NPDevApps: the starter apps New app offers, and the "What to try first" guide they come with.
//   * Rename, Duplicate, Backups and Delete for an app in the list. What each one touches is decided in Rust
//     (app_manage.rs, app_backups.rs); this file only asks, shows what will happen in plain words, and says what
//     happened.

(function () {
  "use strict";

  const call = (name, args) => window.__TAURI__.core.invoke(name, args);
  const tr = (text, params) => window.NPDevI18n.tr(text, params);
  const byId = (id) => document.getElementById(id);

  // -------------------------------------------------------------------------------------------
  // The step-and-time line. The step name is announced by screen readers, the ticking clock is not.
  // -------------------------------------------------------------------------------------------

  function clock(started) {
    const seconds = Math.floor((Date.now() - started) / 1000);
    return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`;
  }

  function stageLine(id) {
    let timer = null;
    let started = 0;
    const part = (name) => byId(id).querySelector(`.stage-${name}`);
    const stopTimer = () => {
      clearInterval(timer);
      timer = null;
      byId(id).removeAttribute("data-busy");
    };
    const line = {
      // Starts the clock if it is not already running; a new step keeps the same clock.
      show(text) {
        const el = byId(id);
        if (!timer) {
          started = Date.now();
          timer = setInterval(() => (part("time").textContent = tr("{time} elapsed", { time: clock(started) })), 1000);
        }
        el.hidden = false;
        el.setAttribute("data-busy", "true");
        part("name").textContent = text;
        part("time").textContent = tr("{time} elapsed", { time: clock(started) });
      },
      finish(text) {
        if (!timer) return;
        part("name").textContent = text;
        part("time").textContent = tr("it took {time}", { time: clock(started) });
        stopTimer();
      },
      hide() {
        stopTimer();
        byId(id).hidden = true;
      },
      busy: () => timer !== null,
    };
    return line;
  }

  window.NPDevStage = {
    create: stageLine("new-app-progress"),
    run: stageLine("run-progress"),
  };

  // -------------------------------------------------------------------------------------------
  // The dialog shared by the three actions.
  // -------------------------------------------------------------------------------------------

  let open = null; // { render, busy }

  function el(tag, attrs, ...children) {
    const node = document.createElement(tag);
    for (const [key, value] of Object.entries(attrs || {})) {
      if (key === "text") node.textContent = value;
      else if (value !== null && value !== undefined) node.setAttribute(key, value);
    }
    node.append(...children.filter((c) => c !== null && c !== undefined));
    return node;
  }

  // A folder or a name the person owns: shown as written, never translated.
  const own = (text) => el("code", { class: "app-path", translate: "no", text });

  function dialog() {
    let node = byId("app-dialog");
    if (!node) {
      node = el("dialog", { id: "app-dialog", class: "app-dialog", "aria-labelledby": "app-dialog-title" });
      node.addEventListener("cancel", (event) => {
        if (open && open.busy) event.preventDefault();
        else open = null;
      });
      document.body.append(node);
    }
    return node;
  }

  function close() {
    open = null;
    const node = byId("app-dialog");
    if (node && node.open) node.close();
  }

  function show(render) {
    open = { render, busy: false };
    const node = dialog();
    paint();
    if (!node.open) node.showModal();
    const first = node.querySelector("input") || node.querySelector("button");
    if (first) first.focus();
  }

  function paint() {
    if (!open) return;
    const node = dialog();
    node.textContent = "";
    node.append(...open.render().filter(Boolean));
  }
  document.addEventListener("npdev:lang-changed", paint);

  const REASONS = {
    "not-listed": "This app is no longer in your list.",
    "name-empty": "Type a name.",
    "name-invalid": "That name cannot be used. Use letters, numbers, spaces or dashes.",
    "name-taken": "Another app in your list already has that name.",
    "target-exists": "A folder with that name is already there. Pick another name.",
    running: "This app is running. Stop it first, then try again.",
    "in-use": "A program is using files of this app, so nothing was deleted. Close it or stop the app, then try again.",
    "unsafe-folder": "Nothing was deleted: this folder is too close to the top of the disk to be removed safely.",
    "protected-folder": "Nothing was deleted: this folder also holds other things of yours.",
    "inside-npdev": "Nothing was deleted: this folder is part of NPDev itself.",
    "holds-another-app": "Nothing was deleted: another app from your list is inside this folder.",
    "inside-another-app": "Nothing was deleted: this folder is inside another app from your list.",
    "left-aside": "Nothing was deleted, but a folder could not get its old name back. Rename it by hand:",
    "linked-folder": "Nothing was deleted: this folder is a shortcut to a folder somewhere else.",
    "not-an-app": "Nothing was deleted: this folder does not look like an NPDev app.",
    "confirm-mismatch": "The name you typed does not match.",
    "copy-failed": "The copy could not be made. Nothing was changed.",
    "not-built": "Build and start this app once. Then you can make a backup.",
    "backup-failed": "The backup could not be made. Nothing was saved.",
    "nothing-to-copy": "There is nothing to copy: this app has no records in a database.",
  };

  // The sentence for a refusal, with the folder or message it is about on its own line.
  function problem(answer) {
    if (!answer) return null;
    const sentence = REASONS[answer.reason];
    const withDetail = ["in-use", "copy-failed", "backup-failed", "holds-another-app", "inside-another-app", "left-aside", "linked-folder"];
    const detail = withDetail.includes(answer.reason) || !sentence
      ? answer.detail
      : "";
    return el("p", { class: "app-problem", role: "alert" }, el("span", { text: sentence ? tr(sentence) : "" }), detail ? own(detail) : null);
  }

  const buttons = (...children) => el("div", { class: "app-dialog-row" }, ...children);
  function button(label, attrs, onClick) {
    const node = el("button", Object.assign({ type: "button", text: label }, attrs));
    node.addEventListener("click", onClick);
    return node;
  }
  // While something is being done the dialog cannot be closed: the work goes on and reports into it.
  const locked = () => (open && open.busy ? "" : null);
  const cancel = (label) => button(label || tr("Cancel"), { "data-app-cancel": "", disabled: locked() }, close);

  function notice(text) {
    const node = byId("apps-notice");
    node.textContent = text;
    node.hidden = !text;
  }

  const sameFolder = (a, b) => window.NPDevWorkspace.matches({ directory: a }, b);

  async function refreshAfterChange() {
    await refreshAppList();
    await refreshDoctorAppPicker();
  }

  // Keeps the rest of the window from pointing at an app that was renamed or removed.
  async function followWorkspace(directory, newName) {
    const workspace = window.NPDevWorkspace;
    const current = workspace.current();
    if (!current || !(sameFolder(current.directory, directory) || sameFolder(current.appDir, directory))) return;
    if (newName === null) workspace.clear();
    else await workspace.select(Object.assign({}, current, { name: newName }));
  }

  // -------------------------------------------------------------------------------------------
  // Rename
  // -------------------------------------------------------------------------------------------

  function renameDialog(directory, name) {
    const state = { value: name, refused: null };
    const save = async () => {
      open.busy = true;
      paint();
      let answer;
      try {
        answer = await call("app_rename", { appDir: directory, newName: state.value });
      } catch (err) {
        answer = { ok: false, detail: String(err) };
      }
      open.busy = false;
      if (!answer.ok) {
        state.refused = answer;
        return paint();
      }
      close();
      await refreshAfterChange();
      await followWorkspace(directory, answer.name);
      notice(tr("Renamed to {name}.", { name: answer.name }));
    };
    show(() => {
      const input = el("input", { type: "text", id: "app-rename-input", maxlength: "64", value: state.value });
      input.addEventListener("input", () => (state.value = input.value));
      input.addEventListener("keydown", (e) => e.key === "Enter" && !open.busy && save());
      return [
        el("h2", { id: "app-dialog-title", text: tr("Rename {name}", { name }) }),
        el("label", { class: "app-dialog-field" }, el("span", { text: tr("New name") }), input),
        el("p", { class: "field-hint", text: tr("Only the name shown in this Manager changes. The folder on disk keeps its old name.") }),
        problem(state.refused),
        buttons(cancel(), button(tr("Save"), { class: "primary", id: "app-dialog-go", disabled: open.busy ? "" : null }, save)),
      ];
    });
  }

  // -------------------------------------------------------------------------------------------
  // Duplicate
  // -------------------------------------------------------------------------------------------

  async function duplicateDialog(directory) {
    const found = await call("app_copy_info", { appDir: directory });
    if (!found.ok) {
      return show(() => [
        el("h2", { id: "app-dialog-title", text: tr("This app cannot be copied") }),
        problem(found),
        buttons(cancel(tr("Close"))),
      ]);
    }
    const info = found.info;
    const server = info.serverDatabase;
    const separator = info.parent.includes("\\") ? "\\" : "/";
    const parent = info.parent.replace(/[\\/]+$/, "");
    const state = { value: `${found.name}-copy`.replace(/[<>:"/\\|?*]+/g, "-"), refused: null };
    const target = () => `${parent}${separator}${state.value.trim()}`;
    const make = async () => {
      open.busy = true;
      paint();
      let answer;
      try {
        answer = await call("app_duplicate", { appDir: directory, newName: state.value });
      } catch (err) {
        answer = { ok: false, reason: "copy-failed", detail: String(err) };
      }
      open.busy = false;
      if (!answer.ok) {
        state.refused = answer;
        return paint();
      }
      close();
      await refreshAfterChange();
      notice(tr("Copy {name} is ready. It is in the list and starts with no records.", { name: answer.name }));
    };
    show(() => {
      const where = own(target());
      const input = el("input", { type: "text", id: "app-duplicate-input", maxlength: "64", value: state.value });
      input.addEventListener("input", () => {
        state.value = input.value;
        where.textContent = target();
      });
      input.addEventListener("keydown", (e) => e.key === "Enter" && !open.busy && make());
      return [
        el("h2", { id: "app-dialog-title", text: tr("Duplicate {name}", { name: found.name }) }),
        el("label", { class: "app-dialog-field" }, el("span", { text: tr("Name of the copy") }), input),
        el("p", { class: "field-hint" }, el("span", { text: tr("The copy is created in:") }), " ", where),
        el("p", { text: tr("The copy gets your app's design: the model, the settings and the parts.") }),
        el("p", { text: tr("It does not get the records people typed in, passwords and keys, logs, the built app or the change history.") }),
        server
          ? el("p", {
              class: "app-warning",
              text: tr("The original uses a {engine} database server. The copy gets its own built-in database instead, so the two never share records.", { engine: server.engine }),
            })
          : null,
        problem(state.refused),
        buttons(cancel(), button(open.busy ? tr("Copying…") : tr("Create the copy"), { class: "primary", id: "app-dialog-go", disabled: open.busy ? "" : null }, make)),
      ];
    });
  }

  // -------------------------------------------------------------------------------------------
  // Delete
  // -------------------------------------------------------------------------------------------

  const ITEM_TEXT = {
    wrapper: "The app's whole folder",
    design: "Your app's design (the model, the settings, the parts and the change history)",
    built: "The built app, with its data folder, keys and logs",
    artifact: "Files NPDev generated",
  };

  function size(bytes) {
    if (bytes < 1024 * 1024) return `${Math.max(1, Math.round(bytes / 1024))} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  }

  async function deleteDialog(directory) {
    let found = await call("app_delete_plan", { appDir: directory });
    const state = { value: "", refused: null };

    const remove = async () => {
      if (state.value.trim() !== found.name) return;
      open.busy = true;
      paint();
      let answer;
      try {
        answer = await call("app_delete", { appDir: directory, typedName: state.value });
      } catch (err) {
        answer = { ok: false, detail: String(err) };
      }
      open.busy = false;
      if (!answer.ok) {
        state.refused = answer;
        return paint();
      }
      close();
      const runDir = byId("run-app-dir");
      if (sameFolder(runDir.value, directory)) {
        runDir.value = "";
        window.NPDevStage.run.hide();
      }
      byId("new-app-start-btn").hidden = true;
      byId("new-app-guide-btn").hidden = true;
      window.NPDevStage.create.hide();
      byId("new-app-status").textContent = "";
      await followWorkspace(directory, null);
      await refreshAfterChange();
      notice(
        answer.left.length
          ? tr("{name} was deleted, but some files could not be removed. Delete this folder by hand: {paths}", { name: found.name, paths: answer.left.join(", ") })
          : tr("{name} was deleted.", { name: found.name }),
      );
    };

    const checkAgain = async () => {
      found = await call("app_delete_plan", { appDir: directory });
      state.refused = null;
      paint();
    };

    show(() => {
      if (!found.ok) {
        return [el("h2", { id: "app-dialog-title", text: tr("This app cannot be deleted") }), problem(found), buttons(cancel(tr("Close")))];
      }
      const { name, running, plan } = found;
      const title = el("h2", { id: "app-dialog-title", text: tr("Delete {name}?", { name }) });
      if (running) {
        return [
          title,
          el("p", { class: "app-warning", text: tr(REASONS.running) }),
          buttons(cancel(tr("Close")), button(tr("Check again"), { class: "primary" }, checkAgain)),
        ];
      }
      const data = plan.dataFolders;
      const files = data.reduce((sum, d) => sum + d.files, 0);
      const bytes = data.reduce((sum, d) => sum + d.bytes, 0);
      const input = el("input", { type: "text", id: "app-delete-input", autocomplete: "off", spellcheck: "false", value: state.value });
      const go = button(open.busy ? tr("Deleting…") : tr("Delete the app"), { class: "destructive", id: "app-dialog-go" }, remove);
      const sync = () => (go.disabled = open.busy || state.value.trim() !== name);
      input.addEventListener("input", () => {
        state.value = input.value;
        sync();
      });
      sync();
      return [
        title,
        plan.missing
          ? el("p", { text: tr("The app's folder is no longer there. Deleting only takes the app off your list.") })
          : el("p", { text: tr("This cannot be undone. These folders are removed from this computer:") }),
        el("ul", { class: "app-items" }, ...plan.items.map((item) => el("li", null, el("strong", { text: tr(ITEM_TEXT[item.what]) }), own(item.path)))),
        data.length
          ? el("p", { class: "app-warning" },
              el("strong", { text: tr("Every record people typed into this app is lost.") }), " ",
              el("span", { text: tr("The data folder holds {files} files ({size}).", { files, size: size(bytes) }) }))
          : null,
        plan.serverDatabase
          ? el("p", {
              class: "app-warning",
              text: tr("This app keeps its records in a {engine} database server. Those records are not deleted and stay on the server.", { engine: plan.serverDatabase.engine }),
            })
          : null,
        plan.updateBackups
          ? el("p", { class: "field-hint", text: tr("The copies saved before updates are inside the data folder and are removed with it.") })
          : null,
        plan.backupsKept
          ? el("p", null, el("span", { text: tr("The backups you made are kept here:") }), " ", own(plan.backupsKept))
          : null,
        plan.kept.length
          ? el("div", null, el("p", { text: tr("These stay, because they may not belong to this app:") }),
              el("ul", { class: "app-items" }, ...plan.kept.map((path) => el("li", null, own(path)))))
          : null,
        el("label", { class: "app-dialog-field" }, el("span", { text: tr("To confirm, type the app's name: {name}", { name }) }), input),
        problem(state.refused),
        buttons(cancel(), go),
      ];
    });
  }

  // -------------------------------------------------------------------------------------------
  // Backups. A copy made here is `npdev db export` (the Data screen's command); bringing one back is that screen.
  // -------------------------------------------------------------------------------------------

  const when = (iso) => (iso ? new Date(iso).toLocaleString(window.NPDevI18n.lang) : tr("Date unknown"));

  async function backupsDialog(directory) {
    let found = await call("app_backups_list", { appDir: directory });
    const state = { refused: null, made: false };

    const reload = async () => {
      found = await call("app_backups_list", { appDir: directory });
    };

    const make = async () => {
      open.busy = true;
      state.refused = null;
      state.made = false;
      paint();
      let answer;
      try {
        answer = await call("app_backup_now", { appDir: directory });
        await reload();
      } catch (err) {
        answer = { ok: false, reason: "backup-failed", detail: String(err) };
      }
      open.busy = false;
      if (answer.ok) state.made = true;
      else state.refused = answer;
      paint();
    };

    // The Data screen, with this app chosen and this folder already filled in. Nothing is brought in until
    // the person checks and confirms there.
    const bringBack = async (path) => {
      close();
      await window.NPDevWorkspace.open({ name: found.name, directory }, "dbio");
      byId("dbio-import-in").value = path;
      byId("dbio-import-format").value = "csv";
    };

    const row = (backup) => {
      const manual = backup.kind === "manual";
      return el("li", null,
        el("strong", { translate: "no", text: when(backup.madeAt) }), " ",
        el("span", { text: manual ? tr("Made by you") : tr("Made before an update") }), " ",
        el("span", { class: "field-hint", text: tr("{files} files ({size})", { files: backup.files, size: size(backup.bytes) }) }),
        own(backup.path),
        buttons(
          button(tr("Open folder"), {}, () => call("open_folder", { path: backup.path }).catch((err) => notice(String(err)))),
          manual ? button(tr("Bring back…"), { disabled: locked() }, () => bringBack(backup.path)) : null,
        ));
    };

    show(() => {
      if (!found.ok) {
        return [el("h2", { id: "app-dialog-title", text: tr("Backups") }), problem(found), buttons(cancel(tr("Close")))];
      }
      const { name, ready, backups } = found;
      return [
        el("h2", { id: "app-dialog-title", text: tr("Backups of {name}", { name }) }),
        el("p", { text: tr("A backup is a copy of the records in your app's lists, saved as spreadsheet files (CSV). The app's design is not in it, and neither is what NPDev keeps for itself, such as comments and history.") }),
        ready ? null : el("p", { class: "app-warning", text: tr(REASONS["not-built"]) }),
        buttons(button(open.busy ? tr("Copying…") : tr("Make a backup now"), { class: "primary", id: "app-dialog-go", disabled: open.busy || !ready ? "" : null }, make)),
        state.made ? el("p", { role: "status", text: tr("The backup is ready.") }) : null,
        problem(state.refused),
        backups.length
          ? el("ul", { class: "app-items app-backups" }, ...backups.map(row))
          : el("p", { class: "field-hint", text: tr("There are no backups yet.") }),
        backups.some((b) => b.kind === "manual")
          ? el("p", { class: "field-hint", text: tr("Bringing records back adds them to the app. It does not replace what is there.") })
          : null,
        buttons(cancel(tr("Close"))),
      ];
    });
  }

  // -------------------------------------------------------------------------------------------
  // Starter apps: New app's "Start from", and the guide (STARTER.md) a starter app comes with. Which starters
  // exist is the CLI's answer (`npdev init --list`); only the plain words for them are here.
  // -------------------------------------------------------------------------------------------

  const BASIC = { id: "", label: "Basic", about: "Two lists to start from: customers and orders." };
  const STARTER_WORDS = {
    "starter-appointments": { label: "Appointments", about: "Bookings for a salon or a small clinic: clients, services, staff and a diary." },
    "starter-field-service": { label: "Field service", about: "For people who go out to fix things: customers, technicians, jobs and parts." },
    "starter-shop": { label: "Small shop", about: "Products, customers, orders and stock. Shipping an order takes the items out of stock." },
  };
  let chosen = "";

  function starterWords(starter) {
    if (STARTER_WORDS[starter.id]) return STARTER_WORDS[starter.id];
    // A starter newer than this Manager: its own name and the CLI's description.
    const name = starter.id.replace(/^starter-/, "").replace(/-/g, " ");
    return { label: name.charAt(0).toUpperCase() + name.slice(1), about: starter.description || "" };
  }

  function drawStarters(choices) {
    const group = byId("new-app-start-from");
    group.hidden = choices.length === 0;
    if (!choices.some((c) => c.id === chosen)) chosen = "";
    const about = () => {
      const picked = choices.find((c) => c.id === chosen);
      byId("new-app-starter-about").textContent = picked ? picked.about : "";
    };
    byId("new-app-starters").replaceChildren(
      ...choices.map((choice) => {
        const input = el("input", { type: "radio", name: "new-app-starter", value: choice.id });
        input.checked = choice.id === chosen;
        input.addEventListener("change", () => {
          chosen = choice.id;
          about();
        });
        return el("label", { class: "starter-choice" }, input, el("span", { text: choice.label }));
      }),
    );
    about();
  }

  // An NPDev without starters (or without `init --list`) offers no choice: the basic app is always there.
  async function loadStarters() {
    let found = [];
    try {
      found = await call("list_starters");
    } catch (err) {
      found = [];
    }
    if (!Array.isArray(found) || found.length === 0) return drawStarters([]);
    drawStarters([BASIC, ...found.map((s) => Object.assign({ id: s.id }, starterWords(s)))]);
  }

  // Back to the basic app, for the next New app.
  function resetStarter() {
    chosen = "";
    const first = byId("new-app-starters").querySelector('input[value=""]');
    if (first) first.click();
  }

  // STARTER.md is shown as written; i18n/starter-guides.<lang>.json translates it block by block, keyed by the
  // English block, so a sentence that changes shows in English until it is translated. The terminal commands
  // (from the first command block to the next heading) are left out: this window does those steps itself.
  function guideBlocks(markdown) {
    const blocks = [];
    let current = null;
    let fenced = false;
    let skipping = false;
    const flush = () => {
      if (current) blocks.push(current);
      current = null;
    };
    for (const line of String(markdown).replace(/\r\n?/g, "\n").split("\n")) {
      if (/^\s*\x60{3}/.test(line)) {
        flush();
        fenced = !fenced;
        skipping = true;
        continue;
      }
      if (fenced) continue;
      const heading = /^(#{1,6})\s+(.*)$/.exec(line);
      if (heading) {
        flush();
        skipping = false;
        blocks.push({ kind: heading[1].length === 1 ? "title" : "h", text: heading[2].trim() });
        continue;
      }
      if (skipping) continue;
      const item = /^\s*(\d+\.|[-*])\s+(.*)$/.exec(line);
      if (item) {
        flush();
        current = { kind: item[1].endsWith(".") ? "ol" : "ul", text: item[2].trim() };
      } else if (!line.trim()) {
        flush();
      } else if (current) {
        current.text += ` ${line.trim()}`;
      } else {
        current = { kind: "p", text: line.trim() };
      }
    }
    flush();
    return blocks;
  }

  // Bold and code spans only (\x60 is the backtick); everything else is text.
  function inline(text) {
    const nodes = [];
    let at = 0;
    for (const match of text.matchAll(/\*\*(.+?)\*\*|\x60([^\x60]+)\x60/g)) {
      const span = match[1] !== undefined ? el("strong", { text: match[1] }) : el("code", { text: match[2] });
      nodes.push(text.slice(at, match.index), span);
      at = match.index + match[0].length;
    }
    nodes.push(text.slice(at));
    return nodes;
  }

  const guideWords = {}; // lang -> { English block: translated block }

  async function loadGuideWords(lang) {
    if (lang === "en" || guideWords[lang]) return;
    try {
      const answer = await fetch(`i18n/starter-guides.${lang}.json`);
      if (answer.ok) guideWords[lang] = await answer.json();
    } catch (err) {
      /* no translation: the guide is shown in English */
    }
  }

  function guideBody(markdown) {
    const words = guideWords[window.NPDevI18n.lang] || {};
    const body = el("div", { class: "app-guide", translate: "no" });
    let list = null;
    for (const block of guideBlocks(markdown)) {
      if (block.kind === "title") continue;
      const text = words[block.text] || block.text;
      if (block.kind === "ol" || block.kind === "ul") {
        if (!list || list.tagName !== block.kind.toUpperCase()) {
          list = el(block.kind);
          body.append(list);
        }
        list.append(el("li", null, ...inline(text)));
      } else {
        list = null;
        body.append(el(block.kind === "h" ? "h3" : "p", null, ...inline(text)));
      }
    }
    return body;
  }

  const readGuide = async (directory) => {
    try {
      const text = await call("starter_guide", { appDir: directory });
      return typeof text === "string" ? text : null;
    } catch (err) {
      return null;
    }
  };

  async function guideDialog(directory, name) {
    const markdown = await readGuide(directory);
    if (markdown === null) return notice(tr("This app has no guide."));
    await loadGuideWords(window.NPDevI18n.lang);
    show(() => [
      el("h2", { id: "app-dialog-title", text: tr("What to try first in {name}", { name }) }),
      guideBody(markdown),
      // The starters' own pages also serve people at a terminal; say what that command is in this window.
      ...(markdown.includes("npdev dev")
        ? [el("p", { class: "field-hint", text: tr("In this window, the Start the app button does what “npdev dev” does.") })]
        : []),
      buttons(cancel(tr("Close"))),
    ]);
    // Focusing Close would scroll a long guide to its end.
    dialog().scrollTop = 0;
  }

  // New app's "Folder" starts filled in (Rust says where); a folder the person typed or picked is left alone.
  async function proposeFolder() {
    const field = byId("new-app-parent");
    if (field.value.trim()) return;
    const proposed = await call("default_apps_folder").catch(() => null);
    if (typeof proposed === "string" && !field.value.trim()) field.value = proposed;
  }

  // The apps that came with a guide get a button for it in the list (app.js draws the rows, then calls this).
  async function markGuides() {
    const rows = [...document.querySelectorAll("#app-list .app-item")];
    await Promise.all(rows.map(async (row) => {
      const source = row.querySelector("[data-app-action]");
      if (!source || (await readGuide(source.dataset.appDir)) === null || row.querySelector('[data-app-action="guide"]')) return;
      const node = el("button", { type: "button", "data-app-action": "guide", "data-app-dir": source.dataset.appDir, "data-name": source.dataset.name, text: "What to try first" });
      row.querySelector("[data-open]").before(node);
    }));
  }

  window.NPDevApps = {
    loadStarters,
    resetStarter,
    chosenStarter: () => chosen || null,
    showGuide: guideDialog,
    markGuides,
    proposeFolder,
  };

  // The list's "More" menu (app.js draws the rows).
  document.addEventListener("click", async (event) => {
    const action = event.target.closest("[data-app-action]");
    document.querySelectorAll(".app-more[open]").forEach((menu) => {
      if (action || !menu.contains(event.target)) menu.open = false;
    });
    if (!action) return;
    const { appAction, appDir, name } = action.dataset;
    notice("");
    try {
      if (appAction === "guide") await guideDialog(appDir, name);
      else if (appAction === "rename") renameDialog(appDir, name);
      else if (appAction === "duplicate") await duplicateDialog(appDir);
      else if (appAction === "backups") await backupsDialog(appDir);
      else if (appAction === "delete") await deleteDialog(appDir);
    } catch (err) {
      notice(String(err));
    }
  });
})();
