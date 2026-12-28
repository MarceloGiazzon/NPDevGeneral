/* NPDev -- "Anonymise personal data" (LGPD/GDPR): preview, type to confirm, a printable record of what was done.
 * Repo: NPDevGenerator/generator/src/main/resources/npdev-templates/static-assets/privacy/privacy.js
 * App:  static/npdev-business-ui/privacy.js  (verbatim copy; NOT Mustache), emitted by PeripheralPageAssetsEmitter.
 *
 * One screen, two callers: the business UI's record view and the Users page. It talks to
 * POST /api/admin/privacy/preview and /anonymise (PrivacyController); the server decides who may run it and what
 * is reached. A refusal is a code, put into the reader's language here. It draws its own <dialog>, so it needs
 * nothing from the page it opens on except NPDevI18n. Every value from the server is set with textContent.
 *
 * window.NPDevPrivacy.open({
 *   concept, id,            // the picked record
 *   name,                   // what the person at the keyboard calls it
 *   headers: () -> object,  // the page's own sign-in headers
 *   manifest: () -> Promise<manifest|null>,   // for the names of kinds and fields
 *   authMode: () -> Promise<string>,          // optional; "none" asks for the Super User key
 *   onDone: (receipt) -> void                 // called once, when a finished run's screen is closed
 * })
 */
(function () {
  "use strict";
  if (window.NPDevPrivacy) { return; }

  const STYLE = [
    ".npdev-privacy{box-sizing:border-box;width:min(720px,calc(100vw - 2rem));max-height:calc(100vh - 2rem);overflow:auto;padding:1.25rem 1.5rem;",
    "border:1px solid var(--np-border,#d0d5dd);border-radius:var(--np-radius-lg,10px);background:var(--np-surface,#fff);color:var(--np-text,#111);",
    "font-family:var(--np-font,system-ui,sans-serif);font-size:var(--np-text-md,14px);line-height:1.45;text-align:left}",
    ".npdev-privacy *{box-sizing:border-box}",
    ".npdev-privacy::backdrop{background:rgba(0,0,0,.5)}",
    ".npdev-privacy h2{margin:0 0 .5rem;font-size:1.2rem}",
    ".npdev-privacy h3{margin:1.1rem 0 .4rem;font-size:1rem}",
    ".npdev-privacy p{margin:.35rem 0}",
    ".npdev-privacy ul{margin:.35rem 0;padding-left:1.2rem}",
    ".npdev-privacy table{width:100%;border-collapse:collapse;margin:.25rem 0}",
    ".npdev-privacy th,.npdev-privacy td{text-align:left;padding:.3rem .5rem .3rem 0;border-bottom:1px solid var(--np-border,#d0d5dd)}",
    ".npdev-privacy .npdev-privacy-muted{color:var(--np-text-muted,#667085);font-size:.9em}",
    ".npdev-privacy .npdev-privacy-bad{color:var(--np-negative,#b42318)}",
    ".npdev-privacy label.npdev-privacy-login{display:flex;gap:.55rem;align-items:flex-start;margin:.5rem 0;color:var(--np-text,#111);font-size:1em}",
    ".npdev-privacy label.npdev-privacy-login input{margin:.2rem 0 0;width:auto}",
    ".npdev-privacy label.npdev-privacy-type{display:block;margin:1.1rem 0 0;color:var(--np-text,#111);font-size:1em}",
    ".npdev-privacy input.npdev-privacy-text{display:block;width:100%;max-width:20rem;margin-top:.35rem;padding:.45rem .6rem;",
    "border:1px solid var(--np-border-strong,#98a2b3);border-radius:var(--np-radius,6px);background:var(--np-surface,#fff);color:var(--np-text,#111);font:inherit}",
    ".npdev-privacy .npdev-privacy-actions{display:flex;flex-wrap:wrap;justify-content:flex-end;gap:.6rem;margin-top:1.25rem}",
    ".npdev-privacy .npdev-privacy-actions button{padding:.5rem 1rem;min-height:2.25rem;border:1px solid var(--np-border-strong,#98a2b3);",
    "border-radius:var(--np-radius,6px);background:var(--np-surface,#fff);color:var(--np-text,#111);font:inherit;cursor:pointer}",
    ".npdev-privacy .npdev-privacy-actions button.npdev-privacy-danger{background:var(--np-negative,#b42318);border-color:var(--np-negative,#b42318);color:var(--np-surface,#fff)}",
    ".npdev-privacy .npdev-privacy-actions button.npdev-privacy-primary{background:var(--np-accent,#0b5fff);border-color:var(--np-accent,#0b5fff);color:var(--np-on-accent,#fff)}",
    ".npdev-privacy .npdev-privacy-actions button:disabled{opacity:.5;cursor:not-allowed}",
    ".npdev-privacy-print{display:none}",
    "@media print{",
    "body.npdev-privacy-printing>*:not(.npdev-privacy-print){display:none!important}",
    "body.npdev-privacy-printing{background:#fff!important;color:#000!important;display:block!important}",
    "body.npdev-privacy-printing .npdev-privacy-print,body.npdev-privacy-printing .npdev-privacy-print *{visibility:visible!important;color:#000!important}",
    "body.npdev-privacy-printing .npdev-privacy-print{display:block!important;font-family:system-ui,sans-serif;font-size:11pt;line-height:1.45}",
    ".npdev-privacy-print table{width:100%;border-collapse:collapse}",
    ".npdev-privacy-print th,.npdev-privacy-print td{text-align:left;padding:4px 8px 4px 0;border-bottom:1px solid #999}",
    "}"
  ].join("");

  function addStyle() {
    if (document.getElementById("npdev-privacy-style")) { return; }
    const style = document.createElement("style");
    style.id = "npdev-privacy-style";
    style.textContent = STYLE;
    document.head.appendChild(style);
  }

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) { node.className = className; }
    if (text !== undefined && text !== null) { node.textContent = String(text); }
    return node;
  }

  function button(label, className, onClick) {
    const node = el("button", className, label);
    node.type = "button";
    node.addEventListener("click", onClick);
    return node;
  }

  // "identity::UserSession" -> "User session": only for a kind the screen list does not name.
  function readable(name) {
    const plain = String(name || "").replace(/^.*::/, "").replace(/([a-z0-9])([A-Z])/g, "$1 $2").replace(/[_-]+/g, " ").trim();
    return plain ? plain.charAt(0).toUpperCase() + plain.slice(1).toLowerCase() : String(name || "");
  }

  function namer(manifest) {
    const concepts = manifest && Array.isArray(manifest.concepts) ? manifest.concepts : [];
    function concept(name) {
      return concepts.find(function (c) { return c.conceptName === name; }) || null;
    }
    return {
      kind: function (name) {
        // The platform's own account kinds, which no app names in the reader's language.
        if (name === "identity::User") { return NPDevI18n.t("privacy.kind.account", "Sign-in account"); }
        if (name === "identity::UserSession") { return NPDevI18n.t("privacy.kind.session", "Sign-in session"); }
        const c = concept(name);
        if (!c) { return readable(name); }
        return c.displayNameLocales && window.NPDevI18n.pick
          ? window.NPDevI18n.pick(c.displayNameLocales, c.displayName) : (c.displayName || readable(name));
      },
      field: function (conceptName, fieldName) {
        const c = concept(conceptName);
        const f = c && Array.isArray(c.fields) ? c.fields.find(function (one) { return one.name === fieldName; }) : null;
        return f && f.label ? f.label : readable(fieldName);
      }
    };
  }

  // The words for every code the server answers with: a refusal, or the status when it sends none.
  function refusalText(code) {
    switch (code) {
      case "confirmationRequired": return NPDevI18n.t("privacy.error.confirmation", "The request was not confirmed. Type the confirmation word and try again.");
      case "unknownConcept": return NPDevI18n.t("privacy.error.unknownConcept", "This kind of record does not exist in this app.");
      case "unknownRecord": return NPDevI18n.t("privacy.error.unknownRecord", "This record no longer exists. Reload the page and try again.");
      case "noPersonalData": return NPDevI18n.t("privacy.error.noPersonalData", "This kind of record has no fields marked as personal data, so there is nothing to anonymise.");
      case "unknownLogin": return NPDevI18n.t("privacy.error.unknownLogin", "One of the ticked accounts no longer belongs to this person. Close this window and start again.");
      case "ownLogin": return NPDevI18n.t("privacy.error.ownLogin", "You cannot remove your own account.");
      case "lastAdmin": return NPDevI18n.t("privacy.error.lastAdmin", "This would remove the only active administrator. Give someone else the administrator role first.");
      default: return "";
    }
  }

  function errorText(answer) {
    if (answer.status === 0) { return NPDevI18n.t("privacy.error.offline", "Can't reach the server. Check your connection."); }
    const code = answer.body && answer.body.code;
    if (code && refusalText(code)) { return refusalText(code); }
    if (answer.status === 401) { return NPDevI18n.t("privacy.error.expired", "Your session expired. Sign in again."); }
    if (answer.status === 403) { return NPDevI18n.t("privacy.error.forbidden", "Only an administrator can anonymise data."); }
    if (answer.status === 404 && !code) { return NPDevI18n.t("privacy.error.unavailable", "This app cannot anonymise data."); }
    return NPDevI18n.t("privacy.error.generic", "Something went wrong ({code}). Running it again is safe.", { code: code || answer.status });
  }

  // This browser keeps copies of what it read (offline lists, Home's "records you opened") with the old values.
  // Queued offline writes stay: they are unsent work. The keys are shell.js's; the Users page has no shell, so the
  // clean-up is here, for both callers.
  function forgetSavedReads() {
    try {
      Object.keys(window.localStorage)
        .filter(function (key) { return /^npdev\.offline\.v1:(e|i|recentRecords):/.test(key); })
        .forEach(function (key) { window.localStorage.removeItem(key); });
    } catch (ignored) { /* storage off: nothing was kept */ }
  }

  // What no run can clear, said in plain words. The codes come from PrivacyService.
  function cannotReachText(code) {
    switch (code) {
      case "server-logs": return NPDevI18n.t("privacy.cannot.serverLogs", "Server log files. They are written as plain text and are not edited.");
      case "backups": return NPDevI18n.t("privacy.cannot.backups", "Backups made before today. If one is restored, the anonymisation has to be done again.");
      case "exported-files": return NPDevI18n.t("privacy.cannot.exportedFiles", "Files exported or downloaded before today (spreadsheets, PDFs, reports).");
      case "sent-messages": return NPDevI18n.t("privacy.cannot.sentMessages", "E-mails, notifications and messages to other systems that were already sent.");
      case "external-ai": return NPDevI18n.t("privacy.cannot.externalAi", "Anything already sent to an outside AI service.");
      case "agent-memory": return NPDevI18n.t("privacy.cannot.agentMemory", "Conversations the built-in assistant still holds in memory, until the app restarts.");
      case "browser-caches": return NPDevI18n.t("privacy.cannot.browserCaches", "Copies kept by web browsers on people's computers and phones, including unsaved drafts.");
      case "replaced-uploads": return NPDevI18n.t("privacy.cannot.replacedUploads", "Older versions of uploaded files that had already been replaced.");
      case "unmarked-text": return NPDevI18n.t("privacy.cannot.unmarkedText", "Free text in fields that are not marked as personal, such as notes.");
      case "unlinked-records": return NPDevI18n.t("privacy.cannot.unlinkedRecords", "Records about the same person that are not linked to this one, such as a second registration.");
      case "import-inbox": return NPDevI18n.t("privacy.cannot.importInbox", "Files waiting in the server's import folder.");
      case "in-memory-logs": return NPDevI18n.t("privacy.cannot.inMemoryLogs", "The history this app keeps only while it runs. Restart the app to clear it.");
      default: return NPDevI18n.t("privacy.cannot.unknown", "Other copies ({code}).", { code: code });
    }
  }

  function linkText(linkedBy) {
    switch (linkedBy) {
      case "record": return NPDevI18n.t("privacy.login.record", "This is the account of the record you picked.");
      case "reference": return NPDevI18n.t("privacy.login.reference", "The record you picked belongs to this account.");
      default: return NPDevI18n.t("privacy.login.email", "It has the same e-mail address. Check that it is the same person before you tick it.");
    }
  }

  function loginRefusalText(refusal) {
    if (refusal === "ownLogin") { return NPDevI18n.t("privacy.login.ownLogin", "This is your own account: you cannot remove it."); }
    if (refusal === "lastAdmin") { return NPDevI18n.t("privacy.login.lastAdmin", "This is the only active administrator: give someone else the administrator role first."); }
    return "";
  }

  // The record's own account is always removed with it, so a refusal on that one stops the whole request.
  function blockingRefusals(preview) {
    return (preview.logins || []).filter(function (login) { return login.linkedBy === "record" && login.refusal; });
  }

  function loginChecked(login) {
    return !login.refusal && (login.linkedBy === "record" || Boolean(login.ticked));
  }

  function recordsTable(records, names) {
    const table = el("table");
    const head = el("tr");
    head.appendChild(el("th", null, NPDevI18n.t("privacy.preview.kind", "Kind of record")));
    head.appendChild(el("th", null, NPDevI18n.t("privacy.preview.count", "Records")));
    head.appendChild(el("th", null, NPDevI18n.t("privacy.preview.trashed", "In the trash")));
    table.appendChild(head);
    (records || []).forEach(function (one) {
      const row = el("tr");
      row.appendChild(el("td", null, names.kind(one.concept)));
      row.appendChild(el("td", null, one.live));
      row.appendChild(el("td", null, one.trashed));
      table.appendChild(row);
    });
    return table;
  }

  function section(title) {
    const node = el("section");
    node.appendChild(el("h3", null, title));
    return node;
  }

  function when(iso) {
    const date = new Date(iso);
    if (isNaN(date.getTime())) { return String(iso || ""); }
    try {
      return new Intl.DateTimeFormat(NPDevI18n.tag ? NPDevI18n.tag() : undefined, { dateStyle: "long", timeStyle: "short" }).format(date);
    } catch (ignored) { return date.toLocaleString(); }
  }

  // The page someone hands to the person who asked: no personal value in it, only kinds, counts and dates.
  function buildReceipt(receipt, names) {
    const node = el("div", "npdev-privacy-receipt");
    node.appendChild(el("h2", null, NPDevI18n.t("privacy.receipt.title", "Record of anonymisation")));
    node.appendChild(el("p", null, NPDevI18n.t("privacy.receipt.date", "Date: {date}", { date: when(receipt.date) })));
    node.appendChild(el("p", null, NPDevI18n.t("privacy.receipt.reference", "Record: {kind}, reference {id}",
      { kind: names.kind(receipt.concept), id: receipt.id })));
    const done = section(NPDevI18n.t("privacy.receipt.records", "Records anonymised"));
    done.appendChild(recordsTable(receipt.records, names));
    done.appendChild(el("p", null, NPDevI18n.t("privacy.receipt.logins", "Sign-in accounts removed: {count}", { count: receipt.loginsRemoved || 0 })));
    done.appendChild(el("p", null, NPDevI18n.t("privacy.receipt.files", "Uploaded files deleted: {count}", { count: receipt.filesDeleted || 0 })));
    if (receipt.failedFiles) {
      done.appendChild(el("p", "npdev-privacy-bad", NPDevI18n.t("privacy.receipt.failedFiles",
        "Files that could not be deleted: {count}. Ask whoever runs the server to remove them.", { count: receipt.failedFiles })));
    }
    node.appendChild(done);
    const rest = section(NPDevI18n.t("privacy.receipt.cannot", "What this could not change"));
    const list = el("ul");
    (receipt.cannotReach || []).forEach(function (code) { list.appendChild(el("li", null, cannotReachText(code))); });
    rest.appendChild(list);
    rest.appendChild(el("p", null, NPDevI18n.t("privacy.receipt.legal", "Some records may also be kept because the law requires it.")));
    node.appendChild(rest);
    return node;
  }

  // A copy of the receipt is put on the page itself for printing: a dialog does not print reliably.
  function printReceipt(receiptNode) {
    const host = el("div", "npdev-privacy-print");
    host.appendChild(receiptNode.cloneNode(true));
    document.body.appendChild(host);
    document.body.classList.add("npdev-privacy-printing");
    function cleanup() {
      window.removeEventListener("afterprint", cleanup);
      document.body.classList.remove("npdev-privacy-printing");
      host.remove();
    }
    window.addEventListener("afterprint", cleanup);
    window.print();
  }

  function open(options) {
    addStyle();
    const dialog = el("dialog", "npdev-privacy");
    dialog.setAttribute("aria-labelledby", "npdev-privacy-title");
    const title = el("h2", null, NPDevI18n.t("privacy.dialog.title", "Anonymise personal data"));
    title.id = "npdev-privacy-title";
    title.tabIndex = -1;
    const body = el("div", "npdev-privacy-body");
    const status = el("p", "npdev-privacy-bad");
    status.setAttribute("role", "alert");
    const actions = el("div", "npdev-privacy-actions");
    dialog.appendChild(title);
    dialog.appendChild(body);
    dialog.appendChild(status);
    dialog.appendChild(actions);

    let superKey = "";
    let names = namer(null);
    let running = false;
    let finished = null;

    function close() { dialog.close(); }
    // Escape while the request is running would hide the only screen that reports it.
    dialog.addEventListener("cancel", function (event) { if (running) { event.preventDefault(); } });
    dialog.addEventListener("close", function () {
      // Chrome closes on a second Escape even when the first was refused: a run in progress comes back.
      if (running) { dialog.showModal(); return; }
      dialog.remove();
      if (finished && options.onDone) { const receipt = finished; finished = null; options.onDone(receipt); }
    });

    function call(path, payload) {
      const headers = Object.assign({}, options.headers ? options.headers() : {});
      headers["Content-Type"] = "application/json";
      headers["X-NPDev-Request"] = "1";
      if (superKey) { headers["X-Super-User-Key"] = superKey; }
      return fetch("/api/admin/privacy/" + path, { method: "POST", headers: headers, body: JSON.stringify(payload) })
        .then(function (response) {
          return response.text().then(function (text) {
            let parsed = null;
            try { parsed = text ? JSON.parse(text) : null; } catch (ignored) { parsed = null; }
            return { status: response.status, body: parsed };
          });
        })
        .catch(function () { return { status: 0, body: null }; });
    }

    function showOnly(text, buttons) {
      body.textContent = "";
      actions.textContent = "";
      status.textContent = "";
      if (text) { body.appendChild(el("p", null, text)); }
      (buttons || []).forEach(function (one) { actions.appendChild(one); });
    }

    function closeButton() { return button(NPDevI18n.t("privacy.dialog.close", "Close"), null, close); }

    function askForKey(wrong) {
      showOnly(NPDevI18n.t("privacy.key.note", "This app has no sign-in, so anonymising needs the Super User key. It is in the file secrets/SUPER_USER_KEY.txt in the app's folder."));
      const label = el("label", "npdev-privacy-type", NPDevI18n.t("privacy.key.label", "Super User key"));
      const input = el("input", "npdev-privacy-text");
      input.type = "password";
      input.autocomplete = "off";
      label.appendChild(input);
      body.appendChild(label);
      if (wrong) { status.textContent = NPDevI18n.t("privacy.key.wrong", "That key was not accepted."); }
      function submit() {
        superKey = input.value.trim();
        if (superKey) { loadPreview(); return; }
        status.textContent = NPDevI18n.t("privacy.key.empty", "Type the Super User key first.");
        input.focus();
      }
      input.addEventListener("keydown", function (event) {
        if (event.key === "Enter") { event.preventDefault(); submit(); }
      });
      actions.appendChild(button(NPDevI18n.t("privacy.dialog.cancel", "Cancel"), null, close));
      actions.appendChild(button(NPDevI18n.t("privacy.key.continue", "Continue"), "npdev-privacy-primary", submit));
      input.focus();
    }

    function loadPreview() {
      showOnly(NPDevI18n.t("privacy.dialog.loading", "Looking for the records about this person…"), [closeButton()]);
      Promise.all([
        call("preview", { concept: options.concept, id: options.id }),
        Promise.resolve(options.manifest ? options.manifest() : null).catch(function () { return null; }),
        Promise.resolve(options.authMode ? options.authMode() : "").catch(function () { return ""; })
      ]).then(function (answers) {
        const answer = answers[0];
        names = namer(answers[1]);
        if (answers[2] === "none" && (answer.status === 403 || answer.status === 401)) {
          askForKey(Boolean(superKey));
          return;
        }
        if (answer.status !== 200 || !answer.body) {
          showOnly("", [closeButton()]);
          status.textContent = errorText(answer);
          return;
        }
        showPreview(answer.body);
      });
    }

    function showPreview(preview) {
      showOnly("");
      body.appendChild(el("p", null, NPDevI18n.t("privacy.dialog.for", "For: {name} ({kind})",
        { name: options.name || options.id, kind: names.kind(preview.concept) })));
      body.appendChild(el("p", null, NPDevI18n.t("privacy.dialog.intro",
        "The personal values are replaced and cannot be brought back. The records stay, so counts and totals do not change.")));

      const records = section(NPDevI18n.t("privacy.preview.records", "What will be anonymised"));
      records.appendChild(recordsTable(preview.records, names));
      records.appendChild(el("p", null, NPDevI18n.t("privacy.preview.files", "Uploaded files to be deleted: {count}", { count: preview.files || 0 })));
      body.appendChild(records);

      const logins = section(NPDevI18n.t("privacy.preview.logins", "Sign-in accounts"));
      const boxes = [];
      if ((preview.logins || []).length) {
        logins.appendChild(el("p", "npdev-privacy-muted", NPDevI18n.t("privacy.preview.loginsNote",
          "A ticked account can no longer sign in, and its name and e-mail are replaced.")));
        preview.logins.forEach(function (login) {
          const row = el("label", "npdev-privacy-login");
          const box = el("input");
          box.type = "checkbox";
          box.value = login.id;
          box.checked = loginChecked(login);
          box.disabled = Boolean(login.refusal) || login.linkedBy === "record";
          const words = el("span");
          words.appendChild(el("strong", null, login.username));
          words.appendChild(el("br"));
          words.appendChild(el("span", "npdev-privacy-muted", linkText(login.linkedBy)));
          if (login.refusal) {
            words.appendChild(el("br"));
            words.appendChild(el("span", "npdev-privacy-bad", loginRefusalText(login.refusal)));
          }
          row.appendChild(box);
          row.appendChild(words);
          logins.appendChild(row);
          boxes.push(box);
        });
      } else {
        logins.appendChild(el("p", null, NPDevI18n.t("privacy.preview.noLogins", "No sign-in account belongs to these records.")));
      }
      body.appendChild(logins);

      if ((preview.unmarkedText || []).length) {
        const manual = section(NPDevI18n.t("privacy.preview.check", "Check these by hand"));
        manual.appendChild(el("p", null, NPDevI18n.t("privacy.preview.checkNote",
          "These text fields are not marked as personal, so they are NOT changed. Look in them for the person's name or other details about them.")));
        const list = el("ul");
        preview.unmarkedText.forEach(function (one) {
          const fields = (one.fields || []).map(function (f) { return names.field(one.concept, f); }).join(", ");
          list.appendChild(el("li", null, names.kind(one.concept) + ": " + fields));
        });
        manual.appendChild(list);
        body.appendChild(manual);
      }

      const rules = {};
      (preview.failingInvariants || []).forEach(function (one) {
        const key = one.concept + "\n" + one.invariant;
        rules[key] = rules[key] || { concept: one.concept, rule: one.invariant, count: 0 };
        rules[key].count += 1;
      });
      if (Object.keys(rules).length || preview.waitingFlows) {
        const warnings = section(NPDevI18n.t("privacy.preview.warnings", "Before you continue"));
        const list = el("ul");
        Object.keys(rules).forEach(function (key) {
          list.appendChild(el("li", null, NPDevI18n.t("privacy.preview.invariant",
            "{kind}: {count} record(s) will no longer meet the rule \"{rule}\". The request still runs.",
            { kind: names.kind(rules[key].concept), count: rules[key].count, rule: rules[key].rule })));
        });
        if (preview.waitingFlows) {
          list.appendChild(el("li", null, NPDevI18n.t("privacy.preview.waiting",
            "Processes waiting on this person that may not continue as expected: {count}", { count: preview.waitingFlows })));
        }
        warnings.appendChild(list);
        body.appendChild(warnings);
      }

      const blocked = blockingRefusals(preview);
      const cancel = button(NPDevI18n.t("privacy.dialog.cancel", "Cancel"), null, close);
      actions.appendChild(cancel);
      if (blocked.length) {
        status.textContent = loginRefusalText(blocked[0].refusal);
        return;
      }

      const word = NPDevI18n.t("privacy.confirm.word", "ANONYMISE");
      const label = el("label", "npdev-privacy-type", NPDevI18n.t("privacy.confirm.label", "To go ahead, type {word} below.", { word: word }));
      const input = el("input", "npdev-privacy-text");
      input.type = "text";
      input.autocomplete = "off";
      input.spellcheck = false;
      label.appendChild(input);
      body.appendChild(label);
      const run = button(NPDevI18n.t("privacy.confirm.run", "Anonymise"), "npdev-privacy-danger", function () {
        const chosen = boxes.filter(function (box) { return box.checked; }).map(function (box) { return box.value; });
        running = true;
        run.disabled = true;
        cancel.disabled = true;
        input.disabled = true;
        const enabled = boxes.filter(function (box) { return !box.disabled; });
        enabled.forEach(function (box) { box.disabled = true; });
        status.textContent = "";
        run.textContent = NPDevI18n.t("privacy.confirm.running", "Anonymising… do not close this window.");
        call("anonymise", { concept: options.concept, id: options.id, logins: chosen, confirm: true }).then(function (answer) {
          running = false;
          if (answer.status === 200 && answer.body) {
            forgetSavedReads();
            showReceipt(answer.body);
            return;
          }
          run.textContent = NPDevI18n.t("privacy.confirm.run", "Anonymise");
          run.disabled = false;
          cancel.disabled = false;
          input.disabled = false;
          enabled.forEach(function (box) { box.disabled = false; });
          status.textContent = errorText(answer);
        });
      });
      run.disabled = true;
      input.addEventListener("input", function () {
        run.disabled = input.value.trim().toUpperCase() !== word.toUpperCase();
      });
      actions.appendChild(run);
      title.focus();
    }

    function showReceipt(receipt) {
      finished = receipt;
      showOnly("");
      body.appendChild(el("p", null, NPDevI18n.t("privacy.receipt.done", "Done. The personal data was anonymised.")));
      body.appendChild(el("p", "npdev-privacy-muted", NPDevI18n.t("privacy.receipt.hand",
        "Print this and give it to the person who asked. Print or save it now: this screen does not come back.")));
      const node = buildReceipt(receipt, names);
      body.appendChild(node);
      actions.appendChild(closeButton());
      actions.appendChild(button(NPDevI18n.t("privacy.receipt.print", "Print"), "npdev-privacy-primary", function () { printReceipt(node); }));
      title.focus();
    }

    document.body.appendChild(dialog);
    dialog.showModal();
    loadPreview();
    return dialog;
  }

  window.NPDevPrivacy = {
    open: open,
    _refusalText: refusalText,
    _cannotReachText: cannotReachText,
    _errorText: errorText
  };
})();
