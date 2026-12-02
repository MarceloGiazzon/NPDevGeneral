/* NPDev model map: the loader of a PACKED standalone page. Emitted by ModelMapEmitter to static/npdev-model-map/packed-loader.js
 * (static, no Mustache tags). `npdev model-map bake` and the page's own "Share as page" (model-map.js standaloneHtml) inline it
 * in a standalone page, beside the packed payload; the app's own /model-map page never loads it.
 *
 * Why: 91% of a standalone page is the vendored ELK. The page keeps its scripts (all but npdev-i18n.js and strings.js, which this
 * loader needs for its message) as ONE deflate-raw + base64 text in <script type="text/plain" id="mmPacked">; decompressed it is
 * a JSON array [{"name": "elk.bundled.js", "text": "..."}, ...] in the order the page loads them. This script unpacks it with the
 * browser's DecompressionStream and appends each script to the page, in order, marked data-mm-transient so that "Share as page"
 * from a packed page strips them again and keeps only the packed payload (the page stays packed, nothing is packed twice).
 * Twin-pair rule model-map-packed-payload: bake (NPDevCli/npdev_model_map.py), Share (model-map.js) and this file agree on the
 * element id, the format name and the payload shape. Where DecompressionStream is missing the page says so (#fatal), in the
 * page's language.
 */
(function () {
  'use strict';
  const holder = document.getElementById('mmPacked');
  if (!holder) return;
  function say(text) {
    const f = document.getElementById('fatal');
    if (!f) return;
    f.textContent = text;
    f.style.display = 'flex';
  }
  async function unpack() {
    if (typeof DecompressionStream !== 'function') {
      say(NPDevI18n.t('modelmap.packed.noDecompression', 'This page keeps its scripts compressed and this browser cannot unpack them. Open it in a current Chrome, Edge, Firefox or Safari.'));
      return;
    }
    const raw = atob(holder.textContent.trim());
    const bytes = new Uint8Array(raw.length);
    for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
    const stream = new Blob([bytes]).stream().pipeThrough(new DecompressionStream('deflate-raw'));
    const scripts = JSON.parse(await new Response(stream).text());
    for (const s of scripts) {
      const el = document.createElement('script');
      el.setAttribute('data-mm-transient', '');
      el.setAttribute('data-mm-script', s.name);
      el.textContent = s.text;
      document.body.appendChild(el); // an inline script runs when it is appended, so the order of the array is the order of running
    }
  }
  unpack().catch(err => say(NPDevI18n.t('modelmap.packed.failed', 'This page could not unpack its scripts: {reason}', { reason: err && err.message ? err.message : String(err) })));
})();
