package com.finalexec.db;

import com.npdev.kernel.dbschema.NpdevSequenceCounterTable;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code npdev db import} -- the file-to-database half of the data mobility tool (see
 * {@link ExportMain}). For {@code --format csv} (the default), every table is gated by
 * {@link ImportStructureVerdict}'s pre-import "DB Structure Check" against the {@code manifest.json}
 * the matching export wrote. For {@code --format sql-insert}, the exported files are plain SQL
 * scripts and there is no structure to check -- they either execute or they don't.
 *
 * <p>With {@code --apply} an import is all or nothing: a half-restored app is worse than a refused one,
 * and cannot be restored a second time. Rows are written parents first, links that no order can satisfy
 * afterwards (see {@link ForeignKeyOrder}), in one transaction. Importing rows that are already there
 * fails on their keys and therefore changes nothing. So does a file that was cut or edited: a CSV row
 * with a value missing, or (without {@code --force}) a file holding another number of rows than the
 * export counted.
 *
 * <h2>CSV import gating</h2>
 * EQUAL always proceeds under {@code --apply}. COMPATIBLE additionally requires {@code --force} --
 * the shapes are not identical, so this tool asks for an explicit "yes, I mean it" even though the
 * mismatch is one this tool judges safe. INCOMPATIBLE cannot be written, {@code --force} or not. Every
 * table is checked before any is written: one with rows that may not be written stops the whole import.
 *
 * <h2>Exit codes</h2>
 * <ul>
 *   <li>{@code 0} -- check/import completed with nothing incompatible (and, with {@code --apply},
 *       every table wrote cleanly).</li>
 *   <li>{@code 1} -- at least one table is INCOMPATIBLE, or (with {@code --apply}) nothing or not
 *       everything the export recorded was written.</li>
 *   <li>{@code 2} -- bad arguments, or could not connect / read the input directory.</li>
 * </ul>
 */
public final class ImportMain {

    static final int EXIT_OK = 0;
    static final int EXIT_NEEDS_ATTENTION = 1;
    static final int EXIT_BAD_ARGS = 2;

    private ImportMain() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        String url = null;
        String user = null;
        String password = null;
        String inDir = null;
        String format = "csv";
        boolean apply = false;
        boolean force = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--url".equals(arg) && i + 1 < args.length) {
                url = args[++i];
            } else if ("--user".equals(arg) && i + 1 < args.length) {
                user = args[++i];
            } else if ("--password".equals(arg) && i + 1 < args.length) {
                password = args[++i];
            } else if ("--in".equals(arg) && i + 1 < args.length) {
                inDir = args[++i];
            } else if ("--format".equals(arg) && i + 1 < args.length) {
                format = args[++i];
            } else if ("--apply".equals(arg)) {
                apply = true;
            } else if ("--force".equals(arg)) {
                force = true;
            } else {
                err.println("npdev db import: unrecognized or incomplete argument '" + arg + "'");
                printUsage(err);
                return EXIT_BAD_ARGS;
            }
        }
        if (url == null || url.isBlank() || inDir == null || inDir.isBlank()) {
            printUsage(err);
            return EXIT_BAD_ARGS;
        }
        Path directory = Path.of(inDir);
        if (!Files.isDirectory(directory)) {
            err.println("npdev db import: not a directory: " + directory);
            return EXIT_BAD_ARGS;
        }
        if (!"csv".equals(format) && !"sql-insert".equals(format)) {
            err.println("npdev db import: unknown --format '" + format + "' (expected csv or sql-insert)");
            return EXIT_BAD_ARGS;
        }

        DataSource target = new DataTransferUrlDataSource(url, user, password);
        try (Connection connection = target.getConnection()) {
            if ("sql-insert".equals(format)) {
                return runSqlInsertImport(connection, directory, apply, force, out);
            }
            return runCsvImport(connection, directory, apply, force, out);
        } catch (SQLException | IOException | RuntimeException failure) {
            err.println("npdev db import: FAILED -- " + failure.getMessage());
            if (apply) {
                err.println("Nothing was changed: the whole import is one step.");
            }
            return EXIT_NEEDS_ATTENTION;
        }
    }

    private static int runCsvImport(Connection connection, Path directory, boolean apply, boolean force,
            PrintStream out) throws SQLException, IOException {
        DataTransferManifest.Manifest manifest = DataTransferManifest.read(directory);
        // Pin active, not just detect: SchemaLifecycleExecutor.quotedIdentifier (used by
        // CsvRowSerializer's INSERT text) reads SqlDialects.active(), not the connection it quotes for.
        SqlDialect targetDialect = SqlDialects.forConnection(connection);
        SqlDialects.setActive(targetDialect);
        boolean anyIncompatible = false;
        boolean refused = false;
        Map<String, DataTransferManifest.TableManifest> writable = new LinkedHashMap<>();
        for (DataTransferManifest.TableManifest table : manifest.tables()) {
            List<DataTransferManifest.ColumnMeta> targetColumns =
                    DataTransferIntrospection.listColumns(connection, targetDialect, table.table());
            ImportStructureVerdict.TableVerdict verdict =
                    ImportStructureVerdict.compare(table.table(), table.columns(), targetColumns);
            out.println("  " + table.table() + ": " + verdict.verdict() + " (" + table.rowCount() + " source row(s))");
            for (ImportStructureVerdict.ColumnProblem problem : verdict.problems()) {
                out.println("    " + problem.column() + ": " + problem.reason());
            }
            if (verdict.verdict() == ImportStructureVerdict.Verdict.INCOMPATIBLE) {
                anyIncompatible = true;
                refused = refused || table.rowCount() > 0;
                continue;
            }
            if (verdict.verdict() == ImportStructureVerdict.Verdict.COMPATIBLE && !force) {
                if (apply) {
                    out.println("    SKIPPED -- COMPATIBLE but not EQUAL, and --force was not given.");
                    refused = refused || table.rowCount() > 0;
                } else {
                    out.println("    (COMPATIBLE, not EQUAL -- importing this table will additionally require --force)");
                }
                continue;
            }
            writable.put(table.table(), table);
        }
        if (!apply) {
            return anyIncompatible ? EXIT_NEEDS_ATTENTION : EXIT_OK;
        }
        if (refused) {
            out.println("Nothing was changed: every table that has rows must be importable before any is written.");
            return EXIT_NEEDS_ATTENTION;
        }
        boolean mismatch = writeAll(connection, targetDialect, directory, writable, force, out);
        return (anyIncompatible || mismatch) ? EXIT_NEEDS_ATTENTION : EXIT_OK;
    }

    /**
     * Writes every table in one transaction. A file that does not hold the rows the export counted was cut or
     * edited: nothing is written, unless {@code force}, and then the answer is true.
     */
    private static boolean writeAll(Connection connection, SqlDialect dialect, Path directory,
            Map<String, DataTransferManifest.TableManifest> tables, boolean force, PrintStream out)
            throws SQLException, IOException {
        ForeignKeyOrder.Plan plan = ForeignKeyOrder.plan(connection, dialect, List.copyOf(tables.keySet()));
        CsvRowSerializer serializer = new CsvRowSerializer();
        List<CsvRowSerializer.LaterLink> later = new ArrayList<>();
        boolean mismatch = false;
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        boolean done = false;
        try {
            for (String name : plan.tables()) {
                DataTransferManifest.TableManifest table = tables.get(name);
                Path inFile = directory.resolve(name + ".csv");
                long written = NpdevSequenceCounterTable.NAME.equals(name.toLowerCase(Locale.ROOT))
                        ? serializer.mergeCounters(connection, name, table.columns(), inFile)
                        : serializer.importTable(connection, name, table.columns(), inFile,
                                plan.deferredColumns(name), plan.keyColumns(name), later);
                out.println("  " + name + ": imported " + written + " row(s).");
                if (written != table.rowCount()) {
                    String found = "source manifest recorded " + table.rowCount() + " row(s) at export time";
                    if (!force) {
                        throw new SQLException(name + ".csv holds " + written + " row(s) but the " + found
                                + " -- the file is damaged, was cut or was edited. --force brings it in as it is.");
                    }
                    mismatch = true;
                    out.println("    WARNING: " + found + ".");
                }
            }
            serializer.applyLater(connection, later);
            connection.commit();
            done = true;
        } finally {
            if (!done) {
                connection.rollback();
            }
            connection.setAutoCommit(autoCommit);
        }
        return mismatch;
    }

    private static int runSqlInsertImport(Connection connection, Path directory, boolean apply, boolean force,
            PrintStream out) throws SQLException, IOException {
        SqlDialect dialect = SqlDialects.forConnection(connection);
        SqlDialects.setActive(dialect);
        // A script is spelled for the engine that wrote it. MySQL reads a backslash inside quotes as an escape
        // and the others do not: across that line a stored value could be read as more than a value.
        if (writtenAcrossMySql(directory, dialect)) {
            out.println("Nothing was changed: this script was written from MySQL and the target is another engine,"
                    + " or the reverse. Use --format csv to move data between them.");
            return EXIT_NEEDS_ATTENTION;
        }
        List<Path> files = sqlFiles(connection, dialect, directory);
        Map<String, Long> expected = expectedStatements(directory);
        boolean mismatch = false;
        SqlInsertRowSerializer serializer = new SqlInsertRowSerializer();
        if (!apply) {
            for (Path file : files) {
                long statements = 0;
                try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    while (SqlInsertRowSerializer.readStatement(reader) != null) {
                        statements++;
                    }
                }
                out.println("  " + tableName(file) + ": would run " + statements + " statement(s) (dry-run).");
            }
            return EXIT_OK;
        }
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        boolean done = false;
        try {
            for (Path file : files) {
                long executed = serializer.importTable(connection, tableName(file), List.of(), file);
                out.println("  " + tableName(file) + ": ran " + executed + " statement(s).");
                Long wanted = expected.get(tableName(file));
                if (wanted != null && executed != wanted) {
                    String found = "the export wrote " + wanted;
                    if (!force) {
                        throw new SQLException(tableName(file) + ".sql holds " + executed + " statement(s) but "
                                + found + " -- the file is damaged, was cut or was edited. --force brings it in as it is.");
                    }
                    mismatch = true;
                    out.println("    WARNING: " + found + ".");
                }
            }
            connection.commit();
            done = true;
        } finally {
            if (!done) {
                connection.rollback();
            }
            connection.setAutoCommit(autoCommit);
        }
        return mismatch ? EXIT_NEEDS_ATTENTION : EXIT_OK;
    }

    private static boolean writtenAcrossMySql(Path directory, SqlDialect target) throws IOException {
        if (!Files.isRegularFile(directory.resolve(DataTransferManifest.FILE_NAME))) {
            return false;
        }
        String source = DataTransferManifest.read(directory).sourceUrl();
        if (source == null) {
            return false;
        }
        boolean fromMySql = source.startsWith("jdbc:mysql:") || source.startsWith("jdbc:mariadb:");
        return fromMySql != "mysql".equals(target.name());
    }

    /** By table, the statements its script held when written: one a row, two a counter. Empty without a manifest. */
    private static Map<String, Long> expectedStatements(Path directory) throws IOException {
        Map<String, Long> expected = new LinkedHashMap<>();
        if (Files.isRegularFile(directory.resolve(DataTransferManifest.FILE_NAME))) {
            for (DataTransferManifest.TableManifest table : DataTransferManifest.read(directory).tables()) {
                boolean counters = NpdevSequenceCounterTable.NAME.equals(table.table().toLowerCase(Locale.ROOT));
                expected.put(table.table(), counters ? 2 * table.rowCount() : table.rowCount());
            }
        }
        return expected;
    }

    /**
     * The files to run, in order. With a manifest: its tables, as the export ordered them, and nothing a
     * previous export left in the folder. Without one: every {@code *.sql} file, parents first by the
     * target's own keys. The links written apart always come last.
     */
    private static List<Path> sqlFiles(Connection connection, SqlDialect dialect, Path directory)
            throws SQLException, IOException {
        List<String> names = new ArrayList<>();
        if (Files.isRegularFile(directory.resolve(DataTransferManifest.FILE_NAME))) {
            for (DataTransferManifest.TableManifest table : DataTransferManifest.read(directory).tables()) {
                names.add(table.table());
            }
        } else {
            try (DirectoryStream<Path> found = Files.newDirectoryStream(directory, "*.sql")) {
                for (Path file : found) {
                    if (!SqlInsertRowSerializer.LATER_FILE.equals(file.getFileName().toString())) {
                        names.add(tableName(file));
                    }
                }
            }
            names.sort(null);
            names = ForeignKeyOrder.plan(connection, dialect, names).tables();
        }
        List<Path> files = new ArrayList<>();
        for (String name : names) {
            files.add(directory.resolve(name + ".sql"));
        }
        Path later = directory.resolve(SqlInsertRowSerializer.LATER_FILE);
        if (Files.isRegularFile(later)) {
            files.add(later);
        }
        return files;
    }

    private static String tableName(Path file) {
        String fileName = file.getFileName().toString();
        return fileName.substring(0, fileName.length() - ".sql".length());
    }

    private static void printUsage(PrintStream err) {
        err.println("usage: ImportMain --url <jdbcUrl> [--user <user>] [--password <password>] "
                + "--in <directory> [--format csv|sql-insert] [--apply] [--force]");
    }
}
