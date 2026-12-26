package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.settings.NpdevSettings;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingTarget;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.templates.TemplateEngine;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Web push ({@code notify.webPush.enabled}): the runtime switch ({@code application-npdev-notify.properties}), the
 * browser script that the shell and the {@code /x/} screens load, and its own service worker. That worker only shows
 * notices: it is registered under {@code /npdev-push/}, so it never takes control of a page and the offline shell
 * worker ({@code npdev-sw.js}) is untouched.
 *
 * <p>Off (the default) writes nothing and removes what an earlier generation wrote, so the app is byte-identical.</p>
 */
public final class WebPushAssetsEmitter extends AbstractEmitter {

    static final String PROPERTIES = "src/main/resources/application-npdev-notify.properties";
    static final String STATIC = "src/main/resources/static/";
    /** Served file, and its source under {@code npdev-templates/webpush/}. */
    static final List<String> ASSETS = List.of("npdev-push.js", "npdev-push.css", "npdev-push-sw.js");

    private static final Pattern CONTACT = Pattern.compile("mailto:[^@]+@[^@]+|https://.+");

    public WebPushAssetsEmitter(TemplateEngine templates, GeneratedSourceWriter writer) {
        super(templates, writer);
    }

    public static boolean enabled(SettingResolver resolver) {
        return resolver != null && resolver.value(NpdevSettings.NOTIFY_WEBPUSH_ENABLED, SettingTarget.app());
    }

    /**
     * Refuses, before anything is written, an application that asks for web push and could never deliver one.
     */
    public static void verify(CompiledModel model, SettingResolver resolver) {
        if (!enabled(resolver)) {
            return;
        }
        if (!BusinessUiEmitter.bindsNotifyCapability(model)) {
            throw new IllegalStateException("notify.webPush.enabled needs a \"notify\" binding: web push sends what "
                    + "the in-app notifications receive. Add {\"capability\":\"notify\"} to the model's bindings, or "
                    + "turn web push off.");
        }
        if ("none".equalsIgnoreCase(resolver.value(NpdevSettings.AUTH_MODE, SettingTarget.app()).trim())) {
            throw new IllegalStateException("notify.webPush.enabled needs logins: a device has to belong to a "
                    + "signed-in person. Set auth.mode to jwt or apiKey, or turn web push off.");
        }
        contact(resolver);
    }

    /** The configured contact as a {@code mailto:} or {@code https://} address, or "" when there is none. */
    static String contact(SettingResolver resolver) {
        String value = resolver.value(NpdevSettings.NOTIFY_WEBPUSH_CONTACT, SettingTarget.app()).trim();
        if (value.isEmpty()) {
            return "";
        }
        if (value.indexOf(':') < 0 && value.indexOf('@') > 0) {
            value = "mailto:" + value;
        }
        boolean plain = value.chars().allMatch(c -> c > 0x20 && c < 0x7f && c != '\\') && !value.contains("${");
        if (!plain || !CONTACT.matcher(value).matches()) {
            // The value is not echoed: it is somebody's address.
            throw new IllegalStateException("notify.webPush.contact must be mailto:<address> or https://<page>");
        }
        return value;
    }

    public void emit(CompiledModel model, SettingResolver resolver, boolean businessUiGenerated) {
        if (!enabled(resolver)) {
            writer.deleteRelativeIfExists(PROPERTIES);
            ASSETS.forEach(asset -> writer.deleteRelativeIfExists(STATIC + asset));
            return;
        }
        writer.writeRelative(PROPERTIES, "# Generated from notify.webPush.* in config.json.\n"
                + "# Loaded via spring.config.import in the RuntimeHost profiles.\n"
                + "npdev.notify.web-push.enabled=true\n"
                + "npdev.notify.web-push.contact=" + contact(resolver) + "\n");
        for (String asset : ASSETS) {
            writer.writeRelative(STATIC + asset, templates.raw("webpush/" + asset));
        }
        // The notice's icon. The business UI writes the same file; an app without it has only the /x/ screens.
        if (!businessUiGenerated) {
            writer.writeRelativeBytes(PwaAssets.ICON_192_PATH, PwaAssets.iconPng(192, PwaAssets.accent(model)));
        }
    }
}
