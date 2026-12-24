package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledSettings;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The language of a message for the person behind the current request, the way the generated UI picks it: the
 * language they chose ({@code X-Tag-locale}), else the app's declared one, else their browser's.
 */
final class RequestLocale {

    private RequestLocale() {
    }

    /** Null when the app's declared language (or English) is the answer. */
    static String chosen(CompiledSettings settings) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return null;
        }
        HttpServletRequest request = attributes.getRequest();
        String chosen = request.getHeader("X-Tag-locale");
        if (chosen != null && !chosen.isBlank()) {
            return chosen.trim();
        }
        if (settings != null && settings.getLocale() != null && !settings.getLocale().isBlank()) {
            return null;
        }
        String accepted = request.getHeader("Accept-Language");
        return accepted == null || accepted.isBlank() ? null : accepted.split("[,;]")[0].trim();
    }
}
