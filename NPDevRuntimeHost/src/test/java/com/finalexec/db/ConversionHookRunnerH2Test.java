package com.finalexec.db;

import com.finalexec.db.schemastate.CurrentSchema;
import com.finalexec.db.schemastate.CurrentSchemaReader;
import com.finalexec.db.schemastate.SchemaDiff;
import com.finalexec.db.schemastate.SchemaDiffEngine;
import com.finalexec.db.schemastate.SchemaDiffItem;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SER-P7.5 (schema-engine rebuild, Phase 7): one test per numbered rule in {@link ConversionHookRunner}'s
 * javadoc/spec, against real H2. Fixture hooks live under {@code src/test/resources/db/conversion-hooks/}
 * (real classpath resources -- {@code ConversionHookRunner} loads via {@code classpath*:}) with claim
 * item-keys scoped to tables unique to each scenario, so they never cross-match another test's diff.
 */
class ConversionHookRunnerH2Test {

    private DataSource dataSource;
    private List<String[]> history;
    private ConversionHookRunner.HistoryWriter historyWriter;

    @BeforeEach
    void setUp() {
        String url = "jdbc:h2:mem:" + getClass().getSimpleName() + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        dataSource = new UrlDataSource(url);
        history = new ArrayList<>();
        historyWriter = (label, outcome, details) -> history.add(new String[] {label, outcome, String.valueOf(details)});
    }

    @AfterEach
    void tearDown() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
        }
    }

    @Test
    void rule1_noUnresolvedItemsIsANoOpWithNoHistory() throws SQLException {
        exec("CREATE TABLE p75_clean (id BIGINT PRIMARY KEY)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "p75_clean", Map.of("id", "BIGINT"), List.of("id"), List.of("id"));

        ConversionHookRunner.run(dataSource, manifest, historyWriter);

        assertTrue(history.isEmpty(), "a fully-converged diff must write zero history rows: " + history);
    }

    @Test
    void rule2_aHookThatClaimsNothingInScopeIsSkippedNotAnError() throws SQLException {
        // p75_other has a live-only column with no matching fixture hook -- proves stale hooks (every
        // fixture on the classpath that doesn't match) are silently skipped, not an error, and the
        // unrelated unresolved item is untouched.
        exec("CREATE TABLE p75_other (id BIGINT PRIMARY KEY, legacy VARCHAR(10))");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "p75_other", Map.of("id", "BIGINT"), List.of("id"), List.of("id"));

        ConversionHookRunner.run(dataSource, manifest, historyWriter);

        assertTrue(history.isEmpty(), "no hook claims this table; nothing should execute: " + history);
        assertTrue(unresolvedKeys(manifest).stream().anyMatch(k -> k.contains("p75_other") && k.contains("legacy")),
                "the unrelated item must remain unresolved -- ConversionHookRunner never touched it");
    }

    @Test
    void rule6_hookResolvesTheNeedsHookItem_bootGreenNoResidualNoToken() throws SQLException {
        exec("CREATE TABLE p75_resolve (id BIGINT PRIMARY KEY)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "p75_resolve", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                List.of("id"), List.of("id", "status"));

        Set<String> before = unresolvedKeys(manifest);
        assertTrue(before.stream().anyMatch(k -> k.startsWith("ADD_REQUIRED_COLUMN:p75_resolve:status")), before.toString());

        ConversionHookRunner.run(dataSource, manifest, historyWriter);

        Set<String> after = unresolvedKeys(manifest);
        assertTrue(after.isEmpty(), "the hook's own convert.sql added the column for real -- nothing left unresolved: " + after);

        List<String> outcomes = history.stream().map(row -> row[1]).toList();
        assertTrue(outcomes.contains("HOOK_STARTED"), outcomes.toString());
        assertTrue(outcomes.contains("HOOK_VERIFIED"), outcomes.toString());
        assertTrue(outcomes.contains("HOOK_APPLIED"), outcomes.toString());
        assertTrue(outcomes.contains("RESOLVED"), outcomes.toString());
        assertEquals(0L, singleLongQuery("SELECT COUNT(*) FROM p75_resolve WHERE status IS NULL"));
    }

    @Test
    void stor29_declarativeVerifyFieldResolvesTheSameWayAHandWrittenVerifySqlWould() throws SQLException {
        // STOR-29 (B10 lift, ALL_HITTABLE_LIFT_PLAN_2026-09-05.md package P6): stor29-declarative-verify's
        // hook.json carries `verify: {concept, where, expect}` instead of verifySql/verifyExpect --
        // proves ConversionHookRunner.compileDeclarativeVerify compiles it correctly and the rest of
        // the run (transaction, HOOK_VERIFIED outcome, resolution) is unchanged either way.
        exec("CREATE TABLE stor29_declarative (id BIGINT PRIMARY KEY)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "stor29_declarative", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                List.of("id"), List.of("id", "status"));

        ConversionHookRunner.run(dataSource, manifest, historyWriter);

        Set<String> after = unresolvedKeys(manifest);
        assertTrue(after.isEmpty(), "the hook's own convert.sql added the column for real -- nothing left unresolved: " + after);

        List<String> outcomes = history.stream().map(row -> row[1]).toList();
        assertTrue(outcomes.contains("HOOK_STARTED"), outcomes.toString());
        assertTrue(outcomes.contains("HOOK_VERIFIED"), outcomes.toString());
        assertTrue(outcomes.contains("HOOK_APPLIED"), outcomes.toString());
        assertTrue(outcomes.contains("RESOLVED"), outcomes.toString());
        assertEquals(0L, singleLongQuery("SELECT COUNT(*) FROM stor29_declarative WHERE status IS NULL"));
    }

    @Test
    void b11_1_warnModeExplicitlyRestoredStillWarnsBeforeRunning() throws SQLException {
        // docs/ACCEPTED_BOUNDARIES.md B11.1, pinned EXPLICITLY after STOR-35 (P7) flipped the default
        // to split: the warning must fire BEFORE the hook runs when the operator set =warn explicitly,
        // asking the dialect's DDL_IN_TRANSACTION capability (not a hardcoded "h2" string -- STOR-2's
        // own precedent) rather than hoping an operator reads a javadoc. This test doubles as the
        // escape-hatch regression: `-Dnpdev.schema.conversionHooks.mixedDdlVerify=warn` restores the
        // previous behaviour byte-for-byte.
        SqlDialects.setActive(H2Dialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.mixedDdlVerify", "warn");
        try {
            exec("CREATE TABLE p75_resolve (id BIGINT PRIMARY KEY)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p75_resolve", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "status"));

            ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
            PrintStream originalOut = System.out;
            try {
                System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
                ConversionHookRunner.run(dataSource, manifest, historyWriter);
            } finally {
                System.setOut(originalOut);
            }
            String logged = capturedOut.toString(StandardCharsets.UTF_8);
            assertTrue(logged.contains("WARNING"), logged);
            assertTrue(logged.contains("p75-resolve"), logged);
            assertTrue(logged.contains("COMMITS IMPLICITLY ON DDL"), logged);
            assertTrue(logged.contains("separate hooks"), "must carry the B11.2 remedy: " + logged);
            assertTrue(logged.contains("'" + H2Dialect.INSTANCE.name() + "'"),
                    "must name the actual active engine (SqlDialect.name() is lower-case by convention): " + logged);
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.mixedDdlVerify");
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void b11_1_noWarningOnAnEngineWithTransactionalDdl() throws SQLException {
        // A transactional-DDL engine has nothing to warn about -- a verify failure there really does
        // roll everything back, so printing the same warning would be noise, not safety.
        SqlDialects.setActive(com.npdev.kernel.storage.sql.PostgresDialect.INSTANCE);
        try {
            exec("CREATE TABLE p75_resolve (id BIGINT PRIMARY KEY)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p75_resolve", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "status"));

            ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
            PrintStream originalOut = System.out;
            try {
                System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
                ConversionHookRunner.run(dataSource, manifest, historyWriter);
            } finally {
                System.setOut(originalOut);
            }
            String logged = capturedOut.toString(StandardCharsets.UTF_8);
            assertFalse(logged.contains("WARNING"), logged);
        } finally {
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void mixedDdlVerifyRefusesBeforeRunningWhenModeIsRefuse() throws SQLException {
        // BOUNDARY_LIFT_PLAN_2026-09-02.md package 3.4 (B11): the same mixed-DDL/verifySql shape B11.1
        // only warns about by default now refuses the boot outright -- and BEFORE running, not after a
        // partial apply -- once an operator opts in via the property.
        SqlDialects.setActive(H2Dialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.mixedDdlVerify", "refuse");
        try {
            exec("CREATE TABLE p75_resolve (id BIGINT PRIMARY KEY)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p75_resolve", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "status"));

            IllegalStateException refusal = assertThrows(IllegalStateException.class,
                    () -> ConversionHookRunner.run(dataSource, manifest, historyWriter));
            assertTrue(refusal.getMessage().contains("B11:mixed_ddl_verify_refused:"), refusal.getMessage());
            assertTrue(refusal.getMessage().contains("p75-resolve"), refusal.getMessage());
            assertTrue(refusal.getMessage().contains("COMMITS IMPLICITLY ON DDL"), refusal.getMessage());
            assertTrue(refusal.getMessage().contains("Split it into two hooks"), refusal.getMessage());
            assertTrue(refusal.getMessage().contains("mixedDdlVerify=warn"),
                    "must name the escape hatch back to today's behavior: " + refusal.getMessage());

            List<String> outcomes = history.stream().map(row -> row[1]).toList();
            assertTrue(outcomes.contains("HOOK_FAILED"), outcomes.toString());
            assertFalse(outcomes.contains("HOOK_APPLIED"), "refused before running -- nothing must apply: " + outcomes);
            Set<String> after = unresolvedKeys(manifest);
            assertTrue(after.stream().anyMatch(k -> k.startsWith("ADD_REQUIRED_COLUMN:p75_resolve:status")),
                    "the item the hook would have claimed must remain fully unresolved: " + after);
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.mixedDdlVerify");
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void mixedDdlVerifyModeDoesNotMatterOnATransactionalDdlEngine() throws SQLException {
        // Refuse mode set, but Postgres has DDL_IN_TRANSACTION -- the whole guard is a no-op there
        // regardless of mode, same as b11_1_noWarningOnAnEngineWithTransactionalDdl for warn mode.
        SqlDialects.setActive(com.npdev.kernel.storage.sql.PostgresDialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.mixedDdlVerify", "refuse");
        try {
            exec("CREATE TABLE p75_resolve (id BIGINT PRIMARY KEY)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p75_resolve", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "status"));

            ConversionHookRunner.run(dataSource, manifest, historyWriter);

            assertTrue(unresolvedKeys(manifest).isEmpty(), "the hook must still apply normally");
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.mixedDdlVerify");
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void splitMode_multiPhaseHookRunsEveryPhaseAndVerifies() throws SQLException {
        // A1 (REAL_LIFT_PLAN_2026-09-03, B11 "real lift"): mode=split runs the SAME mixed-DDL/DML
        // hook STOR-20's refuse mode would have blocked -- but instead of refusing, it decomposes the
        // hook into three journaled phases (ADD COLUMN, UPDATE backfill, SET NOT NULL) and runs all
        // three in order on a fresh boot (nothing was journaled yet, so nothing is skipped).
        SqlDialects.setActive(H2Dialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.mixedDdlVerify", "split");
        try {
            exec("CREATE TABLE p75_multi (id BIGINT PRIMARY KEY)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p75_multi", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "status"));

            ConversionHookRunner.run(dataSource, manifest, historyWriter);

            List<String> phasesApplied = history.stream()
                    .filter(row -> "HOOK_PHASES_APPLIED".equals(row[1]))
                    .map(row -> row[2])
                    .toList();
            assertEquals(1, phasesApplied.size(), history.toString());
            assertTrue(phasesApplied.get(0).contains("ran=3"), phasesApplied.get(0));
            assertTrue(phasesApplied.get(0).contains("resumedSkipped=0"), phasesApplied.get(0));

            List<String> outcomes = history.stream().map(row -> row[1]).toList();
            assertTrue(outcomes.contains("HOOK_VERIFIED"), outcomes.toString());
            assertTrue(outcomes.contains("HOOK_APPLIED"), outcomes.toString());
            assertTrue(unresolvedKeys(manifest).isEmpty(), unresolvedKeys(manifest).toString());
            assertEquals(0L, singleLongQuery("SELECT COUNT(*) FROM p75_multi WHERE status IS NULL"));
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.mixedDdlVerify");
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void splitMode_resumesSkippingAlreadyCompletedPhases() throws SQLException {
        // A1: simulates a boot that crashed after phase 0 (the ADD COLUMN) had already committed but
        // before phase 1 (the DML backfill) ran -- exactly the half-applied window STOR-20's refusal
        // used to make impossible to reach at all. A resumed boot must skip the already-completed
        // phase and finish the rest, never re-attempt the DDL and never leave the row unresolved.
        SqlDialects.setActive(H2Dialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.mixedDdlVerify", "split");
        try {
            exec("CREATE TABLE p75_multi (id BIGINT PRIMARY KEY)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p75_multi", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "status"));

            // What a real crashed first boot would have left behind: the DDL already applied...
            exec("ALTER TABLE p75_multi ADD COLUMN status VARCHAR(20)");
            // ...and its journal row already marked completed.
            String fromFingerprint = SchemaLifecycleExecutor.readStoredFingerprintPublic(dataSource);
            String migrationId = MigrationPhaseJournal.migrationId(fromFingerprint, manifest.schemaFingerprint());
            MigrationPhaseJournal.PhaseKey key = new MigrationPhaseJournal.PhaseKey(migrationId, "p75-multi", 0);
            String phase0Hash = sha256Hex("ALTER TABLE p75_multi ADD COLUMN status VARCHAR(20)");
            try (Connection connection = dataSource.getConnection()) {
                MigrationPhaseJournal.recordStarted(connection, key, "DDL", phase0Hash);
                MigrationPhaseJournal.recordCompleted(connection, key);
            }

            ConversionHookRunner.run(dataSource, manifest, historyWriter);

            List<String> phasesApplied = history.stream()
                    .filter(row -> "HOOK_PHASES_APPLIED".equals(row[1]))
                    .map(row -> row[2])
                    .toList();
            assertEquals(1, phasesApplied.size(), history.toString());
            assertTrue(phasesApplied.get(0).contains("ran=2"),
                    "only the DML backfill and SET NOT NULL should run: " + phasesApplied.get(0));
            assertTrue(phasesApplied.get(0).contains("resumedSkipped=1"),
                    "the already-completed ADD COLUMN phase must be skipped, not re-run: " + phasesApplied.get(0));

            assertTrue(unresolvedKeys(manifest).isEmpty(), unresolvedKeys(manifest).toString());
            assertEquals(0L, singleLongQuery("SELECT COUNT(*) FROM p75_multi WHERE status IS NULL"));
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.mixedDdlVerify");
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void splitMode_dropColumnIsNowRenderedIdempotentAndSplits() throws SQLException {
        // STOR-35 (boundary B11, package P7) -- trap 5 inversion of the pre-P7
        // splitMode_unguardableStatementRefusesNamingItBeforeRunningAnything: a bare DROP COLUMN was
        // the splitter's canonical BLOCKING shape, and the new SqlDialect.guardedDropColumn renders it
        // idempotent (an already-dropped column is a no-op), so the hook now splits and runs instead
        // of refusing. Everything the old refusal protected still holds -- the whole split is
        // journaled before any phase runs, so a crash mid-hook resumes at the first incomplete phase.
        SqlDialects.setActive(H2Dialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.mixedDdlVerify", "split");
        try {
            exec("CREATE TABLE p75_unguardable (id BIGINT PRIMARY KEY, legacy VARCHAR(10))");
            exec("INSERT INTO p75_unguardable (id, legacy) VALUES (1, 'x')");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p75_unguardable", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id", "legacy"), List.of("id", "status"));

            ConversionHookRunner.run(dataSource, manifest, historyWriter);

            List<String> outcomes = history.stream().map(row -> row[1]).toList();
            assertTrue(outcomes.contains("HOOK_PHASES_APPLIED"), outcomes.toString());
            assertFalse(outcomes.contains("HOOK_FAILED"), outcomes.toString());
            assertTrue(unresolvedKeys(manifest).isEmpty(),
                    "both the ADD (status) and the DROP (legacy) are resolved by the split run: "
                            + unresolvedKeys(manifest));
            try (Connection connection = dataSource.getConnection()) {
                assertTrue(hasColumn("p75_unguardable", "status"),
                        "the ADD COLUMN phase must have applied");
                assertFalse(hasColumn("p75_unguardable", "legacy"),
                        "the guarded DROP COLUMN phase must have dropped legacy");
            }
            assertEquals(0L, singleLongQuery(
                    "SELECT COUNT(*) FROM p75_unguardable WHERE status IS NULL"),
                    "the closing verify must pass after the split run");
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.mixedDdlVerify");
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void defaultModeIsSplitAndJournalsPhases() throws SQLException {
        // STOR-35 (P7): the DEFAULT flipped from warn to split. The same p75-multi scenario the
        // explicit-split tests run, reached with NO property set at all: the mixing hook is decomposed
        // into journaled phases, exactly as an explicit =split would do.
        SqlDialects.setActive(H2Dialect.INSTANCE);
        try {
            exec("CREATE TABLE p75_multi (id BIGINT PRIMARY KEY)");
            exec("INSERT INTO p75_multi (id) VALUES (1), (2), (3)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p75_multi", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "status"));

            ConversionHookRunner.run(dataSource, manifest, historyWriter);

            List<String> phasesApplied = history.stream()
                    .filter(row -> "HOOK_PHASES_APPLIED".equals(row[1]))
                    .map(row -> row[2])
                    .toList();
            assertEquals(1, phasesApplied.size(), history.toString());
            assertTrue(phasesApplied.get(0).contains("ran=3"), phasesApplied.get(0));
            assertTrue(unresolvedKeys(manifest).isEmpty(), unresolvedKeys(manifest).toString());
            assertEquals(0L, singleLongQuery("SELECT COUNT(*) FROM p75_multi WHERE status IS NULL"));
        } finally {
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void defaultModeFallsBackToWarnWhenTheSplitterBlocks() throws SQLException {
        // STOR-35 (P7): the split-blocked fallback -- a hook the splitter cannot render idempotent (an
        // in-place type change) does NOT begin refusing under the new default; it falls back to the
        // previous warn-and-proceed behavior with a named log line, so no app that boots today stops
        // booting.
        SqlDialects.setActive(H2Dialect.INSTANCE);
        try {
            exec("CREATE TABLE p77_type_change (id BIGINT PRIMARY KEY)");
            exec("INSERT INTO p77_type_change (id) VALUES (1)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p77_type_change", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "status"));

            ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
            PrintStream originalOut = System.out;
            try {
                System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
                ConversionHookRunner.run(dataSource, manifest, historyWriter);
            } finally {
                System.setOut(originalOut);
            }
            String logged = capturedOut.toString(StandardCharsets.UTF_8);
            assertTrue(logged.contains("B11:split_blocked_fell_back_to_warn:"), logged);
            assertTrue(logged.contains("SET DATA TYPE"), logged);
            // The hook ran RAW (warn behavior) and succeeded: status was added and backfilled.
            List<String> outcomes = history.stream().map(row -> row[1]).toList();
            assertTrue(outcomes.contains("HOOK_APPLIED"), outcomes.toString());
            assertEquals(0L, singleLongQuery(
                    "SELECT COUNT(*) FROM p77_type_change WHERE status IS NULL"));
        } finally {
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void explicitSplitStillRefusesWhenTheSplitterBlocks() throws SQLException {
        // STOR-35 (P7): the SAME hook, with =split chosen EXPLICITLY, refuses -- naming the exact
        // statement -- before anything runs. This pair with #defaultModeFallsBackToWarnWhenTheSplitterBlocks
        // is the whole design: explicit means refuse, default means fall back, never silently either way.
        SqlDialects.setActive(H2Dialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.mixedDdlVerify", "split");
        try {
            exec("CREATE TABLE p77_type_change (id BIGINT PRIMARY KEY)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p77_type_change", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "status"));

            IllegalStateException refusal = assertThrows(IllegalStateException.class,
                    () -> ConversionHookRunner.run(dataSource, manifest, historyWriter));
            assertTrue(refusal.getMessage().contains("B11:mixed_ddl_verify_refused:"), refusal.getMessage());
            assertTrue(refusal.getMessage().contains("SET DATA TYPE"), refusal.getMessage());
            assertFalse(hasColumn("p77_type_change", "status"),
                    "refused before running -- nothing of the hook's may have executed");
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.mixedDdlVerify");
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void rule4_verifyMismatchAbortsBeforeAnyDestructiveStep() throws SQLException {
        exec("CREATE TABLE p75_verifyfail (id BIGINT PRIMARY KEY)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "p75_verifyfail", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                List.of("id"), List.of("id", "status"));

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> ConversionHookRunner.run(dataSource, manifest, historyWriter));
        assertTrue(exception.getMessage().contains("verification failed"), exception.getMessage());

        List<String> outcomes = history.stream().map(row -> row[1]).toList();
        assertTrue(outcomes.contains("HOOK_VERIFY_FAILED"), outcomes.toString());
        assertFalse(outcomes.contains("HOOK_APPLIED"), "a failed verify must never reach HOOK_APPLIED: " + outcomes);
    }

    @Test
    void rule4b_verifyMismatchRollsBackTheHooksDataChanges() throws SQLException {
        // SER-P7 finding-#1 fix: verifySql runs INSIDE the hook's transaction, so a mismatch rolls the
        // WHOLE hook back and nothing persists. Proven here with a DML change (a guaranteed rollback on
        // both engines): the fixture's convert.sql inserts a marker row and declares a verifyExpect that
        // can never match, so after the refused run the marker row must be GONE. (Before the fix the
        // convert SQL committed first and only the boot was aborted, leaving the change behind.)
        // NOTE: on H2 a *DDL* statement (ADD/DROP COLUMN) auto-commits and cannot be rolled back this
        // way -- see ConversionHookRunner's javadoc and docs/reference/IMPACT_REPORTS.md; Postgres rolls back fully.
        exec("CREATE TABLE p75_verifyrollback (id BIGINT PRIMARY KEY)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "p75_verifyrollback", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                List.of("id"), List.of("id", "status"));

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> ConversionHookRunner.run(dataSource, manifest, historyWriter));
        assertTrue(exception.getMessage().contains("verification failed"), exception.getMessage());
        assertTrue(exception.getMessage().contains("rolled back"), exception.getMessage());

        assertEquals(0L, singleLongQuery("SELECT COUNT(*) FROM p75_verifyrollback WHERE id = 4242"),
                "a failed verify must roll back the hook's DML -- the marker row must not persist");
    }

    @Test
    void rule5_claimedButNotActuallyResolvedRefusesTheBoot() throws SQLException {
        exec("CREATE TABLE p75_notresolved (id BIGINT PRIMARY KEY)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "p75_notresolved", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                List.of("id"), List.of("id", "status"));

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> ConversionHookRunner.run(dataSource, manifest, historyWriter));
        assertTrue(exception.getMessage().contains("still required"), exception.getMessage());
        assertTrue(exception.getMessage().contains("p75-notresolved"), exception.getMessage());

        List<String> outcomes = history.stream().map(row -> row[1]).toList();
        assertTrue(outcomes.contains("REFUSED"), outcomes.toString());
    }

    @Test
    void rule7_hookSqlFailureRollsBackTheWholeTransactionAndRefuses() throws SQLException {
        exec("CREATE TABLE p75_sqlerror (id BIGINT PRIMARY KEY)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "p75_sqlerror", Map.of("id", "BIGINT", "status", "VARCHAR(20)"),
                List.of("id"), List.of("id", "status"));

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> ConversionHookRunner.run(dataSource, manifest, historyWriter));
        assertTrue(exception.getMessage().contains("p75-sqlerror"), exception.getMessage());

        assertEquals(0L, singleLongQuery("SELECT COUNT(*) FROM p75_sqlerror WHERE id = 999"),
                "the INSERT that ran before the failing ALTER must have been rolled back too (own-transaction, atomic)");

        List<String> outcomes = history.stream().map(row -> row[1]).toList();
        assertTrue(outcomes.contains("HOOK_FAILED"), outcomes.toString());
    }

    @Test
    void rule3_twoMatchingHooksExecuteInAscendingIdOrder() throws SQLException {
        exec("CREATE TABLE p75_order (id BIGINT PRIMARY KEY)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "p75_order", Map.of("id", "BIGINT", "col_a", "VARCHAR(20)", "col_b", "VARCHAR(20)"),
                List.of("id"), List.of("id", "col_a", "col_b"));

        ConversionHookRunner.run(dataSource, manifest, historyWriter);

        List<String> startedOrder = history.stream()
                .filter(row -> "HOOK_STARTED".equals(row[1]))
                .map(row -> row[0])
                .toList();
        assertEquals(List.of("CONVERSION_HOOK:p75-order-1-a", "CONVERSION_HOOK:p75-order-2-b"), startedOrder);
    }

    @Test
    void rule6_unclaimedItemsAreUntouchedAndRemainUnresolved() throws SQLException {
        // No fixture hook claims p75_other's dropped 'legacy' column -- rule 6's other half: an
        // unclaimed item is not this runner's concern at all (still exactly as token-gated as before,
        // by the existing SchemaDeltaReport/token code downstream that ConversionHookRunner never
        // touches for unclaimed items).
        exec("CREATE TABLE p75_other (id BIGINT PRIMARY KEY, legacy VARCHAR(10))");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                "p75_other", Map.of("id", "BIGINT"), List.of("id"), List.of("id"));

        Set<String> before = unresolvedKeys(manifest);
        ConversionHookRunner.run(dataSource, manifest, historyWriter);
        Set<String> after = unresolvedKeys(manifest);

        assertEquals(before, after, "an item no hook claims must be completely unaffected by the run");
    }

    // ---- STOR-34 (boundary B12, POSTURAL_LIFT_PLAN_2026-09-07.md package P6): collective atomicity.
    // The mode is opt-in; on H2 it is REFUSED before anything runs, and the split-vs-collective
    // contradiction is refused before that. The per-hook default is pinned unchanged by every other
    // test above (none of them set the property) plus #perHookModeIsUnchangedByDefault below.

    @Test
    void collectiveModeRefusesOnAnEngineWithoutTransactionalDdl() throws SQLException {
        SqlDialects.setActive(H2Dialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.atomicity", "collective");
        try {
            // The live-only legacy_flag column makes the diff non-empty, so p76-drop-legacy IS
            // selected -- and the capability refusal must still fire before any of it executes.
            exec("CREATE TABLE p76_widgets (id BIGINT PRIMARY KEY, legacy_flag BOOLEAN)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p76_widgets", Map.of("id", "BIGINT"), List.of("id"), List.of("id"));

            IllegalStateException refusal = assertThrows(IllegalStateException.class,
                    () -> ConversionHookRunner.run(dataSource, manifest, historyWriter));
            assertTrue(refusal.getMessage().contains("B12:collective_atomicity_unavailable:"), refusal.getMessage());
            assertTrue(refusal.getMessage().contains("mixedDdlVerify=split"),
                    "the refusal must point at the resumable alternative this engine CAN honour: "
                            + refusal.getMessage());
            assertTrue(history.stream().noneMatch(row -> "HOOK_STARTED".equals(row[1])),
                    "nothing may have run when the capability refusal fires: " + history);
            assertTrue(hasColumn("p76_widgets", "legacy_flag"),
                    "the hook must not have dropped anything -- the refusal precedes all execution");
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.atomicity");
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void perHookModeIsUnchangedByDefault() throws SQLException {
        // The plan's "unchanged by default" proof has two halves: every OTHER test above runs with no
        // atomicity property set (the default), and this one pins the EXPLICIT perHook value giving
        // the byte-identical multi-hook behaviour rule3 already asserts for the default -- both hooks
        // applied in ascending-id order, RESOLVED, and never a collective row.
        SqlDialects.setActive(H2Dialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.atomicity", "perHook");
        try {
            exec("CREATE TABLE p75_order (id BIGINT PRIMARY KEY)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p75_order", Map.of("id", "BIGINT", "col_a", "VARCHAR(20)", "col_b", "VARCHAR(20)"),
                    List.of("id"), List.of("id", "col_a", "col_b"));

            ConversionHookRunner.run(dataSource, manifest, historyWriter);

            List<String> startedOrder = history.stream()
                    .filter(row -> "HOOK_STARTED".equals(row[1]))
                    .map(row -> row[0])
                    .toList();
            assertEquals(List.of("CONVERSION_HOOK:p75-order-1-a", "CONVERSION_HOOK:p75-order-2-b"), startedOrder,
                    "explicit perHook must execute in the same ascending-id order as the default");
            List<String> outcomes = history.stream().map(row -> row[1]).toList();
            assertTrue(outcomes.contains("HOOK_APPLIED"), outcomes.toString());
            assertTrue(outcomes.contains("RESOLVED"), outcomes.toString());
            assertFalse(outcomes.contains("COLLECTIVE_ROLLED_BACK"), outcomes.toString());
            assertTrue(unresolvedKeys(manifest).isEmpty(), unresolvedKeys(manifest).toString());
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.atomicity");
            SqlDialects.resetActiveForTesting();
        }
    }

    @Test
    void collectiveAndSplitTogetherRefuse() throws SQLException {
        SqlDialects.setActive(H2Dialect.INSTANCE);
        System.setProperty("npdev.schema.conversionHooks.atomicity", "collective");
        System.setProperty("npdev.schema.conversionHooks.mixedDdlVerify", "split");
        try {
            exec("CREATE TABLE p76_widgets (id BIGINT PRIMARY KEY, legacy_flag BOOLEAN)");
            SchemaLifecycleExecutor.SchemaManifest manifest = manifestFor(
                    "p76_widgets", Map.of("id", "BIGINT"), List.of("id"), List.of("id"));

            IllegalStateException refusal = assertThrows(IllegalStateException.class,
                    () -> ConversionHookRunner.run(dataSource, manifest, historyWriter));
            assertTrue(refusal.getMessage().contains("B12:collective_incompatible_with_split:"), refusal.getMessage());
            assertTrue(history.stream().noneMatch(row -> "HOOK_STARTED".equals(row[1])),
                    "nothing may have run when the split+collective contradiction refuses: " + history);
        } finally {
            System.clearProperty("npdev.schema.conversionHooks.atomicity");
            System.clearProperty("npdev.schema.conversionHooks.mixedDdlVerify");
            SqlDialects.resetActiveForTesting();
        }
    }

    private boolean hasColumn(String table, String column) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            var resultSet = connection.getMetaData()
                    .getColumns(null, null, table.toUpperCase(java.util.Locale.ROOT), null);
            while (resultSet.next()) {
                if (column.equalsIgnoreCase(resultSet.getString("COLUMN_NAME"))) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---- helpers ----

    private void exec(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String sha256Hex(String text) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 not available", exception);
        }
    }

    private long singleLongQuery(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            return resultSet.next() ? resultSet.getLong(1) : -1L;
        }
    }

    private Set<String> unresolvedKeys(SchemaLifecycleExecutor.SchemaManifest manifest) {
        CurrentSchema current = new CurrentSchemaReader().read(dataSource);
        SchemaDiff diff = new SchemaDiffEngine().diff(DesiredSchemaFactory.fromManifest(manifest),
                ShadowParityProbe.scopeToOwnedBusinessTables(current, manifest));
        Set<String> keys = new LinkedHashSet<>();
        for (SchemaDiffItem item : diff.items()) {
            keys.add(item.itemKey());
        }
        return keys;
    }

    /** One-table manifest: {@code liveColumns} exist in the H2 DB already (via the test's own {@code
     *  CREATE TABLE}); {@code desiredColumns} is the full desired set (a superset naming the column the
     *  scenario's fixture hook is meant to add), with types from {@code columnTypes}. */
    private static SchemaLifecycleExecutor.SchemaManifest manifestFor(String table, Map<String, String> columnTypes,
            List<String> liveColumns, List<String> desiredColumns) {
        List<String> required = new ArrayList<>(desiredColumns);
        required.removeAll(liveColumns);
        return new SchemaLifecycleExecutor.SchemaManifest(
                "H2Local", "jdbc", true, "sha256:p75-test",
                List.of(), List.of(table),
                Map.of(table, desiredColumns),
                Map.of(table, List.of()), // additiveColumns: empty -> every missing column is NEEDS_HOOK
                Map.of(table, columnTypes),
                Map.of(), Map.of(),
                false, "KeepExistingIfCompatible", "NpdevOwnedTablesOnly", "", "",
                Map.of(table, List.copyOf(required)), Map.of(), Map.of(), Map.of());
    }

    /** Minimal {@link DataSource} over {@link DriverManager} (no H2-specific compile dependency). */
    private static final class UrlDataSource implements DataSource {
        private final String url;

        private UrlDataSource(String url) {
            this.url = url;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url);
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger(getClass().getName());
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
