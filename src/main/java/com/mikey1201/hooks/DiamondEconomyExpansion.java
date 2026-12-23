package com.mikey1201.hooks;

import java.util.Locale;
import java.util.concurrent.Executor;

import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.java.JavaPlugin;

import com.mikey1201.config.EconomyConfig;
import com.mikey1201.managers.DatabaseException;
import com.mikey1201.services.EconomyService;
import com.mikey1201.storage.StorageProvider.BalanceEntry;
import com.mikey1201.storage.StorageProvider.BaltopPage;
import com.mikey1201.utils.MoneyMath;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;

/**
 * Built-in PlaceholderAPI expansion ({@code %diamondeconomy_*%}).
 *
 * When constructed with an async refresh {@link Executor} (all live server runs),
 * reads are strictly memory-backed and trigger deduplicated background refreshes
 * on miss/expiry so high-frequency scoreboards/TAB/holograms never stall the
 * server thread on SQLite or MySQL.
 */
public class DiamondEconomyExpansion extends PlaceholderExpansion {

    private final JavaPlugin plugin;
    private final EconomyService economyService;
    private final Executor asyncRefreshExecutor;

    /**
     * Synchronous constructor (primarily for direct unit tests).
     */
    public DiamondEconomyExpansion(JavaPlugin plugin, EconomyService economyService) {
        this(plugin, economyService, null);
    }

    public DiamondEconomyExpansion(JavaPlugin plugin, EconomyService economyService, Executor asyncRefreshExecutor) {
        this.plugin = plugin;
        this.economyService = economyService;
        this.asyncRefreshExecutor = asyncRefreshExecutor;
    }

    @Override
    public String getIdentifier() {
        return "diamondeconomy";
    }

    @Override
    public String getAuthor() {
        return "mikey1201";
    }

    @Override
    @SuppressWarnings("deprecation")
    public String getVersion() {
        return plugin.getDescription().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        if (params == null || params.isEmpty()) {
            return "";
        }
        String key = params.toLowerCase(Locale.ROOT);
        EconomyConfig cfg = economyService.config();

        try {
            return switch (key) {
                case "currency_symbol", "symbol" -> cfg.currencySymbol();
                case "balance" -> player == null ? "0.00"
                        : MoneyMath.format(economyService.getBalanceCentsForPlaceholder(player.getUniqueId(), asyncRefreshExecutor));
                case "balance_formatted" -> player == null ? "0.00"
                        : MoneyMath.formatCommas(economyService.getBalanceCentsForPlaceholder(player.getUniqueId(), asyncRefreshExecutor));
                case "balance_short" -> player == null ? "0.00"
                        : MoneyMath.formatShort(economyService.getBalanceCentsForPlaceholder(player.getUniqueId(), asyncRefreshExecutor));
                case "rank" -> {
                    if (player == null) {
                        yield "-";
                    }
                    int rank = economyService.getPlayerRank(player.getUniqueId(), cfg, asyncRefreshExecutor);
                    yield rank > 0 ? String.valueOf(rank) : "-";
                }
                case "total_supply" -> {
                    BaltopPage top = economyService.getTopBalancesForPlaceholders(cfg, asyncRefreshExecutor);
                    yield MoneyMath.formatCommas(top.totalCirculationCents());
                }
                case "total_supply_short" -> {
                    BaltopPage top = economyService.getTopBalancesForPlaceholders(cfg, asyncRefreshExecutor);
                    yield MoneyMath.formatShort(top.totalCirculationCents());
                }
                default -> resolveDynamicPlaceholder(key, cfg);
            };
        } catch (DatabaseException e) {
            return "";
        }
    }

    private String resolveDynamicPlaceholder(String key, EconomyConfig cfg) {
        if (key.startsWith("baltop_name_")) {
            return resolveBaltopEntry(key.substring("baltop_name_".length()), cfg, BaltopField.NAME);
        }
        if (key.startsWith("baltop_balance_formatted_")) {
            return resolveBaltopEntry(key.substring("baltop_balance_formatted_".length()), cfg, BaltopField.BALANCE_FORMATTED);
        }
        if (key.startsWith("baltop_balance_short_")) {
            return resolveBaltopEntry(key.substring("baltop_balance_short_".length()), cfg, BaltopField.BALANCE_SHORT);
        }
        if (key.startsWith("baltop_balance_")) {
            return resolveBaltopEntry(key.substring("baltop_balance_".length()), cfg, BaltopField.BALANCE_RAW);
        }
        return null;
    }

    private enum BaltopField {
        NAME,
        BALANCE_RAW,
        BALANCE_FORMATTED,
        BALANCE_SHORT
    }

    private String resolveBaltopEntry(String rankStr, EconomyConfig cfg, BaltopField field) {
        int rank;
        try {
            rank = Integer.parseInt(rankStr);
        } catch (NumberFormatException e) {
            return "";
        }
        if (rank < 1 || rank > 100) {
            return "";
        }
        BaltopPage top = economyService.getTopBalancesForPlaceholders(cfg, asyncRefreshExecutor);
        if (rank > top.entries().size()) {
            return "";
        }
        BalanceEntry entry = top.entries().get(rank - 1);
        return switch (field) {
            case NAME -> entry.name() != null ? entry.name() : "Unknown";
            case BALANCE_RAW -> MoneyMath.format(entry.balanceCents());
            case BALANCE_FORMATTED -> MoneyMath.formatCommas(entry.balanceCents());
            case BALANCE_SHORT -> MoneyMath.formatShort(entry.balanceCents());
        };
    }
}
