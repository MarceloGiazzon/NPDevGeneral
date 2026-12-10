package com.finalexec.config;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** D14 F6: registers {@link BrowserAiWebCspFilter} over the listing the generator wrote (absent listing = inert). */
@Configuration
public class BrowserAiWebCspConfig {

    @Bean
    public FilterRegistrationBean<BrowserAiWebCspFilter> browserAiWebCspFilterRegistration() {
        FilterRegistrationBean<BrowserAiWebCspFilter> bean = new FilterRegistrationBean<>();
        bean.setFilter(new BrowserAiWebCspFilter(readListing()));
        bean.addUrlPatterns("/*");
        bean.setOrder(-90);
        return bean;
    }

    static Set<String> readListing() {
        ClassPathResource resource = new ClassPathResource(BrowserAiWebCspFilter.LISTING_RESOURCE);
        if (!resource.exists()) {
            return Set.of();
        }
        try (InputStream in = resource.getInputStream()) {
            Set<String> paths = new HashSet<>();
            new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::trim)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .forEach(paths::add);
            return paths;
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to read " + BrowserAiWebCspFilter.LISTING_RESOURCE, ex);
        }
    }
}
