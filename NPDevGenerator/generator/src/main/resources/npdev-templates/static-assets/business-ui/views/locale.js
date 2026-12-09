/* NPDev business UI -- per-user language switch (UI-8). Copied verbatim (NOT Mustache) to
 * static/npdev-business-ui/views/locale.js.
 *
 * Shown only when the model declares labels in more than one language (manifest.locales, emitted by
 * BusinessUiEmitter.declaredLocales). The choice is kept in localStorage "npdev.ui.locale" and sent as
 * X-Tag-locale on every call (app.js headers(), shell.js authHeaders()); the SERVER resolves labels
 * (kernel LabelResolver: exact tag, language, default), so this file never interprets a label map.
 * Changing the language reloads the page, the simplest correct way to refetch every ui bundle and
 * re-run shell.js's shellString(). "Auto" clears the key, so Accept-Language decides.
 */
(function () {
  "use strict";
  var KEY = "npdev.ui.locale";

  function stored() {
    try { return localStorage.getItem(KEY) || ""; } catch (ignored) { return ""; }
  }

  // B8 (beta 2026-12-08): each language is offered in its own name ("English", "Português (Brasil)"), as the
  // browser's Intl data spells it; an old browser or an unknown tag falls back to the tag itself.
  function endonym(tag) {
    try {
      var name = new Intl.DisplayNames([tag], { type: "language" }).of(tag);
      return name ? name.charAt(0).toLocaleUpperCase(tag) + name.slice(1) : tag;
    } catch (ignored) { return tag; }
  }

  function shortTag(tag) {
    return String(tag || "").split("-")[0].toUpperCase();
  }

  function init(app) {
    var locales = (app && app.manifest && app.manifest.locales) || [];
    if (locales.length < 2) { return; }
    var select = document.createElement("select");
    select.className = "npdev-shell-locale";
    select.setAttribute("aria-label", NPDevI18n.t("views.locale.language", "Language"));
    select.title = NPDevI18n.t("views.locale.language", "Language");
    var auto = document.createElement("option");
    auto.value = "";
    auto.textContent = NPDevI18n.t("views.locale.auto", "Auto");
    select.appendChild(auto);
    locales.forEach(function (tag) {
      var option = document.createElement("option");
      option.value = tag;
      option.textContent = endonym(tag);
      option.lang = tag;
      option.setAttribute("translate", "no");
      select.appendChild(option);
    });
    select.value = stored();
    if (select.value !== stored()) { select.value = ""; }
    // A phone's top bar has no room for an endonym: below 480px (views.css) the wrapper shows a globe and the short
    // code of the language in use, with the native select laid invisibly over it (same keyboard and screen reader).
    var wrap = document.createElement("span");
    wrap.className = "npdev-shell-locale-wrap";
    var short = document.createElement("span");
    short.className = "npdev-shell-locale-short";
    short.setAttribute("aria-hidden", "true");
    short.textContent = shortTag(select.value || (NPDevI18n.language ? NPDevI18n.language() : ""));
    wrap.appendChild(short);
    wrap.appendChild(select);
    select.addEventListener("change", function () {
      try {
        if (select.value) { localStorage.setItem(KEY, select.value); } else { localStorage.removeItem(KEY); }
      } catch (ignored) { /* private mode: the choice just will not persist */ }
      location.reload();
    });
    // The shell may paint its top bar after globals are initialised (async session adoption), so wait
    // for it rather than silently dropping the switch.
    // T8: a signed-in visitor has ONE account menu in the bar, and Language is an entry of it (the shell moves the
    // switch there, or takes it from the bar when the menu is built later). Signed out (the sign-in card) there is no
    // menu, so the switch stays in the bar.
    function attach() {
      if (window.NPDevShell && window.NPDevShell.placeLocaleSwitch && window.NPDevShell.placeLocaleSwitch(wrap)) { return true; }
      var topbar = document.querySelector(".npdev-shell-topbar");
      if (topbar) { topbar.appendChild(wrap); return true; }
      return false;
    }
    if (!attach() && window.MutationObserver) {
      var observer = new MutationObserver(function () { if (attach()) { observer.disconnect(); } });
      observer.observe(document.body, { childList: true });
      setTimeout(function () { observer.disconnect(); }, 15000);
    }
  }

  window.NPDevViews.registerGlobal("locale", { init: init, _endonym: endonym });
})();
