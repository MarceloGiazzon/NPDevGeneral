package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LOTE 2 group 1 (beta 2026-12-08): B1 sign-in card, A8 status host, B8 Appearance + endonyms + Display menu on by
 * default, B12 one read-failure state. Guards the emitted files, so a template edit cannot silently undo them.
 */
public class BusinessUiSignInAndReadFailureTest {

    private static Path out;

    @BeforeAll
    static void emit() throws Exception {
        Path modelPath = Files.createTempFile("npdev-signin-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "signin.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Widget",
                      "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true },
                                  { "name": "name", "type": "string" } ] }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        out = Files.createTempDirectory("npdev-signin-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
    }

    private static String read(String relative) throws Exception {
        return Files.readString(out.resolve("src/main/resources/static/" + relative));
    }

    @Test
    void apiKeyLivesOnlyOnTheSignInCardAndTheStatusStripIsGone() throws Exception {
        String app = read("npdev-business-ui/app.js");
        String css = read("npdev-business-ui/style.css");
        assertTrue(app.contains("function buildSignInCard()"));
        assertTrue(app.contains("el.apiKey.id = \"apiKey\""), "routines fill #apiKey: the id must stay");
        assertTrue(app.contains("state.signIn = { reason: !hadKey ? \"missing\" : (jwt ? \"expired\" : \"invalid\") }"));
        assertTrue(app.contains("document.body.classList.add(\"npdev-signin-required\")"));
        assertFalse(app.contains("buildAuthBar"), "the permanent API Key strip is gone");
        assertFalse(app.contains("dev/smoke:"), "no guessed key placeholder");
        assertFalse(css.contains(".business-ui-authbar") || css.contains(".api-key-field"));
        assertTrue(css.contains(".signin-card"));
    }

    @Test
    void statusHostShowsOnlyErrorsAndAnnouncesTheRest() throws Exception {
        String app = read("npdev-business-ui/app.js");
        assertTrue(app.contains("el.status.setAttribute(\"role\", \"alert\")"));
        assertTrue(app.contains("el.statusLive.setAttribute(\"aria-live\", \"polite\")"));
        assertTrue(app.contains("el.app.appendChild(el.statusLive)"));
        assertFalse(app.contains("statusIsLoadChatter"));
    }

    @Test
    void readFailuresShareOneStateAndAdminPanelsDoNotRetryForever() throws Exception {
        String shell = read("shell.js");
        assertTrue(shell.contains("function renderReadFailure(container, context)"));
        assertTrue(shell.contains("renderReadFailure: renderReadFailure,"), "exported on NPDevShell");
        assertTrue(shell.contains("failure.status = res.status;"), "shell fetchJson errors carry the HTTP status");
        assertFalse(shell.contains("shell.gadgets.error"), "gadgets no longer print the raw \"path -> HTTP n\"");
        String admin = read("npdev-business-ui/views/admin-panels.js");
        assertTrue(admin.contains("!state.store.loaded && !state.store.loading && !state.store.attempted"),
                "a failing store read must not re-fire on every render");
        assertTrue(admin.contains("!state.boxView.loaded && !state.boxView.loading && !state.boxView.attempted"));
        String declared = read("npdev-business-ui/views/declared-panels.js");
        assertTrue(declared.contains("renderReadFailure(body, entry.loadError"));
        String app = read("npdev-business-ui/app.js");
        assertTrue(app.contains("npIcon(panel.loadError ? \"alert\" : \"inbox\")"));
    }

    @Test
    void displayMenuIsOnByDefaultAndOffersAppearance() throws Exception {
        String manifest = read("npdev-business-ui/generated-ui-manifest.json");
        assertTrue(Pattern.compile("\"a11yMenu\"\\s*:\\s*true").matcher(manifest).find(), "ui.a11y.menu defaults to true");
        String shell = read("shell.js");
        assertTrue(shell.contains("mode = storedAppearance() || mode;"), "the person's Appearance wins the cascade");
        assertTrue(shell.contains("applyThemeMode(theme.mode || \"system\")"), "Auto removes a chosen mode");
    }

    @Test
    void emittedScriptsParseAndLanguagesAreOfferedInTheirOwnNames() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        for (String file : new String[] {"shell.js", "npdev-business-ui/app.js", "npdev-business-ui/views/locale.js",
                "npdev-business-ui/views/admin-panels.js", "npdev-business-ui/views/declared-panels.js"}) {
            Process check = new ProcessBuilder("node", "--check", out.resolve("src/main/resources/static/" + file).toString())
                    .redirectErrorStream(true).start();
            String output = new String(check.getInputStream().readAllBytes());
            assertTrue(check.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, check.exitValue(), file + ": " + output);
        }
        String script = "global.window = global; global.NPDevI18n = { t: function (id, en) { return en; } };"
                + "var impl; global.NPDevViews = { registerGlobal: function (n, i) { impl = i; } };"
                + "require(process.argv[1]);"
                + "console.log(impl._endonym('en') + '|' + impl._endonym('not a tag!'));";
        Process run = new ProcessBuilder("node", "-e", script,
                out.resolve("src/main/resources/static/npdev-business-ui/views/locale.js").toString())
                .redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes()).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS));
        assertEquals("English|not a tag!", output, "endonym from Intl, tag as fallback");
    }

    private static boolean nodeAvailable() {
        try {
            Process p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
