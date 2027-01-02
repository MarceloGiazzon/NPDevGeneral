// NPDev Manager -- plain JS, no framework, no bundler (SPEC.md §1.1). Every screen is a thin
// renderer over what a Tauri command returns; the standing rule is that no decision worth making
// lives here that the CLI itself does not already make.

const { invoke } = window.__TAURI__.core;
const { listen } = window.__TAURI__.event;

// ---------------------------------------------------------------------------------------------
// Tabs
// ---------------------------------------------------------------------------------------------

function showScreen(name) {
  document.querySelectorAll(".screen").forEach((s) => (s.hidden = s.id !== `screen-${name}`));
  document.querySelectorAll(".tab").forEach((t) => t.classList.toggle("active", t.dataset.screen === name));
  // nav.js owns WHICH place is highlighted and which strip of tabs shows; it needs to hear about
  // every screen change, including the ones no tab asked for (init, the Monitor's Explore button).
  window.__npdevCurrentScreen = name;
  if (window.__npdevNavSync) window.__npdevNavSync(name);
  // workspace.js hides a screen's own app picker while an app is chosen, and re-applies the choice.
  document.dispatchEvent(new CustomEvent("npdev:screen-shown", { detail: { screen: name } }));
  // The Scrap Manager's app picker is fed from the Monitor's last scan, so it needs the scan to have
  // happened. Refreshing on entry rather than on a timer keeps a tab nobody is looking at from
  // probing the machine every 30 seconds.
  if (name === "scrap" && window.__npdevRefreshScrap) window.__npdevRefreshScrap();
  if (name === "appearance" && window.__npdevRefreshAppearance) window.__npdevRefreshAppearance();
  if (name === "home" && window.__npdevRefreshHome) window.__npdevRefreshHome();
  if (name === "jobs" && window.__npdevRefreshJobs) window.__npdevRefreshJobs();
  if (name === "monitor" && window.__npdevRefreshMonitor) window.__npdevRefreshMonitor();
  // Same reasoning as the Scrap Manager: the Prompter's app picker is fed from the Monitor's last
  // scan, and its provider list can be edited from its own modal, so both are re-read on entry.
  if (name === "prompter" && window.__npdevRefreshPrompter) window.__npdevRefreshPrompter();
  // Use a browser AI: its app picker is fed from the same scan, so it is re-read on entry too.
  if (name === "browserai" && window.__npdevRefreshBrowserAi) window.__npdevRefreshBrowserAi();
  // Verification: a gate can run (or go stale) while the Manager is open, so re-read the panel on
  // entry rather than showing whatever the last visit rendered.
  if (name === "verification" && window.__npdevRefreshVerification) window.__npdevRefreshVerification();
  // The five original screens had NO on-entry refresh at all -- everything they showed was whatever
  // init() found at launch. That is how the Install tab could report "not run yet" after a setup run
  // and "no Python found" after installing one: the facts changed, the window did not re-ask. These
  // two screens are the ones whose truth changes WHILE the Manager is open (a setup run, a version
  // switch, a new monitored path), so they re-ask on entry like the three newer screens do.
  if (name === "install" && window.__npdevRefreshInstall) window.__npdevRefreshInstall();
  if (name === "run" && window.__npdevRefreshRun) window.__npdevRefreshRun();
  // The Share screen: a tunnel started from a terminal, or another Manager window, can go up or
  // down while this tab is not the one showing -- re-asking `host status` on entry is the same
  // reasoning as install/run above.
  if (name === "hosting" && window.__npdevRefreshHosting) window.__npdevRefreshHosting();
  // Publish online: the keys and the app's online state can change while the screen is not showing.
  if (name === "cloud" && window.__npdevRefreshCloud) window.__npdevRefreshCloud();
  // A run can finish (or a new one start from a terminal) while this tab is not the one showing --
  // same reasoning as verification above.
  if (name === "evals" && window.__npdevRefreshEvals) window.__npdevRefreshEvals();
  // A run can be kicked off from a terminal (`npdev gpu-check run`) while this tab is not the one
  // showing -- same reasoning as verification/evals above.
  if (name === "gpuchecks" && window.__npdevRefreshGpuChecks) window.__npdevRefreshGpuChecks();
}

// The Monitor's "Explore this app" button crosses screens, which is the one affordance that turns
// two tools into one flow (D9).
window.__npdevShowScreen = showScreen;

// Delegated, because nav.js renders the tabs from navigation.json after this file has run, and
// re-renders them when the language changes.
document.addEventListener("click", (e) => {
  const tab = e.target.closest(".tab[data-screen]");
  if (tab) showScreen(tab.dataset.screen);
});

// ---------------------------------------------------------------------------------------------
// Stub-mode banner
// ---------------------------------------------------------------------------------------------

async function initFakeBanner() {
  const fake = await invoke("is_fake_mode");
  if (!fake) return;
  const banner = document.getElementById("fake-banner");
  banner.hidden = false;
  const picker = document.getElementById("fake-scenario-picker");
  // A release build has no scenario commands: the fixtures still answer, there is just nothing to pick.
  const scenarios = await invoke("fake_doctor_scenarios").catch(() => []);
  picker.parentElement.hidden = !scenarios.length;
  picker.innerHTML = scenarios.map((s) => `<option value="${escapeHtml(s)}">${escapeHtml(s)}</option>`).join("");
  picker.addEventListener("change", async () => {
    await invoke("set_fake_doctor_scenario", { name: picker.value });
    await loadDoctor();
  });
}

// ---------------------------------------------------------------------------------------------
// 1: Ready screen (M2)
// ---------------------------------------------------------------------------------------------

const CHECK_NAMES = {
  "java-present": "Java",
  "java-version": "Java 17+",
  "java-home-agreement": "JAVA_HOME",
  "python-version": "Python 3.9+",
  "git-present": "git",
  "disk-space": "Disk space",
  "runtimehost-jars": "NPDev jars",
  "ai-knowledge-index": "AI knowledge index",
  "docker-present": "Docker",
  "pwsh-present": "PowerShell 7",
  // W5.3 requirement 3: the database checks sit on the Ready screen beside the Java/Python ones.
  // They only appear when doctor found an app to check -- a machine with no NPDev app on it is not
  // a broken machine, and rows that would always read "n/a" are noise.
  "database-engine-support": "Database engine",
  "database-reachable": "Database reachable",
  "database-credentials": "Database credentials",
  "database-exists": "Database exists",
  "database-privileges": "Database privileges",
  "database-charset": "Database charset",
};

function markFor(status) {
  if (status === "pass") return "✓"; // tick
  if (status === "fail") return "✗"; // cross
  return "!";
}

// A check whose `expected` says "n/a" was answered by an engine that has no server to answer about
// -- H2Local has nothing to reach, authenticate against, or mis-encode. The CLI deliberately returns
// these as PASSES rather than omitting them (a row that vanishes reads as "not checked"), and the
// stabilize plan's M15 asks that an H2 user not be shown five checks about a database they do not
// have. Both are right, so the row stays and is drawn muted, saying n/a in words: nothing vanishes,
// and nothing is dressed up as a verification that happened.
function isNotApplicable(check) {
  return typeof check.expected === "string" && check.expected.startsWith("n/a");
}

// ONE renderer for both surfaces (Ready's doctor rows and M13's Test-connection rows). The records
// are the same shape with the same ids on purpose -- two renderers would be free to describe the
// same database differently, which is the exact defect the shared CLI code path exists to prevent.
function renderCheckRows(container, checks) {
  container.innerHTML = "";
  for (const check of checks || []) {
    const row = document.createElement("div");
    const na = isNotApplicable(check);
    row.className = `check-row ${check.status}${na ? " na" : ""}`;
    const naText = `<span class="found">n/a -- ${escapeHtml(check.expected.replace(/^n\/a\s*/, "") || "nothing to check")}</span>`;
    const found = check.found ? `<span class="found">${escapeHtml(check.found)}</span>` : "";
    const detail = check.detail ? `<span class="detail" title="${escapeHtml(check.detail)}">${escapeHtml(check.detail)}</span>` : found;
    // NAV-4: a failing check that the Install screen can repair gets a Fix button that jumps to that step
    // (the table lives in navigation.json: fixTargets). A check the CLI says `npdev setup` fixes maps to the
    // Setup step even if the table does not list it.
    const fixTargets = (window.__npdevNav && window.__npdevNav.fixTargets) || { checks: {} };
    const fixTarget = fixTargets.checks[check.id] || (check.fixCommand === "npdev setup" ? "#setup-run-btn" : "");
    const fixLabel = window.NPDevI18n && fixTargets.label ? window.NPDevI18n.t(fixTargets.label) : "Fix";
    const fixBtn =
      check.status === "fail" && !na && fixTarget
        ? `<button class="fix-btn" data-fix-target="${escapeHtml(fixTarget)}">${escapeHtml(fixLabel)}</button>`
        : "";
    // ACC-2: the mark is an icon AND a word -- the glyph for the eye, the word for a screen reader --
    // so a row never relies on its colour class alone.
    const markWord = na ? "Not applicable" : check.status === "pass" ? "Pass" : check.status === "fail" ? "Fail" : "Warning";
    row.innerHTML = `
      <span class="mark"><span aria-hidden="true">${na ? "–" : markFor(check.status)}</span><span class="np-sr-only">${markWord}</span></span>
      <span class="name">${escapeHtml(CHECK_NAMES[check.id] || check.name)}</span>
      ${na ? naText : detail}
      ${fixBtn}
    `;
    container.appendChild(row);
  }
  container.querySelectorAll("[data-fix-target]").forEach((btn) => {
    btn.addEventListener("click", () => {
      showScreen("install");
      const step = document.querySelector(btn.dataset.fixTarget);
      if (step) {
        step.scrollIntoView({ block: "center" });
        step.focus();
      }
    });
  });
}

function escapeHtml(text) {
  const div = document.createElement("div");
  div.textContent = text == null ? "" : String(text);
  return div.innerHTML.replace(/"/g, "&quot;").replace(/'/g, "&#39;");
}

// M15: which app's database Ready reports on. Populated from the Manager's own app list; hidden
// entirely when there are no apps yet, because then there is genuinely nothing to choose and an
// empty dropdown would imply something is missing.
async function refreshDoctorAppPicker() {
  const label = document.getElementById("doctor-app-label");
  const picker = document.getElementById("doctor-app-picker");
  let apps = [];
  try {
    apps = await invoke("list_apps");
  } catch {
    apps = [];
  }
  if (apps.length === 0) {
    label.hidden = true;
    picker.innerHTML = "";
    return;
  }
  const previous = picker.value;
  label.hidden = false;
  picker.innerHTML = apps
    .map((a) => `<option value="${escapeHtml(a.directory)}">${escapeHtml(a.name)}</option>`)
    .join("");
  // Keep the user's choice across a re-check; otherwise default to the most recently created app,
  // which is overwhelmingly the one they are working on.
  if (previous && apps.some((a) => a.directory === previous)) picker.value = previous;
  else picker.value = apps[apps.length - 1].directory;
}

// The Computer screen's verdict: one sentence a beginner can act on. A failing check names itself in
// plain words (the doctor's own name) and the details open, so its Fix button is right there.
function renderReadyVerdict(machineChecks) {
  const el = document.getElementById("ready-verdict");
  const details = document.getElementById("ready-details");
  if (!el) return;
  const failing = machineChecks.filter((c) => c.status === "fail");
  el.innerHTML = "";
  const line = document.createElement("p");
  line.className = "ready-line";
  if (machineChecks.length && !failing.length) {
    line.dataset.state = "ok";
    line.textContent = "✓ This computer is ready to make apps.";
    el.append(line);
    const hint = document.createElement("p");
    hint.className = "field-hint";
    hint.textContent = "Nothing to do here.";
    el.append(hint);
    if (details) details.open = false;
    return;
  }
  line.dataset.state = "fail";
  line.textContent = failing.length === 1
    ? "1 thing is missing before you can make apps:"
    : `${failing.length} things are missing before you can make apps:`;
  el.append(line);
  const list = document.createElement("ul");
  for (const c of failing) {
    const li = document.createElement("li");
    li.textContent = c.name || c.id;
    list.append(li);
  }
  el.append(list);
  const hint = document.createElement("p");
  hint.className = "field-hint";
  hint.textContent = "Press Fix next to each one below: it takes you to the step that installs it.";
  el.append(hint);
  if (details) details.open = true;
}

async function loadDoctor() {
  const container = document.getElementById("doctor-rows");
  container.innerHTML = `<p class="status-line">running doctor&hellip;</p>`;
  const picker = document.getElementById("doctor-app-picker");
  const appDir = picker && picker.value ? picker.value : null;
  try {
    const result = await invoke("check_doctor", { appDir });
    renderCheckRows(container, result.checks);
    // Home reads this; it is set here, not by home.js, so it does not matter which script loaded first.
    window.__npdevLastDoctor = { at: Date.now(), checks: result.checks };
    // The MACHINE is ready when none of its own checks fails; the database rows are about one app.
    const machineChecks = (result.checks || []).filter((c) => !/^database-/.test(c.id) && !isNotApplicable(c));
    renderReadyVerdict(machineChecks);
    document.dispatchEvent(new CustomEvent("npdev:doctor-result", {
      detail: { ready: machineChecks.length > 0 && machineChecks.every((c) => c.status !== "fail") },
    }));
    if (window.__npdevDoctorRan) window.__npdevDoctorRan(result.checks);
  } catch (err) {
    reportableError(container, {
      operation: "doctor",
      error: err,
      screen: "ready",
      appDir,
      message: `could not run doctor: ${err}`,
    });
  }
}

// ---------------------------------------------------------------------------------------------
// The supported-engines panel.
//
// Doctor's six database rows are app-scoped -- they report the ONE engine the selected app declares,
// and for an H2 app the other five read "n/a for an engine with no server". Correct, and the reason
// a user could ask "why do I only ever see H2 information?": nothing in this window had ever listed
// what the PLATFORM supports. This panel does, with no app created yet.
//
// Every row is `npdev engines --json`, including the caveats -- which the CLI has always returned
// and this UI ignored until now. A caveat is not a footnote: "MySQL commits implicitly on DDL, so a
// failed migration cannot be rolled back" is the difference between two engines this screen would
// otherwise present as interchangeable.
// ---------------------------------------------------------------------------------------------

function engineShape(engine) {
  if (engine.needsServer) {
    return engine.defaultPort ? `server, default port ${engine.defaultPort}` : "server";
  }
  return "file/embedded, no server";
}

async function refreshEngineMatrix() {
  const container = document.getElementById("engine-matrix");
  container.innerHTML = `<p class="status-line">reading the engine list&hellip;</p>`;
  // One call feeds both surfaces: this panel and the New-app dropdown. Asking twice would let them
  // disagree about the same machine for as long as one answer is newer than the other.
  await loadEngines();
  if (engineLoadError) {
    container.innerHTML = `<p class="status-line">could not list the engines: ${escapeHtml(engineLoadError)}</p>`;
    return;
  }
  if (engineCatalog.length === 0) {
    container.innerHTML = `<p class="status-line">the installed NPDev version reported no engines.</p>`;
    return;
  }
  container.innerHTML = engineCatalog
    .map((engine) => {
      const supported = engine.status === "supported";
      const since = engine.supportedSince ? ` since ${escapeHtml(engine.supportedSince)}` : "";
      const caveat = engine.caveat
        ? `<span class="engine-caveat">${escapeHtml(engine.caveat)}</span>`
        : "";
      return `
      <div class="check-row ${supported ? "pass" : "warn"} engine-row">
        <span class="mark">${supported ? "✓" : "!"}</span>
        <span class="name">${escapeHtml(engine.externalName)}</span>
        <span class="engine-summary">
          <span class="engine-shape">${escapeHtml(engine.status)}${since} &middot; ${escapeHtml(engineShape(engine))}</span>
          <span class="engine-line">${escapeHtml(engine.summary || "")}</span>
          ${caveat}
          <span class="engine-local" data-engine="${escapeHtml(engine.key)}">on this machine: checking&hellip;</span>
        </span>
      </div>`;
    })
    .join("");
  const notice = document.createElement("div");
  notice.id = "engine-docker-notice";
  container.prepend(notice);
  await refreshLocalAvailability();
}

// "supported" (npdev engines) and "usable here" (npdev db detect) are different questions. Showing
// only the first, next to a Find databases that found nothing, read as a contradiction -- so every
// engine row also carries the CLI's own per-machine verdict.
const LOCAL_VERDICT_TEXT = {
  ready: "Ready to use on this computer.",
  running: "Already running on this computer.",
  "needs-docker": "Needs Docker running on this computer first.",
};

async function refreshLocalAvailability() {
  let result;
  try {
    result = await invoke("detect_databases");
  } catch (err) {
    for (const el of document.querySelectorAll(".engine-local")) {
      el.textContent = `on this machine: could not check (${err})`;
    }
    return;
  }
  const verdicts = new Map((result.engines || []).map((e) => [e.engine, e]));
  for (const el of document.querySelectorAll(".engine-local")) {
    const verdict = verdicts.get(el.dataset.engine);
    el.className = `engine-local ${verdict ? verdict.status : ""}`;
    // One plain sentence per verdict; the CLI's technical detail stays one hover away.
    el.textContent = verdict
      ? LOCAL_VERDICT_TEXT[verdict.status] || verdict.detail
      : "on this machine: this NPDev version does not report it";
    if (verdict && verdict.detail) el.title = verdict.detail;
    else el.removeAttribute("title");
  }
  const notice = document.getElementById("engine-docker-notice");
  if (notice) renderDockerNotice(notice, result.docker, refreshLocalAvailability);
}

// Shared by the engine panel and Find databases: what is wrong with Docker, in words, plus the one
// action that fixes it from here. Installing Docker is a copied command, never a button -- it needs
// admin rights and often a reboot.
function renderDockerNotice(target, docker, recheck) {
  target.innerHTML = "";
  if (!docker || docker.status === "ok") return;
  const p = document.createElement("p");
  p.className = "status-line";
  if (docker.installed === false) {
    p.textContent =
      "Docker is not installed, so Postgres, MySQL and SQL Server cannot be started for an app here. " +
      "Install Docker Desktop (winget install -e --id Docker.DockerDesktop), or install the database " +
      "server yourself and use Find databases. H2 needs neither.";
    target.appendChild(p);
  } else {
    p.textContent =
      "Docker is installed but not running, so containers were not checked and Postgres, MySQL and " +
      "SQL Server cannot be started for an app yet. H2 needs neither. ";
    const start = document.createElement("button");
    start.type = "button";
    start.textContent = "Start Docker Desktop";
    start.addEventListener("click", async () => {
      start.disabled = true;
      try {
        await invoke("start_docker_desktop");
        start.textContent = "starting -- re-checking in 30s";
        // The daemon answers some seconds after the window appears; one bounded re-check, not a poll.
        setTimeout(recheck, 30000);
      } catch (err) {
        start.textContent = "Start Docker Desktop";
        start.disabled = false;
        p.appendChild(document.createTextNode(` (${err})`));
      }
    });
    p.appendChild(start);
    target.appendChild(p);
  }
  if (docker.detail) {
    const hint = document.createElement("div");
    hint.className = "field-hint";
    hint.textContent = `docker said: ${docker.detail}`;
    target.appendChild(hint);
  }
}

document.getElementById("doctor-refresh").addEventListener("click", async () => {
  await loadDoctor();
  // Re-check means re-check: the engine list comes from the installed CLI, which the user may have
  // just changed on the Versions tab.
  await refreshEngineMatrix();
});
document.getElementById("doctor-app-picker").addEventListener("change", loadDoctor);

// ---------------------------------------------------------------------------------------------
// 2: Install screen (M3/M4)
// ---------------------------------------------------------------------------------------------

// Java and Python: two guided assistants of the same shape (the Docker one lives in dbsetup.js).
//
// The audience is not technical. Each step says, in plain words, what the thing is for, whether this
// computer already has it, and the ONE thing to do next -- a single button that downloads NPDev's own
// copy (no administrator prompt, nothing else on the computer changes), with a percentage while it runs
// and a re-check by itself afterwards. Paths and version numbers are secondary detail under "Details".
//
// A system Java/Python that already works is used as it is: the Manager never records it anywhere
// (when `manager.jdk_home` is unset the CLI resolves JAVA_HOME/PATH itself, the proven fallback), and
// installing NPDev's own copy anyway stays possible from Details -- a pinned copy the machine's own
// cannot drift out from under is a real choice, just not one a beginner has to make.
const RUNTIME_ASSISTANTS = {
  jdk: {
    command: "install_jdk",
    operation: "install-java",
    what: "Java",
    size: "about 190 MB",
    describe(status) {
      if (status.resolved === "portable") return { ready: true, detail: `NPDev's own copy, in ${status.path}` };
      if (status.resolved === "system") return { ready: true, detail: `Java ${status.systemJavaVersion} already on this computer, in ${status.systemJava}`, system: true };
      return { ready: false };
    },
    async status() { return invoke("jdk_status"); },
  },
  python: {
    command: "install_python",
    operation: "install-python",
    what: "Python",
    size: "about 30 MB",
    describe(status) {
      if (status.systemPython) return { ready: true, detail: `Python already on this computer: ${status.systemPython}`, system: true };
      if (status.portableInstalled) return { ready: true, detail: "NPDev's own copy" };
      return { ready: false };
    },
    async status() { return invoke("python_status"); },
  },
};

const runtimeEls = (key) => ({
  status: document.getElementById(`${key}-status`),
  hint: document.getElementById(`${key}-hint`),
  bar: document.getElementById(`${key}-progress`),
  btn: document.getElementById(`${key}-install-btn`),
  details: document.getElementById(`${key}-details`),
  detailText: document.getElementById(`${key}-details-text`),
  anyway: document.getElementById(`${key}-install-anyway`),
});

async function refreshRuntimeAssistant(key) {
  const a = RUNTIME_ASSISTANTS[key];
  const el = runtimeEls(key);
  let state;
  try {
    state = a.describe(await a.status());
  } catch (err) {
    el.status.textContent = `Could not check ${a.what} on this computer.`;
    el.hint.textContent = String(err);
    return;
  }
  el.btn.disabled = false;
  if (state.ready) {
    el.status.textContent = `✓ ${a.what} is ready.`;
    el.hint.textContent = "Nothing to do here.";
    el.btn.hidden = true;
    el.details.hidden = false;
    el.detailText.textContent = state.detail;
    el.anyway.hidden = !state.system;
  } else {
    el.status.textContent = `${a.what} is not on this computer yet.`;
    el.hint.textContent = `Press the button: NPDev downloads its own copy (${a.size}), just for NPDev. No permission is needed and nothing else on your computer changes.`;
    el.btn.hidden = false;
    el.btn.textContent = `Install ${a.what} for NPDev`;
    el.details.hidden = true;
  }
}
async function refreshJdkStatus() { return refreshRuntimeAssistant("jdk"); }
async function refreshPythonStatus() { return refreshRuntimeAssistant("python"); }

async function installRuntime(key) {
  const a = RUNTIME_ASSISTANTS[key];
  const el = runtimeEls(key);
  NPDevSupport.clearHelp(el.status);
  el.btn.disabled = true;
  el.anyway.disabled = true;
  el.bar.hidden = false;
  el.bar.removeAttribute("value");
  el.status.textContent = `Downloading ${a.what}…`;
  el.hint.textContent = "This can take a few minutes. You can keep using the Manager.";
  try {
    await invoke(a.command);
    await refreshRuntimeAssistant(key);
    if (key === "jdk") await loadDoctor();
  } catch (err) {
    el.status.textContent = `${a.what} could not be installed.`;
    el.hint.textContent = `Check the internet connection and press the button again. If it keeps failing, Get help explains what happened. (${err})`;
    offerHelp(el.status, { operation: a.operation, error: err, screen: "install" });
    el.btn.hidden = false;
    el.btn.disabled = false;
  } finally {
    el.bar.hidden = true;
    el.anyway.disabled = false;
  }
}

for (const key of Object.keys(RUNTIME_ASSISTANTS)) {
  runtimeEls(key).btn.addEventListener("click", () => installRuntime(key));
  runtimeEls(key).anyway.addEventListener("click", () => installRuntime(key));
  listen(`${key}-progress`, (event) => {
    const el = runtimeEls(key);
    const { downloaded, total } = event.payload;
    if (total) {
      el.bar.max = total;
      el.bar.value = downloaded;
      el.status.textContent = `Downloading ${RUNTIME_ASSISTANTS[key].what}… ${Math.floor((downloaded / total) * 100)}%`;
    } else {
      el.bar.removeAttribute("value");
    }
  });
}

async function refreshTagList(forceRefresh) {
  const picker = document.getElementById("tag-picker");
  picker.innerHTML = `<option>loading&hellip;</option>`;
  try {
    const tags = await invoke("list_tags", { forceRefresh: !!forceRefresh });
    picker.innerHTML = tags.map((t) => `<option value="${escapeHtml(t.name)}">${escapeHtml(t.name)} (${escapeHtml(t.committed_at.slice(0, 10))})</option>`).join("");
  } catch (err) {
    picker.innerHTML = `<option>could not load: ${escapeHtml(err)}</option>`;
  }
}

document.getElementById("tag-refresh-btn").addEventListener("click", () => refreshTagList(true));

// Reflects `manager.json`'s `use_local_repo`/`local_repo_path` in step 3, and dims the
// download-a-tag controls while a local checkout is active -- the two sources are mutually
// exclusive, so letting both look equally live invites picking a tag that then does nothing.
async function refreshLocalRepoConfig() {
  const cfg = await invoke("local_repo_config");
  const toggle = document.getElementById("local-repo-toggle");
  const pathRow = document.getElementById("local-repo-path-row");
  const pathDisplay = document.getElementById("local-repo-path-display");
  toggle.checked = !!cfg.active;
  pathRow.hidden = !cfg.active;
  pathDisplay.textContent = cfg.path || "(no folder selected)";
  document.getElementById("tag-picker").disabled = cfg.active;
  document.getElementById("tag-refresh-btn").disabled = cfg.active;
  document.getElementById("version-install-btn").disabled = cfg.active;
}

document.getElementById("local-repo-pick-btn").addEventListener("click", async () => {
  // The dialog is native and the folder it returns is recorded by the same command: the page never names one.
  let path;
  try {
    path = await invoke("pick_local_repo_folder");
  } catch (err) {
    alert(String(err));
    return;
  } finally {
    // Also after Cancel: the toggle may have just been flipped on with no folder on record yet.
    await refreshLocalRepoConfig();
  }
  if (!path) return;
  await refreshSetupStatus();
  await refreshEngineMatrix();
});

document.getElementById("local-repo-toggle").addEventListener("change", async (e) => {
  if (e.target.checked) {
    // Re-showing the picker row before the folder pick resolves so the toggle doesn't flash back
    // off in between -- `refreshLocalRepoConfig()` below is what actually settles its state.
    document.getElementById("local-repo-path-row").hidden = false;
    const cfg = await invoke("local_repo_config");
    if (cfg.path) {
      // A path is already on record -- re-activating the toggle alone is enough, no need to make
      // the user re-pick the same folder every time they flip it back on.
      try {
        await invoke("use_local_npdev_repo");
      } catch (err) {
        alert(NPDevI18n.tr("could not use {path}: {err}", { path: cfg.path, err }));
      }
    } else {
      document.getElementById("local-repo-pick-btn").click();
      return; // the click handler above already calls refreshLocalRepoConfig() when it settles
    }
  } else {
    await invoke("use_downloaded_npdev_version");
  }
  await refreshLocalRepoConfig();
  await refreshSetupStatus();
  await refreshEngineMatrix();
});

// The last tag this window downloaded, so the step-3 line can say whether it became the current
// one. Deliberately not persisted: it is about what just happened in front of the user.
let lastDownloadedTag = null;

async function installSelectedVersion() {
  const picker = document.getElementById("tag-picker");
  const tag = picker.value;
  if (!tag) return false;
  let ok = false;
  const btn = document.getElementById("version-install-btn");
  const bar = document.getElementById("version-progress");
  btn.disabled = true;
  bar.hidden = false;
  bar.removeAttribute("value");
  try {
    await invoke("install_npdev_version", { tag });
    lastDownloadedTag = tag;
    await refreshVersionsScreen();
    // The engine list is answered by the installed CLI, and `loadEngines()` used to run only from
    // init() -- so on a fresh machine the New-app dropdown said "(install an NPDev version first)"
    // forever after a version WAS installed, until the Manager was restarted.
    await refreshEngineMatrix();
    // Setup's status names the CURRENT version, which this download may or may not have changed.
    await refreshSetupStatus();
    ok = true;
  } catch (err) {
    alert(NPDevI18n.tr("could not install {tag}: {err}", { tag, err }));
  } finally {
    btn.disabled = false;
    bar.hidden = true;
  }
  return ok;
}
document.getElementById("version-install-btn").addEventListener("click", () => installSelectedVersion());

listen("version-install-progress", (event) => {
  const bar = document.getElementById("version-progress");
  const { downloaded, total } = event.payload;
  if (total) {
    bar.max = total;
    bar.value = downloaded;
  } else {
    bar.removeAttribute("value");
  }
});

// The honest answer to "has setup run?", asked of the machine rather than remembered by this window.
//
// What was here before: an HTML literal reading "not run yet" that ONLY the click handler below ever
// rewrote. So a Manager whose jars were staged months ago said "not run yet" on every launch, and a
// Manager whose staged jars had since been deleted still said "done". There were no criteria at all
// -- these are the criteria, and they are doctor's own two checks (`runtimehost-jars`,
// `ai-knowledge-index`) rather than a second opinion about the same machine.
async function refreshSetupStatus() {
  const statusEl = document.getElementById("setup-status");
  const btn = document.getElementById("setup-run-btn");
  let status;
  try {
    status = await invoke("setup_status");
  } catch (err) {
    statusEl.textContent = `could not read the setup status: ${err}`;
    return;
  }
  renderVersionHint(status.currentVersion);
  renderNpdevEasy(status);
  if (!status.currentVersion) {
    // Pressing Run setup here fails with the CLI resolver's raw string ("no NPDev version installed
    // -- install one first"). Saying which step to do instead, and disabling the button, is the same
    // information delivered before the failure rather than after it.
    statusEl.textContent = "First install NPDev (step 3).";
    btn.disabled = true;
    return;
  }
  btn.disabled = false;
  if (status.jarsStaged && status.aiIndexPresent) {
    statusEl.textContent = "✓ NPDev is prepared.";
  } else if (status.jarsStaged) {
    statusEl.textContent = "✓ NPDev is prepared. (One optional part for AI tools is missing: Prepare NPDev again adds it.)";
  } else {
    statusEl.textContent = "NPDev still needs to prepare itself on this computer: press Prepare NPDev (once, a few minutes).";
  }
}

// Step 3's own line. `install_npdev_version` deliberately does not switch `current_version` when one
// is already set, so downloading a newer tag and then pressing Run setup sets up the OLD version.
// The Versions tab owns switching; this only stops the difference being invisible.
// Step 3's plain status and its one button (shown while NPDev is missing or not prepared).
function renderNpdevEasy(status) {
  const el = document.getElementById("npdev-easy-status");
  const btn = document.getElementById("npdev-easy-btn");
  if (!el || !btn || btn.disabled) return; // mid-install: the click handler owns the line
  if (status.currentVersion) {
    el.textContent = `✓ NPDev ${status.currentVersion} is installed.`;
    btn.hidden = true;
  } else {
    el.textContent = "NPDev is not on this computer yet. Press the button: NPDev downloads its newest version and prepares it.";
    btn.hidden = false;
  }
}

function renderVersionHint(currentVersion) {
  const el = document.getElementById("version-status");
  if (!el) return;
  if (!currentVersion) {
    el.textContent = lastDownloadedTag
      ? `downloaded ${lastDownloadedTag}.`
      : "no version installed yet.";
    return;
  }
  if (lastDownloadedTag && lastDownloadedTag !== currentVersion) {
    el.textContent =
      `downloaded ${lastDownloadedTag}; the current version is still ${currentVersion} -- ` +
      `switch on the Versions tab, or setup and every app will use ${currentVersion}.`;
  } else {
    el.textContent = `current version: ${currentVersion}.`;
  }
}

async function runSetup() {
  const btn = document.getElementById("setup-run-btn");
  const statusEl = document.getElementById("setup-status");
  const logEl = document.getElementById("setup-log");
  btn.disabled = true;
  logEl.hidden = false;
  logEl.textContent = "";
  statusEl.textContent = "running…";
  NPDevSupport.clearHelp(statusEl);
  // A local jar build is ~10 silent minutes on stdout. Elapsed time, the usual range and the latest
  // narration line are what tell a user "working" apart from "hung".
  const progressEl = document.getElementById("setup-progress");
  const started = Date.now();
  const tick = () => {
    const s = Math.floor((Date.now() - started) / 1000);
    progressEl.textContent =
      `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")} elapsed. Usually under a minute when ` +
      `prebuilt jars can be downloaded; a local build takes about 5-15 minutes the first time ` +
      `(faster once Gradle's caches are warm). Other tabs stay usable.` +
      (lastSetupNarration ? `\nLatest: ${lastSetupNarration}` : "");
  };
  lastSetupNarration = "";
  progressEl.hidden = false;
  progressEl.closest("section").setAttribute("aria-busy", "true");
  tick();
  const timer = setInterval(tick, 1000);
  try {
    const result = await invoke("run_setup");
    const source = result.jarsSource === "download" ? "downloaded (fast)" : "built locally (slow)";
    statusEl.textContent = "Done: NPDev is ready to make apps.";
    statusEl.title = `jars ${source}`;
    logEl.textContent += `done -- jars ${source}\n`;
    // The log is for when something goes wrong; on success the one sentence above is the whole answer.
    logEl.hidden = true;
  } catch (err) {
    statusEl.textContent = `failed: ${err}`;
    offerHelp(statusEl, { operation: "npdev-setup", error: err, screen: "install" });
    // The run's own account goes to the log as well as the status line, because the line below is
    // about to be replaced by what is actually on disk NOW. The two answer different questions --
    // "what did this run do" and "what is staged" -- and only the second survives a restart, which
    // is the entire point of this section. Neither is allowed to overwrite the other silently.
    logEl.textContent += `failed: ${err}\n`;
  } finally {
    clearInterval(timer);
    progressEl.hidden = true;
    progressEl.closest("section").removeAttribute("aria-busy");
    btn.disabled = false;
    await refreshSetupStatus();
  }
}
document.getElementById("setup-run-btn").addEventListener("click", () => runSetup());

// Step 3's one button: the newest version, downloaded and prepared, in one go. The tag list is
// newest-first (list_tags), so the first entry is the one a beginner wants.
document.getElementById("npdev-easy-btn").addEventListener("click", async () => {
  const btn = document.getElementById("npdev-easy-btn");
  const statusEl = document.getElementById("npdev-easy-status");
  btn.disabled = true;
  try {
    const picker = document.getElementById("tag-picker");
    if (!picker.options.length || !picker.options[0].value) await refreshTagList(true);
    if (!picker.options.length || !picker.options[0].value) {
      statusEl.textContent = "Could not reach the internet to find NPDev. Check the connection and press the button again.";
      return;
    }
    picker.selectedIndex = 0;
    statusEl.textContent = "Downloading NPDev…";
    if (!(await installSelectedVersion())) {
      statusEl.textContent = "NPDev could not be downloaded. Check the internet connection and press the button again.";
      return;
    }
    statusEl.textContent = "Preparing NPDev… this can take a few minutes. You can keep using the Manager.";
    await runSetup();
  } finally {
    btn.disabled = false;
    await refreshSetupStatus();
  }
});

let lastSetupNarration = "";

// stderr narration ("npdev setup: [1/3] building Kernel/Contract runtime jars", Gradle's output):
// the only sign of life between "jars started" and "jars done".
listen("setup-narration", (event) => {
  const line = String(event.payload);
  lastSetupNarration = line.length > 160 ? `${line.slice(0, 157)}...` : line;
  // ACC-3: tell a screen reader about progress, but at most once every 6 seconds -- Gradle narrates
  // hundreds of lines and announcing each one would make the announcement useless.
  const now = Date.now();
  if (now - (window.__lastSetupAnnounce || 0) > 6000) {
    window.__lastSetupAnnounce = now;
    const announce = document.getElementById("setup-announce");
    if (announce) announce.textContent = lastSetupNarration;
  }
  const logEl = document.getElementById("setup-log");
  logEl.hidden = false;
  logEl.textContent += line + "\n";
  logEl.scrollTop = logEl.scrollHeight;
});

listen("setup-event", (event) => {
  const payload = event.payload;
  // The closing {"command":"setup",...} envelope repeats every phase line above it as one unreadable
  // JSON blob; the click handler already writes the one-line verdict, so the envelope is not logged.
  if (payload.schemaVersion === "npdev-cli-result.v1") return;
  const logEl = document.getElementById("setup-log");
  logEl.hidden = false;
  const line = payload.phase ? `[${payload.phase}] ${payload.status}${payload.seconds ? ` (${payload.seconds}s)` : ""}` : JSON.stringify(payload);
  logEl.textContent += line + "\n";
  logEl.scrollTop = logEl.scrollHeight;
});

// ---------------------------------------------------------------------------------------------
// Install step 5: Monitored App Paths.
//
// One writable editor for a list two other screens consume (the Monitor scans these folders, the
// Run tab offers the apps they contain). It used to live inside the Monitor only, which made "where
// do my apps live" -- machine configuration, answered once -- something you had to open a wall of
// running apps to change.
//
// The same three commands the Monitor used: `get_inspect_paths`, `set_inspect_paths`,
// `pick_inspect_folders`. The stored field keeps its name; renaming it would orphan every existing
// manager.json for the sake of a label.
// ---------------------------------------------------------------------------------------------

let monitoredPaths = [];

async function refreshAppPaths() {
  try {
    monitoredPaths = await invoke("get_inspect_paths");
  } catch (err) {
    document.getElementById("apppaths-status").textContent = `could not read the saved paths: ${err}`;
    return;
  }
  renderAppPaths();
}

function renderAppPaths() {
  const holder = document.getElementById("apppaths-chips");
  holder.innerHTML = monitoredPaths
    .map(
      (p, i) =>
        `<span class="path-chip">${escapeHtml(p)}<button class="path-chip-x" data-rm="${i}" title="Remove" aria-label="Remove ${escapeHtml(p)}">✕</button></span>`
    )
    .join("");
  holder.querySelectorAll("[data-rm]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      monitoredPaths.splice(Number(btn.dataset.rm), 1);
      await persistAppPaths();
    });
  });
  const status = document.getElementById("apppaths-status");
  status.textContent = monitoredPaths.length
    ? `${monitoredPaths.length} folder(s) monitored.`
    : "none yet -- Running apps and Start & stop will show only apps this Manager created.";
}

// Every mutation persists immediately: a list that is only saved on some later action is a list
// that is one crash away from being wrong, and this one decides what two other screens can see.
async function persistAppPaths() {
  try {
    await invoke("set_inspect_paths", { paths: monitoredPaths });
  } catch (err) {
    document.getElementById("apppaths-status").textContent = `could not save: ${err}`;
    return;
  }
  renderAppPaths();
}

async function addAppPaths(paths) {
  const fresh = (paths || []).map((p) => (p || "").trim()).filter((p) => p && !monitoredPaths.includes(p));
  if (fresh.length === 0) return;
  monitoredPaths.push(...fresh);
  await persistAppPaths();
}

document.getElementById("apppaths-add").addEventListener("keydown", async (event) => {
  if (event.key !== "Enter") return;
  const value = event.target.value.trim();
  if (!value) return;
  event.target.value = "";
  await addAppPaths([value]);
});

document.getElementById("apppaths-browse").addEventListener("click", async () => {
  let picked = [];
  try {
    picked = await invoke("pick_inspect_folders");
  } catch (err) {
    document.getElementById("apppaths-status").textContent = `could not open the folder picker: ${err}`;
    return;
  }
  // An empty result is the user cancelling the dialog, not an empty selection -- doing nothing is
  // the only correct response, and clearing the list here would be a data-loss bug wearing a
  // "helpful" hat.
  if (picked.length === 0) return;
  await addAppPaths(picked);
});

// ---------------------------------------------------------------------------------------------
// 3: Apps screen (M5)
// ---------------------------------------------------------------------------------------------

async function refreshAppList() {
  const apps = await invoke("list_apps");
  const container = document.getElementById("app-list");
  await window.NPDevApps.proposeFolder();
  if (apps.length === 0) {
    container.innerHTML = `<p class="status-line">no apps yet -- create one below.</p>`;
    return;
  }
  container.innerHTML = apps
    .map((a) => {
      const which = `data-app-dir="${escapeHtml(a.directory)}" data-name="${escapeHtml(a.name)}"`;
      return `
      <div class="app-item">
        <span class="app-item-name"><strong translate="no">${escapeHtml(a.name)}</strong><span class="found" translate="no">${escapeHtml(a.directory)}</span></span>
        <span class="app-item-actions">
          <button class="primary ws-open" data-ws-open="${escapeHtml(a.directory)}" data-name="${escapeHtml(a.name)}">Open</button>
          <button data-open="${escapeHtml(a.directory)}">Open folder</button>
          <details class="app-more">
            <summary>More</summary>
            <div class="app-more-menu">
              <button type="button" data-app-action="rename" ${which}>Rename</button>
              <button type="button" data-app-action="duplicate" ${which}>Duplicate</button>
              <button type="button" data-app-action="backups" ${which}>Backups&hellip;</button>
              <button type="button" class="destructive" data-app-action="delete" ${which}>Delete&hellip;</button>
            </div>
          </details>
        </span>
      </div>`;
    })
    .join("");
  container.querySelectorAll("[data-open]").forEach((btn) => {
    btn.addEventListener("click", () => invoke("open_folder", { path: btn.dataset.open }));
  });
  await window.NPDevApps.markGuides();
}

// ---------------------------------------------------------------------------------------------
// M5 + W5.3: the engine picker.
//
// Every option, default port, summary and warning below comes from `npdev engines --json`. Nothing
// about engines is written in this file, deliberately: the Manager's job is to be a window onto the
// CLI, and a hardcoded list here would be a second source of truth that goes stale exactly when it
// matters -- the day an engine stops (or starts) being supported.
// ---------------------------------------------------------------------------------------------

let engineCatalog = [];
// Why the last load failed, if it did -- shared by the New-app dropdown and the Ready screen's
// engine panel so the two cannot describe the same failure differently.
let engineLoadError = null;

async function loadEngines() {
  const select = document.getElementById("new-app-engine");
  // The starters come from the same installed CLI as the engines, so they are re-read at the same moments.
  // Not awaited: the first screen must not wait for them.
  window.NPDevApps.loadStarters();
  try {
    const listing = await invoke("list_engines");
    engineCatalog = listing.engines || [];
    engineLoadError = null;
  } catch (err) {
    // No installed NPDev version yet is the ordinary case on a fresh machine. Say so instead of
    // silently offering an empty dropdown, which reads as "this app has no database options".
    engineCatalog = [];
    engineLoadError = String(err);
    select.innerHTML = `<option value="">(install an NPDev version first)</option>`;
    document.getElementById("new-app-engine-summary").textContent = String(err);
    return;
  }
  select.innerHTML = engineCatalog
    .map(
      (e) =>
        `<option value="${escapeHtml(e.key)}">${escapeHtml(e.plainName || e.externalName)}${
          e.status === "supported" ? "" : "  (experimental)"
        }</option>`
    )
    .join("");
  applyEngineSelection();
}

function applyEngineSelection() {
  const key = document.getElementById("new-app-engine").value;
  const engine = engineCatalog.find((e) => e.key === key);
  const summaryEl = document.getElementById("new-app-engine-summary");
  const warningEl = document.getElementById("new-app-engine-warning");
  const connectionEl = document.getElementById("new-app-connection");
  // The database card looks for THIS engine on this machine (and Docker, for the three that need it).
  // Called for "no engine" too, so it clears itself instead of describing the previous pick.
  if (window.NPDevDbSetup) NPDevDbSetup.setEngine(engine || null);
  if (!engine) {
    summaryEl.textContent = "";
    warningEl.hidden = true;
    connectionEl.hidden = true;
    return;
  }
  // The plain account first; the technical one (an older CLI has only that) under Technical details.
  summaryEl.textContent = engine.plainSummary || engine.summary || "";
  const techEl = document.getElementById("new-app-engine-tech");
  if (techEl) {
    techEl.querySelector("p").textContent = engine.plainSummary ? engine.summary || "" : "";
    techEl.hidden = !engine.plainSummary || !engine.summary;
  }
  // The honesty notice is composed by the CLI, not here, so the wording a user sees in the Manager
  // and the wording they see in a terminal are the same sentence.
  warningEl.textContent = engine.honestyNotice || "";
  warningEl.hidden = !engine.honestyNotice;
  connectionEl.hidden = !engine.needsServer;
  if (engine.needsServer) {
    const portEl = document.getElementById("new-app-db-port");
    portEl.placeholder = String(engine.defaultPort || "");
  }
}

document.getElementById("new-app-engine").addEventListener("change", () => {
  applyEngineSelection();
  // Any previous verdict is about the PREVIOUS engine. Leaving a green result on screen after the
  // engine changes would be the worst kind of stale: reassuring, and about something else.
  document.getElementById("test-connection-rows").innerHTML = "";
});

// ---------------------------------------------------------------------------------------------
// M13: Test connection.
//
// Renders through renderCheckRows -- the same function the Ready screen uses, over the same check
// ids -- because the CLI answers both with one code path. If this button and Ready ever disagreed
// about one database, the disagreement would be the bug.
// ---------------------------------------------------------------------------------------------

document.getElementById("test-connection-btn").addEventListener("click", async () => {
  const btn = document.getElementById("test-connection-btn");
  const rows = document.getElementById("test-connection-rows");
  const engine = document.getElementById("new-app-engine").value;
  if (!engine) {
    rows.innerHTML = `<p class="status-line">pick a database first.</p>`;
    return;
  }
  const portRaw = document.getElementById("new-app-db-port").value.trim();
  btn.disabled = true;
  rows.innerHTML = `<p class="status-line">testing&hellip;</p>`;
  try {
    const result = await invoke("test_connection", {
      engine,
      dbHost: document.getElementById("new-app-db-host").value.trim() || null,
      dbPort: portRaw ? parseInt(portRaw, 10) : null,
      dbUser: document.getElementById("new-app-db-user").value.trim() || null,
      dbPassword: document.getElementById("new-app-db-password").value || null,
    });
    // Same reasoning as the toolbox below: a refusal (an unknown engine, say) arrives as an
    // npdev-cli-result.v1 error object with no `checks`, and rendering an empty list under
    // "NOT usable" would hide the one sentence that says why.
    if (!result.checks && result.error && result.error.message) {
      rows.innerHTML = `<p class="status-line">${escapeHtml(result.error.message)}</p>`;
      return;
    }
    renderCheckRows(rows, result.checks);
    const verdict = document.createElement("p");
    verdict.className = "status-line";
    verdict.textContent = result.ok
      ? "Connection usable."
      : "This connection is NOT usable yet -- see the rows above.";
    rows.appendChild(verdict);
  } catch (err) {
    reportableError(rows, { operation: "db-test-connection", error: err, screen: "apps", message: `could not test: ${err}` });
  } finally {
    btn.disabled = false;
  }
});

// ---------------------------------------------------------------------------------------------
// RUN-37: Find databases.
//
// Offers only what is RUNNING and reachable from here (the CLI withholds initArgs from anything
// else). Picking fills engine/host/port and ticks "This server is mine"; the password stays for the
// user to type, because detection never reads one.
// ---------------------------------------------------------------------------------------------

// The button lists EVERYTHING found (every engine); the card below it does the same job for the
// engine picked, by itself, whenever the pick changes. One renderer (dbsetup.js) serves both so the
// two can never describe the same machine differently.
document.getElementById("find-databases-btn").addEventListener("click", async () => {
  const btn = document.getElementById("find-databases-btn");
  btn.disabled = true;
  try {
    await NPDevDbSetup.findAll();
  } finally {
    btn.disabled = false;
  }
});

NPDevDbSetup.init({
  onUse: (db) => {
    useDetectedDatabase(db);
    // The user and password of a found server are the person's to type: show the fields.
    document.getElementById("new-app-connection-details").open = true;
  },
  // A server filled in for one engine must not follow the person to another engine's form.
  onRelease: () => {
    for (const id of ["new-app-db-host", "new-app-db-port", "new-app-db-user", "new-app-db-password"]) {
      document.getElementById(id).value = "";
    }
    document.getElementById("new-app-externally-provisioned").checked = false;
    document.getElementById("test-connection-rows").innerHTML = "";
  },
});

// Typing a connection by hand means "use THIS server": the card must stop offering to create one over it.
for (const id of ["new-app-db-host", "new-app-db-port", "new-app-db-user", "new-app-db-password"]) {
  document.getElementById(id).addEventListener("input", () => NPDevDbSetup.connectionEdited());
}

document.getElementById("new-app-parent-browse").addEventListener("click", async () => {
  let picked;
  try {
    picked = await invoke("pick_db_transfer_folder", { title: "Choose the folder to create the app in" });
  } catch (err) {
    document.getElementById("new-app-status").textContent = `could not open the folder picker: ${err}`;
    return;
  }
  // null is the user cancelling: keep whatever was typed.
  if (picked) document.getElementById("new-app-parent").value = picked;
});

function useDetectedDatabase(db) {
  const select = document.getElementById("new-app-engine");
  select.value = db.engine;
  // The change handler re-applies the engine's defaults and clears any stale test verdict.
  select.dispatchEvent(new Event("change"));
  document.getElementById("new-app-db-host").value = db.host || "";
  document.getElementById("new-app-db-port").value = db.port ? String(db.port) : "";
  document.getElementById("new-app-externally-provisioned").checked = true;
  // The card says "Filled in ... Type the user and password, then Test connection." itself (it is the
  // one that called this), so nothing is written here.
}

// "Start it now" on the Apps screen. A built app starts through the Home row's Start path (start_app). An app
// that is not built yet is prepared and run the way Manage does it: the Start & stop screen's start (start_dev),
// which generates and builds it first. A click while one is running does nothing.
let newAppStartBusy = false;
async function startNewApp(name, appDir) {
  if (newAppStartBusy) return;
  newAppStartBusy = true;
  const statusEl = document.getElementById("new-app-status");
  const startBtn = document.getElementById("new-app-start-btn");
  startBtn.disabled = true;
  try {
    let built = false;
    try {
      const scan = await invoke("monitor_scan", { includeInfo: false });
      const found = ((scan && scan.apps) || []).find((a) => a.appDir === appDir);
      built = !!(found && found.jarPath);
    } catch (e) {
      built = false;
    }
    const progress = window.NPDevStage.create;
    progress.hide();
    if (built) {
      statusEl.textContent = `Starting ${name}… Follow it in Running apps.`;
      progress.show(NPDevI18n.tr("Starting the app"));
      const failure = await window.NPDevHome.start({ name, appDir });
      if (failure) progress.finish(NPDevI18n.tr("The app could not start."));
      else progress.finish(NPDevI18n.tr("The start was sent. The app answers in a moment."));
      statusEl.textContent = failure
        ? `could not start ${name}: ${failure}. Open Manage for details.`
        : `Starting ${name}… Follow it in Running apps.`;
    } else {
      statusEl.textContent = `Getting ${name} ready… NPDev is building it; this can take a minute or two.`;
      document.getElementById("run-app-dir").value = appDir;
      // The dev events drive this line too (devStage), for as long as the build takes.
      devStageOnApps = true;
      const failure = await startFromRunScreen();
      if (failure) devStageOnApps = false;
      statusEl.textContent = failure
        ? `could not start ${name}: ${failure}. Open Manage for details.`
        : `Starting ${name}… Follow it in Start & stop.`;
    }
  } finally {
    startBtn.disabled = false;
    newAppStartBusy = false;
  }
}

document.getElementById("new-app-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const name = document.getElementById("new-app-name").value.trim();
  const parentDir = document.getElementById("new-app-parent").value.trim();
  const engine = document.getElementById("new-app-engine").value || null;
  const statusEl = document.getElementById("new-app-status");
  const createBtn = document.getElementById("new-app-create-btn");
  // `init` takes seconds; without this a second click (or Enter) ran it again on the folder the
  // first one had just filled, and its refusal overwrote "created." -- a success reported as a failure.
  if (createBtn.disabled) return;
  createBtn.disabled = true;
  document.getElementById("new-app-start-btn").hidden = true;
  document.getElementById("new-app-guide-btn").hidden = true;
  document.getElementById("new-app-extension-java").hidden = true;
  statusEl.textContent = "creating…";
  NPDevSupport.clearHelp(statusEl);
  const progress = window.NPDevStage.create;
  progress.hide();
  let provisioned = null;
  try {
    // "Create a new <engine> server in Docker" is ticked on the database card: make the container
    // FIRST, so a Docker problem is reported before an app folder exists, and fill the connection from
    // what the CLI created. Everything below then runs unchanged -- it only reads the form.
    const where = NPDevDbSetup.createWhere();
    progress.show(
      where
        ? NPDevI18n.tr("Step 1 of 2: setting up the database server")
        : NPDevI18n.tr("Writing your app's files")
    );
    if (where) {
      const engineLabel = NPDevDbSetup.engineLabel();
      statusEl.textContent = where === "private"
        ? `Installing NPDev's own ${engineLabel}… this takes a minute or two the first time.`
        : where === "service"
          ? `Installing ${engineLabel} as a Windows service… answer Yes when Windows asks for permission. This can take a few minutes.`
          : `Creating the ${engineLabel} server in Docker… the first time this downloads the image and can take a few minutes.`;
      const made = await NPDevDbSetup.createContainer(name);
      if (!made || !made.ok) {
        progress.finish(NPDevI18n.tr("It stopped while setting up the database server."));
        const e = (made && made.error) || {};
        statusEl.textContent = `not created: the ${engineLabel} server could not be created.`;
        for (const line of [e.message, e.fix]) {
          if (line) {
            const detail = document.createElement("span");
            detail.className = "field-hint db-detail";
            detail.textContent = line;
            statusEl.appendChild(detail);
          }
        }
        offerHelp(statusEl, { operation: "create-db-container", error: e.message || "", screen: "apps" });
        // Docker may have changed state under us (stopped, or its port taken): show what is true now.
        NPDevDbSetup.afterCreate();
        return;
      }
      provisioned = made.provisioned;
      document.getElementById("new-app-db-host").value = provisioned.host;
      document.getElementById("new-app-db-port").value = String(provisioned.port);
      document.getElementById("new-app-db-user").value = provisioned.user;
      document.getElementById("new-app-db-password").value = provisioned.password;
      document.getElementById("new-app-externally-provisioned").checked = true;
      // The container exists now: a retry (or the next app) must not tick "create" again and make a second one.
      NPDevDbSetup.connectionEdited();
      NPDevDbSetup.noteFilled();
      statusEl.textContent = "creating…";
      progress.show(NPDevI18n.tr("Step 2 of 2: writing your app's files"));
    }
    const result = await invoke("create_app", {
      name,
      parentDir,
      engine,
      // Blank fields are sent as null rather than "" so the CLI's own per-engine defaults stay in
      // charge -- an empty string would override a good default with nothing.
      dbHost: document.getElementById("new-app-db-host").value.trim() || null,
      // Read NOW, not from `portRaw` above: creating a database container fills this field after that was read.
      dbPort: parseInt(document.getElementById("new-app-db-port").value.trim(), 10) || null,
      dbUser: document.getElementById("new-app-db-user").value.trim() || null,
      dbPassword: document.getElementById("new-app-db-password").value || null,
      // STOR-15. Sent unconditionally as a real boolean, never omitted-when-false: `false` IS the
      // answer for a server NPDev provisioned, and it is the answer that arms Reset. A field that
      // vanished when unticked would make "the user said no" and "the UI never asked"
      // indistinguishable at the CLI -- which is the state this item exists to end.
      externallyProvisioned:
        document.getElementById("new-app-externally-provisioned").checked === true,
      starter: window.NPDevApps.chosenStarter(),
    });
    const createdDir = (result && result.created && result.created.directory) || `${parentDir}\\${name}\\${name}`;
    progress.finish(NPDevI18n.tr("Your app is created."));
    statusEl.textContent = `created ${name} in ${createdDir}. It is in the app list above and on Start & stop.`;
    // The same start the Home row's Start button runs (NPDevHome.start = home.js startApp), not a second path.
    const startBtn = document.getElementById("new-app-start-btn");
    startBtn.hidden = false;
    startBtn.onclick = () => startNewApp(name, createdDir);
    if (((result && result.created && result.created.files) || []).includes("STARTER.md")) {
      const guideBtn = document.getElementById("new-app-guide-btn");
      guideBtn.hidden = false;
      guideBtn.onclick = () => window.NPDevApps.showGuide(createdDir, name);
    }
    window.NPDevApps.resetStarter();
    if (provisioned) {
      const detail = document.createElement("span");
      detail.className = "field-hint db-detail";
      detail.textContent = provisioned.where === "private"
        ? `The ${NPDevDbSetup.engineLabel()} database runs in NPDev's own copy (${provisioned.host}:${provisioned.port}) and starts by itself when you sign in to Windows.`
        : provisioned.where === "service"
          ? `The ${NPDevDbSetup.engineLabel()} database runs as a Windows service (${provisioned.host}:${provisioned.port}) and starts with Windows.`
          : `The ${NPDevDbSetup.engineLabel()} database runs in the Docker container ${provisioned.name} ` +
            `(${provisioned.host}:${provisioned.port}) and starts again with Docker.`;
      statusEl.appendChild(detail);
    }
    // Cleared so pressing Create again cannot target the folder that now exists.
    document.getElementById("new-app-name").value = "";
    await refreshAppList();
    // M15: the new app becomes selectable on Ready immediately -- the moment its database checks
    // are most worth looking at is right after it is created.
    await refreshDoctorAppPicker();
    // The app someone just created is overwhelmingly the one they are about to run.
    document.getElementById("run-app-dir").value = "";
    await prefillRunAppDir();
  } catch (err) {
    const text = String(err);
    if (provisioned) {
      // The server exists even though the app does not; say so, or it is an orphan nobody knows about.
      NPDevDbSetup.afterCreate();
    }
    statusEl.textContent = text.includes("non-empty directory")
      ? `not created: ${parentDir}\\${name} already exists and is not empty. Pick another name or ` +
        `folder -- if you created it here earlier, it is already in the app list above.`
      : text === "That name cannot be used. Use letters, numbers, spaces or dashes."
        ? NPDevI18n.tr(text)
        : `failed: ${text}`;
    progress.finish(NPDevI18n.tr("The app was not created."));
    offerHelp(statusEl, { operation: "create-app", error: text, screen: "apps", appDir: `${parentDir}\\${name}` });
  } finally {
    createBtn.disabled = false;
  }
});

// ---------------------------------------------------------------------------------------------
// 4: Run screen (M6)
// ---------------------------------------------------------------------------------------------

// Defaults the app-folder field to the most recently created app, same as the doctor picker
// (M15) already does -- retyping a path the Manager itself just wrote is pure friction. Only
// touches the field while it is still empty, so it never clobbers a folder the user typed or
// picked for an app the Manager did not create.
async function prefillRunAppDir() {
  const input = document.getElementById("run-app-dir");
  if (input.value.trim()) return;
  let apps = [];
  try {
    apps = await invoke("list_apps");
  } catch {
    apps = [];
  }
  if (apps.length === 0) return;
  input.value = apps[apps.length - 1].directory;
}

// ---------------------------------------------------------------------------------------------
// The app selector.
//
// Until now this screen offered one bare text field and a one-shot prefill of the last app the
// Manager itself created -- so running anything else meant typing an absolute path from memory,
// including every app generated outside the Manager. The list comes from `monitor_scan`, which
// already searches the union of the Monitored App Paths and every registered app directory (and
// recognises an app by its contents, not its folder name).
//
// `#run-app-dir` remains the ONE value Start/Stop and all five database buttons read. The picker
// writes into it and never becomes a second source of truth -- which is also why typing resets the
// picker: two controls that silently disagree about which app you are about to reset is a bad way
// to find out about a bug.
// ---------------------------------------------------------------------------------------------

let runScanApps = [];

function folderLeaf(path) {
  const parts = String(path || "").split(/[\\/]/).filter(Boolean);
  return parts.length ? parts[parts.length - 1] : String(path || "");
}

async function refreshRunAppPicker() {
  const picker = document.getElementById("run-app-picker");
  const manual = `<option value="">(type a folder below)</option>`;
  let apps = [];
  try {
    const result = await invoke("monitor_scan", { includeInfo: false });
    // `not-an-app` entries are directories the scan looked at and rejected. They belong on the
    // Monitor's wall (it says what it looked at) and not in a list of things you can run.
    apps = (result.apps || []).filter((a) => a.status !== "not-an-app");
  } catch (err) {
    // A scanner that cannot run must never block this screen: manual entry is the older path and it
    // still works. Saying why beats an empty dropdown.
    picker.innerHTML = `${manual}<option value="" disabled>(scan unavailable -- ${escapeHtml(err)})</option>`;
    picker.value = "";
    return;
  }
  runScanApps = apps;
  picker.innerHTML =
    manual +
    apps
      .map(
        (a) =>
          `<option value="${escapeHtml(a.appDir)}">${escapeHtml(a.name || folderLeaf(a.appDir))} -- ${escapeHtml(a.appDir)}</option>`
      )
      .join("");
  syncRunPickerToField();
}

// Keeps the two controls honest in the other direction: the picker shows the manual option unless
// the folder in the field is genuinely one of the discovered apps.
function syncRunPickerToField() {
  const picker = document.getElementById("run-app-picker");
  const current = document.getElementById("run-app-dir").value.trim();
  picker.value = runScanApps.some((a) => a.appDir === current) ? current : "";
}

document.getElementById("run-app-picker").addEventListener("change", () => {
  const picker = document.getElementById("run-app-picker");
  if (!picker.value) return; // the manual option: leave whatever the user typed alone
  document.getElementById("run-app-dir").value = picker.value;
  const app = runScanApps.find((a) => a.appDir === picker.value);
  // The port the app's own resolved plan declares -- the same number the Monitor's card shows and
  // the app will actually bind. Guessing 8080 for an app whose plan says 8411 is how "it started
  // but the link is dead" happens.
  if (app && app.port) document.getElementById("run-port").value = app.port;
});

document.getElementById("run-app-dir").addEventListener("input", syncRunPickerToField);

document.getElementById("run-app-refresh").addEventListener("click", async () => {
  const btn = document.getElementById("run-app-refresh");
  btn.disabled = true;
  try {
    await refreshRunAppPicker();
  } finally {
    btn.disabled = false;
  }
});

// Item 0's on-entry refresh for the Run screen. Scanning shells out to the CLI, so it happens on
// entry and on explicit Refresh only -- never on a timer, on a screen whose job is to run one app.
window.__npdevRefreshRun = async function refreshRun() {
  await prefillRunAppDir();
  await refreshRunAppPicker();
  if (!devRunning) setRunState("stopped");
};

let devRunning = false;

// The one sentence at the top of Start and stop, and whether "Open in the browser" is offered.
function runAppName() {
  const dir = document.getElementById("run-app-dir").value.trim().replace(/[\\/]+$/, "");
  return dir ? dir.split(/[\\/]/).pop() : "";
}
function setRunState(state) {
  const el = document.getElementById("run-state");
  const open = document.getElementById("run-open-btn");
  const name = runAppName();
  if (!name) {
    el.textContent = "Choose an app first: press Change app at the top.";
  } else {
    el.textContent = state === "starting"
      ? `Starting ${name}… NPDev is building it; this can take a minute or two.`
      : state === "running"
        ? `✓ ${name} is running.`
        : state === "failed"
          ? `${name} could not start. The message below says why.`
          : `${name} is not running.`;
  }
  el.dataset.state = state;
  open.hidden = state !== "running";
  document.getElementById("run-map-btn").hidden = state !== "running";
  showFirstAdmin(state === "running");
}

// An app with username and password sign-in writes its first administrator to a file: say so while it runs.
let firstAdminFile = null;
async function showFirstAdmin(running) {
  const line = document.getElementById("run-first-admin");
  const appDir = document.getElementById("run-app-dir").value.trim();
  line.hidden = true;
  firstAdminFile = null;
  if (!running || !appDir) return;
  const file = await invoke("first_admin_file", { appDir }).catch(() => null);
  // The person may have stopped the app or picked another one meanwhile.
  if (!file || document.getElementById("run-state").dataset.state !== "running"
      || document.getElementById("run-app-dir").value.trim() !== appDir) return;
  firstAdminFile = file;
  line.hidden = false;
}

document.getElementById("run-first-admin-btn").addEventListener("click", () => {
  if (firstAdminFile) invoke("open_file", { path: firstAdminFile }).catch((err) => alert(String(err)));
});

document.getElementById("run-open-btn").addEventListener("click", () => {
  const href = document.getElementById("run-link").href;
  if (href && !href.endsWith("#")) openRunApp(href);
});

// The Start & stop screen's start: generate, build and run the app in dev mode (start_dev). It is also
// what Manage does for an app that is not ready yet, so the Apps screen's "Start it now" calls it too.
// Reads the folder and port from the screen; resolves to null when started, else to the error text.
async function startFromRunScreen() {
  const appDir = document.getElementById("run-app-dir").value.trim();
  const port = parseInt(document.getElementById("run-port").value, 10) || 8080;
  if (!appDir) {
    alert(NPDevI18n.tr("pick an app folder first"));
    return "pick an app folder first";
  }
  const logEl = document.getElementById("run-log");
  logEl.textContent = "";
  document.getElementById("run-banner").hidden = true;
  document.getElementById("run-extension-java").hidden = true;
  devStopAsked = false;
  document.getElementById("run-link").textContent = `http://localhost:${port}`;
  document.getElementById("run-link").href = `http://localhost:${port}`;
  document.getElementById("run-widgets-link").href = `http://localhost:${port}/widget-catalog.html`;
  try {
    setRunState("starting");
    window.NPDevStage.run.hide(); // a new start gets a new clock
    devStage(NPDevI18n.tr("Getting ready"));
    await invoke("start_dev", { appDir, port });
    devRunning = true;
    document.getElementById("run-start-btn").disabled = true;
    document.getElementById("run-stop-btn").disabled = false;
    return null;
  } catch (err) {
    devStageEnd(NPDevI18n.tr("The app could not start."));
    const banner = document.getElementById("run-banner");
    reportableError(banner, { operation: "start-app", error: err, screen: "run", appDir, message: `could not start: ${err}` });
    banner.hidden = false;
    setRunState("failed");
    return String(err);
  }
}

document.getElementById("run-start-btn").addEventListener("click", () => startFromRunScreen());

// The person pressed Stop (so an ending dev loop is expected, not a failure).
let devStopAsked = false;

// `dev` ended on its own before the app ever answered.
function devDiedStarting() {
  return !devStopAsked && document.getElementById("run-state").dataset.state === "starting";
}

document.getElementById("run-stop-btn").addEventListener("click", async () => {
  devStopAsked = true;
  await invoke("stop_dev");
  devRunning = false;
  devStageEnd(NPDevI18n.tr("Stopped."));
  setRunState("stopped");
  document.getElementById("run-start-btn").disabled = false;
  document.getElementById("run-stop-btn").disabled = true;
});

// ---------------------------------------------------------------------------------------------
// M14: the database toolbox.
//
// Every button runs `npdev db <operation>`, which runs the app's OWN generated `_ops` script. The
// parity work (E15) made those five byte-identical across Postgres, MySQL and SQL Server by having
// them branch on `profile.kind`; reimplementing any of them here would create a new twin free to
// drift from the scripts a terminal user runs.
// ---------------------------------------------------------------------------------------------

const DB_RESET_CONFIRMATION = "I_UNDERSTAND_DB_DATA_WILL_BE_DELETED";

async function runDbOperation(operation, confirm) {
  const appDir = document.getElementById("run-app-dir").value.trim();
  const out = document.getElementById("db-output");
  if (!appDir) {
    out.hidden = false;
    out.textContent = "pick an app folder first.";
    return;
  }
  out.hidden = false;
  out.textContent = `${operation}…`;
  try {
    const result = await invoke("db_operation", { appDir, operation, confirm: confirm || null });
    // The script's own words, verbatim. Re-describing what it did would be a second account of one
    // event, and the script is the one that was actually there.
    //
    // `error.message` is not a fallback afterthought: when the CLI refuses (no _ops toolbox yet, no
    // PowerShell, reset without the token) it emits an npdev-cli-result.v1 object that carries the
    // reason THERE and has no `output` at all. Reading only `output` would replace a precise,
    // actionable sentence with "(no output)" -- the silent-answer defect, reintroduced one layer up
    // from where the CLI took care to prevent it.
    out.textContent =
      result.output || (result.error && result.error.message) || (result.ok ? "(done)" : "(no output)");
  } catch (err) {
    out.textContent = String(err);
  }
}

for (const [id, operation] of [
  ["db-start-btn", "start"],
  ["db-stop-btn", "stop"],
  ["db-status-btn", "status"],
  ["db-connection-btn", "connection"],
]) {
  document.getElementById(id).addEventListener("click", () => runDbOperation(operation));
}

document.getElementById("db-reset-btn").addEventListener("click", async () => {
  // Reset DELETES the data. The CLI and the generated script both require an acknowledgement token;
  // the window must be at least as careful as the terminal, so the confirmation is explicit rather
  // than a one-click "are you sure" that reflexes straight through.
  const appDir = document.getElementById("run-app-dir").value.trim();
  if (!appDir) {
    const out = document.getElementById("db-output");
    out.hidden = false;
    out.textContent = "pick an app folder first.";
    return;
  }
  const answer = prompt(
    NPDevI18n.tr(
      "This DELETES all data in this app's database and removes its container.\n\n{appDir}\n\nThis cannot be undone. To confirm, type:\n{confirmation}",
      { appDir, confirmation: DB_RESET_CONFIRMATION }
    )
  );
  if (answer !== DB_RESET_CONFIRMATION) {
    const out = document.getElementById("db-output");
    out.hidden = false;
    out.textContent = "Reset cancelled -- nothing was deleted.";
    return;
  }
  await runDbOperation("reset", DB_RESET_CONFIRMATION);
});

// The app opens on its business screen, already signed in: the Manager reads the app's key itself.
function openRunApp(href) {
  const appDir = document.getElementById("run-app-dir").value.trim() || null;
  invoke("open_app_signed_in", { baseUrl: href, appDir }).catch(() => invoke("open_url", { url: href }));
}

document.getElementById("run-link").addEventListener("click", (event) => {
  event.preventDefault();
  const href = event.target.href;
  if (href && href !== "#") openRunApp(href);
});

document.getElementById("run-widgets-link").addEventListener("click", (event) => {
  event.preventDefault();
  const href = event.target.href;
  if (href && href !== "#") invoke("open_url", { url: href });
});

// The model map is an administrator page: open it signed in, like the app itself.
document.getElementById("run-map-btn").addEventListener("click", () => {
  const href = document.getElementById("run-link").href;
  if (!href || href.endsWith("#")) return;
  const baseUrl = href.replace(/\/+$/, "");
  const appDir = document.getElementById("run-app-dir").value.trim() || null;
  invoke("open_app_signed_in", { baseUrl, appDir, path: "model-map.html" })
    .catch(() => invoke("open_url", { url: `${baseUrl}/model-map.html` }));
});

// The step `npdev dev` is on, with the time since the start (or since the save that began a rebuild). The same
// line is mirrored on the Apps screen when "Start it now" there began the build.
let devStageOnApps = false;
const DEV_STAGES = {
  validate: "Step 1 of 4: checking your design",
  hotswap: "Applying your change to the running app",
  generate: "Step 2 of 4: writing the app",
  build: "Step 3 of 4: building the app (the longest step)",
  restart: "Step 4 of 4: starting the app",
};

function devStage(text) {
  window.NPDevStage.run.show(text);
  if (devStageOnApps) window.NPDevStage.create.show(text);
}

function devStageEnd(text) {
  window.NPDevStage.run.finish(text);
  if (devStageOnApps) window.NPDevStage.create.finish(text);
  devStageOnApps = false;
}

function devStageFollow(payload) {
  if (payload.kind === "phase" && DEV_STAGES[payload.phase]) devStage(NPDevI18n.tr(DEV_STAGES[payload.phase]));
  else if (payload.kind === "ready") devStageEnd(NPDevI18n.tr("Your app is running."));
  else if (payload.kind === "result" && payload.result !== "ok") devStageEnd(NPDevI18n.tr("It stopped at this step. The log says why."));
  else if (payload.kind === "down") devStageEnd(NPDevI18n.tr("The app is not running. The log says why."));
  else if (payload.kind === "stopped") {
    devStageEnd(devDiedStarting() ? NPDevI18n.tr("It stopped at this step. The log says why.") : NPDevI18n.tr("Stopped."));
  }
}

listen("dev-event", (event) => {
  const payload = event.payload;
  devStageFollow(payload);
  const logEl = document.getElementById("run-log");
  const banner = document.getElementById("run-banner");

  let line;
  switch (payload.kind) {
    case "changed":
      line = `changed: ${(payload.files || []).join(", ")}`;
      break;
    case "phase":
      line = `${payload.phase} …`;
      break;
    case "result":
      line = `  -> ${payload.result}`;
      // REFUSED: `dev` would not build a change that could lose data; it keeps watching either way.
      if (payload.result === "FAILED" || payload.result === "REFUSED") {
        banner.hidden = false;
        banner.className = "run-banner";
        if (document.getElementById("run-state").dataset.state === "running") {
          banner.textContent = "The last save had a problem. The app you already had running is still live -- fix the model and save again.";
        } else {
          // Nothing is running yet: the first build of this start failed, or was refused before it began.
          banner.textContent = payload.result === "REFUSED"
            ? "This change could lose data, so the app was not started. The log under Advanced says how to keep it. Change the model and save again."
            : "NPDev could not build the app. The log under Advanced says why. Press Stop before you start it again.";
          setRunState("failed");
          document.querySelector("#screen-run .run-advanced").open = true;
        }
      } else if (payload.result === "ok") {
        banner.hidden = true;
      }
      break;
    case "down":
      line = payload.reason || "the app is not running";
      break;
    case "classification":
      line = payload.appliedLive ? "change applied live (model-reload)" : `needs a rebuild -- ${payload.detail || "full regenerate + build"}`;
      break;
    case "diagnostics":
      line = `${payload.errorCount} error(s) -- see the banner above`;
      break;
    case "ready":
      line = `ready in ${payload.seconds}s${payload.metadataOnly ? " (fast path)" : ""}`;
      banner.hidden = true;
      setRunState("running");
      break;
    case "stopped":
      line = "stopped.";
      devRunning = false;
      if (devDiedStarting()) {
        banner.hidden = false;
        banner.className = "run-banner";
        banner.textContent = "NPDev could not start the app. The log under Advanced says why.";
        setRunState("failed");
        document.querySelector("#screen-run .run-advanced").open = true;
      } else if (document.getElementById("run-state").dataset.state !== "failed") {
        setRunState("stopped");
      }
      document.getElementById("run-start-btn").disabled = false;
      document.getElementById("run-stop-btn").disabled = true;
      break;
    case "extensionJavaWithoutSandbox":
      document.getElementById("run-extension-java").hidden = false;
      if (devStageOnApps) document.getElementById("new-app-extension-java").hidden = false;
      line = document.getElementById("run-extension-java").textContent;
      break;
    default:
      line = JSON.stringify(payload);
  }
  logEl.textContent += line + "\n";
  // What `npdev dev` printed before it gave up (a failure event carries it).
  if (payload.detail && payload.detail.length) logEl.textContent += payload.detail.join("\n") + "\n";
  logEl.scrollTop = logEl.scrollHeight;
});

// ---------------------------------------------------------------------------------------------
// 5: Versions screen (M7)
// ---------------------------------------------------------------------------------------------

async function refreshVersionsScreen() {
  const [installed, current, localRepo] = await Promise.all([
    invoke("list_installed_versions"),
    invoke("current_version"),
    invoke("local_repo_config").catch(() => ({ active: false })),
  ]);
  // What is ACTUALLY used. With "Use local repo" on, the checkout wins and the "current" download
  // below is ignored -- the screen used to say "current" about a version nothing was running.
  const usingLocal = Boolean(localRepo && localRepo.active && localRepo.path);
  const inUse = document.getElementById("versions-in-use");
  inUse.textContent = usingLocal
    ? `In use right now: your local checkout at ${localRepo.path} ("Use local repo" is on in Install step 3). ` +
      `The downloaded versions below are not used until you turn that off.`
    : current
      ? `In use right now: ${current}. Every app you generate or run is built with it.`
      : "No version in use yet -- download one on the Install tab (step 3).";
  const container = document.getElementById("version-list");
  if (installed.length === 0) {
    container.innerHTML = `<p class="status-line">no versions downloaded to this computer yet${
      usingLocal ? " (none needed while you use your local checkout)" : " -- see the Install tab"}.</p>`;
    return;
  }
  container.innerHTML = installed
    .map((v) => {
      const isCurrent = v.tag === current;
      const badge = !isCurrent ? "" : usingLocal
        ? '<span class="badge">selected, not in use</span>'
        : '<span class="badge">in use</span>';
      return `
      <div class="version-item ${isCurrent && !usingLocal ? "current" : ""}">
        <span>${escapeHtml(v.tag)}${badge}</span>
        <span>
          ${isCurrent ? "" : `<button data-use="${escapeHtml(v.tag)}">Use this version</button>`}
          <button data-remove="${escapeHtml(v.tag)}" ${isCurrent ? "disabled" : ""}>Remove</button>
        </span>
      </div>`;
    })
    .join("");
  container.querySelectorAll("[data-use]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      await invoke("set_current_version", { tag: btn.dataset.use });
      await refreshVersionsScreen();
    });
  });
  container.querySelectorAll("[data-remove]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      if (!confirm(NPDevI18n.tr("Remove {version}? This deletes its folder.", { version: btn.dataset.remove }))) return;
      try {
        await invoke("remove_installed_version", { tag: btn.dataset.remove });
        await refreshVersionsScreen();
      } catch (err) {
        alert(err);
      }
    });
  });
}

// ---------------------------------------------------------------------------------------------
// Boot
// ---------------------------------------------------------------------------------------------

// Item 0's on-entry refresh for the Install screen. Every status this screen shows can change while
// the Manager is open -- a JDK installed, a setup run, a version switched on the next tab -- and
// before this hook existed none of them was ever re-read after launch.
window.__npdevRefreshInstall = async function refreshInstall() {
  await refreshJdkStatus();
  await refreshPythonStatus();
  await refreshSetupStatus();
  // Also picks up paths added before this step existed: they are the same `inspect_paths` the
  // Monitor has been writing since D7, read out of the same manager.json.
  await refreshAppPaths();
  await NPDevDbSetup.refreshAssistant();
};

async function loadManagerVersion() {
  const el = document.getElementById("manager-version");
  if (!el) return;
  try {
    el.textContent = await invoke("manager_build_stamp");
  } catch (e) {
    try {
      el.textContent = `v${await invoke("manager_version")}`;
    } catch (e2) {
      el.textContent = "";
      return;
    }
  }
  try {
    el.title = await invoke("manager_version_description");
  } catch (e) {
    el.title = "NPDev Manager version";
  }
}

(async function init() {
  await initFakeBanner();
  await loadManagerVersion();
  showScreen("home");
  // Before loadDoctor: the picker's value is what tells doctor which app's database to check, so
  // populating it afterwards would make the first render the one WITHOUT database rows.
  await refreshDoctorAppPicker();
  await loadDoctor();
  // Everything the FIRST screen shows, before anything the other screens need -- these run in
  // series, and `refreshTagList` talks to GitHub. Measured on a real machine: with the engine panel
  // populated after the tag fetch, the answer to "what databases does this support" was still blank
  // several seconds after the window opened, on the screen that opens first.
  // (It also fills the New-app dropdown, from the same one call.)
  await refreshEngineMatrix();
  await refreshJdkStatus();
  await refreshPythonStatus();
  await refreshSetupStatus();
  await refreshAppPaths();
  await refreshAppList();
  // NPDev's own database servers (made without Docker) should be up before an app needs them. Best effort.
  invoke("start_own_db_servers").catch(() => {});
  await prefillRunAppDir();
  await refreshTagList(false);
  await refreshVersionsScreen();
  await refreshLocalRepoConfig();
})();
