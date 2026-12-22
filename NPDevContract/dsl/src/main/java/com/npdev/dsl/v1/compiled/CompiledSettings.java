package com.npdev.dsl.v1.compiled;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Move 6 Move A: app-level settings, compiled from {@code SettingsAst}. {@link #getStrings()} is
 * ALWAYS fully populated -- {@link PlatformStrings#DEFAULTS} merged with (overridden by) any
 * app-declared entries -- so every consumer (generator templates, {@code AutoPanelExpander}) can
 * resolve any catalogue id unconditionally, with no null/missing-key handling required.
 */
public final class CompiledSettings {
    private final String locale;
    private final Map<String, String> strings;
    private final String timeZone;

    public CompiledSettings(String locale, Map<String, String> strings) {
        this(locale, strings, null);
    }

    /** S-3: {@code timeZone} is the declared IANA id ({@code null} = not declared = UTC); see {@link #zoneId()}. */
    public CompiledSettings(String locale, Map<String, String> strings, String timeZone) {
        this.timeZone = timeZone == null || timeZone.isBlank() ? null : timeZone.trim();
        this.locale = locale;
        Map<String, String> merged = new LinkedHashMap<>(PlatformStrings.DEFAULTS);
        merged.putAll(PlatformStrings.localeDefaults(locale));
        if (strings != null) {
            merged.putAll(strings);
        }
        this.strings = Collections.unmodifiableMap(merged);
    }

    /** The platform-defaults-only settings a model declaring no backOffice locale/strings gets. */
    public static CompiledSettings defaults() {
        return new CompiledSettings(null, Map.of());
    }

    public String getLocale() { return locale; }

    /** The IANA zone id exactly as the model declared it, or {@code null} when it declared none. */
    public String getTimeZone() { return timeZone; }

    /**
     * S-3: the app's zone -- the declared {@link #getTimeZone()}, or UTC when none is declared or the id is not one Java
     * knows (the validator refuses such an id at authoring time; a hand-edited compiled model degrades to UTC rather
     * than failing a boot, which is what every model without the setting already gets).
     */
    public java.time.ZoneId zoneId() {
        return com.npdev.dsl.v1.expr.DateFunctions.zoneOrUtc(timeZone);
    }

    public Map<String, String> getStrings() { return strings; }
    public String resolveString(String id) { return strings.get(id); }
}
