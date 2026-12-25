package com.npdev.generator.dbconfig;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledContext;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledIndex;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledPanel;
import com.npdev.dsl.v1.compiled.CompiledPanelDataSource;
import com.npdev.dsl.v1.compiled.CompiledQuery;
import com.npdev.dsl.v1.compiled.CompiledSchema;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;
import com.npdev.dsl.v1.compiled.SqlTypeSupport;
import com.npdev.generator.bonds.BondModelSupport;
import com.npdev.generator.bonds.BondModelSupport.Bond;
import com.npdev.generator.bonds.BondModelSupport.Cardinality;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.StorageCapability;
import com.npdev.kernel.dbschema.InternalColumnDefinition;
import com.npdev.kernel.dbschema.InternalColumnType;
import com.npdev.kernel.dbschema.InternalIndexDefinition;
import com.npdev.kernel.dbschema.InternalTableDefinition;
import com.npdev.kernel.dbschema.NpdevInternalTables;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class SchemaRealizationEmitter {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    /**
     * PORT-1: where NPDev's internal-table definitions live, as a path INSIDE THE PLATFORM REPO.
     *
     * <p>A constant, because the answer is one. The previous version walked the definition file's
     * ancestors probing for {@code <x>/NPDev_General/NPDevKernel/...} and then {@code
     * <x>/NPDevKernel/...} and returned an absolute directory -- which meant the manifest a user
     * receives named a checkout on the author's disk, and which keyed on a directory NAME in exactly
     * the way REG-144 removed from eleven other sites (GitHub checks this repo out as
     * {@code NPDevGeneral}, so the first probe never matched there anyway).
     */
    private static final String INTERNAL_SCHEMA_SOURCE_PACKAGE =
            "NPDevKernel/kernel/src/main/java/com/npdev/kernel/dbschema";

    public void emit(CompiledModel model, Path outRoot, GeneratedDatabasePlan plan, Path modelSourcePath) throws Exception {
        emit(model, outRoot, plan, modelSourcePath, List.of());
    }

    /**
     * LNCH-1 P6 (task 6.3): {@code migrationPlanItemStableStrings} is the destructive-item stable
     * strings from a {@code com.npdev.generator.schemaevolution.MigrationPlan} computed THIS
     * generation pass (via {@code GeneratorMain}'s optional {@code --previous-compiled-model} /
     * {@code --migration-plan-out} flags), or an empty list when no plan was computed this pass
     * (the ordinary case -- existing callers using the 4-arg {@link #emit} overload above see zero
     * behavior change: an empty list serializes identically to "absent" as far as
     * {@code SchemaLifecycleExecutor}'s manifest reader is concerned). Threaded into the manifest so
     * the runtime executor can print BOTH "what the plan expected" and "what it found live at boot"
     * when they disagree (see {@code SchemaLifecycleExecutor}'s agreement-check enrichment).
     */
    public void emit(
            CompiledModel model,
            Path outRoot,
            GeneratedDatabasePlan plan,
            Path modelSourcePath,
            List<String> migrationPlanItemStableStrings
    ) throws Exception {
        emit(model, outRoot, plan, modelSourcePath, migrationPlanItemStableStrings, null);
    }

    /**
     * LNCH-1 P6 (task 6.2b): {@code destructiveAcknowledgmentToken} is {@code GeneratorMain}'s new,
     * optional {@code --destructiveAcknowledgment} CLI flag value, written verbatim into the
     * manifest's {@code destructiveAcknowledgment} key -- the value {@code SchemaLifecycleExecutor}'s
     * Phase 4 destructive-path token check reads at boot (that field existed on {@code SchemaManifest}
     * since Phase 4, and {@code SchemaLifecycleExecutor#loadManifest} already parses this exact key,
     * but nothing generator-side ever WROTE a real value into it until this flag -- confirmed by
     * grepping this class for {@code destructiveAcknowledgment} before this change: no match). {@code null}
     * or blank is written as {@code ""}, matching the manifest shape every prior phase already
     * produced (the 5-arg overload above delegates here with {@code null} -- zero behavior change
     * for every existing caller).
     */
    public void emit(
            CompiledModel model,
            Path outRoot,
            GeneratedDatabasePlan plan,
            Path modelSourcePath,
            List<String> migrationPlanItemStableStrings,
            String destructiveAcknowledgmentToken
    ) throws Exception {
        if (outRoot == null || plan == null) {
            return;
        }
        Path resourcesRoot = outRoot.resolve("src").resolve("main").resolve("resources");
        Files.createDirectories(resourcesRoot);
        emitSchemaArtifacts(model, resourcesRoot, plan);
        emitManifest(model, resourcesRoot, plan, modelSourcePath,
                migrationPlanItemStableStrings == null ? List.of() : migrationPlanItemStableStrings,
                destructiveAcknowledgmentToken == null ? "" : destructiveAcknowledgmentToken.trim());
        emitApplicationProperties(resourcesRoot, plan);
    }

    private static void emitSchemaArtifacts(CompiledModel model, Path resourcesRoot, GeneratedDatabasePlan plan) throws Exception {
        Path schemaDir = resourcesRoot.resolve("db").resolve("schema-realization");
        Files.createDirectories(schemaDir);
        if (!plan.jdbc()) {
            Files.writeString(
                    schemaDir.resolve("in-memory-logical-stores.json"),
                    OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(storeMetadata(model, plan)) + System.lineSeparator(),
                    StandardCharsets.UTF_8
            );
            return;
        }

        ReferentialActions actions = ReferentialActions.plan(model, plan.engine());
        for (String note : plan.createBusinessTables() ? actions.notes() : List.<String>of()) {
            System.out.println("npdev generate app: WARNING -- " + note + ".");
        }
        StringBuilder sql = new StringBuilder();
        sql.append("-- NPDev schema realization\n");
        sql.append("-- Engine: ").append(plan.engine().externalName()).append("\n");
        sql.append("-- Schema fingerprint: ").append(plan.schemaFingerprint()).append("\n\n");
        if (plan.createInternalTables()) {
            for (InternalTableDefinition table : NpdevInternalTables.all()) {
                appendTable(sql, table, plan.engine());
            }
        }
        if (plan.createBusinessTables()) {
            Map<String, CompiledConcept> conceptsByName = BondModelSupport.conceptsByName(model);
            for (CompiledConcept concept : model.getConcepts()) {
                validateNoReservedColumnCollision(concept);
            }
            // LNCH-6: the fields a compiled panel/query filters, sorts, or joins children by get a
            // tenant-composite secondary index, so the LNCH-5 SQL push-down uses index scans instead
            // of sequential scans on large tables.
            Map<String, Set<String>> implicitIndexFields = collectImplicitIndexFields(model);
            for (CompiledConcept concept : model.getConcepts()) {
                appendBusinessTable(sql, concept, plan.engine(), conceptsByName,
                        implicitIndexFields.getOrDefault(concept.getName().toLowerCase(Locale.ROOT), Set.of()));
            }
            appendBonds(sql, model, plan.engine(), actions);
        }
        Files.writeString(schemaDir.resolve("V1__npdev_schema_realization.sql"), sql.toString(), StandardCharsets.UTF_8);

        if (plan.createBusinessTables() || plan.createInternalTables()) {
            StringBuilder additive = new StringBuilder();
            additive.append("-- NPDev safe-additive schema columns (Flyway repeatable migration)\n");
            // The engine, in the header, for the same reason V1 carries it: since STOR-5 this
            // script's DDL is engine-SPECIFIC, so anything reading it back -- a reviewer, or
            // check-emitted-sql-portability.py -- has to know which engine to judge it against.
            // Without this line the linter fell back to judging it against every engine and reported
            // problems that cannot happen.
            additive.append("-- Engine: ").append(plan.engine().externalName()).append("\n");
            additive.append("-- Adds new non-bond columns to already-existing tables (internal + business) without\n");
            additive.append("-- destructive recreation, and self-heals a business OR internal table (or bond\n");
            additive.append("-- junction table) that doesn't exist yet on this database -- CREATE TABLE IF NOT\n");
            additive.append("-- EXISTS is a no-op the instant it does (REG-40 tactical hotfix, extended to internal\n");
            additive.append("-- tables by REG-193 once the platform itself started growing that set post-deploy).\n");
            additive.append("-- Column/table removal and type changes remain structural changes handled by the\n");
            additive.append("-- schema-fingerprint destructive-recreate path.\n\n");

            // Ordering rule (REG-40 tactical hotfix): all CREATE TABLE blocks -> all ADD COLUMN
            // blocks -> all constraint blocks. A brand-new table must exist before its additive
            // columns run against it, and a bond FK must come after both endpoint tables exist --
            // which this ordering guarantees regardless of which tables/columns are actually new.

            // 1. CREATE TABLE IF NOT EXISTS blocks (internal tables, then business tables, then their
            // bond junction tables). REG-193: internal tables' shape-only half moved here so a
            // platform-added internal table self-heals onto an already-migrated database exactly like
            // a platform-added business table already did -- see appendTableShape's javadoc for why
            // this must stay shape-only (no indexes) and run before section 2/3 below.
            if (plan.createInternalTables()) {
                for (InternalTableDefinition table : NpdevInternalTables.all()) {
                    appendTableShape(additive, table, plan.engine());
                }
            }
            if (plan.createBusinessTables()) {
                Map<String, CompiledConcept> conceptsByName = BondModelSupport.conceptsByName(model);
                for (CompiledConcept concept : model.getConcepts()) {
                    appendBusinessTableShape(additive, concept, plan.engine(), conceptsByName);
                }
                appendJunctionTableShapes(additive, model, plan.engine());
            }

            // 2. ADD COLUMN blocks.
            // Internal tables previously had NO column-evolution path at all -- appendTable() only ever
            // emits CREATE TABLE IF NOT EXISTS, which is a no-op the instant the table already exists.
            // A new column added to an internal table definition (e.g. NpdevTenantTable) would silently
            // never reach an already-booted app's database. Mirrors the business-table additive path,
            // including its "downgrade a required-but-undefaulted column to nullable" safety net.
            if (plan.createInternalTables()) {
                for (InternalTableDefinition table : NpdevInternalTables.all()) {
                    appendInternalTableAdditiveColumns(additive, table, plan.engine());
                }
            }
            if (plan.createBusinessTables()) {
                Map<String, CompiledConcept> conceptsByName = BondModelSupport.conceptsByName(model);
                for (CompiledConcept concept : model.getConcepts()) {
                    appendAdditiveColumns(additive, concept, plan.engine(), conceptsByName, actions);
                }
            }

            // 3. Constraint/index blocks (internal-table indexes, then business unique/secondary/
            // explicit indexes, then bond FKs).
            if (plan.createInternalTables()) {
                for (InternalTableDefinition table : NpdevInternalTables.all()) {
                    appendInternalTableAdditiveIndexes(additive, table, plan.engine());
                }
            }
            if (plan.createBusinessTables()) {
                Map<String, CompiledConcept> conceptsByName = BondModelSupport.conceptsByName(model);
                Map<String, Set<String>> implicitIndexFields = collectImplicitIndexFields(model);
                for (CompiledConcept concept : model.getConcepts()) {
                    appendBusinessTableConstraints(additive, concept, plan.engine(), conceptsByName,
                            implicitIndexFields.getOrDefault(concept.getName().toLowerCase(Locale.ROOT), Set.of()));
                }
                appendBondConstraints(additive, model, plan.engine(), actions);
            }

            Files.writeString(schemaDir.resolve("R__npdev_schema_additive_columns.sql"), additive.toString(), StandardCharsets.UTF_8);
        }
    }

    private static void appendInternalTableAdditiveColumns(StringBuilder sql, InternalTableDefinition table, DatabaseEngine engine) {
        Set<String> keyed = keyedColumnsOf(table);
        for (InternalColumnDefinition column : table.columns()) {
            StringBuilder alter = new StringBuilder("ALTER TABLE ").append(sqlId(engine, table.name()))
                    .append(" ADD COLUMN ").append(sqlId(engine, column.name())).append(" ")
                    .append(renderInternalType(column.type(), engine, keyed.contains(column.name()),
                            !column.defaultExpression().isBlank()));
            if (!column.defaultExpression().isBlank()) {
                alter.append(" DEFAULT ").append(column.defaultExpression());
            } else if (column.required()) {
                // The note follows the statement rather than being spliced into it: the guarded form
                // is a WRAPPER on two engines, so a comment appended mid-statement would land inside
                // an IF block on SQL Server and swallow whatever came after it on the same line.
                alter.append(";");
                appendGuardedAddColumn(sql, engine, table.name(), column.name(), alter.toString());
                sql.append("-- NOTE: '").append(column.name()).append("' on ").append(table.name())
                        .append(" is required but added nullable here (no default declared); ")
                        .append("existing rows will have NULL until backfilled\n");
                continue;
            }
            alter.append(";");
            appendGuardedAddColumn(sql, engine, table.name(), column.name(), alter.toString());
        }
        sql.append("\n");
    }

    /**
     * R8c (RUN-2's resume-claim mechanism): the additive-migration counterpart of {@link
     * #appendInternalTableAdditiveColumns}, for INDEXES. Internal tables previously had a column
     * evolution path but no index one -- {@link #appendTable} only ever emits an internal table's
     * indexes inside V1__, the fresh-database-only migration (Flyway runs a versioned migration
     * like V1__ exactly once per checksum), so a database that already ran V1__ before a new index
     * was added to an internal table's definition would never see that index land. This was exactly
     * the "internal-table indexes have no additive-migration path" gap the R8c card named as its
     * blocker: a claim mechanism needs an index on its eligibility predicate to avoid a full-table
     * scan on every resume-poll cycle, and until this method existed there was no way to ship that
     * index to an app that had already been deployed before the claim columns were added.
     *
     * <p>The primitive this needed already existed and needed no new work: {@link
     * #appendGuardedCreateIndex} (via {@code SqlDialect#guardedCreateIndex}) is idempotent on all
     * four engines and was already exercised for BUSINESS-table indexes in this very same
     * repeatable migration (see {@link #appendBusinessTableConstraints}) -- internal tables were
     * simply never wired to call it. Like {@link #appendInternalTableAdditiveColumns}, this blasts
     * every declared index unconditionally into the repeatable migration on every boot; each
     * dialect's guard (a catalog existence check) makes an already-present index a no-op rather
     * than a failure, so this needs no diff against what the live database already has.
     */
    private static void appendInternalTableAdditiveIndexes(StringBuilder sql, InternalTableDefinition table, DatabaseEngine engine) {
        for (InternalIndexDefinition index : table.indexes()) {
            StringBuilder createIndex = new StringBuilder("CREATE ")
                    .append(index.unique() ? "UNIQUE " : "")
                    .append("INDEX ")
                    .append(index.name())
                    .append(" ON ")
                    .append(table.name())
                    .append(" (")
                    .append(String.join(", ", index.columns()))
                    .append(");");
            appendGuardedCreateIndex(sql, engine, index.name(), table.name(), createIndex.toString());
        }
        sql.append("\n");
    }

    /**
     * Adds new columns to an already-existing business table (LNCH-1 P5 (5.3): now including
     * nullable bond/FK columns, see {@link #isAdditiveEligible}). Always nullable at the SQL level,
     * even if the field is required by the model -- so this migration itself never breaks on
     * existing rows. On the SAME boot, AFTER this repeatable migration has added the column
     * (nullable), {@code SchemaLifecycleExecutor}'s {@code afterMigrate} step (LNCH-1 Phase 5;
     * enforcement consolidated to that single call site by remediation R2) backfills a required
     * column with its declared literal default and tightens it to NOT NULL (its own
     * {@code ADD COLUMN IF NOT EXISTS} is then a no-op, since this migration already added the
     * column); a required field with no literal default refuses the boot at that same
     * post-migration enforcement step. This holds on every upgrade boot regardless of what else the
     * upgrade contains, including one that also carries an acknowledged destructive item. Narrowing
     * type changes and column/table removal remain structural changes that go through the
     * schema-fingerprint destructive-recreate path instead.
     */
    private static void appendAdditiveColumns(StringBuilder sql, CompiledConcept concept, DatabaseEngine engine,
            Map<String, CompiledConcept> conceptsByName, ReferentialActions actions) {
        String table = SqlIdentifierSupport.tableName(concept);
        // DEFAULT 'default' backfills pre-existing rows when tenant_id is added to a table in place
        // (the safe-additive path). Without it, an in-place upgrade would leave legacy rows NULL and
        // every tenant-scoped read (WHERE tenant_id = ?) would silently make all existing data
        // unreachable. The DB-level DEFAULT also guards the kernel-injected-synthetic-column class of
        // bug, mirroring how 'version BIGINT NOT NULL DEFAULT 0' is handled.
        appendGuardedAddColumn(sql, engine, table, "tenant_id",
                "ALTER TABLE " + sqlId(engine, table) + " ADD COLUMN tenant_id "
                        + renderType("VARCHAR(120)", engine) + " DEFAULT 'default';");
        // LNCH-16: same in-place-upgrade reasoning as tenant_id above -- DEFAULT 0 backfills
        // pre-existing rows so JdbcBusinessConceptStore's row_version-aware save path (gated on
        // TableColumns#has("row_version")) works the moment this column lands, no separate
        // migration step needed.
        appendGuardedAddColumn(sql, engine, table, "row_version",
                "ALTER TABLE " + sqlId(engine, table) + " ADD COLUMN row_version "
                        + renderType("BIGINT", engine) + " DEFAULT 0;");
        // LNCH-1 T2 (finding T-B2): 'version' is added here for exactly the same reason, and with
        // exactly the same type and default, as row_version above. Before this it was the one column
        // fullColumnNames DECLARED but additiveColumnNames never marked additive, so no migration
        // could ever add it to an existing table: a table missing it produced an UNKNOWN delta item,
        // and since closeout C1 an UNKNOWN REFUSES the boot unless an itemized token authorizing a
        // whole-schema wipe is supplied. A missing platform column now self-heals instead.
        appendGuardedAddColumn(sql, engine, table, "version",
                "ALTER TABLE " + sqlId(engine, table) + " ADD COLUMN version "
                        + renderType("BIGINT", engine) + " DEFAULT 0;");
        // R5.4 (REG-193's own lesson applied on arrival, not found the hard way a second time): a
        // concept that turns on softDelete: true AFTER an app's first deployment must still reach an
        // ALREADY-MIGRATED database -- this repeatable migration (unlike V1__, which only ever runs
        // once, against a virgin schema) is what makes that true. No DEFAULT: unlike tenant_id/
        // row_version/version above, NULL ("live") is deleted_at's own correct backfill for every
        // pre-existing row -- there is nothing to migrate a row's soft-delete state FROM.
        if (concept.isSoftDelete()) {
            appendGuardedAddColumn(sql, engine, table, "deleted_at",
                    "ALTER TABLE " + sqlId(engine, table) + " ADD COLUMN deleted_at "
                            + renderType("TIMESTAMP WITH TIME ZONE", engine) + ";");
        }
        // DELIBERATE ASYMMETRY (LNCH-1 T2, do not "fix" by adding NOT NULL here): the three platform
        // columns above are emitted with a DEFAULT but WITHOUT NOT NULL, while appendBusinessTable's
        // fresh CREATE TABLE emits them NOT NULL DEFAULT. Adding NOT NULL to an ADD COLUMN against a
        // table that already has rows is engine-dependent and fragile (the constraint is evaluated
        // before the default is applied on some engines). The two shapes CONVERGE instead:
        // SchemaLifecycleExecutor#tightenPlatformColumns (LNCH-1 T1, finding T-B1) runs on the
        // following boot, backfills any NULLs to these same defaults, and restores NOT NULL.
        for (CompiledField field : concept.getFields()) {
            if (!isAdditiveEligible(concept, field, conceptsByName)) {
                continue;
            }
            String column = SqlIdentifierSupport.columnName(field);
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            // A bond column takes the bound anchor's SQL type (matches appendBusinessTable's
            // fresh-CREATE handling), not the reference default (UUID).
            String sqlType = bond.isPresent() ? bond.get().effectiveSqlType() : SqlTypeSupport.sqlType(field);
            appendGuardedAddColumn(sql, engine, table, column,
                    "ALTER TABLE " + sqlId(engine, table) + " ADD COLUMN " + sqlId(engine, column) + " "
                            + renderType(sqlType, engine) + ";");
            if (field.isRequired()) {
                CompiledSchema schema = field.getSchema();
                Object literalDefault = schema == null ? null : schema.getDefaultValue();
                if (literalDefault != null) {
                    sql.append("-- NOTE: '").append(column).append("' is required by the model and declares a ")
                            .append("literal default; NPDev's schema-lifecycle executor backfills existing NULL ")
                            .append("rows to that default and enforces NOT NULL after this migration runs, on the ")
                            .append("same boot (LNCH-1 Phase 5; single afterMigrate call site per remediation R2).\n");
                } else {
                    sql.append("-- NOTE: '").append(column).append("' is required by the model but no literal ")
                            .append("default is declared; boot refuses (after this migration runs) until one is ")
                            .append("added or the field is made optional (LNCH-1 Phase 5; remediation R2).\n");
                }
            }
            if (bond.isPresent()) {
                // LNCH-1 P5 (5.3): appendBonds() only emits FK constraints as part of the fresh
                // CREATE TABLE path (V1__) -- a nullable bond column added here to an
                // ALREADY-EXISTING table needs its own FK constraint, or it is just a plain column
                // with no referential integrity.
                Bond resolvedBond = bond.get();
                String constraint = truncate(bondConstraintPrefix(resolvedBond) + table + "_" + column);
                String constraintSql = "ALTER TABLE " + sqlId(engine, table)
                        + " ADD CONSTRAINT " + constraint
                        + " FOREIGN KEY (" + String.join(", ", sqlIds(engine, bondSourceColumns(resolvedBond, column))) + ")"
                        + " REFERENCES " + sqlId(engine, resolvedBond.targetTable())
                        + " (" + String.join(", ", sqlIds(engine, bondTargetColumns(resolvedBond))) + ")"
                        + actions.clause(resolvedBond);
                sql.append(addConstraintIfMissing(engine, table, constraint, constraintSql));
            }
        }
        sql.append("\n");
    }

    /**
     * LNCH-1 P5 (5.3): a non-bond field is always additive-eligible (unchanged). A bond/FK field is
     * additive-eligible only when it is NOT required -- an FK column permits NULLs, so a nullable
     * bond can be added to an existing table exactly like any other nullable field (with its own FK
     * constraint, see {@link #appendAdditiveColumns}). A REQUIRED bond has no literal-default
     * backfill possible in v1 (a bond's "default" would have to reference an existing row's actual
     * key, out of scope), so it stays additive-INeligible; {@code SchemaLifecycleExecutor}
     * (LNCH-1 Phase 5) intercepts that case with a dedicated, itemized refusal instead of letting it
     * fall into the destructive path's generic UNKNOWN bucket. A many-to-many bond has no scalar
     * column at all (its membership lives in a junction table) and is never additive-eligible,
     * regardless of required-ness.
     */
    private static boolean isAdditiveEligible(CompiledConcept concept, CompiledField field,
            Map<String, CompiledConcept> conceptsByName) {
        Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
        if (bond.isEmpty()) {
            return true;
        }
        if (bond.get().cardinality() == Cardinality.MANY_TO_MANY) {
            return false;
        }
        return !field.isRequired();
    }

    private static void appendTable(StringBuilder sql, InternalTableDefinition table, DatabaseEngine engine) {
        appendTableShape(sql, table, engine);
        for (InternalIndexDefinition index : table.indexes()) {
            StringBuilder createIndex = new StringBuilder("CREATE ")
                    .append(index.unique() ? "UNIQUE " : "")
                    .append("INDEX ")
                    .append(index.name())
                    .append(" ON ")
                    .append(table.name())
                    .append(" (")
                    .append(String.join(", ", index.columns()))
                    .append(");");
            appendGuardedCreateIndex(sql, engine, index.name(), table.name(), createIndex.toString());
        }
        sql.append("\n");
    }

    /**
     * REG-193: the CREATE-TABLE-only half of {@link #appendTable}, split out so the R__ repeatable
     * migration can self-heal a platform-added internal table that does not exist yet on an
     * already-migrated database -- mirroring exactly how {@link #appendBusinessTableShape} is the
     * shape-only half of {@link #appendBusinessTable} for business tables (REG-40 tactical hotfix).
     * {@link #appendTable} (V1, fresh-database-only) still calls this immediately followed by index
     * emission, in the same order as before this split -- V1's output is unchanged.
     *
     * <p>Indexes are deliberately NOT emitted here: {@link #appendInternalTableAdditiveIndexes}
     * already emits every internal table's indexes in R__ section 3 (after the additive-column
     * section), so calling {@link #appendTable}'s combined shape+index form from R__ section 1 would
     * (a) duplicate index emission and (b) run an index over a newly added internal column before
     * the additive-column section that adds it has run -- the exact ordering hazard REG-193's own
     * diagnosis named.
     */
    private static void appendTableShape(StringBuilder sql, InternalTableDefinition table, DatabaseEngine engine) {
        // Platform tables carry platform-chosen names, so nothing here is reserved today and this
        // emits byte-identically. It goes through sqlId anyway so the rule is uniform -- EVERY
        // identifier that reaches emitted SQL asks the dialect -- rather than a rule with an
        // exemption someone later has to remember.
        StringBuilder create = new StringBuilder("CREATE TABLE ")
                .append(sqlId(engine, table.name())).append(" (\n");
        Set<String> keyed = keyedColumnsOf(table);
        List<String> lines = new ArrayList<>();
        for (InternalColumnDefinition column : table.columns()) {
            StringBuilder line = new StringBuilder("  ")
                    .append(sqlId(engine, column.name()))
                    .append(" ")
                    .append(renderInternalType(column.type(), engine, keyed.contains(column.name()),
                            !column.defaultExpression().isBlank()));
            if (column.required()) {
                line.append(" NOT NULL");
            }
            if (!column.defaultExpression().isBlank()) {
                line.append(" DEFAULT ").append(column.defaultExpression());
            }
            lines.add(line.toString());
        }
        lines.add("  PRIMARY KEY (" + String.join(", ", table.primaryKey().columns()) + ")");
        create.append(String.join(",\n", lines)).append("\n);");
        appendGuardedCreateTable(sql, engine, table.name(), create.toString());
    }

    // "version" and "tenant_id" are platform-reserved business-table columns: every generated
    // entity gets them implicitly (optimistic concurrency; tenant isolation), regardless of what
    // the model declares. A model field whose column name collides with one of these (e.g. a
    // hand-modeled "tenantId" reference field, as in a pre-platform-tenancy multi-tenant sample)
    // would otherwise silently produce a CREATE TABLE with the same column listed twice -- invalid
    // SQL that fails at the database, not at generation time where the error is actually
    // diagnosable. Fail fast here instead, with a message that tells the model author what to do.
    // REG-64/F10: this guard alone wasn't enough -- it runs downstream of Java compilation, so a
    // colliding field produced a bare javac "duplicate field" error before ever reaching here.
    // Extracted to ReservedColumnNames so EntityEmitter can run the identical check first. Kept
    // here too, unchanged, as defence in depth.
    private static void validateNoReservedColumnCollision(CompiledConcept concept) {
        ReservedColumnNames.validateNoCollision(concept);
    }

    private static void appendBusinessTable(StringBuilder sql, CompiledConcept concept, DatabaseEngine engine,
            Map<String, CompiledConcept> conceptsByName, Set<String> implicitIndexFields) {
        appendBusinessTableShape(sql, concept, engine, conceptsByName);
        appendBusinessTableConstraints(sql, concept, engine, conceptsByName, implicitIndexFields);
    }

    /**
     * REG-40 tactical hotfix (schema-engine rebuild plan, Part II): split out of the former
     * monolithic {@code appendBusinessTable} so the R__ repeatable migration can emit the same
     * idempotent {@code CREATE TABLE IF NOT EXISTS} block for a business table that has never
     * existed on an already-running database -- self-healing a missing table on an upgrade instead
     * of failing boot with "Table not found". V1's combined output is unchanged: {@link
     * #appendBusinessTable} still calls this immediately followed by {@link
     * #appendBusinessTableConstraints}, in the same order as before this split.
     */
    private static void appendBusinessTableShape(StringBuilder sql, CompiledConcept concept, DatabaseEngine engine,
            Map<String, CompiledConcept> conceptsByName) {
        String table = SqlIdentifierSupport.tableName(concept);
        List<String> lines = new ArrayList<>();
        String idColumn = null;
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            // A many-to-many bond has no scalar column; its set lives in a junction table (below).
            if (bond.isPresent() && bond.get().cardinality() == Cardinality.MANY_TO_MANY) {
                continue;
            }
            String column = SqlIdentifierSupport.columnName(field);
            // A bond column takes the bound anchor's SQL type (e.g. a natural-key via sku -> VARCHAR),
            // not the reference default (UUID), so the column matches both the FK target and the
            // generated entity field type (which Hibernate ddl-auto=validate checks at startup).
            String sqlType = bond.isPresent()
                    ? bond.get().effectiveSqlType()
                    : SqlTypeSupport.sqlType(field);
            StringBuilder line = new StringBuilder("  ")
                    .append(sqlId(engine, column))
                    .append(" ")
                    .append(renderType(sqlType, engine));
            if (field.isRequired() || field.isId()) {
                line.append(" NOT NULL");
            }
            lines.add(line.toString());
            if (field.isId()) {
                idColumn = column;
            }
        }
        if (idColumn == null || idColumn.isBlank()) {
            idColumn = "id";
            lines.add(0, "  id UUID NOT NULL");
        }
        lines.add("  version BIGINT NOT NULL DEFAULT 0");
        // LNCH-16: distinct from "version" above -- that column backs the pre-existing generated-
        // entity checkOptimisticVersion compare (JPA path); row_version backs the real
        // compare-and-increment ConceptGateway/ConceptStore now perform. Kept as separate columns
        // rather than unifying them so this change carries zero coupling/regression risk to the
        // existing mechanism.
        lines.add("  row_version BIGINT NOT NULL DEFAULT 0");
        lines.add("  tenant_id " + renderType("VARCHAR(120)", engine) + " NOT NULL DEFAULT 'default'");
        if (concept.isSoftDelete()) {
            // R5.4: NULL means "live"; a non-null timestamp is when the row was soft-deleted. Always
            // nullable, on a fresh CREATE exactly as on the additive path below -- there is no
            // required-with-default story for a column whose whole point is usually-null.
            lines.add("  deleted_at " + renderType("TIMESTAMP WITH TIME ZONE", engine));
        }
        lines.add("  PRIMARY KEY (" + sqlId(engine, idColumn) + ")");
        // The `table` argument stays RAW on purpose: SQL Server's guard puts it inside
        // OBJECT_ID(N'...'), a string literal, where a quote would become part of the name.
        appendGuardedCreateTable(sql, engine, table,
                "CREATE TABLE " + sqlId(engine, table) + " (\n" + String.join(",\n", lines) + "\n);");
    }

    /**
     * The constraint/index half of {@link #appendBusinessTableShape}, run separately in R__ so it
     * lands AFTER the additive ALTER TABLE section -- a unique/FK constraint may target a column
     * that section just added to an already-existing table.
     */
    private static void appendBusinessTableConstraints(StringBuilder sql, CompiledConcept concept,
            DatabaseEngine engine, Map<String, CompiledConcept> conceptsByName, Set<String> implicitIndexFields) {
        String table = SqlIdentifierSupport.tableName(concept);
        for (CompiledField field : concept.getFields()) {
            if (!field.isUnique()) {
                continue;
            }
            String column = SqlIdentifierSupport.columnName(field);
            if (isConnectableAnchor(field) && !field.isId()) {
                // ENF-1 (2026-10-24): a connectable natural-key anchor is unique PER TENANT, like every
                // other unique field -- a global constraint forbade two tenants the same code and leaked
                // the other tenant's value through the collision. It stays a real UNIQUE constraint (never
                // a filtered index) because it is a foreign-key target: bonds reference it with the
                // composite (tenant_id, col) key -- see bondSourceColumns. Named uqt_ so a database still
                // holding the old global uq_ constraint gets the new one added beside it.
                String constraint = truncate("uqt_" + table + "_" + column);
                String constraintSql = "ALTER TABLE " + sqlId(engine, table)
                        + " ADD CONSTRAINT " + constraint
                        + " UNIQUE (tenant_id, " + sqlId(engine, column) + ")";
                sql.append(addConstraintIfMissing(engine, table, constraint, constraintSql));
            } else if (concept.isSoftDelete() && !supportsFilteredUniqueIndex(engine)) {
                // R5.4: this engine cannot filter a unique index (see PARTIAL_UNIQUE_INDEX's javadoc
                // for which ones can), and a plain UNFILTERED unique index would keep rejecting reuse
                // of a soft-deleted row's still-physically-present value even after existsUnique's own
                // JVM precheck (which DOES exclude deleted rows) says it is fine -- silently
                // contradicting the DoD this feature exists for. So on H2/MySQL a soft-delete
                // concept's unique field gets a PLAIN (non-unique) index instead -- still real, for
                // query/existsUnique performance -- and existsUnique becomes the SOLE uniqueness
                // enforcement, tenant-scoped and live-rows-only exactly like it always was. Declared
                // via a capability, not silently degraded (X0): PARTIAL_UNIQUE_INDEX's own javadoc and
                // this ledger item both say so plainly.
                //
                // The DROP first is load-bearing, not defensive decoration: measured live
                // (soft-delete-r54-proof, 2026-08-19) against a concept that already had
                // unique: true BEFORE softDelete was added -- without it, the OLD ux_... unique
                // index from before the change survives regeneration untouched (a guarded CREATE
                // only ever no-ops on an already-existing NAME, it never adjusts what that name
                // points at), and reusing a deleted row's value fails with a raw H2
                // JdbcSQLIntegrityConstraintViolationException instead of the 2xx the DoD requires.
                String staleUniqueIndex = truncate("ux_" + table + "_" + column);
                appendGuardedDropIndex(sql, engine, staleUniqueIndex, table);
                String plainIndex = truncate("ix_" + table + "_" + column);
                appendGuardedCreateIndex(sql, engine, plainIndex, table,
                        "CREATE INDEX " + plainIndex + " ON " + sqlId(engine, table)
                                + " (tenant_id, " + sqlId(engine, column) + ");");
            } else {
                // Ordinary unique fields are unique WITHIN a tenant, not across the whole database:
                // two separate tenants may each have a user with email 'alice@x.com', and a global
                // index would both forbid that and leak cross-tenant existence via 409 collisions.
                // This also aligns the DB constraint with the per-tenant existsUnique pre-check.
                String uniqueIndex = truncate("ux_" + table + "_" + column);
                if (concept.isSoftDelete()) {
                    // R5.4: same "a guarded CREATE never adjusts an existing same-named object" gap
                    // as the plain-index branch above -- here the OLD index (from before softDelete)
                    // and the NEW one share this exact name, so the drop makes the guarded CREATE
                    // that follows actually rebuild it with the WHERE clause instead of silently
                    // keeping the unfiltered original.
                    appendGuardedDropIndex(sql, engine, uniqueIndex, table);
                }
                appendGuardedCreateIndex(sql, engine, uniqueIndex, table,
                        "CREATE UNIQUE INDEX " + uniqueIndex + " ON " + sqlId(engine, table)
                                + " (tenant_id, " + sqlId(engine, column) + ")"
                                + uniqueFilterClause(concept, List.of(field), engine) + ";");
            }
        }

        // LIFT-UNIQUE-P2: compound (multi-field) unique invariants get one composite UNIQUE
        // constraint each, tenant-scoped the same way as ordinary single-field uniques above
        // (two tenants may legitimately share a (tenantId, email) pair otherwise).
        Map<String, CompiledField> fieldsByLowerName = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            fieldsByLowerName.put(field.getName().toLowerCase(Locale.ROOT), field);
        }
        for (CompiledInvariant invariant : concept.getInvariants()) {
            if (!"unique".equalsIgnoreCase(invariant.getType()) || invariant.getFields().size() < 2) {
                continue;
            }
            List<String> columns = new ArrayList<>();
            List<CompiledField> uniqueFields = new ArrayList<>();
            for (String fieldName : invariant.getFields()) {
                CompiledField field = fieldsByLowerName.get(fieldName.toLowerCase(Locale.ROOT));
                if (field != null) {
                    columns.add(SqlIdentifierSupport.columnName(field));
                    uniqueFields.add(field);
                }
            }
            if (columns.size() < 2) {
                continue;
            }
            String filter = uniqueFilterClause(concept, uniqueFields, engine);
            List<String> quotedColumns = columns.stream().map(c -> sqlId(engine, c)).toList();
            if (concept.isSoftDelete() && !supportsFilteredUniqueIndex(engine)) {
                // R5.4: same reasoning as the per-field branch above -- no DB-level uniqueness at all
                // on an engine that cannot filter it, a plain index instead, existsUnique is the sole
                // enforcement.
                String plainIndex = truncate("ixq_" + table + "_" + String.join("_", columns));
                appendGuardedCreateIndex(sql, engine, plainIndex, table,
                        "CREATE INDEX " + plainIndex + " ON " + sqlId(engine, table)
                                + " (tenant_id, " + String.join(", ", quotedColumns) + ");");
            } else if (!filter.isEmpty()) {
                // R5.4: a table-level UNIQUE CONSTRAINT cannot carry a WHERE predicate in ANSI SQL --
                // only an INDEX can -- so a soft-deletable concept's compound-unique invariant emits
                // as a filtered unique INDEX instead of the CONSTRAINT the non-soft-delete path below
                // still uses. Same idempotent-guard family (appendGuardedCreateIndex) as the ordinary
                // per-field case above.
                String uniqueIndex = truncate("uq_" + table + "_" + String.join("_", columns));
                appendGuardedCreateIndex(sql, engine, uniqueIndex, table,
                        "CREATE UNIQUE INDEX " + uniqueIndex + " ON " + sqlId(engine, table)
                                + " (tenant_id, " + String.join(", ", quotedColumns) + ")"
                                + filter + ";");
            } else {
                String constraint = truncate("uq_" + table + "_" + String.join("_", columns));
                String constraintSql = "ALTER TABLE " + sqlId(engine, table)
                        + " ADD CONSTRAINT " + constraint
                        + " UNIQUE (tenant_id, " + String.join(", ", quotedColumns) + ")";
                sql.append(addConstraintIfMissing(engine, table, constraint, constraintSql));
            }
        }

        appendSecondaryIndexes(sql, concept, table, implicitIndexFields, engine);
        appendForeignKeyIndexes(sql, concept, table, conceptsByName, implicitIndexFields, engine);
        appendExplicitIndexes(sql, concept, table, engine);
        sql.append("\n");
    }

    /**
     * An index NPDev adds for a scalar bond's foreign key: {@code columns} are the FK's referencing
     * columns IN THE FK'S ORDER ({@link #bondSourceColumns}), {@code column} is the bond field's own
     * column (the name seed).
     */
    private record ForeignKeyIndex(String column, List<String> columns) {
    }

    /**
     * The foreign-key indexes of one concept -- the SINGLE decision both the DDL
     * ({@link #appendForeignKeyIndexes}) and the manifest ({@link #collectIndexes}) read, so the two
     * can never disagree about which index exists or over which columns.
     *
     * <p><b>Why they exist.</b> Every scalar (N:1 / 1:1) bond gets a FOREIGN KEY, but PostgreSQL and
     * SQL Server do not index the referencing columns on their own: an {@code ON DELETE} check, a
     * parent-to-children lookup, a rollup over a {@code via} reference and a reference picker scan the
     * whole child table. The tenant-composite {@code (tenant_id, col)} indexes of
     * {@link #appendSecondaryIndexes} do not serve an id-anchored FK ({@code WHERE col = ?} carries no
     * tenant predicate, and {@code tenant_id} leads), so they never count as coverage there.
     *
     * <p><b>What counts as already covered.</b> A natural-key-anchored FK is itself
     * {@code (tenant_id, col)}, so a tenant-composite index that starts with {@code col} serves it
     * exactly: the LNCH-6 secondary index, the per-tenant unique index of a unique field, and an
     * author-declared NON-unique {@code indexes[]} entry that starts with {@code col}. Anything that
     * could be partial (a unique index on a soft-delete concept is {@code WHERE deleted_at IS NULL} on
     * engines that can filter) or that is only a compound unique constraint is deliberately NOT counted:
     * a redundant FK index costs a little disk, a missing one costs a table scan. The id and many-to-many
     * bonds never reach here ({@link BondModelSupport#resolveBond} / no scalar column).
     */
    private static List<ForeignKeyIndex> foreignKeyIndexes(CompiledConcept concept,
            Map<String, CompiledConcept> conceptsByName, Set<String> implicitIndexFields) {
        Map<String, CompiledField> fieldsByLowerName = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            fieldsByLowerName.put(field.getName().toLowerCase(Locale.ROOT), field);
        }
        // Columns X for which a tenant-composite index (tenant_id, X, ...) exists in the DDL.
        Set<String> tenantLeadingColumns = new LinkedHashSet<>();
        if (implicitIndexFields != null) {
            for (String fieldName : implicitIndexFields) {
                CompiledField field = fieldsByLowerName.get(fieldName.toLowerCase(Locale.ROOT));
                if (field != null && !field.isId() && !field.isUnique()) {
                    tenantLeadingColumns.add(SqlIdentifierSupport.columnName(field).toLowerCase(Locale.ROOT));
                }
            }
        }
        for (CompiledField field : concept.getFields()) {
            // Mirrors appendBusinessTableConstraints's three unique branches: only the ones that end in a
            // full (never filtered) tenant-composite index count.
            if (field.isUnique() && !field.isId()
                    && (!concept.isSoftDelete() || isConnectableAnchor(field))) {
                tenantLeadingColumns.add(SqlIdentifierSupport.columnName(field).toLowerCase(Locale.ROOT));
            }
        }
        for (CompiledIndex index : concept.getIndexes()) {
            if (index.isUnique() || index.getFields().isEmpty()) {
                continue;
            }
            CompiledField first = fieldsByLowerName.get(index.getFields().get(0).toLowerCase(Locale.ROOT));
            if (first != null) {
                tenantLeadingColumns.add(SqlIdentifierSupport.columnName(first).toLowerCase(Locale.ROOT));
            }
        }

        List<ForeignKeyIndex> result = new ArrayList<>();
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            // A many-to-many bond has no scalar column (see collectForeignKeys); resolveBond already
            // returns empty for the id field, whose primary key indexes it.
            if (bond.isEmpty() || bond.get().cardinality() == Cardinality.MANY_TO_MANY) {
                continue;
            }
            String column = SqlIdentifierSupport.columnName(field);
            List<String> columns = bondSourceColumns(bond.get(), column);
            if (columns.size() > 1 && tenantLeadingColumns.contains(column.toLowerCase(Locale.ROOT))) {
                continue;
            }
            result.add(new ForeignKeyIndex(column, columns));
        }
        return List.copyOf(result);
    }

    /**
     * Emits {@link #foreignKeyIndexes} -- on the engines that need them. H2 and MySQL index a foreign
     * key's referencing columns themselves when the constraint is added ({@link
     * DatabaseEngine#requiresExplicitForeignKeyIndex}), so the DDL stays silent there: an explicit index
     * would be a duplicate on every database those engines already built. The manifest still declares
     * the index (it describes what the live schema holds, and on those engines the engine-made index
     * over the same columns satisfies it), so the declaration is engine-independent.
     *
     * <p>Idempotent like every other index here: the dialect's guard is a catalog existence check by
     * NAME, and {@code ixfk_} is a prefix no other index uses, so it cannot collide with the
     * {@code idx_} tenant-composite index on the same column. Runs before the bond FK constraints in
     * both migrations (V1 and the repeatable one), which is also the order MySQL/H2 would want.
     */
    private static void appendForeignKeyIndexes(StringBuilder sql, CompiledConcept concept, String table,
            Map<String, CompiledConcept> conceptsByName, Set<String> implicitIndexFields, DatabaseEngine engine) {
        if (engine == null || !engine.requiresExplicitForeignKeyIndex()) {
            return;
        }
        for (ForeignKeyIndex index : foreignKeyIndexes(concept, conceptsByName, implicitIndexFields)) {
            String name = truncate("ixfk_" + table + "_" + index.column());
            appendGuardedCreateIndex(sql, engine, name, table,
                    "CREATE INDEX " + name + " ON " + sqlId(engine, table)
                            + " (" + String.join(", ", sqlIds(engine, index.columns())) + ");");
        }
    }

    /**
     * R5.4: the WHERE clause that makes a unique index enforce "unique among LIVE rows only" at the
     * database itself, not merely in {@code ConceptStore#existsUnique}'s JVM precheck -- empty string
     * when the concept is not soft-deletable, or when this engine has no partial/filtered-index
     * feature at all ({@link StorageCapability#PARTIAL_UNIQUE_INDEX}; see that constant's javadoc for
     * which engines answer yes). Capability-gated, not silently degraded (X0): on an engine that
     * answers no, this returns "" and the index stays the SAME plain tenant-scoped index a
     * non-soft-delete concept already gets -- correct SQL on every engine, just not yet the
     * live-rows-only guarantee at the database layer on that engine (existsUnique's own deleted-row
     * exclusion is unaffected either way).
     *
     * <p>On an engine whose unique index holds a single empty value
     * ({@link SqlDialect#uniqueIndexHoldsOneNull()}) the clause also leaves out the rows with an optional
     * column empty, so any number of records may leave a unique field empty, as on the other engines.
     */
    private static String uniqueFilterClause(CompiledConcept concept, List<CompiledField> fields, DatabaseEngine engine) {
        if (!supportsFilteredUniqueIndex(engine)) {
            return "";
        }
        List<String> conditions = new ArrayList<>();
        if (concept.isSoftDelete()) {
            conditions.add("deleted_at IS NULL");
        }
        if (engine.dialect().uniqueIndexHoldsOneNull()) {
            for (CompiledField field : fields) {
                if (!field.isRequired() && !field.isId()) {
                    conditions.add(sqlId(engine, SqlIdentifierSupport.columnName(field)) + " IS NOT NULL");
                }
            }
        }
        return conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
    }

    /** R5.4: whether this engine can filter a unique index at all -- see
     *  {@link StorageCapability#PARTIAL_UNIQUE_INDEX}'s javadoc for the per-engine answer and why. */
    private static boolean supportsFilteredUniqueIndex(DatabaseEngine engine) {
        return engine.dialect().supports(StorageCapability.PARTIAL_UNIQUE_INDEX);
    }

    /**
     * LNCH-6: emits an author-declared secondary index for each entry in a concept's {@code
     * indexes:[]} -- the escape hatch for query patterns the implicit panel/query-predicate indexing
     * ({@link #appendSecondaryIndexes}) can't express: a multi-column index, or a field only ever
     * touched by hand-authored SQL/procedures. {@code unique: true} emits a tenant-composite UNIQUE
     * constraint (via the same {@link #addConstraintIfMissing} Postgres-safe guard the compound-unique
     * invariants use) instead of a plain index. Field names that don't resolve to a declared field are
     * dropped rather than failing generation, matching the compound-unique invariant's leniency; an
     * index left with no resolvable columns is skipped entirely.
     */
    private static void appendExplicitIndexes(StringBuilder sql, CompiledConcept concept, String table,
            DatabaseEngine engine) {
        if (concept.getIndexes().isEmpty()) {
            return;
        }
        Map<String, CompiledField> fieldsByLowerName = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            fieldsByLowerName.put(field.getName().toLowerCase(Locale.ROOT), field);
        }
        for (CompiledIndex index : concept.getIndexes()) {
            List<String> columns = new ArrayList<>();
            List<CompiledField> indexFields = new ArrayList<>();
            for (String fieldName : index.getFields()) {
                CompiledField field = fieldsByLowerName.get(fieldName.toLowerCase(Locale.ROOT));
                if (field != null) {
                    columns.add(SqlIdentifierSupport.columnName(field));
                    indexFields.add(field);
                }
            }
            if (columns.isEmpty()) {
                continue;
            }
            String filter = uniqueFilterClause(concept, indexFields, engine);
            String baseName = (index.getName() != null && !index.getName().isBlank())
                    ? index.getName()
                    : String.join("_", columns);
            if (index.isUnique() && concept.isSoftDelete() && !supportsFilteredUniqueIndex(engine)) {
                // R5.4: same reasoning as appendBusinessTableConstraints's two unique branches --
                // no DB-level uniqueness on an engine that cannot filter it, a plain index instead.
                String plainIndex = truncate("ixx_" + table + "_" + baseName);
                appendGuardedCreateIndex(sql, engine, plainIndex, table,
                        "CREATE INDEX " + plainIndex + " ON " + sqlId(engine, table) + " (tenant_id, "
                                + String.join(", ", sqlIds(engine, columns)) + ");");
            } else if (index.isUnique() && !filter.isEmpty()) {
                String uniqueIndex = truncate("uqx_" + table + "_" + baseName);
                appendGuardedCreateIndex(sql, engine, uniqueIndex, table,
                        "CREATE UNIQUE INDEX " + uniqueIndex + " ON " + sqlId(engine, table) + " (tenant_id, "
                                + String.join(", ", sqlIds(engine, columns)) + ")"
                                + filter + ";");
            } else if (index.isUnique()) {
                String constraint = truncate("uqx_" + table + "_" + baseName);
                String constraintSql = "ALTER TABLE " + sqlId(engine, table)
                        + " ADD CONSTRAINT " + constraint
                        + " UNIQUE (tenant_id, " + String.join(", ", sqlIds(engine, columns)) + ")";
                sql.append(addConstraintIfMissing(engine, table, constraint, constraintSql));
            } else {
                String compositeIndex = truncate("idxx_" + table + "_" + baseName);
                appendGuardedCreateIndex(sql, engine, compositeIndex, table,
                        "CREATE INDEX " + compositeIndex + " ON " + sqlId(engine, table) + " (tenant_id, "
                                + String.join(", ", sqlIds(engine, columns)) + ");");
            }
        }
    }

    /**
     * LNCH-6: emits a tenant-composite {@code (tenant_id, col)} secondary index for each model field a
     * panel/query filters, sorts, or joins children by. Fields that are already indexed -- the primary
     * key, and unique fields (which get a {@code ux_} tenant-composite unique index above) -- are
     * skipped so we never emit a redundant index. Index names are truncated to stay within identifier
     * limits, matching the unique-index naming.
     */
    private static void appendSecondaryIndexes(StringBuilder sql, CompiledConcept concept, String table,
            Set<String> indexFields, DatabaseEngine engine) {
        if (indexFields == null || indexFields.isEmpty()) {
            return;
        }
        Map<String, CompiledField> fieldsByLowerName = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            fieldsByLowerName.put(field.getName().toLowerCase(Locale.ROOT), field);
        }
        Set<String> emittedColumns = new LinkedHashSet<>();
        for (String fieldName : indexFields) {
            CompiledField field = fieldsByLowerName.get(fieldName.toLowerCase(Locale.ROOT));
            if (field == null || field.isId() || field.isUnique()) {
                continue;
            }
            String column = SqlIdentifierSupport.columnName(field);
            if (!emittedColumns.add(column.toLowerCase(Locale.ROOT))) {
                continue;
            }
            String columnIndex = truncate("idx_" + table + "_" + column);
            appendGuardedCreateIndex(sql, engine, columnIndex, table,
                    "CREATE INDEX " + columnIndex + " ON " + sqlId(engine, table) + " (tenant_id, "
                            + sqlId(engine, column) + ");");
        }
    }

    /**
     * LNCH-6: gathers, per concept, the field names worth a secondary index because a compiled
     * panel/query touches them in a WHERE, ORDER BY, or parent-child join:
     * <ul>
     *   <li>every query's {@code where} field and {@code orderBy} fields (on the query's concept);</li>
     *   <li>every panel data source's {@code childField} (the FK a nested detail filters children by,
     *       on the child data source's concept).</li>
     * </ul>
     * These are exactly the columns the LNCH-5 push-down constrains, so indexing them turns the
     * generated grid's queries from sequential scans into index scans.
     */
    private static Map<String, Set<String>> collectImplicitIndexFields(CompiledModel model) {
        Map<String, Set<String>> byConcept = new LinkedHashMap<>();
        for (CompiledQuery query : model.getQueries()) {
            String concept = query.concept();
            if (concept == null || concept.isBlank()) {
                continue;
            }
            String whereField = extractWhereField(query.where());
            if (whereField != null) {
                byConcept.computeIfAbsent(concept.toLowerCase(Locale.ROOT), key -> new LinkedHashSet<>()).add(whereField);
            }
            for (String orderBy : query.orderBy()) {
                String field = extractOrderByField(orderBy);
                if (field != null) {
                    byConcept.computeIfAbsent(concept.toLowerCase(Locale.ROOT), key -> new LinkedHashSet<>()).add(field);
                }
            }
        }
        for (CompiledPanel panel : model.getPanels()) {
            for (CompiledPanelDataSource dataSource : panel.dataSources()) {
                String concept = dataSource.concept();
                String childField = dataSource.childField();
                if (concept != null && !concept.isBlank() && childField != null && !childField.isBlank()) {
                    byConcept.computeIfAbsent(concept.toLowerCase(Locale.ROOT), key -> new LinkedHashSet<>())
                            .add(childField.trim());
                }
            }
        }
        return byConcept;
    }

    /** Extracts the single field name on the left of a query {@code where}'s first comparison. */
    private static String extractWhereField(String where) {
        if (where == null || where.isBlank()) {
            return null;
        }
        int cut = where.length();
        for (String op : new String[]{"==", "!=", "<=", ">=", "<", ">", "="}) {
            int index = where.indexOf(op);
            if (index >= 0) {
                cut = Math.min(cut, index);
            }
        }
        if (cut >= where.length()) {
            return null;
        }
        String field = where.substring(0, cut).trim();
        return isIdentifier(field) ? field : null;
    }

    /** Strips a trailing {@code asc}/{@code desc} direction from an {@code orderBy} term. */
    private static String extractOrderByField(String orderBy) {
        if (orderBy == null || orderBy.isBlank()) {
            return null;
        }
        String field = orderBy.trim();
        int space = field.lastIndexOf(' ');
        if (space > 0) {
            String direction = field.substring(space + 1).trim().toLowerCase(Locale.ROOT);
            if (direction.equals("asc") || direction.equals("desc")
                    || direction.equals("ascending") || direction.equals("descending")) {
                field = field.substring(0, space).trim();
            }
        }
        return isIdentifier(field) ? field : null;
    }

    private static boolean isIdentifier(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (!Character.isLetterOrDigit(ch) && ch != '_') {
                return false;
            }
        }
        return true;
    }

    /**
     * The full expected column set for a business table (id + version + every non-M2M field,
     * including scalar bond columns), used to detect when the live database has a column the
     * current model no longer declares (a removal — always structural, never safe-additive).
     *
     * <p><b>CONTRACT (LNCH-1 closeout C2):</b> the platform columns this method appends
     * ({@code id} when the concept declares none, then {@code version}, {@code row_version},
     * {@code tenant_id}) are hand-mirrored by
     * {@code SchemaLifecycleExecutor.PLATFORM_MANAGED_COLUMNS} in the RuntimeHost template, which
     * cannot depend on this module. {@code PlatformColumnContractTest} pins the two together — if
     * you add or remove a platform column here, that test fails and tells you what to change.
     * Do not "fix" the failure by editing the test.
     */
    private static List<String> fullColumnNames(CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        List<String> columns = new ArrayList<>();
        boolean hasIdField = false;
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            if (bond.isPresent() && bond.get().cardinality() == Cardinality.MANY_TO_MANY) {
                continue;
            }
            columns.add(SqlIdentifierSupport.columnName(field));
            if (field.isId()) {
                hasIdField = true;
            }
        }
        if (!hasIdField) {
            columns.add(0, "id");
        }
        columns.add("version");
        columns.add("row_version");
        columns.add("tenant_id");
        if (concept.isSoftDelete()) {
            // R5.4: conditional, unlike the three above -- keep in lockstep with
            // appendBusinessTableShape/appendAdditiveColumns, which only emit deleted_at for a
            // concept declaring softDelete: true. SchemaLifecycleExecutor.PLATFORM_MANAGED_COLUMNS
            // still lists it UNCONDITIONALLY (same as version/row_version/tenant_id) -- Trigger B
            // asks "is this column NAME platform-managed", never "does every table have it".
            columns.add("deleted_at");
        }
        return List.copyOf(columns);
    }

    /**
     * The subset of a business table's columns that {@link #appendAdditiveColumns} is able to add
     * to an already-existing table without a destructive recreate (non-bond fields only).
     */
    private static List<String> additiveColumnNames(CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        List<String> columns = new ArrayList<>();
        columns.add("tenant_id");
        columns.add("row_version");
        // LNCH-1 T2 (finding T-B2). Must stay in lockstep with appendAdditiveColumns, which emits an
        // ADD COLUMN IF NOT EXISTS for each of these three. 'version' was previously declared by
        // fullColumnNames but absent here, which made a table missing it un-healable: the runtime
        // itemized it as an UNKNOWN, and an UNKNOWN can only be cleared by a token-gated
        // whole-schema wipe. 'id' is deliberately NOT additive -- it is the primary key, present by
        // construction on any table that exists at all.
        columns.add("version");
        if (concept.isSoftDelete()) {
            // R5.4: this IS the additive path that reaches an already-migrated app (REG-193's own
            // lesson) -- appendAdditiveColumns emits the matching ADD COLUMN IF NOT EXISTS above.
            columns.add("deleted_at");
        }
        for (CompiledField field : concept.getFields()) {
            if (isAdditiveEligible(concept, field, conceptsByName)) {
                columns.add(SqlIdentifierSupport.columnName(field));
            }
        }
        return List.copyOf(columns);
    }

    /**
     * Column name -> SQL type, for every column {@link #fullColumnNames} lists (id/version/tenant_id
     * included with their fixed platform types). Threaded into the manifest so the runtime schema
     * lifecycle can distinguish "an existing column's type actually changed" from "this is an
     * unrelated remove+add" instead of only ever seeing column names.
     */
    private static Map<String, String> columnTypes(CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        Map<String, String> types = new LinkedHashMap<>();
        boolean hasIdField = false;
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            if (bond.isPresent() && bond.get().cardinality() == Cardinality.MANY_TO_MANY) {
                continue;
            }
            String sqlType = bond.isPresent() ? bond.get().effectiveSqlType() : SqlTypeSupport.sqlType(field);
            types.put(SqlIdentifierSupport.columnName(field), sqlType);
            if (field.isId()) {
                hasIdField = true;
            }
        }
        if (!hasIdField) {
            types.put("id", "UUID");
        }
        types.put("version", "BIGINT");
        types.put("row_version", "BIGINT");
        types.put("tenant_id", "VARCHAR(120)");
        if (concept.isSoftDelete()) {
            types.put("deleted_at", "TIMESTAMP WITH TIME ZONE");
        }
        return types;
    }

    /**
     * New column name -> previous column name, for every field declaring {@code renamedFrom}. Lets
     * the runtime schema lifecycle classify a fingerprint mismatch as a rename instead of an
     * unrelated remove+add when the live database still has the old column and the model now
     * declares the new one in its place.
     */
    private static Map<String, String> columnRenames(CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        Map<String, String> renames = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            if (bond.isPresent() && bond.get().cardinality() == Cardinality.MANY_TO_MANY) {
                continue;
            }
            String renamedFrom = field.getRenamedFrom();
            if (renamedFrom != null && !renamedFrom.isBlank()) {
                renames.put(SqlIdentifierSupport.columnName(field), SqlIdentifierSupport.toSnake(renamedFrom));
            }
        }
        return renames;
    }

    /** REG-209 (B1 lift, package P7): every column whose field declares a {@code uid} -- mirrors
     *  {@link #columnRenames}'s exact shape/scope (many-to-many bond columns excluded, since those are
     *  junction-table columns with no field of their own to carry an identity). */
    private static Map<String, String> columnUids(CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        Map<String, String> uids = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            if (bond.isPresent() && bond.get().cardinality() == Cardinality.MANY_TO_MANY) {
                continue;
            }
            String uid = field.getUid();
            if (uid != null && !uid.isBlank()) {
                uids.put(SqlIdentifierSupport.columnName(field), uid);
            }
        }
        return uids;
    }

    /**
     * LNCH-1 P5 (5.2): every column name (bond or not, id excluded implicitly since it is never
     * "missing" from an existing table) whose field is {@code required} in the model. Threaded into
     * the manifest so the runtime schema lifecycle can tell which newly-added additive column needs
     * a backfill-and-NOT-NULL pass, and (for the additive-INeligible case -- a required bond, see
     * {@link #isAdditiveEligible}) which missing column to name in its dedicated refusal instead of
     * the generic destructive-report UNKNOWN bucket.
     */
    private static List<String> requiredColumnNames(CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        List<String> columns = new ArrayList<>();
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            if (bond.isPresent() && bond.get().cardinality() == Cardinality.MANY_TO_MANY) {
                continue;
            }
            if (field.isRequired()) {
                columns.add(SqlIdentifierSupport.columnName(field));
            }
        }
        return List.copyOf(columns);
    }

    /**
     * LNCH-1 P5 (5.2): column name -> the field's declared literal {@code default}, JSON-encoded
     * (preserves whether the literal is a string/number/boolean, unlike a bare {@code String.valueOf}).
     * Bond/FK fields are excluded -- a bond's "default" would need to reference an existing row's
     * actual key, out of scope for v1 automatic backfill (see {@link #isAdditiveEligible}'s javadoc).
     * The runtime schema-lifecycle executor decodes this back to a typed value (via the same JSON
     * library) and binds it as a JDBC bound parameter for the backfill {@code UPDATE} -- never
     * string-interpolated into SQL text.
     */
    private static Map<String, String> columnDefaultLiterals(CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        Map<String, String> out = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            if (bond.isPresent()) {
                continue;
            }
            CompiledSchema schema = field.getSchema();
            if (schema == null || schema.getDefaultValue() == null) {
                continue;
            }
            try {
                out.put(SqlIdentifierSupport.columnName(field), OBJECT_MAPPER.writeValueAsString(schema.getDefaultValue()));
            } catch (Exception ignored) {
                // An unencodable literal should not happen for a JSON-sourced String/Number/Boolean
                // value -- treated as "no literal default available" rather than failing generation.
            }
        }
        return out;
    }

    /**
     * LNCH-1 P5 (5.2): column names that declare a {@code defaultExpression} but no literal
     * {@code default} -- lets the runtime executor's refusal message distinguish "an expression
     * default is declared, but only literal defaults are backfilled automatically in v1" from the
     * plainer "no default declared at all" case.
     */
    private static List<String> expressionDefaultColumnNames(CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        List<String> out = new ArrayList<>();
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            if (bond.isPresent()) {
                continue;
            }
            CompiledSchema schema = field.getSchema();
            if (schema == null) {
                continue;
            }
            if (schema.getDefaultValue() == null && schema.getDefaultExpression() != null && !schema.getDefaultExpression().isBlank()) {
                out.add(SqlIdentifierSupport.columnName(field));
            }
        }
        return out;
    }

    /**
     * Move 9 B1 (docs/ACCEPTED_BOUNDARIES.md B2): the expression TEXT for every column
     * {@link #expressionDefaultColumnNames} names, so the runtime's dry-run preview/backfill
     * (BackfillPass, RuntimeHost) has something to evaluate -- the SAME {@code ValueExpressionEvaluator}
     * a new row's {@code defaultExpression} already uses (kernel), evaluated here instead against
     * every EXISTING row in a dry run.
     */
    private static Map<String, String> columnDefaultExpressions(CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        Map<String, String> out = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            if (bond.isPresent()) {
                continue;
            }
            CompiledSchema schema = field.getSchema();
            if (schema == null || schema.getDefaultValue() != null) {
                continue;
            }
            String expression = schema.getDefaultExpression();
            if (expression != null && !expression.isBlank()) {
                out.put(SqlIdentifierSupport.columnName(field), expression.trim());
            }
        }
        return out;
    }

    /**
     * LNCH-1 P5 (5.1): a single declared unique constraint (single-field, compound-invariant, or
     * explicit-index), independent of whether it targets an existing or brand-new table.
     * {@code tenantScoped}: every unique kind is scoped to {@code (tenant_id, ...)}, a connectable
     * natural-key anchor included (ENF-1, 2026-10-24 -- its bonds reference it with a composite key).
     */
    public record UniqueConstraintDecl(String name, List<String> columns, boolean tenantScoped) {
    }

    /**
     * LNCH-1 P5 (5.1): the same single-field/compound-invariant/explicit-index unique determination
     * {@link #appendBusinessTable} and {@link #appendExplicitIndexes} use for the fresh-CREATE DDL,
     * recomputed here for the manifest so the runtime executor can pre-check existing data and apply
     * a NEW unique constraint to an ALREADY-EXISTING table (something the fresh-CREATE DDL, which
     * only ever runs via {@code CREATE TABLE IF NOT EXISTS}, never reaches). Deliberately a
     * parallel implementation, not a shared extraction, to avoid touching the DDL-emission code
     * paths those two methods' existing golden tests already cover -- kept honest by
     * {@code SchemaRealizationEmitterUniqueConstraintManifestParityTest}, which cross-checks this
     * method's output against the actual generated SQL for the same concepts.
     *
     * <p><b>R5.4: a soft-delete concept's unique fields are deliberately excluded entirely</b> --
     * unlike every other unique kind here, whether they end up DB-enforced at all now depends on the
     * TARGET ENGINE ({@link StorageCapability#PARTIAL_UNIQUE_INDEX}), which this method has no engine
     * parameter to ask, and even when they are, it is a filtered index a plain {@link
     * UniqueConstraintDecl} (always a bare {@code ADD CONSTRAINT UNIQUE}, no WHERE support) cannot
     * represent. Rather than have {@code UniqueConstraintPass} apply a real, unfiltered constraint
     * behind the DDL emitter's back -- silently reintroducing the "still blocks reuse of a deleted
     * row's value" defect this feature exists to fix -- the direct DDL path ({@link
     * #appendBusinessTableConstraints}, engine-aware and already correct) stays the SOLE source of
     * truth for these columns; this manifest-driven pass simply never learns about them.
     */
    private static List<UniqueConstraintDecl> collectUniqueConstraints(CompiledConcept concept, String table) {
        List<UniqueConstraintDecl> specs = new ArrayList<>();
        if (concept.isSoftDelete()) {
            return specs;
        }
        for (CompiledField field : concept.getFields()) {
            if (!field.isUnique()) {
                continue;
            }
            String column = SqlIdentifierSupport.columnName(field);
            if (isConnectableAnchor(field) && !field.isId()) {
                specs.add(new UniqueConstraintDecl(truncate("uqt_" + table + "_" + column), List.of(column), true));
            } else {
                specs.add(new UniqueConstraintDecl(truncate("ux_" + table + "_" + column), List.of(column), true));
            }
        }
        Map<String, CompiledField> fieldsByLowerName = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            fieldsByLowerName.put(field.getName().toLowerCase(Locale.ROOT), field);
        }
        for (CompiledInvariant invariant : concept.getInvariants()) {
            if (!"unique".equalsIgnoreCase(invariant.getType()) || invariant.getFields().size() < 2) {
                continue;
            }
            List<String> columns = new ArrayList<>();
            for (String fieldName : invariant.getFields()) {
                CompiledField field = fieldsByLowerName.get(fieldName.toLowerCase(Locale.ROOT));
                if (field != null) {
                    columns.add(SqlIdentifierSupport.columnName(field));
                }
            }
            if (columns.size() < 2) {
                continue;
            }
            specs.add(new UniqueConstraintDecl(truncate("uq_" + table + "_" + String.join("_", columns)), List.copyOf(columns), true));
        }
        for (CompiledIndex index : concept.getIndexes()) {
            if (!index.isUnique()) {
                continue;
            }
            List<String> columns = new ArrayList<>();
            for (String fieldName : index.getFields()) {
                CompiledField field = fieldsByLowerName.get(fieldName.toLowerCase(Locale.ROOT));
                if (field != null) {
                    columns.add(SqlIdentifierSupport.columnName(field));
                }
            }
            if (columns.isEmpty()) {
                continue;
            }
            String baseName = (index.getName() != null && !index.getName().isBlank())
                    ? index.getName()
                    : String.join("_", columns);
            specs.add(new UniqueConstraintDecl(truncate("uqx_" + table + "_" + baseName), List.copyOf(columns), true));
        }
        return specs;
    }

    /**
     * LNCH-1 P2 (2.4): new table name -> previous table name, for a concept declaring
     * {@code renamedFrom} -- but ONLY when the rename implies an actual physical table rename.
     * An explicit {@code tableName} override is a property of the table's physical identity, not
     * of the concept's authoring name (that's the whole point of declaring one), so a concept
     * rename does not by itself change an overridden table's physical name; in that case the old
     * and new physical names are identical and this returns {@code null} (a no-op, not a rename).
     * Reuses {@link SqlIdentifierSupport#tableName(String, String)} for both the "is this an
     * override" check and the old-name derivation -- never re-deriving the
     * toSnakePlural/safeSqlIdentifier convention by hand (guardrail 11).
     *
     * <p>PK-2: a SECOND, independent rename trigger, for a pack-derived concept whose physical
     * table name changed because of the pack's own id/major-version qualifier -- NOT because the
     * concept's authoring name changed (it never does; {@code renamedFrom} stays blank for this
     * case). Compares the concept's real (new, physical) table name against what
     * {@link SqlIdentifierSupport#aliasPreservingTableName} would have produced pre-PK-2 (the same
     * alias-based derivation routes still use, see {@code ControllerEmitter}/{@code
     * BusinessUiEmitter}); a difference means this app's pack import predates PK-2 and needs an
     * in-place rename on this regeneration. Deliberately only checked in the {@code renamedFrom}-blank
     * branch: a plain bounded-context concept (the {@code physicallyIsolate} mechanism) computes
     * both values via the identical code path and is always equal, so it can never false-positive
     * here.
     *
     * <p>PK-4 Stage D: a THIRD trigger, inside the {@code renamedFrom}-non-blank branch, for a
     * migration-chain-synthesized {@code renamedFrom} value (always containing {@code "::"}, which
     * a hand-authored one never does). This is exactly the "author-declared rename AND a
     * pack-version bump in the same regeneration" case the previous revision of this comment called
     * out as out-of-scope: the {@code explicitOverride} heuristic below cannot tell PK-2's own
     * qualifier-derived {@code tableName} apart from a hand-declared override (both simply differ
     * from the plain unqualified convention), so left unmodified it would silently reuse the
     * CURRENT qualified name as the "old" one and no-op a real cross-major rename -- found by
     * running the real end-to-end proof (a row surviving a multi-hop pack upgrade), not by review.
     */
    private static Map.Entry<String, String> conceptTableRename(CompiledConcept concept, List<CompiledContext> contexts) {
        String renamedFrom = concept.getRenamedFrom();
        if (renamedFrom == null || renamedFrom.isBlank()) {
            String currentTable = SqlIdentifierSupport.tableName(concept);
            String preMigrationTable = SqlIdentifierSupport.aliasPreservingTableName(concept, contexts);
            if (preMigrationTable.equals(currentTable)) {
                return null;
            }
            return Map.entry(currentTable, preMigrationTable);
        }
        String currentTable = SqlIdentifierSupport.tableName(concept);
        if (renamedFrom.contains("::")) {
            // PK-4 Stage D: a synthesized migration-chain marker (PackMigrationChainSynthesizer),
            // already fully physically qualified as "<oldPackId>_v<oldMajor>::<bareName>" -- never
            // something a human author would hand-write, since "::" is reserved DSL syntax for pack
            // qualification (an author-declared rename always names a bare concept, e.g. "User").
            // The explicit-override heuristic below exists to detect a HAND-declared tableName
            // override and reapply it to an old bare name; it cannot fire correctly here, because
            // PK-2's own qualifier-derived tableName looks IDENTICAL to a hand override from this
            // method's point of view (both differ from the plain unqualified convention), so it
            // would wrongly reuse the CURRENT qualified name as the "old" one and silently no-op a
            // real cross-major rename. The qualifier is already baked into renamedFrom itself, so
            // derive the old table name directly with no override at all.
            String oldTable = SqlIdentifierSupport.tableName(renamedFrom, null);
            if (oldTable.equals(currentTable)) {
                return null;
            }
            return Map.entry(currentTable, oldTable);
        }
        String conventionalCurrentTable = SqlIdentifierSupport.tableName(concept.getName(), null);
        String explicitOverride = currentTable.equals(conventionalCurrentTable) ? null : concept.getTableName();
        String oldTable = SqlIdentifierSupport.tableName(renamedFrom, explicitOverride);
        if (oldTable.equals(currentTable)) {
            return null;
        }
        return Map.entry(currentTable, oldTable);
    }

    /**
     * ENF-1 (2026-10-24): a natural-key anchor is unique per tenant, so a scalar bond to one references the
     * composite (tenant_id, anchor) key -- which also keeps a row from pointing at another tenant's anchor. A
     * bond to an id anchor stays single-column (ids are globally unique).
     */
    private static List<String> bondSourceColumns(Bond bond, String sourceColumn) {
        return bond.naturalKeyAnchor() ? List.of("tenant_id", sourceColumn) : List.of(sourceColumn);
    }

    private static List<String> bondTargetColumns(Bond bond) {
        return bond.naturalKeyAnchor() ? List.of("tenant_id", bond.anchorColumn()) : List.of(bond.anchorColumn());
    }

    /** fkt_ for the composite natural-key FK, so a database still holding the old single-column fk_ gets it added. */
    private static String bondConstraintPrefix(Bond bond) {
        return bond.naturalKeyAnchor() ? "fkt_" : "fk_";
    }

    private static boolean isConnectableAnchor(CompiledField field) {
        return field != null && "anchor".equalsIgnoreCase(field.getConnectable());
    }

    /**
     * Emits referential integrity for bonds: junction tables for
     * many-to-many bonds, and foreign keys (with the authored ON DELETE policy and, for natural-key
     * anchors, ON UPDATE CASCADE) for scalar bonds. Emitted after all tables and their unique
     * indexes exist so every referenced anchor column is already present.
     */
    private static void appendBonds(StringBuilder sql, CompiledModel model, DatabaseEngine engine,
            ReferentialActions actions) {
        appendJunctionTableShapes(sql, model, engine);
        appendBondConstraints(sql, model, engine, actions);
    }

    /**
     * REG-40 tactical hotfix (schema-engine rebuild plan, Part II): the CREATE-TABLE half of the
     * former monolithic {@code appendBonds}, extracted so R__ can emit a many-to-many bond's
     * junction table (self-healing a missing one on an upgrade) in the same CREATE-TABLE group as
     * the business tables, ahead of the additive ALTER TABLE section. A junction table has no
     * ALTER-eligible business columns of its own -- only structure -- so it belongs entirely here.
     */
    private static void appendJunctionTableShapes(StringBuilder sql, CompiledModel model, DatabaseEngine engine) {
        for (Bond bond : BondModelSupport.allBonds(model)) {
            if (bond.cardinality() != Cardinality.MANY_TO_MANY) {
                continue;
            }
            CompiledField sourceId = BondModelSupport.idField(bond.sourceConcept());
            String junctionTable = bond.junctionTable();
            String sourceColumn = SqlIdentifierSupport.sourceJunctionColumn(sourceId);
            String targetColumn = SqlIdentifierSupport.targetJunctionColumn(bond.anchorField());
            appendGuardedCreateTable(sql, engine, junctionTable,
                    "CREATE TABLE " + sqlId(engine, junctionTable) + " (\n"
                            + "  " + sqlId(engine, sourceColumn) + " "
                            + renderType(SqlTypeSupport.sqlType(sourceId), engine) + " NOT NULL,\n"
                            + "  " + sqlId(engine, targetColumn) + " "
                            + renderType(bond.effectiveSqlType(), engine) + " NOT NULL,\n"
                            + "  PRIMARY KEY (" + sqlId(engine, sourceColumn) + ", "
                            + sqlId(engine, targetColumn) + ")\n"
                            + ");");
            String sourceIndex = SqlIdentifierSupport.safeSqlIdentifier(
                    "idx_" + junctionTable + "_" + sourceColumn);
            appendGuardedCreateIndex(sql, engine, sourceIndex, junctionTable,
                    "CREATE INDEX " + sourceIndex + " ON " + sqlId(engine, junctionTable)
                            + " (" + sqlId(engine, sourceColumn) + ");");
            String targetIndex = SqlIdentifierSupport.safeSqlIdentifier(
                    "idx_" + junctionTable + "_" + targetColumn);
            appendGuardedCreateIndex(sql, engine, targetIndex, junctionTable,
                    "CREATE INDEX " + targetIndex + " ON " + sqlId(engine, junctionTable)
                            + " (" + sqlId(engine, targetColumn) + ");");
        }
    }

    /**
     * The FK-constraint half of the former monolithic {@code appendBonds} (junction-table FKs, then
     * scalar N:1/1:1 FKs), extracted so R__ can emit it AFTER both the CREATE-TABLE group ({@link
     * #appendBusinessTableShape}, {@link #appendJunctionTableShapes}) and the additive ALTER TABLE
     * section -- a bond FK may reference a column either group just created or restored.
     */
    private static void appendBondConstraints(StringBuilder sql, CompiledModel model, DatabaseEngine engine,
            ReferentialActions actions) {
        List<Bond> bonds = BondModelSupport.allBonds(model);
        if (bonds.isEmpty()) {
            return;
        }

        // Junction-table FKs (N:M bonds).
        for (Bond bond : bonds) {
            if (bond.cardinality() != Cardinality.MANY_TO_MANY) {
                continue;
            }
            CompiledField sourceId = BondModelSupport.idField(bond.sourceConcept());
            String junctionTable = bond.junctionTable();
            String sourceColumn = SqlIdentifierSupport.sourceJunctionColumn(sourceId);
            String targetColumn = SqlIdentifierSupport.targetJunctionColumn(bond.anchorField());
            // Source-side FK is always CASCADE: a junction row is membership owned by its source.
            String sourceConstraint = SqlIdentifierSupport.safeSqlIdentifier("fk_" + junctionTable + "_" + sourceColumn);
            String sourceConstraintSql = "ALTER TABLE " + sqlId(engine, junctionTable)
                    + " ADD CONSTRAINT " + sourceConstraint
                    + " FOREIGN KEY (" + sqlId(engine, sourceColumn) + ")"
                    + " REFERENCES " + sqlId(engine, bond.sourceTable())
                    + " (" + sqlId(engine, SqlIdentifierSupport.columnName(sourceId)) + ")"
                    + actions.junctionSourceClause(bond);
            sql.append(addConstraintIfMissing(engine, junctionTable, sourceConstraint, sourceConstraintSql));
            String targetConstraint = SqlIdentifierSupport.safeSqlIdentifier("fk_" + junctionTable + "_" + targetColumn);
            String targetConstraintSql = "ALTER TABLE " + sqlId(engine, junctionTable)
                    + " ADD CONSTRAINT " + targetConstraint
                    + " FOREIGN KEY (" + sqlId(engine, targetColumn) + ")"
                    + " REFERENCES " + sqlId(engine, bond.targetTable())
                    + " (" + sqlId(engine, bond.anchorColumn()) + ")"
                    + actions.clause(bond);
            sql.append(addConstraintIfMissing(engine, junctionTable, targetConstraint, targetConstraintSql)).append("\n");
        }

        // Foreign keys for scalar (N:1 / 1:1) bonds.
        for (Bond bond : bonds) {
            if (bond.cardinality() == Cardinality.MANY_TO_MANY) {
                continue;
            }
            String constraint = SqlIdentifierSupport.safeSqlIdentifier(
                    bondConstraintPrefix(bond) + bond.sourceTable() + "_" + bond.sourceColumn());
            String constraintSql = "ALTER TABLE " + sqlId(engine, bond.sourceTable())
                    + " ADD CONSTRAINT " + constraint
                    + " FOREIGN KEY (" + String.join(", ", sqlIds(engine, bondSourceColumns(bond, bond.sourceColumn()))) + ")"
                    + " REFERENCES " + sqlId(engine, bond.targetTable())
                    + " (" + String.join(", ", sqlIds(engine, bondTargetColumns(bond))) + ")"
                    + actions.clause(bond);
            sql.append(addConstraintIfMissing(engine, bond.sourceTable(), constraint, constraintSql));
        }
        sql.append("\n");
    }

    private static String addConstraintIfMissing(
            DatabaseEngine engine,
            String tableName,
            String constraintName,
            String addConstraintSql
    ) {
        // Both arms of the engine switch this method used to hold are now dialect methods: Postgres
        // guards with a DO $$ ... $$ catalog check over INFORMATION_SCHEMA.TABLE_CONSTRAINTS, H2 with
        // ADD CONSTRAINT IF NOT EXISTS (REG-38 -- this lands in a Flyway *repeatable* migration,
        // so the statement has to be idempotent). Those are different SHAPES, not different keywords,
        // which is exactly the kind of difference an emitter should not be carrying. MySQL and SQL
        // Server, neither of which has an anonymous DO block, now extend one dialect method instead
        // of adding a third arm here.
        return engine.dialect().guardedConstraintDdl(constraintName, tableName, addConstraintSql);
    }

    private static String sqlLiteral(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    /**
     * LNCH-1 P6 (task 6.1): the per-concept manifest-shaped metadata computation extracted
     * verbatim from {@link #emitManifest}'s former inline loop (behavior-preserving refactor --
     * {@code emitManifest} now calls this method instead of duplicating it, so the two callers can
     * never independently drift). Public so
     * {@code com.npdev.generator.schemaevolution.MigrationPlanEmitter} can call the SAME production
     * computation for BOTH the new and the previous compiled model when building a migration-plan
     * preview, instead of re-deriving additive-eligibility / unique-constraint / required-default
     * determination by hand (guardrail 11's "reuse the production method" discipline, applied to
     * this generator-only concern -- there is no RuntimeHost equivalent to share via the DSL module
     * here, since RuntimeHost never computes this FROM a model; it only ever reads it back out of
     * the manifest this method feeds).
     *
     * <p>Always computes for every concept in {@code model} regardless of
     * {@code GeneratedDatabasePlan#createBusinessTables()} -- that flag is a caller concern
     * ({@link #emitManifest} substitutes {@link BusinessTableMetadata#empty()} when it is false;
     * {@code MigrationPlanEmitter} makes its own equivalent decision against whichever plan/db
     * definition it was given).
     */
    public static BusinessTableMetadata computeBusinessTableMetadata(CompiledModel model) {
        List<String> businessTables = model.getConcepts().stream().map(SqlIdentifierSupport::tableName).toList();
        Map<String, List<String>> businessTableColumns = new LinkedHashMap<>();
        Map<String, List<String>> businessTableAdditiveColumns = new LinkedHashMap<>();
        Map<String, Map<String, String>> businessTableColumnTypes = new LinkedHashMap<>();
        Map<String, Map<String, String>> businessTableRenamedColumns = new LinkedHashMap<>();
        Map<String, Map<String, String>> businessTableColumnUids = new LinkedHashMap<>();
        Map<String, String> businessTableUids = new LinkedHashMap<>();
        Map<String, String> businessTableRenames = new LinkedHashMap<>();
        Map<String, List<String>> businessTableRequiredColumns = new LinkedHashMap<>();
        Map<String, Map<String, String>> businessTableColumnDefaultLiterals = new LinkedHashMap<>();
        Map<String, List<String>> businessTableExpressionDefaultColumns = new LinkedHashMap<>();
        Map<String, Map<String, String>> businessTableColumnDefaultExpressions = new LinkedHashMap<>();
        Map<String, List<UniqueConstraintDecl>> businessTableUniqueConstraints = new LinkedHashMap<>();
        Map<String, List<ForeignKeyDecl>> businessTableForeignKeys = new LinkedHashMap<>();
        Map<String, List<IndexDecl>> businessTableIndexes = new LinkedHashMap<>();

        Map<String, CompiledConcept> conceptsByName = BondModelSupport.conceptsByName(model);
        // REG-129: same computation appendBusinessTableConstraints's two callers already use to
        // feed appendSecondaryIndexes -- collectIndexes needs the identical per-concept field set
        // so businessTableIndexes describes exactly what that DDL creates, not a narrower view of it.
        Map<String, Set<String>> implicitIndexFields = collectImplicitIndexFields(model);
        for (CompiledConcept concept : model.getConcepts()) {
            String table = SqlIdentifierSupport.tableName(concept);
            businessTableColumns.put(table, fullColumnNames(concept, conceptsByName));
            businessTableAdditiveColumns.put(table, additiveColumnNames(concept, conceptsByName));
            businessTableColumnTypes.put(table, columnTypes(concept, conceptsByName));
            Map<String, String> renames = columnRenames(concept, conceptsByName);
            if (!renames.isEmpty()) {
                businessTableRenamedColumns.put(table, renames);
            }
            Map<String, String> uids = columnUids(concept, conceptsByName);
            if (!uids.isEmpty()) {
                businessTableColumnUids.put(table, uids);
            }
            if (concept.getUid() != null && !concept.getUid().isBlank()) {
                businessTableUids.put(table, concept.getUid());
            }
            Map.Entry<String, String> tableRename = conceptTableRename(concept, model.getContexts());
            if (tableRename != null) {
                businessTableRenames.put(tableRename.getKey(), tableRename.getValue());
            }
            List<String> requiredColumns = requiredColumnNames(concept, conceptsByName);
            if (!requiredColumns.isEmpty()) {
                businessTableRequiredColumns.put(table, requiredColumns);
            }
            Map<String, String> defaultLiterals = columnDefaultLiterals(concept, conceptsByName);
            if (!defaultLiterals.isEmpty()) {
                businessTableColumnDefaultLiterals.put(table, defaultLiterals);
            }
            List<String> expressionDefaults = expressionDefaultColumnNames(concept, conceptsByName);
            if (!expressionDefaults.isEmpty()) {
                businessTableExpressionDefaultColumns.put(table, expressionDefaults);
            }
            // Move 9 B1 (docs/ACCEPTED_BOUNDARIES.md B2): the expression TEXT itself, not just which
            // columns declare one -- expressionDefaultColumnNames only ever carried the column name,
            // leaving the runtime's dry-run preview/backfill with nothing to actually evaluate.
            Map<String, String> defaultExpressions = columnDefaultExpressions(concept, conceptsByName);
            if (!defaultExpressions.isEmpty()) {
                businessTableColumnDefaultExpressions.put(table, defaultExpressions);
            }
            List<UniqueConstraintDecl> uniqueConstraints = collectUniqueConstraints(concept, table);
            if (!uniqueConstraints.isEmpty()) {
                businessTableUniqueConstraints.put(table, uniqueConstraints);
            }
            // SER-G8: the FKs and indexes this concept's DDL creates, recorded in the manifest so the
            // runtime can VERIFY them (ExternallyManaged full-shape check) instead of being blind to
            // the FK/index dimension entirely. Same source of truth as the DDL emitted above.
            List<ForeignKeyDecl> foreignKeys = collectForeignKeys(concept, conceptsByName);
            if (!foreignKeys.isEmpty()) {
                businessTableForeignKeys.put(table, foreignKeys);
            }
            List<IndexDecl> indexes = collectIndexes(concept, conceptsByName, uniqueConstraints,
                    implicitIndexFields.getOrDefault(concept.getName().toLowerCase(Locale.ROOT), Set.of()));
            if (!indexes.isEmpty()) {
                businessTableIndexes.put(table, indexes);
            }
        }

        return new BusinessTableMetadata(
                businessTables,
                businessTableColumns,
                businessTableAdditiveColumns,
                businessTableColumnTypes,
                businessTableRenamedColumns,
                businessTableRenames,
                businessTableRequiredColumns,
                businessTableColumnDefaultLiterals,
                businessTableExpressionDefaultColumns,
                businessTableUniqueConstraints,
                businessTableForeignKeys,
                businessTableIndexes,
                businessTableColumnDefaultExpressions,
                businessTableColumnUids,
                businessTableUids
        );
    }

    /** SER-G8: a foreign key the model declares, for manifest emission. Carries no NAME — the runtime
     *  matches by column set + referenced table, because constraint names are engine-generated. */
    public record ForeignKeyDecl(List<String> columns, String referencedTable, List<String> referencedColumns) {
    }

    /** SER-G8: an index the model declares, for manifest emission. Carries no NAME, for the same reason
     *  as {@link ForeignKeyDecl}. */
    public record IndexDecl(List<String> columns, boolean unique) {
    }

    /** See {@link #computeBusinessTableMetadata}. */
    public record BusinessTableMetadata(
            List<String> businessTables,
            Map<String, List<String>> businessTableColumns,
            Map<String, List<String>> businessTableAdditiveColumns,
            Map<String, Map<String, String>> businessTableColumnTypes,
            Map<String, Map<String, String>> businessTableRenamedColumns,
            Map<String, String> businessTableRenames,
            Map<String, List<String>> businessTableRequiredColumns,
            Map<String, Map<String, String>> businessTableColumnDefaultLiterals,
            Map<String, List<String>> businessTableExpressionDefaultColumns,
            Map<String, List<UniqueConstraintDecl>> businessTableUniqueConstraints,
            Map<String, List<ForeignKeyDecl>> businessTableForeignKeys,
            Map<String, List<IndexDecl>> businessTableIndexes,
            // Move 9 B1 (docs/ACCEPTED_BOUNDARIES.md B2): added LAST, same SER-G8 convention as the FK/
            // index maps above -- absent from an older generated manifest simply means "no expression
            // defaults to preview," not a behavior change for any app built before this.
            Map<String, Map<String, String>> businessTableColumnDefaultExpressions,
            // REG-209 (B1 lift, package P7): added LAST, same convention as the expression-defaults
            // map above -- absent from an older generated manifest simply means "no uids declared."
            Map<String, Map<String, String>> businessTableColumnUids,
            // REG-305: the model's declared concept uid per table (table -> uid), so a concept renamed by
            // its uid alone is recognised as a table rename at boot. Added LAST; absent means "none".
            Map<String, String> businessTableUids
    ) {
        static BusinessTableMetadata empty() {
            return new BusinessTableMetadata(List.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                    Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    /** SER-G8: every scalar (N:1 / 1:1) bond field on this concept becomes one FK — the SAME (column -&gt;
     *  targetTable.anchor) relationship {@code appendBondConstraints}/the additive path emit as DDL. A
     *  many-to-many bond is not here: it has no column, its FKs live on its junction table. */
    private static List<ForeignKeyDecl> collectForeignKeys(
            CompiledConcept concept, Map<String, CompiledConcept> conceptsByName) {
        List<ForeignKeyDecl> foreignKeys = new ArrayList<>();
        for (CompiledField field : concept.getFields()) {
            Optional<Bond> bond = BondModelSupport.resolveBond(concept, field, conceptsByName);
            if (bond.isEmpty()) {
                continue;
            }
            Bond resolved = bond.get();
            if (resolved.cardinality() == Cardinality.MANY_TO_MANY) {
                // A many-to-many bond has NO scalar column on its source table -- its membership lives
                // in a junction table (appendJunctionTableShapes), whose own FKs are junction-table
                // DDL, not a business-table entry. Declaring a FK on "<field column>" here named a
                // column that fullColumnNames() never emits: the runtime's missing-FK diff reported
                // it forever, ExternallyManaged verification refused a correct database, and a
                // manifest-driven table creation (MissingTableCreationPass) hit "column not found".
                continue;
            }
            foreignKeys.add(new ForeignKeyDecl(
                    bondSourceColumns(resolved, SqlIdentifierSupport.columnName(field)),
                    resolved.targetTable(),
                    bondTargetColumns(resolved)));
        }
        return List.copyOf(foreignKeys);
    }

    /**
     * SER-G8: the indexes this concept's DDL creates. Deliberately does NOT include implicit
     * primary-key indexes: the runtime treats a live PK over the same columns as satisfying a
     * declared index, and the model never needs to ask for one.
     *
     * <p>REG-129: this used to describe only "one per unique constraint and one per bond column" --
     * two of the THREE categories {@link #appendBusinessTableConstraints}'s DDL actually creates.
     * The other two, {@link #appendSecondaryIndexes} (LNCH-6's implicit panel/query-driven
     * indexes, {@code idx_}-prefixed) and {@link #appendExplicitIndexes} (author-declared {@code
     * concept.indexes[]}, {@code idxx_}/{@code uqx_}-prefixed), were invisible to
     * {@code businessTableIndexes} -- confirmed on WmsOffice's live database: all 17 "FOREIGN"
     * findings B3's surplus classifier reported were exactly these, real NPDev-created indexes the
     * manifest simply never told it about (S8 Wave 2's own hard-stop calibration,
     * `reg129-manifest-index-drift.py`). Both are now folded in here, using the SAME
     * field-eligibility/resolution rules as their DDL-emitting counterparts, so the manifest never
     * drifts from what the DDL above it in this same class actually creates.
     *
     * <p>REG-145 (boundaries-2026-08-12 plan, B3.1's own re-measurement): REG-129's LNCH-6 branch
     * enumerated the right indexes but recorded the wrong COLUMNS -- {@code [column]} instead of the
     * DDL's actual {@code [tenant_id, column]} -- so {@code ConstraintSurplusClassifier}'s
     * order-sensitive match still never found them and kept reporting the same 17 findings as
     * FOREIGN, re-measured live against WmsOffice on current code. Fixed below.
     *
     * <p>The same mismatch was still there for the other two families: the unique entries (every unique
     * kind is {@code (tenant_id, cols...)} in the DDL) and the author {@code idxx_} entries were
     * declared as bare {@code [cols...]}. Both now carry the leading {@code tenant_id}, and the
     * scalar-bond {@code ixfk_} entries come from {@link #foreignKeyIndexes}, the decision the DDL
     * reads too. Not declared at all, by R5.4's design: the unique fields, compound uniques and
     * author unique indexes of a SOFT-DELETE concept ({@link #collectUniqueConstraints}), whose
     * physical shape depends on the engine.
     */
    private static List<IndexDecl> collectIndexes(
            CompiledConcept concept, Map<String, CompiledConcept> conceptsByName,
            List<UniqueConstraintDecl> uniqueConstraints, Set<String> implicitIndexFields) {
        List<IndexDecl> indexes = new ArrayList<>();
        // Every unique kind (single-field ux_/uqt_, compound uq_, author uqx_) is created as
        // (tenant_id, cols...) -- UniqueConstraintDecl keeps the BARE columns plus tenantScoped, which
        // is the contract UniqueConstraintPass reads, so businessTableUniqueConstraints is unchanged.
        // The index declaration, though, describes the physical index, and the runtime matches it by
        // columns (ExternalSchemaVerification / SchemaDiffEngine by set, ConstraintSurplusClassifier by
        // ORDER), so it has to carry the leading tenant_id exactly as the DDL does (REG-145 again).
        for (UniqueConstraintDecl unique : uniqueConstraints) {
            indexes.add(new IndexDecl(
                    unique.tenantScoped() ? tenantComposite(unique.columns()) : List.copyOf(unique.columns()),
                    true));
        }
        // Scalar-bond foreign-key indexes. The SAME foreignKeyIndexes() decision appendForeignKeyIndexes
        // emits as DDL on the engines that do not index a FK themselves (PostgreSQL, SQL Server), so the
        // declared columns -- and their ORDER, which ConstraintSurplusClassifier matches -- are the DDL's
        // by construction. On H2/MySQL the engine builds the identical index when it adds the FK, so the
        // declaration holds there too. A bond whose FK is already served by a tenant-composite index
        // contributes no entry here; that index is declared below / above under its own columns.
        // A many-to-many bond has no column to index; its junction table carries its own indexes.
        for (ForeignKeyIndex foreignKeyIndex : foreignKeyIndexes(concept, conceptsByName, implicitIndexFields)) {
            indexes.add(new IndexDecl(List.copyOf(foreignKeyIndex.columns()), false));
        }

        Map<String, CompiledField> fieldsByLowerName = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            fieldsByLowerName.put(field.getName().toLowerCase(Locale.ROOT), field);
        }

        // LNCH-6 secondary indexes (appendSecondaryIndexes): same skip-id/skip-unique/dedupe rule.
        //
        // REG-145: appendSecondaryIndexes always creates a TENANT-COMPOSITE index, "(tenant_id,
        // column)" -- but this branch (added by REG-129 to make these indexes visible to
        // businessTableIndexes at all) recorded just "[column]", missing the leading tenant_id.
        // ConstraintSurplusClassifier's column match is order-sensitive, so a live "(tenant_id,
        // column)" index never matched this single-column declaration -- REG-129 widened the
        // manifest to ENUMERATE these indexes but got the column list wrong, so B3's classifier
        // still reported all of them as FOREIGN (re-measured live against WmsOffice, still the
        // exact same 17 findings post-REG-129). Column order must match the DDL's exactly.
        if (implicitIndexFields != null && !implicitIndexFields.isEmpty()) {
            Set<String> emittedColumns = new LinkedHashSet<>();
            for (String fieldName : implicitIndexFields) {
                CompiledField field = fieldsByLowerName.get(fieldName.toLowerCase(Locale.ROOT));
                if (field == null || field.isId() || field.isUnique()) {
                    continue;
                }
                String column = SqlIdentifierSupport.columnName(field);
                if (emittedColumns.add(column.toLowerCase(Locale.ROOT))) {
                    indexes.add(new IndexDecl(List.of("tenant_id", column), false));
                }
            }
        }

        // Author-declared concept.indexes[] (appendExplicitIndexes) -- NON-unique half only. A
        // unique explicit index is already collected above via uniqueConstraints:
        // collectUniqueConstraints (this class, ~line 945) independently walks concept.getIndexes()
        // for index.isUnique() and adds a uqx_-prefixed UniqueConstraintDecl -- the exact same
        // "uqx_" naming appendExplicitIndexes' unique branch uses for its DDL. Re-adding it here
        // too would double the manifest entry for the SAME real constraint.
        //
        // The DDL (appendExplicitIndexes) creates "(tenant_id, cols...)" for EVERY author index, so the
        // declaration is tenant-composite too -- the same REG-145 mismatch the implicit indexes had,
        // left behind here: a bare "[cols]" never matched the live index, so the diff reported it as a
        // missing index and the surplus classifier called the live one FOREIGN.
        for (CompiledIndex index : concept.getIndexes()) {
            if (index.isUnique()) {
                continue;
            }
            List<String> columns = new ArrayList<>();
            for (String fieldName : index.getFields()) {
                CompiledField field = fieldsByLowerName.get(fieldName.toLowerCase(Locale.ROOT));
                if (field != null) {
                    columns.add(SqlIdentifierSupport.columnName(field));
                }
            }
            if (!columns.isEmpty()) {
                // A declaration is a column list matched as a set/order, so an author index whose
                // columns another index already declared (an LNCH-6 index, say) adds nothing new.
                IndexDecl declared = new IndexDecl(tenantComposite(columns), false);
                if (!indexes.contains(declared)) {
                    indexes.add(declared);
                }
            }
        }

        return List.copyOf(indexes);
    }

    /**
     * The column list of a tenant-composite index as the DDL writes it: {@code tenant_id} first.
     * Every business table carries {@code tenant_id} unconditionally (appendBusinessTableShape), and
     * every per-field/compound unique, secondary and author index leads with it.
     */
    private static List<String> tenantComposite(List<String> columns) {
        List<String> composite = new ArrayList<>(columns.size() + 1);
        composite.add("tenant_id");
        composite.addAll(columns);
        return List.copyOf(composite);
    }

    private static void emitManifest(
            CompiledModel model,
            Path resourcesRoot,
            GeneratedDatabasePlan plan,
            Path modelSourcePath,
            List<String> migrationPlanItemStableStrings,
            String destructiveAcknowledgmentToken
    ) throws Exception {
        List<String> internalTables = plan.createInternalTables()
                ? NpdevInternalTables.all().stream().map(InternalTableDefinition::name).toList()
                : List.of();
        BusinessTableMetadata businessMetadata = plan.createBusinessTables()
                ? computeBusinessTableMetadata(model)
                : BusinessTableMetadata.empty();
        List<String> businessTables = businessMetadata.businessTables();
        Map<String, List<String>> businessTableColumns = businessMetadata.businessTableColumns();
        Map<String, List<String>> businessTableAdditiveColumns = businessMetadata.businessTableAdditiveColumns();
        Map<String, Map<String, String>> businessTableColumnTypes = businessMetadata.businessTableColumnTypes();
        Map<String, Map<String, String>> businessTableRenamedColumns = businessMetadata.businessTableRenamedColumns();
        Map<String, String> businessTableRenames = businessMetadata.businessTableRenames();
        Map<String, List<String>> businessTableRequiredColumns = businessMetadata.businessTableRequiredColumns();
        Map<String, Map<String, String>> businessTableColumnDefaultLiterals = businessMetadata.businessTableColumnDefaultLiterals();
        Map<String, List<String>> businessTableExpressionDefaultColumns = businessMetadata.businessTableExpressionDefaultColumns();
        Map<String, Map<String, String>> businessTableColumnDefaultExpressions = businessMetadata.businessTableColumnDefaultExpressions();
        Map<String, List<Map<String, Object>>> businessTableUniqueConstraints = new LinkedHashMap<>();
        for (Map.Entry<String, List<UniqueConstraintDecl>> entry : businessMetadata.businessTableUniqueConstraints().entrySet()) {
            List<Map<String, Object>> encoded = new ArrayList<>();
            for (UniqueConstraintDecl decl : entry.getValue()) {
                Map<String, Object> encodedDecl = new LinkedHashMap<>();
                encodedDecl.put("name", decl.name());
                encodedDecl.put("columns", decl.columns());
                encodedDecl.put("tenantScoped", decl.tenantScoped());
                encoded.add(encodedDecl);
            }
            businessTableUniqueConstraints.put(entry.getKey(), encoded);
        }

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaRealizationVersion", "1");
        manifest.put("engine", plan.engine().externalName());
        manifest.put("storageMode", plan.storageMode());
        manifest.put("physicalDatabase", plan.jdbc());
        manifest.put("database", databaseIdentity(plan));
        manifest.put("schemaFingerprint", plan.schemaFingerprint());
        // Insertion-ordered, not Map.of(...): java.util.Map.of with 2+ entries produces an
        // ImmutableCollections.MapN whose iteration order is randomized per-JVM by
        // ImmutableCollections.SALT, which Jackson would otherwise serialize in that varying order
        // -- the GATE-DET-1 byte-nondeterminism mechanism. This emitter's OBJECT_MAPPER happens to
        // enable ORDER_MAP_ENTRIES_BY_KEYS, which today re-sorts every map (nested ones included) by
        // key at write time and so masks the hazard for schema-realization-manifest.json -- unlike
        // FinalAppAssembler's plain mapper, whose identical storageBoundary Map.of did flip run to
        // run (the original T10 bug). We do NOT rely on that global flag to compensate for a
        // per-site Map.of: this manifest is what SchemaLifecycleExecutor reads at boot, so keep each
        // nested object insertion-ordered and the determinism guarantee local.
        Map<String, Object> schemaLifecycle = new LinkedHashMap<>();
        schemaLifecycle.put("strategy", plan.schemaLifecycle().strategy().externalName());
        schemaLifecycle.put("allowDestructiveRecreate", plan.schemaLifecycle().allowDestructiveRecreate());
        schemaLifecycle.put("scope", plan.schemaLifecycle().scope());
        schemaLifecycle.put("destructiveRecreateConfirmation", plan.schemaLifecycle().destructiveRecreateConfirmation());
        // REG-7.1: whether NPDev owns this app's schema DDL. Absent from every manifest emitted
        // before this field existed -- SchemaLifecycleExecutor#loadManifest defaults a missing key to
        // "NpdevManaged", today's only behavior, so a pre-existing manifest is unaffected.
        schemaLifecycle.put("ownership", plan.schemaLifecycle().ownership().externalName());
        manifest.put("schemaLifecycle", schemaLifecycle);
        manifest.put("internalTables", internalTables);
        manifest.put("businessTables", businessTables);
        manifest.put("businessTableColumns", businessTableColumns);
        manifest.put("businessTableAdditiveColumns", businessTableAdditiveColumns);
        manifest.put("businessTableColumnTypes", businessTableColumnTypes);
        manifest.put("businessTableRenamedColumns", businessTableRenamedColumns);
        manifest.put("businessTableColumnUids", businessMetadata.businessTableColumnUids());
        manifest.put("businessTableUids", businessMetadata.businessTableUids());
        manifest.put("businessTableRenames", businessTableRenames);
        // LNCH-1 Phase 5.
        manifest.put("businessTableRequiredColumns", businessTableRequiredColumns);
        manifest.put("businessTableColumnDefaultLiterals", businessTableColumnDefaultLiterals);
        manifest.put("businessTableExpressionDefaultColumns", businessTableExpressionDefaultColumns);
        // Move 9 B1 (docs/ACCEPTED_BOUNDARIES.md B2): the expression TEXT itself (see
        // columnDefaultExpressions's javadoc) -- absent from every manifest emitted before this,
        // which SchemaManifestLoader defaults to an empty map, so a pre-existing app is unaffected.
        manifest.put("businessTableColumnDefaultExpressions", businessTableColumnDefaultExpressions);
        manifest.put("businessTableUniqueConstraints", businessTableUniqueConstraints);
        // SER-G8: the model's declared FKs/indexes, encoded name-lessly (the runtime matches by column
        // set, since constraint/index names are engine-generated and differ across H2/Postgres).
        Map<String, List<Map<String, Object>>> encodedForeignKeys = new LinkedHashMap<>();
        for (Map.Entry<String, List<ForeignKeyDecl>> entry : businessMetadata.businessTableForeignKeys().entrySet()) {
            List<Map<String, Object>> encoded = new ArrayList<>();
            for (ForeignKeyDecl decl : entry.getValue()) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("columns", decl.columns());
                one.put("referencedTable", decl.referencedTable());
                one.put("referencedColumns", decl.referencedColumns());
                encoded.add(one);
            }
            encodedForeignKeys.put(entry.getKey(), encoded);
        }
        Map<String, List<Map<String, Object>>> encodedIndexes = new LinkedHashMap<>();
        for (Map.Entry<String, List<IndexDecl>> entry : businessMetadata.businessTableIndexes().entrySet()) {
            List<Map<String, Object>> encoded = new ArrayList<>();
            for (IndexDecl decl : entry.getValue()) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("columns", decl.columns());
                one.put("unique", decl.unique());
                encoded.add(one);
            }
            encodedIndexes.put(entry.getKey(), encoded);
        }
        manifest.put("businessTableForeignKeys", encodedForeignKeys);
        manifest.put("businessTableIndexes", encodedIndexes);
        // LNCH-1 Phase 6 (task 6.3): the destructive-item stable strings from a migration plan
        // computed THIS generation pass (empty when none was computed -- see this method's caller,
        // SchemaRealizationEmitter#emit's 5-arg overload). Lets the runtime executor's agreement
        // check print both "what the plan expected" and "what it found live at boot" when they
        // disagree (model drift between plan-generation time and boot time).
        manifest.put("migrationPlanItemStableStrings", migrationPlanItemStableStrings);
        // LNCH-1 Phase 6 (task 6.2b): the itemized destructive-acknowledgment token, threaded
        // verbatim from GeneratorMain's optional --destructiveAcknowledgment CLI flag. "" (the
        // default) never equals a real computed token, so an app generated without this flag is
        // unaffected -- SchemaLifecycleExecutor's Phase 4 token check still refuses exactly as
        // before, or an operator can now supply this at generation time instead of hand-editing the
        // manifest.
        manifest.put("destructiveAcknowledgment", destructiveAcknowledgmentToken == null ? "" : destructiveAcknowledgmentToken);
        // Insertion-ordered, not Map.of(...) -- see the schemaLifecycle comment above for the
        // ImmutableCollections.SALT mechanism this avoids.
        // PORT-1: these three used to be absolute paths from the AUTHORING machine, shipped inside
        // the app in src/main/resources. `internal` was the worst of them -- it was resolved by
        // walking up looking for a directory literally named "NPDev_General" (REG-144's predicate,
        // in a twelfth place nobody had counted) and the answer never varies, so it is now the
        // constant it always was. `business` and `database` are recorded relative to the app's own
        // authoring directory, which says exactly as much as the absolute form did about WHICH
        // files, and nothing at all about whose machine.
        Path authoringAnchor = authoringAnchor(plan.definitionPath(), modelSourcePath);
        Map<String, Object> sourceOfTruth = new LinkedHashMap<>();
        sourceOfTruth.put("internal", INTERNAL_SCHEMA_SOURCE_PACKAGE);
        sourceOfTruth.put("business", authoringRelative(modelSourcePath, authoringAnchor));
        sourceOfTruth.put("database", authoringRelative(plan.definitionPath(), authoringAnchor));
        sourceOfTruth.put("pathsRelativeTo", "the app's authoring directory");
        manifest.put("sourceOfTruth", sourceOfTruth);
        manifest.put("fingerprintInputs", plan.fingerprintInputs());

        Path manifestPath = resourcesRoot.resolve("npdev").resolve("db").resolve("schema-realization-manifest.json");
        Files.createDirectories(manifestPath.getParent());
        Files.writeString(
                manifestPath,
                OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(manifest) + System.lineSeparator(),
                StandardCharsets.UTF_8
        );
    }

    private static void emitApplicationProperties(Path resourcesRoot, GeneratedDatabasePlan plan) throws Exception {
        StringBuilder out = new StringBuilder();
        out.append("npdev.database.engine=").append(plan.engine().externalName()).append("\n");
        out.append("npdev.database.requested-name=").append(plan.requestedDatabaseName()).append("\n");
        out.append("npdev.database.resolved-name=").append(plan.resolvedDatabaseName()).append("\n");
        out.append("npdev.database.name-source=").append(plan.databaseNameSource()).append("\n");
        out.append("npdev.database.instance-id=").append(plan.databaseInstanceId()).append("\n");
        out.append("npdev.database.data-root=").append(plan.resolvedDataRoot()).append("\n");
        out.append("npdev.storage.mode=").append(plan.storageMode()).append("\n");
        out.append("npdev.schema.fingerprint=").append(plan.schemaFingerprint()).append("\n");
        out.append("npdev.schema.lifecycle.strategy=").append(plan.schemaLifecycle().strategy().externalName()).append("\n");
        out.append("npdev.schema.lifecycle.allow-destructive-recreate=").append(plan.schemaLifecycle().allowDestructiveRecreate()).append("\n");
        out.append("npdev.schema.lifecycle.scope=").append(plan.schemaLifecycle().scope()).append("\n");
        out.append("npdev.schema.lifecycle.destructive-recreate-confirmation=")
                .append(plan.schemaLifecycle().destructiveRecreateConfirmation()).append("\n");
        out.append("npdev.schema.lifecycle.ownership=").append(plan.schemaLifecycle().ownership().externalName()).append("\n");
        if (plan.jdbc()) {
            out.append("spring.datasource.url=").append(plan.jdbcUrl()).append("\n");
            out.append("spring.datasource.driver-class-name=").append(plan.driverClassName()).append("\n");
            out.append("spring.datasource.username=").append(plan.username()).append("\n");
            out.append("spring.datasource.password=").append(plan.password()).append("\n");
            out.append("spring.flyway.enabled=true\n");
            out.append("spring.flyway.locations=classpath:db/schema-realization\n");
            out.append("spring.jpa.hibernate.ddl-auto=validate\n");
        } else {
            out.append("spring.autoconfigure.exclude=")
                    .append("org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,")
                    .append("org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration,")
                    .append("org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration,")
                    .append("org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration\n");
            out.append("spring.flyway.enabled=false\n");
            out.append("spring.jpa.hibernate.ddl-auto=none\n");
        }
        Files.writeString(resourcesRoot.resolve("application-npdev-db.properties"), out.toString(), StandardCharsets.UTF_8);
    }

    private static Map<String, Object> databaseIdentity(GeneratedDatabasePlan plan) {
        Map<String, Object> database = new LinkedHashMap<>();
        database.put("requestedDatabaseName", plan.requestedDatabaseName());
        database.put("resolvedDatabaseName", plan.resolvedDatabaseName());
        database.put("databaseNameSource", plan.databaseNameSource());
        database.put("resolvedDataRoot", plan.resolvedDataRoot());
        database.put("databaseInstanceId", plan.databaseInstanceId());
        database.put("containerName", plan.containerName());
        database.put("host", plan.host());
        database.put("hostPort", plan.hostPort());
        database.put("jdbcUrl", plan.jdbcUrl());
        // Insertion-ordered, not Map.of(...) -- see the schemaLifecycle comment in
        // writeSchemaRealizationManifest for the ImmutableCollections.SALT mechanism this avoids.
        // This nested object lands in the same schema-realization-manifest.json.
        Map<String, Object> dbeaver = new LinkedHashMap<>();
        dbeaver.put("host", plan.dbeaverHost());
        dbeaver.put("port", plan.dbeaverPort());
        dbeaver.put("database", plan.dbeaverDatabase());
        dbeaver.put("username", plan.dbeaverUsername());
        dbeaver.put("ssl", "disabled");
        database.put("dbeaver", dbeaver);
        return database;
    }

    private static Map<String, Object> storeMetadata(CompiledModel model, GeneratedDatabasePlan plan) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("engine", plan.engine().externalName());
        out.put("storageMode", plan.storageMode());
        out.put("schemaFingerprint", plan.schemaFingerprint());
        out.put("internalStores", NpdevInternalTables.all().stream().map(InternalTableDefinition::name).toList());
        out.put("businessStores", model.getConcepts().stream().map(UserDatabaseDefinitionLoader::safeTable).toList());
        return out;
    }

    /*
     * ------------------------------------------------------------------------------------------
     * STOR-5: every guarded DDL statement leaves this class through the DIALECT.
     *
     * These three helpers exist so the fourteen emission sites below say WHAT they want (a table, an
     * index, a column, idempotently) and never HOW an engine spells the guard. Before them, each site
     * wrote `IF NOT EXISTS` inline -- PostgreSQL/H2 syntax, emitted unconditionally, which MySQL
     * accepts for tables only and SQL Server rejects entirely. NPDev's own first migration could
     * therefore not run on two of its four engines.
     *
     * A site that builds a statement and appends it raw is the bug coming back;
     * check-emitted-sql-portability.py scans the OUTPUT and check-dialect-sites.py scans THIS FILE,
     * so it now fails in seconds locally rather than after twelve minutes in CI.
     * ------------------------------------------------------------------------------------------
     */

    /** {@code CREATE TABLE t (...)} -> the engine's idempotent form, plus the script's blank line. */
    private static void appendGuardedCreateTable(StringBuilder sql, DatabaseEngine engine,
                                                 String table, String createStatement) {
        sql.append(guard(engine, d -> d.guardedCreateTable(table, createStatement), createStatement))
                .append("\n\n");
    }

    /** {@code CREATE [UNIQUE] INDEX i ON t (...)} -> the engine's idempotent form. */
    private static void appendGuardedCreateIndex(StringBuilder sql, DatabaseEngine engine,
                                                 String index, String table, String createStatement) {
        sql.append(guard(engine, d -> d.guardedCreateIndex(index, table, createStatement),
                createStatement)).append("\n");
    }

    /** R5.4: {@link SqlDialect#guardedDropIndexIfExists}'s own javadoc explains why this is needed
     *  alongside {@link #appendGuardedCreateIndex} rather than instead of it. */
    private static void appendGuardedDropIndex(StringBuilder sql, DatabaseEngine engine, String index, String table) {
        sql.append(guard(engine, d -> d.guardedDropIndexIfExists(index, table),
                "DROP INDEX IF EXISTS " + index + ";")).append("\n");
    }

    /** {@code ALTER TABLE t ADD COLUMN c TYPE} -> the engine's idempotent form. */
    private static void appendGuardedAddColumn(StringBuilder sql, DatabaseEngine engine,
                                               String table, String column, String alterStatement) {
        sql.append(guard(engine, d -> d.guardedAddColumn(table, column, alterStatement),
                alterStatement)).append("\n");
    }

    /**
     * Ask the dialect, unless there is no dialect to ask.
     *
     * <p>{@code IN_MEMORY} has no SQL at all, so {@link DatabaseEngine#dialect()} throws for it by
     * design. It also never reaches a database, so the PostgreSQL/H2 form is the harmless answer --
     * and stating that here keeps every call site free of the question.
     */
    private static String guard(DatabaseEngine engine,
                                java.util.function.Function<com.npdev.kernel.storage.sql.SqlDialect, String> ask,
                                String plainStatement) {
        if (engine == null || !engine.jdbc()) {
            return com.npdev.kernel.storage.sql.H2Dialect.INSTANCE == null
                    ? plainStatement
                    : ask.apply(com.npdev.kernel.storage.sql.H2Dialect.INSTANCE);
        }
        return ask.apply(engine.dialect());
    }

    /**
     * npdev-sql-identifier-quoting: one of THREE seams that turn a model name into SQL identifier text (STOR-6). All three
     * must ask SqlDialect.identifier(); quoting one alone leaves an app that builds, boots, and
     * cannot find its own table. Twin-pair rule: sql-identifier-quoting-three-seams.
     *
     * <p>A business identifier ready to embed in SQL: quoted only if THIS engine reserves it (STOR-6).
     *
     * <p><b>Why a helper and not a wrap at every call site.</b> The same {@code column} string is used
     * for two different purposes a few lines apart -- it goes INTO the SQL, and it goes into the
     * NAME of the index or constraint being created ({@code "ux_" + table + "_" + column}). Quoting
     * both would emit a constraint called {@code ux_items_"rank"}. So the raw name stays the name,
     * and this is called only where the identifier becomes SQL text.
     *
     * <p>Conditional, never universal: quoting everything would change the emitted DDL for every
     * existing app and, on Postgres, PIN the case of identifiers that are physically lower-case
     * today -- so an already-deployed database would stop matching. Measured on the corpus: 2 of 36
     * models contain a reserved identifier, and both were already broken on the engine that reserves
     * it, so nothing can regress.
     *
     * <p>The runtime side must apply the IDENTICAL rule -- {@code JdbcBusinessConceptStore} calls
     * {@code SqlDialect.identifier} for the same reason. A quoted table the runtime queries unquoted
     * is the twin-pair break in its worst form: the app builds, boots, and cannot find its own
     * tables. {@code twin-pair-registry.json} pins the two together.
     */
    /** {@link #sqlId} over a column list, for the sites that embed a whole list at once. */
    private static List<String> sqlIds(DatabaseEngine engine, List<String> rawIdentifiers) {
        return rawIdentifiers.stream().map(raw -> sqlId(engine, raw)).toList();
    }

    private static String sqlId(DatabaseEngine engine, String rawIdentifier) {
        if (engine == null || !engine.jdbc()) {
            return rawIdentifier;
        }
        return engine.dialect().identifier(rawIdentifier);
    }

    private static String renderType(String sqlType, DatabaseEngine engine) {
        if (sqlType == null || sqlType.isBlank()) {
            return "VARCHAR(255)";
        }
        // Was an `if (engine == H2_*)` block spelling H2's narrowing inline. Asking the dialect keeps
        // the answer in one place and is what a third engine will extend -- MySQL narrows more than
        // H2 does (no native UUID, a different TIMESTAMP spelling), and an inline branch here would
        // have had to grow a third arm that the emitter has no way to test.
        return engine.dialect().portableColumnType(sqlType.trim());
    }

    /**
     * The SQL type for one of NPDev's OWN internal columns.
     *
     * <p><b>{@code keyed} is not a refinement, it is the difference between an app that boots and one
     * that does not.</b> This method used to return a flat {@code "TEXT"} for every text column,
     * ignoring the engine entirely. Postgres and H2 index {@code TEXT} happily. MySQL refuses
     * (error 1170, "BLOB/TEXT column used in key specification without a key length") and SQL Server
     * cannot index {@code NVARCHAR(MAX)} either -- so {@code npdev_flow_instances}, whose primary key
     * is the {@code TEXT} column {@code execution_id}, could not be CREATED on either engine.
     *
     * <p>Found by CI run 31273275129 -- the first application-level probe to get past the missing
     * JDBC driver (STOR-4). It failed inside Flyway on first boot, which is the layer no unit test
     * and no Tier B vector reaches.
     *
     * <p>A column that participates in a primary key or an index therefore asks the dialect for a
     * type it can actually key on. Everything else keeps the engine's unbounded text, because
     * truncating a message or a JSON document to fit an index it is not in would be a data loss to
     * fix a problem that does not exist.
     */
    private static String renderInternalType(InternalColumnType type, DatabaseEngine engine,
                                             boolean keyed, boolean defaulted) {
        if (type == null) {
            return "VARCHAR(255)";
        }
        // EVERY branch asks the dialect. The keyed/TEXT split above was the first half of this fix;
        // the rest stayed hardcoded and was still wrong on SQL Server in a quieter, worse way:
        //
        //   TEXT       accepted but DEPRECATED on SQL Server; NVARCHAR(MAX) is the real answer
        //   TIMESTAMP  a SILENT WRONG ANSWER -- SQL Server's TIMESTAMP is a rowversion BINARY
        //              counter with no relationship to time at all. SqlServerDialect's own javadoc
        //              calls it "a genuinely dangerous false friend", and portableColumnType has
        //              answered DATETIME2(6) the whole time. Nothing asked it.
        //
        // Found by reading the emitted SQL Server script after the guarded-DDL fix let one exist at
        // all -- not by the portability linter, which is why the linter now knows both (STOR-5).
        if (engine == null || !engine.jdbc()) {
            return switch (type) {
                case TEXT, LARGE_TEXT, JSON_DOCUMENT -> "TEXT";
                case TIMESTAMP -> "TIMESTAMP";
                case INTEGER -> "INTEGER";
                case BIGINT -> "BIGINT";
            };
        }
        SqlDialect dialect = engine.dialect();
        return switch (type) {
            // Three roles, three answers -- see SqlDialect.defaultableTextColumnType(). `keyed` wins
            // when a column is both, because a key width is a hard engine limit while a default is
            // only a type restriction, and the keyable width satisfies both.
            case TEXT, LARGE_TEXT, JSON_DOCUMENT -> keyed
                    ? dialect.keyableTextColumnType()
                    : defaulted ? dialect.defaultableTextColumnType() : dialect.portableColumnType("TEXT");
            // portableColumnType, NOT timestampColumnType(). The difference is drift: asking for
            // the engine's PREFERRED timestamp gives H2 `TIMESTAMP WITH TIME ZONE`, which changes
            // output on an engine that was already correct and which the internal tables were
            // deliberately kept neutral of (SchemaRealizationEmitterInternalLogicalTypesTest asserts
            // exactly that, and caught this).
            //
            // portableColumnType asks the narrower question -- "rewrite this DECLARED type only if
            // you must" -- so H2 and Postgres keep plain TIMESTAMP and SQL Server gets DATETIME2(6),
            // which is the one place the neutral form is not merely unidiomatic but WRONG.
            case TIMESTAMP -> dialect.portableColumnType("TIMESTAMP");
            case INTEGER -> dialect.portableColumnType("INTEGER");
            case BIGINT -> dialect.portableColumnType("BIGINT");
        };
    }

    /**
     * Every column of {@code table} that a primary key or an index names.
     *
     * <p>Computed from the table's own declarations rather than a hand-kept list: a new index added
     * to an internal table in {@code com.npdev.kernel.dbschema} must not need a second edit here to
     * remain creatable on MySQL. That second edit is precisely what nobody would remember to make.
     */
    private static Set<String> keyedColumnsOf(InternalTableDefinition table) {
        Set<String> keyed = new LinkedHashSet<>(table.primaryKey().columns());
        for (InternalIndexDefinition index : table.indexes()) {
            keyed.addAll(index.columns());
        }
        return keyed;
    }

    private static String truncate(String value) {
        return SqlIdentifierSupport.safeSqlIdentifier(value);
    }

    /**
     * PORT-1: the authoring directory both source-of-truth paths are recorded relative to.
     *
     * <p>The nearest ancestor of the db definition (at most three levels up, which covers
     * {@code <App>/definition/...}, {@code <App>/Input/...} and {@code npdev init}'s flat layout)
     * that also contains the model. When they share no such ancestor -- a model deliberately kept
     * outside the app -- there is no honest relative answer and the caller falls back to file names.
     */
    private static Path authoringAnchor(Path definitionPath, Path modelSourcePath) {
        if (definitionPath == null) {
            return null;
        }
        Path anchor = definitionPath.toAbsolutePath().normalize().getParent();
        if (modelSourcePath == null) {
            return anchor;
        }
        Path model = modelSourcePath.toAbsolutePath().normalize();
        for (int up = 0; up < 3 && anchor != null; up++, anchor = anchor.getParent()) {
            if (model.startsWith(anchor)) {
                return anchor;
            }
        }
        return definitionPath.toAbsolutePath().normalize().getParent();
    }

    /**
     * PORT-1: {@code path} as a stranger can read it -- relative to {@code anchor}, or its file name
     * when it lies outside.
     *
     * <p>These three values ship INSIDE the app, in {@code src/main/resources}. Recording which
     * files an app was generated from is legitimate provenance; recording the author's drive letter
     * and folder layout to do it is not, and the absolute form is still kept where provenance
     * belongs -- {@code Reports/generation-run.json}, which is not part of the app.
     */
    private static String authoringRelative(Path path, Path anchor) {
        if (path == null) {
            return "";
        }
        Path normalized = path.toAbsolutePath().normalize();
        if (anchor != null && normalized.startsWith(anchor)) {
            return anchor.relativize(normalized).toString().replace('\\', '/');
        }
        Path name = normalized.getFileName();
        return name == null ? "" : name.toString();
    }
}
