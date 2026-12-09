<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>__APP__ - Agent Prompter</title><!-- i18n-ignore: the script below sets the translated title -->
<meta name="viewport" content="width=device-width, initial-scale=1">
<link rel="stylesheet" href="/np-page.css">
<link rel="stylesheet" href="/theme.css" onerror="this.remove()">
<script src="/npdev-i18n.js"></script>
<script>window.NPDevI18n = window.NPDevI18n || { use: function () {}, apply: function () {}, language: function () { return 'en'; }, t: function (id, text, vars) { return String(text).replace(/\{(\w+)\}/g, function (m, n) { return vars && vars[n] != null ? vars[n] : m; }); } };</script>
<script src="/np-page-i18n.js"></script>
<script src="/npdev-display.js"></script>
<script src="/np-page.js"></script>
<style>
  #ask { height: 90px; }
  #promptOut { height: 260px; font-family: var(--np-font-mono); font-size: var(--np-text-sm); }
  #answer { height: 220px; font-family: var(--np-font-mono); font-size: var(--np-text-sm); }
  .ap-check { display: flex; gap: var(--np-space-2); align-items: center; font-size: var(--np-text-md); color: var(--np-text); font-weight: 400; }
  .ap-check input { width: auto; min-height: 0; }
  .npp select.ap-auto { width: auto; }
  .npp input.ap-model { width: auto; min-width: 220px; flex: 1 1 220px; }
  .npp input.ap-key { flex: 1 1 260px; min-width: 0; }
  #detected, #providerNote, #sendStatus { font-size: var(--np-text-sm); color: var(--np-text-muted); }
  #detected, #providerNote { margin-bottom: var(--np-space-3); }
  #providerControls { display: none; }
  #responseBox { display: none; }
  #copyStatus, #copyAnswerStatus { font-size: var(--np-text-sm); color: var(--np-positive); }
  #sendStatus.err { color: var(--np-negative); }
</style>
</head>
<body class="npp">
<header class="npp-topbar">
  <a class="npp-back" data-np-back href="/" data-i18n="pages.chrome.backToApp">Back to app</a>
  <span class="npp-topbar-title" id="appLabel">__APP__</span>
  <span class="npp-tools"></span>
</header>
<main class="npp-main npp-main--narrow">
<h1 class="npp-h1" data-i18n="agentprompter.page.heading">Agent Prompter</h1>
<p class="npp-sub" data-i18n="agentprompter.page.intro">Compose a prompt describing this app, then copy it into whichever AI tool you use — or, if this app's operator has configured a provider, send it from here. The prompt is sent by the app's own server, never by your browser: no API key is ever loaded into this page.</p>
<div id="offline" class="npp-banner" hidden></div>

<section class="npp-card">
  <h2 data-i18n="agentprompter.target.heading">Target app</h2>
  <div id="detected"></div>
  <div class="npp-field">
    <label for="appName" data-i18n="agentprompter.target.nameLabel">App name (used in the prompt; edit if the detected name is wrong)</label>
    <input type="text" id="appName" placeholder="my-app" autocomplete="off">
  </div>
  <label class="ap-check"><input type="checkbox" id="includeContext"><span data-i18n="agentprompter.target.includeContext">Include the current model as context (concepts, fields, flows)</span></label>
</section>

<section class="npp-card">
  <h2 data-i18n="agentprompter.ask.heading">What do you want to build or change?</h2>
  <textarea id="ask" data-i18n-attrs="placeholder=agentprompter.ask.placeholder" placeholder="e.g. Add a 'Priority' field to the Ticket concept, with values Low/Medium/High, and show it as a column on the Tickets list."></textarea>
</section>

<section class="npp-card" id="providerBox">
  <h2 data-i18n="agentprompter.provider.heading">Send from this app (optional)</h2>
  <div id="providerNote"></div>
  <div id="providerControls">
    <div class="npp-row">
      <label for="vendor" class="npp-label" data-i18n="agentprompter.provider.vendor">Provider</label>
      <select id="vendor" class="ap-auto"></select>
      <label for="model" class="npp-label" data-i18n="agentprompter.provider.model">Model</label>
      <input type="text" id="model" class="ap-model" list="modelSuggestions" autocomplete="off">
      <datalist id="modelSuggestions"></datalist>
      <span id="effortWrap" hidden>
        <label for="effort" class="npp-label" data-i18n="agentprompter.provider.effort">Effort</label>
        <select id="effort" class="ap-auto">
          <option value="" data-i18n="agentprompter.provider.effortDefault">default</option>
          <option value="low" data-i18n="agentprompter.provider.effortLow">low</option>
          <option value="medium" data-i18n="agentprompter.provider.effortMedium">medium</option>
          <option value="high" data-i18n="agentprompter.provider.effortHigh">high</option>
        </select>
      </span>
    </div>
  </div>
  <div class="npp-field">
    <label for="superKey" data-i18n="agentprompter.provider.keyLabel">Super user key (header X-Super-User-Key — needed to send; kept in memory only, never stored)</label>
    <div class="npp-row">
      <input type="password" id="superKey" class="ap-key" data-i18n-attrs="placeholder=agentprompter.provider.keyPlaceholder" placeholder="paste this app's super user key" autocomplete="off">
      <button type="button" class="npp-btn" id="checkBtn" data-i18n="agentprompter.provider.check">Check</button>
    </div>
  </div>
</section>

<div class="npp-row">
  <button type="button" class="npp-btn npp-btn--primary" id="generateBtn" data-i18n="agentprompter.actions.generate">Generate prompt</button>
  <button type="button" class="npp-btn" id="copyBtn" data-i18n="agentprompter.actions.copy">Copy prompt</button>
  <button type="button" class="npp-btn" id="sendBtn" disabled data-i18n-attrs="title=agentprompter.actions.sendDisabledTitle" title="configure a provider first" data-i18n="agentprompter.actions.send">Send to provider</button>
  <span id="copyStatus" role="status"></span>
  <span id="sendStatus" role="status"></span>
</div>

<section class="npp-card">
  <h2 data-i18n="agentprompter.prompt.heading">Prompt</h2>
  <textarea id="promptOut" readonly data-i18n-attrs="placeholder=agentprompter.prompt.placeholder" placeholder="Press &quot;Generate prompt&quot; above."></textarea>
</section>

<section class="npp-card" id="responseBox">
  <h2 data-i18n="agentprompter.response.heading">Response</h2>
  <textarea id="answer" readonly></textarea>
  <div class="npp-row">
    <button type="button" class="npp-btn" id="copyAnswerBtn" data-i18n="agentprompter.response.copy">Copy response</button>
    <span id="copyAnswerStatus" role="status"></span>
  </div>
</section>
</main>

<script>
var APP_ID = "__APP__";

function origin_() {
  var origin = window.location.origin;
  return /^https?:$/.test(window.location.protocol) && origin && origin !== 'null' ? origin : null;
}

// app-tree.json: the fully-resolved model, concepts WITH fields. Run-on-demand (New-AppTreePage.ps1), so it may be
// absent even when the app is live -- and it carries the whole definition, so the server gives it only to the
// Super user (X-Super-User-Key, O7 / REG-375): with no key typed yet this is null and detectApp() falls back to info.json.
async function readAppTree() {
  try {
    var r = await fetch('app-tree.json', { headers: authHeaders(), cache: 'no-store' });
    if (r.ok) {
      var doc = await r.json();
      var model = doc.sections && doc.sections.Model;
      return { source: 'app-tree.json', appName: doc.appId || APP_ID || '', context: model || null };
    }
  } catch (e) { /* unreadable: the caller falls back */ }
  return null;
}

async function detectApp() {
  if (!origin_()) return null;
  var tree = await readAppTree();
  if (tree) return tree;
  // Always emitted by the core generator, open to anyone -- lighter (concept/flow NAMES only, no fields).
  try {
    var r2 = await fetch('info.json', { cache: 'no-store' });
    if (r2.ok) {
      var doc2 = await r2.json();
      return {
        source: 'info.json',
        appName: doc2.namespace || APP_ID || '',
        context: { dbEngine: doc2.dbEngine, concepts: doc2.concepts, flows: doc2.flows }
      };
    }
  } catch (e2) { /* neither source available */ }
  return null;
}

var detected = null;

function setDetectedNote(text) {
  document.getElementById('detected').textContent = text;
}

function describeDetected() {
  if (detected.source === 'info.json') {
    return NPDevI18n.t('agentprompter.target.detectedNamesOnly', 'Detected from {source}: {name} (concept and flow names only). For the full model — fields and rules — enter this app’s super user key below and press Check. Not right, or describing a different app? Edit the field below.', { source: detected.source, name: detected.appName });
  }
  return NPDevI18n.t('agentprompter.target.detected', 'Detected from {source}: {name}. Not right, or describing a different app? Edit the field below.', { source: detected.source, name: detected.appName });
}

(async function init() {
  document.title = NPDevI18n.t('agentprompter.page.title', '{app} - Agent Prompter', { app: document.getElementById('appLabel').textContent });
  setDetectedNote(NPDevI18n.t('agentprompter.target.detecting', 'detecting…'));
  setProviderNote(NPDevI18n.t('agentprompter.provider.checking', 'checking…'));
  if (!origin_()) {
    var banner = document.getElementById('offline');
    banner.hidden = false;
    banner.textContent = NPDevI18n.t('agentprompter.target.offline', 'Opened from a file, not from the running app. Start the app and reload this page to auto-detect its model — until then, type an app name below and describe the change; the prompt just will not include current-model context.');
  }
  detected = await detectApp();
  var nameInput = document.getElementById('appName');
  var includeCb = document.getElementById('includeContext');
  if (detected && detected.appName) {
    nameInput.value = detected.appName;
    setDetectedNote(describeDetected());
    includeCb.checked = !!detected.context;
    includeCb.disabled = !detected.context;
  } else {
    nameInput.value = APP_ID || '';
    setDetectedNote(NPDevI18n.t('agentprompter.target.notDetected', 'Could not detect a running app here. Type a name below, or start this app and reload — then this page uses its actual model as context.'));
    includeCb.checked = false;
    includeCb.disabled = true;
  }
})();

var CONTEXT_CHAR_CAP = 60000; // keep the clipboard payload sane for a large app

// The prompt itself is written for the AI tool that receives it, so it stays English (it is data, not page text).
function buildPrompt() {
  var appName = document.getElementById('appName').value.trim() || 'this app';
  var ask = document.getElementById('ask').value.trim() || '(describe what to build or change above)';
  var includeContext = document.getElementById('includeContext').checked;

  var contextBlock = '';
  if (includeContext && detected && detected.context) {
    var json = JSON.stringify(detected.context, null, 2);
    var truncated = false;
    if (json.length > CONTEXT_CHAR_CAP) { json = json.slice(0, CONTEXT_CHAR_CAP); truncated = true; }
    contextBlock = '\n=== Current model ("' + appName + '", from ' + detected.source + ') ===\n' +
      json + (truncated ? '\n... (truncated)' : '') + '\n';
  }

  var prompt =
    'You are helping extend an app built on NPDev, a JSON-model-driven app platform. An NPDev ' +
    'app is described by a JSON "model": concepts (entities with typed fields), flows ' +
    '(multi-step server-side operations), pages and a menu. Below is the current model for an ' +
    'app called "' + appName + '", followed by what I want changed.\n\n' +
    'Please respond with the specific JSON changes needed (new or modified concepts, fields, or ' +
    'flows), explained clearly enough for me to apply by hand.\n' +
    contextBlock +
    '\n=== What I want ===\n' + ask + '\n';

  document.getElementById('promptOut').value = prompt;
  document.getElementById('copyStatus').textContent = '';
}

document.getElementById('generateBtn').addEventListener('click', buildPrompt);

document.getElementById('copyBtn').addEventListener('click', async function () {
  var out = document.getElementById('promptOut');
  if (!out.value.trim()) buildPrompt();
  var status = document.getElementById('copyStatus');
  try {
    await navigator.clipboard.writeText(out.value);
    status.textContent = NPDevI18n.t('agentprompter.copy.done', 'copied');
    setTimeout(function () { status.textContent = ''; }, 2200);
  } catch (e) {
    status.textContent = NPDevI18n.t('agentprompter.copy.failed', 'could not copy — select the text and copy manually');
  }
});

// ---------------------------------------------------------------------------
// Live send, through this app's own server-side proxy.
//
// The key never reaches this page: the browser posts a prompt and a super-user key to
// /api/agent-proxy/generate, and the app adds the provider credential on the server side from
// secrets/agent-proxy.env. That is also why there is no provider endpoint anywhere in this file --
// the caller picks WHICH configured vendor, never WHERE the request goes.
// ---------------------------------------------------------------------------

var providerConfig = null;

// One header covers all three auth modes. SuperUserCredentialAuthFilter runs ahead of both the
// api-key and the JWT filter and marks the request authenticated, and both skip a request that is
// already authenticated -- so an app in apikey mode does not additionally need an X-Api-Key here,
// and /generate needs SUPERUSER anyway, which only this header can grant.
function authHeaders() {
  var key = document.getElementById('superKey').value.trim();
  return key ? { 'X-Super-User-Key': key } : {};
}

function setProviderNote(text) {
  document.getElementById('providerNote').textContent = text;
}

function selectedVendor() {
  if (!providerConfig) return null;
  var id = document.getElementById('vendor').value;
  for (var i = 0; i < providerConfig.vendors.length; i++) {
    if (providerConfig.vendors[i].id === id) return providerConfig.vendors[i];
  }
  return null;
}

function onVendorChanged() {
  var vendor = selectedVendor();
  if (!vendor) return;
  document.getElementById('model').value = vendor.defaultModel || '';
  var list = document.getElementById('modelSuggestions');
  list.innerHTML = '';
  (vendor.models || []).forEach(function (m) {
    var option = document.createElement('option');
    option.value = m;
    list.appendChild(option);
  });
  // Shown only where the provider actually has an equivalent knob. Offering it everywhere would
  // either fail the send or silently do nothing, and the second is worse.
  document.getElementById('effortWrap').hidden = !vendor.effortSupported;
}

async function loadProviderConfig(userInitiated) {
  if (!origin_()) {
    document.getElementById('providerBox').hidden = true;
    return;
  }
  var controls = document.getElementById('providerControls');
  var sendBtn = document.getElementById('sendBtn');
  controls.style.display = 'none';
  sendBtn.disabled = true;
  try {
    var r = await fetch('api/agent-proxy/config', { headers: authHeaders(), cache: 'no-store' });
    if (r.status === 404) {
      // The controller is absent -- an app generated before this feature existed, or one running
      // with the proxy removed from its supported surface. Not an error the user can fix here.
      setProviderNote(NPDevI18n.t('agentprompter.provider.unavailable', 'Live send is not available in this app. Compose and copy instead.'));
      return;
    }
    if (r.status === 401 || r.status === 403) {
      setProviderNote(userInitiated
        ? NPDevI18n.t('agentprompter.provider.keyRejected', 'That key was not accepted ({status}). Check it and press Check again.', { status: r.status })
        : NPDevI18n.t('agentprompter.provider.enterKey', 'Enter this app’s super user key above and press Check to see whether live send is available.'));
      return;
    }
    if (!r.ok) {
      setProviderNote(NPDevI18n.t('agentprompter.provider.readFailed', 'Could not read the provider configuration (HTTP {status}). Compose and copy still work.', { status: r.status }));
      return;
    }
    providerConfig = await r.json();
    var usable = (providerConfig.vendors || []).filter(function (v) { return v.keyPresent; });
    if (!providerConfig.configured || usable.length === 0) {
      var names = (providerConfig.vendors || []).map(function (v) { return v.keyEnvVarName; })
        .filter(function (n) { return !!n; });
      setProviderNote(names.length
        ? NPDevI18n.t('agentprompter.provider.notConfiguredNamed', 'Live send is not configured for this app — compose and copy instead. (Operator: copy secrets/agent-proxy.env.example to secrets/agent-proxy.env and set one of {names}, then restart via _ops.)', { names: names.join(', ') })
        : NPDevI18n.t('agentprompter.provider.notConfigured', 'Live send is not configured for this app — compose and copy instead. (Operator: copy secrets/agent-proxy.env.example to secrets/agent-proxy.env and set a provider key, then restart via _ops.)'));
      return;
    }
    providerConfig.vendors = usable;
    var vendorSelect = document.getElementById('vendor');
    vendorSelect.innerHTML = '';
    usable.forEach(function (v) {
      var option = document.createElement('option');
      option.value = v.id;
      option.textContent = v.id;
      vendorSelect.appendChild(option);
    });
    onVendorChanged();
    // 'block', not '': clearing the inline style would just re-expose the stylesheet's display:none.
    controls.style.display = 'block';
    setProviderNote(NPDevI18n.t('agentprompter.provider.ready', 'Ready to send through this app’s server. The provider key stays on the server.'));
    sendBtn.disabled = false;
    sendBtn.title = '';
  } catch (e) {
    setProviderNote(NPDevI18n.t('agentprompter.provider.unreachable', 'Could not reach this app’s API ({error}). Compose and copy still work.', { error: e.message }));
  }
}

document.getElementById('vendor').addEventListener('change', onVendorChanged);
// The key typed above also unlocks app-tree.json, so Check upgrades the context from names only to the full model.
async function upgradeContext() {
  if (!origin_() || (detected && detected.source === 'app-tree.json')) return;
  var tree = await readAppTree();
  if (!tree) return;
  detected = tree;
  var includeCb = document.getElementById('includeContext');
  includeCb.disabled = !detected.context;
  setDetectedNote(describeDetected());
}

document.getElementById('checkBtn').addEventListener('click', function () { loadProviderConfig(true); upgradeContext(); });

document.getElementById('sendBtn').addEventListener('click', async function () {
  var vendor = selectedVendor();
  var status = document.getElementById('sendStatus');
  status.className = '';
  if (!vendor) { status.textContent = NPDevI18n.t('agentprompter.send.noProvider', 'no provider selected'); return; }
  if (!document.getElementById('superKey').value.trim()) {
    status.className = 'err';
    status.textContent = NPDevI18n.t('agentprompter.send.keyRequired', 'a super user key is required to send');
    return;
  }

  // Compose/send separation, enforced in code rather than by convention: Send transmits exactly the
  // text sitting in the Prompt box, so the user has always seen the payload before it leaves.
  var out = document.getElementById('promptOut');
  if (!out.value.trim()) buildPrompt();

  var sendBtn = document.getElementById('sendBtn');
  sendBtn.disabled = true;
  status.textContent = NPDevI18n.t('agentprompter.send.sending', 'sending…');
  try {
    var r = await fetch('api/agent-proxy/generate', {
      method: 'POST',
      headers: Object.assign({ 'Content-Type': 'application/json' }, authHeaders()),
      body: JSON.stringify({
        vendor: vendor.id,
        model: document.getElementById('model').value.trim(),
        effort: vendor.effortSupported ? document.getElementById('effort').value : null,
        prompt: out.value
      })
    });
    var body = null;
    try { body = await r.json(); } catch (e) { /* non-JSON error body */ }
    if (!r.ok) {
      // The server's 409 deny reasons are written to be read by an operator ("no API key configured
      // (env var ...)"), so show the reason rather than a generic failure.
      status.className = 'err';
      status.textContent = NPDevI18n.t('agentprompter.send.failed', 'failed ({status}): {reason}', { status: r.status, reason: (body && (body.message || body.error)) || NPDevI18n.t('agentprompter.send.seeLog', 'see the app log') });
      return;
    }
    document.getElementById('answer').value = body.text || NPDevI18n.t('agentprompter.send.noText', '(the provider returned no text)');
    document.getElementById('responseBox').style.display = 'block';
    status.textContent = NPDevI18n.t('agentprompter.send.answeredBy', 'answered by {vendor} / {model}', { vendor: body.vendor, model: body.model });
  } catch (e) {
    status.className = 'err';
    status.textContent = NPDevI18n.t('agentprompter.send.error', 'send failed: {error}', { error: e.message });
  } finally {
    sendBtn.disabled = false;
  }
});

document.getElementById('copyAnswerBtn').addEventListener('click', async function () {
  var status = document.getElementById('copyAnswerStatus');
  try {
    await navigator.clipboard.writeText(document.getElementById('answer').value);
    status.textContent = NPDevI18n.t('agentprompter.copy.done', 'copied');
    setTimeout(function () { status.textContent = ''; }, 2200);
  } catch (e) {
    status.textContent = NPDevI18n.t('agentprompter.copy.failed', 'could not copy — select the text and copy manually');
  }
});

// Try once with no credential: an auth.mode=none app answers immediately and the provider row just
// appears. Anything else lands on the "enter your key and press Check" note above.
loadProviderConfig(false);
</script>
</body></html>
