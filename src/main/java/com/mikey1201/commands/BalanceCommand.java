package com.mikey1201.commands;

import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import com.mikey1201.managers.DatabaseException;
import com.mikey1201.managers.MessageManager;
import com.mikey1201.services.EconomyService;
import com.mikey1201.utils.MoneyMath;
import com.mikey1201.utils.PlayerUtils;
import com.mikey1201.utils.PlayerUtils.CapturedTarget;
import com.mikey1201.utils.PlayerUtils.ResolvedAccount;
import com.mikey1201.utils.SchedulerAdapter;

public class BalanceCommand implements CommandExecutor {

    private final EconomyService economyService;
    private final MessageManager messages;
    private final SchedulerAdapter scheduler;
    private final Logger logger;

    public BalanceCommand(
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
        final UUID senderPlayerUuid = (sender instanceof Player p) ? p.getUniqueId() : null;

        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                messages.send(sender, "errors.player-only");
                return true;
            }
            UUID selfUuid = player.getUniqueId();
            String selfName = player.getName();
            if (!scheduler.submitDbTaskForSender(sender, () -> {
                try {
                    long balanceCents = economyService.getBalanceCents(selfUuid);
                    String formatted = MoneyMath.format(balanceCents);
                    scheduler.sendOnSenderThread(sender,
                            () -> messages.send(sender, "balance.self", "{amount}", formatted));
                } catch (DatabaseException e) {
                    logger.warning("DiamondEconomy: /balance failed for " + selfName + ": " + e.getMessage());
                    scheduler.sendOnSenderThread(sender, () -> messages.send(sender, "errors.unknown-error"));
                }
            })) {
                messages.send(sender, "errors.busy");
            }
            return true;
        }

        if (!sender.hasPermission("diamondeconomy.balance.others")) {
            messages.send(sender, "errors.no-permission");
            return true;
        }

        String targetInput = args[0];
        CapturedTarget captured = PlayerUtils.captureOnServerThread(targetInput, null);

        if (!scheduler.submitDbTaskForSender(sender, () -> {
            try {
                ResolvedAccount resolved = PlayerUtils.resolveAsync(targetInput, captured, economyService);
                if (resolved == null) {
                    scheduler.sendOnSenderThread(sender, () -> messages.send(sender, "errors.player-not-found"));
                    return;
                }
                long balanceCents = economyService.getBalanceCents(resolved.uuid());
                String formatted = MoneyMath.format(balanceCents);
                boolean isSelf = senderPlayerUuid != null && senderPlayerUuid.equals(resolved.uuid());
                String displayName = resolved.displayName();
                scheduler.sendOnSenderThread(sender, () -> {
                    if (isSelf) {
                        messages.send(sender, "balance.self", "{amount}", formatted);
                    } else {
                        messages.send(sender, "balance.other", "{player}", displayName, "{amount}", formatted);
                    }
                });
            } catch (DatabaseException e) {
                logger.warning("DiamondEconomy: /balance failed for " + targetInput + ": " + e.getMessage());
                scheduler.sendOnSenderThread(sender, () -> messages.send(sender, "errors.unknown-error"));
            }
        })) {
            messages.send(sender, "errors.busy");
        }
        return true;
    }
}
