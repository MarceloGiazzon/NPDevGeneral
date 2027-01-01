/* NPDev business UI -- Home page, the calm first screen of a back office (N2).
 * Repo: NPDevGenerator/generator/src/main/resources/npdev-templates/static-assets/business-ui/views/home.js
 * App:  static/npdev-business-ui/views/home.js  (verbatim copy; NOT Mustache)
 *
 * Built only from what the browser already holds for THIS person -- no new endpoint, no new model keyword:
 *   - Your data: one tile per screen the person can open (the sidebar's own list, deriveNativeGroups), each with its
 *     record count: the totalElements of the list page boot already fetched for every visible concept. A concept
 *     that is hidden from the account (list permission, admin/platform concepts) is never a tile, so its count is
 *     never drawn; a row-scoped concept's count is the person's own rows (tile note "yours").
 *   - Needs your attention: open human tasks and how many are overdue (GET /api/tasks, only when the model declares
 *     human tasks, only while Home is shown), unread notifications (GET /api/notifications/unread-count, only when the
 *     model binds the notify capability; the line opens the top bar's bell) and screens whose list failed to load
 *     (with Try again). Nothing is guessed from status or date fields.
 *   - Recent: screens this account opened lately (NPDevShell.recentItems), dropped when the account cannot open
 *     them any more; and the records it opened (NPDevShell.recentRecords: concept, id and the label the detail showed,
 *     kept on this device per account and wiped at sign-out -- F10, owner decision 2026-12-09). A record whose concept
 *     the account can no longer list is dropped; opening one reads it again, so the server decides.
 *   - Your dashboard: the gadgets (kpi, donut, bar, line, table) the author already declares on the default guide page
 *     (experiences[admin].admin.pages[].gadgets), drawn in this column by NPDevShell.renderGadgetsInto while the right
 *     rail is switched off, so they are not shown twice. Server-fed numbers, nothing computed here.
 *
 * It runs inside a factory registered with NPDevViews.registerModule (registry.js); app.js calls
 * NPDevViews.module("home", host) once and uses the returned exports. buildHomeModel is PURE (plain data in, plain
 * data out) so it can be tested in node without a DOM; renderHomeSection paints the model with the platform's
 * existing classes (.concept-panel, .panel-header, .panel-widgets, .panel-widget, .widget-value) plus the few
 * .np-home-* rules in views.css.
 */
(function () {
  "use strict";
  NPDevViews.registerModule("home", function (host) {
    const {
      HOME_SECTION, deriveNativeGroups, fetchJson, findConcept, headers, loadPanel, openRecordById, panelSectionRef, refreshHome,
      sectionId, state
    } = host;

    var MAX_TILES = 8;
    var MAX_RECENTS = 5;
    var TASKS_PAGE = "/npdev-business-ui/collab/tasks.html";
    // "Show all N" is a per-visit choice: it survives re-renders while Home stays open, nothing is stored.
    var expanded = false;
    var tasks = { loaded: false, loading: false, count: 0, overdue: 0 };
    var notices = { loaded: false, loading: false, unread: 0 };
    // The dashboard's card host survives re-renders of Home (render() rebuilds the page often), so the gadgets' queries
    // run once per visit; showHome() calls resetDashboard() so each visit shows fresh numbers.
    var dashboardHost = null;

    // The same rule as app.js conceptAllows(): a concept is hidden only when /api/me/permissions positively said no.
    function allowsList(permissions, concept) {
      var known = permissions && permissions.concepts && permissions.concepts[concept.conceptName];
      return !known || known.list !== false;
    }

    // A count the person has filtered or saved-viewed, or the count of a ready list, is not "how many there are": the
    // tile shows a dash instead.
    function hasFilter(panel) {
      if (panel.filter || panel.activeViewToken || panel.readyList) { return true; }
      var filters = panel.columnFilters || {};
      return Object.keys(filters).some(function (key) { return filters[key] && filters[key].value; });
    }

    function tileState(concept, panelStates) {
      var panel = panelStates ? panelStates[concept.conceptName] : null;
      if (!panel) { return { state: "loading", count: null }; }
      if (panel.loadError) { return { state: "failed", count: null }; }
      if (panel.offlineEmpty || hasFilter(panel)) { return { state: "unknown", count: null }; }
      if (panel.countKnown) { return { state: "ready", count: Number(panel.totalElements) || 0 }; }
      return { state: "loading", count: null };
    }

    function hashOfHref(href) {
      var text = String(href || "");
      var at = text.indexOf("#");
      return at < 0 ? "" : text.slice(at).split("?")[0];
    }

    /* PURE. input = {
     *   title,                     the page title ("Home")
     *   groups,                    deriveNativeGroups().groups: [{ label, items: [{ label, hash, href? }] }] -- the screens
     *                              this account can open, in the sidebar's order
     *   conceptByHash,             { <section id>: manifest concept } for those screens that are persisted concepts
     *   permissions,               /api/me/permissions answer or null (unknown: never hide on a guess)
     *   panelStates,               { <conceptName>: { loading, loadError, offlineEmpty, countKnown, totalElements, ... } }
     *   tasks,                     { count, overdue } or null (not loaded / none declared)
     *   notifications,             { unread } or null (not loaded / the model binds no notify capability)
     *   recents,                   NPDevShell.recentItems(): [{ label, href }]
     *   recentRecords,             NPDevShell.recentRecords(): [{ concept, id, label }]
     *   conceptByName,             { <conceptName>: manifest concept } (to drop records of concepts the account cannot list)
     *   expanded                   show every tile instead of the first MAX_TILES
     * }
     * -> { title, total, tiles[], overflow, expanded, attention[], recents[], recentRecords[], emptyAll, firstTile }
     * Defence in depth: a screen whose concept is an admin/platform one, or whose list the permissions refuse, is
     * dropped here even if the caller listed it. */
    function buildHomeModel(input) {
      var conceptByHash = input.conceptByHash || {};
      var all = [];
      var seen = {};
      (input.groups || []).forEach(function (group) {
        (group.items || []).forEach(function (item) {
          if (!item || !item.hash || seen[item.hash]) { return; }
          var concept = conceptByHash[item.hash] || null;
          if (concept && (concept.admin || !allowsList(input.permissions, concept))) { return; }
          seen[item.hash] = true;
          var info = concept ? tileState(concept, input.panelStates) : { state: "none", count: null };
          all.push({
            key: item.hash,
            label: item.label,
            hash: item.hash,
            href: item.href || "#" + item.hash,
            group: group.label || "",
            kind: concept ? "concept" : "panel",
            conceptName: concept ? concept.conceptName : "",
            rowScoped: Boolean(concept && concept.rowScoped),
            state: info.state,
            count: info.count
          });
        });
      });

      var attention = [];
      var taskInfo = input.tasks;
      if (taskInfo && taskInfo.count > 0) {
        attention.push({ kind: "tasks", count: taskInfo.count, overdue: taskInfo.overdue || 0, href: TASKS_PAGE });
      }
      var noticeInfo = input.notifications;
      if (noticeInfo && noticeInfo.unread > 0) {
        attention.push({ kind: "notifications", count: noticeInfo.unread });
      }
      all.forEach(function (tile) {
        if (tile.state === "failed") {
          attention.push({ kind: "loadFailed", name: tile.label, conceptName: tile.conceptName, key: tile.key });
        }
      });

      var byKey = {};
      all.forEach(function (tile) {
        byKey["#" + tile.hash] = tile;
        if (tile.href && tile.href.charAt(0) !== "#") { byKey[tile.href] = tile; }
      });
      var recents = [];
      var recentSeen = {};
      (input.recents || []).forEach(function (recent) {
        if (recents.length >= MAX_RECENTS || !recent) { return; }
        var href = String(recent.href || "");
        var tile = byKey[hashOfHref(href) || href];
        if (!tile || recentSeen[tile.key]) { return; }
        recentSeen[tile.key] = true;
        recents.push({ label: tile.label, href: tile.href });
      });

      var recentRecords = [];
      var conceptByName = input.conceptByName || {};
      (input.recentRecords || []).forEach(function (entry) {
        if (recentRecords.length >= MAX_RECENTS || !entry || !entry.concept || !entry.id) { return; }
        var concept = conceptByName[entry.concept];
        if (!concept || concept.admin || !allowsList(input.permissions, concept)) { return; }
        recentRecords.push({
          key: entry.concept + ":" + entry.id,
          conceptName: entry.concept,
          conceptLabel: concept.displayName || entry.concept,
          id: String(entry.id),
          label: String(entry.label || entry.id)
        });
      });

      var conceptTiles = all.filter(function (tile) { return tile.kind === "concept"; });
      var isExpanded = Boolean(input.expanded);
      return {
        title: input.title,
        total: all.length,
        tiles: isExpanded ? all : all.slice(0, MAX_TILES),
        overflow: Math.max(0, all.length - MAX_TILES),
        expanded: isExpanded,
        attention: attention,
        recents: recents,
        recentRecords: recentRecords,
        emptyAll: conceptTiles.length > 0 && conceptTiles.every(function (tile) { return tile.state === "ready" && tile.count === 0; }),
        firstTile: all.length ? all[0] : null
      };
    }

    function collectInput(groups, withRecents) {
      var manifest = state.manifest || {};
      var conceptByHash = {};
      var conceptByName = {};
      (manifest.concepts || []).forEach(function (concept) {
        conceptByHash[sectionId(concept)] = concept;
        conceptByName[concept.conceptName] = concept;
      });
      // An aggregate's Workbench entry is the screen for its root concept: the tile counts that concept.
      (manifest.panels || []).forEach(function (panelMeta) {
        if (panelMeta.navEntry === true && panelMeta.workbenchUrl && panelMeta.concept) {
          var root = findConcept(panelMeta.concept);
          if (root) { conceptByHash[sectionId(panelSectionRef(panelMeta))] = root; }
        }
      });
      var recents = [];
      if (withRecents && window.NPDevShell && typeof window.NPDevShell.recentItems === "function") {
        try { recents = window.NPDevShell.recentItems() || []; } catch (ignored) { recents = []; }
      }
      var recentRecords = [];
      if (withRecents && window.NPDevShell && typeof window.NPDevShell.recentRecords === "function") {
        try { recentRecords = window.NPDevShell.recentRecords() || []; } catch (ignored) { recentRecords = []; }
      }
      return {
        title: NPDevI18n.t("app.nav.home", "Home"),
        groups: groups,
        conceptByHash: conceptByHash,
        permissions: state.permissions,
        panelStates: state.panels,
        tasks: tasks.loaded ? { count: tasks.count, overdue: tasks.overdue } : null,
        notifications: notices.loaded ? { unread: notices.unread } : null,
        recents: recents,
        recentRecords: recentRecords,
        conceptByName: conceptByName,
        expanded: expanded
      };
    }

    // app.js: the sidebar's "Home" entry, offered only when there are at least two screens to choose from (one screen
    // IS the landing) and the visitor is signed in. Returns null otherwise, which also keeps the landing unchanged.
    function homeEntry(groups) {
      if (!state.manifest || state.signIn) { return null; }
      var model = buildHomeModel(collectInput(groups, false));
      if (model.total < 2) { return null; }
      return { label: NPDevI18n.t("app.nav.home", "Home"), hash: sectionId(HOME_SECTION) };
    }

    // The default guide page and the gadgets Home draws from it: the number/chart/table ones (and a hand-made fragment).
    // "Recent items" is the Recent block above and "context info" describes the screen on show, so neither belongs here.
    function dashboardPage() {
      var manifest = state.manifest || {};
      var pages = Array.isArray(manifest.guidePages) ? manifest.guidePages : [];
      for (var i = 0; i < pages.length; i++) {
        if (pages[i].name === manifest.defaultGuidePage) { return pages[i]; }
      }
      return pages.length ? pages[0] : null;
    }

    function dashboardGadgets() {
      var page = dashboardPage();
      var gadgets = page && Array.isArray(page.gadgets) ? page.gadgets : [];
      return gadgets.filter(function (gadget) { return gadget && gadget.type !== "recent-items" && gadget.type !== "context-info"; });
    }

    function homeHasDashboard() {
      return Boolean(window.NPDevShell && window.NPDevShell.renderGadgetsInto) && dashboardGadgets().length > 0;
    }

    function resetDashboard() {
      dashboardHost = null;
      // REG-382: the shell now shares each gadget query's result for a few seconds; a new Home visit shows fresh numbers.
      if (window.NPDevShell && window.NPDevShell.invalidateGadgets) { window.NPDevShell.invalidateGadgets(); }
    }

    function renderDashboard() {
      var section = block("np-home-dashboard-title", NPDevI18n.t("views.home.dashboardTitle", "Your dashboard"), "np-home-dashboard");
      // Drawn only while Home is the screen on show: a hidden Home must not fire the gadgets' queries.
      if (state.activeConcept === HOME_SECTION) {
        if (!dashboardHost) {
          dashboardHost = element("div", "np-home-gadgets");
          window.NPDevShell.renderGadgetsInto(dashboardHost, dashboardGadgets(), dashboardPage().name);
        }
        section.appendChild(dashboardHost);
      }
      return section;
    }

    // F9 (N2 slice 3): the unread count the bell shows, read once per Home visit (best effort, like the bell itself).
    function loadHomeNotifications() {
      var collab = state.manifest && state.manifest.collaboration;
      if (!collab || !collab.notifications || notices.loading) { return; }
      notices.loading = true;
      fetchJson("/api/notifications/unread-count", { method: "GET", headers: headers() }).then(function (body) {
        notices.unread = body && typeof body.count === "number" ? body.count : 0;
      }).catch(function () {
        notices.unread = 0;
      }).then(function () {
        notices.loaded = true;
        notices.loading = false;
        refreshHome();
      });
    }

    // Opens the top bar's bell panel (collab/bell.js). The click must not reach the document listener that closes
    // the panel on an outside click, or the panel would open and close in the same click.
    function openBell(event) {
      var bell = document.querySelector(".npdev-shell-topbar .npdev-shell-bell");
      if (!bell) { return; }
      if (event) { event.stopPropagation(); event.preventDefault(); }
      var panel = document.querySelector(".npdev-shell-bell-panel");
      if (!panel || panel.hidden) { bell.click(); }
      bell.focus();
    }

    function loadHomeTasks() {
      loadHomeNotifications();
      var collab = state.manifest && state.manifest.collaboration;
      if (!collab || !collab.humanTasks || tasks.loading) { return; }
      tasks.loading = true;
      fetchJson("/api/tasks", { method: "GET", headers: headers() }).then(function (body) {
        var items = body && Array.isArray(body.items) ? body.items : [];
        tasks.count = body && typeof body.count === "number" ? body.count : items.length;
        tasks.overdue = items.filter(function (item) { return item && item.overdue; }).length;
        tasks.loaded = true;
      }).catch(function () {
        // Best effort, like the sidebar badge: a failing /api/tasks is a missing line, never an error.
        tasks.count = 0;
        tasks.overdue = 0;
        tasks.loaded = true;
      }).then(function () {
        tasks.loading = false;
        refreshHome();
      });
    }

    function element(tag, className, content) {
      var node = document.createElement(tag);
      if (className) { node.className = className; }
      if (content !== undefined && content !== null) { node.textContent = content; }
      return node;
    }

    // A tile's count in the person's region (12.500 in pt-BR); grouped from 10 000 up, like the grid.
    function countText(count) {
      return Number(count).toLocaleString(NPDevI18n.tag ? NPDevI18n.tag() : undefined, { useGrouping: Math.abs(count) >= 10000 });
    }

    function block(titleId, title, className) {
      var section = element("section", "np-home-block " + className);
      section.setAttribute("aria-labelledby", titleId);
      var heading = element("h3", "np-home-block-title", title);
      heading.id = titleId;
      section.appendChild(heading);
      return section;
    }

    function renderTile(tile) {
      var link = element("a", "panel-widget panel-widget-tile np-home-tile");
      link.href = tile.href;
      link.dataset.homeKey = "tile-" + tile.key;
      link.appendChild(element("span", "panel-widget-title", tile.label));
      if (tile.kind === "concept") {
        var value = element("span", "widget-value");
        if (tile.state === "ready") {
          value.textContent = countText(tile.count);
        } else {
          value.className += " is-muted";
          value.textContent = "—";
          if (tile.state === "loading") {
            link.setAttribute("aria-busy", "true");
            value.appendChild(element("span", "npdev-sr-only", NPDevI18n.t("app.state.loading", "Loading")));
          }
        }
        link.appendChild(value);
        if (tile.rowScoped) {
          link.appendChild(element("span", "np-home-tile-note", NPDevI18n.t("views.home.dataRowScoped", "yours")));
        }
      } else {
        var arrow = element("span", "widget-value is-muted", "→");
        arrow.setAttribute("aria-hidden", "true");
        link.appendChild(arrow);
      }
      return link;
    }

    function renderTiles(model, parent) {
      if (!model.expanded) {
        var grid = element("div", "panel-widgets");
        model.tiles.forEach(function (tile) { grid.appendChild(renderTile(tile)); });
        parent.appendChild(grid);
        return;
      }
      // Expanded: the sidebar's own groups, so a large app is not one endless list.
      var groups = [];
      model.tiles.forEach(function (tile) {
        var last = groups[groups.length - 1];
        if (!last || last.label !== tile.group) { last = { label: tile.group, tiles: [] }; groups.push(last); }
        last.tiles.push(tile);
      });
      groups.forEach(function (group) {
        if (groups.length > 1 && group.label) { parent.appendChild(element("h4", "np-home-group-title", group.label)); }
        var grid = element("div", "panel-widgets");
        group.tiles.forEach(function (tile) { grid.appendChild(renderTile(tile)); });
        parent.appendChild(grid);
      });
    }

    function renderAttention(model) {
      var section = block("np-home-attention-title", NPDevI18n.t("views.home.attentionTitle", "Needs your attention"), "np-home-attention");
      if (!model.attention.length) {
        section.appendChild(element("p", "np-home-calm", NPDevI18n.t("views.home.attentionNone", "Nothing needs your attention right now.")));
        return section;
      }
      var list = element("ul", "np-home-list");
      model.attention.forEach(function (item) {
        var row = element("li", "np-home-attention-item");
        if (item.kind === "tasks") {
          var link = element("a", "np-home-link", NPDevI18n.t("views.home.attentionTasks", "{count} task(s) waiting for you", { count: item.count }));
          link.href = item.href;
          link.dataset.homeKey = "tasks";
          row.appendChild(link);
          if (item.overdue > 0) {
            row.appendChild(element("span", "np-home-flag", NPDevI18n.t("views.home.attentionOverdue", "{count} overdue", { count: item.overdue })));
          }
        } else if (item.kind === "notifications") {
          var open = element("button", "np-home-link np-home-link-button",
            NPDevI18n.t("views.home.attentionNotifications", "{count} unread notification(s)", { count: item.count }));
          open.type = "button";
          open.dataset.homeKey = "notifications";
          open.addEventListener("click", openBell);
          row.appendChild(open);
        } else {
          row.appendChild(element("span", "np-home-attention-text", NPDevI18n.t("views.home.attentionLoadFailed", "{name} could not be loaded.", { name: item.name })));
          var retry = element("button", "np-home-retry", NPDevI18n.t("app.list.retry", "Try again"));
          retry.type = "button";
          retry.dataset.homeKey = "retry-" + item.key;
          retry.addEventListener("click", function () {
            var concept = findConcept(item.conceptName);
            if (concept) { loadPanel(concept); }
          });
          row.appendChild(retry);
        }
        list.appendChild(row);
      });
      section.appendChild(list);
      return section;
    }

    function renderData(model) {
      var section = block("np-home-data-title", NPDevI18n.t("views.home.dataTitle", "Your data"), "np-home-data");
      if (model.emptyAll && model.firstTile) {
        section.appendChild(element("p", "np-home-calm",
          NPDevI18n.t("views.home.dataEmpty", "There is no data yet. Start with {name}.", { name: model.firstTile.label })));
      }
      renderTiles(model, section);
      if (model.overflow > 0) {
        var toggle = element("button", "np-home-more", model.expanded
          ? NPDevI18n.t("views.home.dataShowFewer", "Show fewer")
          : NPDevI18n.t("views.home.dataShowAll", "Show all {count}", { count: model.total }));
        toggle.type = "button";
        toggle.dataset.homeKey = "more";
        toggle.setAttribute("aria-expanded", model.expanded ? "true" : "false");
        toggle.addEventListener("click", function () {
          expanded = !expanded;
          refreshHome();
        });
        section.appendChild(toggle);
      }
      return section;
    }

    function renderRecent(model) {
      var section = block("np-home-recent-title", NPDevI18n.t("views.home.recentTitle", "Recent"), "np-home-recent");
      if (!model.recents.length && !model.recentRecords.length) {
        section.appendChild(element("p", "np-home-calm", NPDevI18n.t("views.home.recentNone", "Nothing opened yet. Pick a screen from the menu.")));
        return section;
      }
      if (model.recents.length) {
        var list = element("ul", "np-home-list np-home-recent-list");
        model.recents.forEach(function (recent) {
          var row = element("li");
          var link = element("a", "np-home-link", recent.label);
          link.href = recent.href;
          row.appendChild(link);
          list.appendChild(row);
        });
        section.appendChild(list);
      }
      if (model.recentRecords.length) {
        section.appendChild(element("h4", "np-home-group-title", NPDevI18n.t("views.home.recentRecordsTitle", "Records you opened")));
        var records = element("ul", "np-home-list np-home-recent-records");
        model.recentRecords.forEach(function (entry) {
          var row = element("li");
          var open = element("button", "np-home-link np-home-link-button", entry.label);
          open.type = "button";
          open.dataset.homeKey = "record-" + entry.key;
          open.setAttribute("aria-label", NPDevI18n.t("views.home.recentRecordOpen", "Open {record} ({concept})",
            { record: entry.label, concept: entry.conceptLabel }));
          open.addEventListener("click", function () { openRecordById(entry.conceptName, entry.id); });
          row.appendChild(open);
          row.appendChild(element("span", "np-home-tile-note np-home-record-concept", entry.conceptLabel));
          records.appendChild(row);
        });
        section.appendChild(records);
      }
      return section;
    }

    // The <section> app.js render() appends next to the declared panels (display toggled by the active section);
    // null when Home is not offered (signed out, or fewer than two screens to choose from).
    function renderHomeSection() {
      if (!state.manifest || state.signIn) { return null; }
      var model = buildHomeModel(collectInput(deriveNativeGroups().groups, true));
      if (model.total < 2) { return null; }
      var section = element("section", "concept-panel np-home");
      section.id = sectionId(HOME_SECTION);
      var header = element("div", "panel-header");
      header.appendChild(element("h2", "", model.title));
      section.appendChild(header);
      var body = element("div", "panel-widgets-host np-home-body");
      body.appendChild(renderAttention(model));
      body.appendChild(renderData(model));
      body.appendChild(renderRecent(model));
      if (homeHasDashboard()) { body.appendChild(renderDashboard()); }
      section.appendChild(body);
      return section;
    }

    return {
      buildHomeModel: buildHomeModel, homeEntry: homeEntry, homeHasDashboard: homeHasDashboard, loadHomeTasks: loadHomeTasks,
      renderHomeSection: renderHomeSection, resetDashboard: resetDashboard
    };
  });
})();
