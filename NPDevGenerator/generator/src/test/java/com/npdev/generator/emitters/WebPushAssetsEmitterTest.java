package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.NpdevSettings;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingScope;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.dsl.v1.settings.SettingTarget;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Web push generation: nothing unless the app turns it on; refused when it could never deliver; and, on, the runtime
 * switch, the browser script and worker, the manifest flag and the {@code /x/} screens' script.
 */
class WebPushAssetsEmitterTest {

    private static final String PROPERTIES = "src/main/resources/application-npdev-notify.properties";
    private static final String STATIC = "src/main/resources/static/";

    private static final String MODEL = """
            {
              "namespace": "push.demo", "dslVersion": "3.0.0", "version": "1.0",
              "concepts": [ { "name": "Req", "fields": [
                { "name": "id", "type": "uuid", "id": true, "required": true },
                { "name": "title", "type": "string" } ] } ],
              "experiences": [ { "name": "customer", "for": ["Customer"], "home": "reqs" } ],
              "screens": [ { "name": "reqs", "kind": "list", "concept": "Req", "columns": ["title"] } ]%s
            }
            """;

    private static final String NOTIFY = """
            , "capabilities": [ { "name": "Notify", "type": "NotifyCapability", "operations": ["send"],
                                  "adapter": "notify" } ]
            """;

    @TempDir
    Path out;

    private final TemplateEngine templates = new TemplateEngine("npdev-templates/");

    private static CompiledModel model(String extra) throws Exception {
        return new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper()
                .readTree(MODEL.formatted(extra))));
    }

    private static SettingResolver settings(Object... pairs) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            values.put((String) pairs[i], pairs[i + 1]);
        }
        return new SettingResolver(SettingStore.builder()
                .layer(SettingScope.APP, SettingTarget.APP_SELECTOR, values, "config.json defaults").build());
    }

    private static SettingResolver on(Object... more) {
        Object[] pairs = new Object[more.length + 2];
        pairs[0] = NpdevSettings.NOTIFY_WEBPUSH_ENABLED.id();
        pairs[1] = true;
        System.arraycopy(more, 0, pairs, 2, more.length);
        return settings(pairs);
    }

    private GeneratedSourceWriter writer() {
        return new GeneratedSourceWriter(out, new RegenerationPolicy());
    }

    @Test
    void offWritesNothingAndRemovesWhatAnEarlierGenerationWrote() throws Exception {
        new WebPushAssetsEmitter(templates, writer()).emit(model(NOTIFY), on(), false);
        assertTrue(Files.exists(out.resolve(PROPERTIES)));

        new WebPushAssetsEmitter(templates, writer()).emit(model(NOTIFY), settings(), true);

        assertFalse(Files.exists(out.resolve(PROPERTIES)));
        for (String asset : WebPushAssetsEmitter.ASSETS) {
            assertFalse(Files.exists(out.resolve(STATIC + asset)), asset);
        }
        assertDoesNotThrow(() -> WebPushAssetsEmitter.verify(model(""), settings()), "off needs nothing");
    }

    @Test
    void itIsRefusedWithoutANotifyBindingWithoutLoginsOrWithABadContact() throws Exception {
        CompiledModel bound = model(NOTIFY);
        CompiledModel unbound = model("");

        assertTrue(assertThrows(IllegalStateException.class, () -> WebPushAssetsEmitter.verify(unbound, on()))
                .getMessage().contains("notify"));
        assertTrue(assertThrows(IllegalStateException.class, () -> WebPushAssetsEmitter.verify(bound,
                on(NpdevSettings.AUTH_MODE.id(), "none"))).getMessage().contains("logins"));
        for (String bad : new String[] {"ftp://x", "mailto:nobody", "https://x y", "mailto:a@b.com\nx=y",
                "https://${secret}"}) {
            assertThrows(IllegalStateException.class, () -> WebPushAssetsEmitter.verify(bound,
                    on(NpdevSettings.NOTIFY_WEBPUSH_CONTACT.id(), bad)), bad);
        }
        assertDoesNotThrow(() -> WebPushAssetsEmitter.verify(bound, on()));
    }

    @Test
    void onWritesTheSwitchTheScriptAndTheWorker() throws Exception {
        new WebPushAssetsEmitter(templates, writer()).emit(model(NOTIFY),
                on(NpdevSettings.NOTIFY_WEBPUSH_CONTACT.id(), "owner@example.com"), false);

        String properties = Files.readString(out.resolve(PROPERTIES));
        assertTrue(properties.contains("npdev.notify.web-push.enabled=true\n"), properties);
        assertTrue(properties.contains("npdev.notify.web-push.contact=mailto:owner@example.com\n"), properties);
        for (String asset : WebPushAssetsEmitter.ASSETS) {
            assertEquals(templates.raw("webpush/" + asset), Files.readString(out.resolve(STATIC + asset)), asset);
        }
        assertTrue(Files.exists(out.resolve(PwaAssets.ICON_192_PATH)), "an app without the business UI needs the icon");
    }

    @Test
    void theShellManifestSaysSoOnlyWhenOn() throws Exception {
        for (boolean enabled : new boolean[] {false, true}) {
            new BusinessUiEmitter(templates, writer()).emit(model(NOTIFY), "ADMIN", enabled ? on() : settings());

            JsonNode collaboration = new ObjectMapper().readTree(out.resolve(
                    STATIC + "npdev-business-ui/generated-ui-manifest.json").toFile()).get("collaboration");
            assertEquals(enabled, collaboration.has("webPush"), collaboration.toString());
        }
    }

    @Test
    void theExperienceScreensLoadTheScriptAndItsTextsOnlyWhenOn() throws Exception {
        String original = templates.raw("experience/index.html");

        new ExperienceEmitter(templates, writer()).emit(model(NOTIFY), false);
        assertEquals(original, Files.readString(out.resolve(STATIC + "x/index.html")));
        assertFalse(Files.readString(out.resolve(STATIC + "x/strings.js")).contains("shell.push."));

        new ExperienceEmitter(templates, writer()).emit(model(NOTIFY), true);
        assertTrue(Files.readString(out.resolve(STATIC + "x/index.html"))
                .contains("<script src=\"/npdev-push.js\" defer></script>"));
        assertTrue(Files.readString(out.resolve(STATIC + "x/strings.js")).contains("shell.push.enable"));
    }

    @Test
    void theWorkerShowsOnlyTheTitleAndNeverLeavesTheApp() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node not on PATH");
        new WebPushAssetsEmitter(templates, writer()).emit(model(NOTIFY), on(), false);
        Path script = out.resolve("worker-check.js");
        Files.writeString(script, """
                const fs = require("fs"), vm = require("vm"), assert = require("assert");
                const handlers = {}, shown = [], opened = [];
                const self = {
                  location: { origin: "https://app.example", host: "app.example" },
                  addEventListener: (name, f) => { handlers[name] = f; },
                  skipWaiting: () => {},
                  registration: { showNotification: (t, o) => { shown.push([t, o]); return Promise.resolve(); } },
                  clients: { matchAll: () => Promise.resolve([]),
                             openWindow: (u) => { opened.push(u); return Promise.resolve(); } }
                };
                const context = vm.createContext({ self, URL, Promise });
                vm.runInContext(fs.readFileSync(process.argv[2], "utf8"), context);
                for (const bad of ["https://evil.example/", "//evil.example", "/\\\\evil.example",
                                   "javascript:alert(1)", "/a\\nb", "", null, 7]) {
                  assert.strictEqual(context.safeLink(bad, self.location.origin), "/", String(bad));
                }
                assert.strictEqual(context.safeLink("/orders/7?x=1#y", self.location.origin), "/orders/7?x=1#y");
                (async () => {
                  let wait;
                  const data = { id: "n1", title: "Hello", body: "private", link: "/orders/7" };
                  handlers.push({ data: { json: () => data }, waitUntil: (p) => { wait = p; } });
                  await wait;
                  assert.strictEqual(shown[0][0], "Hello");
                  assert.strictEqual(shown[0][1].body, undefined);
                  assert.strictEqual(shown[0][1].data.link, "/orders/7");
                  handlers.notificationclick({ waitUntil: (p) => { wait = p; },
                    notification: { close: () => {}, data: { link: "https://evil.example/" } } });
                  await wait;
                  assert.deepStrictEqual(opened, ["/"]);
                })().catch((e) => { console.error(e); process.exit(1); });
                """, StandardCharsets.UTF_8);

        Process worker = node(script.toString(), out.resolve(STATIC + "npdev-push-sw.js").toString());
        assertEquals(0, worker.exitValue());
        assertEquals(0, node("--check", out.resolve(STATIC + "npdev-push.js").toString()).exitValue());
    }

    private static boolean nodeOnPath() {
        try {
            Process process = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception notInstalled) {
            return false;
        }
    }

    private Process node(String... arguments) throws Exception {
        String[] command = new String[arguments.length + 1];
        command[0] = "node";
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        Process process = new ProcessBuilder(command).inheritIO().start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return process;
    }
}
