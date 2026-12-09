/* np-page.js -- the shared behaviour of every peripheral page (LOTE 3, beta 2026-12-08). ES5, no hard dependency:
   - NPDevI18n (npdev-i18n.js + a catalogue handed over by np-page-i18n.js or an inline NPDevI18n.use) translates the
     static markup (data-i18n / data-i18n-attrs) and sets <html lang>; without it the page keeps its English markup.
   - NPDevDisplay (npdev-display.js, emitted with the business UI) applies the app's theme, mode and the visitor's
     Display choices; without it the page follows the operating system (np-page.css).
   - The back-to-app link (a[data-np-back]) points at the site root, which every app redirects to its own UI; opened from
     file:// (starter.html) there is no app to go back to, so the link is removed.
   - NPPage.labelCells(table) copies each header text into data-label so a .npp-table--stack table reads as cards
     on a narrow screen. Pages call it after they render their rows.
   The page never calls the server from here. */
(function () {
  "use strict";
  if (window.NPPage) { return; }

  function t(id, fallback, vars) {
    return window.NPDevI18n ? window.NPDevI18n.t(id, fallback, vars) : fallback;
  }

  function labelCells(table) {
    if (!table || !table.querySelectorAll) { return; }
    var heads = table.querySelectorAll("thead th");
    var labels = [];
    for (var i = 0; i < heads.length; i++) { labels.push(heads[i].textContent.trim()); }
    var rows = table.querySelectorAll("tbody tr");
    for (var r = 0; r < rows.length; r++) {
      var cells = rows[r].children;
      for (var c = 0; c < cells.length && c < labels.length; c++) {
        if (labels[c]) { cells[c].setAttribute("data-label", labels[c]); }
      }
    }
  }

  function fixBackLinks() {
    if (window.location.protocol !== "file:") { return; }
    var links = document.querySelectorAll("a[data-np-back]");
    for (var i = 0; i < links.length; i++) { links[i].parentNode.removeChild(links[i]); }
  }

  function ready() {
    if (window.NPDevI18n) { window.NPDevI18n.apply(document); }
    fixBackLinks();
  }

  window.NPPage = { t: t, labelCells: labelCells };
  if (window.NPDevDisplay && window.location.protocol !== "file:") {
    try { window.NPDevDisplay.boot(); } catch (ignored) { /* the OS scheme still applies */ }
  }
  if (document.readyState === "loading") { document.addEventListener("DOMContentLoaded", ready); } else { ready(); }
})();
