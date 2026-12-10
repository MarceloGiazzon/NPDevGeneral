package com.finalexec.api;

import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * /api/admin/model-map: the role gate (401 / 403 / ADMIN / SUPERUSER), the graph and shipped views read from the classpath,
 * saved views written to and read back from the views directory, and every refusal the browser contract names.
 */
class ModelMapControllerTest {

    private static final String GRAPH = "{\"schema\":\"npdev-model-graph.v1\",\"digest\":\"0123456789abcdef\",\"concepts\":[]}";
    private static final String VIEW = "{\"schema\":\"npdev-diagram-view.v1\",\"name\":\"Overview\",\"modelDigest\":\"0123456789abcdef\","
            + "\"savedAt\":\"2026-12-02T10:00:00Z\",\"concepts\":[],\"positions\":{},\"hidden\":[],"
            + "\"filter\":{\"q\":\"\",\"mode\":\"dim\",\"neighbours\":false},\"viewport\":{\"s\":1,\"tx\":0,\"ty\":0}}";

    @TempDir
    Path temp;

    private RuntimeContextService contexts;
    private Path saved;

    @BeforeEach
    void setUp() {
        contexts = Mockito.mock(RuntimeContextService.class);
        saved = temp.resolve("data/model-map/views");
        as("ADMIN");
    }

    private void as(String... roles) {
        when(contexts.currentContext(any())).thenReturn(ExecutionContext.of("t1", "someone").withRoles(Set.of(roles)));
    }

    /** A controller whose classpath holds model-graph.json (and one shipped view) only when asked. */
    private MockMvc mvc(boolean withGraph) throws Exception {
        Path res = temp.resolve(withGraph ? "res-with" : "res-without");
        if (withGraph) {
            Files.createDirectories(res.resolve("npdev/model-map/views"));
            Files.writeString(res.resolve("npdev/model-graph.json"), GRAPH);
            Files.writeString(res.resolve("npdev/concept-trace.json"),
                    "{\"schemaVersion\":\"npdev-concept-trace.v1\",\"concepts\":[{\"name\":\"Order\",\"routes\":[],\"artifacts\":[],\"usedBy\":[]}]}");
            Files.writeString(res.resolve("npdev/model-map/views/overview.view.json"), VIEW);
            Files.writeString(res.resolve("npdev/model-map/views/index.json"),
                    "{\"views\":[{\"id\":\"overview\",\"name\":\"Overview\",\"modelDigest\":\"0123456789abcdef\"}]}");
        } else {
            Files.createDirectories(res);
        }
        ClassLoader loader = new URLClassLoader(new URL[]{res.toUri().toURL()}, null);
        return MockMvcBuilders.standaloneSetup(new ModelMapController(contexts, saved, loader)).build();
    }

    @Test
    void graphIsForAdministratorsOnly() throws Exception {
        MockMvc mvc = mvc(true);
        mvc.perform(get("/api/admin/model-map/graph")).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)).andExpect(jsonPath("$.digest").value("0123456789abcdef"));
        as("SUPERUSER");
        mvc.perform(get("/api/admin/model-map/graph")).andExpect(status().isOk());
        as("USER");
        mvc.perform(get("/api/admin/model-map/graph")).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/model-map/views")).andExpect(status().isForbidden());
        mvc.perform(put("/api/admin/model-map/views/saved/x").content(VIEW)).andExpect(status().isForbidden());
        when(contexts.currentContext(any())).thenReturn(null);
        mvc.perform(get("/api/admin/model-map/graph")).andExpect(status().isUnauthorized());
    }

    @Test
    void theConceptTraceIsForAdministratorsOnlyAnd404WhenAbsent() throws Exception {
        MockMvc mvc = mvc(true);
        mvc.perform(get("/api/admin/model-map/concept-trace")).andExpect(status().isOk())
                .andExpect(jsonPath("$.schemaVersion").value("npdev-concept-trace.v1"))
                .andExpect(jsonPath("$.concepts[0].name").value("Order"));
        as("SUPERUSER");
        mvc.perform(get("/api/admin/model-map/concept-trace")).andExpect(status().isOk());
        as("USER");
        mvc.perform(get("/api/admin/model-map/concept-trace")).andExpect(status().isForbidden());
        when(contexts.currentContext(any())).thenReturn(null);
        mvc.perform(get("/api/admin/model-map/concept-trace")).andExpect(status().isUnauthorized());
        as("ADMIN");
        mvc(false).perform(get("/api/admin/model-map/concept-trace")).andExpect(status().isNotFound());
    }

    @Test
    void anAppWithoutAModelMapAnswers404() throws Exception {
        mvc(false).perform(get("/api/admin/model-map/graph")).andExpect(status().isNotFound());
        mvc(false).perform(get("/api/admin/model-map/views")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void saveListOpenAndDeleteASavedView() throws Exception {
        MockMvc mvc = mvc(true);
        mvc.perform(put("/api/admin/model-map/views/saved/my-view").contentType(MediaType.APPLICATION_JSON).content(VIEW))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value("my-view")).andExpect(jsonPath("$.name").value("Overview"))
                .andExpect(jsonPath("$.source").value("saved")).andExpect(jsonPath("$.modelDigest").value("0123456789abcdef"));
        assertArrayEquals(VIEW.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(saved.resolve("my-view.view.json")), "stored as sent");
        assertFalse(Files.exists(saved.resolve("my-view.view.json.tmp")), "no temporary file left behind");

        mvc.perform(get("/api/admin/model-map/views")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].source").value("app")).andExpect(jsonPath("$[0].id").value("overview"))
                .andExpect(jsonPath("$[1].source").value("saved")).andExpect(jsonPath("$[1].id").value("my-view"));
        mvc.perform(get("/api/admin/model-map/views/saved/my-view")).andExpect(status().isOk()).andExpect(content().string(VIEW));
        mvc.perform(get("/api/admin/model-map/views/app/overview")).andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Overview"));

        mvc.perform(delete("/api/admin/model-map/views/saved/my-view")).andExpect(status().isNoContent());
        assertFalse(Files.exists(saved.resolve("my-view.view.json")));
        mvc.perform(delete("/api/admin/model-map/views/saved/my-view")).andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/model-map/views/saved/my-view")).andExpect(status().isNotFound());
    }

    @Test
    void refusesWhatTheContractRefuses() throws Exception {
        MockMvc mvc = mvc(true);
        mvc.perform(put("/api/admin/model-map/views/saved/Bad_Id").content(VIEW)).andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/model-map/views/saved/..").content(VIEW)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/model-map/views/other/x")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/model-map/views/saved/ok").content("not json")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/model-map/views/saved/ok").content("{\"hello\":1}")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/model-map/views/saved/ok").content("[]")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/model-map/views/app/overview").content(VIEW)).andExpect(status().isMethodNotAllowed());
        mvc.perform(delete("/api/admin/model-map/views/app/overview")).andExpect(status().isMethodNotAllowed());
        byte[] huge = new byte[ModelMapController.MAX_VIEW_BYTES + 1];
        java.util.Arrays.fill(huge, (byte) ' ');
        mvc.perform(put("/api/admin/model-map/views/saved/ok").content(huge)).andExpect(status().isPayloadTooLarge());
        boolean nothingWritten = true;
        if (Files.exists(saved)) {
            try (var paths = Files.list(saved)) { // closed: an open directory stream leaves the folder locked on Windows
                nothingWritten = paths.findAny().isEmpty();
            }
        }
        assertTrue(nothingWritten, "nothing was written by a refused request");
    }
}
