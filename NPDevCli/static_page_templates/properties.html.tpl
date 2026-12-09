<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>__APP__ - Properties</title><!-- i18n-ignore: the script below sets the translated title -->
<meta name="viewport" content="width=device-width, initial-scale=1">
<link rel="stylesheet" href="/np-page.css">
<link rel="stylesheet" href="/theme.css" onerror="this.remove()">
<script src="/npdev-i18n.js"></script>
<script>window.NPDevI18n = window.NPDevI18n || { use: function () {}, apply: function () {}, language: function () { return 'en'; }, t: function (id, text, vars) { return String(text).replace(/\{(\w+)\}/g, function (m, n) { return vars && vars[n] != null ? vars[n] : m; }); } };</script>
<script src="/np-page-i18n.js"></script>
<script src="/npdev-display.js"></script>
<script src="/np-page.js"></script>
<style>
  .pr-login .npp-row { align-items: flex-end; }
  .pr-login .npp-field { margin: 0; flex: 1 1 150px; min-width: 0; }
  .pr-src { font-size: var(--np-text-sm); color: var(--np-text-muted); }
  .pr-sec { color: var(--np-warning); font-weight: 600; }
  .pr-table input[type=checkbox] { width: 18px; height: 18px; }
  #who { color: var(--np-text-muted); font-size: var(--np-text-sm); }
</style>
</head>
<body class="npp">
<header class="npp-topbar">
  <a class="npp-back" data-np-back href="/" data-i18n="pages.chrome.backToApp">Back to app</a>
  <span class="npp-topbar-title" id="appName">__APP__</span>
  <span class="npp-tools"></span>
</header>
<main class="npp-main">
<h1 class="npp-h1" data-i18n="properties.page.heading">Properties</h1>
<p class="npp-sub" data-i18n="properties.page.intro">One section per scope, with the effective value and where it comes from shown inline.</p>

<section id="loginBox" class="npp-card pr-login" hidden>
  <h2 data-i18n="properties.login.heading">Sign in</h2>
  <p class="npp-sub" data-i18n="properties.login.note">This page uses the session you signed in with in the app. If you have none yet, sign in here (apps that use a login), or open the app and sign in there first.</p>
  <div class="npp-row">
    <div class="npp-field"><label for="tenantId" data-i18n="properties.login.tenant">Tenant</label><input id="tenantId" type="text" placeholder="tenant" value="trial" autocomplete="organization"></div>
    <div class="npp-field"><label for="username" data-i18n="properties.login.username">Username</label><input id="username" type="text" autocomplete="username"></div>
    <div class="npp-field"><label for="password" data-i18n="properties.login.password">Password</label><input id="password" type="password" autocomplete="current-password"></div>
    <button type="button" class="npp-btn npp-btn--primary" id="loginBtn" data-i18n="properties.login.submit">Login</button>
  </div>
</section>
<p id="who"></p>

<div id="status" class="npp-status" role="status"></div>
<div id="sections"></div>
</main>

<script>
let token = '';

// The session the app itself keeps (login page and business UI write these two keys).
function storedSession() {
  try { return localStorage.getItem('npdev.shell.token') || localStorage.getItem('npdev.businessUi.apiKey') || ''; } catch (e) { return ''; }
}

function authHeaders() {
  const headers = { 'X-NPDev-Request': '1' };
  if (token) { headers['Authorization'] = 'Bearer ' + token; headers['X-Api-Key'] = token; }
  return headers;
}

function esc(v) { return (v == null ? '' : String(v)).replace(/[&<>"]/g, function (c) { return ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'})[c]; }); }

function showLogin(visible) { document.getElementById('loginBox').hidden = !visible; }

async function login() {
  const tenantId = document.getElementById('tenantId').value.trim();
  const username = document.getElementById('username').value.trim();
  const password = document.getElementById('password').value;
  setStatus(NPDevI18n.t('properties.status.loggingIn', 'Logging in...'));
  try {
    const r = await fetch('/api/auth/login', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password, tenantId })
    });
    const body = await r.json();
    if (!r.ok) { setStatus(NPDevI18n.t('properties.status.loginFailed', 'Login failed: {error}', { error: body.error || r.status }), true); return; }
    token = body.token;
    document.getElementById('who').textContent = NPDevI18n.t('properties.login.loggedInAs', 'Logged in as {username} ({roles})', { username: username, roles: (body.roles || []).join(',') });
    setStatus('');
    showLogin(false);
    load();
  } catch (e) {
    setStatus(NPDevI18n.t('properties.status.loginError', 'Login error: {error}', { error: e.message }), true);
  }
}

function setStatus(msg, isError) {
  const el = document.getElementById('status');
  el.textContent = msg || '';
  el.className = 'npp-status' + (isError ? ' npp-status--err' : '');
}

function widgetFor(prop, value) {
  const id = 'in_' + prop.name;
  if (prop.type === 'boolean') {
    return '<input type="checkbox" id="' + esc(id) + '"' + (value === true || value === 'true' ? ' checked' : '') + '>';
  }
  if (prop.type === 'int') {
    return '<input type="number" id="' + esc(id) + '" value="' + (value == null ? '' : esc(value)) + '">';
  }
  return '<input type="text" id="' + esc(id) + '" value="' + (value == null ? '' : esc(value)) + '">';
}

function readWidget(prop) {
  const el = document.getElementById('in_' + prop.name);
  if (prop.type === 'boolean') return el.checked;
  if (prop.type === 'int') return el.value === '' ? null : parseInt(el.value, 10);
  return el.value === '' ? null : el.value;
}

async function save(prop, scopeType, scopeId) {
  const value = readWidget(prop);
  setStatus(NPDevI18n.t('properties.status.saving', 'Saving {name}@{scope}...', { name: prop.name, scope: scopeType }));
  try {
    const r = await fetch('/api/properties/' + encodeURIComponent(prop.name), {
      method: 'PUT', headers: Object.assign({ 'Content-Type': 'application/json' }, authHeaders()),
      body: JSON.stringify({ scopeType, scopeId, value })
    });
    if (!r.ok) {
      const body = await r.json().catch(() => ({}));
      setStatus(NPDevI18n.t('properties.status.saveFailed', 'Save failed ({status}): {reason}', { status: r.status, reason: body.message || body.error || r.statusText }), true);
      return;
    }
    setStatus(NPDevI18n.t('properties.status.saved', 'Saved {name}@{scope}.', { name: prop.name, scope: scopeType }));
    load();
  } catch (e) {
    setStatus(NPDevI18n.t('properties.status.saveError', 'Save error: {error}', { error: e.message }), true);
  }
}

function sourceText(exp) {
  if (!exp) return NPDevI18n.t('properties.source.unresolvable', '(not resolvable)');
  const shown = JSON.stringify(exp.value);
  return exp.source.scopeType === 'default'
    ? NPDevI18n.t('properties.source.default', 'default: {value}', { value: shown })
    : NPDevI18n.t('properties.source.scoped', '{scope}={id}: {value}', { scope: exp.source.scopeType, id: exp.source.scopeId, value: shown });
}

function buildTable() {
  const table = document.createElement('table');
  table.className = 'npp-table npp-table--stack pr-table';
  const labels = [
    NPDevI18n.t('properties.table.property', 'Property'),
    NPDevI18n.t('properties.table.setHere', 'Set here'),
    NPDevI18n.t('properties.table.effective', 'Effective value / source'),
    ''
  ];
  const thead = document.createElement('thead');
  const hr = document.createElement('tr');
  labels.forEach(function (text) { const th = document.createElement('th'); th.textContent = text; hr.appendChild(th); });
  thead.appendChild(hr);
  table.appendChild(thead);
  table.appendChild(document.createElement('tbody'));
  return table;
}

async function load() {
  setStatus(NPDevI18n.t('properties.status.loading', 'Loading...'));
  try {
    const [propsR, scopesR] = await Promise.all([
      fetch('/api/properties', { headers: authHeaders() }),
      fetch('/api/properties/scopes', { headers: authHeaders() })
    ]);
    if (!propsR.ok || !scopesR.ok) {
      if (propsR.status === 401 || propsR.status === 403 || scopesR.status === 401 || scopesR.status === 403) { showLogin(true); }
      setStatus(NPDevI18n.t('properties.status.loadFailed', 'Could not load the properties (HTTP {props}/{scopes}). Sign in above, or open the app and sign in there.', { props: propsR.status, scopes: scopesR.status }), true);
      return;
    }
    const properties = await propsR.json();
    const scopes = await scopesR.json();
    if (properties.length === 0) {
      const none = document.createElement('p');
      none.textContent = NPDevI18n.t('properties.page.none', 'This app declares no properties yet.');
      const holder = document.getElementById('sections');
      holder.innerHTML = '';
      holder.appendChild(none);
      setStatus('');
      return;
    }

    const explanations = {};
    for (const p of properties) {
      const r = await fetch('/api/properties/' + encodeURIComponent(p.name), { headers: authHeaders() });
      explanations[p.name] = r.ok ? await r.json() : null;
    }

    const container = document.getElementById('sections');
    container.innerHTML = '';
    for (const scope of scopes) {
      const applicable = properties.filter(p => p.settableAt.includes(scope.name));
      if (applicable.length === 0) continue;
      const card = document.createElement('section');
      card.className = 'npp-card';
      const heading = document.createElement('h2');
      heading.textContent = scope.from
        ? NPDevI18n.t('properties.scope.legend', '{scope} ({from})', { scope: scope.name, from: scope.from })
        : NPDevI18n.t('properties.scope.legendRoot', '{scope} (tenant-wide root scope)', { scope: scope.name });
      card.appendChild(heading);
      const table = buildTable();
      const tbody = table.tBodies[0];
      for (const prop of applicable) {
        const exp = explanations[prop.name];
        const tr = document.createElement('tr');
        const nameCell = '<td>' + (prop.securityRelevant ? '<span class="pr-sec" title="' + esc(NPDevI18n.t('properties.table.securityRelevant', 'Security-relevant property')) + '">&#9888; </span>' : '')
          + esc(prop.label || prop.name) + '</td>';
        const widgetCell = '<td>' + widgetFor(prop, exp ? exp.value : prop.defaultValue) + '</td>';
        const srcCell = '<td class="pr-src">' + esc(sourceText(exp)) + '</td>';
        tr.innerHTML = nameCell + widgetCell + srcCell;
        const btnTd = document.createElement('td');
        const btn = document.createElement('button');
        btn.className = 'npp-btn npp-btn--sm';
        btn.textContent = NPDevI18n.t('properties.table.save', 'Save');
        // scopeId left blank -- the server resolves "my own identity at this scope" the same way
        // it resolves a read (see PropertyResolverController#resolveOwnScopeId). An admin acting on
        // a broader-than-self scope (e.g. tenant-wide) still gets THEIR OWN tenant, which is the
        // only sensible target anyway (tenant isolation means there is no other tenant to reach).
        btn.onclick = () => save(prop, scope.name, '');
        btnTd.appendChild(btn);
        tr.appendChild(btnTd);
        tbody.appendChild(tr);
      }
      if (window.NPPage) { window.NPPage.labelCells(table); }
      const wrap = document.createElement('div');
      wrap.className = 'npp-table-wrap';
      wrap.appendChild(table);
      card.appendChild(wrap);
      container.appendChild(card);
    }
    setStatus('');
  } catch (e) {
    setStatus(NPDevI18n.t('properties.status.loadError', 'Load error: {error}', { error: e.message }), true);
  }
}

window.addEventListener('DOMContentLoaded', function () {
  document.title = NPDevI18n.t('properties.page.title', '{app} - Properties', { app: document.getElementById('appName').textContent });
  document.getElementById('loginBtn').addEventListener('click', login);
  const stored = storedSession();
  if (stored) {
    // The app's own session: no extra sign-in, and no request is sent without a credential.
    token = stored;
    document.getElementById('who').textContent = NPDevI18n.t('properties.login.usingSession', 'Using the session you signed in with in the app.');
    load();
  } else {
    // Skip login ONLY for an auth.mode=none app (owner, 2026-12-08): there the runtime treats every caller as
    // ADMIN, so the read answers without a credential. Any other app answers 401/403 and gets the sign-in form.
    fetch('/api/properties', { headers: authHeaders() }).then(function (r) {
      if (r.ok) {
        document.getElementById('who').textContent = NPDevI18n.t('properties.login.noSignIn', 'This app has no sign-in, so no login is needed here.');
        load();
      } else {
        showLogin(true);
        setStatus(NPDevI18n.t('properties.status.signInFirst', 'Sign in to see the properties.'));
      }
    }).catch(function () {
      showLogin(true);
      setStatus(NPDevI18n.t('properties.status.signInFirst', 'Sign in to see the properties.'));
    });
  }
});
</script>
</body></html>
