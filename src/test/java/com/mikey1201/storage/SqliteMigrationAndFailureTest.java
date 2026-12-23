package com.mikey1201.storage;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies zero-loss v1.2.2 -> v2.0.0 SQLite migration, legacy hidden_players.json
 * import (valid, mixed-case, orphan, empty, corrupt), corrupt/read-only DB defense,
 * and index utilization.
 */
class SqliteMigrationAndFailureTest {

    private File dataFolder;
    private final Logger logger = Logger.getLogger("MigrationTest");

    @BeforeEach
    void setUp() throws Exception {
        dataFolder = Files.createTempDirectory("de-migration-").toFile();
    }

    @AfterEach
    void tearDown() {
        deleteRecursively(dataFolder);
    }

    @Test
    void migratesV122DatabaseAndHiddenJsonWithZeroDataLossAndIdempotency() throws Exception {
        File dbFile = new File(dataFolder, "economy.db");
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        UUID town = UUID.randomUUID();
        UUID jsonOnly = UUID.randomUUID();

        // Build an authentic v1.2.2 SQLite database
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE players (" +
                    "uuid TEXT PRIMARY KEY," +
                    "last_known_name TEXT NOT NULL DEFAULT 'Unknown'," +
                    "balance REAL NOT NULL DEFAULT 0.0)");
            st.execute("INSERT INTO players VALUES('" + alice + "', 'Alice', 123.45)");
            st.execute("INSERT INTO players VALUES('" + bob + "', 'Bob', 0.30000000000000004)");
            st.execute("INSERT INTO players VALUES('" + town + "', 'Town-Prosperity', 10.005)");
        }

        // Write legacy hidden_players.json with uppercase UUID, duplicate, orphan UUID, and invalid entry
        String legacyJson = "["
                + "\"" + alice.toString().toUpperCase() + "\","
                + "\"" + alice + "\","
                + "\"" + jsonOnly + "\","
                + "\"not-a-uuid\","
                + "null"
                + "]";
        Files.writeString(new File(dataFolder, "hidden_players.json").toPath(), legacyJson, StandardCharsets.UTF_8);

        // First v2.0.0 startup migrates everything atomically
        SqliteStorage storage = new SqliteStorage(dataFolder, logger);
        storage.connect();
        storage.initialize();

        assertTrue(new File(dataFolder, "economy.db.v1.2.2.bak").exists(), "Pre-migration backup must be created");
        assertFalse(new File(dataFolder, "hidden_players.json").exists(), "Legacy JSON should be archived after commit");
        assertTrue(new File(dataFolder, "hidden_players.json.migrated").exists());

        assertEquals(12345L, storage.getBalanceCents(alice));
        assertEquals(30L, storage.getBalanceCents(bob), "Float-drift 0.30000000000000004 must migrate to exact 30 cents");
        assertEquals(1001L, storage.getBalanceCents(town), "10.005 must round HALF_UP to 1001 cents");
        assertTrue(storage.isHidden(alice), "Uppercase UUID in hidden_players.json must migrate");
        assertFalse(storage.isHidden(bob));
        assertTrue(storage.isHidden(jsonOnly), "UUID present only in hidden_players.json must be preserved");
        assertEquals(0L, storage.getBalanceCents(jsonOnly));

        storage.disconnect();

        // Second startup must be 100% idempotent
        SqliteStorage restart = new SqliteStorage(dataFolder, logger);
        restart.connect();
        restart.initialize();
        assertEquals(12345L, restart.getBalanceCents(alice));
        assertTrue(restart.isHidden(alice));
        assertTrue(restart.isHidden(jsonOnly));
        restart.disconnect();
    }

    @Test
    void corruptHiddenPlayersJsonIsPreservedAndDoesNotAbortStartup() throws Exception {
        File hidden = new File(dataFolder, "hidden_players.json");
        Files.writeString(hidden.toPath(), "corrupt {{{ json", StandardCharsets.UTF_8);

        SqliteStorage storage = new SqliteStorage(dataFolder, logger);
        storage.connect();
        storage.initialize();
        storage.disconnect();

        File corruptBackup = new File(dataFolder, "hidden_players.json.corrupt");
        assertTrue(corruptBackup.exists());
        assertEquals("corrupt {{{ json", Files.readString(corruptBackup.toPath(), StandardCharsets.UTF_8));
    }

    @Test
    void corruptSqliteHeaderIsDetectedAndNeverOverwritten() throws Exception {
        File dbFile = new File(dataFolder, "economy.db");
        byte[] garbage = "THIS IS CORRUPTED DATA NOT SQLITE".getBytes(StandardCharsets.UTF_8);
        Files.write(dbFile.toPath(), garbage);

        SqliteStorage storage = new SqliteStorage(dataFolder, logger);
        assertThrows(SQLException.class, storage::connect);
        assertArrayEquals(garbage, Files.readAllBytes(dbFile.toPath()),
                "Corrupt economy.db must NEVER be overwritten or wiped");
    }

    @Test
    void readOnlyDatabaseFailsCleanlyOnConnect() throws Exception {
        SqliteStorage initial = new SqliteStorage(dataFolder, logger);
        initial.connect();
        initial.initialize();
        initial.disconnect();

        File dbFile = new File(dataFolder, "economy.db");
        assertTrue(dbFile.setReadOnly());
        // Skip assertion if running as root where chmod 444 is still writable
        org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(dbFile.toPath()),
                "Skipping read-only file test when OS ignores read-only permission (e.g. root)");
        try {
            SqliteStorage ro = new SqliteStorage(dataFolder, logger);
            assertThrows(SQLException.class, ro::connect);
        } finally {
            dbFile.setWritable(true);
        }
    }

    @Test
    void indexesAreUsedForNameLookupAndBaltop() throws Exception {
        SqliteStorage storage = new SqliteStorage(dataFolder, logger);
        storage.connect();
        storage.initialize();
        storage.disconnect();

        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + new File(dataFolder, "economy.db").getAbsolutePath());
             Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "EXPLAIN QUERY PLAN SELECT uuid FROM players WHERE last_known_name = 'Alice' COLLATE NOCASE")) {
                assertTrue(rs.next());
                String detail = rs.getString("detail");
                assertTrue(detail.contains("idx_players_last_known_name"),
                        "Name lookup should use index, got: " + detail);
            }
            // Default baltop query (exclude-non-player-accounts: false) must use idx_players_baltop_all with NO TEMP B-TREE
            try (ResultSet rs = st.executeQuery(
                    "EXPLAIN QUERY PLAN SELECT uuid, last_known_name, balance_cents FROM players " +
                            "WHERE hidden = 0 ORDER BY balance_cents DESC, uuid ASC LIMIT 10")) {
                StringBuilder plan = new StringBuilder();
                while (rs.next()) {
                    plan.append(rs.getString("detail")).append(" | ");
                }
                String detail = plan.toString();
                assertTrue(detail.contains("idx_players_baltop_all"),
                        "Default baltop should use idx_players_baltop_all, got: " + detail);
                assertFalse(detail.contains("TEMP B-TREE"),
                        "Default baltop must NOT use TEMP B-TREE sort, got: " + detail);
            }
            // Filtered baltop query (exclude-non-player-accounts: true) must use idx_players_baltop with NO TEMP B-TREE
            try (ResultSet rs = st.executeQuery(
                    "EXPLAIN QUERY PLAN SELECT uuid, last_known_name, balance_cents FROM players " +
                            "WHERE hidden = 0 AND is_player = 1 ORDER BY balance_cents DESC, uuid ASC LIMIT 10")) {
                StringBuilder plan = new StringBuilder();
                while (rs.next()) {
                    plan.append(rs.getString("detail")).append(" | ");
                }
                String detail = plan.toString();
                assertTrue(detail.contains("idx_players_baltop"),
                        "Filtered baltop should use idx_players_baltop, got: " + detail);
                assertFalse(detail.contains("TEMP B-TREE"),
                        "Filtered baltop must NOT use TEMP B-TREE sort, got: " + detail);
            }
            try (ResultSet rs = st.executeQuery(
                    "EXPLAIN QUERY PLAN SELECT id FROM audit_log WHERE actor_uuid = 'abc' ORDER BY id DESC LIMIT 10")) {
                assertTrue(rs.next());
                String detail = rs.getString("detail");
                assertTrue(detail.contains("idx_audit_actor_id"),
                        "Audit log actor lookup should use idx_audit_actor_id, got: " + detail);
            }
        }
    }

    private static void deleteRecursively(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }
}
