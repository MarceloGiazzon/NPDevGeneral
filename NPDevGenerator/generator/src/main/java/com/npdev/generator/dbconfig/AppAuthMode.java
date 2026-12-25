package com.npdev.generator.dbconfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.npdev.dsl.v1.settings.NpdevSettings;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingTarget;
import com.npdev.generator.settings.ConfigSettingsReader;

/**
 * Which sign-in mode an app's deployment files say, and what a {@code jwt} app starts with when the operator sets
 * nothing. The mode is the app's own ({@code config.json} {@code defaults.auth.mode}, read the way generation reads
 * it) and nothing else: sign-in needs the account tables and settings that generation emits from that same setting.
 * Twin: {@code npdev_host.app_auth_mode} (Python).
 */
final class AppAuthMode {

    static final String JWT = "jwt";
    static final String APIKEY = "apikey";
    /** No sign-in at all: whoever reaches the app reads and changes its data. */
    static final String NONE = "none";

    static final String JWT_ISSUER = "npdev-app";
    static final String JWT_AUDIENCE = "npdev-runtime";
    /**
     * Where the app makes its signing pair on a first start: under {@code /app/data}, which compose keeps on a named
     * volume the container user can write. A host folder mounted into the container is not writable by it on Linux.
     */
    static final String JWT_PUBLIC_KEY_PATH = "/app/data/jwt/jwt-public.pem";
    static final String JWT_PRIVATE_KEY_PATH = "/app/data/jwt/jwt-private-pkcs8.pem";

    private AppAuthMode() {
    }

    /** {@link #JWT}, {@link #NONE} or {@link #APIKEY}; {@code config} may be {@code null}. */
    static String of(JsonNode config) {
        String mode = new SettingResolver(new ConfigSettingsReader().read(config))
                .value(NpdevSettings.AUTH_MODE, SettingTarget.app());
        if (mode != null && JWT.equalsIgnoreCase(mode.trim())) {
            return JWT;
        }
        return mode != null && NONE.equalsIgnoreCase(mode.trim()) ? NONE : APIKEY;
    }
}
