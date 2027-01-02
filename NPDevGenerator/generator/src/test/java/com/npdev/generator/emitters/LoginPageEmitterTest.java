package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.NpdevSettings;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingScope;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.dsl.v1.settings.SettingTarget;
import com.npdev.dsl.v1.validation.SemanticValidator;
import com.npdev.dsl.v1.validation.ValidationResult;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SEC-11 (Session 3b): the jwt-mode login/signup screen -- emitted only for jwt-mode apps, carries
 * the Continue-with-Google surface (gated on the server's OAuth config probe), logs the user in
 * against the same /api/auth/login endpoint and storage keys the SPA shell reads, and maps the
 * OAuth callback's error codes to business language. Also pins the manifest default: a jwt-mode app
 * with no hand-authored login path now points the shell's unauthenticated redirect at this page.
 */
class LoginPageEmitterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String MODEL = """
            {
              "namespace": "login.demo",
              "dslVersion": "3.0.0",
              "version": "1.0",
              "concepts": [
                {
                  "name": "Widget",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string", "required": true }
                  ]
                }
              ]
            }
            """;

    @Test
    void loginPageCarriesTheMfaSecondStep(@TempDir Path tempDir) throws Exception {
        Path out = emitPage(tempDir, "Login Demo", true);
        String html = Files.readString(out.resolve("src/main/resources/static/login.html"));
        assertTrue(html.contains("/api/auth/login/mfa"), "second step posts to the MFA endpoint");
        assertTrue(html.contains("mfaRequired"), "the password response switches to the second step");
        assertTrue(html.contains("params.get(\"mfa\")"), "a provider sign-in lands here with ?mfa=<challenge>");
        assertTrue(html.contains("one-time-code") && html.contains("recoveryCode"),
                "code input plus a recovery-code alternative");
        assertTrue(html.contains("X-NPDev-Request"));
        assertTrue(html.contains("invalid_mfa_code") && html.contains("mfa_challenge_expired"));
    }

    @Test
    void loginPageOffersEmailSignupOnlyWhenTheServerReportsItOn(@TempDir Path tempDir) throws Exception {
        Path out = emitPage(tempDir, "Login Demo", true);
        String html = Files.readString(out.resolve("src/main/resources/static/login.html"));
        assertTrue(html.contains("/api/auth/signup"), "the signup form posts to the self-signup endpoint");
        assertTrue(html.contains("cfg.signupEnabled"), "the form is gated on the config probe, hidden by default");
        assertTrue(html.contains("id=\"signupForm\" class=\"hidden\""));
        assertTrue(html.contains("oauth_signup_disabled"));
        // With neither email signup nor a provider there is nothing to create an account with: no tab.
        assertTrue(html.contains("<div class=\"tabs hidden\""), "the Create account tab starts hidden");
        assertTrue(html.contains("signupAvailable && !mfaActive"), "and is shown only when an account can be created");
        assertTrue(html.contains("id=\"signupProviderNote\" class=\"note hidden\""), "no provider, no provider note");
    }

    /** SEC-APPS-8: the "provider becomes your account" note only shows where the server says a provider creates one. */
    @Test
    void loginPagePromisesAnAccountFromAProviderOnlyWhenTheServerCreatesOne(@TempDir Path tempDir) throws Exception {
        Path out = emitPage(tempDir, "Login Demo", true);
        String html = Files.readString(out.resolve("src/main/resources/static/login.html"));
        assertTrue(html.contains("cfg.oauthSignupEnabled"), "gated on what the server reports for providers");
    }

    /** SEC-APPS-5: the address the page returns to after sign-in comes from the URL, so it must stay on this site. */
    @Test
    void theReturnAddressStaysOnThisSite(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        Path out = emitPage(tempDir, "Login Demo", true);
        Path page = out.resolve("src/main/resources/static/login.html");
        Path script = out.resolve("safe-next.js");
        Files.writeString(script, """
                const html = require("fs").readFileSync(process.argv[2], "utf8");
                const start = html.indexOf("function safeNext(");
                let depth = 0, end = html.indexOf("{", start);
                for (; end < html.length; end++) {
                  if (html[end] === "{") depth++;
                  if (html[end] === "}" && --depth === 0) break;
                }
                const window = { location: { origin: "https://app.example.com" } };
                const safeNext = eval("(" + html.slice(start, end + 1) + ")");
                const asks = [
                  "/\\t/evil.example", "/\\n/evil.example", "/\\r/evil.example", "/ok\\u0000", "/ok\\u007f",
                  "//evil.example", "/\\\\evil.example", "https://evil.example", "javascript:alert(1)", "evil.example",
                  "/x/driver/", "/", "/search?q=a%20b#top"
                ];
                console.log(JSON.stringify(asks.map(ask => safeNext(ask))));
                """, StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(), page.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        JsonNode answers = MAPPER.readTree(output.substring(output.lastIndexOf('\n') + 1));
        for (int i = 0; i < 10; i++) {
            assertEquals("/", answers.get(i).asText(), "case " + i + " refused: " + output);
        }
        // The good cases: ordinary in-app addresses still work.
        assertEquals("/x/driver/", answers.get(10).asText(), output);
        assertEquals("/", answers.get(11).asText(), output);
        assertEquals("/search?q=a%20b#top", answers.get(12).asText(), output);
    }

    private static boolean nodeAvailable() {
        try {
            Process process = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception unavailable) {
            return false;
        }
    }

    @Test
    void jwtModeEmitsLoginPageWithOAuthSurface(@TempDir Path tempDir) throws Exception {
        Path out = emitPage(tempDir, "Login Demo", true);
        Path page = out.resolve("src/main/resources/static/login.html");
        assertTrue(Files.isRegularFile(page));
        String html = Files.readString(page);
        assertTrue(html.contains("Login Demo"), "the page must carry the app name");
        assertTrue(html.contains("\"Continue with {provider}\", { provider: p.label }"),
                "one button per server-reported provider, built from its label, not a hardcoded provider name");
        assertTrue(html.contains("google:") && html.contains("github:"),
                "both providers this platform ships an adapter for get an icon, regardless of which are configured");
        assertTrue(html.contains("/api/auth/oauth/config"), "the buttons must be gated on the server's config probe");
        assertTrue(html.contains("p.authorizePath") && html.contains("purpose=login"),
                "each button must start the authorize round trip against its own server-provided authorize path");
        assertTrue(html.contains("/api/auth/login"), "the password form must post to the platform login endpoint");
        assertTrue(html.contains("npdev.shell.token"), "a successful login must write the shell's own token key");
        assertTrue(html.contains("email_exists_requires_link"),
                "the settled collision policy must surface in business language on the page");
        assertTrue(html.contains("reset-password.html"), "the sign-in form must link to the forgot-password page");
        // FORM P5-T2: password and MFA sign-in both land through the experience probe; /x/<experience>/ only
        // when the caller has one and no explicit ?next= was given, otherwise the old destination.
        assertTrue(html.contains("/api/x/me") && html.contains("\"/x/\" + encodeURIComponent(me.experience.name)"),
                "a user with an experience lands in /x/<experience>/");
        assertTrue(html.contains("landing(res.body.token, returnUrl)") && html.contains("landing(res.body.token, safeNext("),
                "both the password and the MFA sign-in go through landing()");
        assertTrue(html.contains("if (target !== \"/\") { return Promise.resolve(target); }"),
                "an explicit ?next= always wins over the experience");
    }

    @Test
    void apiKeyModeEmitsNoLoginPage(@TempDir Path tempDir) throws Exception {
        Path out = emitPage(tempDir, "Login Demo", false);
        assertFalse(Files.exists(out.resolve("src/main/resources/static/login.html")),
                "apiKey apps sign in through the inline key field; no login screen is emitted");
    }

    @Test
    void blankAppNameFallsBackToPlatformName(@TempDir Path tempDir) throws Exception {
        Path out = emitPage(tempDir, "   ", true);
        assertTrue(Files.readString(out.resolve("src/main/resources/static/login.html")).contains("NPDev Generated App"));
    }

    @Test
    void jwtModeWithoutHandAuthoredLoginPathDefaultsToTheEmittedPage(@TempDir Path tempDir) throws Exception {
        Path out = emitBusinessUi(tempDir, jwtStore(null));
        JsonNode manifest = MAPPER.readTree(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json").toFile());
        assertEquals("jwt", manifest.path("auth").path("mode").asText());
        assertEquals("/login.html", manifest.path("auth").path("loginPath").asText(),
                "a jwt-mode app without a hand-authored login path must point the shell at the emitted page");
    }

    @Test
    void handAuthoredLoginPathIsKept(@TempDir Path tempDir) throws Exception {
        Path out = emitBusinessUi(tempDir, jwtStore("/custom-login"));
        JsonNode manifest = MAPPER.readTree(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json").toFile());
        assertEquals("/custom-login", manifest.path("auth").path("loginPath").asText());
    }

    // ---------------------------------------------------------------- helpers

    private static Path emitPage(Path tempDir, String appName, boolean jwtMode) throws Exception {
        Path out = Files.createTempDirectory("npdev-login-page-out-");
        new LoginPageEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(appName, jwtMode);
        return out;
    }

    private static Path emitBusinessUi(Path tempDir, SettingStore settings) throws Exception {
        Path modelPath = tempDir.resolve("model.json");
        Files.writeString(modelPath, MODEL);
        ModelAst ast = new JsonModelParser().parse(modelPath);
        ValidationResult validation = new SemanticValidator().validateWithWarnings(ast);
        assertTrue(validation.getErrors().isEmpty(), "expected no validation errors, got: " + validation.getErrors());
        CompiledModel compiled = new ModelCompiler().compile(ast);

        Path out = Files.createTempDirectory("npdev-login-manifest-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(compiled, "ADMIN", new SettingResolver(settings));
        return out;
    }

    private static SettingStore jwtStore(String loginPath) {
        SettingStore.Builder builder = SettingStore.builder()
                .layer(SettingScope.APP, SettingTarget.APP_SELECTOR,
                        Map.of(NpdevSettings.AUTH_MODE.id(), "jwt"), "test settings");
        if (loginPath != null) {
            builder.layer(SettingScope.APP, SettingTarget.APP_SELECTOR,
                    Map.of(NpdevSettings.AUTH_LOGIN_PATH.id(), loginPath), "test settings");
        }
        return builder.build();
    }
}