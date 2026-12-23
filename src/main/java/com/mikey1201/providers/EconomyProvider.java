package com.mikey1201.providers;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import com.mikey1201.config.ConfigManager;
import com.mikey1201.managers.DatabaseException;
import com.mikey1201.services.EconomyService;
import com.mikey1201.storage.StorageProvider;
import com.mikey1201.storage.StorageProvider.AccountRecord;
import com.mikey1201.storage.StorageProvider.AuditSpec;
import com.mikey1201.storage.StorageProvider.MutationResult;
import com.mikey1201.utils.MoneyMath;
import com.mikey1201.utils.PlayerUtils;

import net.milkbowl.vault.economy.AbstractEconomy;
import net.milkbowl.vault.economy.EconomyResponse;

/**
 * Vault {@link net.milkbowl.vault.economy.Economy} provider backed by
 * {@link EconomyService}.
 *
 * Uses exact integer-cent arithmetic, exact player-name lookup (never Bukkit
 * prefix matching), strict identifier length validation (<= 64 chars; never
 * silently truncates financial identifiers), live config currency symbol, full
 * Towny / non-player String-API support, and graceful DatabaseException containment.
 */
public class EconomyProvider extends AbstractEconomy {

    private final EconomyService service;
    private final ConfigManager configManager;

    public EconomyProvider(EconomyService service, ConfigManager configManager) {
        this.service = service;
        this.configManager = configManager;
    }

    public EconomyService service() {
        return service;
    }

    private UUID resolveExistingUuid(String playerName) {
        if (!EconomyService.isValidAccountName(playerName)) {
            return null;
        }
        Player online = Bukkit.getPlayerExact(playerName);
        if (online != null) {
            return online.getUniqueId();
        }
        Optional<AccountRecord> rec = service.findAccountByName(playerName);
        return rec.map(AccountRecord::uuid).orElse(null);
    }

    @Override
    public boolean hasAccount(String playerName) {
        if (!EconomyService.isValidAccountName(playerName)) {
            return false;
        }
        try {
            Player online = Bukkit.getPlayerExact(playerName);
            if (online != null) {
                return service.hasAccount(online.getUniqueId());
            }
            return service.findAccountByName(playerName).isPresent();
        } catch (DatabaseException e) {
            return false;
        }
    }

    @Override
    public boolean hasAccount(OfflinePlayer player) {
        if (player == null) {
            return false;
        }
        try {
            return service.hasAccount(player.getUniqueId());
        } catch (DatabaseException e) {
            return false;
        }
    }

    @Override
    public boolean hasAccount(OfflinePlayer player, String worldName) {
        return hasAccount(player);
    }

    @Override
    public boolean hasAccount(String playerName, String world) {
        return hasAccount(playerName);
    }

    @Override
    public boolean has(String playerName, double amount) {
        if (!Double.isFinite(amount) || amount < 0.0 || !EconomyService.isValidAccountName(playerName)) {
            return false;
        }
        long reqCents;
        try {
            reqCents = MoneyMath.toCents(amount);
        } catch (IllegalArgumentException e) {
            return false;
        }
        try {
            UUID uuid = resolveExistingUuid(playerName);
            if (uuid == null) {
                return false;
            }
            if (reqCents == 0L) {
                return service.hasAccount(uuid);
            }
            return service.getBalanceCents(uuid) >= reqCents;
        } catch (DatabaseException e) {
            return false;
        }
    }

    @Override
    public boolean has(OfflinePlayer player, double amount) {
        if (player == null || !Double.isFinite(amount) || amount < 0.0) {
            return false;
        }
        long reqCents;
        try {
            reqCents = MoneyMath.toCents(amount);
        } catch (IllegalArgumentException e) {
            return false;
        }
        try {
            UUID uuid = player.getUniqueId();
            if (reqCents == 0L) {
                return service.hasAccount(uuid);
            }
            return service.getBalanceCents(uuid) >= reqCents;
        } catch (DatabaseException e) {
            return false;
        }
    }

    @Override
    public boolean has(String playerName, String worldName, double amount) {
        return has(playerName, amount);
    }

    @Override
    public boolean has(OfflinePlayer player, String worldName, double amount) {
        return has(player, amount);
    }

    @Override
    public double getBalance(String playerName, String world) {
        return getBalance(playerName);
    }

    @Override
    public double getBalance(String playerName) {
        if (!EconomyService.isValidAccountName(playerName)) {
            return 0.0;
        }
        try {
            UUID uuid = resolveExistingUuid(playerName);
            if (uuid == null) {
                return 0.0;
            }
            return MoneyMath.toDollars(service.getBalanceCents(uuid));
        } catch (DatabaseException e) {
            return 0.0;
        }
    }

    @Override
    public double getBalance(OfflinePlayer player) {
        if (player == null) {
            return 0.0;
        }
        try {
            return MoneyMath.toDollars(service.getBalanceCents(player.getUniqueId()));
        } catch (DatabaseException e) {
            return 0.0;
        }
    }

    @Override
    public double getBalance(OfflinePlayer player, String world) {
        return getBalance(player);
    }

    @Override
    public EconomyResponse withdrawPlayer(OfflinePlayer player, String worldName, double amount) {
        return withdrawPlayer(player, amount);
    }

    @Override
    public EconomyResponse withdrawPlayer(String playerName, String worldName, double amount) {
        return withdrawPlayer(playerName, amount);
    }

    @Override
    public EconomyResponse withdrawPlayer(String playerName, double amount) {
        if (playerName == null || playerName.isBlank()) {
            return failure("Player does not exist.");
        }
        if (playerName.length() > StorageProvider.MAX_ACCOUNT_NAME_LENGTH) {
            return failure("Account name exceeds maximum length of " + StorageProvider.MAX_ACCOUNT_NAME_LENGTH + " characters.");
        }
        try {
            UUID uuid = resolveExistingUuid(playerName);
            if (uuid == null) {
                return failure("Account doesn't exist.");
            }
            return withdrawByUuid(uuid, amount);
        } catch (DatabaseException e) {
            return databaseErrorResponse(e);
        }
    }

    @Override
    public EconomyResponse withdrawPlayer(OfflinePlayer player, double amount) {
        if (player == null) {
            return failure("Player does not exist.");
        }
        try {
            return withdrawByUuid(player.getUniqueId(), amount);
        } catch (DatabaseException e) {
            return databaseErrorResponse(e);
        }
    }

    private EconomyResponse withdrawByUuid(UUID uuid, double amount) {
        if (!Double.isFinite(amount)) {
            return failure("Cannot withdraw a non-finite amount.");
        }
        if (amount < 0.0) {
            return failure("Cannot withdraw a negative amount.");
        }
        long amountCents;
        try {
            amountCents = MoneyMath.toCents(amount);
        } catch (IllegalArgumentException e) {
            return failure("Withdrawal amount out of supported range.");
        }
        if (amountCents == 0L) {
            if (!service.hasAccount(uuid)) {
                return failure("Account doesn't exist.");
            }
            if (amount > 0.0) {
                return failure("Withdrawal amount is below minimum precision (0.01).",
                        MoneyMath.toDollars(service.getBalanceCents(uuid)));
            }
            return new EconomyResponse(0.0, MoneyMath.toDollars(service.getBalanceCents(uuid)),
                    EconomyResponse.ResponseType.SUCCESS, null);
        }

        AuditSpec audit = new AuditSpec("VAULT_WITHDRAW", null, "Vault", null);
        MutationResult res = service.tryWithdrawCents(uuid, amountCents, audit, true);
        if (!res.success()) {
            return failure(res.failureReason() != null ? res.failureReason() : "Insufficient funds.",
                    MoneyMath.toDollars(res.balanceAfterCents()));
        }
        return new EconomyResponse(
                MoneyMath.toDollars(amountCents),
                MoneyMath.toDollars(res.balanceAfterCents()),
                EconomyResponse.ResponseType.SUCCESS,
                null
        );
    }

    @Override
    public EconomyResponse depositPlayer(OfflinePlayer player, String worldName, double amount) {
        return depositPlayer(player, amount);
    }

    @Override
    public EconomyResponse depositPlayer(String playerName, String worldName, double amount) {
        return depositPlayer(playerName, amount);
    }

    @Override
    public EconomyResponse depositPlayer(String playerName, double amount) {
        if (playerName == null || playerName.isBlank()) {
            return failure("Player does not exist.");
        }
        if (playerName.length() > StorageProvider.MAX_ACCOUNT_NAME_LENGTH) {
            return failure("Account name exceeds maximum length of " + StorageProvider.MAX_ACCOUNT_NAME_LENGTH + " characters.");
        }
        try {
            Player online = Bukkit.getPlayerExact(playerName);
            if (online != null) {
                return depositByUuid(online.getUniqueId(), online.getName(), true, amount);
            }
            Optional<AccountRecord> existing = service.findAccountByName(playerName);
            if (existing.isPresent()) {
                AccountRecord rec = existing.get();
                return depositByUuid(rec.uuid(), rec.name(), rec.isPlayer(), amount);
            }
            OfflinePlayer cached = PlayerUtils.getCachedOfflinePlayer(playerName);
            if (cached != null) {
                String realName = cached.getName() != null ? cached.getName() : playerName;
                return depositByUuid(cached.getUniqueId(), realName, true, amount);
            }
            UUID synthetic = EconomyService.nonPlayerUuid(playerName);
            return depositByUuid(synthetic, playerName, false, amount);
        } catch (DatabaseException e) {
            return databaseErrorResponse(e);
        }
    }

    @Override
    public EconomyResponse depositPlayer(OfflinePlayer player, double amount) {
        if (player == null) {
            return failure("Player does not exist.");
        }
        try {
            boolean isRealPlayer = player.isOnline() || player.hasPlayedBefore();
            return depositByUuid(player.getUniqueId(), player.getName(), isRealPlayer, amount);
        } catch (DatabaseException e) {
            return databaseErrorResponse(e);
        }
    }

    private EconomyResponse depositByUuid(UUID uuid, String nameIfCreated, boolean isPlayerIfCreated, double amount) {
        if (!Double.isFinite(amount)) {
            return failure("Cannot deposit a non-finite amount.");
        }
        if (amount < 0.0) {
            return failure("Cannot deposit a negative amount.");
        }
        long amountCents;
        try {
            amountCents = MoneyMath.toCents(amount);
        } catch (IllegalArgumentException e) {
            return failure("Deposit amount out of supported range.");
        }
        if (amount > 0.0 && amountCents == 0L) {
            return failure("Deposit amount is below minimum precision (0.01).",
                    MoneyMath.toDollars(service.getBalanceCents(uuid)));
        }

        AuditSpec audit = amountCents > 0L ? new AuditSpec("VAULT_DEPOSIT", null, "Vault", null) : null;
        MutationResult res = service.depositCents(uuid, nameIfCreated, isPlayerIfCreated, amountCents, audit, true);
        if (!res.success()) {
            return failure(res.failureReason() != null ? res.failureReason() : "Deposit failed.",
                    MoneyMath.toDollars(res.balanceAfterCents()));
        }
        return new EconomyResponse(
                MoneyMath.toDollars(amountCents),
                MoneyMath.toDollars(res.balanceAfterCents()),
                EconomyResponse.ResponseType.SUCCESS,
                null
        );
    }

    @Override
    public boolean createPlayerAccount(String playerName, String worldName) {
        return createPlayerAccount(playerName);
    }

    @Override
    public boolean createPlayerAccount(String playerName) {
        if (!EconomyService.isValidAccountName(playerName)) {
            return false;
        }
        try {
            Player online = Bukkit.getPlayerExact(playerName);
            if (online != null) {
                return service.createAccountIfAbsent(online.getUniqueId(), online.getName(), true);
            }
            OfflinePlayer cached = PlayerUtils.getCachedOfflinePlayer(playerName);
            if (cached != null) {
                String realName = cached.getName() != null ? cached.getName() : playerName;
                return service.createAccountIfAbsent(cached.getUniqueId(), realName, true);
            }
            return service.createNonPlayerAccount(playerName);
        } catch (DatabaseException e) {
            return false;
        }
    }

    @Override
    public boolean createPlayerAccount(OfflinePlayer player) {
        if (player == null) {
            return false;
        }
        try {
            boolean isRealPlayer = player.isOnline() || player.hasPlayedBefore();
            return service.createAccountIfAbsent(player.getUniqueId(), player.getName(), isRealPlayer);
        } catch (DatabaseException e) {
            return false;
        }
    }

    @Override
    public boolean createPlayerAccount(OfflinePlayer player, String worldName) {
        return createPlayerAccount(player);
    }

    @Override
    public String getName() {
        return "DiamondEconomy";
    }

    @Override
    public String currencyNamePlural() {
        return configManager.current().currencySymbol();
    }

    @Override
    public String currencyNameSingular() {
        return configManager.current().currencySymbol();
    }

    @Override
    public boolean isEnabled() {
        return service.storage().isConnected();
    }

    @Override
    public boolean hasBankSupport() {
        return false;
    }

    @Override
    public int fractionalDigits() {
        return 2;
    }

    @Override
    public String format(double amount) {
        if (!Double.isFinite(amount)) {
            return String.format(Locale.ROOT, "%.2f", 0.0);
        }
        try {
            return MoneyMath.format(MoneyMath.toCents(amount));
        } catch (IllegalArgumentException e) {
            return String.format(Locale.ROOT, "%.2f", amount);
        }
    }

    private static EconomyResponse failure(String message) {
        return failure(message, 0.0);
    }

    private static EconomyResponse failure(String message, double currentBalance) {
        return new EconomyResponse(0, currentBalance, EconomyResponse.ResponseType.FAILURE, message);
    }

    private static EconomyResponse databaseErrorResponse(DatabaseException e) {
        return failure("Database error: " + e.getMessage());
    }

    @Override
    public EconomyResponse createBank(String n, String p) {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "Bank support is not enabled.");
    }

    @Override
    public EconomyResponse deleteBank(String n) {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "Bank support is not enabled.");
    }

    @Override
    public EconomyResponse bankBalance(String n) {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "Bank support is not enabled.");
    }

    @Override
    public EconomyResponse bankHas(String n, double a) {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "Bank support is not enabled.");
    }

    @Override
    public EconomyResponse bankWithdraw(String n, double a) {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "Bank support is not enabled.");
    }

    @Override
    public EconomyResponse bankDeposit(String n, double a) {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "Bank support is not enabled.");
    }

    @Override
    public EconomyResponse isBankOwner(String n, String p) {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "Bank support is not enabled.");
    }

    @Override
    public EconomyResponse isBankMember(String n, String p) {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "Bank support is not enabled.");
    }

    @Override
    public List<String> getBanks() {
        return Collections.emptyList();
    }
}
