package com.finalexec.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers {@link SecurityHeadersFilter} on every path, ahead of the correlation-id and auth filters (order -120 and
 * up) so even their short-circuit answers (401/403/429) carry the headers.
 *
 * <ul>
 *   <li>{@code npdev.security-headers.enabled} (default {@code true}): {@code false} switches the filter off;
 *   <li>{@code npdev.security-headers.frame-ancestors} (default {@code 'self'}): the CSP {@code frame-ancestors} source
 *       list; blank = do not restrict framing. {@code application-dev.properties} blanks it because the Manager's
 *       Studio shows a locally running app in an iframe from the Manager's own origin.
 * </ul>
 */
@Configuration
public class SecurityHeadersConfig {

    @Bean
    public FilterRegistrationBean<SecurityHeadersFilter> securityHeadersFilterRegistration(
            @Value("${npdev.security-headers.enabled:true}") boolean enabled,
            @Value("${npdev.security-headers.frame-ancestors:" + SecurityHeadersFilter.SELF + "}") String frameAncestors) {
        FilterRegistrationBean<SecurityHeadersFilter> bean = new FilterRegistrationBean<>();
        bean.setFilter(new SecurityHeadersFilter(frameAncestors));
        bean.addUrlPatterns("/*");
        bean.setOrder(-130);
        bean.setEnabled(enabled);
        return bean;
    }
}
