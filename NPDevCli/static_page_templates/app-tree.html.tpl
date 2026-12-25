<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>__APP__ - definition tree</title><!-- i18n-ignore: the script below sets the translated title -->
<link rel="stylesheet" href="/np-page.css">
<link rel="stylesheet" href="/theme.css" onerror="this.remove()">
<script src="/npdev-i18n.js"></script>
<script>window.NPDevI18n = window.NPDevI18n || { use: function () {}, apply: function () {}, language: function () { return 'en'; }, t: function (id, text, vars) { return String(text).replace(/\{(\w+)\}/g, function (m, n) { return vars && vars[n] != null ? vars[n] : m; }); } };</script>
<script src="/np-page-i18n.js"></script>
<script src="/npdev-display.js"></script>
<script src="/np-page.js"></script>
<style>
 /* The page's own names are aliases of the shared --np-* tokens, so the app theme, the visitor's Display choices and the
    operating system decide the colours; there is no theme switch of its own. */
 body.npp{
   --bg:var(--np-bg);--bg2:var(--np-bg);--panel:var(--np-surface);--panel-2:var(--np-bg);--border:var(--np-border);--border-2:var(--np-border-strong);
   --text:var(--np-text);--muted:var(--np-text-muted);--fold:var(--np-text);--key:var(--np-accent);--accent:var(--np-accent);
   --accent-soft:color-mix(in srgb,var(--np-accent) 14%,transparent);
   --str:var(--np-positive);--num:var(--np-warning);--bool:var(--np-chart-4);--null:var(--np-text-muted);
   --code-bg:var(--np-bg);--code-fg:var(--np-text);--gutter:var(--np-text-muted);
   --tk-c:var(--np-text-muted);--tk-s:var(--np-positive);--tk-k:var(--np-accent);--tk-n:var(--np-warning);--tk-t:var(--np-negative);
   --shadow:var(--np-elev-lg);
 }
 .mono{font-family:var(--np-font-mono)}
 .npp-topbar.at-top{position:sticky;top:0;z-index:10;flex-wrap:wrap;padding-top:var(--np-space-2);padding-bottom:var(--np-space-2)}
 .brand{display:flex;align-items:center;gap:11px;min-width:0}
 .logo{width:30px;height:30px;border-radius:9px;flex:none;display:grid;place-items:center;font-weight:800;
   color:var(--np-on-accent);background:var(--np-accent)}
 .brand .txt{min-width:0}
 .brand .name{font-size:15px;font-weight:700;letter-spacing:.2px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
 .brand .sub{font-size:11.5px;color:var(--muted)}
 .spacer{flex:1}
 .search{position:relative;display:flex;align-items:center;flex:1 1 220px;max-width:360px}
 .search svg{position:absolute;left:10px;width:15px;height:15px;color:var(--muted);pointer-events:none}
 #search{padding-left:31px}
 .at-main{padding-bottom:80px}
 .err{color:var(--np-negative);padding:16px 20px}
 ul.tree,ul.children{list-style:none;margin:0;padding:0}
 ul.children{margin-left:9px;padding-left:11px;border-left:1px solid var(--border)}
 ul.tree>li>.row{margin-top:6px}
 li{margin:1px 0}
 .row{display:flex;align-items:baseline;gap:7px;padding:3px 8px;border-radius:8px;transition:background .12s}
 .row.folder{cursor:pointer}
 .row.folder:hover{background:var(--accent-soft)}
 .row.leaf:hover{background:color-mix(in srgb,var(--muted) 9%,transparent)}
 .caret{display:inline-block;width:.85em;flex:none;color:var(--accent);user-select:none;
   transition:transform .12s;transform:rotate(90deg)}
 .caret.closed{transform:rotate(0deg)}
 .bullet{display:inline-block;width:.85em;flex:none;color:var(--muted);text-align:center;font-size:9px;transform:translateY(-1px)}
 .key{color:var(--key)}
 .row.folder>.key{color:var(--fold);font-weight:650}
 .val{word-break:break-word;white-space:pre-wrap}
 .val.str{color:var(--str)}.val.num{color:var(--num)}.val.bool{color:var(--bool)}.val.null{color:var(--null);font-style:italic}
 .count{color:var(--muted);font-size:11.5px}
 .pill{font-size:10px;font-weight:600;letter-spacing:.3px;text-transform:uppercase;color:var(--muted);
   border:1px solid var(--border-2);border-radius:999px;padding:1px 8px;margin-left:2px}
 .pill.list{color:var(--accent);border-color:color-mix(in srgb,var(--accent) 45%,transparent)}
 ul.children.collapsed{display:none}
 /* code viewer */
 .code-card{margin:6px 0 8px 6px;border:1px solid var(--border);border-radius:11px;overflow:hidden;
   background:var(--code-bg);box-shadow:var(--shadow)}
 .code-card.collapsed{display:none}
 .code-head{display:flex;align-items:center;gap:9px;padding:7px 11px;background:var(--panel);
   border-bottom:1px solid var(--border)}
 .code-head .fname{font-size:12.5px;font-weight:600;color:var(--fold)}
 .code-head .lang{font-size:10px;font-weight:700;text-transform:uppercase;letter-spacing:.4px;color:var(--np-on-accent);
   background:var(--np-accent);border-radius:6px;padding:1px 7px}
 .code-head .lines{font-size:11px;color:var(--muted)}
 .code-head .copy{margin-left:auto;font-size:11.5px;padding:4px 10px;border-radius:7px;border:1px solid var(--border-2);
   background:var(--panel-2);color:var(--text);cursor:pointer;transition:background .12s}
 .code-head .copy:hover{background:var(--accent-soft);border-color:var(--accent)}
 .code-head .copy.done{color:var(--str);border-color:var(--str)}
 pre.code{margin:0;padding:12px 0;overflow:auto;max-height:520px;color:var(--code-fg);
   font-family:var(--np-font-mono);font-size:12.5px;line-height:1.6;
   counter-reset:ln;white-space:pre;tab-size:2}
 pre.code .cl{display:block;padding:0 14px 0 0}
 pre.code .cl::before{counter-increment:ln;content:counter(ln);display:inline-block;width:3em;margin-right:14px;
   padding-right:6px;color:var(--gutter);text-align:right;user-select:none;
   border-right:1px solid var(--border)}
 pre.code .cl:hover{background:color-mix(in srgb,var(--accent) 8%,transparent)}
 .tk-c{color:var(--tk-c);font-style:italic}.tk-s{color:var(--tk-s)}.tk-k{color:var(--tk-k)}
 .tk-n{color:var(--tk-n)}.tk-t{color:var(--tk-t)}
 mark{background:var(--accent);color:var(--np-on-accent);border-radius:3px;padding:0 1px}
 li.hide{display:none}
 ::-webkit-scrollbar{width:11px;height:11px}
 ::-webkit-scrollbar-thumb{background:var(--border-2);border-radius:8px;border:3px solid transparent;background-clip:padding-box}
 ::-webkit-scrollbar-thumb:hover{background:var(--muted);background-clip:padding-box}
 @media (max-width:600px){ .code-head{flex-wrap:wrap} .search{max-width:none} }

/* ---- Super-user-key gate (O7 / REG-375): the server gives the source files only to the Super user ---- */
#gate{position:fixed;top:72px;left:50%;transform:translateX(-50%);z-index:60;width:min(480px,92vw);margin:0}
#gate h2{margin:0 0 var(--np-space-2);font-size:15px}
#gate p{margin:0 0 var(--np-space-2)}
#gate .gate-note{font-size:12px;color:var(--np-text-muted)}
#gate form{flex-wrap:nowrap}
#gate input{flex:1 1 auto;min-width:0}
</style></head><body class="npp">
<header class="npp-topbar at-top">
  <a class="npp-back" data-np-back href="/" data-i18n="pages.chrome.backToApp">Back to app</a>
  <div class="brand">
    <div class="logo" id="logo">A</div>
    <div class="txt">
      <div class="name" id="appLabel">__APP__</div>
      <div class="sub" id="meta" data-i18n="apptree.header.meta">definition tree · read-only</div>
    </div>
  </div>
  <span class="spacer"></span>
  <label class="search">
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="11" cy="11" r="7"/><path d="M21 21l-4.3-4.3"/></svg>
    <input type="search" id="search" data-i18n-attrs="placeholder=apptree.toolbar.filterPlaceholder" placeholder="Filter name, value, key…" autocomplete="off">
  </label>
  <button class="npp-btn npp-btn--sm" id="expandAll" data-i18n="apptree.toolbar.expandAll">Expand all</button>
  <button class="npp-btn npp-btn--sm" id="collapseAll" data-i18n="apptree.toolbar.collapseAll">Collapse all</button>
  <button class="npp-btn npp-btn--sm npp-btn--primary" id="exportAll" data-i18n-attrs="title=apptree.toolbar.exportTitle" title="Download the whole definition as a ZIP" data-i18n="apptree.toolbar.exportAll">Export all</button>
  <button class="npp-btn npp-btn--sm" id="reload" data-i18n-attrs="title=apptree.toolbar.reload" title="Reload">⟳</button>
</header>
<section class="npp-card" id="gate" role="dialog" aria-labelledby="gateTitle" hidden>
  <h2 id="gateTitle">Super user key needed</h2>
  <p id="gateMsg"></p>
  <form id="gateForm" class="npp-row" autocomplete="off">
    <input type="password" id="gateKey" aria-label="Super user key" placeholder="paste this app's super user key" autocomplete="off">
    <button type="submit" class="npp-btn npp-btn--primary">Unlock</button>
  </form>
  <p class="gate-note">This page shows the app's source files, so the server gives them only to the Super user. It is the key the Control Panel asks for (on a first start it is in <code>secrets/SUPER_USER_KEY.txt</code>). It is kept in this browser, in the same place the Control Panel keeps it.</p>
</section>
<main class="npp-main npp-main--wide at-main"><ul class="tree" id="tree"></ul></main>
<script>
document.title = NPDevI18n.t('apptree.page.title', '{app} - definition tree', { app: document.getElementById('appLabel').textContent });
const treeEl = document.getElementById('tree');
const CODE_KEYS = new Set(['expr','condition','code','source','sql','query','template','script','body','content','value','purpose','description']);
const KEYWORDS = {
  java:'abstract assert boolean break byte case catch char class const continue default do double else enum extends final finally float for goto if implements import instanceof int interface long native new package private protected public return short static strictfp super switch synchronized this throw throws transient try void volatile while var record true false null'.split(' '),
  js:'async await break case catch class const continue debugger default delete do else export extends finally for from function if import in instanceof let new of return static super switch this throw try typeof var void while yield true false null undefined'.split(' '),
  css:[], html:[], txt:[]
};
KEYWORDS.ts=KEYWORDS.js; KEYWORDS.kt=KEYWORDS.java; KEYWORDS.htm=KEYWORDS.html;

function isPlainObject(v){ return v && typeof v === 'object' && !Array.isArray(v); }
function looksLikeCode(key, v){
  if (typeof v !== 'string') return false;
  if (v.indexOf('\n') >= 0) return true;
  if (v.length > 140) return true;
  return CODE_KEYS.has(key) && v.length > 40;
}
function langOf(label){
  const m = /\.([a-z0-9]+)\s*$/i.exec(label || '');
  const ext = m ? m[1].toLowerCase() : 'txt';
  return KEYWORDS[ext] ? ext : (ext === 'json' ? 'js' : 'txt');
}
// Prefer a meaningful label for an array item.
function itemLabel(v){
  if (!isPlainObject(v)) return null;
  for (const k of ['name','label','title','id','operation','event','route','path','capability','type','as','field']){
    if (typeof v[k] === 'string' && v[k]) return v[k];
  }
  return null;
}
function scalarClass(v){
  if (v === null) return 'null';
  if (typeof v === 'number') return 'num';
  if (typeof v === 'boolean') return 'bool';
  return 'str';
}
function scalarText(v){ return v === null ? 'null' : (typeof v === 'string' ? v : String(v)); }
function el(tag, cls, txt){ const e=document.createElement(tag); if(cls)e.className=cls; if(txt!=null)e.textContent=txt; return e; }
function esc(s){ return s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;'); }

// Line-scoped syntax tinting over already-escaped text (safe: no cross-line spans).
// Named groups avoid empty-alternative pitfalls; comments are language-aware.
function highlight(line, lang){
  const e = esc(line);
  const parts = [];
  const comm = [];
  if (lang==='java'||lang==='js'||lang==='ts'||lang==='kt') comm.push('\\/\\/[^\n]*');
  if (lang==='java'||lang==='js'||lang==='ts'||lang==='kt'||lang==='css') comm.push('\\/\\*[\\s\\S]*?\\*\\/');
  if (lang==='html'||lang==='htm') comm.push('&lt;!--[\\s\\S]*?--&gt;');
  if (comm.length) parts.push('(?<c>' + comm.join('|') + ')');
  parts.push('(?<s>"(?:[^"\\\\]|\\\\.)*"|\'(?:[^\'\\\\]|\\\\.)*\'|`(?:[^`\\\\]|\\\\.)*`)');
  const kw = (KEYWORDS[lang] || []).join('|');
  if (kw) parts.push('(?<k>\\b(?:' + kw + ')\\b)');
  parts.push('(?<n>\\b\\d[\\d._]*)');
  if (lang==='html'||lang==='htm') parts.push('(?<t>&lt;\\/?[a-zA-Z][\\w-]*)');
  try {
    const re = new RegExp(parts.join('|'), 'g');
    return e.replace(re, (...a) => { const g = a[a.length - 1];
      if (g.c) return '<span class="tk-c">' + g.c + '</span>';
      if (g.s) return '<span class="tk-s">' + g.s + '</span>';
      if (g.k) return '<span class="tk-k">' + g.k + '</span>';
      if (g.n) return '<span class="tk-n">' + g.n + '</span>';
      if (g.t) return '<span class="tk-t">' + g.t + '</span>';
      return a[0]; });
  } catch(_){ return e; }
}

function makeCodeNode(labelText, content){
  const li = el('li');
  const lines = content.split('\n');
  const lang = langOf(labelText);
  const fname = labelText.split(' / ').pop();

  const row = el('div','row folder');
  const caret = el('span','caret closed','▸');
  const key = el('span','key', labelText);
  const pill = el('span','pill', lang);
  row.append(caret, key, pill);

  const card = el('div','code-card collapsed');
  const head = el('div','code-head');
  head.append(el('span','fname mono', fname), el('span','lang', lang), el('span','lines', lines.length + ' lines'));
  const copy = el('button','copy','Copy');
  copy.onclick = (ev) => { ev.stopPropagation();
    navigator.clipboard.writeText(content).then(()=>{ copy.textContent='Copied ✓'; copy.classList.add('done');
      setTimeout(()=>{ copy.textContent='Copy'; copy.classList.remove('done'); },1400); }); };
  head.appendChild(copy);
  const pre = el('pre','code mono');
  card.append(head, pre);

  let built = false;
  const build = () => { if (built) return; built = true;
    const frag = document.createDocumentFragment();
    for (const ln of lines){ const d=el('div','cl'); d.innerHTML = highlight(ln === '' ? ' ' : ln, lang); frag.appendChild(d); }
    pre.appendChild(frag);
  };
  row.onclick = () => { const collapsed = card.classList.toggle('collapsed');
    caret.classList.toggle('closed', collapsed); caret.textContent = collapsed ? '▸' : '▾';
    if (!collapsed) build(); };
  li._expand = () => { if (card.classList.contains('collapsed')){ card.classList.remove('collapsed');
    caret.classList.remove('closed'); caret.textContent='▾'; build(); } };
  li.append(row, card);
  li._searchText = (labelText + ' ' + content).toLowerCase();
  return li;
}

// Build an <li> for any (key,value). Objects/arrays -> collapsible folders.
function nodeFor(keyText, value, depth){
  if (typeof value === 'string' && looksLikeCode(keyText, value)) return makeCodeNode(keyText, value);

  if (value === null || typeof value !== 'object'){
    const li = el('li');
    const row = el('div','row leaf');
    row.append(el('span','bullet','●'), el('span','key', keyText + ':'));
    row.appendChild(el('span','val ' + scalarClass(value), scalarText(value)));
    li.appendChild(row);
    li._searchText = (keyText + ' ' + scalarText(value)).toLowerCase();
    return li;
  }

  const isArr = Array.isArray(value);
  const entries = isArr
    ? value.map((v,i) => [ itemLabel(v) || ('[' + i + ']'), v ])
    : Object.keys(value).map(k => [k, value[k]]);

  const li = el('li');
  const row = el('div','row folder');
  const caret = el('span','caret');
  const key = el('span','key', keyText);
  const count = el('span','count', entries.length);
  row.append(caret, key, count);
  if (isArr) row.appendChild(el('span','pill list','list'));

  const childUl = el('ul','children');
  const open = depth < 1;
  caret.textContent = open ? '▾' : '▸';
  caret.classList.toggle('closed', !open);
  if (!open) childUl.classList.add('collapsed');
  entries.forEach(([k,v]) => childUl.appendChild(nodeFor(k, v, depth + 1)));
  row.onclick = () => { const c = childUl.classList.toggle('collapsed');
    caret.classList.toggle('closed', c); caret.textContent = c ? '▸' : '▾'; };
  li._expand = () => { childUl.classList.remove('collapsed'); caret.classList.remove('closed'); caret.textContent='▾'; };
  li.append(row, childUl);
  li._searchText = keyText.toLowerCase();
  return li;
}

function setAll(collapsed){
  document.querySelectorAll('ul.children').forEach(ul => ul.classList.toggle('collapsed', collapsed));
  if (collapsed) document.querySelectorAll('.code-card').forEach(c => c.classList.add('collapsed'));
  document.querySelectorAll('.row.folder .caret').forEach(c => { c.classList.toggle('closed', collapsed); c.textContent = collapsed ? '▸' : '▾'; });
}
document.getElementById('expandAll').onclick  = () => setAll(false);
document.getElementById('collapseAll').onclick = () => setAll(true);
document.getElementById('reload').onclick = () => window.location.reload();

// ---- access: the server gives app-tree*.json and app-files.json only to the Super user (O7 / REG-375) ----
const KEY_STORE = 'npdev.controlpanel.key'; // the Control Panel and the Verification page keep the key here too
const gateEl = document.getElementById('gate');
function savedKey(){ try { return localStorage.getItem(KEY_STORE) || ''; } catch (_) { return ''; } }
function fetchSource(url, key){
  const k = key || savedKey();
  return fetch(url, { cache: 'no-store', headers: k ? { 'X-Super-User-Key': k } : {} });
}
function refused(r){ return r.status === 401 || r.status === 403; }
function showGate(msg){
  document.getElementById('gateMsg').textContent = msg;
  gateEl.hidden = false;
  document.getElementById('gateKey').focus();
}
document.getElementById('gateForm').addEventListener('submit', ev => {
  ev.preventDefault();
  const k = document.getElementById('gateKey').value.trim();
  if (k) loadTree(k);
});
let treeRendered = false;

// ---- Export all: fetch the raw project files and build a ZIP in-browser (no libraries) ----
const CRC_T = (() => { const t = new Uint32Array(256);
  for (let n=0;n<256;n++){ let c=n; for (let k=0;k<8;k++) c = c&1 ? 0xEDB88320 ^ (c>>>1) : c>>>1; t[n]=c>>>0; } return t; })();
function crc32(u8){ let c=0xFFFFFFFF; for (let i=0;i<u8.length;i++) c = CRC_T[(c ^ u8[i]) & 0xFF] ^ (c>>>8); return (c ^ 0xFFFFFFFF) >>> 0; }
function zipStore(entries){ // entries: [{path, data:Uint8Array}]  -> Blob (stored, no compression)
  const enc = new TextEncoder(); const chunks = []; let off = 0; const central = [];
  const u16 = v => { const b=new Uint8Array(2); b[0]=v&255; b[1]=(v>>8)&255; return b; };
  const u32 = v => { const b=new Uint8Array(4); b[0]=v&255; b[1]=(v>>8)&255; b[2]=(v>>16)&255; b[3]=(v>>>24)&255; return b; };
  const push = u8 => { chunks.push(u8); off += u8.length; };
  for (const e of entries){
    const name = enc.encode(e.path), data = e.data, crc = crc32(data), lho = off;
    push(u32(0x04034b50)); push(u16(20)); push(u16(0x0800)); push(u16(0)); push(u16(0)); push(u16(0x21));
    push(u32(crc)); push(u32(data.length)); push(u32(data.length)); push(u16(name.length)); push(u16(0));
    push(name); push(data);
    central.push({ name, crc, size: data.length, lho });
  }
  const cdStart = off;
  for (const c of central){
    push(u32(0x02014b50)); push(u16(20)); push(u16(20)); push(u16(0x0800)); push(u16(0)); push(u16(0)); push(u16(0x21));
    push(u32(c.crc)); push(u32(c.size)); push(u32(c.size)); push(u16(c.name.length)); push(u16(0)); push(u16(0));
    push(u16(0)); push(u16(0)); push(u32(0)); push(u32(c.lho)); push(c.name);
  }
  const cdSize = off - cdStart;
  push(u32(0x06054b50)); push(u16(0)); push(u16(0)); push(u16(central.length)); push(u16(central.length));
  push(u32(cdSize)); push(u32(cdStart)); push(u16(0));
  return new Blob(chunks, { type: 'application/zip' });
}
const exportBtn = document.getElementById('exportAll');
exportBtn.onclick = async () => {
  const label = exportBtn.textContent; exportBtn.disabled = true; exportBtn.textContent = 'Preparing…';
  try {
    const r = await fetchSource('app-files.json');
    if (refused(r)) { showGate('Exporting needs the Super user key.'); throw new Error('HTTP ' + r.status); }
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const doc = await r.json();
    const enc = new TextEncoder();
    const root = (doc.root || doc.appId || 'app').replace(/[\/\\]+$/,'');
    const entries = (doc.files || []).map(f => ({ path: root + '/' + f.path, data: enc.encode(f.content ?? '') }));
    if (!entries.length) throw new Error('no files to export');
    const blob = zipStore(entries);
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a'); a.href = url; a.download = root + '-definition.zip';
    document.body.appendChild(a); a.click(); a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 4000);
    exportBtn.textContent = '✓ ' + entries.length + ' files';
    setTimeout(() => { exportBtn.textContent = label; }, 1800);
  } catch (e) {
    exportBtn.textContent = 'Export failed';
    console.error('Export all failed:', e);
    setTimeout(() => { exportBtn.textContent = label; }, 2200);
  } finally { exportBtn.disabled = false; }
};


// Filter: a node is visible if it or any descendant matches; matches auto-expand.
const searchEl = document.getElementById('search');
function matchLi(li, q){
  const selfMatch = (li._searchText || '').includes(q);
  let childMatch = false;
  li.querySelectorAll(':scope > ul.children > li').forEach(k => { if (matchLi(k, q)) childMatch = true; });
  const visible = !q || selfMatch || childMatch;
  li.classList.toggle('hide', !visible);
  if (q && childMatch && li._expand) li._expand();
  return visible;
}
let t;
searchEl.oninput = () => {
  clearTimeout(t);
  t = setTimeout(() => {
    const q = searchEl.value.trim().toLowerCase();
    treeEl.querySelectorAll(':scope > li').forEach(li => matchLi(li, q));
  }, 160);
};

function renderTree(data){
  const app = data.appId || 'App';
  document.getElementById('appLabel').textContent = app;
  document.getElementById('logo').textContent = (app[0] || 'A').toUpperCase();
  document.getElementById('meta').textContent =
    'definition tree · read-only · generated ' + (data.generatedAt || '').replace('T',' ').slice(0,19);
  const sections = data.sections || {};
  Object.keys(sections).forEach(k => treeEl.appendChild(nodeFor(k, sections[k], 0)));
}
async function loadTree(key){
  try {
    const r = await fetchSource('app-tree.json', key);
    if (refused(r)) {
      showGate(key ? 'That key was not accepted. Check it and try again.' : 'Paste the Super user key to open this page.');
      return;
    }
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const data = await r.json();
    if (key) { try { localStorage.setItem(KEY_STORE, key); } catch (_) { /* private mode: works for this visit */ } }
    gateEl.hidden = true;
    if (!treeRendered) { treeRendered = true; renderTree(data); }
  } catch (e) {
    const p = el('p','err','Could not load app-tree.json: ' + e.message +
      ' — run New-AppTreePage.ps1 first, and open this page over http:// (not file://).');
    treeEl.replaceWith(p);
  }
}
loadTree();
</script>
</body></html>
