package com.mikey1201.config;

import java.util.Objects;

import org.bukkit.Material;

/**
 * Immutable configuration snapshot captured once per command/transaction so a
 * concurrent /de reload can never split a transaction across two configs.
 */
public record EconomyConfig(
        Material currencyItem,
        String currencySymbol,
        CustomItemProtection customItemProtection,
        PaySettings pay,
        BaltopSettings baltop,
        boolean messagesUsePrefix,
        long balanceCacheTtlMs,
        AuditLogSettings auditLog,
        StorageSettings storage,
        boolean checkForUpdates,
        boolean bstatsEnabled
) {
    public record CustomItemProtection(
            boolean enabled,
            boolean ignoreLore,
            boolean ignoreEnchants,
            boolean ignoreCustomModelData,
            boolean ignorePersistentData,
            boolean ignoreDisplayName
    ) {
    }

    public record PaySettings(
            boolean allowOffline,
            long minAmountCents,
            long maxAmountCents,
            int cooldownSeconds
    ) {
    }

    public record BaltopSettings(
            int pageSize,
            int cacheSeconds,
            boolean showTotalCirculation,
            boolean excludeNonPlayerAccounts,
            boolean excludeZeroBalances
    ) {
    }

    public record AuditLogSettings(
            boolean enabled,
            int retentionDays,
            boolean logVaultTransactions,
            int pruneIntervalMinutes
    ) {
    }

    public enum StorageType {
        SQLITE,
        MYSQL
    }

    public record MysqlSettings(
            String host,
            int port,
            String database,
            String username,
            String password,
            String tablePrefix,
            String sslMode,
            int poolSize,
            long connectionTimeoutMs
    ) {
        /** Backwards-compatible constructor taking boolean useSsl (maps true -> "trust", false -> "disable"). */
        public MysqlSettings(
                String host,
                int port,
                String database,
                String username,
                String password,
                String tablePrefix,
                boolean useSsl,
                int poolSize,
                long connectionTimeoutMs
        ) {
            this(host, port, database, username, password, tablePrefix,
                    useSsl ? "trust" : "disable", poolSize, connectionTimeoutMs);
        }

        public boolean useSsl() {
            return sslMode != null && !"disable".equalsIgnoreCase(sslMode);
        }
    }

    public record StorageSettings(
            StorageType type,
            MysqlSettings mysql
    ) {
        public boolean sameConnectionTarget(StorageSettings other) {
            if (other == null) {
                return false;
            }
            if (this.type != other.type) {
                return false;
            }
            if (this.type == StorageType.SQLITE) {
                return true;
            }
            return Objects.equals(this.mysql, other.mysql);
        }
    }
}
