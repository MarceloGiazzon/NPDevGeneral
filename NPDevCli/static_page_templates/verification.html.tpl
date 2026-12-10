<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>__APP__ - Verification</title><!-- i18n-ignore: the script below sets the translated title -->
<meta name="viewport" content="width=device-width, initial-scale=1">
<link rel="stylesheet" href="/np-page.css">
<link rel="stylesheet" href="/theme.css" onerror="this.remove()">
<script src="/npdev-i18n.js"></script>
<script>window.NPDevI18n = window.NPDevI18n || { use: function () {}, apply: function () {}, language: function () { return 'en'; }, t: function (id, text, vars) { return String(text).replace(/\{(\w+)\}/g, function (m, n) { return vars && vars[n] != null ? vars[n] : m; }); } };</script>
<script src="/np-page-i18n.js"></script>
<script src="/npdev-display.js"></script>
<script src="/np-page.js"></script>
<style>
  .vf-cols { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(210px, 100%), 1fr)); gap: var(--np-space-3); margin-bottom: var(--np-space-5); }
  .vf-col { border: 1px solid var(--np-border); background: var(--np-surface); border-radius: var(--np-radius-lg); padding: var(--np-space-3); }
  .npp .vf-col h2 { margin: 0; font-size: var(--np-text-xs); text-transform: uppercase; letter-spacing: .08em; color: var(--np-text-muted); font-weight: 600; }
  .vf-col b { float: right; color: var(--np-text); }
  .vf-id { color: var(--np-text-muted); }
  .vf-never { color: var(--np-text-muted); }
  .vf-badge { text-transform: uppercase; }
  .vf-act { margin-right: var(--np-space-1); }
  .vf-run { color: var(--np-positive); border-color: var(--np-positive); }
  .vf-run::before { content: "\25B6\00a0"; }
  .vf-stop::before { content: "\25A0\00a0"; }
  @media (max-width: 600px) { .npp-table--stack td:empty { display: none; } }
</style>
</head>
<body class="npp">
<header class="npp-topbar">
  <a class="npp-back" data-np-back href="/" data-i18n="pages.chrome.backToApp">Back to app</a>
  <span class="npp-topbar-title" id="appName">__APP__</span>
  <span class="npp-tools"></span>
</header>
<main class="npp-main npp-main--wide">
<h1 class="npp-h1" data-i18n="verification.page.heading">Verification</h1>
<p class="npp-sub" id="subject"></p>
<p class="npp-sub" id="healthNote" style="display:none" data-i18n="verification.page.healthNote">Signed in as Super User: Status-App, Status-Environment and Check-Provenance can be run live below. Every other row stays a last-known snapshot — no other script is ever reachable from this page.</p>

<div class="vf-cols" id="cols"></div>
<div class="npp-table-wrap">
<table id="table" class="npp-table npp-table--stack">
  <thead id="head"></thead>
  <tbody id="rows"></tbody>
</table>
</div>

<p class="npp-note" data-i18n="verification.page.note">Rows without a Live action show what was true when this page was generated (works with the app stopped). To see fresh results for those, re-run the generated verification and regenerate this page.</p>
</main>

<script>
var VERIFICATION = __BLOB__;
var HEALTH_ITEMS = {}; // healthId -> live item, populated only if /api/admin/health/items succeeds (SUPERUSER)
var HEALTH_AVAILABLE = false;
var HEALTH_POLL = null;

function key(){ return localStorage.getItem('npdev.controlpanel.key') || ''; }
function esc(v){ var d=document.createElement('div'); d.textContent= v==null?'':String(v); return d.innerHTML; }
function dur(v){ if(v==null) return '—'; return v>=60 ? (v/60).toFixed(1)+' min' : v+'s'; }
function rel(iso){
  if(!iso) return '—';
  var d=(new Date(iso)).getTime(); if(!isFinite(d)) return esc(iso);
  var m=Math.floor((Date.now()-d)/60000);
  if(m<1) return NPDevI18n.t('verification.time.justNow', 'just now');
  if(m<60) return NPDevI18n.t('verification.time.minutesAgo', '{n}m ago', { n: m });
  var h=Math.floor(m/60);
  if(h<24) return NPDevI18n.t('verification.time.hoursAgo', '{n}h ago', { n: h });
  return NPDevI18n.t('verification.time.daysAgo', '{n}d ago', { n: Math.floor(h/24) });
}
function col(item){ if(!item.lastRun) return 'never-run'; if(item.lastRun.result==='failed'||item.lastRun.result==='timed-out') return 'failing'; return 'healthy'; }
var COL_KEYS=['never-run','failing','stale','healthy'];
function colLabel(k){
  if(k==='never-run') return NPDevI18n.t('verification.state.neverRun', 'Never run');
  if(k==='failing') return NPDevI18n.t('verification.state.failing', 'Failing');
  if(k==='stale') return NPDevI18n.t('verification.state.stale', 'Stale');
  return NPDevI18n.t('verification.state.healthy', 'Healthy');
}
function resultLabel(r){
  if(r==='passed') return NPDevI18n.t('verification.result.passed', 'Passed');
  if(r==='failed') return NPDevI18n.t('verification.result.failed', 'Failed');
  if(r==='timed-out') return NPDevI18n.t('verification.result.timedOut', 'Timed out');
  if(r==='running') return NPDevI18n.t('verification.result.running', 'Running');
  if(r==='skipped') return NPDevI18n.t('verification.result.skipped', 'Skipped');
  if(r==='not-applicable') return NPDevI18n.t('verification.result.notApplicable', 'Not applicable');
  if(r==='cancelled') return NPDevI18n.t('verification.result.cancelled', 'Cancelled');
  if(r==='stopped') return NPDevI18n.t('verification.result.stopped', 'Stopped');
  return String(r);
}
function badge(r){
  if(!r) return '<span class="vf-never">—</span>';
  var c = r==='passed' ? 'ok' : (r==='failed'||r==='timed-out') ? 'bad' : r==='running' ? 'info' : 'warn';
  return '<span class="npp-badge npp-badge--'+c+' vf-badge">'+esc(resultLabel(r))+'</span>';
}

function effectiveItem(i){
  // The live overlay wins whenever it has actually run this session -- otherwise fall back to the
  // baked-in last-known snapshot, so a never-refreshed page still shows something meaningful.
  if(i.healthId && HEALTH_ITEMS[i.healthId] && HEALTH_ITEMS[i.healthId].lastRun){
    return Object.assign({}, i, { lastRun: HEALTH_ITEMS[i.healthId].lastRun });
  }
  return i;
}

function actionsCell(i){
  if(!i.healthId || !HEALTH_AVAILABLE) return '';
  var live = HEALTH_ITEMS[i.healthId] || {};
  var running = live.lastRun && live.lastRun.result === 'running';
  var runBtn = '<button class="npp-btn npp-btn--sm vf-act vf-run actbtn run" data-run="'+esc(i.healthId)+'"'+(running?' disabled':'')+'>'+esc(NPDevI18n.t('verification.live.run', 'Run'))+'</button>';
  var stopBtn = '<button class="npp-btn npp-btn--sm npp-btn--danger vf-act vf-stop actbtn stop" data-stop="'+esc(i.healthId)+'"'+(running?'':' disabled')+'>'+esc(NPDevI18n.t('verification.live.stop', 'Stop'))+'</button>';
  var logBtn = (live.lastRun) ? '<button class="npp-btn npp-btn--sm vf-act actbtn" data-log="'+esc(i.healthId)+'">'+esc(NPDevI18n.t('verification.live.log', 'Log'))+'</button>' : '';
  return runBtn+stopBtn+logBtn;
}

function renderHead(){
  var labels = [
    NPDevI18n.t('verification.col.state', 'State'),
    NPDevI18n.t('verification.col.item', 'Item'),
    NPDevI18n.t('verification.col.category', 'Category'),
    NPDevI18n.t('verification.col.lastResult', 'Last result'),
    NPDevI18n.t('verification.col.lastRun', 'Last run'),
    NPDevI18n.t('verification.col.lastDuration', 'Last duration'),
    NPDevI18n.t('verification.col.description', 'Last-known description'),
    NPDevI18n.t('verification.col.live', 'Live')
  ];
  document.getElementById('head').innerHTML = '<tr>'+labels.map(function(l){ return '<th>'+esc(l)+'</th>'; }).join('')+'</tr>';
}

function render(){
  var doc = VERIFICATION;
  renderHead();
  if(!doc || !doc.items) {
    document.getElementById('subject').textContent = NPDevI18n.t('verification.page.subject', "Inventory of this app's verification checks and their last-known results.");
    document.getElementById('rows').innerHTML='<tr><td colspan="8">'+esc(NPDevI18n.t('verification.page.none', 'No verification items declared.'))+'</td></tr>';
    return;
  }
  var counts={ 'never-run':0,'failing':0,'stale':0,'healthy':0 };
  var effective = doc.items.map(effectiveItem);
  effective.forEach(function(i){ counts[col(i)]++; });
  var cols='';
  COL_KEYS.forEach(function(k){ cols+='<div class="vf-col"><h2>'+esc(colLabel(k))+' <b>'+counts[k]+'</b></h2></div>'; });
  document.getElementById('cols').innerHTML=cols;
  var s=doc.subject||{};
  document.getElementById('subject').textContent = NPDevI18n.t('verification.page.subjectGenerated', "Inventory of '{name}' — generated {at}", { name: s.name||'', at: doc.generatedAt||'' });
  document.getElementById('healthNote').style.display = HEALTH_AVAILABLE ? '' : 'none';
  var rows='';
  effective.forEach(function(i){ var l=i.lastRun||{}; rows+=
    '<tr><td>'+esc(colLabel(col(i)))+'</td><td><strong>'+esc(i.name)+'</strong><div class="npp-mono vf-id">'+esc(i.id)+'</div></td>'+
    '<td>'+esc(i.category||'')+'</td><td>'+badge(l.result)+'</td><td class="npp-mono">'+rel(l.startedAt)+'</td>'+
    '<td>'+dur(l.durationSeconds)+'</td><td>'+esc(i.description||'')+'</td><td>'+actionsCell(i)+'</td></tr>'; });
  document.getElementById('rows').innerHTML=rows;
  if(window.NPPage) { window.NPPage.labelCells(document.getElementById('table')); }
  document.querySelectorAll('[data-run]').forEach(function(b){ b.addEventListener('click', function(){ runHealthItem(b.dataset.run); }); });
  document.querySelectorAll('[data-stop]').forEach(function(b){ b.addEventListener('click', function(){ stopHealthItem(b.dataset.stop); }); });
  document.querySelectorAll('[data-log]').forEach(function(b){ b.addEventListener('click', function(){ window.open('/api/admin/health/log/'+encodeURIComponent(b.dataset.log), '_blank'); }); });
}

// S5.3 lift: the ONLY network calls this page ever makes, all against ControlPanelHealthController,
// all SUPERUSER-gated server-side regardless of what this client-side code does. A 403/network
// error here is not an error state to report -- it means "not signed in as Super User" or "app not
// reachable", both of which this page already handles by falling back to its baked-in snapshot.
function refreshHealth(){
  return fetch('/api/admin/health/items', { credentials: 'same-origin', headers: { 'X-Super-User-Key': key() } })
    .then(function(r){ if(!r.ok) throw new Error('not available'); return r.json(); })
    .then(function(doc){
      HEALTH_AVAILABLE = true;
      HEALTH_ITEMS = {};
      (doc.items||[]).forEach(function(i){ HEALTH_ITEMS[i.id] = i; });
      render();
    })
    .catch(function(){ HEALTH_AVAILABLE = false; render(); });
}

function runHealthItem(id){
  fetch('/api/admin/health/run/'+encodeURIComponent(id), { method: 'POST', credentials: 'same-origin', headers: { 'X-Super-User-Key': key() } })
    .then(function(){ startPolling(); })
    .catch(function(){ });
}
function stopHealthItem(id){
  fetch('/api/admin/health/stop/'+encodeURIComponent(id), { method: 'POST', credentials: 'same-origin', headers: { 'X-Super-User-Key': key() } })
    .then(function(){ startPolling(); })
    .catch(function(){ });
}
function startPolling(){
  refreshHealth();
  if(HEALTH_POLL) return;
  var ticks = 0;
  HEALTH_POLL = setInterval(function(){
    ticks++;
    refreshHealth().then(function(){
      var stillRunning = Object.keys(HEALTH_ITEMS).some(function(k){ return HEALTH_ITEMS[k].lastRun && HEALTH_ITEMS[k].lastRun.result === 'running'; });
      if(!stillRunning || ticks > 300){ clearInterval(HEALTH_POLL); HEALTH_POLL = null; }
    });
  }, 2000);
}

document.title = NPDevI18n.t('verification.page.title', '{app} - Verification', { app: document.getElementById('appName').textContent });
render();
refreshHealth();
</script>
</body></html>
