package com.finalexec.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The model map's data, ADMIN- or SUPERUSER-only (the page itself, static/model-map.html, holds no model data and may be
 * served to anyone). Contract = the plan's mock_app_server.js, checked by the same browser test:
 * <pre>
 *   GET    /api/admin/model-map/graph                  200 model-graph.json (written by ModelMapEmitter) | 404
 *   GET    /api/admin/model-map/views                  200 [{id, name, source: app|saved, savedAt, modelDigest}]
 *   GET    /api/admin/model-map/views/{source}/{id}    200 the view | 400 bad source or id | 404
 *   PUT    /api/admin/model-map/views/saved/{id}       200 {id, name, source, savedAt, modelDigest} | 400 | 413 (> 2 MiB)
 *   DELETE /api/admin/model-map/views/saved/{id}       204 | 404
 *   PUT/DELETE on source "app"                         405 (views shipped with the app definition are read-only)
 * </pre>
 * Saved views live in {@code npdev.model-map.views-dir} (default {@code data/model-map/views}, relative to the FinalApp root
 * the app runs in, like {@code npdev.backup.dir}); {@code data} survives regeneration. In an {@code auth.mode=none} app every
 * caller is ADMIN, which is acceptable here: the routes read the model's shape and write diagram layouts, nothing else.
 */
@RestController
@RequestMapping("/api/admin/model-map")
public class ModelMapController {

    static final Pattern VIEW_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    static final String VIEW_SCHEMA = "npdev-diagram-view.v1";
    static final int MAX_VIEW_BYTES = 2 * 1024 * 1024;
    static final String GRAPH_RESOURCE = "npdev/model-graph.json";
    /** "What a concept becomes" (ConceptTraceEmitter): the files, routes and users of each concept. */
    static final String CONCEPT_TRACE_RESOURCE = "npdev/concept-trace.json";
    static final String SHIPPED_PREFIX = "npdev/model-map/views/";
    private static final String SUFFIX = ".view.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RuntimeContextService runtimeContextService;
    private final Path savedDir;
    private final ClassLoader resources;

    // Two constructors: Spring needs to be told which one is the bean's (otherwise it looks for a no-arg one and the app does not boot).
    @Autowired
    public ModelMapController(RuntimeContextService runtimeContextService,
                              @Value("${npdev.model-map.views-dir:data/model-map/views}") String viewsDir) {
        this(runtimeContextService, Path.of(viewsDir), ModelMapController.class.getClassLoader());
    }

    /** For tests: a temporary saved-views directory and a class loader holding test resources. */
    ModelMapController(RuntimeContextService runtimeContextService, Path savedDir, ClassLoader resources) {
        this.runtimeContextService = runtimeContextService;
        this.savedDir = savedDir.toAbsolutePath().normalize();
        this.resources = resources;
    }

    @GetMapping(value = "/graph", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> graph(HttpServletRequest request) {
        requireAdmin(request);
        byte[] graph = resource(GRAPH_RESOURCE);
        if (graph == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "this app was generated without a model map");
        }
        return json(graph);
    }

    /** The data of the model map's "What it becomes" view; ADMIN like the graph, since it lists the app's code paths. */
    @GetMapping(value = "/concept-trace", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> conceptTrace(HttpServletRequest request) {
        requireAdmin(request);
        byte[] trace = resource(CONCEPT_TRACE_RESOURCE);
        if (trace == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "this app was generated without the concept trace");
        }
        return json(trace);
    }

    @GetMapping(value = "/views", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Map<String, Object>> views(HttpServletRequest request) {
        requireAdmin(request);
        List<Map<String, Object>> out = new ArrayList<>(shipped());
        out.addAll(saved());
        return out;
    }

    @GetMapping(value = "/views/{source}/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> view(HttpServletRequest request, @PathVariable String source, @PathVariable String id) {
        requireAdmin(request);
        requireId(source, id);
        byte[] body = "app".equals(source) ? resource(SHIPPED_PREFIX + id + SUFFIX) : readSaved(id);
        if (body == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such view");
        }
        return json(body);
    }

    @PutMapping(value = "/views/{source}/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> save(HttpServletRequest request, @PathVariable String source, @PathVariable String id,
                                    @RequestBody(required = false) byte[] body) {
        requireAdmin(request);
        requireWritable(source, id);
        if (body == null || body.length == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "empty body");
        }
        if (body.length > MAX_VIEW_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "a view may not exceed 2 MiB");
        }
        JsonNode doc = parseView(body);
        Path file = savedDir.resolve(id + SUFFIX);
        try {
            Files.createDirectories(savedDir);
            Path tmp = savedDir.resolve(id + SUFFIX + ".tmp");
            Files.write(tmp, body);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "the view could not be written", e);
        }
        return summary("saved", id, doc, file);
    }

    @DeleteMapping("/views/{source}/{id}")
    public ResponseEntity<Void> delete(HttpServletRequest request, @PathVariable String source, @PathVariable String id) {
        requireAdmin(request);
        requireWritable(source, id);
        try {
            if (!Files.deleteIfExists(savedDir.resolve(id + SUFFIX))) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such view");
            }
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "the view could not be deleted", e);
        }
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ helpers

    private ExecutionContext requireAdmin(HttpServletRequest request) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (context == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "sign in");
        }
        if (!context.roles().contains("ADMIN") && !context.roles().contains("SUPERUSER")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
        return context;
    }

    private static void requireId(String source, String id) {
        if (!("app".equals(source) || "saved".equals(source)) || id == null || !VIEW_ID.matcher(id).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bad source or id");
        }
    }

    private static void requireWritable(String source, String id) {
        requireId(source, id);
        if ("app".equals(source)) {
            throw new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED, "views from the app definition are read-only");
        }
    }

    private static JsonNode parseView(byte[] body) {
        JsonNode doc;
        try {
            doc = MAPPER.readTree(body);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "not JSON");
        }
        if (doc == null || !doc.isObject() || !VIEW_SCHEMA.equals(doc.path("schema").asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "not an " + VIEW_SCHEMA + " document");
        }
        return doc;
    }

    private List<Map<String, Object>> shipped() {
        byte[] index = resource(SHIPPED_PREFIX + "index.json");
        List<Map<String, Object>> out = new ArrayList<>();
        if (index == null) {
            return out;
        }
        try {
            for (JsonNode entry : MAPPER.readTree(index).path("views")) {
                String id = entry.path("id").asText("");
                if (!VIEW_ID.matcher(id).matches()) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", id);
                row.put("name", entry.path("name").asText(id));
                row.put("source", "app");
                row.put("savedAt", null);
                row.put("modelDigest", entry.hasNonNull("modelDigest") ? entry.get("modelDigest").asText() : null);
                out.add(row);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("model map: unreadable " + SHIPPED_PREFIX + "index.json", e);
        }
        return out;
    }

    private List<Map<String, Object>> saved() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(savedDir)) {
            return out;
        }
        List<Path> files;
        try (Stream<Path> listing = Files.list(savedDir)) {
            files = listing.filter(p -> p.getFileName().toString().endsWith(SUFFIX)).sorted().toList();
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "the saved views could not be listed", e);
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            String id = name.substring(0, name.length() - SUFFIX.length());
            if (!VIEW_ID.matcher(id).matches()) {
                continue;
            }
            try {
                out.add(summary("saved", id, MAPPER.readTree(Files.readAllBytes(file)), file));
            } catch (IOException e) {
                // an unreadable file is skipped, never fatal for the list
            }
        }
        return out;
    }

    private Map<String, Object> summary(String source, String id, JsonNode doc, Path file) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        String name = doc.path("name").asText("");
        row.put("name", name.isEmpty() ? id : name);
        row.put("source", source);
        String savedAt = doc.path("savedAt").asText("");
        if (savedAt.isEmpty()) {
            try {
                savedAt = Instant.ofEpochMilli(Files.getLastModifiedTime(file).toMillis()).toString();
            } catch (IOException e) {
                savedAt = null;
            }
        }
        row.put("savedAt", savedAt);
        row.put("modelDigest", doc.hasNonNull("modelDigest") ? doc.get("modelDigest").asText() : null);
        return row;
    }

    private byte[] readSaved(String id) {
        Path file = savedDir.resolve(id + SUFFIX);
        try {
            return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "the view could not be read", e);
        }
    }

    private byte[] resource(String path) {
        try (InputStream in = resources.getResourceAsStream(path)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("model map: failed reading " + path, e);
        }
    }

    private static ResponseEntity<byte[]> json(byte[] body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
