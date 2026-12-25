package com.finalexec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.api.FileUploadController;
import com.finalexec.config.ModelHolder;
import com.finalexec.db.JdbcBusinessConceptStore;
import com.npdev.adapters.filestore.inproc.FileSystemFileStoreAdapter;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

/**
 * /api/files follows the model's access rules, not only the tenant: deleting is for an administrator, uploading needs
 * a role that could write the record, and a download needs read access to a record that holds the key.
 */
class FileUploadControllerAccessStandaloneTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"fileaccess.test","version":"1.0",
             "concepts":[
              {"name":"Note","fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"owner","type":"string"},
                {"name":"attachment","type":"file","file":{"contentTypes":["text/plain"]}}],
               "access":{"read":"$user.roles.contains('Clerk') || owner == $user.id",
                         "write":"$user.roles.contains('Editor')"}}]}""";

    /** No access rules at all: only the roles' create/read/... permissions separate callers. */
    private static final String OPEN_MODEL = """
            {"dslVersion":"3.0.0","namespace":"fileaccess.test","version":"1.0",
             "concepts":[
              {"name":"Scan","fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"image","type":"file","file":{"contentTypes":["text/plain"]}}]}]}""";

    private static final ExecutionContext AUDITOR = as("aud", "Auditor");
    private static final ExecutionContext OUTSIDER = as("oscar", "Outsider");
    private static final ExecutionContext EDITOR = as("erin", "Editor");
    private static final ExecutionContext CLERK = as("carl", "Clerk");
    private static final ExecutionContext BOB = as("bob", "USER");
    private static final ExecutionContext VISITOR = as("vic", "USER");
    private static final ExecutionContext ADMIN = as("ada", "ADMIN");

    @TempDir
    Path tempRoot;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private SqlDialect previousDialect;
    private ExecutionContext caller;
    private FileSystemFileStoreAdapter files;
    private ConceptGateway gateway;
    private MockMvc mockMvc;

    @BeforeEach
    void rememberDialect() {
        previousDialect = SqlDialects.active();
    }

    @AfterEach
    void restoreDialect() {
        SqlDialects.setActive(previousDialect);
    }

    private void wire(String storage) throws Exception {
        wire(storage, MODEL, "notes", "owner VARCHAR(64), attachment JSONB", (role, operation) -> true);
    }

    @SuppressWarnings("unchecked")
    private void wire(String storage, String modelJson, String table, String columns,
                      BiPredicate<Set<String>, String> permissions) throws Exception {
        CompiledModel model =
                new ModelCompiler().compile(new JsonModelParser().parse(objectMapper.readTree(modelJson)));
        ConceptStore store;
        if ("sql".equals(storage)) {
            SqlDialects.setActive(H2Dialect.INSTANCE);
            DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:fileaccess"
                    + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            new JdbcTemplate(dataSource).execute("CREATE TABLE " + table + " (id UUID PRIMARY KEY, " + columns
                    + ", tenant_id VARCHAR(64) NOT NULL, row_version BIGINT DEFAULT 0)");
            store = new JdbcBusinessConceptStore(dataSource, model);
        } else {
            store = new InMemoryConceptStore(model);
        }
        gateway = DefaultConceptGateway.governedBy(store, model);

        RuntimeContextService runtimeContextService = Mockito.mock(RuntimeContextService.class);
        when(runtimeContextService.currentContext(any())).thenAnswer(invocation -> caller);
        ObjectProvider<ConceptGateway> gatewayProvider = Mockito.mock(ObjectProvider.class);
        when(gatewayProvider.getIfAvailable()).thenReturn(gateway);
        // The role permissions the generated CRUD controllers ask for.
        GeneratedCrudRuntimeSupport crudSupport = Mockito.mock(GeneratedCrudRuntimeSupport.class);
        when(crudSupport.isCrudPermitted(anyString(), anyString(), any())).thenAnswer(invocation ->
                permissions.test(invocation.<ExecutionContext>getArgument(2).roles(), invocation.getArgument(1)));
        ObjectProvider<GeneratedCrudRuntimeSupport> crudProvider = Mockito.mock(ObjectProvider.class);
        when(crudProvider.getIfAvailable()).thenReturn(crudSupport);
        files = new FileSystemFileStoreAdapter(tempRoot);
        mockMvc = MockMvcBuilders.standaloneSetup(new FileUploadController(
                files, new ModelHolder(model), runtimeContextService, gatewayProvider, crudProvider)).build();
    }

    private static ExecutionContext as(String actor, String role) {
        return new ExecutionContext("acme", actor, Map.of(), Set.of(role));
    }

    private int upload(ExecutionContext who, Map<String, Object> handleOut) throws Exception {
        return upload(who, "/api/files/Note/attachment", handleOut);
    }

    private int upload(ExecutionContext who, String path, Map<String, Object> handleOut) throws Exception {
        caller = who;
        var response = mockMvc.perform(multipart(path).file(new MockMultipartFile(
                        "file", "note.txt", "text/plain", "secret".getBytes(StandardCharsets.UTF_8))))
                .andReturn().getResponse();
        if (response.getStatus() == 200 && handleOut != null) {
            handleOut.putAll(objectMapper.readValue(response.getContentAsString(), Map.class));
        }
        return response.getStatus();
    }

    private int download(ExecutionContext who, Map<String, Object> handle) throws Exception {
        caller = who;
        return mockMvc.perform(get("/api/files").param("storeId", (String) handle.get("storeId"))
                .param("key", (String) handle.get("key"))).andReturn().getResponse().getStatus();
    }

    private int remove(ExecutionContext who, Map<String, Object> handle) throws Exception {
        caller = who;
        return mockMvc.perform(delete("/api/files").param("storeId", (String) handle.get("storeId"))
                .param("key", (String) handle.get("key"))).andReturn().getResponse().getStatus();
    }

    /** A file the platform put there with no upload through this controller (a seed, a record saved long ago). */
    private Map<String, Object> storedFile() {
        byte[] bytes = "secret".getBytes(StandardCharsets.UTF_8);
        var handle = files.put("acme", "note.txt", "text/plain", bytes.length, new java.io.ByteArrayInputStream(bytes));
        return new LinkedHashMap<>(Map.of("storeId", handle.storeId(), "key", handle.key(),
                "contentType", handle.contentType(), "sizeBytes", handle.sizeBytes(), "originalName", "note.txt"));
    }

    private void attachToANote(String owner, Map<String, Object> handle) {
        String id = UUID.randomUUID().toString();
        gateway.save(new ConceptWriteRequest("Note", id, "acme",
                new LinkedHashMap<>(Map.of("id", id, "owner", owner, "attachment", handle))), EDITOR);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void onlyAnAdministratorDeletesAFile(String storage) throws Exception {
        wire(storage);
        Map<String, Object> handle = storedFile();
        attachToANote("bob", handle);

        assertEquals(403, remove(CLERK, handle), "a read-only role deleted the file");
        assertEquals(403, remove(EDITOR, handle), "a role that writes records deleted a file outright");
        files.head((String) handle.get("storeId"), (String) handle.get("key"));

        assertEquals(200, remove(ADMIN, handle));
        assertThrows(NoSuchElementException.class,
                () -> files.head((String) handle.get("storeId"), (String) handle.get("key")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void uploadingNeedsARoleThatCouldWriteTheRecord(String storage) throws Exception {
        wire(storage);

        assertEquals(403, upload(CLERK, null), "a read-only role uploaded a file");
        assertEquals(403, upload(VISITOR, null));
        assertEquals(200, upload(EDITOR, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void downloadingNeedsReadAccessToARecordThatHoldsTheFile(String storage) throws Exception {
        wire(storage);
        Map<String, Object> loose = storedFile();
        assertEquals(404, download(VISITOR, loose), "a file no readable record holds was served");
        assertEquals(404, download(CLERK, loose));

        Map<String, Object> handle = storedFile();
        attachToANote("bob", handle);

        assertEquals(200, download(CLERK, handle), "the Clerk reads every note");
        assertEquals(200, download(BOB, handle), "bob owns the note");
        assertEquals(404, download(VISITOR, handle), "vic cannot read bob's note but got its file");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aRoleWithoutThePermissionNeitherUploadsNorDownloads(String storage) throws Exception {
        wire(storage, OPEN_MODEL, "scans", "image JSONB", (roles, operation) ->
                roles.stream().anyMatch(role -> role.equalsIgnoreCase("Editor")
                        || (role.equalsIgnoreCase("Auditor") && Set.of("READ", "LIST").contains(operation))));
        Map<String, Object> handle = storedFile();
        String id = UUID.randomUUID().toString();
        gateway.save(new ConceptWriteRequest("Scan", id, "acme",
                new LinkedHashMap<>(Map.of("id", id, "image", handle))), EDITOR);

        assertEquals(403, upload(AUDITOR, "/api/files/Scan/image", null), "a read-only role uploaded a file");
        assertEquals(200, upload(EDITOR, "/api/files/Scan/image", null));
        assertEquals(403, remove(AUDITOR, handle), "a read-only role deleted the file");
        assertEquals(200, download(AUDITOR, handle));
        assertEquals(404, download(OUTSIDER, handle), "a role that cannot read scans got a scan's file");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void theUploaderSeesTheirOwnFileBeforeTheRecordIsSaved(String storage) throws Exception {
        wire(storage);
        Map<String, Object> handle = new LinkedHashMap<>();
        assertEquals(200, upload(EDITOR, handle));

        assertEquals(200, download(EDITOR, handle), "the form's preview of the file just chosen");
        assertEquals(404, download(VISITOR, handle));
    }
}
