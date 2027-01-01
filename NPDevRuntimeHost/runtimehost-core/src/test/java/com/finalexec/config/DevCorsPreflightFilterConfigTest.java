package com.finalexec.config;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The dev profile's preflight filter runs before the sign-in filters, and that does not open CORS to
 * {@code Origin: null} or to another site.
 */
class DevCorsPreflightFilterConfigTest {

    private static final String LOCAL = "http://localhost:5500";

    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;

    @Configuration
    @EnableWebMvc
    static class Mvc {
    }

    @RestController
    static class Thing {
        @PostMapping("/api/thing")
        String save() {
            return "saved";
        }
    }

    /** Stands for the api-key filter (registered at -100): no key, 401. A preflight never carries one. */
    static class KeyRequired extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if (request.getHeader("X-Api-Key") == null) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            chain.doFilter(request, response);
        }
    }

    @BeforeEach
    void theDevProfilesCorsAndFilters() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().setActiveProfiles("dev");
        context.register(Mvc.class, CorsConfig.class, DevCorsPreflightFilterConfig.class, Thing.class);
        context.refresh();
        List<FilterRegistrationBean<?>> beans = new ArrayList<>();
        context.getBeansOfType(FilterRegistrationBean.class).values().forEach(beans::add);
        FilterRegistrationBean<KeyRequired> auth = new FilterRegistrationBean<>(new KeyRequired());
        auth.setOrder(-100);
        beans.add(auth);
        beans.sort(Comparator.comparingInt(FilterRegistrationBean::getOrder));
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(beans.stream().map(bean -> (Filter) bean.getFilter()).toArray(Filter[]::new))
                .build();
    }

    @AfterEach
    void close() {
        context.close();
    }

    @Test
    void aLocalPagesPreflightIsAnsweredBeforeTheSignInFilters() throws Exception {
        mvc.perform(options("/api/thing").header("Origin", LOCAL).header("Access-Control-Request-Method", "POST"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Access-Control-Allow-Origin", LOCAL));
    }

    @Test
    void originNullAndOtherSitesStayRefused() throws Exception {
        for (String origin : new String[] {"null", "https://evil.example"}) {
            mvc.perform(options("/api/thing").header("Origin", origin).header("Access-Control-Request-Method", "POST"))
                    .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
            mvc.perform(post("/api/thing").header("Origin", origin).header("X-Api-Key", "k"))
                    .andExpect(status().isForbidden())
                    .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        }
    }
}
