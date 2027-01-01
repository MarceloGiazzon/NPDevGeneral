// The Share screen.
//
// Every panel here is a thin render of what `npdev host status|check|share|deploy --json` returned.
// Nothing in this file decides whether it is safe to share, which rung is available, whether a
// finding blocks, or what a target requires -- those answers come from the CLI, so this window and
// a terminal cannot reach different conclusions about the same app.
//
// The one thing this file DOES own is that the primary button is never disabled: when preflight
// would block, it says what it will do first ("Fix 2 things, then share") and does it. A
// non-expert left holding an error they cannot act on is the failure this screen exists to avoid.

const { invoke: hInvoke } = window.__TAURI__.core;
const { listen: hListen } = window.__TAURI__.event;

const hostingState = {
  appDir: null,
  status: null,     // host status
  check: null,      // host check
  targets: null,    // hosting-targets.json, via host_targets
  keys: null,       // host_keys (list)
  mintedKey: null,  // the raw value, only right after host_keys --new -- never persisted
  deployResult: null,   // host_deploy's response -- ENGINE_MISMATCH (M10) or written (M11)
  remoteCheck: null,    // M11 "Check it again" -- host_check --target <url>
  pickedRung: null,
  pickedTarget: null,   // only meaningful at rung >= 3
  pickedProvider: null, // only meaningful at rung 1 (cloudflared/ngrok)
  busy: false,
  progress: null,   // set only while runPrimaryAction's host-event stream is in flight
};

let hostingApps = [];

// ---------------------------------------------------------------------------------------------
// The app picker -- same monitor_scan source and "manual entry never disappears" shape as the Run
// screen's picker (app.js refreshRunAppPicker), so the two never learn to discover apps differently.
// ---------------------------------------------------------------------------------------------

async function refreshHostingAppPicker() {
  const picker = document.getElementById("hosting-app-picker");
  let apps = [];
  try {
    const result = await hInvoke("monitor_scan", { includeInfo: false });
    apps = (result.apps || []).filter((a) => a.status !== "not-an-app");
  } catch (err) {
    picker.innerHTML = `<option value="">(scan unavailable -- ${escapeHtml(String(err))})</option>`;
    hostingApps = [];
    return;
  }
  hostingApps = apps;
  if (!apps.length) {
    picker.innerHTML = `<option value="">(no generated apps found -- scan from the Monitor tab)</option>`;
    hostingState.appDir = null;
    return;
  }
  picker.innerHTML = apps
    .map((a) => `<option value="${escapeHtml(a.appDir)}">${escapeHtml(a.name || folderLeaf(a.appDir))}</option>`)
    .join("");
  const stillThere = hostingState.appDir && apps.some((a) => a.appDir === hostingState.appDir);
  hostingState.appDir = stillThere ? hostingState.appDir : apps[0].appDir;
  picker.value = hostingState.appDir;
}

document.getElementById("hosting-app-picker").addEventListener("change", () => {
  const picker = document.getElementById("hosting-app-picker");
  hostingState.appDir = picker.value || null;
  hostingState.pickedRung = null;
  hostingState.pickedTarget = null;
  hostingState.pickedProvider = null;
  hostingState.mintedKey = null;
  hostingState.deployResult = null;
  hostingState.remoteCheck = null;
  loadHosting();
});

// ---------------------------------------------------------------------------------------------
// Loading -- one call per panel's data, run together. `host_check`/`host_targets` resolve
// normally even when the CLI itself reports failure (an engine-mismatch refusal, "no
// host.definition.json yet") -- run_json/parse_single_json treat a non-zero exit carrying valid
// JSON as a RESULT, not a transport error, and the wrappers pass that straight through. Only a
// genuine transport problem (CLI missing, JSON truly absent) rejects the promise.
// ---------------------------------------------------------------------------------------------

async function loadHosting() {
  const stateEl = document.getElementById("hosting-app-state");
  if (!hostingState.appDir) {
    stateEl.textContent = hostingApps.length ? "" : "Pick an app to see its sharing state.";
    hostingState.status = null;
    hostingState.check = null;
    hostingState.targets = null;
    renderHosting();
    return;
  }
  stateEl.textContent = "Loading…";
  try {
    const [status, check, targets, keys] = await Promise.all([
      hInvoke("host_status", { appDir: hostingState.appDir }),
      hInvoke("host_check", { appDir: hostingState.appDir, fix: false, remote: null }),
      hInvoke("host_targets", { appDir: hostingState.appDir }),
      hInvoke("host_keys", { appDir: hostingState.appDir, new: false }),
    ]);
    hostingState.status = status;
    hostingState.check = check;
    hostingState.targets = targets;
    hostingState.keys = keys;
    stateEl.textContent = "";
    // Pre-select whatever this app is already planned for, so a returning visit shows its real
    // configuration rather than resetting to a default every time. Falls back to "shared by link"
    // (rung 1) only for an app that has never been planned -- the most common first choice.
    if (typeof check.rung === "number" && check.rung !== null) {
      hostingState.pickedRung = check.rung;
      hostingState.pickedTarget = check.target || null;
    } else if (hostingState.pickedRung === null) {
      hostingState.pickedRung = 1;
    }
  } catch (err) {
    stateEl.textContent = `Could not read this app's sharing state -- ${escapeHtml(String(err))}`;
    hostingState.status = null;
    hostingState.check = null;
    hostingState.targets = null;
  }
  renderHosting();
}

// ---------------------------------------------------------------------------------------------
// Artboard 1 -- the headline. Three sentences, chosen from `host_status` alone: whether the
// tunnel is actually running right now is the one fact that matters, independent of what rung an
// app happens to be planned for.
// ---------------------------------------------------------------------------------------------

function renderReach() {
  const el = document.getElementById("hosting-reach");
  if (!hostingState.appDir) {
    el.innerHTML = "";
    return;
  }
  const up = hostingState.status && hostingState.status.up;
  el.innerHTML = up
    ? `<p class="reach-line reach-live">Anyone with this link can reach your app.</p>`
    : `<p class="reach-line">Only you can reach this app.</p>`;
}

// ---------------------------------------------------------------------------------------------
// Artboard 4 -- the live state. The address is the largest element on the screen: it is what the
// user came for. "Stop sharing" sits beside it, never in a menu -- easy exposure without easy
// un-exposure is a trap. `state.routedApps` is the array `run_host_share` fixed to carry (name,
// slug, port), not a bare count -- see npdev_cli.py's `run_host_share` for why that mattered.
// `state.via` says what the tunnel points at: this app itself ("app", the usual case) or the shared
// ingress (also what a state written without `via` meant); `state.link` is the address of THIS app.
// ---------------------------------------------------------------------------------------------

const HOP_LABELS = ["Browser", "Tunnel", "Shared ingress", "This machine", "Your app"];

async function copyShareUrl(url) {
  const btn = document.getElementById("hosting-copy-btn");
  try {
    await navigator.clipboard.writeText(url);
    if (btn) {
      const original = btn.textContent;
      btn.textContent = "Copied";
      setTimeout(() => { btn.textContent = original; }, 1500);
    }
  } catch (err) {
    if (btn) btn.textContent = `Could not copy -- ${escapeHtml(String(err))}`;
  }
}

async function stopSharing() {
  if (!hostingState.appDir) return;
  const btn = document.getElementById("hosting-stop-btn");
  if (btn) { btn.disabled = true; btn.textContent = "Stopping…"; }
  let stillUp = "";
  try {
    const down = await hInvoke("host_down", { appDir: hostingState.appDir });
    // The tunnel would not stop: the CLI keeps its record and says how to close it. The link stays on screen.
    if (down && down.ok === false) stillUp = down.detail || "";
    hostingState.status = await hInvoke("host_status", { appDir: hostingState.appDir });
  } catch (err) {
    document.getElementById("hosting-app-state").textContent = `Could not stop sharing -- ${escapeHtml(String(err))}`;
  }
  renderHosting();
  if (stillUp) document.getElementById("hosting-app-state").textContent = `Could not stop sharing -- ${stillUp}`;
}

function renderLive() {
  const el = document.getElementById("hosting-live");
  const up = hostingState.appDir && hostingState.status && hostingState.status.up;
  if (!up) {
    el.hidden = true;
    el.innerHTML = "";
    return;
  }
  el.hidden = false;
  const state = hostingState.status.state || {};
  const url = state.link || state.url || "";
  const direct = state.via === "app";
  const keyCount = hostingState.keys && Array.isArray(hostingState.keys.keys) ? hostingState.keys.keys.length : null;
  const keyLine = keyCount === null
    ? ""
    : keyCount === 0
      ? `<p class="status-line key-warning">No access keys yet -- visitors cannot get in. <a href="#" class="keys-link">Make one</a>.</p>`
      : `<p class="status-line">Visitors still need one of your ${keyCount} key${keyCount === 1 ? "" : "s"}. <a href="#" class="keys-link">Manage keys</a>.</p>`;
  const hops = HOP_LABELS.filter((label) => !(direct && label === "Shared ingress"))
    .map((label) => `<span class="hop">${escapeHtml(label)}</span>`).join(`<span class="hop-arrow">&rarr;</span>`);
  const routed = Array.isArray(state.routedApps) ? state.routedApps : [];
  const routedRows = routed.length
    ? routed.map((a) => `
        <div class="routed-row">
          <span class="name">${escapeHtml(a.name)}</span>
          <span class="found">:${escapeHtml(String(a.port))} -- /${escapeHtml(a.slug)}/</span>
        </div>
      `).join("")
    : `<p class="status-line">No apps are currently routed.</p>`;
  const routedBlock = direct
    ? `<p class="status-line">Only this app is behind the link.</p>`
    : `<h2>Routed apps ${helpButton("share-routed")}</h2>
    <div class="routed-list">${routedRows}</div>`;
  // The app was started without reading the tunnel's forwarded headers: the CLI found that out and
  // says how to restart it; the commands are shown as they are, never rebuilt here.
  const savesLine = state.savesRefused
    ? `<p class="status-line key-warning">Visitors can open pages but cannot save or sign in yet. Restart the app with these commands; the link stays the same.</p>
    <pre class="log-view" translate="no">${escapeHtml((state.restartCommands || []).join("\n"))}</pre>`
    : "";

  el.innerHTML = `
    <p class="reach-url">${escapeHtml(url)}</p>
    <div class="live-actions">
      <button type="button" id="hosting-copy-btn">Copy link</button>
      <button type="button" id="hosting-open-btn">Open it</button>
      <button type="button" id="hosting-stop-btn" class="destructive">Stop sharing</button>
    </div>
    ${savesLine}
    ${keyLine}
    <div class="hop-strip">${hops} ${helpButton("share-path")}</div>
    ${routedBlock}
  `;
  document.getElementById("hosting-copy-btn").addEventListener("click", () => copyShareUrl(url));
  document.getElementById("hosting-open-btn").addEventListener("click", () => hInvoke("open_url", { url }));
  document.getElementById("hosting-stop-btn").addEventListener("click", stopSharing);
  const keysLink = el.querySelector(".keys-link");
  if (keysLink) keysLink.addEventListener("click", (ev) => { ev.preventDefault(); scrollToKeys(); });
}

// ---------------------------------------------------------------------------------------------
// M9 -- keys. Listed masked; `--new` mints one and its raw value comes back exactly once, in that
// one response. It is never re-displayed after this render cycle -- not stored, not logged, gone
// the moment the user picks another rung or reloads.
// ---------------------------------------------------------------------------------------------

function scrollToKeys() {
  const el = document.getElementById("hosting-detail");
  if (el) el.scrollIntoView({ behavior: "smooth", block: "start" });
}

async function mintHostKey() {
  if (!hostingState.appDir) return;
  const btn = document.getElementById("hosting-new-key-btn");
  if (btn) { btn.disabled = true; btn.textContent = "Minting…"; }
  try {
    const minted = await hInvoke("host_keys", { appDir: hostingState.appDir, new: true });
    hostingState.mintedKey = minted.key || null;
    hostingState.keys = await hInvoke("host_keys", { appDir: hostingState.appDir, new: false });
  } catch (err) {
    document.getElementById("hosting-app-state").textContent = `Could not mint a key -- ${escapeHtml(String(err))}`;
  }
  renderHosting();
}

function renderKeys() {
  const el = document.getElementById("hosting-detail");
  if (!hostingState.appDir) {
    el.innerHTML = "";
    return;
  }
  const keys = hostingState.keys && Array.isArray(hostingState.keys.keys) ? hostingState.keys.keys : [];
  const mintedBanner = hostingState.mintedKey
    ? `
      <div class="minted-key">
        <p><strong>New key:</strong> <code>${escapeHtml(hostingState.mintedKey)}</code></p>
        <p class="status-line">This is the only time it is shown. Copy it now -- NPDev cannot show it again.</p>
      </div>
    `
    : "";
  const rows = keys.length
    ? keys.map((k) => `
        <div class="check-row ok">
          <span class="mark"><span aria-hidden="true">•</span><span class="np-sr-only">Key</span></span>
          <span class="name">${escapeHtml(k.tenant)} / ${escapeHtml(k.actor)}</span>
          <span class="detail">${escapeHtml(k.role)}</span>
          <span class="found">${escapeHtml(k.masked)}</span>
        </div>
      `).join("")
    : `<p class="status-line">No keys yet -- nobody else can get in.</p>`;
  el.innerHTML = `
    <h2>Access keys ${helpButton("share-keys")}</h2>
    <p class="status-line">A key works like a password you hand out: once the app is shared, whoever opens it needs one to get in. Make one, copy it, and send it to the person you share the app with.</p>
    ${mintedBanner}
    <div class="check-list">${rows}</div>
    <button type="button" id="hosting-new-key-btn">New key</button>
  `;
  document.getElementById("hosting-new-key-btn").addEventListener("click", mintHostKey);
}

// ---------------------------------------------------------------------------------------------
// Artboard 2, part 1 -- the ladder. Rung 0 is synthetic (private has no CLI target); rungs 1-4
// group `host_targets`'s own annotated list. `incompatibleReason` is rendered verbatim -- it is
// already a plain-language sentence from the CLI (_run_host_plan_list_targets), never recomputed
// here.
// ---------------------------------------------------------------------------------------------

const RUNG_LABELS = {
  0: "Private",
  1: "Shared by link",
  2: "Permanent address, your own box",
  3: "External free tier",
  4: "External paid host",
};

function pickRung(rung, targetId, provider) {
  hostingState.pickedRung = rung;
  hostingState.pickedTarget = rung >= 3 ? targetId : null;
  hostingState.pickedProvider = rung === 1 ? provider : null;
  hostingState.deployResult = null;
  hostingState.remoteCheck = null;
  renderHosting();
}
window.__hostingPickRung = pickRung;

// Hosting analysis 2026-12-13, plan step 4. The CLI now sends, per target, `needsCard` and what was
// last read on the provider's own pages (`factsCheckedAt`, `factsAgeDays`, `factsStale`,
// `unverifiedFacts`, from npdev_host.facts_status). This file only words them in the person's
// language; whether a fact can be trusted is the CLI's call, never recomputed here.
const hT = (text, params) => (window.NPDevI18n ? window.NPDevI18n.tr(text, params) : text);

// The CLI's field names for "a fact nobody confirmed", as a person would say them.
function factLabel(name) {
  switch (name) {
    case "appMemoryMb": return hT("app memory");
    case "sleepsAfterMin": return hT("when it goes to sleep");
    case "databaseFreeStorageGb": return hT("free database storage");
    case "needsAccount": return hT("whether an account is needed");
    case "needsCard": return hT("whether a card is needed");
    case "renderPlan": return hT("the plan name");
    case "persistentDisk": return hT("the disk");
    case "caveats": return hT("the warnings");
    default: return name;
  }
}

// One short line: does signing up ask for a card. `needsCard` null means nobody confirmed it, a
// different answer from "no card", and is worded as such -- unless the card already carries the
// "details not checked yet" line (staleLine), which says the same thing once instead of twice.
function cardLine(target) {
  if (target.needsCard === true) return hT("Needs a card to sign up");
  if (target.needsCard === false) return hT("No card needed");
  return target.factsStale ? "" : hT("Whether it needs a card is not confirmed");
}

// Owner decision D20 (2026-12-13): a target that goes to sleep is a demonstration, and the card says so
// with the measured wake-up time. `demo`, `demoSleepsAfterMin` and `wakeSecondsMeasured` come from the
// CLI (npdev_host.demo_status); this file only words them. Minutes are rounded up from the measured
// seconds and never below one, so "about 4 min" is what a person reads for the 247 s measurement.
function wakeMinutes(target) {
  return target.wakeSecondsMeasured ? Math.max(1, Math.round(target.wakeSecondsMeasured / 60)) : null;
}

// Owner decision 2026-12-16: when somebody also woke the target on the provider itself, show BOTH numbers --
// the provider's range first (what a person will meet), the slower local test second. The fields come from the
// CLI (npdev_host.demo_status: wakeProviderSecondsMin / Max / MeasuredAt); nothing is computed here.
function providerWake(target) {
  return target.wakeProviderSecondsMin && target.wakeProviderSecondsMax
    ? { min: target.wakeProviderSecondsMin, max: target.wakeProviderSecondsMax, date: target.wakeProviderMeasuredAt }
    : null;
}

function demoLine(target) {
  if (!target.demo) return "";
  const minutes = wakeMinutes(target);
  const provider = providerWake(target);
  if (minutes && provider) {
    return hT("Demonstration: it sleeps when idle; woke in {min} to {max} s on the provider, about {minutes} min in a small test",
      { min: provider.min, max: provider.max, minutes });
  }
  return minutes
    ? hT("Demonstration: it sleeps when idle and takes about {minutes} min to wake", { minutes })
    : hT("Demonstration: it sleeps when idle");
}

function demoDetail(target) {
  if (!target.demo) return "";
  const minutes = wakeMinutes(target);
  const provider = providerWake(target);
  if (minutes && provider) {
    return hT("Not for real work. After {sleep} minutes without visits it sleeps. On the provider, the next visit waited {min} to {max} seconds (measured on {date}). In a test container the size of the free plan it waited about {minutes} min.",
      { sleep: target.demoSleepsAfterMin, min: provider.min, max: provider.max, date: provider.date, minutes });
  }
  return minutes
    ? hT("Not for real work. After {sleep} minutes without visits it sleeps, and the next visit waits about {minutes} min for it to start. That time was measured once in a test container the size of the free plan, not on the provider itself.",
      { sleep: target.demoSleepsAfterMin, minutes })
    : hT("Not for real work. After {sleep} minutes without visits it sleeps, and nobody has measured how long the next visit waits.",
      { sleep: target.demoSleepsAfterMin });
}

// A second line only when the facts are not fresh: a fresh, fully confirmed card stays quiet.
function staleLine(target) {
  if (!target.factsStale) return "";
  return target.factsCheckedAt
    ? hT("Details last checked {days} days ago", { days: target.factsAgeDays })
    : hT("Details not checked against the provider's pages yet");
}

// The picked card's full account of what was read and what was not, below the ladder (outside the
// card buttons: a button holds no other controls and no long text).
function pickedTargetOf(targets) {
  const rung = hostingState.pickedRung;
  if (rung === null || rung === 0) return null;
  return targets.find((t) => t.rung === rung && (
    rung === 1 ? t.id === hostingState.pickedProvider
      : rung >= 3 ? t.id === hostingState.pickedTarget
        : true)) || null;
}

function renderFactsBlock(targets) {
  const target = pickedTargetOf(targets);
  if (!target) return "";
  const lines = [];
  if (!target.factsCheckedAt) {
    lines.push(hT("Nobody has checked these details against the provider's own pages yet."));
  } else if (target.factsStale) {
    lines.push(hT("Checked on {date}, {days} days ago. Read the provider's pages again before you rely on it.",
      { date: target.factsCheckedAt, days: target.factsAgeDays }));
  } else {
    lines.push(hT("Checked on {date} against the provider's own pages.", { date: target.factsCheckedAt }));
  }
  const demo = demoDetail(target);
  if (demo) lines.unshift(demo);
  const unverified = (target.unverifiedFacts || []).map(factLabel);
  if (unverified.length) {
    lines.push(hT("Not confirmed yet: {list}.", { list: unverified.join(", ") }));
  }
  return `<div class="rung-facts">${lines.map((l) => `<p>${escapeHtml(l)}</p>`).join("")}</div>`;
}

function renderTargetCard(target) {
  const disabled = target.compatible === false;
  const picked = hostingState.pickedRung === target.rung &&
    (target.rung < 3 || hostingState.pickedTarget === target.id) &&
    (target.rung !== 1 || hostingState.pickedProvider === target.id);
  const reason = disabled
    ? `<p class="rung-reason">${escapeHtml(target.incompatibleReason)}</p>`
    : `<p class="rung-reason muted">${escapeHtml((target.caveats || [])[0] || target.fit || "")}</p>`;
  const provider = target.rung === 1 ? target.id : null;
  const card = cardLine(target);
  const stale = staleLine(target);
  const demo = demoLine(target);
  return `
    <button type="button" class="rung${picked ? " picked" : ""}${disabled ? " disabled" : ""}"
            ${disabled ? "disabled" : ""}
            data-rung="${target.rung}" data-target="${escapeHtml(target.id)}" data-provider="${escapeHtml(provider || "")}">
      <span class="rung-label">${escapeHtml(target.label)}</span>
      ${reason}
      ${demo ? `<p class="rung-reason rung-demo">${escapeHtml(demo)}</p>` : ""}
      ${card ? `<p class="rung-reason muted rung-card">${escapeHtml(card)}</p>` : ""}
      ${stale ? `<p class="rung-reason muted rung-stale">${escapeHtml(stale)}</p>` : ""}
    </button>
  `;
}

// ---------------------------------------------------------------------------------------------
// Step-by-step guides (owner request 2026-12-15). The CLI sends them inside `host plan --list-targets`
// (`guides`: both languages, placeholders unfilled; `guideContext`: what the placeholders stand for),
// so this file only shows them, in the Manager's language, in a window. Nothing here knows how a host
// works or whether a guide was proven: `status.level` and every sentence come from the CLI's data.
// ---------------------------------------------------------------------------------------------

function guideLang() {
  return window.NPDevI18n && window.NPDevI18n.lang === "pt" ? "pt" : "en";
}

function guideText(value) {
  if (value && typeof value === "object") return value[guideLang()] || value.en || "";
  return value || "";
}

// {app} / {exportDir} / {port} -> this app's own values; left as they are when the CLI did not know them.
function guideFill(text) {
  const context = (hostingState.targets && hostingState.targets.guideContext) || {};
  return String(text).replace(/\{(app|exportDir|port)\}/g, (whole, key) => (context[key] != null ? context[key] : whole));
}

function guideStatusWord(status) {
  const word = status.level === "proven" ? hT("Proven by NPDev on the real provider")
    : status.level === "docs-checked" ? hT("The provider's documentation was read")
      : hT("Not run by NPDev");
  return status.date ? hT("{word} on {date}", { word, date: status.date }) : word;
}

function guideById(id) {
  return ((hostingState.targets && hostingState.targets.guides) || []).find((g) => g.id === id) || null;
}

function guideDialog() {
  let dialog = document.getElementById("guide-dialog");
  if (dialog) return dialog;
  dialog = document.createElement("dialog");
  dialog.id = "guide-dialog";
  dialog.className = "guide-dialog";
  // The guide's own text is already in the person's language; the page-wide translator must not touch it.
  dialog.setAttribute("translate", "no");
  dialog.addEventListener("click", (ev) => {
    if (ev.target === dialog) dialog.close();
  });
  document.body.appendChild(dialog);
  return dialog;
}

function guideStepHtml(step, number, total) {
  const links = (step.links || []).filter((l) => /^https:\/\//.test(l.url)).map((l) =>
    `<p><a href="#" data-guide-link="${escapeHtml(l.url)}">${escapeHtml(guideText(l.label))} &#8599;</a></p>`).join("");
  const fields = (step.fields || []).length
    ? `<p>${escapeHtml(hT("Values to type"))}:</p><table class="guide-fields">${step.fields.map((f) =>
      `<tr><td>${escapeHtml(f.name)}</td><td>${escapeHtml(guideText(f.value))}</td></tr>`).join("")}</table>`
    : "";
  const blocks = [...(step.snippets || []), ...(step.commands || [])].map((c) =>
    `<div class="guide-cmd"><pre>${escapeHtml(guideFill(c))}</pre>` +
    `<button type="button" data-guide-copy>${escapeHtml(hT("Copy"))}</button></div>`).join("");
  const warn = step.warn ? `<div class="guide-warn">${escapeHtml(guideText(step.warn))}</div>` : "";
  return `<div class="guide-step">
    <h3>${escapeHtml(hT("Step {step} of {total}", { step: number, total }))} &mdash; ${escapeHtml(guideText(step.title))}</h3>
    <p>${escapeHtml(guideFill(guideText(step.body)))}</p>${links}${fields}${blocks}${warn}
  </div>`;
}

function guideListItems(title, items) {
  const rows = items.filter(Boolean);
  return rows.length ? `<h2>${escapeHtml(title)}</h2><ul>${rows.join("")}</ul>` : "";
}

function guideBodyHtml(guide) {
  const common = hostingState.targets.guidesCommonNote;
  const steps = guide.steps || [];
  const limits = (guide.limits || []).map((l) => `<li>${escapeHtml(guideText(l))}</li>`);
  const trouble = (guide.troubleshooting || []).map((t) =>
    `<li><strong>${escapeHtml(guideText(t.problem))}</strong><br>${escapeHtml(guideText(t.fix))}</li>`);
  return `
    <p><span class="guide-badge guide-${escapeHtml(guide.status.level)}">${escapeHtml(guideStatusWord(guide.status))}</span></p>
    <p class="guide-muted">${escapeHtml(guideText(guide.status.note))}</p>
    <p>${escapeHtml(guideText(guide.summary))}</p>
    <div class="guide-card"><strong>${escapeHtml(hT("About a card"))}.</strong> ${escapeHtml(guideText(guide.card))}</div>
    ${common ? `<p class="guide-muted">${escapeHtml(guideText(common))}</p>` : ""}
    ${steps.map((s, i) => guideStepHtml(s, i + 1, steps.length)).join("")}
    ${guideListItems(hT("Limits you should know"), limits)}
    ${guideListItems(hT("If something goes wrong"), trouble)}`;
}

function bindGuideDialog(dialog) {
  dialog.querySelector("[data-guide-close]").addEventListener("click", () => dialog.close());
  dialog.querySelectorAll("[data-guide-open]").forEach((btn) =>
    btn.addEventListener("click", () => showGuide(btn.dataset.guideOpen)));
  dialog.querySelectorAll("[data-guide-back]").forEach((btn) =>
    btn.addEventListener("click", () => showGuideList()));
  dialog.querySelectorAll("[data-guide-link]").forEach((a) => a.addEventListener("click", (ev) => {
    ev.preventDefault();
    // The system browser, never inside this window: a provider's sign-up page is not part of the app.
    hInvoke("open_url", { url: a.dataset.guideLink }).catch(() => {});
  }));
  dialog.querySelectorAll("[data-guide-copy]").forEach((btn) => btn.addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(btn.parentNode.querySelector("pre").textContent);
      btn.textContent = hT("Copied");
      setTimeout(() => { btn.textContent = hT("Copy"); }, 1200);
    } catch (_) { /* the text is on screen; the person can select it */ }
  }));
}

function showGuideList() {
  const guides = (hostingState.targets && hostingState.targets.guides) || [];
  const dialog = guideDialog();
  dialog.innerHTML = `<div class="guide-frame">
    <h2>${escapeHtml(hT("Step-by-step guides"))}</h2>
    <p class="guide-muted">${escapeHtml(hT("Choose what you want to do. Each guide lists the steps, the links to open and the commands to copy."))}</p>
    <ul class="guide-list">${guides.map((g) => `<li><button type="button" class="guide-row" data-guide-open="${escapeHtml(g.id)}">
      <span class="guide-row-title">${escapeHtml(guideText(g.title))}</span>
      <span class="guide-badge guide-${escapeHtml(g.status.level)}">${escapeHtml(guideStatusWord(g.status))}</span></button></li>`).join("")}</ul>
    <div class="guide-actions"><button type="button" data-guide-close>${escapeHtml(hT("Close"))}</button></div>
  </div>`;
  bindGuideDialog(dialog);
  if (!dialog.open) dialog.showModal();
}

function showGuide(id) {
  const guide = guideById(id);
  if (!guide) return;
  const dialog = guideDialog();
  dialog.innerHTML = `<div class="guide-frame">
    <p><button type="button" data-guide-back>&larr; ${escapeHtml(hT("All step-by-step guides"))}</button></p>
    <h2>${escapeHtml(guideText(guide.title))}</h2>
    ${guideBodyHtml(guide)}
    <div class="guide-actions"><button type="button" data-guide-close>${escapeHtml(hT("Close"))}</button></div>
  </div>`;
  bindGuideDialog(dialog);
  dialog.querySelector(".guide-frame").scrollTop = 0;
  if (!dialog.open) dialog.showModal();
}

// Under the ladder: the picked target's own guide, and the list of all of them. Hidden when the CLI
// sent none (an older CLI), so this never shows a button that opens an empty window.
function renderGuideLinks(targets) {
  if (!hostingState.targets || !(hostingState.targets.guides || []).length) return "";
  const picked = pickedTargetOf(targets);
  const own = picked && picked.guideId ? guideById(picked.guideId) : null;
  return `<p class="rung-guides">
    ${own ? `<button type="button" class="primary" data-guide-open="${escapeHtml(own.id)}">${escapeHtml(
      hT("Step-by-step guide for {name}", { name: picked.label }))}</button>` : ""}
    <button type="button" data-guide-list>${escapeHtml(hT("All step-by-step guides"))}</button>
  </p>`;
}

function bindGuideLinks(el) {
  el.querySelectorAll(".rung-guides [data-guide-open]").forEach((btn) =>
    btn.addEventListener("click", () => showGuide(btn.dataset.guideOpen)));
  const list = el.querySelector(".rung-guides [data-guide-list]");
  if (list) list.addEventListener("click", showGuideList);
}

function renderLadder() {
  const el = document.getElementById("hosting-ladder");
  if (!hostingState.appDir) {
    el.innerHTML = "";
    return;
  }
  if (!hostingState.targets || !hostingState.targets.ok) {
    el.innerHTML = `<p class="status-line">NPDev could not list the ways to share this app right now. Check that NPDev is installed (Install), then open this screen again.</p>`;
    return;
  }
  const byRung = {};
  for (const target of hostingState.targets.targets || []) {
    (byRung[target.rung] = byRung[target.rung] || []).push(target);
  }
  const privatePicked = hostingState.pickedRung === 0;
  const groups = [`
    <div class="rung-group">
      <h3>0 &middot; ${escapeHtml(RUNG_LABELS[0])} ${helpButton("rung-0")}</h3>
      <button type="button" class="rung${privatePicked ? " picked" : ""}" data-rung="0" data-target="" data-provider="">
        <span class="rung-label">Nobody but you can reach it</span>
        <p class="rung-reason muted">The safest state -- nothing is exposed.</p>
      </button>
    </div>
  `];
  for (const rung of [1, 2, 3, 4]) {
    if (!byRung[rung]) continue;
    groups.push(`
      <div class="rung-group">
        <h3>${rung} &middot; ${escapeHtml(RUNG_LABELS[rung])} ${helpButton(`rung-${rung}`)}</h3>
        ${byRung[rung].map(renderTargetCard).join("")}
      </div>
    `);
  }
  const allTargets = hostingState.targets.targets || [];
  el.innerHTML = `<div class="ladder">${groups.join("")}</div>${renderFactsBlock(allTargets)}${renderGuideLinks(allTargets)}`;
  bindGuideLinks(el);
  el.querySelectorAll(".rung:not(.disabled)").forEach((btn) => {
    btn.addEventListener("click", () => {
      const rung = Number(btn.dataset.rung);
      pickRung(rung, btn.dataset.target || null, btn.dataset.provider || null);
    });
  });
}

// ---------------------------------------------------------------------------------------------
// Artboard 2, part 2 -- the check list. Findings map onto .check-row/.check-list from app.css
// unchanged: "ok"/"warn"/"fix" (the CLI's vocabulary) render as "pass"/"warn"/"fail" (the CSS's),
// and `finding.detail` is rendered verbatim -- it is already the plain-language consequence
// sentence, never paraphrased here.
// ---------------------------------------------------------------------------------------------

function hostMarkFor(status) {
  if (status === "ok") return "✓";
  if (status === "fix") return "✗";
  return "!";
}

function hostRowClass(status) {
  if (status === "ok") return "pass";
  if (status === "fix") return "fail";
  return "warn";
}

function renderChecks() {
  const el = document.getElementById("hosting-checks");
  if (!hostingState.appDir) {
    el.innerHTML = "";
    return;
  }
  const check = hostingState.check;
  if (!check || !Array.isArray(check.findings)) {
    // No plan yet (`host check` refuses with "run `npdev host plan` first" until a rung has been
    // picked and applied) -- the ladder above is exactly the next step, so point at it rather than
    // showing an error the user cannot act on.
    el.innerHTML = `<p class="status-line">Pick a way to share this app above to see its checks.</p>`;
    return;
  }
  const rows = check.findings.map((finding) => {
    const cls = hostRowClass(finding.status);
    // The one check row this screen points somewhere else: a key is minted from the Keys panel
    // (M9), not from a fix this row could apply itself. An app without sign-in has no key to make:
    // its row is not fixable and shows what to change instead.
    const keysBtn = finding.id === "auth-fail-closed" && (finding.status === "ok" || finding.fixable)
      ? `<button type="button" class="keys-jump-btn">Manage keys</button>`
      : "";
    const fixNote = !keysBtn && finding.status === "fix" && finding.fix && !finding.fixable
      ? `<span class="found">${escapeHtml(finding.fix)}</span>`
      : "";
    return `
      <div class="check-row ${cls}">
        <span class="mark">${hostMarkFor(finding.status)}</span>
        <span class="name">${escapeHtml(finding.title)}</span>
        <span class="detail" title="${escapeHtml(finding.detail)}">${escapeHtml(finding.detail)}</span>
        ${keysBtn || fixNote}
      </div>
    `;
  });
  el.innerHTML = `<h3>Before sharing: what a visitor would hit ${helpButton("share-checks")}</h3><div class="check-list">${rows.join("")}</div>`;
  const jump = el.querySelector(".keys-jump-btn");
  if (jump) jump.addEventListener("click", scrollToKeys);
}

// ---------------------------------------------------------------------------------------------
// The primary action -- "Fix N things, then share". NEVER disabled: a blocked preflight is a step
// this button takes, not a wall it stops at. Label comes from `counts` alone (warnings never
// block, only `fix` findings do); pressing it fixes what can be fixed, re-renders from the
// response `check` already carries (no second `host check` call), then shares.
// ---------------------------------------------------------------------------------------------

function primaryLabel() {
  if (hostingState.busy) return "Working…";
  const counts = hostingState.check && hostingState.check.counts;
  const fixCount = counts ? counts.fix : 0;
  if (fixCount > 0) return `Fix ${fixCount} thing${fixCount === 1 ? "" : "s"}, then share`;
  return "Share by link";
}

// ---------------------------------------------------------------------------------------------
// Artboard 3 -- visible progress. `host_share_streaming` is fire-and-forget on the Rust side; this
// listener is the only place progress state lives. Steps "ingress"/"tunnel"/"confirm" tick
// together around the one blocking `host share` call (see run_host_share_streaming's own comment
// for why: the CLI has no incremental output for that call to report honestly).
// ---------------------------------------------------------------------------------------------

const PROGRESS_STEPS = [
  { id: "check", label: "Checking this app" },
  { id: "fix", label: "Fixing what can be fixed automatically" },
  { id: "ingress", label: "Choosing where the tunnel points" },
  { id: "tunnel", label: "Opening the tunnel" },
  { id: "confirm", label: "Confirming the address" },
];

function renderProgress() {
  const el = document.getElementById("hosting-progress");
  if (!hostingState.progress) {
    el.hidden = true;
    el.innerHTML = "";
    return;
  }
  el.hidden = false;
  el.innerHTML = PROGRESS_STEPS.map((step) => {
    const s = hostingState.progress[step.id] || { status: "pending" };
    const mark = { pending: "…", running: "…", done: "✓", skipped: "–", error: "✗" }[s.status] || "…";
    return `
      <div class="progress-step ${s.status}">
        <span class="mark">${mark}</span>
        <span class="name">${escapeHtml(step.label)}</span>
        ${s.detail ? `<span class="detail">${escapeHtml(s.detail)}</span>` : ""}
      </div>
    `;
  }).join("");
}

async function runPrimaryAction() {
  if (hostingState.busy || !hostingState.appDir) return;
  hostingState.busy = true;
  hostingState.progress = {};
  for (const step of PROGRESS_STEPS) hostingState.progress[step.id] = { status: "pending" };
  renderActions();
  renderProgress();

  const appDir = hostingState.appDir;
  const check = hostingState.check;
  const planned = check && typeof check.rung === "number";
  const needsPlan = !planned || check.rung !== hostingState.pickedRung ||
    (hostingState.pickedRung >= 3 && check.target !== hostingState.pickedTarget);

  const unlisten = await hListen("host-event", async (event) => {
    const payload = event.payload;
    if (payload.kind === "step") {
      hostingState.progress[payload.id] = { status: payload.status, detail: payload.detail };
      renderProgress();
      return;
    }
    if (payload.kind === "done") {
      unlisten();
      hostingState.busy = false;
      hostingState.progress = null;
      // The stream reports what it saw at the time; re-read status fresh rather than trusting a
      // `share` payload that may be null (blocked, or an error mid-sequence).
      try {
        hostingState.status = await hInvoke("host_status", { appDir });
      } catch (_err) {
        // leave whatever status was last known -- a status read failing here is not this action's
        // failure to report.
      }
      if (payload.check) hostingState.check = payload.check;
      renderHosting();
      // `host share` can refuse after the checks passed (already shared, tunnel program failed).
      const share = payload.share;
      if (share && share.ok === false && share.error) {
        document.getElementById("hosting-app-state").textContent = `Could not share this app -- ${share.error.message}`;
      }
    }
  });

  try {
    await hInvoke("host_share_streaming", {
      appDir,
      rung: hostingState.pickedRung,
      target: hostingState.pickedRung >= 3 ? hostingState.pickedTarget : null,
      needsPlan,
      provider: hostingState.pickedProvider,
    });
  } catch (err) {
    unlisten();
    hostingState.busy = false;
    hostingState.progress = null;
    document.getElementById("hosting-app-state").textContent = `Could not share this app -- ${escapeHtml(String(err))}`;
    renderHosting();
  }
}

function renderActions() {
  const el = document.getElementById("hosting-actions");
  if (!hostingState.appDir || hostingState.pickedRung === null) {
    el.innerHTML = "";
    return;
  }
  if (hostingState.pickedRung >= 3) {
    // External hosting: `host deploy` (artboards 5/6), not `host share`. Needs a compatible target
    // picked first -- an incompatible one is disabled in the ladder and cannot reach this button.
    const disabled = !hostingState.pickedTarget;
    el.innerHTML = `<button type="button" id="hosting-deploy-btn" class="primary"${disabled ? " disabled" : ""}>Deploy</button>`;
    if (!disabled) document.getElementById("hosting-deploy-btn").addEventListener("click", runDeployAction);
    return;
  }
  el.innerHTML = `<button type="button" id="hosting-primary-btn" class="primary">${escapeHtml(primaryLabel())}</button>`;
  document.getElementById("hosting-primary-btn").addEventListener("click", runPrimaryAction);
}

// ---------------------------------------------------------------------------------------------
// M10/M11 -- external hosting. `host deploy` reads its target from host.definition.json (there is
// no `--target` flag on deploy itself -- the target is chosen once, at plan time), so this action
// plans first if the pick changed, exactly like runPrimaryAction does for share.
// ---------------------------------------------------------------------------------------------

async function runDeployAction() {
  if (hostingState.busy || !hostingState.appDir || !hostingState.pickedTarget) return;
  hostingState.busy = true;
  hostingState.deployResult = null;
  hostingState.remoteCheck = null;
  renderActions();
  renderOffer();
  renderDeploy();
  try {
    const check = hostingState.check;
    const planned = check && typeof check.rung === "number";
    const needsPlan = !planned || check.rung !== hostingState.pickedRung || check.target !== hostingState.pickedTarget;
    if (needsPlan) {
      await hInvoke("host_plan", {
        appDir: hostingState.appDir, rung: hostingState.pickedRung, target: hostingState.pickedTarget,
      });
    }
    hostingState.deployResult = await hInvoke("host_deploy", { appDir: hostingState.appDir });
  } catch (err) {
    document.getElementById("hosting-app-state").textContent = `Could not deploy this app -- ${escapeHtml(String(err))}`;
  } finally {
    hostingState.busy = false;
    renderHosting();
  }
}

// Artboard 5: the CLI's best refusal turned into an action. Nothing is written until the button is
// pressed -- the offer only READS the mismatch host_deploy already reported.
async function rebuildOnRequiredEngine() {
  const result = hostingState.deployResult;
  if (!result || result.ok !== false || !hostingState.appDir) return;
  const target = (hostingState.targets && hostingState.targets.targets || [])
    .find((t) => t.id === hostingState.pickedTarget);
  const requiredEngine = target && target.requiresEngine;
  if (!requiredEngine) return;
  const btn = document.getElementById("hosting-rebuild-btn");
  if (btn) { btn.disabled = true; btn.textContent = "Rebuilding…"; }
  try {
    await hInvoke("rebuild_app_engine", { appDir: hostingState.appDir, engine: requiredEngine });
    // The engine just changed underneath the existing plan/checks -- read everything fresh rather
    // than patching hostingState piecemeal.
    await loadHosting();
    await runDeployAction();
  } catch (err) {
    document.getElementById("hosting-app-state").textContent = `Rebuild failed -- ${escapeHtml(String(err))}`;
    if (btn) { btn.disabled = false; btn.textContent = "Rebuild"; }
  }
}

function renderOffer() {
  const el = document.getElementById("hosting-offer");
  const result = hostingState.deployResult;
  const isMismatch = result && result.ok === false && result.code === "ENGINE_MISMATCH";
  if (!isMismatch) {
    el.hidden = true;
    el.innerHTML = "";
    return;
  }
  el.hidden = false;
  const target = (hostingState.targets && hostingState.targets.targets || [])
    .find((t) => t.id === hostingState.pickedTarget);
  const requiredEngine = target ? target.requiresEngine : null;
  el.innerHTML = `
    <h2>This app cannot deploy to ${escapeHtml(target ? target.label : hostingState.pickedTarget)} as it is</h2>
    <p class="detail">${escapeHtml(result.detail || "").replace(/\n/g, "<br>")}</p>
    <p class="status-line key-warning">The records currently in the app do not come with it -- a rebuild starts this app's data over.</p>
    <p class="status-line">Nothing happens until you press the button below.</p>
    ${requiredEngine
      ? `<button type="button" id="hosting-rebuild-btn">Rebuild on ${escapeHtml(requiredEngine)}</button>`
      : ""}
  `;
  const rebuildBtn = document.getElementById("hosting-rebuild-btn");
  if (rebuildBtn) rebuildBtn.addEventListener("click", rebuildOnRequiredEngine);
}

// Artboard 6: the hand-off. `requiredEnv[VAR].source` is data, not a hardcoded list -- "you" is the
// actionable checklist, "npdev" collapses into one line naming how many were already resolved.
async function runRemoteCheck() {
  const url = document.getElementById("hosting-remote-url").value.trim();
  if (!url || !hostingState.appDir) return;
  const btn = document.getElementById("hosting-remote-check-btn");
  if (btn) { btn.disabled = true; btn.textContent = "Checking…"; }
  try {
    hostingState.remoteCheck = await hInvoke("host_check", { appDir: hostingState.appDir, fix: false, remote: url });
  } catch (err) {
    document.getElementById("hosting-app-state").textContent = `Could not check the remote deployment -- ${escapeHtml(String(err))}`;
  }
  renderDeploy();
}

function renderRemoteCheckRows() {
  if (!hostingState.remoteCheck || !Array.isArray(hostingState.remoteCheck.findings)) return "";
  const rows = hostingState.remoteCheck.findings.map((finding) => {
    // A remote check that could not see something says so -- rendered as its own muted state,
    // never as a green tick standing in for "we don't know".
    const cls = finding.status === "unknown" ? "na" : hostRowClass(finding.status);
    const mark = finding.status === "unknown" ? "?" : hostMarkFor(finding.status);
    return `
      <div class="check-row ${cls}">
        <span class="mark">${mark}</span>
        <span class="name">${escapeHtml(finding.title)}</span>
        <span class="detail" title="${escapeHtml(finding.detail)}">${escapeHtml(finding.detail)}</span>
      </div>
    `;
  });
  return `<h3>Remote check ${helpButton("share-remote-check")}</h3><div class="check-list">${rows.join("")}</div>`;
}

function renderDeploy() {
  const el = document.getElementById("hosting-deploy");
  const result = hostingState.deployResult;
  if (!result || result.ok !== true) {
    el.hidden = true;
    el.innerHTML = "";
    return;
  }
  el.hidden = false;
  const written = Array.isArray(result.written) ? result.written : [];
  const env = result.requiredEnv || {};
  const youVars = Object.entries(env).filter(([, v]) => v.source === "you");
  const npdevVars = Object.entries(env).filter(([, v]) => v.source === "npdev");

  const writtenChips = written.length
    ? written.map((path) => `<span class="hop">${escapeHtml(folderLeaf(path))}</span>`).join("")
    : `<p class="status-line">This target needs no deployment manifest.</p>`;

  const youRows = youVars.map(([name, info]) => `
    <div class="check-row fail">
      <span class="mark"><span aria-hidden="true">✗</span><span class="np-sr-only">Missing</span></span>
      <span class="name">${escapeHtml(name)}</span>
      <span class="detail" title="${escapeHtml(info.why || "")}">${escapeHtml(info.why || "")}</span>
      <button type="button" class="env-copy-btn" data-name="${escapeHtml(name)}">Copy name</button>
    </div>
  `).join("");

  el.innerHTML = `
    <h2>Deploying to ${escapeHtml(result.target)}</h2>
    <div class="hop-strip">${writtenChips}</div>
    <h3>You must supply ${youVars.length} ${helpButton("share-deploy-vars")}</h3>
    <div class="check-list">${youRows || `<p class="status-line">Nothing -- NPDev resolved everything this target needs.</p>`}</div>
    ${npdevVars.length ? `<p class="status-line">NPDev already filled in the other ${npdevVars.length}.</p>` : ""}
    <div class="picker-row">
      <input type="text" id="hosting-remote-url" placeholder="https://your-app.onrender.com" />
      <button type="button" id="hosting-remote-check-btn">Check it again</button>
    </div>
    ${renderRemoteCheckRows()}
  `;
  el.querySelectorAll(".env-copy-btn").forEach((btn) => {
    btn.addEventListener("click", () => navigator.clipboard.writeText(btn.dataset.name));
  });
  document.getElementById("hosting-remote-check-btn").addEventListener("click", runRemoteCheck);
}

// ---------------------------------------------------------------------------------------------
// Single render entry point. Each panel decides its own visibility from hostingState -- no panel
// toggles another panel.
// ---------------------------------------------------------------------------------------------

function renderHosting() {
  renderReach();
  renderLive();
  renderLadder();
  renderKeys();
  renderChecks();
  renderActions();
  renderProgress();
  renderOffer();
  renderDeploy();
}

async function initHosting() {
  hostingState.mintedKey = null;
  await refreshHostingAppPicker();
  await loadHosting();
}

window.__npdevRefreshHosting = initHosting;

document.addEventListener("DOMContentLoaded", initHosting);
