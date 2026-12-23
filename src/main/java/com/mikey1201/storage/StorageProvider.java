package com.mikey1201.storage;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Storage abstraction implemented by both SQLite (default) and MySQL/MariaDB.
 *
 * All monetary amounts are exact integer cents (1 currency unit = 100 cents).
 * Every write operation is atomic and throws {@link com.mikey1201.managers.DatabaseException}
 * on failure rather than silently swallowing errors.
 */
public interface StorageProvider {

    /**
     * Maximum supported account identifier length (matches MySQL VARCHAR(64)).
     * Financial identifiers exceeding this length are rejected rather than silently truncated.
     */
    int MAX_ACCOUNT_NAME_LENGTH = 64;

    enum FailureReason {
        NONE,
        INSUFFICIENT_FUNDS,
        BALANCE_OVERFLOW,
        ACCOUNT_NOT_FOUND,
        PAYMENTS_DISABLED,
        INVALID_AMOUNT,
        SELF_TRANSFER,
        MAINTENANCE_MODE
    }

    record AccountRecord(
            UUID uuid,
            String name,
            long balanceCents,
            boolean hidden,
            boolean payEnabled,
            boolean isPlayer,
            long nameUpdatedAtMs,
            long updatedAtMs
    ) {
        public AccountRecord(
                UUID uuid,
                String name,
                long balanceCents,
                boolean hidden,
                boolean payEnabled,
                boolean isPlayer
        ) {
            this(uuid, name, balanceCents, hidden, payEnabled, isPlayer, 0L, 0L);
        }
    }

    record BalanceEntry(UUID uuid, String name, long balanceCents) {
    }

    record BaltopPage(
            List<BalanceEntry> entries,
            int page,
            int totalPages,
            int totalAccounts,
            long totalCirculationCents
    ) {
    }

    record AuditSpec(
            String action,
            UUID actorUuid,
            String actorName,
            String note
    ) {
    }

    record MutationResult(
            boolean success,
            long balanceBeforeCents,
            long balanceAfterCents,
            FailureReason failureCode,
            String failureReason
    ) {
        public static MutationResult ok(long before, long after) {
            return new MutationResult(true, before, after, FailureReason.NONE, null);
        }

        public static MutationResult fail(FailureReason code, String reason, long currentBalance) {
            return new MutationResult(false, currentBalance, currentBalance, code, reason);
        }
    }

    record TransferResult(
            boolean success,
            long senderBalanceAfterCents,
            long receiverBalanceAfterCents,
            FailureReason failureCode,
            String failureReason
    ) {
        public static TransferResult ok(long senderAfter, long receiverAfter) {
            return new TransferResult(true, senderAfter, receiverAfter, FailureReason.NONE, null);
        }

        public static TransferResult fail(FailureReason code, String reason) {
            return new TransferResult(false, 0L, 0L, code, reason);
        }
    }

    record AuditEntry(
            long id,
            long timestampMs,
            String action,
            UUID actorUuid,
            String actorName,
            UUID targetUuid,
            String targetName,
            long amountCents,
            long balanceBeforeCents,
            long balanceAfterCents,
            String note
    ) {
    }

    record AuditPage(
            List<AuditEntry> entries,
            int page,
            int totalPages,
            int totalEntries
    ) {
    }

    record PendingNotification(
            long id,
            UUID recipientUuid,
            String senderName,
            long amountCents,
            long createdAtMs
    ) {
    }

    record MigrationSnapshot(
            List<AccountRecord> accounts,
            List<PendingNotification> pendingNotifications,
            List<AuditEntry> auditEntries
    ) {
    }

    record MigrationConflict(
            UUID uuid,
            String sourceName,
            long sourceBalanceCents,
            long targetBalanceCents
    ) {
    }

    record MigrationReport(
            int accountsImported,
            int accountsIdenticalSkipped,
            int accountsConflicted,
            List<MigrationConflict> conflicts,
            int pendingImported,
            boolean pendingSkippedNonEmpty,
            int auditImported,
            boolean auditSkippedNonEmpty,
            long sourceTotalCents,
            long importedTotalCents,
            boolean dryRun
    ) {
    }

    void connect() throws SQLException;

    void initialize() throws SQLException;

    void disconnect();

    boolean isConnected();

    String backendName();

    boolean hasAccount(UUID uuid);

    /**
     * Creates the account with 0 balance if absent.
     *
     * @return true if a new account was inserted, false if it already existed
     */
    boolean createAccountIfAbsent(UUID uuid, String name, boolean isPlayer);

    /**
     * Upserts ONLY the player's last_known_name, name_updated_at, and is_player = true.
     * Never modifies balance_cents, hidden, or pay_enabled.
     *
     * @return true if the stored username changed (or a new player row was inserted)
     */
    boolean syncPlayerNameOnJoin(UUID uuid, String name);

    long getBalanceCents(UUID uuid);

    Optional<AccountRecord> getAccount(UUID uuid);

    /**
     * Case-insensitive exact name lookup (never prefix matching), preferring
     * the most recent verified owner of the name.
     */
    Optional<AccountRecord> findAccountByName(String exactName);

    /**
     * Atomically credits {@code amountCents} (creating the account if absent)
     * and writes an audit record in the same transaction when {@code audit} is non-null.
     */
    MutationResult depositCents(
            UUID uuid,
            String nameIfCreated,
            boolean isPlayerIfCreated,
            long amountCents,
            AuditSpec audit
    );

    /**
     * Atomically verifies {@code balance_cents >= amountCents}, debits, and writes
     * an audit record in the same transaction when {@code audit} is non-null.
     */
    MutationResult tryWithdrawCents(UUID uuid, long amountCents, AuditSpec audit);

    /**
     * Atomically sets balance to {@code newBalanceCents} (creating the account if absent)
     * and writes an audit record in the same transaction when {@code audit} is non-null.
     */
    MutationResult setBalanceCents(
            UUID uuid,
            String nameIfCreated,
            boolean isPlayerIfCreated,
            long newBalanceCents,
            AuditSpec audit
    );

    /**
     * Executes a single atomic database transaction debiting {@code fromUuid} by
     * {@code amountCents} and crediting {@code toUuid} by {@code amountCents},
     * optionally enforcing recipient {@code pay_enabled} atomically inside the
     * transaction, queuing an offline notification, and writing an audit log row.
     */
    TransferResult transferCents(
            UUID fromUuid,
            String fromName,
            UUID toUuid,
            String toName,
            boolean toIsPlayer,
            long amountCents,
            boolean enforcePayEnabled,
            boolean queueOfflineNotification,
            AuditSpec audit
    );

    boolean toggleHidden(UUID uuid, String nameIfCreated);

    boolean isHidden(UUID uuid);

    boolean togglePayEnabled(UUID uuid, String nameIfCreated);

    /**
     * Atomically sets {@code pay_enabled} to an explicit boolean state
     * (creating the account if absent). Safe across multi-server MySQL networks.
     */
    boolean setPayEnabled(UUID uuid, String nameIfCreated, boolean enabled);

    boolean isPayEnabled(UUID uuid);

    BaltopPage getTopBalances(int page, int pageSize, boolean excludeNonPlayer, boolean excludeZero);

    /**
     * Returns 1-based leaderboard rank, or -1 if hidden, excluded, or not found.
     */
    int getPlayerRank(UUID uuid, boolean excludeNonPlayer, boolean excludeZero);

    /**
     * Atomically claims and removes all undelivered offline payment notifications
     * for {@code recipientUuid}.
     */
    List<PendingNotification> claimPendingNotifications(UUID recipientUuid);

    /**
     * Re-queues previously claimed notifications if the recipient disconnected
     * before chat delivery completed, preventing silent notification loss.
     */
    void requeuePendingNotifications(List<PendingNotification> notifications);

    /**
     * Returns paginated audit entries ordered newest-first (id DESC).
     */
    AuditPage getAuditLogs(UUID targetFilterOrNull, int page, int pageSize);

    /**
     * Deletes up to {@code batchSize} audit rows older than {@code olderThanEpochMs}.
     */
    int pruneAuditLogs(long olderThanEpochMs, int batchSize);
}
