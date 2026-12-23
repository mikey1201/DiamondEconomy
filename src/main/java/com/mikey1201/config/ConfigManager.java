package com.mikey1201.config;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import org.bukkit.Material;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import com.mikey1201.config.EconomyConfig.AuditLogSettings;
import com.mikey1201.config.EconomyConfig.BaltopSettings;
import com.mikey1201.config.EconomyConfig.CustomItemProtection;
import com.mikey1201.config.EconomyConfig.MysqlSettings;
import com.mikey1201.config.EconomyConfig.PaySettings;
import com.mikey1201.config.EconomyConfig.StorageSettings;
import com.mikey1201.config.EconomyConfig.StorageType;
import com.mikey1201.utils.MoneyMath;

/**
 * Loads, strictly validates, and atomically swaps {@link EconomyConfig} snapshots.
 *
 * Financially significant settings ({@code currency-item}, {@code storage.type},
 * MySQL connection identifiers/prefix, {@code pay.min-amount}/{@code pay.max-amount})
 * fail closed on invalid values instead of silently falling back to a different
 * currency or database backend. Reads {@code config.yml} once per reload (no TOCTOU
 * double-read) and supports two-phase {@link #prepareReload()} + {@link #commit(EconomyConfig)}
 * so {@code /de reload} is atomic across both {@code config.yml} and {@code messages.yml}.
 */
public class ConfigManager {

    private static final Set<String> VALID_SSL_MODES = Set.of("disable", "trust", "verify-ca", "verify-full");

    public record PreparedReload(
            boolean success,
            EconomyConfig config,
            boolean storageChanged,
            String errorMessage
    ) {
    }

    public record ReloadResult(boolean success, boolean storageChanged, String errorMessage) {
    }

    private final JavaPlugin plugin;
    private final Logger logger;
    private final AtomicReference<EconomyConfig> current = new AtomicReference<>();
    private final String initialLoadError;

    public ConfigManager(JavaPlugin plugin) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        String error = null;
        try {
            FileConfiguration loaded = loadSingleRead(configFile, true);
            EconomyConfig parsed = parseStrict(loaded);
            this.current.set(parsed);
        } catch (ConfigValidationException e) {
            error = e.getMessage();
            logger.severe("Invalid config.yml on startup: " + error);
        }
        this.initialLoadError = error;
    }

    public boolean isInitialLoadValid() {
        return initialLoadError == null && current.get() != null;
    }

    public String initialLoadError() {
        return initialLoadError;
    }

    public EconomyConfig current() {
        return current.get();
    }

    /**
     * Phase 1 of atomic reload: reads and validates {@code config.yml} from disk
     * in a single read WITHOUT publishing it yet.
     */
    public PreparedReload prepareReload() {
        EconomyConfig previous = current.get();
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        if (!configFile.exists()) {
            String msg = "config.yml does not exist on disk.";
            logger.severe("Failed to reload config.yml (" + msg + "); keeping previous configuration.");
            return new PreparedReload(false, null, false, msg);
        }
        try {
            FileConfiguration loaded = loadSingleRead(configFile, false);
            EconomyConfig next = parseStrict(loaded);
            boolean storageChanged = previous != null && !previous.storage().sameConnectionTarget(next.storage());
            return new PreparedReload(true, next, storageChanged, null);
        } catch (ConfigValidationException e) {
            logger.severe("Invalid config.yml during reload (" + e.getMessage()
                    + "); keeping previous configuration active.");
            return new PreparedReload(false, null, false, e.getMessage());
        } catch (RuntimeException e) {
            logger.severe("Failed to reload config.yml (" + e.getMessage() + "); keeping previous configuration.");
            return new PreparedReload(false, null, false, e.getMessage());
        }
    }

    /**
     * Phase 2 of atomic reload: publishes a previously validated snapshot.
     */
    public void commit(EconomyConfig next) {
        if (next != null) {
            current.set(next);
        }
    }

    /**
     * Convenience single-step reload (prepares and commits immediately if valid).
     */
    public ReloadResult reload() {
        PreparedReload prepared = prepareReload();
        if (!prepared.success()) {
            return new ReloadResult(false, false, prepared.errorMessage());
        }
        commit(prepared.config());
        return new ReloadResult(true, prepared.storageChanged(), null);
    }

    private FileConfiguration loadSingleRead(File configFile, boolean allowFallbackToPluginConfig) {
        if (configFile.exists()) {
            YamlConfiguration yaml = new YamlConfiguration();
            try {
                yaml.load(configFile);
            } catch (IOException | InvalidConfigurationException e) {
                throw new ConfigValidationException("YAML syntax error: " + e.getMessage(), e);
            }
            try (InputStream bundled = plugin.getResource("config.yml")) {
                if (bundled != null) {
                    yaml.setDefaults(YamlConfiguration.loadConfiguration(
                            new InputStreamReader(bundled, StandardCharsets.UTF_8)));
                }
            } catch (IOException e) {
                logger.warning("Could not load bundled config.yml defaults: " + e.getMessage());
            }
            return yaml;
        }
        if (allowFallbackToPluginConfig) {
            return plugin.getConfig();
        }
        throw new ConfigValidationException("config.yml is missing.");
    }

    private EconomyConfig parseStrict(FileConfiguration cfg) {
        // Validate expected YAML section structures first (catches scalar mistakes like `storage: mysql`)
        requireSectionIfPresent(cfg, "custom-item-protection");
        requireSectionIfPresent(cfg, "pay");
        requireSectionIfPresent(cfg, "baltop");
        requireSectionIfPresent(cfg, "messages");
        requireSectionIfPresent(cfg, "cache");
        requireSectionIfPresent(cfg, "audit-log");
        requireSectionIfPresent(cfg, "storage");
        requireSectionIfPresent(cfg, "storage.mysql");

        Material currencyItem = parseCurrencyMaterialStrict(requireStringIfPresent(cfg, "currency-item", "DIAMOND"));
        String symbol = cfg.getString("currency-symbol", "⬧");
        if (symbol == null) {
            symbol = "⬧";
        }

        CustomItemProtection protection = new CustomItemProtection(
                cfg.getBoolean("custom-item-protection.enabled", true),
                cfg.getBoolean("custom-item-protection.ignore-lore", true),
                cfg.getBoolean("custom-item-protection.ignore-enchants", true),
                cfg.getBoolean("custom-item-protection.ignore-custom-model-data", true),
                cfg.getBoolean("custom-item-protection.ignore-persistent-data", true),
                cfg.getBoolean("custom-item-protection.ignore-display-name", false)
        );

        PaySettings pay = parsePaySettingsStrict(cfg);
        BaltopSettings baltop = parseBaltopSettings(cfg);

        boolean usePrefix = cfg.getBoolean("messages.use-prefix", false);
        long cacheTtlMs = parseLongStrict(cfg, "cache.balance-ttl-ms", 2000L, 0L, 60_000L);

        AuditLogSettings audit = new AuditLogSettings(
                cfg.getBoolean("audit-log.enabled", true),
                parseIntStrict(cfg, "audit-log.retention-days", 30, 0, 36_500),
                cfg.getBoolean("audit-log.log-vault-transactions", true),
                parseIntStrict(cfg, "audit-log.prune-interval-minutes", 60, 1, 10_080)
        );

        StorageSettings storage = parseStorageSettingsStrict(cfg);
        boolean checkUpdates = cfg.getBoolean("check-for-updates", true);
        boolean bstats = cfg.getBoolean("bstats-enabled", true);

        return new EconomyConfig(
                currencyItem,
                symbol,
                protection,
                pay,
                baltop,
                usePrefix,
                cacheTtlMs,
                audit,
                storage,
                checkUpdates,
                bstats
        );
    }

    private void requireSectionIfPresent(FileConfiguration cfg, String path) {
        if (cfg.isSet(path) && !cfg.isConfigurationSection(path)) {
            throw new ConfigValidationException("'" + path + "' must be a YAML section, not a scalar value.");
        }
    }

    private String requireStringIfPresent(FileConfiguration cfg, String path, String defaultValue) {
        if (!cfg.isSet(path)) {
            return defaultValue;
        }
        Object raw = cfg.get(path);
        if (!(raw instanceof String s)) {
            throw new ConfigValidationException("Invalid " + path + ": expected a string value.");
        }
        return s;
    }

    private int parseIntStrict(FileConfiguration cfg, String path, int defaultValue, int min, int max) {
        long val = parseLongStrict(cfg, path, defaultValue, min, max);
        return (int) val;
    }

    private long parseLongStrict(FileConfiguration cfg, String path, long defaultValue, long min, long max) {
        if (!cfg.isSet(path)) {
            return defaultValue;
        }
        Object raw = cfg.get(path);
        long parsed;
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            parsed = ((Number) raw).longValue();
        } else if (raw instanceof String s) {
            String trimmed = s.trim();
            try {
                parsed = Long.parseLong(trimmed);
            } catch (NumberFormatException e) {
                throw new ConfigValidationException("Invalid integer value for " + path + ": '" + s + "'.", e);
            }
        } else {
            throw new ConfigValidationException("Invalid integer value for " + path + ": '" + raw + "'.");
        }
        if (parsed < min || parsed > max) {
            throw new ConfigValidationException(
                    "Invalid " + path + ": " + parsed + " (must be between " + min + " and " + max + ").");
        }
        return parsed;
    }

    private Material parseCurrencyMaterialStrict(String name) {
        if (name == null || name.isBlank()) {
            throw new ConfigValidationException("currency-item cannot be blank.");
        }
        Material mat = Material.getMaterial(name.trim().toUpperCase(Locale.ROOT));
        if (mat == null || !mat.isItem() || mat.isAir()) {
            throw new ConfigValidationException("Invalid currency-item material: '" + name + "'.");
        }
        return mat;
    }

    private PaySettings parsePaySettingsStrict(FileConfiguration cfg) {
        boolean allowOffline = cfg.getBoolean("pay.allow-offline", true);
        long minCents = parseMoneySettingStrict(cfg, "pay.min-amount", 1L, true);
        long maxCents = parseMoneySettingStrict(cfg, "pay.max-amount", 0L, false);
        if (maxCents > 0L && maxCents < minCents) {
            throw new ConfigValidationException(
                    "pay.max-amount (" + MoneyMath.format(maxCents) + ") cannot be less than pay.min-amount ("
                            + MoneyMath.format(minCents) + ").");
        }
        int cooldownSeconds = parseIntStrict(cfg, "pay.cooldown-seconds", 0, 0, 86_400);
        return new PaySettings(allowOffline, minCents, maxCents, cooldownSeconds);
    }

    private long parseMoneySettingStrict(FileConfiguration cfg, String path, long defaultCents, boolean mustBePositive) {
        if (!cfg.isSet(path)) {
            return defaultCents;
        }
        Object rawObj = cfg.get(path);
        if (rawObj == null) {
            return defaultCents;
        }
        String rawStr = rawObj.toString().trim();
        long cents;
        try {
            cents = MoneyMath.parseToCents(rawStr);
        } catch (IllegalArgumentException e) {
            throw new ConfigValidationException("Invalid " + path + " value: '" + rawStr + "'.", e);
        }
        if (cents < 0L) {
            throw new ConfigValidationException(path + " cannot be negative: '" + rawStr + "'.");
        }
        if (mustBePositive && cents <= 0L) {
            throw new ConfigValidationException(path + " must be at least 0.01 (got '" + rawStr + "').");
        }
        // Reject sub-cent positive values like 0.004 that would silently round to 0 (unlimited)
        if (!mustBePositive && cents == 0L && isNonZeroPositiveNumeric(rawStr)) {
            throw new ConfigValidationException(
                    path + " value '" + rawStr + "' is below 0.01 and would silently disable the cap; use 0 for unlimited or >= 0.01.");
        }
        return cents;
    }

    private static boolean isNonZeroPositiveNumeric(String raw) {
        try {
            return new java.math.BigDecimal(raw).signum() > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private BaltopSettings parseBaltopSettings(FileConfiguration cfg) {
        int pageSize = Math.max(1, Math.min(50, cfg.getInt("baltop.page-size", 10)));
        int cacheSeconds = Math.max(0, Math.min(3600, cfg.getInt("baltop.cache-seconds", 15)));
        boolean showTotal = cfg.getBoolean("baltop.show-total-circulation", true);
        boolean excludeNonPlayer = cfg.getBoolean("baltop.exclude-non-player-accounts", false);
        boolean excludeZero = cfg.getBoolean("baltop.exclude-zero-balances", false);
        return new BaltopSettings(pageSize, cacheSeconds, showTotal, excludeNonPlayer, excludeZero);
    }

    private StorageSettings parseStorageSettingsStrict(FileConfiguration cfg) {
        String typeRaw = requireStringIfPresent(cfg, "storage.type", "sqlite");
        String trimmedType = typeRaw.trim().toLowerCase(Locale.ROOT);
        StorageType type;
        if (trimmedType.equals("sqlite")) {
            type = StorageType.SQLITE;
        } else if (trimmedType.equals("mysql") || trimmedType.equals("mariadb")) {
            type = StorageType.MYSQL;
        } else {
            throw new ConfigValidationException("Unknown storage.type '" + typeRaw + "' (expected 'sqlite' or 'mysql').");
        }

        String host = requireStringIfPresent(cfg, "storage.mysql.host", "localhost");
        int port = parseIntStrict(cfg, "storage.mysql.port", 3306, 1, 65535);
        String database = requireStringIfPresent(cfg, "storage.mysql.database", "diamondeconomy");
        String username = requireStringIfPresent(cfg, "storage.mysql.username", "root");
        String password = cfg.isSet("storage.mysql.password")
                ? String.valueOf(cfg.get("storage.mysql.password"))
                : "";
        String prefix = requireStringIfPresent(cfg, "storage.mysql.table-prefix", "de_");
        if (!prefix.matches("^[a-zA-Z0-9_]{0,32}$")) {
            throw new ConfigValidationException(
                    "Invalid storage.mysql.table-prefix '" + prefix + "' (must match ^[a-zA-Z0-9_]{0,32}$).");
        }
        if (type == StorageType.MYSQL) {
            if (!host.matches("^[a-zA-Z0-9._:-]{1,255}$")) {
                throw new ConfigValidationException("Invalid storage.mysql.host: '" + host + "'.");
            }
            if (!database.matches("^[a-zA-Z0-9_$-]{1,64}$")) {
                throw new ConfigValidationException("Invalid storage.mysql.database: '" + database + "'.");
            }
        }

        String sslMode = parseSslModeStrict(cfg, type == StorageType.MYSQL);
        int poolSize = parseIntStrict(cfg, "storage.mysql.pool-size", 10, 2, 50);
        long timeoutMs = parseLongStrict(cfg, "storage.mysql.connection-timeout-ms", 5000L, 1000L, 60_000L);

        MysqlSettings mysql = new MysqlSettings(
                host,
                port,
                database,
                username,
                password,
                prefix,
                sslMode,
                poolSize,
                timeoutMs
        );
        return new StorageSettings(type, mysql);
    }

    private String parseSslModeStrict(FileConfiguration cfg, boolean isMysqlActive) {
        if (cfg.isSet("storage.mysql.ssl-mode")) {
            String raw = cfg.getString("storage.mysql.ssl-mode", "disable");
            String norm = raw == null ? "disable" : raw.trim().toLowerCase(Locale.ROOT);
            if (!VALID_SSL_MODES.contains(norm)) {
                if (isMysqlActive) {
                    throw new ConfigValidationException("Invalid storage.mysql.ssl-mode '" + raw
                            + "' (expected: disable, trust, verify-ca, verify-full).");
                }
                logger.warning("Invalid storage.mysql.ssl-mode '" + raw + "'; using 'disable'.");
                return "disable";
            }
            return norm;
        }
        // Backwards-compatible fallback to boolean use-ssl
        return cfg.getBoolean("storage.mysql.use-ssl", false) ? "trust" : "disable";
    }

    private static final class ConfigValidationException extends RuntimeException {
        ConfigValidationException(String message) {
            super(message);
        }

        ConfigValidationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
