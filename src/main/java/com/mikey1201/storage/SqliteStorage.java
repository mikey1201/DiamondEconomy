package com.mikey1201.storage;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;

import com.mikey1201.managers.DatabaseException;
import com.mikey1201.utils.MoneyMath;

/**
 * Thread-safe, WAL-enabled SQLite implementation of {@link StorageProvider}.
 *
 * Serializes all operations with a fair {@link ReentrantLock} over a single
 * JDBC connection, validates existing DB files before touching them, creates a
 * pristine pre-WAL backup before migrating v1.2.2 {@code economy.db}, and
 * imports legacy {@code hidden_players.json}.
 */
public class SqliteStorage extends AbstractSqlStorage {

    private static final byte[] SQLITE_MAGIC = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);

    private final File dataFolder;
    private final File dbFile;
    private final String dbUrl;
    private final ReentrantLock lock = new ReentrantLock(true);

    private volatile Connection connection;

    public SqliteStorage(File dataFolder, Logger logger) {
        super(logger, "players", "audit_log", "pending_notifications", "schema_meta");
        this.dataFolder = dataFolder;
        this.dbFile = new File(dataFolder, "economy.db");
        this.dbUrl = "jdbc:sqlite:" + dbFile.getAbsolutePath();
    }

    @Override
    public String backendName() {
        return "sqlite";
    }

    @Override
    public boolean isConnected() {
        Connection c = this.connection;
        if (c == null) {
            return false;
        }
        try {
            return !c.isClosed();
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public void connect() throws SQLException {
        lock.lock();
        try {
            if (connection != null && !connection.isClosed()) {
                return;
            }
            if (!dataFolder.exists() && !dataFolder.mkdirs()) {
                throw new SQLException("Could not create plugin data folder: " + dataFolder.getAbsolutePath());
            }

            validateExistingDbFile();

            try {
                Class.forName("org.sqlite.JDBC");
            } catch (ClassNotFoundException e) {
                logger.severe("SQLite JDBC driver not found!");
                throw new SQLException("SQLite JDBC driver not found.", e);
            }

            Connection conn = DriverManager.getConnection(dbUrl);
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA busy_timeout = 5000");
                try (ResultSet rs = st.executeQuery("PRAGMA quick_check")) {
                    if (rs.next()) {
                        String status = rs.getString(1);
                        if (!"ok".equalsIgnoreCase(status)) {
                            conn.close();
                            throw new SQLException("SQLite integrity check failed (" + status
                                    + "). Refusing to overwrite " + dbFile.getName());
                        }
                    }
                }
                // If this is a legacy v1.2.2 DB, take a pristine pre-WAL backup BEFORE switching journal_mode!
                backupLegacyBeforeWalIfNeeded(conn);

                try (ResultSet rs = st.executeQuery("PRAGMA journal_mode = WAL")) {
                    if (rs.next()) {
                        String mode = rs.getString(1);
                        if (!"wal".equalsIgnoreCase(mode)) {
                            logger.warning("SQLite journal_mode fell back to '" + mode + "' instead of WAL.");
                        }
                    }
                }
                st.execute("PRAGMA synchronous = NORMAL");
                st.execute("PRAGMA wal_autocheckpoint = 1000");
            } catch (SQLException e) {
                try {
                    conn.close();
                } catch (SQLException ignored) {
                }
                throw e;
            }
            this.connection = conn;
            logger.info("Successfully connected to the SQLite database.");
        } finally {
            lock.unlock();
        }
    }

    private void backupLegacyBeforeWalIfNeeded(Connection conn) throws SQLException {
        if (!dbFile.exists() || dbFile.length() == 0L) {
            return;
        }
        if (!tableExists(conn, "players")) {
            return;
        }
        Set<String> cols = tableColumns(conn, "players");
        if (cols.contains("balance_cents")) {
            return;
        }
        Path backup = dbFile.toPath().resolveSibling("economy.db.v1.2.2.bak");
        if (Files.exists(backup)) {
            backup = dbFile.toPath().resolveSibling("economy.db.v1.2.2." + System.currentTimeMillis() + ".bak");
        }
        try {
            Files.copy(dbFile.toPath(), backup, StandardCopyOption.COPY_ATTRIBUTES);
            logger.info("Created pristine pre-migration backup: " + backup.getFileName());
        } catch (IOException e) {
            throw new SQLException("Failed to create pre-migration backup before schema upgrade: " + e.getMessage(), e);
        }
    }

    private void validateExistingDbFile() throws SQLException {
        if (!dbFile.exists()) {
            return;
        }
        if (!dbFile.canWrite()) {
            throw new SQLException("Database file " + dbFile.getAbsolutePath()
                    + " is read-only. Economy writes cannot proceed.");
        }
        long length = dbFile.length();
        if (length == 0L) {
            return;
        }
        if (length < SQLITE_MAGIC.length) {
            throw new SQLException("Database file " + dbFile.getAbsolutePath()
                    + " is truncated/corrupt (" + length + " bytes). Refusing to overwrite.");
        }
        try (InputStream in = Files.newInputStream(dbFile.toPath())) {
            byte[] header = in.readNBytes(SQLITE_MAGIC.length);
            if (header.length != SQLITE_MAGIC.length || !Arrays.equals(header, SQLITE_MAGIC)) {
                throw new SQLException("Database file " + dbFile.getAbsolutePath()
                        + " has a corrupt SQLite header. Refusing to overwrite.");
            }
        } catch (IOException e) {
            throw new SQLException("Could not read database file header: " + e.getMessage(), e);
        }
    }

    @Override
    public void initialize() throws SQLException {
        lock.lock();
        try {
            Connection c = requireConn();
            migrateLegacySchemaIfNeeded(c);

            try (Statement st = c.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS schema_meta (" +
                        "meta_key TEXT PRIMARY KEY," +
                        "meta_value TEXT NOT NULL" +
                        ");");
                st.execute("CREATE TABLE IF NOT EXISTS players (" +
                        "uuid TEXT PRIMARY KEY," +
                        "last_known_name TEXT NOT NULL DEFAULT 'Unknown'," +
                        "balance_cents INTEGER NOT NULL DEFAULT 0," +
                        "hidden INTEGER NOT NULL DEFAULT 0," +
                        "pay_enabled INTEGER NOT NULL DEFAULT 1," +
                        "is_player INTEGER NOT NULL DEFAULT 1," +
                        "name_updated_at INTEGER NOT NULL DEFAULT 0," +
                        "updated_at INTEGER NOT NULL DEFAULT 0" +
                        ");");
                st.execute("CREATE INDEX IF NOT EXISTS idx_players_last_known_name " +
                        "ON players(last_known_name COLLATE NOCASE);");
                // Covers default baltop query (exclude-non-player-accounts: false) without temp B-tree sort
                st.execute("CREATE INDEX IF NOT EXISTS idx_players_baltop_all " +
                        "ON players(hidden, balance_cents DESC, uuid ASC);");
                // Covers filtered baltop query (exclude-non-player-accounts: true)
                st.execute("CREATE INDEX IF NOT EXISTS idx_players_baltop " +
                        "ON players(hidden, is_player, balance_cents DESC, uuid ASC);");

                st.execute("CREATE TABLE IF NOT EXISTS audit_log (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                        "timestamp INTEGER NOT NULL," +
                        "action TEXT NOT NULL," +
                        "actor_uuid TEXT," +
                        "actor_name TEXT," +
                        "target_uuid TEXT NOT NULL," +
                        "target_name TEXT," +
                        "amount_cents INTEGER NOT NULL," +
                        "balance_before_cents INTEGER NOT NULL," +
                        "balance_after_cents INTEGER NOT NULL," +
                        "note TEXT" +
                        ");");
                st.execute("CREATE INDEX IF NOT EXISTS idx_audit_target_id " +
                        "ON audit_log(target_uuid, id DESC);");
                st.execute("CREATE INDEX IF NOT EXISTS idx_audit_actor_id " +
                        "ON audit_log(actor_uuid, id DESC);");
                st.execute("CREATE INDEX IF NOT EXISTS idx_audit_time " +
                        "ON audit_log(timestamp);");

                st.execute("CREATE TABLE IF NOT EXISTS pending_notifications (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                        "recipient_uuid TEXT NOT NULL," +
                        "sender_name TEXT NOT NULL," +
                        "amount_cents INTEGER NOT NULL," +
                        "created_at INTEGER NOT NULL" +
                        ");");
                st.execute("CREATE INDEX IF NOT EXISTS idx_pending_recipient " +
                        "ON pending_notifications(recipient_uuid, created_at ASC, id ASC);");
            }

            importLegacyHiddenPlayers(c);

            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO schema_meta(meta_key, meta_value) VALUES('schema_version', ?) " +
                            "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value")) {
                ps.setString(1, String.valueOf(SCHEMA_VERSION));
                ps.executeUpdate();
            }

            logger.info("SQLite schema initialized (version " + SCHEMA_VERSION + ").");
        } finally {
            lock.unlock();
        }
    }

    private void migrateLegacySchemaIfNeeded(Connection c) throws SQLException {
        if (!tableExists(c, "players")) {
            return;
        }
        Set<String> cols = tableColumns(c, "players");
        if (cols.contains("balance_cents")) {
            ensureColumn(c, cols, "hidden", "INTEGER NOT NULL DEFAULT 0");
            ensureColumn(c, cols, "pay_enabled", "INTEGER NOT NULL DEFAULT 1");
            ensureColumn(c, cols, "is_player", "INTEGER NOT NULL DEFAULT 1");
            ensureColumn(c, cols, "name_updated_at", "INTEGER NOT NULL DEFAULT 0");
            ensureColumn(c, cols, "updated_at", "INTEGER NOT NULL DEFAULT 0");
            return;
        }

        logger.info("Detected v1.2.2 SQLite schema. Migrating players table to v2.0.0...");
        // Ensure a backup exists (backupLegacyBeforeWalIfNeeded normally already created it in connect())
        if (!Files.exists(dbFile.toPath().resolveSibling("economy.db.v1.2.2.bak")) && dbFile.exists()) {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                if (rs.next() && rs.getInt(1) != 0) {
                    throw new SQLException("SQLite WAL checkpoint reported busy before migration; aborting safely.");
                }
            }
            Path backup = dbFile.toPath().resolveSibling("economy.db.v1.2.2.bak");
            try {
                Files.copy(dbFile.toPath(), backup, StandardCopyOption.COPY_ATTRIBUTES);
                logger.info("Created pre-migration backup: " + backup.getFileName());
            } catch (IOException e) {
                throw new SQLException("Failed to create pre-migration backup before schema upgrade: " + e.getMessage(), e);
            }
        }

        long now = System.currentTimeMillis();
        inTransaction(c, () -> {
            try (Statement st = c.createStatement()) {
                st.execute("DROP TABLE IF EXISTS players_v2_migration;");
                st.execute("CREATE TABLE players_v2_migration (" +
                        "uuid TEXT PRIMARY KEY," +
                        "last_known_name TEXT NOT NULL DEFAULT 'Unknown'," +
                        "balance_cents INTEGER NOT NULL DEFAULT 0," +
                        "hidden INTEGER NOT NULL DEFAULT 0," +
                        "pay_enabled INTEGER NOT NULL DEFAULT 1," +
                        "is_player INTEGER NOT NULL DEFAULT 1," +
                        "name_updated_at INTEGER NOT NULL DEFAULT 0," +
                        "updated_at INTEGER NOT NULL DEFAULT 0" +
                        ");");
            }

            int totalRows = 0;
            int migratedCount = 0;
            int rejectedCount = 0;
            int adjustedBalances = 0;
            long migratedSupplyCents = 0L;
            int batchPending = 0;
            Set<String> seenUuids = new HashSet<>();

            // Deterministic rowid ordering ensures consistent duplicate-UUID resolution
            try (PreparedStatement sel = c.prepareStatement("SELECT uuid, last_known_name, balance FROM players ORDER BY rowid ASC");
                 ResultSet rs = sel.executeQuery();
                 PreparedStatement ins = c.prepareStatement(
                         "INSERT OR IGNORE INTO players_v2_migration" +
                                 "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) " +
                                 "VALUES (?, ?, ?, 0, 1, 1, ?, ?)")) {
                while (rs.next()) {
                    totalRows++;
                    String rawUuid = rs.getString("uuid");
                    if (rawUuid == null || rawUuid.isBlank()) {
                        rejectedCount++;
                        continue;
                    }
                    String normalizedUuid;
                    try {
                        normalizedUuid = UUID.fromString(rawUuid.trim()).toString();
                    } catch (IllegalArgumentException badUuid) {
                        logger.warning("Skipping invalid UUID during v1.2.2 migration: '" + rawUuid + "'");
                        rejectedCount++;
                        continue;
                    }
                    if (!seenUuids.add(normalizedUuid)) {
                        logger.warning("Skipping duplicate normalized UUID during v1.2.2 migration: '" + rawUuid + "'");
                        rejectedCount++;
                        continue;
                    }
                    String name = safeAccountName(rs.getString("last_known_name"));
                    double legacyBal = rs.getDouble("balance");
                    long cents = 0L;
                    if (!Double.isFinite(legacyBal)) {
                        logger.warning("Non-finite legacy balance (" + legacyBal + ") for " + normalizedUuid + "; migrated as 0.00.");
                        adjustedBalances++;
                    } else if (legacyBal < 0.0) {
                        logger.warning("Negative legacy balance (" + legacyBal + ") for " + normalizedUuid + "; clamped to 0.00.");
                        adjustedBalances++;
                    } else {
                        try {
                            cents = MoneyMath.toCents(legacyBal);
                        } catch (IllegalArgumentException overflow) {
                            cents = MoneyMath.MAX_BALANCE_CENTS;
                            adjustedBalances++;
                            logger.warning("Clamped out-of-range legacy balance for " + normalizedUuid);
                        }
                    }
                    ins.setString(1, normalizedUuid);
                    ins.setString(2, name);
                    ins.setLong(3, cents);
                    ins.setLong(4, now);
                    ins.setLong(5, now);
                    ins.addBatch();
                    migratedCount++;
                    try {
                        migratedSupplyCents = MoneyMath.safeAdd(migratedSupplyCents, cents);
                    } catch (ArithmeticException ignored) {
                        migratedSupplyCents = MoneyMath.MAX_BALANCE_CENTS;
                    }
                    if (++batchPending >= 1000) {
                        ins.executeBatch();
                        batchPending = 0;
                    }
                }
                if (batchPending > 0) {
                    ins.executeBatch();
                }
            }

            try (Statement st = c.createStatement()) {
                st.execute("DROP TABLE players;");
                st.execute("ALTER TABLE players_v2_migration RENAME TO players;");
            }
            logger.info("v1.2.2 migration summary: sourceRows=" + totalRows
                    + ", migrated=" + migratedCount
                    + ", rejected=" + rejectedCount
                    + ", adjustedBalances=" + adjustedBalances
                    + ", totalSupply=" + MoneyMath.format(migratedSupplyCents));
            return null;
        });
    }

    private void importLegacyHiddenPlayers(Connection c) throws SQLException {
        LegacyHiddenJsonImporter.ParseOutcome outcome = LegacyHiddenJsonImporter.readLegacyFile(dataFolder, logger);
        if (!outcome.fileExisted() || outcome.corrupt()) {
            return;
        }
        if (!outcome.uuids().isEmpty()) {
            long now = System.currentTimeMillis();
            inTransaction(c, () -> {
                String sql = "INSERT INTO players(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) " +
                        "VALUES (?, 'Unknown', 0, 1, 1, 1, 0, ?) " +
                        "ON CONFLICT(uuid) DO UPDATE SET hidden = 1, updated_at = excluded.updated_at";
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
            logger.info("Migrated " + outcome.uuids().size() + " hidden player(s) from hidden_players.json into SQLite.");
        }
        LegacyHiddenJsonImporter.archiveMigratedFile(dataFolder, logger);
    }

    private boolean tableExists(Connection c, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private Set<String> tableColumns(Connection c, String table) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
            }
        }
        return cols;
    }

    private void ensureColumn(Connection c, Set<String> existingCols, String colName, String colDef) throws SQLException {
        if (!existingCols.contains(colName.toLowerCase(Locale.ROOT))) {
            try (Statement st = c.createStatement()) {
                st.execute("ALTER TABLE players ADD COLUMN " + colName + " " + colDef + ";");
            }
        }
    }

    @Override
    public void disconnect() {
        lock.lock();
        try {
            if (connection != null && !connection.isClosed()) {
                try (Statement st = connection.createStatement()) {
                    st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                } catch (SQLException ignored) {
                }
                connection.close();
                connection = null;
                logger.info("SQLite database connection closed.");
            }
        } catch (SQLException e) {
            logger.severe("Failed to close SQLite database connection: " + e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    public MigrationSnapshot exportSnapshot() {
        return withConn("Error exporting SQLite snapshot", this::exportSnapshotOnConnection);
    }

    @Override
    public boolean hasAccount(UUID uuid) {
        return withConn("Error checking account", c -> hasAccountOnConnection(c, uuid));
    }

    @Override
    public boolean createAccountIfAbsent(UUID uuid, String name, boolean isPlayer) {
        return withConn("Error creating account", c -> {
            long now = System.currentTimeMillis();
            String sql = "INSERT OR IGNORE INTO players" +
                    "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) " +
                    "VALUES (?, ?, 0, 0, 1, ?, ?, ?)";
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
            String sql = "INSERT INTO players" +
                    "(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) " +
                    "VALUES (?, ?, 0, 0, 1, 1, ?, ?) " +
                    "ON CONFLICT(uuid) DO UPDATE SET last_known_name = excluded.last_known_name, " +
                    "is_player = 1, name_updated_at = excluded.name_updated_at, updated_at = excluded.updated_at";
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
            String sql = "SELECT uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, " +
                    "name_updated_at, updated_at FROM players WHERE last_known_name = ? COLLATE NOCASE " +
                    "ORDER BY CASE WHEN last_known_name = ? THEN 0 ELSE 1 END, is_player DESC, " +
                    "name_updated_at DESC, updated_at DESC LIMIT 1";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, exactName);
                ps.setString(2, exactName);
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
            String safeName = safeAccountName(nameIfCreated);
            AccountRecord row = selectAccountOnConnection(c, uuid, false);
            long before = row != null ? row.balanceCents() : 0L;
            long after;
            try {
                after = MoneyMath.safeAdd(before, amountCents);
            } catch (ArithmeticException overflow) {
                return MutationResult.fail(FailureReason.BALANCE_OVERFLOW, "Balance overflow.", before);
            }

            String targetName = upsertBalance(c, uuid, row, safeName, isPlayerIfCreated, after, now);
            if (audit != null) {
                insertAudit(c, now, audit, uuid, targetName, amountCents, before, after);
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
            AccountRecord row = selectAccountOnConnection(c, uuid, false);
            if (row == null) {
                return MutationResult.fail(FailureReason.ACCOUNT_NOT_FOUND, "Account doesn't exist.", 0L);
            }
            if (row.balanceCents() < amountCents) {
                return MutationResult.fail(FailureReason.INSUFFICIENT_FUNDS, "Insufficient funds.", row.balanceCents());
            }
            long before = row.balanceCents();
            long after = before - amountCents;
            long now = System.currentTimeMillis();
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE players SET balance_cents = ?, updated_at = ? WHERE uuid = ? AND balance_cents >= ?")) {
                ps.setLong(1, after);
                ps.setLong(2, now);
                ps.setString(3, uuid.toString());
                ps.setLong(4, amountCents);
                if (ps.executeUpdate() == 0) {
                    return MutationResult.fail(FailureReason.INSUFFICIENT_FUNDS, "Insufficient funds.", before);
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
            String safeName = safeAccountName(nameIfCreated);
            AccountRecord row = selectAccountOnConnection(c, uuid, false);
            long before = row != null ? row.balanceCents() : 0L;
            String targetName = upsertBalance(c, uuid, row, safeName, isPlayerIfCreated, newBalanceCents, now);
            if (audit != null) {
                insertAudit(c, now, audit, uuid, targetName, newBalanceCents, before, newBalanceCents);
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
            AccountRecord sender = selectAccountOnConnection(c, fromUuid, false);
            if (sender == null || sender.balanceCents() < amountCents) {
                return TransferResult.fail(FailureReason.INSUFFICIENT_FUNDS, "Insufficient funds.");
            }
            AccountRecord receiver = selectAccountOnConnection(c, toUuid, false);
            if (enforcePayEnabled && receiver != null && !receiver.payEnabled()) {
                return TransferResult.fail(FailureReason.PAYMENTS_DISABLED, "Recipient is not accepting payments.");
            }
            long receiverBefore = receiver != null ? receiver.balanceCents() : 0L;
            long receiverAfter;
            try {
                receiverAfter = MoneyMath.safeAdd(receiverBefore, amountCents);
            } catch (ArithmeticException overflow) {
                return TransferResult.fail(FailureReason.BALANCE_OVERFLOW, "Recipient balance overflow.");
            }
            long senderAfter = sender.balanceCents() - amountCents;

            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE players SET balance_cents = ?, updated_at = ? WHERE uuid = ? AND balance_cents >= ?")) {
                ps.setLong(1, senderAfter);
                ps.setLong(2, now);
                ps.setString(3, fromUuid.toString());
                ps.setLong(4, amountCents);
                if (ps.executeUpdate() == 0) {
                    return TransferResult.fail(FailureReason.INSUFFICIENT_FUNDS, "Insufficient funds.");
                }
            }

            String effectiveToName = upsertBalance(
                    c, toUuid, receiver, safeAccountName(toName), toIsPlayer, receiverAfter, now);

            if (queueOfflineNotification) {
                String safeFromName = (fromName != null && !fromName.isBlank()) ? fromName : sender.name();
                insertPendingNotification(c, toUuid, safeFromName, amountCents, now);
            }
            if (audit != null) {
                insertAudit(c, now, audit, toUuid, effectiveToName, amountCents, receiverBefore, receiverAfter);
            }
            return TransferResult.ok(senderAfter, receiverAfter);
        });
    }

    @Override
    public boolean toggleHidden(UUID uuid, String nameIfCreated) {
        return withTx("Error toggling hidden status", c -> {
            long now = System.currentTimeMillis();
            AccountRecord row = selectAccountOnConnection(c, uuid, false);
            boolean newHidden = row == null || !row.hidden();
            if (row == null) {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO players(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) " +
                                "VALUES (?, ?, 0, ?, 1, 1, ?, ?)")) {
                    ps.setString(1, uuid.toString());
                    ps.setString(2, safeAccountName(nameIfCreated));
                    ps.setInt(3, newHidden ? 1 : 0);
                    ps.setLong(4, now);
                    ps.setLong(5, now);
                    ps.executeUpdate();
                }
            } else {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE players SET hidden = ?, updated_at = ? WHERE uuid = ?")) {
                    ps.setInt(1, newHidden ? 1 : 0);
                    ps.setLong(2, now);
                    ps.setString(3, uuid.toString());
                    ps.executeUpdate();
                }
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
            AccountRecord row = selectAccountOnConnection(c, uuid, false);
            boolean newPayEnabled = row != null && !row.payEnabled();
            if (row == null) {
                newPayEnabled = false;
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO players(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) " +
                                "VALUES (?, ?, 0, 0, 0, 1, ?, ?)")) {
                    ps.setString(1, uuid.toString());
                    ps.setString(2, safeAccountName(nameIfCreated));
                    ps.setLong(3, now);
                    ps.setLong(4, now);
                    ps.executeUpdate();
                }
            } else {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE players SET pay_enabled = ?, updated_at = ? WHERE uuid = ?")) {
                    ps.setInt(1, newPayEnabled ? 1 : 0);
                    ps.setLong(2, now);
                    ps.setString(3, uuid.toString());
                    ps.executeUpdate();
                }
            }
            return newPayEnabled;
        });
    }

    @Override
    public boolean setPayEnabled(UUID uuid, String nameIfCreated, boolean enabled) {
        return withTx("Error setting pay status", c -> {
            long now = System.currentTimeMillis();
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO players(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) " +
                            "VALUES (?, ?, 0, 0, ?, 1, ?, ?) " +
                            "ON CONFLICT(uuid) DO UPDATE SET pay_enabled = excluded.pay_enabled, updated_at = excluded.updated_at")) {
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
            try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM players WHERE " + where);
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    totalAccounts = rs.getInt(1);
                }
            }
            if (totalAccounts == 0) {
                return new BaltopPage(List.of(), 1, 1, 0, 0L);
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(SUM(balance_cents), 0) FROM players WHERE " + where);
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    totalCirculation = Math.max(0L, Math.min(MoneyMath.MAX_BALANCE_CENTS, rs.getLong(1)));
                }
            } catch (SQLException ex) {
                String msg = ex.getMessage() != null ? ex.getMessage().toLowerCase(Locale.ROOT) : "";
                if (!msg.contains("overflow")) {
                    throw ex;
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT CAST(COALESCE(SUM(CAST(balance_cents AS REAL)), 0) AS TEXT) FROM players WHERE " + where);
                     ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        totalCirculation = parseSafeSumCents(rs.getString(1));
                    }
                }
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
                c -> claimPendingNotificationsOnConnection(c, recipientUuid, false));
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
            String sql = "DELETE FROM audit_log WHERE id IN (" +
                    "SELECT id FROM audit_log WHERE timestamp < ? ORDER BY timestamp ASC LIMIT ?)";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, olderThanEpochMs);
                ps.setInt(2, safeBatch);
                return ps.executeUpdate();
            }
        });
    }

    // ---- Internal helpers ----

    private String upsertBalance(
            Connection c,
            UUID uuid,
            AccountRecord existing,
            String safeName,
            boolean isPlayerIfCreated,
            long newBalanceCents,
            long now
    ) throws SQLException {
        if (existing == null) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO players(uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, name_updated_at, updated_at) " +
                            "VALUES (?, ?, ?, 0, 1, ?, ?, ?)")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, safeName);
                ps.setLong(3, newBalanceCents);
                ps.setInt(4, isPlayerIfCreated ? 1 : 0);
                ps.setLong(5, now);
                ps.setLong(6, now);
                ps.executeUpdate();
            }
            return safeName;
        }
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE players SET balance_cents = ?, updated_at = ? WHERE uuid = ?")) {
            ps.setLong(1, newBalanceCents);
            ps.setLong(2, now);
            ps.setString(3, uuid.toString());
            ps.executeUpdate();
        }
        return existing.name();
    }

    private Connection requireConn() {
        Connection c = this.connection;
        if (c == null) {
            throw new DatabaseException("SQLite database is not connected.");
        }
        return c;
    }

    @FunctionalInterface
    private interface SqlConnWork<T> {
        T run(Connection c) throws SQLException;
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run() throws SQLException;
    }

    private <T> T withConn(String errorMessage, SqlConnWork<T> work) {
        lock.lock();
        try {
            return work.run(requireConn());
        } catch (SQLException e) {
            throw new DatabaseException(errorMessage, e);
        } finally {
            lock.unlock();
        }
    }

    private <T> T withTx(String errorMessage, SqlConnWork<T> work) {
        lock.lock();
        try {
            Connection c = requireConn();
            return inTransaction(c, () -> work.run(c));
        } catch (DatabaseException e) {
            throw e;
        } catch (SQLException e) {
            throw new DatabaseException(errorMessage, e);
        } finally {
            lock.unlock();
        }
    }

    private <T> T inTransaction(Connection c, SqlWork<T> work) throws SQLException {
        boolean prevAutoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        boolean transactionClosed = false;
        boolean committing = false;
        try {
            T result = work.run();
            committing = true;
            c.commit();
            transactionClosed = true;
            return result;
        } catch (Throwable e) {
            try {
                c.rollback();
                transactionClosed = true;
            } catch (SQLException rollbackEx) {
                logger.severe("SQLite rollback failed; closing connection to prevent partial commit: " + rollbackEx.getMessage());
                closeAndClearConnection(c);
            }
            if (committing && e instanceof SQLException sqle) {
                throw new DatabaseException("SQLite commit failed with uncertain outcome", sqle, true);
            }
            if (e instanceof SQLException sqle) {
                throw sqle;
            }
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
                    logger.severe("SQLite setAutoCommit restore failed; closing connection: " + autoCommitEx.getMessage());
                    closeAndClearConnection(c);
                }
            }
        }
    }

    private void closeAndClearConnection(Connection c) {
        try {
            c.close();
        } catch (SQLException ignored) {
        }
        if (this.connection == c) {
            this.connection = null;
        }
    }
}
