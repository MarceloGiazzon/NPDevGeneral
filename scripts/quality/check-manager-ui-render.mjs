/**
 * Render the Manager's two newest screens in a real browser, against the CAPTURED fixtures, and
 * assert what they actually draw. MONITOR_PLAN B6/G1.
 *
 * WHY THIS EXISTS
 * ---------------
 * `--selftest` proves the Tauri commands; the CLI's own tests prove the answers. Until this file,
 * NOTHING had ever executed `monitor.js` or `scrap.js` -- the layer a user actually looks at was the
 * only layer with no coverage at all. That is the shape this project keeps finding one level up
 * (Tier B green while no app could boot; the dialect answering correctly while nothing asked).
 *
 * It renders the REAL fixtures, so it asserts against what the CLI actually returns rather than a
 * shape somebody invented -- and it catches what a headless assertion cannot: the first run showed
 * five cards squeezed into a 470px column (app.css's `max-width: 760px`, right for a form and wrong
 * for a wall), and the filmstrip printing Playwright's raw ANSI codes as `[2m` noise through the
 * middle of the failure message.
 *
 * USAGE
 * -----
 *     node scripts/quality/check-manager-ui-render.mjs [output-dir]
 *
 * Needs Playwright, which is NOT a dependency of this repo. It is resolved from the machine, in
 * order: $PLAYWRIGHT_MODULE, the editor's node_modules, then the ScrapForAI engine root that
 * `npdev monitor engine --json` reports. If none is present it SKIPS with a reason and exits 0 --
 * a check that cannot run must say so rather than fail a gate for a missing optional tool, and must
 * never pass silently.
 */
import { createServer } from "node:http";
import { execFileSync } from "node:child_process";
import { readFileSync, existsSync, writeFileSync, mkdirSync } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";
import { pathToFileURL } from "node:url";

const REPO = path.resolve(path.dirname(new URL(import.meta.url).pathname.replace(/^\//, "")), "..", "..");

/** Playwright, found on THIS machine -- never a path literal (REG-144). */
function resolvePlaywright() {
  const candidates = [];
  if (process.env.PLAYWRIGHT_MODULE) candidates.push(process.env.PLAYWRIGHT_MODULE);
  try {
    const answer = execFileSync(process.env.PYTHON ?? "python",
      [path.join(REPO, "NPDevCli", "npdev_cli.py"), "monitor", "engine", "--json"],
      { encoding: "utf8" });
    const engine = JSON.parse(answer);
    if (engine.root) candidates.push(path.join(engine.root, "node_modules", "playwright", "index.mjs"));
  } catch { /* no engine is a normal state, not an error */ }
  return candidates.find((c) => existsSync(c)) ?? null;
}

const playwrightModule = resolvePlaywright();
if (!playwrightModule) {
  console.log("SKIPPED -- Playwright is not available on this machine.");
  console.log("  Tried $PLAYWRIGHT_MODULE and the engine root");
  console.log("  reported by `npdev monitor engine --json`. Install one of them to run this check.");
  process.exit(0);
}
const { chromium } = await import(pathToFileURL(playwrightModule).href);


const UI = path.join(REPO, "NPDevManager", "ui");
const FIX = path.join(REPO, "NPDevManager", "fixtures");
// Screenshots and the JSON report are build output: never the current directory (that is the repo root when run from it).
const OUT = process.argv[2] || path.join(tmpdir(), "npdev-manager-ui-render");
mkdirSync(OUT, { recursive: true });

// Gallery order, same as src/themes.rs BUILT_IN (a Rust test pins that list).
const BUILTIN_ORDER = ["npdev-dark", "npdev-light", "retro", "synth", "farm", "warm", "windows", "high-contrast"];
const season = (id) => readFileSync(path.join(REPO, "NPDevSamples", "themes", "seasons", id + ".json"), "utf8");

const fixture = (name) => JSON.parse(readFileSync(path.join(FIX, name), "utf8"));

const SHIM = `
window.__TAURI__ = {
  core: {
    convertFileSrc: (p) => "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    invoke: async (name, args) => {
      const F = window.__FIXTURES__;
      switch (name) {
        case "is_fake_mode": return true;
        case "fake_doctor_scenarios":
          if (window.__releaseBuild) throw "command fake_doctor_scenarios not found";
          return Object.keys(F.doctors);
        case "open_file": case "open_folder":
          (window.__openedPaths = window.__openedPaths || []).push([name, args.path]); return null;
        case "pick_local_repo_folder": if (window.__pickRefused) throw window.__pickRefused; return null;
        case "use_local_npdev_repo": window.__reactivated = (window.__reactivated || 0) + 1; return null;
        case "set_fake_doctor_scenario": window.__scenario = args.name; return null;
        case "check_doctor":
          if (window.__doctorBroken) throw "python was not found";
          return F.doctors[window.__scenario || "doctor-all-green"];
        case "last_failed_run": return window.__lastFailed || null;
        // Only the Home block turns the providers fixture on: the AI providers screen drawing it exposes provider
        // names and a key tooltip that are not in the pt catalogue yet (a known gap, not Home's).
        case "providers_list": return window.__providersBroken ? Promise.reject("python was not found") : F.providers;
        // The AI providers tab's own block (window.__aiScreen): the captured npdev ai answers, and the key commands
        // record WHAT they were asked (never the key itself, only its length) so a check can read whose keys changed.
        case "ai_command": {
          if (!window.__aiScreen) return {};
          const section = args.args[0];
          (window.__aiCalls = window.__aiCalls || []).push(args.args);   // what the window asked, in order
          if (section === "users") return args.args[1] === "report" || args.args.length === 1 ? F.usersReport : { ok: true };
          return { providers: F.aiProviders, models: F.aiModels, presets: F.aiPresets, bindings: F.aiBindings, usage: F.aiUsage, spend: F.aiSpend }[section] || { ok: true };
        }
        case "providers_add": case "providers_remove": case "providers_test": {
          const seen = Object.assign({ cmd: name }, args);
          if ("key" in args) { seen.keyLength = args.key.length; delete seen.key; }
          (window.__providerCalls = window.__providerCalls || []).push(seen);
          return name === "providers_test" ? { ok: true, models: 3, seconds: 0.4 } : { ok: true, store: "stub-store" };
        }
        // The browser-AI launch (build, start, wait): every step is logged in order so a check can read the sequence.
        case "start_app": window.__started = args.appDir; (window.__launchLog = window.__launchLog || []).push("start:" + args.appDir); if (window.__startError) throw window.__startError; return null;
        case "stop_app": window.__stopped = args.appDir; (window.__launchLog = window.__launchLog || []).push("stop:" + args.appDir); return { ok: true, how: "stub" };
        case "generate_app_from_model": (window.__launchLog = window.__launchLog || []).push("generate:" + args.appDir); if (window.__generateError) throw window.__generateError; return window.__extensionJava === true;
        case "run_ops_script":
          (window.__launchLog = window.__launchLog || []).push("run:" + args.script + ":" + args.appDir);
          // Like the real one: the call returns at once and the build's end arrives later as an ops-event. Only the
          // browser-AI block turns this on, so the Monitor's own checks are not handed events they never asked for.
          if (window.__fireOpsDone) setTimeout(() => (window.__listeners["ops-event"] || []).forEach((f) => f({ payload: { kind: "done", script: args.script, exitCode: window.__buildExit || 0, logFile: "C:/apps/logs/ops-build.log" } })), 30);
          return null;
        case "relay_generated_app_dir": return args.modelDir + "-app";
        // "Ask the AI to fix this": Rust decides whether the failed run left a log (the page never reads one) and opens the conversation.
        case "relay_fix_available": (window.__fixAsked = window.__fixAsked || []).push(args.failure); return window.__fixAvailable !== false;
        case "relay_start_fix": window.__relayFixStarts = (window.__relayFixStarts || []).concat([args]); return F.relay.prompt;
        case "studio_history_list": return [];
        case "validate_prompter_model": return window.__studioValidation || { status: "passed", diagnostics: [] };
        case "jobs_list": window.__jobsListCalls = (window.__jobsListCalls || 0) + 1; return window.__jobsEmpty ? { ok: true, jobs: [], summary: {} } : F.jobs;
        case "jobs_action": window.__jobsActions = (window.__jobsActions || []).concat([args.action + ":" + args.jobId]); return { ok: true };
        case "recent_operations": return [{ operation: "install-java", intent: "install Java (JDK 17)", label: { en: "Install Java", pt: "Instalar o Java" }, startedAt: "2026-11-03T10:00:00Z", endedAt: "2026-11-03T10:01:00Z", running: false, ok: false }];
        case "list_apps": if (window.__apps) return window.__apps; return [{ name: "auxscreen", directory: "D:\\\\WorkSpace\\\\NPDev\\\\Build\\\\generated-finalapps\\\\auxscreen", created_at: "2026-11-03" }];
        case "list_engines": return { engines: window.__engines || [] };
        // The New-app database card (dbsetup.js). Each answer is overridable per case by the checks below.
        case "detect_databases": return window.__detect ? JSON.parse(JSON.stringify(window.__detect)) : {};
        case "provision_database": window.__provisionCalls = (window.__provisionCalls || []).concat([args]); return window.__provisionAnswer || F.dbProvision;
        case "start_db_container": window.__startedContainer = args.name; return args.name;
        case "install_docker_desktop": window.__installCalls = (window.__installCalls || 0) + 1; if (window.__installError) throw window.__installError; return "opened";
        case "start_docker_desktop": window.__dockerStarted = (window.__dockerStarted || 0) + 1; return "Docker Desktop.exe";
        case "wsl_status": return window.__wsl;
        case "install_wsl": window.__wslInstallCalls = (window.__wslInstallCalls || 0) + 1; if (window.__wslError) throw window.__wslError; return "opened";
        case "create_app": window.__createdApp = args; return { created: { directory: "D:/Apps/" + args.name + "/" + args.name } };
        case "manager_build_stamp": return "v0.0.0";
        // The shape the real jdk_status command returns (main.rs). Default is "no Java anywhere" (the first-run
        // screen several checks below expect). The old installed/path mock carried no resolved field, so it only
        // looked like "Java present" and nothing ever exercised the ready path; window.__jdk overrides it.
        case "jdk_status": return window.__jdk || { portableInstalled: false, systemJava: null, systemJavaVersion: null, resolved: "none", path: null };
        case "python_status": return { systemPython: "python" };
        case "list_tags": return window.__tags || [];
        case "install_npdev_version": window.__installedTag = args.tag; window.__npdevVersion = args.tag; return null;
        case "run_setup": window.__setupRuns = (window.__setupRuns || 0) + 1; window.__setupDone = true; return { jarsSource: "download" };
        case "setup_status": return { currentVersion: window.__npdevVersion || null, jarsStaged: !!window.__setupDone, aiIndexPresent: !!window.__setupDone, jarCount: 3, libsDir: "x" };
        case "list_installed_versions": return [];
        case "current_version": return null;
        case "get_inspect_paths": return ["D:\\\\WorkSpace\\\\NPDev\\\\Build"];
        case "set_inspect_paths": return null;
        case "monitor_scan": return window.__scanEmpty ? F.scanEmpty : F.scan;
        // __probeQueue: the health the next probes report (the last one repeats) -- how a check scripts "still stopped, then up".
        case "monitor_probe": case "read_info_json": {
          if (name === "monitor_probe" && window.__probeQueue) {
            const e = window.__probeQueue.length > 1 ? window.__probeQueue.shift() : window.__probeQueue[0];
            if (e && typeof e === "object") return Object.assign({}, F.probe, e); // a whole probe answer, for the states a word cannot carry
            const h = e;
            return Object.assign({}, F.probe, { health: h, healthDetail: h === "running" ? null : "nothing is listening on 127.0.0.1:8411" });
          }
          return F.probe;
        }
        case "monitor_logs": return F.logs;
        case "engine_status": return Object.assign({}, F.engineRunning, { startedByThisWindow: false });
        case "explore_list": return F.list;
        case "explore_show": return F.runRed;
        case "explore_preflight": return F.preflight;
        case "explore_run": await new Promise((r) => setTimeout(r, 2500)); return { runId: "x", verdict: { green: true } };
        case "explore_validate": return F.validateBad;
        case "assistant_config": return { configured: false };
        case "install_jdk": throw "download failed: GROQ_API_KEY=gsk_abcdefghijklmnopqrstuvwx was rejected by the proxy";
        case "support_report": return F.support;
        case "theme_list": return F.themes.concat(window.__userThemes || []);
        case "appearance_get":
          if (sessionStorage.getItem("hang-appearance")) return new Promise(() => {});
          return window.__appearance || (window.__appearance = { theme_id: "npdev-dark", mode: "system",
            a11y: { text_scale: 1, motion: "system", focus: "auto", spacing: "normal", links: "auto", cvd: "off" } });
        case "appearance_set": window.__appearance = args.appearance; return args.appearance;
        case "theme_import": {
          const th = JSON.parse(args.jsonText);
          window.__userThemes = (window.__userThemes || []).filter((x) => x.id !== th.id).concat([Object.assign({ builtin: false }, th)]);
          window.__imported = th.id;
          return { id: th.id, name: th.name };
        }
        case "theme_catalogue_index": {
          const have = F.themes.concat(window.__userThemes || []).map((x) => x.id);
          const demo = Object.assign({}, F.catalogue.index.themes.find((x) => x.id === "winter"), { id: "tampered-demo", name: "Tampered (stub demo)", names: {} });
          return { repo: "MarceloGiazzon/npdev-themes", stub: true,
            themes: F.catalogue.index.themes.concat([demo]).map((x) => Object.assign({}, x, { installed: have.includes(x.id) })) };
        }
        case "theme_catalogue_fetch":
          if (args.id === "tampered-demo") throw 'the file for tampered-demo does not match the catalogue sha256 (expected 9b0f23349e3b, got 0123456789ab); it was NOT imported';
          return F.catalogue.files[args.id];
        case "theme_share_url": return "https://github.com/MarceloGiazzon/npdev-themes/new/main/themes?filename=" + JSON.parse(args.jsonText).id + ".json&value=x";
        case "open_url": if (window.__openFails) throw "no browser"; window.__opened = args.url; return null;
        case "open_app_signed_in": if (window.__openFails) throw "no browser"; window.__opened = args.baseUrl; window.__openedAppDir = args.appDir; return null;
        case "theme_delete": window.__userThemes = (window.__userThemes || []).filter((x) => x.id !== args.id); return { removed: true };
        case "manager_log_path": return "C:\\\\x\\\\manager.log";
        // Use a browser AI (the relay_* commands): the CAPTURED answers of the real CLI. A marker in the pasted
        // text picks which one, exactly as NPDev's own stub mode does (npdev.rs relay_ingest_stub).
        case "relay_start": window.__relayStarts = (window.__relayStarts || []).concat([args]); return F.relay.prompt;
        case "relay_ingest_text": {
          window.__relayIngests = (window.__relayIngests || []).concat([args]);
          if (window.__ingestAnswer) return window.__ingestAnswer; // a check that needs a result the captured ones do not cover
          const t = args.text || "";
          return t.includes("STUB-TRUNCATED") ? F.relay.truncated : t.includes("STUB-NEEDS-FIX") ? F.relay.needsFix
            : t.includes("STUB-REMOVAL") ? F.relay.removal : t.includes("STUB-RENAME") ? F.relay.rename : t.includes("STUB-CREATE") ? F.relay.create
            : t.includes("STUB-READY") ? F.relay.change : F.relay.parsed;
        }
        // A file the AI made, dropped on the window or picked: the stub answers by the file's NAME (a marker in it), the
        // way relay_ingest_text answers by a marker in the text -- so the same captured answers serve every route in.
        case "relay_ingest_file": {
          window.__relayFileIngests = (window.__relayFileIngests || []).concat([args]);
          const n = (args.files || []).join("|");
          return n.includes("STUB-TRUNCATED") ? F.relay.truncated : n.includes("STUB-NEEDS-FIX") ? F.relay.needsFix
            : n.includes("STUB-REMOVAL") ? F.relay.removal : n.includes("STUB-RENAME") ? F.relay.rename : n.includes("STUB-CREATE") ? F.relay.create : F.relay.parsed;
        }
        // The record of the rounds so far (the CLI's "relay status"): the captured one, or what a check puts in __statusAnswer.
        case "relay_status":
          window.__relayStatuses = (window.__relayStatuses || []).concat([args]);
          if (window.__statusFails) throw "status unavailable";
          return window.__statusAnswer || F.relay.status;
        // Home's "conversation in progress" card (F3 T3.4): the open conversations the CLI lists (none unless a check puts the
        // captured list in __relayListAnswer) and the stored text of a conversation's latest round (the captured prompt).
        case "relay_list":
          if (window.__relayListDelay) await new Promise((r) => setTimeout(r, window.__relayListDelay)); // the real CLI takes 1-3 s while the Manager starts
          if (window.__relayListFails) throw "list unavailable";
          return window.__relayListAnswer || {};
        case "relay_stored_prompt": window.__relayStoredPrompts = (window.__relayStoredPrompts || []).concat([args]); return window.__storedAnswer || F.relay.prompt;
        // Which chat AI (F3 T3.5): the CLI's list, its verdict on whether the prompt fits the AI picked (the same captured prompt
        // fits ChatGPT's limit and not Google AI Mode's), and the prompt as a file -- what the Rust side returns once it has
        // opened the folder (no path, revealed: true).
        case "relay_targets": return window.__targetsAnswer || F.relay.targets;
        case "relay_choose_target":
          window.__targetChoices = (window.__targetChoices || []).concat([args]);
          if (window.__chooseFails) throw "no verdict";
          return args.target === "google-ai-mode" ? F.relay.chosenBig : F.relay.chosen;
        // The Prompter's app context (REG-379): a check puts one answer per app folder in window.__ctxAnswers, each
        // { answer } or { error }, optionally with a delay in ms (the real command takes seconds on a running app).
        case "prompter_app_context": {
          (window.__ctxCalls = window.__ctxCalls || []).push(args.appDir);
          const spec = (window.__ctxAnswers || {})[args.appDir];
          if (!spec) return { appName: "", source: "none", context: null };
          if (spec.delay) await new Promise((r) => setTimeout(r, spec.delay));
          if (spec.error) throw spec.error;
          return spec.answer;
        }
        // The Prompter's own prompt: like the real command, a CHANGE needs an app whose saved model is on this computer
        // (window.__savedModels), and says so the real way when it is not.
        case "relay_prompt": {
          (window.__promptCalls = window.__promptCalls || []).push(args);
          if (args.intent === "change" && !(window.__savedModels || []).includes(args.appDir)) throw "could not find this app's model";
          return Object.assign({}, F.relay.prompt, { intent: args.intent });
        }
        case "relay_prompt_attachment": {
          window.__attachmentCalls = (window.__attachmentCalls || []).concat([args]);
          if (window.__attachmentAnswer) return window.__attachmentAnswer;
          const { file, ...rest } = F.relay.attachment;
          return Object.assign(rest, { revealed: true });
        }
        case "relay_pick_answer_files": window.__pickCalls = (window.__pickCalls || 0) + 1; return window.__pickAnswer || [];
        case "relay_apply": window.__relayApplies = (window.__relayApplies || []).concat([args]); return window.__applyAnswer || F.relay.apply;
        // REG-321: an answer that REMOVES data, finished through the guarded upgrade; a check puts a refusal in __removalAnswer.
        case "relay_apply_removal":
          window.__relayRemovals = (window.__relayRemovals || []).concat([args]);
          return window.__removalAnswer || { ok: true, code: args.code, round: 1, intent: "change", created: false, appDir: args.appDir, backupPath: "/x/model.before.json",
            upgrade: { ok: true, outcome: "UPGRADED", phase: "READY", baseUrl: "http://127.0.0.1:8299", openUrl: "http://127.0.0.1:8299/", backupDir: "/x/data/backups/pre-upgrade-1" } };
        case "relay_undo": window.__relayUndos = (window.__relayUndos || []).concat([args]); return window.__undoAnswer || F.relay.undo;
        // REG-354: the code a browser AI added to the picked app (the Rust side reads browser-ai-code.json) and its Remove button.
        case "relay_code_list": return { files: window.__codeFiles || [] };
        case "relay_remove_code":
          window.__codeRemovals = (window.__codeRemovals || []).concat([args]);
          window.__codeFiles = (window.__codeFiles || []).filter((f) => f.path !== args.path);
          return window.__removeCodeAnswer || { ok: true, removed: [args.path], missing: [], kept: [] };
        case "relay_abort": window.__relayAborts = (window.__relayAborts || []).concat([args]); return F.relay.abort;
        // The watchers (F3 T3.1 clipboard, T3.2 Downloads): there is no clipboard or Downloads folder here, so a check
        // plays the Rust side by firing the "relay-watch-state" and "relay-answer" listeners itself; these only record
        // who asked for what. A real start answers with the places it reads (sources), both by default.
        case "relay_watch_start": window.__watchStarts = (window.__watchStarts || []).concat([args]); return window.__watchStartAnswer || { ok: true, watching: true, code: args.code, sources: ["clipboard", "downloads"] };
        case "relay_watch_stop": window.__watchStops = (window.__watchStops || 0) + 1; return { ok: true, watching: false };
        case "relay_watch_setting_get": return window.__watchSetting !== false;
        case "relay_watch_setting_set": window.__watchSettingSets = (window.__watchSettingSets || []).concat([args]); window.__watchSetting = args.enabled; return args.enabled;
        // Ready-made parts (P3): the CLI's captured answers; a check overrides them with window.__packList / __packSearch / __packChangeAnswer.
        case "pack_list": return window.__packList || F.packs.list;
        case "pack_why": return F.packs.why;
        case "pack_search": window.__packSearches = (window.__packSearches || []).concat([args.query]); return window.__packSearch || F.packs.search;
        case "pack_change": window.__packChanges = (window.__packChanges || []).concat([args]); return window.__packChangeAnswer || F.packs.done;
        // Your own parts + Publish to the public catalog (REG-334/348/351): a check sets window.__myParts and window.__packPushAnswer.
        case "packs_workspace": return window.__myParts ? "D:\\Parts" : "";
        case "my_parts": return window.__myParts || [];
        case "pack_push": window.__packPushes = (window.__packPushes || []).concat([args]); return window.__packPushAnswer || { ok: false, problems: [] };
        // Publish online (cloud.js). The key commands record WHAT they were asked and never the key itself (only its length);
        // host_cloud_run answers from window.__cloudAnswers by action ("plan" = a dry run, "destroyConfirmed" = destroy with a name);
        // host_cloud_deploy_start only says "started": the narration and the end arrive as cloud-event, fired by the check.
        case "cloud_keys_status":
          if (window.__cloudKeysFail) throw window.__cloudKeysFail;
          return Object.assign({ render: false, neon: false, github: false }, window.__cloudKeys || {});
        case "cloud_key_save":
          (window.__cloudCalls = window.__cloudCalls || []).push({ cmd: name, provider: args.provider, keyLength: String(args.value || "").length });
          if (window.__cloudHold) await new Promise((r) => { window.__cloudRelease = r; });
          if (window.__cloudSaveError) throw window.__cloudSaveError;
          window.__cloudKeys = Object.assign({}, window.__cloudKeys, { [args.provider]: true });
          return { ok: true };
        case "cloud_key_delete":
          (window.__cloudCalls = window.__cloudCalls || []).push({ cmd: name, provider: args.provider });
          window.__cloudKeys = Object.assign({}, window.__cloudKeys, { [args.provider]: false });
          return { ok: true };
        case "host_cloud_run": {
          (window.__cloudCalls = window.__cloudCalls || []).push(Object.assign({ cmd: name }, args));
          if (window.__cloudRunThrows) throw window.__cloudRunThrows;
          const key = args.action === "destroy" && args.confirmName ? "destroyConfirmed" : args.action === "deploy" && args.dryRun ? "plan" : args.action;
          return (window.__cloudAnswers || {})[key] || { ok: false, exitCode: 1, error: { code: "MANAGER_ERROR", message: "the stub has no answer for " + key, fix: "", details: {} } };
        }
        case "host_cloud_deploy_start":
          (window.__cloudCalls = window.__cloudCalls || []).push(Object.assign({ cmd: name }, args));
          if (window.__cloudStartError) throw window.__cloudStartError;
          return { started: true };
        default: return {};
      }
    },
  },
  // The window's own events (tauri://drag-drop ...): kept so a check can fire them the way Tauri would.
  event: { listen: async (name, cb) => { (window.__listeners = window.__listeners || {})[name] = (window.__listeners[name] || []).concat([cb]); return () => {}; } },
};
`;

const server = createServer((req, res) => {
  const name = req.url === "/" ? "/index.html" : req.url.split("?")[0];
  const file = path.join(UI, name);
  if (!existsSync(file)) { res.writeHead(404); res.end("no"); return; }
  let body = readFileSync(file, "utf8");
  if (name === "/index.html") {
    body = body.replace("<script src=\"app.js\">", `<script>${SHIM}</script>\n  <script src="app.js">`);
  }
  res.writeHead(200, { "content-type": name.endsWith(".css") ? "text/css" : name.endsWith(".js") ? "text/javascript" : "text/html" });
  res.end(body);
});

await new Promise((r) => server.listen(4599, "127.0.0.1", r));

const browser = await chromium.launch();
// A fixed locale: the Manager picks its language from the browser, and the check must not depend on the machine it runs on.
const page = await browser.newPage({ viewport: { width: 1400, height: 1000 }, locale: "en-US" });

const consoleErrors = [];
// A browser-level "connection refused" is the Manager probing a stub app's localhost port that nothing listens on;
// it is not a script error, so it is not counted.
page.on("console", (m) => m.type() === "error" && !/net::ERR_CONNECTION_REFUSED/.test(m.text()) && consoleErrors.push(m.text()));
page.on("pageerror", (e) => consoleErrors.push("pageerror: " + e.message));
if (process.env.NPDEV_RENDER_DEBUG) { page.on("console", (m) => console.log("[page]", m.type(), m.text())); page.on("pageerror", (e) => console.log("[pageerror]", e.message)); }

await page.addInitScript({
  content: `window.__FIXTURES__ = ${JSON.stringify({
    scan: fixture("monitor-scan-mixed.json"),
    probe: fixture("monitor-probe.json"),
    logs: fixture("monitor-logs.json"),
    engineRunning: fixture("monitor-engine-running.json"),
    list: fixture("explore-list.json"),
    runRed: fixture("explore-run-red.json"),
    preflight: fixture("explore-preflight.json"),
    validateBad: fixture("explore-validate-bad.json"),
    doctor: fixture("doctor-all-green.json"),
    doctors: Object.fromEntries(["doctor-all-green", "doctor-missing-java", "doctor-wrong-java", "doctor-no-jars", "doctor-acceptable-newer-java"]
      .map((n) => [n, fixture(n + ".json")])),
    scanEmpty: fixture("monitor-scan-empty.json"),
    jobs: fixture("jobs-list.json"),
    providers: fixture("ai-providers.json"),
    aiProviders: fixture("ai-providers.json"), aiModels: fixture("ai-models.json"), aiPresets: fixture("ai-presets.json"),
    aiBindings: fixture("ai-bindings.json"), aiUsage: fixture("ai-usage.json"), aiSpend: fixture("ai-spend.json"),
    usersReport: fixture("ai-users-report.json"),
    support: fixture("support-install-failed.json"),
    relay: {
      prompt: fixture("relay-prompt.json"), parsed: fixture("relay-ingest-parsed.json"), truncated: fixture("relay-ingest-truncated.json"),
      needsFix: fixture("relay-ingest-needs-fix.json"), create: fixture("relay-ingest-ready-create.json"),
      change: fixture("relay-ingest-ready-change.json"), removal: fixture("relay-ingest-ready-removal.json"), rename: fixture("relay-ingest-ready-rename.json"),
      apply: fixture("relay-apply.json"), undo: fixture("relay-undo.json"), abort: fixture("relay-abort.json"),
      status: fixture("relay-status.json"), list: fixture("relay-list.json"),
      targets: fixture("relay-targets.json"), chosen: fixture("relay-target-chosen.json"),
      chosenBig: fixture("relay-target-chosen-big.json"), attachment: fixture("relay-attachment.json"),
    },
    packs: { list: fixture("pack-list.json"), why: fixture("pack-why.json"), search: fixture("pack-search.json"),
      done: fixture("pack-change-done.json"), notInCatalog: fixture("pack-change-not-in-catalog.json"), invalid: fixture("pack-change-invalid.json") },
    dbProvision: fixture("db-provision.json"),
    cloud: { status: fixture("host-cloud-status.json"), plan: fixture("host-cloud-plan.json"), done: fixture("host-cloud-done.json"),
      needsOwner: fixture("host-cloud-error-needs-owner.json"), destroyName: fixture("host-cloud-destroy-name.json") },
    catalogue: (() => {
      const dir = path.join(REPO, "NPDevManager", "fixtures", "theme-catalogue");
      const index = JSON.parse(readFileSync(path.join(dir, "index.json"), "utf8"));
      return { index, files: Object.fromEntries(index.themes.map((t) => [t.id, readFileSync(path.join(dir, t.id + ".json"), "utf8")])) };
    })(),
    themes: BUILTIN_ORDER.map((id) => Object.assign({ builtin: true }, JSON.parse(readFileSync(path.join(REPO, "NPDevContract", "themes", id + ".json"), "utf8")))),
  })};`,
});

await page.goto("http://127.0.0.1:4599/");
await page.waitForTimeout(500);
// The stub machine is "all green", so Set up has already disappeared (NAV-4). Most checks below drive the
// Set up place, so start them as a fresh profile would: not ready. The NAV-4 block restores the real flow.
await page.evaluate(() => document.dispatchEvent(new CustomEvent("npdev:doctor-result", { detail: { ready: false } })));
await page.waitForTimeout(200);

const results = [];
const check = (name, ok, detail) => { results.push({ name, ok, detail }); };

// ---- Accessibility measurement (ACC-4) ---------------------------------------------------------
// The vendored axe-core build the golden browser routines use (NPDevSamples/scripts/browser/vendor/axe-core)
// is injected on the Manager's key screens and the per-impact violation NODE counts are compared with the
// floor in scripts/policy/manager-a11y-baseline.json. Same ratchet shape as scripts/policy/a11y-baseline.json:
// the floor may only FALL; a higher count fails; NPDEV_A11Y_WRITE=1 records a lower (or first) measurement.
const AXE_SRC = readFileSync(path.join(REPO, "NPDevSamples", "scripts", "browser", "vendor", "axe-core", "axe.min.js"), "utf8");
const A11Y_BASELINE_PATH = path.join(REPO, "scripts", "policy", "manager-a11y-baseline.json");
const a11yBaseline = existsSync(A11Y_BASELINE_PATH)
  ? JSON.parse(readFileSync(A11Y_BASELINE_PATH, "utf8"))
  : { schema: "npdev-manager-a11y-baseline.v1", screens: {} };
const a11yMeasured = {};
async function axeScan(screenId) {
  await page.waitForTimeout(350); // let transitions (toasts, panels) settle: axe would measure a half-faded element
  if (!(await page.evaluate(() => typeof window.axe !== "undefined"))) await page.addScriptTag({ content: AXE_SRC });
  const out = await page.evaluate(async () => {
    const r = await window.axe.run(document, { runOnly: { type: "tag", values: ["wcag2a", "wcag2aa", "wcag21aa", "best-practice"] } });
    const counts = { critical: 0, serious: 0, moderate: 0, minor: 0 };
    const rules = {};
    const targets = {};
    for (const v of r.violations) {
      counts[v.impact] = (counts[v.impact] || 0) + v.nodes.length;
      rules[v.id] = (rules[v.id] || 0) + v.nodes.length;
      targets[v.id] = v.nodes.slice(0, 4).map((n) => n.target.join(" ") + " :: " + (n.any[0] && n.any[0].message || n.failureSummary || "").slice(0, 160));
    }
    return { counts, rules, targets };
  });
  a11yMeasured[screenId] = out;
  return out;
}

// ---- Navigation (NAV-1): four places from navigation.json, the language follows the picker ------
const places = await page.$$eval(".tabs .place", (e) => e.map((b) => b.dataset.place));
check("the main bar renders Home and the four places", places.join(",") === "home,setup,apps,activity,settings", places.join(","));
const startPlace = await page.$eval(".tabs .place.active", (b) => b.dataset.place).catch(() => null);
check("the Manager opens on Home", startPlace === "home", `${startPlace}`);
// ---- Home (NAV-2): each doctor scenario, and the other decisions, show the right card ----------------------
const homeCard = async (setup) => {
  await page.evaluate(setup);
  await page.evaluate(async () => { NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
  await page.waitForFunction(() => document.querySelector("#home-root .home-card"), null, { timeout: 3000 });
  return page.evaluate(() => ({ when: document.querySelector(".home-card").dataset.when, title: document.querySelector(".home-title").textContent,
    button: document.querySelector(".home-action")?.textContent, strip: document.querySelector(".home-strip").textContent }));
};
let card = await homeCard(() => { window.__scenario = "doctor-all-green"; window.__scanEmpty = false; window.__lastFailed = null; });
check("healthy computer with a running app: Home offers to open it", card.when === "appRunning" && /npdev-canary is running at http:\/\/localhost:8411/.test(card.title) && card.button === "Open it", JSON.stringify(card));
check("the status strip summarises the whole picture", /Computer ready/.test(card.strip) && /5 apps/.test(card.strip) && /1 running/.test(card.strip) && /last problem: none/.test(card.strip), card.strip);
for (const scenario of ["doctor-missing-java", "doctor-wrong-java", "doctor-no-jars"]) {
  await page.evaluate((sc) => { window.__scenario = sc; window.__scanEmpty = false; window.__lastFailed = null; }, scenario);
  await page.evaluate(async () => { NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
  await page.waitForTimeout(150);
  const c = await page.evaluate(() => ({ when: document.querySelector(".home-card").dataset.when, title: document.querySelector(".home-title").textContent, button: document.querySelector(".home-action").textContent }));
  check(`scenario ${scenario}: Home says what is missing and offers to install it`, c.when === "doctorHasFailures" && /things are missing/.test(c.title) && c.button === "Install them", JSON.stringify(c));
}
await page.evaluate(() => { window.__scenario = "doctor-acceptable-newer-java"; });
await page.evaluate(async () => { NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
check("scenario doctor-acceptable-newer-java is not a failure", (await page.$eval(".home-card", (c) => c.dataset.when)) === "appRunning", "");
await page.evaluate(() => { window.__scenario = "doctor-all-green"; window.__scanEmpty = true; });
await page.evaluate(async () => { NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
const noApps = await page.evaluate(() => ({ when: document.querySelector(".home-card").dataset.when, button: document.querySelector(".home-action").textContent }));
check("no apps yet: Home offers to create the first one", noApps.when === "noApps" && noApps.button === "Create an app", JSON.stringify(noApps));
await page.click(".home-action");
await page.waitForTimeout(200);
check("that button opens the Apps screen with the name field focused",
  (await page.evaluate(() => window.__npdevCurrentScreen)) === "apps" && (await page.evaluate(() => document.activeElement && document.activeElement.id)) === "new-app-name", "");
await page.evaluate(() => { window.__scanEmpty = false; window.__lastFailed = { operation: "install-java", intent: "install Java (JDK 17), the runtime generated apps run on", endedAt: "2026-11-03T10:00:00Z" }; });
await page.evaluate(async () => { NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
const failedCard = await page.evaluate(() => ({ when: document.querySelector(".home-card").dataset.when, title: document.querySelector(".home-title").textContent, button: document.querySelector(".home-action").textContent }));
check("a failed operation: Home names it and offers the help dialog", failedCard.when === "lastOperationFailed" && /install Java/.test(failedCard.title) && failedCard.button === "Get help with this error", JSON.stringify(failedCard));
await page.click(".home-action");
await page.waitForFunction(() => document.getElementById("support-dialog")?.open, null, { timeout: 3000 });
check("...and that button opens the support dialog", true, "");
await page.keyboard.press("Escape");
await page.evaluate(() => { window.__lastFailed = null; window.__doctorBroken = true; });
await page.evaluate(async () => { NPDevHome.reset(true); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
check("a computer that was never checked: Home asks to check it", (await page.$eval(".home-card", (c) => c.dataset.when)) === "doctorNeverRun", "");
await page.evaluate(() => { window.__doctorBroken = false; window.__npdevDoctorRan([]); });
await page.selectOption("#lang-picker", "pt");
await page.evaluate(async () => { NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
check("Home speaks Portuguese when asked", /está rodando/.test(await page.textContent(".home-title")) && (await page.textContent(".home-action")) === "Abrir", await page.textContent(".home-title"));
await page.screenshot({ path: path.join(OUT, "home-pt.png"), fullPage: true });
await page.selectOption("#lang-picker", "en");
await page.evaluate(async () => { NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
await page.screenshot({ path: path.join(OUT, "home.png"), fullPage: true });
// ---- Home (HOME-1): tiles, your apps, recent activity, shortcuts ---------------------------------------------
const homeView = await page.evaluate(() => ({
  tiles: [...document.querySelectorAll(".home-tile")].map((x) => [x.dataset.tile, x.dataset.tone, x.querySelector(".home-tile-value").textContent, x.textContent]),
  apps: [...document.querySelectorAll(".home-app")].map((x) => [x.dataset.state, x.querySelector(".home-app-name").textContent]),
  ops: [...document.querySelectorAll(".home-op")].map((x) => x.dataset.state),
  shortcuts: document.querySelectorAll(".home-shortcut").length,
}));
check("Home draws four status tiles: computer ready, 5 apps, 1 running, AI keys known",
  JSON.stringify(homeView.tiles.map((x) => x[0])) === '["computer","apps","running","ai"]' && homeView.tiles[0][1] === "positive" && homeView.tiles[1][2] === "5" && homeView.tiles[2][2] === "1"
  && /2 ready/.test(homeView.tiles[3][2]), JSON.stringify(homeView.tiles));
check("Home: one app with a problem reads in the singular", /1 needs attention/.test(homeView.tiles[2][3]), homeView.tiles[2][3]);
check("Your apps lists every app, the running one first, and tells duplicate names apart by folder",
  homeView.apps.length === 5 && homeView.apps[0][0] === "running" && homeView.apps.some(([st, name]) => st === "problem" && /npdev-canary · /.test(name)), JSON.stringify(homeView.apps));
check("Recent activity shows what this window did, with the failure marked", JSON.stringify(homeView.ops) === '["failed"]', JSON.stringify(homeView.ops));
check("Home offers six shortcuts", homeView.shortcuts === 6, String(homeView.shortcuts));
await page.evaluate(() => [...document.querySelectorAll(".home-app")].find((r) => r.dataset.state === "stopped" && !r.querySelector("button").disabled).querySelector("button").click());
await page.waitForTimeout(150);
check("Start on a built, stopped app starts THAT app and shows it as starting",
  /engine-proof/.test(await page.evaluate(() => window.__started || "")) && (await page.$$eval('.home-pill[data-state="starting"]', (x) => x.length)) === 1, await page.evaluate(() => window.__started || "none"));
check("Start is disabled for an app that was never built", await page.evaluate(() =>
  [...document.querySelectorAll(".home-app")].filter((r) => /wordlab|auxscreen/.test(r.textContent)).every((r) => r.querySelector(".home-app-actions button").disabled)), "");
await page.click('.home-tile[data-tile="ai"]');
await page.waitForTimeout(150);
check("the AI tile opens AI providers", (await page.evaluate(() => window.__npdevCurrentScreen)) === "providers", "");
await page.evaluate(async () => { window.__providersBroken = true; NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
check("an AI tile that could not ask says so instead of claiming zero", (await page.$eval('.home-tile[data-tile="ai"]', (x) => x.dataset.tone)) === "muted", "");
await page.evaluate(async () => { window.__providersBroken = false; window.__scanEmpty = true; NPDevHome.reset(); await NPDevHome.refresh(); });
check("with no apps, Your apps offers to create one", (await page.$$eval(".home-empty button.primary", (x) => x.length)) === 1, "");
await page.screenshot({ path: path.join(OUT, "home-empty.png"), fullPage: true });
await page.setViewportSize({ width: 760, height: 1000 });
await page.evaluate(async () => { window.__scanEmpty = false; NPDevHome.reset(); await NPDevHome.refresh(); });
check("Home has no horizontal scroll in a narrow window", await page.evaluate(() => document.querySelector("main").scrollWidth <= document.querySelector("main").clientWidth + 1), "");
await page.screenshot({ path: path.join(OUT, "home-narrow.png"), fullPage: true });
await page.setViewportSize({ width: 1400, height: 1000 });

// ---- Home (browser-AI relay F3 T3.4): a conversation left open comes back as a card, and Continue puts the person -------
// where they were. The CLI keeps the conversation (relay_list / relay_status / relay_stored_prompt, all captured answers);
// what this asserts is that Home draws the card from the list, hands the code to the screen, and the screen lands on the
// step the conversation is really at -- without composing anything new.
{
  const shown = (sel) => page.$eval(sel, (e) => !e.hidden && e.offsetParent !== null).catch(() => false);
  const text = (sel) => page.$eval(sel, (e) => e.textContent.trim()).catch(() => null);
  const homeAgain = () => page.evaluate(async () => { NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
  const cardNow = () => page.evaluate(() => ({ when: document.querySelector(".home-card").dataset.when, title: document.querySelector(".home-title").textContent,
    detail: document.querySelector(".home-detail")?.textContent, button: document.querySelector(".home-action")?.textContent }));
  const steps = () => page.evaluate(() => [1, 2, 3, 4, 5].map((n) => document.getElementById("browserai-step-" + n).dataset.state).join(","));
  // "Now" is the real clock: the captured list is from the day it was captured, and a conversation untouched for two weeks is not offered.
  const listWith = (patch) => page.evaluate((p) => { const l = structuredClone(window.__FIXTURES__.relay.list); Object.assign(l.sessions[0], { updatedAt: new Date().toISOString() }, p); window.__relayListAnswer = l; }, patch);
  const statusWith = (sessionPatch, last) => page.evaluate(([p, lr]) => {
    const st = structuredClone(window.__FIXTURES__.relay.status); Object.assign(st.session, p);
    st.lastResult = lr ? structuredClone(window.__FIXTURES__.relay[lr]) : null; window.__statusAnswer = st; }, [sessionPatch, last]);
  const leave = async () => { await page.evaluate(() => document.getElementById("browserai-else").click()); await page.waitForTimeout(150); };
  const continueHome = async (target) => {
    await homeAgain();
    await page.click(".home-action");
    await page.waitForFunction((t) => document.getElementById(t) && document.getElementById(t).dataset.state === "current", target, { timeout: 4000 }).catch(() => {});
    await page.waitForTimeout(100);
  };
  await page.evaluate(() => {
    window.__clip = null;
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText: async (t) => { window.__clip = t; } } });
    window.__relayStarts = []; window.__relayStoredPrompts = []; window.__relayIngests = []; window.__watchStarts = []; window.__relayStatuses = [];
    window.__statusAnswer = null; window.__statusFails = false; window.__relayListFails = false;
  });

  await page.evaluate(() => { window.__relayListFails = true; });
  await homeAgain();
  check("Home: a conversation list the CLI could not give means no card, never a broken Home", (await cardNow()).when === "appRunning", JSON.stringify(await cardNow()));
  await page.evaluate(() => { window.__relayListFails = false; window.__relayListAnswer = { ok: true, sessions: [] }; });
  await homeAgain();
  check("Home: no open conversation, no card", (await cardNow()).when === "appRunning", JSON.stringify(await cardNow()));
  await listWith({});
  await homeAgain();
  const resumeCard = await cardNow();
  check("Home: an open conversation is the next step, and Continue is its one button",
    resumeCard.when === "browserAiOpen" && resumeCard.title === "You have a conversation with an AI in progress" && resumeCard.button === "Continue" &&
    resumeCard.detail === "Started with: customers and their orders. Continue from where you left off; nothing is lost." &&
    (await page.$$eval(".home-card .home-card-actions button", (b) => b.length)) === 1, JSON.stringify(resumeCard));
  await page.screenshot({ path: path.join(OUT, "home-resume.png"), fullPage: true });
  // The CLI is slow to answer while the Manager starts (1-3 s on the real window): Home draws first and the card follows.
  await page.evaluate(() => { window.__relayListDelay = 1500; });
  await page.evaluate(() => { NPDevHome.reset(); window.__npdevShowScreen("home"); NPDevHome.refresh(); });
  await page.waitForFunction(() => document.querySelector("#home-root .home-card"), null, { timeout: 3000 });
  check("Home: a slow conversation list does not hold Home back -- the usual card is drawn first", (await cardNow()).when === "appRunning", JSON.stringify(await cardNow()));
  await page.waitForFunction(() => document.querySelector(".home-card")?.dataset.when === "browserAiOpen", null, { timeout: 4000 }).catch(() => {});
  check("Home: ...and the conversation card takes its place when the list arrives", (await cardNow()).when === "browserAiOpen" && (await cardNow()).button === "Continue", JSON.stringify(await cardNow()));
  await page.evaluate(() => { window.__relayListDelay = 0; });
  await listWith({ ask: "paint $& the $1 wall" });
  await homeAgain();
  check("Home: the person's own words reach the card as text, not as a replacement pattern", /Started with: paint \$& the \$1 wall\./.test((await cardNow()).detail || ""), (await cardNow()).detail);
  await listWith({ ask: "x".repeat(200) });
  await homeAgain();
  const longDetail = (await cardNow()).detail || "";
  check("Home: a long request is cut to 80 characters with an ellipsis", longDetail.includes("x".repeat(79) + "…") && !longDetail.includes("x".repeat(80)), longDetail);
  await listWith({ ask: "" });
  await homeAgain();
  check("Home: with no request (a fix) the card names the app or the new name instead", /Started with: TrialOrders\./.test((await cardNow()).detail || ""), (await cardNow()).detail);
  await listWith({ updatedAt: new Date(Date.now() - 13 * 86400000).toISOString() });
  await homeAgain();
  check("Home: a conversation untouched for 13 days is still offered", (await cardNow()).when === "browserAiOpen", JSON.stringify(await cardNow()));
  await listWith({ updatedAt: new Date(Date.now() - 15 * 86400000).toISOString() });
  await homeAgain();
  check("Home: a conversation untouched for 15 days no longer takes the next-step card (it would hide every other one for good)", (await cardNow()).when === "appRunning", JSON.stringify(await cardNow()));
  await listWith({});
  await page.selectOption("#lang-picker", "pt");
  await homeAgain();
  const resumePt = await cardNow();
  check("Home: the card speaks Portuguese when asked",
    resumePt.title === "Você tem uma conversa com uma IA em andamento" && resumePt.button === "Continuar" && /^Começou com: customers and their orders\./.test(resumePt.detail), JSON.stringify(resumePt));
  await page.selectOption("#lang-picker", "en");

  // Continue, a conversation whose text was never answered: step 2, the stored text to copy again.
  await continueHome("browserai-step-2");
  check("Continue: opens Use a browser AI on the conversation's own step 2, with no new conversation composed",
    (await page.evaluate(() => window.__npdevCurrentScreen)) === "browserai" && (await steps()) === "done,current,todo,todo,todo" && (await page.evaluate(() => window.__relayStarts.length)) === 0, await steps());
  check("Continue: the stored text of the latest round was asked for by its code",
    JSON.stringify(await page.evaluate(() => window.__relayStoredPrompts)) === JSON.stringify([{ code: "ZWW4", round: null }]) &&
    (await page.evaluate(() => window.__relayStatuses.every((s) => s.code === "ZWW4") && window.__relayStatuses.length >= 1)), JSON.stringify(await page.evaluate(() => window.__relayStoredPrompts)));
  check("Continue: step 1 shows the request and the new app's name again, and the text is the stored one",
    (await page.$eval("#browserai-ask", (e) => e.value)) === "customers and their orders" && (await page.$eval("#browserai-newname", (e) => e.value)) === "TrialOrders" &&
    (await page.$eval("#browserai-intent-create", (e) => e.checked)) && (await page.$eval("#browserai-prompt-text", (e) => e.textContent)).startsWith("NPDEV-PROMPT ZWW4-1"), "");
  check("Continue: step 2 is not watching for an answer yet", (await page.evaluate(() => window.__watchStarts.length)) === 0, "");
  await page.click("#browserai-copy");
  await page.waitForTimeout(250);
  check("Continue: Copy puts the stored text on the clipboard, byte for byte, and step 3 starts watching this conversation",
    (await page.evaluate(() => window.__clip === window.__FIXTURES__.relay.prompt.prompt)) && (await steps()) === "done,done,current,todo,todo" &&
    JSON.stringify(await page.evaluate(() => window.__watchStarts)) === JSON.stringify([{ code: "ZWW4" }]), await steps());
  await page.fill("#browserai-paste", "STUB-TRUNCATED pasted");
  await page.click("#browserai-check");
  await page.waitForTimeout(250);
  check("Continue: an answer pasted into the picked-up conversation is checked under its code",
    await page.evaluate(() => { const i = window.__relayIngests.at(-1); return !!i && i.code === "ZWW4" && i.source === "paste"; }), "");
  const askedBefore = await page.evaluate(() => window.__relayStoredPrompts.length);
  await homeAgain();
  await page.click(".home-action");
  await page.waitForTimeout(300);
  check("Continue: coming back to the conversation the window is already in changes nothing and asks the CLI for nothing",
    (await page.evaluate(() => window.__relayStoredPrompts.length)) === askedBefore && (await page.evaluate(() => window.__npdevCurrentScreen)) === "browserai" && (await steps()) === "done,done,current,todo,todo", await steps());
  await leave();
  check("Home: giving the conversation up takes its card away at once, before any re-read of the list",
    (await page.evaluate(() => document.querySelector("#home-root .home-card")?.dataset.when)) === "appRunning", await page.evaluate(() => document.querySelector("#home-root .home-card")?.dataset.when));

  // An answer that was READY and never applied: the preview, ready to apply.
  await statusWith({ state: "ready-to-apply", rounds: [{ round: 1, promptKind: "round1", outcome: "READY" }], round: 1 }, "create");
  await continueHome("browserai-step-4");
  const readyPreview = await page.evaluate(() => window.__FIXTURES__.relay.create.preview);
  check("Continue: a READY answer not applied yet lands on its preview, drawn from the CLI's own sentences",
    (await steps()) === "done,done,done,current,todo" && (await shown("#browserai-apply")) &&
    (await page.$$eval("#browserai-preview li", (l) => l.length)) >= readyPreview.sentences.length, await steps());
  await leave();

  // An answer that was not ready, the follow-up message already waiting: step 3 with the sentence and button it had.
  await statusWith({ state: "waiting-answer", round: 2, rounds: [{ round: 1, promptKind: "round1", outcome: "TRUNCATED" }, { round: 2, promptKind: "same-chat" }] }, "truncated");
  await page.evaluate(() => { window.__watchStarts = []; });
  await continueHome("browserai-step-3");
  check("Continue: an answer that was not ready lands on step 3 with the same sentence and the message to copy",
    (await steps()) === "done,done,current,todo,todo" && (await text("#browserai-outcome")) === "The answer was cut off. Copy this message so the AI sends it complete." &&
    (await shown("#browserai-outcome-button")) && (await page.$eval("#browserai-outcome-button", (b) => b.dataset.copy === window.__FIXTURES__.relay.truncated.next.prompt)), String(await text("#browserai-outcome")));
  check("Continue: the rounds so far are listed, the second one waiting for its answer",
    await (async () => {
      const r = await page.$$eval("#browserai-rounds li", (l) => l.map((x) => x.textContent.replace(/\s+/g, " ").trim()));
      return r.length === 2 && /Round 1.*cut off/.test(r[0]) && /Round 2.*waiting for the answer/.test(r[1]);
    })() &&
    JSON.stringify(await page.evaluate(() => window.__watchStarts)) === JSON.stringify([{ code: "ZWW4" }]), JSON.stringify(await page.$$eval("#browserai-rounds li", (l) => l.map((x) => x.textContent))));
  await leave();

  // A change to an app this window's list does not show: it stays a change, with that app chosen.
  await statusWith({ intent: "change", appDir: "D:\\Elsewhere\\Unlisted-App", newAppName: null }, null);
  await continueHome("browserai-step-2");
  check("Continue: a change to an app that is not in the list stays a change, with that app picked",
    (await page.$eval("#browserai-intent-change", (e) => e.checked)) && !(await page.$eval("#browserai-intent-change", (e) => e.disabled)) &&
    (await page.$eval("#browserai-app", (e) => e.value)) === "D:\\Elsewhere\\Unlisted-App" && (await page.$eval("#browserai-app", (e) => e.selectedOptions[0].textContent)) === "Unlisted-App" &&
    !(await shown("#browserai-newname")), "");
  await leave();

  // A conversation that cannot be opened: one sentence, no half-open screen, nothing stuck.
  await page.evaluate(() => { window.__statusAnswer = null; window.__statusFails = true; });
  await continueHome("browserai-step-1");
  check("Continue: a conversation that cannot be read says so and leaves the first step open",
    (await text("#browserai-step1-note")) === "That conversation could not be opened. You can start a new one." && (await steps()) === "current,todo,todo,todo,todo" &&
    !(await page.$eval("#browserai-continue", (b) => b.disabled)), String(await text("#browserai-step1-note")));
  await page.evaluate(() => { window.__statusFails = false; });
  await statusWith({ state: "done" }, null);
  await continueHome("browserai-step-1");
  check("Continue: a conversation that was finished meanwhile is not reopened",
    (await text("#browserai-step1-note")) === "That conversation could not be opened. You can start a new one." && (await steps()) === "current,todo,todo,todo,todo", String(await text("#browserai-step1-note")));

  await page.evaluate(() => { window.__relayListAnswer = null; window.__statusAnswer = null; window.__statusFails = false; window.__relayListFails = false; });
  // A place opens on the screen last used in it: leave "Apps" on its own list, as the sections after this expect.
  await page.evaluate(() => window.__npdevShowScreen("apps"));
  await homeAgain();
}

// ---- Use a browser AI, step 2 (F3 T3.5): which AI, and a text too long to paste goes as a file -------------------------
// The buttons come from the CLI's list (captured), opening one opens ITS address, and whether the text fits is the CLI's
// verdict (the same captured prompt fits ChatGPT's limit and not Google AI Mode's). The page decides none of it.
{
  const shown = (sel) => page.$eval(sel, (e) => !e.hidden && e.offsetParent !== null).catch(() => false);
  const text = (sel) => page.$eval(sel, (e) => e.textContent.trim()).catch(() => null);
  const steps = () => page.evaluate(() => [1, 2, 3, 4, 5].map((n) => document.getElementById("browserai-step-" + n).dataset.state).join(","));
  const current = (n) => page.waitForFunction((k) => document.getElementById("browserai-step-" + k)?.dataset.state === "current", n, { timeout: 4000 }).catch(() => {});
  const start = async () => {
    await page.evaluate(() => { window.__relayStarts = []; return window.__npdevShowScreen("browserai"); });
    await page.waitForTimeout(300);
    await page.evaluate(() => { const p = document.getElementById("browserai-app"); p.value = ""; p.dispatchEvent(new Event("change", { bubbles: true })); });
    await page.fill("#browserai-ask", "a tiny reading list");
    await page.fill("#browserai-newname", "ReadingList");
    await page.click("#browserai-continue");
    await current(2);
  };
  const leave = async () => { await page.evaluate(() => document.getElementById("browserai-else").click()); await page.waitForTimeout(200); };
  const pick = async (id) => { await page.click("#browserai-open-" + id); await page.waitForTimeout(200); };
  const noteOf = (id) => page.$eval(id, (e) => ({ text: e.textContent.trim(), bad: e.classList.contains("bad") })).catch(() => null);
  await page.evaluate(() => {
    window.__clip = null; window.__opened = null; window.__targetChoices = []; window.__attachmentCalls = []; window.__watchStarts = [];
    window.__statusAnswer = null; window.__statusFails = false; window.__openFails = false; window.__chooseFails = false; window.__attachmentAnswer = null;
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText: async (t) => { window.__clip = t; } } });
  });
  await start();
  const buttons = await page.$$eval("#browserai-targets-row button", (b) => b.map((x) => [x.id, x.textContent]));
  check("browser AI: step 2 offers one button per AI the CLI lists, named from its list",
    buttons.length === 8 && buttons[0][0] === "browserai-open-chatgpt" && buttons.some(([id, t]) => id === "browserai-open-google-ai-mode" && t === "Google AI Mode") && buttons.at(-1)[1] === "Another AI", JSON.stringify(buttons));
  check("browser AI: before any AI is picked nothing is marked and no file is offered",
    (await page.$$eval('#browserai-targets-row [aria-current="true"]', (b) => b.length)) === 0 && !(await shown("#browserai-big")), "");
  await pick("chatgpt");
  check("browser AI: ChatGPT opens its own address, the CLI remembers the choice, and a text that fits is not offered as a file",
    (await page.evaluate(() => window.__opened)) === "https://chatgpt.com/" &&
    JSON.stringify(await page.evaluate(() => window.__targetChoices)) === JSON.stringify([{ code: "ZWW4", target: "chatgpt" }]) &&
    !(await shown("#browserai-big")) && (await page.$eval("#browserai-open-chatgpt", (b) => b.getAttribute("aria-current"))) === "true" &&
    (await text("#browserai-open-chatgpt")) === "✓ ChatGPT", String(await page.evaluate(() => window.__opened)));
  check("browser AI: opening an AI says what to do next, in one sentence",
    (await text("#browserai-target-note")) === "Your AI is opening in your browser. Press COPY here, start a new conversation there and paste the text.", String(await text("#browserai-target-note")));
  await pick("google-ai-mode");
  check("browser AI: Google AI Mode is its own address, and the same text is too long for it, so a file is offered",
    (await page.evaluate(() => window.__opened)) === "https://www.google.com/search?udm=50" && (await shown("#browserai-big")) && (await shown("#browserai-save-file")) &&
    (await text("#browserai-save-file")) === "Save as a file to attach" &&
    (await page.$eval("#browserai-open-chatgpt", (b) => b.getAttribute("aria-current"))) === null &&
    (await page.$eval("#browserai-open-google-ai-mode", (b) => b.getAttribute("aria-current"))) === "true", "");
  await pick("chatgpt");
  check("browser AI: going back to an AI that fits takes the file offer away", !(await shown("#browserai-big")), "");
  await page.evaluate(() => { window.__opened = null; });
  await pick("generic");
  check("browser AI: 'Another AI' has no address: nothing opens and the person is told what to do",
    (await page.evaluate(() => window.__opened)) === null && (await text("#browserai-target-note")) === "Open your AI's website yourself, start a new conversation and paste the text there." &&
    (await page.evaluate(() => window.__targetChoices.at(-1).target)) === "generic", String(await text("#browserai-target-note")));
  await page.evaluate(() => { window.__openFails = true; });
  await pick("gemini");
  const openFailed = await noteOf("#browserai-target-note");
  await page.evaluate(() => { window.__openFails = false; });
  check("browser AI: a browser that cannot be opened is said in a sentence", openFailed && openFailed.bad && openFailed.text === "NPDev could not open your browser. Open your AI's website yourself.", JSON.stringify(openFailed));
  await page.evaluate(() => { window.__chooseFails = true; });
  await pick("claude");
  await page.evaluate(() => { window.__chooseFails = false; });
  check("browser AI: no verdict from the CLI means no file offer and no error -- the paste still works", !(await shown("#browserai-big")) && (await steps()) === "done,current,todo,todo,todo", await steps());
  await page.selectOption("#lang-picker", "pt");
  await page.waitForTimeout(200);
  await pick("google-ai-mode");
  const ptNames = await page.$$eval("#browserai-targets-row button", (b) => b.map((x) => x.textContent.replace("✓ ", "")));
  check("browser AI: the buttons and the offer speak Portuguese when asked, with each AI's own name",
    ptNames.includes("Google Modo IA") && ptNames.at(-1) === "Outra IA" && (await text("#browserai-targets-label")) === "Abra a sua IA no navegador:" &&
    (await text("#browserai-save-file")) === "Salvar como arquivo para anexar" && /^Este texto é longo/.test(await text("#browserai-big-text")), JSON.stringify(ptNames));
  await page.selectOption("#lang-picker", "en");
  await page.waitForTimeout(200);
  const targetsAxe = await axeScan("browserai-step2-targets");
  delete a11yMeasured["browserai-step2-targets"];
  const targetsBad = Object.values(targetsAxe.counts).reduce((a, b) => a + b, 0);
  check("browser AI: step 2 with its AI buttons and the file offer has no accessibility violations", targetsBad === 0, JSON.stringify(targetsAxe.targets).slice(0, 400));
  await page.screenshot({ path: path.join(OUT, "browserai-targets.png"), fullPage: true });

  // Save as a file: the CLI writes it, the folder opens (no path shown), the short line to write beside it is on the
  // clipboard, and step 3 starts watching -- the file replaces COPY.
  await page.click("#browserai-save-file");
  await page.waitForTimeout(300);
  check("browser AI: Save as a file asks the CLI for this conversation's file once and puts the one short line on the clipboard",
    JSON.stringify(await page.evaluate(() => window.__attachmentCalls)) === JSON.stringify([{ code: "ZWW4" }]) &&
    (await page.evaluate(() => window.__clip === window.__FIXTURES__.relay.attachment.chatMessage)), String(await page.evaluate(() => window.__clip)));
  check("browser AI: ...tells the person what to do with the file and shows no path",
    (await text("#browserai-save-note")) === "The file is in the folder that just opened. Drag it into the chat, paste the short message that is now on your clipboard, and send." &&
    !(await shown("#browserai-save-details")) && !/fixture|ai-relay|\.txt/.test(await page.evaluate(() => document.getElementById("browserai-body-2").textContent)), String(await text("#browserai-save-note")));
  check("browser AI: ...goes on to step 3 (watching this conversation) and keeps step 2 open to read",
    (await steps()) === "done,done,current,todo,todo" && (await shown("#browserai-save-note")) &&
    JSON.stringify(await page.evaluate(() => window.__watchStarts)) === JSON.stringify([{ code: "ZWW4" }]), await steps());
  check("browser AI: ...and announces it", (await text("#browserai-announce")).startsWith("The file is in the folder that just opened."), String(await text("#browserai-announce")));
  await leave();

  // The folder could not be opened: the file's place goes under See details, the sentence says something is left to do.
  await start();
  await pick("google-ai-mode");
  await page.evaluate(() => { window.__attachmentAnswer = { ok: true, code: "ZWW4", round: 1, bytes: 31294, file: "C:/fixture/ai-relay/ZWW4/round-1/npdev-prompt-ZWW4-1.txt", chatMessage: window.__FIXTURES__.relay.attachment.chatMessage, revealed: false }; });
  await page.click("#browserai-save-file");
  await page.waitForTimeout(300);
  const byHand = await noteOf("#browserai-save-note");
  check("browser AI: when the folder cannot be opened, the sentence says so and the file's place is under See details",
    byHand && byHand.bad && /^The file is saved, but NPDev could not do all of it for you\./.test(byHand.text) && (await shown("#browserai-save-details")) &&
    (await text("#browserai-save-text")) === "C:/fixture/ai-relay/ZWW4/round-1/npdev-prompt-ZWW4-1.txt", JSON.stringify(byHand));
  await leave();

  // The CLI refuses: one sentence, still on step 2, nothing moved.
  await start();
  await pick("google-ai-mode");
  await page.evaluate(() => { window.__attachmentAnswer = { ok: false, error: "no such conversation" }; });
  await page.click("#browserai-save-file");
  await page.waitForTimeout(300);
  const refused = await noteOf("#browserai-save-note");
  check("browser AI: a refusal by the CLI is one sentence and leaves step 2 as it was",
    refused && refused.bad && refused.text === "Something went wrong. Nothing was changed. Try again." && (await steps()) === "done,current,todo,todo,todo", JSON.stringify(refused));
  await page.evaluate(() => { window.__attachmentAnswer = null; });
  await leave();

  // Coming back to a conversation remembers the AI it was taken to, and opens nothing.
  await page.evaluate(() => {
    const st = structuredClone(window.__FIXTURES__.relay.status); st.session.target = "gemini"; window.__statusAnswer = st; window.__opened = null;
    return window.__npdevShowScreen("browserai");
  });
  await page.evaluate(() => window.__npdevResumeBrowserAi("ZWW4"));
  await page.waitForTimeout(200);
  check("browser AI: a picked-up conversation shows the AI it was taken to, opens nothing and offers no file",
    (await page.$eval("#browserai-open-gemini", (b) => b.getAttribute("aria-current"))) === "true" && (await page.evaluate(() => window.__opened)) === null && !(await shown("#browserai-big")), "");
  await leave();
  // REG-320: an answer that would delete a kind of record or a field. The CLI says the app will want its own acknowledgment
  // (needsSchemaAcknowledgment) -- the app's schema guard refuses to boot without a separate, itemized token -- and this
  // window cannot give one, so it offers no Apply: one sentence, and "Ask for something else" is the way on.
  await start();
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-REMOVAL");
  await page.click("#browserai-check");
  await current(4);
  await page.evaluate(() => { window.__relayApplies = []; });
  check("browser AI: an answer that deletes data is shown with the CLI's own sentence, and offers neither Apply nor a box to tick",
    (await steps()) === "done,done,done,current,todo" && !(await shown("#browserai-apply")) && (await page.$$eval("#browserai-confirms input", (i) => i.length)) === 0 &&
    /This removes the field First name from Customer and the data stored in it\./.test(await text("#browserai-preview")), await steps());
  check("browser AI: ...and says in one sentence why, with Ask for something else as the way on",
    (await shown("#browserai-blocked")) &&
    (await text("#browserai-blocked")) === "NPDev cannot delete a kind of record or a field from here yet. Your app protects its data and would refuse to start after this change. Press Ask for something else and tell the AI to keep it." &&
    (await shown("#browserai-else")) && (await page.evaluate(() => document.activeElement && document.activeElement.id)) === "browserai-else", String(await text("#browserai-blocked")));
  await page.evaluate(() => document.getElementById("browserai-apply").click());
  await page.waitForTimeout(250);
  check("browser AI: ...and nothing reaches the CLI even if Apply is pressed anyway", (await page.evaluate(() => window.__relayApplies.length)) === 0, "");
  const blockedAxe = await axeScan("browserai-blocked");
  delete a11yMeasured["browserai-blocked"];
  check("browser AI: the blocked state has no accessibility violations", Object.values(blockedAxe.counts).reduce((a, b) => a + b, 0) === 0, JSON.stringify(blockedAxe.targets).slice(0, 300));
  await page.screenshot({ path: path.join(OUT, "browserai-blocked.png"), fullPage: true });
  await page.selectOption("#lang-picker", "pt");
  await page.waitForTimeout(200);
  check("browser AI: the sentence speaks Portuguese when asked",
    (await text("#browserai-blocked")) === "O NPDev ainda não consegue apagar um tipo de registro ou um campo por aqui. O seu app protege os dados dele e se recusaria a iniciar depois desta mudança. Aperte Pedir outra coisa e diga à IA para manter.", String(await text("#browserai-blocked")));
  await page.selectOption("#lang-picker", "en");
  await page.waitForTimeout(200);
  await leave();
  await start();
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-RENAME");
  await page.click("#browserai-check");
  await current(4);
  check("browser AI: the blocked state does not leak into the next conversation -- a rename gets its box and its Apply back",
    (await shown("#browserai-apply")) && !(await shown("#browserai-blocked")) && (await page.$$eval("#browserai-confirms input", (i) => i.length)) === 1, "");
  await leave();
  // The sections after this one start from an empty first step.
  await page.evaluate(() => { window.__statusAnswer = null; document.getElementById("browserai-ask").value = ""; document.getElementById("browserai-newname").value = ""; });
  await page.evaluate(() => window.__npdevShowScreen("apps"));
  await page.evaluate(async () => { NPDevHome.reset(); await window.__npdevShowScreen("home"); await NPDevHome.refresh(); });
}

await page.click('.tabs .place[data-place="settings"]');
await page.waitForTimeout(200);
const settingsScreen = await page.$eval("main > section.screen:not([hidden])", (s) => s.id);
check("opening a place shows its first screen", settingsScreen === "screen-providers", settingsScreen);

// ---- AI users: the user is picked in the top bar like the language; the AI screen shows ONE card for it -------------
{
  const text = (selector) => page.$eval(selector, (e) => e.textContent.trim());
  const shown = (selector) => page.$eval(selector, (e) => !e.hidden && e.offsetParent !== null);
  await page.evaluate(async () => { window.__aiScreen = true; window.__aiCalls = []; await providersRefresh(); aiShowView("providers"); });
  const userCalls = () => page.evaluate(() => window.__aiCalls.filter((a) => a[0] === "users" || a[0] === "profiles").filter((a) => a[1] !== "report"));
  const clearCalls = () => page.evaluate(() => { window.__aiCalls = []; });
  const options = () => page.$$eval("#user-picker option", (o) => o.map((x) => ({ value: x.value, text: x.textContent.trim() })));
  const picked = () => page.$eval("#user-picker", (s) => s.value);
  const pick = async (user) => { await page.selectOption("#user-picker", user); await page.waitForTimeout(80); };
  const noKeyFlag = (calls) => calls.every((c) => c.every((a) => !String(a).startsWith("--k")));
  const facts = () => page.$$eval("#users-user-info dt", (dts) => Object.fromEntries(dts.map((dt) => [dt.textContent.trim(), dt.nextElementSibling.textContent.trim()])));
  const openFold = (selector) => page.evaluate((s) => { document.querySelector(s).open = true; }, selector);
  const focusId = () => page.evaluate(() => (document.activeElement && document.activeElement.id) || "");

  // The screen is light: the long explanation, the browser-AI switch and the rare tools are folded, one hint says what the tab is for.
  const tabs = await page.$$eval("#ai-views button", (b) => b.map((x) => x.textContent.trim() + (x.classList.contains("active") ? "*" : "")));
  check("AI screen: KEYS is the main tab and shows first; PROFILES / MODELS / PRESETS / USES sit under ADVANCED",
    tabs.join(",") === "KEYS*,PROFILES,MODELS,PRESETS,USES" && (await text("#ai-views .ai-tab-sep")) === "ADVANCED"
      && (await shown('[data-ai-pane="providers"]')) && !(await shown('[data-ai-pane="profiles"]')), tabs.join(","));
  const folds = await page.evaluate(() => {
    const help = document.getElementById("ai-help");
    const state = { openWhenNoStore: help.open, storeBad: document.getElementById("providers-store").classList.contains("bad") };
    help.open = false;                       // the fixture has no key store, which opens the fold by itself; now a store that works
    providersRenderStore({ available: true, store: "dpapi", vault: "vault.json" });
    state.openWhenStoreWorks = help.open;
    state.relay = document.querySelector(".ai-browser-settings").open;
    state.hint = document.getElementById("ai-tab-hint").textContent;
    state.h1 = document.querySelector("#screen-providers h1").textContent.replace(/\s+/g, " ").trim();
    return state;
  });
  check("AI screen: the long explanation folds away unless the key store is unusable (then it opens itself); the browser-AI switch is folded; one sentence under the tabs says what KEYS is for",
    folds.storeBad === true && folds.openWhenNoStore === true && folds.openWhenStoreWorks === false && folds.relay === false
      && /^The AI services, and the key the user picked at the top/.test(folds.hint) && folds.h1.includes("AI SETUP"), JSON.stringify(folds));

  // WHO: a select in the top bar, beside the language -- the default user first, then every user, then "+ New user…".
  const choices = await options();
  const bar = await page.evaluate(() => {
    const select = document.getElementById("user-picker");
    const language = document.getElementById("lang-picker");
    return { inTools: !!select.closest(".tabs .nav-tools"), beforeLanguage: !!(select.compareDocumentPosition(language) & Node.DOCUMENT_POSITION_FOLLOWING),
      name: select.getAttribute("aria-label"), tag: select.tagName };
  });
  check("AI users: the user is a select in the top bar before the language -- the default user first, then each user, then + New user…",
    choices.map((c) => c.value).join(",") === ",app-builder,checker,guest,pack-builder,+new"
      && choices[0].text === "(default user)" && choices[choices.length - 1].text === "+ New user…"
      && choices.find((c) => c.value === "checker").text === "Checker" && (await picked()) === ""
      && bar.tag === "SELECT" && bar.inTools && bar.beforeLanguage && bar.name === "User",
    JSON.stringify([choices, bar]));
  check("AI users: nothing is being edited at first -- the user form is closed",
    !(await shown("#users-form-panel")), "");

  // The default user: nobody in particular, no EDIT and no DELETE, but NEW USER is offered.
  check("AI users: the default user's card says it is nobody in particular and offers NEW USER, not EDIT or DELETE",
    (await text("#users-detail-name")) === "(default user)" && !(await shown("#users-detail-sub"))
      && (await text("#users-user-info p")).startsWith("Nobody in particular")
      && !(await shown("#users-edit")) && !(await shown("#users-form-delete")) && (await shown("#users-new")), "");

  // The card of the picked user: what it is, which keys it has, what it is for -- and the next step as the main button.
  await pick("guest");
  const guestButton = await page.$eval("#users-open-keys", (b) => ({ text: b.textContent.trim(), ghost: b.classList.contains("ghost") }));
  const guestFacts = await facts();
  check("AI users: a user with no key shows 'none yet' and ADD A KEY as the main button; no profile says generic",
    guestFacts.Keys === "none yet" && (await text("#users-detail-sub")) === "Generic (no profile)" && guestFacts["E-mail"] === "not set"
      && guestFacts["Used for"] === "nothing yet" && guestButton.text === "ADD A KEY…" && guestButton.ghost === false
      && !("Window" in guestFacts), JSON.stringify([guestFacts, guestButton]));
  await pick("checker");
  const checkerFacts = await facts();
  const checkerButton = await page.$eval("#users-open-keys", (b) => ({ text: b.textContent.trim(), ghost: b.classList.contains("ghost") }));
  check("AI users: the picked user's card names its profile, e-mail, the providers it has a key for and what it is used for",
    (await text("#users-detail-name")) === "Checker" && (await text("#users-detail-sub")) === "Checker" && checkerFacts["E-mail"] === "checker@example.com"
      && checkerFacts.Keys === "OpenRouter (':free' models only)" && checkerFacts["Used for"] === "AI review, AI tester"
      && checkerButton.text === "MANAGE KEYS…" && checkerButton.ghost === true, JSON.stringify([checkerFacts, checkerButton]));
  check("AI users: the card offers EDIT, NEW USER and DELETE for a user",
    (await shown("#users-edit")) && (await shown("#users-new")) && (await shown("#users-form-delete")), "");
  await page.screenshot({ path: path.join(OUT, "ai-users.png"), fullPage: true });

  // PROFILES (types of user) live under ADVANCED.
  await page.click('#ai-views [data-ai-view="profiles"]');
  check("AI users: PROFILES opens its own pane and says what a profile is",
    (await shown('[data-ai-pane="profiles"]')) && !(await shown('[data-ai-pane="providers"]')) && /^A profile is a type of user/.test(await text("#ai-tab-hint")), "");
  const profileRows = await page.$$eval("#users-profiles-list tbody tr", (rows) => rows.map((r) => r.textContent.replace(/\s+/g, " ").trim()));
  check("AI users: the profiles are listed with their purpose, the work they are used for and their users",
    profileRows.length === 4 && profileRows[0].startsWith("App builder") && profileRows[0].includes("Builds apps: the Prompter") && profileRows[0].includes("Scrap assistant")
      && profileRows[1].includes("Reviews and tests what the others build") && profileRows[1].includes("AI review") && profileRows[1].includes("AI tester")
      && /Seeder.*nothing yet.*no users yet/.test(profileRows[3]), profileRows.join(" | "));
  await page.screenshot({ path: path.join(OUT, "ai-profiles.png"), fullPage: true });
  await page.click('#ai-views [data-ai-view="providers"]');

  // Edit: the form opens with the user's values; the id is under "More options" and cannot change.
  await page.click("#users-edit");
  const formState = await page.evaluate(() => ({
    title: document.getElementById("users-form-title").textContent, note: document.getElementById("users-form-note").textContent,
    id: document.getElementById("users-form-id").value, idLocked: document.getElementById("users-form-id").disabled,
    name: document.getElementById("users-form-name").value, email: document.getElementById("users-form-email").value,
    profile: document.getElementById("users-form-profile").value, mode: document.getElementById("users-form-mode").value,
    theme: document.getElementById("users-form-theme").value, language: document.getElementById("users-form-language").value,
    themes: [...document.getElementById("users-form-theme").options].map((o) => o.value).join(","),
    themeLabels: [...document.getElementById("users-form-theme").options].map((o) => o.textContent).slice(0, 3).join("|"),
    languages: [...document.getElementById("users-form-language").options].map((o) => o.value).join(","),
    profiles: [...document.getElementById("users-form-profile").options].map((o) => o.value).join(","),
    profileLabels: [...document.getElementById("users-form-profile").options].map((o) => o.textContent).join("|"),
    idFolded: !document.getElementById("users-form-id").closest("details").open,
  }));
  check("AI users: EDIT opens the form with the user's values; the profile menu offers generic first and names (no ids); the theme and language menus offer 'keep the current'; id and mode are folded",
    (await shown("#users-form-panel")) && formState.title === "EDIT USER" && formState.note === "Editing Checker."
      && formState.id === "checker" && formState.idLocked && formState.name === "Checker" && formState.email === "checker@example.com"
      && formState.profile === "check" && formState.mode === "" && formState.profiles === ",app,check,pack,seed"
      && formState.profileLabels === "(generic: no profile)|App builder|Checker|Pack builder|Seeder" && formState.idFolded
      && formState.theme === "" && formState.language === "" && formState.languages === ",en,pt"
      && formState.themes.startsWith(",npdev-dark,npdev-light") && formState.themeLabels.startsWith("(keep the current theme)|Dark|Light"),
    JSON.stringify(formState));
  await page.screenshot({ path: path.join(OUT, "ai-users-edit.png"), fullPage: true });
  await page.click("#users-form-cancel");
  check("AI users: CANCEL closes the form and sends nothing", !(await shown("#users-form-panel")) && (await userCalls()).length === 0, "");

  // Edit again and save: a changed name, a cleared e-mail, generic (no profile), a mode of its own; no theme or language stays none.
  await clearCalls();
  await page.click("#users-edit");
  await page.fill("#users-form-name", "Check bot");
  await page.fill("#users-form-email", "");
  await page.selectOption("#users-form-profile", "");
  await openFold("#users-form-panel details");
  await page.selectOption("#users-form-mode", "technical");
  await page.click("#users-form-save");
  await page.waitForTimeout(250);
  let sent = await userCalls();
  check("AI users: saving an edit is one `users set` with the changes as single --name= style arguments and no key flag",
    sent.length === 1 && JSON.stringify(sent[0]) === JSON.stringify(["users", "set", "checker", "--name=Check bot", "--clear-email", "--generic", "--mode=technical", "--clear-theme", "--clear-language"]) && noKeyFlag(sent),
    JSON.stringify(sent));
  check("AI users: the status line says what was saved and the form closes", (await text("#providers-status")) === "saved user Check bot" && !(await shown("#users-form-panel")), await text("#providers-status"));

  // New: the id is made from the name; a name that starts with a dash stays one value, never a flag.
  await clearCalls();
  await page.click("#users-new");
  const fresh = await page.evaluate(() => ({ title: document.getElementById("users-form-title").textContent, id: document.getElementById("users-form-id").value,
    idLocked: document.getElementById("users-form-id").disabled, name: document.getElementById("users-form-name").value,
    theme: document.getElementById("users-form-theme").value, language: document.getElementById("users-form-language").value }));
  check("AI users: NEW USER opens an empty form whose id is not locked and whose theme and language keep the current ones",
    (await shown("#users-form-panel")) && fresh.title === "NEW USER" && fresh.id === "" && !fresh.idLocked && fresh.name === "" && fresh.theme === "" && fresh.language === "", JSON.stringify(fresh));
  await page.fill("#users-form-name", "Night Owl é");
  await page.selectOption("#users-form-profile", "seed");
  await page.click("#users-form-save");
  await page.waitForTimeout(250);
  sent = await userCalls();
  check("AI users: a new user needs only a name -- its id is made from it (night-owl-e), the profile is optional",
    sent.length === 1 && JSON.stringify(sent[0]) === JSON.stringify(["users", "add", "night-owl-e", "--name=Night Owl é", "--profile=seed"]) && noKeyFlag(sent), JSON.stringify(sent));
  check("AI users: after a new user is saved the next step is its first key: the KEYS pane with the cursor on the key field",
    (await shown('[data-ai-pane="providers"]')) && (await focusId()) === "providers-form-key" && !(await shown("#users-form-panel")), await focusId());
  await clearCalls();
  await page.click("#users-new");
  await openFold("#users-form-panel details");
  await page.fill("#users-form-id", "seeder");
  await page.fill("#users-form-name", "-Seeder");
  await page.fill("#users-form-email", "seeder@example.com");
  await page.selectOption("#users-form-theme", "npdev-light");
  await page.selectOption("#users-form-language", "pt");
  await page.click("#users-form-save");
  await page.waitForTimeout(250);
  sent = await userCalls();
  check("AI users: an id typed under More options wins; a name with a leading dash is one --name= value; a theme and a language travel as --theme= and --language=",
    sent.length === 1 && JSON.stringify(sent[0]) === JSON.stringify(["users", "add", "seeder", "--name=-Seeder", "--email=seeder@example.com", "--theme=npdev-light", "--language=pt"]) && noKeyFlag(sent), JSON.stringify(sent));
  await clearCalls();
  await page.click("#users-new");
  await page.click("#users-form-save");
  check("AI users: a user with no name and no id is refused in plain words and nothing is sent",
    (await text("#providers-status")) === "a user needs a name" && (await userCalls()).length === 0, await text("#providers-status"));
  await page.click("#users-form-cancel");

  // "+ New user…" in the top-bar select is the same form, and the select stays on the user in use.
  await pick("pack-builder");
  await pick("+new");
  check("AI users: '+ New user…' in the top bar opens the empty NEW USER form and the select stays on the user in use",
    (await shown("#users-form-panel")) && (await text("#users-form-title")) === "NEW USER" && (await picked()) === "pack-builder"
      && (await text("#users-detail-name")) === "Pack builder", `${await picked()} / ${await text("#users-detail-name")}`);
  await page.click("#users-form-cancel");
  await pick("");
  check("AI users: picking another user in the top bar closes a form that was open for the first",
    await (async () => {
      await pick("checker");
      await page.click("#users-edit");
      const open = await shown("#users-form-panel");
      await pick("guest");
      return open && !(await shown("#users-form-panel"));
    })(), "");

  // Delete: a question first, and the keys are named in it.
  await pick("checker");
  await page.evaluate(() => { window.__confirmAsked = []; window.__confirmAnswer = false; window.__realConfirm = window.confirm; window.confirm = (m) => { window.__confirmAsked.push(m); return window.__confirmAnswer; }; });
  await clearCalls();
  await page.click("#users-form-delete");
  await page.waitForTimeout(100);
  check("AI users: DELETE USER asks first, says the keys go too, and a No sends nothing",
    /^Delete Checker\? The keys stored for this user are removed/.test((await page.evaluate(() => window.__confirmAsked[0])) || "") && (await userCalls()).length === 0,
    String(await page.evaluate(() => window.__confirmAsked[0])));
  await page.evaluate(() => { window.__confirmAnswer = true; });
  await page.click("#users-form-delete");
  await page.waitForTimeout(250);
  sent = await userCalls();
  check("AI users: a Yes is one `users remove` and the default user is picked again",
    sent.length === 1 && JSON.stringify(sent[0]) === JSON.stringify(["users", "remove", "checker"]) && (await picked()) === ""
      && (await text("#users-detail-name")) === "(default user)", JSON.stringify(sent));

  // Profiles: under ADVANCED; edit one (take a role from another profile, give one up), then new, then delete.
  await page.click('#ai-views [data-ai-view="profiles"]');
  await page.click('[data-users-profile-edit="check"]');
  const profForm = await page.evaluate(() => ({
    shown: !document.getElementById("users-profile-panel").hidden,
    id: document.getElementById("users-profile-id").value, idLocked: document.getElementById("users-profile-id").disabled,
    name: document.getElementById("users-profile-name").value, purpose: document.getElementById("users-profile-purpose").value,
    mode: document.getElementById("users-profile-mode").value,
    roles: [...document.querySelectorAll("#users-profile-roles input")].map((i) => i.value + (i.checked ? "+" : "-")).join(","),
    labels: [...document.querySelectorAll("#users-profile-roles label")].map((l) => l.textContent.replace(/\s+/g, " ").trim()).join("|"),
  }));
  check("AI users: Edit opens the profile form, ticks the AI work it is used for in plain names and says who holds the rest",
    profForm.shown && profForm.id === "check" && profForm.idLocked && profForm.name === "Checker" && profForm.mode === "qa"
      && profForm.purpose === "Reviews and tests what the others build"
      && profForm.roles === "prompter-,scrap-assistant-,bench-,review+,tester+"
      && profForm.labels === "Prompter now with App builder|Scrap assistant now with App builder|Benchmark (writing packs) now with Pack builder|AI review|AI tester",
    JSON.stringify(profForm));
  await clearCalls();
  await page.check('#users-profile-roles input[value="bench"]');
  await page.uncheck('#users-profile-roles input[value="tester"]');
  await page.click("#users-profile-save");
  await page.waitForTimeout(250);
  sent = await userCalls();
  check("AI users: saving a profile sets it, takes a role from its holder first, assigns it and releases the one given up; the form closes",
    JSON.stringify(sent) === JSON.stringify([
      ["profiles", "set", "check", "--name=Checker", "--purpose=Reviews and tests what the others build", "--mode=qa"],
      ["profiles", "unassign", "bench"], ["profiles", "assign", "check", "bench"], ["profiles", "unassign", "tester"]]) && noKeyFlag(sent)
      && !(await shown("#users-profile-panel")), JSON.stringify(sent));
  await page.click("#users-profile-new");
  const freshProfile = await page.evaluate(() => ({ id: document.getElementById("users-profile-id").value, idLocked: document.getElementById("users-profile-id").disabled,
    ticked: document.querySelectorAll("#users-profile-roles input:checked").length }));
  check("AI users: NEW PROFILE opens an empty profile form with its id unlocked",
    (await shown("#users-profile-panel")) && freshProfile.id === "" && !freshProfile.idLocked && freshProfile.ticked === 0, JSON.stringify(freshProfile));
  await page.fill("#users-profile-name", "Night shift");
  await page.fill("#users-profile-purpose", "Runs the app");
  await clearCalls();
  await page.click("#users-profile-save");
  await page.waitForTimeout(250);
  sent = await userCalls();
  check("AI users: a new profile needs only a name: one `profiles add` with the id made from it; an empty mode adds no --clear-mode",
    JSON.stringify(sent) === JSON.stringify([["profiles", "add", "night-shift", "--name=Night shift", "--purpose=Runs the app"]]), JSON.stringify(sent));
  await page.click("#users-profile-new");
  await page.click("#users-profile-cancel");
  check("AI users: CANCEL closes the profile form", !(await shown("#users-profile-panel")), "");
  await page.evaluate(() => { window.__confirmAsked = []; window.__confirmAnswer = true; });
  await clearCalls();
  await page.click('[data-users-profile-delete="check"]');
  await page.waitForTimeout(250);
  sent = await userCalls();
  check("AI users: deleting a profile with users warns that they become generic, then is `profiles remove --detach`",
    /Delete profile Checker\? Its 1 user\(s\) become generic/.test(await page.evaluate(() => window.__confirmAsked[0] || ""))
      && JSON.stringify(sent) === JSON.stringify([["profiles", "remove", "check", "--detach"]]), JSON.stringify(sent));
  await page.evaluate(() => { window.confirm = window.__realConfirm; });

  // The next step: the card's main button leads back to KEYS with the same user still picked and the cursor on the key field.
  await pick("pack-builder");
  await page.click('#ai-views [data-ai-view="profiles"]');
  await page.click("#users-open-keys");
  await page.waitForTimeout(100);
  check("AI users: the card's key button opens the KEYS pane with the same user picked and the cursor on the key field, and the hint changes with the tab",
    (await shown('[data-ai-pane="providers"]')) && (await picked()) === "pack-builder" && (await focusId()) === "providers-form-key"
      && /^The AI services, and the key the user picked at the top/.test(await text("#ai-tab-hint")), `${await picked()} / ${await focusId()}`);

  // The theme and the language a user carries show on its card and are applied when it is picked.
  const originalTheme = await page.evaluate(() => NPDevAppearance.state.appearance.theme_id);
  await page.evaluate(() => { const u = providersUsers.find((x) => x.user === "checker"); u.theme = "npdev-light"; u.language = "pt"; });
  await pick("checker");
  await page.waitForTimeout(250);
  const applied = await page.evaluate(() => ({ lang: document.documentElement.lang, theme: NPDevAppearance.state.appearance.theme_id }));
  check("AI users: picking a user that carries a theme and a language applies both",
    applied.lang === "pt" && applied.theme === "npdev-light", JSON.stringify(applied));
  await page.selectOption("#lang-picker", "en");
  await page.waitForTimeout(250);
  const windowFact = (await facts()).Window;
  check("AI users: the card says which theme and language the user carries", windowFact === "theme Light, language Português", windowFact);
  await page.evaluate(async (theme) => { const u = providersUsers.find((x) => x.user === "checker"); delete u.theme; delete u.language; await NPDevAppearance.choose(theme); }, originalTheme);
  await pick("pack-builder");

  await page.selectOption("#lang-picker", "pt");
  await page.waitForTimeout(250);
  const ptTabs = await page.$$eval("#ai-views button", (b) => b.map((x) => x.textContent.trim()).join(","));
  const ptOptions = await options();
  const ptFacts = await facts();
  const ptButtons = `${await text("#users-open-keys")} / ${await text("#users-edit")} / ${await text("#users-new")}`;
  const ptHead = `${await text("#screen-providers h1")} / ${await text("#ai-help > summary")} / ${await text("#ai-tab-hint")}`;
  const ptName = await page.$eval("#user-picker", (s) => s.getAttribute("aria-label"));
  check("AI users: the top-bar select, the tabs, the card, the facts and the buttons read in Portuguese",
    ptTabs === "CHAVES,PERFIS,MODELOS,PREDEFINIÇÕES,USOS" && ptOptions[0].text === "(usuário padrão)" && ptOptions[ptOptions.length - 1].text === "+ Novo usuário…"
      && ptName === "Usuário" && (await text("#users-detail-sub")) === "Pack builder"
      && ptFacts["Serve para"] === "Benchmark (escrever packs)" && ptFacts.Chaves === "Google Gemini (AI Studio free tier), Groq (free tier)"
      && ptButtons === "GERENCIAR CHAVES… / EDITAR / + NOVO USUÁRIO"
      && ptHead.includes("CONFIGURAÇÃO DA IA") && ptHead.includes("Como isto funciona") && ptHead.includes("o usuário escolhido no topo"),
    `${ptTabs} // ${JSON.stringify(ptOptions)} // ${ptName} // ${JSON.stringify(ptFacts)} // ${ptButtons} // ${ptHead}`);
  await page.selectOption("#lang-picker", "en");
  await page.waitForTimeout(200);
  await page.evaluate(() => { window.__aiScreen = false; providersPick(""); aiShowView("providers"); });
}

// ---- AI providers: whose keys (the user picked in the top bar, over `npdev ai users report`) -------------------------
{
  await page.evaluate(async () => { window.__aiScreen = true; window.__providerCalls = []; await providersRefresh(); aiShowView("providers"); });
  const pick = async (user) => { await page.selectOption("#user-picker", user); await page.waitForTimeout(80); };
  const options = () => page.$$eval("#user-picker option", (o) => o.map((x) => ({ value: x.value, text: x.textContent.trim() })));
  const cardKeys = () => page.$$eval("#users-user-info dt", (dts) => Object.fromEntries(dts.map((dt) => [dt.textContent.trim(), dt.nextElementSibling.textContent.trim()]))).then((f) => f.Keys);
  check("AI providers: the default user starts picked and its card says it has no keys yet",
    (await page.$eval("#user-picker", (s) => s.value)) === "" && (await cardKeys()) === "none yet", await cardKeys());
  const badge = (id) => page.evaluate((provider) => {
    const button = document.querySelector(`#providers-list [data-providers-pick="${provider}"]`);
    return button ? button.closest("tr").querySelector(".secrets-badge").textContent.trim() : null;
  }, id);
  const text = (selector) => page.$eval(selector, (e) => e.textContent.trim());
  const shown = (selector) => page.$eval(selector, (e) => !e.hidden && e.offsetParent !== null);

  check("AI providers: the default user keeps the export section", (await shown("#providers-export-block")) && !(await shown("#providers-export-user-note")), "");
  const rowIds = () => page.$$eval("#providers-list [data-providers-pick]", (b) => b.map((x) => x.dataset.providersPick));
  const toggleText = () => page.$eval("#providers-paid-toggle", (b) => b.textContent.trim()).catch(() => null);
  const mainRows = await rowIds();
  check("AI providers: paid providers you have no key for are hidden by default, and one button says how many",
    !mainRows.includes("cerebras") && !mainRows.includes("openai") && mainRows.includes("gemini") && (await toggleText()) === "Show paid providers (5)",
    `${mainRows.join(",")} / ${await toggleText()}`);
  await pick("pack-builder");
  const packRows = [await badge("gemini"), await badge("groq"), await badge("nvidia")];
  check("AI providers: a user shows ITS keys (gemini and groq stored, nvidia not), not the main key's",
    packRows.join("|") === "STORED|STORED|NO KEY", packRows.join("|"));
  check("AI providers: a row shows the provider, a kind chip and a key badge in THREE columns, with one main button and the rest under More",
    await page.evaluate(() => {
      const row = document.querySelector('#providers-list [data-providers-pick="gemini"]').closest("tr");
      return row.children.length === 3 && !!row.querySelector(".providers-kind") && !!row.querySelector("details.ai-row-more")
        && !row.querySelector("details.ai-row-more").open && document.querySelectorAll("#providers-list thead th").length === 3;
    }), "");
  const ordered = await rowIds();
  check("AI providers: providers that already have a key come first, then the free ones, paid ones still hidden",
    ordered.join(",") === "gemini,groq,nvidia,openrouter" && (await toggleText()) === "Show paid providers (5)", ordered.join(","));
  const formOptions = await page.$$eval("#providers-form-id option", (o) => o.map((x) => x.value));
  const formStart = await page.$eval("#providers-form-id", (s) => s.value);
  check("AI providers: the key form lists providers in the same order and starts on a free one, never on a paid one",
    formOptions.join(",").startsWith("gemini,groq,nvidia,openrouter") && formOptions.slice(-5).join(",") === "anthropic,cerebras,deepseek,mistral,openai" && formStart === "nvidia",
    `${formOptions.join(",")} / ${formStart}`);
  await page.screenshot({ path: path.join(OUT, "ai-keys.png"), fullPage: true });
  await page.click("#providers-paid-toggle");
  const withPaid = await rowIds();
  check("AI providers: Show paid providers lists them last, and the button turns into Hide",
    withPaid.join(",") === "gemini,groq,nvidia,openrouter,anthropic,cerebras,deepseek,mistral,openai" && (await toggleText()) === "Hide paid providers", withPaid.join(","));
  const trainChips = await page.evaluate(() => Object.fromEntries([...document.querySelectorAll("#providers-list tbody tr")].map((tr) => {
    const b = tr.querySelector("[data-providers-pick], [data-providers-test]");
    return [b ? (b.dataset.providersPick || b.dataset.providersTest) : "", (tr.querySelector(".providers-train") || {}).textContent || ""];
  })));
  check("AI providers: each row says in a small chip whether the provider may train on your prompts (known yes, unknown, known no)",
    trainChips.gemini === "may train on prompts" && trainChips.mistral === "training unknown" && trainChips.groq === "training unknown"
      && trainChips.anthropic === "no training" && trainChips.ollama === "no training", JSON.stringify(trainChips));
  await page.click("#providers-paid-toggle");
  check("AI providers: Hide paid providers puts them away again", !(await rowIds()).includes("cerebras") && (await toggleText()) === "Show paid providers (5)", "");
  await page.evaluate(() => { providersUsers.find((u) => u.user === "pack-builder").services.find((s) => s.provider === "cerebras").keySource = "vault"; providersRenderTable(); });
  const paidWithKey = await rowIds();
  check("AI providers: a paid provider you DO have a key for stays visible, among the first",
    paidWithKey[0] === "cerebras" && (await toggleText()) === "Show paid providers (4)", `${paidWithKey.join(",")} / ${await toggleText()}`);
  await page.evaluate(() => { providersUsers.find((u) => u.user === "pack-builder").services.find((s) => s.provider === "cerebras").keySource = "missing"; providersRenderTable(); });
  check("AI providers: the form says whose key it will store", (await text("#providers-form-for")).includes("Pack builder only"), await text("#providers-form-for"));
  check("AI providers: the export of the main keys is not offered for a person", !(await shown("#providers-export-block")) && (await shown("#providers-export-user-note")), "");

  await pick("checker");
  const checkerRows = [await badge("gemini"), await badge("openrouter")];
  check("AI providers: another user has its own keys (openrouter stored, gemini not)", checkerRows.join("|") === "NO KEY|STORED", checkerRows.join("|"));

  await page.selectOption("#providers-form-id", "cerebras");
  check("AI providers: a PAID provider shows a plain warning that it bills you; a free one does not",
    (await shown("#providers-form-paid")) && /^This provider is paid: it bills you/.test(await text("#providers-form-paid")), await text("#providers-form-paid"));
  await page.selectOption("#providers-form-id", "gemini");
  check("AI providers: ...and the free one shows none", !(await shown("#providers-form-paid")), "");
  const hint = await text("#providers-form-hint");
  check("AI providers: the environment variable named is the user's own, and it sits in a fold",
    hint.includes("NPDEV_EXTERNALAI_GEMINI_CHECKER_API_KEY") && (await page.$eval("#providers-form-hint", (e) => !e.closest("details").open)), hint);
  await page.fill("#providers-form-key", "FIXTURE-NOT-A-KEY-0123456789");
  await page.click("#providers-form-save");
  await page.waitForTimeout(300);
  let calls = await page.evaluate(() => window.__providerCalls);
  const added = calls.find((c) => c.cmd === "providers_add");
  check("AI providers: saving sends the key for the picked user only, and the page keeps no copy",
    added && added.provider === "gemini" && added.account === "checker" && added.keyLength === 28
      && (await page.inputValue("#providers-form-key")) === "" && !(await page.content()).includes("FIXTURE-NOT-A-KEY"),
    JSON.stringify(added));
  check("AI providers: the status line says whose key was stored", (await text("#providers-status")).includes("Checker"), await text("#providers-status"));

  await page.click('#providers-list [data-providers-test="openrouter"]');
  await page.waitForTimeout(200);
  await page.evaluate(() => { document.querySelector('#providers-list [data-providers-remove="openrouter"]').closest("details").open = true; });
  await page.click('#providers-list [data-providers-remove="openrouter"]');
  await page.waitForTimeout(300);
  calls = await page.evaluate(() => window.__providerCalls);
  check("AI providers: Test and Remove key act on the picked user's account",
    calls.some((c) => c.cmd === "providers_test" && c.provider === "openrouter" && c.account === "checker")
      && calls.some((c) => c.cmd === "providers_remove" && c.provider === "openrouter" && c.account === "checker"),
    JSON.stringify(calls));

  await pick("");
  await page.fill("#providers-form-key", "FIXTURE-NOT-A-KEY-0123456789");
  await page.click("#providers-form-save");
  await page.waitForTimeout(300);
  calls = await page.evaluate(() => window.__providerCalls);
  const mainAdd = calls.filter((c) => c.cmd === "providers_add").pop();
  check("AI providers: with the main key picked, saving sends no account", mainAdd && mainAdd.account === null, JSON.stringify(mainAdd));
  check("AI providers: back on the main key the export section returns", (await shown("#providers-export-block")) && !(await shown("#providers-export-user-note")), "");

  await pick("pack-builder");
  await page.selectOption("#lang-picker", "pt");
  await page.waitForTimeout(250);
  const ptTop = await options();
  const ptWhose = `${ptTop[0].text} / ${ptTop[ptTop.length - 1].text} / ${await text("#users-detail-name")} / ${await text("#users-detail-sub")}`;
  check("AI providers: the top-bar user select and the picked user's card read in Portuguese",
    ptWhose === "(usuário padrão) / + Novo usuário… / Pack builder / Pack builder", ptWhose);
  check("AI providers: the paid-providers button reads in Portuguese", (await toggleText()) === "Mostrar provedores pagos (5)", await toggleText());
  await page.selectOption("#lang-picker", "en");
  await page.waitForTimeout(200);
  await pick("");
  await page.evaluate(() => aiShowView("uses"));
  const usesNotes = await page.$$eval("#ai-uses-list tbody tr", (rows) => rows.map((r) => [r.querySelector("b").textContent, (r.querySelector(".providers-train.yes") || {}).textContent || ""]));
  check("AI uses: a feature whose fallback chain reaches a provider that trains on prompts says which one",
    usesNotes.length === 4 && usesNotes.every(([, note]) => note === "may train on prompts: gemini"), JSON.stringify(usesNotes));
  await page.evaluate(() => { window.__aiScreen = false; aiShowView("providers"); });
}
await page.selectOption("#lang-picker", "pt");
await page.waitForTimeout(200);
const ptLabel = await page.textContent('.tabs .place[data-place="apps"]');
const ptLang = await page.$eval("html", (h) => h.lang);
check("choosing Portugues relabels the navigation", /Meus apps/.test(ptLabel) && ptLang === "pt", `${ptLabel.trim()} / lang=${ptLang}`);
await page.selectOption("#lang-picker", "en");
await page.waitForTimeout(200);
await page.screenshot({ path: path.join(OUT, "navigation-settings.png"), fullPage: false });

await page.click('.tabs .place[data-place="setup"]');
await page.waitForTimeout(150);
await axeScan("ready");
// ACC-2 / ACC-3: a status row is a glyph AND a word, and the progress and result regions are live.
const rowStats = await page.$$eval("#doctor-checks .check-row, .check-row", (rows) => ({
  rows: rows.length,
  withWord: rows.filter((r) => (r.querySelector(".mark .np-sr-only")?.textContent || "").trim().length > 0).length,
}));
check("every Ready row carries a status word as well as a glyph", rowStats.rows > 0 && rowStats.rows === rowStats.withWord, JSON.stringify(rowStats));
const liveIds = await page.$$eval("#jdk-status, #python-status, #setup-status, #setup-announce, #new-app-status", (e) => e.map((x) => x.getAttribute("aria-live")));
check("install, setup and create-app results are polite live regions", liveIds.length === 5 && liveIds.every((v) => v === "polite"), liveIds.join(","));

// ---- The Monitor ---------------------------------------------------------------------------
// Activity has two screens (Running apps, Tasks): open the place, then the Monitor's tab in its strip.
await page.click('.tabs .place[data-place="activity"]');
await page.click('.place-strip:not([hidden]) .tab[data-screen="monitor"]');
await page.waitForSelector("#monitor-grid .crt", { timeout: 5000 });

const cards = await page.$$eval("#monitor-grid .crt", (els) =>
  els.map((e) => ({ status: e.dataset.status, name: e.querySelector(".app")?.textContent }))
);
check("Monitor renders one card per scanned app", cards.length === 5, `${cards.length} cards`);
check("running state is drawn", cards.some((c) => c.status === "running"), JSON.stringify(cards.map(c => c.status)));
check("port-conflict is its OWN state, not running", cards.some((c) => c.status === "port-conflict"), "");
check("stopped state is drawn", cards.filter((c) => c.status === "stopped").length === 3, "");

const counts = await page.textContent("#monitor-counts");
check("counts line summarises the wall", /running/.test(counts) && /stopped/.test(counts), counts.trim());

await page.click('#monitor-view button[data-v="list"]');
check("list view toggles", await page.$eval("#monitor-grid", (e) => e.className.includes("list")), "");
await page.click('#monitor-view button[data-v="grid"]');

await page.click('#monitor-filters button[data-f="attention"]');
await page.waitForTimeout(150);
const attention = await page.$$eval("#monitor-grid .crt", (e) => e.length);
check("Attention filter shows only the problem cards", attention === 1, `${attention} card(s)`);
await page.click('#monitor-filters button[data-f="all"]');

// Inspector
await page.click("#monitor-grid .crt .screen");
await page.waitForSelector("#monitor-inspector.open .acc", { timeout: 5000 });
const sections = await page.$$eval("#insp-body .acc > button.hd", (els) => els.map((e) => e.textContent.trim()));
check("inspector renders the app's generated info.json sections",
  sections.some((s) => /URLS/i.test(s)) && sections.some((s) => /CONCEPTS/i.test(s)), sections.join(" | "));
check("inspector renders the PROBED section separately",
  sections.some((s) => /THIS MACHINE/i.test(s)), sections.join(" | "));
check("inspector offers the runbook", sections.some((s) => /RUNBOOK/i.test(s)), "");
const probedMarked = await page.$$eval(".irow.probed", (e) => e.length);
check("probed rows are visually distinguished from generated ones", probedMarked > 5, `${probedMarked} rows`);

// A grid track's default minimum is `auto` -- as wide as the longest UNBREAKABLE content -- and
// `overflow-wrap` does not change track sizing. So a long jar path can widen the row past the panel
// and push the Copy button off-screen, where it cannot be clicked. A DOM-only assertion cannot see
// that; measured geometry can.
//
// Wait for the slide-in to SETTLE first. The panel animates `translateX(103%) -> 0` over 0.28s, and
// measuring during it reports the panel's CLOSED position -- which is off-screen by construction and
// looks exactly like the bug. (It did, the first time: 2039 vs a 1400 viewport, which is precisely
// 1400 + 103% of 620.)
await page.waitForFunction(() => {
  const panel = document.getElementById("monitor-inspector");
  return Math.abs(panel.getBoundingClientRect().right - window.innerWidth) < 2;
}, { timeout: 3000 });
const overflow = await page.evaluate(() => {
  const panel = document.getElementById("monitor-inspector").getBoundingClientRect();
  const worst = [...document.querySelectorAll("#insp-body .irow .ops")]
    .map((el) => el.getBoundingClientRect().right)
    .reduce((a, b) => Math.max(a, b), 0);
  return { panelRight: Math.round(panel.right), worstRight: Math.round(worst),
           viewport: window.innerWidth };
});
check("inspector rows stay inside the panel (the Copy button is reachable)",
  overflow.worstRight <= overflow.panelRight + 1 && overflow.panelRight <= overflow.viewport + 1,
  `row right ${overflow.worstRight} vs panel right ${overflow.panelRight}, viewport ${overflow.viewport}`);

await page.screenshot({ path: path.join(OUT, "monitor-inspector.png"), fullPage: false });

// Logs: once a tab of the inspector, now one of its accordion sections, so the button is in the
// panel whether or not the section is expanded.
await page.waitForSelector("#logs-export", { state: "attached", timeout: 5000 });
check("logs section offers Export support bundle", true, "");
await page.click("#insp-close");
await page.waitForTimeout(500);

await page.screenshot({ path: path.join(OUT, "monitor-wall.png"), fullPage: false });
// A not-generated card: its GENERATE & RUN button must sit below the "NOT GENERATED YET" message, never on it.
const ngBoxes = await page.evaluate(() => {
  // The fixture has no not-generated app, so draw one with the real template and measure it in the live Monitor.
  const saved = monitorState.notGenerated;
  monitorState.notGenerated = [{ name: "demo", directory: "D:\models\demo" }];
  const host = document.createElement("div");
  host.className = "grid";
  host.id = "ng-probe";
  host.innerHTML = notGeneratedHtml();
  document.getElementById("screen-monitor").appendChild(host);
  const b = host.querySelector("[data-run-new]"), m = host.querySelector(".nosignal.flow");
  const out = b && m ? { buttonTop: b.getBoundingClientRect().top, messageBottom: m.getBoundingClientRect().bottom } : null;
  host.remove();
  monitorState.notGenerated = saved;
  return out;
});
check("monitor: a not-generated card has its message above GENERATE & RUN, not under it", ngBoxes !== null && ngBoxes.buttonTop >= ngBoxes.messageBottom, JSON.stringify(ngBoxes));
await axeScan("monitor");

// ---- The app workspace (NAV-3): choose the app ONCE ----------------------------------------------------
await page.click('.tabs .place[data-place="apps"]');
await page.waitForSelector("#app-list [data-ws-open]", { timeout: 3000 });
const hiddenBefore = await page.$$eval('.place-strip[data-place="apps"] .tab[data-ws]', (t) => t.every((x) => getComputedStyle(x).display === "none"));
check("before an app is chosen the app tabs are not offered", hiddenBefore, "");
await page.click("#app-list [data-ws-open]");
await page.waitForTimeout(400);
check("Open lands on the app's first tab", (await page.evaluate(() => window.__npdevCurrentScreen)) === "run", "");
check("the workspace bar names the chosen app", /auxscreen/.test(await page.textContent("#workspace-bar")) && !(await page.$eval("#workspace-bar", (b) => b.hidden)), "");
const WS_PICKERS = { run: "#run-app-picker", studio: "#studio-app-picker", browserai: "#browserai-app", prompter: "#prompter-app", dbio: "#dbio-app-picker", hosting: "#hosting-app-picker",
  scrap: "#scrap-app", gpuchecks: "#gpuchecks-app-picker", provenance: "#provenance-app-picker", packs: "#packs-app-picker" };
const wsProblems = [];
for (const [screen, sel] of Object.entries(WS_PICKERS)) {
  await page.click(`.place-strip:not([hidden]) .tab[data-screen="${screen}"]`);
  await page.waitForTimeout(350);
  const r = await page.evaluate((q) => {
    const el = document.querySelector(q);
    const shown = !!el && el.offsetParent !== null;
    return { value: el ? el.value : null, shown, main: document.querySelector("main").getAttribute("data-in-workspace") };
  }, sel);
  const ok = (screen === "run" || /auxscreen/i.test(String(r.value))) && !r.shown && r.main === "true";
  if (!ok) wsProblems.push(`${screen}: ${JSON.stringify(r)}`);
}
check("every app screen already has the chosen app and never shows its own picker", wsProblems.length === 0, wsProblems.join(" | "));
const runDir = await page.evaluate(async () => { await window.__npdevShowScreen("run"); return document.getElementById("run-app-dir").value; });
check("Start & stop uses the chosen app's folder", /auxscreen/i.test(runDir), runDir);
// Screen review wave 2: Edit leads with a plain request that Use a browser AI then carries out.
const editHandoff = await page.evaluate(async () => {
  await window.__npdevShowScreen("studio");
  const jsonFolded = !document.getElementById("studio-advanced").open;
  document.getElementById("studio-describe-text").value = "add a phone number to customers";
  document.getElementById("studio-describe-go").click();
  await new Promise((r) => setTimeout(r, 400));
  const change = document.getElementById("browserai-intent-change");
  return { jsonFolded, screen: window.__npdevCurrentScreen, ask: document.getElementById("browserai-ask").value, intentChange: change.checked };
});
// Item 9: every advanced screen (its group, or the Activity place) says so; the beginner screens do not.
const advancedNotes = await page.evaluate(async () => {
  const out = {};
  for (const id of ["provenance", "packs", "verification", "evals", "monitor", "jobs", "studio", "dbio", "hosting"]) {
    await window.__npdevShowScreen(id);
    out[id] = !!document.querySelector(`#screen-${id} > .advanced-note`);
  }
  await window.__npdevShowScreen("run");
  return out;
});
check("advanced screens carry the Advanced note and Edit, Data, Share and Ready-made parts do not",
  ["provenance", "verification", "evals", "monitor", "jobs"].every((k) => advancedNotes[k]) &&
  !advancedNotes.packs && !advancedNotes.studio && !advancedNotes.dbio && !advancedNotes.hosting, JSON.stringify(advancedNotes));
check("Edit folds the JSON editor and hands a described change to Use a browser AI, words filled in and 'change this app' chosen",
  editHandoff.jsonFolded && editHandoff.screen === "browserai" && editHandoff.ask === "add a phone number to customers" && editHandoff.intentChange, JSON.stringify(editHandoff));
// REG-356 B1 (Manager 0.13.45): when a change fails its check, Studio names only the real errors. An `info` diagnostic (a convention
// applied, an implicit id added) is a note and a warning is not a failure; a diagnostic with no severity counts as an error.
const studioFailed = await page.evaluate(async () => {
  window.__studioValidation = { status: "failed", diagnostics: [
    { severity: "info", message: "Field legacyCode declares no type; the model's convention typed it." },
    { severity: "warning", message: "Concept Order is missing a label." },
    { severity: "error", message: "Concept Order has no id." },
    { message: "A diagnostic with no severity is an error." }] };
  const applied = await studioApplyCandidate({ concepts: [] });
  const text = document.getElementById("studio-status").textContent;
  delete window.__studioValidation;
  return { applied, text };
});
check("Studio: a failed check lists the errors, not the info notes or the warnings",
  studioFailed.applied === false && /Concept Order has no id\./.test(studioFailed.text) && /no severity is an error/.test(studioFailed.text) &&
  !/convention typed it/.test(studioFailed.text) && !/missing a label/.test(studioFailed.text), JSON.stringify(studioFailed));
await page.click("#workspace-bar .ws-change");
await page.waitForTimeout(150);
check("Change app returns to the list", (await page.evaluate(() => window.__npdevCurrentScreen)) === "apps", "");
await page.click('.tabs .place[data-place="settings"]');
await page.waitForTimeout(150);
check("outside the workspace the pickers come back", (await page.evaluate(() => document.querySelector("main").getAttribute("data-in-workspace"))) === null, "");
await page.screenshot({ path: path.join(OUT, "workspace.png"), fullPage: false });

// ---- Use a browser AI (browser-AI relay F2/T2.2): the five steps against the CAPTURED relay answers ----------
// Nothing here is invented: every answer the shim returns is a file in NPDevManager/fixtures captured from the real
// `npdev ai relay` (a marker in the pasted text picks which). What this asserts is that the screen DRAWS what the CLI
// said -- one plain sentence per outcome, the preview from `preview` only, a box per warning that needs a yes, the
// copied text byte for byte -- and decides nothing else.
{
  // The sections after this one expect the workspace app the section before it chose: remember it, give it back.
  const keptApp = await page.evaluate(() => window.NPDevWorkspace.current());
  await page.evaluate(() => {
    window.NPDevWorkspace.clear();
    window.__clip = null;
    window.__relayStarts = []; window.__relayIngests = []; window.__relayApplies = []; window.__relayUndos = []; window.__relayAborts = [];
    window.__relayFileIngests = []; window.__pickCalls = 0; window.__pickAnswer = null;
    window.__watchStarts = []; window.__watchStops = 0; window.__watchStartAnswer = null; window.__watchSettingSets = [];
    window.__launchLog = []; window.__fireOpsDone = true; window.__npdevPollMs = 5; window.__probeQueue = null; window.__buildExit = 0; window.__startError = null; window.__opened = null;
    window.__applyAnswer = null;
    window.__extensionJava = true; // the first app made here has Java of its own
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText: async (t) => { window.__clip = t; } } });
    return window.__npdevShowScreen("browserai");
  });
  await page.waitForTimeout(400);
  // A clean start: the Edit hand-off check above left its request in the box and the workspace's app in the picker.
  await page.evaluate(() => {
    const picker = document.getElementById("browserai-app");
    picker.value = "";
    picker.dispatchEvent(new Event("change", { bubbles: true }));
    document.getElementById("browserai-ask").value = "";
  });
  const shown = (sel) => page.$eval(sel, (e) => !e.hidden && e.offsetParent !== null).catch(() => false);
  const text = (sel) => page.$eval(sel, (e) => e.textContent.trim()).catch(() => null);
  const fixtureNext = (name) => fixture(name).next.prompt;
  const settled = () => page.waitForFunction(() => {
    const t = (document.getElementById("browserai-launch").textContent || "").trim();
    return t && !/^(Preparing the app|Stopping the running app|Building the app|Starting the app)/.test(t) && !document.getElementById("browserai-rebuild").disabled;
  }, null, { timeout: 20000 }).then(() => page.waitForTimeout(50));
  check("browser AI: its tab is offered before any app is chosen (a new app needs none)",
    await page.$eval('.place-strip[data-place="apps"] .tab[data-screen="browserai"]', (t) => getComputedStyle(t).display !== "none"), "");
  check("browser AI: opens on step 1 only, as 'create a new app'",
    (await shown("#browserai-step-1")) && !(await shown("#browserai-step-2")) && !(await shown("#browserai-step-4")) &&
    (await page.$eval("#browserai-intent-create", (e) => e.checked)) && (await shown("#browserai-newname")), "");

  // REG-354 (owner, 2026-11-24): the code a browser AI added to the picked app is listed under the picker, one Remove
  // button per file; Remove asks first, names exactly that file to the Rust side and lists what is left.
  check("browser AI: no list of added code before an app is picked", !(await shown("#browserai-code")), "");
  const codeApp = await page.$eval("#browserai-app", (e) => [...e.options].map((o) => o.value).find((v) => v) || "");
  check("browser AI: the check has an app to pick", codeApp !== "", codeApp);
  await page.evaluate((app) => {
    window.__codeFiles = [
      { path: "web/hello.js", kind: "js-page", acceptedAt: "2026-11-24T10:00:00Z" },
      { path: "extensions/Greeter.java", kind: "java-extension", acceptedAt: "2026-11-24T10:05:00Z" } ];
    window.__codeRemovals = []; window.__removeCodeAnswer = null;
    window.__confirmAsked = []; window.__confirmAnswer = true; window.__realConfirm = window.confirm;
    window.confirm = (m) => { window.__confirmAsked.push(m); return window.__confirmAnswer; };
    const picker = document.getElementById("browserai-app");
    picker.value = app;
    picker.dispatchEvent(new Event("change", { bubbles: true }));
  }, codeApp);
  await page.waitForTimeout(300);
  check("browser AI: the added code is listed, one Remove button per file, each with its kind",
    (await shown("#browserai-code")) &&
    (await page.$$eval("#browserai-code-list li .ba-code-name", (n) => n.map((x) => x.textContent).join())) === "web/hello.js,extensions/Greeter.java" &&
    (await page.$$eval("#browserai-code-list li button", (b) => b.length)) === 2 &&
    /JavaScript page/.test(await text("#browserai-code-list li:nth-child(1)")) && /Java class/.test(await text("#browserai-code-list li:nth-child(2)")),
    String(await text("#browserai-code-list")));
  await page.evaluate(() => { window.__confirmAnswer = false; });
  await page.click("#browserai-code-list li:nth-child(1) button");
  await page.waitForTimeout(150);
  check("browser AI: Remove asks first, and 'no' removes nothing",
    (await page.evaluate(() => window.__confirmAsked.length)) === 1 && /web\/hello\.js/.test(await page.evaluate(() => window.__confirmAsked[0])) &&
    (await page.evaluate(() => window.__codeRemovals.length)) === 0 && (await page.$$eval("#browserai-code-list li", (l) => l.length)) === 2, "");
  await page.evaluate(() => { window.__confirmAnswer = true; });
  await page.click("#browserai-code-list li:nth-child(1) button");
  await page.waitForTimeout(300);
  const codeRemovals = await page.evaluate(() => window.__codeRemovals);
  check("browser AI: Remove names exactly that one file to the Rust side, says so, and lists what is left",
    codeRemovals.length === 1 && codeRemovals[0].path === "web/hello.js" && codeRemovals[0].appDir === codeApp &&
    /^Removed web\/hello\.js\./.test(await text("#browserai-code-status")) &&
    (await page.$$eval("#browserai-code-list li .ba-code-name", (n) => n.map((x) => x.textContent).join())) === "extensions/Greeter.java", String(await text("#browserai-code-status")));
  await page.evaluate(() => { window.__removeCodeAnswer = { ok: true, removed: ["extensions/Greeter.java"], missing: [], kept: [], javaExtensions: { "extensions/Greeter.java": { manifest: "removed", stillNamedBy: ["model.json"] } } }; });
  await page.click("#browserai-code-list li:nth-child(1) button");
  await page.waitForTimeout(300);
  check("browser AI: removing a Java class a flow still names says where, and the list empties and hides",
    /still names this class in model\.json/.test(await text("#browserai-code-status")) && !(await shown("#browserai-code")), String(await text("#browserai-code-status")));
  await page.evaluate(() => {
    window.confirm = window.__realConfirm; window.__codeFiles = [];
    const picker = document.getElementById("browserai-app");
    picker.value = "";
    picker.dispatchEvent(new Event("change", { bubbles: true }));
  });
  await page.waitForTimeout(150);
  check("browser AI: back on 'a new app' the list of added code is gone", !(await shown("#browserai-code")), "");
  await page.click("#browserai-continue");
  check("browser AI: Continue with nothing typed says what is missing, in a sentence",
    (await text("#browserai-step1-note")) === "Describe what you want first." && (await page.evaluate(() => window.__relayStarts.length)) === 0, String(await text("#browserai-step1-note")));
  await page.fill("#browserai-ask", "a small bike repair shop");
  await page.click("#browserai-continue");
  check("browser AI: a new app needs a name before anything is asked of the CLI",
    (await text("#browserai-step1-note")) === "Give the new app a name first." && (await page.evaluate(() => window.__relayStarts.length)) === 0, "");
  await page.fill("#browserai-newname", "../Bike shop");
  await page.click("#browserai-continue");
  check("browser AI: a name that is more than one plain name is refused here, and never reaches the CLI",
    /letters, numbers, spaces and dashes/.test(await text("#browserai-step1-note")) && (await page.evaluate(() => window.__relayStarts.length)) === 0, String(await text("#browserai-step1-note")));
  await page.fill("#browserai-newname", "Bike shop");
  await page.click("#browserai-continue");
  await page.waitForTimeout(250);
  const starts = await page.evaluate(() => window.__relayStarts);
  check("browser AI: Continue opens ONE conversation for a NEW app, with a folder-safe name",
    starts.length === 1 && starts[0].intent === "create" && starts[0].newAppName === "Bike-shop" && !starts[0].appDir && starts[0].ask === "a small bike repair shop" && starts[0].interview === false, JSON.stringify(starts));
  check("browser AI: step 2 is current with COPY, and step 1 is folded away",
    (await shown("#browserai-copy")) && !(await shown("#browserai-ask")) && (await text("#browserai-state-1")) === "Done" && (await text("#browserai-state-2")) === "Now", "");
  check("browser AI: 'See the text' holds the CLI's text as plain text",
    /^NPDEV-PROMPT /.test(await text("#browserai-prompt-text")), "");
  await page.click("#browserai-copy");
  await page.waitForTimeout(150);
  const clip = await page.evaluate(() => window.__clip);
  check("browser AI: COPY puts the CLI's text on the clipboard byte for byte and moves to step 3",
    clip === fixture("relay-prompt.json").prompt && (await shown("#browserai-paste")) && !(await shown("#browserai-copy")), `${(clip || "").length} chars`);
  check("browser AI: the copy is announced in a live region", (await text("#browserai-announce")) === "Copied. Now paste it into your AI and send it.", String(await text("#browserai-announce")));

  // the watchers (F3 T3.1 clipboard, T3.2 Downloads): on while step 3 is open, always with a notice and a way to stop it.
  // The page never reads the clipboard or the folder; the Rust side does, and these checks play it by firing the events it emits.
  const fireWatch = (name, payload) => page.evaluate(([n, p]) => { (window.__listeners[n] || []).forEach((f) => f({ payload: p })); }, [name, payload]);
  const WATCH_ON_TEXT = "NPDev is watching your clipboard and your Downloads folder for the AI's answer. Anything else you copy or save is ignored and forgotten.";
  const WATCH_CLIPBOARD_ONLY_TEXT = "NPDev is watching your clipboard for the AI's answer. Anything else you copy is ignored and forgotten.";
  const WATCH_FILES_ONLY_TEXT = "NPDev is watching your Downloads folder for the AI's answer. Any other file is ignored and forgotten.";
  check("browser AI: waiting for the answer starts the watcher for THIS conversation, and says so -- naming both places -- with a way to stop it",
    await page.evaluate(() => window.__watchStarts.length === 1 && window.__watchStarts[0].code === "ZWW4") &&
    (await shown("#browserai-watch-indicator")) && (await text("#browserai-watch-text")) === WATCH_ON_TEXT &&
    (await shown("#browserai-watch-stop")) && !(await shown("#browserai-watch-start")) &&
    (await page.$eval("#browserai-watch-indicator", (e) => e.getAttribute("role") === "status" && e.getAttribute("aria-live") === "polite")), JSON.stringify(await page.evaluate(() => window.__watchStarts)));
  // one place gives out: the notice names only the place still being read -- never a place that is not
  await fireWatch("relay-watch-state", { state: "on", code: "ZWW4", sources: ["clipboard"] });
  check("browser AI: when only the clipboard can be read the notice says only the clipboard",
    (await text("#browserai-watch-text")) === WATCH_CLIPBOARD_ONLY_TEXT && (await shown("#browserai-watch-stop")), String(await text("#browserai-watch-text")));
  await fireWatch("relay-watch-state", { state: "on", code: "ZWW4", sources: ["downloads"] });
  check("browser AI: when only the Downloads folder can be read the notice says only that",
    (await text("#browserai-watch-text")) === WATCH_FILES_ONLY_TEXT && (await shown("#browserai-watch-stop")), String(await text("#browserai-watch-text")));
  await fireWatch("relay-watch-state", { state: "error", code: "ZWW4", sources: [] });
  check("browser AI: when nothing can be watched it says so in words and leaves pasting as the way",
    (await text("#browserai-watch-text")) === "NPDev cannot watch for the AI's answer on this computer. Paste the answer below." && !(await shown("#browserai-watch-stop")) && (await page.getAttribute("#browserai-watch-indicator", "data-state")) === "error", String(await text("#browserai-watch-text")));
  await fireWatch("relay-watch-state", { state: "on", code: "ZWW4", sources: ["clipboard", "downloads"] });
  await fireWatch("relay-watch-state", { state: "error", code: "OTHER", sources: [] });
  check("browser AI: a watcher state for ANOTHER conversation changes nothing here", (await text("#browserai-watch-text")) === WATCH_ON_TEXT, "");
  await page.evaluate(() => { window.__relayStatuses = []; });
  await fireWatch("relay-answer", Object.assign({}, fixture("relay-ingest-truncated.json"), { source: "clipboard-watch", code: "OTHER" }));
  await page.waitForTimeout(150);
  check("browser AI: an answer the watcher found for ANOTHER conversation is not drawn", !(await shown("#browserai-outcome")) && (await text("#browserai-announce")) === "Copied. Now paste it into your AI and send it.", String(await text("#browserai-outcome")));
  await fireWatch("relay-answer", Object.assign({}, fixture("relay-ingest-truncated.json"), { source: "clipboard-watch", code: "ZWW4" }));
  await page.waitForTimeout(250);
  check("browser AI: an answer the watcher found is drawn as if it had been pasted, and the person is told where it came from",
    (await text("#browserai-outcome")) === "The answer was cut off. Copy this message so the AI sends it complete." && (await text("#browserai-announce")) === "Got the answer from your clipboard." &&
    (await page.evaluate(() => window.__relayStatuses.length)) === 1 && (await page.evaluate(() => window.__relayIngests.length)) === 0, String(await text("#browserai-outcome")));
  // the same result arriving from the Downloads watcher is drawn the same way, and says where it came from
  await fireWatch("relay-answer", Object.assign({}, fixture("relay-ingest-truncated.json"), { source: "downloads-watch", code: "ZWW4" }));
  await page.waitForTimeout(250);
  check("browser AI: an answer found in the Downloads folder is drawn as if it had been pasted, and the person is told it came from there",
    (await text("#browserai-outcome")) === "The answer was cut off. Copy this message so the AI sends it complete." && (await text("#browserai-announce")) === "Got the answer from your Downloads folder.", String(await text("#browserai-announce")));
  await page.click("#browserai-watch-stop");
  await page.waitForTimeout(150);
  check("browser AI: Stop watching stops the watcher and says it is not watching, with a way to start again",
    (await page.evaluate(() => window.__watchStops)) === 1 && (await text("#browserai-watch-text")) === "NPDev is not watching for the AI's answer. Paste the answer below." &&
    !(await shown("#browserai-watch-stop")) && (await shown("#browserai-watch-start")), String(await page.evaluate(() => window.__watchStops)));
  await page.click("#browserai-watch-start");
  await page.waitForTimeout(150);
  check("browser AI: Watch again asks for the watcher again",
    (await page.evaluate(() => window.__watchStarts.length)) === 2 && (await text("#browserai-watch-text")) === WATCH_ON_TEXT && (await shown("#browserai-watch-stop")), "");
  await page.evaluate(() => { window.__relayStatuses = []; window.__relayIngests = []; });

  // the other ways in (T2.3): Ctrl+V with nothing focused, the file dialog, a file dropped on the window. Each one
  // reaches the CLI as the SAME check as a typed paste, told apart only by how it arrived.
  const NEEDS_FIX_SENTENCE = "The AI made a mistake. Press Copy message, paste it in the same conversation, then bring the AI's new answer back here.";
  const TRUNCATED_SENTENCE = "The answer was cut off. Copy this message so the AI sends it complete.";
  const fireDrag = (name, paths) => page.evaluate(([n, p]) => { (window.__listeners[n] || []).forEach((f) => f({ payload: { paths: p, position: { x: 4, y: 4 } } })); }, [name, paths]);
  check("browser AI: step 3 offers a drop place, a Choose-a-file button and says Ctrl+V works",
    (await shown("#browserai-drop")) && (await text("#browserai-pick-file")) === "Choose a file" && /Ctrl\+V/.test(await text("#browserai-paste-hint")) &&
    (await page.$eval("#browserai-drop", (e) => e.getAttribute("role") === "group" && !!e.getAttribute("aria-labelledby"))), "");
  await page.evaluate(() => {
    document.activeElement && document.activeElement.blur();
    const dt = new DataTransfer();
    dt.setData("text/plain", "STUB-TRUNCATED pasted without focusing the box");
    document.body.dispatchEvent(new ClipboardEvent("paste", { clipboardData: dt, bubbles: true, cancelable: true }));
  });
  await page.waitForTimeout(250);
  check("browser AI: Ctrl+V anywhere on step 3 fills the box and checks it as a paste",
    await page.evaluate(() => { const i = window.__relayIngests.at(-1); return window.__relayIngests.length === 1 && i.source === "paste" && i.code === "ZWW4" && i.text.startsWith("STUB-TRUNCATED pasted"); }) &&
    (await page.$eval("#browserai-paste", (e) => e.value)).startsWith("STUB-TRUNCATED pasted") && (await text("#browserai-outcome")) === TRUNCATED_SENTENCE, String(await text("#browserai-outcome")));
  await page.evaluate(() => {
    const dt = new DataTransfer();
    dt.setData("text/plain", "STUB-TRUNCATED into another box");
    document.getElementById("browserai-ask").dispatchEvent(new ClipboardEvent("paste", { clipboardData: dt, bubbles: true, cancelable: true }));
  });
  await page.waitForTimeout(150);
  check("browser AI: a paste into some OTHER box is left alone (only unfocused Ctrl+V is taken)",
    (await page.evaluate(() => window.__relayIngests.length)) === 1, "");
  await page.evaluate(() => { window.__pickAnswer = ["D:\\Downloads\\STUB-NEEDS-FIX-answer.json"]; });
  await page.click("#browserai-pick-file");
  await page.waitForTimeout(250);
  check("browser AI: Choose a file hands the picked path to the CLI as a file-picker answer for this conversation",
    await page.evaluate(() => { const i = window.__relayFileIngests.at(-1); return window.__relayFileIngests.length === 1 && i.code === "ZWW4" && i.source === "file-picker" && i.files.length === 1 && /STUB-NEEDS-FIX-answer\.json$/.test(i.files[0]); }) &&
    (await text("#browserai-outcome")) === NEEDS_FIX_SENTENCE, String(await text("#browserai-outcome")));
  await page.evaluate(() => { window.__pickAnswer = []; });
  await page.click("#browserai-pick-file");
  await page.waitForTimeout(150);
  check("browser AI: cancelling the file dialog checks nothing and says nothing",
    (await page.evaluate(() => window.__pickCalls)) === 2 && (await page.evaluate(() => window.__relayFileIngests.length)) === 1 && (await text("#browserai-outcome")) === NEEDS_FIX_SENTENCE, "");
  await fireDrag("tauri://drag-enter", ["D:\\Downloads\\STUB-TRUNCATED-answer.txt"]);
  check("browser AI: a file held over the window changes the drop place in words and in its look, not by colour alone",
    (await page.getAttribute("#browserai-drop", "data-over")) === "true" && (await text("#browserai-drop-label")) === "Drop the file now", String(await text("#browserai-drop-label")));
  await fireDrag("tauri://drag-leave", []);
  check("browser AI: moving the file away puts the drop place back",
    (await page.getAttribute("#browserai-drop", "data-over")) === "false" && (await text("#browserai-drop-label")) === "Or drop the file the AI made here", "");
  await fireDrag("tauri://drag-enter", ["x"]);
  await fireDrag("tauri://drag-drop", ["D:\\Downloads\\STUB-TRUNCATED-answer.txt", "D:\\Downloads\\second.json"]);
  await page.waitForTimeout(250);
  check("browser AI: dropping files on the window hands ALL their paths to the CLI as a drop answer",
    await page.evaluate(() => { const i = window.__relayFileIngests.at(-1); return window.__relayFileIngests.length === 2 && i.code === "ZWW4" && i.source === "drop" && i.files.length === 2 && /second\.json$/.test(i.files[1]); }) &&
    (await text("#browserai-outcome")) === TRUNCATED_SENTENCE && (await page.getAttribute("#browserai-drop", "data-over")) === "false", String(await text("#browserai-outcome")));

  // step 3 open with its drop place and an outcome showing: measured on its own (the later scan sees step 3 folded)
  const step3Axe = await axeScan("browserai-step3");
  delete a11yMeasured["browserai-step3"];
  const step3Bad = Object.values(step3Axe.counts).reduce((a, b) => a + b, 0);
  check("browser AI: step 3 with its drop place has no accessibility violations", step3Bad === 0, JSON.stringify(step3Axe.targets).slice(0, 400));

  // an answer that is not ready: one sentence, one button, and the button copies the CLI's message
  await page.fill("#browserai-paste", "STUB-TRUNCATED half an answer");
  await page.click("#browserai-check");
  await page.waitForTimeout(200);
  check("browser AI: a cut-off answer is one plain sentence with a Copy message button",
    (await text("#browserai-outcome")) === "The answer was cut off. Copy this message so the AI sends it complete." && (await text("#browserai-outcome-button")) === "Copy message", String(await text("#browserai-outcome")));
  check("browser AI: the check asked about THIS conversation, with the pasted text",
    await page.evaluate(() => { const i = window.__relayIngests.at(-1); return i.code === "ZWW4" && i.text.startsWith("STUB-TRUNCATED"); }), "");
  await page.click("#browserai-outcome-button");
  await page.waitForTimeout(150);
  check("browser AI: Copy message copies the CLI's own message and clears the box for the next answer",
    (await page.evaluate(() => window.__clip)) === fixtureNext("relay-ingest-truncated.json") && (await page.$eval("#browserai-paste", (e) => e.value)) === "", "");
  await page.fill("#browserai-paste", "STUB-NEEDS-FIX");
  await page.click("#browserai-check");
  await page.waitForTimeout(200);
  check("browser AI: mistakes the AI made are one sentence and the message to send back",
    (await text("#browserai-outcome")) === "The AI made a mistake. Press Copy message, paste it in the same conversation, then bring the AI's new answer back here." && (await text("#browserai-outcome-button")) === "Copy message", String(await text("#browserai-outcome")));
  await page.fill("#browserai-paste", "");
  await page.click("#browserai-check");
  check("browser AI: checking an empty box says to paste first", (await text("#browserai-outcome")) === "Paste the AI's answer first.", "");

  // T2.5 -- which text each button copies, and the rounds so far. The captured answers carry only the same-chat
  // message, so these results are the captured cut-off one with its `next` (and outcome) replaced, the two texts made
  // different on purpose: a button that copied the wrong one could not pass by accident.
  const FRESH_TEXT = "NPDEV-PROMPT ZWW4-4\nFRESH-CHAT-TEXT the whole request again, for a new conversation";
  const SAME_TEXT = "NPDEV-PROMPT ZWW4-4\nSAME-CHAT-TEXT only the correction";
  const answerWith = (outcome, messageId, next) => page.evaluate(([o, m, n]) => {
    window.__ingestAnswer = Object.assign({}, window.__FIXTURES__.relay.truncated, { outcome: o, next: Object.assign({ kind: "copy-prompt", messageId: m }, n) });
  }, [outcome, messageId, next]);
  const askAndCopy = async () => {
    await page.fill("#browserai-paste", "anything: the stub answers with what the check set");
    await page.click("#browserai-check");
    await page.waitForTimeout(200);
    const sentence = await text("#browserai-outcome");
    const button = await text("#browserai-outcome-button");
    await page.evaluate(() => { window.__clip = null; });
    if (button) { await page.click("#browserai-outcome-button"); await page.waitForTimeout(120); }
    return { sentence, button, clip: await page.evaluate(() => window.__clip) };
  };
  await answerWith("TRUNCATED", "TRUNCATED", { prompt: SAME_TEXT, freshChatPrompt: FRESH_TEXT });
  const sameChat = await askAndCopy();
  check("browser AI: a cut-off answer's button copies the short message for the SAME conversation, not the fresh-chat text",
    sameChat.button === "Copy message" && sameChat.clip === SAME_TEXT, JSON.stringify(sameChat));
  await answerWith("LIMIT_REACHED", "LIMIT_REACHED", { prompt: SAME_TEXT, freshChatPrompt: FRESH_TEXT });
  const limit = await askAndCopy();
  check("browser AI: 'Take it to another AI' copies the text for a NEW conversation",
    limit.sentence === "Your AI reached its free limit. Take this conversation to another AI, or try again later." && limit.button === "Take it to another AI" && limit.clip === FRESH_TEXT, JSON.stringify(limit));
  await answerWith("NEEDS_FIX", "GOING_IN_CIRCLES", { prompt: SAME_TEXT, freshChatPrompt: FRESH_TEXT });
  const circles = await askAndCopy();
  check("browser AI: going in circles is one sentence, and its button copies the text for a NEW conversation",
    circles.sentence === "This AI is going in circles. Start a new conversation or try another AI — the text is ready." && circles.button === "Copy for a new conversation" && circles.clip === FRESH_TEXT, JSON.stringify(circles));
  await answerWith("LIMIT_REACHED", "LIMIT_REACHED", { prompt: SAME_TEXT });
  const noFresh = await askAndCopy();
  check("browser AI: a result with no separate fresh-chat text still gives the button the message it has",
    noFresh.clip === SAME_TEXT, JSON.stringify(noFresh));

  // the rounds so far come from the CLI's own record (relay status) and are drawn, never worked out here
  check("browser AI: each checked answer asks the CLI for the rounds of THIS conversation",
    await page.evaluate(() => window.__relayStatuses.length >= 4 && window.__relayStatuses.every((s) => s.code === "ZWW4")), "");
  check("browser AI: before any round has an answer, there is no history list",
    !(await shown("#browserai-rounds-wrap")), "");
  await page.evaluate(() => {
    window.__statusAnswer = Object.assign({}, window.__FIXTURES__.relay.status, {
      session: Object.assign({}, window.__FIXTURES__.relay.status.session, {
        round: 3,
        rounds: [
          { round: 1, promptKind: "round1", outcome: "TRUNCATED" },
          { round: 2, promptKind: "same-chat", outcome: "NEEDS_FIX" },
          { round: 3, promptKind: "fresh-chat" },
        ],
      }),
    });
  });
  await answerWith("NEEDS_FIX", "GOING_IN_CIRCLES", { prompt: SAME_TEXT, freshChatPrompt: FRESH_TEXT });
  await askAndCopy();
  const rounds = await page.$$eval("#browserai-rounds li", (l) => l.map((x) => ({
    text: x.textContent.replace(/\s+/g, " ").trim(), current: x.getAttribute("aria-current"), markHidden: x.querySelector(".ba-mark").getAttribute("aria-hidden") })));
  check("browser AI: the rounds so far are listed in order, each with a mark and words",
    (await shown("#browserai-rounds-wrap")) && (await text("#browserai-rounds-title")) === "The conversation so far" && rounds.length === 3 &&
    /Round 1.*cut off/.test(rounds[0].text) && /Round 2.*mistakes to fix/.test(rounds[1].text) && rounds.every((r) => r.markHidden === "true"), JSON.stringify(rounds));
  check("browser AI: the round still waiting for its answer says so and is the current step; a new conversation is named",
    /Round 3.*new conversation.*waiting for the answer/.test(rounds[2].text) && rounds[2].current === "step" && rounds[0].current === null && rounds[1].current === null, JSON.stringify(rounds));
  const roundsAxe = await axeScan("browserai-step3-rounds");
  delete a11yMeasured["browserai-step3-rounds"];
  check("browser AI: step 3 with the rounds list has no accessibility violations",
    Object.values(roundsAxe.counts).reduce((a, b) => a + b, 0) === 0, JSON.stringify(roundsAxe.targets).slice(0, 400));
  await page.evaluate(() => { window.__statusFails = true; });
  await answerWith("TRUNCATED", "TRUNCATED", { prompt: SAME_TEXT, freshChatPrompt: FRESH_TEXT });
  const noStatus = await askAndCopy();
  check("browser AI: if the rounds cannot be read, the sentence and its button still work",
    noStatus.sentence === "The answer was cut off. Copy this message so the AI sends it complete." && noStatus.clip === SAME_TEXT, JSON.stringify(noStatus));
  await page.evaluate(() => { window.__statusFails = false; window.__statusAnswer = null; window.__ingestAnswer = null; });

  // a ready answer for a NEW app: the preview is the CLI's sentences, no box to tick, Apply with a place to keep it
  await page.fill("#browserai-paste", "STUB-CREATE");
  await page.click("#browserai-check");
  await page.waitForTimeout(250);
  const createPreview = await page.$$eval("#browserai-preview li", (l) => l.map((x) => x.textContent.replace(/^\S\s*/, "").trim()));
  check("browser AI: a ready answer opens step 4 with the CLI's own sentences, and nothing else",
    (await shown("#browserai-step-4")) && createPreview[0] === "A new app with 2 kinds of records and 7 fields." && createPreview.length === fixture("relay-ingest-ready-create.json").preview.sentences.length, JSON.stringify(createPreview));
  check("browser AI: step 4 asks for no tick when the CLI asked for none",
    (await page.$$eval("#browserai-confirms input", (b) => b.length)) === 0 && !(await page.$eval("#browserai-apply", (b) => b.disabled)), "");
  check("browser AI: a ready answer ends the watching -- the notice goes and the watcher is stopped",
    !(await shown("#browserai-watch-indicator")) && (await page.evaluate(() => window.__watchStops)) >= 2, String(await page.evaluate(() => window.__watchStops)));

  // the Settings switch (the box lives on the AI settings screen; clicking it needs no screen change)
  check("Settings: the watching switch starts ticked (on is the default), names the clipboard AND the Downloads folder, and says what it does",
    (await page.$eval("#relay-watch-setting-box", (b) => b.checked)) && /clipboard and the Downloads folder/.test(await page.$eval("#relay-watch-setting .ba-field", (l) => l.textContent)) &&
    /forgets everything else you copy or save/.test(await text("#relay-watch-setting-hint")) && /never moves or deletes one/.test(await text("#relay-watch-setting-hint")), "");
  await page.evaluate(() => document.getElementById("relay-watch-setting-box").click());
  await page.waitForTimeout(150);
  check("Settings: turning the switch off is saved and shown",
    await page.evaluate(() => window.__watchSettingSets.length === 1 && window.__watchSettingSets[0].enabled === false) && !(await page.$eval("#relay-watch-setting-box", (b) => b.checked)), "");
  await page.evaluate(() => document.getElementById("relay-watch-setting-box").click());
  await page.waitForTimeout(150);
  check("Settings: turning it back on is saved and shown",
    await page.evaluate(() => window.__watchSettingSets.length === 2 && window.__watchSettingSets[1].enabled === true) && (await page.$eval("#relay-watch-setting-box", (b) => b.checked)), "");
  await page.evaluate(() => {
    window.__applyAnswer = Object.assign({}, window.__FIXTURES__.relay.apply, { created: true, backupPath: null, intent: "create", appDir: "/home/you/NPDev/Apps/Bike-shop" });
    window.__probeQueue = ["stopped", "running"]; // not up yet on the first look, up on the second
  });
  await page.click("#browserai-apply");
  await page.waitForTimeout(300);
  const createApply = await page.evaluate(() => window.__relayApplies);
  check("browser AI: Apply sends the conversation, no ticks, and the folder NPDev already keeps apps in",
    createApply.length === 1 && createApply[0].code === "ZWW4" && createApply[0].confirmed.length === 0 && createApply[0].parentDir === "D:\\WorkSpace\\NPDev\\Build", JSON.stringify(createApply));
  check("browser AI: a new app is generated, built and started in that order, in ITS generated folder (never the model folder)",
    JSON.stringify(await page.evaluate(() => window.__launchLog)) === JSON.stringify([
      "generate:/home/you/NPDev/Apps/Bike-shop-app", "run:build-finalapp:/home/you/NPDev/Apps/Bike-shop-app", "start:/home/you/NPDev/Apps/Bike-shop-app"]),
    JSON.stringify(await page.evaluate(() => window.__launchLog)));
  check("browser AI: once the app answers, it says so and offers to open it",
    (await text("#browserai-launch")) === "Your app is running." && (await shown("#browserai-open")) && !(await shown("#browserai-rebuild")) && !(await shown("#browserai-see-run")), String(await text("#browserai-launch")));
  check("browser AI: an app with Java of its own says that this computer does not block it",
    await shown("#browserai-extension-java"), "");
  await page.evaluate(() => { window.__extensionJava = false; });
  await page.click("#browserai-open");
  await page.waitForTimeout(100);
  check("browser AI: Open the app opens the address the Monitor reports for it", (await page.evaluate(() => window.__opened)) === "http://localhost:8411", String(await page.evaluate(() => window.__opened)));
  check("browser AI: a created app ends on 'Show my apps', with no Undo offered for it",
    (await text("#browserai-progress")) === "Done. Your new app was created." && (await shown("#browserai-go-apps")) && !(await shown("#browserai-undo")) && !(await shown("#browserai-rebuild")), String(await text("#browserai-progress")));

  // start over keeps the request; then CHANGE an app: a rename needs the person's explicit yes (a removal is not offered at all: REG-320)
  await page.click("#browserai-again");
  check("browser AI: asking for something else returns to step 1 with the request still there",
    (await shown("#browserai-ask")) && (await page.$eval("#browserai-ask", (e) => e.value)) === "a small bike repair shop", "");
  await fireDrag("tauri://drag-drop", ["D:\\x\\STUB-CREATE.json"]);
  await page.waitForTimeout(150);
  check("browser AI: a file dropped when no conversation is waiting for it goes nowhere and says where to drop it",
    (await page.evaluate(() => window.__relayFileIngests.length)) === 2 && (await text("#browserai-announce")) === "Drop the file in step 3, after you have asked your AI.", String(await text("#browserai-announce")));
  await page.evaluate(() => {
    window.__relayStarts = []; window.__relayApplies = []; window.__relayUndos = []; window.__relayAborts = [];
    window.__applyAnswer = null; window.__launchLog = [];
    window.__probeQueue = ["running", "stopped", "running"]; // the app is up when the change lands; down once stopped; up again at the end
    const p = document.getElementById("browserai-app");
    const opt = [...p.options].find((o) => /auxscreen/i.test(o.textContent));
    if (opt) { p.value = opt.value; p.dispatchEvent(new Event("change", { bubbles: true })); }
  });
  check("browser AI: picking an app means 'change this app'",
    (await page.$eval("#browserai-intent-change", (e) => e.checked)) && !(await shown("#browserai-newname")), "");
  await page.fill("#browserai-ask", "drop the first name");
  await page.check("#browserai-interview");
  await page.click("#browserai-continue");
  await page.waitForTimeout(250);
  const changeStart = await page.evaluate(() => window.__relayStarts);
  check("browser AI: a change is started for the picked app, and 'let the AI ask me questions' is passed on",
    changeStart.length === 1 && changeStart[0].intent === "change" && /auxscreen/i.test(changeStart[0].appDir) && !changeStart[0].newAppName && changeStart[0].interview === true, JSON.stringify(changeStart));
  // REG-321: an answer that removes a field, for an app we know the folder of, is finished here through the guarded upgrade:
  // the boxes are real (the person ticks the removal), Apply goes to relay_apply_removal with that exact code, and the
  // plain relay_apply (which would leave the app to rebuild itself into a schema refusal) is never called.
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-REMOVAL");
  await page.click("#browserai-check");
  await page.waitForTimeout(250);
  const removalBoxes = await page.$$eval("#browserai-confirms label", (l) => l.length);
  check("browser AI: a removal in a change to a known app is NOT declined -- it has a box to tick and an Apply, and no 'cannot' sentence",
    removalBoxes === 1 && (await shown("#browserai-apply")) && (await page.$eval("#browserai-apply", (b) => b.disabled)) && !(await shown("#browserai-blocked")) &&
    /puts everything back/.test(await text("#browserai-apply-note")), String(await text("#browserai-apply-note")));
  await page.evaluate(() => { window.__relayRemovals = []; window.__relayApplies = []; window.__launchLog = []; });
  await page.check("#browserai-confirms input");
  await page.click("#browserai-apply");
  await page.waitForTimeout(300);
  const removals = await page.evaluate(() => window.__relayRemovals);
  check("browser AI: Apply on a removal sends the ticked code and the app's folder to relay_apply_removal, and never calls relay_apply",
    removals.length === 1 && removals[0].confirmed.join() === "REMOVAL:field:Customer.firstName" && /auxscreen/i.test(removals[0].appDir) && (await page.evaluate(() => window.__relayApplies.length)) === 0, JSON.stringify(removals));
  check("browser AI: a finished removal says the data is in a copy, the app is already running (nothing is rebuilt again), Open is offered and Undo is not",
    (await text("#browserai-progress")) === "Done. The change is in your app, and your data from before it is saved in a copy." && (await shown("#browserai-open")) && !(await shown("#browserai-undo")) &&
    (await page.evaluate(() => window.__launchLog.length)) === 0, String(await text("#browserai-progress")));
  // the upgrade that did not finish: the app and the model are back as they were (Rust undid the model), one sentence says so
  const pickChange = async () => {
    await page.evaluate(() => {
      window.__relayStarts = []; window.__relayApplies = []; window.__relayUndos = []; window.__relayRemovals = []; window.__launchLog = [];
      window.__relayAborts = []; // the removal conversations above gave themselves up; the abort counts below are about the rename flow
      const p =document.getElementById("browserai-app");
      const opt = [...p.options].find((o) => /auxscreen/i.test(o.textContent));
      if (opt) { p.value = opt.value; p.dispatchEvent(new Event("change", { bubbles: true })); }
    });
    await page.fill("#browserai-ask", "drop the first name");
    await page.click("#browserai-continue");
    await page.waitForTimeout(250);
  };
  // A finished conversation ends by itself when the person picks an app: no "Ask for something else" first (REG-321 real-window feedback).
  await page.evaluate(() => {
    const p = document.getElementById("browserai-app");
    const opt = [...p.options].find((o) => /auxscreen/i.test(o.textContent));
    if (opt) { p.value = opt.value; p.dispatchEvent(new Event("change", { bubbles: true })); }
  });
  await page.waitForTimeout(200);
  const stepStates = await page.evaluate(() => [1, 2, 3, 4, 5].map((n) => document.getElementById("browserai-step-" + n).dataset.state).join(","));
  check("browser AI: picking an app after a finished conversation opens step 1 again by itself (no 'Ask for something else' needed)",
    stepStates === "current,todo,todo,todo,todo" && (await shown("#browserai-intent-change")), stepStates);
  await pickChange();
  await page.evaluate(() => { window.__removalAnswer = { ok: false, error: "upgrade-rolled-back", undone: true, upgrade: { ok: false, outcome: "ROLLED_BACK" } }; });
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-REMOVAL");
  await page.click("#browserai-check");
  await page.waitForTimeout(250);
  await page.check("#browserai-confirms input");
  await page.click("#browserai-apply");
  await page.waitForTimeout(300);
  check("browser AI: a removal the upgrade rolled back says everything was put back, offers no Open or Undo, and leaves Apply to try again",
    (await text("#browserai-apply-note")) === "The app could not start with this change, so NPDev put everything back as it was. Nothing was changed." &&
    (await page.$eval("#browserai-apply-note", (e) => e.classList.contains("bad"))) && !(await shown("#browserai-open")), String(await text("#browserai-apply-note")));
  await page.evaluate(() => { window.__removalAnswer = null; document.getElementById("browserai-else").click(); });
  await page.waitForTimeout(200);
  await pickChange();
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-RENAME");
  await page.click("#browserai-check");
  await page.waitForTimeout(250);
  const boxes =await page.$$eval("#browserai-confirms label", (l) => l.map((x) => x.textContent.replace(/^\s*⚠\s*/, "").trim()));
  check("browser AI: a rename shows the CLI's warning as a box to tick, and Apply waits for it",
    boxes.length === 1 && boxes[0] === "In Customer, the field First name is renamed to Given name. The data is kept." && (await page.$eval("#browserai-apply", (b) => b.disabled)) &&
    (await shown("#browserai-apply")) && !(await shown("#browserai-blocked")), JSON.stringify(boxes));
  // the richest state (a folded step 1-3, a warning box, the AI's words under See details): measured for accessibility here
  await axeScan("browserai");
  await page.check("#browserai-confirms input");
  check("browser AI: ticking the box enables Apply", !(await page.$eval("#browserai-apply", (b) => b.disabled)), "");
  await page.click("#browserai-apply");
  await page.waitForTimeout(300);
  const changeApply = await page.evaluate(() => window.__relayApplies);
  check("browser AI: Apply names exactly the warning that was ticked, and no folder (the app exists)",
    changeApply.length === 1 && changeApply[0].confirmed.join() === "RENAME:field:Customer.firstName>givenName" && !changeApply[0].parentDir, JSON.stringify(changeApply));
  const changeLog = await page.evaluate(() => window.__launchLog);
  check("browser AI: an app without Java of its own says nothing about it", !(await shown("#browserai-extension-java")), "");
  check("browser AI: a RUNNING app that is changed is stopped, generated, built, then started -- stopped BEFORE it is generated, since it holds its files (the real window failed on this)",
    changeLog.length === 4 && changeLog.map((l) => l.split(":")[0]).join() === "stop,generate,run,start" && changeLog.every((l) => /auxscreen$/i.test(l)), JSON.stringify(changeLog));
  check("browser AI: a changed app ends with the change in, the app running, Open the app and Undo",
    (await text("#browserai-progress")) === "Done. The change is in your app." && (await text("#browserai-launch")) === "Your app is running." &&
    (await shown("#browserai-open")) && (await shown("#browserai-undo")) && !(await shown("#browserai-rebuild")) && !(await shown("#browserai-go-apps")), String(await text("#browserai-launch")));
  await page.click("#browserai-undo");
  await page.waitForTimeout(250);
  check("browser AI: Undo asks the CLI for this conversation and says so in a sentence",
    (await page.evaluate(() => window.__relayUndos.length)) === 1 && (await text("#browserai-progress")) === "Undone. Your app is as it was before." && !(await shown("#browserai-undo")), String(await text("#browserai-progress")));
  check("browser AI: after Undo the running app still has the change, so Update the app now is offered and says why",
    (await shown("#browserai-rebuild")) && (await text("#browserai-launch")) === "The app still shows the change until you update it.", String(await text("#browserai-launch")));

  // what goes wrong while the app is made ready: one sentence each, the reason under 'See what happened', a way to try again
  await page.evaluate(() => { window.__launchLog = []; window.__buildExit = 2; window.__probeQueue = ["stopped"]; });
  await page.click("#browserai-rebuild");
  await page.waitForTimeout(300);
  check("browser AI: a build that fails says so, keeps the reason (exit code and log) under 'See what happened', and offers another try",
    (await text("#browserai-launch")) === "The app could not be built." && (await page.$eval("#browserai-launch", (e) => e.classList.contains("bad"))) &&
    /exit code 2/.test(await text("#browserai-launch-prose")) && /ops-build\.log/.test(await text("#browserai-launch-prose")) &&
    (await shown("#browserai-launch-details")) && (await shown("#browserai-rebuild")) && (await shown("#browserai-see-run")) && !(await shown("#browserai-open")) &&
    (await page.evaluate(() => window.__launchLog.every((l) => !l.startsWith("start:")))), String(await text("#browserai-launch")));
  check("browser AI: a failed build offers 'Ask the AI to fix this', with the sentence that says what leaves the computer and what is removed first",
    (await shown("#browserai-fix")) && (await text("#browserai-fix")) === "Ask the AI to fix this" && (await shown("#browserai-fix-note")) &&
    /after NPDev has removed passwords and folder names/.test(await text("#browserai-fix-note")) &&
    (await page.evaluate(() => window.__fixAsked.at(-1))) === "build", String(await text("#browserai-fix-note")));
  // a failed run that left no log (Rust says so) is not offered the button: the failure sentence and the other buttons stay
  await page.evaluate(() => { window.__fixAvailable = false; window.__launchLog = []; window.__buildExit = 2; window.__probeQueue = ["stopped"]; });
  await page.click("#browserai-rebuild");
  await page.waitForTimeout(300);
  check("browser AI: a failed build with no log to send has no 'Ask the AI to fix this' and no sentence about it, and the rest of the failure is unchanged",
    !(await shown("#browserai-fix")) && !(await shown("#browserai-fix-note")) && (await text("#browserai-launch")) === "The app could not be built." && (await shown("#browserai-rebuild")), "");
  // REG-355: the platform refuses a Java class the AI wrote while generating the app. The generator's error arrives inside its log with a
  // stack trace; the window must say it as one sentence naming the file and what it used, and keep the trace out of sight.
  await page.evaluate(() => {
    window.__generateError = "npdev generate app failed: [2/4] compiling the model ... Exception in thread \"main\" java.lang.IllegalStateException: Forbidden Java source use in extensions/Greeter.java: forbidden method call Thread.sleep; forbidden identifier Thread at com.npdev.generator.emitters.TrustedJavaSourcePolicy.validate(TrustedJavaSourcePolicy.java:85) at x";
    window.__launchLog = []; window.__probeQueue = ["stopped"];
  });
  await page.click("#browserai-rebuild");
  await page.waitForTimeout(300);
  check("browser AI: a Java class the platform refuses is explained in one sentence (file and reasons), with no stack trace, and Undo is the way out",
    (await text("#browserai-launch")) === "The platform refused the Java class the AI wrote." &&
    /^extensions\/Greeter\.java uses something a flow class may not use: forbidden method call Thread\.sleep; forbidden identifier Thread\. Press Undo/.test(await text("#browserai-launch-prose")) &&
    !/Exception in thread|at com\.npdev|TrustedJavaSourcePolicy/.test(await text("#browserai-launch-prose")) &&
    (await page.$eval("#browserai-launch", (e) => e.classList.contains("bad"))) && (await shown("#browserai-rebuild")) && !(await shown("#browserai-fix")) &&
    (await page.evaluate(() => window.__launchLog.every((l) => !l.startsWith("run:") && !l.startsWith("start:")))), String(await text("#browserai-launch-prose")));
  await page.evaluate(() => { window.__generateError = null; });
  await page.evaluate(() => { window.__fixAvailable = true; window.__launchLog = []; window.__buildExit = 2; window.__probeQueue = ["stopped"]; });
  await page.click("#browserai-rebuild");
  await page.waitForTimeout(300);
  // the failure state is the richest on step 5 (a bad line, the reason under See what happened, three buttons): measured on its own
  await page.evaluate(() => { document.getElementById("browserai-launch-details").open = true; });
  const failAxe = await axeScan("browserai-failed");
  delete a11yMeasured["browserai-failed"];
  check("browser AI: step 5 after a failed build has no accessibility violations", Object.values(failAxe.counts).reduce((a, b) => a + b, 0) === 0, JSON.stringify(failAxe.targets).slice(0, 400));
  await page.evaluate(() => { window.__buildExit = 0; window.__startError = "port 8080 is already in use"; });
  await page.click("#browserai-rebuild");
  await page.waitForTimeout(300);
  check("browser AI: an app that will not start says so with the reason, and does not wait for it",
    (await text("#browserai-launch")) === "The app could not be started." && /port 8080/.test(await text("#browserai-launch-prose")) && (await shown("#browserai-rebuild")), String(await text("#browserai-launch")));
  check("browser AI: an app that could not even be started has no 'Ask the AI to fix this' (no fresh log of its own to learn from)",
    !(await shown("#browserai-fix")) && !(await shown("#browserai-fix-note")), "");
  await page.evaluate(() => { window.__startError = null; window.__probeQueue = ["stopped"]; });
  await page.click("#browserai-rebuild");
  await settled();
  check("browser AI: an app that starts but never answers says where to look, with the app's own words about why",
    (await text("#browserai-launch")) === "The app was started but has not answered yet. Look at it in Running apps." && /127\.0\.0\.1:8411/.test(await text("#browserai-launch-prose")) && (await shown("#browserai-see-run")), String(await text("#browserai-launch")));
  check("browser AI: an app that started but never answered offers 'Ask the AI to fix this' from the app's own log",
    (await shown("#browserai-fix")) && (await page.evaluate(() => window.__fixAsked.at(-1))) === "start", String(await page.evaluate(() => window.__fixAsked.at(-1))));
  // another app holds the port (two generated apps share 8080 by default): one plain sentence, not a three-minute wait
  const clash = { health: "port-conflict", healthDetail: "PID 4242 holds port 8411 but its command line does not mention this app -- this app is NOT the one serving." };
  // a clash that lasts is reported, and only after it has lasted
  await page.evaluate((c) => { window.__npdevConflictMs = 100; window.__probeQueue = ["stopped", c]; }, clash);
  const clashStart = Date.now();
  await page.click("#browserai-rebuild");
  await settled();
  const clashTook = Date.now() - clashStart;
  check("browser AI: a clash that lasts is reported, no sooner than the time it has to last", clashTook >= 100, String(clashTook));
  check("browser AI: an app whose port another app holds says so in plain words, with the app's own words under the details, and offers another try",
    (await text("#browserai-launch")) === "Another app is already using this app's address, so it could not start. Stop the other app in Running apps, then try again." &&
    /PID 4242 holds port 8411/.test(await text("#browserai-launch-prose")) && (await shown("#browserai-rebuild")) && (await shown("#browserai-see-run")), String(await text("#browserai-launch")));
  check("browser AI: a port held by another app is not a fault to ask an AI about -- no 'Ask the AI to fix this'", !(await shown("#browserai-fix")) && !(await shown("#browserai-fix-note")), "");
  await page.evaluate(() => { window.__npdevConflictMs = null; window.__launchLog = []; window.__probeQueue = ["running", "stopped"]; }); // up when asked, down once stopped, then never answers
  await page.click("#browserai-rebuild");
  await settled();
  check("browser AI: trying again on a NEW app that is running stops it first -- before it is generated again, as for a change",
    (await page.evaluate(() => window.__launchLog)).map((l) => l.split(":")[0]).join() === "stop,generate,run,start", JSON.stringify(await page.evaluate(() => window.__launchLog)));
  await page.evaluate(() => { window.__probeQueue = ["stopped"]; });
  await page.click("#browserai-rebuild");
  await settled();
  await page.click("#browserai-see-run");
  await page.waitForTimeout(250);
  check("browser AI: 'See it in Running apps' goes to the Monitor", (await page.evaluate(() => window.__npdevCurrentScreen)) === "monitor", "");
  // not up yet, a clash that clears by itself (the other app was only just being stopped) -- never reported, the app just comes up
  await page.evaluate((c) => { window.__npdevConflictMs = 100000; window.__probeQueue = ["stopped", c, c, "running"]; return window.__npdevShowScreen("browserai"); }, clash);
  await page.waitForTimeout(250);
  await page.click("#browserai-rebuild");
  await settled();
  check("browser AI: a clash that clears by itself is never reported -- the app just comes up",
    (await text("#browserai-launch")) === "Your app is running.", String(await text("#browserai-launch")));
  check("browser AI: trying again once it works ends in 'Your app is running.', and the failure's reason is gone",
    (await text("#browserai-launch")) === "Your app is running." && !(await shown("#browserai-launch-details")) && (await shown("#browserai-open")) && !(await shown("#browserai-rebuild")), String(await text("#browserai-launch")));

  // a conversation given up on is closed in the CLI too
  // an app the Monitor learns about while this screen is open (the one just made): found on the real window, where
  // "make another change" showed a list read before the app existed
  await page.evaluate(() => {
    const was = window.__npdevMonitorApps;
    window.__keepMonitorApps = was;
    window.__npdevMonitorApps = () => was().concat([{ name: "freshly-made", appDir: "D:\\WorkSpace\\NPDev\\Build\\generated-finalapps\\freshly-made-app", isAppRoot: true, health: "stopped" }]);
  });
  await page.click("#browserai-again");
  await page.waitForTimeout(250);
  // an Undo put the answer back to answer-received in the CLI, so "something else" afterwards gives that conversation up
  check("browser AI: 'Ask for something else' after an Undo closes that conversation in the CLI",
    (await page.evaluate(() => window.__relayAborts.length)) === 1, JSON.stringify(await page.evaluate(() => window.__relayAborts)));
  check("browser AI: starting over empties the rounds list", !(await shown("#browserai-rounds-wrap")) && (await page.$$eval("#browserai-rounds li", (l) => l.length)) === 0, "");
  check("browser AI: starting over re-reads the list, so the app just made can be picked for the next change",
    (await page.$$eval("#browserai-app option", (o) => o.map((x) => x.textContent))).includes("freshly-made"), "");
  await page.fill("#browserai-ask", "one more change");
  await page.click("#browserai-continue");
  await page.waitForTimeout(200);
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-READY");
  await page.click("#browserai-check");
  await page.waitForTimeout(200);
  await page.click("#browserai-else");
  await page.waitForTimeout(200);
  check("browser AI: 'Ask for something else' on a preview closes that conversation",
    (await page.evaluate(() => window.__relayAborts.length)) === 2 && (await shown("#browserai-ask")), "");

  // The way out exists on EVERY step of an open conversation (real window: after "mistakes to fix" the person sat on step 3 with no exit).
  await page.fill("#browserai-ask", "leave while waiting");
  await page.click("#browserai-continue");
  await page.waitForTimeout(200);
  check("browser AI: step 2 (before copying) offers 'Ask for something else'", await shown("#browserai-else-copy"), "");
  await page.click("#browserai-copy");
  await page.waitForTimeout(150);
  check("browser AI: step 3 (waiting for the answer) offers 'Ask for something else'", await shown("#browserai-else-wait"), "");
  await page.click("#browserai-else-wait");
  await page.waitForTimeout(200);
  check("browser AI: leaving from the waiting step closes that conversation and returns to step 1",
    (await page.evaluate(() => window.__relayAborts.length)) === 3 && (await shown("#browserai-ask")), String(await page.evaluate(() => window.__relayAborts.length)));
  await page.fill("#browserai-ask", "leave before copying");
  await page.click("#browserai-continue");
  await page.waitForTimeout(200);
  await page.click("#browserai-else-copy");
  await page.waitForTimeout(200);
  check("browser AI: leaving from the copy step closes that conversation and returns to step 1",
    (await page.evaluate(() => window.__relayAborts.length)) === 4 && (await shown("#browserai-ask")), String(await page.evaluate(() => window.__relayAborts.length)));

  // REG-323 F4: what the AI asked for OUTSIDE the model (the app's look) is an OPTIONAL tick the CLI describes: it starts unticked,
  // never gates Apply, only an applicable one is a box (the rest is told as a line), and only the ticked one is sent back.
  await page.fill("#browserai-ask", "make the look blue");
  await page.click("#browserai-continue");
  await page.waitForTimeout(200);
  await page.click("#browserai-copy");
  await page.evaluate(() => {
    window.__relayApplies = [];
    window.__probeQueue = ["stopped", "stopped", "running"];
    window.__ingestAnswer = Object.assign({}, window.__FIXTURES__.relay.change, { configProposals: [
      { property: "ui.theme.name", status: "applicable", reason: "allowlisted", why: null, valueText: "harbor", value: "harbor", confirmCode: "config:ui.theme.name",
        preview: "The AI asked to use the theme harbor for the whole app.", text: "A IA pediu para usar o tema harbor em todo o app." },
      { property: "console.mode", status: "suggestion", reason: "not-a-chat-setting", why: null, valueText: "dark", preview: "The AI suggested changing console.mode to dark. You can do that in Settings.", text: "A IA sugeriu mudar console.mode para dark. Você pode fazer isso em Configurações." },
      { property: "database.host", status: "refused", reason: "never-from-a-chat", why: null, valueText: null, preview: "The AI asked to change database.host. NPDev never changes that from a chat, so nothing was changed.", text: "A IA pediu para mudar database.host. O NPDev nunca muda isso a partir de um chat, então nada foi mudado." },
    ] });
  });
  await page.fill("#browserai-paste", "STUB-READY");
  await page.click("#browserai-check");
  await page.waitForTimeout(250);
  const offerBoxes = await page.$$eval("#browserai-offers-list label", (l) => l.map((x) => ({ text: x.textContent.trim(), ticked: x.querySelector("input").checked, code: x.querySelector("input").dataset.configCode })));
  const previewLines = await page.$$eval("#browserai-preview li", (l) => l.map((x) => x.textContent));
  check("browser AI: an applicable config proposal is ONE optional box, unticked, with the CLI's sentence and its code",
    offerBoxes.length === 1 && offerBoxes[0].text === "A IA pediu para usar o tema harbor em todo o app." && offerBoxes[0].ticked === false && offerBoxes[0].code === "config:ui.theme.name" && (await shown("#browserai-offers")), JSON.stringify(offerBoxes));
  check("browser AI: a suggestion and a refusal are told as lines, never offered as a box",
    previewLines.some((t) => t.includes("console.mode")) && previewLines.some((t) => t.includes("database.host")) && offerBoxes.length === 1, JSON.stringify(previewLines));
  check("browser AI: an unticked offer does not hold Apply back", !(await page.$eval("#browserai-apply", (b) => b.disabled)), "");
  await page.check("#browserai-offers-list input");
  await page.click("#browserai-apply");
  await page.waitForTimeout(300);
  const offerApply = await page.evaluate(() => window.__relayApplies);
  check("browser AI: Apply sends the ticked config code among the confirmations, and nothing else",
    offerApply.length === 1 && offerApply[0].confirmed.join() === "config:ui.theme.name", JSON.stringify(offerApply));
  await page.evaluate(() => { window.__ingestAnswer = null; window.__applyAnswer = null; });
  await settled();
  await page.click("#browserai-again");
  await page.waitForTimeout(250);
  check("browser AI: starting over leaves no offer behind", !(await shown("#browserai-offers")), "");

  // REG-322: a failed build ends on a button that opens a fix conversation about the SAME app; its Apply runs the same launch again
  await page.evaluate(() => {
    window.__relayStarts = []; window.__relayApplies = []; window.__relayAborts = []; window.__relayFixStarts = [];
    window.__fixAvailable = true; window.__launchLog = []; window.__buildExit = 2; window.__probeQueue = ["stopped"];
    window.__applyAnswer = Object.assign({}, window.__FIXTURES__.relay.apply, { created: true, backupPath: null, intent: "create", appDir: "/home/you/NPDev/Apps/Crane" });
    const picker = document.getElementById("browserai-app");
    picker.value = "";
    picker.dispatchEvent(new Event("change", { bubbles: true }));
    document.getElementById("browserai-intent-create").click();
  });
  await page.fill("#browserai-ask", "a crane rental list");
  await page.fill("#browserai-newname", "Crane");
  await page.click("#browserai-continue");
  await page.waitForTimeout(200);
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-READY");
  await page.click("#browserai-check");
  await page.waitForTimeout(200);
  await page.click("#browserai-apply");
  await settled();
  check("browser AI: a new app whose build fails ends on 'Ask the AI to fix this'", (await text("#browserai-launch")) === "The app could not be built." && (await shown("#browserai-fix")), String(await text("#browserai-launch")));
  const startsBeforeFix = await page.evaluate(() => window.__relayStarts.length); // the create conversation that made the app
  await page.click("#browserai-fix");
  await page.waitForTimeout(300);
  const fixStarts = await page.evaluate(() => window.__relayFixStarts);
  check("browser AI: the fix button names the generated app and which run failed -- never a log, a path to one, or any text from this page",
    fixStarts.length === 1 && JSON.stringify(Object.keys(fixStarts[0]).sort()) === JSON.stringify(["appDir", "failure", "language", "target"]) &&
    fixStarts[0].appDir === "/home/you/NPDev/Apps/Crane-app" && fixStarts[0].failure === "build" && fixStarts[0].language === "en" && (await page.evaluate(() => window.__relayStarts.length)) === startsBeforeFix, JSON.stringify(fixStarts));
  check("browser AI: the fix conversation opens on step 2 (the text to copy) as a change to that app, and the failure screen is gone",
    (await shown("#browserai-step-2")) && !(await shown("#browserai-step-5")) && !(await shown("#browserai-fix")) &&
    (await page.$eval("#browserai-intent-change", (e) => e.checked)) && (await page.$eval("#browserai-app", (e) => e.value)) === "/home/you/NPDev/Apps/Crane-app" &&
    (await page.$eval("#browserai-prompt-text", (e) => e.textContent)).startsWith("NPDEV-PROMPT ZWW4-1"), String(await page.evaluate(() => window.__npdevCurrentScreen)));
  await page.evaluate(() => {
    window.__launchLog = []; window.__buildExit = 0; window.__probeQueue = ["stopped", "running"];
    window.__applyAnswer = Object.assign({}, window.__FIXTURES__.relay.apply, { created: false, intent: "fix", appDir: "/home/you/NPDev/Apps/Crane-app" });
  });
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-READY");
  await page.click("#browserai-check");
  await page.waitForTimeout(200);
  await page.click("#browserai-apply");
  await settled();
  check("browser AI: applying the fix builds and starts the same app again, and it answers",
    JSON.stringify(await page.evaluate(() => window.__launchLog)) === JSON.stringify([
      "generate:/home/you/NPDev/Apps/Crane-app", "run:build-finalapp:/home/you/NPDev/Apps/Crane-app", "start:/home/you/NPDev/Apps/Crane-app"]) &&
    (await text("#browserai-launch")) === "Your app is running." && !(await shown("#browserai-fix")), JSON.stringify(await page.evaluate(() => window.__launchLog)));
  await page.evaluate(() => { window.__relayAborts = []; window.__applyAnswer = null; });
  await page.click("#browserai-again");
  await page.waitForTimeout(250);

  // the two screens are one switch apart and the request travels with it
  await page.fill("#browserai-ask", "carry me across");
  await page.click("#browserai-mode-api");
  await page.waitForTimeout(250);
  check("browser AI: the switch opens the API-key screen with the request carried across",
    (await page.evaluate(() => window.__npdevCurrentScreen)) === "prompter" && (await page.$eval("#prompter-ask", (e) => e.value)) === "carry me across" &&
    (await page.getAttribute("#prompter-mode-api", "aria-pressed")) === "true", "");
  await page.fill("#prompter-ask", "and back again");
  await page.click("#prompter-mode-browser");
  await page.waitForTimeout(250);
  check("browser AI: and back, with the request carried again",
    (await page.evaluate(() => window.__npdevCurrentScreen)) === "browserai" && (await page.$eval("#browserai-ask", (e) => e.value)) === "and back again" &&
    (await page.getAttribute("#browserai-mode-browser", "aria-pressed")) === "true", "");
  // ... but the typed request does not wait for the other screen to finish re-reading its apps (on the real window that
  // read takes seconds): it is there at once
  await page.evaluate(() => { window.__keepRefreshPrompter = window.__npdevRefreshPrompter; window.__npdevRefreshPrompter = () => new Promise((done) => setTimeout(done, 1500)); });
  await page.fill("#browserai-ask", "typed before a slow switch");
  await page.click("#browserai-mode-api");
  await page.waitForTimeout(150);
  check("browser AI: the request is on the other screen at once, not after its list of apps has been re-read",
    (await page.$eval("#prompter-ask", (e) => e.value)) === "typed before a slow switch", String(await page.$eval("#prompter-ask", (e) => e.value)));
  await page.waitForTimeout(1600);
  await page.evaluate(() => { window.__npdevRefreshPrompter = window.__keepRefreshPrompter; });
  await page.click("#prompter-mode-browser");
  await page.waitForTimeout(350);
  const LATER_DIR ="D:\WorkSpace\NPDev\Build\generated-finalapps\later-made-app";
  await page.evaluate((dir) => {
    const was = window.__keepMonitorApps;
    window.__npdevMonitorApps = () => was().concat([{ name: "later-made", appDir: dir, isAppRoot: true, health: "stopped" }]);
    return window.__npdevRefreshBrowserAi();
  }, LATER_DIR);
  await page.selectOption("#browserai-app", LATER_DIR);
  await page.click("#browserai-mode-api");
  await page.waitForTimeout(350);
  check("browser AI: the switch carries the chosen app to the API-key screen, though that screen's list was read before the app existed",
    (await page.$eval("#prompter-app", (e) => e.value)) === LATER_DIR, String(await page.$eval("#prompter-app", (e) => e.value)));
  await page.click("#prompter-mode-browser");
  await page.waitForTimeout(350);
  check("browser AI: and the way back keeps that app, not the other screen's older choice",
    (await page.$eval("#browserai-app", (e) => e.value)) === LATER_DIR, String(await page.$eval("#browserai-app", (e) => e.value)));
  await page.evaluate(() => { window.__npdevMonitorApps = window.__keepMonitorApps; return window.__npdevRefreshBrowserAi(); });
  await page.selectOption("#browserai-app", "");
  check("browser AI: Ask AI (Home, Edit) lands here, not on the API-key screen",
    await page.evaluate(async () => { await window.NPDevWorkspace.open({ name: "auxscreen", directory: "D:\\WorkSpace\\NPDev\\Build\\generated-finalapps\\auxscreen" }, "ask-ai"); return window.__npdevCurrentScreen === "browserai"; }), "");

  // REG-325: an app selected in the workspace puts itself back in this screen's picker (a synthetic `change`) whenever the
  // list is rebuilt. That is not the person choosing: a NEW app stays a new app -- before a word is typed, while it is
  // typed, and after the conversation is open -- and Apply still makes it (it needs the folder only a create looks up).
  // The walks above clear the workspace first; this one runs with an app SELECTED, as the real window does.
  const rebuildPicker = () => page.evaluate(() => {
    const p = document.getElementById("browserai-app");
    p.replaceChildren(...[...p.options].map((o) => new Option(o.textContent, o.value)));
  });
  const WS_APP = "/home/you/NPDev/Apps/Crane-app";
  await page.evaluate(async (dir) => {
    window.__relayStarts = []; window.__relayApplies = []; window.__relayAborts = [];
    document.getElementById("browserai-ask").value = "";
    // the app must be in this screen's list, or the workspace has nothing to put back (that is the whole bug)
    const was = window.__keepMonitorApps;
    window.__npdevMonitorApps = () => was().concat([{ name: "Crane", appDir: dir, isAppRoot: true, health: "stopped" }]);
    await window.__npdevRefreshBrowserAi();
    return window.NPDevWorkspace.select({ name: "Crane", appDir: dir });
  }, WS_APP);
  await page.evaluate(() => window.__npdevShowScreen("browserai"));
  await page.waitForTimeout(300);
  check("browser AI: with an app selected in the workspace the screen opens on 'change that app'",
    (await page.$eval("#browserai-app", (e) => e.value)) === WS_APP && (await page.$eval("#browserai-intent-change", (e) => e.checked)), "");
  check("My parts is a tab next to All apps and Use a browser AI (and the old Your own parts button is gone)",
    (await page.evaluate(() => [...document.querySelectorAll('.tab[data-screen="myparts"]')].some((t) => t.textContent.trim() === "My parts")))
      && !(await page.$("#browserai-open-parts")), "");
  await page.evaluate(() => document.querySelector('.tab[data-screen="myparts"]').click());
  await page.waitForTimeout(200);
  check("My parts: the tab shows the screen with Your own parts and no other screen's sections",
    (await page.evaluate(() => !document.getElementById("screen-myparts").hidden)) && (await shown("#packs-mine")) && (await shown("#packs-make-with-ai"))
      && !(await page.evaluate(() => document.getElementById("screen-packs").contains(document.getElementById("packs-mine"))))
      && (await page.evaluate(() => document.querySelector("#screen-myparts h1").textContent)) === "My parts", "");
  await page.evaluate(() => window.__npdevShowScreen("browserai"));
  await page.waitForTimeout(200);
  await page.evaluate(() => document.getElementById("browserai-intent-create").click());
  await rebuildPicker();
  await page.waitForTimeout(200);
  check("browser AI: the workspace putting its app back in the picker does not undo 'a new app' chosen by hand, even before a word is typed",
    (await page.$eval("#browserai-app", (e) => e.value)) === WS_APP && (await page.$eval("#browserai-intent-create", (e) => e.checked)) && (await shown("#browserai-newname")), "");
  await page.fill("#browserai-ask", "a crane rental list");
  await page.fill("#browserai-newname", "Crane lift");
  await rebuildPicker();
  await page.waitForTimeout(200);
  check("browser AI: nor while the request is typed: still a new app, the request and the name still there",
    (await page.$eval("#browserai-intent-create", (e) => e.checked)) && (await shown("#browserai-newname")) &&
    (await page.$eval("#browserai-ask", (e) => e.value)) === "a crane rental list" && (await page.$eval("#browserai-newname", (e) => e.value)) === "Crane lift", "");
  await page.click("#browserai-continue");
  await page.waitForTimeout(250);
  const wsStarts = await page.evaluate(() => window.__relayStarts);
  check("browser AI: the conversation opens as a NEW app with no app named -- never a change to the workspace's app",
    wsStarts.length === 1 && wsStarts[0].intent === "create" && wsStarts[0].newAppName === "Crane-lift" && !wsStarts[0].appDir, JSON.stringify(wsStarts));
  await rebuildPicker();
  await page.waitForTimeout(200);
  check("browser AI: and a re-read of the app list with the conversation open leaves it a new app",
    (await page.$eval("#browserai-intent-create", (e) => e.checked)) && (await shown("#browserai-copy")), "");
  await page.evaluate(() => {
    window.__applyAnswer = Object.assign({}, window.__FIXTURES__.relay.apply, { created: true, backupPath: null, intent: "create", appDir: "/home/you/NPDev/Apps/Crane-lift" });
    window.__probeQueue = ["stopped", "running"]; window.__buildExit = 0; window.__launchLog = [];
  });
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-READY");
  await page.click("#browserai-check");
  await page.waitForTimeout(250);
  await rebuildPicker();
  await page.waitForTimeout(200);
  await page.click("#browserai-apply");
  await settled();
  const wsApply = await page.evaluate(() => window.__relayApplies);
  check("browser AI: Apply makes the new app in the folder NPDev keeps apps in (not 'give the new app a name first', not no-target)",
    wsApply.length === 1 && wsApply[0].parentDir === "D:\\WorkSpace\\NPDev\\Build" &&
    !/Give the new app a name first/.test((await text("#browserai-apply-note")) || ""), JSON.stringify(wsApply));
  await page.evaluate(() => { window.__relayAborts = []; window.__applyAnswer = null; window.__npdevMonitorApps = window.__keepMonitorApps; });
  await page.click("#browserai-again");
  await page.waitForTimeout(250);

  // REG-379: the Prompter's "Include the current model" box. A CHANGE can only be asked for an app whose own saved model is
  // on this computer; for an app whose model was only read from the running app (app-tree.json) or only named (info.json)
  // the box used to stay ticked and change nothing (the prompt was a new-app one), the note spoke in file names, and
  // Generate pressed while the app's context was still being read answered "could not find this app's model".
  {
    const D = { model: "D:\\Apps\\model-app\\App", tree: "D:\\Apps\\tree-app\\App", names: "D:\\Apps\\names-app\\App", none: "D:\\Apps\\none-app\\App" };
    await page.evaluate((D) => {
      window.NPDevWorkspace.clear();
      window.__keepAppsForPrompter = window.__npdevMonitorApps;
      const model = { namespace: "shop", concepts: [{ name: "Product", fields: [{ name: "priceCents" }] }] };
      window.__ctxAnswers = {
        [D.model]: { answer: { appName: "shop", source: "model.json", modelPath: "D:\\Apps\\model-app\\Input\\model.json", context: model } },
        [D.tree]: { answer: { appName: "tree-shop", source: "app-tree.json", context: model } },
        [D.names]: { answer: { appName: "names-shop", source: "info.json", context: { dbEngine: "h2", concepts: [{ name: "Product" }], flows: [] } } },
        [D.none]: { answer: { appName: "", source: "none", context: null } },
      };
      window.__savedModels = [D.model];   // only this app has a model.json beside it
      window.__ctxCalls = []; window.__promptCalls = [];
      window.__npdevMonitorApps = () => Object.entries(D).map(([k, dir]) => ({ name: k + "-app", appDir: dir, isAppRoot: true, health: "stopped" }));
    }, D);
    await page.evaluate(() => window.__npdevShowScreen("prompter"));
    await page.evaluate(() => window.__npdevRefreshPrompter());
    const settledContext = () => page.waitForFunction(() => !prompterState.contextLoading, null, { timeout: 5000 });
    const pick = async (dir) => { await page.selectOption("#prompter-app", dir); await settledContext(); await page.waitForTimeout(120); };
    const view = () => page.evaluate(() => ({
      picker: document.getElementById("prompter-app").value,
      note: document.getElementById("prompter-context").textContent,
      why: document.getElementById("prompter-include-why").hidden ? "" : document.getElementById("prompter-include-why").textContent,
      boxChecked: document.getElementById("prompter-include-context").checked,
      boxDisabled: document.getElementById("prompter-include-context").disabled,
      generateDisabled: document.getElementById("prompter-generate").disabled,
      copyDisabled: document.getElementById("prompter-copy").disabled,
      appName: document.getElementById("prompter-appname").value,
      source: prompterState.context ? prompterState.context.source : null,
    }));
    const compose = async () => {
      await page.evaluate(() => { window.__promptCalls = []; document.getElementById("prompter-ask").value = "add a Priority field"; document.getElementById("prompter-prompt").textContent = ""; });
      await page.click("#prompter-generate");
      await page.waitForFunction(() => window.__promptCalls.length >= 1 && document.getElementById("prompter-status").textContent !== "composing…", null, { timeout: 5000 });
      return page.evaluate(() => ({ calls: window.__promptCalls.map((c) => ({ intent: c.intent, appDir: c.appDir })), status: document.getElementById("prompter-status").textContent,
        promptChars: document.getElementById("prompter-prompt").textContent.length }));
    };
    const MODEL_NOTE = "Using this app's saved model.";
    const TREE_NOTE = "The full model of this app was read from the running app.";
    const TREE_WHY = "This computer has no saved copy of this app's model to change, so the prompt will ask for a new app.";
    const NAMES_NOTE = "Only the names of this app's parts are known, not their fields.";
    const NAMES_WHY = "Without the fields a change cannot be asked for, so the prompt will ask for a new app.";
    const NONE_NOTE = "no model context available (start the app for a fuller prompt) — composing still works";

    await pick(D.model);
    let v = await view(); let c = await compose();
    const modelView = v;
    check("Prompter: an app whose own saved model is on this computer -- the box is ticked and on, the note says so in words, and Generate asks for a CHANGE to that app",
      v.boxChecked && !v.boxDisabled && v.note === MODEL_NOTE && v.why === "" && v.appName === "shop" &&
      c.calls.length === 1 && c.calls[0].intent === "change" && c.calls[0].appDir === D.model && !/could not/.test(c.status) && c.promptChars > 0, JSON.stringify({ v, c }));
    await page.evaluate(() => { document.getElementById("prompter-include-context").click(); });
    c = await compose();
    check("Prompter: unticking the box keeps the model on this machine -- a NEW app, no app folder sent",
      c.calls.length === 1 && c.calls[0].intent === "create" && c.calls[0].appDir === null && !/could not/.test(c.status), JSON.stringify(c));

    await pick(D.tree);
    v = await view(); c = await compose();
    const treeView = v;
    check("Prompter: an app whose model was only read from the running app (no saved copy here) -- the box is UNticked and off, the reason is in words, and Generate asks for a NEW app (the ticked box that silently did nothing is gone)",
      !v.boxChecked && v.boxDisabled && v.note === TREE_NOTE && v.why === TREE_WHY && v.source === "app-tree.json" &&
      c.calls.length === 1 && c.calls[0].intent === "create" && c.calls[0].appDir === null && !/could not/.test(c.status) && c.promptChars > 0, JSON.stringify({ v, c }));

    await pick(D.names);
    v = await view(); c = await compose();
    const namesView = v;
    check("Prompter: an app of which only the names are known -- the box is UNticked and off, the reason is in words, and Generate asks for a NEW app",
      !v.boxChecked && v.boxDisabled && v.note === NAMES_NOTE && v.why === NAMES_WHY && v.source === "info.json" &&
      c.calls.length === 1 && c.calls[0].intent === "create" && c.calls[0].appDir === null && !/could not/.test(c.status), JSON.stringify({ v, c }));

    await pick(D.none);
    v = await view(); c = await compose();
    check("Prompter: an app with no model context at all -- the box is unticked and off, and composing still works as a NEW app",
      !v.boxChecked && v.boxDisabled && v.note === NONE_NOTE && c.calls.length === 1 && c.calls[0].intent === "create" && !/could not/.test(c.status), JSON.stringify({ v, c }));

    check("Prompter: what the person reads about the context never names a file (no .json anywhere in the notes or reasons)",
      ![modelView, treeView, namesView, v].some((s) => /\.json|app-tree|\binfo\b/i.test(s.note + " " + s.why)), JSON.stringify([modelView.note, treeView.note, treeView.why, namesView.note, namesView.why]));

    // the race: the app is picked, its context is still being read, and Generate is pressed
    await pick(D.model);
    await page.evaluate((d) => { window.__ctxAnswers[d].delay = 900; window.__promptCalls = []; }, D.tree);
    await page.selectOption("#prompter-app", D.tree);
    await page.waitForTimeout(150);
    const during = await view();
    const heldContext = await page.evaluate(() => ({ source: prompterState.context ? prompterState.context.source : null, dir: prompterState.contextDir }));
    await page.evaluate(() => {
      document.getElementById("prompter-ask").value = "add a Priority field";
      document.getElementById("prompter-prompt").textContent = "";
      document.getElementById("prompter-generate").click();   // a disabled button does nothing
      window.__earlyCompose = buildPrompterPrompt();            // what Send, the loop and Copy do
    });
    await page.waitForTimeout(250);
    const callsWhileReading = await page.evaluate(() => window.__promptCalls.length);
    await page.evaluate(() => window.__earlyCompose);
    await settledContext();
    const after = await view();
    const afterCalls = await page.evaluate(() => ({ calls: window.__promptCalls.map((c) => ({ intent: c.intent, appDir: c.appDir })), status: document.getElementById("prompter-status").textContent }));
    check("Prompter: while an app's context is being read, Generate and Copy are off and the old app's context is gone",
      during.generateDisabled && during.copyDisabled && heldContext.source === null && heldContext.dir === null && !during.boxChecked && during.boxDisabled, JSON.stringify({ during, heldContext }));
    check("Prompter: nothing is composed while the context is still being read, and once it is, the prompt is for the app now picked (a NEW app here) -- never 'could not find this app's model'",
      callsWhileReading === 0 && afterCalls.calls.length === 1 && afterCalls.calls[0].intent === "create" && afterCalls.calls[0].appDir === null &&
      !/could not/.test(afterCalls.status) && !after.generateDisabled && !after.copyDisabled && after.source === "app-tree.json", JSON.stringify({ callsWhileReading, afterCalls, after }));

    // two picks in a row: the slow answer to the first must not overwrite the second's
    await pick(D.model);
    await page.evaluate((d) => { window.__ctxAnswers[d].delay = 900; }, D.tree);
    await page.selectOption("#prompter-app", D.tree);
    await page.waitForTimeout(100);
    await page.selectOption("#prompter-app", D.names);
    await page.waitForTimeout(1300);
    v = await view();
    check("Prompter: a slow answer for an app picked earlier does not overwrite the app picked last (its context, name, note and box stay the last one's)",
      v.picker === D.names && v.source === "info.json" && v.appName === "names-shop" && v.note === NAMES_NOTE && !v.boxChecked && v.boxDisabled && !v.generateDisabled, JSON.stringify(v));
    await page.evaluate((d) => { window.__ctxAnswers[d].delay = 0; }, D.tree);

    // the same sentences in Portuguese, with their accents
    await page.evaluate(() => NPDevI18n.setLang("pt"));
    await page.waitForTimeout(300);
    await pick(D.tree); const ptTree = await view();
    await pick(D.names); const ptNames = await view();
    await pick(D.model); const ptModel = await view();
    check("Prompter in Portuguese: the model note and the reasons read in Portuguese, with accents, and name no file",
      ptModel.note === "Usando o modelo salvo deste app." &&
      ptTree.note === "O modelo completo deste app foi lido do app em execução." &&
      ptTree.why === "Este computador não tem uma cópia salva do modelo deste app para alterar, então o prompt vai pedir um app novo." &&
      ptNames.note === "Só os nomes das partes deste app são conhecidos, não os campos delas." &&
      ptNames.why === "Sem os campos não dá para pedir uma mudança, então o prompt vai pedir um app novo." &&
      ![ptModel, ptTree, ptNames].some((s) => /\.json/i.test(s.note + s.why)), JSON.stringify({ ptModel: ptModel.note, ptTree, ptNames }));
    await page.evaluate(() => NPDevI18n.setLang("en"));
    await page.waitForTimeout(250);
    await page.evaluate(() => { window.__npdevMonitorApps = window.__keepAppsForPrompter; window.__ctxAnswers = {}; window.__savedModels = []; });
  }

  // the same walk in Portuguese: every sentence the screen draws is in the catalogue and reads in Portuguese
  await page.evaluate(() => { window.NPDevWorkspace.clear(); return NPDevI18n.setLang("pt"); });
  await page.waitForTimeout(400);
  await page.evaluate(() => window.__npdevShowScreen("browserai"));
  await page.waitForTimeout(300);
  await page.check("#browserai-intent-create");
  await page.fill("#browserai-ask", "uma oficina de bicicletas");
  await page.fill("#browserai-newname", "Oficina");
  await page.click("#browserai-continue");
  await page.waitForTimeout(250);
  await page.click("#browserai-copy");
  await page.fill("#browserai-paste", "STUB-NEEDS-FIX");
  await page.click("#browserai-check");
  await page.waitForTimeout(250);
  const ptOutcome = await text("#browserai-outcome");
  check("browser AI: in Portuguese the outcome is one Portuguese sentence with a Portuguese button",
    ptOutcome === "A IA cometeu um erro. Clique em Copiar mensagem, cole na mesma conversa e traga a nova resposta da IA de volta aqui." && (await text("#browserai-outcome-button")) === "Copiar mensagem", String(ptOutcome));
  check("browser AI: in Portuguese the drop place, its button and the Ctrl+V hint read in Portuguese",
    (await text("#browserai-drop-label")) === "Ou solte aqui o arquivo que a IA criou" && (await text("#browserai-pick-file")) === "Escolher arquivo" &&
    (await text("#browserai-paste-hint")) === "Você também pode apertar Ctrl+V em qualquer lugar desta etapa.", String(await text("#browserai-drop-label")));
  await fireDrag("tauri://drag-enter", ["x"]);
  check("browser AI: in Portuguese a file held over the window says so in Portuguese", (await text("#browserai-drop-label")) === "Solte o arquivo agora", String(await text("#browserai-drop-label")));
  await fireDrag("tauri://drag-leave", []);
  check("browser AI: in Portuguese the drop place goes back to its resting sentence", (await text("#browserai-drop-label")) === "Ou solte aqui o arquivo que a IA criou", "");
  await page.fill("#browserai-paste", "STUB-RENAME");
  await page.click("#browserai-check");
  await page.waitForTimeout(250);
  const ptBox = await page.$eval("#browserai-confirms label", (l) => l.textContent.replace(/^\s*⚠\s*/, "").trim());
  check("browser AI: in Portuguese the box a person must tick, the sentence they agree to, reads in Portuguese",
    ptBox === "Em Customer, o campo First name passa a se chamar Given name. Os dados são mantidos.", ptBox);
  check("browser AI: the CLI's summary list is marked as English text, not silently half-translated",
    (await page.getAttribute("#browserai-preview", "lang")) === "en" && (await page.getAttribute("#browserai-preview", "translate")) === "no", "");
  await page.check("#browserai-confirms input");
  await page.evaluate(() => {
    window.__applyAnswer = Object.assign({}, window.__FIXTURES__.relay.apply, { created: true, backupPath: null, intent: "create", appDir: "/home/you/NPDev/Apps/Oficina" });
    window.__launchLog = []; window.__buildExit = 1; window.__probeQueue = ["running"];
  });
  await page.click("#browserai-apply");
  await page.waitForTimeout(300);
  check("browser AI: in Portuguese a build that fails is told in Portuguese, with its buttons",
    (await text("#browserai-launch")) === "Não foi possível montar o app." && (await text("#browserai-launch-details summary")) === "Ver o que aconteceu" &&
    (await text("#browserai-rebuild")) === "Atualizar o app agora" && (await text("#browserai-see-run")) === "Ver em Apps em execução", String(await text("#browserai-launch")));
  check("browser AI: in Portuguese the fix button and the sentence about what leaves the computer read in Portuguese",
    (await shown("#browserai-fix")) && (await text("#browserai-fix")) === "Pedir à IA para corrigir isto" &&
    (await text("#browserai-fix-note")) === "O final do que deu errado vai para uma mensagem para a IA de chat que você escolher, depois de o NPDev remover senhas e nomes de pastas.", String(await text("#browserai-fix-note")));
  await page.evaluate(() => { window.__buildExit = 0; });
  await page.click("#browserai-rebuild");
  await page.waitForTimeout(300);
  check("browser AI: in Portuguese the app that runs is announced and offered in Portuguese",
    (await text("#browserai-launch")) === "Seu app está funcionando." && (await text("#browserai-open")) === "Abrir o app", String(await text("#browserai-launch")));
  const ptMissing = await page.evaluate(() => {
    const visible = (e) => !!(e.offsetParent || e.getClientRects().length);
    const shownText = Array.from(document.querySelectorAll("#screen-browserai *")).filter((e) => visible(e)).map((e) => e.textContent);
    return NPDevI18n.missingNow().filter((x) => shownText.some((t) => t.includes(x)));
  });
  check("browser AI: every sentence on the screen, in every step it walked, is in the Portuguese catalogue", ptMissing.length === 0, JSON.stringify(ptMissing.slice(0, 8)));
  await page.evaluate(() => NPDevI18n.setLang("en"));
  await page.waitForTimeout(300);
  if (keptApp) await page.evaluate((a) => window.NPDevWorkspace.select(a), keptApp);
  await page.click('.tabs .place[data-place="settings"]');
  await page.waitForTimeout(200);
}

// ---- The Scrap Manager ---------------------------------------------------------------------
// NAV-1: it lives in the My apps strip, which shows only once that place is open.
await page.click('.tabs .place[data-place="apps"]');
await page.click('.place-strip:not([hidden]) .tab[data-screen="scrap"]');
await page.waitForTimeout(600);
const appOptions = await page.$$eval("#scrap-app option", (e) => e.length);
check("Scrap Manager's app picker is fed from the Monitor's scan", appOptions === 5, `${appOptions}`);

await page.waitForSelector("#scrap-runs .runrow", { timeout: 5000 });
const runRows = await page.$$eval("#scrap-runs .runrow .dot", (e) => e.map((d) => d.className));
check("history renders green and red runs", runRows.some((c) => c.includes("green")) && runRows.some((c) => c.includes("red")),
  runRows.join(","));

await page.click("#scrap-runs .runrow");
await page.waitForSelector(".verdict", { timeout: 5000 });
const verdict = await page.textContent(".verdict");
check("run detail shows the verdict", /RED|GREEN/.test(verdict), verdict.trim());
const failed = await page.$$eval(".tstep.failed", (e) => e.length);
check("the failing step is highlighted", failed === 1, `${failed}`);
const identity = await page.textContent("#scrap-detail");
check("identity panel carries the three hashes",
  /routine sha256/.test(identity) && /model sha256/.test(identity) && /platform/.test(identity), "");
await page.screenshot({ path: path.join(OUT, "scrap-filmstrip.png"), fullPage: false });

// D4: preconditions as tool state
await page.click("#scrap-definitions [data-play]");
await page.waitForSelector(".pre", { timeout: 5000 });
const pre = await page.$$eval(".pre", (e) => e.length);
check("preflight renders each precondition as its own row", pre === 4, `${pre} rows`);

// D3: the create modal shows the CLI's validation verbatim
await page.click("#scrap-new");
await page.waitForSelector("#create-modal.show", { timeout: 3000 });
await page.fill("#create-name", "invalid-draft");
await page.click("#create-validate").catch(() => {});
await page.waitForTimeout(400);
check("Play stays disabled until the CLI says VALID",
  await page.$eval("#create-play", (e) => e.disabled), "");
await page.screenshot({ path: path.join(OUT, "scrap-create.png"), fullPage: false });

await page.click('[data-close-modal="create-modal"]');
await page.waitForTimeout(150);

// ---- Get help with this error (SUP-3) ----------------------------------------------------------
// The shim answers support_report with fixtures/support-install-failed.json, which a Rust test pins to
// what src/support.rs really produces for a planted API key and a planted known secret.
await page.click('.tabs .place[data-place="setup"]');
await page.click('.place-strip:not([hidden]) .tab[data-screen="install"]');
await page.waitForSelector("#jdk-install-btn", { state: "visible", timeout: 3000 });
await page.click("#jdk-install-btn");
await page.waitForSelector("#jdk-status + .support-help-btn", { timeout: 3000 });
check("an install failure offers 'Get help with this error'", true, "");
await page.click("#jdk-status + .support-help-btn");
await page.waitForFunction(() => document.getElementById("support-text")?.value.length > 50, null, { timeout: 3000 });
const report = await page.$eval("#support-text", (t) => t.value);
check("the help dialog names what the user was trying to do", /install Java/i.test(report), report.slice(0, 120));
check("the help dialog shows the key as <redacted:api-key>, never the key",
  report.includes("<redacted:api-key>") && !report.includes("gsk_abcdefghijklmnopqrstuvwx") && !report.includes("hunter-two-secret-value"), "");
const summaryText = await page.textContent("#support-summary");
check("the dialog says how much was hidden", /secret/.test(summaryText), summaryText.trim());
check("the dialog is a native modal that holds focus",
  await page.$eval("#support-dialog", (d) => d.open && d.matches(":modal")), "");
await page.screenshot({ path: path.join(OUT, "support-dialog.png"), fullPage: false });
await page.keyboard.press("Escape");
await page.waitForTimeout(150);
await axeScan("install");

// ---- Appearance & accessibility (THM-3, THM-4, ACC-1) ---------------------------------------------
const cssVar = (name) => page.evaluate((n) => getComputedStyle(document.documentElement).getPropertyValue(n).trim(), name);
await page.click('.tabs .place[data-place="settings"]');
await page.click('.place-strip:not([hidden]) .tab[data-screen="appearance"]');
await page.waitForSelector("#appearance-root .theme-card", { timeout: 3000 });
const cardIds = await page.$$eval(".theme-card", (c) => c.map((x) => x.dataset.theme));
check("the gallery lists System then the eight built-ins in the planned order",
  cardIds.join(",") === "system," + BUILTIN_ORDER.join(","), cardIds.join(","));
check("Dark is the default theme (D1)",
  (await page.$eval('.theme-card[data-theme="npdev-dark"]', (b) => b.getAttribute("aria-pressed"))) === "true"
  && (await cssVar("--t-bg")) === "#0b0d10", await cssVar("--t-bg"));
await page.click('.theme-card[data-theme="npdev-light"]');
await page.waitForTimeout(150);
const lightBg = JSON.parse(readFileSync(path.join(REPO, "NPDevContract", "themes", "npdev-light.json"), "utf8")).colors.bg;
check("choosing Light repaints the whole window", (await cssVar("--t-bg")) === lightBg, await cssVar("--t-bg"));
check("the choice was sent to be saved", (await page.evaluate(() => window.__appearance.theme_id)) === "npdev-light", "");
await page.screenshot({ path: path.join(OUT, "appearance-light.png"), fullPage: false });
await page.click('.theme-card[data-theme="npdev-dark"]');
await page.waitForTimeout(150);
await axeScan("appearance");
await page.click('.theme-card[data-theme="npdev-light"]');
await page.waitForTimeout(150);

// Load a theme file: live preview, Keep stores it, a broken file changes nothing.
const summerBg = JSON.parse(season("summer")).colors.bg;
await page.setInputFiles("#theme-file", { name: "summer.json", mimeType: "application/json", buffer: Buffer.from(season("summer")) });
await page.waitForSelector("#load-msg button.primary", { timeout: 3000 });
check("a seasonal file previews live", (await cssVar("--t-bg")) === summerBg, await cssVar("--t-bg"));
await page.click("#load-msg button.primary");
await page.waitForTimeout(250);
check("Keep stores the theme and selects it", (await page.evaluate(() => window.__imported)) === "summer"
  && (await page.evaluate(() => window.__appearance.theme_id)) === "summer", "");
check("a kept theme joins the gallery after the built-ins",
  (await page.$$eval(".theme-card", (c) => c.map((x) => x.dataset.theme).slice(-1)[0])) === "summer", "");

const broken = JSON.parse(season("autumn"));
broken.colors.textMuted = broken.colors.bg;
broken.colors.accent = "red; background:url(https://evil.example/x)";
await page.setInputFiles("#theme-file", { name: "broken.json", mimeType: "application/json", buffer: Buffer.from(JSON.stringify(broken)) });
await page.waitForFunction(() => /Not loaded/.test(document.getElementById("load-msg").textContent), null, { timeout: 3000 });
const brokenMsg = await page.textContent("#load-msg");
check("a hand-broken file shows readable errors", /colors\.accent must be #rrggbb/.test(brokenMsg), brokenMsg.slice(0, 140));
check("...and changes nothing", (await cssVar("--t-bg")) === summerBg, await cssVar("--t-bg"));

// Ask an AI: an answer wrapped in a code fence still parses; Undo restores.
await page.fill("#ai-answer", "Here you go:\n```json\n" + season("winter") + "\n```");
await page.click("#ai-preview");
await page.waitForSelector("#ai-msg button.primary", { timeout: 3000 });
const winterBg = JSON.parse(season("winter")).colors.bg;
check("an AI answer wrapped in prose and a code fence still previews", (await cssVar("--t-bg")) === winterBg, await cssVar("--t-bg"));
await page.click("#ai-msg button:not(.primary)");
await page.waitForTimeout(150);
check("Undo puts the previous theme back", (await cssVar("--t-bg")) === summerBg, await cssVar("--t-bg"));
const prompt = await page.evaluate(() => NPDevTheme.buildThemePrompt("cozy", null));
check("the AI prompt names every colour token", ["bg", "surfaceRaised", "borderStrong", "onAccent"].every((k) => prompt.includes(k)), "");

// Browse themes and Share this theme (THM-10): nothing is fetched until asked; a verified file previews and Keep
// stores it; a file that fails its sha256 is refused and changes nothing; Share opens the catalogue's new-file page.
check("opening Appearance fetches nothing: the catalogue list is not there yet", (await page.$("#catalogue-list")) === null, "");
await page.click("#catalogue-load");
await page.waitForSelector("#catalogue-list .catalogue-row", { timeout: 3000 });
const rowIds = await page.$$eval(".catalogue-row", (r) => r.map((x) => x.dataset.themeId));
check("Browse themes lists the catalogue index", rowIds.join(",") === "autumn,spring,summer,winter,tampered-demo", rowIds.join(","));
check("a theme the user already has is marked installed, not offered again",
  (await page.$('.catalogue-row[data-theme-id="summer"] button')) === null
  && /Installed/.test(await page.textContent('.catalogue-row[data-theme-id="summer"]')), "");
const springBg = JSON.parse(season("spring")).colors.bg;
await page.click('#catalogue-list button[data-theme-id="spring"]');
await page.waitForSelector("#catalogue-msg button.primary", { timeout: 3000 });
check("a catalogue theme previews live", (await cssVar("--t-bg")) === springBg, await cssVar("--t-bg"));
await page.click("#catalogue-msg button.primary");
await page.waitForTimeout(250);
check("Keep imports the catalogue theme and selects it", (await page.evaluate(() => window.__imported)) === "spring"
  && (await page.evaluate(() => window.__appearance.theme_id)) === "spring", "");
await page.click("#theme-share");
await page.waitForFunction(() => !!window.__opened, null, { timeout: 3000 });
const opened = await page.evaluate(() => window.__opened);
check("Share this theme opens the catalogue repo's new-file page for that theme",
  opened.startsWith("https://github.com/MarceloGiazzon/npdev-themes/new/main/themes?filename=spring.json"), opened);
await page.click('#catalogue-load');
await page.waitForSelector("#catalogue-list .catalogue-row", { timeout: 3000 });
await page.click('#catalogue-list button[data-theme-id="tampered-demo"]');
await page.waitForFunction(() => /Refused/.test(document.getElementById("catalogue-msg").textContent), null, { timeout: 3000 });
const refusal = await page.textContent("#catalogue-msg");
check("a file that fails its sha256 is refused and says so", /sha256/.test(refusal) && /NOT imported/.test(refusal), refusal.slice(0, 160));
check("...and nothing was imported or repainted",
  (await page.evaluate(() => window.__imported)) === "spring" && (await cssVar("--t-bg")) === springBg
  && (await page.evaluate(() => (window.__userThemes || []).some((x) => x.id === "tampered-demo"))) === false, "");
await page.click('.theme-card[data-theme="summer"]');
await page.waitForTimeout(150);

// Accessibility preferences change the render (ACC-1).
await page.selectOption("#a11y-text_scale", "1.3");
await page.selectOption("#a11y-motion", "reduce");
await page.selectOption("#a11y-focus", "always");
await page.selectOption("#a11y-spacing", "wide");
await page.selectOption("#a11y-links", "underline");
const positiveBefore = await cssVar("--t-positive");
await page.selectOption("#a11y-cvd", "safe");
await page.waitForTimeout(150);
const attrs = await page.evaluate(() => ({ scale: document.documentElement.style.getPropertyValue("--np-text-scale"),
  motion: document.documentElement.dataset.npMotion, focus: document.documentElement.dataset.npFocus,
  spacing: document.documentElement.dataset.npSpacing, links: document.documentElement.dataset.npLinks, cvd: document.documentElement.dataset.npCvd }));
check("every accessibility preference reaches the document",
  attrs.scale === "1.3" && attrs.motion === "reduce" && attrs.focus === "always" && attrs.spacing === "wide" && attrs.links === "underline" && attrs.cvd === "safe",
  JSON.stringify(attrs));
check("colour-blind safe mode really changes the status colours", (await cssVar("--t-positive")) !== positiveBefore, positiveBefore);
check("the saved appearance carries the preferences", (await page.evaluate(() => window.__appearance.a11y.text_scale)) === 1.3, "");
await page.screenshot({ path: path.join(OUT, "appearance-a11y.png"), fullPage: false });

// First paint: the snapshot in localStorage is applied before any command answers (no flash).
await page.evaluate(() => sessionStorage.setItem("hang-appearance", "1"));
await page.reload();
await page.waitForTimeout(300);
check("a restart paints the remembered theme before the Manager answers (no flash)",
  (await cssVar("--t-bg")) === summerBg, await cssVar("--t-bg"));
await page.evaluate(() => sessionStorage.removeItem("hang-appearance"));

// Every screen must follow the theme (THM-5): look at the Monitor wall and a form screen in Light and High contrast.
for (const themeId of ["npdev-light", "high-contrast"]) {
  await page.click('.tabs .place[data-place="settings"]');
  await page.click('.place-strip:not([hidden]) .tab[data-screen="appearance"]');
  await page.waitForSelector(`.theme-card[data-theme="${themeId}"]`, { timeout: 3000 });
  await page.click(`.theme-card[data-theme="${themeId}"]`);
  await page.waitForTimeout(150);
  await page.click('.tabs .place[data-place="activity"]');
  await page.waitForSelector("#monitor-grid .crt", { timeout: 3000 });
  await page.screenshot({ path: path.join(OUT, `monitor-${themeId}.png`), fullPage: false });
  const bgNow = await cssVar("--t-bg");
  const wallBg = await page.$eval("#screen-monitor", (e) => getComputedStyle(e).backgroundColor);
  check(`the Monitor wall follows the ${themeId} theme`, wallBg !== "rgb(11, 13, 16)" || bgNow === "#0b0d10", `${wallBg} vs --t-bg ${bgNow}`);
}
await page.click('.tabs .place[data-place="settings"]');
await page.click('.place-strip:not([hidden]) .tab[data-screen="appearance"]');
await page.click('.theme-card[data-theme="npdev-dark"]');
await page.waitForTimeout(150);

// Every other screen the navigation can open gets the same scan, so no screen is left unmeasured.
await page.click('.tabs .place[data-place="settings"]');
await page.click('.place-strip:not([hidden]) .tab[data-screen="appearance"]');
await page.click('.theme-card[data-theme="npdev-dark"]');
const navScreens = [...new Set(JSON.parse(readFileSync(path.join(UI, "navigation.json"), "utf8")).places.flatMap((p) => p.screens.map((x) => x.screen)))];
for (const screenId of navScreens.filter((id) => !(id in a11yMeasured))) {
  await page.evaluate((id) => window.__npdevShowScreen(id), screenId);
  await page.waitForTimeout(250);
  await axeScan(screenId);
}

// ---- NAV-4: Set up disappears once the computer is ready; Ready rows get a Fix button ----------------------
const placeIds = () => page.$$eval(".tabs .places .place", (b) => b.map((x) => x.dataset.place));
await page.evaluate(async () => { window.__scenario = "doctor-missing-java"; await loadDoctor(); });
await page.waitForTimeout(250);
check("a computer with something missing keeps Set up in the bar", (await placeIds()).includes("setup"), (await placeIds()).join(","));
await page.evaluate(() => window.__npdevShowScreen("ready"));
await page.waitForSelector("#doctor-rows .fix-btn", { timeout: 3000 });
check("the failing Java row offers Fix", (await page.$$eval("#doctor-rows .check-row.fail .fix-btn", (b) => b.length)) === 1, "");
await page.click("#doctor-rows .check-row.fail .fix-btn");
await page.waitForTimeout(250);
check("Fix jumps to the Java step of Install and focuses its button",
  (await page.evaluate(() => window.__npdevCurrentScreen)) === "install" && (await page.evaluate(() => document.activeElement && document.activeElement.id)) === "jdk-install-btn", "");
await page.evaluate(async () => { window.__scenario = "doctor-no-jars"; await loadDoctor(); window.__npdevShowScreen("ready"); });
await page.waitForSelector("#doctor-rows .fix-btn", { timeout: 3000 });
await page.click("#doctor-rows .check-row.fail .fix-btn");
await page.waitForTimeout(250);
check("a missing-jars failure jumps to the Setup step and shows its button",
  (await page.evaluate(() => window.__npdevCurrentScreen)) === "install" && (await page.$eval("#setup-run-btn", (b) => { const r = b.getBoundingClientRect(); return r.top >= 0 && r.bottom <= window.innerHeight; })), "");
await page.evaluate(async () => { window.__scenario = "doctor-all-green"; await loadDoctor(); });
await page.waitForTimeout(250);
check("once the computer is ready Set up is gone from the bar", !(await placeIds()).includes("setup"), (await placeIds()).join(","));
await page.click('.tabs .place[data-place="settings"]');
await page.waitForTimeout(150);
const settingsTabs = await page.$$eval('.place-strip:not([hidden]) .tab', (t) => t.map((x) => x.dataset.screen));
check("...and Settings now shows This computer and Install & folders", settingsTabs.includes("ready") && settingsTabs.includes("install"), settingsTabs.join(","));
await page.evaluate(() => window.__npdevShowScreen("ready"));
await page.waitForTimeout(150);
check("Ready stays reachable inside Settings", (await page.$eval(".tabs .place.active", (b) => b.dataset.place)) === "settings", "");

// ---- NAV-5: keyboard and ARIA ---------------------------------------------------------------------------------
await page.click('.tabs .place[data-place="settings"]');
await page.waitForTimeout(150);
const aria = await page.evaluate(() => {
  const strip = document.querySelector(".place-strip:not([hidden]) [role=tablist]");
  const tabs = [...strip.querySelectorAll("[role=tab]")];
  return { label: strip.getAttribute("aria-label"), tabs: tabs.length, selected: tabs.filter((t) => t.getAttribute("aria-selected") === "true").length,
    inOrder: tabs.filter((t) => t.tabIndex === 0).length, nav: document.querySelector("nav.tabs").getAttribute("aria-label"),
    current: document.querySelector(".tabs .place.active")?.getAttribute("aria-current") };
});
check("the secondary strip is a labelled tablist with one tab selected and one in the tab order",
  !!aria.label && aria.tabs > 1 && aria.selected === 1 && aria.inOrder === 1, JSON.stringify(aria));
check("the main bar is a labelled nav and marks the current place", !!aria.nav && aria.current === "page", JSON.stringify(aria));
await page.focus('.place-strip:not([hidden]) [role=tab][tabindex="0"]');
const before = await page.evaluate(() => window.__npdevCurrentScreen);
await page.keyboard.press("ArrowRight");
await page.waitForTimeout(200);
const after = await page.evaluate(() => ({ screen: window.__npdevCurrentScreen, focus: document.activeElement.dataset.screen }));
check("ArrowRight moves to the next tab and opens it", after.screen !== before && after.focus === after.screen, `${before} -> ${JSON.stringify(after)}`);
await page.keyboard.press("End");
await page.waitForTimeout(200);
const last = await page.evaluate(() => ({ screen: window.__npdevCurrentScreen, isLast: document.activeElement === [...document.querySelectorAll(".place-strip:not([hidden]) [role=tab]")].filter((t) => t.offsetParent).pop() }));
check("End jumps to the last tab", last.isLast, JSON.stringify(last));
await page.keyboard.press("Home");
await page.waitForTimeout(200);
check("Home jumps back to the first tab", (await page.evaluate(() => document.activeElement === [...document.querySelectorAll(".place-strip:not([hidden]) [role=tab]")].filter((t) => t.offsetParent)[0])), "");
check("Skip to content comes before everything else in the page",
  await page.evaluate(() => { const first = document.querySelector("a[href], button, input, select, textarea, [tabindex]:not([tabindex='-1'])"); return first && first.id === "skip-link"; }), "");
await page.focus("#skip-link");
await page.keyboard.press("Enter");
await page.waitForTimeout(100);
check("activating it moves focus into the page content", (await page.evaluate(() => document.activeElement && document.activeElement.id)) === "main-content", "");

// ---- JOBS-3: Activity > Tasks ----------------------------------------------------------------------------------
await page.click('.tabs .place[data-place="activity"]');
await page.click('.place-strip:not([hidden]) .tab[data-screen="jobs"]');
await page.waitForSelector("#jobs-root .jobs-table", { timeout: 3000 });
const jobRows = await page.$$eval("#jobs-root tbody tr", (r) => r.map((x) => ({ id: x.dataset.job, text: x.textContent, lost: x.classList.contains("lost"),
  buttons: [...x.querySelectorAll("button")].map((b) => b.textContent) })));
check("the board lists every recorded task", jobRows.length === 4, `${jobRows.length}`);
const lostRow = jobRows.find((r) => /rebuild/i.test(r.id));
check("a lost task is marked in words and by row, and says what it means", lostRow && lostRow.lost && /LOST/.test(lostRow.text) && /Nothing is watching/.test(lostRow.text), lostRow && lostRow.text.slice(0, 120));
const gate = jobRows.find((r) => /gates/.test(r.id));
check("a task started by an AI agent says so and shows its last news", /AI agent/.test(gate.text) && /run-runtimehost-gate/.test(gate.text) && /6m 30s/.test(gate.text), gate.text.slice(0, 160));
check("a running task offers Stop and Open log, not Restart", gate.buttons.includes("Stop") && gate.buttons.includes("Open log") && !gate.buttons.includes("Restart"), gate.buttons.join(","));
const ci = jobRows.find((r) => /bench/.test(r.id));
check("a task started by CI offers only Open log", ci.buttons.join(",") === "Open log", ci.buttons.join(","));
await page.click('tr[data-job$="gates"] button.destructive');
await page.waitForTimeout(200);
check("Stop asks the CLI to stop exactly that task", (await page.evaluate(() => window.__jobsActions)).join() === "stop:20261103T100000Z-gates", "");
check("this window's own operations are listed too", /install Java/.test(await page.textContent("#jobs-root .jobs-here")), "");
// polling happens only while the screen is the one being looked at
const calls1 = await page.evaluate(() => window.__jobsListCalls);
await page.evaluate(() => window.__npdevShowScreen("monitor"));
await page.waitForTimeout(100);
await page.evaluate(() => NPDevJobs.refresh(false));
check("a refresh while another screen is showing does nothing", (await page.evaluate(() => window.__jobsListCalls)) === calls1, "");
check("it polls every 10 seconds", (await page.evaluate(() => NPDevJobs.pollMs)) === 10000 && (await page.evaluate(() => NPDevJobs.isPolling())), "");
await page.evaluate(() => { window.__jobsEmpty = true; window.__npdevShowScreen("jobs"); });
await page.waitForTimeout(250);
check("no tasks yet says how to get some", /run_digest/.test(await page.textContent("#jobs-root")), "");
await page.evaluate(() => { window.__jobsEmpty = false; });

// ---- The New-app database card (dbsetup.js) -------------------------------------------------------------
// The card answers "where will the database run?" for the engine picked, by itself: what already runs here,
// whether Docker is usable, and the one next action -- use it, start it, create one, or fix Docker.
// Every state is driven through the real window against the CLI's own `db detect` shape (db-detect.json);
// only the Docker block of that object is varied.
{
  const detectFixture = fixture("db-detect.json");
  const withDocker = (docker, databases = detectFixture.databases) => Object.assign({}, detectFixture, { docker, databases });
  const DOCKER_OK = { status: "ok", detail: null, installed: true };
  const DOCKER_OFF = { status: "unavailable", detail: "error during connect: the system cannot find the file specified", installed: true };
  const DOCKER_MISSING = { status: "unavailable", detail: "docker is not on PATH", installed: false };
  const cardText = async () => (await page.textContent("#db-setup-card")).replace(/\s+/g, " ").trim();
  const settle = () => page.waitForTimeout(200);
  const pick = async (key) => { await page.selectOption("#new-app-engine", key); await settle(); };
  const setDetect = (d) => page.evaluate((x) => { window.__detect = x; }, d);

  await page.evaluate((engines) => { window.__engines = engines; }, fixture("engines.json").engines);
  await page.evaluate(async () => { await loadEngines(); window.__npdevShowScreen("apps"); NPDevDbSetup.setPollMs(120); });
  await settle();

  check("db card: an engine that needs no server shows nothing", (await cardText()) === "", await cardText());

  // -- Docker running, a Postgres is up, the only MySQL is a stopped container with no published port
  await setDetect(withDocker(DOCKER_OK));
  const engineLocal = await page.evaluate(async () => {
    await refreshEngineMatrix();
    const el = document.querySelector('.engine-local[data-engine="postgres"]');
    return el ? { text: el.textContent, title: el.title } : null;
  });
  check("engine panel: each engine says in one plain sentence whether it is usable here, the CLI detail is its tooltip",
    engineLocal && engineLocal.text === "Already running on this computer." && /localhost:15432/.test(engineLocal.title), JSON.stringify(engineLocal));
  await pick("mysql");
  let t = await cardText();
  check("db card: MySQL says plainly that no MySQL server is running", /No MySQL server is running on this machine\./.test(t), t);
  check("db card: the stopped MySQL container is listed, with why it cannot be used", /old-mysql/.test(t) && /cannot be used from here: it runs inside Docker without an open port/.test(t), t);
  check("db card: with Docker running and no server, creating one is offered and ticked", (await page.isChecked("#db-setup-create"))
    && /Create a new MySQL server in Docker when I press Create/.test(t), t);
  check("db card: it says what creating does (official image, local only, generated password, first download)",
    /official image/.test(t) && /only from this computer/.test(t) && /generated password/.test(t) && /downloads the image/.test(t), t);
  await page.locator("#new-app-form").screenshot({ path: path.join(OUT, "db-card-create.png") });

  await pick("postgres");
  t = await cardText();
  check("db card: a running Postgres is announced and offered", /Found a Postgres server running on this machine\./.test(t) && (await page.locator("#db-setup-card button", { hasText: "Use this" }).count()) === 1, t);
  check("db card: with a server found, creating a new one is NOT ticked by default", !(await page.isChecked("#db-setup-create")), "");
  await page.click("#db-setup-card button:has-text('Use this')");
  await settle();
  t = await cardText();
  check("db card: Use this fills host and port and ticks 'this server is mine'",
    (await page.inputValue("#new-app-db-host")) === "localhost" && (await page.inputValue("#new-app-db-port")) === "15432"
    && (await page.isChecked("#new-app-externally-provisioned")) && /Filled in postgres at localhost:15432/.test(t), t);
  check("db card: an adopted server turns the create option off", (await page.isDisabled("#db-setup-create")) && !(await page.isChecked("#db-setup-create")), "");
  await pick("mysql");
  check("db card: switching engine does not carry another engine's server into the form",
    (await page.inputValue("#new-app-db-host")) === "" && (await page.inputValue("#new-app-db-port")) === "" && !(await page.isChecked("#new-app-externally-provisioned")),
    `${await page.inputValue("#new-app-db-host")}:${await page.inputValue("#new-app-db-port")}`);

  // -- Docker missing: the guided install
  await setDetect(withDocker(DOCKER_MISSING, []));
  await pick("sqlserver");
  t = await cardText();
  check("db card: no Docker says so, and that Docker is how NPDev makes the server",
    /Docker is not installed/.test(t) && /create a SqlServer server for you in one click/.test(t), t);
  check("db card: there is no create option while Docker is missing", (await page.locator("#db-setup-create").count()) === 0, "");
  await page.click("#db-setup-card button:has-text('Install Docker, step by step')");
  await settle();
  t = await cardText();
  check("db card: the guided install shows its four steps", ["1. Install Docker Desktop.", "2. Restart if it asks.", "3. Start Docker Desktop and accept its terms.", "4. NPDev notices by itself."].every((x) => t.includes(x)), t);
  await page.locator("#new-app-form").screenshot({ path: path.join(OUT, "db-card-install.png") });
  check("db card: step 3 is not available before Docker is installed", await page.locator("#db-setup-card li", { hasText: "3. Start Docker Desktop" }).locator("button").isDisabled(), "");
  await page.click("#db-setup-card button:has-text('Open the installer')");
  await settle();
  check("db card: Open the installer asks the Manager to run it, and says to follow the other window",
    (await page.evaluate(() => window.__installCalls)) === 1 && /follow it there/.test(await cardText()), await cardText());
  // Docker gets installed (but is off): the card notices by itself
  await setDetect(withDocker(DOCKER_OFF, []));
  await page.waitForTimeout(500);
  t = await cardText();
  check("db card: it notices the install by itself and moves on to starting Docker", /Docker is installed but not running/.test(t), t);
  // ...and then Docker comes up
  await setDetect(withDocker(DOCKER_OK, []));
  await page.waitForTimeout(500);
  check("db card: when Docker comes up it offers to create the server, ticked", (await page.locator("#db-setup-create").count()) === 1 && (await page.isChecked("#db-setup-create")), await cardText());

  // -- declined admin prompt and no winget are different, honest messages
  await setDetect(withDocker(DOCKER_MISSING, []));
  await page.evaluate(() => { window.__installError = "the administrator prompt was declined"; });
  await pick("postgres"); await pick("sqlserver");
  await page.click("#db-setup-card button:has-text('Install Docker, step by step')");
  await page.click("#db-setup-card button:has-text('Open the installer')");
  await settle();
  check("db card: a declined administrator prompt is explained, and can be retried", /administrator prompt was declined/.test(await cardText()) && (await page.locator("#db-setup-card button", { hasText: "Open the installer" }).isEnabled()), await cardText());
  await page.evaluate(() => { window.__installError = "winget was not found on this computer"; });
  await page.click("#db-setup-card button:has-text('Open the installer')");
  await settle();
  check("db card: no winget offers Docker's download page", (await page.locator("#db-setup-card button", { hasText: "Open Docker's download page" }).count()) === 1, await cardText());
  await page.click("#db-setup-card button:has-text(\"Open Docker's download page\")");
  check("db card: ...which opens docker.com", /^https:\/\/www\.docker\.com\//.test(String(await page.evaluate(() => window.__opened))), "");
  await page.evaluate(() => { window.__installError = null; });

  // -- Docker installed but off
  await setDetect(withDocker(DOCKER_OFF, []));
  await pick("postgres"); await pick("mysql");
  t = await cardText();
  check("db card: Docker installed but off says so and offers to start it", /Docker is installed but not running/.test(t) && (await page.locator("#db-setup-card button", { hasText: "Start Docker Desktop" }).count()) === 1, t);
  await page.locator("#new-app-form").screenshot({ path: path.join(OUT, "db-card-docker-off.png") });
  await page.click("#db-setup-card button:has-text('Start Docker Desktop')");
  await settle();
  check("db card: Start Docker Desktop starts it and says it is waiting", (await page.evaluate(() => window.__dockerStarted)) === 1 && /Waiting for Docker to start/.test(await cardText()), await cardText());
  await setDetect(withDocker(DOCKER_OK, []));
  await page.waitForTimeout(500);
  check("db card: once Docker answers, the wait ends and the create option appears", (await page.locator("#db-setup-create").count()) === 1 && !/Waiting for Docker/.test(await cardText()), await cardText());

  // -- a stopped container that CAN be started
  const stopped = { source: "docker", engine: "mysql", name: "dev-mysql", image: "mysql:8.4", matchedBy: "image", state: "exited", running: false, host: "localhost", port: 3307, initArgs: null, note: "container is exited, not running -- `docker start dev-mysql` brings it up" };
  await setDetect(withDocker(DOCKER_OK, [stopped]));
  await pick("postgres"); await pick("mysql");
  t = await cardText();
  check("db card: a stopped MySQL container offers Start (and not the terminal instruction)", (await page.locator("#db-setup-card button:text-is('Start')").count()) === 1 && !/docker start dev-mysql/.test(t), t);
  await page.locator("#new-app-form").screenshot({ path: path.join(OUT, "db-card-stopped.png") });
  await page.click("#db-setup-card button:text-is('Start')");
  await settle();
  check("db card: Start starts exactly that container", (await page.evaluate(() => window.__startedContainer)) === "dev-mysql", "");

  // -- a database the person installed themselves, found on its default port (no container, no name)
  const listener = { source: "listener", engine: "postgres", name: null, image: null, matchedBy: "port", state: "listening", running: true, host: "localhost", port: 5432, initArgs: ["--engine", "postgres", "--db-host", "localhost", "--db-port", "5432"], note: "something answers on 5432; NPDev has not confirmed it is postgres -- `npdev db test-connection` does" };
  await setDetect(withDocker(DOCKER_OK, [listener]));
  await pick("mysql"); await pick("postgres");
  t = await cardText();
  check("db card: a database found on its port says what is known in one sentence, with no terminal command",
    /Something is answering on port 5432, but NPDev has not confirmed it is a postgres server\./.test(t) && !/npdev db test-connection/.test(t), t);

  // -- the create flow
  await setDetect(withDocker(DOCKER_OK, []));
  await pick("postgres"); await pick("mysql");
  await page.fill("#new-app-name", "shop");
  await page.fill("#new-app-parent", "D:\\Apps");
  await page.evaluate(() => { window.__provisionCalls = []; window.__createdApp = null; });
  await page.click("#new-app-create-btn");
  await page.waitForTimeout(500);
  const made = await page.evaluate(() => ({ prov: window.__provisionCalls, app: window.__createdApp }));
  check("db card: Create first makes the container, for this engine and this app", made.prov.length === 1 && made.prov[0].engine === "mysql" && made.prov[0].appName === "shop", JSON.stringify(made.prov));
  const dbFix = fixture("db-provision.json").provisioned;
  check("db card: the app is created against the container that was made, as a server it adopts",
    made.app && made.app.dbHost === dbFix.host && made.app.dbPort === dbFix.port && made.app.dbUser === dbFix.user
    && made.app.dbPassword === dbFix.password && made.app.externallyProvisioned === true && made.app.engine === "mysql", JSON.stringify(made.app));
  t = (await page.textContent("#new-app-status")).replace(/\s+/g, " ");
  check("db card: the result names the container and says it restarts with Docker", /created shop/.test(t) && /Docker container npdev-mysql/.test(t) && /starts again with Docker/.test(t), t);
  check("db card: after creating, a second create is not ticked for the next app", !(await page.isChecked("#db-setup-create")), "");

  // -- the create flow when Docker refuses
  await setDetect(withDocker(DOCKER_OK, []));
  await pick("postgres"); await pick("mysql");
  await page.evaluate(() => {
    window.__provisionAnswer = { ok: false, error: { code: "image-pull-failed", message: "Could not download mysql:8.4: offline", fix: "Check the internet connection and that Docker Desktop is signed in if it asks, then try again." } };
    window.__provisionCalls = []; window.__createdApp = null;
  });
  await page.fill("#new-app-name", "shop2");
  await page.click("#new-app-create-btn");
  await page.waitForTimeout(500);
  t = (await page.textContent("#new-app-status")).replace(/\s+/g, " ");
  check("db card: a failed container creation creates NO app and says why and what to do",
    (await page.evaluate(() => window.__createdApp)) === null && /not created: the MySQL server could not be created/.test(t) && /Could not download mysql:8.4: offline/.test(t) && /Check the internet connection/.test(t), t);
  await page.evaluate(() => {
    window.__provisionAnswer = null;
    // the support button the failure offered is drawn once, in the language of the moment: clear it before the language checks
    const el = document.getElementById("new-app-status");
    NPDevSupport.clearHelp(el);
    el.textContent = "";
  });

  // -- without Docker: two ways for Postgres, with a "?" that says which to pick
  await setDetect(withDocker(DOCKER_MISSING, []));
  await pick("mysql"); await pick("postgres");
  t = await cardText();
  check("db card: with no Docker, Postgres offers NPDev's own copy and a Windows service", /Install Postgres without Docker:/.test(t) && t.indexOf("without Docker:") < t.indexOf("Docker is not installed")
    && /NPDev's own Postgres \(recommended\)/.test(t) && /Postgres as a Windows service/.test(t), t);
  check("db card: the choice explanation stays closed until \"?\" is pressed", !/Not sure\?/.test(t), t);
  await page.click("#db-setup-card .db-help-btn"); await settle();
  t = await cardText();
  check("db card: \"?\" explains which to choose, recommending NPDev's own copy", /Not sure\? Choose NPDev's own Postgres/.test(t)
    && (await page.getAttribute("#db-setup-card .db-help-btn", "aria-expanded")) === "true", t);
  await page.locator("#new-app-form").screenshot({ path: path.join(OUT, "db-card-no-docker.png") });
  await page.click('#db-setup-card .db-option:has-text("recommended") button'); await settle();
  check("db card: choosing NPDev's own copy marks it and says Create installs it first",
    /✓ NPDev's own Postgres/.test(await cardText()) && (await page.evaluate(() => NPDevDbSetup.createWhere())) === "private", await cardText());
  await page.fill("#new-app-name", "shop3");
  await page.evaluate(() => { window.__provisionCalls = []; window.__createdApp = null; });
  await page.click("#new-app-create-btn");
  await page.waitForTimeout(500);
  const madeNd = await page.evaluate(() => ({ prov: window.__provisionCalls, app: window.__createdApp }));
  check("db card: Create asks the CLI for NPDev's own Postgres, then creates the app on it",
    madeNd.prov.length === 1 && madeNd.prov[0].placement === "private" && madeNd.prov[0].engine === "postgres" && !!madeNd.app, JSON.stringify(madeNd.prov));
  await setDetect(withDocker(DOCKER_MISSING, []));
  await pick("postgres"); await pick("mysql");
  check("db card: MySQL without Docker says plainly it needs Docker for now, and that Postgres does not",
    /Without Docker, NPDev cannot install MySQL for you yet/.test(await cardText()) && (await page.locator("#db-setup-card .db-option").count()) === 0, await cardText());
  await page.evaluate(() => { const el = document.getElementById("new-app-status"); NPDevSupport.clearHelp(el); el.textContent = ""; });

  // -- typing a connection by hand means "use THIS server"
  await setDetect(withDocker(DOCKER_OK, []));
  await pick("postgres"); await pick("mysql");
  check("db card: starts ticked", await page.isChecked("#db-setup-create"), "");
  await page.evaluate(() => { document.getElementById("new-app-connection-details").open = true; });
  await page.fill("#new-app-db-host", "db.internal");
  check("db card: typing your own connection unticks the create option", !(await page.isChecked("#db-setup-create")), "");

  // -- every state above, in Portuguese, leaves nothing untranslated
  await page.evaluate(() => NPDevI18n.setLang("pt"));
  await page.waitForTimeout(300);
  const ptStates = [
    ["mysql", withDocker(DOCKER_OK, [])], ["mysql", withDocker(DOCKER_OK, [stopped])], ["postgres", withDocker(DOCKER_OK)],
    ["mysql", withDocker(DOCKER_OFF, [])], ["mysql", withDocker(DOCKER_MISSING, [])], ["postgres", withDocker(DOCKER_MISSING, [])],
  ];
  const ptMissing = [];
  // Only what the Apps screen is showing: the other screens are not visited yet at this point (the I18N-1 block below
  // visits them all).
  const missingOnApps = () => page.evaluate(() => {
    const shown = document.getElementById("screen-apps").textContent.replace(/\s+/g, " ");
    return NPDevI18n.missingNow().filter((x) => shown.includes(x));
  });
  for (const [key, detect] of ptStates) {
    await setDetect(detect);
    await pick("sqlserver"); await pick(key);
    if (detect.docker.installed === false) { await page.click("#db-setup-card button:has-text('Instalar o Docker')"); await settle(); }
    if (key === "postgres" && detect.docker.installed === false) { await page.click("#db-setup-card .db-help-btn"); await settle(); }
    ptMissing.push(...(await missingOnApps()));
  }
  await pick("sqlserver");
  await setDetect(withDocker(DOCKER_MISSING, []));
  await page.click("#find-databases-btn"); await settle();
  ptMissing.push(...(await missingOnApps()));
  check("db card (pt): no state leaves English on screen", ptMissing.length === 0, JSON.stringify([...new Set(ptMissing)].slice(0, 8)));
  await setDetect(withDocker(DOCKER_OK, []));
  await pick("postgres"); await pick("mysql");
  check("db card (pt): the headline and the create option read in Portuguese",
    /Nenhum servidor MySQL está rodando neste computador\./.test(await cardText()) && /Criar um novo servidor MySQL no Docker quando eu clicar em Criar/.test(await cardText()), await cardText());
  await setDetect(withDocker(DOCKER_OK));
  const ptEngine = await page.evaluate(async () => {
    await refreshEngineMatrix();
    await new Promise((r) => setTimeout(r, 300));
    const pick = (k) => document.querySelector(`.engine-local[data-engine="${k}"]`);
    return { text: pick("postgres").textContent, title: pick("postgres").title, h2title: pick("h2local").title };
  });
  check("engine panel (pt): the sentence and its CLI tooltip read in Portuguese",
    ptEngine.text === "Já está rodando neste computador." && /^já está rodando aqui \(localhost:15432\)/.test(ptEngine.title)
      && /^roda dentro do próprio processo/.test(ptEngine.h2title), JSON.stringify(ptEngine));
  await page.evaluate(() => NPDevI18n.setLang("en"));
  await page.waitForTimeout(300);
  // -- The standalone Docker assistant (Settings > Install): the same steps, reachable with no engine picked.
  await pick("h2local");
  const helpText = async () => (await page.textContent("#docker-assistant")).replace(/\s+/g, " ").trim();
  await page.evaluate(() => window.__npdevShowScreen("install"));
  await page.evaluate(async () => { await refreshJdkStatus(); await refreshPythonStatus(); });
  const stepText = async (id) => (await page.textContent(`.install-step:has(#${id})`)).replace(/\s+/g, " ");
  t = await stepText("jdk-status");
  check("java assistant: no Java says so in plain words, with one visible button", /Java is not on this computer yet\./.test(t)
    && /No permission is needed/.test(t) && (await page.isVisible("#jdk-install-btn")) && /Install Java for NPDev/.test(await page.textContent("#jdk-install-btn")), t);
  // A Java the machine already has (system) or NPDev's own copy (portable) is simply ready: no button, the
  // path only under Details. This is the state a developer machine is in; the screen must not say "not here yet".
  for (const [label, jdk] of [
    ["system", { portableInstalled: false, systemJava: "C:\\Java\\jdk-17", systemJavaVersion: "17.0.11", resolved: "system", path: null }],
    ["portable", { portableInstalled: true, systemJava: null, systemJavaVersion: null, resolved: "portable", path: "C:\\NPDev\\jdk" }],
  ]) {
    await page.evaluate(async (j) => { window.__jdk = j; await refreshJdkStatus(); }, jdk);
    t = await stepText("jdk-status");
    check(`java assistant: a ${label} Java is simply ready, with no install button`, /✓ Java is ready\./.test(t)
      && !/not on this computer yet/.test(t) && !(await page.isVisible("#jdk-install-btn")) && !(await page.isVisible("#jdk-details-text")), t);
  }
  await page.evaluate(async () => { window.__jdk = null; await refreshJdkStatus(); });
  t = await stepText("python-status");
  check("python assistant: a Python already here is simply ready, its path only under Details", /✓ Python is ready\./.test(t)
    && !(await page.isVisible("#python-install-btn")) && !(await page.isVisible("#python-details-text")), t);
  // -- Install step 3: one button downloads the NEWEST NPDev and prepares it
  await page.evaluate(async () => {
    window.__tags = [{ name: "v9.2.0", committed_at: "2026-11-01T00:00:00Z" }, { name: "v9.1.0", committed_at: "2026-10-01T00:00:00Z" }];
    window.__npdevVersion = null; window.__setupDone = false; window.__setupRuns = 0;
    await refreshTagList(false); await refreshSetupStatus();
  });
  check("npdev assistant: with no NPDev, one Install NPDev button is offered in plain words",
    (await page.isVisible("#npdev-easy-btn")) && /NPDev is not on this computer yet/.test(await page.textContent("#npdev-easy-status")), await page.textContent("#npdev-easy-status"));
  await page.click("#npdev-easy-btn");
  await page.waitForTimeout(600);
  check("npdev assistant: it downloads the newest version and then prepares it, and says so",
    (await page.evaluate(() => window.__installedTag)) === "v9.2.0" && (await page.evaluate(() => window.__setupRuns)) === 1
    && /NPDev v9\.2\.0 is installed/.test(await page.textContent("#npdev-easy-status")) && !(await page.isVisible("#npdev-easy-btn"))
    && /NPDev is prepared/.test(await page.textContent("#setup-status")), await page.textContent("#npdev-easy-status") + " | " + await page.textContent("#setup-status"));
  check("npdev assistant: a successful preparation hides its technical log", !(await page.isVisible("#setup-log")), await page.textContent("#setup-log"));
  // 0.13.20: with "Use local repo" on, setup_status reports currentVersion as "local checkout (<path>)", which step 3
  // interpolates into "NPDev {version} is installed." -- in Portuguese the label must not stay an English fragment.
  await page.evaluate(async () => { window.__npdevVersion = "local checkout (C:\\Dev\\NPDev)"; await refreshSetupStatus(); });
  await page.evaluate(() => NPDevI18n.setLang("pt")); await page.waitForTimeout(300);
  t = (await page.textContent("#npdev-easy-status")).trim();
  check("npdev assistant (pt): a local checkout is named in Portuguese, not an English fragment",
    t === "✓ O NPDev da sua cópia local (C:\\Dev\\NPDev) está instalado." && !/checkout/.test(t), t);
  await page.evaluate(() => NPDevI18n.setLang("en")); await page.waitForTimeout(300);
  t = (await page.textContent("#npdev-easy-status")).trim();
  check("npdev assistant (en): a local checkout still reads in English", t === "✓ NPDev local checkout (C:\\Dev\\NPDev) is installed.", t);
  await page.evaluate(async () => { window.__tags = []; window.__npdevVersion = null; window.__setupDone = false; await refreshTagList(false); await refreshSetupStatus(); });
  await setDetect(withDocker(DOCKER_OK, []));
  await page.evaluate(() => NPDevDbSetup.refreshAssistant()); await settle();
  t = await helpText();
  check("docker assistant: Docker running says it is ready and what that gives you", /Docker is ready\./.test(t) && /NPDev can now make that database for you/.test(t), t);
  await setDetect(withDocker(DOCKER_MISSING, []));
  await page.evaluate(() => { window.__wsl = { applicable: true, installed: false }; window.__wslInstallCalls = 0; });
  await page.evaluate(() => NPDevDbSetup.refreshAssistant()); await settle();
  t = await helpText();
  check("docker assistant: no Docker shows the guided steps at once, no extra click", /Docker is not installed on this computer\./.test(t) && t.includes("1. Install Docker Desktop.") && t.includes("4. NPDev notices by itself."), t);
  check("docker assistant: missing WSL is the first step, explained in plain words", /First: turn on WSL, the part of Windows that Docker runs on\./.test(t), t);
  await page.locator("#screen-install .install-step:has(#docker-assistant)").screenshot({ path: path.join(OUT, "docker-assistant-missing.png") });
  await page.click("#docker-assistant button:has-text('Turn on WSL')"); await settle();
  check("docker assistant: Turn on WSL opens the installer and says to restart after", (await page.evaluate(() => window.__wslInstallCalls)) === 1 && /restart the computer/.test(await helpText()), await helpText());
  await page.evaluate(() => { window.__wsl = { applicable: true, installed: true }; });
  await page.evaluate(() => NPDevDbSetup.refreshAssistant()); await settle();
  check("docker assistant: with WSL on, the WSL step is gone", !/turn on WSL/.test(await helpText()), await helpText());
  await page.evaluate(() => { window.__wsl = { applicable: true, installed: false }; });
  await page.evaluate(() => NPDevI18n.setLang("pt")); await page.waitForTimeout(300);
  const ptHelpMissing = [];
  for (const d of [withDocker(DOCKER_OK, []), withDocker(DOCKER_OFF, []), withDocker(DOCKER_MISSING, [])]) {
    await setDetect(d);
    await page.evaluate(() => NPDevDbSetup.refreshAssistant()); await settle();
    ptHelpMissing.push(...(await page.evaluate(() => {
      const shown = document.getElementById("screen-install").textContent.replace(/\s+/g, " ");
      return NPDevI18n.missingNow().filter((x) => shown.includes(x));
    })));
  }
  check("docker assistant (pt): no state leaves English on screen", ptHelpMissing.length === 0, JSON.stringify([...new Set(ptHelpMissing)].slice(0, 8)));
  await page.evaluate(() => NPDevI18n.setLang("en")); await page.waitForTimeout(300);
  await page.evaluate(() => { window.__engines = []; window.__detect = null; window.__wsl = undefined; NPDevDbSetup.stop(); window.__npdevShowScreen("apps"); });
  await page.evaluate(() => refreshEngineMatrix());
}

// ---- Publish online (cloud.js): keys, ready, running, owner, error, online, delete ------------------------------------
// One real walk through the screen, against the real `npdev host deploy` documents (host-cloud-*.json) and a stub of the
// five Rust commands. The rules it holds the screen to: ONE card at a time with ONE main button, every fold closed until
// the person opens it, a key is typed into a masked box that is emptied at once and never shows up anywhere in the page,
// no code and no path in the card's own text, and the same screen again in Portuguese with nothing left in English.
{
  const APP = "D:\\Apps\\myapp";
  const OTHER = "D:\\Apps\\other";
  const SECRET = "rnd_TEST_not_a_real_key_0123456789";
  const FX = await page.evaluate(() => window.__FIXTURES__.cloud);
  const NOT_DEPLOYED = { ok: true, action: "status", deployed: false };
  const cloudKept = await page.evaluate(() => window.NPDevWorkspace.current());
  const settle = (ms = 250) => page.waitForTimeout(ms);
  const calls = () => page.evaluate(() => window.__cloudCalls || []);
  const callsOf = async (cmd, pick) => (await calls()).filter((c) => c.cmd === cmd && (!pick || pick(c)));
  const answers = (a) => page.evaluate((x) => { window.__cloudAnswers = Object.assign(window.__cloudAnswers || {}, x); }, a);
  const fire = (payload) => page.evaluate((p) => { (window.__listeners["cloud-event"] || []).forEach((f) => f({ payload: p })); }, payload);
  const narrate = (l) => fire({ appDir: APP, kind: "narration", line: l });
  const cards = () => page.$$eval("#screen-cloud .cloud-card", (c) => c.filter((x) => x.getClientRects().length).map((x) => x.dataset.card));
  const cardText = () => page.evaluate(() => { const c = document.querySelector("#screen-cloud .cloud-card"); return c ? c.innerText.replace(/\s+/g, " ").trim() : ""; });
  const openFolds = () => page.$$eval("#screen-cloud details", (d) => d.filter((x) => x.open).length);
  const mains = () => page.$$eval("#screen-cloud .cloud-main", (b) => b.filter((x) => x.getClientRects().length).map((x) => `${x.textContent}${x.disabled ? " (disabled)" : ""}`));
  const steps = () => page.$$eval("#cloud-run-steps .cloud-step", (l) => l.map((x) => x.dataset.status).join(","));
  const noSecret = () => page.evaluate((s) => {
    const inputs = [...document.querySelectorAll("input, textarea")].map((i) => i.value);
    return !document.documentElement.outerHTML.includes(s) && !document.body.innerText.includes(s) && !inputs.some((v) => v.includes(s))
      && !JSON.stringify(localStorage).includes(s) && !JSON.stringify(sessionStorage).includes(s);
  }, SECRET);
  // Every visible piece of text on the screen, one string per text node, for the English-versus-Portuguese comparison.
  const leaves = () => page.evaluate(() => {
    const out = [];
    const walker = document.createTreeWalker(document.getElementById("screen-cloud"), NodeFilter.SHOW_TEXT);
    for (let n; (n = walker.nextNode());) {
      const s = n.textContent.replace(/\s+/g, " ").trim();
      const p = n.parentElement;
      if (!s || !p || p.closest("code, [aria-hidden='true'], #cloud-run-note") || !(p.offsetParent || p.getClientRects().length)) continue; // the raw CLI line is data
      // text inside a CLOSED fold is not on screen (only its summary is)
      const summary = p.closest("summary");
      let hidden = false;
      for (let d = p.closest("details"); d; d = d.parentElement && d.parentElement.closest("details")) if (!d.open && !(summary && summary.parentElement === d)) hidden = true;
      if (!hidden) out.push(s);
    }
    return out;
  });
  const KEEP = /^(Render|Neon|GitHub|myapp)$|myapp|:\/\/|workspace|\.env|^[A-Z_]+$/i; // names and data, not sentences
  const ptPass = async (label, shot) => {
    const en = await leaves();
    await page.evaluate(() => NPDevI18n.setLang("pt"));
    await settle(350);
    const pt = await leaves();
    if (shot) await page.screenshot({ path: path.join(OUT, shot), fullPage: true });
    await page.evaluate(() => NPDevI18n.setLang("en"));
    await settle(350);
    const same = pt.filter((s) => en.includes(s) && /[A-Za-z]{3}/.test(s) && !KEEP.test(s));
    check(`publish online (pt): ${label}: no sentence is left in English`, pt.length > 0 && same.length === 0, JSON.stringify(same.slice(0, 8)));
  };
  const axeCloud = async (label, selector = "#screen-cloud") => {
    await settle(350);
    if (!(await page.evaluate(() => typeof window.axe !== "undefined"))) await page.addScriptTag({ content: AXE_SRC });
    const bad = await page.evaluate(async (sel) => {
      const r = await window.axe.run(document.querySelector(sel), { runOnly: { type: "tag", values: ["wcag2a", "wcag2aa", "wcag21aa", "best-practice"] } });
      return r.violations.filter((v) => v.impact === "critical" || v.impact === "serious").map((v) => `${v.id}: ${v.nodes.slice(0, 2).map((n) => n.target.join(" ")).join(" | ")}`);
    }, selector);
    check(`publish online: axe finds no critical or serious problem on ${label}`, bad.length === 0, JSON.stringify(bad));
  };
  const shot = (name) => page.screenshot({ path: path.join(OUT, name), fullPage: true });
  const select = (dir, name) => page.evaluate((a) => window.NPDevWorkspace.select(a), { name, appDir: dir });

  await page.evaluate(() => {
    window.__cloudCalls = []; window.__cloudKeys = {}; window.__cloudAnswers = {}; window.__opened = null; window.__clip = null;
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText: async (t) => { window.__clip = t; } } });
  });
  await answers({ status: NOT_DEPLOYED, plan: FX.plan });
  await select(APP, "myapp");

  // -- where it lives: a tab of My apps, right after Share
  await page.click('.tabs .place[data-place="apps"]');
  const tabs = await page.$$eval(".place-strip:not([hidden]) .tab", (t) => t.map((x) => [x.dataset.screen, x.textContent.trim()]));
  const iShare = tabs.findIndex((t) => t[0] === "hosting");
  check("publish online: it is a tab of My apps right after Share, named Publish online", iShare >= 0 && tabs[iShare + 1] && tabs[iShare + 1][0] === "cloud" && tabs[iShare + 1][1] === "Publish online", JSON.stringify(tabs));
  await page.click('.place-strip:not([hidden]) .tab[data-screen="cloud"]');
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="keys"]', { timeout: 3000 });

  // -- card 1: no key yet
  check("publish online: it opens with a short title and ONE plain sentence", (await page.textContent("#cloud-title")) === "Publish online"
    && /^Put your app on the internet/.test((await page.textContent("#cloud-lead")).trim()) && (await page.textContent("#cloud-lead")).split(".").length <= 2, await page.textContent("#cloud-lead"));
  check("publish online: with no key yet there is exactly ONE card, asking to connect the accounts", JSON.stringify(await cards()) === '["keys"]' && /^Connect your accounts/.test(await cardText()), JSON.stringify(await cards()));
  const rows = await page.$$eval(".cloud-keyrow", (r) => r.map((x) => [x.dataset.provider, x.innerText.replace(/\s+/g, " ").trim()]));
  check("publish online: Render and Neon are required, GitHub is optional, and each row offers Add key",
    rows.length === 3 && rows.map((r) => r[0]).join() === "render,neon,github" && /Render.*Required.*Add key/.test(rows[0][1]) && /Neon.*Required.*Add key/.test(rows[1][1]) && /GitHub.*Optional.*Add key/.test(rows[2][1]), JSON.stringify(rows));
  check("publish online: the page starts with every fold closed", (await openFolds()) === 0, `${await openFolds()} open`);
  check("publish online: the card has ONE main button, and it names the next step", JSON.stringify(await mains()) === '["Add the Render key"]', JSON.stringify(await mains()));
  check("publish online: the card's own text has no path, address or command", !/[A-Za-z]:\\|https?:|\bnpdev [a-z]|--[a-z]|[A-Z]{2,}_[A-Z_]+/.test(await cardText()), await cardText());
  check("publish online: the progress announcer is a polite live region", (await page.getAttribute("#cloud-announce", "aria-live")) === "polite" && (await page.getAttribute("#cloud-announce", "role")) === "status", "");
  await axeCloud("the keys card");
  await shot("cloud-keys.png");

  // keyboard: Add key opens the form and puts the cursor in the box
  await page.focus('.cloud-keyrow[data-provider="render"] button');
  await page.keyboard.press("Enter");
  await page.waitForSelector("#cloud-key-render");
  check("publish online: Add key (by keyboard) opens ONE masked box with the cursor in it and its help still closed",
    (await page.$eval("#cloud-key-render", (i) => i.type)) === "password" && (await page.$$(".cloud-keyform")).length === 1
    && (await page.evaluate(() => document.activeElement && document.activeElement.id)) === "cloud-key-render"
    && (await page.$eval('details[data-fold="keyhelp-render"]', (d) => d.open)) === false, "");
  await page.click('details[data-fold="keyhelp-render"] > summary');
  const helpSteps = await page.$$eval('details[data-fold="keyhelp-render"] li', (l) => l.length);
  check("publish online: the help is three plain steps and a button to the provider's key page", helpSteps === 3, `${helpSteps}`);
  await page.click('details[data-fold="keyhelp-render"] button');
  await settle(100);
  check("publish online: that button opens the Render key page", (await page.evaluate(() => window.__opened)) === "https://dashboard.render.com/u/settings#api-keys", String(await page.evaluate(() => window.__opened)));
  await ptPass("the keys card with a form and its help open", "cloud-keys-pt.png");

  // save, with the answer held back: the box must already be empty
  await page.evaluate(() => { window.__cloudHold = true; });
  await page.fill("#cloud-key-render", SECRET);
  await page.click('.cloud-keyform button[type="submit"]');
  await settle(150);
  check("publish online: the box is emptied the moment Save is pressed, before the answer comes back",
    (await page.$eval("#cloud-key-render", (i) => i.value)) === "" && (await noSecret()), "");
  check("publish online: Save sends the provider and the key to the Rust command", JSON.stringify((await callsOf("cloud_key_save")).map((c) => [c.provider, c.keyLength])) === JSON.stringify([["render", SECRET.length]]), JSON.stringify(await callsOf("cloud_key_save")));
  await page.evaluate(() => { window.__cloudHold = false; window.__cloudRelease(); });
  await settle(300);
  const renderRow = await page.$eval('.cloud-keyrow[data-provider="render"]', (r) => r.innerText.replace(/\s+/g, " ").trim());
  check("publish online: the saved key shows Connected, never the key, and the next step moves on to Neon",
    /Connected ✓/.test(renderRow) && /Key saved\. It will not be shown again\./.test(renderRow) && JSON.stringify(await mains()) === '["Add the Neon key"]' && (await noSecret()), renderRow);

  // a refused key: the reason is shown, the form stays, the key is not echoed
  await page.click('.cloud-keyrow[data-provider="neon"] button');
  await page.evaluate(() => { window.__cloudSaveError = "Neon refused that key (401)"; });
  await page.fill("#cloud-key-neon", SECRET + "x");
  await page.press("#cloud-key-neon", "Enter");
  await settle(300);
  const neonMsg = await page.$eval('.cloud-keyrow[data-provider="neon"] .cloud-msg.bad', (m) => [m.textContent, m.getAttribute("role")]).catch(() => null);
  check("publish online: a key the Rust side refuses shows the reason in an alert, keeps the form, and still never echoes the key",
    neonMsg && /Neon refused that key/.test(neonMsg[0]) && neonMsg[1] === "alert" && (await page.$("#cloud-key-neon")) !== null
    && (await page.$eval("#cloud-key-neon", (i) => i.value)) === "" && (await noSecret()), JSON.stringify(neonMsg));
  await page.evaluate(() => { window.__cloudSaveError = null; });
  await page.fill("#cloud-key-neon", SECRET);
  await page.click('.cloud-keyform button[type="submit"]');
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="ready"]', { timeout: 3000 });
  check("publish online: with the second key saved the status is read and the card becomes Ready to publish",
    (await callsOf("host_cloud_run", (c) => c.action === "status" && c.appDir === APP)).length >= 1 && (await noSecret()), "");

  // -- card 2: ready
  check("publish online: Ready is ONE card with ONE enabled main button, Publish", JSON.stringify(await cards()) === '["ready"]' && JSON.stringify(await mains()) === '["Publish"]' && /^Ready to publish/.test(await cardText()), await cardText());
  check("publish online: Ready starts with every fold closed (More options, How does this work?)", (await openFolds()) === 0, `${await openFolds()} open`);
  await axeCloud("the ready card");
  await page.click("#cloud-main");
  await settle(200);
  check("publish online: Publish without a repository address asks for it, in an alert, and starts nothing",
    /Type the address of your empty repository first\./.test(await page.textContent("#cloud-root .cloud-msg.bad")) && (await callsOf("host_cloud_deploy_start")).length === 0 && (await page.$("#cloud-repo")) !== null, "");
  await page.fill("#cloud-repo", "https://github.com/me/myapp");
  check("publish online: typing the address answers the reminder, which goes away", (await page.$("#cloud-root .cloud-msg.bad")) === null, "");
  await page.click("#cloud-plan-btn");
  await page.waitForSelector(".cloud-planlist li", { timeout: 3000 });
  const dry = await callsOf("host_cloud_run", (c) => c.dryRun === true);
  const planRows = await page.$$eval(".cloud-planlist li", (l) => l.map((x) => x.textContent));
  check("publish online: Show what will happen asks the CLI for a dry run with the repository and lists plain-word steps",
    dry.length === 1 && dry[0].action === "deploy" && dry[0].repo === "https://github.com/me/myapp" && planRows.length === FX.plan.steps.length
    && planRows[0] === "Create a private repository on GitHub" && planRows.every((r) => !/[a-z]+-[a-z]+/.test(r)), JSON.stringify([dry, planRows]));
  await shot("cloud-ready.png");
  await ptPass("the ready card with More options and the plan open", "cloud-ready-pt.png");
  // with a GitHub key the default is "create a repository for me", private unless the box is ticked
  await page.evaluate(async () => { window.__cloudKeys.github = true; await window.__npdevRefreshCloud(); });
  await settle(250);
  check("publish online: with a GitHub key the repository is created for the person and is private unless Public is ticked",
    (await page.$("#cloud-repo")) === null && (await page.$eval("#cloud-public", (c) => c.checked)) === false && (await page.$eval("#cloud-code-create", (r) => r.checked)), "");
  await page.check("#cloud-public");
  await page.click("#cloud-plan-btn");
  await settle(300);
  const dry2 = await callsOf("host_cloud_run", (c) => c.dryRun === true);
  check("publish online: the dry run now carries public:true and no repository address", dry2.length === 2 && dry2[1].public === true && !("repo" in dry2[1]), JSON.stringify(dry2[1]));

  // -- card 3: running (events), then the owner question, then errors, then online
  await page.evaluate(() => {
    window.__announceChanges = 0;
    new MutationObserver(() => { window.__announceChanges++; }).observe(document.getElementById("cloud-announce"), { childList: true, characterData: true, subtree: true });
  });
  await page.click("#cloud-main");
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="running"]', { timeout: 3000 });
  const start1 = await callsOf("host_cloud_deploy_start");
  check("publish online: Publish starts the deploy with the app folder and the public choice only", start1.length === 1 && start1[0].appDir === APP && start1[0].public === true && !("repo" in start1[0]), JSON.stringify(start1));
  check("publish online: running is ONE card, with a disabled main button and the technical log folded",
    JSON.stringify(await cards()) === '["running"]' && JSON.stringify(await mains()) === '["Publishing… (disabled)"]'
    && (await page.$eval('details[data-fold="log"]', (d) => d.open)) === false && (await page.$$("#cloud-run-steps .cloud-step")).length === 6 && (await steps()) === "running,pending,pending,pending,pending,pending", await steps());
  for (const l of [
    "exported 214 files to D:\\x\\deploy",
    "creating the repository myapp on GitHub",
    "putting the code on the repository (git push)",
    "the Neon database already exists: reusing it",
  ]) await narrate("npdev: " + l);
  await settle(100);
  check("publish online: the real narration lines move the six steps, in order", (await steps()) === "done,done,done,running,pending,pending", await steps());
  check("publish online: a step that was already there says so", /already there/.test(await page.textContent('#cloud-run-steps [data-step="database"]')), "");
  await narrate("npdev: creating the Render service (free plan)");
  await narrate("npdev: something this screen has never heard of");
  await settle(100);
  check("publish online: the Render step starts, the database step is done, and an unknown line is kept as a plain note",
    (await steps()) === "done,done,done,done,running,pending" && (await page.textContent("#cloud-run-note")) === "something this screen has never heard of", `${await steps()} / ${await page.textContent("#cloud-run-note")}`);
  // leave the screen and come back while it runs: the card is still the running card, and what happened meanwhile is kept
  await page.evaluate(() => window.__npdevShowScreen("monitor"));
  await narrate("npdev: waiting for Render to build and start the app (a few minutes)");
  const statusCallsBefore = (await callsOf("host_cloud_run", (c) => c.action === "status")).length;
  await page.evaluate(() => window.__npdevShowScreen("cloud"));
  await settle(300);
  check("publish online: leaving and coming back shows the same running card, with what happened meanwhile",
    JSON.stringify(await cards()) === '["running"]' && (await steps()) === "done,done,done,done,done,running", await steps());
  check("publish online: while it runs the screen does not ask the CLI for a status", (await callsOf("host_cloud_run", (c) => c.action === "status")).length === statusCallsBefore, "");
  const logText = await page.textContent("#cloud-run-log");
  check("publish online: every line, even the unknown one, is in the technical log", /exported 214 files/.test(logText) && /something this screen has never heard of/.test(logText) && /waiting for Render/.test(logText), logText);
  check("publish online: the screen reader hears at most one progress update in this burst (throttled)", (await page.evaluate(() => window.__announceChanges)) <= 2, `${await page.evaluate(() => window.__announceChanges)}`);
  await axeCloud("the running card");
  await shot("cloud-running.png");
  await ptPass("the running card", "cloud-running-pt.png");

  // the deploy needs to know which Render workspace
  await fire({ appDir: APP, kind: "done", result: FX.needsOwner });
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="owner"]', { timeout: 3000 });
  const owners = await page.$$eval('input[name="cloud-owner"]', (r) => r.map((x) => [x.value, x.checked, x.closest("label").textContent.trim()]));
  check("publish online: NEEDS_OWNER becomes a picker of the workspaces, the first chosen, with no code shown",
    JSON.stringify(await cards()) === '["owner"]' && JSON.stringify(owners) === JSON.stringify([["tea-fake0001", true, "Fake workspace"], ["tea-fake0002", false, "Second workspace"]])
    && JSON.stringify(await mains()) === '["Continue"]' && !/NEEDS_OWNER|--workspace/.test(await cardText()), JSON.stringify(owners));
  await shot("cloud-owner.png");
  await ptPass("the workspace picker", "cloud-owner-pt.png");
  await page.check('input[name="cloud-owner"][value="tea-fake0002"]');
  await page.click("#cloud-main");
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="running"]', { timeout: 3000 });
  const start2 = await callsOf("host_cloud_deploy_start");
  check("publish online: Continue starts the deploy again with the chosen workspace", start2.length === 2 && start2[1].workspace === "tea-fake0002" && start2[1].public === true, JSON.stringify(start2[1]));
  check("publish online: a second run starts from a clean list of steps", (await steps()) === "running,pending,pending,pending,pending,pending", await steps());

  // a rate limit: friendly words, Try again, and the code only inside a closed fold
  const providerError = (status) => ({ ok: false, exitCode: 1, error: { code: "PROVIDER_ERROR", message: `render answered ${status}`, fix: "wait and run it again",
    details: { provider: "render", status, undone: [{ kind: "neon", ok: true }], leftBehind: [] } } });
  await fire({ appDir: APP, kind: "done", result: providerError(429) });
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="error"]', { timeout: 3000 });
  check("publish online: an error is ONE card with plain words and a main button, and the code stays inside a closed fold",
    JSON.stringify(await cards()) === '["error"]' && /^Too many requests/.test(await cardText()) && !/PROVIDER_ERROR|429/.test(await cardText())
    && JSON.stringify(await mains()) === '["Try again"]' && (await page.$eval('details[data-fold="errdetails"]', (d) => !d.open && /PROVIDER_ERROR/.test(d.textContent))), await cardText());
  check("publish online: what NPDev undid is told in plain words", /Neon database/.test(await cardText()), await cardText());
  await shot("cloud-error.png");
  await ptPass("the error card", "cloud-error-pt.png");
  await page.click("#cloud-main");
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="running"]', { timeout: 3000 });
  check("publish online: Try again starts the deploy again with the same choices", (await callsOf("host_cloud_deploy_start")).length === 3, "");
  await fire({ appDir: APP, kind: "done", result: providerError(401) });
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="error"]', { timeout: 3000 });
  check("publish online: a refused key says so and offers to replace that key", /^Render refused the key/.test(await cardText()) && JSON.stringify(await mains()) === '["Replace the Render key"]', await cardText());
  await page.click("#cloud-err-close");
  await settle(200);
  check("publish online: Close puts the screen back on Ready", JSON.stringify(await cards()) === '["ready"]', JSON.stringify(await cards()));

  // -- the same app again, to the end
  await page.click("#cloud-main");
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="running"]', { timeout: 3000 });
  await fire({ appDir: APP, kind: "done", result: FX.done });
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="online"]', { timeout: 3000 });
  check("publish online: a finished deploy shows the address, large, with Open and Copy",
    JSON.stringify(await cards()) === '["online"]' && /^Your app is online/.test(await cardText()) && (await page.textContent("#cloud-url")) === FX.done.url
    && JSON.stringify(await mains()) === '["Open"]' && (await page.$("#cloud-copy")) !== null, await cardText());
  check("publish online: the screen reader is told when it is online", /Your app is online\./.test(await page.textContent("#cloud-announce")), await page.textContent("#cloud-announce"));
  // fresh folds: another app and back (the folds belong to the app on screen)
  await answers({ status: FX.status });
  await select(OTHER, "other");
  await settle(300);
  await select(APP, "myapp");
  await page.waitForSelector('#screen-cloud .cloud-card[data-card="online"]', { timeout: 3000 });
  check("publish online: coming back to the app shows the online card again with every fold closed", (await openFolds()) === 0 && /^Your app is online/.test(await cardText()), `${await openFolds()} open`);
  await axeCloud("the online card");
  await shot("cloud-online.png");
  await page.click("#cloud-main");
  await settle(100);
  check("publish online: Open opens the address in the browser", (await page.evaluate(() => window.__opened)) === FX.done.url, String(await page.evaluate(() => window.__opened)));
  await page.click("#cloud-copy");
  await settle(100);
  check("publish online: Copy address puts the address on the clipboard", (await page.evaluate(() => window.__clip)) === FX.done.url && /Copied/.test(await page.textContent("#cloud-flash")), String(await page.evaluate(() => window.__clip)));
  check("publish online: it says the login key is saved here without showing a path first",
    /Your login key is saved on this computer\./.test(await cardText()) && !/host-cloud-keys/.test(await cardText()), await cardText());
  await page.click("#cloud-showpath");
  const pathText = await page.textContent(".cloud-path code");
  check("publish online: Show where reveals only the keys-file path, never a key", pathText === FX.done.keysFile && !/NPDEV_CLOUD_LOGIN_KEY/.test(await page.textContent("#cloud-root")), pathText);
  await page.click("#cloud-showpath");
  // the guide, by hand
  await page.evaluate(() => { window.__guideShown = null; window.__guideReal = [window.guideById, window.showGuide]; window.guideById = () => ({ id: "render-neon" }); window.showGuide = (id) => { window.__guideShown = id; }; });
  await page.click("#cloud-guide");
  await settle(100);
  check("publish online: the quiet guide link opens the render-neon step-by-step guide", (await page.evaluate(() => window.__guideShown)) === "render-neon", String(await page.evaluate(() => window.__guideShown)));
  await page.evaluate(() => { [window.guideById, window.showGuide] = window.__guideReal; });
  await page.click("#cloud-guide");
  await settle(200);
  check("publish online: with no guide loaded the link still lands on the Share screen", (await page.evaluate(() => window.__npdevCurrentScreen)) === "hosting", String(await page.evaluate(() => window.__npdevCurrentScreen)));
  await page.evaluate(() => window.__npdevShowScreen("cloud"));
  await settle(300);

  // pause, resume, and an app that is still starting
  await page.click('details[data-fold="more"] > summary');
  await answers({ suspend: { ok: true, status: "suspended" }, resume: { ok: true, status: "live" } });
  await ptPass("the online card with More options open", "cloud-online-pt.png");
  await page.click("#cloud-pause");
  await settle(300);
  check("publish online: Pause the app asks the CLI to suspend and the card says it is paused, with Resume as the main button",
    (await callsOf("host_cloud_run", (c) => c.action === "suspend")).length === 1 && /^Your app is paused/.test(await cardText()) && JSON.stringify(await mains()) === '["Resume"]', await cardText());
  await page.click("#cloud-main");
  await settle(300);
  check("publish online: Resume brings it back online", (await callsOf("host_cloud_run", (c) => c.action === "resume")).length === 1 && /^Your app is online/.test(await cardText()), await cardText());
  await answers({ status: Object.assign({}, FX.status, { recordedStatus: "unhealthy" }) });
  await page.evaluate(() => window.__npdevRefreshCloud());
  await settle(300);
  check("publish online: an app that is still starting offers Check again", /^Almost online/.test(await cardText()) && JSON.stringify(await mains()) === '["Check again"]', await cardText());
  await answers({ status: FX.status });
  await page.click("#cloud-main");
  await settle(300);
  check("publish online: Check again reads the status and finds it online", /^Your app is online/.test(await cardText()), await cardText());

  // -- delete: the plan first, the name typed, then the real call
  const destroyOk = { ok: true, status: "destroyed", results: [{ kind: "render", ok: true }, { kind: "neon", ok: true }, { kind: "github", ok: true }], plan: FX.destroyName.error.details.plan };
  await answers({ destroy: FX.destroyName, destroyConfirmed: destroyOk });
  if (!(await page.$eval('details[data-fold="more"]', (d) => d.open))) await page.click('details[data-fold="more"] > summary');
  await page.click("#cloud-delete");
  await page.waitForSelector("#cloud-delete-dialog[open]", { timeout: 3000 });
  const destroy1 = await callsOf("host_cloud_run", (c) => c.action === "destroy");
  check("publish online: Delete first asks the CLI for the plan, without a name", destroy1.length === 1 && !("confirmName" in destroy1[0]), JSON.stringify(destroy1));
  const delItems = await page.$$eval("#cloud-delete-dialog .cloud-delitems li", (l) => l.map((x) => x.textContent));
  check("publish online: the dialog lists everything that goes, with its warning, and the red button waits for the name",
    delItems.length === 3 && /Render/.test(delItems[0]) && /cannot be restored/.test(delItems[0]) && /Neon/.test(delItems[1]) && /7 days/.test(delItems[1]) && /GitHub/.test(delItems[2])
    && (await page.$eval("#cloud-del-go", (b) => b.disabled)) && (await page.evaluate(() => document.activeElement && document.activeElement.id)) === "cloud-del-name", JSON.stringify(delItems));
  check("publish online: the dialog holds its own sentences only (no stray 'null' or 'undefined')", !/null|undefined/.test(await page.textContent("#cloud-delete-dialog")), await page.textContent("#cloud-delete-dialog"));
  await page.fill("#cloud-del-name", "mya");
  check("publish online: a wrong or partial name keeps the red button disabled", await page.$eval("#cloud-del-go", (b) => b.disabled), "");
  await shot("cloud-delete.png");
  await axeCloud("the delete dialog", "#cloud-delete-dialog");
  await ptPass("the delete dialog", "cloud-delete-pt.png");
  await page.keyboard.press("Escape");
  await settle(150);
  check("publish online: Escape closes the dialog and deletes nothing", (await page.$("#cloud-delete-dialog[open]")) === null && (await callsOf("host_cloud_run", (c) => c.confirmName)).length === 0, "");
  await page.click("#cloud-delete");
  await page.waitForSelector("#cloud-delete-dialog[open]", { timeout: 3000 });
  await page.fill("#cloud-del-name", "myapp");
  check("publish online: typing the app name enables the red button", !(await page.$eval("#cloud-del-go", (b) => b.disabled)), "");
  await answers({ destroyConfirmed: providerError(429) });
  await page.click("#cloud-del-go");
  await settle(400);
  check("publish online: a delete the provider refuses keeps the dialog open, says why in an alert, and keeps the typed name",
    (await page.$("#cloud-delete-dialog[open]")) !== null && /slow down/.test(await page.textContent("#cloud-delete-dialog .cloud-msg.bad"))
    && (await page.$eval("#cloud-del-name", (i) => i.value)) === "myapp" && !(await page.$eval("#cloud-del-go", (b) => b.disabled)), "");
  await answers({ destroyConfirmed: destroyOk, status: NOT_DEPLOYED });
  await page.click("#cloud-del-go");
  await settle(500);
  const confirmed = await callsOf("host_cloud_run", (c) => c.confirmName);
  check("publish online: the red button repeats destroy with the typed name (the refused try and the good one)", confirmed.length === 2 && confirmed.every((c) => c.confirmName === "myapp" && c.action === "destroy"), JSON.stringify(confirmed));
  check("publish online: after deleting, the dialog is gone, the screen says so, and it is back to Ready",
    (await page.$("#cloud-delete-dialog[open]")) === null && /The online app was deleted\. Your keys stay saved\./.test(await page.textContent("#cloud-root")) && JSON.stringify(await cards()) === '["ready"]', JSON.stringify(await cards()));

  // -- the Manager itself fails (no key store): a plain headline, the message, and Try again
  await page.evaluate(() => { window.__cloudKeysFail = "the key store is locked"; });
  await page.evaluate(() => window.__npdevRefreshCloud());
  await settle(300);
  check("publish online: a Manager failure shows a plain headline with the message under it and Try again",
    JSON.stringify(await cards()) === '["error"]' && /^Something went wrong/.test(await cardText()) && /the key store is locked/.test(await cardText()) && JSON.stringify(await mains()) === '["Try again"]', await cardText());
  await page.evaluate(() => { window.__cloudKeysFail = null; });
  await page.click("#cloud-main");
  await settle(300);
  check("publish online: Try again recovers once the Manager can answer", JSON.stringify(await cards()) === '["ready"]', JSON.stringify(await cards()));
  check("publish online: no key value ever reached the page, in any card", await noSecret(), "");

  await page.evaluate(() => { window.__cloudKeysFail = null; window.__cloudSaveError = null; window.__cloudHold = false; });
  if (cloudKept && cloudKept.appDir) await page.evaluate((a) => window.NPDevWorkspace.select(a), cloudKept);
  else await page.evaluate(() => window.NPDevWorkspace.clear());
  await page.evaluate(() => window.__npdevShowScreen("monitor"));
}

// ---- I18N-1: the whole window follows the language picker ---------------------------------------------------
// i18n.js translates what every screen DRAWS from ui/i18n/pt.json, so this drives the real window: switch to
// Portuguese, look at a static screen, text a script writes afterwards, and every screen's leftovers, then
// switch back. Last in the file on purpose: everything above asserts English text.
await page.evaluate(() => window.__npdevShowScreen("ready"));
await page.evaluate(() => NPDevI18n.setLang("pt"));
await page.waitForTimeout(400);
check("i18n: <html lang> follows the picker", (await page.evaluate(() => document.documentElement.lang)) === "pt", "");
check("i18n: a static button is translated", (await page.textContent("#doctor-refresh")).trim() === "Verificar de novo", await page.textContent("#doctor-refresh"));
check("i18n: a static heading is translated", /Bancos de dados/.test(await page.textContent("#screen-ready h2")), "");
check("i18n: an attribute (aria-label) is translated", (await page.getAttribute("#fake-banner", "aria-label")) === "Modo de simulação", String(await page.getAttribute("#fake-banner", "aria-label")));
await page.evaluate(() => {
  const p = document.createElement("p");
  p.id = "i18n-probe";
  p.textContent = "Run setup";
  document.getElementById("screen-ready").append(p);
});
await page.waitForTimeout(100);
check("i18n: text a script writes later is translated", (await page.textContent("#i18n-probe")) === "Executar a configuração", await page.textContent("#i18n-probe"));
await page.evaluate(() => { document.getElementById("i18n-probe").textContent = "Stop"; });
await page.waitForTimeout(100);
check("i18n: text a script REWRITES is translated again", (await page.textContent("#i18n-probe")) === "Parar", await page.textContent("#i18n-probe"));
await page.evaluate(() => { document.getElementById("i18n-probe").innerHTML = "<code>npdev doctor</code> Run setup"; });
await page.waitForTimeout(100);
check("i18n: <code> is never translated", (await page.textContent("#i18n-probe code")) === "npdev doctor", "");
// every screen, in Portuguese, then ask the engine what it could not translate
const screens = await page.evaluate(() => Array.from(document.querySelectorAll("main > section.screen")).map((s) => s.id.replace("screen-", "")));
// NPDEV_UI_TOUR=1 also saves a full-page picture of every screen, in Portuguese, under <out>/tour/ -- the
// material of a "could a non-technical person do this?" review (owner rule: the Manager is for beginners).
const tour = process.env.NPDEV_UI_TOUR === "1";
if (tour) mkdirSync(path.join(OUT, "tour"), { recursive: true });
for (const s of screens) {
  await page.evaluate((n) => window.__npdevShowScreen(n), s);
  await page.waitForTimeout(tour ? 400 : 150);
  if (tour) await page.screenshot({ path: path.join(OUT, "tour", `pt-${s}.png`), fullPage: true });
}
const untranslated = await page.evaluate(() => NPDevI18n.missingNow());
writeFileSync(path.join(OUT, "i18n-untranslated.json"), JSON.stringify(untranslated, null, 1));
check("i18n: every screen's text is in the Portuguese catalogue", untranslated.length === 0,
  `${untranslated.length} untranslated: ${JSON.stringify(untranslated.slice(0, 12))}`);
// THM-descriptions: a theme card shows its description in the UI language when the theme has one (npdev-dark has pt + es),
// and the English text otherwise (npdev-light has none).
await page.evaluate(() => window.__npdevShowScreen("appearance"));
await page.waitForTimeout(300);
const cardDesc = (id) => page.textContent(`.theme-card[data-theme="${id}"] small`);
check("i18n: a theme card shows its Portuguese description", /^O visual atual do Manager/.test(await cardDesc("npdev-dark")), String(await cardDesc("npdev-dark")));
check("i18n: a theme with no Portuguese description stays English", !/[ãçé]/.test(await cardDesc("npdev-light")), String(await cardDesc("npdev-light")));

await page.evaluate(() => NPDevI18n.setLang("en"));
await page.waitForTimeout(400);
check("i18n: back to English restores the original text", (await page.textContent("#doctor-refresh")).trim() === "Re-check"
  && (await page.getAttribute("#fake-banner", "aria-label")) === "Stub mode", "");

// ---- ACC-4: compare the measured axe counts with the floor ------------------------------------------
const IMPACTS = ["critical", "serious", "moderate", "minor"];
for (const [screenId, out] of Object.entries(a11yMeasured)) {
  const floor = a11yBaseline.screens[screenId];
  const total = IMPACTS.reduce((n, k) => n + out.counts[k], 0);
  if (!floor) {
    check(`axe: ${screenId} has a recorded floor`, process.env.NPDEV_A11Y_WRITE === "1", `${total} violation node(s) measured, no floor yet (NPDEV_A11Y_WRITE=1 records it)`);
    continue;
  }
  const worse = IMPACTS.filter((k) => out.counts[k] > floor.counts[k]);
  check(`axe: ${screenId} has no more violations than its floor`, worse.length === 0,
    `${JSON.stringify(out.counts)} vs floor ${JSON.stringify(floor.counts)}; rules ${JSON.stringify(out.rules)}`);
}
if (process.env.NPDEV_A11Y_WRITE === "1") {
  for (const [screenId, out] of Object.entries(a11yMeasured)) {
    const floor = a11yBaseline.screens[screenId];
    const lower = !floor || IMPACTS.every((k) => out.counts[k] <= floor.counts[k]);
    if (lower) a11yBaseline.screens[screenId] = { counts: out.counts, rules: out.rules };
  }
  a11yBaseline.comment = "ACC-4. Ratchet floor per Manager screen (dark theme, stub fixtures), written by scripts/quality/check-manager-ui-render.mjs with NPDEV_A11Y_WRITE=1 from a real axe-core scan. Counts are violation NODE counts per impact; the floor may only fall. Never hand-edit a count downward.";
  writeFileSync(A11Y_BASELINE_PATH, JSON.stringify(a11yBaseline, null, 2) + "\n");
}

// ---- P3: Ready-made parts -- the app's parts with plain chips, an Update button, the catalog, and add with its refusals ----
{
  await page.evaluate(() => {
    const l = structuredClone(window.__FIXTURES__.packs.list);
    l.packs.user.signature.acceptedBy = "trust-defaults:own-npr"; l.packs.user.trustUntil = "2027-02-28"; l.packs.user.latestVersion = "1.1.0";
    window.__packList = l; window.__packChanges = []; window.__packSearches = [];
  });
  await page.evaluate(async () => { await window.__npdevShowScreen("packs"); await window.__npdevRefreshPacks(); });
  await page.waitForSelector("#packs-catalog .pcard", { timeout: 4000 });
  const parts = await page.evaluate(() => ({
    rows: document.querySelectorAll("#packs-list .prow").length,
    text: document.getElementById("packs-list").textContent.replace(/\s+/g, " "),
    updates: [...document.querySelectorAll("#packs-list [data-update]")].map((b) => b.textContent.trim()),
    cards: document.querySelectorAll("#packs-catalog .pcard").length,
    adds: document.querySelectorAll("#packs-catalog [data-add]").length,
    already: document.querySelectorAll("#packs-catalog .pcard .pchip").length,
    note: document.getElementById("packs-catalog-note").textContent,
  }));
  check("parts: the app's parts are listed with plain status chips, no digest and no lock words",
    parts.rows === 3 && /accepted until/.test(parts.text) && /Part of your app/.test(parts.text) &&
    !/sha256|digest|unsigned|signature|verified/i.test(parts.text), parts.text);
  check("parts: an Update button appears only where the catalog has a newer version", JSON.stringify(parts.updates) === '["Update to 1.1.0"]', JSON.stringify(parts.updates));
  check("parts: the catalog lists every part, the ones already in the app say so and cannot be added twice",
    parts.cards === 13 && parts.already === 3 && parts.adds === 10, JSON.stringify(parts));
  check("parts: a saved (offline) catalog says so in one sentence", /Showing the list saved on .+ Connect to the internet/.test(parts.note), parts.note);
  await page.fill("#packs-search", "stock");
  await page.click("#packs-search-go");
  await page.waitForTimeout(200);
  check("parts: searching asks the CLI with the typed words", (await page.evaluate(() => window.__packSearches.at(-1))) === "stock", "");
  await page.click('#packs-catalog [data-add="contacts"]');
  await page.waitForSelector("#packs-result.ok", { timeout: 4000 });
  const added = await page.evaluate(() => ({ args: window.__packChanges.at(-1), text: document.getElementById("packs-result").textContent.replace(/\s+/g, " "),
    rebuild: !!document.getElementById("packs-rebuild") }));
  check("parts: Add sends the app and the part, and the answer is a sentence with a Rebuild button",
    added.args.packId === "contacts" && /auxscreen/i.test(added.args.appDir) && /contacts was added/.test(added.text) && added.rebuild, JSON.stringify(added));
  await page.evaluate(() => { window.__packChangeAnswer = window.__FIXTURES__.packs.invalid; });
  await page.click('#packs-catalog [data-add="sales"]');
  await page.waitForSelector("#packs-result.bad", { timeout: 4000 });
  const refused = await page.evaluate(() => ({ text: document.getElementById("packs-result").textContent.replace(/\s+/g, " "), details: !!document.querySelector("#packs-result details") }));
  check("parts: an add that would break the app says nothing was changed and keeps the reason under Details",
    /would stop working, so it was not added\. Nothing was changed/.test(refused.text) && refused.details, refused.text);
  await page.evaluate(() => { window.__packChangeAnswer = window.__FIXTURES__.packs.notInCatalog; });
  await page.click('#packs-catalog [data-add="sales"]');
  await page.waitForFunction(() => /not in the catalog/.test(document.getElementById("packs-result").textContent), null, { timeout: 4000 });
  check("parts: a part the catalog does not have is said plainly", true, "");
  await page.click('#packs-list [data-update="user"]');
  await page.waitForTimeout(300);
  check("parts: Update asks the CLI to update the app's parts (no part named)", (await page.evaluate(() => window.__packChanges.at(-1).packId)) === null, "");
  await page.evaluate(() => { window.__packChangeAnswer = null; window.__packSearch = { error: "offline" }; });
  await page.click("#packs-search-go");
  await page.waitForTimeout(250);
  check("parts: no list at all (offline, nothing saved) is one plain sentence",
    /could not be loaded\. Connect to the internet/.test(await page.textContent("#packs-catalog")), "");
  // A catalog description is the part author's text and sits inside an attribute: its quotes must not open another one.
  const hostile = 'x." onmouseover="window.__xss=1" style="position:fixed;inset:0" y="';
  await page.evaluate((description) => {
    window.__packSearch = { ok: true, catalogStatus: "fresh", results: [{ pack: "evil", version: "1.0.0", description }] };
  }, hostile);
  await page.click("#packs-search-go");
  await page.waitForSelector('#packs-catalog [data-card="evil"]', { timeout: 4000 });
  await page.hover('#packs-catalog [data-card="evil"] .pcard-desc');
  const inert = await page.evaluate(() => {
    const d = document.querySelector('#packs-catalog [data-card="evil"] .pcard-desc');
    return { attributes: d.getAttributeNames().sort().join(), title: d.getAttribute("title"), ran: window.__xss === 1 };
  });
  check("parts: a hostile description stays text (no handler, no style, nothing runs)",
    inert.attributes === "class,title,translate" && inert.title === hostile && inert.ran === false, JSON.stringify(inert));
  // An app made AFTER the Manager started is not in the screen's picker yet: entering the screen must re-read the list,
  // or the workspace's chosen app cannot be put back and the screen quietly stays on an older app (seen in the real window).
  const follows = await page.evaluate(async () => {
    const late = { name: "latecomer", directory: "D:\\Apps\\latecomer\\latecomer", created_at: "2026-11-11" };
    window.__apps = [{ name: "auxscreen", directory: "D:\\WorkSpace\\NPDev\\Build\\generated-finalapps\\auxscreen", created_at: "2026-11-03" }, late];
    await window.NPDevWorkspace.select(late);
    await window.__npdevShowScreen("packs");
    await window.__npdevRefreshPacks();
    const value = document.getElementById("packs-app-picker").value;
    window.__apps = null;
    return value;
  });
  check("parts: an app made after start-up is followed when the workspace chooses it", /latecomer/.test(follows), follows);
  await page.evaluate(async () => { window.__packSearch = null; await NPDevI18n.setLang("pt"); });
  await page.click("#packs-search-go");
  await page.waitForSelector('#packs-catalog [data-add="sales"]', { timeout: 4000 });
  // an INVALID answer carries the validator's own English sentence: it is data and must not count as untranslated
  await page.evaluate(() => { window.__packChangeAnswer = window.__FIXTURES__.packs.invalid; });
  await page.click('#packs-catalog [data-add="sales"]');
  await page.waitForSelector("#packs-result.bad", { timeout: 4000 });
  const ptParts = await page.evaluate(() => {
    const shown = document.getElementById("screen-packs").textContent.replace(/\s+/g, " ");
    return { missing: NPDevI18n.missingNow().filter((x) => shown.includes(x)), title: document.querySelector("#screen-packs h1").textContent };
  });
  check("parts (pt): nothing on the screen is left in English", ptParts.missing.length === 0 && ptParts.title === "Pacotes prontos", JSON.stringify(ptParts));
  await page.evaluate(() => NPDevI18n.setLang("en"));
}

// ---- REG-334 / 348 / 351: Publish to the public catalog, as the owner met it on 2026-11-20 -----------------------------
// The owner could not tell WHAT to type (the name appeared after the sentence, which read like a leftover), a remembered scratch
// folder was refused with an English path sentence, and the summary was English on a Portuguese screen.
{
  const KEY = "npdev.manager.nprCheckout";
  const reopen = async () => {
    await page.evaluate(async () => { await window.__npdevShowScreen("myparts"); document.getElementById("packs-mine").innerHTML = ""; });
    await page.evaluate(async () => { await window.__npdevShowScreen("home"); await window.__npdevShowScreen("myparts"); });
    await page.waitForSelector("#packs-mine [data-publish]", { timeout: 4000 });
  };
  const publishText = () => page.evaluate(() => document.getElementById("packs-publish").textContent.replace(/\s+/g, " ").trim());
  await page.evaluate((k) => {
    window.__myParts = [{ id: "ratings", version: "1.0.0", dir: "D:\\Parts\\ratings" }];
    window.__packPushes = [];
    window.localStorage.removeItem(k);
  }, KEY);
  await reopen();
  await page.click('#packs-mine [data-publish="0"]');
  check("publish: with no catalog folder remembered it asks for one in words, before any check",
    /Choose the folder where your copy of the public catalog lives/.test(await publishText()) && (await page.evaluate(() => window.__packPushes.length)) === 0, await publishText());
  // a remembered folder that is not a clone (a scratch folder left by something else)
  await page.evaluate((k) => {
    window.localStorage.setItem(k, "D:\\scratch\\shots");
    window.__packPushAnswer = { ok: false, pushed: false, error: "not-a-catalog-clone", problems: ["D:\\scratch\\shots is not a copy (git clone) of the public catalog."] };
  }, KEY);
  await page.click('#packs-mine [data-publish="0"]');
  await page.waitForFunction(() => /not a copy \(git clone\)/.test(document.getElementById("packs-publish").textContent), null, { timeout: 4000 });
  const stale = await page.evaluate((k) => ({ stored: window.localStorage.getItem(k), choose: !!document.getElementById("packs-pub-choose"),
    asked: window.__packPushes.at(-1) }), KEY);
  check("publish: a remembered folder that is not a copy of the catalog is forgotten and the person is asked again",
    !stale.stored && stale.choose && /^The folder chosen before is not a copy/.test(await publishText()), JSON.stringify(stale));
  check("publish: the check is asked for in the Manager's language", stale.asked.language === "en" && stale.asked.dryRun === true, JSON.stringify(stale.asked));
  // a part that cannot be published yet: one sentence, the AI-oriented lines under See details
  await page.evaluate((k) => {
    window.localStorage.setItem(k, "D:\\NPR");
    window.__packPushAnswer = { ok: false, pushed: false, error: "checks-failed", problems: ["pack.json roles - a pack cannot grant its own concept \"Rating\" to a role by name"] };
  }, KEY);
  await page.click('#packs-mine [data-publish="0"]');
  await page.waitForFunction(() => /cannot be published yet/.test(document.getElementById("packs-publish").textContent), null, { timeout: 4000 });
  const failed = await page.evaluate(() => ({ text: document.getElementById("packs-publish").textContent.replace(/\s+/g, " "),
    details: !!document.querySelector("#packs-publish details pre") }));
  check("publish: a part that fails the checks says one plain sentence and folds the technical lines under See details",
    /problems an AI can fix/.test(failed.text) && failed.details, JSON.stringify(failed));
  // a part that can be published: it says which name to type, shows it as a hint, and Publish opens only on that exact name
  await page.evaluate(() => {
    window.__packPushAnswer = { ok: true, dryRun: true, pushed: false, confirmWith: "ratings@1.0.0",
      summary: { description: "Star ratings.", sentences: ['A reusable part "ratings" (version 1.0.0) with 1 kind of record, 5 fields and 3 searches.'], changes: [] } };
  });
  await page.click('#packs-mine [data-publish="0"]');
  await page.waitForSelector("#packs-pub-confirm", { timeout: 4000 });
  const ask = await page.evaluate(() => ({ text: document.getElementById("packs-publish").textContent.replace(/\s+/g, " "),
    name: document.querySelector("#packs-publish .packs-pub-name").textContent, hint: document.getElementById("packs-pub-confirm").placeholder,
    off: document.getElementById("packs-pub-go").disabled }));
  check("publish: it says which name to type, shows the name, and the box carries it as a hint",
    /To publish, type this name exactly:/.test(ask.text) && ask.name === "ratings" && ask.hint === "ratings" && ask.off, JSON.stringify(ask));
  await page.fill("#packs-pub-confirm", "rating");
  const near = await page.evaluate(() => document.getElementById("packs-pub-go").disabled);
  await page.fill("#packs-pub-confirm", "ratings");
  const exact = await page.evaluate(() => document.getElementById("packs-pub-go").disabled);
  check("publish: the button opens only on the exact name (never on a near miss)", near === true && exact === false, `near=${near} exact=${exact}`);
  // Portuguese: the sentence is translated and the CLI is asked for a Portuguese summary
  await page.evaluate(() => NPDevI18n.setLang("pt"));
  await page.waitForTimeout(200);
  await page.click('#packs-mine [data-publish="0"]');
  await page.waitForSelector("#packs-pub-confirm", { timeout: 4000 });
  const pt = await page.evaluate(() => ({ text: document.getElementById("packs-publish").textContent.replace(/\s+/g, " "), asked: window.__packPushes.at(-1) }));
  check("publish (pt): the instruction is in Portuguese and the CLI is asked for Portuguese",
    /Para publicar, digite este nome exatamente:/.test(pt.text) && pt.asked.language === "pt", JSON.stringify({ text: pt.text.slice(0, 160), asked: pt.asked }));
  await page.evaluate(() => { NPDevI18n.setLang("en"); window.__myParts = null; window.__packPushAnswer = null; });
}

// ---- The window asks for what each command accepts (the commands check their own arguments) ---------------------
{
  await page.evaluate(() => { window.__openedPaths = []; NPDevI18n.setLang("en"); });
  await page.click('.tabs .place[data-place="activity"]');
  await page.click('.place-strip:not([hidden]) .tab[data-screen="jobs"]');
  await page.waitForSelector('tr[data-job$="gates"] button', { timeout: 3000 });
  await page.evaluate(() => [...document.querySelectorAll('tr[data-job$="gates"] button')].find((b) => b.textContent === "Open log").click());
  const log = await page.evaluate(() => window.__openedPaths.at(-1));
  check("opening a task's log asks for a file, not a folder", !!log && log[0] === "open_file" && /\.log$/.test(log[1]), JSON.stringify(log));
  const rollup = await page.evaluate(() => ({
    file: truthRow({ truth: { lowestSupported: "T3", rollupPath: "C:/a/_ops/truth-rollup.json" }, opsDir: "C:/a/_ops" }),
    folder: truthRow({ truth: { lowestSupported: "T3", rollupPath: null }, opsDir: "C:/a/_ops" }),
  }));
  check("the rollup link names a file when there is one, else the _ops folder",
    /data-truth-file="C:\/a\/_ops\/truth-rollup\.json"/.test(rollup.file) && /data-truth-folder="C:\/a\/_ops"/.test(rollup.folder), "");
  const models = await page.evaluate(async () => {
    const F = window.__FIXTURES__, real = F.aiModels;
    const named = (id) => ({ provider: "x", id, name: "n", enabled: true });
    F.aiModels = { ok: true, models: ["meta-llama/llama-3.3-70b:free", "C:\\models\\my model.gguf", 'a" onfocus="b', "<img>", "--allow-paid", "y".repeat(201)].map(named) };
    window.__aiScreen = true;
    await providersRefresh();
    const ids = aiModels.map((m) => m.id);
    F.aiModels = real;
    await providersRefresh();
    window.__aiScreen = false;
    return ids;
  });
  check("a model server's ids that are not names are left out of the list",
    JSON.stringify(models) === JSON.stringify(["meta-llama/llama-3.3-70b:free", "C:\\models\\my model.gguf"]), JSON.stringify(models));
  const said = [];
  const listen = (d) => { said.push(d.message()); d.accept().catch(() => {}); };
  page.on("dialog", listen);
  await page.evaluate(() => { window.__pickRefused = "that folder is not accepted"; document.getElementById("local-repo-pick-btn").click(); });
  await page.waitForTimeout(250);
  page.off("dialog", listen);
  await page.evaluate(() => { window.__pickRefused = null; });
  check("a folder the Manager refuses is said, in its own words", said.some((m) => /not accepted/.test(m)), JSON.stringify(said));
  const release = await page.evaluate(async () => {
    window.__releaseBuild = true;
    await initFakeBanner().catch(() => {});
    const hidden = document.getElementById("fake-scenario-picker").parentElement.hidden;
    window.__releaseBuild = false;
    return hidden;
  });
  check("without the scenario commands (a release build) the stub banner shows no picker", release === true, String(release));
}

// B30: an app with Java of its own -- on Windows and macOS nothing in the system blocks that code. The generator says so,
// and each screen that generates an app shows one sentence in the person's language; an app without it shows nothing.
{
  const note = (id) => page.$eval(`#${id}-extension-java`, (e) => ({ hidden: e.hidden, text: e.textContent.trim() }));
  const fire = (channel, payload) => page.evaluate(([c, p]) => (window.__listeners[c] || []).forEach((f) => f({ payload: p })), [channel, payload]);
  await fire("dev-event", { kind: "extensionJavaWithoutSandbox" });
  await page.waitForTimeout(100);
  const run = await note("run");
  check("Start: the event of an app with Java of its own shows the sentence", !run.hidden && /nothing in the system stops that code/.test(run.text), JSON.stringify(run));
  await page.selectOption("#lang-picker", "pt");
  await page.waitForTimeout(200);
  const translated = await note("run");
  check("Start: the sentence follows the language picker", /nada no sistema impede esse código/.test(translated.text), JSON.stringify(translated));
  await page.selectOption("#lang-picker", "en");
  await fire("ai-loop-event", { kind: "generate-done", iteration: 1, extensionJavaWithoutSandbox: true });
  const loopOn = await note("prompter");
  await fire("ai-loop-event", { kind: "generate-done", iteration: 2, extensionJavaWithoutSandbox: false });
  const loopOff = await note("prompter");
  check("the assistant loop shows the sentence when the generator said so, and hides it when not", !loopOn.hidden && loopOff.hidden, JSON.stringify([loopOn.hidden, loopOff.hidden]));
  const studio = await page.evaluate(async () => {
    const seen = [];
    window.__fireOpsDone = true;
    for (const has of [true, false]) {
      window.__extensionJava = has;
      studioAppDir = "C:/apps/clinic-app";
      await studioRebuild();
      seen.push(document.getElementById("studio-extension-java").hidden);
    }
    return seen;
  });
  check("Edit: a rebuild shows the sentence for an app with Java of its own and hides it for one without", studio[0] === false && studio[1] === true, JSON.stringify(studio));
}

check("no console or page errors while rendering either screen", consoleErrors.length === 0,
  consoleErrors.slice(0, 3).join(" | "));

await browser.close();
server.close();

const failedChecks = results.filter((r) => !r.ok);
for (const r of results) console.log(`  ${r.ok ? "PASS" : "FAIL"}  ${r.name}${r.detail ? "  -- " + r.detail : ""}`);
console.log(`\n${results.length - failedChecks.length}/${results.length} checks passed`);
writeFileSync(path.join(OUT, "ui-render-check.json"), JSON.stringify({ results, consoleErrors, a11y: a11yMeasured }, null, 2));
process.exit(failedChecks.length ? 1 : 0);
