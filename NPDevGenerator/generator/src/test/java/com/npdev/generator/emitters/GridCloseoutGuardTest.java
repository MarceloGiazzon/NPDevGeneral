package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.generator.templates.TemplateEngine;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * UI close-out 2026-12-09, agent GRID: the record grid's last gaps. Source-level guards (the browser proof lives with the
 * evidence): the list tab names the layout on screen, the cards sit inside the panel, the toolbar uses the width it has, the
 * tabs line up with the Filter box, cards keep a sort control and the calendar is an agenda on a phone, and the select-all
 * bar can stick to the real scroller.
 */
class GridCloseoutGuardTest {

    private static final TemplateEngine TEMPLATES = new TemplateEngine("npdev-templates/");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static String css() {
        return TEMPLATES.render("business-ui-style.mustache", Map.of()).replace("\r\n", "\n");
    }

    private static String app() {
        return TEMPLATES.render("business-ui-app.mustache", Map.of()).replace("\r\n", "\n");
    }

    private static String raw(String path) {
        return TEMPLATES.raw(path).replace("\r\n", "\n");
    }

    private static JsonNode catalogue(String name) throws IOException {
        try (InputStream in = GridCloseoutGuardTest.class.getClassLoader().getResourceAsStream("npdev-i18n/" + name)) {
            assertTrue(in != null, "missing catalogue " + name);
            return JSON.readTree(in);
        }
    }

    @Test
    @DisplayName("grid: the first tab names the layout on screen (Cards while the list is cards), and follows the toggle")
    void firstTabNamesTheLayoutOnScreen() {
        String app = app();
        assertTrue(app.contains("function listTabLabel(section)"), "expected a label helper for the list tab");
        String helper = app.substring(app.indexOf("function listTabLabel(section)"), app.indexOf("function buildViewSwitcher("));
        assertTrue(helper.contains("section.classList.contains(\"as-cards\")")
                        && helper.contains("platformString(\"app.views.cards\", \"Cards\")")
                        && helper.contains("platformString(\"app.views.table\", \"Table\")"),
                "expected the tab to read Cards while the panel is cards and Table otherwise:\n" + helper);
        assertTrue(helper.contains("button[data-view=\\\"table\\\"]") && helper.contains("tab.textContent = listTabLabel(section)"),
                "expected the tab to be re-labelled in place (the toggle does not re-render the panel):\n" + helper);
        assertTrue(app.contains("function buildViewSwitcher(concept, section)")
                        && app.contains("name === \"table\" ? listTabLabel(section)")
                        && app.contains("buildViewSwitcher(concept, section)"),
                "expected the switcher to build the list tab from the layout");
        String apply = app.substring(app.indexOf("function applyGridLayout(section)"), app.indexOf("function watchNarrowGrid()"));
        assertTrue(apply.contains("syncListTab(section)"), "expected every layout change (toggle, breakpoint) to re-label the tab:\n" + apply);
    }

    @Test
    @DisplayName("grid: cards sit inside the panel with 16 px of inner spacing at every width, from ONE rule")
    void cardsHaveOneInnerSpacingAtEveryWidth() {
        String css = css();
        assertTrue(css.contains(":where(.concept-panel.as-cards) .records tbody {\n  box-sizing: border-box;\n  padding: 8px 16px 16px;\n}"),
                "expected the card list's inner spacing outside any media query, so a phone has it too");
        int wide = css.indexOf("@media (min-width: 769px) {\n  :where(.concept-panel.as-cards) .records tbody {");
        assertTrue(wide > 0, "expected the wide-screen card grid");
        String wideRule = css.substring(wide, css.indexOf("}", wide));
        assertFalse(wideRule.contains("padding"), "the wide rule must not carry its own padding (two sources would drift):\n" + wideRule);
        int actions = css.indexOf(":where(.concept-panel.as-cards) .records tbody td.row-actions {\n  flex-wrap: wrap;");
        assertTrue(actions > 0, "expected the card's action row rule");
        String actionRule = css.substring(actions, css.indexOf("}", actions));
        assertTrue(actionRule.contains("width: auto;") && actionRule.contains("text-align: left;") && actionRule.contains("white-space: normal;"),
                "from 769 px the table rule (width 1%, nowrap, right aligned) must not shrink the card's actions to 3 px:\n" + actionRule);
    }

    @Test
    @DisplayName("grid: the toolbar wraps and the Filter box uses the width it has; a column filter wraps by itself; tabs align with the Filter box")
    void filterRowsUseTheirWidthAndTheTabsAlign() {
        String css = css();
        assertTrue(css.contains(".filters {\n  flex-wrap: wrap;\n}"), "expected the toolbar to wrap instead of overflowing");
        assertTrue(css.contains("@media (min-width: 1101px) {\n  .filters input[type=\"search\"] {\n    flex: 1 1 360px;\n    width: auto;\n    max-width: 560px;\n  }"),
                "expected the Filter box to grow on a wide screen, up to a readable width");
        assertTrue(css.contains(".column-filter {\n  display: flex;\n  flex-wrap: wrap;"), "expected a column filter to wrap operator and value in a narrow cell");
        assertTrue(css.contains(".column-filter-value {\n  flex: 1 1 80px;"), "expected the value box to be as wide as its cell");
        assertFalse(css.contains("  .column-filter {\n    flex-direction: column;"),
                "a forced column in the tablet tier would turn the 80 px basis into a height");
        String views = raw("static-assets/business-ui/views/views.css");
        int tabs = views.indexOf(".view-switcher {\n  display: flex;\n  flex-wrap: wrap;\n  gap: 4px;\n  margin: 8px 0;");
        assertTrue(tabs >= 0, "expected the view switcher rule");
        assertTrue(views.substring(tabs, views.indexOf("}", tabs)).contains("padding: 0 16px;"),
                "expected the tabs to start where the Filter box starts (the panel's 16 px inner spacing), in the switcher's OWN rule");
    }

    @Test
    @DisplayName("grid: cards keep a sort (the headers are gone), shown only as cards, in the active list only, with a label and a direction button")
    void cardsKeepASortControl() throws IOException {
        String app = app();
        String css = css();
        int at = app.indexOf("function buildCardSort(concept, panel)");
        assertTrue(at > 0, "expected the card sort control");
        String fn = app.substring(at, app.indexOf("function buildColumnsToggle(", at));
        assertTrue(fn.contains("filter(function (field) { return field.sortable; })"), "expected only sortable columns to be offered:\n" + fn);
        assertTrue(fn.contains("panel.sort = select.value;") && fn.contains("panel.direction = \"asc\";") && fn.contains("loadPanel(concept);"),
                "expected the field choice to set the SAME panel sort the headers set and reload:\n" + fn);
        assertTrue(fn.contains("panel.direction = panel.direction === \"desc\" ? \"asc\" : \"desc\";"),
                "expected the direction button to reverse the sort:\n" + fn);
        // each control reloads on ITS OWN (a loadPanel anywhere in the function would satisfy a looser check)
        String change = fn.substring(fn.indexOf("select.addEventListener(\"change\""), fn.indexOf("const label = document.createElement(\"label\")"));
        assertTrue(change.contains("panel.page = 0;") && change.contains("loadPanel(concept);"), "the field choice must reload the first page:\n" + change);
        String reverse = fn.substring(fn.indexOf("const descending = panel.direction === \"desc\";"), fn.indexOf("direction.title ="));
        assertTrue(reverse.contains("panel.page = 0;") && reverse.contains("loadPanel(concept);"), "the direction button must reload the first page:\n" + reverse);
        assertTrue(fn.contains("label.htmlFor = select.id;") && fn.contains("platformString(\"app.sort.label\", \"Sort by\")"),
                "expected a real label for the select:\n" + fn);
        assertTrue(fn.contains("rememberPagerFocus(\"__card.sort\", concept)") && fn.contains("rememberPagerFocus(\"__card.sortDirection\", concept)"),
                "expected the focus to come back after the re-render:\n" + fn);
        assertTrue(fn.contains("platformString(\"app.sort.default\", \"Default order\")"), "expected the default-order option when the sorted column is not offered");
        // placed in the toolbar only for the list view (a board or a calendar draws neither a table nor cards)
        String toolbar = app.substring(app.indexOf("if (activeViewName(concept) === \"table\") {\n      filters.appendChild(buildLayoutToggle"));
        assertTrue(toolbar.startsWith("if (activeViewName(concept) === \"table\") {\n      filters.appendChild(buildLayoutToggle(concept, section));\n"
                        + "      const cardSort = buildCardSort(concept, panel);"),
                "expected the layout toggle and the sort to be offered for the list view only");
        assertTrue(css.contains(".card-sort {\n  display: none;") && css.contains(".concept-panel.as-cards .card-sort {\n  display: inline-flex;"),
                "expected the sort to show only while the panel is cards");
        for (String lang : new String[] {"en", "pt"}) {
            JsonNode app18n = catalogue("app." + lang + ".json");
            for (String id : new String[] {"app.sort.label", "app.sort.default", "app.sort.ascending", "app.sort.descending", "app.sort.reverseHint"}) {
                assertTrue(app18n.hasNonNull(id) && !app18n.get(id).asText().isBlank(), lang + " catalogue lacks " + id);
            }
        }
        assertEquals("Ordenar por", catalogue("app.pt.json").get("app.sort.label").asText());
        assertEquals("Sort by", catalogue("app.en.json").get("app.sort.label").asText());
    }

    @Test
    @DisplayName("grid: the calendar is an agenda on a phone (full titles, the weekday), is padded like the toolbar, and says when a month is empty")
    void calendarFitsAPhone() throws IOException {
        String views = raw("static-assets/business-ui/views/views.css");
        String js = raw("static-assets/business-ui/views/calendar.js");
        assertTrue(views.contains(".calendar-bar {\n  display: flex;\n  gap: 8px;\n  align-items: center;\n  margin: 8px 0;\n  padding: 0 16px;\n}"),
                "expected the calendar bar to be inset like the toolbar");
        int phone = views.indexOf("@media (max-width: 768px) {\n  /* GRID close-out (C5)");
        assertTrue(phone > 0, "expected the phone agenda block");
        String agenda = views.substring(phone);
        assertTrue(agenda.contains(".calendar-grid {\n    display: block;"), "expected the month to stop being seven columns on a phone");
        assertTrue(agenda.contains(".calendar-day:not(:has(.calendar-chip)) {\n    display: none;")
                        || agenda.contains(".calendar-day:not(:has(.calendar-chip)),")
                        || agenda.contains(".calendar-day:not(:has(.calendar-chip)) {"),
                "expected only the days that hold records to be listed");
        assertTrue(agenda.contains("white-space: normal;"), "expected the full title, not an ellipsis of three letters");
        assertTrue(agenda.contains(".calendar-day .calendar-wd {\n    display: block;"), "expected the weekday to show in the agenda");
        assertTrue(views.contains(".calendar-wd {\n  display: none;\n}"), "expected the weekday to stay hidden in the month grid");
        assertTrue(js.contains("dayName.className = \"calendar-wd\"") && js.contains("dayName.setAttribute(\"aria-hidden\", \"true\")"),
                "expected the weekday element (decorative: the date is already in the day number)");
        assertTrue(js.contains("NPDevI18n.t(\"views.calendar.empty\", \"No records in this month.\")") && js.contains("inMonth += items.length"),
                "expected an empty month to say so");
        assertTrue(views.contains(".calendar-other .calendar-num {\n  color: var(--np-text-muted);\n}") && !views.contains(".calendar-other {\n  opacity"),
                "the number of a neighbouring month's day is muted by colour; halving the opacity fails axe color-contrast");
        assertEquals("No records in this month.", catalogue("views.en.json").get("views.calendar.empty").asText());
        assertEquals("Nenhum registro neste mês.", catalogue("views.pt.json").get("views.calendar.empty").asText());
    }

    @Test
    @DisplayName("shell: the business UI's own scroll box is not an overflow ancestor inside the shell, so the select-all bar can stick")
    void workspaceDoesNotSwallowStickyInsideTheShell() {
        String shellCss = raw("shell.css.mustache");
        assertTrue(shellCss.contains(".npdev-shell-content > .workspace { overflow: visible; }"),
                "expected the workspace box not to be a (non-scrolling) overflow ancestor inside the shell content");
        String css = css();
        assertTrue(css.contains(".workspace {\n  flex: 1;\n  overflow-y: auto;"),
                "the standalone page (no shell) still scrolls the workspace itself");
        // the second half of "never stuck": in cards the sticky element was the select-all ROW, which cannot leave its 44 px thead
        int thead = css.indexOf(":where(.concept-panel.as-cards) .records thead {\n  display: block;");
        assertTrue(thead > 0, "expected the card list's thead rule");
        String theadRule = css.substring(thead, css.indexOf("}", thead));
        assertTrue(theadRule.contains("position: sticky;") && theadRule.contains("top: var(--np-bulk-bar-h, 0px);") && theadRule.contains("background:"),
                "the THEAD (a block spanning the whole list) is what sticks in cards:\n" + theadRule);
        int row = css.indexOf(":where(.concept-panel.as-cards) .records thead tr {\n  display: flex;");
        assertFalse(css.substring(row, css.indexOf("}", row)).contains("position: sticky"), "a sticky row inside the 44 px thead can never stick");
    }
}
