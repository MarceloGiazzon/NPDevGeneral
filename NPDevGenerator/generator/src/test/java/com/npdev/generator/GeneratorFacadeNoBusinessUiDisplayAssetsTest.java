package com.npdev.generator;

import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.NpdevSettings;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingScope;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.dsl.v1.settings.SettingTarget;
import com.npdev.generator.api.GeneratorFacade;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UI close-out 2026-12-09 (A11Y, LOTE 3 item O8): an app generated with {@code ui.generateBusinessUi=false} still ships the
 * peripheral pages (info, model surface, model authoring, widget catalogue, verification, properties, ...), and every one of
 * them loads {@code /npdev-display.js} (the display engine: theme, light/dark, accessibility options). The three files that
 * script needs - {@code npdev-display.js}, {@code npdev-theme.js} and {@code themes/index.json} - were written by the
 * ThemeEmitter INSIDE the business-UI switch, so a no-UI app answered a 404 for the script on every page (a console error
 * and a failed request in a real browser sweep, 48 of 60 visits). They are emitted whatever the switch says; the business UI
 * itself stays suppressed.
 */
class GeneratorFacadeNoBusinessUiDisplayAssetsTest {

    private static final String BUSINESS_UI_MARKER = "src/main/resources/static/npdev-business-ui/app.js";
    private static final String STATIC = "src/main/resources/static/";

    private static Path canonicalDemoModel() {
        return Path.of("..", "resources", "Models", "canonical-demo", "model.json").normalize();
    }

    private static Path generate(boolean businessUi) throws Exception {
        ModelAst ast = new JsonModelParser().parse(canonicalDemoModel());
        CompiledModel compiled = new ModelCompiler().compile(ast);
        Path out = Files.createTempDirectory("npdev-display-assets-" + businessUi + "-");
        Path migrations = Files.createTempDirectory("npdev-display-assets-mig-" + businessUi + "-");
        SettingStore store = SettingStore.builder()
                .layer(SettingScope.APP, SettingTarget.APP_SELECTOR,
                        Map.of(NpdevSettings.UI_GENERATE_BUSINESS_UI.id(), businessUi), "test")
                .build();
        new GeneratorFacade(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy()),
                new SettingResolver(store))
                .generate(compiled, out, migrations, canonicalDemoModel());
        return out;
    }

    @Test
    void anAppWithoutTheBusinessUiStillShipsTheDisplayEngineItsPagesLoad() throws Exception {
        Path out = generate(false);

        assertFalse(Files.exists(out.resolve(BUSINESS_UI_MARKER)), "the business UI itself stays suppressed");
        for (String file : new String[] {"npdev-display.js", "npdev-theme.js", "npdev-a11y.css", "themes/index.json"}) {
            assertTrue(Files.exists(out.resolve(STATIC + file)),
                    file + " must exist even with ui.generateBusinessUi=false: every peripheral page loads /npdev-display.js");
        }
        // the page that proves the dependency: the info page (always emitted) loads the display script
        String info = Files.readString(out.resolve(STATIC + "info.html"));
        assertTrue(info.contains("/npdev-display.js"), "info.html loads the display script, so the app has to serve it");
    }

    @Test
    void theBusinessUiAppStillShipsTheSameFiles() throws Exception {
        Path out = generate(true);

        assertTrue(Files.exists(out.resolve(BUSINESS_UI_MARKER)));
        for (String file : new String[] {"npdev-display.js", "npdev-theme.js", "npdev-a11y.css", "themes/index.json"}) {
            assertTrue(Files.exists(out.resolve(STATIC + file)), file);
        }
    }
}
