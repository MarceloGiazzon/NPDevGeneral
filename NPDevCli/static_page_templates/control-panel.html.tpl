<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<link rel="icon" href="data:,">
<title>__APP__ - Control Panel</title><!-- i18n-ignore: the script below sets the translated title -->
<link rel="stylesheet" href="/np-page.css">
<link rel="stylesheet" href="/theme.css" onerror="this.remove()">
<script src="/npdev-i18n.js"></script>
<script>window.NPDevI18n = window.NPDevI18n || { use: function () {}, apply: function () {}, language: function () { return 'en'; }, t: function (id, text, vars) { return String(text).replace(/\{(\w+)\}/g, function (m, n) { return vars && vars[n] != null ? vars[n] : m; }); } };</script>
<script src="/np-page-i18n.js"></script>
<script src="/npdev-display.js"></script>
<script src="/np-page.js"></script>
<style>
 .cp-cols{display:flex;gap:var(--np-space-3);flex-wrap:wrap}
 .cp-cols > .npp-field{flex:1 1 180px;min-width:0}
 .cp-hint{font-size:var(--np-text-xs);color:var(--np-text-muted);font-weight:400}
 .cp-h3{margin:0 0 var(--np-space-1);font-size:var(--np-text-md)}
 .cp-adv{border-top:1px solid var(--np-border);padding-top:var(--np-space-4);margin-top:var(--np-space-4)}
 .cp-adv:first-of-type{border-top:0;padding-top:0;margin-top:0}
 .cp-adv .npp-sub{margin-bottom:var(--np-space-2)}
 .cp-narrow{max-width:260px}
 #gate{display:none}
 .cp-keybox{background:color-mix(in srgb,var(--np-positive) 12%,var(--np-surface));border:1px solid var(--np-positive);border-radius:var(--np-radius-lg);padding:var(--np-space-3) var(--np-space-4);margin:var(--np-space-3) 0 var(--np-space-4)}
 .cp-keybox .npp-row{flex-wrap:nowrap;align-items:flex-start}
 .cp-keybox code{flex:1;min-width:0;overflow-wrap:anywhere}
 #keyMsg,#qsMsg{min-height:1.3em;margin-top:var(--np-space-3);font-size:var(--np-text-sm)}
 .ok{color:var(--np-positive)}
 .err{color:var(--np-negative)}
 .muted{color:var(--np-text-muted);font-size:var(--np-text-sm)}
 #qsLog{display:none;background:var(--np-bg);border:1px solid var(--np-border);border-radius:var(--np-radius);padding:var(--np-space-3);font:var(--np-text-sm)/1.5 var(--np-font-mono);margin-top:var(--np-space-3);max-height:220px;overflow:auto;white-space:pre-wrap}
 #qsLog .step{color:var(--np-accent)}
 #qsResult{display:none;margin-top:var(--np-space-3);background:color-mix(in srgb,var(--np-positive) 12%,var(--np-surface));border:1px solid var(--np-positive);border-radius:var(--np-radius);padding:var(--np-space-3)}
 #qsResult div + div{margin-top:var(--np-space-1)}
 .cp-users-cell{background:var(--np-bg)}
 .cp-pill{display:inline-flex;align-items:center;gap:var(--np-space-1);background:var(--np-bg);border:1px solid var(--np-border-strong);border-radius:var(--np-radius-pill);padding:2px 4px 2px 9px;margin:0 5px 4px 0;font-size:var(--np-text-sm)}
 .cp-pill button{background:none;border:0;color:var(--np-negative);cursor:pointer;font-size:var(--np-text-md);line-height:1;padding:2px 5px}
 .cp-assign{display:flex;gap:var(--np-space-1);margin-top:2px;flex-wrap:wrap}
 .cp-assign select{width:auto;min-width:120px}
 .cp-linkcell{white-space:nowrap}
 .cp-linkcell button{margin-left:var(--np-space-2)}
 .cp-actions button + button{margin-left:var(--np-space-2)}
 .cp-nowrap{white-space:nowrap}
 @media (max-width:600px){.cp-linkcell,.cp-actions{white-space:normal}.cp-keybox .npp-row{flex-wrap:wrap}}
</style></head>
<body class="npp">
<header class="npp-topbar">
  <a class="npp-back" data-np-back href="/" data-i18n="pages.chrome.backToApp">Back to app</a>
  <span class="npp-topbar-title" id="appName">__APP__</span>
  <span class="npp-tools"></span>
</header>
<main class="npp-main npp-main--narrow">
  <h1 class="npp-h1" data-i18n="controlpanel.page.heading">Control Panel</h1>
  <p class="npp-sub" data-i18n="controlpanel.page.intro">This page is for whoever sets up and maintains this application (the "Super User") — not for the people who use it day to day. If you're looking for the regular login, that's a different page.</p>

  <section id="locked" class="npp-card">
    <h2 data-i18n="controlpanel.unlock.heading">Unlock the Control Panel</h2>
    <p class="npp-sub" data-i18n="controlpanel.unlock.intro">The very first time this application started, it saved a one-time key to a file at the path below. Open that file, copy its contents, and paste it into the field below. That key is your master password for this page only. Once you've saved it somewhere safe (a password manager, a note), you can delete that file — it isn't needed again.</p>
    <p class="npp-sub" data-i18n="controlpanel.unlock.lost">If it's already gone and you don't have the key saved anywhere, run the script below from this app's ops folder to get a new one (it will recreate that same file).</p>
    <p class="npp-sub"><code>Reissue-SuperUserKey.ps1</code></p><!-- i18n-ignore: a script file name -->
    <div class="cp-keybox">
      <b data-i18n="controlpanel.unlock.keyFile">Super User key file (inside this app's folder)</b>
      <div class="npp-row">
        <code>secrets/SUPER_USER_KEY.txt</code><!-- i18n-ignore: a file path, relative to the app -->
      </div>
    </div>
    <form id="unlockForm" onsubmit="return false;">
      <div class="npp-field">
        <label for="key" data-i18n="controlpanel.unlock.keyLabel">Super User key</label>
        <input type="password" id="key" placeholder="npk_..." autocomplete="off" />
      </div>
      <button class="npp-btn npp-btn--primary" id="saveKey" data-i18n="controlpanel.unlock.unlock">Unlock</button>
      <div id="keyMsg"></div>
    </form>
  </section>

  <div id="gate">
    <section class="npp-card npp-card--accent">
      <h2 data-i18n="controlpanel.quick.heading">Quick Start: set up a new workspace</h2>
      <p class="npp-sub" data-i18n="controlpanel.quick.intro">A workspace is a fully separate copy of this application's data — its own records and its own logins, kept apart from every other workspace. All workspaces share this application's one database: every record is tagged with the workspace it belongs to, and users only ever see their own workspace's records. Use this when setting up a new customer, a new demo, or a fresh start. It does three things at once: creates the workspace, loads starter data into it (optional), and creates its first login.</p>
      <div class="cp-cols">
        <div class="npp-field">
          <label for="qsName" data-i18n="controlpanel.quick.nameLabel">Workspace name</label>
          <input type="text" id="qsName" placeholder="Acme Warehousing" />
          <span class="cp-hint" data-i18n="controlpanel.quick.nameHint">A human-friendly name, shown in lists.</span>
        </div>
        <div class="npp-field">
          <label for="qsId" data-i18n="controlpanel.quick.idLabel">Workspace ID</label>
          <input type="text" id="qsId" placeholder="acme" />
          <span class="cp-hint" data-i18n="controlpanel.quick.idHint">Short, lowercase, no spaces — used behind the scenes.</span>
        </div>
      </div>
      <div class="npp-field">
        <label for="qsSeed" data-i18n="controlpanel.quick.seedLabel">Starter data</label>
        <select id="qsSeed"><option value="" data-i18n="controlpanel.quick.seedNone">(start empty, no starter data)</option></select>
        <span class="cp-hint" data-i18n="controlpanel.quick.seedHint">Pre-built demo warehouses so you don't have to enter everything by hand. Optional.</span>
      </div>
      <form id="quickStartForm" onsubmit="return false;">
        <div class="cp-cols">
          <div class="npp-field">
            <label for="qsUsername" data-i18n="controlpanel.quick.firstLoginUsername">First login — username</label>
            <input type="text" id="qsUsername" placeholder="admin" autocomplete="username" />
          </div>
          <div class="npp-field">
            <label for="qsDisplayName" data-i18n="controlpanel.fields.theirName">Their name</label>
            <input type="text" id="qsDisplayName" placeholder="Acme Administrator" autocomplete="name" />
          </div>
          <div class="npp-field">
            <label for="qsPassword" data-i18n="controlpanel.fields.password">Password</label>
            <input type="password" id="qsPassword" autocomplete="new-password" />
          </div>
        </div>
        <button class="npp-btn npp-btn--primary" id="qsSubmit" data-i18n="controlpanel.quick.create">Create workspace</button>
      </form>
      <div id="qsLog"></div>
      <div id="qsResult"></div>
    </section>

    <section class="npp-card">
      <h2 data-i18n="controlpanel.advanced.heading">Advanced</h2>
      <p class="npp-sub" data-i18n="controlpanel.advanced.intro">These are the same tools Quick Start uses, exposed individually — useful once you already have a workspace and want to add data or a login to it later, without creating a new one.</p>

      <div class="cp-adv">
        <h3 class="cp-h3" data-i18n="controlpanel.tenants.heading">Workspaces</h3>
        <p class="npp-sub" data-i18n="controlpanel.tenants.intro">Every workspace on this server, with its sign-in link. "Users" shows who can log in to that workspace — passwords are stored one-way encrypted and can never be shown, but you can set a new one there. "Disable" blocks all of that workspace's users from logging in, without deleting any data — useful for suspending a customer.</p>
        <div id="tenantsTable"></div>
      </div>

      <div class="cp-adv">
        <h3 class="cp-h3" data-i18n="controlpanel.seeds.heading">Load starter data into an existing workspace</h3>
        <p class="npp-sub" data-i18n="controlpanel.seeds.intro">Pick a workspace, then click Run next to a starter dataset to load it in.</p>
        <div class="npp-field cp-narrow">
          <label for="seedTenantId" data-i18n="controlpanel.seeds.intoLabel">Into which workspace?</label>
          <select id="seedTenantId"><option value="" data-i18n="controlpanel.common.chooseWorkspace">(choose a workspace)</option></select>
        </div>
        <div id="seedsTable"></div>
      </div>

      <div class="cp-adv">
        <h3 class="cp-h3" data-i18n="controlpanel.addLogin.heading">Add a login</h3>
        <p class="npp-sub" data-i18n="controlpanel.addLogin.intro">Creates a login for a workspace (not a Super User — a regular Admin, same as Quick Start's first login). In a new app, this is how the first administrator is created.</p>
        <form id="addLoginForm" onsubmit="return false;">
          <div class="cp-cols">
            <div class="npp-field"><label for="tuTenantId" data-i18n="controlpanel.fields.workspace">Workspace</label><select id="tuTenantId"><option value="" data-i18n="controlpanel.addLogin.homeWorkspace">(this app's own workspace)</option></select></div>
            <div class="npp-field"><label for="tuUsername" data-i18n="controlpanel.fields.username">Username</label><input type="text" id="tuUsername" autocomplete="username" /></div>
            <div class="npp-field"><label for="tuDisplayName" data-i18n="controlpanel.fields.theirName">Their name</label><input type="text" id="tuDisplayName" autocomplete="name" /></div>
            <div class="npp-field"><label for="tuPassword" data-i18n="controlpanel.fields.password">Password</label><input type="password" id="tuPassword" autocomplete="new-password" /></div>
          </div>
          <button class="npp-btn npp-btn--sm" id="createTenantAdmin" data-i18n="controlpanel.addLogin.create">Create login</button>
        </form>
        <div id="tenantAdminResult" class="muted"></div>
      </div>
    </section>
  </div>
</main>
<script>
// Same-origin when served by the app (works via localhost, 127.0.0.1, or a LAN IP);
// the absolute fallback only matters for the reference copy opened from disk.
const BASE = (location.protocol === 'file:') ? '__BASE__' : '';
const ORIGIN = (location.protocol === 'file:') ? '__BASE__' : location.origin;
const $ = (id) => document.getElementById(id);
function key() { return localStorage.getItem('npdev.controlpanel.key') || ''; }
function slugify(v) { return (v || '').toLowerCase().trim().replace(/[^a-z0-9]+/g, '-').replace(/(^-|-$)/g, ''); }
function flashCopyBtn(btn){ const o = btn.dataset.o || btn.textContent; btn.dataset.o = o; btn.textContent = NPDevI18n.t('controlpanel.copy.copied', 'Copied'); setTimeout(() => btn.textContent = o, 1200); }
function legacyCopy(v, btn){ try { const t = document.createElement('textarea'); t.value = v; t.style.position = 'fixed'; t.style.opacity = '0'; document.body.appendChild(t); t.focus(); t.select(); document.execCommand('copy'); document.body.removeChild(t); flashCopyBtn(btn); } catch (e) { btn.textContent = NPDevI18n.t('controlpanel.copy.failed', 'Failed'); } }
function copyText(v, btn){ if (navigator.clipboard && navigator.clipboard.writeText) { navigator.clipboard.writeText(v).then(() => flashCopyBtn(btn)).catch(() => legacyCopy(v, btn)); } else { legacyCopy(v, btn); } }
function labelCells(table){ if (window.NPPage) { window.NPPage.labelCells(table); } }
function headRow(labels){ const thead = document.createElement('thead'); const tr = document.createElement('tr'); labels.forEach(function (text) { const th = document.createElement('th'); th.textContent = text; tr.appendChild(th); }); thead.appendChild(tr); return thead; }
function newTable(labels){ const table = document.createElement('table'); table.className = 'npp-table npp-table--stack'; table.appendChild(headRow(labels)); return table; }
function showTable(el, table){ const wrap = document.createElement('div'); wrap.className = 'npp-table-wrap'; wrap.appendChild(table); el.innerHTML = ''; el.appendChild(wrap); }

window.addEventListener('DOMContentLoaded', function () {
  document.title = NPDevI18n.t('controlpanel.page.title', '{app} - Control Panel', { app: $('appName').textContent });
  const saved = localStorage.getItem('npdev.controlpanel.key');
  if (saved) { $('key').value = saved; unlock(); }

  $('saveKey').addEventListener('click', unlock);
  $('qsName').addEventListener('input', function () {
    if (!$('qsId').dataset.touched) $('qsId').value = slugify($('qsName').value);
  });
  $('qsId').addEventListener('input', function () { $('qsId').dataset.touched = '1'; });
  $('qsSubmit').addEventListener('click', runQuickStart);
  $('createTenantAdmin').addEventListener('click', createTenantAdmin);
});

async function unlock() {
  const k = $('key').value.trim();
  if (!k) { setKeyMsg(NPDevI18n.t('controlpanel.unlock.pasteFirst', 'Paste the key from the startup log first.'), 'err'); return; }
  localStorage.setItem('npdev.controlpanel.key', k);
  try {
    await api('/api/admin/tenants'); // validates the key actually works before revealing the page
    $('locked').style.display = 'none';
    $('gate').style.display = 'block';
    loadTenants();
    loadSeeds();
  } catch (e) {
    const friendly = e.message === 'invalid_super_user_key'
      ? NPDevI18n.t('controlpanel.unlock.notRecognized', "That key wasn't recognized. Double-check you copied it exactly, with no extra spaces.")
      : NPDevI18n.t('controlpanel.unlock.notAccepted', 'That key was not accepted: {error}', { error: e.message });
    setKeyMsg(friendly, 'err');
  }
}

function setKeyMsg(text, cls) { const m = $('keyMsg'); m.className = cls || ''; m.textContent = text; }

async function api(path, options) {
  options = options || {};
  options.headers = Object.assign({ 'X-Super-User-Key': key(), 'Content-Type': 'application/json' }, options.headers || {});
  const res = await fetch(BASE + path, options);
  const text = await res.text();
  let parsed = null;
  try { parsed = text ? JSON.parse(text) : null; } catch (e) { /* leave null */ }
  if (!res.ok) {
    const errMsg = (parsed && (parsed.error || parsed.message)) || text || ('HTTP ' + res.status);
    throw new Error(errMsg);
  }
  return parsed;
}

function qsLog(text, cls) {
  const el = $('qsLog');
  el.style.display = 'block';
  const line = document.createElement('div');
  line.className = cls || '';
  line.textContent = text;
  el.appendChild(line);
  el.scrollTop = el.scrollHeight;
}

async function runQuickStart() {
  const name = $('qsName').value.trim();
  const tenantId = $('qsId').value.trim();
  const seedId = $('qsSeed').value;
  const username = $('qsUsername').value.trim();
  const displayName = $('qsDisplayName').value.trim();
  const password = $('qsPassword').value;

  if (!tenantId || !username || !displayName || !password) {
    qsLog(NPDevI18n.t('controlpanel.quick.fillIn', 'Please fill in Workspace ID, username, name, and password.'), 'err');
    return;
  }
  $('qsSubmit').disabled = true;
  $('qsLog').innerHTML = ''; $('qsLog').style.display = 'block';
  $('qsResult').style.display = 'none';

  try {
    qsLog(NPDevI18n.t('controlpanel.quick.creating', 'Creating workspace "{tenant}"...', { tenant: tenantId }), 'step');
    await api('/api/admin/tenants', { method: 'POST', body: JSON.stringify({ tenantId: tenantId, displayName: name || tenantId }) });
    qsLog(NPDevI18n.t('controlpanel.quick.created', 'Workspace created.'), 'ok');

    if (seedId) {
      qsLog(NPDevI18n.t('controlpanel.quick.loadingSeed', 'Loading starter data ({seed})...', { seed: seedId }), 'step');
      const seedResult = await api('/api/admin/seeds/' + encodeURIComponent(seedId) + '/run?tenantId=' + encodeURIComponent(tenantId), { method: 'POST' });
      if (seedResult.ok) { qsLog(NPDevI18n.t('controlpanel.quick.seedLoaded', 'Starter data loaded.'), 'ok'); }
      else { qsLog(NPDevI18n.t('controlpanel.quick.seedFailed', 'Starter data failed to load: {reason} (workspace was still created).', { reason: seedResult.failureMessage || NPDevI18n.t('controlpanel.common.unknownError', 'unknown error') }), 'err'); }
    }

    qsLog(NPDevI18n.t('controlpanel.quick.creatingLogin', 'Creating first login "{username}"...', { username: username }), 'step');
    await api('/api/admin/tenant-admins', { method: 'POST', body: JSON.stringify({ tenantId: tenantId, username: username, displayName: displayName, password: password }) });
    qsLog(NPDevI18n.t('controlpanel.quick.loginCreated', 'Login created.'), 'ok');

    const result = $('qsResult');
    result.style.display = 'block';
    result.innerHTML = '';
    const done = document.createElement('div');
    done.textContent = NPDevI18n.t('controlpanel.quick.done', 'Done! The first login "{username}" is ready in workspace "{tenant}".', { username: username, tenant: tenantId });
    const linkLine = document.createElement('div');
    const a = document.createElement('a');
    a.href = 'login.html?username=' + encodeURIComponent(username) + '&tenant=' + encodeURIComponent(tenantId);
    a.target = '_blank';
    a.textContent = NPDevI18n.t('controlpanel.quick.openSignIn', 'Open the sign-in page');
    linkLine.appendChild(a);
    result.appendChild(done);
    result.appendChild(linkLine);

    loadTenants();
  } catch (e) {
    qsLog(NPDevI18n.t('controlpanel.common.failed', 'Failed: {error}', { error: e.message }), 'err');
  } finally {
    $('qsSubmit').disabled = false;
  }
}

async function loadTenants() {
  try {
    const tenants = await api('/api/admin/tenants');
    renderTenants(Array.isArray(tenants) ? tenants : []);
  } catch (e) { /* Advanced section only; Quick Start already reports its own errors */ }
}

function loginUrl(tenantId) { return ORIGIN + '/login.html?tenant=' + encodeURIComponent(tenantId); }

function populateTenantSelects(rows) {
  ['seedTenantId', 'tuTenantId'].forEach(function (id) {
    const select = $(id);
    const current = select.value;
    while (select.options.length > 1) select.remove(1);
    rows.forEach(function (t) {
      const opt = document.createElement('option');
      opt.value = t.tenantId;
      const label = t.displayName ? t.displayName + ' (' + t.tenantId + ')' : t.tenantId;
      opt.textContent = t.status === 'DISABLED' ? NPDevI18n.t('controlpanel.tenants.optionDisabled', '{name} (disabled)', { name: label }) : label;
      select.appendChild(opt);
    });
    select.value = current;
  });
}

function renderTenants(rows) {
  populateTenantSelects(rows);
  const el = $('tenantsTable');
  if (!rows.length) { el.innerHTML = ''; const none = document.createElement('div'); none.className = 'muted'; none.textContent = NPDevI18n.t('controlpanel.tenants.none', 'No workspaces yet — use Quick Start above to create the first one.'); el.appendChild(none); return; }
  const table = newTable([
    NPDevI18n.t('controlpanel.tenants.colWorkspace', 'Workspace'),
    NPDevI18n.t('controlpanel.tenants.colName', 'Name'),
    NPDevI18n.t('controlpanel.tenants.colStatus', 'Status'),
    NPDevI18n.t('controlpanel.tenants.colLink', 'Sign-in link'),
    ''
  ]);
  const tbody = document.createElement('tbody');
  rows.forEach(function (t) {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td>' + escHtml(t.tenantId) + '</td><td>' + escHtml(t.displayName || '') + '</td><td class="cp-nowrap">' + escHtml(t.status) + '</td><td class="cp-linkcell"></td><td class="cp-actions"></td>';

    const linkCell = tr.children[3];
    const a = document.createElement('a');
    a.href = loginUrl(t.tenantId);
    a.target = '_blank';
    a.textContent = 'login.html?tenant=' + t.tenantId; /* i18n-ignore: a URL, not text */
    linkCell.appendChild(a);
    const copyBtn = document.createElement('button');
    copyBtn.className = 'npp-btn npp-btn--sm';
    copyBtn.textContent = NPDevI18n.t('controlpanel.tenants.copyLink', 'Copy link');
    copyBtn.title = NPDevI18n.t('controlpanel.tenants.copyLinkTitle', 'Copy full sign-in link');
    copyBtn.onclick = function () { copyText(loginUrl(t.tenantId), copyBtn); };
    linkCell.appendChild(copyBtn);

    const actions = tr.children[4];
    const usersBtn = document.createElement('button');
    usersBtn.className = 'npp-btn npp-btn--sm';
    usersBtn.textContent = NPDevI18n.t('controlpanel.tenants.users', 'Users');
    usersBtn.onclick = function () { toggleUsersRow(t.tenantId, tr, usersBtn); };
    actions.appendChild(usersBtn);
    const btn = document.createElement('button');
    btn.className = 'npp-btn npp-btn--sm';
    const action = t.status === 'DISABLED' ? 'enable' : 'disable';
    btn.textContent = action === 'enable' ? NPDevI18n.t('controlpanel.tenants.enable', 'Enable') : NPDevI18n.t('controlpanel.tenants.disable', 'Disable');
    btn.onclick = function () { toggleTenant(t.tenantId, action); };
    actions.appendChild(btn);

    tbody.appendChild(tr);
  });
  table.appendChild(tbody);
  labelCells(table);
  showTable(el, table);
}

async function toggleUsersRow(tenantId, tr, btn) {
  if (tr.nextElementSibling && tr.nextElementSibling.dataset.usersFor === tenantId) {
    tr.nextElementSibling.remove();
    btn.textContent = NPDevI18n.t('controlpanel.tenants.users', 'Users');
    return;
  }
  btn.disabled = true;
  try {
    const users = await api('/api/admin/tenants/' + encodeURIComponent(tenantId) + '/users');
    const row = document.createElement('tr');
    row.dataset.usersFor = tenantId;
    const cell = document.createElement('td');
    cell.colSpan = 5;
    cell.className = 'cp-users-cell';
    if (!users || !users.length) {
      const none = document.createElement('span');
      none.className = 'muted';
      none.textContent = NPDevI18n.t('controlpanel.users.none', 'No logins in this workspace yet — add one below under "Add a login".');
      cell.appendChild(none);
    } else {
      const declaredRoles = await loadDeclaredRoles();
      const inner = newTable([
        NPDevI18n.t('controlpanel.users.colUsername', 'Username'),
        NPDevI18n.t('controlpanel.users.colName', 'Name'),
        NPDevI18n.t('controlpanel.users.colRoles', 'Roles'),
        NPDevI18n.t('controlpanel.users.colPassword', 'Password')
      ]);
      const tb = document.createElement('tbody');
      users.forEach(function (u) {
        const r = document.createElement('tr');
        r.innerHTML = '<td>' + escHtml(u.username) + '</td><td>' + escHtml(u.displayName || '') + '</td><td></td><td></td>';
        renderUserRolesCell(r.children[2], tenantId, u, declaredRoles);
        const reset = document.createElement('button');
        reset.className = 'npp-btn npp-btn--sm';
        reset.textContent = u.hasPassword ? NPDevI18n.t('controlpanel.users.setNewPassword', 'Set new password') : NPDevI18n.t('controlpanel.users.setPassword', 'Set password');
        reset.title = NPDevI18n.t('controlpanel.users.passwordNote', 'Passwords are stored one-way encrypted and cannot be shown; you can only set a new one.');
        reset.onclick = function () { resetUserPassword(tenantId, u.username); };
        r.lastElementChild.appendChild(reset);
        tb.appendChild(r);
      });
      inner.appendChild(tb);
      labelCells(inner);
      const wrap = document.createElement('div');
      wrap.className = 'npp-table-wrap';
      wrap.appendChild(inner);
      cell.appendChild(wrap);
    }
    row.appendChild(cell);
    tr.after(row);
    btn.textContent = NPDevI18n.t('controlpanel.tenants.hideUsers', 'Hide users');
  } catch (e) {
    alert(NPDevI18n.t('controlpanel.users.loadFailed', 'Could not load users: {error}', { error: e.message }));
  } finally {
    btn.disabled = false;
  }
}

async function resetUserPassword(tenantId, username) {
  const pwd = prompt(NPDevI18n.t('controlpanel.users.newPasswordPrompt', 'New password for "{username}" in workspace "{tenant}":', { username: username, tenant: tenantId }));
  if (!pwd) return;
  try {
    await api('/api/admin/tenants/' + encodeURIComponent(tenantId) + '/users/' + encodeURIComponent(username) + '/password',
      { method: 'PUT', body: JSON.stringify({ password: pwd }) });
    alert(NPDevI18n.t('controlpanel.users.passwordUpdated', 'Password updated for "{username}".', { username: username }));
  } catch (e) { alert(NPDevI18n.t('controlpanel.common.failed', 'Failed: {error}', { error: e.message })); }
}

// Move 11 W3 (RC-B2): the model owns which roles exist (declared in roles[]); this page just
// offers them for assignment. Fetched once per page load, not once per row.
let _declaredRolesCache = null;
async function loadDeclaredRoles() {
  if (_declaredRolesCache) return _declaredRolesCache;
  try {
    const roles = await api('/api/admin/roles');
    _declaredRolesCache = Array.isArray(roles) ? roles : [];
  } catch (e) {
    _declaredRolesCache = [];
  }
  return _declaredRolesCache;
}

function renderUserRolesCell(cell, tenantId, user, declaredRoles) {
  cell.innerHTML = '';
  const assigned = user.roles || [];
  assigned.forEach(function (roleName) {
    const pill = document.createElement('span');
    pill.className = 'cp-pill';
    pill.textContent = roleName;
    const x = document.createElement('button');
    x.textContent = '×';
    x.title = NPDevI18n.t('controlpanel.users.revokeTitle', 'Revoke this role');
    x.onclick = function () { revokeUserRole(tenantId, user.username, roleName, cell, declaredRoles); };
    pill.appendChild(x);
    cell.appendChild(pill);
  });
  const assignable = declaredRoles.filter(function (r) { return assigned.indexOf(r.name) === -1; });
  if (!declaredRoles.length) {
    const note = document.createElement('div');
    note.className = 'muted';
    note.textContent = NPDevI18n.t('controlpanel.users.noRoles', "(this app's model declares no roles)");
    cell.appendChild(note);
    return;
  }
  if (!assignable.length) {
    return;
  }
  const wrap = document.createElement('div');
  wrap.className = 'cp-assign';
  const select = document.createElement('select');
  assignable.forEach(function (r) {
    const opt = document.createElement('option');
    opt.value = r.name;
    opt.textContent = r.name;
    select.appendChild(opt);
  });
  const addBtn = document.createElement('button');
  addBtn.className = 'npp-btn npp-btn--sm';
  addBtn.textContent = NPDevI18n.t('controlpanel.users.addRole', '+ Add');
  addBtn.onclick = function () { grantUserRole(tenantId, user.username, select.value, cell, declaredRoles, user); };
  wrap.appendChild(select);
  wrap.appendChild(addBtn);
  cell.appendChild(wrap);
}

async function grantUserRole(tenantId, username, role, cell, declaredRoles, user) {
  try {
    await api('/api/admin/tenants/' + encodeURIComponent(tenantId) + '/users/' + encodeURIComponent(username) + '/roles',
      { method: 'POST', body: JSON.stringify({ role: role }) });
    user.roles = (user.roles || []).concat([role]);
    renderUserRolesCell(cell, tenantId, user, declaredRoles);
  } catch (e) { alert(NPDevI18n.t('controlpanel.users.grantFailed', 'Could not grant role: {error}', { error: e.message })); }
}

async function revokeUserRole(tenantId, username, role, cell, declaredRoles) {
  if (!confirm(NPDevI18n.t('controlpanel.users.revokeConfirm', 'Revoke role "{role}" from "{username}"? This takes effect on their next request.', { role: role, username: username }))) return;
  try {
    const user = { username: username, roles: [] };
    await api('/api/admin/tenants/' + encodeURIComponent(tenantId) + '/users/' + encodeURIComponent(username)
      + '/roles/' + encodeURIComponent(role), { method: 'DELETE' });
    // Re-derive the pill list from the DOM rather than refetching the whole user list.
    const remaining = Array.from(cell.querySelectorAll('.cp-pill')).map(function (s) { return s.firstChild.textContent; })
      .filter(function (name) { return name !== role; });
    user.roles = remaining;
    renderUserRolesCell(cell, tenantId, user, declaredRoles);
  } catch (e) { alert(NPDevI18n.t('controlpanel.users.revokeFailed', 'Could not revoke role: {error}', { error: e.message })); }
}

async function toggleTenant(tenantId, action) {
  try {
    await api('/api/admin/tenants/' + encodeURIComponent(tenantId) + '/' + action, { method: 'POST' });
    loadTenants();
  } catch (e) {
    alert(action === 'enable'
      ? NPDevI18n.t('controlpanel.tenants.enableFailed', 'Could not enable workspace: {error}', { error: e.message })
      : NPDevI18n.t('controlpanel.tenants.disableFailed', 'Could not disable workspace: {error}', { error: e.message }));
  }
}

async function loadSeeds() {
  try {
    const seeds = await api('/api/admin/seeds');
    renderSeeds(Array.isArray(seeds) ? seeds : []);
    populateSeedDropdown(Array.isArray(seeds) ? seeds : []);
  } catch (e) { /* Advanced section only */ }
}

function populateSeedDropdown(rows) {
  const select = $('qsSeed');
  rows.forEach(function (s) {
    const opt = document.createElement('option');
    opt.value = s.id;
    opt.textContent = s.label || s.id;
    opt.title = s.description || '';
    select.appendChild(opt);
  });
}

function renderSeeds(rows) {
  const el = $('seedsTable');
  if (!rows.length) { el.innerHTML = ''; const none = document.createElement('div'); none.className = 'muted'; none.textContent = NPDevI18n.t('controlpanel.seeds.none', 'No starter datasets declared for this app.'); el.appendChild(none); return; }
  const table = newTable([
    NPDevI18n.t('controlpanel.seeds.colDataset', 'Dataset'),
    NPDevI18n.t('controlpanel.seeds.colDescription', 'Description'),
    ''
  ]);
  const tbody = document.createElement('tbody');
  rows.forEach(function (s) {
    const tr = document.createElement('tr');
    tr.innerHTML = '<td>' + escHtml(s.label || s.id) + '</td><td class="muted">' + escHtml(s.description || '') + '</td><td></td>';
    const btn = document.createElement('button');
    btn.className = 'npp-btn npp-btn--sm';
    btn.textContent = NPDevI18n.t('controlpanel.seeds.run', 'Run');
    btn.onclick = function () { runSeed(s.id); };
    tr.lastElementChild.appendChild(btn);
    tbody.appendChild(tr);
  });
  table.appendChild(tbody);
  labelCells(table);
  showTable(el, table);
}

async function runSeed(id) {
  const tenantId = $('seedTenantId').value.trim();
  if (!tenantId) { alert(NPDevI18n.t('controlpanel.seeds.chooseFirst', 'Enter which workspace to load this data into first.')); return; }
  try {
    const result = await api('/api/admin/seeds/' + encodeURIComponent(id) + '/run?tenantId=' + encodeURIComponent(tenantId), { method: 'POST' });
    alert(result.ok
      ? NPDevI18n.t('controlpanel.seeds.loaded', 'Loaded successfully.')
      : NPDevI18n.t('controlpanel.common.failed', 'Failed: {error}', { error: result.failureMessage || NPDevI18n.t('controlpanel.common.unknownError', 'unknown error') }));
  } catch (e) { alert(NPDevI18n.t('controlpanel.common.failed', 'Failed: {error}', { error: e.message })); }
}

async function createTenantAdmin() {
  const body = {
    tenantId: $('tuTenantId').value.trim(),
    username: $('tuUsername').value.trim(),
    displayName: $('tuDisplayName').value.trim(),
    password: $('tuPassword').value
  };
  if (!body.username || !body.displayName || !body.password) {
    $('tenantAdminResult').textContent = NPDevI18n.t('controlpanel.addLogin.allRequired', 'Fill in the username, the name and the password.');
    return;
  }
  try {
    const result = await api('/api/admin/tenant-admins', { method: 'POST', body: JSON.stringify(body) });
    $('tenantAdminResult').textContent = NPDevI18n.t('controlpanel.addLogin.created', 'Created "{username}" in workspace "{tenant}".', { username: result.username, tenant: result.tenantId });
    $('tuUsername').value = ''; $('tuDisplayName').value = ''; $('tuPassword').value = '';
  } catch (e) { $('tenantAdminResult').textContent = NPDevI18n.t('controlpanel.common.failed', 'Failed: {error}', { error: e.message }); }
}

function escHtml(v) { return (v == null ? '' : String(v)).replace(/[&<>]/g, function (c) { return ({'&':'&amp;','<':'&lt;','>':'&gt;'})[c]; }); }
</script>
</body></html>
