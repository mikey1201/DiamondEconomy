package com.mikey1201.storage;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.UUID;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import com.mikey1201.DiamondEconomy;
import com.mikey1201.storage.StorageProvider.AccountRecord;
import com.mikey1201.storage.StorageProvider.BaltopPage;

import static org.junit.jupiter.api.Assertions.*;

/**
 * High-scale (100,000 accounts + 50,000 audit rows) latency benchmark,
 * offline-mode case-collision verification, and corrupt YAML reload defense.
 */
class ScaleAndOfflineCaseTest {

    private File tempDir;

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("de-scale-").toFile();
    }

    @AfterEach
    void tearDown() {
        deleteRecursively(tempDir);
    }

    @Test
    void hundredThousandAccountsAndFiftyThousandAuditRowsStayFast() throws Exception {
        SqliteStorage sqlite = new SqliteStorage(tempDir, Logger.getLogger("ScaleTest"));
        sqlite.connect();
        sqlite.initialize();
        sqlite.disconnect();

        // Bulk-seed 100,000 player rows and 50,000 audit rows directly for speed
        UUID topPlayer = UUID.randomUUID();
        UUID midPlayer = UUID.randomUUID();
        long now = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + new File(tempDir, "economy.db").getAbsolutePath())) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO players(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, updated_at) " +
                            "VALUES (?, ?, ?, 0, 1, 1, ?)")) {
                for (int i = 0; i < 99_998; i++) {
                    ps.setString(1, UUID.randomUUID().toString());
                    ps.setString(2, "Player_" + i);
                    ps.setLong(3, (i % 10_000) * 100L);
                    ps.setLong(4, now);
                    ps.addBatch();
                    if (i % 5000 == 0) ps.executeBatch();
                }
                ps.setString(1, topPlayer.toString());
                ps.setString(2, "RichestPlayer");
                ps.setLong(3, 999_999_900L);
                ps.setLong(4, now);
                ps.addBatch();

                ps.setString(1, midPlayer.toString());
                ps.setString(2, "MiddlePlayer");
                ps.setLong(3, 500_000L);
                ps.setLong(4, now);
                ps.addBatch();
                ps.executeBatch();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO audit_log(timestamp, action, actor_uuid, actor_name, target_uuid, target_name, " +
                            "amount_cents, balance_before_cents, balance_after_cents, note) " +
                            "VALUES (?, 'PAY', ?, 'Actor', ?, 'Target', 100, 0, 100, null)")) {
                long oldTs = now - 40L * 86_400_000L;
                for (int i = 0; i < 50_000; i++) {
                    ps.setLong(1, i < 40_000 ? oldTs : now);
                    ps.setString(2, topPlayer.toString());
                    ps.setString(3, midPlayer.toString());
                    ps.addBatch();
                    if (i % 5000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
            c.commit();
        }

        sqlite = new SqliteStorage(tempDir, Logger.getLogger("ScaleTest"));
        sqlite.connect();
        sqlite.initialize();
        try {
            long t0 = System.nanoTime();
            AccountRecord found = sqlite.findAccountByName("richestplayer").orElseThrow();
            long nameMs = (System.nanoTime() - t0) / 1_000_000L;
            assertEquals(topPlayer, found.uuid());
            assertTrue(nameMs < 1000, "Indexed name lookup across 100k rows should be fast, took " + nameMs + "ms");

            t0 = System.nanoTime();
            BaltopPage page1 = sqlite.getTopBalances(1, 10, true, false);
            long baltopMs = (System.nanoTime() - t0) / 1_000_000L;
            assertEquals(100_000, page1.totalAccounts());
            assertEquals(topPlayer, page1.entries().get(0).uuid());
            assertTrue(baltopMs < 2000, "Baltop across 100k rows should be fast, took " + baltopMs + "ms");

            t0 = System.nanoTime();
            int rank = sqlite.getPlayerRank(topPlayer, true, false);
            long rankMs = (System.nanoTime() - t0) / 1_000_000L;
            assertEquals(1, rank);
            assertTrue(rankMs < 1500, "Rank lookup across 100k rows should be fast, took " + rankMs + "ms");

            t0 = System.nanoTime();
            int pruned = sqlite.pruneAuditLogs(now - 30L * 86_400_000L, 1000);
            long pruneMs = (System.nanoTime() - t0) / 1_000_000L;
            assertEquals(1000, pruned);
            assertTrue(pruneMs < 1500, "Bounded 1000-row prune across 50k audit rows should be fast, took " + pruneMs + "ms");
        } finally {
            sqlite.disconnect();
        }
    }

    @Test
    void offlineModeCaseCollisionPrefersExactCase() throws Exception {
        SqliteStorage sqlite = new SqliteStorage(tempDir, Logger.getLogger("CaseTest"));
        sqlite.connect();
        sqlite.initialize();
        try {
            UUID upperSteve = UUID.nameUUIDFromBytes("OfflinePlayer:Steve".getBytes(StandardCharsets.UTF_8));
            UUID lowerSteve = UUID.nameUUIDFromBytes("OfflinePlayer:steve".getBytes(StandardCharsets.UTF_8));
            sqlite.setBalanceCents(upperSteve, "Steve", true, 50_000L, null);
            sqlite.setBalanceCents(lowerSteve, "steve", true, 10_000L, null);

            assertEquals(upperSteve, sqlite.findAccountByName("Steve").orElseThrow().uuid());
            assertEquals(lowerSteve, sqlite.findAccountByName("steve").orElseThrow().uuid());
            // Different case still resolves deterministically
            assertTrue(sqlite.findAccountByName("STEVE").isPresent());
        } finally {
            sqlite.disconnect();
        }
    }

    @Test
    void corruptConfigAndMessagesYamlDoNotCrashReload() throws Exception {
        System.setProperty("bstats.relocatecheck", "false");
        ServerMock server = MockBukkit.mock();
        try {
            DiamondEconomy plugin = MockBukkit.load(DiamondEconomy.class);
            PlayerMock admin = server.addPlayer("Admin");
            admin.setOp(true);
            plugin.getEconomyService().syncPlayerNameOnJoin(admin.getUniqueId(), "Admin");

            // Switch currency to EMERALD first so we can verify corrupt reload does NOT revert to DIAMOND!
            plugin.getConfig().set("currency-item", "EMERALD");
            plugin.saveConfig();
            assertTrue(plugin.getConfigManager().reload().success());
            assertEquals(org.bukkit.Material.EMERALD, plugin.getConfigManager().current().currencyItem());

            // Break messages.yml and config.yml with invalid YAML syntax!
            Files.writeString(new File(plugin.getDataFolder(), "messages.yml").toPath(),
                    "balance:\n  self: \"unterminated quote\n  [broken: yaml:::", StandardCharsets.UTF_8);
            Files.writeString(new File(plugin.getDataFolder(), "config.yml").toPath(),
                    "currency-item: [broken\n  bad: : yaml", StandardCharsets.UTF_8);

            assertDoesNotThrow(() -> admin.performCommand("de reload"));
            assertEquals(org.bukkit.Material.EMERALD, plugin.getConfigManager().current().currencyItem(),
                    "Corrupt config.yml reload must keep previous EMERALD config instead of silently reverting to DIAMOND");
            assertTrue(admin.performCommand("balance"));
        } finally {
            MockBukkit.unmock();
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
