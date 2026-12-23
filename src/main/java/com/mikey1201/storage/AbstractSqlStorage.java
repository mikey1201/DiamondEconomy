package com.mikey1201.storage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

import com.mikey1201.utils.MoneyMath;

/**
 * Shared SQL/JDBC query, mapping, and validation logic for both
 * {@link SqliteStorage} and {@link MysqlStorage}.
 *
 * Centralizing common operations eliminates schema/query drift between backends
 * while letting each subclass own its connection strategy, DDL dialect, locking,
 * and transaction retry semantics.
 */
abstract class AbstractSqlStorage implements StorageProvider {

    protected static final int SCHEMA_VERSION = 2;
    protected static final int MAX_NAME_LEN = MAX_ACCOUNT_NAME_LENGTH;
    protected static final int MAX_ACTION_LEN = 32;
    protected static final int MAX_NOTE_LEN = 128;

    protected final Logger logger;
    protected final String playersTable;
    protected final String auditTable;
    protected final String pendingTable;
    protected final String metaTable;

    protected AbstractSqlStorage(
            Logger logger,
            String playersTable,
            String auditTable,
            String pendingTable,
            String metaTable
    ) {
        this.logger = logger;
        this.playersTable = playersTable;
        this.auditTable = auditTable;
        this.pendingTable = pendingTable;
        this.metaTable = metaTable;
    }

    protected static String safeAccountName(String name) {
        if (name == null || name.isBlank()) {
            return "Unknown";
        }
        return truncateUtf16Safe(name, MAX_NAME_LEN);
    }

    /**
     * Truncates non-identifier display/note strings safely without ever splitting a
     * UTF-16 surrogate pair (avoiding MySQL/MariaDB strict-mode error 1366 on 4-byte emoji).
     */
    protected static String truncateUtf16Safe(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        int end = maxLen;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end);
    }

    protected static TransferResult validateTransferArgs(UUID fromUuid, UUID toUuid, long amountCents) {
        if (fromUuid == null || toUuid == null) {
            return TransferResult.fail(FailureReason.ACCOUNT_NOT_FOUND, "Account cannot be null.");
        }
        if (fromUuid.equals(toUuid)) {
            return TransferResult.fail(FailureReason.SELF_TRANSFER, "Cannot transfer to self.");
        }
        if (amountCents <= 0L) {
            return TransferResult.fail(FailureReason.INVALID_AMOUNT, "Transfer amount must be positive.");
        }
        return null;
    }

    protected boolean hasAccountOnConnection(Connection c, UUID uuid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM " + playersTable + " WHERE uuid = ?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    protected long getBalanceCentsOnConnection(Connection c, UUID uuid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT balance_cents FROM " + playersTable + " WHERE uuid = ?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("balance_cents") : 0L;
            }
        }
    }

    protected Optional<AccountRecord> getAccountOnConnection(Connection c, UUID uuid) throws SQLException {
        AccountRecord rec = selectAccountOnConnection(c, uuid, false);
        return Optional.ofNullable(rec);
    }

    protected AccountRecord selectAccountOnConnection(Connection c, UUID uuid, boolean forUpdate) throws SQLException {
        String sql = "SELECT uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, "
                + "name_updated_at, updated_at FROM " + playersTable + " WHERE uuid = ?"
                + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapAccount(rs) : null;
            }
        }
    }

    protected boolean isHiddenOnConnection(Connection c, UUID uuid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT hidden FROM " + playersTable + " WHERE uuid = ?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt("hidden") != 0;
            }
        }
    }

    protected boolean isPayEnabledOnConnection(Connection c, UUID uuid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pay_enabled FROM " + playersTable + " WHERE uuid = ?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return !rs.next() || rs.getInt("pay_enabled") != 0;
            }
        }
    }

    protected int getPlayerRankOnConnection(
            Connection c,
            UUID uuid,
            boolean excludeNonPlayer,
            boolean excludeZero
    ) throws SQLException {
        AccountRecord row = selectAccountOnConnection(c, uuid, false);
        if (row == null || row.hidden()) {
            return -1;
        }
        if (excludeNonPlayer && !row.isPlayer()) {
            return -1;
        }
        if (excludeZero && row.balanceCents() <= 0L) {
            return -1;
        }
        String where = buildBaltopWhere(excludeNonPlayer, excludeZero);
        String sql = "SELECT COUNT(*) FROM " + playersTable + " WHERE " + where
                + " AND (balance_cents > ? OR (balance_cents = ? AND uuid < ?))";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, row.balanceCents());
            ps.setLong(2, row.balanceCents());
            ps.setString(3, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) + 1 : -1;
            }
        }
    }

    protected List<BalanceEntry> queryBaltopEntriesOnConnection(
            Connection c,
            String where,
            int pageSize,
            long offset
    ) throws SQLException {
        List<BalanceEntry> entries = new ArrayList<>(pageSize);
        String pageSql = "SELECT uuid, last_known_name, balance_cents FROM " + playersTable
                + " WHERE " + where + " ORDER BY balance_cents DESC, uuid ASC LIMIT ? OFFSET ?";
        try (PreparedStatement ps = c.prepareStatement(pageSql)) {
            ps.setInt(1, pageSize);
            ps.setLong(2, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(new BalanceEntry(
                            UUID.fromString(rs.getString("uuid")),
                            rs.getString("last_known_name"),
                            rs.getLong("balance_cents")
                    ));
                }
            }
        }
        return List.copyOf(entries);
    }

    /**
     * Atomically selects and deletes the exact claimed pending notification IDs
     * for {@code recipientUuid}, ordered chronologically by {@code created_at ASC, id ASC}.
     */
    protected List<PendingNotification> claimPendingNotificationsOnConnection(
            Connection c,
            UUID recipientUuid,
            boolean useForUpdate
    ) throws SQLException {
        List<PendingNotification> list = new ArrayList<>();
        String sel = "SELECT id, recipient_uuid, sender_name, amount_cents, created_at FROM " + pendingTable
                + " WHERE recipient_uuid = ? ORDER BY created_at ASC, id ASC" + (useForUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement ps = c.prepareStatement(sel)) {
            ps.setString(1, recipientUuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(new PendingNotification(
                            rs.getLong("id"),
                            UUID.fromString(rs.getString("recipient_uuid")),
                            rs.getString("sender_name"),
                            rs.getLong("amount_cents"),
                            rs.getLong("created_at")
                    ));
                }
            }
        }
        if (!list.isEmpty()) {
            final int chunkSize = 200;
            for (int start = 0; start < list.size(); start += chunkSize) {
                int end = Math.min(list.size(), start + chunkSize);
                StringBuilder placeholders = new StringBuilder();
                for (int i = start; i < end; i++) {
                    if (i > start) placeholders.append(',');
                    placeholders.append('?');
                }
                String delSql = "DELETE FROM " + pendingTable + " WHERE id IN (" + placeholders + ")";
                try (PreparedStatement del = c.prepareStatement(delSql)) {
                    for (int i = start; i < end; i++) {
                        del.setLong(i - start + 1, list.get(i).id());
                    }
                    del.executeUpdate();
                }
            }
        }
        return List.copyOf(list);
    }

    protected void requeuePendingNotificationsOnConnection(
            Connection c,
            List<PendingNotification> notifications
    ) throws SQLException {
        if (notifications == null || notifications.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO " + pendingTable
                + "(recipient_uuid, sender_name, amount_cents, created_at) VALUES (?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (PendingNotification n : notifications) {
                ps.setString(1, n.recipientUuid().toString());
                ps.setString(2, safeAccountName(n.senderName()));
                ps.setLong(3, n.amountCents());
                ps.setLong(4, n.createdAtMs());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    protected AuditPage getAuditLogsOnConnection(
            Connection c,
            UUID targetFilterOrNull,
            int page,
            int pageSize
    ) throws SQLException {
        int safePageSize = Math.max(1, Math.min(50, pageSize));
        int safePage = Math.max(1, page);

        int total;
        String countSql = targetFilterOrNull != null
                ? "SELECT COUNT(*) FROM " + auditTable + " WHERE target_uuid = ? OR actor_uuid = ?"
                : "SELECT COUNT(*) FROM " + auditTable;
        try (PreparedStatement ps = c.prepareStatement(countSql)) {
            if (targetFilterOrNull != null) {
                ps.setString(1, targetFilterOrNull.toString());
                ps.setString(2, targetFilterOrNull.toString());
            }
            try (ResultSet rs = ps.executeQuery()) {
                total = rs.next() ? rs.getInt(1) : 0;
            }
        }
        if (total == 0) {
            return new AuditPage(List.of(), 1, 1, 0);
        }
        int totalPages = Math.max(1, (int) Math.ceil((double) total / safePageSize));
        if (safePage > totalPages) {
            return new AuditPage(List.of(), safePage, totalPages, total);
        }
        long offset = (long) (safePage - 1) * safePageSize;
        String querySql = targetFilterOrNull != null
                ? "SELECT id, timestamp, action, actor_uuid, actor_name, target_uuid, target_name, "
                        + "amount_cents, balance_before_cents, balance_after_cents, note FROM " + auditTable
                        + " WHERE target_uuid = ? OR actor_uuid = ? ORDER BY id DESC LIMIT ? OFFSET ?"
                : "SELECT id, timestamp, action, actor_uuid, actor_name, target_uuid, target_name, "
                        + "amount_cents, balance_before_cents, balance_after_cents, note FROM " + auditTable
                        + " ORDER BY id DESC LIMIT ? OFFSET ?";
        List<AuditEntry> entries = new ArrayList<>(safePageSize);
        try (PreparedStatement ps = c.prepareStatement(querySql)) {
            int idx = 1;
            if (targetFilterOrNull != null) {
                ps.setString(idx++, targetFilterOrNull.toString());
                ps.setString(idx++, targetFilterOrNull.toString());
            }
            ps.setInt(idx++, safePageSize);
            ps.setLong(idx, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(mapAuditEntry(rs));
                }
            }
        }
        return new AuditPage(List.copyOf(entries), safePage, totalPages, total);
    }

    protected void insertAudit(
            Connection c,
            long now,
            AuditSpec audit,
            UUID targetUuid,
            String targetName,
            long amountCents,
            long beforeCents,
            long afterCents
    ) throws SQLException {
        String sql = "INSERT INTO " + auditTable
                + "(timestamp, action, actor_uuid, actor_name, target_uuid, target_name, "
                + "amount_cents, balance_before_cents, balance_after_cents, note) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, now);
            ps.setString(2, truncateUtf16Safe(audit.action(), MAX_ACTION_LEN));
            ps.setString(3, audit.actorUuid() != null ? audit.actorUuid().toString() : null);
            ps.setString(4, truncateUtf16Safe(audit.actorName(), MAX_NAME_LEN));
            ps.setString(5, targetUuid.toString());
            ps.setString(6, safeAccountName(targetName));
            ps.setLong(7, amountCents);
            ps.setLong(8, beforeCents);
            ps.setLong(9, afterCents);
            ps.setString(10, truncateUtf16Safe(audit.note(), MAX_NOTE_LEN));
            ps.executeUpdate();
        }
    }

    protected void insertPendingNotification(
            Connection c,
            UUID recipientUuid,
            String senderName,
            long amountCents,
            long now
    ) throws SQLException {
        String sql = "INSERT INTO " + pendingTable
                + "(recipient_uuid, sender_name, amount_cents, created_at) VALUES (?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, recipientUuid.toString());
            ps.setString(2, safeAccountName(senderName));
            ps.setLong(3, amountCents);
            ps.setLong(4, now);
            ps.executeUpdate();
        }
    }

    protected MigrationSnapshot exportSnapshotOnConnection(Connection c) throws SQLException {
        List<AccountRecord> accounts = new ArrayList<>();
        // ORDER BY uuid ASC aligns lock ordering with MySQL transferCents during import
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT uuid, last_known_name, balance_cents, hidden, pay_enabled, is_player, "
                        + "name_updated_at, updated_at FROM " + playersTable + " ORDER BY uuid ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                accounts.add(mapAccount(rs));
            }
        }

        List<PendingNotification> pending = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, recipient_uuid, sender_name, amount_cents, created_at FROM " + pendingTable + " ORDER BY id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                pending.add(new PendingNotification(
                        rs.getLong("id"),
                        UUID.fromString(rs.getString("recipient_uuid")),
                        rs.getString("sender_name"),
                        rs.getLong("amount_cents"),
                        rs.getLong("created_at")
                ));
            }
        }

        List<AuditEntry> audits = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, timestamp, action, actor_uuid, actor_name, target_uuid, target_name, "
                        + "amount_cents, balance_before_cents, balance_after_cents, note FROM " + auditTable + " ORDER BY id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                audits.add(mapAuditEntry(rs));
            }
        }
        return new MigrationSnapshot(List.copyOf(accounts), List.copyOf(pending), List.copyOf(audits));
    }

    protected AccountRecord mapAccount(ResultSet rs) throws SQLException {
        return new AccountRecord(
                UUID.fromString(rs.getString("uuid")),
                rs.getString("last_known_name"),
                rs.getLong("balance_cents"),
                rs.getInt("hidden") != 0,
                rs.getInt("pay_enabled") != 0,
                rs.getInt("is_player") != 0,
                rs.getLong("name_updated_at"),
                rs.getLong("updated_at")
        );
    }

    protected AuditEntry mapAuditEntry(ResultSet rs) throws SQLException {
        String actorUuidStr = rs.getString("actor_uuid");
        UUID actorUuid = (actorUuidStr != null && !actorUuidStr.isEmpty()) ? UUID.fromString(actorUuidStr) : null;
        return new AuditEntry(
                rs.getLong("id"),
                rs.getLong("timestamp"),
                rs.getString("action"),
                actorUuid,
                rs.getString("actor_name"),
                UUID.fromString(rs.getString("target_uuid")),
                rs.getString("target_name"),
                rs.getLong("amount_cents"),
                rs.getLong("balance_before_cents"),
                rs.getLong("balance_after_cents"),
                rs.getString("note")
        );
    }

    protected static String buildBaltopWhere(boolean excludeNonPlayer, boolean excludeZero) {
        StringBuilder sb = new StringBuilder("hidden = 0");
        if (excludeNonPlayer) {
            sb.append(" AND is_player = 1");
        }
        if (excludeZero) {
            sb.append(" AND balance_cents > 0");
        }
        return sb.toString();
    }

    protected static long parseSafeSumCents(BigDecimal sum) {
        if (sum == null) {
            return 0L;
        }
        BigDecimal rounded = sum.setScale(0, RoundingMode.HALF_UP);
        if (rounded.compareTo(BigDecimal.valueOf(MoneyMath.MAX_BALANCE_CENTS)) > 0) {
            return MoneyMath.MAX_BALANCE_CENTS;
        }
        if (rounded.compareTo(BigDecimal.ZERO) < 0) {
            return 0L;
        }
        return rounded.longValueExact();
    }

    protected static long parseSafeSumCents(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return parseSafeSumCents(new BigDecimal(raw));
        } catch (NumberFormatException | ArithmeticException e) {
            return MoneyMath.MAX_BALANCE_CENTS;
        }
    }
}
