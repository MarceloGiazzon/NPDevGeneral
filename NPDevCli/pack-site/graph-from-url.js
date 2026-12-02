/* The public pack pages' viewer (REG-370, npdev_pack_site.py): the two hooks model-map.js and version-diff.js look for.
 *
 *   window.NPDevGraphSource    -> the model graph to draw      (?graph=<path>)
 *   window.NPDevCompareSource  -> the version to compare with  (?compare=<path>[&compareName=<text>])
 *
 * Loaded BEFORE model-map.js and only by viewer.html of a published site; a generated app's /model-map page never has this
 * file, so it keeps reading its graph from its own API. A path is resolved against this page and must stay on this page's
 * own origin: the graph is data from the same site, never from an address someone put in a link. Error texts are
 * technical tokens (a path and a status), the page's own catalogue words them (modelmap.fatal.other).
 */
(function () {
  'use strict';
  var params = new URLSearchParams(location.search);

  function sameSite(raw) {
    var url = new URL(raw, location.href);
    if (location.origin === 'null' || url.origin !== location.origin) throw new Error(String(raw).slice(0, 80) + ' (not on this site)');
    return url.href;
  }

  async function load(raw) {
    var res = await fetch(sameSite(raw), { credentials: 'omit' });
    if (!res.ok) throw new Error(String(raw).slice(0, 80) + ' (' + res.status + ')');
    return res.json();
  }

  window.NPDevGraphSource = async function () {
    var path = params.get('graph');
    if (!path) throw new Error('?graph= is missing');
    return load(path);
  };

  if (params.get('compare')) {
    window.NPDevCompareSource = async function () {
      var path = params.get('compare');
      return { graph: await load(path), name: (params.get('compareName') || path).slice(0, 80), otherIsNewer: params.get('compareNewer') === '1' };
    };
  }
})();
