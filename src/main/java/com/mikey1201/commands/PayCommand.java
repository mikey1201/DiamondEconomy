package com.mikey1201.commands;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import com.mikey1201.config.ConfigManager;
import com.mikey1201.config.EconomyConfig;
import com.mikey1201.config.EconomyConfig.PaySettings;
import com.mikey1201.managers.DatabaseException;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.EconomyService;
import com.mikey1201.storage.StorageProvider.AccountRecord;
import com.mikey1201.storage.StorageProvider.AuditSpec;
import com.mikey1201.storage.StorageProvider.FailureReason;
import com.mikey1201.storage.StorageProvider.TransferResult;
import com.mikey1201.utils.InputUtils;
import com.mikey1201.utils.MoneyMath;
import com.mikey1201.utils.PlayerUtils;
import com.mikey1201.utils.PlayerUtils.CapturedTarget;
import com.mikey1201.utils.SchedulerAdapter;

public class PayCommand implements CommandExecutor {

    private static final int MAX_COOLDOWN_ENTRIES = 10_000;

    private final EconomyService economyService;
    private final ConfigManager configManager;
    private final MessageManager messages;
    private final SchedulerAdapter scheduler;
    private final Logger logger;
    // Monotonic System.nanoTime() timestamps (immune to NTP wall-clock jumps)
    private final ConcurrentHashMap<UUID, Long> lastPayNanos = new ConcurrentHashMap<>();
    // Per-sender in-flight guard: prevents two concurrent /pay commands from racing past cooldown or ordering
    private final Set<UUID> inFlightSenders = ConcurrentHashMap.newKeySet();

    public PayCommand(
            EconomyService economyService,
            ConfigManager configManager,
            MessageManager messages,
            SchedulerAdapter scheduler,
            Logger logger
    ) {
        this.economyService = economyService;
        this.configManager = configManager;
        this.messages = messages;
        this.scheduler = scheduler;
        this.logger = logger;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player senderPlayer)) {
            messages.send(sender, "errors.player-only");
            return true;
        }
        if (args.length != 2) {
            messages.send(senderPlayer, "errors.usage-pay");
            return true;
        }

        final UUID senderUuid = senderPlayer.getUniqueId();
        final String senderName = senderPlayer.getName();
        final boolean isAdmin = senderPlayer.hasPermission("diamondeconomy.admin");
        final EconomyConfig cfg = configManager.current();
        final PaySettings payCfg = cfg.pay();

        // Validate numeric amount & bounds synchronously before acquiring guard or touching DB
        final long amountCents;
        try {
            amountCents = InputUtils.parsePositiveCents(args[1]);
        } catch (IllegalArgumentException e) {
            messages.send(senderPlayer, "errors.invalid-number", "{input}", args[1]);
            return true;
        }

        if (amountCents < payCfg.minAmountCents()) {
            messages.send(senderPlayer, "errors.pay-below-min",
                    "{min}", MoneyMath.format(payCfg.minAmountCents()));
            return true;
        }
        if (payCfg.maxAmountCents() > 0L && amountCents > payCfg.maxAmountCents()) {
            messages.send(senderPlayer, "errors.pay-above-max",
                    "{max}", MoneyMath.format(payCfg.maxAmountCents()));
            return true;
        }

        // Capture visible online target on the server/region thread (respecting vanish plugins!)
        final String targetInput = args[0];
        final CapturedTarget captured = PlayerUtils.captureOnServerThread(targetInput, senderPlayer);

        // Quick synchronous self-pay check when target is already resolved online
        if (captured.onlineUuid() != null && captured.onlineUuid().equals(senderUuid)) {
            messages.send(senderPlayer, "errors.pay-yourself");
            return true;
        }

        // Acquire per-sender in-flight guard BEFORE checking cooldown so two concurrent /pay
        // commands can never both observe an unrecorded cooldown window.
        if (!inFlightSenders.add(senderUuid)) {
            messages.send(senderPlayer, "errors.busy");
            return true;
        }

        final long cooldownNanos = payCfg.cooldownSeconds() * 1_000_000_000L;
        if (cooldownNanos > 0L && !isAdmin) {
            Long prev = lastPayNanos.get(senderUuid);
            if (prev != null) {
                long elapsed = System.nanoTime() - prev;
                if (elapsed < cooldownNanos) {
                    inFlightSenders.remove(senderUuid);
                    long remainingSec = (cooldownNanos - elapsed + 999_999_999L) / 1_000_000_000L;
                    messages.send(senderPlayer, "errors.pay-cooldown",
                            "{seconds}", String.valueOf(Math.max(1L, remainingSec)));
                    return true;
                }
            }
        }

        boolean accepted = scheduler.submitMutationTask(() -> {
            try {
                executePayAsync(senderPlayer, senderUuid, senderName, isAdmin,
                        payCfg, cooldownNanos, targetInput, captured, amountCents);
            } finally {
                inFlightSenders.remove(senderUuid);
            }
        });
        if (!accepted) {
            inFlightSenders.remove(senderUuid);
            messages.send(senderPlayer, "errors.busy");
        }
        return true;
    }

    private void executePayAsync(
            Player senderPlayer,
            UUID senderUuid,
            String senderName,
            boolean isAdmin,
            PaySettings payCfg,
            long cooldownNanos,
            String targetInput,
            CapturedTarget captured,
            long amountCents
    ) {
        final UUID targetUuid;
        final String targetName;
        final boolean targetIsPlayer;
        final boolean isOffline;
        final Player onlineTarget = captured.onlinePlayer();

        if (captured.onlineUuid() != null) {
            targetUuid = captured.onlineUuid();
            targetName = captured.onlineName();
            targetIsPlayer = true;
            isOffline = false;
        } else {
            Optional<AccountRecord> dbAccount;
            try {
                dbAccount = economyService.findAccountByName(targetInput);
            } catch (DatabaseException e) {
                logger.warning("DiamondEconomy: /pay lookup failed: " + e.getMessage());
                scheduler.sendOnSenderThread(senderPlayer, () -> messages.send(senderPlayer, "errors.unknown-error"));
                return;
            }
            if (dbAccount.isEmpty()) {
                scheduler.sendOnSenderThread(senderPlayer, () -> messages.send(senderPlayer, "errors.player-not-found"));
                return;
            }
            AccountRecord rec = dbAccount.get();
            // UUID-based self-pay check blocks case-variant self-pay even if DB lookup path ran
            if (rec.uuid().equals(senderUuid)) {
                scheduler.sendOnSenderThread(senderPlayer, () -> messages.send(senderPlayer, "errors.pay-yourself"));
                return;
            }
            if (!payCfg.allowOffline()) {
                scheduler.sendOnSenderThread(senderPlayer, () -> messages.send(senderPlayer, "errors.pay-offline-disabled"));
                return;
            }
            targetUuid = rec.uuid();
            targetName = rec.name();
            targetIsPlayer = rec.isPlayer();
            isOffline = true;
        }

        if (targetUuid.equals(senderUuid)) {
            scheduler.sendOnSenderThread(senderPlayer, () -> messages.send(senderPlayer, "errors.pay-yourself"));
            return;
        }

        AuditSpec audit = new AuditSpec(
                isOffline ? "PAY_OFFLINE" : "PAY",
                senderUuid,
                senderName,
                null
        );

        TransferResult result;
        try {
            // enforcePayEnabled = true checks recipient's /paytoggle atomically inside the transfer transaction
            result = economyService.transferCents(
                    senderUuid,
                    senderName,
                    targetUuid,
                    targetName,
                    targetIsPlayer,
                    amountCents,
                    true,
                    isOffline && targetIsPlayer,
                    audit
            );
        } catch (DatabaseException e) {
            logger.warning("DiamondEconomy: /pay transfer failed (" + senderName
                    + " -> " + targetName + "): " + e.getMessage());
            scheduler.sendOnSenderThread(senderPlayer, () -> messages.send(senderPlayer, "errors.unknown-error"));
            return;
        }

        if (!result.success()) {
            FailureReason code = result.failureCode();
            scheduler.sendOnSenderThread(senderPlayer, () -> {
                if (code == FailureReason.PAYMENTS_DISABLED) {
                    messages.send(senderPlayer, "errors.pay-target-disabled", "{player}", targetName);
                } else if (code == FailureReason.BALANCE_OVERFLOW) {
                    messages.send(senderPlayer, "errors.amount-overflow");
                } else if (code == FailureReason.INSUFFICIENT_FUNDS) {
                    messages.send(senderPlayer, "errors.insufficient-funds");
                } else if (code == FailureReason.MAINTENANCE_MODE) {
                    messages.send(senderPlayer, "errors.maintenance-mode");
                } else {
                    messages.send(senderPlayer, "errors.unknown-error");
                }
            });
            return;
        }

        if (cooldownNanos > 0L && !isAdmin) {
            recordCooldown(senderUuid, cooldownNanos);
        }

        String formattedAmount = MoneyMath.format(amountCents);
        scheduler.sendOnSenderThread(senderPlayer, () -> {
            if (isOffline) {
                messages.send(senderPlayer, "pay.offline-sent",
                        "{amount}", formattedAmount,
                        "{player}", targetName);
            } else {
                messages.send(senderPlayer, "pay.sent",
                        "{amount}", formattedAmount,
                        "{player}", targetName);
            }
        });

        if (onlineTarget != null) {
            scheduler.sendOnSenderThread(onlineTarget, () -> messages.send(onlineTarget, "pay.received",
                    "{amount}", formattedAmount,
                    "{player}", senderName));
        }
    }

    private void recordCooldown(UUID senderUuid, long cooldownNanos) {
        long now = System.nanoTime();
        if (lastPayNanos.size() >= MAX_COOLDOWN_ENTRIES) {
            lastPayNanos.entrySet().removeIf(e -> (now - e.getValue()) >= cooldownNanos);
            if (lastPayNanos.size() >= MAX_COOLDOWN_ENTRIES) {
                // Evict oldest 10% rather than wiping all active cooldowns
                int toRemove = Math.max(1, MAX_COOLDOWN_ENTRIES / 10);
                List<UUID> oldest = lastPayNanos.entrySet().stream()
                        .sorted(Comparator.comparingLong(Map.Entry::getValue))
                        .limit(toRemove)
                        .map(Map.Entry::getKey)
                        .toList();
                for (UUID id : oldest) {
                    lastPayNanos.remove(id);
                }
            }
        }
        lastPayNanos.put(senderUuid, now);
    }
}
