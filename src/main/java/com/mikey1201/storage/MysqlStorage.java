package com.mikey1201.storage;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

import org.mariadb.jdbc.MariaDbDataSource;

import com.mikey1201.config.EconomyConfig.MysqlSettings;
import com.mikey1201.managers.DatabaseException;
import com.mikey1201.utils.MoneyMath;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * HikariCP-backed MySQL / MariaDB implementation of {@link StorageProvider}
 * designed for multi-server Velocity/BungeeCord networks.
 *
 * Uses {@code MariaDbDataSource} with relocated SPI descriptors, configurable TLS
 * mode, explicit connect/socket timeouts, {@code utf8mb4_unicode_ci} collation,
 * deterministic UUID-ordered {@code SELECT ... FOR UPDATE} row locks with deadlock
 * retry (sleeping outside borrowed connections), rollback-failure eviction, and
 * conflict-aware SQLite import.
 */
public class MysqlStorage extends AbstractSqlStorage {

    private final File dataFolder;
    private final MysqlSettings settings;

    private volatile HikariDataSource dataSource;

    public MysqlStorage(File dataFolder, MysqlSettings settings, Logger logger) {
        super(
                logger,
                quoteTable(validatePrefix(settings.tablePrefix()) + "players"),
                quoteTable(validatePrefix(settings.tablePrefix()) + "audit_log"),
                quoteTable(validatePrefix(settings.tablePrefix()) + "pending_notifications"),
                quoteTable(validatePrefix(settings.tablePrefix()) + "schema_meta")
        );
        this.dataFolder = dataFolder;
        this.settings = settings;
    }

    private static String validatePrefix(String prefix) {
        if (prefix == null || !prefix.matches("^[a-zA-Z0-9_]{0,32}$")) {
            throw new IllegalArgumentException("Invalid MySQL table prefix: " + prefix);
        }
        return prefix;
    }

    private static String quoteTable(String raw) {
        return "`" + raw + "`";
    }

    @Override
    public String backendName() {
        return "mysql";
    }

    @Override
    public boolean isConnected() {
        HikariDataSource ds = this.dataSource;
        return ds != null && !ds.isClosed();
    }

    @Override
    public synchronized void connect() throws SQLException {
        if (dataSource != null && !dataSource.isClosed()) {
            return;
        }
        if (settings.host() == null || !settings.host().matches("^[a-zA-Z0-9._:-]{1,255}$")) {
            throw new SQLException("Invalid MySQL host: " + settings.host());
        }
        if (settings.database() == null || !settings.database().matches("^[a-zA-Z0-9_$-]{1,64}$")) {
            throw new SQLException("Invalid MySQL database name: " + settings.database());
        }
        int connectTimeoutMs = (int) Math.max(1_000L, Math.min(60_000L, settings.connectionTimeoutMs()));
        int socketTimeoutMs = Math.max(10_000, connectTimeoutMs * 3);
        String jdbcUrl = String.format(
                "jdbc:mariadb://%s:%d/%s?useUnicode=true&characterEncoding=utf8mb4"
                        + "&sslMode=%s&connectTimeout=%d&socketTimeout=%d&permitMysqlScheme=true",
                settings.host(), settings.port(), settings.database(),
                settings.sslMode(), connectTimeoutMs, socketTimeoutMs
        );

        MariaDbDataSource mariaDs = new MariaDbDataSource(jdbcUrl);
        mariaDs.setUser(settings.username());
        mariaDs.setPassword(settings.password());

        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("DiamondEconomy-MySQL");
        hikari.setDataSource(mariaDs);
        hikari.setMaximumPoolSize(settings.poolSize());
        hikari.setMinimumIdle(Math.min(2, settings.poolSize()));
        hikari.setConnectionTimeout(settings.connectionTimeoutMs());
        hikari.setMaxLifetime(1_800_000L);
        hikari.setKeepaliveTime(300_000L);
        hikari.setLeakDetectionThreshold(15_000L);

        HikariDataSource created = null;
        try {
            created = new HikariDataSource(hikari);
            try (Connection conn = created.getConnection()) {
                if (!conn.isValid(5)) {
                    throw new SQLException("MySQL/MariaDB validation check failed.");
                }
            }
            this.dataSource = created;
            logger.info("Successfully connected to MySQL/MariaDB (" + settings.host() + ":" + settings.port()
                    + "/" + settings.database() + ", sslMode=" + settings.sslMode() + ").");
        } catch (Exception e) {
            if (created != null) {
                created.close();
            }
            if (e instanceof SQLException sqle) {
                throw sqle;
            }
            throw new SQLException("Failed to initialize MySQL/MariaDB pool: " + e.getMessage(), e);
        }
    }

    @Override
    public void initialize() throws SQLException {
        try (Connection c = getConn(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + metaTable + " (" +
                    "meta_key VARCHAR(64) PRIMARY KEY," +
                    "meta_value VARCHAR(255) NOT NULL" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;");

            st.execute("CREATE TABLE IF NOT EXISTS " + playersTable + " (" +
                    "uuid CHAR(36) PRIMARY KEY," +
                    "last_known_name VARCHAR(64) NOT NULL DEFAULT 'Unknown'," +
                    "balance_cents BIGINT NOT NULL DEFAULT 0," +
                    "hidden TINYINT(1) NOT NULL DEFAULT 0," +
                    "pay_enabled TINYINT(1) NOT NULL DEFAULT 1," +
                    "is_player TINYINT(1) NOT NULL DEFAULT 1," +
                    "name_updated_at BIGINT NOT NULL DEFAULT 0," +
                    "updated_at BIGINT NOT NULL DEFAULT 0," +
                    "INDEX idx_players_name (last_known_name)," +
                    "INDEX idx_players_baltop_all (hidden, balance_cents DESC, uuid ASC)," +
                    "INDEX idx_players_baltop (hidden, is_player, balance_cents DESC, uuid ASC)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;");

            ensureNameUpdatedAtColumn(c);
            ensureBaltopAllIndex(c);

            st.execute("CREATE TABLE IF NOT EXISTS " + auditTable + " (" +
                    "id BIGINT AUTO_INCREMENT PRIMARY KEY," +
                    "timestamp BIGINT NOT NULL," +
                    "action VARCHAR(32) NOT NULL," +
                    "actor_uuid CHAR(36) NULL," +
                    "actor_name VARCHAR(64) NULL," +
                    "target_uuid CHAR(36) NOT NULL," +
                    "target_name VARCHAR(64) NULL," +
                    "amount_cents BIGINT NOT NULL," +
                    "balance_before_cents BIGINT NOT NULL," +
                    "balance_after_cents BIGINT NOT NULL," +
                    "note VARCHAR(128) NULL," +
                    "INDEX idx_audit_target_id (target_uuid, id DESC)," +
                    "INDEX idx_audit_actor_id (actor_uuid, id DESC)," +
                    "INDEX idx_audit_time (timestamp)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;");

            st.execute("CREATE TABLE IF NOT EXISTS " + pendingTable + " (" +
                    "id BIGINT AUTO_INCREMENT PRIMARY KEY," +
                    "recipient_uuid CHAR(36) NOT NULL," +
                    "sender_name VARCHAR(64) NOT NULL," +
                    "amount_cents BIGINT NOT NULL," +
                    "created_at BIGINT NOT NULL," +
                    "INDEX idx_pending_recipient (recipient_uuid, created_at ASC, id ASC)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;");

            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO " + metaTable + "(meta_key, meta_value) VALUES('schema_version', ?) " +
                            "ON DUPLICATE KEY UPDATE meta_value = VALUES(meta_value)")) {
                ps.setString(1, String.valueOf(SCHEMA_VERSION));
                ps.executeUpdate();
            }
        }

        if (dataFolder != null && !new File(dataFolder, "economy.db").exists()) {
            importLegacyHiddenPlayers();
        }
        logger.info("MySQL/MariaDB schema initialized (version " + SCHEMA_VERSION + ").");
    }

    private void ensureNameUpdatedAtColumn(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SHOW COLUMNS FROM " + playersTable + " LIKE 'name_updated_at'");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                try (Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE " + playersTable + " ADD COLUMN name_updated_at BIGINT NOT NULL DEFAULT 0");
                } catch (SQLException e) {
                    // Error 1060 = Duplicate column name (benign on simultaneous multi-server startup)
                    if (e.getErrorCode() != 1060) {
                        throw e;
                    }
                }
            }
        }
    }

    private void ensureBaltopAllIndex(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SHOW INDEX FROM " + playersTable + " WHERE Key_name = 'idx_players_baltop_all'");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                try (Statement st = c.createStatement()) {
                    st.execute("CREATE INDEX idx_players_baltop_all ON " + playersTable
                            + " (hidden, balance_cents DESC, uuid ASC)");
                } catch (SQLException e) {
                    // Error 1061 = Duplicate key name (benign on simultaneous multi-server startup)
                    if (e.getErrorCode() != 1061) {
                        throw e;
                    }
                }
            }
        }
    }

    private void importLegacyHiddenPlayers() throws SQLException {
        LegacyHiddenJsonImporter.ParseOutcome outcome = LegacyHiddenJsonImporter.readLegacyFile(dataFolder, logger);
        if (!outcome.fileExisted() || outcome.corrupt()) {
            return;
        }
        if (!outcome.uuids().isEmpty()) {
            long now = System.currentTimeMillis();
            inTransaction(c -> {
                String sql = "INSERT INTO " + playersTable
                        + "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) "
                        + "VALUES (?, 'Unknown', 0, 1, 1, 1, 0, ?) "
                        + "ON DUPLICATE KEY UPDATE hidden = 1, updated_at = VALUES(updated_at)";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    for (UUID uuid : outcome.uuids()) {
                        ps.setString(1, uuid.toString());
                        ps.setLong(2, now);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
            logger.info("Migrated " + outcome.uuids().size() + " hidden player(s) from hidden_players.json into MySQL.");
        }
        LegacyHiddenJsonImporter.archiveMigratedFile(dataFolder, logger);
    }

    /**
     * Conflict-aware import (or read-only {@code dryRun} preview) of a SQLite
     * {@link MigrationSnapshot} into MySQL/MariaDB.
     *
     * Never assumes a {@code 0.00} balance in MySQL is an untouched account:
     * - Missing in MySQL -> imported (preserving {@code name_updated_at} and {@code updated_at}).
     * - Identical balance & flags -> skipped cleanly.
     * - Different balance or flags -> reported as a {@link MigrationConflict} unless {@code overwrite == true}.
     * - Preserves original {@code audit_log.id} values when destination {@code audit_log} is empty.
     */
    public MigrationReport importSnapshot(MigrationSnapshot snapshot, boolean overwrite, boolean dryRun) {
        long sourceTotal = 0L;
        for (AccountRecord rec : snapshot.accounts()) {
            long clamped = Math.max(0L, Math.min(MoneyMath.MAX_BALANCE_CENTS, rec.balanceCents()));
            try {
                sourceTotal = MoneyMath.safeAdd(sourceTotal, clamped);
            } catch (ArithmeticException overflow) {
                sourceTotal = MoneyMath.MAX_BALANCE_CENTS;
            }
        }
        final long finalSourceTotal = sourceTotal;

        if (dryRun) {
            return withConn("Error running migration dry-run", c -> {
                Map<UUID, AccountRecord> existing = loadAllAccountsOnConnection(c);
                int wouldImport = 0;
                int identicalSkipped = 0;
                int conflicted = 0;
                long importedTotal = 0L;
                List<MigrationConflict> conflicts = new ArrayList<>();

                for (AccountRecord src : snapshot.accounts()) {
                    long clampedBal = Math.max(0L, Math.min(MoneyMath.MAX_BALANCE_CENTS, src.balanceCents()));
                    AccountRecord dst = existing.get(src.uuid());
                    if (dst == null) {
                        wouldImport++;
                        importedTotal = safeAddCapped(importedTotal, clampedBal);
                    } else if (accountsMatchData(src, dst, clampedBal)) {
                        identicalSkipped++;
                    } else if (overwrite) {
                        wouldImport++;
                        importedTotal = safeAddCapped(importedTotal, clampedBal);
                    } else {
                        conflicted++;
                        conflicts.add(new MigrationConflict(src.uuid(), src.name(), clampedBal, dst.balanceCents()));
                    }
                }
                boolean pendingAllowed = isTableEmpty(c, pendingTable) && !hasMetaFlag(c, "sqlite_pending_migrated");
                boolean auditAllowed = isTableEmpty(c, auditTable) && !hasMetaFlag(c, "sqlite_audit_migrated");
                int wouldPending = (!snapshot.pendingNotifications().isEmpty() && pendingAllowed)
                        ? snapshot.pendingNotifications().size() : 0;
                int wouldAudit = (!snapshot.auditEntries().isEmpty() && auditAllowed)
                        ? snapshot.auditEntries().size() : 0;
                return new MigrationReport(
                        wouldImport,
                        identicalSkipped,
                        conflicted,
                        List.copyOf(conflicts),
                        wouldPending,
                        !snapshot.pendingNotifications().isEmpty() && !pendingAllowed,
                        wouldAudit,
                        !snapshot.auditEntries().isEmpty() && !auditAllowed,
                        finalSourceTotal,
                        importedTotal,
                        true
                );
            });
        }

        return withTx("Error importing SQLite snapshot into MySQL", c -> {
            Map<UUID, AccountRecord> existing = loadAllAccountsOnConnection(c);
            int importedAccounts = 0;
            int identicalSkipped = 0;
            int conflicted = 0;
            long importedTotal = 0L;
            List<MigrationConflict> conflicts = new ArrayList<>();

            String upsertSql = "INSERT INTO " + playersTable
                    + "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE last_known_name = VALUES(last_known_name), "
                    + "balance_cents = VALUES(balance_cents), hidden = VALUES(hidden), "
                    + "pay_enabled = VALUES(pay_enabled), is_player = VALUES(is_player), "
                    + "name_updated_at = VALUES(name_updated_at), updated_at = VALUES(updated_at)";
            String insertNewSql = "INSERT INTO " + playersTable
                    + "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";

            try (PreparedStatement psNew = c.prepareStatement(insertNewSql);
                 PreparedStatement psUpsert = c.prepareStatement(upsertSql)) {
                int newBatch = 0;
                int upsertBatch = 0;
                for (AccountRecord src : snapshot.accounts()) {
                    long clampedBal = Math.max(0L, Math.min(MoneyMath.MAX_BALANCE_CENTS, src.balanceCents()));
                    AccountRecord dst = existing.get(src.uuid());
                    if (dst == null) {
                        bindAccountWrite(psNew, src, clampedBal);
                        psNew.addBatch();
                        importedAccounts++;
                        importedTotal = safeAddCapped(importedTotal, clampedBal);
                        if (++newBatch >= 500) {
                            psNew.executeBatch();
                            newBatch = 0;
                        }
                    } else if (accountsMatchData(src, dst, clampedBal)) {
                        identicalSkipped++;
                    } else if (overwrite) {
                        bindAccountWrite(psUpsert, src, clampedBal);
                        psUpsert.addBatch();
                        importedAccounts++;
                        importedTotal = safeAddCapped(importedTotal, clampedBal);
                        if (++upsertBatch >= 500) {
                            psUpsert.executeBatch();
                            upsertBatch = 0;
                        }
                    } else {
                        conflicted++;
                        conflicts.add(new MigrationConflict(src.uuid(), src.name(), clampedBal, dst.balanceCents()));
                    }
                }
                if (newBatch > 0) psNew.executeBatch();
                if (upsertBatch > 0) psUpsert.executeBatch();
            }

            boolean pendingAllowed = isTableEmpty(c, pendingTable) && !hasMetaFlag(c, "sqlite_pending_migrated");
            int pendingImported = 0;
            if (!snapshot.pendingNotifications().isEmpty() && pendingAllowed) {
                String pendSql = "INSERT INTO " + pendingTable
                        + "(recipient_uuid, sender_name, amount_cents, created_at) VALUES (?, ?, ?, ?)";
                try (PreparedStatement ps = c.prepareStatement(pendSql)) {
                    int batch = 0;
                    for (PendingNotification n : snapshot.pendingNotifications()) {
                        ps.setString(1, n.recipientUuid().toString());
                        ps.setString(2, safeAccountName(n.senderName()));
                        ps.setLong(3, n.amountCents());
                        ps.setLong(4, n.createdAtMs());
                        ps.addBatch();
                        pendingImported++;
                        if (++batch >= 500) {
                            ps.executeBatch();
                            batch = 0;
                        }
                    }
                    if (batch > 0) ps.executeBatch();
                }
                setMetaFlag(c, "sqlite_pending_migrated", "1");
            }

            boolean auditAllowed = isTableEmpty(c, auditTable) && !hasMetaFlag(c, "sqlite_audit_migrated");
            int auditImported = 0;
            if (!snapshot.auditEntries().isEmpty() && auditAllowed) {
                // Preserve exact original audit_log IDs when importing into an empty destination table
                String auditSql = "INSERT INTO " + auditTable
                        + "(id, timestamp, action, actor_uuid, actor_name, target_uuid, target_name, "
                        + "amount_cents, balance_before_cents, balance_after_cents, note) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                try (PreparedStatement ps = c.prepareStatement(auditSql)) {
                    int batch = 0;
                    for (AuditEntry e : snapshot.auditEntries()) {
                        ps.setLong(1, e.id());
                        ps.setLong(2, e.timestampMs());
                        ps.setString(3, truncateUtf16Safe(e.action(), MAX_ACTION_LEN));
                        ps.setString(4, e.actorUuid() != null ? e.actorUuid().toString() : null);
                        ps.setString(5, truncateUtf16Safe(e.actorName(), MAX_NAME_LEN));
                        ps.setString(6, e.targetUuid().toString());
                        ps.setString(7, safeAccountName(e.targetName()));
                        ps.setLong(8, e.amountCents());
                        ps.setLong(9, e.balanceBeforeCents());
                        ps.setLong(10, e.balanceAfterCents());
                        ps.setString(11, truncateUtf16Safe(e.note(), MAX_NOTE_LEN));
                        ps.addBatch();
                        auditImported++;
                        if (++batch >= 500) {
                            ps.executeBatch();
                            batch = 0;
                        }
                    }
                    if (batch > 0) ps.executeBatch();
                }
                setMetaFlag(c, "sqlite_audit_migrated", "1");
            }

            return new MigrationReport(
                    importedAccounts,
                    identicalSkipped,
                    conflicted,
                    List.copyOf(conflicts),
                    pendingImported,
                    !snapshot.pendingNotifications().isEmpty() && !pendingAllowed,
                    auditImported,
                    !snapshot.auditEntries().isEmpty() && !auditAllowed,
                    finalSourceTotal,
                    importedTotal,
                    false
            );
        });
    }

    private void bindAccountWrite(PreparedStatement ps, AccountRecord src, long clampedBal) throws SQLException {
        ps.setString(1, src.uuid().toString());
        ps.setString(2, safeAccountName(src.name()));
        ps.setLong(3, clampedBal);
        ps.setInt(4, src.hidden() ? 1 : 0);
        ps.setInt(5, src.payEnabled() ? 1 : 0);
        ps.setInt(6, src.isPlayer() ? 1 : 0);
        ps.setLong(7, src.nameUpdatedAtMs());
        ps.setLong(8, src.updatedAtMs());
    }

    private static boolean accountsMatchData(AccountRecord src, AccountRecord dst, long clampedBal) {
        return java.util.Objects.equals(safeAccountName(src.name()), dst.name())
                && dst.balanceCents() == clampedBal
                && dst.hidden() == src.hidden()
                && dst.payEnabled() == src.payEnabled()
                && dst.isPlayer() == src.isPlayer();
    }

    private boolean hasMetaFlag(Connection c, String key) throws SQLException {
        String sql = "SELECT meta_value FROM " + metaTable + " WHERE meta_key = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void setMetaFlag(Connection c, String key, String value) throws SQLException {
        String sql = "INSERT INTO " + metaTable + "(meta_key, meta_value) VALUES (?, ?) "
                + "ON DUPLICATE KEY UPDATE meta_value = VALUES(meta_value)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    private static long safeAddCapped(long a, long b) {
        try {
            return MoneyMath.safeAdd(a, b);
        } catch (ArithmeticException overflow) {
            return MoneyMath.MAX_BALANCE_CENTS;
        }
    }

    private Map<UUID, AccountRecord> loadAllAccountsOnConnection(Connection c) throws SQLException {
        Map<UUID, AccountRecord> map = new HashMap<>();
        String sql = "SELECT uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, "
                + "name_updated_at, updated_at FROM " + playersTable;
        try (PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                AccountRecord rec = mapAccount(rs);
                map.put(rec.uuid(), rec);
            }
        }
        return map;
    }

    private boolean isTableEmpty(Connection c, String quotedTable) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT 1 FROM " + quotedTable + " LIMIT 1")) {
            return !rs.next();
        }
    }

    @Override
    public synchronized void disconnect() {
        HikariDataSource ds = this.dataSource;
        if (ds != null && !ds.isClosed()) {
            this.dataSource = null;
            ds.close();
            logger.info("MySQL/MariaDB connection pool closed.");
        }
    }

    private Connection getConn() throws SQLException {
        HikariDataSource ds = this.dataSource;
        if (ds == null || ds.isClosed()) {
            throw new DatabaseException("MySQL/MariaDB pool is not connected.");
        }
        return ds.getConnection();
    }

    @Override
    public boolean hasAccount(UUID uuid) {
        return withConn("Error checking account", c -> hasAccountOnConnection(c, uuid));
    }

    @Override
    public boolean createAccountIfAbsent(UUID uuid, String name, boolean isPlayer) {
        return withConn("Error creating account", c -> {
            long now = System.currentTimeMillis();
            String sql = "INSERT IGNORE INTO " + playersTable
                    + "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) "
                    + "VALUES (?, ?, 0, 0, 1, ?, ?, ?)";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, safeAccountName(name));
                ps.setInt(3, isPlayer ? 1 : 0);
                ps.setLong(4, now);
                ps.setLong(5, now);
                return ps.executeUpdate() > 0;
            }
        });
    }

    @Override
    public boolean syncPlayerNameOnJoin(UUID uuid, String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String safeName = safeAccountName(name);
        return withTx("Error syncing player name on join", c -> {
            AccountRecord existing = selectAccountOnConnection(c, uuid, false);
            boolean nameChanged = existing == null || !safeName.equals(existing.name());
            long now = System.currentTimeMillis();
            String sql = "INSERT INTO " + playersTable
                    + "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) "
                    + "VALUES (?, ?, 0, 0, 1, 1, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE last_known_name = VALUES(last_known_name), "
                    + "is_player = 1, name_updated_at = VALUES(name_updated_at), updated_at = VALUES(updated_at)";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, safeName);
                ps.setLong(3, now);
                ps.setLong(4, now);
                ps.executeUpdate();
            }
            return nameChanged;
        });
    }

    @Override
    public long getBalanceCents(UUID uuid) {
        return withConn("Error getting balance", c -> getBalanceCentsOnConnection(c, uuid));
    }

    @Override
    public Optional<AccountRecord> getAccount(UUID uuid) {
        return withConn("Error reading account", c -> getAccountOnConnection(c, uuid));
    }

    @Override
    public Optional<AccountRecord> findAccountByName(String exactName) {
        if (exactName == null || exactName.isBlank()) {
            return Optional.empty();
        }
        return withConn("Error looking up account by name", c -> {
            String sql = "SELECT uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, "
                    + "name_updated_at, updated_at FROM " + playersTable
                    + " WHERE last_known_name = ? AND CHAR_LENGTH(last_known_name) = CHAR_LENGTH(?) "
                    + "ORDER BY CASE WHEN CAST(last_known_name AS BINARY) = CAST(? AS BINARY) THEN 0 ELSE 1 END, "
                    + "is_player DESC, name_updated_at DESC, updated_at DESC LIMIT 1";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, exactName);
                ps.setString(2, exactName);
                ps.setString(3, exactName);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(mapAccount(rs)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public MutationResult depositCents(
            UUID uuid,
            String nameIfCreated,
            boolean isPlayerIfCreated,
            long amountCents,
            AuditSpec audit
    ) {
        if (amountCents < 0L) {
            return MutationResult.fail(FailureReason.INVALID_AMOUNT, "Cannot deposit a negative amount.", 0L);
        }
        return withTx("Error depositing balance", c -> {
            long now = System.currentTimeMillis();
            AccountRecord row = selectOrCreateForUpdate(c, uuid, safeAccountName(nameIfCreated), isPlayerIfCreated, now);
            long before = row.balanceCents();
            long after;
            try {
                after = MoneyMath.safeAdd(before, amountCents);
            } catch (ArithmeticException overflow) {
                throw new AbortTransactionException(
                        MutationResult.fail(FailureReason.BALANCE_OVERFLOW, "Balance overflow.", before));
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + playersTable + " SET balance_cents = ?, updated_at = ? WHERE uuid = ?")) {
                ps.setLong(1, after);
                ps.setLong(2, now);
                ps.setString(3, uuid.toString());
                ps.executeUpdate();
            }
            if (audit != null) {
                insertAudit(c, now, audit, uuid, row.name(), amountCents, before, after);
            }
            return MutationResult.ok(before, after);
        });
    }

    @Override
    public MutationResult tryWithdrawCents(UUID uuid, long amountCents, AuditSpec audit) {
        if (amountCents < 0L) {
            return MutationResult.fail(FailureReason.INVALID_AMOUNT, "Cannot withdraw a negative amount.", 0L);
        }
        return withTx("Error withdrawing balance", c -> {
            AccountRecord row = selectAccountOnConnection(c, uuid, true);
            if (row == null) {
                throw new AbortTransactionException(
                        MutationResult.fail(FailureReason.ACCOUNT_NOT_FOUND, "Account doesn't exist.", 0L));
            }
            if (row.balanceCents() < amountCents) {
                throw new AbortTransactionException(
                        MutationResult.fail(FailureReason.INSUFFICIENT_FUNDS, "Insufficient funds.", row.balanceCents()));
            }
            long before = row.balanceCents();
            long after = before - amountCents;
            long now = System.currentTimeMillis();
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + playersTable + " SET balance_cents = ?, updated_at = ? WHERE uuid = ? AND balance_cents >= ?")) {
                ps.setLong(1, after);
                ps.setLong(2, now);
                ps.setString(3, uuid.toString());
                ps.setLong(4, amountCents);
                if (ps.executeUpdate() == 0) {
                    throw new AbortTransactionException(
                            MutationResult.fail(FailureReason.INSUFFICIENT_FUNDS, "Insufficient funds.", before));
                }
            }
            if (audit != null) {
                insertAudit(c, now, audit, uuid, row.name(), amountCents, before, after);
            }
            return MutationResult.ok(before, after);
        });
    }

    @Override
    public MutationResult setBalanceCents(
            UUID uuid,
            String nameIfCreated,
            boolean isPlayerIfCreated,
            long newBalanceCents,
            AuditSpec audit
    ) {
        if (newBalanceCents < 0L || newBalanceCents > MoneyMath.MAX_BALANCE_CENTS) {
            return MutationResult.fail(FailureReason.BALANCE_OVERFLOW, "Balance out of allowed range.", 0L);
        }
        return withTx("Error setting balance", c -> {
            long now = System.currentTimeMillis();
            AccountRecord row = selectOrCreateForUpdate(c, uuid, safeAccountName(nameIfCreated), isPlayerIfCreated, now);
            long before = row.balanceCents();
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + playersTable + " SET balance_cents = ?, updated_at = ? WHERE uuid = ?")) {
                ps.setLong(1, newBalanceCents);
                ps.setLong(2, now);
                ps.setString(3, uuid.toString());
                ps.executeUpdate();
            }
            if (audit != null) {
                insertAudit(c, now, audit, uuid, row.name(), newBalanceCents, before, newBalanceCents);
            }
            return MutationResult.ok(before, newBalanceCents);
        });
    }

    @Override
    public TransferResult transferCents(
            UUID fromUuid,
            String fromName,
            UUID toUuid,
            String toName,
            boolean toIsPlayer,
            long amountCents,
            boolean enforcePayEnabled,
            boolean queueOfflineNotification,
            AuditSpec audit
    ) {
        TransferResult invalid = validateTransferArgs(fromUuid, toUuid, amountCents);
        if (invalid != null) {
            return invalid;
        }
        return withTx("Error executing transfer", c -> {
            long now = System.currentTimeMillis();
            String u1 = fromUuid.toString();
            String u2 = toUuid.toString();
            UUID firstUuid = u1.compareTo(u2) < 0 ? fromUuid : toUuid;
            UUID secondUuid = u1.compareTo(u2) < 0 ? toUuid : fromUuid;

            AccountRecord firstRow = selectAccountOnConnection(c, firstUuid, true);
            AccountRecord secondRow = selectAccountOnConnection(c, secondUuid, true);
            AccountRecord sender = fromUuid.equals(firstUuid) ? firstRow : secondRow;
            AccountRecord receiver = toUuid.equals(firstUuid) ? firstRow : secondRow;

            if (sender == null || sender.balanceCents() < amountCents) {
                throw new AbortTransactionException(
                        TransferResult.fail(FailureReason.INSUFFICIENT_FUNDS, "Insufficient funds."));
            }
            if (enforcePayEnabled && receiver != null && !receiver.payEnabled()) {
                throw new AbortTransactionException(
                        TransferResult.fail(FailureReason.PAYMENTS_DISABLED, "Recipient is not accepting payments."));
            }
            if (receiver == null) {
                ensureRowExists(c, toUuid, safeAccountName(toName), toIsPlayer, now);
                receiver = selectAccountOnConnection(c, toUuid, true);
                if (enforcePayEnabled && receiver != null && !receiver.payEnabled()) {
                    throw new AbortTransactionException(
                            TransferResult.fail(FailureReason.PAYMENTS_DISABLED, "Recipient is not accepting payments."));
                }
            }
            long receiverBefore = receiver.balanceCents();
            long receiverAfter;
            try {
                receiverAfter = MoneyMath.safeAdd(receiverBefore, amountCents);
            } catch (ArithmeticException overflow) {
                throw new AbortTransactionException(
                        TransferResult.fail(FailureReason.BALANCE_OVERFLOW, "Recipient balance overflow."));
            }
            long senderAfter = sender.balanceCents() - amountCents;

            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + playersTable + " SET balance_cents = ?, updated_at = ? WHERE uuid = ? AND balance_cents >= ?")) {
                ps.setLong(1, senderAfter);
                ps.setLong(2, now);
                ps.setString(3, u1);
                ps.setLong(4, amountCents);
                if (ps.executeUpdate() == 0) {
                    throw new AbortTransactionException(
                            TransferResult.fail(FailureReason.INSUFFICIENT_FUNDS, "Insufficient funds."));
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + playersTable + " SET balance_cents = ?, updated_at = ? WHERE uuid = ?")) {
                ps.setLong(1, receiverAfter);
                ps.setLong(2, now);
                ps.setString(3, u2);
                ps.executeUpdate();
            }

            if (queueOfflineNotification) {
                String safeFromName = (fromName != null && !fromName.isBlank()) ? fromName : sender.name();
                insertPendingNotification(c, toUuid, safeFromName, amountCents, now);
            }
            if (audit != null) {
                insertAudit(c, now, audit, toUuid, receiver.name(), amountCents, receiverBefore, receiverAfter);
            }
            return TransferResult.ok(senderAfter, receiverAfter);
        });
    }

    @Override
    public boolean toggleHidden(UUID uuid, String nameIfCreated) {
        return withTx("Error toggling hidden status", c -> {
            long now = System.currentTimeMillis();
            AccountRecord row = selectOrCreateForUpdate(c, uuid, safeAccountName(nameIfCreated), true, now);
            boolean newHidden = !row.hidden();
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + playersTable + " SET hidden = ?, updated_at = ? WHERE uuid = ?")) {
                ps.setInt(1, newHidden ? 1 : 0);
                ps.setLong(2, now);
                ps.setString(3, uuid.toString());
                ps.executeUpdate();
            }
            return newHidden;
        });
    }

    @Override
    public boolean isHidden(UUID uuid) {
        return withConn("Error checking hidden status", c -> isHiddenOnConnection(c, uuid));
    }

    @Override
    public boolean togglePayEnabled(UUID uuid, String nameIfCreated) {
        return withTx("Error toggling pay status", c -> {
            long now = System.currentTimeMillis();
            AccountRecord row = selectOrCreateForUpdate(c, uuid, safeAccountName(nameIfCreated), true, now);
            boolean newPayEnabled = !row.payEnabled();
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + playersTable + " SET pay_enabled = ?, updated_at = ? WHERE uuid = ?")) {
                ps.setInt(1, newPayEnabled ? 1 : 0);
                ps.setLong(2, now);
                ps.setString(3, uuid.toString());
                ps.executeUpdate();
            }
            return newPayEnabled;
        });
    }

    @Override
    public boolean setPayEnabled(UUID uuid, String nameIfCreated, boolean enabled) {
        return withTx("Error setting pay status", c -> {
            long now = System.currentTimeMillis();
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO " + playersTable
                            + "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) "
                            + "VALUES (?, ?, 0, 0, ?, 1, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE pay_enabled = VALUES(pay_enabled), updated_at = VALUES(updated_at)")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, safeAccountName(nameIfCreated));
                ps.setInt(3, enabled ? 1 : 0);
                ps.setLong(4, now);
                ps.setLong(5, now);
                ps.executeUpdate();
            }
            return enabled;
        });
    }

    @Override
    public boolean isPayEnabled(UUID uuid) {
        return withConn("Error checking pay_enabled", c -> isPayEnabledOnConnection(c, uuid));
    }

    @Override
    public BaltopPage getTopBalances(int page, int pageSize, boolean excludeNonPlayer, boolean excludeZero) {
        int safePageSize = Math.max(1, Math.min(100, pageSize));
        int safePage = Math.max(1, page);
        String where = buildBaltopWhere(excludeNonPlayer, excludeZero);

        return withConn("Error querying top balances", c -> {
            int totalAccounts = 0;
            long totalCirculation = 0L;
            String countSql = "SELECT COUNT(*) AS cnt, COALESCE(SUM(balance_cents), 0) AS total_sum FROM "
                    + playersTable + " WHERE " + where;
            try (PreparedStatement ps = c.prepareStatement(countSql);
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    totalAccounts = rs.getInt("cnt");
                    totalCirculation = parseSafeSumCents(rs.getBigDecimal("total_sum"));
                }
            }
            if (totalAccounts == 0) {
                return new BaltopPage(List.of(), 1, 1, 0, 0L);
            }
            int totalPages = Math.max(1, (int) Math.ceil((double) totalAccounts / safePageSize));
            if (safePage > totalPages) {
                return new BaltopPage(List.of(), safePage, totalPages, totalAccounts, totalCirculation);
            }
            long offset = (long) (safePage - 1) * safePageSize;
            List<BalanceEntry> entries = queryBaltopEntriesOnConnection(c, where, safePageSize, offset);
            return new BaltopPage(entries, safePage, totalPages, totalAccounts, totalCirculation);
        });
    }

    @Override
    public int getPlayerRank(UUID uuid, boolean excludeNonPlayer, boolean excludeZero) {
        return withConn("Error calculating player rank",
                c -> getPlayerRankOnConnection(c, uuid, excludeNonPlayer, excludeZero));
    }

    @Override
    public List<PendingNotification> claimPendingNotifications(UUID recipientUuid) {
        return withTx("Error claiming pending notifications",
                c -> claimPendingNotificationsOnConnection(c, recipientUuid, true));
    }

    @Override
    public void requeuePendingNotifications(List<PendingNotification> notifications) {
        if (notifications == null || notifications.isEmpty()) {
            return;
        }
        withTx("Error requeuing pending notifications", c -> {
            requeuePendingNotificationsOnConnection(c, notifications);
            return null;
        });
    }

    @Override
    public AuditPage getAuditLogs(UUID targetFilterOrNull, int page, int pageSize) {
        return withConn("Error reading audit log",
                c -> getAuditLogsOnConnection(c, targetFilterOrNull, page, pageSize));
    }

    @Override
    public int pruneAuditLogs(long olderThanEpochMs, int batchSize) {
        int safeBatch = Math.max(1, Math.min(10_000, batchSize));
        return withConn("Error pruning audit log", c -> {
            String sql = "DELETE FROM " + auditTable + " WHERE timestamp < ? ORDER BY timestamp ASC LIMIT ?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, olderThanEpochMs);
                ps.setInt(2, safeBatch);
                return ps.executeUpdate();
            }
        });
    }

    // ---- Internal helpers ----

    private AccountRecord selectOrCreateForUpdate(
            Connection c,
            UUID uuid,
            String safeName,
            boolean isPlayer,
            long now
    ) throws SQLException {
        AccountRecord row = selectAccountOnConnection(c, uuid, true);
        if (row == null) {
            ensureRowExists(c, uuid, safeName, isPlayer, now);
            row = selectAccountOnConnection(c, uuid, true);
        }
        return row;
    }

    private void ensureRowExists(Connection c, UUID uuid, String safeName, boolean isPlayer, long now) throws SQLException {
        String sql = "INSERT IGNORE INTO " + playersTable
                + "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) "
                + "VALUES (?, ?, 0, 0, 1, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setString(2, safeName);
            ps.setInt(3, isPlayer ? 1 : 0);
            ps.setLong(4, now);
            ps.setLong(5, now);
            ps.executeUpdate();
        }
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection c) throws SQLException;
    }

    private static final class AbortTransactionException extends RuntimeException {
        private final Object result;

        AbortTransactionException(Object result) {
            this.result = result;
        }
    }

    private <T> T withConn(String errorMessage, SqlWork<T> work) {
        try (Connection c = getConn()) {
            return work.run(c);
        } catch (SQLException e) {
            throw new DatabaseException(errorMessage, e);
        }
    }

    private <T> T withTx(String errorMessage, SqlWork<T> work) {
        try {
            return inTransaction(work);
        } catch (DatabaseException e) {
            throw e;
        } catch (SQLException e) {
            throw new DatabaseException(errorMessage, e);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T inTransaction(SqlWork<T> work) throws SQLException {
        final int maxAttempts = 5;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            boolean shouldRetry = false;
            HikariDataSource ds = this.dataSource;
            try (Connection c = getConn()) {
                boolean prevAutoCommit = c.getAutoCommit();
                c.setAutoCommit(false);
                boolean transactionClosed = false;
                boolean committing = false;
                try {
                    T result = work.run(c);
                    committing = true;
                    c.commit();
                    transactionClosed = true;
                    return result;
                } catch (AbortTransactionException abort) {
                    transactionClosed = rollbackOrEvict(ds, c);
                    return (T) abort.result;
                } catch (SQLException e) {
                    transactionClosed = rollbackOrEvict(ds, c);
                    if (!committing && isRetryableDeadlock(e) && attempt < maxAttempts) {
                        shouldRetry = true;
                    } else if (committing) {
                        throw new DatabaseException("MySQL commit failed with uncertain outcome", e, true);
                    } else {
                        throw e;
                    }
                } catch (Throwable e) {
                    transactionClosed = rollbackOrEvict(ds, c);
                    if (e instanceof RuntimeException re) {
                        throw re;
                    }
                    if (e instanceof Error err) {
                        throw err;
                    }
                    throw new SQLException(e);
                } finally {
                    if (transactionClosed) {
                        try {
                            c.setAutoCommit(prevAutoCommit);
                        } catch (SQLException autoCommitEx) {
                            logger.severe("MySQL setAutoCommit restore failed; evicting connection: "
                                    + autoCommitEx.getMessage());
                            if (ds != null && !ds.isClosed()) {
                                try {
                                    ds.evictConnection(c);
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                }
            }
            // Backoff sleep runs AFTER closing Connection c so the pool slot is returned first
            if (shouldRetry) {
                sleepBackoff(attempt);
            }
        }
        throw new SQLException("Transaction failed after retries.");
    }

    private boolean rollbackOrEvict(HikariDataSource ds, Connection c) {
        try {
            c.rollback();
            return true;
        } catch (SQLException rollbackEx) {
            logger.severe("MySQL rollback failed; evicting connection to prevent implicit partial commit: "
                    + rollbackEx.getMessage());
            if (ds != null && !ds.isClosed()) {
                try {
                    ds.evictConnection(c);
                } catch (Throwable ignored) {
                }
            }
            return false;
        }
    }

    private static boolean isRetryableDeadlock(SQLException e) {
        String state = e.getSQLState();
        int code = e.getErrorCode();
        return "40001".equals(state) || code == 1213 || code == 1205;
    }

    private static void sleepBackoff(int attempt) {
        try {
            Thread.sleep(10L * attempt + (long) (Math.random() * 15));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
