package com.finalexec.config;

import com.finalexec.db.LiveConceptUiManifestSupport;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The static handler's cache policy through a real Spring MVC dispatch (the ordering of the {@code /**} registration
 * against the more specific revalidate patterns is Spring's, so it is asserted there, not assumed): short lifetime for
 * plain assets, always-revalidate for what decides what loads, never a lifetime on a miss.
 */
class StaticUiResourceConfigTest {

    @TempDir
    Path staticRoot;

    private AnnotationConfigWebApplicationContext context;
    private final LiveConceptUiManifestSupport live = new LiveConceptUiManifestSupport();

    @Configuration
    @EnableWebMvc
    static class Mvc {
        // Handed over before each context is built; the tests of this class run one at a time.
        static volatile String root;
        static volatile int seconds;
        static volatile LiveConceptUiManifestSupport live;

        @Bean
        StaticUiResourceConfig staticUiResourceConfig() {
            return new StaticUiResourceConfig(root, seconds, live);
        }
    }

    @BeforeEach
    void files() throws Exception {
        write("app.js", "console.log('app');");
        write("style.css", "body{}");
        write("shell.js", "console.log('shell');");
        write("npdev-sw.js", "self.addEventListener('fetch',function(){});");
        write("npdev-manifest.json", "{}");
        write("index.html", "<html></html>");
        write("npdev-business-ui/index.html", "<html></html>");
        write("npdev-business-ui/app.js", "console.log('ui');");
        write("npdev-business-ui/generated-ui-manifest.json", "{}");
        write("npdev-business-ui/views/home.js", "console.log('home');");
        write("npdev-business-ui/views/home.html", "<p></p>");
    }

    @AfterEach
    void close() {
        if (context != null) {
            context.close();
        }
    }

    private void write(String relative, String content) throws Exception {
        Path file = staticRoot.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private MockMvc mvc(int cacheSeconds) {
        Mvc.root = staticRoot.toString();
        Mvc.seconds = cacheSeconds;
        Mvc.live = live;
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(Mvc.class);
        context.refresh();
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private static String cacheControl(MvcResult result) {
        return result.getResponse().getHeader("Cache-Control");
    }

    @Test
    void plainAssetsGetAShortLifetime() throws Exception {
        MockMvc mvc = mvc(300);
        for (String path : new String[]{"/app.js", "/style.css", "/shell.js", "/npdev-business-ui/app.js", "/npdev-business-ui/views/home.js"}) {
            MvcResult result = mvc.perform(get(path)).andExpect(status().isOk()).andReturn();
            assertEquals("max-age=300", cacheControl(result), path);
            assertNotNull(result.getResponse().getHeader("ETag"), path + " must be revalidatable");
            assertNotNull(result.getResponse().getHeader("Last-Modified"), path);
        }
    }

    @Test
    void noAssetIsEverMarkedImmutableBecauseNothingIsContentVersioned() throws Exception {
        MockMvc mvc = mvc(300);
        for (String path : new String[]{"/app.js", "/index.html", "/npdev-sw.js"}) {
            String header = cacheControl(mvc.perform(get(path)).andReturn());
            assertFalse(header.contains("immutable"), path + ": " + header);
            assertFalse(header.contains("31536000"), path + ": " + header);
        }
    }

    @Test
    void pagesManifestsAndTheServiceWorkerAreAlwaysRevalidated() throws Exception {
        MockMvc mvc = mvc(300);
        for (String path : new String[]{"/npdev-sw.js", "/index.html", "/npdev-manifest.json", "/npdev-business-ui/index.html",
                "/npdev-business-ui/generated-ui-manifest.json", "/npdev-business-ui/views/home.html"}) {
            MvcResult result = mvc.perform(get(path)).andExpect(status().isOk()).andReturn();
            assertEquals("no-cache", cacheControl(result), path);
            assertNotNull(result.getResponse().getHeader("ETag"), path);
        }
    }

    @Test
    void theUiManifestIsServedWithWhatALiveReloadAddedAndTheFileIsLeftAlone() throws Exception {
        MockMvc mvc = mvc(300);
        String path = "/npdev-business-ui/generated-ui-manifest.json";
        MvcResult before = mvc.perform(get(path)).andExpect(status().isOk()).andReturn();
        assertEquals("{}", before.getResponse().getContentAsString());

        Path model = staticRoot.resolve("model.json");
        Files.writeString(model, "{\"dslVersion\":\"3.0.0\",\"namespace\":\"live.ui\",\"version\":\"1.0\",\"concepts\":["
                + "{\"name\":\"Widget\",\"fields\":[{\"name\":\"id\",\"type\":\"uuid\",\"id\":true,\"required\":true}]}]}");
        live.refresh(staticRoot.resolve("npdev-business-ui/generated-ui-manifest.json"),
                new ModelCompiler().compile(new JsonModelParser().parse(model)), List.of("Widget"));

        MvcResult after = mvc.perform(get(path).header("If-None-Match", before.getResponse().getHeader("ETag")))
                .andExpect(status().isOk()).andReturn();
        assertTrue(after.getResponse().getContentAsString().contains("Widget"), after.getResponse().getContentAsString());
        assertEquals("no-cache", cacheControl(after));
        mvc.perform(get(path).header("If-None-Match", after.getResponse().getHeader("ETag")))
                .andExpect(status().isNotModified());
        assertEquals("{}", Files.readString(staticRoot.resolve("npdev-business-ui/generated-ui-manifest.json")));
    }

    @Test
    void aConditionalRequestIsAnswered304WithoutTheBody() throws Exception {
        MockMvc mvc = mvc(300);
        MvcResult first = mvc.perform(get("/npdev-business-ui/app.js")).andExpect(status().isOk()).andReturn();
        String etag = first.getResponse().getHeader("ETag");
        assertTrue(etag.startsWith("W/\""), "a strong ETag would stop Tomcat from compressing the file: " + etag);

        MvcResult second = mvc.perform(get("/npdev-business-ui/app.js").header("If-None-Match", etag))
                .andExpect(status().isNotModified()).andReturn();
        assertEquals(0, second.getResponse().getContentAsByteArray().length);
    }

    @Test
    void aMissingFileGetsNoLifetimeSoAnUnmappedApiPathIsNeverCachedAs404() throws Exception {
        MockMvc mvc = mvc(300);
        for (String path : new String[]{"/api/concepts/Thing/42", "/missing.js", "/missing.html", "/nope/nope.json"}) {
            MvcResult result = mvc.perform(get(path)).andExpect(status().isNotFound()).andReturn();
            assertNull(cacheControl(result), path + " must carry no Cache-Control: " + cacheControl(result));
        }
    }

    @Test
    void anAppWithoutAThemeStillGetsAStylesheet() throws Exception {
        MvcResult result = mvc(300).perform(get("/theme.css")).andExpect(status().isOk()).andReturn();
        assertTrue(result.getResponse().getContentType().startsWith("text/css"), result.getResponse().getContentType());
    }

    @Test
    void theAppsOwnThemeWinsOverTheStandIn() throws Exception {
        write("theme.css", ":root{--np-accent:#123456}");
        MvcResult result = mvc(300).perform(get("/theme.css")).andExpect(status().isOk()).andReturn();
        assertEquals(":root{--np-accent:#123456}", result.getResponse().getContentAsString());
    }

    @Test
    void zeroSecondsMakesEverythingRevalidate() throws Exception {
        MockMvc mvc = mvc(0);
        for (String path : new String[]{"/app.js", "/style.css", "/npdev-business-ui/app.js", "/index.html"}) {
            assertEquals("no-cache", cacheControl(mvc.perform(get(path)).andExpect(status().isOk()).andReturn()), path);
        }
    }

    @Test
    void theRevalidatePatternsCoverEveryDepthOfEachExtensionPlusTheWorker() {
        java.util.List<String> patterns = java.util.List.of(StaticUiResourceConfig.revalidatePatterns());
        assertTrue(patterns.contains("/npdev-sw.js"));
        assertTrue(patterns.contains("/*.html"));
        assertTrue(patterns.contains("/*/*.html"));
        assertTrue(patterns.contains("/*/*/*/*/*/*.json"));
        assertEquals(1 + 3 * (StaticUiResourceConfig.REVALIDATE_MAX_DEPTH + 1), patterns.size());
    }
}
