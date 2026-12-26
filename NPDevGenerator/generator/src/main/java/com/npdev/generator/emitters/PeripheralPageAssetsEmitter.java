package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.templates.TemplateEngine;

import java.util.Map;

/**
 * LOTE 3 (beta 2026-12-08): the shared assets of every peripheral page -- info, model surface, model authoring, widget
 * catalogue, the build-time pages (control panel, verification, properties, app tree, agent prompter) and the operator
 * console. Emitted unconditionally (like {@link InfoPageEmitter}), because those pages exist with or without the
 * business UI:
 * <ul>
 *   <li>{@code np-page.css}: the page stylesheet, whose token block is copied from {@code shell.css.mustache}
 *       (between the {@code np-tokens:begin} and {@code np-tokens:end} comments), so the shell's {@code :root} stays the
 *       single declaration site of the {@code --np-*} tokens;</li>
 *   <li>{@code np-page.js}: language, theme and back-link behaviour (never calls the server);</li>
 *   <li>{@code npdev-i18n.js}: the catalogue runtime (the business UI writes the same bytes when it is on);</li>
 *   <li>{@code np-page-i18n.js}: {@code NPDevI18n.use(...)} with the peripheral pages' ids only, for the pages that are
 *       not rendered by the generator and so cannot carry an inline catalogue;</li>
 *   <li>{@code npdev-business-ui/privacy.js}: the "Anonymise personal data" screen, shared by the business UI and the
 *       Users page (which exists without the business UI). Under {@code npdev-business-ui/} because an author's
 *       {@code web/} files cannot be there.</li>
 * </ul>
 * Line endings are normalised to LF so the bytes are the same on Windows and on CI.
 */
public final class PeripheralPageAssetsEmitter extends AbstractEmitter {

    /** The catalogue prefixes of the peripheral pages (one fragment per page) plus the shared page chrome. */
    static final String[] PAGE_PREFIXES = {
            "pages.chrome.", "info.", "modelsurface.", "modelauthoring.", "widgetcatalog.", "controlpanel.",
            "verification.", "properties.", "apptree.", "agentprompter.", "operatorui."};

    static final String TOKENS_BEGIN = "/* np-tokens:begin";
    static final String TOKENS_END = "/* np-tokens:end */";
    private static final String TOKENS_SLOT = "/*@np-tokens*/";
    private static final String STATIC = "src/main/resources/static/";

    public PeripheralPageAssetsEmitter(TemplateEngine templates, GeneratedSourceWriter writer) {
        super(templates, writer);
    }

    public void emit(CompiledModel model) {
        writer.writeRelative(STATIC + "np-page.css", pageCss());
        writer.writeRelative(STATIC + "np-page.js", pageJs(templates));
        writer.writeRelative(STATIC + "npdev-i18n.js", templates.render("npdev-i18n.js.mustache", Map.of()));
        writer.writeRelative(STATIC + "np-page-i18n.js", catalogueScript(model));
        writer.writeRelative(STATIC + "npdev-business-ui/privacy.js", lf(templates.raw("static-assets/privacy/privacy.js")));
    }

    String pageCss() {
        return pageCss(templates);
    }

    /** np-page.css with the shell's token block in place (also inlined by pages that must work from file://). */
    static String pageCss(TemplateEngine templates) {
        String css = lf(templates.raw("static-assets/pages/np-page.css"));
        if (!css.contains(TOKENS_SLOT)) {
            throw new IllegalStateException("np-page.css lost its " + TOKENS_SLOT + " slot");
        }
        return css.replace(TOKENS_SLOT, tokenBlock(lf(templates.raw("shell.css.mustache"))));
    }

    /** The shell's token block, begin marker included, end marker included. */
    static String tokenBlock(String shellCss) {
        int begin = shellCss.indexOf(TOKENS_BEGIN);
        int end = shellCss.indexOf(TOKENS_END);
        if (begin < 0 || end < begin) {
            throw new IllegalStateException("shell.css.mustache lost its np-tokens:begin / np-tokens:end markers");
        }
        String block = shellCss.substring(begin, end + TOKENS_END.length());
        if (block.contains("{{")) {
            throw new IllegalStateException("the np-tokens block of shell.css.mustache must not hold a Mustache tag");
        }
        return block;
    }

    static String catalogueScript(CompiledModel model) {
        return "/* np-page-i18n.js -- the peripheral pages' catalogue (generated; see PeripheralPageAssetsEmitter). */\n"
                + "window.NPDevI18n && window.NPDevI18n.use(" + PageI18n.inlineJson(model, PAGE_PREFIXES) + ");\n";
    }

    /** np-page.js, LF. */
    static String pageJs(TemplateEngine templates) {
        return lf(templates.raw("static-assets/pages/np-page.js"));
    }

    /** The NPDevI18n runtime, LF. */
    static String i18nRuntime(TemplateEngine templates) {
        return lf(templates.render("npdev-i18n.js.mustache", Map.of()));
    }

    /** Text placed inside a script/style element cannot close it early. */
    static String inlineSafe(String text) {
        return text.replaceAll("(?i)</(script|style)", "<\\\\/$1");
    }

    private static String lf(String text) {
        return text.replace("\r\n", "\n");
    }
}
