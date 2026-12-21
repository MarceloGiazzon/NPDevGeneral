package com.finalexec.api;

import com.finalexec.dataimport.DataImportDefinition;
import com.finalexec.dataimport.DataImportService;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DATA-IMPORT: the HTTP surface of the model's declared {@code dataImports[]} (see
 * {@link DataImportService} and docs/reference/DATA_IMPORTS.md). The file is the raw request body
 * ({@code Content-Type: application/octet-stream} or {@code text/plain}), streamed to disk -- never a
 * multipart form, whose size cap and in-memory parts do not fit a dictionary-sized file.
 *
 * <p>Who may do what: listing recipes, previewing, starting a run from an uploaded file, following,
 * cancelling and undoing runs needs ADMIN or SUPERUSER (the {@code requireAdmin} idiom of the other
 * admin controllers); starting a run from the server's inbox directory or from the recipe's declared
 * URL touches the server's disk or network, so it needs SUPERUSER. Every row is then written under
 * the caller's own context, so the concept's permissions and row-level write rules still decide each
 * row. An ADMIN sees only runs of their own tenant.
 */
@RestController
@RequestMapping("/api/imports")
public class DataImportController {

    private final DataImportService imports;
    private final RuntimeContextService runtimeContextService;

    public DataImportController(DataImportService imports, RuntimeContextService runtimeContextService) {
        this.imports = imports;
        this.runtimeContextService = runtimeContextService;
    }

    /** The recipes, the inbox (Super User only) and the most recent runs. */
    @GetMapping
    public Map<String, Object> catalog(HttpServletRequest request) {
        ExecutionContext context = requireAdmin(request);
        List<Map<String, Object>> recipes = new ArrayList<>();
        for (DataImportDefinition definition : imports.definitions()) {
            recipes.add(DataImportService.describe(definition));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("imports", recipes);
        out.put("inbox", isSuperUser(context) ? imports.inboxFiles() : List.of());
        out.put("canUseServerSources", isSuperUser(context));
        out.put("runs", imports.runs(tenantFilter(context), 20));
        return out;
    }

    /** A dry run over the first rows of the uploaded body: what each row would do. Writes nothing. */
    @PostMapping("/{name}/preview")
    public Map<String, Object> preview(HttpServletRequest request, @PathVariable String name,
                                       @RequestParam(defaultValue = "20") int rows) {
        ExecutionContext context = requireAdmin(request);
        try {
            return imports.preview(name, request.getInputStream(), rows, context);
        } catch (IllegalArgumentException exception) {
            throw notFoundOrBad(exception);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "could not read the file: " + exception.getMessage());
        }
    }

    /** Starts a run over the uploaded body; answers at once with the queued run (poll GET runs/{id}). */
    @PostMapping("/{name}/runs")
    public ResponseEntity<Map<String, Object>> startUpload(HttpServletRequest request, @PathVariable String name,
                                                           @RequestParam(required = false) String fileName) {
        ExecutionContext context = requireAdmin(request);
        try {
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(imports.startFromUpload(name, request.getInputStream(), fileName, context));
        } catch (IllegalArgumentException exception) {
            throw notFoundOrBad(exception);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "could not receive the file: " + exception.getMessage());
        }
    }

    /** Starts a run over a file in the server's data/imports/inbox. Super User only. */
    @PostMapping("/{name}/runs/inbox")
    public ResponseEntity<Map<String, Object>> startInbox(HttpServletRequest request, @PathVariable String name,
                                                          @RequestParam String file) {
        ExecutionContext context = requireSuperUser(request);
        try {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(imports.startFromInbox(name, file, context));
        } catch (IllegalArgumentException exception) {
            throw notFoundOrBad(exception);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage());
        }
    }

    /** Fetches the recipe's own declared https source.url and starts a run over it. Super User only. */
    @PostMapping("/{name}/runs/url")
    public ResponseEntity<Map<String, Object>> startUrl(HttpServletRequest request, @PathVariable String name) {
        ExecutionContext context = requireSuperUser(request);
        try {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(imports.startFromUrl(name, context));
        } catch (IllegalArgumentException exception) {
            throw notFoundOrBad(exception);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, exception.getMessage());
        }
    }

    @GetMapping("/runs/{id}")
    public Map<String, Object> run(HttpServletRequest request, @PathVariable String id) {
        ExecutionContext context = requireAdmin(request);
        return visibleRun(context, id);
    }

    /** Every rejected row of a run: line, reason and the source values, as CSV. */
    @GetMapping("/runs/{id}/rejected.csv")
    public ResponseEntity<Resource> rejected(HttpServletRequest request, @PathVariable String id) {
        ExecutionContext context = requireAdmin(request);
        visibleRun(context, id);
        try {
            return ResponseEntity.ok()
                    .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"import-" + id + "-rejected.csv\"")
                    .body(new FileSystemResource(imports.rejectedFile(id)));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, exception.getMessage());
        }
    }

    @PostMapping("/runs/{id}/cancel")
    public Map<String, Object> cancel(HttpServletRequest request, @PathVariable String id) {
        ExecutionContext context = requireAdmin(request);
        visibleRun(context, id);
        if (!imports.cancel(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "run " + id + " is not running");
        }
        return visibleRun(context, id);
    }

    /** Deletes the rows the run created (the recipe must declare a runField). */
    @PostMapping("/runs/{id}/undo")
    public Map<String, Object> undo(HttpServletRequest request, @PathVariable String id) {
        ExecutionContext context = requireAdmin(request);
        visibleRun(context, id);
        try {
            return imports.undo(id, context);
        } catch (IllegalStateException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, exception.getMessage());
        } catch (IllegalArgumentException exception) {
            throw notFoundOrBad(exception);
        }
    }

    private Map<String, Object> visibleRun(ExecutionContext context, String id) {
        Map<String, Object> run = imports.run(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no import run " + id));
        String filter = tenantFilter(context);
        if (filter != null && !filter.equals(run.get("tenantId"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no import run " + id);
        }
        return run;
    }

    /** A Super User sees every tenant's runs; anyone else only their own tenant's. */
    private static String tenantFilter(ExecutionContext context) {
        return isSuperUser(context) ? null : context.tenantId();
    }

    private static boolean isSuperUser(ExecutionContext context) {
        return context.roles().contains("SUPERUSER");
    }

    private ExecutionContext requireAdmin(HttpServletRequest request) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (!context.roles().contains("ADMIN") && !isSuperUser(context)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "importing data needs the ADMIN role");
        }
        return context;
    }

    private ExecutionContext requireSuperUser(HttpServletRequest request) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (!isSuperUser(context)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "an import from the server's inbox or from a URL needs the Super User");
        }
        return context;
    }

    private static ResponseStatusException notFoundOrBad(IllegalArgumentException exception) {
        String message = exception.getMessage() == null ? "bad request" : exception.getMessage();
        return new ResponseStatusException(message.startsWith("no import named") ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST,
                message);
    }
}
