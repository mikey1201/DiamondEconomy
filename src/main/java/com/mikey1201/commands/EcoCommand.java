package com.mikey1201.commands;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import com.mikey1201.managers.DatabaseException;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.EconomyService;
import com.mikey1201.storage.StorageProvider.AuditEntry;
import com.mikey1201.storage.StorageProvider.AuditPage;
import com.mikey1201.storage.StorageProvider.AuditSpec;
import com.mikey1201.storage.StorageProvider.FailureReason;
import com.mikey1201.storage.StorageProvider.MutationResult;
import com.mikey1201.utils.InputUtils;
import com.mikey1201.utils.MoneyMath;
import com.mikey1201.utils.PlayerUtils;
import com.mikey1201.utils.PlayerUtils.CapturedTarget;
import com.mikey1201.utils.PlayerUtils.ResolvedAccount;
import com.mikey1201.utils.SchedulerAdapter;

public class EcoCommand implements CommandExecutor {

    private static final int LOG_PAGE_SIZE = 10;
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final EconomyService economyService;
    private final MessageManager messages;
    private final SchedulerAdapter scheduler;
    private final Logger logger;

    public EcoCommand(
            EconomyService economyService,
            MessageManager messages,
            SchedulerAdapter scheduler,
            Logger logger
    ) {
        this.economyService = economyService;
        this.messages = messages;
        this.scheduler = scheduler;
        this.logger = logger;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            if (!hasAnyEcoPermission(sender)) {
                messages.send(sender, "errors.no-permission");
                return true;
            }
            messages.send(sender, "eco.usage");
            return true;
        }

        String action = args[0].toLowerCase(Locale.ROOT);
        if (action.equals("log")) {
            return handleLog(sender, args);
        }

        if (!action.equals("give") && !action.equals("take") && !action.equals("set")) {
            if (!hasAnyEcoPermission(sender)) {
                messages.send(sender, "errors.no-permission");
                return true;
            }
            messages.send(sender, "eco.unknown-action");
            return true;
        }

        if (!sender.hasPermission("diamondeconomy.eco." + action)) {
            messages.send(sender, "errors.no-permission");
            return true;
        }

        if (args.length != 3) {
            messages.send(sender, "eco.usage");
            return true;
        }

        final long amountCents;
        try {
            if (action.equals("set")) {
                amountCents = InputUtils.parseNonNegativeCents(args[2]);
            } else {
                amountCents = InputUtils.parsePositiveCents(args[2]);
            }
        } catch (IllegalArgumentException e) {
            messages.send(sender, "errors.invalid-number", "{input}", args[2]);
            return true;
        }

        final String targetInput = args[1];
        final CapturedTarget captured = PlayerUtils.captureOnServerThread(targetInput, null);
        final UUID actorUuid = (sender instanceof Player p) ? p.getUniqueId() : null;
        final String actorName = sender.getName();
        final String formattedAmount = MoneyMath.format(amountCents);

        if (!scheduler.submitMutationTaskForSender(sender, () -> executeMutationAsync(
                sender, action, targetInput, captured, amountCents, actorUuid, actorName, formattedAmount))) {
            messages.send(sender, "errors.busy");
        }
        return true;
    }

    private void executeMutationAsync(
            CommandSender sender,
            String action,
            String targetInput,
            CapturedTarget captured,
            long amountCents,
            UUID actorUuid,
            String actorName,
            String formattedAmount
    ) {
        try {
            ResolvedAccount target = PlayerUtils.resolveAsync(targetInput, captured, economyService);
            if (target == null) {
                scheduler.sendOnSenderThread(sender, () -> messages.send(sender, "errors.player-not-found"));
                return;
            }

            switch (action) {
                case "give" -> {
                    AuditSpec audit = new AuditSpec("ECO_GIVE", actorUuid, actorName, null);
                    MutationResult res = economyService.depositCents(
                            target.uuid(), target.displayName(), target.isPlayer(), amountCents, audit, false);
                    scheduler.sendOnSenderThread(sender, () -> {
                        if (!res.success()) {
                            handleMutationFailure(sender, action, target.displayName(), res);
                            return;
                        }
                        messages.send(sender, "eco.give",
                                "{amount}", formattedAmount,
                                "{player}", target.displayName());
                    });
                }
                case "take" -> {
                    AuditSpec audit = new AuditSpec("ECO_TAKE", actorUuid, actorName, null);
                    MutationResult res = economyService.tryWithdrawCents(target.uuid(), amountCents, audit, false);
                    scheduler.sendOnSenderThread(sender, () -> {
                        if (!res.success()) {
                            handleMutationFailure(sender, action, target.displayName(), res);
                            return;
                        }
                        messages.send(sender, "eco.take",
                                "{amount}", formattedAmount,
                                "{player}", target.displayName());
                    });
                }
                case "set" -> {
                    AuditSpec audit = new AuditSpec("ECO_SET", actorUuid, actorName, null);
                    MutationResult res = economyService.setBalanceCents(
                            target.uuid(), target.displayName(), target.isPlayer(), amountCents, audit);
                    scheduler.sendOnSenderThread(sender, () -> {
                        if (!res.success()) {
                            handleMutationFailure(sender, action, target.displayName(), res);
                            return;
                        }
                        messages.send(sender, "eco.set",
                                "{player}", target.displayName(),
                                "{amount}", formattedAmount);
                    });
                }
            }
        } catch (DatabaseException e) {
            logger.warning("DiamondEconomy: /eco " + action + " failed for " + targetInput + ": " + e.getMessage());
            scheduler.sendOnSenderThread(sender, () -> messages.send(sender, "errors.unknown-error"));
        }
    }

    private void handleMutationFailure(CommandSender sender, String action, String targetName, MutationResult res) {
        FailureReason code = res.failureCode();
        if (code == FailureReason.MAINTENANCE_MODE) {
            messages.send(sender, "errors.maintenance-mode");
        } else if (code == FailureReason.BALANCE_OVERFLOW) {
            messages.send(sender, "errors.amount-overflow");
        } else if (action.equals("take")
                && (code == FailureReason.INSUFFICIENT_FUNDS || code == FailureReason.ACCOUNT_NOT_FOUND)) {
            messages.send(sender, "errors.target-insufficient-funds", "{player}", targetName);
        } else {
            logger.warning("DiamondEconomy: /eco " + action + " failed for " + targetName + ": " + res.failureReason());
            messages.send(sender, "errors.unknown-error");
        }
    }

    private boolean handleLog(CommandSender sender, String[] args) {
        if (!sender.hasPermission("diamondeconomy.eco.log")) {
            messages.send(sender, "errors.no-permission");
            return true;
        }
        if (args.length > 3) {
            messages.send(sender, "eco.log-usage");
            return true;
        }

        final String arg1 = args.length >= 2 ? args[1] : null;
        final String arg2 = args.length == 3 ? args[2] : null;
        final int explicitPageArg2;
        if (arg2 != null) {
            try {
                explicitPageArg2 = InputUtils.parsePageNumber(arg2);
            } catch (IllegalArgumentException e) {
                messages.send(sender, "errors.invalid-page", "{input}", arg2);
                return true;
            }
        } else {
            explicitPageArg2 = 1;
        }

        final CapturedTarget captured = arg1 != null ? PlayerUtils.captureOnServerThread(arg1, null) : null;

        if (!scheduler.submitDbTaskForSender(sender, () -> {
            UUID filterUuid = null;
            String scope = "All";
            int page = explicitPageArg2;

            try {
                if (arg1 != null && arg2 == null) {
                    ResolvedAccount resolved = PlayerUtils.resolveAsync(arg1, captured, economyService);
                    if (resolved != null) {
                        filterUuid = resolved.uuid();
                        scope = resolved.displayName();
                    } else {
                        try {
                            page = InputUtils.parsePageNumber(arg1);
                        } catch (IllegalArgumentException e) {
                            if (arg1.matches("-?[0-9]+(\\.[0-9]+)?")) {
                                scheduler.sendOnSenderThread(sender,
                                        () -> messages.send(sender, "errors.invalid-page", "{input}", arg1));
                            } else {
                                scheduler.sendOnSenderThread(sender,
                                        () -> messages.send(sender, "errors.player-not-found"));
                            }
                            return;
                        }
                    }
                } else if (arg1 != null) {
                    ResolvedAccount resolved = PlayerUtils.resolveAsync(arg1, captured, economyService);
                    if (resolved == null) {
                        scheduler.sendOnSenderThread(sender, () -> messages.send(sender, "errors.player-not-found"));
                        return;
                    }
                    filterUuid = resolved.uuid();
                    scope = resolved.displayName();
                }

                AuditPage auditPage = economyService.getAuditLogs(filterUuid, page, LOG_PAGE_SIZE);
                String finalScope = scope;
                scheduler.sendOnSenderThread(sender, () -> sendAuditPage(sender, finalScope, auditPage));
            } catch (DatabaseException e) {
                logger.warning("DiamondEconomy: /eco log failed: " + e.getMessage());
                scheduler.sendOnSenderThread(sender, () -> messages.send(sender, "errors.unknown-error"));
            }
        })) {
            messages.send(sender, "errors.busy");
        }
        return true;
    }

    private void sendAuditPage(CommandSender sender, String scope, AuditPage auditPage) {
        if (auditPage.totalEntries() == 0) {
            messages.send(sender, "eco.log-empty");
            return;
        }
        if (auditPage.entries().isEmpty()) {
            messages.send(sender, "errors.page-out-of-range",
                    "{page}", String.valueOf(auditPage.page()),
                    "{pages}", String.valueOf(auditPage.totalPages()));
            return;
        }

        messages.send(sender, "eco.log-header",
                "{scope}", scope,
                "{page}", String.valueOf(auditPage.page()),
                "{pages}", String.valueOf(auditPage.totalPages()));

        for (AuditEntry entry : auditPage.entries()) {
            String time = TIME_FMT.format(Instant.ofEpochMilli(entry.timestampMs()));
            String actor = entry.actorName() != null ? entry.actorName() : "System";
            String target = entry.targetName() != null ? entry.targetName() : entry.targetUuid().toString();
            messages.send(sender, "eco.log-entry",
                    "{id}", String.valueOf(entry.id()),
                    "{time}", time,
                    "{action}", entry.action(),
                    "{actor}", actor,
                    "{target}", target,
                    "{amount}", MoneyMath.format(entry.amountCents()),
                    "{before}", MoneyMath.format(entry.balanceBeforeCents()),
                    "{after}", MoneyMath.format(entry.balanceAfterCents()));
        }
    }

    private static boolean hasAnyEcoPermission(CommandSender sender) {
        return sender.hasPermission("diamondeconomy.eco.give")
                || sender.hasPermission("diamondeconomy.eco.take")
                || sender.hasPermission("diamondeconomy.eco.set")
                || sender.hasPermission("diamondeconomy.eco.log");
    }
}
