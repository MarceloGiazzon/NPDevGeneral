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

/**
 * Sign-in UX on the password pages: show-password toggle, Caps Lock hint, in-flight double-submit
 * guard, and (login only) the same-origin-relative {@code ?next=} return path.
 */
class PasswordPageUxTest {

    private static final String LOGIN = "src/main/resources/static/login.html";
    private static final String RESET = "src/main/resources/static/reset-password.html";
    private static final String CHANGE = "src/main/resources/static/change-password.html";

    private static Path out() throws Exception {
        Path out = Files.createTempDirectory("npdev-password-ux-out-");
        TemplateEngine engine = new TemplateEngine("npdev-templates/");
        GeneratedSourceWriter writer = new GeneratedSourceWriter(out, new RegenerationPolicy());
        new LoginPageEmitter(engine, writer).emit("Ux Demo", true);
        new ResetPasswordPageEmitter(engine, writer).emit("Ux Demo", true);
        new ChangePasswordPageEmitter(engine, writer).emit("Ux Demo", true);
        return out;
    }

    private static void assertCommonUx(String html, String page) {
        assertTrue(html.contains("enhancePasswordField") && html.contains("input[type=\"password\"]"),
                page + ": every password input is enhanced");
        assertTrue(html.contains("aria-controls") && html.contains("aria-pressed") && html.contains("pw-toggle"),
                page + ": show-password toggle is an accessible button");
        assertTrue(html.contains("input.type = reveal ? \"text\" : \"password\""), page + ": toggle flips the input type");
        assertTrue(html.contains("getModifierState(\"CapsLock\")") && html.contains("aria-live"),
                page + ": polite Caps Lock hint");
        assertTrue(html.contains("function setBusy") && html.contains("aria-busy"),
                page + ": in-flight guard sets aria-busy");
        assertTrue(html.contains("if (btn.disabled) { return; }") || html.contains("if (submitBtn.disabled) { return; }")
                        || html.contains("if (signinBtn.disabled) { return; }"),
                page + ": a second submit while busy is ignored");
        assertTrue(html.contains("setBusy(") && html.contains(", false)"), page + ": busy state is restored");
        assertFalse(html.contains("{{{") || html.contains("{{ "), page + ": no stray mustache in script");
    }

    /** A submit before the script binds its listener is a native GET with the typed values in the URL. */
    private static void assertNoEarlySubmit(String html, String page, String enableStatement) {
        Matcher button = Pattern.compile("<button[^>]*type=\"submit\"[^>]*>").matcher(html);
        int buttons = 0;
        while (button.find()) {
            buttons++;
            assertTrue(button.group().contains(" disabled "), page + ": served disabled: " + button.group());
        }
        assertTrue(buttons > 0, page + ": has a submit button");
        assertTrue(html.indexOf(enableStatement) > html.lastIndexOf("addEventListener(\"submit\""),
                page + ": enabled only after the last submit listener is bound");
    }

    @Test
    void loginPage() throws Exception {
        String html = Files.readString(out().resolve(LOGIN));
        assertCommonUx(html, "login");
        assertNoEarlySubmit(html, "login", "b.disabled = false;");
        assertTrue(html.contains("\"Signing in"));
        assertTrue(html.contains("autocomplete=\"current-password\""), "autocomplete is kept");
        assertTrue(html.contains("params.get(\"next\")") && html.contains("value.charAt(0) !== \"/\"")
                && html.contains("value.charAt(1) === \"/\""), "?next= only honours same-origin relative paths");
        assertTrue(html.contains("landing(res.body.token, returnUrl).then(function (to) { window.location.href = to; });"),
                "after sign-in the browser navigates to the landing target resolved from returnUrl");
    }

    @Test
    void resetPage() throws Exception {
        String html = Files.readString(out().resolve(RESET));
        assertCommonUx(html, "reset");
        assertNoEarlySubmit(html, "reset", "b.disabled = false;");
        assertTrue(html.contains("\"Saving"));
        assertTrue(html.contains("autocomplete=\"new-password\""));
    }

    @Test
    void changePage() throws Exception {
        String html = Files.readString(out().resolve(CHANGE));
        assertCommonUx(html, "change");
        assertNoEarlySubmit(html, "change", "submitBtn.disabled = !token;");
        assertTrue(html.contains("\"Saving"));
        assertTrue(html.contains("autocomplete=\"current-password\""));
    }
}
