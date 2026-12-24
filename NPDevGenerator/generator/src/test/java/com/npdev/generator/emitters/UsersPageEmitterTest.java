package com.npdev.generator.emitters;

import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The tenant administrator's Users screen ({@code static/users.html}, backed by {@code /api/app-users}). */
class UsersPageEmitterTest {

    private static final String PAGE = "src/main/resources/static/users.html";
    private static final Pattern STYLE = Pattern.compile("<style>(.*?)</style>", Pattern.DOTALL);

    @Test
    void jwtModeEmitsTheUsersPageWithItsAppNameAndBothLanguages() throws Exception {
        String html = Files.readString(emit("Users Demo", true).resolve(PAGE));

        assertTrue(html.contains("Users Demo"), "the page carries the app name");
        assertTrue(html.contains("/api/app-users"), "it talks to the tenant administrator's API");
        assertTrue(html.contains("\"users.page.heading\":\"Users\""), "English texts are inline");
        assertTrue(html.contains("\"users.page.heading\":\"Usuários\""), "and Portuguese ones");
        assertFalse(html.contains("{{"), "no placeholder is left behind");
    }

    @Test
    void apiKeyModeEmitsNothing() throws Exception {
        assertFalse(Files.exists(emit("Users Demo", false).resolve(PAGE)),
                "an app without sign-in has no accounts to manage");
    }

    @Test
    void everyRequestSendsTheCrossSiteProofAndNoUserDataIsParsedAsHtml() throws Exception {
        String html = Files.readString(emit("Users Demo", true).resolve(PAGE));

        assertTrue(html.contains("\"X-NPDev-Request\": \"1\""), "the server refuses cookie calls without it");
        assertFalse(html.contains("innerHTML") || html.contains("insertAdjacentHTML") || html.contains("document.write"),
                "names and e-mails are data: they are only ever set as text");
    }

    @Test
    void takesItsLookFromTheSharedStylesheetLikeTheOtherAccountPages() throws Exception {
        String html = Files.readString(emit("Users Demo", true).resolve(PAGE));

        assertTrue(html.contains("<link rel=\"stylesheet\" href=\"/np-page.css\">"));
        assertTrue(html.indexOf("/np-page.css") < html.indexOf("/theme.css"), "the app theme is read last");
        assertTrue(html.contains("<body class=\"npa\" data-app-name="));
        Matcher style = STYLE.matcher(html);
        assertTrue(style.find());
        assertFalse(Pattern.compile("#[0-9a-fA-F]{3,8}\\b|rgba?\\(|system-ui").matcher(style.group(1)).find(),
                "no colour or font of its own");
    }

    private static Path emit(String appName, boolean jwtMode) throws Exception {
        Path out = Files.createTempDirectory("npdev-users-page-out-");
        new UsersPageEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(appName, jwtMode, null);
        return out;
    }
}
