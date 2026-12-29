package com.finalexec.privacy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.collab.RecordComment;
import com.finalexec.collab.RecordCommentStore;
import com.finalexec.config.AppOwnerRule;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.concepts.ConceptGatewayOperation;
import com.npdev.kernel.concepts.ConceptGatewayRequestContext;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptSemanticDecision;
import com.npdev.kernel.concepts.ConfiguredConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.PersonalData;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.FileHandle;
import com.npdev.kernel.ports.FileStoreContract;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Anonymise a person's data: replaces the values the model marks {@code personal} in every record
 * about one person, takes away their login, and takes the same values out of the platform's own
 * stores. The records stay, so counts and sums do not change. See docs "Personal data".
 *
 * <p>Writes go to the store, not through the gateway: no lifecycle, event, flow or webhook runs.</p>
 */
@Service
public class PrivacyService {

    private static final Logger LOG = Logger.getLogger(PrivacyService.class.getName());

    /** A request this service will not carry out; {@code status} is the HTTP status it means. */
    public static final class Refused extends RuntimeException {
        private final int status;

        Refused(int status, String code) {
            super(code);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /** What no run can clear; the screen explains each code. */
    private static final List<String> CANNOT_REACH = List.of("server-logs", "backups", "exported-files",
            "sent-messages", "external-ai", "agent-memory", "browser-caches", "replaced-uploads",
            "unmarked-text", "unlinked-records");

    private record FileRef(String storeId, String key) {
    }

    private record Change(PrivacyPlanner.Reached row, Map<String, Object> values) {
    }

    /** Everything one request found out before it writes anything. */
    private static final class Job {
        PrivacyModel model;
        PrivacyPlanner planner;
        Logins logins;
        PrivacyPlanner.Reached picked;
        final Map<String, PrivacyPlanner.Reached> reached = new LinkedHashMap<>();
        List<Logins.Candidate> candidates;
        final List<Logins.Candidate> chosen = new ArrayList<>();
        final List<Change> changes = new ArrayList<>();
        Scrubber scrubber;
        final Map<String, String> aliases = new LinkedHashMap<>();
        boolean appOwner;
        final Map<String, Set<String>> reachedByConcept = new LinkedHashMap<>();
        final Map<String, Set<String>> personalFields = new LinkedHashMap<>();
        final Set<FileRef> files = new LinkedHashSet<>();
        final List<Map<String, Object>> failingInvariants = new ArrayList<>();
        final Map<String, Set<String>> unmarkedText = new LinkedHashMap<>();
        int waitingFlows;
    }

    private final ObjectProvider<ConceptStore> stores;
    private final ModelHolder modelHolder;
    private final ObjectProvider<DataSource> dataSources;
    private final ObjectProvider<PlatformTransactionManager> transactionManagers;
    private final ObjectProvider<FileStoreContract> fileStores;
    private final ObjectProvider<RecordCommentStore> commentStores;
    private final ObjectProvider<AuditLogStore> auditLogs;
    private final ObjectMapper json;
    private final Path importsRoot;
    private final Path erasureLog;

    public PrivacyService(ObjectProvider<ConceptStore> stores,
                          ModelHolder modelHolder,
                          ObjectProvider<DataSource> dataSources,
                          ObjectProvider<PlatformTransactionManager> transactionManagers,
                          ObjectProvider<FileStoreContract> fileStores,
                          ObjectProvider<RecordCommentStore> commentStores,
                          ObjectProvider<AuditLogStore> auditLogs,
                          ObjectMapper json,
                          @Value("${npdev.imports.dir:${user.dir}/data/imports}") String importsDirectory,
                          @Value("${npdev.privacy.dir:${user.dir}/data/privacy}") String privacyDirectory) {
        this.stores = stores;
        this.modelHolder = modelHolder;
        this.dataSources = dataSources;
        this.transactionManagers = transactionManagers;
        this.fileStores = fileStores;
        this.commentStores = commentStores;
        this.auditLogs = auditLogs;
        this.json = json;
        this.importsRoot = Path.of(importsDirectory);
        this.erasureLog = Path.of(privacyDirectory).resolve("erasures.jsonl");
    }

    /** What anonymising this record would do. Writes nothing. */
    public synchronized Map<String, Object> preview(ExecutionContext context, String concept, String id) {
        Job job = job(context, concept, id, null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("concept", job.picked.concept().getName());
        out.put("id", job.picked.record().id());
        out.put("records", counts(job));
        List<Map<String, Object>> logins = new ArrayList<>();
        for (Logins.Candidate login : job.candidates) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", login.id());
            one.put("username", login.username());
            one.put("linkedBy", login.linkedBy());
            one.put("ticked", login.ticked());
            one.put("refusal", login.refusal());
            logins.add(one);
        }
        out.put("logins", logins);
        out.put("unmarkedText", job.unmarkedText.entrySet().stream()
                .map(entry -> Map.of("concept", entry.getKey(), "fields", List.copyOf(entry.getValue())))
                .toList());
        out.put("failingInvariants", job.failingInvariants);
        out.put("files", job.files.size());
        out.put("waitingFlows", job.waitingFlows);
        return out;
    }

    /**
     * Carries it out. Order: files, then the database in one transaction, then the line that records it.
     * Running it again changes nothing.
     */
    public synchronized Map<String, Object> anonymise(ExecutionContext context, String concept, String id,
                                                      Collection<String> loginIds) {
        Job job = job(context, concept, id, loginIds == null ? List.of() : loginIds);
        String tenant = context.tenantId();
        ConceptStore store = store();

        int deleted = 0;
        int failed = 0;
        FileStoreContract files = fileStores.getIfAvailable();
        for (FileRef ref : job.files) {
            try {
                Objects.requireNonNull(files, "no file store").delete(
                        new FileHandle(ref.storeId(), ref.key(), "application/octet-stream", 0, "file"));
                deleted++;
            } catch (RuntimeException failure) {
                failed++;
                LOG.log(Level.WARNING, "anonymise: could not delete a stored file", failure);
            }
        }

        inTransaction(() -> {
            for (Change change : job.changes) {
                store.overwriteFields(tenant, change.row().concept().getName(), change.row().record().id(),
                        change.values());
            }
            for (Logins.Candidate login : job.chosen) {
                job.logins.remove(store, tenant, login);
            }
            clearUsernameFields(job, store, tenant);
            clearTracing(job, store, tenant);
            platform(job, tenant, PlatformStoreCleaner::clean);
        });

        deleteComments(job, tenant);
        new ImportRunScrubber(importsRoot, job.scrubber).clean(tenant);

        String date = Instant.now().toString();
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("date", date);
        receipt.put("concept", job.picked.concept().getName());
        receipt.put("id", job.picked.record().id());
        receipt.put("records", counts(job));
        receipt.put("loginsRemoved", job.chosen.size());
        receipt.put("filesDeleted", deleted);
        receipt.put("failedFiles", failed);
        List<String> cannotReach = new ArrayList<>(CANNOT_REACH);
        if (Files.isDirectory(importsRoot.resolve("inbox"))) {
            cannotReach.add("import-inbox");
        }
        if (dataSources.getIfAvailable() == null) {
            cannotReach.add("in-memory-logs");
        }
        receipt.put("cannotReach", cannotReach);
        record(context, job, receipt);
        return receipt;
    }

    // ---- finding out -----------------------------------------------------------------------------------------

    /** {@code requested} null means a preview: the ticked logins, and no refusal stops it. */
    private Job job(ExecutionContext context, String conceptName, String id, Collection<String> requested) {
        CompiledModel compiled = modelHolder.get();
        Job job = new Job();
        job.appOwner = AppOwnerRule.allows(context.roles(), context.tenantId(), "ADMIN");
        job.model = new PrivacyModel(compiled);
        CompiledConcept concept = job.model.concept(conceptName);
        if (concept == null) {
            throw new Refused(404, "unknownConcept");
        }
        job.planner = new PrivacyPlanner(job.model, store(), context.tenantId());
        job.picked = id == null ? null : job.planner.find(concept, id);
        if (job.picked == null) {
            throw new Refused(404, "unknownRecord");
        }
        if (PrivacyModel.personalValues(concept).isEmpty() && PrivacyModel.personalReference(concept) == null
                && !job.model.pointedAtByPersonalReference(concept)) {
            throw new Refused(422, "noPersonalData");
        }
        job.reached.putAll(job.planner.reach(job.picked));
        job.logins = new Logins(job.model, job.planner);
        job.candidates = job.logins.candidates(job.picked, job.reached, context.actorId());
        choose(job, requested);
        for (Logins.Candidate login : job.chosen) {
            job.planner.reach(login.user()).forEach(job.reached::putIfAbsent);
        }
        job.scrubber = new Scrubber(json);
        ConfiguredConceptGatewaySemanticPolicy policy = ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(compiled);
        for (PrivacyPlanner.Reached row : job.reached.values()) {
            replace(job, row, context, policy);
        }
        logins(job);
        List<FileRef> attachments = attachments(job, context.tenantId());
        keepFilesUsedElsewhere(job);
        job.files.addAll(attachments);
        return job;
    }

    private void choose(Job job, Collection<String> requested) {
        if (requested != null) {
            Set<String> known = new LinkedHashSet<>();
            job.candidates.forEach(login -> known.add(login.id()));
            if (!known.containsAll(requested)) {
                throw new Refused(422, "unknownLogin");
            }
        }
        for (Logins.Candidate login : job.candidates) {
            boolean wanted = "record".equals(login.linkedBy())
                    || (requested == null ? login.ticked() : requested.contains(login.id()));
            if (!wanted) {
                continue;
            }
            if ("ownLogin".equals(login.refusal())) {
                if (requested != null) {
                    throw new Refused(422, "ownLogin");
                }
                continue;
            }
            job.chosen.add(login);
        }
        Set<String> admins = job.logins.activeAdmins();
        Set<String> chosen = new LinkedHashSet<>();
        job.chosen.forEach(login -> chosen.add(login.id()));
        if (requested != null && !admins.isEmpty() && chosen.containsAll(admins)) {
            throw new Refused(422, "lastAdmin");
        }
    }

    /** One reached record: what its columns become, and which old values to hunt for elsewhere. */
    private void replace(Job job, PrivacyPlanner.Reached row, ExecutionContext context,
                         ConfiguredConceptGatewaySemanticPolicy policy) {
        CompiledConcept concept = row.concept();
        ConceptRecord record = row.record();
        Map<String, Object> data = record.data();
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, String> columns = new LinkedHashMap<>();
        for (CompiledField field : PrivacyModel.personalValues(concept)) {
            String name = field.getName();
            String type = job.model.type(field);
            Object old = data.get(name);
            String replacement = replacement(job.model, concept, field, record.id());
            columns.put(name, replacement);
            if (old == null || String.valueOf(old).isBlank() || done(concept, field, type, record.id(), old)) {
                continue;
            }
            values.put(name, replacement);
            if (type.equals("file")) {
                files(old, job);
            } else if ((type.equals("string") || type.equals("text")) && old instanceof String text) {
                job.scrubber.value(text, replacement);
            }
        }
        derive(job, row, context, policy, values, columns);

        String key = PrivacyModel.lower(concept.getName());
        job.reachedByConcept.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(record.id());
        Set<String> fields = job.personalFields.computeIfAbsent(key, ignored -> new LinkedHashSet<>());
        columns.keySet().forEach(name -> fields.add(name.toLowerCase(Locale.ROOT)));
        job.scrubber.record(record.id(), columns);

        for (CompiledField field : concept.getFields()) {
            String type = job.model.type(field);
            if (!field.isPersonal() && !field.isId() && !PrivacyModel.isReference(field)
                    && (type.equals("string") || type.equals("text")) && !columns.containsKey(field.getName())
                    && data.get(field.getName()) != null && !String.valueOf(data.get(field.getName())).isBlank()) {
                job.unmarkedText.computeIfAbsent(concept.getName(), ignored -> new LinkedHashSet<>())
                        .add(field.getName());
            }
        }
        if (!values.isEmpty()) {
            job.changes.add(new Change(row, values));
            invariants(job, row, context, policy, values);
        }
    }

    /** Derived values that were computed from a personal one are computed again. */
    private void derive(Job job, PrivacyPlanner.Reached row, ExecutionContext context,
                        ConfiguredConceptGatewaySemanticPolicy policy, Map<String, Object> values,
                        Map<String, String> columns) {
        CompiledConcept concept = row.concept();
        List<CompiledField> dependents = concept.getFields().stream().filter(field -> {
            String expression = field.getSchema() == null ? null : field.getSchema().getDerivedExpression();
            return expression != null && PrivacyModel.personalValues(concept).stream().anyMatch(personal ->
                    Pattern.compile("(?<![\\w$])" + Pattern.quote(personal.getName()) + "(?!\\w)")
                            .matcher(expression).find());
        }).toList();
        if (dependents.isEmpty()) {
            return;
        }
        Map<String, Object> next = new LinkedHashMap<>(row.record().data());
        next.putAll(values);
        dependents.forEach(field -> next.remove(field.getName()));
        ConceptRecord previous = new ConceptRecord(concept.getName(), row.record().id(), context.tenantId(), next, null);
        ConceptSemanticDecision decision = policy.applyDefaultsAndDerivedValues(new ConceptGatewayRequestContext(
                ConceptGatewayOperation.SAVE, concept.getName(), row.record().id(), context.tenantId(), next, context,
                Optional.of(previous)));
        for (CompiledField field : dependents) {
            String name = field.getName();
            Object old = row.record().data().get(name);
            Object derived = decision.derivedValuesApplied().contains(name) ? decision.data().get(name) : null;
            columns.put(name, derived == null ? null : String.valueOf(derived));
            if (!Objects.equals(PrivacyPlanner.text(old), PrivacyPlanner.text(derived))) {
                values.put(name, derived);
                if (old instanceof String text) {
                    job.scrubber.value(text, PrivacyPlanner.text(derived));
                }
            }
        }
    }

    private void invariants(Job job, PrivacyPlanner.Reached row, ExecutionContext context,
                            ConfiguredConceptGatewaySemanticPolicy policy, Map<String, Object> values) {
        Map<String, Object> next = new LinkedHashMap<>(row.record().data());
        next.putAll(values);
        // B33: an invariant may read a referenced record; without this it fails before and after, hiding a real break.
        ConceptGatewaySemanticPolicy.ParentRecordLookup parents = store()::findById;
        ConceptSemanticDecision before = evaluate(policy, parents, context, row, row.record().data());
        ConceptSemanticDecision after = evaluate(policy, parents, context, row, next);
        if (before.allowed() && !after.allowed()) {
            job.failingInvariants.add(Map.of("concept", row.concept().getName(), "id", row.record().id(),
                    "invariant", String.valueOf(after.details().get("invariant"))));
        }
    }

    private static ConceptSemanticDecision evaluate(ConfiguredConceptGatewaySemanticPolicy policy,
                                                    ConceptGatewaySemanticPolicy.ParentRecordLookup parents,
                                                    ExecutionContext context, PrivacyPlanner.Reached row,
                                                    Map<String, Object> data) {
        return policy.evaluateRuleProfiles(new ConceptGatewayRequestContext(ConceptGatewayOperation.SAVE,
                row.concept().getName(), row.record().id(), context.tenantId(), data, context,
                Optional.of(row.record())), List.of(), parents);
    }

    static String replacement(PrivacyModel model, CompiledConcept concept, CompiledField field, String id) {
        boolean needed = field.isRequired() || PrivacyModel.unique(concept, field);
        return switch (model.type(field)) {
            case "date" -> field.isRequired() ? "1900-01-01" : null;
            case "datetime" -> field.isRequired() ? "1900-01-01T00:00:00Z" : null;
            case "string", "text" -> needed
                    ? PersonalData.marker(concept.getName(), id, PrivacyModel.maxLength(field)) : null;
            default -> null;
        };
    }

    private static boolean done(CompiledConcept concept, CompiledField field, String type, String id, Object old) {
        return switch (type) {
            case "date", "datetime" -> field.isRequired() && String.valueOf(old).startsWith("1900-01-01");
            case "string", "text" -> PersonalData.isMarkerOf(field, concept.getName(), id, old);
            default -> false;
        };
    }

    /** The removed logins: the names they act under, and what their rows hold. */
    private void logins(Job job) {
        for (Logins.Candidate login : job.chosen) {
            CompiledConcept users = login.user().concept();
            CompiledField username = PrivacyModel.field(users, "username");
            String marker = PersonalData.marker(users.getName(), login.id(),
                    username == null ? null : PrivacyModel.maxLength(username));
            if (login.username() != null && !login.username().equals(marker)) {
                job.aliases.put(login.username(), marker);
            }
            for (PrivacyPlanner.Reached row : job.logins.belongings(login)) {
                String subject = PrivacyPlanner.text(row.record().data().get("providerSubject"));
                if (subject != null && !subject.isBlank()) {
                    job.aliases.put(subject, marker);
                    job.scrubber.value(subject, marker);
                }
                List<CompiledField> personal = PrivacyModel.personalValues(row.concept());
                if (!personal.isEmpty()) {
                    String key = PrivacyModel.lower(row.concept().getName());
                    job.reachedByConcept.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(row.record().id());
                    Set<String> fields = job.personalFields.computeIfAbsent(key, ignored -> new LinkedHashSet<>());
                    personal.forEach(field -> fields.add(field.getName().toLowerCase(Locale.ROOT)));
                }
            }
        }
    }

    /** Comment attachments, older values the platform still shows, and flows waiting on the person. */
    private List<FileRef> attachments(Job job, String tenantId) {
        List<FileRef> attachments = new ArrayList<>();
        platform(job, tenantId, cleaner -> {
            cleaner.survey().forEach(ref -> attachments.add(new FileRef(ref.storeId(), ref.key())));
            job.waitingFlows = cleaner.waitingFlows();
        });
        RecordCommentStore comments = commentStores.getIfAvailable();
        if (comments != null) {
            for (PrivacyPlanner.Reached row : job.reached.values()) {
                for (RecordComment comment : comments.list(tenantId, row.concept().getName(), row.record().id(), 1000)) {
                    com.finalexec.collab.AttachmentRef.parse(comment.fileJson())
                            .ifPresent(ref -> attachments.add(new FileRef(ref.storeId(), ref.key())));
                }
            }
        }
        return attachments;
    }

    private void files(Object value, Job job) {
        if (value instanceof Map<?, ?> map) {
            Object storeId = map.get("storeId");
            Object key = map.get("key");
            if (storeId != null && key != null) {
                job.files.add(new FileRef(String.valueOf(storeId), String.valueOf(key)));
            }
            if (map.get("originalName") != null) {
                job.scrubber.value(String.valueOf(map.get("originalName")), null);
            }
        } else if (value instanceof Collection<?> many) {
            many.forEach(one -> files(one, job));
        } else if (value instanceof JsonNode node) {
            files(json.convertValue(node, Object.class), job);
        } else if (value instanceof String text && (text.startsWith("{") || text.startsWith("["))) {
            try {
                files(json.readValue(text, Object.class), job);
            } catch (JsonProcessingException notAHandle) {
                LOG.log(Level.FINE, "anonymise: a file value is not a handle", notAHandle);
            }
        }
    }

    /** A file another record still points at is that record's too. */
    private void keepFilesUsedElsewhere(Job job) {
        if (job.files.isEmpty()) {
            return;
        }
        Job others = new Job();
        others.scrubber = new Scrubber(json);
        for (CompiledConcept concept : job.model.concepts()) {
            List<CompiledField> fileFields = concept.getFields().stream()
                    .filter(field -> job.model.type(field).equals("file")).toList();
            if (fileFields.isEmpty()) {
                continue;
            }
            for (PrivacyPlanner.Reached row : job.planner.rows(concept)) {
                if (!job.reached.containsKey(PrivacyPlanner.key(concept.getName(), row.record().id()))) {
                    fileFields.forEach(field -> files(row.record().data().get(field.getName()), others));
                }
            }
        }
        job.files.removeAll(others.files);
    }

    // ---- writing ----------------------------------------------------------------------------------------------

    /** Fields the platform fills with a username, or compares with it, on any record. */
    private static void clearUsernameFields(Job job, ConceptStore store, String tenantId) {
        if (job.aliases.isEmpty()) {
            return;
        }
        for (CompiledConcept concept : job.model.concepts()) {
            Set<String> names = PrivacyModel.usernameFields(concept);
            if (names.isEmpty()) {
                continue;
            }
            for (PrivacyPlanner.Reached row : job.planner.rows(concept)) {
                Map<String, Object> values = new LinkedHashMap<>();
                for (String name : names) {
                    String marker = job.aliases.get(PrivacyPlanner.text(row.record().data().get(name)));
                    if (marker != null) {
                        values.put(name, marker);
                    }
                }
                if (!values.isEmpty()) {
                    store.overwriteFields(tenantId, concept.getName(), row.record().id(), values);
                }
            }
        }
    }

    /** The tracing pack's entries are a log kept as records. */
    private static void clearTracing(Job job, ConceptStore store, String tenantId) {
        for (CompiledConcept concept : job.model.concepts()) {
            if (!PrivacyModel.isPack(concept, "tracing")) {
                continue;
            }
            for (PrivacyPlanner.Reached row : job.planner.rows(concept)) {
                Map<String, Object> values = new LinkedHashMap<>();
                for (CompiledField field : concept.getFields()) {
                    if (field.isId() || !(row.record().data().get(field.getName()) instanceof String text)
                            || !"string".equals(job.model.type(field))) {
                        continue;
                    }
                    String next = job.aliases.containsKey(text) ? job.aliases.get(text) : job.scrubber.text(text);
                    if (!next.equals(text)) {
                        values.put(field.getName(), next);
                    }
                }
                if (!values.isEmpty()) {
                    store.overwriteFields(tenantId, concept.getName(), row.record().id(), values);
                }
            }
        }
    }

    private interface PlatformWork {
        void run(PlatformStoreCleaner cleaner) throws SQLException;
    }

    /** Runs on the application's own database, inside the current transaction when there is one. */
    private void platform(Job job, String tenantId, PlatformWork work) {
        DataSource dataSource = dataSources.getIfAvailable();
        if (dataSource == null) {
            return;
        }
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            work.run(new PlatformStoreCleaner(connection, tenantId, job.scrubber, job.aliases,
                    job.reachedByConcept, job.personalFields, job.appOwner));
        } catch (SQLException exception) {
            throw new IllegalStateException("anonymise: the platform tables could not be cleared", exception);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private void inTransaction(Runnable work) {
        PlatformTransactionManager manager = transactionManagers.getIfAvailable();
        if (manager == null) {
            work.run();
            return;
        }
        new TransactionTemplate(manager).executeWithoutResult(status -> work.run());
    }

    private void deleteComments(Job job, String tenantId) {
        RecordCommentStore comments = commentStores.getIfAvailable();
        if (comments == null) {
            return;
        }
        long now = System.currentTimeMillis();
        for (PrivacyPlanner.Reached row : job.reached.values()) {
            for (RecordComment comment : comments.list(tenantId, row.concept().getName(), row.record().id(), 1000)) {
                if (!comment.isDeleted()) {
                    comments.softDelete(tenantId, comment.id(), now);
                }
            }
        }
    }

    // ---- reporting -------------------------------------------------------------------------------------------

    private static List<Map<String, Object>> counts(Job job) {
        Map<String, int[]> counts = new LinkedHashMap<>();
        for (PrivacyPlanner.Reached row : job.reached.values()) {
            counts.computeIfAbsent(row.concept().getName(), ignored -> new int[2])[row.live() ? 0 : 1]++;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        counts.forEach((concept, count) -> {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("concept", concept);
            one.put("live", count[0]);
            one.put("trashed", count[1]);
            out.add(one);
        });
        return out;
    }

    /** Ids and dates only: after a restore from a backup, this says what to anonymise again. */
    private void record(ExecutionContext context, Job job, Map<String, Object> receipt) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("date", receipt.get("date"));
        line.put("tenantId", context.tenantId());
        line.put("concept", receipt.get("concept"));
        line.put("id", receipt.get("id"));
        line.put("logins", job.chosen.stream().map(Logins.Candidate::id).toList());
        try {
            Files.createDirectories(erasureLog.getParent());
            Files.writeString(erasureLog, json.writeValueAsString(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException exception) {
            throw new UncheckedIOException("the data was anonymised, but " + erasureLog + " could not be written",
                    exception);
        }
        AuditLogStore audit = auditLogs.getIfAvailable();
        if (audit != null) {
            audit.append(AuditRecord.create(context.tenantId(), context.actorId(),
                    context.roles(), "privacy.anonymise",
                    String.valueOf(receipt.get("concept")).toUpperCase(Locale.ROOT),
                    String.valueOf(receipt.get("id")), "SUCCESS", null, Map.of(),
                    Map.of("logins", String.valueOf(job.chosen.size()),
                            "filesDeleted", String.valueOf(receipt.get("filesDeleted")),
                            "failedFiles", String.valueOf(receipt.get("failedFiles")))));
        }
    }

    private ConceptStore store() {
        ConceptStore store = stores.getIfAvailable();
        if (store == null) {
            throw new IllegalStateException("this app has no record store");
        }
        return store;
    }
}
