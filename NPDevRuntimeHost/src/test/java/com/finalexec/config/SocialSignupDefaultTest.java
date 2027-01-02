package com.finalexec.config;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** SEC-APPS-8: a generated app creates no account for whoever signs in with Google or GitHub unless told to. */
class SocialSignupDefaultTest {

    @Test
    void theShippedSettingKeepsSocialSignupOff() throws Exception {
        Properties shipped = new Properties();
        try (InputStream in = SocialSignupDefaultTest.class.getResourceAsStream("/application.properties")) {
            shipped.load(in);
        }
        assertEquals("${NPDEV_AUTH_OAUTH_SIGNUP_ENABLED:false}",
                shipped.getProperty("npdev.auth.oauth.signup-enabled"));
    }
}
