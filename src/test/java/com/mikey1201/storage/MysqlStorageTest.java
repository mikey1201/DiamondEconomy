package com.mikey1201.storage;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.mikey1201.config.EconomyConfig.MysqlSettings;
import com.mikey1201.storage.StorageProvider.AuditEntry;
import com.mikey1201.storage.StorageProvider.AuditSpec;
import com.mikey1201.storage.StorageProvider.MigrationReport;
import com.mikey1201.storage.StorageProvider.MutationResult;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the full {@link StorageContractTest} + Velocity dual-server coherence test
 * + read-only dry-run, conflict detection, and audit/timestamp preservation tests
 * against a real MySQL/MariaDB server when {@code DE_TEST_MYSQL_HOST} is set.
 */
class MysqlStorageTest extends StorageContractTest {

    private File dataFolder;
    private MysqlStorage mysql;
    private MysqlSettings settings;
    private final List<String> prefixesToDrop = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        String host = System.getenv("DE_TEST_MYSQL_HOST");
        Assumptions.assumeTrue(host != null && !host.isBlank(),
                "Skipping real MySQL/MariaDB tests (set DE_TEST_MYSQL_HOST to run)");

        int port = Integer.parseInt(System.getenv().getOrDefault("DE_TEST_MYSQL_PORT", "3306"));
        String db = System.getenv().getOrDefault("DE_TEST_MYSQL_DB", "diamondeconomy_test");
        String user = System.getenv().getOrDefault("DE_TEST_MYSQL_USER", "root");
        String pass = System.getenv().getOrDefault("DE_TEST_MYSQL_PASS", "testpassword");
        String prefix = "t" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "_";
        prefixesToDrop.add(prefix);

        dataFolder = Files.createTempDirectory("de-mysql-contract-").toFile();
        settings = new MysqlSettings(host, port, db, user, pass, prefix, "disable", 10, 5000L);
        mysql = new MysqlStorage(dataFolder, settings, Logger.getLogger("MysqlStorageTest"));
        mysql.connect();
        mysql.initialize();
    }

    @AfterEach
    void tearDown() {
        if (mysql != null) {
            mysql.disconnect();
        }
        if (settings != null && !prefixesToDrop.isEmpty()) {
            String url = "jdbc:mariadb://" + settings.host() + ":" + settings.port() + "/" + settings.database()
                    + "?sslMode=disable&connectTimeout=5000&socketTimeout=5000";
            try (Connection c = DriverManager.getConnection(url, settings.username(), settings.password());
                 Statement st = c.createStatement()) {
                for (String p : prefixesToDrop) {
                    st.execute("DROP TABLE IF EXISTS `" + p + "pending_notifications`");
                    st.execute("DROP TABLE IF EXISTS `" + p + "audit_log`");
                    st.execute("DROP TABLE IF EXISTS `" + p + "players`");
                    st.execute("DROP TABLE IF EXISTS `" + p + "schema_meta`");
                }
            } catch (Exception ignored) {
            }
            prefixesToDrop.clear();
        }
        if (dataFolder != null) {
            deleteRecursively(dataFolder);
        }
    }

    @Override
    protected StorageProvider storage() {
        return mysql;
    }

    @Test
    void twoBackendServersSharingMariaDbCannotDoubleSpend() throws Exception {
        MysqlStorage serverB = new MysqlStorage(dataFolder, settings, Logger.getLogger("ServerB"));
        serverB.connect();
        try {
            UUID player = UUID.randomUUID();
            mysql.setBalanceCents(player, "CrossServerPlayer", true, 10_000L, null);

            MutationResult a = mysql.tryWithdrawCents(player, 7_000L, null);
            assertTrue(a.success());
            assertEquals(3_000L, a.balanceAfterCents());

            MutationResult bFail = serverB.tryWithdrawCents(player, 5_000L, null);
            assertFalse(bFail.success());

            MutationResult bOk = serverB.tryWithdrawCents(player, 3_000L, null);
            assertTrue(bOk.success());
            assertEquals(0L, mysql.getBalanceCents(player));
        } finally {
            serverB.disconnect();
        }
    }

    @Test
    void sqliteToMysqlDryRunLeavesSourceFilesByteIdenticalAndDetectsZeroBalanceConflicts() throws Exception {
        File sqliteDir = Files.createTempDirectory("de-sqlite-src-").toFile();
        try {
            UUID alice = UUID.randomUUID();
            UUID bob = UUID.randomUUID();
            UUID charlie = UUID.randomUUID();
            File dbFile = new File(sqliteDir, "economy.db");
            File hiddenFile = new File(sqliteDir, "hidden_players.json");

            // Create an authentic v1.2.2 SQLite DB + hidden_players.json
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
                 Statement st = c.createStatement()) {
                st.execute("CREATE TABLE players (" +
                        "uuid TEXT PRIMARY KEY," +
                        "last_known_name TEXT NOT NULL DEFAULT 'Unknown'," +
                        "balance REAL NOT NULL DEFAULT 0.0)");
                st.execute("INSERT INTO players VALUES('" + alice + "', 'Alice', 250.50)");
                st.execute("INSERT INTO players VALUES('" + bob + "', 'Bob', 99.99)");
                st.execute("INSERT INTO players VALUES('" + charlie + "', 'Charlie', 500.00)");
            }
            Files.writeString(hiddenFile.toPath(), "[\"" + alice + "\"]", StandardCharsets.UTF_8);

            byte[] dbHashBefore = sha256(dbFile);
            byte[] hiddenHashBefore = sha256(hiddenFile);

            // Pre-seed Bob with different balance AND Charlie with 0.00 (simulating Charlie joining MySQL pre-migration!)
            mysql.setBalanceCents(bob, "BobMysql", true, 500_00L, null);
            mysql.setBalanceCents(charlie, "Charlie", true, 0L, null);

            // 1. Dry-run must preview exact counts & conflicts WITHOUT modifying SQLite or MySQL or hidden_players.json
            MigrationReport dry = SqliteToMysqlMigrator.migrate(
                    sqliteDir, mysql, false, true, Logger.getLogger("MigratorTest"));
            assertTrue(dry.dryRun());
            assertEquals(1, dry.accountsImported());
            assertEquals(0, dry.accountsIdenticalSkipped());
            assertEquals(2, dry.accountsConflicted(), "Both Bob (500 vs 99.99) and Charlie (0.00 vs 500.00) must be reported as conflicts");
            assertEquals(2, dry.conflicts().size());
            assertEquals(85049L, dry.sourceTotalCents());
            assertFalse(mysql.hasAccount(alice), "Dry-run must not write any accounts to MySQL");

            // Source directory MUST be 100% untouched byte-for-byte!
            assertArrayEquals(dbHashBefore, sha256(dbFile), "Dry-run MUST NOT mutate source economy.db!");
            assertArrayEquals(hiddenHashBefore, sha256(hiddenFile), "Dry-run MUST NOT touch hidden_players.json!");
            assertFalse(new File(sqliteDir, "economy.db.v1.2.2.bak").exists(), "Dry-run must not create .bak in source dir");
            assertFalse(new File(sqliteDir, "hidden_players.json.migrated").exists(), "Dry-run must not rename hidden_players.json");

            // 2. Default live migration: imports Alice, reports Bob & Charlie as conflicts without overwriting
            MigrationReport r1 = SqliteToMysqlMigrator.migrate(
                    sqliteDir, mysql, false, false, Logger.getLogger("MigratorTest"));
            assertFalse(r1.dryRun());
            assertEquals(1, r1.accountsImported());
            assertEquals(0, r1.accountsIdenticalSkipped());
            assertEquals(2, r1.accountsConflicted());
            assertEquals(25050L, mysql.getBalanceCents(alice));
            assertTrue(mysql.isHidden(alice));
            assertEquals(500_00L, mysql.getBalanceCents(bob));
            assertEquals(0L, mysql.getBalanceCents(charlie));
            // Source directory STILL untouched byte-for-byte!
            assertArrayEquals(dbHashBefore, sha256(dbFile), "Live migration must also leave source economy.db untouched");

            // 3. Re-running default migration: Alice is identical-skipped, Bob & Charlie still conflicts
            MigrationReport r2 = SqliteToMysqlMigrator.migrate(
                    sqliteDir, mysql, false, false, Logger.getLogger("MigratorTest"));
            assertEquals(0, r2.accountsImported());
            assertEquals(1, r2.accountsIdenticalSkipped());
            assertEquals(2, r2.accountsConflicted());

            // 4. Running with overwrite=true resolves the 2 conflicts (Bob & Charlie); Alice stays identical-skipped
            MigrationReport r3 = SqliteToMysqlMigrator.migrate(
                    sqliteDir, mysql, true, false, Logger.getLogger("MigratorTest"));
            assertEquals(2, r3.accountsImported());
            assertEquals(1, r3.accountsIdenticalSkipped());
            assertEquals(0, r3.accountsConflicted());
            assertEquals(9999L, mysql.getBalanceCents(bob));
            assertEquals(50000L, mysql.getBalanceCents(charlie));
            assertEquals(59999L, r3.importedTotalCents());
            assertEquals(85049L, r3.sourceTotalCents());
        } finally {
            deleteRecursively(sqliteDir);
        }
    }

    @Test
    void migrationPreservesNameUpdatedAtTimestampsAndOriginalAuditIds() throws Exception {
        File sqliteDir = Files.createTempDirectory("de-sqlite-v2-").toFile();
        try {
            SqliteStorage src = new SqliteStorage(sqliteDir, Logger.getLogger("SrcSqlite"));
            src.connect();
            src.initialize();
            UUID older = UUID.randomUUID();
            UUID newer = UUID.randomUUID();
            src.setBalanceCents(older, "SharedName", true, 1000L, new AuditSpec("ECO_SET", null, "CONSOLE", "old"));
            src.setBalanceCents(newer, "SharedName", true, 2000L, new AuditSpec("ECO_SET", null, "CONSOLE", "new"));
            src.disconnect();

            // Set explicit distinct name_updated_at timestamps and audit IDs in SQLite
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + new File(sqliteDir, "economy.db").getAbsolutePath());
                 Statement st = c.createStatement()) {
                st.execute("UPDATE players SET name_updated_at = 1000000, updated_at = 9999999 WHERE uuid = '" + older + "'");
                st.execute("UPDATE players SET name_updated_at = 5000000, updated_at = 5000000 WHERE uuid = '" + newer + "'");
                st.execute("UPDATE audit_log SET id = 4201 WHERE target_uuid = '" + older + "'");
                st.execute("UPDATE audit_log SET id = 4209 WHERE target_uuid = '" + newer + "'");
            }

            MigrationReport report = SqliteToMysqlMigrator.migrate(
                    sqliteDir, mysql, false, false, Logger.getLogger("PreservationTest"));
            assertEquals(2, report.accountsImported());
            assertEquals(2, report.auditImported());

            // Ownership resolution in MySQL must prefer 'newer' because name_updated_at (5000000 > 1000000) was preserved
            assertEquals(newer, mysql.findAccountByName("SharedName").orElseThrow().uuid());
            assertEquals(1000000L, mysql.getAccount(older).orElseThrow().nameUpdatedAtMs());
            assertEquals(5000000L, mysql.getAccount(newer).orElseThrow().nameUpdatedAtMs());

            // Original audit IDs (4201 and 4209) must be preserved
            List<AuditEntry> audits = mysql.getAuditLogs(null, 1, 10).entries();
            assertEquals(2, audits.size());
            assertEquals(4209L, audits.get(0).id());
            assertEquals(4201L, audits.get(1).id());
        } finally {
            deleteRecursively(sqliteDir);
        }
    }

    @Test
    void mysqlInitDoesNotPreImportHiddenJsonWhenEconomyDbExists() throws Exception {
        File sharedDir = Files.createTempDirectory("de-mysql-v122-").toFile();
        try {
            UUID hiddenRich = UUID.randomUUID();
            File dbFile = new File(sharedDir, "economy.db");
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
                 Statement st = c.createStatement()) {
                st.execute("CREATE TABLE players (" +
                        "uuid TEXT PRIMARY KEY," +
                        "last_known_name TEXT NOT NULL DEFAULT 'Unknown'," +
                        "balance REAL NOT NULL DEFAULT 0.0)");
                st.execute("INSERT INTO players VALUES('" + hiddenRich + "', 'SecretRich', 987.65)");
            }
            Files.writeString(new File(sharedDir, "hidden_players.json").toPath(),
                    "[\"" + hiddenRich + "\"]", StandardCharsets.UTF_8);

            String prefix2 = "m" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "_";
            prefixesToDrop.add(prefix2);
            MysqlSettings s2 = new MysqlSettings(
                    settings.host(), settings.port(), settings.database(),
                    settings.username(), settings.password(), prefix2, "disable", 5, 5000L);
            MysqlStorage freshMysql = new MysqlStorage(sharedDir, s2, Logger.getLogger("FreshMysql"));
            freshMysql.connect();
            try {
                freshMysql.initialize();
                assertFalse(freshMysql.hasAccount(hiddenRich),
                        "MysqlStorage.initialize() must NOT insert 0-balance stub rows when economy.db is waiting to migrate");

                MigrationReport rep = SqliteToMysqlMigrator.migrate(
                        sharedDir, freshMysql, false, false, Logger.getLogger("FreshMysql"));
                assertEquals(1, rep.accountsImported());
                assertEquals(0, rep.accountsIdenticalSkipped());
                assertEquals(0, rep.accountsConflicted());
                assertEquals(98765L, freshMysql.getBalanceCents(hiddenRich));
                assertTrue(freshMysql.isHidden(hiddenRich));
                assertEquals("SecretRich", freshMysql.getAccount(hiddenRich).orElseThrow().name());
            } finally {
                freshMysql.disconnect();
            }
        } finally {
            deleteRecursively(sharedDir);
        }
    }

    @Test
    void migrationDoesNotReplayDrainedPendingNotificationsAndDetectsUsernameDifferences() throws Exception {
        File sqliteDir = Files.createTempDirectory("de-sqlite-replay-").toFile();
        try {
            SqliteStorage src = new SqliteStorage(sqliteDir, Logger.getLogger("ReplaySrc"));
            src.connect();
            src.initialize();
            UUID payer = UUID.randomUUID();
            UUID receiver = UUID.randomUUID();
            src.setBalanceCents(payer, "Payer", true, 10_000L, null);
            src.setBalanceCents(receiver, "NewUsername", true, 5_000L, null);
            assertTrue(src.transferCents(payer, "Payer", receiver, "NewUsername", true,
                    1_000L, false, true, null).success());
            src.disconnect();

            // Pre-seed receiver in MySQL with SAME balance & flags (60.00) but DIFFERENT username
            mysql.setBalanceCents(receiver, "StaleUsername", true, 6_000L, null);

            // 1. First migration: receiver's name mismatch MUST be reported as a conflict (not identical!)
            MigrationReport r1 = SqliteToMysqlMigrator.migrate(
                    sqliteDir, mysql, false, false, Logger.getLogger("ReplayTest"));
            assertEquals(1, r1.accountsImported()); // payer
            assertEquals(1, r1.accountsConflicted(), "Different username with same balance/flags must be reported as conflict");
            assertEquals(1, r1.pendingImported());

            // Player logs in and claims pending notification -> MySQL pending table is now EMPTY!
            assertEquals(1, mysql.claimPendingNotifications(receiver).size());
            assertTrue(mysql.claimPendingNotifications(receiver).isEmpty());

            // 2. Re-running migration (even with overwrite=true to resolve receiver's stale username)
            // MUST NOT replay the already-migrated pending notification!
            MigrationReport r2 = SqliteToMysqlMigrator.migrate(
                    sqliteDir, mysql, true, false, Logger.getLogger("ReplayTest"));
            assertEquals(1, r2.accountsImported()); // receiver updated to NewUsername
            assertEquals("NewUsername", mysql.getAccount(receiver).orElseThrow().name());
            assertEquals(0, r2.pendingImported(), "Already-migrated pending notifications must NOT replay after table empties");
            assertTrue(mysql.claimPendingNotifications(receiver).isEmpty());
        } finally {
            deleteRecursively(sqliteDir);
        }
    }

    private static byte[] sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return md.digest(Files.readAllBytes(f.toPath()));
    }

    private static void deleteRecursively(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }
}
