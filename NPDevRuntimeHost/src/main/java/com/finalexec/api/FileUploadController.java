package com.finalexec.api;

import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledFileMetadata;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptQuery;
import com.npdev.kernel.concepts.ConceptQueryRequest;
import com.npdev.kernel.concepts.FileDescriptorKey;
import com.npdev.kernel.concepts.UserScopedExpressions;
import com.npdev.kernel.ports.FileHandle;
import com.npdev.kernel.ports.FileStoreContract;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * LIFT-UPLOAD-P3: the only server-side multipart surface in the platform. Uploads validate the
 * target field's declared {@code file} metadata (contentTypes/maxSizeBytes), store bytes through
 * {@link FileStoreContract}, and hand back a {@link FileHandle} for the caller to persist on the
 * record via ordinary CRUD -- this controller never writes a record itself.
 *
 * <p>Tenant isolation: every key this platform issues is {@code <tenantId>/<uuid>}
 * ({@link com.npdev.adapters.filestore.inproc.FileSystemFileStoreAdapter}), so a caller can only
 * read/delete a handle whose key's tenant segment matches their own request context tenant.
 *
 * <p>Inside the tenant, role permissions and the model's access rules apply. Upload: refused without the create
 * or update permission, or when no record of the concept could ever let this caller write the field. Download:
 * when a rule narrows any read, or the caller's role lacks the read permission on a concept with a file, only a
 * file that a record the caller can read holds (asked through {@link ConceptGateway}, so row and field rules are
 * the grid's), or the caller's own upload not yet saved on a record. Delete: administrators only -- no screen
 * calls it, and the orphan sweep removes files without this surface.
 *
 * <p>Not built in this phase (documented gap, not silently skipped): orphan-cleanup on record
 * delete/replace requires hooking every generated CRUD service's delete path, a larger
 * cross-cutting change out of scope here.
 */
@RestController
@RequestMapping("/api/files")
public class FileUploadController {

    /**
     * HARDEN-DL-P2: content-types safe to render inline in-browser; everything else is forced to
     * {@code attachment} so a stored-XSS payload (e.g. HTML/SVG that slipped past an upload
     * allowlist) can never execute from the app's own origin.
     */
    private static final Set<String> INLINE_SAFE_CONTENT_TYPES = Set.of(
            "image/png", "image/jpeg", "image/gif", "image/webp", "application/pdf");

    /** How many not-yet-saved uploads stay viewable by their uploader (the form's preview). */
    private static final int RECENT_UPLOADS_KEPT = 10_000;

    private final FileStoreContract fileStore;
    private final ModelHolder modelHolder;
    private final RuntimeContextService runtimeContextService;
    private final ObjectProvider<ConceptGateway> conceptGateway;
    private final ObjectProvider<GeneratedCrudRuntimeSupport> crudSupport;
    /** File key to the actor who uploaded it through this process. */
    private final Map<String, String> recentUploads = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > RECENT_UPLOADS_KEPT;
        }
    });

    /** Convenience overload for existing test call sites with an {@code ObjectProvider<CompiledModel>}
     * and no live {@link ModelHolder} -- wraps it in a non-reloading holder. */
    public FileUploadController(
            FileStoreContract fileStore,
            ObjectProvider<CompiledModel> compiledModelProvider,
            RuntimeContextService runtimeContextService
    ) {
        this(fileStore, new ModelHolder(compiledModelProvider == null ? null : compiledModelProvider.getIfAvailable()),
                runtimeContextService, null, null);
    }

    @Autowired
    public FileUploadController(
            FileStoreContract fileStore,
            ModelHolder modelHolder,
            RuntimeContextService runtimeContextService,
            ObjectProvider<ConceptGateway> conceptGateway,
            ObjectProvider<GeneratedCrudRuntimeSupport> crudSupport
    ) {
        this.fileStore = fileStore;
        this.modelHolder = modelHolder;
        this.runtimeContextService = runtimeContextService;
        this.conceptGateway = conceptGateway;
        this.crudSupport = crudSupport;
    }

    @PostMapping(value = "/{conceptName}/{fieldName}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(
            HttpServletRequest request,
            @PathVariable String conceptName,
            @PathVariable String fieldName,
            @RequestPart("file") MultipartFile file
    ) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "file must be non-empty");
        }
        CompiledField field = requireFileField(conceptName, fieldName);
        CompiledFileMetadata meta = field.getFile();
        String contentType = file.getContentType() == null ? "application/octet-stream" : file.getContentType();
        if (meta != null && !meta.contentTypes().isEmpty()
                && meta.contentTypes().stream().noneMatch(allowed -> allowed.equalsIgnoreCase(contentType))) {
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "content type " + contentType + " is not allowed for " + conceptName + "." + fieldName
                            + " (allowed: " + meta.contentTypes() + ")");
        }
        if (meta != null && meta.maxSizeBytes() != null && file.getSize() > meta.maxSizeBytes()) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "file size " + file.getSize() + " exceeds the " + meta.maxSizeBytes() + " byte limit for "
                            + conceptName + "." + fieldName);
        }

        ExecutionContext context = runtimeContextService.currentContext(request);
        requireCouldWrite(conceptName, field, context);
        try {
            FileHandle handle = fileStore.put(
                    context.tenantId(), file.getOriginalFilename(), contentType, file.getSize(), file.getInputStream());
            recentUploads.put(handle.key(), context.actorId());
            return toHandleMap(handle);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read uploaded file", e);
        }
    }

    @GetMapping
    public void download(
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestParam String storeId,
            @RequestParam String key
    ) {
        // HARDEN-DL-P1: contentType/originalName are intentionally no longer accepted as request
        // params -- a caller-supplied content-type is half the stored-XSS primitive. The
        // authoritative type/name come only from what the store recorded at upload time. A stale
        // client still sending those params is tolerated (Spring ignores unbound query params);
        // it just no longer has any effect.
        requireOwnedByCaller(request, key);
        requireReadableHolder(runtimeContextService.currentContext(request), key);
        FileHandle handle;
        try {
            handle = fileStore.head(storeId, key);
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No file for key: " + key);
        }

        boolean inlineSafe = INLINE_SAFE_CONTENT_TYPES.contains(handle.contentType().toLowerCase(Locale.ROOT));
        response.setContentType(handle.contentType());
        response.setHeader("Content-Disposition",
                (inlineSafe ? "inline" : "attachment") + "; filename=\"" + sanitizeHeaderValue(handle.originalName()) + "\"");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");
        try {
            fileStore.get(handle, response.getOutputStream());
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No file for key: " + key);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to stream file for key " + key, e);
        }
    }

    @DeleteMapping
    public void delete(HttpServletRequest request, @RequestParam String storeId, @RequestParam String key) {
        requireOwnedByCaller(request, key);
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (!context.hasRole("ADMIN") && !context.hasRole("SUPERUSER")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only an administrator deletes a stored file");
        }
        fileStore.delete(new FileHandle(storeId, key, MediaType.APPLICATION_OCTET_STREAM_VALUE, 0, "file"));
    }

    /** A rule about the record's own values cannot be judged before there is one (the save judges it). */
    private void requireCouldWrite(String conceptName, CompiledField field, ExecutionContext context) {
        CompiledConcept concept = modelHolder.get().getConcepts().stream()
                .filter(c -> c.getName().equalsIgnoreCase(conceptName))
                .findFirst()
                .orElseThrow();
        String conceptRule = concept.getAccess() == null ? null : concept.getAccess().getWrite();
        String fieldRule = field.getAccess() == null ? null : field.getAccess().getWrite();
        if (!permitted(concept.getName(), context, "CREATE", "UPDATE")
                || !couldAllow(conceptRule, concept, context) || !couldAllow(fieldRule, concept, context)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You cannot write " + concept.getName() + "." + field.getName());
        }
    }

    /** The role permission the generated CRUD controllers ask for, for any one of {@code operations}. */
    private boolean permitted(String conceptName, ExecutionContext context, String... operations) {
        GeneratedCrudRuntimeSupport support = crudSupport == null ? null : crudSupport.getIfAvailable();
        return support == null || Arrays.stream(operations)
                .anyMatch(operation -> support.isCrudPermitted(conceptName, operation, context));
    }

    /** Whether some record of the concept could let this caller pass {@code rule}. */
    private static boolean couldAllow(String rule, CompiledConcept concept, ExecutionContext context) {
        if (rule == null || rule.isBlank()) {
            return true;
        }
        // Without string literals and $user.<name>, a field name left in the rule means it reads the record.
        String bare = rule.replaceAll("'[^']*'|\"[^\"]*\"", "''").replaceAll("\\$user\\.\\w+", "\\$user");
        boolean readsTheRecord = bare.contains("parentField(") || concept.getFields().stream().anyMatch(field ->
                Pattern.compile("(?<![\\w$.])" + Pattern.quote(field.getName()) + "\\b").matcher(bare).find());
        return readsTheRecord || UserScopedExpressions.evaluate(rule, Map.of(), context);
    }

    private void requireReadableHolder(ExecutionContext context, String key) {
        CompiledModel model = modelHolder.get();
        if (model == null || readsEveryFile(model, context) || context.actorId().equals(recentUploads.get(key))
                || aReadableRecordHolds(model, key, context)) {
            return;
        }
        // Same wording as a missing key: a caller without access learns nothing about it.
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No file for key: " + key);
    }

    /** No rule narrows any read and this caller's role reads every concept with a file: the tenant check is enough. */
    private boolean readsEveryFile(CompiledModel model, ExecutionContext context) {
        return model.getConcepts().stream().noneMatch(concept ->
                restricts(concept.getAccess() == null ? null : concept.getAccess().getRead())
                        || concept.getFields().stream().anyMatch(field ->
                                restricts(field.getAccess() == null ? null : field.getAccess().getRead()))
                        || (concept.getFields().stream().anyMatch(FileUploadController::isFile)
                                && !permitted(concept.getName(), context, "READ", "LIST")));
    }

    private static boolean restricts(String rule) {
        return rule != null && !rule.isBlank() && !"true".equals(rule.trim());
    }

    private static boolean isFile(CompiledField field) {
        return "file".equalsIgnoreCase(field.getDslType());
    }

    private boolean aReadableRecordHolds(CompiledModel model, String key, ExecutionContext context) {
        ConceptGateway gateway = conceptGateway == null ? null : conceptGateway.getIfAvailable();
        if (gateway == null) {
            return false;
        }
        for (CompiledConcept concept : model.getConcepts()) {
            for (CompiledField field : concept.getFields()) {
                if (!isFile(field) || !permitted(concept.getName(), context, "READ", "LIST")) {
                    continue;
                }
                ConceptQuery holders = new ConceptQuery(
                        List.of(new ConceptQuery.Filter(field.getName(), ConceptQuery.Operator.CONTAINS, key)),
                        List.of(), 0, ConceptQuery.MAX_LIMIT);
                try {
                    boolean shown = gateway.query(
                                    new ConceptQueryRequest(concept.getName(), context.tenantId(), holders), context)
                            .items().stream()
                            // The value as this caller sees it: a field rule that hides it hides the file too.
                            // The descriptor's own key, never a text that merely contains it: a record of the
                            // caller's whose name or nested property spells another file's key holds no such file.
                            .anyMatch(row -> row.data().entrySet().stream().anyMatch(entry ->
                                    entry.getKey().equalsIgnoreCase(field.getName())
                                            && FileDescriptorKey.holds(entry.getValue(), key)));
                    if (shown) {
                        return true;
                    }
                } catch (ConceptGatewayAccessDeniedException notThisConcept) {
                    // the caller cannot list this concept at all
                }
            }
        }
        return false;
    }

    private void requireOwnedByCaller(HttpServletRequest request, String key) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        String callerTenant = normalizeTenantSegment(context.tenantId());
        // Every key a file store issues is exactly "<tenantSegment>/<uuid>". Checking only the first
        // segment let "acme/../globex/<uuid>" through as acme's -- the store then normalised the path
        // to globex's file and served or deleted it. Anything that is not exactly two plain segments
        // is not a key this platform issued, so it is not found.
        String[] segments = key == null ? new String[0] : key.split("/", -1);
        boolean wellFormed = segments.length == 2
                && java.util.Arrays.stream(segments).noneMatch(FileUploadController::isUnsafeKeySegment);
        String keyTenant = wellFormed ? segments[0] : "";
        if (!wellFormed || !callerTenant.equalsIgnoreCase(keyTenant)) {
            // Worded like a not-found, not a forbidden, so it never confirms a key exists in
            // another tenant -- same defensive wording used elsewhere for cross-tenant checks.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No file for key: " + key);
        }
    }

    private static boolean isUnsafeKeySegment(String segment) {
        return segment.isEmpty() || segment.equals(".") || segment.equals("..")
                || segment.indexOf('\\') >= 0 || segment.indexOf('\0') >= 0;
    }

    private static String normalizeTenantSegment(String tenantId) {
        String trimmed = tenantId == null ? "" : tenantId.trim();
        return trimmed.isEmpty() ? "default" : trimmed.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
    }

    private CompiledField requireFileField(String conceptName, String fieldName) {
        CompiledModel model = modelHolder.get();
        if (model == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Compiled model is not available");
        }
        Optional<CompiledConcept> concept = model.getConcepts().stream()
                .filter(c -> c.getName().equalsIgnoreCase(conceptName))
                .findFirst();
        if (concept.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Concept not found: " + conceptName);
        }
        Optional<CompiledField> field = concept.get().getFields().stream()
                .filter(f -> f.getName().equalsIgnoreCase(fieldName))
                .findFirst();
        if (field.isEmpty() || !"file".equalsIgnoreCase(field.get().getDslType())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Field " + conceptName + "." + fieldName + " is not a file field");
        }
        return field.get();
    }

    private static Map<String, Object> toHandleMap(FileHandle handle) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("storeId", handle.storeId());
        out.put("key", handle.key());
        out.put("contentType", handle.contentType());
        out.put("sizeBytes", handle.sizeBytes());
        out.put("originalName", handle.originalName());
        return out;
    }

    private static String sanitizeHeaderValue(String value) {
        return value.replace("\"", "'").replace("\r", "").replace("\n", "");
    }
}
