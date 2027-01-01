package com.finalexec.config;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.Comparator;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REG-407: a save through a local https tunnel, through the dev profile's own filters and CORS rules (the real Spring
 * same-origin decision, not a copy of it).
 */
class LocalTunnelSchemeFilterTest {

    private static final String PUBLIC = "abc.trycloudflare.com";

    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;

    @Configuration
    @EnableWebMvc
    static class Mvc {
    }

    /** Answers what the app sees of the request. */
    @RestController
    static class Echo {
        @PostMapping("/api/thing")
        String save(HttpServletRequest request) {
            return request.getRequestURL() + " secure=" + request.isSecure() + " peer=" + request.getRemoteAddr()
                    + " host=" + request.getServerName() + " context=[" + request.getContextPath() + "]";
        }

        @PostMapping("/error")
        ResponseEntity<String> error(HttpServletRequest request) {
            return ResponseEntity.status(401)
                    .body(request.getRequestURL() + " secure=" + request.isSecure());
        }
    }

    @BeforeEach
    void theDevProfilesCorsAndFilters() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().setActiveProfiles("dev");
        context.register(Mvc.class, CorsConfig.class, DevCorsPreflightFilterConfig.class, Echo.class);
        context.refresh();
        Filter[] filters = context.getBeansOfType(FilterRegistrationBean.class).values().stream()
                .sorted(Comparator.comparingInt(FilterRegistrationBean::getOrder))
                .map(bean -> (Filter) bean.getFilter())
                .toArray(Filter[]::new);
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filters).build();
    }

    @AfterEach
    void close() {
        context.close();
    }

    private static MockHttpServletRequestBuilder save(String peer, String host, String origin) {
        return post("/api/thing")
                .header("Host", host)
                .header("Origin", origin)
                .with(request -> {
                    request.setRemoteAddr(peer);
                    return request;
                });
    }

    private ResultActions perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request);
    }

    @Test
    void aVisitorOfTheTunnelCanSaveAndTheAppSeesHttps() throws Exception {
        perform(save("127.0.0.1", PUBLIC, "https://" + PUBLIC).header("X-Forwarded-Proto", "https"))
                .andExpect(status().isOk())
                .andExpect(content().string("https://" + PUBLIC + "/api/thing secure=true peer=127.0.0.1 host="
                        + PUBLIC + " context=[]"));
        perform(save("0:0:0:0:0:0:0:1", PUBLIC, "https://" + PUBLIC).header("X-Forwarded-Proto", "http, https"))
                .andExpect(status().isOk());
    }

    @Test
    void aPageOfAnotherSiteStaysRefused() throws Exception {
        perform(save("127.0.0.1", PUBLIC, "https://evil.example").header("X-Forwarded-Proto", "https"))
                .andExpect(status().isForbidden());
        perform(save("127.0.0.1", PUBLIC, "https://evil.example")
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Host", "evil.example"))
                .andExpect(status().isForbidden());
        perform(save("127.0.0.1", PUBLIC, "https://" + PUBLIC + ":8443").header("X-Forwarded-Proto", "https"))
                .andExpect(status().isForbidden());
    }

    @Test
    void theHeaderIsBelievedOnlyFromThisComputer() throws Exception {
        perform(save("192.168.1.20", PUBLIC, "https://" + PUBLIC).header("X-Forwarded-Proto", "https"))
                .andExpect(status().isForbidden());
        // the right-most entry is the proxy's own: an earlier "https" a caller wrote does not count
        perform(save("127.0.0.1", PUBLIC, "https://" + PUBLIC).header("X-Forwarded-Proto", "https, http"))
                .andExpect(status().isForbidden());
    }

    @Test
    void onlyTheSchemeIsTakenFromTheHeaders() throws Exception {
        perform(save("127.0.0.1", PUBLIC, "https://" + PUBLIC)
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Host", "localhost")
                .header("X-Forwarded-For", "127.0.0.1")
                .header("X-Forwarded-Prefix", "/elsewhere"))
                .andExpect(status().isOk())
                .andExpect(content().string("https://" + PUBLIC + "/api/thing secure=true peer=127.0.0.1 host="
                        + PUBLIC + " context=[]"));
    }

    @Test
    void aHostThatNamesItsPortKeepsIt() throws Exception {
        perform(save("127.0.0.1", "app.test:8443", "https://app.test:8443").header("X-Forwarded-Proto", "https"))
                .andExpect(status().isOk());
    }

    @Test
    void withoutTheHeaderNothingChanges() throws Exception {
        perform(save("127.0.0.1", "localhost:8080", "http://localhost:8080"))
                .andExpect(status().isOk())
                .andExpect(content().string("http://localhost:8080/api/thing secure=false peer=127.0.0.1 "
                        + "host=localhost context=[]"));
        perform(save("127.0.0.1", PUBLIC, "https://" + PUBLIC)).andExpect(status().isForbidden());
    }

    /**
     * The container forwards a 400/401/500 to {@code /error} with its own request, not with the wrapper of the first
     * pass: the filter has to run again, or CORS turns the real answer into 403 "Invalid CORS request".
     */
    @Test
    void theErrorDispatchSeesHttpsToo() throws Exception {
        perform(errorDispatch("127.0.0.1"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("https://" + PUBLIC + "/error secure=true"));
        // still believed only from this computer
        perform(errorDispatch("192.168.1.20")).andExpect(status().isForbidden());

        ServletContext container = mock(ServletContext.class);
        FilterRegistration.Dynamic registration = mock(FilterRegistration.Dynamic.class);
        when(container.addFilter(anyString(), any(Filter.class))).thenReturn(registration);
        new DevCorsPreflightFilterConfig().localTunnelSchemeFilter().onStartup(container);
        verify(registration).addMappingForUrlPatterns(
                argThat(types -> types.contains(DispatcherType.ERROR)), eq(false), eq("/*"));
    }

    private static MockHttpServletRequestBuilder errorDispatch(String peer) {
        return post("/error")
                .header("Host", PUBLIC)
                .header("Origin", "https://" + PUBLIC)
                .header("X-Forwarded-Proto", "https")
                .with(request -> {
                    request.setRemoteAddr(peer);
                    request.setDispatcherType(DispatcherType.ERROR);
                    request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/api/thing");
                    return request;
                });
    }
}
