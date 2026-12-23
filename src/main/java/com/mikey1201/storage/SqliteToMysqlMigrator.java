package com.mikey1201.storage;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.logging.Logger;

import com.mikey1201.storage.StorageProvider.MigrationConflict;
import com.mikey1201.storage.StorageProvider.MigrationReport;
import com.mikey1201.storage.StorageProvider.MigrationSnapshot;
import com.mikey1201.utils.MoneyMath;

/**
 * Safely migrates an existing local SQLite {@code economy.db} (including raw
 * v1.2.2 databases + {@code hidden_players.json}) into an active {@link MysqlStorage}.
 *
 * Always copies source files into an isolated temporary directory inside a
 * cleanup-guarded scope so dry-runs and failed or succeeded live migrations
 * leave {@code dataFolder} byte-for-byte untouched and never leak temp files.
 */
public final class SqliteToMysqlMigrator {

    private SqliteToMysqlMigrator() {
    }

    public static MigrationReport migrate(
            File dataFolder,
            MysqlStorage targetMysql,
            boolean overwrite,
            boolean dryRun,
            Logger logger
    ) throws SQLException {
        File dbFile = new File(dataFolder, "economy.db");
        if (!dbFile.exists() || !dbFile.isFile()) {
            throw new SQLException("No economy.db file found in " + dataFolder.getAbsolutePath());
        }

        Path tempDir = null;
        SqliteStorage source = null;
        try {
            try {
                tempDir = Files.createTempDirectory("de-sqlite-migrate-");
                copyIfPresent(dataFolder, "economy.db", tempDir);
                copyIfPresent(dataFolder, "economy.db-wal", tempDir);
                copyIfPresent(dataFolder, "economy.db-shm", tempDir);
                copyIfPresent(dataFolder, LegacyHiddenJsonImporter.FILE_NAME, tempDir);
            } catch (IOException e) {
                throw new SQLException("Could not stage isolated SQLite copy for migration: " + e.getMessage(), e);
            }

            source = new SqliteStorage(tempDir.toFile(), logger);
            source.connect();
            source.initialize();
            MigrationSnapshot snapshot = source.exportSnapshot();
            MigrationReport report = targetMysql.importSnapshot(snapshot, overwrite, dryRun);

            logReport(report, logger);
            return report;
        } finally {
            if (source != null) {
                source.disconnect();
            }
            if (tempDir != null) {
                deleteRecursively(tempDir.toFile(), logger);
            }
        }
    }

    private static void logReport(MigrationReport report, Logger logger) {
        String mode = report.dryRun() ? "[DRY-RUN] " : "";
        logger.info(mode + "SQLite -> MySQL migration report: imported=" + report.accountsImported()
                + ", identicalSkipped=" + report.accountsIdenticalSkipped()
                + ", conflicts=" + report.accountsConflicted()
                + ", pendingImported=" + report.pendingImported()
                + (report.pendingSkippedNonEmpty() ? " (pending already migrated or non-empty, skipped)" : "")
                + ", auditImported=" + report.auditImported()
                + (report.auditSkippedNonEmpty() ? " (audit already migrated or non-empty, skipped)" : "")
                + ", sourceTotal=" + MoneyMath.format(report.sourceTotalCents())
                + ", importedTotal=" + MoneyMath.format(report.importedTotalCents()));
        for (MigrationConflict c : report.conflicts()) {
            logger.warning(mode + "Migration conflict for " + c.sourceName() + " (" + c.uuid()
                    + "): SQLite=" + MoneyMath.format(c.sourceBalanceCents())
                    + " vs MySQL=" + MoneyMath.format(c.targetBalanceCents())
                    + " — skipped (run with 'overwrite' only after verifying)");
        }
    }

    private static void copyIfPresent(File srcDir, String fileName, Path destDir) throws IOException {
        File src = new File(srcDir, fileName);
        if (src.exists() && src.isFile()) {
            Files.copy(src.toPath(), destDir.resolve(fileName), StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    private static void deleteRecursively(File f, Logger logger) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursively(c, logger);
            }
        }
        if (!f.delete() && logger != null) {
            logger.warning("Could not delete temporary migration file: " + f.getAbsolutePath());
        }
    }
}
