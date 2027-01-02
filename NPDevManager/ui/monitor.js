// The Monitor -- MONITOR_PLAN B3/B4/B5/B7.
//
// Every card is a thin render of what `npdev monitor scan|probe` returned. Nothing here decides what
// counts as an app, what counts as healthy, or which process owns a port: those answers come from
// the CLI, so this window and a terminal cannot reach different conclusions about the same machine.
//
// The one thing this file DOES own is how a state is drawn -- and one of those states exists because
// the naive version was wrong: `port-conflict` (a healthy app is on this app's port, but it is a
// DIFFERENT app) is drawn as its own red state rather than as green, because the first live test of
// the probe reported a stopped app as running for exactly that reason.

const { invoke: mInvoke } = window.__TAURI__.core;
const { listen: mListen } = window.__TAURI__.event;

const MONITOR_REFRESH_MS = 30000;

const monitorState = {
  apps: [],
  filter: "all",
  view: "grid",
  inspectPaths: [],
  selected: null,
  timer: null,
  paused: false,
  armed: new Map(), // B5: which destructive control is armed, and when it armed
};

// ---------------------------------------------------------------------------------------------
// Small helpers
// ---------------------------------------------------------------------------------------------

function esc(value) {
  const div = document.createElement("div");
  div.textContent = value == null ? "" : String(value);
  return div.innerHTML.replace(/"/g, "&quot;").replace(/'/g, "&#39;");
}

function toast(message, bad) {
  const el = document.getElementById("monitor-toast");
  el.textContent = message;
  el.className = "toast show" + (bad ? " bad" : "");
  clearTimeout(toast._t);
  toast._t = setTimeout(() => (el.className = "toast"), 3600);
}

/** The five states the CLI can report, mapped to the four the CRT knows how to tint. `starting` and
 *  `port-conflict` are NOT folded into running/error: a card that says "starting" during the ~24s
 *  boot stops users learning to ignore red, and a port conflict has a different fix than a crash. */
const STATUS_LABEL = {
  running: "● RUNNING",
  starting: "◐ STARTING",
  stopped: "○ STOPPED",
  error: "▲ ERROR",
  "port-conflict": "▲ PORT TAKEN",
  unknown: "— NO SIGNAL",
  "not-an-app": "— NOT AN APP",
};

const LED_FOR = {
  running: "ok", starting: "info", stopped: "warn",
  error: "err", "port-conflict": "err", unknown: "off", "not-an-app": "off",
};

function statusOf(app) {
  return app.status === "not-an-app" ? "not-an-app" : (app.health || "unknown");
}

function shortPath(value, keep = 46) {
  if (!value) return "—";
  return value.length <= keep ? value : "…" + value.slice(-(keep - 1));
}

// ---------------------------------------------------------------------------------------------
// Inspect paths (D7)
// ---------------------------------------------------------------------------------------------

async function loadInspectPaths() {
  monitorState.inspectPaths = await mInvoke("get_inspect_paths").catch(() => []);
  renderInspectPaths();
}

// Read-only since the list became Install step 5. Two writable editors of one list is how the two
// come to disagree, and this screen's job is scanning the folders, not deciding which they are --
// ✎ EDIT jumps to the one place that owns them.
function renderInspectPaths() {
  const holder = document.getElementById("inspect-chips");
  holder.innerHTML = monitorState.inspectPaths.length
    ? monitorState.inspectPaths.map((p) => `<span class="chip">${esc(p)}</span>`).join(" ")
    : `<span class="chip">none — add one in Install ▸ 5</span>`;
}

// ---------------------------------------------------------------------------------------------
// Scan + render
// ---------------------------------------------------------------------------------------------

async function refreshMonitor() {
  const grid = document.getElementById("monitor-grid");
  if (!monitorState.apps.length) {
    grid.innerHTML = `<p class="subtitle">scanning…</p>`;
  }
  // Re-read every time, not once at startup: the list is now owned by Install step 5, so it can
  // change while this screen is hidden. `__npdevRefreshMonitor` fires on tab entry, which is
  // exactly when someone who just edited it comes back to look.
  await loadInspectPaths();
  try {
    const result = await mInvoke("monitor_scan", { includeInfo: false });
    monitorState.apps = result.apps || [];
    monitorState.searched = result.searched || [];
    monitorState.notGenerated = await findNotGenerated(monitorState.apps);
    renderMonitor();
  } catch (err) {
    // A version mismatch is not a scan failure, and it has a different fix. The CLI wrapper turns
    // argparse's usage dump into one sentence; showing it plainly beats "could not scan" followed by
    // forty lines of choices.
    const message = String(err);
    grid.innerHTML = message.includes("has no `npdev monitor`")
      ? `<div class="pane"><h3>This NPDev version is too old for the Monitor</h3>
           <p class="subtitle">${esc(message)}</p></div>`
      : `<p class="subtitle">could not scan: ${esc(message)}</p>`;
  }
}

function renderMonitor() {
  const counts = {};
  for (const app of monitorState.apps) {
    const state = statusOf(app);
    counts[state] = (counts[state] || 0) + 1;
  }
  document.getElementById("monitor-counts").innerHTML = [
    ["running", "running"], ["starting", "starting"], ["stopped", "stopped"],
    ["error", "error"], ["port-conflict", "port taken"], ["unknown", "no signal"],
  ]
    .filter(([key]) => counts[key])
    .map(([key, label]) => `<span class="count"><span class="led ${LED_FOR[key]}" aria-hidden="true"></span> ${counts[key]} ${label}</span>`)
    .join("");

  const grid = document.getElementById("monitor-grid");
  grid.className = "grid" + (monitorState.view === "list" ? " list" : "");

  const visible = monitorState.apps.filter((app) => {
    const state = statusOf(app);
    if (monitorState.filter === "all") return true;
    if (monitorState.filter === "running") return state === "running" || state === "starting";
    if (monitorState.filter === "attention") return state === "error" || state === "port-conflict";
    if (monitorState.filter === "idle") return state === "stopped" || state === "unknown";
    return true;
  });

  const pendingShown = monitorState.filter === "all" && (monitorState.notGenerated || []).length > 0;
  if (!visible.length && !pendingShown) {
    grid.innerHTML = emptyStateHtml();
    return;
  }
  grid.innerHTML = visible.map(cardHtml).join("") + (monitorState.filter === "all" ? notGeneratedHtml() : "");
  wireCards();
  wireNotGenerated(grid);
}

// Apps the Manager created (`npdev init`) that have never been generated: no `_ops` yet, so the scan
// -- which recognises an app by its contents -- cannot list them. Without this they vanished, and
// "No generated apps found" right after creating one read as "the Monitor is broken".
async function findNotGenerated(scanned) {
  let created = [];
  try {
    created = await mInvoke("list_apps");
  } catch {
    return [];
  }
  const norm = (dir) => String(dir || "").replace(/[\\/]+$/, "").toLowerCase();
  const found = new Set(scanned.map((app) => norm(app.appDir)));
  // `npdev init <d>` generates into `<d>-app`, so either directory counts as generated.
  return created.filter((app) => !found.has(norm(app.directory)) && !found.has(norm(app.directory) + "-app"));
}

// One card per not-yet-generated app, in the same wall as the others: a note under the grid read as
// "the Monitor only knows one app". Its single action is the step that makes it a real app.
function notGeneratedHtml() {
  return (monitorState.notGenerated || [])
    .map((app) => {
      const dir = esc(app.directory);
      return `
  <article class="crt" data-status="unknown" data-dir="${dir}">
    <div class="screen">
      <div class="phos">
        <div class="scr-head">
          <span class="app">${esc((app.name || "").toUpperCase())}</span>
          <span class="st">NEW</span>
        </div>
        <hr class="scr-rule">
        <dl class="kv"><dt>MODEL</dt><dd><span title="${dir}">${esc(shortPath(app.directory))}</span></dd></dl>
        <div class="nosignal flow"><b>NOT GENERATED YET</b><span>created as a model only -- run it once to generate, build and start it</span></div>
        <p class="scr-msg"><button class="btn" data-run-new="${dir}">&#9654; GENERATE &amp; RUN</button></p>
      </div>
    </div>
  </article>`;
    })
    .join("");
}

function wireNotGenerated(grid) {
  grid.querySelectorAll("[data-run-new]").forEach((btn) => {
    btn.addEventListener("click", (ev) => {
      ev.stopPropagation();
      // The Run tab's folder field accepts the model directory `npdev init` created.
      document.getElementById("run-app-dir").value = btn.dataset.runNew;
      if (window.NPDevWorkspace) window.NPDevWorkspace.select({ directory: btn.dataset.runNew });
      window.__npdevShowScreen("run");
    });
  });
}

function emptyStateHtml() {
  if (monitorState.apps.length) {
    return `<p class="subtitle">No app matches this filter.</p>`;
  }

  // Never a blank panel. On a fresh machine with nothing configured, the honest answer is "we did
  // not look anywhere yet", and it says how to change that.
  return `
    <div class="pane">
      <h3>No generated apps found</h3>
      <p class="subtitle">
        The Monitor shows the apps this Manager created, plus anything found under the inspect paths
        above. It recognises an app by its contents — an <code>_ops</code> directory plus either a
        <code>.npdev-root</code> marker or <code>_ops/resolved-db-plan.json</code> — never by folder
        name.
      </p>
      <p class="subtitle">Add the folder your apps are generated into, then press INSPECT.</p>
    </div>`;
}

// MON-9. Three states, and the third one is the reason this exists rather than a boolean.
//
// An app generated before `schemaLifecycle` was written into `_ops/resolved-db-plan.json` has no
// answer to give, and is shown as UNKNOWN with the fix. Defaulting it to PRESERVED would be a
// reassurance the data cannot support -- and the entire point of showing this is that an app which
// silently empties itself on every start must not be able to look like one that does not.
function dataPolicyBadge(app) {
  const policy = app.dataPolicy || "unknown";
  const strategy = (app.schemaLifecycle && app.schemaLifecycle.strategy) || null;
  if (policy === "ephemeral") {
    return `<span class="badge ephemeral" title="schemaLifecycle.strategy=${esc(strategy || "Ephemeral")}"`
      + `>EPHEMERAL</span> <small>wiped on every start</small>`;
  }
  if (policy === "preserved") {
    return `<span class="badge preserved" title="schemaLifecycle.strategy=${esc(strategy || "?")}"`
      + `>PRESERVED</span>`;
  }
  return `<span class="badge unknownpolicy">—</span> <small>(regenerate to see)</small>`;
}

// Wave 4 (2026-09-25): only present on a deep probe (--include-info) of a RUNNING app that knows
// both its own model path and its Super User key -- see the gating in npdev_cli.py's `run_monitor`
// probe branch. Absent (not merely false) on every other card, so this only ever renders in the
// Inspector, never the lightweight scan grid.
function modelSyncBadge(probe) {
  const sync = probe.modelSync;
  if (!sync) return "";
  if (!sync.ok) {
    return `<span class="badge syncunknown" title="${esc(sync.message || "")}">SYNC UNKNOWN</span>`;
  }
  return sync.inSync
    ? `<span class="badge synced">IN SYNC</span>`
    : `<span class="badge diverged" title="${esc(sync.message || "")}">DIVERGED</span>`;
}

// TRUTH-1: the app's truth rollup (npdev_truth.py via `monitor probe`'s `truth` field) as a badge + two
// links. The badge is the lowest concept level the evidence SUPPORTS; the tooltip carries what the model
// declares and the stale/failed evidence counts. Display only: no truth state disables anything, and a
// missing rollup is a dashed "?" badge, never an error.
const TRUTH_LABEL = { T0: "Idea", T1: "Declared", T2: "Generated", T3: "RunsLocally", T4: "Tested", T5: "EvidenceBacked", T6: "ReleaseApproved" };
function truthRow(app) {
  const t = app.truth;
  if (!t) return "<small>—</small>";
  if (!t.lowestSupported) {
    return `<span class="badge truthunknown" title="${esc(t.unknownReason || "no truth rollup could be built for this app")}">TRUTH ?</span>`;
  }
  const rank = Number(String(t.lowestSupported).slice(1));
  const cls = rank >= 4 ? "truthhigh" : rank === 3 ? "truthmid" : "truthlow";
  const flags = [];
  if (t.staleEvidence) flags.push(`${t.staleEvidence} stale`);
  if (t.failedEvidence) flags.push(`${t.failedEvidence} failed`);
  if (t.overclaims) flags.push(`${t.overclaims} overclaimed`);
  const tip = `lowest supported by evidence: ${t.lowestSupported} ${TRUTH_LABEL[t.lowestSupported] || ""}; `
    + `lowest declared by the model: ${t.lowestDeclared || "unknown"}; ${t.conceptCount} concept(s), `
    + `${t.testedConcepts} tested (T4+)${flags.length ? "; " + flags.join(", ") : ""}`
    + `${t.live ? "" : "; app not running, so no T3 (RunsLocally) claim"}`;
  const rollupTarget = t.rollupPath || app.opsDir || "";
  const rollupTip = t.rollupPath
    ? "open the truth rollup file (npdev-truth-rollup.v1) this badge was joined from"
    : "no rollup file yet: run `npdev truth --app <dir> --write`; opens the _ops folder";
  // The rollup is a file, its stand-in (the _ops folder) is not: each has its own command.
  const rollupKind = t.rollupPath ? "data-truth-file" : "data-truth-folder";
  const rollupLink = rollupTarget
    ? ` <a href="#" class="truthlink" ${rollupKind}="${esc(rollupTarget)}" title="${esc(rollupTip)}">rollup</a>`
    : "";
  const boxLink = app.baseUrl && statusOf(app) === "running"
    ? ` <a href="#" class="truthlink" data-truth-url="${esc(app.baseUrl)}/npdev-business-ui/#concept-__boxview__" title="open this app's Box Inspector (super-user sign-in required)">box view</a>`
    : "";
  return `<span class="badge ${cls}" title="${esc(tip)}">${esc(t.lowestSupported)} ${esc(TRUTH_LABEL[t.lowestSupported] || "")}</span>`
    + (flags.length ? ` <small>${esc(flags.join(" · "))}</small>` : "") + rollupLink + boxLink;
}

function cardHtml(app) {
  const state = statusOf(app);
  const dir = esc(app.appDir);
  const kv = [
    ["URL", app.baseUrl ? `${esc(app.baseUrl)} <small>(probed on 127.0.0.1)</small>` : "—"],
    ["DB", esc(app.engine || "—") + (app.connection && app.connection.database ? ` · ${esc(app.connection.database)}` : "")],
    // MON-9: does this app KEEP its rows? Placed directly under DB because that is the line a
    // reader is already looking at when the question occurs to them.
    ["DATA", dataPolicyBadge(app)],
    ["APP", `<span title="${dir}">${esc(shortPath(app.appDir))}</span>`],
    ["OPS", app.opsDir ? esc(shortPath(app.opsDir, 34)) : "—"],
    ["PID", app.pid ? `${esc(app.pid)} · port ${esc(app.port || "—")}` : `port ${esc(app.port || "—")}`],
    ["BUILT", app.builtAt ? esc(app.builtAt) : "<small>not built yet</small>"],
    ["TRUTH", truthRow(app)],
    ["ORIGIN", esc(app.origin) + ` <small>(${esc(app.discoveredBy || "?")})</small>`],
  ]
    .map(([k, v]) => `<dt>${k}</dt><dd>${v}</dd>`)
    .join("");

  const message = app.healthDetail
    ? esc(app.healthDetail)
    : state === "running"
      ? `health: UP · ${app.explorations && app.explorations.definitionCount ? Number(app.explorations.definitionCount) + " exploration(s)" : "no explorations yet"}`
      : "";

  const explore = app.explorations || {};
  const exploreLight = explore.runCount
    ? (explore.lastRunGreen ? "🟢" : "🔴")
    : (explore.definitionCount ? "⚪" : "");

  const noSignal = state === "unknown" || state === "not-an-app";

  return `
  <article class="crt" data-status="${esc(state)}" data-dir="${dir}">
    <div class="screen" data-inspect="${dir}">
      ${noSignal ? `<div class="nosignal"><b>NO SIGNAL</b><span>${esc(app.detail || app.healthDetail || "nothing to probe")}</span></div>` : ""}
      <div class="phos">
        <div class="scr-head">
          <span class="app">${esc((app.name || "").toUpperCase())}</span>
          <span class="st">${esc(STATUS_LABEL[state] || state)}</span>
        </div>
        <hr class="scr-rule">
        <dl class="kv">${kv}</dl>
        <p class="scr-msg">${message}${state === "running" ? '<span class="blink">▮</span>' : ""}</p>
      </div>
    </div>
    <div class="side">
      <div class="side-st">${esc(STATUS_LABEL[state] || state)} ${exploreLight}</div>
      <dl class="kv">${kv}</dl>
      <p class="scr-msg">${message}</p>
    </div>
    <div class="bezel-bottom">
      <span class="brand">NPDEV · CRT-9000</span>
      <span class="power"><small>PWR</small><span class="led ${LED_FOR[state]}" aria-hidden="true"></span></span>
    </div>
    <div class="controls">
      <button class="knob primary" data-open-url="${esc(app.baseUrl || "")}" ${app.baseUrl && state === "running" ? "" : "disabled"}>⛶ OPEN</button>
      ${state === "running" || state === "starting"
        ? `<button class="knob danger" data-stop="${dir}">■ STOP</button>`
        : `<button class="knob" data-start="${dir}" ${app.jarPath ? "" : "disabled title='build it first'"}>▶ START</button>`}
      <button class="knob" data-logs="${dir}">🗎 LOGS</button>
      <button class="knob" data-menu="1">☰ ACTIONS ▾</button>
      <div class="menu">
        <h5>_OPS RUNBOOK</h5>
        <button data-ops="status-environment" data-dir="${dir}">Status-Environment <i>status</i></button>
        <button data-ops="start-environment" data-dir="${dir}">Start-Environment <i>db up</i></button>
        <button data-ops="stop-environment" data-dir="${dir}">Stop-Environment <i>db down</i></button>
        <button data-ops="smoke-test" data-dir="${dir}">Smoke-Test <i>REST smoke</i></button>
        <button data-ops="build-finalapp" data-dir="${dir}">Build-FinalApp <i>rebuild</i></button>
        <button data-ops="print-db-connection-info" data-dir="${dir}">Print-DbConnectionInfo <i>creds</i></button>
        <button class="danger" data-ops="reset-environment" data-dir="${dir}" data-destructive="1">Reset-Environment <i>⚠ deletes data</i></button>
        <hr>
        <button data-explore="${dir}">Explore this app <i>scrap</i></button>
        <button data-gpu-check="${dir}">GPU Check Routines <i>data rules</i></button>
        <button data-folder="${dir}">Open app folder <i>explorer</i></button>
        <button data-folder="${esc(app.opsDir || app.appDir)}">Open _ops folder <i>explorer</i></button>
        <button data-export="${dir}">Export support bundle <i>zip</i></button>
      </div>
    </div>
  </article>`;
}

function wireCards() {
  const grid = document.getElementById("monitor-grid");

  grid.querySelectorAll("[data-inspect]").forEach((el) =>
    el.addEventListener("click", () => openInspector(el.dataset.inspect))
  );
  grid.querySelectorAll("[data-menu]").forEach((btn) =>
    btn.addEventListener("click", (event) => {
      event.stopPropagation();
      const menu = btn.parentElement.querySelector(".menu");
      const open = menu.classList.contains("open");
      document.querySelectorAll("#screen-monitor .menu.open").forEach((m) => m.classList.remove("open"));
      if (!open) menu.classList.add("open");
    })
  );
  grid.querySelectorAll("[data-open-url]").forEach((btn) =>
    btn.addEventListener("click", () => btn.dataset.openUrl && mInvoke("open_url", { url: btn.dataset.openUrl }))
  );
  grid.querySelectorAll("[data-folder]").forEach((btn) =>
    btn.addEventListener("click", () => mInvoke("open_folder", { path: btn.dataset.folder }))
  );
  // TRUTH-1 links live inside the card's screen, which opens the Inspector on click -- so they stop it.
  grid.querySelectorAll("[data-truth-folder], [data-truth-file]").forEach((el) =>
    el.addEventListener("click", (event) => {
      event.preventDefault();
      event.stopPropagation();
      const file = el.dataset.truthFile;
      mInvoke(file ? "open_file" : "open_folder", { path: file || el.dataset.truthFolder });
    })
  );
  grid.querySelectorAll("[data-truth-url]").forEach((el) =>
    el.addEventListener("click", (event) => {
      event.preventDefault();
      event.stopPropagation();
      mInvoke("open_url", { url: el.dataset.truthUrl });
    })
  );
  grid.querySelectorAll("[data-start]").forEach((btn) =>
    btn.addEventListener("click", async () => {
      openRunbox(`starting ${btn.dataset.start}`);
      try {
        await mInvoke("start_app", { appDir: btn.dataset.start });
        toast("starting — the card turns green when health answers");
      } catch (err) {
        toast(String(err), true);
      }
    })
  );
  grid.querySelectorAll("[data-stop]").forEach((btn) =>
    btn.addEventListener("click", async () => {
      try {
        const result = await mInvoke("stop_app", { appDir: btn.dataset.stop });
        toast(result.how || "stopped");
        setTimeout(refreshMonitor, 1500);
      } catch (err) {
        toast(String(err), true);
      }
    })
  );
  grid.querySelectorAll("[data-logs]").forEach((btn) =>
    btn.addEventListener("click", () => openInspector(btn.dataset.logs, "logs"))
  );
  grid.querySelectorAll("[data-export]").forEach((btn) =>
    btn.addEventListener("click", () => exportBundle(btn.dataset.export))
  );
  grid.querySelectorAll("[data-explore]").forEach((btn) =>
    btn.addEventListener("click", () => {
      window.__npdevOpenScrap && window.__npdevOpenScrap(btn.dataset.explore);
    })
  );
  grid.querySelectorAll("[data-gpu-check]").forEach((btn) =>
    btn.addEventListener("click", () => {
      window.__npdevOpenGpuChecks && window.__npdevOpenGpuChecks(btn.dataset.gpuCheck);
    })
  );
  grid.querySelectorAll("[data-ops]").forEach((btn) =>
    btn.addEventListener("click", () => runOps(btn, btn.dataset.dir, btn.dataset.ops, btn.dataset.destructive === "1"))
  );
}

document.addEventListener("click", (event) => {
  if (!event.target.closest || !event.target.closest(".controls")) {
    document.querySelectorAll("#screen-monitor .menu.open").forEach((m) => m.classList.remove("open"));
  }
});

// ---------------------------------------------------------------------------------------------
// B5: running an ops script, with the two-click guard on the destructive ones
// ---------------------------------------------------------------------------------------------

// The token the generated script itself demands. Sent EXPLICITLY rather than silently -- the window
// must be at least as careful as the terminal, and the terminal makes you type this.
const RESET_TOKEN = "I_UNDERSTAND_DB_DATA_WILL_BE_DELETED";

async function runOps(button, appDir, script, destructive) {
  if (destructive) {
    const key = `${appDir}:${script}`;
    if (!monitorState.armed.has(key)) {
      // First click ARMS, visibly, and says exactly what the second click will do. A single
      // confirm() reflexes straight through; an armed state that must be clicked again does not.
      monitorState.armed.set(key, Date.now());
      button.classList.add("armed");
      const original = button.innerHTML;
      button.innerHTML = `CONFIRM: delete this app's data <i>click again</i>`;
      toast("Reset DELETES this app's database. Click again within 5s to confirm.", true);
      setTimeout(() => {
        monitorState.armed.delete(key);
        button.classList.remove("armed");
        button.innerHTML = original;
      }, 5000);
      return;
    }
    monitorState.armed.delete(key);
    button.classList.remove("armed");
  }
  document.querySelectorAll("#screen-monitor .menu.open").forEach((m) => m.classList.remove("open"));
  openRunbox(`${script} · ${appDir}`);
  try {
    await mInvoke("run_ops_script", {
      appDir,
      script,
      confirm: destructive ? RESET_TOKEN : null,
    });
  } catch (err) {
    appendRun(String(err));
    toast(String(err), true);
  }
}

function openRunbox(title) {
  const box = document.getElementById("runbox");
  box.hidden = false;
  document.getElementById("run-title").textContent = title;
  document.getElementById("runout").textContent = "";
  if (!document.getElementById("monitor-inspector").classList.contains("open")) {
    openInspector(monitorState.selected || (monitorState.apps[0] && monitorState.apps[0].appDir));
  }
}

function appendRun(line) {
  const out = document.getElementById("runout");
  out.textContent += line + "\n";
  out.scrollTop = out.scrollHeight;
}

mListen("ops-event", (event) => {
  const payload = event.payload || {};
  if (payload.kind === "line") appendRun(payload.text);
  else if (payload.kind === "done") {
    appendRun(`\n— finished (exit ${payload.exitCode}) —`);
    if (payload.logFile) appendRun(`captured to ${payload.logFile}`);
    setTimeout(refreshMonitor, 1200);
  } else if (payload.output) appendRun(payload.output);
});

document.getElementById("runbox-close").addEventListener("click", () => {
  document.getElementById("runbox").hidden = true;
});

// ---------------------------------------------------------------------------------------------
// B4 + B7: the inspector (info rows, probed rows, logs)
// ---------------------------------------------------------------------------------------------

// `focus` (currently only "logs", from the card menu's "View logs" shortcut) opens and scrolls to
// that one section after render, rather than switching a whole separate view -- Logs lives in the
// same collapsible-sections list as everything else, so "show me the logs" just means "expand and
// jump to that section."
async function openInspector(appDir, focus) {
  if (!appDir) return;
  monitorState.selected = appDir;
  const panel = document.getElementById("monitor-inspector");
  panel.classList.add("open");
  document.getElementById("monitor-backdrop").classList.add("show");
  document.getElementById("insp-title").textContent = appDir;
  const body = document.getElementById("insp-body");
  body.innerHTML = `<p class="insp-empty">reading…</p>`;

  try {
    // Logs/manager-log-path are fetched alongside the probe, not on demand, so the Logs section is
    // just another entry in the same sections array -- a lazily-filled accordion would need its own
    // loading state and click wiring for one section out of eight. Failures there are swallowed
    // (`.catch`) so a logs read failure never blocks the probed/info rows the rest of the panel is
    // for.
    const [probe, logs, managerLog] = await Promise.all([
      mInvoke("read_info_json", { appDir }),
      mInvoke("monitor_logs", { appDir, source: "all", tail: 300 }).catch(() => null),
      mInvoke("manager_log_path").catch(() => null),
    ]);
    monitorState.probe = probe;
    monitorState.logs = logs;
    monitorState.managerLog = managerLog;
    renderInspector(probe);
    if (focus === "logs") {
      const acc = [...body.querySelectorAll(".acc")].find((a) => a.querySelector(".hd").textContent.includes(NPDevI18n.tr("Logs")));
      if (acc) {
        acc.classList.add("open");
        acc.scrollIntoView({ behavior: "smooth", block: "start" });
      }
    }
  } catch (err) {
    body.innerHTML = `<p class="insp-empty">could not read this app: ${esc(err)}</p>`;
  }
}

function renderInspector(probe) {
  const body = document.getElementById("insp-body");
  document.getElementById("insp-sub").textContent =
    `${probe.health || "?"} · ${probe.engine || "?"} · discovered by ${probe.discoveredBy || "?"}`;
  document.getElementById("insp-led").className = "led " + (LED_FOR[statusOf(probe)] || "off");

  const sections = [];

  if (probe.superUserKeyFile) {
    sections.push(`
      <div class="insp-callout">
        🔑 <b>Super User key file</b> — needed to unlock the Control Panel the first time
        <code>${esc(probe.superUserKeyFile)}</code>
        <button data-copy="${esc(probe.superUserKeyFile)}">📋 Copy path</button>
      </div>`);
  }

  // Wave 4: is the deployed model still the one on disk? See modelSyncBadge's own comment for why
  // this is silent (not "unknown") on a stopped app or one probed without --include-info -- both
  // are ordinary states, not failures.
  if (probe.modelSync) {
    sections.push(`
      <div class="insp-callout">
        ${modelSyncBadge(probe)} <b>Model sync</b>
        ${probe.modelSync.message ? `— ${esc(probe.modelSync.message)}` : ""}
      </div>`);
  }

  // GENERATED rows: the app's own info.json. B4's graceful degradation -- an app built before the
  // emitter has none, and says so rather than showing an empty panel.
  const info = probe.info;
  if (info && Array.isArray(info.records)) {
    const bySection = {};
    for (const record of info.records) (bySection[record.section] ||= []).push(record);
    for (const [name, rows] of Object.entries(bySection)) {
      sections.push(accordion(name, rows.map((r) => infoRow(r, probe)).join(""), rows.length));
    }
  } else {
    sections.push(`
      <div class="insp-note">
        This app has no <code>info.json</code>. It was generated before the emitter landed —
        regenerate it for the full inspector. The probed rows below still work.
      </div>`);
  }

  // Path A P5.2: the customization inventory (P0.3) -- every untrusted-extension asset, javaHook,
  // in-process controller and plugin-package mount this app declares, each row carrying its
  // provenance (P5.1's untrusted-extension-manifest.json / P5.2's own customization-provenance.json
  // join) when the author declared one, or an honest "undeclared" badge when they did not. Same
  // graceful-degradation shape as info.json above: an app built before the emitter has none.
  const inventory = probe.extensionInventory;
  if (inventory && Array.isArray(inventory.entries) && inventory.entries.length) {
    sections.push(accordion("Customizations", inventory.entries.map(customizationRow).join(""), inventory.entries.length));
  } else if (probe.hasExtensionInventory === false) {
    sections.push(`
      <div class="insp-note">
        This app has no <code>extension-inventory.json</code>. It was generated before the emitter
        landed — regenerate it to see declared customizations here.
      </div>`);
  }

  // PROBED rows: exactly what the emitter deliberately does NOT bake (D2-a).
  const probed = [
    ["Generated app root", probe.finalAppRoot || probe.appDir],
    ["Output root", probe.outputRoot],
    ["Ops toolbox", probe.opsDir],
    ["Runnable jar", probe.jarPath],
    ["Built at", probe.builtAt],
    ["App definition", probe.appDefinitionRoot],
    ["Model", probe.modelPath],
    ["Data root", probe.dataRoot],
    ["DB file", probe.dbFile],
    ["Run logs", probe.logsDir],
    ["Port", probe.port],
    ["PID", probe.pid],
    ["Listening", probe.listening],
    ["Identity", probe.identity + (probe.identityDetail ? " — " + probe.identityDetail : "")],
    ["Docker", probe.docker ? `${probe.docker.containerName}: ${probe.docker.state}` : null],
  ].filter(([, v]) => v !== null && v !== undefined && v !== "");
  sections.push(accordion("This machine (probed)",
    probed.map(([k, v]) => probedRow(k, v)).join(""), probed.length, true));
  sections.push(`<div id="insp-ai"></div>`);

  // The runbook, runnable from here (B5).
  const scripts = [
    ["status-environment", "Status-Environment", false],
    ["start-environment", "Start-Environment", false],
    ["stop-environment", "Stop-Environment", false],
    ["build-finalapp", "Build-FinalApp", false],
    ["run-finalapp", "Run-FinalApp", false],
    ["smoke-test", "Smoke-Test", false],
    ["print-db-connection-info", "Print-DbConnectionInfo", false],
    ["create-environment", "Create-Environment", false],
    ["reset-environment", "Reset-Environment", true],
  ];
  sections.push(accordion("Runbook (_ops)", scripts.map(([key, label, danger]) => `
    <div class="irow">
      <span class="k">${esc(label)}</span>
      <span class="v">${danger ? "deletes this app's database" : ""}</span>
      <span class="ops">
        <button class="run${danger ? " danger" : ""}" data-ops="${key}" data-dir="${esc(probe.appDir)}"
                ${danger ? 'data-destructive="1"' : ""}>▶ run</button>
      </span>
    </div>`).join(""), scripts.length));

  sections.push(logsSection(probe));

  body.innerHTML = sections.join("");
  wireInspector();
  loadAppAi(probe);
}

// AIP-4 (4.4): the vendors this app's model opted into and whether the app will find a key for each --
// visible here before a flow fails at runtime. Filled after the rest so a slow CLI never holds the panel.
async function loadAppAi(probe) {
  const appDir = probe.finalAppRoot || probe.appDir;
  if (!probe.modelPath || !appDir) return;
  let status;
  try {
    status = await mInvoke("ai_command", { args: ["app", "--app-dir", appDir, "--model", probe.modelPath] });
  } catch (err) {
    status = { ok: false, error: String(err) };
  }
  const slot = document.getElementById("insp-ai");
  if (!slot) return;
  if (!status.ok) {
    slot.innerHTML = accordion("AI providers", `<p class="insp-empty">${esc(status.error)}</p>`, "?", false);
  } else if (!status.vendors.length) {
    slot.innerHTML = accordion("AI providers", `<p class="insp-empty">This model calls no AI vendor (egress ${esc(status.egress)}).</p>`, 0, false);
  } else {
    const KEY_IN_STORE = { vault: "in your store", env: "in your environment", "none-needed": "not needed", missing: "not in your store" };
    const rows = status.vendors.map((v) => `
      <div class="irow">
        <span class="k">${esc(v.name)}</span>
        <span class="v">${!v.appVendor ? "<b>not an app vendor</b> -- the app cannot call it"
          : v.keyInApp === null ? "ready -- no key needed"
          : v.keyInApp ? "ready -- key set in secrets/agent-proxy.env"
          : v.readyAtManagerStart ? `ready when started from here -- key ${esc(KEY_IN_STORE[v.keyInStore] || v.keyInStore)}, passed to the app's process (no file written)`
          : `<b>NO KEY for the app</b> (${esc(v.keyEnvVar)}) -- ${esc(KEY_IN_STORE[v.keyInStore] || v.keyInStore)}`}</span>
      </div>`).join("");
    const exportable = status.vendors.filter((v) => v.appVendor && (v.keyInStore === "vault" || v.keyInStore === "env"));
    // 3.4: Start here passes store keys to the app, so "not ready" means not ready even from here. The
    // key file is still offered for a start from a terminal, a service or Docker, which get no store keys.
    const missing = status.vendors.filter((v) => !(v.readyAtManagerStart ?? v.ready));
    const fileless = status.vendors.filter((v) => !v.ready && exportable.includes(v));
    const action = fileless.length
      ? `<div class="irow"><span class="k"></span><span class="v">
           <button class="run" id="insp-ai-export">Write ${exportable.map((v) => esc(v.id)).join(", ")} key(s) into secrets/agent-proxy.env (for starts outside this window)</button>
         </span></div>`
      : "";
    const switchRow = (status.providerSwitchAtManagerStart ?? status.providerSwitch) ? "" : `<div class="irow"><span class="k"></span><span class="v">
      NPDEV_EXTERNALAI_PROVIDER is not set: the app answers from its offline stand-in, not a real vendor.</span></div>`;
    slot.innerHTML = accordion(`AI providers -- ${missing.length ? `${missing.length} not ready` : "ready"}`,
      rows + switchRow + action, status.vendors.length, missing.length > 0);
    slot.querySelector(".acc > button.hd").addEventListener("click", (e) => e.currentTarget.parentElement.classList.toggle("open"));
    const button = document.getElementById("insp-ai-export");
    if (button) button.addEventListener("click", async () => {
      try {
        const result = await mInvoke("providers_export", { appDir, providers: exportable.map((v) => v.id) });
        if (result && result.ok === false) throw new Error(result.error);
        toast(`wrote ${result.file} -- restart the app to use the key(s)`, false);
        loadAppAi(probe);
      } catch (err) {
        toast(`could not write the keys: ${err.message || err}`, true);
      }
    });
  }
}

function infoRow(record, probe) {
  const live = probe.health === "running" && probe.baseUrl;
  let value = record.value != null ? record.value
    : (live ? probe.baseUrl + record.path : record.path);

  // D-b: info.json's "API key header" row is a LITERAL `X-Api-Key: dev-key`, and it has to be --
  // info.html is served unauthenticated, so it must never bake an app's real key. But the real value
  // comes from config.json's `trialDefaults.apiKey` via the resolved plan, so an app that configured
  // its own key has a published default that is quietly wrong. The probe now reads the actual value
  // (npdev_monitor.probe_app), and this is where the two meet: show the app's own key, and SAY that
  // the page still advertises the default, rather than silently replacing one string with another.
  if (probe.apiKey && probe.authHeader && String(record.value || "").startsWith(probe.authHeader + ":")) {
    const advertised = String(record.value).slice(probe.authHeader.length + 1).trim();
    // OPS-1: info.html now advertises a placeholder ("<key from secrets/api-key.env>"), not a
    // fixed default, so there is nothing stale to point out; show the app's own key plainly.
    if (advertised.startsWith("<")) {
      value = `${probe.authHeader}: ${probe.apiKey}`;
    } else if (advertised !== probe.apiKey) {
      value = `${probe.authHeader}: ${probe.apiKey}   (info.html still advertises "${advertised}")`;
    }
  }

  // `probe.baseUrl` comes from the app's CONFIGURED port (npdev_monitor.py), not from it currently
  // answering -- it is known whether or not the app is running. So the open button targets an
  // absolute URL any time we have one, regardless of `live`: clicking it on a stopped app just
  // fails to load, which is a legitimate way to notice it needs starting. Only `value` (the
  // DISPLAYED text) stays gated on `live`, so the row itself does not claim to be reachable when
  // it might not be.
  const openUrl = record.value != null ? null : (probe.baseUrl ? probe.baseUrl + record.path : null);
  const openable = record.openable && openUrl;
  return `
    <div class="irow${record.important ? " imp" : ""}">
      <span class="k">${esc(record.property)}</span>
      <span class="v">${esc(value)}</span>
      <span class="ops">
        <button data-copy="${esc(value)}">copy</button>
        ${openable ? `<button data-open="${esc(openUrl)}" title="open in browser">🌐 open</button>` : ""}
      </span>
    </div>`;
}

function probedRow(key, value) {
  return `
    <div class="irow probed">
      <span class="k">${esc(key)}</span>
      <span class="v">${esc(value)}</span>
      <span class="ops"><button data-copy="${esc(value)}">copy</button></span>
    </div>`;
}

function customizationRow(entry) {
  const provenance = entry.provenance || {};
  const label = `${entry.category}${entry.kind ? " · " + entry.kind : ""}`;
  const summary = provenance.declared
    ? `${esc(provenance.changeSummary || "")} — ${esc(provenance.reason || "")}`
    : `<span class="insp-undeclared">undeclared</span>`;
  const meta = provenance.declared
    ? [
        provenance.author ? `by ${esc(provenance.author)} (${esc(provenance.authorType)})` : null,
        provenance.regenerationIntent ? `on regen: ${esc(provenance.regenerationIntent)}` : null,
        provenance.requiresRetest ? "needs retest" : null,
        provenance.releaseImpact && provenance.releaseImpact !== "none" ? `${esc(provenance.releaseImpact)} release impact` : null,
      ].filter(Boolean).join(" · ")
    : "";
  return `
    <div class="irow probed">
      <span class="k">${esc(label)} — ${esc(entry.owner || "")}</span>
      <span class="v">${summary}${meta ? `<br><small>${meta}</small>` : ""}</span>
      <span class="ops"><button data-copy="${esc(entry.origin || "")}">copy origin</button></span>
    </div>`;
}

function accordion(title, rows, count, open) {
  return `
    <div class="acc${open ? " open" : ""}">
      <button class="hd"><span class="tri">▶</span>${esc(title)}<span class="n">${count}</span></button>
      <div class="rows">${rows}</div>
    </div>`;
}

function wireInspector() {
  const body = document.getElementById("insp-body");
  body.querySelectorAll(".acc > button.hd").forEach((hd) =>
    hd.addEventListener("click", () => hd.parentElement.classList.toggle("open"))
  );
  body.querySelectorAll("[data-copy]").forEach((btn) =>
    btn.addEventListener("click", async () => {
      try {
        await navigator.clipboard.writeText(btn.dataset.copy);
        toast("copied");
      } catch {
        toast("could not copy", true);
      }
    })
  );
  body.querySelectorAll("[data-open]").forEach((btn) =>
    btn.addEventListener("click", () => mInvoke("open_url", { url: btn.dataset.open }))
  );
  body.querySelectorAll("[data-ops]").forEach((btn) =>
    btn.addEventListener("click", () => runOps(btn, btn.dataset.dir, btn.dataset.ops, btn.dataset.destructive === "1"))
  );
  const exportBtn = document.getElementById("logs-export");
  if (exportBtn) exportBtn.addEventListener("click", () => exportBundle(exportBtn.dataset.dir));
  const folderBtn = document.getElementById("logs-folder");
  if (folderBtn) folderBtn.addEventListener("click", () => mInvoke("open_folder", { path: folderBtn.dataset.dir }));
  const filter = document.getElementById("insp-filter");
  filter.oninput = () => {
    const needle = filter.value.toLowerCase();
    body.querySelectorAll(".acc").forEach((acc) => {
      let any = false;
      acc.querySelectorAll(".irow").forEach((row) => {
        const show = row.textContent.toLowerCase().includes(needle);
        row.style.display = show ? "" : "none";
        if (show) any = true;
      });
      acc.style.display = any ? "" : "none";
      if (needle && any) acc.classList.add("open");
    });
  };
}

// ---------------------------------------------------------------------------------------------
// B7: logs, as one more collapsible section in the same list as INFO/PROBED/RUNBOOK -- fetched
// alongside the probe in `openInspector` (`monitorState.logs`/`monitorState.managerLog`) rather
// than on its own tab switch.
// ---------------------------------------------------------------------------------------------

function logsSection(probe) {
  const result = monitorState.logs;
  if (!result) {
    return accordion("Logs", `<p class="insp-empty">could not read logs.</p>`, 0);
  }
  const rows = `
    <div class="insp-note">
      Three sources, one surface: the app's own stdout, every <code>_ops</code> script run from
      here, and the Manager's own log. Export produces one file you can send — with the database
      password redacted, because that is the whole point of an export leaving the machine.
    </div>
    <div class="irow" style="grid-template-columns:1fr auto">
      <span class="k">Manager log</span>
      <span class="ops"><button data-copy="${esc(monitorState.managerLog || "")}">copy path</button></span>
    </div>
    ${(result.sources || []).map(logSourceAccordion).join("")}
    <div style="padding:12px 8px; display:flex; gap:8px; flex-wrap:wrap">
      <button class="btn" id="logs-export" data-dir="${esc(probe.appDir)}">Export support bundle…</button>
      <button class="btn ghost" id="logs-folder" data-dir="${esc(probe.logsDir || probe.appDir)}">Open logs folder</button>
    </div>`;
  return accordion("Logs", rows, (result.sources || []).length);
}

function logSourceAccordion(source) {
  const files = source.files || [];
  const tail = (source.tail || []).join("\n");
  const inner = source.detail
    ? `<div class="irow"><span class="k">—</span><span class="v">${esc(source.detail)}</span><span></span></div>`
    : `<pre class="runout" style="max-height:280px">${esc(tail)}</pre>`;
  return accordion(`${source.source} (${files.length} file${files.length === 1 ? "" : "s"})`, inner, files.length,
    source.source === "app");
}

async function exportBundle(appDir) {
  const stamp = new Date().toISOString().replace(/[:.]/g, "-");
  const name = (appDir.split(/[\\/]/).pop() || "app") + "-support-" + stamp + ".zip";
  // Written beside the app so the path is predictable and the user can find it without a dialog --
  // the Manager deliberately does not depend on the dialog plugin for this.
  const target = `${appDir}\\${name}`;
  toast("writing bundle…");
  try {
    const result = await mInvoke("export_logs", { appDir, outZip: target });
    toast(`bundle written: ${result.zip}`);
    mInvoke("open_folder", { path: appDir });
  } catch (err) {
    toast(String(err), true);
  }
}

function closeInspector() {
  document.getElementById("monitor-inspector").classList.remove("open");
  document.getElementById("monitor-backdrop").classList.remove("show");
}

// ---------------------------------------------------------------------------------------------
// Wiring
// ---------------------------------------------------------------------------------------------

function initMonitor() {
  // The cross-screen jump idiom this window already uses for "Explore this app" (D9). The list is
  // edited in exactly one place; from here you go there.
  document.getElementById("inspect-edit").addEventListener("click", () => window.__npdevShowScreen("install"));
  document.getElementById("inspect-scan").addEventListener("click", refreshMonitor);
  document.getElementById("inspect-auto").addEventListener("click", (event) => {
    monitorState.paused = !monitorState.paused;
    event.target.textContent = monitorState.paused ? "AUTO OFF" : "AUTO 30s";
    event.target.classList.toggle("ghost", monitorState.paused);
  });
  document.querySelectorAll("#monitor-filters button").forEach((btn) =>
    btn.addEventListener("click", () => {
      monitorState.filter = btn.dataset.f;
      document.querySelectorAll("#monitor-filters button").forEach((b) => b.classList.toggle("active", b === btn));
      renderMonitor();
    })
  );
  document.querySelectorAll("#monitor-view button").forEach((btn) =>
    btn.addEventListener("click", () => {
      monitorState.view = btn.dataset.v;
      document.querySelectorAll("#monitor-view button").forEach((b) => b.classList.toggle("active", b === btn));
      renderMonitor();
    })
  );
  document.getElementById("insp-close").addEventListener("click", closeInspector);
  document.getElementById("monitor-backdrop").addEventListener("click", closeInspector);
  document.getElementById("insp-copy").addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(monitorState.selected || "");
      toast("copied");
    } catch {
      toast("could not copy", true);
    }
  });

  // refreshMonitor re-reads the paths itself now, so there is one place that does it.
  refreshMonitor();

  // The refresh loop re-derives every card from the machine rather than trusting anything this
  // window remembers -- kill the Manager and restart it and the wall is still correct.
  monitorState.timer = setInterval(() => {
    if (monitorState.paused) return;
    if (document.getElementById("screen-monitor").hidden) return;
    refreshMonitor();
  }, MONITOR_REFRESH_MS);
}

window.__npdevInitMonitor = initMonitor;
window.__npdevRefreshMonitor = refreshMonitor;
window.__npdevMonitorApps = () => monitorState.apps;
